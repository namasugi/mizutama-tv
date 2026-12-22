package com.tamako.mizutama.tv.ui;

import android.animation.TimeInterpolator;
import android.annotation.TargetApi;
import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.tamako.mizutama.tv.R;
import com.tamako.mizutama.tv.ble.BondedDeviceReader;
import com.tamako.mizutama.tv.core.BondedDevices;
import com.tamako.mizutama.tv.core.BondedDevices.AssistStatus;
import com.tamako.mizutama.tv.core.BondedDevices.BleConnectionState;
import com.tamako.mizutama.tv.core.BondedDevices.Entry;
import com.tamako.mizutama.tv.core.BondedDevices.HidInfo;
import com.tamako.mizutama.tv.core.BondedDevices.PageWindow;
import com.tamako.mizutama.tv.core.BondedDevices.ReadState;
import com.tamako.mizutama.tv.core.BondedDevices.Snapshot;
import com.tamako.mizutama.tv.core.BondedDevices.TransportType;

import java.util.Collections;
import java.util.List;

/**
 * Full-screen read-only dialog for inspecting paired Bluetooth devices on Android 12+ (API 31+).
 * Never scans, connects, pairs, disconnects, opens settings, requests permissions, persists data,
 * or logs device names/addresses.
 */
@TargetApi(Build.VERSION_CODES.S)
public final class BondedDevicesDialog extends Dialog {
    private static final int COLOR_ROW_TAG_IDLE = 0xFFD2DCFA;
    private static final int COLOR_ROW_TAG_ACTIVE = 0xFF263D7C;
    private static final int COLOR_FOCUS_RING = 0xFF8CA9FF;
    private static final int COLOR_DIVIDER = 0xFF3B5395;
    private static final int COLOR_DT = 0xFFD4DEFE;
    private static final int COLOR_ICE = 0xFF8BE4D2;
    private static final int COLOR_NOTE = 0xFFE0E5F8;
    private static final int COLOR_STEP = 0xFFCCD5EE;

    private static final int VALUE_COUNT = 4;
    private static final long ROW_TX_DURATION_MS = 200L;
    private static final long DETAIL_IN_DURATION_MS = 240L;
    private static final long PULSE_DURATION_MS = 110L;
    private static final float ROW_ACTIVE_TX_REF = 6f;
    private static final float DETAIL_START_ALPHA = 0.22f;
    private static final float DETAIL_START_Y_REF = 8f;
    private static final float PRESS_SCALE = 0.97f;

    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Runnable onClosed;
    private final boolean assistEnabled;
    private final String assistTargetAddress;
    private final TimeInterpolator rowTxInterpolator = new PathInterpolator(0.26f, 1.42f, 0.46f, 1f);
    private final TimeInterpolator detailInInterpolator = new PathInterpolator(0.15f, 0.9f, 0.26f, 1f);

    private FrameLayout rootLayout;
    private FrameLayout stageLayout;
    private TextView headingView;
    private TextView introBodyView;
    private LinearLayout rowContainer;
    private final RowHolder[] rowHolders = new RowHolder[BondedDevices.VISIBLE_ROWS];

    private LinearLayout detailPanel;
    private TextView detailTitleView;
    private final TextView[] detailLabelViews = new TextView[VALUE_COUNT];
    private final TextView[] detailValueViews = new TextView[VALUE_COUNT];
    private View liveDotView;
    private TextView detailNoteView;

    private LinearLayout stepBar;
    private UpDownGlyphView stepUpDownGlyph;
    private IconGlyphView stepBackGlyph;
    private TextView stepTextView;

    private TextView statusTitleView;
    private TextView statusBodyView;

    private float layoutScale = 1f;
    private int chromeWidth = 0;
    private int chromeHeight = 0;

    private ReadState currentState = null; // null == loading
    private List<Entry> entries = Collections.emptyList();
    private int selectedIndex = -1;
    private int lastDetailEntryIndex = -1;
    private int loadGeneration = 0;
    private boolean dismissed = false;
    private boolean onClosedNotified = false;
    private boolean updatingUi = false;

    public static BondedDevicesDialog show(
            Activity activity,
            boolean assistEnabled,
            String assistTargetAddress,
            Runnable onClosed
    ) {
        if (activity == null
                || activity.isFinishing()
                || activity.isDestroyed()
                || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return null;
        }
        BondedDevicesDialog dialog = new BondedDevicesDialog(
                activity,
                assistEnabled,
                assistTargetAddress,
                onClosed
        );
        try {
            dialog.show();
            dialog.startRead();
            return dialog;
        } catch (WindowManager.BadTokenException | IllegalStateException e) {
            dialog.cleanupAndRelease();
            return null;
        }
    }

    private BondedDevicesDialog(
            Activity activity,
            boolean assistEnabled,
            String assistTargetAddress,
            Runnable onClosed
    ) {
        super(activity, R.style.AppTheme);
        this.appContext = activity.getApplicationContext();
        this.assistEnabled = assistEnabled;
        this.assistTargetAddress = assistTargetAddress;
        this.onClosed = onClosed;

        setCancelable(true);
        setCanceledOnTouchOutside(false);
        setOnDismissListener(d -> {
            cleanupAndRelease();
            notifyClosedOnce();
        });

        Window window = getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(DesignTokens.BG_NAVY));
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setLayout(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
            );
            window.setWindowAnimations(0);
        }

        rootLayout = new FrameLayout(activity);
        rootLayout.setBackgroundColor(DesignTokens.BG_NAVY);
        rootLayout.addView(new BondedArtworkView(activity), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        stageLayout = new FrameLayout(activity);
        stageLayout.setClipChildren(false);
        stageLayout.setClipToPadding(false);
        rootLayout.addView(stageLayout, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        DisplayMetrics dm = activity.getResources().getDisplayMetrics();
        rebuildStage(dm.widthPixels, dm.heightPixels);

        rootLayout.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            int newW = r - l;
            int newH = b - t;
            if (newW > 0 && newH > 0 && (newW != chromeWidth || newH != chromeHeight)) {
                rebuildStage(newW, newH);
            }
        });

        setContentView(rootLayout);
    }

    @Override
    protected void onStop() {
        cleanupAndRelease();
        super.onStop();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event != null && event.getAction() == KeyEvent.ACTION_DOWN) {
            int code = event.getKeyCode();
            if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                if (!entries.isEmpty()) {
                    moveSelectionBy(1);
                }
                return true;
            }
            if (code == KeyEvent.KEYCODE_DPAD_UP) {
                if (!entries.isEmpty()) {
                    moveSelectionBy(-1);
                }
                return true;
            }
            if (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                return true;
            }
            if (isConfirmKey(code)) {
                if (!entries.isEmpty() && selectedIndex >= 0 && selectedIndex < entries.size()) {
                    pulseSelectedRow();
                    announceEntry(selectedIndex);
                }
                return true;
            }
        } else if (event != null && event.getAction() == KeyEvent.ACTION_UP) {
            int code = event.getKeyCode();
            if (code == KeyEvent.KEYCODE_DPAD_DOWN
                    || code == KeyEvent.KEYCODE_DPAD_UP
                    || code == KeyEvent.KEYCODE_DPAD_LEFT
                    || code == KeyEvent.KEYCODE_DPAD_RIGHT
                    || isConfirmKey(code)) {
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private void startRead() {
        final int gen = ++loadGeneration;
        final Context readContext = appContext;
        final boolean enabledSnapshot = assistEnabled;
        final String targetSnapshot = assistTargetAddress;

        Thread worker = new Thread(() -> {
            Snapshot snapshot = BondedDeviceReader.read(readContext, enabledSnapshot, targetSnapshot);
            mainHandler.post(() -> {
                if (dismissed || gen != loadGeneration) {
                    return;
                }
                applySnapshot(snapshot);
            });
        }, "mizutama-bonded-read");
        worker.start();
    }

    private void applySnapshot(Snapshot snapshot) {
        if (snapshot == null) {
            currentState = ReadState.READ_FAILED;
            entries = Collections.emptyList();
            selectedIndex = -1;
        } else {
            currentState = snapshot.getState();
            entries = snapshot.getEntries();
            selectedIndex = entries.isEmpty() ? -1 : 0;
        }
        lastDetailEntryIndex = -1;
        bindCurrentState(true);
    }

    private void cleanupAndRelease() {
        if (dismissed) {
            return;
        }
        dismissed = true;
        loadGeneration++;
        mainHandler.removeCallbacksAndMessages(null);
        entries = Collections.emptyList();
        selectedIndex = -1;
        lastDetailEntryIndex = -1;
        clearDisplayedText();
    }

    private void clearDisplayedText() {
        if (detailPanel != null) {
            detailPanel.animate().cancel();
            detailPanel.setAlpha(1f);
            detailPanel.setTranslationY(0f);
        }
        for (RowHolder holder : rowHolders) {
            if (holder != null) {
                holder.root.animate().cancel();
                holder.root.setTranslationX(0f);
                holder.root.setScaleX(1f);
                holder.root.setScaleY(1f);
                holder.nameView.setText("");
                holder.tagView.setText("");
                holder.root.setContentDescription("");
            }
        }
        if (detailTitleView != null) {
            detailTitleView.setText("");
        }
        for (TextView valueView : detailValueViews) {
            if (valueView != null) {
                valueView.setText("");
            }
        }
        if (detailNoteView != null) {
            detailNoteView.setText("");
        }
    }

    private void notifyClosedOnce() {
        if (onClosedNotified) {
            return;
        }
        onClosedNotified = true;
        if (onClosed != null) {
            mainHandler.post(onClosed);
        }
    }

    private void rebuildStage(int vw, int vh) {
        chromeWidth = Math.max(1, vw);
        chromeHeight = Math.max(1, vh);
        layoutScale = Math.min(vw / DesignTokens.REF_WIDTH, vh / DesignTokens.REF_HEIGHT);
        float offsetX = (vw - DesignTokens.REF_WIDTH * layoutScale) * 0.5f;
        float offsetY = (vh - DesignTokens.REF_HEIGHT * layoutScale) * 0.5f;

        stageLayout.removeAllViews();
        Context ctx = getContext();

        // Brand mark + name (left=88, top=58).
        LinearLayout brandRow = new LinearLayout(ctx);
        brandRow.setOrientation(LinearLayout.HORIZONTAL);
        brandRow.setGravity(Gravity.CENTER_VERTICAL);
        brandRow.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);

        BrandIconView brandIcon = new BrandIconView(ctx);
        int iconSize = px(56f);
        brandRow.addView(brandIcon, new LinearLayout.LayoutParams(iconSize, iconSize));

        TextView brandLabel = new TextView(ctx);
        brandLabel.setText(R.string.brand_name);
        brandLabel.setTypeface(DesignTokens.dela(ctx));
        brandLabel.setTextColor(DesignTokens.CREAM);
        brandLabel.setTextSize(TypedValue.COMPLEX_UNIT_PX, pxF(26f));
        brandLabel.setIncludeFontPadding(false);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        blp.leftMargin = px(13f);
        brandRow.addView(brandLabel, blp);

        FrameLayout.LayoutParams brandLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        brandLp.leftMargin = Math.round(offsetX + 88f * layoutScale);
        brandLp.topMargin = Math.round(offsetY + 58f * layoutScale);
        stageLayout.addView(brandRow, brandLp);

        // Left section (#list: left=96, top=165, width=538, paddingRight=14).
        LinearLayout listCol = new LinearLayout(ctx);
        listCol.setOrientation(LinearLayout.VERTICAL);
        listCol.setPadding(0, 0, px(14f), 0);
        listCol.setClipChildren(false);
        listCol.setClipToPadding(false);

        headingView = new TextView(ctx);
        headingView.setText(R.string.bonded_title);
        headingView.setTypeface(DesignTokens.dela(ctx));
        headingView.setTextColor(DesignTokens.CREAM);
        headingView.setSingleLine(true);
        headingView.setMaxLines(1);
        headingView.setIncludeFontPadding(false);
        headingView.setLetterSpacing(0.008f);
        float headingPx = pxF(48f);
        headingView.setTextSize(TypedValue.COMPLEX_UNIT_PX, headingPx);
        float maxTitleW = pxF(524f);
        float measuredTitle = headingView.getPaint().measureText(ctx.getString(R.string.bonded_title));
        if (measuredTitle > maxTitleW && measuredTitle > 0f) {
            headingView.setTextSize(TypedValue.COMPLEX_UNIT_PX, Math.max(pxF(32f), headingPx * (maxTitleW / measuredTitle)));
        }
        listCol.addView(headingView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        introBodyView = new TextView(ctx);
        introBodyView.setText(R.string.bonded_body);
        introBodyView.setTypeface(DesignTokens.zenBlack(ctx));
        introBodyView.setTextColor(DesignTokens.CREAM);
        introBodyView.setIncludeFontPadding(false);
        applyLineHeight(introBodyView, 24f, 1.52f);
        LinearLayout.LayoutParams introLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        introLp.topMargin = px(21f);
        listCol.addView(introBodyView, introLp);

        // Status message block (loading / empty / error / permission / BT off / unsupported).
        statusTitleView = new TextView(ctx);
        statusTitleView.setTypeface(DesignTokens.dela(ctx));
        statusTitleView.setTextColor(DesignTokens.CREAM);
        statusTitleView.setTextSize(TypedValue.COMPLEX_UNIT_PX, pxF(28f));
        statusTitleView.setIncludeFontPadding(false);
        statusTitleView.setVisibility(View.GONE);
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        stLp.topMargin = px(44f);
        listCol.addView(statusTitleView, stLp);

        statusBodyView = new TextView(ctx);
        statusBodyView.setTypeface(DesignTokens.zenBlack(ctx));
        statusBodyView.setTextColor(COLOR_NOTE);
        statusBodyView.setIncludeFontPadding(false);
        applyLineHeight(statusBodyView, 23f, 1.6f);
        statusBodyView.setVisibility(View.GONE);
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        sbLp.topMargin = px(14f);
        listCol.addView(statusBodyView, sbLp);

        // Controls container for up to 3 visible device rows.
        rowContainer = new LinearLayout(ctx);
        rowContainer.setOrientation(LinearLayout.VERTICAL);
        rowContainer.setClipChildren(false);
        rowContainer.setClipToPadding(false);
        LinearLayout.LayoutParams rcLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        rcLp.topMargin = px(34f);
        listCol.addView(rowContainer, rcLp);

        for (int slot = 0; slot < BondedDevices.VISIBLE_ROWS; slot++) {
            RowHolder holder = createRowHolder(ctx, slot);
            rowHolders[slot] = holder;
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    px(82f)
            );
            if (slot > 0) {
                rowLp.topMargin = px(14f);
            }
            rowContainer.addView(holder.root, rowLp);
        }

        FrameLayout.LayoutParams listLp = new FrameLayout.LayoutParams(
                px(538f),
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        listLp.leftMargin = Math.round(offsetX + 96f * layoutScale);
        listLp.topMargin = Math.round(offsetY + 165f * layoutScale);
        stageLayout.addView(listCol, listLp);

        // Right detail panel (#info: left=746, top=177, width=437).
        detailPanel = new LinearLayout(ctx);
        detailPanel.setOrientation(LinearLayout.VERTICAL);
        detailPanel.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);

        detailTitleView = new TextView(ctx);
        detailTitleView.setTypeface(DesignTokens.dela(ctx));
        detailTitleView.setTextColor(DesignTokens.CREAM);
        detailTitleView.setSingleLine(true);
        detailTitleView.setMaxLines(1);
        detailTitleView.setEllipsize(TextUtils.TruncateAt.END);
        detailTitleView.setIncludeFontPadding(false);
        detailTitleView.setTextSize(TypedValue.COMPLEX_UNIT_PX, pxF(32f));
        detailPanel.addView(detailTitleView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        int[] labelRes = {
                R.string.bonded_label_transport,
                R.string.bonded_label_ble,
                R.string.bonded_label_hid,
                R.string.bonded_label_assist
        };
        LinearLayout dl = new LinearLayout(ctx);
        dl.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams dlLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        dlLp.topMargin = px(24f);
        detailPanel.addView(dl, dlLp);

        for (int i = 0; i < VALUE_COUNT; i++) {
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, px(14f), 0, px(14f));

            TextView dt = new TextView(ctx);
            dt.setText(labelRes[i]);
            dt.setTypeface(DesignTokens.zenBlack(ctx));
            dt.setTextColor(COLOR_DT);
            dt.setIncludeFontPadding(false);
            dt.setSingleLine(true);
            dt.setTextSize(TypedValue.COMPLEX_UNIT_PX, pxF(22f));
            detailLabelViews[i] = dt;
            row.addView(dt, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            ));

            View spacer = new View(ctx);
            row.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

            if (i == 1) {
                LinearLayout liveWrap = new LinearLayout(ctx);
                liveWrap.setOrientation(LinearLayout.HORIZONTAL);
                liveWrap.setGravity(Gravity.CENTER_VERTICAL);

                liveDotView = new View(ctx);
                GradientDrawable dotBg = new GradientDrawable();
                dotBg.setShape(GradientDrawable.OVAL);
                dotBg.setColor(COLOR_ICE);
                liveDotView.setBackground(dotBg);
                liveDotView.setVisibility(View.GONE);
                LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(px(13f), px(13f));
                dotLp.rightMargin = px(12f);
                liveWrap.addView(liveDotView, dotLp);

                TextView dd = createDetailValueView(ctx);
                detailValueViews[i] = dd;
                liveWrap.addView(dd, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                ));
                LinearLayout.LayoutParams wrapLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                );
                wrapLp.leftMargin = px(12f);
                row.addView(liveWrap, wrapLp);
            } else {
                TextView dd = createDetailValueView(ctx);
                detailValueViews[i] = dd;
                LinearLayout.LayoutParams ddLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                );
                ddLp.leftMargin = px(12f);
                row.addView(dd, ddLp);
            }

            dl.addView(row, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            ));

            View divider = new View(ctx);
            divider.setBackgroundColor(COLOR_DIVIDER);
            dl.addView(divider, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    Math.max(1, px(2f))
            ));
        }

        detailNoteView = new TextView(ctx);
        detailNoteView.setTypeface(DesignTokens.zenBlack(ctx));
        detailNoteView.setTextColor(COLOR_NOTE);
        detailNoteView.setIncludeFontPadding(false);
        applyLineHeight(detailNoteView, 21f, 1.62f);
        LinearLayout.LayoutParams noteLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        noteLp.topMargin = px(25f);
        detailPanel.addView(detailNoteView, noteLp);

        FrameLayout.LayoutParams infoLp = new FrameLayout.LayoutParams(
                px(437f),
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        infoLp.leftMargin = Math.round(offsetX + 746f * layoutScale);
        infoLp.topMargin = Math.round(offsetY + 177f * layoutScale);
        stageLayout.addView(detailPanel, infoLp);

        // Bottom step bar (left=96, bottom=60 or 42 when 3+ devices).
        stepBar = new LinearLayout(ctx);
        stepBar.setOrientation(LinearLayout.HORIZONTAL);
        stepBar.setGravity(Gravity.CENTER_VERTICAL);

        stepUpDownGlyph = new UpDownGlyphView(ctx, COLOR_STEP);
        LinearLayout.LayoutParams udLp = new LinearLayout.LayoutParams(px(32f), px(32f));
        udLp.rightMargin = px(14f);
        stepBar.addView(stepUpDownGlyph, udLp);

        stepBackGlyph = new IconGlyphView(ctx, IconGlyphView.Glyph.BACK_ARROW, COLOR_STEP);
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(px(32f), px(32f));
        backLp.rightMargin = px(14f);
        stepBackGlyph.setVisibility(View.GONE);
        stepBar.addView(stepBackGlyph, backLp);

        stepTextView = new TextView(ctx);
        stepTextView.setTypeface(DesignTokens.zenBlack(ctx));
        stepTextView.setTextColor(COLOR_STEP);
        stepTextView.setSingleLine(true);
        stepTextView.setEllipsize(TextUtils.TruncateAt.END);
        stepTextView.setIncludeFontPadding(false);
        stepTextView.setTextSize(TypedValue.COMPLEX_UNIT_PX, pxF(22f));
        stepBar.addView(stepTextView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        FrameLayout.LayoutParams stepLp = new FrameLayout.LayoutParams(
                px(560f),
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        stepLp.gravity = Gravity.TOP | Gravity.START;
        stepLp.leftMargin = Math.round(offsetX + 96f * layoutScale);
        stepLp.topMargin = Math.round(offsetY + (720f - 60f - 32f) * layoutScale);
        stageLayout.addView(stepBar, stepLp);

        bindCurrentState(false);
    }

    private TextView createDetailValueView(Context ctx) {
        TextView dd = new TextView(ctx);
        dd.setTypeface(DesignTokens.zenBlack(ctx));
        dd.setTextColor(DesignTokens.CREAM);
        dd.setSingleLine(true);
        dd.setEllipsize(TextUtils.TruncateAt.END);
        dd.setIncludeFontPadding(false);
        dd.setTextSize(TypedValue.COMPLEX_UNIT_PX, pxF(25f));
        return dd;
    }

    private RowHolder createRowHolder(Context ctx, final int slot) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setFocusable(true);
        row.setFocusableInTouchMode(true);
        row.setClickable(true);
        row.setPadding(px(28f), 0, px(28f), 0);

        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setCornerRadius(44f * layoutScale);
        bg.setColor(DesignTokens.WAVE_BLUE);
        row.setBackground(bg);

        IconGlyphView phoneIcon = new IconGlyphView(ctx, IconGlyphView.Glyph.MOBILE, DesignTokens.CREAM);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(px(29f), px(34f));
        iconLp.rightMargin = px(18f);
        row.addView(phoneIcon, iconLp);

        QuestionGlyphView questionIcon = new QuestionGlyphView(ctx, DesignTokens.CREAM);
        LinearLayout.LayoutParams qLp = new LinearLayout.LayoutParams(px(29f), px(34f));
        qLp.rightMargin = px(18f);
        questionIcon.setVisibility(View.GONE);
        row.addView(questionIcon, qLp);

        TextView nameView = new TextView(ctx);
        nameView.setTypeface(DesignTokens.zenBlack(ctx));
        nameView.setTextColor(DesignTokens.CREAM);
        nameView.setSingleLine(true);
        nameView.setMaxLines(1);
        nameView.setEllipsize(TextUtils.TruncateAt.END);
        nameView.setIncludeFontPadding(false);
        nameView.setTextSize(TypedValue.COMPLEX_UNIT_PX, pxF(25f));
        row.addView(nameView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView tagView = new TextView(ctx);
        tagView.setTypeface(DesignTokens.zenBlack(ctx));
        tagView.setTextColor(COLOR_ROW_TAG_IDLE);
        tagView.setSingleLine(true);
        tagView.setMaxLines(1);
        tagView.setIncludeFontPadding(false);
        tagView.setLetterSpacing(0.02f);
        tagView.setTextSize(TypedValue.COMPLEX_UNIT_PX, pxF(19f));
        LinearLayout.LayoutParams tagLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        tagLp.leftMargin = px(16f);
        row.addView(tagView, tagLp);

        row.setOnFocusChangeListener((v, hasFocus) -> {
            if (!hasFocus || updatingUi || entries.isEmpty()) {
                return;
            }
            PageWindow win = BondedDevices.computeWindow(
                    selectedIndex,
                    entries.size(),
                    BondedDevices.VISIBLE_ROWS
            );
            int targetIdx = win.startIndex + slot;
            if (targetIdx >= 0 && targetIdx < entries.size() && targetIdx != selectedIndex) {
                selectedIndex = targetIdx;
                bindEntries(true, false);
            }
        });

        row.setOnClickListener(v -> {
            if (updatingUi || entries.isEmpty()) {
                return;
            }
            PageWindow win = BondedDevices.computeWindow(
                    selectedIndex,
                    entries.size(),
                    BondedDevices.VISIBLE_ROWS
            );
            int targetIdx = win.startIndex + slot;
            if (targetIdx >= 0 && targetIdx < entries.size()) {
                selectedIndex = targetIdx;
                bindEntries(true, true);
                pulseSelectedRow();
                announceEntry(selectedIndex);
            }
        });

        return new RowHolder(row, bg, phoneIcon, questionIcon, nameView, tagView);
    }

    private void bindCurrentState(boolean animateDetail) {
        if (dismissed || rowContainer == null || detailPanel == null) {
            return;
        }
        Context ctx = getContext();

        if (currentState == null) {
            introBodyView.setVisibility(View.GONE);
            hideRowsAndDetail();
            statusTitleView.setVisibility(View.GONE);
            statusBodyView.setText(R.string.bonded_state_loading);
            statusBodyView.setVisibility(View.VISIBLE);
            updateStepGlyph(true);
            stepTextView.setText(R.string.bonded_back_hint);
            positionStepBar(60f);
            return;
        }

        if (currentState != ReadState.OK) {
            introBodyView.setVisibility(View.GONE);
            hideRowsAndDetail();
            statusTitleView.setVisibility(View.VISIBLE);
            statusBodyView.setVisibility(View.VISIBLE);
            switch (currentState) {
                case MISSING_PERMISSION:
                    statusTitleView.setText(R.string.bonded_state_perm_title);
                    statusBodyView.setText(R.string.bonded_state_perm_body);
                    break;
                case BLUETOOTH_OFF:
                    statusTitleView.setText(R.string.bonded_state_bt_off_title);
                    statusBodyView.setText(R.string.bonded_state_bt_off_body);
                    break;
                case UNSUPPORTED:
                    statusTitleView.setText(R.string.bonded_state_unsupported_title);
                    statusBodyView.setText(R.string.bonded_state_unsupported_body);
                    break;
                case READ_FAILED:
                default:
                    statusTitleView.setText(R.string.bonded_state_failed_title);
                    statusBodyView.setText(R.string.bonded_state_failed_body);
                    break;
            }
            updateStepGlyph(true);
            stepTextView.setText(R.string.bonded_back_hint);
            positionStepBar(60f);
            return;
        }

        if (entries.isEmpty()) {
            introBodyView.setVisibility(View.GONE);
            hideRowsAndDetail();
            statusTitleView.setVisibility(View.GONE);
            statusBodyView.setText(R.string.bonded_state_empty);
            statusBodyView.setVisibility(View.VISIBLE);
            updateStepGlyph(true);
            stepTextView.setText(R.string.bonded_back_hint);
            positionStepBar(60f);
            return;
        }

        introBodyView.setVisibility(View.VISIBLE);
        statusTitleView.setVisibility(View.GONE);
        statusBodyView.setVisibility(View.GONE);
        rowContainer.setVisibility(View.VISIBLE);
        detailPanel.setVisibility(View.VISIBLE);

        // Keep comfortable spacing for 1-2 rows; tighten slightly for 3+ rows above the step bar.
        boolean compactForThree = entries.size() >= BondedDevices.VISIBLE_ROWS;
        LinearLayout.LayoutParams rcLp = (LinearLayout.LayoutParams) rowContainer.getLayoutParams();
        rcLp.topMargin = px(compactForThree ? 26f : 34f);
        rowContainer.setLayoutParams(rcLp);

        LinearLayout.LayoutParams introLp = (LinearLayout.LayoutParams) introBodyView.getLayoutParams();
        introLp.topMargin = px(compactForThree ? 16f : 21f);
        introBodyView.setLayoutParams(introLp);

        float rowH = compactForThree ? 74f : 82f;
        float rowGap = compactForThree ? 12f : 14f;
        for (int slot = 0; slot < BondedDevices.VISIBLE_ROWS; slot++) {
            LinearLayout.LayoutParams rowLp = (LinearLayout.LayoutParams) rowHolders[slot].root.getLayoutParams();
            rowLp.height = px(rowH);
            rowLp.topMargin = slot == 0 ? 0 : px(rowGap);
            rowHolders[slot].root.setLayoutParams(rowLp);
        }

        positionStepBar(compactForThree ? 42f : 60f);
        bindEntries(animateDetail, true);
    }

    private void hideRowsAndDetail() {
        detailPanel.animate().cancel();
        detailPanel.setAlpha(1f);
        detailPanel.setTranslationY(0f);
        detailPanel.setVisibility(View.GONE);
        rowContainer.setVisibility(View.GONE);
        for (RowHolder holder : rowHolders) {
            if (holder != null) {
                holder.root.animate().cancel();
                holder.root.setTranslationX(0f);
                holder.root.setScaleX(1f);
                holder.root.setScaleY(1f);
                holder.root.setFocusable(false);
                holder.root.setFocusableInTouchMode(false);
                holder.root.setClickable(false);
            }
        }
    }

    private void updateStepGlyph(boolean showBack) {
        if (stepUpDownGlyph != null) {
            stepUpDownGlyph.setVisibility(showBack ? View.GONE : View.VISIBLE);
        }
        if (stepBackGlyph != null) {
            stepBackGlyph.setVisibility(showBack ? View.VISIBLE : View.GONE);
        }
    }

    private void positionStepBar(float bottomRef) {
        if (stepBar == null) {
            return;
        }
        float offsetY = (chromeHeight - DesignTokens.REF_HEIGHT * layoutScale) * 0.5f;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) stepBar.getLayoutParams();
        lp.topMargin = Math.round(offsetY + (DesignTokens.REF_HEIGHT - bottomRef - 32f) * layoutScale);
        stepBar.setLayoutParams(lp);
    }

    private void moveSelectionBy(int delta) {
        if (entries.isEmpty()) {
            return;
        }
        int next = BondedDevices.moveSelection(selectedIndex, delta, entries.size());
        if (next == selectedIndex) {
            return;
        }
        selectedIndex = next;
        bindEntries(true, true);
    }

    private void bindEntries(boolean animateDetail, boolean requestFocusOnSelected) {
        if (entries.isEmpty() || dismissed) {
            return;
        }
        updatingUi = true;
        try {
            Context ctx = getContext();
            boolean reduceMotion = DesignTokens.isReducedMotion(ctx);
            PageWindow win = BondedDevices.computeWindow(
                    selectedIndex,
                    entries.size(),
                    BondedDevices.VISIBLE_ROWS
            );
            selectedIndex = win.startIndex + win.selectedSlot;

            RowHolder activeHolder = null;
            for (int slot = 0; slot < BondedDevices.VISIBLE_ROWS; slot++) {
                RowHolder holder = rowHolders[slot];
                int idx = win.startIndex + slot;
                if (idx >= win.endIndexExclusive) {
                    holder.root.animate().cancel();
                    holder.root.setTranslationX(0f);
                    holder.root.setScaleX(1f);
                    holder.root.setScaleY(1f);
                    holder.root.setVisibility(View.INVISIBLE);
                    holder.root.setFocusable(false);
                    holder.root.setFocusableInTouchMode(false);
                    holder.root.setClickable(false);
                    holder.nameView.setText("");
                    holder.tagView.setText("");
                    holder.root.setContentDescription("");
                    continue;
                }

                Entry entry = entries.get(idx);
                boolean active = slot == win.selectedSlot;
                String name = formatName(ctx, entry);
                String tag = formatIdTag(ctx, entry);
                boolean useQuestionIcon = entry.isUnnamed() || entry.getTransport() == TransportType.UNKNOWN;

                holder.root.setVisibility(View.VISIBLE);
                holder.root.setFocusable(true);
                holder.root.setFocusableInTouchMode(true);
                holder.root.setClickable(true);
                holder.nameView.setText(name);
                holder.tagView.setText(tag);
                holder.root.setContentDescription(ctx.getString(
                        R.string.bonded_a11y_row,
                        name,
                        tag,
                        formatTransport(ctx, entry.getTransport()),
                        formatBleConnection(ctx, entry.getBleConnection()),
                        formatHidInfo(ctx, entry.getHidInfo()),
                        formatAssistStatus(ctx, entry.getAssistStatus()),
                        idx + 1,
                        win.totalCount
                ));

                int fgColor = active ? DesignTokens.BG_NAVY : DesignTokens.CREAM;
                int tagColor = active ? COLOR_ROW_TAG_ACTIVE : COLOR_ROW_TAG_IDLE;
                holder.bg.setColor(active ? DesignTokens.CREAM : DesignTokens.WAVE_BLUE);
                if (active) {
                    holder.bg.setStroke(Math.max(1, px(3f)), COLOR_FOCUS_RING);
                    activeHolder = holder;
                } else {
                    holder.bg.setStroke(0, 0);
                }
                holder.nameView.setTextColor(fgColor);
                holder.tagView.setTextColor(tagColor);
                holder.phoneIcon.setVisibility(useQuestionIcon ? View.GONE : View.VISIBLE);
                holder.questionIcon.setVisibility(useQuestionIcon ? View.VISIBLE : View.GONE);
                holder.phoneIcon.setColor(fgColor);
                holder.questionIcon.setColor(fgColor);

                float targetTx = active ? ROW_ACTIVE_TX_REF * layoutScale : 0f;
                holder.root.animate().cancel();
                if (reduceMotion) {
                    holder.root.setTranslationX(targetTx);
                    holder.root.setScaleX(1f);
                    holder.root.setScaleY(1f);
                } else {
                    holder.root.animate()
                            .translationX(targetTx)
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(ROW_TX_DURATION_MS)
                            .setInterpolator(rowTxInterpolator)
                            .start();
                }
            }

            if (requestFocusOnSelected && activeHolder != null && !activeHolder.root.isFocused()) {
                activeHolder.root.requestFocus();
            }

            // Update bottom step bar based on whether vertical navigation is available.
            if (win.totalCount <= 1) {
                updateStepGlyph(true);
                stepTextView.setText(R.string.bonded_back_hint);
            } else {
                updateStepGlyph(false);
                String baseHint = ctx.getString(R.string.bonded_step_hint);
                if (win.totalPages > 1) {
                    stepTextView.setText(ctx.getString(
                            R.string.bonded_step_count_paged,
                            baseHint,
                            selectedIndex + 1,
                            win.totalCount,
                            win.pageIndex + 1,
                            win.totalPages
                    ));
                } else {
                    stepTextView.setText(ctx.getString(
                            R.string.bonded_step_count,
                            baseHint,
                            selectedIndex + 1,
                            win.totalCount
                    ));
                }
            }

            // Update right panel synchronously with focus.
            Entry selected = entries.get(selectedIndex);
            detailTitleView.setText(formatName(ctx, selected));
            detailValueViews[0].setText(formatTransport(ctx, selected.getTransport()));

            boolean live = selected.isLiveConnected();
            detailValueViews[1].setText(formatBleConnection(ctx, selected.getBleConnection()));
            detailValueViews[1].setTextColor(live ? COLOR_ICE : DesignTokens.CREAM);
            if (liveDotView != null) {
                liveDotView.setVisibility(live ? View.VISIBLE : View.GONE);
            }

            detailValueViews[2].setText(formatHidInfo(ctx, selected.getHidInfo()));
            detailValueViews[3].setText(formatAssistStatus(ctx, selected.getAssistStatus()));
            detailNoteView.setText(formatNote(ctx, selected));

            if (reduceMotion) {
                detailPanel.animate().cancel();
                detailPanel.setAlpha(1f);
                detailPanel.setTranslationY(0f);
            } else if (animateDetail && selectedIndex != lastDetailEntryIndex) {
                detailPanel.animate().cancel();
                detailPanel.setAlpha(DETAIL_START_ALPHA);
                detailPanel.setTranslationY(DETAIL_START_Y_REF * layoutScale);
                detailPanel.animate()
                        .alpha(1f)
                        .translationY(0f)
                        .setDuration(DETAIL_IN_DURATION_MS)
                        .setInterpolator(detailInInterpolator)
                        .start();
            }
            lastDetailEntryIndex = selectedIndex;
        } finally {
            updatingUi = false;
        }
    }

    private void pulseSelectedRow() {
        if (entries.isEmpty()) {
            return;
        }
        PageWindow win = BondedDevices.computeWindow(
                selectedIndex,
                entries.size(),
                BondedDevices.VISIBLE_ROWS
        );
        if (win.selectedSlot < 0 || win.selectedSlot >= BondedDevices.VISIBLE_ROWS) {
            return;
        }
        View row = rowHolders[win.selectedSlot].root;
        float targetTx = ROW_ACTIVE_TX_REF * layoutScale;
        row.animate().cancel();
        if (DesignTokens.isReducedMotion(getContext())) {
            row.setScaleX(1f);
            row.setScaleY(1f);
            row.setTranslationX(targetTx);
            return;
        }
        boolean needsSlide = Math.abs(row.getTranslationX() - targetTx) > 0.5f;
        row.setScaleX(PRESS_SCALE);
        row.setScaleY(PRESS_SCALE);
        row.animate()
                .scaleX(1f)
                .scaleY(1f)
                .translationX(targetTx)
                .setDuration(needsSlide ? ROW_TX_DURATION_MS : PULSE_DURATION_MS)
                .setInterpolator(needsSlide ? rowTxInterpolator : detailInInterpolator)
                .start();
    }

    private void announceEntry(int index) {
        if (detailPanel == null || index < 0 || index >= entries.size()) {
            return;
        }
        Context ctx = getContext();
        Entry entry = entries.get(index);
        detailPanel.announceForAccessibility(ctx.getString(
                R.string.bonded_a11y_row,
                formatName(ctx, entry),
                formatIdTag(ctx, entry),
                formatTransport(ctx, entry.getTransport()),
                formatBleConnection(ctx, entry.getBleConnection()),
                formatHidInfo(ctx, entry.getHidInfo()),
                formatAssistStatus(ctx, entry.getAssistStatus()),
                index + 1,
                entries.size()
        ));
    }

    private static String formatName(Context ctx, Entry entry) {
        return entry.isUnnamed() ? ctx.getString(R.string.bonded_unnamed) : entry.getDisplayName();
    }

    private static String formatIdTag(Context ctx, Entry entry) {
        String id = entry.getShortId();
        return id != null
                ? ctx.getString(R.string.bonded_row_id, id)
                : ctx.getString(R.string.bonded_row_id_unknown);
    }

    private static String formatTransport(Context ctx, TransportType type) {
        switch (type) {
            case LE: return ctx.getString(R.string.bonded_transport_le);
            case CLASSIC: return ctx.getString(R.string.bonded_transport_classic);
            case DUAL: return ctx.getString(R.string.bonded_transport_dual);
            case UNKNOWN:
            default:
                return ctx.getString(R.string.bonded_transport_unknown);
        }
    }

    private static String formatBleConnection(Context ctx, BleConnectionState state) {
        switch (state) {
            case CONNECTED: return ctx.getString(R.string.bonded_ble_connected);
            case NOT_APPLICABLE: return ctx.getString(R.string.bonded_ble_na);
            case NOT_CONFIRMED:
            default:
                return ctx.getString(R.string.bonded_ble_unconfirmed);
        }
    }

    private static String formatHidInfo(Context ctx, HidInfo hidInfo) {
        return hidInfo == HidInfo.PRESENT
                ? ctx.getString(R.string.bonded_hid_present)
                : ctx.getString(R.string.bonded_hid_none);
    }

    private static String formatAssistStatus(Context ctx, AssistStatus status) {
        switch (status) {
            case TARGET: return ctx.getString(R.string.bonded_assist_target);
            case NOT_TARGET: return ctx.getString(R.string.bonded_assist_not_target);
            case UNCONFIRMED: return ctx.getString(R.string.bonded_assist_unconfirmed);
            case ASSIST_OFF:
            default:
                return ctx.getString(R.string.bonded_assist_off);
        }
    }

    private static String formatNote(Context ctx, Entry entry) {
        if (entry.getAssistStatus() == AssistStatus.TARGET) {
            return ctx.getString(R.string.bonded_note_target);
        }
        if (entry.getTransport() == TransportType.CLASSIC) {
            return ctx.getString(R.string.bonded_note_classic);
        }
        if (entry.getHidInfo() == HidInfo.PRESENT) {
            return ctx.getString(R.string.bonded_note_hid_present);
        }
        return ctx.getString(R.string.bonded_note_unknown);
    }

    private void applyLineHeight(TextView view, float sizeRef, float mult) {
        float sizePx = pxF(sizeRef);
        view.setTextSize(TypedValue.COMPLEX_UNIT_PX, sizePx);
        Paint.FontMetrics fm = view.getPaint().getFontMetrics();
        float fontH = fm.descent - fm.ascent + fm.leading;
        view.setLineSpacing(Math.max(0f, sizePx * mult - fontH), 1.0f);
    }

    private int px(float refValue) {
        return Math.round(refValue * layoutScale);
    }

    private float pxF(float refValue) {
        return refValue * layoutScale;
    }

    private static boolean isConfirmKey(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_DPAD_CENTER
                || keyCode == KeyEvent.KEYCODE_ENTER
                || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER;
    }

    private static final class RowHolder {
        final LinearLayout root;
        final GradientDrawable bg;
        final IconGlyphView phoneIcon;
        final QuestionGlyphView questionIcon;
        final TextView nameView;
        final TextView tagView;

        RowHolder(
                LinearLayout root,
                GradientDrawable bg,
                IconGlyphView phoneIcon,
                QuestionGlyphView questionIcon,
                TextView nameView,
                TextView tagView
        ) {
            this.root = root;
            this.bg = bg;
            this.phoneIcon = phoneIcon;
            this.questionIcon = questionIcon;
            this.nameView = nameView;
            this.tagView = tagView;
        }
    }

    /**
     * Background wave, bottom-right ripples, and floating dots.
     */
    private static final class BondedArtworkView extends View {
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path wavePath = new Path();
        private float currentWaveRight = 1370f;

        BondedArtworkView(Context context) {
            super(context);
            fillPaint.setStyle(Paint.Style.FILL);
            strokePaint.setStyle(Paint.Style.STROKE);
            strokePaint.setStrokeWidth(3.5f);
            strokePaint.setColor(DesignTokens.RIPPLE_BLUE);
            buildWavePath(1370f);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        private void buildWavePath(float rightX) {
            currentWaveRight = rightX;
            wavePath.reset();
            wavePath.moveTo(971f, -240f);
            wavePath.lineTo(971f, -80f);
            wavePath.cubicTo(989f, 100f, 650f, 66f, 650f, 380f);
            wavePath.cubicTo(650f, 593f, 856f, 637f, 866f, 798f);
            wavePath.lineTo(874f, 960f);
            wavePath.lineTo(rightX, 960f);
            wavePath.lineTo(rightX, -240f);
            wavePath.close();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int vw = getWidth();
            int vh = getHeight();
            if (vw <= 0 || vh <= 0) {
                return;
            }
            canvas.drawColor(DesignTokens.BG_NAVY);

            float scale = Math.min(vw / DesignTokens.REF_WIDTH, vh / DesignTokens.REF_HEIGHT);
            float offsetX = (vw - DesignTokens.REF_WIDTH * scale) * 0.5f;
            float offsetY = (vh - DesignTokens.REF_HEIGHT * scale) * 0.5f;

            float neededRight = Math.max(1370f, (vw - offsetX) / scale + 60f);
            if (Math.abs(neededRight - currentWaveRight) > 1f) {
                buildWavePath(neededRight);
            }

            canvas.save();
            canvas.translate(offsetX, offsetY);
            canvas.scale(scale, scale);

            fillPaint.setColor(DesignTokens.WAVE_BLUE);
            canvas.drawPath(wavePath, fillPaint);

            strokePaint.setAlpha(Math.round(0.50f * 255f));
            canvas.drawCircle(1278f, 720f, 145f, strokePaint);
            strokePaint.setAlpha(Math.round(0.38f * 255f));
            canvas.drawCircle(1278f, 720f, 201f, strokePaint);
            strokePaint.setAlpha(Math.round(0.22f * 255f));
            canvas.drawCircle(1278f, 720f, 257f, strokePaint);

            fillPaint.setColor(DesignTokens.CREAM);
            canvas.drawCircle(694f, 174f, 15f, fillPaint);
            canvas.drawCircle(679f, 213f, 7f, fillPaint);
            canvas.drawCircle(1175f, 611f, 18f, fillPaint);

            canvas.restore();
        }
    }

    /**
     * Question-circle glyph for unnamed or unknown devices.
     */
    private static final class QuestionGlyphView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path qPath = new Path();
        private final RectF arcRect = new RectF();

        QuestionGlyphView(Context context, int color) {
            super(context);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(3.1f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setColor(color);
            dotPaint.setStyle(Paint.Style.FILL);
            dotPaint.setColor(color);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        void setColor(int color) {
            paint.setColor(color);
            dotPaint.setColor(color);
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            if (w <= 0f || h <= 0f) {
                return;
            }
            float s = Math.min(w / 32f, h / 38f);
            canvas.save();
            canvas.translate((w - 32f * s) * 0.5f, (h - 38f * s) * 0.5f);
            canvas.scale(s, s);
            canvas.drawCircle(16f, 19f, 14f, paint);

            qPath.reset();
            arcRect.set(11f, 10f, 21f, 19f);
            qPath.arcTo(arcRect, 180f, 180f, false);
            qPath.quadTo(16f, 20f, 16f, 23f);
            canvas.drawPath(qPath, paint);
            canvas.drawCircle(16f, 28f, 1.8f, dotPaint);
            canvas.restore();
        }
    }

    /**
     * Up/down double-chevron glyph for the bottom navigation hint.
     */
    private static final class UpDownGlyphView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();

        UpDownGlyphView(Context context, int color) {
            super(context);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(3.2f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setColor(color);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            if (w <= 0f || h <= 0f) {
                return;
            }
            float s = Math.min(w, h) / 32f;
            canvas.save();
            canvas.translate((w - 32f * s) * 0.5f, (h - 32f * s) * 0.5f);
            canvas.scale(s, s);
            path.reset();
            path.moveTo(9f, 10f);
            path.lineTo(16f, 3f);
            path.lineTo(23f, 10f);
            path.moveTo(9f, 22f);
            path.lineTo(16f, 29f);
            path.lineTo(23f, 22f);
            canvas.drawPath(path, paint);
            canvas.restore();
        }
    }
}
