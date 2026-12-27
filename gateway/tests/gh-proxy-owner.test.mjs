// <runtime>/.gh-proxy 单一写所有者（settings-store.mjs）与跨路由事务回滚回归测试
import "../gw/config.mjs";
import { test, after } from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import { CFG, PATHS } from "../gw/config.mjs";
import { NEXT } from "../gw/http.mjs";
import * as storeMod from "../gw/settings-store.mjs";
import * as pgetMod from "../gw/pget.mjs";
import { routeSettings } from "../gw/settings.mjs";
import { bindAgyEnginePorts } from "../gw/engine-agy-adapter.mjs";
bindAgyEnginePorts();

const {
  SETTINGS,
  ghProxyEnabled,
  writeGhProxyMarker,
  rollbackGhProxyMarker,
  setGhProxyPreference,
} = storeMod;

const GW_DIR = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..", "gw");
const MARKER = path.join(CFG.runtime, ".gh-proxy");

after(() => {
  try { fs.rmSync(MARKER, { force: true }); } catch { /* 清理临时代理标记 */ }
});

async function serveRoute(route) {
  const srv = http.createServer(async (req, res) => {
    const u = new URL(req.url, "http://127.0.0.1");
    if ((await route(req, res, u, u.pathname)) !== NEXT) return;
    res.writeHead(404).end();
  });
  await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
  return {
    srv,
    call: async (p, body) => {
      const r = await fetch(`http://127.0.0.1:${srv.address().port}${p}`, body === undefined ? {} : {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: JSON.stringify(body),
      });
      return { status: r.status, body: await r.json() };
    },
  };
}

test("settings-store.mjs 永久禁用 .gh-proxy，并自动清理残留标记文件", () => {
  fs.mkdirSync(path.dirname(MARKER), { recursive: true });
  fs.writeFileSync(MARKER, "1\n");
  SETTINGS.ghProxy = true;

  assert.equal(ghProxyEnabled(), false);

  const w1 = writeGhProxyMarker(true);
  assert.deepEqual(w1, { ok: true, touched: false, prev: false });
  assert.equal(fs.existsSync(MARKER), false, "应清理残留 .gh-proxy 文件");
  assert.equal(ghProxyEnabled(), false);

  const rOn = setGhProxyPreference(true, { syncMarker: true });
  assert.deepEqual(rOn, { ok: true, ghProxy: false });
  assert.equal(SETTINGS.ghProxy, false);
  assert.equal(fs.existsSync(MARKER), false);
  assert.equal(JSON.parse(fs.readFileSync(PATHS.settings, "utf8")).ghProxy, false);
});

test("pget.mjs 继续重导出与 settings-store.mjs 同一引用的 ghProxyEnabled", () => {
  assert.strictEqual(pgetMod.ghProxyEnabled, storeMod.ghProxyEnabled);
});

test("POST /api/settings：ghProxy 永久禁用，落盘失败回滚 SETTINGS.effort", async (t) => {
  const { srv, call } = await serveRoute(routeSettings);
  t.after(() => srv.close());

  const rEffort = await call("/api/settings", { effort: "high" });
  assert.equal(rEffort.status, 200, JSON.stringify(rEffort.body));
  assert.equal(ghProxyEnabled(), false);

  const prevEffort = SETTINGS.effort;
  const origRename = fs.renameSync;
  const mock = t.mock.method(fs, "renameSync", (src, dst) => {
    if (String(dst) === PATHS.settings) throw Object.assign(new Error("EIO settings"), { code: "EIO" });
    return origRename.call(fs, src, dst);
  });
  try {
    const rFail = await call("/api/settings", { ghProxy: false, effort: "low" });
    assert.equal(rFail.status, 500, JSON.stringify(rFail.body));
    assert.equal(SETTINGS.effort, prevEffort, "500 后内存 SETTINGS.effort 必须回滚");
    assert.equal(ghProxyEnabled(), false);
  } finally {
    mock.mock.restore();
  }
});

test("devside.mjs 开发端 POST /api/app/upd_set：saveSettings 失败时联动回滚 SETTINGS.ghProxy、.gh-proxy、devUpd.auto 与 .upd-auto-off", () => {
  const tmp = fs.mkdtempSync(path.join(process.env.CCAPP_TMP, "gh-proxy-devside-"));
  const home = path.join(tmp, "home");
  const runtime = path.join(tmp, "runtime");
  const ws = path.join(tmp, "ws");
  fs.mkdirSync(home, { recursive: true });
  fs.mkdirSync(runtime, { recursive: true });
  fs.mkdirSync(ws, { recursive: true });
  try {
    const env = Object.fromEntries(Object.entries(process.env).filter(([k]) => !/^(CCAPP_|CLAUDE_CODE_|ANTHROPIC_)/.test(k)));
    Object.assign(env, {
      CCAPP_TEST: "1",
      CCAPP_HOME: home,
      HOME: home,
      CCAPP_RUNTIME: runtime,
      CCAPP_WORKSPACE: ws,
    });
    const probe = `
      import fs from "node:fs";
      import http from "node:http";
      import path from "node:path";
      import { CFG, PATHS } from ${JSON.stringify(path.join(GW_DIR, "config.mjs"))};
      import { NEXT } from ${JSON.stringify(path.join(GW_DIR, "http.mjs"))};
      import { SETTINGS } from ${JSON.stringify(path.join(GW_DIR, "settings-store.mjs"))};
      import { bindAgyEnginePorts } from ${JSON.stringify(path.join(GW_DIR, "engine-agy-adapter.mjs"))};
      bindAgyEnginePorts();
      import { routeDevside } from ${JSON.stringify(path.join(GW_DIR, "devside.mjs"))};

      const srv = http.createServer(async (req, res) => {
        const u = new URL(req.url, "http://127.0.0.1");
        if ((await routeDevside(req, res, u, u.pathname)) !== NEXT) return;
        res.writeHead(404).end();
      });
      await new Promise((ok) => srv.listen(0, "127.0.0.1", ok));
      const base = "http://127.0.0.1:" + srv.address().port;

      const beforeStatus = await (await fetch(base + "/api/app/upd_status")).json();
      const origRename = fs.renameSync;
      fs.renameSync = (src, dst) => {
        if (String(dst) === PATHS.settings) throw Object.assign(new Error("EIO simulated settings fail"), { code: "EIO" });
        return origRename.call(fs, src, dst);
      };
      let setResp;
      try {
        const r = await fetch(base + "/api/app/upd_set", {
          method: "POST",
          headers: { "content-type": "application/json" },
          body: JSON.stringify({ auto: false, ghProxy: true }),
        });
        setResp = { status: r.status, body: await r.json() };
      } finally {
        fs.renameSync = origRename;
      }
      const afterStatus = await (await fetch(base + "/api/app/upd_status")).json();
      srv.close();
      console.log(JSON.stringify({
        beforeAuto: beforeStatus.auto,
        beforeGhProxy: beforeStatus.ghProxy,
        setResp,
        afterAuto: afterStatus.auto,
        afterGhProxy: afterStatus.ghProxy,
        settingsGhProxy: SETTINGS.ghProxy ?? null,
        ghProxyFileExists: fs.existsSync(path.join(CFG.runtime, ".gh-proxy")),
        updAutoOffExists: fs.existsSync(path.join(CFG.runtime, ".upd-auto-off")),
      }));
    `;
    const r = spawnSync(process.execPath, ["--input-type=module", "-e", probe], {
      env,
      encoding: "utf8",
      timeout: 30000,
    });
    assert.equal(r.status, 0, `子进程异常退出:\n${r.stderr}\n${r.stdout}`);
    const out = JSON.parse(r.stdout.trim().split("\n").filter(Boolean).pop());
    assert.equal(out.beforeAuto, true);
    assert.equal(out.beforeGhProxy, false);
    assert.equal(out.setResp.body.ok, false, JSON.stringify(out.setResp));
    assert.equal(out.afterAuto, true, "ghProxy 保存失败时必须回滚 devUpd.auto 为 true");
    assert.equal(out.afterGhProxy, false, "ghProxy 保存失败时 ghProxy 必须保持 false");
    assert.notEqual(out.settingsGhProxy, true, "SETTINGS.ghProxy 必须回滚");
    assert.equal(out.ghProxyFileExists, false, "<runtime>/.gh-proxy 必须回滚删除");
    assert.equal(out.updAutoOffExists, false, "<runtime>/.upd-auto-off 必须回滚删除");
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});

test("静态守卫：gateway/gw/*.mjs 仅有 settings-store.mjs 读写/删除 .gh-proxy", () => {
  const files = fs.readdirSync(GW_DIR).filter((f) => f.endsWith(".mjs")).sort();
  const pathRefOwners = [];
  for (const f of files) {
    const src = fs.readFileSync(path.join(GW_DIR, f), "utf8");
    // 匹配将 ".gh-proxy" 作为独立路径字面量（单/双引号或反引号，如 path.join(..., ".gh-proxy")）
    if (/['"`]\.gh-proxy['"`]/.test(src)) {
      pathRefOwners.push(f);
    }
  }
  assert.deepEqual(pathRefOwners, ["settings-store.mjs"], "全仓 gateway/gw/ 仅允许 settings-store.mjs 持有 .gh-proxy 路径读写");
});
