package com.tamako.mizutama.tv.core;

import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Matches Bluetooth SIG standard HID Service UUID (0x1812) across 16-bit,
 * 32-bit, and 128-bit representations.
 */
public final class HidUuidMatcher {
    public static final String HID_SERVICE_UUID_128 = "00001812-0000-1000-8000-00805f9b34fb";
    public static final String HID_SERVICE_UUID_16 = "1812";
    public static final int HID_SERVICE_SHORT = 0x1812;

    private static final String BASE_SUFFIX = "00001000800000805f9b34fb";

    private HidUuidMatcher() {
    }

    public static boolean isHidUuid(UUID uuid) {
        if (uuid == null) {
            return false;
        }
        return isHidUuidString(uuid.toString());
    }

    public static boolean isHidUuidString(String raw) {
        if (raw == null) {
            return false;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (normalized.startsWith("0x")) {
            normalized = normalized.substring(2);
        }
        normalized = normalized.replace("-", "");
        if (normalized.equals("1812") || normalized.equals("00001812")) {
            return true;
        }
        return normalized.equals("00001812" + BASE_SUFFIX);
    }

    public static boolean containsHidUuid(List<String> uuidStrings) {
        if (uuidStrings == null) {
            return false;
        }
        for (String s : uuidStrings) {
            if (isHidUuidString(s)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Parses raw BLE advertisement bytes to detect 16-bit (AD types 0x02/0x03)
     * and 128-bit (AD types 0x06/0x07) HID service UUIDs even when ScanRecord
     * omits them in getServiceUuids().
     */
    public static boolean scanRecordBytesContainHid(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return false;
        }
        int i = 0;
        while (i < bytes.length) {
            int length = bytes[i] & 0xFF;
            if (length == 0) {
                break;
            }
            int dataStart = i + 2;
            int fieldEnd = i + 1 + length;
            if (fieldEnd > bytes.length || i + 1 >= bytes.length) {
                break;
            }
            int adType = bytes[i + 1] & 0xFF;
            if (adType == 0x02 || adType == 0x03) {
                for (int p = dataStart; p + 1 < fieldEnd; p += 2) {
                    int uuid16 = (bytes[p] & 0xFF) | ((bytes[p + 1] & 0xFF) << 8);
                    if (uuid16 == HID_SERVICE_SHORT) {
                        return true;
                    }
                }
            } else if (adType == 0x04 || adType == 0x05) {
                for (int p = dataStart; p + 3 < fieldEnd; p += 4) {
                    int uuid32 = (bytes[p] & 0xFF)
                            | ((bytes[p + 1] & 0xFF) << 8)
                            | ((bytes[p + 2] & 0xFF) << 16)
                            | ((bytes[p + 3] & 0xFF) << 24);
                    if (uuid32 == HID_SERVICE_SHORT) {
                        return true;
                    }
                }
            } else if (adType == 0x06 || adType == 0x07) {
                for (int p = dataStart; p + 15 < fieldEnd; p += 16) {
                    if (matchesHid128LittleEndian(bytes, p)) {
                        return true;
                    }
                }
            }
            i = fieldEnd;
        }
        return false;
    }

    /**
     * Parsed BLE local name with whether it came from Complete Local Name (0x09).
     */
    public static final class ParsedLocalName {
        public final String name;
        public final boolean complete;

        public ParsedLocalName(String name, boolean complete) {
            this.name = name;
            this.complete = complete;
        }
    }

    /**
     * Parses raw BLE advertisement bytes to extract Complete (0x09) or
     * Shortened (0x08) Local Name. Prefers Complete over Shortened.
     */
    public static String parseLocalName(byte[] bytes) {
        ParsedLocalName info = parseLocalNameInfo(bytes);
        return info != null ? info.name : null;
    }

    /**
     * Parses raw BLE advertisement bytes returning both name and completeness flag.
     * Prefers Complete Local Name (0x09) over Shortened Local Name (0x08).
     */
    public static ParsedLocalName parseLocalNameInfo(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return null;
        }
        String shortened = null;
        int i = 0;
        while (i < bytes.length) {
            int length = bytes[i] & 0xFF;
            if (length == 0) {
                break;
            }
            int dataStart = i + 2;
            int fieldEnd = i + 1 + length;
            if (fieldEnd > bytes.length || i + 1 >= bytes.length) {
                break;
            }
            int adType = bytes[i + 1] & 0xFF;
            if (adType == 0x09 || adType == 0x08) {
                int nameLen = fieldEnd - dataStart;
                if (nameLen > 0) {
                    String name = new String(bytes, dataStart, nameLen, java.nio.charset.StandardCharsets.UTF_8).trim();
                    if (!name.isEmpty()) {
                        if (adType == 0x09) {
                            return new ParsedLocalName(name, true);
                        }
                        if (shortened == null || name.length() > shortened.length()) {
                            shortened = name;
                        }
                    }
                }
            }
            i = fieldEnd;
        }
        return shortened != null ? new ParsedLocalName(shortened, false) : null;
    }

    private static boolean matchesHid128LittleEndian(byte[] bytes, int offset) {
        // Canonical 00001812-0000-1000-8000-00805f9b34fb reversed for BLE AD little-endian order
        final int[] expected = {
                0xfb, 0x34, 0x9b, 0x5f,
                0x80, 0x00, 0x00, 0x80,
                0x00, 0x10, 0x00, 0x00,
                0x12, 0x18, 0x00, 0x00
        };
        for (int k = 0; k < 16; k++) {
            if ((bytes[offset + k] & 0xFF) != expected[k]) {
                return false;
            }
        }
        return true;
    }
}
