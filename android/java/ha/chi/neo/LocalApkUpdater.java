package ha.chi.neo;

import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import java.io.File;
import org.json.JSONObject;

/**
 * 本地 APK 更新扫描器（零云端请求）：
 * 只扫描 /sdcard/hachineo/updates 与 files/updates 中包名为本应用、
 * 签名证书与当前已装应用一致（支持自签本地维护）且 versionCode 严格更大的 APK。
 */
final class LocalApkUpdater {
    private LocalApkUpdater() {}

    static void checkLocalApp(Updater u) throws Exception {
        synchronized (u) {
            if ("downloading".equals(u.app.state) || "installing".equals(u.app.state)
                || !u.appInstallTaskId.isEmpty() || u.appWaiting
                || ("ready".equals(u.app.state) && u.devkitMoving())) return;
        }
        PackageManager pm = u.ctx.getPackageManager();
        if (pm == null) return;
        PackageInfo me = pm.getPackageInfo(u.ctx.getPackageName(), Apk.SIG_FLAGS);
        String mySigner = Apk.signer(me);
        long myVc = versionCode(me);
        File sharedRoot = Env.sharedDir(!DualEngineState.isDualEnabled() && EngineMeta.currentIsCodex());
        File[] dirs = { new File(sharedRoot, "updates"), new File(u.env.files, "updates") };
        File bestFile = null;
        PackageInfo bestInfo = null;
        long bestVc = myVc;
        for (File dir : dirs) {
            if (dir == null || !dir.isDirectory()) continue;
            File[] fs = dir.listFiles();
            if (fs == null) continue;
            for (File f : fs) {
                if (!f.isFile() || !f.getName().endsWith(".apk")) continue;
                try {
                    PackageInfo a = Apk.archiveInfo(u.ctx, f);
                    if (a == null || !u.ctx.getPackageName().equals(a.packageName)) continue;
                    String sa = Apk.signer(a);
                    if (sa == null || sa.isEmpty() || !sa.equals(mySigner)) continue;
                    long va = versionCode(a);
                    if (va > bestVc) { bestVc = va; bestFile = f; bestInfo = a; }
                } catch (Exception ignored) { /* 跳过无效或异签 APK */ }
            }
        }
        if (bestFile == null || bestInfo == null) {
            synchronized (u) {
                UpdaterCodexHelper.clearDownloadTarget(u.app);
                u.app.latest = u.app.current;
                u.app.set("uptodate", Tr.t("本地更新模式（将新版 APK 放入 /sdcard/hachineo/updates）"));
            }
            return;
        }
        String want = u.wantFlavor();
        String ver = bestInfo.versionName != null && !bestInfo.versionName.isEmpty() ? bestInfo.versionName : String.valueOf(bestVc);
        File stagedDir = new File(u.env.files, "updates");
        stagedDir.mkdirs();
        File staged = new File(stagedDir, "local-" + ver + "-" + want + ".apk");
        if (!bestFile.getCanonicalFile().equals(staged.getCanonicalFile())) {
            java.nio.file.Files.copy(bestFile.toPath(), staged.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        String sha = Installer.sha256(staged);
        long size = staged.length();
        String localUrl = "local://" + bestFile.getName();
        synchronized (u) {
            u.appInstallGen++;
            u.app.file = staged;
            u.app.size = size;
            u.app.sha = sha;
            u.app.url = localUrl;
            u.app.alt = u.app.alt2 = null;
            u.app.latest = ver;
            u.prefs().edit().putString("appStaged", new JSONObject().put("file", staged.getPath())
                .put("size", size).put("sha256", sha).put("url", localUrl)
                .put("latest", ver).put("flavor", want).toString()).apply();
            u.app.set("ready", Tr.f("本地安装包 {0} 已验签就绪", bestFile.getName()));
        }
    }

    static long versionCode(PackageInfo pi) {
        return Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
    }
}
