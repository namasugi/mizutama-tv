package com.tamako.mizutama.tv.update;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;

public final class TvUpdates {
    private TvUpdates() {
    }

    public static boolean available() {
        return true;
    }

    public static void open(Activity activity) {
        activity.startActivity(new Intent(activity, UpdateActivity.class));
    }

    public static void onAppOpened(Context context) {
        UpdateCoordinator.get(context).reconcile();
    }
}
