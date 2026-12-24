package com.dargeron.mkvtracks;

import com.dargeron.mkvtracks.EbmlReader.Element;

import java.io.IOException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/** The part of the file's index that matters here: cluster positions and subtitle entries. */
final class CueIndex {
    private static final int MAX_ENTRIES = 500_000;

    private final Map<Long, Entries> subtitles = new HashMap<>();
    private final Entries clusters = new Entries();
    private boolean usable;

    /** Reads the index, or returns null if the file has none that can be used. */
    static CueIndex read(Matroska video) {
        if (video.cues < 0) return null;
        try {
            CueIndex index = new CueIndex();
            index.load(video);
            return index.usable ? index : null;
        } catch (IOException error) {
            // An index only saves time. Without it, the file is read from start to end.
            return null;
        }
    }

    private void load(Matroska video) throws IOException {
        for (Matroska.Track track : video.tracks) {
            if (!track.isAudio()) subtitles.put(track.number, new Entries());
        }
        EbmlReader reader = video.newReader();
        reader.position = video.cues;
        Element cues = reader.element(video.segmentEnd);
        if (cues.id != Matroska.CUES) return;
        while (reader.position < cues.end) {
            Element point = reader.element(cues.end);
            while (point.id == 0xBB && reader.position < point.end) {
                Element child = reader.element(point.end);
                if (child.id == 0xB7) readPosition(video, reader, child);
                reader.position = child.end;
            }
            reader.position = point.end;
        }
        usable = clusters.size > 0;
    }

    private void readPosition(Matroska video, EbmlReader reader, Element positions) throws IOException {
        long track = -1, cluster = -1, relative = -1;
        while (reader.position < positions.end) {
            Element child = reader.element(positions.end);
            if (child.id == 0xF7) track = reader.number(child);
            if (child.id == 0xF1) cluster = reader.number(child);
            if (child.id == 0xF0) relative = reader.number(child);
            reader.position = child.end;
        }
        if (cluster < 0 || cluster >= video.segmentEnd - video.segmentData) throw reader.damaged();
        cluster += video.segmentData;
        if (clusters.size == 0 || clusters.items[clusters.size - 1][0] != cluster) {
            clusters.add(cluster, 0);
        }
        Entries entries = subtitles.get(track);
        if (entries != null) entries.add(cluster, relative);
    }

    long[][] entries(long track) {
        Entries entries = subtitles.get(track);
        return entries == null ? new long[0][] : entries.sorted();
    }

    long[] clusters() {
        long[][] sorted = clusters.sorted();
        long[] result = new long[sorted.length];
        for (int i = 0; i < result.length; i++) result[i] = sorted[i][0];
        return result;
    }

    long lastCluster() {
        long[] all = clusters();
        return all[all.length - 1];
    }

    private static final class Entries {
        long[][] items = new long[64][];
        int size;

        void add(long cluster, long relative) throws IOException {
            if (size == MAX_ENTRIES) throw new IOException("The index is too large.");
            if (size == items.length) items = Arrays.copyOf(items, size * 2);
            items[size++] = new long[] { cluster, relative };
        }

        /** Entries in file order without duplicates. */
        long[][] sorted() {
            long[][] result = Arrays.copyOf(items, size);
            Arrays.sort(result, (a, b) -> a[0] != b[0] ? Long.compare(a[0], b[0]) : Long.compare(a[1], b[1]));
            int unique = 0;
            for (long[] item : result) {
                if (unique == 0 || result[unique - 1][0] != item[0] || result[unique - 1][1] != item[1]) {
                    result[unique++] = item;
                }
            }
            return Arrays.copyOf(result, unique);
        }
    }
}
