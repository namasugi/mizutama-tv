package com.tamako.mizutama.tv.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.View;

/**
 * Crisp geometric glyphs matching the inline SVGs in preview.html.
 */
public final class IconGlyphView extends View {
    public enum Glyph {
        SEARCH,
        MOBILE,
        BACK_ARROW,
        CHEVRON_RIGHT
    }

    private final Glyph glyph;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF rect = new RectF();

    public IconGlyphView(Context context, Glyph glyph, int color) {
        super(context);
        this.glyph = glyph;
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setColor(color);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    public void setColor(int color) {
        paint.setColor(color);
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float w = getWidth();
        float h = getHeight();
        if (w <= 0f || h <= 0f) {
            return;
        }
        canvas.save();
        switch (glyph) {
            case SEARCH: {
                float s = Math.min(w, h) / 32f;
                canvas.translate((w - 32f * s) * 0.5f, (h - 32f * s) * 0.5f);
                canvas.scale(s, s);
                paint.setStrokeWidth(4f);
                canvas.drawCircle(13f, 13f, 9.5f, paint);
                canvas.drawLine(20f, 20f, 29f, 29f, paint);
                break;
            }
            case MOBILE: {
                float s = Math.min(w / 28f, h / 38f);
                canvas.translate((w - 28f * s) * 0.5f, (h - 38f * s) * 0.5f);
                canvas.scale(s, s);
                paint.setStrokeWidth(3.3f);
                rect.set(4f, 2f, 24f, 36f);
                canvas.drawRoundRect(rect, 5f, 5f, paint);
                canvas.drawLine(12f, 30f, 16f, 30f, paint);
                break;
            }
            case BACK_ARROW: {
                float s = Math.min(w, h) / 36f;
                canvas.translate((w - 36f * s) * 0.5f, (h - 36f * s) * 0.5f);
                canvas.scale(s, s);
                paint.setStrokeWidth(3.5f);
                path.reset();
                path.moveTo(13f, 6f);
                path.lineTo(4f, 15f);
                path.lineTo(13f, 24f);
                canvas.drawPath(path, paint);

                path.reset();
                path.moveTo(4f, 15f);
                path.lineTo(23f, 15f);
                rect.set(15f, 15f, 31f, 31f);
                path.arcTo(rect, -90f, 180f, false);
                path.lineTo(17f, 31f);
                canvas.drawPath(path, paint);
                break;
            }
            case CHEVRON_RIGHT: {
                float s = Math.min(w, h) / 24f;
                canvas.translate((w - 24f * s) * 0.5f, (h - 24f * s) * 0.5f);
                canvas.scale(s, s);
                paint.setStrokeWidth(3.2f);
                path.reset();
                path.moveTo(8f, 5f);
                path.lineTo(16f, 12f);
                path.lineTo(8f, 19f);
                canvas.drawPath(path, paint);
                break;
            }
        }
        canvas.restore();
    }
}
