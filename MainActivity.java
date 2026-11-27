package com.camnvr.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.PictureInPictureParams;
import android.content.ActivityNotFoundException;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Rational;
import android.view.View;
import android.content.Intent;
import android.content.IntentSender;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.rtsp.RtspMediaSource;
import androidx.media3.ui.PlayerView;
import androidx.work.ExistingWorkPolicy;
import com.google.android.gms.auth.api.identity.AuthorizationResult;
import com.google.android.gms.auth.api.identity.Identity;
import com.google.android.gms.common.api.ApiException;

public class MainActivity extends Activity {
    private static final int REQUEST_DRIVE = 10;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private PlayerView playerView;
    private ExoPlayer player;
    private TextView status, liveStatus;
    private Button monitorButton;
    private boolean visible;
    private LinearLayout root, controls;
    private ScrollView scroll;
    private long lastPosition = -1, lastProgress;
    private final Runnable liveCheck = new Runnable() {
        @Override public void run() {
            // A frozen RTSP stream does not always raise an error, so restart if playback stops moving.
            if (player != null) {
                long position = player.getCurrentPosition(), now = SystemClock.elapsedRealtime();
                if (position != lastPosition) { lastPosition = position; lastProgress = now; }
                else if (now - lastProgress > 15_000) startLive();
            }
            handler.postDelayed(this, 3000);
        }
    };
    private int generation;
    private boolean openingDialog;

    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            monitorButton.setText(new Config(MainActivity.this).keepRunning() ? "Stop 24/7 motion recording" : "Start 24/7 motion recording");
            status.setText("Motion: " + MonitorService.eventStatus + "\nRecorder: " + MonitorService.videoStatus
                    + "\nLast motion: " + MonitorService.lastMotion
                    + "\nClips waiting for upload: " + UploadWorker.pending(MainActivity.this).length
                    + "\n" + UploadWorker.status);
            handler.postDelayed(this, 1000);
        }
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        root = Ui.column(this);
        playerView = new PlayerView(this);
        playerView.setUseController(false);
        root.addView(playerView, new LinearLayout.LayoutParams(-1, videoHeight()));
        controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        root.addView(controls);
        liveStatus = Ui.text(this, controls, "");
        monitorButton = Ui.button(this, controls, "Start 24/7 motion recording", this::toggleMonitoring);
        Ui.button(this, controls, "Connect Google Drive", this::connectDrive);
        Ui.button(this, controls, "Floating live view", this::floatLiveView);
        Ui.button(this, controls, "Allow 24/7 background running", this::allowBackground);
        Ui.button(this, controls, "Camera settings", () -> startActivity(new Intent(this, SettingsActivity.class)));
        status = Ui.text(this, controls, "");
        scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        scroll.addView(root);
        setContentView(scroll);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
    }

    @Override protected void onStart() {
        super.onStart();
        visible = true;
        startLive();
        handler.post(refresh);
        handler.postDelayed(liveCheck, 3000);
        Watchdog.check(this); // resume if the phone stopped the recorder
    }

    @Override protected void onStop() {
        visible = false;
        generation++;
        handler.removeCallbacksAndMessages(null);
        releasePlayer();
        super.onStop();
    }

    private void toggleMonitoring() {
        Config config = new Config(this);
        if (config.keepRunning()) {
            MonitorService.stop(this);
        } else if (!config.configured()) {
            toast("Open Camera settings first");
        } else {
            MonitorService.start(this);
            if (!getSystemService(PowerManager.class).isIgnoringBatteryOptimizations(getPackageName())) allowBackground();
        }
    }

    @SuppressLint("BatteryLife") // a continuous recorder installed by its owner, not a Play Store app
    private void allowBackground() {
        if (getSystemService(PowerManager.class).isIgnoringBatteryOptimizations(getPackageName())) {
            toast("Android battery limit is already off. On some phones also enable Autostart.");
            return;
        }
        try {
            startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName())));
        } catch (ActivityNotFoundException e) {
            toast("Set CamNVR's battery use to Unrestricted in phone settings");
        }
    }

    private int videoHeight() { return getResources().getDisplayMetrics().widthPixels * 9 / 16; }

    private void floatLiveView() {
        if (!getPackageManager().hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
                || !enterPictureInPictureMode(new PictureInPictureParams.Builder().setAspectRatio(new Rational(16, 9)).build())) {
            toast("Floating view is not available. Check Picture-in-picture permission for CamNVR.");
        }
    }

    /** Pressing Home keeps the live view in a small floating window. */
    @Override protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        if (player != null && !openingDialog && getPackageManager().hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            enterPictureInPictureMode(new PictureInPictureParams.Builder().setAspectRatio(new Rational(16, 9)).build());
        }
    }

    /** Opening another screen from this app must not turn the live view into a floating window. */
    @Override public void startActivityForResult(Intent intent, int requestCode, Bundle options) {
        openingDialog = true;
        super.startActivityForResult(intent, requestCode, options);
    }

    @Override public void startIntentSenderForResult(IntentSender intent, int requestCode, Intent fillIn, int mask, int values, int extra, Bundle options)
            throws IntentSender.SendIntentException {
        openingDialog = true;
        super.startIntentSenderForResult(intent, requestCode, fillIn, mask, values, extra, options);
    }

    @Override protected void onResume() {
        super.onResume();
        openingDialog = false;
    }

    @Override public void onPictureInPictureModeChanged(boolean floating, Configuration configuration) {
        super.onPictureInPictureModeChanged(floating, configuration);
        controls.setVisibility(floating ? View.GONE : View.VISIBLE);
        int pad = floating ? 0 : (int) (16 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);
        scroll.setFitsSystemWindows(!floating);
        scroll.setPadding(0, 0, 0, 0);
        scroll.scrollTo(0, 0);
        playerView.setLayoutParams(new LinearLayout.LayoutParams(-1, floating ? -1 : videoHeight()));
        scroll.setFillViewport(floating);
        root.setLayoutParams(new ScrollView.LayoutParams(-1, floating ? -1 : -2));
    }

    private void startLive() {
        final int mine = ++generation;
        releasePlayer();
        Config config = new Config(this);
        if (!config.configured()) {
            liveStatus.setText("No camera yet. Open Camera settings.");
            return;
        }
        liveStatus.setText("Connecting live view…");
        new Thread(() -> {
            try {
                String url = config.withCredentials(Streams.choose(config).url);
                runOnUiThread(() -> { if (visible && mine == generation) play(url, mine); });
            } catch (Exception e) {
                runOnUiThread(() -> { if (visible && mine == generation) retryLive(mine, e.getMessage()); });
            }
        }).start();
    }

    private void play(String url, int mine) {
        player = new ExoPlayer.Builder(this)
                .setLoadControl(new DefaultLoadControl.Builder().setBufferDurationsMs(1000, 3000, 500, 1000).build())
                .build();
        playerView.setPlayer(player);
        player.addListener(new Player.Listener() {
            @Override public void onPlaybackStateChanged(int s) {
                if (s == Player.STATE_READY) liveStatus.setText("Live");
                if (s == Player.STATE_ENDED && mine == generation) retryLive(mine, "stream ended");
            }
            @Override public void onPlayerError(PlaybackException error) {
                if (mine == generation) retryLive(mine, error.getErrorCodeName());
            }
        });
        player.setMediaSource(new RtspMediaSource.Factory().setForceUseRtpTcp(true).createMediaSource(MediaItem.fromUri(url)));
        player.setVolume(0);
        player.setPlayWhenReady(true);
        player.prepare();
        lastPosition = -1;
        lastProgress = SystemClock.elapsedRealtime();
    }

    private void retryLive(int mine, String why) {
        liveStatus.setText("Live view: " + why + " (retrying in 5 s)");
        handler.postDelayed(() -> { if (visible && mine == generation) startLive(); }, 5000);
    }

    private void releasePlayer() {
        if (player != null) {
            playerView.setPlayer(null);
            player.release();
            player = null;
        }
    }

    private void connectDrive() {
        Identity.getAuthorizationClient(this).authorize(Drive.request())
                .addOnSuccessListener(this, result -> {
                    if (result.hasResolution() && result.getPendingIntent() != null) {
                        try {
                            startIntentSenderForResult(result.getPendingIntent().getIntentSender(), REQUEST_DRIVE, null, 0, 0, 0);
                        } catch (IntentSender.SendIntentException e) {
                            toast("Could not open Google sign-in: " + e.getMessage());
                        }
                    } else {
                        driveConnected();
                    }
                })
                .addOnFailureListener(this, e -> toast("Google Drive: " + e.getMessage()));
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_DRIVE) return;
        try {
            AuthorizationResult result = Identity.getAuthorizationClient(this).getAuthorizationResultFromIntent(data);
            if (result.getAccessToken() != null) driveConnected();
            else toast("Google Drive access was not granted");
        } catch (ApiException e) {
            toast("Google Drive sign-in failed (code " + e.getStatusCode() + "). Check the OAuth setup in the README.");
        }
    }

    private void driveConnected() {
        toast("Google Drive connected");
        UploadWorker.status = "";
        UploadWorker.enqueue(this, ExistingWorkPolicy.REPLACE); // skip any retry delay
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }
}
