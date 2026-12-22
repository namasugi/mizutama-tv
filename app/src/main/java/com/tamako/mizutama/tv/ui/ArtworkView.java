package com.tamako.mizutama.tv.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.View;

import com.tamako.mizutama.tv.core.RippleMath;

/**
 * Full-bleed flat Canvas background reproducing the approved wave, ripples,
 * tilted phone remote illustration, and four decorative dots from preview.html.
 */
public final class ArtworkView extends View {
    private static final float PHONE_CX = 957f;
    private static final float PHONE_CY = 368f;
    private static final float PHONE_ROT_DEG = 14f;

    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path wavePath = new Path();
    private final Path phoneWavePath = new Path();
    private final RectF tempRect = new RectF();

    private boolean animatingRequested = false;
    private boolean hostActive = false;
    private boolean choreographerScheduled = false;
    private long animStartMs = 0L;
    private float currentWaveRight = 1390f;

    private final Choreographer.FrameCallback frameCallback = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            choreographerScheduled = false;
            if (!shouldRunLoop()) {
                return;
            }
            invalidate();
            scheduleNextFrame();
        }
    };

    public ArtworkView(Context context) {
        super(context);
        fillPaint.setStyle(Paint.Style.FILL);
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeWidth(4f);
        strokePaint.setColor(DesignTokens.RIPPLE_BLUE);
        buildWavePath(1390f);
        buildPhoneWavePath();
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    public void setHostActive(boolean active) {
        this.hostActive = active;
        updateLoopState();
    }

    public void setRippleAnimating(boolean animating) {
        if (this.animatingRequested != animating) {
            this.animatingRequested = animating;
            if (animating) {
                animStartMs = SystemClock.uptimeMillis();
            }
            updateLoopState();
            invalidate();
        }
    }

    private boolean shouldRunLoop() {
        return animatingRequested
                && hostActive
                && isAttachedToWindow()
                && getWindowVisibility() == VISIBLE
                && getVisibility() == VISIBLE
                && !DesignTokens.isReducedMotion(getContext());
    }

    private void updateLoopState() {
        if (shouldRunLoop()) {
            if (animStartMs == 0L) {
                animStartMs = SystemClock.uptimeMillis();
            }
            scheduleNextFrame();
        } else {
            stopLoop();
        }
    }

    private void scheduleNextFrame() {
        if (!choreographerScheduled && shouldRunLoop()) {
            choreographerScheduled = true;
            Choreographer.getInstance().postFrameCallback(frameCallback);
        }
    }

    private void stopLoop() {
        if (choreographerScheduled) {
            Choreographer.getInstance().removeFrameCallback(frameCallback);
            choreographerScheduled = false;
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        updateLoopState();
    }

    @Override
    protected void onDetachedFromWindow() {
        stopLoop();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        updateLoopState();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int vw = getWidth();
        int vh = getHeight();
        if (vw <= 0 || vh <= 0) {
            return;
        }

        // Flat solid navy ground.
        canvas.drawColor(DesignTokens.BG_NAVY);

        float scale = Math.min(vw / DesignTokens.REF_WIDTH, vh / DesignTokens.REF_HEIGHT);
        float offsetX = (vw - DesignTokens.REF_WIDTH * scale) * 0.5f;
        float offsetY = (vh - DesignTokens.REF_HEIGHT * scale) * 0.5f;

        // Extend wave edge past viewport right/top/bottom on non-16:9 screens.
        float neededRight = Math.max(1390f, (vw - offsetX) / scale + 60f);
        if (Math.abs(neededRight - currentWaveRight) > 1f) {
            buildWavePath(neededRight);
        }

        canvas.save();
        canvas.translate(offsetX, offsetY);
        canvas.scale(scale, scale);

        // Organic right-side wave (#1C3170).
        fillPaint.setColor(DesignTokens.WAVE_BLUE);
        canvas.drawPath(wavePath, fillPaint);

        // Concentric ripples (#3D5CC0, strokeWidth=4).
        if (shouldRunLoop()) {
            double elapsedSec = Math.max(0.0, (SystemClock.uptimeMillis() - animStartMs) / 1000.0);
            for (int i = 0; i < RippleMath.RING_COUNT; i++) {
                RippleMath.RingState ring = RippleMath.computeRing(elapsedSec, i);
                int alpha = Math.max(0, Math.min(255, (int) Math.round(ring.alpha * 255.0)));
                if (alpha > 0) {
                    strokePaint.setAlpha(alpha);
                    canvas.drawCircle(PHONE_CX, PHONE_CY, (float) ring.radius, strokePaint);
                }
            }
        } else {
            strokePaint.setAlpha(255);
            canvas.drawCircle(PHONE_CX, PHONE_CY, 172f, strokePaint);
            strokePaint.setAlpha(Math.round(0.72f * 255f));
            canvas.drawCircle(PHONE_CX, PHONE_CY, 224f, strokePaint);
            strokePaint.setAlpha(Math.round(0.38f * 255f));
            canvas.drawCircle(PHONE_CX, PHONE_CY, 278f, strokePaint);
        }

        // Tilted phone remote illustration.
        canvas.save();
        canvas.translate(PHONE_CX, PHONE_CY);
        canvas.rotate(PHONE_ROT_DEG);

        fillPaint.setColor(DesignTokens.CREAM);
        tempRect.set(-98f, -186f, 98f, 186f);
        canvas.drawRoundRect(tempRect, 44f, 44f, fillPaint);

        fillPaint.setColor(DesignTokens.BG_NAVY);
        tempRect.set(-86f, -174f, 86f, 174f);
        canvas.drawRoundRect(tempRect, 33f, 33f, fillPaint);

        fillPaint.setColor(DesignTokens.CREAM);
        tempRect.set(-31f, -158f, 31f, -146f);
        canvas.drawRoundRect(tempRect, 6f, 6f, fillPaint);

        // Center ring & OK dot.
        canvas.drawCircle(0f, -28f, 42f, fillPaint);
        fillPaint.setColor(DesignTokens.BG_NAVY);
        canvas.drawCircle(0f, -28f, 25f, fillPaint);
        fillPaint.setColor(DesignTokens.CREAM);
        canvas.drawCircle(0f, -28f, 16f, fillPaint);

        // Four directional dots.
        canvas.drawCircle(0f, -90f, 13f, fillPaint);
        canvas.drawCircle(0f, 34f, 13f, fillPaint);
        canvas.drawCircle(-62f, -28f, 13f, fillPaint);
        canvas.drawCircle(62f, -28f, 13f, fillPaint);

        // Bottom 3 buttons + wave base.
        canvas.drawCircle(-52f, 87f, 16f, fillPaint);
        canvas.drawCircle(0f, 87f, 16f, fillPaint);
        canvas.drawCircle(52f, 87f, 16f, fillPaint);
        canvas.drawPath(phoneWavePath, fillPaint);

        // Home indicator.
        fillPaint.setColor(DesignTokens.BG_NAVY);
        tempRect.set(-31f, 145f, 31f, 152f);
        canvas.drawRoundRect(tempRect, 4f, 4f, fillPaint);
        canvas.restore();

        // Four floating dots.
        fillPaint.setColor(DesignTokens.CREAM);
        canvas.drawCircle(764f, 230f, 19f, fillPaint);
        canvas.drawCircle(745f, 273f, 8f, fillPaint);
        canvas.drawCircle(1183f, 413f, 12f, fillPaint);
        canvas.drawCircle(1158f, 465f, 26f, fillPaint);

        canvas.restore();
    }

    private void buildWavePath(float rightX) {
        currentWaveRight = rightX;
        wavePath.reset();
        wavePath.moveTo(1011f, -240f);
        wavePath.lineTo(1011f, -85f);
        wavePath.cubicTo(1014f, 134f, 662f, 82f, 662f, 382f);
        wavePath.cubicTo(662f, 596f, 883f, 623f, 900f, 797f);
        wavePath.lineTo(910f, 980f);
        wavePath.lineTo(rightX, 980f);
        wavePath.lineTo(rightX, -240f);
        wavePath.close();
    }

    private void buildPhoneWavePath() {
        phoneWavePath.reset();
        phoneWavePath.moveTo(-88f, 122f);
        phoneWavePath.quadTo(-55f, 122f, -32f, 113f);
        phoneWavePath.quadTo(0f, 100f, 32f, 113f);
        phoneWavePath.quadTo(55f, 122f, 88f, 122f);
        phoneWavePath.lineTo(88f, 143f);
        phoneWavePath.quadTo(88f, 176f, 54f, 176f);
        phoneWavePath.lineTo(-54f, 176f);
        phoneWavePath.quadTo(-88f, 176f, -88f, 143f);
        phoneWavePath.close();
    }
}
