package com.tamako.mizutama.tv.core;

import com.tamako.mizutama.tv.core.BondedDevices.AssistStatus;
import com.tamako.mizutama.tv.core.BondedDevices.BleConnectionState;
import com.tamako.mizutama.tv.core.BondedDevices.Entry;
import com.tamako.mizutama.tv.core.BondedDevices.HidInfo;
import com.tamako.mizutama.tv.core.BondedDevices.PageWindow;
import com.tamako.mizutama.tv.core.BondedDevices.RawDevice;
import com.tamako.mizutama.tv.core.BondedDevices.ReadState;
import com.tamako.mizutama.tv.core.BondedDevices.Snapshot;
import com.tamako.mizutama.tv.core.BondedDevices.TransportType;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Pure Java unit tests for BondedDevices using synthetic placeholder data only.
 */
public final class BondedDevicesTest {
    private static final String ADDR_A_SAME_TAIL = "02:00:00:01:A3:14";
    private static final String ADDR_B_SAME_TAIL = "02:00:00:02:A3:14";
    private static final String ADDR_C = "02:00:00:03:B8:27";
    private static final String ADDR_D = "02:00:00:04:C9:38";
    private static final String ADDR_E = "02:00:00:05:DA:49";

    @Test
    public void keepsSameNameAndSameTailWhenFullAddressesDiffer() {
        List<RawDevice> raw = Arrays.asList(
                new RawDevice(ADDR_A_SAME_TAIL, "Sample A", null, BondedDevices.DEVICE_TYPE_LE, Collections.singletonList("1812")),
                new RawDevice(ADDR_B_SAME_TAIL, "Sample A", null, BondedDevices.DEVICE_TYPE_LE, Collections.singletonList("1812"))
        );

        Snapshot snap = BondedDevices.buildSnapshot(
                ReadState.OK,
                raw,
                true,
                ADDR_B_SAME_TAIL.toLowerCase(),
                Collections.singleton(ADDR_B_SAME_TAIL)
        );

        assertEquals(ReadState.OK, snap.getState());
        assertEquals(2, snap.getEntries().size());

        Entry first = snap.getEntries().get(0);
        Entry second = snap.getEntries().get(1);

        assertEquals("A314", first.getShortId());
        assertEquals(AssistStatus.TARGET, first.getAssistStatus());
        assertEquals(BleConnectionState.CONNECTED, first.getBleConnection());

        assertEquals("A314", second.getShortId());
        assertEquals(AssistStatus.NOT_TARGET, second.getAssistStatus());
        assertEquals(BleConnectionState.NOT_CONFIRMED, second.getBleConnection());
    }

    @Test
    public void keepsSecondUnnamedEntryWithoutMerging() {
        List<RawDevice> raw = Arrays.asList(
                new RawDevice(ADDR_C, null, null, BondedDevices.DEVICE_TYPE_UNKNOWN, null),
                new RawDevice(ADDR_D, "   ", "\t\n", BondedDevices.DEVICE_TYPE_UNKNOWN, null)
        );

        Snapshot snap = BondedDevices.buildSnapshot(
                ReadState.OK,
                raw,
                false,
                null,
                Collections.emptySet()
        );

        assertEquals(2, snap.getEntries().size());
        assertTrue(snap.getEntries().get(0).isUnnamed());
        assertTrue(snap.getEntries().get(1).isUnnamed());
        assertEquals("B827", snap.getEntries().get(0).getShortId());
        assertEquals("C938", snap.getEntries().get(1).getShortId());
    }

    @Test
    public void unnamedAndOtherRowsDistinguishConnectedAndAssistTarget() {
        List<RawDevice> raw = Arrays.asList(
                new RawDevice(ADDR_A_SAME_TAIL, "Named One", null, BondedDevices.DEVICE_TYPE_LE, null),
                new RawDevice(ADDR_B_SAME_TAIL, null, null, BondedDevices.DEVICE_TYPE_DUAL, null),
                new RawDevice(ADDR_C, "Classic Unit", null, BondedDevices.DEVICE_TYPE_CLASSIC, Collections.singletonList("1124"))
        );

        Set<String> connected = new HashSet<>(Arrays.asList(ADDR_A_SAME_TAIL, ADDR_C));
        Snapshot snap = BondedDevices.buildSnapshot(
                ReadState.OK,
                raw,
                true,
                ADDR_B_SAME_TAIL,
                connected
        );

        assertEquals(3, snap.getEntries().size());

        // Assist target (unnamed) comes first.
        Entry e0 = snap.getEntries().get(0);
        assertTrue(e0.isUnnamed());
        assertEquals("A314", e0.getShortId());
        assertEquals(AssistStatus.TARGET, e0.getAssistStatus());
        assertEquals(BleConnectionState.NOT_CONFIRMED, e0.getBleConnection());
        assertEquals(TransportType.DUAL, e0.getTransport());

        // Classic device with 0x1124 HID info comes next; BLE state must be N/A, never CONNECTED.
        Entry e1 = snap.getEntries().get(1);
        assertEquals("Classic Unit", e1.getDisplayName());
        assertEquals(TransportType.CLASSIC, e1.getTransport());
        assertEquals(BleConnectionState.NOT_APPLICABLE, e1.getBleConnection());
        assertEquals(HidInfo.PRESENT, e1.getHidInfo());
        assertEquals(AssistStatus.NOT_TARGET, e1.getAssistStatus());

        // Named LE connected device.
        Entry e2 = snap.getEntries().get(2);
        assertEquals("Named One", e2.getDisplayName());
        assertEquals(BleConnectionState.CONNECTED, e2.getBleConnection());
        assertEquals(AssistStatus.NOT_TARGET, e2.getAssistStatus());
    }

    @Test
    public void assistOffDiffersFromNotTargetEvenWhenAddressMatches() {
        List<RawDevice> raw = Collections.singletonList(
                new RawDevice(ADDR_A_SAME_TAIL, "Sample", null, BondedDevices.DEVICE_TYPE_LE, null)
        );

        Snapshot offSnap = BondedDevices.buildSnapshot(
                ReadState.OK,
                raw,
                false,
                ADDR_A_SAME_TAIL,
                Collections.emptySet()
        );
        assertEquals(AssistStatus.ASSIST_OFF, offSnap.getEntries().get(0).getAssistStatus());

        Snapshot onOtherSnap = BondedDevices.buildSnapshot(
                ReadState.OK,
                raw,
                true,
                ADDR_C,
                Collections.emptySet()
        );
        assertEquals(AssistStatus.NOT_TARGET, onOtherSnap.getEntries().get(0).getAssistStatus());
    }

    @Test
    public void handlesEmptyAndNonOkStatesWithoutFakeEntries() {
        Snapshot empty = BondedDevices.buildSnapshot(
                ReadState.OK,
                Collections.emptyList(),
                false,
                null,
                Collections.emptySet()
        );
        assertEquals(ReadState.OK, empty.getState());
        assertTrue(empty.isEmpty());

        for (ReadState state : Arrays.asList(
                ReadState.UNSUPPORTED,
                ReadState.MISSING_PERMISSION,
                ReadState.BLUETOOTH_OFF,
                ReadState.READ_FAILED
        )) {
            Snapshot s = BondedDevices.buildSnapshot(
                    state,
                    Collections.singletonList(new RawDevice(ADDR_A_SAME_TAIL, "Should Not Appear", null, 2, null)),
                    true,
                    ADDR_A_SAME_TAIL,
                    Collections.singleton(ADDR_A_SAME_TAIL)
            );
            assertEquals(state, s.getState());
            assertTrue(s.isEmpty());
        }
    }

    @Test
    public void keepsEntryWhenAddressOrFieldsAreMissing() {
        List<RawDevice> raw = Arrays.asList(
                new RawDevice(null, "Only Name", null, 99, null),
                new RawDevice("bad-addr", null, "Alias Fallback", 2, Collections.emptyList()),
                new RawDevice(null, null, null, 0, null)
        );

        Snapshot snap = BondedDevices.buildSnapshot(
                ReadState.OK,
                raw,
                true,
                "bad-addr",
                Collections.singleton("bad-addr")
        );

        assertEquals(3, snap.getEntries().size());
        for (Entry entry : snap.getEntries()) {
            assertNull(entry.getShortId());
            assertEquals(AssistStatus.UNCONFIRMED, entry.getAssistStatus());
            assertEquals(BleConnectionState.NOT_CONFIRMED, entry.getBleConnection());
        }
        assertEquals("Alias Fallback", snap.getEntries().get(0).getDisplayName());
        assertEquals("Only Name", snap.getEntries().get(1).getDisplayName());
        assertEquals(TransportType.UNKNOWN, snap.getEntries().get(1).getTransport());
        assertTrue(snap.getEntries().get(2).isUnnamed());
    }

    @Test
    public void assistEnabledMarksUnconfirmedWhenEitherAddressIsMissingOrInvalid() {
        List<RawDevice> raw = Arrays.asList(
                new RawDevice(ADDR_A_SAME_TAIL, "Valid Entry", null, BondedDevices.DEVICE_TYPE_LE, null),
                new RawDevice(null, "Missing Addr", null, BondedDevices.DEVICE_TYPE_LE, null),
                new RawDevice("bad-addr", "Invalid Addr", null, BondedDevices.DEVICE_TYPE_LE, null)
        );

        // Missing target address: every device must be UNCONFIRMED, never NOT_TARGET or TARGET.
        Snapshot missingTarget = BondedDevices.buildSnapshot(
                ReadState.OK,
                raw,
                true,
                null,
                Collections.emptySet()
        );
        for (Entry entry : missingTarget.getEntries()) {
            assertEquals(AssistStatus.UNCONFIRMED, entry.getAssistStatus());
        }

        // Invalid target address: every device must be UNCONFIRMED.
        Snapshot badTarget = BondedDevices.buildSnapshot(
                ReadState.OK,
                raw,
                true,
                "02-00-00-01-A3-14",
                Collections.emptySet()
        );
        for (Entry entry : badTarget.getEntries()) {
            assertEquals(AssistStatus.UNCONFIRMED, entry.getAssistStatus());
        }

        // Valid target address: valid matching is TARGET, valid non-matching is NOT_TARGET,
        // missing/invalid device address is UNCONFIRMED.
        Snapshot validTarget = BondedDevices.buildSnapshot(
                ReadState.OK,
                raw,
                true,
                ADDR_C,
                Collections.emptySet()
        );
        for (Entry entry : validTarget.getEntries()) {
            if ("Valid Entry".equals(entry.getDisplayName())) {
                assertEquals(AssistStatus.NOT_TARGET, entry.getAssistStatus());
            } else {
                assertEquals(AssistStatus.UNCONFIRMED, entry.getAssistStatus());
            }
        }
    }

    @Test
    public void detectsBothHidUuidsAndRejectsUnrelatedUuids() {
        assertTrue(BondedDevices.containsAnyHidUuid(
                Collections.singletonList("00001812-0000-1000-8000-00805f9b34fb")));
        assertTrue(BondedDevices.containsAnyHidUuid(
                Collections.singletonList("0x1812")));
        assertTrue(BondedDevices.containsAnyHidUuid(
                Collections.singletonList("00001124-0000-1000-8000-00805f9b34fb")));
        assertTrue(BondedDevices.containsAnyHidUuid(
                Collections.singletonList("1124")));

        assertFalse(BondedDevices.containsAnyHidUuid(Arrays.asList(
                null,
                "",
                "0000180f-0000-1000-8000-00805f9b34fb",
                "0000110b-0000-1000-8000-00805f9b34fb",
                "00001813-0000-1000-8000-00805f9b34fb"
        )));
    }

    @Test
    public void sanitizesMacNamesControlCharsBidiAndLongNames() {
        // MAC-only name falls back to alias; MAC-only alias becomes unnamed.
        assertEquals("Unit Alias", BondedDevices.sanitizeDisplayName(ADDR_A_SAME_TAIL, "Unit Alias", ADDR_A_SAME_TAIL));
        assertNull(BondedDevices.sanitizeDisplayName("02-00-00-01-a3-14", "02000001A314", ADDR_A_SAME_TAIL));

        // Embedded full address is stripped without losing the readable name.
        String stripped = BondedDevices.sanitizeDisplayName("Pad (" + ADDR_A_SAME_TAIL + ")", null, ADDR_A_SAME_TAIL);
        assertEquals("Pad", stripped);
        assertFalse(stripped.contains("A3:14"));

        String bareStripped = BondedDevices.sanitizeDisplayName("Pad 02000001a314", null, ADDR_A_SAME_TAIL);
        assertEquals("Pad", bareStripped);

        // Regression cases: hex char directly before/after MAC, space/dot/underscore/Cisco formats,
        // another device's bare 12-hex, ZWJ-obfuscated MAC, NBSP/fullwidth spaces, empty wrappers & junk.
        assertEquals("Mizutama", BondedDevices.sanitizeDisplayName("Mizutama02:00:00:01:A3:14", null, ADDR_A_SAME_TAIL));
        assertEquals("Mizutama", BondedDevices.sanitizeDisplayName("Mizutama02000001A314", null, ADDR_A_SAME_TAIL));
        assertEquals("Mizutama", BondedDevices.sanitizeDisplayName("Mizutama0200.0001.A314", null, ADDR_A_SAME_TAIL));
        assertEquals("Pad", BondedDevices.sanitizeDisplayName("Pad (02 00 00 01 a3 14)", null, ADDR_A_SAME_TAIL));
        assertEquals("Pad", BondedDevices.sanitizeDisplayName("Pad (02.00.00.01.a3.14)", null, ADDR_A_SAME_TAIL));
        assertEquals("Pad", BondedDevices.sanitizeDisplayName("Pad [02_00_00_01_a3_14]", null, ADDR_A_SAME_TAIL));
        assertEquals("Pad", BondedDevices.sanitizeDisplayName("Pad （0200.0001.a314）", null, ADDR_A_SAME_TAIL));
        assertEquals("Pad", BondedDevices.sanitizeDisplayName("Pad ((02-00-00-01-a3-14))", null, ADDR_A_SAME_TAIL));
        assertEquals("Pad", BondedDevices.sanitizeDisplayName("Pad - 02:00:00:01:A3:14", null, ADDR_A_SAME_TAIL));
        assertEquals("Pad", BondedDevices.sanitizeDisplayName("Pad 02000002B827", null, ADDR_A_SAME_TAIL));
        assertEquals("Pad", BondedDevices.sanitizeDisplayName("Pad 02\u200D00\u200D00\u200D01\u200Da3\u200D14", null, ADDR_A_SAME_TAIL));
        assertEquals("Pad", BondedDevices.sanitizeDisplayName("Pad 02\u200D:00:00:01:A3:14", null, ADDR_A_SAME_TAIL));
        assertEquals("Pad", BondedDevices.sanitizeDisplayName("Pad\u00A0(02\u00A000\u00A000\u00A001\u00A0a3\u00A014)", null, ADDR_A_SAME_TAIL));
        assertEquals("Pad", BondedDevices.sanitizeDisplayName("Pad\u3000（　）", null, ADDR_A_SAME_TAIL));

        String afterHex = BondedDevices.sanitizeDisplayName("02:00:00:01:A3:14abc", null, ADDR_A_SAME_TAIL);
        assertEquals("abc", afterHex);
        String surroundedSep = BondedDevices.sanitizeDisplayName("a02:00:00:01:A3:14b", null, ADDR_A_SAME_TAIL);
        assertNotNull(surroundedSep);
        assertFalse(surroundedSep.toUpperCase().contains("A3:14"));
        assertNull(BondedDevices.sanitizeDisplayName("02000002B827abc", null, ADDR_A_SAME_TAIL));
        assertNull(BondedDevices.sanitizeDisplayName("a02000002B827b", null, ADDR_A_SAME_TAIL));
        String otherHexPrefix = BondedDevices.sanitizeDisplayName("Mizutama02000002B827", null, ADDR_A_SAME_TAIL);
        assertNotNull(otherHexPrefix);
        assertFalse(otherHexPrefix.toUpperCase().contains("B827"));
        assertFalse(otherHexPrefix.toUpperCase().contains("0200"));

        // ZWJ-only/obfuscated MAC and junk/whitespace-only names become unnamed or fall back to alias.
        assertNull(BondedDevices.sanitizeDisplayName("02\u200D:00:00:01:A3:14", null, ADDR_A_SAME_TAIL));
        assertNull(BondedDevices.sanitizeDisplayName("0\uFE0F2:00:00:01:A3:14", null, ADDR_A_SAME_TAIL));
        assertNull(BondedDevices.sanitizeDisplayName("() [] （） ---", null, ADDR_A_SAME_TAIL));
        assertNull(BondedDevices.sanitizeDisplayName("\u00A0\u3000\u200B\u202E\u200D", null, ADDR_A_SAME_TAIL));
        assertEquals("Alias Fallback", BondedDevices.sanitizeDisplayName("0200.0001.A314", "Alias Fallback", ADDR_A_SAME_TAIL));
        assertTrue(BondedDevices.isMacOnlyString("0200.0001.a314"));
        assertTrue(BondedDevices.isMacOnlyString("02\u00A000\u00A000\u00A001\u00A0A3\u00A014"));
        assertTrue(BondedDevices.isMacOnlyString("02.00.00.01.A3.14"));
        assertTrue(BondedDevices.isMacOnlyString("02\u200D:00:00:01:A3:14"));

        // Legitimate emoji ZWJ sequences are preserved while embedded MAC is removed.
        String familyEmoji = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67";
        assertEquals("Pad " + familyEmoji,
                BondedDevices.sanitizeDisplayName("Pad " + familyEmoji + " 02:00:00:01:A3:14", null, ADDR_A_SAME_TAIL));
        String techEmoji = "\uD83D\uDC69\u200D\uD83D\uDCBB";
        assertEquals("Pad " + techEmoji,
                BondedDevices.sanitizeDisplayName("Pad " + techEmoji + " 02\u200D00\u200D00\u200D01\u200DA3\u200D14", null, ADDR_A_SAME_TAIL));

        // Control and bidi override/isolate characters are removed.
        String clean = BondedDevices.sanitizeDisplayName("\u202E\u0007Sample\u2066\nName\u200B\u001B", null, ADDR_C);
        assertEquals("Sample Name", clean);

        // Blank/control-only returns null (unnamed).
        assertNull(BondedDevices.sanitizeDisplayName("\u202E\u0000 \t\n", "\u200E\uFEFF", ADDR_C));

        // 60 consecutive hex characters match the 12+ hex redaction rule and become unnamed.
        StringBuilder hexLong = new StringBuilder();
        for (int i = 0; i < 60; i++) {
            hexLong.append("A");
        }
        assertNull(BondedDevices.sanitizeDisplayName(hexLong.toString(), null, ADDR_D));

        // Extremely long non-hex name is safely truncated at a code-point boundary.
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 60; i++) {
            sb.append("Z");
        }
        String truncated = BondedDevices.sanitizeDisplayName(sb.toString(), null, ADDR_D);
        assertNotNull(truncated);
        assertEquals(BondedDevices.MAX_DISPLAY_NAME_CODE_POINTS + 1, truncated.codePointCount(0, truncated.length()));
        assertTrue(truncated.endsWith("\u2026"));

        // Emoji surrogate pair boundary must not corrupt UTF-16.
        StringBuilder emojis = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            emojis.append("\uD83D\uDD35");
        }
        String truncatedEmoji = BondedDevices.sanitizeDisplayName(emojis.toString(), null, ADDR_E);
        assertNotNull(truncatedEmoji);
        assertEquals(BondedDevices.MAX_DISPLAY_NAME_CODE_POINTS + 1,
                truncatedEmoji.codePointCount(0, truncatedEmoji.length()));

        // Entry.toString() must never leak device name or full address.
        Snapshot snap = BondedDevices.buildSnapshot(
                ReadState.OK,
                Collections.singletonList(new RawDevice(ADDR_A_SAME_TAIL, "PrivateLabel", null, 2, null)),
                true,
                ADDR_A_SAME_TAIL,
                Collections.singleton(ADDR_A_SAME_TAIL)
        );
        String repr = snap.getEntries().get(0).toString();
        assertFalse(repr.contains("PrivateLabel"));
        assertFalse(repr.contains(ADDR_A_SAME_TAIL));
        assertFalse(repr.contains("A314"));
    }

    @Test
    public void paginationAndSelectionNavigationCoverAllEntries() {
        assertEquals(-1, BondedDevices.moveSelection(0, 1, 0));
        assertEquals(0, BondedDevices.moveSelection(0, -1, 5));
        assertEquals(2, BondedDevices.moveSelection(1, 1, 5));
        assertEquals(3, BondedDevices.moveSelection(2, 1, 5));
        assertEquals(4, BondedDevices.moveSelection(4, 1, 5));
        assertEquals(2, BondedDevices.moveSelection(3, -1, 5));

        PageWindow p0 = BondedDevices.computeWindow(2, 5, BondedDevices.VISIBLE_ROWS);
        assertEquals(0, p0.pageIndex);
        assertEquals(2, p0.totalPages);
        assertEquals(0, p0.startIndex);
        assertEquals(3, p0.endIndexExclusive);
        assertEquals(2, p0.selectedSlot);

        PageWindow p1 = BondedDevices.computeWindow(3, 5, BondedDevices.VISIBLE_ROWS);
        assertEquals(1, p1.pageIndex);
        assertEquals(2, p1.totalPages);
        assertEquals(3, p1.startIndex);
        assertEquals(5, p1.endIndexExclusive);
        assertEquals(0, p1.selectedSlot);

        PageWindow empty = BondedDevices.computeWindow(0, 0, BondedDevices.VISIBLE_ROWS);
        assertEquals(0, empty.totalCount);
        assertEquals(-1, empty.selectedSlot);
        assertEquals(1, empty.totalPages);
    }
}
