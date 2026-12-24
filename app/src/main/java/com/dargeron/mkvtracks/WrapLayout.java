package com.dargeron.mkvtracks;

import android.content.Context;
import android.util.AttributeSet;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;

/** Puts views side by side and starts a new line when they do not fit, for example with large text. */
public final class WrapLayout extends ViewGroup {
    private final int gap;

    public WrapLayout(Context context, AttributeSet attributes) {
        super(context, attributes);
        gap = Math.round(10 * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getMode(widthSpec) == MeasureSpec.UNSPECIFIED
                ? Integer.MAX_VALUE : MeasureSpec.getSize(widthSpec);
        int childWidth = MeasureSpec.getMode(widthSpec) == MeasureSpec.UNSPECIFIED
                ? widthSpec : MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST);
        for (int i = 0; i < getChildCount(); i++) {
            View child = getChildAt(i);
            if (child.getVisibility() == GONE) continue;
            child.measure(childWidth, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        }
        int height = arrange(width, false);
        setMeasuredDimension(resolveSize(width == Integer.MAX_VALUE ? 0 : width, widthSpec),
                resolveSize(height, heightSpec));
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        arrange(right - left, true);
    }

    /** Views on one line share a text baseline where they have one. Returns the total height. */
    private int arrange(int width, boolean place) {
        int top = 0;
        int first = 0;
        // Lines of text belong together. Buttons need room, so that a tap does not hit the wrong one.
        int lineGap = getChildAt(0) instanceof Button ? gap : gap / 3;
        while (first < getChildCount()) {
            int next = first, used = 0, above = 0, below = 0;
            while (next < getChildCount()) {
                View child = getChildAt(next);
                if (child.getVisibility() != GONE) {
                    int needed = child.getMeasuredWidth() + (used > 0 ? gap : 0);
                    if (used > 0 && used + needed > width) break;
                    used += needed;
                    above = Math.max(above, baseline(child));
                    below = Math.max(below, child.getMeasuredHeight() - baseline(child));
                }
                next++;
            }
            if (place) {
                int left = 0;
                for (int i = first; i < next; i++) {
                    View child = getChildAt(i);
                    if (child.getVisibility() == GONE) continue;
                    int y = top + above - baseline(child);
                    child.layout(left, y, left + child.getMeasuredWidth(), y + child.getMeasuredHeight());
                    left += child.getMeasuredWidth() + gap;
                }
            }
            if (used > 0) top += above + below + (next < getChildCount() ? lineGap : 0);
            first = next;
        }
        return top;
    }

    private static int baseline(View child) {
        int baseline = child.getBaseline();
        return baseline < 0 ? child.getMeasuredHeight() : baseline;
    }
}
