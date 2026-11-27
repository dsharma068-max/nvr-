package com.camnvr.app.proto;

import java.io.ByteArrayOutputStream;

/** Turns H.264 (RFC 6184) or H.265 (RFC 7798) RTP packets into whole frames. */
public class Depacketizer {
    public interface Sink { void onFrame(Frame f); }
    private static final int MAX_FRAME = 8_000_000;

    private final boolean hevc;
    private final Sink sink;
    private final ByteArrayOutputStream frame = new ByteArrayOutputStream();
    private final ByteArrayOutputStream fragment = new ByteArrayOutputStream();
    private byte[] vps, sps, pps;
    private boolean inFragment, damaged, key, hasPicture;
    private int lastSeq = -1;
    private long lastTs = -1, extendedTs;

    public Depacketizer(boolean hevc, Sink sink) { this.hevc = hevc; this.sink = sink; }

    public boolean isHevc() { return hevc; }
    public synchronized byte[] vps() { return vps; }
    public synchronized byte[] sps() { return sps; }
    public synchronized byte[] pps() { return pps; }
    public synchronized boolean hasConfig() { return sps != null && pps != null && (!hevc || vps != null); }

    /** Stores a parameter set (from the session description or from the stream). */
    public synchronized void parameterSet(byte[] n) {
        if (n.length < 2) return;
        int t = type(n[0]);
        if (hevc) {
            if (t == 32) vps = n; else if (t == 33) sps = n; else if (t == 34) pps = n;
        } else {
            if (t == 7) sps = n; else if (t == 8) pps = n;
        }
    }

    private int type(byte first) { return hevc ? (first >> 1) & 0x3f : first & 0x1f; }

    public synchronized void packet(byte[] p, int len) {
        if (len < 12 || (p[0] & 0xc0) != 0x80) return;
        int offset = 12 + 4 * (p[0] & 0x0f);
        if ((p[0] & 0x10) != 0) {
            if (len < offset + 4) return;
            offset += 4 + 4 * (((p[offset + 2] & 0xff) << 8) | (p[offset + 3] & 0xff));
        }
        int end = len;
        if ((p[0] & 0x20) != 0) end -= p[len - 1] & 0xff;
        if (end - offset < (hevc ? 3 : 2)) return;
        boolean marker = (p[1] & 0x80) != 0;
        int seq = ((p[2] & 0xff) << 8) | (p[3] & 0xff);
        long ts = ((p[4] & 0xffL) << 24) | ((p[5] & 0xffL) << 16) | ((p[6] & 0xffL) << 8) | (p[7] & 0xffL);
        boolean gap = lastSeq >= 0 && seq != ((lastSeq + 1) & 0xffff);
        lastSeq = seq;
        if (lastTs < 0) {
            lastTs = ts;
        } else if (ts != lastTs) {
            if (frame.size() > 0) emit(); // camera omitted the end-of-frame marker
            extendedTs += (int) (ts - lastTs); // signed 32-bit difference handles wrap-around
            lastTs = ts;
        }
        if (gap) { damaged = true; inFragment = false; fragment.reset(); }

        int t = type(p[offset]);
        if (!hevc && t >= 1 && t <= 23 || hevc && t < 48) {
            nal(p, offset, end - offset);
        } else if (t == (hevc ? 48 : 24)) { // several small NAL units in one packet
            int i = offset + (hevc ? 2 : 1);
            while (i + 2 <= end) {
                int n = ((p[i] & 0xff) << 8) | (p[i + 1] & 0xff);
                i += 2;
                if (n == 0 || i + n > end) break;
                nal(p, i, n);
                i += n;
            }
        } else if (t == (hevc ? 49 : 28)) { // one large NAL unit split over packets
            int fuIndex = offset + (hevc ? 2 : 1);
            byte fu = p[fuIndex];
            if ((fu & 0x80) != 0) {
                fragment.reset();
                inFragment = true;
                if (hevc) {
                    fragment.write((p[offset] & 0x81) | ((fu & 0x3f) << 1));
                    fragment.write(p[offset + 1]);
                } else {
                    fragment.write((p[offset] & 0xe0) | (fu & 0x1f));
                }
            }
            if (inFragment) {
                fragment.write(p, fuIndex + 1, end - fuIndex - 1);
                if (fragment.size() > MAX_FRAME) { damaged = true; inFragment = false; fragment.reset(); }
                else if ((fu & 0x40) != 0) {
                    byte[] whole = fragment.toByteArray();
                    inFragment = false;
                    fragment.reset();
                    nal(whole, 0, whole.length);
                }
            }
        }
        if (marker) emit();
    }

    private void nal(byte[] b, int off, int len) {
        int t = type(b[off]);
        if (hevc ? (t >= 32 && t <= 34) : (t == 7 || t == 8)) {
            byte[] copy = new byte[len];
            System.arraycopy(b, off, copy, 0, len);
            parameterSet(copy);
            return; // kept in the file's header instead of in each frame
        }
        if (hevc ? t == 35 : t == 9) return; // access unit delimiter
        if (hevc ? t < 32 : t <= 5) hasPicture = true;
        if (hevc ? (t >= 16 && t <= 21) : t == 5) key = true;
        if (frame.size() + len > MAX_FRAME) { damaged = true; return; }
        frame.write(0); frame.write(0); frame.write(0); frame.write(1);
        frame.write(b, off, len);
    }

    private void emit() {
        if (hasPicture && !damaged) sink.onFrame(new Frame(frame.toByteArray(), extendedTs * 100 / 9, key));
        frame.reset();
        hasPicture = false;
        key = false;
        damaged = false;
    }
}
