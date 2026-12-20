/* ==================== AgentHub · SSH 终端（独立页面 / 独立脚本） ====================
   像 FinalShell 一样连 Linux：口令或私钥认证、交互 shell（xterm + PTY）、SFTP 列目录 /
   上传 / 下载。连接在这一页左侧自己登记，不再借工具箱。
   与 app.js 的唯一耦合是登记表：window.AgentHubViews.sshconsole = { enter }；
   页面结构、样式、弹屏都归本文件与 sshconsole.css。
   终端输出走 SSE（GET /api/ssh/stream?clientId=），输入走普通 POST（base64），
   不建 WebSocket——平台 /hub 前缀规则对 MVC 的 SSE 一样生效。

   多终端：右侧每个标签页就是一条独立的 SSH 会话（各自的 xterm、状态、远端路径）。
   同一台机器可以开多个标签，也可以同时连多台机器；关闭标签即关闭它那一条会话。
   整个页面只挂一条 SSE（/api/ssh/stream?clientId=），帧里带 sid 分发到各标签——
   浏览器对同一来源的 HTTP/1.1 长连接只有 6 条，一标签一条的话开到第 6 个终端就没法输入了。 */
(function () {
"use strict";

const SH_BASE = (location.pathname === "/hub" || location.pathname.startsWith("/hub/")) ? "/hub" : "";
const shApi = (u) => (SH_BASE && typeof u === "string" && u.startsWith("/api/")) ? SH_BASE + u : u;

const $ = (s, root) => (root || document).querySelector(s);
const $$ = (s, root) => Array.from((root || document).querySelectorAll(s));
const esc = s => String(s ?? "").replace(/[&<>"']/g, c => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));

async function api(url, body, method) {
  const hasBody = body !== undefined && body !== null;
  const opt = { method: method || (hasBody ? "POST" : "GET"), headers: {} };
  if (hasBody) { opt.headers["Content-Type"] = "application/json"; opt.body = JSON.stringify(body); }
  let r;
  try { r = await fetch(shApi(url), opt); }
  catch (e) { return { ok: false, error: "请求没发出去：" + (e && e.message || e) }; }
  let j;
  try { j = await r.json(); } catch (e) { j = { ok: false, error: "HTTP " + r.status }; }
  if (!r.ok && !j.error) j.error = "HTTP " + r.status;
  return j;
}

/* ---------- toast / 弹屏（独立一套类名） ---------- */
function toast(msg, kind) {
  let root = document.getElementById("shToastRoot");
  if (!root) {
    root = document.createElement("div");
    root.id = "shToastRoot";
    document.body.appendChild(root);
  }
  const t = document.createElement("div");
  t.className = "sh-toast" + (kind ? " " + kind : "");
  t.textContent = String(msg == null ? "" : msg);
  root.appendChild(t);
  setTimeout(() => { if (t.parentNode) t.remove(); }, kind === "err" ? 5600 : 3200);
}

function modal(html) {
  const mask = document.createElement("div");
  mask.className = "sh-modal-mask";
  mask.innerHTML = `<div class="sh-modal">${html}</div>`;
  document.body.appendChild(mask);
  return mask;
}

const b64FromStr = s => {
  const u = new TextEncoder().encode(String(s == null ? "" : s));
  let bin = "";
  for (let i = 0; i < u.length; i += 0x8000) bin += String.fromCharCode.apply(null, u.subarray(i, i + 0x8000));
  return btoa(bin);
};
const bytesFromB64 = b => {
  const bin = atob(b || "");
  const u = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) u[i] = bin.charCodeAt(i);
  return u;
};

const fmtSize = n => {
  n = Number(n || 0);
  if (n < 1024) return n + " B";
  if (n < 1024 * 1024) return (n / 1024).toFixed(1) + " KB";
  if (n < 1024 * 1024 * 1024) return (n / 1024 / 1024).toFixed(1) + " MB";
  return (n / 1024 / 1024 / 1024).toFixed(2) + " GB";
};
const fmtTime = ms => {
  const n = Number(ms || 0);
  if (!n) return "—";
  const d = new Date(n);
  if (isNaN(d.getTime())) return "—";
  const p = x => String(x).padStart(2, "0");
  return d.getFullYear() + "-" + p(d.getMonth() + 1) + "-" + p(d.getDate()) + " " + p(d.getHours()) + ":" + p(d.getMinutes());
};
const joinPath = (dir, name) => {
  const d = String(dir || "").replace(/\/+$/, "");
  return (d === "" ? "" : d) + "/" + name;
};
const parentPath = p => {
  const t = String(p || "/").replace(/\/+$/, "");
  if (t === "") return "/";
  const i = t.lastIndexOf("/");
  return i <= 0 ? "/" : t.slice(0, i);
};

const newClientId = () => (window.crypto && window.crypto.randomUUID)
  ? window.crypto.randomUUID()
  : "c" + Date.now().toString(36) + Math.random().toString(36).slice(2, 10);

/* 每个标签页 = 一条独立会话：
   { id, conn, pane, termEl, term, fit, sessionId, fp, path, entries, truncated,
     filesBusy, kind, text }
   整页共用一条输出流（S.es），多终端靠帧里的 sid 分发。 */
const S = {
  mounted: false,
  conns: [],
  tabs: [],
  active: null,
  seq: 0,
  lastConn: null,
  clientId: newClientId(),
  es: null,
  streamReady: false
};

const activeTab = () => S.tabs.find(t => t.id === S.active) || null;
const tabById = id => S.tabs.find(t => t.id === id) || null;
const tabsOf = connId => S.tabs.filter(t => Number(t.conn.id) === Number(connId));

/* ==================================================================== 页面骨架 */
function mount() {
  if (S.mounted) return;
  const v = $("#v-sshconsole");
  v.innerHTML = `
    <div class="sh-page">
      <aside class="sh-side">
        <div class="sh-side-h">连接
          <span class="sh-sp"></span>
          <button id="shAddConn" type="button">新增</button>
          <button id="shReloadConns" type="button" title="重新读取连接名单">刷新</button>
        </div>
        <div class="sh-conns" id="shConns"><div class="sh-empty">读取中…</div></div>
        <div class="sh-side-note">
          <b>主机指纹首次自动接受</b>：与 FinalShell 默认行为一致，不做 known_hosts 校验；
          连上后工具栏会常显本次服务器指纹。<br>闲置 30 分钟自动断开；关掉这一页也会断开。
        </div>
      </aside>
      <main class="sh-main">
        <div class="sh-tabbar" id="shTabBar"></div>
        <div class="sh-toolbar">
          <span class="sh-status"><i class="sh-dot" id="shDot"></i><span id="shStatus">未连接</span></span>
          <span class="sh-fp" id="shFp"></span>
          <span class="sh-sp"></span>
          <button id="shClear" type="button" title="清屏（不断开）">清屏</button>
          <button id="shReconnect" type="button" title="把当前标签重新连上这条连接">重连</button>
          <button id="shDisconnect" type="button" title="断开当前标签的终端">断开</button>
        </div>
        <div class="sh-termbox" id="shTermBox">
          <div class="sh-tip" id="shTip">从左侧点一个连接开始<br><span style="font-size:12px">（点卡片上的「新终端」可同一台机器开多个终端）</span></div>
        </div>
        <div class="sh-split" id="shSplit" title="拖动调整终端与文件区的高度"></div>
        <div class="sh-files" id="shFiles">
          <div class="sh-pathbar">
            <button id="shUp" type="button" title="上一级目录">↑ 上级</button>
            <button id="shRefreshFiles" type="button" title="重新列目录">刷新</button>
            <input id="shPath" type="text" spellcheck="false" placeholder="远端路径（回车跳转）" title="可以直接输入绝对路径，回车跳到那里。终端里 cd 到别的目录时，这里会自动跟过去；你自己在这里点目录只影响文件区，不会被普通命令（没换目录）拽回去。">
            <label class="sh-upload" title="上传到当前目录（可多选）">
              <span>上传文件</span><input id="shUpload" type="file" multiple hidden>
            </label>
            <button id="shFollow" type="button" class="sh-follow" title="跟随终端目录">跟随终端：—</button>
            <span class="sh-filemsg" id="shFileMsg"></span>
          </div>
          <div class="sh-filehead">
            <span>名称</span><span>大小</span><span>修改时间</span><span>权限</span><span>操作</span>
          </div>
          <div class="sh-filelist" id="shFileList"><div class="sh-empty">连接后在这里浏览远端文件</div></div>
        </div>
      </main>
    </div>`;
  S.mounted = true;

  $("#shAddConn").onclick = () => openEditor(null);
  $("#shReloadConns").onclick = () => loadConns(true);
  $("#shClear").onclick = () => { const t = activeTab(); if (t && t.term) t.term.clear(); };
  $("#shDisconnect").onclick = () => disconnectActive(true);
  $("#shReconnect").onclick = () => { const t = activeTab(); if (!t) return toast("先从左侧选一个连接", "err"); connectTab(t); };
  $("#shUp").onclick = () => {
    const t = activeTab();
    if (t && t.path) loadFiles(t, parentPath(t.path));
  };
  $("#shRefreshFiles").onclick = () => { const t = activeTab(); if (t) loadFiles(t, t.path || ""); };
  $("#shPath").addEventListener("keydown", e => {
    if (e.key !== "Enter") return;
    e.preventDefault();
    const t = activeTab();
    if (t) loadFiles(t, e.target.value.trim());
  });
  $("#shUpload").addEventListener("change", e => onUpload(e.target.files));
  $("#shFileList").addEventListener("click", onFileClick);
  $("#shFileList").addEventListener("dblclick", onFileDblClick);
  $("#shFollow").onclick = () => {
    const t = activeTab();
    if (!t || !t.sessionId) { toast("先连一个终端", "ok"); return; }
    if (!SHELL_OK(String(t.loginShell || "").toLowerCase())) {
      toast("这台机器的登录 shell 是 " + (t.loginShell || "未知") + "，拿不到它当前所在的目录", "err");
      return;
    }
    if (!t.hookSent) { sendHook(t, true); return; }      // 没自动装上（用户先动手了），点一下现在装
    if (!t.followOk) { toast("钩子已经装上了，还没等到终端报目录；在终端里敲一次回车试试", "ok"); return; }
    t.follow = !t.follow;
    paintFollow(t);
    if (t.follow && t.cwd && t.cwd !== t.path) loadFiles(t, t.cwd);
  };

  // 标签条：点标签切换、点 × 关闭、点「＋ 新终端」给当前连接再开一条
  $("#shTabBar").addEventListener("click", e => {
    const x = e.target.closest && e.target.closest("button[data-act=close]");
    if (x) {
      const t = tabById(x.closest(".sh-tab").dataset.id);
      if (t) closeTab(t);
      return;
    }
    if (e.target.closest && e.target.closest("#shTabAdd")) { addTabForCurrent(); return; }
    const el = e.target.closest && e.target.closest(".sh-tab");
    if (el) activate(el.dataset.id);
  });

  // 分隔条：拖动直接改文件区高度，终端跟着重排（xterm 的 fit 由 ResizeObserver 统一负责）
  (function () {
    const split = $("#shSplit"), files = $("#shFiles"), box = $("#shTermBox");
    let dragging = false;
    split.addEventListener("mousedown", e => {
      dragging = true; e.preventDefault();
      document.body.style.cursor = "row-resize";
      document.body.style.userSelect = "none";
    });
    window.addEventListener("mousemove", e => {
      if (!dragging) return;
      const top = box.getBoundingClientRect().top;
      const maxH = box.parentElement.getBoundingClientRect().height - 150;
      const h = Math.max(110, Math.min(maxH, e.clientY - top));
      files.style.height = h + "px";
    });
    window.addEventListener("mouseup", () => {
      if (!dragging) return;
      dragging = false;
      document.body.style.cursor = "";
      document.body.style.userSelect = "";
      fitActive();
    });
  })();

  new ResizeObserver(() => fitActive()).observe($("#shTermBox"));
  paintFollow(null);
}

/* ==================================================================== 终端（每个标签一套） */
function initTerm(tab) {
  if (tab.term) return;
  if (!window.Terminal) { toast("xterm 没加载起来（web/vendor/xterm/xterm.js）", "err"); return; }
  tab.term = new window.Terminal({
    fontSize: 13,
    fontFamily: 'Consolas, "Courier New", ui-monospace, monospace',
    cursorBlink: true,
    scrollback: 8000,
    convertEol: false,
    theme: {
      background: "#0b0f17", foreground: "#dbe3f4", cursor: "#6ba0ff",
      selectionBackground: "#26406b", black: "#1a2233", brightBlack: "#5b6b8a"
    }
  });
  tab.fit = window.FitAddon && window.FitAddon.FitAddon ? new window.FitAddon.FitAddon() : null;
  if (tab.fit) tab.term.loadAddon(tab.fit);
  tab.term.open(tab.termEl);
  tab.term.onData(d => {
    if (!tab.sessionId) return;
    // 用户已经自己动手了：不再往他的提示符里偷偷打字，跟随改由按钮手动开启
    if (!tab.hookSent && !tab.hookFailed && !tab.userTyped) {
      tab.userTyped = true;
      clearHookTimers(tab);
      paintFollow(tab);
    }
    api("/api/ssh/sessions/" + encodeURIComponent(tab.sessionId) + "/input", { data: b64FromStr(d) });
  });
  // OSC 7 = 终端自己在报当前目录（ESC ] 7 ; file://host/path BEL），由注入的提示符钩子发出来
  try {
    tab.term.parser.registerOscHandler(7, data => {
      let s = String(data || "");
      if (s.slice(0, 7) !== "file://") return false;
      s = s.slice(7);
      const i = s.indexOf("/");
      if (i < 0) return true;
      let p = s.slice(i);
      try { p = decodeURIComponent(p); } catch (e) { }
      if (p.charAt(0) === "/") followCwd(tab, p);
      return true;
    });
  } catch (e) { /* 老版本 xterm 没有 parser，退化成手动浏览 */ }
  fitTab(tab);
}

function fitTab(tab) {
  if (!tab || !tab.term || !tab.fit) return;
  if (tab.id !== S.active) return;
  if (!tab.termEl.offsetWidth || !tab.termEl.offsetHeight) return;
  try { tab.fit.fit(); } catch (e) { return; }
  if (tab.sessionId) {
    clearTimeout(tab._fitT);
    tab._fitT = setTimeout(() => {
      if (!tab.sessionId) return;
      api("/api/ssh/sessions/" + encodeURIComponent(tab.sessionId) + "/resize",
        { cols: tab.term.cols, rows: tab.term.rows });
    }, 220);
  }
}

function fitActive() {
  const t = activeTab();
  if (t) fitTab(t);
}

/* ==================================================================== 目录跟随
   终端自己不会告诉外面「我在哪个目录」，所以连上后往登录 shell 里装一次提示符钩子：
   在 bash 的 PROMPT_COMMAND / zsh 的 precmd 里 printf 一段 OSC 7。
   只装一次；装的那行命令会自己把回显擦掉，不让用户看见一串平台塞进去的东西。
   只有登录 shell 是 bash / zsh 才装——往 sh / fish 里塞 bash 语法等于弄坏人家终端。 */
const SHELL_OK = sh => sh === "bash" || sh === "rbash" || sh === "zsh";

function clearHookTimers(tab) {
  if (tab._hookT) { clearTimeout(tab._hookT); tab._hookT = null; }
  if (tab._hookF) { clearTimeout(tab._hookF); tab._hookF = null; }
}

/** 终端此刻是不是停在提示符上（而不是 vim / top 之类在等按键）。不是就不许注入。 */
function atPrompt(tab) {
  try {
    const b = tab.term && tab.term.buffer && tab.term.buffer.active;
    if (!b) return true;
    const line = b.getLine(b.cursorY);
    if (!line) return true;
    const txt = line.translateToString(false).slice(0, Math.max(0, b.cursorX)).trimEnd();
    if (!txt) return false;
    return /[#$%>❯➜»λ→]\s*$/.test(txt);
  } catch (e) { return true; }
}

function paintFollow(tab) {
  const b = $("#shFollow");
  if (!b) return;
  const t = tab === undefined ? activeTab() : tab;
  let cls = "sh-follow", txt = "跟随终端：—";
  let tip = "连上终端后，文件区会跟着终端里的 cd 自动切到同一个目录。";
  if (t && t.sessionId) {
    const sh = String(t.loginShell || "").toLowerCase();
    if (!SHELL_OK(sh)) {
      cls += " na"; txt = "跟随终端：不支持";
      tip = "这台机器的登录 shell 是 " + (t.loginShell || "未知") + "，平台拿不到它当前在哪个目录。"
        + "可以在这里输入路径或点目录浏览，点「刷新」重列。";
    } else if (!t.hookSent) {
      cls += " wait";
      txt = t.userTyped ? "跟随终端：点此开启" : "跟随终端：准备中…";
      tip = t.userTyped
        ? "钩子还没装上，你就已经开始输入了，所以这次没有自动装。点这里现在装（会在终端里看到一行设置命令，历史记录里不留）。"
        : "正在等终端出现第一个提示符，然后把目录钩子装上去（每个终端只装一次）。";
    } else if (!t.followOk) {
      cls += " wait"; txt = "跟随终端：等待目录…";
      tip = "钩子已经装上了，等终端报一次当前目录就开始跟随。"
        + "如果一直停在这里，可能是提示符被自己的配置改写了，可以先在终端里敲一次回车试试。";
    } else if (t.follow) {
      cls += " on"; txt = "跟随终端：开";
      tip = "文件区跟着终端当前目录（" + (t.cwd || "—") + "）走。点一下暂停；"
        + "暂停后你在文件区自己浏览，不会被普通命令拽回去，只有终端真的 cd 了才切。";
    } else {
      cls += " off"; txt = "跟随终端：关";
      tip = "已暂停跟随。点一下恢复，并立即跳到终端当前目录（" + (t.cwd || "—") + "）。";
    }
  }
  b.className = cls;
  b.textContent = txt;
  b.title = tip;
}

/** 终端报了一个新目录。只有真的换了目录才重列文件区——普通命令也会在提示符前报一次，不改。 */
function followCwd(tab, p) {
  if (!tab || !p || p.charAt(0) !== "/") return;
  let path = p.length > 1 ? p.replace(/\/+$/, "") : p;
  if (tab.cwd === path) {
    if (!tab.followOk) { tab.followOk = true; paintFollow(tab); }
    return;
  }
  tab.cwd = path;
  tab.followOk = true;
  paintFollow(tab);
  if (tab.follow && tab.path !== path) loadFiles(tab, path);
}

/** 等输出安静下来再注入，别在 banner / 登录脚本还没打完的时候往里塞字符。 */
function armHook(tab) {
  if (!tab || !tab.sessionId || tab.hookSent || tab.hookFailed || tab.userTyped) return;
  if (!SHELL_OK(String(tab.loginShell || "").toLowerCase())) return;
  if (tab._hookT) clearTimeout(tab._hookT);
  tab._hookT = setTimeout(() => { tab._hookT = null; sendHook(tab); }, 320);
  if (!tab._hookF) tab._hookF = setTimeout(() => { tab._hookF = null; sendHook(tab); }, 2800);
}

/** 装钩子的那行命令。bash / zsh 分支写在一条命令里，靠 $0 现场判当前 shell
    （登录 shell 是 bash、用户又在里面 exec 了 zsh 也能装上）。前面加个空格进不了历史。 */
function hookCommand(cols, cursorX) {
  const install = '__ah7(){ printf \'\\033]7;file://%s\\a\' "$PWD"; };case "${0#-}" in zsh) '
    + 'autoload -Uz add-zsh-hook 2>/dev/null; add-zsh-hook precmd __ah7 2>/dev/null;; *) '
    + 'PROMPT_COMMAND="__ah7${PROMPT_COMMAND:+;$PROMPT_COMMAND}";; esac';
  // 回显会占几行？按「提示符宽度 + 命令长度」在终端 cols 里折算。装完把这几个回显行擦掉。
  let rows = 1;
  for (let i = 0; i < 6; i++) {
    const suffix = ";printf '" + "\\033[1A\\033[2K".repeat(rows) + "\\r'";
    const total = Math.max(0, cursorX || 0) + 1 + install.length + suffix.length;
    const want = Math.max(1, Math.ceil(total / Math.max(20, cols || 80)));
    if (want === rows) break;
    rows = want;
  }
  if (rows > 8) return " " + install;
  return " " + install + ";printf '" + "\\033[1A\\033[2K".repeat(rows) + "\\r'";
}

async function sendHook(tab, byUser) {
  clearHookTimers(tab);
  if (!tab || !tab.sessionId || tab.hookSent || tab.hookFailed) return;
  const sh = String(tab.loginShell || "").toLowerCase();
  if (!SHELL_OK(sh)) { tab.hookFailed = true; paintFollow(tab); return; }
  if (tab.userTyped && !byUser) return;
  if (!atPrompt(tab)) {
    if (byUser) toast("终端现在没停在提示符上（有没输完的命令，或正在跑 vim / top 这类程序）。等回到 shell 再点。", "err");
    return;                              // 等下一次输出安静再试
  }
  const cols = tab.term ? (tab.term.cols || 80) : 80;
  const cx = tab.term && tab.term.buffer && tab.term.buffer.active ? tab.term.buffer.active.cursorX : 0;
  const cmd = hookCommand(cols, cx);
  tab.hookSent = true;
  tab.userTyped = false;
  paintFollow(tab);
  const j = await api("/api/ssh/sessions/" + encodeURIComponent(tab.sessionId) + "/input",
    { data: b64FromStr(cmd + "\r") });
  if (!j || !j.ok) {
    tab.hookSent = false;                // 发送失败就退回「点此开启」，用户可以再点
    paintFollow(tab);
  }
}

/* ==================================================================== 状态 / 标签 */
function paintToolbar(tab) {
  const dot = $("#shDot");
  dot.className = "sh-dot" + (tab && tab.kind ? " " + tab.kind : "");
  $("#shStatus").textContent = tab ? tab.text : "未连接";
  $("#shFp").innerHTML = tab && tab.fp
    ? "<b>主机指纹未校验</b> " + esc(tab.fp) : "";
  $("#shDisconnect").disabled = !(tab && tab.sessionId);
  $("#shReconnect").disabled = !tab || !!tab.sessionId;
}

function setTabStatus(tab, kind, text) {
  tab.kind = kind || "";
  tab.text = text || "";
  if (tab.id === S.active) paintToolbar(tab);
  renderTabs();
}

function setTip(on, html) {
  const tip = $("#shTip");
  tip.hidden = !on;
  if (on && html) tip.innerHTML = html;
}

function renderTabs() {
  const bar = $("#shTabBar");
  if (!bar) return;
  if (!S.tabs.length) {
    bar.innerHTML = `<span class="sh-tab-empty">还没有终端；点左侧连接，或点卡片上的「＋ 新终端」</span>`;
    return;
  }
  const counts = {};
  bar.innerHTML = S.tabs.map(t => {
    const n = (counts[t.conn.id] = (counts[t.conn.id] || 0) + 1);
    const label = t.conn.name + (n > 1 ? " #" + n : "");
    return `<div class="sh-tab${t.id === S.active ? " on" : ""}" data-id="${esc(t.id)}"
        title="${esc(t.conn.username + "@" + t.conn.host + ":" + t.conn.port)}">
      <i class="sh-dot${t.kind ? " " + t.kind : ""}"></i>
      <span class="sh-tab-n">${esc(label)}</span>
      <button class="sh-tab-x" data-act="close" type="button" title="关闭这个终端">×</button>
    </div>`;
  }).join("") + `<button class="sh-tab-add" id="shTabAdd" type="button" title="为当前连接再开一个终端">＋ 新终端</button>`;
}

function activate(id) {
  if (!tabById(id)) return;
  S.active = id;
  refreshActive();
}

function refreshActive() {
  const t = activeTab();
  S.tabs.forEach(x => x.pane.classList.toggle("on", !!t && x.id === t.id));
  setTip(!t);
  paintToolbar(t);
  paintFollow(t);
  renderTabs();
  renderConns();
  renderFilesForActive();
  if (t) requestAnimationFrame(() => { fitTab(t); if (t.term) t.term.focus(); });
}

function createTab(conn) {
  const tab = {
    id: "t" + (++S.seq),
    conn: conn,
    pane: null, termEl: null, term: null, fit: null,
    sessionId: null, fp: "",
    path: "", entries: null, truncated: false, filesBusy: false,
    // 目录跟随：loginShell 由后端在开 shell 时顺带问出来；cwd 是终端最近一次报的当前目录；
    // follow 是用户开关；followOk 表示已经收到过 cwd；hookSent 表示提示符钩子已经打进这个 shell。
    loginShell: "", cwd: "", follow: true, followOk: false,
    hookSent: false, hookFailed: false, userTyped: false,
    _hookT: null, _hookF: null, _nextPath: null, _hasNext: false,
    kind: "wait", text: "连接中…"
  };
  const pane = document.createElement("div");
  pane.className = "sh-pane";
  const termEl = document.createElement("div");
  termEl.className = "sh-term";
  pane.appendChild(termEl);
  $("#shTermBox").appendChild(pane);
  tab.pane = pane;
  tab.termEl = termEl;
  S.tabs.push(tab);
  S.lastConn = conn;
  activate(tab.id);
  initTerm(tab);
  connectTab(tab);
  return tab;
}

function pickConn(conn) {
  S.lastConn = conn;
  const mine = tabsOf(conn.id);
  if (!mine.length) createTab(conn);
  else activate(mine[mine.length - 1].id);
}

function addTabForCurrent() {
  const t = activeTab();
  const conn = t ? t.conn : S.lastConn;
  if (!conn) { toast("先从左侧点一个连接（或在卡片上点「新终端」）", "err"); return; }
  createTab(conn);
}

/* ==================================================================== 连接 / 断开 */
async function connectTab(tab) {
  if (!S.tabs.includes(tab)) return;
  if (tab.sessionId) await disconnectTab(tab, false);
  if (!S.tabs.includes(tab)) return;
  tab.entries = null;
  tab.truncated = false;
  tab.path = "";
  if (tab.id !== S.active) activate(tab.id);
  initTerm(tab);
  fitTab(tab);
  ensureStream();
  const c = tab.conn;
  setTabStatus(tab, "wait", "连接中… " + c.username + "@" + c.host);
  tab.fp = "";
  if (tab.id === S.active) paintToolbar(tab);
  const j = await api("/api/ssh/sessions", {
    connId: Number(c.id),
    clientId: S.clientId,
    cols: tab.term ? (tab.term.cols || 120) : 120,
    rows: tab.term ? (tab.term.rows || 32) : 32
  });
  if (!S.tabs.includes(tab)) {
    if (j && j.ok && j.sessionId) api("/api/ssh/sessions/" + encodeURIComponent(j.sessionId) + "/close", {});
    return;
  }
  if (!j.ok) {
    const why = j.error || "未知错误";
    if (tab.term) tab.term.write("\r\n\x1b[38;5;210m[连接失败] " + why + "\x1b[0m\r\n");
    setTabStatus(tab, "err", "连接失败");
    paintFollow(tab);
    toast(why, "err");
    return;
  }
  tab.sessionId = j.sessionId;
  tab.fp = j.hostKeyFingerprint || "";
  tab.loginShell = j.loginShell || "";
  tab.cwd = ""; tab.followOk = false;
  tab.hookSent = false; tab.hookFailed = false; tab.userTyped = false;
  clearHookTimers(tab);
  if (tab.term) {
    tab.term.reset();
    tab.term.write("\r\n\x1b[38;5;110m[已连接 " + c.name + "]\x1b[0m\r\n");
  }
  setTabStatus(tab, "ok", "已连接 " + c.username + "@" + c.host + ":" + c.port);
  paintToolbar(tab);
  paintFollow(tab);
  if (tab.term) tab.term.focus();
  loadFiles(tab, "");
  armHook(tab);
}

/** 整页一条输出流：帧里带 sid，写到对应标签；流断了这一页所有终端一起收尾。 */
function ensureStream() {
  if (S.es) return;
  const es = new EventSource(shApi("/api/ssh/stream?clientId=" + encodeURIComponent(S.clientId)));
  S.es = es;
  S.streamReady = false;
  es.addEventListener("ready", () => {
    if (S.es === es) S.streamReady = true;
  });
  es.addEventListener("out", ev => {
    if (S.es !== es) return;
    let f;
    try { f = JSON.parse(ev.data); } catch (e) { return; }
    const tab = S.tabs.find(t => t.sessionId === f.sid);
    if (tab && tab.term && f.b64) {
      tab.term.write(bytesFromB64(f.b64));
      armHook(tab);                      // 输出停了这么久，大概回到提示符了，可以装钩子
    }
  });
  es.addEventListener("ping", () => { });
  es.addEventListener("exit", ev => {
    if (S.es !== es) return;
    let f;
    try { f = JSON.parse(ev.data); } catch (e) { return; }
    const tab = S.tabs.find(t => t.sessionId === f.sid);
    if (tab) endTab(tab, "err", "已断开", "终端已断开" + (f.reason ? "：" + f.reason : ""));
  });
  es.onerror = () => {
    if (S.es !== es) return;
    // 服务端在流断开时已经把这一页的 SSH 会话都收掉了，再连回来也没用；主动收尾。
    try { es.close(); } catch (e) { }
    S.es = null;
    S.streamReady = false;
    S.tabs.filter(t => t.sessionId).forEach(t =>
      endTab(t, "err", "连接失败（输出流断开）", "输出流断开"));
  };
}

/** 会话结束但保留标签和已滚动出来的内容：手动断开、远端退出、流中断都走这里。 */
function endTab(tab, kind, text, note) {
  tab.sessionId = null;
  tab.fp = "";
  tab.cwd = ""; tab.followOk = false;
  tab.hookSent = false; tab.hookFailed = false; tab.userTyped = false;
  clearHookTimers(tab);
  if (note && tab.term) tab.term.write("\r\n\x1b[38;5;214m[" + note + "]\x1b[0m\r\n");
  setTabStatus(tab, kind, text);
  if (tab.id === S.active) {
    paintToolbar(tab);
    paintFollow(tab);
    renderFilesForActive();
  }
}

async function disconnectTab(tab, manual) {
  if (!tab) return;
  const sid = tab.sessionId;
  if (!sid) {
    if (manual) toast("这个终端已经断开了", "ok");
    return;
  }
  endTab(tab, "", "已断开", "客户端主动断开");
  await api("/api/ssh/sessions/" + encodeURIComponent(sid) + "/close", {});
  if (manual) toast("已断开", "ok");
}

function disconnectActive(manual) {
  const t = activeTab();
  if (!t) { if (manual) toast("当前没有终端", "ok"); return; }
  return disconnectTab(t, manual);
}

async function closeTab(tab) {
  if (!tab || !S.tabs.includes(tab)) return;
  await disconnectTab(tab, false);
  const idx = S.tabs.indexOf(tab);
  if (idx < 0) return;
  S.tabs.splice(idx, 1);
  try { if (tab.term) tab.term.dispose(); } catch (e) { }
  tab.term = null;
  tab.pane.remove();
  if (S.active === tab.id) {
    const next = S.tabs[Math.min(idx, S.tabs.length - 1)] || null;
    S.active = next ? next.id : null;
  }
  refreshActive();
}

/* ==================================================================== 连接清单 */
async function loadConns(loud) {
  const list = $("#shConns");
  const j = await api("/api/ssh/connections");
  if (!j.ok) { list.innerHTML = `<div class="sh-empty">${esc(j.error || "读取失败")}</div>`; return; }
  S.conns = j.connections || [];
  // 连接被改名 / 改地址 / 删掉时，已开着的标签跟着同步；被删掉的整条连标签一起收起
  const gone = S.tabs.filter(t => !S.conns.some(c => Number(c.id) === Number(t.conn.id)));
  if (gone.length) {
    for (const t of gone) {
      try { if (t.term) t.term.dispose(); } catch (e) { }
      t.pane.remove();
      const i = S.tabs.indexOf(t);
      if (i >= 0) S.tabs.splice(i, 1);
    }
    if (!S.tabs.some(t => t.id === S.active)) S.active = null;
    refreshActive();
  } else {
    S.tabs.forEach(t => {
      const fresh = S.conns.find(c => Number(c.id) === Number(t.conn.id));
      if (fresh) t.conn = fresh;
    });
    renderTabs();
  }
  renderConns();
  if (loud) toast("连接名单已刷新（" + S.conns.length + " 条）", "ok");
}

function renderConns() {
  const list = $("#shConns");
  if (!S.conns.length) {
    list.innerHTML = `<div class="sh-empty">还没有连接<br>点右上角「新增」填一台机器</div>`;
    return;
  }
  const cur = activeTab();
  list.innerHTML = S.conns.map(c => `
    <div class="sh-conn${cur && Number(cur.conn.id) === Number(c.id) ? " on" : ""}" data-id="${c.id}">
      <div class="sh-conn-n">
        <span class="sh-conn-title" title="${esc(c.name)}">${esc(c.name)}</span>
        <span class="sh-badge">${c.auth_type === "key" ? "私钥" : "口令"}</span>
      </div>
      <div class="sh-conn-a">${esc(c.username)}@${esc(c.host)}:${esc(c.port)}</div>
      <div class="sh-conn-acts">
        <button data-act="new" type="button" title="给这台机器再开一个终端（不影响已开着的）">＋ 新终端</button>
        <button data-act="edit" type="button" title="编辑这条连接">编辑</button>
        <button data-act="del" class="sh-del" type="button" title="删除这条连接（它上面开着的终端会一起关闭）">删除</button>
      </div>
    </div>`).join("");
  $$("#shConns .sh-conn").forEach(el => {
    const c = S.conns.find(x => Number(x.id) === Number(el.dataset.id));
    if (!c) return;
    el.onclick = e => {
      const btn = e.target.closest && e.target.closest("button[data-act]");
      if (btn) {
        e.stopPropagation();
        if (btn.dataset.act === "edit") openEditor(c);
        else if (btn.dataset.act === "del") deleteConn(c);
        else if (btn.dataset.act === "new") createTab(c);
        return;
      }
      pickConn(c);
    };
  });
}

async function deleteConn(rec) {
  const mine = tabsOf(rec.id);
  const msg = "删除连接「" + rec.name + "」？"
    + (mine.length ? "这个连接上已打开的 " + mine.length + " 个终端会一起关闭。" : "");
  if (!await ahConfirm(msg)) return false;
  const j = await api("/api/ssh/connections/" + rec.id, null, "DELETE");
  if (!j.ok) { toast(j.error || "删除失败", "err"); return false; }
  for (const t of mine.slice()) {
    try { if (t.term) t.term.dispose(); } catch (e) { }
    t.pane.remove();
    const i = S.tabs.indexOf(t);
    if (i >= 0) S.tabs.splice(i, 1);
  }
  if (!S.tabs.some(t => t.id === S.active)) S.active = null;
  refreshActive();
  await loadConns(false);
  toast("已删除：" + rec.name, "ok");
  return true;
}

/* ==================================================================== 文件区（跟随当前标签） */
function fileMsg(text, isErr) {
  const el = $("#shFileMsg");
  el.textContent = text || "";
  el.className = "sh-filemsg" + (isErr ? " err" : "");
}

function renderFilesForActive() {
  const t = activeTab();
  if (!t) {
    $("#shPath").value = "";
    fileMsg("");
    $("#shFileList").innerHTML = `<div class="sh-empty">连接后在这里浏览远端文件</div>`;
    return;
  }
  if (t.entries) { applyFiles(t); return; }
  $("#shPath").value = t.path || "";
  fileMsg("列目录中…");
  $("#shFileList").innerHTML = `<div class="sh-empty">列目录中…</div>`;
  loadFiles(t, t.path || "");
}

function applyFiles(tab) {
  if (!tab || tab.id !== S.active) return;
  const entries = tab.entries || [];
  $("#shPath").value = tab.path || "/";
  fileMsg(entries.length + " 项" + (tab.truncated ? "（只显示前 5000 项）" : ""));
  renderFiles(entries);
}

async function loadFiles(tab, path) {
  if (!tab || !tab.conn) return;
  // 正在列的时候又来了一个新目录（比如连按两次 cd）：记下最后一个，这次回来再列，别把请求丢掉
  if (tab.filesBusy) { tab._nextPath = path == null ? "" : path; tab._hasNext = true; return; }
  tab.filesBusy = true;
  tab._hasNext = false;
  if (tab.id === S.active) fileMsg("列目录中…");
  const j = await api("/api/ssh/sftp/list?connId=" + encodeURIComponent(tab.conn.id)
    + "&path=" + encodeURIComponent(path == null ? "" : path));
  tab.filesBusy = false;
  if (!S.tabs.includes(tab)) return;
  const drain = () => {
    if (!tab._hasNext) return;
    const p = tab._nextPath;
    tab._hasNext = false; tab._nextPath = null;
    if (!S.tabs.includes(tab)) return;
    if ((p == null ? "" : p) !== (tab.path || "")) loadFiles(tab, p);
  };
  if (!j.ok) {
    if (tab.id === S.active) {
      fileMsg(j.error || "列目录失败", true);
      $("#shFileList").innerHTML = `<div class="sh-empty">${esc(j.error || "列目录失败")}</div>`;
    }
    drain();
    return;
  }
  tab.path = j.path || path || "/";
  tab.entries = j.entries || [];
  tab.truncated = !!j.truncated;
  applyFiles(tab);
  drain();
}

function renderFiles(entries) {
  const box = $("#shFileList");
  if (!entries.length) { box.innerHTML = `<div class="sh-empty">这个目录是空的</div>`; return; }
  box.innerHTML = entries.map(e => {
    const dir = !!e.dir;
    const icon = dir ? "▸ " : (e.link ? "↪ " : "· ");
    return `<div class="sh-frow" data-name="${esc(e.name)}" data-dir="${dir ? 1 : 0}">
      <span class="sh-fname${dir ? " sh-dirn" : ""}" title="${esc(e.name)}">${icon}${esc(e.name)}</span>
      <span class="sh-fsize">${dir ? "—" : esc(fmtSize(e.size))}</span>
      <span class="sh-fmtime">${esc(fmtTime(e.mtime))}</span>
      <span class="sh-fperms">${esc(e.perms || "")}</span>
      <span><button type="button" data-act="${dir ? "open" : "down"}">${dir ? "进入" : "下载"}</button></span>
    </div>`;
  }).join("");
}

function onFileClick(e) {
  const btn = e.target && e.target.closest ? e.target.closest("button[data-act]") : null;
  if (!btn) return;
  const row = btn.closest(".sh-frow");
  const tab = activeTab();
  if (!row || !tab) return;
  if (btn.dataset.act === "open") loadFiles(tab, joinPath(tab.path, row.dataset.name));
  else downloadFile(tab, row.dataset.name);
}

function onFileDblClick(e) {
  const nameEl = e.target && e.target.closest ? e.target.closest(".sh-fname") : null;
  if (!nameEl) return;
  const row = nameEl.closest(".sh-frow");
  const tab = activeTab();
  if (!row || !tab) return;
  if (row.dataset.dir === "1") loadFiles(tab, joinPath(tab.path, row.dataset.name));
  else downloadFile(tab, row.dataset.name);
}

function downloadFile(tab, name) {
  if (!tab || !tab.conn) return;
  const path = joinPath(tab.path, name);
  const url = shApi("/api/ssh/sftp/download?connId=" + encodeURIComponent(tab.conn.id)
    + "&path=" + encodeURIComponent(path));
  const a = document.createElement("a");
  a.href = url;
  a.download = name;
  document.body.appendChild(a);
  a.click();
  a.remove();
  toast("开始下载：" + name, "ok");
}

async function onUpload(files) {
  const tab = activeTab();
  const list = Array.from(files || []);
  if (!list.length) return;
  if (!tab || !tab.conn) { toast("先选一个连接再上传", "err"); return; }
  const dir = tab.path || ".";
  let okCount = 0;
  for (let i = 0; i < list.length; i++) {
    const f = list[i];
    const target = joinPath(dir, f.name);
    if (tab.id === S.active) {
      fileMsg("上传中 " + (i + 1) + "/" + list.length + "：" + f.name + "（" + fmtSize(f.size) + "）");
    }
    try {
      const r = await fetch(shApi("/api/ssh/sftp/upload?connId=" + encodeURIComponent(tab.conn.id)
        + "&path=" + encodeURIComponent(target)), {
        method: "POST", headers: { "Content-Type": "application/octet-stream" }, body: f
      });
      let j = null;
      try { j = await r.json(); } catch (e) { j = { ok: false, error: "HTTP " + r.status }; }
      if (j.ok) { okCount++; }
      else if (tab.id === S.active) {
        fileMsg("上传失败：" + f.name + " —— " + (j.error || ("HTTP " + r.status)), true);
      }
    } catch (e) {
      if (tab.id === S.active) fileMsg("上传失败：" + f.name + " —— " + (e && e.message || e), true);
    }
  }
  $("#shUpload").value = "";
  if (tab.id === S.active) {
    if (okCount === list.length) fileMsg("上传完成：" + okCount + " 个文件", false);
    else if (okCount > 0) fileMsg("部分完成：成功 " + okCount + " / " + list.length, true);
  }
  if (S.tabs.includes(tab)) loadFiles(tab, dir);
}

/* ==================================================================== 连接编辑弹屏 */
function openEditor(rec) {
  const isNew = !rec;
  const c = rec || { name: "", host: "", port: 22, username: "", auth_type: "password", timeout_ms: 15000 };
  const mask = modal(`
    <div class="sh-modal-h">${isNew ? "新增 SSH 连接" : "编辑 SSH 连接"}
      <button class="sh-x" data-act="close" title="关闭">×</button>
    </div>
    <div class="sh-modal-b">
      <div class="sh-grid">
        <label>名称（唯一）
          <input id="shFName" value="${esc(c.name)}" placeholder="例：测试机 10.0.0.8">
        </label>
        <label>主机
          <input id="shFHost" value="${esc(c.host)}" placeholder="IP 或域名">
        </label>
        <label>端口
          <input id="shFPort" type="number" min="1" max="65535" value="${esc(c.port || 22)}">
        </label>
        <label>用户名
          <input id="shFUser" value="${esc(c.username)}" placeholder="root / your-user">
        </label>
        <label>认证方式
          <select id="shFAuth">
            <option value="password"${c.auth_type === "password" ? " selected" : ""}>口令</option>
            <option value="key"${c.auth_type === "key" ? " selected" : ""}>私钥</option>
          </select>
        </label>
        <label>连接超时（毫秒）
          <input id="shFTimeout" type="number" min="3000" max="120000" step="1000" value="${esc(c.timeout_ms || 15000)}">
        </label>
        <label class="sh-wide" id="shPassRow">口令
          <input id="shFPass" type="password" autocomplete="new-password"
            placeholder="${isNew ? "登录口令" : "留空＝不修改已存的口令"}">
        </label>
        <label class="sh-wide" id="shKeyRow">私钥内容
          <textarea id="shFKey" spellcheck="false"
            placeholder="${isNew ? "把私钥内容整段粘进来（PEM / OpenSSH，RSA / ECDSA）" : "留空＝不修改已存的私钥"}"></textarea>
          <div class="sh-hint">私钥不落明文：只存 AES-GCM 密文，接口从不回显。Ed25519 私钥需要额外算法库，暂不支持（可用口令登录）。</div>
        </label>
        <label class="sh-wide" id="shPassphraseRow">私钥口令（私钥有加密口令才填）
          <input id="shFPassphrase" type="password" autocomplete="new-password"
            placeholder="${isNew ? "没有就留空" : "留空＝不修改"}">
        </label>
      </div>
      <div class="sh-check" id="shCheckBox"></div>
      <div class="sh-hint" style="margin-top:8px">
        主机指纹首次自动接受（与 FinalShell 默认一致），连上后工具栏会显示本次指纹；不做 known_hosts 校验。
      </div>
    </div>
    <div class="sh-modal-f">
      ${isNew ? "" : `<button class="sh-danger" data-act="del" type="button">删除</button>`}
      <span class="sh-sp"></span>
      <button data-act="test" type="button" title="先保存，再连一次看认证是否通过">保存并测试</button>
      <button data-act="save" type="button">保存</button>
      <button data-act="cancel" type="button">取消</button>
    </div>`);

  const q = s => $(s, mask);
  const authToggle = () => {
    const key = q("#shFAuth").value === "key";
    q("#shPassRow").style.display = key ? "none" : "";
    q("#shKeyRow").style.display = key ? "" : "none";
    q("#shPassphraseRow").style.display = key ? "" : "none";
  };
  q("#shFAuth").addEventListener("change", authToggle);
  authToggle();

  const close = () => mask.remove();
  const showCheck = (ok, text) => {
    const box = q("#shCheckBox");
    box.className = "sh-check show " + (ok ? "ok" : "err");
    box.textContent = text;
  };

  const save = async (thenTest) => {
    const key = q("#shFAuth").value === "key";
    const body = {
      id: isNew ? null : c.id,
      name: q("#shFName").value.trim(),
      host: q("#shFHost").value.trim(),
      port: Number(q("#shFPort").value || 22),
      username: q("#shFUser").value.trim(),
      authType: q("#shFAuth").value,
      password: q("#shFPass").value,
      privateKey: q("#shFKey").value,
      keyPassphrase: q("#shFPassphrase").value,
      timeoutMs: Number(q("#shFTimeout").value || 15000)
    };
    if (isNew && !key && !body.password) { toast("新连接要填口令（确实没有口令就改用私钥登录）", "err"); return; }
    if (isNew && key && !body.privateKey.trim()) { toast("私钥登录要粘贴私钥内容", "err"); return; }
    const j = await api("/api/ssh/connections", body);
    if (!j.ok) { toast(j.error || "保存失败", "err"); return; }
    const id = Number(j.id);
    await loadConns(false);
    const saved = S.conns.find(x => Number(x.id) === id);
    // 已开着的标签沿用这条连接时，换成新读到的对象（名称 / 地址可能变了）
    S.tabs.forEach(t => { if (Number(t.conn.id) === id && saved) t.conn = saved; });
    renderTabs();
    toast("已保存：" + body.name, "ok");
    if (!thenTest) { close(); return; }
    showCheck(true, "已保存，正在连接测试…");
    const r = await api("/api/ssh/connections/" + id + "/check", {});
    if (r.ok) {
      showCheck(true, "认证通过。服务器：" + (r.serverVersion || "—")
        + "\n主机指纹（未校验）：" + (r.hostKeyFingerprint || "—"));
    } else {
      showCheck(false, "已保存，但连不上：" + (r.error || "未知错误"));
    }
  };

  mask.addEventListener("click", async e => {
    if (e.target === mask) { close(); return; }
    const b = e.target.closest && e.target.closest("button[data-act]");
    if (!b) return;
    const act = b.dataset.act;
    if (act === "close" || act === "cancel") close();
    else if (act === "save") save(false);
    else if (act === "test") save(true);
    else if (act === "del") {
      const done = await deleteConn(c);
      if (done) close();
    }
  });
  setTimeout(() => { const f = q("#shFName"); if (f) f.focus(); }, 30);
}

/* ==================================================================== 注册页面 */
/** 让整页铺满当前可视区（量的是 .main 的真实高度），再按新高度重排终端。 */
function fitPage() {
  if (typeof window.fitMainView === "function") window.fitMainView("#v-sshconsole");
}
function enter() {
  mount();
  loadConns(false);
  requestAnimationFrame(() => { fitPage(); setTimeout(fitActive, 0); });
}
/* 窗口尺寸/顶栏变化后重新量一次：不重排的话 xterm 还按旧高度切行，底部会留空。 */
let fitTimer = null;
window.addEventListener("resize", () => {
  if (!S.mounted || $("#v-sshconsole").hidden) return;
  clearTimeout(fitTimer);
  fitTimer = setTimeout(() => { fitPage(); fitActive(); }, 120);
});

window.AgentHubViews = window.AgentHubViews || {};
window.AgentHubViews.sshconsole = { enter: enter };

})();
