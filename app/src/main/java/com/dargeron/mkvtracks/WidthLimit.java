package com.dargeron.mkvtracks;

import android.content.Context;
import android.util.AttributeSet;
import android.widget.LinearLayout;

/** A column that stays readable on a wide screen. */
public final class WidthLimit extends LinearLayout {
    private final int limit;

    public WidthLimit(Context context, AttributeSet attributes) {
        super(context, attributes);
        limit = Math.round(560 * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec);
        if (width > limit) widthSpec = MeasureSpec.makeMeasureSpec(limit, MeasureSpec.EXACTLY);
        super.onMeasure(widthSpec, heightSpec);
    }
}
