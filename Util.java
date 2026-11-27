package com.camnvr.app.proto;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.util.regex.*;

final class Util {
    private Util() { }

    static String base64(byte[] b) { return Base64.getEncoder().encodeToString(b); }

    static byte[] readAll(InputStream in, int max) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            if (o.size() + n > max) throw new IOException("Reply too large");
            o.write(buf, 0, n);
        }
        return o.toByteArray();
    }

    static String md5(String s) {
        try {
            StringBuilder sb = new StringBuilder();
            for (byte b : MessageDigest.getInstance("MD5").digest(s.getBytes(StandardCharsets.UTF_8))) sb.append(String.format(Locale.US, "%02x", b & 0xff));
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Builds a Basic or Digest (MD5) Authorization value from a WWW-Authenticate challenge. */
    static String authorization(String challenge, String method, String uri, String user, String pass) {
        if (!challenge.startsWith("Digest")) return "Basic " + base64((user + ":" + pass).getBytes(StandardCharsets.UTF_8));
        Map<String, String> p = new HashMap<>();
        Matcher m = Pattern.compile("(\\w+)=(?:\"([^\"]*)\"|([^,\\s]+))").matcher(challenge);
        while (m.find()) p.put(m.group(1).toLowerCase(Locale.US), m.group(2) != null ? m.group(2) : m.group(3));
        String realm = p.getOrDefault("realm", ""), nonce = p.getOrDefault("nonce", "");
        String ha1 = md5(user + ":" + realm + ":" + pass), ha2 = md5(method + ":" + uri);
        String out = "Digest username=\"" + user + "\", realm=\"" + realm + "\", nonce=\"" + nonce + "\", uri=\"" + uri + "\"";
        String qop = p.get("qop");
        if (qop != null && Arrays.asList(qop.split("\\s*,\\s*")).contains("auth")) {
            String cnonce = md5(UUID.randomUUID().toString()).substring(0, 16), nc = "00000001";
            out += ", qop=auth, nc=" + nc + ", cnonce=\"" + cnonce + "\", response=\"" + md5(ha1 + ":" + nonce + ":" + nc + ":" + cnonce + ":auth:" + ha2) + "\"";
        } else {
            out += ", response=\"" + md5(ha1 + ":" + nonce + ":" + ha2) + "\"";
        }
        if (p.containsKey("opaque")) out += ", opaque=\"" + p.get("opaque") + "\"";
        return out;
    }
}
