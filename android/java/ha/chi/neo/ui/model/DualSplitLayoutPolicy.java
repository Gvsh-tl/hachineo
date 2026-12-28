package ha.chi.neo.ui.model;

/**
 * 平板双引擎分屏 / 独占整屏纯逻辑布局策略（零 Android 依赖，Tier-1 纯 JVM 可测）：
 * - 三态切换：SINGLE_AGY（AGY 独占）、SINGLE_CODEX（Codex 独占）、SPLIT（左右分屏 AGY | Codex）；
 * - 当设备宽度 < 760dp 或非双引擎构建时，自动退化为 focusedEngine 独占整屏，但保留用户 SPLIT 偏好，
 *   待屏幕恢复宽屏（如平板旋转/退出系统分屏）时自动恢复左右分屏；
 * - 分隔条比例钳制在 [0.35, 0.65]，默认 0.50，双击复位 0.50；存在居中竖向折痕时优先沿折痕切分；
 * - 统一硬件键盘快捷键动作解析（Ctrl+1 / Ctrl+2 / Ctrl+3 / Ctrl+\ / Ctrl+Tab）。
 */
public final class DualSplitLayoutPolicy {
    public static final String ENGINE_AGY = "agy";
    public static final String ENGINE_CODEX = "codex";

    /** 平板双引擎左右分屏最小可用宽度（dp）：适配 Xiaomi Pad 7S Pro 12.5" 横屏 ~1200dp 与竖屏 ~800dp。 */
    public static final int SPLIT_MIN_WIDTH_DP = 760;
    public static final float DEFAULT_SPLIT_RATIO = 0.50f;
    public static final float MIN_SPLIT_RATIO = 0.35f;
    public static final float MAX_SPLIT_RATIO = 0.65f;
    public static final int DEFAULT_SPLITTER_DP = 10;

    public enum Mode {
        SINGLE_AGY("single_agy"),
        SINGLE_CODEX("single_codex"),
        SPLIT("split");

        public final String wire;

        Mode(String wire) { this.wire = wire; }

        public static Mode fromWire(String raw, String fallbackEngine) {
            if (raw != null) {
                switch (raw) {
                    case "single_agy": return SINGLE_AGY;
                    case "single_codex": return SINGLE_CODEX;
                    case "split": return SPLIT;
                    default: break;
                }
            }
            return ENGINE_CODEX.equals(fallbackEngine) ? SINGLE_CODEX : SINGLE_AGY;
        }
    }

    public enum ShortcutAction {
        NONE,
        SOLO_AGY,
        SOLO_CODEX,
        TOGGLE_SPLIT,
        FOCUS_OTHER_PANE
    }

    /** 一次布局计算结果（所有横向坐标均为相对容器左边缘的 px）。 */
    public record SplitPlan(
        Mode effectiveMode,
        boolean splitActive,
        boolean degradedFromSplit,
        String leftEngine,
        String rightEngine,
        int leftWidthPx,
        int splitterLeftPx,
        int splitterWidthPx,
        int rightLeftPx,
        int rightWidthPx
    ) {
        public boolean showsEngine(String engine) {
            String norm = normalizeEngine(engine);
            return norm.equals(leftEngine) || (splitActive && norm.equals(rightEngine));
        }
    }

    private DualSplitLayoutPolicy() {}

    public static String normalizeEngine(String engine) {
        return ENGINE_CODEX.equals(engine) ? ENGINE_CODEX : ENGINE_AGY;
    }

    public static String otherEngine(String engine) {
        return ENGINE_CODEX.equals(engine) ? ENGINE_AGY : ENGINE_CODEX;
    }

    public static float clampSplitRatio(float ratio) {
        if (Float.isNaN(ratio) || Float.isInfinite(ratio)) return DEFAULT_SPLIT_RATIO;
        return Math.max(MIN_SPLIT_RATIO, Math.min(MAX_SPLIT_RATIO, ratio));
    }

    public static Mode soloModeFor(String engine) {
        return ENGINE_CODEX.equals(engine) ? Mode.SINGLE_CODEX : Mode.SINGLE_AGY;
    }

    public static boolean canSplitAtWidth(boolean dualEnabled, int widthPx, float density) {
        if (!dualEnabled || widthPx <= 0) return false;
        float d = density > 0f ? density : 1f;
        float widthDp = widthPx / d;
        return widthDp >= SPLIT_MIN_WIDTH_DP;
    }

    /** 根据当前模式与焦点引擎计算逻辑激活引擎（兼容旧单引擎/焦点语义）。 */
    public static String resolveActiveEngine(boolean dualEnabled, String buildEngine, Mode mode, String focusedEngine) {
        if (!dualEnabled) return normalizeEngine(buildEngine);
        Mode safeMode = mode == null ? Mode.SINGLE_AGY : mode;
        return switch (safeMode) {
            case SINGLE_AGY -> ENGINE_AGY;
            case SINGLE_CODEX -> ENGINE_CODEX;
            case SPLIT -> normalizeEngine(focusedEngine);
        };
    }

    /**
     * 计算双引擎工作台几何布局。
     *
     * @param dualEnabled    当前构建是否启用双引擎
     * @param buildEngine    单引擎构建时的固定引擎
     * @param preferredMode  用户保存的模式（SPLIT 在窄屏下自动退化，但不改写偏好）
     * @param focusedEngine  当前焦点引擎（分屏退化时作为独占引擎）
     * @param splitRatio     用户拖拽后的左栏占比（自动钳制到 [0.35, 0.65]）
     * @param splitReversed  false = AGY 左 / Codex 右；true = Codex 左 / AGY 右
     * @param totalWidthPx   容器总宽（px）
     * @param density        屏幕密度
     * @param splitterWidthPx 分隔条宽度（px）
     * @param foldLeftPx     居中竖向折痕左边界（<=0 表示无折痕）
     * @param foldRightPx    居中竖向折痕右边界（<=foldLeftPx 表示无折痕）
     */
    public static SplitPlan compute(
        boolean dualEnabled,
        String buildEngine,
        Mode preferredMode,
        String focusedEngine,
        float splitRatio,
        boolean splitReversed,
        int totalWidthPx,
        float density,
        int splitterWidthPx,
        int foldLeftPx,
        int foldRightPx
    ) {
        int safeW = Math.max(0, totalWidthPx);
        String focus = normalizeEngine(focusedEngine);
        if (!dualEnabled) {
            String fixed = normalizeEngine(buildEngine);
            return new SplitPlan(soloModeFor(fixed), false, false, fixed, "", safeW, safeW, 0, safeW, 0);
        }
        Mode pref = preferredMode == null ? Mode.SINGLE_AGY : preferredMode;
        if (pref != Mode.SPLIT) {
            String only = pref == Mode.SINGLE_CODEX ? ENGINE_CODEX : ENGINE_AGY;
            return new SplitPlan(pref, false, false, only, "", safeW, safeW, 0, safeW, 0);
        }
        if (!canSplitAtWidth(true, safeW, density)) {
            return new SplitPlan(soloModeFor(focus), false, true, focus, "", safeW, safeW, 0, safeW, 0);
        }

        String leftEng = splitReversed ? ENGINE_CODEX : ENGINE_AGY;
        String rightEng = splitReversed ? ENGINE_AGY : ENGINE_CODEX;
        int spW = Math.max(0, Math.min(splitterWidthPx, safeW / 4));
        int usable = Math.max(0, safeW - spW);

        // 若存在近似居中的竖向折叠折痕，优先沿折痕左右切分（且确保两侧不低于 35% 下限）
        int leftW;
        int splitLeft;
        int splitW = spW;
        boolean useFold = foldLeftPx > 0 && foldRightPx > foldLeftPx && foldRightPx < safeW;
        if (useFold) {
            int fRightW = safeW - foldRightPx;
            int minPane = Math.round(safeW * MIN_SPLIT_RATIO);
            if (foldLeftPx >= minPane && fRightW >= minPane) {
                leftW = foldLeftPx;
                splitLeft = foldLeftPx;
                splitW = Math.max(spW, foldRightPx - foldLeftPx);
                int rightLeft = splitLeft + splitW;
                int rightW = Math.max(0, safeW - rightLeft);
                return new SplitPlan(Mode.SPLIT, true, false, leftEng, rightEng,
                    leftW, splitLeft, splitW, rightLeft, rightW);
            }
        }

        float clamped = clampSplitRatio(splitRatio);
        leftW = Math.round(usable * clamped);
        int minLeft = Math.round(usable * MIN_SPLIT_RATIO);
        int maxLeft = Math.round(usable * MAX_SPLIT_RATIO);
        leftW = Math.max(minLeft, Math.min(maxLeft, leftW));
        splitLeft = leftW;
        int rightLeft = splitLeft + splitW;
        int rightW = Math.max(0, safeW - rightLeft);
        return new SplitPlan(Mode.SPLIT, true, false, leftEng, rightEng,
            leftW, splitLeft, splitW, rightLeft, rightW);
    }

    /** 根据手指在容器中的 X 位置反算新分隔比例（并钳制到 [0.35, 0.65]）。 */
    public static float ratioFromPointerX(float pointerX, int totalWidthPx, int splitterWidthPx) {
        int usable = Math.max(1, totalWidthPx - Math.max(0, splitterWidthPx));
        float raw = (pointerX - Math.max(0, splitterWidthPx) * 0.5f) / usable;
        return clampSplitRatio(raw);
    }

    /**
     * 解析平板外接键盘双引擎快捷键（对应 Android KeyEvent keyCode 常量，零 android.* 依赖）：
     * - Ctrl + 1 (keyCode 8)  -> AGY 独占
     * - Ctrl + 2 (keyCode 9)  -> Codex 独占
     * - Ctrl + 3 (keyCode 10) 或 Ctrl + \ (keyCode 73) -> 切换左右分屏 / 退出分屏
     * - Ctrl + Tab (keyCode 61) -> 分屏时切换焦点栏
     */
    public static ShortcutAction resolveShortcut(
        boolean dualEnabled, boolean ctrlPressed, boolean altPressed, boolean metaPressed, int keyCode
    ) {
        if (!dualEnabled || !ctrlPressed || altPressed || metaPressed) return ShortcutAction.NONE;
        return switch (keyCode) {
            case 8 -> ShortcutAction.SOLO_AGY;           // KeyEvent.KEYCODE_1
            case 9 -> ShortcutAction.SOLO_CODEX;         // KeyEvent.KEYCODE_2
            case 10, 73 -> ShortcutAction.TOGGLE_SPLIT;  // KeyEvent.KEYCODE_3 / KEYCODE_BACKSLASH
            case 61 -> ShortcutAction.FOCUS_OTHER_PANE;  // KeyEvent.KEYCODE_TAB
            default -> ShortcutAction.NONE;
        };
    }
}
