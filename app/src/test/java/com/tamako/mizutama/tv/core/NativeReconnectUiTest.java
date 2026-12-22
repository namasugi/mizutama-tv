package com.tamako.mizutama.tv.core;

import com.tamako.mizutama.tv.core.KeyCheckTracker.InputDeviceInfo;
import com.tamako.mizutama.tv.core.KeyCheckTracker.InputEventSample;
import com.tamako.mizutama.tv.core.KeyCheckTracker.KeyCheckResult;
import com.tamako.mizutama.tv.core.KeyCheckTracker.MatchResult;
import com.tamako.mizutama.tv.core.KeyCheckTracker.MatchState;
import com.tamako.mizutama.tv.core.NativeReconnectState.Availability;
import com.tamako.mizutama.tv.core.NativeReconnectState.DeviceType;
import com.tamako.mizutama.tv.core.NativeReconnectState.DisableReason;
import com.tamako.mizutama.tv.core.NativeReconnectState.LastResult;
import com.tamako.mizutama.tv.core.NativeReconnectState.PairedDeviceInfo;
import com.tamako.mizutama.tv.core.NativeReconnectState.Status;
import com.tamako.mizutama.tv.core.NativeReconnectState.TriggerSource;
import com.tamako.mizutama.tv.core.NativeReconnectUiHelper.ReconnectIssueReason;
import com.tamako.mizutama.tv.core.NativeReconnectUiHelper.StatusNotice;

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

public class NativeReconnectUiTest {

    private static Status statusOf(
            Availability availability,
            boolean enabled,
            boolean scanActive,
            boolean attemptInProgress,
            String targetAddress,
            LastResult lastResult,
            DisableReason disableReason
    ) {
        return new Status(
                availability,
                enabled,
                scanActive,
                enabled && !scanActive,
                attemptInProgress,
                targetAddress,
                1L,
                lastResult,
                TriggerSource.NONE,
                0,
                disableReason,
                true
        );
    }

    @Test
    public void formatsDisplayNamesSafelyAndTruncatesByCodePoint() {
        assertEquals("Unnamed", NativeReconnectUiHelper.formatDisplayName(null, "Unnamed", 12));
        assertEquals("Unnamed", NativeReconnectUiHelper.formatDisplayName(" \n\t\r ", "Unnamed", 12));
        assertEquals("Mizutama Remote",
                NativeReconnectUiHelper.formatDisplayName("  Mizutama\n\r\t\u202ERemote  ", "Unnamed", 24));
        assertEquals("123456789012\u2026",
                NativeReconnectUiHelper.formatDisplayName("123456789012345", "Unnamed", 12));
        assertEquals("A1B2", NativeReconnectUiHelper.formatShortId("aa:bb:cc:dd:a1:b2"));
        assertEquals("----", NativeReconnectUiHelper.formatShortId(null));
    }

    @Test
    public void sortsDeterministicallyAndKeepsAddressIdentityWithDuplicateNames() {
        PairedDeviceInfo devB = new PairedDeviceInfo("11:22:33:44:55:BB", "Mizutama", DeviceType.LE);
        PairedDeviceInfo devA = new PairedDeviceInfo("11:22:33:44:55:AA", "Mizutama", DeviceType.DUAL);
        PairedDeviceInfo other = new PairedDeviceInfo("11:22:33:44:55:CC", "Keyboard", DeviceType.LE);
        PairedDeviceInfo unnamed = new PairedDeviceInfo("11:22:33:44:55:00", null, DeviceType.LE);

        List<PairedDeviceInfo> sorted1 = NativeReconnectUiHelper.sortEligibleDevices(
                Arrays.asList(unnamed, other, devB, devA)
        );
        List<PairedDeviceInfo> sorted2 = NativeReconnectUiHelper.sortEligibleDevices(
                Arrays.asList(devA, unnamed, devB, other)
        );

        assertEquals(sorted1.size(), sorted2.size());
        for (int i = 0; i < sorted1.size(); i++) {
            assertEquals(sorted1.get(i).getAddress(), sorted2.get(i).getAddress());
        }
        assertEquals("11:22:33:44:55:AA", sorted1.get(0).getAddress());
        assertEquals("11:22:33:44:55:BB", sorted1.get(1).getAddress());
        assertEquals("11:22:33:44:55:CC", sorted1.get(2).getAddress());
        assertEquals("11:22:33:44:55:00", sorted1.get(3).getAddress());

        // Selection strictly matches normalized address, never falls back when target vanishes.
        PairedDeviceInfo resolved = NativeReconnectUiHelper.findDeviceByAddress(sorted1, "11:22:33:44:55:bb");
        assertNotNull(resolved);
        assertEquals("11:22:33:44:55:BB", resolved.getAddress());
        assertNull(NativeReconnectUiHelper.findDeviceByAddress(sorted1, "11:22:33:44:55:FF"));
    }

    @Test
    public void paginatesAllDevicesWhenExceedingPageSize() {
        assertEquals(1, NativeReconnectUiHelper.totalPages(0, 3));
        assertEquals(1, NativeReconnectUiHelper.totalPages(3, 3));
        assertEquals(2, NativeReconnectUiHelper.totalPages(4, 3));
        assertEquals(3, NativeReconnectUiHelper.totalPages(7, 3));

        assertEquals(0, NativeReconnectUiHelper.clampPageIndex(-2, 7, 3));
        assertEquals(1, NativeReconnectUiHelper.clampPageIndex(1, 7, 3));
        assertEquals(2, NativeReconnectUiHelper.clampPageIndex(9, 7, 3));
    }

    @Test
    public void enforcesExplicitEnableGuardsAndVanishedTargetRejection() {
        PairedDeviceInfo target = new PairedDeviceInfo("AA:BB:CC:DD:EE:11", "Mizutama", DeviceType.LE);
        List<PairedDeviceInfo> list = Collections.singletonList(target);

        Status available = statusOf(Availability.AVAILABLE, false, false, false, null, LastResult.IDLE, DisableReason.NONE);
        Status scannerDown = statusOf(Availability.SCANNER_UNAVAILABLE, false, false, false, null, LastResult.IDLE, DisableReason.NONE);
        Status btOff = statusOf(Availability.BLUETOOTH_OFF, false, false, false, null, LastResult.IDLE, DisableReason.NONE);
        Status noPerm = statusOf(Availability.MISSING_PERMISSION, false, false, false, null, LastResult.IDLE, DisableReason.NONE);
        Status noBle = statusOf(Availability.NO_BLE_FEATURE, false, false, false, null, LastResult.IDLE, DisableReason.NONE);
        Status oldOs = statusOf(Availability.UNSUPPORTED_OS, false, false, false, null, LastResult.IDLE, DisableReason.NONE);

        assertFalse(NativeReconnectUiHelper.canEnable(null, list, target.getAddress()));
        assertFalse(NativeReconnectUiHelper.canEnable(oldOs, list, target.getAddress()));
        assertFalse(NativeReconnectUiHelper.canEnable(noBle, list, target.getAddress()));
        assertFalse(NativeReconnectUiHelper.canEnable(btOff, list, target.getAddress()));
        assertFalse(NativeReconnectUiHelper.canEnable(noPerm, list, target.getAddress()));
        assertFalse(NativeReconnectUiHelper.canEnable(available, Collections.<PairedDeviceInfo>emptyList(), target.getAddress()));
        assertFalse(NativeReconnectUiHelper.canEnable(available, list, "AA:BB:CC:DD:EE:99"));
        assertFalse(NativeReconnectUiHelper.canEnable(available, list, null));

        assertTrue(NativeReconnectUiHelper.canEnable(available, list, "aa:bb:cc:dd:ee:11"));
        assertTrue(NativeReconnectUiHelper.canEnable(scannerDown, list, "AA:BB:CC:DD:EE:11"));
    }

    @Test
    public void allowsDisableAccessWhenEnabledEvenWithoutPermissionOrBluetooth() {
        Status enabledNoPerm = statusOf(
                Availability.MISSING_PERMISSION, true, false, false, "AA:BB:CC:DD:EE:11",
                LastResult.PERMISSION_DENIED, DisableReason.NONE
        );
        Status enabledBtOff = statusOf(
                Availability.BLUETOOTH_OFF, true, false, false, "AA:BB:CC:DD:EE:11",
                LastResult.MONITORING, DisableReason.NONE
        );
        Status disabled = statusOf(
                Availability.AVAILABLE, false, false, false, null,
                LastResult.IDLE, DisableReason.USER_DISABLED
        );

        assertTrue(NativeReconnectUiHelper.shouldAllowDirectManageWhenEnabled(enabledNoPerm));
        assertTrue(NativeReconnectUiHelper.shouldAllowDirectManageWhenEnabled(enabledBtOff));
        assertFalse(NativeReconnectUiHelper.shouldAllowDirectManageWhenEnabled(disabled));
    }

    @Test
    public void classifiesStatusesHonestlyWithoutClaimingHidIsInputComplete() {
        assertEquals(StatusNotice.UNSUPPORTED_OS, NativeReconnectUiHelper.classifyStatusNotice(
                statusOf(Availability.UNSUPPORTED_OS, false, false, false, null, LastResult.IDLE, DisableReason.NONE)));
        assertEquals(StatusNotice.NO_BLE_FEATURE, NativeReconnectUiHelper.classifyStatusNotice(
                statusOf(Availability.NO_BLE_FEATURE, true, false, false, "AA:BB:CC:DD:EE:11", LastResult.IDLE, DisableReason.NONE)));
        assertEquals(StatusNotice.MISSING_PERMISSION, NativeReconnectUiHelper.classifyStatusNotice(
                statusOf(Availability.MISSING_PERMISSION, true, false, false, "AA:BB:CC:DD:EE:11", LastResult.PERMISSION_DENIED, DisableReason.NONE)));
        assertEquals(StatusNotice.BLUETOOTH_OFF, NativeReconnectUiHelper.classifyStatusNotice(
                statusOf(Availability.BLUETOOTH_OFF, true, false, false, "AA:BB:CC:DD:EE:11", LastResult.MONITORING, DisableReason.NONE)));
        assertEquals(StatusNotice.TARGET_UNBONDED, NativeReconnectUiHelper.classifyStatusNotice(
                statusOf(Availability.AVAILABLE, false, false, false, null, LastResult.TARGET_UNBONDED, DisableReason.TARGET_UNBONDED)));
        assertEquals(StatusNotice.DISABLED, NativeReconnectUiHelper.classifyStatusNotice(
                statusOf(Availability.AVAILABLE, false, false, false, null, LastResult.IDLE, DisableReason.NONE)));
        // When scanActive is false while enabled, always surface ACL_ONLY honestly even if HID was previously observed.
        assertEquals(StatusNotice.ACL_ONLY, NativeReconnectUiHelper.classifyStatusNotice(
                statusOf(Availability.AVAILABLE, true, false, false, "AA:BB:CC:DD:EE:11", LastResult.HID_SERVICE_FOUND, DisableReason.NONE)));
        assertEquals(StatusNotice.REQUESTING, NativeReconnectUiHelper.classifyStatusNotice(
                statusOf(Availability.AVAILABLE, true, true, true, "AA:BB:CC:DD:EE:11", LastResult.REQUESTING, DisableReason.NONE)));
        assertEquals(StatusNotice.HID_FOUND_NOT_KEY_VERIFIED, NativeReconnectUiHelper.classifyStatusNotice(
                statusOf(Availability.AVAILABLE, true, true, false, "AA:BB:CC:DD:EE:11", LastResult.HID_SERVICE_FOUND, DisableReason.NONE)));
        assertEquals(StatusNotice.PEER_NOT_FOUND, NativeReconnectUiHelper.classifyStatusNotice(
                statusOf(Availability.AVAILABLE, true, true, false, "AA:BB:CC:DD:EE:11", LastResult.PEER_NOT_FOUND, DisableReason.NONE)));
        assertEquals(StatusNotice.CONNECT_FAILED, NativeReconnectUiHelper.classifyStatusNotice(
                statusOf(Availability.AVAILABLE, true, true, false, "AA:BB:CC:DD:EE:11", LastResult.CONNECT_FAILED, DisableReason.NONE)));
        assertEquals(StatusNotice.ACTIVE_SCAN, NativeReconnectUiHelper.classifyStatusNotice(
                statusOf(Availability.AVAILABLE, true, true, false, "AA:BB:CC:DD:EE:11", LastResult.MONITORING, DisableReason.NONE)));
    }

    @Test
    public void keyCheckRequiresUniqueTargetAndBothDirectionsFromSamePhysicalKeyboard() {
        PairedDeviceInfo dev1 = new PairedDeviceInfo("AA:BB:CC:DD:EE:11", "Mizutama", DeviceType.LE);
        PairedDeviceInfo dev2 = new PairedDeviceInfo("AA:BB:CC:DD:EE:22", "mizutama", DeviceType.LE);
        PairedDeviceInfo unnamed = new PairedDeviceInfo("AA:BB:CC:DD:EE:33", null, DeviceType.LE);

        // Duplicate normalized name refuses matching for already-bonded recheck.
        assertNull(NativeReconnectUiHelper.resolveUniqueKeyCheckName(Arrays.asList(dev1, dev2), dev1.getAddress()));
        assertNull(NativeReconnectUiHelper.resolveUniqueKeyCheckName(Collections.singletonList(unnamed), unnamed.getAddress()));

        // Unique name matches only unique external alphabetic keyboard.
        String uniqueName = NativeReconnectUiHelper.resolveUniqueKeyCheckName(
                Arrays.asList(dev1, unnamed), dev1.getAddress());
        assertEquals("Mizutama", uniqueName);

        List<InputDeviceInfo> inputs = Arrays.asList(
                new InputDeviceInfo(1, "TV Remote", false, false, false),
                new InputDeviceInfo(2, "Mizutama", true, true, true),
                new InputDeviceInfo(5, "Mizutama", false, true, true)
        );
        Integer allowedId = KeyCheckTracker.findUniqueMatchingAlphabeticKeyboardId(uniqueName, inputs);
        assertEquals(Integer.valueOf(5), allowedId);

        // Ambiguous input devices return null.
        List<InputDeviceInfo> dupInputs = Arrays.asList(
                new InputDeviceInfo(5, "Mizutama", false, true, true),
                new InputDeviceInfo(6, "MIZUTAMA", false, true, true)
        );
        assertNull(KeyCheckTracker.findUniqueMatchingAlphabeticKeyboardId(uniqueName, dupInputs));

        KeyCheckTracker tracker = new KeyCheckTracker();
        Set<Integer> baseline = new HashSet<>(Arrays.asList(1, 2, 5));
        tracker.captureBaseline(baseline, true, allowedId);

        // Virtual/existing TV remote/repeat keys ignored.
        assertEquals(KeyCheckResult.IGNORED, tracker.onKeyEvent(
                new InputEventSample(1, false, true, true, KeyCheckTracker.ACTION_DOWN, KeyCheckTracker.KEYCODE_DPAD_LEFT, 0)));
        assertEquals(KeyCheckResult.IGNORED, tracker.onKeyEvent(
                new InputEventSample(2, true, true, true, KeyCheckTracker.ACTION_DOWN, KeyCheckTracker.KEYCODE_DPAD_LEFT, 0)));
        assertEquals(KeyCheckResult.IGNORED, tracker.onKeyEvent(
                new InputEventSample(5, false, true, true, KeyCheckTracker.ACTION_DOWN, KeyCheckTracker.KEYCODE_DPAD_LEFT, 1)));
        assertFalse(tracker.isBothReceived());

        // Single key does not complete.
        assertEquals(KeyCheckResult.LEFT_RECEIVED, tracker.onKeyEvent(
                new InputEventSample(5, false, true, true, KeyCheckTracker.ACTION_DOWN, KeyCheckTracker.KEYCODE_DPAD_LEFT, 0)));
        assertFalse(tracker.isBothReceived());

        // Right from a different new keyboard does not complete with Left from ID 5.
        assertEquals(KeyCheckResult.RIGHT_RECEIVED, tracker.onKeyEvent(
                new InputEventSample(9, false, true, true, KeyCheckTracker.ACTION_DOWN, KeyCheckTracker.KEYCODE_DPAD_RIGHT, 0)));
        assertFalse(tracker.isBothReceived());

        // Matching Right on ID 5 completes.
        assertEquals(KeyCheckResult.BOTH_RECEIVED, tracker.onKeyEvent(
                new InputEventSample(5, false, true, true, KeyCheckTracker.ACTION_DOWN, KeyCheckTracker.KEYCODE_DPAD_RIGHT, 0)));
        assertTrue(tracker.isBothReceived());
    }

    @Test
    public void manualReconnectTriggerRunsOnlyWhenNeededAndNotInFlight() {
        Status enabledReady = statusOf(
                Availability.AVAILABLE, true, true, false, "AA:BB:CC:DD:EE:11",
                LastResult.MONITORING, DisableReason.NONE
        );
        Status enabledBusy = statusOf(
                Availability.AVAILABLE, true, true, true, "AA:BB:CC:DD:EE:11",
                LastResult.REQUESTING, DisableReason.NONE
        );
        Status btOff = statusOf(
                Availability.BLUETOOTH_OFF, true, false, false, "AA:BB:CC:DD:EE:11",
                LastResult.MONITORING, DisableReason.NONE
        );
        Status disabled = statusOf(
                Availability.AVAILABLE, false, false, false, null,
                LastResult.IDLE, DisableReason.NONE
        );

        assertTrue(NativeReconnectUiHelper.shouldTriggerManualReconnectForKeyTest(enabledReady, null));
        assertFalse(NativeReconnectUiHelper.shouldTriggerManualReconnectForKeyTest(enabledReady, 5));
        assertFalse(NativeReconnectUiHelper.shouldTriggerManualReconnectForKeyTest(enabledBusy, null));
        assertFalse(NativeReconnectUiHelper.shouldTriggerManualReconnectForKeyTest(btOff, null));
        assertFalse(NativeReconnectUiHelper.shouldTriggerManualReconnectForKeyTest(disabled, null));
    }

    @Test
    public void detectsIdenticalStatusSnapshotsToPreventDuplicateRenders() {
        Status a = statusOf(Availability.AVAILABLE, true, true, false, "AA:BB:CC:DD:EE:11",
                LastResult.MONITORING, DisableReason.NONE);
        Status b = statusOf(Availability.AVAILABLE, true, true, false, "AA:BB:CC:DD:EE:11",
                LastResult.MONITORING, DisableReason.NONE);
        Status c = statusOf(Availability.AVAILABLE, true, false, false, "AA:BB:CC:DD:EE:11",
                LastResult.ACL_ONLY_MONITORING, DisableReason.NONE);

        assertTrue(NativeReconnectUiHelper.isSameStatusSnapshot(a, b));
        assertFalse(NativeReconnectUiHelper.isSameStatusSnapshot(a, c));
        assertFalse(NativeReconnectUiHelper.isSameStatusSnapshot(a, null));
    }

    @Test
    public void navigatesReconnectFlowAndIsolatesFromPairingState() {
        SetupSessionState state = new SetupSessionState();
        // Set up existing pairing selection first and verify reconnect never overwrites it.
        state.selectCandidate("11:11:11:11:11:11", true, SetupScreen.PICK_PRIMARY);
        long initialScanGen = state.getScanGeneration();
        long initialBondGen = state.getBondGeneration();

        // Enter reconnect flow from DONE.
        long t1 = state.showReconnectPick(SetupScreen.DONE);
        assertEquals(SetupScreen.RECONNECT_PICK, state.getScreen());
        assertFalse(state.shouldAnimateRipple());
        assertTrue(state.isReconnectTokenCurrent(t1));

        // Selecting candidate only advances to confirmation (never enables or mutates pairing target).
        long t2 = state.selectReconnectCandidate("AA:BB:CC:DD:EE:22", "Mizutama");
        assertFalse(state.isReconnectTokenCurrent(t1));
        assertTrue(state.isReconnectTokenCurrent(t2));
        assertEquals(SetupScreen.RECONNECT_CONFIRM, state.getScreen());
        assertEquals("AA:BB:CC:DD:EE:22", state.getReconnectSelectedAddress());
        assertEquals("11:11:11:11:11:11", state.getSelectedAddress());

        // Back from confirm returns to picker, then back returns to DONE entry.
        assertEquals(SetupScreen.RECONNECT_PICK, state.navigateBack());
        assertNull(state.getReconnectSelectedAddress());
        assertEquals(SetupScreen.DONE, state.navigateBack());
        assertFalse(state.isReconnectTokenCurrent(t2));

        // Enter from INTRO -> ON -> KEY_TEST -> back to ON -> OFF -> back to INTRO.
        state.showReconnectOn(SetupScreen.INTRO);
        assertEquals(SetupScreen.RECONNECT_ON, state.getScreen());
        state.showReconnectKeyTest();
        assertEquals(SetupScreen.RECONNECT_KEY_TEST, state.getScreen());
        assertFalse(state.shouldAnimateRipple());
        assertEquals(SetupScreen.RECONNECT_ON, state.navigateBack());
        state.showReconnectOff();
        assertEquals(SetupScreen.RECONNECT_OFF, state.getScreen());
        assertEquals(SetupScreen.INTRO, state.navigateBack());

        // Reconnect issue back returns to exact specified return screen.
        long tIssue = state.showReconnectIssue(
                ReconnectIssueReason.BLUETOOTH_OFF,
                SetupScreen.RECONNECT_ON,
                SetupScreen.INTRO
        );
        assertEquals(SetupScreen.RECONNECT_ISSUE, state.getScreen());
        assertEquals(SetupScreen.RECONNECT_ON, state.navigateBack());
        assertFalse(state.isReconnectTokenCurrent(tIssue));

        // Starting pairing scan invalidates pending reconnect tokens cleanly.
        long tBeforeScan = state.showReconnectPick(SetupScreen.INTRO);
        long scanGen = state.beginScan();
        assertTrue(scanGen > initialScanGen);
        assertTrue(state.getBondGeneration() >= initialBondGen);
        assertFalse(state.isReconnectTokenCurrent(tBeforeScan));
        assertEquals(SetupScreen.SCANNING, state.getScreen());
        assertTrue(state.shouldAnimateRipple());
    }

    @Test
    public void truncatesConfirmNameByRenderedWidthForWideAsciiCjkGaijiAndEmoji() {
        // Short name stays untouched when line fits within budget.
        String shortFit = NativeReconnectUiHelper.formatConfirmNameForWidth(
                "Mizutama",
                "Unnamed",
                NativeReconnectUiHelper.CONFIRM_NAME_MAX_CODE_POINTS,
                540f,
                s -> measureSimulatedWidth("「" + s + "」を見つけたら、")
        );
        assertEquals("Mizutama", shortFit);

        // Long Japanese name trims cleanly so wrapped line stays within width budget.
        String longJa = "あいうえおかきくけこさしすせそたちつてと";
        String fittedJa = NativeReconnectUiHelper.formatConfirmNameForWidth(
                longJa,
                "Unnamed",
                NativeReconnectUiHelper.CONFIRM_NAME_MAX_CODE_POINTS,
                520f,
                s -> measureSimulatedWidth("「" + s + "」を見つけたら、")
        );
        assertTrue(fittedJa.endsWith("\u2026"));
        assertTrue(measureSimulatedWidth("「" + fittedJa + "」を見つけたら、") <= 520f);

        // Wide 'W' run trims by measured width, not just code-point count.
        String wideW = "WWWWWWWWWWWWWWWW";
        String fittedW = NativeReconnectUiHelper.formatConfirmNameForWidth(
                wideW,
                "Unnamed",
                NativeReconnectUiHelper.CONFIRM_NAME_MAX_CODE_POINTS,
                460f,
                s -> measureSimulatedWidth("「" + s + "」を見つけたら、")
        );
        assertTrue(fittedW.endsWith("\u2026"));
        assertTrue(measureSimulatedWidth("「" + fittedW + "」を見つけたら、") <= 460f);

        // Gaiji / PUA characters trim cleanly without exceeding width.
        String gaiji = "\uE001\uE002\uE003\uE004\uE005\uE006\uE007\uE008\uE009\uE00A\uE00B\uE00C\uE00D";
        String fittedGaiji = NativeReconnectUiHelper.formatConfirmNameForWidth(
                gaiji,
                "Unnamed",
                NativeReconnectUiHelper.CONFIRM_NAME_MAX_CODE_POINTS,
                450f,
                s -> measureSimulatedWidth("「" + s + "」を見つけたら、")
        );
        assertTrue(fittedGaiji.endsWith("\u2026"));
        assertTrue(measureSimulatedWidth("「" + fittedGaiji + "」を見つけたら、") <= 450f);

        // ZWJ family emoji never leaves a dangling ZWJ or split surrogate pair.
        String family = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67\u200D\uD83D\uDC66";
        String twoFamilies = family + family;
        String fittedEmoji = NativeReconnectUiHelper.formatConfirmNameForWidth(
                twoFamilies,
                "Unnamed",
                NativeReconnectUiHelper.CONFIRM_NAME_MAX_CODE_POINTS,
                600f,
                s -> measureSimulatedWidth("「" + s + "」を見つけたら、")
        );
        assertEquals(family + "\u2026", fittedEmoji);
        assertFalse(fittedEmoji.contains("\u200D\u2026"));

        // Fallback name also respects width budget when it would overflow.
        String fittedFallback = NativeReconnectUiHelper.formatConfirmNameForWidth(
                "   ",
                "Unnamed device",
                NativeReconnectUiHelper.CONFIRM_NAME_MAX_CODE_POINTS,
                320f,
                s -> measureSimulatedWidth("When \"" + s + "\" is found,")
        );
        assertTrue(fittedFallback.endsWith("\u2026"));
        assertTrue(measureSimulatedWidth("When \"" + fittedFallback + "\" is found,") <= 320f);
    }

    private static float measureSimulatedWidth(String text) {
        float total = 0f;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (cp == 0x200D || cp == 0xFE0E || cp == 0xFE0F) {
                continue;
            }
            if (cp == 'W' || cp >= 0xE000) {
                total += 28f;
            } else if (cp >= 0x3000) {
                total += 26f;
            } else if (cp == '\u2026') {
                total += 20f;
            } else {
                total += 16f;
            }
        }
        return total;
    }

    @Test
    public void suppressesContradictoryStatusNotesOnKeyTestAfterAnyKeyReceived() {
        // Before any key is received, pre-confirmation notes are shown honestly.
        assertFalse(NativeReconnectUiHelper.shouldSuppressStatusNoteForKeyTest(
                StatusNotice.HID_FOUND_NOT_KEY_VERIFIED, false, false));
        assertFalse(NativeReconnectUiHelper.shouldSuppressStatusNoteForKeyTest(
                StatusNotice.PEER_NOT_FOUND, false, false));
        assertFalse(NativeReconnectUiHelper.shouldSuppressStatusNoteForKeyTest(
                StatusNotice.CONNECT_FAILED, false, false));
        assertFalse(NativeReconnectUiHelper.shouldSuppressStatusNoteForKeyTest(
                StatusNotice.REQUESTING, false, false));
        assertFalse(NativeReconnectUiHelper.shouldSuppressStatusNoteForKeyTest(
                StatusNotice.ACL_ONLY, false, false));

        // Once one key OR both keys are received, pre-confirmation notes must stay hidden
        // even if an async notification arrives later.
        StatusNotice[] preInputNotices = {
                StatusNotice.HID_FOUND_NOT_KEY_VERIFIED,
                StatusNotice.PEER_NOT_FOUND,
                StatusNotice.CONNECT_FAILED,
                StatusNotice.REQUESTING,
                StatusNotice.ACL_ONLY
        };
        for (StatusNotice notice : preInputNotices) {
            assertTrue(NativeReconnectUiHelper.shouldSuppressStatusNoteForKeyTest(notice, true, false));
            assertTrue(NativeReconnectUiHelper.shouldSuppressStatusNoteForKeyTest(notice, true, true));
            assertTrue(NativeReconnectUiHelper.shouldSuppressStatusNoteForKeyTest(notice, false, true));
        }

        // Genuine blocking / off conditions remain visible even after keys were received.
        assertFalse(NativeReconnectUiHelper.shouldSuppressStatusNoteForKeyTest(
                StatusNotice.BLUETOOTH_OFF, true, true));
        assertFalse(NativeReconnectUiHelper.shouldSuppressStatusNoteForKeyTest(
                StatusNotice.MISSING_PERMISSION, true, false));
        assertFalse(NativeReconnectUiHelper.shouldSuppressStatusNoteForKeyTest(
                StatusNotice.TARGET_UNBONDED, true, true));
        assertFalse(NativeReconnectUiHelper.shouldSuppressStatusNoteForKeyTest(
                StatusNotice.NO_BLE_FEATURE, true, true));
        assertFalse(NativeReconnectUiHelper.shouldSuppressStatusNoteForKeyTest(
                StatusNotice.UNSUPPORTED_OS, true, true));

        // ACTIVE_SCAN and DISABLED never display a note.
        assertTrue(NativeReconnectUiHelper.shouldSuppressStatusNoteForKeyTest(
                StatusNotice.ACTIVE_SCAN, false, false));
        assertTrue(NativeReconnectUiHelper.shouldSuppressStatusNoteForKeyTest(
                StatusNotice.DISABLED, false, false));
        assertTrue(NativeReconnectUiHelper.shouldSuppressStatusNoteForKeyTest(
                null, false, false));
    }

    @Test
    public void strictReconnectRejectsNewUnrelatedKeyboardsAndResetsOnTargetChanges() {
        KeyCheckTracker tracker = new KeyCheckTracker();

        // Start with no matched keyboard (allowedId = null). A brand new physical keyboard
        // appearing after start MUST be rejected in strict reconnect mode.
        tracker.startStrictReconnectCheck(10L, "AA:BB:CC:DD:EE:11", null);
        assertTrue(tracker.isStrictReconnectMode());
        assertEquals(KeyCheckResult.IGNORED, tracker.onStrictReconnectKeyEvent(
                new InputEventSample(99, false, true, true, KeyCheckTracker.ACTION_DOWN, KeyCheckTracker.KEYCODE_DPAD_LEFT, 0)));
        assertEquals(KeyCheckResult.IGNORED, tracker.onKeyEvent(
                new InputEventSample(99, false, true, true, KeyCheckTracker.ACTION_DOWN, KeyCheckTracker.KEYCODE_DPAD_RIGHT, 0)));
        assertFalse(tracker.hasAnyNewKeyReceived());
        assertFalse(tracker.isBothReceived());

        // Unique target keyboard ID 5 becomes available.
        assertTrue(tracker.updateStrictReconnectTarget(10L, "AA:BB:CC:DD:EE:11", 5));

        // Another new keyboard (ID 7) or non-alphabetic/virtual/repeat events are ignored.
        assertEquals(KeyCheckResult.IGNORED, tracker.onStrictReconnectKeyEvent(
                new InputEventSample(7, false, true, true, KeyCheckTracker.ACTION_DOWN, KeyCheckTracker.KEYCODE_DPAD_LEFT, 0)));
        assertEquals(KeyCheckResult.IGNORED, tracker.onStrictReconnectKeyEvent(
                new InputEventSample(5, false, true, false, KeyCheckTracker.ACTION_DOWN, KeyCheckTracker.KEYCODE_DPAD_LEFT, 0)));
        assertEquals(KeyCheckResult.IGNORED, tracker.onStrictReconnectKeyEvent(
                new InputEventSample(5, true, true, true, KeyCheckTracker.ACTION_DOWN, KeyCheckTracker.KEYCODE_DPAD_LEFT, 0)));
        assertEquals(KeyCheckResult.IGNORED, tracker.onStrictReconnectKeyEvent(
                new InputEventSample(5, false, true, true, KeyCheckTracker.ACTION_DOWN, KeyCheckTracker.KEYCODE_DPAD_LEFT, 1)));
        assertFalse(tracker.hasAnyNewKeyReceived());

        // Receive Left from allowed ID 5.
        assertEquals(KeyCheckResult.LEFT_RECEIVED, tracker.onStrictReconnectKeyEvent(
                new InputEventSample(5, false, true, true, KeyCheckTracker.ACTION_DOWN, KeyCheckTracker.KEYCODE_DPAD_LEFT, 0)));
        assertTrue(tracker.isLeftReceived());
        assertFalse(tracker.isRightReceived());
        assertFalse(tracker.isBothReceived());

        // Same target/generation/ID does NOT reset progress.
        assertFalse(tracker.updateStrictReconnectTarget(10L, "aa:bb:cc:dd:ee:11", 5));
        assertTrue(tracker.isLeftReceived());

        // Input device ID change (5 -> 8) MUST reset stale progress so Left(5) + Right(8) cannot succeed.
        assertTrue(tracker.updateStrictReconnectTarget(10L, "AA:BB:CC:DD:EE:11", 8));
        assertFalse(tracker.hasAnyNewKeyReceived());
        assertFalse(tracker.isLeftReceived());
        assertEquals(KeyCheckResult.RIGHT_RECEIVED, tracker.onStrictReconnectKeyEvent(
                new InputEventSample(8, false, true, true, KeyCheckTracker.ACTION_DOWN, KeyCheckTracker.KEYCODE_DPAD_RIGHT, 0)));
        assertFalse(tracker.isBothReceived());

        // Generation change MUST reset progress even when address and ID match.
        assertTrue(tracker.updateStrictReconnectTarget(11L, "AA:BB:CC:DD:EE:11", 8));
        assertFalse(tracker.hasAnyNewKeyReceived());
        assertEquals(KeyCheckResult.LEFT_RECEIVED, tracker.onStrictReconnectKeyEvent(
                new InputEventSample(8, false, true, true, KeyCheckTracker.ACTION_DOWN, KeyCheckTracker.KEYCODE_DPAD_LEFT, 0)));
        assertEquals(KeyCheckResult.BOTH_RECEIVED, tracker.onStrictReconnectKeyEvent(
                new InputEventSample(8, false, true, true, KeyCheckTracker.ACTION_DOWN, KeyCheckTracker.KEYCODE_DPAD_RIGHT, 0)));
        assertTrue(tracker.isBothReceived());

        // Address change MUST reset completed state.
        assertTrue(tracker.updateStrictReconnectTarget(11L, "AA:BB:CC:DD:EE:22", 8));
        assertFalse(tracker.isBothReceived());
        assertFalse(tracker.hasAnyNewKeyReceived());

        // Duplicate input name makes match AMBIGUOUS -> setting allowedId = null resets progress & blocks input.
        assertEquals(KeyCheckResult.LEFT_RECEIVED, tracker.onStrictReconnectKeyEvent(
                new InputEventSample(8, false, true, true, KeyCheckTracker.ACTION_DOWN, KeyCheckTracker.KEYCODE_DPAD_LEFT, 0)));
        assertTrue(tracker.updateStrictReconnectTarget(11L, "AA:BB:CC:DD:EE:22", null));
        assertFalse(tracker.hasAnyNewKeyReceived());
        assertEquals(KeyCheckResult.IGNORED, tracker.onStrictReconnectKeyEvent(
                new InputEventSample(8, false, true, true, KeyCheckTracker.ACTION_DOWN, KeyCheckTracker.KEYCODE_DPAD_RIGHT, 0)));

        // Device removal clears allowedId and progress in strict mode.
        assertTrue(tracker.updateStrictReconnectTarget(12L, "AA:BB:CC:DD:EE:22", 12));
        assertEquals(KeyCheckResult.LEFT_RECEIVED, tracker.onStrictReconnectKeyEvent(
                new InputEventSample(12, false, true, true, KeyCheckTracker.ACTION_DOWN, KeyCheckTracker.KEYCODE_DPAD_LEFT, 0)));
        tracker.onDeviceRemoved(12);
        assertNull(tracker.getAllowedRecheckDeviceId());
        assertFalse(tracker.hasAnyNewKeyReceived());
        assertEquals(KeyCheckResult.IGNORED, tracker.onStrictReconnectKeyEvent(
                new InputEventSample(12, false, true, true, KeyCheckTracker.ACTION_DOWN, KeyCheckTracker.KEYCODE_DPAD_RIGHT, 0)));

        // MatchResult distinguishes NONE vs MATCHED vs AMBIGUOUS accurately.
        MatchResult none = KeyCheckTracker.matchUniqueAlphabeticKeyboard("Mizutama",
                Collections.singletonList(new InputDeviceInfo(1, "Other", false, true, true)));
        assertEquals(MatchState.NONE, none.state);
        assertNull(none.deviceId);

        MatchResult matched = KeyCheckTracker.matchUniqueAlphabeticKeyboard("Mizutama",
                Arrays.asList(
                        new InputDeviceInfo(1, "Mizutama", true, true, true),
                        new InputDeviceInfo(2, "Mizutama", false, true, false),
                        new InputDeviceInfo(3, "mizutama", false, true, true)
                ));
        assertEquals(MatchState.MATCHED, matched.state);
        assertEquals(Integer.valueOf(3), matched.deviceId);

        MatchResult ambiguous = KeyCheckTracker.matchUniqueAlphabeticKeyboard("Mizutama",
                Arrays.asList(
                        new InputDeviceInfo(3, "Mizutama", false, true, true),
                        new InputDeviceInfo(4, "MIZUTAMA", false, true, true)
                ));
        assertEquals(MatchState.AMBIGUOUS, ambiguous.state);
        assertNull(ambiguous.deviceId);
    }

    @Test
    public void initialPairingKeyCheckStillAcceptsNewNonBaselineKeyboardUnchanged() {
        KeyCheckTracker tracker = new KeyCheckTracker();
        tracker.captureBaseline(new HashSet<>(Arrays.asList(1, 2)), false);
        assertFalse(tracker.isStrictReconnectMode());

        assertEquals(KeyCheckResult.IGNORED, tracker.onKeyEvent(
                new InputEventSample(1, false, true, true, KeyCheckTracker.ACTION_DOWN, KeyCheckTracker.KEYCODE_DPAD_LEFT, 0)));
        assertEquals(KeyCheckResult.LEFT_RECEIVED, tracker.onKeyEvent(
                new InputEventSample(50, false, true, false, KeyCheckTracker.ACTION_DOWN, KeyCheckTracker.KEYCODE_DPAD_LEFT, 0)));
        assertEquals(KeyCheckResult.BOTH_RECEIVED, tracker.onKeyEvent(
                new InputEventSample(50, false, true, false, KeyCheckTracker.ACTION_DOWN, KeyCheckTracker.KEYCODE_DPAD_RIGHT, 0)));
        assertTrue(tracker.isBothReceived());
    }

    @Test
    public void leavesActiveScreensOnUnbondAndResetsKeyProgressOnStatusIdentityOrPermissionChange() {
        Status unbonded = statusOf(Availability.AVAILABLE, false, false, false, null,
                LastResult.TARGET_UNBONDED, DisableReason.TARGET_UNBONDED);
        Status userDisabled = statusOf(Availability.AVAILABLE, false, false, false, null,
                LastResult.IDLE, DisableReason.USER_DISABLED);
        assertTrue(NativeReconnectUiHelper.shouldLeaveScreenForUnbondedTarget(SetupScreen.RECONNECT_ON, unbonded));
        assertTrue(NativeReconnectUiHelper.shouldLeaveScreenForUnbondedTarget(SetupScreen.RECONNECT_KEY_TEST, unbonded));
        assertFalse(NativeReconnectUiHelper.shouldLeaveScreenForUnbondedTarget(SetupScreen.INTRO, unbonded));
        assertFalse(NativeReconnectUiHelper.shouldLeaveScreenForUnbondedTarget(SetupScreen.RECONNECT_KEY_TEST, userDisabled));

        Status gen1 = new Status(Availability.AVAILABLE, true, true, false, false, "AA:BB:CC:DD:EE:11",
                1L, LastResult.MONITORING, TriggerSource.NONE, 0, DisableReason.NONE, true);
        Status gen1HidFound = new Status(Availability.AVAILABLE, true, true, false, false, "AA:BB:CC:DD:EE:11",
                1L, LastResult.HID_SERVICE_FOUND, TriggerSource.NONE, 0, DisableReason.NONE, true);
        Status gen2 = new Status(Availability.AVAILABLE, true, true, false, false, "AA:BB:CC:DD:EE:11",
                2L, LastResult.MONITORING, TriggerSource.NONE, 0, DisableReason.NONE, true);
        Status otherTarget = new Status(Availability.AVAILABLE, true, true, false, false, "AA:BB:CC:DD:EE:22",
                1L, LastResult.MONITORING, TriggerSource.NONE, 0, DisableReason.NONE, true);
        Status noPerm = new Status(Availability.MISSING_PERMISSION, true, false, false, false, "AA:BB:CC:DD:EE:11",
                1L, LastResult.PERMISSION_DENIED, TriggerSource.NONE, 0, DisableReason.NONE, true);
        Status scannerDown = new Status(Availability.SCANNER_UNAVAILABLE, true, false, true, false, "AA:BB:CC:DD:EE:11",
                1L, LastResult.ACL_ONLY_MONITORING, TriggerSource.NONE, 0, DisableReason.NONE, true);

        // Ordinary async scan result updates MUST NOT wipe active key progress.
        assertFalse(NativeReconnectUiHelper.shouldResetReconnectKeyProgress(gen1, gen1HidFound));
        assertFalse(NativeReconnectUiHelper.shouldResetReconnectKeyProgress(gen1, scannerDown));

        // Generation, target address, enabled state, or permission loss MUST reset key progress.
        assertTrue(NativeReconnectUiHelper.shouldResetReconnectKeyProgress(gen1, gen2));
        assertTrue(NativeReconnectUiHelper.shouldResetReconnectKeyProgress(gen1, otherTarget));
        assertTrue(NativeReconnectUiHelper.shouldResetReconnectKeyProgress(gen1, noPerm));
        assertTrue(NativeReconnectUiHelper.shouldResetReconnectKeyProgress(gen1, unbonded));
        assertTrue(NativeReconnectUiHelper.shouldResetReconnectKeyProgress(gen1, null));
    }

    @Test
    public void distinguishesConnectionStagesTimeoutsGattCodesAndDiscoveryDisconnect() {
        // Pre-connect in-progress: only MANUAL uses 15s notice; auto remains generic REQUESTING.
        Status manualConnecting = new Status(Availability.AVAILABLE, true, true, false, true,
                "AA:BB:CC:DD:EE:11", 1L, LastResult.REQUESTING, TriggerSource.MANUAL, 0,
                DisableReason.NONE, true, false);
        Status scanConnecting = new Status(Availability.AVAILABLE, true, true, false, true,
                "AA:BB:CC:DD:EE:11", 1L, LastResult.REQUESTING, TriggerSource.SCAN_FIRST_MATCH, 0,
                DisableReason.NONE, true, false);
        Status aclConnecting = new Status(Availability.AVAILABLE, true, true, false, true,
                "AA:BB:CC:DD:EE:11", 1L, LastResult.REQUESTING, TriggerSource.ACL_CONNECTED, 0,
                DisableReason.NONE, true, false);
        assertEquals(StatusNotice.CONNECTING_MANUAL_15S, NativeReconnectUiHelper.classifyStatusNotice(manualConnecting));
        assertEquals(StatusNotice.REQUESTING, NativeReconnectUiHelper.classifyStatusNotice(scanConnecting));
        assertEquals(StatusNotice.REQUESTING, NativeReconnectUiHelper.classifyStatusNotice(aclConnecting));

        // Post-connect discovery in-progress shows DISCOVERING regardless of trigger.
        Status manualDiscovering = new Status(Availability.AVAILABLE, true, true, false, true,
                "AA:BB:CC:DD:EE:11", 1L, LastResult.REQUESTING, TriggerSource.MANUAL, 0,
                DisableReason.NONE, true, true);
        Status autoDiscovering = new Status(Availability.AVAILABLE, true, true, false, true,
                "AA:BB:CC:DD:EE:11", 1L, LastResult.REQUESTING, TriggerSource.SCAN_FIRST_MATCH, 0,
                DisableReason.NONE, true, true);
        assertEquals(StatusNotice.DISCOVERING, NativeReconnectUiHelper.classifyStatusNotice(manualDiscovering));
        assertEquals(StatusNotice.DISCOVERING, NativeReconnectUiHelper.classifyStatusNotice(autoDiscovering));

        // Backward-compatible 12-arg constructor defaults discovering=false; finished status clears discovering.
        Status legacyStatus = statusOf(Availability.AVAILABLE, true, true, true,
                "AA:BB:CC:DD:EE:11", LastResult.REQUESTING, DisableReason.NONE);
        assertFalse(legacyStatus.isDiscovering());
        Status finishedDiscoveringFalse = new Status(Availability.AVAILABLE, true, true, false, false,
                "AA:BB:CC:DD:EE:11", 1L, LastResult.HID_SERVICE_FOUND, TriggerSource.MANUAL, 0,
                DisableReason.NONE, true, true);
        assertFalse(finishedDiscoveringFalse.isDiscovering());

        // App-side timeouts distinguish manual 15s vs auto/non-manual vs discovery stage.
        assertEquals(StatusNotice.CONNECT_TIMEOUT_MANUAL_15S, NativeReconnectUiHelper.classifyStatusNotice(
                new Status(Availability.AVAILABLE, true, true, false, false, "AA:BB:CC:DD:EE:11",
                        1L, LastResult.CONNECT_TIMEOUT, TriggerSource.MANUAL, 0, DisableReason.NONE, true)));
        assertEquals(StatusNotice.CONNECT_TIMEOUT, NativeReconnectUiHelper.classifyStatusNotice(
                new Status(Availability.AVAILABLE, true, true, false, false, "AA:BB:CC:DD:EE:11",
                        1L, LastResult.CONNECT_TIMEOUT, TriggerSource.SCAN_FIRST_MATCH, 0, DisableReason.NONE, true)));
        assertEquals(StatusNotice.CONNECT_TIMEOUT, NativeReconnectUiHelper.classifyStatusNotice(
                new Status(Availability.AVAILABLE, true, true, false, false, "AA:BB:CC:DD:EE:11",
                        1L, LastResult.CONNECT_TIMEOUT, TriggerSource.ACL_CONNECTED, 0, DisableReason.NONE, true)));
        assertEquals(StatusNotice.CONNECT_TIMEOUT, NativeReconnectUiHelper.classifyStatusNotice(
                new Status(Availability.AVAILABLE, true, true, false, false, "AA:BB:CC:DD:EE:11",
                        1L, LastResult.CONNECT_TIMEOUT, TriggerSource.NONE, 0, DisableReason.NONE, true)));
        assertEquals(StatusNotice.DISCOVERY_TIMEOUT, NativeReconnectUiHelper.classifyStatusNotice(
                new Status(Availability.AVAILABLE, true, true, false, false, "AA:BB:CC:DD:EE:11",
                        1L, LastResult.DISCOVERY_TIMEOUT, TriggerSource.MANUAL, 0, DisableReason.NONE, true)));

        // Discovery disconnect, discovery failure, HID absent, and HID found remain distinct.
        assertEquals(StatusNotice.DISCONNECTED_DURING_DISCOVERY, NativeReconnectUiHelper.classifyStatusNotice(
                new Status(Availability.AVAILABLE, true, true, false, false, "AA:BB:CC:DD:EE:11",
                        1L, LastResult.DISCONNECTED_DURING_DISCOVERY, TriggerSource.MANUAL, 0, DisableReason.NONE, true)));
        assertEquals(StatusNotice.DISCOVERY_FAILED, NativeReconnectUiHelper.classifyStatusNotice(
                new Status(Availability.AVAILABLE, true, true, false, false, "AA:BB:CC:DD:EE:11",
                        1L, LastResult.DISCOVERY_FAILED, TriggerSource.MANUAL, 133, DisableReason.NONE, true)));
        assertEquals(StatusNotice.HID_SERVICE_NOT_FOUND, NativeReconnectUiHelper.classifyStatusNotice(
                new Status(Availability.AVAILABLE, true, true, false, false, "AA:BB:CC:DD:EE:11",
                        1L, LastResult.HID_SERVICE_NOT_FOUND, TriggerSource.MANUAL, 0, DisableReason.NONE, true)));
        assertEquals(StatusNotice.HID_FOUND_NOT_KEY_VERIFIED, NativeReconnectUiHelper.classifyStatusNotice(
                new Status(Availability.AVAILABLE, true, true, false, false, "AA:BB:CC:DD:EE:11",
                        1L, LastResult.HID_SERVICE_FOUND, TriggerSource.MANUAL, 0, DisableReason.NONE, true)));

        // Legacy PEER_NOT_FOUND with code 0 does not expose a code or guess time/stage.
        assertEquals(StatusNotice.PEER_NOT_FOUND, NativeReconnectUiHelper.classifyStatusNotice(
                new Status(Availability.AVAILABLE, true, true, false, false, "AA:BB:CC:DD:EE:11",
                        1L, LastResult.PEER_NOT_FOUND, TriggerSource.MANUAL, 0, DisableReason.NONE, true)));
        assertFalse(NativeReconnectUiHelper.isDisplayableGattStatusCode(LastResult.PEER_NOT_FOUND, 0));

        // Only valid non-zero Android GATT/HCI codes on GATT outcomes may be shown.
        assertTrue(NativeReconnectUiHelper.isDisplayableGattStatusCode(LastResult.PEER_NOT_FOUND, 8));
        assertTrue(NativeReconnectUiHelper.isDisplayableGattStatusCode(LastResult.PEER_NOT_FOUND, 62));
        assertTrue(NativeReconnectUiHelper.isDisplayableGattStatusCode(LastResult.CONNECT_FAILED, 133));
        assertTrue(NativeReconnectUiHelper.isDisplayableGattStatusCode(LastResult.CONNECT_FAILED, 257));
        assertTrue(NativeReconnectUiHelper.isDisplayableGattStatusCode(LastResult.DISCOVERY_FAILED, 133));
        assertTrue(NativeReconnectUiHelper.isDisplayableGattStatusCode(LastResult.DISCONNECTED_DURING_DISCOVERY, 19));
        assertFalse(NativeReconnectUiHelper.isDisplayableGattStatusCode(LastResult.DISCONNECTED_DURING_DISCOVERY, 0));
        assertFalse(NativeReconnectUiHelper.isDisplayableGattStatusCode(LastResult.CONNECT_FAILED, -1));
        assertFalse(NativeReconnectUiHelper.isDisplayableGattStatusCode(LastResult.CONNECT_FAILED, 258));
        assertFalse(NativeReconnectUiHelper.isDisplayableGattStatusCode(LastResult.ACL_ONLY_MONITORING, 2));
        assertFalse(NativeReconnectUiHelper.isDisplayableGattStatusCode(LastResult.PERMISSION_DENIED, 5));
        assertFalse(NativeReconnectUiHelper.isDisplayableGattStatusCode(LastResult.CONNECT_TIMEOUT, 8));
        assertFalse(NativeReconnectUiHelper.isDisplayableGattStatusCode(LastResult.DISCOVERY_TIMEOUT, 8));

        // Existing priority order: permission, BT off, unbonded, and ACL_ONLY override failure outcomes.
        assertEquals(StatusNotice.MISSING_PERMISSION, NativeReconnectUiHelper.classifyStatusNotice(
                new Status(Availability.MISSING_PERMISSION, true, false, false, false, "AA:BB:CC:DD:EE:11",
                        1L, LastResult.DISCONNECTED_DURING_DISCOVERY, TriggerSource.MANUAL, 19, DisableReason.NONE, true)));
        assertEquals(StatusNotice.BLUETOOTH_OFF, NativeReconnectUiHelper.classifyStatusNotice(
                new Status(Availability.BLUETOOTH_OFF, true, false, false, false, "AA:BB:CC:DD:EE:11",
                        1L, LastResult.CONNECT_TIMEOUT, TriggerSource.MANUAL, 0, DisableReason.NONE, true)));
        assertEquals(StatusNotice.ACL_ONLY, NativeReconnectUiHelper.classifyStatusNotice(
                new Status(Availability.AVAILABLE, true, false, false, false, "AA:BB:CC:DD:EE:11",
                        1L, LastResult.DISCONNECTED_DURING_DISCOVERY, TriggerSource.MANUAL, 0, DisableReason.NONE, true)));
    }

    @Test
    public void detectsDiscoveringTransitionInStatusSnapshotComparison() {
        Status connecting = new Status(Availability.AVAILABLE, true, true, false, true,
                "AA:BB:CC:DD:EE:11", 1L, LastResult.REQUESTING, TriggerSource.MANUAL, 0,
                DisableReason.NONE, true, false);
        Status discovering = new Status(Availability.AVAILABLE, true, true, false, true,
                "AA:BB:CC:DD:EE:11", 1L, LastResult.REQUESTING, TriggerSource.MANUAL, 0,
                DisableReason.NONE, true, true);
        Status discoveringCopy = new Status(Availability.AVAILABLE, true, true, false, true,
                "AA:BB:CC:DD:EE:11", 1L, LastResult.REQUESTING, TriggerSource.MANUAL, 0,
                DisableReason.NONE, true, true);

        assertFalse(NativeReconnectUiHelper.isSameStatusSnapshot(connecting, discovering));
        assertTrue(NativeReconnectUiHelper.isSameStatusSnapshot(discovering, discoveringCopy));
    }

    @Test
    public void suppressesNewStageAndFailureNotesOnKeyTestAfterAnyKeyReceived() {
        StatusNotice[] stageAndFailureNotices = {
                StatusNotice.CONNECTING_MANUAL_15S,
                StatusNotice.DISCOVERING,
                StatusNotice.HID_SERVICE_NOT_FOUND,
                StatusNotice.CONNECT_TIMEOUT,
                StatusNotice.CONNECT_TIMEOUT_MANUAL_15S,
                StatusNotice.DISCOVERY_TIMEOUT,
                StatusNotice.DISCOVERY_FAILED,
                StatusNotice.DISCONNECTED_DURING_DISCOVERY
        };
        for (StatusNotice notice : stageAndFailureNotices) {
            assertFalse(NativeReconnectUiHelper.shouldSuppressStatusNoteForKeyTest(notice, false, false));
            assertTrue(NativeReconnectUiHelper.shouldSuppressStatusNoteForKeyTest(notice, true, false));
            assertTrue(NativeReconnectUiHelper.shouldSuppressStatusNoteForKeyTest(notice, false, true));
            assertTrue(NativeReconnectUiHelper.shouldSuppressStatusNoteForKeyTest(notice, true, true));
        }
        assertFalse(NativeReconnectUiHelper.shouldSuppressStatusNoteForKeyTest(
                StatusNotice.BLUETOOTH_OFF, true, true));
        assertFalse(NativeReconnectUiHelper.shouldSuppressStatusNoteForKeyTest(
                StatusNotice.MISSING_PERMISSION, true, false));
        assertFalse(NativeReconnectUiHelper.shouldSuppressStatusNoteForKeyTest(
                StatusNotice.TARGET_UNBONDED, true, true));
    }
}
