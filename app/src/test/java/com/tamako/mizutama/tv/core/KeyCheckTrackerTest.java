package com.tamako.mizutama.tv.core;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class KeyCheckTrackerTest {

    @Test
    public void ignoresExistingVirtualRepeatAndNonDownKeys() {
        KeyCheckTracker tracker = new KeyCheckTracker();
        tracker.captureBaseline(new HashSet<>(Arrays.asList(1, 2)), false);

        // Existing TV remote
        assertEquals(
                KeyCheckTracker.KeyCheckResult.IGNORED,
                tracker.onKeyEvent(new KeyCheckTracker.InputEventSample(1, false, true, KeyCheckTracker.ACTION_DOWN, KeyCheckTracker.KEYCODE_DPAD_LEFT, 0))
        );
        // Virtual keyboard
        assertEquals(
                KeyCheckTracker.KeyCheckResult.IGNORED,
                tracker.onKeyEvent(new KeyCheckTracker.InputEventSample(9, true, true, KeyCheckTracker.ACTION_DOWN, KeyCheckTracker.KEYCODE_DPAD_LEFT, 0))
        );
        // Key repeat
        assertEquals(
                KeyCheckTracker.KeyCheckResult.IGNORED,
                tracker.onKeyEvent(new KeyCheckTracker.InputEventSample(10, false, true, KeyCheckTracker.ACTION_DOWN, KeyCheckTracker.KEYCODE_DPAD_LEFT, 1))
        );
        // Non-DOWN action
        assertEquals(
                KeyCheckTracker.KeyCheckResult.IGNORED,
                tracker.onKeyEvent(new KeyCheckTracker.InputEventSample(10, false, true, 1, KeyCheckTracker.KEYCODE_DPAD_LEFT, 0))
        );
        assertFalse(tracker.hasAnyNewKeyReceived());
        assertFalse(tracker.isBothReceived());
    }

    @Test
    public void requiresBothDirectionsFromSameNewPhysicalKeyboard() {
        KeyCheckTracker tracker = new KeyCheckTracker();
        tracker.captureBaseline(Collections.singleton(1), false);

        // Left from new device 10
        assertEquals(
                KeyCheckTracker.KeyCheckResult.LEFT_RECEIVED,
                tracker.onKeyEvent(new KeyCheckTracker.InputEventSample(10, false, true, KeyCheckTracker.ACTION_DOWN, KeyCheckTracker.KEYCODE_DPAD_LEFT, 0))
        );
        // Right from a different new device 11 must NOT complete
        assertEquals(
                KeyCheckTracker.KeyCheckResult.RIGHT_RECEIVED,
                tracker.onKeyEvent(new KeyCheckTracker.InputEventSample(11, false, true, KeyCheckTracker.ACTION_DOWN, KeyCheckTracker.KEYCODE_DPAD_RIGHT, 0))
        );
        assertFalse(tracker.isBothReceived());

        // Right from device 10 completes
        assertEquals(
                KeyCheckTracker.KeyCheckResult.BOTH_RECEIVED,
                tracker.onKeyEvent(new KeyCheckTracker.InputEventSample(10, false, true, KeyCheckTracker.ACTION_DOWN, KeyCheckTracker.KEYCODE_DPAD_RIGHT, 0))
        );
        assertTrue(tracker.isBothReceived());
        assertEquals(Integer.valueOf(10), tracker.getCompletedDeviceId());
    }

    @Test
    public void detectsOnlyNewPhysicalKeyboardIds() {
        KeyCheckTracker tracker = new KeyCheckTracker();
        tracker.captureBaseline(new HashSet<>(Arrays.asList(1, 2, 5)), false);
        Set<Integer> current = new HashSet<>(Arrays.asList(1, 2, 5, 12));
        Set<Integer> added = tracker.findNewPhysicalKeyboards(current);
        assertEquals(Collections.singleton(12), added);
    }

    @Test
    public void clearsProgressWhenInputDeviceIsRemoved() {
        KeyCheckTracker tracker = new KeyCheckTracker();
        tracker.captureBaseline(Collections.singleton(1), false);

        assertEquals(
                KeyCheckTracker.KeyCheckResult.LEFT_RECEIVED,
                tracker.onKeyEvent(new KeyCheckTracker.InputEventSample(10, false, true, true, KeyCheckTracker.ACTION_DOWN, KeyCheckTracker.KEYCODE_DPAD_LEFT, 0))
        );
        assertTrue(tracker.isLeftReceived());
        assertTrue(tracker.hasAnyNewKeyReceived());

        tracker.onDeviceRemoved(10);
        assertFalse(tracker.isLeftReceived());
        assertFalse(tracker.hasAnyNewKeyReceived());
    }

    @Test
    public void alreadyBondedAllowsOnlyUniqueNameMatchedAlphabeticKeyboard() {
        java.util.List<KeyCheckTracker.InputDeviceInfo> devices = Arrays.asList(
                new KeyCheckTracker.InputDeviceInfo(1, "TV Remote", false, true, false),
                new KeyCheckTracker.InputDeviceInfo(2, "Mizutama", true, true, true), // virtual
                new KeyCheckTracker.InputDeviceInfo(3, "Mizutama", false, true, false), // non-alphabetic
                new KeyCheckTracker.InputDeviceInfo(4, "Mizutama", false, true, true) // valid unique match
        );
        Integer matched = KeyCheckTracker.findUniqueMatchingAlphabeticKeyboardId("mizutama", devices);
        assertEquals(Integer.valueOf(4), matched);

        // Duplicate matching alphabetic keyboards must return null
        java.util.List<KeyCheckTracker.InputDeviceInfo> dupDevices = Arrays.asList(
                new KeyCheckTracker.InputDeviceInfo(4, "Mizutama", false, true, true),
                new KeyCheckTracker.InputDeviceInfo(5, "Mizutama", false, true, true)
        );
        assertEquals(null, KeyCheckTracker.findUniqueMatchingAlphabeticKeyboardId("Mizutama", dupDevices));
        // Unknown candidate name must return null
        assertEquals(null, KeyCheckTracker.findUniqueMatchingAlphabeticKeyboardId(null, devices));

        KeyCheckTracker tracker = new KeyCheckTracker();
        tracker.captureBaseline(new HashSet<>(Arrays.asList(1, 3, 4)), true, matched);
        assertTrue(tracker.hasAllowedRecheckTarget());

        // Existing TV remote and non-alphabetic keyboard remain ignored
        assertEquals(
                KeyCheckTracker.KeyCheckResult.IGNORED,
                tracker.onKeyEvent(new KeyCheckTracker.InputEventSample(1, false, true, false, KeyCheckTracker.ACTION_DOWN, KeyCheckTracker.KEYCODE_DPAD_LEFT, 0))
        );
        assertEquals(
                KeyCheckTracker.KeyCheckResult.IGNORED,
                tracker.onKeyEvent(new KeyCheckTracker.InputEventSample(3, false, true, false, KeyCheckTracker.ACTION_DOWN, KeyCheckTracker.KEYCODE_DPAD_LEFT, 0))
        );
        // Uniquely matched already-bonded alphabetic keyboard is accepted
        assertEquals(
                KeyCheckTracker.KeyCheckResult.LEFT_RECEIVED,
                tracker.onKeyEvent(new KeyCheckTracker.InputEventSample(4, false, true, true, KeyCheckTracker.ACTION_DOWN, KeyCheckTracker.KEYCODE_DPAD_LEFT, 0))
        );
        assertEquals(
                KeyCheckTracker.KeyCheckResult.BOTH_RECEIVED,
                tracker.onKeyEvent(new KeyCheckTracker.InputEventSample(4, false, true, true, KeyCheckTracker.ACTION_DOWN, KeyCheckTracker.KEYCODE_DPAD_RIGHT, 0))
        );
    }
}
