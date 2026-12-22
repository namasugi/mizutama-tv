package com.tamako.mizutama.tv.core;

import com.tamako.mizutama.tv.core.NativeReconnectState.Availability;
import com.tamako.mizutama.tv.core.NativeReconnectState.DisableReason;
import com.tamako.mizutama.tv.core.NativeReconnectState.LastResult;
import com.tamako.mizutama.tv.core.NativeReconnectState.PairedDeviceInfo;
import com.tamako.mizutama.tv.core.NativeReconnectState.Status;
import com.tamako.mizutama.tv.core.NativeReconnectState.TriggerSource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Pure Java UI helpers for experimental native HID reconnect assistance (API 31+).
 * Contains no Android dependencies and never logs device names or addresses.
 */
public final class NativeReconnectUiHelper {
    public static final int LIST_NAME_MAX_CODE_POINTS = 24;
    public static final int CONFIRM_NAME_MAX_CODE_POINTS = 12;
    public static final int DEVICES_PER_PAGE = 3;

    public enum ReconnectIssueReason {
        UNSUPPORTED_OS,
        NO_BLE_FEATURE,
        PERMISSION_DENIED_SCAN,
        PERMISSION_DENIED_CONNECT,
        PERMISSION_DENIED_PERMANENT,
        BLUETOOTH_OFF,
        NO_ELIGIBLE_DEVICES,
        DEVICE_UNAVAILABLE
    }

    public enum ReconnectPendingAction {
        OPEN_SETTINGS,
        ENABLE_CONFIRM,
        MANUAL_KEY_TEST
    }

    public enum KeyTargetMatchState {
        MATCHED,
        WAITING_FOR_KEYBOARD,
        AMBIGUOUS_NAME,
        AMBIGUOUS_INPUT,
        UNVERIFIED_TARGET
    }

    public interface TextWidthMeasurer {
        float measureWidth(String text);
    }

    public enum StatusNotice {
        DISABLED,
        ACTIVE_SCAN,
        ACL_ONLY,
        REQUESTING,
        CONNECTING_MANUAL_15S,
        DISCOVERING,
        HID_FOUND_NOT_KEY_VERIFIED,
        HID_SERVICE_NOT_FOUND,
        PEER_NOT_FOUND,
        CONNECT_FAILED,
        CONNECT_TIMEOUT,
        CONNECT_TIMEOUT_MANUAL_15S,
        DISCOVERY_TIMEOUT,
        DISCOVERY_FAILED,
        DISCONNECTED_DURING_DISCOVERY,
        TARGET_UNBONDED,
        BLUETOOTH_OFF,
        MISSING_PERMISSION,
        NO_BLE_FEATURE,
        UNSUPPORTED_OS
    }

    private NativeReconnectUiHelper() {
    }

    public static boolean isReconnectScreen(SetupScreen screen) {
        if (screen == null) {
            return false;
        }
        switch (screen) {
            case RECONNECT_PICK:
            case RECONNECT_CONFIRM:
            case RECONNECT_ON:
            case RECONNECT_KEY_TEST:
            case RECONNECT_OFF:
            case RECONNECT_ISSUE:
                return true;
            default:
                return false;
        }
    }

    /**
     * Normalizes an untrusted device name for UI display: collapses whitespace/line breaks/
     * control and bidi characters via BleCandidate.normalizeName, falls back when blank,
     * and truncates cleanly at a Unicode code-point boundary.
     */
    public static String formatDisplayName(String rawName, String fallbackUnnamed, int maxCodePoints) {
        String normalized = BleCandidate.normalizeName(rawName);
        if (normalized == null || normalized.isEmpty()) {
            return fallbackUnnamed != null ? fallbackUnnamed : "";
        }
        int limit = Math.max(1, maxCodePoints);
        int count = normalized.codePointCount(0, normalized.length());
        if (count <= limit) {
            return normalized;
        }
        int endIndex = normalized.offsetByCodePoints(0, limit);
        return normalized.substring(0, endIndex) + "\u2026";
    }

    /**
     * Normalizes and truncates a device name for the confirmation body by both
     * Unicode code-point budget (cluster-safe for ZWJ/variation-selector emoji)
     * and actual rendered width via the supplied measurer.
     * The short identifier is always rendered separately so it is never truncated.
     */
    public static String formatConfirmNameForWidth(
            String rawName,
            String fallbackUnnamed,
            int maxCodePoints,
            float maxWidthPx,
            TextWidthMeasurer measurer
    ) {
        String normalized = BleCandidate.normalizeName(rawName);
        String base;
        boolean truncated = false;
        if (normalized == null || normalized.isEmpty()) {
            base = fallbackUnnamed != null ? fallbackUnnamed : "";
        } else {
            int limit = Math.max(1, maxCodePoints);
            if (normalized.codePointCount(0, normalized.length()) > limit) {
                int endIndex = normalized.offsetByCodePoints(0, limit);
                while (endIndex > 0 && endIndex < normalized.length()) {
                    int nextCp = normalized.codePointAt(endIndex);
                    int lastCp = normalized.codePointBefore(endIndex);
                    if (isJoinerExtendOrModifier(nextCp) || lastCp == 0x200D) {
                        endIndex = previousSafeCutIndex(normalized, endIndex);
                    } else {
                        break;
                    }
                }
                base = endIndex > 0 ? normalized.substring(0, endIndex) : "";
                truncated = true;
            } else {
                base = normalized;
            }
        }

        int baseEnd = base.length();
        String candidate = truncated ? (base + "\u2026") : base;
        if (maxWidthPx <= 0f || measurer == null) {
            return candidate;
        }
        while (baseEnd > 0 && measurer.measureWidth(candidate) > maxWidthPx) {
            baseEnd = previousSafeCutIndex(base, baseEnd);
            candidate = (baseEnd > 0 ? base.substring(0, baseEnd) : "") + "\u2026";
        }
        return candidate;
    }

    private static int previousSafeCutIndex(String s, int endIndex) {
        if (endIndex <= 0) {
            return 0;
        }
        int idx = s.offsetByCodePoints(endIndex, -1);
        while (idx > 0) {
            int cp = s.codePointAt(idx);
            int prevIdx = s.offsetByCodePoints(idx, -1);
            int prevCp = s.codePointAt(prevIdx);
            if (isJoinerExtendOrModifier(cp) || prevCp == 0x200D) {
                idx = prevIdx;
            } else {
                break;
            }
        }
        return idx;
    }

    private static boolean isJoinerExtendOrModifier(int cp) {
        if (cp == 0x200D || cp == 0xFE0E || cp == 0xFE0F || cp == 0x20E3) {
            return true;
        }
        if (cp >= 0x1F3FB && cp <= 0x1F3FF) {
            return true;
        }
        if (cp >= 0xE0020 && cp <= 0xE007F) {
            return true;
        }
        return Character.getType(cp) == Character.NON_SPACING_MARK;
    }

    public static String formatShortId(String address) {
        String normalized = BleCandidate.normalizeAddress(address);
        String shortId = NativeReconnectState.shortIdOf(normalized);
        return (shortId != null && !shortId.isEmpty()) ? shortId : "----";
    }

    /**
     * Returns eligible devices sorted deterministically so reordering never swaps selection.
     * Selection is always tracked by normalized Bluetooth address.
     */
    public static List<PairedDeviceInfo> sortEligibleDevices(List<PairedDeviceInfo> raw) {
        if (raw == null || raw.isEmpty()) {
            return Collections.emptyList();
        }
        List<PairedDeviceInfo> copy = new ArrayList<>();
        for (PairedDeviceInfo info : raw) {
            if (info == null) {
                continue;
            }
            String addr = BleCandidate.normalizeAddress(info.getAddress());
            if (!NativeReconnectState.isValidBluetoothAddress(addr)) {
                continue;
            }
            copy.add(info);
        }
        Collections.sort(copy, new Comparator<PairedDeviceInfo>() {
            @Override
            public int compare(PairedDeviceInfo a, PairedDeviceInfo b) {
                int rankA = rankForSort(a);
                int rankB = rankForSort(b);
                if (rankA != rankB) {
                    return Integer.compare(rankA, rankB);
                }
                String nameA = lowerOrEmpty(a.getDisplayName());
                String nameB = lowerOrEmpty(b.getDisplayName());
                int nameCmp = nameA.compareTo(nameB);
                if (nameCmp != 0) {
                    return nameCmp;
                }
                String addrA = BleCandidate.normalizeAddress(a.getAddress());
                String addrB = BleCandidate.normalizeAddress(b.getAddress());
                return addrA.compareTo(addrB);
            }
        });
        return Collections.unmodifiableList(copy);
    }

    private static int rankForSort(PairedDeviceInfo info) {
        String name = BleCandidate.normalizeName(info.getDisplayName());
        if (name == null) {
            return 2;
        }
        if (name.toLowerCase(Locale.ROOT).contains("mizutama")) {
            return 0;
        }
        return 1;
    }

    private static String lowerOrEmpty(String raw) {
        String norm = BleCandidate.normalizeName(raw);
        return norm != null ? norm.toLowerCase(Locale.ROOT) : "";
    }

    /**
     * Strictly resolves a target device by normalized Bluetooth address.
     * Never falls back to list index or matching name.
     */
    public static PairedDeviceInfo findDeviceByAddress(List<PairedDeviceInfo> devices, String selectedAddress) {
        String target = BleCandidate.normalizeAddress(selectedAddress);
        if (!NativeReconnectState.isValidBluetoothAddress(target) || devices == null || devices.isEmpty()) {
            return null;
        }
        for (PairedDeviceInfo info : devices) {
            if (info == null) {
                continue;
            }
            if (target.equals(BleCandidate.normalizeAddress(info.getAddress()))) {
                return info;
            }
        }
        return null;
    }

    public static boolean hasDuplicateNormalizedName(String rawName, List<PairedDeviceInfo> devices) {
        String target = BleCandidate.normalizeName(rawName);
        if (target == null || devices == null || devices.isEmpty()) {
            return false;
        }
        String key = target.toLowerCase(Locale.ROOT);
        int matches = 0;
        for (PairedDeviceInfo info : devices) {
            if (info == null) {
                continue;
            }
            String norm = BleCandidate.normalizeName(info.getDisplayName());
            if (norm != null && norm.toLowerCase(Locale.ROOT).equals(key)) {
                matches++;
                if (matches > 1) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Returns the target's normalized name for already-bonded KeyCheckTracker matching
     * ONLY if the enabled target still exists in the bonded eligible list and no other
     * eligible device shares its normalized name (case-insensitive).
     */
    public static String resolveUniqueKeyCheckName(List<PairedDeviceInfo> eligible, String targetAddress) {
        PairedDeviceInfo target = findDeviceByAddress(eligible, targetAddress);
        if (target == null) {
            return null;
        }
        String name = BleCandidate.normalizeName(target.getDisplayName());
        if (name == null || hasDuplicateNormalizedName(name, eligible)) {
            return null;
        }
        return name;
    }

    /**
     * Verifies whether explicit user confirmation may invoke controller.enable(selectedAddress).
     */
    public static boolean canEnable(Status status, List<PairedDeviceInfo> eligible, String selectedAddress) {
        if (status == null) {
            return false;
        }
        Availability avail = status.getAvailability();
        if (avail == Availability.UNSUPPORTED_OS
                || avail == Availability.NO_BLE_FEATURE
                || avail == Availability.BLUETOOTH_OFF
                || avail == Availability.MISSING_PERMISSION) {
            return false;
        }
        return findDeviceByAddress(eligible, selectedAddress) != null;
    }

    /**
     * Returns true when the user should still be allowed to open RECONNECT_ON and disable
     * assistance even after permission revocation or Bluetooth being turned off.
     */
    public static boolean shouldAllowDirectManageWhenEnabled(Status status) {
        return status != null && status.isEnabled();
    }

    /**
     * Maps controller status into an honest, user-facing state classification.
     * Never reports HID_SERVICE_FOUND as completed key input, and explicitly reports
     * ACL-only monitoring whenever scanActive is false while enabled.
     */
    public static StatusNotice classifyStatusNotice(Status status) {
        if (status == null) {
            return StatusNotice.UNSUPPORTED_OS;
        }
        Availability avail = status.getAvailability();
        if (avail == Availability.UNSUPPORTED_OS) {
            return StatusNotice.UNSUPPORTED_OS;
        }
        if (avail == Availability.NO_BLE_FEATURE) {
            return StatusNotice.NO_BLE_FEATURE;
        }
        if (avail == Availability.MISSING_PERMISSION) {
            return StatusNotice.MISSING_PERMISSION;
        }
        if (avail == Availability.BLUETOOTH_OFF) {
            return StatusNotice.BLUETOOTH_OFF;
        }
        if (!status.isEnabled()) {
            if (status.getLastDisableReason() == DisableReason.TARGET_UNBONDED) {
                return StatusNotice.TARGET_UNBONDED;
            }
            return StatusNotice.DISABLED;
        }
        if (status.isAttemptInProgress()) {
            if (status.isDiscovering()) {
                return StatusNotice.DISCOVERING;
            }
            if (status.getLastTrigger() == TriggerSource.MANUAL) {
                return StatusNotice.CONNECTING_MANUAL_15S;
            }
            return StatusNotice.REQUESTING;
        }
        if (!status.isScanActive()) {
            return StatusNotice.ACL_ONLY;
        }
        LastResult last = status.getLastResult();
        if (last == LastResult.HID_SERVICE_FOUND) {
            return StatusNotice.HID_FOUND_NOT_KEY_VERIFIED;
        }
        if (last == LastResult.HID_SERVICE_NOT_FOUND) {
            return StatusNotice.HID_SERVICE_NOT_FOUND;
        }
        if (last == LastResult.CONNECT_TIMEOUT) {
            return status.getLastTrigger() == TriggerSource.MANUAL
                    ? StatusNotice.CONNECT_TIMEOUT_MANUAL_15S
                    : StatusNotice.CONNECT_TIMEOUT;
        }
        if (last == LastResult.DISCOVERY_TIMEOUT) {
            return StatusNotice.DISCOVERY_TIMEOUT;
        }
        if (last == LastResult.DISCONNECTED_DURING_DISCOVERY) {
            return StatusNotice.DISCONNECTED_DURING_DISCOVERY;
        }
        if (last == LastResult.DISCOVERY_FAILED) {
            return StatusNotice.DISCOVERY_FAILED;
        }
        if (last == LastResult.PEER_NOT_FOUND) {
            return StatusNotice.PEER_NOT_FOUND;
        }
        if (last == LastResult.CONNECT_FAILED) {
            return StatusNotice.CONNECT_FAILED;
        }
        return StatusNotice.ACTIVE_SCAN;
    }

    /**
     * Returns true only when {@code detailCode} is a non-zero Android GATT/HCI status
     * code belonging to an actual GATT failure or disconnect outcome.
     * Never exposes scan errors, permission codes, or zero/placeholder codes.
     */
    public static boolean isDisplayableGattStatusCode(LastResult result, int detailCode) {
        if (detailCode <= 0 || detailCode > 257) {
            return false;
        }
        return result == LastResult.PEER_NOT_FOUND
                || result == LastResult.CONNECT_FAILED
                || result == LastResult.DISCOVERY_FAILED
                || result == LastResult.DISCONNECTED_DURING_DISCOVERY;
    }

    /**
     * Suppresses pre-confirmation status notes on RECONNECT_KEY_TEST once at least
     * one key has actually been received, preventing contradictory messages even
     * if async status notifications arrive later.
     */
    public static boolean shouldSuppressStatusNoteForKeyTest(
            StatusNotice notice,
            boolean anyKeyReceived,
            boolean bothKeysReceived
    ) {
        if (notice == null || notice == StatusNotice.ACTIVE_SCAN || notice == StatusNotice.DISABLED) {
            return true;
        }
        if (anyKeyReceived || bothKeysReceived) {
            switch (notice) {
                case HID_FOUND_NOT_KEY_VERIFIED:
                case HID_SERVICE_NOT_FOUND:
                case PEER_NOT_FOUND:
                case CONNECT_FAILED:
                case CONNECT_TIMEOUT:
                case CONNECT_TIMEOUT_MANUAL_15S:
                case DISCOVERY_TIMEOUT:
                case DISCOVERY_FAILED:
                case DISCONNECTED_DURING_DISCOVERY:
                case DISCOVERING:
                case CONNECTING_MANUAL_15S:
                case REQUESTING:
                case ACL_ONLY:
                    return true;
                default:
                    return false;
            }
        }
        return false;
    }

    /**
     * Returns true when an active reconnect management or key-test screen must
     * navigate away because the target device was unbonded.
     */
    public static boolean shouldLeaveScreenForUnbondedTarget(SetupScreen currentScreen, Status status) {
        if (status == null || status.isEnabled()) {
            return false;
        }
        if (status.getLastDisableReason() != DisableReason.TARGET_UNBONDED) {
            return false;
        }
        return currentScreen == SetupScreen.RECONNECT_ON
                || currentScreen == SetupScreen.RECONNECT_KEY_TEST;
    }

    /**
     * Returns true when RECONNECT_KEY_TEST must clear accumulated key progress
     * because the controller generation, target address, enabled state, or
     * usable availability changed.
     */
    public static boolean shouldResetReconnectKeyProgress(Status previous, Status current) {
        if (current == null || !current.isEnabled()) {
            return true;
        }
        if (previous == null) {
            return false;
        }
        if (previous.isEnabled() != current.isEnabled()) {
            return true;
        }
        if (previous.getGeneration() != current.getGeneration()) {
            return true;
        }
        if (!stringEquals(previous.getTargetAddress(), current.getTargetAddress())) {
            return true;
        }
        boolean prevUsable = isAvailabilityUsableForKeyTest(previous.getAvailability());
        boolean currUsable = isAvailabilityUsableForKeyTest(current.getAvailability());
        return prevUsable != currUsable;
    }

    public static boolean isAvailabilityUsableForKeyTest(Availability availability) {
        return availability == Availability.AVAILABLE
                || availability == Availability.SCANNER_UNAVAILABLE;
    }

    public static boolean shouldTriggerManualReconnectForKeyTest(Status status, Integer matchedInputDeviceId) {
        if (status == null || !status.isEnabled()) {
            return false;
        }
        if (status.getAvailability() != Availability.AVAILABLE
                && status.getAvailability() != Availability.SCANNER_UNAVAILABLE) {
            return false;
        }
        if (status.isAttemptInProgress()) {
            return false;
        }
        return matchedInputDeviceId == null;
    }

    public static boolean isSameStatusSnapshot(Status a, Status b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        return a.getAvailability() == b.getAvailability()
                && a.isEnabled() == b.isEnabled()
                && a.isScanActive() == b.isScanActive()
                && a.isAclFallbackActive() == b.isAclFallbackActive()
                && a.isAttemptInProgress() == b.isAttemptInProgress()
                && a.isDiscovering() == b.isDiscovering()
                && a.getGeneration() == b.getGeneration()
                && a.getLastResult() == b.getLastResult()
                && a.getLastTrigger() == b.getLastTrigger()
                && a.getLastDetailCode() == b.getLastDetailCode()
                && a.getLastDisableReason() == b.getLastDisableReason()
                && a.isMatchLostSupported() == b.isMatchLostSupported()
                && stringEquals(a.getTargetAddress(), b.getTargetAddress());
    }

    public static int clampPageIndex(int requested, int totalItems, int perPage) {
        if (totalItems <= 0 || perPage <= 0) {
            return 0;
        }
        int totalPages = (totalItems + perPage - 1) / perPage;
        if (requested < 0) {
            return 0;
        }
        if (requested >= totalPages) {
            return totalPages - 1;
        }
        return requested;
    }

    public static int totalPages(int totalItems, int perPage) {
        if (totalItems <= 0 || perPage <= 0) {
            return 1;
        }
        return (totalItems + perPage - 1) / perPage;
    }

    private static boolean stringEquals(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }
}
