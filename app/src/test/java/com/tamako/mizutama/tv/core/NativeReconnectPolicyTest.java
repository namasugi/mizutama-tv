package com.tamako.mizutama.tv.core;

import com.tamako.mizutama.tv.core.NativeReconnectState.Availability;
import com.tamako.mizutama.tv.core.NativeReconnectState.DeviceType;
import com.tamako.mizutama.tv.core.NativeReconnectState.DisableReason;
import com.tamako.mizutama.tv.core.NativeReconnectState.LastResult;
import com.tamako.mizutama.tv.core.NativeReconnectState.PairedDeviceInfo;
import com.tamako.mizutama.tv.core.NativeReconnectState.Status;
import com.tamako.mizutama.tv.core.NativeReconnectState.TriggerDecision;
import com.tamako.mizutama.tv.core.NativeReconnectState.TriggerRejectReason;
import com.tamako.mizutama.tv.core.NativeReconnectState.TriggerSource;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class NativeReconnectPolicyTest {
    private static final String ADDR_A = "AA:BB:CC:DD:EE:01";
    private static final String ADDR_B = "AA:BB:CC:DD:EE:02";

    @Test
    public void disabledByDefaultAndRefusesTriggers() {
        NativeReconnectPolicy policy = new NativeReconnectPolicy();
        assertFalse(policy.isEnabled());
        assertNull(policy.getTargetAddress());
        assertEquals(0L, policy.getGeneration());
        assertEquals(LastResult.IDLE, policy.getLastResult());

        assertEquals(TriggerRejectReason.DISABLED,
                policy.evaluateTrigger(TriggerSource.SCAN_FIRST_MATCH, ADDR_A, 1_000L, 0L).getRejectReason());
        assertEquals(TriggerRejectReason.DISABLED,
                policy.evaluateTrigger(TriggerSource.ACL_CONNECTED, ADDR_A, 1_000L, 0L).getRejectReason());
        assertEquals(TriggerRejectReason.DISABLED,
                policy.evaluateTrigger(TriggerSource.MANUAL, ADDR_A, 1_000L, 0L).getRejectReason());
    }

    @Test
    public void enablesOnlyValidAddressAndMatchesCaseInsensitively() {
        NativeReconnectPolicy policy = new NativeReconnectPolicy();
        boolean threw = false;
        try {
            policy.enable("not-a-mac", 100L);
        } catch (IllegalArgumentException expected) {
            threw = true;
        }
        assertTrue(threw);
        assertFalse(policy.isEnabled());

        long gen = policy.enable("aa:bb:cc:dd:ee:01", 100L);
        assertEquals(1L, gen);
        assertTrue(policy.isEnabled());
        assertEquals(ADDR_A, policy.getTargetAddress());
        assertTrue(policy.matchesTarget("AA:BB:CC:DD:EE:01"));
        assertTrue(policy.matchesTarget("aa:bb:cc:dd:ee:01"));
        assertFalse(policy.matchesTarget(ADDR_B));
        assertFalse(policy.matchesTarget("garbage"));
    }

    @Test
    public void restoreRejectsInvalidPersistedConfigAndTracksPermissionDenied() {
        NativeReconnectPolicy policy = new NativeReconnectPolicy();
        policy.restore(true, "invalid-address", 3L, LastResult.MONITORING, 0);
        assertFalse(policy.isEnabled());
        assertNull(policy.getTargetAddress());
        assertEquals(3L, policy.getGeneration());

        Status status = policy.buildStatus(Availability.MISSING_PERMISSION);
        assertEquals(Availability.MISSING_PERMISSION, status.getAvailability());
        assertFalse(status.isEnabled());
        assertFalse(status.isAclFallbackActive());
        assertEquals(DisableReason.INVALID_CONFIG, status.getLastDisableReason());

        policy.restore(true, ADDR_A, 4L, LastResult.PERMISSION_DENIED, 0);
        assertTrue(policy.isEnabled());
        assertEquals(ADDR_A, policy.getTargetAddress());
        assertEquals(LastResult.PERMISSION_DENIED, policy.getLastResult());
    }

    @Test
    public void disableOnUnbondedClearsTargetAndBumpsGeneration() {
        NativeReconnectPolicy policy = new NativeReconnectPolicy();
        long gen1 = policy.enable(ADDR_A, 1_000L);
        TriggerDecision d1 = policy.evaluateTrigger(TriggerSource.SCAN_FIRST_MATCH, ADDR_A, 2_000L, gen1);
        assertTrue(d1.isAllowed());

        long gen2 = policy.disable(DisableReason.TARGET_UNBONDED, LastResult.TARGET_UNBONDED);
        assertEquals(gen1 + 1L, gen2);
        assertFalse(policy.isEnabled());
        assertNull(policy.getTargetAddress());
        assertFalse(policy.isAttemptInProgress());
        assertFalse(policy.isCurrentAttempt(gen1, d1.getAttemptId()));

        Status status = policy.buildStatus(Availability.AVAILABLE);
        assertEquals(DisableReason.TARGET_UNBONDED, status.getLastDisableReason());
        assertEquals(LastResult.TARGET_UNBONDED, status.getLastResult());
    }

    @Test
    public void staleGenerationAndAttemptCallbacksAreIgnored() {
        NativeReconnectPolicy policy = new NativeReconnectPolicy();
        long gen1 = policy.enable(ADDR_A, 1_000L);
        TriggerDecision d1 = policy.evaluateTrigger(TriggerSource.SCAN_FIRST_MATCH, ADDR_A, 1_000L, gen1);
        assertTrue(d1.isAllowed());

        // Stale generation trigger rejected
        TriggerDecision stale = policy.evaluateTrigger(TriggerSource.SCAN_FIRST_MATCH, ADDR_A, 30_000L, gen1 - 1L);
        assertFalse(stale.isAllowed());
        assertEquals(TriggerRejectReason.STALE_GENERATION, stale.getRejectReason());

        // Wrong attemptId cannot finish active attempt
        assertFalse(policy.onAttemptFinished(gen1, d1.getAttemptId() + 99L, LastResult.HID_SERVICE_FOUND, 0));
        assertTrue(policy.isAttemptInProgress());

        // Switching target invalidates previous generation and attempt
        long gen2 = policy.enable(ADDR_B, 2_000L);
        assertEquals(gen1 + 1L, gen2);
        assertFalse(policy.isCurrentAttempt(gen1, d1.getAttemptId()));
        assertFalse(policy.onAttemptFinished(gen1, d1.getAttemptId(), LastResult.HID_SERVICE_FOUND, 0));
        assertFalse(policy.onScanLost(ADDR_A, gen1, 3_000L));
    }

    @Test
    public void rejectsConcurrentAndMismatchedDeviceTriggers() {
        NativeReconnectPolicy policy = new NativeReconnectPolicy();
        long gen = policy.enable(ADDR_A, 1_000L);

        assertEquals(TriggerRejectReason.ADDRESS_MISMATCH,
                policy.evaluateTrigger(TriggerSource.SCAN_FIRST_MATCH, ADDR_B, 1_000L, gen).getRejectReason());

        TriggerDecision first = policy.evaluateTrigger(TriggerSource.SCAN_FIRST_MATCH, ADDR_A, 1_000L, gen);
        assertTrue(first.isAllowed());
        assertTrue(policy.isAttemptInProgress());
        assertEquals(LastResult.REQUESTING, policy.getLastResult());

        // Concurrent scan, ACL (e.g. from our own connectGatt), and manual triggers all blocked
        assertEquals(TriggerRejectReason.IN_FLIGHT,
                policy.evaluateTrigger(TriggerSource.SCAN_FIRST_MATCH, ADDR_A, 2_000L, gen).getRejectReason());
        assertEquals(TriggerRejectReason.IN_FLIGHT,
                policy.evaluateTrigger(TriggerSource.ACL_CONNECTED, ADDR_A, 2_000L, gen).getRejectReason());
        assertEquals(TriggerRejectReason.IN_FLIGHT,
                policy.evaluateTrigger(TriggerSource.MANUAL, ADDR_A, 2_000L, gen).getRejectReason());
    }

    @Test
    public void aclDisconnectedNeverTriggersOrRearmsAndAutoAttemptSuppressesAclFlapping() {
        NativeReconnectPolicy policy = new NativeReconnectPolicy();
        long gen = policy.enable(ADDR_A, 1_000L);

        // First ACL_CONNECTED allowed when freshly enabled
        TriggerDecision acl1 = policy.evaluateTrigger(TriggerSource.ACL_CONNECTED, ADDR_A, 2_000L, gen);
        assertTrue(acl1.isAllowed());
        assertFalse(policy.isAclArmed());
        assertTrue(policy.onAttemptFinished(gen, acl1.getAttemptId(), LastResult.HID_SERVICE_FOUND, 0));

        // Rapid disconnect + reconnect loop must NEVER amplify, even after cooldown passes
        policy.onAclDisconnected(ADDR_A, 3_000L);
        assertFalse(policy.isAttemptInProgress());
        assertFalse(policy.isAclArmed());

        TriggerDecision aclDup = policy.evaluateTrigger(TriggerSource.ACL_CONNECTED, ADDR_A, 5_000L, gen);
        assertFalse(aclDup.isAllowed());
        assertEquals(TriggerRejectReason.ACL_SUPPRESSED, aclDup.getRejectReason());

        TriggerDecision aclLater = policy.evaluateTrigger(TriggerSource.ACL_CONNECTED, ADDR_A, 60_000L, gen);
        assertFalse(aclLater.isAllowed());
        assertEquals(TriggerRejectReason.ACL_SUPPRESSED, aclLater.getRejectReason());
    }

    @Test
    public void scanMatchLostAllowsFreshFirstMatchAfterFloorWithoutRearmingAcl() {
        NativeReconnectPolicy policy = new NativeReconnectPolicy();
        long gen = policy.enable(ADDR_A, 10_000L);

        TriggerDecision scan1 = policy.evaluateTrigger(TriggerSource.SCAN_FIRST_MATCH, ADDR_A, 10_000L, gen);
        assertTrue(scan1.isAllowed());
        assertFalse(policy.isAclArmed());
        assertTrue(policy.onAttemptFinished(gen, scan1.getAttemptId(), LastResult.PEER_NOT_FOUND, 0));

        // MATCH_LOST never starts an attempt and does not re-arm ACL_CONNECTED
        assertTrue(policy.onScanLost(ADDR_A, gen, 12_000L));
        assertFalse(policy.isAttemptInProgress());
        assertFalse(policy.isAclArmed());

        // Still suppressed inside minimal 5s floor
        assertEquals(TriggerRejectReason.COOLDOWN,
                policy.evaluateTrigger(TriggerSource.SCAN_FIRST_MATCH, ADDR_A, 14_999L, gen).getRejectReason());

        // Genuine FIRST_MATCH after MATCH_LOST and 5s floor is allowed
        TriggerDecision scan2 = policy.evaluateTrigger(TriggerSource.SCAN_FIRST_MATCH, ADDR_A, 15_000L, gen);
        assertTrue(scan2.isAllowed());
        assertTrue(policy.onAttemptFinished(gen, scan2.getAttemptId(), LastResult.HID_SERVICE_NOT_FOUND, 0));

        // Without MATCH_LOST, repeated FIRST_MATCH requires full 15s auto cooldown
        assertEquals(TriggerRejectReason.COOLDOWN,
                policy.evaluateTrigger(TriggerSource.SCAN_FIRST_MATCH, ADDR_A, 29_999L, gen).getRejectReason());
        assertTrue(policy.evaluateTrigger(TriggerSource.SCAN_FIRST_MATCH, ADDR_A, 30_000L, gen).isAllowed());
    }

    @Test
    public void manualTriggerAllowedWhenAclSuppressedButRateLimited() {
        NativeReconnectPolicy policy = new NativeReconnectPolicy();
        long gen = policy.enable(ADDR_A, 1_000L);

        TriggerDecision auto = policy.evaluateTrigger(TriggerSource.ACL_CONNECTED, ADDR_A, 1_000L, gen);
        assertTrue(auto.isAllowed());
        assertTrue(policy.onAttemptFinished(gen, auto.getAttemptId(), LastResult.HID_SERVICE_FOUND, 0));
        assertFalse(policy.isAclArmed());

        // Manual inside 5s cooldown is suppressed
        assertEquals(TriggerRejectReason.COOLDOWN,
                policy.evaluateTrigger(TriggerSource.MANUAL, ADDR_A, 5_999L, gen).getRejectReason());

        // Manual at 5s boundary is allowed even though aclArmed is false
        TriggerDecision manual = policy.evaluateTrigger(TriggerSource.MANUAL, ADDR_A, 6_000L, gen);
        assertTrue(manual.isAllowed());
        assertTrue(policy.onAttemptFinished(gen, manual.getAttemptId(), LastResult.HID_SERVICE_FOUND, 0));
        assertFalse(policy.isAclArmed());
    }

    @Test
    public void systemClockOrRadioResetClearsAnchorsWithoutAutoEnabling() {
        NativeReconnectPolicy disabled = new NativeReconnectPolicy();
        disabled.onSystemClockOrRadioReset(0L);
        assertFalse(disabled.isEnabled());
        assertFalse(disabled.isAclArmed());

        NativeReconnectPolicy enabled = new NativeReconnectPolicy();
        long gen = enabled.enable(ADDR_A, 50_000L);
        TriggerDecision d1 = enabled.evaluateTrigger(TriggerSource.ACL_CONNECTED, ADDR_A, 50_000L, gen);
        assertTrue(d1.isAllowed());

        // Adapter off/on or reboot resets monotonic anchors and re-arms ACL for the enabled target
        enabled.onSystemClockOrRadioReset(100L);
        assertTrue(enabled.isEnabled());
        assertFalse(enabled.isAttemptInProgress());
        assertTrue(enabled.isAclArmed());

        TriggerDecision afterReset = enabled.evaluateTrigger(TriggerSource.ACL_CONNECTED, ADDR_A, 200L, gen);
        assertTrue(afterReset.isAllowed());
    }

    @Test
    public void clockReversalPreventsAutomaticBurstAndReanchorsCooldown() {
        NativeReconnectPolicy policy = new NativeReconnectPolicy();
        long gen = policy.enable(ADDR_A, 20_000L);

        TriggerDecision d1 = policy.evaluateTrigger(TriggerSource.SCAN_FIRST_MATCH, ADDR_A, 20_000L, gen);
        assertTrue(d1.isAllowed());
        assertTrue(policy.onAttemptFinished(gen, d1.getAttemptId(), LastResult.PEER_NOT_FOUND, 0));

        // Clock jumps backward to 5_000L -> automatic trigger must be rejected (no burst)
        TriggerDecision reversed = policy.evaluateTrigger(TriggerSource.SCAN_FIRST_MATCH, ADDR_A, 5_000L, gen);
        assertFalse(reversed.isAllowed());
        assertEquals(TriggerRejectReason.CLOCK_RESET, reversed.getRejectReason());

        // Cooldown is re-anchored at 5_000L so it waits full 15s forward (not stuck at 20_000L)
        assertEquals(TriggerRejectReason.COOLDOWN,
                policy.evaluateTrigger(TriggerSource.SCAN_FIRST_MATCH, ADDR_A, 19_999L, gen).getRejectReason());
        assertTrue(policy.evaluateTrigger(TriggerSource.SCAN_FIRST_MATCH, ADDR_A, 20_000L, gen).isAllowed());
    }

    @Test
    public void serviceChangedDefersOnceAndRediscoversAtMostOnce() {
        NativeReconnectPolicy policy = new NativeReconnectPolicy();
        long gen = policy.enable(ADDR_A, 1_000L);
        TriggerDecision d = policy.evaluateTrigger(TriggerSource.MANUAL, ADDR_A, 1_000L, gen);
        assertTrue(d.isAllowed());

        // Callbacks before discoverServices() are ignored.
        assertEquals(NativeReconnectPolicy.ServiceChangedAction.IGNORE,
                policy.onServiceChanged(gen, d.getAttemptId(), 1_200L));
        assertEquals(NativeReconnectPolicy.DiscoveryStep.IGNORE,
                policy.onServicesDiscovered(gen, d.getAttemptId(), LastResult.HID_SERVICE_NOT_FOUND, 0, true, 1_200L).step);

        assertTrue(policy.markDiscoverRequested(gen, d.getAttemptId()));
        // Duplicate STATE_CONNECTED cannot request discoverServices a second time.
        assertFalse(policy.markDiscoverRequested(gen, d.getAttemptId()));

        // First onServiceChanged during in-flight discovery defers; subsequent notifications are ignored.
        assertEquals(NativeReconnectPolicy.ServiceChangedAction.DEFER_UNTIL_DISCOVERY_DONE,
                policy.onServiceChanged(gen, d.getAttemptId(), 1_500L));
        assertEquals(NativeReconnectPolicy.ServiceChangedAction.IGNORE,
                policy.onServiceChanged(gen, d.getAttemptId(), 1_600L));

        // Initial discovery completion triggers the single deferred rediscovery.
        NativeReconnectPolicy.DiscoveryDecision firstDone = policy.onServicesDiscovered(
                gen, d.getAttemptId(), LastResult.HID_SERVICE_NOT_FOUND, 0, true, 1_800L);
        assertEquals(NativeReconnectPolicy.DiscoveryStep.START_REDISCOVERY, firstDone.step);

        // Further onServiceChanged beyond max 1 rediscovery is ignored.
        assertEquals(NativeReconnectPolicy.ServiceChangedAction.IGNORE,
                policy.onServiceChanged(gen, d.getAttemptId(), 2_000L));

        // Rediscovery completion finishes immediately with the updated result.
        NativeReconnectPolicy.DiscoveryDecision secondDone = policy.onServicesDiscovered(
                gen, d.getAttemptId(), LastResult.HID_SERVICE_FOUND, 0, true, 2_200L);
        assertEquals(NativeReconnectPolicy.DiscoveryStep.FINISH, secondDone.step);
        assertEquals(LastResult.HID_SERVICE_FOUND, secondDone.finishResult);

        // Late onServicesDiscovered outside an active round is ignored.
        assertEquals(NativeReconnectPolicy.DiscoveryStep.IGNORE,
                policy.onServicesDiscovered(gen, d.getAttemptId(), LastResult.HID_SERVICE_NOT_FOUND, 0, true, 2_300L).step);
    }

    @Test
    public void disableClearsStateAndInvalidatesPendingAttempt() {
        NativeReconnectPolicy policy = new NativeReconnectPolicy();
        long gen = policy.enable(ADDR_A, 1_000L);
        assertTrue(policy.setScanRegistrationState(true, 1L, true, 0));
        TriggerDecision d = policy.evaluateTrigger(TriggerSource.SCAN_FIRST_MATCH, ADDR_A, 2_000L, gen);
        assertTrue(d.isAllowed());

        long nextGen = policy.disable(DisableReason.USER_DISABLED, LastResult.IDLE);
        assertEquals(gen + 1L, nextGen);
        assertFalse(policy.isEnabled());
        assertFalse(policy.isScanActive());
        assertFalse(policy.isMatchLostSupported());
        assertFalse(policy.isAttemptInProgress());
        assertNull(policy.getTargetAddress());
        assertFalse(policy.isCurrentAttempt(gen, d.getAttemptId()));
    }

    @Test
    public void validatesMacAddressDeviceTypesAndRedactsToString() {
        assertTrue(NativeReconnectState.isValidBluetoothAddress("AA:BB:CC:DD:EE:01"));
        assertTrue(NativeReconnectState.isValidBluetoothAddress("aa:bb:cc:dd:ee:0f"));
        assertFalse(NativeReconnectState.isValidBluetoothAddress(null));
        assertFalse(NativeReconnectState.isValidBluetoothAddress(""));
        assertFalse(NativeReconnectState.isValidBluetoothAddress("AA:BB:CC:DD:EE:0G"));
        assertFalse(NativeReconnectState.isValidBluetoothAddress("AA-BB-CC-DD-EE-01"));

        assertFalse(NativeReconnectState.isSupportedDeviceType(1)); // CLASSIC
        assertTrue(NativeReconnectState.isSupportedDeviceType(2));  // LE
        assertTrue(NativeReconnectState.isSupportedDeviceType(3));  // DUAL
        assertEquals(DeviceType.LE, NativeReconnectState.toDeviceType(2));
        assertEquals(DeviceType.DUAL, NativeReconnectState.toDeviceType(3));
        assertNull(NativeReconnectState.toDeviceType(1));

        assertEquals(LastResult.PEER_NOT_FOUND, NativeReconnectPolicy.classifyGattFailureStatus(0x08));
        assertEquals(LastResult.PEER_NOT_FOUND, NativeReconnectPolicy.classifyGattFailureStatus(0x3E));
        assertEquals(LastResult.CONNECT_FAILED, NativeReconnectPolicy.classifyGattFailureStatus(133));

        PairedDeviceInfo info = new PairedDeviceInfo(ADDR_A, "Secret iPhone", DeviceType.DUAL);
        assertEquals("EE01", info.getShortIdentifier());
        assertFalse(info.toString().contains(ADDR_A));
        assertFalse(info.toString().contains("Secret"));

        NativeReconnectPolicy policy = new NativeReconnectPolicy();
        policy.enable(ADDR_A, 1_000L);
        Status status = policy.buildStatus(Availability.SCANNER_UNAVAILABLE);
        assertTrue(status.isAclFallbackActive());
        assertFalse(status.isScanActive());
        assertFalse(status.toString().contains(ADDR_A));
    }

    @Test
    public void restorePreservesSuppressionStateAndNormalizesInterruptedRequesting() {
        NativeReconnectPolicy original = new NativeReconnectPolicy();
        long gen = original.enable(ADDR_A, 10_000L);
        assertTrue(original.setScanRegistrationState(true, 5L, true, 0));

        TriggerDecision allowed = original.evaluateTrigger(TriggerSource.ACL_CONNECTED, ADDR_A, 10_500L, gen);
        assertTrue(allowed.isAllowed());
        assertEquals(LastResult.REQUESTING, original.getLastResult());
        assertFalse(original.isAclArmed());

        // Simulate process death immediately after committing REQUESTING (before connectGatt finished).
        NativeReconnectPolicy.SuppressionState persisted = original.exportSuppression();
        NativeReconnectPolicy restoredForManual = new NativeReconnectPolicy();
        restoredForManual.restore(true, ADDR_A, gen, LastResult.REQUESTING, 0, persisted);

        assertTrue(restoredForManual.isEnabled());
        assertFalse(restoredForManual.isAttemptInProgress());
        assertEquals(LastResult.CANCELLED, restoredForManual.getLastResult());
        assertFalse(restoredForManual.isAclArmed());
        assertTrue(restoredForManual.isMatchLostSupported());
        assertEquals(TriggerSource.ACL_CONNECTED, restoredForManual.getLastTrigger());

        // Manual 5s cooldown anchor survived restart.
        assertEquals(TriggerRejectReason.COOLDOWN,
                restoredForManual.evaluateTrigger(TriggerSource.MANUAL, ADDR_A, 15_499L, gen).getRejectReason());
        assertTrue(restoredForManual.evaluateTrigger(TriggerSource.MANUAL, ADDR_A, 15_500L, gen).isAllowed());

        // Separate restored instance avoids moving clock forward to 60s before testing 15.5s boundary.
        // Own ACL_CONNECTED after process restart must NOT re-trigger even well past cooldown.
        NativeReconnectPolicy restoredForAcl = new NativeReconnectPolicy();
        restoredForAcl.restore(true, ADDR_A, gen, LastResult.REQUESTING, 0, persisted);
        assertEquals(TriggerRejectReason.ACL_SUPPRESSED,
                restoredForAcl.evaluateTrigger(TriggerSource.ACL_CONNECTED, ADDR_A, 60_000L, gen).getRejectReason());

        // Mismatched suppression generation stays conservative (aclArmed=false).
        NativeReconnectPolicy mismatched = new NativeReconnectPolicy();
        mismatched.restore(true, ADDR_A, gen + 1L, LastResult.HID_SERVICE_FOUND, 0, persisted);
        assertTrue(mismatched.isEnabled());
        assertFalse(mismatched.isAclArmed());
        assertFalse(mismatched.isMatchLostSupported());
        assertEquals(LastResult.HID_SERVICE_FOUND, mismatched.getLastResult());
        assertEquals(TriggerRejectReason.ACL_SUPPRESSED,
                mismatched.evaluateTrigger(TriggerSource.ACL_CONNECTED, ADDR_A, 90_000L, gen + 1L).getRejectReason());

        // Disable clears suppression state completely.
        restoredForManual.disable(DisableReason.USER_DISABLED, LastResult.IDLE);
        NativeReconnectPolicy.SuppressionState cleared = restoredForManual.exportSuppression();
        assertFalse(cleared.aclArmed);
        assertEquals(NativeReconnectPolicy.UNSET, cleared.lastAttemptAtMs);
        assertEquals(NativeReconnectPolicy.UNSET, cleared.lastAclEventAtMs);
        assertEquals(NativeReconnectPolicy.UNSET, cleared.lastClockMs);
        assertFalse(cleared.matchLostSupported);
        assertFalse(cleared.peerLostSinceLastScan);
        assertFalse(cleared.firstMatchConsumed);
    }

    @Test
    public void scanGenerationFenceRejectsOldRegistrationAfterReregister() {
        NativeReconnectPolicy policy = new NativeReconnectPolicy();
        long gen = policy.enable(ADDR_A, 1_000L);
        assertFalse(policy.isValidScanGeneration(gen, 1L));

        assertTrue(policy.setScanRegistrationState(true, 10L, true, 0));
        assertTrue(policy.isValidScanGeneration(gen, 10L));
        assertFalse(policy.isValidScanGeneration(gen, 9L));
        assertFalse(policy.isValidScanGeneration(gen - 1L, 10L));

        // Force re-registration issues a new scanGeneration; old one is rejected immediately.
        assertTrue(policy.setScanRegistrationState(true, 11L, true, 0));
        assertFalse(policy.isValidScanGeneration(gen, 10L));
        assertTrue(policy.isValidScanGeneration(gen, 11L));

        policy.invalidateScanRegistration();
        assertFalse(policy.isValidScanGeneration(gen, 11L));
    }

    @Test
    public void reconcileUnchangedRegistrationDoesNotOverwriteOutcomeWithMonitoring() {
        NativeReconnectPolicy policy = new NativeReconnectPolicy();
        long gen = policy.enable(ADDR_A, 1_000L);
        assertEquals(LastResult.IDLE, policy.getLastResult());

        // Initial activation transitions IDLE -> MONITORING.
        assertTrue(policy.setScanRegistrationState(true, 1L, true, 0));
        assertEquals(LastResult.MONITORING, policy.getLastResult());

        // Finish an attempt with HID_SERVICE_FOUND.
        TriggerDecision d = policy.evaluateTrigger(TriggerSource.MANUAL, ADDR_A, 2_000L, gen);
        assertTrue(d.isAllowed());
        assertTrue(policy.onAttemptFinished(gen, d.getAttemptId(), LastResult.HID_SERVICE_FOUND, 0));
        assertEquals(LastResult.HID_SERVICE_FOUND, policy.getLastResult());

        // Reconciling identical registration neither reports change nor overwrites last outcome.
        assertFalse(policy.setScanRegistrationState(true, 1L, true, 0));
        assertEquals(LastResult.HID_SERVICE_FOUND, policy.getLastResult());

        // Re-registering with a new scanGeneration still preserves last outcome.
        assertTrue(policy.setScanRegistrationState(true, 2L, true, 0));
        assertEquals(LastResult.HID_SERVICE_FOUND, policy.getLastResult());

        // Temporary stop with errorCode=0 preserves last outcome instead of overwriting with IDLE.
        assertTrue(policy.setScanRegistrationState(false, 0L, false, 0));
        assertEquals(LastResult.HID_SERVICE_FOUND, policy.getLastResult());
    }

    @Test
    public void matchLostSupportedSuppressesRepeatedFirstMatchUntilGenuineLoss() {
        NativeReconnectPolicy policy = new NativeReconnectPolicy();
        long gen = policy.enable(ADDR_A, 10_000L);
        assertTrue(policy.setScanRegistrationState(true, 1L, true, 0));
        assertTrue(policy.isMatchLostSupported());

        TriggerDecision first = policy.evaluateTrigger(TriggerSource.SCAN_FIRST_MATCH, ADDR_A, 10_000L, gen);
        assertTrue(first.isAllowed());
        assertTrue(policy.isFirstMatchConsumed());
        assertFalse(policy.isAclArmed());
        assertTrue(policy.onAttemptFinished(gen, first.getAttemptId(), LastResult.PEER_NOT_FOUND, 0));

        // Repeated FIRST_MATCH without MATCH_LOST is rejected even long after 15s cooldown.
        assertEquals(TriggerRejectReason.SCAN_SUPPRESSED,
                policy.evaluateTrigger(TriggerSource.SCAN_FIRST_MATCH, ADDR_A, 25_000L, gen).getRejectReason());
        assertEquals(TriggerRejectReason.SCAN_SUPPRESSED,
                policy.evaluateTrigger(TriggerSource.SCAN_FIRST_MATCH, ADDR_A, 600_000L, gen).getRejectReason());

        // ACL_DISCONNECTED never clears scan suppression or re-arms ACL.
        policy.onAclDisconnected(ADDR_A, 601_000L);
        assertEquals(TriggerRejectReason.SCAN_SUPPRESSED,
                policy.evaluateTrigger(TriggerSource.SCAN_FIRST_MATCH, ADDR_A, 620_000L, gen).getRejectReason());
        assertFalse(policy.isAclArmed());

        // Suppression survives process restart.
        NativeReconnectPolicy.SuppressionState snap = policy.exportSuppression();
        NativeReconnectPolicy restored = new NativeReconnectPolicy();
        restored.restore(true, ADDR_A, gen, LastResult.PEER_NOT_FOUND, 0, snap);
        assertTrue(restored.setScanRegistrationState(true, 1L, restored.isMatchLostSupported(), 0));
        assertEquals(TriggerRejectReason.SCAN_SUPPRESSED,
                restored.evaluateTrigger(TriggerSource.SCAN_FIRST_MATCH, ADDR_A, 630_000L, gen).getRejectReason());

        // Genuine MATCH_LOST allows a new FIRST_MATCH after the minimal 5s floor without re-arming ACL.
        assertTrue(restored.onScanLost(ADDR_A, gen, 631_000L));
        assertFalse(restored.isAclArmed());
        assertTrue(restored.evaluateTrigger(TriggerSource.SCAN_FIRST_MATCH, ADDR_A, 632_000L, gen).isAllowed());
    }

    @Test
    public void gattDiscoveryGraceWindowTimeoutBoundaryAndClockReversal() {
        NativeReconnectPolicy policy = new NativeReconnectPolicy();
        long gen = policy.enable(ADDR_A, 1_000L);

        // Short grace window (500ms) catches post-discovery onServiceChanged once.
        TriggerDecision d1 = policy.evaluateTrigger(TriggerSource.MANUAL, ADDR_A, 1_000L, gen);
        assertTrue(d1.isAllowed());
        assertTrue(policy.markDiscoverRequested(gen, d1.getAttemptId()));
        NativeReconnectPolicy.DiscoveryDecision grace = policy.onServicesDiscovered(
                gen, d1.getAttemptId(), LastResult.HID_SERVICE_NOT_FOUND, 0, true, 2_000L);
        assertEquals(NativeReconnectPolicy.DiscoveryStep.WAIT_GRACE, grace.step);
        assertEquals(NativeReconnectPolicy.SERVICE_CHANGE_GRACE_MS, grace.graceMs);
        assertEquals(NativeReconnectPolicy.ServiceChangedAction.START_REDISCOVERY,
                policy.onServiceChanged(gen, d1.getAttemptId(), 2_300L));
        assertEquals(NativeReconnectPolicy.ServiceChangedAction.IGNORE,
                policy.onServiceChanged(gen, d1.getAttemptId(), 2_400L));
        NativeReconnectPolicy.DiscoveryDecision rediscovered = policy.onServicesDiscovered(
                gen, d1.getAttemptId(), LastResult.HID_SERVICE_FOUND, 0, true, 2_500L);
        assertEquals(NativeReconnectPolicy.DiscoveryStep.FINISH, rediscovered.step);
        assertEquals(LastResult.HID_SERVICE_FOUND, rediscovered.finishResult);
        assertTrue(policy.onAttemptFinished(gen, d1.getAttemptId(), rediscovered.finishResult, 0));

        // Grace window is clipped to total 5s limit, and exact 5s boundary expires cleanly.
        TriggerDecision d2 = policy.evaluateTrigger(TriggerSource.MANUAL, ADDR_A, 10_000L, gen);
        assertTrue(d2.isAllowed());
        assertTrue(policy.markDiscoverRequested(gen, d2.getAttemptId()));
        NativeReconnectPolicy.DiscoveryDecision clipped = policy.onServicesDiscovered(
                gen, d2.getAttemptId(), LastResult.HID_SERVICE_FOUND, 0, true, 14_800L);
        assertEquals(NativeReconnectPolicy.DiscoveryStep.WAIT_GRACE, clipped.step);
        assertEquals(200L, clipped.graceMs);
        assertFalse(policy.isAttemptTimedOut(gen, d2.getAttemptId(), 14_999L));
        assertEquals(1L, policy.getRemainingTimeoutMs(gen, d2.getAttemptId(), 14_999L));
        assertTrue(policy.isAttemptTimedOut(gen, d2.getAttemptId(), 15_000L));
        assertEquals(0L, policy.getRemainingTimeoutMs(gen, d2.getAttemptId(), 15_000L));
        assertEquals(NativeReconnectPolicy.ServiceChangedAction.EXPIRED,
                policy.onServiceChanged(gen, d2.getAttemptId(), 15_000L));
        assertEquals(LastResult.HID_SERVICE_FOUND, policy.getPendingResultOrDefault(LastResult.PEER_NOT_FOUND));
        assertTrue(policy.onAttemptFinished(gen, d2.getAttemptId(), LastResult.HID_SERVICE_FOUND, 0));

        // Backward clock relative to attempt start is conservatively treated as timed out.
        TriggerDecision d3 = policy.evaluateTrigger(TriggerSource.MANUAL, ADDR_A, 20_000L, gen);
        assertTrue(d3.isAllowed());
        assertTrue(policy.markDiscoverRequested(gen, d3.getAttemptId()));
        assertTrue(policy.isAttemptTimedOut(gen, d3.getAttemptId(), 19_999L));
        assertEquals(0L, policy.getRemainingTimeoutMs(gen, d3.getAttemptId(), 19_999L));
        assertEquals(NativeReconnectPolicy.ServiceChangedAction.EXPIRED,
                policy.onServiceChanged(gen, d3.getAttemptId(), 19_999L));
        NativeReconnectPolicy.DiscoveryDecision reversedDone = policy.onServicesDiscovered(
                gen, d3.getAttemptId(), LastResult.HID_SERVICE_NOT_FOUND, 0, true, 19_999L);
        assertEquals(NativeReconnectPolicy.DiscoveryStep.FINISH, reversedDone.step);
        assertEquals(LastResult.HID_SERVICE_NOT_FOUND, reversedDone.finishResult);
    }

    @Test
    public void userRequestedCheckUses15sTimeoutAndHandles6s12sGraceAnd15sDeadline() {
        NativeReconnectPolicy policy = new NativeReconnectPolicy();
        long gen = policy.enable(ADDR_A, 1_000L);

        // 6s connection success within 15s manual deadline.
        TriggerDecision d6 = policy.evaluateUserRequestedCheck(ADDR_A, 1_000L, gen);
        assertTrue(d6.isAllowed());
        assertEquals(NativeReconnectPolicy.MANUAL_GATT_TIMEOUT_MS, policy.getActiveTimeoutMs());
        assertFalse(policy.isDiscovering());
        assertEquals(LastResult.CONNECT_TIMEOUT, policy.getTimeoutResult());
        assertEquals(0, policy.getTimeoutDetailCode());
        assertFalse(policy.isAttemptTimedOut(gen, d6.getAttemptId(), 7_000L));
        assertEquals(9_000L, policy.getRemainingTimeoutMs(gen, d6.getAttemptId(), 7_000L));
        assertTrue(policy.markDiscoverRequested(gen, d6.getAttemptId()));
        assertTrue(policy.isDiscovering());
        assertTrue(policy.buildStatus(Availability.AVAILABLE).isDiscovering());
        assertEquals(LastResult.DISCOVERY_TIMEOUT, policy.getTimeoutResult());
        assertTrue(policy.onAttemptFinished(gen, d6.getAttemptId(), LastResult.HID_SERVICE_FOUND, 0, 7_200L));
        assertEquals(NativeReconnectPolicy.GATT_TIMEOUT_MS, policy.getActiveTimeoutMs());
        assertFalse(policy.isDiscovering());
        assertFalse(policy.buildStatus(Availability.AVAILABLE).isDiscovering());

        // 12s connection success + 14.8s discovery completing with 200ms clipped grace + exact 15s deadline.
        TriggerDecision d12 = policy.evaluateUserRequestedCheck(ADDR_A, 30_000L, gen);
        assertTrue(d12.isAllowed());
        assertEquals(NativeReconnectPolicy.MANUAL_GATT_TIMEOUT_MS, policy.getActiveTimeoutMs());
        assertFalse(policy.isAttemptTimedOut(gen, d12.getAttemptId(), 42_000L));
        assertEquals(3_000L, policy.getRemainingTimeoutMs(gen, d12.getAttemptId(), 42_000L));
        assertTrue(policy.markDiscoverRequested(gen, d12.getAttemptId()));
        NativeReconnectPolicy.DiscoveryDecision grace = policy.onServicesDiscovered(
                gen, d12.getAttemptId(), LastResult.HID_SERVICE_FOUND, 0, true, 44_800L);
        assertEquals(NativeReconnectPolicy.DiscoveryStep.WAIT_GRACE, grace.step);
        assertEquals(200L, grace.graceMs);
        assertFalse(policy.isAttemptTimedOut(gen, d12.getAttemptId(), 44_999L));
        assertEquals(1L, policy.getRemainingTimeoutMs(gen, d12.getAttemptId(), 44_999L));
        assertTrue(policy.isAttemptTimedOut(gen, d12.getAttemptId(), 45_000L));
        assertEquals(0L, policy.getRemainingTimeoutMs(gen, d12.getAttemptId(), 45_000L));
        assertEquals(NativeReconnectPolicy.ServiceChangedAction.EXPIRED,
                policy.onServiceChanged(gen, d12.getAttemptId(), 45_000L));
        assertEquals(LastResult.HID_SERVICE_FOUND, policy.getTimeoutResult());
        assertTrue(policy.onAttemptFinished(gen, d12.getAttemptId(), LastResult.HID_SERVICE_FOUND, 0, 45_000L));
        assertEquals(NativeReconnectPolicy.GATT_TIMEOUT_MS, policy.getActiveTimeoutMs());
    }

    @Test
    public void userRequestedCheckSuppressesConcurrentAndImmediateAutoAfterLongAttempt() {
        NativeReconnectPolicy policy = new NativeReconnectPolicy();
        long gen = policy.enable(ADDR_A, 10_000L);

        TriggerDecision manual = policy.evaluateUserRequestedCheck(ADDR_A, 10_000L, gen);
        assertTrue(manual.isAllowed());

        // While 15s manual attempt is in progress, all triggers are rejected.
        assertEquals(TriggerRejectReason.IN_FLIGHT,
                policy.evaluateTrigger(TriggerSource.SCAN_FIRST_MATCH, ADDR_A, 18_000L, gen).getRejectReason());
        assertEquals(TriggerRejectReason.IN_FLIGHT,
                policy.evaluateTrigger(TriggerSource.ACL_CONNECTED, ADDR_A, 18_000L, gen).getRejectReason());
        assertEquals(TriggerRejectReason.IN_FLIGHT,
                policy.evaluateTrigger(TriggerSource.MANUAL, ADDR_A, 18_000L, gen).getRejectReason());
        assertEquals(TriggerRejectReason.IN_FLIGHT,
                policy.evaluateUserRequestedCheck(ADDR_A, 18_000L, gen).getRejectReason());

        // Finish at 22_000 (12s elapsed): anchor advances to max(10_000, 22_000 - 5_000) = 17_000.
        assertTrue(policy.onAttemptFinished(gen, manual.getAttemptId(), LastResult.CONNECT_FAILED, 133, 22_000L));
        assertEquals(17_000L, policy.exportSuppression().lastAttemptAtMs);
        assertEquals(TriggerRejectReason.COOLDOWN,
                policy.evaluateTrigger(TriggerSource.ACL_CONNECTED, ADDR_A, 22_000L, gen).getRejectReason());
        assertEquals(TriggerRejectReason.COOLDOWN,
                policy.evaluateTrigger(TriggerSource.SCAN_FIRST_MATCH, ADDR_A, 31_999L, gen).getRejectReason());

        // Auto attempt allowed at 32_000 (17_000 + 15_000) and strictly uses 5s timeout.
        TriggerDecision auto = policy.evaluateTrigger(TriggerSource.SCAN_FIRST_MATCH, ADDR_A, 32_000L, gen);
        assertTrue(auto.isAllowed());
        assertEquals(NativeReconnectPolicy.GATT_TIMEOUT_MS, policy.getActiveTimeoutMs());
        assertTrue(policy.isAttemptTimedOut(gen, auto.getAttemptId(), 37_000L));
        assertTrue(policy.onAttemptFinished(gen, auto.getAttemptId(), LastResult.CONNECT_TIMEOUT, 0, 37_000L));

        // 4-arg evaluateTrigger(MANUAL) always remains 5s.
        TriggerDecision manual5s = policy.evaluateTrigger(TriggerSource.MANUAL, ADDR_A, 42_000L, gen);
        assertTrue(manual5s.isAllowed());
        assertEquals(NativeReconnectPolicy.GATT_TIMEOUT_MS, policy.getActiveTimeoutMs());
        assertFalse(policy.isAttemptTimedOut(gen, manual5s.getAttemptId(), 46_999L));
        assertTrue(policy.isAttemptTimedOut(gen, manual5s.getAttemptId(), 47_000L));
        assertTrue(policy.onAttemptFinished(gen, manual5s.getAttemptId(), LastResult.CONNECT_TIMEOUT, 0, 47_000L));

        // Late finish beyond 15s deadline caps anchor at (start + 15s - 5s).
        TriggerDecision capped = policy.evaluateUserRequestedCheck(ADDR_A, 55_000L, gen);
        assertTrue(capped.isAllowed());
        assertTrue(policy.onAttemptFinished(gen, capped.getAttemptId(), LastResult.CONNECT_TIMEOUT, 0, 80_000L));
        assertEquals(65_000L, policy.exportSuppression().lastAttemptAtMs);

        // Short manual attempt (<5s) does not shift anchor backward or forward.
        NativeReconnectPolicy shortPolicy = new NativeReconnectPolicy();
        long shortGen = shortPolicy.enable(ADDR_A, 100_000L);
        TriggerDecision shortManual = shortPolicy.evaluateUserRequestedCheck(ADDR_A, 100_000L, shortGen);
        assertTrue(shortManual.isAllowed());
        assertTrue(shortPolicy.onAttemptFinished(shortGen, shortManual.getAttemptId(), LastResult.CONNECT_FAILED, 0, 103_000L));
        assertEquals(100_000L, shortPolicy.exportSuppression().lastAttemptAtMs);
    }

    @Test
    public void userRequestedCheckClockReversalAbortAndGenerationChangeResetTimeout() {
        NativeReconnectPolicy policy = new NativeReconnectPolicy();
        long gen1 = policy.enable(ADDR_A, 20_000L);

        // Clock reversal marks timeout and never advances cooldown anchor on finish.
        TriggerDecision reversed = policy.evaluateUserRequestedCheck(ADDR_A, 20_000L, gen1);
        assertTrue(reversed.isAllowed());
        assertTrue(policy.isAttemptTimedOut(gen1, reversed.getAttemptId(), 19_999L));
        assertEquals(0L, policy.getRemainingTimeoutMs(gen1, reversed.getAttemptId(), 19_999L));
        assertEquals(NativeReconnectPolicy.ServiceChangedAction.IGNORE,
                policy.onServiceChanged(gen1, reversed.getAttemptId(), 19_999L));
        assertTrue(policy.markDiscoverRequested(gen1, reversed.getAttemptId()));
        assertEquals(NativeReconnectPolicy.ServiceChangedAction.EXPIRED,
                policy.onServiceChanged(gen1, reversed.getAttemptId(), 19_999L));
        assertFalse(policy.onAttemptFinished(gen1, reversed.getAttemptId() + 1L, LastResult.CONNECT_FAILED, 8, 19_000L));
        assertFalse(policy.onAttemptFinished(gen1 + 1L, reversed.getAttemptId(), LastResult.CONNECT_FAILED, 8, 19_000L));
        assertTrue(policy.onAttemptFinished(gen1, reversed.getAttemptId(), LastResult.CONNECT_TIMEOUT, 0, 19_000L));
        assertEquals(20_000L, policy.exportSuppression().lastAttemptAtMs);
        assertEquals(NativeReconnectPolicy.GATT_TIMEOUT_MS, policy.getActiveTimeoutMs());

        // Past clock relative to lastClockMs also does not advance cooldown anchor.
        NativeReconnectPolicy pastClock = new NativeReconnectPolicy();
        long pastGen = pastClock.enable(ADDR_A, 10_000L);
        TriggerDecision p1 = pastClock.evaluateUserRequestedCheck(ADDR_A, 10_000L, pastGen);
        assertTrue(p1.isAllowed());
        assertTrue(pastClock.onScanLost(ADDR_A, pastGen, 23_000L));
        assertTrue(pastClock.onAttemptFinished(pastGen, p1.getAttemptId(), LastResult.CONNECT_TIMEOUT, 0, 21_000L));
        assertEquals(10_000L, pastClock.exportSuppression().lastAttemptAtMs);

        // Abort resets active timeout and discovering flag.
        TriggerDecision aborted = policy.evaluateUserRequestedCheck(ADDR_A, 30_000L, gen1);
        assertTrue(aborted.isAllowed());
        assertTrue(policy.markDiscoverRequested(gen1, aborted.getAttemptId()));
        assertTrue(policy.isDiscovering());
        assertTrue(policy.onAttemptAborted(LastResult.CANCELLED));
        assertFalse(policy.isDiscovering());
        assertEquals(NativeReconnectPolicy.GATT_TIMEOUT_MS, policy.getActiveTimeoutMs());

        // Generation change via enable()/disable() invalidates active 15s attempt and resets timeout.
        TriggerDecision switched = policy.evaluateUserRequestedCheck(ADDR_A, 40_000L, gen1);
        assertTrue(switched.isAllowed());
        long gen2 = policy.enable(ADDR_B, 41_000L);
        assertEquals(gen1 + 1L, gen2);
        assertFalse(policy.onAttemptFinished(gen1, switched.getAttemptId(), LastResult.HID_SERVICE_FOUND, 0, 42_000L));
        assertEquals(NativeReconnectPolicy.GATT_TIMEOUT_MS, policy.getActiveTimeoutMs());
        assertFalse(policy.isDiscovering());

        // Restoring interrupted REQUESTING clears discovering and uses default 5s timeout.
        NativeReconnectPolicy restored = new NativeReconnectPolicy();
        restored.restore(true, ADDR_A, gen1, LastResult.REQUESTING, 0, policy.exportSuppression());
        assertEquals(LastResult.CANCELLED, restored.getLastResult());
        assertFalse(restored.isAttemptInProgress());
        assertFalse(restored.isDiscovering());
        assertEquals(NativeReconnectPolicy.GATT_TIMEOUT_MS, restored.getActiveTimeoutMs());
    }

    @Test
    public void rediscoveryClearsPendingInitialResultForBothPathsWhileGracePreservesIt() {
        NativeReconnectPolicy policy = new NativeReconnectPolicy();
        long gen = policy.enable(ADDR_A, 1_000L);

        // Path 1: deferred rediscovery during initial in-flight discovery clears initial pending result/detail.
        TriggerDecision deferredTimeout = policy.evaluateTrigger(TriggerSource.MANUAL, ADDR_A, 1_000L, gen);
        assertTrue(deferredTimeout.isAllowed());
        assertTrue(policy.markDiscoverRequested(gen, deferredTimeout.getAttemptId()));
        assertEquals(NativeReconnectPolicy.ServiceChangedAction.DEFER_UNTIL_DISCOVERY_DONE,
                policy.onServiceChanged(gen, deferredTimeout.getAttemptId(), 1_400L));
        NativeReconnectPolicy.DiscoveryDecision deferredStep = policy.onServicesDiscovered(
                gen, deferredTimeout.getAttemptId(), LastResult.HID_SERVICE_FOUND, 42, true, 1_800L);
        assertEquals(NativeReconnectPolicy.DiscoveryStep.START_REDISCOVERY, deferredStep.step);
        assertEquals(LastResult.DISCOVERY_TIMEOUT, policy.getTimeoutResult());
        assertEquals(0, policy.getTimeoutDetailCode());
        assertEquals(LastResult.DISCOVERY_TIMEOUT,
                policy.getPendingResultOrDefault(LastResult.DISCOVERY_TIMEOUT));
        assertEquals(0, policy.getPendingDetailCodeOrDefault(0));
        assertTrue(policy.isAttemptTimedOut(gen, deferredTimeout.getAttemptId(), 6_000L));
        assertEquals(NativeReconnectPolicy.ServiceChangedAction.EXPIRED,
                policy.onServiceChanged(gen, deferredTimeout.getAttemptId(), 6_000L));
        assertEquals(LastResult.DISCOVERY_TIMEOUT, policy.getTimeoutResult());
        assertEquals(0, policy.getTimeoutDetailCode());
        assertTrue(policy.onAttemptFinished(gen, deferredTimeout.getAttemptId(),
                policy.getTimeoutResult(), policy.getTimeoutDetailCode(), 6_000L));

        // Path 1 (completed): second discovery result overrides initial result.
        TriggerDecision deferredComplete = policy.evaluateTrigger(TriggerSource.MANUAL, ADDR_A, 10_000L, gen);
        assertTrue(deferredComplete.isAllowed());
        assertTrue(policy.markDiscoverRequested(gen, deferredComplete.getAttemptId()));
        assertEquals(NativeReconnectPolicy.ServiceChangedAction.DEFER_UNTIL_DISCOVERY_DONE,
                policy.onServiceChanged(gen, deferredComplete.getAttemptId(), 10_500L));
        assertEquals(NativeReconnectPolicy.DiscoveryStep.START_REDISCOVERY,
                policy.onServicesDiscovered(gen, deferredComplete.getAttemptId(),
                        LastResult.HID_SERVICE_FOUND, 42, true, 10_800L).step);
        assertEquals(NativeReconnectPolicy.ServiceChangedAction.IGNORE,
                policy.onServiceChanged(gen, deferredComplete.getAttemptId(), 11_000L));
        NativeReconnectPolicy.DiscoveryDecision deferredFinal = policy.onServicesDiscovered(
                gen, deferredComplete.getAttemptId(), LastResult.HID_SERVICE_NOT_FOUND, 7, true, 11_200L);
        assertEquals(NativeReconnectPolicy.DiscoveryStep.FINISH, deferredFinal.step);
        assertEquals(LastResult.HID_SERVICE_NOT_FOUND, deferredFinal.finishResult);
        assertEquals(7, deferredFinal.finishDetailCode);
        assertTrue(policy.onAttemptFinished(gen, deferredComplete.getAttemptId(),
                deferredFinal.finishResult, deferredFinal.finishDetailCode, 11_200L));

        // Path 2: START_REDISCOVERY during grace window clears initial pending result/detail.
        TriggerDecision graceTimeout = policy.evaluateTrigger(TriggerSource.MANUAL, ADDR_A, 20_000L, gen);
        assertTrue(graceTimeout.isAllowed());
        assertTrue(policy.markDiscoverRequested(gen, graceTimeout.getAttemptId()));
        NativeReconnectPolicy.DiscoveryDecision waiting = policy.onServicesDiscovered(
                gen, graceTimeout.getAttemptId(), LastResult.HID_SERVICE_FOUND, 42, true, 21_000L);
        assertEquals(NativeReconnectPolicy.DiscoveryStep.WAIT_GRACE, waiting.step);
        assertEquals(LastResult.HID_SERVICE_FOUND, policy.getTimeoutResult());
        assertEquals(42, policy.getTimeoutDetailCode());
        assertEquals(NativeReconnectPolicy.ServiceChangedAction.START_REDISCOVERY,
                policy.onServiceChanged(gen, graceTimeout.getAttemptId(), 21_200L));
        assertEquals(LastResult.DISCOVERY_TIMEOUT, policy.getTimeoutResult());
        assertEquals(0, policy.getTimeoutDetailCode());
        assertEquals(LastResult.DISCOVERY_TIMEOUT,
                policy.getPendingResultOrDefault(LastResult.DISCOVERY_TIMEOUT));
        assertEquals(0, policy.getPendingDetailCodeOrDefault(0));
        assertTrue(policy.isAttemptTimedOut(gen, graceTimeout.getAttemptId(), 25_000L));
        assertEquals(NativeReconnectPolicy.ServiceChangedAction.EXPIRED,
                policy.onServiceChanged(gen, graceTimeout.getAttemptId(), 25_000L));
        assertEquals(LastResult.DISCOVERY_TIMEOUT, policy.getTimeoutResult());
        assertEquals(0, policy.getTimeoutDetailCode());
        assertTrue(policy.onAttemptFinished(gen, graceTimeout.getAttemptId(),
                policy.getTimeoutResult(), policy.getTimeoutDetailCode(), 25_000L));

        // Path 2 (completed): second discovery result overrides initial result.
        TriggerDecision graceComplete = policy.evaluateTrigger(TriggerSource.MANUAL, ADDR_A, 30_000L, gen);
        assertTrue(graceComplete.isAllowed());
        assertTrue(policy.markDiscoverRequested(gen, graceComplete.getAttemptId()));
        assertEquals(NativeReconnectPolicy.DiscoveryStep.WAIT_GRACE,
                policy.onServicesDiscovered(gen, graceComplete.getAttemptId(),
                        LastResult.HID_SERVICE_FOUND, 42, true, 31_000L).step);
        assertEquals(NativeReconnectPolicy.ServiceChangedAction.START_REDISCOVERY,
                policy.onServiceChanged(gen, graceComplete.getAttemptId(), 31_200L));
        assertEquals(NativeReconnectPolicy.ServiceChangedAction.IGNORE,
                policy.onServiceChanged(gen, graceComplete.getAttemptId(), 31_300L));
        NativeReconnectPolicy.DiscoveryDecision graceFinal = policy.onServicesDiscovered(
                gen, graceComplete.getAttemptId(), LastResult.HID_SERVICE_NOT_FOUND, 9, true, 31_500L);
        assertEquals(NativeReconnectPolicy.DiscoveryStep.FINISH, graceFinal.step);
        assertEquals(LastResult.HID_SERVICE_NOT_FOUND, graceFinal.finishResult);
        assertEquals(9, graceFinal.finishDetailCode);
        assertTrue(policy.onAttemptFinished(gen, graceComplete.getAttemptId(),
                graceFinal.finishResult, graceFinal.finishDetailCode, 31_500L));

        // Unchanged grace wait reaching deadline preserves initial result and detail code.
        TriggerDecision unchangedGrace = policy.evaluateTrigger(TriggerSource.MANUAL, ADDR_A, 40_000L, gen);
        assertTrue(unchangedGrace.isAllowed());
        assertTrue(policy.markDiscoverRequested(gen, unchangedGrace.getAttemptId()));
        NativeReconnectPolicy.DiscoveryDecision clipped = policy.onServicesDiscovered(
                gen, unchangedGrace.getAttemptId(), LastResult.HID_SERVICE_FOUND, 42, true, 44_800L);
        assertEquals(NativeReconnectPolicy.DiscoveryStep.WAIT_GRACE, clipped.step);
        assertEquals(200L, clipped.graceMs);
        assertTrue(policy.isAttemptTimedOut(gen, unchangedGrace.getAttemptId(), 45_000L));
        assertEquals(NativeReconnectPolicy.ServiceChangedAction.EXPIRED,
                policy.onServiceChanged(gen, unchangedGrace.getAttemptId(), 45_000L));
        assertEquals(LastResult.HID_SERVICE_FOUND, policy.getTimeoutResult());
        assertEquals(42, policy.getTimeoutDetailCode());
        assertTrue(policy.onAttemptFinished(gen, unchangedGrace.getAttemptId(),
                policy.getTimeoutResult(), policy.getTimeoutDetailCode(), 45_000L));
    }
}
