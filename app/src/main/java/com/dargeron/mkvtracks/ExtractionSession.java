package com.dargeron.mkvtracks;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.UriPermission;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Owns the open video, the user's choices and the current job for the lifetime of the process. The
 * activity and the service only observe it. All methods belong to the main thread.
 */
final class ExtractionSession {
    private static final int REPORT_INTERVAL_MS = 200;
    private static ExtractionSession instance;

    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final List<Runnable> observers = new ArrayList<>();
    private final SessionStore store;
    private VideoSource video;
    private Job job;
    /** What to do once the video that is being opened is ready. */
    private Runnable afterOpening;

    static ExtractionSession get(Context context) {
        if (instance == null) instance = new ExtractionSession(context.getApplicationContext());
        return instance;
    }

    private ExtractionSession(Context context) {
        this.context = context;
        store = new SessionStore(context);
        if (store.video != null) reopen();
        else if (store.unfinished != null) forgetUnfinished();
    }

    // --- State ---

    void observe(Runnable observer) {
        observers.add(observer);
        observer.run();
    }

    void removeObserver(Runnable observer) {
        observers.remove(observer);
    }

    private void changed() {
        for (Runnable observer : new ArrayList<>(observers)) observer.run();
    }

    private void storeAndNotify() {
        store.write();
        changed();
    }

    /** The open video, or null. */
    VideoSource video() {
        return video;
    }

    /** The current job, or null. */
    Job job() {
        return job;
    }

    Notice notice() {
        return store.notice;
    }

    Uri lastFolder() {
        return store.lastFolder;
    }

    Formats.Choice choice() {
        return store.choice;
    }

    void choose(Formats.Choice choice) {
        store.choice = choice;
        storeAndNotify();
    }

    boolean isMarked(MediaTrack track) {
        return store.marks.contains(track.number);
    }

    /** The marked tracks in the order of the file. */
    List<MediaTrack> marked() {
        List<MediaTrack> result = new ArrayList<>();
        if (video != null) for (MediaTrack track : video.tracks) if (isMarked(track)) result.add(track);
        return result;
    }

    void mark(Collection<? extends MediaTrack> tracks, boolean marked) {
        for (MediaTrack track : tracks) {
            if (marked) store.marks.add(track.number);
            else store.marks.remove(track.number);
        }
        if (canDropNotice()) store.notice = null;
        storeAndNotify();
    }

    /** The name that a track was last saved under, or null. */
    String savedName(MediaTrack track) {
        return store.saved.get(track.number);
    }

    /** An unfinished save must not vanish because of an unrelated tap. */
    private boolean canDropNotice() {
        return store.notice != null && store.notice.kind != Notice.Kind.INTERRUPTED;
    }

    void dismissNotice() {
        if (store.unfinished != null) forgetUnfinished();
        store.notice = null;
        storeAndNotify();
    }

    void report(String title, String body) {
        store.notice = new Notice(Notice.Kind.PROBLEM, title, body, "", Notice.Action.NONE);
        storeAndNotify();
    }

    // --- Opening ---

    void open(Uri uri) {
        if (job != null) return;
        try {
            // Allows the same video to be opened again after the process ends.
            context.getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (SecurityException error) {
            // Not every app that provides files offers this. The video then has to be picked again.
        }
        start(Job.open(uri), context.getString(R.string.stage_reading));
    }

    private void reopen() {
        Job reopening = Job.open(store.video);
        reopening.restoring = true;
        start(reopening, context.getString(R.string.stage_reopening, store.videoName));
    }

    private void load(Job opening) {
        Reporter reporter = new Reporter(opening);
        try {
            VideoSource opened = VideoSource.open(context, opening.video,
                    opening.restoring ? store.copy : null, !opening.restoring, reporter);
            opening.finishing();
            main.post(() -> opened(opening, opened));
        } catch (IOException | RuntimeException | OutOfMemoryError error) {
            main.post(() -> openingFailed(opening, error));
        }
    }

    private void opened(Job opening, VideoSource opened) {
        VideoSource previous = video;
        if (!opening.restoring) {
            if (store.unfinished != null) forgetUnfinished();
            store.marks.clear();
            store.saved.clear();
            store.notice = null;
            store.videoName = opened.name;
        }
        if (opened.cutShort() && store.notice == null) {
            store.notice = new Notice(Notice.Kind.INFO, context.getString(R.string.cut_short_title),
                    context.getString(R.string.cut_short_body), "", Notice.Action.NONE);
        }
        if (opening.restoring && store.unfinished != null) offerToContinue();
        video = opened;
        store.video = opened.uri;
        store.copy = opened.copy;
        job = null;
        store.write();
        releasePermissions();
        worker.execute(() -> {
            if (previous != null) previous.close();
            VideoSource.deleteCopiesExcept(context, opened.copy);
        });
        Runnable next = afterOpening;
        afterOpening = null;
        if (next != null) next.run();
        changed();
    }

    private void openingFailed(Job opening, Throwable error) {
        job = null;
        if (opening.restoring) {
            store.notice = new Notice(Notice.Kind.INFO,
                    context.getString(R.string.reopen_failed_title, store.videoName),
                    context.getString(R.string.reopen_failed_body), TrackSaver.details(error), Notice.Action.NONE);
            store.video = null;
            store.copy = null;
            store.marks.clear();
            store.saved.clear();
            if (store.unfinished != null) forgetUnfinished();
        } else if (opening.isCancelled()) {
            store.notice = new Notice(Notice.Kind.INFO, context.getString(R.string.open_cancelled), "", "",
                    Notice.Action.NONE);
        } else {
            store.notice = new Notice(Notice.Kind.PROBLEM, context.getString(R.string.open_failed),
                    TrackSaver.describe(error), TrackSaver.details(error), Notice.Action.NONE);
        }
        Runnable next = afterOpening;
        afterOpening = null;
        store.write();
        if (next != null) next.run();
        changed();
    }

    // --- Saving ---

    /** Saves one track in a file that the user just named. */
    void saveAs(Uri document, long track, String extension) {
        if (waitForVideo(() -> saveAs(document, track, extension))) return;
        if (job != null || video == null || video.track(track) == null) {
            worker.execute(() -> Destination.delete(context.getContentResolver(), document));
            if (job == null) report(context.getString(R.string.save_failed), context.getString(R.string.video_gone));
            return;
        }
        takeWritePermission(document);
        Job save = Job.saveAs();
        String name = fileName(video.track(track), extension);
        save.items.add(new Job.Item(track, extension, name, document));
        startSaving(save);
    }

    /** Saves the marked tracks in a folder. */
    void saveMarked(Uri folder) {
        if (waitForVideo(() -> saveMarked(folder))) return;
        List<MediaTrack> tracks = marked();
        if (job != null || tracks.isEmpty()) return;
        takeWritePermission(folder);
        store.lastFolder = folder;
        Job save = Job.saveInFolder(folder);
        for (MediaTrack track : tracks) {
            String extension = Formats.extension(track, store.choice);
            save.items.add(new Job.Item(track.number, extension, fileName(track, extension), null));
        }
        startSaving(save);
    }

    /** After a restart, a picker can answer before the video is open again. */
    private boolean waitForVideo(Runnable action) {
        if (job == null || job.isSave()) return false;
        afterOpening = action;
        return true;
    }

    private void takeWritePermission(Uri uri) {
        try {
            context.getContentResolver().takePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } catch (SecurityException error) {
            // Access then lasts until the process ends, which is enough unless saving is interrupted.
        }
    }

    /** Continues a save that the end of the process interrupted. */
    void continueSaving() {
        Job unfinished = store.unfinished;
        if (job != null || unfinished == null || video == null) return;
        // In a folder the file starts again under a new name. A file that the user named is reused.
        if (unfinished.folder != null) deleteIncompleteFiles(unfinished);
        store.unfinished = null;
        startSaving(unfinished.remaining());
    }

    private void startSaving(Job save) {
        // Saving something else instead means that the interrupted save is no longer wanted.
        if (store.unfinished != null) forgetUnfinished();
        start(save, context.getResources().getQuantityString(R.plurals.stage_saving, save.items.size(),
                save.items.size()));
    }

    private void save(Job save) {
        VideoSource source = video;
        Reporter reporter = new Reporter(save);
        store.writeJob(save);
        boolean cancelled = false;
        try {
            new TrackSaver(context, source, save, reporter).run();
        } catch (InterruptedIOException error) {
            cancelled = true;
        } catch (RuntimeException | OutOfMemoryError error) {
            // Whatever happens, the job has to end, or the app would wait for it forever.
            for (Job.Item item : save.items) {
                if (item.state != Job.State.WAITING) continue;
                item.problem = TrackSaver.describe(error);
                item.details = TrackSaver.details(error);
                item.state = Job.State.FAILED;
            }
        }
        boolean stopped = cancelled;
        Job rest = save.isTimedOut() ? save : null;
        store.writeJob(rest);
        main.post(() -> saved(save, source, stopped));
    }

    private void saved(Job save, VideoSource source, boolean cancelled) {
        job = null;
        for (Job.Item item : save.items) {
            if (item.state != Job.State.SAVED) continue;
            store.saved.put(item.track, item.savedName);
            store.marks.remove(item.track);
        }
        if (cancelled && save.isTimedOut()) {
            store.unfinished = save;
            offerToContinue();
        } else {
            store.notice = outcome(save, source, cancelled);
            releasePermissions();
        }
        storeAndNotify();
    }

    private Notice outcome(Job save, VideoSource source, boolean cancelled) {
        int total = save.items.size();
        int done = save.count(Job.State.SAVED);
        int failed = save.count(Job.State.FAILED);
        Map<String, List<String>> problems = new LinkedHashMap<>();
        boolean tryElsewhere = false;
        StringBuilder details = new StringBuilder();
        for (Job.Item item : save.items) {
            if (item.state != Job.State.FAILED) continue;
            // Such a track stays marked, so that it can be saved elsewhere without looking for it.
            if (item.placeAtFault) store.marks.add(item.track);
            else store.marks.remove(item.track);
            tryElsewhere |= item.placeAtFault;
            problems.computeIfAbsent(item.problem, key -> new ArrayList<>()).add(Long.toString(item.track));
            if (details.length() == 0) details.append(item.details);
        }
        if (cancelled) {
            String body = done == 0 ? context.getString(R.string.cancelled_none)
                    : context.getResources().getQuantityString(R.plurals.cancelled_some, done, done, total);
            return new Notice(Notice.Kind.INFO, context.getString(R.string.cancelled), body, "", Notice.Action.NONE);
        }
        if (failed > 0) {
            String title = done == 0
                    ? context.getResources().getQuantityString(R.plurals.not_saved, total, total)
                    : context.getString(R.string.partly_saved, done, total);
            return new Notice(done == 0 ? Notice.Kind.PROBLEM : Notice.Kind.PARTLY_SAVED, title,
                    describe(problems, total), details.toString(),
                    tryElsewhere ? Notice.Action.SAVE_ELSEWHERE : Notice.Action.NONE);
        }
        String title = context.getResources().getQuantityString(R.plurals.saved, total, total);
        String body = total == 1 ? save.items.get(0).savedName
                : context.getString(R.string.saved_in, folderName(save.folder));
        if (source.cutShort()) {
            return new Notice(Notice.Kind.PARTLY_SAVED, title,
                    body + "\n" + context.getString(R.string.saved_cut_short), "", Notice.Action.NONE);
        }
        return new Notice(Notice.Kind.SAVED, title, body, "", Notice.Action.NONE);
    }

    /** Names the tracks behind each problem, unless there was only one track in the first place. */
    private String describe(Map<String, List<String>> problems, int total) {
        if (total == 1) return problems.keySet().iterator().next();
        List<String> lines = new ArrayList<>();
        for (Map.Entry<String, List<String>> entry : problems.entrySet()) {
            List<String> tracks = entry.getValue();
            lines.add(context.getResources().getQuantityString(R.plurals.track_problem, tracks.size(),
                    String.join(", ", tracks), entry.getKey()));
        }
        return String.join("\n", lines);
    }

    /** The folder as people know it: "primary:Movies/Show" is Movies/Show. */
    private String folderName(Uri folder) {
        String id = folder == null ? "" : android.provider.DocumentsContract.getTreeDocumentId(folder);
        String path = id.substring(id.indexOf(':') + 1);
        return path.isEmpty() || id.indexOf(':') < 0 ? context.getString(R.string.chosen_folder) : path;
    }

    private void offerToContinue() {
        int left = store.unfinished.items.size() - store.unfinished.count(Job.State.SAVED);
        for (Job.Item item : store.unfinished.items) {
            if (item.state == Job.State.SAVED) store.marks.remove(item.track);
        }
        store.notice = new Notice(Notice.Kind.INTERRUPTED, context.getString(R.string.interrupted_title),
                context.getResources().getQuantityString(R.plurals.interrupted_body, left, left), "",
                Notice.Action.CONTINUE);
    }

    /** Drops an interrupted save together with the incomplete files that it left. */
    private void forgetUnfinished() {
        Job unfinished = store.unfinished;
        store.unfinished = null;
        deleteIncompleteFiles(unfinished);
        worker.execute(() -> store.writeJob(null));
    }

    private void deleteIncompleteFiles(Job unfinished) {
        ContentResolver resolver = context.getContentResolver();
        worker.execute(() -> {
            for (Job.Item item : unfinished.items) {
                if (item.state != Job.State.SAVED && item.output != null) Destination.delete(resolver, item.output);
            }
        });
    }

    /** Android limits how many of these an app may hold, so only the ones still in use are kept. */
    private void releasePermissions() {
        ContentResolver resolver = context.getContentResolver();
        List<Uri> needed = new ArrayList<>(List.of(video == null ? Uri.EMPTY : video.uri,
                store.lastFolder == null ? Uri.EMPTY : store.lastFolder));
        if (store.unfinished != null) {
            for (Job.Item item : store.unfinished.items) if (item.output != null) needed.add(item.output);
        }
        for (UriPermission permission : new ArrayList<>(resolver.getPersistedUriPermissions())) {
            if (needed.contains(permission.getUri())) continue;
            int flags = (permission.isReadPermission() ? Intent.FLAG_GRANT_READ_URI_PERMISSION : 0)
                    | (permission.isWritePermission() ? Intent.FLAG_GRANT_WRITE_URI_PERMISSION : 0);
            try {
                resolver.releasePersistableUriPermission(permission.getUri(), flags);
            } catch (SecurityException error) {
                // It is already gone.
            }
        }
    }

    /** A name for a saved track, such as "Show E01.track-3-chi.srt". */
    String fileName(MediaTrack track, String extension) {
        String name = video.name.replaceFirst("(?i)\\.(mkv|mka|mks|webm|mp4|m4a|m4v|mov)$", "")
                .replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_");
        if (name.codePointCount(0, name.length()) > 80) name = name.substring(0, name.offsetByCodePoints(0, 80));
        String language = track.language().replaceAll("[^A-Za-z0-9-]", "");
        if (language.length() > 20) language = language.substring(0, 20);
        return name + ".track-" + track.number + (language.isEmpty() ? "" : "-" + language) + "." + extension;
    }

    // --- Running jobs ---

    private void start(Job next, String stage) {
        job = next;
        next.stage = stage;
        if (!next.isSave()) {
            // Opening is normally instant. Only a video that has to be copied needs a service.
            worker.execute(() -> load(next));
        } else {
            store.notice = null;
            store.write();
            startService();
            worker.execute(() -> save(next));
        }
        changed();
    }

    /**
     * Keeps the process alive while the app is out of sight. If Android refuses, the job still runs, and
     * its record on disk allows it to be continued if the process ends.
     */
    private void startService() {
        try {
            context.startForegroundService(new Intent(context, ExtractionService.class));
        } catch (RuntimeException error) {
            // For example, the app has just left the screen.
        }
    }

    void cancel() {
        stop(false);
    }

    /** Android limits how long a service of this type may run in the background. */
    void stopForTimeLimit() {
        stop(true);
    }

    private void stop(boolean timeLimit) {
        if (job == null || !job.cancel(timeLimit)) return;
        job.stage = context.getString(R.string.stage_cancelling);
        job.percent = -1;
        changed();
    }

    /** Passes progress from the worker to the main thread, a few times a second at most. */
    private final class Reporter implements VideoSource.Listener, TrackSaver.Listener {
        private final Job owner;
        private long reportedAt;
        private int reported = Integer.MIN_VALUE;

        Reporter(Job owner) {
            this.owner = owner;
        }

        @Override
        public void update(int percent) throws InterruptedIOException {
            owner.checkCancelled();
            if (percent <= reported) return;
            long now = SystemClock.uptimeMillis();
            if (now - reportedAt < REPORT_INTERVAL_MS) return;
            reportedAt = now;
            reported = percent;
            post(() -> owner.percent = percent);
        }

        @Override
        public void copying() {
            post(() -> {
                owner.stage = context.getString(R.string.stage_copying);
                startService();
            });
        }

        @Override
        public void itemChanged() {
            store.writeJob(owner);
            post(() -> {});
        }

        private void post(Runnable change) {
            main.post(() -> {
                if (job != owner || owner.isCancelled()) return;
                change.run();
                changed();
            });
        }
    }

    /** Lets a test start again as Android would after ending the process. */
    static void forgetForTest() {
        instance = null;
    }

    /** Tracks of one type, in the order of the file. */
    List<MediaTrack> tracks(boolean audio) {
        if (video == null) return Collections.emptyList();
        List<MediaTrack> result = new ArrayList<>();
        for (MediaTrack track : video.tracks) if (track.isAudio() == audio) result.add(track);
        return result;
    }
}
