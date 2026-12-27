package ha.chi.neo;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 双引擎伴随网关控制器：在单 APK（ha.chi.neo）内与 AGY 主网关（9893）并发看护 Codex 网关（9894），
 * 共享同一 $PREFIX 与工作区，通过 CCAPP_STATE_DIR 与独立令牌文件隔离运行态。
 */
final class GatewayCodexCompanion {
    interface Host {
        Context context();
        Object lifeLock();
        long lifeGen();
        boolean isStopping();
        boolean isPaused();
        boolean isRestartRequested();
        boolean isPrimaryAlive();
        boolean isDevkitReady();
        void onStatusChanged();
    }

    private final Host host;
    private volatile Process proc;
    private volatile Thread supervisor;
    private static volatile int managedPid;
    private static volatile long managedStart;

    GatewayCodexCompanion(Host host) {
        this.host = host;
    }

    static boolean isManagedPid(int pid, GatewayCodexCompanion inst) {
        if (!DualEngineState.isDualEnabled()) return false;
        Process p = inst == null ? null : inst.proc;
        if (p != null) return p.isAlive() && GatewayService.processPid(p) == pid;
        int mpid = managedPid;
        if (mpid <= 0 || mpid != pid || !GatewayProcGuard.alivePid(pid)) return false;
        long mst = managedStart, curSt = GatewayService.procStartTime(pid);
        return mst <= 0 || curSt <= 0 || curSt == mst;
    }

    boolean isAlive() {
        Process p = proc;
        return p != null && p.isAlive();
    }

    void startIfNeeded() {
        if (!DualEngineState.isDualEnabled()) return;
        synchronized (host.lifeLock()) {
            if (supervisor == null || !supervisor.isAlive()) {
                supervisor = new Thread(this::supervise, "gateway-codex-supervisor");
                supervisor.start();
            }
        }
    }

    Process detachForKillLocked() {
        Process cp = proc;
        proc = null;
        managedPid = 0;
        managedStart = 0;
        return cp;
    }

    void terminate() {
        Process cp;
        synchronized (host.lifeLock()) { cp = detachForKillLocked(); }
        if (cp != null) terminateProcess(cp);
    }

    private void supervise() {
        long backoff = 1500;
        try {
            for (;;) {
                while (!host.isStopping() && DualEngineState.isDualEnabled()) {
                    if (host.isPaused() || !host.isDevkitReady() || !host.isPrimaryAlive()) { sleepMs(1500); continue; }
                    GatewayChannel ch = Env.channelFor(DualEngineState.ENGINE_CODEX);
                    Process cp = proc;
                    if (cp != null && cp.isAlive() && ch.proveGateway(false)) { sleepMs(3000); continue; }
                    long t0 = SystemClock.elapsedRealtime();
                    try {
                        spawn();
                        host.onStatusChanged();
                        Process active = proc;
                        if (active != null) {
                            while (!host.isStopping() && !host.isPaused()) {
                                if (active.waitFor(5, TimeUnit.SECONDS)) break;
                            }
                            if (host.isStopping() || host.isPaused()) terminate();
                        }
                        managedPid = 0;
                        managedStart = 0;
                        ch.resetBoot();
                        if (host.isStopping()) break;
                        if (host.isPaused() || host.isRestartRequested()) { backoff = 1500; continue; }
                    } catch (Cancelled e) {
                        continue;
                    } catch (Exception e) {
                        Log.w(GatewayService.TAG, "Codex 伴随网关启动失败：" + e.getMessage());
                    }
                    if (host.isStopping()) break;
                    backoff = SystemClock.elapsedRealtime() - t0 > 60000 ? 1500 : Math.min(backoff * 2, 60000);
                    sleepMs(backoff);
                }
                synchronized (host.lifeLock()) {
                    if (!host.isStopping() && DualEngineState.isDualEnabled() && supervisor == Thread.currentThread()) continue;
                    if (supervisor == Thread.currentThread()) supervisor = null;
                    return;
                }
            }
        } finally {
            synchronized (host.lifeLock()) { if (supervisor == Thread.currentThread()) supervisor = null; }
        }
    }

    private void spawn() throws Exception {
        final long myGen;
        synchronized (host.lifeLock()) { myGen = host.lifeGen(); }
        Context ctx = host.context();
        Env localEnv = new Env(ctx);
        String boot = AppFiles.assetText(ctx, "app/boot.mjs");
        if (boot == null) throw new IOException("缺少 app/boot.mjs");
        GwRuntime gw = new GwRuntime(ctx, localEnv);
        String gwErr = gw.ensure(false, null);
        if (gwErr != null && GwRuntime.sealed(ctx)) throw new IOException(gwErr);
        boolean own = gwErr == null;
        File node = own ? gw.node() : localEnv.bin("node");
        Map<String, String> m = new HashMap<>(System.getenv());
        localEnv.applyForEngine(m, DualEngineState.ENGINE_CODEX);
        for (String[] kv : new String[][]{
            {"NODE_OPTIONS", "CCAPP_NODE_OPTIONS"}, {"OPENSSL_CONF", "CCAPP_CHILD_OPENSSL_CONF"},
            {"OPENSSL_MODULES", "CCAPP_CHILD_OPENSSL_MODULES"}, {"NODE_EXTRA_CA_CERTS", "CCAPP_CHILD_NODE_EXTRA_CA_CERTS"}
        }) { String v = m.remove(kv[0]); if (v != null) m.put(kv[1], v); }
        String pre = m.get("LD_PRELOAD");
        m.put("CCAPP_CHILD_LD_PRELOAD", pre == null ? "" : pre);
        m.put("LD_PRELOAD", localEnv.nlib("libccnodump.so") + (pre == null || pre.isEmpty() ? "" : ":" + pre));
        m.put("CCAPP_NODUMP", "1");
        if (localEnv.loader) m.put("TERMUX_EXEC__PROC_SELF_EXE", node.getPath());
        if (own) {
            m.put("LD_LIBRARY_PATH", gw.dir.getPath());
            String childLp = DevkitCrossPkgEnv.needsFallbackLdLibraryPath(AppConfig.APP_PKG, AppConfig.MAIN_PKG)
                ? new File(localEnv.usr, "lib").getPath() : "";
            m.put("CCAPP_CHILD_LD_LIBRARY_PATH", childLp);
            if (localEnv.loader) {
                String tx = new File(localEnv.usr, "lib/libtermux-exec-linker-ld-preload.so").getPath();
                m.put("LD_PRELOAD", m.get("LD_PRELOAD").replace(tx, new File(gw.dir, "libtermux-exec-linker-ld-preload.so").getPath()));
            }
            m.put("CCAPP_CHILD_NODE", localEnv.bin("node").getPath());
            m.put("CCAPP_GW_NODE", gw.node().getPath());
            m.put("CCAPP_GW_LIB", gw.dir.getPath());
        }
        String listSha = AppFiles.listSha(ctx);
        if (listSha != null) m.put("CCAPP_FILES_SHA", listSha);
        byte[] kb = new byte[32];
        new SecureRandom().nextBytes(kb);
        StringBuilder ks = new StringBuilder();
        for (byte x : kb) ks.append(String.format("%02x", x));
        m.put("CCAPP_SPAWN_KEY", "stdin");
        m.put("CCAPP_UI_HOST", Env.host());
        File gout = DualEngineState.outFileFor(localEnv.home, DualEngineState.ENGINE_CODEX);
        if (gout.length() > (8L << 20)) { File old = new File(localEnv.home, "gateway-codex.out.1"); old.delete(); gout.renameTo(old); }
        GatewayChannel codexCh = Env.channelFor(DualEngineState.ENGINE_CODEX);
        Env.setSpawnKey(DualEngineState.ENGINE_CODEX, ks.toString());
        codexCh.resetBoot();
        synchronized (host.lifeLock()) {
            if (GatewayService.spawnCancelled(host.isStopping(), host.isPaused(), myGen, host.lifeGen())) throw new Cancelled();
        }
        ProcessBuilder pb = new ProcessBuilder(localEnv.cmd(
            node.getPath(), "--openssl-config=/dev/null", "--input-type=module", "-e", boot,
            localEnv.app.getPath(), String.valueOf(codexCh.port)));
        pb.environment().clear(); pb.environment().putAll(m);
        pb.redirectInput(ProcessBuilder.Redirect.PIPE); pb.directory(localEnv.app); pb.redirectErrorStream(true);
        pb.redirectOutput(ProcessBuilder.Redirect.appendTo(gout));
        Process p = pb.start();
        boolean cancel;
        synchronized (host.lifeLock()) {
            cancel = GatewayService.spawnCancelled(host.isStopping(), host.isPaused(), myGen, host.lifeGen());
            if (!cancel) proc = p;
        }
        if (cancel) { terminateProcess(p); throw new Cancelled(); }
        int cpid = GatewayService.processPid(p);
        long cst = cpid > 0 ? Math.max(0L, GatewayService.procStartTime(cpid)) : -1;
        if (cpid > 0) { managedPid = cpid; managedStart = cst; }
        try (OutputStream o = p.getOutputStream()) { o.write((ks + "\n").getBytes(StandardCharsets.US_ASCII)); }
        catch (IOException e) { Log.w(GatewayService.TAG, "Codex 启动随机数没交过去：" + e.getMessage()); }
        Log.i(GatewayService.TAG, "Codex 伴随网关已启动 pid=" + cpid + " port=" + codexCh.port);
    }

    private static void terminateProcess(Process p) {
        p.destroy();
        try { if (!p.waitFor(5, TimeUnit.SECONDS)) p.destroyForcibly(); }
        catch (InterruptedException ignored) { /* 停机中断时直接返回 */ }
    }

    private static void sleepMs(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { /* 线程唤醒由循环状态复核 */ }
    }

    private static final class Cancelled extends Exception { Cancelled() { super("superseded"); } }
}
