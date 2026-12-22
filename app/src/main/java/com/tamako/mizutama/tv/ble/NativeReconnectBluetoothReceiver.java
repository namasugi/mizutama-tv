package com.tamako.mizutama.tv.ble;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/**
 * Dynamically enabled receiver for the four protected Bluetooth broadcasts (API 31+).
 * Exported only with android:permission="android.permission.BLUETOOTH_PRIVILEGED" so
 * system Bluetooth (distinct UID from system server) can deliver ACL/bond/adapter events.
 * Strictly rejects all other actions (including boot/package broadcasts) and exits early
 * when assistance is disabled.
 */
public final class NativeReconnectBluetoothReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || context == null || intent == null) {
            return;
        }
        String action = intent.getAction();
        if (action == null || !isAllowedBluetoothAction(action)) {
            return;
        }
        if (!NativeReconnectStore.isEnabledFast(context)) {
            return;
        }
        NativeReconnectController controller = NativeReconnectController.getInstance(context);
        if (!controller.isEnabledForReceiver()) {
            return;
        }
        switch (action) {
            case BluetoothAdapter.ACTION_STATE_CHANGED:
                controller.handleAdapterStateChanged(intent);
                break;
            case BluetoothDevice.ACTION_BOND_STATE_CHANGED:
                controller.handleBondStateChanged(intent);
                break;
            case BluetoothDevice.ACTION_ACL_CONNECTED:
                controller.handleAclConnected(intent, () -> NativeReconnectScanReceiver.wrapPendingResult(goAsync()));
                break;
            case BluetoothDevice.ACTION_ACL_DISCONNECTED:
                controller.handleAclDisconnected(intent);
                break;
            default:
                break;
        }
    }

    private static boolean isAllowedBluetoothAction(String action) {
        return BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)
                || BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(action)
                || BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)
                || BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action);
    }
}
