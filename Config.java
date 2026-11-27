package com.camnvr.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** App settings. The camera password is encrypted with a key held in the Android Keystore. */
final class Config {
    final SharedPreferences p;
    Config(Context c) { p = c.getSharedPreferences("camnvr", Context.MODE_PRIVATE); }

    String host() { return p.getString("host", ""); }
    int port() { return p.getInt("port", 80); }
    String user() { return p.getString("user", "admin"); }
    String profile() { return p.getString("profile", ""); }
    int preRoll() { return p.getInt("preRoll", 5); }
    int postRoll() { return p.getInt("postRoll", 10); }
    boolean wifiOnly() { return p.getBoolean("wifiOnly", true); }
    boolean keepRunning() { return p.getBoolean("keepRunning", false); }
    void setKeepRunning(boolean on) { p.edit().putBoolean("keepRunning", on).commit(); }
    boolean configured() { return !host().isEmpty(); }

    String password() {
        String stored = p.getString("password", "");
        if (stored.isEmpty()) return "";
        try {
            byte[] all = Base64.decode(stored, Base64.NO_WRAP);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, all, 0, 12));
            return new String(c.doFinal(all, 12, all.length - 12), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    void setPassword(String value) {
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key());
            byte[] iv = c.getIV(), data = c.doFinal(value.getBytes(StandardCharsets.UTF_8));
            byte[] all = new byte[iv.length + data.length];
            System.arraycopy(iv, 0, all, 0, iv.length);
            System.arraycopy(data, 0, all, iv.length, data.length);
            p.edit().putString("password", Base64.encodeToString(all, Base64.NO_WRAP)).apply();
        } catch (Exception e) {
            throw new IllegalStateException("Could not store the password securely", e);
        }
    }

    private static SecretKey key() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (!ks.containsAlias("camnvr")) {
            KeyGenerator g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
            g.init(new KeyGenParameterSpec.Builder("camnvr", KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
            g.generateKey();
        }
        return (SecretKey) ks.getKey("camnvr", null);
    }

    /** Keeps the camera's RTSP port and path but uses the IP address the user entered. */
    String fixStreamHost(String rtsp) {
        Uri u = Uri.parse(rtsp);
        String authority = host() + (u.getPort() > 0 ? ":" + u.getPort() : "");
        return u.buildUpon().encodedAuthority(authority).build().toString();
    }

    String withCredentials(String rtsp) {
        if (user().isEmpty()) return rtsp;
        Uri u = Uri.parse(rtsp);
        return u.buildUpon().encodedAuthority(Uri.encode(user()) + ":" + Uri.encode(password()) + "@" + u.getEncodedAuthority()).build().toString();
    }
}
