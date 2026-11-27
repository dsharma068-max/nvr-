package com.camnvr.app.proto;

/** One complete video picture in Annex-B form (each NAL unit starts with 00 00 00 01). */
public class Frame {
    public final byte[] data;
    public final long timeUs;
    public final boolean keyFrame;
    public Frame(byte[] data, long timeUs, boolean keyFrame) { this.data = data; this.timeUs = timeUs; this.keyFrame = keyFrame; }
}
