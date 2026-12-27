package ha.chi.neo;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.File;

/**
 * 双引擎运行时状态协调器（单 APK ha.chi.neo 并发托管 AGY:9893 + Codex:9894）：
 * - 当 AppConfig.DUAL_ENGINE == false（单引擎构建/测试桩）时，完全透明回落 AppConfig.APP_ENGINE 与 AppConfig.PORT；
 * - 当 AppConfig.DUAL_ENGINE == true 时，持久化当前界面激活引擎（"agy" | "codex"），
 *   两个网关共享同一 $PREFIX 与 workspace，同时按引擎隔离状态目录、令牌文件与日志。
 */
final class DualEngineState {
    static final String ENGINE_AGY = "agy";
    static final String ENGINE_CODEX = "codex";
    private static final String PREF_NAME = "dual_engine";
    private static final String KEY_ACTIVE = "active";

    private static volatile String activeEngine = AppConfig.APP_ENGINE;

    private DualEngineState() {}

    static boolean isDualEnabled() {
        return AppConfig.DUAL_ENGINE;
    }

    static String activeEngine() {
        if (!isDualEnabled()) return AppConfig.APP_ENGINE;
        return ENGINE_CODEX.equals(activeEngine) ? ENGINE_CODEX : ENGINE_AGY;
    }

    static boolean isCodexActive() {
        return ENGINE_CODEX.equals(activeEngine());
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
            String saved = sp.getString(KEY_ACTIVE, ENGINE_AGY);
            activeEngine = ENGINE_CODEX.equals(saved) ? ENGINE_CODEX : ENGINE_AGY;
        } catch (Throwable ignored) {
            activeEngine = ENGINE_AGY;
        }
    }

    static boolean switchEngine(Context ctx, String target) {
        if (!isDualEnabled()) return false;
        String norm = ENGINE_CODEX.equals(target) ? ENGINE_CODEX : ENGINE_AGY;
        boolean changed = !norm.equals(activeEngine);
        activeEngine = norm;
        if (ctx != null) {
            try {
                ctx.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                    .edit().putString(KEY_ACTIVE, norm).apply();
            } catch (Throwable ignored) { /* 持久化失败仍允许本次会话切换 */ }
        }
        return changed;
    }

    static boolean switchAndRecreate(android.app.Activity act, String target, Runnable onSwitched) {
        if (!isDualEnabled() || act == null || !switchEngine(act, target)) return false;
        if (onSwitched != null) onSwitched.run();
        ha.chi.neo.ui.shell.NativeWorkspaceShell.trimUiCaches();
        act.recreate();
        return true;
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
