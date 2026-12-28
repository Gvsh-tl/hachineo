package ha.chi.neo.ui.model;

/**
 * 纯 JVM 契约回归：验证平板双引擎分屏 / 独占整屏布局策略（DualSplitLayoutPolicy）。
 * 覆盖 Xiaomi Pad 7S Pro 12.5" 横竖屏（~1200dp / ~800dp）、窄屏自动退化、比例钳制、
 * 左右交换、竖向折痕吸附与外接键盘快捷键解析。
 */
public final class DualSplitLayoutPolicyTest {
    private static int checks;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        checks++;
    }

    public static void main(String[] args) {
        testModeWireAndActiveEngine();
        testWidthThresholdsForTabletAndPhone();
        testSoloAndSingleEnginePlans();
        testSplitPlansClampingAndSwap();
        testNarrowDegradationPreservesFocus();
        testVerticalFoldSnapping();
        testPointerRatioAndShortcuts();
        System.out.println("PASS DualSplitLayoutPolicyTest (" + checks + " assertions)");
    }

    private static void testModeWireAndActiveEngine() {
        check(DualSplitLayoutPolicy.Mode.fromWire("single_agy", "codex") == DualSplitLayoutPolicy.Mode.SINGLE_AGY,
            "wire single_agy parses to SINGLE_AGY");
        check(DualSplitLayoutPolicy.Mode.fromWire("single_codex", "agy") == DualSplitLayoutPolicy.Mode.SINGLE_CODEX,
            "wire single_codex parses to SINGLE_CODEX");
        check(DualSplitLayoutPolicy.Mode.fromWire("split", "agy") == DualSplitLayoutPolicy.Mode.SPLIT,
            "wire split parses to SPLIT");
        check(DualSplitLayoutPolicy.Mode.fromWire("unknown", "codex") == DualSplitLayoutPolicy.Mode.SINGLE_CODEX,
            "unknown wire falls back to fallbackEngine=codex");
        check(DualSplitLayoutPolicy.Mode.fromWire(null, "agy") == DualSplitLayoutPolicy.Mode.SINGLE_AGY,
            "null wire falls back to SINGLE_AGY");

        check("codex".equals(DualSplitLayoutPolicy.resolveActiveEngine(false, "codex", DualSplitLayoutPolicy.Mode.SPLIT, "agy")),
            "single-engine build ignores SPLIT and pins to buildEngine");
        check("agy".equals(DualSplitLayoutPolicy.resolveActiveEngine(true, "agy", DualSplitLayoutPolicy.Mode.SINGLE_AGY, "codex")),
            "SINGLE_AGY resolves active engine to agy");
        check("codex".equals(DualSplitLayoutPolicy.resolveActiveEngine(true, "agy", DualSplitLayoutPolicy.Mode.SINGLE_CODEX, "agy")),
            "SINGLE_CODEX resolves active engine to codex");
        check("codex".equals(DualSplitLayoutPolicy.resolveActiveEngine(true, "agy", DualSplitLayoutPolicy.Mode.SPLIT, "codex")),
            "SPLIT resolves active engine to focusedEngine=codex");
        check("agy".equals(DualSplitLayoutPolicy.resolveActiveEngine(true, "agy", DualSplitLayoutPolicy.Mode.SPLIT, "agy")),
            "SPLIT resolves active engine to focusedEngine=agy");
    }

    private static void testWidthThresholdsForTabletAndPhone() {
        // Xiaomi Pad 7S Pro 12.5" 横屏 ~1200dp (3200px @ ~2.667) & 竖屏 ~800dp (2136px @ ~2.667)
        check(DualSplitLayoutPolicy.canSplitAtWidth(true, 3200, 2.667f),
            "Pad 7S Pro landscape (~1200dp) allows split");
        check(DualSplitLayoutPolicy.canSplitAtWidth(true, 2136, 2.667f),
            "Pad 7S Pro portrait (~800dp) allows split");
        check(DualSplitLayoutPolicy.canSplitAtWidth(true, 1520, 2.0f),
            "exact 760dp boundary allows split");
        check(!DualSplitLayoutPolicy.canSplitAtWidth(true, 1518, 2.0f),
            "759dp below threshold forbids split");
        check(!DualSplitLayoutPolicy.canSplitAtWidth(true, 1080, 2.75f),
            "phone portrait (~392dp) forbids split");
        check(!DualSplitLayoutPolicy.canSplitAtWidth(false, 3200, 2.667f),
            "single-engine build never allows split even on tablet");
        check(!DualSplitLayoutPolicy.canSplitAtWidth(true, 0, 2.0f),
            "zero width forbids split");
    }

    private static void testSoloAndSingleEnginePlans() {
        var singleBuild = DualSplitLayoutPolicy.compute(
            false, "codex", DualSplitLayoutPolicy.Mode.SPLIT, "agy", 0.5f, false, 3200, 2.667f, 26, 0, 0);
        check(!singleBuild.splitActive() && !singleBuild.degradedFromSplit(),
            "single-engine build produces non-split, non-degraded plan");
        check("codex".equals(singleBuild.leftEngine()) && singleBuild.leftWidthPx() == 3200 && singleBuild.rightWidthPx() == 0,
            "single-engine build gives 100% width to buildEngine");
        check(singleBuild.showsEngine("codex") && !singleBuild.showsEngine("agy"),
            "showsEngine matches single build engine");

        var soloCodex = DualSplitLayoutPolicy.compute(
            true, "agy", DualSplitLayoutPolicy.Mode.SINGLE_CODEX, "agy", 0.5f, false, 3200, 2.667f, 26, 0, 0);
        check(!soloCodex.splitActive() && soloCodex.effectiveMode() == DualSplitLayoutPolicy.Mode.SINGLE_CODEX,
            "SINGLE_CODEX solo plan occupies full tablet screen");
        check("codex".equals(soloCodex.leftEngine()) && soloCodex.leftWidthPx() == 3200 && soloCodex.rightWidthPx() == 0,
            "SINGLE_CODEX gives full 3200px width");
        check(soloCodex.showsEngine("codex") && !soloCodex.showsEngine("agy"),
            "SINGLE_CODEX shows only codex");
    }

    private static void testSplitPlansClampingAndSwap() {
        // 标准 50:50（Pad 7S Pro 横屏 3200px，分隔条 26px）
        var even = DualSplitLayoutPolicy.compute(
            true, "agy", DualSplitLayoutPolicy.Mode.SPLIT, "agy", 0.50f, false, 3200, 2.667f, 26, 0, 0);
        check(even.splitActive() && !even.degradedFromSplit(), "tablet SPLIT is active");
        check("agy".equals(even.leftEngine()) && "codex".equals(even.rightEngine()),
            "default order is AGY left, Codex right");
        check(even.leftWidthPx() == 1587 && even.splitterLeftPx() == 1587 && even.splitterWidthPx() == 26
                && even.rightLeftPx() == 1613 && even.rightWidthPx() == 1587,
            "50:50 split sums exactly to container width");
        check(even.showsEngine("agy") && even.showsEngine("codex"),
            "split shows both engines");

        // 左右交换 + 越界比例钳制（0.10 -> 0.35；0.95 -> 0.65；NaN -> 0.50）
        var minClamped = DualSplitLayoutPolicy.compute(
            true, "agy", DualSplitLayoutPolicy.Mode.SPLIT, "codex", 0.10f, true, 2020, 2.0f, 20, 0, 0);
        check("codex".equals(minClamped.leftEngine()) && "agy".equals(minClamped.rightEngine()),
            "splitReversed swaps Codex to left and AGY to right");
        check(minClamped.leftWidthPx() == 700 && minClamped.rightWidthPx() == 1300,
            "0.10 ratio clamps to 0.35 (700/1300 out of 2000 usable)");

        var maxClamped = DualSplitLayoutPolicy.compute(
            true, "agy", DualSplitLayoutPolicy.Mode.SPLIT, "agy", 0.95f, false, 2020, 2.0f, 20, 0, 0);
        check(maxClamped.leftWidthPx() == 1300 && maxClamped.rightWidthPx() == 700,
            "0.95 ratio clamps to 0.65 (1300/700 out of 2000 usable)");

        check(Math.abs(DualSplitLayoutPolicy.clampSplitRatio(Float.NaN) - 0.50f) < 1e-6f,
            "NaN ratio falls back to 0.50");
        check(Math.abs(DualSplitLayoutPolicy.clampSplitRatio(Float.POSITIVE_INFINITY) - 0.50f) < 1e-6f,
            "Infinity ratio falls back to 0.50");
    }

    private static void testNarrowDegradationPreservesFocus() {
        // 窄屏/手机窗口（<760dp）下 SPLIT 自动退化为 focusedEngine 独占
        var degradedCodex = DualSplitLayoutPolicy.compute(
            true, "agy", DualSplitLayoutPolicy.Mode.SPLIT, "codex", 0.50f, false, 1080, 2.75f, 28, 0, 0);
        check(!degradedCodex.splitActive() && degradedCodex.degradedFromSplit(),
            "narrow width marks degradedFromSplit=true");
        check(degradedCodex.effectiveMode() == DualSplitLayoutPolicy.Mode.SINGLE_CODEX
                && "codex".equals(degradedCodex.leftEngine()) && degradedCodex.leftWidthPx() == 1080,
            "degraded split keeps focusedEngine=codex fullscreen");

        var degradedAgy = DualSplitLayoutPolicy.compute(
            true, "agy", DualSplitLayoutPolicy.Mode.SPLIT, "agy", 0.50f, true, 1200, 2.0f, 20, 0, 0);
        check(!degradedAgy.splitActive() && degradedAgy.degradedFromSplit()
                && degradedAgy.effectiveMode() == DualSplitLayoutPolicy.Mode.SINGLE_AGY
                && "agy".equals(degradedAgy.leftEngine()),
            "degraded split keeps focusedEngine=agy fullscreen");
    }

    private static void testVerticalFoldSnapping() {
        // 居中竖向折痕（2200px 宽，折痕 1090..1110）：沿折痕精准切分
        var foldPlan = DualSplitLayoutPolicy.compute(
            true, "agy", DualSplitLayoutPolicy.Mode.SPLIT, "agy", 0.60f, false, 2200, 2.5f, 20, 1090, 1110);
        check(foldPlan.splitActive() && foldPlan.leftWidthPx() == 1090 && foldPlan.splitterLeftPx() == 1090
                && foldPlan.splitterWidthPx() == 20 && foldPlan.rightLeftPx() == 1110 && foldPlan.rightWidthPx() == 1090,
            "centered vertical fold snaps panes cleanly around hinge");

        // 极端偏边折痕（<35% 宽度）忽略折痕，按用户比例切分
        var edgeFold = DualSplitLayoutPolicy.compute(
            true, "agy", DualSplitLayoutPolicy.Mode.SPLIT, "agy", 0.50f, false, 2020, 2.0f, 20, 300, 320);
        check(edgeFold.leftWidthPx() == 1000 && edgeFold.rightWidthPx() == 1000,
            "off-center fold narrower than 35% falls back to ratio split");
    }

    private static void testPointerRatioAndShortcuts() {
        float mid = DualSplitLayoutPolicy.ratioFromPointerX(1010f, 2020, 20);
        check(Math.abs(mid - 0.50f) < 1e-4f, "pointer at center computes 0.50 ratio");
        float low = DualSplitLayoutPolicy.ratioFromPointerX(50f, 2020, 20);
        check(Math.abs(low - 0.35f) < 1e-4f, "pointer near left edge clamps to 0.35");
        float high = DualSplitLayoutPolicy.ratioFromPointerX(1980f, 2020, 20);
        check(Math.abs(high - 0.65f) < 1e-4f, "pointer near right edge clamps to 0.65");

        // 外接键盘快捷键（Ctrl+1 / Ctrl+2 / Ctrl+3 / Ctrl+\ / Ctrl+Tab）
        check(DualSplitLayoutPolicy.resolveShortcut(true, true, false, false, 8) == DualSplitLayoutPolicy.ShortcutAction.SOLO_AGY,
            "Ctrl+1 -> SOLO_AGY");
        check(DualSplitLayoutPolicy.resolveShortcut(true, true, false, false, 9) == DualSplitLayoutPolicy.ShortcutAction.SOLO_CODEX,
            "Ctrl+2 -> SOLO_CODEX");
        check(DualSplitLayoutPolicy.resolveShortcut(true, true, false, false, 10) == DualSplitLayoutPolicy.ShortcutAction.TOGGLE_SPLIT,
            "Ctrl+3 -> TOGGLE_SPLIT");
        check(DualSplitLayoutPolicy.resolveShortcut(true, true, false, false, 73) == DualSplitLayoutPolicy.ShortcutAction.TOGGLE_SPLIT,
            "Ctrl+\\ -> TOGGLE_SPLIT");
        check(DualSplitLayoutPolicy.resolveShortcut(true, true, false, false, 61) == DualSplitLayoutPolicy.ShortcutAction.FOCUS_OTHER_PANE,
            "Ctrl+Tab -> FOCUS_OTHER_PANE");
        check(DualSplitLayoutPolicy.resolveShortcut(true, true, true, false, 8) == DualSplitLayoutPolicy.ShortcutAction.NONE,
            "Ctrl+Alt+1 ignored");
        check(DualSplitLayoutPolicy.resolveShortcut(true, false, false, false, 8) == DualSplitLayoutPolicy.ShortcutAction.NONE,
            "plain 1 without Ctrl ignored");
        check(DualSplitLayoutPolicy.resolveShortcut(false, true, false, false, 10) == DualSplitLayoutPolicy.ShortcutAction.NONE,
            "single-engine build ignores shortcuts");
    }
}
