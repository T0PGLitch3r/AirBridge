package com.t0pglitch3r.airbridge.leonida;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * The Leonida Web Server protocol ("LWR1", same as server.mjs), so the PS5's Web Broweser app can use this phone
 * instead of a PC. Messages: [u32 type][u32 body length][body], little endian. Pure Java: tested off-device.
 */
public final class WebRenderCore {
    public static final int MAGIC = 0x3152574c, VER = 1;
    static final int S_HELLO = 1, S_READY = 2, S_FRAME = 3, S_STATE = 4, S_ERROR = 5, S_PONG = 6;
    static final int C_AUTH = 0x81, C_ACK = 0x82, C_EVENT = 0x83, C_REFRESH = 0x87, C_PING = 0x88;
    static final int E_AUTH = 1, E_REPLACED = 2, E_RATE = 4, E_PROTO = 6;
    static final int MAX_IN = 4096, MAX_W = 1280, MAX_H = 1600, AUTH_MS = 5000, MAX_INFLIGHT = 2;

    /** What the page side (WebView or the phone screen) has to do. Called on the session's reader thread. */
    public interface Backend {
        void onViewport(int w, int h, float zoom);
        /** type 1 move, 2 press, 3 release, 4 wheel (dx, dy). */
        void onPointer(int type, int button, int x, int y, int dx, int dy);
        void onKey(int key);
        void onText(String text);
        /** key 1 go to text, 2 back, 3 forward, 4 reload, 5 stop, 6 home. */
        void onNav(int key, String text);
        void onRefresh();
        void log(String line);
    }

    /** Page state shown in the PS5's address bar. */
    public static final class State {
        public String url = "", title = "", value = "";
        public boolean loading, back, fwd, editing, password;
        public int load, cursor, err;
    }

    private final byte[] token;
    private final int port, fps, quality;
    private final Backend backend;
    private final JpegEncoder jpeg = new JpegEncoder();
    private final SecureRandom rnd = new SecureRandom();
    private final Map<String, long[]> fails = new HashMap<>(); // ip -> {count, blockedUntil}

    private volatile boolean running;
    /** All writes that don't come from the reader / pump threads go through here (never the UI thread). */
    private final java.util.concurrent.ExecutorService sender = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "lwr-send"); t.setDaemon(true); return t;
    });
    private ServerSocket server;
    private volatile Session sess;

    // frames
    private final Object frameLock = new Object();
    private int[] latest; private int latestW, latestH;
    private byte[] latestJpeg; // a ready-made whole-screen JPEG (phone screen, Android's fast encoder)
    private int[] ref; private boolean forceFull = true;
    private int seq;
    private final ArrayDeque<int[]> inflight = new ArrayDeque<>(); // {seq}
    private long lastSend;
    private int vw = 432, vh = 600;
    private String stateKey = "";
    private State state = new State();

    public WebRenderCore(String token, int port, int fps, int quality, Backend backend) {
        this.token = token.getBytes(StandardCharsets.UTF_8);
        this.port = port; this.fps = fps; this.quality = quality; this.backend = backend;
    }

    public void start() throws IOException {
        server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(port));
        running = true;
        Thread a = new Thread(this::acceptLoop, "lwr-accept"); a.setDaemon(true); a.start();
        Thread p = new Thread(this::pumpLoop, "lwr-pump"); p.setDaemon(true); p.start();
    }

    public void stop() {
        running = false;
        sender.shutdownNow();
        try { if (server != null) server.close(); } catch (IOException ignored) {}
        Session s = sess; if (s != null) s.close();
        synchronized (frameLock) { frameLock.notifyAll(); }
    }

    public boolean hasSession() { return sess != null; }
    public int viewportW() { return vw; }
    public int viewportH() { return vh; }

    /** A new picture of the page (ARGB, must be the viewport size; others are ignored). */
    public void submitFrame(int[] argb, int w, int h) {
        synchronized (frameLock) { latest = argb; latestW = w; latestH = h; frameLock.notifyAll(); }
    }

    /** A whole-screen picture already encoded as a baseline JPEG of exactly w x h. */
    public void submitJpeg(byte[] jpegBytes, int w, int h) {
        synchronized (frameLock) { latestJpeg = jpegBytes; latest = null; latestW = w; latestH = h; frameLock.notifyAll(); }
    }

    /** Send the next frame whole (the picture source changed). */
    public void requestFull() {
        synchronized (frameLock) { forceFull = true; ref = null; frameLock.notifyAll(); }
    }

    /** Safe from any thread (the UI thread too): the network write happens on the sender thread. */
    public void submitState(State st) {
        state = st;
        try { sender.execute(this::sendState); } catch (java.util.concurrent.RejectedExecutionException ignored) {}
    }

    // ---------------------------------------------------------------------------------------------------------------
    private static byte[] msg(int type, byte[] body) {
        ByteBuffer b = ByteBuffer.allocate(8 + body.length).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(type).putInt(body.length).put(body);
        return b.array();
    }

    private static byte[] errMsg(int code, String text) {
        byte[] t = text.getBytes(StandardCharsets.UTF_8);
        ByteBuffer b = ByteBuffer.allocate(4 + t.length).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(code).put(t);
        return msg(S_ERROR, b.array());
    }

    private final class Session {
        final Socket sock; final OutputStream out; final String ip;
        Session(Socket s) throws IOException { sock = s; out = s.getOutputStream(); ip = s.getInetAddress().getHostAddress(); }
        synchronized void send(byte[] m) throws IOException { out.write(m); out.flush(); }
        void close() { try { sock.close(); } catch (IOException ignored) {} }
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket s = server.accept();
                Thread t = new Thread(() -> serve(s), "lwr-client"); t.setDaemon(true); t.start();
            } catch (IOException e) { if (!running) break; }
        }
    }

    private static int readFully(InputStream in, byte[] b, int n) throws IOException {
        int off = 0;
        while (off < n) { int r = in.read(b, off, n - off); if (r < 0) return off; off += r; }
        return off;
    }

    private void serve(Socket s) {
        String ip = s.getInetAddress().getHostAddress();
        synchronized (fails) {
            long[] f = fails.get(ip);
            if (f != null && f[1] > System.currentTimeMillis()) { try { s.close(); } catch (IOException ignored) {} return; }
        }
        Session me = null;
        try {
            s.setTcpNoDelay(true);
            s.setSoTimeout(AUTH_MS);
            byte[] nonce = new byte[16]; rnd.nextBytes(nonce);
            ByteBuffer hello = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
            hello.putInt(MAGIC).putInt(VER).put(nonce);
            OutputStream out = s.getOutputStream();
            out.write(msg(S_HELLO, hello.array())); out.flush();
            InputStream in = s.getInputStream();
            byte[] head = new byte[8];
            long win = System.currentTimeMillis(); int count = 0;
            while (running) {
                if (readFully(in, head, 8) < 8) break;
                ByteBuffer hb = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN);
                int type = hb.getInt(), n = hb.getInt();
                if (n < 0 || n > MAX_IN) { out.write(errMsg(E_PROTO, "message too big")); break; }
                byte[] body = new byte[n];
                if (readFully(in, body, n) < n) break;
                long now = System.currentTimeMillis();
                if (now - win >= 1000) { win = now; count = 0; }
                if (++count > 400) { out.write(errMsg(E_RATE, "too many messages")); break; }

                if (me == null) {
                    if (type != C_AUTH || n != 44) { fail(ip, s, "not an AUTH"); return; }
                    Mac mac = Mac.getInstance("HmacSHA256");
                    mac.init(new SecretKeySpec(token, "HmacSHA256"));
                    mac.update("LWR1".getBytes(StandardCharsets.US_ASCII));
                    byte[] want = mac.doFinal(nonce);
                    byte[] got = new byte[32]; System.arraycopy(body, 12, got, 0, 32);
                    if (!MessageDigest.isEqual(want, got)) { fail(ip, s, "wrong token"); return; }
                    ByteBuffer ab = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN);
                    int ver = ab.getInt(), w = ab.getShort() & 0xFFFF, h = ab.getShort() & 0xFFFF;
                    float z = (ab.getShort() & 0xFFFF) / 100f;
                    if (ver != VER || w < 64 || h < 64 || w > MAX_W || h > MAX_H || !(z >= 1 && z <= 3)) {
                        out.write(errMsg(E_PROTO, "bad viewport / version")); break;
                    }
                    synchronized (fails) { fails.remove(ip); }
                    s.setSoTimeout(0);
                    Session old = sess;
                    if (old != null) { try { old.send(errMsg(E_REPLACED, "another client connected")); } catch (IOException ignored) {} old.close(); }
                    me = new Session(s);
                    synchronized (frameLock) { inflight.clear(); forceFull = true; ref = null; latest = null; }
                    vw = w; vh = h; stateKey = "";
                    sess = me;
                    backend.log("session from " + ip + ": " + w + "x" + h + " zoom " + z);
                    backend.onViewport(w, h, z);
                    ByteBuffer r = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
                    r.putShort((short) w).putShort((short) h).putInt(fps);
                    me.send(msg(S_READY, r.array()));
                    sender.execute(this::sendState);
                    backend.onRefresh();
                    continue;
                }
                if (sess != me) break;
                onInput(me, type, body);
            }
        } catch (Exception e) {
            if (running) backend.log("client " + ip + ": " + e.getMessage());
        } finally {
            if (me != null && sess == me) { sess = null; backend.log("session closed " + ip); }
            try { s.close(); } catch (IOException ignored) {}
        }
    }

    private void fail(String ip, Socket s, String why) {
        synchronized (fails) {
            long[] f = fails.computeIfAbsent(ip, k -> new long[2]);
            if (++f[0] >= 5) { f[0] = 0; f[1] = System.currentTimeMillis() + 60_000; }
        }
        backend.log("auth refused from " + ip + ": " + why);
        try { s.getOutputStream().write(errMsg(E_AUTH, "authentication failed")); s.close(); } catch (IOException ignored) {}
    }

    private void onInput(Session me, int type, byte[] b) throws IOException {
        ByteBuffer bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
        if (type == C_ACK && b.length >= 4) {
            int s = bb.getInt();
            synchronized (frameLock) {
                boolean found = false;
                for (int[] f : inflight) if (f[0] == s) { found = true; break; }
                if (found) while (!inflight.isEmpty()) { int[] f = inflight.pollFirst(); if (f[0] == s) break; }
                frameLock.notifyAll();
            }
            return;
        }
        if (type == C_PING) { byte[] p = new byte[Math.min(16, b.length)]; System.arraycopy(b, 0, p, 0, p.length); me.send(msg(S_PONG, p)); return; }
        if (type == C_REFRESH) { synchronized (frameLock) { forceFull = true; frameLock.notifyAll(); } backend.onRefresh(); return; }
        if (type != C_EVENT || b.length < 16) return;
        int ev = b[0] & 0xFF, btn = b[1] & 0xFF;
        bb.position(2);
        int key = bb.getShort() & 0xFFFF, x = bb.getShort(), y = bb.getShort(), dx = bb.getShort(), dy = bb.getShort();
        String text = new String(b, 16, b.length - 16, StandardCharsets.UTF_8);
        if (ev >= 1 && ev <= 4) backend.onPointer(ev, btn, x, y, dx, dy);
        else if (ev == 5) backend.onKey(key);
        else if (ev == 6) backend.onText(text);
        else if (ev == 7) backend.onNav(key, text);
    }

    private void sendState() {
        Session s = sess; State st = state;
        if (s == null || st == null) return;
        String shownUrl = st.url;
        String key = shownUrl + "\u0000" + st.title + "\u0000" + st.loading + st.load + st.back + st.fwd + st.editing + st.password + st.value + st.cursor + "|" + st.err;
        synchronized (this) { if (key.equals(stateKey)) return; stateKey = key; }
        byte[] u = trunc(shownUrl, 1000), t = trunc(st.title, 250), v = trunc(st.password ? "" : st.value, 250);
        ByteBuffer b = ByteBuffer.allocate(20 + u.length + t.length + v.length).order(ByteOrder.LITTLE_ENDIAN);
        int flags = (st.loading ? 1 : 0) | (st.back ? 2 : 0) | (st.fwd ? 4 : 0) | (st.editing ? 8 : 0)
                | (st.url.startsWith("http:") ? 16 : 0) | (st.password ? 0x100 : 0);
        b.putInt(flags).putShort((short) (st.loading ? st.load : 0)).putShort((short) st.cursor).putInt(st.err)
                .putShort((short) u.length).putShort((short) t.length).putShort((short) v.length).putShort((short) 0)
                .put(u).put(t).put(v);
        try { s.send(msg(S_STATE, b.array())); } catch (IOException ignored) {}
    }

    private static byte[] trunc(String s, int max) {
        String c = s == null ? "" : s;
        if (c.length() > max) c = c.substring(0, max);
        return c.getBytes(StandardCharsets.UTF_8);
    }

    private void pumpLoop() {
        while (running) {
            int[] px; int w, h; boolean full; Session s; byte[] ready;
            synchronized (frameLock) {
                while (running && (sess == null || (latest == null && latestJpeg == null) || inflight.size() >= MAX_INFLIGHT)) {
                    try { frameLock.wait(500); } catch (InterruptedException e) { return; }
                }
                if (!running) return;
                long gap = lastSend + 1000 / fps - System.currentTimeMillis();
                if (gap > 0) { try { frameLock.wait(gap); } catch (InterruptedException e) { return; } continue; }
                px = latest; w = latestW; h = latestH; latest = null; full = forceFull; s = sess;
                ready = latestJpeg; latestJpeg = null;
            }
            if (s == null || w != vw || h != vh) continue;
            if (ready != null) { // whole screen, already a JPEG
                try {
                    int mySeq; synchronized (frameLock) { mySeq = ++seq; }
                    ByteBuffer b = ByteBuffer.allocate(8 + 12 + ready.length).order(ByteOrder.LITTLE_ENDIAN);
                    b.putInt(mySeq).putShort((short) 1).putShort((short) 1);
                    b.putShort((short) 0).putShort((short) 0).putShort((short) w).putShort((short) h).putInt(ready.length).put(ready);
                    s.send(msg(S_FRAME, b.array()));
                    synchronized (frameLock) {
                        ref = null; forceFull = false; lastSend = System.currentTimeMillis();
                        inflight.addLast(new int[]{mySeq});
                    }
                } catch (IOException ignored) {}
                continue;
            }
            try {
                List<int[]> rects;
                int[] r0 = ref;
                if (full || r0 == null || r0.length != px.length) rects = java.util.Collections.singletonList(new int[]{0, 0, w, h});
                else rects = JpegEncoder.dirtyRects(px, r0, w, h);
                if (rects.isEmpty()) continue;
                if (rects.size() > 16) {
                    int x0 = Integer.MAX_VALUE, y0 = Integer.MAX_VALUE, x1 = 0, y1 = 0;
                    for (int[] r : rects) { x0 = Math.min(x0, r[0]); y0 = Math.min(y0, r[1]); x1 = Math.max(x1, r[0] + r[2]); y1 = Math.max(y1, r[1] + r[3]); }
                    rects = java.util.Collections.singletonList(new int[]{x0, y0, x1 - x0, y1 - y0});
                }
                ByteArrayOutputStream body = new ByteArrayOutputStream(64 * 1024);
                int mySeq;
                synchronized (frameLock) { mySeq = ++seq; }
                ByteBuffer head = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
                head.putInt(mySeq).putShort((short) rects.size()).putShort((short) (full ? 1 : 0));
                body.write(head.array());
                for (int[] r : rects) {
                    byte[] j = jpeg.encode(px, w, r[0], r[1], r[2], r[3], quality, 1);
                    ByteBuffer rh = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN);
                    rh.putShort((short) r[0]).putShort((short) r[1]).putShort((short) r[2]).putShort((short) r[3]).putInt(j.length);
                    body.write(rh.array()); body.write(j);
                }
                s.send(msg(S_FRAME, body.toByteArray()));
                synchronized (frameLock) {
                    ref = px; if (full) forceFull = false; lastSend = System.currentTimeMillis();
                    inflight.addLast(new int[]{mySeq});
                }
            } catch (IOException e) {
                // the reader thread notices the dead socket
            } catch (Exception e) {
                backend.log("frame error: " + e);
            }
        }
    }

    /** "webrender.cfg" for the PS5. */
    public static String config(String host, int port, String token) {
        return "host=" + host + "\nport=" + port + "\ntoken=" + token + "\n";
    }
}
