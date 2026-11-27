package com.camnvr.app.proto;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.text.SimpleDateFormat;
import java.util.*;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.*;

/** Minimal ONVIF client: device info, media profiles, stream URI and PullPoint events. */
public class Onvif {
    private static final String NS_DEV = "http://www.onvif.org/ver10/device/wsdl";
    private static final String NS_MEDIA = "http://www.onvif.org/ver10/media/wsdl";
    private static final String NS_EVENT = "http://www.onvif.org/ver10/events/wsdl";
    private static final String NS_WSNT = "http://docs.oasis-open.org/wsn/b-2";

    public static class Profile {
        public String token, name, encoding = "";
        public int width, height;
        @Override public String toString() { return name + " (" + encoding + " " + width + "x" + height + ")"; }
    }

    /** A pull-point subscription. Reference parameters must be echoed in later requests. */
    public static class Subscription {
        public String address;
        String referenceHeaders = "";
    }

    private final String deviceUrl, user, pass;
    private String mediaUrl, eventUrl;
    private long clockOffsetMs;

    public Onvif(String host, int port, String user, String pass) {
        this.deviceUrl = "http://" + host + ":" + port + "/onvif/device_service";
        this.user = user;
        this.pass = pass;
    }

    /** Reads the camera clock (needed for password digests) and service addresses. */
    public void connect() throws IOException {
        syncClock();
        Document d = call(deviceUrl, "<GetCapabilities xmlns=\"" + NS_DEV + "\"><Category>All</Category></GetCapabilities>", "", true, 10000);
        mediaUrl = serviceUrl(d, "Media");
        eventUrl = serviceUrl(d, "Events");
        if (mediaUrl == null) throw new IOException("Camera did not report an ONVIF media service");
    }

    private void syncClock() {
        try {
            Document d = call(deviceUrl, "<GetSystemDateAndTime xmlns=\"" + NS_DEV + "\"/>", "", false, 10000);
            Element utc = first(d.getDocumentElement(), "UTCDateTime");
            if (utc == null) return;
            Calendar c = new GregorianCalendar(TimeZone.getTimeZone("UTC"), Locale.US);
            c.clear();
            c.set(num(utc, "Year"), num(utc, "Month") - 1, num(utc, "Day"), num(utc, "Hour"), num(utc, "Minute"), num(utc, "Second"));
            clockOffsetMs = c.getTimeInMillis() - System.currentTimeMillis();
        } catch (IOException | RuntimeException ignored) {
            clockOffsetMs = 0; // the next authenticated call reports any real connection problem
        }
    }

    private String serviceUrl(Document d, String tag) {
        NodeList list = d.getElementsByTagNameNS("*", tag);
        for (int i = 0; i < list.getLength(); i++) {
            String x = text((Element) list.item(i), "XAddr");
            if (x != null) return rewriteHost(x);
        }
        return null;
    }

    /** Cameras often advertise a stale or internal IP; keep their path but use the address the user typed. */
    private String rewriteHost(String url) {
        try {
            URI u = new URI(url.trim().split("\\s+")[0]);
            URI base = new URI(deviceUrl);
            String q = u.getRawQuery() == null ? "" : "?" + u.getRawQuery();
            return "http://" + base.getHost() + ":" + base.getPort() + u.getRawPath() + q;
        } catch (URISyntaxException e) {
            return url;
        }
    }

    public List<Profile> getProfiles() throws IOException {
        Document d = call(mediaUrl, "<GetProfiles xmlns=\"" + NS_MEDIA + "\"/>", "", true, 10000);
        List<Profile> out = new ArrayList<>();
        NodeList list = d.getElementsByTagNameNS("*", "Profiles");
        for (int i = 0; i < list.getLength(); i++) {
            Element e = (Element) list.item(i);
            Element enc = first(e, "VideoEncoderConfiguration");
            if (enc == null) continue;
            Profile p = new Profile();
            p.token = e.getAttribute("token");
            p.name = text(e, "Name");
            p.encoding = String.valueOf(text(enc, "Encoding"));
            Element res = first(enc, "Resolution");
            if (res != null) { p.width = num(res, "Width"); p.height = num(res, "Height"); }
            out.add(p);
        }
        if (out.isEmpty()) throw new IOException("Camera returned no video profiles");
        return out;
    }

    public String getStreamUri(String token) throws IOException {
        String body = "<GetStreamUri xmlns=\"" + NS_MEDIA + "\"><StreamSetup>"
                + "<Stream xmlns=\"http://www.onvif.org/ver10/schema\">RTP-Unicast</Stream>"
                + "<Transport xmlns=\"http://www.onvif.org/ver10/schema\"><Protocol>RTSP</Protocol></Transport>"
                + "</StreamSetup><ProfileToken>" + esc(token) + "</ProfileToken></GetStreamUri>";
        String uri = text(call(mediaUrl, body, "", true, 10000).getDocumentElement(), "Uri");
        if (uri == null) throw new IOException("Camera returned no stream address");
        return uri.trim();
    }

    public Subscription subscribe() throws IOException {
        if (eventUrl == null) throw new IOException("Camera has no ONVIF event service, so its motion detection cannot be read");
        String body = "<CreatePullPointSubscription xmlns=\"" + NS_EVENT + "\"><InitialTerminationTime>PT120S</InitialTerminationTime></CreatePullPointSubscription>";
        Document d = call(eventUrl, body, addressing(eventUrl, NS_EVENT + "/EventPortType/CreatePullPointSubscriptionRequest"), true, 10000);
        Element ref = first(d.getDocumentElement(), "SubscriptionReference");
        String address = ref == null ? null : text(ref, "Address");
        if (address == null) throw new IOException("Camera refused the event subscription");
        Subscription s = new Subscription();
        s.address = rewriteHost(address);
        Element params = first(ref, "ReferenceParameters");
        if (params != null) {
            StringBuilder sb = new StringBuilder();
            for (Node n = params.getFirstChild(); n != null; n = n.getNextSibling()) {
                if (!(n instanceof Element)) continue;
                Element e = (Element) n;
                sb.append("<p:").append(e.getLocalName()).append(" xmlns:p=\"")
                  .append(esc(String.valueOf(e.getNamespaceURI()))).append("\" a:IsReferenceParameter=\"true\">")
                  .append(esc(e.getTextContent())).append("</p:").append(e.getLocalName()).append('>');
            }
            s.referenceHeaders = sb.toString();
        }
        return s;
    }

    public List<MotionState.Event> pull(Subscription s) throws IOException {
        String body = "<PullMessages xmlns=\"" + NS_EVENT + "\"><Timeout>PT5S</Timeout><MessageLimit>50</MessageLimit></PullMessages>";
        Document d = call(s.address, body, addressing(s.address, NS_EVENT + "/PullPointSubscription/PullMessagesRequest") + s.referenceHeaders, true, 20000);
        return parseEvents(d);
    }

    public void renew(Subscription s) throws IOException {
        String body = "<Renew xmlns=\"" + NS_WSNT + "\"><TerminationTime>PT120S</TerminationTime></Renew>";
        call(s.address, body, addressing(s.address, "http://docs.oasis-open.org/wsn/bw-2/SubscriptionManager/RenewRequest") + s.referenceHeaders, true, 10000);
    }

    public void unsubscribe(Subscription s) throws IOException {
        String body = "<Unsubscribe xmlns=\"" + NS_WSNT + "\"/>";
        call(s.address, body, addressing(s.address, "http://docs.oasis-open.org/wsn/bw-2/SubscriptionManager/UnsubscribeRequest") + s.referenceHeaders, true, 5000);
    }

    static List<MotionState.Event> parseEvents(Document d) {
        List<MotionState.Event> out = new ArrayList<>();
        NodeList messages = d.getElementsByTagNameNS("*", "NotificationMessage");
        for (int i = 0; i < messages.getLength(); i++) {
            Element m = (Element) messages.item(i);
            String topic = text(m, "Topic");
            if (topic == null || !topic.toLowerCase(Locale.US).contains("motion")) continue;
            StringBuilder key = new StringBuilder(topic.trim());
            Element source = first(m, "Source");
            if (source != null) {
                NodeList items = source.getElementsByTagNameNS("*", "SimpleItem");
                for (int j = 0; j < items.getLength(); j++) key.append('|').append(((Element) items.item(j)).getAttribute("Value"));
            }
            Element data = first(m, "Data");
            if (data == null) continue;
            NodeList items = data.getElementsByTagNameNS("*", "SimpleItem");
            for (int j = 0; j < items.getLength(); j++) {
                Element item = (Element) items.item(j);
                String name = item.getAttribute("Name");
                if (!name.equalsIgnoreCase("IsMotion") && !name.equalsIgnoreCase("State")) continue;
                String v = item.getAttribute("Value");
                out.add(new MotionState.Event(key.toString(), v.equalsIgnoreCase("true") || v.equals("1")));
            }
        }
        return out;
    }

    private static String addressing(String to, String action) {
        return "<a:Action>" + action + "</a:Action><a:MessageID>urn:uuid:" + UUID.randomUUID() + "</a:MessageID>"
                + "<a:ReplyTo><a:Address>http://www.w3.org/2005/08/addressing/anonymous</a:Address></a:ReplyTo>"
                + "<a:To>" + esc(to) + "</a:To>";
    }

    private String security() {
        try {
            byte[] nonce = new byte[16];
            new SecureRandom().nextBytes(nonce);
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
            f.setTimeZone(TimeZone.getTimeZone("UTC"));
            String created = f.format(new Date(System.currentTimeMillis() + clockOffsetMs));
            MessageDigest sha = MessageDigest.getInstance("SHA-1");
            sha.update(nonce);
            sha.update(created.getBytes(StandardCharsets.UTF_8));
            sha.update(pass.getBytes(StandardCharsets.UTF_8));
            return "<Security xmlns=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-secext-1.0.xsd\"><UsernameToken>"
                    + "<Username>" + esc(user) + "</Username>"
                    + "<Password Type=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-username-token-profile-1.0#PasswordDigest\">" + Util.base64(sha.digest()) + "</Password>"
                    + "<Nonce EncodingType=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-soap-message-security-1.0#Base64Binary\">" + Util.base64(nonce) + "</Nonce>"
                    + "<Created xmlns=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-utility-1.0.xsd\">" + created + "</Created>"
                    + "</UsernameToken></Security>";
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private Document call(String url, String body, String headers, boolean auth, int timeoutMs) throws IOException {
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><s:Envelope xmlns:s=\"http://www.w3.org/2003/05/soap-envelope\" xmlns:a=\"http://www.w3.org/2005/08/addressing\">"
                + "<s:Header>" + (auth ? security() : "") + headers + "</s:Header><s:Body>" + body + "</s:Body></s:Envelope>";
        byte[] payload = xml.getBytes(StandardCharsets.UTF_8);
        String digest = null;
        for (int attempt = 0; ; attempt++) {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection(Proxy.NO_PROXY);
            try {
                c.setConnectTimeout(8000);
                c.setReadTimeout(timeoutMs);
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/soap+xml; charset=utf-8");
                if (digest != null) c.setRequestProperty("Authorization", digest);
                try (OutputStream o = c.getOutputStream()) { o.write(payload); }
                int code = c.getResponseCode();
                // Some cameras want HTTP Digest in addition to the SOAP password token.
                if (code == 401 && attempt == 0) {
                    String challenge = c.getHeaderField("WWW-Authenticate");
                    if (challenge != null && challenge.startsWith("Digest")) {
                        URL u = new URL(url);
                        digest = Util.authorization(challenge, "POST", u.getFile(), user, pass);
                        continue;
                    }
                }
                InputStream in = code < 400 ? c.getInputStream() : c.getErrorStream();
                byte[] reply = in == null ? new byte[0] : Util.readAll(in, 2_000_000);
                if (code >= 400) {
                    String why = "HTTP " + code;
                    try {
                        Element fault = first(parse(reply).getDocumentElement(), "Fault");
                        if (fault != null) why += ": " + fault.getTextContent().trim().replaceAll("\\s+", " ");
                    } catch (IOException ignored) { }
                    throw new IOException("ONVIF request failed (" + why + ")");
                }
                return parse(reply);
            } finally {
                c.disconnect();
            }
        }
    }

    static Document parse(byte[] xml) throws IOException {
        try {
            if (new String(xml, StandardCharsets.ISO_8859_1).contains("<!DOCTYPE")) throw new IOException("Unsafe XML from camera");
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setNamespaceAware(true);
            return f.newDocumentBuilder().parse(new ByteArrayInputStream(xml));
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Camera sent an unreadable reply", e);
        }
    }

    private static Element first(Element e, String local) {
        NodeList l = e.getElementsByTagNameNS("*", local);
        return l.getLength() == 0 ? null : (Element) l.item(0);
    }
    private static String text(Element e, String local) {
        Element c = first(e, local);
        return c == null ? null : c.getTextContent();
    }
    private static int num(Element e, String local) { return Integer.parseInt(String.valueOf(text(e, local)).trim()); }
    private static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
