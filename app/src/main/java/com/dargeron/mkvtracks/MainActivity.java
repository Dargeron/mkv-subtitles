package com.dargeron.mkvtracks;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.util.List;

public final class MainActivity extends Activity {
    private static final int OPEN_FILE = 41;
    private static final int SAVE_FILE = 42;
    private static final int NOTIFICATIONS = 43;
    private static final int SAVE_FOLDER = 45;

    private final Runnable observer = this::render;
    private ExtractionSession session;
    private TrackTable table;
    private View fileView, emptyView, tableScroll, panel;
    private boolean twoPanes;

    /** The track that the system's save screen was opened for. It has to outlast the process. */
    private long pendingTrack = -1;
    private String pendingExtension;
    private Runnable pickerResult;
    private boolean resumed;
    private boolean detailsShown;
    private int scrollToRestore;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        session = ExtractionSession.get(this);
        if (state != null) {
            pendingTrack = state.getLong("track", -1);
            pendingExtension = state.getString("extension");
            detailsShown = state.getBoolean("details");
            scrollToRestore = state.getInt("scroll");
        }
        setContentView(R.layout.activity_main);
        twoPanes = getResources().getBoolean(R.bool.two_panes);
        fileView = findViewById(R.id.file_view);
        emptyView = findViewById(R.id.empty_view);
        tableScroll = findViewById(R.id.table_scroll);
        panel = findViewById(R.id.panel);
        Configuration configuration = getResources().getConfiguration();
        arrangeEmptyView(configuration.screenWidthDp);
        int pane = Math.round(getResources().getDimension(R.dimen.pane) / getResources().getDisplayMetrics().density);
        boolean wide = TrackTable.isWide(this, configuration.screenWidthDp - pane);
        table = new TrackTable(findViewById(R.id.table), session, wide, this::pickSingleOutput);

        findViewById(R.id.open).setOnClickListener(view -> pickInput());
        findViewById(R.id.empty_details_toggle).setOnClickListener(view -> toggleDetails());
        findViewById(R.id.details_toggle).setOnClickListener(view -> toggleDetails());
        drawBehindSystemBars();
    }

    @Override
    protected void onStart() {
        super.onStart();
        ExtractionService.activityVisible = true;
        getSystemService(NotificationManager.class).cancel(ExtractionService.RESULT);
        session.observe(observer);
    }

    @Override
    protected void onStop() {
        ExtractionService.activityVisible = false;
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
        state.putLong("track", pendingTrack);
        state.putString("extension", pendingExtension);
        state.putBoolean("details", detailsShown);
        // Until the tracks are back, the position from before is still the right one.
        state.putInt("scroll", session.video() == null ? scrollToRestore : tableScroll.getScrollY());
    }

    /** With nothing open, a blank label sits beside a piece of film that shows what the app takes apart. */
    private void arrangeEmptyView(int screenWidthDp) {
        float density = getResources().getDisplayMetrics().density;
        LinearLayout film = findViewById(R.id.empty_film);
        film.setBackground(new FilmStrip(this, 0));
        int[] channels = { 6, 2, 0, 0 };
        for (int i = 0; i < channels.length; i++) {
            FilmFrame frame = new FilmFrame(this, null);
            frame.show(channels[i], i == 3);
            film.addView(frame, new LinearLayout.LayoutParams(-1, Math.round(68 * density)));
        }
        if (!twoPanes) return;
        // Film and label form one group in the middle of a wide screen.
        LinearLayout.LayoutParams layout = (LinearLayout.LayoutParams) film.getLayoutParams();
        layout.leftMargin = Math.round(Math.max(0, (screenWidthDp - 48 - 560) / 2f) * density);
        View content = findViewById(R.id.empty_content);
        content.setPadding(0, content.getPaddingTop(), content.getPaddingRight(), content.getPaddingBottom());
        View label = ((ViewGroup) content).getChildAt(0);
        ((FrameLayout.LayoutParams) label.getLayoutParams()).gravity = Gravity.START | Gravity.CENTER_VERTICAL;
    }

    /** From Android 11 the window reaches behind the bars, and the content keeps clear of them itself. */
    private void drawBehindSystemBars() {
        if (Build.VERSION.SDK_INT < 30) return;
        getWindow().setDecorFitsSystemWindows(false);
        getWindow().setStatusBarColor(0);
        getWindow().setNavigationBarColor(0);
        getWindow().setNavigationBarContrastEnforced(false);
        boolean light = getResources().getBoolean(R.bool.light_bars);
        int appearance = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        View root = findViewById(R.id.root);
        root.post(() -> {
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) controller.setSystemBarsAppearance(light ? appearance : 0, appearance);
        });

        View tracks = findViewById(R.id.table);
        View emptyContent = ((ViewGroup) emptyView).getChildAt(1);
        int panelBottom = panel.getPaddingBottom();
        int gutter = getResources().getDimensionPixelSize(R.dimen.gutter);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            root.setPadding(bars.left, bars.top, bars.right, 0);
            emptyContent.setPadding(0, 0, 0, bars.bottom);
            if (twoPanes) {
                View pane = (View) panel.getParent();
                pane.setPadding(gutter, gutter, gutter, bars.bottom + gutter);
                tracks.setPadding(0, 0, 0, bars.bottom);
            } else {
                panel.setPadding(panel.getPaddingLeft(), panel.getPaddingTop(), panel.getPaddingRight(),
                        panelBottom + bars.bottom);
            }
            return WindowInsets.CONSUMED;
        });
    }

    // --- Showing the session ---

    private void render() {
        VideoSource video = session.video();
        fileView.setVisibility(video == null ? View.GONE : View.VISIBLE);
        emptyView.setVisibility(video == null ? View.VISIBLE : View.GONE);
        if (video == null) {
            renderEmpty();
            return;
        }
        renderLabel(video);
        renderPanel();
        if (table.show(video) && scrollToRestore > 0) {
            int target = scrollToRestore;
            tableScroll.post(() -> tableScroll.scrollTo(0, target));
        }
        scrollToRestore = 0;
    }

    private void renderEmpty() {
        Job job = session.job();
        Notice notice = session.notice();
        Button action = findViewById(R.id.empty_action);
        boolean details = false;
        if (job != null) {
            setText(R.id.empty_title, job.stage);
            setText(R.id.empty_body, "");
            action.setText(R.string.cancel);
            action.setBackgroundResource(R.drawable.button_plain);
            action.setTextColor(getColor(R.color.ink));
            action.setEnabled(!job.isCancelled());
            action.setOnClickListener(view -> session.cancel());
        } else {
            setText(R.id.empty_title, notice == null ? getString(R.string.empty_title) : notice.title);
            setText(R.id.empty_body, notice == null ? getString(R.string.empty_body) : notice.body);
            details = notice != null && !notice.details.isEmpty();
            action.setText(R.string.empty_action);
            action.setBackgroundResource(R.drawable.button_main);
            action.setTextColor(getColor(R.color.on_marker));
            action.setEnabled(true);
            action.setOnClickListener(view -> pickInput());
        }
        renderProgress(job, R.id.empty_progress_row, R.id.empty_progress, R.id.empty_percent);
        renderDetails(details ? notice.details : "", R.id.empty_details, R.id.empty_details_toggle);
    }

    private void renderLabel(VideoSource video) {
        String title = video.name.replaceFirst("(?i)\\.(mkv|mka|mks|webm|mp4|m4a|m4v|mov)$", "");
        // File names have no spaces to break at. An invisible one lets them wrap where a person would.
        setText(R.id.title, title.replaceAll("([._\\-])(?=[^._\\-])", "$1\u200B"));
        findViewById(R.id.title).setContentDescription(title);
        long seconds = Math.round(video.durationMillis / 1000.0);
        setText(R.id.fact_length, seconds <= 0 ? getString(R.string.unknown)
                : android.text.format.DateUtils.formatElapsedTime(seconds));
        setText(R.id.fact_size, Destination.size(video.size));
        setText(R.id.fact_type, video.container());
        Button open = findViewById(R.id.open);
        open.setEnabled(session.job() == null);
        open.setAlpha(session.job() == null ? 1f : 0.45f);
    }

    private void renderPanel() {
        Job job = session.job();
        Notice notice = session.notice();
        List<MediaTrack> marked = session.marked();
        renderProgress(job, R.id.progress_row, R.id.progress, R.id.percent);
        Button main = findViewById(R.id.main_action);
        Button other = findViewById(R.id.other_action);
        TextView title = findViewById(R.id.panel_title);
        String details = "";
        int titleColor = R.color.ink;
        main.setEnabled(true);
        other.setEnabled(true);

        if (job != null) {
            setText(R.id.panel_title, job.stage);
            setText(R.id.panel_body, job.isSave() ? getString(R.string.leave_hint) : "");
            show(main, "", null);
            show(other, getString(R.string.cancel), view -> session.cancel());
            other.setEnabled(!job.isCancelled());
        } else if (notice != null) {
            details = notice.details;
            if (notice.kind == Notice.Kind.PROBLEM) titleColor = R.color.problem;
            if (notice.kind == Notice.Kind.SAVED) titleColor = R.color.done;
            setText(R.id.panel_title, notice.title);
            setText(R.id.panel_body, notice.body);
            show(other, getString(notice.kind == Notice.Kind.INTERRUPTED ? R.string.discard : R.string.dismiss),
                    view -> session.dismissNotice());
            if (notice.action == Notice.Action.CONTINUE) {
                show(main, getString(R.string.continue_saving), view -> session.continueSaving());
            } else if (notice.action == Notice.Action.SAVE_ELSEWHERE && !marked.isEmpty()) {
                show(main, getString(R.string.save_elsewhere), view -> pickMarkedOutput());
            } else {
                show(main, "", null);
            }
        } else if (!marked.isEmpty()) {
            int count = marked.size();
            setText(R.id.panel_title, getResources().getQuantityString(R.plurals.marked, count, count));
            setText(R.id.panel_body, getString(count == 1 ? R.string.marked_body_one : R.string.marked_body));
            show(main, getResources().getQuantityString(R.plurals.save_marked, count, count), view -> pickMarkedOutput());
            show(other, getString(R.string.clear), view -> session.mark(session.marked(), false));
        } else {
            boolean any = !session.video().tracks.isEmpty();
            setText(R.id.panel_title, any ? getString(R.string.hint_title) : "");
            setText(R.id.panel_body, session.video().tracks.size() > 1 ? getString(R.string.hint_body) : "");
            show(main, "", null);
            show(other, "", null);
        }
        title.setTextColor(getColor(titleColor));
        renderDetails(details, R.id.details, R.id.details_toggle);
        findViewById(R.id.panel_buttons).setVisibility(main.getVisibility() == View.GONE
                && other.getVisibility() == View.GONE ? View.GONE : View.VISIBLE);
    }

    private static void show(Button button, String text, View.OnClickListener action) {
        if (!TextUtils.equals(button.getText(), text)) button.setText(text);
        button.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
        button.setOnClickListener(action);
    }

    private void renderProgress(Job job, int row, int bar, int percent) {
        findViewById(row).setVisibility(job == null ? View.GONE : View.VISIBLE);
        if (job == null) return;
        ProgressBar progress = findViewById(bar);
        boolean known = job.percent >= 0;
        if (progress.isIndeterminate() == known) progress.setIndeterminate(!known);
        if (known) progress.setProgress(job.percent, true);
        setText(percent, known ? getString(R.string.percent, job.percent) : "");
    }

    private void renderDetails(String details, int text, int toggle) {
        boolean available = !details.isEmpty();
        setText(text, detailsShown ? details : "");
        Button button = findViewById(toggle);
        button.setVisibility(available ? View.VISIBLE : View.GONE);
        button.setText(detailsShown ? R.string.details_hide : R.string.details_show);
    }

    private void toggleDetails() {
        detailsShown = !detailsShown;
        render();
    }

    private void setText(int id, String text) {
        TextView view = findViewById(id);
        // Unchanged text must not be announced again by a screen reader.
        if (!TextUtils.equals(view.getText(), text)) view.setText(text);
        view.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
    }

    // --- Choosing files ---

    private void pickInput() {
        if (session.job() != null) return;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        // Many file apps do not know the type of an MKV file, so a narrower filter would hide some.
        intent.setType("*/*");
        launch(intent, OPEN_FILE);
    }

    private void pickSingleOutput(MediaTrack track) {
        if (session.job() != null || pendingExtension != null) return;
        String extension = Formats.extension(track, session.choice());
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(mimeType(extension));
        intent.putExtra(Intent.EXTRA_TITLE, session.fileName(track, extension));
        intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, session.video().uri);
        pendingTrack = track.number;
        pendingExtension = extension;
        launch(intent, SAVE_FILE);
    }

    private static String mimeType(String extension) {
        switch (extension) {
            case "mka": return "audio/x-matroska";
            case "m4a": return "audio/mp4";
            // Android would add ".txt" and the like to subtitle names if it were told that they are text.
            default: return "application/octet-stream";
        }
    }

    private void pickMarkedOutput() {
        List<MediaTrack> marked = session.marked();
        if (session.job() != null || marked.isEmpty()) return;
        if (marked.size() == 1) {
            pickSingleOutput(marked.get(0));
            return;
        }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        Uri start = session.lastFolder() == null ? session.video().uri
                : DocumentsContract.buildDocumentUriUsingTree(session.lastFolder(),
                        DocumentsContract.getTreeDocumentId(session.lastFolder()));
        intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, start);
        launch(intent, SAVE_FOLDER);
    }

    private void launch(Intent intent, int request) {
        try {
            startActivityForResult(intent, request);
        } catch (ActivityNotFoundException error) {
            pendingTrack = -1;
            pendingExtension = null;
            session.report(getString(R.string.no_picker_title), getString(R.string.no_picker));
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        long track = pendingTrack;
        String extension = pendingExtension;
        pendingTrack = -1;
        pendingExtension = null;
        Uri uri = data == null ? null : data.getData();
        if (result == RESULT_OK && uri != null) {
            if (request == OPEN_FILE) pickerResult = () -> session.open(uri);
            if (request == SAVE_FILE && extension != null) {
                pickerResult = () -> {
                    session.saveAs(uri, track, extension);
                    askForNotifications();
                };
            }
            if (request == SAVE_FOLDER) {
                pickerResult = () -> {
                    session.saveMarked(uri);
                    askForNotifications();
                };
            }
        }
        deliverPickerResult();
    }

    /** Waits until the activity is in front. Android refuses to start the service before that. */
    private void deliverPickerResult() {
        if (!resumed || pickerResult == null) return;
        Runnable action = pickerResult;
        pickerResult = null;
        action.run();
    }

    /** Asked once, when there is first something to notify about. Saving works without it. */
    private void askForNotifications() {
        if (Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED) {
            return;
        }
        if (getPreferences(MODE_PRIVATE).getBoolean("asked_progress_notifications", false)) return;
        getPreferences(MODE_PRIVATE).edit().putBoolean("asked_progress_notifications", true).apply();
        requestPermissions(new String[] { Manifest.permission.POST_NOTIFICATIONS }, NOTIFICATIONS);
    }
}
