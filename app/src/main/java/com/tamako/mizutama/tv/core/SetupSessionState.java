package com.tamako.mizutama.tv.core;

/**
 * Pure Java state machine and generation guard for BLE scan and OS bonding.
 */
public final class SetupSessionState {
    // Mirrors android.bluetooth.BluetoothDevice bond state constants.
    public static final int BOND_NONE = 10;
    public static final int BOND_BONDING = 11;
    public static final int BOND_BONDED = 12;
    public static final long EARLY_BOND_NONE_GRACE_MS = 2_500L;

    public enum BondEventResult {
        IGNORED,
        STILL_BONDING,
        SUCCEEDED,
        FAILED_OR_CANCELLED
    }

    private SetupScreen screen = SetupScreen.INTRO;
    private SetupScreen listOriginScreen = SetupScreen.PICK_PRIMARY;
    private SetupScreen issueReturnScreen = SetupScreen.INTRO;
    private IssueReason issueReason = null;
    private int scanErrorCode = 0;

    private long scanGeneration = 0L;
    private boolean scanning = false;

    private long bondGeneration = 0L;
    private boolean bonding = false;
    private boolean sawBonding = false;
    private long bondStartedAtMs = 0L;
    private String bondingAddress = null;
    private String selectedAddress = null;
    private boolean selectedAlreadyBonded = false;
    private int otherPageIndex = 0;

    // Isolated state for experimental native reconnect assistance UI (API 31+).
    private long reconnectToken = 0L;
    private SetupScreen reconnectEntryScreen = SetupScreen.INTRO;
    private SetupScreen reconnectIssueReturnScreen = SetupScreen.INTRO;
    private NativeReconnectUiHelper.ReconnectIssueReason reconnectIssueReason = null;
    private String reconnectSelectedAddress = null;
    private String reconnectSelectedName = null;
    private int reconnectPageIndex = 0;

    public SetupScreen getScreen() {
        return screen;
    }

    public SetupScreen getListOriginScreen() {
        return listOriginScreen;
    }

    public SetupScreen getIssueReturnScreen() {
        return issueReturnScreen;
    }

    public IssueReason getIssueReason() {
        return issueReason;
    }

    public int getScanErrorCode() {
        return scanErrorCode;
    }

    public long getScanGeneration() {
        return scanGeneration;
    }

    public boolean isScanning() {
        return scanning;
    }

    public long getBondGeneration() {
        return bondGeneration;
    }

    public boolean isBonding() {
        return bonding;
    }

    public String getBondingAddress() {
        return bondingAddress;
    }

    public String getSelectedAddress() {
        return selectedAddress;
    }

    public boolean isSelectedAlreadyBonded() {
        return selectedAlreadyBonded;
    }

    public int getOtherPageIndex() {
        return otherPageIndex;
    }

    public void setOtherPageIndex(int index) {
        this.otherPageIndex = Math.max(0, index);
    }

    public void showIntro() {
        invalidateScan();
        cancelBondWait();
        invalidateReconnectState();
        this.screen = SetupScreen.INTRO;
        this.issueReason = null;
    }

    public long beginScan() {
        cancelBondWait();
        invalidateReconnectState();
        scanGeneration++;
        scanning = true;
        issueReason = null;
        scanErrorCode = 0;
        otherPageIndex = 0;
        screen = SetupScreen.SCANNING;
        return scanGeneration;
    }

    public boolean isScanGenerationCurrent(long generation) {
        return scanning && generation == scanGeneration;
    }

    public boolean finishScan(long generation, boolean hasAnyCandidates) {
        if (!isScanGenerationCurrent(generation)) {
            return false;
        }
        scanning = false;
        scanGeneration++;
        if (hasAnyCandidates) {
            screen = SetupScreen.PICK_PRIMARY;
            listOriginScreen = SetupScreen.PICK_PRIMARY;
            issueReason = null;
        } else {
            showIssue(IssueReason.NO_DEVICES_FOUND, SetupScreen.INTRO, 0);
        }
        return true;
    }

    public boolean hasSawBonding() {
        return sawBonding;
    }

    public void stopScanManually() {
        stopScanManually(false);
    }

    public void stopScanManually(boolean hasAnyCandidates) {
        invalidateScan();
        if (hasAnyCandidates) {
            screen = SetupScreen.PICK_PRIMARY;
            listOriginScreen = SetupScreen.PICK_PRIMARY;
            issueReason = null;
        } else {
            screen = SetupScreen.INTRO;
        }
    }

    public void invalidateScan() {
        if (scanning) {
            scanning = false;
        }
        scanGeneration++;
    }

    public void showPickPrimary() {
        invalidateScan();
        cancelBondWait();
        screen = SetupScreen.PICK_PRIMARY;
        listOriginScreen = SetupScreen.PICK_PRIMARY;
        issueReason = null;
    }

    public void showPickOther() {
        invalidateScan();
        cancelBondWait();
        screen = SetupScreen.PICK_OTHER;
        listOriginScreen = SetupScreen.PICK_OTHER;
        issueReason = null;
    }

    public void selectCandidate(String rawAddress, boolean alreadyBonded, SetupScreen origin) {
        invalidateScan();
        cancelBondWait();
        this.selectedAddress = BleCandidate.normalizeAddress(rawAddress);
        this.selectedAlreadyBonded = alreadyBonded;
        this.listOriginScreen = (origin == SetupScreen.PICK_OTHER)
                ? SetupScreen.PICK_OTHER
                : SetupScreen.PICK_PRIMARY;
        this.screen = SetupScreen.CONFIRM_PAIR;
        this.issueReason = null;
    }

    public long beginBond(String rawAddress) {
        return beginBond(rawAddress, 0L, false);
    }

    public long beginBond(String rawAddress, long nowMs, boolean alreadyBonding) {
        invalidateScan();
        bondGeneration++;
        bonding = true;
        sawBonding = alreadyBonding;
        bondStartedAtMs = nowMs;
        bondingAddress = BleCandidate.normalizeAddress(rawAddress);
        selectedAddress = bondingAddress;
        screen = SetupScreen.PAIRING;
        issueReason = null;
        return bondGeneration;
    }

    public boolean isCurrentPairConfirmation(long generation, String rawAddress) {
        if (screen != SetupScreen.CONFIRM_PAIR || bonding || generation != bondGeneration) {
            return false;
        }
        String normalized = BleCandidate.normalizeAddress(rawAddress);
        return !normalized.isEmpty() && normalized.equals(selectedAddress);
    }

    public boolean isBondGenerationCurrent(long generation) {
        return bonding && generation == bondGeneration;
    }

    public void cancelBondWait() {
        if (bonding) {
            bonding = false;
        }
        sawBonding = false;
        bondStartedAtMs = 0L;
        bondGeneration++;
        bondingAddress = null;
    }

    /**
     * Validates an incoming bond state change using the generation token, target
     * device address, and the OS's actual bondState value.
     */
    public BondEventResult handleBondStateChanged(long generation, String rawAddress, int actualOsBondState) {
        return handleBondStateChanged(generation, rawAddress, actualOsBondState, -1, 0L);
    }

    public BondEventResult handleBondStateChanged(
            long generation,
            String rawAddress,
            int actualOsBondState,
            int previousOsBondState,
            long nowMs
    ) {
        if (!isBondGenerationCurrent(generation)) {
            return BondEventResult.IGNORED;
        }
        String normalized = BleCandidate.normalizeAddress(rawAddress);
        if (bondingAddress == null || !bondingAddress.equals(normalized)) {
            return BondEventResult.IGNORED;
        }
        if (actualOsBondState == BOND_BONDED) {
            bonding = false;
            sawBonding = false;
            bondStartedAtMs = 0L;
            bondGeneration++;
            selectedAlreadyBonded = true;
            return BondEventResult.SUCCEEDED;
        }
        if (actualOsBondState == BOND_BONDING) {
            sawBonding = true;
            return BondEventResult.STILL_BONDING;
        }
        if (actualOsBondState == BOND_NONE) {
            if (previousOsBondState == BOND_BONDING) {
                sawBonding = true;
            }
            if (!sawBonding && bondStartedAtMs > 0L
                    && nowMs >= bondStartedAtMs
                    && (nowMs - bondStartedAtMs) < EARLY_BOND_NONE_GRACE_MS) {
                return BondEventResult.STILL_BONDING;
            }
            bonding = false;
            sawBonding = false;
            bondStartedAtMs = 0L;
            bondGeneration++;
            return BondEventResult.FAILED_OR_CANCELLED;
        }
        return BondEventResult.IGNORED;
    }

    public void showPairNoInput() {
        invalidateScan();
        cancelBondWait();
        screen = SetupScreen.PAIR_NO_INPUT;
        issueReason = null;
    }

    public void showKeyTest() {
        invalidateScan();
        cancelBondWait();
        screen = SetupScreen.KEY_TEST;
        issueReason = null;
    }

    public void showDone() {
        invalidateScan();
        cancelBondWait();
        invalidateReconnectState();
        screen = SetupScreen.DONE;
        issueReason = null;
    }

    public void showIssue(IssueReason reason, SetupScreen returnScreen, int errorCode) {
        invalidateScan();
        cancelBondWait();
        invalidateReconnectState();
        this.issueReason = reason;
        this.issueReturnScreen = (returnScreen != null) ? returnScreen : SetupScreen.INTRO;
        this.scanErrorCode = errorCode;
        this.screen = SetupScreen.ISSUE;
    }

    // -------------------------------------------------------------------------
    // Isolated reconnect assist UI navigation (API 31+)
    // -------------------------------------------------------------------------

    public long getReconnectToken() {
        return reconnectToken;
    }

    public long prepareReconnectEntry(SetupScreen entryScreen) {
        if (entryScreen == SetupScreen.INTRO || entryScreen == SetupScreen.DONE) {
            this.reconnectEntryScreen = entryScreen;
        }
        this.reconnectToken++;
        return this.reconnectToken;
    }

    public boolean isReconnectTokenCurrent(long token) {
        return token == reconnectToken;
    }

    public SetupScreen getReconnectEntryScreen() {
        return reconnectEntryScreen;
    }

    public SetupScreen getReconnectIssueReturnScreen() {
        return reconnectIssueReturnScreen;
    }

    public NativeReconnectUiHelper.ReconnectIssueReason getReconnectIssueReason() {
        return reconnectIssueReason;
    }

    public String getReconnectSelectedAddress() {
        return reconnectSelectedAddress;
    }

    public String getReconnectSelectedName() {
        return reconnectSelectedName;
    }

    public int getReconnectPageIndex() {
        return reconnectPageIndex;
    }

    public void setReconnectPageIndex(int index) {
        this.reconnectPageIndex = Math.max(0, index);
    }

    public long showReconnectPick(SetupScreen entryScreen) {
        invalidateScan();
        cancelBondWait();
        if (entryScreen == SetupScreen.INTRO || entryScreen == SetupScreen.DONE) {
            this.reconnectEntryScreen = entryScreen;
        }
        this.reconnectToken++;
        this.reconnectIssueReason = null;
        this.reconnectSelectedAddress = null;
        this.reconnectSelectedName = null;
        this.screen = SetupScreen.RECONNECT_PICK;
        return this.reconnectToken;
    }

    public long selectReconnectCandidate(String rawAddress, String displayName) {
        invalidateScan();
        cancelBondWait();
        this.reconnectToken++;
        this.reconnectIssueReason = null;
        this.reconnectSelectedAddress = BleCandidate.normalizeAddress(rawAddress);
        this.reconnectSelectedName = BleCandidate.normalizeName(displayName);
        this.screen = SetupScreen.RECONNECT_CONFIRM;
        return this.reconnectToken;
    }

    public long showReconnectOn(SetupScreen entryScreen) {
        invalidateScan();
        cancelBondWait();
        if (entryScreen == SetupScreen.INTRO || entryScreen == SetupScreen.DONE) {
            this.reconnectEntryScreen = entryScreen;
        }
        this.reconnectToken++;
        this.reconnectIssueReason = null;
        this.screen = SetupScreen.RECONNECT_ON;
        return this.reconnectToken;
    }

    public long showReconnectOn() {
        return showReconnectOn(null);
    }

    public long showReconnectKeyTest() {
        invalidateScan();
        cancelBondWait();
        this.reconnectToken++;
        this.reconnectIssueReason = null;
        this.screen = SetupScreen.RECONNECT_KEY_TEST;
        return this.reconnectToken;
    }

    public long showReconnectOff() {
        invalidateScan();
        cancelBondWait();
        this.reconnectToken++;
        this.reconnectIssueReason = null;
        this.reconnectSelectedAddress = null;
        this.reconnectSelectedName = null;
        this.screen = SetupScreen.RECONNECT_OFF;
        return this.reconnectToken;
    }

    public long showReconnectIssue(
            NativeReconnectUiHelper.ReconnectIssueReason reason,
            SetupScreen returnScreen,
            SetupScreen entryScreen
    ) {
        invalidateScan();
        cancelBondWait();
        if (entryScreen == SetupScreen.INTRO || entryScreen == SetupScreen.DONE) {
            this.reconnectEntryScreen = entryScreen;
        }
        this.reconnectToken++;
        this.reconnectIssueReason = reason;
        this.reconnectIssueReturnScreen = (returnScreen != null) ? returnScreen : this.reconnectEntryScreen;
        this.screen = SetupScreen.RECONNECT_ISSUE;
        return this.reconnectToken;
    }

    public void invalidateReconnectState() {
        this.reconnectToken++;
        this.reconnectIssueReason = null;
        this.reconnectSelectedAddress = null;
        this.reconnectSelectedName = null;
        this.reconnectPageIndex = 0;
    }

    public boolean shouldAnimateRipple() {
        return screen == SetupScreen.SCANNING || screen == SetupScreen.PAIRING;
    }

    /**
     * Applies one-step back navigation. Returns the new screen, or null when the
     * caller should finish the Activity (from INTRO).
     */
    public SetupScreen navigateBack() {
        switch (screen) {
            case INTRO:
                invalidateScan();
                cancelBondWait();
                return null;
            case SCANNING:
                stopScanManually();
                return screen;
            case PICK_PRIMARY:
                showIntro();
                return screen;
            case PICK_OTHER:
                showPickPrimary();
                return screen;
            case CONFIRM_PAIR:
                if (listOriginScreen == SetupScreen.PICK_OTHER) {
                    showPickOther();
                } else {
                    showPickPrimary();
                }
                return screen;
            case PAIRING:
                cancelBondWait();
                screen = SetupScreen.CONFIRM_PAIR;
                return screen;
            case PAIR_NO_INPUT:
                showPickPrimary();
                return screen;
            case KEY_TEST:
                showPickPrimary();
                return screen;
            case DONE:
                showKeyTest();
                return screen;
            case ISSUE:
                SetupScreen target = issueReturnScreen != null ? issueReturnScreen : SetupScreen.INTRO;
                issueReason = null;
                screen = target;
                return screen;
            case RECONNECT_PICK: {
                SetupScreen entry = (reconnectEntryScreen == SetupScreen.DONE)
                        ? SetupScreen.DONE
                        : SetupScreen.INTRO;
                invalidateReconnectState();
                screen = entry;
                return screen;
            }
            case RECONNECT_CONFIRM:
                reconnectToken++;
                reconnectSelectedAddress = null;
                reconnectSelectedName = null;
                screen = SetupScreen.RECONNECT_PICK;
                return screen;
            case RECONNECT_ON: {
                SetupScreen entry = (reconnectEntryScreen == SetupScreen.DONE)
                        ? SetupScreen.DONE
                        : SetupScreen.INTRO;
                invalidateReconnectState();
                screen = entry;
                return screen;
            }
            case RECONNECT_KEY_TEST:
                reconnectToken++;
                screen = SetupScreen.RECONNECT_ON;
                return screen;
            case RECONNECT_OFF:
                showIntro();
                return screen;
            case RECONNECT_ISSUE: {
                SetupScreen reconnectTarget = reconnectIssueReturnScreen != null
                        ? reconnectIssueReturnScreen
                        : SetupScreen.INTRO;
                reconnectIssueReason = null;
                reconnectToken++;
                screen = reconnectTarget;
                return screen;
            }
            default:
                showIntro();
                return screen;
        }
    }
}
