package com.camnvr.app;

import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import com.camnvr.app.proto.Onvif;
import com.camnvr.app.proto.RtspClient;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Picks the camera stream. In automatic mode: highest resolution first, and H.265 over H.264 at the same
 * resolution when this phone can play H.265. The codec is read from the stream itself, because many
 * cameras report H.265 streams as H.264 over ONVIF.
 */
final class Streams {
    static final class Choice {
        Onvif.Profile profile;
        String url, codec;
        String label() { return codec + " " + profile.width + "x" + profile.height; }
    }

    private Streams() { }

    static Choice choose(Config config) throws IOException {
        Onvif onvif = new Onvif(config.host(), config.port(), config.user(), config.password());
        onvif.connect();
        List<Onvif.Profile> profiles = onvif.getProfiles();
        for (Onvif.Profile p : profiles) {
            if (!p.token.equals(config.profile())) continue;
            Choice c = probe(config, onvif, p); // the user's manual choice
            if (c == null) throw new IOException("Selected stream is not H.264/H.265, or this phone cannot play it");
            return c;
        }
        List<Onvif.Profile> sorted = new ArrayList<>(profiles);
        sorted.sort((a, b) -> Long.compare((long) b.width * b.height, (long) a.width * a.height));
        Choice best = null;
        IOException failure = null;
        for (Onvif.Profile p : sorted) {
            if (best != null && (long) p.width * p.height < (long) best.profile.width * best.profile.height) break;
            try {
                Choice c = probe(config, onvif, p);
                if (c != null && (best == null || c.codec.equals("H.265") && !best.codec.equals("H.265"))) best = c;
            } catch (IOException e) {
                failure = e;
            }
        }
        if (best != null) return best;
        if (failure != null) throw failure;
        throw new IOException("No usable stream. Set the camera to H.264 or H.265.");
    }

    private static Choice probe(Config config, Onvif onvif, Onvif.Profile p) throws IOException {
        Choice c = new Choice();
        c.profile = p;
        c.url = config.fixStreamHost(onvif.getStreamUri(p.token));
        try (RtspClient client = new RtspClient(c.url, config.user(), config.password())) {
            c.codec = client.probeCodec();
        }
        if (c.codec == null || c.codec.equals("H.265") && !phonePlaysHevc()) return null;
        return c;
    }

    private static boolean phonePlaysHevc() {
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (info.isEncoder()) continue;
            for (String type : info.getSupportedTypes()) if (type.equalsIgnoreCase("video/hevc")) return true;
        }
        return false;
    }
}
