package ha.chi.neo;

import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 单个引擎网关的独立连接与身份证明通道（支持 AGY:9893 与 Codex:9894 并发互不干扰）。
 */
final class GatewayChannel {
    final String engine;
    final int port;
    private volatile File tokenFile;
    volatile String spawnKey = "";

    private final Object bootLock = new Object();
    private final Object proofFlightLock = new Object();
    private static final class ProofFlight {
        final long epoch;
        final String keySnap;
        boolean done;
        String result;
        ProofFlight(long epoch, String keySnap) { this.epoch = epoch; this.keySnap = keySnap; }
    }
    private ProofFlight proofFlight;
    private long bootEpoch;
    private volatile long provedAt;
    private volatile String boot = "";
    private volatile String bootCookie = "";

    GatewayChannel(String engine, int port, File tokenFile) {
        this.engine = engine;
        this.port = port;
        this.tokenFile = tokenFile;
    }

    void setTokenFile(File f) {
        if (f != null) this.tokenFile = f;
    }

    File tokenFile() { return tokenFile; }

    String spawnKey() { return spawnKey == null ? "" : spawnKey; }

    void setSpawnKey(String k) { this.spawnKey = k == null ? "" : k; }

    String token() {
        try { return new String(java.nio.file.Files.readAllBytes(tokenFile.toPath()), "UTF-8").trim(); }
        catch (Exception e) { return ""; }
    }

    String key() {
        String t = token(), k = spawnKey();
        if (t.isEmpty() || k.isEmpty()) return "";
        try { return hmac(t, "spawn:" + k); } catch (Exception e) { return ""; }
    }

    String currentCookie() { return bootCookie; }

    void resetBoot() {
        synchronized (bootLock) { boot = ""; bootCookie = ""; provedAt = 0; bootEpoch++; }
        synchronized (proofFlightLock) { proofFlight = null; }
        NativeHostBridge.invalidateGatewayProof(engine);
    }

    boolean witnessOk(String n, int anc, int top, String tok, String mac) {
        String k = key(), b;
        synchronized (bootLock) { b = boot; }
        if (k.isEmpty() || b.isEmpty() || mac == null) return false;
        try {
            String want = hmac(k, "witness:" + n + ":" + b + ":" + Env.host() + ":" + anc + ":" + top + ":" + tok);
            return java.security.MessageDigest.isEqual(want.getBytes(), mac.getBytes());
        } catch (Exception e) { return false; }
    }

    boolean proveGateway(boolean force) { return proveBoot(force) != null; }

    String proveBoot(boolean force) {
        long curEpoch;
        synchronized (bootLock) {
            curEpoch = bootEpoch;
            if (Env.proofCacheFresh(force, boot, provedAt, android.os.SystemClock.elapsedRealtime())) return boot;
        }
        String keySnap = key();
        if (keySnap.isEmpty()) return null;
        final ProofFlight flight;
        final boolean leader;
        synchronized (proofFlightLock) {
            if (proofFlight != null && proofFlight.epoch == curEpoch && keySnap.equals(proofFlight.keySnap)) {
                flight = proofFlight;
                leader = false;
            } else {
                flight = new ProofFlight(curEpoch, keySnap);
                proofFlight = flight;
                leader = true;
            }
        }
        if (!leader) {
            long deadline = System.nanoTime() + 4500_000_000L;
            synchronized (flight) {
                while (!flight.done) {
                    long remMs = (deadline - System.nanoTime()) / 1_000_000L;
                    if (remMs <= 0) return null;
                    try { flight.wait(remMs); }
                    catch (InterruptedException ie) { Thread.currentThread().interrupt(); return null; }
                }
                return flight.result;
            }
        }
        String res = null;
        try {
            res = proveBootOnce(flight.epoch, flight.keySnap);
            return res;
        } finally {
            synchronized (proofFlightLock) { if (proofFlight == flight) proofFlight = null; }
            synchronized (flight) { flight.result = res; flight.done = true; flight.notifyAll(); }
        }
    }

    private String proveBootOnce(long epoch, String t) {
        if (t.isEmpty()) return null;
        try {
            byte[] nb = new byte[16];
            new java.security.SecureRandom().nextBytes(nb);
            String n = hex(nb);
            String h = Env.host();
            HttpURLConnection c = openLoopback("http://" + h + ":" + port + "/__proof?n=" + n);
            c.setConnectTimeout(1000); c.setReadTimeout(3500); c.setInstanceFollowRedirects(false); c.setUseCaches(false);
            try {
                if (c.getResponseCode() != 200) return null;
                byte[] buf = new byte[256];
                int len = 0;
                try (java.io.InputStream in = c.getInputStream()) {
                    for (int k; len < buf.length && (k = in.read(buf, len, buf.length - len)) > 0; ) len += k;
                }
                String[] p = new String(buf, 0, len, java.nio.charset.StandardCharsets.UTF_8).trim().split(" ");
                if (p.length != 2 || !p[0].matches("[0-9a-f]{32}")) return null;
                String want = hmac(t, "proof:" + n + ":" + p[0] + ":" + h);
                if (!java.security.MessageDigest.isEqual(want.getBytes(), p[1].getBytes())) return null;
                String cookieVal = null;
                synchronized (bootLock) {
                    if (epoch != bootEpoch || !t.equals(key())) return null;
                    if (!p[0].equals(boot)) {
                        boot = p[0];
                        cookieVal = hmac(t, "cookie:" + boot);
                        bootCookie = cookieVal;
                    }
                    provedAt = android.os.SystemClock.elapsedRealtime();
                }
                if (cookieVal != null) {
                    var engCb = Env.onEngineBoot;
                    if (engCb != null) {
                        Env.invokeOnEngineBoot(engCb, engine, cookieVal);
                    } else if (engine.equals(DualEngineState.activeEngine())) {
                        Env.invokeOnBoot(Env.onBoot, cookieVal);
                    }
                }
                return p[0];
            } finally { c.disconnect(); }
        } catch (Exception e) { return null; }
    }

    HttpURLConnection gateway(String method, String path, byte[] body) throws IOException {
        try {
            String bh = hex(java.security.MessageDigest.getInstance("SHA-256").digest(body == null ? new byte[0] : body));
            return gatewayWithBodySha(method, path, bh);
        } catch (IOException ioe) {
            throw ioe;
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    HttpURLConnection gatewayWithBodySha(String method, String path, String bodySha256Hex) throws IOException {
        String b = proveBoot(false);
        String h = Env.host();
        if (b == null || b.isEmpty()) throw new IOException(h + ":" + port + " 上不是 " + EngineMeta.currentAppLabel() + " 的网关（还没起来，或被别的应用占了）");
        String bh = (bodySha256Hex == null || bodySha256Hex.isEmpty())
            ? "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
            : bodySha256Hex.toLowerCase(java.util.Locale.ROOT);
        if (!bh.matches("[0-9a-f]{64}")) throw new IOException("invalid body sha256");
        HttpURLConnection c = openLoopback("http://" + h + ":" + port + path);
        c.setInstanceFollowRedirects(false);
        c.setRequestMethod(method);
        try {
            byte[] nb = new byte[16];
            new java.security.SecureRandom().nextBytes(nb);
            String ts = String.valueOf(System.currentTimeMillis()), n = hex(nb);
            c.setRequestProperty("X-CC-Body", bh);
            c.setRequestProperty("X-CC-Sig", ts + "." + n + "." + hmac(token(), "sig2:" + b + ":" + h + ":" + method + ":" + ts + ":" + n + ":" + bh + ":" + path));
        } catch (Exception e) { throw new IOException(e); }
        return c;
    }

    android.webkit.WebResourceResponse fetchStatic(String pq) {
        String t = key();
        if (t.isEmpty()) return null;
        pq = pq.replaceAll("([?&])k=[0-9a-f]{32}&?", "$1").replaceAll("[?&]$", "");
        try {
            byte[] nb = new byte[16];
            new java.security.SecureRandom().nextBytes(nb);
            String n = hex(nb);
            String host = Env.host();
            HttpURLConnection c = openLoopback("http://" + host + ":" + port + pq);
            c.setConnectTimeout(1000); c.setReadTimeout(5000); c.setInstanceFollowRedirects(false); c.setUseCaches(false);
            c.setRequestProperty("X-CC-Nonce", n);
            c.setRequestProperty("Accept-Encoding", "identity");
            try {
                int code = c.getResponseCode();
                if (code == 404 || code == 403 || code == 304 || code == 204) {
                    java.util.Map<String, String> h = new java.util.HashMap<>();
                    h.put("Cache-Control", "no-store");
                    String reason = code == 404 ? "Not Found" : code == 403 ? "Forbidden" : code == 304 ? "Not Modified" : "No Content";
                    return new android.webkit.WebResourceResponse("text/plain", "utf-8", code, reason, h, new java.io.ByteArrayInputStream(new byte[0]));
                }
                if (code != 200) {
                    android.util.Log.w(EngineMeta.currentAppLabel(), "fetchStatic 失败 " + pq + " HTTP " + code);
                    return null;
                }
                java.io.ByteArrayOutputStream bo = new java.io.ByteArrayOutputStream();
                try (java.io.InputStream in = c.getInputStream()) {
                    byte[] buf = new byte[1 << 16];
                    for (int k; (k = in.read(buf)) > 0; ) { bo.write(buf, 0, k); if (bo.size() > (16 << 20)) return null; }
                }
                byte[] body = bo.toByteArray();
                String got = c.getHeaderField("X-CC-Mac");
                String want = hmac(t, "static:" + n + ":" + host + ":" + pq + ":" + hex(java.security.MessageDigest.getInstance("SHA-256").digest(body)));
                if (got == null || !java.security.MessageDigest.isEqual(want.getBytes(), got.getBytes())) return null;
                String ct = c.getContentType(), mime = "application/octet-stream", enc = null;
                if (ct != null) {
                    String[] p = ct.split(";");
                    mime = p[0].trim();
                    for (int i = 1; i < p.length; i++) { String q = p[i].trim(); if (q.toLowerCase(java.util.Locale.ROOT).startsWith("charset=")) enc = q.substring(8); }
                }
                java.util.Map<String, String> h = new java.util.HashMap<>();
                for (String k : new String[]{"Content-Security-Policy", "X-Content-Type-Options", "Referrer-Policy", "Cache-Control"}) {
                    String v = c.getHeaderField(k);
                    if (v != null) h.put(k, v);
                }
                return new android.webkit.WebResourceResponse(mime, enc, 200, "OK", h, new java.io.ByteArrayInputStream(body));
            } finally { c.disconnect(); }
        } catch (Exception e) {
            android.util.Log.w(EngineMeta.currentAppLabel(), "fetchStatic 失败 " + pq + ": " + e);
            return null;
        }
    }

    boolean portBusy() { return listening(Env.host()) || listening("127.0.0.1"); }

    private boolean listening(String host) {
        try (java.net.Socket s = new java.net.Socket(java.net.Proxy.NO_PROXY)) {
            s.connect(new java.net.InetSocketAddress(host, port), 500);
            return true;
        } catch (IOException e) { return false; }
    }

    private static HttpURLConnection openLoopback(String url) throws IOException {
        return (HttpURLConnection) new URL(url).openConnection(java.net.Proxy.NO_PROXY);
    }

    static String hmac(String key, String msg) throws Exception {
        javax.crypto.Mac m = javax.crypto.Mac.getInstance("HmacSHA256");
        m.init(new javax.crypto.spec.SecretKeySpec(key.getBytes(java.nio.charset.StandardCharsets.UTF_8), "HmacSHA256"));
        return hex(m.doFinal(msg.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }
}
