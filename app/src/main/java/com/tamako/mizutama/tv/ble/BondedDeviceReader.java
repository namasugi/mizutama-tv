package com.tamako.mizutama.tv.ble;

import android.annotation.TargetApi;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.os.Build;
import android.os.ParcelUuid;

import com.tamako.mizutama.tv.core.BleCandidate;
import com.tamako.mizutama.tv.core.BondedDevices;
import com.tamako.mizutama.tv.core.BondedDevices.RawDevice;
import com.tamako.mizutama.tv.core.BondedDevices.ReadState;
import com.tamako.mizutama.tv.core.BondedDevices.Snapshot;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Strictly read-only Android 12+ (API 31+) reader for Bluetooth paired devices.
 *
 * Guarantees:
 * - Never scans, connects, pairs, disconnects, sets aliases, fetches SDP UUIDs,
 *   requests permissions, opens settings, logs, or persists device data.
 * - Tolerates per-field null/RuntimeException without dropping the device entry.
 * - Returns MISSING_PERMISSION if BLUETOOTH_CONNECT is missing or revoked mid-read.
 */
@TargetApi(Build.VERSION_CODES.S)
public final class BondedDeviceReader {
    private interface FieldSupplier<T> {
        T get() throws SecurityException;
    }

    private BondedDeviceReader() {
    }

    public static Snapshot read(
            Context context,
            boolean assistEnabled,
            String assistTargetAddress
    ) {
        if (context == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return BondedDevices.statusOnly(ReadState.UNSUPPORTED);
        }
        try {
            Context appContext = context.getApplicationContext();
            if (appContext == null) {
                appContext = context;
            }
            if (!BleSupport.hasConnectPermission(appContext)) {
                return BondedDevices.statusOnly(ReadState.MISSING_PERMISSION);
            }

            Object svc = appContext.getSystemService(Context.BLUETOOTH_SERVICE);
            if (!(svc instanceof BluetoothManager)) {
                return BondedDevices.statusOnly(ReadState.UNSUPPORTED);
            }
            BluetoothManager bluetoothManager = (BluetoothManager) svc;
            BluetoothAdapter adapter = bluetoothManager.getAdapter();
            if (adapter == null) {
                return BondedDevices.statusOnly(ReadState.UNSUPPORTED);
            }
            if (!adapter.isEnabled()) {
                return BondedDevices.statusOnly(ReadState.BLUETOOTH_OFF);
            }
            if (!BleSupport.hasConnectPermission(appContext)) {
                return BondedDevices.statusOnly(ReadState.MISSING_PERMISSION);
            }

            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded == null) {
                return BondedDevices.statusOnly(ReadState.READ_FAILED);
            }
            if (bonded.isEmpty()) {
                return BondedDevices.statusOnly(
                        BleSupport.hasConnectPermission(appContext)
                                ? ReadState.OK
                                : ReadState.MISSING_PERMISSION
                );
            }
            List<BluetoothDevice> bondedList = new ArrayList<>(bonded);

            Set<String> connectedAddresses = new HashSet<>();
            List<BluetoothDevice> gattConnected = readFieldSafely(
                    appContext,
                    () -> bluetoothManager.getConnectedDevices(BluetoothProfile.GATT),
                    null
            );
            if (gattConnected != null) {
                for (BluetoothDevice dev : gattConnected) {
                    if (dev == null) {
                        continue;
                    }
                    String addr = readFieldSafely(appContext, dev::getAddress, null);
                    if (addr != null) {
                        connectedAddresses.add(BleCandidate.normalizeAddress(addr));
                    }
                }
            }

            List<RawDevice> rawDevices = new ArrayList<>(bondedList.size());
            for (BluetoothDevice device : bondedList) {
                if (device == null) {
                    continue;
                }
                if (!BleSupport.hasConnectPermission(appContext)) {
                    return BondedDevices.statusOnly(ReadState.MISSING_PERMISSION);
                }

                String address = readFieldSafely(appContext, device::getAddress, null);
                String name = readFieldSafely(appContext, device::getName, null);
                String alias = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                        ? readFieldSafely(appContext, device::getAlias, null)
                        : null;
                int typeCode = readFieldSafely(
                        appContext,
                        device::getType,
                        BondedDevices.DEVICE_TYPE_UNKNOWN
                );
                List<String> uuidStrings = readFieldSafely(
                        appContext,
                        () -> readUuidStrings(device),
                        null
                );

                rawDevices.add(new RawDevice(address, name, alias, typeCode, uuidStrings));
            }

            if (!BleSupport.hasConnectPermission(appContext)) {
                return BondedDevices.statusOnly(ReadState.MISSING_PERMISSION);
            }
            return BondedDevices.buildSnapshot(
                    ReadState.OK,
                    rawDevices,
                    assistEnabled,
                    assistTargetAddress,
                    connectedAddresses
            );
        } catch (SecurityException e) {
            return BondedDevices.statusOnly(ReadState.MISSING_PERMISSION);
        } catch (RuntimeException e) {
            return BondedDevices.statusOnly(ReadState.READ_FAILED);
        }
    }

    private static <T> T readFieldSafely(
            Context appContext,
            FieldSupplier<T> supplier,
            T fallback
    ) {
        try {
            return supplier.get();
        } catch (SecurityException e) {
            boolean granted = false;
            try {
                granted = BleSupport.hasConnectPermission(appContext);
            } catch (SecurityException ignored) {
                granted = false;
            }
            if (!granted) {
                throw e;
            }
            return fallback;
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private static List<String> readUuidStrings(BluetoothDevice device) {
        ParcelUuid[] uuids = device.getUuids();
        if (uuids == null || uuids.length == 0) {
            return null;
        }
        List<String> uuidStrings = new ArrayList<>(uuids.length);
        for (ParcelUuid pu : uuids) {
            if (pu != null && pu.getUuid() != null) {
                uuidStrings.add(pu.getUuid().toString());
            }
        }
        return uuidStrings;
    }
}
