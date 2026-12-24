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

/** Lists and copies the audio of MP4 files with Android's own reader and writer. */
final class Mp4Audio {
    private static final int DEFAULT_BUFFER_SIZE = 1024 * 1024;
    private static final int MAX_SAMPLE_SIZE = 16 * 1024 * 1024;

    static final class Description {
        final List<MediaTrack> tracks = new ArrayList<>();
        long durationMillis;
        /** Subtitle tracks that the file has but this app cannot save. */
        int subtitles;
    }

    static Description describe(FileDescriptor source, Matroska.Progress progress) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        try {
            open(extractor, source);
            Description result = new Description();
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                progress.update(-1);
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (format.containsKey(MediaFormat.KEY_DURATION)) {
                    result.durationMillis = Math.max(result.durationMillis,
                            format.getLong(MediaFormat.KEY_DURATION) / 1000);
                }
                if (mime == null) continue;
                if (mime.startsWith("audio/")) result.tracks.add(audioTrack(i, mime, format));
                else if (mime.startsWith("text/") || mime.contains("tx3g")) result.subtitles++;
            }
            return result;
        } finally {
            extractor.release();
        }
    }

    private static void open(MediaExtractor extractor, FileDescriptor source) throws IOException {
        try {
            extractor.setDataSource(source);
        } catch (IOException | IllegalArgumentException error) {
            throw new MediaException("This is not an MKV or MP4 video, or it is damaged.", error);
        }
    }

    private static MediaTrack audioTrack(int index, String mime, MediaFormat format) {
        AudioTrack track = new AudioTrack();
        track.number = index + 1L;
        track.type = MediaTrack.AUDIO;
        track.codec = mime;
        String language = format.getString(MediaFormat.KEY_LANGUAGE);
        if (language != null && !language.isEmpty()) track.language = language;
        if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
            track.channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
        }
        return track;
    }

    static void export(FileDescriptor source, MediaTrack track, File destination,
                       Matroska.Progress progress) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        try {
            open(extractor, source);
            int index = (int) (track.number - 1);
            if (index >= extractor.getTrackCount()) throw changed();
            MediaFormat format = extractor.getTrackFormat(index);
            String mime = format.getString(MediaFormat.KEY_MIME);
            if (mime == null || !mime.startsWith("audio/")) throw changed();
            extractor.selectTrack(index);
            if (extractor.getSampleTrackIndex() == -1) throw empty();

            MediaMuxer muxer = new MediaMuxer(destination.getAbsolutePath(),
                    MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            try {
                int outputTrack;
                try {
                    outputTrack = muxer.addTrack(format);
                    muxer.start();
                } catch (IllegalArgumentException | IllegalStateException error) {
                    throw new MediaException("Android on this device cannot put " + Formats.codec(track)
                            + " audio in an .m4a file.", error);
                }
                try {
                    copyAudio(extractor, muxer, outputTrack, format, progress);
                    muxer.stop();
                } catch (IllegalArgumentException | IllegalStateException error) {
                    throw new MediaException("Android could not copy this audio track. The file may be damaged, "
                            + "or the device may be out of space.", error);
                }
            } finally {
                muxer.release();
            }
        } finally {
            extractor.release();
        }
    }

    private static MediaException changed() {
        return new MediaException("The video has changed since it was opened. Open it again.");
    }

    private static MediaException empty() {
        return new MediaException("This track is empty. The file lists it but holds no data for it.");
    }

    private static void copyAudio(MediaExtractor extractor, MediaMuxer muxer, int outputTrack,
                                  MediaFormat format, Matroska.Progress progress) throws IOException {
        long duration = format.containsKey(MediaFormat.KEY_DURATION)
                ? format.getLong(MediaFormat.KEY_DURATION) : -1;
        int maxInputSize = format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)
                ? format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) : DEFAULT_BUFFER_SIZE;
        ByteBuffer buffer = ByteBuffer.allocateDirect(Math.max(DEFAULT_BUFFER_SIZE,
                Math.min(MAX_SAMPLE_SIZE, maxInputSize)));
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long firstTime = extractor.getSampleTime();
        int written = 0;
        do {
            long time = Math.max(0, extractor.getSampleTime() - firstTime);
            progress.update(duration > 0 ? (int) Math.min(99, 100.0 * time / duration) : -1);
            int flags = extractor.getSampleFlags();
            if ((flags & MediaExtractor.SAMPLE_FLAG_ENCRYPTED) != 0) {
                throw new MediaException("This track is copy-protected and cannot be saved.");
            }
            if ((flags & MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0) throw unreadable();

            long expectedSize = Build.VERSION.SDK_INT >= 28 ? extractor.getSampleSize() : -1;
            if (expectedSize > MAX_SAMPLE_SIZE) throw unreadable();
            if (expectedSize > buffer.capacity()) buffer = ByteBuffer.allocateDirect((int) expectedSize);
            buffer.clear();
            int size = extractor.readSampleData(buffer, 0);
            if (size < 0 || size > buffer.capacity() || (expectedSize >= 0 && size != expectedSize)) {
                throw unreadable();
            }
            if (size > 0) {
                int muxerFlags = (flags & MediaExtractor.SAMPLE_FLAG_SYNC) == 0
                        ? 0 : MediaCodec.BUFFER_FLAG_KEY_FRAME;
                info.set(0, size, time, muxerFlags);
                muxer.writeSampleData(outputTrack, buffer, info);
                written++;
            }
        } while (extractor.advance());
        if (written == 0) throw empty();
        progress.update(99);
    }

    private static MediaException unreadable() {
        return new MediaException("Part of this track could not be read. The file may be damaged.");
    }

    private static final class AudioTrack extends MediaTrack {
        @Override
        String nativeExtension() {
            return "m4a";
        }
    }

    private Mp4Audio() {}
}
