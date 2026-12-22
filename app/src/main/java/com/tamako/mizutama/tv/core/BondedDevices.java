package com.tamako.mizutama.tv.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure Java models, sanitization, classification, sorting, and pagination helpers
 * for the read-only paired devices viewer (API 31+).
 *
 * Contains no Android dependencies, never persists or logs data, and never stores
 * full Bluetooth MAC addresses inside Snapshot/Entry objects.
 */
public final class BondedDevices {
    public static final int VISIBLE_ROWS = 3;
    public static final int MAX_DISPLAY_NAME_CODE_POINTS = 32;
    private static final int MAX_INPUT_CHARS = 512;

    // Android BluetoothDevice transport constants (kept pure-Java here).
    public static final int DEVICE_TYPE_UNKNOWN = 0;
    public static final int DEVICE_TYPE_CLASSIC = 1;
    public static final int DEVICE_TYPE_LE = 2;
    public static final int DEVICE_TYPE_DUAL = 3;

    // Classic HID Service UUID (0x1124).
    private static final String CLASSIC_HID_SHORT = "1124";
    private static final String BASE_SUFFIX = "00001000800000805f9b34fb";

    // Precompiled patterns for full MAC address detection/redaction and wrapper cleanup.
    private static final Pattern SEPARATED_MAC_PATTERN = Pattern.compile(
            "[0-9A-Fa-f]{2}([:\\-_ .])(?:[0-9A-Fa-f]{2}\\1){4}[0-9A-Fa-f]{2}"
                    + "|[0-9A-Fa-f]{4}\\.[0-9A-Fa-f]{4}\\.[0-9A-Fa-f]{4}"
    );
    private static final Pattern BARE_HEX12_PATTERN = Pattern.compile("[0-9A-Fa-f]{12,}");
    private static final Pattern MAC_ONLY_PATTERN = Pattern.compile(
            "^(?:[0-9A-Fa-f]{2}([:\\-_ .])(?:[0-9A-Fa-f]{2}\\1){4}[0-9A-Fa-f]{2}"
                    + "|[0-9A-Fa-f]{4}\\.[0-9A-Fa-f]{4}\\.[0-9A-Fa-f]{4}"
                    + "|[0-9A-Fa-f]{12})$"
    );
    private static final Pattern EMPTY_WRAPPER_PATTERN = Pattern.compile(
            "\\(\\s*\\)|\\[\\s*\\]|\\{\\s*\\}|\\uFF08\\s*\\uFF09|\\u3010\\s*\\u3011|\\uFF3B\\s*\\uFF3D|\\uFF1C\\s*\\uFF1E"
    );
    private static final Pattern OUTER_SEPARATORS_PATTERN = Pattern.compile(
            "^[\\s\\-_\\u2013\\u2014:;.,/\\u00B7\\u2022]+|[\\s\\-_\\u2013\\u2014:;.,/\\u00B7\\u2022]+$"
    );
    private static final Pattern COLLAPSE_SPACES_PATTERN = Pattern.compile(" {2,}");

    private BondedDevices() {
    }

    public enum ReadState {
        OK,
        UNSUPPORTED,
        MISSING_PERMISSION,
        BLUETOOTH_OFF,
        READ_FAILED
    }

    public enum TransportType {
        LE,
        CLASSIC,
        DUAL,
        UNKNOWN
    }

    public enum BleConnectionState {
        CONNECTED,
        NOT_CONFIRMED,
        NOT_APPLICABLE
    }

    public enum HidInfo {
        PRESENT,
        NONE
    }

    public enum AssistStatus {
        TARGET,
        NOT_TARGET,
        UNCONFIRMED,
        ASSIST_OFF
    }

    /**
     * Temporary raw device snapshot passed from the Android reader layer (or unit tests).
     * Full address is used strictly in-memory during buildSnapshot() and never copied into Entry.
     */
    public static final class RawDevice {
        final String address;
        final String name;
        final String alias;
        final int deviceTypeCode;
        final List<String> uuids;

        public RawDevice(
                String address,
                String name,
                String alias,
                int deviceTypeCode,
                List<String> uuids
        ) {
            this.address = address;
            this.name = name;
            this.alias = alias;
            this.deviceTypeCode = deviceTypeCode;
            this.uuids = uuids;
        }
    }

    /**
     * Immutable, display-safe paired device entry.
     * Deliberately omits the full Bluetooth address.
     */
    public static final class Entry {
        private final String displayName;
        private final String shortId;
        private final TransportType transport;
        private final BleConnectionState bleConnection;
        private final HidInfo hidInfo;
        private final AssistStatus assistStatus;

        public Entry(
                String displayName,
                String shortId,
                TransportType transport,
                BleConnectionState bleConnection,
                HidInfo hidInfo,
                AssistStatus assistStatus
        ) {
            this.displayName = displayName;
            this.shortId = shortId;
            this.transport = transport != null ? transport : TransportType.UNKNOWN;
            this.bleConnection = bleConnection != null ? bleConnection : BleConnectionState.NOT_CONFIRMED;
            this.hidInfo = hidInfo != null ? hidInfo : HidInfo.NONE;
            this.assistStatus = assistStatus != null ? assistStatus : AssistStatus.ASSIST_OFF;
        }

        /**
         * Returns the sanitized single-line display name, or null if unknown/blank/MAC-only.
         */
        public String getDisplayName() {
            return displayName;
        }

        public boolean isUnnamed() {
            return displayName == null;
        }

        /**
         * Returns the uppercase 4-character suffix of a valid MAC address, or null if unavailable.
         */
        public String getShortId() {
            return shortId;
        }

        public TransportType getTransport() {
            return transport;
        }

        public BleConnectionState getBleConnection() {
            return bleConnection;
        }

        public HidInfo getHidInfo() {
            return hidInfo;
        }

        public AssistStatus getAssistStatus() {
            return assistStatus;
        }

        public boolean isLiveConnected() {
            return bleConnection == BleConnectionState.CONNECTED;
        }

        @Override
        public String toString() {
            return "Entry{transport=" + transport
                    + ", ble=" + bleConnection
                    + ", hid=" + hidInfo
                    + ", assist=" + assistStatus
                    + ", unnamed=" + isUnnamed()
                    + "}";
        }
    }

    public static final class Snapshot {
        private final ReadState state;
        private final List<Entry> entries;

        private Snapshot(ReadState state, List<Entry> entries) {
            this.state = state != null ? state : ReadState.READ_FAILED;
            this.entries = entries != null
                    ? Collections.unmodifiableList(entries)
                    : Collections.emptyList();
        }

        public ReadState getState() {
            return state;
        }

        public List<Entry> getEntries() {
            return entries;
        }

        public boolean isEmpty() {
            return entries.isEmpty();
        }

        @Override
        public String toString() {
            return "Snapshot{state=" + state + ", count=" + entries.size() + "}";
        }
    }

    public static final class PageWindow {
        public final int startIndex;
        public final int endIndexExclusive;
        public final int selectedSlot;
        public final int pageIndex;
        public final int totalPages;
        public final int totalCount;

        public PageWindow(
                int startIndex,
                int endIndexExclusive,
                int selectedSlot,
                int pageIndex,
                int totalPages,
                int totalCount
        ) {
            this.startIndex = startIndex;
            this.endIndexExclusive = endIndexExclusive;
            this.selectedSlot = selectedSlot;
            this.pageIndex = pageIndex;
            this.totalPages = totalPages;
            this.totalCount = totalCount;
        }
    }

    private static final class IndexedEntry {
        final Entry entry;
        final int originalIndex;

        IndexedEntry(Entry entry, int originalIndex) {
            this.entry = entry;
            this.originalIndex = originalIndex;
        }
    }

    public static Snapshot statusOnly(ReadState state) {
        return new Snapshot(state, Collections.emptyList());
    }

    /**
     * Converts raw device snapshots into a deterministically sorted, display-safe Snapshot.
     * Never merges entries by name, short ID, or missing address.
     */
    public static Snapshot buildSnapshot(
            ReadState state,
            List<RawDevice> rawDevices,
            boolean assistEnabled,
            String assistTargetAddress,
            Set<String> gattConnectedAddresses
    ) {
        if (state != ReadState.OK) {
            return statusOnly(state);
        }
        if (rawDevices == null || rawDevices.isEmpty()) {
            return statusOnly(ReadState.OK);
        }

        String normalizedTarget = null;
        if (assistEnabled) {
            String candidate = BleCandidate.normalizeAddress(assistTargetAddress);
            if (NativeReconnectState.isValidBluetoothAddress(candidate)) {
                normalizedTarget = candidate;
            }
        }

        Set<String> normalizedConnected = new HashSet<>();
        if (gattConnectedAddresses != null) {
            for (String addr : gattConnectedAddresses) {
                String norm = BleCandidate.normalizeAddress(addr);
                if (NativeReconnectState.isValidBluetoothAddress(norm)) {
                    normalizedConnected.add(norm);
                }
            }
        }

        List<IndexedEntry> items = new ArrayList<>(rawDevices.size());
        for (int i = 0; i < rawDevices.size(); i++) {
            RawDevice raw = rawDevices.get(i);
            if (raw == null) {
                continue;
            }

            String normAddr = BleCandidate.normalizeAddress(raw.address);
            boolean hasValidAddress = NativeReconnectState.isValidBluetoothAddress(normAddr);
            String shortId = hasValidAddress ? NativeReconnectState.shortIdOf(normAddr) : null;

            TransportType transport = toTransportType(raw.deviceTypeCode);

            BleConnectionState bleConnection;
            if (transport == TransportType.CLASSIC) {
                bleConnection = BleConnectionState.NOT_APPLICABLE;
            } else if (hasValidAddress && normalizedConnected.contains(normAddr)) {
                bleConnection = BleConnectionState.CONNECTED;
            } else {
                bleConnection = BleConnectionState.NOT_CONFIRMED;
            }

            HidInfo hidInfo = containsAnyHidUuid(raw.uuids) ? HidInfo.PRESENT : HidInfo.NONE;

            AssistStatus assistStatus;
            if (!assistEnabled) {
                assistStatus = AssistStatus.ASSIST_OFF;
            } else if (!hasValidAddress || normalizedTarget == null) {
                assistStatus = AssistStatus.UNCONFIRMED;
            } else if (normAddr.equals(normalizedTarget)) {
                assistStatus = AssistStatus.TARGET;
            } else {
                assistStatus = AssistStatus.NOT_TARGET;
            }

            String displayName = sanitizeDisplayName(
                    raw.name,
                    raw.alias,
                    hasValidAddress ? normAddr : null
            );

            items.add(new IndexedEntry(
                    new Entry(displayName, shortId, transport, bleConnection, hidInfo, assistStatus),
                    i
            ));
        }

        Collections.sort(items, ENTRY_ORDER);

        List<Entry> sorted = new ArrayList<>(items.size());
        for (IndexedEntry item : items) {
            sorted.add(item.entry);
        }
        return new Snapshot(ReadState.OK, sorted);
    }

    private static final Comparator<IndexedEntry> ENTRY_ORDER = (a, b) -> {
        Entry ea = a.entry;
        Entry eb = b.entry;

        int cmp = Integer.compare(assistRank(ea.assistStatus), assistRank(eb.assistStatus));
        if (cmp != 0) {
            return cmp;
        }
        cmp = Integer.compare(hidRank(ea.hidInfo), hidRank(eb.hidInfo));
        if (cmp != 0) {
            return cmp;
        }
        cmp = Integer.compare(bleRank(ea.bleConnection), bleRank(eb.bleConnection));
        if (cmp != 0) {
            return cmp;
        }
        cmp = Integer.compare(transportRank(ea.transport), transportRank(eb.transport));
        if (cmp != 0) {
            return cmp;
        }
        cmp = Integer.compare(ea.isUnnamed() ? 1 : 0, eb.isUnnamed() ? 1 : 0);
        if (cmp != 0) {
            return cmp;
        }
        if (!ea.isUnnamed() && !eb.isUnnamed()) {
            cmp = ea.displayName.toLowerCase(Locale.ROOT).compareTo(eb.displayName.toLowerCase(Locale.ROOT));
            if (cmp != 0) {
                return cmp;
            }
            cmp = ea.displayName.compareTo(eb.displayName);
            if (cmp != 0) {
                return cmp;
            }
        }
        cmp = compareNullable(ea.shortId, eb.shortId);
        if (cmp != 0) {
            return cmp;
        }
        return Integer.compare(a.originalIndex, b.originalIndex);
    };

    private static int assistRank(AssistStatus status) {
        return status == AssistStatus.TARGET ? 0 : 1;
    }

    private static int hidRank(HidInfo hid) {
        return hid == HidInfo.PRESENT ? 0 : 1;
    }

    private static int bleRank(BleConnectionState ble) {
        if (ble == BleConnectionState.CONNECTED) {
            return 0;
        }
        if (ble == BleConnectionState.NOT_CONFIRMED) {
            return 1;
        }
        return 2;
    }

    private static int transportRank(TransportType type) {
        switch (type) {
            case LE: return 0;
            case DUAL: return 1;
            case UNKNOWN: return 2;
            case CLASSIC: return 3;
            default: return 4;
        }
    }

    private static int compareNullable(String a, String b) {
        if (a == null && b == null) {
            return 0;
        }
        if (a == null) {
            return 1;
        }
        if (b == null) {
            return -1;
        }
        return a.compareTo(b);
    }

    public static TransportType toTransportType(int deviceTypeCode) {
        switch (deviceTypeCode) {
            case DEVICE_TYPE_LE: return TransportType.LE;
            case DEVICE_TYPE_CLASSIC: return TransportType.CLASSIC;
            case DEVICE_TYPE_DUAL: return TransportType.DUAL;
            default: return TransportType.UNKNOWN;
        }
    }

    public static boolean isClassicHidUuidString(String raw) {
        if (raw == null) {
            return false;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (normalized.startsWith("0x")) {
            normalized = normalized.substring(2);
        }
        normalized = normalized.replace("-", "");
        if (normalized.equals(CLASSIC_HID_SHORT) || normalized.equals("0000" + CLASSIC_HID_SHORT)) {
            return true;
        }
        return normalized.equals("0000" + CLASSIC_HID_SHORT + BASE_SUFFIX);
    }

    public static boolean containsAnyHidUuid(List<String> uuidStrings) {
        if (uuidStrings == null) {
            return false;
        }
        for (String raw : uuidStrings) {
            if (raw != null && (HidUuidMatcher.isHidUuidString(raw) || isClassicHidUuidString(raw))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Picks the sanitized name from rawName, falling back to rawAlias when rawName is missing,
     * blank, control/bidi-only, or MAC-only. Strips embedded full MAC strings and truncates
     * safely at a Unicode code-point boundary.
     */
    public static String sanitizeDisplayName(String rawName, String rawAlias, String normalizedDeviceAddress) {
        String name = sanitizeSingleName(rawName, normalizedDeviceAddress);
        if (name != null) {
            return name;
        }
        return sanitizeSingleName(rawAlias, normalizedDeviceAddress);
    }

    private static String sanitizeSingleName(String raw, String normalizedDeviceAddress) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        String capped = capInputLength(raw, MAX_INPUT_CHARS);
        String cleaned = cleanRawText(capped);
        if (cleaned == null || cleaned.isEmpty() || MAC_ONLY_PATTERN.matcher(cleaned).matches()) {
            return null;
        }

        String ownHex12 = null;
        if (normalizedDeviceAddress != null && NativeReconnectState.isValidBluetoothAddress(normalizedDeviceAddress)) {
            ownHex12 = normalizedDeviceAddress.replace(":", "").toUpperCase(Locale.ROOT);
        }

        boolean macRemoved = false;
        String redacted = cleaned;

        Matcher sepMatcher = SEPARATED_MAC_PATTERN.matcher(redacted);
        if (sepMatcher.find()) {
            macRemoved = true;
            redacted = sepMatcher.replaceAll(" ");
        }

        if (ownHex12 != null) {
            Matcher ownMatcher = Pattern.compile(ownHex12, Pattern.CASE_INSENSITIVE).matcher(redacted);
            if (ownMatcher.find()) {
                macRemoved = true;
                redacted = ownMatcher.replaceAll(" ");
            }
        }

        Matcher bareMatcher = BARE_HEX12_PATTERN.matcher(redacted);
        if (bareMatcher.find()) {
            macRemoved = true;
            redacted = bareMatcher.replaceAll(" ");
        }

        redacted = removeEmptyWrappers(redacted);
        if (macRemoved) {
            redacted = OUTER_SEPARATORS_PATTERN.matcher(redacted).replaceAll("");
        }
        redacted = COLLAPSE_SPACES_PATTERN.matcher(redacted).replaceAll(" ").trim();
        if (redacted.isEmpty()
                || MAC_ONLY_PATTERN.matcher(redacted).matches()
                || !hasMeaningfulContent(redacted)) {
            return null;
        }

        int codePoints = redacted.codePointCount(0, redacted.length());
        if (codePoints <= MAX_DISPLAY_NAME_CODE_POINTS) {
            return redacted;
        }
        int endIndex = redacted.offsetByCodePoints(0, MAX_DISPLAY_NAME_CODE_POINTS);
        return redacted.substring(0, endIndex) + "\u2026";
    }

    private static String capInputLength(String raw, int maxChars) {
        if (raw.length() <= maxChars) {
            return raw;
        }
        int end = maxChars;
        if (Character.isHighSurrogate(raw.charAt(end - 1))) {
            end--;
        }
        return raw.substring(0, end);
    }

    /**
     * Normalizes whitespace (including NBSP and fullwidth space) and control characters,
     * removes bidi/format/invalid/invisible characters, strips stray variation selectors
     * and non-emoji ZWJs so obfuscated MAC strings cannot bypass redaction, and preserves
     * legitimate emoji ZWJ sequences.
     */
    private static String cleanRawText(String input) {
        if (input == null || input.isEmpty()) {
            return null;
        }
        int[] buf = new int[input.length()];
        int len = 0;
        for (int i = 0; i < input.length(); ) {
            int cp = input.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == 0x200D) {
                buf[len++] = cp;
                continue;
            }
            if (isWhitespaceOrControl(cp)) {
                buf[len++] = ' ';
                continue;
            }
            if (isDroppedInvisibleOrInvalid(cp)) {
                continue;
            }
            buf[len++] = cp;
        }

        // First drop stray variation selectors (FE0E/FE0F) not tied to an emoji or keycap.
        int[] vsFiltered = new int[len];
        int vsLen = 0;
        for (int i = 0; i < len; i++) {
            int cp = buf[i];
            if (cp == 0xFE0E || cp == 0xFE0F) {
                int prev = vsLen > 0 ? vsFiltered[vsLen - 1] : -1;
                int next = i + 1 < len ? buf[i + 1] : -1;
                boolean keepEmojiVs = prev >= 0 && isEmojiJoinNeighbor(prev);
                boolean keepKeycapVs = cp == 0xFE0F && isKeycapBase(prev) && next == 0x20E3;
                if (!keepEmojiVs && !keepKeycapVs) {
                    continue;
                }
            }
            vsFiltered[vsLen++] = cp;
        }

        // Keep ZWJ (200D) only between emoji sequence participants; collapse/trim spaces.
        StringBuilder sb = new StringBuilder(vsLen);
        boolean prevSpace = true;
        int lastKeptCp = -1;
        for (int i = 0; i < vsLen; i++) {
            int cp = vsFiltered[i];
            if (cp == 0x200D) {
                int next = i + 1 < vsLen ? vsFiltered[i + 1] : -1;
                if (lastKeptCp >= 0 && next >= 0
                        && lastKeptCp != 0x200D && next != 0x200D
                        && isEmojiJoinNeighbor(lastKeptCp) && isEmojiJoinNeighbor(next)) {
                    sb.appendCodePoint(cp);
                    lastKeptCp = cp;
                    prevSpace = false;
                }
                continue;
            }
            if (cp == ' ') {
                if (!prevSpace) {
                    sb.append(' ');
                    lastKeptCp = ' ';
                    prevSpace = true;
                }
                continue;
            }
            sb.appendCodePoint(cp);
            lastKeptCp = cp;
            prevSpace = false;
        }

        int end = sb.length();
        while (end > 0 && sb.charAt(end - 1) == ' ') {
            end--;
        }
        return end == 0 ? null : sb.substring(0, end);
    }

    private static boolean isWhitespaceOrControl(int cp) {
        return Character.isWhitespace(cp)
                || Character.isSpaceChar(cp)
                || Character.isISOControl(cp)
                || cp == 0x2028
                || cp == 0x2029;
    }

    private static boolean isDroppedInvisibleOrInvalid(int cp) {
        int type = Character.getType(cp);
        if (type == Character.FORMAT
                || type == Character.UNASSIGNED
                || type == Character.SURROGATE
                || type == Character.PRIVATE_USE) {
            return true;
        }
        return cp == 0x034F
                || cp == 0x115F
                || cp == 0x1160
                || cp == 0x17B4
                || cp == 0x17B5
                || cp == 0x180E
                || cp == 0x2800
                || cp == 0x3164
                || cp == 0xFFA0;
    }

    private static boolean isEmojiJoinNeighbor(int cp) {
        if (cp == 0xFE0F || cp == 0x20E3
                || cp == 0x203C || cp == 0x2049 || cp == 0x2122 || cp == 0x2139
                || cp == 0x25AA || cp == 0x25AB || cp == 0x25B6 || cp == 0x25C0
                || cp == 0x3030 || cp == 0x303D || cp == 0x3297 || cp == 0x3299) {
            return true;
        }
        return (cp >= 0x2194 && cp <= 0x21AA)
                || (cp >= 0x2300 && cp <= 0x23FF)
                || (cp >= 0x25FB && cp <= 0x25FE)
                || (cp >= 0x2600 && cp <= 0x27BF)
                || (cp >= 0x2B00 && cp <= 0x2BFF)
                || (cp >= 0x1F000 && cp <= 0x1FAFF)
                || (cp >= 0xE0020 && cp <= 0xE007F);
    }

    private static boolean isKeycapBase(int cp) {
        return (cp >= '0' && cp <= '9') || cp == '#' || cp == '*';
    }

    /**
     * Detects strings representing only a 6-byte Bluetooth MAC address
     * (colon/hyphen/underscore/space/dot separated, Cisco XXXX.XXXX.XXXX, or bare 12 hex).
     */
    public static boolean isMacOnlyString(String value) {
        if (value == null) {
            return false;
        }
        String cleaned = cleanRawText(capInputLength(value, MAX_INPUT_CHARS));
        return cleaned != null && MAC_ONLY_PATTERN.matcher(cleaned).matches();
    }

    private static String removeEmptyWrappers(String s) {
        String current = s;
        String prev;
        do {
            prev = current;
            current = EMPTY_WRAPPER_PATTERN.matcher(current).replaceAll(" ");
        } while (!current.equals(prev));
        return current;
    }

    private static boolean hasMeaningfulContent(String s) {
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isLetterOrDigit(cp) || Character.getType(cp) == Character.OTHER_SYMBOL) {
                return true;
            }
        }
        return false;
    }

    // -------------------------------------------------------------------------
    // Pure selection / pagination math for TV D-pad navigation
    // -------------------------------------------------------------------------

    public static int moveSelection(int currentIndex, int delta, int itemCount) {
        if (itemCount <= 0) {
            return -1;
        }
        int base = currentIndex < 0 ? 0 : currentIndex;
        int next = base + delta;
        if (next < 0) {
            return 0;
        }
        if (next >= itemCount) {
            return itemCount - 1;
        }
        return next;
    }

    public static int totalPages(int itemCount, int pageSize) {
        if (itemCount <= 0 || pageSize <= 0) {
            return 1;
        }
        return (itemCount + pageSize - 1) / pageSize;
    }

    public static int pageOf(int selectedIndex, int pageSize) {
        if (selectedIndex < 0 || pageSize <= 0) {
            return 0;
        }
        return selectedIndex / pageSize;
    }

    public static PageWindow computeWindow(int selectedIndex, int itemCount, int pageSize) {
        int safeSize = Math.max(1, pageSize);
        if (itemCount <= 0) {
            return new PageWindow(0, 0, -1, 0, 1, 0);
        }
        int clamped = Math.max(0, Math.min(selectedIndex, itemCount - 1));
        int pages = totalPages(itemCount, safeSize);
        int page = pageOf(clamped, safeSize);
        int start = page * safeSize;
        int end = Math.min(itemCount, start + safeSize);
        return new PageWindow(start, end, clamped - start, page, pages, itemCount);
    }
}
