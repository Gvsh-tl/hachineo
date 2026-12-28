package ha.chi.neo;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 纯 JVM 契约回归：验证 EngineScope 线程级双引擎上下文隔离（嵌套恢复、精确清空、子线程继承与并发共享池透传）。
 */
public final class EngineScopeTest {
    private static int checks;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        checks++;
    }

    public static void main(String[] args) throws Exception {
        testNormalizeAndFallback();
        testNestedRunCallAndEnterExit();
        testExactNullClearsAndRestores();
        testChildThreadInheritanceAndWrap();
        testSharedPoolAndScopedThreadFactory();
        System.out.println("PASS EngineScopeTest (" + checks + " assertions)");
    }

    private static void testNormalizeAndFallback() {
        check("agy".equals(EngineScope.normalize(null)), "null normalizes to agy");
        check("agy".equals(EngineScope.normalize("")), "empty normalizes to agy");
        check("agy".equals(EngineScope.normalize("agy")), "agy normalizes to agy");
        check("codex".equals(EngineScope.normalize("codex")), "codex normalizes to codex");
        check(EngineScope.current() == null, "initial thread scope is null");
        check("codex".equals(EngineScope.currentOr("codex")), "currentOr uses normalized fallback when unset");
        check("agy".equals(EngineScope.currentOr("unknown")), "currentOr normalizes unknown fallback to agy");
    }

    private static void testNestedRunCallAndEnterExit() {
        String out = EngineScope.call("codex", () -> {
            check("codex".equals(EngineScope.current()), "outer call binds codex");
            String inner = EngineScope.call("agy", () -> {
                check("agy".equals(EngineScope.current()), "nested call binds agy");
                return EngineScope.currentOr("codex");
            });
            check("agy".equals(inner), "nested call returns agy");
            check("codex".equals(EngineScope.current()), "outer scope restored to codex after nested call");
            return EngineScope.current();
        });
        check("codex".equals(out), "outer call returns codex");
        check(EngineScope.current() == null, "scope cleaned to null after outer call");

        String prev = EngineScope.enter("codex");
        try {
            check(prev == null && "codex".equals(EngineScope.current()), "enter sets codex from null");
            String innerPrev = EngineScope.enter("agy");
            try {
                check("codex".equals(innerPrev) && "agy".equals(EngineScope.current()), "nested enter sets agy");
            } finally {
                EngineScope.exit(innerPrev);
            }
            check("codex".equals(EngineScope.current()), "exit restores codex");
        } finally {
            EngineScope.exit(prev);
        }
        check(EngineScope.current() == null, "outer exit restores null");

        // 异常路径也必须恢复作用域，避免线程池串味
        try {
            EngineScope.run("codex", () -> { throw new IllegalStateException("boom"); });
            check(false, "expected exception");
        } catch (IllegalStateException expected) {
            check(EngineScope.current() == null, "exception still restores scope to null");
        }
    }

    private static void testExactNullClearsAndRestores() {
        EngineScope.run("codex", () -> {
            String insideNull = EngineScope.callExact(null, () -> {
                check(EngineScope.current() == null, "callExact(null) clears inherited scope");
                return EngineScope.currentOr("agy");
            });
            check("agy".equals(insideNull), "cleared scope falls back to provided default");
            check("codex".equals(EngineScope.current()), "callExact(null) restores outer codex");

            EngineScope.runExact("agy", () -> check("agy".equals(EngineScope.current()), "runExact binds agy"));
            check("codex".equals(EngineScope.current()), "runExact restores codex");
        });
        check(EngineScope.current() == null, "root scope stays null");
    }

    private static void testChildThreadInheritanceAndWrap() throws Exception {
        AtomicReference<String> childSaw = new AtomicReference<>();
        EngineScope.run("codex", () -> {
            Thread child = new Thread(() -> childSaw.set(EngineScope.current()));
            child.start();
            try { child.join(2000L); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        check("codex".equals(childSaw.get()), "InheritableThreadLocal propagates codex to child thread");

        AtomicReference<String> wrappedSaw = new AtomicReference<>();
        Runnable captured = EngineScope.call("codex", () -> EngineScope.wrapCurrent(() -> wrappedSaw.set(EngineScope.current())));
        EngineScope.run("agy", captured);
        check("codex".equals(wrappedSaw.get()), "wrapCurrent preserves captured codex even when invoked inside agy");
        check(EngineScope.current() == null, "scope clean after wrapCurrent");
    }

    private static void testSharedPoolAndScopedThreadFactory() throws Exception {
        // 共享线程池并发交替运行 AGY 与 Codex 任务，验证 callExact 零串味
        ExecutorService shared = Executors.newFixedThreadPool(2);
        try {
            List<Callable<Boolean>> tasks = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                final String expected = (i % 2 == 0) ? "agy" : "codex";
                tasks.add(() -> EngineScope.callExact(expected, () -> {
                    String first = EngineScope.current();
                    Thread.yield();
                    String second = EngineScope.current();
                    return expected.equals(first) && expected.equals(second);
                }));
            }
            for (Future<Boolean> f : shared.invokeAll(tasks)) {
                check(Boolean.TRUE.equals(f.get()), "shared pool task kept exact engine scope without leak");
            }
        } finally {
            shared.shutdownNow();
        }

        // 专属 scopedThreadFactory 永久绑定线程归属与命名后缀
        ExecutorService codexPool = Executors.newSingleThreadExecutor(
            EngineScope.scopedThreadFactory("codex", "dual-worker", true));
        try {
            String[] info = codexPool.submit(() -> new String[] {
                EngineScope.current(),
                Thread.currentThread().getName(),
                String.valueOf(Thread.currentThread().isDaemon())
            }).get();
            check("codex".equals(info[0]), "scopedThreadFactory binds worker permanently to codex");
            check("dual-worker-codex".equals(info[1]), "scopedThreadFactory appends -codex thread name suffix");
            check("true".equals(info[2]), "scopedThreadFactory respects daemon=true");
        } finally {
            codexPool.shutdownNow();
        }
    }
}
