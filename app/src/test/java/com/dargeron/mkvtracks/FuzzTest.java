package com.dargeron.mkvtracks;

import static com.dargeron.mkvtracks.MkvBuilder.*;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.util.Arrays;
import java.util.Random;

/** Broken files may fail with a message, but must never hang, exhaust memory or throw anything else. */
public class FuzzTest {
    private static final int ROUNDS = Integer.getInteger("mkv.fuzz.rounds", 3000);

    private static byte[] sample() {
        byte[] description = join(info(1_000_000), tracks(track(1, 17, "S_TEXT/UTF8"),
                track(2, 17, "S_TEXT/ASS", text(0x63A2, "[Script Info]\n[Events]\nFormat: Layer, Start, End, Text")),
                track(3, 2, "A_TEST"), track(4, 17, "S_HDMV/PGS"),
                track(5, 17, "S_TEXT/WEBVTT", element(0x6D80, element(0x6240, element(0x5034, uint(0x4254, 3), text(0x4255, "x")))))));
        byte[] cluster = join(time(1000), group(1, 0, 1000, "one"), group(2, 0, 100, "0,0,A,B,0,0,0,,{\\p1}x{\\p0}text"),
                simple(3, 0, new byte[90]), simple(4, 0, new byte[] { 0x16, 0, 2, 1, 1, (byte) 0x80, 0, 0 }),
                element(Matroska.BLOCK_GROUP, element(Matroska.BLOCK, blockBody(5, 1, 0, utf8("a <00:00:01.000>b"))),
                        element(Matroska.BLOCK_ADDITIONS, element(Matroska.BLOCK_MORE, element(Matroska.BLOCK_ADDITIONAL, utf8("line:0\nid"))))),
                element(Matroska.BLOCK_GROUP, element(Matroska.BLOCK,
                        blockBody(1, 20, 2, join(new byte[] { 2, 1, 1 }, utf8("abc"))))));
        long at = seekHead(0, 0).length + description.length;
        byte[] clusters = join(element(Matroska.CLUSTER, cluster), unsized(Matroska.CLUSTER, cluster));
        byte[] index = element(Matroska.CUES, cue(1000, 1, at, time(1000).length));
        long end = at + clusters.length;
        return file(seekHead(end, end + index.length), description, clusters, index,
                element(Matroska.TAGS, statistics(1, 1)));
    }

    @Test(timeout = 300_000)
    public void mutatedFiles() throws IOException {
        byte[] sample = sample();
        assertTrue(attempt(sample));
        Random random = new Random(20_26);
        int read = 0;
        for (int round = 0; round < ROUNDS; round++) {
            byte[] data = sample.clone();
            int changes = 1 + random.nextInt(6);
            for (int i = 0; i < changes; i++) {
                int at = random.nextInt(data.length);
                switch (random.nextInt(4)) {
                    case 0: data[at] = (byte) random.nextInt(256); break;
                    case 1: data[at] ^= (byte) (1 << random.nextInt(8)); break;
                    case 2: Arrays.fill(data, at, Math.min(data.length, at + 9), (byte) (random.nextBoolean() ? 0xFF : 0)); break;
                    default: System.arraycopy(sample, random.nextInt(sample.length - 9), data, Math.min(at, data.length - 9), 9);
                }
            }
            if (random.nextInt(4) == 0) data = Arrays.copyOf(data, 1 + random.nextInt(data.length));
            try {
                if (attempt(data)) read++;
            } catch (RuntimeException | Error error) {
                throw new AssertionError("Round " + round, error);
            }
        }
        assertTrue("Some damaged files should still open", read > ROUNDS / 10);
    }

    private static boolean attempt(byte[] data) throws IOException {
        try (FileChannel channel = channel(data)) {
            Matroska video;
            try {
                video = new Matroska(channel, percent -> {});
            } catch (IOException error) {
                assertTrue(error.getMessage() != null && !error.getMessage().isEmpty());
                return false;
            }
            Result result = extract(video, 2, "1.srt", "1.mks", "2.ass", "2.srt", "3.mka", "4.sup", "5.vtt", "5.srt");
            for (String message : result.failures.values()) assertTrue(message != null && !message.isEmpty());
            return true;
        }
    }
}
