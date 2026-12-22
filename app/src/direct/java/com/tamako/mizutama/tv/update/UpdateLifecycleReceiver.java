package com.tamako.mizutama.tv.update;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public final class UpdateLifecycleReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) {
            return;
        }
        String action = intent.getAction();
        if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            UpdateCoordinator.get(context).onPackageReplaced();
        } else if (Intent.ACTION_BOOT_COMPLETED.equals(action)) {
            UpdateCoordinator.get(context).onBootCompleted();
        }
    }
}
