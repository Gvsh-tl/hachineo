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

test("双引擎并发隔离（Phase 0 审计修复）：userconf / peer-bridge / leftover / hasAnyPriorRunProc 互不串扰", () => {
  const base = fs.mkdtempSync(path.join(process.env.CCAPP_TMP, "dual-engine-audit-p0-"));
  const sharedHome = path.join(base, "home");
  const stateCodex = path.join(sharedHome, ".codex-gw-state");
  fs.mkdirSync(path.join(sharedHome, ".claude"), { recursive: true });
  fs.mkdirSync(path.join(sharedHome, ".codex"), { recursive: true });
  fs.mkdirSync(stateCodex, { recursive: true });
  fs.writeFileSync(path.join(sharedHome, ".claude", "CLAUDE.md"), "# agy\n");
  fs.writeFileSync(path.join(sharedHome, ".codex", "config.toml"), "model = \"deepseek-chat\"\n");

  const runProbe = (engine, stateDir, port, body) => {
    const env = Object.fromEntries(
      Object.entries(process.env).filter(([k]) => !/^(CCAPP_|APP_ENGINE|CLAUDE_CODE_|ANTHROPIC_)/.test(k)),
    );
    Object.assign(env, {
      CCAPP_TEST: "1",
      CCAPP_DUAL_ENGINE: "1",
      CCAPP_HOME: sharedHome,
      HOME: sharedHome,
      CCAPP_STATE_DIR: stateDir,
      CCAPP_WORKSPACE: path.join(base, "ws"),
      CCAPP_RUNTIME: path.join(base, "rt"),
      CCAPP_PORT: String(port),
      APP_ENGINE: engine,
      CCAPP_ENGINE: engine,
    });
    const r = spawnSync(process.execPath, ["--input-type=module", "-e", body], {
      env,
      encoding: "utf8",
      timeout: 20000,
    });
    assert.equal(r.status, 0, `${engine} probe failed:\n${r.stderr}\n${r.stdout}`);
    return JSON.parse(r.stdout.trim().split("\n").filter(Boolean).pop());
  };

  try {
    // 1) userconf：AGY 仅扫 .claude/.gemini，Codex 仅扫 .codex/.agents/.codnexture，基线各自落盘
    const ucScript = `
      import { ucPending, ucKeep } from ${JSON.stringify(path.join(GW_DIR, "userconf.mjs"))};
      const p1 = ucPending();
      if (p1?.rels?.length) ucKeep(p1.rels, p1.ticket);
      const p2 = ucPending();
      console.log(JSON.stringify({ rels: p1?.rels || [], after: p2 }));
    `;
    const ucAgy = runProbe("agy", sharedHome, 9893, ucScript);
    const ucCodex = runProbe("codex", stateCodex, 9894, ucScript);
    assert.deepEqual(ucAgy.rels, [".claude/CLAUDE.md"]);
    assert.equal(ucAgy.after, null);
    assert.deepEqual(ucCodex.rels, [".codex/config.toml"]);
    assert.equal(ucCodex.after, null);
    assert.ok(fs.existsSync(path.join(sharedHome, "ccapp-userconf.json")));
    assert.ok(fs.existsSync(path.join(stateCodex, "ccapp-userconf.json")));
    // 修改 Codex 配置不得触发 AGY 的 ucPending
    fs.writeFileSync(path.join(sharedHome, ".codex", "config.toml"), "model = \"deepseek-reasoner\"\n");
    const ucAgyAfterCodexEdit = runProbe("agy", sharedHome, 9893, `
      import { ucPending } from ${JSON.stringify(path.join(GW_DIR, "userconf.mjs"))};
      console.log(JSON.stringify({ pending: ucPending() }));
    `);
    assert.equal(ucAgyAfterCodexEdit.pending, null, "AGY 不应检出 Codex 的 .codex/config.toml 改动");

    // 2) Peer Bridge：同 HOME 双引擎互为对端初始化与双向配对成功，不再 invalid_peer_alias
    const peerAgyInit = runProbe("agy", sharedHome, 9893, `
      import { initPeerInbound, peerConfigPath } from ${JSON.stringify(path.join(GW_DIR, "peer-auth.mjs"))};
      const res = await initPeerInbound({ reset: true });
      console.log(JSON.stringify({ res, cfgPath: peerConfigPath() }));
    `);
    const peerCodexInit = runProbe("codex", stateCodex, 9894, `
      import { initPeerInbound, upsertOutboundPeer, peerConfigPath } from ${JSON.stringify(path.join(GW_DIR, "peer-auth.mjs"))};
      const init = await initPeerInbound({ reset: true });
      const pair = await upsertOutboundPeer({ alias: "hachineo", secret: ${JSON.stringify("hnp_" + "a".repeat(40))} });
      console.log(JSON.stringify({ init, pair, cfgPath: peerConfigPath() }));
    `);
    assert.equal(peerAgyInit.res.ok, true);
    assert.equal(peerAgyInit.res.alias, "hachineo");
    assert.equal(peerCodexInit.init.ok, true);
    assert.equal(peerCodexInit.init.alias, "codnexture");
    assert.equal(peerCodexInit.pair.ok, true, "Codex 应能成功配对 hachineo 对端");
    assert.notEqual(peerAgyInit.cfgPath, peerCodexInit.cfgPath);

    // 3) hasAnyPriorRunProc：对端引擎常驻进程持票不触发本引擎无谓轮换
    const fakeProc = path.join(base, "fake-proc");
    fs.mkdirSync(path.join(fakeProc, "5001"), { recursive: true });
    fs.writeFileSync(path.join(fakeProc, "5001", "stat"), "5001 (codex) S 1 5001 5001 0 -1 4194304 0 0 0 0 0 0 0 0 20 0 1 0 100 0 0\n");
    fs.writeFileSync(path.join(fakeProc, "5001", "environ"), [
      "CCAPP_ENGINE=codex",
      "CCAPP_GW_PORT=9894",
      "CCAPP_GW_PID=4001",
      "CCAPP_RUN_ID=codex-run-1",
      "CCAPP_PEER_OUTBOUND_TICKET=hpt_" + "b".repeat(32),
    ].join("\0") + "\0");
    const agyTicketCheck = runProbe("agy", sharedHome, 9893, `
      import { hasAnyPriorRunProc } from ${JSON.stringify(path.join(GW_DIR, "leftover.mjs"))};
      console.log(JSON.stringify({ prior: hasAnyPriorRunProc(new Map(), { procDir: ${JSON.stringify(fakeProc)}, selfPid: 3001, selfPpid: 1 }) }));
    `);
    assert.equal(agyTicketCheck.prior, false, "AGY 不应因 Codex 进程持票而误触发出站票据轮换");

    // 4) 同引擎进程持票仍严格触发 CE-8 轮换
    const codexTicketCheck = runProbe("codex", stateCodex, 9894, `
      import { hasAnyPriorRunProc } from ${JSON.stringify(path.join(GW_DIR, "leftover.mjs"))};
      console.log(JSON.stringify({ prior: hasAnyPriorRunProc(new Map(), { procDir: ${JSON.stringify(fakeProc)}, selfPid: 4001, selfPpid: 1 }) }));
    `);
    assert.equal(codexTicketCheck.prior, true, "Codex 自身遗留持票进程仍须严格触发轮换");
  } finally {
    fs.rmSync(base, { recursive: true, force: true });
  }
});

test("cccodroid-selftest 与守卫/存储策略覆盖双引擎 .gateway-token-codex 与 .codex-gw-state", () => {
  const selftestSrc = fs.readFileSync(path.join(REPO_ROOT, "android/assets/bin/cccodroid-selftest"), "utf8");
  assert.match(selftestSrc, /\.gateway-token-codex/, "selftest 应支持 Codex 默认令牌回退");
  assert.match(selftestSrc, /CCAPP_GW_PORT/, "selftest 应识别 CCAPP_GW_PORT");
  const rulesSrc = fs.readFileSync(path.join(GW_DIR, "codex-guard-rules.mjs"), "utf8");
  assert.match(rulesSrc, /CCAPP_ENGINE/, "SHELL_ENV_SET_EXACT 应放行非敏感变量 CCAPP_ENGINE");
  const bypassSrc = fs.readFileSync(path.join(GW_DIR, "codex-guard-bypass.mjs"), "utf8");
  assert.match(bypassSrc, /\.codex-gw-state/, "守卫必须拦截 .codex-gw-state");
  assert.match(bypassSrc, /\.gateway-token-codex/, "守卫必须拦截 .gateway-token-codex");
  const storageSrc = fs.readFileSync(path.join(GW_DIR, "storage.mjs"), "utf8");
  assert.match(storageSrc, /H\("\.codex-gw-state"\)/, "存储清理 NEVER 必须保护 .codex-gw-state");
  assert.match(storageSrc, /H\("\.gateway-token-codex"\)/, "存储清理 NEVER 必须保护 .gateway-token-codex");
});
