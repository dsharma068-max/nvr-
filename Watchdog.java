package com.camnvr.app;

import android.content.Context;
import android.content.Intent;
import android.util.Log;
import androidx.annotation.NonNull;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.ExistingWorkPolicy;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;
import java.util.concurrent.TimeUnit;

/** Runs about every 15 minutes: restarts a stopped monitor and revives delayed uploads. */
public class Watchdog extends Worker {
    public Watchdog(@NonNull Context context, @NonNull WorkerParameters params) { super(context, params); }

    static void schedule(Context c) {
        WorkManager.getInstance(c).enqueueUniquePeriodicWork("watchdog", ExistingPeriodicWorkPolicy.KEEP,
                new PeriodicWorkRequest.Builder(Watchdog.class, 15, TimeUnit.MINUTES).build());
    }

    static void cancel(Context c) { WorkManager.getInstance(c).cancelUniqueWork("watchdog"); }

    static void check(Context c) {
        if (new Config(c).keepRunning() && !MonitorService.running) {
            try {
                c.startForegroundService(new Intent(c, MonitorService.class));
            } catch (RuntimeException e) { // Android blocks this unless battery use is unrestricted
                Log.w("CamNVR", "Could not restart monitoring", e);
                Alerts.offline(c, "Recording stopped. Open CamNVR and set battery use to Unrestricted.");
            }
        }
        // Long outages make Android's retry delay grow to hours; this starts a fresh attempt.
        if (!UploadWorker.active && UploadWorker.pending(c).length > 0) UploadWorker.enqueue(c, ExistingWorkPolicy.REPLACE);
    }

    @NonNull @Override public Result doWork() {
        check(getApplicationContext());
        return Result.success();
    }
}
