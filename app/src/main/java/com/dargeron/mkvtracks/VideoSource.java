package com.dargeron.mkvtracks;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.List;

/** An open video file and what is known about it. */
final class VideoSource implements Closeable {
    private static final String COPY_PREFIX = "video-";
    private static final String COPY_SUFFIX = ".tmp";

    interface Listener extends Matroska.Progress {
        /** Android only offers the file as a stream, so all of it has to be copied first. */
        void copying();
    }

    final Uri uri;
    final String name;
    final FileInputStream stream;
    /** The app's own copy, or null if the original can be read directly. */
    final File copy;
    final long size;
    long durationMillis;
    List<? extends MediaTrack> tracks;
    /** Null for an MP4 file. */
    Matroska matroska;
    BlockFinder finder;
    /** Subtitle tracks that an MP4 file has but this app cannot save. */
    int unsupportedSubtitles;

    private VideoSource(Uri uri, String name, FileInputStream stream, File copy) throws IOException {
        this.uri = uri;
        this.name = name;
        this.stream = stream;
        this.copy = copy;
        size = stream.getChannel().size();
    }

    /** @param earlierCopy a copy made by an earlier process, to be used again if it is still there */
    static VideoSource open(Context context, Uri uri, File earlierCopy, boolean mayCopy, Listener listener)
            throws IOException {
        VideoSource source = openFile(context, uri, earlierCopy, mayCopy, listener);
        try {
            source.readTracks(listener);
            return source;
        } catch (IOException | RuntimeException error) {
            source.close();
            throw error;
        }
    }

    private static VideoSource openFile(Context context, Uri uri, File earlierCopy, boolean mayCopy,
                                        Listener listener) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        String name = Destination.displayName(resolver, uri, "Video");
        if (earlierCopy != null && earlierCopy.isFile()) {
            return new VideoSource(uri, name, new FileInputStream(earlierCopy), earlierCopy);
        }
        ParcelFileDescriptor descriptor;
        try {
            descriptor = resolver.openFileDescriptor(uri, "r");
        } catch (SecurityException error) {
            throw new MediaException("Android no longer lets the app read this video. Open it again.", error);
        } catch (IOException | IllegalArgumentException error) {
            throw new MediaException("The video could not be found. It may have been moved or deleted.", error);
        }
        if (descriptor == null) throw new MediaException("Android could not open this video.");
        FileInputStream stream = new ParcelFileDescriptor.AutoCloseInputStream(descriptor);
        try {
            Os.lseek(descriptor.getFileDescriptor(), 0, OsConstants.SEEK_SET);
            if (stream.getChannel().size() > 0) return new VideoSource(uri, name, stream, null);
        } catch (ErrnoException | IOException error) {
            // This is a pipe. Only a copy can be read out of order.
        }
        try (FileInputStream input = stream) {
            if (!mayCopy) throw new MediaException("This video has to be copied again before its tracks can be read.");
            listener.copying();
            File copy = copyOf(context, input, descriptor.getStatSize(), listener);
            return new VideoSource(uri, name, new FileInputStream(copy), copy);
        }
    }

    private static File copyOf(Context context, FileInputStream input, long size, Listener listener)
            throws IOException {
        long free = context.getCacheDir().getUsableSpace();
        if (size > free) throw Destination.notEnoughSpace(size, free);
        File copy = File.createTempFile(COPY_PREFIX, COPY_SUFFIX, context.getCacheDir());
        boolean complete = false;
        try (OutputStream output = new FileOutputStream(copy)) {
            byte[] buffer = new byte[256 * 1024];
            long copied = 0;
            int count;
            while ((count = input.read(buffer)) >= 0) {
                output.write(buffer, 0, count);
                copied += count;
                listener.update(size > 0 ? (int) Math.min(99, 100.0 * copied / size) : -1);
            }
            if (copied == 0) throw new MediaException("This video is empty.");
            if (size > 0 && copied < size) {
                throw new MediaException("The connection to the video's storage ended early. Try again.");
            }
            complete = true;
            return copy;
        } finally {
            if (!complete) copy.delete();
        }
    }

    private void readTracks(Matroska.Progress progress) throws IOException {
        FileChannel channel = stream.getChannel();
        if (isMatroska(channel)) {
            matroska = new Matroska(channel, progress);
            finder = new BlockFinder(matroska);
            tracks = matroska.tracks;
            durationMillis = matroska.durationMillis();
        } else {
            Mp4Audio.Description description = Mp4Audio.describe(stream.getFD(), progress);
            tracks = description.tracks;
            durationMillis = description.durationMillis;
            unsupportedSubtitles = description.subtitles;
        }
    }

    private static boolean isMatroska(FileChannel channel) throws IOException {
        ByteBuffer header = ByteBuffer.allocate(Integer.BYTES);
        while (header.hasRemaining()) {
            if (channel.read(header, header.position()) <= 0) return false;
        }
        return header.getInt(0) == (int) Matroska.EBML;
    }

    MediaTrack track(long number) {
        for (MediaTrack track : tracks) if (track.number == number) return track;
        return null;
    }

    boolean cutShort() {
        return matroska != null && finder.endedEarly();
    }

    String container() {
        return matroska == null ? "MP4" : matroska.webm ? "WebM" : "Matroska";
    }

    @Override
    public void close() {
        try {
            stream.close();
        } catch (IOException error) {
            // Nothing was written, so nothing can be lost.
        }
    }

    /** Deletes copies that no session refers to. */
    static void deleteCopiesExcept(Context context, File keep) {
        File[] files = context.getCacheDir().listFiles((folder, name) ->
                name.endsWith(COPY_SUFFIX) && !name.startsWith(TrackSaver.STAGED_PREFIX));
        if (files == null) return;
        for (File file : files) if (!file.equals(keep)) file.delete();
    }
}
