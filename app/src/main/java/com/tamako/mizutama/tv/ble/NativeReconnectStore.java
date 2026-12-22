package com.tamako.mizutama.tv.ble;

import android.content.Context;
import android.content.SharedPreferences;

import com.tamako.mizutama.tv.core.NativeReconnectPolicy;
import com.tamako.mizutama.tv.core.NativeReconnectPolicy.SuppressionState;
import com.tamako.mizutama.tv.core.NativeReconnectState.LastResult;
import com.tamako.mizutama.tv.core.NativeReconnectState.TriggerSource;

/**
 * Private SharedPreferences store for minimal native reconnect configuration and
 * generation-bound suppression state.
 * Stores only enabled flag, selected normalized MAC address (cleared when disabled),
 * opaque generation/scanGeneration counters, minimal monotonic suppression state,
 * and last non-identifying result/trigger enums.
 * Never stores device names, keys, or scan history.
 */
public final class NativeReconnectStore {
    private static final String PREFS_NAME = "native_reconnect_prefs";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_TARGET_ADDRESS = "target_address";
    private static final String KEY_GENERATION = "generation";
    private static final String KEY_SCAN_GENERATION = "scan_generation";
    private static final String KEY_NEXT_SCAN_GENERATION = "next_scan_generation";
    private static final String KEY_LAST_RESULT = "last_result";
    private static final String KEY_LAST_DETAIL_CODE = "last_detail_code";
    private static final String KEY_LAST_TRIGGER = "last_trigger";

    private static final String KEY_SUPPRESSION_GENERATION = "suppression_generation";
    private static final String KEY_ACL_ARMED = "acl_armed";
    private static final String KEY_LAST_ATTEMPT_AT_MS = "last_attempt_at_ms";
    private static final String KEY_LAST_ACL_EVENT_AT_MS = "last_acl_event_at_ms";
    private static final String KEY_LAST_CLOCK_MS = "last_clock_ms";
    private static final String KEY_MATCH_LOST_SUPPORTED = "match_lost_supported";
    private static final String KEY_PEER_LOST_SINCE_LAST_SCAN = "peer_lost_since_last_scan";
    private static final String KEY_FIRST_MATCH_CONSUMED = "first_match_consumed";

    public static final class Snapshot {
        public final boolean enabled;
        public final String targetAddress;
        public final long generation;
        public final long scanGeneration;
        public final long nextScanGeneration;
        public final LastResult lastResult;
        public final int lastDetailCode;
        public final SuppressionState suppression;

        Snapshot(boolean enabled, String targetAddress, long generation,
                 long scanGeneration, long nextScanGeneration,
                 LastResult lastResult, int lastDetailCode,
                 SuppressionState suppression) {
            this.enabled = enabled;
            this.targetAddress = targetAddress;
            this.generation = generation;
            this.scanGeneration = scanGeneration;
            this.nextScanGeneration = nextScanGeneration;
            this.lastResult = lastResult;
            this.lastDetailCode = lastDetailCode;
            this.suppression = suppression;
        }
    }

    private final SharedPreferences prefs;

    public NativeReconnectStore(Context context) {
        this.prefs = context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    static boolean isEnabledFast(Context context) {
        if (context == null) {
            return false;
        }
        try {
            return context.getApplicationContext()
                    .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .getBoolean(KEY_ENABLED, false);
        } catch (RuntimeException e) {
            return false;
        }
    }

    public Snapshot load() {
        boolean enabled = safeGetBoolean(KEY_ENABLED, false);
        String address = safeGetString(KEY_TARGET_ADDRESS, null);
        long generation = Math.max(0L, safeGetLong(KEY_GENERATION, 0L));
        long scanGeneration = Math.max(0L, safeGetLong(KEY_SCAN_GENERATION, 0L));
        long nextScanGeneration = Math.max(scanGeneration, Math.max(0L, safeGetLong(KEY_NEXT_SCAN_GENERATION, 0L)));
        LastResult lastResult = parseLastResult(safeGetString(KEY_LAST_RESULT, null));
        int detailCode = safeGetInt(KEY_LAST_DETAIL_CODE, 0);

        SuppressionState suppression = null;
        if (prefs.contains(KEY_SUPPRESSION_GENERATION)) {
            long suppGen = Math.max(0L, safeGetLong(KEY_SUPPRESSION_GENERATION, -1L));
            boolean aclArmed = safeGetBoolean(KEY_ACL_ARMED, false);
            long lastAttemptAtMs = safeGetLong(KEY_LAST_ATTEMPT_AT_MS, NativeReconnectPolicy.UNSET);
            long lastAclEventAtMs = safeGetLong(KEY_LAST_ACL_EVENT_AT_MS, NativeReconnectPolicy.UNSET);
            long lastClockMs = safeGetLong(KEY_LAST_CLOCK_MS, NativeReconnectPolicy.UNSET);
            boolean matchLostSupported = safeGetBoolean(KEY_MATCH_LOST_SUPPORTED, false);
            boolean peerLost = safeGetBoolean(KEY_PEER_LOST_SINCE_LAST_SCAN, false);
            boolean firstMatchConsumed = safeGetBoolean(KEY_FIRST_MATCH_CONSUMED, false);
            TriggerSource lastTrigger = parseTriggerSource(safeGetString(KEY_LAST_TRIGGER, null));
            suppression = new SuppressionState(
                    suppGen,
                    aclArmed,
                    lastAttemptAtMs,
                    lastAclEventAtMs,
                    lastClockMs,
                    matchLostSupported,
                    peerLost,
                    firstMatchConsumed,
                    lastTrigger
            );
        }
        return new Snapshot(enabled, address, generation, scanGeneration, nextScanGeneration,
                lastResult, detailCode, suppression);
    }

    public void saveEnabled(String normalizedAddress, long generation, long scanGeneration,
                            long nextScanGeneration, LastResult lastResult, int detailCode,
                            SuppressionState suppression) {
        SharedPreferences.Editor editor = prefs.edit()
                .putBoolean(KEY_ENABLED, true)
                .putString(KEY_TARGET_ADDRESS, normalizedAddress)
                .putLong(KEY_GENERATION, Math.max(0L, generation))
                .putLong(KEY_SCAN_GENERATION, Math.max(0L, scanGeneration))
                .putLong(KEY_NEXT_SCAN_GENERATION, Math.max(0L, nextScanGeneration))
                .putString(KEY_LAST_RESULT, safeResultName(lastResult))
                .putInt(KEY_LAST_DETAIL_CODE, detailCode);
        putSuppression(editor, suppression);
        editor.commit();
    }

    public void saveDisabled(long generation, long nextScanGeneration, LastResult lastResult, int detailCode) {
        prefs.edit()
                .putBoolean(KEY_ENABLED, false)
                .remove(KEY_TARGET_ADDRESS)
                .putLong(KEY_GENERATION, Math.max(0L, generation))
                .remove(KEY_SCAN_GENERATION)
                .putLong(KEY_NEXT_SCAN_GENERATION, Math.max(0L, nextScanGeneration))
                .putString(KEY_LAST_RESULT, safeResultName(lastResult))
                .putInt(KEY_LAST_DETAIL_CODE, detailCode)
                .remove(KEY_LAST_TRIGGER)
                .remove(KEY_SUPPRESSION_GENERATION)
                .remove(KEY_ACL_ARMED)
                .remove(KEY_LAST_ATTEMPT_AT_MS)
                .remove(KEY_LAST_ACL_EVENT_AT_MS)
                .remove(KEY_LAST_CLOCK_MS)
                .remove(KEY_MATCH_LOST_SUPPORTED)
                .remove(KEY_PEER_LOST_SINCE_LAST_SCAN)
                .remove(KEY_FIRST_MATCH_CONSUMED)
                .commit();
    }

    public void saveScanState(long scanGeneration, long nextScanGeneration,
                              SuppressionState suppression, LastResult lastResult, int detailCode,
                              boolean writeOutcome) {
        SharedPreferences.Editor editor = prefs.edit()
                .putLong(KEY_SCAN_GENERATION, Math.max(0L, scanGeneration))
                .putLong(KEY_NEXT_SCAN_GENERATION, Math.max(0L, nextScanGeneration));
        putSuppression(editor, suppression);
        if (writeOutcome) {
            editor.putString(KEY_LAST_RESULT, safeResultName(lastResult))
                    .putInt(KEY_LAST_DETAIL_CODE, detailCode);
        }
        editor.apply();
    }

    /**
     * Synchronously commits suppression state (e.g. immediately BEFORE connectGatt(),
     * on MATCH_LOST, or after system/radio reset) so process death cannot lose latches.
     *
     * @return true if the synchronous commit succeeded.
     */
    public boolean commitSuppressionAndOutcome(SuppressionState suppression, LastResult lastResult, int detailCode) {
        SharedPreferences.Editor editor = prefs.edit();
        putSuppression(editor, suppression);
        if (lastResult != null) {
            editor.putString(KEY_LAST_RESULT, safeResultName(lastResult))
                    .putInt(KEY_LAST_DETAIL_CODE, detailCode);
        }
        try {
            return editor.commit();
        } catch (RuntimeException e) {
            return false;
        }
    }

    public void saveLastResult(LastResult lastResult, int detailCode, SuppressionState suppression) {
        SharedPreferences.Editor editor = prefs.edit()
                .putString(KEY_LAST_RESULT, safeResultName(lastResult))
                .putInt(KEY_LAST_DETAIL_CODE, detailCode);
        putSuppression(editor, suppression);
        editor.apply();
    }

    private static void putSuppression(SharedPreferences.Editor editor, SuppressionState s) {
        if (s == null) {
            return;
        }
        editor.putLong(KEY_SUPPRESSION_GENERATION, s.generation)
                .putBoolean(KEY_ACL_ARMED, s.aclArmed)
                .putLong(KEY_LAST_ATTEMPT_AT_MS, s.lastAttemptAtMs)
                .putLong(KEY_LAST_ACL_EVENT_AT_MS, s.lastAclEventAtMs)
                .putLong(KEY_LAST_CLOCK_MS, s.lastClockMs)
                .putBoolean(KEY_MATCH_LOST_SUPPORTED, s.matchLostSupported)
                .putBoolean(KEY_PEER_LOST_SINCE_LAST_SCAN, s.peerLostSinceLastScan)
                .putBoolean(KEY_FIRST_MATCH_CONSUMED, s.firstMatchConsumed)
                .putString(KEY_LAST_TRIGGER, safeTriggerName(s.lastTrigger));
    }

    private boolean safeGetBoolean(String key, boolean fallback) {
        try {
            return prefs.getBoolean(key, fallback);
        } catch (ClassCastException e) {
            return fallback;
        }
    }

    private String safeGetString(String key, String fallback) {
        try {
            return prefs.getString(key, fallback);
        } catch (ClassCastException e) {
            return fallback;
        }
    }

    private long safeGetLong(String key, long fallback) {
        try {
            return prefs.getLong(key, fallback);
        } catch (ClassCastException e) {
            return fallback;
        }
    }

    private int safeGetInt(String key, int fallback) {
        try {
            return prefs.getInt(key, fallback);
        } catch (ClassCastException e) {
            return fallback;
        }
    }

    private static String safeResultName(LastResult result) {
        return result != null ? result.name() : LastResult.IDLE.name();
    }

    private static String safeTriggerName(TriggerSource source) {
        return source != null ? source.name() : TriggerSource.NONE.name();
    }

    private static LastResult parseLastResult(String raw) {
        if (raw == null || raw.isEmpty()) {
            return LastResult.IDLE;
        }
        try {
            return LastResult.valueOf(raw);
        } catch (IllegalArgumentException e) {
            return LastResult.IDLE;
        }
    }

    private static TriggerSource parseTriggerSource(String raw) {
        if (raw == null || raw.isEmpty()) {
            return TriggerSource.NONE;
        }
        try {
            return TriggerSource.valueOf(raw);
        } catch (IllegalArgumentException e) {
            return TriggerSource.NONE;
        }
    }
}
