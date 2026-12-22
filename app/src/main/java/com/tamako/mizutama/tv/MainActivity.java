package com.tamako.mizutama.tv;

import android.app.Activity;
import android.app.Dialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Paint;
import android.hardware.input.InputManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.tamako.mizutama.tv.ble.BleSupport;
import com.tamako.mizutama.tv.ble.NativeReconnectController;
import com.tamako.mizutama.tv.core.BleCandidate;
import com.tamako.mizutama.tv.core.CandidateRegistry;
import com.tamako.mizutama.tv.core.IssueReason;
import com.tamako.mizutama.tv.core.KeyCheckTracker;
import com.tamako.mizutama.tv.core.NativeReconnectState;
import com.tamako.mizutama.tv.core.NativeReconnectUiHelper;
import com.tamako.mizutama.tv.core.NativeReconnectUiHelper.KeyTargetMatchState;
import com.tamako.mizutama.tv.core.NativeReconnectUiHelper.ReconnectIssueReason;
import com.tamako.mizutama.tv.core.NativeReconnectUiHelper.ReconnectPendingAction;
import com.tamako.mizutama.tv.core.NativeReconnectUiHelper.StatusNotice;
import com.tamako.mizutama.tv.core.SetupScreen;
import com.tamako.mizutama.tv.core.SetupSessionState;
import com.tamako.mizutama.tv.ui.ArtworkView;
import com.tamako.mizutama.tv.ui.BrandIconView;
import com.tamako.mizutama.tv.ui.DesignTokens;
import com.tamako.mizutama.tv.ui.IconGlyphView;
import com.tamako.mizutama.tv.ui.KeyCircleView;
import com.tamako.mizutama.tv.ui.TvPillButton;
import com.tamako.mizutama.tv.update.TvUpdates;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Single-activity native Android/Google TV pairing setup app for Mizutama.
 *
 * Uses standard View/Canvas only with zero network, storage, accessibility
 * service, foreground service, or privileged API usage.
 */
public final class MainActivity extends Activity {
    private static final int REQ_SCAN_PERMISSIONS = 1001;
    private static final int REQ_RECONNECT_PERMISSIONS = 1002;
    private static final long SCAN_TIMEOUT_MS = 10_000L;
    private static final long BOND_TIMEOUT_MS = 60_000L;
    private static final int DEVICES_PER_PAGE = 3;

    private static final float CONTENT_LEFT_REF = 96f;
    private static final float CONTENT_WIDTH_REF = 551f;
    private static final float FOOTER_TOP_REF = 622f;
    private static final float FOOTER_HEIGHT_REF = 56f;
    private static final float INTRO_TOP_REF = 201f;
    private static final float CHOICE_TOP_REF = 166f;
    private static final float COMPACT_TOP_REF = 158f;
    private static final float LIST_TOP_REF = 145f;
    private static final float DEVICE_ROW_HEIGHT_REF = 66f;
    private static final float DEVICE_ROW_GAP_REF = 10f;
    private static final float BODY_LINE_HEIGHT_MULT = 1.55f;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final CandidateRegistry registry = new CandidateRegistry();
    private final Map<String, BluetoothDevice> sessionDevices = new HashMap<>();
    private final SetupSessionState session = new SetupSessionState();
    private final KeyCheckTracker keyTracker = new KeyCheckTracker();

    private BluetoothAdapter bluetoothAdapter;
    private InputManager inputManager;
    private NativeReconnectController reconnectController;
    private ScanCallback activeScanCallback;
    private BluetoothLeScanner activeScanner;
    private boolean bondReceiverRegistered = false;
    private boolean inputListenerRegistered = false;
    private boolean reconnectListenerRegistered = false;
    private boolean reconnectReconciledThisResume = false;
    private boolean activityStarted = false;
    private boolean needsRenderOnStart = false;
    private int lastDisplayedScanCount = -1;
    private NativeReconnectState.Status lastObservedReconnectStatus;
    private ReconnectPendingAction pendingReconnectAction = null;
    private long pendingReconnectToken = -1L;
    private List<NativeReconnectState.PairedDeviceInfo> reconnectDevices = new ArrayList<>();
    private String reconnectKeyUniqueName = null;
    private KeyTargetMatchState reconnectKeyMatchState = KeyTargetMatchState.UNVERIFIED_TARGET;

    private Runnable scanTimeoutRunnable;
    private Runnable bondTimeoutRunnable;
    private Runnable bondRecheckRunnable;

    private float layoutScale = 1f;
    private int chromeWidth = 0;
    private int chromeHeight = 0;
    private int renderSeq = 0;
    private boolean hasCompletedInitialFocus = false;
    private View currentDefaultFocus = null;
    private FrameLayout rootLayout;
    private ArtworkView artworkView;
    private FrameLayout stageLayout;
    private LinearLayout contentColumn;
    private TvPillButton footerBackButton;
    private TextView scanCountBodyView;
    private TextView keyStatusBodyView;
    private KeyCircleView leftKeyCircle;
    private KeyCircleView rightKeyCircle;
    private TvPillButton introReconnectButton;
    private TvPillButton introBondedButton;
    private TvPillButton doneReconnectButton;
    private TextView reconnectStatusNoteView;
    private TextView reconnectKeyStatusNoteView;
    private Dialog bondedDevicesDialog;

    private final NativeReconnectController.StatusListener reconnectStatusListener =
            ignored -> mainHandler.post(() -> {
                if (reconnectController == null) {
                    return;
                }
                // Always read the current controller state instead of trusting a delayed snapshot.
                handleReconnectStatusChanged(reconnectController.getStatus());
            });

    private final BroadcastReceiver bondReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || !BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(intent.getAction())) {
                return;
            }
            BluetoothDevice extraDevice = getDeviceExtra(intent);
            if (extraDevice == null) {
                return;
            }
            final String address;
            try {
                address = extraDevice.getAddress();
            } catch (SecurityException e) {
                return;
            }
            final int previousState = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, -1);
            final long currentGen = session.getBondGeneration();
            mainHandler.post(() -> {
                if (!session.isBondGenerationCurrent(currentGen)) {
                    return;
                }
                String targetAddr = session.getBondingAddress();
                String normAddr = BleCandidate.normalizeAddress(address);
                if (targetAddr == null || !targetAddr.equals(normAddr)) {
                    return;
                }
                if (!BleSupport.hasConnectPermission(MainActivity.this)) {
                    clearBondTimeout();
                    unregisterBondReceiver();
                    session.showIssue(IssueReason.PERMISSION_DENIED_CONNECT, SetupScreen.CONFIRM_PAIR, 0);
                    renderOrDefer();
                    return;
                }
                if (!BleSupport.isAdapterEnabled(bluetoothAdapter)) {
                    clearBondTimeout();
                    unregisterBondReceiver();
                    session.showIssue(IssueReason.BLUETOOTH_DISABLED, SetupScreen.CONFIRM_PAIR, 0);
                    renderOrDefer();
                    return;
                }
                BluetoothDevice sessionDevice = getSessionDevice(normAddr);
                if (sessionDevice == null) {
                    return;
                }
                int actualBondState = BleSupport.readBondState(MainActivity.this, sessionDevice);
                handleBondStateOnMain(currentGen, normAddr, actualBondState, previousState);
            });
        }
    };

    private final InputManager.InputDeviceListener inputDeviceListener = new InputManager.InputDeviceListener() {
        @Override
        public void onInputDeviceAdded(int deviceId) {
            mainHandler.post(() -> handleInputTopologyChanged());
        }

        @Override
        public void onInputDeviceRemoved(int deviceId) {
            mainHandler.post(() -> handleInputDeviceRemoved(deviceId));
        }

        @Override
        public void onInputDeviceChanged(int deviceId) {
            mainHandler.post(() -> handleInputTopologyChanged());
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            TvUpdates.onAppOpened(this);
        }
        bluetoothAdapter = BleSupport.getAdapter(this);
        Object im = getSystemService(Context.INPUT_SERVICE);
        if (im instanceof InputManager) {
            inputManager = (InputManager) im;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            reconnectController = NativeReconnectController.getInstance(this);
            lastObservedReconnectStatus = reconnectController.getStatus();
        }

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
                renderCurrentScreen(hadFocus || !hasCompletedInitialFocus);
            } else if (!hasCompletedInitialFocus && stageLayout.findFocus() == null && currentDefaultFocus != null) {
                requestFocusSafely(currentDefaultFocus, renderSeq);
            }
        });

        setContentView(rootLayout);
        renderCurrentScreen(true);
    }

    @Override
    protected void onStart() {
        super.onStart();
        activityStarted = true;
        artworkView.setHostActive(true);
        registerInputListenerIfNeeded();
        registerReconnectListenerIfNeeded();
        syncBondStateOnResume();
        if (session.getScreen() == SetupScreen.PAIR_NO_INPUT) {
            handleInputTopologyChanged();
        }
        if (needsRenderOnStart) {
            needsRenderOnStart = false;
            renderCurrentScreen(true);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        artworkView.setHostActive(true);
        syncBondStateOnResume();
        reconcileReconnectOnResumeIfEnabled();
        if (session.getScreen() == SetupScreen.PAIR_NO_INPUT) {
            handleInputTopologyChanged();
        } else if (session.getScreen() == SetupScreen.RECONNECT_KEY_TEST) {
            updateReconnectKeyTestIndicators();
        }
        artworkView.setRippleAnimating(session.shouldAnimateRipple());
    }

    @Override
    protected void onPause() {
        super.onPause();
        // Keep bond receiver alive while waiting for OS pairing dialog,
        // but stop animations immediately.
        reconnectReconciledThisResume = false;
        artworkView.setHostActive(false);
    }

    @Override
    protected void onStop() {
        activityStarted = false;
        dismissBondedDevicesDialog();
        artworkView.setHostActive(false);
        stopActiveScan();
        if (session.isScanning()) {
            session.stopScanManually();
            needsRenderOnStart = true;
        }
        unregisterInputListener();
        unregisterReconnectListener();
        if (!session.isBonding()) {
            unregisterBondReceiver();
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        dismissBondedDevicesDialog();
        stopActiveScan();
        clearBondTimeout();
        unregisterBondReceiver();
        unregisterInputListener();
        unregisterReconnectListener();
        sessionDevices.clear();
        reconnectDevices.clear();
        reconnectKeyUniqueName = null;
        reconnectKeyMatchState = KeyTargetMatchState.UNVERIFIED_TARGET;
        mainHandler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        if (session.isScanning()) {
            stopActiveScan();
        }
        if (session.isBonding()) {
            clearBondTimeout();
            unregisterBondReceiver();
        }
        if (session.getScreen() == SetupScreen.RECONNECT_KEY_TEST) {
            clearReconnectKeyTestState();
        }
        SetupScreen next = session.navigateBack();
        if (next == null) {
            finish();
            return;
        }
        renderCurrentScreen(true);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        SetupScreen current = session.getScreen();
        if (current == SetupScreen.RECONNECT_KEY_TEST && event != null) {
            KeyCheckTracker.InputEventSample sample = BleSupport.toSample(event);
            KeyCheckTracker.KeyCheckResult result = keyTracker.onStrictReconnectKeyEvent(sample);
            if (result != KeyCheckTracker.KeyCheckResult.IGNORED) {
                updateReconnectKeyTestIndicators();
                return true;
            }
        } else if ((current == SetupScreen.KEY_TEST || current == SetupScreen.PAIR_NO_INPUT) && event != null) {
            KeyCheckTracker.InputEventSample sample = BleSupport.toSample(event);
            KeyCheckTracker.KeyCheckResult result = keyTracker.onKeyEvent(sample);
            if (result != KeyCheckTracker.KeyCheckResult.IGNORED) {
                if (result == KeyCheckTracker.KeyCheckResult.BOTH_RECEIVED) {
                    session.showDone();
                    renderCurrentScreen(true);
                } else if (current == SetupScreen.PAIR_NO_INPUT) {
                    session.showKeyTest();
                    renderCurrentScreen(true);
                } else {
                    updateKeyTestIndicators();
                }
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_RECONNECT_PERMISSIONS) {
            handleReconnectPermissionResult();
            return;
        }
        if (requestCode != REQ_SCAN_PERMISSIONS) {
            return;
        }
        if (!activityStarted || isFinishing() || isDestroyed()) {
            return;
        }
        if (BleSupport.hasScanPermission(this) && BleSupport.hasConnectPermission(this)) {
            startSearchFlow();
            return;
        }

        boolean showRationale = false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            showRationale = shouldShowRequestPermissionRationale(android.Manifest.permission.BLUETOOTH_SCAN)
                    || shouldShowRequestPermissionRationale(android.Manifest.permission.BLUETOOTH_CONNECT);
        } else {
            showRationale = shouldShowRequestPermissionRationale(android.Manifest.permission.ACCESS_FINE_LOCATION);
        }

        if (!showRationale) {
            session.showIssue(IssueReason.PERMISSION_DENIED_PERMANENT, SetupScreen.INTRO, 0);
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (!BleSupport.hasScanPermission(this)) {
                session.showIssue(IssueReason.PERMISSION_DENIED_SCAN, SetupScreen.INTRO, 0);
            } else {
                session.showIssue(IssueReason.PERMISSION_DENIED_CONNECT, SetupScreen.INTRO, 0);
            }
        } else {
            session.showIssue(IssueReason.PERMISSION_DENIED_LOCATION, SetupScreen.INTRO, 0);
        }
        renderCurrentScreen(true);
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

        // Top-left brand mark + title (left=88, top=58).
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

        // Main left content column (left=96, width=551, clear of artwork wave).
        contentColumn = new LinearLayout(this);
        contentColumn.setOrientation(LinearLayout.VERTICAL);
        contentColumn.setGravity(Gravity.START);
        contentColumn.setClipChildren(false);
        contentColumn.setClipToPadding(false);

        FrameLayout.LayoutParams contentLp = new FrameLayout.LayoutParams(
                px(CONTENT_WIDTH_REF),
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        contentLp.leftMargin = Math.round(offsetX + CONTENT_LEFT_REF * layoutScale);
        contentLp.topMargin = Math.round(offsetY + INTRO_TOP_REF * layoutScale);
        stageLayout.addView(contentColumn, contentLp);

        // Bottom-left footer back/close control (fixed top=622, height=56).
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

    private void renderCurrentScreen(boolean requestInitialFocus) {
        if (contentColumn == null || footerBackButton == null) {
            return;
        }
        final int mySeq = ++renderSeq;
        contentColumn.removeAllViews();
        scanCountBodyView = null;
        keyStatusBodyView = null;
        leftKeyCircle = null;
        rightKeyCircle = null;
        introReconnectButton = null;
        introBondedButton = null;
        doneReconnectButton = null;
        reconnectStatusNoteView = null;
        reconnectKeyStatusNoteView = null;
        currentDefaultFocus = null;

        SetupScreen screen = session.getScreen();
        float topRef = resolveContentTopRef(screen);
        FrameLayout.LayoutParams contentLp = (FrameLayout.LayoutParams) contentColumn.getLayoutParams();
        float offsetY = (chromeHeight - DesignTokens.REF_HEIGHT * layoutScale) * 0.5f;
        contentLp.topMargin = Math.round(offsetY + topRef * layoutScale);
        contentColumn.setLayoutParams(contentLp);

        footerBackButton.setText(getString(screen == SetupScreen.INTRO ? R.string.foot_close : R.string.foot_back));
        footerBackButton.setContentDescription(footerBackButton.getText());
        footerBackButton.setNextFocusUpId(footerBackButton.getId());
        footerBackButton.setNextFocusDownId(footerBackButton.getId());
        footerBackButton.setNextFocusLeftId(footerBackButton.getId());
        footerBackButton.setNextFocusRightId(footerBackButton.getId());
        artworkView.setRippleAnimating(session.shouldAnimateRipple());

        View focusTarget = null;
        String announceTitle = null;

        switch (screen) {
            case INTRO:
                announceTitle = getString(R.string.intro_title);
                focusTarget = buildIntro();
                break;
            case SCANNING:
                announceTitle = getString(R.string.scan_title);
                focusTarget = buildScanning();
                break;
            case PICK_PRIMARY:
                announceTitle = getString(R.string.pick_title);
                focusTarget = buildPickPrimary();
                break;
            case PICK_OTHER:
                announceTitle = getString(R.string.other_title);
                focusTarget = buildPickOther();
                break;
            case CONFIRM_PAIR:
                announceTitle = getString(R.string.confirm_title);
                focusTarget = buildConfirmPair();
                break;
            case PAIRING:
                announceTitle = getString(R.string.pairing_title);
                focusTarget = buildPairing();
                break;
            case PAIR_NO_INPUT:
                announceTitle = getString(R.string.no_input_title);
                focusTarget = buildPairNoInput();
                break;
            case KEY_TEST:
                announceTitle = getString(R.string.test_title);
                focusTarget = buildKeyTest();
                break;
            case DONE:
                announceTitle = getString(R.string.done_title);
                focusTarget = buildDone();
                break;
            case ISSUE:
                announceTitle = resolveIssueTitle(session.getIssueReason());
                focusTarget = buildIssue();
                break;
            case RECONNECT_PICK:
                announceTitle = getString(R.string.reconnect_pick_title);
                focusTarget = buildReconnectPick();
                break;
            case RECONNECT_CONFIRM:
                announceTitle = getString(R.string.reconnect_confirm_title);
                focusTarget = buildReconnectConfirm();
                break;
            case RECONNECT_ON:
                announceTitle = getString(R.string.reconnect_on_title);
                focusTarget = buildReconnectOn();
                break;
            case RECONNECT_KEY_TEST:
                announceTitle = getString(R.string.reconnect_key_title);
                focusTarget = buildReconnectKeyTest();
                break;
            case RECONNECT_OFF:
                announceTitle = getString(R.string.reconnect_off_title);
                focusTarget = buildReconnectOff();
                break;
            case RECONNECT_ISSUE:
                announceTitle = resolveReconnectIssueTitle(session.getReconnectIssueReason());
                focusTarget = buildReconnectIssue();
                break;
        }

        currentDefaultFocus = focusTarget;
        if (requestInitialFocus && focusTarget != null) {
            requestFocusSafely(focusTarget, mySeq);
        }
        if (requestInitialFocus && announceTitle != null) {
            contentColumn.announceForAccessibility(announceTitle);
        }
    }

    private float resolveContentTopRef(SetupScreen screen) {
        switch (screen) {
            case PICK_PRIMARY:
            case PICK_OTHER:
            case RECONNECT_PICK:
                return LIST_TOP_REF;
            case RECONNECT_CONFIRM:
            case RECONNECT_ON:
            case RECONNECT_OFF:
                return CHOICE_TOP_REF;
            case CONFIRM_PAIR:
            case PAIR_NO_INPUT:
            case KEY_TEST:
            case ISSUE:
            case RECONNECT_KEY_TEST:
            case RECONNECT_ISSUE:
                return COMPACT_TOP_REF;
            case INTRO:
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    return TvUpdates.available() ? COMPACT_TOP_REF : CHOICE_TOP_REF;
                }
                return INTRO_TOP_REF;
            case SCANNING:
            case PAIRING:
            case DONE:
            default:
                return INTRO_TOP_REF;
        }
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
        }
        footerBackButton.setNextFocusUpId(items.get(items.size() - 1).getId());
    }

    private View buildIntro() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            addHeading(getString(R.string.intro_title), 60f);
            addBody(getString(R.string.intro_body), 28f, 22f);
            TvPillButton startBtn = addPillButton(
                    getString(R.string.intro_action),
                    null,
                    true,
                    false,
                    IconGlyphView.Glyph.SEARCH,
                    false,
                    320f,
                    80f,
                    42f,
                    this::startSearchFlow
            );
            wireVerticalFocus(java.util.Collections.singletonList(startBtn));
            return startBtn;
        }

        // Dedicated vertical action slot on API 31+ (search, reconnect assist, paired devices, optional auto-update).
        boolean showAutoUpdate = TvUpdates.available();
        addHeading(getString(R.string.intro_title), showAutoUpdate ? 56f : 60f);
        addBody(getString(R.string.intro_body), showAutoUpdate ? 25f : 26f, showAutoUpdate ? 12f : 18f);

        float secHeight = showAutoUpdate ? 46f : 50f;
        float secGap = showAutoUpdate ? 6f : 8f;
        float secLabelSize = showAutoUpdate ? 22f : 23f;

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.VERTICAL);
        actions.setGravity(Gravity.START);
        actions.setClipChildren(false);
        actions.setClipToPadding(false);
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        alp.topMargin = px(showAutoUpdate ? 16f : 22f);
        contentColumn.addView(actions, alp);

        TvPillButton startBtn = new TvPillButton(
                this,
                layoutScale,
                true,
                false,
                IconGlyphView.Glyph.SEARCH,
                false,
                27f
        );
        startBtn.setText(getString(R.string.intro_action));
        startBtn.setContentDescription(getString(R.string.intro_action));
        startBtn.setMinimumWidth(px(320f));
        startBtn.setMaxLabelWidth(px(CONTENT_WIDTH_REF - 76f - 46f));
        startBtn.setOnAction(this::startSearchFlow);
        actions.addView(startBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                px(showAutoUpdate ? 68f : 74f)
        ));

        introReconnectButton = new TvPillButton(
                this,
                layoutScale,
                false,
                true,
                null,
                false,
                secLabelSize
        );
        String assistLabel = resolveReconnectEntryButtonLabel();
        introReconnectButton.setText(assistLabel);
        introReconnectButton.setContentDescription(assistLabel);
        introReconnectButton.setMaxLabelWidth(px(CONTENT_WIDTH_REF - 48f));
        introReconnectButton.setOnAction(() -> openReconnectSettingsFlow(SetupScreen.INTRO));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                px(secHeight)
        );
        rlp.topMargin = px(secGap);
        actions.addView(introReconnectButton, rlp);

        introBondedButton = new TvPillButton(
                this,
                layoutScale,
                false,
                true,
                null,
                false,
                secLabelSize
        );
        String bondedLabel = getString(R.string.intro_paired_devices);
        introBondedButton.setText(bondedLabel);
        introBondedButton.setContentDescription(bondedLabel);
        introBondedButton.setMaxLabelWidth(px(CONTENT_WIDTH_REF - 48f));
        introBondedButton.setOnAction(this::openBondedDevicesDialog);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                px(secHeight)
        );
        blp.topMargin = px(secGap);
        actions.addView(introBondedButton, blp);

        List<View> focusOrder = new ArrayList<>();
        focusOrder.add(startBtn);
        focusOrder.add(introReconnectButton);
        focusOrder.add(introBondedButton);
        if (showAutoUpdate) {
            TvPillButton introUpdateButton = new TvPillButton(
                    this,
                    layoutScale,
                    false,
                    true,
                    null,
                    false,
                    secLabelSize
            );
            String updateLabel = getString(R.string.intro_auto_update);
            introUpdateButton.setText(updateLabel);
            introUpdateButton.setContentDescription(updateLabel);
            introUpdateButton.setMaxLabelWidth(px(CONTENT_WIDTH_REF - 48f));
            introUpdateButton.setOnAction(() -> TvUpdates.open(this));
            LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    px(secHeight)
            );
            ulp.topMargin = px(secGap);
            actions.addView(introUpdateButton, ulp);
            focusOrder.add(introUpdateButton);
        }
        wireVerticalFocus(focusOrder);
        return startBtn;
    }

    private void openBondedDevicesDialog() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S
                || isFinishing()
                || isDestroyed()
                || (bondedDevicesDialog != null && bondedDevicesDialog.isShowing())) {
            return;
        }
        NativeReconnectState.Status status = lastObservedReconnectStatus;
        boolean assistEnabled = status != null && status.isEnabled();
        String assistTargetAddress = assistEnabled ? status.getTargetAddress() : null;
        final Dialog[] createdRef = new Dialog[1];
        Dialog shown = com.tamako.mizutama.tv.ui.BondedDevicesDialog.show(
                this,
                assistEnabled,
                assistTargetAddress,
                () -> {
                    if (createdRef[0] == null || bondedDevicesDialog != createdRef[0]) {
                        return;
                    }
                    bondedDevicesDialog = null;
                    if (activityStarted
                            && !isFinishing()
                            && !isDestroyed()
                            && session.getScreen() == SetupScreen.INTRO
                            && introBondedButton != null
                            && introBondedButton.isAttachedToWindow()) {
                        introBondedButton.requestFocus();
                    }
                }
        );
        createdRef[0] = shown;
        bondedDevicesDialog = shown;
    }

    private void dismissBondedDevicesDialog() {
        if (bondedDevicesDialog != null) {
            Dialog dialog = bondedDevicesDialog;
            bondedDevicesDialog = null;
            try {
                if (dialog.isShowing()) {
                    dialog.dismiss();
                }
            } catch (RuntimeException e) {
                // Ignore if window is already detached.
            }
        }
    }

    private View buildScanning() {
        addHeading(getString(R.string.scan_title), 60f);
        lastDisplayedScanCount = registry.count();
        scanCountBodyView = addBody(getString(R.string.scan_body, lastDisplayedScanCount), 28f, 22f);

        TvPillButton stopBtn = addPillButton(
                getString(R.string.scan_stop),
                null,
                true,
                false,
                null,
                false,
                320f,
                80f,
                40f,
                () -> {
                    stopActiveScan();
                    session.stopScanManually(!registry.isEmpty());
                    renderCurrentScreen(true);
                }
        );
        wireVerticalFocus(java.util.Collections.singletonList(stopBtn));
        return stopBtn;
    }

    private View buildPickPrimary() {
        addHeading(getString(R.string.pick_title), 56f);
        List<BleCandidate> primary = registry.getPrimaryCandidates();
        if (primary.isEmpty()) {
            addBody(getString(R.string.pick_no_primary), 24f, 12f);
        } else {
            addBody(getString(R.string.pick_body), 24f, 12f);
        }

        List<View> focusOrder = new ArrayList<>();
        if (!primary.isEmpty()) {
            TvPillButton row = addCandidateButton(primary.get(0), SetupScreen.PICK_PRIMARY, 72f, 20f);
            focusOrder.add(row);
        }

        TvPillButton otherBtn = addTextAction(
                getString(R.string.pick_all_devices, registry.count()),
                primary.isEmpty() ? 20f : 14f,
                () -> {
                    session.setOtherPageIndex(0);
                    session.showPickOther();
                    renderCurrentScreen(true);
                }
        );
        focusOrder.add(otherBtn);

        TvPillButton rescanBtn = addTextAction(
                getString(R.string.pick_rescan),
                6f,
                this::startSearchFlow
        );
        focusOrder.add(rescanBtn);
        wireVerticalFocus(focusOrder);
        return focusOrder.get(0);
    }

    private View buildPickOther() {
        List<BleCandidate> all = registry.getAllSorted();
        int total = all.size();
        int totalPages = Math.max(1, (total + DEVICES_PER_PAGE - 1) / DEVICES_PER_PAGE);
        int page = Math.max(0, Math.min(session.getOtherPageIndex(), totalPages - 1));
        session.setOtherPageIndex(page);

        addHeading(getString(R.string.other_title), 54f);
        if (total == 0) {
            addBody(getString(R.string.other_empty), 24f, 10f);
            TvPillButton rescanBtn = addTextAction(getString(R.string.pick_rescan), 20f, this::startSearchFlow);
            wireVerticalFocus(java.util.Collections.singletonList(rescanBtn));
            return rescanBtn;
        }

        addBody(getString(R.string.other_body, page + 1, totalPages, total), 23f, 8f);

        List<View> rowViews = new ArrayList<>();
        int start = page * DEVICES_PER_PAGE;
        int end = Math.min(total, start + DEVICES_PER_PAGE);
        for (int i = start; i < end; i++) {
            TvPillButton row = addCandidateButton(
                    all.get(i),
                    SetupScreen.PICK_OTHER,
                    DEVICE_ROW_HEIGHT_REF,
                    i == start ? 16f : DEVICE_ROW_GAP_REF
            );
            row.setId(View.generateViewId());
            rowViews.add(row);
        }

        List<TvPillButton> pagerButtons = new ArrayList<>();
        if (totalPages > 1) {
            LinearLayout pagerRow = new LinearLayout(this);
            pagerRow.setOrientation(LinearLayout.HORIZONTAL);
            pagerRow.setClipChildren(false);
            pagerRow.setClipToPadding(false);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            );
            rlp.topMargin = px(14f);
            contentColumn.addView(pagerRow, rlp);

            if (page > 0) {
                TvPillButton prevBtn = new TvPillButton(this, layoutScale, true, true, null, false, 22f);
                prevBtn.setId(View.generateViewId());
                prevBtn.setText(getString(R.string.other_prev));
                prevBtn.setContentDescription(getString(R.string.other_prev));
                prevBtn.setMaxLabelWidth(px(230f));
                prevBtn.setOnAction(() -> {
                    session.setOtherPageIndex(page - 1);
                    renderCurrentScreen(true);
                });
                LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        px(52f)
                );
                if (page + 1 < totalPages) {
                    plp.rightMargin = px(16f);
                }
                pagerRow.addView(prevBtn, plp);
                pagerButtons.add(prevBtn);
            }
            if (page + 1 < totalPages) {
                TvPillButton nextBtn = new TvPillButton(this, layoutScale, true, true, null, false, 22f);
                nextBtn.setId(View.generateViewId());
                nextBtn.setText(getString(R.string.other_next));
                nextBtn.setContentDescription(getString(R.string.other_next));
                nextBtn.setMaxLabelWidth(px(230f));
                nextBtn.setOnAction(() -> {
                    session.setOtherPageIndex(page + 1);
                    renderCurrentScreen(true);
                });
                pagerRow.addView(nextBtn, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        px(52f)
                ));
                pagerButtons.add(nextBtn);
            }
        }

        int footerId = footerBackButton.getId();
        for (int i = 0; i < rowViews.size(); i++) {
            View row = rowViews.get(i);
            row.setNextFocusUpId(i > 0 ? rowViews.get(i - 1).getId() : row.getId());
            if (i + 1 < rowViews.size()) {
                row.setNextFocusDownId(rowViews.get(i + 1).getId());
            } else {
                row.setNextFocusDownId(!pagerButtons.isEmpty() ? pagerButtons.get(0).getId() : footerId);
            }
        }
        if (!pagerButtons.isEmpty()) {
            int lastRowId = rowViews.get(rowViews.size() - 1).getId();
            for (TvPillButton pb : pagerButtons) {
                pb.setNextFocusUpId(lastRowId);
                pb.setNextFocusDownId(footerId);
            }
            if (pagerButtons.size() == 2) {
                int prevId = pagerButtons.get(0).getId();
                int nextId = pagerButtons.get(1).getId();
                pagerButtons.get(0).setNextFocusLeftId(prevId);
                pagerButtons.get(0).setNextFocusRightId(nextId);
                pagerButtons.get(1).setNextFocusLeftId(prevId);
                pagerButtons.get(1).setNextFocusRightId(nextId);
            } else {
                int onlyId = pagerButtons.get(0).getId();
                pagerButtons.get(0).setNextFocusLeftId(onlyId);
                pagerButtons.get(0).setNextFocusRightId(onlyId);
            }
            footerBackButton.setNextFocusUpId(pagerButtons.get(0).getId());
        } else {
            footerBackButton.setNextFocusUpId(rowViews.get(rowViews.size() - 1).getId());
        }

        return rowViews.get(0);
    }

    private View buildConfirmPair() {
        BleCandidate candidate = registry.findByAddress(session.getSelectedAddress());
        BluetoothDevice device = candidate != null ? getSessionDevice(candidate.getAddress()) : null;
        if (candidate == null || device == null) {
            session.showIssue(IssueReason.INVALID_DEVICE, SetupScreen.PICK_PRIMARY, 0);
            return buildIssue();
        }
        final long confirmGeneration = session.getBondGeneration();
        boolean alreadyBonded = BleSupport.readBondState(this, device) == BluetoothDevice.BOND_BONDED;
        if (alreadyBonded != candidate.isBonded()) {
            registry.updateBonded(candidate.getAddress(), alreadyBonded);
        }
        boolean unconnectable = !alreadyBonded && !candidate.canStartNewPairing();

        String nameLabel = formatDisplayName(candidate);
        String idLabel = getString(R.string.device_tag_id, candidate.getShortIdentifier());
        String nameSource = candidate.isAdvertisedName()
                ? getString(R.string.device_name_advertised)
                : (candidate.hasAnyName()
                ? getString(R.string.device_name_cached)
                : getString(R.string.device_name_none));
        String hidInfo = candidate.hasHidService()
                ? getString(R.string.device_hid_yes)
                : getString(R.string.device_hid_no);
        String sep = getString(R.string.confirm_meta_sep);
        StringBuilder detailBuilder = new StringBuilder();
        detailBuilder.append(sep).append(nameSource).append(sep).append(hidInfo);
        if (candidate.getRssi() != 0) {
            detailBuilder.append(sep).append(getString(R.string.device_rssi, candidate.getRssi()));
        }

        addHeading(getString(R.string.confirm_title), 56f);
        int bodyRes = unconnectable
                ? R.string.confirm_body_unconnectable
                : (alreadyBonded ? R.string.confirm_body_bonded : R.string.confirm_body);
        addBody(getString(bodyRes), 24f, 12f);

        // Dedicated single-line ellipsizable device name view so long names never break layout.
        TextView nameView = new TextView(this);
        nameView.setText(nameLabel);
        nameView.setContentDescription(nameLabel);
        nameView.setTypeface(DesignTokens.zenBlack(this));
        nameView.setTextColor(DesignTokens.CREAM);
        nameView.setTextSize(TypedValue.COMPLEX_UNIT_PX, pxF(28f));
        nameView.setIncludeFontPadding(false);
        nameView.setSingleLine(true);
        nameView.setMaxLines(1);
        nameView.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        nlp.topMargin = px(20f);
        contentColumn.addView(nameView, nlp);

        // Dedicated fixed short identifier + ellipsizable metadata on a separate row.
        LinearLayout metaRow = new LinearLayout(this);
        metaRow.setOrientation(LinearLayout.HORIZONTAL);
        metaRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        mlp.topMargin = px(6f);
        contentColumn.addView(metaRow, mlp);

        TextView idView = new TextView(this);
        idView.setText(idLabel);
        idView.setTypeface(DesignTokens.zenBlack(this));
        idView.setTextColor(DesignTokens.CREAM);
        idView.setTextSize(TypedValue.COMPLEX_UNIT_PX, pxF(20f));
        idView.setIncludeFontPadding(false);
        idView.setSingleLine(true);
        idView.setMaxLines(1);
        metaRow.addView(idView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        TextView detailView = new TextView(this);
        detailView.setText(detailBuilder.toString());
        detailView.setTypeface(DesignTokens.zenBlack(this));
        detailView.setTextColor(DesignTokens.SUB_TEXT);
        detailView.setTextSize(TypedValue.COMPLEX_UNIT_PX, pxF(20f));
        detailView.setIncludeFontPadding(false);
        detailView.setSingleLine(true);
        detailView.setMaxLines(1);
        detailView.setEllipsize(TextUtils.TruncateAt.END);
        metaRow.addView(detailView, new LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f
        ));

        String actionText = unconnectable
                ? getString(R.string.issue_action_search_again)
                : (alreadyBonded
                ? getString(R.string.confirm_action_check)
                : getString(R.string.confirm_action));

        TvPillButton primary = addPillButton(
                actionText,
                null,
                true,
                false,
                null,
                false,
                340f,
                76f,
                26f,
                () -> {
                    if (!session.isCurrentPairConfirmation(confirmGeneration, candidate.getAddress())) {
                        return;
                    }
                    if (unconnectable) {
                        startSearchFlow();
                    } else if (alreadyBonded) {
                        enterKeyTestForAlreadyBonded(candidate);
                    } else {
                        startPairingFlow(candidate.getAddress());
                    }
                }
        );
        primary.setContentDescription((unconnectable || alreadyBonded)
                ? actionText + ", " + nameLabel + ", " + idLabel
                : getString(R.string.confirm_action_a11y, nameLabel, idLabel));
        wireVerticalFocus(java.util.Collections.singletonList(primary));
        return primary;
    }

    private View buildPairing() {
        addHeading(getString(R.string.pairing_title), 60f);
        addBody(getString(R.string.pairing_body), 28f, 22f);

        TvPillButton cancelBtn = addPillButton(
                getString(R.string.pairing_cancel),
                null,
                true,
                false,
                null,
                false,
                320f,
                80f,
                40f,
                () -> {
                    clearBondTimeout();
                    unregisterBondReceiver();
                    session.cancelBondWait();
                    session.selectCandidate(session.getSelectedAddress(), false, session.getListOriginScreen());
                    renderCurrentScreen(true);
                }
        );
        wireVerticalFocus(java.util.Collections.singletonList(cancelBtn));
        return cancelBtn;
    }

    private View buildPairNoInput() {
        addHeading(getString(R.string.no_input_title), 56f);
        addBody(getString(R.string.no_input_body), 24f, 16f);

        TvPillButton finishBtn = addPillButton(
                getString(R.string.no_input_finish),
                null,
                true,
                false,
                null,
                false,
                340f,
                76f,
                30f,
                this::finish
        );
        TvPillButton keyTestBtn = addTextAction(getString(R.string.no_input_key_test), 14f, () -> {
            session.showKeyTest();
            renderCurrentScreen(true);
        });
        List<View> focusOrder = new ArrayList<>();
        focusOrder.add(finishBtn);
        focusOrder.add(keyTestBtn);
        wireVerticalFocus(focusOrder);
        return finishBtn;
    }

    private View buildKeyTest() {
        addHeading(getString(R.string.test_title), 56f);
        keyStatusBodyView = addBody(resolveKeyTestBody(), 24f, 14f);

        LinearLayout circlesRow = new LinearLayout(this);
        circlesRow.setOrientation(LinearLayout.HORIZONTAL);
        circlesRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        clp.topMargin = px(26f);
        contentColumn.addView(circlesRow, clp);

        int circleSize = px(86f);
        leftKeyCircle = new KeyCircleView(this, true);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(circleSize, circleSize);
        llp.rightMargin = px(16f);
        circlesRow.addView(leftKeyCircle, llp);

        rightKeyCircle = new KeyCircleView(this, false);
        circlesRow.addView(rightKeyCircle, new LinearLayout.LayoutParams(circleSize, circleSize));

        updateKeyTestIndicators();

        TvPillButton finishBtn = addTextAction(
                getString(R.string.test_finish_home),
                22f,
                this::finish
        );
        wireVerticalFocus(java.util.Collections.singletonList(finishBtn));
        return finishBtn;
    }

    private View buildDone() {
        addHeading(getString(R.string.done_title), 60f);
        addBody(getString(R.string.done_body), 28f, 22f);

        boolean showReconnectEntry = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S;
        TvPillButton doneBtn = addPillButton(
                getString(R.string.done_action),
                null,
                true,
                false,
                null,
                false,
                320f,
                78f,
                showReconnectEntry ? 32f : 40f,
                this::finish
        );
        List<View> focusOrder = new ArrayList<>();
        focusOrder.add(doneBtn);
        if (showReconnectEntry) {
            doneReconnectButton = addTextAction(
                    resolveReconnectEntryButtonLabel(),
                    12f,
                    () -> openReconnectSettingsFlow(SetupScreen.DONE)
            );
            focusOrder.add(doneReconnectButton);
        }
        wireVerticalFocus(focusOrder);
        return doneBtn;
    }

    private View buildIssue() {
        IssueReason reason = session.getIssueReason();
        addHeading(resolveIssueTitle(reason), 56f);
        addBody(resolveIssueBody(reason), 24f, 16f);

        List<View> focusOrder = new ArrayList<>();
        if (needsSettingsAction(reason)) {
            TvPillButton settingsBtn = addPillButton(
                    getString(R.string.issue_action_settings),
                    null,
                    true,
                    false,
                    null,
                    false,
                    320f,
                    74f,
                    26f,
                    () -> openSettingsForIssue(reason)
            );
            focusOrder.add(settingsBtn);
            TvPillButton retryBtn = addTextAction(
                    getString(R.string.issue_action_retry),
                    14f,
                    () -> retryFromIssue(reason)
            );
            focusOrder.add(retryBtn);
        } else {
            String retryLabel = (reason == IssueReason.NO_DEVICES_FOUND || reason == IssueReason.INVALID_DEVICE)
                    ? getString(R.string.issue_action_search_again)
                    : getString(R.string.issue_action_retry);
            TvPillButton retryBtn = addPillButton(
                    retryLabel,
                    null,
                    true,
                    false,
                    null,
                    false,
                    320f,
                    74f,
                    26f,
                    () -> retryFromIssue(reason)
            );
            focusOrder.add(retryBtn);
        }

        wireVerticalFocus(focusOrder);
        return focusOrder.get(0);
    }

    private TvPillButton addCandidateButton(
            BleCandidate candidate,
            SetupScreen origin,
            float heightRef,
            float topMarginRef
    ) {
        String name = formatDisplayName(candidate);
        String badge = buildCandidateBadge(candidate);
        String a11y = getString(
                R.string.device_a11y,
                name,
                candidate.hasHidService() ? getString(R.string.device_hid_yes) : getString(R.string.device_hid_no),
                getString(R.string.device_rssi, candidate.getRssi())
        );

        TvPillButton row = addPillButton(
                name,
                badge,
                true,
                false,
                IconGlyphView.Glyph.MOBILE,
                true,
                CONTENT_WIDTH_REF,
                heightRef,
                topMarginRef,
                () -> {
                    BluetoothDevice dev = getSessionDevice(candidate.getAddress());
                    if (dev == null) {
                        session.showIssue(IssueReason.INVALID_DEVICE, origin, 0);
                        renderCurrentScreen(true);
                        return;
                    }
                    boolean bonded = BleSupport.readBondState(this, dev) == BluetoothDevice.BOND_BONDED;
                    registry.updateBonded(candidate.getAddress(), bonded);
                    session.selectCandidate(candidate.getAddress(), bonded, origin);
                    renderCurrentScreen(true);
                }
        );
        row.setContentDescription(a11y);
        return row;
    }

    private String formatDisplayName(BleCandidate candidate) {
        String display = BleCandidate.normalizeName(candidate.getDisplayName());
        return display != null ? display : getString(R.string.device_unnamed);
    }

    private String buildCandidateBadge(BleCandidate candidate) {
        List<String> parts = new ArrayList<>();
        if (registry.hasDuplicateDisplayName(candidate) || !candidate.hasAnyName()) {
            parts.add(candidate.getShortIdentifier());
        }
        if (candidate.hasHidService()) {
            parts.add(getString(R.string.device_tag_hid));
        }
        if (candidate.isBonded()) {
            parts.add(getString(R.string.device_tag_paired));
        } else if (!candidate.canStartNewPairing()) {
            parts.add(getString(R.string.device_tag_unconnectable));
        }
        if (parts.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) {
                sb.append(" · ");
            }
            sb.append(parts.get(i));
        }
        return sb.toString();
    }

    private void addHeading(String text, float sizeRef) {
        TextView h = new TextView(this);
        h.setText(text);
        h.setTypeface(DesignTokens.dela(this));
        h.setTextColor(DesignTokens.CREAM);
        h.setLetterSpacing(0.022f);
        h.setIncludeFontPadding(false);
        h.setSingleLine(true);
        h.setMaxLines(1);
        h.setLineSpacing(0f, 1.0f);

        float sizePx = pxF(sizeRef);
        h.setTextSize(TypedValue.COMPLEX_UNIT_PX, sizePx);
        float maxWidth = pxF(CONTENT_WIDTH_REF) * 0.98f;
        float measured = h.getPaint().measureText(text);
        if (measured > maxWidth && measured > 0f) {
            float fitted = Math.max(pxF(34f), sizePx * (maxWidth / measured));
            h.setTextSize(TypedValue.COMPLEX_UNIT_PX, fitted);
        }

        contentColumn.addView(h, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));
    }

    private TextView addBody(String text, float sizeRef, float topMarginRef) {
        return addBody(text, sizeRef, topMarginRef, BODY_LINE_HEIGHT_MULT);
    }

    private TextView addBody(String text, float sizeRef, float topMarginRef, float lineHeightMult) {
        TextView p = new TextView(this);
        p.setText(text);
        p.setTypeface(DesignTokens.zenBlack(this));
        p.setTextColor(DesignTokens.CREAM);
        float sizePx = pxF(sizeRef);
        p.setTextSize(TypedValue.COMPLEX_UNIT_PX, sizePx);
        p.setIncludeFontPadding(false);

        Paint.FontMetrics fm = p.getPaint().getFontMetrics();
        float fontLineHeight = fm.descent - fm.ascent + fm.leading;
        float targetLineHeight = sizePx * lineHeightMult;
        p.setLineSpacing(Math.max(0f, targetLineHeight - fontLineHeight), 1.0f);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lp.topMargin = px(topMarginRef);
        contentColumn.addView(p, lp);
        return p;
    }

    private TvPillButton addPillButton(
            String text,
            String badge,
            boolean primary,
            boolean compact,
            IconGlyphView.Glyph glyph,
            boolean showChevron,
            float widthRef,
            float heightRef,
            float topMarginRef,
            Runnable action
    ) {
        float labelSize = showChevron ? 24f : (compact ? 22f : 27f);
        TvPillButton btn = new TvPillButton(this, layoutScale, primary, compact, glyph, showChevron, labelSize);
        btn.setText(text);
        btn.setBadgeText(badge);
        btn.setContentDescription(badge == null ? text : text + ", " + badge);
        btn.setOnAction(action);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                showChevron ? px(widthRef) : ViewGroup.LayoutParams.WRAP_CONTENT,
                px(heightRef)
        );
        if (!showChevron) {
            btn.setMinimumWidth(px(widthRef));
            float chromePadding = compact ? 48f : 76f;
            float iconReserve = glyph != null ? 46f : 0f;
            btn.setMaxLabelWidth(px(CONTENT_WIDTH_REF - chromePadding - iconReserve));
            lp.width = ViewGroup.LayoutParams.WRAP_CONTENT;
        }
        lp.topMargin = px(topMarginRef);
        contentColumn.addView(btn, lp);
        return btn;
    }

    private TvPillButton addTextAction(String text, float topMarginRef, Runnable action) {
        TvPillButton btn = new TvPillButton(this, layoutScale, false, true, null, false, 22f);
        btn.setText(text);
        btn.setContentDescription(text);
        btn.setMaxLabelWidth(px(CONTENT_WIDTH_REF - 48f));
        btn.setOnAction(action);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                px(52f)
        );
        lp.topMargin = px(topMarginRef);
        contentColumn.addView(btn, lp);
        return btn;
    }

    private void startSearchFlow() {
        stopActiveScan();
        if (!BleSupport.hasBleFeature(this) || bluetoothAdapter == null) {
            session.showIssue(IssueReason.UNSUPPORTED_BLE, SetupScreen.INTRO, 0);
            renderCurrentScreen(true);
            return;
        }
        if (!BleSupport.hasScanPermission(this) || !BleSupport.hasConnectPermission(this)) {
            requestPermissions(BleSupport.requiredScanPermissions(), REQ_SCAN_PERMISSIONS);
            return;
        }
        if (!BleSupport.isAdapterEnabled(bluetoothAdapter)) {
            session.showIssue(IssueReason.BLUETOOTH_DISABLED, SetupScreen.INTRO, 0);
            renderCurrentScreen(true);
            return;
        }
        if (!BleSupport.isLocationEnabled(this)) {
            session.showIssue(IssueReason.LOCATION_DISABLED, SetupScreen.INTRO, 0);
            renderCurrentScreen(true);
            return;
        }

        BluetoothLeScanner scanner;
        try {
            scanner = bluetoothAdapter.getBluetoothLeScanner();
        } catch (SecurityException | IllegalStateException e) {
            scanner = null;
        }
        if (scanner == null) {
            session.showIssue(IssueReason.ADAPTER_STOPPED, SetupScreen.INTRO, 0);
            renderCurrentScreen(true);
            return;
        }

        registry.clear();
        sessionDevices.clear();
        lastDisplayedScanCount = 0;
        final long generation = session.beginScan();
        renderCurrentScreen(true);

        final ScanCallback callback = new ScanCallback() {
            @Override
            public void onScanResult(int callbackType, ScanResult result) {
                if (result == null) {
                    return;
                }
                mainHandler.post(() -> handleScanResult(generation, result));
            }

            @Override
            public void onBatchScanResults(List<ScanResult> results) {
                if (results == null) {
                    return;
                }
                mainHandler.post(() -> {
                    for (ScanResult r : results) {
                        handleScanResult(generation, r);
                    }
                });
            }

            @Override
            public void onScanFailed(int errorCode) {
                mainHandler.post(() -> {
                    if (!session.isScanGenerationCurrent(generation)) {
                        return;
                    }
                    stopActiveScan();
                    if (!showScanEnvironmentIssueIfNeeded()) {
                        session.showIssue(IssueReason.SCAN_FAILED, SetupScreen.INTRO, errorCode);
                    }
                    renderOrDefer();
                });
            }
        };

        activeScanner = scanner;
        activeScanCallback = callback;

        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build();

        try {
            scanner.startScan(null, settings, callback);
        } catch (SecurityException e) {
            stopActiveScan();
            session.showIssue(resolveMissingScanPermissionReason(), SetupScreen.INTRO, 0);
            renderCurrentScreen(true);
            return;
        } catch (IllegalStateException | IllegalArgumentException e) {
            stopActiveScan();
            if (!showScanEnvironmentIssueIfNeeded()) {
                session.showIssue(IssueReason.ADAPTER_STOPPED, SetupScreen.INTRO, 0);
            }
            renderCurrentScreen(true);
            return;
        }

        scanTimeoutRunnable = () -> {
            if (!session.isScanGenerationCurrent(generation)) {
                return;
            }
            stopActiveScan();
            if (!showScanEnvironmentIssueIfNeeded()) {
                session.finishScan(generation, !registry.isEmpty());
            }
            renderOrDefer();
        };
        mainHandler.postDelayed(scanTimeoutRunnable, SCAN_TIMEOUT_MS);
    }

    private void handleScanResult(long generation, ScanResult result) {
        if (!session.isScanGenerationCurrent(generation) || result == null) {
            return;
        }
        BluetoothDevice device = result.getDevice();
        if (device == null) {
            return;
        }
        String address;
        try {
            address = device.getAddress();
        } catch (SecurityException e) {
            return;
        }
        String normAddr = BleCandidate.normalizeAddress(address);
        if (normAddr.isEmpty()) {
            return;
        }
        sessionDevices.put(normAddr, device);

        BleCandidate existing = registry.findByAddress(normAddr);
        com.tamako.mizutama.tv.core.HidUuidMatcher.ParsedLocalName advInfo = BleSupport.readAdvertisedNameInfo(result);
        String advName = advInfo != null ? advInfo.name : null;
        boolean advComplete = advInfo != null && advInfo.complete;
        String cachedName = (existing == null || !existing.hasAnyName())
                ? BleSupport.readCachedName(this, device)
                : null;
        boolean hasHid = BleSupport.scanRecordHasHid(result);
        boolean bonded = (existing == null)
                ? (BleSupport.readBondState(this, device) == BluetoothDevice.BOND_BONDED)
                : existing.isBonded();
        boolean connectable = BleSupport.isConnectableResult(result);
        int rssi = result.getRssi();

        registry.upsert(
                normAddr,
                advName,
                advComplete,
                cachedName,
                hasHid,
                bonded,
                connectable,
                rssi,
                SystemClock.elapsedRealtime()
        );

        int newCount = registry.count();
        if (newCount > lastDisplayedScanCount) {
            lastDisplayedScanCount = newCount;
            if (scanCountBodyView != null) {
                scanCountBodyView.setText(getString(R.string.scan_body, newCount));
            }
        }
    }

    private BluetoothDevice getSessionDevice(String rawAddress) {
        String norm = BleCandidate.normalizeAddress(rawAddress);
        if (norm.isEmpty()) {
            return null;
        }
        return sessionDevices.get(norm);
    }

    private IssueReason resolveMissingScanPermissionReason() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return !BleSupport.hasScanPermission(this)
                    ? IssueReason.PERMISSION_DENIED_SCAN
                    : IssueReason.PERMISSION_DENIED_CONNECT;
        }
        return IssueReason.PERMISSION_DENIED_LOCATION;
    }

    private boolean showScanEnvironmentIssueIfNeeded() {
        if (!BleSupport.hasScanPermission(this) || !BleSupport.hasConnectPermission(this)) {
            session.showIssue(resolveMissingScanPermissionReason(), SetupScreen.INTRO, 0);
            return true;
        }
        if (!BleSupport.isAdapterEnabled(bluetoothAdapter)) {
            session.showIssue(IssueReason.BLUETOOTH_DISABLED, SetupScreen.INTRO, 0);
            return true;
        }
        if (!BleSupport.isLocationEnabled(this)) {
            session.showIssue(IssueReason.LOCATION_DISABLED, SetupScreen.INTRO, 0);
            return true;
        }
        return false;
    }

    private void renderOrDefer() {
        if (activityStarted) {
            renderCurrentScreen(true);
        } else {
            needsRenderOnStart = true;
        }
    }

    private void stopActiveScan() {
        if (scanTimeoutRunnable != null) {
            mainHandler.removeCallbacks(scanTimeoutRunnable);
            scanTimeoutRunnable = null;
        }
        ScanCallback cb = activeScanCallback;
        BluetoothLeScanner scanner = activeScanner;
        activeScanCallback = null;
        activeScanner = null;
        if (cb != null && scanner != null && BleSupport.hasScanPermission(this)) {
            try {
                scanner.stopScan(cb);
            } catch (SecurityException | IllegalStateException e) {
                // Adapter may already be off; ignore safely.
            }
        }
    }

    private void startPairingFlow(String address) {
        if (!BleSupport.hasConnectPermission(this)) {
            session.showIssue(IssueReason.PERMISSION_DENIED_CONNECT, SetupScreen.CONFIRM_PAIR, 0);
            renderCurrentScreen(true);
            return;
        }
        if (!BleSupport.isAdapterEnabled(bluetoothAdapter)) {
            session.showIssue(IssueReason.BLUETOOTH_DISABLED, SetupScreen.CONFIRM_PAIR, 0);
            renderCurrentScreen(true);
            return;
        }
        BleCandidate candidate = registry.findByAddress(address);
        BluetoothDevice device = getSessionDevice(address);
        if (candidate == null || device == null) {
            session.showIssue(IssueReason.INVALID_DEVICE, SetupScreen.PICK_PRIMARY, 0);
            renderCurrentScreen(true);
            return;
        }

        // Snapshot existing input device IDs immediately before bonding.
        Set<Integer> baseline = BleSupport.readAllInputDeviceIds(inputManager);

        int existingState = BleSupport.readBondState(this, device);
        if (existingState == BluetoothDevice.BOND_BONDED) {
            registry.updateBonded(address, true);
            enterKeyTestForAlreadyBonded(candidate);
            return;
        }

        if (!candidate.canStartNewPairing()) {
            renderCurrentScreen(true);
            return;
        }

        keyTracker.captureBaseline(baseline, false);
        long nowMs = SystemClock.elapsedRealtime();
        boolean alreadyBonding = (existingState == BluetoothDevice.BOND_BONDING);
        long bondGen = session.beginBond(address, nowMs, alreadyBonding);
        registerBondReceiver();
        scheduleBondTimeout(bondGen);
        renderCurrentScreen(true);

        if (alreadyBonding) {
            // Do not call createBond() again while the OS is already bonding.
            return;
        }

        boolean started;
        try {
            started = device.createBond();
        } catch (SecurityException e) {
            clearBondTimeout();
            unregisterBondReceiver();
            session.showIssue(IssueReason.PERMISSION_DENIED_CONNECT, SetupScreen.CONFIRM_PAIR, 0);
            renderCurrentScreen(true);
            return;
        } catch (IllegalStateException e) {
            started = false;
        }

        if (!started) {
            if (!BleSupport.hasConnectPermission(this)) {
                clearBondTimeout();
                unregisterBondReceiver();
                session.showIssue(IssueReason.PERMISSION_DENIED_CONNECT, SetupScreen.CONFIRM_PAIR, 0);
                renderCurrentScreen(true);
                return;
            }
            if (!BleSupport.isAdapterEnabled(bluetoothAdapter)) {
                clearBondTimeout();
                unregisterBondReceiver();
                session.showIssue(IssueReason.BLUETOOTH_DISABLED, SetupScreen.CONFIRM_PAIR, 0);
                renderCurrentScreen(true);
                return;
            }
            int recheck = BleSupport.readBondState(this, device);
            if (recheck == BluetoothDevice.BOND_BONDED) {
                handleBondStateOnMain(bondGen, address, recheck, existingState);
            } else if (recheck != BluetoothDevice.BOND_BONDING) {
                clearBondTimeout();
                unregisterBondReceiver();
                session.showIssue(IssueReason.BOND_FAILED, SetupScreen.CONFIRM_PAIR, 0);
                renderCurrentScreen(true);
            }
        }
    }

    private void enterKeyTestForAlreadyBonded(BleCandidate candidate) {
        Set<Integer> baseline = BleSupport.readAllInputDeviceIds(inputManager);
        Integer allowedId = null;
        if (candidate != null && !registry.hasDuplicateDisplayName(candidate)) {
            allowedId = KeyCheckTracker.findUniqueMatchingAlphabeticKeyboardId(
                    candidate.getDisplayName(),
                    BleSupport.readInputDeviceInfos(inputManager)
            );
        }
        keyTracker.captureBaseline(baseline, true, allowedId);
        session.showKeyTest();
        renderCurrentScreen(true);
    }

    private void handleBondStateOnMain(
            long generation,
            String address,
            int actualOsBondState,
            int previousOsBondState
    ) {
        SetupSessionState.BondEventResult result = session.handleBondStateChanged(
                generation,
                address,
                actualOsBondState,
                previousOsBondState,
                SystemClock.elapsedRealtime()
        );
        if (result == SetupSessionState.BondEventResult.IGNORED) {
            return;
        }
        if (result == SetupSessionState.BondEventResult.STILL_BONDING) {
            if (actualOsBondState == BluetoothDevice.BOND_NONE) {
                scheduleBondRecheck(generation, address);
            }
            return;
        }

        clearBondTimeout();
        unregisterBondReceiver();

        if (result == SetupSessionState.BondEventResult.SUCCEEDED) {
            registry.updateBonded(address, true);
            Set<Integer> currentKeyboards = BleSupport.readExternalPhysicalKeyboardIds(inputManager);
            Set<Integer> newlyAdded = keyTracker.findNewPhysicalKeyboards(currentKeyboards);
            if (newlyAdded.isEmpty()) {
                session.showPairNoInput();
            } else {
                session.showKeyTest();
            }
        } else {
            session.showIssue(IssueReason.BOND_CANCELLED, SetupScreen.CONFIRM_PAIR, 0);
        }

        renderOrDefer();
    }

    private void syncBondStateOnResume() {
        if (!session.isBonding()) {
            return;
        }
        if (!BleSupport.hasConnectPermission(this)) {
            clearBondTimeout();
            unregisterBondReceiver();
            session.showIssue(IssueReason.PERMISSION_DENIED_CONNECT, SetupScreen.CONFIRM_PAIR, 0);
            renderOrDefer();
            return;
        }
        if (!BleSupport.isAdapterEnabled(bluetoothAdapter)) {
            clearBondTimeout();
            unregisterBondReceiver();
            session.showIssue(IssueReason.BLUETOOTH_DISABLED, SetupScreen.CONFIRM_PAIR, 0);
            renderOrDefer();
            return;
        }
        String addr = session.getBondingAddress();
        BluetoothDevice dev = getSessionDevice(addr);
        if (dev == null) {
            clearBondTimeout();
            unregisterBondReceiver();
            session.showIssue(IssueReason.INVALID_DEVICE, SetupScreen.PICK_PRIMARY, 0);
            renderOrDefer();
            return;
        }
        int actual = BleSupport.readBondState(this, dev);
        if (actual == BluetoothDevice.BOND_BONDED || actual == BluetoothDevice.BOND_NONE) {
            handleBondStateOnMain(session.getBondGeneration(), addr, actual, -1);
        }
    }

    private void handleInputDeviceRemoved(int deviceId) {
        keyTracker.onDeviceRemoved(deviceId);
        if (session.getScreen() == SetupScreen.KEY_TEST) {
            updateKeyTestIndicators();
        } else if (session.getScreen() == SetupScreen.RECONNECT_KEY_TEST) {
            recomputeReconnectKeyAllowedIdFromInputManager(lastObservedReconnectStatus);
            updateReconnectKeyTestIndicators();
        }
    }

    private void handleInputTopologyChanged() {
        if (session.getScreen() == SetupScreen.PAIR_NO_INPUT) {
            Set<Integer> currentKeyboards = BleSupport.readExternalPhysicalKeyboardIds(inputManager);
            if (!keyTracker.findNewPhysicalKeyboards(currentKeyboards).isEmpty()) {
                session.showKeyTest();
                renderCurrentScreen(true);
            }
        } else if (session.getScreen() == SetupScreen.KEY_TEST && keyStatusBodyView != null) {
            keyStatusBodyView.setText(resolveKeyTestBody());
        } else if (session.getScreen() == SetupScreen.RECONNECT_KEY_TEST) {
            recomputeReconnectKeyAllowedIdFromInputManager(lastObservedReconnectStatus);
            updateReconnectKeyTestIndicators();
        }
    }

    private String resolveKeyTestBody() {
        if (keyTracker.hasAnyNewKeyReceived() && !keyTracker.isBothReceived()) {
            return getString(R.string.test_body_progress);
        }
        if (keyTracker.isRecheckAlreadyBonded()) {
            return getString(keyTracker.hasAllowedRecheckTarget()
                    ? R.string.test_body_recheck_matched
                    : R.string.test_body_recheck);
        }
        Set<Integer> currentKeyboards = BleSupport.readExternalPhysicalKeyboardIds(inputManager);
        if (keyTracker.findNewPhysicalKeyboards(currentKeyboards).isEmpty()) {
            return getString(R.string.test_body_waiting);
        }
        return getString(R.string.test_body);
    }

    private void updateKeyTestIndicators() {
        boolean leftOk = keyTracker.isLeftReceived();
        boolean rightOk = keyTracker.isRightReceived();
        if (leftKeyCircle != null) {
            leftKeyCircle.setReceived(leftOk);
            leftKeyCircle.setContentDescription(
                    getString(R.string.test_left_label) + " "
                            + getString(leftOk ? R.string.test_received : R.string.test_waiting)
            );
        }
        if (rightKeyCircle != null) {
            rightKeyCircle.setReceived(rightOk);
            rightKeyCircle.setContentDescription(
                    getString(R.string.test_right_label) + " "
                            + getString(rightOk ? R.string.test_received : R.string.test_waiting)
            );
        }
        if (keyStatusBodyView != null) {
            keyStatusBodyView.setText(resolveKeyTestBody());
        }
    }

    private void registerBondReceiver() {
        if (bondReceiverRegistered) {
            return;
        }
        IntentFilter filter = new IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(bondReceiver, filter, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(bondReceiver, filter);
        }
        bondReceiverRegistered = true;
    }

    private void unregisterBondReceiver() {
        if (!bondReceiverRegistered) {
            return;
        }
        try {
            unregisterReceiver(bondReceiver);
        } catch (IllegalArgumentException e) {
            // Already unregistered.
        }
        bondReceiverRegistered = false;
    }

    private void scheduleBondRecheck(long bondGen, String address) {
        if (bondRecheckRunnable != null) {
            mainHandler.removeCallbacks(bondRecheckRunnable);
        }
        bondRecheckRunnable = () -> {
            bondRecheckRunnable = null;
            if (!session.isBondGenerationCurrent(bondGen)) {
                return;
            }
            if (!BleSupport.hasConnectPermission(this)) {
                clearBondTimeout();
                unregisterBondReceiver();
                session.showIssue(IssueReason.PERMISSION_DENIED_CONNECT, SetupScreen.CONFIRM_PAIR, 0);
                renderOrDefer();
                return;
            }
            if (!BleSupport.isAdapterEnabled(bluetoothAdapter)) {
                clearBondTimeout();
                unregisterBondReceiver();
                session.showIssue(IssueReason.BLUETOOTH_DISABLED, SetupScreen.CONFIRM_PAIR, 0);
                renderOrDefer();
                return;
            }
            BluetoothDevice dev = getSessionDevice(address);
            if (dev == null) {
                return;
            }
            int actual = BleSupport.readBondState(this, dev);
            if (actual == BluetoothDevice.BOND_BONDED || actual == BluetoothDevice.BOND_NONE) {
                handleBondStateOnMain(bondGen, address, actual, -1);
            }
        };
        mainHandler.postDelayed(bondRecheckRunnable, SetupSessionState.EARLY_BOND_NONE_GRACE_MS + 100L);
    }

    private void scheduleBondTimeout(long bondGen) {
        clearBondTimeout();
        bondTimeoutRunnable = () -> {
            if (!session.isBondGenerationCurrent(bondGen)) {
                return;
            }
            if (!BleSupport.hasConnectPermission(this)) {
                clearBondTimeout();
                unregisterBondReceiver();
                session.showIssue(IssueReason.PERMISSION_DENIED_CONNECT, SetupScreen.CONFIRM_PAIR, 0);
                renderOrDefer();
                return;
            }
            if (!BleSupport.isAdapterEnabled(bluetoothAdapter)) {
                clearBondTimeout();
                unregisterBondReceiver();
                session.showIssue(IssueReason.BLUETOOTH_DISABLED, SetupScreen.CONFIRM_PAIR, 0);
                renderOrDefer();
                return;
            }
            String addr = session.getBondingAddress();
            BluetoothDevice dev = getSessionDevice(addr);
            if (dev != null && BleSupport.readBondState(this, dev) == BluetoothDevice.BOND_BONDED) {
                handleBondStateOnMain(bondGen, addr, BluetoothDevice.BOND_BONDED, -1);
                return;
            }
            clearBondTimeout();
            unregisterBondReceiver();
            session.showIssue(IssueReason.BOND_TIMEOUT, SetupScreen.CONFIRM_PAIR, 0);
            renderOrDefer();
        };
        mainHandler.postDelayed(bondTimeoutRunnable, BOND_TIMEOUT_MS);
    }

    private void clearBondTimeout() {
        if (bondTimeoutRunnable != null) {
            mainHandler.removeCallbacks(bondTimeoutRunnable);
            bondTimeoutRunnable = null;
        }
        if (bondRecheckRunnable != null) {
            mainHandler.removeCallbacks(bondRecheckRunnable);
            bondRecheckRunnable = null;
        }
    }

    private void registerInputListenerIfNeeded() {
        if (inputManager != null && !inputListenerRegistered) {
            inputManager.registerInputDeviceListener(inputDeviceListener, mainHandler);
            inputListenerRegistered = true;
        }
    }

    private void unregisterInputListener() {
        if (inputManager != null && inputListenerRegistered) {
            inputManager.unregisterInputDeviceListener(inputDeviceListener);
            inputListenerRegistered = false;
        }
    }

    private void openSettingsForIssue(IssueReason reason) {
        Intent intent;
        if (reason == IssueReason.BLUETOOTH_DISABLED || reason == IssueReason.ADAPTER_STOPPED) {
            intent = new Intent(Settings.ACTION_BLUETOOTH_SETTINGS);
        } else if (reason == IssueReason.LOCATION_DISABLED) {
            intent = new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS);
        } else {
            intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            intent.setData(Uri.fromParts("package", getPackageName(), null));
        }
        try {
            startActivity(intent);
        } catch (RuntimeException e) {
            try {
                startActivity(new Intent(Settings.ACTION_SETTINGS));
            } catch (RuntimeException ignored) {
                // No settings handler available on this device.
            }
        }
    }

    private void retryFromIssue(IssueReason reason) {
        if (reason == IssueReason.BOND_FAILED
                || reason == IssueReason.BOND_CANCELLED
                || reason == IssueReason.BOND_TIMEOUT) {
            String addr = session.getSelectedAddress();
            if (addr != null && registry.findByAddress(addr) != null && getSessionDevice(addr) != null) {
                session.selectCandidate(addr, false, session.getListOriginScreen());
                renderCurrentScreen(true);
                return;
            }
        }
        startSearchFlow();
    }

    private boolean needsSettingsAction(IssueReason reason) {
        if (reason == null) {
            return false;
        }
        return reason == IssueReason.BLUETOOTH_DISABLED
                || reason == IssueReason.ADAPTER_STOPPED
                || reason == IssueReason.LOCATION_DISABLED
                || reason == IssueReason.PERMISSION_DENIED_PERMANENT;
    }

    private String resolveIssueTitle(IssueReason reason) {
        if (reason == null) {
            return getString(R.string.issue_scan_failed_title);
        }
        switch (reason) {
            case UNSUPPORTED_BLE: return getString(R.string.issue_unsupported_title);
            case BLUETOOTH_DISABLED: return getString(R.string.issue_bt_off_title);
            case ADAPTER_STOPPED: return getString(R.string.issue_adapter_stopped_title);
            case LOCATION_DISABLED: return getString(R.string.issue_loc_off_title);
            case PERMISSION_DENIED_SCAN: return getString(R.string.issue_perm_scan_title);
            case PERMISSION_DENIED_CONNECT: return getString(R.string.issue_perm_connect_title);
            case PERMISSION_DENIED_LOCATION: return getString(R.string.issue_perm_loc_title);
            case PERMISSION_DENIED_PERMANENT: return getString(R.string.issue_perm_perm_title);
            case SCAN_FAILED: return getString(R.string.issue_scan_failed_title);
            case NO_DEVICES_FOUND: return getString(R.string.issue_no_devices_title);
            case BOND_FAILED: return getString(R.string.issue_bond_failed_title);
            case BOND_CANCELLED: return getString(R.string.issue_bond_cancelled_title);
            case BOND_TIMEOUT: return getString(R.string.issue_bond_timeout_title);
            case INVALID_DEVICE: return getString(R.string.issue_invalid_device_title);
        }
        return getString(R.string.issue_scan_failed_title);
    }

    private String resolveIssueBody(IssueReason reason) {
        if (reason == null) {
            return getString(R.string.issue_scan_failed_body, 0);
        }
        switch (reason) {
            case UNSUPPORTED_BLE: return getString(R.string.issue_unsupported_body);
            case BLUETOOTH_DISABLED: return getString(R.string.issue_bt_off_body);
            case ADAPTER_STOPPED: return getString(R.string.issue_adapter_stopped_body);
            case LOCATION_DISABLED: return getString(R.string.issue_loc_off_body);
            case PERMISSION_DENIED_SCAN: return getString(R.string.issue_perm_scan_body);
            case PERMISSION_DENIED_CONNECT: return getString(R.string.issue_perm_connect_body);
            case PERMISSION_DENIED_LOCATION: return getString(R.string.issue_perm_loc_body);
            case PERMISSION_DENIED_PERMANENT: return getString(R.string.issue_perm_perm_body);
            case SCAN_FAILED: return getString(R.string.issue_scan_failed_body, session.getScanErrorCode());
            case NO_DEVICES_FOUND: return getString(R.string.issue_no_devices_body);
            case BOND_FAILED: return getString(R.string.issue_bond_failed_body);
            case BOND_CANCELLED: return getString(R.string.issue_bond_cancelled_body);
            case BOND_TIMEOUT: return getString(R.string.issue_bond_timeout_body);
            case INVALID_DEVICE: return getString(R.string.issue_invalid_device_body);
        }
        return getString(R.string.issue_scan_failed_body, 0);
    }

    // -------------------------------------------------------------------------
    // Native HID reconnect assistance UI (API 31+)
    // -------------------------------------------------------------------------

    private String resolveReconnectEntryButtonLabel() {
        boolean enabled = reconnectController != null && reconnectController.getStatus().isEnabled();
        return getString(enabled ? R.string.intro_reconnect_settings : R.string.intro_reconnect_assist);
    }

    private void registerReconnectListenerIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                && reconnectController != null
                && !reconnectListenerRegistered) {
            reconnectController.addStatusListener(reconnectStatusListener);
            reconnectListenerRegistered = true;
        }
    }

    private void unregisterReconnectListener() {
        if (reconnectController != null && reconnectListenerRegistered) {
            reconnectController.removeStatusListener(reconnectStatusListener);
            reconnectListenerRegistered = false;
        }
    }

    private void reconcileReconnectOnResumeIfEnabled() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S
                || reconnectController == null
                || reconnectReconciledThisResume) {
            return;
        }
        reconnectReconciledThisResume = true;
        NativeReconnectState.Status current = reconnectController.getStatus();
        if (current.isEnabled()) {
            current = reconnectController.reconcileIfEnabled();
        }
        boolean refreshedKeyTarget = handleReconnectStatusChanged(current);
        if (!refreshedKeyTarget && session.getScreen() == SetupScreen.RECONNECT_KEY_TEST) {
            refreshReconnectKeyTargetOnLifecycleEvent(reconnectController.getStatus());
        }
    }

    /**
     * Handles a controller status transition using the live controller status.
     * Returns true if RECONNECT_KEY_TEST target state was already refreshed or navigated away.
     */
    private boolean handleReconnectStatusChanged(NativeReconnectState.Status incoming) {
        if (!activityStarted || isFinishing() || isDestroyed()) {
            return false;
        }
        NativeReconnectState.Status status = (reconnectController != null)
                ? reconnectController.getStatus()
                : incoming;
        if (status == null) {
            return false;
        }
        NativeReconnectState.Status prev = lastObservedReconnectStatus;
        if (NativeReconnectUiHelper.isSameStatusSnapshot(prev, status)) {
            return false;
        }
        lastObservedReconnectStatus = status;

        SetupScreen currentScreen = session.getScreen();
        if (NativeReconnectUiHelper.shouldLeaveScreenForUnbondedTarget(currentScreen, status)) {
            clearReconnectKeyTestState();
            session.showReconnectIssue(
                    ReconnectIssueReason.DEVICE_UNAVAILABLE,
                    SetupScreen.INTRO,
                    SetupScreen.INTRO
            );
            renderCurrentScreen(true);
            return true;
        }
        if (currentScreen == SetupScreen.RECONNECT_KEY_TEST) {
            if (!status.isEnabled()) {
                clearReconnectKeyTestState();
                session.showReconnectOff();
                renderCurrentScreen(true);
                return true;
            }
            if (NativeReconnectUiHelper.shouldResetReconnectKeyProgress(prev, status)) {
                keyTracker.resetKeyProgress();
                refreshReconnectKeyTargetOnLifecycleEvent(status);
                if (session.getScreen() == SetupScreen.RECONNECT_KEY_TEST) {
                    updateReconnectKeyTestIndicators();
                }
                return true;
            }
            updateReconnectKeyTestIndicators();
            return false;
        }
        updateReconnectInlineViews(status);
        return false;
    }

    private void updateReconnectInlineViews(NativeReconnectState.Status status) {
        if (status == null) {
            return;
        }
        SetupScreen currentScreen = session.getScreen();
        if (currentScreen == SetupScreen.INTRO && introReconnectButton != null) {
            String label = getString(status.isEnabled()
                    ? R.string.intro_reconnect_settings
                    : R.string.intro_reconnect_assist);
            introReconnectButton.setText(label);
            introReconnectButton.setContentDescription(label);
        } else if (currentScreen == SetupScreen.DONE && doneReconnectButton != null) {
            String label = getString(status.isEnabled()
                    ? R.string.intro_reconnect_settings
                    : R.string.intro_reconnect_assist);
            doneReconnectButton.setText(label);
            doneReconnectButton.setContentDescription(label);
        } else if (currentScreen == SetupScreen.RECONNECT_ON && reconnectStatusNoteView != null) {
            applyReconnectStatusNote(reconnectStatusNoteView, status);
        } else if (currentScreen == SetupScreen.RECONNECT_KEY_TEST && reconnectKeyStatusNoteView != null) {
            applyReconnectKeyTestStatusNote(reconnectKeyStatusNoteView, status);
        }
    }

    private void applyReconnectStatusNote(TextView view, NativeReconnectState.Status status) {
        if (view == null) {
            return;
        }
        String note = resolveReconnectStatusNote(status);
        if (note == null || note.isEmpty()) {
            view.setText("");
            view.setVisibility(View.INVISIBLE);
        } else {
            view.setText(note);
            view.setVisibility(View.VISIBLE);
        }
    }

    private void applyReconnectKeyTestStatusNote(TextView view, NativeReconnectState.Status status) {
        if (view == null) {
            return;
        }
        StatusNotice notice = NativeReconnectUiHelper.classifyStatusNotice(status);
        boolean suppress = NativeReconnectUiHelper.shouldSuppressStatusNoteForKeyTest(
                notice,
                keyTracker.hasAnyNewKeyReceived(),
                keyTracker.isBothReceived()
        );
        if (suppress) {
            view.setText("");
            view.setVisibility(View.INVISIBLE);
            return;
        }
        String note = resolveReconnectStatusNote(status);
        if (note == null || note.isEmpty()) {
            view.setText("");
            view.setVisibility(View.INVISIBLE);
        } else {
            view.setText(note);
            view.setVisibility(View.VISIBLE);
        }
    }

    private String resolveReconnectStatusNote(NativeReconnectState.Status status) {
        StatusNotice notice = NativeReconnectUiHelper.classifyStatusNotice(status);
        NativeReconnectState.LastResult lastResult = status != null
                ? status.getLastResult()
                : NativeReconnectState.LastResult.IDLE;
        int detailCode = status != null ? status.getLastDetailCode() : 0;
        boolean showCode = NativeReconnectUiHelper.isDisplayableGattStatusCode(lastResult, detailCode);
        switch (notice) {
            case ACL_ONLY:
                return getString(R.string.reconnect_status_acl_only);
            case BLUETOOTH_OFF:
                return getString(R.string.reconnect_status_bt_off);
            case MISSING_PERMISSION:
                return getString(R.string.reconnect_status_perm_missing);
            case NO_BLE_FEATURE:
                return getString(R.string.reconnect_status_no_ble);
            case UNSUPPORTED_OS:
                return getString(R.string.reconnect_status_unsupported_os);
            case DISCOVERING:
                return getString(R.string.reconnect_status_discovering);
            case CONNECTING_MANUAL_15S:
                return getString(R.string.reconnect_status_requesting_15s);
            case REQUESTING:
                return getString(R.string.reconnect_status_requesting);
            case HID_FOUND_NOT_KEY_VERIFIED:
                return getString(R.string.reconnect_status_hid_only);
            case HID_SERVICE_NOT_FOUND:
                return getString(R.string.reconnect_status_hid_not_found);
            case CONNECT_TIMEOUT_MANUAL_15S:
                return getString(R.string.reconnect_status_connect_timeout_15s);
            case CONNECT_TIMEOUT:
                return getString(R.string.reconnect_status_connect_timeout);
            case DISCOVERY_TIMEOUT:
                return getString(R.string.reconnect_status_discovery_timeout);
            case DISCONNECTED_DURING_DISCOVERY:
                return showCode
                        ? getString(R.string.reconnect_status_discovery_disconnected_code, detailCode)
                        : getString(R.string.reconnect_status_discovery_disconnected);
            case DISCOVERY_FAILED:
                return showCode
                        ? getString(R.string.reconnect_status_discovery_failed_code, detailCode)
                        : getString(R.string.reconnect_status_discovery_failed);
            case PEER_NOT_FOUND:
                return showCode
                        ? getString(R.string.reconnect_status_connect_failed_code, detailCode)
                        : getString(R.string.reconnect_status_not_found);
            case CONNECT_FAILED:
                return showCode
                        ? getString(R.string.reconnect_status_connect_failed_code, detailCode)
                        : getString(R.string.reconnect_status_connect_failed);
            case TARGET_UNBONDED:
                return getString(R.string.reconnect_status_target_unbonded);
            case ACTIVE_SCAN:
            case DISABLED:
            default:
                return null;
        }
    }

    private void openReconnectSettingsFlow(SetupScreen entryScreen) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || reconnectController == null) {
            session.showReconnectIssue(ReconnectIssueReason.UNSUPPORTED_OS, entryScreen, entryScreen);
            renderCurrentScreen(true);
            return;
        }
        NativeReconnectState.Status status = reconnectController.getStatus();
        lastObservedReconnectStatus = status;

        // Already-enabled users can always enter settings to turn off assist,
        // even when Bluetooth is off or permissions were revoked.
        if (NativeReconnectUiHelper.shouldAllowDirectManageWhenEnabled(status)) {
            session.showReconnectOn(entryScreen);
            renderCurrentScreen(true);
            return;
        }
        if (!BleSupport.hasBleFeature(this)) {
            session.showReconnectIssue(ReconnectIssueReason.NO_BLE_FEATURE, entryScreen, entryScreen);
            renderCurrentScreen(true);
            return;
        }
        if (!BleSupport.hasScanPermission(this) || !BleSupport.hasConnectPermission(this)) {
            pendingReconnectToken = session.prepareReconnectEntry(entryScreen);
            pendingReconnectAction = ReconnectPendingAction.OPEN_SETTINGS;
            requestPermissions(BleSupport.requiredScanPermissions(), REQ_RECONNECT_PERMISSIONS);
            return;
        }
        if (!BleSupport.isAdapterEnabled(bluetoothAdapter)) {
            session.showReconnectIssue(ReconnectIssueReason.BLUETOOTH_OFF, entryScreen, entryScreen);
            renderCurrentScreen(true);
            return;
        }
        openReconnectPickerFlow(entryScreen);
    }

    private void openReconnectPickerFlow(SetupScreen entryScreen) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || reconnectController == null) {
            session.showReconnectIssue(ReconnectIssueReason.UNSUPPORTED_OS, entryScreen, entryScreen);
            renderOrDefer();
            return;
        }
        List<NativeReconnectState.PairedDeviceInfo> eligible =
                NativeReconnectUiHelper.sortEligibleDevices(reconnectController.listEligibleDevices());
        reconnectDevices = new ArrayList<>(eligible);
        if (eligible.isEmpty()) {
            session.showReconnectIssue(ReconnectIssueReason.NO_ELIGIBLE_DEVICES, entryScreen, entryScreen);
            renderOrDefer();
            return;
        }
        session.setReconnectPageIndex(0);
        session.showReconnectPick(entryScreen);
        renderOrDefer();
    }

    private void handleReconnectPermissionResult() {
        ReconnectPendingAction action = pendingReconnectAction;
        long token = pendingReconnectToken;
        pendingReconnectAction = null;
        pendingReconnectToken = -1L;
        if (action == null || isFinishing() || isDestroyed() || !session.isReconnectTokenCurrent(token)) {
            return;
        }
        SetupScreen entryScreen = session.getReconnectEntryScreen();
        if (BleSupport.hasScanPermission(this) && BleSupport.hasConnectPermission(this)) {
            if (action == ReconnectPendingAction.OPEN_SETTINGS) {
                if (!BleSupport.isAdapterEnabled(bluetoothAdapter)) {
                    session.showReconnectIssue(ReconnectIssueReason.BLUETOOTH_OFF, entryScreen, entryScreen);
                    renderOrDefer();
                } else {
                    openReconnectPickerFlow(entryScreen);
                }
            } else if (action == ReconnectPendingAction.ENABLE_CONFIRM) {
                refreshReconnectConfirmAfterPermission();
            } else if (action == ReconnectPendingAction.MANUAL_KEY_TEST) {
                startReconnectKeyTest();
            }
            return;
        }

        boolean showRationale = false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            showRationale = shouldShowRequestPermissionRationale(android.Manifest.permission.BLUETOOTH_SCAN)
                    || shouldShowRequestPermissionRationale(android.Manifest.permission.BLUETOOTH_CONNECT);
        }
        ReconnectIssueReason reason;
        if (!showRationale) {
            reason = ReconnectIssueReason.PERMISSION_DENIED_PERMANENT;
        } else if (!BleSupport.hasScanPermission(this)) {
            reason = ReconnectIssueReason.PERMISSION_DENIED_SCAN;
        } else {
            reason = ReconnectIssueReason.PERMISSION_DENIED_CONNECT;
        }
        SetupScreen returnScreen = (action == ReconnectPendingAction.MANUAL_KEY_TEST)
                ? SetupScreen.RECONNECT_ON
                : (action == ReconnectPendingAction.ENABLE_CONFIRM ? SetupScreen.RECONNECT_CONFIRM : entryScreen);
        session.showReconnectIssue(reason, returnScreen, entryScreen);
        renderOrDefer();
    }

    private void refreshReconnectConfirmAfterPermission() {
        if (reconnectController == null) {
            session.showReconnectIssue(ReconnectIssueReason.UNSUPPORTED_OS, SetupScreen.INTRO, SetupScreen.INTRO);
            renderOrDefer();
            return;
        }
        if (!BleSupport.hasScanPermission(this) || !BleSupport.hasConnectPermission(this)) {
            pendingReconnectToken = session.getReconnectToken();
            pendingReconnectAction = ReconnectPendingAction.ENABLE_CONFIRM;
            requestPermissions(BleSupport.requiredScanPermissions(), REQ_RECONNECT_PERMISSIONS);
            return;
        }
        if (!BleSupport.isAdapterEnabled(bluetoothAdapter)) {
            session.showReconnectIssue(
                    ReconnectIssueReason.BLUETOOTH_OFF,
                    SetupScreen.RECONNECT_CONFIRM,
                    session.getReconnectEntryScreen()
            );
            renderOrDefer();
            return;
        }
        List<NativeReconnectState.PairedDeviceInfo> eligible =
                NativeReconnectUiHelper.sortEligibleDevices(reconnectController.listEligibleDevices());
        reconnectDevices = new ArrayList<>(eligible);
        NativeReconnectState.PairedDeviceInfo found =
                NativeReconnectUiHelper.findDeviceByAddress(eligible, session.getReconnectSelectedAddress());
        if (found == null) {
            session.showReconnectIssue(
                    ReconnectIssueReason.DEVICE_UNAVAILABLE,
                    eligible.isEmpty() ? session.getReconnectEntryScreen() : SetupScreen.RECONNECT_PICK,
                    session.getReconnectEntryScreen()
            );
            renderOrDefer();
            return;
        }
        // Stay on RECONNECT_CONFIRM so the user explicitly presses "Turn On Assist".
        session.selectReconnectCandidate(found.getAddress(), found.getDisplayName());
        renderOrDefer();
    }

    private View buildReconnectPick() {
        List<NativeReconnectState.PairedDeviceInfo> eligible =
                NativeReconnectUiHelper.sortEligibleDevices(reconnectDevices);
        int total = eligible.size();
        int perPage = NativeReconnectUiHelper.DEVICES_PER_PAGE;
        int totalPages = NativeReconnectUiHelper.totalPages(total, perPage);
        int page = NativeReconnectUiHelper.clampPageIndex(session.getReconnectPageIndex(), total, perPage);
        session.setReconnectPageIndex(page);

        addHeading(getString(R.string.reconnect_pick_title), 54f);
        if (total == 0) {
            addBody(getString(R.string.reconnect_issue_empty_body), 24f, 10f, 1.48f);
            TvPillButton retryBtn = addTextAction(
                    getString(R.string.issue_action_retry),
                    18f,
                    () -> openReconnectSettingsFlow(session.getReconnectEntryScreen())
            );
            wireVerticalFocus(java.util.Collections.singletonList(retryBtn));
            return retryBtn;
        }

        String bodyText = totalPages > 1
                ? getString(R.string.reconnect_pick_page_body, page + 1, totalPages, total)
                : getString(R.string.reconnect_pick_body);
        addBody(bodyText, 23f, 8f, 1.45f);

        List<View> rowViews = new ArrayList<>();
        int start = page * perPage;
        int end = Math.min(total, start + perPage);
        for (int i = start; i < end; i++) {
            final NativeReconnectState.PairedDeviceInfo info = eligible.get(i);
            final String name = NativeReconnectUiHelper.formatDisplayName(
                    info.getDisplayName(),
                    getString(R.string.device_unnamed),
                    NativeReconnectUiHelper.LIST_NAME_MAX_CODE_POINTS
            );
            final String shortId = NativeReconnectUiHelper.formatShortId(info.getAddress());
            final String badge = getString(R.string.reconnect_target_tag, shortId);
            TvPillButton row = addPillButton(
                    name,
                    badge,
                    true,
                    false,
                    IconGlyphView.Glyph.MOBILE,
                    true,
                    CONTENT_WIDTH_REF,
                    DEVICE_ROW_HEIGHT_REF,
                    i == start ? 16f : DEVICE_ROW_GAP_REF,
                    () -> {
                        // Selection only; never enables or connects before explicit confirmation.
                        session.selectReconnectCandidate(info.getAddress(), info.getDisplayName());
                        renderCurrentScreen(true);
                    }
            );
            row.setId(View.generateViewId());
            row.setContentDescription(getString(R.string.reconnect_target_a11y, name, shortId));
            rowViews.add(row);
        }

        List<TvPillButton> pagerButtons = new ArrayList<>();
        if (totalPages > 1) {
            LinearLayout pagerRow = new LinearLayout(this);
            pagerRow.setOrientation(LinearLayout.HORIZONTAL);
            pagerRow.setClipChildren(false);
            pagerRow.setClipToPadding(false);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
            );
            rlp.topMargin = px(14f);
            contentColumn.addView(pagerRow, rlp);

            if (page > 0) {
                TvPillButton prevBtn = new TvPillButton(this, layoutScale, true, true, null, false, 22f);
                prevBtn.setId(View.generateViewId());
                prevBtn.setText(getString(R.string.other_prev));
                prevBtn.setContentDescription(getString(R.string.other_prev));
                prevBtn.setMaxLabelWidth(px(230f));
                prevBtn.setOnAction(() -> {
                    session.setReconnectPageIndex(page - 1);
                    renderCurrentScreen(true);
                });
                LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        px(52f)
                );
                if (page + 1 < totalPages) {
                    plp.rightMargin = px(16f);
                }
                pagerRow.addView(prevBtn, plp);
                pagerButtons.add(prevBtn);
            }
            if (page + 1 < totalPages) {
                TvPillButton nextBtn = new TvPillButton(this, layoutScale, true, true, null, false, 22f);
                nextBtn.setId(View.generateViewId());
                nextBtn.setText(getString(R.string.other_next));
                nextBtn.setContentDescription(getString(R.string.other_next));
                nextBtn.setMaxLabelWidth(px(230f));
                nextBtn.setOnAction(() -> {
                    session.setReconnectPageIndex(page + 1);
                    renderCurrentScreen(true);
                });
                pagerRow.addView(nextBtn, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        px(52f)
                ));
                pagerButtons.add(nextBtn);
            }
        }

        int footerId = footerBackButton.getId();
        for (int i = 0; i < rowViews.size(); i++) {
            View row = rowViews.get(i);
            row.setNextFocusUpId(i > 0 ? rowViews.get(i - 1).getId() : row.getId());
            if (i + 1 < rowViews.size()) {
                row.setNextFocusDownId(rowViews.get(i + 1).getId());
            } else {
                row.setNextFocusDownId(!pagerButtons.isEmpty() ? pagerButtons.get(0).getId() : footerId);
            }
        }
        if (!pagerButtons.isEmpty()) {
            int lastRowId = rowViews.get(rowViews.size() - 1).getId();
            for (TvPillButton pb : pagerButtons) {
                pb.setNextFocusUpId(lastRowId);
                pb.setNextFocusDownId(footerId);
            }
            if (pagerButtons.size() == 2) {
                int prevId = pagerButtons.get(0).getId();
                int nextId = pagerButtons.get(1).getId();
                pagerButtons.get(0).setNextFocusLeftId(prevId);
                pagerButtons.get(0).setNextFocusRightId(nextId);
                pagerButtons.get(1).setNextFocusLeftId(prevId);
                pagerButtons.get(1).setNextFocusRightId(nextId);
            } else {
                int onlyId = pagerButtons.get(0).getId();
                pagerButtons.get(0).setNextFocusLeftId(onlyId);
                pagerButtons.get(0).setNextFocusRightId(onlyId);
            }
            footerBackButton.setNextFocusUpId(pagerButtons.get(0).getId());
        } else {
            footerBackButton.setNextFocusUpId(rowViews.get(rowViews.size() - 1).getId());
        }

        return rowViews.get(0);
    }

    private View buildReconnectConfirm() {
        final String selectedAddr = session.getReconnectSelectedAddress();
        NativeReconnectState.PairedDeviceInfo target =
                NativeReconnectUiHelper.findDeviceByAddress(reconnectDevices, selectedAddr);
        String rawName = target != null ? target.getDisplayName() : session.getReconnectSelectedName();
        final String shortId = NativeReconnectUiHelper.formatShortId(selectedAddr);
        String fallbackUnnamed = getString(R.string.device_unnamed);

        addHeading(getString(R.string.reconnect_confirm_title), 56f);

        // Truncate by actual rendered width of line 1 so long CJK, gaiji, emoji, and wide ASCII
        // names never push the confirmation body past 3 lines.
        TextView bodyView = addBody("", 26f, 20f, 1.48f);
        bodyView.setMaxLines(3);
        bodyView.setEllipsize(TextUtils.TruncateAt.END);
        final Paint bodyPaint = bodyView.getPaint();
        final String sentinel = "\u0000";
        final String template = getString(R.string.reconnect_confirm_body, sentinel);
        String linePrefix = "";
        String lineSuffix = "";
        for (String line : template.split("\n", -1)) {
            int pos = line.indexOf(sentinel);
            if (pos >= 0) {
                linePrefix = line.substring(0, pos);
                lineSuffix = line.substring(pos + sentinel.length());
                break;
            }
        }
        final String prefixForMeasure = linePrefix;
        final String suffixForMeasure = lineSuffix;
        final float lineBudgetPx = Math.max(0f, pxF(CONTENT_WIDTH_REF) - pxF(8f));
        final String confirmName = NativeReconnectUiHelper.formatConfirmNameForWidth(
                rawName,
                fallbackUnnamed,
                NativeReconnectUiHelper.CONFIRM_NAME_MAX_CODE_POINTS,
                lineBudgetPx,
                candidateName -> bodyPaint.measureText(prefixForMeasure + candidateName + suffixForMeasure)
        );
        bodyView.setText(getString(R.string.reconnect_confirm_body, confirmName));

        TextView idView = new TextView(this);
        idView.setText(getString(R.string.reconnect_target_tag, shortId));
        idView.setTypeface(DesignTokens.zenBlack(this));
        idView.setTextColor(DesignTokens.SUB_TEXT);
        idView.setTextSize(TypedValue.COMPLEX_UNIT_PX, pxF(19f));
        idView.setIncludeFontPadding(false);
        idView.setSingleLine(true);
        idView.setMaxLines(1);
        LinearLayout.LayoutParams idLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        idLp.topMargin = px(8f);
        contentColumn.addView(idView, idLp);

        TvPillButton enableBtn = addPillButton(
                getString(R.string.reconnect_confirm_enable),
                null,
                true,
                false,
                null,
                false,
                324f,
                78f,
                28f,
                () -> enableSelectedReconnectDevice(selectedAddr)
        );
        enableBtn.setContentDescription(getString(
                R.string.reconnect_confirm_enable_a11y,
                confirmName + ", " + getString(R.string.reconnect_target_tag, shortId)
        ));

        TvPillButton skipBtn = addTextAction(
                getString(R.string.reconnect_confirm_skip),
                9f,
                () -> {
                    session.showReconnectOff();
                    renderCurrentScreen(true);
                }
        );

        List<View> focusOrder = new ArrayList<>();
        focusOrder.add(enableBtn);
        focusOrder.add(skipBtn);
        wireVerticalFocus(focusOrder);
        return enableBtn;
    }

    private void enableSelectedReconnectDevice(String selectedAddress) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || reconnectController == null) {
            session.showReconnectIssue(
                    ReconnectIssueReason.UNSUPPORTED_OS,
                    session.getReconnectEntryScreen(),
                    session.getReconnectEntryScreen()
            );
            renderCurrentScreen(true);
            return;
        }
        if (!BleSupport.hasScanPermission(this) || !BleSupport.hasConnectPermission(this)) {
            pendingReconnectToken = session.getReconnectToken();
            pendingReconnectAction = ReconnectPendingAction.ENABLE_CONFIRM;
            requestPermissions(BleSupport.requiredScanPermissions(), REQ_RECONNECT_PERMISSIONS);
            return;
        }
        if (!BleSupport.isAdapterEnabled(bluetoothAdapter)) {
            session.showReconnectIssue(
                    ReconnectIssueReason.BLUETOOTH_OFF,
                    SetupScreen.RECONNECT_CONFIRM,
                    session.getReconnectEntryScreen()
            );
            renderCurrentScreen(true);
            return;
        }
        List<NativeReconnectState.PairedDeviceInfo> currentEligible =
                NativeReconnectUiHelper.sortEligibleDevices(reconnectController.listEligibleDevices());
        reconnectDevices = new ArrayList<>(currentEligible);
        NativeReconnectState.Status preStatus = reconnectController.getStatus();
        if (!NativeReconnectUiHelper.canEnable(preStatus, currentEligible, selectedAddress)) {
            session.showReconnectIssue(
                    ReconnectIssueReason.DEVICE_UNAVAILABLE,
                    currentEligible.isEmpty() ? session.getReconnectEntryScreen() : SetupScreen.RECONNECT_PICK,
                    session.getReconnectEntryScreen()
            );
            renderCurrentScreen(true);
            return;
        }

        NativeReconnectState.Status enabledStatus = reconnectController.enable(selectedAddress);
        lastObservedReconnectStatus = enabledStatus;
        String normalizedSelected = BleCandidate.normalizeAddress(selectedAddress);
        if (!enabledStatus.isEnabled() || !normalizedSelected.equals(enabledStatus.getTargetAddress())) {
            session.showReconnectIssue(
                    ReconnectIssueReason.DEVICE_UNAVAILABLE,
                    SetupScreen.RECONNECT_PICK,
                    session.getReconnectEntryScreen()
            );
            renderCurrentScreen(true);
            return;
        }

        // First explicit enable opportunity: attempt a single manual reconnect check (no auto-retry).
        NativeReconnectState.Status afterManual = reconnectController.tryManualReconnect();
        lastObservedReconnectStatus = afterManual;
        if (!afterManual.isEnabled()) {
            session.showReconnectIssue(
                    ReconnectIssueReason.DEVICE_UNAVAILABLE,
                    session.getReconnectEntryScreen(),
                    session.getReconnectEntryScreen()
            );
            renderCurrentScreen(true);
            return;
        }
        session.showReconnectOn();
        renderCurrentScreen(true);
    }

    private View buildReconnectOn() {
        NativeReconnectState.Status status = reconnectController != null
                ? reconnectController.getStatus()
                : null;
        lastObservedReconnectStatus = status;

        addHeading(getString(R.string.reconnect_on_title), 56f);
        addBody(getString(R.string.reconnect_on_body), 26f, 20f, 1.48f);

        reconnectStatusNoteView = new TextView(this);
        reconnectStatusNoteView.setTypeface(DesignTokens.zenBlack(this));
        reconnectStatusNoteView.setTextColor(DesignTokens.SUB_TEXT);
        reconnectStatusNoteView.setTextSize(TypedValue.COMPLEX_UNIT_PX, pxF(19f));
        reconnectStatusNoteView.setIncludeFontPadding(false);
        reconnectStatusNoteView.setSingleLine(true);
        reconnectStatusNoteView.setMaxLines(1);
        reconnectStatusNoteView.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        nlp.topMargin = px(10f);
        contentColumn.addView(reconnectStatusNoteView, nlp);
        applyReconnectStatusNote(reconnectStatusNoteView, status);

        TvPillButton testBtn = addPillButton(
                getString(R.string.reconnect_on_test_keys),
                null,
                true,
                false,
                null,
                false,
                324f,
                78f,
                26f,
                this::startReconnectKeyTest
        );
        TvPillButton disableBtn = addTextAction(
                getString(R.string.reconnect_on_disable),
                9f,
                this::disableReconnectAssist
        );

        List<View> focusOrder = new ArrayList<>();
        focusOrder.add(testBtn);
        focusOrder.add(disableBtn);
        wireVerticalFocus(focusOrder);
        return testBtn;
    }

    private void startReconnectKeyTest() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || reconnectController == null) {
            session.showReconnectIssue(
                    ReconnectIssueReason.UNSUPPORTED_OS,
                    SetupScreen.RECONNECT_ON,
                    session.getReconnectEntryScreen()
            );
            renderCurrentScreen(true);
            return;
        }
        NativeReconnectState.Status status = reconnectController.getStatus();
        lastObservedReconnectStatus = status;
        if (!status.isEnabled()) {
            session.showReconnectOff();
            renderCurrentScreen(true);
            return;
        }
        if (!BleSupport.hasScanPermission(this) || !BleSupport.hasConnectPermission(this)) {
            pendingReconnectToken = session.getReconnectToken();
            pendingReconnectAction = ReconnectPendingAction.MANUAL_KEY_TEST;
            requestPermissions(BleSupport.requiredScanPermissions(), REQ_RECONNECT_PERMISSIONS);
            return;
        }
        if (!BleSupport.isAdapterEnabled(bluetoothAdapter)) {
            session.showReconnectIssue(
                    ReconnectIssueReason.BLUETOOTH_OFF,
                    SetupScreen.RECONNECT_ON,
                    session.getReconnectEntryScreen()
            );
            renderCurrentScreen(true);
            return;
        }

        List<NativeReconnectState.PairedDeviceInfo> eligible =
                NativeReconnectUiHelper.sortEligibleDevices(reconnectController.listEligibleDevices());
        reconnectDevices = new ArrayList<>(eligible);
        if (!eligible.isEmpty()
                && NativeReconnectUiHelper.findDeviceByAddress(eligible, status.getTargetAddress()) == null) {
            clearReconnectKeyTestState();
            session.showReconnectIssue(
                    ReconnectIssueReason.DEVICE_UNAVAILABLE,
                    SetupScreen.INTRO,
                    SetupScreen.INTRO
            );
            renderOrDefer();
            return;
        }
        if (eligible.isEmpty()) {
            // Fail closed on temporary empty list or detection failure: accept no keys until verified.
            reconnectKeyUniqueName = null;
            reconnectKeyMatchState = KeyTargetMatchState.UNVERIFIED_TARGET;
        } else {
            reconnectKeyUniqueName = NativeReconnectUiHelper.resolveUniqueKeyCheckName(
                    eligible,
                    status.getTargetAddress()
            );
        }
        KeyCheckTracker.MatchResult match = (reconnectKeyUniqueName != null)
                ? KeyCheckTracker.matchUniqueAlphabeticKeyboard(
                reconnectKeyUniqueName,
                BleSupport.readInputDeviceInfos(inputManager)
        )
                : new KeyCheckTracker.MatchResult(KeyCheckTracker.MatchState.NONE, null);
        reconnectKeyMatchState = resolveKeyMatchState(eligible.isEmpty(), reconnectKeyUniqueName, match);
        Integer allowedId = match.state == KeyCheckTracker.MatchState.MATCHED ? match.deviceId : null;

        keyTracker.startStrictReconnectCheck(status.getGeneration(), status.getTargetAddress(), allowedId);

        if (NativeReconnectUiHelper.shouldTriggerManualReconnectForKeyTest(status, allowedId)) {
            NativeReconnectState.Status afterManual = reconnectController.tryManualReconnect();
            lastObservedReconnectStatus = afterManual;
            if (!afterManual.isEnabled()) {
                clearReconnectKeyTestState();
                session.showReconnectIssue(
                        ReconnectIssueReason.DEVICE_UNAVAILABLE,
                        SetupScreen.INTRO,
                        SetupScreen.INTRO
                );
                renderOrDefer();
                return;
            }
            keyTracker.updateStrictReconnectTarget(
                    afterManual.getGeneration(),
                    afterManual.getTargetAddress(),
                    allowedId
            );
        }

        session.showReconnectKeyTest();
        renderOrDefer();
    }

    private void clearReconnectKeyTestState() {
        keyTracker.clearStrictReconnectCheck();
        reconnectKeyUniqueName = null;
        reconnectKeyMatchState = KeyTargetMatchState.UNVERIFIED_TARGET;
    }

    private KeyTargetMatchState resolveKeyMatchState(
            boolean bondedListEmpty,
            String uniqueName,
            KeyCheckTracker.MatchResult match
    ) {
        if (bondedListEmpty) {
            return KeyTargetMatchState.UNVERIFIED_TARGET;
        }
        if (uniqueName == null) {
            return KeyTargetMatchState.AMBIGUOUS_NAME;
        }
        if (match == null || match.state == KeyCheckTracker.MatchState.NONE) {
            return KeyTargetMatchState.WAITING_FOR_KEYBOARD;
        }
        if (match.state == KeyCheckTracker.MatchState.AMBIGUOUS) {
            return KeyTargetMatchState.AMBIGUOUS_INPUT;
        }
        return KeyTargetMatchState.MATCHED;
    }

    private void refreshReconnectKeyTargetOnLifecycleEvent(NativeReconnectState.Status status) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S
                || reconnectController == null
                || status == null
                || !status.isEnabled()) {
            clearReconnectKeyTestState();
            return;
        }
        if (!NativeReconnectUiHelper.isAvailabilityUsableForKeyTest(status.getAvailability())) {
            reconnectKeyUniqueName = null;
            reconnectKeyMatchState = KeyTargetMatchState.UNVERIFIED_TARGET;
            keyTracker.updateStrictReconnectTarget(
                    status.getGeneration(),
                    status.getTargetAddress(),
                    null
            );
            return;
        }
        List<NativeReconnectState.PairedDeviceInfo> eligible =
                NativeReconnectUiHelper.sortEligibleDevices(reconnectController.listEligibleDevices());
        reconnectDevices = new ArrayList<>(eligible);
        if (eligible.isEmpty()) {
            reconnectKeyUniqueName = null;
            reconnectKeyMatchState = KeyTargetMatchState.UNVERIFIED_TARGET;
            keyTracker.updateStrictReconnectTarget(
                    status.getGeneration(),
                    status.getTargetAddress(),
                    null
            );
            return;
        }
        if (NativeReconnectUiHelper.findDeviceByAddress(eligible, status.getTargetAddress()) == null) {
            clearReconnectKeyTestState();
            session.showReconnectIssue(
                    ReconnectIssueReason.DEVICE_UNAVAILABLE,
                    SetupScreen.INTRO,
                    SetupScreen.INTRO
            );
            renderCurrentScreen(true);
            return;
        }
        reconnectKeyUniqueName = NativeReconnectUiHelper.resolveUniqueKeyCheckName(
                eligible,
                status.getTargetAddress()
        );
        if (reconnectKeyUniqueName == null) {
            reconnectKeyMatchState = KeyTargetMatchState.AMBIGUOUS_NAME;
        }
        recomputeReconnectKeyAllowedIdFromInputManager(status);
    }

    /**
     * Recomputes the allowed input device ID using only local InputManager data
     * and the cached unique bonded name (zero Bluetooth API calls).
     */
    private void recomputeReconnectKeyAllowedIdFromInputManager(NativeReconnectState.Status status) {
        if (status == null
                || !status.isEnabled()
                || !NativeReconnectUiHelper.isAvailabilityUsableForKeyTest(status.getAvailability())) {
            reconnectKeyMatchState = KeyTargetMatchState.UNVERIFIED_TARGET;
            keyTracker.updateStrictReconnectTarget(
                    status != null ? status.getGeneration() : -1L,
                    status != null ? status.getTargetAddress() : null,
                    null
            );
            return;
        }
        if (reconnectKeyUniqueName == null) {
            if (reconnectKeyMatchState != KeyTargetMatchState.AMBIGUOUS_NAME) {
                reconnectKeyMatchState = KeyTargetMatchState.UNVERIFIED_TARGET;
            }
            keyTracker.updateStrictReconnectTarget(
                    status.getGeneration(),
                    status.getTargetAddress(),
                    null
            );
            return;
        }
        KeyCheckTracker.MatchResult match = KeyCheckTracker.matchUniqueAlphabeticKeyboard(
                reconnectKeyUniqueName,
                BleSupport.readInputDeviceInfos(inputManager)
        );
        reconnectKeyMatchState = resolveKeyMatchState(false, reconnectKeyUniqueName, match);
        Integer allowedId = match.state == KeyCheckTracker.MatchState.MATCHED ? match.deviceId : null;
        keyTracker.updateStrictReconnectTarget(
                status.getGeneration(),
                status.getTargetAddress(),
                allowedId
        );
    }

    private View buildReconnectKeyTest() {
        NativeReconnectState.Status status = reconnectController != null
                ? reconnectController.getStatus()
                : null;
        lastObservedReconnectStatus = status;

        addHeading(getString(R.string.reconnect_key_title), 56f);
        keyStatusBodyView = addBody(resolveReconnectKeyTestBody(), 25f, 14f, 1.45f);
        // Reserve 3 lines so transitions between 0, 1, and 2 received keys never shift controls.
        keyStatusBodyView.setMinLines(3);

        LinearLayout circlesRow = new LinearLayout(this);
        circlesRow.setOrientation(LinearLayout.HORIZONTAL);
        circlesRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        // Reclaim 2px on compact 640w screens so the footer keeps >4px clearance during focus.
        clp.topMargin = layoutScale < 0.75f ? px(12f) : px(16f);
        contentColumn.addView(circlesRow, clp);

        int circleSize = px(64f);
        leftKeyCircle = new KeyCircleView(this, true);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(circleSize, circleSize);
        llp.rightMargin = px(16f);
        circlesRow.addView(leftKeyCircle, llp);

        rightKeyCircle = new KeyCircleView(this, false);
        circlesRow.addView(rightKeyCircle, new LinearLayout.LayoutParams(circleSize, circleSize));

        reconnectKeyStatusNoteView = new TextView(this);
        reconnectKeyStatusNoteView.setTypeface(DesignTokens.zenBlack(this));
        reconnectKeyStatusNoteView.setTextColor(DesignTokens.SUB_TEXT);
        reconnectKeyStatusNoteView.setTextSize(TypedValue.COMPLEX_UNIT_PX, pxF(18f));
        reconnectKeyStatusNoteView.setIncludeFontPadding(false);
        reconnectKeyStatusNoteView.setSingleLine(true);
        reconnectKeyStatusNoteView.setMaxLines(1);
        reconnectKeyStatusNoteView.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        nlp.topMargin = px(8f);
        contentColumn.addView(reconnectKeyStatusNoteView, nlp);

        updateReconnectKeyTestIndicators();

        TvPillButton backSettingsBtn = addPillButton(
                getString(R.string.reconnect_key_back_settings),
                null,
                true,
                false,
                null,
                false,
                324f,
                66f,
                14f,
                () -> {
                    clearReconnectKeyTestState();
                    session.showReconnectOn();
                    renderCurrentScreen(true);
                }
        );
        TvPillButton disableBtn = addTextAction(
                getString(R.string.reconnect_on_disable),
                8f,
                this::disableReconnectAssist
        );

        List<View> focusOrder = new ArrayList<>();
        focusOrder.add(backSettingsBtn);
        focusOrder.add(disableBtn);
        wireVerticalFocus(focusOrder);
        return backSettingsBtn;
    }

    private String resolveReconnectKeyTestBody() {
        if (keyTracker.isBothReceived()) {
            return getString(R.string.reconnect_key_body_done);
        }
        if (keyTracker.hasAnyNewKeyReceived()) {
            return getString(R.string.reconnect_key_body_progress);
        }
        if (reconnectKeyMatchState == KeyTargetMatchState.AMBIGUOUS_NAME
                || reconnectKeyMatchState == KeyTargetMatchState.AMBIGUOUS_INPUT) {
            return getString(R.string.reconnect_key_body_recheck);
        }
        if (reconnectKeyMatchState == KeyTargetMatchState.UNVERIFIED_TARGET) {
            return getString(R.string.reconnect_key_body_unverified);
        }
        return getString(R.string.reconnect_key_body);
    }

    private void updateReconnectKeyTestIndicators() {
        boolean leftOk = keyTracker.isLeftReceived();
        boolean rightOk = keyTracker.isRightReceived();
        if (leftKeyCircle != null) {
            leftKeyCircle.setReceived(leftOk);
            leftKeyCircle.setContentDescription(
                    getString(R.string.test_left_label) + " "
                            + getString(leftOk ? R.string.test_received : R.string.test_waiting)
            );
        }
        if (rightKeyCircle != null) {
            rightKeyCircle.setReceived(rightOk);
            rightKeyCircle.setContentDescription(
                    getString(R.string.test_right_label) + " "
                            + getString(rightOk ? R.string.test_received : R.string.test_waiting)
            );
        }
        if (keyStatusBodyView != null) {
            keyStatusBodyView.setText(resolveReconnectKeyTestBody());
        }
        if (reconnectKeyStatusNoteView != null) {
            applyReconnectKeyTestStatusNote(reconnectKeyStatusNoteView, lastObservedReconnectStatus);
        }
    }

    private void disableReconnectAssist() {
        clearReconnectKeyTestState();
        if (reconnectController != null) {
            lastObservedReconnectStatus = reconnectController.disable();
        }
        session.showReconnectOff();
        renderCurrentScreen(true);
    }

    private View buildReconnectOff() {
        addHeading(getString(R.string.reconnect_off_title), 56f);
        addBody(getString(R.string.reconnect_off_body), 27f, 23f, 1.5f);

        TvPillButton backBtn = addPillButton(
                getString(R.string.reconnect_off_back_settings),
                null,
                true,
                false,
                null,
                false,
                324f,
                78f,
                36f,
                () -> {
                    session.showIntro();
                    renderCurrentScreen(true);
                }
        );
        wireVerticalFocus(java.util.Collections.singletonList(backBtn));
        return backBtn;
    }

    private View buildReconnectIssue() {
        ReconnectIssueReason reason = session.getReconnectIssueReason();
        addHeading(resolveReconnectIssueTitle(reason), 56f);
        addBody(resolveReconnectIssueBody(reason), 25f, 16f, 1.48f);

        List<View> focusOrder = new ArrayList<>();
        boolean needsSettings = (reason == ReconnectIssueReason.BLUETOOTH_OFF
                || reason == ReconnectIssueReason.PERMISSION_DENIED_PERMANENT);
        if (needsSettings) {
            TvPillButton settingsBtn = addPillButton(
                    getString(R.string.issue_action_settings),
                    null,
                    true,
                    false,
                    null,
                    false,
                    324f,
                    74f,
                    24f,
                    () -> openSettingsForReconnectIssue(reason)
            );
            focusOrder.add(settingsBtn);
            TvPillButton retryBtn = addTextAction(
                    getString(R.string.issue_action_retry),
                    10f,
                    () -> retryFromReconnectIssue(reason)
            );
            focusOrder.add(retryBtn);
        } else if (reason != ReconnectIssueReason.UNSUPPORTED_OS
                && reason != ReconnectIssueReason.NO_BLE_FEATURE) {
            TvPillButton retryBtn = addPillButton(
                    getString(R.string.issue_action_retry),
                    null,
                    true,
                    false,
                    null,
                    false,
                    324f,
                    74f,
                    24f,
                    () -> retryFromReconnectIssue(reason)
            );
            focusOrder.add(retryBtn);
        } else {
            TvPillButton backBtn = addPillButton(
                    getString(R.string.reconnect_off_back_settings),
                    null,
                    true,
                    false,
                    null,
                    false,
                    324f,
                    74f,
                    24f,
                    () -> {
                        session.showIntro();
                        renderCurrentScreen(true);
                    }
            );
            focusOrder.add(backBtn);
        }

        if (reconnectController != null && reconnectController.getStatus().isEnabled()) {
            TvPillButton disableBtn = addTextAction(
                    getString(R.string.reconnect_on_disable),
                    8f,
                    this::disableReconnectAssist
            );
            focusOrder.add(disableBtn);
        }

        wireVerticalFocus(focusOrder);
        return focusOrder.get(0);
    }

    private void openSettingsForReconnectIssue(ReconnectIssueReason reason) {
        Intent intent;
        if (reason == ReconnectIssueReason.BLUETOOTH_OFF) {
            intent = new Intent(Settings.ACTION_BLUETOOTH_SETTINGS);
        } else {
            intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            intent.setData(Uri.fromParts("package", getPackageName(), null));
        }
        try {
            startActivity(intent);
        } catch (RuntimeException e) {
            try {
                startActivity(new Intent(Settings.ACTION_SETTINGS));
            } catch (RuntimeException ignored) {
                // No settings handler available on this device.
            }
        }
    }

    private void retryFromReconnectIssue(ReconnectIssueReason reason) {
        SetupScreen returnScreen = session.getReconnectIssueReturnScreen();
        if (reason == ReconnectIssueReason.DEVICE_UNAVAILABLE) {
            openReconnectSettingsFlow(session.getReconnectEntryScreen());
            return;
        }
        if (returnScreen == SetupScreen.RECONNECT_ON || returnScreen == SetupScreen.RECONNECT_KEY_TEST) {
            startReconnectKeyTest();
            return;
        }
        if (returnScreen == SetupScreen.RECONNECT_CONFIRM && session.getReconnectSelectedAddress() != null) {
            refreshReconnectConfirmAfterPermission();
            return;
        }
        openReconnectSettingsFlow(session.getReconnectEntryScreen());
    }

    private String resolveReconnectIssueTitle(ReconnectIssueReason reason) {
        if (reason == null) {
            return getString(R.string.reconnect_issue_missing_title);
        }
        switch (reason) {
            case UNSUPPORTED_OS:
            case NO_BLE_FEATURE:
                return getString(R.string.reconnect_issue_unsupported_title);
            case BLUETOOTH_OFF:
                return getString(R.string.reconnect_issue_bt_off_title);
            case PERMISSION_DENIED_SCAN:
            case PERMISSION_DENIED_CONNECT:
            case PERMISSION_DENIED_PERMANENT:
                return getString(R.string.reconnect_issue_perm_title);
            case NO_ELIGIBLE_DEVICES:
                return getString(R.string.reconnect_issue_empty_title);
            case DEVICE_UNAVAILABLE:
            default:
                return getString(R.string.reconnect_issue_missing_title);
        }
    }

    private String resolveReconnectIssueBody(ReconnectIssueReason reason) {
        if (reason == null) {
            return getString(R.string.reconnect_issue_missing_body);
        }
        switch (reason) {
            case UNSUPPORTED_OS:
            case NO_BLE_FEATURE:
                return getString(R.string.reconnect_issue_unsupported_body);
            case BLUETOOTH_OFF:
                return getString(R.string.reconnect_issue_bt_off_body);
            case PERMISSION_DENIED_SCAN:
                return getString(R.string.reconnect_issue_perm_scan_body);
            case PERMISSION_DENIED_CONNECT:
                return getString(R.string.reconnect_issue_perm_connect_body);
            case PERMISSION_DENIED_PERMANENT:
                return getString(R.string.reconnect_issue_perm_perm_body);
            case NO_ELIGIBLE_DEVICES:
                return getString(R.string.reconnect_issue_empty_body);
            case DEVICE_UNAVAILABLE:
            default:
                return getString(R.string.reconnect_issue_missing_body);
        }
    }

    @SuppressWarnings("deprecation")
    private BluetoothDevice getDeviceExtra(Intent intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
        }
        return intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
    }

    private int px(float ref) {
        return Math.round(ref * layoutScale);
    }

    private float pxF(float ref) {
        return ref * layoutScale;
    }
}
