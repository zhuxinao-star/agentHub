/* ==================== AgentHub · SQL 台（独立页面 / 独立脚本） ====================
   从 PreFlight 的「SQL 台」整体迁来，页面与脚本都独立：本文件不读 app.js 的任何函数，
   $.esc/api/toast/modal 各带一份；菜单入口 window.SQLConsole.enter()，数据源维护
   window.SQLConsole.mountDatasources() 挂在「工具箱」下。前端这些能力一条都没少：
   手写语句 / 查询·过程·函数三形态 / 多页签各带数据源与形态 / 库型骨架 / 绑定值与出参方向 /
   多语句整批 / 危险语句逐字确认 / 结果表排序与列注释 / 「这一格」面板与全文补取 /
   编译错误按行定位 / 拉对象源码 / 表结构与改表 / 对象名·列·函数提示 / 方言 / 业务错误码定位 /
   服务器与本地 SQL 文件 / 执行留痕。
   与 PreFlight 的差别只有三处：接口换成 AgentHub 的 /api/sq/*；没有项目归属与只读账号这一档；
   弹屏、提示、toast 用自己的类名（AgentHub 的 .modal 是遮罩本身，混用会套两层）。 */
(function () {
"use strict";

/* ---------- 平台前缀：/hub 下 /api 与静态资源都带前缀，独立运行原样 ---------- */
const SQ_BASE = (location.pathname === "/hub" || location.pathname.startsWith("/hub/")) ? "/hub" : "";
const sqAsset = (p) => SQ_BASE + "/web/" + p;
const sqApi = (u) => (SQ_BASE && typeof u === "string" && u.startsWith("/api/")) ? SQ_BASE + u : u;

/* ---------- 基础 ---------- */
const $ = (s, root) => (root || document).querySelector(s);
const esc = s => String(s ?? "").replace(/[&<>"']/g, c => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));

/* ==================== 搜索历史（SQL 台 Ctrl+F／文件编辑页 Ctrl+F／全局搜索共用） ====================
   每个搜索框记最近 15 条，存在 localStorage（按 key 分开）；光标点进/聚焦输入框时在它下面列出最近记录，
   点一条直接填进去并触发搜索；Esc 或点别处收起。挂 body 固定定位，避免被弹层/浮条的 overflow 裁掉。 */
window.AHHist = (() => {
  const PREFIX = "agenthub.hist.";
  const MAX = 15;
  const load = key => {
    try {
      const a = JSON.parse(localStorage.getItem(PREFIX + key) || "[]");
      return Array.isArray(a) ? a.filter(x => typeof x === "string" && x.trim()).slice(0, MAX) : [];
    } catch (e) { return []; }
  };
  const save = (key, arr) => { try { localStorage.setItem(PREFIX + key, JSON.stringify(arr.slice(0, MAX))); } catch (e) { /* 隐私模式写不进：只是不留历史 */ } };
  const add = (key, val) => {
    const v = String(val == null ? "" : val).trim();
    if (!v) return;
    const a = load(key).filter(x => x !== v);
    a.unshift(v);
    save(key, a);
  };
  const clear = key => { try { localStorage.removeItem(PREFIX + key); } catch (e) { /* 忽略 */ } };
  function attach(input, key, opts) {
    if (!input) return;
    opts = opts || {};
    const maxShow = opts.max || MAX;
    let box = null, items = [], active = -1;
    const ensure = () => {
      if (box) return box;
      box = document.createElement("div");
      box.className = "ah-hist";
      box.hidden = true;
      document.body.appendChild(box);
      box.addEventListener("mousedown", e => {
        e.preventDefault();   // 不让输入框失焦，避免 blur 先把列表收掉
        const row = e.target.closest("[data-hi]");
        if (row) pick(Number(row.dataset.hi));
      });
      return box;
    };
    const place = () => {
      const r = input.getBoundingClientRect();
      const w = Math.max(r.width, 240);
      const left = Math.max(6, Math.min(r.left, innerWidth - w - 8));
      box.style.left = Math.round(left) + "px";
      box.style.top = Math.round(r.bottom + 2) + "px";
      box.style.width = Math.round(w) + "px";
    };
    const hide = () => { if (box) box.hidden = true; active = -1; };
    const escHtml = s => String(s).replace(/[&<>"]/g, c => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;" }[c]));
    const paint = (allShown) => {
      const typedRaw = (input.value || "").trim();
      if (opts.onlyEmpty && typedRaw) { hide(); return; }
      const all = load(key);
      if (!all.length) { hide(); return; }
      const typed = allShown ? "" : typedRaw;   // 聚焦/点击时列最近 15 条；打字时按当前词过滤
      items = (typed ? all.filter(x => x.toLowerCase().includes(typed.toLowerCase())) : all).slice(0, maxShow);
      if (!items.length) { hide(); return; }
      ensure();
      box.innerHTML = `<div class="ah-hist-h"><span>最近搜索（${items.length}）</span><button type="button" class="ah-hist-clr">清空</button></div>`
        + items.map((x, i) => `<div class="ah-hist-it${i === active ? " cur" : ""}" data-hi="${i}" title="${escHtml(x)}">${escHtml(x.length > 90 ? x.slice(0, 90) + "…" : x)}</div>`).join("");
      box.hidden = false;
      place();
      const clr = box.querySelector(".ah-hist-clr");
      if (clr) clr.onmousedown = e => { e.preventDefault(); e.stopPropagation(); clear(key); hide(); };
    };
    const markActive = () => {
      if (!box || box.hidden) return;
      box.querySelectorAll(".ah-hist-it").forEach((el, i) => el.classList.toggle("cur", i === active));
    };
    const pick = i => {
      const v = items[i];
      if (v == null) return;
      input.value = v;
      hide();
      try { input.focus(); input.setSelectionRange(v.length, v.length); } catch (e) { /* 忽略 */ }
      if (typeof opts.onPick === "function") opts.onPick(v);
      else input.dispatchEvent(new Event("input", { bubbles: true }));
    };
    const show = () => { active = -1; paint(true); };
    input.addEventListener("focus", show);
    input.addEventListener("click", show);
    input.addEventListener("input", () => {
      active = -1;
      if (opts.onlyEmpty) { if ((input.value || "").trim()) hide(); else paint(true); }
      else paint(false);
    });
    input.addEventListener("keydown", e => {
      if (!box || box.hidden) return;
      if (e.key === "ArrowDown") { e.preventDefault(); active = Math.min(items.length - 1, active + 1); markActive(); }
      else if (e.key === "ArrowUp") { e.preventDefault(); active = Math.max(0, active - 1); markActive(); }
      else if (e.key === "Enter" && active >= 0) { e.preventDefault(); e.stopImmediatePropagation(); pick(active); }
      else if (e.key === "Escape") { e.preventDefault(); e.stopPropagation(); hide(); }
    }, true);
    input.addEventListener("blur", () => setTimeout(() => { if (document.activeElement !== input) hide(); }, 120));
    addEventListener("resize", () => { if (box && !box.hidden) place(); });
    input.__ahHist = { add: v => add(key, v), hide, show };
  }
  return { load, add, clear, attach, MAX };
})();
const PAD = n => String(n).padStart(2, "0");
/* AgentHub 本机平台没有「只读账号」这一档：保留这个变量，迁来的四处只读判断原样留着，
   本平台永远不是 viewer（不删人的门，只是这一档永远为假）。 */
const currentUser = { role: "admin" };

/* ---------- 接口 ---------- */
async function api(url, body, method) {
  const hasBody = body !== undefined && body !== null;
  const opt = { method: method || (hasBody ? "POST" : "GET"), headers: {} };
  if (hasBody) { opt.headers["Content-Type"] = "application/json"; opt.body = JSON.stringify(body); }
  const r = await fetch(sqApi(url), opt);
  let j;
  try { j = await r.json(); } catch (e) { j = { ok: false, error: "HTTP " + r.status }; }
  if (!r.ok && !j.error) j.error = "HTTP " + r.status;
  return j;
}

/* ---------- 在飞反馈 ----------
   PreFlight 的 toast 挂在 #toastRoot；AgentHub 没有这个容器，这里自带一个（类名 sq-toast）。 */
function toast(msg, err) {
  let root = document.getElementById("sqToastRoot");
  if (!root) { root = document.createElement("div"); root.id = "sqToastRoot"; document.body.appendChild(root); }
  const t = document.createElement("div");
  t.className = "sq-toast" + (err ? " err" : "");
  t.textContent = String(msg == null ? "" : msg);
  root.appendChild(t);
  setTimeout(() => { if (t.parentNode) t.remove(); }, err ? 5200 : 3200);
}

/* ---------- 弹屏 ----------
   返回的是遮罩（与 PreFlight 一致：m.querySelector / m.remove 都按遮罩用）。
   类名 sq-modal-mask / sq-modal，避开 AgentHub 自己的 .modal（那里 .modal 就是遮罩）。 */
function modal(html, cls) {
  const mask = document.createElement("div");
  mask.className = "sq-modal-mask";
  // 关闭统一钉在弹屏右上角（内容再长也不用滚到底部找关闭）；面板本身照旧内部滚动
  mask.innerHTML = `<div class="sq-modal-wrap"><div class="sq-modal${cls ? " " + cls : ""}">${html}</div>`
    + `<button type="button" class="sq-modal-x" title="关闭" aria-label="关闭">✕</button></div>`;
  mask.addEventListener("click", e => { if (e.target === mask) mask.remove(); });
  const bx = mask.querySelector(".sq-modal-x");
  if (bx) bx.onclick = () => mask.remove();
  document.body.appendChild(mask);
  fitControls(mask);
  return mask;
}

/* ---------- 页内确认 / 输入框 ----------
   桌面客户端里原生 confirm/prompt 弹不出来（点了没反应）：保存、覆盖、删除会静默失败。
   这里改成页内弹屏，返回 Promise；Enter＝确定、Esc＝取消，点遮罩＝取消。 */
function csConfirm(msg, opt) {
  const o = opt || {};
  return new Promise(resolve => {
    let done = false;
    const m = modal(`<h3>${esc(o.title || "确认")}</h3>
      <div class="mb" style="white-space:pre-wrap;line-height:1.7">${esc(msg)}</div>
      <div class="actions"><button class="ghost" data-cs-no>${esc(o.cancelText || "取消")}</button>
        <button class="${o.danger ? "danger" : ""}" data-cs-yes>${esc(o.yesText || "确定")}</button></div>`);
    const fin = v => { if (done) return; done = true; document.removeEventListener("keydown", onKey, true); m.remove(); resolve(v); };
    const onKey = e => {
      if (e.key === "Escape") { e.preventDefault(); fin(false); }
      else if (e.key === "Enter") { e.preventDefault(); fin(true); }
    };
    m.querySelector("[data-cs-no]").onclick = () => fin(false);
    m.querySelector("[data-cs-yes]").onclick = () => fin(true);
    m.addEventListener("click", e => { if (e.target === m) fin(false); });
    document.addEventListener("keydown", onKey, true);
    setTimeout(() => { const b = m.querySelector("[data-cs-yes]"); if (b) b.focus(); }, 30);
  });
}

/** 存到服务器的文件名输入（页内弹屏，替代原生 prompt）：确定返回文件名，取消返回 null。
 *  err 是上一趟后端回的错误，原样摆回弹屏里——名字不合规时不用从头再点一遍。 */
function csAskFileName(def, err) {
  return new Promise(resolve => {
    let done = false;
    const m = modal(`<h3>存到服务器</h3>
      <label>文件名（汉字/字母/数字/下划线/连字符，以 .sql 结尾）</label>
      <input id="csNameInput" value="${esc(def || "query.sql")}" spellcheck="false" autocomplete="off">
      <div class="hint">存到服务器的 data/sql_files/：换浏览器、重启服务都在；服务器上已有同名文件时会先问你。</div>
      <div id="csNameErr" class="hint" style="color:var(--red);min-height:18px">${esc(err || "")}</div>
      <div class="actions"><button class="ghost" data-cs-no>取消</button><button data-cs-yes>存</button></div>`);
    const inp = m.querySelector("#csNameInput"), errEl = m.querySelector("#csNameErr");
    const fin = v => { if (done) return; done = true; document.removeEventListener("keydown", onKey, true); m.remove(); resolve(v); };
    const submit = () => {
      const name = (inp.value || "").trim();
      if (!name) { errEl.textContent = "文件名不能为空：给一个以 .sql 结尾的名字"; inp.focus(); return; }
      if (!/\.sql$/i.test(name)) { errEl.textContent = "必须以 .sql 结尾（例如 query.sql）"; inp.focus(); return; }
      fin(name);
    };
    const onKey = e => {
      if (e.key === "Escape") { e.preventDefault(); fin(null); }
      else if (e.key === "Enter") { e.preventDefault(); submit(); }
    };
    m.querySelector("[data-cs-no]").onclick = () => fin(null);
    m.querySelector("[data-cs-yes]").onclick = submit;
    m.addEventListener("click", e => { if (e.target === m) fin(null); });
    document.addEventListener("keydown", onKey, true);
    setTimeout(() => { inp.focus(); const cut = inp.value.length - 4; inp.setSelectionRange(0, cut > 0 ? cut : inp.value.length); }, 30);
  });
}

/* AgentHub 的 .badge 是红点计数，不是状态药丸：状态徽标用 sq-badge 这一套。 */
const badge = (text, cls) => `<span class="sq-badge sq-b-${cls || "gray"}">${esc(text)}</span>`;

/* ---------- 悬停说明 ----------
   迁来的说明全在 data-tip 上（结果列的全名/全注释/为什么没注释这类数据自带说明也走它）。
   AgentHub 没有 PreFlight 的 NAV_TIPS/BTN_TIPS 补词表与两个总开关，这里只认 data-tip。 */
function tipTextFor(el) { return (el && el.dataset && el.dataset.tip) || ""; }
function tipBox() {
  let el = document.getElementById("sqTip");
  if (!el) { el = document.createElement("div"); el.id = "sqTip"; document.body.appendChild(el); }
  return el;
}
function tipHtml(txt) {
  const i = txt.indexOf("：");
  return i > 0 && i <= 24 ? `<b>${esc(txt.slice(0, i))}</b>${esc(txt.slice(i + 1))}` : esc(txt);
}
let tipOwner = null;
function hideTip() { tipOwner = null; const el = document.getElementById("sqTip"); if (el) el.classList.remove("on"); }
document.addEventListener("mouseover", e => {
  const el = e.target && e.target.closest ? e.target.closest("[data-tip]") : null;
  if (el === tipOwner) return;     // 在同一个 owner 的子元素之间移动：说明继续摆着，不闪
  hideTip();                        // 移到任何别的地方（包括没有说明的元素）：旧的先关掉
  if (!el) return;
  const txt = tipTextFor(el);
  if (!txt) return;
  const box = tipBox();
  box.innerHTML = tipHtml(txt);
  box.classList.add("on");
  const r = el.getBoundingClientRect();
  const x = Math.max(8, Math.min(r.left, innerWidth - box.offsetWidth - 8));
  const y = r.bottom + 6 + box.offsetHeight > innerHeight - 8 ? Math.max(8, r.top - box.offsetHeight - 6) : r.bottom + 6;
  box.style.left = x + "px";
  box.style.top = y + "px";
  tipOwner = el;
});
document.addEventListener("mouseout", e => {
  if (!tipOwner) return;
  if (tipOwner.contains(e.target) && !(e.relatedTarget && tipOwner.contains(e.relatedTarget))) hideTip();
});
addEventListener("scroll", hideTip, true);
addEventListener("resize", hideTip);


const CELL_TIP_MIN = 40;
const cellTd = (v, cell) => {
  if (v === null || v === undefined) return `<td class="nullv" title="NULL 不是一个值，也没有可复制的内容">NULL</td>`;
  const s = String(v);
  const c = cell || {};
  return `<td class="cs-cell" data-col="${esc(c.col || "")}" data-row="${Number(c.row) || 0}"`
    + (c.oc ? ` data-oc="${esc(c.oc)}"` : "")
    + (s.length > CELL_TIP_MIN ? ` data-tip="${esc(s)}"` : "")
    + ` onclick="pickCell(this)">${esc(s)}</td>`;
};

/** 全站时间显示的唯一出口：认不出的原样返回，绝不编造一个时间 */

function fmtLocal(d) {
  return `${d.getFullYear()}-${PAD(d.getMonth() + 1)}-${PAD(d.getDate())} ${PAD(d.getHours())}:${PAD(d.getMinutes())}:${PAD(d.getSeconds())}`;
}

const TA_CEIL = 900, SEL_MIN = 320, SEL_MAX = 900;
function fitTextarea(t) {
  if (!t) return;
  /* 固定框高的那一档（「这一格」面板）不参与随内容长高：那一格装的是库里几万字的原文，
     撑到 900px 会把结果表顶出屏幕、还照样看不全——固定高度 + 框内滚动才是对的。 */
  if (t.dataset.taFixed === "1") return;
  /* 用户拖过之后浏览器会改写 style.height，和上次程序设的值对不上 → 高度从此交还给用户。
     （不用 pointerup 判定：拖动把手是浏览器原生行为，页面收不到 pointerup，上一版就是这么把拖动吃掉的） */
  if (t.dataset.taSet && t.style.height !== t.dataset.taSet + "px") {
    t.dataset.taManualH = "1";
    t.style.overflowY = "auto";
    return;
  }
  if (t.dataset.taManualH === "1") return;
  const lines = (t.value.match(/\n/g) || []).length + 1;
  if (t.dataset.taLines === String(lines) && t.style.height) return;   // 行内编辑：不重新量
  t.dataset.taLines = String(lines);
  const floor = t.dataset.taFloor || (t.dataset.taFloor = String(parseFloat(getComputedStyle(t).minHeight) || 200));
  const ceil = +(t.dataset.taCeil || TA_CEIL);          // 只读预览这类框可用 data-ta-ceil 单独收短
  t.style.height = "auto";
  const need = t.scrollHeight + 2;
  const h = Math.max(floor, Math.min(need, ceil));
  t.style.height = h + "px";
  t.dataset.taSet = String(h);
  t.style.overflowY = need > ceil ? "auto" : "hidden";
}
function fitControls(root) {
  const r = root || document;
  r.querySelectorAll("textarea").forEach(fitTextarea);
  r.querySelectorAll("select").forEach(fitSelect);
}
let _probe;
function fitSelect(s) {
  // 小控件不参与"按最长选项加宽"：绑定表在窄列里，撑到 320px 会把整张表顶出横向滚动
  if (s.closest(".pager") || s.closest(".pbbar") || s.closest(".cs-bind") || s.classList.contains("jump")
    || s.classList.contains("cp-charset")) return;
  const opts = [...s.options];
  if (!opts.length) return;
  const texts = opts.map(o => o.textContent.trim());
  const sig = texts.reduce((a, t) => a + t.length, 0) + ":" + texts.length;
  if (s.dataset.selSig === sig) return;               // 选项没变就不重测；变了（含异步灌入）自动重测
  s.dataset.selSig = sig;
  _probe ||= Object.assign(document.createElement("span"),
    { style: "position:absolute;left:-9999px;top:0;white-space:pre;visibility:hidden;display:inline-block" });
  if (!_probe.isConnected) document.body.appendChild(_probe);
  _probe.style.font = getComputedStyle(s).font;
  _probe.textContent = texts.join("\n");              // 一次写入一次读取：整块量出行宽最大者
  const avail = s.parentElement ? s.parentElement.clientWidth : 0;
  const want = Math.min(SEL_MAX, Math.max(SEL_MIN, _probe.offsetWidth + 40));
  s.style.minWidth = Math.max(SEL_MIN, avail ? Math.min(want, avail) : want) + "px";
}


function bindSites(sql) {
  const out = [];
  let inStr = false;
  for (let i = 0; i < sql.length; i++) {
    const ch = sql[i];
    if (inStr) {
      if (ch === "'") { if (sql[i + 1] === "'") i++; else inStr = false; }
    } else if (ch === "'") inStr = true;
    else if (ch === "?") out.push(i);
  }
  return out;
}

function frameScope(f) { return f.scope || (f.path ? "object" : "statement"); }

/** 行号超出框里全文时不许硬摆一个空行：说清取不到、以及为什么取不到。 */
function stmtLineText(lines, n) {
  const t = lines[n - 1];
  if (t !== undefined) return t;
  return `（框里取不到第 ${n} 行：这条语句全文只有 ${lines.length} 行，或执行完又改过文本）`;
}

function renderDiag(r, body) {
  const d = r.diag || {};
  const chain = d.chain || [], frames = d.frames || [];
  const objFrames = frames.filter(f => frameScope(f) === "object");
  const stmtFrames = frames.filter(f => frameScope(f) !== "object");
  let h = "";
  if (chain.length > 1) {
    h += `<label class="f mt">驱动回传的完整报错链 · ${chain.length} 条（按驱动给的原顺序，未重排）</label>
      <div class="mt" style="font-family:monospace;font-size:12px;line-height:1.7" data-diag="chain">${chain.map(x => `<div>${esc(x)}</div>`).join("")}</div>`;
  }
  if (objFrames.length) {
    h += `<label class="f mt">库里对象里的位置 · ${objFrames.length} 处（对象名与行号都来自上面那串原话）</label>
      <div class="tbl-scroll"><table><tr><th>对象</th><th style="width:64px">行号</th><th style="width:160px">取源码</th><th>驱动原话</th></tr>
      ${objFrames.map(f => `<tr><td><code>${esc(f.path || "（顶层调用：对象名没回传）")}</code></td>
        <td>${Number(f.line) || 0}</td>
        <td>${f.path ? `<button class="ghost small" data-env="${Number(body.envId) || 0}" data-path="${esc(f.path)}"
            data-line="${Number(f.line) || 0}" onclick="pullSrc(this)">🔍 取这一行的源码</button>` : `<span class="muted">—</span>`}</td>
        <td class="wrap muted" style="font-size:11px">${esc(f.raw || "")}</td></tr>`).join("")}</table></div>
      <div data-diag="src" class="mt"></div>
      <div class="muted mt" style="font-size:12px">栈帧按驱动回传的顺序列出（Oracle 一般把离报错点最近的那条放在前面）；
        【🔍 取这一行的源码】会拿这个环境的连接向库里补发一条只读 SELECT，不点就不发。</div>`;
  }
  if (stmtFrames.length) {
    const lines = String(body.sql == null ? "" : body.sql).split(/\r?\n/);
    h += `<label class="f mt">本次这条语句的第几行 · ${stmtFrames.length} 处（位置说的是语句框里这段文本，不是过程内部）</label>
      <div class="tbl-scroll"><table><tr><th style="width:64px">行号</th><th style="width:320px">框里这一行</th><th>驱动原话</th></tr>
      ${stmtFrames.map(f => { const n = Number(f.line) || 0;
        return `<tr><td>${n}${lines[n - 1] === undefined ? "" : " ←"}</td>
          <td class="wrap"><code style="font-size:12px">${esc(stmtLineText(lines, n))}</code></td>
          <td class="wrap muted" style="font-size:11px">${esc(f.raw || "")}</td></tr>`; }).join("")}</table></div>
      <div class="muted mt" style="font-size:12px">这一档不向库里补发查询：库里没有对应对象可查，报错的就是你刚送进去这条语句的第 N 行，
        照着上面那一行改完直接重跑。</div>`;
  }
  if (!frames.length && !r.ok) {
    h += `<div class="muted mt">这个驱动没回传可解析的位置——上面那串里既认不出 <code>at "对象名", line N</code> 这种库内栈帧，
      也认不出 <code>第 N 行</code> / <code>ORA-06550: line N</code> 这种语句行号，所以定位不到具体哪一行，没有可补的位置。
      ${chain.length ? "驱动给的就是上面这一整串原话。" : "驱动只给了那一句主错。"}</div>`;
  }
  const vals = body.values || [];
  if (vals.length) {
    h += `<label class="f mt">这次送进库的绑定值 · ${vals.length} 位（按 ? 出现顺序；出参位为空是正常的，那一位在库里由过程回写）</label>
      <div class="tbl-scroll"><table><tr><th style="width:64px">第几 ?</th><th>值</th></tr>
      ${vals.map((v, i) => `<tr><td>${i + 1}</td><td class="wrap"><code>${esc(v == null ? "" : String(v))}</code>${
        v == null || v === "" ? ` <span class="muted">（空）</span>` : ""}</td></tr>`).join("")}</table></div>`;
  }
  return h;
}
/**
 * 第 26 轮：库执行成功 ≠ 过程成功。过程把异常吞进 WHEN OTHERS 后自己回错误码，驱动只会说"执行成功"，
 * 行号在那一刻就没有产生。判定与定位全在后端一处（BizErrorScanner / SourceLocatorService），
 * 这里只如实转述：④ 结果区与执行记录详情共用下面两个函数，不各写一套口径。
 */
function bizBadge(value, count) {
  if (value == null || value === "") return "";
  // 状态仍是"通过"（通过率口径不动），橙色标只说明过程内部回了错误码
  return " " + badge(`过程返回错误码 ${value}（${count || 1} 处）`, "amber");
}

/** 命中表 + 只读定位证据。没有业务错误码时整段不出现；白名单被清空时只留一句说明。 */
function renderBiz(r) {
  const biz = r.bizErrors || [];
  if (!biz.length) {
    return (r.bizWhitelist && r.bizWhitelist.length === 0)
      ? `<div class="muted mt">「工具箱 → 数据源维护」里的「业务错误码列名」已被清空，本轮不判定业务错误码（库里执行成功就只报成功）。</div>`
      : "";
  }
  const tbl2 = (head, rows) => `<div class="tbl-scroll"><table><tr>${head.map(h => `<th>${esc(h)}</th>`).join("")}</tr>
    ${rows.map(c => `<tr>${c.map(v => `<td class="wrap">${v}</td>`).join("")}</tr>`).join("")}</table></div>`;
  let h = `<label class="f mt">🔎 报错定位（只读：没有重跑这条过程，也没有向目标库写任何东西）</label>`
    + `<div class="muted" style="font-size:12px">判定用的错误码列名（本轮）：${(r.bizWhitelist || []).map(x => `<code>${esc(x)}</code>`).join("、") || "（空）"}</div>`
    + tbl2(["位置", "列名", "第几行", "值", "同一行带回的错误文本"],
      biz.map(x => [`<b>${esc(x.whereLabel || x.where)}</b>`, `<code>${esc(x.column)}</code>`, x.row,
        `<span style="color:var(--amber);font-weight:600">${esc(x.value)}</span>`,
        x.message ? esc(x.message) : `<span class="muted">（过程没回错误文本列）</span>`]));
  const L = r.locate;
  if (!L) return h + `<div class="muted mt">这次没有定位证据（记录早于本功能，或当时没触发定位）。</div>`;
  const bits = [];
  if ((L.codes || []).length) bits.push(`错误码 ${L.codes.map(c => `<code>${esc(c)}</code>`).join("、")}`);
  if ((L.identifiers || []).length) bits.push(`标识符 ${L.identifiers.map(c => `<code>${esc(c)}</code>`).join("、")}`);
  if (L.objectPath) bits.push(`对象 <code>${esc(L.objectPath)}</code>（${esc(L.pathSource || "")}）`);
  h += `<div class="mt" style="font-size:12px">从错误文本里抽到的线索：${bits.join(" · ") || "无"}
    ${L.dbType ? ` · 库类型 ${esc(L.dbType)}` : ""}${L.tierLabel ? `<br>能力档位：${esc(L.tierLabel)}` : ""}</div>`;
  if ((L.driverLines || []).length) {
    h += `<label class="f mt">库自己回传的行号 · ${L.driverLines.length} 处（这一档才是确定的位置）</label>`
      + tbl2(["对象", "行号"], L.driverLines.map(f => [`<code>${esc(f.path)}</code>`, f.line]));
  }
  const cand = L.candidates || [];
  if (cand.length) {
    h += `<label class="f mt">按报错文本在库内源码里匹配到的候选行 · ${cand.length} 行</label>`
      + tbl2(["行号", "匹配到", "源码原文"],
        cand.map(c => [`<b>${c.line}</b>`, `<code>${esc(c.matchedOn)}</code>`, `<code style="font-size:12px">${esc(c.text)}</code>`]))
      + `<div class="muted mt" style="font-size:12px">${esc(L.lineNote || "")}${L.scannedLines ? ` （已扫 ${L.scannedLines} 行原文）` : ""}${L.candidateNote ? ` · ${esc(L.candidateNote)}` : ""}</div>`;
  } else {
    h += `<div class="mt" style="color:var(--amber);font-size:12px">拿不到候选行：${esc(L.missing || L.note || "库里没读到可匹配的源码原文")}</div>`
      + (L.lineNote ? `<div class="muted mt" style="font-size:12px">${esc(L.lineNote)}</div>` : "");
  }
  const dict = L.dictionary || [];
  if (dict.length) {
    h += `<label class="f mt">数据字典核对 · ${dict.length} 条（当前账号看得到的范围）</label>`
      + tbl2(["标识符", "核对什么", "命中", "命中的位置"], dict.map(x => [`<code>${esc(x.identifier)}</code>`,
          esc(x.check || ""), x.error ? `<span style="color:var(--red)">查不了</span>` : (x.found || 0) + " 处",
          x.error ? esc(x.error) : ((x.where || []).length ? (x.where || []).map(w => `<code style="font-size:11px">${esc(w)}</code>`).join("<br>") : `<span class="muted">没找到——能执行 ≠ 字典里可见，多半是没授权的别的 schema</span>`)]))
      + `<div class="muted mt" style="font-size:12px">${esc(L.dictionaryNote || "")}</div>`;
  }
  const sqls = L.diagnosticSql || [];
  if (sqls.length) {
    h += `<label class="f mt">${cand.length ? "补充核对" : "拿不到的部分"}：可以拿这几条只读语句到自己的库里跑一遍确认（本系统不会替你执行它们）</label>`
      + sqls.map(s => `<div class="row" style="align-items:flex-start"><pre class="json" style="flex:1;margin:4px 0;max-height:120px">${esc(s)}</pre>
        <button class="ghost small" data-txt="${esc(s)}" onclick="cpSql(this)">复制语句</button></div>`).join("");
  }
  if (L.note && cand.length) h += `<div class="muted mt" style="font-size:12px">${esc(L.note)}</div>`;
  return h;
}

async function cpSql(btn) {
  try {
    await navigator.clipboard.writeText(btn.dataset.txt || "");
    toast("已复制到剪贴板");
  } catch (e) {
    toast("浏览器不让直接复制，请在框里手工选中", true);
  }
}

/** 点按钮才发这一条只读查询：把 ALL_SOURCE 里那一行前后各两行取回来，标出报错那一行 */
async function pullSrc(btn) {
  const envId = Number(btn.dataset.env) || 0, path = btn.dataset.path || "", line = Number(btn.dataset.line) || 0;
  if (!envId || !path) return toast("缺少环境或对象名，没法查", true);
  const box = btn.closest(".card") && btn.closest(".card").querySelector('[data-diag="src"]');
  btn.disabled = true;
  let r;
  try {
    r = await api("/api/db-proc-source?envId=" + envId + "&line=" + line
      + "&path=" + encodeURIComponent(path), null, null, { progress: true });
  } finally {
    btn.disabled = false;   // 请求抛错也要把按钮放开，不然点一次就永久灰掉
  }
  if (!box || !r) return;
  if (!r.ok) {
    box.innerHTML = `<div style="color:var(--red)">✗ ${esc(r.error || "查询失败")}</div>`
      + ((r.chain || []).length > 1 ? `<div class="muted mt" style="font-family:monospace;font-size:12px">`
        + r.chain.map(x => `<div>${esc(x)}</div>`).join("") + `</div>` : "");
    return;
  }
  const ls = r.lines || [], es = r.compileErrors || [];
  box.innerHTML = `<div class="mb"><b>${esc((r.owner ? r.owner + "." : "") + r.name)}</b>
      <span class="muted">· 取第 ${r.line} 行前后各两行（${esc(r.dbType || "")}，只读查询）</span></div>`
    + (ls.length ? `<div class="tbl-scroll"><table><tr><th style="width:64px">行号</th><th style="width:120px">类型</th><th>原文</th></tr>
        ${ls.map(l => `<tr${l.hit ? ` style="background:var(--amber-soft,#fff7e6);font-weight:600"` : ""}>
          <td>${l.line}${l.hit ? " ←" : ""}</td><td class="muted">${esc(l.type)}</td>
          <td class="wrap"><code style="font-size:12px">${esc(l.text)}</code></td></tr>`).join("")}</table></div>` : "")
    + (es.length ? `<label class="f mt">ALL_ERRORS · 这个对象本身编译不过（${es.length} 条）</label>
        <div class="tbl-scroll"><table><tr><th style="width:64px">行</th><th style="width:64px">列</th><th>属性</th><th>消息</th></tr>
        ${es.map(e => `<tr><td>${e.line}</td><td>${e.position}</td><td>${esc(e.attribute || "")}</td>
          <td class="wrap">${esc(e.text || "")}</td></tr>`).join("")}</table></div>` : "")
    + (r.compileErrorsNote ? `<div class="os-how mt">${esc(r.compileErrorsNote)}</div>` : "")
    + (r.nameHow ? `<div class="os-how mt"><b>名字怎么读的：</b>${esc(r.nameHow)}</div>` : "")
    + (r.lineHow ? `<div class="os-how mt"><b>行号来历：</b>${esc(r.lineHow)}</div>` : "")
    + (r.note ? `<div class="muted mt">${esc(r.note)}</div>` : "");
}


function cellHead(text) {
  const m = /^【([^】]{1,240})】/.exec(String(text == null ? "" : text));
  if (!m) return null;
  const head = m[0], body = m[1];
  const t = /全\s*(\d+)\s*(字|字节)/.exec(body);
  return { head, kind: body.split(/[\s，、（(]/)[0], total: t ? Number(t[1]) : null, unit: t ? t[2] : "",
    cut: body.includes("只回前") || body.includes("不回显") || body.includes("未回显") };
}

/** 补取全文要重跑的，就是这一屏刚才发出去的那条语句与那组绑定值：只有一份，不在界面重拼。 */
function cellOwnerBody(owner) {
  const last = owner === "cs" ? window.__csLast : window.__sqlLast;
  return (last && last.body) || null;
}

/** 结果区下沿那一排（第 86 轮）：这一格的复制／取全文／下载、编码、全部直测记录合成一排。
    opts.cell＝有格可点（放这一格那几颗，没点格前是灰的）；opts.hist＝这次执行有留痕（放直测记录）。
    整排不换行，窄了就在这一排里横着滚。列头注释现在只走悬停说明，不再摆「不截断」开关。 */
function cellPanelHtml(owner, opts) {
  const o = opts || {};
  const cell = o.cell !== false;
  const hist = !!o.hist;
  return `<div class="cell-panel" data-cell-panel="${esc(owner)}">
    <textarea class="code cell-ta" data-cp="text" data-ta-fixed="1" readonly spellcheck="false"
      title="点结果里任意一格会换到那一格；按 Esc 收起这一格"></textarea>
    <div class="cp-row">
      <span class="cp-hint muted">${cell ? "点结果里任意一格：可复制／取全文／下载" : ""}</span>
      ${cell ? `<label class="muted cp-wrap" data-tip="折行＝长的一行按框宽绕下来，只用上下滚（读整段文字用这个，默认）。不折行＝原文一行就是一行，超出框宽出现横向滚动条（对缩进、比表格用这个）。">
        <input type="checkbox" data-cp="wrap" checked disabled onchange="cpCellWrap(this)"> 折行</label>
      <button class="ghost small" data-cp-act="copy" disabled data-tip="把这一格的内容整份写进剪贴板（后端回回来的那一份，不含显示截断）"
        onclick="cpCellCopy(this)">📋 复制</button>
      <button class="ghost small" data-cp-act="full" disabled data-tip="向库里补发一条只读 SELECT：按现在的绑定值把这条语句再跑一遍，数到这一行、只取这一列的全文，取完回滚。不是 SELECT／WITH 的语句直接拒绝——重跑就可能改写库里的数据。"
        onclick="cpCellFull(this)">🔽 取全文</button>
      <button class="ghost small" data-cp-act="dl" disabled data-tip="把这一格存成 .txt（存的就是现在这一格：还没取全文之前，存下来的是截断段）"
        onclick="cpCellDownload(this)">⬇ 下载</button>
      <select data-cp="charset" class="cp-charset" disabled data-tip="二进制／BLOB 这一档按哪种字符集解成文字；文本列库里给的就是字符，换它不变。"
        style="margin:0;width:auto;min-width:64px;max-width:92px">
        <option value="UTF-8">UTF-8</option><option value="GBK">GBK</option>
        <option value="ISO-8859-1">ISO-8859-1</option></select>` : ""}
      ${hist ? `<button class="ghost small cp-hist" data-tip="看这一页历史每次执行留在平台库里的直测记录（语句、绑定值、耗时、行数、错误原话）" onclick="openRuns({via:'direct'},'全部直测留痕')">📜 全部直测记录</button>` : ""}
    </div>
  </div>`;
}

/** 点中一格才把这一排的按钮／编码解灰；收起时再灰回去。 */
function cpCellGates(panel, on) {
  if (!panel) return;
  panel.querySelectorAll('[data-cp-act],[data-cp="charset"],[data-cp="wrap"]')
    .forEach(el => { el.disabled = !on; });
}

/** 「这一格」面板现在停靠在结果区下沿（不在表里），结果一重画就得先把上一份摘掉。 */
function cpCellDetach() {
  const p = document.querySelector(".sq-resultbox [data-cell-panel='cs']");
  if (p) p.remove();
  const rb = document.querySelector(".sq-resultbox");
  if (rb) rb.classList.remove("has-cell");
}

/** 收起这一格：只收这一格，那一排（列头注释／留痕）与表格、滚动位置都不动。 */
function cpCellHide(panel) {
  if (!panel) return;
  panel.classList.remove("on");
  cpCellGates(panel, false);
  const ta = panel.querySelector('[data-cp="text"]');
  if (ta) ta.value = "";
  const hint = panel.querySelector(".cp-hint");
  if (hint) hint.textContent = "点结果里任意一格：可复制／取全文／下载";
  const rb = panel.closest(".sq-resultbox");
  if (rb) rb.classList.remove("has-cell");
  document.querySelectorAll(".cs-cell.on").forEach(x => x.classList.remove("on"));
}
function cpCellClose(btn) {
  const panel = btn && btn.closest("[data-cell-panel]");
  cpCellHide(panel);
}
/* 面板上不再摆「✕ 收起」按钮（用户 2026-12-11 要求撤掉）：按 Esc 收起这一格。
   弹屏开着时交给弹屏自己处理 Esc，不抢。 */
document.addEventListener("keydown", e => {
  if (e.key !== "Escape") return;
  const fb = $("#csFindBar");
  if (fb && !fb.hidden) { e.preventDefault(); csFindClose(); return; }   // 查找条开着先关它，别顺手把这一格也收了
  if (document.querySelector(".sq-modal-mask")) return;
  const p = document.querySelector(".sq-resultbox > .cell-panel");
  if (!p || !p.classList.contains("on")) return;
  e.preventDefault();
  cpCellHide(p);
});

function pickCell(td) {
  const card = td.closest(".card");
  const panel = (card && card.querySelector("[data-cell-panel]"))
    || document.querySelector(".sq-resultbox [data-cell-panel='cs']");
  if (!panel) return toast("这一屏没挂上「这一格」面板：重新点一次【▶ 执行】就好（面板跟着结果一起渲染）", true);
  const raw = td.textContent || "";
  const h = cellHead(raw);
  const content = h ? raw.slice(h.head.length) : raw;
  document.querySelectorAll(".cs-cell.on").forEach(x => x.classList.remove("on"));
  td.classList.add("on");            // 面板摆的是哪一格必须看得出来，不然复制了哪格全凭记忆
  panel.dataset.col = td.dataset.col || "";
  panel.dataset.row = td.dataset.row || "0";
  panel.dataset.oc = td.dataset.oc || "";
  panel.dataset.shown = raw;          // 补取回来要和屏幕上这一格核对，核的是这一份，不是已经换过的 textarea
  panel.classList.add("on");
  cpCellGates(panel, true);
  const hint = panel.querySelector(".cp-hint");
  if (hint) hint.textContent = `第 ${td.dataset.row || "?"} 行 · ${td.dataset.col || "?"}`;
  const rb = panel.closest(".sq-resultbox");
  if (rb) rb.classList.add("has-cell");   // 面板一开，结果区自己长高一点，表与这一格都留得下
  panel.querySelector('[data-cp="text"]').value = content;
  cpCellSetWrap(panel);            // 折行口径跟着这个框走，换一格要重新按现在的勾选套上（内容一个字没动）
  /* 这一格是谁不再用文字写出来：表里被点的格子自带高亮（.cs-cell.on），面板里只摆内容与按钮。
     点开一格顺手把全文放进剪贴板（第 57 轮起的老口径，不收回）；自动那一趟不弹提示，免得每次点格都来一句。 */
  copyCellText(panel, true);
}

/** 折行只改这一个框的显示口径，内容一个字没动（剪贴板、下载拿的都是全文）。
    默认折行：几万字的 CLOB 在库里常常就是一行，不折行要横向拖到看不下去——第 59 轮图三那句「要有滚动条」根子在这儿。 */
function cpCellWrap(cb) { cpCellSetWrap(cb.closest("[data-cell-panel]")); }

function cpCellSetWrap(panel) {
  const ta = panel.querySelector('[data-cp="text"]');
  if (!ta) return;
  const on = !!((panel.querySelector('[data-cp="wrap"]') || {}).checked);
  ta.wrap = on ? "soft" : "off";
  ta.style.whiteSpace = on ? "pre-wrap" : "pre";
  ta.style.wordBreak = on ? "break-word" : "normal";
  ta.scrollTop = 0;
}

async function cpCellCopy(btn) { await copyCellText(btn.closest("[data-cell-panel]")); }

async function copyCellText(panel, quiet) {
  const ta = panel.querySelector('[data-cp="text"]');
  const txt = ta.value;
  if (!txt) {
    if (!quiet) toast("这一格是空的（NULL 或后端没回内容），剪贴板没动", true);
    return;
  }
  try {
    await navigator.clipboard.writeText(txt);
    if (!quiet) toast(`已复制 ${txt.length} 字`);
  } catch (e) {
    if (quiet) return;               // 自动复制失败不拦路：面板上的【📋 复制这一格】是显式出口，那一下会照实说
    ta.focus(); ta.select();
    toast("浏览器不让直接写剪贴板：已全选这一格，按 Ctrl+C 就能复制", true);
  }
}

async function cpCellFull(btn) {
  const panel = btn.closest("[data-cell-panel]");
  if (panel.dataset.oc) return toast("出参游标里的一格还不支持补取：要重跑那条过程调用，本系统不替你重跑；屏幕上这一份用【📋 复制这一格】拿", true);
  const body = cellOwnerBody(panel.dataset.cellPanel);
  if (!body || !body.sql) return toast("这一屏的执行请求已经不在内存里（换过页面或刷过）：先重新【▶ 执行】一次再取全文", true);
  const col = panel.dataset.col, row = Number(panel.dataset.row) || 0;
  if (!col) return toast("这一格没带列名：不知道该取哪一列，没向库发任何东西", true);
  btn.disabled = true;
  let r;
  try {
    r = await api("/api/db-cell-full", { envId: body.envId, sql: body.sql, values: body.values || [],
      column: col, row, charset: (panel.querySelector('[data-cp="charset"]') || {}).value || "UTF-8",
      shown: panel.dataset.shown || "" }, null, { progress: true });
  } finally { btn.disabled = false; }
  if (!r) return;
  if (!r.ok) return toast("没取到全文：" + (r.error || "后端没回原因"), true);
  const txt = r.text || "";
  panel.querySelector('[data-cp="text"]').value = txt;
  if (r.rowCheck === "mismatch") toast(`取回来的内容与屏幕上那格对不上，已换进框里：${r.rowCheckNote || ""}`, true);
  else if (r.overCap) toast(`已取到 ${txt.length} 字，但到上限截断了，不是整份`, true);
  else toast(`已取到全文 ${txt.length} 字`);
}

function cpCellDownload(btn) {
  const panel = btn.closest("[data-cell-panel]");
  const txt = panel.querySelector('[data-cp="text"]').value;
  if (!txt) return toast("这一格没有内容可下载（NULL 或只回了口径话）", true);
  const name = ((panel.dataset.col || "cell") + "_第" + (panel.dataset.row || "0") + "行")
    .replace(/[^\w\u4e00-\u9fa5.\-]/g, "_") + ".txt";
  const url = URL.createObjectURL(new Blob([txt], { type: "text/plain;charset=utf-8" }));
  const a = document.createElement("a");
  a.href = url; a.download = name; a.click();
  setTimeout(() => URL.revokeObjectURL(url), 5000);
  toast("已按 " + name + " 存了一份（" + txt.length + " 字）");
}


function objSourceBtnHtml(owner, icon) {
  const tip = "看这个对象的源码：从这条语句里认「在调用谁」（{call 名(…)}、CALL 名(…)、EXEC 名，以及不在通用函数清单里的「名字(」），认出来就向库里补发一条只读 SELECT 取整份源码原文；认不出或认出多个就交回人手点、手填。不重跑过程，也不改库里任何数据。";
  return icon
    ? `<button class="ghost" data-tip="${tip}" onclick="showObjSource('${owner}')">📄</button>`
    : `<button class="ghost" data-tip="${tip}" onclick="showObjSource('${owner}')">📖 看这个对象的源码</button>`;
}

function objSourceEnv(owner) {
  if (owner === "cs") {
    const e = csSelEnv();
    return { id: Number((($("#csEnv") || {}).value) || 0), name: e ? e.name : "（没选数据源）",
      sql: csSqlGet() };
  }
  return { id: 0, name: "（没选数据源）", sql: "" };
}

/**
 * 上一次执行留下的「库里对象里的位置」：行号只有在对象名对得上时才敢拿来标黄，
 * 名字对不上就返回 0（宁可不标，也不把另一个对象的行号摆成「报错行」）。
 */
function lastErrLineFor(owner, r) {
  const last = owner === "cs" ? window.__csLast : window.__sqlLast;
  const frames = ((((last || {}).r || {}).diag || {}).frames || []).filter(f => frameScope(f) === "object" && f.path);
  const full = String((r.owner ? r.owner + "." : "") + (r.name || "")).toUpperCase();
  if (!full) return 0;
  const hit = frames.find(f => {
    const p = String(f.path).toUpperCase();
    return p === full || p.endsWith("." + full) || full.endsWith("." + p);
  });
  return hit ? Number(hit.line) || 0 : 0;
}

async function showObjSource(owner) {
  const env = objSourceEnv(owner);
  if (!env.id) return toast("先选数据源／环境：对象名要到库里查，没连谁就取不了", true);
  if (!(env.sql || "").trim()) return toast("语句框是空的：这一档是从这条语句里认「在调用谁」，框里得先有语句", true);
  const m = modal(`<h3>📖 库内对象源码（只读，不重跑过程）</h3>
    <div class="cs-state"><b>数据源：${esc(env.name)}（#${env.id}）</b>
      <span class="muted" data-os="hint">正按这条语句认对象名，认出来才向库里发查询</span></div>
    <label class="f">对象名（<code>NAME</code> 或 <code>OWNER.NAME</code>；留空＝用语句里认出的那一个）</label>
    <div class="row" style="gap:8px;align-items:center;flex-wrap:wrap">
      <input data-os="path" style="flex:1" placeholder="留空＝用语句里认出的对象名">
      <button class="small" data-os="go">🔁 按这个对象名查</button></div>
    <div class="row mt" style="gap:6px;flex-wrap:wrap" data-os="cands"></div>
    <label class="f mt">本次送进库的语句（认对象名用的就是这一份）</label>
    <pre class="json" style="max-height:120px;white-space:pre-wrap">${esc(env.sql)}</pre>
    <div class="mt" data-os="out"></div>
    <div class="actions"><button class="ghost" data-os="cp">📋 复制源码</button>
      <button class="ghost" data-os="cpn">📋 复制带行号</button>
      ${$("#csSql") ? `<button class="ghost" data-os="tocs">⤓ 发到语句框</button>` : ""}
      <button data-os="close">关闭</button></div>`, "wide");
  const osFetch = async (path) => {
    const hint = m.querySelector('[data-os="hint"]'), out = m.querySelector('[data-os="out"]');
    hint.textContent = "取源码中…（库里只跑一条写死的只读 SELECT）";
    out.innerHTML = `<div class="empty">取源码中…</div>`;
    const r = await api("/api/db-object-source", { envId: env.id, path: path || "", sql: env.sql }, null, { progress: true });
    if (!r) { out.innerHTML = `<div class="result-fail">请求没回来（后端不通或超时），这一趟没拿到任何东西</div>`; hint.textContent = "没取到"; return; }
    // 报错那一行的行号只有对象名对得上才敢标：库里没回 hitLine 时，用上一次执行留下的报错位置补上
    if (r.ok && !r.hitLine) r.hitLine = lastErrLineFor(owner, r);
    paintObjSource(m, r, osFetch);
  };
  m.querySelector('[data-os="go"]').onclick = () => osFetch((m.querySelector('[data-os="path"]') || {}).value || "");
  m.__osFetch = osFetch;   // 候选名字那一排按钮挂在弹框元素上回到这次取数，不另开一条通路
  m.querySelector('[data-os="close"]').onclick = () => m.remove();
  const osSourceNow = () => {
    const cm = window.__osCm;                                   // 弹框里挂着的那个编辑器
    if (cm && cm.getValue && cm.getValue().trim()) return cm.getValue();
    return window.__osText || "";                               // 编辑器没挂成时退回纯文本视图那份
  };
  const osNumberedNow = () => {
    if (window.__osTextNumbered) return window.__osTextNumbered;
    const cm = window.__osCm;
    if (!cm) return "";
    return cm.getValue().split("\n").map((l, i) => String(i + 1).padStart(5) + "  " + l).join("\n");
  };
  const copyOs = async (key, label) => {
    const txt = key === "__osText" ? osSourceNow() : osNumberedNow();
    if (!txt) return toast("现在弹框里还没有源码可复制", true);
    try { await navigator.clipboard.writeText(txt); toast("已复制" + label + " " + txt.length + " 字"); }
    catch (e) {
      // 非安全上下文（如用 IP 访问）没有 navigator.clipboard：退回 execCommand 老路
      const ta = document.createElement("textarea");
      ta.value = txt; ta.style.position = "fixed"; ta.style.opacity = "0";
      document.body.appendChild(ta); ta.select();
      let ok = false;
      try { ok = document.execCommand("copy"); } catch (ignore) {}
      ta.remove();
      toast(ok ? "已复制" + label + " " + txt.length + " 字" : "复制失败：在源码那块拖选后按 Ctrl+C", !ok);
    }
  };
  m.querySelector('[data-os="cp"]').onclick = () => copyOs("__osText", "源码");
  m.querySelector('[data-os="cpn"]').onclick = () => copyOs("__osTextNumbered", "带行号那份");
  const tocs = m.querySelector('[data-os="tocs"]');
  if (tocs) tocs.onclick = () => {
    const txt = osSourceNow();
    if (!txt) return toast("弹框里还没有源码（还没取到）：先取一次再发", true);
    const p = ((m.querySelector('[data-os="path"]') || {}).value || "").trim();
    csPullSourceIntoEditor(txt, p || "对象");
  };
  await osFetch("");
}

function paintObjSource(m, r, osFetch) {
  const hint = m.querySelector('[data-os="hint"]'), out = m.querySelector('[data-os="out"]');
  const cands = m.querySelector('[data-os="cands"]');
  window.__osText = "";
  const names = r.candidates || [];
  cands.innerHTML = names.length
    ? `<span class="muted">这条语句里认出 ${names.length} 个「像调用」的名字，点一下换看哪一个（不点不查）：</span>`
      + names.map(n => `<button class="ghost small" onclick="__osPick(${esc(JSON.stringify(n))})">${esc(n)}</button>`).join("")
    : "";
  if (!r.ok) {
    hint.textContent = "没向库里发任何查询";
    out.innerHTML = `<div class="result-fail">${esc(r.error || "后端没回原因")}</div>`;
    return;
  }
  const ls = r.lines || [];
  hint.textContent = ls.length ? `已取到 ${ls.length} 行原文（只读 SELECT，没重跑过程）` : "库里没回任何源码行";
  const head = `<div class="cs-state"><b><code>${esc((r.owner ? r.owner + "." : "") + (r.name || ""))}</code></b>
      <span>库类型 ${esc(r.dbType || "未认")}</span><span>${esc(r.tierLabel || "")}</span>
      ${r.hitLine ? `<span style="color:var(--amber)">报错行 ${r.hitLine}（下面标黄）</span>` : ""}</div>`
    // 名字按哪种读法取的、行号是谁数的一直摆着：包名.子程序 与 属主.对象名 取到的不是同一份原文；
    // 拿行号对报错行号，库里逐行回的和自己按换行数出来的，可信度差很远
    + (r.nameHow ? `<div class="os-how"><b>名字怎么读的：</b>${esc(r.nameHow)}</div>` : "")
    + (r.lineHow ? `<div class="os-how"><b>行号来历：</b>${esc(r.lineHow)}</div>` : "");
  const errsHtml = (r.compileErrors || []).length
    ? `<label class="f mt">ALL_ERRORS · 这个对象本身编译不过（${r.compileErrors.length} 条）</label>
       <div class="tbl-scroll"><table><tr><th style="width:64px">行</th><th style="width:64px">列</th>
         <th style="width:120px">属性</th><th>消息</th></tr>
       ${r.compileErrors.map(e => `<tr><td>${e.line}</td><td>${e.position}</td>
         <td>${esc(e.attribute || "")}</td><td class="wrap">${esc(e.text || "")}</td></tr>`).join("")}</table></div>`
    : "";
  // 「查不动」不能写成空：那会被读成「这个对象没有编译错误」，而事实是本系统这一档没读到（实测达梦就没有 ALL_ERRORS 这张视图）
  const errsNote = r.compileErrorsNote
    ? `<div class="os-how mt">${esc(r.compileErrorsNote)}</div>` : "";
  if (!ls.length) {
    out.innerHTML = head + `<div class="result-fail mt">${esc(r.missing || "库里没读到这个对象的源码原文")}</div>`
      + errsHtml + errsNote
      + (r.lineNote ? `<div class="muted mt" style="font-size:12px">${esc(r.lineNote)}</div>` : "");
    return;
  }
  const copies0 = osCopies(ls);
  window.__osText = copies0.pure;
  window.__osTextNumbered = copies0.numbered;
  window.__osCm = null;                    // 旧编辑器引用作废：新一份挂上后重设
  out.innerHTML = head + `<div class="os-ed mt" data-os="ed"><div class="empty">编辑器加载中…（第一次打开要取一份本机自带的编辑器，不请求外网）</div></div>`
    + errsHtml + errsNote
    + (r.lineNote ? `<div class="os-how mt">${esc(r.lineNote)}</div>` : "")
    + `<div class="muted mt" style="font-size:12px">这一份是库里数据字典中的原文；【📋 复制源码】贴走的是不带行号的原文，`
    + `【复制带行号】贴的是左边那一栏行号＋原文（对着报错行号说话时用）。改了它并不会改库里的对象——本系统不向你库里写任何东西。</div>`;
  // 报错那个行号在这份原文里找不到时，编辑器里自然哪一行都没标黄——上面 head 里那句「报错行 N」仍在，
  // 所以要把「找不到」这件事说破，否则用户以为是自己眼花（对不上的是行号口径，不是这条报错）。
  const hitIdx = r.hitLine ? ls.findIndex(l => Number(l.line) === Number(r.hitLine)) : -1;
  mountObjEditor(out.querySelector('[data-os="ed"]'), r, ls).then(() => {
    if (r.hitLine && hitIdx < 0) {
      out.querySelector('[data-os="ed"]').insertAdjacentHTML("afterend",
        `<div class="result-fail mt">报错说的第 ${esc(String(r.hitLine))} 行在这份原文里没找到，`
        + `所以哪一行都没标黄——对不上的是行号口径，不是这条报错（见上面「行号来历」）。</div>`);
    }
  });
}
/** 候选名字那排按钮要回到当次弹框的取数函数，挂在全局这一个口子上（弹框同时只开一个）。 */
function __osPick(name) {
  const m = document.querySelector(".sq-modal-mask [data-os='out']");
  const box = m && m.closest(".sq-modal-mask");
  if (!box) return;
  const inp = box.querySelector('[data-os="path"]');
  if (inp) inp.value = name;
  box.__osFetch(name);
}


const PF_CM = {
  base: sqAsset("vendor/codemirror5/"),
  css: ["codemirror.min.css", "addon/fold/foldgutter.min.css", "addon/dialog/dialog.min.css",
        "addon/hint/show-hint.min.css"],
  js: ["codemirror.min.js", "mode/sql/sql.min.js", "addon/edit/matchbrackets.min.js",
      "addon/selection/active-line.min.js", "addon/fold/foldcode.min.js", "addon/fold/foldgutter.min.js",
      "addon/fold/brace-fold.min.js", "addon/search/searchcursor.min.js", "addon/search/search.min.js",
      "addon/dialog/dialog.min.js", "addon/hint/show-hint.min.js"]
};
/** null＝还没试过；promise＝在飞或已加载；"failed"＝试过且取不到（恒显这一句，不许静默降级成「库就这么短」）。 */
window.__pfCm = null;

function pfCmLoad() {
  if (window.__pfCm === "failed") return Promise.reject(new Error("编辑器文件没随包取到"));
  if (window.__pfCm) return window.__pfCm;
  const addCss = href => new Promise(res => {
    const l = document.createElement("link");
    l.rel = "stylesheet"; l.href = href; l.onload = res; l.onerror = res;   // 样式缺了不拦：字照样能看
    document.head.appendChild(l);
  });
  const addJs = href => new Promise((res, rej) => {
    const s = document.createElement("script");
    s.src = href; s.onload = res; s.onerror = () => rej(new Error(href));
    document.head.appendChild(s);
  });
  const p = (async () => {
    for (const c of PF_CM.css) await addCss(PF_CM.base + c);
    for (const j of PF_CM.js) await addJs(PF_CM.base + j);   // 插件挂在 CodeMirror 全局上，必须串行
    if (!window.CodeMirror) throw new Error("CodeMirror 全局没挂上");
    return true;
  })().catch(e => { window.__pfCm = "failed"; throw e; });
  window.__pfCm = p;
  return p;
}

/** 上色方言只按 ⑥ 那张能力表的库类型走，不认驱动名也不认库名。认不出的一律按标准 SQL，并在弹框里说破。 */
function pfCmDialect(dbType) {
  const t = String(dbType || "").toLowerCase();
  const m = { oracle: "text/x-plsql", dm: "text/x-plsql", mysql: "text/x-mysql", tidb: "text/x-mysql",
    "gauss-mysql": "text/x-mysql", sqlserver: "text/x-mssql", opengauss: "text/x-pgsql", sqlite: "text/x-sqlite" };
  return m[t] ? { mode: m[t], label: t, known: true } : { mode: "text/x-sql", label: t || "未识别", known: false };
}

/** 一份原文 → 复制用的两种口径：纯原文（贴回库里能用）与带行号（对着报错行号说话时用）。 */
function osCopies(ls) {
  let pure = "", numbered = "", lastType = null;
  ls.forEach(l => {
    const ty = l.type || "";
    if (ty && ty !== lastType) {
      pure += (pure ? "\n" : "") + `/* ──────── ${ty}${lastType !== null ? "（行号重新从 1 数）" : ""} ──────── */\n`;
      numbered += (numbered ? "\n" : "") + `──────── ${ty}${lastType !== null ? "（行号重新从 1 数）" : ""} ────────\n`;
      lastType = ty;
    }
    pure += (l.text || "") + "\n";
    numbered += String(l.line).padStart(5) + "  " + (l.text || "") + "\n";
  });
  return { pure, numbered };
}

/**
 * 把这一份行挂进编辑器。返回 true＝编辑器接管了这块；false＝已回落成 <pre>（调用方不用再管）。
 * 行号两档：库里逐行回的行号连续（1..N 无缺口、只有一份 TYPE）时直接用编辑器自带序号；
 * 只要对不上（包说明与包体各自从 1 数、或本系统自己数的行号），就改挂自定义槽逐行写库里那个行号——
 * 自带的 1..N 会把「报错第 2410 行」数歪，那是会把用户带进坑里的好看。
 */
async function mountObjEditor(box, r, ls) {
  const copies = osCopies(ls);
  window.__osText = copies.pure;
  window.__osTextNumbered = copies.numbered;
  const hitIdx = r.hitLine ? ls.findIndex(l => Number(l.line) === Number(r.hitLine)) : -1;
  const types = new Set(ls.map(l => l.type || ""));
  const contiguous = types.size <= 1 && ls.every((l, i) => Number(l.line) === i + 1);
  let cmErr = null;
  try { await pfCmLoad(); } catch (e) { cmErr = e; }
  if (!window.CodeMirror) {
    box.innerHTML = `<pre class="json os-pre mt">${ls.map(l => esc(String(l.line).padStart(5) + "  " + (l.text || ""))).join("\n")}</pre>`
      + `<div class="os-how">编辑器没加载成（${esc(String((cmErr && cmErr.message) || "未知"))}：本系统自带的那份 CodeMirror 文件没取到）。`
      + `上面这份是原来的纯文本视图，源码照样看得全、照样能拖选复制——是本机的静态文件缺了，不是库里读不到。</div>`;
    return false;
  }
  const dia = pfCmDialect(r.dbType);
  const cm = window.CodeMirror(box, {
    value: ls.map(l => l.text || "").join("\n"),
    mode: dia.mode, readOnly: true, lineWrapping: false, indentWithTabs: false,
    matchBrackets: true, styleActiveLine: true, foldGutter: contiguous && ls.length > 60,
    gutters: contiguous
      ? (["CodeMirror-linenumbers"].concat(ls.length > 60 ? ["CodeMirror-foldgutter"] : []))
      : (["pf-line"].concat(ls.length > 60 ? ["CodeMirror-foldgutter"] : [])),
    lineNumbers: contiguous,
    viewportMargin: 20,
    extraKeys: { "Ctrl-F": "findPersistent", "Ctrl-G": "findNext", "Shift-Ctrl-G": "findPrev",
      "Ctrl-Alt-F": "replace", "Home": "goLineStart", "End": "goLineEnd" }
  });
  window.__osCm = cm;                       // 弹框里那份编辑器的引用：复制/发到语句框从这里取源码
  if (!contiguous) {
    ls.forEach((l, i) => {
      const el = document.createElement("div");
      el.className = "pf-line-no";
      el.textContent = (l.type && l.type !== (ls[i - 1] || {}).type) ? "·" : String(l.line);
      cm.setGutterMarker(i, "pf-line", el);
    });
  }
  if (hitIdx >= 0) {
    cm.addLineClass(hitIdx, "background", "pf-hit");
    cm.addLineClass(hitIdx, "text", "pf-hit-text");
    cm.setCursor({ line: hitIdx, ch: 0 });
    cm.scrollIntoView({ line: hitIdx, ch: 0 }, 120);
  }
  // 弹框是先挂壳再填内容的：CodeMirror 在隐藏/未定宽时量不准，渲染完补一次 refresh 才不会缩成一列
  cm.refresh();
  setTimeout(() => cm.refresh(), 60);
  box.__cm = cm;
  box.insertAdjacentHTML("afterbegin", `<div class="row ed-bar" style="gap:6px;align-items:center;flex-wrap:wrap">
      <span class="muted">语法着色：${esc(dia.label)}${dia.known ? "" : "（这家不在方言表里，按标准 SQL 上色）"}</span>
      <span class="muted">· ${ls.length} 行 · 行号${contiguous ? "用库里逐行回的那一列" : "逐行写在左边槽里（多份/自数的行号不能靠编辑器自带序号）"}</span>
      <label class="muted" style="margin-left:auto">跳到第</label>
      <input data-os="jump" type="number" min="1" step="1" placeholder="${esc(String(r.hitLine || 1))}" style="width:92px">
      <button class="ghost small" data-os="jumpgo">行</button>
      <span class="muted">Ctrl+F 在本块里找</span></div>`);
  const inp = box.querySelector('[data-os="jump"]'), go = box.querySelector('[data-os="jumpgo"]');
  const jump = () => {
    const want = Number(inp.value || 0);
    if (!want) return toast("跳行要先填一个行号（用库里报错说的那一个）", true);
    const idx = contiguous ? want - 1 : ls.findIndex(l => Number(l.line) === want);
    if (idx < 0) return toast(contiguous
      ? `这份只有 ${ls.length} 行，没有第 ${want} 行` : `左边那一槽里没有第 ${want} 行行号（行号口径看上面「行号来历」）`, true);
    cm.setCursor({ line: idx, ch: 0 });
    cm.scrollIntoView({ line: idx, ch: 0 }, 120);
    inp.value = "";
  };
  go.onclick = jump;
  inp.onkeydown = e => { if (e.key === "Enter") { e.preventDefault(); jump(); } };
  return true;
}


function csRender() {
  const ro = (currentUser || {}).role === "viewer";
  return `
  <div class="sq-page">
    <aside class="sq-side">
      <div class="sq-side-h"><b>数据源</b><span class="sq-sp"></span>
        <button class="ghost small" data-tip="重新取一次数据源清单：在「工具箱 → 数据源维护」里新建或改完之后点这里就能选到，不必切菜单。" onclick="csReloadEnvs()">⟳ 刷新</button>
      </div>
      <select id="csEnv" onchange="csEnvChanged()" style="display:none"><option value="">（数据源列表加载中…）</option></select>
      <div class="sq-ds-list" id="csDsSide"><div class="empty">加载中…</div></div>
    </aside>
    <div class="sq-vsplit" id="csVSplit" title="拖动调左栏宽度（双击恢复默认）"></div>
    <section class="sq-main">
      <div class="sq-top">
        <div class="cs-toolbar">
      <button id="csRunBtn" class="cs-run" data-tip="执行：选中几条就跑几条，不选中跑整框。快捷键 F8。" onclick="csRun(this)">▶</button>
      <button id="csExplainBtn" class="ghost small" data-tip="执行计划（F5）：取选中的那一条查询（没选中＝整框），自动另开一页摆计划。只看计划、不执行语句；只认 SELECT／WITH 开头的查询，绑定值与 ▶ 同一张绑定表。" onclick="csExplain()">📊 计划</button>
      <label class="cs-tgl" data-tip="提交更改：默认勾＝执行后 COMMIT（真落库）；取消勾＝执行完回滚、库里不留痕（仅管理员）。"><input type="checkbox" id="csCommit" checked onchange="csPaintState()"><span>⤴</span></label>
      <label class="cs-tgl" data-tip="带出列中文注释：在同一条连接上多查一次字典视图，给结果集每一列带出注释。"><input type="checkbox" id="csNotes" checked onchange="csPaintState()"><span>🏷</span></label>
      <span class="cs-sep"></span>
      <select id="csMode" onchange="csModeChanged()" title="形态：查询＝普通预编译；存储过程／函数＝CallableStatement（出参位先注册再回读，填了值就是 INOUT，留空是纯 OUT）。">
        <option value="query">查询</option>
        <option value="procedure">存储过程</option>
        <option value="function">函数</option></select>
      <button class="ghost small" data-tip="按库型填骨架：从后端那份六库矩阵（GET /api/sql-console/dialects）取这一家库、这一种形态的语法骨架填进下面的框——尖括号里是要你自己填的占位，不是从任何库里学到的真实表名。框里已经有内容会先问你一句。"
        onclick="csFillSkeleton()">🧱</button>
      <span class="cs-sep"></span>
      <button class="ghost small" data-tip="按库里说的读一次参数：向库里补发一条只读 SELECT 读参数签名（Oracle/达梦 ALL_ARGUMENTS，MySQL 系 INFORMATION_SCHEMA.PARAMETERS，SQL Server sys.parameters，openGauss pg_proc），把绑定表的「方向／出参类型」按库里说的填好。切数据源/形态时自动读一次，这颗是手工再读。"
        onclick="csLoadSig('手工点的')">📡</button>
      <button class="ghost small" data-tip="重取对象名：重新向这条数据源取一次对象名清单（表／视图／同义词，只读字典，库里刚建的表靠这个就能看到）。进程内缓存 10 分钟过期，平时不用点；系统对象（字典账号的表）按库里的口径剔除，悬停这颗看本次的原话。" onclick="csObjectsLoad(true)">⟳</button>
      <button class="ghost small" data-tip="按光标前的词查库：本地缓存被上限截断或对象太多时用——拿光标前那个词向库里问一次 LIKE（最多 200 条）并进清单。每次请求新开一条连接，别当自动补全用。" onclick="csObjPrefix()">🔎</button>
      <button class="ghost small" data-tip="函数／过程清单：写语句时和普通词一起提示（只到名字／属主／种类，参数签名仍是【📡 读签名】那一条事实）。第一次用到才向库里问一次，问完落进平台库，24 小时内都读这一份，到期或点这一颗才回库。sqlite 没有这类对象，会恒显「这一家没这东西」；substr/to_char 这类内建函数不是库对象，走浏览器自带的方言名单（零请求）。" onclick="csRoutinesLoad(true)">ƒ ⟳</button>
      <span class="cs-sep"></span>
      <button class="ghost small" data-tip="折叠光标所在那一块：BEGIN…END、IF…END IF、LOOP…END LOOP、CASE…END CASE，DECLARE／CREATE 过程·函数·触发器跟着自己的 BEGIN 一起折（行号右边那颗 ▾ 也能点）。没有可折的块会照实说。" onclick="csFoldHere()">▾</button>
      <button class="ghost small" data-tip="全部折叠：把语句框里认得出的块一层层都折起来，先看骨架再逐块展开看。" onclick="csFoldAll()">⇊</button>
      <button class="ghost small" data-tip="展开全部：把语句框里折起来的块全部摊开（一个块都不留）。" onclick="csUnfoldAll()">⇈</button>
      <button class="ghost small" id="csFmtBtn" data-tip="格式化：按 Oracle / PL/SQL 规则整理语句——关键字、数据类型、函数名大写，子句换行，2 空格缩进；字符串、注释、绑定变量原样保留。有选中只格式化选中那一段，没选中格式化整框。快捷键 Ctrl+Shift+F。只改编辑框，按 ▶ 才会执行。" onclick="csFormatSql()">格式化</button>
      <span class="cs-sep"></span>
      <button class="ghost" data-tip="打开本地 .sql / .txt 文件" onclick="$('#csFileIn').click()">📂</button>
      <input type="file" id="csFileIn" accept=".sql,.txt" style="display:none;width:0" onchange="csFileLocal(this)">
      <button class="ghost" id="csFileSaveBtn" ${ro ? "disabled title=\"只读账号不能保存（打开与下载可以）\"" : "data-tip=\"保存：从哪里打开就保存在哪里——服务器文件写回服务器那份（覆盖前先问）；本地文件经浏览器下载回同名；新写的没有来源会先指路。\""} onclick="csFileSave()">💾</button>
      <button class="ghost" id="csFileSaveSrvBtn" ${ro ? "disabled title=\"只读账号不能存到服务器\"" : "data-tip=\"存到服务器：另存一份到服务器（名字冲突会先问你）。\""} onclick="csFileSaveServer()">☁</button>
      <select id="csFileSel" onchange="csFilePaintState()" style="min-width:96px;max-width:150px" title="服务器上的 .sql 文件清单"><option value="">服务器文件（…）</option></select>
      <button class="ghost" data-tip="打开服务器上选中的那份" onclick="csFileOpenServer()">📖</button>
      <button class="ghost" id="csFileDelBtn" ${ro ? "disabled title=\"只读账号不能删除服务器文件\"" : "data-tip=\"删除服务器上选中的那份（会先问你一句）。\""} onclick="csFileDel()">🗑</button>
      <span class="cs-sep"></span>
      ${objSourceBtnHtml("cs", true)}
      <span id="csSigState" class="muted cs-stat"></span>
    </div>
        <div class="cs-state" id="csCapRow" style="display:none">
          <span id="csCap" class="muted" style="font-size:12px"></span></div>
        <div class="cs-state" id="csStateRow" style="display:none">
          <span id="csObjState"></span>
          <span id="csColState"></span></div>
      </div>
      <div class="row mt sq-sheets-row" id="csSheets" style="gap:6px;align-items:center;flex-wrap:wrap"></div>
      <div class="sq-editor-wrap" id="csEditorWrap">
        <div class="cs-findbar" id="csFindBar" hidden>
          <b class="cs-fb-title">查找与替换</b>
          <input type="text" id="csFindQ" placeholder="查找（Enter＝下一处，Shift+Enter＝上一处）" autocomplete="off" spellcheck="false">
          <input type="text" id="csFindR" placeholder="替换为（留空＝删掉）" autocomplete="off" spellcheck="false">
          <label class="muted"><input type="checkbox" id="csFindCase"> 区分大小写</label>
          <span class="cs-fb-count" id="csFindCount">共 0 处</span>
          <button class="ghost small" id="csFindPrev" title="上一处（Shift+Enter）">↑</button>
          <button class="ghost small" id="csFindNext" title="下一处（Enter）">↓</button>
          <button class="ghost small" id="csFindOne" title="替换当前这一处；当前没选中匹配时先跳到下一处">替换</button>
          <button class="ghost small" id="csFindAll" title="把这一份语句里的匹配全部替换（只改编辑框，按 ▶ 才会执行）">全部替换</button>
          <button class="ghost small cs-fb-close" id="csFindClose" title="关闭（Esc）">×</button>
        </div>
        <div class="sq-editor-row">
          <div class="cs-outline" id="csOutline" hidden title="这个包体／包头里的过程与函数（从当前语句框的源码扫出来）：点一行直接定位到那个过程的定义处"></div>
          <div class="cs-outline-split" id="csOutlineSplit" title="拖动调过程大纲的宽度（双击恢复默认）"></div>
          <div class="sq-editor-host" id="csEditorHost">
            <textarea id="csSql" class="code" placeholder="SELECT * FROM 表名 WHERE id = ?" oninput="csUserEdited()"
              onkeydown="if(event.shiftKey&&event.ctrlKey&&(event.key==='F'||event.key==='f')){event.preventDefault();csFormatSql();}"
              ondblclick="csShapeGrabWord()" onclick="if(event.detail===3)csShapeTripleFire()"></textarea>
          </div>
        </div>
      </div>
      <div id="csSqlHint" class="sq-sqlhint" style="font-size:12px"></div>
      <div class="sq-binds">
        <label class="f" id="csBindsLabel" title="选中几条就跑几条，不选中跑整框；？按出现顺序逐位绑定，单引号里的 ？ 不算">绑定值 · 执行范围里一个 <code>?</code> 一行</label>
        <div id="csBinds"><div class="empty">执行范围里还没有 <code>?</code>，不需要绑定值</div></div>
      </div>
      <div class="sq-hsplit" id="csHSplit" title="拖动调编辑框／结果区高度（双击恢复默认）"></div>
      <div class="sq-resultbox">
        <div class="sq-sec-h"><b>查询结果</b></div>
        <div class="sq-result-body" id="csResultBody">
          <div class="card" id="csResult" style="display:none"></div>
          <div class="empty" id="csResultEmpty">还没有结果：写语句后点【▶】或按 F8</div>
        </div>
      </div>
    </section>
  </div>`;
}

/** 壳子先出，数据源与能力矩阵并发回填（N41 那条教训：先等请求会把整页挡成白屏）。 */
async function consoleBootstrap() {
  try {
    // 两件事并发取：方言矩阵与数据源清单。各带各的兜底——方言那一路出了岔子，
    // 不许把数据源清单一起拖成「空」（两件事本来互不相干）。
    const [, envR] = await Promise.all([
      csLoadDialects().catch(e => ({ ok: false, error: String((e && e.message) || e) })),
      api("/api/sq/datasources").catch(e => ({ ok: false, error: String((e && e.message) || e) })),
    ]);
    window.__csEnvs = envR.environments || [];
    window.__csEnvErr = envR.ok === false ? (envR.error || "接口回了 ok:false") : "";
  } catch (e) {
    window.__csEnvs = null;
    window.__csEnvErr = "数据源没读到（/api/sq/datasources 不通）：" + e.message;
  }
  if (!$("#csEnv")) return;                       // 期间切去了别的页面：这一份数据不相干了
  csBindDsSide();                                 // 侧栏的点击/双击/过滤只挂一次（重画只换 innerHTML）
  csFillEnvSelect();
  window.__csEnvSel = ($("#csEnv") || {}).value || "";
  csPaintCap();
  csPaintState();
  await csCmInit();     // 编辑器先挂上再灌语句：灌早了只落进 textarea，CM 一挂就把内容顶成空框（挂不上也不堵，两个口回落 textarea）
  csSheetRestore();     // 内存里那几页（语句／绑定值／结果／文件来处／参数签名／数据源／形态）灌回界面；第 69 轮起这两格也按页各一份
  csFileRefresh();
  csFilePaintState();
  csFitPage();            // 数据源清单/页签回填后行高可能变，整页高度再量一次，别让底下多出一截
  csObjectsLoad(false);   // 第 65 轮：进页面就后台预取一次对象名清单（编辑器已挂好，取到即生效；取不到只写状态行，不拦任何人）
}

/** 六库矩阵（库类型清单、语法骨架、出参类型、上限）只有一个出处；取不到就恒显原因，绝不在前端抄一份。 */
async function csLoadDialects() {
  if (window.__csDialects) return;
  try {
    const d = await api("/api/sql-console/dialects");
    window.__csDialects = d.ok ? d : null;
    window.__csDialectErr = d.ok ? "" : ("能力矩阵没取到：" + (d.error || "后端没回 ok"));
  } catch (e) {
    window.__csDialects = null;
    window.__csDialectErr = "能力矩阵没取到（/api/sql-console/dialects 不通）：" + e.message;
  }
}

const csEnvs = () => window.__csEnvs || [];
const csSelEnv = () => csEnvs().find(e => String(e.id) === String((($("#csEnv") || {}).value) || "")) || null;
const csDialect = t => {
  const d = window.__csDialects;
  return t && d ? ((d.dialects || []).find(x => x.dbType === t) || null) : null;
};

/* 数据源管理区（原 ① 区）已撤（第 75 轮返工）：建与改都在「工具箱 → 数据源维护」这一张卡里做，
   这里只剩执行下拉这一个读数口。 */

function csFillEnvSelect() {
  const sel = $("#csEnv"); if (!sel) return;
  const list = csEnvs().filter(e => (e.db_url || "").trim());
  const keep = window.__csEnvSel || sel.value;
  sel.innerHTML = list.length
    ? list.map(e => `<option value="${e.id}" ${String(e.id) === String(keep) ? "selected" : ""}>${esc(e.name)}（${esc(e.db_type_eff || "库类型未识别")}）</option>`).join("")
    : `<option value="">（没有可执行的数据源：先到「工具箱 → 数据源维护」新建一条并填好数据库 URL）</option>`;
  csPaintDsSide();
}

/* ==================== 第 79 轮：左侧数据源卡片 + 停靠式「对象浏览」 ====================
   布局照 SSH 终端：左边是数据源与对象树，右边是按钮区 / 编辑框 / 结果区。
   对象树不再另写一份：点卡片时把工具栏那份「🗂 对象浏览」整块停靠到卡片下面（同一个
   csBrowseOpen，同一条类别／属主／对象树、同一套执行／预览／看结构／右键菜单）。
   重画侧栏只换壳子，停靠的那棵树按同一个 DOM 搬回新宿主——过滤词、展开状态、已取回的名字都不丢。 */

function csDsSideEl() { return document.getElementById("csDsSide"); }

/** 记下对象树里各滚动格子的滚动位置（外层滚动容器＋每个类别自己的小窗 .cs-brow-body）：
    树重画 innerHTML、或停靠块被搬到新宿主时，这些 scrollTop 都会被归零——用户双击打开一项就跳回最上面。 */
function sqScrollSave(root) {
  if (!root) return null;
  const mem = { root: root.scrollTop || 0, bodies: {} };
  root.querySelectorAll(".cs-brow-body").forEach(b => {
    const k = b.dataset.bBody;
    if (k != null) mem.bodies[k] = b.scrollTop || 0;
  });
  return mem;
}
function sqScrollRestore(root, mem) {
  if (!root || !mem) return;
  root.scrollTop = mem.root || 0;
  root.querySelectorAll(".cs-brow-body").forEach(b => {
    const v = b.dataset.bBody != null ? mem.bodies[b.dataset.bBody] : undefined;
    if (v != null) b.scrollTop = v;
  });
}

/** 关掉停靠的对象浏览（root 自己挂了 remove 的空实现，这里必须按父节点摘，不能调 root.remove）。 */
function sqObDockClose() {
  const D = window.__sqDock;
  if (D && D.root && D.root.parentNode) {
    try { D.root.parentNode.removeChild(D.root); } catch (e) { /* 已经不在了 */ }
  }
  window.__sqDock = null;
}

/** 把对象浏览挂到（或搬回）卡片下面；同一数据源复用同一棵树，换数据源才重建。 */
function sqObDockMount(host) {
  if (!host) return;
  const id = String(window.__sqObEnv || "");
  const D = window.__sqDock;
  if (D && String(D.envId) === id && D.root) { host.appendChild(D.root); return; }
  sqObDockClose();
  csBrowseOpen({ dockEl: host, envId: id });
  const root = host.querySelector(".sq-modal-dock");
  window.__sqDock = { envId: id, root };
}

/** 数据源卡片清单：单击只选中这张卡（不动当前页连哪个库）；双击展开／收起这一家的对象浏览；
 *  名字后面那颗 ＋ 以这一家另开一页——「这一页连谁」由开页那一颗按钮决定，跟之后点左边谁无关。 */
function csPaintDsSide() {
  const box = csDsSideEl(); if (!box) return;
  const list = csEnvs().filter(e => (e.db_url || "").trim());
  const cur = ($("#csEnv") || {}).value || "";          // 当前页真正连的那一家（高亮跟它走）
  const openEnv = String(window.__sqObEnv || "");
  const focus = String(window.__sqObFocus || "");
  if (!list.length) {
    box.innerHTML = window.__csEnvErr
      ? `<div class="sq-ob-err">${esc(window.__csEnvErr)}</div>`
      : `<div class="empty">没有可执行的数据源：先到「工具箱 → 数据源维护」新建一条并填好数据库 URL。</div>`;
    return;
  }
  // 打开一个对象源码＝新开一页＝csSheetApply 会走到这里重画侧栏：先把左侧滚动位置与树里各小窗的
  // 滚动位置记下，停靠块搬回新宿主后再放回去（否则整棵对象树跳回最上面，用户找不到刚才点的哪一行）。
  const scMem = sqScrollSave(box);
  box.innerHTML = list.map(e => {
    const on = String(e.id) === String(cur);
    const open = String(e.id) === openEnv;
    return `<div class="sq-ds-card${on ? " on" : ""}${String(e.id) === focus ? " focus" : ""}">
      <div class="sq-ds-card-h" data-ds="${e.id}" title="单击：只选中这张卡；双击：展开／收起这一家的对象浏览。当前页连的是哪一家看上面页签（点这里不会换页的数据源）。">
        <span class="sq-ds-caret">${open ? "▾" : "▸"}</span>
        <span class="sq-ds-name" title="${esc(e.name)} · ${esc(e.db_type_eff || "库类型未识别")}">${esc(e.name)}</span>
        <button class="ghost small sq-ds-add" data-ds-add="${e.id}" data-tip="以「${esc(e.name)}」新开一页：这一页的数据源就固定是它（之后点左边别的数据源也不会把它换走）">＋</button>
        <span class="sq-ds-type">${esc(e.db_type_eff || "未识别")}</span>
      </div>
      ${open ? `<div class="sq-ob-host" data-ob="host"></div>` : ""}
    </div>`;
  }).join("");
  if (openEnv) sqObDockMount(box.querySelector('[data-ob="host"]'));
  sqScrollRestore(box, scMem);
}

/** 新开一页装对象源码：形态一律 query（这是源码文本，别去问参数签名），文件来处记成 object。 */
function sqOpenObjTab(text, label, envId, jumpProc) {
  csSheetCommit();
  const list = csSheets();
  const sh = csSheetFresh();
  sh.text = csSourceForCompile(text);
  sh.env = String(envId == null ? "" : envId);
  sh.mode = "query";
  sh.file = { origin: "object", name: label, dirty: false };
  sh.sig = null; sh.last = null; sh.multi = null;
  list.push(sh);
  csSheetApply(list.length - 1);
  const cm = window.__csCm;
  if (cm) setTimeout(() => {
    try {
      if (jumpProc) csJumpProcName(jumpProc);   // 从「包内子程序」命中行打开：直接定位到那个过程
      cm.focus();
    } catch (e) { /* 定位/聚焦失败不算坏 */ }
  }, 30);
  toast(`已新开第 ${list.length} 页「${label}」：源码已灌进这一页，改完点【▶】编译回去`);
}

/** 侧栏的一次性事件：卡片头单击＝只选中这张卡（不换页的数据源、不展开）；双击＝展开／收起对象浏览；
 *  名字后面那颗 ＋＝以这一家另开一页。树里面自己的点击／双击／右键由 csBrowseOpen 那一套挂在停靠块上。 */
function csBindDsSide() {
  const box = csDsSideEl();
  if (!box || box.__sqBound) return;
  box.__sqBound = true;
  box.addEventListener("click", e => {
    const add = e.target.closest("[data-ds-add]");
    if (add) { csSheetAddFrom(add.dataset.dsAdd); return; }   // ＋ 是开页，不是选卡/展开
    const head = e.target.closest(".sq-ds-card-h");
    if (head) sqObSelectCard(head.dataset.ds);
  });
  box.addEventListener("dblclick", e => {
    if (e.target.closest("[data-ds-add]")) return;
    const head = e.target.closest(".sq-ds-card-h");
    if (head) sqObToggleCard(head.dataset.ds);
  });
}

/** 单击一张数据源卡片：只把它标成「正在看的那张」（焦点框），绝不去动当前页的 #csEnv／sh.env。
 *  这里只改 class、不重画 innerHTML——重画会把鼠标下的节点换掉，浏览器就不再把后一下算成双击。 */
function sqObSelectCard(envId) {
  const id = String(envId || "");
  window.__sqObFocus = id;
  const box = csDsSideEl(); if (!box) return;
  box.querySelectorAll(".sq-ds-card").forEach(c => {
    const h = c.querySelector(".sq-ds-card-h");
    c.classList.toggle("focus", !!h && String(h.dataset.ds) === id);
  });
}

/** 双击一张数据源卡片：展开／收起这一家的对象浏览。树是「看」的操作，不换当前页连的库。 */
function sqObToggleCard(envId) {
  const id = String(envId || "");
  window.__sqObFocus = id;
  const same = String(window.__sqObEnv || "") === id;
  if (same) {
    window.__sqObEnv = "";
    sqObDockClose();
  } else {
    window.__sqObEnv = id;
  }
  csPaintDsSide();                         // 只把对象浏览整块挂到／摘离这张卡片下面
}

/** 侧栏顶上的刷新：新建／删除数据源后不用切菜单，点一下就能选。 */
async function csReloadEnvs() {
  let r;
  try { r = await api("/api/sq/datasources"); }
  catch (e) { return toast("数据源清单没读到：" + ((e && e.message) || e), true); }
  if (!r || r.ok === false) return toast("数据源清单没读到：" + ((r && r.error) || "接口没回"), true);
  window.__csEnvs = r.environments || [];
  window.__csEnvErr = "";
  const openId = String(window.__sqObEnv || "");
  if (openId && !csEnvs().some(e => String(e.id) === openId)) {   // 展开着的那一家被删了：树一起收掉
    window.__sqObEnv = "";
    sqObDockClose();
  }
  csFillEnvSelect();
  const sh = csSheetCur();
  if (sh) csSheetEnvApply(sh);             // 新建／删除后这一页记的那条可能已经不在
  csPaintDsSide();                         // 回显改过之后卡片高亮再对一次
  csPaintCap(); csPaintState();
  toast(`数据源清单已刷新：${csEnvs().filter(e => (e.db_url || "").trim()).length} 条可执行`);
}

/* ==================== 第 69 轮：数据源与形态改成「按页各一份」 ====================
   DOM 上仍然只有 #csEnv / #csMode 这两格（下游 6 处读数全走 csSelEnv()，一行不用改）；
   「这一格摆的是不是当前这一页的」由 csSheetCommit（收）／csSheetEnvApply（放）搬动，页里各存一份 env+mode。
   切页只动 DOM、不发请求：对象名清单按库各存一份备忘（10 分钟，与后端那档同口径），来回切页命中备忘不重发。 */

function csEnvChanged() {
  const to = ($("#csEnv") || {}).value || "";
  window.__csEnvSel = to;
  const sh = csSheetCur();
  if (sh) { sh.env = to; sh.envLost = ""; }
  csSheetSigInvalidate("换了数据源");
  csPaintCap();
  csPaintState();
  csCmModeSync();
  csAutoSig("切了数据源");
  csObjectsLoad(false);   // 这一页换到哪个库就认那一份名单；命中前端备忘不发查询，换库跟切页一样跟手
  csPaintSheets();        // chip 上恒显每一页各自的数据源（哪一页连的哪个库，不必点过去才知道）
  csPaintDsSide();        // 左侧卡片的高亮跟的是「当前页的数据源」，下拉改了也要当场对上
}
function csModeChanged() {
  const sh = csSheetCur();
  const v = ($("#csMode") || {}).value || "query";
  if (sh) sh.mode = v;
  csSheetSigInvalidate("换了形态");
  csPaintCap(); csPaintState(); csAutoSig("切了形态"); csPaintSheets();
}
/** 参数签名问的是「这一页的数据源＋这一页的形态」：这两格从第 69 轮起跟页走，所以只作废眼前这一页的，别页那份照旧留着。 */
function csSheetSigInvalidate(why) {
  const sh = csSheetCur();
  if (!sh || !sh.sig) return;
  sh.sig = null;
  window.__csSig = null;
  csPaintSig();
  csPaintSheets();
  toast(`${why}：这一页原先读过的参数签名已作废（那一份问的是上一个库／旧形态），紧接着会按新的这一格重问一次`);
}
/** 数据源 id → 名字。认不出（被删了或没配 URL 不在列表里）就照实说，不摆空。 */
function csEnvLabel(id) {
  if (!id) return "未选";
  const e = csEnvs().find(x => String(x.id) === String(id));
  return e ? e.name : "已不在列表（#" + id + "）";
}

/** 换页灌入语句时（csSheetMute>0）不算一次编辑：那一页的绑定表由 csSheetApply 按存着的值单独重排。 */
function csSqlEdited() { if (csSheetMute) return; csSyncBinds(); }
/** 每一页攥着自己的文字：敲键盘这一条路最热，只同步 text；绑定表在切页／关页／改值时另收（见 csSheetCommit）。 */
function csSheetKeepText() { const sh = csSheetCur(); if (sh && !csSheetMute) sh.text = csSqlGet(); }

/** 用户真的改了框（敲键 / CodeMirror change）：先记「未保存」，再走同步。程序化的 csSqlSet 也会触发 change，
    但文件加载流程随后会把 dirty 摆正，所以这里只管加不管减。 */
function csUserEdited() {
  if (csSheetMute) return;                        // 换页灌入：不是用户改的，既不标未保存，也不按旧页的绑定表重排
  if (window.__csFile) window.__csFile.dirty = true;
  csSheetKeepText();
  csSqlEdited();
  csOutlineSoon();                                // 源码改了：过程大纲跟着刷新（防抖）
  csFilePaintState();
}

/* ==================== 第 60 轮：语句框取值/赋值的两个口 + CodeMirror 升级 ====================
   编辑器换成自托管 CodeMirror 5（与 📖 源码弹框同一份文件，pfCmLoad 懒加载）。
   全站读写语句框只许走 csSqlGet()/csSqlSet()——CM 没挂上（还在加载或加载失败回落 textarea）时，
   两个口直接读写 textarea，行为与从前逐字节相同；加载失败绝不堵执行口，只是没有高亮行号。 */
function csSqlGet() {
  const cm = window.__csCm;
  if (cm) return cm.getValue();
  const ta = $("#csSql");
  return ta ? (ta.value || "") : "";
}
function csSqlSet(v) {
  const s = v == null ? "" : String(v);
  const cm = window.__csCm;
  if (cm) { cm.setValue(s); cm.setSelection({ line: 0, ch: 0 }, { line: 0, ch: 0 }); csOutlineRefresh(); return; }
  const ta = $("#csSql");
  if (ta) { ta.value = s; ta.setSelectionRange(0, 0); csSqlEdited(); csOutlineRefresh(); }
}
/** 执行范围的唯一口径（六十一轮）：框里有选中只跑选中，没选中跑整框——CM 与回落 textarea 两条路同一判据。 */
function csExecText() {
  const cm = window.__csCm;
  if (cm) return cm.somethingSelected() ? cm.getSelection() : cm.getValue();
  const ta = $("#csSql");
  if (!ta) return "";
  const sel = (ta.value || "").slice(ta.selectionStart || 0, ta.selectionEnd || 0);
  return sel.trim() ? sel : (ta.value || "");
}
/* ==================== 第 89 轮：SQL 格式化（Oracle / PL/SQL 规则） ====================
   工具栏【格式化】与 Ctrl+Shift+F 共用同一条：有选中就只格式化选中那一段，没选中格式化整框；
   只改编辑框里的文字（走正常编辑通知，标未保存、重排绑定值），不发任何请求、不动库。
   内核用随包的 sql-formatter（首次点才懒加载），方言固定 plsql（Oracle）：
   关键字/数据类型/函数名大写、子句换行、2 空格缩进；字符串/注释/双引号标识符/绑定变量原样保留。 */
let sqFmtPromise = null;
function sqFmtLoad() {
  if (window.sqlFormatter && typeof window.sqlFormatter.format === "function") return Promise.resolve(window.sqlFormatter);
  if (sqFmtPromise) return sqFmtPromise;
  sqFmtPromise = new Promise((resolve, reject) => {
    const s = document.createElement("script");
    s.src = sqAsset("vendor/sqlformat/sql-formatter.min.js") + (window.__HUB_ASSET_TS || ("?t=" + Date.now()));
    s.onload = () => (window.sqlFormatter && typeof window.sqlFormatter.format === "function")
      ? resolve(window.sqlFormatter) : reject(new Error("格式化内核加载后没挂上全局 sqlFormatter"));
    s.onerror = () => reject(new Error("格式化内核文件没取到"));
    document.head.appendChild(s);
  }).catch(e => { sqFmtPromise = null; throw e; });
  return sqFmtPromise;
}

/** 在随包的 plsql 方言上补一处 Oracle 口径：REPLACE 既是函数名也是 CREATE OR REPLACE 的关键字，
    内核默认把它归进函数表，导致过程头的 replace 不被大写；这里把它挪回关键字表。 */
let sqFmtDialect = null;
function sqFmtDialectGet(lib) {
  if (sqFmtDialect) return sqFmtDialect;
  const base = lib && lib.plsql;
  if (!base || !base.tokenizerOptions) return null;
  const t = base.tokenizerOptions;
  const kws = (t.reservedKeywords || []).slice();
  if (!kws.includes("REPLACE")) kws.push("REPLACE");
  sqFmtDialect = Object.assign({}, base, { tokenizerOptions: Object.assign({}, t, {
    reservedKeywords: kws,
    reservedFunctionNames: (t.reservedFunctionNames || []).filter(x => x !== "REPLACE")
  }) });
  return sqFmtDialect;
}

async function csFormatSql() {
  const cm = window.__csCm, ta = $("#csSql");
  let useSel = false, raw = "", selText = "";
  if (cm) {
    selText = (cm.somethingSelected && cm.somethingSelected()) ? cm.getSelection() : "";
    if (selText.trim()) { useSel = true; raw = selText; } else raw = csSqlGet();
  } else if (ta) {
    const val = ta.value || "";
    selText = val.slice(ta.selectionStart || 0, ta.selectionEnd || 0);
    if (selText.trim()) { useSel = true; raw = selText; } else raw = val;
  }
  if (!raw || !raw.trim()) { toast("语句框是空的：先写或粘一段 SQL 再格式化", true); return; }
  let lib;
  try { lib = await sqFmtLoad(); } catch (e) {
    toast("格式化内核没加载成：" + ((e && e.message) || e) + "；语句原样没动", true);
    return;
  }
  let out;
  try {
    const cfg = {
      keywordCase: "upper",
      dataTypeCase: "upper",
      functionCase: "upper",
      identifierCase: "preserve",
      tabWidth: 2,
      useTabs: false,
      linesBetweenQueries: 1,
      expressionWidth: 80
    };
    const dialect = sqFmtDialectGet(lib);
    out = (dialect && typeof lib.formatDialect === "function")
      ? lib.formatDialect(raw, Object.assign({ dialect }, cfg))
      : lib.format(raw, Object.assign({ language: "plsql" }, cfg));
  } catch (e) {
    toast("格式化失败（语句原样没动）：" + ((e && e.message) || e), true);
    return;
  }
  if (out === raw) { toast(useSel ? "选中的这一段已经是格式化好的" : "语句已经是格式化好的"); return; }
  if (cm) {
    if (useSel) cm.replaceSelection(out);
    else {
      const last = cm.lastLine();
      cm.replaceRange(out, { line: 0, ch: 0 }, { line: last, ch: cm.getLine(last).length }, "+sqlformat");
    }
    cm.focus();
  } else if (ta) {
    if (useSel) {
      const s = ta.selectionStart || 0, e = ta.selectionEnd || 0;
      ta.value = ta.value.slice(0, s) + out + ta.value.slice(e);
      ta.focus();
      ta.setSelectionRange(s, s + out.length);
    } else {
      ta.value = out;
      ta.focus();
      ta.setSelectionRange(0, 0);
    }
    csUserEdited();           // 回落框不会触发 CodeMirror 的 change，这里手动走一遍未保存/绑定同步
  }
  toast(useSel ? "已按 Oracle 规则格式化选中的那一段" : "已按 Oracle 规则格式化整框");
}

/** 定高 340px：语句多时框内上下滚（横向长行不折行、横向滚），不再把整页撑长。 */
/** 编辑框高度跟右侧那一块走（与 SSH 页同款：按钮区钉在上、编辑框吃中间、结果区在底下）。
 *  只量 #csEditorWrap，不拿视口百分比硬算——右栏多高由布局给，改窗口/改分栏都跟着。 */
function csFitEditor() {
  const wrap = $("#csEditorWrap");
  const cm = window.__csCm;
  if (!wrap || !cm || !cm.getWrapperElement) return;
  const el = cm.getWrapperElement();
  if (!el || !wrap.contains(el)) return;
  const row = wrap.querySelector(".sq-editor-row");
  const h = Math.max(120, (row ? row.clientHeight : wrap.clientHeight - 2));
  try { cm.setSize("100%", h + "px"); cm.refresh(); } catch (e) {}
}
/** 整页高度按 .main 的实际可用高度量一次（第 87 轮）：窗口多大就吃到多高，底下不再留一截空白；
 *  搜索条折行、出现横向滚动条时 .main 的可用高度会变，这里跟着量，不按视口硬算。 */
function csFitPage() {
  const pg = document.querySelector("#v-sqlconsole .sq-page");
  if (!pg) return;
  const main = pg.closest(".main");
  if (!main) return;
  const mr = main.getBoundingClientRect();
  const pr = pg.getBoundingClientRect();
  const padB = parseFloat(getComputedStyle(main).paddingBottom) || 0;
  const avail = Math.round(main.clientHeight - (pr.top - mr.top) - padB);
  if (avail > 300) pg.style.height = avail + "px";
}

async function csCmInit() {
  window.__csCmPending = true;      // 「还没挂上」≠「挂不上」：懒加载这一段路上，状态行不许先替用户下结论
  try {
    try { await pfCmLoad(); } catch (e) { window.__csCmErr = e; return; }
    const ta = $("#csSql");
    if (!ta) return;                                       // 期间切去了别的页面
    const old = window.__csCm;
    if (old) {
      const wrap = old.getWrapperElement ? old.getWrapperElement() : null;
      // fromTextArea 不会把 textarea 收进 wrapper（它只是把原框藏成兄弟节点），所以活性只能按「实例攥着的就是眼前这个 textarea」判
      if (wrap && wrap.isConnected && old.getTextArea && old.getTextArea() === ta) return;
      window.__csCm = null;            // 整页重渲染后旧实例连着的是被丢弃的节点，留着会让读写全落在游离框上
    }
    const d = pfCmDialect((csSelEnv() || {}).db_type_eff || "");
    // 第 78 轮：PL/SQL 块折叠助手（CodeMirror 懒加载完才能注册；只注册一次）
    if (!window.CodeMirror.__csPlsqlFold) {
      window.CodeMirror.__csPlsqlFold = true;
      const finder = (c, start) => csPlsqlFoldRanges(c).find(r => r.from.line === start.line) || null;
      // 六库的 SQL 方言在 CM 里 mode 名都是 "sql"（text/x-plsql 也是 name:"sql"）；顺手多注册一个别名，不碍事
      ["sql", "plsql"].forEach(m => window.CodeMirror.registerHelper("fold", m, finder));
    }
    const cm = window.CodeMirror.fromTextArea(ta, {
      mode: d.mode, lineNumbers: true, matchBrackets: true, styleActiveLine: true,
      lineWrapping: false, indentUnit: 2, smartIndent: false,
      // 第 78 轮：PL/SQL 块折叠——行号右边那颗 ▾ 按自定义的 BEGIN…END／IF…END IF／LOOP／CASE 助手折叠
      foldGutter: true, gutters: ["CodeMirror-linenumbers", "CodeMirror-foldgutter"],
      // 第 65 轮：Ctrl+Space 主动唤出表名提示（手动这一档不受「打满 2 个字母」限制，能空前缀列全量）
      // Ctrl-Q＝折光标所在块；Ctrl-Alt-Q 全折；Ctrl-Shift-Q 全开
      extraKeys: { "Ctrl-Space": c => csShowObjHint(c, true),
        "Ctrl-F": () => csFindOpen("find"), "Cmd-F": () => csFindOpen("find"),
        "Ctrl-H": () => csFindOpen("replace"), "Cmd-Alt-F": () => csFindOpen("replace"),
        "Ctrl-Q": c => csFoldHere(), "Ctrl-Alt-Q": () => csFoldAll(), "Shift-Ctrl-Q": () => csUnfoldAll(),
        "Shift-Ctrl-F": () => csFormatSql() }
    });
    // 第 79 轮：高度不再按视口百分比硬算——右栏布局定多高，编辑框就吃掉中间那一块
    cm.on("change", () => { window.__csFoldVer = (window.__csFoldVer || 0) + 1; csUserEdited();
      const fb = csFindBarEl(); if (fb && !fb.hidden) csFindCountSoon(); });
    // 第 65 轮：只有打上标识符字符才起提示——纯匹配本地那份名单，一次网络往返都没有，跟手是硬门槛
    cm.on("inputRead", (c, ch) => {
      const t = (ch && ch.text && ch.text[0]) || "";
      if (/^[A-Za-z0-9_$.#]$/.test(t)) csShowObjHint(c, false);
    });
    // 选区一变，执行范围就变了：? 的位数跟着变才重排绑定表（位数没变就不动 DOM，免得敲一个字丢一次焦点）
    cm.on("cursorActivity", () => {
      if (!csSheetMute && window.__csCm) csSheetCursorSave(csSheetCur());
      csOutlineCursor();
      if (bindSites(csExecText()).length !== window.__csBindCount) csSyncBinds();
    });
    cm.on("scroll", () => { if (!csSheetMute && window.__csCm) csSheetCursorSave(csSheetCur()); });
    // 第 69 轮（用户原话「现在是双击看属性，改成三击吧」）：双击只记下鼠标底下那段名字，三击才开表结构弹屏。
    // CM 原生三击会把选区扩成整行、光标落在行尾，所以名字取在双击那一刻而不是三击时的光标；那个整行选区不动它（选中整行是既有编辑手势）
    // 实测（probe_click3）：CM5 不把 DOM 的 click 转发给 cm.on("click")（只转发 mousedown/dblclick），
    // 挂在编辑器钩子上的三击是一颗永远不触发的哑弹；click 只有外层 wrapper 收得到，就和 textarea 回落那条路一样挂这里。
    cm.on("dblclick", () => csShapeGrabWord());
    cm.getWrapperElement().addEventListener("click", (e) => {
      if (!e || e.detail !== 3) return;
      if (e.target && e.target.closest && (e.target.closest(".CodeMirror-gutter") || e.target.closest(".CodeMirror-hints"))) return;
      csShapeTripleFire();
    });
    window.__csCm = cm;
    const wrapHost = $("#csEditorWrap");
    if (wrapHost && !wrapHost.__sqRo && window.ResizeObserver) {
      wrapHost.__sqRo = new ResizeObserver(() => csFitEditor());
      wrapHost.__sqRo.observe(wrapHost);
    }
    csFitEditor();
    csSqlEdited();
    csOutlineRefresh();
  } finally {
    window.__csCmPending = false;
    csPaintObjState();   // 挂上了那句「回落框，没有提示」要作废；真挂不上就把为什么一起写上——两种结局都得当场重画
  }
}
/* ==================== 第 88 轮：语句框的查找与替换（Ctrl+F / Ctrl+H） ====================
   用随包的 searchcursor 插件（不进 DOM 对话框，自己画这一条浮条）：能数总数、上一处/下一处、
   替换当前、全部替换、区分大小写。只改编辑框，不碰库；替换完要按 ▶ 才执行。 */
let csFindTimer = 0;
let csFindInputTimer = 0;
/* 查找起点（用户口径）：打开查找时定位在哪一行，就从那儿开始找；输入查找字时自动跳到从起点起的
   第一处。与其配套的是「上次自动定位出来的选区」——用户手动点了别处时选区不再等于它，
   起点就跟着跟到新光标上。 */
let csFindAnchor = null;
let csFindLastSel = null;
function csFindBarEl() { return $("#csFindBar"); }
function csFindCaseOn() { const c = $("#csFindCase"); return !!(c && c.checked); }
function csFindOptions() { return { caseFold: !csFindCaseOn() }; }
function csFindQuery() { return (($("#csFindQ") || {}).value || ""); }
function csFindRepText() { return (($("#csFindR") || {}).value || ""); }
function csFindPosEq(a, b) { return !!a && !!b && a.line === b.line && a.ch === b.ch; }
function csFindClose(refocus) {
  const bar = csFindBarEl();
  if (!bar || bar.hidden) return;
  const qv = ($("#csFindQ") || {}).value || "";
  if (qv.trim() && window.AHHist) window.AHHist.add("sql.find", qv);
  bar.hidden = true;
  csFindAnchor = null;
  csFindLastSel = null;
  if (refocus !== false && window.__csCm) window.__csCm.focus();
}
/** 换页时查找条保持打开、查找字保留（用户要求）；只把起点与「上次自动选区」作废，
    并按这一页的语句重新数一遍处数。 */
function csFindOnSheetSwitch() {
  csFindAnchor = null;
  csFindLastSel = null;
  const bar = csFindBarEl();
  if (bar && !bar.hidden) csFindCount();
}
/** 当前选区若是上次自动定位出来的就保留原起点；否则说明用户点了别处，起点跟到当前光标。 */
function csFindSyncAnchor(cm) {
  const s = cm.listSelections ? cm.listSelections()[0] : null;
  const from = s ? s.from() : cm.getCursor("from"), to = s ? s.to() : cm.getCursor("to");
  const auto = !!(csFindLastSel && csFindPosEq(from, csFindLastSel.from) && csFindPosEq(to, csFindLastSel.to));
  if (!auto || !csFindAnchor) csFindAnchor = cm.getCursor();
  return csFindAnchor;
}
/** 打开这一条；focus＝"find"（Ctrl+F，默认）或 "replace"（Ctrl+H，光标落在替换框）。
    有选中文字就带进查找框；编辑器没挂上（textarea 回落）就照实说，不装作有。 */
function csFindOpen(focus) {
  const bar = csFindBarEl();
  if (!bar) return;
  const cm = window.__csCm;
  if (!cm || !cm.getSearchCursor) {
    toast("编辑器没挂上（现在是回落框）：这一版的查找／替换只在 CodeMirror 挂上后可用，可以先用浏览器自带的 Ctrl+F 顶着", true);
    return;
  }
  bar.hidden = false;
  const q = $("#csFindQ"), r = $("#csFindR");
  const sel = cm.somethingSelected() ? cm.getSelection() : "";
  if (sel && sel.length <= 200 && !/[\r\n]/.test(sel) && !q.value.trim()) q.value = sel;
  csFindSyncAnchor(cm);        // 这次打开时的光标位置＝查找起点（上次自动选区仍在的话沿用原起点）
  csFindCount();
  if (focus === "replace") { r.focus(); r.select(); }
  else { q.focus(); q.select(); }
  csFitEditor();
}
/** 数总处数（按当前「区分大小写」口径；只扫编辑框文本，零请求）。 */
function csFindCount() {
  const el = $("#csFindCount");
  if (!el) return 0;
  const cm = window.__csCm, q = csFindQuery();
  if (!cm || !q) { el.textContent = "共 0 处"; el.classList.remove("bad"); return 0; }
  let n = 0;
  try {
    const cur = cm.getSearchCursor(q, CodeMirror.Pos(cm.firstLine(), 0), csFindOptions());
    while (cur.findNext()) n++;
  } catch (e) { n = 0; }
  el.textContent = "共 " + n + " 处";
  el.classList.toggle("bad", n === 0 && !!q);
  return n;
}
function csFindCountSoon() {
  clearTimeout(csFindTimer);
  csFindTimer = setTimeout(csFindCount, 160);
}
/** 查找框输入了内容（防抖）：重新计数并自动从查找起点定位到第一处（用户要求不用按 Enter）。 */
function csFindInputSoon() {
  clearTimeout(csFindInputTimer);
  csFindInputTimer = setTimeout(() => { csFindCount(); csFindAutoHop(); }, 140);
}
function csFindAutoHop() {
  const cm = window.__csCm;
  const q = csFindQuery();
  if (!cm || !cm.getSearchCursor || !q) return;
  const start = csFindSyncAnchor(cm);
  const opts = csFindOptions();
  let hit = null;
  try {
    const c = cm.getSearchCursor(q, start, opts);
    if (c.findNext()) hit = { from: c.from(), to: c.to() };
    if (!hit) {   // 起点后面没有就从第一行绕回来接着找
      const c2 = cm.getSearchCursor(q, CodeMirror.Pos(cm.firstLine(), 0), opts);
      if (c2.findNext()) hit = { from: c2.from(), to: c2.to() };
    }
  } catch (e) { hit = null; }
  if (!hit) { csFindLastSel = null; return; }
  cm.setSelection(hit.from, hit.to);
  cm.scrollIntoView({ from: hit.from, to: hit.to }, 80);
  csFindLastSel = { from: hit.from, to: hit.to };
}
/** 找上一处／下一处：从光标出发，到头再从另一头接上（不会因为一次点空就说「没找到」）。 */
function csFindMove(dir) {
  const cm = window.__csCm;
  if (!cm || !cm.getSearchCursor) return false;
  const q = csFindQuery();
  if (!q) return false;
  const opts = csFindOptions();
  const seek = start => {
    const c = cm.getSearchCursor(q, start, opts);
    return dir > 0 ? (c.findNext() ? c : null) : (c.findPrevious() ? c : null);
  };
  csFindSyncAnchor(cm);
  let hit = seek(dir > 0 ? cm.getCursor("to") : cm.getCursor("from"));
  if (!hit) {
    const last = cm.lastLine();
    hit = seek(dir > 0 ? CodeMirror.Pos(cm.firstLine(), 0) : CodeMirror.Pos(last, cm.getLine(last).length));
  }
  if (!hit) { toast("没找到「" + q + "」" + (csFindCaseOn() ? "（区分大小写已开）" : ""), true); return false; }
  const hf = hit.from(), ht = hit.to();
  cm.setSelection(hf, ht);
  cm.scrollIntoView({ from: hf, to: ht }, 80);
  csFindLastSel = { from: hf, to: ht };
  csFindAnchor = hf;   // 手动跳到某一处后再改查找字：以这一处为新起点
  if (window.AHHist) window.AHHist.add("sql.find", q);   // 真正搜过（回车/上一处下一处）才进历史，打字中途不记
  // 不再把焦点抢回编辑框：抢走后查找框按 Enter 会落成在 SQL 里换行（用户下一步查找又得点回来）。
  // 焦点留在查找框，Enter 可以一直往下跳，每一下都从当前选区/光标位置接着找。
  return true;
}
/** 当前选中的这段是不是正好就是这次要找的（按大小写口径）。 */
function csFindSelIsMatch() {
  const cm = window.__csCm, q = csFindQuery();
  if (!cm || !q || !cm.somethingSelected()) return false;
  const s = cm.getSelection();
  return csFindCaseOn() ? s === q : s.toLowerCase() === q.toLowerCase();
}
/** 替换当前这一处；当前没选中匹配就先把下一处跳出来（不盲改）。 */
function csFindReplaceOne() {
  const cm = window.__csCm, q = csFindQuery();
  if (!cm || !q) return;
  if (!csFindSelIsMatch() && !csFindMove(1)) return;
  const from = cm.getCursor("from"), to = cm.getCursor("to");
  cm.replaceRange(csFindRepText(), from, to);
  csFindCount();
  csFindMove(1);
}
/** 全部替换：从后往前一次换完（避免位置漂移），换完报一句总数。 */
function csFindReplaceAll() {
  const cm = window.__csCm, q = csFindQuery();
  if (!cm || !q) return;
  const n = csFindCount();
  if (!n) return toast("编辑框里没有「" + q + "」可替换", true);
  if (window.AHHist) window.AHHist.add("sql.find", q);
  const rep = csFindRepText();
  cm.operation(() => {
    const cur = cm.getSearchCursor(q, CodeMirror.Pos(cm.firstLine(), 0), csFindOptions());
    while (cur.findNext()) cur.replace(rep);
  });
  csFindCount();
  toast(`已替换 ${n} 处（只改了编辑框；按 ▶ 才会执行）`);
  cm.focus();
}
/** 浮条上的按钮与回车：只挂一次（每次进页面 innerHTML 是新的，enter 里重新挂）。 */
function csInitFindBar() {
  const bar = csFindBarEl();
  if (!bar || bar.__wired) return;
  bar.__wired = true;
  const q = $("#csFindQ"), r = $("#csFindR");
  if (q) {
    if (window.AHHist) window.AHHist.attach(q, "sql.find");
    q.addEventListener("input", csFindInputSoon);
    q.addEventListener("keydown", e => {
      if (e.key === "Enter") { e.preventDefault(); e.stopPropagation(); csFindMove(e.shiftKey ? -1 : 1); }
    });
  }
  if (r) {
    r.addEventListener("input", csFindCountSoon);
    r.addEventListener("keydown", e => {
      if (e.key === "Enter") { e.preventDefault(); e.stopPropagation(); csFindReplaceOne(); }
    });
  }
  const cs = $("#csFindCase");
  if (cs) cs.addEventListener("change", csFindCount);
  const on = (id, fn) => { const el = document.getElementById(id); if (el) el.onclick = fn; };
  on("csFindPrev", () => csFindMove(-1));
  on("csFindNext", () => csFindMove(1));
  on("csFindOne", csFindReplaceOne);
  on("csFindAll", csFindReplaceAll);
  on("csFindClose", () => csFindClose());
}
/** 高亮方言跟着当前数据源的库型走（认不出的一律标准 SQL，与 📖 弹框同一张表）。 */
function csCmModeSync() {
  if (!window.__csCm) return;
  window.__csCm.setOption("mode", pfCmDialect((csSelEnv() || {}).db_type_eff || "").mode);
}

/* ==================== 第 78 轮：PL/SQL 块折叠 ====================
   存储过程／函数这类块代码一拉就是几百行，BEGIN…END、IF…END IF 不收起来看不动。
   做法：扫一遍原文建出「全部折叠区间」按文档版本缓存（敲一个字才重建一次），
   行号槽每问一行只查这张表——绝不在每一行上重扫全文，大包体也不拖慢敲键。 */

/** 折叠区间构建：BEGIN…END、IF…END IF、LOOP…END LOOP、CASE…END CASE 各算一对（栈配对）；
 *  END 后面跟着的 IF／LOOP／CASE 是收尾词，不算开；DECLARE 行跟着它那个 BEGIN 一起折；
 *  CREATE PROCEDURE／FUNCTION／TRIGGER 整块折（包体里每段各有 BEGIN…END，所以包／类型不整折）。
 *  字符串／-- 与 ／* 注释／带引号标识符里的词全部跳过，不误认。 */
function csPlsqlFoldRanges(cm) {
  const ver = window.__csFoldVer || 0;
  const c = window.__csFoldCache;
  if (c && c.cm === cm && c.ver === ver) return c.ranges;
  const ranges = [];
  const stack = [];
  const pending = new Map();      // 块深度 → {declare?, create?}：等这个深度上的下一个 BEGIN 来认领
  let prev = "", inStr = false, inBlock = false;
  const n = cm.lineCount();
  for (let ln = 0; ln < n; ln++) {
    const text = cm.getLine(ln) || "";
    let ch = 0, lineCmt = false;
    while (ch < text.length) {
      const c = text[ch], nx = text[ch + 1] || "";
      if (inBlock) { if (c === "*" && nx === "/") { inBlock = false; ch += 2; } else ch++; continue; }
      if (lineCmt) break;                                // 这一整行是注释，词一个不认
      if (inStr) { if (c === "'") { if (nx === "'") ch += 2; else { inStr = false; ch++; } } else ch++; continue; }
        // 闭引号置回 false 的同时必须把游标推过去——不然下一轮又在同一个引号上重新进字符串，
        // 第一个字符串字面量之后的整篇都会被当成字符串，END 一个都认不到（用户那段 case-when 带中文串的正是这个）。
      if (c === "-" && nx === "-") { lineCmt = true; ch += 2; continue; }
      if (c === "/" && nx === "*") { inBlock = true; ch += 2; continue; }
      if (c === "'") { inStr = true; ch++; continue; }
      if (c === "\"") { const j = text.indexOf("\"", ch + 1); ch = j < 0 ? text.length : j + 1; continue; }
      if (!/[A-Za-z_]/.test(c)) { ch++; continue; }
      let j = ch + 1;
      while (j < text.length && /[A-Za-z0-9_$#]/.test(text[j])) j++;
      const w = text.slice(ch, j).toUpperCase();
      const depth = stack.length;
      if (w === "BEGIN") {
        const p = pending.get(depth) || {};
        stack.push({ line: ln, ch, decl: p.declare || null, create: p.create || null });
        pending.delete(depth);
      } else if (w === "IF" || w === "LOOP" || w === "CASE") {
        if (prev !== "END") stack.push({ line: ln, ch });   // END IF／END LOOP／END CASE 里那一个不算开
      } else if (w === "END") {
        const f = stack.pop();
        if (f) {
          const s = f.decl || f.create || f;               // DECLARE／CREATE 行并入它那个 BEGIN 的区间
          ranges.push({ from: { line: s.line, ch: s.ch }, to: { line: ln, ch: text.length } });
        }
      } else if (w === "DECLARE") {
        const p = pending.get(depth) || {};
        p.declare = { line: ln, ch };
        pending.set(depth, p);
      } else if (w === "CREATE") {
        const p = pending.get(depth) || {};
        p.create = { line: ln, ch, want: false, seen: false };   // 等下一个实义词认种类
        pending.set(depth, p);
      } else {
        const p = pending.get(depth);
        if (p && p.create && !p.create.seen) {
          if (w !== "OR" && w !== "REPLACE") {             // CREATE OR REPLACE 中间词继续等
            p.create.seen = true;
            p.create.want = w === "PROCEDURE" || w === "FUNCTION" || w === "TRIGGER";
          }
        }
      }
      prev = w;
      ch = j;
    }
  }
  // 只留跨行的：单行 BEGIN…END 没东西可折，摆个箭头反而添乱
  const rs = ranges.filter(r => r.to.line > r.from.line)
    .sort((a, b) => a.from.line - b.from.line || a.from.ch - b.from.ch);
  window.__csFoldCache = { cm, ver, ranges: rs };
  return rs;
}

/** 折光标所在那一块的入口（工具栏【▾ 折这块】与 Ctrl-Q 共用）。 */
function csFoldHere() {
  const cm = window.__csCm;
  if (!cm) return toast("编辑器还没挂上（现在是纯文本回落框）：折叠要编辑器那一档，挂上再点", true);
  const cur = cm.getCursor();
  const hit = csPlsqlFoldRanges(cm).find(r => r.from.line === cur.line);
  if (!hit) return toast("这一行没有可折叠的块：BEGIN／IF／LOOP／CASE 或 CREATE 过程·函数·触发器那几行才有（行号右边那颗 ▾ 会标出每一处）", true);
  cm.foldCode(window.CodeMirror.Pos(hit.from.line, hit.from.ch));
}

/** 全折：一层层都收起来，先看骨架再逐块展开。 */
function csFoldAll() {
  const cm = window.__csCm;
  if (!cm) return toast("编辑器还没挂上：全折用不了", true);
  cm.operation(() => { for (let i = 0; i < cm.lineCount(); i++) cm.foldCode(window.CodeMirror.Pos(i, 0), null, "fold"); });
}

/** 全开：折起来的块全部摊开，一个不留。 */
function csUnfoldAll() {
  const cm = window.__csCm;
  if (!cm) return toast("编辑器还没挂上：全开用不了", true);
  cm.operation(() => { for (let i = 0; i < cm.lineCount(); i++) cm.foldCode(window.CodeMirror.Pos(i, 0), null, "unfold"); });
}

/* ==================== 第 65 轮：⑥ 台写语句时的表名提示 ====================
   拍板口径三条（用户原话「表名不区分大小写，按照你建议开发吧」）：
   ① 选中数据源后向后台一次性取「这个账号看得见的表／视图／同义词」名单，之后前缀匹配纯在浏览器里做。
      原因不是省流量，是延迟：执行通道每个请求都要新建一条 JDBC 连接，边打字边问库一定不跟手。
   ② 匹配不区分大小写（Oracle／达梦字典里存的是大写，用户打的却是小写，这一条不统一就等于没有提示）。
   ③ 一次只弹前 10 条——全列出来不是提示，是刷屏。
   清单跟着「这一页的数据源」走（第 69 轮起按页各一份）：同一趟会话里来回切页／切库，命中的是前端那份 10 分钟备忘，一趟请求都不发。
   取不到就恒显原因，绝不在前端编名字；这份清单只服务提示，手写与执行一条都不受它影响。 */
const CS_HINT_LIMIT = 10;      // 一次最多弹这么多条
const CS_HINT_MIN = 2;         // 自动起提示的最小前缀长度；Ctrl+Space 主动唤出不受这一条限制

/** 名字 → 那一份对象（小写名做键）。同名跨模式只留第一条：字典回来的顺序已经是「本账号模式优先」。 */
function csObjIndex() {
  const o = window.__csObj;
  const idx = new Map();
  (o && o.list ? o.list : []).forEach(x => {
    const k = String(x.name || "").toLowerCase();
    if (k && !idx.has(k)) idx.set(k, x);
  });
  window.__csObjIdx = idx;
}

/** 本地前缀匹配（不区分大小写）；owner 是用户已经打进来的属主，给了就只在这个属主底下找 */
function csObjCands(word, owner) {
  const idx = window.__csObjIdx;
  if (!idx || !idx.size) return [];
  const w = String(word || "").toLowerCase();
  const o = String(owner || "").toLowerCase();
  const out = [];
  for (const [k, v] of idx) {
    if (o && String(v.owner || "").toLowerCase() !== o) continue;
    if (w && !k.startsWith(w)) continue;
    out.push(v);
    if (out.length >= CS_HINT_LIMIT) break;
  }
  return out;
}

const csObjTypeLabel = t => ({ TABLE: "表", VIEW: "视图", SYNONYM: "同义词" })[String(t || "").toUpperCase()]
  || String(t || "").toLowerCase() || "?";

/** 光标前那一段（连着点号一起）拆成「点前那截 / 正在打的这截」——三处提示（对象名、列、函数）共用同一份取词口径。 */
function csTokenBefore(cm) {
  const cur = cm.getCursor();
  const before = (cm.getLine(cur.line) || "").slice(0, cur.ch);
  const m = /[.\w$#]+$/.exec(before);
  const token = m ? m[0] : "";
  const dot = token.lastIndexOf(".");
  window.__csHintAt = cur;            // 后台那份清单回来时还停在同一个位置，才当场重弹一次
  return { cur, token, dot, owner: dot >= 0 ? token.slice(0, dot) : "", word: dot >= 0 ? token.slice(dot + 1) : token };
}

function csTableHint(cm, manual) {
  const t = csTokenBefore(cm);
  const tokType = String((cm.getTokenAt(t.cur).type) || "");
  // 字符串字面量与注释里不弹：那里面出现 't_hc' 是值，不是要写表名
  if (/str|comment|meta/.test(tokType)) return CodeMirror.Pass;
  const { owner, word } = t;
  // 打过点（别名. ／ 表名. ／ 属主.）就是明确信号：这一段底下的东西本来就该列出来，一个字母也弹；
  // 没打点时还是要满 2 个字母——刚打下第一个字母就弹会碍事（第 65 轮那条口径不动）
  if (!manual && word.length < CS_HINT_MIN && t.dot <= 0) return CodeMirror.Pass;
  // 第 70 轮：点号前面那截先当「这一句里的表」认一次——认出来就提示这张表的列，认不出才当属主
  if (t.dot >= 0 && owner) {
    const tbl = csTableOf(owner);
    if (tbl) return csColHint(cm, tbl);
  }
  return csNameHint(cm, t.cur, word, owner, manual);
}

/** 普通词（还没打点，或那截点前名字认不出是表）＝库里那份对象名 + 这一家的内建函数／伪列 + 库里人建的函数／过程，
 *  三份按这个顺序摆（对象名是主角、内建不碰库、人建的那份要问库）；已经打了属主就按那个属主过滤库里那两份，内建那一份不掺进来。 */
function csNameHint(cm, cur, word, owner, manual) {
  const list = csObjCands(word, owner);
  const bi = csBuiltinCands(word, owner, manual);
  const rts = csRoutineCands(word, owner);
  if (!rts.length) csRoutinesLoad(false);        // 函数那份第一次用到才问库，后台发一趟，这一趟先摆表名（跟手优先）
  if (!list.length && !bi.length && !rts.length) return CodeMirror.Pass;
  const items = list.map(c => ({ text: c.name, displayText: `${c.name}  —  ${csObjTypeLabel(c.type)}${c.owner ? " · " + c.owner : ""}` }))
    .concat(bi.map(b => ({ text: b.name, displayText: `${b.name}  —  ${b.tag} · ${PF_BUILTIN[csBuiltinGroup()].label}（不碰库）` })))
    .concat(rts.map(r => ({ text: r.name,
      displayText: `${r.name}  —  ${String(r.kind || "").toUpperCase() === "PROCEDURE" ? "过程" : "函数"}${r.owner ? " · " + r.owner : ""}` })));
  return { list: items, from: { line: cur.line, ch: cur.ch - word.length }, to: cur };
}

/** 起提示。编辑器没挂上（回落纯文本框）时这颗就是空动作，状态行会照实说为什么没有提示。 */
function csShowObjHint(cm, manual) {
  if (!window.CodeMirror || !cm || !cm.showHint) return;
  cm.showHint({ hint: c => csTableHint(c, manual), completeSingle: false, sort: false, closeOnUnfocus: true });
}

/** 后台那份清单回来时人还停在同一个位置、提示也还开着 → 当场重弹一次，不用等下一趟键盘（跟手）。
 *  位置一动就不重弹：那是人在继续打字，硬弹一次会把选区抢回去。 */
function csHintRepop() {
  const cm = window.__csCm, a = window.__csHintAt;
  if (!cm || !a || !cm.state || !cm.state.completionActive) return;
  const cur = cm.getCursor();
  if (cur.line !== a.line || cur.ch !== a.ch) return;
  csShowObjHint(cm, false);
}

/* ==================== 第 70 轮：打 别名. 提示那张表的字段 + 普通词连函数／过程一起提示 ====================
   用户拍板那条口径逐字落地：「不需要一次性从数据库把这些都加载出来，第一次使用的时候去查询一次，
   然后再缓存到平台库里面就行了，然后已经缓存的，可以一天去更新一次看是否有表结构变动，或者手动加载也行
   （就是三击表名的时候就顺便把这个加载字段的事情做了）」。
   ① 「缓存到平台库」是后端那张 env_column_cache／env_routine_cache（顶 24 小时），浏览器这一份只当
      「同一趟会话里不多发一次请求」的备忘——所以刷新页面不算丢，下一趟照样几毫秒命中，一条业务库查询都不发。
   ② 「别名 → 哪张表」这条映射库里没有这个事实（是你自己起的名字），只能在浏览器里从语句原文认，见 {@link csAliasMap}。
   ③ 「手动加载」＝三击表名那一趟：/table-shape 里的列档就地落缓存，前端随即作废这一条数据源的备忘。
   跟手还是硬门槛：备忘命中时同步出候选，一次网络往返都不发；没命中时这一趟让路，回话后按眼前的光标重算区间，
   位置或那截名字已经变了就不弹——绝不把上一张表的列插进当前这个字里。 */
const CS_COL_MEMO_MS = 10 * 60 * 1000;   // 浏览器备忘的时效；能不能顶一天看后端那 24 小时，到期后端自己回库
const CS_ROUTINE_HINT_LIMIT = 5;         // 函数一次最多带这几条：表名那 10 条还是主角，别把提示挤成函数清单

/* ==================== 第 71 轮：内建函数与伪列的提示（按方言自带一份，0 请求、不进缓存） ====================
   用户那句「substr／to_char／sysdate 这种函数为什么都没提示」——根因不是上限也不是缓存：
   这几颗<b>压根不是库里的对象</b>。ALL_OBJECTS／information_schema 里查不到它们（它们编译在引擎的 SQL
   解析器里，不是任何用户建的东西），所以「问库」这条通路永远提示不出它们——第 70 轮那份函数清单
   能提示的是<b>人建的</b>函数／过程，两件事。要提示只有一条路：按方言自带一份名单，在浏览器里比前缀。
   这一份名单的性质因此和库里那份完全不同：0 请求、不进平台库、不受「剔系统对象」影响、也不冒充完整
   （只摆各家写语句最常遇到的那几十颗；认不出的一律不提示，手写语句一条都不受它影响——同一条硬口径）。
   名单来源是各家官方文档里的内建函数分类（Oracle 单行函数／日期／转换／聚合，MySQL 与 SQL Server 与
   PostgreSQL 的字符串／数字／日期时间／控制流／聚合，SQLite 的核心函数），不是从哪个库里捞的。 */
const CS_BUILTIN_HINT_LIMIT = 5;         // 内建一次最多带这几条：仍然让对象名那 10 条当主角
const CS_BUILTIN_MIN = 3;                // 自动起提示要满 3 个字母（两个字母就混进一堆内建词会碍事）；Ctrl+Space 不受这条限制

/** 按方言分三档各摆一份：<b>cols</b>＝伪列／特殊名（不是函数，不用带括号），<b>tbls</b>＝引擎自带的那张表
 *  （Oracle 的 DUAL——第 71 轮后端把 PUBLIC 公共同义词剔掉了，这一颗改由这里给），<b>fns</b>＝内建函数。
 *  各自按字母序摆（库里回来的清单也是这个顺序，界面上好扫）。分档不是好看的：把 db_name() 说成「伪列」是假线索。
 *  键＝编辑器那一档的名字（和 pfCmDialect 同一份拼写，这里不再自己拆字符串——见 csBuiltinGroup）。 */
const PF_BUILTIN = {
  "text/x-plsql": { label: "Oracle／达梦",
    cols: ["rownum", "rowid", "sysdate", "systimestamp", "uid"],
    tbls: ["dual"],
    fns: ["abs", "add_months", "ascii", "avg", "cast", "ceil", "chr", "concat", "count", "decode",
      "dense_rank", "empty_clob", "empty_blob", "extract", "floor", "hextoraw", "instr", "lag", "last_day",
      "lead", "length", "listagg", "lower", "lpad", "ltrim", "max", "md5", "min", "mod", "months_between",
      "next_day", "nvl", "nvl2", "rawtohex", "regexp_like", "regexp_replace", "regexp_substr", "replace",
      "round", "rpad", "rtrim", "sign", "soundex", "stddev", "substr", "sum", "to_blob", "to_char",
      "to_clob", "to_date", "to_number", "to_timestamp", "trunc", "unistr", "upper", "variance"] },
  "text/x-mysql": { label: "MySQL 系",
    cols: [],
    tbls: [],
    fns: ["abs", "avg", "cast", "ceil", "ceiling", "char_length", "coalesce", "concat", "concat_ws",
      "connection_id", "convert", "count", "curdate", "curtime", "database", "date", "date_add",
      "date_format", "date_sub", "datediff", "day", "extract", "floor", "found_rows", "from_unixtime",
      "group_concat", "hour", "if", "ifnull", "instr", "last_insert_id", "lead", "left", "length",
      "locate", "lower", "lpad", "ltrim", "max", "md5", "min", "mod", "month", "now", "nullif", "rand",
      "right", "round", "row_count", "row_number", "rpad", "rtrim", "schema", "second", "sha1", "sha2",
      "sign", "str_to_date", "substring", "sum", "timestamp", "timestampdiff", "trim", "truncate",
      "unix_timestamp", "upper", "uuid", "version", "year"] },
  "text/x-mssql": { label: "SQL Server",
    cols: ["current_user", "session_user", "system_user"],
    tbls: [],
    fns: ["abs", "ascii", "avg", "cast", "ceiling", "char", "coalesce", "concat", "convert", "count",
      "count_big", "datalength", "dateadd", "datediff", "datepart", "day", "db_name", "degrees", "floor",
      "format", "getdate", "getutcdate", "host_name", "iif", "isnull", "isnumeric", "len", "left", "log",
      "lower", "ltrim", "max", "min", "month", "newid", "nullif", "object_id", "objectproperty", "pi",
      "power", "replace", "replicate", "reverse", "round", "row_number", "rtrim", "schema_id",
      "schema_name", "soundex", "sqrt", "str", "stuff", "substring", "sum", "sysdatetime", "unicode",
      "upper", "year"] },
  "text/x-pgsql": { label: "openGauss",
    cols: ["current_date", "current_time", "current_timestamp", "localtimestamp"],
    tbls: [],
    fns: ["abs", "age", "array_agg", "avg", "cast", "ceil", "ceiling", "coalesce", "concat", "concat_ws",
      "count", "current_database", "current_schema", "date_trunc", "decode", "encode", "extract", "floor",
      "gen_random_uuid", "greatest", "least", "length", "lower", "lpad", "ltrim", "md5", "max", "min",
      "mod", "nextval", "now", "nullif", "position", "random", "round", "row_number", "rpad", "rtrim",
      "split_part", "sqrt", "strpos", "string_agg", "substr", "substring", "sum", "to_char", "to_date",
      "to_number", "to_timestamp", "trunc", "upper"] },
  "text/x-sqlite": { label: "sqlite",
    cols: [],
    tbls: [],
    fns: ["abs", "avg", "cast", "ceil", "changes", "char", "coalesce", "concat", "count", "date",
      "datetime", "floor", "format", "group_concat", "hex", "ifnull", "instr", "julianday",
      "last_insert_rowid", "length", "lower", "ltrim", "max", "min", "mod", "printf", "quote", "random",
      "randomblob", "replace", "round", "rtrim", "sign", "sqlite_version", "strftime", "sum", "substr",
      "time", "total", "total_changes", "typeof", "unixepoch", "upper"] },
  "text/x-sql": { label: "标准 SQL",
    cols: ["current_date", "current_time", "current_timestamp", "current_user", "session_user"],
    tbls: [],
    fns: ["abs", "avg", "cast", "ceil", "ceiling", "char_length", "coalesce", "concat", "count", "floor",
      "left", "length", "lower", "ltrim", "max", "min", "mod", "nullif", "octet_length", "position",
      "power", "repeat", "replace", "right", "round", "row_number", "rtrim", "sign", "sqrt", "substr",
      "substring", "sum", "trim", "upper"] },
};

/** 眼前这条数据源吃哪一份名单——键直接取 pfCmDialect 那一档的名字（同一份拼写，不再自己拆字符串）；
 *  认不出库类型时 pfCmDialect 回的就是 text/x-sql，也就是「标准 SQL」那一组，绝不冒充「按某一家的内建在提示」。
 *  第 71 轮实测出来的真缺陷：旧版按 mode.split("/")[1] 拆，拿到的是 "x-plsql"，PF_BUILTIN 里没这一颗，
 *  于是 Oracle／达梦 一直在吃「标准 SQL」那份——to_char／rownum／dual 全都不出，状态行还照实说着「标准 SQL」，两边都没骗人，骗的是功能本身。 */
function csBuiltinGroup() {
  return pfCmDialect((csSelEnv() || {}).db_type_eff || "").mode;
}

/** 内建那一截候选：只比前缀、不区分大小写；打了「属主.」就不掺进来（内建不属于任何属主，掺进去是假线索）。
 *  档位由 {@link PF_BUILTIN} 自己说（伪列／内建表／函数），界面上念的是档位，不是我临场编的说法。 */
function csBuiltinCands(word, owner, manual) {
  if (owner) return [];
  const w = String(word || "").toLowerCase();
  if (!manual && w.length < CS_BUILTIN_MIN) return [];
  const g = PF_BUILTIN[csBuiltinGroup()];
  if (!g) return [];
  const out = [];
  [["内建伪列", g.cols], ["内建表", g.tbls], ["内建函数", g.fns]].forEach(pair => {
    (pair[1] || []).forEach(n => { if (!w || n.startsWith(w)) out.push({ name: n, tag: pair[0] }); });
  });
  return out.slice(0, CS_BUILTIN_HINT_LIMIT);
}

/** FROM／JOIN／UPDATE／INTO 后面那截当表，紧跟的一个词当别名（AS 可省）。纯读整框原文，不发请求、不碰库。 */
const CS_ALIAS_STOP = new Set(("where set values on using group order limit offset having select from join inner "
  + "left right full outer cross union all as and or not for with distinct connect start prior minus intersect "
  + "insert update delete into when then else end case return dual table index force ignore").split(" "));
function csAliasMap() {
  const m = new Map();
  const text = csSqlGet();
  const re = /\b(?:from|join|update|into)\s+([`"\[]?[\w$.#]+[`"\]]?)/gi;
  let g;
  while ((g = re.exec(text)) !== null) {
    const tbl = String(g[1]).replace(/[`"\[\]]/g, "");
    if (!tbl) continue;
    m.set(tbl.toLowerCase(), tbl);            // 真实表名自己也能带那点（FROM T_HCGGL ... T_HCGGL.ID）
    const a = /^\s+(?:as\s+)?([`"]?)([A-Za-z_][\w$#]*)\1(?![\w$.#])/.exec(text.slice(g.index + g[0].length));
    if (a && !CS_ALIAS_STOP.has(String(a[2]).toLowerCase())) m.set(a[2].toLowerCase(), tbl);
    if (m.size > 400) break;                  // 防呆：整框是巨型文件时，别为一次提示把解析做满
  }
  return m;
}

/** 点号前面那一截到底指哪张表：先按这一句里的别名／表名认，再翻本地那份对象名清单；认不出＝它是属主（SCOTT.），照旧提示对象名。 */
function csTableOf(head) {
  const h = String(head || "").replace(/[`"\[\]]/g, "");
  if (!h) return null;
  const byName = csAliasMap().get(h.toLowerCase());
  if (byName) return byName;
  const idx = window.__csObjIdx;
  const o = idx && idx.get(h.toLowerCase().split(".").pop());
  // 只把表和视图当「有点号就提示列」的对象；同义词那一段名字在字典里查不到列（要顺着同义词绕一层），仍按对象名提示
  if (o && /^(TABLE|VIEW)$/i.test(String(o.type || ""))) return o.owner ? (o.owner + "." + o.name) : String(o.name);
  return null;
}

const csColKey = (envId, tbl) => String(envId) + "|" + String(tbl).toLowerCase();
function csColsMemo() { return window.__csCols || (window.__csCols = {}); }

/** 本地这一份还能不能用：上一次「没取到」不算结论（下一趟照旧回库里再问），满 10 分钟也不算（后端那份到 24 小时会自己回库） */
function csColsCached(envId, tbl) {
  const M = csColsMemo()[csColKey(envId, tbl)];
  if (!M || M.loading || M.error) return null;
  return Date.now() - (M.at || 0) < CS_COL_MEMO_MS ? M : null;
}

/** 向这一张表的列发一趟。同一张表在飞的只发一次；后端是缓存优先，命中平台库就是几毫秒、一条业务库查询都不发。 */
function csColsAsk(envId, tbl) {
  const memo = csColsMemo(), k = csColKey(envId, tbl);
  if (memo[k] && memo[k].promise) return memo[k].promise;
  const prev = memo[k];
  // 刚取不到过：按住 10 分钟不自动重试（不然停在 别名. 上每敲一个字发一趟）。要立刻再试就三击表名【🪜 看结构】，那条路会把这一张的备忘清掉
  if (prev && prev.error && Date.now() - (prev.at || 0) < CS_COL_MEMO_MS) return Promise.resolve(prev);
  memo[k] = { loading: true, cols: [], error: "", at: Date.now() };
  csPaintObjState();
  const p = api("/api/db-metadata/columns?envId=" + encodeURIComponent(envId) + "&table=" + encodeURIComponent(tbl))
    .catch(e => ({ ok: false, error: "接口不通（/api/db-metadata/columns）：" + ((e && e.message) || e) }))
    .then(r => {
      memo[k] = (r && r.ok)
        ? { loading: false, cols: r.columns || [], status: r.status, owner: r.owner, note: r.note,
            source: r.source, refreshedAt: r.refreshedAt, cached: r.cached !== false, error: "", at: Date.now() }
        : { loading: false, cols: [], error: (r && r.error) || "后端没回 ok", at: Date.now() };
      csPaintObjState();
      csHintRepop();
      return memo[k];
    });
  memo[k].promise = p;
  return p;
}

/** 把一份列摆成候选。区间按这一刻的光标重算，并核对「点前那一截」还是同一张表——等待期间人换了地方就不弹。 */
function csColItems(cm, tbl, M) {
  const t = csTokenBefore(cm);
  if (t.dot < 0 || String(csTableOf(t.owner) || "").toLowerCase() !== String(tbl).toLowerCase()) return { list: [] };
  const w = String(t.word || "").toLowerCase();
  const list = (M.cols || []).filter(c => !w || String(c.name || "").toLowerCase().startsWith(w)).slice(0, CS_HINT_LIMIT);
  if (!list.length) return { list: [] };
  return {
    list: list.map(c => ({ text: c.name, displayText: `${c.name}  —  ${c.type || "?"}`
      + (c.nullable === "否" ? " · 非空" : "") + (c.comment ? " · " + c.comment : "") })),
    from: { line: t.cur.line, ch: t.cur.ch - t.word.length }, to: t.cur
  };
}

function csColHint(cm, tbl) {
  const env = csSelEnv();
  if (!env) return CodeMirror.Pass;
  const hit = csColsCached(env.id, tbl);
  if (hit) return csColItems(cm, tbl, hit);
  return csColsAsk(env.id, tbl).then(M => (M && !M.error) ? csColItems(cm, tbl, M) : { list: [] });
}

/** 函数／过程那一份：一条数据源一份。清单里只有名字／属主／种类，参数签名仍然是【📡 读签名】那一条事实，不在这里重复。 */
function csRoutineCands(word, owner) {
  const env = csSelEnv(), r = window.__csRt;
  if (!env || !r || r.loading || r.error || String(r.envId) !== String(env.id)) return [];
  const w = String(word || "").toLowerCase(), o = String(owner || "").toLowerCase();
  const out = [];
  for (const x of (r.list || [])) {
    if (o && String(x.owner || "").toLowerCase() !== o) continue;
    if (w && !String(x.name || "").toLowerCase().startsWith(w)) continue;
    out.push(x);
    if (out.length >= CS_ROUTINE_HINT_LIMIT) break;
  }
  return out;
}

async function csRoutinesLoad(refresh) {
  const env = csSelEnv();
  if (!env) { window.__csRt = null; csPaintObjState(); return; }
  const memo = window.__csRtByEnv || (window.__csRtByEnv = {});
  const M = memo[env.id];
  if (refresh) delete memo[env.id];
  else if (M && !M.error && Date.now() - (M.at || 0) < CS_OBJ_MEMO_MS) { window.__csRt = M; csPaintObjState(); return; }
  const have = window.__csRt;
  // 这颗每敲一个字都会被叫一次（提示要连函数一起摆），命中备忘／在飞／已是这一条库的都当场返回——一次请求都不发。
  // 取不到也一样按住 10 分钟不自动重试（否则每敲一个字发一趟），要立刻再试就点【ƒ ⟳】——手动能力没收走。
  // 代次也只在真要发请求那一档才加：在飞时继续打字会不停进来，提前加会让那份回话被自己作废、清单永远到不了。
  if (!refresh && have && String(have.envId) === String(env.id)
      && (!have.error || Date.now() - (have.at || 0) < CS_OBJ_MEMO_MS)) { csPaintObjState(); return; }
  const gen = window.__csRtGen = (window.__csRtGen || 0) + 1;
  window.__csRt = { envId: env.id, list: [], loading: true, error: "" };
  csPaintObjState();
  let r;
  try {
    r = await api("/api/db-metadata/routines?envId=" + encodeURIComponent(env.id) + (refresh ? "&refresh=1" : ""));
  } catch (e) { r = { ok: false, error: "接口不通（/api/db-metadata/routines）：" + ((e && e.message) || e) }; }
  if (window.__csRtGen !== gen) return;          // 期间切了数据源／页，或又点了一次手工重取：这一份回话已经不相干
  const dbType = env.db_type_eff || "";
  if (!r || !r.ok) {
    window.__csRt = { envId: env.id, dbType, list: (M && M.list) || [], loading: false,
                      error: (r && r.error) || "后端没回 ok", at: Date.now() };
  } else {
    const o = { envId: env.id, dbType, list: r.routines || [], status: r.status, truncated: !!r.truncated,
                maxNames: r.maxNames, source: r.source, refreshedAt: r.refreshedAt, note: r.note,
                sysRule: r.sysRule || "", error: "", loading: false, at: Date.now() };
    window.__csRt = o;
    memo[env.id] = o;                            // na 也存：这一家没这东西不会一夜之间就有了，别每趟都回库确认
  }
  csPaintObjState();
  csHintRepop();
}

/** 三击／读结构这一趟后端顺手把列落进了平台库：浏览器这份作废，下一趟直接读到刚落的那一份（只清这一条数据源） */
function csColsInvalidate(envId) {
  const memo = csColsMemo(), p = String(envId) + "|";
  Object.keys(memo).forEach(k => { if (k.startsWith(p)) delete memo[k]; });
  csPaintObjState();
}

/** 对象名清单按库各存一份（第 69 轮：数据源跟页走之后，来回切页不能每次重发一趟查询——跟手是硬门槛）。
 *  时效与后端那档进程内缓存同口径 10 分钟；【⟳ 重取对象名】清掉这一页这一条库的备忘，真的强制回库里问。 */
const CS_OBJ_MEMO_MS = 10 * 60 * 1000;

async function csObjectsLoad(refresh) {
  const env = csSelEnv();
  if (!env) { window.__csObj = null; window.__csObjIdx = null; csPaintObjState(); return; }
  const memo = window.__csObjByEnv || (window.__csObjByEnv = {});
  const M = memo[env.id];
  if (refresh) delete memo[env.id];
  else if (M && !M.error && Date.now() - (M.at || 0) < CS_OBJ_MEMO_MS) {   // 命中备忘：不发请求，只把这一份名单接到界面上
    window.__csObj = M; csObjIndex(); csPaintObjState(); return;
  }
  const have = window.__csObj;
  // 代次只在真要发请求这一档才加（第 71 轮实测出来的）：在飞时再进来一趟（切页／数据源事件连发）若提前加，
  // 第一趟那份回话会被自己判成「已经不相干」而丢掉，清单就永远停在「正在后台取…」，只能手点【⟳ 重取】才活。
  if (!refresh && have && String(have.envId) === String(env.id) && !have.error) { csPaintObjState(); return; }
  const gen = window.__csObjGen = (window.__csObjGen || 0) + 1;
  window.__csObj = { envId: env.id, dbType: env.db_type_eff || "", list: [], truncated: false, loading: true, error: "" };
  window.__csObjIdx = null;
  csPaintObjState();
  let r;
  try {
    r = await api("/api/db-metadata/objects?envId=" + encodeURIComponent(env.id) + (refresh ? "&refresh=1" : ""));
  } catch (e) { r = { ok: false, error: "接口不通（/api/db-metadata/objects）：" + ((e && e.message) || e) }; }
  if (window.__csObjGen !== gen) return;      // 期间又切了数据源／页／点了重取：这一份回话已经不相干，别画到眼前这一条上
  const dbType = env.db_type_eff || "";
  if (!r || !r.ok) {
    // 失败只进「眼前这一格」，不进备忘：下一趟（切回来或再点一次）还要真去库里问
    window.__csObj = { envId: env.id, dbType, list: (M && M.list) || [], truncated: !!(M && M.truncated),
                       maxNames: M && M.maxNames, loading: false, error: (r && r.error) || "后端没回 ok", at: Date.now() };
    window.__csObjIdx = null;
    if (M) csObjIndex();                       // 库里刚问失败但本地还留着上一份：提示照旧能用，状态行照实说这一趟取不到
  } else {
    const o = { envId: env.id, dbType, list: r.objects || [], truncated: !!r.truncated,
                source: r.source, maxNames: r.maxNames, sysRule: r.sysRule || "",
                error: "", loading: false, at: Date.now() };
    window.__csObj = o;
    memo[env.id] = o;
    csObjIndex();
  }
  csPaintObjState();
}

/** 手动兜底（第 60 轮那条「不许收走手动能力」的规矩）：本地清单被上限截断、或库里刚建的表还没进缓存时，
 *  拿光标前那段词向库里问一次 LIKE，结果并进本地清单。用户主动点，绝不每敲一个字发一趟。 */
async function csObjPrefix() {
  const env = csSelEnv();
  if (!env) return toast("先选数据源，再按前缀查库", true);
  const cm = window.__csCm;
  let word = "";
  if (cm) {
    const cur = cm.getCursor();
    const m = /[.\w$#]+$/.exec((cm.getLine(cur.line) || "").slice(0, cur.ch));
    const token = m ? m[0] : "";
    word = token.slice(token.lastIndexOf(".") + 1);
  } else {
    const ta = $("#csSql");
    const v = ta ? (ta.value || "").slice(0, ta.selectionStart || 0) : "";
    const m = /[.\w$#]+$/.exec(v);
    word = m ? m[0].slice(m[0].lastIndexOf(".") + 1) : "";
  }
  if (!word) return toast("光标前没有对象名片段：先打上几个字母（比如 t_hcgl），再点这一颗", true);
  const el = $("#csObjState");
  if (el) el.innerHTML = `按前缀 <b>${esc(word)}</b> 向库里查着…`;
  let r;
  try {
    r = await api("/api/db-metadata/objects?envId=" + encodeURIComponent(env.id) + "&prefix=" + encodeURIComponent(word));
  } catch (e) { r = { ok: false, error: "接口不通：" + ((e && e.message) || e) }; }
  if (!r || !r.ok) {
    csPaintObjState();
    return toast("按前缀查库没成：" + ((r && r.error) || "后端没回 ok"), true);
  }
  const o = window.__csObj || { envId: env.id, dbType: env.db_type_eff || "", list: [], truncated: false };
  if (String(o.envId) !== String(env.id)) o.list = [];          // 期间切了数据源：别把上个库的名字并进来
  const before = o.list.length;
  const seen = new Set(o.list.map(x => String(x.name).toLowerCase() + "\u0000" + String(x.owner || "").toLowerCase()));
  (r.objects || []).forEach(x => {
    const k = String(x.name).toLowerCase() + "\u0000" + String(x.owner || "").toLowerCase();
    if (!seen.has(k)) { seen.add(k); o.list.push(x); }
  });
  o.error = ""; o.loading = false; o.truncated = o.truncated || !!r.truncated;
  window.__csObj = o;
  csObjIndex();
  csPaintObjState();
  toast(`按前缀「${word}」向库里补取 ${o.list.length - before} 条，已并入本地清单（一共 ${o.list.length} 条）`
    + (o.list.length - before === 0 ? "——库里也没有以这段开头的对象" : ""));
}

/** 编辑器这一档恒显：挂上了不补字；还在懒加载路上只说「正在挂载」（这时候写「没有提示」是一句还没定的话）；
 *  确实挂不上才认回落框，并把为什么一起写上——「还没做」和「做不成」不是一回事。 */
function csEditorPhrase(sep) {
  if (window.__csCm) return "";
  if (window.__csCmPending) return sep + "<b style='color:var(--amber)'>编辑器正在挂载</b>";
  const why = window.__csCmErr
    ? esc(String(window.__csCmErr.message || window.__csCmErr).slice(0, 60))
    : "编辑器文件没加载上";
  return sep + "<b style='color:var(--amber)'>纯文本回落框，没有提示</b>（" + why + "）";
}

/** 状态行只在出事时说话（第 75／80 轮）：只留「取不到」这类真失败。
 *  截断、缓存、剔除口径这些说明不再摊在行上（用户 2026-12-11 明确要求撤掉这一行文字）。 */
function csPaintObjState() {
  const env = csSelEnv();
  const el = $("#csObjState");
  if (el) {
    let h = "";
    if (env && window.__csObj && !window.__csObj.loading && window.__csObj.error) {
      h = `对象名清单取不到（${esc(window.__csObj.error)}）——点【⟳】再试`;
    }
    h += csRtPhrase() + (env ? csEditorPhrase("；") : "");
    el.innerHTML = h;
  }
  csPaintColState(env);
  const row = $("#csStateRow"), o = $("#csObjState"), c = $("#csColState");
  if (row) row.style.display = ((o && o.innerHTML) || (c && c.innerHTML)) ? "" : "none";
}

/** 函数那一句：同样只留「取不到」。 */
function csRtPhrase() {
  const env = csSelEnv(), r = window.__csRt;
  if (!env) return "";
  if (!r || String(r.envId) !== String(env.id) || r.loading) return "";
  if (r.error) return `；<b style="color:var(--red)">函数清单取不到（${esc(r.error)}）</b>——点【ƒ ⟳】再试`;
  return "";
}

/** 列那一句：只留「取不到」（真失败）。在取／空／不落缓存不再逐条摊开。 */
function csPaintColState(env) {
  const el = $("#csColState");
  if (!el) return;
  if (!env) { el.innerHTML = ""; el.title = ""; return; }
  const memo = csColsMemo(), p = String(env.id) + "|";
  const bad = Object.keys(memo).filter(k => k.startsWith(p) && memo[k] && memo[k].error);
  el.innerHTML = bad.length ? `列提示：<b style="color:var(--red)">${bad.length} 张取不到</b>（下一趟照旧回库里再问）` : "";
  el.title = bad.map(k => String(memo[k].error || "")).join(" ｜ ").slice(0, 500);
}

/* ==================== 第 68 轮：点表名看结构（列／主键／唯一约束／索引／外键／检查约束） ====================
   拍板口径三条（用户 2026-11-03）：
   ① 摆整张表的结构，不只主键——列（含注释与默认值）、主键、唯一约束、索引、外键两个方向、检查约束。
   ② 入口在 ⑥ 台：三击表名或点工具条【🪜 看结构】，和「对象源码弹框」同一条路；同屏能把表名放回光标处。
      （第 69 轮按用户原话「现在是双击看属性，改成三击吧」把入口从双击换成了三击，双击只留「选词」。）
   ③ 本轮只做能真跑验证的三家系（Oracle／达梦、MySQL 系、sqlite）；SQL Server／openGauss 恒显
      「这一家本轮没做表结构通路」，绝不装成「库里读不到」。
   渲染是通用的：后端回 sections（每档 headers + rows + 三态 status + note + reason），前端照着画；
   后端多加一档，前端不用改一行。「库里真没有」和「没取到」画两种字——这是两种不同的事实。
   一趟点击一趟查，不缓存：表结构改了要当场看得见（与第 65 轮那份 10 分钟对象名清单不是一条口径）。 */

/** 光标所在那一段名字（连着属主的点号一起取）：CM 与回落 textarea 两条路同一个判据（第 61 轮那条「一个口径一个出口」）。 */
function csShapeWordAtCursor() {
  const cm = window.__csCm;
  let line = "", pos = 0;
  if (cm) {
    const cur = cm.getCursor();
    line = cm.getLine(cur.line) || "";
    pos = cur.ch;
  } else {
    const ta = $("#csSql");
    if (!ta) return "";
    line = ta.value || "";
    pos = ta.selectionStart || 0;
  }
  const before = /[.\w$#]*$/.exec(line.slice(0, pos))[0];
  const after = /^[.\w$#]*/.exec(line.slice(pos))[0];
  return (before + after).replace(/^\.+/, "").replace(/\.+$/, "");
}

/** 工具条那颗：拿光标那段当表名（没名字就开一格空的让人手填——手动能力绝不收走）。 */
function csShapeHere() {
  const env = csSelEnv();
  if (!env || !env.id) return toast("先在最上面选一个数据源：表结构要到库里读，没连谁什么都取不了", true);
  csShapeOpen(env.id, env.name, csShapeWordAtCursor(), "工具条【看结构】");
}

/** 三击落在哪儿就用哪一段名字。三击一定先经过双击，而双击那一刻浏览器／编辑器已经把鼠标底下那段选中，
 *  所以名字在双击时就记下来；第三下距太久（>1.2 秒）说明不是同一串手势，退回按当前光标取词。 */
let csShapeWordHint = "", csShapeWordHintAt = 0;
function csShapeGrabWord() { csShapeWordHint = csShapeWordAtCursor() || ""; csShapeWordHintAt = Date.now(); }
function csShapeTripleFire() {
  const w = (Date.now() - csShapeWordHintAt < 1200 && csShapeWordHint) ? csShapeWordHint : csShapeWordAtCursor();
  if (!w) return;                                  // 三击落在空白处：没有名字就不弹屏，手填走工具条那颗
  const env = csSelEnv();
  if (!env || !env.id) return toast("先在最上面选一个数据源：表结构要到库里读，没连谁什么都取不了", true);
  csShapeOpen(env.id, env.name, w, "三击语句里的 " + w);
}

/** 名字在不在本地那份对象名清单里——只当补充说明用，不拦查询（刚建的表、清单被截断都照样能查）。 */
function csShapeInList(table) {
  const idx = window.__csObjIdx;
  if (!idx || !idx.size) return "";
  const bare = String(table).split(".").pop().toLowerCase();
  return idx.has(bare) ? "" : "；<b style='color:var(--amber)'>这个名字不在本数据源的对象名清单里</b>（可能是清单被上限截断、库里刚建的还没进缓存，或拼错了）——照样向库里问了，下面以库里回的为准";
}

async function csShapeOpen(envId, envName, table, from, owner) {
  const m = modal(`<h3>🪜 表结构（直连库里读，只发写死的只读 SELECT）</h3>
    <div class="cs-state"><b>数据源：${esc(envName || ("#" + envId))}（#${envId}）</b>
      <span class="muted" data-sh="hint">还没向库里发任何东西</span></div>
    <div data-sh="own" class="mt" style="font-size:12px"></div>
    <div class="row mt" style="gap:8px;align-items:center;flex-wrap:wrap">
      <label class="f" style="margin:0">表名</label>
      <input data-sh="table" style="flex:1;min-width:240px" placeholder="TABLE 或 OWNER.TABLE" value="${esc(table || "")}">
      <button class="small" data-sh="go">🔁 读结构</button></div>
    <div data-sh="where" class="muted mt" style="font-size:12px">入口：${esc(from || "")}${csShapeInList(table)}</div>
    <div data-sh="out" class="mt"></div>
    <div data-sh="ddl" class="mt"></div>
    <div data-sh="sqls" class="mt"></div>
    <div class="actions">
      <button class="ghost" data-sh="cp">📋 复制表名</button>
      ${$("#csSql") ? `<button class="ghost" data-sh="ins">↩ 把表名插到光标处</button>` : ""}
      <button class="ghost" data-sh="edit">✏️ 编辑表结构</button>
      <button data-sh="close">关闭</button></div>`, "wide");
  const q = k => m.querySelector(`[data-sh="${k}"]`);
  const name = () => (q("table").value || "").trim();
  m.__owner = owner || "";                 // 界面点定的那一个属主；空＝让后端自己定（命中 1 个用它，多个取这个账号自己的）
  m.__envId = envId; m.__envName = envName || ("#" + envId);   // 第 74 轮：编辑态应用脚本要认这一条数据源，不跟眼前 SQL 页签走
  const run = async () => {
    const t = name();
    if (!t) { q("hint").textContent = "表名是空的，没向库里发任何东西"; q("out").innerHTML = `<div class="empty">填一个表名再点【🔁 读结构】</div>`; q("own").innerHTML = ""; return; }
    const gen = m.__gen = (m.__gen || 0) + 1;
    q("hint").textContent = "读取中…（新开一条只读连接，先问属主再逐档查字典视图）";
    q("own").innerHTML = "";
    m.__shapeOwner = "";
    m.__shape = null;                      // 第 74 轮：重读就把上一份快照作废——编辑态绝不拿陈旧结构去 diff
    // 结构一重读，眼前这份建表语句就不一定是那一张表／那一个属主的了：当场收回「还没问」的样子
    csDdlIdle(m, "结构在重读，建表语句这一档跟着作废——绝不摆上一个表名或上一个属主的脚本");
    q("out").innerHTML = `<div class="empty">正在向库里读 ${esc(t)} 的结构…</div>`;
    let r;
    try {
      r = await api("/api/db-metadata/table-shape?envId=" + encodeURIComponent(envId) + "&table=" + encodeURIComponent(t)
        + (m.__owner ? "&owner=" + encodeURIComponent(m.__owner) : ""));
    } catch (e) { r = { ok: false, error: "接口不通（/api/db-metadata/table-shape）：" + ((e && e.message) || e) }; }
    if (m.__gen !== gen || !m.isConnected) return;     // 期间又点了重取／换了属主／关了弹框：这一份回话已经不相干
    if (!r) r = { ok: false, error: "请求没回来（后端不通或超时），这一趟没拿到任何东西" };
    if (!r.ok) {
      q("hint").textContent = "没取到";
      q("out").innerHTML = `<div class="result-fail">${esc(r.error || "后端没回原因")}</div>`;
      q("sqls").innerHTML = "";
      csDdlIdle(m, "结构这一趟没取到，建表语句也没问：表名／数据源对上以后再各点各的");
      q("where").innerHTML = `入口：${esc(from || "")}${csShapeInList(t)}`;
      return;
    }
    const secs = r.sections || [];
    const okN = secs.filter(s => s.status === "ok").length;
    const naN = secs.filter(s => s.status === "na").length;
    const badN = secs.length - okN - naN;
    q("hint").innerHTML = `库类型 <b>${esc(r.dbType || "未识别")}</b> · ${okN}/${secs.length} 档取到`
      + (naN ? ` · ${naN} 档这一家库没这个维度` : "")
      + (badN ? ` · <b style="color:var(--red)">${badN} 档没取到</b>` : "")
      + ` · ${r.latencyMs || 0}ms`
      + ` · 每档最多摆 ${r.maxRows || 100} 条`
      + (r.owner ? ` · 这一屏摆的是 <b>${esc(r.owner)}</b> 那一份` : "");
    q("own").innerHTML = csShapeOwnerHtml(r, t);
    m.__shapeOwner = r.owner || "";        // 建表语句那一趟要跟着这一屏摆的那一份走，不能各问各的
    m.__shape = r; m.__shapeTable = t;     // 第 74 轮：编辑态对着这一份刚读到的快照改（增删字段／索引、改长度）
    q("out").innerHTML = secs.length ? secs.map(csShapeSectionHtml).join("")
      : `<div class="empty">后端一档都没回：这一条要报，界面不编</div>`;
    // 第 70 轮：这一趟后端已经把列档落进平台库＝「三击顺便把这张表的字段加载了」。
    // 浏览器那份备忘随即作废，下一趟打 别名. 直接读到刚落的那一份，一条业务库查询都不多问。
    csColsInvalidate(envId);
    const ds = r.dictSqls || [];
    q("sqls").innerHTML = `<details class="mt"><summary>实际发给库里的只读语句（${ds.length} 条）</summary>
      ${ds.length ? ds.map(x => `<pre class="json" style="white-space:pre-wrap">${esc(x)}</pre>`).join("")
        : `<div class="empty">这一趟没向库里发任何语句</div>`}</details>`;
    q("where").innerHTML = `入口：${esc(from || "")}${csShapeInList(t)}`;
    csDdlIdle(m, "结构这一趟取到了；建表语句还没向库里问——点上面那颗才问。DBMS_METADATA 那几条比字典视图慢，"
      + "不并进三击这一趟（这一屏要的是跟手）");
  };

  /* 第 72 轮：建表语句单独一趟。属主跟着眼前这一屏走——点过候选就用钉住的那一个，没点过用后端刚定出的那一份，
     所以这里说的「建表语句」和上面摆的列是同一张表，两处不会各问各的。 */
  const ddlRun = async () => {
    const t = name();
    if (!t) { csDdlIdle(m, "表名那一格是空的，没向库里发任何东西"); return; }
    const own = m.__owner || m.__shapeOwner || "";
    const gen = m.__ddlGen = (m.__ddlGen || 0) + 1;
    const shapeGen = m.__gen || 0;
    m.__ddlBusy = true;
    const box = q("ddl");
    box.innerHTML = `<div class="card" style="padding:8px 10px;margin:0">
      <b>🧱 建表语句（DDL）</b>
      <span class="muted" style="font-size:12px">读取中…（另开一条只读连接，逐段问 DBMS_METADATA／sqlite_master）</span></div>`;
    let r;
    try {
      r = await api("/api/db-metadata/table-ddl?envId=" + encodeURIComponent(envId) + "&table=" + encodeURIComponent(t)
        + (own ? "&owner=" + encodeURIComponent(own) : ""));
    } catch (e) { r = { ok: false, error: "接口不通（/api/db-metadata/table-ddl）：" + ((e && e.message) || e) }; }
    // 期间重读了结构、改了表名／属主、或关了弹框：这一份回话已经跟眼前那一张表不相干，只丢不画
    if (m.__ddlGen !== gen || m.__gen !== shapeGen || name() !== t || !m.isConnected) { m.__ddlBusy = false; return; }
    m.__ddlBusy = false;
    if (!r) r = { ok: false, error: "请求没回来（后端不通或超时），这一趟没拿到任何东西" };
    m.__ddl = r.ok ? r : null;
    box.innerHTML = csDdlHtml(r, t);
  };

  q("go").onclick = run;
  q("table").onkeydown = e => { if (e.key === "Enter") run(); };
  // 改了表名：原先点定的那个属主不再相干，退回「后端自己定」——绝不拿上一个名字的属主去问这一张表；
  // 已经读回来的建表语句同样不再相干，当场收回（陈旧脚本贴进语句框，比不给脚本更害人）
  q("table").oninput = () => {
    m.__owner = "";
    if (m.__ddl || m.__ddlBusy) csDdlIdle(m, "表名改了：这一份建表语句不再相干，已当场收回——点上面那颗重问");
  };
  // 建表语句这一档的三颗按钮都在同一枚容器里，用一颗委托监听接住（重画后不用重新挂）
  q("ddl").onclick = async e => {
    const b = e.target.closest("[data-ddl]"); if (!b) return;
    const k = b.getAttribute("data-ddl");
    if (k === "go") { ddlRun(); return; }
    const r = m.__ddl;
    if (!r) return toast("还没读到建表语句：先点【🧱 读建表语句】", true);
    const s = String(r.script || "");
    if (k === "cp") {
      if (!s) return toast("一整段没拼出来（上面每一段各自说了为什么），没有可复制的东西", true);
      try {
        await navigator.clipboard.writeText(s);
        toast(`已复制建表脚本 ${s.length} 字：在本页语句框里 Ctrl+V 贴进去，就能照着建同一张表`);
      } catch (err) { toast("复制失败：在「拼好的一整段」那块里全选后按 Ctrl+C", true); }
      return;
    }
    if (k === "ins") {
      if (!s) return toast("一整段没拼出来（上面每一段各自说了为什么），没有可插入的东西", true);
      const cm = window.__csCm;
      if (cm) { const c = cm.getCursor(); cm.replaceRange(s, c); cm.focus(); }
      else {
        const ta = $("#csSql");
        if (!ta) return toast("语句框不在眼前（切去别的页了），没插", true);
        const p = ta.selectionStart || 0;
        ta.value = (ta.value || "").slice(0, p) + s + (ta.value || "").slice(p);
        ta.selectionStart = ta.selectionEnd = p + s.length;
        csUserEdited();
      }
      toast(`已把 ${s.length} 字建表脚本插在光标处（只插入，没顶掉原有内容）`);
    }
  };
  // 候选那一行点一下＝钉住这个属主重问七档（还是这一枚弹屏，不重建；表结构那一趟本来就不缓存）
  q("own").onclick = e => {
    const b = e.target.closest("[data-own]"); if (!b) return;
    const o = b.getAttribute("data-own") || "";
    if (o === m.__owner) return;
    m.__owner = o;
    run();
  };
  m.__rerun = run;                         // 第 74 轮：编辑态应用成功后回来重读这一屏（列缓存已作废，结构要当场刷新）
  q("edit").onclick = () => csShapeEditOpen(m);
  q("close").onclick = () => m.remove();
  q("cp").onclick = async () => {
    const t = name();
    if (!t) return toast("表名是空的，没有可复制的东西", true);
    try { await navigator.clipboard.writeText(t); toast(`已复制表名 ${t}`); }
    catch (e) { toast("复制失败：在表名那一格里选中后按 Ctrl+C", true); }
  };
  const ins = q("ins");
  if (ins) ins.onclick = () => {
    const t = name();
    if (!t) return toast("表名是空的：先填或先读一次", true);
    const cm = window.__csCm;
    if (cm) { const c = cm.getCursor(); cm.replaceRange(t, c); cm.focus(); }
    else {
      const ta = $("#csSql");
      if (!ta) return toast("语句框不在眼前（切去别的页了），没插", true);
      const p = ta.selectionStart || 0;
      ta.value = (ta.value || "").slice(0, p) + t + (ta.value || "").slice(p);
      ta.selectionStart = ta.selectionEnd = p + t.length;
      csUserEdited();
    }
    toast(`已把 ${t} 插在光标处（只插入，没顶掉原有内容）`);
  };
  csDdlIdle(m, "还没向库里问：这一档点上面那颗才发一趟");
  if ((table || "").trim()) await run();
  else q("out").innerHTML = `<div class="empty">表名那一格是空的：三击语句里的表名，或在这里填一个再点【🔁 读结构】</div>`;
  return m;
}

/** 顶部那一行属主事实（第 69 轮，用户原话「少了一个关键属性，表属于哪个用户没有显示」）。
 *  四种话各画各的：命中几个／这一屏摆的是哪一份／库里没有这个名字／没取到／这一家库没这个维度（sqlite）。
 *  命中多个时每一个都列成可点的候选——点一下带 owner 重问七档，既不用手写 OWNER. 前缀，也绝不静默并成一套。 */
function csShapeOwnerHtml(r, typed) {
  const sec = (r.sections || []).find(s => s.key === "owner");
  const rows = r.owners || [];
  const cur = r.owner || "";
  if (!sec) return `<div style="color:var(--amber)">属主这一档后端没回：这一条要报，界面不编。</div>`;
  if (sec.status === "na") {
    return `<div class="muted">属主：${esc(sec.reason || "这一家库没有用户／属主这个维度")}——不是没取到，是这一家没这东西</div>`;
  }
  if (sec.status !== "ok") {
    return `<div style="color:var(--red)">属主这一档没从库里取到：${esc(sec.reason || "后端没回原因")}</div>`;
  }
  if (!rows.length) {
    return `<div style="color:var(--amber)">库里没有叫 ${esc(typed)} 的表或视图（这个账号看得见的字典视图里没有）`
      + `——所以下面每一档都是空的，不是这张表没列</div>`;
  }
  const prefix = String(typed || "").includes(".") ? String(typed).split(".")[0] : "";
  const one = rows.length === 1;
  const who = rows.find(x => String(x.owner || "") === String(cur)) || {};
  const chips = rows.map(x => {
    const o = String(x.owner || "");
    return `<button class="ghost small" data-own="${esc(o)}" style="${o === cur ? "font-weight:700;border-color:var(--ink,#333)" : ""}"
      title="点一下：换成这个用户名底下那一份，重新问七档（只读字典，一趟点击一趟查）">${esc(o)}`
      + ` <span class="muted" style="font-size:11px">${esc(x.kind || "—")}${x.comment ? ` · ${esc(x.comment)}` : ""}`
      + `${x.mine === "是" ? " · 这个账号自己的" : x.mine === "否" ? " · 不是这个账号的" : ""}</span></button>`;
  }).join("");
  return `<div class="row" style="gap:8px;align-items:center;flex-wrap:wrap"><b>属主</b>
      <span>${prefix ? `表名已经带了属主前缀 <b>${esc(prefix)}</b>，只问这一家`
        : one ? `这个名字在库里只命中 <b>1</b> 个用户`
          : `这个名字在库里命中 <b>${rows.length}</b> 个用户：不并成一套，一次摆一份`}</span>
      <span>这一屏摆的是 <b>${esc(cur || "（没定出属主）")}</b>（${esc(who.kind || "—")}${who.comment ? ` · ${esc(who.comment)}` : ""}）</span>
      ${who.mine === "是" ? `<b style="color:var(--green)">是这个账号（${esc(r.dbUser || "")}）自己的</b>`
        : who.mine === "否" ? `<span class="muted">不是这个账号（${esc(r.dbUser || "这条数据源没配用户名")}）自己的</span>`
          : `<span class="muted">${esc(who.mine || "")}</span>`}
    </div>
    ${one ? "" : `<div class="row mt" style="gap:6px;flex-wrap:wrap;align-items:center">
      <span class="muted">换一份看（点一下带 owner 重问七档）：</span>${chips}</div>`}`;
}

/** 一档 → HTML。四态分开画（第 69 轮补了 na）：ok+有行＝画表；ok+零行＝库里真没有；failed＝没取到，原话照摆；
 *  na＝这一家库没有这个维度（比如 sqlite 没有用户／属主）——「没有」和「没取到」和「没这个维度」是三种不同的事实。 */
function csShapeSectionHtml(s) {
  const rows = s.rows || [], hd = s.headers || [];
  const st = String(s.status || "");
  const na = st === "na";
  const bad = st !== "ok" && !na;
  const badge = na ? `<b class="muted">这一家库没这个维度</b>`
    : bad ? `<b style="color:var(--red)">没取到</b>`
      : rows.length ? `<b style="color:var(--green)">${rows.length} 条</b>`
        : `<b class="muted">库里没有这一类</b>`;
  const tbl = (!bad && !na && rows.length) ? `<div style="max-height:300px;overflow:auto;border:1px solid var(--line,#ddd);border-radius:6px">
      <table style="margin:0"><thead><tr>${hd.map(h => `<th style="position:sticky;top:0;background:var(--bg2,#f5f5f5)">${esc(h[1] || h[0])}</th>`).join("")}</tr></thead>
      <tbody>${rows.map(r => `<tr>${hd.map(h => `<td style="max-width:460px;white-space:normal;word-break:break-all">${csShapeCell(r[h[0]])}</td>`).join("")}</tr>`).join("")}</tbody></table></div>`
    : "";
  return `<div class="card" style="padding:8px 10px;margin:0 0 8px 0">
    <div class="row" style="gap:8px;align-items:center"><b>${esc(s.title || s.key || "")}</b>${badge}
      <span class="muted" style="font-size:12px">${esc(s.key || "")}</span></div>
    ${s.note ? `<div style="color:var(--amber);font-size:12px">${esc(s.note)}</div>` : ""}
    ${bad ? `<div style="color:var(--red);font-size:12px">${esc(s.reason || "后端没回原因")}</div>` : ""}
    ${na ? `<div class="muted" style="font-size:12px">${esc(s.reason || "这一家库没有这一档")}</div>` : ""}
    ${tbl}</div>`;
}

/** 一格：库里回空值就摆「—」，不摆空白也不编字。 */
function csShapeCell(v) {
  if (v === null || v === undefined) return "—";
  const t = String(v);
  return t.trim() === "" ? "—" : esc(t);
}

/* ==================== 第 72 轮：建表语句（DDL）这一档 ====================
   为什么单独一颗按钮、不并进结构那一趟：三击表名要的是跟手（结构屏七档全是字典视图里一条语句一档，本来就不慢），
   而 DBMS_METADATA 那几条明显更慢——合在一趟就把跟手拖没了。所以这一档默认不发，屏里点下去才问一趟。
   两维分开画：status（ok／failed＝没取到／na＝这一家没这一档）× source（库里原文／按字典拼的）。
   「拼的」必须一眼看出来是拼的，绝不跟库里原文混成一个框。*/

/** 还没问过（或刚作废）时摆的那张卡。手动能力没收走：表名、属主都还是上面那一格定的。 */
function csDdlIdle(m, why) {
  const box = m.querySelector('[data-sh="ddl"]');
  if (!box) return;
  m.__ddl = null;
  box.innerHTML = `<div class="card" style="padding:8px 10px;margin:0">
    <div class="row" style="gap:8px;align-items:center;flex-wrap:wrap">
      <b>🧱 建表语句（DDL）</b>
      <button class="small" data-ddl="go">🧱 读建表语句</button></div>
    <div class="muted" style="font-size:12px;margin-top:4px">${esc(why || "这一档还没向库里发：点上面那颗才问，一次一趟")}</div>
    <div class="muted" style="font-size:12px">库里给得出原文的照抄库里（Oracle／达梦的 DBMS_METADATA、sqlite 的 sqlite_master）；
      给不出的那一段由本工程按字典视图拼——两种来源在屏上分开标字，不并成一谈。</div></div>`;
}

/** 一段：标题 + 状态 + 来源 +（有正文就）定高滚动的原文。note/reason 走 esc，后端话里不许带标签。 */
function csDdlPartHtml(p) {
  const st = String(p.status || "");
  const na = st === "na";
  const bad = st !== "ok" && !na;
  const txt = String(p.text || "");
  const has = !bad && !na && txt.trim() !== "";
  const src = p.source === "db" ? `<b style="color:var(--green)">库里原文</b>`
    : p.source === "dict" ? `<b style="color:var(--amber)">按字典拼的（不是库里给的原文）</b>` : "";
  const badge = na ? `<b class="muted">这一家没这一档</b>`
    : bad ? `<b style="color:var(--red)">没取到</b>`
      : has ? `<b style="color:var(--green)">${txt.length} 字</b>`
        : `<b class="muted">库里这一类没有对象</b>`;
  return `<div class="card" style="padding:8px 10px;margin:0 0 8px 0">
    <div class="row" style="gap:8px;align-items:center;flex-wrap:wrap"><b>${esc(p.title || p.key || "")}</b>${badge}${src}
      <span class="muted" style="font-size:12px">${esc(p.key || "")}</span></div>
    ${p.note ? `<div style="color:var(--amber);font-size:12px">${esc(p.note)}</div>` : ""}
    ${bad ? `<div style="color:var(--red);font-size:12px">${esc(p.reason || "后端没回原因")}</div>` : ""}
    ${na ? `<div class="muted" style="font-size:12px">${esc(p.reason || "这一家没这一段")}</div>` : ""}
    ${has ? `<pre class="json" style="max-height:320px;overflow:auto;white-space:pre;margin:6px 0 0 0">${esc(txt)}</pre>` : ""}</div>`;
}

/**
 * 「拼好的一整段」这一份的样式口径，恒显一行（第 73 轮）。
 * 后端只回两个数：摘掉几处、摘不掉几处——这里不猜哪一处被摘，也不把「没摘」说成「没得摘」。
 * 非 Oracle／达梦这一家本来不归整理（MySQL 用反引号、sqlite 名字不分大小写），照实说「没整理」。
 */
function csDdlStyleNote(r) {
  const dt = String(r.dbType || "");
  const tidy = dt === "oracle" || dt === "dm";
  const uq = Number(r.unquoted || 0);
  const kq = Number(r.keptQuoted || 0);
  const sm = Number(r.semis || 0);
  const bits = [];
  if (!tidy) {
    bits.push(`引号：这一家不整理（${esc(dt || "未识别")}）——它的引用符不是双引号，或名字本来不分大小写，整段照给`);
  } else if (uq + kq === 0) {
    bits.push("引号：这一份里没有摘掉或保留的双引号，一个字没动");
  } else {
    bits.push(`引号：摘过双引号（摘掉 ${uq} 处），名字按库里登记的那份大写摆`);
    bits.push(kq ? `<b style="color:var(--amber)">${kq} 处摘不掉、仍带引号</b>（库里当初就是带引号存的小写／混合大小写名，`
      + `或名字撞上保留字——摘了会指到别的对象或直接报错）` : "没有摘不掉的");
  }
  if (sm > 0) {
    bits.push(`分号：<b style="color:var(--amber)">${sm} 段</b>库里给的这段末尾没带分号，这一份给补齐了`
      + `——不补的话贴进来切分时，上一段会把下一段吞成一条语句`);
  }
  if (uq + kq + sm > 0) bits.push("以上只动「拼好的一整段」，上面逐段仍是逐字原文");
  return "样式：" + bits.join(" · ") + "。";
}

/** 整档：状态行 + 逐段 + 拼好的一整段（复制与贴入只用这一份） + 实际发库语句。 */
function csDdlHtml(r, typed) {
  const go = `<button class="small" data-ddl="go">${r.ok ? "🔁 重读建表语句" : "🧱 读建表语句"}</button>`;
  if (!r.ok) {
    return `<div class="card" style="padding:8px 10px;margin:0">
      <div class="row" style="gap:8px;align-items:center;flex-wrap:wrap"><b>🧱 建表语句（DDL）</b>${go}</div>
      <div class="result-fail mt">${esc(r.error || "后端没回原因")}</div></div>`;
  }
  const parts = r.parts || [];
  if (!parts.length) {
    return `<div class="card" style="padding:8px 10px;margin:0">
      <div class="row" style="gap:8px;align-items:center;flex-wrap:wrap"><b>🧱 建表语句（DDL）</b>${go}</div>
      <div class="empty mt">后端一段都没回：这一条要报，界面不编</div></div>`;
  }
  const dbN = parts.filter(p => p.source === "db").length;
  const dictN = parts.filter(p => p.source === "dict").length;
  const naN = parts.filter(p => p.status === "na").length;
  const badN = parts.filter(p => p.status !== "ok" && p.status !== "na").length;
  const s = String(r.script || "");
  const sqls = r.ddlSqls || [];
  return `<div class="card" style="padding:8px 10px;margin:0">
    <div class="row" style="gap:8px;align-items:center;flex-wrap:wrap">
      <b>🧱 建表语句（DDL）</b>${go}
      ${$("#csSql") ? `<button class="ghost small" data-ddl="ins">↩ 贴进语句框</button>` : ""}
      <button class="ghost small" data-ddl="cp">📋 复制整段脚本</button></div>
    <div class="muted" style="font-size:12px;margin-top:4px">${esc(typed || "")}
      ${r.owner ? ` · 属主 <b>${esc(r.owner)}</b>` : ` · 没带属主（库里按这条数据源账号的当前模式找；sqlite 本来没有属主这个维度）`}
      ${r.kind ? ` · 库里说这是${esc(r.kind)}` : ""}
      · ${parts.length} 段（取到 ${dbN + dictN} 段：库里原文 ${dbN} 段${dictN ? `、按字典拼 ${dictN} 段` : ""}）
      ${naN ? ` · ${naN} 段这一家没这一档` : ""}
      ${badN ? ` · <b style="color:var(--red)">${badN} 段没取到</b>` : ""}
      · ${r.latencyMs || 0}ms · 一段最多回 ${r.maxChars || 100000} 字</div>
    <div class="mt">${parts.map(csDdlPartHtml).join("")}</div>
    ${s ? `<div class="mt"><div class="row" style="gap:8px;align-items:center;flex-wrap:wrap">
        <b>拼好的一整段</b><span class="muted" style="font-size:12px">${s.length} 字 · 每段前一行 -- 标着这一段的来源 · 【📋 复制整段脚本】与【↩ 贴进语句框】用的就是这一份</span></div>
      <div class="muted" style="font-size:12px;margin-top:2px">${csDdlStyleNote(r)}</div>
      <pre class="json" style="max-height:400px;overflow:auto;white-space:pre;margin:6px 0 0 0">${esc(s)}</pre></div>`
      : `<div class="empty mt">一整段没拼出来：上面每一段各自说了为什么（没取到／这一家没这一档／库里这一类没有对象），这里不编一句给你。</div>`}
    <details class="mt"><summary>这一档实际发给库里的只读语句（${sqls.length} 条）</summary>
      ${sqls.length ? sqls.map(x => `<pre class="json" style="white-space:pre-wrap">${esc(x)}</pre>`).join("")
        : `<div class="empty">这一趟没向库里发任何语句</div>`}</details>
  </div>`;
}

/* ==================== 第 74 轮：编辑表结构（增删字段／改长度／增删索引 → 预览脚本 → 复制／贴框／应用） ====================
   一处生成：操作清单送后端第⑬件 tableAlterOn 翻译成这一家库的 ALTER 脚本（只生成、不碰库），预览屏逐条恒显警告。
   应用复用⑥台既有整批确认闸（csRunMulti）：删列／删索引含 DROP 必逐条认账；DDL 隐式提交，只要有一条真执行成就作废列缓存＋重读结构。
   编辑对着刚读到的那份快照（m.__shape）改——重读就把快照作废，绝不拿陈旧结构去 diff。主键·外键·检查约束本轮不做，恒显一句说明。 */

/** 这条索引是不是某个主键／唯一约束自带的（第 72 轮铁律：删它要走约束，不能 DROP INDEX）。
 *  Oracle 约束自带索引与约束同名；达梦是系统名（INDEX3355…）与约束不同名，只能按「列＋唯一」匹配；
 *  sqlite 看 origin（type 那一列就是「…自动带的」）；MySQL 主键索引恒名 PRIMARY、唯一约束索引与约束同名。
 *  返回约束名（非空＝自带）；sqlite 返回索引名当哨兵（后端见 cons 非空即回「不能单独删」）。认不出返回空＝当独立索引。 */
function csShapeIdxConstraint(shape, idx) {
  const dt = String(shape.dbType || "");
  const secs = shape.sections || [];
  const cons = [];
  ["primary", "unique"].forEach(k => {
    const s = secs.find(x => x.key === k);
    if (s && s.status === "ok") (s.rows || []).forEach(r => cons.push({ name: String(r.name || ""), columns: String(r.columns || "") }));
  });
  const name = String(idx.name || ""), cols = String(idx.columns || ""), uniq = String(idx.unique || ""), type = String(idx.type || "");
  if (dt === "sqlite") return type.includes("自动带的") ? name : "";
  if (dt === "mysql" || dt === "tidb" || dt === "gauss-mysql") {
    if (name.toUpperCase() === "PRIMARY") return "PRIMARY";
    return cons.some(c => c.name && c.name === name) ? name : "";
  }
  const byName = cons.find(c => c.name && c.name === name);
  if (byName) return byName.name;
  if (uniq === "唯一") { const byCols = cons.find(c => c.columns && c.columns === cols); if (byCols) return byCols.name; }
  return "";
}

/** 约束自带索引的约束种类（primary／unique）：csShapeIdxConstraint 只回名字，这里按快照分主键还是唯一——
 *  主键本轮不做删除（达梦聚集主键连 DROP CONSTRAINT／DROP PRIMARY KEY 都不让删，真库实证），后端按这一档把主键那条标「做不了」。 */
function csShapeConsKind(shape, cname) {
  if (!cname) return "";
  if (String(cname).toUpperCase() === "PRIMARY") return "primary";
  const p = (shape.sections || []).find(s => s.key === "primary");
  if (p && p.status === "ok" && (p.rows || []).some(r => String(r.name || "") === String(cname))) return "primary";
  return "unique";
}

/** 打开编辑态（叠在表结构弹屏之上的一枚）。门槛：需要一份刚读到、列这一档 ok 的快照——没有就照实说，不拿空壳让用户改。 */
function csShapeEditOpen(m) {
  const shape = m.__shape;
  if (!shape || !shape.ok) return toast("先点【🔁 读结构】把这一张表的结构读回来，再编辑", true);
  const secs = shape.sections || [];
  const colSec = secs.find(s => s.key === "columns");
  if (!colSec || colSec.status !== "ok")
    return toast("列这一档没取到（或这一家本轮没做改表）：没有可对着改的快照——先看上面那一档的归因，或读一次结构", true);
  const idxSec = secs.find(s => s.key === "indexes");
  const idxsOk = !!(idxSec && idxSec.status === "ok");
  const ed = {
    envId: m.__envId, table: m.__shapeTable || "", owner: m.__shapeOwner || "", dbType: String(shape.dbType || ""),
    cols: (colSec.rows || []).map(r => {
      const type = String(r.type || ""), nullable = String(r.nullable || "") !== "否";
      const def = r.defaultValue == null ? "" : String(r.defaultValue), comment = r.comment == null ? "" : String(r.comment);
      return { name: String(r.name || ""), type, nullable, def, comment, orig: { type, nullable, def, comment }, isNew: false, deleted: false };
    }),
    idxs: idxsOk ? (idxSec.rows || []).map(r => {
      const constraint = csShapeIdxConstraint(shape, r);
      return {
        name: String(r.name || ""), columns: String(r.columns || ""), unique: String(r.unique || "") === "唯一",
        type: String(r.type || ""), state: String(r.state || ""), constraint, constraintKind: csShapeConsKind(shape, constraint), isNew: false, deleted: false
      };
    }) : [],
    idxsNote: idxsOk ? (idxSec.note || "") : (idxSec && idxSec.status === "na"
      ? "索引这一档这一家库没有：看不到现有索引，新增索引若与库里现有重名，应用时库里会报错"
      : "索引这一档没取到" + (idxSec && idxSec.reason ? "：" + idxSec.reason : "") + "——看不到现有索引，新增索引若重名库里会报错")
  };
  const em = modal(`<h3>✏️ 编辑表结构 · ${esc(ed.table)}${ed.owner ? `（属主 ${esc(ed.owner)}）` : ""}</h3>
    <div class="cs-state" style="font-size:12px">
      <b>本轮能做</b>：字段增／删／改（类型·长度·可空·默认值·注释）、索引增（含唯一）／删。
      <b>本轮不做</b>：主键·外键·检查约束（要改请用【🧱 建表语句】或手写 ALTER）。
      <span class="muted">改完点【预览改动脚本】看逐条语句与警告，可复制／贴进语句框／应用到库；应用走⑥台既有整批确认闸，删列删索引逐条标红。</span></div>
    <div data-ed="view" class="mt"></div>
    <div class="actions" data-ed="actions"></div>`, "wide");
  em.__ed = ed; em.__shapeModal = m; em.__view = "edit"; em.__plan = null; em.__applying = false;
  csShapeEditPaint(em);
  em.addEventListener("click", async e => {
    const b = e.target.closest("[data-ed]"); if (!b) return;
    const k = b.getAttribute("data-ed"), i = Number(b.getAttribute("data-i")), ed2 = em.__ed;
    if (k === "add-col") {
      ed2.cols.push({ name: "", type: "", nullable: true, def: "", comment: "", orig: null, isNew: true, deleted: false });
      csShapeEditPaint(em); const el = em.querySelector(`[data-ci="${ed2.cols.length - 1}"][data-cf="name"]`); if (el) el.focus();
    } else if (k === "del-col") { ed2.cols[i].deleted = true; csShapeEditPaint(em); }
    else if (k === "restore-col") { ed2.cols[i].deleted = false; csShapeEditPaint(em); }
    else if (k === "add-idx") {
      ed2.idxs.push({ name: "", columns: "", unique: false, type: "", state: "", constraint: "", constraintKind: "", isNew: true, deleted: false });
      csShapeEditPaint(em); const el = em.querySelector(`[data-xi="${ed2.idxs.length - 1}"][data-xf="name"]`); if (el) el.focus();
    } else if (k === "del-idx") { ed2.idxs[i].deleted = true; csShapeEditPaint(em); }
    else if (k === "restore-idx") { ed2.idxs[i].deleted = false; csShapeEditPaint(em); }
    else if (k === "preview") { await csShapeEditPreview(em); }
    else if (k === "back") { em.__view = "edit"; csShapeEditPaint(em); }
    else if (k === "cancel") { em.remove(); }
    else if (k === "cp") {
      const s = String((em.__plan || {}).script || "");
      if (!s) return toast("没有可复制的脚本：上面「做不了」那几条没拼进脚本", true);
      try { await navigator.clipboard.writeText(s); toast(`已复制改动脚本 ${s.length} 字：切到⑥台语句框 Ctrl+V 贴进去，或直接点【▶ 应用到库】`); }
      catch (err) { toast("复制失败：在「拼好的一整段」那块里全选后按 Ctrl+C", true); }
    } else if (k === "ins") {
      const s = String((em.__plan || {}).script || "");
      if (!s) return toast("没有可插入的脚本：上面「做不了」那几条没拼进脚本", true);
      const cm = window.__csCm;
      if (cm) { const c = cm.getCursor(); cm.replaceRange(s, c); cm.focus(); }
      else {
        const ta = $("#csSql");
        if (!ta) return toast("语句框不在眼前（切去别的页了），没插", true);
        const p = ta.selectionStart || 0;
        ta.value = (ta.value || "").slice(0, p) + s + (ta.value || "").slice(p);
        ta.selectionStart = ta.selectionEnd = p + s.length;
        csUserEdited();
      }
      toast(`已把 ${s.length} 字改动脚本插在光标处（只插入，没顶掉原有内容）`);
    } else if (k === "apply") { await csShapeEditApply(em); }
  });
  // 行内编辑只更新状态、不重画（重画会丢焦点）；增删行才重画。checkbox 走 change，文本走 input，同一颗 handler 幂等。
  const onField = e => {
    const t = e.target, ed2 = em.__ed;
    if (t.dataset.ci != null) { const c = ed2.cols[Number(t.dataset.ci)]; if (!c) return; const f = t.dataset.cf; c[f] = f === "nullable" ? t.checked : t.value; }
    else if (t.dataset.xi != null) { const x = ed2.idxs[Number(t.dataset.xi)]; if (!x) return; const f = t.dataset.xf; x[f] = f === "unique" ? t.checked : t.value; }
  };
  em.addEventListener("input", onField);
  em.addEventListener("change", onField);
}

/** 按当前视图（编辑网格／预览脚本）画内容与那一排按钮。 */
function csShapeEditPaint(em) {
  const ed = em.__ed, view = em.querySelector('[data-ed="view"]'), actions = em.querySelector('[data-ed="actions"]');
  if (!view || !actions) return;
  if (em.__view === "preview") {
    view.innerHTML = csShapeAlterPreviewHtml(em.__plan, ed);
    actions.innerHTML = `<button class="ghost" data-ed="back">← 返回编辑</button>
      <button class="ghost" data-ed="cp">📋 复制脚本</button>
      ${$("#csSql") ? `<button class="ghost" data-ed="ins">↩ 贴进语句框</button>` : ""}
      <button class="danger" data-ed="apply">▶ 应用到库</button>
      <button data-ed="cancel">关闭</button>`;
  } else {
    view.innerHTML = csShapeEditGridHtml(ed);
    actions.innerHTML = `<button data-ed="preview">预览改动脚本</button>
      <button class="ghost" data-ed="cancel">取消</button>`;
  }
}

/** 编辑网格：字段一张表、索引一张表。已存在的名字只读（改名不在本轮范围）；新增行名字可填；删除标记可恢复。 */
function csShapeEditGridHtml(ed) {
  const colDel = ed.cols.filter(c => c.deleted && !c.isNew).length, colNew = ed.cols.filter(c => c.isNew && !c.deleted).length;
  const idxDel = ed.idxs.filter(x => x.deleted && !x.isNew).length, idxNew = ed.idxs.filter(x => x.isNew && !x.deleted).length;
  const colRows = ed.cols.map((c, i) => {
    const dis = c.deleted ? "disabled" : "", sty = c.deleted ? "opacity:.55;text-decoration:line-through" : "";
    const nameCell = c.isNew ? `<input data-ci="${i}" data-cf="name" value="${esc(c.name)}" placeholder="新字段名" style="min-width:120px">` : `<b>${esc(c.name)}</b>`;
    return `<tr style="${sty}">
      <td>${nameCell}${c.isNew ? ` <span class="muted" style="font-size:11px">新增</span>` : ""}</td>
      <td><input data-ci="${i}" data-cf="type" value="${esc(c.type)}" ${dis} placeholder="如 VARCHAR2(64)" style="min-width:150px"></td>
      <td style="text-align:center"><input type="checkbox" data-ci="${i}" data-cf="nullable" ${c.nullable ? "checked" : ""} ${dis} title="勾上＝可空（NULL），不勾＝NOT NULL"></td>
      <td><input data-ci="${i}" data-cf="def" value="${esc(c.def)}" ${dis} placeholder="默认值（可空）" style="min-width:110px"></td>
      <td><input data-ci="${i}" data-cf="comment" value="${esc(c.comment)}" ${dis} placeholder="注释（可空）" style="min-width:150px"></td>
      <td>${c.deleted ? `<button class="ghost small" data-ed="restore-col" data-i="${i}">↩ 恢复</button>`
        : `<button class="ghost small" data-ed="del-col" data-i="${i}">${c.isNew ? "✕ 移除" : "🗑 删除"}</button>`}</td></tr>`;
  }).join("");
  const idxRows = ed.idxs.map((x, i) => {
    const dis = x.deleted ? "disabled" : "", sty = x.deleted ? "opacity:.55;text-decoration:line-through" : "";
    const nameCell = x.isNew ? `<input data-xi="${i}" data-xf="name" value="${esc(x.name)}" placeholder="新索引名" style="min-width:120px">` : `<b>${esc(x.name)}</b>`;
    const colsCell = x.isNew ? `<input data-xi="${i}" data-xf="columns" value="${esc(x.columns)}" placeholder="列，逗号或、分隔" style="min-width:170px">` : esc(x.columns || "—");
    const uniqCell = x.isNew ? `<input type="checkbox" data-xi="${i}" data-xf="unique" ${x.unique ? "checked" : ""} title="勾上＝唯一索引">` : (x.unique ? "唯一" : "非唯一");
    const consBadge = !x.constraint ? "" : x.constraintKind === "primary"
      ? ` <b style="color:var(--amber);font-size:11px">主键自带</b><div class="muted" style="font-size:11px">删它＝删主键，本轮不做（预览会标「做不了」）</div>`
      : ` <b style="color:var(--amber);font-size:11px">约束自带</b><div class="muted" style="font-size:11px">删它＝删约束 ${esc(x.constraint)}</div>`;
    const info = x.isNew ? `<span class="muted" style="font-size:11px">新增</span>`
      : `${esc(x.type || "—")}${x.state ? ` · ${esc(x.state)}` : ""}${consBadge}`;
    return `<tr style="${sty}"><td>${nameCell}</td><td>${colsCell}</td><td style="text-align:center">${uniqCell}</td><td>${info}</td>
      <td>${x.deleted ? `<button class="ghost small" data-ed="restore-idx" data-i="${i}">↩ 恢复</button>`
        : `<button class="ghost small" data-ed="del-idx" data-i="${i}">${x.isNew ? "✕ 移除" : "🗑 删除"}</button>`}</td></tr>`;
  }).join("");
  const sqliteNote = ed.dbType === "sqlite"
    ? `<div style="color:var(--amber);font-size:12px">sqlite 改不了已存在列的类型／长度／可空（要重建表）：改了会在预览里标「做不了」；增列、删列、加删索引不受影响。</div>` : "";
  return `${sqliteNote}
    <div class="card" style="padding:8px 10px;margin:0 0 8px 0">
      <div class="row" style="gap:8px;align-items:center;flex-wrap:wrap"><b>字段</b>
        <span class="muted" style="font-size:12px">共 ${ed.cols.filter(c => !c.deleted).length} 个 · 标记删除 ${colDel} · 新增 ${colNew}</span>
        <button class="small" data-ed="add-col">＋ 新增字段</button></div>
      <div style="max-height:340px;overflow:auto;border:1px solid var(--line,#ddd);border-radius:6px;margin-top:6px">
        <table style="margin:0"><thead><tr>
          <th style="position:sticky;top:0;background:var(--bg2,#f5f5f5)">字段名</th>
          <th style="position:sticky;top:0;background:var(--bg2,#f5f5f5)">类型／长度</th>
          <th style="position:sticky;top:0;background:var(--bg2,#f5f5f5)">可空</th>
          <th style="position:sticky;top:0;background:var(--bg2,#f5f5f5)">默认值</th>
          <th style="position:sticky;top:0;background:var(--bg2,#f5f5f5)">注释</th>
          <th style="position:sticky;top:0;background:var(--bg2,#f5f5f5)">操作</th></tr></thead>
        <tbody>${colRows || `<tr><td colspan="6" class="empty">这一档没有列</td></tr>`}</tbody></table></div></div>
    <div class="card" style="padding:8px 10px;margin:0">
      <div class="row" style="gap:8px;align-items:center;flex-wrap:wrap"><b>索引</b>
        <span class="muted" style="font-size:12px">共 ${ed.idxs.filter(x => !x.deleted).length} 条 · 标记删除 ${idxDel} · 新增 ${idxNew}</span>
        <button class="small" data-ed="add-idx">＋ 新增索引</button></div>
      ${ed.idxsNote ? `<div style="color:var(--amber);font-size:12px">${esc(ed.idxsNote)}</div>` : ""}
      <div style="max-height:300px;overflow:auto;border:1px solid var(--line,#ddd);border-radius:6px;margin-top:6px">
        <table style="margin:0"><thead><tr>
          <th style="position:sticky;top:0;background:var(--bg2,#f5f5f5)">索引名</th>
          <th style="position:sticky;top:0;background:var(--bg2,#f5f5f5)">列</th>
          <th style="position:sticky;top:0;background:var(--bg2,#f5f5f5)">唯一</th>
          <th style="position:sticky;top:0;background:var(--bg2,#f5f5f5)">类型／状态</th>
          <th style="position:sticky;top:0;background:var(--bg2,#f5f5f5)">操作</th></tr></thead>
        <tbody>${idxRows || `<tr><td colspan="5" class="empty">没有索引（点【＋ 新增索引】加一条）</td></tr>`}</tbody></table></div></div>`;
}

/** 把编辑态翻译成操作清单（送后端第⑬件）。已存在列：删了→drop-column，改了任一维→modify-column（带 oldType/oldNullable 供算警告）；
 *  新增列→add-column；索引：删了→drop-index（约束自带带 constraintName），新增→add-index。空名字/空类型的新增行也送，由后端照实回「做不了」。 */
function csShapeEditOps(ed) {
  const ops = [];
  ed.cols.forEach(c => {
    if (c.isNew) { if (!c.deleted) ops.push({ op: "add-column", name: c.name, type: c.type, nullable: c.nullable, defaultValue: c.def, comment: c.comment }); }
    else if (c.deleted) ops.push({ op: "drop-column", name: c.name });
    else {
      const o = c.orig;
      if (c.type !== o.type || c.nullable !== o.nullable || c.def !== o.def || c.comment !== o.comment)
        ops.push({ op: "modify-column", name: c.name, type: c.type, nullable: c.nullable, defaultValue: c.def, comment: c.comment, oldType: o.type, oldNullable: o.nullable });
    }
  });
  ed.idxs.forEach(x => {
    if (x.isNew) {
      if (x.deleted) return;
      const columns = x.columns.split(/[、,，\s]+/).map(s => s.trim()).filter(Boolean);
      ops.push({ op: "add-index", name: x.name, columns, unique: x.unique });
    } else if (x.deleted) {
      const op = { op: "drop-index", name: x.name };
      if (x.constraint) { op.constraintName = x.constraint; op.constraintKind = x.constraintKind || ""; }
      ops.push(op);
    }
  });
  return ops;
}

/** 预览：把操作清单送后端翻译成脚本（只生成、不碰库），切到预览视图。 */
async function csShapeEditPreview(em) {
  const ed = em.__ed, ops = csShapeEditOps(ed);
  if (!ops.length) return toast("没有改动：增删字段／索引，或改了类型·长度·可空·默认值·注释，才算一处改动", true);
  em.__view = "preview"; em.__plan = null; csShapeEditPaint(em);
  let r;
  try { r = await api("/api/db-metadata/table-alter", { envId: ed.envId, table: ed.table, owner: ed.owner, ops }, null, { progress: true }); }
  catch (e) { r = { ok: false, error: "接口不通（/api/db-metadata/table-alter）：" + ((e && e.message) || e) }; }
  if (!em.isConnected) return;
  em.__plan = r || { ok: false, error: "请求没回来（后端不通或超时），这一趟没生成任何脚本" };
  csShapeEditPaint(em);
}

/** 预览屏：逐条语句＋警告（破坏性标红）＋「做不了」那几条＋拼好的一整段（复制／贴框／应用同一份）。 */
function csShapeAlterPreviewHtml(r, ed) {
  if (!r) return `<div class="empty">正在生成改动脚本…（只把你的操作翻译成 ${esc(ed.dbType || "这一家")} 的 ALTER，一条都不碰库）</div>`;
  if (!r.ok) return `<div class="result-fail">${esc(r.error || "后端没回原因")}</div>
    <div class="muted mt" style="font-size:12px">没生成任何脚本：点【← 返回编辑】改完再预览。</div>`;
  const stmts = r.stmts || [], unsup = r.unsupported || [], script = String(r.script || "");
  const destrN = stmts.filter(s => s.destructive).length, warnN = stmts.reduce((n, s) => n + (s.warnings || []).length, 0);
  const cards = stmts.map((s, i) => `<div class="card" style="padding:8px 10px;margin:0 0 8px 0">
    <div class="row" style="gap:8px;align-items:center;flex-wrap:wrap"><b>第 ${i + 1} 条</b>
      <span class="muted" style="font-size:12px">${esc(s.op || "")} · ${esc(s.target || "")}</span>
      ${s.destructive ? `<b style="color:var(--red)">破坏性（永久丢数据／删对象）</b>` : ""}</div>
    <pre class="json" style="white-space:pre-wrap;margin:6px 0 0 0">${esc(s.sql || "")}</pre>
    ${(s.warnings || []).map(w => `<div style="color:var(--amber);font-size:12px">⚠ ${esc(w)}</div>`).join("")}</div>`).join("");
  return `<div class="cs-state" style="font-size:12px"><b>${esc(r.dbType || ed.dbType || "")}</b> · 生成 ${stmts.length} 条语句
      ${destrN ? ` · <b style="color:var(--red)">${destrN} 条破坏性</b>` : ""}
      ${warnN ? ` · ${warnN} 条警告` : ""}
      ${unsup.length ? ` · <b style="color:var(--amber)">${unsup.length} 条做不了</b>` : ""}
      · ${r.latencyMs || 0}ms · 只生成没碰库</div>
    ${unsup.length ? `<div class="card" style="padding:8px 10px;margin:8px 0;border-color:var(--amber)">
      <b style="color:var(--amber)">做不了（没拼进脚本，照实回话）</b>
      ${unsup.map(u => `<div style="color:var(--amber);font-size:12px">· ${esc(u)}</div>`).join("")}</div>` : ""}
    <div class="mt">${cards || `<div class="empty">没有可执行的语句（操作都进了「做不了」，或没有改动）</div>`}</div>
    ${script ? `<div class="mt"><div class="row" style="gap:8px;align-items:center;flex-wrap:wrap">
        <b>拼好的一整段</b><span class="muted" style="font-size:12px">${script.length} 字 · 【📋 复制脚本】【↩ 贴进语句框】【▶ 应用到库】用的就是这一份</span></div>
      <pre class="json" style="max-height:360px;overflow:auto;white-space:pre;margin:6px 0 0 0">${esc(script)}</pre></div>`
      : `<div class="empty mt">一整段没拼出来：上面「做不了」那几条说明了为什么，这里不编一句给你。</div>`}
    <div data-ed="applystate" class="cs-state mt" style="display:none;font-size:12px"></div>`;
}

/** 应用到库：复用⑥台整批确认闸（csRunMulti），数据源认编辑态自己那条。DDL 逐条隐式提交——
 *  只要有一条真执行成（okCount>0）就作废列缓存＋重读结构，不等整批全绿（部分成功也改了表）。一条都没成则表没变、缓存不动。 */
async function csShapeEditApply(em) {
  const r = em.__plan;
  if (!r || !r.ok) return toast("还没有可应用的脚本：先点【预览改动脚本】", true);
  const stmts = (r.stmts || []).map(s => s.sql);
  if (!stmts.length) return toast("没有可执行的语句：「做不了」那几条不能应用", true);
  if (em.__applying) return;
  const ed = em.__ed, m = em.__shapeModal;
  em.__applying = true;
  const btn = em.querySelector('[data-ed="apply"]'), state = em.querySelector('[data-ed="applystate"]');
  if (btn) { btn.disabled = true; btn.textContent = "执行中…"; }
  const res = await csRunMulti(stmts, {
    envId: ed.envId, mode: "query", allowCommit: true, wantNotes: false,
    onProgress: M => {
      if (!em.isConnected || !state) return;
      state.style.display = "block";
      state.innerHTML = M.checking ? "正在问后端哪几条要认账…（只判定，还没发进库）"
        : `第 ${M.active + 1}/${M.stmts.length} 条${M.running ? "执行中…" : "（停下或已完成）"}`;
    }
  });
  em.__applying = false;
  if (btn) { btn.disabled = false; btn.textContent = "▶ 应用到库"; }
  if (res && res.cancelled) {
    if (state) { state.style.display = "block"; state.textContent = "确认弹屏取消了：一条都没发进库，表没变"; }
    return;
  }
  if (res && res.okCount > 0) {
    let invOk = true;
    try { const iv = await api("/api/db-metadata/invalidate-columns", { envId: ed.envId, table: ed.table }, null, { progress: true }); invOk = !!(iv && iv.ok); }
    catch (e) { invOk = false; }
    csColsInvalidate(ed.envId);
    if (em.isConnected) em.remove();
    if (m && m.isConnected && m.__rerun) m.__rerun();
    toast(`已应用 ${res.okCount}/${stmts.length} 条改动到 ${ed.table}：表结构已重读`
      + (invOk ? "、列缓存已作废" : "（列缓存作废没成功，下一趟别名.提示可能读到旧列名，可点【⟳ 重取对象名】）")
      + (res.allOk ? "" : `；第 ${(res.stoppedAt || 0) + 1} 条停下、后面的没发`), !res.allOk || !invOk);
    return;
  }
  if (state) { state.style.display = "block"; state.innerHTML = `<b style="color:var(--red)">一条都没执行成</b>：表没变、缓存没动。失败原因看⑥台结果区第 1 条，或复制脚本自己核对`; }
  toast("改动没应用成：第一条就失败了，表结构没变（详细原因在⑥台结果区）", true);
}

/* ==================== 第 62 轮：多编辑页（一页一份语句与结果） ====================
   拍板口径两条：
   ① 分页覆盖「语句 + 绑定值 + 结果 + 文件来处 + 参数签名」；第 62 轮当时把数据源／形态定为全页共用，
      第 69 轮按用户原话改成「跟随不同的 sql 页签」——现在每页各有一份数据源与形态，只有【⤴ 提交更改】
      【🏷 带出列注释】这两个安全勾选仍全页共用（它们管的是「这一趟敢不敢落库」，不该随语句变）。
   ② 只保证切去别的菜单再回来不丢：页存在页面内存（window.__csSheets）里，刷新浏览器回到一个空页——不做 sessionStorage。
   记账方式：全局那几个 __csFile/__csSig/__csMulti/__csLast/__csEnvSel 就是「当前页那一份」的引用，换页＝commit（把界面此刻收回旧页）
   + apply（把新页那份灌回界面）；文件/签名/结果这三样由各自己的 paint 出口顺手归位（见 csFilePaintState、csPaintSig、csPaintResult）。
   在飞的异步回话（单条执行、多语句批量、读参数签名）都按发起时那一页的 id 归位：切走了就只写进那一页，不画到眼前的页上。 */
let csSheetSeq = 0;
let csSheetMute = 0;      // 换页灌入语句时压一次：程序化 setValue 不是「用户改过」，不该标未保存、也不该按旧页的绑定表重排

function csSheetFresh() {
  // 新开的一页继承眼前这一页的数据源与形态（第 69 轮）：这两格现在是按页的，不继承就等于新页一上来是空的
  return { id: ++csSheetSeq, text: "", binds: [], sig: null, cur: null,
    env: ($("#csEnv") || {}).value || "", mode: ($("#csMode") || {}).value || "query",
    envLost: "", resEnv: "",
    file: { origin: null, name: "", dirty: false }, last: null, multi: null };
}
/** 页表永远至少一页：关到只剩一页时不再关（不收回用户已有的语句）。 */
function csSheets() {
  if (!window.__csSheets) window.__csSheets = [];
  if (!window.__csSheets.length) window.__csSheets.push(csSheetFresh());
  if (window.__csSheet == null || window.__csSheet >= window.__csSheets.length) window.__csSheet = 0;
  return window.__csSheets;
}
function csSheetCur() { return csSheets()[window.__csSheet] || null; }
function csSheetById(id) { return csSheets().find(s => s.id === id) || null; }
const csSheetId = () => { const sh = csSheetCur(); return sh ? sh.id : null; };
/** 在飞的批量不属于眼前这页时，toast 照实说去哪看——否则用户只看到「执行完了」却不知道结果落在哪儿。 */
function csMultiWhere(M) {
  return !M || M.sheet === csSheetId() ? "" : `（结果在「${csSheetLabel(csSheetById(M.sheet))}」那一页，点上面那一枚 chip 过去看）`;
}
/** 页签上的名字：有文件来处就叫文件名，否则取语句第一个非空行（截 18 字），全空叫「空页」。 */
function csSheetLabel(sh) {
  if (!sh) return "";
  if (sh.file && sh.file.name) return sh.file.name;
  const line = (sh.text || "").split(/\r?\n/).map(x => x.trim()).find(x => x);
  if (!line) return "空页";
  return line.length > 18 ? line.slice(0, 18) + "…" : line;
}
/** 页签上的悬停补充（状态本身在条上恒显：脏了点一个点，共几页写在后面）：这一页此刻攥着哪些事实。 */
function csSheetTip(sh, i) {
  const f = sh.file || {};
  const from = f.origin === "server" ? `服务器文件 ${f.name}`
    : f.origin === "local" ? `本地文件 ${f.name}`
    : f.origin === "object" ? `对象源码 ${f.name}` : "没有文件来处（新写的）";
  const res = sh.multi ? `多语句 ${sh.multi.stmts.length} 条的结果`
    : sh.last ? "一条结果" : "还没有结果";
  const sig = sh.sig ? ({ ok: "已读到", no: "没读到", loading: "读途中", noenv: "没选数据源",
    nourl: "这条源没配 URL", nosql: "语句框空" }[sh.sig.state] || sh.sig.state) : "没读过";
  const mode = { query: "查询", procedure: "存储过程", function: "函数" }[sh.mode] || (sh.mode || "查询");
  return `第 ${i + 1} 页${sh.kind === "plan" ? "｜📊 执行计划页（F5 新开的：语句照旧在框里，要看计划再按 F5，▶ 照旧真执行）" : ""}｜${from}${f.enc ? ` · 编码 ${f.enc}` : ""}｜语句 ${(sh.text || "").length} 字`
    + `· 绑定 ${sh.binds.length} 位｜${res}｜参数签名：${sig}`
    + `｜数据源：${sh.envLost ? csEnvLabel(sh.envLost) : csEnvLabel(sh.env)}｜形态：${mode}`;
}

/** 把这一页的光标位置与滚动位置记回页里：切走再切回来还停在上次那一行（以前每次切页都回第一行）。 */
function csSheetCursorSave(sh) {
  if (!sh) return;
  const cm = window.__csCm;
  if (cm && cm.getWrapperElement && cm.getWrapperElement().isConnected) {
    const si = cm.getScrollInfo ? cm.getScrollInfo() : { left: 0, top: 0 };
    sh.cur = { from: cm.getCursor("from"), to: cm.getCursor("to"), left: si.left || 0, top: si.top || 0 };
    return;
  }
  const ta = $("#csSql");
  if (ta) {
    sh.cur = { textarea: true, selStart: ta.selectionStart || 0, selEnd: ta.selectionEnd || 0,
      top: ta.scrollTop || 0, left: ta.scrollLeft || 0 };
  }
}
/** 把页里记住的光标／滚动位置摆回眼前这个框（越界的位置夹回文档内，不抛错）。 */
function csSheetCursorRestore(sh) {
  const c = sh && sh.cur; if (!c) return false;
  const cm = window.__csCm;
  if (cm && cm.getWrapperElement && cm.getWrapperElement().isConnected && !c.textarea) {
    const last = cm.lastLine();
    const clip = p => {
      const line = Math.max(0, Math.min(last, (p && p.line) || 0));
      const ch = Math.max(0, Math.min(cm.getLine(line).length, (p && p.ch) || 0));
      return { line, ch };
    };
    const from = clip(c.from || { line: 0, ch: 0 });
    const to = clip(c.to || from);
    cm.operation(() => { cm.setSelection(from, to); cm.scrollTo(c.left || 0, c.top || 0); });
    return true;
  }
  const ta = $("#csSql");
  if (ta && c.textarea) {
    ta.setSelectionRange(c.selStart || 0, c.selEnd || 0);
    ta.scrollTop = c.top || 0;
    ta.scrollLeft = c.left || 0;
    return true;
  }
  return false;
}

/** 把界面此刻的语句、绑定表与「数据源／形态」那两格收回当前页（在页里就顺手做，不必等切页）。 */
function csSheetCommit() {
  const sh = csSheetCur(); if (!sh) return;
  if (!csSheetMute) sh.text = csSqlGet();
  csSheetCursorSave(sh);
  const sel = $("#csEnv");
  sh.env = sel ? (sel.value || "") : (sh.env || "");
  if (sh.env) sh.envLost = "";
  const md = $("#csMode");
  sh.mode = md ? (md.value || "query") : (sh.mode || "query");
  const box = $("#csBinds");
  sh.binds = box ? Array.from(box.querySelectorAll("[data-csv]")).map(inp => {
    const tr = inp.closest("tr");
    return { v: inp.value,
      dir: (tr.querySelector("[data-csd]") || {}).value || "in",
      type: (tr.querySelector("[data-cst]") || {}).value || "VARCHAR" };
  }) : [];
}

/** 把这一页的数据源／形态搬回顶部那两格：DOM 上始终只有这两格，下游读 envId／形态的地方一行都不用改。
 *  这一页还没记过数据源（最早的那一页）就认眼前这一格，认完写回页里——「页里记的」和「格子里摆的」永远同一个值。
 *  记过但列表里已经没这一条（数据源被删／没配 URL）时不静默变空：把丢了哪一个写回页上，csPaintCap 恒显归因。 */
function csSheetEnvApply(sh) {
  const sel = $("#csEnv");
  if (sel) {
    const want = sh.env || sel.value || "";
    const has = !!want && Array.from(sel.options).some(o => String(o.value) === String(want));
    sel.value = has ? want : "";
    sh.env = sel.value || "";
    sh.envLost = has ? "" : (want || "");
    window.__csEnvSel = sh.env;      // 数据源列表重刷时（新建/编辑后）按这一页的那一条回显
  }
  const md = $("#csMode");
  if (md) { md.value = sh.mode || "query"; sh.mode = md.value || "query"; }
}

/* ==================== 包体／包头源码左侧的过程大纲 ====================
   像常用的数据库工具那样：打开一份包体（或包头）源码，左边把里面的 PROCEDURE／FUNCTION 列出来，
   点一行直接定位到那个过程的定义处。纯前端从当前语句框的源码里扫（只认行首 PROCEDURE／FUNCTION，
   跳过注释里的行）；不是包体、没扫到过程就整块收起来不占宽度。 */
let csOutlineTimer = 0;
let csOutlineItems = [];
function csOutlineParse(text) {
  const lines = String(text || "").split(/\r?\n/);
  const out = [];
  const isBody = /\bPACKAGE\s+BODY\b/i.test(String(text || ""));
  let inBlock = false;
  for (let i = 0; i < lines.length; i++) {
    let ln = lines[i];
    if (inBlock) {
      const end = ln.indexOf("*/");
      if (end < 0) continue;
      ln = ln.slice(end + 2);
      inBlock = false;
    }
    for (;;) {
      const st = ln.indexOf("/*");
      if (st < 0) break;
      const en = ln.indexOf("*/", st + 2);
      if (en < 0) { ln = ln.slice(0, st); inBlock = true; break; }
      ln = ln.slice(0, st) + " " + ln.slice(en + 2);
    }
    const dash = ln.indexOf("--");
    if (dash >= 0) ln = ln.slice(0, dash);
    const m = /^\s*(PROCEDURE|FUNCTION)\s+([A-Za-z0-9_$#"]+)/i.exec(ln);
    if (!m) continue;
    const raw = m[2];
    const col = lines[i].indexOf(raw);
    // 包体里可能先有一行前置声明（以 ; 结束、没有 IS/AS），后面才是真正的实现；
    // 包头（非 PACKAGE BODY）整份都是声明，照列不筛。
    if (isBody) {
      const tail = lines.slice(i, i + 12).join(" ");
      const semi = tail.indexOf(";", m.index + m[0].length);
      const impl = /\b(IS|AS)\b/i.exec(tail.slice(m.index + m[0].length, semi >= 0 ? semi : undefined));
      if (semi >= 0 && !impl) continue;
    }
    out.push({ kind: m[1].toUpperCase(), name: raw.replace(/"/g, ""), line: i + 1, col: col < 0 ? 0 : col });
  }
  return out;
}
function csOutlineRefresh() {
  const box = document.getElementById("csOutline");
  if (!box) return;
  const items = csOutlineParse(csSqlGet());
  const key = items.map(x => x.line + ":" + x.kind + ":" + x.name).join("|");
  if (key === box.__key) { csOutlineCursor(); return; }
  box.__key = key;
  csOutlineItems = items;
  if (!items.length) { box.hidden = true; box.innerHTML = ""; return; }
  box.hidden = false;
  box.innerHTML = `<div class="cs-outline-h"><span>过程／函数</span><span class="cs-outline-cnt">${items.length}</span></div>`
    + items.map((x, i) => `<div class="cs-outline-it" data-ol="${i}" title="${esc((x.kind === "FUNCTION" ? "函数" : "过程") + " " + x.name + "（第 " + x.line + " 行）：点这一行定位到定义处；▶＝执行；🐞＝调试")}">`
      + `<span class="sq-badge ${x.kind === "FUNCTION" ? "sq-b-amber" : "sq-b-gray"}">${x.kind === "FUNCTION" ? "函数" : "过程"}</span>`
      + `<span class="cs-outline-nm">${esc(x.name)}</span><span class="cs-outline-line">${x.line}</span>`
      + `<span class="cs-outline-acts">`
      + `<button class="ghost small" data-ol-act="run" title="执行「${esc(x.name)}」…（自动拼空参数，可先看最终语句再执行）">▶</button>`
      + `<button class="ghost small" data-ol-act="dbg" title="调试「${esc(x.name)}」…（进入调试面板可单步／断点）">🐞</button>`
      + `</span></div>`).join("");
  csOutlineCursor();
}
function csOutlineJump(i) {
  const it = csOutlineItems[i];
  if (!it) return;
  const cm = window.__csCm;
  if (cm) {
    const pos = { line: it.line - 1, ch: it.col || 0 };
    cm.setCursor(pos);
    cm.scrollIntoView(pos, 120);
    cm.focus();
  } else {
    const ta = document.getElementById("csSql");
    if (!ta) return;
    const lines = String(ta.value || "").split(/\r?\n/);
    let off = 0;
    for (let k = 0; k < it.line - 1 && k < lines.length; k++) off += lines[k].length + 1;
    off += it.col || 0;
    ta.focus();
    ta.setSelectionRange(off, off);
    const lh = parseFloat(getComputedStyle(ta).lineHeight) || 18;
    ta.scrollTop = Math.max(0, (it.line - 1) * lh - ta.clientHeight / 3);
  }
  csOutlineCursor();
}
function csOutlineCursor() {
  const box = document.getElementById("csOutline");
  if (!box || box.hidden || !csOutlineItems.length) return;
  const cm = window.__csCm;
  if (!cm) return;
  const line = cm.getCursor().line + 1;
  let cur = 0;
  for (let i = 0; i < csOutlineItems.length; i++) if (csOutlineItems[i].line <= line) cur = i;
  box.querySelectorAll(".cs-outline-it").forEach(el => el.classList.toggle("cur", Number(el.dataset.ol) === cur));
}
function csOutlineSoon() {
  clearTimeout(csOutlineTimer);
  csOutlineTimer = setTimeout(csOutlineRefresh, 350);
}
/** 从当前这个页签的源码／标题认出「这个过程属于哪个属主、哪个包、叫什么」：给大纲行上的 ▶／🐞 拼调用名用。 */
function csOutlineMeta(it) {
  const text = csSqlGet();
  const sh = (typeof csSheetCur === "function") ? csSheetCur() : null;
  const label = (sh && sh.file && sh.file.name) || "";
  let owner = "", pkg = "";
  // 对象浏览开出来的页签标题形如「包体 KDBASE.P_KDBASE」「存储过程 KDBASE.GET_VALUE」
  const lm = /^\s*(包体|包头|包|存储过程|函数|过程)\s+(?:"?([A-Za-z0-9_$#]+)"?\s*\.\s*)?"?([A-Za-z0-9_$#]+)"?/.exec(label);
  if (lm && /包/.test(lm[1])) { owner = lm[2] || ""; pkg = lm[3] || ""; }
  else if (lm) { owner = lm[2] || ""; }
  if (!pkg) {
    const pm = /\bPACKAGE\s+(?:BODY\s+)?(?:"?([A-Za-z0-9_$#]+)"?\s*\.\s*)?"?([A-Za-z0-9_$#]+)"?/i.exec(text);
    if (pm) { if (!owner && pm[1]) owner = pm[1]; pkg = pm[2] || ""; }
  }
  if (!pkg && !owner) {
    const sm = /\b(?:PROCEDURE|FUNCTION)\s+(?:"?([A-Za-z0-9_$#]+)"?\s*\.\s*)?"?([A-Za-z0-9_$#]+)"?/i.exec(text);
    if (sm && sm[1]) owner = sm[1];
  }
  if (!owner) {
    try {
      const envId = String((sh && sh.env) || "");
      const e = csEnvs().find(x => String(x.id) === envId);
      if (e && e.db_user) owner = String(e.db_user).toUpperCase();
    } catch (err) { /* 认不出属主时留空，csOutlineRun 会提示 */ }
  }
  return { owner, pkg, name: it.name, kind: it.kind };
}
/** 大纲行后面的 ▶／🐞：用对象浏览那边的执行／调试弹层（execOne）跑这个过程。 */
function csOutlineRun(i, debug) {
  const it = csOutlineItems[i];
  if (!it) return;
  const fn = window.__sqExecOne;
  if (typeof fn !== "function") {
    toast("执行／调试入口还没挂上：先把左侧数据源卡片上的对象浏览展开一次再用", true);
    return;
  }
  const meta = csOutlineMeta(it);
  if (!meta.owner) {
    toast("没认出这个过程属于哪个属主（页签标题和源码里都没带 属主.名字）：从左侧对象树打开这一份，或在源码里补上 CREATE … 属主.名字", true);
    return;
  }
  try { fn(meta, debug ? { debug: true } : undefined); }
  catch (e) { toast("打开执行／调试面板失败：" + ((e && e.message) || e), true); }
}
/** 按名字定位到过程定义行（「包内子程序」双击命中／打开包体后跳转共用）。 */
function csJumpProcName(name) {
  csOutlineRefresh();
  const want = String(name || "").toUpperCase();
  if (!want) return false;
  const idx = csOutlineItems.findIndex(x => String(x.name || "").toUpperCase() === want);
  if (idx < 0) return false;
  csOutlineJump(idx);
  return true;
}
function csBindOutline() {
  const box = document.getElementById("csOutline");
  if (!box || box.__olBound) return;
  box.__olBound = true;
  box.addEventListener("click", e => {
    const act = e.target.closest("[data-ol-act]");
    if (act) {
      e.stopPropagation();
      const row = act.closest("[data-ol]");
      if (row) csOutlineRun(Number(row.dataset.ol), act.dataset.olAct === "dbg");
      return;
    }
    const row = e.target.closest("[data-ol]");
    if (row) csOutlineJump(Number(row.dataset.ol));
  });
}
let csOutlineW = 0;
try { csOutlineW = Number(localStorage.getItem("agenthub.csOutlineW")) || 0; } catch (e) { csOutlineW = 0; }
/** 过程大纲与代码区之间的左右拖动手柄：拖动调宽度、双击恢复默认；宽度记在 localStorage。 */
function csInitOutlineSplit() {
  const sp = document.getElementById("csOutlineSplit");
  const box = document.getElementById("csOutline");
  if (!sp || !box) return;
  if (csOutlineW > 0) box.style.width = Math.round(csOutlineW) + "px";
  sp.addEventListener("pointerdown", e => {
    if (e.pointerType === "mouse" && e.button !== 0) return;
    e.preventDefault();
    const st = { x: e.clientX, w: box.getBoundingClientRect().width };
    sp.classList.add("drag");
    const mv = ev => {
      const row = box.parentElement;
      const max = row ? Math.max(160, Math.min(640, row.clientWidth * 0.55)) : 420;
      const w = Math.max(110, Math.min(max, st.w + (ev.clientX - st.x)));
      box.style.width = Math.round(w) + "px";
      const cm = window.__csCm;
      if (cm && cm.refresh) { try { cm.refresh(); } catch (err) { /* 刷新失败不算坏 */ } }
    };
    const fin = () => {
      sp.classList.remove("drag");
      window.removeEventListener("pointermove", mv);
      window.removeEventListener("pointerup", fin);
      window.removeEventListener("pointercancel", fin);
      try { localStorage.setItem("agenthub.csOutlineW", String(Math.round(box.getBoundingClientRect().width))); } catch (err) { /* 存不了就每次默认宽 */ }
      const cm = window.__csCm;
      if (cm && cm.refresh) { try { cm.refresh(); } catch (err) { /* 同上 */ } }
    };
    window.addEventListener("pointermove", mv);
    window.addEventListener("pointerup", fin);
    window.addEventListener("pointercancel", fin);
  });
  sp.addEventListener("dblclick", () => {
    box.style.width = "230px";
    try { localStorage.removeItem("agenthub.csOutlineW"); } catch (e) { /* 忽略 */ }
    const cm = window.__csCm;
    if (cm && cm.refresh) { try { cm.refresh(); } catch (e) { /* 忽略 */ } }
  });
}

function csSheetApply(idx) {
  const list = csSheets(), sh = list[idx]; if (!sh) return;
  window.__csSheet = idx;
  window.__csFile = sh.file || (sh.file = { origin: null, name: "", dirty: false });
  window.__csSig = sh.sig || null;
  window.__csMulti = sh.multi || null;
  window.__csLast = sh.last || null;
  csSheetEnvApply(sh);       // 先搬这两格：下面 csCmModeSync／csPaintCap／csAutoSig／csObjectsLoad 读的都是「这一页的那个库」
  csFindOnSheetSwitch();     // 查找条保留（用户要求），只作废起点/上次选区并按这一页重新计数
  csSheetMute++;
  try { csSqlSet(sh.text || ""); csSheetCursorRestore(sh); } finally { csSheetMute--; }
  csSyncBinds(sh.binds || []);
  csBindOutline();
  csOutlineRefresh();        // 包体／包头源码：左边列出里面的过程，点击定位（换页也跟着换这一页的大纲）
  csCmModeSync();            // 高亮方言跟着这一页的库型染（切页不发请求，只 setOption）
  csFilePaintState(); csPaintSig(); csPaintCap(); csPaintState();
  csSheetSyncSel();
  csPaintDsSide();           // 切页时左侧卡片的高亮也换到这一页连的库
  csSheetPaintResult(sh);
  csPaintSheets();
  csObjectsLoad(false);      // 表名提示那份名单按库各一份：命中前端备忘就只换索引、一趟请求都不发
}

/** 服务器文件下拉跟着这一页回显：来处是哪一个就选哪一个（选项刷出来后 csFileRefresh 里再对一次，不怕顺序）。 */
function csSheetSyncSel() {
  const sel = $("#csFileSel"); if (!sel) return;
  const f = (csSheetCur() || {}).file || {};
  sel.value = f.origin === "server" && f.name ? f.name : "";
}

/** 结果区最下面那块空位的提示：没有结果时恒显「怎么出结果」，不让下半屏看起来像坏了。 */
function csResultPlaceholder(show, text) {
  const p = $("#csResultEmpty"); if (!p) return;
  p.style.display = show ? "" : "none";
  if (text && show) p.textContent = text;
}

/** 结果区跟着页走：这一页有批量结果就画 tab 条，有单条结果就照旧重画，都没有就把上一项的卡片收起来。 */
function csSheetPaintResult(sh) {
  const box = $("#csResult"); if (!box) return;
  if (sh.multi) { csPaintMulti(); return; }
  if (sh.last) { csPaintResult(sh.last.body, sh.last.r); return; }
  cpCellDetach();
  window.__csLast = null;
  box.style.display = "none";
  box.className = "card";
  box.innerHTML = "";
  csResultPlaceholder(true);
}

function csSheetSwitch(idx) {
  if (idx === window.__csSheet) return;
  csSheetCommit();
  csSheetApply(idx);
  csSheetAutoSig();
}
/** 这一页还没读过签名、形态又是过程／函数才自动补读一次（查询形态没有签名这一说）；读过的绝不重问，免得每切一次页查一趟库。 */
function csSheetAutoSig() {
  const sh = csSheetCur();
  if (sh && !sh.sig && (($("#csMode") || {}).value || "query") !== "query") csAutoSig("切到这一页");
}

function csSheetAdd() {
  csSheetCommit();
  const list = csSheets();
  list.push(csSheetFresh());
  csSheetApply(list.length - 1);
  csSheetAutoSig();     // 新开的一页也是「切到了」：形态是过程／函数就按同一条规则补读一次，别只有点 chip 才读
  const sh = list[list.length - 1];
  toast(`已新开第 ${list.length} 页：这一页的语句、绑定值、结果、文件来处与【数据源／形态】都独立（初始沿用眼前这一页的 ${csEnvLabel(sh.env)} · ${sh.mode === "query" ? "查询" : sh.mode === "function" ? "函数" : "存储过程"}）；上面【▶ 执行】跑的就是这一页`);
}

/** 以某一家数据源另开一页（卡片名字后面那颗 ＋）：数据源按开页的那颗 ＋ 钉死——
 *  之后点左边别的数据源只是看／展开，不会把这一页换到别的库去。 */
function csSheetAddFrom(envId) {
  const id = String(envId || "");
  if (!id) return toast("这条数据源没有 id，开不了新页", true);
  csSheetCommit();
  const list = csSheets();
  const sh = csSheetFresh();
  sh.env = id; sh.envLost = ""; sh.mode = "query";     // 开的是空页：查询形态、没有语句，数据源就是这颗 ＋ 的那一家
  list.push(sh);
  window.__sqObFocus = id;
  csSheetApply(list.length - 1);
  csSheetAutoSig();
  toast(`已新开第 ${list.length} 页：数据源固定为「${csEnvLabel(id)}」，之后点左边别的数据源也不会换走`);
}

async function csSheetClose(idx) {
  const list = csSheets();
  if (list.length < 2) return toast("只剩这一页了，不再关：要另起一份点左边数据源名字右边那颗 ＋，要清空就在框里全选删掉", true);
  csSheetCommit();
  const sh = list[idx]; if (!sh) return;
  const dirty = !!(sh.file && sh.file.dirty && (sh.text || "").trim());
  const running = !!(sh.multi && sh.multi.running);
  if ((dirty || running)
    && !await csConfirm(`关闭第 ${idx + 1} 页「${csSheetLabel(sh)}」？${dirty ? "框里有未保存的改动，关掉就随这一页没了（先【☁ 存到服务器】再关）" : ""}${
      running ? `${dirty ? "；" : ""}这一页的多语句批量还在路上，后面的结果不会再回到任何页面` : ""}`,
      { title: "关闭这一页", yesText: "关闭", danger: true })) return;
  let keep = window.__csSheet;
  if (idx === keep) keep = Math.max(0, idx - 1);      // 关掉眼前这页：留在原来挨着它的那一页，别突然换一份内容
  else if (idx < keep) keep = keep - 1;
  list.splice(idx, 1);
  csSheetApply(keep);
  toast(`已关闭第 ${idx + 1} 页「${csSheetLabel(sh)}」（还剩 ${list.length} 页；页只在内存里，刷新浏览器会清空）`);
}

/** 页签条：一枚 chip 一页；脏了在名字后面点个点，多于一页才给 ✕；后面恒显口径（不收进悬停）。
 *  第 69 轮：chip 上恒显这一页各自的数据源——几页连着几个库，不用点过去切来切去去猜。 */
function csPaintSheets() {
  const bar = $("#csSheets"); if (!bar) return;
  hideTip();   // 页签条每次敲键都可能整条重建（来处/脏点跟着画）：悬停中的「＋ 新页」说明不能连着死节点挂着
  const list = csSheets();
  bar.innerHTML = list.map((sh, i) => {
    const cur = i === window.__csSheet;
    const dirty = !!(sh.file && sh.file.dirty && (sh.text || "").trim());
    const lost = sh.envLost && !sh.env;
    const envTxt = lost ? csEnvLabel(sh.envLost) : csEnvLabel(sh.env);
    return `<button class="ghost small" style="${cur ? "font-weight:700;border-color:var(--ink,#333)" : ""}"
      title="${esc(csSheetTip(sh, i))}" onclick="csSheetSwitch(${i})">${sh.kind === "plan" ? "📊 计划 · " : "📄 "}${esc(csSheetLabel(sh))}`
      + ` <span class="muted" style="font-size:11px;${lost ? "color:var(--amber)" : ""}">${lost ? "⚠ " : ""}${esc(envTxt)}</span>`
      + `${dirty ? ` <b style="color:var(--amber)">·</b>` : ""}`
      + `${list.length > 1 ? ` <span class="muted" onclick="event.stopPropagation();csSheetClose(${i})" title="关闭第 ${i + 1} 页">✕</span>` : ""}</button>`;
  }).join("")
    + `<span class="muted" style="font-size:12px">共 ${list.length} 页</span>`;
  fitControls(bar);
}

/** 进页面（切菜单回来）时把内存里的那几页灌回界面；签名要不要补读一次，看 csSheetAutoSig 那一条规则。 */
function csSheetRestore() {
  csSheetApply(window.__csSheet || 0);
  csSheetAutoSig();
}

/* ==================== 第 60 轮：SQL 文件条 ====================
   口径（拍板原话「从哪里打开就保存在哪里」）：服务器文件 → 保存写回服务器那一份（覆盖前 confirm）；
   本地文件 → 保存经浏览器下载回同名（落到下载目录，浏览器不让写回原路径——界面明说，不谎称）；
   新写的没有来源 → 保存给指路。打开≠执行：进框后走原有全套（提交勾选、危险确认、多语句守门、? 绑值）。
   服务器文件落 data/sql_files/（工作区根，重启不丢），文件名白名单在后端，viewer 只能读。 */
window.__csFile = { origin: null, name: "", dirty: false };

function csFilePaintState() {
  const sh = csSheetCur(); if (sh) sh.file = window.__csFile;   // 来处跟着页走：paint 之后 __csFile 就是这一页攥着的那一份
  // 「有未保存的改动」那行字已撤（2026-12-11 用户要求）：脏没脏看页签名字后面那个点，来处看页签悬停。
  csPaintSheets();     // 页签上的名字与「脏了点」跟着这一页的最新来处走（这一趟是文件来处的唯一出口，敲字也路过）
}

async function csFileRefresh() {
  const sel = $("#csFileSel"); if (!sel) return;
  try {
    const r = await api("/api/sql-console/files");
    const files = r.files || [];
    sel.innerHTML = `<option value="">服务器文件（${files.length}）</option>`
      + files.map(f => `<option value="${esc(f.name)}">${esc(f.name)} · ${f.bytes} B · ${fmtLocal(new Date(f.mtime))}</option>`).join("");
    csSheetSyncSel();          // 选项是重建的：重建完按这一页的来处再回显一次，别让下拉停在「（服务器文件…）」
  } catch (e) {
    sel.innerHTML = `<option value="">（服务器文件读不到：${esc(String(e.message || e))}）</option>`;
  }
}

function csFileLocal(inp) {
  const file = inp.files && inp.files[0];
  inp.value = "";
  if (!file) return;
  if (file.size > 2 * 1024 * 1024) return toast(`这份文件 ${file.size} 字节，超过单文件上限 2MB：拆小一点再打开`, true);
  const rd = new FileReader();
  rd.onload = async () => {
    const d = await csDecodeBytes(rd.result);
    csSqlSet(d.text);
    window.__csFile = { origin: "local", name: file.name, dirty: false, enc: d.charset };
    csFilePaintState();
    toast(`已把 ${file.name} 读进语句框（${file.size} 字节，按 ${d.charset} 解的）：执行照旧走提交勾选与危险确认；💾 保存会下载回同名文件`);
  };
  rd.onerror = () => toast(`读不进来：${file.name}（浏览器没把内容给出来）`, true);
  rd.readAsArrayBuffer(file);
}
/** 字节→文字（与后端 decodeSqlBytes 同判据）：严格 UTF-8 试解，解不动回落 GBK；浏览器两家都内置。 */
async function csDecodeBytes(buf) {
  try { return { text: new TextDecoder("utf-8", { fatal: true }).decode(buf), charset: "UTF-8" }; }
  catch (e) { return { text: new TextDecoder("gbk").decode(buf), charset: "GBK" }; }
}

async function csFileSave() {
  if ((currentUser || {}).role === "viewer") return toast("只读账号不能保存（打开与下载可以）：要留痕请让有权限的账号存", true);
  const f = window.__csFile || {};
  const text = csSqlGet();
  if (f.origin === "server") {
    if (!await csConfirm(`把语句框现在的内容覆盖回服务器文件「${f.name}」？覆盖后服务器上就是这一份。`,
      { title: "覆盖服务器文件", yesText: "覆盖保存", danger: true })) return;
    const r = await api("/api/sql-console/files", { name: f.name, content: text, charset: f.enc || "UTF-8" });
    if (!r || r.ok === false) return toast(`没存成：${(r && r.error) || "接口没回话"}`, true);
    f.dirty = false; f.enc = r.charset || f.enc; csFilePaintState(); csFileRefresh();
    return toast(`已覆盖保存到服务器 data/sql_files/${r.name}（${r.bytes} 字节，按 ${r.charset} 写的）`
      + (r.lossyChars ? `：其中 ${r.lossyChars} 个字这一家编码编不出来，落盘写成了 ?——要留住它们就改用 UTF-8` : ""));
  }
  if (f.origin === "local") {
    csFileDownload(f.name, text);
    f.dirty = false; csFilePaintState();
    return toast(`已按「${f.name}」生成下载（UTF-8 编码${f.enc === "GBK" ? "：原文件是 GBK，浏览器编不回 GBK——要保留 GBK 就【☁ 存到服务器】" : ""}）：浏览器只能落到下载目录，不会自动写回你原来的磁盘路径`);
  }
  if (f.origin === "object") {
    return toast("这一页是库里对象的源码：库里那份原文不改（改完点【▶】编译才写回库），要留档请点【☁ 存到服务器】另存一份", true);
  }
  return toast("这一份还没有来处：点【☁ 存到服务器】起个名字留痕，或先【📂 打开本地 .sql】", true);
}

function csFileDownload(name, text) {
  const a = document.createElement("a");
  a.href = URL.createObjectURL(new Blob([text], { type: "text/plain;charset=utf-8" }));
  a.download = /\.sql$/i.test(name) ? name : name.replace(/\.[^.]*$/, "") + ".sql";
  document.body.appendChild(a); a.click(); a.remove();
  setTimeout(() => URL.revokeObjectURL(a.href), 3000);
}

async function csFileSaveServer() {
  if ((currentUser || {}).role === "viewer") return toast("只读账号不能存到服务器", true);
  const text = csSqlGet();
  if (!text.trim()) return toast("语句框是空的：没东西可存", true);
  const f = window.__csFile || {};
  let def = f.origin === "server" ? f.name
    : f.origin === "local" ? f.name.replace(/\.[^.]*$/, "") + ".sql"
    : f.origin === "object" ? String(f.name || "object").replace(/[\\/:*?"<>|\s]+/g, "_").slice(0, 80) + ".sql"
    : "query.sql";
  let err = "";
  // 名字不合规时后端会拒：把后端那句原样带回输入框再问一次，不让人从头点【☁】重来
  for (;;) {
    const name = await csAskFileName(def, err);
    if (name === null) return;
    let names = [];
    try { const l = await api("/api/sql-console/files"); names = ((l && l.files) || []).map(x => x.name); } catch (e) { }
    if (names.includes(name)
      && !await csConfirm(`服务器上已经有「${name}」：覆盖后那一份就是现在框里的内容。`, { title: "同名文件", yesText: "覆盖保存", danger: true })) {
      def = name; err = ""; continue;        // 不覆盖就退回输入框改个名字，而不是整趟作废
    }
    const r = await api("/api/sql-console/files", { name, content: text, charset: f.enc || "UTF-8" });
    if (!r || r.ok === false) { def = name; err = "没存成：" + ((r && r.error) || "接口没回话"); continue; }
    window.__csFile = { origin: "server", name: r.name, dirty: false, enc: r.charset || "UTF-8" };
    csFilePaintState();
    await csFileRefresh();
    const sel = $("#csFileSel"); if (sel) sel.value = r.name;
    toast(`已存到服务器 data/sql_files/（${r.bytes} 字节，按 ${r.charset} 写的）：换浏览器、重启服务都在，下次从下拉里打开`
      + (r.lossyChars ? `：其中 ${r.lossyChars} 个字这一家编码编不出来，落盘写成了 ?——要留住它们就改用 UTF-8` : ""));
    return;
  }
}

async function csFileOpenServer() {
  const sel = $("#csFileSel");
  const name = sel && sel.value;
  if (!name) return toast("先在上面的下拉里选一个服务器文件", true);
  const f = window.__csFile || {};
  if (csSqlGet().trim() && f.dirty && !await csConfirm(`框里有未保存的改动（${f.origin === "server" ? "服务器文件" : f.origin === "local" ? "本地文件" : "新写的内容"}「${f.name}」）：打开「${name}」会顶掉它，确认没有要存的东西？`,
    { title: "打开服务器文件", yesText: "打开", danger: true })) return;
  const r = await api("/api/sql-console/files/" + encodeURIComponent(name));
  if (!r || r.ok === false) return toast(`没打开成：${(r && r.error) || "接口没回话"}`, true);
  csSqlSet(r.content || "");
  window.__csFile = { origin: "server", name: r.name, dirty: false, enc: r.charset || "UTF-8" };
  if (sel) sel.value = r.name;
  csFilePaintState();
  toast(`已打开服务器文件「${r.name}」（${r.bytes} 字节，按 ${r.charset || "UTF-8"} 解的）：💾 保存会写回这一份`);
}

async function csFileDel() {
  if ((currentUser || {}).role === "viewer") return toast("只读账号不能删除服务器文件", true);
  const sel = $("#csFileSel");
  const name = sel && sel.value;
  if (!name) return toast("先在下拉里选一个要删的服务器文件", true);
  if (!await csConfirm(`删除服务器上的「${name}」？（语句框里的内容不动）`, { title: "删除服务器文件", yesText: "删除", danger: true })) return;
  const r = await api("/api/sql-console/files/" + encodeURIComponent(name), null, "DELETE");
  if (!r || r.ok === false) return toast(`没删成：${(r && r.error) || "接口没回话"}`, true);
  if ((window.__csFile || {}).origin === "server" && window.__csFile.name === name)
    window.__csFile = { origin: null, name: "", dirty: false };
  csFilePaintState(); csFileRefresh();
  toast(`已删除服务器文件「${name}」`);
}

/** 形态切到过程／函数且选中了数据源就自动读一次；查询形态没有签名这一说（普通预编译注册不了出参）。 */
function csAutoSig(why) {
  const mode = ($("#csMode") || {}).value || "query";
  if (mode === "query" || !csSelEnv()) { window.__csSig = null; csPaintSig(); csPaintHint(); return; }
  csLoadSig(why);
}

let csSigSeq = 0;

/**
 * 读参数签名：这是本台唯一一次「替你把方向填对」的动作，所以每一条回话都落在界面上（恒显，不悬停）。
 * 触发只有三处——切数据源、切形态、手工点【📡】。敲一个字就查一趟库会把这台子拖成不跟手。
 */
async function csLoadSig(why) {
  const e = csSelEnv();
  if (!e) { window.__csSig = { state: "noenv" }; csPaintSig(); return; }
  if (!(e.db_url || "").trim()) { window.__csSig = { state: "nourl" }; csPaintSig(); return; }
  const sql = csExecText();          // 送进库里读签名的那一条＝眼前要跑的这一条（选中段优先）
  if (!sql.trim()) { window.__csSig = { state: "nosql" }; csPaintSig(); return; }
  const seq = ++csSigSeq;
  const sid = csSheetId();           // 认账认到发起这一页：切了页就把结论留在原页，不动眼前的绑定表
  window.__csSig = { state: "loading", why: why || "" };
  csPaintSig(); csPaintHint();
  let r;
  try {
    r = await api("/api/db-proc-params", { envId: e.id, path: "", sql },
      null, { progress: true });
  } catch (err) {
    r = { ok: false, error: "接口没通：" + err.message };
  }
  if (seq !== csSigSeq) return;              // 已经有更新的一趟在飞，这一份过期了，不回写界面
  const sig = { state: r && r.ok ? "ok" : "no", r: r || {}, why: why || "", manual: {} };
  const sh = csSheetById(sid);
  if (!sh) return;                     // 发起那一页已经关了：这一趟的结论没有归属，绝不套到别的页上
  if (sh.id !== csSheetId()) {         // 切去别的页了：结论只写回发起那一页，界面等切回去再摆
    sh.sig = sig; csPaintSheets();
    toast(`「${csSheetLabel(sh)}」那一页的参数签名${r && r.ok ? "读好了：切回那一页才套进绑定表" : "没读到：切回那一页看原因"}`, !(r && r.ok));
    return;
  }
  window.__csSig = sig;
  if (r && r.ok) csSyncBinds();              // 套进绑定表（重排一次，值按位次原样留着）
  csPaintSig(); csPaintHint();
}

/** 库里那一份签名 → 绑定表每一行的默认方向/类型；手工改过的位以手工为准，本函数从不覆盖 manual。 */
function csSigSlot(i) {
  const s = window.__csSig;
  if (!s || s.state !== "ok") return null;
  const al = csSigAlign(s.r);
  if (!al || al.off === null) return null;
  const p = (s.r.params || [])[i - al.off];
  if (!al.matched || !p || !p.inOut) return null;
  if ((s.manual || {})[i]) return null;      // 这一位你手工动过，库里那份就只当参考
  const out = p.inOut === "OUT" || p.inOut === "INOUT";
  const types = ((window.__csDialects || {}).outTypes) || [];
  return { out, type: out && p.jdbcType && types.includes(p.jdbcType) ? p.jdbcType : "VARCHAR", p };
}

/**
 * 位数对齐只算一次，结论恒显在界面上：存储过程是「第 k 个 ? ＝ 库里第 k 位」；
 * 函数形态那条骨架是 <code>{ ? = call …( ? ) }</code>，第一个 ? 是返回值那一档，
 * 而 ALL_ARGUMENTS 逐位回的是形参（返回值在另一行），所以整表错开一位。
 * 对不上（off=null）时绝不硬套——本系统不替你改语句，只把差异说清。
 */
function csSigAlign(r) {
  const mode = ($("#csMode") || {}).value || "query";
  const n = bindSites(csExecText()).length;
  const count = (r.params || []).length;
  const off = mode === "function" ? 1 : 0;
  const matched = count === n - off;
  return { mode, n, count, off: matched ? off : null, matched };
}

function csMarkManual(i) {
  const s = window.__csSig;
  if (s && s.r) s.manual = Object.assign({}, s.manual || {}, { [i]: 1 });
  csSyncBinds();
  csSheetCommit();     // 方向／类型这一改是这一页的事实，立刻收进页里（重排后的 DOM 就是眼前这份）
}

/** 签名状态：只说事（读到／对不上／没读到），空闲时不占一行（第 75 轮返工：说明进 tips）。 */
function csPaintSig() {
  const sh0 = csSheetCur(); if (sh0) sh0.sig = window.__csSig;   // 签名跟着页走：读到／没读到／没读过都只算这一页的
  const el = $("#csSigState");
  if (!el) return;
  const s = window.__csSig;
  if (!s) { el.innerHTML = ""; return; }
  const src = s.why ? `<span class="muted">（${esc(s.why)}）</span>` : "";
  if (s.state === "loading") { el.innerHTML = `读参数签名中…（库里只跑一条写死的只读 SELECT，不重跑过程）${src}`; return; }
  if (s.state === "noenv") { el.innerHTML = `<span style="color:var(--amber)">没选数据源：签名要到库里读，没连谁都读不了</span>`; return; }
  if (s.state === "nourl") { el.innerHTML = `<span style="color:var(--amber)">这条数据源没配数据库 URL，向库里发不出这一条只读查询</span>`; return; }
  if (s.state === "nosql") { el.innerHTML = `<span style="color:var(--amber)">语句框是空的：认不出调用对象，就没法读它的参数签名</span>`; return; }
  const r = s.r || {};
  if (s.state === "no") { el.innerHTML = `<span style="color:var(--amber)">没读到签名：${esc(r.error || "后端没回原因")}</span>`
      + ` <span class="muted">方向按你下拉里的为准（默认全是入参）。</span>${src}`; return; }
  const al = csSigAlign(r), ps = r.params || [];
  const dirs = ps.map(p => p.inOut || "?").join(" ");
  const cols = r.sigCols ? `<div class="muted" style="font-size:12px">${esc(r.sigCols)}</div>` : "";
  const lvl = r.levelHow ? `<div class="muted" style="font-size:12px">${esc(r.levelHow)}`
      + (r.returnNote ? `；${esc(r.returnNote)}` : "") + `</div>` : "";
  const how = r.argHow ? `<div class="muted" style="font-size:12px">名字这一趟：${esc(r.argHow)}</div>` : "";
  const whyEmpty = r.missing ? `<div class="muted" style="font-size:12px">${esc(r.missing)}</div>` : "";
  if (!al.matched) {
    el.innerHTML = `<span style="color:var(--amber)">库里说 <code>${esc(r.path || "")}</code> 要 ${al.count} 位（${esc(dirs)}），`
      + `执行范围里是 ${al.n} 个 <code>?</code>${al.mode === "function" ? "（函数形态第一个 <code>?</code> 算返回值那一档）" : ""}——对不上：`
      + `<b>不替你改绑定表，也不替你改语句</b>，下面这张表按库里的逐位列出来给你核。</span>${src}` + cols + lvl + how + whyEmpty;
    return;
  }
  const nMan = Object.keys(s.manual || {}).length;
  el.innerHTML = `<b style="color:var(--green)">✓ 签名已读</b>：${al.count} 位 · ${r.outCount || 0} 出参（${esc(dirs)}）`
    + ` · 来源 ${esc(r.tierLabel || r.tier || "")}${al.off ? ` · 返回值档错开 ${al.off} 位` : ""}`
    + (nMan ? ` · <span style="color:var(--amber)">手工改过 ${nMan} 位</span>` : "")
    + cols + lvl + how + whyEmpty;
}


/** 按库型填一条语法骨架：这一家、这一种形态的模板只来自后端那份矩阵，前端不编。框里已有内容先问一句再覆盖。 */
async function csFillSkeleton() {
  const ta = $("#csSql"); if (!ta) return;
  const e = csSelEnv();
  if (!e) return toast("先选一个数据源：骨架是按这一家库的方言给的，没选中就不知道给哪一份", true);
  const t = e.db_type_eff || "";
  const d = csDialect(t);
  if (!d) {
    return toast(`${t || "这条数据源的库类型没认出来"}不在后端那份六库矩阵里，没有骨架可给（不编一份）`, true);
  }
  const mode = ($("#csMode") || {}).value || "query";
  const sk = (d.skeleton || {})[mode];
  if (!sk) return toast(`矩阵里没这条【${t} · ${mode}】的骨架（后端那份只有三种形态各一条），不自己拼`, true);
  if (csSqlGet().trim() && !await csConfirm("框里已经有语句：用骨架覆盖这一框？（只是覆盖输入框，不发任何东西）", { title: "覆盖语句框", yesText: "覆盖" })) return;
  csSqlSet(sk);
  const ta0 = $("#csSql"); if (ta0) fitTextarea(ta0);   // 没挂 CM 时的回落：textarea 自己不缩
  toast(`已按【${t} · ${mode === "query" ? "查询" : mode === "function" ? "函数" : "存储过程"}】填一条骨架：尖括号里是要你填的，不是库里的真表名`);
}

/** 这一页「眼前这份结果不是这一格现在连的库跑出来的」那句归因：读的是画结果那一刻落下的 sh.resEnv（见 csPaintResult／csPaintMulti），不存文案快照。
 *  切回原来那条数据源这句自己就消失——存快照的话，切回去之后那句「是在别的库跑的」就成了谎话。 */
function csStaleHtml() {
  const sh = csSheetCur(); if (!sh) return "";
  const resEnv = sh.resEnv || "";
  if (!resEnv || resEnv === String(sh.env || "")) return "";
  return `<div style="color:var(--amber);margin-top:2px">⚠ 下面这份结果是在数据源「${esc(csEnvLabel(resEnv))}」上跑出来的，`
    + `这一页现在连的是「${esc(csEnvLabel(sh.env))}」：要看新库的结论请重新【▶ 执行】（这一份没被销毁，切回原来那条源它就又是当前结论）</div>`;
}

/** 按钮说明＝模板里那句静态的＋这一条连接的动态事实（DDL 可否回滚／上限／列注释通路／出参注册）。
 *  tipBase 把静态那句存底，重复刷不叠加（第 75 轮返工：页面常态一行不占，说明全在悬停里）。 */
function csDynTip(el, extra) {
  if (!el) return;
  if (!el.dataset.tipBase) el.dataset.tipBase = el.dataset.tip || "";
  el.dataset.tip = el.dataset.tipBase + (extra ? " " + extra : "");
}

function csPaintCap() {
  const el = $("#csCap"); if (!el) return;
  const e = csSelEnv();
  const dErr = window.__csDialectErr;
  const lost = (csSheetCur() || {}).envLost;
  // 这一格只在出事时说话：数据源丢了、矩阵没取到、眼前结果是别的库跑出来的；健康时一行不占
  const warn = !e ? (lost
      ? `这一页原本连的是「${esc(csEnvLabel(lost))}」，这条数据源已经不在列表里（被删了或没配数据库 URL）：语句发不进任何库，要接着跑就在上面重新选一条`
      : "") : "";
  el.innerHTML = (warn ? `<span style="color:var(--amber)">${warn}</span>` : "")
    + (dErr ? `${warn ? " · " : ""}<span style="color:var(--amber)">${esc(dErr)}</span>` : "") + csStaleHtml();
  // 长说明全部收进按钮 tips：执行（上限／形态口径）、提交更改（这一家的 DDL 回滚）、带出注释（通路）。
  // 两个开关的 data-tip 挂在外层 label 上（悬停命中的就是它），input 上设置看不见。
  const d = e ? csDialect(e.db_type_eff || "") : null;
  const dd = window.__csDialects || {};
  const mode = ($("#csMode") || {}).value || "query";
  csDynTip($("#csRunBtn"),
    `上限：${dd.maxRows == null ? "行数上限没取到" : "单次最多回 " + dd.maxRows + " 行"} · ${dd.queryTimeoutSec == null ? "超时没取到" : "单条 " + dd.queryTimeoutSec + " 秒"}`
    + (e && mode !== "query" ? `。当前形态【${mode === "function" ? "函数" : "存储过程"}】走 CallableStatement：出参位先注册再回读；这一位填了值就是 INOUT，留空是纯 OUT` : ""));
  const commitLab = ($("#csCommit") || {}).closest && $("#csCommit").closest("label");
  const notesLab = ($("#csNotes") || {}).closest && $("#csNotes").closest("label");
  csDynTip(commitLab, e ? (d
      ? (d.ddlRollbackable ? "这一家 DDL 可在事务里回滚（不勾提交就不留痕）"
        : "这一家 DDL 隐式提交、不可回滚——只有勾了【可弃库】的这条连接才放行")
      : `${e.db_type_eff || "库类型未识别"}不在这份六库矩阵里，回滚口径不做保证（库里怎么对待这条 DDL，本台不猜）`) : "");
  csDynTip(notesLab, e ? (d ? "列注释通路：" + d.notesVia
      : `这一家（${e.db_type_eff || "未识别"}）不在矩阵的记录范围里，通路不做说明——有没有真取到注释，看结果区每一列第二行`) : "");
  // 这行只在真出事（数据源丢了／矩阵没取到／结果出自别的库）时占高度，健康时收起来；文字一个字不少
  const capRow = $("#csCapRow");
  if (capRow) capRow.style.display = (el.textContent || "").trim() ? "flex" : "none";
}

/** 模式与危险口径恒显在这一行——不靠悬停才知道自己此刻走的是哪条通道 */
function csPaintState() {
  const el = $("#csState"); if (!el) return;
  const commit = !!($("#csCommit") || {}).checked;
  const notesOn = !!($("#csNotes") || {}).checked;
  const e = csSelEnv(), d = e ? csDialect(e.db_type_eff || "") : null;
  const hazard = `DROP / TRUNCATE / GRANT / REVOKE 任何时候都要确认`
    + (commit ? "；无 WHERE 的 UPDATE/DELETE 现在也要确认（因为勾了提交）" : "；无 WHERE 的整表 UPDATE/DELETE 只在勾了【提交更改】时要确认");
  el.innerHTML = `<b>${commit ? badge("提交通道 · 执行完真落库", "red") : badge("回滚模式 · 执行完库里不留痕", "green")}</b>
    <span>${notesOn ? "列注释：查（在同一条连接上补一趟字典视图）" : "列注释：不查（列头只有字段名）"}</span>
    <span data-tip="${esc(hazard)}。确认弹屏摆语句全文与只读影响行数预估，勾了「我已逐字看过」才发得出去。">危险语句：要先确认</span>
    ${e && d && !d.ddlRollbackable && e.allow_ddl_commit != 1 ? `<span style="color:var(--red)">这一家 DDL 不可回滚，且这条连接没勾【可弃库】：DDL 会被闸门拦下（勾了提交也一样拦）</span>` : ""}
`;
}

/** 绑定表行数永远等于语句里的 ? 个数：后端按 ? 出现顺序逐位 setObject，多一行就绑到不存在的位上、必报错。
    所以这里不给【加一位／删一行】——位数由语句决定，改位数就改语句。已有各行的值/方向/类型按位次原样留着。
    prev 有两个来源：同页重排读界面上现成的那一表；切页时把这一页存着的那份（sh.binds）当 restore 传进来。 */
function csSyncBinds(restore) {
  const box = $("#csBinds"); if (!box) return;
  hideTip();   // 绑定表随光标活动重排：悬停中的说明（出参类型没取到那颗）不能连着被换掉的行挂着
  // 绑定表数的是「执行范围」里的 ?，与 csRun/csBuildBody 同一个口径：选中段带 ? 就为它建行，没选中才等于整框。
  const n = bindSites(csExecText()).length;
  const prev = restore
    ? restore.map(x => ({ v: (x || {}).v || "", dir: (x || {}).dir || "in", type: (x || {}).type || "VARCHAR" }))
    : Array.from(box.querySelectorAll("[data-csv]")).map(inp => {
    const tr = inp.closest("tr");
    return { v: inp.value,
      dir: (tr.querySelector("[data-csd]") || {}).value || "in",
      type: (tr.querySelector("[data-cst]") || {}).value || "VARCHAR" };
  });
  window.__csBindCount = n;
  const bindsLabel = $("#csBindsLabel");
  if (bindsLabel) bindsLabel.style.display = n ? "" : "none";
  if (!n) {
    box.innerHTML = "";
    csPaintHint();
    return;
  }
  const types = ((window.__csDialects || {}).outTypes) || [];
  const rows = [];
  for (let i = 0; i < n; i++) {
    const sig = csSigSlot(i);
    // 你手工动过这一位 → 以你眼前的下拉为准；没动过 → 以库里那份为准；库里那份也没读到 → 才回到「入参」这个默认
    const p = prev[i] && ((window.__csSig || {}).manual || {})[i] ? prev[i]
      : (sig ? { v: (prev[i] || {}).v || "", dir: sig.out ? "out" : "in",
                 type: sig.type || ((prev[i] || {}).type || "VARCHAR") }
        : (prev[i] || { v: "", dir: "in", type: "VARCHAR" }));
    const out = p.dir === "out";
    const who = ((window.__csSig || {}).manual || {})[i]
      ? `<span style="color:var(--amber)">手工改过</span>${sigSrcHint((window.__csSig || {}).r, i)}`
      : sig ? `<span style="color:var(--green)">库里 ${esc(sig.p.inOut || "?")}${sig.p.name ? " · " + esc(sig.p.name) : ""}</span>`
      : `<span class="muted">默认入参</span>`;
    rows.push(`<tr><td class="muted">#${i + 1}</td>
      <td><input data-csv="${i}" value="${esc(p.v)}" onchange="csSheetCommit()" placeholder="${out ? "留空＝纯出参（库里回写）；填了值＝INOUT" : "第 " + (i + 1) + " 个 ?；写成 JSON 就按 JSON 送"}"></td>
      <td><select data-csd="${i}" onchange="csMarkManual(${i})"><option value="in"${out ? "" : " selected"}>入参</option><option value="out"${out ? " selected" : ""}>出参</option></select></td>
      <td>${types.length
        ? `<select data-cst="${i}" ${out ? "" : "disabled"} onchange="csMarkManual(${i})">${types.map(t => `<option value="${t}" ${t === p.type ? "selected" : ""}>${t}</option>`).join("")}</select>`
        : `<input value="VARCHAR" disabled data-cst-note="1" data-tip="${esc(window.__csDialectErr || "出参类型清单没从后端取到")}>`}</td>
      <td class="wrap" style="font-size:12px">${who}</td></tr>`);
  }
  box.innerHTML = `<div class="tbl-scroll"><table class="cs-bind"><tr><th style="width:48px">第几 ?</th><th>值</th>
      <th style="width:104px">方向</th><th style="width:132px">出参类型</th><th style="width:170px">方向来源</th></tr>${rows.join("")}</table></div>
    <div class="muted mt" style="font-size:12px">方向选<b>出参</b>只在【存储过程】【函数】两种形态下有效——查询形态走普通预编译，注册不了出参，执行前就会拦。
      「方向来源」这一列说清这一位是谁定的：<b>库里</b>＝上面【📡】那一趟按数据字典回的 IN／OUT 填的；<b>手工改过</b>＝以你下拉里选的为准，库里那份只当参考；<b>默认入参</b>＝两边都没说过，这一位还没核。
      ${types.length ? "" : `<span style="color:var(--amber)">出参类型这一格取不到后端那份清单（${esc(window.__csDialectErr || "接口没通")}），所以是灰的：这一位声明不成出参。</span>`}</div>`;
  fitControls(box);
  csPaintHint();
}

/** 这一位库里怎么说的，永远摆在手工作废旁边——改过之后也要能看见原话，不然「手工改过」就变成没有对照。 */
function sigSrcHint(r, i) {
  const al = r ? csSigAlign(r) : null;
  if (!al || !al.matched) return "";
  const p = (r.params || [])[i - al.off];
  if (!p) return "";
  return `<div class="muted" style="font-size:11px">库里第 ${p.slot} 位：${esc(p.inOut || "?")} `
    + `${esc(p.dbType || "类型没回")}${p.jdbcType ? " → " + esc(p.jdbcType) : ""}${p.typeNote ? "（" + esc(p.typeNote) + "）" : ""}</div>`;
}

function csPaintHint() {
  const el = $("#csSqlHint"); if (!el) return;
  const box = $("#csBinds");
  const n = window.__csBindCount || 0;
  const mode = ($("#csMode") || {}).value || "query";
  const outs = box ? Array.from(box.querySelectorAll("[data-csd]")).filter(s => s.value === "out").length : 0;
  let h = "";
  if (outs && mode === "query") h += `<div style="color:var(--amber);margin-top:2px">有 ${outs} 位标成出参，但当前形态是【查询】：注册不了出参，【▶ 执行】会被拦下。要测出参就把形态切成【存储过程】或【函数】。</div>`;
  const s = window.__csSig;
  // 位数对不上时把库里那份逐位摆出来：这时候最需要的不是「套上」，是看得见差在哪一位
  if (s && s.state === "ok" && !csSigAlign(s.r).matched) {
    const ps = s.r.params || [];
    h += `<div class="mt"><table class="cs-bind"><tr><th>库里第几位</th><th>参数名</th><th>方向</th><th>库里类型</th><th>本系统认的出参类型</th></tr>`
      + ps.map(p => `<tr><td>${p.slot}</td><td>${esc(p.name || "（字典没回名字）")}</td>`
        + `<td>${badge(p.inOut || "没回", p.inOut === "IN" ? "gray" : "amber")}</td>`
        + `<td><code>${esc(p.dbType || "")}</code>${p.typeOwner ? `<span class="muted"> · ${esc(p.typeOwner)}</span>` : ""}</td>`
        + `<td>${p.jdbcType ? `<code>${esc(p.jdbcType)}</code>` : `<span style="color:var(--amber)">认不出，不替你填</span>`}</td></tr>`).join("")
      + `</table><span class="muted" style="font-size:12px">上面这张是库里 ${esc(s.r.path || "")} 的逐位原话；`
      + `要套进绑定表就让 <code>?</code> 的个数对上（函数形态另加返回值那一档），对不上本系统不替你改任何一格。</span></div>`;
  }
  el.innerHTML = h;
}

/** 一个 ? 的取值规则只有一条：空串是 NULL（不是字符串 "null"），能 JSON 起来就按 JSON 送。与 SQL 直测共用。 */
function csBindValue(raw) { if (raw === "") return null; try { return JSON.parse(raw); } catch (e) { return raw; } }

/** 把界面上的绑定行组成后端认得的那份 body；与执行层口径不符的先在界面说清，不发一条必错的请求。 */
function csBuildBody() {
  const sql = csExecText();                          // 与 csRun 同一个执行范围口径：选中段里的 ? 也数进绑定表
  const mode = ($("#csMode") || {}).value || "query";
  csSyncBinds();                                  // 位数永远以执行范围这条原文为准（改过语句或换选区就先重排）
  const box = $("#csBinds");
  const inputs = box ? Array.from(box.querySelectorAll("[data-csv]")) : [];
  const n = bindSites(sql).length;
  if (inputs.length !== n) {
    return { error: `语句里有 ${n} 个 ?，绑定表却是 ${inputs.length} 行（刚改过语句没重排）：再点一次【▶ 执行】会按 ${n} 行重排，或先手工核对` };
  }
  const values = [], outParams = [];
  for (let i = 0; i < inputs.length; i++) {
    const inp = inputs[i];
    const tr = inp.closest("tr");
    values.push(csBindValue(inp.value));
    if (((tr.querySelector("[data-csd]") || {}).value) !== "out") continue;
    const t = tr.querySelector("[data-cst]");
    if (!t || t.disabled) {
      return { error: `第 ${i + 1} 位要声明出参，但出参类型这一格取不到后端那份清单（灰的）：不猜类型，这一位发不出去` };
    }
    outParams.push({ slot: i + 1, name: "#" + (i + 1), type: t.value });
  }
  if (outParams.length && mode === "query") {
    return { error: `有 ${outParams.length} 个出参位，但形态是【查询】：普通预编译注册不了出参（这些位会被当入参绑，驱动必报错）。把形态切成【存储过程】或【函数】再执行。` };
  }
  return { body: { envId: Number(($("#csEnv") || {}).value || 0), sql, values, outParams,
    allowCommit: !!($("#csCommit") || {}).checked, isProcedure: mode !== "query",
    wantNotes: !!($("#csNotes") || {}).checked, hazardAck: false } };
}

/* ---------- 第 59 轮 F：多语句执行 + 结果 tab + 选定执行 ----------
   分句只在前端做：按顶层分号拆，单引号（含 '' 转义）与 -- / /* 注释里的分号不算，
   与执行层 bindSites 同一套「引号里不算」判据。三类硬拦下、绝不硬拆：
   ① PL/SQL 块（BEGIN/DECLARE/CREATE 过程函数包触发器）——块里的分号不是分隔符，按分号拆会拆错语义；
   ② 带 ? 的语句——绑定表只有一份，值没法安全拆到各条（宁可少灌，不可错灌）；
   ③ 存储过程/函数形态里认不出 call 写法的语句——按这种形态发普通语句驱动必报错。
   批量执行＝逐条各发一趟 /api/db-test（不是一条 multi 语句）：每条是独立一笔，
   没勾提交就每条各自回滚、勾了就每条各自提交——这一点恒显在 tab 条上，不藏在悬停里。 */

/** 按顶层分号拆；引号与注释里的分号不算。与 bindSites 同判据：单引号里的 ? / ; 不算。 */
function csSplitStmts(sql) {
  const out = [];
  let cur = "", inStr = false, inLine = false, inBlock = false;
  for (let i = 0; i < sql.length; i++) {
    const ch = sql[i], nx = sql[i + 1] || "";
    if (inLine) { cur += ch; if (ch === "\n") inLine = false; continue; }
    if (inBlock) { cur += ch; if (ch === "*" && nx === "/") { cur += nx; i++; inBlock = false; } continue; }
    if (inStr) {
      cur += ch;
      if (ch === "'") { if (nx === "'") { cur += nx; i++; } else inStr = false; }
      continue;
    }
    if (ch === "'") { inStr = true; cur += ch; continue; }
    if (ch === "-" && nx === "-") { inLine = true; cur += ch; continue; }
    if (ch === "/" && nx === "*") { inBlock = true; cur += ch; continue; }
    if (ch === ";") { if (cur.trim()) out.push(cur.trim()); cur = ""; continue; }
    cur += ch;
  }
  if (cur.trim()) out.push(cur.trim());
  return out;
}

/** 去掉字符串与注释后的原文（保原样大小写），给词序列与对象名解析共用这一个剥法。 */
function csSqlStripped(sql) {
  let s = "", inStr = false, inLine = false, inBlock = false;
  for (let i = 0; i < sql.length; i++) {
    const ch = sql[i], nx = sql[i + 1] || "";
    if (inLine) { if (ch === "\n") inLine = false; continue; }
    if (inBlock) { if (ch === "*" && nx === "/") { inBlock = false; i++; } continue; }
    if (inStr) { if (ch === "'") { if (nx === "'") i++; else inStr = false; } continue; }
    if (ch === "'") { inStr = true; continue; }
    if (ch === "-" && nx === "-") { inLine = true; continue; }
    if (ch === "/" && nx === "*") { inBlock = true; continue; }
    s += ch;
  }
  return s;
}

/** 去掉字符串与注释后的词序列（全大写），给块识别与 call 识别用。 */
function csSqlWords(sql) {
  return csSqlStripped(sql).toUpperCase().split(/[^A-Z0-9_#$]+/).filter(Boolean);
}

function csHasPlsqlBlock(sql) {
  const w = csSqlWords(sql);
  if (w.includes("BEGIN") || w.includes("DECLARE")) return true;
  for (let i = 0; i < w.length; i++) {
    if (w[i] !== "CREATE") continue;
    let j = i + 1;
    if (w[j] === "OR" && w[j + 1] === "REPLACE") j += 2;
    if (w[j] === "EDITIONABLE" || w[j] === "NONEDITIONABLE") j++;   // 库里导出的 DDL 常带 EDITIONABLE
    if (["PROCEDURE", "FUNCTION", "PACKAGE", "TRIGGER", "TYPE", "PACKAGEBODY", "TYPEBODY"].includes(w[j])) return true;
  }
  return false;
}

/** 执行范围「整块就是一个 PL/SQL 块」：这时结尾那颗分号是这一块自己的收尾，不是多条之间的分隔——按一条走。
    判据只看第一个实义词：匿名块从 BEGIN／DECLARE 起头，DDL 块从 CREATE [OR REPLACE] 过程／函数／包／触发器／类型 起头。
    块外面还挂着别的语句（首词不是这些）时不算，仍走多语句那条拒绝路。 */
function csWholeIsBlock(sql) {
  const w = csSqlWords(sql);
  if (!w.length) return false;
  if (w[0] === "BEGIN" || w[0] === "DECLARE") return true;
  if (w[0] !== "CREATE") return false;
  let i = w[1] === "OR" && w[2] === "REPLACE" ? 3 : 1;
  if (w[i] === "EDITIONABLE" || w[i] === "NONEDITIONABLE") i++;   // 库里导出的 DDL 常带 EDITIONABLE
  return ["PROCEDURE", "FUNCTION", "PACKAGE", "TRIGGER", "TYPE", "PACKAGEBODY", "TYPEBODY"].includes(w[i]);
}

function csMultiGuard(stmts) {
  if (csHasPlsqlBlock(stmts.join(";\n"))) {
    return { error: "执行范围里认出了 PL/SQL 块（BEGIN／DECLARE，或 CREATE 过程／函数／包／触发器）：块里的分号不是语句分隔，按分号拆会拆错语义——所以不拆。整块执行请只选中这一块再点【▶ 执行】。" };
  }
  const withBinds = stmts.map((s, i) => [i, bindSites(s).length]).filter(([, n]) => n > 0);
  if (withBinds.length) {
    return { error: `第 ${withBinds.map(([i]) => i + 1).join("、")} 条里有 ?——绑定表只有一份，值没法安全拆到各条（灌错位比不灌更糟）。要跑带 ? 的那一条：选中它单独执行。` };
  }
  return {};
}

/** 整跑前最后一道闸：形态为存储过程/函数时，每一条都得认得出 call 写法，认不出就不发。 */
function csMultiCallGuard(stmts, mode) {
  if (mode === "query") return null;
  const noCall = stmts.map((s, i) => [i, csSqlWords(s)]).filter(([, w]) => !w.includes("CALL"));
  if (noCall.length) {
    return `形态是【${mode === "function" ? "函数" : "存储过程"}】但第 ${noCall.map(([i]) => i + 1).join("、")} 条认不出调用写法（{call …}）：按这种形态发普通语句，驱动必报错。普通语句请切回【查询】形态，或单独选中要核对的那条再看一眼。`;
  }
  return null;
}

async function csRunMulti(stmts, opts) {
  opts = opts || {};
  // 第 74 轮：编辑态「▶ 应用到库」复用这一条整批通道，但数据源／形态／提交口径认它自己那份（opts），
  // 不跟眼前 SQL 页签走——表结构弹屏可以从⑤台打开，那一页的数据源未必是眼前这一条。缺省仍读界面那几格（老路一字不动）。
  const mode = opts.mode != null ? opts.mode : (($("#csMode") || {}).value || "query");
  const callGuard = csMultiCallGuard(stmts, mode);
  if (callGuard) { toast(callGuard, true); return { sent: 0, okCount: 0, allOk: false, cancelled: false, guard: callGuard }; }
  const envId = opts.envId != null ? Number(opts.envId) : Number(($("#csEnv") || {}).value || 0);
  const allowCommit = opts.allowCommit != null ? !!opts.allowCommit : !!($("#csCommit") || {}).checked;
  const wantNotes = opts.wantNotes != null ? !!opts.wantNotes : !!($("#csNotes") || {}).checked;
  const cur = csSheetCur();
  // 这一批认账认到发起时那一页（M.sheet）、当时那一趟的提交口径（M.commit）与那条数据源（M.envId）：中途切页、改勾选、换库都不改这三条事实
  window.__csMulti = { stmts: stmts.map((sql, i) => ({ i, sql, r: null, body: null })),
    active: 0, running: false, checking: true, sheet: cur ? cur.id : null, commit: allowCommit, envId };
  const M = window.__csMulti;
  // SQL 结果区照旧画；编辑态另给一颗 onProgress 把进度回灌到它自己那颗弹屏（两处都不收走）
  const paint = () => { csPaintMulti(); if (opts.onProgress) opts.onProgress(M); };
  paint();
  // 第 67 轮：整批先问一次「这几条要不要人逐字看过」（和真执行同一条闸），要看的摆一颗弹屏一次认账——
  // 不再像第 59 轮那样每条各弹一次、弹完还只补发那一条，害得 4 条改表要弹 4 次、点 4 轮
  const ackIdx = await csBatchPrecheck(M, stmts, envId, allowCommit, mode !== "query");
  if (ackIdx === null) {
    M.checking = false; paint();
    toast(`整批 ${stmts.length} 条一条都没发：确认弹屏取消了（也一条都没进库）`);
    return { sent: 0, okCount: 0, allOk: false, cancelled: true };
  }
  M.checking = false; M.running = true; M.ackIdx = ackIdx;
  let sent = 0, okCount = 0;
  for (const st of M.stmts) {
    const body = { envId, sql: st.sql, values: [], outParams: [],
      allowCommit, isProcedure: mode !== "query", wantNotes, hazardAck: ackIdx.includes(st.i) };
    st.body = body;
    M.active = st.i;
    paint();
    let r;
    try {
      r = await api("/api/db-test", body, null, { progress: true });
    } catch (err) { r = { ok: false, error: "接口没通：" + err.message }; }
    st.r = r || { ok: false, error: "后端没回" };
    sent++;
    if (r && r.ok) okCount++;
    if (r && r.hazard) {
      // 只有预检没走通（回落老路）时才会到这里：那条仍按第 59 轮那样一条一确认，闸不会被绕过
      M.running = false; paint();
      csHazardModal(body, r, csMultiAck, M.sheet);
      toast(`第 ${st.i + 1} 条是危险语句：整批停在这一条，后面 ${M.stmts.length - st.i - 1} 条一条都没发；确认弹屏也只会执行这一条` + csMultiWhere(M), true);
      return { sent, okCount, allOk: false, cancelled: false, stoppedAt: st.i, hazard: true };
    }
    if (!r || !r.ok) {
      M.running = false; paint();
      toast(`第 ${st.i + 1} 条没执行成：${String((r && r.error) || "后端没回原因").slice(0, 90)}——后面 ${M.stmts.length - st.i - 1} 条一条都没发` + csMultiWhere(M), true);
      return { sent, okCount, allOk: false, cancelled: false, stoppedAt: st.i };
    }
  }
  M.running = false;
  paint();
  toast(`${M.stmts.length} 条全部执行完` + csMultiWhere(M));
  return { sent, okCount, allOk: true, cancelled: false };
}

/** 整批预检（只判定、一条都不执行）。
    回 {@code null}＝一条都别发（取消弹屏／那一页已经关了）；回下标数组＝这些已在弹屏上认过账，
    空数组＝这一批不需要认账，或预检本身没走通（那就回落到第 59 轮的逐条弹屏，闸仍在，绝不绕过）。 */
async function csBatchPrecheck(M, stmts, envId, allowCommit, isProcedure) {
  let r;
  try {
    r = await api("/api/db-hazard-check", { envId, stmts, allowCommit, isProcedure }, null, { progress: true });
  } catch (e) {
    toast("整批预检没走通（" + String(e.message || e).slice(0, 90) + "）：回落到「一条一确认」的老路——闸仍在，只是每条各弹一次", true);
    return [];
  }
  if (!r || !r.ok) {
    toast("整批预检没问成：" + String((r && r.error) || "后端没回").slice(0, 90) + "——回落到「一条一确认」的老路（闸仍在）", true);
    return [];
  }
  const items = r.items || [];
  if (!items.some(it => it.needAck)) return [];
  return new Promise(res => csBatchAckModal(M, items, allowCommit, idx => res(idx), () => res(null)));
}

/** 第 67 轮的整批确认屏：这一批里要认账的那几条一次列全、一次勾认。
    点遮罩／任何「没按下确认」的出路都按取消算——绝不默默把整批发出去。 */
function csBatchAckModal(M, items, allowCommit, onAck, onCancel) {
  const need = items.filter(it => it.needAck);
  const rest = items.filter(it => !it.needAck).map(it => it.i + 1);
  const kinds = {};
  need.forEach(it => { const k = (it.hazard || {}).kind || "危险"; kinds[k] = (kinds[k] || 0) + 1; });
  const kindName = { "ddl-commit": "DDL（建表／改表／编译对象）", keyword: "删对象／改权限级",
    "full-table-dml": "无 WHERE 的整表 UPDATE/DELETE" };
  const kindText = Object.keys(kinds).map(k => `${kindName[k] || k} ${kinds[k]} 条`).join("、");
  const sep = `<hr style="border:0;border-top:1px solid var(--line,#ddd);margin:14px 0">`;
  const entries = need.map(it => csHazardEntryHtml(
    Object.assign({ statement: (M.stmts[it.i] || {}).sql }, it.hazard || {}), allowCommit, it.i + 1)).join(sep);
  let decided = false;
  const done = fn => { if (!decided) { decided = true; fn(); } };
  const m = modal(`<h3>⚠ 这一批 ${items.length} 条里有 ${need.length} 条要先看清</h3>
    <div class="muted mb">整批一次认账：下面这 ${need.length} 条逐字看完，勾一次就把这一批 ${items.length} 条按原顺序各发一趟
      （每条仍各自一笔留痕）。取消则一条都不发。</div>
    <div class="cs-state mb"><b>要认账的：${esc(kindText)}</b>${rest.length
      ? `<b>另外第 ${rest.join("、")} 条不用认账（不需要这一道确认，照原样发）</b>`
      : `<b>这一批每一条都要认账</b>`}</div>
    <div style="max-height:44vh;overflow:auto">${entries}</div>
    <label class="mt" style="display:block"><input type="checkbox" id="csAck"> 我已逐字看过以上 ${need.length} 条语句全文，确认按原文执行</label>
    <div class="actions"><button class="ghost" id="csNo">取消（一条都不发）</button>
      <button class="danger" id="csGo">确认这 ${need.length} 条，整批执行</button></div>`);
  const cancelWith = msg => { m.remove(); if (msg) toast(msg, true); done(onCancel); };
  m.querySelector("#csNo").onclick = () => cancelWith();
  m.querySelector("#csGo").onclick = () => {
    if (!m.querySelector("#csAck").checked) return toast(`先勾上「我已逐字看过以上 ${need.length} 条语句全文」——不勾就不发`, true);
    if (!csSheetById(M.sheet)) return cancelWith("发起这一批的那一页已经关掉了：一条都没发");
    m.remove();
    done(() => onAck(need.map(it => it.i)));
  };
  // 点遮罩等「没决定」的出路：按取消算。MutationObserver 只盯一件事——这颗弹屏没了，而用户没勾认过
  const mo = new MutationObserver(() => { if (!document.body.contains(m)) { mo.disconnect(); done(onCancel); } });
  mo.observe(document.body, { childList: true });
}

/** 危险语句确认后只补发这一条（hazardAck 由那一次勾选带来），其余语句照旧不发：绝不自动续跑整批。
    批次按发起那一页的 id 找回（window.__csMulti 是「当前页那一份」，中途切过页就不能再拿它当这一批）。 */
async function csMultiAck(body, sheetId) {
  const own = csSheetById(sheetId);
  const M = (window.__csMulti && window.__csMulti.sheet === sheetId) ? window.__csMulti : (own && own.multi);
  if (!M) return toast("这一批所在的那一页已经关了：这一条没有补发，也不会去动别的页", true);
  const st = M.stmts.find(s => s.body === body);
  if (!st) return;
  const r = await api("/api/db-test", Object.assign({}, body, { hazardAck: true }), null, { progress: true });
  st.r = r || { ok: false, error: "后端没回" };
  M.active = st.i; M.running = false;
  if (window.__csMulti === M) csPaintMulti();
  else { if (own) own.multi = M; csPaintSheets(); }    // 这一批不属于眼前这页：结果只留回它那一页
  const rest = M.stmts.length - st.i - 1;
  toast(r && r.ok ? `第 ${st.i + 1} 条已按确认执行；后面 ${rest} 条没发——要跑选中它们再点【▶ 执行】` : `第 ${st.i + 1} 条确认后也没执行成（后面 ${rest} 条仍未发）` + csMultiWhere(M), !(r && r.ok));
}

function csTab(i) {
  const M = window.__csMulti; if (!M) return;
  M.active = i;
  csPaintMulti();
}

/** tab 条 + 当前那条的结果。结果本体复用 csPaintResult（④ 报错定位、「这一格」面板、列注释全都照用），
    画完把 tab 条插回顶部——事务口径恒显在这里，不收进悬停。 */
function csPaintMulti() {
  const M = window.__csMulti; if (!M) return;
  const cur = csSheetCur();
  if (M.sheet !== (cur ? cur.id : null)) {   // 这批不属于眼前这一页：只把结果留在它自己那一页，不动这里的界面
    const own = csSheetById(M.sheet);
    if (own) { own.multi = M; csPaintSheets(); }
    return;
  }
  const box = $("#csResult"); if (!box) return;
  csResultPlaceholder(false);
  const st = M.stmts[M.active] || M.stmts[0];
  if (st.r) {
    csPaintResult(st.body, st.r);
  } else {
    window.__csLast = null;
    cpCellDetach();
    if (cur) cur.resEnv = M.envId ? String(M.envId) : "";   // 这一批是哪条数据源发起的，画「执行中」这一屏时也记下（归因口径不等到有结果才成立）
    box.style.display = "block";          // 「第 N 条执行中」也要看得见：这一趟的结果卡片本来藏着的
    box.className = "card";
    box.innerHTML = `<h3>多语句执行 ${M.checking ? "· 预检中" : (M.running ? "· 进行中" : "")}</h3>
      <div class="empty">${M.checking
        ? `这一批 ${M.stmts.length} 条正在问后端「哪几条要你逐字看过才放行」——只判定，一条都还没发进库`
        : `第 ${st.i + 1} 条${M.running ? "执行中…" : "还没执行（前面停下了）"}`}</div>`;
  }
  const tabs = M.stmts.map(s => {
    const mark = s.r ? (s.r.ok ? " ✓" : " ✗") : (M.running && s.i === M.active ? " …" : "");
    const on = s.i === M.active;
    return `<button class="ghost small" style="${on ? "font-weight:700;border-color:var(--ink,#333)" : ""}"
      onclick="csTab(${s.i})">第 ${s.i + 1} 条${mark}</button>`;
  }).join("");
  // 事务口径按发起那一趟记下的 M.commit，不按重绘时眼前的勾选：中途切页再回来重画，说的也得是当时真发出去的那条口径
  const commit = M.commit == null ? !!($("#csCommit") || {}).checked : !!M.commit;
  box.insertAdjacentHTML("afterbegin", `<div style="border-bottom:1px solid var(--line,#ddd);padding-bottom:8px;margin-bottom:10px">
    <div class="row" style="gap:6px;flex-wrap:wrap">${tabs}
      <span class="muted" style="font-size:12px">共 ${M.stmts.length} 条 · 点 tab 看那一条的结果 · ${
        commit ? "每条各自提交" : "每条各自回滚，库里不留痕"}</span></div></div>`);
  if (cur) { cur.multi = M; cur.last = window.__csLast; }   // 这一页攥着这批结果（含「还没结果」那一种）
}

async function csRun() {
  const e = csSelEnv();
  if (!e) return toast("先在最上面选一个数据源", true);
  if (!(e.db_url || "").trim()) return toast("这条数据源没配数据库 URL，发不进库：到「工具箱 → 数据源维护」编辑补齐", true);
  const sql = csExecText();
  if (!sql.trim()) return toast("语句框是空的（选中的部分也没有内容）", true);
  const stmts = csSplitStmts(sql);
  // 整块就是一个 PL/SQL 块时不拆（块里的分号不是分隔符）：按一条发，
  // 结尾那颗分号是这一块自己的收尾，后端按同一判据认形状后原样留着（普通语句才脱）
  if (stmts.length > 1 && !csWholeIsBlock(sql)) {
    const g = csMultiGuard(stmts);
    if (g.error) return toast(g.error, true);
    return csRunMulti(stmts);
  }
  const built = csBuildBody();
  if (built.error) return toast(built.error, true);
  await csSend(built.body, false);
}

/** hazardAck 只由确认弹屏那一次勾选带来：绝不自动重发，也绝不在没看过语句全文时替用户确认。
    sheetId＝发起时那一页（缺省就是眼前这页）：回话只归位到那一页，中途切了页绝不画到别的页上。 */
async function csSend(body, ack, sheetId) {
  const sid = sheetId == null ? csSheetId() : sheetId;
  const b = Object.assign({}, body, { hazardAck: !!ack });
  toast(ack ? "已确认，按这条语句原文执行…" : "执行中…");
  const r = await api("/api/db-test", b, null, { progress: true });
  if (!r) return;
  const sh = csSheetById(sid);
  if (!sh) { toast("发起这一页已经关掉了：这一条的结果不画到别的页上", true); return; }
  if (sh.id !== csSheetId()) {               // 等回话这段时间你切去别的页了：结果留在发起那一页，眼前的界面一字不动
    sh.last = { body: b, r };
    csPaintSheets();
    toast(r.hazard ? `「${csSheetLabel(sh)}」那一页有一条要确认危险语句：切回那一页再点【▶ 执行】才摆确认弹屏（这一条没发进库）`
      : `「${csSheetLabel(sh)}」那一页执行完了：切回那一页看结果`, !r.ok);
    return;
  }
  if (r.hazard) { csHazardModal(b, r, null, sid); return; }
  csPaintResult(b, r);
}

/* ==================== 执行计划（第八十七批，用户点单）====================
   F5 / 【📊 计划】：取选中的那一条查询（没选中＝整框），自动另开一页摆计划——原那一页的语句、结果都不动。
   只读：后端 /api/db-explain 按库型在语句前面加 EXPLAIN，不执行语句、收尾回滚；绑定值与 ▶ 同一张绑定表。
   回话按发起时那一页的 id 归位（切走了一样只画回计划页）。 */
async function csExplain() {
  const e = csSelEnv();
  if (!e) return toast("先在最上面选一个数据源", true);
  if (!(e.db_url || "").trim()) return toast("这条数据源没配数据库 URL，发不进库：到「工具箱 → 数据源维护」编辑补齐", true);
  const sql = csExecText();
  if (!sql.trim()) return toast("语句框是空的（选中的部分也没有内容）", true);
  const stmts = csSplitStmts(sql);
  if (stmts.length > 1 && !csWholeIsBlock(sql)) {
    return toast(`选中的是 ${stmts.length} 条语句：执行计划一次只看一条，只选中那一条再按 F5`, true);
  }
  // 形状先在前端卡一道（与后端同一份口径），免得为一句增删改白开一页只有报错的页签
  const kw = sql.replace(/^(\s|--[^\n]*\n?|\/\*[\s\S]*?\*\/)+/, "").toUpperCase().split(/[\s(]/)[0];
  if (!["SELECT", "WITH", "EXPLAIN"].includes(kw)) {
    return toast(`执行计划只看 SELECT／WITH 开头的查询（这一条以「${kw || "空"}」开头）`, true);
  }
  const built = csBuildBody();
  if (built.error) return toast(built.error, true);
  const src = csSheetCur();
  const body = { envId: built.body.envId, sql, values: built.body.values,
    plan: { dbType: e.db_type_eff || "", envName: e.name || "" } };
  csSheetCommit();
  const list = csSheets();
  const sh = csSheetFresh();
  sh.kind = "plan";                       // 页签上换图标、悬停说明这一页是干什么的；其余与普通页一样（语句在框里，▶ 照旧真执行）
  sh.text = sql; sh.binds = (src ? src.binds || [] : []).map(b => Object.assign({}, b));
  sh.env = String(built.body.envId); sh.envLost = ""; sh.mode = "query";
  list.push(sh);
  csSheetApply(list.length - 1);          // 自动切到这一页：数据源、语句、绑定表都灌成计划这一页的
  toast("正在向库要执行计划（只看计划，语句本身不执行）…");
  const r = await api("/api/db-explain", body);
  if (!r) return;
  if (csSheetId() !== sh.id) {            // 等回话这段时间你切去别的页了：计划只留在这一页，眼前的界面一字不动
    sh.last = { body, r };
    csPaintSheets();
    toast(`执行计划回来了：在「计划 · ${csSheetLabel(sh)}」那一页${r.ok ? "" : "（没取到：" + (r.error || "") + "）"}`, !r.ok);
    return;
  }
  csPaintResult(body, r);
}

/** 计划页结果区顶上那一行：说清这是计划不是执行结果、哪条数据源哪家库、几行计划、多久。 */
function csPlanHead(body, r) {
  const p = body.plan || {};
  return `<div class="cs-state"><b>${badge("执行计划", "green")}</b><span>只看计划，语句本身没有执行</span>
    <span>${esc(p.envName || "")}${p.dbType ? " · " + esc(p.dbType) : ""}</span>
    <span>${(r.rows || []).length} 行计划</span>${r.latencyMs != null ? `<span>${r.latencyMs}ms</span>` : ""}</div>`
    + (r.notice ? `<div class="mt" style="font-size:12px">${esc(r.notice)}</div>` : "");
}

/** 一档确认材料怎么说（keyword／full-table-dml／ddl-commit 三档）。单条弹屏与整批弹屏共用这一份：
    同一个事实两个出口各写一遍，迟早对不上（第 64 轮那条教训）。 */
function csHazardBits(h, allowCommit) {
  const isKw = h.kind === "keyword", isDdlC = h.kind === "ddl-commit";
  return {
    tag: isKw ? "命中关键字：" + (h.keywords || []).join("、")
      : isDdlC ? "DDL 语句（建表／改表／编译对象等）" : "无 WHERE 的整表 UPDATE/DELETE",
    // ddl-commit 那一档不能说「确认后仍按回滚模式执行」：DDL 会隐式提交，回滚挡不住，那句话是假的
    commitLine: isDdlC
      ? "确认后即执行：这类库的 DDL 会隐式提交、永久生效（勾不勾【提交更改】都一样，回滚挡不住）"
      : (allowCommit ? "本次勾了【提交更改】：确认后就真落库" : "本次没勾提交：确认后仍按回滚模式执行"),
    est: isDdlC
      ? `<span class="muted">DDL 是结构变更（建表／改表／编译对象），没有「影响行数」可预估——按语句全文自己判断。</span>`
      : isKw
      ? `<span class="muted">这一类是删对象／改权限级别的语句，库里给不出一行一行的行数，所以没有 COUNT 预估——按语句全文自己判断。</span>`
      : (h.estimatedRows == null
        ? `<span style="color:var(--amber)">影响行数没预估出来：${esc(h.estimateNote || "这条语句解析不出单表，不猜")}</span>`
        : `只读 COUNT 估到 <b>${h.estimatedRows}</b> 行${h.estimateSql ? `（预估用的是这条：<code>${esc(h.estimateSql)}</code>）` : ""}<div class="muted mt" style="font-size:12px">${esc(h.estimateNote || "")}</div>`)
  };
}

/** 一条要认账的语句在弹屏上摆的那一段：第几条＋语句全文＋为什么是它＋它落地的方式。 */
function csHazardEntryHtml(h, allowCommit, no) {
  const b = csHazardBits(h, allowCommit);
  return `<label class="f">${no == null ? "语句全文（确认后原样进库的就是这一条）"
    : `第 ${no} 条 · 确认后原样进库的就是这一条`}</label>
    <pre class="json" style="max-height:${no == null ? 220 : 120}px;overflow:auto;white-space:pre-wrap">${esc(h.statement || "")}</pre>
    <div class="cs-state mt"><b>${esc(b.tag)}</b><b>${esc(b.commitLine)}</b></div>
    <div class="mt">${b.est}</div>
    <div class="muted mt" style="font-size:12px">${esc(h.detail || "")}</div>`;
}

/** 危险语句确认弹屏（单条老路，一个字没动过口径）。onAck 可选：多语句批量停下时由它接手（只补发这一条，见 csMultiAck）；
    不传就走单语句老路。sheetId 一路带回给补发的那一趟：确认时你可能已经切到别的页，结果仍归发起那一页。 */
function csHazardModal(body, r, onAck, sheetId) {
  const h = Object.assign({ statement: body.sql }, r.hazard || {});
  const m = modal(`<h3>${h.kind === "ddl-commit" ? "⚠ DDL：还没执行，先把这一条看清" : "⚠ 危险语句：还没执行，先把这一条看清"}</h3>
    <div class="muted mb">${esc(r.error || "后端判定这条语句危险，没有发进库")}</div>
    ${csHazardEntryHtml(h, body.allowCommit, null)}
    <label class="mt" style="display:block"><input type="checkbox" id="csAck"> 我已逐字看过上面这条语句全文，确认按它执行</label>
    <div class="actions"><button class="ghost" onclick="this.closest('.sq-modal-mask').remove()">取消（一条都没发）</button>
      <button class="danger" id="csGo">确认执行</button></div>`);
  m.querySelector("#csGo").onclick = () => {
    if (!m.querySelector("#csAck").checked) return toast("先勾上「我已逐字看过语句全文」——不勾就不发", true);
    m.remove();
    (onAck || ((b, sid) => csSend(b, true, sid)))(body, sheetId);
  };
}

function csRepaint() { if (window.__csLast) csPaintResult(window.__csLast.body, window.__csLast.r); }

function csPaintResult(body, r) {
  const sh = csSheetCur();
  // 重画同一份（勾列头注释、拖分栏）只换 DOM，不再重复说一次「已提交」
  const repaint = !!(window.__csLast && window.__csLast.r === r);
  window.__csLast = { body, r };
  window.__csPaintGen = (window.__csPaintGen || 0) + 1;   // 异步补取（编译错误）只往最新这一次结果上贴
  csClearErrMarks();                                      // 新结果一画，上一趟标的编译报错行就作废
  if (sh) { sh.last = window.__csLast; sh.resEnv = body && body.envId ? String(body.envId) : ""; }   // 结果跟着页走：切去别的菜单时 DOM 已不在，也要留在这一页上；这一份出自哪条数据源同刻记下（归因行现读这一条）
  const box = $("#csResult"); if (!box) return;   // 回来的时候已经切去别的页面：这一份不相干了
  hideTip();   // 悬停中的列头/格子说明连着的 DOM 马上要被整份换掉——不关就是一张赶不走的浮层（与表头 tips 漏关同一类）
  csHdrCtxClose();                            // 表头右键菜单也一样：这一份结果换掉，它盯着的 th 已经不在了
  cpCellDetach();                                 // 上一份「这一格」面板停靠在结果区下沿：换结果先摘掉
  csResultPlaceholder(false);
  box.style.display = "block";
  box.className = "card " + (r.ok ? "result-ok" : "result-fail");
  if (r.ok && r.committed && !repaint) toast("这条是提交执行：已进库永久生效，不可回滚", true);
  const cols = r.columns || [], rows = r.rows || [], notes = r.columnNotes || [];
  const commitLine = `没有提交（这一条没执行成）`;   // 失败那趟别说「已回滚」：它可能根本没进过库，只有 committed 这个事实是准的
  const cerrBox = csCompileTarget(body.sql) ? `<div class="mt" data-cs-cerr></div>` : "";
  /* 第 75 轮返工（用户拍板）：成功不摆头——表格自己说话，行数/耗时/回滚口径/列注释统计/run 留痕这些文字全部不写；
     失败照旧整版归因。例外只有业务错误码橙标；提交落库那件事走 toast 说一次（结果区不再挂恒显横幅）。 */
  let h = "";
  if (r.ok) {
    const biz = bizBadge((r.bizErrors || [])[0]?.value, (r.bizErrors || []).length);
    if (biz) h += `<div class="cs-state">${biz}</div>`;
  } else {
    h += `<h3>结果 ${badge("失败", "red")}</h3>
      <div class="cs-state"><b>${commitLine}</b>
        <span>${cols.length} 列 × ${rows.length} 行${r.updateCount >= 0 ? " · 影响行数 " + r.updateCount : ""}${r.latencyMs != null ? " · " + r.latencyMs + "ms" : ""}</span>
        <span>${notes.length ? `列注释：这 ${notes.length} 列每列一条（取不到的那格写了原因）` : "列注释：这一趟没回注释"}</span>
        ${r.runId ? `<span class="muted">留痕 run #${r.runId}</span>` : ""}</div>`;
    if (r.notice) h += `<div class="mt" style="font-size:12px">${esc(r.notice)}</div>`;
    h += `<div class="mt"><b>这条没执行成：</b>${esc(r.error || "后端没回原因")}</div>` + renderDiag(r, body)
      + cerrBox;
    // 库里逐位的 IN／OUT 没读过，就不要把「方向」当成事实来猜：这一句只是把那条只读通路递到手边，不替这条报错下结论
    if (((($("#csMode") || {}).value) || "query") !== "query" && (window.__csSig || {}).state !== "ok") {
      h += `<div class="os-how mt">这一条没读过库里的参数签名（上面【📡 按库里说的读一次参数】那一趟还没成或没跑）：`
        + `绑定表那两列「方向／出参类型」此刻是你手工那份。像「参数个数或类型错误」这一类，点一下【📡】就能拿到库里逐位写的 IN／OUT。</div>`;
    }
  }
  if (body && body.plan) h += csPlanHead(body, r);
  // 执行计划只有一列正文（Oracle 的 DBMS_XPLAN、openGauss 的 QUERY PLAN）：树的缩进靠空格，按原样排进 pre 才不散架
  if (r.ok && body && body.plan && cols.length === 1) {
    h += `<pre class="cs-plan">${esc(rows.map(x => x == null ? "" : String(x[0])).join("\n"))}</pre>`;
  } else if (r.ok && cols.length) {
    h += csTbl(cols, rows, notes);
  } else if (!r.ok) {
    // 失败且没有结果集：上面失败归因已经说了事，这里不再补一行空话
  } else {
    h += `<div class="mt">${r.updateCount >= 0 ? "影响行数 " + r.updateCount : "执行成功（这条没回结果集）"}${(r.outCursors || []).length ? " · 出参游标见下方" : ""}</div>`
      + cerrBox;
  }
  const cs = r.outCursors || [];
  if (cs.length) {
    h += `<label class="f mt">出参游标 · ${cs.length} 个（每位一张表；列名来自库里回传的数据集，这一档没有列注释通路）</label>`
      + cs.map(c => `<div class="mt"><b>${esc(c.name)}（第 ${c.slot} 个 ?）· ${(c.rows || []).length} 行</b>
          ${csTbl(c.columns, c.rows, null, c.name)}</div>`).join("");
  }
  // 点格子的出口只有一份：主结果集与出参游标那几张表共用这一个面板；直测记录也归这一排（第 86 轮）
  if (r.ok) h += renderBiz(r);
  const footHasCols = r.ok && cols.length > 0;
  const footCell = r.ok && (cols.length > 0 || cs.length > 0) && (rows.length > 0 || cs.length > 0);
  if (footHasCols || footCell || r.runId) {
    h += cellPanelHtml("cs", { cell: footCell, hist: !!r.runId });
  }
  box.innerHTML = h;
  /* 「这一格」面板从卡片里搬到结果区下沿：表格再长也不用先滚到底才看得到选中的那一格。
     面板与表格仍是同一个结果，点格子的出口没变（pickCell 先找卡片、再找停靠的这一份）。 */
  const cp = box.querySelector('[data-cell-panel="cs"]');
  const rb = box.closest(".sq-resultbox");
  if (cp && rb) rb.appendChild(cp);
  fitControls(box);
  csCompileErrorsFill(body, r);
}

/* ==================== 第 66 轮：包/过程编译报错按行定位 + 拉对象源码进语句框 ====================
   「执行包头包体编译」这一路的痛点：CREATE PACKAGE BODY 编不过时，库里回的那句原话只有一处行号，
   而真错位常在别处——权威的逐条清单在数据字典 ALL_ERRORS 里（LINE/POSITION/ATTRIBUTE/TEXT）。
   后端第 58 轮的 /api/db-object-source 已经会读它（原文取空时补查），这里直接复用那一个出口：
   语句认得出「在编译谁」（CREATE [OR REPLACE] 包/过程/函数/触发器/类型、ALTER … COMPILE）就补发一次只读查询，
   逐条摆进结果区；CREATE 整块执行的再把报错行标进语句框（行号口径见下面各处说明），点击跳行。
   整表/改表那类没有「编译」一说，认不出对象名就一个字节都不发。 */

/** 这条语句在编译「谁」：返回 NAME 或 OWNER.NAME；认不出回 null——那就不向库发任何东西，绝不按猜的名字查。 */
function csCompileTarget(sql) {
  const t = csSqlStripped(String(sql || "")).toUpperCase().replace(/\s+/g, " ").trim();
  const m = /^CREATE\s+(?:OR\s+REPLACE\s+)?(PACKAGE|TYPE)\s+BODY\s+([\w$#]+)(?:\.([\w$#]+))?/
    .exec(t) || /^CREATE\s+(?:OR\s+REPLACE\s+)?(PACKAGE|PROCEDURE|FUNCTION|TRIGGER|TYPE)\s+([\w$#]+)(?:\.([\w$#]+))?/
    .exec(t) || /^ALTER\s+(?:PACKAGE|TYPE)\s+BODY\s+([\w$#]+)(?:\.([\w$#]+))?/
    .exec(t) || /^ALTER\s+(PACKAGE|PROCEDURE|FUNCTION|TRIGGER|TYPE)\s+([\w$#]+)(?:\.([\w$#]+))?/
    .exec(t);
  if (!m) return null;
  const g = m.filter(x => x !== undefined);
  const name = g[g.length - 1], owner = g.length >= 4 ? g[g.length - 2] : null;
  return owner ? owner + "." + name : name;
}

/** 语句框上的编译报错行标记：一次清干净再标，CM 换了实例（切页/回落）就当没有标过。 */
function csClearErrMarks() {
  const cm = window.__csCm, marks = window.__csErrMarks || [];
  if (cm && marks.length) {
    const wrap = cm.getWrapperElement ? cm.getWrapperElement() : null;
    if (wrap && wrap.isConnected) marks.forEach(ln => { try { cm.removeLineClass(ln, "background", "pf-cerr"); } catch (e) {} });
  }
  window.__csErrMarks = [];
}

function csMarkErrLines(errs) {
  csClearErrMarks();
  const cm = window.__csCm;
  if (!cm) return 0;
  const max = cm.lineCount();
  let n = 0;
  (errs || []).forEach(e => {
    const ln = Number(e && e.line) || 0;
    if (ln < 1 || ln > max) return;
    cm.addLineClass(ln - 1, "background", "pf-cerr");
    window.__csErrMarks.push(ln - 1);
    n++;
  });
  return n;
}

function csErrJump(line) {
  const cm = window.__csCm;
  if (!cm) return toast("语句框现在是纯文本回落框（编辑器没挂上）：跳行用不了，报错行号都在上面表里", true);
  const ln = Math.min(Math.max(1, Number(line) || 1), cm.lineCount());
  cm.setCursor({ line: ln - 1, ch: 0 });
  cm.focus();
  cm.scrollIntoView({ line: ln - 1, ch: 0 }, 120);
}

/** 结果画完后的异步补取：只认「这条语句在编译谁」，取回来贴进 data-cs-cerr 槽；取过一次就记在 r 上，重画不再问库。 */
async function csCompileErrorsFill(body, r) {
  const slot = () => { const b = $("#csResult"); return b ? b.querySelector("[data-cs-cerr]") : null; };
  if (!slot()) return;
  if (r.__csCompile) { csCompileErrorsPaint(r, body); return; }
  r.__csCompile = { state: "loading" };
  csCompileErrorsPaint(r, body);
  const gen = window.__csPaintGen;
  let cr = null;
  try {
    cr = await api("/api/db-object-source", { envId: body.envId, path: csCompileTarget(body.sql), sql: body.sql, wantErrors: true });
  } catch (e) { cr = null; }
  if (gen !== window.__csPaintGen) return;   // 期间又执行了别的：这一趟的回话不往屏上贴（结果仍记在 r 上）
  r.__csCompile = { state: "done", r: cr };
  if (slot()) csCompileErrorsPaint(r, body);
}

function csCompileErrorsPaint(r, body) {
  const slot = (() => { const b = $("#csResult"); return b ? b.querySelector("[data-cs-cerr]") : null; })();
  if (!slot) return;
  const st = r.__csCompile || {};
  if (st.state === "loading") {
    slot.innerHTML = `<div class="empty">正在向库里取编译错误（ALL_ERRORS，只读查询，不重跑任何东西）…</div>`;
    return;
  }
  const cr = st.r;
  if (!cr || !cr.ok) {
    slot.innerHTML = `<div class="os-how">编译错误没取到：${esc((cr && cr.error) || "接口没回来（后端不通或超时）")}`
      + `——报错原因还是以上面那条原话为准。</div>`;
    return;
  }
  const errs = cr.compileErrors || [];
  const isBlock = csWholeIsBlock(body.sql);
  const whole = isBlock && csSqlGet().trim() === String(body.sql || "").trim();
  if (!errs.length) {
    slot.innerHTML = r.ok
      ? `<div class="os-how">字典里这个对象（${esc(cr.name || "")}）没有编译错误（0 条）${cr.compileErrorsNote ? "——" + esc(cr.compileErrorsNote) : ""}</div>`
      : `<div class="os-how">字典里没查到「${esc(cr.name || "")}」的编译错误${cr.compileErrorsNote ? "（" + esc(cr.compileErrorsNote) + "）" : ""}`
        + `——报错原因还是以上面那条原话为准。</div>`;
    return;
  }
  // 行号两说：CREATE 整块执行时 ALL_ERRORS 的 LINE 就按这条语句数，标进语句框才对得上；
  // ALTER … COMPILE 的行号按库里存的原文数，跟眼前这条 ALTER 对不上——给指路，不硬标。
  const markNote = r.ok && !whole
    ? `这次跑的是选中段或框里还有别的内容：行号按这条语句自己数的，没往语句框上标。`
    : "";
  let marked = 0;
  if (r.ok && isBlock && whole) marked = csMarkErrLines(errs);
  slot.innerHTML = `<label class="f">${r.ok
    ? `⚠ 语句执行完了，但库里这个对象（${esc((cr.owner ? cr.owner + "." : "") + cr.name)}）有 ${errs.length} 条编译错误（ALL_ERRORS）——它现在是失效状态，调用会报错`
    : `这个对象（${esc((cr.owner ? cr.owner + "." : "") + cr.name)}）在字典里有 ${errs.length} 条编译错误（ALL_ERRORS）`}</label>
    <div class="tbl-scroll"><table><tr><th style="width:64px">行</th><th style="width:64px">列</th>
      <th style="width:120px">属性</th><th>消息</th>${r.ok && isBlock ? "<th style=\"width:88px\"></th>" : ""}</tr>
    ${errs.map(e => `<tr><td>${e.line}</td><td>${e.position}</td><td>${esc(e.attribute || "")}</td>
      <td class="wrap">${esc(e.text || "")}</td>${r.ok && isBlock ? `<td><button class="ghost small" onclick="csErrJump(${Number(e.line) || 0})">→ 第 ${Number(e.line) || 0} 行</button></td>` : ""}</tr>`).join("")}</table></div>
    <div class="os-how mt">${r.ok && isBlock
      ? (whole ? `报错行已标进上面的语句框（${marked} 行标上了${marked < errs.length ? "，其余行号超出语句范围没标" : ""}），点「→ 第 N 行」直接跳。`
        : `行号按这条语句自己数的；${markNote}把这条语句整框执行一次就能标进框里。`)
      : `这些行号按库里存的原文数，不是上面这条 ALTER 的——要对着行号看原文，点【📖 看这个对象的源码】按这个对象名查。`}</div>
    ${cr.compileErrorsNote ? `<div class="os-how mt">${esc(cr.compileErrorsNote)}</div>` : ""}`;
  if (marked && window.__csCm) csErrJump(errs[0].line);
}

/* ---------- 拉对象源码进语句框（改完再执行编译回去） ---------- */

/** 库里 ALL_SOURCE 的原文常从对象声明起头（Oracle／达梦都会：PROCEDURE／FUNCTION／PACKAGE［ BODY］／
    TRIGGER／TYPE［ BODY］），本身缺 CREATE OR REPLACE——按分号一拆就是几百段，执行必被 PL/SQL 块那道闸拦下。
    凡是「拉源码 → 改 → ▶ 编译回去」的入口（工具条 ⤓ 与对象浏览双击）都先过这一处补全；已有 CREATE 起头的不动。 */
function csSourceForCompile(text) {
  const t = String(text == null ? "" : text);
  const w = csSqlWords(t);
  if (!w.length || w[0] === "CREATE") return t;
  // 「PACKAGE BODY」「TYPE BODY」按两个词一起认，别把包体认成包头
  const head = (w[0] === "PACKAGE" || w[0] === "TYPE") && w[1] === "BODY" ? w[0] + " BODY" : w[0];
  if (!["PROCEDURE", "FUNCTION", "PACKAGE", "PACKAGE BODY", "TRIGGER", "TYPE", "TYPE BODY"].includes(head)) return t;
  return "CREATE OR REPLACE " + t;
}

async function csPullSourceIntoEditor(text, label) {
  // 达梦的 ALL_SOURCE 常回不带 CREATE 前缀的源头（PROCEDURE 名（…）直接起头）：
  // 不补前缀，拉进来的东西按分号一拆就是 185 段、执行必被 PL/SQL 拦截——补上才能「拉完就能编译」。
  text = csSourceForCompile(text);
  const cur = csSqlGet();
  if (cur.trim() && cur !== text && !await csConfirm(`语句框里已经有内容（${cur.length} 字）：拉「${label}」的源码会整份顶掉它，确认没有要存的东西？`,
    { title: "覆盖语句框", yesText: "覆盖", danger: true })) {
    toast("没有动语句框");
    return false;
  }
  csSqlSet(text);
  toast(`已把「${label}」的 ${text.length} 字源码灌进本页语句框：改完【▶ 执行】编译回去（这类 DDL 会隐式提交，执行时会先摆确认弹屏）`);
  return true;
}

/** ⑥ 拉对象源码进当前编辑页：对象名由后端从语句里认（{call …} / CALL … / EXEC …），认不出就照实回一句。
    （工具栏那一格对象名输入与旁边那颗 ⤓ 已按用户要求撤掉，入口只剩对象浏览里双击／右键。） */
async function csPullSource() {
  const env = csSelEnv();
  if (!env || !env.id) return toast("先在最上面选一个数据源：源码要到库里取，没连谁什么都拉不了", true);
  const path = "";
  toast("取源码中…（库里只跑一条写死的只读 SELECT）");
  const r = await api("/api/db-object-source", { envId: env.id, path, sql: csSqlGet() }, null, { progress: true });
  if (!r) return;
  if (!r.ok) return toast(r.error || "源码没取到", true);
  const ls = r.lines || [];
  if (!ls.length) return toast(r.missing || "库里没读到这个对象的源码原文（名字或类型对不上）", true);
  await csPullSourceIntoEditor(ls.map(l => l.text || "").join("\n"), (r.owner ? r.owner + "." : "") + (r.name || path));
}

/* ---------- 第 76 轮：对象浏览（按类型看库里业务对象；点开取源码／看结构） ---------- */
/** 限定名的引号按库型走：MySQL 系反引号，其余双引号。只用于插进编辑框；取源码／看结构仍传不带引号的名字。 */
function csBrowseQuote(dbType, owner, name) {
  const q = /mysql|tidb|gauss-mysql/i.test(dbType || "") ? "`" : "\"";
  return (owner ? q + owner + q + "." : "") + q + name + q;
}

/** 执行语句里的名字：全大写且只含普通字符的不加引号（Oracle／达梦按未加引号名认，写出来也最好读）；
 *  其余（建对象时带过引号的小写名、带特殊字符的名）逐段加双引号，原样送进库。 */
function csExecSqlName(s) {
  const t = String(s == null ? "" : s);
  return /^[A-Z][A-Z0-9_$#]*$/.test(t) ? t : '"' + t.replace(/"/g, '""') + '"';
}

/** 包声明扫出来的子程序名是「源码原文」，不是库里存的形态：源码里未加引号的普通标识符
 *  在 Oracle／达梦里一律按大小写不敏感解析（fn_rs＝FN_RS＝"FN_RS"），所以这里不能照搬
 *  csExecSqlName（那份是给「数据字典原样回的名」用的——字典回小写＝建对象时真带过引号，
 *  必须加引号；源码扫出来小写多半只是没写大写，加引号反而会认不到：实测达梦报「无效的方法名」）。
 *  规矩：普通标识符原样不加引号，让库按大小写不敏感去解析；只有带特殊字符／真带过引号的名才加引号。 */
function csSrcNameSql(s) {
  const t = String(s == null ? "" : s);
  return /^[A-Za-z][A-Za-z0-9_$#]*$/.test(t) ? t : '"' + t.replace(/"/g, '""') + '"';
}

/** csSrcNameSql 的三段版（属主.包名.子程序），引号字符跟库型走（MySQL 系反引号）。 */
function csSrcNameParts(dbType, parts) {
  const q = /mysql|tidb|gauss-mysql/i.test(dbType || "") ? "`" : "\"";
  return (parts || []).filter(Boolean).map(x => {
    const t = String(x == null ? "" : x);
    return /^[A-Za-z][A-Za-z0-9_$#]*$/.test(t) ? t : q + t.replace(/"/g, '""') + q;
  }).join(".");
}

/**
 * 对象浏览弹屏：类别由后端按库类型给（哪几档有、哪几档这一家没有），点开一档才向库里问一次。
 * 只列这个账号在数据字典里看得见的业务对象（系统账号的由后端同一颗谓词剔除）；
 * 点有源码的对象＝整份原文灌进语句框，表／视图＝看结构，↩＝只把限定名插到光标处。
 */
function csBrowseOpen(opts) {
  // 第 79 轮：同一份对象浏览有两种摆法——
  //   · 工具栏按钮：弹屏（原样，双击＝灌进本页语句框）；
  //   · 左侧数据源卡片：停靠在这一张卡片下面（不遮编辑框），双击＝在新页打开源码。
  // 树、预览、执行、看结构、包内子程序、右键菜单全部共用下面的同一套实现。
  const dock = !!(opts && opts.dockEl);
  let env0 = null;
  if (dock && opts.envId != null && String(opts.envId) !== "") {
    env0 = csEnvs().find(e => String(e.id) === String(opts.envId)) || null;
    if (!env0) return;                    // 这张卡片对应的数据源已经不在了：不画
  }
  env0 = env0 || csSelEnv();
  if (!env0 || !env0.id) return toast("先在最上面选一个数据源：对象浏览要到库里读数据字典，没连谁什么都看不了", true);
  const envOpts = csEnvs().filter(e => (e.db_url || "").trim()).map(e =>
    `<option value="${e.id}" ${String(e.id) === String(env0.id) ? "selected" : ""}>${esc(e.name)}（${esc(e.db_type_eff || "库类型未识别")}）</option>`).join("");
  let m;
  if (dock) {
    m = document.createElement("div");
    m.className = "sq-modal sq-modal-dock";
    m.innerHTML = `<div class="sq-dock-bar">
        <span class="cs-qwrap"><input data-b="q" placeholder="按名字过滤" spellcheck="false" autocomplete="off"><button type="button" class="cs-qx" data-b="qclear" title="清空过滤词：树的展开状态回到你手点的那一份">✕</button></span>
        <button class="ghost small" data-b="refresh" data-tip="把已展开的类别逐档回库重取（清掉后端那 10 分钟缓存）">⟳ 重取</button>
        <button class="ghost small" data-b="collapse">收起</button>
      </div>
      <div class="sq-browse" data-b="tree"><div class="empty">正在问后端有哪些类别…</div></div>
      <div class="cs-browse-note" data-b="state"></div>`;
    // 停靠态没有「关掉」这一步：收起／换数据源由卡片头管；树里的 action 照原来的 m.remove() 写，
    // 这里把它置空，免得「执行／看结构／插名字」顺手把整棵树从侧栏摘掉。
    m.remove = () => {};
    opts.dockEl.appendChild(m);
  } else {
    m = modal(`<h3>🗂 对象浏览（只读数据字典：按类型看这个账号看得见的业务对象）</h3>
      <div class="cs-state" style="margin-top:0">
        <label class="f" style="margin:0">数据源</label>
        <select data-b="env" style="width:auto;min-width:240px;max-width:420px;margin:0">${envOpts}</select>
        <span class="muted" data-b="rule"></span></div>
      <div class="row mt" style="gap:8px;align-items:center;flex-wrap:wrap">
        <span class="cs-qwrap" style="flex:1;min-width:220px"><input data-b="q" placeholder="按名字过滤（没展开的类别也会一起取来查）" spellcheck="false" autocomplete="off"><button type="button" class="cs-qx" data-b="qclear" title="清空过滤词：树的展开状态回到你手点的那一份">✕</button></span>
        <button class="ghost small" data-b="refresh" data-tip="把眼前已展开的类别逐档回库重取（清掉后端那 10 分钟缓存）">⟳ 重取这一份</button>
        <button class="ghost small" data-b="collapse">全部收起</button>
      </div>
      <div class="sq-browse" data-b="tree"><div class="empty">正在问后端有哪些类别…</div></div>
      <div class="cs-browse-note" data-b="state"></div>`, "wide");
  }
  const q = k => m.querySelector(`[data-b="${k}"]`);
  /** 双击那一行到底做什么：停靠态新开一页装源码，弹屏态灌进本页语句框（与各自原来的习惯一致）。 */
  const openWord = dock ? "在新页打开源码" : "取源码原文灌进语句框";
  const S = { envId: Number(env0.id), envName: env0.name, dbType: env0.db_type_eff || "",
    kinds: [], data: {}, openCat: new Set(), openOwn: new Set(), limit: {}, filter: "",
    fManual: new Set(),  // 过滤中自己收起的类别：命中也不自动摊开，直到过滤词变了／被清空
    sel: "",      // 单击只选中：这里记「选中的是哪一行」（cat:类别 / own:类别|属主 / it:类别|属主|名字），供重绘后照旧高亮
    members: {}, openPkg: new Set(),
    pkgHits: { q: "", loading: false, list: [], error: "", note: "", truncated: false } };   // 过滤时补搜「包体／包头里的过程名」
  /** 选中键解析：单击某一行时把「这一行 + 上层节点（类别／属主／包）」都标深色，让人一眼看出点在哪。 */
  const selInfo = () => {
    const m = /^(cat|own|it|sub|hit):(.*)$/.exec(String(S.sel || ""));
    if (!m) return null;
    const p = m[2].split("|");
    return { type: m[1], parts: p, kind: m[1] === "hit" ? "__PKGHITS__" : (p[0] || "") };
  };
  const isCatSel = k => { const t = selInfo(); return !!(t && t.type === "cat" && t.kind === k.key); };
  const isCatPath = k => { const t = selInfo(); return !!(t && t.type !== "cat" && t.kind === k.key); };
  const isOwnSel = (k, o) => { const t = selInfo(); return !!(t && t.type === "own" && t.kind === k.key && t.parts[1] === o); };
  const isOwnPath = (k, o) => {
    const t = selInfo();
    if (!t || t.kind !== k.key) return false;
    return (t.type === "own" || t.type === "it" || t.type === "sub") && t.parts[1] === o;
  };
  const itSelCls = (k, it) => {
    const t = selInfo();
    if (!t) return "";
    const o = it.owner || "";
    if (t.type === "it" && t.kind === k.key && t.parts[1] === o && t.parts[2] === it.name) return " sel";
    // 点包里的子程序时，外层的包这一行也算「上层节点」跟着变深
    if (t.type === "sub" && t.kind === k.key && t.parts[1] === o && t.parts[2] === it.name) return " sel-path";
    return "";
  };

  const setState = html => { const el = q("state"); if (el) el.innerHTML = html; };
  const say = (msg, err) => setState(msg ? `<span class="${err ? "sq-err" : "muted"}">${esc(msg)}</span>` : "");
  const qualify = it => (it.owner ? it.owner + "." : "") + it.name;
  const kindOf = key => S.kinds.find(x => x.key === key) || null;

  /** 包行右侧那颗 ▸：展开的是声明里能公开调用的过程／函数（包体里没进声明的私有子程序从包外调不到，不列）。 */
  const pkgKey = (k, it) => k.key + "|" + (it.owner || "") + "|" + it.name;

  /** 子程序行上的三段路径（属主／包名／子程序名）：执行与插名字共用这一份摘取。 */
  const memMetaOf = el => ({ owner: el.dataset.mOwner || "", pkg: el.dataset.mPkg || "",
    name: el.dataset.mName || "", kind: el.dataset.mKind || "" });

  /** 展开后的子程序清单：加载中／没读到／空的三种状态都恒显一句，不把「没读到」画成「没有」。 */
  const memberRows = (k, it) => {
    const key = pkgKey(k, it);
    const st = S.members[key];
    if (!st) return "";
    let inner;
    if (st.loading) inner = `<div class="cs-brow-loading">正在读包声明里有哪些过程／函数…</div>`;
    else if (st.error) inner = `<div class="cs-brow-err">${esc(st.error)}</div>`;
    else if (!(st.list || []).length) inner = `<div class="cs-brow-loading">${esc(st.sourceLabel || "包声明里没扫到 PROCEDURE／FUNCTION 声明")}</div>`;
    else {
      inner = st.list.map(x => {
        const subKey = "sub:" + k.key + "|" + (it.owner || "") + "|" + it.name + "|" + x.name;
        return `<div class="cs-brow-sub${S.sel === subKey ? " sel" : ""}" data-m-cat="${esc(k.key)}" data-m-owner="${esc(it.owner || "")}" data-m-pkg="${esc(it.name)}"
          data-m-name="${esc(x.name)}" data-m-kind="${esc(x.kind || "")}"
          title="${esc(`${x.name}（${x.kind === "FUNCTION" ? "函数" : "过程"}）：单击选中；双击＝执行（自动拼空参数）；▶＝执行；🐞＝调试；右键＝菜单${x.overloads > 1 ? "；同名重载 " + x.overloads + " 份" : ""}`)}">
          <span class="sq-badge ${x.kind === "FUNCTION" ? "sq-b-amber" : "sq-b-gray"}">${x.kind === "FUNCTION" ? "函数" : "过程"}</span>
          <span class="cs-nm">${esc(x.name)}</span>
          ${x.overloads > 1 ? `<span class="sq-badge sq-b-gray" title="包声明里同名声明了 ${x.overloads} 份；执行时按参数签名读回来的那一份为准">重载 ${x.overloads}</span>` : ""}
          <span class="cs-acts">
            <button class="ghost small" data-b-act="exec" title="执行…（自动拼空参数，填完后可预览最终语句再执行）">▶</button>
            <button class="ghost small" data-b-act="dbg" title="调试…（进入调试面板可单步／断点；自动拼空参数）">🐞</button>
            <button class="ghost small" data-b-act="ins" title="只把限定名（属主.包名.子程序）插到光标处">↩</button>
          </span></div>`;
      }).join("");
      if (st.sourceLabel) inner += `<div class="cs-mem-note">${esc(st.sourceLabel)}</div>`;
      if (st.note) inner += `<div class="cs-mem-note sq-err">${esc(st.note)}</div>`;
    }
    return `<div class="cs-brow-mems" data-mbox="${esc(key)}">${inner}</div>`;
  };

  const itemRow = (k, it) => {
    const execCapable = k.key === "PROCEDURE" || k.key === "FUNCTION";
    const canPrev = k.source || k.key === "JOB";
    const isPkg = k.key === "PACKAGE" || k.key === "PACKAGE_BODY";
    const open = isPkg && S.openPkg.has(pkgKey(k, it));
    // 库里说 INVALID＝这一份没编译通过（Oracle／达梦 ALL_OBJECTS.STATUS）：名字底色标红（第 81 轮起不再画 ✕，
    // 原来的 ✕ 位换成「⟳ 重新编译」按钮）。没有 status 这个键＝这家库没这一列或这一类没有编译状态，
    // 不标，也不把「没有」当成「有效」。
    const invalid = String(it.status || "").toUpperCase() === "INVALID";
    const canCompile = invalid && (k.key === "PROCEDURE" || k.key === "FUNCTION"
      || k.key === "PACKAGE" || k.key === "PACKAGE_BODY");
    const selKey = "it:" + k.key + "|" + (it.owner || "") + "|" + it.name;
    const tip = k.key === "JOB"
      ? `JOB ${it.owner ? it.owner + "." : ""}${it.name}：双击名字＝把 ALL_JOBS.WHAT 里那段定义${dock ? "在新页打开" : "发进语句框"}${it.broken ? "（库里标了 BROKEN）" : ""}；👁＝先只看不改`
      : isPkg
      ? `双击名字＝${openWord}；点 ▸／▾＝展开／收起这个包里的过程与函数（从包声明扫出来）；右键＝菜单`
      : execCapable
      ? `双击名字＝${openWord}（只读数据字典，不重跑过程）；▶＝执行…（自动拼空参数）；右键＝菜单；👁＝先预览`
      : k.source ? `双击名字＝${openWord}（只读数据字典，不重跑过程）；👁＝先预览`
      : k.shape ? "双击名字＝读这张表的结构；右键＝菜单"
      : "双击名字＝把限定名插到光标处；右键＝菜单";
    const rowSel = selKey === S.sel ? " sel" : itSelCls(k, it);
    return `<div class="cs-brow-it${rowSel}" data-b-kind="${k.key}" data-b-owner="${esc(it.owner || "")}" data-b-name="${esc(it.name)}" title="${esc(invalid ? tip + (tip ? "；" : "") + "库里这一份标 INVALID：编译没通过（名字红底；点 ⟳ 让库里重新编译，通过后这一行自动刷新、底色恢复；对象树缓存 10 分钟，也可以点【⟳ 重取这一份】或重新双击类别再看）" : tip)}">
      ${isPkg ? `<span class="cs-pkg-caret" data-b-pkg-toggle="1">${open ? "▾" : "▸"}</span>` : ""}
      <span class="cs-nm"><span class="cs-nm-t${invalid ? " bad" : ""}">${esc(it.name)}</span></span>
      ${canCompile ? `<button class="ghost small" data-b-act="recompile" title="重新编译「${esc(qualify(it))}」：向库里发 ALTER ${esc(k.key === "PACKAGE_BODY" ? "PACKAGE" : k.key)} … COMPILE${k.key === "PACKAGE_BODY" ? " BODY" : ""}，再按 ALL_OBJECTS.STATUS 看结果——编译通过这一行立即刷新、名字底色恢复；没通过仍是红底">⟳</button>` : ""}
      ${it.broken ? `<span class="sq-badge sq-b-red">BROKEN</span>` : ""}
      <span class="cs-acts">
        <button class="ghost small" data-b-act="ins" title="只把限定名插到光标处（不取源码）">↩</button>
        ${execCapable ? `<button class="ghost small" data-b-act="exec" title="执行…（自动拼空参数，填完后可预览最终语句再执行）">▶</button>` : ""}
        ${execCapable ? `<button class="ghost small" data-b-act="dbg" title="调试…（进入调试面板可单步／断点；自动拼空参数）">🐞</button>` : ""}
        ${canPrev ? `<button class="ghost small" data-b-act="preview" title="预览源码（只读，不灌进语句框；关掉回到这棵树）">👁</button>` : ""}
        ${k.shape ? `<button class="ghost small" data-b-act="shape" title="看结构">🪜</button>` : ""}
      </span></div>${open ? memberRows(k, it) : ""}`;
  };

  const ownerRows = (k, items) => {
    const f = S.filter.trim().toLowerCase();
    const groups = new Map();
    items.forEach(it => {
      const o = it.owner || "";
      if (!groups.has(o)) groups.set(o, []);
      groups.get(o).push(it);
    });
    const keys = Array.from(groups.keys()).sort((a, b) => {
      const ao = groups.get(a).some(x => x.own), bo = groups.get(b).some(x => x.own);
      if (ao !== bo) return ao ? -1 : 1;
      return a.localeCompare(b, "zh");
    }).filter(o => !f || groups.get(o).some(it => String(it.name).toLowerCase().includes(f)));
    if (!keys.length) return `<div class="cs-brow-loading">没有名字含「${esc(S.filter)}」的对象</div>`;
    return keys.map(o => {
      const all = groups.get(o);
      const ok = k.key + "|" + o;
      const open = S.openOwn.has(ok) || !!f;      // 过滤时命中的属主一律摊开：否则名字在收着的那一组里，输入了也看不见
      const own = all.some(x => x.own);
      const matched = f ? all.filter(it => String(it.name).toLowerCase().includes(f)) : all;
      const lim = f ? 500 : (S.limit[ok] || 200);
      const shown = matched.slice(0, lim);
      const more = matched.length > shown.length
        ? `<div class="cs-brow-more" data-b-kind="${k.key}" data-b-owner="${esc(o)}">还有 ${matched.length - shown.length} 个没摆出来（点这里再显示 ${Math.min(200, matched.length - shown.length)} 个）</div>` : "";
      return `<div class="cs-brow-own${isOwnSel(k, o) ? " sel" : (isOwnPath(k, o) ? " sel-path" : "")}" data-b-kind="${k.key}" data-b-owner="${esc(o)}"
          title="双击${open ? "收起" : "展开"}这一组（单击只选中，不加载）">
          <span class="cs-caret">${open ? "▾" : "▸"}</span><span>${esc(o || "（无属主）")}</span>
          <span class="cs-cnt">${f ? matched.length + " 条匹配" : all.length}</span>${own ? `<span class="sq-badge sq-b-green">本账号</span>` : ""}</div>
        ${open ? shown.map(it => itemRow(k, it)).join("") + more : ""}`;
    }).join("");
  };

  const paint = () => {
    const tree = q("tree");
    if (!S.kinds.length) { tree.innerHTML = `<div class="empty">后端没回类别清单</div>`; return; }
    const f = S.filter.trim().toLowerCase();
    const sm = sqScrollSave(tree);   // 重画 innerHTML 会把每个类别小窗的 scrollTop 归零：先存后放
    // 包内子程序命中（过滤时补搜「包体／包头里的过程名」）：排在各类别之后，独立一档
    const ph = S.pkgHits || {};
    const wantF = S.filter.trim();
    let pkgHtml = "";
    if (f && ph.q === wantF) {
      let inner;
      if (ph.loading) inner = `<div class="cs-brow-loading">正在包里找名字含「${esc(wantF)}」的过程／函数…</div>`;
      else if (ph.error) inner = `<div class="cs-brow-err">${esc(ph.error)}</div>`;
      else if (!(ph.list || []).length) inner = `<div class="cs-brow-loading">${esc(ph.note || "包里没有名字含这个词的过程／函数")}</div>`;
      else {
        inner = ph.list.map(x => {
          const hKey = "hit:" + (x.owner || "") + "|" + (x.pkg || "") + "|" + (x.name || "");
          return `<div class="cs-brow-sub${S.sel === hKey ? " sel" : ""}" data-hit-pkg="1" data-m-owner="${esc(x.owner || "")}" data-m-pkg="${esc(x.pkg || "")}"
            data-m-name="${esc(x.name || "")}" data-m-kind="SUB"
            title="${esc(`${x.name}（包 ${x.owner || ""}.${x.pkg || ""} 里的子程序）：双击＝在新页打开这个包的包体并定位到它；单击只选中`)}">
            <span class="sq-badge sq-b-gray">子程序</span>
            <span class="cs-nm">${esc(x.name || "")}</span>
            <span class="cs-pkg-hit-src" title="${esc((x.owner ? x.owner + "." : "") + (x.pkg || ""))}">${esc((x.owner ? x.owner + "." : "") + (x.pkg || ""))}</span>
          </div>`;
        }).join("");
        if (ph.truncated) inner += `<div class="cs-mem-note">命中的包内子程序太多，只列了前 ${(ph.list || []).length} 条：再加几个字收窄</div>`;
        if (ph.sourceLabel) inner += `<div class="cs-mem-note">${esc(ph.sourceLabel)}</div>`;
        if (ph.note) inner += `<div class="cs-mem-note">${esc(ph.note)}</div>`;
      }
      const phSel = (() => {
        const t = selInfo();
        if (!t) return "";
        if (t.type === "cat" && t.kind === "__PKGHITS__") return " sel";
        if (t.type === "hit") return " sel-path";
        return "";
      })();
      pkgHtml = `<div class="cs-brow-cat open${phSel}" data-b-cat="__PKGHITS__" title="包体／包头里的过程与函数：按名字在所有包里搜出来的（只读数据字典）">
          <span class="cs-caret">▾</span><span><b>包内子程序</b></span>
          <span class="cs-cnt">${ph.loading ? "正在搜…" : ((ph.list || []).length ? `${(ph.list || []).length} 条匹配` : "0 条")}</span></div>`
        + `<div class="cs-brow-body" data-b-body="__PKGHITS__">${inner}</div>`;
    }
    tree.innerHTML = S.kinds.map(k => {
      const d = S.data[k.key];
      const items = (d && !d.loading && !d.error && !d.na) ? (d.items || []) : null;
      // 第 92 轮：过滤不再是「只翻已经摊开的那一档」——还没展开的类别也一并取回来（过滤词一落就补取），
      // 命中就自动摊开；这一档搜不到就收着，不把几千行无关的名字铺满整棵树。
      // 用户自己点开的仍然算数（搜索时想翻一下没有被命中词收窄的那一档，双击照旧能开／收）。
      const hitN = f && items ? items.filter(it => String(it.name).toLowerCase().includes(f)).length : 0;
      const auto = !!f && hitN > 0 && !S.fManual.has(k.key);
      const open = S.openCat.has(k.key) || auto;
      if (k.na) {
        return `<div class="cs-brow-cat na"><span class="cs-caret">·</span>
          <span><b>${esc(k.label)}</b> <span class="cs-brow-na">${esc(k.na)}</span></span></div>`;
      }
      let head = `<span class="cs-caret">${open ? "▾" : "▸"}</span><span><b>${esc(k.label)}</b></span>`;
      if (d && d.loading) head += `<span class="cs-cnt">正在取…</span>`;
      else if (d && d.error) head += `<span class="cs-cnt sq-err">没取到</span>`;
      else if (d) head += `<span class="cs-cnt">${f ? `${hitN} 条匹配（共 ${(d.items || []).length} 个）` : `${(d.items || []).length} 个`}${d.truncated ? "（上限截断）" : ""}</span>`;
      // 「有源码／可看结构／N 个未编译通过」这些是说明，不占类别行的位置：全部收进这一行的悬停说明（第 81 轮）。
      const headTips = [];
      if (k.source) headTips.push("这一档带源码：点名字／右键预览可取源码进语句框");
      if (k.shape) headTips.push("这一档可看结构：双击名字或点 🪜 看结构");
      const badN = (d && !d.loading && !d.error)
        ? (d.items || []).filter(x => String(x.status || "").toUpperCase() === "INVALID").length : 0;
      if (badN) headTips.push(`已列出的 ${(d.items || []).length} 个里有 ${badN} 个在库里标 INVALID：编译没通过（只读 STATUS 列，不是猜的${d.truncated ? "；这一档到上限停下了，没列出来的没算" : ""}）`);
      let body = "";
      if (open) {
        if (!d) body = `<div class="cs-brow-loading">点开这一档才向库里问一次（只读字典）</div>`;
        else if (d.loading) body = `<div class="cs-brow-loading">正在向库里取「${esc(k.label)}」…</div>`;
        else if (d.error) body = `<div class="cs-brow-err">${esc(d.error)}</div>`;
        else if (d.na) body = `<div class="cs-brow-loading">${esc(d.na)}</div>`;
        // 这一档的名字在自己的小窗里滚：展开「表」不会把下面「过程／函数／包体」挤出眼前
        else body = `<div class="cs-brow-body" data-b-body="${esc(k.key)}">${ownerRows(k, d.items || [])}</div>`;
      }
      return `<div class="cs-brow-cat ${open ? "open" : ""}${isCatSel(k) ? " sel" : (isCatPath(k) ? " sel-path" : "")}" data-b-cat="${k.key}"
        title="双击${open ? "收起" : "展开并加载"}「${esc(k.label)}」（单击只选中，不向库里问）${headTips.length ? "；" + esc(headTips.join("；")) : ""}">${head}</div>${body}`;
    }).join("") + pkgHtml;
    sqScrollRestore(tree, sm);
  };

  const loadKind = async (key, force, quiet) => {
    const envId = S.envId;
    if (dock && !quiet) say("");  // 换一档就是换一件事：上一档留下的进度／原话不再挂着（第 82 轮）
    // quiet＝过滤时自动补取的那一批：不逐档改写状态行，最后统一报一句「查了哪些类别、命中几条」
    S.data[key] = { loading: true, items: [], error: "" };
    paint();
    let r;
    try {
      r = await api(`/api/db-metadata/catalog?envId=${encodeURIComponent(envId)}&kind=${encodeURIComponent(key)}${force ? "&refresh=1" : ""}`);
    } catch (e) { r = { ok: false, error: "接口不通（/api/db-metadata/catalog）：" + ((e && e.message) || e) }; }
    if (!m.isConnected || S.envId !== envId) return;      // 期间换了数据源或关了弹屏：这一份回话已经不相干
    const k = kindOf(key) || { key, label: key, source: false, shape: false };
    const got = r || { ok: false, error: "请求没回来（后端不通或超时）" };
    if (!got.ok) {
      S.data[key] = { loading: false, items: [], error: got.error || "后端没回 ok" };
    } else if (got.na) {
      S.data[key] = { loading: false, items: [], na: got.na };
    } else {
      S.data[key] = { loading: false, items: got.objects || [], truncated: !!got.truncated };
      // 本账号那一组默认展开（DBeaver 那样的习惯：先看自己的对象）；别人的收着，点一下再开
      new Set((got.objects || []).filter(x => x.own).map(x => (x.owner || ""))).forEach(o => S.openOwn.add(key + "|" + o));
      const bits = [];
      // 剔除口径恒显在上面那一行（换环境／换类别都照读），这里只补这一趟的例外情况，不重复同一句话
      if (got.sysRule && !dock) q("rule").textContent = got.sysRule;
      if (!dock && !quiet) {
        if (got.truncated) bits.push(`这一档到上限 ${got.count} 条就停下了（后端防呆阀）：更靠后的名字没摆出来`);
        if (got.source === "cache") bits.push("这一份来自 10 分钟缓存");
        setState(`<span class="muted">${esc(bits.join("；") || "已向库里取回")}</span>`);
      }
    }
    if (!dock && !quiet && S.data[key].truncated && !S.data[key].error) {
      setState(`<span class="muted">「${esc(k.label)}」到上限就停下了：更靠后的名字没摆出来（可点【⟳ 重取这一份】再问一次，或直接用下面的过滤缩小范围）</span>`);
    }
    paint();
  };

  const loadKinds = async () => {
    const envId = S.envId;
    q("tree").innerHTML = `<div class="empty">正在问后端有哪些类别…</div>`;
    let r;
    try { r = await api(`/api/db-metadata/catalog?envId=${encodeURIComponent(envId)}`); }
    catch (e) { r = { ok: false, error: "接口不通（/api/db-metadata/catalog）：" + ((e && e.message) || e) }; }
    if (!m.isConnected || S.envId !== envId) return;
    if (!r || !r.ok) {
      q("tree").innerHTML = `<div class="result-fail">类别清单没取到：${esc((r && r.error) || "后端没回话")}</div>`;
      return;
    }
    S.dbType = r.dbType || S.dbType;
    S.kinds = r.kinds || [];
    S.data = {}; S.openCat.clear(); S.openOwn.clear(); S.limit = {}; S.filter = ""; S.fManual.clear();
    S.members = {}; S.openPkg.clear(); S.sel = "";
    autoLoadToken++;                 // 换了环境／重列类别：上一轮按过滤词补取的那一批作废（结果由 loadKind 的 envId 守卫丢掉）
    q("q").value = "";
    const ruleEl = q("rule"); if (ruleEl) ruleEl.textContent = "";   // 停靠态没有那一行（数据源名字由上面的卡片管）
    // 第 82 轮：这棵树的操作口诀不再占一行（图三红框那种说明）。说明只在该说的时候出现：
    // 取数进度、取不到的库里原话、截断这类事实仍由 say() 写进同一格；没有就整格收起来不占高度。
    paint();
  };

  const insertName = (it, closeAfter) => {
    // 包里的子程序是三段（属主.包名.子程序）：三段各加各的引号，不能把「属主.包名」整段括起来；
    // 名字是包声明扫出来的源码原文，普通标识符不加引号（加引号会把小写锁死，实测达梦认不到）。
    const txt = it.pkg ? csSrcNameParts(S.dbType, [it.owner, it.pkg, it.name])
      : csBrowseQuote(S.dbType, it.owner, it.name);
    const cm = window.__csCm;
    if (cm) { const c = cm.getCursor(); cm.replaceRange(txt, c); cm.focus(); }
    else {
      const ta = $("#csSql");
      if (!ta) return toast("语句框不在眼前（切去别的页了），没插", true);
      const p = ta.selectionStart || 0;
      ta.value = (ta.value || "").slice(0, p) + txt + (ta.value || "").slice(p);
      ta.selectionStart = ta.selectionEnd = p + txt.length;
      csUserEdited();
    }
    toast(`已把 ${txt} 插在光标处（只插入，没顶掉原有内容）`);
    if (closeAfter) m.remove();
  };

  /** 取一份源码并按类别只留该留的那一份；预览与「灌进语句框」共用这一条通路，不各抄一遍。
   *  @param sayNow 进度／回落原话往哪儿写（浏览树的状态行或预览弹屏自己的状态行） */
  const loadSourceText = async (k, it, sayNow) => {
    sayNow("取源码中…（库里只跑一条写死的只读 SELECT）");
    let r;
    try { r = await api("/api/db-object-source", { envId: S.envId, path: qualify(it), sql: "" }, null, { progress: true }); }
    catch (e) { r = { ok: false, error: "接口不通（/api/db-object-source）：" + ((e && e.message) || e) }; }
    if (!r) return { ok: false, error: "请求没回来（后端不通或超时），这一趟没拿到任何东西" };
    if (!r.ok) return { ok: false, error: r.error || "源码没取到" };
    let ls = r.lines || [];
    if (!ls.length) return { ok: false, error: r.missing || "库里没读到这个对象的源码原文" };
    // 包／类型在 ALL_SOURCE 里是「包头一份、包体另一份」，按类别只取点的那一份；取不到再退回整份（并照实说）
    const want = { PACKAGE: "PACKAGE", PACKAGE_BODY: "PACKAGE BODY", TYPE: "TYPE", TYPE_BODY: "TYPE BODY",
      PROCEDURE: "PROCEDURE", FUNCTION: "FUNCTION", TRIGGER: "TRIGGER", VIEW: "VIEW" }[k.key];
    let note = "";
    if (want) {
      const only = ls.filter(l => String(l.type || "").trim().toUpperCase() === want);
      if (only.length) ls = only;
      else note = `库里回的原文没有标「${want}」那一份（这一家的类型标签不同）：这里给的是整份，第一行能看出是包头还是包体`;
    }
    const text = ls.map(l => l.text || "").join("\n");
    if (!String(text).trim()) return { ok: false, error: "库里这一份原文是空的" };
    return { ok: true, text, note, label: (r.owner ? r.owner + "." : "") + (r.name || qualify(it)) };
  };

  const takeSource = async (k, it) => {
    const g = await loadSourceText(k, it, say);
    if (!g.ok) return say(g.error, true);
    if (g.note) say(g.note, true);
    if (dock) { sqOpenObjTab(g.text, k.label + " " + qualify(it), S.envId); if (!g.note) say(""); return; }
    const ok = await csPullSourceIntoEditor(g.text, k.label + " " + qualify(it));
    if (ok) m.remove();
  };

  /** 双击「包内子程序」命中行：取这个包的包体源码，在新页打开并直接定位到那个过程所在行。 */
  const openPkgHit = async meta => {
    const k = { key: "PACKAGE_BODY", label: "包体", source: true };
    const it = { owner: meta.owner || "", name: meta.pkg || "" };
    const g = await loadSourceText(k, it, say);
    if (!g.ok) return say(g.error, true);
    if (g.note) say(g.note, true);
    if (dock) { sqOpenObjTab(g.text, "包体 " + qualify(it), S.envId, meta.name); if (!g.note) say(""); return; }
    const ok = await csPullSourceIntoEditor(g.text, "包体 " + qualify(it));
    if (ok) { m.remove(); setTimeout(() => csJumpProcName(meta.name), 60); }
  };

  /** 预览：另起一层弹屏只读看原文；关掉它，下面这棵对象树原样还在（不重取、不换环境）。 */
  const previewOne = (k, it) => {
    const pv = modal(`<h3>👁 预览：${esc(k.label)} ${esc(qualify(it))}</h3>
      <div class="cs-state" style="margin-top:0"><span class="muted" data-p="hint">取源码中…</span></div>
      <pre class="os-pre" data-p="body" style="display:none"></pre>
      <div class="actions"><button data-p="close">关闭（回到对象浏览）</button></div>`, "wide");
    const ph = pv.querySelector('[data-p="hint"]'), pb = pv.querySelector('[data-p="body"]');
    const fail = msg => { ph.innerHTML = `<span class="sq-err">${esc(msg)}</span>`; };
    const show = (text, head) => {
      pb.textContent = text;
      pb.style.display = "";
      ph.textContent = head;
    };
    pv.querySelector('[data-p="close"]').onclick = () => pv.remove();
    if (k.key === "JOB") {
      if (!it.body) return fail(`「${qualify(it)}」的定义是空的（ALL_JOBS.WHAT 没回内容）`);
      show(it.body, `作业定义 ${it.body.length} 字（ALL_JOBS.WHAT，只读预览）`);
      return;
    }
    loadSourceText(k, it, msg => { ph.textContent = msg; }).then(g => {
      if (!pv.isConnected) return;                 // 预览已经关了：这一份回话不再画
      if (!g.ok) return fail(g.error);
      show(g.text, `${g.label} · ${g.text.split("\n").length} 行 · ${g.text.length} 字`
        + `${g.note ? " · " + g.note : ""} · 只读预览，没动语句框`);
    });
  };

  /** 包行展开／收起：展开的是包声明里能公开调用的过程／函数（包体里没进声明的私有子程序从包外调不到，不列）。 */
  const togglePkg = (k, it) => {
    const key = pkgKey(k, it);
    if (S.openPkg.has(key)) { S.openPkg.delete(key); paint(); return; }
    S.openPkg.add(key);
    paint();
    if (!S.members[key]) loadMembers(k, it);
  };

  /** 读包声明里的子程序清单：点开才向库问一次（后端先扫 ALL_SOURCE 的 PACKAGE 文本，扫不到再退回字典）。 */
  const loadMembers = async (k, it) => {
    const key = pkgKey(k, it);
    const envId = S.envId;
    S.members[key] = { loading: true, list: [], error: "", sourceLabel: "" };
    paint();
    let r;
    try {
      r = await api(`/api/db-metadata/package-members?envId=${encodeURIComponent(envId)}`
        + `&owner=${encodeURIComponent(it.owner || "")}&name=${encodeURIComponent(it.name || "")}`);
    } catch (e) {
      r = { ok: false, error: "接口不通（/api/db-metadata/package-members）：" + ((e && e.message) || e) };
    }
    if (!m.isConnected || S.envId !== envId) return;     // 期间换了数据源或关了弹屏：这一份回话已经不相干
    if (!S.openPkg.has(key)) return;                     // 期间收起了：回话不摆，下次展开再问
    if (!r || !r.ok) {
      S.members[key] = { loading: false, list: [], error: (r && r.error) || "后端没回 ok" };
    } else {
      S.members[key] = { loading: false, list: r.members || [], source: r.source || "",
        sourceLabel: r.sourceLabel || "", note: r.note || "" };
    }
    paint();
  };

  /** 预览里的值：NULL／数字原样、字符串加单引号并转义——只为看清最终长什么样；真执行仍然按 ? 绑定。 */
  const execLit = v => {
    if (v === null || v === undefined) return "NULL";
    if (typeof v === "number" || typeof v === "boolean") return String(v);
    if (typeof v === "object") return "'" + JSON.stringify(v).replace(/'/g, "''") + "'";
    return "'" + String(v).replace(/'/g, "''") + "'";
  };

  /** 结果小表：自带一份，不复用页面级 csTbl（那一份带格子面板与结果区滚动，套进弹屏会串页）。 */
  const execTbl = (cols, rows) => {
    const cs = cols || [], rs = rows || [];
    if (!cs.length) return `<div class="empty">这一趟没回结果集</div>`;
    /** 列名这一档后端回的是纯字符串（列标签），对象形态留给别处——两种都要认，别把纯字符串读成空表头。 */
    const nm = c => (typeof c === "string" ? c : ((c && (c.label || c.name)) || ""));
    return `<div class="tbl-scroll"><table class="cs-exec-res"><tr>${cs.map(c => `<th>${esc(nm(c))}</th>`).join("")}</tr>`
      + rs.map(row => `<tr>${cs.map((c, i) => {
        const v = Array.isArray(row) ? row[i] : (row || {})[c.name];
        return `<td title="${esc(v == null ? "NULL" : String(v))}">${v == null ? `<span class="muted">NULL</span>` : esc(String(v))}</td>`;
      }).join("")}</tr>`).join("") + `</table></div>`;
  };

  /**
   * 执行一个过程／函数（含包里的）：先向字典读参数签名 → 自动拼空参数表（IN 填值、OUT 只选出参类型）→
   * 边填边看最终语句 → 点【▶ 执行】真发 /api/db-test。执行完弹屏不关，结果留在下面；关掉回到对象树。
   * 这一档只对 Oracle／达梦放行：别的库怎么拼 CALL 没实测过，不替用户猜。
   */
  const execOne = async (meta, opts = {}) => {
    const db = String(S.dbType || "");
    const dbLow = db.toLowerCase();
    const canExec = /^(oracle|dm|dameng)$/i.test(db);
    if (!canExec && !opts.debug) {
      return toast(`执行…这一档只对 Oracle／达梦做过：这条数据源是「${db || "库类型未识别"}」，怎么拼 CALL 没实测过，不替你猜（可以直接在语句框里写）`, true);
    }
    const path = [meta.owner, meta.pkg, meta.name].filter(Boolean).join(".");
    const label = `${meta.kind === "FUNCTION" ? "函数" : "过程"} ${path}`;
    const m2 = modal(`<h3>${opts.debug ? "🐞 调试" : "▶ 执行"}：${esc(label)}</h3>
      <div class="cs-state" style="margin-top:0"><span class="muted" data-x="hint">正在读库里的参数签名…（只读数据字典，不重跑过程）</span></div>
      <div data-x="body"></div>`, "wide");
    const x = k => m2.querySelector(`[data-x="${k}"]`);
    let r;
    try { r = await api("/api/db-proc-params", { envId: S.envId, path, sql: "" }, null, { progress: true }); }
    catch (e) { r = { ok: false, error: "接口不通（/api/db-proc-params）：" + ((e && e.message) || e) }; }
    if (!m2.isConnected) return;
    if (!r || !r.ok) {
      x("hint").innerHTML = `<span class="sq-err">参数签名没读到：${esc((r && r.error) || "后端没回 ok")}`
        + `——不替你猜参数，这一趟没执行（包里的私有子程序、重载认不准时也会停在这里）</span>`;
      return;
    }
    const types = ((window.__csDialects || {}).outTypes) || [];
    // 字典认不出函数（MySQL 系 PARAMETERS 不带返回行）：按右键点的那一档兜底；
    // 不认成函数就会拼成 { call f(...) }，MySQL 会当成没有这个过程。
    const isFunc = !!r.isFunction || /^FUNCTION$/i.test(String(meta.kind || ""));
    // openGauss／PG 的函数只能按 select f(...) 调，{ ? = call } 这家驱动不认。
    const pgFn = isFunc && /^(opengauss|postgresql|gauss|gaussdb)$/.test(dbLow);
    // 返回集合（嵌套表 / VARRAY）的函数：字典回 DATA_TYPE=TABLE/VARRAY。JDBC 的标量出参清单里
    // 没有这一类，{ ? = call ... } 想把集合赋给标量绑定，Oracle 直接回 PLS-00382 expression is
    // of wrong type（用户 FN_SPLIT 这轮）。这种函数只能按表函数跑 select * from table(...)。
    const isCollRet = isFunc && (r.returnIsCollection === true
      || /^(TABLE|VARRAY)$/i.test(String(r.returnType || "").trim()));
    const retTypeLabel = [r.returnType || "集合", r.returnTypeName
      ? (r.returnTypeOwner ? r.returnTypeOwner + "." : "") + r.returnTypeName : ""].filter(Boolean).join("：");
    const qn = [meta.owner, meta.pkg, meta.name].filter(Boolean).map(csSrcNameSql).join(".");
    const slots = [];
    if (isFunc && !isCollRet) slots.push({ kind: "ret", name: "返回值", inOut: "OUT", dbType: r.returnType || "",
      jdbcType: r.returnJdbcType || "", typeNote: r.returnNote || "", dbSlot: null });
    (r.params || []).forEach(p => slots.push({ kind: "arg", name: p.name || ("第 " + p.slot + " 个参数"),
      inOut: p.inOut || "", dbType: p.dbType || "", jdbcType: p.jdbcType || "",
      typeNote: p.typeNote || "", dbSlot: p.slot }));
    const dirOf = i => {
      const s = slots[i];
      if (s.kind === "ret") return "OUT";
      const sel = x("body").querySelector(`[data-xd="${i}"]`);
      return sel ? sel.value : (s.inOut || "IN");
    };
    const typeOf = i => { const t = x("body").querySelector(`[data-xt="${i}"]`); return t ? t.value : ""; };
    const typeCell = (i, s, need) => {
      if (!need) return `<span class="muted">—</span>`;
      if (!types.length) return `<span style="color:var(--amber)">出参类型清单没取到，声明不了出参</span>`;
      const cur = s.jdbcType && types.includes(s.jdbcType) ? s.jdbcType : "VARCHAR";
      const guess = !(s.jdbcType && types.includes(s.jdbcType));
      return `<select data-xt="${i}">${types.map(t => `<option ${t === cur ? "selected" : ""}>${t}</option>`).join("")}</select>`
        + (guess ? `<div class="muted" style="font-size:11px">${esc(s.dbType ? "字典没回可注册的 JDBC 类型（库里写的是 " + s.dbType + "），默认 VARCHAR，可改" : "字典没回类型，默认 VARCHAR，可改")}</div>` : "");
    };
    const dirCell = (i, s) => {
      if (s.kind === "ret") return `<span class="sq-badge sq-b-amber">函数返回值</span>`;
      if (["IN", "OUT", "INOUT"].includes(s.inOut))
        return `<span class="sq-badge ${s.inOut === "IN" ? "sq-b-gray" : "sq-b-amber"}">${s.inOut}</span>`;
      return `<select data-xd="${i}"><option value="IN">IN（字典没回方向，按入参）</option><option value="OUT">OUT</option><option value="INOUT">INOUT</option></select>`;
    };
    const rows = slots.map((s, i) => {
      const d = s.kind === "ret" ? "OUT" : (s.inOut || "IN");
      const outOnly = d === "OUT";
      return `<tr><td class="muted">${i + 1}${s.kind === "ret" ? "（返回）" : ""}${s.dbSlot ? `<div style="font-size:11px">库里第 ${s.dbSlot} 位</div>` : ""}</td>
        <td><code>${esc(s.name)}</code></td>
        <td>${dirCell(i, s)}</td>
        <td>${outOnly ? `<span class="muted">（不填；执行后库里回写）</span>`
          : `<input data-xv="${i}" placeholder="留空＝''（空串即 NULL）；字符串直接写，数字按数字送" spellcheck="false" autocomplete="off">`}</td>
        <td>${typeCell(i, s, d === "OUT" || d === "INOUT")}</td>
        <td class="wrap" style="font-size:11px">${esc([s.dbType, s.typeNote].filter(Boolean).join(" · ") || "字典没回类型")}</td></tr>`;
    }).join("");
    const extra = [r.missing, r.ambiguous ? "字典说这个子程序有重载，读回来的这一份按参数签名认" : "",
      r.argHow, r.levelHow].filter(Boolean).map(t => `<div class="muted" style="font-size:11px">${esc(t)}</div>`).join("");
    x("hint").innerHTML = `<b>数据源</b> ${esc(S.envName)} · <b>对象</b> ${esc(path)} · 库里说这是${isFunc ? "函数" : "过程"}`
      + ` · ${(r.params || []).length} 位参数${r.outCount ? `（${r.outCount} 个出参）` : ""}`
      + (r.tierLabel || r.tier ? ` · 签名来源 ${esc(r.tierLabel || r.tier)}` : "") + extra
      + (isCollRet ? `<div class="mt" style="color:var(--amber)"><b>函数返回的是集合类型</b>（${esc(retTypeLabel)}）：`
          + `JDBC 标量出参注册不了它，所以这一趟按表函数执行 <code>select * from table(…)</code>，结果按行返回</div>` : "");
    x("body").innerHTML = `<div class="tbl-scroll"><table class="cs-bind">
        <tr><th style="width:82px">位</th><th>参数</th><th style="width:96px">方向</th><th>值</th>
          <th style="width:150px">出参类型</th><th style="width:190px">库里原话</th></tr>${rows || `<tr><td colspan="6" class="muted">字典说这个对象没有参数</td></tr>`}</table></div>
      <div class="muted mt" style="font-size:12px">方向与参数名来自数据字典；IN 的「值」留空＝''（空串即 NULL），字符串直接写（不需要再加引号），数字按数字送。
        OUT／INOUT 必须选出参类型（只认后端那份清单里列出的），没取到清单就不发——不猜类型。</div>
      <label class="f mt">最终语句（可以直接在这行里改：留空的入参写成 ''，出参保持 ?；点执行／调试都按这份逐位解析，? 的位置要跟出参对得上）</label>
      <div style="display:flex;gap:8px;align-items:center;margin-top:8px">
        <input class="cs-exec-prev" data-x="prev" style="flex:1;width:auto;min-width:0" spellcheck="false" autocomplete="off">
        ${canExec ? `<button data-x="run" style="white-space:nowrap">▶ 执行</button>` : ""}
        <button data-x="dbg" style="white-space:nowrap" title="单步调试（Oracle／达梦）；其余库走跟踪执行">🐞 调试</button>
      </div>
      <div data-x="res"></div>`;
    // 函数的返回值只占开头那个 `? = `：括号里只能摆真正的参数（返回值再塞一个 ? 进括号，
    // 驱动就多算一位绑定——实测达梦回「调用参数不兼容或者不匹配」）。
    const argSlots = slots.map((s, i) => ({ s, i })).filter(x => x.s.kind !== "ret");
    const bodyEl = x("body");
    /** 这一位在库里是不是数值类型——预览加不加引号看它，不看输入长得像不像数字。 */
    const isNumDb = t => /^(NUMBER|NUMERIC|DECIMAL|DEC|INT|INTEGER|SMALLINT|TINYINT|BIGINT|FLOAT|DOUBLE|REAL|BINARY_FLOAT|BINARY_DOUBLE)\b/i.test(String(t || "").trim());
    // 预览行是可编辑的真值来源：留空的入参画成 ''（Oracle／达梦空串即 NULL，比写 NULL 顺眼），
    // 出参只画一枚裸 ?（不加注释——注释要用户看着碍事，真绑定也不靠它）。
    const genText = () => {
      const marks = argSlots.map(({ s, i }) => {
        const d = dirOf(i);
        if (d === "OUT") return "?";
        const inp = x("body").querySelector(`[data-xv="${i}"]`);
        const raw = inp ? inp.value : "";
        if (raw.trim() === "") return "''";
        const bv = csBindValue(raw);
        // 库里是字符型的位：填什么都按字符串画带引号（用户填 250100 不能被吞成裸数字）；
        // 数值型的位才把纯数字画成裸数
        if (typeof bv === "number" && !isNumDb(s.dbType)) return execLit(String(bv));
        return execLit(bv);
      });
      const call = `${qn}(${marks.join(", ")})`;
      // 集合返回函数按表函数跑：select * from table(FN(...))，结果就是一行一条
      if (isCollRet) return `select * from table(${call})`;
      // openGauss／PG 的函数走 select；MySQL 系的函数走 { ? = call }
      if (pgFn) return `select ${call}`;
      return `{ ${isFunc ? "? = " : ""}call ${call} }`;
    };
    const refreshPrev = () => { const prev = x("prev"); if (prev) prev.value = genText(); };
    /** 按顶层逗号切（引号里的逗号不算数）。 */
    const splitTop = inner => {
      const parts = []; let cur = "", inq = false;
      for (let k = 0; k < inner.length; k++) {
        const c = inner[k];
        if (inq) { cur += c; if (c === "'") { if (inner[k + 1] === "'") { cur += "'"; k++; } else inq = false; } continue; }
        if (c === "'") { inq = true; cur += c; continue; }
        if (c === ",") { parts.push(cur); cur = ""; continue; }
        cur += c;
      }
      parts.push(cur);
      return parts.map(p => p.trim());
    };
    const checkCount = toks => (toks.length !== argSlots.length
      ? { why: `参数位数对不上：语句里 ${toks.length} 位，字典说要 ${argSlots.length} 位` }
      : { toks });
    /** 把预览行解析回绑定值：按顶层逗号切（引号里的逗号不算数），每位要么 ?（出参）要么字面量。 */
    const parseArgs = text => {
      const t = String(text == null ? "" : text);
      const a = t.indexOf("("), b = t.lastIndexOf(")");
      if (a < 0 || b <= a) return { why: "找不到参数括号" };
      const inner = t.slice(a + 1, b);
      if (inner.trim() === "") return checkCount([]); // 空括号就是零参，不是一位空 token
      return checkCount(splitTop(inner));
    };
    /** 表函数写法外面包着 table(...)：取函数自己那对括号里的参数表（外层 table 的括号不算数）。 */
    const parseTableArgs = text => {
      const t = String(text == null ? "" : text);
      const tm = /\btable\s*\(/i.exec(t);
      // 从 table( 的括号之后找函数自己的括号（+tm[0].length 才是「下一个字符」，别取回 table 自己的那一对）
      const open = tm ? t.indexOf("(", tm.index + tm[0].length) : t.indexOf("(");
      if (open < 0) return { why: "找不到 table(函数(...)) 里的参数括号" };
      let depth = 0, inq = false, close = -1;
      for (let k = open; k < t.length; k++) {
        const c = t[k];
        if (inq) { if (c === "'") { if (t[k + 1] === "'") k++; else inq = false; } continue; }
        if (c === "'") { inq = true; continue; }
        if (c === "(") depth++;
        else if (c === ")") { depth--; if (depth === 0) { close = k; break; } }
      }
      if (close < 0) return { why: "括号没配平" };
      const inner = t.slice(open + 1, close);
      if (inner.trim() === "") return checkCount([]);
      return checkCount(splitTop(inner));
    };
    /** 字面量 → 绑定值；认不出给 why（不猜）。'' 与 NULL 都按空送（Oracle／达梦空串即 NULL）。 */
    const litVal = (tok, i) => {
      if (/^null$/i.test(tok)) return null;
      if (tok === "''") return null;
      if (/^'.*'$/s.test(tok)) return tok.slice(1, -1).replace(/''/g, "'");
      if (/^-?\d+(\.\d+)?$/i.test(tok)) return Number(tok);
      return { why: `第 ${i + 1} 位「${tok.slice(0, 40)}」认不出（只能写 ?／NULL／''／'字符串'／数字）` };
    };
    // 预览行本身就是可编辑的真值来源：它自己的 input/change 绝不能触发重画，
    // 否则每敲一个键、每粘一次都被表格里的旧值当场盖回去（从别处粘参数全被吞）。
    // 只有表格里的「值 / 方向 / 出参类型」变了才重画。
    const onBindEdit = e => {
      const t = e.target;
      if (t && t.matches && t.matches("[data-xv], [data-xd], [data-xt]")) refreshPrev();
    };
    bodyEl.addEventListener("input", onBindEdit);
    bodyEl.addEventListener("change", onBindEdit);
    refreshPrev();
    /** 预览行 → 真绑定：执行与调试共用这一份（逐位校验、方向、出参类型、游标都在这里）。 */
    const buildInvocation = () => {
      const parsed = (isCollRet ? parseTableArgs : parseArgs)(x("prev") ? x("prev").value : "");
      if (parsed.why) return { why: `最终语句没法逐位解析：${parsed.why}——改到能对上再继续（改表格里的值也会把预览重画回来）` };
      const tokIdx = new Map(argSlots.map((a, k) => [a.i, k]));
      // 表函数调法（select * from table(...)）撑不住出参：有 OUT/INOUT 就明说，不硬发。
      if (isCollRet) {
        for (let i = 0; i < slots.length; i++) {
          if (dirOf(i) !== "IN")
            return { why: `第 ${i + 1} 位方向是 ${dirOf(i)}：返回集合的函数只能按表函数跑（select * from table(…)），`
              + "这种写法撑不住出参——要测就先把方向改成 IN 再试" };
        }
      }
      const values = [], outParams = [];
      for (let i = 0; i < slots.length; i++) {
        const s = slots[i], d = s.kind === "ret" ? "OUT" : dirOf(i);
        let v = null;
        if (d !== "OUT") {
          const lv = litVal(parsed.toks[tokIdx.get(i)], i);
          if (lv && lv.why) return { why: lv.why };
          v = lv;
          // 预览里手改成裸数字、但这一位库里是字符类型：按字符送（不然 VARCHAR 位收到数字）
          if (typeof v === "number" && !isNumDb(s.dbType)) v = String(v);
        } else if (s.kind !== "ret" && parsed.toks[tokIdx.get(i)] !== "?") {
          return { why: `第 ${i + 1} 位方向是 ${d}，但最终语句里这位写的是「${parsed.toks[tokIdx.get(i)].slice(0, 20)}」——出参位保持 ?（要传值就把方向改成 IN／INOUT）` };
        }
        values.push(v);
        if (d === "OUT" || d === "INOUT") {
          const ty = typeOf(i);
          if (!types.length || !ty) return { why: `第 ${i + 1} 位要声明出参，但出参类型没选／清单没取到：不猜类型，这一位发不出去` };
          outParams.push({ slot: i + 1, name: s.name || ("#" + (i + 1)), type: ty });
        }
      }
      if (pgFn && outParams.length)
        return { why: "openGauss／PG 的函数只能按 select 调，撑不住 OUT／INOUT 出参——要测就先把这些位改成 IN" };
      // 括号里只有参数位的 ?；函数返回值占开头 `? = ` 那个 ?（绑定序：返回值＝第 1 位，参数从第 2 位起）。
      // 集合返回函数没有标量返回值这一位，改按表函数查询跑；PG 的函数按 select 跑。
      const args = argSlots.map(() => "?").join(", ");
      const sql = isCollRet ? `select * from table(${qn}(${args}))`
        : pgFn ? `select ${qn}(${args})`
          : `{ ${isFunc ? "? = " : ""}call ${qn}(${args}) }`;
      return { sql, values, outParams, collRet: isCollRet, callStyle: isCollRet ? "table" : (pgFn ? "select" : "call") };
    };

    /** 调用结果（执行／调试／跟踪三处共用同一份摆法：状态、告警、结果集、出参游标）。 */
    const callResultHtml = (rr, collRet) => {
      if (!rr) return `<div class="result-fail mt">后端没回话：这一趟的结果拿不到</div>`;
      let h = `<div class="cs-state mt">${rr.ok
        ? (collRet
          ? `<b style="color:var(--green)">查询完成</b>（表函数结果按行返回）`
          : (rr.committed ? `<b style="color:var(--red)">⚠ 已提交，永久生效（不可回滚）</b>` : `<b style="color:var(--green)">已回滚（库里不留痕）</b>`))
        : `<b>没有提交（这一趟没执行成）</b>`}`
        + `<span>${[rr.latencyMs != null ? rr.latencyMs + "ms" : "", rr.updateCount >= 0 ? "影响行数 " + rr.updateCount : ""].filter(Boolean).join(" · ")}</span></div>`;
      if (rr.notice) h += `<div class="mt" style="font-size:12px">${esc(rr.notice)}</div>`;
      if (!rr.ok) {
        h += `<div class="result-fail mt"><b>没执行成：</b>${esc(rr.error || "后端没回原因")}</div>`;
      } else if ((rr.columns || []).length) {
        // 表函数结果只有一列 COLUMN_VALUE，摆出来就叫「返回值」更直白（这里的小表不挂格子面板，改标签不牵动取全文）
        const cols = collRet ? rr.columns.map(c => (c === "COLUMN_VALUE" ? "返回值" : c)) : rr.columns;
        h += `<div class="mt">${execTbl(cols, rr.rows)}</div>`;
      } else {
        h += `<div class="mt">执行成功（这一趟没回结果集）</div>`;
      }
      (rr.outCursors || []).forEach(c => {
        h += `<label class="f mt">出参游标 ${esc(c.name)}（第 ${c.slot} 个 ?）· ${(c.rows || []).length} 行</label>` + execTbl(c.columns, c.rows);
      });
      return h;
    };

    x("run") && (x("run").onclick = async () => {
      const inv = buildInvocation();
      if (inv.why) return toast(inv.why, true);
      // 提交勾选框已按用户要求撤掉：这一趟固定回滚（过程内部自己写的 COMMIT 除外，那不是平台能挡的）。
      const body = { envId: S.envId, sql: inv.sql, values: inv.values, outParams: inv.outParams, allowCommit: false,
        isProcedure: !inv.collRet, wantNotes: false, hazardAck: false };
      const res = x("res");
      res.innerHTML = `<div class="empty mt">执行中…（这一趟只有调用本身；出参游标会逐张摆出来）</div>`;
      let rr;
      try { rr = await api("/api/db-test", body, null, { progress: true }); }
      catch (e) { rr = { ok: false, error: "接口没通（/api/db-test）：" + ((e && e.message) || e) }; }
      if (!m2.isConnected) return;
      res.innerHTML = callResultHtml(rr, inv.collRet);
      res.scrollIntoView({ block: "nearest" });
    });

    // ---------------------------------------------------------------- 调试面板（第 95 轮）
    /*
     * 按钮就在【执行】后面，参数与最终语句共用上面那一份（buildInvocation）。
     * 能单步的库（Oracle／达梦）给源码／断点／继续／单步／步入／跳出；其余四家只给跟踪执行。
     * 关掉对话框（右上角 ✕ 或点遮罩）会向后台发 stop，别把目标会话留在库里空等。
     */
    let dbg = null;
    const dbgDone = r => !!r && (r.finished === true || ["done", "error", "stopped"].includes(r.state));
    const dbgStateText = r => {
      if (!r) return { cls: "st-idle", txt: "未开始" };
      if (r.ok === false && !r.state) return { cls: "st-error", txt: r.error || "出错" };
      switch (r.state) {
        case "starting": return { cls: "st-running", txt: "正在挂上调试会话…" };
        case "running": return { cls: "st-running", txt: "运行中…（等下一个事件，最多 10 秒回报一次）" };
        case "paused": return { cls: "st-paused", txt: `已暂停：第 ${r.line == null ? "?" : r.line} 行 · ${r.reasonText || "行事件"}` };
        case "done": return { cls: "st-done", txt: "调用完成（调用后已回滚）" };
        case "stopped": return { cls: "st-idle", txt: "已停止" };
        case "error": return { cls: "st-error", txt: "调试出错" };
        default: return { cls: "st-idle", txt: r.state || "未知" };
      }
    };

    const paintDbgSource = st => {
      const box = x("dsrc");
      if (!box) return;
      if (!dbg || !dbg.caps || !(dbg.caps.step || {}).ok) {
        box.innerHTML = `<div class="empty" style="padding:16px 10px">这家库没有服务端单步协议：左边不出源码行号，调试走下方的【跟踪执行】。</div>`;
        return;
      }
      if (!dbg.source) { box.innerHTML = `<div class="empty" style="padding:16px 10px">正在读源码…</div>`; return; }
      if (dbg.source.loading) {
        box.innerHTML = `<div class="empty" style="padding:16px 10px">正在读这一帧的源码：${esc(unitLabel(dbg.viewUnit))}…</div>`;
        return;
      }
      if (!dbg.source.ok) {
        box.innerHTML = `<div class="empty" style="padding:16px 10px;color:var(--amber)">源码没取到：${esc(dbg.source.error || "后端没回原因")}`
          + `<br>仍可单步（看不到行号就设不了断点）。`
          + `<div class="mt"><button type="button" data-dsrc="retry">再读一次</button></div></div>`;
        return;
      }
      // 行号属于「暂停的那一帧」那一段源码：只有正在看的就是那一段，才把这行点亮；
      // 看的是别的单元（比如包体里步入了一个函数）时绝不把函数第 N 行画到包体第 N 行上。
      const fu = pausedFrameOf(st);
      const open = fu && sameUnit(dbg.viewUnit, fu) ? st.line : null;
      const onObj = !dbg.objUnit || sameUnit(dbg.viewUnit, dbg.objUnit);
      const bps = onObj ? new Set([...(dbg.pending || []), ...(((st && st.breakpoints) || []).map(b => b.line))]) : new Set();
      box.innerHTML = (dbg.source.lines || []).map(l => {
        const cls = (open != null && l.line === open) ? " cur" : "";
        const dot = bps.has(l.line) ? "●" : "";
        const tip = onObj ? "单击行号设／删断点" : "断点只能设在调试对象上";
        return `<div class="cs-dbg-line${cls}" data-line="${l.line}" title="${tip}">`
          + `<span class="cs-dbg-gut"><span class="cs-dbg-bp">${dot}</span>${l.line}</span>`
          + `<code>${esc(l.text || "")}</code></div>`;
      }).join("");
      if (dbg.source.lineNote) box.insertAdjacentHTML("afterbegin", `<div class="cs-dbg-note">${esc(dbg.source.lineNote)}</div>`);
      if (open != null) {
        const el = box.querySelector(`.cs-dbg-line[data-line="${open}"]`);
        if (el) el.scrollIntoView({ block: "center" });
      }
    };

    // ---- 按帧看源码：栈顶那一针在哪个单元，行号就属于哪一段（包体里的过程步入函数时尤其要分清）
    const dnorm = s => String(s == null ? "" : s).trim().toUpperCase();
    /** 两个「程序单元」是不是同一段：名字必须一样；两边都报了属主时属主也要一样。 */
    const sameUnit = (a, b) => !!a && !!b && !!a.name && !!b.name
      && dnorm(a.name) === dnorm(b.name)
      && (!a.owner || !b.owner || dnorm(a.owner) === dnorm(b.owner));
    const unitLabel = u => u && u.name ? [u.owner, u.name].filter(Boolean).join(".") : "";
    const dbgUnitKey = u => u && u.name ? dnorm(u.owner) + "/" + dnorm(u.name) : "";
    const dbgTypeLabel = t => ({
      "PACKAGE BODY": "包体", "PACKAGE": "包规范", "FUNCTION": "函数", "FUNC": "函数",
      "PROCEDURE": "过程", "PROC": "过程", "TRIGGER": "触发器", "TRIG": "触发器",
      "TYPE BODY": "类型体", "TYPE": "类型",
    }[String(t || "").toUpperCase()] || (t || "源码"));
    /** 暂停帧：只有「暂停且带行号且库报了程序单元名」才算得出是哪一段。 */
    const pausedFrameOf = r => (r && r.state === "paused" && r.line != null && r.program && r.program.name)
      ? { owner: r.program.owner || "", name: r.program.name } : null;

    /** 换左边显示的那份源码（栏上恒显「正在看什么」。 */
    const setDbgView = (src, unit) => {
      if (!dbg) return;
      dbg.source = src;
      dbg.viewUnit = unit || null;
      dbg.viewKey = dbgUnitKey(unit);
      paintDbgSource(dbg.last);
      paintDbgBar(dbg.last);
    };

    /** 栏上恒显：正在看哪一段 + 当前停在哪一段第几行（就在这一页／不在这页）+ 退回调试对象。 */
    const paintDbgBar = r => {
      const bar = x("dbar");
      if (!bar) return;
      if (!dbg) { bar.innerHTML = ""; bar.hidden = true; return; }
      const st = r || dbg.last;
      const v = dbg.viewUnit;
      const items = [];
      const typeTxt = (dbg.source && dbg.source.ok && dbg.source.sourceType) ? dbgTypeLabel(dbg.source.sourceType) : "";
      if (v && v.name) items.push(`<span class="cs-dbg-where">正在看 <b>${esc(unitLabel(v))}</b>${typeTxt ? " · " + esc(typeTxt) : ""}</span>`);
      const fu = pausedFrameOf(st);
      if (st && st.state === "paused") {
        const on = !!fu && sameUnit(v, fu);
        const where = fu
          ? `${unitLabel(fu)} 第 ${st.line == null ? "?" : st.line} 行${on ? "（就在这一页）" : "（不在这页）"}`
          : `第 ${st.line == null ? "?" : st.line} 行（库没报对象名）`;
        items.push(`<span class="cs-dbg-at ${on ? "on" : "off"}">⏸ 当前停在 ${esc(where)}`
          + `${st.stackDepth ? " · 栈深 " + st.stackDepth : ""}</span>`);
        if (fu && !on) items.push(`<button type="button" data-dbar="frame">看这一帧源码</button>`);
      }
      if (v && dbg.objUnit && !sameUnit(v, dbg.objUnit)) {
        items.push(`<button type="button" data-dbar="obj">回到调试对象</button>`);
        items.push(`<span class="cs-dbg-bpnote">断点只能设在 ${esc(unitLabel(dbg.objUnit))} 上</span>`);
      }
      bar.innerHTML = items.join("");
      bar.hidden = items.length === 0;
    };

    /** 读「调试对象」自身的源码（断点只认它）。onlyIfObj：只在这页还显示着它时才换上。 */
    const loadObjSource = async onlyIfObj => {
      if (!dbg) return;
      const seq = ++dbg.viewSeq;
      let src;
      try {
        src = await api("/api/db-debug/source", { envId: S.envId, owner: meta.owner || "", pkg: meta.pkg || "",
          name: meta.name || "", kind: meta.kind || "" });
      } catch (e) { src = { ok: false, error: "接口没通（/api/db-debug/source）：" + ((e && e.message) || e) }; }
      if (!dbg || !m2.isConnected) return;
      src = src || { ok: false, error: "后端没回话" };
      dbg.objSource = src;
      dbg.objUnit = src.ok
        ? { owner: src.owner || meta.owner || "", name: src.sourceName || (meta.pkg || meta.name || "") }
        : null;
      if (seq !== dbg.viewSeq) return;
      if (onlyIfObj && dbg.viewUnit && !sameUnit(dbg.viewUnit, dbg.objUnit)) return;
      setDbgView(src, dbg.objUnit);
    };

    /** 读「栈上这一帧」所在那一段的源码：缓存按单元名存，失败也缓存（下次暂停不反复打库），手动重试强制刷新。 */
    const loadFrameView = async (unit, force) => {
      if (!dbg || !unit || !unit.name) return;
      if (dbg.objSource && dbg.objUnit && sameUnit(unit, dbg.objUnit)) { setDbgView(dbg.objSource, dbg.objUnit); return; }
      const key = dbgUnitKey(unit);
      if (!force) {
        const cached = dbg.srcCache.get(key);
        if (cached) { setDbgView(cached, cached.__unit || unit); return; }
      }
      if (dbg.loadingKey === key) return;
      dbg.loadingKey = key;
      const seq = ++dbg.viewSeq;
      setDbgView({ loading: true, owner: unit.owner, sourceName: unit.name }, unit);
      let src;
      try {
        src = await api("/api/db-debug/source", { envId: S.envId, owner: unit.owner || "", name: unit.name, frame: true });
      } catch (e) { src = { ok: false, error: "接口没通（/api/db-debug/source）：" + ((e && e.message) || e) }; }
      if (!dbg || !m2.isConnected) return;
      if (dbg.loadingKey === key) dbg.loadingKey = null;
      src = src || { ok: false, error: "后端没回话" };
      if (src.ok) src.__unit = { owner: src.owner || unit.owner || "", name: src.sourceName || unit.name };
      dbg.srcCache.set(key, src);
      if (seq !== dbg.viewSeq) return;
      // 慢回包：回来时已经不在这一帧了就不换页（全新的状态同步会决定看哪页）
      if (!sameUnit(pausedFrameOf(dbg.last), unit)) return;
      setDbgView(src, src.ok ? src.__unit : unit);
    };

    /** 每个状态都过一遍：跟随开＝暂停在哪一段就换到哪一段；不跟随＝保持当前页，只在栏上提示。 */
    const frameViewSync = r => {
      if (!dbg) return;
      // 不跟随时也按新状态重画这一页：页没换，但「停在哪一行」变了——
      // 只看的是调试对象就点亮新那一行，看的是别段就收起旧高亮，绝不留在上一拍的行上。
      if (!dbg.follow) { paintDbgSource(r); paintDbgBar(r); return; }
      const fu = pausedFrameOf(r);
      if (fu) {
        if (!sameUnit(dbg.viewUnit, fu)) { loadFrameView(fu, false); return; }
        paintDbgSource(r);
        paintDbgBar(r);
        return;
      }
      // 不在暂停态：回到调试对象那一页，跑完还能看结果与断点
      if (dbg.objSource && dbg.objUnit && !sameUnit(dbg.viewUnit, dbg.objUnit)) { setDbgView(dbg.objSource, dbg.objUnit); return; }
      paintDbgSource(r);
      paintDbgBar(r);
    };

    const applyDbg = r => {
      if (!dbg) return;
      if (r && r.token) dbg.token = r.token;
      dbg.last = r;
      const st = dbgStateText(r);
      const stateBox = x("dstate");
      if (stateBox) {
        const ex = [];
        if (r && r.state && r.state !== "done" && r.state !== "stopped") ex.push(`第 ${r.line == null ? "—" : r.line} 行`);
        if (r && (r.breakpoints || []).length) ex.push(`断点 ${r.breakpoints.length} 个`);
        if (r && r.stackDepth) ex.push(`栈深 ${r.stackDepth}`);
        if (r && r.program && (r.program.owner || r.program.name)) ex.push([r.program.owner, r.program.name].filter(Boolean).join("."));
        stateBox.className = "cs-dbg-state " + st.cls;
        stateBox.innerHTML = `<div><span class="cs-dbg-dot"></span><b>${esc(st.txt)}</b></div>`
          + (ex.length ? `<div class="muted" style="font-size:11px;margin-top:3px">${esc(ex.join(" · "))}</div>` : "")
          + ((r && r.error) ? `<div class="sq-err" style="margin-top:5px;font-size:12px">${esc(r.error)}</div>` : "")
          + ((r && (r.notes || []).length) ? `<div class="muted" style="font-size:11px;margin-top:4px">${r.notes.map(esc).join("<br>")}</div>` : "");
      }
      frameViewSync(r);
      const bpsBox = x("dbps");
      if (bpsBox) {
        const got = ((r && r.breakpoints) || []).map(b => "第 " + b.line + " 行");
        const pend = [...((dbg.pending || new Set()))].filter(l => !((r && r.breakpoints) || []).some(b => b.line === l))
          .map(l => "第 " + l + " 行（待开始）");
        const list = got.concat(pend);
        bpsBox.textContent = list.length ? "断点：" + list.join("、")
          : (dbg.caps && (dbg.caps.step || {}).ok ? "断点：点源码左边的行号" : "");
      }
      const paused = !!r && r.state === "paused";
      const active = !!(dbg.token && !dbgDone(r));
      const ctrl = x("dctrl");
      if (ctrl) ctrl.querySelectorAll("[data-dcmd]").forEach(b => {
        b.disabled = b.dataset.dcmd === "stop" ? !active : !paused;
      });
      if (x("dstart")) {
        x("dstart").disabled = !!dbg.token;
        x("dstart").style.display = (dbg.caps && (dbg.caps.step || {}).ok) ? "" : "none";
      }
      if (x("dtrace")) x("dtrace").disabled = active;
      if (x("dvarread")) x("dvarread").disabled = !paused;
      const resBox = x("dres");
      if (resBox && dbgDone(r)) {
        let h = "";
        if (r.state === "error" && r.error) h += `<div class="result-fail mt"><b>调试中断：</b>${esc(r.error)}</div>`;
        if ((r.output || []).length)
          h += `<label class="f mt">DBMS_OUTPUT（${r.output.length} 行）</label><pre class="cs-dbg-pre">${esc(r.output.join("\n"))}</pre>`;
        const rr = r.result || {};
        if ((rr.warnings || []).length)
          h += `<label class="f mt">告警（${rr.warnings.length} 条）</label><pre class="cs-dbg-pre">${esc(rr.warnings.join("\n"))}</pre>`;
        const hasRes = (rr.columns || []).length || (rr.outCursors || []).length;
        if (hasRes) {
          h += callResultHtml({ ok: r.state === "done", committed: false, columns: rr.columns, rows: rr.rows,
            updateCount: rr.updateCount, outCursors: rr.outCursors, error: r.state === "error" ? r.error : null }, false);
        } else if (r.state === "done") {
          h += `<div class="mt">调用成功（这一趟没回结果集）</div>`;
        }
        resBox.innerHTML = h;
      } else if (resBox) {
        resBox.innerHTML = "";
      }
      // 自然结束后把后台会话收掉（结果已经拿回来了）；面板留着看
      if (dbg.token && dbgDone(r)) {
        const t = dbg.token;
        dbg.token = null;
        api("/api/db-debug/stop", { token: t }).catch(() => { });
        // token 刚清掉，上面那轮按钮状态还是按「有会话」算的；这里补一次，
        // 否则跑完一趟后「开始调试」永远灰着，想再开一趟没门。
        if (x("dstart")) x("dstart").disabled = false;
        if (x("dtrace")) x("dtrace").disabled = false;
      }
    };

    const pollDbgState = async () => {
      if (!dbg || !dbg.token || dbg.polling) return;
      dbg.polling = true;
      try {
        while (dbg && dbg.token && !dbg.canceled && m2.isConnected) {
          let r;
          try { r = await api(`/api/db-debug/state?token=${encodeURIComponent(dbg.token)}`); }
          catch (e) { r = { ok: false, error: "接口没通（/api/db-debug/state）：" + ((e && e.message) || e) }; }
          if (!dbg || dbg.canceled || !m2.isConnected) return;
          applyDbg(r);
          if (!r || r.state !== "running" || r.finished) return;
          await new Promise(res => setTimeout(res, 400));
        }
      } finally {
        if (dbg) dbg.polling = false;
      }
    };

    const sendDbgControl = async cmd => {
      if (!dbg || !dbg.token) return;
      const ctrl = x("dctrl");
      if (ctrl) ctrl.querySelectorAll("button").forEach(b => { if (b.dataset.dcmd !== "stop") b.disabled = true; });
      let r;
      try { r = await api("/api/db-debug/control", { token: dbg.token, cmd }); }
      catch (e) { r = { ok: false, error: "接口没通（/api/db-debug/control）：" + ((e && e.message) || e) }; }
      if (!m2.isConnected) return;
      applyDbg(r);
      if (r && r.state === "running") pollDbgState();
    };

    const stopDbg = async () => {
      if (!dbg || !dbg.token) return;
      const t = dbg.token;
      dbg.canceled = true;
      const stateBox = x("dstate");
      if (stateBox) stateBox.innerHTML = `<div><span class="cs-dbg-dot"></span><b>正在停止…</b></div>`;
      let r;
      try { r = await api("/api/db-debug/stop", { token: t }); }
      catch (e) { r = { ok: false, state: "stopped", error: "停止接口没通：" + ((e && e.message) || e) }; }
      dbg.canceled = false;
      dbg.token = null;
      if (!m2.isConnected) return;
      applyDbg(r || { state: "stopped" });
    };

    const readDbgVar = async () => {
      if (!dbg || !dbg.token) return;
      const name = ((x("dvar") && x("dvar").value) || "").trim();
      if (!name) return toast("先写变量名（当前帧里的参数／局部变量）", true);
      const box = x("dvarout");
      if (box) box.textContent = "读取中…";
      let r;
      try { r = await api("/api/db-debug/value", { token: dbg.token, name }); }
      catch (e) { r = { ok: false, error: "接口没通：" + ((e && e.message) || e) }; }
      if (!m2.isConnected || !box) return;
      box.innerHTML = r && r.ok
        ? `<b>${esc(name)}</b> = <code>${esc(r.value == null ? "NULL" : String(r.value))}</code>`
        : `<span class="sq-err">${esc((r && r.error) || "没读到")}</span>`;
    };

    const runDbgTrace = async () => {
      if (!dbg) return;
      const box = x("dtres");
      if (!box) return;
      box.innerHTML = `<div class="empty mt">跟踪执行中…（真调用一次；结束后回滚）</div>`;
      let r;
      try {
        r = await api("/api/db-debug/trace", { envId: S.envId, sql: dbg.inv.sql, values: dbg.inv.values,
          outParams: dbg.inv.outParams, isProcedure: dbg.inv.callStyle !== "select" });
      } catch (e) {
        r = { ok: false, error: "接口没通（/api/db-debug/trace）：" + ((e && e.message) || e) };
      }
      if (!m2.isConnected) return;
      let h = `<div class="cs-dbg-trace-h"><b>跟踪执行</b> <span class="muted">${esc((r && r.channel) || "")}`
        + `${r && r.latencyMs != null ? " · " + r.latencyMs + "ms" : ""}</span></div>`;
      if (!r || !r.ok) {
        h += `<div class="result-fail mt"><b>没跑成：</b>${esc((r && r.error) || "后端没回原因")}</div>`;
      } else {
        h += `<div class="cs-state mt"><b style="color:var(--green)">调用完成</b><span>调用后已回滚（对象内部自己 COMMIT 的挡不住）</span></div>`;
        if ((r.output || []).length) h += `<label class="f mt">DBMS_OUTPUT（${r.output.length} 行）</label><pre class="cs-dbg-pre">${esc(r.output.join("\n"))}</pre>`;
        if ((r.warnings || []).length) h += `<label class="f mt">告警（${r.warnings.length} 条）</label><pre class="cs-dbg-pre">${esc(r.warnings.join("\n"))}</pre>`;
        if ((r.backtrace || []).length) h += `<label class="f mt">库给的报错回溯</label><pre class="cs-dbg-pre">${esc(r.backtrace.join("\n"))}</pre>`;
        if ((r.columns || []).length) h += `<div class="mt">${execTbl(r.columns, r.rows)}</div>`;
        else h += `<div class="mt">这一趟没回结果集${r.updateCount >= 0 ? "（影响行数 " + r.updateCount + "）" : ""}</div>`;
        (r.outCursors || []).forEach(c => {
          h += `<label class="f mt">出参游标 ${esc(c.name)}（第 ${c.slot} 个 ?）· ${(c.rows || []).length} 行</label>` + execTbl(c.columns, c.rows);
        });
        if (!(r.output || []).length && !(r.warnings || []).length)
          h += `<div class="muted mt" style="font-size:12px">这家库这趟没吐输出／告警（不是没执行）。</div>`;
      }
      box.innerHTML = h;
    };

    /**
     * 没带调试信息（Oracle PLSQL_DEBUG=FALSE）时的恒显面板：说清「为什么直接就过去了」，
     * 给出确切的重编译语句，只有用户点按钮才会执行；编译成后自动再开一次调试。
     * 不把它塞进状态格：状态格一行放不下，而且要让人一眼看到 DDL 和按钮。
     */
    const showNoDebug = r => {
      const st = x("dstate");
      if (st) {
        st.className = "cs-dbg-state st-error";
        st.innerHTML = `<div><span class="cs-dbg-dot"></span><b>没启动：这个对象没带调试信息</b></div>`
          + `<div class="muted" style="font-size:11px;margin-top:3px">对象没执行，也没有哪一行被跑过</div>`;
      }
      const box = x("dres");
      if (!box) return;
      box.innerHTML = `<div class="cs-dbg-nodbg">
          <div><b>为什么点「开始调试」直接就过去了：</b>${esc(r.error || "")}</div>
          <label class="f mt">编译调试版的语句（只加调试信息，不改源码；点下面按钮才会执行）</label>
          <pre class="cs-dbg-pre">${esc(r.ddl || "")}</pre>
          <div class="mt" style="display:flex;gap:8px;align-items:center;flex-wrap:wrap">
            <button type="button" data-x="dfixdbg">🛠 编译调试版并重试</button>
            <span class="muted" style="font-size:12px">需要这个对象的 ALTER 权限；编译好会自动再开一次调试。</span>
          </div>
          <div class="muted" style="font-size:12px;margin-top:5px" data-x="dfixmsg"></div>
        </div>`;
      const b = box.querySelector('[data-x="dfixdbg"]');
      if (!b) return;
      b.onclick = async () => {
        if (!dbg) return;
        const msg = box.querySelector('[data-x="dfixmsg"]');
        b.disabled = true;
        b.textContent = "正在编译…";
        let c;
        try {
          c = await api("/api/db-debug/compile-debug", { envId: S.envId,
            program: { owner: meta.owner || "", pkg: meta.pkg || "", name: meta.name || "", kind: meta.kind || "" } });
        } catch (e) {
          c = { ok: false, error: "接口没通（/api/db-debug/compile-debug）：" + ((e && e.message) || e) };
        }
        if (!dbg || !m2.isConnected) return;
        if (!c || !c.ok) {
          b.disabled = false;
          b.textContent = "🛠 编译调试版并重试";
          if (msg) msg.innerHTML = `<span class="sq-err">${esc((c && c.error) || "后端没回原因")}</span>`
            + (c && c.ddl ? `<div style="margin-top:3px">执行的是：<code>${esc(c.ddl)}</code></div>` : "");
          return;
        }
        // 编译成了：把它当作新一轮开始（旧面板由 startDbg 的成功结果覆盖／清空）
        b.textContent = "已编译，正在重新开始…";
        box.innerHTML = "";
        await startDbg();
      };
    };

    const startDbg = async () => {
      if (!dbg || dbg.token) return;
      const btn = x("dstart");
      if (btn) { btn.disabled = true; btn.textContent = "正在挂上…"; }
      let r;
      try {
        r = await api("/api/db-debug/start", {
          envId: S.envId, sql: dbg.inv.sql, values: dbg.inv.values, outParams: dbg.inv.outParams,
          program: { owner: meta.owner || "", pkg: meta.pkg || "", name: meta.name || "", kind: meta.kind || "" },
          breaks: [...(dbg.pending || [])],
        });
      } catch (e) {
        r = { ok: false, error: "接口没通（/api/db-debug/start）：" + ((e && e.message) || e) };
      }
      if (btn) { btn.disabled = false; btn.textContent = "🐞 开始调试"; }
      if (!m2.isConnected || !dbg) {
        if (r && r.token) api("/api/db-debug/stop", { token: r.token }).catch(() => { });
        return;
      }
      if (r && r.noDebugInfo) return showNoDebug(r);
      if (!r || !r.ok) return applyDbg(r || { ok: false, error: "后端没回话" });
      dbg.token = r.token;
      dbg.pending.clear();
      applyDbg(r);
      if (r.state === "running") pollDbgState();
    };

    const openDbg = async () => {
      if (x("dbgwrap")) { x("dbgwrap").scrollIntoView({ block: "nearest" }); return; }
      const inv = buildInvocation();
      if (inv.why) return toast(inv.why, true);
      const pane = document.createElement("div");
      pane.className = "cs-dbg";
      pane.setAttribute("data-x", "dbgwrap");
      pane.innerHTML = `
        <div class="cs-dbg-head">
          <span class="cs-dbg-cap" data-x="dcap">正在探能力…</span>
          <span class="muted" data-x="dcapnote" style="font-size:12px;max-width:620px"></span>
          <span style="flex:1"></span>
          <label class="cs-dbg-follow" title="停在栈上别的程序（另一个函数／包）时，自动切到那一段的源码；断点仍只认调试对象">
            <input type="checkbox" data-x="dfollow" checked>跟随当前帧</label>
          <button type="button" data-x="dtrace">▶ 跟踪执行</button>
          <button type="button" data-x="dstart" disabled title="能力探完之后才放开">🐞 开始调试</button>
          <button type="button" data-x="dback">↩ 返回参数</button>
        </div>
        <div class="cs-dbg-warn">调试／跟踪都会真调用这个对象（参数就是上面那份）；调用后回滚，对象内部自己 COMMIT 的挡不住。</div>
        <div class="cs-dbg-main">
          <div class="cs-dbg-srccol">
            <div class="cs-dbg-srcbar" data-x="dbar" hidden></div>
            <div class="cs-dbg-src" data-x="dsrc"></div>
          </div>
          <aside class="cs-dbg-side">
            <div class="cs-dbg-state st-idle" data-x="dstate"><div><span class="cs-dbg-dot"></span><b>未开始</b></div></div>
            <div class="cs-dbg-ctrl" data-x="dctrl">
              <button type="button" data-dcmd="continue" disabled title="跑到下一个断点">继续</button>
              <button type="button" data-dcmd="step" disabled title="单步越过">单步</button>
              <button type="button" data-dcmd="into" disabled title="步入子程序">步入</button>
              <button type="button" data-dcmd="out" disabled title="跳出当前子程序">跳出</button>
              <button type="button" data-dcmd="stop" disabled title="中止这一趟并收掉会话">■ 停止</button>
            </div>
            <div class="cs-dbg-bps" data-x="dbps"></div>
            <div class="cs-dbg-var"><input data-x="dvar" placeholder="变量名（Oracle）" spellcheck="false" autocomplete="off">
              <button type="button" data-x="dvarread" disabled>读值</button></div>
            <div data-x="dvarout" class="muted" style="font-size:12px;margin-top:4px;word-break:break-all"></div>
            <div data-x="dout"></div>
          </aside>
        </div>
        <div data-x="dres"></div>
        <div data-x="dtres"></div>`;
      bodyEl.parentNode.insertBefore(pane, bodyEl);
      bodyEl.style.display = "none";
      dbg = { inv, token: null, caps: null, source: null, pending: new Set(), last: null, canceled: false, polling: false,
        objSource: null, objUnit: null, srcCache: new Map(), viewUnit: null, viewKey: null, follow: true,
        viewSeq: 0, loadingKey: null };
      // 关掉整个对话框（✕／点遮罩）时把后台会话收掉
      const mo = new MutationObserver(() => {
        if (m2.isConnected) return;
        mo.disconnect();
        if (!dbg) return;
        const t = dbg.token;
        dbg.canceled = true;
        dbg = null;
        if (t) api("/api/db-debug/stop", { token: t }).catch(() => { });
      });
      mo.observe(document.body, { childList: true });
      x("dback").onclick = () => {
        if (dbg && dbg.token) {
          const t = dbg.token;
          dbg.canceled = true;
          dbg.token = null;
          api("/api/db-debug/stop", { token: t }).catch(() => { });
        }
        dbg = null;
        pane.remove();
        bodyEl.style.display = "";
        const res = x("res");
        if (res) res.innerHTML = "";
        x("prev") && x("prev").focus();
      };
      x("dstart").onclick = startDbg;
      x("dtrace").onclick = runDbgTrace;
      x("dvarread").onclick = readDbgVar;
      x("dvar").addEventListener("keydown", e => {
        if (e.key === "Enter") { e.preventDefault(); readDbgVar(); }
      });
      x("dctrl").addEventListener("click", e => {
        const b = e.target.closest("[data-dcmd]");
        if (!b || b.disabled) return;
        if (b.dataset.dcmd === "stop") stopDbg(); else sendDbgControl(b.dataset.dcmd);
      });
      x("dfollow").onchange = e => {
        if (!dbg) return;
        dbg.follow = !!e.target.checked;
        if (dbg.follow) frameViewSync(dbg.last); else paintDbgBar(dbg.last);
      };
      x("dbar").addEventListener("click", e => {
        const b = e.target.closest("[data-dbar]");
        if (!b || !dbg) return;
        if (b.dataset.dbar === "frame") {
          const fu = pausedFrameOf(dbg.last);
          if (fu) loadFrameView(fu, true);
          return;
        }
        if (b.dataset.dbar === "obj") {
          // 退回调试对象＝不再跟着帧跑（勾选框会照实反映，想再跟随就重新勾上）
          dbg.follow = false;
          if (x("dfollow")) x("dfollow").checked = false;
          if (dbg.objSource) setDbgView(dbg.objSource, dbg.objUnit); else loadObjSource(false);
        }
      });
      x("dsrc").addEventListener("click", async e => {
        const retry = e.target.closest("[data-dsrc]");
        if (retry && retry.dataset.dsrc === "retry" && dbg) {
          if (!dbg.viewUnit || sameUnit(dbg.viewUnit, dbg.objUnit)) loadObjSource(true);
          else loadFrameView(dbg.viewUnit, true);
          return;
        }
        if (!e.target.closest(".cs-dbg-gut") || !dbg || !dbg.caps || !(dbg.caps.step || {}).ok) return;
        const lineEl = e.target.closest(".cs-dbg-line");
        const line = lineEl ? Number(lineEl.dataset.line) : 0;
        if (!line) return;
        // 断点行号只对调试对象自己的源码成立；在栈上别的单元的页上点了，绝不能把它的行号设到对象身上
        if (dbg.viewUnit && dbg.objUnit && !sameUnit(dbg.viewUnit, dbg.objUnit))
          return toast(`断点只能设在调试对象 ${unitLabel(dbg.objUnit)} 上；现在看的是 ${unitLabel(dbg.viewUnit)}（栈上的另一段），点【回到调试对象】再设`, true);
        if (!dbg.token) {
          if (dbg.pending.has(line)) dbg.pending.delete(line); else dbg.pending.add(line);
          paintDbgSource(dbg.last);
          return;
        }
        if (dbg.last && dbg.last.state !== "paused") return toast("只能停在某一行时改断点", true);
        const has = ((dbg.last && dbg.last.breakpoints) || []).some(b => b.line === line);
        let r;
        try { r = await api("/api/db-debug/control", { token: dbg.token, cmd: has ? "unbreak" : "break", line }); }
        catch (err) { r = { ok: false, error: "接口没通：" + ((err && err.message) || err) }; }
        if (!m2.isConnected) return;
        if (!r || !r.ok) return toast((r && r.error) || "改断点没成", true);
        applyDbg(r);
      });

      let caps;
      try { caps = await api(`/api/db-debug/caps?envId=${encodeURIComponent(S.envId)}`); }
      catch (e) { caps = { ok: false, error: "接口没通（/api/db-debug/caps）：" + ((e && e.message) || e) }; }
      if (!m2.isConnected || !dbg) return;
      if (!caps || !caps.ok) {
        x("dcap").className = "cs-dbg-cap no";
        x("dcap").textContent = "能力没探到";
        x("dcapnote").textContent = (caps && caps.error) || "后端没回 ok";
        paintDbgSource(null);
        return;
      }
      dbg.caps = caps;
      const stepOk = !!(caps.step && caps.step.ok);
      x("dcap").className = "cs-dbg-cap " + (stepOk ? "ok" : "no");
      x("dcap").textContent = stepOk ? "✔ 单步可用 · " + (caps.engine || "") : "单步不可用 · " + (caps.engine || "");
      x("dcapnote").textContent = stepOk
        ? ((caps.step.how || "DBMS_DEBUG") + (caps.step.version ? " " + caps.step.version : ""))
        : ((caps.step && caps.step.reason) || "");
      x("dstart").style.display = stepOk ? "" : "none";
      x("dstart").disabled = !stepOk;
      x("dstart").title = stepOk ? "" : "这家库没有服务端单步协议，走【跟踪执行】";
      if (!(caps.variables && caps.variables.ok)) {
        x("dvar").disabled = true;
        x("dvarread").disabled = true;
        x("dvar").placeholder = "这家库不读变量";
        x("dvar").title = (caps.variables && caps.variables.reason) || "";
      }
      if (caps.trace && caps.trace.note) x("dtrace").title = caps.trace.note;
      paintDbgSource(null);
      if (stepOk) await loadObjSource(false);
    };

    x("dbg").onclick = openDbg;
    if (opts.debug) openDbg();
  };

  /** 右键菜单：过程／函数／包里的子程序都能从这儿执行；不是 Oracle／达梦时那一项灰着并写清原因。 */
  let ctx = null;
  const ctxClose = () => {
    if (!ctx) return;
    if (ctx.__cleanup) ctx.__cleanup();
    ctx.remove(); ctx = null;
  };
  const ctxOpen = (ev, type, k, it, meta) => {
    ev.preventDefault();
    ctxClose();
    const oracleDm = /^(oracle|dm|dameng)$/i.test(String(S.dbType || ""));
    const items = [];
    if (type === "sub") {
      items.push(`<div class="cs-ctx-it ${oracleDm ? "" : "dis"}" data-ctx="exec">▶ 执行…${oracleDm ? "" : `<span class="cs-ctx-why">只对 Oracle／达梦做过</span>`}</div>`);
      items.push(`<div class="cs-ctx-it" data-ctx="dbg">🐞 调试…<span class="cs-ctx-why">Oracle／达梦可单步</span></div>`);
      items.push(`<div class="cs-ctx-it" data-ctx="ins">↩ 插名字到光标处</div>`);
    } else {
      const canExec = k.key === "PROCEDURE" || k.key === "FUNCTION";
      if (canExec) {
        items.push(`<div class="cs-ctx-it ${oracleDm ? "" : "dis"}" data-ctx="exec">▶ 执行…${oracleDm ? "" : `<span class="cs-ctx-why">只对 Oracle／达梦做过</span>`}</div>`);
        items.push(`<div class="cs-ctx-it" data-ctx="dbg">🐞 调试…<span class="cs-ctx-why">Oracle／达梦可单步</span></div>`);
      }
      items.push(`<div class="cs-ctx-it" data-ctx="ins">↩ 插名字到光标处</div>`);
      if (k.source || k.key === "JOB") items.push(`<div class="cs-ctx-it" data-ctx="preview">👁 预览源码</div>`);
      if (k.shape) items.push(`<div class="cs-ctx-it" data-ctx="shape">🪜 看结构</div>`);
      if (k.key === "PACKAGE" || k.key === "PACKAGE_BODY") {
        items.push(`<div class="cs-ctx-sep"></div><div class="cs-ctx-it" data-ctx="pkg">${S.openPkg.has(pkgKey(k, it)) ? "▾ 收起子程序" : "▸ 展开子程序"}</div>`);
      }
    }
    if (!items.length) return;
    const box = document.createElement("div");
    box.className = "cs-ctx";
    box.innerHTML = items.join("");
    document.body.appendChild(box);
    const w = box.offsetWidth, h = box.offsetHeight;
    box.style.left = Math.max(4, Math.min(ev.clientX, innerWidth - w - 8)) + "px";
    box.style.top = Math.max(4, Math.min(ev.clientY, innerHeight - h - 8)) + "px";
    ctx = box;
    const onDown = e => { if (ctx && !ctx.contains(e.target)) ctxClose(); };
    const onKey = e => { if (e.key === "Escape") ctxClose(); };
    document.addEventListener("mousedown", onDown, true);
    document.addEventListener("keydown", onKey, true);
    box.__cleanup = () => {
      document.removeEventListener("mousedown", onDown, true);
      document.removeEventListener("keydown", onKey, true);
    };
    box.addEventListener("mousedown", e => e.stopPropagation());
    box.addEventListener("click", async e => {
      const hit = e.target.closest("[data-ctx]");
      if (!hit || hit.classList.contains("dis")) return;
      const act = hit.dataset.ctx;
      ctxClose();
      if (act === "exec") return execOne(meta);
      if (act === "dbg") return execOne(meta, { debug: true });
      if (act === "ins") return insertName(meta, false);
      if (act === "preview") return previewOne(k, it);
      if (act === "shape") {
        m.remove();
        csShapeOpen(S.envId, S.envName, qualify(it), "对象浏览里的 " + qualify(it), it.owner);
        return;
      }
      if (act === "pkg") return togglePkg(k, it);
    });
  };

  const primary = async (k, it) => {
    if (k.key === "JOB") {
      if (!it.body) return say(`「${qualify(it)}」的定义是空的（ALL_JOBS.WHAT 没回内容）`, true);
      if (dock) { sqOpenObjTab(it.body, "JOB " + qualify(it), S.envId); return; }
      const ok = await csPullSourceIntoEditor(it.body, "JOB " + qualify(it));
      if (ok) m.remove();
      return;
    }
    if (k.source) return takeSource(k, it);
    if (k.shape) {
      m.remove();
      csShapeOpen(S.envId, S.envName, qualify(it), "对象浏览里的 " + qualify(it), it.owner);
      return;
    }
    insertName(it, true);
  };

  /** ⟳ 没通过时把原因摊开：STATUS + ALTER 原话 + ALL_ERRORS 逐条（行/列/属性/消息），不再只留一句「仍是红底」。 */
  const showRecompileFail = (label, r, st) => {
    const errs = Array.isArray(r.errors) ? r.errors : [];
    const capped = errs.length >= 30 ? "；到防呆阀截断了，只给前 30 条" : "";
    const mm = modal(`<h3>重新编译没通过：${esc(label)}</h3>
      <div class="mb">STATUS：<b>${esc(st || "没有状态回话")}</b>${r.sql ? `；实际发给库：<code>${esc(r.sql)}</code>` : ""}</div>
      ${r.error ? `<div class="mb" style="white-space:pre-wrap">库在 ALTER 那一步回的原话：<b>${esc(r.error)}</b></div>` : ""}
      ${errs.length
        ? `<div class="os-how">库里这个对象的编译错误（ALL_ERRORS）共 ${errs.length} 条${capped}，行号按库里存的原文数：</div>
           <div class="tbl-scroll"><table><tr><th style="width:56px">行</th><th style="width:56px">列</th>
           <th style="width:110px">属性</th><th>消息</th></tr>
           ${errs.map(e => `<tr><td>${Number(e.line) || ""}</td><td>${Number(e.position) || ""}</td>
             <td>${esc(e.attribute || "")}</td><td class="wrap">${esc(e.text || "")}</td></tr>`).join("")}</table></div>`
        : (r.errorsNote
          ? `<div class="os-how">没拿到错误明细——${esc(r.errorsNote)}</div>`
          : `<div class="os-how">字典里按这个名字没查出编译错误（0 条）——原因以上面库的原话为准。</div>`)}
      <div class="actions"><button class="ghost" data-re-close>关上</button></div>`);
    mm.querySelector("[data-re-close]").onclick = () => mm.remove();
  };

  /** ⟳ 重新编译（原来的 ✕ 位）：向库里发 ALTER … COMPILE，再按 ALL_OBJECTS.STATUS 看结果。
      不管成败都把这一档回库重取一次——通过＝名字底色恢复、⟳ 消失；没通过＝仍是红底，并弹屏列出编译错误。 */
  const recompileOne = async (k, it, btn) => {
    const label = qualify(it);
    if (btn && btn.disabled) return;
    if (btn) { btn.disabled = true; btn.textContent = "…"; }
    let r;
    try {
      r = await api("/api/db-metadata/recompile",
        { envId: S.envId, kind: k.key, owner: it.owner || "", name: it.name }, null, { progress: true });
    } catch (e) {
      r = { ok: false, error: "接口不通（/api/db-metadata/recompile）：" + ((e && e.message) || e) };
    }
    if (btn) { btn.disabled = false; btn.textContent = "⟳"; }
    if (!m.isConnected) return;
    if (!r || !r.ok) { toast(`「${label}」没重新编译成：${(r && r.error) || "后端没回 ok"}`, true); return; }
    const st = String(r.status || "").toUpperCase();
    const valid = st === "VALID";
    if (valid) toast(`「${label}」重新编译通过（VALID）：这一行已刷新，名字底色恢复`);
    else showRecompileFail(label, r, st);
    await loadKind(k.key, true);       // 状态、底色、⟳ 一起按库里最新的一份画
  };

  /** 行元素 → 这一行对应的类别与对象（两种点击通路共用一个解析，不各写一份匹配）。 */
  const pickItem = el => {
    const k = kindOf(el.dataset.bKind);
    const d = S.data[el.dataset.bKind];
    const it = ((d && d.items) || []).find(x => String(x.name) === el.dataset.bName
      && String(x.owner || "") === el.dataset.bOwner);
    return (k && it) ? { k, it } : null;
  };

  /** 单击只选中：清掉别的行的高亮，把这一行以及它的上层节点（类别／属主／包）都标上；
      S.sel 记着，重绘后照旧亮着（重绘时按 selInfo 规则重新标）。 */
  const selOnly = (el, key) => {
    S.sel = key || "";
    const tree = q("tree");
    tree.querySelectorAll(".sel,.sel-path").forEach(x => x.classList.remove("sel", "sel-path"));
    if (!el) return;
    el.classList.add("sel");
    if (el.classList.contains("cs-brow-cat")) return;
    const mark = x => { if (x && x.classList && (x.classList.contains("cs-brow-cat") || x.classList.contains("cs-brow-own") || x.classList.contains("cs-brow-it"))) x.classList.add("sel-path"); };
    const body = el.closest(".cs-brow-body");
    if (body && body.previousElementSibling) mark(body.previousElementSibling);
    if (el.classList.contains("cs-brow-own")) return;
    const mems = el.classList.contains("cs-brow-sub") ? el.closest(".cs-brow-mems") : null;
    const base = mems || el;
    const prev = base.previousElementSibling;
    if (mems && prev && prev.classList.contains("cs-brow-it")) mark(prev);   // 点包内子程序：外层包这一行也变深
    let s = prev;
    while (s) {
      if (s.classList.contains("cs-brow-own")) { mark(s); break; }
      s = s.previousElementSibling;
    }
  };

  q("tree").addEventListener("click", async e => {
    const more = e.target.closest("[data-b-kind][data-b-owner].cs-brow-more");
    if (more) {
      const ok = more.dataset.bKind + "|" + more.dataset.bOwner;
      S.limit[ok] = (S.limit[ok] || 200) + 200;
      paint();
      return;
    }
    // 包里的子程序行：单击只选中；▶＝执行…；↩＝插三段限定名
    const subEl = e.target.closest(".cs-brow-sub");
    if (subEl) {
      const meta = memMetaOf(subEl);
      const act = e.target.closest("[data-b-act]");
      if (act && act.dataset.bAct === "exec") { e.stopPropagation(); execOne(meta); return; }
      if (act && act.dataset.bAct === "dbg") { e.stopPropagation(); execOne(meta, { debug: true }); return; }
      if (act && act.dataset.bAct === "ins") { e.stopPropagation(); insertName(meta, false); return; }
      const subKey = subEl.dataset.hitPkg
        ? "hit:" + (subEl.dataset.mOwner || "") + "|" + (subEl.dataset.mPkg || "") + "|" + (subEl.dataset.mName || "")
        : "sub:" + (subEl.dataset.mCat || "") + "|" + (subEl.dataset.mOwner || "") + "|" + (subEl.dataset.mPkg || "") + "|" + (subEl.dataset.mName || "");
      selOnly(subEl, subKey);
      return;
    }
    const itEl = e.target.closest(".cs-brow-it");
    if (itEl) {
      const hit = pickItem(itEl);
      if (!hit) return;
      const car = e.target.closest("[data-b-pkg-toggle]");
      if (car) { e.stopPropagation(); togglePkg(hit.k, hit.it); return; }
      const act = e.target.closest("[data-b-act]");
      if (act && act.dataset.bAct === "recompile") { e.stopPropagation(); recompileOne(hit.k, hit.it, act); return; }
      if (act && act.dataset.bAct === "ins") { e.stopPropagation(); insertName(hit.it, false); return; }
      if (act && act.dataset.bAct === "exec") {
        e.stopPropagation();
        execOne({ owner: hit.it.owner || "", pkg: "", name: hit.it.name, kind: hit.k.key });
        return;
      }
      if (act && act.dataset.bAct === "dbg") {
        e.stopPropagation();
        execOne({ owner: hit.it.owner || "", pkg: "", name: hit.it.name, kind: hit.k.key }, { debug: true });
        return;
      }
      if (act && act.dataset.bAct === "preview") { e.stopPropagation(); previewOne(hit.k, hit.it); return; }
      if (act && act.dataset.bAct === "shape") {
        e.stopPropagation(); m.remove();
        csShapeOpen(S.envId, S.envName, qualify(hit.it), "对象浏览里的 " + qualify(hit.it), hit.it.owner);
        return;
      }
      // 单点只选中（与 DBeaver 一样先看准再动手）：真正灌语句框／看结构是双击
      selOnly(itEl, "it:" + hit.k.key + "|" + (hit.it.owner || "") + "|" + hit.it.name);
      return;
    }
    const own = e.target.closest(".cs-brow-own");
    if (own) {
      // 单击只选中，不改展开状态；双击才展开／收起（也是「单击不加载」的那一条）
      selOnly(own, "own:" + own.dataset.bKind + "|" + own.dataset.bOwner);
      return;
    }
    const cat = e.target.closest(".cs-brow-cat");
    if (cat && !cat.classList.contains("na") && cat.dataset.bCat) {
      // 单击只选中，不问库；双击才展开并加载（大库上单击发请求＝手滑就卡一下）
      selOnly(cat, "cat:" + cat.dataset.bCat);
    }
  });

  // 双击才是「动手」：类别／属主行＝展开收起（展开时取一次），对象行＝灌源码／发作业定义／开结构／插名字。
  // 包行上的 ▸／▾ 仍是单击展开（那颗是明写的开关，不抢它的双击）。
  q("tree").addEventListener("dblclick", async e => {
    if (e.target.closest("[data-b-act]")) return;
    if (e.target.closest("[data-b-pkg-toggle]")) return;
    const subEl = e.target.closest(".cs-brow-sub");
    if (subEl) {
      if (subEl.dataset.hitPkg) { const d = memMetaOf(subEl); await openPkgHit({ owner: d.owner, pkg: d.pkg, name: d.name }); return; }
      await execOne(memMetaOf(subEl)); return;
    }
    const itEl = e.target.closest(".cs-brow-it");
    if (itEl) {
      const hit = pickItem(itEl);
      if (hit) {
        // 打开的这一行记成选中行，打开完还留在眼前（定位到刚打开的那个对象，不丢）
        selOnly(itEl, "it:" + hit.k.key + "|" + (hit.it.owner || "") + "|" + hit.it.name);
        await primary(hit.k, hit.it);
        if (itEl.isConnected) { try { itEl.scrollIntoView({ block: "nearest" }); } catch (err) { /* 滚动不到不算坏 */ } }
      }
      return;
    }
    const own = e.target.closest(".cs-brow-own");
    if (own) {
      const ok = own.dataset.bKind + "|" + own.dataset.bOwner;
      if (S.openOwn.has(ok)) S.openOwn.delete(ok); else S.openOwn.add(ok);
      S.sel = "own:" + ok;
      paint();
      return;
    }
    const cat = e.target.closest(".cs-brow-cat");
    if (cat && !cat.classList.contains("na") && cat.dataset.bCat && !String(cat.dataset.bCat).startsWith("__")) {
      const key = cat.dataset.bCat;
      S.sel = "cat:" + key;
      // 以眼前这一行到底开没开为准：过滤自动摊开的不在 openCat 里，双击照样能把它收起来
      if (cat.classList.contains("open")) {
        S.openCat.delete(key); S.fManual.add(key); paint(); return;
      }
      S.openCat.add(key); S.fManual.delete(key); paint();
      if (!S.data[key]) await loadKind(key, false);
    }
  });

  // 右键＝菜单：包里的子程序（执行／插名字）与普通对象行（执行／插名字／预览／看结构／展开收起）各摆各的
  q("tree").addEventListener("contextmenu", e => {
    const subEl = e.target.closest(".cs-brow-sub");
    if (subEl) {
      const d = memMetaOf(subEl);
      ctxOpen(e, "sub", null, null, { owner: d.owner, pkg: d.pkg, name: d.name, kind: d.kind });
      return;
    }
    const itEl = e.target.closest(".cs-brow-it");
    if (!itEl) return;
    const hit = pickItem(itEl);
    if (!hit) return;
    ctxOpen(e, "item", hit.k, hit.it, { owner: hit.it.owner || "", pkg: "", name: hit.it.name, kind: hit.k.key });
  });
  q("tree").addEventListener("scroll", ctxClose, true);

  const envSel = q("env");
  if (envSel) envSel.onchange = async () => {
    const e = csEnvs().find(x => String(x.id) === envSel.value);
    S.envId = Number(envSel.value);
    S.envName = e ? e.name : ("#" + S.envId);
    S.dbType = e ? (e.db_type_eff || "") : "";
    await loadKinds();
  };
  q("refresh").onclick = async () => {
    // 眼前摊开的有两种：用户手点的（openCat）＋过滤命中自动摊开的；两种都算「已展开」，一起重取
    const f = S.filter.trim().toLowerCase();
    const autoOpen = f ? S.kinds.filter(k => !S.fManual.has(k.key)
      && ((S.data[k.key] && S.data[k.key].items) || []).some(it => String(it.name).toLowerCase().includes(f)))
      .map(k => k.key) : [];
    const open = Array.from(new Set(Array.from(S.openCat).concat(autoOpen)));
    if (!open.length) return toast("还没有展开任何类别：先点开一档再点这一颗", true);
    for (const key of open) await loadKind(key, true);
    if (S.filter.trim()) sayFilterResult();   // 重取会清掉状态行：过滤还在就按新数据再报一次命中
    toast(`已回库重取 ${open.length} 个类别`);
  };
  q("collapse").onclick = () => {
    S.openCat.clear();
    if (S.filter.trim()) S.kinds.forEach(k => S.fManual.add(k.key));   // 过滤中按「收起」＝连自动摊开的也收
    paint();
  };
  // 关闭走弹屏右上角那个统一的 ✕（modal() 里已挂），这里不再单独绑底部按钮
  // 第 92 轮：过滤＝全类别一起找——过滤词一落，把还没取过的类别也用同一颗 catalog 接口补取回来
  // （一次最多 3 路并发；后端按「环境｜类别」缓存 10 分钟，重复搜不再回库）。取回一档就按命中自动摊开。
  let fTimer = 0;
  let autoLoadToken = 0;
  const filterNow = () => S.filter.trim().toLowerCase();
  /** 过滤的收尾话：命中几条、哪些类别没取到／还在取——只摆事实，不写口诀。 */
  const sayFilterResult = () => {
    const f = filterNow();
    if (!f) return;
    let total = 0, hitKinds = 0, failed = 0, loading = 0;
    S.kinds.forEach(k => {
      if (k.na) return;
      const d = S.data[k.key];
      if (!d || d.loading) { loading++; return; }
      if (d.error) { failed++; return; }
      const n = (d.items || []).filter(it => String(it.name).toLowerCase().includes(f)).length;
      if (n) { total += n; hitKinds++; }
    });
    const bits = [total ? `「${S.filter.trim()}」在 ${hitKinds} 个类别里共 ${total} 条`
      : `全部类别里没有名字含「${S.filter.trim()}」的对象`];
    if (failed) bits.push(`${failed} 个类别没取到`);
    if (loading) bits.push(`${loading} 个还在取`);
    const ph = S.pkgHits || {};
    if (ph.q === S.filter.trim()) {
      if (ph.loading) bits.push("包内子程序还在搜");
      else if (ph.error) bits.push("包内子程序没搜到：" + ph.error);
      else if ((ph.list || []).length) bits.push(`包内子程序 ${ph.list.length} 条`);
      else bits.push("包内子程序 0 条" + (ph.note ? `（${ph.note}）` : ""));
    }
    say(bits.join("；"));
  };
  let pkgHitToken = 0;
  /** 过滤时补搜「包体／包头里的过程名」：对象清单只到包名这一层，过程名不在里面就找不到，这条接口专按子程序名搜包。 */
  const loadPkgHits = async want => {
    const token = ++pkgHitToken;
    const w = String(want || "").trim();
    if (!w) { S.pkgHits = { q: "", loading: false, list: [], error: "", note: "", truncated: false }; return; }
    S.pkgHits = { q: w, loading: true, list: [], error: "", note: "", truncated: false };
    paint();
    let r;
    try {
      r = await api(`/api/db-metadata/package-member-search?envId=${encodeURIComponent(S.envId)}`
        + `&q=${encodeURIComponent(w)}&limit=200`);
    } catch (e) { r = { ok: false, error: "接口不通（/api/db-metadata/package-member-search）：" + ((e && e.message) || e) }; }
    if (!m.isConnected || token !== pkgHitToken || S.filter.trim() !== w) return;
    if (!r || !r.ok) {
      S.pkgHits = { q: w, loading: false, list: [], error: (r && r.error) || "后端没回 ok", note: "", truncated: false };
    } else {
      S.pkgHits = { q: w, loading: false, list: r.members || [], error: "", note: r.note || "",
        truncated: !!r.truncated, sourceLabel: r.sourceLabel || "" };
    }
    paint();
    sayFilterResult();   // 包内子程序那一位也在状态行里，回话到了再报一次
  };
  const ensureFilterLoaded = async token => {
    const want = S.filter.trim();
    if (!want) return;
    const queue = S.kinds.filter(k => !k.na && !S.data[k.key]);
    if (!queue.length) { sayFilterResult(); return; }
    say(`正在把还没展开的 ${queue.length} 个类别也取来一起找「${want}」…`);
    const worker = async () => {
      while (queue.length && token === autoLoadToken && S.filter.trim() === want) {
        const k = queue.shift();
        if (!S.data[k.key]) await loadKind(k.key, false, true);   // quiet：批量补取不改写状态行
      }
    };
    await Promise.all([worker(), worker(), worker()]);
    if (token !== autoLoadToken || S.filter.trim() !== want) return;   // 期间又改了词／换了环境：这一轮作废
    sayFilterResult();
  };
  const applyFilter = () => {
    const next = q("q").value || "";
    if (next !== S.filter) S.fManual.clear();   // 换了过滤词：上一轮手动收起的作废，命中重新自动摊开
    S.filter = next;
    paint();
    if (!S.filter.trim()) {
      pkgHitToken++;
      S.pkgHits = { q: "", loading: false, list: [], error: "", note: "", truncated: false };
      say(""); return;
    }
    ensureFilterLoaded(++autoLoadToken);
    loadPkgHits(S.filter.trim());       // 包体／包头里面的过程名也要搜得到
  };
  q("q").oninput = () => {
    clearTimeout(fTimer);
    fTimer = setTimeout(applyFilter, 160);
  };
  // 过滤框里的 ✕：只清过滤词（不收起任何类别），树的展开状态回到用户手点的那一份
  const qClear = q("qclear");
  if (qClear) qClear.onclick = () => {
    autoLoadToken++;                 // 还没取回来的那一轮别再往树上画
    pkgHitToken++;
    S.pkgHits = { q: "", loading: false, list: [], error: "", note: "", truncated: false };
    q("q").value = "";
    S.filter = "";
    S.fManual.clear();
    say("");
    paint();
    q("q").focus();
  };
  // 给过程大纲行上的 ▶／🐞 用：执行／调试弹层（execOne）在对象浏览的闭包里，这里挂一个入口出去
  window.__sqExecOne = (meta, opts) => execOne(meta, opts);
  loadKinds();
}

/* 结果表头右键（第 90 轮）：把这一列的「字段名／类型／中文注释」按一行 Tab 分隔复制走——
   粘到 Excel 正好三列；没有注释就留空，不编。行号列没有这三样，右键不弹。 */
let csHdrCtx = null;
function csHdrCtxClose() {
  if (!csHdrCtx) return;
  if (csHdrCtx.__cleanup) csHdrCtx.__cleanup();
  csHdrCtx.remove();
  csHdrCtx = null;
}
function csHdrCtxOpen(ev, th) {
  ev.preventDefault();
  csHdrCtxClose();
  const box = document.createElement("div");
  box.className = "cs-ctx";
  box.innerHTML = `<div class="cs-ctx-it" data-hdr="copy" title="一行三列，Tab 分隔：粘到 Excel 正好分开；没有注释的那格留空">📋 复制字段名、类型、注释</div>`;
  document.body.appendChild(box);
  const w = box.offsetWidth, h = box.offsetHeight;
  box.style.left = Math.max(4, Math.min(ev.clientX, innerWidth - w - 8)) + "px";
  box.style.top = Math.max(4, Math.min(ev.clientY, innerHeight - h - 8)) + "px";
  csHdrCtx = box;
  const onDown = e => { if (csHdrCtx && !csHdrCtx.contains(e.target)) csHdrCtxClose(); };
  const onKey = e => { if (e.key === "Escape") csHdrCtxClose(); };
  const onScroll = () => csHdrCtxClose();
  document.addEventListener("mousedown", onDown, true);
  document.addEventListener("keydown", onKey, true);
  window.addEventListener("scroll", onScroll, true);
  box.__cleanup = () => {
    document.removeEventListener("mousedown", onDown, true);
    document.removeEventListener("keydown", onKey, true);
    window.removeEventListener("scroll", onScroll, true);
  };
  box.addEventListener("mousedown", e => e.stopPropagation());
  box.addEventListener("click", async e => {
    const hit = e.target.closest("[data-hdr]");
    if (!hit) return;
    csHdrCtxClose();
    const one = s => String(s || "").replace(/[\t\r\n]+/g, " ").trim();   // 注释里若有换行/Tab，也要守住「一行三列」
    const name = one(th.dataset.cn);
    const txt = [name, one(th.dataset.ct), one(th.dataset.cc)].join("\t");
    try {
      await navigator.clipboard.writeText(txt);
      toast(`已复制：${name}` + (one(th.dataset.ct) ? " · " + one(th.dataset.ct) : "") + (one(th.dataset.cc) ? " · " + one(th.dataset.cc) : ""));
    } catch (err) {
      // 非安全上下文（如用 IP 访问）没有 navigator.clipboard：退回 execCommand 老路
      const ta = document.createElement("textarea");
      ta.value = txt; ta.style.position = "fixed"; ta.style.opacity = "0";
      document.body.appendChild(ta); ta.select();
      let ok = false;
      try { ok = document.execCommand("copy"); } catch (ignore) { }
      ta.remove();
      toast(ok ? `已复制：${name}` : "复制失败：浏览器不让写剪贴板", !ok);
    }
  });
}
document.addEventListener("contextmenu", e => {
  const th = e.target && e.target.closest ? e.target.closest("#v-sqlconsole #csResult table.cs th[data-cn]") : null;
  if (!th) return;                       // 结果区之外、行号列、普通单元格都走各自原来的路
  csHdrCtxOpen(e, th);
});

/* 列头只摆字段名一行（第 89 轮）：类型与中文注释全部收进悬停说明——表头不再占两三行，
   字段名整条给全（不截断），列宽按名字长开。 */
function csTbl(cols, rows, notes, oc) {
  cols = cols || [];
  if (!cols.length) return `<div class="muted mt">库里没回列名（这条没有结果集）</div>`;
  const head = cols.map((c, i) => {
    const nz = (notes || [])[i] || {};
    const comment = (nz.comment || "").trim();
    const type = (nz.type || "").trim();
    const tip = `字段名：${c}\n类型：${type || "没取到"}\n中文注释：${comment || "没有"}${comment ? "" : "\n为什么没有：" + (nz.reason || "后端没回原因")}${nz.table ? "\n对上的表：" + nz.table + "." + nz.column : ""}`
      + `\n点击表头可按这一列排序：升序 → 降序 → 还原。`;
    return `<th data-cn="${esc(String(c))}" data-ct="${esc(type)}" data-cc="${esc(comment)}" data-tip="${esc(tip)}" onclick="csSortTbl(this)"><span class="cs-f">${esc(String(c))}</span><span class="cs-resize-handle"></span></th>`;
  }).join("");
  const body = (rows || []).map((row, ri) => `<tr data-rno="${ri + 1}"><td class="cs-rn">${ri + 1}</td>${(row || []).map((v, ci) =>
    cellTd(v, { col: cols[ci], row: ri + 1, oc })).join("")}</tr>`).join("");
  return `<div class="cs-scroll"><table class="cs"><tr><th class="cs-rn">#</th>${head}</tr>
    ${body || `<tr><td class="cs-rn">—</td><td colspan="${cols.length}" class="muted">结果集 0 行（列头与注释照给）</td></tr>`}</table></div>`;
}

/* 表头拖拽调列宽：每个 th 最右边一条 7px 的把手（.cs-resize-handle）。
   mousedown → 记下起始鼠标 X 与 th 当前 width；mousemove 改 th.style.width；mouseup 收尾。
   挂在 window 上，这样拖拽中鼠标移出表头也不会丢事件；每个 table 重画都能点到——因为 handle 是跟着 csTbl() 生成的。 */
window.addEventListener('mousedown', (e) => {
  const h = e.target.closest && e.target.closest('.cs-resize-handle');
  if (!h || !h.closest('#v-sqlconsole')) return;
  e.preventDefault();
  const th = h.closest('th');
  const table = h.closest('table.cs');
  if (!th || !table) return;
  table.classList.add('resizing');
  const ths = Array.from(table.rows[0].cells);
  const idx = ths.indexOf(th);
  if (idx < 0) { table.classList.remove('resizing'); return; }
  const startX = e.clientX;
  const startW = th.getBoundingClientRect().width;
  // 最小宽度 40px，防止拖到看不见
  const MIN_W = 40;
  const onMove = (ev) => {
    const dx = ev.clientX - startX;
    th.style.width = Math.max(MIN_W, startW + dx) + 'px';
    th.style.minWidth = th.style.width;
  };
  const onUp = () => {
    table.classList.remove('resizing');
    window.removeEventListener('mousemove', onMove);
    window.removeEventListener('mouseup', onUp);
  };
  window.addEventListener('mousemove', onMove);
  window.addEventListener('mouseup', onUp);
});

/** 点表头排序（第 75 轮返工）：一次升序、二次降序、三次还原原序。NULL 恒排最后；
 *  整列都是纯数字就按数值排，否则按本地化文本排（numeric 让 "15" 排在 "4" 后面）。
 *  排序直接搬 DOM 行：截断显示、悬停看全、「这一格」面板的点击出口全都原样跟着走，不重画；
 *  行号列跟着新顺序重编。只对真数据行动手——「结果集 0 行」占位那行没有 cs-cell，永远不参与。 */
function csSortTbl(th) {
  const table = th.closest("table.cs");
  if (!table || th.classList.contains("cs-rn")) return;
  const trs = Array.from(table.rows);
  const ths = Array.from(trs[0].cells);
  const idx = ths.indexOf(th);
  if (idx < 1) return;
  const dir = th.dataset.sort === "asc" ? "desc" : th.dataset.sort === "desc" ? "" : "asc";
  ths.forEach(t => { delete t.dataset.sort; const s = t.querySelector(".cs-sort"); if (s) s.remove(); });
  const body = trs.slice(1).filter(tr => tr.querySelector("td.cs-cell, td.nullv"));
  if (dir) {
    th.dataset.sort = dir;
    const mk = document.createElement("span");
    mk.className = "cs-sort";
    mk.textContent = dir === "asc" ? " ▲" : " ▼";
    th.appendChild(mk);
    const numRe = /^\s*[+-]?(\d+(\.\d*)?|\.\d+)([eE][+-]?\d+)?\s*$/;
    const allNum = body.every(tr => tr.cells[idx].classList.contains("nullv") || numRe.test(tr.cells[idx].textContent));
    const coll = new Intl.Collator("zh", { numeric: true, sensitivity: "base" });
    body.sort((a, b) => {
      const av = a.cells[idx], bv = b.cells[idx];
      const an = av.classList.contains("nullv"), bn = bv.classList.contains("nullv");
      if (an && bn) return 0;
      if (an) return 1;                    // NULL 不是一个值：升序降序都压到最后，不掺在数里
      if (bn) return -1;
      const x = av.textContent, y = bv.textContent;
      const c = allNum ? (parseFloat(x.trim()) - parseFloat(y.trim())) : coll.compare(x, y);
      return dir === "asc" ? c : -c;
    });
  } else {
    body.sort((a, b) => (Number(a.dataset.rno) || 0) - (Number(b.dataset.rno) || 0));   // 还原＝按库里回的原始行序
  }
  body.forEach(tr => table.appendChild(tr));
  body.forEach((tr, i) => { const rn = tr.cells[0]; if (rn && rn.classList.contains("cs-rn")) rn.textContent = i + 1; });
}

/* ==================== 执行留痕（结果区那颗「全部直测记录」） ==================== */
async function openRuns(opts, title) {
  const r = await api("/api/sq/runs?limit=50");
  if (!r || r.ok === false) return toast("执行记录没读到：" + ((r && r.error) || "接口没回"), true);
  const runs = r.runs || [];
  const rows = runs.map(x => {
    const sql = String(x.sql || "");
    return `<tr>
      <td>#${x.id}</td>
      <td>${esc(csEnvLabel(x.env_id))}</td>
      <td>${x.ok ? badge("成功", "green") : badge("失败", "red")}</td>
      <td>${x.rows == null ? "—" : x.rows}</td>
      <td>${x.latency_ms == null ? "—" : x.latency_ms + "ms"}</td>
      <td class="wrap" style="font-size:12px">${esc(sql.length > 160 ? sql.slice(0, 160) + "…" : sql)}</td>
      <td class="wrap" style="font-size:12px;color:var(--err)">${esc(x.error || "")}</td>
      <td class="muted" style="white-space:nowrap">${x.created_at == null ? "" : fmtLocal(new Date(Number(x.created_at)))}</td></tr>`;
  }).join("");
  modal(`<h3>📜 ${esc(title || "SQL 台执行记录")}</h3>
    <div class="muted mb">平台库 sq_runs 里最近 ${runs.length} 条：成功与失败都留痕，语句按执行时原文存（这里截断显示，原文仍在库里）。</div>
    ${runs.length ? `<div class="tbl-scroll"><table class="tb"><tr><th>#</th><th>数据源</th><th>结果</th><th>行数</th>
      <th>耗时</th><th>语句</th><th>错误</th><th>时间</th></tr>${rows}</table></div>`
      : `<div class="empty">还没有执行记录</div>`}
    <div class="actions"><button class="ghost" onclick="this.closest('.sq-modal-mask').remove()">关闭</button></div>`, "wide");
}

/* ==================== 工具箱 → 数据源维护 ====================
   SQL 台执行时读的就是这一张表（sq_environments）：建、改、删、连接体检都在这里。
   口令只写不回显（编辑时留空＝不改）；库类型留空＝后端按 JDBC 串自动认。 */
const SQ_DB_TYPES = [
  ["", "按 JDBC 串自动识别"],
  ["mysql", "MySQL"], ["tidb", "TiDB"], ["oracle", "Oracle"], ["dm", "达梦 DM"],
  ["sqlserver", "SQL Server"], ["opengauss", "openGauss / GaussDB / TDSQL-PG（PostgreSQL 系）"],
  ["gauss-mysql", "GaussDB（MySQL 兼容）"]
];
let sqDsBound = false, sqDsSeq = 0;

function mountDatasources() {
  const box = document.getElementById("sqDsBox");
  if (!box) return;
  if (!sqDsBound) {
    box.innerHTML = `
      <div class="sq-ds-head">
        <span class="muted small">口令用 AES-GCM 加密落盘、界面不回显；库类型留空＝按 JDBC 串自动认。这里保存完，SQL 台下一次进入就能选到。</span>
        <span class="sq-ds-hbtns">
          <button id="sqDsOpen" class="ghost mini">打开 SQL 台</button>
          <button id="sqDsAdd" class="ghost mini">＋ 新增数据源</button>
        </span>
      </div>
      <div id="sqDsMsg" class="small" style="min-height:18px"></div>
      <div id="sqDsList" class="sq-ds-list"><div class="empty">加载中…</div></div>
      <div id="sqDsForm" class="sq-ds-form" hidden>
        <div class="sq-ds-grid">
          <label>名称<input id="sqDsName" placeholder="看得懂的名字，如 招采主库"></label>
          <label>数据库 URL<input id="sqDsUrl" spellcheck="false" placeholder="jdbc:dm://127.0.0.1:5236"></label>
          <label>用户名<input id="sqDsUser" spellcheck="false" placeholder="可留空（看这一家库的认证）"></label>
          <label>口令<input id="sqDsPass" type="password" autocomplete="new-password" placeholder="口令（可留空）"></label>
          <label>库类型<select id="sqDsType"></select></label>
          <label class="sq-ds-chk"><input type="checkbox" id="sqDsDdl"> 允许 DDL 提交（只对可弃库勾）</label>
        </div>
        <div class="sq-ds-actions">
          <button id="sqDsSave" class="ghost mini">保存</button>
          <button id="sqDsCancel" class="ghost mini">取消</button>
          <span class="muted small">这一家 DDL 隐式提交、不可回滚时，只有勾了这项的连接才放行 DDL；不勾也能查。</span>
        </div>
      </div>
      <div class="sq-ds-form" id="sqBizBox">
        <div class="sq-ds-head"><b>业务错误码判定</b>
          <span class="muted small">库执行成功、但结果集或出参游标里带回了错误码列且不为 0 时，也标出来（全局一条，不分数据源）。
            留空保存＝主动关掉判定；「恢复默认」＝回到内置那组列名——两种状态分开记，清空不会被下一轮当成没配过。</span>
        </div>
        <div class="row" style="gap:6px;align-items:center;margin-top:6px">
          <input id="sqBizCols" style="flex:1" spellcheck="false" placeholder="ERRORCODE,ERRCODE,SQLCODE,RET_CODE,RETURN_CODE,F_ERRORCODE">
          <button id="sqBizSave" class="ghost mini">保存</button>
          <button id="sqBizReset" class="ghost mini">恢复默认</button>
        </div>
        <div id="sqBizMsg" class="muted small" style="min-height:18px"></div>
      </div>`;
    document.getElementById("sqDsType").innerHTML =
      SQ_DB_TYPES.map(([v, label]) => `<option value="${v}">${esc(label)}</option>`).join("");
    document.getElementById("sqDsAdd").onclick = () => sqDsFormOpen(null);
    document.getElementById("sqDsCancel").onclick = () => sqDsFormClose();
    document.getElementById("sqDsSave").onclick = () => sqDsSave();
    document.getElementById("sqDsOpen").onclick = () => { location.hash = "#/sqlconsole"; };
    document.getElementById("sqBizSave").onclick = () => sqBizSave(false);
    document.getElementById("sqBizReset").onclick = () => sqBizSave(true);
    sqDsBound = true;
  }
  sqDsLoad();
  sqBizLoad();
}

/* ---------- 业务错误码列名：没定制过 / 定制为空 / 定制成别的，三种状态都按服务端回的来画 ---------- */
let sqBizSeq = 0;
async function sqBizLoad() {
  const inp = document.getElementById("sqBizCols");
  if (!inp) return;
  const my = ++sqBizSeq;
  const r = await api("/api/sq/biz-columns");
  if (my !== sqBizSeq || !document.getElementById("sqBizCols")) return;   // 后发的请求已经接管 / 期间切走
  const msg = document.getElementById("sqBizMsg");
  if (!r || r.ok === false) { msg.textContent = "判定设置没读到：" + ((r && r.error) || "接口没回"); return; }
  inp.value = r.customized ? (r.value || "") : "";
  inp.placeholder = r.defaults || "";
  msg.textContent = !r.customized
    ? `没定制过，用内置列名：${(r.effective || []).join("、")}`
    : (String(r.value || "").trim()
      ? `已定制（当前判定列：${(r.effective || []).join("、") || "—"}）`
      : "已主动关掉判定（库里执行成功就只报成功）；点「恢复默认」回到内置列名");
}

async function sqBizSave(reset) {
  const inp = document.getElementById("sqBizCols"), msg = document.getElementById("sqBizMsg");
  if (!inp || !msg) return;
  const r = reset ? await api("/api/sq/biz-columns", { reset: true })
                  : await api("/api/sq/biz-columns", { value: inp.value.trim() });
  if (!r || r.ok === false) { msg.textContent = "保存失败：" + ((r && r.error) || "接口没回"); return; }
  // 以服务端认定值为准回填：不留「我以为存了什么」的一屏
  inp.value = r.customized ? (r.value || "") : "";
  msg.textContent = reset
    ? `已恢复内置列名：${(r.effective || []).join("、")}`
    : (String(inp.value).trim()
      ? `已保存（判定列：${(r.effective || []).join("、") || "—"}）`
      : "已保存：留空＝主动关掉判定");
}

async function sqDsLoad() {
  const list = document.getElementById("sqDsList");
  if (!list) return;
  const my = ++sqDsSeq;
  const r = await api("/api/sq/datasources");
  if (my !== sqDsSeq) return;                     // 后发的请求已经把清单换了：这一趟不往屏上贴
  if (!document.getElementById("sqDsList")) return;  // 期间切走了：这一份不相干
  if (!r || r.ok === false) {
    list.innerHTML = `<div class="box err">数据源没读到：${esc((r && r.error) || "接口没回")}</div>`;
    return;
  }
  const rows = r.environments || [];
  window.__sqDsRows = rows;
  if (!rows.length) {
    list.innerHTML = `<div class="empty">还没有数据源。点右上「＋ 新增数据源」填 JDBC 串与账号，保存后 SQL 台就能选到它。</div>`;
    return;
  }
  list.innerHTML = `<div class="tbl-scroll"><table class="tb sq-ds-tb">
    <tr><th>名称</th><th>库类型</th><th>数据库 URL</th><th>账号</th><th>DDL 提交</th><th>连接体检</th><th></th></tr>
    ${rows.map(e => `<tr>
      <td><b>${esc(e.name || "")}</b><span class="muted small"> #${e.id}</span></td>
      <td>${esc(e.db_type_eff || "未识别")}</td>
      <td class="wrap" style="font-size:12px">${esc(e.db_url || "")}</td>
      <td>${esc(e.db_user || "")}</td>
      <td>${e.allow_ddl_commit == 1 ? badge("允许", "amber") : `<span class="muted">禁止</span>`}</td>
      <td><span class="sq-ds-check small muted" data-id="${e.id}">未体检</span></td>
      <td style="white-space:nowrap">
        <button class="ghost mini" data-sq-act="edit" data-id="${e.id}">编辑</button>
        <button class="ghost mini" data-sq-act="check" data-id="${e.id}">体检</button>
        <button class="ghost mini" data-sq-act="del" data-id="${e.id}">删除</button></td></tr>`).join("")}
  </table></div>`;
  list.querySelectorAll("[data-sq-act]").forEach(b => {
    const id = Number(b.dataset.id);
    const row = rows.find(x => Number(x.id) === id) || {};
    if (b.dataset.sqAct === "edit") b.onclick = () => sqDsFormOpen(row);
    else if (b.dataset.sqAct === "check") b.onclick = () => sqDsTest(id, b);
    else if (b.dataset.sqAct === "del") b.onclick = () => sqDsDel(id, row.name || ("#" + id));
  });
}

function sqDsMsg(html) {
  const el = document.getElementById("sqDsMsg");
  if (el) el.innerHTML = html || "";
}

function sqDsFormOpen(row) {
  const f = document.getElementById("sqDsForm");
  if (!f) return;
  f.hidden = false;
  f.dataset.id = row ? String(row.id) : "";
  document.getElementById("sqDsName").value = row ? (row.name || "") : "";
  document.getElementById("sqDsUrl").value = row ? (row.db_url || "") : "";
  document.getElementById("sqDsUser").value = row ? (row.db_user || "") : "";
  const pass = document.getElementById("sqDsPass");
  pass.value = "";
  pass.placeholder = row ? "留空＝不改口令" : "口令（可留空）";
  document.getElementById("sqDsType").value = row ? (row.db_type || "") : "";
  document.getElementById("sqDsDdl").checked = row ? String(row.allow_ddl_commit) === "1" : false;
  sqDsMsg(row ? `正在编辑「${esc(row.name || "")}」（#${row.id}）；口令留空就不改` : "新增一条：保存后立刻能用于 SQL 台");
  document.getElementById("sqDsName").focus();
}

function sqDsFormClose() {
  const f = document.getElementById("sqDsForm");
  if (f) { f.hidden = true; f.dataset.id = ""; }
}

async function sqDsSave() {
  const f = document.getElementById("sqDsForm");
  if (!f || f.hidden) return;
  const id = f.dataset.id ? Number(f.dataset.id) : null;
  const body = {
    name: document.getElementById("sqDsName").value.trim(),
    dbUrl: document.getElementById("sqDsUrl").value.trim(),
    dbUser: document.getElementById("sqDsUser").value.trim(),
    dbPassword: document.getElementById("sqDsPass").value,
    dbType: document.getElementById("sqDsType").value,
    allowDdlCommit: document.getElementById("sqDsDdl").checked
  };
  if (id != null) body.id = id;
  sqDsMsg("保存中…");
  const r = await api("/api/sq/datasources", body);
  if (!r || r.ok === false) {
    sqDsMsg(`<span class="sq-err">✗ 没存成：${esc((r && r.error) || "接口没回")}</span>`);
    return;
  }
  const saved = id == null ? "已新增" : "已更新";
  sqDsFormClose();
  sqDsMsg(`<span class="sq-ok">✓ ${saved}「${esc(body.name)}」；SQL 台下一次进入就能选到它</span>`);
  sqDsLoad();
}

async function sqDsTest(id, btn) {
  const cell = document.querySelector(`.sq-ds-check[data-id="${id}"]`);
  if (cell) { cell.className = "sq-ds-check small"; cell.textContent = "体检中…"; cell.title = ""; }
  if (btn) btn.disabled = true;
  const r = await api(`/api/sq/datasources/${id}/check`, null, "POST");
  if (btn) btn.disabled = false;
  if (!cell) return;
  if (r && r.ok) {
    cell.className = "sq-ds-check small sq-ok";
    cell.textContent = "✓ " + (r.product || "连通") + (r.readOnly ? " · 只读" : " · 可写");
    cell.title = r.note || "";
  } else {
    cell.className = "sq-ds-check small sq-err";
    cell.textContent = "✗ " + ((r && r.error) || "连不上");
    cell.title = cell.textContent;
  }
}

async function sqDsDel(id, name) {
  if (!await csConfirm(`删除数据源「${name}」（#${id}）？这一条的字段缓存、函数缓存一并清掉，不可恢复。`,
    { title: "删除数据源", yesText: "删除", danger: true })) return;
  const r = await api(`/api/sq/datasources/${id}`, null, "DELETE");
  if (!r || r.ok === false) {
    sqDsMsg(`<span class="sq-err">✗ 没删成：${esc((r && r.error) || "接口没回")}</span>`);
    return;
  }
  sqDsMsg(`<span class="sq-ok">✓ 已删除「${esc(name)}」</span>`);
  sqDsLoad();
}

/* F8＝执行（SQL 台）：等同点 ▶，与 PreFlight 原版同口径——选中几条就跑几条，不选就跑整框。
   只在本页可见时接管（其他页面 F8 原样交给浏览器）；任何弹屏开着都不抢（确认弹屏/存文件这类输入场景优先）。
   本文件不读 app.js，所以「有没有弹屏」两套类名都要看：AgentHub 的 .modal 与这里的 .sq-modal-mask。 */
document.addEventListener("keydown", e => {
  if (e.key !== "F8") return;
  const host = document.getElementById("v-sqlconsole");
  if (!host || host.hidden) return;
  if (!$("#csRunBtn")) return;
  if (document.querySelector(".modal:not([hidden])") || document.querySelector(".sq-modal-mask")) return;
  e.preventDefault();
  csRun();
});

/* F5＝执行计划（第八十七批，用户点单）：取选中的那一条（没选中＝整框），自动另开一页摆计划。
   与 F8 同一套接管条件：只在本页可见、且没有任何弹屏开着时才抢 F5。 */
document.addEventListener("keydown", e => {
  if (e.key !== "F5") return;
  const host = document.getElementById("v-sqlconsole");
  if (!host || host.hidden) return;
  if (!$("#csRunBtn")) return;
  if (document.querySelector(".modal:not([hidden])") || document.querySelector(".sq-modal-mask")) return;
  e.preventDefault();
  csExplain();
});
/* 窗口大小变了：右栏高度跟着变，编辑框重新量一次（CodeMirror 是像素高，不重量就留一条空白/被裁）。 */
addEventListener("resize", () => {
  const host = document.getElementById("v-sqlconsole");
  if (host && !host.hidden) { csFitPage(); csFitEditor(); }
});

/* ==================== 第 82 轮：左栏宽度与「编辑框／结果区」高度都能拖 ====================
   手柄：.sq-vsplit 在左右两栏之间，.sq-hsplit 在编辑框与结果区之间。
   尺寸只在松手时写一次 localStorage（同一台浏览器下次进 SQL 台照旧）；双击手柄恢复默认。
   左栏用网格变量 --cs-side-w；结果区用内联高度（没拖过就仍是 CSS 里那条 34% 的比例）。 */
const CS_SPLIT_KEY = "agenthub.sq.split.v1";
function csSplitGet() {
  try { return JSON.parse(localStorage.getItem(CS_SPLIT_KEY) || "{}") || {}; } catch (e) { return {}; }
}
function csSplitSave(patch) {
  try {
    localStorage.setItem(CS_SPLIT_KEY, JSON.stringify(Object.assign(csSplitGet(), patch)));
  } catch (e) { /* 无痕模式写不了：不影响拖动本身 */ }
}
function csInitSplits() {
  const page = document.querySelector("#v-sqlconsole .sq-page");
  const side = document.querySelector("#v-sqlconsole .sq-side");
  const main = document.querySelector("#v-sqlconsole .sq-main");
  const rb = document.querySelector("#v-sqlconsole .sq-resultbox");
  const vs = document.getElementById("csVSplit");
  const hs = document.getElementById("csHSplit");
  if (!page || !side || !main || !rb || !vs || !hs) return;

  const sideNow = () => {
    const w = parseFloat(getComputedStyle(page).getPropertyValue("--cs-side-w"));
    return w > 0 ? w : (side.getBoundingClientRect().width || 300);
  };
  const setSide = w => {
    const cap = Math.max(220, Math.min(620, Math.round(page.getBoundingClientRect().width * .55)));
    const n = Math.max(200, Math.min(cap, Math.round(w)));
    page.style.setProperty("--cs-side-w", n + "px");
    return n;
  };
  const setRes = h => {
    const cap = Math.max(140, Math.round(main.getBoundingClientRect().height - 250));
    const n = Math.max(110, Math.min(cap, Math.round(h)));
    rb.style.flex = "0 0 auto";
    rb.style.height = n + "px";
    rb.style.maxHeight = "none";     // CSS 那条 46% 上限只管默认比例，拖过之后以手拖的为准
    return n;
  };
  const clearRes = () => { rb.style.flex = ""; rb.style.height = ""; rb.style.maxHeight = ""; };

  const saved = csSplitGet();
  if (saved.side) setSide(saved.side);
  if (saved.res) setRes(saved.res);

  const bind = (el, onStart, onMove, onEnd) => {
    el.addEventListener("pointerdown", e => {
      if (e.pointerType === "mouse" && e.button !== 0) return;
      e.preventDefault();
      el.classList.add("drag");
      const st = onStart(e);
      const mv = ev => onMove(st, ev);
      const fin = () => {
        el.classList.remove("drag");
        window.removeEventListener("pointermove", mv);
        window.removeEventListener("pointerup", fin);
        window.removeEventListener("pointercancel", fin);
        onEnd();
      };
      window.addEventListener("pointermove", mv);
      window.addEventListener("pointerup", fin);
      window.addEventListener("pointercancel", fin);
    });
  };
  bind(vs,
    e => ({ w: sideNow(), x: e.clientX }),
    (st, ev) => setSide(st.w + ev.clientX - st.x),
    () => { csSplitSave({ side: Math.round(sideNow()) }); csFitEditor(); });
  vs.addEventListener("dblclick", () => { setSide(300); csSplitSave({ side: 300 }); csFitEditor(); });

  bind(hs,
    e => ({ h: rb.getBoundingClientRect().height, y: e.clientY }),
    (st, ev) => setRes(st.h - (ev.clientY - st.y)),
    () => { csSplitSave({ res: Math.round(rb.getBoundingClientRect().height) }); csFitEditor(); });
  hs.addEventListener("dblclick", () => { clearRes(); csSplitSave({ res: 0 }); csFitEditor(); });
}

/* ==================== 入口 ==================== */
/** 菜单「SQL 台」：整块重画这一页（页签状态在内存里，刷新页面才清空）。 */
function enter() {
  const host = document.getElementById("v-sqlconsole");
  if (!host) return;
  host.innerHTML = csRender();
  window.__csCm = null;      // 上一页的编辑器连着的是被换掉的节点，先作废（csCmInit 会按眼前的框重挂）
  window.__sqObEnv = "";     // 对象树不跨次进入：重新进来先按当前数据源重取
  window.__sqObFocus = "";   // 卡片焦点框也不跨次进入：回来时高亮只认当前页连的那一家
  window.__sqDock = null;    // 停靠的那一棵随 host.innerHTML 一起没了，引用一并清掉
  csInitSplits();            // 分栏手柄重新挂上，上次拖过的宽／高照旧
  csInitOutlineSplit();      // 过程大纲与代码区之间的左右拖动手柄
  csInitFindBar();           // 查找／替换浮条的按钮只挂一次
  csFitPage();               // 整页先按眼前窗口量一次高（底下那一截要吃掉），数据回填后再量一次
  consoleBootstrap();
}

window.SQLConsole = { enter: enter, mountDatasources: mountDatasources };
/* 独立页面登记（app.js 只认注册表，不再为每一页写死入口）：
   菜单/路由用 AgentHubViews，工具箱里的维护卡用 AgentHubToolbox。 */
(window.AgentHubViews = window.AgentHubViews || {}).sqlconsole = { enter: enter };
(window.AgentHubToolbox = window.AgentHubToolbox || []).push(() => mountDatasources());

/* 迁来的页面里有大量行内 onclick/onchange：这些函数必须挂到 window 上才找得到。 */
Object.assign(window, {__osPick, cellPanelHtml, cpCellClose, cpCellCopy, cpCellDownload, cpCellFull, cpCellSetWrap, cpCellWrap, cpSql, csAliasMap, csAutoSig, csBatchAckModal, csBatchPrecheck, csBindValue, csBrowseOpen, csBuildBody, csBuiltinCands, csBuiltinGroup, csClearErrMarks, csCmInit, csCmModeSync, csColHint, csColItems, csColsAsk, csColsCached, csColsInvalidate, csColsMemo, csCompileErrorsFill, csCompileErrorsPaint, csCompileTarget, csDdlHtml, csDdlIdle, csDdlPartHtml, csDdlStyleNote, csDecodeBytes, csDynTip, csEditorPhrase, csEnvChanged, csEnvLabel, csErrJump, csExecText, csExplain, csFileDel, csFileDownload, csFileLocal, csFileOpenServer, csFilePaintState, csFileRefresh, csFileSave, csFileSaveServer, csFillEnvSelect, csFillSkeleton, csFoldAll, csFormatSql, csFoldHere, csUnfoldAll, csHasPlsqlBlock, csHazardBits, csHazardEntryHtml, csHazardModal, csHintRepop, csLoadDialects, csLoadSig, csMarkErrLines, csMarkManual, csModeChanged, csMultiAck, csMultiCallGuard, csMultiGuard, csMultiWhere, csNameHint, csObjCands, csObjIndex, csObjPrefix, csObjectsLoad, csPaintCap, csPaintColState, csPaintHint, csPaintMulti, csPaintObjState, csPaintResult, csPaintSheets, csPaintSig, csPaintState, csPullSource, csPullSourceIntoEditor, csReloadEnvs, csRender, csRepaint, csRoutineCands, csRoutinesLoad, csRtPhrase, csRun, csRunMulti, csSend, csShapeAlterPreviewHtml, csShapeCell, csShapeConsKind, csShapeEditApply, csShapeEditGridHtml, csShapeEditOpen, csShapeEditOps, csShapeEditPaint, csShapeEditPreview, csShapeGrabWord, csShapeHere, csShapeIdxConstraint, csShapeInList, csShapeOpen, csShapeOwnerHtml, csShapeSectionHtml, csShapeTripleFire, csShapeWordAtCursor, csSheetAdd, csSheetAddFrom, csSheetApply, csSheetAutoSig, csSheetById, csSheetClose, csSheetCommit, csSheetCur, csSheetEnvApply, csSheetFresh, csSheetKeepText, csSheetLabel, csSheetPaintResult, csSheetRestore, csSheetSigInvalidate, csSheetSwitch, csSheetSyncSel, csSheetTip, csSheets, csShowObjHint, csSigAlign, csSigSlot, csSortTbl, csSplitStmts, csSqlEdited, csSqlGet, csSqlSet, csSqlStripped, csSqlWords, csStaleHtml, csSyncBinds, csTab, csTableHint, csTableOf, csTbl, csTokenBefore, csUserEdited, csWholeIsBlock, openRuns, pickCell, pullSrc, showObjSource});

})();
