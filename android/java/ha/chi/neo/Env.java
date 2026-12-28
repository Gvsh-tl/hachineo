package ha.chi.neo;

import android.content.Context;
import java.io.File;
import java.util.Map;

/** 目录布局与子进程环境。前缀固定为 /data/data/ha.chi.neo/files/usr —— devkit 按它等长改写过。 */
final class Env {
    /** 界面和 App 访问网关用的地址。不用 127.0.0.1：Cookie 不按端口隔离，种在 127.0.0.1 上会被同机别的应用
     *  在任意端口收走（GHSA-hwmm 第 1 项）。网关两个地址都听，终端里的工具照旧走 127.0.0.1 + 令牌头。见 gateway/gw/access.mjs 的 UI_HOST。
     *  个别设备上 127.0.0.2 根本连不通（11-14 一加 PGP110 / Android 17：发往它的 SYN 被静默丢掉，只剩 127.0.0.1 能通）：
     *  核不了身份 → 每 40 秒杀一次网关 → 界面永远「等待网关」。类加载时自连探测一次（checkHost），不通就回退 127.0.0.1；
     *  代价是回退设备上会话 Cookie 落在 127.0.0.1，内置浏览器访问本机 127.0.0.1 别的端口时会带上它（11-14 交接 2.6 明示的安全代价） */
    static volatile String HOST = HostProbe.detect();

    /** 独立嵌套类探测 127.0.0.2：
     *  1) 放后台线程执行，避免 Env 在主线程 <clinit> 时同步 Socket.connect 触发 NetworkOnMainThreadException 静默降级为 127.0.0.1；
     *  2) 放在独立类里且不引用 Env，避免后台线程在 Env.<clinit> 持有类初始化锁期间回调 Env 静态方法/lambda 造成类加载死锁。 */
    static final class HostProbe {
        static boolean probe(String host, int timeoutMs) throws java.io.IOException {
            try (java.net.ServerSocket ss = new java.net.ServerSocket()) {
                ss.setReuseAddress(false);
                ss.bind(new java.net.InetSocketAddress(host, 0));
                try (java.net.Socket s = new java.net.Socket(java.net.Proxy.NO_PROXY)) {
                    s.connect(new java.net.InetSocketAddress(host, ss.getLocalPort()), timeoutMs);
                    return true;
                }
            }
        }

        static String detect() {
            final boolean[] ok = { false };
            final Exception[] err = { null };
            Thread t = new Thread(() -> {
                try { ok[0] = probe("127.0.0.2", 300); }
                catch (Exception e) { err[0] = e; }
            }, "env-host-check");
            t.setDaemon(true);
            t.start();
            try { t.join(450); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            if (ok[0]) return "127.0.0.2";
            try {
                android.util.Log.w(EngineMeta.currentAppLabel(), "127.0.0.2 在本机连不通，界面地址回退 127.0.0.1："
                    + (err[0] != null ? err[0] : "probe timeout"));
            } catch (RuntimeException ignored) {}
            return "127.0.0.1";
        }
    }

    static boolean probeLoopback(String host, int timeoutMs) throws java.io.IOException { return HostProbe.probe(host, timeoutMs); }

    /** 双引擎独立网关通道：AGY (9893) 与 Codex (9894) 各自维护独立 token/spawnKey/proof 状态，互不串扰 */
    private static final GatewayChannel AGY_CH = new GatewayChannel(
        DualEngineState.ENGINE_AGY, AppConfig.PORT,
        new File("/data/data/" + AppConfig.APP_PKG + "/files/home/.gateway-token"));
    private static final GatewayChannel CODEX_CH = new GatewayChannel(
        DualEngineState.ENGINE_CODEX, AppConfig.CODEX_PORT,
        new File("/data/data/" + AppConfig.APP_PKG + "/files/home/.gateway-token-codex"));

    /** 兼容历史直接读写 Env.spawnKey 的单测与调用方（同步到 AGY 通道） */
    static volatile String spawnKey = "";

    static String currentEngine() {
        if (!DualEngineState.isDualEnabled()) return AppConfig.APP_ENGINE;
        return EngineScope.currentOr(DualEngineState.activeEngine());
    }

    static GatewayChannel channelFor(String engine) {
        return DualEngineState.isDualEnabled() && DualEngineState.ENGINE_CODEX.equals(engine) ? CODEX_CH : AGY_CH;
    }

    static GatewayChannel activeChannel() {
        return channelFor(currentEngine());
    }

    static void setSpawnKey(String engine, String key) {
        String v = key == null ? "" : key;
        GatewayChannel ch = channelFor(engine);
        ch.setSpawnKey(v);
        if (ch == AGY_CH) spawnKey = v;
    }

    static int port() { return activeChannel().port; }
    static int port(String engine) { return channelFor(engine).port; }
    static String host() { return HOST; }
    static String spawnKey() { return spawnKey(currentEngine()); }
    static String spawnKey(String engine) {
        GatewayChannel ch = channelFor(engine);
        String k = ch.spawnKey();
        if (k.isEmpty() && ch == AGY_CH && spawnKey != null && !spawnKey.isEmpty()) return spawnKey;
        return k;
    }

    static String key() { return key(currentEngine()); }
    static String key(String engine) {
        GatewayChannel ch = channelFor(engine);
        if (ch == AGY_CH && ch.spawnKey().isEmpty() && spawnKey != null && !spawnKey.isEmpty()) ch.setSpawnKey(spawnKey);
        return ch.key();
    }

    static String token() { return activeChannel().token(); }
    static String token(String engine) { return channelFor(engine).token(); }

    static java.net.HttpURLConnection gateway(String path) throws java.io.IOException { return gateway("GET", path, null); }
    static java.net.HttpURLConnection gateway(String method, String path, byte[] body) throws java.io.IOException {
        return gateway(method, path, body, currentEngine());
    }
    static java.net.HttpURLConnection gateway(String method, String path, byte[] body, String engine) throws java.io.IOException {
        GatewayChannel ch = channelFor(engine);
        if (ch == AGY_CH && ch.spawnKey().isEmpty() && spawnKey != null && !spawnKey.isEmpty()) ch.setSpawnKey(spawnKey);
        return ch.gateway(method, path, body);
    }
    static java.net.HttpURLConnection gatewayWithBodySha(String method, String path, String bodySha256Hex) throws java.io.IOException {
        return gatewayWithBodySha(method, path, bodySha256Hex, currentEngine());
    }
    static java.net.HttpURLConnection gatewayWithBodySha(String method, String path, String bodySha256Hex, String engine) throws java.io.IOException {
        GatewayChannel ch = channelFor(engine);
        if (ch == AGY_CH && ch.spawnKey().isEmpty() && spawnKey != null && !spawnKey.isEmpty()) ch.setSpawnKey(spawnKey);
        return ch.gatewayWithBodySha(method, path, bodySha256Hex);
    }

    /** 网关换了一个（启动号变了）时回调，参数是这次的 Cookie 值；MainActivity 拿去种进 WebView */
    static volatile java.util.function.Consumer<String> onBoot;
    /** 双引擎按引擎分发的启动号变更回调：(engine, cookieVal) */
    static volatile java.util.function.BiConsumer<String, String> onEngineBoot;

    /** 当前已核身份网关对应的 Cookie 值（未核过时为空串） */
    static String currentCookie() { return activeChannel().currentCookie(); }
    static String currentCookie(String engine) { return channelFor(engine).currentCookie(); }

    /** 忘掉上次核到的启动号：下一次核身份一定回调 onBoot，同时使已核验的宿主凭据失效 */
    static void resetBoot() { activeChannel().resetBoot(); }

    /** 网关作证应答的签名（gateway/gw/access.mjs witnessMac）：按启动随机数派生的钥匙、核到的启动号、监听地址 */
    static boolean witnessOk(String n, int anc, int top, String tok, String mac) {
        return activeChannel().witnessOk(n, anc, top, tok, mac);
    }

    static boolean proveGateway() { return proveGateway(false); }
    static boolean proveGateway(boolean force) { return proveGateway(currentEngine(), force); }
    static boolean proveGateway(String engine, boolean force) {
        GatewayChannel ch = channelFor(engine);
        if (ch == AGY_CH && ch.spawnKey().isEmpty() && spawnKey != null && !spawnKey.isEmpty()) ch.setSpawnKey(spawnKey);
        return ch.proveGateway(force);
    }

    static boolean proofCacheFresh(boolean force, String boot, long provedAt, long now) {
        return !force && boot != null && !boot.isEmpty() && provedAt > 0 && now >= provedAt && now - provedAt < 3000;
    }

    /** 独立隔离 onBoot 回调异常：写 WebView Cookie 失败绝不能打翻已通过的网关身份证明 */
    static void invokeOnBoot(java.util.function.Consumer<String> cb, String cookieVal) {
        if (cb == null || cookieVal == null) return;
        try { cb.accept(cookieVal); }
        catch (Throwable ce) {
            try { android.util.Log.e(EngineMeta.currentAppLabel(), "onBoot 写 Cookie 异常（不阻塞证明）", ce); }
            catch (Throwable ignored) {}
        }
    }

    static void invokeOnEngineBoot(java.util.function.BiConsumer<String, String> cb, String engine, String cookieVal) {
        if (cb == null || cookieVal == null) return;
        try { cb.accept(engine, cookieVal); }
        catch (Throwable ce) {
            try { android.util.Log.e(EngineMeta.currentAppLabel(), "onEngineBoot 回调异常（不阻塞证明）", ce); }
            catch (Throwable ignored) {}
        }
    }

    static android.webkit.WebResourceResponse fetchStatic(String pq) {
        return fetchStatic(pq, currentEngine());
    }
    static android.webkit.WebResourceResponse fetchStatic(String pq, String engine) {
        GatewayChannel ch = channelFor(engine);
        if (ch == AGY_CH && ch.spawnKey().isEmpty() && spawnKey != null && !spawnKey.isEmpty()) ch.setSpawnKey(spawnKey);
        return ch.fetchStatic(pq);
    }

    static boolean portBusy() { return activeChannel().portBusy(); }

    final File files, usr, home, app, log;
    /** 「经加载器」执行方式：数据目录里的程序一律经 /system/bin/linker64（bionic）或 APK 里的 glibc ld.so 起 */
    final boolean loader;
    /** APK 原生库目录（libldlinux.so 在这里；targetSdk 36 只能 exec 这里的文件） */
    final String nativeLib;
    final String pkg;
    final String appVersion;
    final int targetSdk;
    static final String LINKER = "/system/bin/linker64";

    Env(Context c) {
        files = c.getFilesDir();
        nativeLib = c.getApplicationInfo().nativeLibraryDir;
        pkg = c.getPackageName();
        String ver = "";
        try { ver = c.getPackageManager().getPackageInfo(pkg, 0).versionName; } catch (Exception ignore) {}
        appVersion = ver == null ? "" : ver;
        targetSdk = c.getApplicationInfo().targetSdkVersion;
        usr = new File(files, "usr");
        home = new File(files, "home");
        app = new File(files, "app");
        log = new File(home, "gateway.log");
        AGY_CH.setTokenFile(new File(home, ".gateway-token"));
        CODEX_CH.setTokenFile(new File(home, ".gateway-token-codex"));
        loader = useLoader(c) && (mustLoader(c) || ldsoMatches());   // 放最后：ldsoMatches 要用到 usr
    }

    /**
     * 执行方式。Android 10+ (API 29) 才支持 linker64 直跑；files/.exec-mode 写 direct / loader，targetSdk ≥ 29 时只能经加载器。改了要重启网关才生效
     */
    static boolean canLoader() { return canLoader(android.os.Build.VERSION.SDK_INT); }
    static boolean canLoader(int sdkInt) { return sdkInt >= 29; }
    static boolean mustLoader(Context c) { return mustLoader(android.os.Build.VERSION.SDK_INT, c.getApplicationInfo().targetSdkVersion); }
    static boolean mustLoader(int sdkInt, int targetSdk) { return canLoader(sdkInt) && targetSdk >= 29; }
    static String execPref(Context c) {
        try { return new String(java.nio.file.Files.readAllBytes(new File(c.getFilesDir(), ".exec-mode").toPath()), "UTF-8").trim(); }
        catch (Exception e) { return ""; }
    }
    static boolean useLoader(Context c) { return useLoader(android.os.Build.VERSION.SDK_INT, c.getApplicationInfo().targetSdkVersion, execPref(c)); }
    static boolean useLoader(int sdkInt, int targetSdk, String pref) { return canLoader(sdkInt) && (mustLoader(sdkInt, targetSdk) || "loader".equals(pref)); }

    /**
     * APK 里的 ld.so 和工具包里现装的是不是同一份。glibc 要求 ld.so 与 libc.so.6 出自同一次构建：
     * APK 先升级、工具包还没跟上时两者会不一致 —— 28 包此时退回直接执行；36 包没得退，网关日志里会报（见 server.mjs 启动自检）
     */
    boolean ldsoMatches() {
        try {
            byte[] a = java.nio.file.Files.readAllBytes(new File(nativeLib, "libldlinux.so").toPath());
            byte[] b = java.nio.file.Files.readAllBytes(new File(usr, "glibc/lib/ld-linux-aarch64.so.1").toPath());
            return java.util.Arrays.equals(a, b);
        } catch (Exception e) { return false; }
    }

    /** 拼要起的命令：经加载器时，数据目录里的 ELF 程序前面加上 linker64 */
    java.util.List<String> cmd(String... argv) {
        java.util.List<String> l = new java.util.ArrayList<>(java.util.Arrays.asList(argv));
        if (loader && isElf(l.get(0)) && !l.get(0).startsWith("/system/")) l.add(0, LINKER);
        return l;
    }

    /** 拼装命令并应用环境：若 cmd() 在前面插入了 linker64，自动写入 TERMUX_EXEC__PROC_SELF_EXE 指向真实 ELF（A-09） */
    ProcessBuilder proc(String... argv) {
        java.util.List<String> c = cmd(argv);
        ProcessBuilder pb = new ProcessBuilder(c);
        apply(pb.environment(), c);
        return pb;
    }

    void apply(Map<String, String> e, java.util.List<String> cmd) {
        apply(e);
        if (loader && cmd != null && cmd.size() >= 2 && LINKER.equals(cmd.get(0))) e.put("TERMUX_EXEC__PROC_SELF_EXE", cmd.get(1));
    }

    private static boolean isElf(String p) {
        try (java.io.FileInputStream in = new java.io.FileInputStream(p)) {
            byte[] h = new byte[4];
            return in.read(h) == 4 && h[0] == 0x7f && h[1] == 'E' && h[2] == 'L' && h[3] == 'F';
        } catch (Exception e) { return false; }
    }

    File bin(String name) { return new File(usr, "bin/" + name); }

    /** APK 原生库目录里的文件（/data/app/…/lib/arm64，安装时系统解出来，应用 uid 只读） */
    String nlib(String name) { return new File(nativeLib, name).getPath(); }

    // 经加载器时程序不会被直接执行，只看文件在不在（canExecute 走 access(X_OK)，不该拿它判断能不能跑）
    boolean devkitReady() { return new File(usr, ".devkit-ok").isFile() && (loader ? bin("node").isFile() : bin("node").canExecute()); }

    /** 已装工具包的来历（Installer 写的 JSON：base、sha256）。早期版本里只有一行 "ok" → 空对象 */
    org.json.JSONObject devkitInfo() {
        try { return new org.json.JSONObject(new String(java.nio.file.Files.readAllBytes(new File(usr, ".devkit-ok").toPath()), "UTF-8")); }
        catch (Exception e) { return new org.json.JSONObject(); }
    }

    /** Antigravity CLI：install-agy.sh 装好后写下的版本指针 */
    File claude() { return new File(home, ".local/share/hachineo/agy/current/agy"); }
    boolean claudeReady() { return loader ? claude().isFile() : claude().canExecute(); }

    /** Codex CLI 就绪检查（与 CodexFirstRunHelper.isCodexReady 保持一致）。 */
    static boolean isCodexReadyAt(File homeDir, boolean loaderMode) { return CodexFirstRunHelper.validateInstalledCodex(homeDir, loaderMode) == null; }
    public boolean codexReady() { return CodexFirstRunHelper.isCodexReady(this); }

    static File cliOffFlag(File filesDir, boolean codex) { return new File(filesDir, codex ? ".codex-uninstalled" : ".agy-uninstalled"); }
    static boolean isCliOff(File filesDir, boolean codex) { return cliOffFlag(filesDir, codex).isFile() || (codex && new File(filesDir, ".agy-uninstalled").isFile()); }

    /** 用户在设置里卸了 CLI：有这个标记就别自动装回去（启动、换渠道都不装），等用户点「安装…」自己选版本 */
    File claudeOffFlag() { return cliOffFlag(files, EngineMeta.currentIsCodex()); }
    boolean claudeOff() { return isCliOff(files, EngineMeta.currentIsCodex()); }

    /**
     * 工作区放在私有目录。/sdcard 是 FUSE：不能执行程序、不能建符号链接、git 嫌属主不对、
     * npm install 建不了 .bin —— 实测在那里几乎干不了开发。私有目录里这些都正常，界面的文件浏览器也看得到。
     */
    File workspace() { File p = new File(home, "workspace"); p.mkdirs(); return p; }
    static File sharedDir(boolean codex) { return new File(codex ? "/sdcard/codnexture" : "/sdcard/hachineo"); }
    /** 任意引擎有正在运行的会话即视为活跃（避免后台切换引擎时误停服务或重启网关） */
    boolean hasActiveRun() {
        if (new File(home, ".run-active").exists()) return true;
        return DualEngineState.isDualEnabled()
            && new File(DualEngineState.stateDirFor(home, DualEngineState.ENGINE_CODEX), ".run-active").exists();
    }

    /** 与别的应用交换文件的地方（交付的 APK、截图之类）。双引擎模式统一共享 /sdcard/hachineo */
    File shared() {
        File w = sharedDir(!DualEngineState.isDualEnabled() && EngineMeta.currentIsCodex());
        return (w.isDirectory() || w.mkdirs()) && w.canWrite() ? w : null;
    }

    /** 按引擎门控 AGY 专属宿主环境变量：Codex 引擎不注入且清除继承的 CCAPP_AGY / AGY_CLI_DISABLE_AUTO_UPDATE。 */
    static void applyEngineAgyEnv(Map<String, String> e, File agyBin, boolean isCodex) {
        if (isCodex) { e.remove("CCAPP_AGY"); e.remove("AGY_CLI_DISABLE_AUTO_UPDATE"); return; }
        if (agyBin != null) e.put("CCAPP_AGY", agyBin.getPath());
        e.put("AGY_CLI_DISABLE_AUTO_UPDATE", "true"); // agy auto_updater 严格比对 "true"
    }

    /** 显式补齐 libtermux-exec 所需的双别名数据目录（/data/user/0/<pkg> 与 /data/data/<pkg>），避免 flavor=36 判为非应用目录报 EACCES。 */
    static void applyTermuxDataDirs(Map<String, String> e, File filesDir, String pkgName) {
        DevkitCrossPkgEnv.applyTermuxDataDirs(e, filesDir, pkgName);
    }

    /** 按指定引擎（"agy" | "codex"）写入隔离的网关进程环境（共用 $PREFIX 与 workspace，隔离状态目录/端口/令牌/日志） */
    void applyForEngine(Map<String, String> e, String engine) {
        apply(e);
        boolean isCodex = DualEngineState.ENGINE_CODEX.equals(engine);
        String eng = isCodex ? DualEngineState.ENGINE_CODEX : DualEngineState.ENGINE_AGY;
        File stateDir = DualEngineState.stateDirFor(home, eng);
        stateDir.mkdirs();
        e.put("CCAPP_ENGINE", eng);
        e.put("APP_ENGINE", eng);
        if (DualEngineState.isDualEnabled()) e.put("CCAPP_DUAL_ENGINE", "1");
        else e.remove("CCAPP_DUAL_ENGINE");
        e.put("CCAPP_PORT", String.valueOf(DualEngineState.portFor(eng)));
        e.put("CCAPP_STATE_DIR", stateDir.getPath());
        e.put("CCAPP_PEER_CONFIG", new File(stateDir, "ccapp-peer-bridge.json").getPath());
        e.put("CCAPP_PEER_SESSIONS_FILE", new File(stateDir, "ccapp-peer-sessions.json").getPath());
        e.put("CCAPP_TOKEN_FILE", DualEngineState.tokenFileFor(home, eng).getPath());
        e.put("CCAPP_LOG", DualEngineState.logFileFor(home, eng).getPath());
        applyEngineAgyEnv(e, claude(), isCodex);
    }

    void apply(Map<String, String> e) {
        e.remove("LD_LIBRARY_PATH");
        e.remove("LD_PRELOAD");
        e.remove("CCAPP_TEST");
        e.remove("CCAPP_WITH_DEV_BRIDGE");
        e.put("PREFIX", usr.getPath());
        DevkitCrossPkgEnv.apply(e, usr, AppConfig.APP_PKG, AppConfig.MAIN_PKG);
        applyTermuxDataDirs(e, files, pkg);
        e.put("HOME", home.getPath());
        e.put("TMPDIR", new File(usr, "tmp").getPath());
        // app/pre 在最前：pkg / apt（压过工具包里同名的旧说明替身）和 adb（服务改开私有套接字，见 pre/adb）
        e.put("PATH", new File(app, "pre").getPath() + ":" + usr.getPath() + "/bin:" + new File(app, "bin").getPath() + ":/system/bin:/system/xbin");
        e.put("LANG", "en_US.UTF-8");
        e.put("TERM", "xterm-256color");
        // typst 自带的只有拉丁字体，不给它路径中文就渲染成空白方框；安卓的字体都在 /system/fonts
        e.put("TYPST_FONT_PATHS", "/system/fonts");
        // Go 经 linker64 启动时 /proc/self/exe 指向 linker；装了官方 Go 模块才补 GOROOT，避免影响用户自备工具链。
        File goRoot = new File(usr, "lib/go");
        if (new File(goRoot, "bin/go").isFile()) e.put("GOROOT", goRoot.getPath());
        // targetSdk 36 下 PATH 首位是 loader-bin（软链到 /data/app/.../libccrun.so），预设真实 JAVA_HOME 防脚本 realpath(which java) 跑偏。
        String curJh = e.get("JAVA_HOME"), jh = (curJh == null || curJh.isEmpty() || !isValidJavaHome(new File(curJh))) ? detectJavaHome(usr) : null;
        if (jh != null) e.put("JAVA_HOME", jh);
        e.put("SHELL", bin("bash").getPath());
        // 网关（server.mjs）认的变量
        e.put("CCAPP_PREFIX", usr.getPath());
        e.put("CCAPP_HOME", home.getPath());
        e.put("CCAPP_RUNTIME", files.getPath());
        // 整个应用数据目录（shared_prefs、app_webview… 都在里面）：网关据此把它整个当私有目录（gw/pathguard.mjs，0.6.9 审计 P0-1）
        e.put("CCAPP_DATA_DIR", files.getParent());
        e.put("CCAPP_WORKSPACE", workspace().getPath());
        File sh = shared();
        if (sh != null) e.put("CCAPP_SHARED", sh.getPath());
        e.put("CCAPP_PORT", String.valueOf(port()));
        e.put("CCAPP_TOKEN_FILE", new File(home, ".gateway-token").getPath());
        e.put("CCAPP_SHELL", bin("bash").getPath());
        e.put("CCAPP_LOADER", new File(usr, "glibc/lib/ld-linux-aarch64.so.1").getPath());
        e.put("CCAPP_GLIBC_LIB", new File(usr, "glibc/lib").getPath());
        applyEngineAgyEnv(e, claude(), EngineMeta.currentIsCodex());
        // 设备上只有 agy、没有独立的 Claude Code 二进制：不要把 agy 路径再写进 CCAPP_CLAUDE。
        // config.mjs 里“claude 存在”会被当成“不是纯 agy 模式”（isAgyOnlyMode），
        // 导致 Claude-only 厂商照常展示、非 ACP 分支拿 glibc 加载器去跑 bionic 的 agy（A7）。
        e.put("CCAPP_APP_NAME", AppConfig.APP_LABEL);
        e.put("CCAPP_ENGINE", AppConfig.APP_ENGINE);
        CodexFirstRunHelper.applyCodexEnv(home, e);
        // 应用自己的原生小库、小程序都在 APK 原生库目录里（应用 uid 改不了，安全 4 第 1 层；build.sh 打包时改名 libcc*.so）
        e.put("CCAPP_ENOSYS_RUN", nlib("libccenosysrun.so"));
        e.put("CCAPP_PTYHOST", nlib("libccptyhost.so"));
        e.put("CCAPP_LOADER_RUN", nlib("libccrun.so"));
        e.put("CCAPP_STATIC_RUN", nlib("libccstaticrun.so"));
        e.put("CCAPP_7ZZ", nlib("libcc7zz.so"));          // 随包的 7-Zip（文件管理器的压缩包、终端里的 7z / 7zz），见 third_party/7zip
        // glibc 程序（claude）--preload 的完整列表：再加 libccnodump.so —— 带 CCAPP_NODUMP=1 起的（网关起的发行版 claude）设不可转储，
        // 别的进程不认这个变量、什么也不做（安全 4 第 3 层，android/native/nodump.c）。经加载器时 applyLoader 再插一个 exec-shim
        e.put("CCAPP_GLIBC_PRELOAD", nlib("libccenosys.so") + ":" + nlib("libccnodump.so"));
        e.put("CCAPP_LOG", log.getPath());
        e.put("CCAPP_LEDGER", Ledger.file(this).getPath());   // 修复账本：网关记安全模式、界面能翻
        e.put("CCAPP_SEED", new File(home, "seed.json").getPath());
        e.put("CCAPP_BIN", new File(app, "bin").getPath());
        e.put("CCAPP_PRIV_SOCK", new File(files, ".priv.sock").getPath());   // priv 中转（见 Priv.java）   // 应用自带的小工具（priv）
        if (!appVersion.isEmpty()) e.put("CCAPP_APP_VERSION", appVersion);
        e.put("CCAPP_TARGET_SDK", String.valueOf(targetSdk));
        e.put("CCAPP_EXEC", loader ? "loader" : "direct");
        e.put("CCAPP_NATIVE_LIB", nativeLib);
        e.put("CCAPP_BUILTIN_ISLAND", "1");
        if (loader) applyLoader(e);
    }

    /**
     * 「经加载器」的环境（与直接执行的差别全在这里）：
     *  - bionic：LD_PRELOAD 挂 termux-exec 的 linker 版，exec 数据目录里的程序时自动改成 linker64 起；强制模式，28 包上也照样走（便于验证）
     *  - glibc：claude 经 APK 里的 libldlinux.so 起，--preload 再加 exec-shim.so，Bun 拉子进程时同样改写（见 native/exec-shim.c）
     *  - node：经 linker64 起时 process.execPath 是 linker64，execpath.cjs 改回真实路径
     * glibc 进程不能继承 LD_PRELOAD（bionic 库，ld.so 直接报 invalid ELF header）：网关拉 claude 前会摘掉
     */
    private void applyLoader(Map<String, String> e) {
        String ld = new File(nativeLib, "libldlinux.so").getPath();
        // bionic 进程：先过 exec-shim-bionic（glibc 程序 / glibc ld.so 改走 APK 里的 ld.so），其余交给 termux-exec 的 linker 版
        File txLib = new File(usr, "lib/libtermux-exec-linker-ld-preload.so");
        if (!txLib.isFile()) txLib = new File(files, "gw/libtermux-exec-linker-ld-preload.so");
        String tx = txLib.isFile() ? nlib("libccexecshimb.so") + ":" + txLib.getPath() : nlib("libccexecshimb.so");
        e.put("CCAPP_LD", ld);
        e.put("CCAPP_LOADER", ld);
        e.put("CCAPP_GLIBC_PRELOAD", nlib("libccenosys.so") + ":" + nlib("libccexecshim.so") + ":" + nlib("libccnodump.so"));
        e.put("CCAPP_BIONIC_PRELOAD", tx);
        e.put("LD_PRELOAD", tx);
        applyTermuxDataDirs(e, files, pkg);
        e.put("TERMUX_EXEC__SYSTEM_LINKER_EXEC__MODE", "force");
        // termux-exec 的 linker 模式会先读 ANDROID__BUILD_VERSION_SDK，未设置时才回退调 __system_property_get；
        // 但 android-tools（adb / fastboot）主程序自身导出了弱符号 __system_property_get（空内存 map 假实现）
        // 并遮蔽 libc.so，导致回退拿到 -1、system_linker_exec_enabled 退化为 0，在 targetSdk 36 W^X 下
        // adb fork-server 裸调 execve 报 Permission denied。显式传入本机 SDK 版本即可绕开符号遮蔽。
        if (android.os.Build.VERSION.SDK_INT > 0) e.put("ANDROID__BUILD_VERSION_SDK", String.valueOf(android.os.Build.VERSION.SDK_INT));
        e.put("CCAPP_LOADER_BIN", new File(files, "loader-bin").getPath());
        e.put("NODE_OPTIONS", "--require=" + new File(app, "lib/execpath.cjs").getPath());
    }

    static boolean isValidJavaHome(File dir) {
        if (dir == null || !new File(dir, "bin/java").isFile()) return false;
        String p = dir.getPath();
        if (p.equals("/data/app") || p.startsWith("/data/app/") || p.endsWith("/loader-bin") || p.contains("/loader-bin/")) return false;
        try {
            String cp = dir.getCanonicalPath();
            return !cp.equals("/data/app") && !cp.startsWith("/data/app/") && !cp.endsWith("/loader-bin") && !cp.contains("/loader-bin/");
        } catch (java.io.IOException ignored) { return true; /* 规范化失败按原始路径判断 */ }
    }

    static String detectJavaHome(File usrDir) {
        if (usrDir == null) return null;
        File binJava = new File(usrDir, "bin/java");
        if (binJava.isFile()) {
            try {
                File real = binJava.getCanonicalFile(), bin = real.getParentFile(), home = bin != null ? bin.getParentFile() : null;
                if (home != null && !home.equals(usrDir.getCanonicalFile()) && isValidJavaHome(home)) return home.getPath();
            } catch (java.io.IOException ignored) { /* 规范化失败回落扫描 lib/jvm */ }
        }
        File[] kids = new File(usrDir, "lib/jvm").listFiles();
        if (kids != null) {
            java.util.Arrays.sort(kids, (a, b) -> {
                boolean a21 = a.getName().contains("java-21"), b21 = b.getName().contains("java-21");
                return a21 != b21 ? (a21 ? -1 : 1) : b.getName().compareTo(a.getName());
            });
            for (File d : kids) if (isValidJavaHome(d)) return d.getPath();
        }
        return null;
    }
}
