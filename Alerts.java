package com.camnvr.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.service.notification.StatusBarNotification;
import android.util.Log;
import java.io.File;
import java.util.Arrays;

/** One notification per clip, plus a warning when the camera stops responding. */
final class Alerts {
    private static final String CLIPS = "clips", HEALTH = "health", CLIP_GROUP = "com.camnvr.app.CLIPS";
    private static final int CLIP_ID = 100, OFFLINE_ID = 2;
    /** Android limits how many notifications one app can show, so very old clip notices are removed. */
    private static final int MAX_SHOWN = 30;

    private Alerts() { }

    private static NotificationManager manager(Context c) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CLIPS, "Motion clips", NotificationManager.IMPORTANCE_HIGH));
        nm.createNotificationChannel(new NotificationChannel(HEALTH, "Camera problems", NotificationManager.IMPORTANCE_HIGH));
        return nm;
    }

    static Bitmap thumbnail(File clip) {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(clip.getPath());
            Bitmap full = r.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (full == null) return null;
            int width = 480, height = Math.max(1, full.getHeight() * width / full.getWidth());
            return Bitmap.createScaledBitmap(full, width, height, true);
        } catch (Exception e) {
            Log.w("CamNVR", "No thumbnail", e);
            return null;
        } finally {
            try { r.release(); } catch (Exception ignored) { }
        }
    }

    static void clipSaved(Context c, String name, Bitmap picture) {
        Intent open = new Intent(c, MainActivity.class);
        postClip(c, name, "Motion clip saved", name + " - waiting for Drive upload", picture, open, false);
    }

    /** Updates the same notification silently; tapping it then opens the clip in Drive. */
    static void clipUploaded(Context c, String name, String link, Bitmap picture) {
        Intent open = link.isEmpty() ? new Intent(c, MainActivity.class) : new Intent(Intent.ACTION_VIEW, Uri.parse(link));
        postClip(c, name, "Motion clip in Google Drive", name + " - tap to view", picture, open, true);
    }

    private static void postClip(Context c, String name, String title, String text, Bitmap picture, Intent open, boolean update) {
        NotificationManager nm = manager(c);
        if (!update) removeOld(nm);
        PendingIntent tap = PendingIntent.getActivity(c, name.hashCode(), open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = new Notification.Builder(c, CLIPS).setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle(title).setContentText(text).setContentIntent(tap).setAutoCancel(true)
                .setOnlyAlertOnce(true).setGroup(CLIP_GROUP).setShowWhen(true);
        if (picture != null) b.setLargeIcon(picture).setStyle(new Notification.BigPictureStyle().bigPicture(picture));
        // An upload update must not bring back a notification the user already dismissed.
        if (update) {
            boolean showing = false;
            for (StatusBarNotification s : nm.getActiveNotifications()) if (name.equals(s.getTag())) showing = true;
            if (!showing) return;
        }
        nm.notify(name, CLIP_ID, b.build());
    }

    private static void removeOld(NotificationManager nm) {
        StatusBarNotification[] clips = Arrays.stream(nm.getActiveNotifications())
                .filter(s -> s.getId() == CLIP_ID && s.getTag() != null)
                .sorted((a, b) -> Long.compare(a.getPostTime(), b.getPostTime()))
                .toArray(StatusBarNotification[]::new);
        for (int i = 0; i <= clips.length - MAX_SHOWN; i++) nm.cancel(clips[i].getTag(), CLIP_ID);
    }

    static void offline(Context c, String reason) {
        PendingIntent tap = PendingIntent.getActivity(c, 0, new Intent(c, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        manager(c).notify(OFFLINE_ID, new Notification.Builder(c, HEALTH).setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentTitle("Camera problem: motion may be missed").setContentText(reason)
                .setStyle(new Notification.BigTextStyle().bigText(reason)).setContentIntent(tap).setOnlyAlertOnce(true).build());
    }

    static void online(Context c) { manager(c).cancel(OFFLINE_ID); }
}
