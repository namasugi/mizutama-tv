package com.tamako.mizutama.tv.ui;

import android.content.Context;
import android.graphics.Typeface;
import android.provider.Settings;

/**
 * Shared visual constants and bundled font loader matching preview.html.
 */
public final class DesignTokens {
    public static final float REF_WIDTH = 1280f;
    public static final float REF_HEIGHT = 720f;

    public static final int BG_NAVY = 0xFF101F4D;
    public static final int WAVE_BLUE = 0xFF1C3170;
    public static final int RIPPLE_BLUE = 0xFF3D5CC0;
    public static final int CREAM = 0xFFF3EFE6;
    public static final int SUB_TEXT = 0xFFCDD2E2;

    private static Typeface cachedDela;
    private static Typeface cachedZenBlack;

    private DesignTokens() {
    }

    public static Typeface dela(Context context) {
        if (cachedDela == null) {
            try {
                cachedDela = Typeface.createFromAsset(
                        context.getAssets(),
                        "fonts/DelaGothicOne-Regular.ttf"
                );
            } catch (RuntimeException e) {
                cachedDela = Typeface.DEFAULT_BOLD;
            }
        }
        return cachedDela;
    }

    public static Typeface zenBlack(Context context) {
        if (cachedZenBlack == null) {
            try {
                cachedZenBlack = Typeface.createFromAsset(
                        context.getAssets(),
                        "fonts/ZenKakuGothicNew-Black.ttf"
                );
            } catch (RuntimeException e) {
                cachedZenBlack = Typeface.DEFAULT_BOLD;
            }
        }
        return cachedZenBlack;
    }

    public static boolean isReducedMotion(Context context) {
        try {
            float scale = Settings.Global.getFloat(
                    context.getContentResolver(),
                    Settings.Global.ANIMATOR_DURATION_SCALE,
                    1.0f
            );
            return scale == 0.0f;
        } catch (RuntimeException e) {
            return false;
        }
    }
}
