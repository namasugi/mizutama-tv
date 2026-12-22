package com.tamako.mizutama.tv.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * In-memory per-session registry that deduplicates BLE advertisements by address,
 * preserves previously seen metadata across partial advertisements, and sorts
 * Mizutama/HID candidates first without discarding any discovered device.
 */
public final class CandidateRegistry {
    private static final Comparator<BleCandidate> ORDER = new Comparator<BleCandidate>() {
        @Override
        public int compare(BleCandidate a, BleCandidate b) {
            int rankDiff = Integer.compare(a.getRank(), b.getRank());
            if (rankDiff != 0) {
                return rankDiff;
            }
            int rssiDiff = Integer.compare(b.getRssi(), a.getRssi());
            if (rssiDiff != 0) {
                return rssiDiff;
            }
            return Long.compare(a.getSeenOrder(), b.getSeenOrder());
        }
    };

    private final Map<String, BleCandidate> byAddress = new LinkedHashMap<>();
    private long nextOrder = 0L;

    public synchronized void clear() {
        byAddress.clear();
        nextOrder = 0L;
    }

    public synchronized int count() {
        return byAddress.size();
    }

    public synchronized boolean isEmpty() {
        return byAddress.isEmpty();
    }

    public synchronized BleCandidate upsert(
            String rawAddress,
            String advertisedName,
            String cachedName,
            boolean hasHidService,
            boolean bonded,
            int rssi,
            long seenMs
    ) {
        return upsert(rawAddress, advertisedName, true, cachedName, hasHidService, bonded, true, rssi, seenMs);
    }

    public synchronized BleCandidate upsert(
            String rawAddress,
            String advertisedName,
            boolean advertisedNameComplete,
            String cachedName,
            boolean hasHidService,
            boolean bonded,
            boolean connectable,
            int rssi,
            long seenMs
    ) {
        String address = BleCandidate.normalizeAddress(rawAddress);
        if (address.isEmpty()) {
            return null;
        }
        String normAdv = BleCandidate.normalizeName(advertisedName);
        String normCached = BleCandidate.normalizeName(cachedName);

        BleCandidate existing = byAddress.get(address);
        if (existing == null) {
            BleCandidate created = new BleCandidate(
                    address,
                    normAdv,
                    normAdv != null && advertisedNameComplete,
                    normCached,
                    hasHidService,
                    bonded,
                    connectable,
                    rssi,
                    seenMs,
                    nextOrder++
            );
            byAddress.put(address, created);
            return created;
        }

        // Preserve complete or fuller advertised names when a subsequent packet is partial or shortened.
        String mergedAdv = existing.getAdvertisedName();
        boolean mergedAdvComplete = existing.isAdvertisedNameComplete();
        if (normAdv != null) {
            if (mergedAdv == null) {
                mergedAdv = normAdv;
                mergedAdvComplete = advertisedNameComplete;
            } else if (advertisedNameComplete) {
                mergedAdv = normAdv;
                mergedAdvComplete = true;
            } else if (!mergedAdvComplete && normAdv.length() >= mergedAdv.length()) {
                mergedAdv = normAdv;
                mergedAdvComplete = false;
            }
        }
        String mergedCached = (normCached != null) ? normCached : existing.getCachedName();
        boolean mergedHid = existing.hasHidService() || hasHidService;
        boolean mergedBonded = bonded; // Trust latest OS bond state reading.
        boolean mergedConnectable = existing.isConnectable() || connectable;
        int mergedRssi = (rssi != 0) ? rssi : existing.getRssi();
        long mergedSeen = Math.max(existing.getLastSeenMs(), seenMs);

        BleCandidate updated = new BleCandidate(
                address,
                mergedAdv,
                mergedAdvComplete,
                mergedCached,
                mergedHid,
                mergedBonded,
                mergedConnectable,
                mergedRssi,
                mergedSeen,
                existing.getSeenOrder()
        );
        byAddress.put(address, updated);
        return updated;
    }

    public synchronized void updateBonded(String rawAddress, boolean bonded) {
        String address = BleCandidate.normalizeAddress(rawAddress);
        BleCandidate existing = byAddress.get(address);
        if (existing == null || existing.isBonded() == bonded) {
            return;
        }
        byAddress.put(address, new BleCandidate(
                existing.getAddress(),
                existing.getAdvertisedName(),
                existing.isAdvertisedNameComplete(),
                existing.getCachedName(),
                existing.hasHidService(),
                bonded,
                existing.isConnectable(),
                existing.getRssi(),
                existing.getLastSeenMs(),
                existing.getSeenOrder()
        ));
    }

    public synchronized BleCandidate findByAddress(String rawAddress) {
        String address = BleCandidate.normalizeAddress(rawAddress);
        return byAddress.get(address);
    }

    public synchronized List<BleCandidate> getAllSorted() {
        List<BleCandidate> list = new ArrayList<>(byAddress.values());
        Collections.sort(list, ORDER);
        return list;
    }

    public synchronized List<BleCandidate> getPrimaryCandidates() {
        List<BleCandidate> all = getAllSorted();
        List<BleCandidate> primary = new ArrayList<>();
        for (BleCandidate c : all) {
            if (c.isRecommended()) {
                primary.add(c);
            }
        }
        return primary;
    }

    public synchronized List<BleCandidate> getOtherCandidates() {
        List<BleCandidate> all = getAllSorted();
        List<BleCandidate> others = new ArrayList<>();
        for (BleCandidate c : all) {
            if (!c.isRecommended()) {
                others.add(c);
            }
        }
        return others;
    }

    /**
     * Returns true if multiple discovered candidates share the same display name
     * (case-insensitive), signaling that the UI should show a short identifier.
     */
    public synchronized boolean hasDuplicateDisplayName(BleCandidate target) {
        if (target == null) {
            return false;
        }
        String name = target.getDisplayName();
        if (name == null) {
            return false;
        }
        String key = name.toLowerCase(Locale.ROOT);
        int matches = 0;
        for (BleCandidate c : byAddress.values()) {
            String other = c.getDisplayName();
            if (other != null && other.toLowerCase(Locale.ROOT).equals(key)) {
                matches++;
                if (matches > 1) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Computes counts per display name for batch UI rendering.
     */
    public synchronized Map<String, Integer> getDisplayNameCounts() {
        Map<String, Integer> counts = new HashMap<>();
        for (BleCandidate c : byAddress.values()) {
            String name = c.getDisplayName();
            if (name == null) {
                continue;
            }
            String key = name.toLowerCase(Locale.ROOT);
            Integer cur = counts.get(key);
            counts.put(key, cur == null ? 1 : cur + 1);
        }
        return counts;
    }
}
