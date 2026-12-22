package com.tamako.mizutama.tv.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.View;

/**
 * Vector logo matching the brand mark in preview.html and AppIcon.icon.
 */
public final class BrandIconView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path orbitPath = new Path();
    private final RectF oval = new RectF();

    public BrandIconView(Context context) {
        super(context);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(DesignTokens.CREAM);
        buildOrbitPath();
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    private void buildOrbitPath() {
        orbitPath.reset();
        orbitPath.setFillType(Path.FillType.EVEN_ODD);

        // Outer teardrop + ring faithfully converted from Orbit.svg.
        // Top circle: center (512, 156), radius 82.
        // Start point (470, 226.43) corresponds to ~120.8°; sweep clockwise 298.4° to (554, 226.43).
        oval.set(512f - 82f, 156f - 82f, 512f + 82f, 156f + 82f);
        orbitPath.moveTo(470f, 226.43f);
        orbitPath.arcTo(oval, 120.81f, 298.38f, false);

        orbitPath.cubicTo(536f, 237.16f, 526f, 251f, 526f, 268f);
        orbitPath.cubicTo(526f, 297f, 545f, 320.46f, 578f, 332.64f);

        // Main circle: center (512, 532), radius 210.
        // Start at (578, 332.64) (~-71.68°), sweep clockwise ~323.36° to (446, 332.64).
        oval.set(512f - 210f, 532f - 210f, 512f + 210f, 532f + 210f);
        orbitPath.arcTo(oval, -71.68f, 323.36f, false);

        orbitPath.cubicTo(479f, 320.46f, 498f, 297f, 498f, 268f);
        orbitPath.cubicTo(498f, 251f, 488f, 237.16f, 470f, 226.43f);
        orbitPath.close();

        // Inner cutout hole: center (512, 532), radius 96.
        orbitPath.addCircle(512f, 532f, 96f, Path.Direction.CCW);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float w = getWidth();
        float h = getHeight();
        if (w <= 0f || h <= 0f) {
            return;
        }
        float scale = Math.min(w, h) / 884f;
        canvas.save();
        canvas.translate((w - 884f * scale) * 0.5f, (h - 884f * scale) * 0.5f);
        canvas.scale(scale, scale);
        canvas.translate(-70f, -70f);

        canvas.drawPath(orbitPath, paint);
        canvas.drawCircle(512f, 532f, 60f, paint);
        canvas.drawCircle(190f, 532f, 80f, paint);
        canvas.drawCircle(834f, 532f, 80f, paint);
        canvas.drawCircle(512f, 856f, 82f, paint);

        canvas.restore();
    }
}
