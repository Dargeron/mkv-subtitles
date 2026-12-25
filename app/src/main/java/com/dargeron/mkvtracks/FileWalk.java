package com.dargeron.mkvtracks;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Queue;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Walks every cluster of a file. When the index gives cluster positions, several threads each take a
 * part of the file, because flash storage answers several small reads at once faster than one by one.
 *
 * <p>Parts are handed over in file order. Each must end exactly where the next begins, which proves that
 * together they cover the same elements as one walk from start to end. If a part does not fit, a
 * single thread carries on from the last position that is certain.
 */
final class FileWalk {
    /** Receives what a walk finds. */
    interface Plan<V extends ClusterWalker.Visitor> {
        /** A visitor for one part, used on a worker thread. */
        V forPart();

        /** A visitor for everything that is left, used on the calling thread. */
        V forRest();

        /** Called on the calling thread, in file order, after a visitor has seen all of its part. */
        void accept(V visitor) throws IOException;
    }

    private static final long PART_SIZE = 8L * 1024 * 1024;
    private static final int CANCEL_CHECK_MS = 200;

    private final Matroska video;
    private final int threads;
    private final Queue<EbmlReader> readers = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean stopped = new AtomicBoolean();
    /** True if more than one thread did the work. For tests and measurements. */
    boolean parallel;

    FileWalk(Matroska video, int threads) {
        this.video = video;
        this.threads = threads;
    }

    /** Returns false if the file ended before its declared end. */
    <V extends ClusterWalker.Visitor> boolean run(CueIndex index, Plan<V> plan, Matroska.Progress progress)
            throws IOException {
        long from = video.firstCluster;
        long[] bounds = threads > 1 && index != null ? bounds(index) : new long[0];
        if (bounds.length > 2) {
            parallel = true;
            from = runParts(bounds, plan, progress);
        }
        if (from == video.segmentEnd) return true;
        V rest = plan.forRest();
        boolean reachedEnd = new ClusterWalker(video, video.newReader(), rest,
                at -> progress.update(percent(at))).walk(from, video.segmentEnd);
        plan.accept(rest);
        return reachedEnd;
    }

    /** Returns the position up to which parts were accepted. */
    private <V extends ClusterWalker.Visitor> long runParts(long[] bounds, Plan<V> plan, Matroska.Progress progress)
            throws IOException {
        ExecutorService workers = Executors.newFixedThreadPool(threads);
        ArrayDeque<Future<V>> pending = new ArrayDeque<>();
        int submitted = 0, accepted = 0;
        try {
            while (accepted + 1 < bounds.length) {
                // Only a few parts are in flight, which limits the memory that their blocks occupy.
                while (pending.size() < threads + 1 && submitted + 1 < bounds.length) {
                    pending.add(workers.submit(part(plan, bounds[submitted], bounds[submitted + 1])));
                    submitted++;
                }
                progress.update(percent(bounds[accepted]));
                V part = await(pending.remove(), progress, percent(bounds[accepted]));
                if (part == null) return bounds[accepted];
                plan.accept(part);
                accepted++;
            }
            return bounds[accepted];
        } finally {
            stopped.set(true);
            // Not shutdownNow: interrupting a read would close the channel that all readers share.
            workers.shutdown();
        }
    }

    private <V extends ClusterWalker.Visitor> Callable<V> part(Plan<V> plan, long from, long to) {
        return () -> {
            EbmlReader reader = readers.poll();
            if (reader == null) reader = video.newReader();
            V visitor = plan.forPart();
            boolean complete = new ClusterWalker(video, reader, visitor, at -> {
                if (stopped.get()) throw new InterruptedIOException("Cancelled");
            }).walk(from, to);
            readers.add(reader);
            return complete ? visitor : null;
        };
    }

    /** Waits for a part while staying able to cancel. Returns null if the part could not be used. */
    private static <V> V await(Future<V> part, Matroska.Progress progress, int percent) throws IOException {
        while (true) {
            try {
                return part.get(CANCEL_CHECK_MS, TimeUnit.MILLISECONDS);
            } catch (TimeoutException waiting) {
                progress.update(percent);
            } catch (ExecutionException error) {
                if (error.getCause() instanceof Error) throw (Error) error.getCause();
                // The walk that continues from here finds out whether the index or the file is at fault.
                return null;
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("Cancelled");
            }
        }
    }

    private int percent(long position) {
        return (int) Math.min(99, 100.0 * (position - video.firstCluster)
                / Math.max(1, video.segmentEnd - video.firstCluster));
    }

    private long[] bounds(CueIndex index) {
        long[] clusters = index.clusters();
        long[] bounds = new long[clusters.length + 2];
        int count = 1;
        bounds[0] = video.firstCluster;
        for (long cluster : clusters) {
            if (cluster - bounds[count - 1] >= PART_SIZE && cluster < video.segmentEnd) bounds[count++] = cluster;
        }
        bounds[count++] = video.segmentEnd;
        return Arrays.copyOf(bounds, count);
    }
}
