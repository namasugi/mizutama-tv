package com.tamako.mizutama.tv.ble;

import android.annotation.TargetApi;
import android.app.PendingIntent;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.os.Parcelable;
import android.os.SystemClock;

import com.tamako.mizutama.tv.core.BleCandidate;
import com.tamako.mizutama.tv.core.HidUuidMatcher;
import com.tamako.mizutama.tv.core.NativeReconnectPolicy;
import com.tamako.mizutama.tv.core.NativeReconnectPolicy.DiscoveryDecision;
import com.tamako.mizutama.tv.core.NativeReconnectPolicy.ServiceChangedAction;
import com.tamako.mizutama.tv.core.NativeReconnectPolicy.SuppressionState;
import com.tamako.mizutama.tv.core.NativeReconnectState;
import com.tamako.mizutama.tv.core.NativeReconnectState.Availability;
import com.tamako.mizutama.tv.core.NativeReconnectState.DeviceType;
import com.tamako.mizutama.tv.core.NativeReconnectState.DisableReason;
import com.tamako.mizutama.tv.core.NativeReconnectState.LastResult;
import com.tamako.mizutama.tv.core.NativeReconnectState.PairedDeviceInfo;
import com.tamako.mizutama.tv.core.NativeReconnectState.Status;
import com.tamako.mizutama.tv.core.NativeReconnectState.TriggerDecision;
import com.tamako.mizutama.tv.core.NativeReconnectState.TriggerSource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Single app-wide coordinator for experimental native Bluetooth HID reconnect assistance (API 31+).
 *
 * Guardrails:
 * - No foreground/background Service, notifications, Jobs, Alarms, internet, or input relay.
 * - Disabled until explicit enable(address) with a strictly verified BOND_BONDED LE/DUAL device.
 * - PendingIntent low-power FIRST_MATCH (+ MATCH_LOST when supported) scan filtered by
 *   exact address AND HID service UUID (0x1812), fenced by a monotonic scanGeneration
 *   independent of config generation.
 * - Never writes characteristics/CCCD, never calls disconnect(), never loops reconnects.
 * - One-shot connectGatt(..., false, cb, TRANSPORT_LE) with 5s auto / 15s user-initiated hard
 *   total limit, 0.5s grace window for post-discovery onServiceChanged (max 1 rediscovery after
 *   initial discovery completes), and strictly single close()/PendingResult.finish().
 * - Never logs device addresses, names, or keys.
 */
public final class NativeReconnectController {
    static final String ACTION_SCAN_RESULT = "com.tamako.mizutama.tv.action.NATIVE_RECONNECT_SCAN";
    static final String EXTRA_GENERATION = "com.tamako.mizutama.tv.extra.GENERATION";
    static final String EXTRA_SCAN_GENERATION = "com.tamako.mizutama.tv.extra.SCAN_GENERATION";
    private static final String TOKEN_URI_PREFIX = "mizutama-reconnect://scan/";

    public interface StatusListener {
        void onStatusChanged(Status status);
    }

    interface AsyncTokenProvider {
        Runnable acquire();
    }

    private enum LookupStatus {
        FOUND,
        UNAVAILABLE,
        CONFIRMED_UNBONDED
    }

    private static final class TargetLookup {
        final LookupStatus status;
        final BluetoothDevice device;

        private TargetLookup(LookupStatus status, BluetoothDevice device) {
            this.status = status;
            this.device = device;
        }

        static TargetLookup found(BluetoothDevice device) {
            return new TargetLookup(LookupStatus.FOUND, device);
        }

        static TargetLookup unavailable() {
            return new TargetLookup(LookupStatus.UNAVAILABLE, null);
        }

        static TargetLookup confirmedUnbonded() {
            return new TargetLookup(LookupStatus.CONFIRMED_UNBONDED, null);
        }
    }

    private static final class GattSession {
        final long generation;
        final long attemptId;
        final Runnable finishAsync;
        final AtomicBoolean finished = new AtomicBoolean(false);
        Runnable timeoutRunnable;
        Runnable graceRunnable;
        volatile BluetoothGatt gatt;

        GattSession(long generation, long attemptId, Runnable finishAsync) {
            this.generation = generation;
            this.attemptId = attemptId;
            this.finishAsync = finishAsync;
        }
    }

    private static volatile NativeReconnectController instance;

    private final Context appContext;
    private final Handler mainHandler;
    private final NativeReconnectStore store;
    private final NativeReconnectPolicy policy;
    private final Object lock = new Object();
    private final CopyOnWriteArrayList<StatusListener> listeners = new CopyOnWriteArrayList<>();

    private long registeredScanGeneration;
    private long nextScanGeneration;
    private GattSession activeSession;

    public static NativeReconnectController getInstance(Context context) {
        NativeReconnectController existing = instance;
        if (existing != null) {
            return existing;
        }
        synchronized (NativeReconnectController.class) {
            if (instance == null) {
                instance = new NativeReconnectController(context.getApplicationContext());
            }
            return instance;
        }
    }

    private NativeReconnectController(Context appContext) {
        this.appContext = appContext;
        this.mainHandler = new Handler(Looper.getMainLooper());
        this.store = new NativeReconnectStore(appContext);
        this.policy = new NativeReconnectPolicy();
        restorePersistedState();
    }

    private void restorePersistedState() {
        NativeReconnectStore.Snapshot snap = store.load();
        boolean normalizedRequesting;
        boolean shouldEnableBtReceiver;
        SuppressionState restoredSuppression;
        LastResult restoredResult;
        int restoredDetail;
        synchronized (lock) {
            this.registeredScanGeneration = snap.scanGeneration;
            this.nextScanGeneration = Math.max(snap.nextScanGeneration, snap.scanGeneration);
            this.policy.restore(
                    snap.enabled,
                    snap.targetAddress,
                    snap.generation,
                    snap.lastResult,
                    snap.lastDetailCode,
                    snap.suppression
            );
            normalizedRequesting = (snap.lastResult == LastResult.REQUESTING && policy.isEnabled());
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                    && policy.isEnabled()
                    && snap.scanGeneration > 0L
                    && findExistingScanPendingIntent(snap.scanGeneration) != null) {
                policy.setScanRegistrationState(true, snap.scanGeneration, policy.isMatchLostSupported(), 0);
            } else {
                this.registeredScanGeneration = 0L;
            }
            shouldEnableBtReceiver = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && policy.isEnabled());
            restoredSuppression = policy.exportSuppression();
            restoredResult = policy.getLastResult();
            restoredDetail = policy.getLastDetailCode();
        }
        if (normalizedRequesting) {
            store.commitSuppressionAndOutcome(restoredSuppression, restoredResult, restoredDetail);
        }
        setBluetoothReceiverEnabled(appContext, shouldEnableBtReceiver);
    }

    static void setBluetoothReceiverEnabled(Context context, boolean enable) {
        if (context == null) {
            return;
        }
        try {
            Context app = context.getApplicationContext();
            PackageManager pm = app.getPackageManager();
            ComponentName component = new ComponentName(app, NativeReconnectBluetoothReceiver.class);
            int current = pm.getComponentEnabledSetting(component);
            if (enable) {
                if (current == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) {
                    return;
                }
                pm.setComponentEnabledSetting(
                        component,
                        PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                        PackageManager.DONT_KILL_APP
                );
            } else {
                // Manifest default is android:enabled="false".
                if (current == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                        || current == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT) {
                    return;
                }
                pm.setComponentEnabledSetting(
                        component,
                        PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                        PackageManager.DONT_KILL_APP
                );
            }
        } catch (RuntimeException ignored) {
            // Best-effort component state toggle; never crash on package manager races.
        }
    }

    boolean isEnabledForReceiver() {
        synchronized (lock) {
            return policy.isEnabled();
        }
    }

    // -------------------------------------------------------------------------
    // Public API for TV setup UI
    // -------------------------------------------------------------------------

    public void addStatusListener(StatusListener listener) {
        if (listener != null) {
            listeners.addIfAbsent(listener);
        }
    }

    public void removeStatusListener(StatusListener listener) {
        if (listener != null) {
            listeners.remove(listener);
        }
    }

    /**
     * Lists currently BOND_BONDED LE/DUAL devices verified directly from adapter.getBondedDevices().
     * Returns an empty list on API < 31, missing permissions, or Bluetooth off.
     * Never auto-selects any device.
     */
    public List<PairedDeviceInfo> listEligibleDevices() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return Collections.emptyList();
        }
        if (!BleSupport.hasBleFeature(appContext) || !BleSupport.hasConnectPermission(appContext)) {
            return Collections.emptyList();
        }
        BluetoothAdapter adapter = BleSupport.getAdapter(appContext);
        if (!isAdapterStateOn(adapter)) {
            return Collections.emptyList();
        }
        Set<BluetoothDevice> bonded;
        try {
            bonded = adapter.getBondedDevices();
        } catch (RuntimeException e) {
            return Collections.emptyList();
        }
        if (bonded == null || bonded.isEmpty()) {
            return Collections.emptyList();
        }
        List<PairedDeviceInfo> out = new ArrayList<>();
        for (BluetoothDevice device : bonded) {
            if (!isVerifiedBondedLeOrDual(device)) {
                continue;
            }
            String addr = readDeviceAddress(device);
            if (addr == null) {
                continue;
            }
            DeviceType type = readDeviceType(device);
            if (type == null) {
                continue;
            }
            String name = BleSupport.readCachedName(appContext, device);
            out.add(new PairedDeviceInfo(addr, name, type));
        }
        return Collections.unmodifiableList(out);
    }

    /**
     * Returns an immutable status snapshot suitable for UI rendering.
     */
    public Status getStatus() {
        Availability availability = checkAvailability();
        synchronized (lock) {
            return policy.buildStatus(availability);
        }
    }

    /**
     * Enables reconnect assistance for the single explicitly chosen bonded LE/DUAL device.
     * Refuses to enable if API < 31, permissions are missing, Bluetooth is off, or target is unavailable.
     */
    public Status enable(String targetAddress) {
        Availability availability = checkAvailability();
        if (isHardUnavailable(availability)) {
            return buildStatusWithNoChange(availability);
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return buildStatusWithNoChange(Availability.UNSUPPORTED_OS);
        }

        BluetoothAdapter adapter = BleSupport.getAdapter(appContext);
        TargetLookup lookup = lookupTargetDevice(adapter, targetAddress);
        if (lookup.status != LookupStatus.FOUND || lookup.device == null) {
            return buildStatusWithNoChange(availability);
        }

        String normalized = readDeviceAddress(lookup.device);
        if (normalized == null) {
            return buildStatusWithNoChange(availability);
        }

        long previousScanGen;
        long newGen;
        long currentNextScanGen;
        SuppressionState initialSuppression;
        GattSession toAbort;
        synchronized (lock) {
            previousScanGen = registeredScanGeneration;
            toAbort = activeSession;
            activeSession = null;
            newGen = policy.enable(normalized, nowMs());
            registeredScanGeneration = 0L;
            currentNextScanGen = nextScanGeneration;
            initialSuppression = policy.exportSuppression();
        }

        abortSession(toAbort);
        stopScanByGeneration(previousScanGen);

        store.saveEnabled(normalized, newGen, 0L, currentNextScanGen, LastResult.IDLE, 0, initialSuppression);
        setBluetoothReceiverEnabled(appContext, true);
        registerScanForCurrentState(adapter, normalized, newGen);

        Status status = getStatus();
        notifyListeners(status);
        return status;
    }

    /**
     * Disables reconnect assistance and clears the stored target device and suppression state.
     * Always succeeds even when Bluetooth is off or permissions were revoked.
     */
    public Status disable() {
        long previousScanGen;
        long newGen;
        long currentNextScanGen;
        GattSession toAbort;
        synchronized (lock) {
            previousScanGen = registeredScanGeneration;
            toAbort = activeSession;
            activeSession = null;
            registeredScanGeneration = 0L;
            currentNextScanGen = nextScanGeneration;
            newGen = policy.disable(DisableReason.USER_DISABLED, LastResult.IDLE);
        }

        abortSession(toAbort);
        stopScanByGeneration(previousScanGen);
        store.saveDisabled(newGen, currentNextScanGen, LastResult.IDLE, 0);
        setBluetoothReceiverEnabled(appContext, false);

        Status status = getStatus();
        notifyListeners(status);
        return status;
    }

    /**
     * Re-validates and restores scan registration ONLY if already enabled.
     * Clears target only when confirmed unbonded; temporary read failures keep configuration intact.
     * Never auto-enables, never requests permissions, never launches UI.
     */
    public Status reconcileIfEnabled() {
        return reconcileInternal(false);
    }

    /**
     * Executes a single user-initiated assist check against the currently enabled bonded device.
     * Rate-limited and never loops.
     */
    public Status tryManualReconnect() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return buildStatusWithNoChange(Availability.UNSUPPORTED_OS);
        }
        Availability availability = checkAvailability();
        if (isHardUnavailable(availability)) {
            return buildStatusWithNoChange(availability);
        }

        String target;
        long gen;
        synchronized (lock) {
            if (!policy.isEnabled() || policy.getTargetAddress() == null) {
                return policy.buildStatus(availability);
            }
            target = policy.getTargetAddress();
            gen = policy.getGeneration();
        }

        BluetoothAdapter adapter = BleSupport.getAdapter(appContext);
        TargetLookup lookup = lookupTargetDevice(adapter, target);
        if (lookup.status == LookupStatus.CONFIRMED_UNBONDED) {
            disableDueToUnbonded(gen);
            return getStatus();
        }
        if (lookup.status != LookupStatus.FOUND || lookup.device == null) {
            return getStatus();
        }

        startOneShotAttemptIfAllowed(TriggerSource.MANUAL, lookup.device, gen, null, true);
        return getStatus();
    }

    // -------------------------------------------------------------------------
    // Receiver entry points (API 31+)
    // -------------------------------------------------------------------------

    void onSystemRestart() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return;
        }
        resetAnchorsAndReconcile();
    }

    void onPackageReplaced() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return;
        }
        boolean enabled;
        synchronized (lock) {
            enabled = policy.isEnabled();
        }
        if (!enabled) {
            setBluetoothReceiverEnabled(appContext, false);
            return;
        }
        // Keep suppression latches across app updates; only ensure receiver & scan registration.
        setBluetoothReceiverEnabled(appContext, true);
        reconcileInternal(true);
    }

    void handleAdapterStateChanged(Intent intent) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || intent == null) {
            return;
        }
        int state;
        try {
            state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
        } catch (RuntimeException e) {
            return;
        }
        if (state == BluetoothAdapter.STATE_TURNING_OFF || state == BluetoothAdapter.STATE_OFF) {
            long previousScanGen;
            long currentNextScanGen;
            SuppressionState suppression;
            GattSession toAbort;
            boolean wasEnabled;
            synchronized (lock) {
                wasEnabled = policy.isEnabled();
                if (!wasEnabled) {
                    return;
                }
                previousScanGen = registeredScanGeneration;
                toAbort = activeSession;
                activeSession = null;
                registeredScanGeneration = 0L;
                currentNextScanGen = nextScanGeneration;
                policy.invalidateScanRegistration();
                policy.onAttemptAborted(LastResult.CANCELLED);
                suppression = policy.exportSuppression();
            }
            abortSession(toAbort);
            stopScanByGeneration(previousScanGen);
            store.saveScanState(0L, currentNextScanGen, suppression, null, 0, false);
            notifyListeners(getStatus());
        } else if (state == BluetoothAdapter.STATE_ON) {
            resetAnchorsAndReconcile();
        }
    }

    private void resetAnchorsAndReconcile() {
        long previousScanGen;
        GattSession toAbort;
        SuppressionState suppression;
        LastResult lastResult;
        int lastDetail;
        boolean enabled;
        synchronized (lock) {
            enabled = policy.isEnabled();
            if (!enabled) {
                previousScanGen = 0L;
                toAbort = null;
                suppression = null;
                lastResult = LastResult.IDLE;
                lastDetail = 0;
            } else {
                previousScanGen = registeredScanGeneration;
                toAbort = activeSession;
                activeSession = null;
                registeredScanGeneration = 0L;
                policy.onSystemClockOrRadioReset(nowMs());
                suppression = policy.exportSuppression();
                lastResult = policy.getLastResult();
                lastDetail = policy.getLastDetailCode();
            }
        }
        if (!enabled) {
            setBluetoothReceiverEnabled(appContext, false);
            return;
        }
        abortSession(toAbort);
        stopScanByGeneration(previousScanGen);
        store.commitSuppressionAndOutcome(suppression, lastResult, lastDetail);
        setBluetoothReceiverEnabled(appContext, true);
        reconcileInternal(true);
    }

    void handleBondStateChanged(Intent intent) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || intent == null) {
            return;
        }
        String target;
        long gen;
        synchronized (lock) {
            if (!policy.isEnabled() || policy.getTargetAddress() == null) {
                return;
            }
            target = policy.getTargetAddress();
            gen = policy.getGeneration();
        }

        BluetoothDevice device = readDeviceExtra(intent);
        int bondState;
        int previousBondState;
        try {
            bondState = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR);
            previousBondState = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.ERROR);
        } catch (RuntimeException e) {
            return;
        }
        if (device == null) {
            return;
        }
        String addr = readDeviceAddress(device);
        if (addr == null || !target.equals(addr)) {
            return;
        }
        if (bondState != BluetoothDevice.BOND_NONE) {
            return;
        }
        // Only treat protected BOND_NONE as confirmed unbond when permission and ON adapter are confirmed
        // and it represents an actual transition away from a bonded/bonding/unknown state.
        if (previousBondState == BluetoothDevice.BOND_NONE) {
            return;
        }
        if (!BleSupport.hasConnectPermission(appContext)) {
            return;
        }
        BluetoothAdapter adapter = BleSupport.getAdapter(appContext);
        if (!isAdapterStateOn(adapter)) {
            return;
        }
        disableDueToUnbonded(gen);
    }

    @TargetApi(Build.VERSION_CODES.S)
    void handleScanIntent(Intent intent, AsyncTokenProvider asyncProvider) {
        if (intent == null) {
            return;
        }
        long eventGen;
        long eventScanGen;
        int callbackType;
        int errorCode;
        try {
            eventGen = intent.getLongExtra(EXTRA_GENERATION, -1L);
            eventScanGen = intent.getLongExtra(EXTRA_SCAN_GENERATION, -1L);
            callbackType = intent.getIntExtra(BluetoothLeScanner.EXTRA_CALLBACK_TYPE, -1);
            errorCode = intent.getIntExtra(BluetoothLeScanner.EXTRA_ERROR_CODE, 0);
        } catch (RuntimeException e) {
            return;
        }

        String target;
        synchronized (lock) {
            if (!policy.isValidScanGeneration(eventGen, eventScanGen) || policy.getTargetAddress() == null) {
                return;
            }
            target = policy.getTargetAddress();
        }

        if (errorCode != 0) {
            long currentNextScanGen;
            SuppressionState suppression;
            synchronized (lock) {
                if (!policy.isValidScanGeneration(eventGen, eventScanGen)) {
                    return;
                }
                policy.markScanFailed(errorCode);
                registeredScanGeneration = 0L;
                currentNextScanGen = nextScanGeneration;
                suppression = policy.exportSuppression();
            }
            stopScanByGeneration(eventScanGen);
            store.saveScanState(0L, currentNextScanGen, suppression, LastResult.ACL_ONLY_MONITORING, errorCode, true);
            notifyListeners(getStatus());
            return;
        }

        if (callbackType == ScanSettings.CALLBACK_TYPE_MATCH_LOST) {
            ArrayList<ScanResult> results = readScanResultsExtra(intent);
            if (containsMatchingAddress(results, target)) {
                SuppressionState suppression = null;
                boolean recorded;
                synchronized (lock) {
                    recorded = policy.onScanLost(target, eventGen, nowMs());
                    if (recorded) {
                        suppression = policy.exportSuppression();
                    }
                }
                if (recorded) {
                    store.commitSuppressionAndOutcome(suppression, null, 0);
                }
            }
            return;
        }

        if (callbackType != ScanSettings.CALLBACK_TYPE_FIRST_MATCH) {
            return;
        }

        ArrayList<ScanResult> results = readScanResultsExtra(intent);
        if (!containsMatchingConnectableHidAddress(results, target)) {
            return;
        }

        if (!hasRequiredPermissions()) {
            markPermissionDenied();
            return;
        }

        BluetoothAdapter adapter = BleSupport.getAdapter(appContext);
        if (!isAdapterStateOn(adapter)) {
            return;
        }

        TargetLookup lookup = lookupTargetDevice(adapter, target);
        if (lookup.status == LookupStatus.CONFIRMED_UNBONDED) {
            disableDueToUnbonded(eventGen);
            return;
        }
        if (lookup.status != LookupStatus.FOUND || lookup.device == null) {
            return;
        }

        startOneShotAttemptIfAllowed(TriggerSource.SCAN_FIRST_MATCH, lookup.device, eventGen, asyncProvider, false);
    }

    @TargetApi(Build.VERSION_CODES.S)
    void handleAclConnected(Intent intent, AsyncTokenProvider asyncProvider) {
        if (intent == null) {
            return;
        }
        String target;
        long gen;
        synchronized (lock) {
            if (!policy.isEnabled() || policy.getTargetAddress() == null) {
                return;
            }
            target = policy.getTargetAddress();
            gen = policy.getGeneration();
        }

        int transport = BluetoothDevice.TRANSPORT_AUTO;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                transport = intent.getIntExtra(BluetoothDevice.EXTRA_TRANSPORT, BluetoothDevice.TRANSPORT_AUTO);
            } catch (RuntimeException e) {
                return;
            }
        }
        if (transport == BluetoothDevice.TRANSPORT_BREDR) {
            return;
        }

        BluetoothDevice device = readDeviceExtra(intent);
        String addr = readDeviceAddress(device);
        if (addr == null || !target.equals(addr)) {
            return;
        }

        if (!hasRequiredPermissions()) {
            markPermissionDenied();
            return;
        }

        BluetoothAdapter adapter = BleSupport.getAdapter(appContext);
        if (!isAdapterStateOn(adapter)) {
            return;
        }

        TargetLookup lookup = lookupTargetDevice(adapter, target);
        if (lookup.status == LookupStatus.CONFIRMED_UNBONDED) {
            disableDueToUnbonded(gen);
            return;
        }
        if (lookup.status != LookupStatus.FOUND || lookup.device == null) {
            return;
        }

        startOneShotAttemptIfAllowed(TriggerSource.ACL_CONNECTED, lookup.device, gen, asyncProvider, false);
    }

    void handleAclDisconnected(Intent intent) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || intent == null) {
            return;
        }
        BluetoothDevice device = readDeviceExtra(intent);
        String addr = readDeviceAddress(device);
        if (addr == null) {
            return;
        }
        synchronized (lock) {
            policy.onAclDisconnected(addr, nowMs());
        }
    }

    // -------------------------------------------------------------------------
    // Internal reconcile, scan registration, and one-shot GATT lifecycle
    // -------------------------------------------------------------------------

    private Status reconcileInternal(boolean forceReregister) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return buildStatusWithNoChange(Availability.UNSUPPORTED_OS);
        }

        String target;
        long gen;
        long oldScanGen;
        synchronized (lock) {
            if (!policy.isEnabled() || policy.getTargetAddress() == null) {
                return policy.buildStatus(checkAvailability());
            }
            target = policy.getTargetAddress();
            gen = policy.getGeneration();
            oldScanGen = registeredScanGeneration;
        }

        setBluetoothReceiverEnabled(appContext, true);

        Availability availability = checkAvailability();
        if (availability == Availability.NO_BLE_FEATURE) {
            synchronized (lock) {
                policy.markUnavailable(LastResult.UNAVAILABLE, 0);
            }
            notifyListeners(getStatus());
            return getStatus();
        }
        if (availability == Availability.MISSING_PERMISSION) {
            markPermissionDenied();
            return getStatus();
        }
        if (availability == Availability.BLUETOOTH_OFF) {
            synchronized (lock) {
                policy.invalidateScanRegistration();
            }
            notifyListeners(getStatus());
            return getStatus();
        }

        BluetoothAdapter adapter = BleSupport.getAdapter(appContext);
        TargetLookup lookup = lookupTargetDevice(adapter, target);
        if (lookup.status == LookupStatus.CONFIRMED_UNBONDED) {
            disableDueToUnbonded(gen);
            return getStatus();
        }
        if (lookup.status != LookupStatus.FOUND) {
            // Temporary read failure (null/empty bonded list, unknown type, or adapter transition):
            // keep user configuration intact and avoid starting a new scan.
            return getStatus();
        }

        if (!forceReregister
                && oldScanGen > 0L
                && findExistingScanPendingIntent(oldScanGen) != null) {
            boolean changed;
            synchronized (lock) {
                if (policy.getGeneration() == gen && policy.isEnabled()) {
                    changed = policy.setScanRegistrationState(
                            true, oldScanGen, policy.isMatchLostSupported(), 0);
                } else {
                    changed = false;
                }
            }
            if (changed) {
                notifyListeners(getStatus());
            }
            return getStatus();
        }

        stopScanByGeneration(oldScanGen);
        synchronized (lock) {
            if (registeredScanGeneration == oldScanGen) {
                registeredScanGeneration = 0L;
                policy.invalidateScanRegistration();
            }
        }
        registerScanForCurrentState(adapter, target, gen);
        Status status = getStatus();
        notifyListeners(status);
        return status;
    }

    @TargetApi(Build.VERSION_CODES.S)
    private void registerScanForCurrentState(BluetoothAdapter adapter, String normalizedAddress, long generation) {
        if (!hasRequiredPermissions()) {
            markPermissionDenied();
            return;
        }
        BluetoothLeScanner scanner = null;
        try {
            scanner = (adapter != null && isAdapterStateOn(adapter))
                    ? adapter.getBluetoothLeScanner()
                    : null;
        } catch (RuntimeException e) {
            scanner = null;
        }
        if (scanner == null) {
            long currentNextScanGen;
            boolean writeOutcome;
            LastResult result;
            int detail;
            SuppressionState suppression;
            synchronized (lock) {
                if (policy.getGeneration() != generation || !policy.isEnabled()) {
                    return;
                }
                registeredScanGeneration = 0L;
                writeOutcome = policy.setScanRegistrationState(false, 0L, false, -1);
                currentNextScanGen = nextScanGeneration;
                result = policy.getLastResult();
                detail = policy.getLastDetailCode();
                suppression = policy.exportSuppression();
            }
            store.saveScanState(0L, currentNextScanGen, suppression, result, detail, writeOutcome);
            return;
        }

        ScanFilter filter;
        try {
            filter = new ScanFilter.Builder()
                    .setDeviceAddress(normalizedAddress)
                    .setServiceUuid(ParcelUuid.fromString(HidUuidMatcher.HID_SERVICE_UUID_128))
                    .build();
        } catch (RuntimeException e) {
            long currentNextScanGen;
            SuppressionState suppression;
            synchronized (lock) {
                if (policy.getGeneration() != generation || !policy.isEnabled()) {
                    return;
                }
                registeredScanGeneration = 0L;
                policy.markScanFailed(-1);
                currentNextScanGen = nextScanGeneration;
                suppression = policy.exportSuppression();
            }
            store.saveScanState(0L, currentNextScanGen, suppression, LastResult.ACL_ONLY_MONITORING, -1, true);
            return;
        }

        long scanGeneration;
        synchronized (lock) {
            if (policy.getGeneration() != generation || !policy.isEnabled()) {
                return;
            }
            this.nextScanGeneration += 1L;
            scanGeneration = this.nextScanGeneration;
        }

        List<ScanFilter> filters = Collections.singletonList(filter);
        PendingIntent pi = createScanPendingIntent(generation, scanGeneration);
        if (pi == null) {
            long currentNextScanGen;
            SuppressionState suppression;
            synchronized (lock) {
                if (policy.getGeneration() != generation || !policy.isEnabled()) {
                    return;
                }
                registeredScanGeneration = 0L;
                policy.markScanFailed(-1);
                currentNextScanGen = nextScanGeneration;
                suppression = policy.exportSuppression();
            }
            store.saveScanState(0L, currentNextScanGen, suppression, LastResult.ACL_ONLY_MONITORING, -1, true);
            return;
        }

        // Try FIRST_MATCH | MATCH_LOST first. If unsupported, retry FIRST_MATCH alone (never ALL_MATCHES).
        int status = tryStartScan(scanner, filters,
                ScanSettings.CALLBACK_TYPE_FIRST_MATCH | ScanSettings.CALLBACK_TYPE_MATCH_LOST, pi);
        boolean matchLost = (status == 0);
        if (status == ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED || status == -1) {
            status = tryStartScan(scanner, filters, ScanSettings.CALLBACK_TYPE_FIRST_MATCH, pi);
        }

        boolean invalidated;
        boolean writeOutcome = false;
        long persistedScanGen = 0L;
        long currentNextScanGen;
        LastResult result = LastResult.IDLE;
        int detail = 0;
        SuppressionState suppression = null;
        synchronized (lock) {
            invalidated = (policy.getGeneration() != generation || !policy.isEnabled());
            currentNextScanGen = nextScanGeneration;
            if (!invalidated) {
                if (status == 0) {
                    registeredScanGeneration = scanGeneration;
                    persistedScanGen = scanGeneration;
                    writeOutcome = policy.setScanRegistrationState(true, scanGeneration, matchLost, 0);
                } else {
                    registeredScanGeneration = 0L;
                    persistedScanGen = 0L;
                    writeOutcome = policy.setScanRegistrationState(false, 0L, false, status);
                }
                result = policy.getLastResult();
                detail = policy.getLastDetailCode();
                suppression = policy.exportSuppression();
            }
        }

        if (invalidated) {
            safeStopScan(scanner, pi);
            cancelPendingIntent(pi);
            return;
        }

        if (status != 0) {
            cancelPendingIntent(pi);
        }
        store.saveScanState(persistedScanGen, currentNextScanGen, suppression, result, detail, writeOutcome);
    }

    @TargetApi(Build.VERSION_CODES.S)
    private int tryStartScan(BluetoothLeScanner scanner, List<ScanFilter> filters,
                             int callbackType, PendingIntent pi) {
        try {
            ScanSettings settings = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                    .setCallbackType(callbackType)
                    .build();
            return scanner.startScan(filters, settings, pi);
        } catch (SecurityException e) {
            return -2;
        } catch (RuntimeException e) {
            return -1;
        }
    }

    @TargetApi(Build.VERSION_CODES.S)
    private void startOneShotAttemptIfAllowed(TriggerSource source, BluetoothDevice verifiedDevice,
                                              long eventGeneration, AsyncTokenProvider asyncProvider,
                                              boolean userRequested) {
        if (!hasRequiredPermissions()) {
            markPermissionDenied();
            return;
        }
        BluetoothAdapter adapter = BleSupport.getAdapter(appContext);
        if (!isAdapterStateOn(adapter)) {
            return;
        }
        String address = readDeviceAddress(verifiedDevice);
        if (address == null) {
            return;
        }

        TriggerDecision decision;
        GattSession session;
        SuppressionState suppressionToCommit;
        synchronized (lock) {
            if (userRequested && source == TriggerSource.MANUAL) {
                decision = policy.evaluateUserRequestedCheck(address, nowMs(), eventGeneration);
            } else {
                decision = policy.evaluateTrigger(source, address, nowMs(), eventGeneration);
            }
            if (!decision.isAllowed()) {
                return;
            }
            suppressionToCommit = policy.exportSuppression();
            Runnable asyncFinish = asyncProvider != null ? asyncProvider.acquire() : null;
            session = new GattSession(decision.getGeneration(), decision.getAttemptId(), asyncFinish);
            activeSession = session;
        }

        // Persist consumed latch and monotonic anchors synchronously BEFORE calling connectGatt().
        boolean committed = store.commitSuppressionAndOutcome(suppressionToCommit, LastResult.REQUESTING, 0);
        if (!committed && source != TriggerSource.MANUAL) {
            finishSession(session, LastResult.CANCELLED, 0);
            return;
        }

        long remainingTimeoutMs;
        LastResult timeoutFallbackResult;
        int timeoutFallbackDetail;
        synchronized (lock) {
            if (activeSession != session || !policy.isCurrentAttempt(session.generation, session.attemptId)) {
                remainingTimeoutMs = -1L;
                timeoutFallbackResult = LastResult.CANCELLED;
                timeoutFallbackDetail = 0;
            } else {
                remainingTimeoutMs = policy.getRemainingTimeoutMs(session.generation, session.attemptId, nowMs());
                timeoutFallbackResult = policy.getTimeoutResult();
                timeoutFallbackDetail = policy.getTimeoutDetailCode();
            }
        }
        if (remainingTimeoutMs < 0L) {
            finishSession(session, LastResult.CANCELLED, 0);
            return;
        }
        if (remainingTimeoutMs == 0L) {
            finishSession(session, timeoutFallbackResult, timeoutFallbackDetail);
            return;
        }

        Runnable timeout = new Runnable() {
            @Override
            public void run() {
                LastResult timeoutResult;
                int timeoutDetail;
                synchronized (lock) {
                    timeoutResult = policy.getTimeoutResult();
                    timeoutDetail = policy.getTimeoutDetailCode();
                }
                finishSession(session, timeoutResult, timeoutDetail);
            }
        };
        session.timeoutRunnable = timeout;
        mainHandler.postDelayed(timeout, remainingTimeoutMs);

        notifyListeners(getStatus());

        if (!isSessionCurrent(session)) {
            finishSession(session, LastResult.CANCELLED, 0);
            return;
        }

        if (!hasRequiredPermissions()) {
            finishSession(session, LastResult.PERMISSION_DENIED, 0);
            return;
        }

        BluetoothGattCallback callback = createGattCallback(session);
        BluetoothGatt gatt;
        try {
            gatt = verifiedDevice.connectGatt(appContext, false, callback, BluetoothDevice.TRANSPORT_LE);
        } catch (SecurityException e) {
            finishSession(session, LastResult.PERMISSION_DENIED, 0);
            return;
        } catch (RuntimeException e) {
            finishSession(session, LastResult.CONNECT_FAILED, 0);
            return;
        }

        if (gatt == null) {
            finishSession(session, LastResult.CONNECT_FAILED, 0);
            return;
        }

        BluetoothGatt lateToClose = null;
        synchronized (session) {
            if (session.finished.get()) {
                lateToClose = gatt;
            } else {
                session.gatt = gatt;
            }
        }
        if (lateToClose != null) {
            safeCloseGatt(lateToClose);
        }
    }

    @TargetApi(Build.VERSION_CODES.S)
    private BluetoothGattCallback createGattCallback(final GattSession session) {
        return new BluetoothGattCallback() {
            @Override
            public void onConnectionStateChange(final BluetoothGatt gatt, final int status, final int newState) {
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        handleConnectionStateChange(session, gatt, status, newState);
                    }
                });
            }

            @Override
            public void onServicesDiscovered(final BluetoothGatt gatt, final int status) {
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        handleServicesDiscovered(session, gatt, status);
                    }
                });
            }

            @Override
            public void onServiceChanged(final BluetoothGatt gatt) {
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        handleServiceChanged(session, gatt);
                    }
                });
            }
        };
    }

    private boolean validateGattCallback(GattSession session, BluetoothGatt gatt, long nowMs) {
        if (!isSessionCurrent(session) || gatt == null) {
            return false;
        }
        synchronized (session) {
            if (session.finished.get()) {
                return false;
            }
            if (session.gatt != null && session.gatt != gatt) {
                // Ignore callbacks belonging to a different BluetoothGatt instance.
                return false;
            }
            if (session.gatt == null) {
                session.gatt = gatt;
            }
        }
        boolean timedOut;
        LastResult timeoutResult;
        int timeoutDetail;
        synchronized (lock) {
            timedOut = policy.isAttemptTimedOut(session.generation, session.attemptId, nowMs);
            timeoutResult = policy.getTimeoutResult();
            timeoutDetail = policy.getTimeoutDetailCode();
        }
        if (timedOut) {
            finishSession(session, timeoutResult, timeoutDetail);
            return false;
        }
        return true;
    }

    private void handleConnectionStateChange(GattSession session, BluetoothGatt gatt, int status, int newState) {
        if (!validateGattCallback(session, gatt, nowMs())) {
            return;
        }
        if (status != BluetoothGatt.GATT_SUCCESS) {
            boolean discovering;
            synchronized (lock) {
                discovering = policy.isDiscovering();
            }
            LastResult failureResult;
            if (discovering) {
                failureResult = (newState == BluetoothProfile.STATE_DISCONNECTED)
                        ? LastResult.DISCONNECTED_DURING_DISCOVERY
                        : LastResult.DISCOVERY_FAILED;
            } else {
                failureResult = NativeReconnectPolicy.classifyGattFailureStatus(status);
            }
            finishSession(session, failureResult, status);
            return;
        }
        if (newState == BluetoothProfile.STATE_CONNECTED) {
            boolean shouldDiscover;
            synchronized (lock) {
                shouldDiscover = policy.markDiscoverRequested(session.generation, session.attemptId);
            }
            if (!shouldDiscover) {
                return;
            }
            notifyListeners(getStatus());
            startDiscoverServices(session, gatt);
        } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
            boolean discovering;
            synchronized (lock) {
                discovering = policy.isDiscovering();
            }
            LastResult disconnectResult = discovering
                    ? LastResult.DISCONNECTED_DURING_DISCOVERY
                    : LastResult.CONNECT_FAILED;
            finishSession(session, disconnectResult, 0);
        }
    }

    private void handleServicesDiscovered(GattSession session, BluetoothGatt gatt, int status) {
        long now = nowMs();
        if (!validateGattCallback(session, gatt, now)) {
            return;
        }
        boolean gattSuccess = (status == BluetoothGatt.GATT_SUCCESS);
        LastResult roundResult;
        int roundDetail = gattSuccess ? 0 : status;
        if (gattSuccess) {
            boolean foundHid = false;
            try {
                List<BluetoothGattService> services = gatt.getServices();
                if (services != null) {
                    for (BluetoothGattService service : services) {
                        if (service != null && HidUuidMatcher.isHidUuid(service.getUuid())) {
                            foundHid = true;
                            break;
                        }
                    }
                }
            } catch (RuntimeException e) {
                finishSession(session, LastResult.DISCOVERY_FAILED, 0);
                return;
            }
            roundResult = foundHid ? LastResult.HID_SERVICE_FOUND : LastResult.HID_SERVICE_NOT_FOUND;
        } else {
            roundResult = LastResult.DISCOVERY_FAILED;
        }

        DiscoveryDecision decision;
        synchronized (lock) {
            decision = policy.onServicesDiscovered(
                    session.generation, session.attemptId, roundResult, roundDetail, gattSuccess, now);
        }
        switch (decision.step) {
            case IGNORE:
                return;
            case WAIT_GRACE:
                scheduleGraceFinish(session, decision.graceMs);
                return;
            case START_REDISCOVERY:
                cancelGraceTimer(session);
                startDiscoverServices(session, gatt);
                return;
            case FINISH:
                finishSession(session, decision.finishResult, decision.finishDetailCode);
                return;
            default:
                finishSession(session, roundResult, roundDetail);
                break;
        }
    }

    private void handleServiceChanged(GattSession session, BluetoothGatt gatt) {
        long now = nowMs();
        if (!validateGattCallback(session, gatt, now)) {
            return;
        }
        ServiceChangedAction action;
        LastResult timeoutResult;
        int timeoutDetail;
        synchronized (lock) {
            action = policy.onServiceChanged(session.generation, session.attemptId, now);
            timeoutResult = policy.getTimeoutResult();
            timeoutDetail = policy.getTimeoutDetailCode();
        }
        if (action == ServiceChangedAction.EXPIRED) {
            finishSession(session, timeoutResult, timeoutDetail);
            return;
        }
        if (action == ServiceChangedAction.START_REDISCOVERY) {
            cancelGraceTimer(session);
            startDiscoverServices(session, gatt);
        }
        // IGNORE and DEFER_UNTIL_DISCOVERY_DONE never start a second concurrent discoverServices().
    }

    private void startDiscoverServices(GattSession session, BluetoothGatt gatt) {
        if (!isSessionCurrent(session)) {
            return;
        }
        if (!BleSupport.hasConnectPermission(appContext)) {
            finishSession(session, LastResult.PERMISSION_DENIED, 0);
            return;
        }
        boolean started;
        try {
            started = gatt.discoverServices();
        } catch (SecurityException e) {
            finishSession(session, LastResult.PERMISSION_DENIED, 0);
            return;
        } catch (RuntimeException e) {
            finishSession(session, LastResult.DISCOVERY_FAILED, 0);
            return;
        }
        if (!started) {
            finishSession(session, LastResult.DISCOVERY_FAILED, 0);
        }
    }

    private void scheduleGraceFinish(final GattSession session, long graceMs) {
        cancelGraceTimer(session);
        Runnable grace = new Runnable() {
            @Override
            public void run() {
                LastResult pending;
                int detail;
                synchronized (lock) {
                    pending = policy.getTimeoutResult();
                    detail = policy.getTimeoutDetailCode();
                }
                finishSession(session, pending, detail);
            }
        };
        session.graceRunnable = grace;
        mainHandler.postDelayed(grace, Math.max(0L, graceMs));
    }

    private void cancelGraceTimer(GattSession session) {
        Runnable grace = session.graceRunnable;
        if (grace != null) {
            mainHandler.removeCallbacks(grace);
            session.graceRunnable = null;
        }
    }

    private boolean isSessionCurrent(GattSession session) {
        if (session == null || session.finished.get()) {
            return false;
        }
        synchronized (lock) {
            return activeSession == session && policy.isCurrentAttempt(session.generation, session.attemptId);
        }
    }

    private void abortSession(GattSession session) {
        if (session == null) {
            return;
        }
        finishSession(session, LastResult.CANCELLED, 0);
    }

    private void finishSession(GattSession session, LastResult result, int detailCode) {
        if (session == null || !session.finished.compareAndSet(false, true)) {
            return;
        }
        if (session.timeoutRunnable != null) {
            mainHandler.removeCallbacks(session.timeoutRunnable);
            session.timeoutRunnable = null;
        }
        cancelGraceTimer(session);
        BluetoothGatt gattToClose;
        synchronized (session) {
            gattToClose = session.gatt;
            session.gatt = null;
        }
        boolean updatedPolicy;
        SuppressionState suppression = null;
        long finishedAtMs = nowMs();
        synchronized (lock) {
            if (activeSession == session) {
                activeSession = null;
            }
            updatedPolicy = policy.onAttemptFinished(session.generation, session.attemptId, result, detailCode,
                    finishedAtMs);
            if (updatedPolicy) {
                suppression = policy.exportSuppression();
            }
        }
        // Strictly close() only; never call disconnect().
        try {
            safeCloseGatt(gattToClose);
        } finally {
            if (session.finishAsync != null) {
                try {
                    session.finishAsync.run();
                } catch (RuntimeException ignored) {
                    // PendingResult wrapper already guards against duplicate finishes.
                }
            }
        }
        if (updatedPolicy) {
            store.saveLastResult(result, detailCode, suppression);
            notifyListeners(getStatus());
        }
    }

    private void disableDueToUnbonded(long expectedGeneration) {
        long previousScanGen;
        long newGen;
        long currentNextScanGen;
        GattSession toAbort;
        synchronized (lock) {
            if (!policy.isEnabled() || policy.getGeneration() != expectedGeneration) {
                return;
            }
            previousScanGen = registeredScanGeneration;
            toAbort = activeSession;
            activeSession = null;
            registeredScanGeneration = 0L;
            currentNextScanGen = nextScanGeneration;
            newGen = policy.disable(DisableReason.TARGET_UNBONDED, LastResult.TARGET_UNBONDED);
        }
        abortSession(toAbort);
        stopScanByGeneration(previousScanGen);
        store.saveDisabled(newGen, currentNextScanGen, LastResult.TARGET_UNBONDED, 0);
        setBluetoothReceiverEnabled(appContext, false);
        notifyListeners(getStatus());
    }

    private void markPermissionDenied() {
        long previousScanGen;
        long currentNextScanGen;
        SuppressionState suppression;
        GattSession toAbort;
        synchronized (lock) {
            previousScanGen = registeredScanGeneration;
            toAbort = activeSession;
            activeSession = null;
            registeredScanGeneration = 0L;
            currentNextScanGen = nextScanGeneration;
            policy.markUnavailable(LastResult.PERMISSION_DENIED, 0);
            suppression = policy.exportSuppression();
        }
        abortSession(toAbort);
        stopScanByGeneration(previousScanGen);
        store.saveScanState(0L, currentNextScanGen, suppression, LastResult.PERMISSION_DENIED, 0, true);
        notifyListeners(getStatus());
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private boolean hasRequiredPermissions() {
        return BleSupport.hasScanPermission(appContext) && BleSupport.hasConnectPermission(appContext);
    }

    private static boolean isHardUnavailable(Availability availability) {
        return availability == Availability.UNSUPPORTED_OS
                || availability == Availability.NO_BLE_FEATURE
                || availability == Availability.BLUETOOTH_OFF
                || availability == Availability.MISSING_PERMISSION;
    }

    private static boolean isAdapterStateOn(BluetoothAdapter adapter) {
        if (adapter == null) {
            return false;
        }
        try {
            return adapter.getState() == BluetoothAdapter.STATE_ON;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private Availability checkAvailability() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return Availability.UNSUPPORTED_OS;
        }
        if (!BleSupport.hasBleFeature(appContext)) {
            return Availability.NO_BLE_FEATURE;
        }
        if (!hasRequiredPermissions()) {
            return Availability.MISSING_PERMISSION;
        }
        BluetoothAdapter adapter = BleSupport.getAdapter(appContext);
        if (!isAdapterStateOn(adapter)) {
            return Availability.BLUETOOTH_OFF;
        }
        try {
            if (adapter.getBluetoothLeScanner() == null) {
                return Availability.SCANNER_UNAVAILABLE;
            }
        } catch (RuntimeException e) {
            return Availability.SCANNER_UNAVAILABLE;
        }
        return Availability.AVAILABLE;
    }

    private Status buildStatusWithNoChange(Availability availability) {
        synchronized (lock) {
            return policy.buildStatus(availability);
        }
    }

    /**
     * Strictly distinguishes FOUND, transient UNAVAILABLE, and CONFIRMED_UNBONDED.
     * Null/empty bonded sets, turning-on adapters, missing permissions, unreadable entries,
     * and unknown device types NEVER report CONFIRMED_UNBONDED.
     */
    private TargetLookup lookupTargetDevice(BluetoothAdapter adapter, String rawAddress) {
        if (!BleSupport.hasConnectPermission(appContext) || !isAdapterStateOn(adapter)) {
            return TargetLookup.unavailable();
        }
        if (!NativeReconnectState.isValidBluetoothAddress(rawAddress)) {
            return TargetLookup.unavailable();
        }
        String normalized = BleCandidate.normalizeAddress(rawAddress);
        try {
            if (!BluetoothAdapter.checkBluetoothAddress(normalized)) {
                return TargetLookup.unavailable();
            }
        } catch (RuntimeException e) {
            return TargetLookup.unavailable();
        }
        Set<BluetoothDevice> bonded;
        try {
            bonded = adapter.getBondedDevices();
        } catch (RuntimeException e) {
            return TargetLookup.unavailable();
        }
        if (bonded == null || bonded.isEmpty()) {
            return TargetLookup.unavailable();
        }
        boolean sawUnreadableEntry = false;
        for (BluetoothDevice device : bonded) {
            if (device == null) {
                sawUnreadableEntry = true;
                continue;
            }
            String addr = readDeviceAddress(device);
            if (addr == null) {
                sawUnreadableEntry = true;
                continue;
            }
            if (!normalized.equals(addr)) {
                continue;
            }
            int bondState;
            try {
                bondState = device.getBondState();
            } catch (RuntimeException e) {
                return TargetLookup.unavailable();
            }
            if (bondState == BluetoothDevice.BOND_NONE) {
                return TargetLookup.confirmedUnbonded();
            }
            if (bondState != BluetoothDevice.BOND_BONDED) {
                return TargetLookup.unavailable();
            }
            DeviceType type = readDeviceType(device);
            if (type == null) {
                return TargetLookup.unavailable();
            }
            return TargetLookup.found(device);
        }
        return sawUnreadableEntry ? TargetLookup.unavailable() : TargetLookup.confirmedUnbonded();
    }

    private boolean isVerifiedBondedLeOrDual(BluetoothDevice device) {
        if (device == null || !BleSupport.hasConnectPermission(appContext)) {
            return false;
        }
        try {
            if (device.getBondState() != BluetoothDevice.BOND_BONDED) {
                return false;
            }
            return NativeReconnectState.isSupportedDeviceType(device.getType());
        } catch (RuntimeException e) {
            return false;
        }
    }

    private DeviceType readDeviceType(BluetoothDevice device) {
        if (device == null) {
            return null;
        }
        try {
            return NativeReconnectState.toDeviceType(device.getType());
        } catch (RuntimeException e) {
            return null;
        }
    }

    private String readDeviceAddress(BluetoothDevice device) {
        if (device == null) {
            return null;
        }
        try {
            String raw = device.getAddress();
            return NativeReconnectState.isValidBluetoothAddress(raw)
                    ? BleCandidate.normalizeAddress(raw)
                    : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static BluetoothDevice readDeviceExtra(Intent intent) {
        if (intent == null) {
            return null;
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                return intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
            }
            @SuppressWarnings("deprecation")
            Parcelable raw = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            return (raw instanceof BluetoothDevice) ? (BluetoothDevice) raw : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    @TargetApi(Build.VERSION_CODES.S)
    private static ArrayList<ScanResult> readScanResultsExtra(Intent intent) {
        if (intent == null) {
            return null;
        }
        try {
            ArrayList<?> rawList;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                rawList = intent.getParcelableArrayListExtra(
                        BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT, ScanResult.class);
            } else {
                @SuppressWarnings("deprecation")
                ArrayList<?> legacy = intent.getParcelableArrayListExtra(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT);
                rawList = legacy;
            }
            if (rawList == null) {
                return null;
            }
            ArrayList<ScanResult> clean = new ArrayList<>(rawList.size());
            for (Object item : rawList) {
                if (item instanceof ScanResult) {
                    clean.add((ScanResult) item);
                }
            }
            return clean;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private boolean containsMatchingAddress(List<ScanResult> results, String normalizedTarget) {
        return containsScanAddress(results, normalizedTarget, false, false);
    }

    private boolean containsMatchingConnectableHidAddress(List<ScanResult> results, String normalizedTarget) {
        return containsScanAddress(results, normalizedTarget, true, true);
    }

    private boolean containsScanAddress(List<ScanResult> results, String normalizedTarget,
                                        boolean requireConnectable, boolean requireHid) {
        if (results == null || normalizedTarget == null) {
            return false;
        }
        for (ScanResult r : results) {
            if (r == null) {
                continue;
            }
            String addr;
            try {
                addr = readDeviceAddress(r.getDevice());
            } catch (RuntimeException e) {
                continue;
            }
            if (!normalizedTarget.equals(addr)) {
                continue;
            }
            if (requireConnectable) {
                try {
                    if (!BleSupport.isConnectableResult(r)) {
                        continue;
                    }
                } catch (RuntimeException e) {
                    continue;
                }
            }
            if (requireHid) {
                try {
                    if (!BleSupport.scanRecordHasHid(r)) {
                        continue;
                    }
                } catch (RuntimeException e) {
                    continue;
                }
            }
            return true;
        }
        return false;
    }

    @TargetApi(Build.VERSION_CODES.S)
    private PendingIntent createScanPendingIntent(long generation, long scanGeneration) {
        try {
            Intent intent = buildScanIntent(generation, scanGeneration);
            return PendingIntent.getBroadcast(
                    appContext,
                    requestCodeFor(scanGeneration),
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE
            );
        } catch (RuntimeException e) {
            return null;
        }
    }

    @TargetApi(Build.VERSION_CODES.S)
    private PendingIntent findExistingScanPendingIntent(long scanGeneration) {
        if (scanGeneration <= 0L) {
            return null;
        }
        try {
            Intent intent = buildScanIntent(0L, scanGeneration);
            return PendingIntent.getBroadcast(
                    appContext,
                    requestCodeFor(scanGeneration),
                    intent,
                    PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_MUTABLE
            );
        } catch (RuntimeException e) {
            return null;
        }
    }

    private Intent buildScanIntent(long generation, long scanGeneration) {
        Intent intent = new Intent(appContext, NativeReconnectScanReceiver.class);
        intent.setPackage(appContext.getPackageName());
        intent.setAction(ACTION_SCAN_RESULT);
        intent.setData(Uri.parse(TOKEN_URI_PREFIX + scanGeneration));
        intent.putExtra(EXTRA_GENERATION, generation);
        intent.putExtra(EXTRA_SCAN_GENERATION, scanGeneration);
        return intent;
    }

    private static int requestCodeFor(long scanGeneration) {
        return (int) (scanGeneration & 0x7FFFFFFFL);
    }

    private void stopScanByGeneration(long scanGeneration) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || scanGeneration <= 0L) {
            return;
        }
        PendingIntent existing = findExistingScanPendingIntent(scanGeneration);
        if (existing == null) {
            return;
        }
        BluetoothAdapter adapter = BleSupport.getAdapter(appContext);
        BluetoothLeScanner scanner = null;
        try {
            scanner = (adapter != null && BleSupport.hasScanPermission(appContext))
                    ? adapter.getBluetoothLeScanner()
                    : null;
        } catch (RuntimeException ignored) {
            scanner = null;
        }
        if (scanner != null) {
            safeStopScan(scanner, existing);
        }
        cancelPendingIntent(existing);
    }

    private static void cancelPendingIntent(PendingIntent pi) {
        if (pi == null) {
            return;
        }
        try {
            pi.cancel();
        } catch (RuntimeException ignored) {
            // Already cancelled.
        }
    }

    @TargetApi(Build.VERSION_CODES.S)
    private static void safeStopScan(BluetoothLeScanner scanner, PendingIntent pi) {
        if (scanner == null || pi == null) {
            return;
        }
        try {
            scanner.stopScan(pi);
        } catch (RuntimeException ignored) {
            // Best-effort cleanup when permissions were revoked or adapter turned off.
        }
    }

    private static void safeCloseGatt(BluetoothGatt gatt) {
        if (gatt == null) {
            return;
        }
        try {
            gatt.close();
        } catch (RuntimeException ignored) {
            // Best-effort close; never call disconnect().
        }
    }

    private void notifyListeners(final Status status) {
        if (listeners.isEmpty()) {
            return;
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            for (StatusListener listener : listeners) {
                listener.onStatusChanged(status);
            }
        } else {
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    for (StatusListener listener : listeners) {
                        listener.onStatusChanged(status);
                    }
                }
            });
        }
    }

    private static long nowMs() {
        return SystemClock.elapsedRealtime();
    }
}
