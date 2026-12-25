package com.dargeron.mkvtracks;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;

/** A buffered destination that knows its length and, if the file allows it, can revise earlier bytes. */
final class TrackOutput extends OutputStream {
    private final OutputStream target;
    private final FileChannel seekable;
    private final byte[] buffer = new byte[128 * 1024];
    private int buffered;
    private long flushed;

    /** @param seekable the channel behind {@code target}, or null if it can only be written in order */
    TrackOutput(OutputStream target, FileChannel seekable) {
        this.target = target;
        this.seekable = seekable;
    }

    long position() {
        return flushed + buffered;
    }

    boolean canPatch() {
        return seekable != null;
    }

    void patch(long offset, byte[] data) throws IOException {
        flush();
        ByteBuffer source = ByteBuffer.wrap(data);
        while (source.hasRemaining()) {
            offset += seekable.write(source, offset);
        }
    }

    @Override
    public void write(int value) throws IOException {
        if (buffered == buffer.length) drain();
        buffer[buffered++] = (byte) value;
    }

    @Override
    public void write(byte[] source, int offset, int count) throws IOException {
        if (count > buffer.length - buffered) drain();
        if (count >= buffer.length) {
            target.write(source, offset, count);
            flushed += count;
        } else {
            System.arraycopy(source, offset, buffer, buffered, count);
            buffered += count;
        }
    }

    private void drain() throws IOException {
        if (buffered == 0) return;
        target.write(buffer, 0, buffered);
        flushed += buffered;
        buffered = 0;
    }

    @Override
    public void flush() throws IOException {
        drain();
        target.flush();
    }

    @Override
    public void close() throws IOException {
        try (OutputStream closing = target) {
            flush();
        }
    }
}
