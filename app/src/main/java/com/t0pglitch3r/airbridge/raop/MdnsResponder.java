package com.t0pglitch3r.airbridge.raop;

import java.io.ByteArrayOutputStream;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * A tiny mDNS responder for ONE service (AirBridge's AirPlay remote, iTunes_Ctrl_<DACP-ID>._dacp._tcp.local).
 * Android's own NSD advertiser wasn't found by LeonidaMenu ("dacp: ... not found"), so this answers the lookup
 * directly: to the multicast group AND straight back to whoever asked (also "legacy unicast" queries from a port
 * other than 5353, echoing the query id and question as RFC 6762 6.7 asks). Pure Java: tested off-device.
 */
public final class MdnsResponder {
    private static final InetAddress GROUP;
    static { try { GROUP = InetAddress.getByName("224.0.0.251"); } catch (Exception e) { throw new RuntimeException(e); } }
    private static final int T_A = 1, T_PTR = 12, T_TXT = 16, T_SRV = 33, T_ANY = 255;

    private final String instance, type, host;   // "iTunes_Ctrl_X", "_dacp._tcp.local", "AirBridge-X.local"
    private final int port;
    private final Map<String, String> txt;
    private final int listenPort;
    private volatile byte[] ip;
    private volatile boolean running;
    private MulticastSocket sock;
    public volatile String lastLog = "";

    public MdnsResponder(String instance, String serviceType, String host, int port, Map<String, String> txt, byte[] ipv4, int listenPort) {
        this.instance = instance; this.type = serviceType; this.host = host; this.port = port;
        this.txt = new LinkedHashMap<>(txt); this.ip = ipv4; this.listenPort = listenPort;
    }

    public String fullName() { return instance + "." + type; }
    public void setIp(byte[] ipv4) { ip = ipv4; }

    public void start() throws Exception {
        sock = new MulticastSocket(null);
        sock.setReuseAddress(true);
        sock.bind(new InetSocketAddress(listenPort));
        try { sock.joinGroup(GROUP); } catch (Exception e) { lastLog = "join failed: " + e.getMessage(); }
        sock.setTimeToLive(255);
        sock.setSoTimeout(1000);
        running = true;
        Thread t = new Thread(this::loop, "mdns-dacp"); t.setDaemon(true); t.start();
        announce(); // tell the network straight away (and once more a second later)
    }

    public void stop() { running = false; if (sock != null) sock.close(); }

    private void announce() {
        for (int i = 0; i < 2; i++) {
            try {
                byte[] r = response(0, null, true, 120);
                sock.send(new DatagramPacket(r, r.length, GROUP, 5353));
            } catch (Exception ignored) {}
            if (i == 0) try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
        }
    }

    private void loop() {
        byte[] buf = new byte[9000];
        long lastAnnounce = System.currentTimeMillis();
        while (running) {
            DatagramPacket p = new DatagramPacket(buf, buf.length);
            try { sock.receive(p); }
            catch (SocketTimeoutException e) {
                if (System.currentTimeMillis() - lastAnnounce > 60_000) { lastAnnounce = System.currentTimeMillis(); announce(); }
                continue;
            } catch (Exception e) { if (!running) break; continue; }
            try { handle(buf, p.getLength(), (InetSocketAddress) p.getSocketAddress()); } catch (Exception ignored) {}
        }
    }

    /** Reads one query; answers if it asks about our service, its type or our host. */
    void handle(byte[] b, int len, InetSocketAddress from) throws Exception {
        if (len < 12) return;
        int id = u16(b, 0), flags = u16(b, 2), qd = u16(b, 4);
        if ((flags & 0x8000) != 0) return; // a response, not a query
        int[] pos = {12};
        boolean ours = false; boolean unicastAsked = false;
        byte[] firstQuestion = null;
        for (int i = 0; i < qd && pos[0] < len; i++) {
            int qStart = pos[0];
            String name = readName(b, len, pos).toLowerCase(Locale.ROOT);
            int qtype = u16(b, pos[0]), qclass = u16(b, pos[0] + 2);
            pos[0] += 4;
            if ((qclass & 0x8000) != 0) unicastAsked = true;
            boolean match = (name.equals(fullName().toLowerCase(Locale.ROOT)) && (qtype == T_SRV || qtype == T_TXT || qtype == T_ANY))
                    || (name.equals(type.toLowerCase(Locale.ROOT)) && (qtype == T_PTR || qtype == T_ANY))
                    || (name.equals(host.toLowerCase(Locale.ROOT)) && (qtype == T_A || qtype == T_ANY));
            if (match) {
                ours = true;
                if (firstQuestion == null) {
                    // re-encode the question uncompressed for a legacy unicast echo
                    ByteArrayOutputStream q = new ByteArrayOutputStream();
                    writeName(q, readName(b, len, new int[]{qStart}));
                    q.write(qtype >> 8); q.write(qtype); q.write(0); q.write(1);
                    firstQuestion = q.toByteArray();
                }
            }
        }
        if (!ours) return;
        boolean legacy = from.getPort() != 5353;
        lastLog = "query from " + from + (legacy ? " (legacy unicast)" : "");
        if (legacy) {
            byte[] r = response(id, firstQuestion, false, 10);
            sock.send(new DatagramPacket(r, r.length, from));
        } else {
            byte[] r = response(0, null, true, 120);
            sock.send(new DatagramPacket(r, r.length, GROUP, 5353));
            // also straight to the asker: works even where multicast replies get lost on Wi-Fi
            sock.send(new DatagramPacket(r, r.length, from.getAddress(), 5353));
        }
    }

    /** All four records: PTR, SRV, TXT, A. */
    byte[] response(int id, byte[] question, boolean cacheFlush, int ttl) throws Exception {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        w16(o, id); w16(o, 0x8400); w16(o, question != null ? 1 : 0); w16(o, 4); w16(o, 0); w16(o, 0);
        if (question != null) o.write(question);
        int cls = cacheFlush ? 0x8001 : 1;
        // PTR (shared record: never cache-flush)
        ByteArrayOutputStream rd = new ByteArrayOutputStream(); writeName(rd, fullName());
        record(o, type, T_PTR, 1, ttl, rd.toByteArray());
        // SRV
        rd = new ByteArrayOutputStream(); w16(rd, 0); w16(rd, 0); w16(rd, port); writeName(rd, host);
        record(o, fullName(), T_SRV, cls, ttl, rd.toByteArray());
        // TXT
        rd = new ByteArrayOutputStream();
        for (Map.Entry<String, String> e : txt.entrySet()) {
            byte[] kv = (e.getKey() + "=" + e.getValue()).getBytes(StandardCharsets.UTF_8);
            rd.write(kv.length); rd.write(kv);
        }
        record(o, fullName(), T_TXT, cls, ttl, rd.toByteArray());
        // A
        record(o, host, T_A, cls, ttl, ip);
        return o.toByteArray();
    }

    private static void record(ByteArrayOutputStream o, String name, int type, int cls, int ttl, byte[] data) throws Exception {
        writeName(o, name); w16(o, type); w16(o, cls);
        o.write(ttl >>> 24); o.write(ttl >>> 16); o.write(ttl >>> 8); o.write(ttl);
        w16(o, data.length); o.write(data);
    }

    static void writeName(ByteArrayOutputStream o, String name) throws Exception {
        for (String label : name.split("\\.")) {
            if (label.isEmpty()) continue;
            byte[] l = label.getBytes(StandardCharsets.UTF_8);
            o.write(l.length); o.write(l);
        }
        o.write(0);
    }

    static String readName(byte[] b, int len, int[] pos) {
        StringBuilder sb = new StringBuilder();
        int p = pos[0], jumps = 0; boolean jumped = false;
        while (p < len) {
            int l = b[p] & 0xFF;
            if (l == 0) { p++; break; }
            if ((l & 0xC0) == 0xC0) {
                if (p + 1 >= len || ++jumps > 20) break;
                int target = ((l & 0x3F) << 8) | (b[p + 1] & 0xFF);
                if (!jumped) pos[0] = p + 2;
                jumped = true; p = target; continue;
            }
            if (sb.length() > 0) sb.append('.');
            sb.append(new String(b, p + 1, Math.min(l, len - p - 1), StandardCharsets.UTF_8));
            p += l + 1;
        }
        if (!jumped) pos[0] = p;
        return sb.toString();
    }

    private static int u16(byte[] b, int i) { return ((b[i] & 0xFF) << 8) | (b[i + 1] & 0xFF); }
    private static void w16(ByteArrayOutputStream o, int v) { o.write(v >> 8); o.write(v); }
}
