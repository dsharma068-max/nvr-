package com.camnvr.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.text.InputType;
import android.view.WindowManager;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import com.camnvr.app.proto.Discovery;
import com.camnvr.app.proto.Onvif;
import java.util.List;

public class SettingsActivity extends Activity {
    private EditText host, port, user, password, preRoll, postRoll;
    private CheckBox wifiOnly;
    private TextView result;
    private String profile;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        Config c = new Config(this);
        profile = c.profile();
        LinearLayout root = Ui.column(this);
        Ui.button(this, root, "Find cameras on this Wi-Fi", this::discover);
        host = Ui.field(this, root, "Camera IP address", c.host(), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        port = Ui.field(this, root, "ONVIF port (often 80, 8000, 8080, 8899 or 2020)", String.valueOf(c.port()), InputType.TYPE_CLASS_NUMBER);
        user = Ui.field(this, root, "ONVIF username", c.user(), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        password = Ui.field(this, root, "ONVIF password", c.password(), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        Ui.button(this, root, "Test camera and choose stream", this::test);
        result = Ui.text(this, root, "");
        preRoll = Ui.field(this, root, "Seconds to save before motion (0-20)", String.valueOf(c.preRoll()), InputType.TYPE_CLASS_NUMBER);
        postRoll = Ui.field(this, root, "Seconds to save after motion (3-60)", String.valueOf(c.postRoll()), InputType.TYPE_CLASS_NUMBER);
        wifiOnly = new CheckBox(this);
        wifiOnly.setText("Upload only on unmetered Wi-Fi");
        wifiOnly.setChecked(c.wifiOnly());
        root.addView(wifiOnly);
        Ui.button(this, root, "Save", this::save);
        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        scroll.addView(root);
        setContentView(scroll);
    }

    private static int number(EditText e, int min, int max, int fallback) {
        try { return Math.max(min, Math.min(max, Integer.parseInt(e.getText().toString().trim()))); }
        catch (NumberFormatException x) { return fallback; }
    }

    private void discover() {
        result.setText("Searching…");
        new Thread(() -> {
            WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            WifiManager.MulticastLock lock = wifi.createMulticastLock("camnvr:discovery");
            try {
                lock.acquire();
                List<String> found = Discovery.search(4000);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    result.setText(found.isEmpty() ? "No camera found. Enter its IP address (shown in your router or camera app)." : "");
                    if (found.isEmpty()) return;
                    new AlertDialog.Builder(this).setTitle("Cameras").setItems(found.toArray(new String[0]), (d, i) -> {
                        String[] parts = found.get(i).split(":");
                        host.setText(parts[0]);
                        port.setText(parts[1]);
                    }).show();
                });
            } catch (Exception e) {
                runOnUiThread(() -> result.setText("Search failed: " + e.getMessage()));
            } finally {
                if (lock.isHeld()) lock.release();
            }
        }).start();
    }

    private void test() {
        String h = host.getText().toString().trim(), u = user.getText().toString(), pw = password.getText().toString();
        int pt = number(port, 1, 65535, 80);
        result.setText("Testing…");
        new Thread(() -> {
            try {
                Onvif onvif = new Onvif(h, pt, u, pw);
                onvif.connect();
                List<Onvif.Profile> profiles = onvif.getProfiles();
                String events;
                try {
                    Onvif.Subscription s = onvif.subscribe();
                    events = "Motion event service: connected. Wave in front of the camera after starting to confirm it sends motion.";
                    try { onvif.unsubscribe(s); } catch (Exception ignored) { }
                } catch (Exception e) {
                    events = "Motion event service FAILED: " + e.getMessage();
                }
                String message = events;
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    result.setText(message);
                    String[] names = new String[profiles.size() + 1];
                    names[0] = "Automatic: best quality (recommended)";
                    for (int i = 0; i < profiles.size(); i++) names[i + 1] = profiles.get(i).toString();
                    new AlertDialog.Builder(this).setTitle("Choose stream (live view and clips)")
                            .setItems(names, (d, i) -> {
                                profile = i == 0 ? "" : profiles.get(i - 1).token;
                                result.setText(message + "\nStream: " + names[i]);
                            }).show();
                });
            } catch (Exception e) {
                runOnUiThread(() -> result.setText("Failed: " + e.getMessage()));
            }
        }).start();
    }

    private void save() {
        String h = host.getText().toString().trim();
        if (!h.matches("[A-Za-z0-9.\\-]+")) {
            result.setText("Enter only the IP address, for example 192.168.1.50");
            return;
        }
        Config c = new Config(this);
        c.setPassword(password.getText().toString());
        c.p.edit().putString("host", h).putInt("port", number(port, 1, 65535, 80))
                .putString("user", user.getText().toString().trim()).putString("profile", profile)
                .putInt("preRoll", number(preRoll, 0, 20, 5)).putInt("postRoll", number(postRoll, 3, 60, 10))
                .putBoolean("wifiOnly", wifiOnly.isChecked()).apply();
        // New camera settings take effect after the recorder restarts.
        boolean resume = c.keepRunning();
        stopService(new Intent(this, MonitorService.class));
        if (resume) MonitorService.start(this);
        UploadWorker.enqueue(this, androidx.work.ExistingWorkPolicy.REPLACE);
        finish();
    }
}
