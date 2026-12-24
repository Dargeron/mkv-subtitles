package com.dargeron.mkvtracks;

import com.dargeron.mkvtracks.EbmlReader.DamagedException;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** Saves any number of tracks from one Matroska file, reading through the file at most once. */
final class Extraction {
    /** One track to save, in one format. */
    static final class Request {
        final Matroska.Track track;
        final String extension;

        Request(Matroska.Track track, String extension) {
            this.track = track;
            this.extension = extension;
        }
    }

    /** Provides destinations and hears how each track went. A failed track does not stop the others. */
    interface Handler {
        TrackOutput open(Request request) throws IOException;

        /** The output is complete and closed. */
        void saved(Request request) throws IOException;

        void failed(Request request, IOException error) throws InterruptedIOException;
    }

    /** Audio of one cluster is collected up to this size before it is written. */
    private static final int CLUSTER_LIMIT = 4 * 1024 * 1024;
    /** Audio that one worker thread may hold until its turn. A few such parts exist at a time. */
    private static final int READ_AHEAD_LIMIT = 12 * 1024 * 1024;
    /** Longest playing time that is accepted, as a guard against corrupt timestamps. */
    private static final long MAX_NANOS = 1000L * 3600 * 1_000_000_000;

    private final Matroska video;
    private final BlockFinder finder;
    private final Handler handler;
    private final Matroska.Progress progress;

    Extraction(Matroska video, BlockFinder finder, Handler handler, Matroska.Progress progress) {
        this.video = video;
        this.finder = finder;
        this.handler = handler;
        this.progress = progress;
    }

    void run(List<Request> requests) throws IOException {
        List<Request> audio = new ArrayList<>();
        List<Request> subtitles = new ArrayList<>();
        for (Request request : requests) (request.track.isAudio() ? audio : subtitles).add(request);
        try {
            if (!audio.isEmpty()) copyAudio(audio, !subtitles.isEmpty());
            if (!subtitles.isEmpty()) {
                List<Matroska.Track> tracks = new ArrayList<>();
                for (Request request : subtitles) tracks.add(request.track);
                finder.find(tracks, progress);
            }
        } catch (InterruptedIOException error) {
            throw error;
        } catch (IOException error) {
            // The source itself could not be read, which affects every remaining track alike.
            for (Request request : subtitles) handler.failed(request, error);
            return;
        }
        for (Request request : subtitles) saveSubtitle(request);
    }

    // --- Audio ---

    /** Takes the blocks of one track from one cluster, or from a piece of a very large cluster. */
    private interface ChunkTarget {
        void chunk(int copy, long clusterTime, int firstBlockTime, byte[] blocks, int length) throws IOException;
    }

    /** Loads the blocks of the wanted audio tracks and passes them on a cluster at a time. */
    private static final class AudioCollector implements ClusterWalker.Visitor {
        private final long[] numbers;
        private final byte[][] blocks;
        private final int[] used;
        private final int[] firstTimes;
        private final BlockFinder.Part subtitles;
        private final ChunkTarget target;
        /** Only needed before a cluster ends if the cluster is unusually large. */
        private long lastTime;

        AudioCollector(Matroska video, List<Request> requests, ChunkTarget target) {
            numbers = new long[requests.size()];
            for (int i = 0; i < numbers.length; i++) numbers[i] = requests.get(i).track.number;
            blocks = new byte[numbers.length][64 * 1024];
            used = new int[numbers.length];
            firstTimes = new int[numbers.length];
            subtitles = new BlockFinder.Part(video);
            this.target = target;
        }

        @Override
        public void clusterTime(long time) {
            lastTime = time;
        }

        @Override
        public void block(EbmlReader reader, long track, long start, long end) throws IOException {
            boolean wanted = false;
            for (int i = 0; i < numbers.length; i++) {
                if (numbers[i] != track) continue;
                add(i, reader, start, end);
                wanted = true;
            }
            if (!wanted) subtitles.block(reader, track, start, end);
        }

        private void add(int i, EbmlReader reader, long start, long end) throws IOException {
            if (used[i] == 0) firstTimes[i] = (short) ((reader.octet(end) << 8) | reader.octet(end));
            if (end - start > EbmlReader.MAX_PAYLOAD) throw reader.damaged();
            int size = (int) (end - start);
            if (used[i] + size > blocks[i].length) {
                blocks[i] = Arrays.copyOf(blocks[i], Math.max(used[i] + size, blocks[i].length * 2));
            }
            reader.position = start;
            reader.read(blocks[i], used[i], size);
            used[i] += size;
            if (used[i] >= CLUSTER_LIMIT) flush(i, lastTime);
        }

        private void flush(int i, long time) throws IOException {
            if (used[i] > 0) target.chunk(i, time, firstTimes[i], blocks[i], used[i]);
            used[i] = 0;
        }

        @Override
        public void clusterEnd(long time) throws IOException {
            for (int i = 0; i < numbers.length; i++) flush(i, time);
            subtitles.clusterEnd(time);
        }

        @Override
        public void attachment(long start, long end) {
            subtitles.attachment(start, end);
        }
    }

    /** Audio that a worker thread read ahead of its turn. */
    private static final class ReadAhead {
        final int copy, firstBlockTime;
        final long clusterTime;
        final byte[] blocks;

        ReadAhead(int copy, long clusterTime, int firstBlockTime, byte[] blocks) {
            this.copy = copy;
            this.clusterTime = clusterTime;
            this.firstBlockTime = firstBlockTime;
            this.blocks = blocks;
        }
    }

    /** One output file. A problem with it ends this copy but not the others. */
    private final class AudioCopy {
        final Request request;
        private TrackOutput output;
        private MkvWriter writer;
        private boolean wroteAny;

        AudioCopy(Request request) {
            this.request = request;
        }

        void begin(EbmlReader reader) throws InterruptedIOException {
            try {
                output = handler.open(request);
                writer = new MkvWriter(video, request.track, output);
                writer.begin(reader);
            } catch (IOException error) {
                abandon(error);
            }
        }

        void write(long clusterTime, int firstBlockTime, byte[] blocks, int length) throws InterruptedIOException {
            if (output == null) return;
            try {
                writer.cluster(clusterTime, firstBlockTime, length);
                output.write(blocks, 0, length);
                wroteAny = true;
            } catch (IOException error) {
                abandon(error);
            }
        }

        void finish() throws InterruptedIOException {
            if (output == null) return;
            try {
                if (!wroteAny) throw new MediaException("This track is empty. The file lists it but holds no data for it.");
                writer.finish();
                output.close();
                output = null;
                handler.saved(request);
            } catch (IOException error) {
                abandon(error);
            }
        }

        void abandon(IOException error) throws InterruptedIOException {
            closeQuietly(output);
            output = null;
            if (error instanceof InterruptedIOException) throw (InterruptedIOException) error;
            handler.failed(request, error);
        }
    }

    private void copyAudio(List<Request> requests, boolean subtitlesFollow) throws IOException {
        List<AudioCopy> copies = new ArrayList<>();
        BlockFinder.Part subtitles = new BlockFinder.Part(video);
        try {
            EbmlReader reader = video.newReader();
            for (Request request : requests) {
                AudioCopy copy = new AudioCopy(request);
                copies.add(copy);
                copy.begin(reader);
            }
            finder.walk(subtitles, new AudioPlan(requests, copies, subtitles), percent -> {
                boolean working = subtitlesFollow;
                for (AudioCopy copy : copies) working |= copy.output != null;
                if (!working) throw new NothingLeftException();
                progress.update(percent);
            });
            for (AudioCopy copy : copies) copy.finish();
        } catch (NothingLeftException error) {
            // Every destination failed, and each failure has been reported.
        } catch (InterruptedIOException error) {
            for (AudioCopy copy : copies) closeQuietly(copy.output);
            throw error;
        } catch (IOException error) {
            for (AudioCopy copy : copies) if (copy.output != null) copy.abandon(error);
            throw error;
        }
    }

    /** Ends a walk through the file once no destination is left to write to. */
    private static final class NothingLeftException extends InterruptedIOException {}

    /** A collector together with what it holds back until its turn to be written comes. */
    private static final class AudioPart implements ClusterWalker.Visitor {
        final List<ReadAhead> waiting = new ArrayList<>();
        final AudioCollector collector;
        private int bytes;

        AudioPart(Matroska video, List<Request> requests, ChunkTarget direct) {
            collector = new AudioCollector(video, requests, direct != null ? direct : this::hold);
        }

        private void hold(int copy, long time, int firstBlockTime, byte[] blocks, int length) throws IOException {
            bytes += length;
            // Too much to keep in memory. The walk on the calling thread writes as it reads.
            if (bytes > READ_AHEAD_LIMIT) throw new MediaException("Too much audio in one part.");
            waiting.add(new ReadAhead(copy, time, firstBlockTime, Arrays.copyOf(blocks, length)));
        }

        @Override
        public void block(EbmlReader reader, long track, long start, long end) throws IOException {
            collector.block(reader, track, start, end);
        }

        @Override
        public void clusterTime(long time) {
            collector.clusterTime(time);
        }

        @Override
        public void clusterEnd(long time) throws IOException {
            collector.clusterEnd(time);
        }

        @Override
        public void attachment(long start, long end) {
            collector.attachment(start, end);
        }
    }

    private final class AudioPlan implements FileWalk.Plan<AudioPart> {
        private final List<Request> requests;
        private final List<AudioCopy> copies;
        private final BlockFinder.Part subtitles;

        AudioPlan(List<Request> requests, List<AudioCopy> copies, BlockFinder.Part subtitles) {
            this.requests = requests;
            this.copies = copies;
            this.subtitles = subtitles;
        }

        @Override
        public AudioPart forPart() {
            return new AudioPart(video, requests, null);
        }

        @Override
        public AudioPart forRest() {
            return new AudioPart(video, requests, (copy, time, firstBlockTime, blocks, length) ->
                    copies.get(copy).write(time, firstBlockTime, blocks, length));
        }

        @Override
        public void accept(AudioPart part) throws IOException {
            for (ReadAhead chunk : part.waiting) {
                copies.get(chunk.copy).write(chunk.clusterTime, chunk.firstBlockTime, chunk.blocks, chunk.blocks.length);
            }
            subtitles.append(part.collector.subtitles);
        }
    }

    // --- Subtitles ---

    private void saveSubtitle(Request request) throws InterruptedIOException {
        TrackOutput output = null;
        try {
            BlockList blocks = finder.blocks(request.track);
            if (blocks == null || blocks.size == 0) {
                throw new MediaException("This track is empty. The file lists it but holds no subtitles for it.");
            }
            output = handler.open(request);
            if ("mks".equals(request.extension)) copySubtitle(request.track, blocks, output);
            else convertSubtitle(request, blocks, output);
            output.close();
            handler.saved(request);
        } catch (InterruptedIOException error) {
            closeQuietly(output);
            throw error;
        } catch (IOException error) {
            closeQuietly(output);
            handler.failed(request, error);
        }
    }

    private void copySubtitle(Matroska.Track track, BlockList blocks, TrackOutput output) throws IOException {
        EbmlReader reader = video.newReader();
        Matroska.Checkpoint checkpoint = at -> progress.update(99);
        MkvWriter writer = new MkvWriter(video, track, output);
        writer.begin(reader);
        for (Map.Entry<Long, Long> attachment : finder.attachments().entrySet()) {
            writer.attachment(reader, attachment.getKey(), attachment.getValue(), checkpoint);
        }
        int first = 0;
        while (first < blocks.size) {
            long time = blocks.clusterTime(first);
            long bytes = 0;
            int next = first;
            while (next < blocks.size && blocks.clusterTime(next) == time) {
                bytes += blocks.end(next) - blocks.start(next);
                next++;
            }
            reader.position = blocks.start(first);
            SubtitleBlock firstBlock = SubtitleBlock.locate(reader, blocks.end(first));
            writer.cluster(time, firstBlock.relativeTime, bytes);
            for (int i = first; i < next; i++) reader.copy(blocks.start(i), blocks.end(i), output, checkpoint);
            first = next;
        }
        writer.finish();
    }

    private void convertSubtitle(Request request, BlockList blocks, TrackOutput output) throws IOException {
        Matroska.Track track = request.track;
        boolean original = request.extension.equals(track.nativeExtension());
        if (!original && !("srt".equals(request.extension) && track.supportsSrt())) {
            throw new MediaException("This track cannot be saved as ." + request.extension + ". Save it as .mks instead.");
        }
        EbmlReader reader = video.newReader();
        byte[] privateData = "srt".equals(request.extension) || track.codecPrivate == null
                ? new byte[0] : reader.bytes(track.codecPrivate);
        SubtitleWriter writer = new SubtitleWriter(track, request.extension, privateData, output);
        for (int i = 0; i < blocks.size; i++) {
            if (i % 64 == 0) progress.update(99);
            reader.position = blocks.start(i);
            SubtitleBlock block = SubtitleBlock.read(reader, blocks.end(i), writer.usesWebVttAdditions());
            double ticks = blocks.clusterTime(i) + block.relativeTime * track.timeScale;
            double start = ticks * video.timestampScale - track.codecDelay;
            double duration = block.durationTicks < 0 ? -1
                    : block.durationTicks * track.timeScale * video.timestampScale;
            if (!(Math.abs(start) < MAX_NANOS) || !(duration < MAX_NANOS)) {
                throw new DamagedException("This track has impossible times. The file may be damaged.");
            }
            long nanos = Math.round(start);
            long frameDuration = duration >= 0 ? Math.round(duration) / block.frames.length
                    : Math.min(track.defaultDuration, MAX_NANOS);
            for (byte[] frame : block.frames) {
                writer.packet(nanos, frameDuration, frame, block.additions);
                nanos += frameDuration;
            }
        }
        writer.finish();
    }

    private static void closeQuietly(TrackOutput output) {
        if (output == null) return;
        try {
            output.close();
        } catch (IOException ignored) {
            // The first problem is the one to report.
        }
    }
}
