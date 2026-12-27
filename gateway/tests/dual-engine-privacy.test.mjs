// 双引擎并发隔离（CCAPP_STATE_DIR）与去遥测/去云化静态+运行态回归测试
import { test } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";

const REPO_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../..");
const GW_DIR = path.join(REPO_ROOT, "gateway", "gw");

test("CCAPP_STATE_DIR 将双引擎配置文件与运行状态与共享 home 完全隔离", () => {
  const base = fs.mkdtempSync(path.join(process.env.CCAPP_TMP, "dual-engine-state-"));
  const sharedHome = path.join(base, "home");
  const stateAgy = path.join(base, "state-agy");
  const stateCodex = path.join(base, "state-codex");
  fs.mkdirSync(sharedHome, { recursive: true });
  try {
    const probe = (engine, stateDir) => {
      const env = Object.fromEntries(
        Object.entries(process.env).filter(([k]) => !/^(CCAPP_|APP_ENGINE|CLAUDE_CODE_|ANTHROPIC_)/.test(k)),
      );
      Object.assign(env, {
        CCAPP_TEST: "1",
        CCAPP_HOME: sharedHome,
        HOME: sharedHome,
        CCAPP_STATE_DIR: stateDir,
        CCAPP_WORKSPACE: path.join(base, "ws"),
        CCAPP_RUNTIME: path.join(base, "rt"),
        APP_ENGINE: engine,
        CCAPP_ENGINE: engine,
      });
      const code = `
        import { CFG, PATHS, STATE_DIR } from ${JSON.stringify(path.join(GW_DIR, "config.mjs"))};
        import { SETTINGS, ghProxyEnabled } from ${JSON.stringify(path.join(GW_DIR, "settings-store.mjs"))};
        import { startNotices } from ${JSON.stringify(path.join(GW_DIR, "notices.mjs"))};
        import { startCcVerified } from ${JSON.stringify(path.join(GW_DIR, "ccverified.mjs"))};
        import { ghProxy } from ${JSON.stringify(path.join(GW_DIR, "pget.mjs"))};
        import { usdCny } from ${JSON.stringify(path.join(GW_DIR, "providers.mjs"))};
        console.log(JSON.stringify({
          home: CFG.home,
          stateDir: STATE_DIR,
          settingsPath: PATHS.settings,
          configPath: PATHS.config,
          remoteNotices: SETTINGS.remoteNotices,
          ghProxyFlag: SETTINGS.ghProxy,
          ghProxyEnabled: ghProxyEnabled(),
          ghProxyRewrite: ghProxy("https://github.com/a/b/releases/download/v1/x.tgz", true),
          startNoticesRet: startNotices({ force: true }),
          startVerifiedRet: startCcVerified({ force: true }),
          usdCny: await usdCny(),
        }));
      `;
      const r = spawnSync(process.execPath, ["--input-type=module", "-e", code], {
        env,
        encoding: "utf8",
        timeout: 20000,
      });
      assert.equal(r.status, 0, `${engine} probe failed:\n${r.stderr}\n${r.stdout}`);
      return JSON.parse(r.stdout.trim().split("\n").filter(Boolean).pop());
    };

    const agy = probe("agy", stateAgy);
    const codex = probe("codex", stateCodex);
    assert.equal(agy.home, sharedHome);
    assert.equal(codex.home, sharedHome);
    assert.equal(agy.stateDir, stateAgy);
    assert.equal(codex.stateDir, stateCodex);
    assert.notEqual(agy.settingsPath, codex.settingsPath);
    assert.notEqual(agy.configPath, codex.configPath);
    for (const r of [agy, codex]) {
      assert.equal(r.remoteNotices, false);
      assert.equal(r.ghProxyFlag, false);
      assert.equal(r.ghProxyEnabled, false);
      assert.equal(r.ghProxyRewrite, "");
      assert.equal(r.startNoticesRet, false);
      assert.equal(r.startVerifiedRet, false);
      assert.equal(r.usdCny, null);
    }
  } finally {
    fs.rmSync(base, { recursive: true, force: true });
  }
});

test("静态隐私守卫：零遥测上报代码与零硬编码第三方上报地址", () => {
  assert.equal(fs.existsSync(path.join(REPO_ROOT, "android/java/ha/chi/neo/CodexAnonStats.java")), false);
  assert.equal(fs.existsSync(path.join(REPO_ROOT, "server/codnexture-stats")), false);
  const scanDirs = [
    path.join(REPO_ROOT, "android/java"),
    path.join(REPO_ROOT, "gateway/gw"),
  ];
  const bad = [];
  const walk = (d) => {
    for (const ent of fs.readdirSync(d, { withFileTypes: true })) {
      const full = path.join(d, ent.name);
      if (ent.isDirectory()) walk(full);
      else if (/\.(java|mjs)$/.test(ent.name)) {
        const src = fs.readFileSync(full, "utf8");
        if (/117\.72\.43\.36|CodexAnonStats|codnexture-stats|https:\/\/open\.er-api\.com/.test(src)) {
          bad.push(path.relative(REPO_ROOT, full));
        }
      }
    }
  };
  scanDirs.forEach(walk);
  assert.deepEqual(bad, [], `发现残留遥测或外部汇率硬编码: ${bad.join(", ")}`);
});
