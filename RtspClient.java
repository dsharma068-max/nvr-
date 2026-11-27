package com.camnvr.app.proto;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** RTSP over TCP (interleaved), video track only. */
public class RtspClient implements Closeable {
    public interface Listener {
        /** Called for every complete video frame; the depacketizer holds the codec settings. */
        void onFrame(Depacketizer codec, Frame frame);
        /** Called after each packet so timers keep running even between frames. */
        void onTick();
    }

    private final String url, user, pass;
    private volatile boolean closed;
    private Socket socket;
    private DataInputStream in;
    private OutputStream out;
    private int cseq;
    private String challenge, session;
    private int sessionTimeoutSec = 60;

    private static class Reply {
        int code;
        final Map<String, String> headers = new HashMap<>();
        String body = "";
    }

    public RtspClient(String url, String user, String pass) {
        this.url = stripCredentials(url);
        this.user = user;
        this.pass = pass;
    }

    static String stripCredentials(String url) {
        int start = url.indexOf("://") + 3;
        int slash = url.indexOf('/', start);
        int at = url.lastIndexOf('@', slash < 0 ? url.length() - 1 : slash);
        return at >= start ? url.substring(0, start) + url.substring(at + 1) : url;
    }

    /** Asks the camera which codec a stream really uses: "H.265", "H.264" or null if unsupported. */
    public String probeCodec() throws IOException {
        open();
        try {
            for (String line : request("DESCRIBE", url, "Accept: application/sdp\r\n").body.split("\r?\n")) {
                String l = line.toUpperCase(Locale.US);
                if (!l.startsWith("A=RTPMAP:")) continue;
                if (l.contains("H265/") || l.contains("HEVC/")) return "H.265";
                if (l.contains("H264/")) return "H.264";
            }
            return null;
        } finally {
            socket.close();
        }
    }

    private void open() throws IOException {
        URI u = URI.create(url);
        socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(u.getHost(), u.getPort() < 0 ? 554 : u.getPort()), 8000);
            socket.setSoTimeout(15000);
            in = new DataInputStream(new BufferedInputStream(socket.getInputStream(), 65536));
            out = socket.getOutputStream();
        } catch (IOException e) {
            socket.close();
            throw e;
        }
    }

    /** Connects and reads the stream until close() is called or the connection fails. */
    public void run(Listener listener) throws IOException {
        if (closed) return;
        open();
        try {
            if (closed) return; // close() may have been called while connecting
            Reply describe = request("DESCRIBE", url, "Accept: application/sdp\r\n");
            String base = describe.headers.getOrDefault("content-base", url);

            String control = null, fmtp = "", payload = null;
            Boolean hevc = null;
            boolean video = false;
            for (String line : describe.body.split("\r?\n")) {
                if (line.startsWith("m=")) {
                    if (video && hevc != null) break;
                    video = line.startsWith("m=video");
                    String[] f = line.split(" ");
                    payload = video && f.length > 3 ? f[3] : null;
                } else if (video && line.startsWith("a=control:")) {
                    control = line.substring(10).trim();
                } else if (video && line.startsWith("a=rtpmap:" + payload + " ")) {
                    String codec = line.toUpperCase(Locale.US);
                    if (codec.contains("H264/")) hevc = false;
                    else if (codec.contains("H265/") || codec.contains("HEVC/")) hevc = true;
                } else if (video && line.startsWith("a=fmtp:" + payload + " ")) {
                    fmtp = line.substring(line.indexOf(' ') + 1);
                }
            }
            if (hevc == null) throw new IOException("Stream is not H.264 or H.265. Change the codec in the camera settings.");

            final Depacketizer[] codec = new Depacketizer[1];
            codec[0] = new Depacketizer(hevc, f -> listener.onFrame(codec[0], f));
            for (String part : fmtp.split(";")) {
                int eq = part.indexOf('=');
                if (eq < 0) continue;
                String name = part.substring(0, eq).trim().toLowerCase(Locale.US);
                if (name.startsWith("sprop-")) {
                    for (String b64 : part.substring(eq + 1).trim().split(",")) {
                        try { codec[0].parameterSet(Base64.getDecoder().decode(b64)); } catch (IllegalArgumentException ignored) { }
                    }
                }
            }

            String track;
            if (control == null || control.equals("*")) track = base;
            else if (control.startsWith("rtsp://")) track = control;
            else track = base.endsWith("/") ? base + control : base + "/" + control;

            Reply setup = request("SETUP", track, "Transport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n");
            String s = setup.headers.get("session");
            if (s == null) throw new IOException("Camera did not open an RTSP session");
            String[] sp = s.split(";");
            session = sp[0].trim();
            for (String x : sp) {
                if (x.trim().startsWith("timeout=")) {
                    try { sessionTimeoutSec = Integer.parseInt(x.trim().substring(8)); } catch (NumberFormatException ignored) { }
                }
            }
            request("PLAY", base, "Range: npt=0.000-\r\n");

            long keepEvery = Math.max(5, sessionTimeoutSec / 2) * 1000L;
            long nextKeep = System.currentTimeMillis() + keepEvery;
            long lastVideo = System.currentTimeMillis();
            byte[] buf = new byte[65536];
            while (!closed) {
                int c = in.readUnsignedByte();
                if (c == '$') {
                    int channel = in.readUnsignedByte();
                    int len = in.readUnsignedShort();
                    in.readFully(buf, 0, len);
                    if (channel == 0) { codec[0].packet(buf, len); lastVideo = System.currentTimeMillis(); }
                } else if (c == 'R') {
                    readReply('R'); // answer to a keep-alive
                }
                listener.onTick();
                long now = System.currentTimeMillis();
                if (now - lastVideo > 15000) throw new IOException("Video stream stalled");
                if (now >= nextKeep) {
                    send("OPTIONS", base, "");
                    nextKeep = now + keepEvery;
                }
            }
        } catch (IOException e) {
            if (!closed) throw e;
        } finally {
            socket.close();
        }
    }

    private void send(String method, String target, String extra) throws IOException {
        StringBuilder r = new StringBuilder(method).append(' ').append(target).append(" RTSP/1.0\r\nCSeq: ").append(++cseq)
                .append("\r\nUser-Agent: CamNVR\r\n").append(extra);
        if (session != null) r.append("Session: ").append(session).append("\r\n");
        if (challenge != null) r.append("Authorization: ").append(Util.authorization(challenge, method, target, user, pass)).append("\r\n");
        r.append("\r\n");
        out.write(r.toString().getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private Reply request(String method, String target, String extra) throws IOException {
        for (int attempt = 0; attempt < 2; attempt++) {
            send(method, target, extra);
            int c;
            // Skip any video packets that arrive before the reply.
            while ((c = in.readUnsignedByte()) == '$') {
                in.readUnsignedByte();
                int len = in.readUnsignedShort();
                in.readFully(new byte[len]);
            }
            Reply r = readReply(c);
            if (r.code == 200) return r;
            if (r.code == 401 && attempt == 0 && r.headers.containsKey("www-authenticate")) {
                challenge = r.headers.get("www-authenticate");
                continue;
            }
            throw new IOException(r.code == 401 ? "Camera rejected the username or password" : method + " failed: RTSP " + r.code);
        }
        throw new IOException(method + " failed");
    }

    private Reply readReply(int firstByte) throws IOException {
        Reply r = new Reply();
        String status = (char) firstByte + line();
        String[] f = status.split(" ");
        if (!status.startsWith("RTSP/") || f.length < 2) throw new IOException("Unexpected RTSP reply");
        try { r.code = Integer.parseInt(f[1]); } catch (NumberFormatException e) { throw new IOException("Unexpected RTSP reply"); }
        String l;
        int count = 0;
        while (!(l = line()).isEmpty()) {
            if (++count > 100) throw new IOException("Too many RTSP headers");
            int colon = l.indexOf(':');
            if (colon < 0) continue;
            String name = l.substring(0, colon).trim().toLowerCase(Locale.US), value = l.substring(colon + 1).trim();
            // Prefer the Digest challenge when the camera offers both.
            if (name.equals("www-authenticate") && r.headers.containsKey(name) && !value.startsWith("Digest")) continue;
            r.headers.put(name, value);
        }
        int len;
        try { len = Integer.parseInt(r.headers.getOrDefault("content-length", "0")); } catch (NumberFormatException e) { throw new IOException("Bad RTSP length"); }
        if (len < 0 || len > 100000) throw new IOException("Bad RTSP length");
        byte[] body = new byte[len];
        in.readFully(body);
        r.body = new String(body, StandardCharsets.UTF_8);
        return r;
    }

    private String line() throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != '\n') {
            if (c < 0) throw new EOFException("Camera closed the connection");
            if (c != '\r') o.write(c);
            if (o.size() > 8192) throw new IOException("RTSP line too long");
        }
        return o.toString("UTF-8");
    }

    @Override public void close() {
        closed = true;
        Socket s = socket;
        if (s != null) try { s.close(); } catch (IOException ignored) { }
    }
}
