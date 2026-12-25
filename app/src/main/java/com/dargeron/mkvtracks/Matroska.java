package com.dargeron.mkvtracks;

import com.dargeron.mkvtracks.EbmlReader.CutShortException;
import com.dargeron.mkvtracks.EbmlReader.Element;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** An open Matroska or WebM file: its description, its tracks and where its index is. */
final class Matroska {
    static final long EBML = 0x1A45DFA3L, SEGMENT = 0x18538067L;
    static final long INFO = 0x1549A966L, TRACKS = 0x1654AE6BL, CLUSTER = 0x1F43B675L;
    static final long ATTACHMENTS = 0x1941A469L, SEEK_HEAD = 0x114D9B74L;
    static final long CUES = 0x1C53BB6BL, CHAPTERS = 0x1043A770L, TAGS = 0x1254C367L;
    static final long TIMESTAMP = 0xE7, SIMPLE_BLOCK = 0xA3, ENCRYPTED_BLOCK = 0xAF;
    static final long BLOCK_GROUP = 0xA0, BLOCK = 0xA1, BLOCK_DURATION = 0x9B;
    static final long BLOCK_ADDITIONS = 0x75A1, BLOCK_MORE = 0xA6, BLOCK_ADDITIONAL = 0xA5;
    private static final long TRACK_ENTRY = 0xAE;
    private static final int MAX_TAGS = 8 * 1024 * 1024;

    interface Progress {
        void update(int percent) throws InterruptedIOException;
    }

    /** Called with the current file position during long reads. */
    interface Checkpoint {
        void at(long position) throws InterruptedIOException;
    }

    static final class Track extends MediaTrack {
        long uid, defaultDuration, codecDelay;
        double timeScale = 1;
        boolean encrypted;
        Element entry, codecPrivate;
        final List<Encoding> encodings = new ArrayList<>();
        /** Number of frames according to the program that wrote the file, or -1 if it cannot be relied on. */
        long frameCount = -1;

        Track() {
            language = "eng";
            isDefault = true;
        }

        @Override
        String nativeExtension() {
            if (type == AUDIO) return "mka";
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

        @Override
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

    final List<Track> tracks = new ArrayList<>();
    final FileChannel channel;
    final long fileSize;
    /** True if the file stops before the end that its header declares. */
    final boolean cutShort;
    final boolean webm;
    final Element header;
    final long segmentData, segmentEnd;
    long timestampScale = 1_000_000L;
    private double durationTicks;
    /** Position of the index, or -1 if none was found. */
    long cues = -1;
    /** Attachments known from the start of the file and its table of contents. */
    final List<Element> attachments = new ArrayList<>();
    /** Position of the first cluster, or the end of the segment if there is none. */
    long firstCluster;

    private final EbmlReader reader;
    private final Set<Long> visited = new HashSet<>();
    private final List<Long> pendingSeekHeads = new ArrayList<>();
    private long infoAt = -1, tracksAt = -1, tagsAt = -1;
    private boolean foundInfo, foundTracks;
    private String writingApp = "", writingDate = "";

    static boolean isSegmentChild(long id) {
        return id == CLUSTER || id == CUES || id == TRACKS || id == INFO || id == SEEK_HEAD
                || id == ATTACHMENTS || id == TAGS || id == CHAPTERS || id == SEGMENT || id == EBML;
    }

    Matroska(FileChannel channel, Progress progress) throws IOException {
        this.channel = channel;
        fileSize = channel.size();
        reader = new EbmlReader(channel, fileSize);
        progress.update(-1);

        reader.next(fileSize);
        if (reader.id != EBML || reader.unknownSize) throw new MediaException("This is not an MKV file.");
        header = new Element(reader.id, reader.start, reader.data, reader.end);
        String docType = "";
        while (reader.position < header.end) {
            Element child = reader.element(header.end);
            if (child.id == 0x4282) docType = reader.string(child);
            reader.position = child.end;
        }
        webm = "webm".equals(docType);
        if (!webm && !"matroska".equals(docType)) throw new MediaException("This is not an MKV file.");

        reader.clipAt = fileSize;
        do {
            if (reader.position >= fileSize) throw new CutShortException();
            reader.next(fileSize);
            if (reader.id != SEGMENT) {
                if (reader.unknownSize) throw reader.damaged();
                reader.position = reader.end;
            }
        } while (reader.id != SEGMENT);
        segmentData = reader.data;
        segmentEnd = reader.end;
        cutShort = reader.clipped;
        // Only a file that is cut short, or never declared its length, may end in the middle of an element.
        reader.clipAt = cutShort || reader.unknownSize ? fileSize : -1;

        try {
            readDescription(progress);
        } catch (CutShortException error) {
            throw new MediaException("The file ends before its list of tracks. It may be only partly downloaded.");
        }
        if (!foundTracks) throw new MediaException("This file has no list of tracks.");
        readStatistics();
    }

    /** A reader with its own buffer, for use on any one thread. */
    EbmlReader newReader() {
        EbmlReader result = new EbmlReader(channel, fileSize);
        result.clipAt = reader.clipAt;
        return result;
    }

    double durationTicks() {
        return Double.isFinite(durationTicks) && durationTicks > 0 ? durationTicks : 0;
    }

    /** Playing time in milliseconds, or 0 if unknown. */
    long durationMillis() {
        return Math.round(durationTicks() * timestampScale / 1e6);
    }

    private void readDescription(Progress progress) throws IOException {
        firstCluster = segmentEnd;
        reader.position = segmentData;
        while (reader.position < segmentEnd) {
            reader.next(segmentEnd);
            if (reader.id == CLUSTER) {
                firstCluster = reader.start;
                break;
            }
            readTopLevel();
        }
        if (firstCluster == segmentEnd) return;

        // The rest, and the index, are normally listed in the table of contents.
        followSeekHeads();
        if (!foundTracks) visit(tracksAt, TRACKS);
        if (!foundInfo) visit(infoAt, INFO);
        if (foundTracks && foundInfo) return;

        reader.position = firstCluster;
        while (reader.position < segmentEnd && !(foundTracks && foundInfo)) {
            progress.update(-1);
            reader.next(segmentEnd);
            if (reader.id != CLUSTER) {
                readTopLevel();
            } else if (!reader.unknownSize) {
                reader.position = reader.end;
            } else {
                skipOpenCluster();
            }
        }
    }

    /** Handles the element whose header was just read, and moves past it. */
    private void readTopLevel() throws IOException {
        if (reader.unknownSize) throw reader.damaged();
        if (reader.clipped) throw new CutShortException();
        Element top = new Element(reader.id, reader.start, reader.data, reader.end);
        if (visited.add(top.start)) {
            if (top.id == INFO) {
                readInfo(top);
            } else if (top.id == TRACKS) {
                readTracks(top);
            } else if (top.id == SEEK_HEAD) {
                readSeekHead(top);
            } else if (top.id == ATTACHMENTS) {
                attachments.add(top);
            } else if (top.id == CUES) {
                cues = top.start;
            } else if (top.id == TAGS) {
                tagsAt = top.start;
            }
        }
        reader.position = top.end;
    }

    private void skipOpenCluster() throws IOException {
        while (reader.position < segmentEnd) {
            reader.next(segmentEnd);
            if (isSegmentChild(reader.id)) {
                reader.position = reader.start;
                return;
            }
            if (reader.unknownSize) throw reader.damaged();
            reader.position = reader.end;
        }
    }

    private void readSeekHead(Element seekHead) throws IOException {
        while (reader.position < seekHead.end) {
            Element seek = reader.element(seekHead.end);
            if (seek.id == 0x4DBB) {
                long id = 0, target = -1;
                while (reader.position < seek.end) {
                    Element child = reader.element(seek.end);
                    if (child.id == 0x53AB && child.size() <= 4) id = reader.number(child);
                    if (child.id == 0x53AC) target = reader.number(child);
                    reader.position = child.end;
                }
                if (target >= 0 && target < segmentEnd - segmentData) noteSeekEntry(id, segmentData + target);
            }
            reader.position = seek.end;
        }
    }

    private void noteSeekEntry(long id, long at) {
        if (id == INFO) infoAt = at;
        if (id == TRACKS) tracksAt = at;
        if (id == TAGS) tagsAt = at;
        if (id == CUES && cues < 0) cues = at;
        if ((id == SEEK_HEAD || id == ATTACHMENTS) && pendingSeekHeads.size() < 64) pendingSeekHeads.add(at);
    }

    /** Visits further tables of contents and any attachments that lie after the first cluster. */
    private void followSeekHeads() throws IOException {
        for (int i = 0; i < pendingSeekHeads.size(); i++) {
            long at = pendingSeekHeads.get(i);
            if (!visit(at, SEEK_HEAD)) visit(at, ATTACHMENTS);
        }
    }

    /** Reads the element at a position taken from the file, which may be wrong. */
    private boolean visit(long at, long id) throws IOException {
        if (at < 0) return false;
        try {
            reader.position = at;
            reader.next(segmentEnd);
            if (reader.id != id) return false;
            readTopLevel();
            return true;
        } catch (EbmlReader.DamagedException | CutShortException error) {
            return false;
        }
    }

    private void readInfo(Element info) throws IOException {
        long scale = timestampScale;
        while (reader.position < info.end) {
            Element child = reader.element(info.end);
            if (child.id == 0x2AD7B1) scale = reader.number(child);
            if (child.id == 0x4489) durationTicks = reader.decimal(child);
            if (child.id == 0x5741) writingApp = reader.string(child);
            if (child.id == 0x4461 && child.size() == 8) writingDate = date(reader.number(child));
            reader.position = child.end;
        }
        // One tick lasting more than a minute is not a real time scale.
        if (scale <= 0 || scale > 60_000_000_000L) throw reader.damaged();
        timestampScale = scale;
        foundInfo = true;
    }

    /** Formats a Matroska date, in nanoseconds since 2001, the way mkvmerge writes it in its tags. */
    private static String date(long nanos) {
        java.time.Instant instant = java.time.Instant.parse("2001-01-01T00:00:00Z")
                .plusSeconds(Math.floorDiv(nanos, 1_000_000_000L));
        return instant.toString().replace('T', ' ').replace("Z", "");
    }

    private void readTracks(Element list) throws IOException {
        if (foundTracks) return;
        while (reader.position < list.end) {
            Element child = reader.element(list.end);
            if (child.id == TRACK_ENTRY) readTrack(child);
            reader.position = child.end;
        }
        foundTracks = true;
    }

    private void readTrack(Element entry) throws IOException {
        Track track = new Track();
        track.entry = entry;
        Element contentEncodings = null;
        while (reader.position < entry.end) {
            Element child = reader.element(entry.end);
            switch ((int) child.id) {
                case 0xD7: track.number = reader.number(child); break;
                case 0x73C5: track.uid = reader.number(child); break;
                case 0x83: track.type = reader.number(child); break;
                case 0x86: track.codec = reader.string(child); break;
                case 0x536E: track.name = reader.string(child).trim(); break;
                case 0x22B59C: track.language = reader.string(child); break;
                case 0x22B59D: track.languageTag = reader.string(child); break;
                case 0x88: track.isDefault = reader.number(child) != 0; break;
                case 0x55AA: track.forced = reader.number(child) != 0; break;
                case 0x55AB: track.hearingImpaired = reader.number(child) != 0; break;
                case 0x55AF: track.commentary = reader.number(child) != 0; break;
                case 0x23E383: track.defaultDuration = reader.number(child); break;
                case 0x23314F: track.timeScale = reader.decimal(child); break;
                case 0x56AA: track.codecDelay = reader.number(child); break;
                case 0x63A2: track.codecPrivate = child; break;
                case 0x6D80: contentEncodings = child; break;
                case 0xE1: readAudio(track, child); break;
                default: break;
            }
            reader.position = child.end;
        }
        if (track.defaultDuration < 0) track.defaultDuration = 0;
        if (!(track.timeScale > 0) || Double.isInfinite(track.timeScale)) track.timeScale = 1;
        if (track.number > 0 && (track.type == MediaTrack.AUDIO || track.type == MediaTrack.SUBTITLE)) {
            if (track.type == MediaTrack.SUBTITLE && contentEncodings != null) {
                readEncodings(track, contentEncodings);
            }
            tracks.add(track);
        }
    }

    private void readAudio(Track track, Element audio) throws IOException {
        track.channels = 1;
        while (reader.position < audio.end) {
            Element child = reader.element(audio.end);
            if (child.id == 0x9F) track.channels = (int) Math.max(0, Math.min(255, reader.number(child)));
            reader.position = child.end;
        }
    }

    private void readEncodings(Track track, Element list) throws IOException {
        reader.position = list.data;
        while (reader.position < list.end) {
            Element entry = reader.element(list.end);
            if (entry.id == 0x6240) readEncoding(track, entry);
            reader.position = entry.end;
        }
        track.encodings.sort(Comparator.comparingLong((Encoding encoding) -> encoding.order).reversed());
    }

    private void readEncoding(Track track, Element entry) throws IOException {
        Encoding encoding = new Encoding();
        while (reader.position < entry.end) {
            Element child = reader.element(entry.end);
            if (child.id == 0x5031) encoding.order = reader.number(child);
            if (child.id == 0x5032) encoding.scope = reader.number(child);
            if (child.id == 0x5033 && reader.number(child) != 0) track.encrypted = true;
            if (child.id == 0x5035) track.encrypted = true;
            if (child.id == 0x5034) {
                reader.position = child.data;
                while (reader.position < child.end) {
                    Element property = reader.element(child.end);
                    if (property.id == 0x4254) encoding.algorithm = reader.number(property);
                    if (property.id == 0x4255) encoding.settings = reader.bytes(property);
                    reader.position = property.end;
                }
            }
            reader.position = child.end;
        }
        // The next encoding applies to these settings. Only a lossless container copy can keep that.
        if ((encoding.scope & 4) != 0) encoding.algorithm = -1;
        track.encodings.add(encoding);
    }

    /**
     * Reads the per-track totals that mkvmerge stores as tags. They are optional, so a problem here is
     * never an error. Totals count only if the program and date that wrote them also wrote this file;
     * other tools copy the tags into files that they do not describe.
     */
    private void readStatistics() throws IOException {
        if (tagsAt < 0) return;
        try {
            reader.position = tagsAt;
            Element tags = reader.element(segmentEnd);
            if (tags.id != TAGS || tags.size() > MAX_TAGS) return;
            while (reader.position < tags.end) {
                Element tag = reader.element(tags.end);
                if (tag.id == 0x7373) readTag(tag);
                reader.position = tag.end;
            }
        } catch (EbmlReader.DamagedException | CutShortException ignored) {
            // The tracks are still usable without their totals.
        }
    }

    private void readTag(Element tag) throws IOException {
        long uid = 0;
        String app = "", date = "", frames = "", size = "";
        while (reader.position < tag.end) {
            Element child = reader.element(tag.end);
            if (child.id == 0x63C0) {
                while (reader.position < child.end) {
                    Element target = reader.element(child.end);
                    if (target.id == 0x63C5) uid = reader.number(target);
                    reader.position = target.end;
                }
            } else if (child.id == 0x67C8) {
                String name = "", value = "";
                while (reader.position < child.end) {
                    Element part = reader.element(child.end);
                    if (part.id == 0x45A3) name = reader.string(part);
                    if (part.id == 0x4487 && part.size() < 256) value = reader.string(part);
                    reader.position = part.end;
                }
                switch (name) {
                    case "_STATISTICS_WRITING_APP": app = value; break;
                    case "_STATISTICS_WRITING_DATE_UTC": date = value; break;
                    case "NUMBER_OF_FRAMES": frames = value; break;
                    case "NUMBER_OF_BYTES": size = value; break;
                    default: break;
                }
            }
            reader.position = child.end;
        }
        if (uid == 0 || app.isEmpty() || date.isEmpty()) return;
        if (!app.equals(writingApp) || !date.equals(writingDate)) return;
        for (Track track : tracks) {
            if (track.uid != uid) continue;
            track.frameCount = count(frames);
            track.bytes = count(size);
        }
    }

    private static long count(String value) {
        try {
            return Math.max(-1, Long.parseLong(value.trim()));
        } catch (NumberFormatException error) {
            return -1;
        }
    }
}
