package com.tamako.mizutama.tv.core;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class CandidateRegistryTest {

    @Test
    public void mergesPartialAdvertisementsWithoutLosingMetadata() {
        CandidateRegistry registry = new CandidateRegistry();
        registry.upsert("aa:bb:cc:dd:ee:01", "Mizutama", "CachedName", true, false, -55, 1000L);
        registry.upsert("AA:BB:CC:DD:EE:01", null, null, false, false, -60, 2000L);

        assertEquals(1, registry.count());
        BleCandidate c = registry.findByAddress("aa:bb:cc:dd:ee:01");
        assertEquals("Mizutama", c.getDisplayName());
        assertTrue(c.isAdvertisedName());
        assertTrue(c.hasHidService());
        assertEquals(-60, c.getRssi());
        assertEquals(2000L, c.getLastSeenMs());
    }

    @Test
    public void prioritizesAdvertisedNameOverCachedName() {
        CandidateRegistry registry = new CandidateRegistry();
        registry.upsert("00:00:00:00:00:01", null, "Old Cached", false, false, -60, 100L);
        assertEquals("Old Cached", registry.findByAddress("00:00:00:00:00:01").getDisplayName());
        assertFalse(registry.findByAddress("00:00:00:00:00:01").isAdvertisedName());

        registry.upsert("00:00:00:00:00:01", "Mizutama Live", null, true, false, -58, 200L);
        BleCandidate updated = registry.findByAddress("00:00:00:00:00:01");
        assertEquals("Mizutama Live", updated.getDisplayName());
        assertTrue(updated.isAdvertisedName());
        assertTrue(updated.hasHidService());
    }

    @Test
    public void ranksMizutamaAndHidFirstAndKeepsAllOthersAccessible() {
        CandidateRegistry registry = new CandidateRegistry();
        registry.upsert("00:00:00:00:00:01", null, null, false, false, -40, 1L);
        registry.upsert("00:00:00:00:00:02", "Speaker", null, false, false, -30, 2L);
        registry.upsert("00:00:00:00:00:03", "Keyboard", null, true, false, -70, 3L);
        registry.upsert("00:00:00:00:00:04", "Mizutama", null, false, false, -80, 4L);
        registry.upsert("00:00:00:00:00:05", "Mizutama TV", null, true, false, -85, 5L);

        List<BleCandidate> all = registry.getAllSorted();
        assertEquals(5, all.size());
        assertEquals("00:00:00:00:00:05", all.get(0).getAddress());
        assertEquals("00:00:00:00:00:04", all.get(1).getAddress());
        assertEquals("00:00:00:00:00:03", all.get(2).getAddress());
        assertEquals("00:00:00:00:00:02", all.get(3).getAddress());
        assertEquals("00:00:00:00:00:01", all.get(4).getAddress());

        assertEquals(3, registry.getPrimaryCandidates().size());
        assertEquals(2, registry.getOtherCandidates().size());
    }

    @Test
    public void detectsDuplicateDisplayNamesAndProducesShortIdentifier() {
        CandidateRegistry registry = new CandidateRegistry();
        BleCandidate a = registry.upsert("11:22:33:44:AB:CD", "Mizutama", null, true, false, -50, 1L);
        BleCandidate b = registry.upsert("11:22:33:44:EF:01", "mizutama", null, true, false, -55, 2L);
        BleCandidate c = registry.upsert("11:22:33:44:99:99", "Other", null, false, false, -60, 3L);

        assertTrue(registry.hasDuplicateDisplayName(a));
        assertTrue(registry.hasDuplicateDisplayName(b));
        assertFalse(registry.hasDuplicateDisplayName(c));
        assertEquals("ABCD", a.getShortIdentifier());
        assertEquals("EF01", b.getShortIdentifier());
    }

    @Test
    public void preservesCompleteNameOverShortenedAndMergesConnectableFlag() {
        CandidateRegistry registry = new CandidateRegistry();
        // Initial non-connectable complete advertisement
        registry.upsert("AA:BB:CC:DD:EE:10", "Mizutama", true, null, true, false, false, -60, 100L);
        BleCandidate first = registry.findByAddress("AA:BB:CC:DD:EE:10");
        assertFalse(first.isConnectable());
        assertEquals("Mizutama", first.getDisplayName());

        // Subsequent shortened advertisement must NOT overwrite complete name
        registry.upsert("AA:BB:CC:DD:EE:10", "Miz", false, null, false, false, false, -58, 200L);
        BleCandidate second = registry.findByAddress("AA:BB:CC:DD:EE:10");
        assertEquals("Mizutama", second.getDisplayName());
        assertTrue(second.isAdvertisedNameComplete());
        assertFalse(second.isConnectable());

        // Once seen connectable=true, stays connectable=true
        registry.upsert("AA:BB:CC:DD:EE:10", null, false, null, false, false, true, -55, 300L);
        BleCandidate third = registry.findByAddress("AA:BB:CC:DD:EE:10");
        assertTrue(third.isConnectable());
        assertEquals("Mizutama", third.getDisplayName());
        assertTrue(third.hasHidService());
    }

    @Test
    public void ranksNonConnectableUnbondedBelowConnectableButKeepsAllCandidates() {
        CandidateRegistry registry = new CandidateRegistry();
        registry.upsert("00:00:00:00:00:01", "Mizutama", true, null, true, false, false, -40, 1L);
        registry.upsert("00:00:00:00:00:02", "Other", true, null, false, false, true, -80, 2L);
        registry.upsert("00:00:00:00:00:03", "Mizutama Bonded", true, null, true, true, false, -70, 3L);

        List<BleCandidate> all = registry.getAllSorted();
        assertEquals(3, all.size());
        assertEquals("00:00:00:00:00:03", all.get(0).getAddress());
        assertEquals("00:00:00:00:00:02", all.get(1).getAddress());
        assertEquals("00:00:00:00:00:01", all.get(2).getAddress());
    }

    @Test
    public void sanitizesBidiAndControlCharactersWhilePreservingEmojiAndJapanese() {
        String raw = "\u202E水玉\t\nリモコン\u2066\u200F \uD83D\uDC4D\uD83C\uDFFD \uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67 \u2764\uFE0F\u0007";
        String clean = BleCandidate.normalizeName(raw);
        assertEquals("水玉 リモコン \uD83D\uDC4D\uD83C\uDFFD \uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67 \u2764\uFE0F", clean);
    }

    @Test
    public void preservesFullerCachedNameWhenAdvertisedNameIsShortenedPrefix() {
        CandidateRegistry registry = new CandidateRegistry();
        registry.upsert("00:00:00:00:00:99", "Miz", false, "Mizutama", false, false, true, -50, 100L);
        BleCandidate c = registry.findByAddress("00:00:00:00:00:99");
        assertEquals("Mizutama", c.getDisplayName());
        assertFalse(c.isAdvertisedName());
        assertTrue(c.isMizutamaName());
    }
}
