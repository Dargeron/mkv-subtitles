package com.dargeron.mkvtracks;

import static com.dargeron.mkvtracks.MkvBuilder.*;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Insets;
import android.os.Bundle;
import android.os.Looper;
import android.view.View;
import android.view.WindowInsets;
import android.widget.TextView;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.GraphicsMode;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;

/**
 * Shows the real activity in each state and layout. With -Dmkv.shots=FOLDER it also writes pictures.
 */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class ScreensTest {
    private static final String LANDSCAPE = "w1280dp-h800dp-land-hdpi";
    private static final String PORTRAIT = "w800dp-h1280dp-port-hdpi";
    private static final String PHONE = "w411dp-h891dp-port-xhdpi";
    private static final String[] LAYOUTS = { LANDSCAPE, PORTRAIT, PHONE };
    private static final String[] LAYOUT_NAMES = { "tablet-landscape", "tablet-portrait", "phone" };

    private static final long EPISODE = 1_462_000_000L;

    private ExtractionSession session;
    private boolean details;

    @Before
    public void setUp() throws IOException {
        FakeStorage.start();
        ExtractionSession.forgetForTest();
        session = ExtractionSession.get(RuntimeEnvironment.getApplication());
    }

    @After
    public void tearDown() {
        ExtractionSession.forgetForTest();
    }

    private static byte[] audio(long number, String codec, int channels, String language, String name, boolean isDefault) {
        return track(number, 2, codec, element(0xE1, uint(0x9F, channels)), text(0x22B59C, language),
                text(0x536E, name), uint(0x88, isDefault ? 1 : 0));
    }

    private static byte[] subtitle(long number, String codec, String language, String tag, String name, byte[]... more) {
        return track(number, 17, codec, text(0x22B59C, language), tag.isEmpty() ? new byte[0] : text(0x22B59D, tag),
                text(0x536E, name), join(more));
    }

    private static byte[] show() {
        byte[] quiet = uint(0x88, 0);
        byte[] cluster = element(Matroska.CLUSTER, time(1000), group(4, 0, 1000, "你好"), group(5, 0, 1000, "你好"),
                group(6, 0, 1000, "0,0,Main,,0,0,0,,Hello"), simple(2, 0, new byte[9]), simple(3, 0, new byte[9]),
                group(8, 0, 1000, "Hola"));
        byte[] content = join(element(Matroska.INFO, uint(0x2AD7B1, 1_000_000), element(0x4489,
                        bigEndian(Double.doubleToLongBits(2_712_000), 8))),
                tracks(audio(2, "A_EAC3", 6, "chi", "", true), audio(3, "A_AAC", 2, "eng", "Commentary with the director", false),
                        subtitle(4, "S_TEXT/UTF8", "chi", "zh-Hans", "Simplified, SDH", uint(0x55AB, 1)),
                        subtitle(5, "S_TEXT/UTF8", "chi", "zh-Hant", "", quiet),
                        subtitle(6, "S_TEXT/ASS", "eng", "", "Signs and songs", quiet, uint(0x55AA, 1), text(0x63A2, "[Script Info]\n")),
                        subtitle(7, "S_HDMV/PGS", "jpn", "", "", quiet), subtitle(8, "S_TEXT/UTF8", "spa", "es-419", "", quiet),
                        subtitle(9, "S_VOBSUB", "fre", "", "", quiet), subtitle(10, "S_TEXT/UTF8", "kor", "", "", quiet),
                        subtitle(11, "S_TEXT/UTF8", "tha", "", "", quiet), subtitle(12, "S_TEXT/UTF8", "ara", "", "", quiet),
                        subtitle(13, "S_TEXT/UTF8", "und", "", "", quiet)),
                cluster);
        // The rest of a real episode, as one empty element that takes up no space on disk.
        byte[] rest = join(id(0xEC), bigEndian((EPISODE - content.length - 9) | (1L << 56), 8));
        return join(header(), id(Matroska.SEGMENT), bigEndian(EPISODE | (1L << 56), 8), content, rest);
    }

    private void openShow(String name) throws IOException {
        byte[] start = show();
        Files.write(FakeStorage.file(name).toPath(), start);
        try (RandomAccessFile file = new RandomAccessFile(FakeStorage.file(name), "rw")) {
            file.setLength(header().length + 12 + EPISODE);
        }
        session.open(FakeStorage.document(name));
        settle();
    }

    private void open(String name, byte[] data) throws IOException {
        Files.write(FakeStorage.file(name).toPath(), data);
        session.open(FakeStorage.document(name));
        settle();
    }

    private void settle() {
        long limit = System.currentTimeMillis() + 20_000;
        while (session.job() != null && System.currentTimeMillis() < limit) {
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            Thread.yield();
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    private void shoot(String state) throws IOException {
        for (int i = 0; i < LAYOUTS.length; i++) {
            for (String mode : new String[] { "notnight", "night" }) {
                render(LAYOUTS[i].replaceFirst("-(?=[^-]*dpi)", "-" + mode + "-"), 1f,
                        state + "_" + LAYOUT_NAMES[i] + (mode.equals("night") ? "_dark" : ""));
            }
        }
    }

    private void renderWithDetails() throws IOException {
        details = true;
        render(LANDSCAPE, 1f, "6-problem_tablet-landscape_details");
        render(PHONE, 1f, "6-problem_phone_details");
        details = false;
    }

    private void render(String qualifiers, float fontScale, String name) throws IOException {
        RuntimeEnvironment.setQualifiers(qualifiers);
        RuntimeEnvironment.setFontScale(fontScale);
        try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class)) {
            Activity activity = controller.setup().get();
            View window = activity.getWindow().getDecorView();
            float density = activity.getResources().getDisplayMetrics().density;
            activity.findViewById(R.id.root).dispatchApplyWindowInsets(new WindowInsets.Builder().setInsets(
                    WindowInsets.Type.systemBars(), Insets.of(0, Math.round(24 * density), 0, Math.round(24 * density))).build());
            if (details) activity.findViewById(R.id.details_toggle).performClick();
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            checkTouchTargets(window, density);
            String folder = System.getProperty("mkv.shots");
            if (folder == null) return;
            Bitmap picture = Bitmap.createBitmap(window.getWidth(), window.getHeight(), Bitmap.Config.ARGB_8888);
            window.draw(new Canvas(picture));
            try (FileOutputStream out = new FileOutputStream(new File(folder, name + ".png"))) {
                picture.compress(Bitmap.CompressFormat.PNG, 100, out);
            }
        }
    }

    private static void checkTouchTargets(View view, float density) {
        if (!view.isShown()) return;
        if (view.isClickable() && view.getHeight() > 0) {
            assertTrue(view + " is too low", view.getHeight() >= 47.5 * density);
            assertTrue(view + " is too narrow", view.getWidth() >= 47.5 * density);
        }
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) checkTouchTargets(group.getChildAt(i), density);
        }
    }

    @Test
    public void everyState() throws IOException {
        shoot("1-empty");
        openShow("The.Long.Season.S01E03.1080p.WEB-DL.H264.AAC.mkv");
        shoot("2-loaded");
        session.mark(session.tracks(false).subList(0, 3), true);
        shoot("3-marked");
        render(PHONE, 1.3f, "3-marked_phone_large-text");
        render(LANDSCAPE, 1.3f, "3-marked_tablet-landscape_large-text");
        render("w891dp-h411dp-land-xhdpi", 1f, "3-marked_phone-landscape");
        render("w640dp-h800dp-port-hdpi", 1f, "3-marked_split-screen");

        FakeStorage.gate = new java.util.concurrent.CountDownLatch(1);
        session.saveMarked(FakeStorage.folder());
        while (FakeStorage.gate.getCount() > 0 && !FakeStorage.waiting) Thread.yield();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        session.job().percent = 43;
        shoot("4-saving");
        FakeStorage.gate.countDown();
        settle();
        shoot("5-saved");

        session.mark(session.tracks(true), true);
        session.mark(session.tracks(false).subList(3, 4), true);
        FakeStorage.refuseWrites = true;
        session.saveMarked(FakeStorage.folder());
        settle();
        shoot("6-problem");
        renderWithDetails();
        session.dismissNotice();
        FakeStorage.refuseWrites = false;

        Files.write(FakeStorage.file("Broken.mkv").toPath(), header());
        session.open(FakeStorage.document("Broken.mkv"));
        settle();
        assertEquals("A failed attempt keeps the open video", 12, session.video().tracks.size());
    }

    @Test
    public void openingFailsWithNothingOpen() throws IOException {
        open("Broken.mkv", header());
        shoot("7-cannot-open");
    }

    @Test
    public void rotationKeepsTheListWhereItWas() throws IOException {
        openShow("Show.mkv");
        RuntimeEnvironment.setQualifiers(PHONE);
        Bundle state = new Bundle();
        try (ActivityController<MainActivity> first = Robolectric.buildActivity(MainActivity.class)) {
            first.setup().get().findViewById(R.id.table_scroll).scrollTo(0, 500);
            first.pause().saveInstanceState(state).stop();
        }
        try (ActivityController<MainActivity> second = Robolectric.buildActivity(MainActivity.class)) {
            second.create(state).start().restoreInstanceState(state).postCreate(null).resume().visible().topActivityResumed(true);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertEquals(500, second.get().findViewById(R.id.table_scroll).getScrollY());
            assertNotNull(((TextView) second.get().findViewById(R.id.title)).getText());
        }
    }
}
