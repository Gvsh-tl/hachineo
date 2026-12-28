package ha.chi.neo;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 根包内聚的双引擎网关凭据核验态、就绪监听与分享/通知接收器状态机（按 AGY / Codex 完全隔离，供 NativeHostBridge 委托）。
 */
final class NativeBridgeGatewayState {
    private static final long RESTART_IGNORE_NS = 10_000_000_000L;

    private static final class Slot {
        final String engine;
        final Object proofLock = new Object();
        volatile long credGen = 0L;
        volatile long provedGen = -1L;
        String ignoredRestartCookie = "", ignoredRestartSpawnKey = "";
        long restartIgnoreUntilNs = 0L;
        final List<Runnable> readyListeners = new CopyOnWriteArrayList<>();
        volatile NativeHostBridge.BridgeShellReceiver shellReceiver;

        Slot(String engine) { this.engine = engine; }
    }

    private static final Slot AGY = new Slot(DualEngineState.ENGINE_AGY);
    private static final Slot CODEX = new Slot(DualEngineState.ENGINE_CODEX);

    private NativeBridgeGatewayState() {}

    private static Slot slotFor(String engine) {
        return DualEngineState.isDualEnabled() && DualEngineState.ENGINE_CODEX.equals(engine) ? CODEX : AGY;
    }

    static void resetAllProofStates() {
        resetSlot(AGY);
        resetSlot(CODEX);
    }

    private static void resetSlot(Slot st) {
        synchronized (st.proofLock) {
            st.credGen++;
            st.provedGen = -1L;
            st.ignoredRestartCookie = "";
            st.ignoredRestartSpawnKey = "";
            st.restartIgnoreUntilNs = 0L;
        }
    }

    static void addReadyListener(String engine, Runnable listener) {
        Slot st = slotFor(engine);
        if (listener != null && !st.readyListeners.contains(listener)) st.readyListeners.add(listener);
    }

    static void removeReadyListener(Runnable listener) {
        if (listener == null) return;
        AGY.readyListeners.remove(listener);
        CODEX.readyListeners.remove(listener);
    }

    static void removeReadyListener(String engine, Runnable listener) {
        if (listener != null) slotFor(engine).readyListeners.remove(listener);
    }

    static void registerShellReceiver(String engine, NativeHostBridge.BridgeShellReceiver receiver) {
        slotFor(engine).shellReceiver = receiver;
    }

    static void unregisterShellReceiver(NativeHostBridge.BridgeShellReceiver receiver) {
        if (AGY.shellReceiver == receiver) AGY.shellReceiver = null;
        if (CODEX.shellReceiver == receiver) CODEX.shellReceiver = null;
    }

    static void unregisterShellReceiver(String engine, NativeHostBridge.BridgeShellReceiver receiver) {
        Slot st = slotFor(engine);
        if (st.shellReceiver == receiver) st.shellReceiver = null;
    }

    static NativeHostBridge.BridgeShellReceiver shellReceiver(String engine) {
        NativeHostBridge.BridgeShellReceiver primary = slotFor(engine).shellReceiver;
        if (primary != null) return primary;
        if (!DualEngineState.isDualEnabled()) return null;
        return AGY.shellReceiver != null ? AGY.shellReceiver : CODEX.shellReceiver;
    }

    static boolean hasCredentials(String engine) {
        Slot st = slotFor(engine);
        return !Env.token(st.engine).isEmpty() && !Env.spawnKey(st.engine).isEmpty();
    }

    static boolean hasProvedCredentials(String engine) {
        Slot st = slotFor(engine);
        synchronized (st.proofLock) {
            return !isStalePreRestartLocked(st) && hasCredentials(st.engine)
                && !Env.currentCookie(st.engine).isEmpty() && st.provedGen == st.credGen;
        }
    }

    static void invalidateProof(String engine) {
        Slot st = slotFor(engine);
        synchronized (st.proofLock) { st.provedGen = -1L; }
    }

    static void markRestartingAll() {
        markRestarting(DualEngineState.ENGINE_AGY);
        if (DualEngineState.isDualEnabled()) markRestarting(DualEngineState.ENGINE_CODEX);
    }

    static void markRestarting(String engine) {
        Slot st = slotFor(engine);
        synchronized (st.proofLock) {
            st.ignoredRestartCookie = Env.currentCookie(st.engine);
            st.ignoredRestartSpawnKey = Env.spawnKey(st.engine);
            st.restartIgnoreUntilNs = (!st.ignoredRestartCookie.isEmpty() || !st.ignoredRestartSpawnKey.isEmpty())
                ? System.nanoTime() + RESTART_IGNORE_NS : 0L;
            st.provedGen = -1L;
        }
    }

    private static boolean isStalePreRestartLocked(Slot st) {
        if (st.restartIgnoreUntilNs == 0L) return false;
        if (System.nanoTime() - st.restartIgnoreUntilNs >= 0L) {
            st.ignoredRestartCookie = ""; st.ignoredRestartSpawnKey = ""; st.restartIgnoreUntilNs = 0L;
            return false;
        }
        String ck = Env.currentCookie(st.engine), sk = Env.spawnKey(st.engine);
        if ((!st.ignoredRestartCookie.isEmpty() && st.ignoredRestartCookie.equals(ck))
                || (!st.ignoredRestartSpawnKey.isEmpty() && st.ignoredRestartSpawnKey.equals(sk))) return true;
        if (!ck.isEmpty() && !sk.isEmpty()) {
            st.ignoredRestartCookie = ""; st.ignoredRestartSpawnKey = ""; st.restartIgnoreUntilNs = 0L;
        }
        return false;
    }

    static void notifyReady(String engine) {
        Slot st = slotFor(engine);
        synchronized (st.proofLock) {
            if (isStalePreRestartLocked(st)) { st.provedGen = -1L; return; }
            if (hasCredentials(st.engine) && !Env.currentCookie(st.engine).isEmpty()) st.provedGen = st.credGen;
        }
        for (Runnable r : st.readyListeners) {
            try { EngineScope.run(st.engine, r); }
            catch (Throwable t) { android.util.Log.w("HachiNeo", "bridgeReady listener error", t); }
        }
    }

    static boolean proveGateway(String engine, boolean force) {
        Slot st = slotFor(engine);
        final long gen;
        synchronized (st.proofLock) { gen = st.credGen; }
        boolean ok = Env.proveGateway(st.engine, force);
        synchronized (st.proofLock) {
            if (isStalePreRestartLocked(st)) { st.provedGen = -1L; return false; }
            if (gen == st.credGen) st.provedGen = (ok && !Env.currentCookie(st.engine).isEmpty()) ? gen : -1L;
        }
        if (ok) notifyReady(st.engine);
        return ok;
    }
}
