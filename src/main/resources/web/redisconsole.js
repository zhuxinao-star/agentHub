/* ==================== AgentHub · Redis 操作台（独立页面 / 独立脚本） ====================
   连接登记在「工具箱 → Redis 连接维护」；这一页只做浏览与改值：按库列 key、按模式过滤、
   看/改 string（含 HEX）、hash、list、set、zset、stream，TTL、改名、删除、新建。
   与 app.js 的唯一耦合是登记表：window.AgentHubViews.redis = { enter }，
   window.AgentHubToolbox 里挂连接维护卡。页面结构、样式、弹屏都归本文件与 redisconsole.css。
   所有写动作只碰界面上点名的那一个键；没有 KEYS / FLUSHDB 这类批量命令。 */
(function () {
"use strict";

const RD_BASE = (location.pathname === "/hub" || location.pathname.startsWith("/hub/")) ? "/hub" : "";
const rdApi = (u) => (RD_BASE && typeof u === "string" && u.startsWith("/api/")) ? RD_BASE + u : u;

const $ = (s, root) => (root || document).querySelector(s);
const $$ = (s, root) => Array.from((root || document).querySelectorAll(s));
const esc = s => String(s ?? "").replace(/[&<>"']/g, c => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));

async function api(url, body, method) {
  const hasBody = body !== undefined && body !== null;
  const opt = { method: method || (hasBody ? "POST" : "GET"), headers: {} };
  if (hasBody) { opt.headers["Content-Type"] = "application/json"; opt.body = JSON.stringify(body); }
  let r;
  try { r = await fetch(rdApi(url), opt); }
  catch (e) { return { ok: false, error: "请求没发出去：" + (e && e.message || e) }; }
  let j;
  try { j = await r.json(); } catch (e) { j = { ok: false, error: "HTTP " + r.status }; }
  if (!r.ok && !j.error) j.error = "HTTP " + r.status;
  return j;
}

/* ---------- toast / 弹屏（独立一套类名，不借 SQL 台的） ---------- */
function toast(msg, err) {
  let root = document.getElementById("rdToastRoot");
  if (!root) {
    root = document.createElement("div");
    root.id = "rdToastRoot";
    document.body.appendChild(root);
  }
  const t = document.createElement("div");
  t.className = "rd-toast" + (err ? " err" : "");
  t.textContent = String(msg == null ? "" : msg);
  root.appendChild(t);
  setTimeout(() => { if (t.parentNode) t.remove(); }, err ? 5200 : 3000);
}

function modal(html, cls) {
  const mask = document.createElement("div");
  mask.className = "rd-modal-mask";
  mask.innerHTML = `<div class="rd-modal${cls ? " " + cls : ""}">${html}</div>`;
  mask.addEventListener("click", e => { if (e.target === mask) mask.remove(); });
  document.body.appendChild(mask);
  return mask;
}

/* ---------- 小工具 ---------- */
const fmtTtl = (ttl) => {
  if (ttl === -2 || ttl === undefined || ttl === null) return "—";
  if (ttl === -1) return "永久";
  if (ttl < 60) return ttl + " 秒";
  if (ttl < 3600) return Math.floor(ttl / 60) + " 分 " + (ttl % 60) + " 秒";
  if (ttl < 86400) return Math.floor(ttl / 3600) + " 时 " + Math.floor((ttl % 3600) / 60) + " 分";
  return Math.floor(ttl / 86400) + " 天 " + Math.floor((ttl % 86400) / 3600) + " 时";
};
const TYPE_LABEL = { string: "string", hash: "hash", list: "list", set: "set", zset: "zset", stream: "stream", none: "不存在", unknown: "?" };
const typeBadge = (t) => `<span class="rd-type rd-t-${esc(t || "unknown")}">${esc(TYPE_LABEL[t] || t || "?")}</span>`;

/* ==================== 工具相：连接维护 ==================== */
let connBound = false;
let connSeq = 0;

function mountConnections() {
  const box = document.getElementById("rdConnBox");
  if (!box) return;
  if (!connBound) {
    box.innerHTML = `
      <div class="rd-c-head">
        <span class="muted small">口令用 AES-GCM 加密落盘、界面不回显；主机按填写原样连（本机就是 127.0.0.1）。保存后 Redis 操作台下一次进入就能选到它。</span>
        <span class="rd-c-btns">
          <button id="rdConnOpen" class="ghost mini">打开 Redis 操作台</button>
          <button id="rdConnAdd" class="ghost mini">＋ 新增连接</button>
        </span>
      </div>
      <div id="rdConnMsg" class="small" style="min-height:18px"></div>
      <div id="rdConnList" class="rd-c-list"><div class="empty">加载中…</div></div>
      <div id="rdConnForm" class="rd-c-form" hidden>
        <div class="rd-c-grid">
          <label>名称<input id="rdCfName" placeholder="看得懂的名字，如 本机 Redis"></label>
          <label>主机<input id="rdCfHost" spellcheck="false" placeholder="127.0.0.1"></label>
          <label>端口<input id="rdCfPort" type="number" min="1" max="65535" value="6379"></label>
          <label>用户名<input id="rdCfUser" spellcheck="false" placeholder="Redis 6 ACL 才需要；留空＝默认用户"></label>
          <label>口令<input id="rdCfPass" type="password" autocomplete="new-password" placeholder="可留空"></label>
          <label>默认库<input id="rdCfDb" type="number" min="0" max="1023" value="0"></label>
          <label>超时（毫秒）<input id="rdCfTimeout" type="number" min="500" max="60000" value="5000"></label>
        </div>
        <div class="rd-c-actions">
          <button id="rdCfSave" class="ghost mini">保存</button>
          <button id="rdCfCancel" class="ghost mini">取消</button>
          <span class="muted small">口令留空＝不修改；连接体检会真的 PING 一次，不下载任何东西。</span>
        </div>
      </div>`;
    $("#rdConnAdd").onclick = () => connFormOpen(null);
    $("#rdCfCancel").onclick = () => { const f = $("#rdConnForm"); if (f) { f.hidden = true; f.dataset.id = ""; } };
    $("#rdCfSave").onclick = () => connSave();
    $("#rdConnOpen").onclick = () => { location.hash = "#/redis"; };
    connBound = true;
  }
  connLoad();
}

async function connLoad() {
  const list = document.getElementById("rdConnList");
  if (!list) return;
  const my = ++connSeq;
  const r = await api("/api/redis/connections");
  if (my !== connSeq || !document.getElementById("rdConnList")) return;
  if (!r || r.ok === false) {
    list.innerHTML = `<div class="box err">连接名单没读到：${esc((r && r.error) || "接口没回")}</div>`;
    return;
  }
  const rows = r.connections || [];
  if (!rows.length) {
    list.innerHTML = `<div class="empty">还没有 Redis 连接。点右上「＋ 新增连接」填主机与端口，保存后就能在「Redis 操作台」里浏览。</div>`;
    return;
  }
  list.innerHTML = `<div class="rd-c-scroll"><table class="tb rd-c-tb">
    <tr><th>名称</th><th>地址</th><th>默认库</th><th>账号</th><th>口令</th><th>连接体检</th><th></th></tr>
    ${rows.map(c => `<tr>
      <td><b>${esc(c.name || "")}</b><span class="muted small"> #${c.id}</span></td>
      <td class="wrap" style="font-size:12px">${esc(c.host || "")}:${esc(c.port)}</td>
      <td>db${esc(c.db_index)}</td>
      <td>${esc(c.username || "（默认）")}</td>
      <td>${Number(c.has_password) ? "已设置" : `<span class="muted">未设置</span>`}</td>
      <td><span class="rd-c-check small muted" data-id="${c.id}">未体检</span></td>
      <td style="white-space:nowrap">
        <button class="ghost mini" data-rd-act="open" data-id="${c.id}">打开</button>
        <button class="ghost mini" data-rd-act="edit" data-id="${c.id}">编辑</button>
        <button class="ghost mini" data-rd-act="check" data-id="${c.id}">体检</button>
        <button class="ghost mini" data-rd-act="del" data-id="${c.id}">删除</button></td></tr>`).join("")}
  </table></div>`;
  $$("[data-rd-act]", list).forEach(b => {
    const id = Number(b.dataset.id);
    const row = rows.find(x => Number(x.id) === id) || {};
    if (b.dataset.rdAct === "open") b.onclick = () => { window.__rdOpenConn = id; location.hash = "#/redis"; };
    else if (b.dataset.rdAct === "edit") b.onclick = () => connFormOpen(row);
    else if (b.dataset.rdAct === "check") b.onclick = () => connCheck(id, b);
    else if (b.dataset.rdAct === "del") b.onclick = () => connDel(id, row.name || ("#" + id));
  });
}

function connMsg(html) {
  const el = document.getElementById("rdConnMsg");
  if (el) el.innerHTML = html || "";
}

function connFormOpen(row) {
  const f = document.getElementById("rdConnForm");
  if (!f) return;
  f.hidden = false;
  f.dataset.id = row ? String(row.id) : "";
  $("#rdCfName").value = row ? (row.name || "") : "";
  $("#rdCfHost").value = row ? (row.host || "") : "127.0.0.1";
  $("#rdCfPort").value = row ? row.port : 6379;
  $("#rdCfUser").value = row ? (row.username || "") : "";
  const pass = $("#rdCfPass");
  pass.value = "";
  pass.placeholder = row ? "留空＝不改口令" : "可留空（Redis 没设密码时）";
  $("#rdCfDb").value = row ? row.db_index : 0;
  $("#rdCfTimeout").value = row ? row.timeout_ms : 5000;
  connMsg(row ? `正在编辑「${esc(row.name || "")}」（#${row.id}）；口令留空就不改` : "新增一条：保存后立刻能在 Redis 操作台里选到");
  $("#rdCfName").focus();
}

async function connSave() {
  const f = document.getElementById("rdConnForm");
  if (!f || f.hidden) return;
  const id = f.dataset.id ? Number(f.dataset.id) : null;
  const body = {
    name: $("#rdCfName").value.trim(),
    host: $("#rdCfHost").value.trim(),
    port: Number($("#rdCfPort").value),
    username: $("#rdCfUser").value.trim(),
    password: $("#rdCfPass").value,
    dbIndex: Number($("#rdCfDb").value),
    timeoutMs: Number($("#rdCfTimeout").value),
  };
  if (id != null) body.id = id;
  connMsg("保存中…");
  const r = await api("/api/redis/connections", body);
  if (!r || r.ok === false) {
    connMsg(`<span class="rd-err">✗ 没存成：${esc((r && r.error) || "接口没回")}</span>`);
    return;
  }
  f.hidden = true;
  f.dataset.id = "";
  connMsg(`<span class="rd-ok">✓ ${id == null ? "已新增" : "已更新"}「${esc(body.name)}」；Redis 操作台下一次进入就能选到它</span>`);
  connLoad();
}

async function connCheck(id, btn) {
  const cell = document.querySelector(`.rd-c-check[data-id="${id}"]`);
  if (cell) { cell.className = "rd-c-check small"; cell.textContent = "体检中…"; cell.title = ""; }
  if (btn) btn.disabled = true;
  const r = await api(`/api/redis/connections/${id}/check`, null, "POST");
  if (btn) btn.disabled = false;
  if (!cell) return;
  if (r && r.ok) {
    cell.className = "rd-c-check small rd-ok";
    cell.textContent = "✓ " + (r.product || "连通") + " · " + (r.databases || "?") + " 个库";
    cell.title = r.note || "";
  } else {
    cell.className = "rd-c-check small rd-err";
    cell.textContent = "✗ " + ((r && r.error) || "连不上");
    cell.title = cell.textContent;
  }
}

async function connDel(id, name) {
  if (!await ahConfirm(`删除 Redis 连接「${name}」（#${id}）？只是不再登记，不会动 Redis 里的任何键。`)) return;
  const r = await api(`/api/redis/connections/${id}`, null, "DELETE");
  if (!r || r.ok === false) {
    connMsg(`<span class="rd-err">✗ 没删成：${esc((r && r.error) || "接口没回")}</span>`);
    return;
  }
  connMsg(`<span class="rd-ok">✓ 已删除「${esc(name)}」</span>`);
  connLoad();
}

/* ==================== 操作台 ==================== */
const st = {
  built: false, conns: [], connId: null, dbs: 16, keyspace: {},
  openConn: null,            // 左栏展开着的那一个数据源（同一时刻只展开一个；展开才读它的分区）
  focusConn: null,           // 单击选中的那张卡（只是一圈虚框，不连）
  db: 0, match: "*", cursor: "0", keys: [], selected: null,
  detail: null, hex: false, seq: 0, loadSeq: 0,
};

/** 整页铺满可视区：高度量 .main 的真实可视高度写进 --fill-h（工具栏 + 三栏一起撑开）。 */
function fitPage() {
  if (typeof window.fitMainView === "function") window.fitMainView("#v-redis");
}
function enter() {
  const host = document.getElementById("v-redis");
  if (!host) return;
  if (!st.built) { host.innerHTML = shellHtml(); bindShell(); st.built = true; }
  fitPage();
  boot();
}
let fitTimer = null;
window.addEventListener("resize", () => {
  const host = document.getElementById("v-redis");
  if (!host || host.hidden) return;
  clearTimeout(fitTimer);
  fitTimer = setTimeout(fitPage, 120);
});

function shellHtml() {
  return `
  <div class="rd-page">
    <div class="rd-top">
      <select id="rdConn" hidden></select>
      <span id="rdConnInfo" class="muted small"></span>
      <span class="rd-sp"></span>
      <button id="rdCheck" class="ghost mini" title="真的 PING 一次，再报版本与库数量">连接体检</button>
      <button id="rdReloadAll" class="ghost mini" title="重读库列表，并回到当前库重扫 key">刷新</button>
      <button id="rdToTools" class="ghost mini" title="连接登记在工具箱：改地址、口令、超时都去那里">维护连接</button>
    </div>
    <div class="rd-body">
      <aside class="rd-pane rd-dbspane">
        <div class="rd-pane-h">数据源 <span id="rdDbHint" class="muted small"></span></div>
        <div id="rdDbTree" class="rd-dbtree"><div class="empty">…</div></div>
      </aside>
      <section class="rd-pane rd-listpane">
        <div class="rd-pane-h">Key <span id="rdDbLabel" class="rd-k">db0</span><span id="rdKeyCount" class="muted small"></span></div>
        <div class="rd-filter">
          <input id="rdMatch" type="search" spellcheck="false" value="*" placeholder="过滤模式，如 user:* ；留空＝全部">
          <button id="rdScan" class="ghost mini">搜索</button>
          <button id="rdNewKey" class="ghost mini">＋ 新建</button>
        </div>
        <div id="rdKeyList" class="rd-keys"><div class="empty">先选一个连接</div></div>
        <div class="rd-more">
          <button id="rdMore" class="ghost mini" hidden>继续加载</button>
          <span id="rdScanStat" class="muted small"></span>
        </div>
      </section>
      <section class="rd-pane rd-mainpane">
        <div id="rdDetail" class="rd-detail"><div class="empty">在左边选数据库、中间点一个 key</div></div>
      </section>
    </div>
  </div>`;
}

function bindShell() {
  $("#rdConn").onchange = () => {
    st.connId = Number($("#rdConn").value) || null;
    const c = st.conns.find(x => Number(x.id) === st.connId);
    savePrefs();
    if (c) st.db = Number(c.db_index) || 0;
    loadDbs(true);
  };
  $("#rdCheck").onclick = () => pageCheck();
  $("#rdReloadAll").onclick = () => loadDbs(true);
  $("#rdToTools").onclick = () => { location.hash = "#/tools"; };
  $("#rdScan").onclick = () => { st.match = $("#rdMatch").value.trim() || "*"; scan(true); };
  $("#rdMatch").addEventListener("keydown", e => { if (e.key === "Enter") { st.match = e.target.value.trim() || "*"; scan(true); } });
  $("#rdMore").onclick = () => scan(false);
  $("#rdNewKey").onclick = () => newKeyOpen();
}

/* ---------- 启动 / 连接 ---------- */
function loadPrefs() {
  try {
    const raw = localStorage.getItem("ah_rd_prefs");
    if (raw) return JSON.parse(raw);
  } catch (e) { }
  return {};
}
function savePrefs() {
  try { localStorage.setItem("ah_rd_prefs", JSON.stringify({ connId: st.connId, db: st.db })); } catch (e) { }
}

async function boot() {
  const r = await api("/api/redis/connections");
  if (!r || r.ok === false) {
    detailMsg(`连接名单没读到：${(r && r.error) || "接口没回"}`, true);
    return;
  }
  st.conns = r.connections || [];
  const sel = $("#rdConn");
  sel.innerHTML = st.conns.length
    ? st.conns.map(c => `<option value="${c.id}">${esc(c.name)}（${esc(c.host)}:${esc(c.port)}）</option>`).join("")
    : `<option value="">（还没有连接）</option>`;
  if (!st.conns.length) {
    $("#rdConnInfo").textContent = "去「工具箱 → Redis 连接维护」登记一个实例";
    $("#rdDbTree").innerHTML = `<div class="empty">没有连接</div>`;
    $("#rdKeyList").innerHTML = `<div class="empty">没有连接</div>`;
    $("#rdDetail").innerHTML = `<div class="empty">先去工具箱登记 Redis 连接（口令加密落盘，不会回显）</div>`;
    return;
  }
  const prefs = loadPrefs();
  const openId = window.__rdOpenConn ? Number(window.__rdOpenConn) : null;
  window.__rdOpenConn = null;
  let id = openId || prefs.connId;
  if (!st.conns.some(c => Number(c.id) === Number(id))) id = Number(st.conns[0].id);
  st.connId = Number(id);
  sel.value = String(st.connId);
  const c = st.conns.find(x => Number(x.id) === st.connId);
  if (prefs.connId === st.connId && prefs.db != null) st.db = Number(prefs.db);
  else st.db = Number(c && c.db_index) || 0;
  // 默认全部折叠（用户点单）：不替用户挑一个连上，中间与右边先空着，等双击
  st.openConn = null;
  st.keyspace = {};
  drawConnTree();
  $("#rdConnInfo").textContent = "";
  if (openId) { pickConn(Number(openId)); return; }      // 从工具箱「打开」进来的：点名了这一家，直接展开
  $("#rdKeyList").innerHTML = `<div class="empty">双击左边一个数据源，展开它的分区</div>`;
  renderDetailIdle();
}

/* 左栏＝数据源树（与 SQL 台左边同一形态）：一个数据源一张卡，默认全部折叠。
   单击＝只选中这张卡（一圈虚框，不连）；双击＝连这一家并展开它下面的分区（db0…dbN），再双击收起。
   库列表只对展开着的那一个读（读库要连一次实例），别的卡片只显示名字与地址。
   当前连着的那家蓝底，当前库在分区里再标一次。 */
function drawConnTree() {
  const box = $("#rdDbTree");
  if (!box) return;
  if (!st.conns.length) { box.innerHTML = `<div class="empty">没有连接</div>`; return; }
  const loaded = Number(st.openConn) === Number(st.connId);
  box.innerHTML = st.conns.map(c => {
    const id = Number(c.id);
    const on = id === Number(st.connId) && !!st.openConn;
    const open = id === Number(st.openConn);
    const dbs = open && loaded
      ? `<div class="rd-ds-dbs">${Array.from({ length: st.dbs }, (_, i) => {
          const n = st.keyspace["db" + i];
          return `<button class="rd-db${i === st.db ? " on" : ""}" data-db="${i}" title="db${i}${n == null ? "" : "：" + n + " 个键"}">
            <span class="rd-db-n">db${i}</span><span class="rd-db-c">${n == null ? "" : n}</span></button>`;
        }).join("")}</div>`
      : (open ? `<div class="rd-ds-dbs"><div class="empty">读库列表…</div></div>` : "");
    return `<div class="rd-ds${on ? " on" : ""}" data-card="${id}">
      <div class="rd-ds-h" data-conn="${id}" title="双击：连这一家并展开它的分区（db0…dbN）；再双击收起。单击只是选中这张卡。${esc(c.host)}:${esc(c.port)}">
        <span class="rd-ds-caret">${open ? "▾" : "▸"}</span>
        <span class="rd-ds-name">${esc(c.name)}</span>
        <span class="rd-ds-type">${esc(c.host)}</span>
      </div>${dbs}</div>`;
  }).join("");
  const focus = String(st.focusConn || "");
  $$(".rd-ds", box).forEach(cd => cd.classList.toggle("focus", cd.dataset.card === focus));
  $$(".rd-ds-h", box).forEach(h => h.onclick = () => {
    st.focusConn = h.dataset.conn;                       // 只改 class，不重画 innerHTML：重画会把鼠标下的节点换掉，双击的第二下就落空
    $$(".rd-ds", box).forEach(cd => cd.classList.toggle("focus", cd.dataset.card === h.dataset.conn));
  });
  $$(".rd-ds-h", box).forEach(h => h.ondblclick = () => {
    const id = Number(h.dataset.conn);
    if (id === Number(st.connId) && id === Number(st.openConn)) { st.openConn = null; drawConnTree(); return; }   // 再双击收起，不换连接
    pickConn(id);
  });
  $$("[data-db]", box).forEach(b => b.onclick = () => {
    st.db = Number(b.dataset.db);
    savePrefs();
    drawConnTree();
    scan(true);
  });
}

/** 换到另一个数据源：回到它登记的默认库，分区展开，key 列表与右边详情清空再读。 */
function pickConn(id) {
  const c = st.conns.find(x => Number(x.id) === Number(id));
  if (!c) return;
  st.connId = Number(id);
  st.openConn = st.connId;
  st.keyspace = {};
  st.keys = []; st.cursor = "0"; st.selected = null; st.detail = null;
  renderDetailIdle();
  $("#rdKeyList").innerHTML = `<div class="empty">读 key…</div>`;
  $("#rdKeyCount").textContent = ""; $("#rdScanStat").textContent = "";
  const prefs = loadPrefs();
  st.db = Number(prefs.connId) === st.connId && prefs.db != null ? Number(prefs.db) : (Number(c.db_index) || 0);
  savePrefs();
  drawConnTree();
  loadDbs(true);
}

async function pageCheck() {
  if (!st.connId) return;
  toast("体检中…");
  const r = await api(`/api/redis/connections/${st.connId}/check`, null, "POST");
  if (r && r.ok) toast("✓ " + (r.product || "连通") + " · " + (r.databases || "?") + " 个库");
  else toast("✗ " + ((r && r.error) || "连不上"), true);
}

async function loadDbs(scanAfter) {
  if (!st.connId) return;
  const my = ++st.seq;
  const conn = st.connId;
  drawConnTree();                                  // 先画出「读库列表…」那一张卡
  const r = await api(`/api/redis/dbs?connId=${conn}`);
  if (my !== st.seq || conn !== st.connId) return; // 期间换了数据源：这份回包不是现在这一家的
  if (!r || r.ok === false) {
    $("#rdConnInfo").textContent = "";
    const box = $("#rdDbTree");
    const err = box.querySelector(".rd-ds-dbs");
    if (err) err.innerHTML = `<div class="box err">${esc((r && r.error) || "库列表没读到")}</div>`;
    detailMsg((r && r.error) || "库列表没读到", true);
    return;
  }
  st.dbs = Number(r.databases) || 16;
  st.keyspace = r.keyspace || {};
  if (st.db >= st.dbs) st.db = 0;
  const cur = st.conns.find(x => Number(x.id) === Number(conn));
  $("#rdConnInfo").textContent = `${cur ? cur.name : "当前连接"} · ${st.dbs} 个库`;
  $("#rdDbHint").textContent = `${st.conns.length} 个连接`;
  drawConnTree();
  if (scanAfter) scan(true);
}

/* ---------- 扫 key ---------- */
async function scan(reset) {
  if (!st.connId) return;
  if (reset) { st.cursor = "0"; st.keys = []; st.selected = null; renderDetailIdle(); }
  const my = ++st.loadSeq;
  const btn = $("#rdMore");
  if (btn) btn.disabled = true;
  if (reset) $("#rdKeyList").innerHTML = `<div class="empty">读 key…</div>`;
  const r = await api("/api/redis/keys", {
    connId: st.connId, db: st.db, cursor: reset ? "0" : st.cursor,
    match: st.match, count: 200,
  });
  if (my !== st.loadSeq) return;
  if (btn) btn.disabled = false;
  if (!r || r.ok === false) {
    $("#rdKeyList").innerHTML = `<div class="box err">${esc((r && r.error) || "key 没读到")}</div>`;
    $("#rdMore").hidden = true;
    $("#rdScanStat").textContent = "";
    return;
  }
  const seen = new Set(st.keys.map(k => k.key));
  (r.keys || []).forEach(k => { if (!seen.has(k.key)) { seen.add(k.key); st.keys.push(k); } });
  st.cursor = r.cursor || "0";
  drawKeyList();
  $("#rdMore").hidden = st.cursor === "0";
  $("#rdScanStat").textContent = `已列 ${st.keys.length} 个${st.cursor === "0" ? "（到底了）" : ""} · 模式 ${st.match}`;
  $("#rdDbLabel").textContent = "db" + st.db;
  if (reset && st.keys.length) openKey(st.keys[0].key, false);
  if (reset && !st.keys.length) {
    $("#rdDetail").innerHTML = `<div class="empty">这个库里没有匹配「${esc(st.match)}」的 key</div>`;
  }
}

function drawKeyList() {
  const box = $("#rdKeyList");
  if (!box) return;
  $("#rdKeyCount").textContent = st.keys.length ? `（本次已列 ${st.keys.length}）` : "";
  if (!st.keys.length) {
    box.innerHTML = `<div class="empty">没有匹配的 key</div>`;
    return;
  }
  box.innerHTML = st.keys.map(k => `<button class="rd-krow${k.key === st.selected ? " on" : ""}" data-key="${esc(k.key)}" title="${esc(k.key)}">
    <span class="rd-kname">${esc(k.key)}</span>
    <span class="rd-kmeta">${typeBadge(k.type)}<span class="rd-ttl">${esc(fmtTtl(Number(k.ttl)))}</span></span>
  </button>`).join("");
  $$("[data-key]", box).forEach(b => b.onclick = () => openKey(b.dataset.key, false));
}

/* ---------- 看一个 key ---------- */
function renderDetailIdle() {
  const d = $("#rdDetail");
  if (d) d.innerHTML = `<div class="empty">在中间点一个 key 看它的值</div>`;
  st.detail = null;
}

async function openKey(key, keepHex) {
  if (!st.connId || key == null) return;
  st.selected = key;
  drawKeyList();
  if (!keepHex) st.hex = false;
  const my = ++st.seq;
  $("#rdDetail").innerHTML = `<div class="empty">读键值…</div>`;
  const r = await api(`/api/redis/key?connId=${st.connId}&db=${st.db}&key=${encodeURIComponent(key)}`);
  if (my !== st.seq) return;
  if (!r || r.ok === false) {
    st.detail = null;
    $("#rdDetail").innerHTML = `<div class="box err">${esc((r && r.error) || "键值没读到")}</div>`;
    toast((r && r.error) || "键值没读到", true);
    return;
  }
  st.detail = r;
  if (r.binary) st.hex = true;
  refreshKeyMeta(r);
  drawDetail();
}

/** 详情读完顺手把中间列表里那一行的类型/TTL 对齐，免得「右边说永久、左边还写着 30 秒」 */
function refreshKeyMeta(d) {
  const k = st.keys.find(x => x.key === d.key);
  if (!k) return;
  k.type = d.type;
  k.ttl = d.ttl;
  drawKeyList();
}

function drawDetail() {
  const d = st.detail;
  const host = $("#rdDetail");
  if (!d || !host) return;
  if (d.type === "none") {
    host.innerHTML = `<div class="box err">这个键已经不在了（可能被别人删了）。</div>`;
    return;
  }
  const ttl = Number(d.ttl);
  const head = `
    <div class="rd-keyhead">
      <span class="rd-keyname" title="${esc(d.key)}">${esc(d.key)}</span>
      ${typeBadge(d.type)}
      <span class="muted small">TTL <b>${esc(fmtTtl(ttl))}</b></span>
      <span class="muted small">${esc(d.sizeLabel || "")}${d.memory != null ? ` · ${fmtBytes(d.memory)}` : ""}</span>
      <span class="rd-sp"></span>
      <button class="ghost mini" data-rdk="reload">重载键值</button>
      <button class="ghost mini" data-rdk="rename">重命名</button>
      <button class="ghost mini danger" data-rdk="delete">删除</button>
    </div>
    <div class="rd-ttlbar">
      <span class="muted small">过期</span>
      <input id="rdTtl" type="number" min="1" step="1" placeholder="${ttl > 0 ? ttl : "永久"}" value="${ttl > 0 ? ttl : ""}">
      <span class="muted small">秒</span>
      <button class="ghost mini" data-rdk="ttl">应用</button>
      <button class="ghost mini" data-rdk="persist">设为永久</button>
      <span class="muted small">（-1＝永久；改 TTL 不影响值）</span>
    </div>`;
  let body = "";
  if (d.type === "string") body = stringHtml(d);
  else if (d.type === "hash") body = hashHtml(d);
  else if (d.type === "list") body = listHtml(d);
  else if (d.type === "set") body = setHtml(d);
  else if (d.type === "zset") body = zsetHtml(d);
  else if (d.type === "stream") body = streamHtml(d);
  else body = `<div class="empty">暂不支持在界面里查看 ${esc(d.type)} 类型</div>`;
  host.innerHTML = head + body;
  bindDetail(d);
}

function fmtBytes(n) {
  n = Number(n) || 0;
  if (n < 1024) return n + " B";
  if (n < 1024 * 1024) return (n / 1024).toFixed(1) + " KB";
  return (n / 1024 / 1024).toFixed(2) + " MB";
}

function stringHtml(d) {
  if (d.tooLarge) {
    return `<div class="rd-note">这个值是 ${esc(d.sizeLabel || "")}，超过 2 MB，不在页面里展开（防止把浏览器拖死）。要看的话请在命令行用 GET 或另存。</div>`;
  }
  const binary = !!d.binary;
  const val = binary || st.hex ? (d.hex || "") : (d.value == null ? "" : d.value);
  return `
    <div class="rd-tools">
      <label class="rd-chk"><input type="checkbox" id="rdHex" ${st.hex ? "checked" : ""} ${binary ? "disabled" : ""}> HEX</label>
      <span class="muted small">${binary ? "这个值不是 UTF-8 文本，固定按 HEX 显示与保存" : "HEX 打开时按十六进制编辑；关闭时按文本编辑"}</span>
      <span class="rd-sp"></span>
      <span class="muted small" id="rdStrStat">${esc(d.sizeLabel || "")}</span>
      <button class="ghost mini" id="rdSaveStr">保存</button>
    </div>
    <textarea id="rdStrVal" class="rd-strval" spellcheck="false">${esc(val)}</textarea>`;
}

function hashHtml(d) {
  const rows = (d.fields || []).map((f, i) => `<tr data-i="${i}">
    <td><input class="rd-in" data-f="field" value="${esc(f.field)}"></td>
    <td><input class="rd-in rd-in-wide" data-f="value" value="${esc(f.value)}"></td>
    <td class="rd-actcell"><button class="ghost mini" data-f="save">保存</button><button class="ghost mini" data-f="del">删除</button></td>
  </tr>`).join("");
  return `${d.truncated ? `<div class="rd-note">只展开前 ${COLL_SHOWN} 个字段（共 ${d.total} 个），未展开的不会被动。` : ""}
    <div class="rd-collbar"><input id="rdNewField" class="rd-in" placeholder="新字段"><input id="rdNewFieldVal" class="rd-in rd-in-wide" placeholder="值"><button class="ghost mini" id="rdAddField">＋ 添加字段</button></div>
    <div class="rd-tablewrap"><table class="rd-table rd-coll">
      <tr><th style="width:30%">字段</th><th>值</th><th style="width:120px"></th></tr>
      ${rows || `<tr><td colspan="3" class="empty">空 hash</td></tr>`}
    </table></div>
    <div class="muted small">共 ${d.total == null ? (d.fields || []).length : d.total} 个字段；改字段名后点「保存」＝新增新字段并删掉旧字段。</div>`;
}

function listHtml(d) {
  const rows = (d.items || []).map(it => `<tr data-i="${it.index}">
    <td class="rd-idx">${it.index}</td>
    <td><input class="rd-in rd-in-wide" data-f="value" value="${esc(it.value)}"></td>
    <td class="rd-actcell"><button class="ghost mini" data-f="save">保存</button><button class="ghost mini" data-f="del">删除</button></td>
  </tr>`).join("");
  return `${d.truncated ? `<div class="rd-note">只展开前 ${COLL_SHOWN} 行（共 ${d.total} 行），未展开的不会被动。</div>` : ""}
    <div class="rd-collbar"><input id="rdNewItem" class="rd-in rd-in-wide" placeholder="新元素"><button class="ghost mini" id="rdPushLeft">⬅ 左插</button><button class="ghost mini" id="rdPushRight">右插 ➡</button></div>
    <div class="rd-tablewrap"><table class="rd-table">
      <tr><th style="width:70px">#</th><th>值</th><th style="width:120px"></th></tr>
      ${rows || `<tr><td colspan="3" class="empty">空 list</td></tr>`}
    </table></div>
    <div class="muted small">共 ${d.total == null ? (d.items || []).length : d.total} 个元素；删除按「第一次出现的那个值」删一条。</div>`;
}

function setHtml(d) {
  const members = d.members || [];
  const rows = members.map((m, i) => `<tr data-i="${i}">
    <td><input class="rd-in rd-in-wide" data-f="member" value="${esc(m)}"></td>
    <td class="rd-actcell"><button class="ghost mini" data-f="save">改为此值</button><button class="ghost mini" data-f="del">删除</button></td>
  </tr>`).join("");
  return `${d.truncated ? `<div class="rd-note">只展开前 ${COLL_SHOWN} 个成员（共 ${d.total} 个）。</div>` : ""}
    <div class="rd-collbar"><input id="rdNewMember" class="rd-in rd-in-wide" placeholder="新成员"><button class="ghost mini" id="rdAddMember">＋ 添加</button></div>
    <div class="rd-tablewrap"><table class="rd-table">
      <tr><th>成员</th><th style="width:180px"></th></tr>
      ${rows || `<tr><td colspan="2" class="empty">空 set</td></tr>`}
    </table></div>
    <div class="muted small">共 ${d.total == null ? members.length : d.total} 个成员；「改为此值」＝删掉原成员再添加新值（不会动同名的别的成员）。</div>`;
}

function zsetHtml(d) {
  const members = d.members || [];
  const rows = members.map((m, i) => `<tr data-i="${i}">
    <td><input class="rd-in rd-in-wide" data-f="member" value="${esc(m.member)}"></td>
    <td style="width:130px"><input class="rd-in" data-f="score" type="number" step="any" value="${esc(m.score)}"></td>
    <td class="rd-actcell"><button class="ghost mini" data-f="save">保存</button><button class="ghost mini" data-f="del">删除</button></td>
  </tr>`).join("");
  return `${d.truncated ? `<div class="rd-note">只展开前 ${COLL_SHOWN} 个成员（共 ${d.total} 个）。</div>` : ""}
    <div class="rd-collbar"><input id="rdNewZMember" class="rd-in rd-in-wide" placeholder="新成员"><input id="rdNewZScore" class="rd-in" type="number" step="any" value="0" style="width:120px"><button class="ghost mini" id="rdAddZMember">＋ 添加</button></div>
    <div class="rd-tablewrap"><table class="rd-table">
      <tr><th>成员</th><th>分数</th><th style="width:120px"></th></tr>
      ${rows || `<tr><td colspan="3" class="empty">空 zset</td></tr>`}
    </table></div>
    <div class="muted small">共 ${d.total == null ? members.length : d.total} 个成员；改成员名后保存＝加新成员并删旧成员，分数可以随时改。</div>`;
}

function streamHtml(d) {
  const rows = (d.entries || []).map(e => `<tr>
    <td class="rd-mono">${esc(e.id)}</td>
    <td>${(e.fields || []).map(f => `<div class="rd-sfield"><b>${esc(f.field)}</b>${esc(f.value)}</div>`).join("")}</td>
  </tr>`).join("");
  return `${d.truncated ? `<div class="rd-note">只展开前 ${(d.entries || []).length} 条（共 ${d.total} 条）。stream 在这里只读。</div>` : ""}
    <div class="rd-tablewrap"><table class="rd-table">
      <tr><th style="width:170px">ID</th><th>字段</th></tr>
      ${rows || `<tr><td colspan="2" class="empty">空 stream</td></tr>`}
    </table></div>
    <div class="muted small">共 ${d.total == null ? (d.entries || []).length : d.total} 条；stream 只读，不在这里增删。</div>`;
}

const COLL_SHOWN = 5000;

/* ---------- 详情里的动作 ---------- */
function bindDetail(d) {
  $$("[data-rdk]", $("#rdDetail")).forEach(b => {
    const a = b.dataset.rdk;
    if (a === "reload") b.onclick = () => openKey(d.key, true);
    else if (a === "rename") b.onclick = () => renameOpen(d.key);
    else if (a === "delete") b.onclick = () => deleteKey(d.key);
    else if (a === "ttl") b.onclick = () => setTtl(d.key, true);
    else if (a === "persist") b.onclick = () => setTtl(d.key, false);
  });
  if (d.type === "string" && !d.tooLarge) {
    const hex = $("#rdHex"), ta = $("#rdStrVal");
    if (hex) hex.onchange = () => {
      st.hex = hex.checked;
      ta.value = st.hex ? (d.hex || "") : (d.value == null ? "" : d.value);
    };
    $("#rdSaveStr").onclick = () => saveString(d.key);
    if (ta) ta.addEventListener("keydown", e => {
      if ((e.ctrlKey || e.metaKey) && (e.key === "s" || e.key === "S")) { e.preventDefault(); saveString(d.key); }
    });
  }
  if (d.type === "hash") bindHash(d);
  if (d.type === "list") bindList(d);
  if (d.type === "set") bindSet(d);
  if (d.type === "zset") bindZset(d);
}

function valOf(tr, f) {
  const el = tr.querySelector(`[data-f="${f}"]`);
  return el ? el.value : "";
}

function bindHash(d) {
  $$("tr[data-i]", $("#rdDetail")).forEach(tr => {
    const oldField = d.fields[Number(tr.dataset.i)] ? d.fields[Number(tr.dataset.i)].field : "";
    const save = tr.querySelector('[data-f="save"]'), del = tr.querySelector('[data-f="del"]');
    if (save) save.onclick = () => hashOp("set", valOf(tr, "field"), valOf(tr, "value"), oldField, d.key);
    if (del) del.onclick = () => hashOp("del", oldField, null, null, d.key);
  });
  const add = $("#rdAddField");
  if (add) add.onclick = () => {
    const f = $("#rdNewField").value, v = $("#rdNewFieldVal").value;
    if (!f) { toast("字段名不能为空", true); return; }
    hashOp("set", f, v, null, d.key);
  };
}

function bindList(d) {
  $$("tr[data-i]", $("#rdDetail")).forEach(tr => {
    const idx = Number(tr.dataset.i);
    const save = tr.querySelector('[data-f="save"]'), del = tr.querySelector('[data-f="del"]');
    if (save) save.onclick = () => listOp("set", idx, valOf(tr, "value"), d.key);
    if (del) del.onclick = () => listOp("rem", idx, null, d.key);
  });
  const l = $("#rdPushLeft"), r = $("#rdPushRight");
  if (l) l.onclick = () => { const v = $("#rdNewItem").value; listOp("pushLeft", null, v, d.key); };
  if (r) r.onclick = () => { const v = $("#rdNewItem").value; listOp("pushRight", null, v, d.key); };
}

function bindSet(d) {
  $$("tr[data-i]", $("#rdDetail")).forEach(tr => {
    const old = d.members[Number(tr.dataset.i)];
    const save = tr.querySelector('[data-f="save"]'), del = tr.querySelector('[data-f="del"]');
    if (save) save.onclick = () => {
      const nv = valOf(tr, "member");
      if (nv === old) { toast("值没变"); return; }
      setOp("rem", old, d.key, () => setOp("add", nv, d.key));
    };
    if (del) del.onclick = () => setOp("rem", old, d.key);
  });
  const add = $("#rdAddMember");
  if (add) add.onclick = () => {
    const v = $("#rdNewMember").value;
    if (v === "") { toast("成员不能为空", true); return; }
    setOp("add", v, d.key);
  };
}

function bindZset(d) {
  $$("tr[data-i]", $("#rdDetail")).forEach(tr => {
    const m = d.members[Number(tr.dataset.i)];
    const save = tr.querySelector('[data-f="save"]'), del = tr.querySelector('[data-f="del"]');
    if (save) save.onclick = () => {
      const nm = valOf(tr, "member"), sc = Number(valOf(tr, "score"));
      if (nm !== m.member) zsetOp("rem", m.member, null, d.key, () => zsetOp("add", nm, sc, d.key));
      else zsetOp("add", nm, sc, d.key);
    };
    if (del) del.onclick = () => zsetOp("rem", m.member, null, d.key);
  });
  const add = $("#rdAddZMember");
  if (add) add.onclick = () => {
    const m = $("#rdNewZMember").value, s = Number($("#rdNewZScore").value);
    if (m === "") { toast("成员不能为空", true); return; }
    if (!Number.isFinite(s)) { toast("分数要是数字", true); return; }
    zsetOp("add", m, s, d.key);
  };
}

/* ---------- 写请求 ---------- */
const keyBody = (key) => ({ connId: st.connId, db: st.db, key });

async function saveString(key) {
  const d = st.detail;
  if (!d) return;
  const val = $("#rdStrVal").value;
  const r = await api("/api/redis/key/string", { ...keyBody(key), value: val, hex: !!st.hex });
  done(r);
}

async function hashOp(action, field, value, oldField, key) {
  const r = await api("/api/redis/key/hash", { ...keyBody(key), action, field, value, oldField });
  done(r);
}

async function listOp(action, index, value, key) {
  const r = await api("/api/redis/key/list", { ...keyBody(key), action, index, value });
  done(r);
}

async function setOp(action, member, key, after) {
  const r = await api("/api/redis/key/set", { ...keyBody(key), action, member });
  if (r && r.ok && after) { after(); return; }
  done(r);
}

async function zsetOp(action, member, score, key, after) {
  const r = await api("/api/redis/key/zset", { ...keyBody(key), action, member, score });
  if (r && r.ok && after) { after(); return; }
  done(r);
}

function done(r) {
  if (!r || r.ok === false) { toast((r && r.error) || "操作失败", true); return; }
  toast("✓ " + (r.message || "已保存"));
  if (st.selected) openKey(st.selected, true);
}

async function setTtl(key, apply) {
  let body = { ...keyBody(key), seconds: null };
  if (apply) {
    const v = Number($("#rdTtl").value);
    if (!Number.isFinite(v) || v <= 0) { toast("过期秒数要大于 0；要永久请点「设为永久」", true); return; }
    body.seconds = v;
  }
  const r = await api("/api/redis/key/expire", body);
  done(r);
}

async function deleteKey(key) {
  if (!await ahConfirm(`删除 key「${key}」？值会一起没有，不能撤销。`)) return;
  const r = await api("/api/redis/key/delete", keyBody(key));
  if (!r || r.ok === false) { toast((r && r.error) || "删除失败", true); return; }
  toast("✓ 已删除");
  st.selected = null;
  st.detail = null;
  scan(true);
}

/* ---------- 重命名 / 新建：自己的小弹屏 ---------- */
function renameOpen(key) {
  const m = modal(`<h3>重命名 key</h3>
    <label class="rd-mlab">新名字<input id="rdRnVal" class="rd-in" spellcheck="false" value="${esc(key)}"></label>
    <div class="muted small">新名字已被占用时不会动原来的键。</div>
    <div class="rd-mfoot"><button class="ghost mini" id="rdRnCancel">取消</button><button class="ghost mini" id="rdRnOk">改名</button></div>`);
  const inp = $("#rdRnVal", m);
  inp.focus(); inp.select();
  $("#rdRnCancel", m).onclick = () => m.remove();
  const go = async () => {
    const nv = inp.value.trim();
    if (!nv) { toast("新名字不能为空", true); return; }
    const r = await api("/api/redis/key/rename", { ...keyBody(key), newKey: nv });
    if (!r || r.ok === false) { toast((r && r.error) || "改名失败", true); return; }
    m.remove();
    toast("✓ 已改名");
    st.selected = nv;
    await scan(true);
    openKey(nv, false);
  };
  $("#rdRnOk", m).onclick = go;
  inp.addEventListener("keydown", e => { if (e.key === "Enter") go(); });
}

function newKeyOpen() {
  const m = modal(`<h3>新建 key <span class="muted small">db${st.db}</span></h3>
    <div class="rd-mgrid">
      <label class="rd-mlab">类型<select id="rdNkType" class="rd-in">
        <option value="string">string</option><option value="hash">hash</option>
        <option value="list">list</option><option value="set">set</option>
        <option value="zset">zset</option><option value="stream">stream</option>
      </select></label>
      <label class="rd-mlab">键名<input id="rdNkKey" class="rd-in" spellcheck="false" placeholder="user:1:name"></label>
      <label class="rd-mlab" id="rdNkFieldLab" hidden>字段名<input id="rdNkField" class="rd-in" placeholder="field"></label>
      <label class="rd-mlab" id="rdNkMemberLab" hidden>成员<input id="rdNkMember" class="rd-in" placeholder="member"></label>
      <label class="rd-mlab" id="rdNkScoreLab" hidden>分数<input id="rdNkScore" class="rd-in" type="number" step="any" value="0"></label>
      <label class="rd-mlab">值<input id="rdNkValue" class="rd-in" placeholder="第一个值"></label>
      <label class="rd-mlab">TTL（秒，可留空）<input id="rdNkTtl" class="rd-in" type="number" min="1" step="1"></label>
    </div>
    <div class="muted small">Redis 不能建「空」的集合类型，所以第一个值/字段是必填的；建完可以在右边继续加。</div>
    <div class="rd-mfoot"><button class="ghost mini" id="rdNkCancel">取消</button><button class="ghost mini" id="rdNkOk">创建</button></div>`, "rd-modal-sm");
  const type = $("#rdNkType", m), val = $("#rdNkValue", m);
  const sync = () => {
    const t = type.value;
    $("#rdNkFieldLab", m).hidden = !(t === "hash" || t === "stream");
    $("#rdNkMemberLab", m).hidden = t !== "zset";
    $("#rdNkScoreLab", m).hidden = t !== "zset";
    val.placeholder = t === "string" ? "字符串值（可空）" : (t === "hash" || t === "stream" ? "第一个字段的值" : "第一个成员/元素");
  };
  type.onchange = sync; sync();
  $("#rdNkCancel", m).onclick = () => m.remove();
  $("#rdNkOk", m).onclick = async () => {
    const key = $("#rdNkKey", m).value.trim();
    if (!key) { toast("键名不能为空", true); return; }
    const ttlRaw = $("#rdNkTtl", m).value.trim();
    const body = {
      ...keyBody(key), type: type.value, value: val.value,
      field: $("#rdNkField", m).value, member: $("#rdNkMember", m).value,
      score: type.value === "zset" ? Number($("#rdNkScore", m).value) : null,
      ttlSeconds: ttlRaw === "" ? null : Number(ttlRaw),
    };
    const r = await api("/api/redis/key/create", body);
    if (!r || r.ok === false) { toast((r && r.error) || "创建失败", true); return; }
    m.remove();
    toast("✓ 已创建");
    st.match = "*";
    $("#rdMatch").value = "*";
    await scan(true);
    openKey(key, false);
  };
  $("#rdNkKey", m).focus();
}

/* ---------- 详情区的小提示 ---------- */
function detailMsg(msg, err) {
  const d = $("#rdDetail");
  if (!d) return;
  d.innerHTML = `<div class="box ${err ? "err" : ""}">${esc(msg)}</div>`;
}

/* ==================== 登记 ==================== */
window.AgentHubViews = window.AgentHubViews || {};
window.AgentHubViews.redis = { enter: enter };
window.AgentHubToolbox = window.AgentHubToolbox || [];
window.AgentHubToolbox.push(() => mountConnections());

})();
