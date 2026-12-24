package com.dargeron.mkvtracks;

import static com.dargeron.mkvtracks.MkvBuilder.*;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.os.Looper;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.function.BooleanSupplier;

@RunWith(RobolectricTestRunner.class)
public class SessionTest {
    private static final String CUE = "1\n00:00:01,000 --> 00:00:02,000\n你好\n\n";
    private Context context;
    private ExtractionSession session;

    @Before
    public void setUp() throws IOException {
        context = RuntimeEnvironment.getApplication();
        FakeStorage.start();
        ExtractionSession.forgetForTest();
        session = ExtractionSession.get(context);
        Files.write(FakeStorage.file("Show.E01.mkv").toPath(), video());
    }

    @After
    public void tearDown() {
        ExtractionSession.forgetForTest();
    }

    private static byte[] video() {
        return file(info(1_000_000), tracks(track(1, 17, "S_TEXT/UTF8", text(0x22B59C, "chi")),
                        track(2, 17, "S_TEXT/ASS", text(0x63A2, "[Script Info]\n")), track(3, 2, "A_AAC")),
                element(Matroska.CLUSTER, time(1000), simple(3, 0, utf8("sound")), group(1, 0, 1000, "你好"),
                        group(2, 0, 1000, "0,0,Main,,0,0,0,,{\\i1}你好")));
    }

    private void waitFor(BooleanSupplier condition) {
        long limit = System.currentTimeMillis() + 20_000;
        while (!condition.getAsBoolean()) {
            if (System.currentTimeMillis() > limit) throw new AssertionError("Nothing happened in time");
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            Thread.yield();
        }
    }

    private void open() {
        session.open(FakeStorage.document("Show.E01.mkv"));
        waitFor(() -> session.job() == null);
        assertNotNull(String.valueOf(session.notice() == null ? "" : session.notice().details), session.video());
    }

    /** What Android does when it needs memory: everything in the process is gone, the files are not. */
    private void endProcess() {
        ExtractionSession.forgetForTest();
        session = ExtractionSession.get(context);
        waitFor(() -> session.job() == null);
    }

    private static String saved(String name) throws IOException {
        return new String(Files.readAllBytes(FakeStorage.file(name).toPath()), "UTF-8");
    }

    private static List<String> files() {
        String[] names = FakeStorage.root.list();
        Arrays.sort(names);
        return Arrays.asList(names);
    }

    @Test
    public void savesOneTrackUnderTheChosenName() throws IOException {
        open();
        session.saveAs(FakeStorage.newDocument("mine.srt"), 1, "srt");
        waitFor(() -> session.job() == null);
        assertEquals(CUE, saved("mine.srt"));
        assertEquals(Notice.Kind.SAVED, session.notice().kind);
        assertEquals("mine.srt", session.savedName(session.video().track(1)));
    }

    @Test
    public void savesMarkedTracksInOneFolder() throws IOException {
        for (boolean canRename : new boolean[] { true, false }) {
            FakeStorage.canRename = canRename;
            open();
            session.mark(session.video().tracks, true);
            session.saveMarked(FakeStorage.folder());
            waitFor(() -> session.job() == null);
            String again = canRename ? "" : " (1)";
            assertEquals(CUE, saved("Show.E01.track-1-chi" + again + ".srt"));
            assertEquals(CUE, saved("Show.E01.track-2-eng" + again + ".srt"));
            assertEquals(1, MkvBuilder.open(Files.readAllBytes(FakeStorage.file("Show.E01.track-3-eng" + again + ".mka").toPath())).tracks.size());
            assertEquals("In Movies/Show", session.notice().body);
            assertTrue(session.marked().isEmpty());
        }
        assertEquals(7, files().size());
    }

    @Test
    public void choicesSurviveTheEndOfTheProcess() {
        open();
        session.mark(session.tracks(false), true);
        session.choose(Formats.Choice.ORIGINAL);
        endProcess();
        assertEquals("Show.E01.mkv", session.video().name);
        assertEquals(2, session.marked().size());
        assertEquals(Formats.Choice.ORIGINAL, session.choice());
    }

    @Test
    public void interruptedSaveCanBeContinued() throws IOException {
        open();
        // The state on disk after a process ended while it was writing the second of two files.
        Job job = Job.saveInFolder(FakeStorage.folder());
        Job.Item first = new Job.Item(1, "srt", "first.srt", null);
        first.state = Job.State.SAVED;
        FakeStorage.newDocument("second.mka.part");
        job.items.add(first);
        job.items.add(new Job.Item(3, "mka", "second.mka", FakeStorage.document("second.mka.part")));
        new SessionStore(context).writeJob(job);

        endProcess();
        assertEquals(Notice.Kind.INTERRUPTED, session.notice().kind);
        session.mark(session.tracks(true), true);
        assertEquals("An unrelated tap keeps the offer", Notice.Kind.INTERRUPTED, session.notice().kind);
        session.continueSaving();
        waitFor(() -> session.job() == null);
        assertEquals(Notice.Kind.SAVED, session.notice().kind);
        assertTrue(files().contains("second.mka"));
        assertFalse(files().contains("first.srt"));
        assertFalse("The incomplete file is gone", files().contains("second.mka.part"));
        endProcess();
        assertEquals(Notice.Kind.SAVED, session.notice().kind);
    }

    @Test
    public void discardingAnInterruptedSaveDeletesItsIncompleteFile() throws IOException {
        open();
        Job job = Job.saveAs();
        job.items.add(new Job.Item(3, "mka", "half.mka", FakeStorage.newDocument("half.mka")));
        new SessionStore(context).writeJob(job);
        endProcess();
        session.dismissNotice();
        waitFor(() -> !files().contains("half.mka"));
        assertNull(session.notice());
    }

    @Test
    public void missingVideoIsReportedAfterARestart() {
        open();
        assertTrue(FakeStorage.file("Show.E01.mkv").delete());
        endProcess();
        assertNull(session.video());
        assertTrue(session.notice().title.contains("Show.E01.mkv"));
        endProcess();
        assertNull(session.video());
    }

    @Test
    public void failedSaveLeavesNoFileAndOffersAnotherPlace() throws IOException {
        open();
        FakeStorage.refuseWrites = true;
        session.saveAs(FakeStorage.newDocument("mine.srt"), 1, "srt");
        waitFor(() -> session.job() == null);
        assertEquals(List.of("Show.E01.mkv"), files());
        assertEquals(Notice.Action.SAVE_ELSEWHERE, session.notice().action);
        assertEquals(1, session.marked().size());
        assertFalse(session.notice().body, session.notice().body.contains("Exception"));
    }

    @Test
    public void cancellingLeavesNoFile() throws IOException {
        open();
        session.mark(session.video().tracks, true);
        session.saveMarked(FakeStorage.folder());
        session.cancel();
        waitFor(() -> session.job() == null);
        for (String name : files()) assertFalse(name, name.endsWith(".part"));
    }

    @Test
    public void pickerAnswerWaitsForTheVideoAfterARestart() throws IOException {
        open();
        ExtractionSession.forgetForTest();
        session = ExtractionSession.get(context);
        session.saveAs(FakeStorage.newDocument("late.srt"), 1, "srt");
        waitFor(() -> session.job() == null && session.notice() != null);
        assertEquals(CUE, saved("late.srt"));
    }

    @Test
    public void incompleteVideoIsAnnounced() throws IOException {
        byte[] whole = video();
        Files.write(FakeStorage.file("Show.E01.mkv").toPath(), Arrays.copyOf(whole, whole.length - 10));
        open();
        assertEquals(Notice.Kind.INFO, session.notice().kind);
        session.saveAs(FakeStorage.newDocument("mine.srt"), 1, "srt");
        waitFor(() -> session.job() == null);
        assertEquals(Notice.Kind.PARTLY_SAVED, session.notice().kind);
        assertEquals(CUE, saved("mine.srt"));
    }

    @Test
    public void unreadableFileGetsAPlainMessage() throws IOException {
        Files.write(FakeStorage.file("cut.mkv").toPath(), header());
        session.open(FakeStorage.document("cut.mkv"));
        waitFor(() -> session.job() == null);
        assertNull(session.video());
        assertEquals(Notice.Kind.PROBLEM, session.notice().kind);
    }

    @Test
    public void leftoverPrivateFilesAreRemoved() throws IOException {
        File old = new File(context.getCacheDir(), "mkv-input-123.tmp");
        assertTrue(old.createNewFile());
        open();
        waitFor(() -> !old.exists());
    }
}
