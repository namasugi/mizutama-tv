package com.tamako.mizutama.tv.core;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Tracks pre-pairing input device IDs and verifies that Left and Right key
 * events arrive from the same newly added physical keyboard device
 * (or, when already bonded, from a uniquely name-matched external alphabetic keyboard).
 *
 * Existing remotes, virtual devices, D-pad-only devices, key repeats, and
 * non-DOWN actions are never counted as verification success.
 */
public final class KeyCheckTracker {
    // Mirrors android.view.KeyEvent constants for JVM testability.
    public static final int ACTION_DOWN = 0;
    public static final int KEYCODE_DPAD_LEFT = 21;
    public static final int KEYCODE_DPAD_RIGHT = 22;

    private static final int BIT_LEFT = 1;
    private static final int BIT_RIGHT = 2;
    private static final int BIT_BOTH = BIT_LEFT | BIT_RIGHT;

    public enum KeyCheckResult {
        IGNORED,
        LEFT_RECEIVED,
        RIGHT_RECEIVED,
        BOTH_RECEIVED
    }

    public static final class InputDeviceInfo {
        public final int deviceId;
        public final String name;
        public final boolean virtualDevice;
        public final boolean externalPhysicalKeyboard;
        public final boolean alphabeticKeyboard;

        public InputDeviceInfo(
                int deviceId,
                String name,
                boolean virtualDevice,
                boolean externalPhysicalKeyboard,
                boolean alphabeticKeyboard
        ) {
            this.deviceId = deviceId;
            this.name = name;
            this.virtualDevice = virtualDevice;
            this.externalPhysicalKeyboard = externalPhysicalKeyboard;
            this.alphabeticKeyboard = alphabeticKeyboard;
        }
    }

    public static final class InputEventSample {
        public final int deviceId;
        public final boolean virtualDevice;
        public final boolean externalPhysicalKeyboard;
        public final boolean alphabeticKeyboard;
        public final int action;
        public final int keyCode;
        public final int repeatCount;

        public InputEventSample(
                int deviceId,
                boolean virtualDevice,
                boolean externalPhysicalKeyboard,
                int action,
                int keyCode,
                int repeatCount
        ) {
            this(deviceId, virtualDevice, externalPhysicalKeyboard, false, action, keyCode, repeatCount);
        }

        public InputEventSample(
                int deviceId,
                boolean virtualDevice,
                boolean externalPhysicalKeyboard,
                boolean alphabeticKeyboard,
                int action,
                int keyCode,
                int repeatCount
        ) {
            this.deviceId = deviceId;
            this.virtualDevice = virtualDevice;
            this.externalPhysicalKeyboard = externalPhysicalKeyboard;
            this.alphabeticKeyboard = alphabeticKeyboard;
            this.action = action;
            this.keyCode = keyCode;
            this.repeatCount = repeatCount;
        }
    }

    public enum MatchState {
        NONE,
        MATCHED,
        AMBIGUOUS
    }

    public static final class MatchResult {
        public final MatchState state;
        public final Integer deviceId;

        public MatchResult(MatchState state, Integer deviceId) {
            this.state = state;
            this.deviceId = deviceId;
        }
    }

    private final Set<Integer> baselineInputIds = new HashSet<>();
    private final Map<Integer, Integer> receivedByNewDevice = new HashMap<>();
    private boolean recheckAlreadyBonded = false;
    private boolean strictReconnectMode = false;
    private long reconnectTargetGeneration = -1L;
    private String reconnectTargetAddress = null;
    private Integer allowedRecheckDeviceId = null;
    private Integer completedDeviceId = null;
    private Integer latestNewDeviceId = null;

    public void captureBaseline(Set<Integer> existingInputIds, boolean alreadyBonded) {
        captureBaseline(existingInputIds, alreadyBonded, null);
    }

    public void captureBaseline(
            Set<Integer> existingInputIds,
            boolean alreadyBonded,
            Integer allowedRecheckDeviceId
    ) {
        baselineInputIds.clear();
        if (existingInputIds != null) {
            baselineInputIds.addAll(existingInputIds);
        }
        receivedByNewDevice.clear();
        recheckAlreadyBonded = alreadyBonded;
        strictReconnectMode = false;
        reconnectTargetGeneration = -1L;
        reconnectTargetAddress = null;
        this.allowedRecheckDeviceId = (alreadyBonded && allowedRecheckDeviceId != null && allowedRecheckDeviceId > 0)
                ? allowedRecheckDeviceId
                : null;
        completedDeviceId = null;
        latestNewDeviceId = null;
    }

    /**
     * Starts strict key checking exclusively for RECONNECT_KEY_TEST.
     * Unlike initial pairing KEY_TEST, only events from the exact allowedDeviceId
     * (external, non-virtual, alphabetic physical keyboard) are accepted, even if
     * other physical keyboards appear after start.
     */
    public void startStrictReconnectCheck(
            long targetGeneration,
            String targetAddress,
            Integer allowedDeviceId
    ) {
        baselineInputIds.clear();
        receivedByNewDevice.clear();
        recheckAlreadyBonded = true;
        strictReconnectMode = true;
        reconnectTargetGeneration = targetGeneration;
        reconnectTargetAddress = normalizeTargetAddress(targetAddress);
        allowedRecheckDeviceId = normalizeDeviceId(allowedDeviceId);
        completedDeviceId = null;
        latestNewDeviceId = null;
    }

    /**
     * Updates the strict reconnect target identity/ID. Whenever generation, address,
     * or allowedDeviceId changes, all prior key progress is cleared so samples from
     * different targets or generations can never combine.
     * Returns true if the target changed and progress was reset.
     */
    public boolean updateStrictReconnectTarget(
            long targetGeneration,
            String targetAddress,
            Integer newAllowedDeviceId
    ) {
        String normalizedAddr = normalizeTargetAddress(targetAddress);
        Integer normalizedId = normalizeDeviceId(newAllowedDeviceId);
        if (!strictReconnectMode) {
            startStrictReconnectCheck(targetGeneration, normalizedAddr, normalizedId);
            return true;
        }
        boolean changed = reconnectTargetGeneration != targetGeneration
                || !stringEquals(reconnectTargetAddress, normalizedAddr)
                || !integerEquals(allowedRecheckDeviceId, normalizedId);
        if (changed) {
            reconnectTargetGeneration = targetGeneration;
            reconnectTargetAddress = normalizedAddr;
            allowedRecheckDeviceId = normalizedId;
            resetKeyProgress();
        }
        return changed;
    }

    public void clearStrictReconnectCheck() {
        strictReconnectMode = false;
        reconnectTargetGeneration = -1L;
        reconnectTargetAddress = null;
        allowedRecheckDeviceId = null;
        recheckAlreadyBonded = false;
        resetKeyProgress();
    }

    public boolean isStrictReconnectMode() {
        return strictReconnectMode;
    }

    public long getReconnectTargetGeneration() {
        return reconnectTargetGeneration;
    }

    public String getReconnectTargetAddress() {
        return reconnectTargetAddress;
    }

    public void resetKeyProgress() {
        receivedByNewDevice.clear();
        completedDeviceId = null;
        latestNewDeviceId = null;
    }

    public void onDeviceRemoved(int deviceId) {
        receivedByNewDevice.remove(deviceId);
        if (allowedRecheckDeviceId != null && allowedRecheckDeviceId.intValue() == deviceId) {
            allowedRecheckDeviceId = null;
            if (strictReconnectMode) {
                resetKeyProgress();
                return;
            }
        }
        if (completedDeviceId != null && completedDeviceId.intValue() == deviceId) {
            completedDeviceId = null;
        }
        if (latestNewDeviceId != null && latestNewDeviceId.intValue() == deviceId) {
            latestNewDeviceId = receivedByNewDevice.isEmpty()
                    ? null
                    : receivedByNewDevice.keySet().iterator().next();
        }
    }

    /**
     * For already-bonded recheck only: returns the ID of the unique existing
     * external, non-virtual, alphabetic keyboard whose normalized name matches
     * the selected candidate name exactly (case-insensitive).
     * Returns null when the name is unknown, ambiguous, or matches zero/multiple devices.
     */
    public static Integer findUniqueMatchingAlphabeticKeyboardId(
            String candidateName,
            List<InputDeviceInfo> devices
    ) {
        MatchResult result = matchUniqueAlphabeticKeyboard(candidateName, devices);
        return result.state == MatchState.MATCHED ? result.deviceId : null;
    }

    /**
     * Distinguishes zero matches from ambiguous duplicate matches among external,
     * non-virtual, alphabetic physical keyboards.
     */
    public static MatchResult matchUniqueAlphabeticKeyboard(
            String candidateName,
            List<InputDeviceInfo> devices
    ) {
        String normCandidate = BleCandidate.normalizeName(candidateName);
        if (normCandidate == null || devices == null || devices.isEmpty()) {
            return new MatchResult(MatchState.NONE, null);
        }
        String key = normCandidate.toLowerCase(Locale.ROOT);
        Integer matchedId = null;
        for (InputDeviceInfo info : devices) {
            if (info == null || info.deviceId <= 0 || info.virtualDevice
                    || !info.externalPhysicalKeyboard || !info.alphabeticKeyboard) {
                continue;
            }
            String normDev = BleCandidate.normalizeName(info.name);
            if (normDev == null) {
                continue;
            }
            if (normDev.toLowerCase(Locale.ROOT).equals(key)) {
                if (matchedId != null) {
                    return new MatchResult(MatchState.AMBIGUOUS, null);
                }
                matchedId = info.deviceId;
            }
        }
        return matchedId != null
                ? new MatchResult(MatchState.MATCHED, matchedId)
                : new MatchResult(MatchState.NONE, null);
    }

    public Set<Integer> getBaselineInputIds() {
        return Collections.unmodifiableSet(baselineInputIds);
    }

    public boolean isRecheckAlreadyBonded() {
        return recheckAlreadyBonded;
    }

    public Integer getAllowedRecheckDeviceId() {
        return allowedRecheckDeviceId;
    }

    public boolean hasAllowedRecheckTarget() {
        return recheckAlreadyBonded && allowedRecheckDeviceId != null;
    }

    public Set<Integer> findNewPhysicalKeyboards(Set<Integer> currentPhysicalKeyboardIds) {
        Set<Integer> result = new HashSet<>();
        if (currentPhysicalKeyboardIds == null) {
            return result;
        }
        for (Integer id : currentPhysicalKeyboardIds) {
            if (id != null && id > 0 && !baselineInputIds.contains(id)) {
                result.add(id);
            }
        }
        return result;
    }

    public boolean isLeftReceived() {
        Integer focus = getDisplayDeviceId();
        if (focus == null) {
            return false;
        }
        Integer mask = receivedByNewDevice.get(focus);
        return mask != null && (mask & BIT_LEFT) != 0;
    }

    public boolean isRightReceived() {
        Integer focus = getDisplayDeviceId();
        if (focus == null) {
            return false;
        }
        Integer mask = receivedByNewDevice.get(focus);
        return mask != null && (mask & BIT_RIGHT) != 0;
    }

    public boolean isBothReceived() {
        return completedDeviceId != null;
    }

    public Integer getCompletedDeviceId() {
        return completedDeviceId;
    }

    public boolean hasAnyNewKeyReceived() {
        return !receivedByNewDevice.isEmpty();
    }

    private Integer getDisplayDeviceId() {
        if (completedDeviceId != null) {
            return completedDeviceId;
        }
        return latestNewDeviceId;
    }

    /**
     * Strict key handler exclusively for RECONNECT_KEY_TEST.
     * Accepts only non-repeat DOWN Left/Right from the exact allowedRecheckDeviceId
     * on an external, non-virtual, alphabetic physical keyboard.
     */
    public KeyCheckResult onStrictReconnectKeyEvent(InputEventSample sample) {
        if (!strictReconnectMode || sample == null) {
            return KeyCheckResult.IGNORED;
        }
        if (sample.action != ACTION_DOWN || sample.repeatCount != 0) {
            return KeyCheckResult.IGNORED;
        }
        int bit;
        if (sample.keyCode == KEYCODE_DPAD_LEFT) {
            bit = BIT_LEFT;
        } else if (sample.keyCode == KEYCODE_DPAD_RIGHT) {
            bit = BIT_RIGHT;
        } else {
            return KeyCheckResult.IGNORED;
        }
        if (sample.deviceId <= 0
                || sample.virtualDevice
                || !sample.externalPhysicalKeyboard
                || !sample.alphabeticKeyboard) {
            return KeyCheckResult.IGNORED;
        }
        if (allowedRecheckDeviceId == null || allowedRecheckDeviceId.intValue() != sample.deviceId) {
            return KeyCheckResult.IGNORED;
        }

        int prev = receivedByNewDevice.containsKey(sample.deviceId)
                ? receivedByNewDevice.get(sample.deviceId)
                : 0;
        int next = prev | bit;
        receivedByNewDevice.put(sample.deviceId, next);
        latestNewDeviceId = sample.deviceId;

        if ((next & BIT_BOTH) == BIT_BOTH) {
            completedDeviceId = sample.deviceId;
            return KeyCheckResult.BOTH_RECEIVED;
        }
        return (bit == BIT_LEFT) ? KeyCheckResult.LEFT_RECEIVED : KeyCheckResult.RIGHT_RECEIVED;
    }

    public KeyCheckResult onKeyEvent(InputEventSample sample) {
        if (strictReconnectMode) {
            return onStrictReconnectKeyEvent(sample);
        }
        if (sample == null) {
            return KeyCheckResult.IGNORED;
        }
        if (sample.action != ACTION_DOWN || sample.repeatCount != 0) {
            return KeyCheckResult.IGNORED;
        }
        int bit;
        if (sample.keyCode == KEYCODE_DPAD_LEFT) {
            bit = BIT_LEFT;
        } else if (sample.keyCode == KEYCODE_DPAD_RIGHT) {
            bit = BIT_RIGHT;
        } else {
            return KeyCheckResult.IGNORED;
        }
        if (sample.deviceId <= 0 || sample.virtualDevice || !sample.externalPhysicalKeyboard) {
            return KeyCheckResult.IGNORED;
        }
        boolean allowedExistingRecheck = recheckAlreadyBonded
                && allowedRecheckDeviceId != null
                && allowedRecheckDeviceId.intValue() == sample.deviceId
                && sample.alphabeticKeyboard;
        if (baselineInputIds.contains(sample.deviceId) && !allowedExistingRecheck) {
            return KeyCheckResult.IGNORED;
        }

        int prev = receivedByNewDevice.containsKey(sample.deviceId)
                ? receivedByNewDevice.get(sample.deviceId)
                : 0;
        int next = prev | bit;
        receivedByNewDevice.put(sample.deviceId, next);
        latestNewDeviceId = sample.deviceId;

        if ((next & BIT_BOTH) == BIT_BOTH) {
            completedDeviceId = sample.deviceId;
            return KeyCheckResult.BOTH_RECEIVED;
        }
        return (bit == BIT_LEFT) ? KeyCheckResult.LEFT_RECEIVED : KeyCheckResult.RIGHT_RECEIVED;
    }

    private static Integer normalizeDeviceId(Integer deviceId) {
        return (deviceId != null && deviceId > 0) ? deviceId : null;
    }

    private static String normalizeTargetAddress(String rawAddress) {
        if (rawAddress == null) {
            return null;
        }
        String norm = BleCandidate.normalizeAddress(rawAddress);
        return norm.isEmpty() ? null : norm;
    }

    private static boolean stringEquals(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    private static boolean integerEquals(Integer a, Integer b) {
        return a == null ? b == null : a.equals(b);
    }
}
