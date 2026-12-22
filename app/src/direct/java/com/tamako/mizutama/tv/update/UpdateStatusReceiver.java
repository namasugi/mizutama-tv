package com.tamako.mizutama.tv.update;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public final class UpdateStatusReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) {
            return;
        }
        if (!UpdateInstaller.ACTION_STATUS.equals(intent.getAction())) {
            return;
        }
        UpdateCoordinator.get(context).onStatusBroadcast(intent);
    }
}
