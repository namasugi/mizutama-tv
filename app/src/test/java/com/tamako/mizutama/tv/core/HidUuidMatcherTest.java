package com.tamako.mizutama.tv.core;

import org.junit.Test;

import java.util.Arrays;
import java.util.UUID;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class HidUuidMatcherTest {

    @Test
    public void matches16BitAnd128BitEquivalently() {
        assertTrue(HidUuidMatcher.isHidUuidString("1812"));
        assertTrue(HidUuidMatcher.isHidUuidString("0x1812"));
        assertTrue(HidUuidMatcher.isHidUuidString("00001812"));
        assertTrue(HidUuidMatcher.isHidUuidString("00001812-0000-1000-8000-00805f9b34fb"));
        assertTrue(HidUuidMatcher.isHidUuidString("00001812-0000-1000-8000-00805F9B34FB"));
        assertTrue(HidUuidMatcher.isHidUuid(UUID.fromString("00001812-0000-1000-8000-00805f9b34fb")));
        assertFalse(HidUuidMatcher.isHidUuidString("180f"));
        assertFalse(HidUuidMatcher.isHidUuidString("0000180a-0000-1000-8000-00805f9b34fb"));
        assertFalse(HidUuidMatcher.isHidUuid(null));
    }

    @Test
    public void parsesRawScanRecordBytesFor16And128BitAndName() {
        byte[] ad16 = new byte[] {
                0x03, 0x03, 0x12, 0x18,
                0x09, 0x09, 'M', 'i', 'z', 'u', 't', 'a', 'm', 'a'
        };
        assertTrue(HidUuidMatcher.scanRecordBytesContainHid(ad16));
        assertEquals("Mizutama", HidUuidMatcher.parseLocalName(ad16));

        byte[] ad128 = new byte[] {
                0x11, 0x07,
                (byte) 0xfb, 0x34, (byte) 0x9b, 0x5f,
                (byte) 0x80, 0x00, 0x00, (byte) 0x80,
                0x00, 0x10, 0x00, 0x00,
                0x12, 0x18, 0x00, 0x00
        };
        assertTrue(HidUuidMatcher.scanRecordBytesContainHid(ad128));
        assertNull(HidUuidMatcher.parseLocalName(ad128));

        byte[] nonHid = new byte[] { 0x03, 0x03, 0x0f, 0x18 };
        assertFalse(HidUuidMatcher.scanRecordBytesContainHid(nonHid));
        assertTrue(HidUuidMatcher.containsHidUuid(Arrays.asList("180f", "00001812-0000-1000-8000-00805F9B34FB")));
    }

    @Test
    public void prefersCompleteLocalNameOverShortened() {
        byte[] ad = new byte[] {
                0x05, 0x08, 'M', 'i', 'z', 'u',
                0x09, 0x09, 'M', 'i', 'z', 'u', 't', 'a', 'm', 'a'
        };
        assertEquals("Mizutama", HidUuidMatcher.parseLocalName(ad));
        HidUuidMatcher.ParsedLocalName info = HidUuidMatcher.parseLocalNameInfo(ad);
        assertEquals("Mizutama", info.name);
        assertTrue(info.complete);

        byte[] shortenedOnly = new byte[] {
                0x04, 0x08, 'M', 'i', 'z'
        };
        HidUuidMatcher.ParsedLocalName shortInfo = HidUuidMatcher.parseLocalNameInfo(shortenedOnly);
        assertEquals("Miz", shortInfo.name);
        assertFalse(shortInfo.complete);
    }
}
