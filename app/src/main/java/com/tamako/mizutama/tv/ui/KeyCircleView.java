package com.tamako.mizutama.tv.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.View;

/**
 * Circular Left/Right key indicator matching sample-4.png (86x86 at 1280x720).
 */
public final class KeyCircleView extends View {
    private final boolean leftArrow;
    private final Paint circlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arrowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path arrowPath = new Path();
    private boolean received = false;

    public KeyCircleView(Context context, boolean leftArrow) {
        super(context);
        this.leftArrow = leftArrow;
        circlePaint.setStyle(Paint.Style.FILL);
        arrowPaint.setStyle(Paint.Style.STROKE);
        arrowPaint.setStrokeCap(Paint.Cap.ROUND);
        arrowPaint.setStrokeJoin(Paint.Join.ROUND);
        setFocusable(false);
        updateColors();
    }

    public void setReceived(boolean received) {
        if (this.received != received) {
            this.received = received;
            updateColors();
            invalidate();
        }
    }

    private void updateColors() {
        if (received) {
            circlePaint.setColor(DesignTokens.CREAM);
            arrowPaint.setColor(DesignTokens.BG_NAVY);
        } else {
            circlePaint.setColor(DesignTokens.WAVE_BLUE);
            arrowPaint.setColor(DesignTokens.CREAM);
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float w = getWidth();
        float h = getHeight();
        if (w <= 0f || h <= 0f) {
            return;
        }
        float cx = w * 0.5f;
        float cy = h * 0.5f;
        float r = Math.min(w, h) * 0.5f;
        canvas.drawCircle(cx, cy, r, circlePaint);

        float stroke = Math.max(2f, r * 0.14f);
        arrowPaint.setStrokeWidth(stroke);

        float half = r * 0.36f;
        float tip = r * 0.20f;
        arrowPath.reset();
        if (leftArrow) {
            canvas.drawLine(cx - half + stroke * 0.25f, cy, cx + half, cy, arrowPaint);
            arrowPath.moveTo(cx - half + tip, cy - tip);
            arrowPath.lineTo(cx - half, cy);
            arrowPath.lineTo(cx - half + tip, cy + tip);
        } else {
            canvas.drawLine(cx - half, cy, cx + half - stroke * 0.25f, cy, arrowPaint);
            arrowPath.moveTo(cx + half - tip, cy - tip);
            arrowPath.lineTo(cx + half, cy);
            arrowPath.lineTo(cx + half - tip, cy + tip);
        }
        canvas.drawPath(arrowPath, arrowPaint);
    }
}
