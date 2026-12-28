package ha.chi.neo;

import android.content.Context;
import android.content.SharedPreferences;
import ha.chi.neo.ui.model.DualSplitLayoutPolicy;
import java.io.File;

/**
 * 双引擎运行时状态协调器（单 APK ha.chi.neo 并发托管 AGY:9893 + Codex:9894）：
 * - 当 AppConfig.DUAL_ENGINE == false（单引擎构建/测试桩）时，完全透明回落 AppConfig.APP_ENGINE 与 AppConfig.PORT；
 * - 当 AppConfig.DUAL_ENGINE == true 时，持久化布局模式（SINGLE_AGY / SINGLE_CODEX / SPLIT）、
 *   当前焦点引擎（"agy" | "codex"）、分屏比例与左右顺序，两个网关共享同一 $PREFIX 与 workspace，
 *   同时按引擎隔离状态目录、令牌文件与日志。
 */
final class DualEngineState {
    static final String ENGINE_AGY = EngineScope.ENGINE_AGY;
    static final String ENGINE_CODEX = EngineScope.ENGINE_CODEX;
    private static final String PREF_NAME = "dual_engine";
    private static final String KEY_ACTIVE = "active";
    private static final String KEY_LAYOUT_MODE = "layout_mode";
    private static final String KEY_FOCUSED = "focused";
    private static final String KEY_SPLIT_RATIO = "split_ratio";
    private static final String KEY_SPLIT_REVERSED = "split_reversed";

    private static volatile String activeEngine = AppConfig.APP_ENGINE;
    private static volatile DualSplitLayoutPolicy.Mode layoutMode =
        DualSplitLayoutPolicy.soloModeFor(AppConfig.APP_ENGINE);
    private static volatile float splitRatio = DualSplitLayoutPolicy.DEFAULT_SPLIT_RATIO;
    private static volatile boolean splitReversed = false;
    private static volatile Runnable modeChangeListener;

    private DualEngineState() {}

    static boolean isDualEnabled() {
        return AppConfig.DUAL_ENGINE;
    }

    static String activeEngine() {
        return DualSplitLayoutPolicy.resolveActiveEngine(isDualEnabled(), AppConfig.APP_ENGINE, layoutMode, activeEngine);
    }

    static boolean isCodexActive() {
        return ENGINE_CODEX.equals(activeEngine());
    }

    static DualSplitLayoutPolicy.Mode layoutMode() {
        if (!isDualEnabled()) return DualSplitLayoutPolicy.soloModeFor(AppConfig.APP_ENGINE);
        DualSplitLayoutPolicy.Mode m = layoutMode;
        return m != null ? m : DualSplitLayoutPolicy.Mode.SINGLE_AGY;
    }

    static String focusedEngine() {
        if (!isDualEnabled()) return DualSplitLayoutPolicy.normalizeEngine(AppConfig.APP_ENGINE);
        return ENGINE_CODEX.equals(activeEngine) ? ENGINE_CODEX : ENGINE_AGY;
    }

    static float splitRatio() {
        return DualSplitLayoutPolicy.clampSplitRatio(splitRatio);
    }

    static boolean splitReversed() {
        return splitReversed;
    }

    static void setModeChangeListener(Runnable listener) {
        modeChangeListener = listener;
    }

    static void clearModeChangeListener(Runnable listener) {
        if (modeChangeListener == listener) modeChangeListener = null;
    }

    static int portFor(String engine) {
        if (!isDualEnabled()) return AppConfig.PORT;
        return ENGINE_CODEX.equals(engine) ? AppConfig.CODEX_PORT : AppConfig.PORT;
    }

    static int activePort() {
        return portFor(activeEngine());
    }

    static void init(Context ctx) {
        if (!isDualEnabled() || ctx == null) return;
        try {
            SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
            String savedActive = sp.getString(KEY_ACTIVE, ENGINE_AGY);
            String savedFocused = sp.getString(KEY_FOCUSED, savedActive);
            activeEngine = ENGINE_CODEX.equals(savedFocused) ? ENGINE_CODEX : ENGINE_AGY;
            layoutMode = DualSplitLayoutPolicy.Mode.fromWire(sp.getString(KEY_LAYOUT_MODE, null), activeEngine);
            splitRatio = DualSplitLayoutPolicy.clampSplitRatio(sp.getFloat(KEY_SPLIT_RATIO, DualSplitLayoutPolicy.DEFAULT_SPLIT_RATIO));
            splitReversed = sp.getBoolean(KEY_SPLIT_REVERSED, false);
        } catch (Throwable ignored) {
            activeEngine = ENGINE_AGY;
            layoutMode = DualSplitLayoutPolicy.Mode.SINGLE_AGY;
            splitRatio = DualSplitLayoutPolicy.DEFAULT_SPLIT_RATIO;
            splitReversed = false;
        }
    }

    static boolean setLayoutMode(Context ctx, DualSplitLayoutPolicy.Mode next) {
        if (!isDualEnabled() || next == null) return false;
        boolean changed = next != layoutMode;
        layoutMode = next;
        if (next == DualSplitLayoutPolicy.Mode.SINGLE_AGY) {
            if (!ENGINE_AGY.equals(activeEngine)) changed = true;
            activeEngine = ENGINE_AGY;
        } else if (next == DualSplitLayoutPolicy.Mode.SINGLE_CODEX) {
            if (!ENGINE_CODEX.equals(activeEngine)) changed = true;
            activeEngine = ENGINE_CODEX;
        }
        persist(ctx);
        if (changed) notifyModeChanged();
        return changed;
    }

    static boolean setFocusedEngine(Context ctx, String engine) {
        if (!isDualEnabled()) return false;
        String norm = ENGINE_CODEX.equals(engine) ? ENGINE_CODEX : ENGINE_AGY;
        boolean changed = !norm.equals(activeEngine);
        activeEngine = norm;
        if (changed) persist(ctx);
        return changed;
    }

    static void setSplitRatio(Context ctx, float ratio) {
        if (!isDualEnabled()) return;
        float clamped = DualSplitLayoutPolicy.clampSplitRatio(ratio);
        if (Math.abs(clamped - splitRatio) < 0.0005f) return;
        splitRatio = clamped;
        persist(ctx);
    }

    static boolean toggleSplitReversed(Context ctx) {
        if (!isDualEnabled()) return false;
        splitReversed = !splitReversed;
        persist(ctx);
        notifyModeChanged();
        return true;
    }

    static boolean switchEngine(Context ctx, String target) {
        if (!isDualEnabled()) return false;
        String norm = ENGINE_CODEX.equals(target) ? ENGINE_CODEX : ENGINE_AGY;
        DualSplitLayoutPolicy.Mode targetMode = DualSplitLayoutPolicy.soloModeFor(norm);
        boolean changed = !norm.equals(activeEngine) || layoutMode != targetMode;
        activeEngine = norm;
        layoutMode = targetMode;
        persist(ctx);
        return changed;
    }

    static boolean switchAndRecreate(android.app.Activity act, String target, Runnable onSwitched) {
        if (!isDualEnabled() || act == null) return false;
        Runnable liveListener = modeChangeListener;
        if (liveListener != null) {
            boolean changed = switchEngine(act, target);
            if (!changed) return false;
            liveListener.run();
            return true;
        }
        if (!switchEngine(act, target)) return false;
        if (onSwitched != null) onSwitched.run();
        ha.chi.neo.ui.shell.NativeWorkspaceShell.trimUiCaches();
        act.recreate();
        return true;
    }

    private static void persist(Context ctx) {
        if (ctx == null) return;
        try {
            ctx.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_ACTIVE, activeEngine())
                .putString(KEY_FOCUSED, focusedEngine())
                .putString(KEY_LAYOUT_MODE, layoutMode().wire)
                .putFloat(KEY_SPLIT_RATIO, splitRatio())
                .putBoolean(KEY_SPLIT_REVERSED, splitReversed)
                .apply();
        } catch (Throwable ignored) { /* 持久化失败仍允许本次会话切换 */ }
    }

    private static void notifyModeChanged() {
        Runnable cb = modeChangeListener;
        if (cb != null) cb.run();
    }

    static boolean isCliReady(Context ctx, boolean codex) {
        if (ctx == null) return false;
        Env env = new Env(ctx.getApplicationContext());
        return codex ? env.codexReady() : env.claudeReady();
    }

    static File stateDirFor(File home, String engine) {
        if (ENGINE_CODEX.equals(engine) && isDualEnabled()) {
            return new File(home, ".codex-gw-state");
        }
        return home;
    }

    static File tokenFileFor(File home, String engine) {
        if (ENGINE_CODEX.equals(engine) && isDualEnabled()) {
            return new File(home, ".gateway-token-codex");
        }
        return new File(home, ".gateway-token");
    }

    static File logFileFor(File home, String engine) {
        if (ENGINE_CODEX.equals(engine) && isDualEnabled()) {
            return new File(home, "gateway-codex.log");
        }
        return new File(home, "gateway.log");
    }

    static File outFileFor(File home, String engine) {
        if (ENGINE_CODEX.equals(engine) && isDualEnabled()) {
            return new File(home, "gateway-codex.out");
        }
        return new File(home, "gateway.out");
    }
}
