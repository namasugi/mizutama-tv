package com.tamako.mizutama.tv.core;

/**
 * Pure Java state models and status enums for experimental native HID reconnect assistance.
 * Contains no Android dependencies and never includes device names or addresses in toString().
 */
public final class NativeReconnectState {
    private NativeReconnectState() {
    }

    public enum Availability {
        AVAILABLE,
        UNSUPPORTED_OS,
        NO_BLE_FEATURE,
        BLUETOOTH_OFF,
        MISSING_PERMISSION,
        SCANNER_UNAVAILABLE
    }

    /**
     * Last outcome of reconnect assistance.
     * Note: HID_SERVICE_FOUND only means GATT service 0x1812 was observed during a one-shot check;
     * it must never be presented as confirmed keyboard/input resume.
     */
    public enum LastResult {
        IDLE,
        MONITORING,
        ACL_ONLY_MONITORING,
        REQUESTING,
        HID_SERVICE_FOUND,
        HID_SERVICE_NOT_FOUND,
        PEER_NOT_FOUND,
        CONNECT_FAILED,
        CONNECT_TIMEOUT,
        DISCOVERY_TIMEOUT,
        DISCOVERY_FAILED,
        DISCONNECTED_DURING_DISCOVERY,
        PERMISSION_DENIED,
        TARGET_UNBONDED,
        UNAVAILABLE,
        SUPPRESSED,
        CANCELLED
    }

    public enum TriggerSource {
        NONE,
        SCAN_FIRST_MATCH,
        ACL_CONNECTED,
        MANUAL
    }

    public enum DeviceType {
        LE,
        DUAL
    }

    public enum DisableReason {
        NONE,
        USER_DISABLED,
        TARGET_UNBONDED,
        INVALID_CONFIG
    }

    public enum TriggerRejectReason {
        NONE,
        DISABLED,
        STALE_GENERATION,
        ADDRESS_MISMATCH,
        IN_FLIGHT,
        COOLDOWN,
        ACL_SUPPRESSED,
        SCAN_SUPPRESSED,
        CLOCK_RESET,
        INVALID_STATE
    }

    public static final class PairedDeviceInfo {
        private final String address;
        private final String displayName;
        private final String shortIdentifier;
        private final DeviceType deviceType;

        public PairedDeviceInfo(String address, String displayName, DeviceType deviceType) {
            this.address = BleCandidate.normalizeAddress(address);
            this.displayName = BleCandidate.normalizeName(displayName);
            this.shortIdentifier = shortIdOf(this.address);
            this.deviceType = deviceType;
        }

        public String getAddress() {
            return address;
        }

        public String getDisplayName() {
            return displayName;
        }

        public String getShortIdentifier() {
            return shortIdentifier;
        }

        public DeviceType getDeviceType() {
            return deviceType;
        }

        @Override
        public String toString() {
            return "PairedDeviceInfo{type=" + deviceType + "}";
        }
    }

    public static final class TriggerDecision {
        private final boolean allowed;
        private final TriggerRejectReason rejectReason;
        private final long generation;
        private final long attemptId;

        private TriggerDecision(boolean allowed, TriggerRejectReason rejectReason, long generation, long attemptId) {
            this.allowed = allowed;
            this.rejectReason = rejectReason;
            this.generation = generation;
            this.attemptId = attemptId;
        }

        public static TriggerDecision allow(long generation, long attemptId) {
            return new TriggerDecision(true, TriggerRejectReason.NONE, generation, attemptId);
        }

        public static TriggerDecision reject(TriggerRejectReason reason, long generation) {
            return new TriggerDecision(false, reason, generation, 0L);
        }

        public boolean isAllowed() {
            return allowed;
        }

        public TriggerRejectReason getRejectReason() {
            return rejectReason;
        }

        public long getGeneration() {
            return generation;
        }

        public long getAttemptId() {
            return attemptId;
        }
    }

    public static final class Status {
        private final Availability availability;
        private final boolean enabled;
        private final boolean scanActive;
        private final boolean aclFallbackActive;
        private final boolean attemptInProgress;
        private final String targetAddress;
        private final String targetShortId;
        private final long generation;
        private final LastResult lastResult;
        private final TriggerSource lastTrigger;
        private final int lastDetailCode;
        private final DisableReason lastDisableReason;
        private final boolean matchLostSupported;
        private final boolean discovering;

        public Status(
                Availability availability,
                boolean enabled,
                boolean scanActive,
                boolean aclFallbackActive,
                boolean attemptInProgress,
                String targetAddress,
                long generation,
                LastResult lastResult,
                TriggerSource lastTrigger,
                int lastDetailCode,
                DisableReason lastDisableReason,
                boolean matchLostSupported
        ) {
            this(
                    availability,
                    enabled,
                    scanActive,
                    aclFallbackActive,
                    attemptInProgress,
                    targetAddress,
                    generation,
                    lastResult,
                    lastTrigger,
                    lastDetailCode,
                    lastDisableReason,
                    matchLostSupported,
                    false
            );
        }

        public Status(
                Availability availability,
                boolean enabled,
                boolean scanActive,
                boolean aclFallbackActive,
                boolean attemptInProgress,
                String targetAddress,
                long generation,
                LastResult lastResult,
                TriggerSource lastTrigger,
                int lastDetailCode,
                DisableReason lastDisableReason,
                boolean matchLostSupported,
                boolean discovering
        ) {
            this.availability = availability != null ? availability : Availability.UNSUPPORTED_OS;
            this.enabled = enabled;
            this.scanActive = scanActive;
            this.aclFallbackActive = aclFallbackActive;
            this.attemptInProgress = attemptInProgress;
            this.targetAddress = targetAddress;
            this.targetShortId = targetAddress != null ? shortIdOf(targetAddress) : null;
            this.generation = generation;
            this.lastResult = lastResult != null ? lastResult : LastResult.IDLE;
            this.lastTrigger = lastTrigger != null ? lastTrigger : TriggerSource.NONE;
            this.lastDetailCode = lastDetailCode;
            this.lastDisableReason = lastDisableReason != null ? lastDisableReason : DisableReason.NONE;
            this.matchLostSupported = matchLostSupported;
            this.discovering = attemptInProgress && discovering;
        }

        public Availability getAvailability() {
            return availability;
        }

        public boolean isEnabled() {
            return enabled;
        }

        public boolean isScanActive() {
            return scanActive;
        }

        public boolean isAclFallbackActive() {
            return aclFallbackActive;
        }

        public boolean isAttemptInProgress() {
            return attemptInProgress;
        }

        public String getTargetAddress() {
            return targetAddress;
        }

        public String getTargetShortId() {
            return targetShortId;
        }

        public long getGeneration() {
            return generation;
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

        public DisableReason getLastDisableReason() {
            return lastDisableReason;
        }

        public boolean isMatchLostSupported() {
            return matchLostSupported;
        }

        public boolean isDiscovering() {
            return discovering;
        }

        @Override
        public String toString() {
            return "Status{availability=" + availability
                    + ", enabled=" + enabled
                    + ", scanActive=" + scanActive
                    + ", aclFallbackActive=" + aclFallbackActive
                    + ", attemptInProgress=" + attemptInProgress
                    + ", discovering=" + discovering
                    + ", generation=" + generation
                    + ", lastResult=" + lastResult
                    + ", lastTrigger=" + lastTrigger
                    + ", lastDetailCode=" + lastDetailCode
                    + ", lastDisableReason=" + lastDisableReason
                    + ", matchLostSupported=" + matchLostSupported
                    + "}";
        }
    }

    public static String shortIdOf(String normalizedAddress) {
        if (normalizedAddress == null || normalizedAddress.isEmpty()) {
            return null;
        }
        String clean = normalizedAddress.replace(":", "").replace("-", "");
        if (clean.length() <= 4) {
            return clean;
        }
        return clean.substring(clean.length() - 4);
    }

    /**
     * Validates standard 6-byte Bluetooth MAC address syntax (XX:XX:XX:XX:XX:XX).
     */
    public static boolean isValidBluetoothAddress(String raw) {
        if (raw == null) {
            return false;
        }
        String s = BleCandidate.normalizeAddress(raw);
        if (s.length() != 17) {
            return false;
        }
        for (int i = 0; i < 17; i++) {
            char c = s.charAt(i);
            if ((i + 1) % 3 == 0) {
                if (c != ':') {
                    return false;
                }
            } else {
                boolean hex = (c >= '0' && c <= '9') || (c >= 'A' && c <= 'F');
                if (!hex) {
                    return false;
                }
            }
        }
        return true;
    }

    public static boolean isSupportedDeviceType(int androidDeviceType) {
        // BluetoothDevice.DEVICE_TYPE_LE == 2, DEVICE_TYPE_DUAL == 3
        return androidDeviceType == 2 || androidDeviceType == 3;
    }

    public static DeviceType toDeviceType(int androidDeviceType) {
        if (androidDeviceType == 2) {
            return DeviceType.LE;
        }
        if (androidDeviceType == 3) {
            return DeviceType.DUAL;
        }
        return null;
    }
}
