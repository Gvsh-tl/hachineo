package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.DualSplitLayoutPolicy;
import ha.chi.neo.ui.theme.NativeTheme;
import ha.chi.neo.ui.theme.ThemeCompactDialog;
import ha.chi.neo.ui.theme.ThemeDialogControls;

/**
 * 聊天顶栏的双引擎快速切换胶囊与分屏/独占一键切换按钮（仅双引擎构建显示）：
 * - 严格绑定到所属工作台实例的引擎（"agy" | "codex"），双引擎同屏时不互串文案；
 * - 宽屏平板（≥760dp）在胶囊旁提供一键「分屏 / 独占」快捷按钮；
 * - 弹窗支持三态切换（AGY 独占 / Codex 独占 / 左右分屏）、交换左右位置与后台安装 Codex CLI。
 */
final class EngineSwitchPill {
    private final Activity act;
    private final String engine;
    private final LinearLayout group;
    private final TextView pill;
    private final TextView modeBtn;
    private final GradientDrawable pillBg = new GradientDrawable();
    private final GradientDrawable modeBg = new GradientDrawable();
    private NativeTheme theme;
    private boolean splitActive;
    private boolean paneFocused = true;
    private boolean canSplitWide;

    EngineSwitchPill(Activity act, NativeTheme theme) {
        this.act = act;
        this.engine = NativeHostBridge.normalizeEngine(NativeHostBridge.appEngine());
        this.theme = theme;

        group = new LinearLayout(act);
        group.setOrientation(LinearLayout.HORIZONTAL);
        group.setGravity(Gravity.CENTER_VERTICAL);

        pill = makeChipView(act, pillBg);
        pill.setOnClickListener(v -> openChooser());
        group.addView(pill, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        modeBtn = makeChipView(act, modeBg);
        modeBtn.setOnClickListener(v -> onModeBtnClicked());
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mlp.leftMargin = theme.dp(4);
        group.addView(modeBtn, mlp);

        if (!NativeHostBridge.isDualEngine()) {
            group.setVisibility(View.GONE);
        }
        applyTheme(theme);
    }

    private static TextView makeChipView(Activity act, GradientDrawable bg) {
        TextView tv = new TextView(act);
        tv.setIncludeFontPadding(false);
        tv.setGravity(Gravity.CENTER);
        tv.setMaxLines(1);
        tv.setClickable(true);
        tv.setFocusable(true);
        tv.setBackground(bg);
        return tv;
    }

    View view() { return group; }

    void setDualPaneState(boolean splitActive, boolean focused, boolean canSplitWide) {
        if (this.splitActive == splitActive && this.paneFocused == focused && this.canSplitWide == canSplitWide) return;
        this.splitActive = splitActive;
        this.paneFocused = focused;
        this.canSplitWide = canSplitWide;
        syncVisuals();
    }

    void applyTheme(NativeTheme nextTheme) {
        if (nextTheme == null) return;
        this.theme = nextTheme;
        syncVisuals();
    }

    private void syncVisuals() {
        if (!NativeHostBridge.isDualEngine()) {
            group.setVisibility(View.GONE);
            return;
        }
        boolean codex = DualSplitLayoutPolicy.ENGINE_CODEX.equals(engine);
        group.setVisibility(View.VISIBLE);

        boolean highlight = !splitActive || paneFocused;
        int fg = highlight ? theme.accent : theme.fgSub;
        int fill = highlight
            ? Color.argb(theme.dark ? 44 : 26, Color.red(theme.accent), Color.green(theme.accent), Color.blue(theme.accent))
            : Color.argb(theme.dark ? 28 : 18, Color.red(theme.fgSub), Color.green(theme.fgSub), Color.blue(theme.fgSub));
        int stroke = highlight
            ? Color.argb(theme.dark ? 115 : 88, Color.red(theme.accent), Color.green(theme.accent), Color.blue(theme.accent))
            : theme.border;

        int padH = theme.dp(8);
        int padV = theme.dp(4);
        int borderW = Math.max(1, theme.borderPx(1f));

        pill.setText(codex ? "Codex" : "AGY");
        pill.setContentDescription(codex ? NativeTheme.t("当前引擎：Codex，点此切换") : NativeTheme.t("当前引擎：Antigravity，点此切换"));
        pill.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11.5f));
        pill.setTypeface(theme.uiBoldTypeface);
        pill.setTextColor(fg);
        pill.setPadding(padH, padV, padH, padV);
        pillBg.setColor(fill);
        pillBg.setCornerRadius(theme.dpF(12f));
        pillBg.setStroke(borderW, stroke);

        boolean showModeBtn = canSplitWide || splitActive;
        modeBtn.setVisibility(showModeBtn ? View.VISIBLE : View.GONE);
        if (showModeBtn) {
            modeBtn.setText(splitActive ? NativeTheme.t("独占") : NativeTheme.t("分屏"));
            modeBtn.setContentDescription(splitActive
                ? NativeTheme.t("独占整屏显示当前引擎")
                : NativeTheme.t("开启双引擎左右分屏"));
            modeBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, theme.uiSp(11f));
            modeBtn.setTypeface(theme.uiTypeface);
            modeBtn.setTextColor(theme.fgSub);
            modeBtn.setPadding(theme.dp(7), padV, theme.dp(7), padV);
            modeBg.setColor(theme.surface);
            modeBg.setCornerRadius(theme.dpF(12f));
            modeBg.setStroke(borderW, theme.border);
            if (modeBtn.getLayoutParams() instanceof LinearLayout.LayoutParams mlp) {
                int lm = theme.dp(4);
                if (mlp.leftMargin != lm) { mlp.leftMargin = lm; modeBtn.setLayoutParams(mlp); }
            }
        }
    }

    private void onModeBtnClicked() {
        if (act.isFinishing() || act.isDestroyed()) return;
        if (splitActive) {
            NativeHostBridge.setDualLayoutMode(act, DualSplitLayoutPolicy.soloModeFor(engine));
        } else {
            NativeHostBridge.setDualLayoutMode(act, DualSplitLayoutPolicy.Mode.SPLIT);
        }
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
        if (!ThemeDialogControls.isContextUsable(act)) return;
        DualSplitLayoutPolicy.Mode mode = NativeHostBridge.dualLayoutMode();
        boolean isSplitMode = mode == DualSplitLayoutPolicy.Mode.SPLIT && splitActive;
        boolean isAgySolo = !isSplitMode && mode == DualSplitLayoutPolicy.Mode.SINGLE_AGY;
        boolean isCodexSolo = !isSplitMode && mode == DualSplitLayoutPolicy.Mode.SINGLE_CODEX;

        ThemeCompactDialog dlg = ThemeCompactDialog.create(act, theme, NativeTheme.t("双引擎工作台（AGY + Codex）"));
        NativeTheme t = dlg.theme();
        String agySub = (agyUp ? "网关在线" : "网关启动中") + " · " + (agyCli ? "CLI 已就绪" : "CLI 未安装");
        String codexSub = (codexUp ? "网关在线" : "网关启动中") + " · " + (codexCli ? "CLI 已就绪" : "CLI 未安装");

        dlg.body().addView(makeOptionRow(dlg, t,
            (isAgySolo ? "● " : "") + "Antigravity (AGY) 独占整屏 · :9893",
            agySub, isAgySolo, () -> selectMode(DualSplitLayoutPolicy.Mode.SINGLE_AGY, codexCli)));

        addGap(dlg.body(), t, 8);
        dlg.body().addView(makeOptionRow(dlg, t,
            (isCodexSolo ? "● " : "") + "Codex (DeepSeek 兼容) 独占整屏 · :9894",
            codexSub, isCodexSolo, () -> selectMode(DualSplitLayoutPolicy.Mode.SINGLE_CODEX, codexCli)));

        addGap(dlg.body(), t, 8);
        boolean reversed = NativeHostBridge.splitReversed();
        String sideOrder = reversed ? "Codex | AGY" : "AGY | Codex";
        String splitSub = canSplitWide
            ? ("左右并排实时协作（" + sideOrder + "） · 拖分隔条调宽 · 双击回 50:50")
            : "当前窗口宽度不足 760dp，横屏或拉宽后自动启用左右分屏";
        dlg.body().addView(makeOptionRow(dlg, t,
            (isSplitMode ? "● " : "") + "左右分屏（" + sideOrder + "）",
            splitSub, isSplitMode, () -> selectMode(DualSplitLayoutPolicy.Mode.SPLIT, codexCli)));

        if (isSplitMode) {
            dlg.addFooterButton(NativeTheme.t("交换左右"), "subtle", () -> {
                ThemeDialogControls.safeDismiss(dlg.dialog());
                NativeHostBridge.toggleSplitReversed(act);
            });
        }
        if (!codexCli) {
            dlg.addFooterButton(NativeTheme.t("安装 Codex CLI"), "primary", () -> {
                ThemeDialogControls.safeDismiss(dlg.dialog());
                NativeHostBridge.installCodexCliAsync(act);
                Toast.makeText(act, NativeTheme.t("已开始后台安装 Codex CLI，可在设置 → 更新查看进度"), Toast.LENGTH_LONG).show();
            });
        }
        dlg.addFooterButton(NativeTheme.t("取消"), "ghost", () -> ThemeDialogControls.safeDismiss(dlg.dialog()));
        dlg.show();
    }

    private void addGap(LinearLayout parent, NativeTheme t, int dp) {
        View gap = new View(act);
        parent.addView(gap, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, t.dp(dp)));
    }

    private View makeOptionRow(ThemeCompactDialog dlg, NativeTheme t, String title, String sub, boolean selected, Runnable onClick) {
        LinearLayout row = new LinearLayout(act);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setClickable(true);
        row.setFocusable(true);
        int padH = t.dp(14), padV = t.dp(11);
        row.setPadding(padH, padV, padH, padV);
        int idleBg = selected
            ? Color.argb(t.dark ? 42 : 24, Color.red(t.accent), Color.green(t.accent), Color.blue(t.accent))
            : t.surface;
        int pressBg = Color.argb(t.dark ? 64 : 38, Color.red(t.accent), Color.green(t.accent), Color.blue(t.accent));
        int strokeCol = selected ? t.accent : t.border;
        row.setBackground(ThemeDialogControls.makePressableBg(idleBg, pressBg, Math.max(1, t.borderPx(1f)), strokeCol, t.dpF(10f)));
        TextView tvTitle = ThemeDialogControls.makeText(act, t, 14f, true, selected ? t.accent : t.fg);
        tvTitle.setText(title);
        row.addView(tvTitle, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView tvSub = ThemeDialogControls.makeText(act, t, 12f, false, t.fgSub);
        tvSub.setText(sub);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = t.dp(3);
        row.addView(tvSub, slp);
        row.setOnClickListener(v -> {
            ThemeDialogControls.safeDismiss(dlg.dialog());
            onClick.run();
        });
        row.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return row;
    }

    private void selectMode(DualSplitLayoutPolicy.Mode target, boolean codexCli) {
        if (target == DualSplitLayoutPolicy.Mode.SINGLE_CODEX && !codexCli) {
            Toast.makeText(act, NativeTheme.t("已切换到 Codex 引擎；请在设置 → 更新安装 Codex CLI"), Toast.LENGTH_LONG).show();
        } else if (target == DualSplitLayoutPolicy.Mode.SPLIT && !canSplitWide) {
            Toast.makeText(act, NativeTheme.t("已记住分屏偏好；宽屏（≥760dp）时将自动并排展开"), Toast.LENGTH_SHORT).show();
        }
        NativeHostBridge.setDualLayoutMode(act, target);
    }

    LinearLayout.LayoutParams layoutParams() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = theme.dp(2);
        lp.rightMargin = theme.dp(4);
        return lp;
    }
}
