package ha.chi.neo.ui.shell;

import android.app.Activity;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.Toast;

import ha.chi.neo.NativeHostBridge;
import ha.chi.neo.ui.model.DualSplitLayoutPolicy;
import ha.chi.neo.ui.theme.NativeTheme;

import java.util.List;
import java.util.function.Consumer;

/**
 * 平板双引擎分屏 / 独占整屏工作台宿主（单向托管 AGY 与 Codex 两套常驻 NativeWorkspaceShell）：
 * - 三态瞬切（AGY 独占 / Codex 独占 / 左右分屏），零 Activity 重建、零会话流中断；
 * - 支持 35%~65% 拖拽调宽、双击复位 50:50、折痕感知与窄屏（<760dp）自动优雅退化；
 * - 顶层统一承接 WindowInsets 与 GPU 软键盘平移动画，精准拆分左右安全区；
 * - 支持外接键盘快捷键：Ctrl+1 / Ctrl+2 / Ctrl+3(Ctrl+\) / Ctrl+Tab。
 */
public final class DualWorkspaceHost extends FrameLayout {
    private static final String KEY_STATE_AGY = "dual_shell_agy";
    private static final String KEY_STATE_CODEX = "dual_shell_codex";

    private final Activity act;
    private NativeTheme theme;
    private final View splitLine, leftFocusBar, rightFocusBar;
    private final WorkspaceSplitter splitter;
    private final NativeHostBridge.FoldHandle fold;
    private final Runnable layoutListener = this::onDualLayoutChanged;

    private NativeWorkspaceShell agyShell, codexShell;
    private Bundle pendingAgyState, pendingCodexState;
    private List<Rect> folds = List.of();
    private DualSplitLayoutPolicy.SplitPlan plan;

    private int measuredW, measuredH, sysL, sysT, sysR, sysB;
    private boolean draggingSplit, destroyed, syncingSiblingTheme;
    private float dragRatio = DualSplitLayoutPolicy.DEFAULT_SPLIT_RATIO;

    public DualWorkspaceHost(Activity act) {
        super(act);
        this.act = act;
        this.theme = NativeTheme.defaultTheme(act);
        setBackgroundColor(theme.bg);

        splitLine = addOverlayView(new View(act));
        splitter = new WorkspaceSplitter(act, false,
            () -> plan != null ? plan.leftWidthPx() : measuredW / 2,
            this::onDragSplitWidth, this::onCommitSplitWidth, this::onResetSplitWidth);
        splitter.setContentDescription(NativeTheme.t("调整双引擎分屏宽度"));
        addOverlayView(splitter);
        leftFocusBar = addOverlayView(new View(act));
        rightFocusBar = addOverlayView(new View(act));
        applyHostTheme(theme);

        fold = NativeHostBridge.attachFold(act, next -> {
            if (destroyed || folds.equals(next)) return;
            folds = next == null ? List.of() : next;
            requestLayout();
        });
        NativeKeyboardHelper.attach(act, this, this::onSystemInsets, createImeDelegate());
        NativeHostBridge.setDualLayoutListener(layoutListener);
        ensureVisibleShellsMounted();
    }

    private <T extends View> T addOverlayView(T v) {
        v.setVisibility(GONE);
        addView(v);
        return v;
    }

    private static void setVis(View v, boolean vis) {
        int next = vis ? VISIBLE : GONE;
        if (v.getVisibility() != next) v.setVisibility(next);
    }

    private static void measureExact(View v, int w, int h) {
        v.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY));
    }

    private void forEachShell(Consumer<NativeWorkspaceShell> fn) {
        if (agyShell != null) fn.accept(agyShell);
        if (codexShell != null) fn.accept(codexShell);
    }

    private NativeKeyboardHelper.ImeAnimationDelegate createImeDelegate() {
        return new NativeKeyboardHelper.ImeAnimationDelegate() {
            @Override public int computeListLiftPx(int startLift, int endLift) {
                NativeWorkspaceShell active = activeOrFocusedShell();
                return active != null ? active.computeExternalImeListLiftPx(startLift, endLift) : 0;
            }
            @Override public void onImeTranslation(float composerTy, float listTy) {
                forEachShell(s -> { if (s.getVisibility() == VISIBLE) s.applyExternalImeTranslation(composerTy, listTy); });
            }
        };
    }

    private void onDualLayoutChanged() {
        if (destroyed) return;
        draggingSplit = false;
        ensureVisibleShellsMounted();
        requestLayout();
    }

    private NativeWorkspaceShell shellFor(String engine) {
        return DualSplitLayoutPolicy.ENGINE_CODEX.equals(engine) ? codexShell : agyShell;
    }

    private NativeWorkspaceShell ensureShell(String engine) {
        String norm = NativeHostBridge.normalizeEngine(engine);
        NativeWorkspaceShell existing = shellFor(norm);
        if (existing != null) return existing;
        NativeWorkspaceShell created = new NativeWorkspaceShell(act, norm, true);
        created.setOnThemeSelectedListener(() -> onShellThemeSelected(created));
        if (DualSplitLayoutPolicy.ENGINE_CODEX.equals(norm)) {
            codexShell = created;
            if (pendingCodexState != null) { created.onRestoreInstanceState(pendingCodexState); pendingCodexState = null; }
        } else {
            agyShell = created;
            if (pendingAgyState != null) { created.onRestoreInstanceState(pendingAgyState); pendingAgyState = null; }
        }
        addView(created, 0);
        return created;
    }

    private void onShellThemeSelected(NativeWorkspaceShell source) {
        if (destroyed || syncingSiblingTheme) return;
        syncingSiblingTheme = true;
        try {
            NativeTheme next = NativeTheme.defaultTheme(act);
            if (next != null) applyHostTheme(next);
            NativeWorkspaceShell sibling = source == agyShell ? codexShell : agyShell;
            if (sibling != null) sibling.onHostConfigChanged();
        } finally {
            syncingSiblingTheme = false;
        }
    }

    private void applyHostTheme(NativeTheme next) {
        theme = next;
        setBackgroundColor(theme.bg);
        splitLine.setBackgroundColor(theme.divider);
        splitter.applyTheme(theme);
        leftFocusBar.setBackgroundColor(theme.accent);
        rightFocusBar.setBackgroundColor(theme.accent);
    }

    private DualSplitLayoutPolicy.SplitPlan computeCurrentPlan(int widthPx) {
        int splitW = theme.dp(DualSplitLayoutPolicy.DEFAULT_SPLITTER_DP), foldL = 0, foldR = 0;
        if (widthPx > 0 && measuredH > 0) {
            for (Rect r : folds) {
                if (r != null && r.height() >= r.width() && r.height() >= measuredH / 2) {
                    foldL = r.left; foldR = r.right; break;
                }
            }
        }
        float ratio = draggingSplit ? dragRatio : NativeHostBridge.splitRatio();
        return DualSplitLayoutPolicy.compute(NativeHostBridge.isDualEngine(), NativeHostBridge.appEngine(),
            NativeHostBridge.dualLayoutMode(), NativeHostBridge.focusedEngine(), ratio,
            NativeHostBridge.splitReversed(), widthPx, theme.density, splitW, foldL, foldR);
    }

    private void ensureVisibleShellsMounted() {
        int refW = measuredW > 0 ? measuredW : act.getResources().getDisplayMetrics().widthPixels;
        DualSplitLayoutPolicy.SplitPlan p = computeCurrentPlan(refW);
        ensureShell(p.leftEngine());
        if (p.splitActive() && !p.rightEngine().isEmpty()) ensureShell(p.rightEngine());
    }

    private void onDragSplitWidth(int leftPx) {
        if (plan == null || !plan.splitActive() || measuredW <= 0) return;
        draggingSplit = true;
        int usable = Math.max(1, measuredW - Math.max(1, plan.splitterWidthPx()));
        dragRatio = DualSplitLayoutPolicy.clampSplitRatio(leftPx / (float) usable);
        requestLayout();
    }

    private void onCommitSplitWidth() {
        if (!draggingSplit) return;
        float finalRatio = DualSplitLayoutPolicy.clampSplitRatio(dragRatio);
        draggingSplit = false;
        NativeHostBridge.setSplitRatio(act, finalRatio);
        requestLayout();
    }

    private void onResetSplitWidth() {
        draggingSplit = false;
        dragRatio = DualSplitLayoutPolicy.DEFAULT_SPLIT_RATIO;
        NativeHostBridge.setSplitRatio(act, DualSplitLayoutPolicy.DEFAULT_SPLIT_RATIO);
        requestLayout();
    }

    private void onSystemInsets(int l, int t, int r, int b) {
        int nl = Math.max(0, l), nt = Math.max(0, t), nr = Math.max(0, r), nb = Math.max(0, b);
        if (nl == sysL && nt == sysT && nr == sysR && nb == sysB) return;
        sysL = nl; sysT = nt; sysR = nr; sysB = nb;
        dispatchInsetsToShells();
    }

    private void dispatchInsetsToShells() {
        if (plan == null) return;
        NativeWorkspaceShell left = shellFor(plan.leftEngine());
        if (plan.splitActive()) {
            NativeWorkspaceShell right = shellFor(plan.rightEngine());
            if (left != null) left.applyExternalSystemInsets(sysL, sysT, 0, sysB);
            if (right != null) right.applyExternalSystemInsets(0, sysT, sysR, sysB);
        } else if (left != null) {
            left.applyExternalSystemInsets(sysL, sysT, sysR, sysB);
        }
    }

    private void syncPaneVisualStates(int widthPx) {
        if (plan == null) return;
        boolean canSplitWide = DualSplitLayoutPolicy.canSplitAtWidth(NativeHostBridge.isDualEngine(), widthPx, theme.density);
        String focus = NativeHostBridge.focusedEngine();
        forEachShell(s -> {
            setVis(s, plan.showsEngine(s.engine()));
            s.setSplitPaneState(plan.splitActive(), focus.equals(s.engine()), canSplitWide);
        });
        setVis(splitLine, plan.splitActive());
        setVis(splitter, plan.splitActive());
        setVis(leftFocusBar, plan.splitActive() && focus.equals(plan.leftEngine()));
        setVis(rightFocusBar, plan.splitActive() && focus.equals(plan.rightEngine()));
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int w = MeasureSpec.getSize(widthSpec), h = MeasureSpec.getSize(heightSpec);
        setMeasuredDimension(w, h);
        measuredW = w; measuredH = h;
        int innerH = Math.max(0, h - getPaddingTop() - getPaddingBottom());
        plan = computeCurrentPlan(w);

        NativeWorkspaceShell left = ensureShell(plan.leftEngine());
        NativeWorkspaceShell right = plan.splitActive() ? ensureShell(plan.rightEngine()) : null;
        syncPaneVisualStates(w);
        dispatchInsetsToShells();

        if (left != null && left.getVisibility() == VISIBLE) measureExact(left, plan.leftWidthPx(), innerH);
        if (right != null && right.getVisibility() == VISIBLE) measureExact(right, plan.rightWidthPx(), innerH);
        if (plan.splitActive()) {
            measureExact(splitLine, Math.max(1, theme.borderPx(1f)), innerH);
            measureExact(splitter, plan.splitterWidthPx(), innerH);
            int barH = Math.max(2, theme.dp(2));
            if (leftFocusBar.getVisibility() == VISIBLE) measureExact(leftFocusBar, plan.leftWidthPx(), barH);
            if (rightFocusBar.getVisibility() == VISIBLE) measureExact(rightFocusBar, plan.rightWidthPx(), barH);
        }
    }

    @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        if (plan == null) return;
        int padT = getPaddingTop(), innerH = Math.max(0, (bottom - top) - padT - getPaddingBottom());
        NativeWorkspaceShell lShell = shellFor(plan.leftEngine());
        if (lShell != null && lShell.getVisibility() == VISIBLE) lShell.layout(0, padT, plan.leftWidthPx(), padT + innerH);
        if (!plan.splitActive()) return;

        NativeWorkspaceShell rShell = shellFor(plan.rightEngine());
        if (rShell != null && rShell.getVisibility() == VISIBLE) {
            rShell.layout(plan.rightLeftPx(), padT, plan.rightLeftPx() + plan.rightWidthPx(), padT + innerH);
        }
        int lineW = splitLine.getMeasuredWidth();
        int centerX = plan.splitterLeftPx() + plan.splitterWidthPx() / 2;
        splitLine.layout(centerX - lineW / 2, padT, centerX - lineW / 2 + lineW, padT + innerH);
        splitter.layout(plan.splitterLeftPx(), padT, plan.splitterLeftPx() + plan.splitterWidthPx(), padT + innerH);
        int barTop = padT + sysT, barH = Math.max(2, theme.dp(2));
        if (leftFocusBar.getVisibility() == VISIBLE) leftFocusBar.layout(0, barTop, plan.leftWidthPx(), barTop + barH);
        if (rightFocusBar.getVisibility() == VISIBLE) {
            rightFocusBar.layout(plan.rightLeftPx(), barTop, plan.rightLeftPx() + plan.rightWidthPx(), barTop + barH);
        }
    }

    @Override public boolean dispatchTouchEvent(MotionEvent ev) {
        if (ev != null && ev.getActionMasked() == MotionEvent.ACTION_DOWN && plan != null && plan.splitActive()) {
            float x = ev.getX();
            String hit = x < plan.splitterLeftPx() ? plan.leftEngine() : x >= plan.rightLeftPx() ? plan.rightEngine() : null;
            if (hit != null && NativeHostBridge.setFocusedEngine(act, hit)) {
                syncPaneVisualStates(measuredW);
                requestLayout();
            }
        }
        return super.dispatchTouchEvent(ev);
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if (event != null && event.getAction() == KeyEvent.ACTION_DOWN && NativeHostBridge.isDualEngine()) {
            DualSplitLayoutPolicy.ShortcutAction action = DualSplitLayoutPolicy.resolveShortcut(
                true, event.isCtrlPressed(), event.isAltPressed(), event.isMetaPressed(), event.getKeyCode());
            if (handleShortcut(action)) return true;
        }
        return super.dispatchKeyEvent(event);
    }

    private boolean handleShortcut(DualSplitLayoutPolicy.ShortcutAction action) {
        return switch (action) {
            case SOLO_AGY -> { NativeHostBridge.setDualLayoutMode(act, DualSplitLayoutPolicy.Mode.SINGLE_AGY); yield true; }
            case SOLO_CODEX -> { NativeHostBridge.setDualLayoutMode(act, DualSplitLayoutPolicy.Mode.SINGLE_CODEX); yield true; }
            case TOGGLE_SPLIT -> toggleSplitShortcut();
            case FOCUS_OTHER_PANE -> focusOtherPaneShortcut();
            default -> false;
        };
    }

    private boolean toggleSplitShortcut() {
        if (NativeHostBridge.dualLayoutMode() == DualSplitLayoutPolicy.Mode.SPLIT) {
            NativeHostBridge.setDualLayoutMode(act, DualSplitLayoutPolicy.soloModeFor(NativeHostBridge.focusedEngine()));
        } else {
            if (!DualSplitLayoutPolicy.canSplitAtWidth(true, measuredW, theme.density)) {
                Toast.makeText(act, NativeTheme.t("当前屏幕宽度不足 760dp，横屏或拉宽后自动启用左右分屏"), Toast.LENGTH_SHORT).show();
            }
            NativeHostBridge.setDualLayoutMode(act, DualSplitLayoutPolicy.Mode.SPLIT);
        }
        return true;
    }

    private boolean focusOtherPaneShortcut() {
        if (plan == null || !plan.splitActive()) return false;
        String next = DualSplitLayoutPolicy.otherEngine(NativeHostBridge.focusedEngine());
        NativeHostBridge.setFocusedEngine(act, next);
        syncPaneVisualStates(measuredW);
        requestLayout();
        NativeWorkspaceShell target = shellFor(next);
        if (target != null) target.requestFocus();
        return true;
    }

    private NativeWorkspaceShell activeOrFocusedShell() {
        NativeWorkspaceShell s = shellFor(NativeHostBridge.focusedEngine());
        if (s != null && s.getVisibility() == VISIBLE) return s;
        if (plan != null && shellFor(plan.leftEngine()) != null) return shellFor(plan.leftEngine());
        return agyShell != null ? agyShell : codexShell;
    }

    public void focusEngineForNotification(String engine) {
        if (destroyed || engine == null || engine.isEmpty() || !NativeHostBridge.isDualEngine()) return;
        String norm = NativeHostBridge.normalizeEngine(engine);
        if (plan != null && plan.splitActive()) {
            NativeHostBridge.setFocusedEngine(act, norm);
            syncPaneVisualStates(measuredW);
            requestLayout();
        } else {
            NativeHostBridge.setDualLayoutMode(act, DualSplitLayoutPolicy.soloModeFor(norm));
        }
        ensureShell(norm);
    }

    public void onEngineGatewayReady(String engine) {
        if (destroyed) return;
        NativeWorkspaceShell target = shellFor(NativeHostBridge.normalizeEngine(engine));
        if (target != null) target.onHostResume();
    }

    public void onHostResume() { if (!destroyed) forEachShell(NativeWorkspaceShell::onHostResume); }
    public void onHostStop() { if (!destroyed) forEachShell(NativeWorkspaceShell::onHostStop); }
    public void onTrimMemory(int level) { if (!destroyed) forEachShell(s -> s.onTrimMemory(level)); }

    public void onHostConfigChanged() {
        if (destroyed) return;
        NativeTheme next = NativeTheme.defaultTheme(act);
        if (next != null && next != theme) applyHostTheme(next);
        forEachShell(NativeWorkspaceShell::onHostConfigChanged);
        requestApplyInsets();
        requestLayout();
    }

    @Override protected void onConfigurationChanged(Configuration c) { super.onConfigurationChanged(c); onHostConfigChanged(); }

    public void onSaveInstanceState(Bundle out) {
        if (out == null) return;
        if (agyShell != null) { Bundle b = new Bundle(); agyShell.onSaveInstanceState(b); out.putBundle(KEY_STATE_AGY, b); }
        if (codexShell != null) { Bundle b = new Bundle(); codexShell.onSaveInstanceState(b); out.putBundle(KEY_STATE_CODEX, b); }
    }

    public void onRestoreInstanceState(Bundle in) {
        if (in == null) return;
        Bundle a = in.getBundle(KEY_STATE_AGY), c = in.getBundle(KEY_STATE_CODEX);
        if (a == null && c == null) {
            NativeWorkspaceShell cur = activeOrFocusedShell();
            if (cur != null) cur.onRestoreInstanceState(in);
            return;
        }
        if (a != null) { if (agyShell != null) agyShell.onRestoreInstanceState(a); else pendingAgyState = a; }
        if (c != null) { if (codexShell != null) codexShell.onRestoreInstanceState(c); else pendingCodexState = c; }
    }

    public void showWhatsNew(String rawJson, Runnable onShown) {
        NativeWorkspaceShell target = activeOrFocusedShell();
        if (target != null) target.showWhatsNew(rawJson, onShown);
    }

    public boolean onActivityResult(int req, int res, Intent data) {
        NativeWorkspaceShell primary = activeOrFocusedShell();
        if (primary != null && primary.onActivityResult(req, res, data)) return true;
        NativeWorkspaceShell other = primary == agyShell ? codexShell : agyShell;
        return other != null && other.onActivityResult(req, res, data);
    }

    public boolean onBackPressed() {
        NativeWorkspaceShell primary = activeOrFocusedShell();
        if (primary != null && primary.onBackPressed()) return true;
        if (plan != null && plan.splitActive()) {
            NativeWorkspaceShell other = primary == agyShell ? codexShell : agyShell;
            if (other != null && other.onBackPressed()) return true;
        }
        return false;
    }

    @Override protected void onAttachedToWindow() { super.onAttachedToWindow(); if (!destroyed) fold.start(); }
    @Override protected void onDetachedFromWindow() { fold.stop(); folds = List.of(); super.onDetachedFromWindow(); }

    public void destroy() {
        destroyed = true;
        NativeHostBridge.clearDualLayoutListener(layoutListener);
        fold.stop();
        if (agyShell != null) { agyShell.destroy(); agyShell = null; }
        if (codexShell != null) { codexShell.destroy(); codexShell = null; }
    }
}
