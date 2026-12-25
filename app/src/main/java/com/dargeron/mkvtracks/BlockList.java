package com.dargeron.mkvtracks;

import java.io.IOException;
import java.util.Arrays;

/** Where the blocks of one track are, in file order. Kept as plain arrays because there can be many. */
final class BlockList {
    /** Far more than any real subtitle track. Stops a corrupt file from exhausting memory. */
    private static final int MAX_BLOCKS = 1_000_000;

    private long[] starts = new long[256];
    private long[] ends = new long[256];
    private long[] clusterTimes = new long[256];
    private int openCluster;
    int size;

    void add(long start, long end) throws IOException {
        if (size == starts.length) {
            if (size >= MAX_BLOCKS) {
                throw new EbmlReader.DamagedException("A subtitle track in this file has too many entries to be real. "
                        + "The file may be damaged.");
            }
            int capacity = size * 2;
            starts = Arrays.copyOf(starts, capacity);
            ends = Arrays.copyOf(ends, capacity);
            clusterTimes = Arrays.copyOf(clusterTimes, capacity);
        }
        starts[size] = start;
        ends[size] = end;
        size++;
    }

    /** Gives every block since the last call its cluster's time, which may follow the blocks. */
    void closeCluster(long time) {
        Arrays.fill(clusterTimes, openCluster, size, time);
        openCluster = size;
    }

    void append(BlockList other) throws IOException {
        for (int i = 0; i < other.size; i++) {
            add(other.starts[i], other.ends[i]);
            clusterTimes[size - 1] = other.clusterTimes[i];
        }
        openCluster = size;
    }

    /** Number of blocks that start in a stretch of the file. The list must be in file order. */
    int countBetween(long from, long to) {
        return firstFrom(to) - firstFrom(from);
    }

    private int firstFrom(long position) {
        int found = Arrays.binarySearch(starts, 0, size, position);
        return found < 0 ? -found - 1 : found;
    }

    long start(int index) {
        return starts[index];
    }

    long end(int index) {
        return ends[index];
    }

    long clusterTime(int index) {
        return clusterTimes[index];
    }
}
