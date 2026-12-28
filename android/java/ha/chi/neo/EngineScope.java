package ha.chi.neo;

import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * 线程级双引擎上下文作用域（纯 JVM，零 Android 依赖）：
 * - 通过 InheritableThreadLocal 在同进程并发双引擎工作台（AGY:9893 与 Codex:9894）之间严格隔离调用链归属；
 * - 共享线程池（如 ParallelNet）应使用 {@link #callExact(String, Supplier)} 透传并还原调用方作用域；
 * - 专属单/多线程池使用 {@link #scopedThreadFactory(String, String, boolean)} 永久锁定工作线程归属。
 */
public final class EngineScope {
    public static final String ENGINE_AGY = "agy";
    public static final String ENGINE_CODEX = "codex";

    private static final InheritableThreadLocal<String> CURRENT = new InheritableThreadLocal<>();

    private EngineScope() {}

    public static String normalize(String engine) {
        return ENGINE_CODEX.equals(engine) ? ENGINE_CODEX : ENGINE_AGY;
    }

    /** 返回当前线程显式绑定的引擎标识，未绑定时返回 null。 */
    public static String current() {
        return CURRENT.get();
    }

    /** 返回当前线程绑定的引擎标识；未绑定时回落 fallback（并规范化为 agy / codex）。 */
    public static String currentOr(String fallback) {
        String cur = CURRENT.get();
        return cur != null ? cur : normalize(fallback);
    }

    /** 显式进入作用域（供构造函数等无法包裹 lambda 的场景配对 try/finally 使用 {@link #exit(String)}）。 */
    public static String enter(String engine) {
        String prev = CURRENT.get();
        CURRENT.set(normalize(engine));
        return prev;
    }

    /** 恢复 {@link #enter(String)} 返回的先前作用域。 */
    public static void exit(String prev) {
        restore(prev);
    }

    public static void run(String engine, Runnable task) {
        if (task == null) return;
        String prev = CURRENT.get();
        CURRENT.set(normalize(engine));
        try {
            task.run();
        } finally {
            restore(prev);
        }
    }

    public static <T> T call(String engine, Supplier<T> task) {
        if (task == null) return null;
        String prev = CURRENT.get();
        CURRENT.set(normalize(engine));
        try {
            return task.get();
        } finally {
            restore(prev);
        }
    }

    /**
     * 按可空快照精确切换并恢复作用域（供共享线程池防止残留上一次任务的引擎归属）。
     * nullableEngine 为 null 时临时清空当前线程作用域，结束时恢复原值。
     */
    public static <T> T callExact(String nullableEngine, Supplier<T> task) {
        if (task == null) return null;
        String prev = CURRENT.get();
        if (nullableEngine == null) CURRENT.remove();
        else CURRENT.set(normalize(nullableEngine));
        try {
            return task.get();
        } finally {
            restore(prev);
        }
    }

    public static void runExact(String nullableEngine, Runnable task) {
        if (task == null) return;
        String prev = CURRENT.get();
        if (nullableEngine == null) CURRENT.remove();
        else CURRENT.set(normalize(nullableEngine));
        try {
            task.run();
        } finally {
            restore(prev);
        }
    }

    public static Runnable wrap(String engine, Runnable task) {
        if (task == null) return null;
        final String eng = normalize(engine);
        return () -> run(eng, task);
    }

    public static Runnable wrapCurrent(Runnable task) {
        if (task == null) return null;
        final String snap = CURRENT.get();
        return () -> runExact(snap, task);
    }

    /** 创建永久绑定到指定引擎的线程工厂（用于专属 ExecutorService，覆盖整个工作线程生命周期）。 */
    public static ThreadFactory scopedThreadFactory(String engine, String threadName, boolean daemon) {
        final String eng = normalize(engine);
        final String base = (threadName == null || threadName.isEmpty()) ? "engine-worker" : threadName;
        final AtomicInteger seq = new AtomicInteger(0);
        return r -> {
            int idx = seq.incrementAndGet();
            String name = idx == 1 ? (base + "-" + eng) : (base + "-" + eng + "-" + idx);
            Thread t = new Thread(() -> run(eng, r), name);
            t.setDaemon(daemon);
            return t;
        };
    }

    private static void restore(String prev) {
        if (prev == null) CURRENT.remove();
        else CURRENT.set(prev);
    }
}
