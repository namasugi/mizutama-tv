package com.tamako.mizutama.tv.core;

import java.util.Locale;

/**
 * Immutable snapshot of a discovered BLE device within the current scan session.
 * Never persisted or logged.
 */
public final class BleCandidate {
    private final String address;
    private final String advertisedName;
    private final boolean advertisedNameComplete;
    private final String cachedName;
    private final boolean hasHidService;
    private final boolean bonded;
    private final boolean connectable;
    private final int rssi;
    private final long lastSeenMs;
    private final long seenOrder;

    public BleCandidate(
            String address,
            String advertisedName,
            String cachedName,
            boolean hasHidService,
            boolean bonded,
            int rssi,
            long lastSeenMs,
            long seenOrder
    ) {
        this(address, advertisedName, true, cachedName, hasHidService, bonded, true, rssi, lastSeenMs, seenOrder);
    }

    public BleCandidate(
            String address,
            String advertisedName,
            boolean advertisedNameComplete,
            String cachedName,
            boolean hasHidService,
            boolean bonded,
            boolean connectable,
            int rssi,
            long lastSeenMs,
            long seenOrder
    ) {
        this.address = normalizeAddress(address);
        this.advertisedName = normalizeName(advertisedName);
        this.advertisedNameComplete = this.advertisedName != null && advertisedNameComplete;
        this.cachedName = normalizeName(cachedName);
        this.hasHidService = hasHidService;
        this.bonded = bonded;
        this.connectable = connectable;
        this.rssi = rssi;
        this.lastSeenMs = lastSeenMs;
        this.seenOrder = seenOrder;
    }

    public String getAddress() {
        return address;
    }

    public String getAdvertisedName() {
        return advertisedName;
    }

    public boolean isAdvertisedNameComplete() {
        return advertisedNameComplete;
    }

    public String getCachedName() {
        return cachedName;
    }

    public boolean hasHidService() {
        return hasHidService;
    }

    public boolean isBonded() {
        return bonded;
    }

    public boolean isConnectable() {
        return connectable;
    }

    public int getRssi() {
        return rssi;
    }

    public long getLastSeenMs() {
        return lastSeenMs;
    }

    public long getSeenOrder() {
        return seenOrder;
    }

    /**
     * Returns advertised name first, falling back to cached name, or null if unknown.
     * If the advertised name is only a shortened prefix of the cached name, preserves the fuller cached name.
     */
    public String getDisplayName() {
        if (advertisedName != null) {
            if (!advertisedNameComplete
                    && cachedName != null
                    && cachedName.length() > advertisedName.length()
                    && cachedName.toLowerCase(Locale.ROOT).startsWith(advertisedName.toLowerCase(Locale.ROOT))) {
                return cachedName;
            }
            return advertisedName;
        }
        return cachedName;
    }

    public boolean isAdvertisedName() {
        if (advertisedName == null) {
            return false;
        }
        return getDisplayName() == advertisedName;
    }

    public boolean hasAnyName() {
        return advertisedName != null || cachedName != null;
    }

    public boolean isMizutamaName() {
        String name = getDisplayName();
        return name != null && name.toLowerCase(Locale.ROOT).contains("mizutama");
    }

    private boolean isAdvertisedMizutamaName() {
        return isMizutamaName() && isAdvertisedName();
    }

    private boolean isCachedMizutamaWithoutHid() {
        return isMizutamaName() && !isAdvertisedName() && !hasHidService;
    }

    public boolean isRecommended() {
        return isAdvertisedMizutamaName() || hasHidService;
    }

    /**
     * Returns whether starting a new pairing attempt is allowed for this candidate snapshot.
     * Unverified cached Mizutama entries without an HID advertisement are blocked even when
     * the OS reports connectable. Callers should prefer live OS bonded state.
     */
    public boolean canStartNewPairing() {
        return connectable && !isCachedMizutamaWithoutHid();
    }

    /**
     * Lower rank means higher priority in candidate ordering.
     * Non-connectable unbonded devices are always ranked below connectable or already-bonded devices.
     */
    public int getRank() {
        int base;
        boolean miz = isAdvertisedMizutamaName();
        if (miz && hasHidService) {
            base = 0;
        } else if (miz) {
            base = 1;
        } else if (hasHidService) {
            base = 2;
        } else if (hasAnyName()) {
            base = 3;
        } else {
            base = 4;
        }
        return (connectable || bonded) ? base : (base + 5);
    }

    /**
     * Short suffix used only on-screen to distinguish similar device names.
     */
    public String getShortIdentifier() {
        String clean = address.replace(":", "").replace("-", "").toUpperCase(Locale.ROOT);
        if (clean.length() <= 4) {
            return clean;
        }
        return clean.substring(clean.length() - 4);
    }

    public static String normalizeAddress(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.trim().toUpperCase(Locale.ROOT);
    }

    /**
     * Sanitizes untrusted device names into a safe single line:
     * collapses whitespace/line breaks/control characters, strips bidi override/isolate
     * marks and BOM, and preserves Japanese text and multi-codepoint emoji sequences (ZWJ, variation selectors).
     */
    public static String normalizeName(String raw) {
        if (raw == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder(raw.length());
        boolean prevSpace = true;
        int len = raw.length();
        for (int i = 0; i < len; ) {
            int cp = raw.codePointAt(i);
            i += Character.charCount(cp);
            if (isBidiOrUnsafeFormatControl(cp)) {
                continue;
            }
            if (Character.isWhitespace(cp) || Character.isISOControl(cp) || cp == 0x2028 || cp == 0x2029) {
                if (!prevSpace) {
                    sb.append(' ');
                    prevSpace = true;
                }
            } else {
                sb.appendCodePoint(cp);
                prevSpace = false;
            }
        }
        int end = sb.length();
        while (end > 0 && sb.charAt(end - 1) == ' ') {
            end--;
        }
        return end == 0 ? null : sb.substring(0, end);
    }

    private static boolean isBidiOrUnsafeFormatControl(int cp) {
        if (cp == 0x061C || cp == 0x200E || cp == 0x200F || cp == 0xFEFF) {
            return true;
        }
        if (cp >= 0x202A && cp <= 0x202E) {
            return true;
        }
        return cp >= 0x2066 && cp <= 0x2069;
    }
}
