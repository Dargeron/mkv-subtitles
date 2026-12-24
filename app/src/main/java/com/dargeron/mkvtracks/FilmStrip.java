package com.dargeron.mkvtracks;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;

/** The film that runs down the left edge of the track list, with its perforations. */
final class FilmStrip extends Drawable {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int film, hole, sheet;
    private final float width, density;

    /** @param sheet the colour to the right of the film, or 0 for none */
    FilmStrip(Context context, int sheet) {
        film = context.getColor(R.color.film);
        hole = context.getColor(R.color.perforation);
        this.sheet = sheet;
        width = context.getResources().getDimension(R.dimen.film);
        density = context.getResources().getDisplayMetrics().density;
    }

    @Override
    public void draw(Canvas canvas) {
        Rect bounds = getBounds();
        if (sheet != 0) {
            paint.setColor(sheet);
            canvas.drawRect(bounds, paint);
        }
        paint.setColor(film);
        canvas.drawRect(bounds.left, bounds.top, bounds.left + width, bounds.bottom, paint);
        paint.setColor(hole);
        float left = bounds.left + 5 * density;
        for (float top = bounds.top + 6 * density; top < bounds.bottom; top += 17 * density) {
            canvas.drawRoundRect(left, top, left + 6 * density, top + 9 * density,
                    1.6f * density, 1.6f * density, paint);
        }
    }

    @Override
    public void setAlpha(int alpha) {}

    @Override
    public void setColorFilter(ColorFilter filter) {}

    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }
}
