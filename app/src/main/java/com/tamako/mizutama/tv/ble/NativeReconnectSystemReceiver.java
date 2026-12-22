package com.tamako.mizutama.tv.ble;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/**
 * Non-exported receiver for local app/system lifecycle broadcasts only (API 31+):
 * BOOT_COMPLETED and MY_PACKAGE_REPLACED.
 * Never handles Bluetooth broadcasts, never auto-enables, never requests permissions,
 * and never launches UI.
 */
public final class NativeReconnectSystemReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || context == null || intent == null) {
            return;
        }
        String action = intent.getAction();
        if (action == null) {
            return;
        }
        boolean isBoot = Intent.ACTION_BOOT_COMPLETED.equals(action);
        boolean isPackageReplaced = Intent.ACTION_MY_PACKAGE_REPLACED.equals(action);
        if (!isBoot && !isPackageReplaced) {
            return;
        }
        if (!NativeReconnectStore.isEnabledFast(context)) {
            NativeReconnectController.setBluetoothReceiverEnabled(context, false);
            return;
        }
        NativeReconnectController controller = NativeReconnectController.getInstance(context);
        if (isBoot) {
            controller.onSystemRestart();
        } else {
            controller.onPackageReplaced();
        }
    }
}
