package com.tamako.mizutama.tv.core;

import com.tamako.mizutama.tv.core.NativeReconnectState.Availability;
import com.tamako.mizutama.tv.core.NativeReconnectState.DisableReason;
import com.tamako.mizutama.tv.core.NativeReconnectState.LastResult;
import com.tamako.mizutama.tv.core.NativeReconnectState.Status;
import com.tamako.mizutama.tv.core.NativeReconnectState.TriggerDecision;
import com.tamako.mizutama.tv.core.NativeReconnectState.TriggerRejectReason;
import com.tamako.mizutama.tv.core.NativeReconnectState.TriggerSource;

/**
 * Pure Java state machine and decision policy for native HID reconnect assistance.
 *
 * Design guarantees:
 * - Disabled by default until explicit enable() with a valid MAC address.
 * - Generation + scanGeneration fencing invalidates stale scan/ACL/GATT callbacks.
 * - Concurrency capped at 1 in-flight GATT attempt.
 * - Suppression state (monotonic anchors, ACL arming, scan loss/consumption, MATCH_LOST support)
 *   is exportable/restorable keyed by generation so process death cannot amplify reconnects.
 * - While MATCH_LOST is supported, repeated FIRST_MATCH events do not re-trigger until MATCH_LOST.
 * - Reconciling unchanged scan registration never overwrites the last outcome with MONITORING.
 * - onServiceChanged never triggers overlapping discoverServices(); at most 1 rediscovery runs
 *   after the initial discovery completes (including within a short post-discovery grace window),
 *   strictly bounded by GATT_TIMEOUT_MS total.
 */
public final class NativeReconnectPolicy {
    public static final long GATT_TIMEOUT_MS = 5_000L;
    public static final long GO_ASYNC_SAFETY_TIMEOUT_MS = 5_500L;
    public static final long SERVICE_CHANGE_GRACE_MS = 500L;
    public static final long AUTO_COOLDOWN_MS = 15_000L;
    public static final long MANUAL_COOLDOWN_MS = 5_000L;
    public static final long ACL_DEDUPE_WINDOW_MS = 10_000L;
    public static final int MAX_SERVICE_REDISCOVERY = 1;

    public static final long UNSET = -1L;

    // Android BluetoothGatt / HCI status codes relevant to classifying failures.
    private static final int GATT_CONN_TIMEOUT = 0x08;
    private static final int GATT_CONN_FAIL_ESTABLISH = 0x3E;

    /**
     * Minimal non-identifying suppression state persisted in SharedPreferences, bound to generation.
     */
    public static final class SuppressionState {
        public final long generation;
        public final boolean aclArmed;
        public final long lastAttemptAtMs;
        public final long lastAclEventAtMs;
        public final long lastClockMs;
        public final boolean matchLostSupported;
        public final boolean peerLostSinceLastScan;
        public final boolean firstMatchConsumed;
        public final TriggerSource lastTrigger;

        public SuppressionState(
                long generation,
                boolean aclArmed,
                long lastAttemptAtMs,
                long lastAclEventAtMs,
                long lastClockMs,
                boolean matchLostSupported,
                boolean peerLostSinceLastScan,
                boolean firstMatchConsumed,
                TriggerSource lastTrigger
        ) {
            this.generation = Math.max(0L, generation);
            this.aclArmed = aclArmed;
            this.lastAttemptAtMs = lastAttemptAtMs;
            this.lastAclEventAtMs = lastAclEventAtMs;
            this.lastClockMs = lastClockMs;
            this.matchLostSupported = matchLostSupported;
            this.peerLostSinceLastScan = peerLostSinceLastScan;
            this.firstMatchConsumed = firstMatchConsumed;
            this.lastTrigger = lastTrigger != null ? lastTrigger : TriggerSource.NONE;
        }
    }

    public enum ServiceChangedAction {
        IGNORE,
        EXPIRED,
        DEFER_UNTIL_DISCOVERY_DONE,
        START_REDISCOVERY
    }

    public enum DiscoveryStep {
        IGNORE,
        WAIT_GRACE,
        START_REDISCOVERY,
        FINISH
    }

    public static final class DiscoveryDecision {
        public final DiscoveryStep step;
        public final long graceMs;
        public final LastResult finishResult;
        public final int finishDetailCode;

        private DiscoveryDecision(DiscoveryStep step, long graceMs, LastResult finishResult, int finishDetailCode) {
            this.step = step;
            this.graceMs = graceMs;
            this.finishResult = finishResult;
            this.finishDetailCode = finishDetailCode;
        }

        static DiscoveryDecision ignore() {
            return new DiscoveryDecision(DiscoveryStep.IGNORE, 0L, null, 0);
        }

        static DiscoveryDecision waitGrace(long graceMs) {
            return new DiscoveryDecision(DiscoveryStep.WAIT_GRACE, graceMs, null, 0);
        }

        static DiscoveryDecision rediscover() {
            return new DiscoveryDecision(DiscoveryStep.START_REDISCOVERY, 0L, null, 0);
        }

        static DiscoveryDecision finish(LastResult result, int detailCode) {
            return new DiscoveryDecision(DiscoveryStep.FINISH, 0L, result, detailCode);
        }
    }

    private boolean enabled;
    private String targetAddress;
    private long generation;

    private boolean scanActive;
    private long activeScanGeneration;
    private boolean matchLostSupported;

    private boolean activeAttempt;
    private long activeAttemptId;
    private long nextAttemptId;
    private long activeStartedAtMs = UNSET;
    private int activeRediscoveryCount;
    private boolean activeDiscoverRequested;
    private boolean activeDiscoverInFlight;
    private boolean activeInitialDiscoveryDone;
    private boolean activeRediscoveryPending;
    private LastResult activePendingResult;
    private int activePendingDetailCode;

    private long lastAttemptAtMs = UNSET;
    private long lastAclEventAtMs = UNSET;
    private long lastClockMs = UNSET;

    private boolean aclArmed;
    private boolean peerLostSinceLastScan;
    private boolean firstMatchConsumed;

    private LastResult lastResult = LastResult.IDLE;
    private TriggerSource lastTrigger = TriggerSource.NONE;
    private int lastDetailCode;
    private DisableReason lastDisableReason = DisableReason.NONE;

    public NativeReconnectPolicy() {
    }

    /**
     * Backward-compatible restore when no suppression record is supplied.
     * Conservatively leaves aclArmed=false so an upgrade/missing record cannot trigger an ACL loop.
     */
    public void restore(boolean persistedEnabled, String persistedAddress, long persistedGeneration,
                        LastResult persistedLastResult, int persistedDetailCode) {
        restore(persistedEnabled, persistedAddress, persistedGeneration, persistedLastResult, persistedDetailCode, null);
    }

    /**
     * Restores persisted minimal configuration and generation-bound suppression state.
     * Normalizes an interrupted REQUESTING state to CANCELLED so UI never stalls in-flight.
     * Never auto-enables if persisted values are invalid.
     */
    public void restore(boolean persistedEnabled, String persistedAddress, long persistedGeneration,
                        LastResult persistedLastResult, int persistedDetailCode,
                        SuppressionState suppression) {
        long safeGen = Math.max(0L, persistedGeneration);
        this.generation = safeGen;
        clearActiveAttempt();
        this.scanActive = false;
        this.activeScanGeneration = 0L;

        if (persistedEnabled && NativeReconnectState.isValidBluetoothAddress(persistedAddress)) {
            this.enabled = true;
            this.targetAddress = BleCandidate.normalizeAddress(persistedAddress);
            this.lastDisableReason = DisableReason.NONE;

            if (persistedLastResult == LastResult.REQUESTING) {
                this.lastResult = LastResult.CANCELLED;
                this.lastDetailCode = 0;
            } else {
                this.lastResult = persistedLastResult != null ? persistedLastResult : LastResult.IDLE;
                this.lastDetailCode = persistedDetailCode;
            }

            if (suppression != null && suppression.generation == safeGen) {
                this.aclArmed = suppression.aclArmed;
                this.lastAttemptAtMs = suppression.lastAttemptAtMs;
                this.lastAclEventAtMs = suppression.lastAclEventAtMs;
                this.lastClockMs = suppression.lastClockMs;
                this.matchLostSupported = suppression.matchLostSupported;
                this.peerLostSinceLastScan = suppression.peerLostSinceLastScan;
                this.firstMatchConsumed = suppression.firstMatchConsumed;
                this.lastTrigger = suppression.lastTrigger != null ? suppression.lastTrigger : TriggerSource.NONE;
            } else {
                // Missing or mismatched suppression state: stay conservative until explicit enable or reboot/radio reset.
                this.aclArmed = false;
                this.lastAttemptAtMs = UNSET;
                this.lastAclEventAtMs = UNSET;
                this.lastClockMs = UNSET;
                this.matchLostSupported = false;
                this.peerLostSinceLastScan = false;
                this.firstMatchConsumed = false;
                this.lastTrigger = TriggerSource.NONE;
            }
        } else {
            this.enabled = false;
            this.targetAddress = null;
            this.aclArmed = false;
            this.lastAttemptAtMs = UNSET;
            this.lastAclEventAtMs = UNSET;
            this.lastClockMs = UNSET;
            this.matchLostSupported = false;
            this.peerLostSinceLastScan = false;
            this.firstMatchConsumed = false;
            this.lastTrigger = TriggerSource.NONE;
            this.lastResult = LastResult.IDLE;
            this.lastDetailCode = 0;
            this.lastDisableReason = persistedEnabled ? DisableReason.INVALID_CONFIG : DisableReason.NONE;
        }
    }

    public SuppressionState exportSuppression() {
        return new SuppressionState(
                generation,
                aclArmed,
                lastAttemptAtMs,
                lastAclEventAtMs,
                lastClockMs,
                matchLostSupported,
                peerLostSinceLastScan,
                firstMatchConsumed,
                lastTrigger
        );
    }

    /**
     * Enables monitoring for a single verified bonded address on a new generation.
     * Caller MUST have verified availability, permissions, and bonded LE/DUAL state beforehand.
     */
    public long enable(String verifiedAddress, long nowMs) {
        if (!NativeReconnectState.isValidBluetoothAddress(verifiedAddress)) {
            throw new IllegalArgumentException("Invalid Bluetooth address format");
        }
        String normalized = BleCandidate.normalizeAddress(verifiedAddress);
        this.generation += 1L;
        this.enabled = true;
        this.targetAddress = normalized;
        this.scanActive = false;
        this.activeScanGeneration = 0L;
        this.matchLostSupported = false;
        clearActiveAttempt();
        this.lastAttemptAtMs = UNSET;
        this.lastAclEventAtMs = UNSET;
        this.lastClockMs = normalizeClock(nowMs);
        this.aclArmed = true;
        this.peerLostSinceLastScan = false;
        this.firstMatchConsumed = false;
        this.lastTrigger = TriggerSource.NONE;
        this.lastDetailCode = 0;
        this.lastDisableReason = DisableReason.NONE;
        this.lastResult = LastResult.IDLE;
        return this.generation;
    }

    /**
     * Disables monitoring, clears target address and suppression state, bumps generation,
     * and invalidates any in-flight work.
     */
    public long disable(DisableReason reason, LastResult result) {
        this.generation += 1L;
        this.enabled = false;
        this.targetAddress = null;
        this.scanActive = false;
        this.activeScanGeneration = 0L;
        this.matchLostSupported = false;
        clearActiveAttempt();
        this.lastAttemptAtMs = UNSET;
        this.lastAclEventAtMs = UNSET;
        this.lastClockMs = UNSET;
        this.aclArmed = false;
        this.peerLostSinceLastScan = false;
        this.firstMatchConsumed = false;
        this.lastTrigger = TriggerSource.NONE;
        this.lastDisableReason = reason != null ? reason : DisableReason.USER_DISABLED;
        this.lastResult = result != null ? result : LastResult.IDLE;
        this.lastDetailCode = 0;
        return this.generation;
    }

    /**
     * Updates scan registration state and active scanGeneration without overwriting a recorded
     * success/failure outcome when reconciling unchanged registration.
     */
    public boolean setScanRegistrationState(boolean active, long scanGeneration,
                                            boolean matchLostSupported, int errorCode) {
        if (!enabled) {
            this.scanActive = false;
            this.activeScanGeneration = 0L;
            this.matchLostSupported = false;
            return false;
        }
        boolean nextMatchLost = active && matchLostSupported;
        long nextScanGen = active ? Math.max(0L, scanGeneration) : 0L;
        boolean stateChanged = (this.scanActive != active)
                || (this.matchLostSupported != nextMatchLost)
                || (this.activeScanGeneration != nextScanGen);
        boolean outcomeChanged = false;

        this.scanActive = active;
        this.activeScanGeneration = nextScanGen;
        this.matchLostSupported = nextMatchLost;

        if (!activeAttempt) {
            if (active) {
                if (stateChanged && isNeutralStatus(this.lastResult)) {
                    this.lastResult = LastResult.MONITORING;
                    this.lastDetailCode = 0;
                    outcomeChanged = true;
                }
            } else {
                if (errorCode != 0) {
                    if (this.lastResult != LastResult.ACL_ONLY_MONITORING || this.lastDetailCode != errorCode) {
                        this.lastResult = LastResult.ACL_ONLY_MONITORING;
                        this.lastDetailCode = errorCode;
                        outcomeChanged = true;
                    }
                } else if (this.lastResult == LastResult.MONITORING) {
                    this.lastResult = LastResult.IDLE;
                    this.lastDetailCode = 0;
                    outcomeChanged = true;
                }
            }
        }
        return stateChanged || outcomeChanged;
    }

    public void markScanFailed(int errorCode) {
        if (!enabled) {
            return;
        }
        this.scanActive = false;
        this.activeScanGeneration = 0L;
        this.matchLostSupported = false;
        this.lastDetailCode = errorCode;
        if (!activeAttempt) {
            this.lastResult = LastResult.ACL_ONLY_MONITORING;
        }
    }

    public void markUnavailable(LastResult result, int detailCode) {
        this.scanActive = false;
        this.activeScanGeneration = 0L;
        if (!activeAttempt) {
            this.lastResult = result != null ? result : LastResult.UNAVAILABLE;
            this.lastDetailCode = detailCode;
        }
    }

    public boolean isValidScanGeneration(long eventGeneration, long eventScanGeneration) {
        return enabled
                && eventGeneration == generation
                && activeScanGeneration > 0L
                && eventScanGeneration == activeScanGeneration;
    }

    public void invalidateScanRegistration() {
        this.scanActive = false;
        this.activeScanGeneration = 0L;
    }

    /**
     * Resets monotonic anchors and re-arms automatic triggers after real boot or radio restart.
     * Does NOT enable the feature or clear user preference.
     */
    public void onSystemClockOrRadioReset(long nowMs) {
        clearActiveAttempt();
        this.scanActive = false;
        this.activeScanGeneration = 0L;
        this.matchLostSupported = false;
        this.lastAttemptAtMs = UNSET;
        this.lastAclEventAtMs = UNSET;
        this.lastClockMs = normalizeClock(nowMs);
        this.peerLostSinceLastScan = false;
        this.firstMatchConsumed = false;
        if (enabled) {
            this.aclArmed = true;
        }
    }

    /**
     * Records a CALLBACK_TYPE_MATCH_LOST event for the current target and generation.
     * Allows the next genuine FIRST_MATCH after the minimal floor, without re-arming ACL_CONNECTED.
     * Never initiates a connection.
     */
    public boolean onScanLost(String address, long eventGeneration, long nowMs) {
        if (!enabled || eventGeneration != generation || !matchesTarget(address)) {
            return false;
        }
        handleClockProgress(nowMs);
        this.peerLostSinceLastScan = true;
        this.firstMatchConsumed = false;
        return true;
    }

    /**
     * Records an ACTION_ACL_DISCONNECTED event.
     * Strictly never initiates a connection and never re-arms aclArmed or scan latches.
     */
    public void onAclDisconnected(String address, long nowMs) {
        if (!enabled || !matchesTarget(address)) {
            return;
        }
        handleClockProgress(nowMs);
    }

    /**
     * Evaluates whether a trigger (scan FIRST_MATCH, ACL_CONNECTED, or MANUAL) may start
     * a single short GATT HID check right now.
     */
    public TriggerDecision evaluateTrigger(TriggerSource source, String address, long nowMs, long eventGeneration) {
        if (source == null || source == TriggerSource.NONE) {
            return TriggerDecision.reject(TriggerRejectReason.INVALID_STATE, generation);
        }
        if (!enabled || targetAddress == null) {
            return TriggerDecision.reject(TriggerRejectReason.DISABLED, generation);
        }
        if (eventGeneration != generation) {
            return TriggerDecision.reject(TriggerRejectReason.STALE_GENERATION, generation);
        }
        if (!matchesTarget(address)) {
            return TriggerDecision.reject(TriggerRejectReason.ADDRESS_MISMATCH, generation);
        }

        boolean clockReversed = handleClockProgress(nowMs);
        if (clockReversed && source != TriggerSource.MANUAL) {
            return TriggerDecision.reject(TriggerRejectReason.CLOCK_RESET, generation);
        }

        if (activeAttempt) {
            return TriggerDecision.reject(TriggerRejectReason.IN_FLIGHT, generation);
        }

        long safeNow = normalizeClock(nowMs);

        if (source == TriggerSource.ACL_CONNECTED) {
            if (!aclArmed) {
                return TriggerDecision.reject(TriggerRejectReason.ACL_SUPPRESSED, generation);
            }
            if (isWithinWindow(safeNow, lastAclEventAtMs, ACL_DEDUPE_WINDOW_MS)) {
                return TriggerDecision.reject(TriggerRejectReason.ACL_SUPPRESSED, generation);
            }
            if (isWithinWindow(safeNow, lastAttemptAtMs, AUTO_COOLDOWN_MS)) {
                return TriggerDecision.reject(TriggerRejectReason.COOLDOWN, generation);
            }
            this.lastAclEventAtMs = safeNow;
        } else if (source == TriggerSource.SCAN_FIRST_MATCH) {
            if (matchLostSupported && firstMatchConsumed && !peerLostSinceLastScan) {
                return TriggerDecision.reject(TriggerRejectReason.SCAN_SUPPRESSED, generation);
            }
            boolean freshAfterLoss = peerLostSinceLastScan;
            if (!freshAfterLoss && isWithinWindow(safeNow, lastAttemptAtMs, AUTO_COOLDOWN_MS)) {
                return TriggerDecision.reject(TriggerRejectReason.COOLDOWN, generation);
            }
            if (freshAfterLoss && isWithinWindow(safeNow, lastAttemptAtMs, MANUAL_COOLDOWN_MS)) {
                return TriggerDecision.reject(TriggerRejectReason.COOLDOWN, generation);
            }
        } else if (source == TriggerSource.MANUAL) {
            if (!clockReversed && isWithinWindow(safeNow, lastAttemptAtMs, MANUAL_COOLDOWN_MS)) {
                return TriggerDecision.reject(TriggerRejectReason.COOLDOWN, generation);
            }
        }

        // Allow: start attempt and consume automatic latches before connectGatt() is invoked.
        this.nextAttemptId += 1L;
        this.activeAttempt = true;
        this.activeAttemptId = this.nextAttemptId;
        this.activeStartedAtMs = safeNow;
        this.activeRediscoveryCount = 0;
        this.activeDiscoverRequested = false;
        this.activeDiscoverInFlight = false;
        this.activeInitialDiscoveryDone = false;
        this.activeRediscoveryPending = false;
        this.activePendingResult = null;
        this.activePendingDetailCode = 0;
        this.lastAttemptAtMs = safeNow;
        this.lastTrigger = source;
        this.lastResult = LastResult.REQUESTING;
        this.lastDetailCode = 0;
        if (source == TriggerSource.SCAN_FIRST_MATCH) {
            this.peerLostSinceLastScan = false;
            this.firstMatchConsumed = true;
            this.aclArmed = false;
        } else if (source == TriggerSource.ACL_CONNECTED) {
            this.aclArmed = false;
        }
        return TriggerDecision.allow(generation, activeAttemptId);
    }

    public boolean isCurrentAttempt(long attemptGeneration, long attemptId) {
        return enabled
                && activeAttempt
                && attemptGeneration == generation
                && attemptId == activeAttemptId;
    }

    public boolean markDiscoverRequested(long attemptGeneration, long attemptId) {
        if (!isCurrentAttempt(attemptGeneration, attemptId) || activeDiscoverRequested) {
            return false;
        }
        this.activeDiscoverRequested = true;
        this.activeDiscoverInFlight = true;
        return true;
    }

    public boolean isDiscoverRequested(long attemptGeneration, long attemptId) {
        return isCurrentAttempt(attemptGeneration, attemptId) && activeDiscoverRequested;
    }

    /**
     * Handles onServiceChanged without permitting overlapping discoverServices() calls.
     * - Before discoverServices(): ignored.
     * - While discovery is in flight: first notification defers a single rediscovery until
     *   initial discovery completes; subsequent notifications are ignored.
     * - During short post-discovery grace window: starts the single rediscovery immediately.
     * - At/after total 5s timeout: returns EXPIRED.
     */
    public ServiceChangedAction onServiceChanged(long attemptGeneration, long attemptId, long nowMs) {
        if (!isCurrentAttempt(attemptGeneration, attemptId) || !activeDiscoverRequested) {
            return ServiceChangedAction.IGNORE;
        }
        if (isAttemptTimedOut(attemptGeneration, attemptId, nowMs)) {
            return ServiceChangedAction.EXPIRED;
        }
        if (activeRediscoveryCount >= MAX_SERVICE_REDISCOVERY) {
            return ServiceChangedAction.IGNORE;
        }
        if (activeDiscoverInFlight) {
            if (this.activeRediscoveryPending) {
                return ServiceChangedAction.IGNORE;
            }
            this.activeRediscoveryPending = true;
            return ServiceChangedAction.DEFER_UNTIL_DISCOVERY_DONE;
        }
        if (activeInitialDiscoveryDone) {
            this.activeInitialDiscoveryDone = false;
            this.activeRediscoveryPending = false;
            this.activeRediscoveryCount += 1;
            this.activeDiscoverInFlight = true;
            return ServiceChangedAction.START_REDISCOVERY;
        }
        return ServiceChangedAction.IGNORE;
    }

    /**
     * Handles onServicesDiscovered for the current in-flight discovery round.
     * Ignores callbacks arriving before discoverServices() or outside an active round.
     */
    public DiscoveryDecision onServicesDiscovered(long attemptGeneration, long attemptId,
                                                  LastResult roundResult, int roundDetailCode,
                                                  boolean gattSuccess, long nowMs) {
        if (!isCurrentAttempt(attemptGeneration, attemptId)
                || !activeDiscoverRequested
                || !activeDiscoverInFlight) {
            return DiscoveryDecision.ignore();
        }
        if (isAttemptTimedOut(attemptGeneration, attemptId, nowMs)) {
            return DiscoveryDecision.finish(
                    getPendingResultOrDefault(roundResult),
                    activePendingResult != null ? activePendingDetailCode : roundDetailCode
            );
        }

        this.activeDiscoverInFlight = false;

        if (activeRediscoveryCount == 0) {
            this.activePendingResult = roundResult;
            this.activePendingDetailCode = roundDetailCode;

            if (activeRediscoveryPending) {
                this.activeRediscoveryPending = false;
                this.activeRediscoveryCount = 1;
                this.activeDiscoverInFlight = true;
                return DiscoveryDecision.rediscover();
            }

            if (gattSuccess) {
                long graceMs = Math.min(SERVICE_CHANGE_GRACE_MS, getRemainingTimeoutMs(attemptGeneration, attemptId, nowMs));
                if (graceMs > 0L) {
                    this.activeInitialDiscoveryDone = true;
                    return DiscoveryDecision.waitGrace(graceMs);
                }
            }
        }

        return DiscoveryDecision.finish(roundResult, roundDetailCode);
    }

    public long getRemainingTimeoutMs(long attemptGeneration, long attemptId, long nowMs) {
        if (!isCurrentAttempt(attemptGeneration, attemptId) || activeStartedAtMs == UNSET) {
            return 0L;
        }
        long safeNow = normalizeClock(nowMs);
        if (safeNow < activeStartedAtMs) {
            return 0L;
        }
        long elapsed = safeNow - activeStartedAtMs;
        return elapsed >= GATT_TIMEOUT_MS ? 0L : (GATT_TIMEOUT_MS - elapsed);
    }

    public LastResult getPendingResultOrDefault(LastResult fallback) {
        return activePendingResult != null ? activePendingResult : fallback;
    }

    public int getPendingDetailCodeOrDefault(int fallback) {
        return activePendingResult != null ? activePendingDetailCode : fallback;
    }

    public boolean isAttemptTimedOut(long attemptGeneration, long attemptId, long nowMs) {
        if (!isCurrentAttempt(attemptGeneration, attemptId)) {
            return true;
        }
        if (activeStartedAtMs == UNSET) {
            return true;
        }
        long safeNow = normalizeClock(nowMs);
        if (safeNow < activeStartedAtMs) {
            return true;
        }
        return (safeNow - activeStartedAtMs) >= GATT_TIMEOUT_MS;
    }

    public boolean onAttemptFinished(long attemptGeneration, long attemptId, LastResult result, int detailCode) {
        if (!activeAttempt || attemptGeneration != generation || attemptId != activeAttemptId) {
            return false;
        }
        clearActiveAttempt();
        this.lastResult = result != null ? result : LastResult.CONNECT_FAILED;
        this.lastDetailCode = detailCode;
        return true;
    }

    public boolean onAttemptAborted(LastResult result) {
        if (!activeAttempt) {
            return false;
        }
        clearActiveAttempt();
        this.lastResult = result != null ? result : LastResult.CANCELLED;
        this.lastDetailCode = 0;
        return true;
    }

    public boolean matchesTarget(String rawAddress) {
        if (targetAddress == null || !NativeReconnectState.isValidBluetoothAddress(rawAddress)) {
            return false;
        }
        return targetAddress.equals(BleCandidate.normalizeAddress(rawAddress));
    }

    public boolean isEnabled() {
        return enabled;
    }

    public String getTargetAddress() {
        return targetAddress;
    }

    public long getGeneration() {
        return generation;
    }

    public boolean isScanActive() {
        return scanActive;
    }

    public long getActiveScanGeneration() {
        return activeScanGeneration;
    }

    public boolean isAttemptInProgress() {
        return activeAttempt;
    }

    public boolean isAclArmed() {
        return aclArmed;
    }

    public boolean isMatchLostSupported() {
        return matchLostSupported;
    }

    public boolean isFirstMatchConsumed() {
        return firstMatchConsumed;
    }

    public boolean isPeerLostSinceLastScan() {
        return peerLostSinceLastScan;
    }

    public LastResult getLastResult() {
        return lastResult;
    }

    public TriggerSource getLastTrigger() {
        return lastTrigger;
    }

    public int getLastDetailCode() {
        return lastDetailCode;
    }

    public Status buildStatus(Availability availability) {
        boolean aclActive = enabled
                && (availability == Availability.AVAILABLE || availability == Availability.SCANNER_UNAVAILABLE);
        return new Status(
                availability,
                enabled,
                enabled && scanActive,
                aclActive,
                activeAttempt,
                targetAddress,
                generation,
                lastResult,
                lastTrigger,
                lastDetailCode,
                lastDisableReason,
                enabled && scanActive && matchLostSupported
        );
    }

    public static LastResult classifyGattFailureStatus(int status) {
        if (status == GATT_CONN_TIMEOUT || status == GATT_CONN_FAIL_ESTABLISH) {
            return LastResult.PEER_NOT_FOUND;
        }
        return LastResult.CONNECT_FAILED;
    }

    private static boolean isNeutralStatus(LastResult result) {
        return result == null
                || result == LastResult.IDLE
                || result == LastResult.ACL_ONLY_MONITORING
                || result == LastResult.PERMISSION_DENIED
                || result == LastResult.UNAVAILABLE;
    }

    /**
     * Evaluates whether a clock reading jumped backward relative to lastClockMs.
     * On reversal, anchors existing cooldown timestamps to nowMs rather than expiring them.
     */
    private boolean handleClockProgress(long nowMs) {
        long safeNow = normalizeClock(nowMs);
        if (lastClockMs != UNSET && safeNow < lastClockMs) {
            this.lastClockMs = safeNow;
            if (this.lastAttemptAtMs != UNSET) {
                this.lastAttemptAtMs = safeNow;
            }
            if (this.lastAclEventAtMs != UNSET) {
                this.lastAclEventAtMs = safeNow;
            }
            return true;
        }
        this.lastClockMs = safeNow;
        return false;
    }

    private void clearActiveAttempt() {
        this.activeAttempt = false;
        this.activeAttemptId = 0L;
        this.activeStartedAtMs = UNSET;
        this.activeRediscoveryCount = 0;
        this.activeDiscoverRequested = false;
        this.activeDiscoverInFlight = false;
        this.activeInitialDiscoveryDone = false;
        this.activeRediscoveryPending = false;
        this.activePendingResult = null;
        this.activePendingDetailCode = 0;
    }

    private static long normalizeClock(long nowMs) {
        return Math.max(0L, nowMs);
    }

    private static boolean isWithinWindow(long nowMs, long anchorMs, long windowMs) {
        if (anchorMs == UNSET) {
            return false;
        }
        if (nowMs < anchorMs) {
            return true;
        }
        return (nowMs - anchorMs) < windowMs;
    }
}
