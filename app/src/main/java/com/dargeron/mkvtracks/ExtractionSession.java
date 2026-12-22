package com.dargeron.mkvtracks;

import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Owns the open video and the current operation for the lifetime of the app process. */
final class ExtractionSession {
    private static ExtractionSession instance;
    private static final int BUFFER_SIZE = 128 * 1024;

    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final List<Runnable> listeners = new ArrayList<>();
    private InputSource source;
    private PreparedSubtitle retrySubtitle;

    Job current;
    String status = "Choose an MKV or MP4 to see its tracks.";
    boolean failed;
    boolean saved;

    // The activity, service, and session API all share the main thread.
    static ExtractionSession get(Context context) {
        if (instance == null) instance = new ExtractionSession(context.getApplicationContext());
        return instance;
    }

    private ExtractionSession(Context context) {
        this.context = context;
    }

    void observe(Runnable listener) {
        listeners.add(listener);
        listener.run();
    }

    void removeObserver(Runnable listener) {
        listeners.remove(listener);
    }

    private void updateObservers() {
        for (Runnable listener : new ArrayList<>(listeners)) listener.run();
    }

    String filename() {
        return source == null ? null : source.name;
    }

    List<? extends MediaTrack> tracks() {
        return source == null ? Collections.emptyList() : source.tracks;
    }

    void open(Uri uri) {
        begin(new Job(uri, null, null, "Reading tracks…"));
    }

    void extract(Uri uri, long trackNumber, String extension) {
        for (MediaTrack track : tracks()) {
            if (track.number == trackNumber && extension != null) {
                begin(new Job(uri, track, extension, "Extracting track " + trackNumber + "…"));
                return;
            }
        }
        rejectOutput(uri, "Open the video again to resume.");
    }

    String retrySubtitleName() {
        return retrySubtitle == null ? null : retrySubtitle.name;
    }

    void saveSubtitleAgain(Uri uri) {
        PreparedSubtitle prepared = retrySubtitle;
        if (prepared == null) {
            rejectOutput(uri, "Extract the subtitle again to save it.");
            return;
        }
        begin(new Job(uri, prepared.track, prepared.extension, "Saving subtitle…", prepared));
    }

    private void begin(Job job) {
        if (current != null) {
            if (job.isExport()) rejectOutput(job.uri, "An operation is already in progress.");
            return;
        }
        current = job;
        status = job.initialStatus;
        failed = false;
        saved = false;
        try {
            context.startForegroundService(new Intent(context, ExtractionService.class));
        } catch (RuntimeException error) {
            failToStart(job);
            return;
        }
        updateObservers();
    }

    void failToStart(Job job) {
        if (job.isExport()) {
            worker.execute(() -> {
                boolean removed = removeCreatedDocument(job.uri);
                main.post(() -> complete(job, "Android could not start the background operation."
                        + partialWarning(removed), true, false));
            });
        } else {
            complete(job, "Android could not start the background operation.", true, false);
        }
    }

    private void rejectOutput(Uri uri, String message) {
        worker.execute(() -> {
            boolean removed = removeCreatedDocument(uri);
            main.post(() -> {
                if (current != null) return;
                status = message + partialWarning(removed);
                failed = true;
                saved = false;
                updateObservers();
            });
        });
    }

    void cancel() {
        Job job = current;
        if (job == null || !job.cancel()) return;
        status = "Cancelling…";
        updateObservers();
    }

    void run(Job job, Runnable finished) {
        InputSource input = source;
        PreparedSubtitle previousSubtitle = retrySubtitle;
        retrySubtitle = null;
        worker.execute(() -> {
            if (previousSubtitle != null && previousSubtitle != job.preparedSubtitle) {
                previousSubtitle.file.delete();
            }
            Result result;
            if (!job.isExport()) result = load(job, input);
            else if (job.track.type == MediaTrack.SUBTITLE) result = exportSubtitle(job, input);
            else result = exportAudio(job, input);
            main.post(() -> {
                if (result.source != null) source = result.source;
                retrySubtitle = result.retrySubtitle;
                complete(job, result.message, result.error, result.saved);
                finished.run();
            });
        });
    }

    private Result load(Job job, InputSource previous) {
        InputSource opened = null;
        try {
            job.checkCancelled();
            clearAbandonedFiles("mkv-input-", previous == null ? null : previous.temp);
            clearAbandonedFiles("mkv-subtitle-", null);
            clearAbandonedFiles("mp4-audio-", null);
            String name = displayName(job.uri, "Video");
            opened = openInput(job, name);
            if (isMatroska(opened.stream.getChannel())) {
                opened.video = new Matroska(opened.stream.getChannel(), job::update);
                opened.tracks = opened.video.tracks;
            } else {
                opened.tracks = Mp4Audio.tracks(opened.stream.getFD(), job::update);
            }
            job.commit();
            closeInput(previous);
            String message = opened.tracks.isEmpty()
                    ? (opened.video == null ? "This file has no audio tracks."
                            : "This file has no audio or subtitle tracks.")
                    : "Tap a track to save it.";
            return new Result(opened, message, false, false);
        } catch (IOException | RuntimeException error) {
            closeInput(opened);
            return new Result(null, job.cancelled ? "Opening cancelled."
                    : message(error, "Could not read this video."), !job.cancelled, false);
        }
    }

    private static boolean isMatroska(FileChannel channel) throws IOException {
        ByteBuffer header = ByteBuffer.allocate(Integer.BYTES);
        while (header.hasRemaining()) {
            if (channel.read(header, header.position()) <= 0) return false;
        }
        return header.getInt(0) == Matroska.EBML;
    }

    private InputSource openInput(Job job, String name) throws IOException {
        ParcelFileDescriptor descriptor = context.getContentResolver().openFileDescriptor(job.uri, "r");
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
            temp = File.createTempFile("mkv-input-", ".tmp", context.getCacheDir());
            long size = descriptor.getStatSize();
            long copied = 0;
            job.setStage("Preparing a local copy…");
            try (OutputStream out = new FileOutputStream(temp)) {
                byte[] buffer = new byte[BUFFER_SIZE];
                while (true) {
                    job.checkCancelled();
                    int count = input.read(buffer);
                    if (count == -1) break;
                    out.write(buffer, 0, count);
                    copied += count;
                    job.update(size > 0 ? (int) Math.min(99, 100.0 * copied / size) : -1);
                }
            }
            job.setStage("Reading tracks…");
            return new InputSource(name, new FileInputStream(temp), temp);
        } catch (IOException | RuntimeException error) {
            if (temp != null) temp.delete();
            throw error;
        }
    }

    private Result exportSubtitle(Job job, InputSource input) {
        PreparedSubtitle prepared = job.preparedSubtitle;
        File temp = prepared == null ? null : prepared.file;
        boolean keepForRetry = false;
        try {
            job.checkCancelled();
            if (prepared == null) {
                clearAbandonedFiles("mkv-subtitle-", null);
                String name = displayName(job.uri, outputName(job));
                temp = File.createTempFile("mkv-subtitle-", ".tmp", context.getCacheDir());
                try (OutputStream output = new BufferedOutputStream(new FileOutputStream(temp))) {
                    input.video.export((Matroska.Track) job.track, job.extension, output, job::update);
                }
                prepared = new PreparedSubtitle(temp, name, job.track, job.extension);
            }

            job.setStage("Saving subtitle…");
            savePreparedFile(job, prepared.file);
            job.commit();
            return new Result(null, "Saved " + displayName(job.uri, prepared.name), false, true);
        } catch (IOException | RuntimeException error) {
            boolean removed = removeCreatedDocument(job.uri);
            keepForRetry = !job.isCancelled() && prepared != null && prepared.file.isFile();
            String detail = "Extraction cancelled.";
            if (!job.isCancelled()) {
                String stage = prepared == null ? "Could not extract the subtitle."
                        : "Could not save the subtitle to this folder.";
                detail = stage + " " + message(error, "I/O error.");
                if (keepForRetry) detail += " Choose another folder to save it.";
            }
            return new Result(null, detail + partialWarning(removed),
                    !job.isCancelled() || !removed, false, keepForRetry ? prepared : null);
        } finally {
            if (temp != null && !keepForRetry) temp.delete();
        }
    }

    private void savePreparedFile(Job job, File file) throws IOException {
        job.checkCancelled();
        try (FileInputStream input = new FileInputStream(file)) {
            long length = input.getChannel().size();
            // The picker created a new document. Write mode also works with pipe-backed providers.
            OutputStream raw = context.getContentResolver().openOutputStream(job.uri, "w");
            if (raw == null) throw new IOException("Android could not open the destination file.");
            try (OutputStream output = new BufferedOutputStream(raw, BUFFER_SIZE)) {
                byte[] buffer = new byte[BUFFER_SIZE];
                long copied = 0;
                while (true) {
                    job.checkCancelled();
                    int count = input.read(buffer);
                    if (count < 0) break;
                    output.write(buffer, 0, count);
                    copied += count;
                    job.update(length > 0 ? (int) (100.0 * copied / length) : -1);
                }
            }
        }
    }

    private Result exportAudio(Job job, InputSource input) {
        File temp = null;
        boolean saving = false;
        try {
            job.checkCancelled();
            if (input.video == null) {
                temp = File.createTempFile("mp4-audio-", ".tmp", context.getCacheDir());
                Mp4Audio.export(input.stream.getFD(), job.track, temp, job::update);
                job.setStage("Saving audio…");
                saving = true;
                savePreparedFile(job, temp);
            } else {
                OutputStream raw = context.getContentResolver().openOutputStream(job.uri, "wt");
                if (raw == null) throw new IOException("Android could not open the destination file.");
                try (OutputStream output = new BufferedOutputStream(raw, BUFFER_SIZE)) {
                    input.video.export((Matroska.Track) job.track, job.extension, output, job::update);
                }
            }
            job.commit();
            String name = displayName(job.uri, outputName(job));
            return new Result(null, "Saved " + name, false, true);
        } catch (IOException | RuntimeException error) {
            boolean removed = removeCreatedDocument(job.uri);
            String detail = job.cancelled ? "Extraction cancelled." : message(error, "Extraction failed.");
            if (saving && !job.cancelled) detail = "Could not save the audio to this folder. " + detail;
            return new Result(null, detail + partialWarning(removed),
                    !job.cancelled || !removed, false);
        } finally {
            if (temp != null) temp.delete();
        }
    }

    private static String outputName(Job job) {
        return "track " + job.track.number + "." + job.extension;
    }

    private void complete(Job job, String message, boolean error, boolean exported) {
        if (current != job) return;
        current = null;
        status = message;
        failed = error;
        saved = exported;
        updateObservers();
    }

    private boolean removeCreatedDocument(Uri uri) {
        try {
            return DocumentsContract.deleteDocument(context.getContentResolver(), uri);
        } catch (Exception ignored) {
            return false;
        }
    }

    private static String partialWarning(boolean removed) {
        return removed ? "" : " The destination may contain a partial file.";
    }

    private String displayName(Uri uri, String fallback) {
        try (Cursor cursor = context.getContentResolver().query(uri,
                new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) return cursor.getString(0);
        } catch (RuntimeException ignored) {
            // A provider can omit filename metadata.
        }
        return fallback;
    }

    private void clearAbandonedFiles(String prefix, File keep) {
        File[] copies = context.getCacheDir().listFiles((dir, name) ->
                name.startsWith(prefix) && name.endsWith(".tmp"));
        if (copies == null) return;
        for (File copy : copies) {
            if (!copy.equals(keep)) copy.delete();
        }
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

    private static String message(Exception error, String fallback) {
        String detail = error.getMessage();
        return detail == null || detail.trim().isEmpty() ? fallback : detail;
    }

    final class Job {
        final Uri uri;
        final MediaTrack track;
        final String extension;
        final PreparedSubtitle preparedSubtitle;
        int progress = -1;
        private final String initialStatus;
        private volatile boolean cancelled;
        private boolean committed;
        private long reportedAt;
        private int reportedPercent = -2;

        Job(Uri uri, MediaTrack track, String extension, String initialStatus) {
            this(uri, track, extension, initialStatus, null);
        }

        Job(Uri uri, MediaTrack track, String extension, String initialStatus,
            PreparedSubtitle preparedSubtitle) {
            this.uri = uri;
            this.track = track;
            this.extension = extension;
            this.initialStatus = initialStatus;
            this.preparedSubtitle = preparedSubtitle;
        }

        boolean isExport() {
            return track != null;
        }

        boolean isCancelled() {
            return cancelled;
        }

        synchronized boolean cancel() {
            if (committed || cancelled) return false;
            cancelled = true;
            return true;
        }

        void checkCancelled() throws InterruptedIOException {
            if (cancelled) throw new InterruptedIOException("Cancelled");
        }

        synchronized void commit() throws InterruptedIOException {
            checkCancelled();
            committed = true;
        }

        void setStage(String value) {
            reportedAt = 0;
            reportedPercent = -2;
            main.post(() -> {
                if (current != this || cancelled) return;
                status = value;
                progress = -1;
                updateObservers();
            });
        }

        void update(int percent) throws InterruptedIOException {
            checkCancelled();
            long now = SystemClock.uptimeMillis();
            int clamped = Math.min(99, percent);
            if (now - reportedAt < 200 || reportedPercent >= clamped) return;
            reportedAt = now;
            reportedPercent = clamped;
            main.post(() -> {
                if (current != this || cancelled) return;
                progress = clamped;
                updateObservers();
            });
        }
    }

    private static final class Result {
        final InputSource source;
        final String message;
        final boolean error;
        final boolean saved;
        final PreparedSubtitle retrySubtitle;

        Result(InputSource source, String message, boolean error, boolean saved) {
            this(source, message, error, saved, null);
        }

        Result(InputSource source, String message, boolean error, boolean saved,
               PreparedSubtitle retrySubtitle) {
            this.source = source;
            this.message = message;
            this.error = error;
            this.saved = saved;
            this.retrySubtitle = retrySubtitle;
        }
    }

    private static final class PreparedSubtitle {
        final File file;
        final String name;
        final MediaTrack track;
        final String extension;

        PreparedSubtitle(File file, String name, MediaTrack track, String extension) {
            this.file = file;
            this.name = name;
            this.track = track;
            this.extension = extension;
        }
    }

    private static final class InputSource {
        final String name;
        final FileInputStream stream;
        final File temp;
        Matroska video;
        List<? extends MediaTrack> tracks;

        InputSource(String name, FileInputStream stream, File temp) {
            this.name = name;
            this.stream = stream;
            this.temp = temp;
        }
    }
}
