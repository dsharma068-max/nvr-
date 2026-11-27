package com.camnvr.app.proto;

import java.io.IOException;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.*;

/** WS-Discovery: asks ONVIF cameras on the local network to identify themselves. */
public final class Discovery {
    private Discovery() { }

    /** Returns "host:port" entries. */
    public static List<String> search(int millis) throws IOException {
        String probe = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><e:Envelope xmlns:e=\"http://www.w3.org/2003/05/soap-envelope\" "
                + "xmlns:w=\"http://schemas.xmlsoap.org/ws/2004/08/addressing\" xmlns:d=\"http://schemas.xmlsoap.org/ws/2005/04/discovery\" "
                + "xmlns:dn=\"http://www.onvif.org/ver10/network/wsdl\"><e:Header><w:MessageID>uuid:" + UUID.randomUUID() + "</w:MessageID>"
                + "<w:To>urn:schemas-xmlsoap-org:ws:2005:04:discovery</w:To><w:Action>http://schemas.xmlsoap.org/ws/2005/04/discovery/Probe</w:Action>"
                + "</e:Header><e:Body><d:Probe><d:Types>dn:NetworkVideoTransmitter</d:Types></d:Probe></e:Body></e:Envelope>";
        byte[] data = probe.getBytes(StandardCharsets.UTF_8);
        Set<String> found = new LinkedHashSet<>();
        try (DatagramSocket s = new DatagramSocket()) {
            s.send(new DatagramPacket(data, data.length, InetAddress.getByName("239.255.255.250"), 3702));
            long end = System.currentTimeMillis() + millis;
            byte[] buf = new byte[65536];
            Pattern p = Pattern.compile("http://(\\d{1,3}(?:\\.\\d{1,3}){3})(?::(\\d{1,5}))?/onvif/");
            while (System.currentTimeMillis() < end) {
                s.setSoTimeout((int) Math.max(1, end - System.currentTimeMillis()));
                DatagramPacket r = new DatagramPacket(buf, buf.length);
                try { s.receive(r); } catch (SocketTimeoutException e) { break; }
                Matcher m = p.matcher(new String(r.getData(), 0, r.getLength(), StandardCharsets.UTF_8));
                if (m.find()) found.add(r.getAddress().getHostAddress() + ":" + (m.group(2) == null ? "80" : m.group(2)));
            }
        }
        return new ArrayList<>(found);
    }
}
