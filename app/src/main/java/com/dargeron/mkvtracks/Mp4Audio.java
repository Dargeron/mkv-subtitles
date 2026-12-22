package com.dargeron.mkvtracks;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.Build;

import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

final class Mp4Audio {
    private static final int DEFAULT_BUFFER_SIZE = 1024 * 1024;
    private static final int MAX_SAMPLE_SIZE = 16 * 1024 * 1024;

    static List<MediaTrack> tracks(FileDescriptor source, Matroska.Progress progress) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(source);
            List<MediaTrack> tracks = new ArrayList<>();
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                progress.update(-1);
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    AudioTrack track = new AudioTrack();
                    track.number = i + 1L;
                    track.type = MediaTrack.AUDIO;
                    track.codec = MediaFormat.MIMETYPE_AUDIO_AAC.equals(mime) ? "AAC" : mime;
                    String language = format.getString(MediaFormat.KEY_LANGUAGE);
                    if (language != null && !language.isEmpty()) track.language = language;
                    tracks.add(track);
                }
            }
            return tracks;
        } finally {
            extractor.release();
        }
    }

    static void export(FileDescriptor source, MediaTrack track, File destination,
                       Matroska.Progress progress) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(source);
            int index = (int) (track.number - 1);
            MediaFormat format = extractor.getTrackFormat(index);
            String mime = format.getString(MediaFormat.KEY_MIME);
            if (mime == null || !mime.startsWith("audio/")) {
                throw new IOException("The selected MP4 track is no longer an audio track.");
            }
            extractor.selectTrack(index);
            if (extractor.getSampleTrackIndex() == -1) {
                throw new IOException("The selected audio track contains no samples.");
            }

            MediaMuxer muxer = new MediaMuxer(destination.getAbsolutePath(),
                    MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            try {
                int outputTrack;
                try {
                    outputTrack = muxer.addTrack(format);
                    muxer.start();
                } catch (IllegalArgumentException | IllegalStateException error) {
                    throw new IOException("This device cannot save " + mime + " audio as .m4a.", error);
                }
                copyAudio(extractor, muxer, outputTrack, format, progress);
                muxer.stop();
            } finally {
                muxer.release();
            }
        } finally {
            extractor.release();
        }
    }

    private static void copyAudio(MediaExtractor extractor, MediaMuxer muxer, int outputTrack,
                                  MediaFormat format, Matroska.Progress progress) throws IOException {
        long duration = format.containsKey(MediaFormat.KEY_DURATION)
                ? format.getLong(MediaFormat.KEY_DURATION) : -1;
        int maxInputSize = format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)
                ? format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) : DEFAULT_BUFFER_SIZE;
        ByteBuffer buffer = ByteBuffer.allocate(Math.max(DEFAULT_BUFFER_SIZE,
                Math.min(MAX_SAMPLE_SIZE, maxInputSize)));
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long firstTime = extractor.getSampleTime();
        int written = 0;
        do {
            long time = Math.max(0, extractor.getSampleTime() - firstTime);
            progress.update(duration > 0 ? (int) Math.min(99, 100.0 * time / duration) : -1);
            int flags = extractor.getSampleFlags();
            if ((flags & MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0) {
                throw new IOException("The chosen MP4 audio track is encrypted.");
            }
            if ((flags & MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0) {
                throw new IOException("The chosen MP4 track contains incomplete audio frames.");
            }

            long expectedSize = Build.VERSION.SDK_INT >= 28 ? extractor.getSampleSize() : -1;
            if (expectedSize > MAX_SAMPLE_SIZE) throw new IOException("An MP4 audio sample is too large.");
            if (expectedSize > buffer.capacity()) buffer = ByteBuffer.allocate((int) expectedSize);
            buffer.clear();
            int size = extractor.readSampleData(buffer, 0);
            if (size < 0 || size > buffer.capacity() || (expectedSize >= 0 && size != expectedSize)) {
                throw new IOException("Could not read a complete MP4 audio sample.");
            }
            if (size > 0) {
                int muxerFlags = (flags & MediaExtractor.SAMPLE_FLAG_SYNC) == 0
                        ? 0 : MediaCodec.BUFFER_FLAG_KEY_FRAME;
                info.set(0, size, time, muxerFlags);
                muxer.writeSampleData(outputTrack, buffer, info);
                written++;
            }
        } while (extractor.advance());
        if (written == 0) throw new IOException("The selected audio track contains no samples.");
        progress.update(99);
    }

    private static final class AudioTrack extends MediaTrack {
        @Override
        String nativeExtension() {
            return "m4a";
        }
    }
}
