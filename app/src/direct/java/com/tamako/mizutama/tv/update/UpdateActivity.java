package com.tamako.mizutama.tv.update;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Paint;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.tamako.mizutama.tv.R;
import com.tamako.mizutama.tv.ui.ArtworkView;
import com.tamako.mizutama.tv.ui.BrandIconView;
import com.tamako.mizutama.tv.ui.DesignTokens;
import com.tamako.mizutama.tv.ui.IconGlyphView;
import com.tamako.mizutama.tv.ui.TvPillButton;
import com.tamako.mizutama.tv.update.UpdateCoordinator.Snapshot;
import com.tamako.mizutama.tv.update.UpdateScreen.BackAction;
import com.tamako.mizutama.tv.update.UpdateScreen.Model;
import com.tamako.mizutama.tv.update.UpdateScreen.Screen;

import java.util.ArrayList;
import java.util.List;

/**
 * TV settings and confirmation screen for direct-distribution self-updates.
 * Uses only standard Android Views and shared UI components with no logging.
 */
public final class UpdateActivity extends Activity {
    private static final float CONTENT_LEFT_REF = 96f;
    private static final float CONTENT_WIDTH_REF = 551f;
    private static final float CHOICE_TOP_REF = 166f;
    private static final float FOOTER_TOP_REF = 622f;
    private static final float FOOTER_HEIGHT_REF = 56f;
    private static final float FOOTER_GAP_MIN_REF = 10f;
    private static final float BODY_LINE_HEIGHT_MULT = 1.55f;
    private static final float BODY_TOP_REF = 22f;
    private static final float BODY_TOP_MIN_REF = 12f;
    private static final float NOTE_TOP_REF = 10f;
    private static final float NOTE_TOP_MIN_REF = 6f;
    private static final float PRIMARY_TOP_REF = 40f;
    private static final float PRIMARY_TOP_NOTE_REF = 26f;
    private static final float PRIMARY_TOP_MIN_REF = 16f;
    private static final float PRIMARY_TOP_TIGHT_MIN_REF = 10f;
    private static final float BUTTON_MIN_WIDTH_REF = 324f;
    private static final float BUTTON_HEIGHT_REF = 78f;
    private static final float BUTTON_HEIGHT_COMPACT_REF = 66f;
    private static final float BUTTON_HEIGHT_FLOOR_REF = 56f;
    private static final float BUTTON_GAP_REF = 9f;
    private static final float BUTTON_GAP_MIN_REF = 6f;
    private static final float BUTTON_LABEL_SIZE_REF = 27f;
    private static final float BUTTON_MAX_LABEL_PADDING_REF = 76f;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final UpdateScreen screenState = new UpdateScreen();

    private UpdateCoordinator coordinator;
    private boolean listenerRegistered = false;
    private volatile boolean activityActive = false;
    private volatile boolean awaitingConfirmation = false;
    private boolean deferringUpdate = false;
    private Snapshot displayedUpdateSnapshot;

    private float layoutScale = 1f;
    private int chromeWidth = 0;
    private int chromeHeight = 0;
    private int renderSeq = 0;
    private boolean hasCompletedInitialFocus = false;

    private FrameLayout rootLayout;
    private ArtworkView artworkView;
    private FrameLayout stageLayout;
    private LinearLayout contentColumn;
    private TvPillButton footerBackButton;
    private TextView headingView;
    private TextView bodyView;
    private TextView noteView;
    private TvPillButton primaryButton;
    private TvPillButton secondaryButton;
    private View currentDefaultFocus;
    private Model renderedModel;

    private final UpdateCoordinator.Listener updateListener = new UpdateCoordinator.Listener() {
        @Override
        public void onUpdateChanged(Snapshot snapshot) {
            // UpdateCoordinator already posts to main; process immediately using the latest
            // snapshot so an older queued notification cannot overwrite newer UI state.
            if (Looper.myLooper() == Looper.getMainLooper()) {
                handleUpdateChanged();
            } else {
                mainHandler.post(UpdateActivity.this::handleUpdateChanged);
            }
        }

        @Override
        public boolean onConfirmationRequired(Intent intent) {
            if (intent == null || !activityActive || !awaitingConfirmation || isFinishing() || isDestroyed()) {
                return false;
            }
            awaitingConfirmation = false;
            try {
                startActivity(intent);
                return true;
            } catch (RuntimeException e) {
                mainHandler.post(() -> {
                    if (activityActive && !isFinishing() && !isDestroyed()) {
                        applySnapshot(currentSnapshot(), false);
                    }
                });
                return false;
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        coordinator = UpdateCoordinator.get(this);

        rootLayout = new FrameLayout(this);
        rootLayout.setBackgroundColor(DesignTokens.BG_NAVY);

        artworkView = new ArtworkView(this);
        rootLayout.addView(artworkView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        stageLayout = new FrameLayout(this);
        stageLayout.setClipChildren(false);
        stageLayout.setClipToPadding(false);
        rootLayout.addView(stageLayout, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        DisplayMetrics dm = getResources().getDisplayMetrics();
        computeAndBuildChrome(dm.widthPixels, dm.heightPixels);

        rootLayout.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            int newW = right - left;
            int newH = bottom - top;
            if (newW <= 0 || newH <= 0) {
                return;
            }
            if (newW != chromeWidth || newH != chromeHeight) {
                boolean hadFocus = stageLayout.findFocus() != null;
                computeAndBuildChrome(newW, newH);
                if (renderedModel != null) {
                    Model prev = renderedModel;
                    renderedModel = null;
                    renderModel(prev, hadFocus || !hasCompletedInitialFocus);
                }
            } else if (!hasCompletedInitialFocus && stageLayout.findFocus() == null && currentDefaultFocus != null) {
                requestFocusSafely(currentDefaultFocus, renderSeq);
            }
        });

        setContentView(rootLayout);
        applySnapshot(currentSnapshot(), true);
    }

    @Override
    protected void onResume() {
        super.onResume();
        activityActive = true;
        artworkView.setHostActive(true);
        if (coordinator != null && !listenerRegistered) {
            coordinator.addListener(updateListener);
            listenerRegistered = true;
        }
        if (coordinator != null) {
            coordinator.reconcile();
        }
        applySnapshot(currentSnapshot(), renderedModel == null);
        if (renderedModel != null) {
            artworkView.setRippleAnimating(renderedModel.animateRipple);
        }
    }

    @Override
    protected void onPause() {
        activityActive = false;
        awaitingConfirmation = false;
        displayedUpdateSnapshot = null;
        artworkView.setHostActive(false);
        unregisterUpdateListener();
        mainHandler.removeCallbacksAndMessages(null);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        activityActive = false;
        awaitingConfirmation = false;
        displayedUpdateSnapshot = null;
        unregisterUpdateListener();
        mainHandler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        awaitingConfirmation = false;
        BackAction action = renderedModel != null ? renderedModel.backAction : BackAction.FINISH;
        switch (action) {
            case SHOW_CONFIRM:
                displayedUpdateSnapshot = null;
                renderModel(screenState.onOpenConfirmFromOff(currentSnapshot()), true);
                break;
            case DEFER_UPDATE:
                deferDisplayedUpdate();
                break;
            case DEFER_PERMISSION:
                displayedUpdateSnapshot = null;
                renderModel(screenState.onDeferPermission(currentSnapshot()), true);
                break;
            case FINISH:
            default:
                finish();
                break;
        }
    }

    private Snapshot currentSnapshot() {
        return coordinator != null ? coordinator.snapshot() : null;
    }

    private void unregisterUpdateListener() {
        if (coordinator != null && listenerRegistered) {
            coordinator.removeListener(updateListener);
            listenerRegistered = false;
        }
    }

    private void handleUpdateChanged() {
        if (deferringUpdate || !activityActive || isFinishing() || isDestroyed()) {
            return;
        }
        applySnapshot(currentSnapshot(), false);
    }

    private void applySnapshot(Snapshot snapshot, boolean forceFocus) {
        if (!UpdateScreen.shouldKeepAwaitingConfirmation(snapshot)) {
            awaitingConfirmation = false;
        }
        Model next = screenState.apply(snapshot);
        updateDisplayedUpdateSnapshot(next, snapshot);
        renderModel(next, forceFocus);
    }

    private void updateDisplayedUpdateSnapshot(Model next, Snapshot snapshot) {
        if (next != null
                && (next.screen == Screen.READY || next.screen == Screen.NEED_CONFIRMATION)) {
            displayedUpdateSnapshot = snapshot;
        } else {
            displayedUpdateSnapshot = null;
        }
    }

    private void computeAndBuildChrome(int vw, int vh) {
        chromeWidth = Math.max(1, vw);
        chromeHeight = Math.max(1, vh);
        float w = chromeWidth;
        float h = chromeHeight;
        layoutScale = Math.min(w / DesignTokens.REF_WIDTH, h / DesignTokens.REF_HEIGHT);
        float offsetX = (w - DesignTokens.REF_WIDTH * layoutScale) * 0.5f;
        float offsetY = (h - DesignTokens.REF_HEIGHT * layoutScale) * 0.5f;

        stageLayout.removeAllViews();

        LinearLayout brandRow = new LinearLayout(this);
        brandRow.setOrientation(LinearLayout.HORIZONTAL);
        brandRow.setGravity(Gravity.CENTER_VERTICAL);
        brandRow.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);

        BrandIconView brandIcon = new BrandIconView(this);
        int iconSize = px(56f);
        brandRow.addView(brandIcon, new LinearLayout.LayoutParams(iconSize, iconSize));

        TextView brandLabel = new TextView(this);
        brandLabel.setText(R.string.brand_name);
        brandLabel.setTypeface(DesignTokens.dela(this));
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

        contentColumn = new LinearLayout(this);
        contentColumn.setOrientation(LinearLayout.VERTICAL);
        contentColumn.setGravity(Gravity.START);
        contentColumn.setClipChildren(false);
        contentColumn.setClipToPadding(false);
        contentColumn.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);

        FrameLayout.LayoutParams contentLp = new FrameLayout.LayoutParams(
                px(CONTENT_WIDTH_REF),
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        contentLp.leftMargin = Math.round(offsetX + CONTENT_LEFT_REF * layoutScale);
        contentLp.topMargin = Math.round(offsetY + CHOICE_TOP_REF * layoutScale);
        stageLayout.addView(contentColumn, contentLp);

        footerBackButton = new TvPillButton(
                this,
                layoutScale,
                false,
                true,
                IconGlyphView.Glyph.BACK_ARROW,
                false,
                22f
        );
        footerBackButton.setId(View.generateViewId());
        footerBackButton.setMinimumWidth(px(140f));
        footerBackButton.setMaxLabelWidth(px(CONTENT_WIDTH_REF - 48f));
        footerBackButton.setOnAction(this::onBackPressed);
        FrameLayout.LayoutParams footLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                px(FOOTER_HEIGHT_REF)
        );
        footLp.gravity = Gravity.TOP | Gravity.START;
        footLp.leftMargin = Math.round(offsetX + (CONTENT_LEFT_REF - 24f) * layoutScale);
        footLp.topMargin = Math.round(offsetY + FOOTER_TOP_REF * layoutScale);
        stageLayout.addView(footerBackButton, footLp);
    }

    /**
     * Renders a pure {@link Model} without touching {@link UpdateCoordinator}.
     * Safe for layoutlib previews by invoking directly after view inflation.
     */
    private void renderModel(Model model, boolean forceFocus) {
        if (model == null || contentColumn == null || footerBackButton == null) {
            return;
        }
        if (model.equals(renderedModel)) {
            if (forceFocus && currentDefaultFocus != null && stageLayout.findFocus() == null) {
                requestFocusSafely(currentDefaultFocus, renderSeq);
            }
            return;
        }

        String title = resolveTitle(model.screen);
        String body = resolveBody(model);
        String note = resolveNote(model);
        String footerLabel = getString(model.isFooterClose() ? R.string.foot_close : R.string.foot_back);

        artworkView.setRippleAnimating(model.animateRipple);
        footerBackButton.setText(footerLabel);
        footerBackButton.setContentDescription(footerLabel);

        // Update copy in place when staying on the same screen so focus never resets on repeated snapshots.
        if (renderedModel != null
                && renderedModel.screen == model.screen
                && headingView != null
                && bodyView != null
                && (note == null) == (noteView == null)) {
            renderedModel = model;
            applyHeadingText(headingView, title);
            bodyView.setText(body);
            if (noteView != null && note != null) {
                noteView.setText(note);
            }
            fitButtonLayout(note != null);
            return;
        }

        renderedModel = model;
        final int mySeq = ++renderSeq;
        contentColumn.removeAllViews();
        headingView = null;
        bodyView = null;
        noteView = null;
        primaryButton = null;
        secondaryButton = null;
        currentDefaultFocus = null;

        footerBackButton.setNextFocusUpId(footerBackButton.getId());
        footerBackButton.setNextFocusDownId(footerBackButton.getId());
        footerBackButton.setNextFocusLeftId(footerBackButton.getId());
        footerBackButton.setNextFocusRightId(footerBackButton.getId());

        headingView = addHeading(title);
        bodyView = addBody(body);
        if (note != null) {
            noteView = addNote(note);
        }

        List<View> focusOrder = new ArrayList<>();
        float primaryTop = note != null ? PRIMARY_TOP_NOTE_REF : PRIMARY_TOP_REF;
        switch (model.screen) {
            case CONFIRM:
                primaryButton = addPrimaryButton(R.string.update_confirm_enable, primaryTop, this::onEnableClicked);
                secondaryButton = addSecondaryButton(R.string.update_confirm_skip, this::onSkipClicked);
                break;
            case OFF:
                primaryButton = addPrimaryButton(R.string.update_off_setup, primaryTop, this::onOpenSetupClicked);
                break;
            case ON_IDLE:
            case ON_CURRENT:
            case ON_ERROR:
                primaryButton = addPrimaryButton(R.string.update_on_check_now, primaryTop, this::onCheckNowClicked);
                secondaryButton = addSecondaryButton(R.string.update_on_disable, this::onDisableClicked);
                break;
            case ON_DEFERRED_UPDATE:
                primaryButton = addPrimaryButton(R.string.update_on_review, primaryTop, this::onReviewDeferredClicked);
                secondaryButton = addSecondaryButton(R.string.update_on_disable, this::onDisableClicked);
                break;
            case ON_DEFERRED_PERMISSION:
                primaryButton = addPrimaryButton(R.string.update_on_check_now, primaryTop, this::onCheckFromPermissionDeferred);
                secondaryButton = addSecondaryButton(R.string.update_on_disable, this::onDisableClicked);
                break;
            case CHECKING:
            case DOWNLOADING:
            case INSTALLING:
                primaryButton = addPrimaryButton(R.string.update_on_disable, primaryTop, this::onDisableClicked);
                break;
            case READY:
            case NEED_CONFIRMATION:
                primaryButton = addPrimaryButton(R.string.update_action_continue, primaryTop, this::onContinueClicked);
                secondaryButton = addSecondaryButton(R.string.update_action_later, this::onDeferUpdateClicked);
                break;
            case NEED_PERMISSION:
                primaryButton = addPrimaryButton(R.string.update_perm_open_settings, primaryTop, this::openPermissionSettings);
                secondaryButton = addSecondaryButton(R.string.update_action_later, this::onDeferPermissionClicked);
                break;
        }
        if (primaryButton != null) {
            focusOrder.add(primaryButton);
        }
        if (secondaryButton != null) {
            focusOrder.add(secondaryButton);
        }

        fitButtonLayout(note != null);
        wireVerticalFocus(focusOrder);
        if (!focusOrder.isEmpty()) {
            currentDefaultFocus = focusOrder.get(0);
            if (forceFocus || stageLayout.findFocus() == null) {
                requestFocusSafely(currentDefaultFocus, mySeq);
            }
            contentColumn.announceForAccessibility(title);
        }
    }

    private void onEnableClicked() {
        awaitingConfirmation = false;
        if (coordinator != null) {
            coordinator.setEnabled(true);
            applySnapshot(coordinator.snapshot(), true);
        }
    }

    private void onSkipClicked() {
        awaitingConfirmation = false;
        renderModel(screenState.onSkipFromConfirm(currentSnapshot()), true);
    }

    private void onOpenSetupClicked() {
        awaitingConfirmation = false;
        renderModel(screenState.onOpenConfirmFromOff(currentSnapshot()), true);
    }

    private void onDisableClicked() {
        awaitingConfirmation = false;
        if (coordinator != null) {
            coordinator.setEnabled(false);
            applySnapshot(coordinator.snapshot(), true);
        }
    }

    private void onCheckNowClicked() {
        awaitingConfirmation = false;
        Snapshot snap = currentSnapshot();
        if (coordinator != null && UpdateScreen.canCheckNow(snap)) {
            coordinator.checkNow();
            applySnapshot(coordinator.snapshot(), true);
        }
    }

    private void onCheckFromPermissionDeferred() {
        awaitingConfirmation = false;
        screenState.clearDeferredPermission();
        Snapshot snap = currentSnapshot();
        if (coordinator != null && UpdateScreen.canCheckNow(snap)) {
            coordinator.checkNow();
            applySnapshot(coordinator.snapshot(), true);
        } else {
            applySnapshot(snap, true);
        }
    }

    private void onContinueClicked() {
        if (coordinator == null || !activityActive || isFinishing() || isDestroyed()) {
            awaitingConfirmation = false;
            return;
        }
        Snapshot target = displayedUpdateSnapshot;
        if (!UpdateScreen.canContinueUpdate(target)) {
            awaitingConfirmation = false;
            applySnapshot(currentSnapshot(), false);
            return;
        }
        awaitingConfirmation = true;
        boolean started = coordinator.continueUpdate(target);
        if (!started) {
            awaitingConfirmation = false;
        }
        applySnapshot(coordinator.snapshot(), false);
    }

    private void onReviewDeferredClicked() {
        awaitingConfirmation = false;
        Snapshot snap = currentSnapshot();
        Model next = screenState.onResumeDeferredUpdate(snap);
        updateDisplayedUpdateSnapshot(next, snap);
        renderModel(next, true);
    }

    private void onDeferUpdateClicked() {
        deferDisplayedUpdate();
    }

    private void deferDisplayedUpdate() {
        awaitingConfirmation = false;
        Snapshot target = displayedUpdateSnapshot;
        if (coordinator == null || target == null) {
            applySnapshot(currentSnapshot(), true);
            return;
        }
        Snapshot after;
        boolean deferred;
        deferringUpdate = true;
        try {
            deferred = coordinator.deferUpdate(target);
            after = coordinator.snapshot();
        } finally {
            deferringUpdate = false;
        }
        if (deferred) {
            displayedUpdateSnapshot = null;
            screenState.onDeferUpdate(target);
            applySnapshot(after, true);
        } else {
            applySnapshot(after, true);
        }
    }

    private void onDeferPermissionClicked() {
        awaitingConfirmation = false;
        renderModel(screenState.onDeferPermission(currentSnapshot()), true);
    }

    private void openPermissionSettings() {
        awaitingConfirmation = false;
        if (!activityActive || isFinishing() || isDestroyed()) {
            return;
        }
        Intent intent = new Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.fromParts("package", getPackageName(), null)
        );
        try {
            startActivity(intent);
        } catch (RuntimeException e) {
            renderModel(screenState.onSettingsOpenFailed(currentSnapshot()), false);
        }
    }

    private String resolveTitle(Screen screen) {
        switch (screen) {
            case CONFIRM:
                return getString(R.string.update_confirm_title);
            case OFF:
                return getString(R.string.update_off_title);
            case ON_IDLE:
            case ON_CURRENT:
            case ON_ERROR:
            case ON_DEFERRED_UPDATE:
            case ON_DEFERRED_PERMISSION:
                return getString(R.string.update_on_title);
            case CHECKING:
                return getString(R.string.update_checking_title);
            case DOWNLOADING:
                return getString(R.string.update_downloading_title);
            case INSTALLING:
                return getString(R.string.update_installing_title);
            case READY:
                return getString(R.string.update_ready_title);
            case NEED_CONFIRMATION:
                return getString(R.string.update_need_confirm_title);
            case NEED_PERMISSION:
                return getString(R.string.update_perm_title);
            default:
                return getString(R.string.update_confirm_title);
        }
    }

    private String resolveBody(Model model) {
        String installed = model.installedVersion;
        String available = model.availableVersion;
        switch (model.screen) {
            case CONFIRM:
                return getString(R.string.update_confirm_body);
            case OFF:
                return installed.isEmpty()
                        ? getString(R.string.update_off_body_no_ver)
                        : getString(R.string.update_off_body, installed);
            case ON_IDLE:
            case ON_CURRENT:
            case ON_ERROR:
            case ON_DEFERRED_UPDATE:
            case ON_DEFERRED_PERMISSION:
                return installed.isEmpty()
                        ? getString(R.string.update_on_body_no_ver)
                        : getString(R.string.update_on_body, installed);
            case CHECKING:
                return installed.isEmpty()
                        ? getString(R.string.update_checking_body_no_ver)
                        : getString(R.string.update_checking_body, installed);
            case DOWNLOADING:
                return available.isEmpty()
                        ? getString(R.string.update_downloading_body_no_ver)
                        : getString(R.string.update_downloading_body, available);
            case INSTALLING:
                return getString(R.string.update_installing_body);
            case READY:
                return available.isEmpty()
                        ? getString(R.string.update_ready_body_no_ver)
                        : getString(R.string.update_ready_body, available);
            case NEED_CONFIRMATION:
                return available.isEmpty()
                        ? getString(R.string.update_need_confirm_body_no_ver)
                        : getString(R.string.update_need_confirm_body, available);
            case NEED_PERMISSION:
                return model.settingsOpenFailed
                        ? getString(R.string.update_perm_body_unavailable)
                        : getString(R.string.update_perm_body);
            default:
                return getString(R.string.update_confirm_body);
        }
    }

    private String resolveNote(Model model) {
        switch (model.screen) {
            case ON_CURRENT:
                return getString(R.string.update_note_current);
            case ON_ERROR:
                return getString(R.string.update_note_error);
            case ON_DEFERRED_UPDATE:
                return model.availableVersion.isEmpty()
                        ? getString(R.string.update_note_deferred)
                        : getString(R.string.update_note_deferred_ver, model.availableVersion);
            case ON_DEFERRED_PERMISSION:
                return getString(R.string.update_note_perm_deferred);
            default:
                return null;
        }
    }

    private TextView addHeading(String text) {
        TextView h = new TextView(this);
        h.setTypeface(DesignTokens.dela(this));
        h.setTextColor(DesignTokens.CREAM);
        h.setLetterSpacing(0.022f);
        h.setIncludeFontPadding(false);
        h.setSingleLine(true);
        h.setMaxLines(1);
        h.setLineSpacing(0f, 1.0f);
        applyHeadingText(h, text);
        contentColumn.addView(h, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));
        return h;
    }

    private void applyHeadingText(TextView heading, String text) {
        heading.setText(text);
        float sizePx = pxF(56f);
        heading.setTextSize(TypedValue.COMPLEX_UNIT_PX, sizePx);
        float maxWidth = pxF(CONTENT_WIDTH_REF) * 0.98f;
        float measured = heading.getPaint().measureText(text);
        if (measured > maxWidth && measured > 0f) {
            float fitted = Math.max(pxF(34f), sizePx * (maxWidth / measured));
            heading.setTextSize(TypedValue.COMPLEX_UNIT_PX, fitted);
        }
    }

    private TextView addBody(String text) {
        TextView p = new TextView(this);
        p.setText(text);
        p.setTypeface(DesignTokens.zenBlack(this));
        p.setTextColor(DesignTokens.CREAM);
        float sizePx = pxF(25f);
        p.setTextSize(TypedValue.COMPLEX_UNIT_PX, sizePx);
        p.setIncludeFontPadding(false);
        p.setMaxLines(4);
        p.setEllipsize(TextUtils.TruncateAt.END);

        Paint.FontMetrics fm = p.getPaint().getFontMetrics();
        float fontLineHeight = fm.descent - fm.ascent + fm.leading;
        float targetLineHeight = sizePx * BODY_LINE_HEIGHT_MULT;
        p.setLineSpacing(Math.max(0f, targetLineHeight - fontLineHeight), 1.0f);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lp.topMargin = px(BODY_TOP_REF);
        contentColumn.addView(p, lp);
        return p;
    }

    private TextView addNote(String text) {
        TextView n = new TextView(this);
        n.setText(text);
        n.setTypeface(DesignTokens.zenBlack(this));
        n.setTextColor(DesignTokens.SUB_TEXT);
        n.setTextSize(TypedValue.COMPLEX_UNIT_PX, pxF(19f));
        n.setIncludeFontPadding(false);
        n.setSingleLine(true);
        n.setMaxLines(1);
        n.setEllipsize(TextUtils.TruncateAt.END);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lp.topMargin = px(NOTE_TOP_REF);
        contentColumn.addView(n, lp);
        return n;
    }

    private TvPillButton addPrimaryButton(int textRes, float topMarginRef, Runnable action) {
        String text = getString(textRes);
        TvPillButton btn = new TvPillButton(
                this, layoutScale, true, false, null, false, BUTTON_LABEL_SIZE_REF);
        btn.setText(text);
        btn.setContentDescription(text);
        btn.setMinimumWidth(px(BUTTON_MIN_WIDTH_REF));
        btn.setMaxLabelWidth(px(CONTENT_WIDTH_REF - BUTTON_MAX_LABEL_PADDING_REF));
        btn.setOnAction(action);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                px(BUTTON_HEIGHT_REF)
        );
        lp.topMargin = px(topMarginRef);
        contentColumn.addView(btn, lp);
        return btn;
    }

    private TvPillButton addSecondaryButton(int textRes, Runnable action) {
        String text = getString(textRes);
        TvPillButton btn = new TvPillButton(
                this, layoutScale, false, false, null, false, BUTTON_LABEL_SIZE_REF);
        btn.setText(text);
        btn.setContentDescription(text);
        btn.setMinimumWidth(px(BUTTON_MIN_WIDTH_REF));
        btn.setMaxLabelWidth(px(CONTENT_WIDTH_REF - BUTTON_MAX_LABEL_PADDING_REF));
        btn.setOnAction(action);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                px(BUTTON_HEIGHT_REF)
        );
        lp.topMargin = px(BUTTON_GAP_REF);
        contentColumn.addView(btn, lp);
        return btn;
    }

    private void fitButtonLayout(boolean hasNote) {
        if (contentColumn == null || headingView == null || bodyView == null || primaryButton == null) {
            return;
        }
        int bodyTop = px(BODY_TOP_REF);
        int noteTop = px(NOTE_TOP_REF);
        int primaryTop = px(hasNote ? PRIMARY_TOP_NOTE_REF : PRIMARY_TOP_REF);
        int primaryHeight = px(BUTTON_HEIGHT_REF);
        int buttonGap = px(BUTTON_GAP_REF);
        int secondaryHeight = secondaryButton != null ? px(BUTTON_HEIGHT_REF) : 0;

        int exactW = View.MeasureSpec.makeMeasureSpec(px(CONTENT_WIDTH_REF), View.MeasureSpec.EXACTLY);
        int atMostW = View.MeasureSpec.makeMeasureSpec(px(CONTENT_WIDTH_REF), View.MeasureSpec.AT_MOST);
        int unspecH = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);

        headingView.measure(atMostW, unspecH);
        bodyView.measure(exactW, unspecH);
        int fixedTextHeight = headingView.getMeasuredHeight() + bodyView.getMeasuredHeight();
        if (noteView != null) {
            noteView.measure(exactW, unspecH);
            fixedTextHeight += noteView.getMeasuredHeight();
        }

        int maxContentHeight = px(FOOTER_TOP_REF - CHOICE_TOP_REF - FOOTER_GAP_MIN_REF);
        int noteSpace = noteView != null ? noteTop : 0;
        int buttonSpace = secondaryButton != null
                ? primaryTop + primaryHeight + buttonGap + secondaryHeight
                : primaryTop + primaryHeight;
        int overflow = fixedTextHeight + bodyTop + noteSpace + buttonSpace - maxContentHeight;

        if (overflow > 0) {
            int minPrimaryTop = px(PRIMARY_TOP_MIN_REF);
            int d = Math.min(overflow, Math.max(0, primaryTop - minPrimaryTop));
            primaryTop -= d;
            overflow -= d;
        }
        if (overflow > 0 && secondaryButton != null) {
            int compactH = px(BUTTON_HEIGHT_COMPACT_REF);
            int d = Math.min(overflow, Math.max(0, secondaryHeight - compactH));
            secondaryHeight -= d;
            overflow -= d;
        }
        if (overflow > 0) {
            int compactH = px(BUTTON_HEIGHT_COMPACT_REF);
            int d = Math.min(overflow, Math.max(0, primaryHeight - compactH));
            primaryHeight -= d;
            overflow -= d;
        }
        if (overflow > 0 && secondaryButton != null) {
            int minGap = px(BUTTON_GAP_MIN_REF);
            int d = Math.min(overflow, Math.max(0, buttonGap - minGap));
            buttonGap -= d;
            overflow -= d;
        }
        if (overflow > 0) {
            int minPrimaryTop = px(PRIMARY_TOP_TIGHT_MIN_REF);
            int d = Math.min(overflow, Math.max(0, primaryTop - minPrimaryTop));
            primaryTop -= d;
            overflow -= d;
        }
        if (overflow > 0) {
            int minBodyTop = px(BODY_TOP_MIN_REF);
            int d = Math.min(overflow, Math.max(0, bodyTop - minBodyTop));
            bodyTop -= d;
            overflow -= d;
        }
        if (overflow > 0 && noteView != null) {
            int minNoteTop = px(NOTE_TOP_MIN_REF);
            int d = Math.min(overflow, Math.max(0, noteTop - minNoteTop));
            noteTop -= d;
            overflow -= d;
        }
        if (overflow > 0 && secondaryButton != null) {
            int floorH = px(BUTTON_HEIGHT_FLOOR_REF);
            int d = Math.min(overflow, Math.max(0, secondaryHeight - floorH));
            secondaryHeight -= d;
            overflow -= d;
        }
        if (overflow > 0) {
            int floorH = px(BUTTON_HEIGHT_FLOOR_REF);
            int d = Math.min(overflow, Math.max(0, primaryHeight - floorH));
            primaryHeight -= d;
        }

        applyMarginsAndHeight(bodyView, bodyTop, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (noteView != null) {
            applyMarginsAndHeight(noteView, noteTop, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        applyMarginsAndHeight(primaryButton, primaryTop, primaryHeight);
        if (secondaryButton != null) {
            applyMarginsAndHeight(secondaryButton, buttonGap, secondaryHeight);
        }
    }

    private static void applyMarginsAndHeight(View view, int topMargin, int height) {
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) view.getLayoutParams();
        if (lp == null) {
            return;
        }
        if (lp.topMargin != topMargin || lp.height != height) {
            lp.topMargin = topMargin;
            lp.height = height;
            view.setLayoutParams(lp);
        }
    }

    private void wireVerticalFocus(List<View> items) {
        if (items == null || items.isEmpty()) {
            return;
        }
        int footerId = footerBackButton.getId();
        for (int i = 0; i < items.size(); i++) {
            View v = items.get(i);
            if (v.getId() == View.NO_ID) {
                v.setId(View.generateViewId());
            }
        }
        for (int i = 0; i < items.size(); i++) {
            View v = items.get(i);
            int upId = (i > 0) ? items.get(i - 1).getId() : v.getId();
            int downId = (i + 1 < items.size()) ? items.get(i + 1).getId() : footerId;
            v.setNextFocusUpId(upId);
            v.setNextFocusDownId(downId);
            v.setNextFocusLeftId(v.getId());
            v.setNextFocusRightId(v.getId());
        }
        footerBackButton.setNextFocusUpId(items.get(items.size() - 1).getId());
    }

    private void requestFocusSafely(View target, int seq) {
        if (target == null) {
            return;
        }
        if (target.requestFocus()) {
            hasCompletedInitialFocus = true;
        }
        target.post(() -> {
            if (seq != renderSeq || !target.isAttachedToWindow()) {
                return;
            }
            if (!target.isFocused() && stageLayout.findFocus() == null) {
                target.requestFocus();
            }
            if (target.isFocused()) {
                hasCompletedInitialFocus = true;
            }
        });
    }

    private int px(float ref) {
        return Math.round(ref * layoutScale);
    }

    private float pxF(float ref) {
        return ref * layoutScale;
    }
}
