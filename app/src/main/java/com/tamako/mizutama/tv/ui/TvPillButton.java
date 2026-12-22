package com.tamako.mizutama.tv.ui;

import android.content.Context;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * TV-focusable pill button matching the flat two-tone inverted style of preview.html.
 * Focused state always renders as a solid cream (#F3EFE6) pill with navy (#101F4D) text.
 */
public final class TvPillButton extends LinearLayout {
    private final float scale;
    private final boolean compact;
    private final IconGlyphView leadingIcon;
    private final TextView labelView;
    private final TextView badgeView;
    private final IconGlyphView trailingChevron;
    private final GradientDrawable bgDrawable = new GradientDrawable();

    private boolean primaryStyle;
    private Runnable onClickAction;

    public TvPillButton(
            Context context,
            float scale,
            boolean primaryStyle,
            boolean compact,
            IconGlyphView.Glyph leadingGlyph,
            boolean showChevron
    ) {
        this(context, scale, primaryStyle, compact, leadingGlyph, showChevron, compact ? 23f : 27f);
    }

    public TvPillButton(
            Context context,
            float scale,
            boolean primaryStyle,
            boolean compact,
            IconGlyphView.Glyph leadingGlyph,
            boolean showChevron,
            float labelSizeRef
    ) {
        super(context);
        this.scale = scale;
        this.primaryStyle = primaryStyle;
        this.compact = compact;

        setOrientation(HORIZONTAL);
        setGravity(Gravity.CENTER_VERTICAL);
        setFocusable(true);
        setFocusableInTouchMode(true);
        setClickable(true);
        setClipToPadding(false);

        int padH = Math.round((compact ? 24f : (leadingGlyph == IconGlyphView.Glyph.MOBILE ? 26f : 38f)) * scale);
        setPadding(padH, 0, padH, 0);

        bgDrawable.setShape(GradientDrawable.RECTANGLE);
        bgDrawable.setCornerRadius(100f * scale);
        setBackground(bgDrawable);

        if (leadingGlyph != null) {
            int iconW = Math.round((leadingGlyph == IconGlyphView.Glyph.MOBILE ? 26f : 30f) * scale);
            int iconH = Math.round((leadingGlyph == IconGlyphView.Glyph.MOBILE ? 36f : 30f) * scale);
            leadingIcon = new IconGlyphView(context, leadingGlyph, DesignTokens.BG_NAVY);
            LayoutParams ilp = new LayoutParams(iconW, iconH);
            ilp.rightMargin = Math.round((leadingGlyph == IconGlyphView.Glyph.MOBILE ? 14f : 16f) * scale);
            addView(leadingIcon, ilp);
        } else {
            leadingIcon = null;
        }

        labelView = new TextView(context);
        labelView.setTypeface(DesignTokens.zenBlack(context));
        labelView.setSingleLine(true);
        labelView.setMaxLines(1);
        labelView.setEllipsize(TextUtils.TruncateAt.END);
        labelView.setIncludeFontPadding(false);
        labelView.setTextSize(TypedValue.COMPLEX_UNIT_PX, labelSizeRef * scale);

        if (showChevron) {
            LayoutParams tlp = new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f);
            addView(labelView, tlp);
        } else {
            LayoutParams tlp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
            addView(labelView, tlp);
        }

        badgeView = new TextView(context);
        badgeView.setTypeface(DesignTokens.zenBlack(context));
        badgeView.setSingleLine(true);
        badgeView.setMaxLines(1);
        badgeView.setIncludeFontPadding(false);
        badgeView.setTextSize(TypedValue.COMPLEX_UNIT_PX, 17f * scale);
        badgeView.setVisibility(GONE);
        LayoutParams blp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        blp.leftMargin = Math.round(12f * scale);
        addView(badgeView, blp);

        if (showChevron) {
            trailingChevron = new IconGlyphView(context, IconGlyphView.Glyph.CHEVRON_RIGHT, DesignTokens.BG_NAVY);
            LayoutParams clp = new LayoutParams(Math.round(20f * scale), Math.round(20f * scale));
            clp.leftMargin = Math.round(10f * scale);
            addView(trailingChevron, clp);
        } else {
            trailingChevron = null;
        }

        setGravity(showChevron ? Gravity.CENTER_VERTICAL : Gravity.CENTER);
        applyVisualState(false, false);

        setOnClickListener(v -> {
            animatePressFeedback();
            if (onClickAction != null) {
                onClickAction.run();
            }
        });
    }

    public void setMaxLabelWidth(int maxWidthPx) {
        labelView.setMaxWidth(Math.max(0, maxWidthPx));
    }

    public void setText(CharSequence text) {
        labelView.setText(text);
    }

    public CharSequence getText() {
        return labelView.getText();
    }

    public void setBadgeText(CharSequence badge) {
        if (badge == null || badge.length() == 0) {
            badgeView.setVisibility(GONE);
        } else {
            badgeView.setText(badge);
            badgeView.setVisibility(VISIBLE);
        }
    }

    public void setPrimaryStyle(boolean primary) {
        this.primaryStyle = primary;
        applyVisualState(isFocused(), false);
    }

    public void setOnAction(Runnable action) {
        this.onClickAction = action;
    }

    @Override
    protected void onFocusChanged(boolean gainFocus, int direction, Rect previouslyFocusedRect) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect);
        applyVisualState(gainFocus, true);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (isConfirmKey(keyCode) && event.getAction() == KeyEvent.ACTION_DOWN) {
            if (!DesignTokens.isReducedMotion(getContext())) {
                animate().scaleX(0.96f).scaleY(0.96f).setDuration(70L).start();
            }
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (isConfirmKey(keyCode) && event.getAction() == KeyEvent.ACTION_UP) {
            float target = isFocused() ? 1.03f : 1.0f;
            if (!DesignTokens.isReducedMotion(getContext())) {
                animate().scaleX(target).scaleY(target).setDuration(90L).start();
            } else {
                setScaleX(1.0f);
                setScaleY(1.0f);
            }
        }
        return super.onKeyUp(keyCode, event);
    }

    private void animatePressFeedback() {
        if (DesignTokens.isReducedMotion(getContext())) {
            return;
        }
        float rest = isFocused() ? 1.03f : 1.0f;
        setScaleX(0.96f);
        setScaleY(0.96f);
        animate().scaleX(rest).scaleY(rest).setDuration(110L).start();
    }

    private void applyVisualState(boolean focused, boolean animate) {
        int bgColor;
        int fgColor;
        int badgeColor;

        if (focused) {
            bgColor = DesignTokens.CREAM;
            fgColor = DesignTokens.BG_NAVY;
            badgeColor = DesignTokens.WAVE_BLUE;
        } else if (primaryStyle && compact) {
            bgColor = DesignTokens.WAVE_BLUE;
            fgColor = DesignTokens.CREAM;
            badgeColor = DesignTokens.SUB_TEXT;
        } else if (primaryStyle) {
            bgColor = DesignTokens.WAVE_BLUE;
            fgColor = DesignTokens.CREAM;
            badgeColor = DesignTokens.SUB_TEXT;
        } else {
            bgColor = 0x00000000;
            fgColor = DesignTokens.SUB_TEXT;
            badgeColor = DesignTokens.SUB_TEXT;
        }

        bgDrawable.setColor(bgColor);
        labelView.setTextColor(fgColor);
        badgeView.setTextColor(badgeColor);
        if (leadingIcon != null) {
            leadingIcon.setColor(fgColor);
        }
        if (trailingChevron != null) {
            trailingChevron.setColor(fgColor);
        }

        float targetScale = focused ? 1.03f : 1.0f;
        if (animate && !DesignTokens.isReducedMotion(getContext())) {
            animate().scaleX(targetScale).scaleY(targetScale).setDuration(120L).start();
        } else {
            animate().cancel();
            setScaleX(focused && !DesignTokens.isReducedMotion(getContext()) ? 1.03f : 1.0f);
            setScaleY(focused && !DesignTokens.isReducedMotion(getContext()) ? 1.03f : 1.0f);
        }
    }

    private static boolean isConfirmKey(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_DPAD_CENTER
                || keyCode == KeyEvent.KEYCODE_ENTER
                || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER;
    }
}
