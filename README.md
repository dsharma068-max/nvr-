# CamNVR

Android app (Android 8.0+) for ONVIF Wi-Fi cameras: live view, and motion clips saved to Google Drive.
Recording is triggered only by the **camera's own motion detection** (ONVIF events). The app does not analyse the picture.

## 1. Build the APK free on GitHub (use a computer)
1. Create a **private** repository at github.com. Keep it private: it holds your app signing key.
2. Unzip this project. On the new repository page choose "uploading an existing file", drag in everything
   *inside* the CamNVR folder, and commit.
3. Check that `.github/workflows/build.yml` is in the repository. Hidden folders are often skipped. If it is
   missing, use Add file > Create new file, type `.github/workflows/build.yml` as the name, paste in the
   contents of `build.yml` from the unzipped folder (a visible copy), and commit.
4. Open the Actions tab > Build APK. Wait for it to finish (run it with "Run workflow" if needed).
5. Open the finished run, download **CamNVR-apk**, unzip it, and copy `app-debug.apk` to your phone.
6. Open the APK on the phone and allow installing from that source.

A red (failed) build: copy the error lines from the log and send them to whoever is maintaining the code.

(Alternative: open the folder in Android Studio and choose Build > Build APK.)

## 2. Allow Google Drive uploads (once, free)
Google requires every app to be registered before it can use Drive.
1. Go to console.cloud.google.com and create a project.
2. APIs & Services > Library > **Google Drive API** > Enable.
3. Open **Google Auth Platform** (OAuth consent screen). Enter an app name and your email, audience **External**.
4. Data Access > add the scope `https://www.googleapis.com/auth/drive.file`.
5. Audience > add your Gmail as a test user. Test-mode access expires after 7 days, so once it works,
   choose **Publish app** to avoid signing in again every week.
6. Clients > Create client > **Android**:
   - Package name: `com.camnvr.app`
   - SHA-1: `92:6C:1C:23:05:75:C3:D4:20:9E:19:B6:C8:6E:F3:C5:EF:8C:B0:8E`

There is no client ID or secret to paste into the app.
The app can only see files that it created. Clips go into the Drive folder **CamNVR Clips**.

## 3. Prepare the camera
- Enable **ONVIF** and set an ONVIF username and password (often separate from the camera app login).
- Enable **motion detection** in the camera's own app, and set its area and sensitivity.
- **Best codec:** in the camera's settings choose **H.265 (HEVC)** on the main stream if it is offered. It
  usually needs much less storage than H.264 at similar quality. The app saves exactly what the camera sends
  (no re-encoding), so it cannot switch an H.264 camera to H.265 by itself. Turn off "smart codec" /
  H.265+ / H.264+ and B-frames if clips play unevenly.
- Give the camera a fixed IP address in your router.

## 4. Use the app
1. Camera settings > Find cameras (or type the IP) > enter port and login.
2. Tap Test camera and choose stream. **Automatic** (recommended) takes the highest resolution, and H.265
   over H.264 at the same resolution if the phone can play it. The status shows what is in use.
3. Save. The live view starts.
4. Connect Google Drive.
5. Tap Start 24/7 motion recording, accept the battery prompt, then walk in front of the camera. "Last motion" should show a time, and a clip
   should upload shortly after the motion ends.

## 24/7 background running
- Allow **notifications**, and tap **Allow 24/7 background running**.
- Xiaomi, Oppo, Vivo, Realme, Samsung and similar have extra battery controls: set CamNVR to
  Unrestricted, enable **Autostart** where it exists, and remove it from any "sleeping apps" list.
- Keep the phone on its charger, on the same network as the camera. A spare phone is ideal. Keep it cool,
  and check the battery now and then for swelling.
- Recording resumes after a phone restart or app update. **If the phone has a screen lock, unlock it once
  after restarting.** Only the app's Stop button turns recording off. Force stop in Android settings also
  stops it until you open the app again.
- A watchdog checks about every 15 minutes (Android may delay it) and restarts a stopped recorder where
  Android allows.
- If motion events or video fail for about 90 seconds, you get a **Camera problem** notification. It cannot
  warn you if the phone is off or Android has killed the whole app.
- No Android app can guarantee gap-free 24/7 running. Motion during a reconnect, restart or power cut is missed.

## Live view and notifications
- Live view starts when the app opens and reconnects by itself, including when the picture freezes.
- Press Home, or tap **Floating live view**, to keep it in a small window over other apps. Closing that
  window stops live view, not recording. Android does not show it while the screen is off.
- Every saved clip gives a notification with a picture. After upload the same notification changes to
  "in Google Drive"; tap it to view. Only the latest 30 or so stay in the notification list. Long motion
  makes one clip, and one notification, about every 3 minutes.
- For sound and pop-up style, open Android's notification settings for CamNVR > Motion clips.

## Behaviour and limits
- One camera. Clips are **video only (no sound)**; live view is muted.
- Default: 5 s before motion and 10 s after. Footage before motion starts on a key frame, so it can be a bit
  longer. It is shorter right after connecting. Long motion is split at about 3 minutes.
- If a camera never sends "motion ended", that motion times out after about 2 minutes without another event.
- Clips wait on the phone while offline and are deleted after Drive confirms them. Waiting clips are capped
  at about 2 GB; the **oldest are then deleted**.
- Drive storage is not cleaned up automatically. Delete old clips to avoid filling it.
- The app uses a second video connection for live view. If the camera allows only one, use live view with
  recording stopped.
- ONVIF and RTSP are unencrypted. Use them on your home network and do not port-forward the camera.
- This is a personal "debug" build, not a Play Store release.

## Test status
The camera protocol code (ONVIF login and event parsing, motion timing, RTSP login, H.264/H.265 stream
assembly) was tested against a simulated camera. The Android screens, MP4 saving, live view, camera
discovery, notifications, boot start, floating view and Drive upload have **not** been compiled or run yet, and no real camera has been tested.
