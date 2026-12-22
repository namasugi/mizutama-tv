package com.tamako.mizutama.tv.ble;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import com.tamako.mizutama.tv.core.NativeReconnectPolicy;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Non-exported receiver for explicit self-package PendingIntent BLE scan results (API 31+).
 * Exits early when assistance is disabled and guarantees goAsync() PendingResult is finished
 * strictly once within safety timeout.
 */
public final class NativeReconnectScanReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || context == null || intent == null) {
            return;
        }
        if (!NativeReconnectController.ACTION_SCAN_RESULT.equals(intent.getAction())) {
            return;
        }
        if (!NativeReconnectStore.isEnabledFast(context)) {
            return;
        }
        NativeReconnectController controller = NativeReconnectController.getInstance(context);
        if (!controller.isEnabledForReceiver()) {
            return;
        }
        controller.handleScanIntent(intent, () -> wrapPendingResult(goAsync()));
    }

    static Runnable wrapPendingResult(final PendingResult pendingResult) {
        if (pendingResult == null) {
            return null;
        }
        final AtomicBoolean finished = new AtomicBoolean(false);
        final Handler handler = new Handler(Looper.getMainLooper());
        final Runnable safetyFinish = new Runnable() {
            @Override
            public void run() {
                finishOnce(pendingResult, finished);
            }
        };
        handler.postDelayed(safetyFinish, NativeReconnectPolicy.GO_ASYNC_SAFETY_TIMEOUT_MS);
        return new Runnable() {
            @Override
            public void run() {
                handler.removeCallbacks(safetyFinish);
                finishOnce(pendingResult, finished);
            }
        };
    }

    private static void finishOnce(PendingResult pendingResult, AtomicBoolean finished) {
        if (!finished.compareAndSet(false, true)) {
            return;
        }
        try {
            pendingResult.finish();
        } catch (IllegalStateException ignored) {
            // Already finished or invalidated by system.
        }
    }
}
