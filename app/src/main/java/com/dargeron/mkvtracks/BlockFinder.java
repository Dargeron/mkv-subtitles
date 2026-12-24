package com.dargeron.mkvtracks;

import com.dargeron.mkvtracks.EbmlReader.CutShortException;
import com.dargeron.mkvtracks.EbmlReader.DamagedException;
import com.dargeron.mkvtracks.EbmlReader.Element;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Finds the blocks of subtitle tracks, in the fastest way that is certain to find all of them.
 *
 * <ol>
 * <li>The file's index, if following it leads to as many frames as the file says the track has.
 * <li>Otherwise a {@link FileWalk} over every block header. It remembers all subtitle tracks, so the
 *     next one from the same file is immediate.
 * </ol>
 */
final class BlockFinder {
    /** About 5 megabits per second. */
    private static final int DENSE_BYTES_PER_MS = 625;

    /** Clusters read in full to check an index. */
    private static final int SAMPLES = 6;

    private final Matroska video;
    private final int threads;
    private final Map<Long, BlockList> found = new HashMap<>();
    private final TreeMap<Long, Long> attachments = new TreeMap<>();
    private CueIndex index;
    private boolean indexRead, walked, reachedEnd = true;

    /** Which method the last search used. For tests and measurements. */
    String method = "";

    BlockFinder(Matroska video) {
        this(video, isDense(video) ? 1 : Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors())));
    }

    /**
     * True if the video frames are so small that a walk reads nearly everything anyway. One thread that
     * reads straight through is then the fastest.
     */
    private static boolean isDense(Matroska video) {
        long millis = video.durationMillis();
        return millis <= 0 || (video.segmentEnd - video.firstCluster) / millis < DENSE_BYTES_PER_MS;
    }

    BlockFinder(Matroska video, int threads) {
        this.video = video;
        this.threads = threads;
        for (Element attachment : video.attachments) attachments.put(attachment.start, attachment.end);
    }

    BlockList blocks(Matroska.Track track) {
        return found.get(track.number);
    }

    /** Start and end of each attachment, in file order. Complete once a search has finished. */
    Map<Long, Long> attachments() {
        return attachments;
    }

    /** True if the file stops before the end that it declares, so tracks saved from it do too. */
    boolean endedEarly() {
        return video.cutShort || !reachedEnd;
    }

    void find(Collection<Matroska.Track> wanted, Matroska.Progress progress) throws IOException {
        List<Matroska.Track> missing = new ArrayList<>();
        for (Matroska.Track track : wanted) if (!found.containsKey(track.number)) missing.add(track);
        if (missing.isEmpty()) {
            method = "remembered";
        } else if (findByIndex(missing, progress)) {
            method = "index";
        } else {
            Part whole = new Part(video);
            walk(whole, new FileWalk.Plan<Part>() {
                @Override
                public Part forPart() {
                    return new Part(video);
                }

                @Override
                public Part forRest() {
                    return new Part(video);
                }

                @Override
                public void accept(Part part) throws IOException {
                    whole.append(part);
                }
            }, progress);
        }
    }

    /** Walks the whole file for any purpose, and remembers the subtitle blocks collected on the way. */
    <V extends ClusterWalker.Visitor> void walk(Part collected, FileWalk.Plan<V> plan, Matroska.Progress progress)
            throws IOException {
        FileWalk walk = new FileWalk(video, threads);
        reachedEnd = walk.run(index(), plan, progress);
        found.putAll(collected.lists);
        for (long[] range : collected.attachments) attachments.put(range[0], range[1]);
        walked = true;
        method = walk.parallel ? "parallel walk" : "walk";
    }

    private CueIndex index() {
        if (!indexRead) {
            index = CueIndex.read(video);
            indexRead = true;
        }
        return index;
    }

    /** Collects the blocks of every subtitle track in one stretch of the file. */
    static final class Part implements ClusterWalker.Visitor {
        final Map<Long, BlockList> lists = new HashMap<>();
        final List<long[]> attachments = new ArrayList<>();
        private final long[] numbers;
        private final BlockList[] slots;

        Part(Matroska video) {
            int count = 0;
            for (Matroska.Track track : video.tracks) if (!track.isAudio()) count++;
            numbers = new long[count];
            slots = new BlockList[count];
            int index = 0;
            for (Matroska.Track track : video.tracks) {
                if (track.isAudio()) continue;
                numbers[index] = track.number;
                slots[index] = new BlockList();
                lists.put(track.number, slots[index++]);
            }
        }

        @Override
        public void block(EbmlReader reader, long track, long start, long end) throws IOException {
            for (int i = 0; i < numbers.length; i++) {
                if (numbers[i] == track) {
                    slots[i].add(start, end);
                    return;
                }
            }
        }

        @Override
        public void clusterEnd(long time) {
            for (BlockList list : slots) list.closeCluster(time);
        }

        @Override
        public void attachment(long start, long end) {
            attachments.add(new long[] { start, end });
        }

        void append(Part next) throws IOException {
            for (int i = 0; i < slots.length; i++) slots[i].append(next.slots[i]);
            attachments.addAll(next.attachments);
        }
    }

    private boolean findByIndex(List<Matroska.Track> wanted, Matroska.Progress progress) throws IOException {
        if (walked || video.cutShort) return false;
        for (Matroska.Track track : wanted) if (track.frameCount <= 0) return false;
        CueIndex index = index();
        if (index == null) return false;
        Map<Long, BlockList> lists = new HashMap<>();
        try {
            EbmlReader reader = video.newReader();
            for (int i = 0; i < wanted.size(); i++) {
                Matroska.Track track = wanted.get(i);
                BlockList list = blocksFromIndex(track, index.entries(track.number), reader, progress, i, wanted.size());
                if (list == null) return false;
                lists.put(track.number, list);
            }
            Matroska.Checkpoint checkpoint = at -> progress.update(99);
            if (!matchesSamples(index, lists, reader, checkpoint)) return false;
            // Clusters after the last one in the index would be a sign of lines that it does not list.
            // Attachments can be there too.
            Part tail = new Part(video);
            long last = index.lastCluster();
            if (!new ClusterWalker(video, reader, tail, checkpoint).walk(last, video.segmentEnd)) return false;
            if (!agree(tail, lists, last, video.segmentEnd)) return false;
            for (long[] range : tail.attachments) attachments.put(range[0], range[1]);
        } catch (DamagedException | CutShortException error) {
            return false;
        }
        found.putAll(lists);
        return true;
    }

    /** Follows a track's index entries. Returns null unless they lead to every one of its frames. */
    private BlockList blocksFromIndex(Matroska.Track track, long[][] entries, EbmlReader reader,
                                      Matroska.Progress progress, int trackIndex, int trackCount)
            throws IOException {
        if (entries.length == 0 || entries.length > track.frameCount) return null;
        BlockList list = new BlockList();
        long frames = 0, cluster = -1, clusterData = 0, clusterEnd = 0, clusterTime = 0, previous = -1;
        for (int i = 0; i < entries.length; i++) {
            if (i % 32 == 0) {
                progress.update((int) (99.0 * (trackIndex + (double) i / entries.length) / trackCount));
            }
            long[] entry = entries[i];
            if (entry[1] < 0) return null;
            if (entry[0] != cluster) {
                list.closeCluster(clusterTime);
                cluster = entry[0];
                reader.position = cluster;
                reader.next(video.segmentEnd);
                if (reader.id != Matroska.CLUSTER || reader.unknownSize || reader.clipped) return null;
                clusterData = reader.data;
                clusterEnd = reader.end;
                clusterTime = clusterTime(reader, clusterEnd);
                if (clusterTime < 0) return null;
            }
            if (entry[1] >= clusterEnd - clusterData) return null;
            long at = clusterData + entry[1];
            if (at <= previous) return null;
            previous = at;
            reader.position = at;
            reader.next(clusterEnd);
            if (reader.unknownSize) return null;
            long end = reader.end;
            if (reader.id == Matroska.BLOCK_GROUP) {
                while (reader.id != Matroska.BLOCK) {
                    if (reader.position >= end) return null;
                    reader.next(end);
                    if (reader.id != Matroska.BLOCK) reader.position = reader.end;
                }
            } else if (reader.id != Matroska.SIMPLE_BLOCK) {
                return null;
            }
            long blockEnd = reader.end;
            if (reader.vint(blockEnd, false) != track.number) return null;
            reader.octet(blockEnd);
            reader.octet(blockEnd);
            boolean laced = (reader.octet(blockEnd) & 6) != 0;
            frames += laced ? reader.octet(blockEnd) + 1 : 1;
            list.add(at, end);
        }
        list.closeCluster(clusterTime);
        return frames == track.frameCount ? list : null;
    }

    /**
     * Reads some clusters in full, to test the index and the totals against what is really there. Both
     * come from the same program, so a fault could affect them alike. Half of the samples are clusters
     * in which the index lists nothing for the wanted tracks, where missing lines would hide.
     */
    private boolean matchesSamples(CueIndex index, Map<Long, BlockList> lists, EbmlReader reader,
                                   Matroska.Checkpoint checkpoint) throws IOException {
        long[] clusters = index.clusters();
        long[] silent = new long[clusters.length];
        int silentCount = 0;
        for (int i = 0; i < clusters.length; i++) {
            long end = i + 1 < clusters.length ? clusters[i + 1] : video.segmentEnd;
            int listed = 0;
            for (BlockList list : lists.values()) listed += list.countBetween(clusters[i], end);
            if (listed == 0) silent[silentCount++] = clusters[i];
        }
        return matchesSamples(clusters, clusters.length, lists, reader, checkpoint)
                && matchesSamples(silent, silentCount, lists, reader, checkpoint);
    }

    private boolean matchesSamples(long[] clusters, int count, Map<Long, BlockList> lists, EbmlReader reader,
                                   Matroska.Checkpoint checkpoint) throws IOException {
        int samples = Math.min(SAMPLES, count);
        for (int i = 0; i < samples; i++) {
            long start = clusters[(int) ((long) count * i / samples)];
            reader.position = start;
            reader.next(video.segmentEnd);
            if (reader.id != Matroska.CLUSTER || reader.unknownSize || reader.clipped) return false;
            long end = reader.end;
            Part part = new Part(video);
            if (!new ClusterWalker(video, reader, part, checkpoint).walkCluster(end, false)) return false;
            if (!agree(part, lists, start, end)) return false;
        }
        return true;
    }

    private static boolean agree(Part walked, Map<Long, BlockList> lists, long from, long to) {
        for (Map.Entry<Long, BlockList> entry : lists.entrySet()) {
            if (walked.lists.get(entry.getKey()).size != entry.getValue().countBetween(from, to)) return false;
        }
        return true;
    }

    private static long clusterTime(EbmlReader reader, long clusterEnd) throws IOException {
        // The time comes first, or after a checksum or the cluster's own position and size.
        for (int i = 0; i < 5 && reader.position < clusterEnd; i++) {
            reader.next(clusterEnd);
            if (reader.unknownSize) return -1;
            if (reader.id == Matroska.TIMESTAMP) return reader.number(reader.data, reader.end);
            reader.position = reader.end;
        }
        return -1;
    }
}
