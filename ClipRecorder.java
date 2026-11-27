package com.camnvr.app;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.SystemClock;
import android.util.Log;
import com.camnvr.app.proto.Depacketizer;
import com.camnvr.app.proto.Frame;
import com.camnvr.app.proto.MotionState;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Keeps the last few seconds of video in memory and writes MP4 clips while the camera reports motion.
 * Video is copied as sent by the camera (no re-encoding). All methods run on the video thread.
 */
class ClipRecorder {
    private static final long MAX_CLIP_US = 180_000_000L;
    private static final int MAX_BUFFER_BYTES = 32_000_000;

    private static final ExecutorService NOTIFIER = Executors.newSingleThreadExecutor();

    private final Context context;
    private final MotionState motion;
    private final long preRollUs;
    private final int width, height;
    private final ArrayDeque<Frame> buffer = new ArrayDeque<>();
    private int bufferBytes;
    private Depacketizer codec;
    private MediaMuxer muxer;
    private File partFile;
    private int track, samples;
    private long startUs, lastPtsUs;

    ClipRecorder(Context context, MotionState motion, int preRollSeconds, int width, int height) {
        this.context = context;
        this.motion = motion;
        this.preRollUs = preRollSeconds * 1_000_000L;
        this.width = width;
        this.height = height;
    }

    static File clipDir(Context c) {
        File d = new File(c.getFilesDir(), "clips");
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        return d;
    }

    boolean isRecording() { return muxer != null; }

    void onFrame(Depacketizer d, Frame f) throws IOException {
        codec = d;
        if (buffer.isEmpty() && !f.keyFrame) return; // a clip must begin on a key frame
        buffer.add(f);
        bufferBytes += f.data.length;
        trim(f.timeUs);
        if (muxer != null) {
            if (f.keyFrame && f.timeUs - startUs >= MAX_CLIP_US) {
                finish();
                start(f); // continue long motion in a new file
            }
            write(f);
        }
    }

    void onTick() throws IOException {
        boolean wanted = motion.shouldRecord(SystemClock.elapsedRealtime());
        if (wanted && muxer == null && codec != null && codec.hasConfig() && !buffer.isEmpty()) {
            start(buffer.peekFirst());
            for (Frame f : buffer) write(f);
        } else if (!wanted && muxer != null) {
            finish();
        }
    }

    /** Drops whole groups of pictures that are older than the pre-motion window. */
    private void trim(long newestUs) {
        while (true) {
            Frame nextKey = null;
            boolean first = true;
            for (Frame f : buffer) {
                if (!first && f.keyFrame) { nextKey = f; break; }
                first = false;
            }
            if (nextKey == null || (nextKey.timeUs > newestUs - preRollUs && bufferBytes <= MAX_BUFFER_BYTES)) break;
            while (buffer.peekFirst() != nextKey) bufferBytes -= buffer.removeFirst().data.length;
        }
        if (bufferBytes > MAX_BUFFER_BYTES) { buffer.clear(); bufferBytes = 0; }
    }

    private void start(Frame first) throws IOException {
        String name = "motion_" + new SimpleDateFormat("yyyy-MM-dd_HH-mm-ss-SSS", Locale.US).format(new Date()) + ".mp4";
        partFile = new File(clipDir(context), name + ".part");
        MediaFormat format = MediaFormat.createVideoFormat(codec.isHevc() ? "video/hevc" : "video/avc", width, height);
        if (codec.isHevc()) {
            format.setByteBuffer("csd-0", annexB(codec.vps(), codec.sps(), codec.pps()));
        } else {
            format.setByteBuffer("csd-0", annexB(codec.sps()));
            format.setByteBuffer("csd-1", annexB(codec.pps()));
        }
        MediaMuxer m = new MediaMuxer(partFile.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        try {
            track = m.addTrack(format);
            m.start();
        } catch (RuntimeException e) {
            m.release();
            throw new IOException("This phone cannot save the camera's video format. Try H.264 in the camera settings.", e);
        }
        muxer = m;
        startUs = first.timeUs;
        lastPtsUs = -1;
        samples = 0;
    }

    private void write(Frame f) throws IOException {
        long pts = Math.max(f.timeUs - startUs, lastPtsUs + 1000);
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        info.set(0, f.data.length, pts, f.keyFrame ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
        try {
            muxer.writeSampleData(track, ByteBuffer.wrap(f.data), info);
        } catch (RuntimeException e) {
            throw new IOException("Could not write the clip (is phone storage full?)", e);
        }
        lastPtsUs = pts;
        samples++;
    }

    /** Closes the current clip and queues it for upload. */
    void finish() {
        if (muxer == null) return;
        boolean ok = samples > 0;
        try {
            muxer.stop();
        } catch (RuntimeException e) {
            Log.w("CamNVR", "Could not finish clip", e);
            ok = false;
        } finally {
            muxer.release();
            muxer = null;
        }
        String path = partFile.getPath();
        File clip = new File(path.substring(0, path.length() - ".part".length()));
        if (ok && partFile.renameTo(clip)) {
            Context app = context.getApplicationContext();
            // Off the video thread. Notify before queuing, so the clip still exists for its thumbnail.
            NOTIFIER.execute(() -> {
                try { Alerts.clipSaved(app, clip.getName(), Alerts.thumbnail(clip)); }
                catch (RuntimeException e) { Log.w("CamNVR", "Notification failed", e); }
                UploadWorker.enqueue(app);
            });
        } else if (!partFile.delete()) {
            Log.w("CamNVR", "Could not delete broken clip");
        }
    }

    /** Call when the stream reconnects: timestamps restart, so old frames cannot be joined. */
    void reset() {
        finish();
        buffer.clear();
        bufferBytes = 0;
        codec = null;
    }

    private static ByteBuffer annexB(byte[]... nals) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] n : nals) {
            o.write(0); o.write(0); o.write(0); o.write(1);
            o.write(n, 0, n.length);
        }
        return ByteBuffer.wrap(o.toByteArray());
    }
}
