package com.dargeron.mkvtracks;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    private static final int OPEN_FILE = 41, SAVE_FILE = 42;
    private static final int BACKGROUND = 0xFFF3F7F5, INK = 0xFF122820;
    private static final int MUTED = 0xFF456055, ACCENT = 0xFF006754, BORDER = 0xFFD4E1DA;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private LinearLayout trackList;
    private TextView filename, status;
    private ProgressBar progress;
    private Button open, cancel;
    private InputSource source;
    private Matroska.Track pendingTrack;
    private String pendingExtension;
    private Job running;
    private boolean destroyed;

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        buildInterface();
    }

    private void buildInterface() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(BACKGROUND);
        scroll.setClipToPadding(false);

        LinearLayout wrapper = new LinearLayout(this);
        wrapper.setGravity(Gravity.CENTER_HORIZONTAL);
        wrapper.setOrientation(LinearLayout.VERTICAL);
        wrapper.setPadding(dp(20), dp(24), dp(20), dp(30));
        scroll.addView(wrapper);

        LinearLayout content = new LinearLayout(this) {
            @Override
            protected void onMeasure(int widthSpec, int heightSpec) {
                int width = Math.min(dp(680), MeasureSpec.getSize(widthSpec));
                super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), heightSpec);
            }
        };
        content.setOrientation(LinearLayout.VERTICAL);
        wrapper.addView(content, new LinearLayout.LayoutParams(-1, -2));

        TextView heading = text("MKV Track Extractor", 30, INK, true);
        if (android.os.Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
        content.addView(heading);
        TextView description = text("Save an audio or subtitle track from a video.", 16, MUTED, false);
        add(content, description, 6);

        open = new Button(this);
        open.setText("Open MKV file");
        open.setAllCaps(false);
        open.setTextSize(16);
        open.setTextColor(Color.WHITE);
        open.setMinHeight(dp(52));
        open.setBackground(new RippleDrawable(ColorStateList.valueOf(0x36FFFFFF),
                rounded(ACCENT, 0), null));
        open.setOnClickListener(view -> pickInput());
        add(content, open, 20);

        filename = text("", 17, INK, true);
        filename.setVisibility(View.GONE);
        add(content, filename, 18);

        status = text("Choose a video to see its tracks.", 14, MUTED, false);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(content, status, 10);

        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setVisibility(View.GONE);
        add(content, progress, 8);

        cancel = new Button(this);
        cancel.setText("Cancel");
        cancel.setAllCaps(false);
        cancel.setVisibility(View.GONE);
        cancel.setOnClickListener(view -> {
            if (running != null) {
                running.cancelled = true;
                cancel.setEnabled(false);
                status.setText("Cancelling…");
            }
        });
        add(content, cancel, 4);

        trackList = new LinearLayout(this);
        trackList.setOrientation(LinearLayout.VERTICAL);
        add(content, trackList, 8);
        setContentView(scroll);
    }

    private void pickInput() {
        if (running != null) return;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        startActivityForResult(intent, OPEN_FILE);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        Uri uri = data == null ? null : data.getData();
        if (request == OPEN_FILE && result == RESULT_OK && uri != null) {
            load(uri);
        } else if (request == SAVE_FILE) {
            Matroska.Track track = pendingTrack;
            String extension = pendingExtension;
            pendingTrack = null;
            pendingExtension = null;
            if (result == RESULT_OK && uri != null && track != null && source != null) {
                extract(uri, track, extension);
            } else if (result == RESULT_OK && uri != null && source == null) {
                removeCreatedDocument(uri);
                status.setText("Open the video again to resume.");
            }
        }
    }

    private void load(Uri uri) {
        Job job = begin("Reading MKV tracks…");
        InputSource previous = source;
        worker.execute(() -> {
            InputSource opened = null;
            try {
                String name = displayName(uri, "Video.mkv");
                opened = openInput(uri, name, job);
                opened.video = new Matroska(opened.stream.getChannel(), job::update);
                job.update(100);
                InputSource result = opened;
                closeInput(previous);
                runOnUiThread(() -> {
                    if (destroyed) {
                        closeInput(result);
                        return;
                    }
                    source = result;
                    filename.setText(result.name);
                    filename.setVisibility(View.VISIBLE);
                    showTracks();
                    complete(job, result.video.tracks.isEmpty()
                            ? "This file has no audio or subtitle tracks." : "Tap a track to save it.");
                });
            } catch (IOException | RuntimeException e) {
                closeInput(opened);
                runOnUiThread(() -> complete(job, job.cancelled ? "Opening cancelled."
                        : message(e, "Could not read this MKV.")));
            }
        });
    }

    private InputSource openInput(Uri uri, String name, Job job) throws IOException {
        ParcelFileDescriptor descriptor = getContentResolver().openFileDescriptor(uri, "r");
        if (descriptor == null) throw new IOException("Android could not open the selected file.");
        FileInputStream stream = new ParcelFileDescriptor.AutoCloseInputStream(descriptor);
        try {
            Os.lseek(descriptor.getFileDescriptor(), 0, OsConstants.SEEK_SET);
            if (stream.getChannel().size() > 0) return new InputSource(name, stream, null);
        } catch (ErrnoException | IOException ignored) {
            // Document providers can return pipes. A local copy permits random access.
        }

        File temp = null;
        try (FileInputStream input = stream) {
            temp = File.createTempFile("mkv-input-", ".tmp", getCacheDir());
            final long size = descriptor.getStatSize();
            long copied = 0;
            runOnUiThread(() -> {
                if (running == job && !job.cancelled) status.setText("Preparing a local copy…");
            });
            try (OutputStream out = new FileOutputStream(temp)) {
                byte[] buffer = new byte[128 * 1024];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    out.write(buffer, 0, count);
                    copied += count;
                    job.update(size > 0 ? (int) Math.min(99, 100.0 * copied / size) : -1);
                }
            }
            runOnUiThread(() -> {
                if (running == job && !job.cancelled) status.setText("Reading MKV tracks…");
            });
            return new InputSource(name, new FileInputStream(temp), temp);
        } catch (IOException | RuntimeException e) {
            if (temp != null) temp.delete();
            throw e;
        }
    }

    private void showTracks() {
        trackList.removeAllViews();
        addTracks(Matroska.AUDIO, "Audio");
        addTracks(Matroska.SUBTITLE, "Subtitles");
    }

    private void addTracks(int type, String title) {
        boolean showHeading = true;
        for (Matroska.Track track : source.video.tracks) {
            if (track.type != type) continue;
            if (showHeading) {
                TextView heading = text(title, 19, INK, true);
                if (android.os.Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
                add(trackList, heading, 12);
                showHeading = false;
            }
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(dp(15), dp(12), dp(15), dp(12));
            row.setMinimumHeight(dp(62));
            row.setBackground(new RippleDrawable(ColorStateList.valueOf(0x19006754),
                    rounded(Color.WHITE, BORDER), null));
            String language = track.language();
            String languageName = Locale.forLanguageTag(language).getDisplayName();
            if (languageName.isEmpty() || "und".equals(language)) languageName = "Unknown language";
            String label = track.name.isEmpty() ? languageName : track.name;
            String details = "Track " + track.number + "  ·  " + track.codec;
            if (!track.name.isEmpty()) details += "  ·  " + languageName;
            if (track.isDefault) details += "  ·  Default";
            if (track.forced) details += "  ·  Forced";
            row.addView(text(label, 17, INK, true));
            add(row, text(details, 13, MUTED, false), 3);
            row.setContentDescription("Save " + label + ". " + details);
            row.setFocusable(true);
            row.setOnClickListener(view -> chooseFormat(track));
            add(trackList, row, 8);
        }
    }

    private void chooseFormat(Matroska.Track track) {
        if (running != null || pendingTrack != null) return;
        if (track.type == Matroska.AUDIO) {
            pickOutput(track, "mka");
            return;
        }
        String extension = track.nativeExtension();
        if (extension == null) {
            new AlertDialog.Builder(this)
                    .setTitle("Save subtitle track")
                    .setMessage("This subtitle codec can be saved in a subtitle-only Matroska (.mks) file.")
                    .setPositiveButton("Save .mks", (dialog, which) -> pickOutput(track, "mks"))
                    .setNegativeButton("Cancel", null).show();
            return;
        }
        String standalone = "sup".equals(extension) ? "Blu-ray image subtitles (.sup)"
                : "Timed text (." + extension + ")";
        new AlertDialog.Builder(this).setTitle("Save subtitle track")
                .setItems(new String[] { standalone, "Subtitle-only Matroska (.mks)" },
                        (dialog, which) -> pickOutput(track, which == 0 ? extension : "mks"))
                .setNegativeButton("Cancel", null).show();
    }

    private void pickOutput(Matroska.Track track, String extension) {
        pendingTrack = track;
        pendingExtension = extension;
        String name = source.name.replaceFirst("(?i)\\.(mkv|mka|mks|webm)$", "")
                .replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_");
        if (name.codePointCount(0, name.length()) > 80) {
            name = name.substring(0, name.offsetByCodePoints(0, 80));
        }
        String language = track.language().replaceAll("[^A-Za-z0-9-]", "");
        if (language.length() > 20) language = language.substring(0, 20);
        String suggested = name + ".track-" + track.number
                + (language.isEmpty() ? "" : "-" + language) + "." + extension;
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("mka".equals(extension) ? "audio/x-matroska" : "application/octet-stream");
        intent.putExtra(Intent.EXTRA_TITLE, suggested);
        startActivityForResult(intent, SAVE_FILE);
    }

    private void extract(Uri uri, Matroska.Track track, String extension) {
        InputSource input = source;
        Job job = begin("Extracting track " + track.number + "…");
        worker.execute(() -> {
            try {
                OutputStream raw = getContentResolver().openOutputStream(uri, "wt");
                if (raw == null) throw new IOException("Android could not open the destination file.");
                try (OutputStream output = new BufferedOutputStream(raw, 128 * 1024)) {
                    input.video.export(track, extension, output, job::update);
                }
                String saved = displayName(uri, "track " + track.number + "." + extension);
                runOnUiThread(() -> complete(job, "Saved " + saved));
            } catch (IOException | RuntimeException e) {
                boolean removed = removeCreatedDocument(uri);
                String detail = job.cancelled ? "Extraction cancelled." : message(e, "Extraction failed.");
                runOnUiThread(() -> complete(job, removed ? detail
                        : detail + " The destination may contain a partial file."));
            }
        });
    }

    private boolean removeCreatedDocument(Uri uri) {
        try {
            return DocumentsContract.deleteDocument(getContentResolver(), uri);
        } catch (Exception ignored) {
            return false;
        }
    }

    private String displayName(Uri uri, String fallback) {
        try (Cursor cursor = getContentResolver().query(uri, new String[] { OpenableColumns.DISPLAY_NAME },
                null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) return cursor.getString(0);
        } catch (RuntimeException ignored) {
            // A provider can omit filename metadata.
        }
        return fallback;
    }

    private Job begin(String text) {
        Job job = new Job();
        running = job;
        status.setText(text);
        open.setEnabled(false);
        cancel.setEnabled(true);
        cancel.setVisibility(View.VISIBLE);
        progress.setIndeterminate(true);
        progress.setVisibility(View.VISIBLE);
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        return job;
    }

    private void complete(Job job, String message) {
        if (running != job || destroyed) return;
        running = null;
        status.setText(message);
        open.setEnabled(true);
        progress.setVisibility(View.GONE);
        cancel.setVisibility(View.GONE);
        getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    private TextView text(String value, int size, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return view;
    }

    private void add(LinearLayout parent, View view, int top) {
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2);
        layout.topMargin = dp(top);
        parent.addView(view, layout);
    }

    private GradientDrawable rounded(int fill, int stroke) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(fill);
        background.setCornerRadius(dp(12));
        if (stroke != 0) background.setStroke(dp(1), stroke);
        return background;
    }

    private int dp(int size) {
        return Math.round(size * getResources().getDisplayMetrics().density);
    }

    private static String message(Exception e, String fallback) {
        String detail = e.getMessage();
        return detail == null || detail.trim().isEmpty() ? fallback : detail;
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        if (running != null) running.cancelled = true;
        InputSource input = source;
        worker.execute(() -> closeInput(input));
        worker.shutdown();
        super.onDestroy();
    }

    private static void closeInput(InputSource input) {
        if (input == null) return;
        try {
            input.stream.close();
        } catch (IOException ignored) {
            // The file has already been released or its provider disconnected.
        }
        if (input.temp != null) input.temp.delete();
    }

    private final class Job {
        volatile boolean cancelled;
        private long reportedAt;
        private int displayed = -2;

        void update(int percent) throws InterruptedIOException {
            if (cancelled) throw new InterruptedIOException("Cancelled");
            long now = SystemClock.uptimeMillis();
            if (now - reportedAt < 140 || displayed == percent) return;
            reportedAt = now;
            displayed = Math.max(displayed, percent);
            int visible = displayed;
            runOnUiThread(() -> {
                if (running != this || destroyed || cancelled) return;
                progress.setIndeterminate(visible < 0);
                if (visible >= 0) progress.setProgress(visible);
            });
        }
    }

    private static final class InputSource {
        final String name;
        final FileInputStream stream;
        final File temp;
        Matroska video;

        InputSource(String name, FileInputStream stream, File temp) {
            this.name = name;
            this.stream = stream;
            this.temp = temp;
        }
    }
}
