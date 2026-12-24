package com.dargeron.mkvtracks;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;

/**
 * Reads EBML elements with positional reads, so several readers can share one channel.
 *
 * <p>The buffer adapts to the way it is used. After a long jump it fetches only two pages.
 * While reads stay close together it doubles up to
 * {@link #MAX_WINDOW}, because reading straight through is cheaper than many short seeks.
 */
final class EbmlReader {
    /** Longest payload that is ever loaded into memory in one piece. */
    static final int MAX_PAYLOAD = 16 * 1024 * 1024;
    private static final int PAGE = 4096;
    /** Read after a long jump. Two pages usually hold a block header and the small audio blocks around it. */
    private static final int JUMP_WINDOW = 2 * PAGE;
    private static final int MAX_WINDOW = 256 * 1024;
    /** Skipping less than this costs about as much as reading it. */
    private static final int NEAR = 48 * 1024;
    /** Fewer bytes than this may not hold an element header and the start of a block. */
    private static final int MIN_READ = 64;

    /** An immutable copy of an element header. */
    static final class Element {
        final long id, start, data, end;

        Element(long id, long start, long data, long end) {
            this.id = id;
            this.start = start;
            this.data = data;
            this.end = end;
        }

        long size() {
            return end - data;
        }
    }

    /** The bytes do not form valid Matroska. */
    static final class DamagedException extends MediaException {
        DamagedException(String message) {
            super(message);
        }
    }

    /** The file ends before the element that is being read. */
    static final class CutShortException extends MediaException {
        CutShortException() {
            super("The file ends too early. It may be only partly downloaded.");
        }
    }

    private final FileChannel channel;
    private final long fileSize;
    private final byte[] bytes = new byte[MAX_WINDOW];
    private final ByteBuffer buffer = ByteBuffer.wrap(bytes);
    private long bufferStart;
    private int buffered;
    private int window = JUMP_WINDOW;

    /** Where the next byte comes from. */
    long position;

    /**
     * Set to the file size when the file is known to stop before its declared end. Elements that run
     * past this point are then clipped instead of being reported as damage.
     */
    long clipAt = -1;

    /** The header most recently read by {@link #next}. */
    long id, start, data, end;
    boolean unknownSize, clipped;
    private int lastLength;

    EbmlReader(FileChannel channel, long fileSize) {
        this.channel = channel;
        this.fileSize = fileSize;
    }

    /** Reads the element header at {@link #position} and leaves the position at its data. */
    void next(long limit) throws IOException {
        start = position;
        id = vint(limit, true);
        if (lastLength > 4) throw damaged();
        long size = vint(limit, false);
        data = position;
        unknownSize = size == (1L << (7 * lastLength)) - 1;
        clipped = false;
        if (unknownSize) {
            end = limit;
        } else if (size > limit - position) {
            if (limit != clipAt) throw damaged();
            clipped = true;
            end = limit;
        } else {
            end = position + size;
        }
    }

    /** Reads a header whose size must be known and whose data must be complete. */
    Element element(long limit) throws IOException {
        next(limit);
        if (unknownSize) throw damaged();
        if (clipped) throw new CutShortException();
        return new Element(id, start, data, end);
    }

    long vint(long limit, boolean keepMarker) throws IOException {
        int first = octet(limit);
        if (first == 0) throw damaged();
        int length = Integer.numberOfLeadingZeros(first) - 23;
        long value = keepMarker ? first : first & ((0x80 >> (length - 1)) - 1);
        for (int i = 1; i < length; i++) value = (value << 8) | octet(limit);
        lastLength = length;
        return value;
    }

    int lastVintLength() {
        return lastLength;
    }

    long number(Element element) throws IOException {
        return number(element.data, element.end);
    }

    long number(long from, long to) throws IOException {
        if (to - from > 8) throw damaged();
        position = from;
        long value = 0;
        while (position < to) value = (value << 8) | octet(to);
        return value;
    }

    double decimal(Element element) throws IOException {
        long length = element.size();
        if (length == 0) return 0;
        if (length == 4) return Float.intBitsToFloat((int) number(element));
        if (length == 8) return Double.longBitsToDouble(number(element));
        throw damaged();
    }

    String string(Element element) throws IOException {
        if (element.size() > 64 * 1024) throw damaged();
        String value = new String(bytes(element), StandardCharsets.UTF_8);
        int terminator = value.indexOf('\0');
        return terminator < 0 ? value : value.substring(0, terminator);
    }

    byte[] bytes(Element element) throws IOException {
        if (element.size() > MAX_PAYLOAD) throw damaged();
        byte[] result = new byte[(int) element.size()];
        position = element.data;
        read(result, 0, result.length);
        return result;
    }

    int octet(long limit) throws IOException {
        if (position >= limit) {
            if (limit == clipAt) throw new CutShortException();
            throw damaged();
        }
        long index = position - bufferStart;
        if (index < 0 || index >= buffered) {
            fill();
            index = 0;
        }
        position++;
        return bytes[(int) index] & 255;
    }

    /** Copies bytes into memory. Long runs bypass the buffer. */
    void read(byte[] target, int offset, int count) throws IOException {
        while (count > 0) {
            long index = position - bufferStart;
            int copied;
            if (index >= 0 && index < buffered) {
                copied = Math.min(count, buffered - (int) index);
                System.arraycopy(bytes, (int) index, target, offset, copied);
            } else if (count >= window) {
                copied = channel.read(ByteBuffer.wrap(target, offset, count), position);
                if (copied <= 0) throw ended();
                // Treat the position after this run as a continuation, not as a jump.
                bufferStart = position + copied;
                buffered = 0;
            } else {
                fill();
                continue;
            }
            offset += copied;
            count -= copied;
            position += copied;
        }
    }

    /** Copies a byte range to an output in pieces, whatever its size. */
    void copy(long from, long to, TrackOutput output, Matroska.Checkpoint checkpoint) throws IOException {
        byte[] piece = new byte[(int) Math.min(MAX_WINDOW, Math.max(1, to - from))];
        position = from;
        while (position < to) {
            checkpoint.at(position);
            int count = (int) Math.min(piece.length, to - position);
            read(piece, 0, count);
            output.write(piece, 0, count);
        }
    }

    private void fill() throws IOException {
        long bufferEnd = bufferStart + buffered;
        boolean near = position >= bufferEnd && position - bufferEnd <= NEAR;
        window = near ? Math.min(MAX_WINDOW, window * 2) : JUMP_WINDOW;
        // End on a page boundary: an unaligned page-sized read would load two pages.
        int count = window - (int) (position & (PAGE - 1));
        if (count < MIN_READ) count += PAGE;
        buffer.clear().limit(Math.min(count, MAX_WINDOW));
        buffered = 0;
        int received = channel.read(buffer, position);
        if (received <= 0) throw ended();
        bufferStart = position;
        buffered = received;
    }

    private static MediaException ended() {
        return new MediaException("The video could not be read to its end. It may have been moved or changed.");
    }

    DamagedException damaged() {
        int percent = (int) (100.0 * Math.min(position, fileSize) / Math.max(1, fileSize));
        return new DamagedException("The file is damaged or only partly downloaded. "
                + "Reading stopped about " + percent + "% of the way in.");
    }
}
