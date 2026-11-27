package com.camnvr.app;

import android.content.Context;
import android.graphics.Bitmap;
import android.util.Log;
import androidx.annotation.NonNull;
import androidx.work.BackoffPolicy;
import androidx.work.Constraints;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkManager;
import androidx.work.Worker;
import androidx.work.WorkerParameters;
import com.google.android.gms.auth.GoogleAuthUtil;
import com.google.android.gms.auth.api.identity.AuthorizationResult;
import com.google.android.gms.auth.api.identity.Identity;
import com.google.android.gms.tasks.Tasks;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/** Uploads finished clips to Google Drive. A clip is deleted from the phone only after Drive confirms it. */
public class UploadWorker extends Worker {
    static volatile String status = "";
    static volatile boolean active;
    private static final String API = "https://www.googleapis.com/drive/v3/files";
    private static final String FOLDER = "CamNVR Clips";
    private static final long MAX_PENDING_BYTES = 2L * 1024 * 1024 * 1024;

    public UploadWorker(@NonNull Context context, @NonNull WorkerParameters params) { super(context, params); }

    static void enqueue(Context c) { enqueue(c, ExistingWorkPolicy.APPEND_OR_REPLACE); }

    static void enqueue(Context c, ExistingWorkPolicy policy) {
        limitStorage(c);
        Constraints constraints = new Constraints.Builder()
                .setRequiredNetworkType(new Config(c).wifiOnly() ? NetworkType.UNMETERED : NetworkType.CONNECTED).build();
        OneTimeWorkRequest work = new OneTimeWorkRequest.Builder(UploadWorker.class)
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS).build();
        WorkManager.getInstance(c).enqueueUniqueWork("upload", policy, work);
    }

    static File[] pending(Context c) {
        File[] files = ClipRecorder.clipDir(c).listFiles((d, n) -> n.endsWith(".mp4"));
        if (files == null) return new File[0];
        Arrays.sort(files); // names contain the date, so oldest first
        return files;
    }

    /** If uploads are blocked for a long time, the oldest clips are removed to protect phone storage. */
    private static void limitStorage(Context c) {
        File[] files = pending(c);
        long total = 0;
        for (File f : files) total += f.length();
        for (int i = 0; i < files.length - 1 && total > MAX_PENDING_BYTES; i++) {
            long size = files[i].length();
            if (files[i].delete()) total -= size;
        }
    }

    @NonNull @Override public Result doWork() {
        active = true;
        try { return uploadAll(); }
        finally { active = false; }
    }

    private Result uploadAll() {
        if (pending(getApplicationContext()).length == 0) return Result.success();
        String token = null;
        try {
            AuthorizationResult auth = Tasks.await(Identity.getAuthorizationClient(getApplicationContext()).authorize(Drive.request()), 30, TimeUnit.SECONDS);
            if (auth.hasResolution() || auth.getAccessToken() == null) {
                status = "Upload waiting: tap Connect Google Drive";
                return Result.retry();
            }
            token = auth.getAccessToken();
            String folder = folderId(token);
            for (File f : pending(getApplicationContext())) {
                if (isStopped()) return Result.retry();
                if (!f.exists()) continue;
                status = "Uploading " + f.getName();
                Bitmap picture = Alerts.thumbnail(f);
                String link = existingLink(token, f.getName(), folder);
                if (link == null) link = upload(token, folder, f);
                if (!f.delete()) throw new IOException("Could not remove uploaded clip");
                status = "Last upload: " + f.getName();
                Alerts.clipUploaded(getApplicationContext(), f.getName(), link, picture);
            }
            return Result.success();
        } catch (Exception e) {
            Log.w("CamNVR", "Upload failed", e);
            status = "Upload failed, will retry: " + e.getMessage();
            if (e instanceof HttpError && ((HttpError) e).code == 401 && token != null) {
                try { GoogleAuthUtil.clearToken(getApplicationContext(), token); }
                catch (Exception clearError) { Log.w("CamNVR", "Could not clear token", clearError); }
            }
            return Result.retry();
        }
    }

    private static class HttpError extends IOException {
        final int code;
        HttpError(int code, String body) { super("Drive error " + code + ": " + body); this.code = code; }
    }

    private static HttpURLConnection open(String url, String method, String token) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(20000);
        c.setReadTimeout(60000);
        c.setRequestMethod(method);
        c.setRequestProperty("Authorization", "Bearer " + token);
        return c;
    }

    private static String reply(HttpURLConnection c) throws IOException {
        int code = c.getResponseCode();
        InputStream in = code < 400 ? c.getInputStream() : c.getErrorStream();
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        if (in != null) try (InputStream s = in) {
            byte[] b = new byte[8192];
            int n;
            while ((n = s.read(b)) > 0) o.write(b, 0, n);
        }
        String text = o.toString("UTF-8");
        if (code < 200 || code >= 300) throw new HttpError(code, text.length() > 300 ? text.substring(0, 300) : text);
        return text;
    }

    private static JSONArray search(String token, String query) throws Exception {
        String url = API + "?fields=files(id,webViewLink)&q=" + URLEncoder.encode(query, "UTF-8");
        return new JSONObject(reply(open(url, "GET", token))).getJSONArray("files");
    }

    /** Looked up every run, so a deleted folder or a changed Google account is handled. */
    private static String folderId(String token) throws Exception {
        JSONArray found = search(token, "name='" + FOLDER + "' and mimeType='application/vnd.google-apps.folder' and trashed=false");
        if (found.length() > 0) return found.getJSONObject(0).getString("id");
        HttpURLConnection c = open(API + "?fields=id", "POST", token);
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        c.setDoOutput(true);
        byte[] body = new JSONObject().put("name", FOLDER).put("mimeType", "application/vnd.google-apps.folder")
                .toString().getBytes(StandardCharsets.UTF_8);
        try (OutputStream o = c.getOutputStream()) { o.write(body); }
        return new JSONObject(reply(c)).getString("id");
    }

    /** Avoids a duplicate if an earlier upload succeeded but its confirmation was lost. */
    private static String existingLink(String token, String name, String folder) throws Exception {
        JSONArray found = search(token, "name='" + name + "' and '" + folder + "' in parents and trashed=false");
        return found.length() == 0 ? null : found.getJSONObject(0).optString("webViewLink");
    }

    private static String upload(String token, String folder, File file) throws Exception {
        HttpURLConnection start = open("https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable&fields=id,webViewLink", "POST", token);
        start.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        start.setRequestProperty("X-Upload-Content-Type", "video/mp4");
        start.setRequestProperty("X-Upload-Content-Length", String.valueOf(file.length()));
        start.setDoOutput(true);
        byte[] meta = new JSONObject().put("name", file.getName()).put("parents", new JSONArray().put(folder))
                .toString().getBytes(StandardCharsets.UTF_8);
        try (OutputStream o = start.getOutputStream()) { o.write(meta); }
        reply(start);
        String session = start.getHeaderField("Location");
        if (session == null) throw new IOException("Drive did not start the upload");

        HttpURLConnection put = open(session, "PUT", token);
        put.setRequestProperty("Content-Type", "video/mp4");
        put.setDoOutput(true);
        put.setFixedLengthStreamingMode(file.length());
        try (InputStream in = new FileInputStream(file); OutputStream o = put.getOutputStream()) {
            byte[] b = new byte[65536];
            int n;
            while ((n = in.read(b)) > 0) o.write(b, 0, n);
        }
        return new JSONObject(reply(put)).optString("webViewLink");
    }
}
