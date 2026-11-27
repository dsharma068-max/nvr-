package com.camnvr.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import com.camnvr.app.proto.Depacketizer;
import com.camnvr.app.proto.Frame;
import com.camnvr.app.proto.MotionState;
import com.camnvr.app.proto.Onvif;
import com.camnvr.app.proto.RtspClient;
import java.io.File;
import java.util.List;

/** Foreground service: one thread reads the camera's motion events, another reads and records video. */
public class MonitorService extends Service {
    static volatile boolean running;
    static volatile String eventStatus = "Stopped", videoStatus = "Stopped", lastMotion = "none yet";

    /** One start/stop cycle, so threads from an earlier run can never touch a newer one. */
    private static class Run {
        volatile boolean stopped;
        volatile RtspClient rtsp;
        MotionState motion;
        Thread events, video;
    }

    private static final long OFFLINE_ALERT_MS = 90_000, CHECK_MS = 10_000;
    private static volatile boolean eventsOk, videoOk;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private long healthySince;
    private final Runnable health = new Runnable() {
        @Override public void run() {
            long now = SystemClock.elapsedRealtime();
            if (eventsOk && videoOk) {
                healthySince = now;
                Alerts.online(MonitorService.this);
            } else if (now - healthySince >= OFFLINE_ALERT_MS) {
                Alerts.offline(MonitorService.this, "Motion: " + eventStatus + "\nVideo: " + videoStatus);
            }
            handler.postDelayed(this, CHECK_MS);
        }
    };

    /** Starts monitoring and remembers that it should stay on, including after a phone restart. */
    static void start(Context c) {
        new Config(c).setKeepRunning(true);
        c.startForegroundService(new Intent(c, MonitorService.class));
        Watchdog.schedule(c);
    }

    /** Only a user's Stop turns off automatic restarting. */
    static void stop(Context c) {
        new Config(c).setKeepRunning(false);
        Watchdog.cancel(c);
        c.stopService(new Intent(c, MonitorService.class));
    }

    private Run current;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("monitor", "Camera monitoring", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, "monitor").setSmallIcon(android.R.drawable.presence_video_online)
                .setContentTitle("CamNVR is watching for motion").setContentIntent(open).setOngoing(true).build();
        if (Build.VERSION.SDK_INT >= 34) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        else startForeground(1, n);

        Config config = new Config(this);
        if (!config.configured() || !config.keepRunning()) { stopSelf(); return START_NOT_STICKY; }
        if (current != null) return START_STICKY;

        wakeLock = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "camnvr:monitor");
        wakeLock.acquire();
        wifiLock = ((WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE))
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "camnvr:wifi");
        wifiLock.acquire();

        // Unfinished files left by a crash or power cut are not playable.
        File[] old = ClipRecorder.clipDir(this).listFiles((d, name) -> name.endsWith(".part"));
        if (old != null) for (File f : old) if (!f.delete()) Log.w("CamNVR", "Could not delete " + f);
        UploadWorker.enqueue(this);

        Run run = new Run();
        run.motion = new MotionState(config.postRoll() * 1000L);
        run.events = new Thread(() -> eventLoop(run, config), "onvif-events");
        run.video = new Thread(() -> videoLoop(run, config), "rtsp-video");
        current = run;
        running = true;
        lastMotion = "none yet";
        eventsOk = videoOk = false;
        run.events.start();
        run.video.start();
        healthySince = SystemClock.elapsedRealtime();
        handler.postDelayed(health, CHECK_MS);
        return START_STICKY;
    }

    private void eventLoop(Run run, Config config) {
        while (!run.stopped) {
            Onvif onvif = new Onvif(config.host(), config.port(), config.user(), config.password());
            Onvif.Subscription sub = null;
            try {
                eventStatus = "Connecting…";
                onvif.connect();
                sub = onvif.subscribe();
                eventStatus = "Listening to camera motion detection";
                eventsOk = true;
                long renewAt = SystemClock.elapsedRealtime() + 50_000;
                while (!run.stopped) {
                    long before = SystemClock.elapsedRealtime();
                    List<MotionState.Event> events = onvif.pull(sub);
                    long now = SystemClock.elapsedRealtime();
                    if (run.stopped) break;
                    for (MotionState.Event e : events) {
                        run.motion.onEvent(e, now);
                        if (e.active) lastMotion = java.text.DateFormat.getTimeInstance().format(new java.util.Date());
                    }
                    if (now >= renewAt) {
                        try { onvif.renew(sub); }
                        catch (Exception e) { Log.w("CamNVR", "Renew failed", e); } // if it expires, pull fails and we resubscribe
                        renewAt = now + 50_000;
                    }
                    if (events.isEmpty() && now - before < 500) pause(run, 1000); // camera ignores the long-poll timeout
                }
            } catch (Exception e) {
                if (!run.stopped) {
                    eventsOk = false;
                    eventStatus = "Motion events: " + e.getMessage() + " (retrying)";
                    run.motion.clearActive();
                    pause(run, 5000);
                }
            } finally {
                if (sub != null) try { onvif.unsubscribe(sub); } catch (Exception ignored) { }
            }
        }
    }

    private void videoLoop(Run run, Config config) {
        while (!run.stopped) {
            ClipRecorder recorder = null;
            try {
                videoStatus = "Connecting…";
                Streams.Choice stream = Streams.choose(config);
                String url = stream.url;
                final ClipRecorder r = new ClipRecorder(this, run.motion, config.preRoll(), stream.profile.width, stream.profile.height);
                recorder = r;
                RtspClient client = new RtspClient(url, config.user(), config.password());
                run.rtsp = client;
                if (run.stopped) break;
                client.run(new RtspClient.Listener() {
                    private RuntimeException failure;
                    @Override public void onFrame(Depacketizer codec, Frame frame) {
                        try { r.onFrame(codec, frame); videoOk = true; }
                        catch (java.io.IOException e) { failure = new IllegalStateException(e.getMessage(), e); }
                    }
                    @Override public void onTick() {
                        if (failure != null) throw failure;
                        try { r.onTick(); }
                        catch (java.io.IOException e) { throw new IllegalStateException(e.getMessage(), e); }
                        videoStatus = (r.isRecording() ? "● RECORDING motion clip" : "Waiting for motion") + " (" + stream.label() + ")";
                    }
                });
            } catch (Exception e) {
                if (!run.stopped) {
                    videoOk = false;
                    videoStatus = "Video: " + e.getMessage() + " (retrying)";
                }
            } finally {
                if (recorder != null) recorder.reset();
            }
            pause(run, 5000);
        }
    }

    private static void pause(Run run, long ms) {
        if (run.stopped) return;
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }

    @Override public void onDestroy() {
        handler.removeCallbacks(health);
        Alerts.online(this);
        Run run = current;
        current = null;
        if (run != null) {
            run.stopped = true;
            if (run.rtsp != null) run.rtsp.close();
            run.events.interrupt();
            run.video.interrupt();
            try { run.video.join(3000); } catch (InterruptedException ignored) { } // let the open clip close
        }
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        running = false;
        eventStatus = videoStatus = "Stopped";
        super.onDestroy();
    }
}
