package com.dargeron.mkvtracks;

import com.dargeron.mkvtracks.EbmlReader.Element;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Writes one track, unchanged, into a Matroska file of its own.
 *
 * <p>If the destination can be revised, the first bytes of the file stay blank until everything else
 * is written. A file left behind by a crash or a full disk is therefore never mistaken for a whole one.
 */
final class MkvWriter {
    private static final byte[] APP_NAME = "MKV Track Extractor".getBytes(StandardCharsets.UTF_8);
    private static final int CONTENTS_SIZE = 100;
    private static final int SIGNATURE_SIZE = 4;

    private final Matroska video;
    private final MediaTrack track;
    private final TrackOutput output;
    private long segmentSizeAt, segmentData, contentsAt, infoAt, tracksAt, attachmentsAt = -1, cuesAt = -1;
    /** Pairs of cluster time and position. */
    private long[] index = new long[512];
    private int indexed;

    MkvWriter(Matroska video, Matroska.Track track, TrackOutput output) {
        this.video = video;
        this.track = track;
        this.output = output;
    }

    void begin(EbmlReader reader) throws IOException {
        byte[] ebml = video.webm ? matroskaHeader() : original(reader);
        if (output.canPatch()) Arrays.fill(ebml, 0, SIGNATURE_SIZE, (byte) 0);
        output.write(ebml);

        writeId(output, Matroska.SEGMENT);
        segmentSizeAt = output.position();
        output.write(new byte[] { 0x01, -1, -1, -1, -1, -1, -1, -1 });
        segmentData = output.position();
        contentsAt = output.position();
        writeVoid(output, CONTENTS_SIZE);

        infoAt = output.position();
        ByteArrayOutputStream info = new ByteArrayOutputStream();
        writeUInt(info, 0x2AD7B1, video.timestampScale);
        writeBytes(info, 0x4D80, APP_NAME);
        writeBytes(info, 0x5741, APP_NAME);
        if (video.durationTicks() > 0) {
            writeHeader(info, 0x4489, 8);
            writeBigEndian(info, Double.doubleToLongBits(video.durationTicks()), 8);
        }
        writeBytes(output, Matroska.INFO, info.toByteArray());

        tracksAt = output.position();
        Element entry = ((Matroska.Track) track).entry;
        writeHeader(output, Matroska.TRACKS, entry.end - entry.start);
        reader.copy(entry.start, entry.end, output, at -> {});
    }

    private byte[] original(EbmlReader reader) throws IOException {
        byte[] header = new byte[Math.toIntExact(Math.min(video.header.end - video.header.start, 64 * 1024))];
        if (header.length != video.header.end - video.header.start) return matroskaHeader();
        reader.position = video.header.start;
        reader.read(header, 0, header.length);
        return header;
    }

    /** WebM allows fewer codecs and elements than a copied track may need. */
    private static byte[] matroskaHeader() throws IOException {
        ByteArrayOutputStream fields = new ByteArrayOutputStream();
        writeUInt(fields, 0x4286, 1);
        writeUInt(fields, 0x42F7, 1);
        writeUInt(fields, 0x42F2, 4);
        writeUInt(fields, 0x42F3, 8);
        writeBytes(fields, 0x4282, "matroska".getBytes(StandardCharsets.US_ASCII));
        writeUInt(fields, 0x4287, 4);
        writeUInt(fields, 0x4285, 2);
        ByteArrayOutputStream header = new ByteArrayOutputStream();
        writeBytes(header, Matroska.EBML, fields.toByteArray());
        return header.toByteArray();
    }

    void attachment(EbmlReader reader, long start, long end, Matroska.Checkpoint checkpoint) throws IOException {
        if (attachmentsAt < 0) attachmentsAt = output.position();
        reader.copy(start, end, output, checkpoint);
    }

    /** Starts a cluster whose blocks, of the given total length, the caller then writes. */
    void cluster(long time, int firstBlockTime, long blockBytes) throws IOException {
        if (indexed + 2 > index.length) index = Arrays.copyOf(index, index.length * 2);
        index[indexed++] = Math.max(0, time + firstBlockTime);
        index[indexed++] = output.position() - segmentData;
        writeHeader(output, Matroska.CLUSTER, blockBytes + encodedSize(Matroska.TIMESTAMP, uintLength(time)));
        writeUInt(output, Matroska.TIMESTAMP, time);
    }

    void finish() throws IOException {
        cuesAt = output.position();
        ByteArrayOutputStream cues = new ByteArrayOutputStream();
        for (int i = 0; i < indexed; i += 2) {
            ByteArrayOutputStream positions = new ByteArrayOutputStream();
            writeUInt(positions, 0xF7, track.number);
            writeUInt(positions, 0xF1, index[i + 1]);
            ByteArrayOutputStream point = new ByteArrayOutputStream();
            writeUInt(point, 0xB3, index[i]);
            writeBytes(point, 0xB7, positions.toByteArray());
            writeBytes(cues, 0xBB, point.toByteArray());
        }
        writeBytes(output, Matroska.CUES, cues.toByteArray());
        if (!output.canPatch()) return;

        ByteArrayOutputStream size = new ByteArrayOutputStream();
        writeBigEndian(size, (output.position() - segmentData) | (1L << 56), 8);
        output.patch(segmentSizeAt, size.toByteArray());
        output.patch(contentsAt, contents());
        ByteArrayOutputStream signature = new ByteArrayOutputStream();
        writeId(signature, Matroska.EBML);
        output.patch(0, signature.toByteArray());
    }

    private byte[] contents() throws IOException {
        ByteArrayOutputStream entries = new ByteArrayOutputStream();
        seekEntry(entries, Matroska.INFO, infoAt);
        seekEntry(entries, Matroska.TRACKS, tracksAt);
        if (attachmentsAt >= 0) seekEntry(entries, Matroska.ATTACHMENTS, attachmentsAt);
        seekEntry(entries, Matroska.CUES, cuesAt);
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        writeBytes(result, Matroska.SEEK_HEAD, entries.toByteArray());
        writeVoid(result, CONTENTS_SIZE - result.size());
        return result.toByteArray();
    }

    private void seekEntry(OutputStream out, long id, long position) throws IOException {
        ByteArrayOutputStream entry = new ByteArrayOutputStream();
        writeHeader(entry, 0x53AB, 4);
        writeId(entry, id);
        writeHeader(entry, 0x53AC, 8);
        writeBigEndian(entry, position - segmentData, 8);
        writeBytes(out, 0x4DBB, entry.toByteArray());
    }

    // --- EBML primitives ---

    private static void writeVoid(OutputStream out, int total) throws IOException {
        out.write(0xEC);
        out.write(0x80 | (total - 2));
        out.write(new byte[total - 2]);
    }

    private static void writeBytes(OutputStream out, long id, byte[] data) throws IOException {
        writeHeader(out, id, data.length);
        out.write(data);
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

    static void writeHeader(OutputStream out, long id, long size) throws IOException {
        writeId(out, id);
        int length = sizeLength(size);
        writeBigEndian(out, size | (1L << (7 * length)), length);
    }

    static void writeUInt(OutputStream out, long id, long value) throws IOException {
        int length = uintLength(value);
        writeHeader(out, id, length);
        writeBigEndian(out, value, length);
    }

    static void writeBigEndian(OutputStream out, long value, int length) throws IOException {
        for (int shift = 8 * (length - 1); shift >= 0; shift -= 8) out.write((int) (value >>> shift));
    }
}
