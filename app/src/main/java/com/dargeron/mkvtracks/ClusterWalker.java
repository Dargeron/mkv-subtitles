package com.dargeron.mkvtracks;

import com.dargeron.mkvtracks.EbmlReader.CutShortException;

import java.io.IOException;

/** Walks clusters by their block headers and reports each block, without reading what it carries. */
final class ClusterWalker {
    interface Visitor {
        /**
         * One block. {@code start} to {@code end} covers the whole SimpleBlock or BlockGroup.
         * The reader is just past the track number and may be moved.
         */
        void block(EbmlReader reader, long track, long start, long end) throws IOException;

        /** The time of the current cluster, as soon as it is read. */
        default void clusterTime(long time) {}

        /** The end of a cluster. Its time is only certain here, because it may follow its blocks. */
        void clusterEnd(long time) throws IOException;

        default void attachment(long start, long end) throws IOException {}
    }

    private static final int CHECK_INTERVAL = 128;
    private final EbmlReader reader;
    private final long segmentEnd;
    private final Visitor visitor;
    private final Matroska.Checkpoint checkpoint;

    ClusterWalker(Matroska video, EbmlReader reader, Visitor visitor, Matroska.Checkpoint checkpoint) {
        this.reader = reader;
        this.segmentEnd = video.segmentEnd;
        this.visitor = visitor;
        this.checkpoint = checkpoint;
    }

    /**
     * Walks top-level elements from {@code from}, which must be the start of one, to {@code to}.
     *
     * @return true if the walk reached {@code to}, false if the file or its segment ended first
     * @throws IOException if the elements do not end exactly at {@code to}
     */
    boolean walk(long from, long to) throws IOException {
        reader.position = from;
        while (reader.position < to) {
            checkpoint.at(reader.position);
            try {
                reader.next(segmentEnd);
            } catch (CutShortException error) {
                return false;
            }
            if (reader.id == Matroska.CLUSTER) {
                if (!walkCluster(reader.end, reader.unknownSize)) return false;
            } else if (reader.id == Matroska.EBML || reader.id == Matroska.SEGMENT) {
                // Another file was appended to this one. It has its own list of tracks.
                return false;
            } else {
                if (reader.unknownSize) throw reader.damaged();
                if (reader.clipped) return false;
                long end = reader.end;
                if (reader.id == Matroska.ATTACHMENTS) visitor.attachment(reader.start, end);
                reader.position = end;
            }
        }
        if (reader.position != to) throw reader.damaged();
        return true;
    }

    /** Walks one cluster from its first child. Returns false if the file ends inside it. */
    boolean walkCluster(long end, boolean unknownSize) throws IOException {
        long time = 0;
        int children = 0;
        try {
            while (reader.position < end) {
                if (++children % CHECK_INTERVAL == 0) checkpoint.at(reader.position);
                reader.next(end);
                if (unknownSize && Matroska.isSegmentChild(reader.id)) {
                    reader.position = reader.start;
                    break;
                }
                if (reader.unknownSize) throw reader.damaged();
                if (reader.clipped) throw new CutShortException();
                long childStart = reader.start;
                long childEnd = reader.end;
                if (reader.id == Matroska.TIMESTAMP) {
                    time = reader.number(reader.data, childEnd);
                    visitor.clusterTime(time);
                } else if (seekBlock()) {
                    visitor.block(reader, reader.vint(childEnd, false), childStart, childEnd);
                }
                reader.position = childEnd;
            }
        } catch (CutShortException error) {
            visitor.clusterEnd(time);
            return false;
        }
        visitor.clusterEnd(time);
        return true;
    }

    /** If the header just read is a block or a group with one, moves to the block's data. */
    private boolean seekBlock() throws IOException {
        if (reader.id == Matroska.SIMPLE_BLOCK || reader.id == Matroska.ENCRYPTED_BLOCK) return true;
        if (reader.id != Matroska.BLOCK_GROUP) return false;
        long groupEnd = reader.end;
        while (reader.position < groupEnd) {
            reader.next(groupEnd);
            if (reader.unknownSize || reader.clipped) throw reader.damaged();
            if (reader.id == Matroska.BLOCK) return true;
            reader.position = reader.end;
        }
        return false;
    }
}
