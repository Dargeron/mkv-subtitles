package com.dargeron.mkvtracks;

import com.dargeron.mkvtracks.EbmlReader.Element;

import java.io.IOException;
import java.util.Arrays;

/** One subtitle block with the frames that it carries. */
final class SubtitleBlock {
    int relativeTime;
    /** Duration in track ticks, or -1 if the block does not give one. */
    long durationTicks = -1;
    byte[] additions;
    byte[][] frames = new byte[0][];
    private Element element;
    private int lacing;
    private long body;

    /** Reads only the block's time. The reader must be at the start of a SimpleBlock or BlockGroup. */
    static SubtitleBlock locate(EbmlReader reader, long end) throws IOException {
        return parse(reader, end, false);
    }

    static SubtitleBlock read(EbmlReader reader, long end, boolean withAdditions) throws IOException {
        SubtitleBlock block = parse(reader, end, withAdditions);
        reader.position = block.body;
        long[] sizes = block.frameSizes(reader);
        block.frames = new byte[sizes.length][];
        for (int i = 0; i < sizes.length; i++) {
            long size = sizes[i];
            if (size < 0 || size > EbmlReader.MAX_PAYLOAD || size > block.element.end - reader.position) {
                throw reader.damaged();
            }
            block.frames[i] = new byte[(int) size];
            reader.read(block.frames[i], 0, (int) size);
        }
        return block;
    }

    private static SubtitleBlock parse(EbmlReader reader, long end, boolean withAdditions) throws IOException {
        SubtitleBlock block = new SubtitleBlock();
        Element outer = reader.element(end);
        block.element = outer;
        if (outer.id == Matroska.BLOCK_GROUP) {
            block.element = null;
            while (reader.position < outer.end) {
                Element child = reader.element(outer.end);
                if (child.id == Matroska.BLOCK && block.element == null) block.element = child;
                if (child.id == Matroska.BLOCK_DURATION) block.durationTicks = reader.number(child);
                if (child.id == Matroska.BLOCK_ADDITIONS && withAdditions) {
                    block.additions = additions(reader, child);
                }
                reader.position = child.end;
            }
            if (block.element == null) throw reader.damaged();
        }
        long limit = block.element.end;
        reader.position = block.element.data;
        reader.vint(limit, false);
        block.relativeTime = (short) ((reader.octet(limit) << 8) | reader.octet(limit));
        block.lacing = (reader.octet(limit) & 6) >> 1;
        block.body = reader.position;
        return block;
    }

    /** WebVTT keeps cue settings, identifiers and comments in the first block addition. */
    private static byte[] additions(EbmlReader reader, Element list) throws IOException {
        while (reader.position < list.end) {
            Element more = reader.element(list.end);
            if (more.id == Matroska.BLOCK_MORE) {
                Element additional = null;
                long id = 1;
                while (reader.position < more.end) {
                    Element child = reader.element(more.end);
                    if (child.id == 0xEE) id = reader.number(child);
                    if (child.id == Matroska.BLOCK_ADDITIONAL) additional = child;
                    reader.position = child.end;
                }
                if (id == 1 && additional != null) return reader.bytes(additional);
            }
            reader.position = more.end;
        }
        return null;
    }

    private long[] frameSizes(EbmlReader reader) throws IOException {
        long end = element.end;
        if (lacing == 0) return new long[] { end - reader.position };
        int count = reader.octet(end) + 1;
        long[] sizes = new long[count];
        if (lacing == 2) {
            long remaining = end - reader.position;
            if (remaining % count != 0) throw reader.damaged();
            Arrays.fill(sizes, remaining / count);
            return sizes;
        }
        long total = 0;
        for (int i = 0; i < count - 1; i++) {
            if (lacing == 1) {
                int value;
                do {
                    value = reader.octet(end);
                    sizes[i] += value;
                } while (value == 255);
            } else {
                long value = reader.vint(end, false);
                // The first size is absolute. The others are signed differences from the one before.
                sizes[i] = i == 0 ? value
                        : sizes[i - 1] + value - ((1L << (7 * reader.lastVintLength() - 1)) - 1);
            }
            if (sizes[i] < 0 || sizes[i] > EbmlReader.MAX_PAYLOAD) throw reader.damaged();
            total += sizes[i];
        }
        sizes[count - 1] = end - reader.position - total;
        return sizes;
    }
}
