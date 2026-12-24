package com.dargeron.mkvtracks;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/** Compares results with ffmpeg on a file that ffmpeg made. Skipped where ffmpeg is not installed. */
public class FfmpegComparisonTest {
    private File folder;

    @Before
    public void setUp() throws Exception {
        try {
            new ProcessBuilder("ffmpeg", "-version").redirectErrorStream(true).start().getInputStream().readAllBytes();
        } catch (IOException missing) {
            assumeTrue("ffmpeg is not installed", false);
        }
        folder = Files.createTempDirectory("ffmpeg").toFile();
        StringBuilder srt = new StringBuilder();
        for (int i = 1; i <= 40; i++) {
            srt.append(String.format("%d\n00:00:%02d,250 --> 00:00:%02d,900\n第 %d 行\nsecond line\n\n", i, i, i + 1, i));
        }
        Files.write(file("in.srt").toPath(), srt.toString().getBytes(StandardCharsets.UTF_8));
        String input = "-f lavfi -i testsrc2=s=320x180:r=24 -f lavfi -i sine=440:r=48000 -i in.srt -map 0 -map 1 -map 2 -map 2 "
                + "-t 45 -c:v mpeg4 -c:a aac -c:s:0 copy -c:s:1 ass ";
        ffmpeg(input + "seekable.mkv");
        // A live stream has clusters without sizes and no index.
        ffmpeg("-i seekable.mkv -map 0 -c copy -live 1 live.mkv");
    }

    @After
    public void tearDown() {
        if (folder == null) return;
        for (File file : folder.listFiles()) file.delete();
        folder.delete();
    }

    private File file(String name) {
        return new File(folder, name);
    }

    private String ffmpeg(String arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("ffmpeg", "-v", "error", "-y"));
        command.addAll(List.of(arguments.split(" ")));
        Process process = new ProcessBuilder(command).directory(folder).redirectErrorStream(true).start();
        process.getOutputStream().close();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(output, 0, process.waitFor());
        return output;
    }

    @Test
    public void exportsMatchFfmpeg() throws Exception {
        for (String name : new String[] { "seekable.mkv", "live.mkv" }) {
            MkvBuilder.Result result;
            try (FileChannel channel = FileChannel.open(file(name).toPath())) {
                result = MkvBuilder.extract(new Matroska(channel, percent -> {}), 2, "2.mka", "3.srt", "3.mks", "4.ass");
            }
            assertTrue(result.failures.toString(), result.failures.isEmpty());
            ffmpeg("-copyts -i " + name + " -map 0:2 -c copy reference.srt -map 0:3 -c copy reference.ass");
            assertEquals(read("reference.srt"), result.text("3.srt"));
            assertEquals(read("reference.ass").replace("\r\n", "\n"), result.text("4.ass"));
            Files.write(file("copy.mka").toPath(), result.files.get("2.mka"));
            Files.write(file("copy.mks").toPath(), result.files.get("3.mks"));
            assertEquals(ffmpeg("-copyts -i " + name + " -map 0:1 -c copy -f framemd5 -"),
                    ffmpeg("-copyts -i copy.mka -map 0:0 -c copy -f framemd5 -"));
            assertEquals(ffmpeg("-copyts -i " + name + " -map 0:2 -c copy -f framemd5 -"),
                    ffmpeg("-copyts -i copy.mks -map 0:0 -c copy -f framemd5 -"));
        }
    }

    private String read(String name) throws IOException {
        return new String(Files.readAllBytes(file(name).toPath()), StandardCharsets.UTF_8);
    }
}
