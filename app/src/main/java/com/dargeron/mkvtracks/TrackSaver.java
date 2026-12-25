package com.dargeron.mkvtracks;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Carries out one save job on a worker thread. */
final class TrackSaver {
    static final String STAGED_PREFIX = "staged-";

    interface Listener extends Matroska.Progress {
        /** Something about an item changed that has to be on record before work goes on. */
        void itemChanged();
    }

    private final Context context;
    private final VideoSource video;
    private final Job job;
    private final Listener listener;

    TrackSaver(Context context, VideoSource video, Job job, Listener listener) {
        this.context = context;
        this.video = video;
        this.job = job;
        this.listener = listener;
    }

    /** Each item ends up saved or failed, unless the job is cancelled, which throws. */
    void run() throws InterruptedIOException {
        deleteStagedFiles();
        List<Job.Item> known = new ArrayList<>();
        for (Job.Item item : job.items) {
            MediaTrack track = video.track(item.track);
            if (track == null) {
                fail(item, null, new MediaException("The video no longer has this track. Open it again."));
            } else {
                known.add(item);
            }
        }
        if (video.matroska != null) saveMatroska(known);
        else saveMp4(known);
    }

    // --- Matroska ---

    private void saveMatroska(List<Job.Item> items) throws InterruptedIOException {
        Outputs outputs = new Outputs();
        for (Job.Item item : items) {
            outputs.items.put(new Extraction.Request((Matroska.Track) video.track(item.track), item.extension), item);
        }
        try {
            new Extraction(video.matroska, video.finder, outputs, listener)
                    .run(new ArrayList<>(outputs.items.keySet()));
        } catch (InterruptedIOException error) {
            outputs.discardUnfinished();
            throw error;
        } catch (IOException | RuntimeException | OutOfMemoryError error) {
            for (Map.Entry<Extraction.Request, Job.Item> entry : outputs.items.entrySet()) {
                if (entry.getValue().state == Job.State.WAITING) outputs.fail(entry.getKey(), error);
            }
        }
    }

    /** Audio goes straight to its destination. Subtitles are small and are finished in private storage first. */
    private final class Outputs implements Extraction.Handler {
        final Map<Extraction.Request, Job.Item> items = new LinkedHashMap<>();
        private final Map<Extraction.Request, Destination> destinations = new HashMap<>();
        private final Map<Extraction.Request, File> staged = new HashMap<>();

        @Override
        public TrackOutput open(Extraction.Request request) throws IOException {
            if (!request.track.isAudio()) {
                File file = stagedFile();
                staged.put(request, file);
                FileOutputStream stream = new FileOutputStream(file);
                return new TrackOutput(stream, stream.getChannel());
            }
            Destination destination = new Destination(context, job, items.get(request));
            destinations.put(request, destination);
            destination.create();
            listener.itemChanged();
            return destination.open(request.track.bytes);
        }

        @Override
        public void saved(Extraction.Request request) throws IOException {
            Job.Item item = items.get(request);
            Destination destination = destinations.get(request);
            if (destination == null) {
                destination = new Destination(context, job, item);
                destinations.put(request, destination);
                File file = staged.remove(request);
                try {
                    copyTo(destination, file);
                } finally {
                    file.delete();
                }
            }
            succeed(item, destination);
        }

        @Override
        public void failed(Extraction.Request request, IOException error) {
            fail(request, error);
        }

        void fail(Extraction.Request request, Throwable error) {
            File file = staged.remove(request);
            if (file != null) file.delete();
            TrackSaver.this.fail(items.get(request), destinations.get(request), error);
        }

        void discardUnfinished() {
            for (File file : staged.values()) file.delete();
            for (Map.Entry<Extraction.Request, Job.Item> entry : items.entrySet()) {
                discard(entry.getValue(), destinations.get(entry.getKey()));
            }
        }
    }

    // --- MP4 ---

    /** An MP4 file has an exact index of its own, so each track only costs what it holds. */
    private void saveMp4(List<Job.Item> items) throws InterruptedIOException {
        for (int i = 0; i < items.size(); i++) {
            Job.Item item = items.get(i);
            Destination destination = new Destination(context, job, item);
            int done = i;
            File file = null;
            try {
                file = stagedFile();
                Mp4Audio.export(video.stream.getFD(), video.track(item.track), file, percent -> listener.update(
                        percent < 0 && items.size() == 1 ? -1 : (100 * done + Math.max(0, percent)) / items.size()));
                copyTo(destination, file);
                succeed(item, destination);
            } catch (InterruptedIOException error) {
                for (Job.Item rest : items) discard(rest, rest == item ? destination : null);
                throw error;
            } catch (IOException | RuntimeException | OutOfMemoryError error) {
                fail(item, destination, error);
            } finally {
                if (file != null) file.delete();
            }
        }
    }

    // --- Shared ---

    private File stagedFile() throws IOException {
        return File.createTempFile(STAGED_PREFIX, ".tmp", context.getCacheDir());
    }

    private void deleteStagedFiles() {
        File[] files = context.getCacheDir().listFiles((folder, name) -> name.startsWith(STAGED_PREFIX));
        if (files != null) for (File file : files) file.delete();
    }

    private void copyTo(Destination destination, File file) throws IOException {
        destination.create();
        listener.itemChanged();
        try (FileInputStream input = new FileInputStream(file);
             TrackOutput output = destination.open(file.length())) {
            byte[] buffer = new byte[256 * 1024];
            int count;
            while ((count = input.read(buffer)) >= 0) {
                job.checkCancelled();
                output.write(buffer, 0, count);
            }
        }
    }

    private void succeed(Job.Item item, Destination destination) {
        item.savedName = destination.complete();
        item.state = Job.State.SAVED;
        listener.itemChanged();
    }

    private void fail(Job.Item item, Destination destination, Throwable error) {
        discard(item, destination);
        item.problem = describe(error);
        item.details = details(error);
        item.placeAtFault = error instanceof Destination.PlaceException
                || (error instanceof IOException && !(error instanceof MediaException));
        item.state = Job.State.FAILED;
        listener.itemChanged();
    }

    private void discard(Job.Item item, Destination destination) {
        if (item.state == Job.State.SAVED) return;
        // The user named this file. Saving can only continue later if it stays where it is.
        if (job.isTimedOut() && job.folder == null) return;
        (destination != null ? destination : new Destination(context, job, item)).discard();
    }

    /** What went wrong, in words that say what to do next. */
    static String describe(Throwable error) {
        if (error instanceof OutOfMemoryError) {
            return "The device ran out of memory. Close other apps and try again, or save the track as .mks.";
        }
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            String message = String.valueOf(cause.getMessage());
            if (message.contains("ENOSPC") || message.contains("No space left")) {
                return "The storage is full. Free some space or choose another place.";
            }
            if (message.contains("EFBIG") || message.contains("File too large")) {
                return "The file is too large for this storage. Cards in the FAT32 format hold files up to 4 GB.";
            }
        }
        if (error instanceof MediaException) return error.getMessage();
        if (error instanceof SecurityException) {
            return "Android no longer allows access to the file. Open the video again.";
        }
        return "Reading or writing stopped unexpectedly. Check that the storage is still connected, then try again.";
    }

    static String details(Throwable error) {
        StringWriter text = new StringWriter();
        error.printStackTrace(new PrintWriter(text));
        String trace = text.toString();
        return trace.length() > 4000 ? trace.substring(0, 4000) : trace;
    }
}
