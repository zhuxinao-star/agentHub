/* ==================== AgentHub · 连接器（MCP 网关，独立页面 / 独立脚本） ====================
   一句话：连接器只在这里登记一次，进程、凭据、工具清单都由平台托管；所有支持 stdio MCP 的
   Agent（Claude Code / Codex / Qoder / Zcode / CodeBuddy…）只配一个「统一入口」桥
   （deploy/mcp/agenthub-mcp.mjs），就能拿到全部连接器工具，不绑定哪家 CLI。

   与 app.js 的唯一耦合是登记表：window.AgentHubViews.connectors = { enter }。
   后端：GET /api/connectors（登记 + 运行时 + 统一入口配置 + 下发目标现状）
         POST /api/connectors/save | remove | start | stop
         GET  /api/connectors/tools（桥用，页面不调）
         POST /api/connectors/call（桥用，页面不调）
         POST /api/mcp/import（导入 JSON）、POST /api/mcp/deploy（统一下发/移除）

   写工具默认不开放：连接器「允许写工具」关着时，平台只上架声明 readOnlyHint=true 的工具，
   调用时再校验一次。这条策略在平台侧执行，本页只负责把它显示清楚、开关交给用户。 */
(function () {
"use strict";

const CN_BASE = (location.pathname === "/hub" || location.pathname.startsWith("/hub/")) ? "/hub" : "";
const cnApi = (u) => (CN_BASE && typeof u === "string" && u.startsWith("/api/")) ? CN_BASE + u : u;

const $ = (s, root) => (root || document).querySelector(s);
const $$ = (s, root) => Array.from((root || document).querySelectorAll(s));
const esc = s => String(s ?? "").replace(/[&<>"']/g, c => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));

async function api(url, body, method, hdr) {
  const hasBody = body !== undefined && body !== null;
  const opt = { method: method || (hasBody ? "POST" : "GET"), headers: {} };
  if (hdr) Object.assign(opt.headers, hdr);
  if (hasBody) { opt.headers["Content-Type"] = "application/json"; opt.body = JSON.stringify(body); }
  let r;
  try { r = await fetch(cnApi(url), opt); }
  catch (e) { return { error: "请求没发出去：" + (e && e.message || e) }; }
  let j;
  try { j = await r.json(); } catch (e) { j = { error: "平台返回了非 JSON（HTTP " + r.status + "）" }; }
  if (!r.ok && !j.error) j.error = "HTTP " + r.status;
  return j;
}

/* ---------- toast / 弹屏（本页独立一套类名，不跟 app.js 的弹层抢 id） ---------- */
function toast(msg, kind) {
  let root = document.getElementById("cnToastRoot");
  if (!root) { root = document.createElement("div"); root.id = "cnToastRoot"; document.body.appendChild(root); }
  const t = document.createElement("div");
  t.className = "cn-toast" + (kind ? " " + kind : "");
  t.textContent = String(msg == null ? "" : msg);
  root.appendChild(t);
  setTimeout(() => { if (t.parentNode) t.remove(); }, kind === "err" ? 6000 : 3200);
}

const MODALS = [];
/** onClose 在任何关闭路径（Esc / 点遮罩 / 按钮调 close）都会回调一次：
 *  确认框靠它收尾 promise，不然 Esc 关掉后 promise 一直吊着。 */
function openModal(html, onMount, onClose) {
  const mask = document.createElement("div");
  mask.className = "cn-modal-mask";
  mask.innerHTML = '<div class="cn-modal" role="dialog" aria-modal="true">' + html + "</div>";
  document.body.appendChild(mask);
  MODALS.push(mask);
  let closed = false;
  const close = () => {
    if (closed) return;
    closed = true;
    const i = MODALS.indexOf(mask);
    if (i >= 0) MODALS.splice(i, 1);
    if (mask.parentNode) mask.remove();
    document.removeEventListener("keydown", onKey);
    if (onClose) onClose();
  };
  const onKey = e => { if (e.key === "Escape") { e.preventDefault(); close(); } };
  document.addEventListener("keydown", onKey);
  mask.addEventListener("click", e => { if (e.target === mask) close(); });
  if (onMount) onMount(mask, close);
  return { mask, close };
}

function confirmDlg(title, msg, okLabel, danger) {
  return new Promise(resolve => {
    let result = false;
    openModal(
      '<h3 class="cn-modal-hd">' + esc(title) + "</h3>"
      + '<div class="cn-modal-body">' + esc(msg) + "</div>"
      + '<div class="cn-modal-act">'
      + '<button class="ghost" data-act="no">取消</button>'
      + '<button class="' + (danger ? "danger" : "primary") + '" data-act="yes">' + esc(okLabel || "确定") + "</button>"
      + "</div>",
      (mask, closeFn) => {
        mask.addEventListener("click", e => {
          const b = e.target.closest && e.target.closest("button[data-act]");
          if (!b) return;
          result = b.dataset.act === "yes";
          closeFn();
        });
        setTimeout(() => { const b = $('button[data-act="yes"]', mask); if (b) b.focus(); }, 30);
      },
      () => resolve(result));
  });
}

const cssEsc = s => (window.CSS && CSS.escape) ? CSS.escape(String(s)) : String(s).replace(/["\\]/g, "\\$&");

/* ---------- 小工具 ---------- */
const fmtTime = ms => {
  const n = Number(ms || 0);
  if (!n) return "—";
  const d = new Date(n);
  if (isNaN(d.getTime())) return "—";
  const p = x => String(x).padStart(2, "0");
  return p(d.getHours()) + ":" + p(d.getMinutes()) + ":" + p(d.getSeconds());
};
const ago = ms => {
  const n = Number(ms || 0);
  if (!n) return "—";
  const s = Math.max(0, Math.round((Date.now() - n) / 1000));
  return s < 60 ? s + " 秒前" : s < 3600 ? Math.floor(s / 60) + " 分钟前" : Math.floor(s / 3600) + " 小时前";
};
const cmdLine = c => [c.command || ""].concat(Array.isArray(c.args) ? c.args : []).join(" ");

const S = {
  mounted: false,
  data: null,
  lastAt: 0,
  busy: 0,
  targetSel: {},       // targetId → 是否勾选（跨刷新保留）
  targetInit: false,
  deployMsg: "",       // 上一次下发的逐目标结果（HTML）
  selfMsg: "",         // 上一次自检结果（轮询重画时不能丢）
  selfCls: "cn-muted",
  err: "",
  timer: null,
  openTools: {},       // 刷新时保留「工具清单」展开状态：name → bool
  cat: null,           // 市场目录（内置 + 本机发现）
  catErr: "",
  query: "",           // 市场搜索框
  adding: {},          // key → true：正在添加，防双击
  addErr: {}           // key → 失败原因（卡片上直接显示）
};

function statLine() {
  const d = S.data;
  if (!d) return "";
  const list = (d.connectors || []).filter(c => !c.system);
  const run = list.filter(c => c.enabled && c.runtime && c.runtime.state === "running").length;
  const exposed = list.reduce((n, c) => n + (c.enabled && c.runtime ? (c.runtime.tools || []).filter(t => t.exposed).length : 0), 0);
  const hidden = list.reduce((n, c) => n + (c.enabled && c.runtime ? Number(c.runtime.hidden || 0) : 0), 0);
  return '<span>已登记 <b>' + list.length + "</b> 条</span>"
    + '<span>运行中 <b class="' + (run ? "ok" : "") + '">' + run + "</b> 条</span>"
    + '<span>Agent 可见工具 <b>' + exposed + "</b> 个</span>"
    + (hidden ? '<span class="warn">只读策略隐藏 <b>' + hidden + "</b> 个写工具</span>" : "")
    + '<span class="cn-muted">刷新于 ' + fmtTime(S.lastAt) + "</span>";
}

/* ==================================================================== 页面骨架 */
function mount() {
  if (S.mounted) return;
  const v = $("#v-connectors");
  if (!v) return;
  v.innerHTML = `
  <div class="cn-wrap">
    <div class="cn-head card">
      <div class="cn-head-txt">
        <h1>连接器 <span class="cn-mcp">MCP 网关</span></h1>
        <p>登记一次，<b>所有支持 MCP 的 Agent 共用</b>：点卡片上的 ＋ 直接接入，进程、凭据、工具清单都由平台托管。</p>
      </div>
      <div class="cn-head-act">
        <div class="cn-search"><input id="cnSearch" type="search" placeholder="搜索连接器 / 应用" autocomplete="off" spellcheck="false"></div>
        <button id="cnAdd" class="primary">＋ 自定义连接器</button>
        <button id="cnImport" class="ghost" title="把各家 CLI 配置里的 mcpServers 整段粘进来">导入 JSON</button>
        <button id="cnRefresh" class="ghost" title="重读登记表与市场目录">刷新</button>
      </div>
    </div>

    <div class="cn-stats" id="cnStats"></div>
    <div class="cn-err" id="cnErr" hidden></div>

    <section class="card cn-market">
      <div class="cn-sec-hd">
        <h2>本机 MCP 连接器</h2>
        <span class="cn-muted" id="cnCatMeta"></span>
      </div>
      <div class="cn-cat" id="cnCatalog"><div class="cn-muted cn-pad">市场读取中…</div></div>
      <div class="cn-cat-note cn-muted" id="cnCatNote"></div>
    </section>

    <section class="card cn-apps">
      <div class="cn-sec-hd">
        <h2>应用连接器市场</h2>
        <span class="cn-muted" id="cnAppMeta"></span>
      </div>
      <div class="cn-cat-note cn-muted" id="cnAppNote"></div>
      <div id="cnApps"><div class="cn-muted cn-pad">读取中…</div></div>
    </section>

    <section class="card">
      <div class="cn-sec-hd">
        <h2>已添加的连接器</h2>
        <span class="cn-muted" id="cnMeta"></span>
        <span class="hgrp"><button id="cnAdd2" class="ghost mini">＋ 自定义</button></span>
      </div>
      <div class="cn-grid" id="cnList"></div>
    </section>

    <details class="card cn-bridge-d" id="cnBridgeBox">
      <summary><b>统一入口与下发</b><span class="cn-muted" id="cnBridgeSum"></span></summary>
      <section class="cn-bridge" id="cnBridge"></section>
    </details>

    <details class="cn-howto">
      <summary>怎么用（三步）</summary>
      <ol>
        <li><b>加连接器</b>：市场里点 ＋ 一键接入；本机 Claude Code / Qoder / ZCode 里已经配过的 MCP server
            也会以「本机发现」的卡片列出来，点 ＋ 原样搬进来。目录里没有的，用「＋ 自定义连接器」填一条。</li>
        <li><b>确认工具与策略</b>：平台会真正起一次进程读 tools/list。默认只上架声明只读的工具；
            需要写操作时，编辑这条连接器并打开「允许写工具」。</li>
        <li><b>给 Agent 配统一入口</b>：在本页最下面「统一入口与下发」里复制那段 JSON，粘进目标 CLI 的 mcpServers，
            或直接勾选目标点「下发」。Agent 看到的工具名是 <code>连接器名__工具名</code>。</li>
      </ol>
      <p class="cn-muted">统一入口只连本机 127.0.0.1:8317/hub；平台没在运行时，Agent 拿到的调用会如实报错，
         不会假装成功。ACP 类 Agent 是否能用取决于它自己支不支持 stdio MCP。</p>
    </details>
  </div>`;

  $("#cnRefresh").onclick = () => { load(false); loadCatalog(); };
  $("#cnAdd").onclick = () => openEdit(null);
  $("#cnAdd2").onclick = () => openEdit(null);
  $("#cnImport").onclick = openImport;
  const q = $("#cnSearch");
  if (q) q.oninput = () => { S.query = q.value; paintCatalog(); paintPending(); };
  S.mounted = true;
}

/* ==================================================================== 数据 */
async function load(quiet) {
  if (S.busy) return;
  S.busy++;
  if (!quiet) {
    const list = $("#cnList");
    if (list && !S.data) list.innerHTML = '<div class="cn-muted cn-pad">读取中…</div>';
  }
  const j = await api("/api/connectors");
  S.busy--;
  if (j.error) {
    S.err = j.error;
    paintErr();
    if (!quiet) toast("连接器清单读不到：" + j.error, "err");
    return;
  }
  S.err = "";
  S.data = j;
  S.lastAt = Date.now();
  initTargetSel();
  paintErr();
  paintStats();
  paintBridge();
  paintList();
  paintCatalog();
  paintPending();
}

/* ==================================================================== 市场（内置目录 + 本机发现） */
async function loadCatalog() {
  const j = await api("/api/connectors/catalog");
  if (j && j.error) {
    S.catErr = j.error;
    const meta = $("#cnCatMeta");
    if (meta) meta.textContent = "市场读不到：" + j.error;
    paintCatalog();
    paintPending();
    return;
  }
  S.catErr = "";
  S.cat = j || {};
  paintCatalog();
  paintPending();
}

function catalogItems() {
  const cat = S.cat || {};
  const presets = Array.isArray(cat.presets) ? cat.presets : [];
  const locals = Array.isArray(cat.local) ? cat.local : [];
  const presetNames = new Set(presets.map(p => p.name));
  // 同一台机器上目录与本机发现重复（如 fetch）：只摆内置那张，别让用户面对两个一模一样的 +
  // 名字可能不同（目录 context7 vs 本机 upstash/context7），命令行一样也算同一条。
  const sig = x => [x.command || ""].concat(x.args || []).join("\u0000");
  const presetSig = new Set(presets.map(sig));
  const localOnly = locals.filter(x => !presetNames.has(x.regName) && !presetSig.has(sig(x)));
  return presets.map(p => ({ ...p, kind: "preset" })).concat(localOnly.map(x => ({ ...x, kind: "local" })));
}

const registeredNames = () => new Set(((S.data && S.data.connectors) || []).filter(c => !c.system).map(c => c.name));

function paintCatalog() {
  const box = $("#cnCatalog");
  if (!box) return;
  const meta = $("#cnCatMeta");
  const note = $("#cnCatNote");
  if (S.catErr) {
    box.innerHTML = '<div class="cn-err-box">市场目录读不到：' + esc(S.catErr) + "</div>";
    if (note) note.textContent = "";
    return;
  }
  if (!S.cat) return;                       // 还在读
  const have = registeredNames();
  const q = S.query.trim().toLowerCase();
  const items = catalogItems().filter(it => {
    if (!q) return true;
    const hay = [it.title, it.name, it.desc, it.source].concat(it.tags || []).join(" ").toLowerCase();
    return hay.includes(q);
  });
  const added = items.filter(it => have.has(it.regName)).length;
  if (meta) meta.textContent = items.length + " 个" + (added ? " · 已添加 " + added : "");
  if (note) {
    const remote = Number(S.cat.skippedRemote || 0);
    note.textContent = (remote ? "另有 " + remote + " 条远程 MCP（http/sse）——本版网关只托管本机 stdio 进程，暂不列表。" : "")
      + (S.cat.catalogFile ? "目录：" + S.cat.catalogFile + "（可直接改，刷新即生效）" : "");
    note.hidden = !note.textContent;
  }
  const html = items.length
    ? '<div class="cn-cat-grid">' + items.map(presetCard).join("") + "</div>"
    : '<div class="cn-cat-empty">' + (q ? "没有匹配「" + esc(S.query) + "」的连接器" : "市场还是空的——" + (S.cat.catalogFile ? "检查 " + esc(S.cat.catalogFile) : "目录文件不在")) + "</div>";
  if (box._cnHtml === html) return;
  box._cnHtml = html;
  box.innerHTML = html;

  for (const card of $$(".cn-preset", box)) {
    const key = card.dataset.key;
    const go = () => addFromMarket(key);
    card.onclick = go;
    const plus = $(".cn-plus", card);
    if (plus) plus.onclick = e => { e.stopPropagation(); go(); };
  }
}

function presetCard(it) {
  const have = registeredNames().has(it.regName);
  const busy = !!S.adding[it.key];
  const err = S.addErr[it.key];
  const cls = "cn-preset" + (have ? " added" : "") + (busy ? " busy" : "") + (err ? " failed" : "");
  const src = it.kind === "local"
    ? '<span class="cn-src" title="' + esc((it.sources || []).join("、")) + '">本机发现 · ' + esc(it.source || "") + "</span>"
    : (it.needsSetup ? '<span class="cn-src needs">需配置</span>' : '<span class="cn-src">内置</span>');
  const metaLine = [
    "name " + it.regName,
    (it.envKeys && it.envKeys.length) ? "环境变量 " + it.envKeys.length + " 个" : "",
    (it.kind === "local" && (it.args || []).length) ? "参数 " + it.args.length + " 个" : ""
  ].filter(Boolean).join(" · ");
  return '<article class="' + cls + '" data-key="' + esc(it.key) + '" data-reg="' + esc(it.regName) + '"'
    + ' title="' + esc(it.command ? it.command + " " + (it.args || []).join(" ") : it.desc || "") + '">'
    + '<div class="cn-preset-hd">'
    + '<span class="cn-logo" style="--cn-logo:' + esc(it.color || "#3b82f6") + '">' + esc(it.icon || "?") + "</span>"
    + '<button class="cn-plus" aria-label="添加 ' + esc(it.title || it.name) + '">' + (have ? "✓" : (busy ? "…" : "＋")) + "</button>"
    + "</div>"
    + '<div class="cn-preset-name">' + esc(it.title || it.name) + src + "</div>"
    + '<div class="cn-preset-desc">' + esc(it.desc || "") + "</div>"
    + '<div class="cn-preset-meta">' + esc(metaLine) + "</div>"
    + (err ? '<div class="cn-preset-err cn-errtext">' + esc(err) + "</div>" : "")
    + "</article>";
}

/* ==================================================================== 应用市场（还没接进来的 SaaS 应用） */
const APP_STATUS = {
  ready: { cls: "ok", label: "可直接接" },
  binary: { cls: "plan", label: "需先装二进制" },
  self: { cls: "plan", label: "需自建适配" },
  remote: { cls: "dim", label: "待远程 MCP" }
};
const TRANSPORT_LABEL = { stdio: "本机 stdio", remote: "远程 MCP", "http-local": "本机 HTTP", self: "需自建适配" };

function appStatus(it) {
  if (it.integrated) return { cls: "ok", label: "已接入" };
  if (it.localName) return { cls: "ok", label: "本机已配置" };
  return APP_STATUS[it.status] || { cls: "dim", label: "未接入" };
}

const pendingItems = () => {
  const c = S.cat || {};
  return Array.isArray(c.pending) ? c.pending : [];
};

function paintPending() {
  const box = $("#cnApps");
  if (!box) return;
  const meta = $("#cnAppMeta");
  const note = $("#cnAppNote");
  if (S.catErr) {
    box.innerHTML = '<div class="cn-err-box">应用市场读不到：' + esc(S.catErr) + "</div>";
    if (meta) meta.textContent = "";
    if (note) { note.textContent = ""; note.hidden = true; }
    return;
  }
  if (!S.cat) return;                       // 还在读
  const all = pendingItems();
  const q = S.query.trim().toLowerCase();
  const items = all.filter(it => {
    if (!q) return true;
    const hay = [it.title, it.name, it.vendor, it.category, it.desc, it.auth].concat(it.scopes || []).join(" ").toLowerCase();
    return hay.includes(q);
  });
  const integrated = all.filter(x => x.integrated).length;
  const local = all.filter(x => !x.integrated && x.localName).length;
  if (meta) {
    meta.textContent = all.length + " 个应用"
      + (integrated ? " · 已接入 " + integrated : "")
      + (local ? " · 本机已配置 " + local : "")
      + (q ? " · 筛出 " + items.length : "");
  }
  if (note) {
    note.hidden = false;
    note.innerHTML = "目录：<code>" + esc(S.cat.marketFile || "config/connector-market.yaml") + "</code>"
      + "（可直接改，刷新即生效）。这些应用还没接进平台：标「可直接接 / 需先装二进制」的点开卡片照步骤现在就能接；"
      + "标「待远程 MCP」的先把凭据备好——本版网关只托管本机 stdio，远程传输支持后再回本页接。";
  }
  const html = items.length
    ? '<div class="cn-app-grid">' + items.map(appCard).join("") + "</div>"
    : '<div class="cn-cat-empty">' + (q ? "没有匹配「" + esc(S.query) + "」的应用"
      : "应用市场是空的——检查 " + esc(S.cat.marketFile || "config/connector-market.yaml")) + "</div>";
  if (box._cnHtml === html) return;
  box._cnHtml = html;
  box.innerHTML = html;

  const byKey = new Map(items.map(x => [x.key, x]));
  for (const card of $$(".cn-app", box)) {
    const it = byKey.get(card.dataset.app);
    if (!it) continue;
    card.onclick = () => openAppModal(it);
  }
}

function appCard(it) {
  const st = appStatus(it);
  return '<article class="cn-app" data-app="' + esc(it.key) + '" data-status="' + esc(it.status || "") + '"'
    + ' title="' + esc(it.title || it.name) + '">'
    + '<div class="cn-app-hd">'
    + '<span class="cn-logo" style="--cn-logo:' + esc(it.color || "#3b82f6") + '">' + esc(it.icon || "?") + "</span>"
    + '<div class="cn-app-t"><b>' + esc(it.title || it.name) + "</b>"
    + '<span class="cn-muted">' + esc([it.vendor, it.category].filter(Boolean).join(" · ")) + "</span></div>"
    + '<span class="cn-mtag ' + st.cls + '">' + esc(st.label) + "</span>"
    + "</div>"
    + '<div class="cn-app-desc">' + esc(it.desc || "") + "</div>"
    + (it.auth ? '<div class="cn-app-auth" title="' + esc(it.auth) + '">凭据：' + esc(it.auth) + "</div>" : "")
    + '<div class="cn-app-foot">'
    + '<span class="cn-src">' + esc(TRANSPORT_LABEL[it.transport] || it.transport || "") + "</span>"
    + '<span class="cn-app-btn"><button class="ghost mini" data-act="steps">对接步骤</button></span>'
    + "</div>"
    + "</article>";
}

function openAppModal(it) {
  const st = appStatus(it);
  const steps = Array.isArray(it.steps) ? it.steps : [];
  const scopes = Array.isArray(it.scopes) ? it.scopes : [];
  const docs = /^https?:\/\//i.test(it.docs || "") ? it.docs : "";
  const cmd = it.command ? cmdLine(it) : "";
  let primary = "";
  if (it.integrated) primary = '<button class="primary" data-act="locate">定位到已添加</button>';
  else if (it.localName) primary = '<button class="primary" data-act="local">搬进平台</button>';
  else if (it.command) primary = '<button class="primary" data-act="prep">按步骤接入</button>';
  const why = it.integrated ? ""
    : it.localName ? '<div class="cn-oktext">本机 ' + esc(it.localSource || "") + " 里已经配过这一条；「搬进平台」只是把同一行命令登记过来，不会动原配置。</div>"
      : it.status === "remote" ? '<div class="cn-warnbox">本版网关只托管本机 stdio 进程，这一条暂时不能一键接。先把凭据和权限按下面备好，网关支持远程 MCP 后再回本页。</div>'
        : it.status === "self" ? '<div class="cn-warnbox">官方没有现成 MCP：需要自建或使用社区 stdio server 包住 REST API，再用「＋ 自定义连接器」登记。</div>'
          : it.status === "binary" ? '<div class="cn-warnbox">平台不替你下载或分发第三方二进制。先按步骤装好，再点「按步骤接入」把完整路径填进启动命令。</div>'
            : "";
  const { close } = openModal(
    '<h3 class="cn-modal-hd">' + esc(it.title || it.name) + " · 对接步骤</h3>"
    + '<div class="cn-modal-body">'
    + '<div class="cn-app-tags"><span class="cn-mtag ' + st.cls + '">' + esc(st.label) + "</span>"
    + (it.category ? '<span class="cn-mtag">' + esc(it.category) + "</span>" : "")
    + (it.vendor ? '<span class="cn-mtag">' + esc(it.vendor) + "</span>" : "")
    + (it.transport ? '<span class="cn-mtag">' + esc(TRANSPORT_LABEL[it.transport] || it.transport) + "</span>" : "")
    + "</div>"
    + (it.desc ? '<p class="cn-app-p">' + esc(it.desc) + "</p>" : "")
    + why
    + (it.auth ? '<div class="cn-fhint">需要的凭据：' + esc(it.auth) + "</div>" : "")
    + (scopes.length ? '<div class="cn-fhint">建议先开的权限：' + esc(scopes.join("、")) + "</div>" : "")
    + '<div class="cn-subhd">对接步骤</div>'
    + (steps.length
      ? '<ol class="cn-steps">' + steps.map(s => "<li>" + esc(s) + "</li>").join("") + "</ol>"
      : '<div class="cn-muted">目录里没写步骤。</div>')
    + (cmd ? '<div class="cn-subhd">预填的启动命令</div><pre class="cn-pre">' + esc(cmd) + "</pre>" : "")
    + (docs ? '<div class="cn-fhint">官方文档：<a href="' + esc(docs) + '" target="_blank" rel="noopener">' + esc(docs) + "</a></div>" : "")
    + "</div>"
    + '<div class="cn-modal-act">' + primary
    + '<button class="ghost" data-act="cancel">关闭</button></div>',
    (mask, closeFn) => {
      mask.addEventListener("click", e => {
        const b = e.target.closest && e.target.closest("button[data-act]");
        if (!b) return;
        const act = b.dataset.act;
        if (act === "cancel") { closeFn(); return; }
        if (act === "locate") { closeFn(); scrollToCard(it.integratedName || it.name); return; }
        if (act === "prep") {
          closeFn();
          openEdit(null, {
            regName: it.name, name: it.name, title: it.title,
            command: it.command, args: it.args, envKeys: it.envKeys,
            desc: (it.desc || "") + "（按应用市场步骤接入）"
          });
          return;
        }
        if (act === "local") { closeFn(); importLocalApp(it); }
      });
    });
  return close;
}

async function importLocalApp(it) {
  const key = it.key;
  if (S.adding[key]) return;
  S.adding[key] = true;
  const r = await api("/api/connectors/add-local", { source: it.localSource, name: it.localName });
  delete S.adding[key];
  if (r && r.error) { toast((it.title || it.name) + "：搬入失败 —— " + r.error, "err"); return; }
  toast("已搬入：" + (it.title || it.name) + "（正在后台起进程读工具）", "ok");
  await load(true);
  await loadCatalog();
  setTimeout(() => load(true), 1500);
  setTimeout(() => load(true), 3500);
}

async function addFromMarket(key) {
  const it = catalogItems().find(x => x.key === key);
  if (!it || S.adding[key]) return;
  if (registeredNames().has(it.regName)) { scrollToCard(it.regName); return; }
  if (it.needsSetup) {
    // 需要补 API Key 之类：直接把自定义表单按目录内容填好打开，用户只补缺的那格
    openEdit(null, it);
    return;
  }
  S.adding[key] = true;
  S.addErr[key] = "";
  paintCatalog();
  const body = it.kind === "local"
    ? { source: it.sourceId, name: it.name }
    : { name: it.name };
  const r = await api(it.kind === "local" ? "/api/connectors/add-local" : "/api/connectors/add-preset", body);
  delete S.adding[key];
  if (r && r.error) {
    S.addErr[key] = r.error;
    toast((it.title || it.name) + "：添加失败 —— " + r.error, "err");
    paintCatalog();
    return;
  }
  toast("已添加：" + (it.title || it.name) + "（正在后台起进程读工具）", "ok");
  await load(true);
  loadCatalog();
  setTimeout(() => load(true), 1500);
  setTimeout(() => load(true), 3500);
}

function scrollToCard(name) {
  const card = document.querySelector('.cn-card[data-name="' + cssEsc(name) + '"]');
  if (!card) { toast("已添加：" + name + "，在下方「已添加的连接器」里", "ok"); return; }
  card.scrollIntoView({ behavior: "smooth", block: "center" });
  card.classList.add("cn-flash");
  setTimeout(() => card.classList.remove("cn-flash"), 1200);
}

function paintErr() {
  const box = $("#cnErr");
  if (!box) return;
  box.hidden = !S.err;
  box.textContent = S.err ? "刷新失败：" + S.err + "（下面的内容是上一次读到的）" : "";
}

function paintStats() {
  const el = $("#cnStats");
  if (el) el.innerHTML = statLine();
}

function initTargetSel() {
  const targets = (S.data.targets || []);
  if (!S.targetInit) {
    for (const t of targets) S.targetSel[t.id] = !!(t.supported && !hasBridge(t));
    S.targetInit = true;
    return;
  }
  for (const t of targets) if (!(t.id in S.targetSel)) S.targetSel[t.id] = !!(t.supported && !hasBridge(t));
}

const hasBridge = t => !!(t && t.existing && t.existing.agenthub);

/* ==================================================================== 统一入口卡 */
function paintBridge() {
  const el = $("#cnBridge");
  if (!el || !S.data) return;
  const b = S.data.bridge || {};
  const system = (S.data.connectors || []).find(c => c.system);
  const targets = S.data.targets || [];
  const cfgText = b.config ? JSON.stringify(b.config, null, 2) : "";

  const sum = $("#cnBridgeSum");
  if (sum) {
    const supported = targets.filter(t => t.supported);
    const deployed = supported.filter(hasBridge).length;
    sum.textContent = " · " + (b.error ? "不可用：" + b.error
      : "已下发 " + deployed + " / 支持 " + supported.length + " 个 CLI"
        + (b.script ? " · " + b.script : ""));
  }

  const html = `
    <div class="cn-sec-hd">
      <h2>统一入口（所有 Agent 共用这一个桥）</h2>
      <span class="cn-badge sys" title="这条是平台内置的桥，不在这里编辑/删除">平台内置</span>
      <span class="cn-muted">${b.script ? "脚本 " + esc(b.script) : ""}</span>
    </div>
    ${b.error
      ? '<div class="cn-err-box">统一入口不可用：' + esc(b.error) + "</div>"
      : `<p class="cn-sub">把下面这段 JSON 加进任意支持 MCP 的客户端的 <code>mcpServers</code>，
          或直接勾选下发的目标。工具清单由平台实时代理——这里登记/停用的连接器，Agent 下次列工具时就变。</p>
         <pre class="cn-pre" id="cnBridgeCfg">${esc(cfgText)}</pre>
         <div class="cn-row">
           <button id="cnCopyCfg">复制配置</button>
           <button id="cnSelfCheck" class="ghost">自检</button>
           <span class="${esc(S.selfCls)}" id="cnSelfMsg">${esc(S.selfMsg)}</span>
         </div>
         ${b.note ? '<div class="cn-warnbox">' + esc(b.note) + "</div>" : ""}`
    }
    <div class="cn-bridge-sub">
      <div class="cn-subhd">下发到本机 CLI（往它们的 mcpServers 里写 / 移除这一条）</div>
      <div class="cn-targets">${targets.map(targetRow).join("") || '<span class="cn-muted">没读到下发目标</span>'}</div>
      <div class="cn-row">
        <button id="cnDeploy" class="primary" ${b.error ? "disabled" : ""}>下发到勾选目标</button>
        <button id="cnUndeploy" class="ghost" ${b.error ? "disabled" : ""}>从勾选目标移除</button>
        <span class="cn-muted">下发前会备份目标配置文件</span>
      </div>
      <div id="cnDeployMsg" class="cn-deploymsg">${S.deployMsg || ""}</div>
      ${system ? '<div class="cn-muted cn-sysline" title="登记表 config/mcp-servers.yaml 里的 agenthub 条目">当前登记：'
        + esc(cmdLine(system)) + "</div>"
        : '<div class="cn-warnbox">登记表里没有 agenthub 这条（统一入口没登记）。跑一次 deploy\\bin\\build.bat 会补上。</div>'}
    </div>`;

  // 同样按内容比较再重画：轮询每 12 秒一次，不能把勾选框/复制按钮的状态抖掉
  if (el._cnHtml !== html) { el._cnHtml = html; el.innerHTML = html; }

  const copy = $("#cnCopyCfg");
  if (copy) copy.onclick = async () => {
    try { await navigator.clipboard.writeText(cfgText); toast("已复制，粘到目标 CLI 的 mcpServers 里"); }
    catch (e) { toast("复制失败（浏览器剪贴板权限），手动框选复制", "err"); }
  };

  const sc = $("#cnSelfCheck");
  if (sc) sc.onclick = async () => {
    const setSelf = (text, cls) => {
      S.selfMsg = text; S.selfCls = cls || "cn-muted";
      const msg = $("#cnSelfMsg");
      if (msg) { msg.textContent = text; msg.className = S.selfCls; }
    };
    if (!b.script) { setSelf("没有脚本路径，自检不了", "cn-errtext"); return; }
    setSelf("自检中…", "cn-muted");
    const r = await api("/api/tools/run", { ws: "", cmd: 'node "' + b.script + '" --selfcheck' });
    if (r && r.error) { setSelf("自检失败：" + r.error, "cn-errtext"); return; }
    const lines = String(r.output || "").split(/\r?\n/).map(x => x.trim()).filter(Boolean);
    let j = null;
    for (let i = lines.length - 1; i >= 0; i--) { try { j = JSON.parse(lines[i]); break; } catch (e) { /* 继续往前找 */ } }
    if (j && j.ok) {
      setSelf("✓ 平台可达 · 内置只读工具 " + j.tools + " 个 · 连接器工具 " + (j.connectors || 0)
        + " 个 · 读目录返回 " + (j.entries == null ? "—" : j.entries) + " 项", "cn-oktext");
    } else {
      setSelf(j && j.why ? "自检失败：" + j.why : "输出：" + String(r.output || "（无输出）").slice(0, 160), "cn-errtext");
    }
  };

  const dep = $("#cnDeploy");
  if (dep) dep.onclick = () => doDeploy(false);
  const undep = $("#cnUndeploy");
  if (undep) undep.onclick = () => doDeploy(true);

  for (const cb of $$("input[data-target]", el)) {
    cb.onchange = () => { S.targetSel[cb.dataset.target] = cb.checked; };
  }
}

function targetRow(t) {
  const checked = S.targetSel[t.id] ? " checked" : "";
  const disabled = t.supported ? "" : " disabled";
  const bridge = hasBridge(t);
  const status = !t.supported
    ? '<span class="cn-badge bad" title="' + esc(t.error || "") + '">不支持</span>'
    : bridge
      ? '<span class="cn-badge ok" title="' + esc(t.path || "") + '">已下发</span>'
      : '<span class="cn-badge idle" title="' + esc(t.path || "") + '">未下发</span>';
  return '<label class="cn-target' + (t.supported ? "" : " off") + '" title="' + esc(t.path || "") + '">'
    + '<input type="checkbox" data-target="' + esc(t.id) + '"' + checked + disabled + ">"
    + "<span>" + esc(t.label || t.id) + "</span>" + status
    + '<span class="cn-path">' + esc(t.path || "") + "</span></label>";
}

async function doDeploy(remove) {
  const targets = Object.keys(S.targetSel).filter(id => S.targetSel[id]);
  const supported = new Set((S.data.targets || []).filter(t => t.supported).map(t => t.id));
  const picked = targets.filter(id => supported.has(id));
  if (!picked.length) { toast("先勾选至少一个支持的目标", "err"); return; }
  const ok = await confirmDlg(remove ? "从勾选目标移除" : "下发到勾选目标",
    (remove ? "会从 " : "会写入 ") + picked.join("、") + (remove ? " 的 mcpServers 里移除 agenthub 这一条" : " 的 CLI 配置 mcpServers 里写入 agenthub 这一条")
    + "（改前自动备份）。确定吗？", remove ? "移除" : "下发", true);
  if (!ok) return;
  const r = await api("/api/mcp/deploy", { name: "agenthub", targets: picked, remove: !!remove }, "POST",
    { "X-AH-Confirm": "mcp.deploy" });
  if (r.error) { toast("下发失败：" + r.error, "err"); return; }
  const rows = (r.results || []).map(x => {
    const t = (S.data.targets || []).find(t => t.id === x.target) || { id: x.target };
    if (x.error) return '<div class="cn-errtext">' + esc(t.label || t.id) + "：失败 —— " + esc(x.error) + "</div>";
    return '<div class="cn-oktext">' + esc(t.label || t.id) + "：" + (remove ? "已移除" : "已下发")
      + (x.note ? "（" + esc(x.note) + "）" : "") + "</div>";
  });
  S.deployMsg = rows.join("") || '<div class="cn-muted">平台没有返回逐目标结果</div>';
  const box = $("#cnDeployMsg");
  if (box) box.innerHTML = S.deployMsg;
  toast(remove ? "已从勾选目标移除" : "已下发到 " + picked.length + " 个目标", "ok");
  await load(true);
}

/* ==================================================================== 连接器列表 */
function paintList() {
  const el = $("#cnList");
  if (!el || !S.data) return;
  // 刷新前记住展开状态与滚动位置：轮询重画不能把用户正看的工具清单收起来
  for (const d of $$("details[data-tools]", el)) S.openTools[d.dataset.tools] = d.open;
  const list = (S.data.connectors || []).filter(c => !c.system);
  const meta = $("#cnMeta");
  if (meta) meta.textContent = list.length ? list.length + " 条（统一入口不在这里列）" : "";
  const emptyHtml = '<div class="cn-empty">还没有添加任何连接器。'
    + '<div class="cn-muted">在上面的「全部连接器」里点 ＋ 就接入了（本机 Claude Code / Qoder / ZCode 里配过的也会列出来）；'
    + '目录里没有的，用「＋ 自定义连接器」或「导入 JSON」。</div>'
    + '<button id="cnEmptyAdd" class="primary">＋ 自定义连接器</button></div>';
  const html = list.length ? list.map(cardHtml).join("") : emptyHtml;
  // 内容没变就不重画：12 秒轮询每次都换一遍 innerHTML 会让列表抖、把展开的清单收起来
  if (el._cnHtml === html) return;
  el._cnHtml = html;
  el.innerHTML = html;
  if (!list.length) {
    const b = $("#cnEmptyAdd");
    if (b) b.onclick = () => openEdit(null);
    return;
  }

  for (const card of $$(".cn-card", el)) {
    const name = card.dataset.name;
    const c = list.find(x => x.name === name);
    if (!c) continue;
    const on = (sel, fn) => { const b = $(sel, card); if (b) b.onclick = fn; };
    on('[data-act="start"]', () => startConn(c));
    on('[data-act="stop"]', () => stopConn(c));
    on('[data-act="edit"]', () => openEdit(c));
    on('[data-act="del"]', () => delConn(c));
    const d = $("details[data-tools]", card);
    if (d) d.addEventListener("toggle", () => { S.openTools[name] = d.open; });
  }
}

function cardHtml(c) {
  const rt = c.runtime || {};
  const tools = rt.tools || [];
  const exposed = tools.filter(t => t.exposed).length;
  const hidden = Number(rt.hidden || 0);
  const state = !c.enabled ? "off" : (rt.state === "running" ? "run" : (rt.state === "error" ? "err" : "stop"));
  const stateText = !c.enabled ? "已停用（不会启动、工具不上架）"
    : rt.state === "running" ? "运行中 · pid " + (rt.pid || "—") + " · 读到 " + tools.length + " 个工具，上架 " + exposed + " 个"
    : rt.state === "error" ? "启动失败" + (rt.errorAt ? "（" + fmtTime(rt.errorAt) + "）" : "")
    : (tools.length ? "未启动 · 上次读到 " + tools.length + " 个工具" : "未启动 · 还没有读到工具清单");

  const callLine = (rt.calls != null && Number(rt.calls) > 0)
    ? '<div class="cn-muted small">已转发 ' + esc(rt.calls) + " 次调用 · 最近 "
      + fmtTime(rt.lastCallAt) + "（" + esc(ago(rt.lastCallAt)) + "）· " + esc(rt.lastTool || "—")
      + (rt.lastCallOk === false ? ' · <span class="cn-errtext">失败</span>' : ' · <span class="cn-oktext">成功</span>')
      + (rt.lastCallMs != null ? " · " + esc(rt.lastCallMs) + " ms" : "") + "</div>"
    : "";

  const hiddenLine = !c.write
    ? (hidden > 0
      ? '<div class="cn-policy">只读策略：已隐藏 ' + hidden + " 个写工具（没上架，Agent 看不到也调不到）。需要它们就编辑这条连接器并打开「允许写工具」。</div>"
      : '<div class="cn-policy">只读策略：这条连接器的工具全都声明为只读，全部上架。</div>')
    : '<div class="cn-policy write">允许写：写工具也会直接上架并执行，没有二次确认。仅对可信的本地连接器打开。</div>';

  const toolsBody = tools.length
    ? '<div class="cn-tlist">' + tools.map(t => {
        const badge = t.readOnly ? '<span class="cn-badge ro" title="MCP annotations.readOnlyHint = true">只读</span>'
          : '<span class="cn-badge wr" title="MCP annotations.readOnlyHint = false 或未声明">写</span>';
        const lane = t.exposed ? '<span class="cn-badge ok">上架</span>'
          : '<span class="cn-badge idle" title="连接器的「允许写工具」关着，平台不上架这个工具">策略隐藏</span>';
        return '<div class="cn-tool" title="' + esc(t.description || "") + '">'
          + '<code>' + esc(t.name) + "</code>" + badge + lane
          + '<span class="cn-tdesc">' + esc(String(t.description || "").split(/\r?\n/)[0]) + "</span></div>";
      }).join("") + "</div>"
    : '<div class="cn-muted cn-pad-sm">' + (c.enabled ? "还没有工具清单——点「启动并读工具」。" : "连接器已停用，不会去读工具。") + "</div>";

  return '<article class="cn-card' + (state === "off" ? " disabled" : "") + '" data-name="' + esc(c.name) + '">'
    + '<div class="cn-card-hd">'
    + '<div class="cn-title"><span class="cn-dot ' + state + '"></span><b>' + esc(c.name) + "</b>"
    + (c.enabled ? "" : '<span class="cn-badge idle">已停用</span>')
    + (c.write ? '<span class="cn-badge wr">允许写</span>' : '<span class="cn-badge ro">只读策略</span>')
    + "</div>"
    + '<div class="cn-card-act">'
    + '<button class="mini" data-act="start" title="' + (rt.state === "running" ? "重新读一次 tools/list" : "平台启动这条连接器的进程并读工具") + '">'
    + (rt.state === "running" ? "刷新工具" : "启动并读工具") + "</button>"
    + '<button class="mini ghost" data-act="stop"' + (rt.state === "running" ? "" : " disabled") + ' title="停掉进程；工具目录保留，下次调用再起">停止</button>'
    + '<button class="mini ghost" data-act="edit">编辑</button>'
    + '<button class="mini ghost danger" data-act="del">删除</button>'
    + "</div></div>"
    + '<div class="cn-cmd mono" title="' + esc(cmdLine(c)) + '">' + esc(cmdLine(c)) + "</div>"
    + (c.note ? '<div class="cn-note">' + esc(c.note) + "</div>" : "")
    + '<div class="cn-state ' + state + '">' + esc(stateText)
    + (rt.state === "error" && rt.error ? '<span class="cn-errtext" title="' + esc(rt.error) + '"> · ' + esc(clip(rt.error, 240)) + "</span>" : "")
    + "</div>"
    + callLine
    + hiddenLine
    + '<details class="cn-tools-d" data-tools="' + esc(c.name) + '"' + (S.openTools[c.name] ? " open" : "") + ">"
    + "<summary>工具清单（" + tools.length + " 个" + (hidden ? "，隐藏 " + hidden + " 个" : "") + "）</summary>"
    + toolsBody + "</details>"
    + '<div class="cn-meta-line">'
    + (c.cwd ? '<span title="工作目录">cwd ' + esc(c.cwd) + "</span>" : "")
    + (Object.keys(c.env || {}).length ? '<span title="' + esc(Object.keys(c.env).join("、")) + '">环境变量 ' + Object.keys(c.env).length + " 个</span>" : '<span class="cn-muted">无环境变量</span>')
    + "</div>"
    + "</article>";
}

function clip(s, n) { s = String(s || ""); return s.length > n ? s.slice(0, n) + "…" : s; }

/* ---------- 卡片动作 ---------- */
async function startConn(c) {
  const b = $(`.cn-card[data-name="${cssEsc(c.name)}"] [data-act="start"]`);
  if (b) { b.disabled = true; b.textContent = "读取中…"; }
  const r = await api("/api/connectors/start", { name: c.name });
  if (r.error) toast(c.name + "：" + r.error, "err");
  else {
    const rt = r.runtime || {};
    toast(c.name + "：已启动，读到 " + (rt.toolsTotal == null ? "?" : rt.toolsTotal) + " 个工具，上架 "
      + ((rt.tools || []).filter(t => t.exposed).length) + " 个", "ok");
  }
  await load(true);
}

async function stopConn(c) {
  const r = await api("/api/connectors/stop", { name: c.name });
  if (r.error) toast(c.name + "：" + r.error, "err");
  else toast(c.name + "：进程已停（工具目录保留）", "ok");
  await load(true);
}

async function delConn(c) {
  const ok = await confirmDlg("删除连接器「" + c.name + "」",
    "会先停掉它的进程，再从 config/mcp-servers.yaml 里删掉这条登记。已经下发到 CLI 的 agenthub 统一入口不受影响（那是另一条）。确定删除吗？",
    "删除", true);
  if (!ok) return;
  const r = await api("/api/connectors/remove", { name: c.name });
  if (r.error) { toast("删除失败：" + r.error, "err"); return; }
  toast("已删除：" + c.name, "ok");
  await load(true);
  loadCatalog();
}

/* ==================================================================== 登记 / 编辑弹层 */
function parseEnv(text) {
  const env = {}, bad = [];
  for (const raw of String(text || "").split(/\r?\n/)) {
    const line = raw.trim();
    if (!line || line.startsWith("#")) continue;
    const i = line.indexOf("=");
    const k = (i < 0 ? line : line.slice(0, i)).trim();
    const val = i < 0 ? "" : line.slice(i + 1);
    if (!/^[A-Za-z_][A-Za-z0-9_]*$/.test(k)) { bad.push(k || "（空名字）"); continue; }
    env[k] = val;
  }
  return { env, bad };
}

function openEdit(c, preset) {
  const isNew = !c;
  const p = preset || null;
  const preName = p ? (p.regName || p.name) : (isNew ? "" : c.name);
  const preCmd = p ? (p.command || "") : (isNew ? "" : (c.command || ""));
  const preArgs = p ? (p.args || []).join("\n") : (isNew ? "" : (c.args || []).join("\n"));
  const preEnv = p
    ? (p.envKeys || []).map(k => k + "=").join("\n")
    : (isNew ? "" : Object.entries(c.env || {}).map(([k, v]) => k + "=" + v).join("\n"));
  const preNote = p ? (p.desc || "") : (isNew ? "" : (c.note || ""));
  const title = p ? "接入：" + (p.title || p.name) : (isNew ? "自定义连接器" : "编辑连接器：" + c.name);
  const { close } = openModal(
    '<h3 class="cn-modal-hd">' + esc(title) + "</h3>"
    + '<div class="cn-modal-body cn-form">'
    + (p ? '<div class="cn-fhint">目录已经填好了命令和参数；需要 API Key / 工作目录的，补在下面的高级项里。写工具默认不上架。</div>' : "")
    + '<label class="cn-f"><span>名称 <em>必填</em></span>'
    + '<input id="cnFName" value="' + esc(preName) + '" placeholder="如 filesystem / github / fetch" autocomplete="off" spellcheck="false"></label>'
    + '<div class="cn-fhint">统一入口里的工具名会带这个前缀：<code>名称__工具名</code>，所以起短一点、只用字母数字下划线横线最省事。</div>'
    + '<label class="cn-f"><span>启动命令 <em>必填</em></span>'
    + '<input id="cnFCmd" value="' + esc(preCmd) + '" placeholder="node / npx / python / D:\\tools\\server.exe" autocomplete="off" spellcheck="false"></label>'
    + '<label class="cn-f"><span>参数（一行一个）</span>'
    + '<textarea id="cnFArgs" rows="4" spellcheck="false" placeholder="D:\\tools\\server.mjs&#10;--flag">'
    + esc(preArgs) + "</textarea></label>"
    + '<details class="cn-adv"' + (p && (p.envKeys || []).length ? " open" : "") + ">"
    + "<summary>高级：环境变量 / 工作目录 / 备注</summary>"
    + '<label class="cn-f"><span>环境变量（一行一个 KEY=VALUE）</span>'
    + '<textarea id="cnFEnv" rows="3" spellcheck="false" placeholder="GITHUB_TOKEN=ghp_xxx&#10;LOG_LEVEL=info">'
    + esc(preEnv) + "</textarea></label>"
    + '<div class="cn-fhint">凭据就写在这里：平台托管进程时注入给它。存的是明文（与各家 CLI 的 mcpServers 同一安全姿势），不要填你不想落盘的密钥。</div>'
    + '<label class="cn-f"><span>工作目录（可选）</span>'
    + '<input id="cnFCwd" value="' + esc(p ? "" : (isNew ? "" : (c.cwd || ""))) + '" placeholder="留空＝平台进程的工作目录" autocomplete="off" spellcheck="false"></label>'
    + '<label class="cn-f"><span>备注（可选）</span>'
    + '<input id="cnFNote" value="' + esc(preNote) + '" placeholder="这条连接器是做什么的" autocomplete="off"></label>'
    + "</details>"
    + '<label class="cn-chk"><input type="checkbox" id="cnFEnabled"' + (isNew || c.enabled ? " checked" : "") + '>'
    + "<span>启用<em class=\"cn-fhint-inline\">平台开机预热它；统一入口才会把它的工具列给 Agent</em></span></label>"
    + '<label class="cn-chk"><input type="checkbox" id="cnFWrite"' + (!isNew && c.write ? " checked" : "") + '>'
    + '<span>允许写工具<em class="cn-fhint-inline">默认关：只上架声明只读（readOnlyHint=true）的工具；打开后写工具也会被 Agent 直接执行</em></span></label>'
    + "</div>"
    + '<div class="cn-modal-act"><span class="cn-errtext" id="cnFMsg"></span>'
    + '<button class="ghost" data-act="cancel">取消</button>'
    + '<button class="primary" data-act="save">保存</button></div>',
    (mask, closeFn) => {
      mask.addEventListener("click", e => {
        if (e.target === mask) { closeFn(); return; }
        const b = e.target.closest && e.target.closest("button[data-act]");
        if (!b) return;
        if (b.dataset.act === "cancel") closeFn();
        else if (b.dataset.act === "save") doSave(mask, closeFn);
      });
      setTimeout(() => { const f = $("#cnFName", mask); if (f) { f.focus(); if (!isNew) f.select(); } }, 30);
    });

  async function doSave(mask, closeFn) {
    const msg = $("#cnFMsg", mask);
    const name = $("#cnFName", mask).value.trim();
    const command = $("#cnFCmd", mask).value.trim();
    const args = $("#cnFArgs", mask).value.split(/\r?\n/).map(x => x.trim()).filter(Boolean);
    const { env, bad } = parseEnv($("#cnFEnv", mask).value);
    const cwd = $("#cnFCwd", mask).value.trim();
    const note = $("#cnFNote", mask).value.trim();
    const enabled = $("#cnFEnabled", mask).checked;
    const write = $("#cnFWrite", mask).checked;
    if (msg) { msg.textContent = ""; msg.className = "cn-errtext"; }
    if (!name) { if (msg) msg.textContent = "名称不能为空"; return; }
    if (name === "agenthub") { if (msg) msg.textContent = "「agenthub」是内置统一入口桥的名称，换一个"; return; }
    if (!command) { if (msg) msg.textContent = "启动命令不能为空"; return; }
    if (bad.length) { if (msg) msg.textContent = "环境变量名不合法：" + bad.join("、"); return; }
    if (write && !(c && c.write)) {
      const ok = await confirmDlg("打开「允许写工具」？",
        "打开后，" + name + " 的写工具会被统一入口上架，任何接了入口的 Agent 都能直接执行它们，平台不会再弹确认。只对可信的本地连接器打开。",
        "仍然打开");
      if (!ok) return;
    }
    const body = { oldName: isNew ? null : c.name, name, command, args, env, note, enabled, write };
    if (cwd) body.cwd = cwd;
    const saveBtn = $('button[data-act="save"]', mask);
    if (saveBtn) saveBtn.disabled = true;
    const r = await api("/api/connectors/save", body);
    if (r.error) {
      if (msg) msg.textContent = r.error;
      if (saveBtn) saveBtn.disabled = false;
      return;
    }
    closeFn();
    toast((isNew ? "已登记：" : "已更新：") + name + (enabled ? "（正在后台起进程读工具）" : "（已停用）"), "ok");
    await load(true);
    loadCatalog();
    if (enabled) { setTimeout(() => load(true), 1200); setTimeout(() => load(true), 3200); }
  }
}

/* ==================================================================== 导入 JSON */
function openImport() {
  const sample = '{\n  "mcpServers": {\n    "filesystem": {\n      "command": "npx",\n      "args": ["-y", "@modelcontextprotocol/server-filesystem", "D:\\\\work"]\n    }\n  }\n}';
  openModal(
    '<h3 class="cn-modal-hd">导入 mcpServers JSON</h3>'
    + '<div class="cn-modal-body cn-form">'
    + '<div class="cn-fhint">认三种形状：带 <code>mcpServers</code> 的整段配置、名字→服务对象的裸 Map、或带 <code>name</code> 的数组。'
    + "导入只写登记表（默认启用、只读策略），<b>不会立刻起进程</b>——点卡片上的「启动并读工具」，或 Agent 列工具时自动拉起。</div>"
    + '<textarea id="cnImpText" rows="12" spellcheck="false" placeholder="' + esc(sample) + '"></textarea>'
    + '<div class="cn-errtext" id="cnImpMsg"></div>'
    + "</div>"
    + '<div class="cn-modal-act"><button class="ghost" data-act="cancel">取消</button>'
    + '<button class="primary" data-act="go">导入</button></div>',
    (mask, closeFn) => {
      mask.addEventListener("click", async e => {
        if (e.target === mask) { closeFn(); return; }
        const b = e.target.closest && e.target.closest("button[data-act]");
        if (!b) return;
        if (b.dataset.act === "cancel") { closeFn(); return; }
        if (b.dataset.act !== "go") return;
        const text = $("#cnImpText", mask).value.trim();
        const msg = $("#cnImpMsg", mask);
        if (!text) { if (msg) msg.textContent = "先粘贴 JSON"; return; }
        b.disabled = true;
        const r = await api("/api/mcp/import", { json: text });
        b.disabled = false;
        if (r.error) { if (msg) msg.textContent = r.error; return; }
        const added = r.added || [], errors = r.errors || [];
        closeFn();
        toast("导入完成：" + added.length + " 条" + (errors.length ? "，" + errors.length + " 条跳过" : ""),
          errors.length ? "err" : "ok");
        if (errors.length) {
          openModal('<h3 class="cn-modal-hd">导入时跳过的条目</h3>'
            + '<div class="cn-modal-body cn-form"><ul class="cn-ul">'
            + errors.map(x => "<li>" + esc(x) + "</li>").join("") + "</ul></div>"
            + '<div class="cn-modal-act"><button class="primary" data-act="ok">知道了</button></div>',
            (m2, close2) => m2.addEventListener("click", e => {
              if (e.target === m2) { close2(); return; }
              const ok = e.target.closest && e.target.closest('button[data-act="ok"]');
              if (ok) close2();
            }));
        }
        await load(true);
        loadCatalog();
      });
      setTimeout(() => { const t = $("#cnImpText", mask); if (t) t.focus(); }, 30);
    });
}

/* ==================================================================== 注册页面 */
function enter() {
  mount();
  load(false);
  loadCatalog();
}

window.AgentHubViews = window.AgentHubViews || {};
window.AgentHubViews.connectors = { enter: enter };

/* 页面可见时每 12 秒轻轻刷一次运行时（进程状态、工具、最近调用）；藏着就跳过，弹层开着也不重画列表 */
S.timer = setInterval(() => {
  const view = document.getElementById("v-connectors");
  if (!view || view.hidden || document.hidden) return;
  if (MODALS.length) return;               // 正在编辑/确认时不刷新，别把弹层下面的列表换掉
  load(true);
}, 12000);

})();
