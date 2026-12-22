package com.dargeron.mkvtracks;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;
import java.util.Locale;

public final class MainActivity extends Activity {
    private static final int OPEN_FILE = 41;
    private static final int SAVE_FILE = 42;
    private static final int NOTIFICATIONS = 43;
    private static final int SAVE_SUBTITLE_AGAIN = 44;
    private static final int BACKGROUND = 0xFF0B1120;
    private static final int PANEL = 0xFF141E32;
    private static final int BORDER = 0xFF293950;
    private static final int INK = 0xFFF2F6FC;
    private static final int MUTED = 0xFFABBBD1;
    private static final int MINT = 0xFF69F2D9;
    private static final int AMBER = 0xFFFFC371;
    private static final int ERROR = 0xFFFFABAB;

    private final Runnable observer = this::render;
    private ExtractionSession session;
    private ScrollView scroll;
    private LinearLayout trackList;
    private LinearLayout jobPanel;
    private TextView filename;
    private TextView status;
    private TextView percent;
    private TextView backgroundHint;
    private GradientDrawable jobSurface;
    private ProgressBar progress;
    private Button open;
    private Button cancel;
    private Button retrySubtitle;
    private List<? extends MediaTrack> shownTracks;
    private long pendingTrackNumber = -1;
    private String pendingExtension;
    private Runnable pickerResult;
    private boolean resumed;

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        session = ExtractionSession.get(this);
        if (state != null) {
            pendingTrackNumber = state.getLong("track", -1);
            pendingExtension = state.getString("extension");
        }
        buildInterface();
        if (state != null) scroll.post(() -> scroll.scrollTo(0, state.getInt("scroll")));
    }

    @Override
    protected void onStart() {
        super.onStart();
        session.observe(observer);
    }

    @Override
    protected void onStop() {
        session.removeObserver(observer);
        super.onStop();
    }

    @Override
    protected void onPostResume() {
        super.onPostResume();
        resumed = true;
        deliverPickerResult();
    }

    @Override
    protected void onPause() {
        resumed = false;
        super.onPause();
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putLong("track", pendingTrackNumber);
        state.putString("extension", pendingExtension);
        state.putInt("scroll", scroll.getScrollY());
    }

    private void buildInterface() {
        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(BACKGROUND);

        LinearLayout wrapper = column();
        wrapper.setGravity(Gravity.CENTER_HORIZONTAL);
        wrapper.setPadding(dp(18), dp(18), dp(18), dp(24));
        scroll.addView(wrapper);

        LinearLayout content = new LinearLayout(this) {
            @Override
            protected void onMeasure(int widthSpec, int heightSpec) {
                int width = Math.min(dp(660), MeasureSpec.getSize(widthSpec));
                super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), heightSpec);
            }
        };
        content.setOrientation(LinearLayout.VERTICAL);
        wrapper.addView(content, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout hero = new LinearLayout(this);
        hero.setGravity(Gravity.CENTER_VERTICAL);
        hero.setPadding(dp(13), dp(13), dp(16), dp(13));
        GradientDrawable gradient = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[] {0xFF1E3553, 0xFF111A2C});
        gradient.setCornerRadius(dp(22));
        gradient.setStroke(dp(1), BORDER);
        hero.setBackground(gradient);

        ImageView art = new ImageView(this);
        art.setImageResource(R.drawable.track_art);
        art.setScaleType(ImageView.ScaleType.CENTER_CROP);
        art.setBackground(surface(BACKGROUND, 0, 15));
        art.setClipToOutline(true);
        art.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        hero.addView(art, new LinearLayout.LayoutParams(dp(82), dp(82)));

        TextView title = text("MKV Track Extractor", 28, INK, true);
        title.setLetterSpacing(-0.02f);
        title.setBreakStrategy(android.text.Layout.BREAK_STRATEGY_BALANCED);
        markHeading(title);
        LinearLayout.LayoutParams titleLayout = new LinearLayout.LayoutParams(0, -2, 1);
        titleLayout.setMarginStart(dp(15));
        hero.addView(title, titleLayout);
        add(content, hero, 0);

        open = button("Open video", MINT, 0xFF082321, 0);
        open.setOnClickListener(view -> pickInput());
        add(content, open, 14);

        filename = text("", 15, INK, true);
        filename.setMaxLines(2);
        filename.setEllipsize(TextUtils.TruncateAt.END);
        filename.setBackground(surface(PANEL, BORDER, 14));
        filename.setPadding(dp(14), dp(11), dp(14), dp(11));
        add(content, filename, 14);

        jobPanel = column();
        jobPanel.setPadding(dp(14), dp(12), dp(14), dp(12));
        jobSurface = surface(PANEL, BORDER, 16);
        jobPanel.setBackground(jobSurface);
        add(content, jobPanel, 12);

        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        status = text("", 15, MUTED, false);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        statusRow.addView(status, new LinearLayout.LayoutParams(0, -2, 1));
        percent = text("", 15, MINT, true);
        percent.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        LinearLayout.LayoutParams percentLayout = new LinearLayout.LayoutParams(-2, -2);
        percentLayout.setMarginStart(dp(12));
        statusRow.addView(percent, percentLayout);
        add(jobPanel, statusRow, 0);

        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        progress.setProgressTintList(ColorStateList.valueOf(MINT));
        progress.setIndeterminateTintList(ColorStateList.valueOf(MINT));
        progress.setProgressBackgroundTintList(ColorStateList.valueOf(BORDER));
        add(jobPanel, progress, 8);

        backgroundHint = text("You can leave the app or turn off the screen.", 13, MUTED, false);
        add(jobPanel, backgroundHint, 4);

        cancel = button("Cancel", PANEL, INK, BORDER);
        cancel.setOnClickListener(view -> session.cancel());
        add(jobPanel, cancel, 10);

        retrySubtitle = button("Save subtitle to another folder", MINT, 0xFF082321, 0);
        retrySubtitle.setOnClickListener(view -> {
            String name = session.retrySubtitleName();
            if (session.current == null && name != null) {
                launchSavePicker(name, "application/octet-stream", SAVE_SUBTITLE_AGAIN);
            }
        });
        add(jobPanel, retrySubtitle, 10);

        trackList = column();
        add(content, trackList, 0);
        setContentView(scroll);
    }

    private void render() {
        String name = session.filename();
        filename.setText(name);
        filename.setVisibility(name == null ? View.GONE : View.VISIBLE);
        open.setText(name == null ? "Open video" : "Open another video");

        ExtractionSession.Job job = session.current;
        boolean busy = job != null;
        open.setEnabled(!busy);
        open.setAlpha(busy ? 0.45f : 1f);
        if (!TextUtils.equals(status.getText(), session.status)) status.setText(session.status);
        status.setTextColor(session.failed ? ERROR : session.saved ? MINT : busy ? INK : MUTED);
        jobSurface.setStroke(dp(1), session.saved ? 0xFF326C65 : BORDER);

        progress.setVisibility(busy ? View.VISIBLE : View.GONE);
        backgroundHint.setVisibility(busy ? View.VISIBLE : View.GONE);
        cancel.setVisibility(busy ? View.VISIBLE : View.GONE);
        retrySubtitle.setVisibility(!busy && session.retrySubtitleName() != null ? View.VISIBLE : View.GONE);
        cancel.setEnabled(busy && !job.isCancelled());
        cancel.setAlpha(cancel.isEnabled() ? 1f : 0.55f);
        int value = busy ? job.progress : -1;
        percent.setVisibility(value >= 0 ? View.VISIBLE : View.GONE);
        percent.setText(value >= 0 ? value + "%" : "");
        if (busy) {
            progress.setIndeterminate(value < 0);
            if (value >= 0) progress.setProgress(value, true);
        }

        List<? extends MediaTrack> tracks = session.tracks();
        if (tracks != shownTracks) {
            shownTracks = tracks;
            trackList.removeAllViews();
            addTracks(MediaTrack.AUDIO, "Audio", MINT, R.drawable.ic_audio);
            addTracks(MediaTrack.SUBTITLE, "Subtitles", AMBER, R.drawable.ic_captions);
        }
        for (int i = 0; i < trackList.getChildCount(); i++) {
            View row = trackList.getChildAt(i);
            if (row.isClickable()) {
                row.setEnabled(!busy);
                row.setAlpha(busy ? 0.55f : 1f);
            }
        }
    }

    private void addTracks(int type, String title, int accent, int icon) {
        boolean showHeading = true;
        for (MediaTrack track : shownTracks) {
            if (track.type != type) continue;
            if (showHeading) {
                TextView heading = text(title, 20, accent, true);
                markHeading(heading);
                add(trackList, heading, 20);
                showHeading = false;
            }

            LinearLayout row = new LinearLayout(this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(dp(68));
            row.setPadding(dp(12), dp(10), dp(12), dp(10));
            row.setBackground(ripple(PANEL, BORDER, 14));

            ImageView glyph = new ImageView(this);
            glyph.setImageResource(icon);
            glyph.setImageTintList(ColorStateList.valueOf(accent));
            glyph.setBackground(surface(type == MediaTrack.AUDIO ? 0xFF1B3B40 : 0xFF433529, 0, 11));
            glyph.setPadding(dp(8), dp(8), dp(8), dp(8));
            row.addView(glyph, new LinearLayout.LayoutParams(dp(38), dp(38)));

            String language = track.language();
            String languageName = Locale.forLanguageTag(language).getDisplayName();
            if (languageName.isEmpty() || "und".equals(language)) languageName = "Unknown language";
            String label = track.name.isEmpty() ? languageName : track.name;
            String details = "Track " + track.number + "  ·  " + track.codec;
            if (!track.name.isEmpty()) details += "  ·  " + languageName;
            if (track.isDefault) details += "  ·  Default";
            if (track.forced) details += "  ·  Forced";

            LinearLayout info = column();
            info.addView(text(label, 16, INK, true));
            add(info, text(details, 13, MUTED, false), 3);
            LinearLayout.LayoutParams infoLayout = new LinearLayout.LayoutParams(0, -2, 1);
            infoLayout.setMarginStart(dp(12));
            infoLayout.setMarginEnd(dp(8));
            row.addView(info, infoLayout);

            ImageView export = new ImageView(this);
            export.setImageResource(R.drawable.ic_export);
            export.setImageTintList(ColorStateList.valueOf(accent));
            row.addView(export, new LinearLayout.LayoutParams(dp(20), dp(20)));
            row.setContentDescription("Save " + label + ". " + details);
            row.setFocusable(true);
            row.setOnClickListener(view -> chooseFormat(track));
            add(trackList, row, 8);
        }
    }

    private void pickInput() {
        if (session.current != null) return;
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED
                && !getPreferences(MODE_PRIVATE).getBoolean("asked_progress_notifications", false)) {
            getPreferences(MODE_PRIVATE).edit().putBoolean("asked_progress_notifications", true).apply();
            requestPermissions(new String[] { Manifest.permission.POST_NOTIFICATIONS }, NOTIFICATIONS);
            return;
        }
        launchInputPicker();
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == NOTIFICATIONS && session.current == null) launchInputPicker();
    }

    private void launchInputPicker() {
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
            pickerResult = () -> session.open(uri);
        } else if (request == SAVE_SUBTITLE_AGAIN && result == RESULT_OK && uri != null) {
            pickerResult = () -> session.saveSubtitleAgain(uri);
        } else if (request == SAVE_FILE) {
            long trackNumber = pendingTrackNumber;
            String extension = pendingExtension;
            pendingTrackNumber = -1;
            pendingExtension = null;
            if (result == RESULT_OK && uri != null) {
                pickerResult = () -> session.extract(uri, trackNumber, extension);
            }
        }
        deliverPickerResult();
    }

    private void deliverPickerResult() {
        if (!resumed || pickerResult == null) return;
        Runnable action = pickerResult;
        pickerResult = null;
        action.run();
    }

    private void chooseFormat(MediaTrack track) {
        if (session.current != null || pendingExtension != null) return;
        if (track.type == MediaTrack.AUDIO) {
            pickOutput(track, track.nativeExtension());
            return;
        }
        String extension = track.nativeExtension();
        if (extension == null) {
            new AlertDialog.Builder(this)
                    .setTitle("Save subtitle track")
                    .setMessage("Save this subtitle track as a subtitle-only Matroska (.mks) file.")
                    .setPositiveButton("Save .mks", (dialog, which) -> pickOutput(track, "mks"))
                    .setNegativeButton("Cancel", null).show();
            return;
        }
        String[] formats = track.supportsSrt() && !"srt".equals(extension)
                ? new String[] {"srt", extension, "mks"} : new String[] {extension, "mks"};
        String[] labels = new String[formats.length];
        for (int i = 0; i < formats.length; i++) {
            labels[i] = switch (formats[i]) {
                case "srt" -> "SubRip (.srt)";
                case "sup" -> "Blu-ray image subtitles (.sup)";
                case "mks" -> "Subtitle-only Matroska (.mks)";
                default -> "Original timed text (." + formats[i] + ")";
            };
        }
        new AlertDialog.Builder(this).setTitle("Save subtitle track")
                .setItems(labels, (dialog, which) -> pickOutput(track, formats[which]))
                .setNegativeButton("Cancel", null).show();
    }

    private void pickOutput(MediaTrack track, String extension) {
        pendingTrackNumber = track.number;
        pendingExtension = extension;
        String name = session.filename().replaceFirst("(?i)\\.(mkv|mka|mks|webm|mp4|m4a|m4v)$", "")
                .replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_");
        if (name.codePointCount(0, name.length()) > 80) {
            name = name.substring(0, name.offsetByCodePoints(0, 80));
        }
        String language = track.language().replaceAll("[^A-Za-z0-9-]", "");
        if (language.length() > 20) language = language.substring(0, 20);
        String suggested = name + ".track-" + track.number
                + (language.isEmpty() ? "" : "-" + language) + "." + extension;
        String mimeType = switch (extension) {
            case "mka" -> "audio/x-matroska";
            case "m4a" -> "audio/mp4";
            default -> "application/octet-stream";
        };
        launchSavePicker(suggested, mimeType, SAVE_FILE);
    }

    private void launchSavePicker(String name, String mimeType, int requestCode) {
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(mimeType);
        intent.putExtra(Intent.EXTRA_TITLE, name);
        startActivityForResult(intent, requestCode);
    }

    private LinearLayout column() {
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        return column;
    }

    private TextView text(String value, int size, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    private void markHeading(TextView view) {
        if (Build.VERSION.SDK_INT >= 28) view.setAccessibilityHeading(true);
    }

    private Button button(String label, int fill, int ink, int border) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(16);
        button.setTextColor(ink);
        button.setMinHeight(dp(48));
        button.setMinimumHeight(dp(48));
        button.setStateListAnimator(null);
        button.setBackground(ripple(fill, border, 14));
        return button;
    }

    private void add(LinearLayout parent, View view, int top) {
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2);
        layout.topMargin = dp(top);
        parent.addView(view, layout);
    }

    private RippleDrawable ripple(int fill, int stroke, int radius) {
        return new RippleDrawable(ColorStateList.valueOf(0x24FFFFFF),
                surface(fill, stroke, radius), null);
    }

    private GradientDrawable surface(int fill, int stroke, int radius) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(fill);
        background.setCornerRadius(dp(radius));
        if (stroke != 0) background.setStroke(dp(1), stroke);
        return background;
    }

    private int dp(int size) {
        return Math.round(size * getResources().getDisplayMetrics().density);
    }
}
