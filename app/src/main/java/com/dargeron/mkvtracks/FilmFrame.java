package com.dargeron.mkvtracks;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.AttributeSet;
import android.view.View;

/**
 * What one track looks like on the film. Audio is an optical soundtrack with one trace per channel, so
 * stereo has two and 5.1 has six. Subtitles are a frame with a caption: outlined for text, solid for images.
 */
public final class FilmFrame extends View {
    private static final int MAX_TRACES = 8;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final float density;
    private final int film, image;
    private boolean audio, solid;
    private int channels = 1;

    public FilmFrame(Context context, AttributeSet attributes) {
        super(context, attributes);
        density = getResources().getDisplayMetrics().density;
        film = context.getColor(R.color.film);
        image = context.getColor(R.color.film_image);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    void show(MediaTrack track) {
        show(track.isAudio() ? Math.max(1, track.channels) : 0, Formats.isImage(track));
    }

    /** @param channels the number of audio channels, or 0 for subtitles */
    void show(int channels, boolean images) {
        audio = channels > 0;
        solid = images;
        this.channels = Math.min(MAX_TRACES, channels);
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float left = 15 * density;
        float right = getWidth() - 4 * density;
        if (audio) drawTraces(canvas, left, right);
        else drawFrame(canvas, left, right);
    }

    private void drawTraces(Canvas canvas, float left, float right) {
        float lane = (right - left) / channels;
        // A splice separates neighbouring tracks.
        float height = getHeight() - density;
        paint.setColor(image);
        paint.setStyle(Paint.Style.FILL);
        for (int i = 0; i < channels; i++) {
            float middle = left + lane * (i + 0.5f);
            path.rewind();
            float step = 1.5f * density;
            for (float y = density; y <= height; y += step) {
                float x = middle - halfWidth(i, y / height, lane);
                if (y == density) path.moveTo(x, y);
                else path.lineTo(x, y);
            }
            for (float y = height; y >= density; y -= step) path.lineTo(middle + halfWidth(i, y / height, lane), y);
            path.close();
            canvas.drawPath(path, paint);
        }
    }

    private float halfWidth(int channel, float position, float lane) {
        double turn = 2 * Math.PI * position;
        double wave = 0.5 + 0.26 * Math.sin(turn * 3 + channel * 1.7) + 0.24 * Math.sin(turn * 7 + channel * 2.9);
        return (float) Math.max(0.5 * density, lane * 0.42 * wave);
    }

    private void drawFrame(Canvas canvas, float left, float right) {
        float middle = getHeight() / 2f;
        float half = 11 * density;
        float line = 1.6f * density;
        paint.setColor(image);
        paint.setStrokeWidth(line);
        paint.setStyle(solid ? Paint.Style.FILL_AND_STROKE : Paint.Style.STROKE);
        canvas.drawRoundRect(left + line, middle - half, right - line, middle + half, 2 * density, 2 * density, paint);
        paint.setColor(solid ? film : image);
        paint.setStyle(Paint.Style.FILL);
        float width = right - left;
        canvas.drawRect(left + width * 0.22f, middle + 0.5f * density, right - width * 0.22f, middle + 2.6f * density, paint);
        canvas.drawRect(left + width * 0.32f, middle + 4.6f * density, right - width * 0.32f, middle + 6.7f * density, paint);
    }
}
