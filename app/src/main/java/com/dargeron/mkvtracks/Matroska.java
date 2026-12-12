package com.dargeron.mkvtracks;

import java.io.EOFException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

final class Matroska {
    static final int AUDIO = 2;
    static final int SUBTITLE = 17;
    static final long EBML = 0x1A45DFA3L, SEGMENT = 0x18538067L;
    static final long INFO = 0x1549A966L, TRACKS = 0x1654AE6BL, CLUSTER = 0x1F43B675L;
    static final long ATTACHMENTS = 0x1941A469L, SEEK_HEAD = 0x114D9B74L;
    static final long CUES = 0x1C53BB6BL, CHAPTERS = 0x1043A770L, TAGS = 0x1254C367L;
    static final long TRACK_ENTRY = 0xAE, TIMESTAMP = 0xE7, SIMPLE_BLOCK = 0xA3;
    static final long BLOCK_GROUP = 0xA0, BLOCK = 0xA1, BLOCK_DURATION = 0x9B;
    static final long BLOCK_ADDITIONS = 0x75A1, BLOCK_MORE = 0xA6, BLOCK_ADDITIONAL = 0xA5;
    static final int MAX_SUBTITLE_BYTES = 16 * 1024 * 1024;

    interface Progress {
        void update(int percent) throws InterruptedIOException;
    }

    static final class Track {
        long number, type, defaultDuration, codecDelay;
        double timeScale = 1;
        String codec = "", name = "", language = "eng", languageTag = "";
        boolean forced;
        boolean isDefault = true;
        boolean encrypted;
        Element entry, codecPrivate;
        final List<Encoding> encodings = new ArrayList<>();

        String language() {
            return languageTag.isEmpty() ? language : languageTag;
        }

        String nativeExtension() {
            if (type != SUBTITLE || encrypted) return null;
            for (Encoding encoding : encodings) {
                if (encoding.algorithm != 0 && encoding.algorithm != 3) return null;
            }
            switch (codec) {
                case "S_TEXT/UTF8": return "srt";
                case "S_TEXT/ASS": return "ass";
                case "S_TEXT/SSA": return "ssa";
                case "S_TEXT/WEBVTT":
                case "D_WEBVTT/SUBTITLES":
                case "D_WEBVTT/CAPTIONS":
                case "D_WEBVTT/DESCRIPTIONS":
                case "D_WEBVTT/METADATA": return "vtt";
                case "S_HDMV/PGS": return "sup";
                default: return null;
            }
        }

        boolean supportsSrt() {
            String extension = nativeExtension();
            return "srt".equals(extension) || "ass".equals(extension)
                    || "ssa".equals(extension) || "vtt".equals(extension);
        }
    }

    static final class Encoding {
        long order, scope = 1, algorithm;
        byte[] settings = new byte[0];
    }

    static final class Element {
        final long id, start, data, end;
        final boolean unknownSize;

        Element(long id, long start, long data, long end, boolean unknownSize) {
            this.id = id;
            this.start = start;
            this.data = data;
            this.end = end;
            this.unknownSize = unknownSize;
        }
    }

    static final class BlockData {
        final Element element;
        final long body;
        final int timestamp, lacing;

        BlockData(Element element, long body, int timestamp, int lacing) {
            this.element = element;
            this.body = body;
            this.timestamp = timestamp;
            this.lacing = lacing;
        }
    }

    private static final class Vint {
        final long value;
        final int length;

        Vint(long value, int length) {
            this.value = value;
            this.length = length;
        }
    }

    final List<Track> tracks = new ArrayList<>();
    private final FileChannel channel;
    private final ByteBuffer buffer = ByteBuffer.allocate(128 * 1024);
    private final long fileSize;
    private long position, bufferStart = -1;
    private Element header, segment;
    private long timestampScale = 1_000_000L;
    private double duration = Double.NaN;
    private boolean webm;

    Matroska(FileChannel channel, Progress progress) throws IOException {
        this.channel = channel;
        fileSize = channel.size();
        header = element(fileSize);
        if (header.id != EBML || header.unknownSize) throw new IOException("Choose a Matroska (.mkv) file.");
        String docType = "";
        while (position < header.end) {
            Element child = knownElement(header.end);
            if (child.id == 0x4282) docType = string(child);
            position = child.end;
        }
        webm = "webm".equals(docType);
        if (!webm && !"matroska".equals(docType)) {
            throw new IOException("This file is not a Matroska video.");
        }

        while (position < fileSize) {
            Element top = element(fileSize);
            if (top.id == SEGMENT) {
                segment = top;
                break;
            }
            if (top.unknownSize) throw malformed();
            position = top.end;
        }
        if (segment == null) throw malformed();
        boolean foundInfo = false;
        boolean foundTracks = false;
        while (position < segment.end && (!foundInfo || !foundTracks)) {
            progress.update(percent(position - segment.data));
            Element top = segmentChild();
            if (top.id == INFO) {
                readInfo(top);
                foundInfo = true;
            } else if (top.id == TRACKS) {
                readTracks(top);
                foundTracks = true;
            }
            position = top.end;
        }
        if (!foundTracks) throw new IOException("The file does not contain a track list.");
    }

    private void readInfo(Element info) throws IOException {
        while (position < info.end) {
            Element child = knownElement(info.end);
            if (child.id == 0x2AD7B1) timestampScale = number(child);
            if (child.id == 0x4489) duration = decimal(child);
            position = child.end;
        }
        if (timestampScale <= 0) throw malformed();
    }

    private void readTracks(Element list) throws IOException {
        while (position < list.end) {
            Element child = knownElement(list.end);
            if (child.id == TRACK_ENTRY) readTrack(child);
            position = child.end;
        }
    }

    private void readTrack(Element entry) throws IOException {
        Track track = new Track();
        track.entry = entry;
        Element contentEncodings = null;
        while (position < entry.end) {
            Element child = knownElement(entry.end);
            switch ((int) child.id) {
                case 0xD7: track.number = number(child); break;
                case 0x83: track.type = number(child); break;
                case 0x86: track.codec = string(child); break;
                case 0x536E: track.name = string(child); break;
                case 0x22B59C: track.language = string(child); break;
                case 0x22B59D: track.languageTag = string(child); break;
                case 0x88: track.isDefault = number(child) != 0; break;
                case 0x55AA: track.forced = number(child) != 0; break;
                case 0x23E383: track.defaultDuration = number(child); break;
                case 0x23314F: track.timeScale = decimal(child); break;
                case 0x56AA: track.codecDelay = number(child); break;
                case 0x63A2: track.codecPrivate = child; break;
                case 0x6D80: contentEncodings = child; break;
                default: break;
            }
            position = child.end;
        }
        if (track.number > 0 && (track.type == AUDIO || track.type == SUBTITLE)) {
            if (track.type == SUBTITLE && contentEncodings != null) readEncodings(track, contentEncodings);
            tracks.add(track);
        }
    }

    private void readEncodings(Track track, Element list) throws IOException {
        position = list.data;
        while (position < list.end) {
            Element entry = knownElement(list.end);
            if (entry.id == 0x6240) {
                Encoding encoding = new Encoding();
                while (position < entry.end) {
                    Element child = knownElement(entry.end);
                    if (child.id == 0x5031) encoding.order = number(child);
                    if (child.id == 0x5032) encoding.scope = number(child);
                    if ((child.id == 0x5033 && number(child) != 0) || child.id == 0x5035) {
                        track.encrypted = true;
                    }
                    if (child.id == 0x5034) {
                        while (position < child.end) {
                            Element property = knownElement(child.end);
                            if (property.id == 0x4254) encoding.algorithm = number(property);
                            if (property.id == 0x4255) {
                                // Keep source compression settings in the lossless container export.
                                if (property.end - property.data > MAX_SUBTITLE_BYTES) {
                                    encoding.algorithm = -1;
                                } else {
                                    encoding.settings = bytes(property);
                                }
                            }
                            position = property.end;
                        }
                    }
                    position = child.end;
                }
                if ((encoding.scope & 4) != 0) encoding.algorithm = -1;
                track.encodings.add(encoding);
            }
            position = entry.end;
        }
        track.encodings.sort(Comparator.comparingLong((Encoding encoding) -> encoding.order).reversed());
    }

    void export(Track track, String extension, OutputStream output, Progress progress) throws IOException {
        boolean container = "mks".equals(extension) || "mka".equals(extension);
        String nativeExtension = track.nativeExtension();
        boolean convertToSrt = "srt".equals(extension) && track.supportsSrt();
        SubtitleWriter subtitles = null;
        if (container) {
            writeContainerHeaders(track, output, progress);
        } else if (extension.equals(nativeExtension) || convertToSrt) {
            byte[] privateData = "srt".equals(extension) || track.codecPrivate == null
                    ? new byte[0] : bytes(track.codecPrivate);
            subtitles = new SubtitleWriter(track, extension, privateData, output);
        } else {
            throw new IOException("This export format is unavailable for this track.");
        }

        boolean found = false;
        position = segment.data;
        while (position < segment.end) {
            progress.update(percent(position - segment.data));
            Element top = segmentChild();
            if (top.id == CLUSTER) {
                found |= exportCluster(top, track, output, subtitles, progress);
            } else if (container && track.type == SUBTITLE && top.id == ATTACHMENTS) {
                copy(top.start, top.end, output, progress);
            }
            position = top.end;
        }
        if (!found) throw new IOException("The selected track contains no packets.");
        if (subtitles != null) subtitles.finish();
        progress.update(100);
    }

    private void writeContainerHeaders(Track track, OutputStream output, Progress progress) throws IOException {
        if (webm) {
            byte[] data = {
                0x42, (byte) 0x86, (byte) 0x81, 0x01, 0x42, (byte) 0xF7, (byte) 0x81, 0x01,
                0x42, (byte) 0xF2, (byte) 0x81, 0x04, 0x42, (byte) 0xF3, (byte) 0x81, 0x08,
                0x42, (byte) 0x82, (byte) 0x88, 'm', 'a', 't', 'r', 'o', 's', 'k', 'a',
                0x42, (byte) 0x87, (byte) 0x81, 0x04, 0x42, (byte) 0x85, (byte) 0x81, 0x02
            };
            writeHeader(output, EBML, data.length);
            output.write(data);
        } else {
            copy(header.start, header.end, output, progress);
        }
        writeId(output, SEGMENT);
        output.write(new byte[] { 0x01, -1, -1, -1, -1, -1, -1, -1 });
        byte[] appName = "MKV Track Extractor".getBytes(StandardCharsets.UTF_8);
        long infoSize = encodedSize(0x2AD7B1, uintLength(timestampScale))
                + encodedSize(0x4D80, appName.length) + encodedSize(0x5741, appName.length);
        boolean hasDuration = Double.isFinite(duration) && duration > 0;
        if (hasDuration) infoSize += encodedSize(0x4489, 8);
        writeHeader(output, INFO, infoSize);
        writeUInt(output, 0x2AD7B1, timestampScale);
        writeHeader(output, 0x4D80, appName.length);
        output.write(appName);
        writeHeader(output, 0x5741, appName.length);
        output.write(appName);
        if (hasDuration) {
            writeHeader(output, 0x4489, 8);
            writeBigEndian(output, Double.doubleToLongBits(duration), 8);
        }
        writeHeader(output, TRACKS, track.entry.end - track.entry.start);
        copy(track.entry.start, track.entry.end, output, progress);
    }

    private boolean exportCluster(Element cluster, Track track, OutputStream output,
                                  SubtitleWriter subtitles, Progress progress) throws IOException {
        long timestamp = 0, outputSize = 0;
        List<Element> selected = new ArrayList<>();
        position = cluster.data;
        while (position < cluster.end) {
            progress.update(percent(position - segment.data));
            Element child = knownElement(cluster.end);
            if (child.id == TIMESTAMP) {
                timestamp = number(child);
            } else {
                Element block = blockIn(child);
                if (block != null && trackNumber(block) == track.number) {
                    selected.add(child);
                    outputSize += child.end - child.start;
                }
            }
            position = child.end;
        }
        if (selected.isEmpty()) return false;
        if (subtitles == null) {
            writeHeader(output, CLUSTER, outputSize + encodedSize(TIMESTAMP, uintLength(timestamp)));
            writeUInt(output, TIMESTAMP, timestamp);
            for (Element element : selected) copy(element.start, element.end, output, progress);
        } else {
            for (Element element : selected) {
                progress.update(percent(element.start - segment.data));
                writeSubtitleBlock(element, timestamp, track, subtitles);
            }
        }
        return true;
    }

    private Element blockIn(Element child) throws IOException {
        if (child.id == SIMPLE_BLOCK || child.id == 0xAF) return child;
        if (child.id != BLOCK_GROUP) return null;
        position = child.data;
        while (position < child.end) {
            Element member = knownElement(child.end);
            if (member.id == BLOCK) return member;
            position = member.end;
        }
        return null;
    }

    private long trackNumber(Element block) throws IOException {
        position = block.data;
        return vint(block.end, false).value;
    }

    private void writeSubtitleBlock(Element parent, long clusterTime, Track track, SubtitleWriter writer)
            throws IOException {
        Element element = parent;
        long durationTicks = -1;
        byte[] additions = null;
        if (parent.id == BLOCK_GROUP) {
            position = parent.data;
            while (position < parent.end) {
                Element child = knownElement(parent.end);
                if (child.id == BLOCK) element = child;
                if (child.id == BLOCK_DURATION) durationTicks = number(child);
                if (child.id == BLOCK_ADDITIONS && writer.usesWebVttAdditions()) {
                    additions = webvttAdditions(child);
                }
                position = child.end;
            }
        }

        position = element.data;
        vint(element.end, false);
        int relative = (short) ((octet(element.end) << 8) | octet(element.end));
        int lacing = (octet(element.end) & 6) >> 1;
        BlockData block = new BlockData(element, position, relative, lacing);
        long nanos = Math.round((clusterTime + block.timestamp * track.timeScale) * timestampScale)
                - track.codecDelay;
        long durationNanos = durationTicks < 0 ? -1
                : Math.round(durationTicks * track.timeScale * timestampScale);
        long[] sizes = frameSizes(block);
        long frameDuration = durationNanos >= 0 ? durationNanos / sizes.length : track.defaultDuration;
        for (long size : sizes) {
            if (size < 0 || size > MAX_SUBTITLE_BYTES || size > block.element.end - position) throw malformed();
            byte[] payload = new byte[(int) size];
            read(payload, payload.length);
            writer.packet(nanos, frameDuration, payload, additions);
            nanos += frameDuration;
        }
    }

    private byte[] webvttAdditions(Element list) throws IOException {
        while (position < list.end) {
            Element more = knownElement(list.end);
            if (more.id == BLOCK_MORE) {
                Element additional = null;
                long id = 1;
                while (position < more.end) {
                    Element child = knownElement(more.end);
                    if (child.id == 0xEE) id = number(child);
                    if (child.id == BLOCK_ADDITIONAL) additional = child;
                    position = child.end;
                }
                if (id == 1 && additional != null) return bytes(additional);
            }
            position = more.end;
        }
        return null;
    }

    private long[] frameSizes(BlockData block) throws IOException {
        long end = block.element.end;
        position = block.body;
        if (block.lacing == 0) return new long[] { end - position };
        int count = octet(end) + 1;
        if (count < 2) throw malformed();
        long[] sizes = new long[count];
        if (block.lacing == 2) {
            long remaining = end - position;
            if (remaining % count != 0) throw malformed();
            java.util.Arrays.fill(sizes, remaining / count);
            return sizes;
        }
        long total = 0;
        for (int i = 0; i < count - 1; i++) {
            if (block.lacing == 1) {
                int value;
                do {
                    value = octet(end);
                    sizes[i] += value;
                } while (value == 255 && sizes[i] <= MAX_SUBTITLE_BYTES);
            } else {
                Vint size = vint(end, false);
                sizes[i] = i == 0 ? size.value
                        : sizes[i - 1] + size.value - ((1L << (7 * size.length - 1)) - 1);
            }
            if (sizes[i] < 0 || sizes[i] > MAX_SUBTITLE_BYTES) throw malformed();
            total += sizes[i];
        }
        sizes[count - 1] = end - position - total;
        return sizes;
    }

    private Element segmentChild() throws IOException {
        Element top = element(segment.end);
        if (!top.unknownSize) return top;
        if (top.id != CLUSTER) throw malformed();
        while (position < segment.end) {
            Element child = element(segment.end);
            if (isSegmentChild(child.id)) {
                return new Element(top.id, top.start, top.data, child.start, false);
            }
            if (child.unknownSize) throw malformed();
            position = child.end;
        }
        return new Element(top.id, top.start, top.data, segment.end, false);
    }

    private static boolean isSegmentChild(long id) {
        return id == CLUSTER || id == CUES || id == TRACKS || id == INFO || id == SEEK_HEAD
                || id == ATTACHMENTS || id == TAGS || id == CHAPTERS || id == SEGMENT || id == EBML;
    }

    private Element knownElement(long end) throws IOException {
        Element e = element(end);
        if (e.unknownSize) throw malformed();
        return e;
    }

    private Element element(long end) throws IOException {
        long start = position;
        Vint id = vint(end, true);
        Vint size = vint(end, false);
        boolean unknown = size.value == (1L << (size.length * 7)) - 1;
        if ((!unknown && size.value > end - position) || id.length > 4) throw malformed();
        return new Element(id.value, start, position, unknown ? end : position + size.value, unknown);
    }

    private Vint vint(long end, boolean keepMarker) throws IOException {
        int first = octet(end);
        if (first == 0) throw malformed();
        int marker = 0x80, length = 1;
        while ((first & marker) == 0) {
            marker >>= 1;
            length++;
        }
        long value = keepMarker ? first : first & (marker - 1);
        for (int i = 1; i < length; i++) value = (value << 8) | octet(end);
        return new Vint(value, length);
    }

    private long number(Element e) throws IOException {
        int length = (int) (e.end - e.data);
        if (e.end - e.data > 8) throw malformed();
        position = e.data;
        long value = 0;
        for (int i = 0; i < length; i++) value = (value << 8) | octet(e.end);
        return value;
    }

    private double decimal(Element e) throws IOException {
        long length = e.end - e.data;
        if (length == 4) return Float.intBitsToFloat((int) number(e));
        if (length == 8) return Double.longBitsToDouble(number(e));
        if (length == 0) return 0;
        throw malformed();
    }

    private String string(Element e) throws IOException {
        if (e.end - e.data > 64 * 1024) throw malformed();
        return new String(bytes(e), StandardCharsets.UTF_8).replace("\u0000", "");
    }

    private byte[] bytes(Element e) throws IOException {
        long size = e.end - e.data;
        if (size > MAX_SUBTITLE_BYTES) throw new IOException("Subtitle data exceeds the standalone export limit.");
        byte[] bytes = new byte[(int) size];
        position = e.data;
        read(bytes, bytes.length);
        return bytes;
    }

    private int octet(long end) throws IOException {
        if (position >= end) throw malformed();
        ensureBuffered();
        return buffer.get((int) (position++ - bufferStart)) & 255;
    }

    private void ensureBuffered() throws IOException {
        if (position >= bufferStart && position - bufferStart < buffer.limit() && bufferStart >= 0) return;
        bufferStart = -1;
        buffer.clear();
        int count = channel.read(buffer, position);
        if (count <= 0) throw new EOFException("The MKV ended before all its data could be read.");
        buffer.flip();
        bufferStart = position;
    }

    private void read(byte[] target, int count) throws IOException {
        int offset = 0;
        while (offset < count) {
            ensureBuffered();
            int index = (int) (position - bufferStart);
            int length = Math.min(count - offset, buffer.limit() - index);
            buffer.position(index);
            buffer.get(target, offset, length);
            offset += length;
            position += length;
        }
    }

    private void copy(long start, long end, OutputStream output, Progress progress) throws IOException {
        position = start;
        while (position < end) {
            progress.update(percent(position - segment.data));
            ensureBuffered();
            int index = (int) (position - bufferStart);
            int count = (int) Math.min(end - position, buffer.limit() - index);
            output.write(buffer.array(), index, count);
            position += count;
        }
    }

    private int percent(long segmentOffset) {
        return (int) Math.max(0, Math.min(99, 100.0 * segmentOffset / Math.max(1, segment.end - segment.data)));
    }

    private static IOException malformed() {
        return new IOException("The MKV contains an invalid or truncated Matroska element.");
    }

    private static int sizeLength(long size) {
        int length = 1;
        while (size >= (1L << (7 * length)) - 1) length++;
        return length;
    }

    private static int uintLength(long value) {
        int length = 1;
        while (length < 8 && (value >>> (8 * length)) != 0) length++;
        return length;
    }

    private static long encodedSize(long id, long size) {
        return uintLength(id) + sizeLength(size) + size;
    }

    private static void writeId(OutputStream out, long id) throws IOException {
        writeBigEndian(out, id, uintLength(id));
    }

    private static void writeHeader(OutputStream out, long id, long size) throws IOException {
        writeId(out, id);
        int length = sizeLength(size);
        writeBigEndian(out, size | (1L << (7 * length)), length);
    }

    private static void writeUInt(OutputStream out, long id, long value) throws IOException {
        int length = uintLength(value);
        writeHeader(out, id, length);
        writeBigEndian(out, value, length);
    }

    static void writeBigEndian(OutputStream out, long value, int length) throws IOException {
        for (int shift = 8 * (length - 1); shift >= 0; shift -= 8) out.write((int) (value >>> shift));
    }
}
