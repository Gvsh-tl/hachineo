package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.theme.NativeTheme;

/**
 * 聊天顶栏的双引擎快速切换胶囊（仅双引擎构建显示）：
 * - 一键在 Antigravity (AGY:9893) 与 Codex / DeepSeek 兼容 (9894) 之间热切换界面；
 * - 两个网关在后台同时常驻，切换时不中断对端引擎正在执行的任务；
 * - 若 Codex CLI 尚未安装，弹窗内可直接触发后台安装。
 */
final class EngineSwitchPill {
    private final Activity act;
    private final TextView pill;
    private final GradientDrawable bg = new GradientDrawable();
    private NativeTheme theme;

    EngineSwitchPill(Activity act, NativeTheme theme) {
        this.act = act;
        this.theme = theme;
        this.pill = new TextView(act);
        pill.setIncludeFontPadding(false);
        pill.setGravity(Gravity.CENTER);
        pill.setMaxLines(1);
        pill.setClickable(true);
        pill.setFocusable(true);
        pill.setBackground(bg);
        pill.setOnClickListener(v -> openChooser());
        if (!NativeHostBridge.isDualEngine()) {
            pill.setVisibility(View.GONE);
        }
        applyTheme(theme);
    }

    View view() { return pill; }

    void applyTheme(NativeTheme nextTheme) {
        if (nextTheme == null) return;
        this.theme = nextTheme;
        if (!NativeHostBridge.isDualEngine()) {
            pill.setVisibility(View.GONE);
            return;
        }
        boolean codex = NativeHostBridge.isCodex();
        pill.setVisibility(View.VISIBLE);
        pill.setText(codex ? "Codex" : "AGY");
        pill.setContentDescription(codex ? NativeTheme.t("当前引擎：Codex，点此切换") : NativeTheme.t("当前引擎：Antigravity，点此切换"));
        pill.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11.5f));
        pill.setTypeface(theme.uiBoldTypeface);
        pill.setTextColor(theme.accent);
        int padH = theme.dp(8);
        int padV = theme.dp(4);
        pill.setPadding(padH, padV, padH, padV);
        int softFill = Color.argb(theme.dark ? 44 : 26, Color.red(theme.accent), Color.green(theme.accent), Color.blue(theme.accent));
        int stroke = Color.argb(theme.dark ? 115 : 88, Color.red(theme.accent), Color.green(theme.accent), Color.blue(theme.accent));
        bg.setColor(softFill);
        bg.setCornerRadius(theme.dpF(12f));
        bg.setStroke(Math.max(1, theme.borderPx(1f)), stroke);
    }

    private void openChooser() {
        if (act.isFinishing() || act.isDestroyed()) return;
        Handler main = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            boolean agyUp = NativeHostBridge.isEngineOnline("agy");
            boolean codexUp = NativeHostBridge.isEngineOnline("codex");
            boolean agyCli = NativeHostBridge.isAgyCliReady(act);
            boolean codexCli = NativeHostBridge.isCodexCliReady(act);
            main.post(() -> showChooserDialog(agyUp, codexUp, agyCli, codexCli));
        }, "engine-pill-probe").start();
    }

    private void showChooserDialog(boolean agyUp, boolean codexUp, boolean agyCli, boolean codexCli) {
        if (act.isFinishing() || act.isDestroyed()) return;
        boolean curCodex = NativeHostBridge.isCodex();
        String agyLabel = (curCodex ? "" : "● ") + "Antigravity (AGY) · :9893"
            + "\n   " + (agyUp ? "网关在线" : "网关启动中") + " · " + (agyCli ? "CLI 已就绪" : "CLI 未安装");
        String codexLabel = (curCodex ? "● " : "") + "Codex (DeepSeek 兼容) · :9894"
            + "\n   " + (codexUp ? "网关在线" : "网关启动中") + " · " + (codexCli ? "CLI 已就绪" : "CLI 未安装");

        AlertDialog.Builder b = new AlertDialog.Builder(act)
            .setTitle(NativeTheme.t("切换 AI 引擎（双引擎并发运行）"))
            .setItems(new CharSequence[]{ agyLabel, codexLabel }, (dlg, which) -> {
                String target = which == 1 ? "codex" : "agy";
                if (target.equals(NativeHostBridge.appEngine())) return;
                if ("codex".equals(target) && !codexCli) {
                    Toast.makeText(act, NativeTheme.t("已切换到 Codex 引擎；请在设置 → 更新安装 Codex CLI"), Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(act, "codex".equals(target)
                        ? NativeTheme.t("已切换到 Codex (DeepSeek 兼容) · 9894")
                        : NativeTheme.t("已切换到 Antigravity (AGY) · 9893"), Toast.LENGTH_SHORT).show();
                }
                NativeHostBridge.switchEngine(act, target);
            })
            .setNegativeButton(NativeTheme.t("取消"), null);
        if (!codexCli) {
            b.setNeutralButton(NativeTheme.t("安装 Codex CLI"), (dlg, w) -> {
                NativeHostBridge.installCodexCliAsync(act);
                Toast.makeText(act, NativeTheme.t("已开始后台安装 Codex CLI，可在设置 → 更新查看进度"), Toast.LENGTH_LONG).show();
            });
        }
        b.show();
    }

    LinearLayout.LayoutParams layoutParams() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = theme.dp(2);
        lp.rightMargin = theme.dp(4);
        return lp;
    }
}
