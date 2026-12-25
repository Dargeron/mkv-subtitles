package com.dargeron.mkvtracks;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Builds small Matroska files byte by byte, including ones that no normal program would write. */
final class MkvBuilder {
    static byte[] join(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) out.write(part, 0, part.length);
        return out.toByteArray();
    }

    static byte[] bigEndian(long value, int length) {
        byte[] result = new byte[length];
        for (int i = 0; i < length; i++) result[i] = (byte) (value >>> (8 * (length - 1 - i)));
        return result;
    }

    static byte[] id(long id) {
        return bigEndian(id, id > 0xFFFFFF ? 4 : id > 0xFFFF ? 3 : id > 0xFF ? 2 : 1);
    }

    static byte[] element(long id, byte[]... data) {
        byte[] body = join(data);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            MkvWriter.writeHeader(out, id, body.length);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
        return join(out.toByteArray(), body);
    }

    /** The same element with an eight-byte size field. */
    static byte[] longSized(long id, byte[]... data) {
        byte[] body = join(data);
        return join(id(id), bigEndian(body.length | (1L << 56), 8), body);
    }

    static byte[] unsized(long id, byte[]... data) {
        return join(id(id), bigEndian(0x01FFFFFFFFFFFFFFL, 8), join(data));
    }

    static byte[] uint(long id, long value) {
        int length = 1;
        while (length < 8 && value >>> (8 * length) != 0) length++;
        return element(id, bigEndian(value, length));
    }

    static byte[] text(long id, String value) {
        return element(id, value.getBytes(StandardCharsets.UTF_8));
    }

    static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    static byte[] header() {
        return element(Matroska.EBML, uint(0x4286, 1), text(0x4282, "matroska"));
    }

    static byte[] info(long scale) {
        return element(Matroska.INFO, uint(0x2AD7B1, scale), text(0x5741, "writer"),
                element(0x4461, bigEndian(0, 8)));
    }

    static byte[] track(long number, long type, String codec, byte[]... more) {
        return element(0xAE, uint(0xD7, number), uint(0x73C5, 1000 + number), uint(0x83, type),
                text(0x86, codec), join(more));
    }

    static byte[] tracks(byte[]... entries) {
        return element(Matroska.TRACKS, entries);
    }

    static byte[] time(long value) {
        return uint(Matroska.TIMESTAMP, value);
    }

    static byte[] blockBody(long track, int relative, int flags, byte[] payload) {
        return join(new byte[] { (byte) (0x80 | track) }, bigEndian(relative, 2), new byte[] { (byte) flags }, payload);
    }

    static byte[] simple(long track, int relative, byte[] payload) {
        return element(Matroska.SIMPLE_BLOCK, blockBody(track, relative, 0x80, payload));
    }

    static byte[] group(long track, int relative, long duration, byte[] payload) {
        return element(Matroska.BLOCK_GROUP,
                element(Matroska.BLOCK, blockBody(track, relative, 0, payload)),
                uint(Matroska.BLOCK_DURATION, duration));
    }

    static byte[] group(long track, int relative, long duration, String payload) {
        return group(track, relative, duration, utf8(payload));
    }

    /** Totals in the form that mkvmerge stores them. They match {@link #info}. */
    static byte[] statistics(long track, long frames) {
        return element(0x7373, element(0x63C0, uint(0x63C5, 1000 + track)),
                simpleTag("_STATISTICS_WRITING_APP", "writer"),
                simpleTag("_STATISTICS_WRITING_DATE_UTC", "2001-01-01 00:00:00"),
                simpleTag("NUMBER_OF_FRAMES", Long.toString(frames)));
    }

    static byte[] simpleTag(String name, String value) {
        return element(0x67C8, text(0x45A3, name), text(0x4487, value));
    }

    static byte[] cue(long time, long track, long cluster, long relative) {
        return element(0xBB, uint(0xB3, time), element(0xB7, uint(0xF7, track), uint(0xF1, cluster),
                relative < 0 ? new byte[0] : uint(0xF0, relative)));
    }

    /** A table of contents of fixed length, so that it can come before what it points to. */
    static byte[] seekHead(long cues, long tags) {
        return element(Matroska.SEEK_HEAD,
                element(0x4DBB, element(0x53AB, id(Matroska.CUES)), element(0x53AC, bigEndian(cues, 8))),
                element(0x4DBB, element(0x53AB, id(Matroska.TAGS)), element(0x53AC, bigEndian(tags, 8))));
    }

    static byte[] file(byte[]... segmentChildren) {
        return join(header(), element(Matroska.SEGMENT, segmentChildren));
    }

    /** What an extraction produced. */
    static final class Result {
        final Map<String, byte[]> files = new LinkedHashMap<>();
        final Map<String, String> failures = new LinkedHashMap<>();
        String method;
        boolean endedEarly;

        String text(String key) {
            byte[] data = files.get(key);
            if (data == null) throw new AssertionError(key + " is missing. Failures: " + failures);
            return new String(data, StandardCharsets.UTF_8);
        }
    }

    static Matroska open(byte[] data) throws IOException {
        return new Matroska(channel(data), percent -> {});
    }

    static FileChannel channel(byte[] data) throws IOException {
        Path file = Files.createTempFile("mkv-test", ".mkv");
        Files.write(file, data);
        return FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.DELETE_ON_CLOSE);
    }

    /** Extracts tracks written as "number.extension". */
    static Result extract(byte[] data, String... wanted) throws IOException {
        try (FileChannel channel = channel(data)) {
            return extract(new Matroska(channel, percent -> {}), 1, wanted);
        }
    }

    static Result extract(Matroska video, int threads, String... wanted) throws IOException {
        BlockFinder finder = new BlockFinder(video, threads);
        List<Extraction.Request> requests = new ArrayList<>();
        for (String name : wanted) {
            int dot = name.indexOf('.');
            for (Matroska.Track track : video.tracks) {
                if (track.number == Long.parseLong(name.substring(0, dot))) {
                    requests.add(new Extraction.Request(track, name.substring(dot + 1)));
                }
            }
        }
        Result result = new Result();
        Map<Extraction.Request, ByteArrayOutputStream> open = new LinkedHashMap<>();
        new Extraction(video, finder, new Extraction.Handler() {
            @Override
            public TrackOutput open(Extraction.Request request) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                open.put(request, bytes);
                return new TrackOutput(bytes, null);
            }

            @Override
            public void saved(Extraction.Request request) {
                result.files.put(request.track.number + "." + request.extension, open.get(request).toByteArray());
            }

            @Override
            public void failed(Extraction.Request request, IOException error) {
                result.failures.put(request.track.number + "." + request.extension, error.getMessage());
            }
        }, percent -> {}).run(requests);
        result.method = finder.method;
        result.endedEarly = finder.endedEarly();
        return result;
    }
}
