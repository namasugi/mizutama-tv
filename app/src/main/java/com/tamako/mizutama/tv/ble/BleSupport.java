package com.tamako.mizutama.tv.ble;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.content.Context;
import android.content.pm.PackageManager;
import android.hardware.input.InputManager;
import android.location.LocationManager;
import android.os.Build;
import android.os.ParcelUuid;
import android.view.InputDevice;
import android.view.KeyEvent;

import com.tamako.mizutama.tv.core.HidUuidMatcher;
import com.tamako.mizutama.tv.core.KeyCheckTracker;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Android SDK boundary helpers for BLE permissions, scan record inspection,
 * bond state reads, and physical keyboard classification.
 * Never logs or persists device addresses or names.
 */
public final class BleSupport {
    private BleSupport() {
    }

    public static boolean hasBleFeature(Context context) {
        return context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE);
    }

    public static BluetoothAdapter getAdapter(Context context) {
        Object svc = context.getSystemService(Context.BLUETOOTH_SERVICE);
        if (svc instanceof BluetoothManager) {
            return ((BluetoothManager) svc).getAdapter();
        }
        return BluetoothAdapter.getDefaultAdapter();
    }

    public static boolean isAdapterEnabled(BluetoothAdapter adapter) {
        if (adapter == null) {
            return false;
        }
        try {
            return adapter.isEnabled();
        } catch (SecurityException | IllegalStateException e) {
            return false;
        }
    }

    public static boolean needsLocationServiceForScan() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S;
    }

    public static boolean isLocationEnabled(Context context) {
        if (!needsLocationServiceForScan()) {
            return true;
        }
        Object svc = context.getSystemService(Context.LOCATION_SERVICE);
        if (!(svc instanceof LocationManager)) {
            return false;
        }
        LocationManager lm = (LocationManager) svc;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return lm.isLocationEnabled();
        }
        try {
            return lm.isProviderEnabled(LocationManager.GPS_PROVIDER)
                    || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
        } catch (SecurityException | IllegalArgumentException e) {
            return false;
        }
    }

    public static boolean hasScanPermission(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    public static boolean hasConnectPermission(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    public static String[] requiredScanPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return new String[] {
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT
            };
        }
        return new String[] {
                Manifest.permission.ACCESS_FINE_LOCATION
        };
    }

    public static String readAdvertisedName(ScanResult result) {
        HidUuidMatcher.ParsedLocalName info = readAdvertisedNameInfo(result);
        return info != null ? info.name : null;
    }

    public static HidUuidMatcher.ParsedLocalName readAdvertisedNameInfo(ScanResult result) {
        if (result == null) {
            return null;
        }
        ScanRecord record = result.getScanRecord();
        if (record == null) {
            return null;
        }
        HidUuidMatcher.ParsedLocalName parsed = HidUuidMatcher.parseLocalNameInfo(record.getBytes());
        if (parsed != null && parsed.complete) {
            return parsed;
        }
        String name = record.getDeviceName();
        if (name != null) {
            String trimmed = name.trim();
            if (!trimmed.isEmpty()) {
                if (parsed == null || trimmed.length() > parsed.name.length()) {
                    return new HidUuidMatcher.ParsedLocalName(trimmed, false);
                }
            }
        }
        return parsed;
    }

    public static boolean isConnectableResult(ScanResult result) {
        if (result == null) {
            return true;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return result.isConnectable();
        }
        return true;
    }

    public static String readCachedName(Context context, BluetoothDevice device) {
        if (device == null || !hasConnectPermission(context)) {
            return null;
        }
        try {
            String name = device.getName();
            if (name != null && !name.trim().isEmpty()) {
                return name.trim();
            }
        } catch (SecurityException e) {
            return null;
        }
        return null;
    }

    public static boolean scanRecordHasHid(ScanResult result) {
        if (result == null) {
            return false;
        }
        ScanRecord record = result.getScanRecord();
        if (record == null) {
            return false;
        }
        List<ParcelUuid> uuids = record.getServiceUuids();
        if (uuids != null) {
            for (ParcelUuid pu : uuids) {
                if (pu != null && HidUuidMatcher.isHidUuid(pu.getUuid())) {
                    return true;
                }
            }
        }
        return HidUuidMatcher.scanRecordBytesContainHid(record.getBytes());
    }

    public static int readBondState(Context context, BluetoothDevice device) {
        if (device == null || !hasConnectPermission(context)) {
            return BluetoothDevice.BOND_NONE;
        }
        try {
            return device.getBondState();
        } catch (SecurityException e) {
            return BluetoothDevice.BOND_NONE;
        }
    }

    public static Set<Integer> readAllInputDeviceIds(InputManager inputManager) {
        Set<Integer> ids = new HashSet<>();
        if (inputManager == null) {
            return ids;
        }
        int[] raw = inputManager.getInputDeviceIds();
        if (raw != null) {
            for (int id : raw) {
                ids.add(id);
            }
        }
        return ids;
    }

    public static Set<Integer> readExternalPhysicalKeyboardIds(InputManager inputManager) {
        Set<Integer> ids = new HashSet<>();
        if (inputManager == null) {
            return ids;
        }
        int[] raw = inputManager.getInputDeviceIds();
        if (raw == null) {
            return ids;
        }
        for (int id : raw) {
            InputDevice dev = inputManager.getInputDevice(id);
            if (isExternalPhysicalKeyboard(dev)) {
                ids.add(id);
            }
        }
        return ids;
    }

    public static List<KeyCheckTracker.InputDeviceInfo> readInputDeviceInfos(InputManager inputManager) {
        List<KeyCheckTracker.InputDeviceInfo> list = new ArrayList<>();
        if (inputManager == null) {
            return list;
        }
        int[] raw = inputManager.getInputDeviceIds();
        if (raw == null) {
            return list;
        }
        for (int id : raw) {
            InputDevice dev = inputManager.getInputDevice(id);
            if (dev == null) {
                continue;
            }
            list.add(new KeyCheckTracker.InputDeviceInfo(
                    dev.getId(),
                    dev.getName(),
                    dev.isVirtual(),
                    isExternalPhysicalKeyboard(dev),
                    isAlphabeticKeyboard(dev)
            ));
        }
        return list;
    }

    public static boolean isExternalPhysicalKeyboard(InputDevice device) {
        if (device == null || device.isVirtual() || device.getId() <= 0) {
            return false;
        }
        int sources = device.getSources();
        boolean hasKeyboard = (sources & InputDevice.SOURCE_KEYBOARD) == InputDevice.SOURCE_KEYBOARD;
        if (!hasKeyboard) {
            return false;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return device.isExternal();
        }
        return true;
    }

    public static boolean isAlphabeticKeyboard(InputDevice device) {
        return device != null && device.getKeyboardType() == InputDevice.KEYBOARD_TYPE_ALPHABETIC;
    }

    public static KeyCheckTracker.InputEventSample toSample(KeyEvent event) {
        if (event == null) {
            return null;
        }
        InputDevice device = event.getDevice();
        boolean isVirtual = (device == null) || device.isVirtual();
        boolean isExternalKeyboard = isExternalPhysicalKeyboard(device);
        boolean isAlphabetic = isAlphabeticKeyboard(device);
        return new KeyCheckTracker.InputEventSample(
                event.getDeviceId(),
                isVirtual,
                isExternalKeyboard,
                isAlphabetic,
                event.getAction(),
                event.getKeyCode(),
                event.getRepeatCount()
        );
    }
}
