package com.dargeron.mkvtracks;

import android.content.Context;
import android.util.AttributeSet;
import android.widget.ScrollView;

/** As tall as its content, but never so tall that it hides the tracks. */
public final class PanelScroll extends ScrollView {
    private static final float LARGEST_SHARE = 0.7f;

    public PanelScroll(Context context, AttributeSet attributes) {
        super(context, attributes);
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int limit = Math.round(MeasureSpec.getSize(heightSpec) * LARGEST_SHARE);
        super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST));
    }
}
