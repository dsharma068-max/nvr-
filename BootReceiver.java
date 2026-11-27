package com.camnvr.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Resumes monitoring after a phone restart or an app update, if it was on before. */
public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(action) || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            Watchdog.check(context);
        }
    }
}
