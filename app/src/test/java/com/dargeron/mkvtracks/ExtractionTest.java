package com.dargeron.mkvtracks;

import static com.dargeron.mkvtracks.MkvBuilder.*;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.dargeron.mkvtracks.MkvBuilder.Result;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.DeflaterOutputStream;

public class ExtractionTest {
    private static final long MS = 1_000_000;
    private static final byte[] SRT_TRACK = track(1, 17, "S_TEXT/UTF8");

    private static final String FIRST_CUE = "1\n00:00:01,000 --> 00:00:02,000\n你好\n\n";
    private static final String TWO_CUES = FIRST_CUE + "2\n00:00:01,500 --> 00:00:03,000\noverlap\n\n";

    private static byte[] twoCueCluster(boolean unsized) {
        byte[][] parts = { time(1000), group(1, 0, 1000, "你好"), group(1, 500, 1500, "overlap") };
        return unsized ? unsized(Matroska.CLUSTER, parts) : element(Matroska.CLUSTER, parts);
    }

    @Test
    public void overlappingCuesKeepTheirTimes() throws IOException {
        assertEquals(TWO_CUES, extract(file(info(MS), tracks(SRT_TRACK), twoCueCluster(false)), "1.srt").text("1.srt"));
    }

    @Test
    public void clustersAndSegmentWithoutSizes() throws IOException {
        byte[] file = join(header(), unsized(Matroska.SEGMENT, info(MS), tracks(SRT_TRACK),
                twoCueCluster(true), unsized(Matroska.CLUSTER, time(9000), group(1, 0, 1000, "later")),
                element(Matroska.TAGS)));
        Result result = extract(file, "1.srt");
        assertEquals(TWO_CUES + "3\n00:00:09,000 --> 00:00:10,000\nlater\n\n", result.text("1.srt"));
        assertFalse(result.endedEarly);
    }

    @Test
    public void eightByteSizesAndVoidElements() throws IOException {
        byte[] filler = element(0xEC, new byte[300]);
        byte[] file = join(header(), longSized(Matroska.SEGMENT, filler, longSized(Matroska.INFO, uint(0x2AD7B1, MS)),
                filler, longSized(Matroska.TRACKS, SRT_TRACK),
                longSized(Matroska.CLUSTER, filler, time(1000), filler,
                        longSized(Matroska.BLOCK_GROUP, filler,
                                longSized(Matroska.BLOCK, blockBody(1, 0, 0, utf8("你好"))),
                                uint(Matroska.BLOCK_DURATION, 1000)))));
        assertEquals(FIRST_CUE, extract(file, "1.srt").text("1.srt"));
    }

    @Test
    public void clusterTimeMayFollowItsBlocks() throws IOException {
        byte[] file = file(info(MS), tracks(SRT_TRACK),
                element(Matroska.CLUSTER, group(1, 0, 1000, "你好"), time(1000)));
        assertEquals(FIRST_CUE, extract(file, "1.srt").text("1.srt"));
    }

    @Test
    public void otherTimeScales() throws IOException {
        byte[] file = file(info(MS / 10), tracks(SRT_TRACK),
                element(Matroska.CLUSTER, time(5000), group(1, 5000, 10000, "你好")));
        assertEquals(FIRST_CUE, extract(file, "1.srt").text("1.srt"));
    }

    @Test
    public void missingDurationsLastUntilTheNextCue() throws IOException {
        byte[] file = file(info(MS), tracks(SRT_TRACK), element(Matroska.CLUSTER, time(1000),
                simple(1, 0, utf8("a")), simple(1, 700, utf8("b")), simple(1, 900, utf8("")), simple(1, 1000, utf8("c"))));
        assertEquals("1\n00:00:01,000 --> 00:00:01,700\na\n\n2\n00:00:01,700 --> 00:00:01,900\nb\n\n"
                + "3\n00:00:02,000 --> 00:00:04,000\nc\n\n", extract(file, "1.srt").text("1.srt"));
    }

    @Test
    public void everyKindOfLacing() throws IOException {
        byte[] first = new byte[300];
        Arrays.fill(first, (byte) 'x');
        byte[] frames = join(first, utf8("yy"), utf8("zzz"));
        // Xiph: 300 is 255 + 45. EBML: 300 absolute in two bytes, then -298 as a signed difference.
        byte[] xiph = join(new byte[] { 2, (byte) 255, 45, 2 }, frames);
        byte[] ebml = join(new byte[] { 2, 0x41, 0x2C }, bigEndian(0x4000 | (8191 - 298), 2), frames);
        byte[] fixed = join(new byte[] { 2 }, utf8("aabbcc"));
        byte[] file = file(info(MS), tracks(SRT_TRACK), element(Matroska.CLUSTER, time(0),
                lacedGroup(0, 0x02, xiph), lacedGroup(3000, 0x06, ebml), lacedGroup(6000, 0x04, fixed)));
        String text = extract(file, "1.srt").text("1.srt");
        String x = new String(first, StandardCharsets.UTF_8);
        for (String expected : new String[] {
                "1\n00:00:00,000 --> 00:00:01,000\n" + x, "2\n00:00:01,000 --> 00:00:02,000\nyy\n",
                "3\n00:00:02,000 --> 00:00:03,000\nzzz\n", "4\n00:00:03,000 --> 00:00:04,000\n" + x,
                "5\n00:00:04,000 --> 00:00:05,000\nyy\n", "7\n00:00:06,000 --> 00:00:07,000\naa\n",
                "9\n00:00:08,000 --> 00:00:09,000\ncc\n" }) {
            assertTrue(expected, text.contains(expected));
        }
    }

    private static byte[] lacedGroup(int relative, int flags, byte[] payload) {
        return element(Matroska.BLOCK_GROUP, element(Matroska.BLOCK, blockBody(1, relative, flags, payload)),
                uint(Matroska.BLOCK_DURATION, 3000));
    }

    @Test
    public void zlibAndHeaderStrippingCombined() throws IOException {
        // Written: strip "Hello " first (order 0), then deflate (order 1). Reading reverses that.
        byte[] encodings = element(0x6D80,
                element(0x6240, uint(0x5031, 0), element(0x5034, uint(0x4254, 3), text(0x4255, "Hello "))),
                element(0x6240, uint(0x5031, 1), element(0x5034, uint(0x4254, 0))));
        ByteArrayOutputStream deflated = new ByteArrayOutputStream();
        try (DeflaterOutputStream out = new DeflaterOutputStream(deflated)) {
            out.write(utf8("world"));
        }
        byte[] file = file(info(MS), tracks(track(1, 17, "S_TEXT/UTF8", encodings)),
                element(Matroska.CLUSTER, time(1000), group(1, 0, 1000, deflated.toByteArray())));
        assertTrue(extract(file, "1.srt").text("1.srt").contains("Hello world\n"));
    }

    @Test
    public void assFieldsFollowTheScriptsOwnOrder() throws IOException {
        String script = "[Script Info]\nScriptType: v4.00+\n\n[Events]\n"
                + "Format: Start, End, Layer, Name, Style, Text\n\n[Fonts]\nfontname: a.ttf";
        byte[] file = file(info(MS), tracks(track(1, 17, "S_TEXT/ASS", text(0x63A2, script))),
                element(Matroska.CLUSTER, time(1000),
                        group(1, 0, 1005, "1,3,Sign,Bob,0,0,0,,second, with comma"),
                        group(1, 500, 500, "0,0,Main,Ann,0,0,0,,first")));
        assertEquals("[Script Info]\nScriptType: v4.00+\n\n[Events]\n"
                + "Format: Start, End, Layer, Name, Style, Text\n"
                + "Dialogue: 0:00:01.50,0:00:02.00,0,Ann,Main,first\n"
                + "Dialogue: 0:00:01.00,0:00:02.01,3,Bob,Sign,second, with comma\n"
                + "\n[Fonts]\nfontname: a.ttf\n", extract(file, "1.ass").text("1.ass"));
    }

    @Test
    public void ssaUsesMarkedAndGetsMissingEventsSection() throws IOException {
        byte[] file = file(info(MS), tracks(track(1, 17, "S_TEXT/SSA", text(0x63A2, "[Script Info]\nScriptType: v4.00"))),
                element(Matroska.CLUSTER, time(1000), group(1, 0, 1000, "0,0,Main,,0,0,0,,{\\b1}你好\\Nthere")));
        Result result = extract(file, "1.ssa", "1.srt");
        assertEquals("[Script Info]\nScriptType: v4.00\n\n[Events]\n"
                + "Format: Marked, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n"
                + "Dialogue: Marked=0,0:00:01.00,0:00:02.00,Main,,0,0,0,,{\\b1}你好\\Nthere\n", result.text("1.ssa"));
        assertEquals("1\n00:00:01,000 --> 00:00:02,000\n你好\nthere\n\n", result.text("1.srt"));
    }

    @Test
    public void textInAnotherEncodingKeepsItsBytes() throws IOException {
        byte[] gbk = "中文字幕".getBytes(Charset.forName("GBK"));
        byte[] file = file(info(MS), tracks(SRT_TRACK), element(Matroska.CLUSTER, time(1000), group(1, 0, 1000, gbk)));
        byte[] saved = extract(file, "1.srt").files.get("1.srt");
        assertEquals("1\n00:00:01,000 --> 00:00:02,000\n中文字幕\n\n", new String(saved, Charset.forName("GBK")));
    }

    @Test
    public void blankLinesInsideACueAreRemoved() throws IOException {
        byte[] file = file(info(MS), tracks(SRT_TRACK),
                element(Matroska.CLUSTER, time(1000), group(1, 0, 1000, "\r\na\r\n\r\n  \r\nb\r\n")));
        assertEquals("1\n00:00:01,000 --> 00:00:02,000\na\nb\n\n", extract(file, "1.srt").text("1.srt"));
    }

    @Test
    public void tracksAfterTheClustersAreFound() throws IOException {
        byte[] file = file(twoCueCluster(false), info(MS), tracks(SRT_TRACK));
        assertEquals(TWO_CUES, extract(file, "1.srt").text("1.srt"));
    }

    // --- The index ---

    /** Two clusters with three lines, and an index that lists the given ones. */
    private static byte[] indexedFile(long claimedFrames, boolean relative, int... listed) {
        byte[] first = join(time(1000), simple(2, 0, new byte[5000]), group(1, 0, 1000, "one"), group(1, 0, 1000, "twin"));
        byte[] second = join(time(5000), simple(2, 0, new byte[5000]), group(1, 0, 1000, "three"));
        byte[] description = join(info(MS), tracks(SRT_TRACK, track(2, 1, "V_TEST")));
        int seekLength = seekHead(0, 0).length;
        long firstAt = seekLength + description.length;
        byte[] clusters = join(element(Matroska.CLUSTER, first), element(Matroska.CLUSTER, second));
        long secondAt = firstAt + element(Matroska.CLUSTER, first).length;
        long lead = join(time(1000), simple(2, 0, new byte[5000])).length;
        byte[][] all = { cue(1000, 1, firstAt, relative ? lead : -1),
                cue(1000, 1, firstAt, relative ? lead + group(1, 0, 1000, "one").length : -1),
                cue(5000, 1, secondAt, relative ? lead : -1) };
        List<byte[]> cues = new ArrayList<>();
        for (int i : listed) cues.add(all[i]);
        byte[] index = element(Matroska.CUES, cues.toArray(new byte[0][]));
        long cuesAt = firstAt + clusters.length;
        return file(seekHead(cuesAt, cuesAt + index.length), description, clusters, index,
                element(Matroska.TAGS, statistics(1, claimedFrames)));
    }

    private static final String THREE_LINES = "1\n00:00:01,000 --> 00:00:02,000\none\n\n"
            + "2\n00:00:01,000 --> 00:00:02,000\ntwin\n\n3\n00:00:05,000 --> 00:00:06,000\nthree\n\n";

    @Test
    public void completeIndexIsUsed() throws IOException {
        Result result = extract(indexedFile(3, true, 0, 1, 2), "1.srt");
        assertEquals("index", result.method);
        assertEquals(THREE_LINES, result.text("1.srt"));
    }

    @Test
    public void incompleteOrDoubtfulIndexIsNotTrusted() throws IOException {
        for (byte[] file : new byte[][] {
                indexedFile(3, true, 0, 2),      // The twin line is not listed.
                indexedFile(2, true, 0, 1, 2),   // The totals are wrong.
                indexedFile(3, true, 0, 0, 2),   // One entry is repeated.
                indexedFile(3, false, 0, 1, 2),  // No positions inside the clusters.
                indexedFile(2, true, 0, 2),      // The index and the totals agree, and both miss a line.
                indexedFile(1, true, 0),         // The same, for a whole cluster at the end.
                indexedFile(3, true) }) {
            Result result = extract(file, "1.srt");
            assertEquals("walk", result.method);
            assertEquals(THREE_LINES, result.text("1.srt"));
        }
    }

    @Test
    public void totalsFromAnotherProgramAreIgnored() throws IOException {
        byte[] file = file(info(MS), tracks(SRT_TRACK), twoCueCluster(false), element(Matroska.TAGS,
                element(0x7373, element(0x63C0, uint(0x63C5, 1001)), simpleTag("_STATISTICS_WRITING_APP", "someone else"),
                        simpleTag("_STATISTICS_WRITING_DATE_UTC", "2001-01-01 00:00:00"), simpleTag("NUMBER_OF_FRAMES", "2"))));
        try (FileChannel channel = channel(file)) {
            assertEquals(-1, new Matroska(channel, percent -> {}).tracks.get(0).frameCount);
        }
    }

    @Test
    public void severalThreadsFindTheSameBlocks() throws IOException {
        List<byte[]> clusters = new ArrayList<>();
        List<byte[]> cues = new ArrayList<>();
        byte[] description = join(info(MS), tracks(SRT_TRACK, track(2, 1, "V_TEST"), track(3, 2, "A_TEST")));
        long at = seekHead(0, 0).length + description.length;
        for (int i = 0; i < 40; i++) {
            byte[] cluster = element(Matroska.CLUSTER, time(i * 1000L), simple(2, 0, new byte[700_000]),
                    simple(3, 0, new byte[] { (byte) i, 1 }), group(1, 1, 500, "line " + i), simple(3, 20, new byte[] { (byte) i, 2 }));
            cues.add(cue(i * 1000L, 2, at, -1));
            clusters.add(cluster);
            at += cluster.length;
        }
        byte[] index = element(Matroska.CUES, cues.toArray(new byte[0][]));
        byte[] all = join(clusters.toArray(new byte[0][]));
        byte[] good = file(seekHead(at, at + index.length), description, all, index, element(Matroska.TAGS));
        // An index that points into the middle of a video frame must not change the result.
        cues.set(25, cue(25_000, 2, at - 9_000_000, -1));
        byte[] bad = file(seekHead(at, at + index.length), description, all,
                element(Matroska.CUES, cues.toArray(new byte[0][])), element(Matroska.TAGS));
        for (byte[] file : new byte[][] { good, bad }) {
            try (FileChannel channel = channel(file)) {
                Result one = extract(new Matroska(channel, percent -> {}), 1, "1.srt", "3.mka");
                Result four = extract(new Matroska(channel, percent -> {}), 4, "1.srt", "3.mka");
                Result subtitleOnly = extract(new Matroska(channel, percent -> {}), 4, "1.srt");
                assertEquals("parallel walk", subtitleOnly.method);
                assertEquals(one.text("1.srt"), subtitleOnly.text("1.srt"));
                assertEquals(one.text("1.srt"), four.text("1.srt"));
                assertTrue(one.text("1.srt").contains("40\n00:00:39,001 --> 00:00:39,501\nline 39\n"));
                assertArrayEquals(one.files.get("3.mka"), four.files.get("3.mka"));
            }
        }
    }

    // --- Files that are not whole ---

    @Test
    public void truncatedFileGivesWhatItHoldsAndSaysSo() throws IOException {
        byte[] last = element(Matroska.CLUSTER, time(9000), group(1, 0, 1000, "lost"));
        byte[] whole = file(info(MS), tracks(SRT_TRACK), twoCueCluster(false), last);
        for (int cut = 1; cut <= last.length; cut++) {
            byte[] part = Arrays.copyOf(whole, whole.length - cut);
            Result result = extract(part, "1.srt");
            assertTrue(result.endedEarly);
            assertEquals(TWO_CUES, result.text("1.srt"));
        }
    }

    @Test
    public void damageInTheMiddleIsAnError() throws IOException {
        byte[] file = file(info(MS), tracks(SRT_TRACK), twoCueCluster(false), new byte[4000], twoCueCluster(false));
        Result result = extract(file, "1.srt");
        assertTrue(result.files.isEmpty());
        assertTrue(result.failures.get("1.srt"), result.failures.get("1.srt").contains("damaged or only partly downloaded"));
    }

    @Test
    public void emptyTrackDoesNotStopTheOthers() throws IOException {
        byte[] file = file(info(MS), tracks(SRT_TRACK, track(2, 17, "S_TEXT/UTF8"), track(3, 2, "A_TEST")), twoCueCluster(false));
        Result result = extract(file, "3.mka", "2.srt", "1.srt");
        assertEquals(TWO_CUES, result.text("1.srt"));
        assertEquals(2, result.failures.size());
    }

    @Test
    public void otherFilesAreRejected() {
        assertThrows(IOException.class, () -> open(utf8("RIFF....AVI LIST")));
        assertThrows(IOException.class, () -> open(header()));
        assertThrows(IOException.class, () -> open(file(info(MS), twoCueCluster(false))));
    }

    // --- Output files ---

    @Test
    public void copiedTracksCanBeReadBackAndHaveAnIndex() throws IOException {
        byte[] file = file(info(MS), tracks(SRT_TRACK, track(3, 2, "A_TEST")),
                element(Matroska.CLUSTER, time(1000), simple(3, 0, utf8("aa")), group(1, 0, 1000, "你好"), simple(3, 9, utf8("bb"))),
                element(Matroska.ATTACHMENTS, new byte[50]),
                element(Matroska.CLUSTER, time(2000), group(1, 0, 1000, "again"), simple(3, 0, utf8("cc"))));
        for (boolean seekable : new boolean[] { true, false }) {
            for (String name : new String[] { "1.mks", "3.mka" }) {
                byte[] copy = save(file, name, seekable);
                try (FileChannel channel = channel(copy)) {
                    Matroska video = new Matroska(channel, percent -> {});
                    assertEquals(1, video.tracks.size());
                    assertEquals(seekable, video.cues > 0);
                    assertEquals(name.equals("1.mks") ? 1 : 0, video.attachments.size());
                    if (name.equals("1.mks")) {
                        assertTrue(extract(video, 1, "1.srt").text("1.srt").contains("2\n00:00:02,000 --> 00:00:03,000\nagain"));
                    }
                }
            }
        }
    }

    @Test
    public void unfinishedCopyIsNotAPlayableFile() throws IOException {
        File file = File.createTempFile("partial", ".mka");
        try (FileChannel channel = channel(file(info(MS), tracks(track(3, 2, "A_TEST")), element(Matroska.CLUSTER)));
             FileOutputStream out = new FileOutputStream(file)) {
            Matroska video = new Matroska(channel, percent -> {});
            TrackOutput output = new TrackOutput(out, out.getChannel());
            MkvWriter writer = new MkvWriter(video, video.tracks.get(0), output);
            writer.begin(video.newReader());
            output.flush();
            assertThrows(IOException.class, () -> open(Files.readAllBytes(file.toPath())));
            writer.finish();
            assertEquals(1, open(Files.readAllBytes(file.toPath())).tracks.size());
        } finally {
            file.delete();
        }
    }

    private static byte[] save(byte[] source, String name, boolean seekable) throws IOException {
        File file = File.createTempFile("copy", ".mkv");
        try (FileChannel channel = channel(source)) {
            Matroska video = new Matroska(channel, percent -> {});
            Matroska.Track track = video.tracks.get(name.startsWith("1") ? 0 : 1);
            new Extraction(video, new BlockFinder(video, 1), new Extraction.Handler() {
                @Override
                public TrackOutput open(Extraction.Request request) throws IOException {
                    FileOutputStream out = new FileOutputStream(file);
                    return new TrackOutput(out, seekable ? out.getChannel() : null);
                }

                @Override
                public void saved(Extraction.Request request) {}

                @Override
                public void failed(Extraction.Request request, IOException error) {
                    throw new AssertionError(error);
                }
            }, percent -> {}).run(List.of(new Extraction.Request(track, name.substring(2))));
            return Files.readAllBytes(file.toPath());
        } finally {
            file.delete();
        }
    }
}
