/* AgentHub 前端：左侧八个视图（0.9 起「任务」并进「会话·任务」）+ 深浅双主题。
   无框架、无构建步骤：所有渲染都是字符串模板 + 事件绑定，改完全站刷新即可。 */
/* 手机/局域网访问的令牌落地（第六十二批，最先执行）：入口地址带 ?t=令牌 → 写进 cookie
   （之后的 API 请求由浏览器自动带上，jget/jpost/EventSource 都不用改）→ 把地址栏里的令牌
   清掉（防截图/转发时把凭证一起发出去）。本机使用地址里从来没有 t，这段等于没跑。 */
(function () {
  try {
    const q = new URLSearchParams(location.search);
    const t = q.get('t');
    if (t) {
      document.cookie = 'ah_t=' + encodeURIComponent(t) + '; path=/; SameSite=Lax; max-age=31536000';
      history.replaceState(null, '', location.pathname + location.hash);
    }
    // 密码登录页跳回来带的 ?st=会话：存进 sessionStorage（之后每个请求走请求头），并把地址栏清干净。
    // 不依赖 Cookie——手机侧的浏览器不一定存 Cookie，只靠它后面的接口会全部 403。
    const st = q.get('st');
    if (st) {
      try { sessionStorage.setItem('ah_s', st); } catch (e) { /* 存不进就只剩 Cookie 那一路 */ }
      history.replaceState(null, '', location.pathname + location.hash);
    }
  } catch (e) { /* 本机使用没有 t，这段永远不会走 */ }
})();
const $ = (s) => document.querySelector(s);
const $$ = (s) => [...document.querySelectorAll(s)];

const ST_ZH = { draft:'草稿', routed:'已路由', queued:'排队中', running:'执行中',
  awaiting_approval:'等待审批', succeeded:'成功', failed:'失败', cancelled:'已取消' };
// 「跑完了没有」全界面只认这一处口径：恒显状态条要按它从"执行中"翻成终态，
// 再靠 SSE 的 done 事件单独猜一份，就会出现在页面开着、任务早结束了，计时却一直涨。
const isTerminal = (s) => ['succeeded', 'failed', 'cancelled'].includes(s);
// 顶栏那条是「并发写隔离 <值>」，值里不许再出现「并发…隔离」四个字（原来 fanout 的值是
// 「并发时隔离」，跟标签挨在一起读成「并发写隔离 并发时隔离」，看着像界面自己重复了一遍）
const WT_MODE_ZH = { fanout:'仅赛马时开', always:'凡写任务都开', never:'不开（同目录直写）' };
// 串联（W3）只有两段，段名是后端 tasks.stage 的取值，界面不再造第三种
const STAGE_ZH = { plan: '方案段', dev: '开发段', review: '审查段' };
const STAGE_ORDER = { plan: 0, dev: 1, review: 2 };
/* 串联的三种形态（第九十七批加了「方案 → 实现」）。父任务的 agentId 是哪种、就照哪种说话：
   几段、药丸上写什么、哪段只读、哪一段要等前一段跑完才建。界面文字只从这里取，不在各处再手写「两段」。
   段名里改文件的那一段统一叫「开发段」（方案 → 实现链里它就是实现方）。 */
const CHAIN_KIND = {
  'orchestrator:chain': { n: 2, label: '开发→审查', tab: '两段串联', ro: '审查段固定只读', write: '开发段', stages: ['dev', 'review'] },
  'orchestrator:plan': { n: 2, label: '方案→实现', tab: '方案与实现', ro: '方案段固定只读', write: '开发段（实现）', stages: ['plan', 'dev'] },
  'orchestrator:plan-review': { n: 3, label: '方案→实现→审查', tab: '三段串联', ro: '方案段与审查段固定只读', write: '开发段（实现）', stages: ['plan', 'dev', 'review'] },
};
function chainKind(t) { return t ? CHAIN_KIND[t.agentId] || null : null; }
function isChain(t) { return !!chainKind(t); }
/** 这条链按形态该有、但库里还没建出来的段（后面的段要等前面的跑完才创建）：[{stage, why}]。 */
function chainPending(t, kids) {
  const k = chainKind(t);
  if (!k) return [];
  const have = new Set((kids || []).map(c => c.stage));
  return k.stages.filter(s => !have.has(s)).map(s => ({ stage: s,
    why: s === 'plan' ? '方案段是第一段' : (s === 'dev' ? '要等方案段跑完且成功才建' : '要等实现段跑完且成功才建') }));
}
const EV_ZH = { run_started:'开始', status:'状态', message:'回复', thought:'思考',
  tool_call:'工具调用', tool_result:'工具结果', plan_update:'计划', usage:'用量',
  approval:'审批', ask_user:'方案确认', artifact:'交付物 diff', artifact_none:'没有生成 diff（有原因）', changed_files:'变更文件', result:'最终结果',
  partial_result:'部分结果（这一轮没跑完）',
  summary:'赛马汇总', error:'错误', fs_read:'读文件', fs_write:'写文件', fs_write_denied:'写文件被拦',
  applied:'交付物已落地', apply_failed:'落地失败',
  worktree:'独立工作树', worktree_released:'工作树回收',
  chain:'串联阶段', retry:'单独重跑', project_brief:'项目说明', global_memory:'全局规范',
  skill_catalog:'技能目录',
  skill_pinned:'点名技能',
  subagent:'子 Agent',
  relay_question:'代收问卷',
  prompt_transport_warn:'提示词传输告警',
  attachments:'本次带的图',
  channel_ready:'通道就绪', progress:'执行心跳', workspace_context:'目录上下文',
  model_set:'模型已点名', metric:'指标落库', acp_session:'agent 会话',
  permission_denied:'权限被拒', background:'后台命令' };
// SSE 订阅名单由上面的中文表推导：新事件类型只要有中文名就会实时出现在时间线上，
// 不必再到第二处补名单（曾经漏了 worktree / chain，只能刷页面才看得到）。
const EV_LIVE = [...new Set([...Object.keys(EV_ZH), 'done'])];
/* ACP 的 plan 更新：entries[{content,priority,status}]，状态三档 pending/in_progress/completed。
   平台拆解（source=platform）同形，只多 approximate / final / outcome；状态词别的通道以后报别的词
   就原样显示那个词，不硬塞成「已完成」——计划是谁说的，界面就怎么标。 */
const PLAN_ST = { completed: ['✔', '已完成'], in_progress: ['●', '进行中'], pending: ['○', '待办'],
  failed: ['✕', '失败'] };
function planEntries(dataJson) {
  let j; try { j = JSON.parse(dataJson || '{}'); } catch { return null; }
  const arr = Array.isArray(j.entries) ? j.entries : (Array.isArray(j.plan) ? j.plan : null);
  if (!arr) return null;
  return arr.map(x => ({
    content: String((x && (x.content ?? x.title ?? x.text)) || '').trim() || '（这一步没写内容）',
    status: String((x && x.status) || '').trim(),
    priority: String((x && x.priority) || '').trim(),
  }));
}
/** 进度面板里的一帧 plan_update：来源（platform＝平台拆的 / agent＝通道自己给的）+ 状态 + 步骤。
    没有 entries 的帧（拆解中 / 拆解失败 / 不拆）也要保留，界面靠它明说当前处在哪种情况。 */
function livePlan(dataJson) {
  let j; try { j = JSON.parse(dataJson || '{}'); } catch { return null; }
  const entries = planEntries(dataJson);
  return { source: j.source === 'platform' ? 'platform' : 'agent',
    state: String(j.state || ''), error: String(j.error || ''), skip: String(j.skip || ''),
    approximate: !!j.approximate, final: !!j.final, outcome: String(j.outcome || ''),
    entries: entries && entries.length ? entries : null };
}
function planLine(p) {
  const s = PLAN_ST[p.status] || ['·', p.status || '状态未给'];
  return `${s[0]} ${p.content}（${s[1]}）`;
}
// 与后端 TaskService.PARTIAL_MARK 同字：被掐掉那一轮保住的部分产出，结果列与消息正文都用这一行打头。
const PARTIAL_MARK = '【部分结果：这一轮没有跑完】';
const MET_ZH = { queue_wait_ms:'排队等待', run_ms:'执行耗时', first_output_ms:'首字延迟',
  exit_code:'退出码', http_status:'HTTP 状态', gateway_attempts:'网关实发次数',
  stdout_bytes:'stdout 字节', stderr_bytes:'stderr 字节',
  frames:'协议帧/JSON行', sse_chunks:'SSE 片段', sse_lines:'SSE 行', events:'事件数',
  approval_wait_ms:'审批等待', acp_frames:'ACP 帧', files_written:'直接写入文件数',
  writer_rounds:'执行器校验轮数', agent_rounds:'平台 Agent 轮次',
  agent_commands:'平台 Agent 跑过的命令数',
  thought_chars:'思考字数', model_set_ms:'模型设定耗时',
  model:'实际使用的模型', tokens_in:'输入 token', tokens_out:'输出 token', tokens_cache:'缓存命中 token',
  // 通道自报的兜底口径（metrics.extra）：只在它自己一条 usage 都不发时才有意义，行名要写清是谁报的
  tokens_reported_zero:'这一家自己把 token 报成 0', context_usage_ratio:'上下文占用比例（通道自报）',
  cost_usd:'成本', tool_calls:'工具发起次数', tool_ok:'工具成功回执', tool_fail:'工具失败回执',
  tools:'每工具明细', state:'终态', agent_id:'执行通道', task_id:'任务号', archive:'运行档案目录',
  updated_at:'落盘时间' };
/* token 的三档口径（界面与任务列表都要用同一句话，别在两处各写一套）：
   库里 NULL＝这一家根本没发用量帧（ACP 那几家实测一条都不发），或者这条任务跑在分档采集之前；
   库里 0 且带 tokens_reported_zero＝它自己回包里就是 0；库里 0 不带标记＝真的一个 token 没用。
   这三档绝不能都显示成 0——用户据此会以为"免费额度用完了"或"平台没在统计"。 */
const NO_USAGE = '未采集（这一家没回报用量帧，或这条早于分档采集上线）';
/** 落盘指标 + 通道自报口径（metrics.extra 里那份 JSON）摊平成一层：界面各处只认这一份，不各解析一次。 */
function metricsFlat(t) {
  const m = (t && t.metrics) || {};
  try { return Object.assign({}, m, m.extra ? JSON.parse(m.extra) : {}); }
  catch (e) { return Object.assign({}, m); }   // extra 读不出来就当没有它，别让整块指标跟着消失
}
/** 一行 token 的中文口径：给详情页头部、列表与对比栏共用。 */
function tokenPhrase(t) {
  if (!t) return NO_USAGE;
  // 没带指标行的对象（列表里的行）只能给 Task 表那两个原始数，并写清这一档分不清 0 和未采集
  if (!t.metrics) return `输入 ${fmtTok(t.tokensIn)} / 输出 ${fmtTok(t.tokensOut)}（这条没读到指标行，分不清是真的 0 还是没采集）`;
  const m = metricsFlat(t);
  const zero = Number(m.tokens_reported_zero || 0);
  const has = m.tokens_in != null || m.tokens_out != null;
  if (!has) return NO_USAGE;
  if (zero) return `输入 ${fmtTok(Number(m.tokens_in))} / 输出 ${fmtTok(Number(m.tokens_out))}（这一家自己把 token 报成 0，原始帧如此）`;
  return `输入 ${fmtTok(Number(m.tokens_in))} / 输出 ${fmtTok(Number(m.tokens_out))}`;
}
/* 独立页面的注册表：每加一个独立菜单（SQL 台、Redis 操作台…）只在自己的脚本里登记，
   本文件不再一页一页地加名字。约定 window.AgentHubViews = { 视图名: { enter } }。 */
const VIEWS = ['console','sessions','workspaces','agents','integrations','providers','tools','skills','board','approvals','metrics','help'];
Object.keys(window.AgentHubViews || {}).forEach(k => { if (!VIEWS.includes(k)) VIEWS.push(k); });

let view = 'console';
let currentTask = null, es = null, selId = null, openTab = 'tl', liveSt = null;
let taskSeq = 0, taskListSeq = 0;
// 任务列表轮询自适应：没有进行中的轮次时 10 秒刷一次就够，有在跑的才保持 3 秒。
let anyLive = false, lastTaskPollAt = 0;
// 列表轮询的「没变就不重画」签名：数据没动就不换 innerHTML，连输入草稿/焦点/选中态都不会被打扰。
let lastTaskListHtml = '', lastTaskCountText = '';
let cfg = { approvalTimeoutSec: 30, verbose: true, fanoutSummary: true,
  fanoutAllowWrite: false, fanoutDefaults: [], maxRunning: 3, defaultModel: '',
  worktreeMode: '—', worktreeKeep: false, worktreeDir: '',
  chainReviewer: '', chainReviewChars: 6000,
  /** 桌面通知状态：null＝还没从服务取到过（不等于「关着」，界面要能分清这两种）。 */
  notify: null,
  /** 项目说明注入的配置口径：同样 null＝没取到过，不是「关着」。 */
  projectBrief: null,
  /** 带图上限（张数 / 单张 KB / 视觉模型特征词）：null＝还没从服务取到过，控件不拦人只说明。 */
  vision: null };
let agents = [], allTasks = [], workspaces = [];
let tempDir = '';                      // 没登记过、临时「浏览…」选来的目录
const pendingAp = new Set();
/** taskId → 该任务当前待审批请求的发起时间（毫秒字符串），倒计时以库里这个值起算。 */
const apAt = new Map();
/** taskId → 该任务当前那条待审批请求原文（要拿它的 id 与选项，才能在当前页直接处置而不用跳视图）。 */
const apReq = new Map();
/** 审批 id → 用户在「我自己写」那一格里敲到一半的正文。
 *  审批列表每 2 秒整屏重画一次（refreshApprovals 直接换 innerHTML），不把这层存下来，
 *  人打到一半的字会被下一次重画收走——这不是体验优化，是这条输入框能不能用的前提。 */
const apFree = new Map();
/** 上一次真正写进 DOM 的审批区签名：待审批列表、最近处置、通知状态都没变时跳过一次整屏重画。 */
let apRenderSig = '';
function waitingAp(t) { return t.state === 'running' && pendingAp.has(t.id); }

/* 平台模式（统一端口 /hub）下所有接口与静态资源带前缀；独立运行（根路径）保持原样。 */
const HUB_BASE = (location.pathname === '/hub' || location.pathname.startsWith('/hub/')) ? '/hub' : '';
const WEB_BASE = HUB_BASE + '/web';
const hubUrl = u => (HUB_BASE && typeof u === 'string' && u.startsWith('/api/')) ? HUB_BASE + u : u;

/* 请求层统一出口：所有 /api 调用都走这里，三件事只做一遍——
   ① 超时（AbortController）：默认 30 秒，构建/远程 git 这类慢接口单独放宽，不让界面无限转圈；
   ② 检查 r.ok：HTTP 非 2xx 时若后端回的是 JSON 错误体照旧返回（老调用点读 r.error 不变），
      不是 JSON 就包成 {ok:false,error:'HTTP …'}，响应不是 JSON 也明确报错而不是把 HTML 当数据；
   ③ 只对 GET 的网络失败重试一次；POST/PUT/DELETE/PATCH 绝不盲目重试（改数据接口可能已经落盘，重发会写两次）。 */
const REQ_TIMEOUT_MS = 30000;
const REQ_LONG = [
  [/\/api\/mvn\/run(\/|$)/, 600000],
  [/\/api\/git\/(push|pull|fetch|clone|commit)(\/|$)/, 120000]
];
function reqTimeoutFor(u, opts) {
  if (opts && opts.timeoutMs > 0) return opts.timeoutMs;
  const p = String(u || '').split('?')[0];
  for (const [re, ms] of REQ_LONG) if (re.test(p)) return ms;
  return REQ_TIMEOUT_MS;
}
/* 手机访问密码的会话（密码闸）：登录后存在 sessionStorage，每个请求走请求头带上去——本机使用时这里是空的，什么都不带。
   SSE 连接没法带请求头，那两处改走 URL 参数 st（见 hubStreamUrl）。 */
function lanSession() { try { return sessionStorage.getItem('ah_s') || ''; } catch (e) { return ''; } }
/* /api/tasks/<id>/stream 这类 SSE 地址统一从这里出：带了会话就挂上 st，否则原样。 */
function hubStreamUrl(u) {
  const s = lanSession();
  return s ? hubUrl(u) + (u.includes('?') ? '&' : '?') + 'st=' + encodeURIComponent(s) : hubUrl(u);
}
async function jreq(u, method, body, opts) {
  const url = hubUrl(u);
  const timeoutMs = reqTimeoutFor(url, opts);
  const idempotent = method === 'GET' || method === 'HEAD';
  const attempts = idempotent && !(opts && opts.retry === false) ? 2 : 1;
  for (let i = 0; i < attempts; i++) {
    const ctl = new AbortController();
    const timer = setTimeout(() => ctl.abort(), timeoutMs);
    let r, text;
    try {
      const init = { method, signal: ctl.signal };
      init.headers = {};
      if (body !== undefined) { init.headers['Content-Type'] = 'application/json'; init.body = JSON.stringify(body || {}); }
      const ss = lanSession();
      if (ss) init.headers['X-AgentHub-Session'] = ss;
      if (opts && opts.headers) init.headers = Object.assign(init.headers || {}, opts.headers);
      r = await fetch(url, init);
      text = await r.text();
    } catch (e) {
      clearTimeout(timer);
      const timedOut = e && e.name === 'AbortError';
      if (i + 1 < attempts && !timedOut) continue;
      const sec = Math.max(1, Math.round(timeoutMs / 1000));
      const err = new Error(timedOut
        ? `请求超时（${sec} 秒没回话）：${method} ${u}`
        : `请求没发出去（网络断开或服务没启动）：${method} ${u}`);
      err.cause = e; err.timedOut = timedOut;
      throw err;
    }
    clearTimeout(timer);
    let data = null;
    if (text) { try { data = JSON.parse(text); } catch (e) { data = null; } }
    // 密码闸：会话没了（过期 / 平台重启 / 换了密码）或者这个标签页从没登录过——弹密码框，登录成功后整页重载。
    // 只弹一次：并发的几十个请求同时 403 时，其余的静默返回这个错误，不叠出一摞弹层。
    if (r.status === 403 && data && data.needLogin) { lanLoginAsk(); return data; }
    if (r.ok) {
      if (data !== null) return data;
      if (!text) return {};
      return { ok: false, error: `服务返回的不是 JSON（HTTP ${r.status}）：` + text.slice(0, 200) };
    }
    if (data && typeof data === 'object' && !Array.isArray(data)) {
      if (!('error' in data) && !('ok' in data)) data.error = `HTTP ${r.status} ${r.statusText || ''}`.trim();
      data.httpStatus = r.status;
      return data;
    }
    return { ok: false, error: `HTTP ${r.status} ${r.statusText || ''}`.trim() + (text ? '：' + text.slice(0, 200) : ''), httpStatus: r.status };
  }
}
/** 高危写操作确认头：只有用户在某层确认弹窗里点过「确定」的那一发才带上这个头。 */
function riskHdr(scope) { return { headers: { 'X-AH-Confirm': scope } }; }
/* 手机访问密码框（密码闸）：页面已打开但会话没了——接口回 403 + needLogin 时弹出来；登录成功存会话、整页重载。
   这一层不走 jreq（那会再撞一次 403 又弹一层），直接 fetch 登录接口；同一时刻只弹一扇。 */
let lanLoginBox = false;
function lanLoginAsk() {
  if (lanLoginBox) return;
  const el = document.getElementById('lanLoginModal');
  if (!el) return;
  lanLoginBox = true;
  const inp = document.getElementById('lanLoginPw'), msg = document.getElementById('lanLoginMsg'), btn = document.getElementById('lanLoginOk');
  inp.value = ''; msg.textContent = ''; btn.disabled = false; btn.textContent = '进入';
  const go = async () => {
    const v = inp.value;
    if (!v) { msg.textContent = '请输入密码'; return; }
    btn.disabled = true; btn.textContent = '验证中…'; msg.textContent = '';
    try {
      const r = await fetch(hubUrl('/api/lan/login'), { method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ password: v }) });
      const j = await r.json();
      if (j && j.ok && j.session) {
        try { sessionStorage.setItem('ah_s', j.session); } catch (e) { /* 存不进就只剩 Cookie 那一路 */ }
        location.reload();
        return;
      }
      btn.disabled = false; btn.textContent = '进入'; inp.value = '';
      msg.textContent = (j && (j.error || j.hint)) || '密码不对';
    } catch (e) {
      btn.disabled = false; btn.textContent = '进入'; msg.textContent = '网络没通，再试一次';
    }
  };
  btn.onclick = go;
  inp.onkeydown = (e) => { if (e.key === 'Enter') { e.preventDefault(); go(); } };
  showModal(el);
  setTimeout(() => inp.focus(), 60);
}
async function jget(u, opts) { return jreq(u, 'GET', undefined, opts); }
async function jpost(u, body, opts) { return jreq(u, 'POST', body === undefined ? {} : body, opts); }
async function jdel(u, opts) { return jreq(u, 'DELETE', undefined, opts); }
async function jput(u, body, opts) { return jreq(u, 'PUT', body === undefined ? {} : body, opts); }
async function jpatch(u, body, opts) { return jreq(u, 'PATCH', body === undefined ? {} : body, opts); }
/** 全站唯一的转义出口。引号也在这一层转，不再只交给"属性专用"的那一层：
 *  以前 esc 只挡 & < >，于是凡是被它包过再拼进 `attr="…"` 的外部文本（模型回复里的锚点、路径、命令）
 *  都能用一个裸引号逃出属性、带出事 handler；补在调用点等于让 80 个拼接点各自记得挡一次。
 *  文本节点里多转的引号浏览器会照原样显示成 " 与 '，不影响阅读。 */
function esc(s) { const d = document.createElement('div'); d.textContent = s == null ? '' : String(s);
  return d.innerHTML.replace(/"/g, '&quot;').replace(/'/g, '&#39;'); }
/** 放进属性位的写法：口径与 esc 完全一致（引号已经收在 esc 里），留着这个名字只用来标出「这里插进属性」。 */
function escA(s) { return esc(s); }
/** 时间字段有两种来路：任务和会话从 Db 读出来是 long（JSON 里是数字），审批与授权走 String[] 槽位（是数字字符串）。
 *  以前这里直接 new Date(字符串)，审批中心那行「发起于」就显示成 Invalid Date。
 *  在出口统一转一次数字，别让每个调用点各自记得包 Number()；转不出数（null / 空 / 非数字）都算「没有时间」，显示破折号。 */
function fmtT(ms) { const n = Number(ms); return Number.isFinite(n) && n > 0 ? new Date(n).toLocaleTimeString('zh-CN', { hour12: false }) : '—'; }
function fmtDT(ms) { const n = Number(ms); return Number.isFinite(n) && n > 0 ? new Date(n).toLocaleString('zh-CN', { hour12: false }) : '—'; }
function fmtCost(c) { return c > 0 ? '$' + c.toFixed(4) : '免费/未计'; }
/** token 数动辄几万，直接铺一长串数字读不出来；null 与 0 要分开显示（0 是「真没命中」，null 是「通道没报」）。 */
function fmtTok(n) {
  if (n == null) return '未采到';
  if (n >= 1e6) return (n / 1e6).toFixed(2) + 'M';
  if (n >= 1e3) return (n / 1e3).toFixed(1) + 'k';
  return String(n);
}
function fmtMs(ms) {
  if (ms == null) return '—';
  ms = Number(ms);
  if (!ms) return '0 ms';
  return ms < 1000 ? ms + ' ms' : ms < 60000 ? (ms / 1000).toFixed(1) + ' s' : (ms / 60000).toFixed(1) + ' min';
}
function baseName(p) { const s = String(p || '').replace(/[\\/]+$/, ''); return s.split(/[\\/]/).pop() || s; }

/* ================= Markdown 渲染（零依赖、无构建） =================
   安全顺序是硬要求：整段先 esc() 转义，再把转义后的文本当纯文本套标签，
   所以模型输出里的 <script>/onerror 只会变成可见字符，永远成不了节点。
   链接额外过一遍 safeLink()：只放 http/https/mailto，并去掉引号防属性逃逸。 */
let mdOn = (() => { try { return localStorage.getItem('agenthub.md') !== 'off'; } catch (e) { return true; } })();

function safeLink(u) {
  const s = String(u || '').replace(/["'<>\s]/g, '');
  return /^(https?:|mailto:)/i.test(s) ? s : '';
}
/**
 * 一个 Markdown 链接该长成什么样。以前所有链接一律 target="_blank"，于是文档「目录」里的
 * [某节](#某节) 一点就开一个新标签页（用户报的「这种 MD 打开后链接点击有问题，直接弹出一个新页面了」）；
 * 相对路径 [附录](docs/x.md) 则被 safeLink 拒掉，永远只是灰字，点不动。现在按三类分开处理：
 * ① #锚点 → 不跳转、不开新页，在本块内容里找同名标题滚过去（见 jumpAnchor）；
 * ② http(s)/mailto → 站外内容，新标签页是对的，保持 target=_blank；
 * ③ 看起来是文件/目录的相对路径 → 按「当前打开文件所在目录」或「这一轮的工作区」解析后起弹层（见 openRelFile），
 *    含 .. 的一律不当链接（越界不该由前端替后端放行）。
 */
function mdLink(raw, text, url) {
  const u = String(url || '');
  if (u.startsWith('#')) {
    // 锚点原样进属性的话，模型写的 [#a" onclick="x](#a" onclick="alert(1)) 就能掀开这个属性。
    // esc 之后浏览器读 dataset 时自己会解回来，jumpAnchor 那边拿到的还是原文，锚点照样对得上。
    return `<a class="mda" data-anchor="${esc(u)}" title="跳到本文这一节：只在这块内容里滚动定位，不会开新页面、也不会离开平台">${text}</a>`;
  }
  const href = safeLink(u);
  if (href) return `<a href="${href}" target="_blank" rel="noopener">${text}</a>`;
  const rel = u.replace(/&quot;|&#39;/g, '');
  if (!rel.includes('..') && !/^(?:https?:|mailto:|data:|javascript:|\/\/)/i.test(rel)
      && /^(?:\.{0,2}\/)?[A-Za-z0-9 _\-./\u4e00-\u9fa5]+\.[A-Za-z0-9]{1,8}$/.test(rel)) {
    return `<a class="mdrel" data-rel="${rel}" title="相对路径：按当前打开文件所在目录（没开文件就按这一轮的工作区）拼成绝对路径，起弹层看正文">${text}</a>`;
  }
  return raw;                       // 认不出的写法原样留着，不硬造一个会跳走的链接
}
/** 标题/锚点归一化：跟 GitHub 那套近似（小写、空白变 '-'、只留字母数字下划线连字符，中文保留）。 */
function mdSlug(s) {
  return String(s == null ? '' : s)
    .replace(/<[^>]*>/g, '')                                   // 渲染用的标签（<code> 等）
    .replace(/&amp;/g, '&').replace(/&lt;/g, '<').replace(/&gt;/g, '>')
    .replace(/&quot;/g, '"').replace(/&#39;/g, "'")                 // esc 现在也转引号，这里跟着解一层，锚点两侧才对得齐
    .replace(/`|\*\*|\*|~~|__|_?_/g, '')                       // Markdown 记号
    .trim().toLowerCase().replace(/\s+/g, '-')
    .replace(/[^\p{L}\p{N}_-]/gu, '');
}
function mdInline(s) {
  return s
    .replace(/`([^`]+)`/g, '<code>$1</code>')
    .replace(/\*\*([^*]+)\*\*/g, '<b>$1</b>')
    .replace(/(^|[\s(（])\*([^*\n]+)\*/g, '$1<i>$2</i>')
    .replace(/~~([^~]+)~~/g, '<s>$1</s>')
    .replace(/\[([^\]]+)\]\(([^)\s]+)\)/g, (m, t, u) => mdLink(m, t, u))
    .replace(FP_RE, '<a class="fp" data-file="$1" title="点开看正文">$1</a>');
}
/* 正文里写出来的绝对路径（Windows 盘符或 / 开头、末段带扩展名）都变成可点开的链接。
   放在行内规则最后一步，连行内代码里的路径也能点——各家 Agent 报文件位置爱写成
   `C:\...\报告.md`，那正是用户想点开的那一条。
   前一个字符限定为行首/空白/括号/竖线/标签收尾（`>` 就是 <code> 那种收尾）：http URL 与
   href="…" 属性值里的斜杠因此不会被当成路径。目录段允许空格（本机工程名就带空格：D:\ai study\…），
   文件名段不允许空格——宁可这条不变成链接，也不能把「报告.md 见下文」吞成一个坏链接。 */
const FP_RE = /(?:(?<=^)|(?<=[\s([{|>]))((?:[A-Za-z]:[\\/]|\/)(?:[^<>"'`|\r\n\\/]+[\\/])*[^<>"'`|\r\n\\/ ]*\.[A-Za-z0-9]{1,8})(?![A-Za-z0-9\\/])/g;
function mdBlocks(chunk) {
  const lines = esc(chunk).split('\n');
  const flushP = () => { if (para.length) { out += `<p>${mdInline(para.join('\n')).replace(/\n/g, '<br>')}</p>`; para = []; } };
  const flushL = () => {
    if (ul.length) { out += '<ul>' + ul.map(x => `<li>${mdInline(x)}</li>`).join('') + '</ul>'; ul = []; }
    if (ol.length) { out += '<ol>' + ol.map(x => `<li>${mdInline(x)}</li>`).join('') + '</ol>'; ol = []; }
  };
  const flushQ = () => { if (quote.length) { out += `<blockquote>${mdInline(quote.join('\n'))}</blockquote>`; quote = []; } };
  const flushT = () => {
    if (!table) return;
    const cells = (r) => r.replace(/^\s*\|/, '').replace(/\|\s*$/, '').split('|').map(c => mdInline(c.trim()));
    const head = cells(table[0]);
    const body = table.slice(2);                     // 第 2 行是 |---|---| 分隔线
    out += `<table class="mdtb"><tr>${head.map(h => `<th>${h}</th>`).join('')}</tr>`
      + body.map(r => `<tr>${cells(r).map(c => `<td>${c}</td>`).join('')}</tr>`).join('') + '</table>';
    table = null;
  };
  let out = '', para = [], ul = [], ol = [], quote = [], table = null;
  for (const raw of lines) {
    const l = raw.replace(/\s+$/, '');
    if (!l.trim()) { flushP(); flushL(); flushQ(); flushT(); continue; }
    const th = l.match(/^(#{1,6})\s+(.*)$/);
    if (th) { flushP(); flushL(); flushQ(); flushT();
      // data-slug：目录里的 [某节](#某节) 靠它找到落点（同块内容内滚动，不开新页）
      out += `<h${th[1].length + 1} data-slug="${mdSlug(th[2])}">${mdInline(th[2])}</h${th[1].length + 1}>`; continue; }
    if (/^(-{3,}|\*{3,}|_{3,})$/.test(l.trim())) { flushP(); flushL(); flushQ(); flushT(); out += '<hr>'; continue; }
    if (/^\s*\|.*\|\s*$/.test(l)) { flushP(); flushL(); flushQ();
      if (!table) table = []; table.push(l.trim()); continue; }
    if (/^&gt;\s?/.test(l)) { flushP(); flushL(); flushT(); quote.push(l.replace(/^&gt;\s?/, '')); continue; }
    const li = l.match(/^(\s*)[-*+]\s+(.*)$/);
    if (li) { flushP(); flushQ(); flushT(); ol = [];
      const box = li[2].match(/^\[([ xX])\]\s+(.*)$/);
      ul.push(box ? (box[1] === ' ' ? '☐ ' : '☑ ') + box[2] : li[2]); continue; }
    const oi = l.match(/^(\s*)\d+[.)]\s+(.*)$/);
    if (oi) { flushP(); flushQ(); flushT(); ul = []; ol.push(oi[2]); continue; }
    flushL(); flushQ(); flushT(); para.push(l);
  }
  flushP(); flushL(); flushQ(); flushT();
  return out;
}
function mdToHtml(src) {
  const text = String(src == null ? '' : src).replace(/\r\n?/g, '\n');
  const parts = text.split('```');                     // 奇数段是围栏代码，内部一律不解析
  let out = '';
  for (let i = 0; i < parts.length; i++) {
    if (i % 2 === 0) { out += mdBlocks(parts[i]); continue; }
    let nl = parts[i].indexOf('\n'), lang = '', body = parts[i];
    const tag = nl < 0 ? parts[i] : parts[i].slice(0, nl);
    if (nl >= 0 && tag.trim() && tag.trim().length <= 24 && !tag.includes(' ')) { lang = tag.trim(); body = parts[i].slice(nl + 1); }
    if (/^(mermaid|mmd)$/i.test(lang)) { out += mmdBlock(body); continue; }
    if (!lang && looksTree(body)) { out += treeBlock(body); continue; }
    out += `<div class="mdcode"><div class="mdbar"><span class="l">${esc(lang || '代码')}</span>`
      + `<button class="ghost mini" data-mdcopy title="复制这块代码的原文（语言标签不算在内），一个字都不改">复制</button></div>`
      + `<pre>${esc(body.replace(/\n$/, ''))}</pre></div>`;
  }
  return out;
}
/* 围栏代码、ASCII 树的文字档、mermaid 源码、集成页草稿、交付物 diff——凡是「这段文字我要贴去别处」的块，
   头上都带一枚「复制」。手动框选长代码既慢又容易漏掉最后一行，所以这不是某一块的补丁，是全站一条委托：
   加一块可复制的内容＝给它一个宿主（.mdcode/.atree/.mmd，或任意带 data-mdcopy-host 的容器），按钮不用各写一份逻辑。
   取正文用 textContent 不用 innerText：原文那份 pre 平时是收起来的，藏着的元素 innerText 是空串。 */
document.addEventListener('click', async (e) => {
  const b = e.target.closest('[data-mdcopy]');
  if (!b) return;
  const box = b.closest('.mdcode, .atree, .mmd, [data-mdcopy-host]');
  const pre = box && box.querySelector('pre');
  if (!pre) return;
  const txt = pre.textContent;
  const old = b.textContent;
  try { await navigator.clipboard.writeText(txt); b.textContent = '已复制'; }
  catch { b.textContent = '复制失败'; }
  setTimeout(() => { b.textContent = old; }, 1200);
});
/* ================= ASCII 树 → 节点树图形 =================
   模型很爱在 ``` 围栏里用 ├── └── │ 画目录结构、Bean 装配关系（实测 t-79b41432 一次交了两棵）。
   当代码摊出来就是用户圈出来的那一坨：层级全靠肉眼数列空格，缩进一错位整棵树就白看。
   这里按分支符的列号还原父子层级，画成带连线的节点树；原文永远留在块里，一键切回去。 */
/** 保守判据：至少两行以分支符开头才算树；带方框角（┌┐）的是 ASCII 框图，不当树画。 */
function looksTree(body) {
  const ls = String(body).split('\n');
  let br = 0;
  for (const l of ls) {
    if (/[┌┐┬]/.test(l)) return false;
    if (/^[│┃\s]*[├└┗┕]/.test(l)) br++;
  }
  return br >= 2;
}
/** 一行拆成「名字 + 说明」：说明要么跟在 ← 后面，要么跟在 ──── 引导线后面（两种都是模型常用写法）。 */
function treeLabel(s) {
  let t = s.trim();
  let m = t.split(/\s*←\s*/);
  if (m.length >= 2) return { name: m[0].trim(), desc: m.slice(1).join(' ').trim() };
  m = t.split(/\s─+\s/);
  if (m.length >= 2) return { name: m[0].trim(), desc: m.slice(1).join(' ').trim() };
  return { name: t, desc: '' };
}
/**
 * 层级靠「分支符出现在第几列」还原：列号栈比死算缩进宽度稳（同一篇里既有 4 空格也有 5 空格缩进）。
 * 没有分支符的行：缩进/竖线开头的是上一条折下来的说明；顶格第一行是根；
 * 已经开过树又顶格另起一行（▼ 步骤、正文插一句）说明这坨不是纯树，返回 null 退回代码块——
 * 画歪比不画更糟。
 */
function treeParse(body) {
  const root = { name: '', desc: '', notes: [], kids: [] };
  const stack = [root];
  const cols = [];
  let hasRoot = false, sawBranch = false;
  for (const raw of String(body).replace(/\t/g, '    ').split('\n')) {
    if (!raw.trim()) continue;
    const i = Math.max(raw.lastIndexOf('├'), raw.lastIndexOf('└'), raw.lastIndexOf('┗'), raw.lastIndexOf('┕'));
    if (i >= 0) {
      while (cols.length && cols[cols.length - 1] >= i) { cols.pop(); stack.pop(); }
      cols.push(i); sawBranch = true;
      const node = Object.assign({ notes: [], kids: [] }, treeLabel(raw.slice(i + 1).replace(/^[─┃\s]+/, '')));
      stack[stack.length - 1].kids.push(node);
      stack.push(node);
      continue;
    }
    const attached = /^[│┃\s]/.test(raw);
    const t = raw.replace(/^[│┃\s]+/, '').trim();
    if (!t) continue;
    if (attached) {
      if (!hasRoot && !sawBranch) { Object.assign(root, treeLabel(t)); hasRoot = true; continue; }
      stack[stack.length - 1].notes.push(t);      // 续行：并进上一条，不另起节点
      continue;
    }
    if (!hasRoot && !sawBranch) { Object.assign(root, treeLabel(t)); hasRoot = true; continue; }
    return null;                                  // 顶格又另起一行：不是纯树，别硬画
  }
  if (!root.kids.length) return null;
  return root;
}
function treeUl(n, depth) {
  if (!n.kids.length) return '';
  return `<ul class="atreeul${depth === 0 ? ' root' : ''}">` + n.kids.map(k => {
    const de = [k.desc].concat(k.notes).filter(x => x).join(' ');
    return `<li><span class="nd"><b class="nm">${esc(k.name)}</b>${de ? `<span class="de">${esc(de)}</span>` : ''}</span>`
      + treeUl(k, depth + 1) + '</li>';
  }).join('') + '</ul>';
}
function treeBlock(body) {
  const src = body.replace(/\n$/, '');
  const root = treeParse(src);
  if (!root) return `<div class="mdcode"><div class="mdbar"><span class="l">代码</span>`
    + `<button class="ghost mini" data-mdcopy title="复制这块代码的原文（语言标签不算在内），一个字都不改">复制</button></div>`
    + `<pre>${esc(src)}</pre></div>`;
  const kids = treeUl(root, 0);
  return `<div class="atree">`
    + `<div class="mmdbar"><span class="l">结构图</span><span class="mmdst">${root.kids.length} 个一级节点 · 已画成节点树</span>`
    + `<button class="ghost mini" data-mdcopy title="复制这棵树的文字原文（按图形看时这份是收着的），一个字都不改">复制</button>`
    + `<button class="ghost mini" data-atxt title="这块本来就是文字画的树；切过来原样看，一个字都不改">看文字</button></div>`
    + `<div class="atreeout"><div class="aroot"><span class="nd"><b class="nm">${esc(root.name || '（根）')}</b>`
    + `${[root.desc].concat(root.notes).filter(x => x).length ? `<span class="de">${esc([root.desc].concat(root.notes).join(' '))}</span>` : ''}</span></div>`
    + kids + `</div>`
    + `<pre class="atreeoff off">${esc(src)}</pre></div>`;
}
document.addEventListener('click', (e) => {
  const b = e.target.closest('[data-atxt]');
  if (!b) return;
  const box = b.closest('.atree');
  const on = box.querySelector('.atreeout').classList.toggle('off');
  box.querySelector('.atreeoff').classList.toggle('off', !on);
  b.textContent = on ? '看图形' : '看文字';
});
/**
 * mermaid 围栏不再当纯文字摊出来：先放一个「等着画图」的容器，SVG 由 mmdPaint() 异步补
 * （库按需加载，见下面的 mermaid 段）。源码一直留在容器里，画不成时它就就地变回代码块，
 * 绝不出现「图没了、字也没了」的空白。
 */
function mmdBlock(body) {
  const src = body.replace(/\n$/, '');
  return `<div class="mmd" data-mmd="${encodeURIComponent(src)}">`
    + `<div class="mmdbar"><span class="l">mermaid</span><span class="mmdst">图形渲染中…</span>`
    + `<button class="ghost mini" data-mdcopy title="复制这张图的 mermaid 源码，贴去别处还能再画出来">复制</button>`
    + `<button class="ghost mini" data-mmdsrc title="这块图用的源码；画不成时也会自动摊开在这里">看源码</button></div>`
    + `<div class="mmdout"></div>`
    + `<pre class="mmdsrc off">${esc(src)}</pre></div>`;
}
/** 一块可切换「渲染 / 原文」的内容（原文永远在 DOM 里，切回去不用重取）。 */
function mdBox(txt) {
  const s = txt == null ? '' : String(txt);
  return `<div class="mdbox"><button class="ghost mini mdt" data-mdt>${mdOn ? '查看原文' : '查看渲染'}</button>`
    + `<div class="md${mdOn ? '' : ' off'}">${mdToHtml(s)}</div>`
    + `<pre class="mdsrc${mdOn ? ' off' : ''}">${esc(s)}</pre></div>`;
}
/* 内容像 Markdown 才用 mdBox（标题/列表/代码/表格/加粗），短句保持一行紧凑显示。
   正文里只要写出了绝对路径也算「像 Markdown」——否则「详见 C:\...\x.md」这一句会走纯文本分支，
   路径点不开，而用户抱怨的恰恰就是这一句。 */
function looksMd(s) {
  FP_RE.lastIndex = 0;   // 这个正则是 /g，test() 会挪 lastIndex：每次用完归零，免得下一次判断从半截开始
  return /```/.test(s) || /^\s*(#{1,6}\s|[-*+]\s|\d+[.)]\s|>\s|\|.*\|)/m.test(s)
    || /\*\*[^*\n]+\*\*/.test(s) || /\[[^\]\n]+\]\([^)\n]+\)/.test(s) || FP_RE.test(s);
}
function bodyBox(s) { return looksMd(s) ? mdBox(s) : `<div class="txt">${esc(s)}</div>`; }
/** 记忆这类长文的查看态：直接按 Markdown 渲染，不再带「查看原文」小开关（旁边那张卡自己有 看/改 开关）。 */
function memHtml(s) { return `<div class="md">${mdToHtml(s)}</div>`; }
document.addEventListener('click', (e) => {
  const b = e.target.closest('[data-mdt]');
  if (!b) return;
  const box = b.closest('.mdbox');
  const on = box.querySelector('.md').classList.toggle('off');
  box.querySelector('.mdsrc').classList.toggle('off', !on);
  b.textContent = on ? '查看渲染' : '查看原文';
});

/* ================= mermaid 图形渲染 =================
   库是打进 jar 的本地文件（web/vendor/mermaid.min.js，MIT），第一次真遇到 mermaid 块才加载：
   首屏不背这 5 MB，也不连任何外网。渲染范围靠 MutationObserver 兜住整页——界面到处在重绘
   （SSE 增量、视图切换、文件弹层、记忆查看态），挨个调用点补一遍必然会漏，观察 DOM 才是通用口径。 */
let mmdLib = null, mmdLoading = null, mmdSeq = 0, mmdTimer = 0;
const MMD_MAX = 40000;          // 超过这个长度多半是没流完的整段文本，不送进解析器

function mmdInit(m) {
  m.initialize({
    startOnLoad: false,
    securityLevel: 'strict',    // 模型写的图里不许塞 HTML/事件处理器
    theme: theme === 'light' ? 'default' : 'dark',
    fontFamily: getComputedStyle(document.body).fontFamily || 'system-ui',
  });
}
function mmdLoad() {
  if (mmdLib) return Promise.resolve(mmdLib);
  if (!mmdLoading) mmdLoading = new Promise((res, rej) => {
    const s = document.createElement('script');
    s.src = WEB_BASE + '/vendor/mermaid.min.js';
    s.onload = () => {
      const m = window.mermaid;
      if (!m) { mmdLoading = null; rej(new Error('库读进来了但没拿到 mermaid 对象')); return; }
      mmdInit(m); mmdLib = m; res(m);
    };
    s.onerror = () => { mmdLoading = null; rej(new Error('本地 /web/vendor/mermaid.min.js 没加载上（多半是没随 jar 打进包）')); };
    document.head.appendChild(s);
  });
  return mmdLoading;
}
/** 画不成时把原因写在块上、并把源码摊开——只留一句「渲染失败」等于什么都没说。 */
function mmdFail(n, msg) {
  n.classList.add('mmdfail');
  const st = n.querySelector('.mmdst');
  if (st) st.textContent = '没画成：' + msg;
  const src = n.querySelector('.mmdsrc');
  if (src) src.classList.remove('off');
}
async function mmdPaint() {
  const nodes = $$('.mmd:not([data-mmdstate])');
  if (!nodes.length) return;
  let lib;
  try { lib = await mmdLoad(); } catch (e) { nodes.forEach(n => mmdFail(n, e.message)); return; }
  for (const n of nodes) {
    n.dataset.mmdstate = 'wait';              // 先占位，这一轮不重复抓同一个节点
    const src = decodeURIComponent(n.dataset.mmd || '');
    if (!src.trim()) { mmdFail(n, '这块是空的'); continue; }
    if (src.length > MMD_MAX) { mmdFail(n, `源码 ${src.length} 字符，超过 ${MMD_MAX} 不上屏`); continue; }
    const id = 'mmd' + (++mmdSeq);
    const out = n.querySelector('.mmdout');
    try {
      await lib.parse(src);                   // 先单独体检：语法不通就直说，别甩一张空白图
      const { svg } = await lib.render(id, src);
      if (!svg || !svg.includes('<svg')) throw new Error('渲染器返回了空图形');
      out.innerHTML = svg;
      // 写完回头验一眼：库有时只回一个空串却不抛错，那时照样标「已渲染成图形」，
      // 用户看到的就是既没图也没字的空白块（这一版的坑就是这么来的）。
      if (!out.querySelector('svg')) throw new Error('图形写进容器后不见了');
      n.classList.add('mmddone');
      n.dataset.mmdstate = 'done';            // 留着标记：画完改 DOM 会再触发观察，不设就变成无限重画
      n.querySelector('.mmdst').textContent = '已渲染成图形';
    } catch (e) {
      // 失败也记状态——流式增量会把整块重画成新节点，新节点没这个标记，自然还会再试一次
      n.dataset.mmdstate = 'err';
      mmdFail(n, String((e && e.message) || e).replace(/\s+/g, ' ').slice(0, 180));
    } finally {
      // mermaid 画失败时会在 body 末尾留一个以 render id 命名的临时节点，要清掉；但同一个 id
      // 也被库设在返回的 <svg> 根元素上，画成功时 getElementById 先命中刚插进容器的那张图——
      // 照 id 清就等于把刚画好的图当场删掉，所以只清不属于本容器的那个。
      const stray = document.getElementById(id);
      if (stray && !n.contains(stray)) stray.remove();
    }
  }
}
/** 界面重绘很密，攒 350ms 再画一次；画完自己会再触发一遍观察，但那轮抓不到新节点就立刻返回。 */
function mmdSchedule() {
  if (mmdTimer) clearTimeout(mmdTimer);
  mmdTimer = setTimeout(() => { mmdTimer = 0; mmdPaint(); }, 350);
}
new MutationObserver(mmdSchedule).observe(document.body, { childList: true, subtree: true });
/** 换主题后已画好的图颜色就错了：清空重画（库只有真用过才加载，没用过无需处理）。 */
function mmdRecolor() {
  if (!mmdLib) return;
  mmdInit(mmdLib);
  $$('.mmd').forEach(n => { delete n.dataset.mmdstate; n.classList.remove('mmddone', 'mmdfail'); const o = n.querySelector('.mmdout'); if (o) o.innerHTML = ''; });
  mmdSchedule();
}
document.addEventListener('click', (e) => {
  const b = e.target.closest('[data-mmdsrc]');
  if (!b) return;
  const box = b.closest('.mmd');
  const on = box.querySelector('.mmdsrc').classList.toggle('off');
  b.textContent = on ? '看源码' : '收源码';
});

/* ================= 正文里的三类链接：锚点 / 相对路径 / 站外 =================
   都用委托监听：消息流、时间线、文件弹层都在不停重绘，逐个绑会出现「后渲染的点不动」。 */
/** 只在「这一块渲染出来的内容」里找落点，不跨块、不改地址栏，因此永远不会离开平台。 */
function jumpAnchor(a) {
  const host = a.closest('.mdbox') || a.closest('#fileBody') || a.closest('.md') || document;
  const want = mdSlug(a.dataset.anchor);
  const hit = [...host.querySelectorAll('[data-slug]')].find(x => x.dataset.slug === want);
  if (!hit) { mmdHint(a, '本文里没有这一节'); return; }
  hit.scrollIntoView({ behavior: 'smooth', block: 'start' });
  hit.classList.add('mdhit');
  setTimeout(() => hit.classList.remove('mdhit'), 1600);
}
/** 相对路径按「当前打开文件所在目录 → 这一轮的工作区」依次解析；两个都不知道就明说，不猜。 */
function openRelFile(a) {
  let rel = (a.dataset.rel || '').replace(/\\/g, '/');
  try { rel = decodeURIComponent(rel); } catch { }        // 路径里带孤立的 % 时按字面处理，不许抛
  rel = rel.replace(/^\.?\//, '');
  const inModal = !!a.closest('#fileModal');
  const base = (inModal && fileCtx.path) ? fileCtx.path.replace(/[\\/][^\\/]*$/, '')
    : (currentTask && currentTask.workdir) ? currentTask.workdir : '';
  if (!base) { mmdHint(a, '这是相对路径，但当前既没打开文件、这一轮也没关联工作区，不知道从哪个目录算起'); return; }
  openFile(base.replace(/[\\/]+$/, '') + '/' + rel);
}
/** 点不动的链接不能只靠 title：那一层要悬停才看见，就地补一句、两秒后自己消失。 */
function mmdHint(el, msg) {
  const tag = document.createElement('span');
  tag.className = 'mdhint';
  tag.textContent = ' ' + msg;
  el.insertAdjacentElement('afterend', tag);
  setTimeout(() => tag.remove(), 2400);
}
document.addEventListener('click', (e) => {
  const a = e.target.closest('a.mda');
  if (a) { e.preventDefault(); jumpAnchor(a); return; }
  const r = e.target.closest('a.mdrel');
  if (r) { e.preventDefault(); openRelFile(r); }
});

/* ================= 点击回执 ================= */
/* 用户实报「所有按钮要有点击效果，否则我也不知道是不是有点击」。
   按下那一下同时给两样：style.css 的 :active（塌 1px + 压暗）+ 这里画的描边。
   为什么不在被点的元素上加 class：这里点一下几乎都要重画（任务行、会话行、整块视图被换掉），
   旧节点连同它的样式一起消失，正好在最要确认的一瞬间看不见。
   所以按「按下那一刻的矩形」在 body 上画一个独立的框：不受重画影响、pointer-events:none 不挡操作、
   淡出后自己删。圆角抄元素自己的，胶囊页签不会画成方框。 */
const CLICK_SEL = 'button,.btnlink,.tlink,.nav,.tab,.taskrow,.srow,.wsg,.fsn.dir,.dentry,.chk,.fdmore,.fdtick,summary';
function clickRing(el) {
  if (!el || el.disabled) return;
  const r = el.getBoundingClientRect();
  if (!r.width || !r.height) return;      // 隐藏中的元素不画
  const ring = document.createElement('div');
  ring.className = 'ckring';
  ring.style.left = Math.round(r.left) - 2 + 'px';
  ring.style.top = Math.round(r.top) - 2 + 'px';
  ring.style.width = Math.round(r.width) + 4 + 'px';
  ring.style.height = Math.round(r.height) + 4 + 'px';
  ring.style.borderRadius = getComputedStyle(el).borderRadius || '6px';
  document.body.appendChild(ring);
  setTimeout(() => ring.remove(), 560);
}
// pointerdown 比 click 早：慢接口（点「重试」「确定」要等后端）也能立刻看到「点上了」
document.addEventListener('pointerdown', (e) => {
  if (e.button !== 0) return;             // 只回执鼠标左键
  clickRing(e.target.closest(CLICK_SEL));
});
// 键盘 Enter/空格走同一套：浏览器不给 :active，描边至少要说「这个键按下去了」
document.addEventListener('keydown', (e) => {
  if (e.key !== 'Enter' && e.key !== ' ' && e.key !== 'Spacebar') return;
  const el = document.activeElement;
  if (el && el.matches && el.matches(CLICK_SEL)) clickRing(el);
});

/* ================= 主题 ================= */
const THEME_KEY = 'agenthub.theme';
let theme = (() => { try { return localStorage.getItem(THEME_KEY); } catch (e) { return null; } })()
  || (window.matchMedia && matchMedia('(prefers-color-scheme: light)').matches ? 'light' : 'dark');
function applyTheme() {
  document.documentElement.dataset.theme = theme;
  const other = theme === 'light' ? '深色' : '浅色';
  $('#themeBtn').textContent = '主题：' + (theme === 'light' ? '浅色' : '深色');
  $('#themeBtn').title = '当前' + (theme === 'light' ? '浅色' : '深色') + '配色，点一下切换成' + other
    + '；选择记在本机浏览器 localStorage 里，下次打开还是这套。';
}
$('#themeBtn').onclick = () => {
  theme = theme === 'light' ? 'dark' : 'light';
  localStorage.setItem(THEME_KEY, theme);
  applyTheme();
  mmdRecolor();      // 已画好的 mermaid 图带着旧配色的填充色，换个主题必须重画，不然深色底配浅线图
};
applyTheme();

/* ================= 视图路由 ================= */
// 0.9 起「任务」不再是独立菜单；0.9.2 起会话与下发合成一个概念：下发＝在这个工作区开一条新会话的一轮。
// 页面上叫「轮次」，磁盘与接口里它仍是任务（t-xxxxxxxx）。老的 #/tasks、#/task/任务号 还要能打开
// （浏览器历史、聊天里贴出去的链接），所以只在入口做一次改名。
const VIEW_ALIAS = { tasks: 'sessions' };
const ENTER = {
  console: () => { loadWorkspaces(false); refreshTasks(); refreshApprovals(); refreshHeader(); },
  // 会话页一进来就可能按第一个分组设默认落点：先把工作区名单读到，顶栏下拉才有真名，
  // 不然已登记的工作区会被写成「未登记 · 会话带来」。loadSessions 里设默认值时会自己带上文件树。
  sessions: async () => { await loadWorkspaces(false); await loadSessions(); refreshTasks(); loadFsTree(); },
  workspaces: () => { loadWorkspaces(true); loadGlobalMemory(); },
  agents: () => refreshHeader(),
  integrations: () => loadIntegrations(false),
  providers: () => pvLoad(),
  tools: () => toolsEnter(),
  skills: () => { loadSkills(); loadMarket(); },
  board: () => boardEnter(),
  approvals: () => refreshApprovals(true),
  metrics: () => refreshMetrics(),
  help: () => loadLayout(),
};
// 独立页面自带 enter（见 VIEWS 上方的约定）；本文件不再为每一页写一条入口
Object.keys(window.AgentHubViews || {}).forEach(k => {
  const p = window.AgentHubViews[k];
  if (p && typeof p.enter === "function") ENTER[k] = () => p.enter();
});
/** 独立页面（SSH / Redis）按可视区实测高度撑满。
 *  固定写 calc(100vh - 200px) 是按某一版顶栏高度估的：顶栏换行、审批横幅出现后，
 *  页面就短一截，底下留一条白带。这里减掉的是 .main 自己的上下内边距，量多少铺多少。 */
const _fillViews = new Set();
window.fitMainView = function (viewSel) {
  _fillViews.add(viewSel);
  const v = document.querySelector(viewSel);
  if (!v || v.hidden) return 0;
  const main = v.closest('.main');
  if (!main) return 0;
  const cs = getComputedStyle(main);
  const pad = (parseFloat(cs.paddingTop) || 0) + (parseFloat(cs.paddingBottom) || 0);
  const h = Math.max(320, Math.round(main.clientHeight - pad));
  v.style.setProperty('--fill-h', h + 'px');
  return h;
};
// .main 的高度不只在窗口 resize 时变：审批横幅（.apbar）出现/收起、顶栏换行都会把它挤矮或放高。
// 盯住 .main 自己的尺寸，凡是挂过 fitMainView 的页面都跟着重算，不用等用户拖窗口。
if (typeof ResizeObserver !== 'undefined') {
  const _mainEl = document.querySelector('.main');
  if (_mainEl) new ResizeObserver(() => {
    _fillViews.forEach(s => window.fitMainView(s));
    // 审批横幅出现/收起、菜单条换行会改变 .main 的顶边与高度：分屏窗口要跟着重新贴齐主页面区域
    if (document.documentElement.classList.contains('ed-dock-r') || document.documentElement.classList.contains('ed-dock-l')) edDockSync();
  }).observe(_mainEl);
}
function showView(v) {
  v = VIEW_ALIAS[v] || v;
  if (!VIEWS.includes(v)) v = 'console';
  view = v;
  $$('.view').forEach(el => { el.hidden = el.id !== 'v-' + v; });
  // 只认带 data-view 的菜单：栏底那枚「收起菜单」也是 .nav，混进来会被当成某一页高亮
  $$('.nav[data-view]').forEach(el => el.classList.toggle('on', el.dataset.view === v));
  $('.main').scrollTop = 0;
  // 当前页可能正被收在 ≫ 里：换页后重排一次，保证选中的那一项永远摆在外面。
  if (typeof navApply === 'function') navApply();
  ENTER[v]();
}
function goto(v) { const h = '#/' + v; if (location.hash === h) showView(v); else location.hash = h; }
function gotoTask(id) { const h = '#/task/' + id; if (location.hash === h) openTask(id, true); else location.hash = h; }
/** 用户点名要打开某条会话（点左树那一条、或直接走 #/session/ 那条路由）。
    openSession 读一次就清掉：只有这种「点名」才把落点换到这条会话所属的目录。
    同一会话的自动重画（loadSessions、跑完补结果）不带这个记号——实测过它会把用户刚换好的落点
    （浏览…挑的目录、点另一个工作区分组）悄悄抢回会话那个目录，界面就又变成两套落点。 */
let sessEnterOnce = false;
function gotoSession(id) { const h = '#/session/' + id; sessEnterOnce = true; if (location.hash === h) openSession(id); else location.hash = h; }
function route() {
  const h = decodeURIComponent(location.hash.replace(/^#\/?/, ''));
  const t = h.match(/^task\/([\w.-]+)$/);
  if (t) { if (view !== 'sessions') showView('sessions'); openTask(t[1], true); return; }
  const s = h.match(/^session\/([\w.-]+)$/);
  if (s) { selSession = s[1]; sessEnterOnce = true; if (view !== 'sessions') showView('sessions'); else openSession(s[1]); return; }
  showView(h.split('/')[0] || 'console');
}
$$('.nav[data-view]').forEach(b => b.onclick = () => goto(b.dataset.view));

/* ================= 菜单条摆不下 → ≫ =================
   硬收进横向滚动条的代价是「后面的页签要拖才看得见」，用户点不到就等于没有。
   做法：宽度够就全摆；不够就把尾部若干项收进 ≫ 弹层，当前页永远留在外面（被收走时与最后一个可见项对调）。
   弹层里的入口是同一批按钮的克隆语义（同名 data-view），点一下照常 goto。 */
function navApply() {
  const rail = $('#rail'), more = $('#navMoreBtn'), pop = $('#navPop');
  if (!rail || !more || !pop) return;
  const items = $$('#rail .nav[data-view]');
  const theme = $('#themeBtn');
  const GAP = 2;
  items.forEach(b => { b.hidden = false; });
  more.hidden = true; pop.hidden = true;
  const w = b => b.getBoundingClientRect().width;
  const avail = rail.clientWidth - 20;   // 左右各 padding 10
  const themeW = theme ? w(theme) + GAP : 0;
  const total = items.reduce((a, b) => a + w(b) + GAP, 0);
  if (total + themeW <= avail) return;   // 摆得下：什么都不收
  more.hidden = false;
  const moreW = w(more) + GAP;
  const budget = avail - themeW - moreW;
  const shown = [];
  let acc = 0;
  for (const b of items) {
    const bw = w(b) + GAP;
    if (acc + bw <= budget) { shown.push(b); acc += bw; }
    else b.hidden = true;
  }
  // 当前页被收走：与最后一个可见项对调，保证「你在哪一页」永远看得见。
  const act = items.find(b => b.classList.contains('on'));
  if (act && act.hidden && shown.length) {
    const swap = shown.pop();
    swap.hidden = true;
    act.hidden = false;
    shown.push(act);
  }
  const hiddenItems = items.filter(b => b.hidden);
  if (!hiddenItems.length) { more.hidden = true; return; }
  pop.innerHTML = hiddenItems.map(b => {
    const ic = b.querySelector('.ic');
    const label = b.querySelector('span:not(.ic):not(.badge)');
    const badge = b.querySelector('.badge');
    return '<button class="navpopitem' + (b.classList.contains('on') ? ' on' : '') + '" data-view="'
      + b.dataset.view + '"><span class="ic">' + esc(ic ? ic.textContent : '·') + '</span><span>'
      + esc(label ? label.textContent : b.dataset.view) + '</span>'
      + (badge && !badge.hidden ? '<span class="badge">' + esc(badge.textContent) + '</span>' : '')
      + '</button>';
  }).join('');
  $$('#navPop .navpopitem').forEach(b => b.onclick = () => { navPopClose(); goto(b.dataset.view); });
  const r = more.getBoundingClientRect();
  pop.style.top = (r.bottom + 2) + 'px';
  pop.style.right = Math.max(8, innerWidth - r.right) + 'px';
}
function navPopClose() { const p = $('#navPop'); if (p) p.hidden = true; }
$('#navMoreBtn').onclick = e => {
  e.stopPropagation();
  const p = $('#navPop');
  p.hidden ? (navApply(), p.hidden = !p.children.length) : (p.hidden = true);
};
document.addEventListener('click', e => {
  if (!e.target.closest('#navPop') && !e.target.closest('#navMoreBtn')) navPopClose();
});
window.addEventListener('resize', () => { navPopClose(); navApply(); });
if (document.fonts && document.fonts.ready) document.fonts.ready.then(navApply);
navApply();

/* 左侧菜单整组收缩已随导航改横排（第六十一批，方案 A）下线：菜单条在顶栏下一行，
   窄窗横向滚动不折行，不再有「收成图标条」的模式（railApply/RAIL_KEY 一并退役）。 */
window.addEventListener('hashchange', route);

/* ================= 顶栏 / 服务状态 / Agent ================= */
async function refreshHeader() {
  let o;
  try { o = await jget('/api/overview'); }
  catch (e) { console.warn('overview 拉取失败（顶栏已下线，界面不再展示这条）：' + e.message); return; }
  cfg.approvalTimeoutSec = o.approvalTimeoutSec || cfg.approvalTimeoutSec;
  cfg.verbose = o.verbose; cfg.fanoutSummary = o.fanoutSummary;
  cfg.fanoutAllowWrite = !!o.fanoutAllowWrite;
  cfg.fanoutDefaults = o.fanoutDefaults || [];
  cfg.maxRunning = o.maxRunning || cfg.maxRunning;
  cfg.defaultModel = o.defaultModel || '';
  cfg.worktreeMode = o.worktreeMode || '—';
  cfg.worktreeKeep = !!o.worktreeKeep;
  cfg.worktreeDir = o.worktreeDir || '';
  cfg.chainReviewer = o.chainReviewer || '';
  cfg.chainReviewChars = o.chainReviewChars || 6000;
  cfg.chainPlanChars = o.chainPlanChars || 12000;
  cfg.notify = o.notify || null;
  // null 保持原样由 renderBriefBar 说成「还没取到」——服务连不上时不能把「不知道」显示成「关着」
  cfg.projectBrief = o.projectBrief || cfg.projectBrief;
  // 带图上限同一条规矩：取不到就留 null，控件显示「还没从服务取到」，绝不退成 0（那等于谁都不能贴图）
  cfg.vision = o.vision || cfg.vision;
  $('#apTimeout').textContent = cfg.approvalTimeoutSec;
  $('#apLead').textContent = cfg.notify ? cfg.notify.leadSec : '—';
  // 顶栏整条下线（第六十一批改，用户点单）：#ver/#chips 不在了，状态信息去看板与工作台「服务状态」卡；
  // 这两处写 DOM 前先问元素在不在——refreshHeader 的真正职责（cfg 运行参数回填）照旧。
  const verEl = $('#ver'), chipsEl = $('#chips');
  const g = o.gateway || 'DOWN';
  const up = String(g).startsWith('UP');
  // 每个口径包成一个不许拆行的 .chip：原来整条是一串裸文本 + <b>，窄屏换行时浏览器可以把
  // 「并发写隔离」留在上一行、把它的值「仅赛马时开」甩到下一行，看着就像界面自己重复了一遍（图五那类错乱）。
  const chips = [
    `轮次 <b>${o.totalTasks}</b> <span class="muted small" title="界面上一个概念：会话。一条会话＝一个连续对话，每次下发或追问是其中一轮。轮次数＝历史上跑过的轮次总数；磁盘上每一轮仍按任务号 t-xxxxxxxx 存一份运行档案（runtime/data/tasks/&lt;任务号&gt;/），报错、日志、删除预演里出现的「任务」都指这个存档单位">（一次下发＝一轮）</span>`,
    `累计成本 <b>${fmtCost(o.costAccumUsd)}</b>`,
    `模型网关 <b style="color:${up ? 'var(--ok)' : 'var(--err)'}">${esc(g)}</b>`,
    `详细留痕 <b>${o.verbose ? '开' : '关'}</b>`,
    `赛马汇总 <b>${o.fanoutSummary ? '开' : '关'}</b>`,
    `并发写隔离 <b style="color:${cfg.worktreeMode === 'never' ? 'var(--warn)' : 'var(--ok)'}" ` +
    `title="config/agenthub.yaml 的 worktree.mode。fanout＝只有赛马/并发写才单开一棵 git 工作树；always＝凡允许改文件的任务都单开工作树，你的目录不动；never＝不隔离，同目录直写（此时赛马+写要靠 fanout.allow-write 放行）。当前=${esc(cfg.worktreeMode)}；工作树目录 ${esc(o.worktreeDir || '')}；任务结束${o.worktreeKeep ? '保留（worktree.keep=true，要自己清）' : '自动回收'}">` +
    `${WT_MODE_ZH[cfg.worktreeMode] || esc(cfg.worktreeMode)}</b>${cfg.worktreeKeep ? ' <b>保留工作树</b>' : ''}`,
    `桌面通知 ${notifyChip()}`,
  ];
  if (chipsEl) {
    chipsEl.innerHTML =
      chips.map((c, i) => `<span class="chip">${i ? '<span class="sep">·</span>' : ''}${c}</span>`).join('') +
      `<span class="paths">运行根 ${esc(o.home)} · 数据 ${esc(o.dataDir)} · 日志 ${esc(o.logFile)}</span>`;
  }
  if (verEl) verEl.textContent = 'v' + (o.version || 'dev');
  $('#fanCap').textContent = cfg.maxRunning;
  if ($('#sFanCap')) $('#sFanCap').textContent = cfg.maxRunning;
  const stateBits = Object.entries(o.tasks || {})
    .sort((a, b) => b[1] - a[1])
    .map(([k, v]) => `${ST_ZH[k] || k} ${v}`).join(' · ');
  $('#consoleStatus').innerHTML = `
    <span class="k">运行根</span><span class="v">${esc(o.home)}</span>
    <span class="k">源码工程</span><span class="v">${esc(o.home)}\\agenthub（可导入 IDE）</span>
    <span class="k">数据 / 日志</span><span class="v">${esc(o.dataDir)} · ${esc(o.logFile)}</span>
    <span class="k">运行档案</span><span class="v">${esc(o.archiveDir)}</span>
    <span class="k">模型网关</span><span class="v" style="color:${up ? 'var(--ok)' : 'var(--err)'}">${esc(g)}</span>
    <span class="k">轮次总数</span><span class="v">${o.totalTasks}${stateBits ? '（' + esc(stateBits) + '）' : ''}</span>
    <span class="k">审批超时</span><span class="v">${cfg.approvalTimeoutSec} 秒自动拒绝</span>
    <span class="k">桌面通知</span><span class="v">${notifyChip()}${notifyDetail()}</span>`;
  agents = o.agents || [];
  renderAgentSelect();
  // 上限与通道名单是同一趟取回来的：贴图控件状态行那句「像不像发得出去」跟着一起重算
  if (ATT_W) ATT_W.redraw();
  if (ATT_S) ATT_S.redraw();
  if (view === 'agents') renderAgentsTable(agents);
}

/* ================= 桌面通知（W4）状态与审批倒计时 ================= */

/**
 * 顶栏那一枚「桌面通知」的样子。三种状态必须分得开：
 * 没取到（服务刚起/断连）≠ 关着（notify.enabled=false）≠ 开着（走哪条通道）。
 */
function notifyChip() {
  const n = cfg.notify;
  if (!n) return `<b style="color:var(--fg2)" title="还没从 /api/overview 取到通知状态——这不代表通知是关着的。服务起来或十秒内的自动刷新后会显示真实通道。">状态待确认</b>`;
  if (n.mode === 'disabled') return `<b style="color:var(--warn)" title="config/agenthub.yaml 的 notify.enabled=false：一条桌面通知都不发。任务与审批流程照旧，网页里的倒计时仍在跑。">已关闭</b>`;
  if (n.mode === 'unsupported-not-windows') return `<b style="color:var(--fg2)" title="桌面通知只走 Windows 自带的 PowerShell 或 JDK 托盘。本机不是 Windows 时不发桌面通知，任务照常执行。">本机不支持</b>`;
  if (!n.delivers) return `<b style="color:var(--err)" title="${escA(n.note || '') || 'PowerShell 与系统托盘都用不了：桌面不会弹窗，任务与审批倒计时照旧。'}">没有可用通道</b>`;
  return `<b style="color:${n.failed && !n.ok ? 'var(--warn)' : 'var(--ok)'}" title="${escA(notifyTip(n))}">${n.enabled ? '开' : '关'}（${escA(n.mode)}）</b>`;
}

function notifyTip(n) {
  return '通道：' + (n.modeText || n.mode) + '\n'
    + (n.note ? '通道说明：' + n.note + '\n' : '')
    + '开关：总开关 ' + (n.enabled ? '开' : '关') + ' · 任务到终态 ' + (n.onFinish ? '弹' : '不弹')
    + ' · 审批相关 ' + (n.onApproval ? '弹' : '不弹') + '\n'
    + '审批提醒节奏：超时 ' + n.timeoutSec + ' 秒；第 ' + n.remindAfterSec + ' 秒追一条「还剩约 ' + n.leadSec + ' 秒」\n'
    + '发不出去只在日志留一行 warn，任务本身不受影响\n'
    + '累计：成功 ' + n.ok + ' 条 · 失败 ' + n.failed + ' 条\n'
    + '实际调用：' + (n.exec || n.shell || '未知') + '\n'
    + '最后一次：' + (n.lastResult || '（还没发过）') + (n.lastError ? '（' + n.lastError + '）' : '')
    + '\n配置：config/agenthub.yaml 的 notify.enabled / on-finish / on-approval / approval-lead-seconds';
}

/** 桌面通知的回执（"OK awt-tray" / "FAIL …"）翻成人话；原文挂到悬停里，不丢证据。 */
function zhNotifyResult(r) {
  const s = String(r || '');
  if (s.startsWith('OK')) return '成功' + (s.includes('awt-tray') ? '（托盘气泡）' : s.includes('winrt') ? '（Toast）' : '');
  if (s.startsWith('FAIL')) return '失败（悬停看原因）';
  return s.slice(0, 24);
}

/** 工作台那一行的长说明（悬停之外也把节奏写明白，别让人猜提醒什么时候来）。 */
function notifyDetail() {
  const n = cfg.notify;
  if (!n) return '（还没取到服务状态）';
  if (!n.enabled) return ' · notify.enabled=false，桌面通知全关；网页倒计时不受影响';
  if (!n.delivers) return ' · ' + (n.modeText || n.mode) + (n.note ? '（' + n.note + '）' : '');
  return ` · ${n.modeText} · 走的是${esc(n.exec || n.mode)}`
    + (n.note ? ` · ${esc(n.note)}` : '')
    + ` · 任务终态${n.onFinish ? '会弹' : '不弹'} · 审批${n.onApproval ? '会弹' : '不弹'}`
    + `（超时 ${n.timeoutSec}s，第 ${n.remindAfterSec}s 追一条还剩 ${n.leadSec}s 的提醒）`
    + ` · 实发 成功 ${n.ok} / 失败 ${n.failed}`;
}

/** 一条待审批还剩几秒：以库里的 createdAt 起算，和后端那个 future 用的是同一个时钟与同一个超时值。 */
function apLeft(createdAt) {
  return Math.ceil((cfg.approvalTimeoutSec || 30) - (Date.now() - Number(createdAt)) / 1000);
}

function apCdHtml(createdAt) {
  const ms = Number(createdAt);
  if (!Number.isFinite(ms) || ms <= 0) return '<span class="muted">发起时间未知（还没从审批列表取到）</span>';
  return `<span class="apcd" data-created="${esc(String(createdAt))}" style="font-variant-numeric:tabular-nums"></span>`;
}

/** 每秒只改这几个 span 的文字与颜色，不整屏重画（重画会把按钮焦点和悬停弄丢）。 */
function tickApCountdown() {
  const lead = cfg.notify ? cfg.notify.leadSec : 10;
  document.querySelectorAll('.apcd').forEach(el => {
    const left = apLeft(el.dataset.created);
    if (left <= 0) {
      el.textContent = '到点，正在按拒绝收尾…';
      el.style.color = 'var(--err)';
      return;
    }
    const band = left <= 5 ? 'var(--err)' : left <= lead ? 'var(--warn)' : 'var(--fg2)';
    el.style.color = band;
    el.textContent = `还剩 ${left} 秒自动拒绝` + (left <= lead ? '（提前提醒已弹过）' : '');
  });
}

/** 审批视图顶部那条恒显的通知条：状态、节奏、实发计数，外加「发一条测试通知」。 */
let apTestMsg = '';
function notifyBar() {
  const n = cfg.notify;
  const why = !n ? '还没从服务取到通知状态（这不代表通知是关着的）——工作台十秒内会自动刷新一次状态。'
    : !n.enabled ? '现在是关着的：config/agenthub.yaml 把 notify.enabled 改成 true 再重启服务就有桌面弹窗。'
      + '关闭只影响桌面弹窗，任务、审批倒计时和留痕都照旧。'
      : !n.delivers ? (n.modeText || n.mode) + '：不发桌面弹窗，任务与审批倒计时照旧。'
        : `走的是「${n.modeText}」（${n.exec || n.mode}）；`
          + `任务到终态会弹一条（赛马子任务与串联分段不弹，整条收尾时弹一条）；审批一到弹一条，`
          + `第 ${n.remindAfterSec} 秒追一条「还剩约 ${n.leadSec} 秒」，到点自动拒绝再补一条。`
          + (n.note ? ' ' + n.note : '');
  return `<div class="apbar"><b>桌面通知</b>${notifyChip()}
    <span class="muted">实发 成功 ${n ? n.ok : '—'} / 失败 ${n ? n.failed : '—'}</span>
    <button class="ghost mini" id="apTestBtn"
      title="立刻真发一条到桌面，用来验证通道通不通；发不出去会把原因显示在这里，不影响任何任务">发一条测试通知</button>
    <span class="why">${esc(why)}${n && n.lastResult ? ' 最后一次实发：' + esc(n.lastResult) : ''}${apTestMsg ? ' ｜ ' + esc(apTestMsg) : ''}</span>
  </div>`;
}

function bindNotifyBar() {
  const b = $('#apTestBtn');
  if (!b) return;
  b.onclick = async () => {
    apTestMsg = '正在实发…';
    notifyRefreshBar();
    try {
      const r = await jpost('/api/notify/test', {});
      const s = r.status || {};
      apTestMsg = `已投到通知线程；结果：${s.lastResult || '—'}（累计 成功 ${s.ok ?? '—'} / 失败 ${s.failed ?? '—'}）`;
      cfg.notify = s || cfg.notify;
    } catch (e) { apTestMsg = '测试通知接口调用失败：' + e.message; }
    notifyRefreshBar();
  };
}

/** 只重画那一条，避免为了一个按钮把整个审批列表刷掉。 */
function notifyRefreshBar() {
  const bar = document.querySelector('.apbar');
  if (bar) bar.outerHTML = notifyBar();
  bindNotifyBar();
}

function renderAgentSelect() {
  const sel = $('#agent'), keepModel = $('#model').value;
  agentOptions(sel, sel.value);
  fillModelSelect('#model', sel.value, keepModel, '#modelHint');
  // 会话页的执行通道下拉吃同一份名单：顶栏每 10 秒刷一次，未选中会话时也要一直显示着默认值，
  // 不能是个空框（选中会话时那份由 openSession 按会话自己的设置填，这里不冲它）。
  if (!selSession) agentOptions($('#sAgent'), '');
  else if ($('#sAgent') && $('#sAgent').options.length <= 1 && sessDetail) {
    // 冷打开会话页（深链 / F5）时 agents 名单还没回来，openSession 只能把会话的执行通道夹成空；
    // 名单回来后在这里补一次选项还原会话自己的选择，不用切页面
    agentOptions($('#sAgent'), sessDetail.agentId || '');
  }
  syncSAgentOff();
  renderOrchestPacks();
  updateWriteHint();
}

function renderAgentsTable(list0) {
  // 启用的排前面（用户点单）：两组各自保持配置里的先后，停用的沉底、一眼看得出谁在用
  const list = list0.filter(a => a.enabled).concat(list0.filter(a => !a.enabled));
  const off = list.length - list0.filter(a => a.enabled).length;
  // 紧凑版（第六十一批改，用户实报「列表太不好看，说明全摊开」）：一行一条单行高，
  // 长说明全部收进 title（悬停可见）；「只读/写档」整列并进「文件」列的悬停。
  $('#agentsTable').innerHTML = `<table class="tb agenttb"><tr>
      <th>Agent</th><th>通道</th><th>档</th><th>能力</th><th>文件</th><th>模型</th><th>自定义模型</th><th>带图</th><th>探活</th><th>评估</th></tr>
    ${list.map(a => {
      const up = a.health === 'UP' || String(a.health).startsWith('UP(');
      const fileTxt = a.agentLoop ? '代办' : a.writer ? '代写' : (a.fileAccess ? '读写' : '对话');
      const fileWhy = a.agentLoop ? '工具循环在平台手里（写文件/跑命令逐条过审批）'
        : a.writer ? '编辑块校验后落盘'
        : esc(a.readOnlyEnforced ? '禁写参数已生效' : '不挂禁写参数');
      const modelDetail = a.modelSelectable
        ? `下发时可点名模型。` + ((a.modelArgs || []).length ? ' 参数：' + (a.modelArgs || []).join(' ') : '（网关 model 字段）')
        : '不能按任务换模型——界面不会偷偷换，只会显示「该通道不能换模型」'
          + (a.configModels && a.configModels.length ? '。配置名单：' + a.configModels.join(' · ') : '');
      const imgDetail = a.imageInput
        ? '注册表里声明的传图路：imageInput=' + a.imageInput + '（逐家实测出来的）'
          + (a.imageTakes && a.imageNeedsVisionModel && a.imageInput !== 'gateway'
            ? '。图由命令行递进去，真正读它的还是网关那台被点名的模型：带图要自己挑视觉模型' : '')
        : '这家还没实测过传图：在 config/agents.yaml 给它补 imageInput 后重启，才带得动图';
      // 能力评估的五个维度（顺序与后端 AgentCaps.DIMS、catalog/agent-capabilities.yaml 一致）
      const caps = a.caps || null;
      const capsTop = caps ? Object.entries(caps).sort((x, y) => y[1] - x[1])[0] : null;
      const capPill = caps
        ? `<span class="pill" title="能力评估：最擅长「${esc(CAP_DIMS_ZH[capsTop[0]] || capsTop[0])}」${capsTop[1]} 分 · 点这一行展开看五维评分与依据">擅长 ${esc(CAP_DIMS_ZH[capsTop[0]] || capsTop[0])} ${capsTop[1]}</span>`
        : '<span class="pill readonly" title="这一家还没有能力评估：在 config/agent-capabilities.yaml 里按 id 补一条，重启后这里就有了">未评估</span>';
      return `<tr${a.enabled ? '' : ' class="agentoff"'} data-arow="${esc(a.id)}"><td class="clip" title="${escA(a.name + '（' + a.id + '）' + (a.enabled ? '' : ' · 已停用：条目还在 config/agents.yaml 里，只是不再出现在下发名单里；历史任务与运行档案一个没动'))}"><span class="dot ${a.enabled ? (up ? 'up' : 'down') : 'off'}"></span>${esc(a.name)}
          ${a.enabled ? '' : '<span class="pill off">已停用</span>'}
          <span class="muted small">${esc(a.id)}</span></td>
        <td class="clip" title="${esc(a.kind)}">${esc(a.kind)}</td>
        <td><span class="pill ${esc(a.costTier)}" title="成本档（config/agents.yaml 的 costTier）：勾了「只用免费通道」时，非 free 的通道会被硬过滤掉${a.costTier === 'free' ? ' · 免费通道' : ''}">${esc(a.costTier)}</span></td>
        <td class="clip" title="${escA('声明的能力：' + ((a.capabilities || []).join('/') || '—'))}">${esc((a.capabilities || []).join('/') || '—')}</td>
        <td class="clip" title="${escA(fileWhy + (a.costTier === 'free' ? ' · 免费通道' : ''))}">${fileTxt}</td>
        <td class="clip" title="${escA(modelDetail)}">${a.modelSelectable
            ? `<span class="pill free">可换</span>`
            : '<span class="pill readonly">固定</span>'}
          ${a.configModels && a.configModels.length ? `<span class="muted small">${a.configModels.length} 个</span>` : ''}</td>
        <td class="clip" title="${escA(a.customModelWhy || '')}">${a.customModel === 'platform'
            ? '<span class="pill free">平台</span>'
            : a.customModel === 'cli' ? '<span class="pill free">可注入</span>'
            : a.customModel === 'acp' ? '<span class="pill free">可关联</span>'
            : '<span class="pill readonly">不支持</span>'}${a.customModel && a.customModel !== 'none'
            ? `<button class="ghost mini" data-am="${esc(a.id)}"
                title="自定义模型：${escA(a.customModelWhy || '')}。点开把「模型平台」上的模型（本机 8317 网关 + 各登记平台）手动关联到这一家的模型下拉里${a.boundModels && a.boundModels.length ? '（已关联 ' + esc(a.boundModels.join('、')) + '）' : ''}">${a.boundModels && a.boundModels.length ? '关联 ' + a.boundModels.length : '关联'}</button>`
            : ''}</td>
        <td class="clip" title="${escA(imgDetail + (a.imageMax ? ' · 一次最多 ' + a.imageMax + ' 张' : ''))}">${a.imageTakes
            ? `<span class="pill free">吃图</span>${a.imageMax ? ` <span class="muted small">×${a.imageMax}</span>` : ''}`
            : '<span class="pill readonly">没实测</span>'}</td>
        <td class="clip" title="${esc(a.health)}">${esc(a.health)}</td>
        <td class="clip capc">${capPill}<button class="ghost mini more" data-amore="${esc(a.id)}"
            title="更多：启用 / 停用、移除这一家">»</button></td></tr>`
      + agentCapsRow(a);
    }).join('')}</table>
    <div class="hint">注册表 <b>${list.length}</b> 家 · 在用 <b>${list.length - off}</b> 家 · <b>已停用 ${off}</b> 家${off
      ? '（行尾 » 里点「启用」就回来）' : ''}。<b>点任意一行</b>展开那一家的能力评估（五维评分、最适合的角色、限制与依据）；各格放不下的字悬停看全文；行尾 » 是停用 / 移除。</div>
    <details class="hint"><summary>字段说明（点开）</summary>
      「停用」与「移除」是两件事：<b>停用</b>只改这一条的 <code>enabled</code> 那一行（暂时不用，随时回来）；
      <b>移除</b>把整段条目从 <code>config/agents.yaml</code> 里砍掉（写盘前整份备份，砍掉哪几行先摊给你看）。两者都不碰本机那个命令行工具。<br>
      「成本档」是 config/agents.yaml 里的 costTier：勾了「只用免费通道」时，非 free 的通道会被硬过滤掉（选了也会报错并说明原因）。<br>
      「文件」列＝文件操作的执行方：<b>代办</b>＝平台 Agent（循环在 AgentHub 手里——模型自己决定下一步（列目录/读文件/搜索/改文件/跑命令），
      路径过不了围栏的一律不执行，跑命令每条都要过审批，未勾「允许改文件」时写类与命令类工具直接不提供给模型）；
      <b>代写</b>＝平台执行器：模型（走网关）只输出编辑块，AgentHub 校验路径与原文唯一性后代为写盘，不依赖任何外部 CLI 的登录态——
      执行器一次性出方案（小改动快），平台 Agent 会自己找上下文（大工程、要看一眼才敢改的任务）；
      <b>读写</b>＝CLI 自己读写；<b>对话</b>＝纯对话。悬停里有各自「怎么写」的口径。<br>
      「模型」列＝下发时能不能在「模型」下拉里点名（Qoder CLI 用 <code>--list-models</code> 现读，读不到时退回 config/agents.yaml 的 models/modelLabels 原生名单，Claude Code 用的是配置里的静态名单，网关读的是它自己的组与免费模型）。
      灰掉的通道不能按任务换模型——这时界面不会偷偷换个模型跑，只会显示「该通道不能换模型」。
      你在 <b>Qoder 桌面版</b>里配的自定义模型（<code>~/.qoder/settings.json</code> 的 providers）会与 Qoder 原生模型<b>一起</b>出现在 Qoder CLI 的下拉里（两者不冲突）：
      <b>在 config/agents.yaml 的 customModels 里登记放行过的才可选</b>（free-fast 与 deepseek/deepseek-v4.1-flash-1017-free 都已实测 <code>qodercli 无头模式 -m &lt;名字&gt;</code> 可用，选中后按 modelArgs 真发 <code>-m &lt;名字&gt;</code>）；
      没登记的仍<b>灰着不可选</b>，因为没实测确认过这个名字，放开只会让任务失败。要用别的自定义模型：先实测它的 <code>-m</code> 可用，再把名字登记到 customModels；
      也可以走<b>网关 / 平台执行器 / 平台 Agent</b>通道直接按网关模型名点名。
      名单只取模型名和地址的 host:端口，<b>apiKey 一律不读、不显示、不落盘</b>。<br>
      「带图」＝这一家收不收得下截图，读的是 <code>config/agents.yaml</code> 里逐家实测出来的 <code>imageInput</code>：
      <b>吃图</b>＋张数；<b>没实测</b>＝注册表里没写这一项，带图下发会被闸门当场拒掉并说出原因，平台绝不按通道种类猜一个「它应该能吃」。
      赛马要参赛的<b>每一家</b>都吃图、串联要<b>两段</b>都吃图——有一家不吃，整条在下发前就拒，不会发出去之后再悄悄少一段少一家。</details>`;
  // 这张表每 10 秒随顶栏重画一次，所以绑定必须写在渲染里（写在外面会在下一次重画后失效）。
  $$('#agentsTable [data-adel]').forEach(b => b.onclick = () => {
    const a = agents.find(x => x.id === b.dataset.adel);
    openAgentDelModal(b.dataset.adel, a ? a.name : b.dataset.adel);
  });
  $$('#agentsTable [data-atog]').forEach(b => b.onclick = () => toggleAgentEnabled(b));
  $$('#agentsTable [data-am]').forEach(b => b.onclick = ev => { ev.stopPropagation(); amOpen(b.dataset.am); });
  // 点行＝展开 / 收起这一家的能力评估（按钮与 » 自己拦住冒泡）
  $$('#agentsTable tr[data-arow]').forEach(tr => tr.onclick = () => {
    const id = tr.dataset.arow;
    agentOpen.has(id) ? agentOpen.delete(id) : agentOpen.add(id);
    const y = window.scrollY;
    renderAgentsTable(agents);
    window.scrollTo(0, y);
  });
  $$('#agentsTable [data-amore]').forEach(b => b.onclick = ev => { ev.stopPropagation(); agentMenuOpen(b); });
}
/* 能力评估（第九十七批）：哪几家展开着（重画时保持）。维度顺序与后端 AgentCaps.DIMS 一致。 */
const agentOpen = new Set();
const CAP_DIMS_ZH = { design: '设计方案', coding: '编码实现', review: '审查评审', docs: '文档处理', debug: '排查定位' };
/** 展开行：一句话结论、最擅长的角色、五维评分条、限制与依据；没评估过的只说「还没有」。 */
function agentCapsRow(a) {
  if (!agentOpen.has(a.id)) return '';
  const c = a.caps;
  const bars = c ? Object.keys(CAP_DIMS_ZH).filter(k => c[k] != null).map(k => `
      <div class="capbar" title="${esc(CAP_DIMS_ZH[k])} ${c[k]} / 5"><span class="capnm">${esc(CAP_DIMS_ZH[k])}</span>
        <span class="captr"><i style="width:${Math.round(c[k] / 5 * 100)}%"></i></span><b>${c[k]}</b></div>`).join('') : '';
  return `<tr class="caprow"><td colspan="10">${!c
      ? `<div class="muted">这一家还没有能力评估：在 <code>config/agent-capabilities.yaml</code> 里按 id 补一条（格式照 jar 内 <code>catalog/agent-capabilities.yaml</code>），重启后这里就有。</div>`
      : `<div class="caps"><div class="capbars">${bars}</div>
        <div class="capinfo">
          <div><span class="pill free">最适合：${esc(a.capsBest || '—')}</span>
            ${a.capsScored ? '<span class="pill" title="评分有本机真实运行数据作依据">有实测数据</span>' : '<span class="pill readonly" title="本机没跑过几条，分数是按模型特点做的预判">预判 · 样本少</span>'}
            ${esc(a.capsSummary || '')}</div>
          ${a.capsCaveats ? `<div class="muted"><b>注意</b>：${esc(a.capsCaveats)}</div>` : ''}
          ${a.capsEvidence ? `<div class="muted small"><b>依据</b>：${esc(a.capsEvidence)}</div>` : ''}
          <div class="muted small">评分是人工评估的结论（0~5 分）；要改：复制 <code>catalog/agent-capabilities.yaml</code> 到 <code>config/</code> 下同名文件，按 id 整条覆盖。</div>
        </div></div>`}</td></tr>`;
}
/** 行尾的 »：启用 / 停用与移除收在这里（用户点单「行内只留一两枚，其余收进 »」）。 */
function agentMenuOpen(btn) {
  closeAgentMenu();
  const a = agents.find(x => x.id === btn.dataset.amore);
  if (!a) return;
  const m = document.createElement('div');
  m.className = 'navpop agentmenu'; m.id = 'agentMenu';
  m.innerHTML = (a.id === 'gateway'
      ? `<button class="ghost mini" disabled title="赛马的汇总结论、会话摘要都写死用这条免费通道：删了或停了那两件事会静默失效。要换网关地址请改 config/agenthub.yaml 的 gateway.*">不可停用 / 移除</button>`
      : `<button class="ghost mini" data-atog="${esc(a.id)}" data-on="${a.enabled ? 'false' : 'true'}"
            title="${a.enabled
              ? '暂时不用这一家：只把 config/agents.yaml 里这一条的 enabled 改成 false，条目、本机 CLI、历史任务都不动。之后点同一枚「启用」随时回来'
              : '重新启用这一家：它回到下发名单里（改的就是那一行 enabled）'}">${a.enabled ? '停用这一家' : '启用这一家'}</button>
          <button class="ghost mini" data-adel="${esc(a.id)}"
            title="从 config/agents.yaml 里摘掉这一条（本机那个命令行工具不动，之后随时能再接回来）。点开会先摊开要砍掉哪几行，确认才写盘">移除这一家</button>`)
    + `<div class="muted small">${esc(a.name)} · ${esc(a.id)}</div>`;
  document.body.appendChild(m);
  const r = btn.getBoundingClientRect();
  m.style.top = Math.min(window.innerHeight - m.offsetHeight - 8, r.bottom + 4) + 'px';
  m.style.left = Math.max(8, Math.min(window.innerWidth - m.offsetWidth - 8, r.right - m.offsetWidth)) + 'px';
  m.querySelectorAll('[data-atog]').forEach(b => b.onclick = () => { closeAgentMenu(); toggleAgentEnabled(b); });
  const d = m.querySelector('[data-adel]');
  if (d) d.onclick = () => { closeAgentMenu(); openAgentDelModal(a.id, a.name); };
  setTimeout(() => document.addEventListener('click', agentMenuAway), 0);
}
function agentMenuAway(e) {
  const m = $('#agentMenu');
  if (m && !m.contains(e.target) && !e.target.closest('[data-amore]')) closeAgentMenu();
}
function closeAgentMenu() {
  document.removeEventListener('click', agentMenuAway);
  const m = $('#agentMenu');
  if (m) m.remove();
}

/* ---------- Agent ← 模型平台 的手动关联（用户点单「把支持自定义大模型的列出来，能手动把模型平台的模型注入到 agent」） ----------
   弹层把可选来源按平台分组摊开（本机 8317 网关 + 「模型平台」页各登记平台），勾完「保存关联」才写盘；
   写盘、校验、备份、热加载全在后端（/api/agent-models），前端只负责把勾选原样交上去。
   支不支持注入（platform / cli / none）由后端 AgentModels.support 一处判，这里不按 kind 自己猜。 */
const AM = { agent: '', data: null, picked: new Map(), busy: false, seq: 0 };

async function amOpen(agentId) {
  AM.agent = agentId; AM.picked = new Map();
  $('#amQ').value = ''; $('#amOnlyOn').checked = false;
  $('#amSt').textContent = '';
  $('#amList').innerHTML = '<div class="muted">正在读取模型来源…</div>';
  $('#amWhy').textContent = ''; $('#amWho').textContent = '';
  const a = agents.find(x => x.id === agentId);
  $('#amWho').textContent = a ? `${a.name}（${a.id}）` : agentId;
  showModal($('#amModal'));
  const seq = ++AM.seq;
  let r;
  try { r = await jget('/api/agent-models'); }
  catch (e) { r = { error: '读取失败：' + ((e && e.message) || e) }; }
  if (seq !== AM.seq || $('#amModal').hidden) return;     // 关得早或换了人：旧回包不灌
  if (r.error) { $('#amList').innerHTML = '<div class="err">' + esc(r.error) + '</div>'; return; }
  AM.data = r;
  const me = (r.agents || []).find(x => x.id === agentId) || {};
  $('#amWhy').textContent = me.why || '';
  (me.bound || []).forEach(b => AM.picked.set(b.model + '\u0001' + (b.provider || 'default'), b));
  amRender();
}

function amRender() {
  const q = $('#amQ').value.trim().toLowerCase(), onlyOn = $('#amOnlyOn').checked;
  const plats = (AM.data && AM.data.platforms) || [];
  let total = 0, shown = 0, html = '';
  for (const p of plats) {
    const rows = (p.models || []).filter(m => {
      total++;
      const on = AM.picked.has(m.id + '\u0001' + p.id);
      return (!q || m.id.toLowerCase().includes(q)) && (!onlyOn || on);
    });
    if (!rows.length) continue;
    shown += rows.length;
    html += `<div class="amgrp"><div class="amgrphd"><b>${esc(p.name)}</b><span class="muted small">${esc(p.id)} · ${rows.length} 个${p.note ? ' · ' + esc(p.note) : ''}</span>
        <a class="tlink" data-amall="${escA(p.id)}" title="把这一组的模型全部勾上">全选本组</a></div>`
      + rows.map(m => {
        const k = m.id + '\u0001' + p.id, on = AM.picked.has(k);
        return `<label class="amrow${on ? ' on' : ''}"><input type="checkbox" data-amk="${escA(k)}" ${on ? 'checked' : ''}>
          <span class="amid" title="${escA(m.id + '@' + p.id)}">${esc(m.id)}</span>
          ${m.label && m.label !== m.id ? `<span class="muted small">${esc(m.label)}</span>` : ''}</label>`;
      }).join('') + '</div>';
  }
  $('#amList').innerHTML = html || '<div class="muted">没有匹配的模型</div>';
  $('#amCount').textContent = `已勾 ${AM.picked.size} / 可选 ${total}`;
  $$('#amList [data-amk]').forEach(cb => cb.onchange = () => {
    const k = cb.dataset.amk;
    if (cb.checked) { const i = k.lastIndexOf('\u0001'); AM.picked.set(k, { model: k.slice(0, i), provider: k.slice(i + 1) }); }
    else AM.picked.delete(k);
    cb.closest('.amrow').classList.toggle('on', cb.checked);
    $('#amCount').textContent = `已勾 ${AM.picked.size} / 可选 ${total}`;
  });
  $$('#amList [data-amall]').forEach(el => el.onclick = (e) => {
    e.preventDefault();
    const pid = el.dataset.amall, q2 = $('#amQ').value.trim().toLowerCase();
    for (const m of (plats.find(p => p.id === pid) || {}).models || []) {
      if (q2 && !m.id.toLowerCase().includes(q2)) continue;      // 筛着的时候「全选」只选看得见的
      const k = m.id + '\u0001' + pid;
      AM.picked.set(k, { model: m.id, provider: pid });
    }
    amRender();
  });
}

async function amSave(clearAll) {
  if (AM.busy) return;
  AM.busy = true;
  $('#amSave').disabled = true; $('#amClear').disabled = true;
  $('#amSt').textContent = '保存中…';
  const picked = clearAll ? [] : [...AM.picked.values()];
  let r;
  try { r = await jpost('/api/agent-models/' + encodeURIComponent(AM.agent), { models: picked }); }
  catch (e) { r = { ok: false, error: '保存失败：' + ((e && e.message) || e) }; }
  AM.busy = false;
  $('#amSave').disabled = false; $('#amClear').disabled = false;
  if ($('#amModal').hidden) { refreshHeader(); return; }
  if (!r.ok) { $('#amSt').textContent = r.error || '保存失败'; return; }
  AM.picked = new Map((r.bound || []).map(b => [b.model + '\u0001' + (b.provider || 'default'), b]));
  const me = (AM.data.agents || []).find(x => x.id === AM.agent);
  if (me) me.bound = r.bound || [];
  amRender();
  $('#amSt').textContent = (r.note || '') + ' · 已热加载，模型下拉里即可见';
  refreshHeader();          // 列表那一行的「已关联 N」与各处模型下拉当场跟上
}

$('#amClose').onclick = () => hideModal($('#amModal'));
$('#amQ').oninput = () => amRender();
$('#amOnlyOn').onchange = () => amRender();
$('#amSave').onclick = () => amSave(false);
// 「全部取消」只清界面上的勾，不直接写盘：写盘永远只走「保存关联」那一个出口，误点一下不会丢关联
$('#amClear').onclick = () => { AM.picked.clear(); amRender(); $('#amSt').textContent = '已全部取消勾选，点「保存关联」才生效'; };

/* 停用/启用一家通道（第四十二批）。与「移除」同一条纪律：先 GET 预演，把「改哪一行、从什么改成什么」
   原样摊出来再动手——那一句是后端 Integrations.enabledPreview 算的（与真改共用行定位），界面不许自己拼一份
   "我猜会改成什么"。预演被拒（gateway、最后一家 enabled）时当场说出原因，不给确认。
   跟手：整条链路只有两次请求，成功后 refreshHeader() 当场把那一行换成停用态，不用刷新页面。 */
async function toggleAgentEnabled(b) {
  const id = b.dataset.atog, on = b.dataset.on === 'true';
  const a = agents.find(x => x.id === id);
  const name = a ? a.name : id;
  b.disabled = true;
  let r;
  try { r = await jget(`/api/agents/${encodeURIComponent(id)}/enabled-preview?on=${on}`); }
  catch (e) { r = { error: '预演请求失败：' + e.message }; }
  if (r.error) {
    b.disabled = false;
    await ahAlert(`不能${on ? '启用' : '停用'}「${name}」：\n` + r.error);
    return;
  }
  const ok = await ahConfirm(`确认${on ? '启用' : '停用'}通道「${name}」（${id}）？\n`
    + `只改 config/agents.yaml 第 ${r.lineNo} 行：\n`
    + `  - ${String(r.before).trim()}\n  + ${String(r.after).trim()}\n`
    + (r.note || '') + '\n（写之前整份备份进 runtime/data/integrations/，改完热加载，不用重启）');
  if (!ok) { b.disabled = false; return; }
  b.textContent = '写入中…';
  let w;
  try { w = await jpost(`/api/agents/${encodeURIComponent(id)}/enabled?on=${on}&confirm=true`, {}, riskHdr('agents.enabled')); }
  catch (e) { w = { error: '请求失败：' + e.message }; }
  if (w.error) {
    b.textContent = on ? '启用' : '停用'; b.disabled = false;
    await ahAlert('没改成：' + w.error + '\n（原文件已整份退回，注册表没变）');
    return;
  }
  await refreshHeader();   // 顶栏每 10 秒重画这张表：立刻重取一次，那一行的样子当场跟着变
}

/* 移除通道：先 GET 预演把「会从 config/agents.yaml 砍掉哪几行」原样摊开，确认后才写盘。
   预演与真删在后端共用同一套行切法与同一份拒绝条件（Integrations.cutOf / assertRemovable），
   不会出现"清单说能删、点下去被拒"或者"清单和实际删掉的对不上"。 */
const adCtx = { id: '', plan: null, loading: false };
async function openAgentDelModal(id, name) {
  adCtx.id = id; adCtx.plan = null; adCtx.loading = true;
  $('#adTitle').textContent = '移除通道「' + name + '」';
  $('#adSub').textContent = 'id ' + id + ' · 写盘之前先把清单摊开给你看';
  $('#adErr').hidden = true;
  $('#adGo').textContent = '确认移除这一家';
  $('#adPlan').className = 'box info';
  $('#adPlan').innerHTML = '<b>预演中…</b><div class="hint">正在算这一家占的是 config/agents.yaml 的哪几行。</div>';
  $('#adGo').disabled = true;
  showModal($('#agentDelModal'));
  let r;
  try { r = await jget('/api/agents/' + encodeURIComponent(id) + '/remove-preview'); }
  catch (e) { r = { error: '预演请求失败：' + e.message }; }
  adCtx.loading = false;
  if (r.error) {
    $('#adPlan').className = 'box err';
    $('#adPlan').innerHTML = '<b>这一家不给移除（确认按钮已禁用）。</b><div class="raw">' + esc(r.error) + '</div>';
    return;
  }
  adCtx.plan = r;
  paintAgentPlan(r);
  $('#adGo').disabled = false;
}
function paintAgentPlan(r) {
  const lines = String(r.removed || '').split('\n').filter(x => x.length).length;
  $('#adPlan').className = 'box info';
  $('#adPlan').innerHTML = '<b>会从 config/agents.yaml 砍掉这 ' + lines + ' 行</b>'
    + '<div class="raw">' + esc(r.removed || '（没算出行，先别删）') + '</div>'
    + `<div class="hint">注册表现有 <b>${r.agentCount}</b> 家 → 移除后 ${r.agentCount - 1} 家 · 文件：${esc(r.agentsFile || '')}</div>`
    + (r.note ? `<div class="hint">${esc(r.note)}</div>` : '');
}
$('#adClose').onclick = () => hideModal($('#agentDelModal'));
$('#adGo').onclick = async () => {
  if (!adCtx.plan) return;
  const b = $('#adGo');
  b.disabled = true; b.textContent = '写入中…';
  let r;
  try { r = await jdel('/api/agents/' + encodeURIComponent(adCtx.id) + '?confirm=true', riskHdr('agents.remove')); }
  catch (e) { r = { error: '移除请求失败：' + e.message }; }
  if (r.error) {
    b.textContent = '确认移除这一家'; b.disabled = false;
    const err = $('#adErr'); err.hidden = false; err.textContent = r.error;
    return;
  }
  await refreshHeader();
  b.textContent = '已移除';
  $('#adPlan').className = 'box info';
  $('#adPlan').innerHTML = '<b>已移除 ' + esc(adCtx.id) + '，注册表现有 ' + r.agentCount + ' 家（不用重启）</b>'
    + `<div class="hint">备份：${esc(r.backup || '—')}</div>`
    + '<div class="raw">' + esc(r.removed || '') + '</div>'
    + '<div class="hint">上面这几行就是刚刚砍掉的原文：想恢复，把它贴回 config/agents.yaml 再来一次「重新探测」即可（或直接回集成中心点写入）。</div>';
};

/* ================= 集成中心（Z2）：市面 ACP 工具目录 + 本机探测 + 一键接入 ================= */
let igData = null;                     // 最近一次 /api/integrations 的回包（null＝还没取到过）
let igOnlyWire = false;                // 「只看可接」开关
const igOpenDraft = new Set();         // 展开了草稿的条目 id
/**
 * 摊开正文（六步 + 更新那一行）的卡片 id。默认一个都不放：这一页有四十多张卡，
 * 每张摊开就是半屏，用户要找的只是「哪家有新版」，满页翻比看名单还累（2026-10-21 提的）。
 * 记在 JS 里而不是 DOM 上——这一页任何一次重渲染都会重建整棵列表。
 */
const igOpenCards = new Set();
const igDrafts = {};                   // id → 已经生成好的草稿文本（重新展开不必再问一遍）
/** id → {cmd, args}：界面上手填的覆盖值。整页重渲染会把输入框重建，所以值存在这儿。 */
const igOv = {};
/** id → 最近一次「执行更新」的运行状态/输出（整页重渲染也会保留，直到刷新页面）。 */
const igUpdRun = {};

/** 后台那一轮（只为让左侧「集成」格子上的新版徽标保持新鲜）：正在看这一页时不动列表 DOM，免得冲掉光标与展开态。 */
let igUpdTimer = null;

async function loadIntegrations(refresh, quiet) {
  const st = $('#igState'), box = $('#igList');
  if (!box) return;
  if (!quiet) {
    st.textContent = refresh ? '重新探测中（要起几个子进程读版本号）…' : '读取中…';
    st.className = 'sttxt off';
  }
  let d;
  try { d = await jget('/api/integrations?refresh=' + (refresh ? 'true' : 'false')); }
  catch (e) { if (!quiet) { st.textContent = '读取失败：' + e.message; st.className = 'sttxt err'; } return; }
  if (d && d.error) { if (!quiet) { st.textContent = '读取失败：' + d.error; st.className = 'sttxt err'; } return; }
  igData = d;
  $('#igMeta').textContent = `名单核对日期 ${d.catalogVersion} · 来源 ${d.source}`;
  if (!(quiet && view === 'integrations')) renderIntegrations();
  const wired = d.entries.filter(e => e.wired).length, can = d.entries.filter(e => e.canWire).length;
  const rec = d.entries.filter(e => e.recommended).length;
  const su = igUpdSummary(d.entries);
  st.innerHTML = `已探测 ${d.entries.length} 条：能个人登录的 ACP 工具 ${rec} 条 · 本机找得到 ${d.entries.filter(e => e.probe && e.probe.found).length} 条 · 已接入 ${wired} 条 · 可一键接入 ${can} 条`
    + su.tail;
  st.className = 'sttxt ' + (can ? 'ok' : 'off');
  igUpdBadge(su.behind);
  igUpdNote(d.updateCheck || {});
  clearTimeout(igUpdTimer);
  if (su.checking) igUpdTimer = setTimeout(() => loadIntegrations(false, quiet), 2500);
}

/**
 * 顶部那句「有没有新版」的统计。分档只按后端 state，前端不比版本号；
 * 关键在最后一档：查失败、本机号读不出来的那些<b>绝不并进「都在最新」</b>——
 * 没问到不等于没问题，这种时候这句话要说得出区别。
 */
function igUpdSummary(entries) {
  const reg = entries.filter(e => (e.update || {}).cmd);
  const sOf = e => (e.updateCheck || {}).state || '';
  const behindList = reg.filter(e => sOf(e) === 'behind');
  const behind = behindList.length;
  const checking = reg.filter(e => sOf(e) === 'checking').length;
  const noAns = reg.filter(e => !['behind', 'checking', 'latest', 'ahead'].includes(sOf(e))).length;
  const unreg = entries.length - reg.length;
  let tail = '';
  if (!reg.length) {
    if (unreg) tail = ` · <b style="color:var(--err)">名单 ${unreg} 条都没登记更新源</b>，所以这里没有可比的版本号（平台不拿命令名猜包名）`;
  } else if (behind) {
    // 名字直接报在这里，并做成能点的：卡片默认收缩，"哪几家有新版"不该靠满页翻。
    // 点了就滚到那张卡并当场摊开，升级命令就在里面。
    tail = ` · <b style="color:var(--warn)">${behind} 家有新版</b>：`
      + behindList.map(e => `<a class="tlink" data-igjump="${escA(e.id)}" title="${escA((e.updateCheck || {}).label || '')}">${esc(e.name)}</a>`).join('、');
  }
  else if (checking) tail = ` · ${checking} 家正在问更新源`;
  else if (noAns) tail = ` · <b style="color:var(--warn)">${noAns} 家这一轮没结论</b>（不是「没问题」，各家卡里写了为什么）`;
  else tail = ` · 登记过更新源的 ${reg.length} 家都在最新版本`;
  return { behind, checking, noAns, registered: reg.length, tail };
}

/** 左侧导航「集成」格子上的数字徽标：有新版才亮，0 家就收起（不留一个空的 0 让人以为坏了）。 */
function igUpdBadge(n) {
  const b = $('#igUpdBadge');
  if (!b) return;
  b.hidden = n <= 0;
  b.textContent = n;
}

/** 顶部那一行恒显口径：多久问一次、单次超时多久、上一轮什么时候跑的、问的到底是哪个源。 */
function igUpdNote(u) {
  const el = $('#igUpdNote');
  if (!el) return;
  if (!u.enabled) {
    el.innerHTML = `<b style="color:var(--err)">查更新：这一路没在跑</b>——`
      + `config/agenthub.yaml 里 update-check.enabled=false，一个请求都不会往外发；各家卡上那行命令照样能复制到终端自己跑。`;
    return;
  }
  el.innerHTML = `查更新：每 ${u.intervalMinutes || '—'} 分钟自动问一轮 · 单次超时 ${u.timeoutSeconds || '—'} 秒 · `
    + `上一轮 ${u.lastRunAt ? esc(new Date(u.lastRunAt).toLocaleString('zh-CN')) : '还没跑过（打开这一页或点「查更新」就跑）'} · `
    + `${esc(u.registrySource || ('更新源 ' + (u.registry || '（没定出来）')))}。`
    + `<span class="muted small">查更新只对每个登记过的包发一个 GET 问 version 字段，不下载、不自动安装；`
    + `有新版时卡片里除了复制命令还会有「执行更新」按钮，点一下才按登记过的命令跑一次，输出直接显示在卡片里。`
    + `卡片默认全部收缩，点标题行（或那颗「展开」）看它的安装、登录、接入步骤；有新版的排在最前面并描橙边，`
    + `名字也直接写上面那一行，点名字就跳过去。</span>`;
}

/**
 * 点「查更新」：叫后端把没查过/已过期的包重新排进后台队列（它自己发 GET，只问 version）。
 * 这个 POST 本身不联网、秒回，所以回完立刻再拉一次目录——卡片上先出现「检测中…」，
 * 由 igUpdTimer 那次延后重拉把结论落定，不用人再点第二下。
 */
async function igKickUpdateCheck() {
  const b = $('#igUpd');
  b.disabled = true; b.textContent = '排队中…';
  let r;
  try { r = await jpost('/api/integrations/update-check', {}); }
  catch (e) { b.disabled = false; b.textContent = '查更新'; $('#igState').innerHTML = '查更新请求失败：' + esc(e.message); return; }
  b.disabled = false; b.textContent = '查更新';
  if (r && r.enabled === false) {
    $('#igState').innerHTML = '<b style="color:var(--err)">查更新开关是关的，一家都没问</b>';
    await loadIntegrations(false);
    return;
  }
  await loadIntegrations(false);
}

function igFiltered() {
  if (!igData) return [];
  const q = ($('#igQ').value || '').trim().toLowerCase();
  return igData.entries.filter(e =>
    (!q || [e.name, e.id, e.command].join(' ').toLowerCase().includes(q)) &&
    (!igOnlyWire || e.canWire));
}

/* ================= 模型平台（第七十批，七十一批扩展） =================
   「对话打向哪里」的注册表：平台才是模型的真相源，8317 只是内置平台之一（不可删不可编），
   「默认平台」可以在任意一家之间切换（providers.yaml 根键 default:），保存 / 拉取 / 生成通道后端都当场热加载。
   key 的原文永不回到前端：卡片与弹层里只有 keyMask，编辑时留空＝保留旧值。 */
let pvData = null;
let pvEditId = null;      // 弹层正在编辑的平台 id；null＝新增

async function pvLoad() {
  const meta = $('#pvMeta'), box = $('#pvList');
  if (!box) return;
  meta.textContent = '读取中…';
  let d;
  try { d = await jget('/api/providers'); }
  catch (e) { meta.textContent = '读取失败：' + e.message; return; }
  if (d && d.error) { meta.textContent = '读取失败：' + d.error; return; }
  pvData = d;
  const def = (d.providers || []).find(p => p.id === d.defaultProviderId);
  meta.textContent = `共 ${d.providers.length} 家 · 默认平台：${def ? def.name : d.defaultProviderId} · ${d.file}`;
  pvPaint();
}

function pvHealthPill(h, enabled) {
  if (enabled === false) return '<span class="pill off" title="平台被停用：绑它的通道不可用，配置保留">OFF</span>';
  if (h === 'UP') return '<span class="pill free" title="GET {base}/models 可达，60 秒缓存">UP</span>';
  if (h === 'OFF') return '<span class="pill off">OFF</span>';
  return `<span class="pill paid" title="GET {base}/models 不通，60 秒缓存">${esc(h)}</span>`;
}

function pvPaint() {
  const box = $('#pvList');
  box.innerHTML = pvData.providers.map(p => {
    const models = p.models || [];
    const chips = models.length
      ? models.slice(0, 12).map(m => `<span class="pill" title="模型 id">${esc(m)}</span>`).join(' ')
        + (models.length > 12 ? ` <span class="muted small">…共 ${models.length} 个</span>` : '')
      : (p.default
        ? '<span class="muted small">名单实时读自网关 /api/overview，不在此登记</span>'
        : '<span class="muted small">还没登记模型清单（点「拉取模型」从平台读一份）</span>');
    const chans = (p.channels || []).length
      ? (p.channels || []).map(c => `<span class="pill git" title="agents.yaml 里 provider: ${escA(p.id)} 绑定">${esc(c)}</span>`).join(' ')
      : '<span class="muted small">还没有通道绑到这里</span>';
    const key = p.hasKey
      ? `<code>${esc(p.keyMask || '***')}</code><span class="muted small">${p.inlineKey ? '（内联）' : (p.keyFile ? '（文件 ' + esc(p.keyFile) + '）' : '')}</span>`
      : '<span class="muted">没配 key</span>';
    const isDef = !!p.default;    // 后端按 defaultProviderId 判，谁都可以当默认（第七十一批）
    const def = isDef
      ? `<span class="pill" title="不点名模型时默认打向这家；下发时点名「模型@平台」不受它影响">默认平台</span>`
      : '';
    const off = p.enabled === false ? '<span class="pill off">已停用</span>' : '';
    const note = p.note ? `<div class="muted small" style="margin-top:4px">${esc(p.note)}</div>` : '';
    const setDefBtn = isDef ? '' : `<button class="ghost mini" onclick="pvSetDefault('${escA(p.id)}')"
        title="设为默认平台（providers.yaml 根键 default:）：不点名模型、没绑通道的对话都默认打向这家。部署到别处时把常用平台设成默认，就不依赖 8317 了">设为默认</button>`;
    const btns = (p.builtin
      ? `<span class="muted small">内置平台，由 config/agenthub.yaml 的 gateway.* 四条定义；名单实时读自它的 /api/overview${isDef ? '' : '（现在不是默认平台，下发点名「模型@default」仍可打向它）'}</span>`
      : `<button class="ghost mini" onclick="pvProbe('${escA(p.id)}')" title="GET {base}/models，把平台的模型 id 名单读回来直接写进 providers.yaml（先备份再热加载）">拉取模型</button>
         <button class="ghost mini" onclick="pvChannel('${escA(p.id)}')" title="生成一条 OPENAI_COMPAT 对话通道（id = 平台id-chat）追加进 agents.yaml 并热加载，会话页下拉里马上能选；有任务没跑完时会被拦">生成对话通道</button>
         <button class="ghost mini" onclick="pvOpenEdit('${escA(p.id)}')">编辑</button>
         <button class="ghost mini" onclick="pvToggle('${escA(p.id)}')" title="${p.enabled === false ? '重新启用：绑它的通道恢复' : '停用：绑它的通道显示 OFF，配置保留'}">${p.enabled === false ? '启用' : '停用'}</button>
         <button class="ghost mini" onclick="pvDelete('${escA(p.id)}')" title="有通道绑着时删不掉；设为默认后要先换默认再删">删除</button>`)
      + setDefBtn;
    return `<div class="pvcard${p.enabled === false ? ' pvoff' : ''}">
      <div class="pvhead">
        <b>${esc(p.name)}</b> <span class="muted small">${esc(p.id)}</span>
        ${def}${off}${pvHealthPill(p.health, p.enabled)}
        <span class="pvspring"></span>
        ${btns}
      </div>
      <div class="pvrow"><span class="pvk">Base URL</span><code>${esc(p.baseUrl)}</code></div>
      <div class="pvrow"><span class="pvk">Key</span>${key}</div>
      <div class="pvrow"><span class="pvk">默认模型</span>${p.model ? '<code>' + esc(p.model) + '</code>' : '<span class="muted small">未设（下发时点名）</span>'}</div>
      <div class="pvrow"><span class="pvk">模型清单</span>${chips}</div>
      <div class="pvrow"><span class="pvk">绑定通道</span>${chans}</div>
      ${note}
    </div>`;
  }).join('');
}

/* 拉模型：一次 POST 把平台的 /models 读回来写进 providers.yaml（save=true），回完重画。 */
async function pvProbe(id) {
  const p = (pvData.providers || []).find(x => x.id === id);
  if (!await ahConfirm(`从「${p ? p.name : id}」拉取模型清单？\n会用它配的 base-url + key 发一个 GET /models（15 秒超时），读到的名单直接写回 providers.yaml（先备份）。`)) return;
  const r = await jpost(`/api/providers/${encodeURIComponent(id)}/probe?save=true`, {});
  if (r.error) { await ahAlert('拉取失败：' + r.error); return; }
  await ahAlert(`拉到 ${r.count} 个模型 id，已写回 providers.yaml。`);
  pvLoad();
}

/* 设为默认平台：POST 根键 default:，当场热加载；不点名模型、未绑通道的对话从此默认打向这家。 */
async function pvSetDefault(id) {
  const p = (pvData.providers || []).find(x => x.id === id);
  if (!await ahConfirm(`把「${p ? p.name : id}」设为默认平台？\n\n不点名模型、没绑通道的对话都默认打向这家（providers.yaml 根键 default:，当场热加载）。`,
    { title: '设为默认模型平台' })) return;
  const r = await jpost('/api/providers/default', { id }, riskHdr('providers.default'));
  if (r.error) { await ahAlert('设置失败：' + r.error); return; }
  pvLoad();
}

/* 生成对话通道：走后端的 create-channel（追加 agents.yaml + 热加载，失败自动退回原文）。 */
async function pvChannel(id) {
  const p = (pvData.providers || []).find(x => x.id === id);
  if (!await ahConfirm(`给「${p ? p.name : id}」生成一条对话通道（${id}-chat）？\n会追加进 config/agents.yaml 并热加载；有任务没跑完时后端会拦住。`)) return;
  const r = await jpost(`/api/providers/${encodeURIComponent(id)}/create-channel`, {});
  if (r.error) { await ahAlert('生成失败：' + r.error); return; }
  await ahAlert(`已生成通道 ${r.channelId}，会话页「执行 Agent」下拉里现在就能选。`);
  pvLoad();
}

async function pvDelete(id) {
  const p = (pvData.providers || []).find(x => x.id === id);
  if (!await ahConfirm(`删除平台「${p ? p.name : id}」（${id}）？\n\n绑着通道时删不掉；配置文件会先备份。`,
    { title: '删除模型平台', danger: true, ok: '删除' })) return;
  const r = await jdel('/api/providers/' + encodeURIComponent(id), riskHdr('providers.delete'));
  if (r.error) { await ahAlert('删除失败：' + r.error); return; }
  pvLoad();
}

/* 停用 / 启用：复用保存口，只翻 enabled 一位（其余字段按原值带回，key 留空＝保留旧值）。 */
async function pvToggle(id) {
  const p = (pvData.providers || []).find(x => x.id === id);
  if (!p) return;
  const to = p.enabled === false;
  const body = { id, name: p.name, baseUrl: p.baseUrl, keyFile: p.keyFile || '',
    model: p.model || '', models: p.models || [], note: p.note || '', enabled: to };
  const r = await jpost('/api/providers', body);
  if (r.error) { await ahAlert((to ? '启用' : '停用') + '失败：' + r.error); return; }
  pvLoad();
}

function pvErr(msg) {
  const el = $('#pvErr');
  el.textContent = msg || '';
  el.hidden = !msg;
}

function pvOpenNew() {
  pvEditId = null;
  $('#pvModalTitle').textContent = '新增模型平台';
  $('#pvId').value = ''; $('#pvId').disabled = false;
  $('#pvName').value = ''; $('#pvBase').value = '';
  $('#pvKey').value = ''; $('#pvKey').placeholder = 'sk-...';
  $('#pvKeyFile').value = ''; $('#pvModel').value = ''; $('#pvModels').value = '';
  $('#pvNote').value = ''; $('#pvEnabled').checked = true;
  pvErr('');
  $('#pvModal').hidden = false;
  $('#pvId').focus();
}

function pvOpenEdit(id) {
  const p = (pvData.providers || []).find(x => x.id === id);
  if (!p || p.default) return;
  pvEditId = id;
  $('#pvModalTitle').textContent = '编辑模型平台 · ' + id;
  $('#pvId').value = p.id; $('#pvId').disabled = true;   // id 是绑定与接口路径的钥匙，编辑时不许动
  $('#pvName').value = p.name || '';
  $('#pvBase').value = p.baseUrl || '';
  $('#pvKey').value = '';
  $('#pvKey').placeholder = p.inlineKey ? '已保存内联 key（' + (p.keyMask || '***') + '）；留空＝保留' : '';
  $('#pvKeyFile').value = p.keyFile || '';
  $('#pvModel').value = p.model || '';
  $('#pvModels').value = (p.models || []).join('\n');
  $('#pvNote').value = p.note || '';
  $('#pvEnabled').checked = p.enabled !== false;
  pvErr('');
  $('#pvModal').hidden = false;
}

async function pvSave() {
  const body = {
    id: pvEditId || '',
    newId: ($('#pvId').value || '').trim(),
    name: ($('#pvName').value || '').trim(),
    baseUrl: ($('#pvBase').value || '').trim(),
    key: $('#pvKey').value,
    keyFile: ($('#pvKeyFile').value || '').trim(),
    model: ($('#pvModel').value || '').trim(),
    models: $('#pvModels').value,
    note: ($('#pvNote').value || '').trim(),
    enabled: $('#pvEnabled').checked,
  };
  const r = await jpost('/api/providers', body);
  if (r.error) { pvErr(r.error); return; }
  $('#pvModal').hidden = true;
  pvLoad();
}

$('#pvAdd').onclick = pvOpenNew;
$('#pvClose').onclick = $('#pvCancel').onclick = () => { $('#pvModal').hidden = true; };
$('#pvSave').onclick = pvSave;

/**
 * 把目录里的一行拆成「能整条复制的命令」和「只能看的说明」两类片段。
 *
 * 为什么不能像以前那样整行判一次：名单里的写法绝大多数是
 * 「官方 Windows 一行式（2026-10-19 核对 docs.trae.cn）：irm https://trae.cn/trae-cli/install_v2.ps1 | iex」
 * ——整行给复制按钮会把半句中文粘进终端（比不给按钮更害人），整行不给按钮又让人没法拷那条 irm。
 * 所以按全角标点切段，逐段单独判，只有真命令那一段才配按钮。
 *
 * 判定标准是硬的两条，缺一条就当说明：段里一个中文字符都没有，且第一个词在本表认得的命令名里
 * （或者是个 .\ 这样的相对路径）。认不出来就不给按钮——宁可少给一颗，也不能给一颗粘出中文的。
 * 特殊处理「A / B / C」这种并列写法：只有每一段都独立像命令时才拆，避免把 URL 里的斜杠切开。
 */
const IG_CJK = /[\u3000-\u303F\u3400-\u4DBF\u4E00-\u9FFF\uF900-\uFAFF\uFE30-\uFE4F\uFF00-\uFFEF]/;

/** 名单里不会出现 \x01，用它当「这段括号先拿走」的占位符边界，切段时不会被误伤。 */
const IG_MARK = '\x01', IG_HOLD = /\x01(\d+)\x01/g, IG_HOLD_BARE = /\x01\d+\x01/g;

/**
 * 什么算「一条命令」，分两档判，因为这两种假阳性完全不一样：
 * · 包管理器／下载器（npm、curl、irm…）光写一个词不是命令，粘进终端只会打出一页帮助，所以要求它后面还带着参数；
 * · 各家 Agent 自己的 CLI（vibe-acp、kiro-cli、opencode…）单独一个词就是完整命令（零参数也能起 ACP），
 *   按上一档拦就会把名单里明写的入口判成说明。
 * 两档都还要求整段没有中文——这一条才是"不会把半句说明粘进终端"的真正保证。
 */
const IG_PKG_TOKENS = /^(npm|pnpm|yarn|bun|npx|pip|pipx|uv|uvx|conda|brew|scoop|winget|choco|go|cargo|gem|dotnet|curl|wget|git|gh|powershell|pwsh|setx|mkdir|sh|bash|zsh|irm|iwr|Invoke-WebRequest|Invoke-RestMethod|Invoke-Expression|Install-Module|New-Item|Start-Process|Expand-Archive|msiexec)\b/i;
const IG_CLI_TOKENS = /^(opencode|codex|qwen|gemini|cline|goose|stakpak|droid|traecli|trae-cli|kiro-cli|copilot|agent|vibe|vibe-acp|codebuddy|cbc|claude|qodercli)\b/i;

function igIsCmd(s) {
  const t = String(s).trim();
  if (!t || IG_CJK.test(t)) return false;
  if (/^\.{0,2}[\\/]/.test(t)) return true;                    // .\download_cli.ps1 这种相对路径写法
  if (/^\$env:[A-Za-z_][A-Za-z0-9_]*\s*=/.test(t)) return true; // 「先设变量再装」整行：$env:KIMI_INSTALL_DIR='…'; irm … | iex
  if (IG_CLI_TOKENS.test(t)) return true;                       // 一个词就是它的完整入口
  return IG_PKG_TOKENS.test(t) && t.split(/\s+/).length >= 2;   // 光一个 "npm" 不算命令，那是个词
}

/**
 * 拆法：先把「中文说明：」这个前缀摘出来（冒号前带中文才算前缀），再把括号里的说明护住——
 * 并列逗号最爱待在括号里（"（1.0.0，MIT）"），不护住就把手上一句说明切成三截。
 * 剩下的按全角分号/逗号与「 或 」切段，逐段判命令；「A / B / C」这种并列只在每段都独立像命令时才拆，
 * 免得把 URL 里的斜杠切开。
 * 半角 `;` 不再当分段符：PowerShell 的「先设变量再装」是一条命令（$env:KIMI_INSTALL_DIR='…'; irm … | iex），
 * 从中间切开会让后一颗按钮少了变量、装回默认盘。名单里并列一律写全角标点或「 或 」，没有一行靠半角分号分段（2026-12-09 全表核对）。
 * 兜底规矩：一整行都没切出命令，就原样退回这一行。试出来的教训是
 * "本机已装：D:/nodejs/claude.cmd（已在注册表里，走 CLI_HEADLESS 通道）" 这种纯说明被切成四行，
 * 比不切难看得多，而且一条命令也没捞到。
 */
function igCmdParts(s) {
  const orig = String(s).trim();
  // 只护全角括号：名单里的核对说明一律写成（…），而命令里的 sh -c "$(curl …)" 用的是半角括号，
  // 把半角也护住会把这条命令从中间截断（实测就是这样把 trae 的 macOS 写法切成了两截）。
  const held = [];
  const shield = orig.replace(/（[^（）]*）/g, m => { held.push(m); return IG_MARK + (held.length - 1) + IG_MARK; });
  const segs = [];
  for (const raw of shield.split(/[；，]| 或 /)) {
    let x = raw.trim();
    if (!x) continue;
    const back = v => v.replace(IG_HOLD, (mm, i) => held[+i]).trim();
    // 每段都可以有「中文说明：」前缀，而且可以叠两层：
    // "装到指定目录：先下 msi（核对说明）：irm …" 里第二段冒号前面仍是中文，
    // 只摘一层就会把后面的命令整句当成说明、一颗复制按钮都不给（2026-12-09 实测踩到）。
    for (let ci = x.indexOf('：'); ci > 0 && IG_CJK.test(x.slice(0, ci)); ci = x.indexOf('：')) {
      segs.push({ txt: back(x.slice(0, ci)) });
      x = x.slice(ci + 1).trim();
      if (!x) break;
    }
    if (!x) continue;
    const notes = [...x.matchAll(IG_HOLD)].map(m => held[+m[1]]).join(' ');
    const body = x.replace(IG_HOLD_BARE, ' ').replace(/\s+/g, ' ').trim();
    if (igIsCmd(body)) {
      if (body.includes(' / ')) {
        const alt = body.split(' / ').map(v => v.trim());
        // 并列写法只在"每一条都像一条要跑的命令"时才拆成几颗按钮。四个别名那种
        // （codebuddy / cbc / codebuddy-code / codebuddy-lowmem）说的是命令名而不是要执行的命令，
        // 整串粘进终端是乱码，粘其中一个又会直接把它的 TUI 起起来——所以这种一律当说明。
        if (alt.length > 1 && alt.every(v => igIsCmd(v) && v.split(/\s+/).length >= 2)) {
          alt.forEach((v, i) => segs.push(i === 0 && notes ? { cmd: v, also: notes } : { cmd: v }));
          continue;
        }
        segs.push({ txt: back(x) });
        continue;
      }
      segs.push(notes ? { cmd: body, also: notes } : { cmd: body });
    } else segs.push({ txt: back(x) });
  }
  // 一行都没切出命令 → 原样退回，说明文字不该被并列逗号切成四行
  return segs.some(p => p.cmd) ? segs : [{ txt: orig }];
}

/** 一行目录文字 → 若干行界面：命令行带复制按钮，说明行只是文字。 */
function igLines(arr) {
  return (arr || []).flatMap(x => igCmdParts(x).map(p => (p.cmd
    ? `<div class="cmdrow"><code>${esc(p.cmd)}</code><button class="ghost mini" data-copy="${escA(p.cmd)}" title="复制这一行，到终端里自己执行（本平台不会替你跑任何安装命令）${p.also ? '｜' + escA(p.also) : ''}">复制</button>${p.also ? `<span class="muted small">${esc(p.also)}</span>` : ''}</div>`
    : `<div class="steptxt">${esc(p.txt)}</div>`))).join('');
}

/** 登录三问的一条：命令非空才给复制按钮；空串是「官方没查到这条原话」，界面把这句说明恒显出来。 */
function igCmdRow(tag, cmd, note, tail, tip) {
  return `<div class="cmdrow"><span class="cmdtag">${esc(tag)}</span>`
    + (cmd ? `<code>${esc(cmd)}</code><button class="ghost mini" data-copy="${escA(cmd)}" title="${escA(tip || '复制这一行，自己贴到该敲的地方执行（终端，或它自己的 TUI）——平台不替你跑，也不去看你登没登（没有登录体检这一档）')}">复制</button>`
      : `<span class="muted small">官方文档没查到这条命令的原话（留空＝没核实，不给你编一条看着像的）${note ? '：' + esc(note) : ''}</span>`)
    + (tail ? `<div class="muted small" style="flex:1 1 100%">${tail}</div>` : '')
    + '</div>';
}

/**
 * 这台机器上这一条到底该怎么敲。
 * 目录里核对的是通用写法（裸命令名），可这台机器的第三方 CLI 一律装在 D:\ai-cli\<厂商>\ 下、
 * 没进 PATH——照原文 `codex login` 粘进 PowerShell 只会得到 CommandNotFoundException（用户 2026-10-19 实测）。
 * 所以命令名探不到、但按绝对路径（extraPaths 或注册表里那条通道写的路径）探到了的时候，
 * 把这一行换成能直接跑的写法，原文照旧附在下面一行：不藏原文，也不让人自己拼路径。
 * 不以该命令名开头的写法（TUI 里的 /login、/connect 那一类）不改写，那是它自己界面里的入口。
 */
function igLocalCmd(e, p, cmd) {
  const raw = String(cmd || '').trim();
  const bare = String(e.command || '').trim();
  if (!raw || !bare || !p || !p.found || !p.path) return { cmd: raw };
  if (/^PATH 上的/.test(String(p.how || ''))) return { cmd: raw };   // 名字本身就能敲到，别把路径塞给人家
  if (raw !== bare && !raw.startsWith(bare + ' ')) return { cmd: raw };
  const rest = raw.slice(bare.length).trim();
  return {
    cmd: `& "${p.path}"${rest ? ' ' + rest : ''}`,
    tail: `名单原文 <code>${esc(raw)}</code>：这台机器的 PATH 上没有 <code>${esc(bare)}</code>，`
      + `上面给的是探测到的绝对路径写法（PowerShell 要带开头的 <code>&amp;</code>；`
      + `换成 cmd 就把 <code>&amp;</code> 和引号去掉）`
  };
}

/**
 * 这一家到底有没有新版——结论只从后端 `updateCheck.state/label/reason` 读，前端一个版本号都不比。
 * 理由不是省事：本机版本号那一栏可能是「拒绝访问。」这种报错原话（cursor 实测），前端拿去比就会
 * 得出一个像模像样的假"最新"；后端已经把这种判成 noversion，界面照它的话说就对了。
 */
const IG_UPD_CLS = {
  behind: 'quota',        // 有新版＝要点东西了，用醒目档而不是报错档
  latest: 'free', ahead: 'free',
  checking: 'readonly', error: 'readonly', noversion: 'readonly',
  unconfigured: 'readonly', missing: 'readonly', disabled: 'readonly'
};

/** 头上的版本药丸：文案直接用后端 label（「有新版：x → y」「已是最新（y）」「没登记更新源 · 平台不猜」…）。 */
function igUpdPill(u) {
  const s = (u && u.state) || 'disabled';
  return `<span class="pill ${IG_UPD_CLS[s] || 'readonly'}" title="${escA((u && u.reason) || '这一档为什么没值，写在这张卡的更新那一行里')}">版本：${esc((u && u.label) || '未检测')}</span>`;
}

/**
 * 卡里恒显的那一行「怎么升 + 这个结论是怎么来的」。
 * 有登记命令就给复制按钮（口径和安装命令那几行一样：复制了你自己跑，平台不代跑）；
 * 没登记就把「为什么不给」写在明面上，不留一行空白让人以为这里没信息。
 */
function igUpdateRow(e) {
  const u = e.updateCheck || {}, up = e.update || {};
  const run = igUpdRun[e.id];
  const behind = u.state === 'behind';
  const busy = !!(run && run.running);
  if (up.cmd) {
    const tip = '复制到终端自己执行；有新版时也可以直接点旁边的「执行更新」，按登记命令跑一次并回显输出。平台不自动下载、不自动跑。';
    const btn = (behind || busy)
      ? `<button class="primary mini" type="button" data-updrun="${escA(e.id)}"${busy ? ' disabled' : ''}`
        + ` title="${escA(busy ? '这一家的更新命令正在执行，等它跑完显示输出…' : '点一下直接执行上面这条更新命令（按集成目录登记过的命令跑一次），输出显示在这里')}">`
        + `${busy ? '更新中…' : '执行更新'}</button>`
      : '';
    let html = `<div class="cmdrow"><span class="cmdtag">${esc(up.pkg ? '更新命令 · ' + up.pkg : '更新命令')}</span>`
      + `<code>${esc(up.cmd)}</code>`
      + `<button class="ghost mini" data-copy="${escA(up.cmd)}" title="${escA(tip)}">复制</button>${btn}`
      + (u.reason ? `<div class="muted small" style="flex:1 1 100%">${esc(u.reason)}</div>` : '')
      + '</div>';
    if (run) {
      // 排队（前面有别家在更新）与「跑完这一家的命令找不到了」两句都要说在明面上：
      // 前者解释为什么这次比平时慢，后者是用户最该马上知道的事（通道此刻不能用）。
      const queued = run.queuedMs > 1000 ? `（排队等了 ${Math.round(run.queuedMs / 1000)} 秒）` : '';
      const status = busy ? '正在执行更新命令，完成后把输出显示在这里…（装得慢是正常的，本机实测 npm 更新要 3 分钟上下）'
        : (run.ok ? `执行成功（退出码 0 · ${run.ms != null ? Math.round(run.ms / 1000) + ' 秒' : '已结束'}）${queued}`
          : `执行失败：${run.error || ('退出码 ' + (run.exitCode == null ? '未知' : run.exitCode))}${queued}`);
      html += `<div class="igline igupdrun small ${busy ? 'muted' : (run.ok ? 'ok' : 'err')}">`
        + `<b>更新结果</b>：${esc(status)}</div>`;
      if (run.output) html += `<pre class="igpre igupdout" data-mdcopy-host>${esc(run.output)}</pre>`;
    }
    return html;
  }
  return `<div class="igline muted small">更新命令：<span class="pill readonly">没登记更新源</span>`
    + `名单里这条没写 <code>update.pkg</code> / <code>update.cmd</code>，所以这里给不出一条可靠的升级命令。`
    + `${u.reason ? esc(u.reason) : ''}</div>`;
}

/**
 * 集成卡片里的「执行更新」：命令只由后端按 id 从集成目录里取（前端不传命令行），
 * 同步等结果并显示输出；跑完重探本机版本、重问更新源（后端已 forceRefresh），按钮随结果更新/消失。
 */
async function igRunUpdate(id) {
  const e = (igData && igData.entries || []).find(x => x.id === id) || {};
  const up = e.update || {};
  if (!up.cmd) { await ahAlert('这一家没登记更新命令'); return; }
  if (igUpdRun[id] && igUpdRun[id].running) return;
  igOpenCards.add(id);
  igUpdRun[id] = { running: true, command: up.cmd, output: '', ok: false, at: Date.now() };
  renderIntegrations();
  // 等待上限比后端那条（默认 30 分钟，排队也算在内）再宽 2 分钟：后端还在认真装的时候，
  // 前端先放弃只会让人以为失败了——被放弃的那次其实还在跑。
  let r;
  try { r = await jpost('/api/integrations/update-run', { id }, { timeoutMs: 1920000 }); }
  catch (err) { r = { ok: false, error: ((err && err.message) || String(err)) + '（如果是等太久断开的：后端那条命令可能还在跑，别马上重复点）' }; }
  igUpdRun[id] = {
    running: false,
    ok: !!(r && r.ok),
    error: (r && r.error) || '',
    exitCode: r && r.exitCode,
    timedOut: !!(r && r.timedOut),
    ms: r && r.ms,
    queuedMs: r && r.queuedMs,
    command: (r && r.command) || up.cmd,
    output: (r && r.output) || '',
    at: Date.now(),
  };
  renderIntegrations();
  try { await loadIntegrations(true); }   // 本机版本可能已变：整批重探 + 刷新更新结论
  catch (e2) { /* 重探失败不影响输出展示 */ }
}

/** 名单里到底给没给这条的登录信息（open/auth/verify/notes 四样全无＝没核实过）。 */
function igHasLogin(e) {
  const L = e.login || {};
  return !!(L.open || L.auth || L.verify || (L.notes && L.notes.length));
}

/**
 * 「打开它自己的 CLI → 登录 → 验证」这一步，是整个接入流程里唯一平台帮不上忙的一环：
 * 登录态在它自己的账号目录里，本平台不替你跑命令、也不起 ACP 握手去猜你登没登（你明确否掉了登录体检）。
 * 所以这一步是 manual 态：**永远不会自动打勾**，也不会因为它没打勾就把后面的步骤判成"轮不到"——
 * 写进 agents.yaml 和登录是两件独立的事，先接后登、先登后接都使得。
 */
function igLoginStep(e, p) {
  const L = e.login || {};
  const o = igLocalCmd(e, p, L.open), a = igLocalCmd(e, p, L.auth), v = igLocalCmd(e, p, L.verify);
  const body = !igHasLogin(e)
    ? '<div class="steptxt">这一条的登录命令没核实过（名单里 login 是空的）：照官方文档做，别把别家的写法套过去——它个人入口到底叫 <code>/login</code>、<code>/connect</code> 还是 <code>xxx login</code>，猜错只是白敲一遍，猜对了还以为登上了更麻烦。</div>'
    : igCmdRow('打开它的 CLI', o.cmd, null, o.tail)
      + igCmdRow('登录', a.cmd, null, a.tail)
      + igCmdRow('验证登进去了', v.cmd, null, v.tail)
      + igLines(L.notes);
  return {
    title: '在自己的终端里打开它的 CLI，登录（这一步平台代做不了）',
    manual: true,
    todo: !p.found,
    body: `<div class="steptxt muted small">下面每一行都是名单里现场核对过的原文命令，点「复制」再粘到终端里跑`
      + `（这台机器 PATH 上没有它的命令名时，给出的那一行已经换成探测到的绝对路径写法，原文在那一行下面）。`
      + `本平台不下载、不执行任何第三方命令，也<em>不检测你登没登</em>——所以下面不会出现「✓ 已完成」，`
      + `这一行请你自己确认。个人登录档显示在卡片头上：<b>${igPersonal(e.personalLogin)}</b>。</div>${body}`
  };
}

const IG_PERSONAL = {
  free: ['个人有免费档', 'var(--ok)'],
  paid: ['个人可登录，但要付费订阅', 'var(--warn)'],
  key: ['只能自带 API key', 'var(--warn)'],
  none: ['官方已撤个人入口', 'var(--err)']
};
function igPersonal(v) {
  const t = IG_PERSONAL[v];
  return t ? esc(t[0]) : '个人登录档未核实';
}
const IG_PERSONAL_CLS = { free: 'free', paid: 'quota', key: 'quota', none: 'paid' };

/** 这份许可在不在平台依赖白名单（Apache/MIT/BSD）里。认不出（空/没核实）一律算白名单外，不猜。 */
function igLicOk(s) { return /^(apache-?2\.0|mit|bsd)/i.test(String(s || '').trim()); }

/**
 * 傻瓜式接入步骤：从这条目录自己已有的字段（探测结果 / protocol / acpArgs / login / wired）推出来，
 * 不给每家手写一份——这样名单里新增一条，它自动长出同规格的步骤，不会出现"某几条有、某几条没"。
 * 每一步都标出「✓ 已经做完了 / → 现在做这步 / 待办」，用户回来一眼就知道卡在第几步；
 * 登录那一步是第四种状态「在终端里自己做」，平台看不见，所以永不打勾也不挡后面的路。
 */
function igSteps(e) {
  const p = e.probe || {};
  const vargs = (e.versionArgs && e.versionArgs.length) ? e.versionArgs.join(' ') : '--version';
  const verify = e.command ? e.command + ' ' + vargs : '';
  const out = [];
  out.push({
    title: '装上它（或确认它已经在这台机器上）',
    done: !!p.found,
    body: (e.install && e.install.length
      ? igLines(e.install)
      : '<div class="steptxt">目录里没有核对过的安装命令——照官方文档装，别照抄网上流传的包名。</div>')
      + (e.docs ? `<div class="steptxt">官方文档：<a href="${escA(e.docs)}" target="_blank" rel="noreferrer">${esc(e.docs)}</a></div>` : '')
  });
  out.push({
    title: verify ? '回到这一页点「重新探测」，让它被认出来'
      : '命令名核对过之后，这一页才探得到它',   // 没命令名就不摆「重新探测」按钮：点了也只会再报一次探不到
    done: !!p.found,
    body: p.found
      ? `<div class="steptxt ok">已探到：<code>${esc(p.path)}</code>${p.version ? ' · 版本 ' + esc(p.version) : ''} <span class="muted small">（${esc(p.how)}）</span></div>`
      : `<div class="steptxt">现在还没探到：${esc(p.reason || 'PATH 与常见安装位置里都没有它')}${verify ? '。装好后按 <code>' + esc(verify) + '</code> 能回版本号，再点这颗按钮 <button class="ghost mini" data-reprobe="${escA(e.id)}" title="只重探这一条所在的那一批：起几个子进程读版本号，大概一两秒">重新探测</button>' : ''}。</div>`
  });
  if (!e.redline && (e.protocol === 'acp' || igHasLogin(e))) out.push(igLoginStep(e, p));
  if (!e.redline) {
    out.push({
      title: '预览接入草稿，核对命令与参数',
      done: !!e.wired || igOpenDraft.has(e.id),
      todo: !p.found,
      body: p.found
        ? `<div class="steptxt">${e.wired ? '这条已经接入过了，不用再走一遍（注册表 id：<code>' + esc(e.wired) + '</code>）。要改参数就点「预览接入草稿」重生成一份，再手工编辑 config/agents.yaml。'
            : (e.acpArgsGiven
              ? (e.acpArgs && e.acpArgs.length
                ? '启动参数是名单里核对过的 <code>' + esc(e.acpArgs.join(' ')) + '</code>；不对就在草稿上面的框里改。'
                : '名单里核对过：<b>它零参数就能起 ACP</b>（args 是空的，不是没核对）。要在草稿上面的框里另填也行。')
              : '它讲 ACP，但启动参数名单里没核对过：在草稿上面的「ACP 参数」框里照官方文档填一条，否则草稿不会给写入按钮。')}
          <button class="ghost mini" data-draft="${escA(e.id)}">${igOpenDraft.has(e.id) ? '收起草稿' : '预览接入草稿'}</button></div>`
        : '<div class="steptxt muted">等上一步探到了才做得到（现在还不知道该用哪个可执行文件起它）。</div>'
    });
    out.push({
      title: '点「确认写入并热加载」——不用重启服务',
      done: !!e.wired,
      todo: !p.found || !e.canWire,
      body: e.wired
        ? `<div class="steptxt ok">已在注册表里（config/agents.yaml 的 <code>${esc(e.wired)}</code>）。</div>`
        : '<div class="steptxt">写入前会把整份 agents.yaml 备份到 <code>runtime/data/integrations/</code>；万一新写的这段解析不过，会当场退回原文。上一步展开的草稿下面就是这颗按钮。</div>'
    });
    out.push({
      title: '在会话页/工作台的下拉里选它开跑',
      done: !!e.wired,
      todo: !e.wired,
      body: e.wired
        ? '<div class="steptxt ok">「执行 Agent」下拉里已经能看到它。要它改文件记得勾「允许改文件」；ACP 通道改文件前会弹审批，请在时限内点一下（超时那轮会被平台中止，界面上会写明不是你点的取消）。</div>'
        : '<div class="steptxt muted">接入完成后这一步自动完成。</div>'
    });
  }
  // manual 那一步（登录）平台看不见，永不打勾；但它也不该把后面的步骤压成"轮不到"——
  // 先接后登、先登后接都使得，所以算「现在做这步」时跳过它。
  const firstOpen = out.findIndex(s => !s.done && !s.todo && !s.manual);
  return `<ol class="steps">${out.map((s, i) => {
    const state = s.done ? 'done' : (s.todo ? 'wait' : s.manual ? 'manual' : (i === firstOpen ? 'now' : 'wait'));
    const tip = s.done ? '这一步已经完成了'
      : state === 'manual' ? '这一步要在终端里自己做，平台不执行第三方命令、也不起握手去试你登没登，所以永远不打勾'
      : state === 'now' ? '你现在卡在这一步' : '这一步还轮不到（前面的没做完）';
    return `<li class="step ${state}">
      <span class="n" title="${escA(tip)}">${s.done ? '✓' : (i + 1)}</span>
      <div class="sc"><b>${esc(s.title)}</b>${state === 'now' ? '<span class="pill quota">现在做这步</span>' : ''
        }${state === 'manual' ? '<span class="pill">这一步在终端里做，平台代做不了</span>' : ''}
        ${s.body}</div></li>`;
  }).join('')}</ol>` + igVerdict(e, out);
}

/**
 * 这一家到底能不能用——结论必须单独判，绝不能由「步骤都打勾了」推出来。
 * 之前的收尾句是数着 done 写的，于是 Trae（红线不接、只有两步且都打勾）显示成
 * 「五步都走完了：这一家现在能直接用」，跟卡片头上的「红线不接」当面对撞。
 */
function igVerdict(e, out) {
  const p = e.probe || {};
  const cls = t => `<div class="hint igverdict">${t}</div>`;
  const loginNo = out.findIndex(s => s.manual) + 1;
  const login = loginNo ? `登录那一环（第 <b>${loginNo}</b> 步）平台看不到，得你自己在终端里做过——没登的话接入照样能写进去，跑起来才会被它自己顶回。` : '';
  if (e.wired)
    return cls(`结论：<b style="color:var(--ok)">已经接好了，现在就能用</b>——「执行 Agent」下拉里选它（注册表 id：<code>${esc(e.wired)}</code>`
      + `${e.wiredPath ? `，用的就是 <code>${esc(e.wiredPath)}</code>` : ''}）。${login}`);
  if (e.redline)
    return cls(`结论：<b style="color:var(--err)">接不了，而且不是你操作不对</b>——这一条踩了平台红线（${esc(e.redline)}）。`
      + `上面那两步只说明本机有没有它，做完也不会接入。`);
  if (!e.canWire) {
    const gap = e.protocol === 'acp'
      ? `它讲 ACP，但启动参数这一项名单里没核对过（缺的是参数，不是入口）——在草稿上面的「ACP 参数」框里照官方文档填一条就能接。`
      : `它没有平台能用的无头/ACP 入口（protocol=${esc(e.protocol || '未知')}），这一条要等它自己提供无头入口，不是这里能补的。`;
    return cls(`结论：<b style="color:var(--err)">现在接不了</b>——${gap}`
      + `${p.found ? '本机装了、也探到了。' : '本机还没探到它。'}（缺哪一环写在上面那一行）`);
  }
  if (!p.found)
    return cls(`结论：<b style="color:var(--warn)">能接，但得先装上</b>——做完第 1 步（本机探到它）才谈得上接入。`);
  const n = out.findIndex(s => !s.done && !s.todo && !s.manual) + 1;
  return cls(`结论：<b style="color:var(--ok)">能接，就差最后两下</b>——本机已探到 <code>${esc(p.path)}</code>，`
    + `平台侧你现在卡在第 <b>${n || out.findIndex(s => !s.done) + 1}</b> 步（共 ${out.length} 步），走完就能在下拉里选它。${login}`);
}

/** 一条目录 = 一张卡：协议、本机探测结果、傻瓜式步骤（装什么→跑什么命令→怎么验→怎么接），全都在明面上。 */
function igCard(e) {
  const p = e.probe || {};
  const dot = e.wired ? 'up' : (p.found ? (e.canWire ? 'up' : 'off') : 'down');
  const statePill = e.wired ? `<span class="pill free">已接入 · ${esc(e.wired)}</span>`
    : e.canWire ? '<span class="pill free">可一键接入</span>'
    : e.redline ? '<span class="pill paid">红线不接</span>'
    : p.found ? '<span class="pill quota">探到了但接不了</span>'
    : '<span class="pill">本机没探到</span>';
  const why = e.whyNot ? `<div class="igline muted small">${esc(e.whyNot)}</div>` : '';
  const note = e.note ? `<div class="igline muted small">${esc(e.note)}</div>` : '';
  const redline = e.redline ? `<div class="igline" style="color:var(--err)">红线：${esc(e.redline)}</div>` : '';
  // 许可这条只写现场核对到的原话，长文本恒显在一行里（药丸上放不下，也不该让人悬停才知道是不是专有）。
  const lic = e.license ? `<div class="igline muted small">许可核对：${esc(e.license)}`
    + `<span class="pill ${igLicOk(e.license) ? 'free' : 'readonly'}" title="平台依赖白名单是 Apache/MIT/BSD；这一条说的是它自己那份二进制的许可，不是你 jar 里的依赖">${igLicOk(e.license) ? '白名单内' : '白名单外'}</span></div>` : '';
  const personal = `<span class="pill ${IG_PERSONAL_CLS[e.personalLogin] || 'readonly'}" `
    + `title="个人登录档：名单里 personalLogin 字段现场核对的结果，空值＝没查到官方说法，不是「没有免费档」">个人登录：${igPersonal(e.personalLogin)}</span>`;
  // 「有没有新版」这一行只在两种情况下占地方：登记过更新命令的，以及已经接进来的（这一页就是你想知道
  // "接了这么多，谁的版本旧了"）。其余条目只留头上那颗药丸，免得几十张卡各挂一行没命令的说明。
  const upd = e.update || {};
  const updRow = (upd.cmd || e.wired) ? igUpdateRow(e) : '';
  // 「有没有新版」是收缩态下唯一还能一眼看到的线索，所以它进卡片头那颗药丸，不进正文。
  const behind = (e.updateCheck || {}).state === 'behind';
  const open = igOpenCards.has(e.id);
  const draft = igOpenDraft.has(e.id)
    ? `<div class="igdraft">
        <div class="row" style="gap:6px;flex-wrap:wrap">
          <input class="ig-cmd" data-id="${escA(e.id)}" value="${escA((igOv[e.id] || {}).cmd || '')}" placeholder="命令覆盖（留空＝${escA(p.found ? p.path : e.command)}）" style="flex:1 1 220px">
          <input class="ig-args" data-id="${escA(e.id)}" value="${escA((igOv[e.id] || {}).args || '')}" placeholder="ACP 参数覆盖，空格分隔（留空＝${escA((e.acpArgs || []).join(' ') || '目录里的')}）" style="flex:1 1 220px">
          <button class="ghost mini" data-redraft="${escA(e.id)}" title="用上面两个覆盖值重新生成一次草稿（只回显文本，不写盘）">按上面的值重生成</button>
          <button class="ghost mini" data-mdcopy title="复制下面这一整段草稿原文，贴到自己的 config/agents.yaml 里也行（本平台不替你写盘）">复制草稿</button>
        </div>
        <pre class="igpre" data-pre="${escA(e.id)}" data-mdcopy-host>${esc(igDrafts[e.id] || '生成中…')}</pre>
        <div class="row" style="gap:6px">
          <button class="primary mini" data-apply="${escA(e.id)}" title="把上面这段追加进 config/agents.yaml，并热加载注册表（不用重启服务）。写入前原文件会备份到 runtime/data/integrations/">确认写入并热加载</button>
          <button class="ghost mini" data-closedraft="${escA(e.id)}" title="收起草稿（什么都没写）">收起</button>
          <span class="sttxt off" data-apstat="${escA(e.id)}"></span>
        </div>
      </div>` : '';
  return `<div class="igrow${e.wired ? ' wired' : ''}${e.redline ? ' blocked' : ''}${behind ? ' igbehind' : ''}" data-row="${escA(e.id)}">
    <div class="ighead" data-fold="${escA(e.id)}"
      title="点这一行展开／收回下面的安装、登录、接入步骤（头上的药丸一直都能看到，收缩不影响你读它的状态和版本）">
      <span class="igcaret">${open ? '收起' : '展开'}</span>
      <span class="dot ${dot}"></span><b>${esc(e.name)}</b>
      <span class="pill">${esc(e.protocol)}</span>
      ${personal}
      <span class="muted small mono">${esc(e.id)} · 命令 <code>${esc(e.command || '（未知）')}</code></span>
      ${statePill}
      ${igUpdPill(e.updateCheck)}
      <span class="hgrp">
        ${e.docs ? `<a class="ghost mini iglink" href="${escA(e.docs)}" target="_blank" rel="noreferrer" title="官方文档（新窗口打开）">官方文档</a>` : ''}
        <button class="ghost mini" data-draft="${escA(e.id)}" title="只生成要写进 config/agents.yaml 的那几行给你看，不落盘">${igOpenDraft.has(e.id) ? '收起草稿' : '预览接入草稿'}</button>
      </span>
    </div>
    ${open ? redline + why + lic + note + updRow + igSteps(e) + draft : ''}
  </div>`;
}

/** 「其余条目」折叠区的开合状态：这一页任何一次重渲染都会重建 DOM，所以状态记在这儿而不是 DOM 里。 */
let igMoreOpen = false;
const IG_TIER = { free: 0, paid: 1, key: 2, none: 3 };

/**
 * 区内排序。有新版的那几家排最前——卡片默认全收缩，「谁要升级」这件事不该靠满页翻，
 * 置顶 + 头上那颗橙色药丸 + 描边，不点开也认得出。其余按"离能用还差几步"：已接入 → 本机已探到 → 还没装，
 * 同档再按个人登录档、名字排。
 */
function igSort(a, b) {
  const k = e => (e.wired ? 0 : (e.probe && e.probe.found ? 1 : 2));
  const upd = e => ((e.updateCheck || {}).state === 'behind' ? 0 : 1);
  return upd(a) - upd(b) || k(a) - k(b) || (IG_TIER[a.personalLogin] ?? 9) - (IG_TIER[b.personalLogin] ?? 9)
    || String(a.name).localeCompare(String(b.name));
}

function igGroup(title, why, list) {
  if (!list.length) return '';
  return `<h3 class="sec igsec">${esc(title)} <span class="muted small">${list.length} 条</span></h3>`
    + (why ? `<div class="hint igwhy">${why}</div>` : '')
    + list.map(igCard).join('');
}

function renderIntegrations() {
  const list = igFiltered();
  $('#igCount').textContent = igData && igData.agentsFile ? '写入目标：' + igData.agentsFile : '';
  if (!list.length) {
    $('#igList').innerHTML = '<div class="hint">这一页没有符合条件的条目（清空过滤框或关掉「只看可接」再看）。</div>';
    bindIntegrations();
    return;
  }
  const q = ($('#igQ').value || '').trim();
  let html;
  if (q || igOnlyWire) {
    // 用户已经在点名找某一条了，就别再拿分组挡路：按原样平铺，命中几条显示几条
    html = igGroup('符合这一次的过滤条件', '<span class="muted small">下面这个列表是按你输入的关键词（或「只看可接」）筛出来的，命中什么都算，不分组。</span>', list.slice().sort(igSort));
  } else {
    const rec = list.filter(e => e.recommended);
    const near = list.filter(e => !e.recommended && (e.protocol === 'acp' || e.protocol === 'cli'));
    const rest = list.filter(e => !e.recommended && e.protocol !== 'acp' && e.protocol !== 'cli');
    html = igGroup('能个人登录的 ACP 工具', '这一区就是你问的那件事：<b>讲 ACP、没踩平台红线、而且个人能登录</b>（免费档 / 付费订阅 / 自带 key 三档都收，用上面那颗彩色药丸区分，没有优劣排序——三档能不能白嫖随时变，本平台不替你去猜）。'
      + '每家卡里六步走完就能用，其中「在终端里登录」那一步平台看不见、永不打勾。已经接进来的也算在这一区，它显然个人能用。'
      + (near.length ? '另有 <b>' + near.length + '</b> 条讲 ACP 或有文档记载、但个人登录档没核实到的，放在下一区（不是不能用，是这里不敢替你写结论）。' : ''),
      rec.slice().sort(igSort))
      + igGroup('个人登录档未核实 / 官方已撤个人入口', '<span class="muted small">这一区照样能接（只要它讲了 ACP 且本机探得到），只是名单里没查到「个人能不能登录、登上要花多少钱」的原话，所以不并进推荐区。</span>', near.slice().sort(igSort))
      + igMore(rest);
  }
  $('#igList').innerHTML = html;
  bindIntegrations();
}

/** 名单里那几十条「有 ACP 相关记载、但启动参数/本机可执行文件都没核对过」的，默认折起来，别把真正能用的六条挤到屏幕外。 */
function igMore(rest) {
  if (!rest.length) return '';
  return `<details class="igmore" data-more${igMoreOpen ? ' open' : ''}>
    <summary>名单其余 ${rest.length} 条（protocol 记为 unknown：有 ACP 相关记载，但启动参数没核对过）</summary>
    <div class="hint igwhy">这一区折叠只为了屏幕放得下，里面每一条照常可搜：上面过滤框里输入它的名字就会摊开显示。
      要把它们接进来，得先照各自官方文档核对出 ACP 启动参数——本平台不猜参数，猜错会写坏 <code>config/agents.yaml</code>。</div>
    ${rest.slice().sort(igSort).map(igCard).join('')}
  </details>`;
}

function bindIntegrations() {
  // 覆盖值随输随记：这一页任何一次重渲染都会重建输入框，不记就会把用户刚敲的命令冲掉
  $$('#igList .ig-cmd').forEach(i => i.oninput = () => { igOv[i.dataset.id] = { cmd: i.value, args: (igOv[i.dataset.id] || {}).args || '' }; });
  $$('#igList .ig-args').forEach(i => i.oninput = () => { igOv[i.dataset.id] = { cmd: (igOv[i.dataset.id] || {}).cmd || '', args: i.value }; });
  $$('#igList [data-copy]').forEach(b => b.onclick = async () => {
    try { await navigator.clipboard.writeText(b.dataset.copy); b.textContent = '已复制'; }
    catch { ahPrompt('剪贴板没能写进去，手动复制这条命令：', b.dataset.copy); }
    setTimeout(() => { b.textContent = '复制'; }, 1200);
  });
  const more = $('#igList [data-more]');
  if (more) more.ontoggle = () => { igMoreOpen = more.open; };
  // 点卡片头＝开合这一张。头上的按钮和链接不归折叠管（否则点「预览接入草稿」会顺手把卡收回去）。
  $$('#igList [data-fold]').forEach(h => h.onclick = (ev) => {
    if (ev.target.closest('button,a,input,select,label')) return;
    igToggleCard(h.dataset.fold);
  });
  $$('#igList [data-draft]').forEach(b => b.onclick = () => {
    const id = b.dataset.draft;
    if (igOpenDraft.has(id)) { igOpenDraft.delete(id); renderIntegrations(); return; }
    igOpenDraft.add(id); igOpenCards.add(id);   // 草稿在正文里，要看草稿就得先把这张卡摊开
    renderIntegrations(); igMakeDraft(id);
  });
  $$('#igList [data-closedraft]').forEach(b => b.onclick = () => {
    igOpenDraft.delete(b.dataset.closedraft); renderIntegrations();
  });
  $$('#igList [data-redraft]').forEach(b => b.onclick = () => igMakeDraft(b.dataset.redraft));
  $$('#igList [data-reprobe]').forEach(b => b.onclick = () => {
    b.disabled = true; b.textContent = '探测中…';
    loadIntegrations(true);      // 整批重探（起子进程读版本号），完成后这一条会自动变成"已探到"
  });
  $$('#igList [data-apply]').forEach(b => b.onclick = () => igApply(b.dataset.apply, b));
  $$('#igList [data-updrun]').forEach(b => b.onclick = () => igRunUpdate(b.dataset.updrun));
}

/** 开合一张卡：这一页任何一次重渲染都会重建整棵列表，所以开合状态只认 igOpenCards 这一份。 */
function igToggleCard(id) {
  igOpenCards.has(id) ? igOpenCards.delete(id) : igOpenCards.add(id);
  renderIntegrations();
}

/** 顶部那句「N 家有新版」里的名字：滚到那张卡并当场摊开（它可能藏在「名单其余 N 条」那个折叠区里）。 */
function igJumpToCard(id) {
  // 不能用 offsetParent / 尺寸判断"看不看得见"：实测 Chrome 里收着的 <details> 只把整块压到
  // summary 那 39px，里面每张卡照样报 1407x44、offsetParent 还是 BODY。所以要直接问那个区开没开。
  const row0 = $(`#igList [data-row="${cssEsc(id)}"]`);
  const det = row0 && row0.closest('details.igmore');
  if (!row0 || (det && !det.open)) igMoreOpen = true;
  igOpenCards.add(id);
  renderIntegrations();
  const row = $(`#igList [data-row="${cssEsc(id)}"]`);
  if (row) row.scrollIntoView({ behavior: 'smooth', block: 'start' });
}
// 只认集成页这两块。属性名不能沿用 data-jump：那个是「跳到某条任务」的全局约定，
// bindApActions(document) 会把页面上每一个 data-jump 都绑成 gotoTask，名字链接点下去
// 会连带跳去一条根本不存在的任务。
['#igState', '#igList'].forEach(sel => {
  const root = document.querySelector(sel);
  if (!root) return;
  root.addEventListener('click', (e) => {
    const a = e.target.closest('[data-igjump]');
    if (a) igJumpToCard(a.dataset.igjump);
  });
});

/** 草稿的覆盖值：先读输入框里的当前值，输入框已经不在（整页重渲染过）就用记下来的那份。 */
function igOverrides(id) {
  const cmd = $(`#igList .ig-cmd[data-id="${cssEsc(id)}"]`);
  const args = $(`#igList .ig-args[data-id="${cssEsc(id)}"]`);
  const ov = igOv[id] || {};
  const c = (cmd ? cmd.value : ov.cmd || '').trim();
  const a = (args ? args.value : ov.args || '').trim();
  igOv[id] = { cmd: c, args: a };
  const body = { id };
  if (c) body.command = c;
  if (a) body.args = a.split(/\s+/);
  return body;
}

async function igMakeDraft(id) {
  const pre = $(`#igList [data-pre="${cssEsc(id)}"]`);
  if (pre) pre.textContent = '生成中…';
  let r;
  try { r = await jpost('/api/integrations/draft', igOverrides(id)); }
  catch (e) { if (pre) pre.textContent = '生成失败：' + e.message; return; }
  if (r.error) { if (pre) pre.textContent = '生成失败：' + r.error; return; }
  igDrafts[id] = r.yaml;
  const now = $(`#igList [data-pre="${cssEsc(id)}"]`);
  if (now) now.textContent = r.yaml;
}

async function igApply(id, btn) {
  if (!await ahConfirm('要把这一条写进 config/agents.yaml 并热加载注册表吗？\n原文件会先备份到 runtime/data/integrations/，解析失败会自动退回原文。')) return;
  const stat = $(`#igList [data-apstat="${cssEsc(id)}"]`);
  btn.disabled = true;
  if (stat) { stat.textContent = '写入中…'; stat.className = 'sttxt off'; }
  let r;
  try { r = await jpost('/api/integrations/apply', igOverrides(id)); }
  catch (e) { r = { error: e.message }; }
  btn.disabled = false;
  if (r.error) {
    if (stat) { stat.textContent = '没写成：' + r.error; stat.className = 'sttxt err'; }
    return;
  }
  if (stat) { stat.textContent = `已写入并热加载：注册表现有 ${r.agentCount} 家（备份 ${r.backup}）`; stat.className = 'sttxt ok'; }
  igOpenDraft.delete(id); delete igDrafts[id];
  await refreshHeader();
  await loadIntegrations(false);
}

function cssEsc(s) { return String(s).replace(/["\\]/g, '\\$&'); }

/* ================= 模型下拉（选执行 Agent 时点名它自带的模型） =================
 * v0.9.3 起后端改成「磁盘缓存 + 后台单线程预取」：这个请求永远立刻回，不再在界面里干等握手。
 * 所以这一栏不再靠读 reason 里的中文猜"是不是还在探测"，只认后端给的三个结构化字段：
 *   at         这份名单是哪一刻读到的（0＝从没读到过）
 *   stale      按 models.cache-ttl-seconds 已经过期（过期照样给你旧名单，同时后台在重读）
 *   refreshing 这一家此刻正排在预取队列里读
 * 界面上「名单读于 X 分钟前」恒显，加一个「立即重读」按钮——用户想拿最新名单点一下就，
 * 不用切走再切回来碰运气。 */
const mdToken = {};                       // 每个 select 一个自增令牌，防连点时旧响应覆盖新名单
const mdRetry = {};                       // 这家从没读到过名单时的自动重读次数（每 3 秒一次，上限 20 次＝60 秒）

/** 相对时间：名单读于多久以前。给"这个下拉是不是新鲜的"一个能读的数，而不是猜。 */
function ago(ts) {
  if (!ts) return '从没读到过';
  const s = Math.max(0, Math.round((Date.now() - Number(ts)) / 1000));
  if (s < 60) return s + ' 秒前';
  if (s < 3600) return Math.round(s / 60) + ' 分钟前';
  if (s < 86400) return (s / 3600).toFixed(1).replace(/\.0$/, '') + ' 小时前';
  return Math.round(s / 86400) + ' 天前';
}

/** 说明行：正文由后端给（它才知道名单从哪来的），这里只负责挂上「立即重读」这颗按钮。
 *  两件事分开做，因为会话那一栏不想让这段长说明占屏（那一块要一眼看全，不留滚动条）：
 *   - 正文落在哪儿：宿主自己标 data-prose="hover"（再配 data-prose-on="#选择器" 指定挂到哪个控件的悬停上），
 *     就不往屏上印，只把整段挂到那个控件的 title 上；不标＝照原样印在宿主里（首页那一栏）。
 *     状态没被收走：下拉自己的选项字就写着「正在读…／该通道不能换模型／名单没读到」，恒显。
 *   - 按钮落在哪儿：谁标了 data-mdbtn="<这个说明行的 id>"，按钮就挂进谁那一排（和改名、删除会话同一排）。
 *     只动这一颗按钮（按 data-mdreload 认，先摘旧的再挂新的），绝不 textContent 清空宿主——
 *     那一排里还有别人的按钮，清了就把它们一起清了。 */
function modelHintWrite(hint, text) {
  if (!hint) return;
  if (hint.dataset.prose !== 'hover') { hint.textContent = text; return; }
  tipWrite(hint.dataset.proseOn ? $(hint.dataset.proseOn) : null, text);
  hint.textContent = '';
  hint.hidden = true;
}
/** 挂到别人悬停上的一段话：那个控件自己本来在说的话留着（第一次挂之前抄进 data-tip-base），
 *  两句并排——直接改 title 会把界面原来就写在那儿的话顶掉。text 空＝只把追加的那半收回去。 */
function tipWrite(el, text) {
  if (!el) return;
  if (el.dataset.tipBase == null) el.dataset.tipBase = el.title || '';
  const base = el.dataset.tipBase;
  el.title = text ? (base ? base + '\n' + text : text) : base;
}
const plainOf = (html) => {
  const d = document.createElement('div');
  d.innerHTML = html;
  return (d.textContent || '').replace(/\s+/g, ' ').trim();
};
/** 一块说明分两半：长文字（prose）与屏上必须留下的状态（state）。
 *  宿主标了 data-prose="hover" 时，长文字不往屏上印、挂到 data-prose-on 指的那个控件的悬停上，
 *  屏上只剩状态那一小句（没状态可说就整块藏掉）；没标＝照原样整段印在屏上（首页／工作台那一套不动）。 */
function proseSplit(host, prose, state) {
  if (!host) return;
  const st = state || '';
  if (host.dataset.prose !== 'hover') {
    host.innerHTML = prose + st;
    host.hidden = !(prose || st);
    return;
  }
  tipWrite(host.dataset.proseOn ? $(host.dataset.proseOn) : null, plainOf(prose));
  host.innerHTML = st;
  host.hidden = !st;
}
function modelHintBtnHost(hint) {
  return (hint.id && document.querySelector(`[data-mdbtn="${CSS.escape(hint.id)}"]`)) || hint;
}
function setModelHint(hint, text, selId, agentId, keep, hintId) {
  if (!hint) return;
  modelHintWrite(hint, text);
  const box = modelHintBtnHost(hint);
  const prev = box.querySelector('[data-mdreload]');
  if (prev) prev.remove();
  if (!agentId) return;
  const b = document.createElement('button');
  b.className = 'ghost mini';
  b.dataset.mdreload = '1';
  b.textContent = '立即重读';
  b.title = '丢掉 ' + agentId + ' 这份缓存，现在重新向它读一次名单：ACP 握手一次或起一次探测进程，'
    + '约 5~25 秒。读的过程在后台跑，这几秒里下拉还是能用旧名单下发任务。';
  b.onclick = () => { b.disabled = true; b.textContent = '重读中…';
    // 当场取下拉里正挑着的那个值传进去，别用挂按钮那一刻的 keep——否则用户点「立即重读」会把自己选的模型冲掉
    fillModelSelect(selId, agentId, $(selId) ? $(selId).value : keep, hintId, true, true); };
  box.insertBefore(b, box.firstChild);
}

async function fillModelSelect(selId, agentId, keep, hintId, force, hardRefresh) {
  const sel = $(selId);
  if (!sel) return;
  const hint = hintId ? $(hintId) : null;
  // 顶栏每 10 秒重画一次这一栏。名单读取现在永远立刻回（磁盘缓存 + 后台预取），所以自动重画也值得再问一次：
  // 完全不问的话，后台换了新名单就再也进不来，用户只能切走再切回来（以前那一次请求要几秒，才只能跳过）。
  // 两条护栏：① 用户正开着这个下拉在挑，绝不重排选项（那会把弹层打断）；② 同一家最多每 60 秒问一次。
  if (!force) {
    if (document.activeElement === sel) return;
    if (sel.dataset.agent === (agentId || '')
        && Date.now() - Number(sel.dataset.fetchedAt || 0) < 60_000) { keep = sel.value || keep; return; }
  }
  const tok = (mdToken[selId] = (mdToken[selId] || 0) + 1);
  if (!agentId) {
    sel.innerHTML = '<option value="">（由路由与通道默认决定）</option>';
    sel.disabled = true;
    sel.dataset.agent = '';
    // 走 setModelHint 而不是直接写正文：这一家没了，挂在按钮排里的那颗「立即重读」也要跟着摘掉
    if (hint) setModelHint(hint, '没有指定执行 Agent：模型由路由选中的那一家的默认配置决定。想点名模型就先选定一家通道。',
      selId, '', keep, hintId);
    return;
  }
  let c = null;
  // 换了一家就先把下拉占住：这期间还挂着上一家的名单，用户看着像"这一家也有这些模型"，
  // 点下去用的却是对不上号的模型名——那是最难查的偏差。
  if (sel.dataset.agent !== agentId) {
    sel.innerHTML = `<option value="">（正在读 ${esc(agentId)} 的模型名单…）</option>`;
    sel.disabled = true;
    if (hint) setModelHint(hint, `正在后台向 ${agentId} 读模型名单（ACP 要握手一次、CLI 要起一次探测进程，约 5~25 秒）。`
      + '读回来这一栏会自动填上，不用手动重选。', selId, agentId, keep, hintId);
  }
  try {
    c = await jget('/api/agents/' + encodeURIComponent(agentId) + '/models' + (hardRefresh ? '?refresh=true' : ''));
  } catch (e) {
    if (tok !== mdToken[selId]) return;
    sel.innerHTML = '<option value="">（名单没读到）</option>';
    sel.disabled = true;
    if (hint) setModelHint(hint, '模型名单读取失败：' + e.message + ' 留空下发＝用这家通道自己的默认模型。',
      selId, agentId, keep, hintId);
    if ((mdRetry[selId] = (mdRetry[selId] || 0) + 1) <= 20) setTimeout(() => fillModelSelect(selId, agentId, keep, hintId, true), 3000);
    return;
  }
  if (tok !== mdToken[selId]) return;     // 期间又换过一次 Agent，这份名单作废
  sel.dataset.fetchedAt = String(Date.now());
  const neverRead = c.source === 'none' || !c.at;
  // 只有"这一家从没读到过名单"才需要等：这时下拉是空的，读回来要自己填上。
  // 有过名单（哪怕已经过期）就直接用旧的下发，后台重读，不拦用户。
  sel.dataset.agent = agentId;
  if (!c.selectable) {
    sel.innerHTML = '<option value="">（该通道不能换模型）</option>';
    sel.disabled = true;
    if (hint) setModelHint(hint, '为什么不能选：' + (c.reason || '这家通道没有提供按任务换模型的参数。'),
      selId, agentId, keep, hintId);
    return;
  }
  const list = c.models || [];
  if (neverRead && !list.length) {
    sel.innerHTML = `<option value="">（${esc(agentId)} 的名单还在后台读…）</option>`;
    sel.disabled = true;
    if (hint) setModelHint(hint, (c.reason || '第一次向这家通道读名单，约 5~25 秒。')
      + ' 这期间留空下发＝用这家自己的默认模型，任务照样能跑。', selId, agentId, keep, hintId);
    mdRetry[selId] = (mdRetry[selId] || 0) + 1;
    if (mdRetry[selId] <= 20) setTimeout(() => fillModelSelect(selId, agentId, keep, hintId, true), 3000);
    return;
  }
  const defLabel = c.defaultModel ? '默认：' + c.defaultModel : '通道/网关自己的默认';
  // usable=false 的那些（你在 Qoder 桌面版里配、但没登记到 customModels 放行的自定义模型）照原样列出来，但灰掉不可点：
  // 这一家 CLI 实测不认这个名字，点下去只会让任务失败。灰字的原因挂在悬停上。
  // 价格只在这一家自己报了费率时才有（实测 ACP 握手回包的 description="x0.29 credits"）；
  // 没带数字＝它没上报，不等于免费——这句恒显写在下面的说明里，不只挂悬停。
  const priced = list.filter(m => m.price).length;
  // 第七十一批：网关类通道的名单带 group（"default"=8317，其余=模型平台 id），按 optgroup 分组渲染；
  // 没带 group（CLI/ACP 与视觉补充的老口径名单）保持平铺，一字不变。
  const opt = m => `<option value="${esc(m.id)}"${m.usable === false ? ' disabled' : ''} title="${esc(m.note || '')}">`
      + `${m.usable === false ? '· ' : ''}${esc(m.label || m.id)}`
      + (m.price ? ' · ' + esc(m.price) : '')
      + `${m.costTier ? ' · ' + esc(m.costTier) : ''}</option>`;
  const groups = c.groups || [];
  let body;
  if (groups.length && list.some(m => m.group)) {
    const gname = {};
    groups.forEach(g => { gname[g.id] = g.name; });
    body = groups.map(g => `<optgroup label="${esc(gname[g.id] || g.id)}">`
      + list.filter(m => m.group === g.id).map(opt).join('') + '</optgroup>').join('');
    const loose = list.filter(m => !m.group);
    if (loose.length) body = loose.map(opt).join('') + body;   // 兜底：有组但个别项没标组
  } else {
    body = list.map(opt).join('');
  }
  sel.innerHTML = `<option value="">（${esc(defLabel)}）</option>` + body;
  sel.disabled = false;
  sel.value = keep && list.some(m => m.id === keep) ? keep : '';
  const src = c.source === 'probe' ? `向 ${agentId} 现场读到的名单（${list.length} 个）`
    : c.source === 'acp' ? `和 ${agentId} 做过一次 ACP 握手读到的名单（${list.length} 个）`
    : c.source === 'gateway' ? `来自网关的组与免费模型表（${list.length} 项）`
    : c.source === 'providers' ? `8317 网关与各模型平台合起来的名单（${list.length} 项，按平台分组）；选「模型@平台」下发时请求直接打向那个平台，不依赖 8317`
    : c.source === 'none' ? `这份还没读回来（${list.length} 项是配置里的兜底名单）`
    : `来自 config/agents.yaml 的 models 名单（${list.length} 项）`;
  const priceNote = !list.length ? ''
    : priced > 0 ? `其中 ${priced}/${list.length} 项带费率，数字是这个通道自己回包里的原话（本平台不换算、不给没报的那几项编数）。`
    : `这一家 ${list.length} 项一个费率都没报，所以下拉里没有价格数字——没数字＝未上报，不代表免费。`;
  // 后端那句 reason 自己就以「名单读于 X。」开头（ModelCatalog 拼的），这里已经统一印过一次时间，
  // 再拼上去就是同一句话读两遍——只把后端那份重复的开头去掉，后面的原因一个字不动。
  const stamp = c.at ? ' · 名单读于 ' + ago(c.at) : '';
  const why = c.at ? (c.reason || '').replace(/^名单读于 [^。]*。/, '') : (c.reason || '');
  setModelHint(hint, src + stamp + '。' + priceNote + why
    + ' 留空＝用默认，不改任何行为。'
    + (c.refreshing ? '（这一刻后台正在重读这一家，读回来这里自己变——不用点按钮。）' : '')
    + (c.stale && !c.refreshing ? '（这份按缓存时间已经算旧了，下一次有人打开这一栏会顺带触发重读。）' : ''),
    selId, agentId, keep, hintId);
  mdRetry[selId] = 0;
}

/* ================= 赛马名单（多选） =================
   同一套控件有两个地方要用：首页工作台（只影响这一次下发）和会话顶栏（记在会话上，后续每一问都按它走）。
   两边的口径必须一模一样——尤其「赛马 + 允许改文件」会不会被后端硬拦这一条——所以不复制两份代码，
   把差异收进一个 pack（控件选择器 + 目录从哪来 + 选中名单挂哪），渲染函数只吃 pack。 */
const PACK_WS = {
  where: '这次下发',
  cb: '#fanout', box: '#fanoutBox', list: '#fanoutList', stat: '#fanStat', def: '#fanDef',
  write: '#allowWrite', budget: '#budgetZero', agent: '#agent',
  chain: '#chain', checkBox: '#chainBox', rev: '#chainRev', who: '#chainWho', chars: '#chainChars',
  plan: '#plan', planBox: '#planBox', planner: '#planPlanner', planChars: '#planChars', pmodel: '#planModel',
  dir: () => currentDir(),
  sel: null,
};
const PACK_SESS = {
  where: '这条会话',
  cb: '#sFanout', box: '#sFanoutBox', list: '#sFanoutList', stat: '#sFanStat', def: '#sFanDef',
  write: '#sWrite', budget: '#sBudget', agent: '#sAgent',
  chain: '#sChain', checkBox: '#sChainBox', rev: '#sChainRev', who: '#sChainWho', chars: '#sChainChars',
  plan: '#sPlan', planBox: '#sPlanBox', planner: '#sPlanPlanner', planChars: '#sPlanChars',
  pmodel: '#sPlanModel', dev: '#sPlanDev', dmodel: '#sPlanDevModel',
  dir: () => (sessDetail && sessDetail.workspace) || '',
  sel: null,
};
const PACKS = [PACK_WS, PACK_SESS];
function eligibleAgents() { return agents.filter(a => a.fanoutEligible); }
function defaultFan() {
  const el = eligibleAgents().map(a => a.id);
  const d = (cfg.fanoutDefaults || []).filter(id => el.includes(id));
  return d.length >= 2 ? d : el.slice(0, Math.min(2, el.length));
}
/** 会话那一套改完就落库（档存在会话上）；工作台那一套只在下发时带上，不写任何东西。 */
function fanPersist(pack) {
  if (pack !== PACK_SESS || !selSession) return;
  patchSession({ fanoutAgents: pack.sel ? [...pack.sel] : [] });
}
function renderFanout(pack) {
  const box = $(pack.box), cb = $(pack.cb), list = $(pack.list);
  if (!box || !cb || !list) return;
  box.hidden = !cb.checked;
  if (!box.hidden) {
    if (!pack.sel || !pack.sel.size) pack.sel = new Set(defaultFan());
    // 全部通道都列出来：能参赛的给勾选框，不能的原样显示后端给出的原因（口径与 Router 完全一致）
    list.innerHTML = agents.map(a => {
      // 名字、药丸、"为什么不能参赛"、能力说明分成上下几块（.fanmain 是一列），不塞在同一条 flex 行里。
      // 塞一行会出什么事：这一列只有 210~240px，而中文的 min-content 是一个字——放不下时 flex 把整块
      // 名字抽成竖排，实测「平台执行器(网关出方案+本地落盘)」被压到 22px 宽、排了 14 行，满屏字叠字。
      const tip = a.agentLoop ? '平台跑工具（读写/命令在平台手里）'
        : a.writer ? '平台代写文件' : (a.fileAccess ? '自己读写文件' : '纯对话');
      if (!a.fanoutEligible) {
        return `<label class="chk off fanitem" title="${esc(a.name)}：${esc(a.fanoutBlock || '不能参赛')}">
            <input type="checkbox" disabled>
            <span class="fanmain">
              <span class="fanname">${esc(a.name)}</span>
              <span class="fanmeta"><span class="pill ${esc(a.costTier)}">${esc(a.costTier)}</span></span>
              <span class="fanwhy">${esc(a.fanoutBlock || '不可用')}</span>
              <span class="muted small">${esc(tip)}</span></span></label>`;
      }
      return `<label class="chk fanitem" title="${esc(a.name)}：${esc(a.costTier)} 档，${esc(tip)}。选中＝${pack.where}的指令也发它一份（各家并行；勾了「允许改文件」且工作区是 git 仓库时，各家各用一棵独立工作树，互不覆盖）。">
          <input type="checkbox" data-fan="${esc(a.id)}" ${pack.sel.has(a.id) ? 'checked' : ''}>
          <span class="fanmain">
            <span class="fanname">${esc(a.name)}</span>
            <span class="fanmeta"><span class="pill ${esc(a.costTier)}">${esc(a.costTier)}</span>`
            + `${a.agentLoop ? '<span class="pill">平台代办</span>' : a.writer ? '<span class="pill">平台落盘</span>' : ''}</span></span></label>`;
    }).join('');
    $$(pack.list + ' [data-fan]').forEach(b => b.onchange = () => {
      b.checked ? pack.sel.add(b.dataset.fan) : pack.sel.delete(b.dataset.fan);
      renderFanoutStat(pack);
      fanPersist(pack);
    });
    renderFanoutStat(pack);
  }
}
function renderFanoutStat(pack) {
  const stat = $(pack.stat);
  if (!stat) return;
  const n = pack.sel ? pack.sel.size : 0;
  const picked = agents.filter(a => pack.sel && pack.sel.has(a.id));
  const names = picked.map(a => a.name).join(' vs ');
  stat.innerHTML = n < 2
    ? `<span class="sttxt err">${pack.where}赛马至少勾 2 家</span>（现在 ${n} 家）`
    : `<span class="sttxt ok">${n} 家并行：${esc(names)}</span> · 成本/额度按家数累加 · 耗时按最慢一家 · 超过 ${cfg.maxRunning} 个的排队`;
  const bz = $(pack.budget);
  if (n >= 2 && bz && bz.checked) {
    // 路由会硬过滤非 free 档：勾了几家 ≠ 真跑几家。不写出来就成了"我明明勾了三家怎么只回来两份"
    const paid = picked.filter(a => a.costTier !== 'free').map(a => a.name);
    const left = n - paid.length;
    if (paid.length) stat.innerHTML += '<br><span class="sttxt ' + (left < 2 ? 'err' : 'warn') + '">'
      + '「只用免费通道」也勾着：' + esc(paid.join('、')) + ' 不是 free 档，会被路由直接滤掉，真跑 '
      + left + ' 家' + (left < 2 ? '（不足两家：这一问会报「参赛席被过滤空了」，取消免费通道或改勾别家）' : '') + '。</span>';
  }
  if (n >= 2 && $(pack.write) && $(pack.write).checked) {
    stat.innerHTML += '<br>' + fanWriteLine(pack.dir());
  }
}
/** 赛马＋「允许改文件」到底会不会被拦：口径与后端 isolateFor 一致（该隔离 且 能隔离）。 */
function fanWriteLine(dir) {
  const p = isoPossible(dir);
  if (p === true) {
    return `<span class="sttxt ok">已隔离：每家各用一棵独立 git 工作树（${esc(cfg.worktreeDir || 'runtime/data/worktrees')}），几家互不覆盖，你的目录一个字节都不动。</span>`
      + ' 改动以 diff 交付，这一轮的过程页可「一键采纳」落回本目录；工作树在任务结束时自动回收（成功/失败/取消都会收）。';
  }
  if (p === null) return '<span class="sttxt">正在体检该目录，稍等片刻就能看到「能不能开独立工作树」。</span>';
  // 到这里＝开不了工作树，把原因说死，再给可执行的放开办法
  if (!dir) return '<span class="sttxt err">没有绑定工作目录：要写文件的任务必须有目录（这条会话是「不绑定目录 · 纯对话」）。</span>';
  const s = dirStatOf(dir) || {};
  const why = cfg.worktreeMode === 'never' ? 'worktree.mode=never（配置为不隔离）'
    : (!s.exists ? '目录不存在或不可读'
      : (typeof s.worktreeBlock === 'string' ? s.worktreeBlock : '目录不是 git 仓库，开不了工作树'));
  if (cfg.fanoutAllowWrite) {
    return `<span class="sttxt warn">开不了独立工作树（${esc(why)}），但 fanout.allow-write=true：几家会直接并写 ${esc(dir)}，互相覆盖的风险由你承担。</span>`;
  }
  return `<span class="sttxt err">和「允许改文件」冲突：开不了独立工作树（${esc(why)}），几家并写同一目录会互相覆盖，后端会硬拦。</span>`
    + (cfg.worktreeMode === 'never'
      ? ' 放开办法：把 config/agenthub.yaml 的 worktree.mode 改回 fanout（推荐，让并发写各用一棵工作树），或把 fanout.allow-write 设为 true 后自担合并。'
      : ' 放开办法：① 这个目录先 <code>git init</code> 并提交一次（要有 HEAD 才开得了工作树）；② 取消「允许改文件」只比方案；③ 取消赛马只发一家；④ 改 config/agenthub.yaml 的 fanout.allow-write=true 后自担合并。');
}

/* ================= 串联（开发 → 审查） =================
   界面口径只有两条：① 不勾也能看见「审查段会交给谁」；② 点名了就用点名的，
   真正用没用上被点名那家，由后端在时间线里说清（不存在/停用会退回并留痕）。 */
function chainReviewerLabel(pack) {
  const sel = $(pack.rev);
  const named = sel ? sel.value || '' : '';
  const id = named || cfg.chainReviewer;
  const from = named ? pack.where + '点名' : '配置 chain.reviewer';
  if (!id || id === 'gateway') {
    const g = agents.find(a => a.id === 'gateway');
    return { id: id || 'gateway', name: g ? g.name : '免费网关（gateway）', source: from };
  }
  const a = agents.find(x => x.id === id);
  if (!a) return { id, name: id, source: from + '（注册表里没有这一家，实际会退回开发段那家）' };
  return { id, name: a.name, source: from + (a.enabled ? '' : '（该家已停用，实际会退回开发段那家）') };
}
function renderChain(pack) {
  const cb = $(pack.chain);
  if (!cb) return;
  const on = cb.checked;
  const box = $(pack.checkBox);
  if (box) box.hidden = !on;
  const sel = $(pack.rev);
  if (sel) {
    // 名单只留现在能用的；唯一例外是「这一栏当前就点着停用那家」——留这一行并选中，
    // 免得下拉显示成另一家（谁没停用、会不会被退回，由 chainReviewerLabel 那行文字说清）。
    const keep = sel.value;
    const keptOff = keep ? agents.find(a => a.id === keep && !a.enabled) : null;
    sel.innerHTML = `<option value="">（按配置：${esc(cfg.chainReviewer || 'gateway')}）</option>`
      + agents.filter(a => a.enabled).map(a => `<option value="${esc(a.id)}">${esc(a.name)}</option>`).join('')
      + (keptOff ? `<option value="${esc(keptOff.id)}" disabled>${esc(keptOff.name)}（已停用 · 到「Agents」页点启用）</option>` : '');
    sel.value = keptOff ? keptOff.id : (keep && [...sel.options].some(o => o.value === keep) ? keep : '');
  }
  const who = $(pack.who);
  if (who) {
    const r = chainReviewerLabel(pack);
    const devSel = $(pack.agent);
    const dev = devSel ? devSel.value : '';
    const sameAsDev = dev && r.id === dev;
    const fanCb = $(pack.cb);
    // 长文字（勾没勾、审查段用哪家、只读口径、简报预算）与「非说不可的警告」分成两半：
    // 会话那一栏标了 data-prose=hover，前半进悬停，屏上只留后半——勾没勾本来就在上面那颗勾上。
    const prose = `<b>串联（${pack.where}）</b> ${on ? '<span class="sttxt ok">已勾选</span>' : '<span class="sttxt">未勾选</span>'}`
      + ` · 审查段：<b>${esc(r.name)}</b>（${esc(r.source)}）· 只读复核，不改文件`
      // 审查段与执行是同一家这件事（用户点单「这个文字说明不要」）：不再单独占一行警告，
      // 并进这份悬停说明里——想看交叉复核该改哪儿，仍能查到，屏上不多这一行。
      + (sameAsDev ? ' · 与执行 Agent 是同一家（自己审自己），想要交叉复核就把执行 Agent 或审查段换成别家' : '')
      + ` · 简报预算 ${cfg.chainReviewChars} 字符/段（超出会在简报里写明截掉多少）`;
    const state =
        (on && fanCb && fanCb.checked
        ? '<div class="sttxt err">与「多 Agent 赛马对比」互斥：两个都勾时下面会拦，先取消一个。</div>' : '')
      + (on && $(pack.write) && $(pack.write).checked
        ? '<div class="sttxt">写权限：开发段照旧按「允许改文件」执行；审查段固定只读，不会跟着放开写。</div>' : '');
    proseSplit(who, prose, state);
  }
  const chars = $(pack.chars);
  if (chars) chars.textContent = cfg.chainReviewChars;
  // 「方案 → 实现」那一格跟着一起铺（各处都是成对重画，这里顺带铺省得每个调用点都补一行）
  if ($(pack.plan)) renderPlan(pack);
}
/** 两个 pack 一起重画的地方（换了 Agent 名单、改了目录体检、打开会话…）。 */
function renderOrchestPacks() { PACKS.forEach(p => { renderFanout(p); renderChain(p); renderPlan(p); }); }

/* ================= 方案 → 实现（第九十七批） =================
   一家只读出方案，另一家照方案实现。方案段交给谁：留「自动」＝后端按能力评估挑设计分最高、
   且不与开发段同一家；下拉按设计分从高到低排（分数来自 /api/agents 的 caps，没评估的沉底）。
   与赛马互斥；与「开发完自动审查」可以同时勾＝方案 → 开发 → 审查三段。 */
function renderPlan(pack) {
  const cb = $(pack.plan);
  if (!cb) return;
  const box = $(pack.planBox);
  if (box) box.hidden = !cb.checked;
  const sel = $(pack.planner);
  const pc = $(pack.planChars);
  if (pc) pc.textContent = cfg.chainPlanChars || 12000;
  if (!sel) return;
  // 会话这扇窗：以 sessDetail 为准（冷打开会话时 agents 名单还没回来，下拉只有「自动」一项，
  // 此时 sel.value 是被夹成 'auto' 的，不能拿它当用户的选择；等名单补回来要还原会话本来的点名）
  const sessMode = pack === PACK_SESS && sessDetail;
  const keep = sessMode ? (sessDetail.planner || 'auto') : sel.value;
  const keptOff = keep && keep !== 'auto' ? agents.find(a => a.id === keep && !a.enabled) : null;
  const ds = a => (a.caps && a.caps.design != null) ? a.caps.design : -1;
  const sorted = agents.filter(a => a.enabled).sort((a, b) => ds(b) - ds(a));
  sel.innerHTML = '<option value="auto">（自动：挑设计分最高、且不与开发段同一家的）</option>'
    + sorted.map(a => `<option value="${esc(a.id)}">${esc(a.name)}${ds(a) >= 0 ? ' · 设计 ' + a.caps.design : ' · 未评估'}</option>`).join('')
    + (keptOff ? `<option value="${esc(keptOff.id)}" disabled>${esc(keptOff.name)}（已停用 · 到「Agents」页点启用）</option>` : '');
  sel.value = keptOff ? keptOff.id
    : (keep && [...sel.options].some(o => o.value === keep) ? keep : 'auto');
  // 方案段模型：按方案段那家读名单（「自动」没有固定一家 → 灰掉，写明用那家自己的默认模型）
  const pm = $(pack.pmodel);
  if (pm) {
    const pid = sel.value && sel.value !== 'auto' ? sel.value : '';
    const want = pack === PACK_SESS && sessDetail ? (sessDetail.plannerModel || '') : (pm.value || '');
    if (!pid) {
      pm.innerHTML = '<option value="">（自动：方案段那家自己的默认模型）</option>';
      pm.disabled = true; delete pm.dataset.agent; delete pm.dataset.fetchedAt;
    } else {
      fillModelSelect(pack.pmodel, pid, want, null, false).then(() => {
        if ([...pm.options].some(o => o.value === want)) pm.value = want;
      }).catch(() => {});
    }
  }
  // 会话这扇窗里同时能点实现段（执行）的通道与模型——与顶栏 #sAgent / #sModel 是同一份设置，互相跟着走
  const dev = pack.dev ? $(pack.dev) : null;
  if (dev) {
    const curA = sessMode ? (sessDetail.agentId || '') : (($(pack.agent) && $(pack.agent).value) || '');
    agentOptions(dev, curA);
    dev.value = curA;
    const dm = $(pack.dmodel);
    if (dm) {
      const wantM = (sessDetail && sessDetail.model) || '';
      if (!curA) {
        dm.innerHTML = '<option value="">（先选实现段通道）</option>'; dm.disabled = true;
      } else {
        fillModelSelect(pack.dmodel, curA, wantM, null, false).then(() => {
          if ([...dm.options].some(o => o.value === wantM)) dm.value = wantM;
        }).catch(() => {});
      }
    }
  }
}
/** 赛马与两种串联互斥：勾一个就把另一个显式取消并说明，不靠后端报错让人猜。会话那一套要跟着落库。 */
function orchestExclusive(pack, which) {
  const self = $(pack[which]);
  if (!self || !self.checked) return;
  let hit = false;
  for (const k of (which === 'fan' ? ['chain', 'plan'] : ['fan'])) {
    const o = $(pack[k]);
    if (!o || !o.checked) continue;
    o.checked = false; hit = true;
    if (k === 'fan') pack.sel = null;   // 刚被取消的赛马名单不留着，重新勾时回到默认参赛席
  }
  if (!hit) return;
  if (pack === PACK_SESS && selSession) {
    patchSession(which === 'fan' ? { chain: false, plan: false, reviewer: null, planner: null, plannerModel: null } : { fanout: false, fanoutAgents: [] });
  }
}

/* 「允许改文件」+ 当前工作区，对选中的 Agent 到底意味着什么 */
function updateWriteHint() {
  const id = $('#agent').value;
  const a = agents.find(x => x.id === id);
  const on = $('#allowWrite').checked;
  const dir = currentDir();
  const dirPart = !dir
    ? '未选目录＝只做对话，任何写文件都会被拦住。'
    : (wsStatLine(dir) + isoLine(dir));
  let agentPart;
  if (!a) agentPart = '执行者由 routes.yaml 自动路由：只读/写档跟随被选中那一家的配置，默认只读。';
  else if (a.agentLoop) agentPart = on
    ? `平台 Agent：${a.name} 让模型自己决定读哪个文件、改哪里、跑什么命令，工具由 AgentHub 在所选工作目录内执行（路径过不了围栏的不执行；每条命令先过审批；不启动任何外部 CLI）。`
    : `平台 Agent（只读档）：${a.name} 只把列目录/读文件/搜索这三样工具交给模型，写文件与跑命令根本不提供给它，真发过来也会被拦住并写进时间线。`;
  else if (a.writer) agentPart = on
    ? `平台执行器：${a.name} 让模型出编辑块，校验通过后由 AgentHub 写入所选工作区（不依赖外部 CLI 登录）。`
    : `平台执行器（只读档）：${a.name} 仍会校验编辑块能不能落地，但一个字节都不写，只给方案。`;
  else if (!a.fileAccess) agentPart = `${a.name} 没有文件能力（纯对话通道），勾不勾「允许改文件」它都只能给文本。`;
  else if (on) agentPart = `已放开写：${a.name} 以写档参数执行（改完自动生成 diff 交付物；ACP 敏感操作仍走审批中心）。`;
  else agentPart = `只读档：${a.name} 被挂上禁写参数，ACP 的写文件请求会被直接拒绝；要落地改动就勾「允许改文件」。`;
  $('#dirHint').textContent = dirPart + ' ' + agentPart;
  if (dir) ensureDirStat(dir);
  renderBriefBar();
}

/* ================= 项目说明注入（W5）=================
   三条口径是硬要求：状态恒显（不勾不点也一直在）、每条能点名（三态）、来源可查（哪个文件、多少字符）。
   「这次会不会注入」由后端判，界面只把 /api/project-brief 的结论翻译成人话，不自己算第二套。 */
const briefProbe = new Map();
function briefWill() {
  const v = $('#briefMode') ? $('#briefMode').value : 'follow';
  if (v === 'on') return true;
  if (v === 'off') return false;
  return cfg.projectBrief ? !!cfg.projectBrief.enabled : null;   // null＝还没从服务取到过，不等于「关着」
}
/** 探测「这个目录里有就带」的清单：按目录缓存一次，取不到时返回 null 让文案如实说正在查。 */
function briefProbeOf(dir) {
  const key = dir || '';
  if (briefProbe.has(key)) return briefProbe.get(key);
  if (briefProbe.has('wait:' + key)) return null;
  briefProbe.set('wait:' + key, true);
  jget('/api/project-brief?workdir=' + encodeURIComponent(key) + '&enabled=true')
    .then(r => { briefProbe.delete('wait:' + key); briefProbe.set(key, r); renderBriefBar(); })
    .catch(e => {
      briefProbe.delete('wait:' + key);
      briefProbe.set(key, { state: 'probe-failed', reason: String(e), hits: [], files: [], maxChars: 0 });
      renderBriefBar();
    });
  return null;
}
function renderBriefBar() {
  const sel = $('#briefMode'), stat = $('#briefStat');
  if (!sel || !stat) return;
  const g = cfg.projectBrief;
  const files = (g && g.files) || [];
  const will = briefWill();
  const cur = sel.value || 'follow';
  // 默认档要把「跟的是哪个值」写进选项文字：只写「跟随配置」等于让用户猜配置是什么
  sel.innerHTML = [['follow', `跟随配置（现在全局＝${!g ? '未取到' : (g.enabled ? '开' : '关')}）`],
    ['on', '这一次注入'], ['off', '这一次不注入']]
    .map(([v, t]) => `<option value="${v}"${v === cur ? ' selected' : ''}>${esc(t)}</option>`).join('');

  const parts = [];
  if (!g) {
    parts.push('<span class="sttxt warn">项目说明：还没从服务取到配置</span>（这不是「关着」，刷新后会自动补上）');
  } else if (will === false) {
    parts.push('<span class="sttxt">项目说明：这次不注入</span>（'
      + (cur === 'off' ? '本条点名不注入，全局是<b>开</b>的' : '全局 <code>project-brief.enabled=false</code>') + '）');
  } else if (cur === 'on' && !g.enabled) {
    parts.push('<span class="sttxt ok">项目说明：这次注入</span>（本条点名，全局是<b>关</b>的）');
  } else {
    parts.push('<span class="sttxt ok">项目说明：这次注入</span>（全局开，本条跟随）');
  }

  const dir = currentDir();
  if (will === false) {
    // 关着也要把「本来会带什么」说清：不然下次改回开时没人知道这个目录里到底有没有文件
    const p = briefProbeOf(dir);
    if (dir && p && p.state === 'injected') {
      parts.push('· 目录里其实有：' + briefHitsText(p));
    } else if (dir && p) {
      parts.push('· ' + esc(p.reason || '这个目录没找到约定文件'));
    }
    parts.push('· 找的文件：' + esc(files.join(' / ') || '—') + ' · 预算 ' + (g ? g.maxChars : '?') + ' 字符（本轮共用）');
    stat.innerHTML = parts.join(' ');
    return;
  }
  if (!dir) {
    parts.push('· 没选工作区：没有地方去找项目说明（<b>这不代表注入被关着</b>，选了目录就会带）');
    parts.push('· 找的文件：' + esc(files.join(' / ') || '—') + ' · 预算 ' + (g ? g.maxChars : '?') + ' 字符（本轮共用）');
    stat.innerHTML = parts.join(' ');
    return;
  }
  const p = briefProbeOf(dir);
  if (!p) { parts.push('· 正在查这个目录的项目说明…'); stat.innerHTML = parts.join(' '); return; }
  if (p.state === 'injected') {
    parts.push('· <b>' + esc(p.workdir || dir) + '</b>：' + briefHitsText(p));
    const cut = (p.hits || []).filter(h => h.truncated);
    if (cut.length) {
      parts.push('<br><span class="sttxt warn">有截断：</span>'
        + esc(cut.map(h => `${h.name} 原文 ${h.chars} 字符，预算只带得下 ${h.injected}，后面 ${h.chars - h.injected} 字符没带`).join('；'))
        + '——这句也会原样写进发出去的文字里，模型不会把半份约定当全份。');
    }
  } else if (p.state === 'missing-dir') {
    parts.push('· <span class="sttxt err">工作目录读不到</span>（' + esc(p.reason || '') + '）');
  } else if (p.state === 'probe-failed') {
    parts.push('· <span class="sttxt err">探测失败</span>（' + esc(p.reason || '') + '）');
  } else {
    parts.push('· 这个目录里没有项目说明（' + esc(files.join(' / ') || '—') + '）'
      + '<b>：注意这不是被关了，是目录里确实没有</b>');
    const seen = (p.hits || []).filter(h => h.chars !== undefined);
    if (seen.length) parts.push('· 读到了但都没带：' + briefHitsText(p));
  }
  parts.push('· 共带 ' + (p.injectedChars || 0) + ' 字符 · 预算 ' + (g ? g.maxChars : '?') + ' 字符（本轮共用）');
  stat.innerHTML = parts.join(' ');
}
/** 来源可查：文件名 + 实际带入字符数 +（截断）标记，任务详情与这条恒显行共用。 */
function briefHitsText(p) {
  return esc((p.hits || []).map(h => h.injected > 0
    ? `${h.name} ${h.injected} 字符${h.truncated ? '（截断，原文 ' + h.chars + '）' : '（全文）'}`
    : `${h.name} 未注入`).join(' · ') || '无');
}
/** 任务详情里的「项目说明」那一行：读那条 project_brief 事件，不重新算一遍口径。
 *  赛马子任务与串联段的留痕记在父任务上（判定只算一次），这里必须说清去哪儿看，
 *  不能对新任务说「这条是加这个功能之前跑的」。 */
function briefEvLine(ev, t) {
  if (!ev) {
    if (t && t.parentId) {
      const why = t.stage === 'review'
        ? '审查段<b>刻意不带</b>项目说明（它复核的是开发段产出与那份 diff，不是目录规矩）'
        : '这一段/这一家用的是父任务判定后拼好的<b>同一份</b>文字';
      return '<span class="sttxt warn">本条不单独记留痕</span>'
        + '<span class="muted small">（' + why + '；判定与来源记在父任务那条「项目说明」上 · '
        + '<a class="tlink" href="#/task/' + esc(t.parentId) + '">' + esc(t.parentId) + '</a>）</span>';
    }
    return '<span class="sttxt warn">没有注入留痕</span>'
      + '<span class="muted small">（这条任务是加这个功能之前跑的，或还没开工。新任务开工时一定会记一条）</span>';
  }
  let j = null; try { j = JSON.parse(ev.data || ''); } catch {}
  const head = (ev.text || '').split('·')[0].trim();
  const ok = j && j.state === 'injected';
  const files = (j && j.files) || [];
  return `<span class="sttxt ${ok ? 'ok' : 'warn'}">${esc(head)}</span>`
    + (files.length ? '<br>' + files.map(f => '· ' + esc(f.name)
        + (f.chars < 0 ? ' 读取失败，没带'
          : f.injected === 0 ? ' 没带（' + esc(String(f.note || '')).slice(0, 120) + '）'
          : ` 带 ${f.injected} 字符／原文 ${f.chars}${f.truncated ? '（截断）' : '（全文）'}`)
        + ' <span class="muted small">' + esc(String(f.path || '')) + '</span>').join('<br>') : '')
    + (j ? `<br><span class="muted small">预算 ${j.budget} 字符（本轮共用） · 全局${j.enabled ? '开' : '关'}`
        + ` · 本次共带 ${j.injectedChars} 字符</span>` : '');
}

/* 目录体检缓存：能不能开独立工作树，只认后端给的 worktreeBlock，前端不自己重算口径。
   登记过的工作区在「重新体检」时已带上；临时浏览来的目录由这里补查一次。 */
const isoStat = new Map();
function dirStatOf(path) {
  return isoStat.get(path)
    || workspaces.find(x => x.path === path && (x.exists !== undefined || x.worktreeBlock !== undefined))
    || null;
}
async function ensureDirStat(path) {
  if (!path || dirStatOf(path)) return;
  if (isoStat.has(path)) return;
  isoStat.set(path, { checking: true });
  let s;
  try { s = await jget('/api/fs/stat?path=' + encodeURIComponent(path)); }
  catch (e) { s = { exists: false, error: String(e) }; }
  isoStat.set(path, s);
  updateWriteHint();
  PACKS.forEach(p => { if ($(p.cb) && $(p.cb).checked) renderFanoutStat(p); });
}
/** 这次并发写能不能隔离：true＝能开工作树；false＝明确开不了；null＝目录还没体检，交给后端判。 */
function isoPossible(dir) {
  if (!dir || cfg.worktreeMode === 'never') return false;
  const s = dirStatOf(dir);
  if (!s || s.checking || !('worktreeBlock' in s)) return null;
  return s.worktreeBlock == null;
}
/** 一句话说明这次并发写会怎么处置：恒显，别等下发了才发现被拦。 */
function isoLine(path) {
  const s = dirStatOf(path);
  if (!s || s.checking) return ' 并发写隔离：目录体检中…';
  if (!s.exists) return '';
  if (!('worktreeBlock' in s)) return ' 并发写隔离：状态未知（重新体检该工作区可刷新）。';
  return s.worktreeBlock == null
    ? ' 并发写隔离：这个目录可开独立 git 工作树，多家并写互不覆盖。'
    : ' 并发写隔离：这个目录开不了工作树（' + s.worktreeBlock + '）。';
}

/* ================= 工作区 ================= */
/* 一个目录的版本管理口径，界面上只说这一套话术：
   「非 git 仓库，不会生成 diff 交付物」那句已经不对了——容器目录里装着子仓库、工作目录自己在仓库里面、
   以及完全没进版本管理但由平台动手写文件（留了写前底本）这三种，都能出对比。 */
function vcsPhrase(s) {
  if (!s) return '版本管理状态未知（重新体检可刷新）';
  const repos = s.repos || [];
  if (!repos.length) {
    return (s.notes && s.notes.length ? '这里没找到可用的仓库（' + s.notes.join('；') + '）· '
      : '没有版本管理（这个目录不是 git/svn 仓库，里面也没有仓库）· ')
      + 'Agent 写过的文件会留一份改动前的底本，对比跟本轮改动前比';
  }
  const nm = repos.map(r => (r.above ? '上层仓库' : r.rel === '.' ? '本目录' : r.rel)
    + '（' + (r.label || r.kind) + (r.branch ? ' · 分支 ' + r.branch : '') + '）');
  return (repos.length > 1 ? repos.length + ' 个仓库：' : '仓库：') + nm.join('、')
    + ' · ' + (s.dirty ? '有 ' + s.changedCount + ' 处未提交变更（Agent 改动会和它们混在一起，建议先提交）' : '工作区干净')
    + ' · 对比跟各自已提交版本（git HEAD / svn BASE）';
}
function wsStatLine(path) {
  const w = workspaces.find(x => x.path === path);
  if (!w || w.exists === undefined) return `已选工作区 ${baseName(path)}（${path}）。`;
  if (!w.exists) return `⚠ ${path} 现在不存在或不可读，任务会失败。`;
  return `已选 ${w.name}（${path}）· ${vcsPhrase(w)} · 结束自动生成 diff 交付物${w.writable === false ? ' · 不可写' : ''}`;
}

/* 工作区这一份内存的「读—写」竞态（第五十二批实测到的）：
   同一时间可以有几份 /api/workspaces 在路上（进视图那一次、会话树那一次、切分支/拉取后的补读），
   谁先回来没有保证。一份「写之前」取到的快照晚到，就会把刚确认成功的写悄悄翻回去——
   实测里点了「隐藏」，库里已经是 hidden=1、下拉与侧栏都收掉了，唯独那张卡片自己变回了常态，
   而且隔几秒又反一次。这不是隐藏这一档的毛病，是「整份替换内存」这个写法通吃所有字段的回滚，
   所以拦在读的落地口上，不在每个写按钮上各补一遍。
   - wsReadSeq：第几次读发出去了；wsApplySeq：最新落地的是第几次。比它老的快照直接丢。
   - wsWrite：某个 id 最近一次本地写（记着「写之前已经发出过几次读」）。在这之后落地的旧快照
     不许盖掉它；比这次写更新的读回来的就是库里的真值，记录当场作废，不会长期挂着一个旧值。 */
let wsReadSeq = 0, wsApplySeq = 0;
const wsWrite = new Map();      // id -> {at: 写之前已经发出过几次读, hidden: 这次写成的值}
function wsMarkWritten(id, hidden) { wsWrite.set(String(id), { at: wsReadSeq, hidden }); }
async function loadWorkspaces(withStat) {
  const seq = ++wsReadSeq;
  // 只取库里那一行行的（快）。以前这里等 ?stat=true，而那个接口要为每个目录起一次 git，
  // 四个目录串下来要八九秒——期间整页是空的，「去会话」按钮根本还没长出来。
  // 改成：卡片先铺出来，体检逐个目录异步补，谁先回来谁先亮。
  let rows = [];
  try { rows = await jget('/api/workspaces'); }
  catch (e) { rows = []; }
  if (seq < wsApplySeq) return;              // 已经有更新的一份落过地：这份晚到的旧货连内存都不许碰
  wsApplySeq = seq;
  workspaces = rows;
  for (const r of workspaces) {
    const p = wsWrite.get(String(r.id));
    if (!p) continue;
    // at >= seq：这一份读是在那次写「之前」发出去的，回包里的这一格是写的旧值，不许盖；
    // at <  seq：写之后又读了一次，库里已经是真值，记录作废，不会长期挂着一个旧值。
    if (p.at >= seq) r.hidden = p.hidden;
    else wsWrite.delete(String(r.id));
  }
  renderWsSelect();
  gsWsRestore();   // 名单回来了：交给它决定要不要回到上次亲手挑的那个（只试一次，不影响别的默认落点）
  if (view === 'workspaces') { renderWsGrid(withStat); if (withStat) enrichGrid(); }
  if (sessTab === 'hidden') renderHiddenList();   // 「已隐藏」视图正开着时，名单回来了就按最新的重画
  // 体检（/api/fs/stat 要起 git status，容器目录里的多个仓库加起来慢则十几秒）不许挡住返回：
  // 会话页 ENTER.sessions 会 await 这一份再拉会话树，以前这里 await 直接把整页卡到体检完。
  // 名单一回来先把页面画出来，体检结果回来再 patchWsStat 补卡片上的药丸。
  const cur = currentDir();
  if (cur) enrichWs(cur).catch(() => { });
  updateWriteHint();
}

function renderWsSelect() {
  const sel = $('#ws'), keep = sel.value;
  // 隐藏档收走的是「选单里的那一行」。当前已经落在它上面的那个不能收：
  // 一次重画悄悄把落点顶成别的目录，顶栏搜索药丸说的和文件树/搜索实际用的就各一套。
  const cur = keep || selWs || '';
  sel.innerHTML = '<option value="">（不使用目录 · 纯对话）</option>'
    + workspaces.filter(w => !w.hidden || samePath(w.path, cur))
        .map(w => `<option value="${esc(w.path)}">${esc(w.name)}${w.git ? ' · git' : ''}${w.hidden ? ' · 已隐藏' : ''}</option>`).join('')
    + (tempDir ? `<option value="__temp">临时目录：${esc(baseName(tempDir))}</option>` : '')
    + '<option value="__browse">其它目录…（临时浏览，不登记）</option>';
  sel.value = keep;
  if (sel.selectedIndex < 0) sel.value = '';
  if (sel.value === '__browse') sel.value = tempDir ? '__temp' : '';
  // 列表一重画就没了那条「未登记」的临时选项，所以重画末尾必须按 selWs 再对齐一次：
  // 会话页换的落点不能被工作台这边的一次重画悄悄退回老目录（药丸和实际搜索范围就会各说一套）。
  wsSelectSync(selWs);
  gsWsPickRebuild();  // 顶栏工作区下拉的候选也来自这份名单，重画一次一起换
  gsFlagPaint();     // 顶栏搜索框跟着这个下拉走：列表一重画，下拉的当前值与来路就得重新对齐
}

function currentDir() {
  const v = $('#ws').value;
  return v === '__temp' ? tempDir : (v === '__browse' ? '' : v);
}

/** 记忆抽屉空档那一行要念的「这个工作区有没有写长期记忆」。只按已经拿到的数据回答：
 *  「未配置」与「还没查到」是两件事，不许把没查读成没有（读错了用户就以为记忆被清了）。 */
function wsMemKnown(p) {
  if (!p) return '谈不上（这条落点没绑定目录）';
  const w = workspaces.find(x => samePath(x.path, p));
  if (!w) return '未知 · 这个目录还没登记成工作区，去「工作区」页登记后才看得到它写没写';
  if (w.exists === undefined) return '体检中…（查回来才知道写没写）';
  return (w.memory || '').trim() ? `有 · ${(w.memory || '').length} 字` : '未配置（这一层这次不会带上）';
}

/* ================= 工作区落点：只有一个真相 = selWs =================
   以前有两个各管各的：顶栏 #ws（只管搜索与工作台）和会话页的 selWs（只管文件树与「+ 新会话」）。
   用户反馈的正是这个裂缝——在会话页点了另一个工作区，文件树换了，顶上搜索那条还搜着老目录，
   要换得回「工作台」重挑。现在两边都只是 selWs 的一个视图：谁被点都走 wsSet()，另一边跟着刷。 */
/** 把顶栏那个下拉对齐到 selWs；路径没登记成工作区时补一条明写「未登记」的选项。
 *  以前只在下拉里找得着的才算数，会话页那种「跑过对话长出来的」分组（如 D:\git 下没登记的容器目录）
 *  一点过去，搜索药丸只能说「先选工作区」——明明有落点，界面却说没有。 */
function wsSelectSync(p) {
  const sel = $('#ws');
  if (!p) { if (currentDir()) sel.value = ''; return; }
  if (tempDir && p === tempDir) { sel.value = '__temp'; return; }   // 临时浏览那一条本来就能表示它，不重复造选项
  sel.querySelectorAll('option[data-synth]').forEach(o => o.remove());
  if (![...sel.options].some(o => o.value === p)) {
    // 补出来的这一条有两种来路，说的话不一样，不能都念成「未登记」：
    // ① 真没登记过（只是在它下面跑过对话）；② 登记过、但被隐藏了（第五十二批）——
    //   隐藏只收走「选单里那一行」，正在用它当落点时不能假装它不存在，否则这一格会说谎。
    const hid = workspaces.find(x => x.hidden && samePath(x.path, p));
    const o = document.createElement('option');
    o.value = p; o.dataset.synth = '1';
    o.textContent = baseName(p) + (hid ? '（已隐藏 · 落点还留着）' : '（未登记 · 会话带来）');
    o.title = hid
      ? '这个工作区被你隐藏了，所以选单里不列它；但当前落点正是它，搜索与文件树照旧能用。要彻底换走就在上面另选一个，要让它回到列表请到「工作区」页点「恢复显示」。'
      : '这个目录没登记成工作区（只是在它下面跑过对话）。搜索照样能搜它，要长期用请到「工作区」页登记。';
    sel.insertBefore(o, sel.querySelector('option[value="__browse"]'));
  }
  sel.value = p;
}
/** 换落点后中间那一格也要跟着换：上一条会话如果属于别的工作区，就落到这一组最近的一条；
 *  这一组一条会话都没有就清空（并写明「这一组还没有会话」），绝不让上一个工作区的会话正文留在中间。 */
function wsFollowSession() {
  if (!selSession || !sessTree.length) return;
  const g = sessTree.find(x => samePath(x.path, selWs));
  if (g && g.sessions.some(s => s.id === selSession)) return;   // 这条会话本来就属于新落点
  const first = g && g.sessions[0];
  if (first) { openSession(first.id); return; }
  selSession = null;
  renderSessTree();
  renderSessEmpty();
  refreshTasks();
}
/** 换落点的唯一入口：搜索药丸、文件树、顶栏下拉、会话那一行的口径全部跟着走。
 *  remember=true 表示这是用户亲手挑的工作区（顶栏搜索下拉、工作台下拉、会话分组点击）：
 *  记在浏览器里，下次进页面没有别的落点时回到它——「我选了哪个就还是默认哪个」。
 *  开机时按会话默认落的那个不记（否则「最近一组」这个默认会被悄悄改掉）。 */
function wsSet(p, remember) {
  const next = p || '';
  const changed = !samePath(selWs, next);
  selWs = next;
  if (remember) {
    if (next) gsWsRemember(next);
    // 用户亲手选了「不使用目录 · 纯对话」＝明确不要默认工作区：把记忆清掉，下次别再拽回来
    else try { localStorage.removeItem(GS_WS_KEY); } catch (e) { /* 清不掉就算了 */ }
  }
  wsSelectSync(selWs);
  // 先恢复这一棵记着的范围，再画顶栏：范围按钮上那句「范围 N 个文件夹」读的就是 GS.scope，
  // 提前画只能画出上一个工作区的数字（或者一个都没有）。
  gsScopeReset(selWs);
  gsFlagPaint();
  loadFsTree();
  // 会话页那一组的选中态是渲染时算的（.wsg.on）：从顶栏下拉换落点不重画它，
  // 界面就会出现「下拉与药丸都写着 A，左边勾着的还是 B」（实测到的这一条）。
  if ($('#sessTree')) renderSessTree();
  if (sessDetail) paintSessMeta(sessDetail);
  if (changed) {
    edSyncWsTabs(selWs);   // 上一棵目录里的文件标签留在这儿既点不动也占地方；收完窗口与左栏留着
    edTreeFollowWs();      // 编辑器开着就把左栏目录树换成新工作区的那一棵（不能等下一次打开文件）
    wsFollowSession();     // 中间那一格跟着落点换，不留上一条会话的正文
  }
  updateWriteHint();
  if (selWs) enrichWs(selWs).catch(() => { });
}

/* 一个目录的体检结果长什么样：没回来就明说「体检中」，不假装它是个正常目录 */
function statPills(w) {
  if (w.exists === undefined) {
    return '<span class="muted small" title="每个登记目录单独查一次 git 与磁盘，慢的会多等一两秒；查回来一条就补一条">体检中…</span>';
  }
  if (!w.exists) return '<span class="pill paid">目录不存在</span>';
  const repos = w.repos || [];
  const kinds = [...new Set(repos.map(r => r.kind))];
  // 体检回的是「这个目录里有哪几个仓库」，所以一个装着子仓库的容器目录不再被说成「普通目录」
  // 单个仓库时把口径写在脸上：有分支念分支，svn 没有分支就念它的基线（「svn BASE r163923」）。
  // 以前这里 fallback 到 kind， svn 目录读起来是「svn · svn」——等于什么都没说。
  const one = repos[0];
  const vcsTxt = repos.length === 1
    ? (one.branch ? `${esc(one.kind)} · ${esc(one.branch)}` : esc(one.label || one.kind))
    : `${esc(kinds.join('+'))} · ${repos.length} 个仓库`;
  const vcsPill = kinds.length
    ? `<span class="pill free" title="归属仓库（相对本目录）：${esc(repos.map(r => (r.rel === '.' ? '本目录' : r.rel) + ' ' + (r.label || r.kind)).join('；'))}">`
      + `${vcsTxt}</span>`
    : '<span class="pill" title="这个目录不是 git/svn 仓库，里面也没找到仓库：改动只能跟平台写的改前底本比">无版本管理</span>';
  return vcsPill
    + (w.dirty ? `<span class="pill write" title="未提交变更 ${w.changedCount} 个">有 ${w.changedCount} 处未提交</span>` : '')
    + (!w.dirty && kinds.length ? '<span class="pill readonly">工作区干净</span>' : '')
    + `<span class="pill" title="目录内条目数">${w.itemCount == null ? '—' : w.itemCount} 项</span>`
    + (w.writable === false ? '<span class="pill paid">不可写</span>' : '')
    + (w.git && w.worktreeBlock == null ? '<span class="pill free" title="并发改动可以各用一棵独立工作树：赛马＋「允许改文件」不会被拦，你的目录不会被同时写">并发写可隔离</span>' : '')
    + (w.git && w.worktreeBlock != null ? `<span class="pill quota" title="${esc(w.worktreeBlock)}">并发写不隔离</span>` : '');
}
/* 只替换那一张卡片上的体检行：整页重画会打断正在敲的「工作区记忆」输入框 */
function patchWsStat(w) {
  const card = document.querySelector('#wsList [data-wsid="' + w.id + '"]');
  if (!card) return;
  card.classList.toggle('missing', w.exists === false);
  const row = card.querySelector('.wsstat');
  if (row) row.innerHTML = statPills(w);
}
/* 视图打开时把各目录的体检补上：一个卡住不会拖住整页。
   但**并发必须封顶**（这里取 2）：浏览器对同一个主机只有 6 条 HTTP/1.1 连接，而每一条
   /api/fs/stat 都要在服务端起一次 git/svn——本机 8 个工作区实测 1.0～5.6 秒一条。
   以前这里 Promise.all 一次铺满 8～9 条，六条连接全被后台占死，用户点「隐藏」「去会话」
   那一发请求只能在浏览器队列里干等：实测写 hidden 的 PUT 排了 6.5 秒才发出去
   （服务端本身只要 20～30 毫秒）。封顶 2 条，留 4 条给前台，点什么都当场有反应。 */
let wsEnrichToken = 0;
const BG_ENRICH_MAX = 2;
async function enrichGrid() {
  const token = ++wsEnrichToken;
  const list = workspaces.slice();
  let i = 0;
  const worker = async () => {
    // 每取下一个之前都先问一句：这一轮还作数吗？换页、重画、离开工作区视图就不再往下铺。
    while (token === wsEnrichToken && view === 'workspaces' && i < list.length) {
      const w = list[i++];
      await enrichWs(w.path);
      if (token === wsEnrichToken && view === 'workspaces') patchWsStat(w);
    }
  };
  await Promise.all(Array.from({ length: Math.min(BG_ENRICH_MAX, list.length) }, worker));
}
/* 工作台只用轻量的库里行；选中某个工作区时才为它补一次体检，好把 git/diff 提示说准。
   顺手把界面上那张卡片也补上——体检回来就得让人看见，不然恒显行一直是「体检中」。 */
async function enrichWs(path) {
  const w = workspaces.find(x => x.path === path);
  if (!w || w.exists !== undefined) return;
  try {
    const s = await jget('/api/fs/stat?path=' + encodeURIComponent(path));
    Object.assign(w, { exists: s.exists, writable: s.writable, git: s.git, branch: s.branch,
      dirty: s.dirty, changedCount: s.changedCount, itemCount: s.entries,
      repos: s.repos, notes: s.notes,
      worktreeBlock: s.worktreeBlock });
  } catch (e) { /* 体检失败不影响下任务，提示退回不带 git 信息的写法 */ }
  patchWsStat(w);
}

/** 工作区隐藏 / 恢复显示（第五十二批）：一次点击只翻 workspaces 那一行的 hidden 档。
 *  隐藏收走的只有「会话页」的可见性——顶栏下拉不再列它（除非它就是当前落点，见 renderWsSelect）、
 *  侧栏里它名下那一组会话一起收起；登记、工作区记忆、会话与任务档案一条都不删。
 *  正在看的那条会话不因为隐藏而换掉：loadSessions 找不到分组时保持原落点，不悄悄跳到第一个分组。
 *  失败必须当场说：只把按钮灰一下什么都不写，用户只能读成「点了没反应」。 */
async function setWsHidden(btn, id, hidden) {
  const w = workspaces.find(x => String(x.id) === String(id));
  const label = `工作区「${w ? w.name : id}」`;
  if (btn) btn.disabled = true;
  let r;
  try { r = await jput('/api/workspaces/' + id + '/hidden', { hidden }); }
  catch (e) { r = { error: e.message }; }
  if (btn) btn.disabled = false;
  if (!r || r.error) {
    ahSay(`${label}${hidden ? '隐藏' : '恢复显示'}失败：${(r && r.error) || '请求没回话'}——登记与会话一条没动。`);
    return;
  }
  if (w) w.hidden = hidden;   // 先改内存再重画：省一次 /api/workspaces 往返，卡片当场就换态
  wsMarkWritten(id, hidden);  // 并且挂上这一档：写之前发出、写之后才回来的那一份旧快照不能再把它翻回去
  renderWsSelect();
  if (view === 'workspaces') renderWsGrid(true);
  if (sessTab === 'hidden') renderHiddenList();   // 「已隐藏」视图正开着：藏/恢复后当场重画名单
  if ($('#sessTree')) await loadSessions();   // 侧栏那一组跟着收/回（会话详情里正在看的不动）
  ahSay(hidden ? `${label}已隐藏：会话页的下拉与侧栏都不再列它，名下的会话跟着一起收着。`
               : `${label}已恢复显示：会话页的下拉与侧栏重新列它，名下的会话跟着一起回来。`);
}

function renderWsGrid(withStat) {
  const box = $('#wsList');
  if (!workspaces.length) {
    box.innerHTML = `<div class="muted">还没有登记工作区。点右上「+ 添加工作区」，把你常改的工程选进来——之后下发时都能直接按名字选目录，不用每次翻文件夹。</div>`;
    return;
  }
  const card = (w) => {
    const stat = withStat ? statPills(w)
      : '<span class="muted small">点「重新体检」查看 git 状态</span>';
    // exists===false 才是真不存在；还没体检回来时是 undefined，不能提前标成"缺失"红框
    return `<div class="ws ${withStat && w.exists === false ? 'missing' : ''}${w.hidden ? ' wshid' : ''}" data-wsid="${w.id}">
      <div class="n">${esc(w.name)}${w.hidden ? '<span class="badge hid">已隐藏</span>' : ''}</div>
      <div class="p" title="${esc(w.path)}">${esc(w.path)}</div>
      ${w.note ? `<div class="hint">${esc(w.note)}</div>` : ''}
      <div class="row wsstat" style="flex-wrap:wrap;gap:5px">${stat}</div>
      <div class="u">用过 ${w.useCount} 次 · 上次 ${w.lastUsedAt ? fmtDT(w.lastUsedAt) : '还没用过'} · 登记于 ${fmtDT(w.addedAt)}</div>
      ${w.hidden ? '<div class="hint">隐藏只收走「会话页」的可见性：这里以下那些会话与任务一条没删，点「恢复显示」整组回来。</div>' : ''}
      <details class="wsmem" ${w.memory ? 'open' : ''}>
        <summary title="写在这里的约定，会在该工作区的每次任务里原文注入给 Agent（会话视图右侧「记忆」面板能看到它被带上）">
          工作区记忆<span class="muted small">（${(w.memory || '').length} 字 · 只有你改它，平台从不自动改写）</span></summary>
        ${(() => { const ed = wsMemIsEdit(w.id, !!w.memory); return `
        <div class="memview" data-memview="${w.id}"${ed ? ' hidden' : ''}>${ed ? '' : memHtml(w.memory)}</div>
        <textarea rows="3" data-mem="${w.id}"${ed ? '' : ' hidden'}
          title="例：主分支是 dev；改动要同步 yapi；本地跑测试用 mvn -o test；不要动 legacy/ 目录。写什么 Agent 就照办——这是长期约定，和会话摘要分开存。">${esc(w.memory || '')}</textarea>
        <div class="row">
          <button class="ghost mini" data-memsave="${w.id}" title="保存后，这个目录下的后续任务都会带上这份记忆">保存记忆</button>
          <button class="ghost mini" data-memtoggle="${w.id}" title="${ed ? '把这份记忆按 Markdown 排好给你看（长清单不再是裸字符）；渲染的与存的是同一段文字' : '回到原文文本框接着改（内容一字不动，保存的仍是原文）'}">${ed ? '用 MD 看' : '改原文'}</button>
          <span class="hint" data-memstat="${w.id}"></span>
        </div>`; })()}
      </details>
      <div class="ops">
        ${w.hidden
          ? `<button class="primary" data-show="${w.id}" title="恢复显示：这个工作区回到「会话」页的下拉与侧栏，它名下已有的会话跟着一起回来">恢复显示</button>`
          : `<button class="primary" data-use="${esc(w.path)}" title="带着这个工作区跳到「工作台」：那里的「开新会话并下发」就落在这个目录里，跑完自动成为这个工作区下的一条会话">去下发</button>
        <button class="ghost" data-chat="${esc(w.path)}" title="跳到「会话」视图，在这个工作区下接着之前的对话问（或新开一条）">去会话</button>
        <button class="ghost" data-hide="${w.id}" title="隐藏这个工作区：会话页的下拉与侧栏都不再列它（连它名下已有的会话一起收着），要再用回到这一页点「恢复显示」。登记、记忆、会话与任务档案一条都不删">隐藏</button>`}
        <button class="ghost" data-copy="${esc(w.path)}" title="复制绝对路径到剪贴板">复制路径</button>
        <button class="ghost" data-del="${w.id}" title="从列表移除这条登记。点开后会先预演：这个目录跑出来的任务与磁盘档案清单，你再决定只删登记还是连同档案一起删。工作区指向的工程目录任何时候都不会被删">移除</button>
      </div></div>`;
  };
  // 隐藏的排在最后（库里也是这个次序），中间一条分隔说明写清「隐藏收走了什么、去哪儿恢复」。
  const vis = workspaces.filter(w => !w.hidden), hid = workspaces.filter(w => w.hidden);
  box.innerHTML = vis.map(card).join('') + (hid.length
    ? `<div class="wssep">已隐藏 ${hid.length} 个 · 会话页的下拉与侧栏都不列它们（连名下已有的会话一起收着），在这里点「恢复显示」就回去</div>`
      + hid.map(card).join('')
    : '');
  $$('#wsList [data-use]').forEach(b => b.onclick = () => {
    tempDir = '';
    $('#ws').value = b.dataset.use;      // 先选中再跳视图，loadWorkspaces 会保住这个选择
    goto('console');
    $('#prompt').focus();
  });
  $$('#wsList [data-copy]').forEach(b => b.onclick = async () => {
    try { await navigator.clipboard.writeText(b.dataset.copy); b.textContent = '已复制'; }
    catch { ahPrompt('剪贴板没能写进去，手动复制这个路径：', b.dataset.copy); }
    setTimeout(() => { b.textContent = '复制路径'; }, 1200);
  });
  // 「去会话」＝到会话页并定位到这一个工作区：展开它、滚进视野，下一条新会话就开在这儿。
  // 这条跨页路径照旧关掉正在看的会话（从「工作区」页点进来就是要在这个目录里新开一条，
  // 上一批为此留过实测记录）；但顶栏那颗搜索药丸必须跟着换，否则进来搜的还是老目录。
  $$('#wsList [data-chat]').forEach(b => b.onclick = () => {
    selSession = null; wsFocusPending = true;
    wsFolded.delete(b.dataset.chat); saveFolded();
    wsSet(b.dataset.chat);   // 落点走唯一入口：下拉、药丸（含范围记忆）、文件树一起换
    goto('sessions');
  });
  // 隐藏 / 恢复显示：只翻库里那一行的 hidden 档，别的什么都不动（见 setWsHidden 的口径）。
  $$('#wsList [data-hide]').forEach(b => b.onclick = () => setWsHidden(b, b.dataset.hide, true));
  $$('#wsList [data-show]').forEach(b => b.onclick = () => setWsHidden(b, b.dataset.show, false));
  $$('#wsList [data-memsave]').forEach(b => b.onclick = async () => {
    const id = b.dataset.memsave;
    const ta = $(`#wsList [data-mem="${id}"]`);
    const stat = $(`#wsList [data-memstat="${id}"]`);
    b.disabled = true;
    const r = await jput('/api/workspaces/' + id + '/memory', { memory: ta.value });
    b.disabled = false;
    stat.textContent = r.error ? '保存失败：' + r.error : `已保存 ${r.chars} 字（该工作区后续每次任务都原文带上）`;
    if (!r.error) { const w = workspaces.find(x => String(x.id) === id); if (w) w.memory = ta.value; }
  });
  // 看渲染 / 回原文：就地换显隐，不整页重画（整页重画会打断别的卡上正在敲的输入框）
  $$('#wsList [data-memtoggle]').forEach(b => b.onclick = () => {
    const id = b.dataset.memtoggle;
    const ta = $(`#wsList [data-mem="${id}"]`), vw = $(`#wsList [data-memview="${id}"]`);
    if (!ta || !vw) return;
    const toView = !ta.hidden;
    if (toView) vw.innerHTML = ta.value.trim() ? memHtml(ta.value) : '<span class="muted">（这一份是空的，没什么可渲染——直接在原文框里写。）</span>';
    ta.hidden = toView; vw.hidden = !toView;
    wsMemMode.set(id, toView ? 'view' : 'edit');
    b.textContent = toView ? '改原文' : '用 MD 看';
    b.title = toView ? '回到原文文本框接着改（内容一字不动，保存的仍是原文）'
      : '把这份记忆按 Markdown 排好给你看（长清单不再是裸字符）；渲染的与存的是同一段文字';
    if (!toView) ta.focus();
  });
  $$('#wsList [data-del]').forEach(b => b.onclick = () => {
    const w = workspaces.find(x => String(x.id) === b.dataset.del);
    openDelModal('workspace', b.dataset.del, '移除工作区「' + (w ? w.name : b.dataset.del) + '」',
      w ? w.path : '');
  });
}

/* ================= 全局记忆（跨工作区的公约数） ================= */
// 状态恒显：没写过 / 写过但空 / 已注入 / 已截断是四种不同的事，颜色和话都不一样；
// 预算、这次真正带多少字、超了多少都直接写在下面那行，不用点进去猜。
let gmLoaded = null;

/* 记忆的「查看 / 编辑」：同一段内容两种看法——查看态按 Markdown 排版（标题、表格、代码块不再是裸字符），
   编辑态还是原文文本框，切回去文本一字不动。全局记忆与工作区记忆共用这一个偏好。 */
let memViewOn = (() => { try { return localStorage.getItem('ah.memView') !== 'edit'; } catch (e) { return true; } })();
const wsMemMode = new Map();      // 单张工作区记忆卡被手动切过：'view' / 'edit'；没切过＝跟全局偏好
function wsMemIsEdit(id, has) {
  if (!has) return true;          // 空记忆没有可渲染的东西，直接给原文框
  const m = wsMemMode.get(String(id));
  return m ? m === 'edit' : !memViewOn;
}
function memSetPref(on) {
  memViewOn = on;
  try { localStorage.setItem('ah.memView', on ? 'view' : 'edit'); } catch (e) { /* 隐私模式：本次会话内有效 */ }
}
function gmPaintView() {
  const ta = $('#gmBox'), vw = $('#gmView'), btn = $('#gmMd');
  if (!ta || !vw || !btn) return;
  const has = !!ta.value.trim();
  const view = memViewOn && has;
  ta.hidden = view; vw.hidden = !view;
  if (view) vw.innerHTML = memHtml(ta.value);
  btn.textContent = view ? '改原文' : '用 MD 看';
  btn.disabled = !has;
  btn.title = has
    ? (view ? '回到原文文本框接着改（内容不会变，保存的仍是原文）'
            : '把这段全局记忆按 Markdown 排好给你看（长规范一眼能分层，不用对着 # 和竖线读）')
    : '现在还没有内容可渲染：先在下面的框里写一段，或点「从文件导入」。';
}
$('#gmMd').onclick = () => {
  memSetPref(!memViewOn);
  gmPaintView();
  if (!memViewOn) $('#gmBox').focus();
};
async function loadGlobalMemory() {
  const st = $('#gmState'), meta = $('#gmMeta'), hint = $('#gmHint');
  if (!st) return;
  try { gmLoaded = await jget('/api/memory/global'); }
  catch (e) { st.className = 'sttxt err'; st.textContent = '读取失败'; hint.textContent = e.message; return; }
  const g = gmLoaded;
  st.className = 'sttxt ' + (g.state === 'injected' ? 'ok' : g.state === 'truncated' ? 'warn' : 'off');
  st.textContent = g.stateText;
  st.title = g.reason;
  meta.textContent = `库里原文 ${g.chars} 字 · 每条任务带上 ${g.injected} 字 · 预算 ${g.budget} 字`
    + (g.updatedAt ? ' · 上次更新 ' + fmtDT(g.updatedAt) : '');
  hint.textContent = g.state === 'none'
    ? '还没写过全局记忆（这跟「写过又清空了」不是一回事）。在上面的框里写一段，或点「从文件导入」把你现成的规范读进来。'
    : g.truncated ? `原文超过预算 ${g.budget} 字，这次只带前 ${g.injected} 字；剩下的模型看不到——要么裁短，要么把它挪到具体工作区的「工作区记忆」里。`
    : g.chars ? '全量带上。这段排在项目说明与工作区记忆之前，所以越通用越该写在这儿。'
      : '框里是空的：保存空内容＝清空全局记忆（回到「没写过」之外的另一种状态：写过但清空）。';
  if (document.activeElement !== $('#gmBox')) $('#gmBox').value = g.content || '';
  gmPaintView();
}
$('#gmSave').onclick = async () => {
  const b = $('#gmSave'), v = $('#gmBox').value.trim();
  b.disabled = true; b.textContent = '保存中…';
  let r;
  try { r = await jput('/api/memory/global', { memory: v }); }
  finally { b.disabled = false; b.textContent = '保存'; }
  if (r.error) { $('#gmHint').textContent = '保存失败：' + r.error + ' ' + (r.errorAdvice || ''); return; }
  await loadGlobalMemory();
};
$('#gmImport').onclick = async () => {
  const p = await ahPrompt('要导入的本机文本文件（绝对路径）。只读进来填到框里，不会直接改库：',
    (gmLoaded && gmLoaded.content ? '' : 'D:\\ai study\\agent dev\\'));
  if (p === null || !p.trim()) return;
  const b = $('#gmImport'); b.disabled = true; b.textContent = '读取中…';
  let r;
  try { r = await jpost('/api/memory/global/import', { path: p.trim() }); }
  finally { b.disabled = false; b.textContent = '从文件导入'; }
  if (r.error) { $('#gmHint').textContent = '导入失败：' + r.error + ' ' + (r.errorAdvice || ''); return; }
  $('#gmBox').value = r.content || '';
  memSetPref(true);                      // 导进来先看排版效果，比对着裸 Markdown 容易发现不对劲
  gmPaintView();
  $('#gmHint').textContent = `已从 ${r.path} 读进 ${r.chars} 字${r.overBudget ? '（超过预算 ' + r.budget + ' 字，保存后每条任务只带前 ' + r.budget + ' 字）' : ''}。上面是渲染效果，点「改原文」回到文本框；看过没问题再点「保存」。`;
};

/* ================= 技能库（第六十二批）：平台级 SKILL.md，与具体 Agent 无关 ================= */
let skLoaded = null;   // /api/skills 的最后一次回包
let skEditing = null;  // 正在编辑的技能（null＝编辑框收着）

async function loadSkills() {
  const st = $('#skState');
  if (!st) return;
  try { skLoaded = await jget('/api/skills'); }
  catch (e) { st.className = 'sttxt err'; st.textContent = '读取失败'; return; }
  const list = skLoaded.skills || [];
  $('#skBudget').textContent = skLoaded.budget;
  $('#skMeta').textContent = `正文存 ${skLoaded.dir} · 登记在 config/skills.yaml`;
  st.className = 'sttxt ' + (list.some(s => s.enabled && s.hasFile) ? 'ok' : 'off');
  st.textContent = list.length ? `${list.length} 份技能（启用 ${list.filter(s => s.enabled).length} 份）` : '还没有技能';
  $('#skCount').textContent = list.length
    ? `每条任务带「可用技能目录」，预算 ${skLoaded.budget} 字/次；agent 判定适用再自己读 SKILL.md 全文`
    : '新建一份或从文件导入后，每条任务都会带上「可用技能目录」（只带目录，不带全文）';
  renderSkills();
}

function renderSkills() {
  const box = $('#skList');
  if (!box) return;
  const list = (skLoaded && skLoaded.skills) || [];
  if (!list.length) {
    box.innerHTML = `<div class="muted">还没有技能。点右上「+ 新建技能」写一份，或「从文件导入」把别处现成的 SKILL.md 读进来。
      保存后每条任务（不管用哪家 Agent）都会在上下文里看到它的目录行，agent 判定适用就自己读全文。</div>`;
    return;
  }
  box.innerHTML = list.map((s) => `<div class="ws${s.hasFile ? '' : ' missing'}" data-skill="${esc(s.name)}">
    <div class="n">${esc(s.name)} ${s.enabled ? '<span class="badge">启用中</span>' : '<span class="badge hid">已停用</span>'}</div>
    <div class="p" title="${escA(s.path)}">${esc(s.path)}</div>
    ${s.description ? `<div class="hint">${esc(s.description)}</div>`
      : '<div class="hint muted">（还没写描述：目录层只会给 agent 一个名字，补一句「这条是干什么的、什么时候用」）</div>'}
    <div class="u">正文 ${s.chars} 字 · ${s.scope === 'workspace'
        ? '绑定工作区：' + esc((s.workspaces || []).join('；') || '（名单为空，等于永远不带）')
        : '全局（每条任务都带）'}${s.updatedAt ? ' · 更新于 ' + esc(s.updatedAt) : ''}</div>
    ${s.error ? `<div class="hint" style="color:var(--warn)">${esc(s.error)}</div>` : ''}
    <div class="row" style="gap:6px;margin-top:6px">
      <button class="ghost mini" data-skact="edit" data-name="${escA(s.name)}"${s.hasFile ? '' : ' disabled'}>编辑</button>
      <button class="ghost mini" data-skact="toggle" data-name="${escA(s.name)}" data-on="${s.enabled ? '0' : '1'}">${s.enabled ? '停用' : '启用'}</button>
      <button class="ghost mini" data-skact="remove" data-name="${escA(s.name)}">删除</button>
    </div>
  </div>`).join('');
  box.querySelectorAll('[data-skact]').forEach(b => b.onclick = skAct);
}

/** 编辑框（新建与编辑共用一份表单；编辑时带 oldName 以支持改名——改名连目录一起挪）。 */
function skOpenEditor(item) {
  skEditing = item;
  const ed = $('#skEditor');
  ed.innerHTML = `<div class="ws" style="margin-bottom:10px">
    <div class="n">${item.isNew ? '新建技能' : '编辑技能'}</div>
    <div class="row" style="gap:8px;flex-wrap:wrap;margin-top:6px">
      <label class="small">名字<br><input id="skName" class="mini" style="width:220px" value="${escA(item.name || '')}"
        placeholder="字母/数字/_-./中文（也是文件夹名）"></label>
      <label class="small">一句话描述（目录层给 agent 看的，写清「干什么、什么时候用」）<br>
        <input id="skDesc" class="mini" style="width:520px" value="${escA(item.description || '')}"></label>
    </div>
    <textarea id="skContent" rows="12" style="width:100%;margin-top:8px"
      placeholder="SKILL.md 正文：写给 agent 的方法论说明。可以自带 front-matter（name/description），保存时会剥出来统一管理"></textarea>
    <div class="row" style="gap:10px;margin-top:6px;flex-wrap:wrap;align-items:center">
      <label class="small"><input type="checkbox" id="skEnabled" ${item.enabled !== false ? 'checked' : ''}> 启用</label>
      <label class="small"><input type="radio" name="skScope" value="global" ${(item.scope || 'global') === 'global' ? 'checked' : ''}> 全局（每条任务都带）</label>
      <label class="small"><input type="radio" name="skScope" value="workspace" ${item.scope === 'workspace' ? 'checked' : ''}> 只在绑定的目录带</label>
      <input id="skWs" class="mini" style="flex:1;min-width:280px" value="${escA((item.workspaces || []).join('；'))}"
        placeholder="绑定的工作区路径，多条用「；」隔开（选「只在绑定的目录带」时必填）">
    </div>
    <div class="row" style="gap:8px;margin-top:8px">
      <button id="skSave" class="primary mini">保存</button>
      <button id="skCancel" class="ghost mini">取消</button>
      <span class="muted small" id="skEdMsg"></span>
    </div>
  </div>`;
  $('#skContent').value = item.content || '';
  ed.hidden = false;
  $('#skCancel').onclick = () => { ed.hidden = true; skEditing = null; };
  $('#skSave').onclick = skSave;
  $('#skName').focus();
}

async function skSave() {
  const name = $('#skName').value.trim();
  const description = $('#skDesc').value.trim();
  const content = $('#skContent').value;
  const enabled = $('#skEnabled').checked;
  const scope = (document.querySelector('input[name="skScope"]:checked') || {}).value || 'global';
  const workspaces = $('#skWs').value.split(/[；;\n]+/).map(t => t.trim()).filter(Boolean);
  const msg = $('#skEdMsg');
  msg.textContent = '保存中…';
  let r;
  try {
    r = await jpost('/api/skills', {
      oldName: (skEditing && !skEditing.isNew && skEditing.name !== name) ? skEditing.name : '',
      name, description, content, enabled, scope, workspaces,
    });
  } catch (e) { msg.textContent = '保存失败：' + e.message; return; }
  if (r.error) { msg.textContent = '保存失败：' + r.error; return; }
  msg.textContent = '';
  $('#skEditor').hidden = true;
  skEditing = null;
  await loadSkills();
}

async function skAct(ev) {
  const b = ev.currentTarget, act = b.dataset.skact, name = b.dataset.name;
  if (act === 'edit') {
    let r;
    try { r = await jget('/api/skills/item?name=' + encodeURIComponent(name)); }
    catch (e) { ahSay('读取技能失败：' + e.message); return; }
    if (r.error) { ahSay('读取技能失败：' + r.error); return; }
    skOpenEditor({ name: r.name, description: r.description, content: r.content,
      enabled: r.enabled, scope: r.scope, workspaces: r.workspaces || [] });
    return;
  }
  if (act === 'toggle') {
    let r;
    try { r = await jpost('/api/skills/toggle', { name, enabled: b.dataset.on === '1' }); }
    catch (e) { ahSay('改不了：' + e.message); return; }
    if (r.error) ahSay('改不了：' + r.error);
    await loadSkills();
    return;
  }
  if (act === 'remove') {
    if (!await ahConfirm(`删除技能「${name}」？\nSKILL.md 目录与登记一起删；删了可以重建，但正文要重写。`)) return;
    let r;
    try { r = await jpost('/api/skills/remove', { name }); }
    catch (e) { ahSay('删不掉：' + e.message); return; }
    if (r.error) ahSay('删不掉：' + r.error);
    await loadSkills();
  }
}

$('#skAdd').onclick = () => skOpenEditor({
  isNew: true, name: '', description: '', content: '', enabled: true, scope: 'global', workspaces: [] });
$('#skRefresh').onclick = loadSkills;
$('#skImport').onclick = async () => {
  const p = await ahPrompt('要导入的本机 SKILL.md / 文本文件（绝对路径）。只读进来填到编辑框，不会直接入库：',
    'D:\\ai study\\agent dev\\');
  if (p === null || !p.trim()) return;
  let r;
  try { r = await jpost('/api/skills/import', { path: p.trim() }); }
  catch (e) { ahSay('导入失败：' + e.message); return; }
  if (r.error) { ahSay('导入失败：' + (r.error || '') + (r.errorAdvice || '')); return; }
  skOpenEditor({ isNew: true, name: r.name || '', description: r.description || '',
    content: r.content || '', enabled: true, scope: 'global', workspaces: [] });
};

/* ================= 技能市场（第六十六批）：第三方 GitHub 仓库的浏览与安装 =================
   名单（内置精选 + 自定义）与元数据来自 /api/skills/market；浏览＝后端 git 浅克隆 + 扫描
   含 SKILL.md 的目录；安装＝勾选目录整棵复制进技能库。浏览结果只存在页面内存里（mkBrowsed），
   刷新页面就要重新点一次「浏览技能」——克隆缓存在后端，重扫几秒就好。 */
let mkLoaded = null;   // /api/skills/market 的最后一次回包
let mkBrowsed = {};    // repo -> 最近一次浏览出的技能名单

async function loadMarket() {
  const meta = $('#mkMeta');
  if (!meta) return;
  try { mkLoaded = await jget('/api/skills/market'); }
  catch (e) { meta.textContent = '读取失败'; return; }
  meta.textContent = mkLoaded.fetchedAt ? `在线目录更新于 ${mkLoaded.fetchedAt}` : '还没刷新过在线目录（星标/描述先空着）';
  renderMarket();
}

function mkInstalledNames() {
  return new Set(((skLoaded && skLoaded.skills) || []).map(s => s.name));
}

function renderMarket() {
  const box = $('#mkList');
  if (!box) return;
  const repos = (mkLoaded && mkLoaded.repos) || [];
  if (!repos.length) {
    box.innerHTML = '<div class="muted">名单是空的（内置精选在打进 jar 的静态数据里，正常不会为空）。</div>';
    return;
  }
  box.innerHTML = repos.map(r => {
    const m = r.meta || {};
    const metaLine = [
      m.stars != null ? `★ ${esc(m.stars)}` : null,
      m.pushedAt ? `最近推送 ${esc(String(m.pushedAt).slice(0, 10))}` : null,
      m.error ? `<span style="color:var(--warn)">在线信息没问到：${esc(m.error)}</span>` : null,
    ].filter(Boolean).join(' · ');
    const b = mkBrowsed[r.repo];
    return `<div class="ws" data-mkrepo="${escA(r.repo)}">
      <div class="n"><a href="${escA(r.url)}" target="_blank" rel="noopener">${esc(r.repo)}</a>
        ${r.builtin ? '<span class="badge">内置精选</span>' : '<span class="badge hid">自定义</span>'}
        ${r.cloned ? '<span class="badge">已克隆</span>' : ''}</div>
      <div class="hint">${esc(r.note || '')}</div>
      <div class="u">${metaLine || '还没刷新过在线目录'}</div>
      <div class="row" style="gap:6px;margin-top:6px">
        <button class="ghost mini" data-mkact="browse" data-repo="${escA(r.repo)}">浏览技能</button>
        <button class="ghost mini" data-mkact="browse-fresh" data-repo="${escA(r.repo)}"
          title="删掉克隆缓存，重新拉一遍最新代码">重新克隆</button>
        ${r.builtin ? '' : `<button class="ghost mini" data-mkact="remove" data-repo="${escA(r.repo)}">移除仓库</button>`}
      </div>
      ${b ? mkSkillRows(r.repo, b) : ''}
    </div>`;
  }).join('');
  box.querySelectorAll('[data-mkact]').forEach(el => el.onclick = mkAct);
  box.querySelectorAll('[data-mkinstall]').forEach(el => el.onclick = () => mkInstall(el.dataset.repo));
  box.querySelectorAll('[data-mktoggleall]').forEach(el => el.onclick = () => mkToggleAll(el.dataset.repo, el.dataset.on === '1'));
}

/** 浏览结果的勾选列表：已在技能库的默认不勾（重装会因同名被拒），新技能默认全勾。 */
function mkSkillRows(repo, browse) {
  const installed = mkInstalledNames();
  const list = browse.skills || [];
  if (!list.length) {
    return '<div class="hint" style="margin-top:6px">这个仓库里没扫到 SKILL.md——它可能不是技能仓库，或者技能的组织形式不是「目录 + SKILL.md」。</div>';
  }
  const rows = list.map(s => `<label class="small" style="display:block;margin:4px 0">
      <input type="checkbox" class="mkPick" data-repo="${escA(repo)}" value="${escA(s.relPath)}"
        ${installed.has(s.name) ? '' : 'checked'}>
      <b>${esc(s.name)}</b>${installed.has(s.name) ? ' <span class="badge">已在技能库</span>' : ''}
      —— ${esc(s.description || '（没有描述）')}
      <span class="muted">· ${esc(s.relPath)} · 正文 ${s.chars} 字 · ${s.files} 个文件</span>
    </label>`).join('');
  return `<div class="box info" style="margin-top:8px">
    <div class="row" style="gap:8px;align-items:center;flex-wrap:wrap">
      <button class="ghost mini" data-mktoggleall="1" data-repo="${escA(repo)}" data-on="1">全选</button>
      <button class="ghost mini" data-mktoggleall="1" data-repo="${escA(repo)}" data-on="0">全不选</button>
      <button class="primary mini" data-mkinstall="1" data-repo="${escA(repo)}">安装选中</button>
      <span class="muted small">扫到 ${list.length} 条；克隆缓存在 runtime/data/skills-market/repos/，安装只是复制文件、不执行任何脚本</span>
    </div>
    <div style="margin-top:6px">${rows}</div>
  </div>`;
}

async function mkAct(ev) {
  const b = ev.currentTarget, act = b.dataset.mkact, repo = b.dataset.repo;
  if (act === 'browse' || act === 'browse-fresh') {
    const fresh = act === 'browse-fresh';
    const label = fresh ? '重新克隆' : '浏览技能';
    b.disabled = true;
    b.textContent = fresh ? '重新克隆中…' : '克隆/扫描中…';
    let r;
    try { r = await jpost('/api/skills/market/browse', { repo, force: fresh }); }
    catch (e) { ahSay('浏览失败：' + e.message); b.disabled = false; b.textContent = label; return; }
    b.disabled = false;
    b.textContent = label;
    if (r.error) { ahSay('浏览失败：' + r.error); return; }
    mkBrowsed[repo] = r;
    renderMarket();
    return;
  }
  if (act === 'remove') {
    if (!await ahConfirm(`从市场名单移除 ${repo}？\n已装进技能库的技能不受影响；克隆缓存一并删掉。`)) return;
    let r;
    try { r = await jpost('/api/skills/market/repos/remove', { repo }); }
    catch (e) { ahSay('移除失败：' + e.message); return; }
    if (r.error) ahSay('移除失败：' + r.error);
    delete mkBrowsed[repo];
    await loadMarket();
  }
}

async function mkInstall(repo) {
  const picks = [...document.querySelectorAll(`#mkList .mkPick[data-repo="${CSS.escape(repo)}"]:checked`)];
  if (!picks.length) { ahSay('一个都没勾。'); return; }
  const names = picks.map(p => p.value);
  if (!await ahConfirm(`从 ${repo} 安装 ${names.length} 条技能进技能库？\n同名技能会被拒（提示先删旧的）；装完默认全局启用，在上方「技能库」里管。`)) return;
  let r;
  try { r = await jpost('/api/skills/market/install', { repo, names, scope: 'global', workspaces: [] }); }
  catch (e) { ahSay('安装失败：' + e.message); return; }
  if (r.error) { ahSay('安装失败：' + r.error); return; }
  const bad = (r.results || []).filter(x => x.error);
  if (bad.length) {
    ahSay(`装好 ${r.installed} 条，${bad.length} 条没装成：\n` + bad.map(x => `${x.path}：${x.error}`).join('\n'));
  } else {
    ahSay(`装好 ${r.installed} 条，到上方「技能库」里看。`);
  }
  await loadSkills();
  await loadMarket();
}

function mkToggleAll(repo, on) {
  document.querySelectorAll(`#mkList .mkPick[data-repo="${CSS.escape(repo)}"]`)
    .forEach(p => { p.checked = !!on; });
}

$('#mkRefresh').onclick = async () => {
  const b = $('#mkRefresh');
  b.disabled = true;
  b.textContent = '刷新中…';
  try { await jpost('/api/skills/market/refresh', {}); }
  catch (e) { ahSay('刷新失败：' + e.message); }
  b.disabled = false;
  b.textContent = '刷新在线目录';
  await loadMarket();
};
$('#mkAdd').onclick = async () => {
  const inp = $('#mkRepo');
  const repo = inp.value.trim();
  if (!repo) return;
  let r;
  try { r = await jpost('/api/skills/market/repos', { repo }); }
  catch (e) { ahSay('加不上：' + e.message); return; }
  if (r.error) { ahSay('加不上：' + r.error); return; }
  inp.value = '';
  await loadMarket();
};

/* 弹层叠放：后开的必须盖在先开的上面。
   原先每个 .modal 都是 z-index:50，谁压在上面由 DOM 顺序决定——从「添加工作区」点「浏览…」，
   目录选择器反而被压在整块遮罩下面，一层都点不动。这里按打开顺序发号、关闭时交还，
   Esc 只关最上面那一层（不再一次把两个框都收掉）。 */
const modalStack = [];
/* 领号封顶：弹层之上还有一档「永远压在最上面」的（右下角结果胶囊 120、结果小窗 121，见 style.css）。
   那条不变量以前是猜的——写死 59 的胶囊就栽在「编辑器单独开着已经是 60」上。封顶 110 之后，
   无论叠多少层弹层都追不上这一档；真叠到 7 层以上时同号，按 DOM 顺序排（现有弹层远到不了）。 */
const MODAL_Z_TOP = 110;
/* 弹层与历史浮层共用一套层级重排入口。历史浮层不是模态框、不进 modalStack，
   但只要某个弹层打开/关闭，就必须重新问一次它该压在哪一层上；否则 fdModal 打开后
   仍会盖住历史，而关闭任意一层又会把剩余弹层的旧 z-index 留在栈里。 */
function syncModalZ() {
  modalStack.forEach((el, i) => { el.style.zIndex = String(Math.min(MODAL_Z_TOP, 50 + (i + 1) * 10)); });
  histSyncZ();
}
/* 弹框关闭钮统一成右上角 X（用户点单「所有弹框的关闭按钮都做成右上角加 X 的形式」）。
   只换画法不换骨头：给按钮挂 .mclose（文字由 CSS 归零、::before 画 ✕），它所在的 .modal-head 挂 .hasx
   （X 绝对定位钉右上角、头部右侧让出位置）。id 一个不改，所以各处按 id 绑的 onclick、运行时切换的
   「取消 / 关闭」、忙碌期 disabled 全是原样——这里不碰任何关闭逻辑。
   HEAD＝弹框头部那枚关闭/取消；FLOW＝小面板头部的「关闭/收起」，在流内原地换 ✕，不抽出来定位。
   「收起」里只收弹屏那一枚（#rmMin）：它是「只留标题栏」的折叠开关，不是关闭。 */
(function ahCloseXApply() {
  const HEAD = ['pvClose', 'srClose', 'tplAutoClose', 'tplClose', 'ahPromptCancel', 'ahConfirmX', 'sCfgClose',
    'dirClose', 'brClose', 'edRepClose', 'upClose', 'mvnClose', 'wsClose', 'adClose', 'delClose', 'fsDelClose',
    'vcsRvClose', 'fsPasteClose', 'encClose', 'vcClose', 'rmClose', 'fdClose', 'amClose'];
  const FLOW = ['gsClose', 'gsScopeClose', 'edResClose', 'edAskClose', 'resClose', 'edUseClose', 'edDefClose', 'edLintClose'];
  let missing = [];
  HEAD.forEach(id => {
    const b = document.getElementById(id);
    if (!b) { missing.push(id); return; }
    b.classList.add('mclose');
    const head = b.parentElement;
    if (head && head.classList.contains('modal-head')) head.classList.add('hasx');
  });
  FLOW.forEach(id => { const b = document.getElementById(id); if (b) b.classList.add('mclose'); else missing.push(id); });
  if (missing.length) console.warn('[agenthub] 关闭钮没找到，仍是文字样式：', missing.join(', '));
  // 确认框头上的 X 等同于「取消」：走它原来那颗按钮，Promise 的 resolved(false) 语义不变
  const cx = document.getElementById('ahConfirmX');
  if (cx) cx.onclick = () => { const c = document.getElementById('ahConfirmCancel'); if (c) c.click(); };
})();
function showModal(el) {
  if (!el) return;
  const i = modalStack.indexOf(el);
  // 已经露在屏上就别再往栈顶挪：文件编辑页每切一次标签页都会 showModal(#fileModal)，
  // 挪上去就把压在它上面的查找弹层盖没了（「Ctrl+F 切换页签不关闭」在文件页看着没生效的根因）。
  if (i >= 0 && !el.hidden) { syncModalZ(); return; }
  if (i >= 0) modalStack.splice(i, 1);
  modalStack.push(el);
  el.hidden = false;
  syncModalZ();
}
function hideModal(el) {
  if (!el) return;
  const i = modalStack.indexOf(el);
  if (i >= 0) modalStack.splice(i, 1);
  el.hidden = true;
  el.style.zIndex = '';
  syncModalZ();
  // 编辑器那一层藏起来时，挂在它头上的「带代码发任务」面板跟着收（草稿留着，回来接着写）；
  // 查找替换弹层同样静默带上（第七十一批）——编辑器都没了，弹层悬在主页面上没意义；
  // 右下角那条胶囊要不要露出来，交给 edDockPaint 一个入口判，别在四个关闭出口各写一遍。
  if (el.id === 'fileModal') { edAskHide(); edRepQuietHide(); edSemOnModalHide(); edDockSync(); edDockPaint(); }
}
/* ---------- 右键菜单（通用的一层） ----------
   给一组 {label, title, disabled, run} 和落点坐标就出菜单，别处要挂右键直接调这一枚，
   不再各写一套定位、收起与 Esc。菜单项上的条数一律写在字上（关闭左边（2）），
   不能点的那条不藏起来，照样摆在屏上并在悬停里说清为什么不能点。
   菜单永远跟着应用主题走（编辑器也已跟随系统主题）。 */
const CTX = { items: [], on: false };
function ctxMenuShow(items, x, y) {
  ctxSubHide();
  const el = $('#ctxMenu');
  CTX.items = items || [];
  // 带 subLoad 的条目是「二级菜单」入口（第七十七批）：右侧画一枚 ▸，悬停/点击时异步拉清单展开子面板
  el.innerHTML = CTX.items.map((it, i) =>
    `<button class="ctxitem${it.subLoad ? ' hassub' : ''}" data-ctxi="${i}"${it.disabled ? ' disabled' : ''}`
    + `${it.title ? ` title="${escA(it.title)}"` : ''}>${esc(it.label)}${it.subLoad ? '<span class="ctxarr">▸</span>' : ''}</button>`).join('');
  if (!CTX.items.length) { ctxMenuHide(); return; }
  el.hidden = false;
  CTX.on = true;
  // 先摆出来再量：宽度按内容定完才收得回屏内，贴着右/下边缘点右键不会把菜单甩到屏外卖不出去
  const w = el.offsetWidth, h = el.offsetHeight;
  el.style.left = Math.round(Math.max(4, Math.min(x, innerWidth - w - 6))) + 'px';
  el.style.top = Math.round(Math.max(4, Math.min(y, innerHeight - h - 6))) + 'px';
}
/* ---------- 右键二级菜单（第七十七批） ----------
   切分支的分支清单从这里展开。子面板是独立元素（动态挂 body，同一套 .ctxmenu 皮肤），
   悬停带 subLoad 的一级条目就拉清单：先摆一块「正在读取…」再异步替换——分支清单要跑一次
   git 命令，不能让菜单等它回来才出。一级条目换悬停、菜单收起、点了外面都一并收走；
   异步填充回来看 seq：面板已被收掉或换成别的条目就作废，不往旧面板里塞新清单。 */
const CTXSUB = { el: null, items: [], seq: 0 };
async function ctxSubShow(btn, it) {
  ctxSubHide();
  const seq = CTXSUB.seq;
  const el = document.createElement('div');
  el.id = 'ctxSub';
  el.className = 'ctxmenu sub';
  el.innerHTML = '<button class="ctxitem" disabled>' + esc(it.loading || '正在读取…') + '</button>';
  document.body.appendChild(el);
  const r = btn.getBoundingClientRect();
  el.style.left = '0px'; el.style.top = Math.max(4, r.top - 4) + 'px';
  const w0 = el.offsetWidth;
  let x = r.right + 2;
  if (x + w0 > innerWidth - 6) x = Math.max(4, r.left - w0 - 2);
  el.style.left = x + 'px';
  CTXSUB.el = el; CTXSUB.items = [];
  let sub = null;
  try { sub = await it.subLoad(); } catch (ex) { sub = [{ label: '清单读不出来：' + (ex && ex.message ? ex.message : ex), disabled: true }]; }
  if (CTXSUB.seq !== seq || !CTX.on || CTXSUB.el !== el) { el.remove(); return; }
  sub = sub || [];
  CTXSUB.items = sub;
  el.innerHTML = sub.map((s, i) =>
    `<button class="ctxitem${s.disabled ? ' disabled' : ''}"${s.title ? ` title="${escA(s.title)}"` : ''} data-ctxsi="${i}">${esc(s.label)}</button>`).join('');
  // 清单替换后宽高都变了：横竖各再收一次屏
  const h = el.offsetHeight, w = el.offsetWidth;
  if (r.top + h > innerHeight - 6) el.style.top = Math.max(4, innerHeight - h - 6) + 'px';
  if (parseFloat(el.style.left) + w > innerWidth - 6) el.style.left = Math.max(4, parseFloat(el.style.left) - w + w0) + 'px';
}
function ctxSubHide() {
  if (CTXSUB.el) { CTXSUB.el.remove(); CTXSUB.el = null; CTXSUB.items = []; }
  CTXSUB.seq++;   // 在途的异步填充一起作废
}
function ctxMenuHide() {
  ctxSubHide();
  if (!CTX.on) return;
  CTX.on = false;
  CTX.items = [];
  $('#ctxMenu').hidden = true;
}
{
  const el = $('#ctxMenu');
  el.addEventListener('click', (e) => {
    const b = e.target.closest('[data-ctxi]');
    if (!b || b.disabled) return;
    const it = CTX.items[Number(b.dataset.ctxi)];
    if (it && it.subLoad) { ctxSubShow(b, it); return; }   // 二级条目：点了展开子面板，菜单不收
    ctxMenuHide();
    if (it && it.run) it.run();
  });
  // 悬停到带 ▸ 的条目就展开子面板；悬停到别的条目先收掉（同一时刻只挂一个子面板）
  el.addEventListener('pointerover', (e) => {
    const b = e.target.closest('[data-ctxi]');
    if (!b || b.disabled) return;
    const it = CTX.items[Number(b.dataset.ctxi)];
    if (it && it.subLoad) { if (!CTXSUB.el) ctxSubShow(b, it); }
    else ctxSubHide();
  });
  // 子面板里的条目点击：跑它自己的动作（子面板随菜单一起收）
  document.addEventListener('click', (e) => {
    const b = e.target.closest('[data-ctxsi]');
    if (!b || b.disabled || !CTXSUB.el || !CTXSUB.el.contains(b)) return;
    const it = CTXSUB.items[Number(b.dataset.ctxsi)];
    ctxMenuHide();
    if (it && it.run) it.run();
  });
  // 点菜单外任何一处就收（含另一枚右键：这条在 contextmenu 之前触发，下一次弹层会把它顶到新位置）。
  // 子面板算菜单的一部分：点它不算「点外面」。
  document.addEventListener('mousedown', (e) => {
    if (CTX.on && !e.target.closest('#ctxMenu,#ctxSub')) ctxMenuHide();
  }, true);
  // Esc 只收菜单，不许顺手把编辑器那一层一起关掉（和 #edTreeQ 同一处理）
  document.addEventListener('keydown', (e) => {
    if (!CTX.on || e.key !== 'Escape') return;
    e.preventDefault();
    e.stopPropagation();
    ctxMenuHide();
  }, true);
  // 标签栏自己就能横向滚：菜单还开着去滚标签，位置就对不上号了，一律当场收掉。
  // 但滚动发生在菜单/子面板自己身上（第七十八批：分支清单长了要滚）时不算——收掉它正是用户报的 bug。
  document.addEventListener('scroll', (e) => {
    const t = e.target;
    if (t && t.closest && t.closest('#ctxMenu,#ctxSub')) return;
    ctxMenuHide();
  }, true);
  addEventListener('resize', () => ctxMenuHide());
  addEventListener('blur', () => ctxMenuHide());
}

/* ---------- 树里每一行的右键菜单（通用的一条委托，四处一起接住） ----------
   认四种行：.fsn[data-f]（文件）、.fsn[data-d]（目录）、.srow[data-id]（会话树里那条会话）、
   .atree .nd（交付物结构图上的节点）。前两种是同一套行模板画出来的——文件抽屉那棵树、编辑器
   左栏那棵树、编辑器里的搜索命中、改动清单平铺的行都走它，所以这一条委托把四处一次接住；
   以后再有新树，只要还用这套 .fsn 行模板，不必补第二份右键代码。
   动作一概用现成的口子，不新造第二套规矩：复制走剪贴板、打开走 openFile／openWsDiff（与左键
   同一条路）、在资源管理器里打开走 revealDir、删除走 FSDEL 那套「先预演再确认」。
   只有「重命名」是新后端（/api/fs/rename），闸在那一边：只改名字、不跨目录、同名不覆盖、围栏不减。
   不能点的条目不藏起来，照样摆着并在悬停里说清为什么（和上面 CTX 那条老口径一致）。 */
document.addEventListener('contextmenu', (e) => {
  if (e.ctrlKey) return;                       // Ctrl+右键留给浏览器/画布，不抢
  const row = e.target.closest('.fsn[data-f], .fsn[data-d]');
  if (row) { e.preventDefault(); ctxTreeMenu(e, row); return; }
  const srow = e.target.closest('.srow[data-id]');
  if (srow) { e.preventDefault(); ctxSessMenu(e, srow); return; }
  const nd = e.target.closest('.atree .nd');
  if (nd) { e.preventDefault(); ctxAtreeMenu(e, nd); return; }
});

/** 这一行落在哪一棵树上 ⇒ 它的「相对路径」按哪一根算。#edTree 用编辑器那个工作区，#fsTree 用抽屉的 fsRoot。 */
function ctxTreeRoot(row) {
  if (row.closest('#edTree') || row.closest('#edFlat')) return gsDir() || '';
  if (row.closest('#fsTree')) return fsRoot || '';
  return '';
}
/** 相对路径：清单那一行的后端已经给了 rel（相对所属仓库根），优先用它；
 *  树里的行没有 rel，就按「相对这一棵树的根」现算。算不出来回空串——菜单里那条会置灰并说明原因。
 *  切前缀时只把「比」这一步压成大小写不敏感（Windows 上盘上的名字和树里点的名字常常差一个大小写），
 *  切完交出去的那一段照原样保留——拷路径的人要的是盘上那个写法，不是一份小写副本（normAbs 会转小写，不能用它切）。 */
function ctxRelPath(row, abs) {
  if (row.dataset.rel) return row.dataset.rel;
  const root = ctxTreeRoot(row);
  if (!root) return '';
  const a = String(abs).replace(/[\\/]+/g, '/').replace(/\/+$/, ''), rs = String(root).replace(/[\\/]+/g, '/').replace(/\/+$/, '');
  const la = a.toLowerCase(), lr = rs.toLowerCase();
  if (la !== lr && !la.startsWith(lr + '/')) return '';
  return a.slice(rs.length).replace(/^\/+/, '');
}
/** 右键行所属仓库的 kind——不新判仓库归属，读树上已有的标记：行自己带仓库标签（.pill.git/.pill.svn）
 *  就用它；没有的沿 DOM 父链找最近的带标签祖先目录行（树是懒展开，子行存在则父链必然已渲染）。
 *  svn 副本里的第一层目录行自己就带 svn 标签；git 仓库里的子件一路爬到根行才见标签。
 *  都没有＝不在任何仓库里，回 null。 */
function fsRowRepoKind(row) {
  // 两种行都从行上往外爬：目录树行嵌套在父目录行里，途中就能撞到挂 pill 的祖先；
  // 改动清单（扁平列表）行外面没有 .fsn.dir，仓库形态记在组头 <details class="fgrp" data-rk=…> 上。
  for (let el = row; el; el = el.parentElement) {
    const p = el.querySelector(':scope > .pill.git, :scope > .pill.svn');
    if (p) return p.classList.contains('git') ? 'git' : 'svn';
    if (el.dataset && el.dataset.rk) return el.dataset.rk;
    // 编辑器左栏那棵树不画仓库标签（.pill），只在行末挂操作按钮：
    // 行上有「切分支」按钮（data-br，只有 git 才有）⇒ git；只有「更新」按钮（data-up）⇒ svn。
    // 补这一条之前，编辑器树里仓库根行的 rk 认不出来，右键就少了「更新远程代码 / 切换分支」。
    if (el.classList && el.classList.contains('fsn')) {
      const acts = el.querySelector(':scope > .fsacts');
      if (acts) {
        if (acts.querySelector('[data-br]')) return 'git';
        if (acts.querySelector('[data-up]')) return 'svn';
      }
    }
  }
  return null;
}

function ctxTreeMenu(e, row) {
  const dir = !!row.dataset.d;
  const abs = row.dataset.f || row.dataset.d || '';
  if (!abs) return;
  const nm = String((row.querySelector('.nm') || {}).textContent || '').trim() || baseName(abs);
  const rel = ctxRelPath(row, abs);
  const flat = row.dataset.open === 'diff';
  const gone = row.classList.contains('fsgone');
  // 右键行所属仓库的 kind（第七十八批：svn 的文件/子目录行也要给「更新」入口）
  const rk = fsRowRepoKind(row);
  const parentDir = dir ? abs : abs.replace(/[\\/][^\\/]*$/, '');
  // 还原那一条只给已纳管的改／删行（第五十七批②）：未纳管的没登记过，没有「已提交的版本」可回；
  // 状态以 fsSt 那份为准（清单与两棵树画行时都写它），查不到再看行上的 vcs- 类。
  const st = fsSt.get(normAbs(abs)) || (/(?:^|\s)vcs-([a-z]+)/.exec(row.className) || [])[1] || '';
  const revertable = !dir && (st === 'modified' || st === 'deleted');
  // 勾选是全局一份（fsSel）：右键时如果勾了多个，菜单顶部直接给批量动作——删除 / 还原 / 复制。
  // 批量动作只认勾选那一份，不把「右键的这行」偷偷算进去（与组头按钮同一口径）。
  const picked = Array.from(fsSel.values());
  const items = [
    ...(picked.length >= 2 ? [
      { label: '删除勾选的 ' + picked.length + ' 个文件…',
        title: '对勾选的那 ' + picked.length + ' 个文件走「先预演再确认」那一步：<b>有没有纳入版本管理都能删</b>。'
          + '已纳管的删完在版本库里记成「已删除未提交」，可右键「还原到已提交版本」找回（找回删前提交过的那一版）；'
          + '未纳管的删了就是没了。平台配置目录、密钥名、.git 内部挡住不让删',
        run: () => openDelUntracked(picked, null, true) },
      { label: '还原勾选的 ' + picked.length + ' 个到已提交版本…',
        title: '把这 ' + picked.length + ' 个文件的未提交改动一起丢掉，恢复成已提交的那一版（git 当前分支 / svn 检出基准）。'
          + '未纳管的没有「已提交版本」可回，后端会逐条跳过并说明原因。不可恢复，先弹确认列出路径',
        run: () => openVcsRevert(picked) },
      { label: '复制勾选的 ' + picked.length + ' 个文件',
        title: '把这 ' + picked.length + ' 个文件一起记到文件剪贴板上，之后右键任意目录「粘贴到这里」或按 Ctrl+V；'
          + '也可以直接到资源管理器里 Ctrl+V。原件一个字节不动',
        run: () => fsClipSetMany(picked.map(p => ({ path: p, dir: false }))) },
    ] : []),
    { label: '复制' + (dir ? '文件夹名' : '文件名'), run: () => ctxCopy(nm, '名字已复制') },
    { label: '复制绝对路径', run: () => ctxCopy(abs, '绝对路径已复制') },
    { label: '复制相对路径',
      title: rel ? '相对' + (row.dataset.rel ? '所属仓库根' : '这一棵树的根') + '：' + rel
        : (normAbs(abs) === normAbs(ctxTreeRoot(row)) ? '这一行就是这一棵树的根，没有「相对自己」的路径可拷'
          : '这一行不在当前树根（' + (ctxTreeRoot(row) || '还没选工作区') + '）下面，给不出相对路径'),
      disabled: !rel, run: () => ctxCopy(rel, '相对路径已复制') },
    { label: dir ? '在资源管理器里打开' : '在资源管理器里打开它所在的目录',
      title: '只开一个资源管理器窗口，不改盘上任何东西', run: () => revealDir(dir ? abs : parentDir) },
    { label: flat ? '看它相对已提交版本的对比' : (dir ? '展开／收起这一层' : '打开这个文件'),
      title: flat ? '左右两栏对比。左键点这一行现在是直接打开文件（编辑器里改动行有底色）；要和已提交版本对比就走这里'
        : (dir ? '与左键同一条路' : '与左键同一条路：开成编辑器里的一个标签页'),
      disabled: gone, run: () => {
        // 编辑器左栏那棵树走它自己的加载器与渲染（不带抽屉的勾选框），否则右键展开后行样式会串成抽屉那一套
        if (dir) { (row.closest('#edTree') ? edTreeToggle : fsToggle)(row); return; }
        if (flat) openWsDiff(abs); else openFile(abs);
      } },
    ...(flat ? [{
      label: '在目录树中定位它所在的目录',
      title: '切回目录树，从工作区根逐层展开到它所在的那一层，并把这行闪一下（只读目录，不改盘）',
      run: () => (row.closest('#edFlat') ? edTreeLocateAbs(abs) : fsLocateInTree(abs)),
    }] : []),
    ...(dir ? [] : [{
      label: CMPA && CMPA.path !== normAbs(abs) ? '对比：与刚记的「' + CMPA.name + '」比' : '对比：把这份记当左边',
      title: CMPA && CMPA.path !== normAbs(abs)
        ? '左边是刚才记下的「' + CMPA.name + '」，右边是这一份；两份都是盘上现读的，只比不写。点完这次对比就清掉，下次重新记'
        : '任意两份文件都能比（不必同仓库、不限类型）：先右键一份选这条把它记成左边，再右键另一份，这条会变成「与刚记的那份比」。'
          + '与「未提交对比」不是一回事——那条是和版本库已提交的基线比',
      run: () => {
        if (CMPA && CMPA.path !== normAbs(abs)) { const a = CMPA; CMPA = null; openTwoDiff(a.path, abs); }
        else { CMPA = { path: abs, name: nm }; ahSay('已记当左边：' + nm + '。再去右键另一份文件选「对比：与刚记的…比」。'); }
      } }]),
    { label: '重命名…',
      title: '只改名字，不改内容，也不搬到别的目录去。同名不覆盖；不在任何仓库里的文件改完就是盘上的样子，'
        + '在 git 仓库里的会看成「删一个 + 增一个」两行，一起提交即可',
      disabled: gone, run: () => ctxRename(abs, nm, dir) },
    { label: '设置编码格式…',
      title: '把这个' + (dir ? '文件夹及其下的文本文件' : '文件') + '转成指定编码（UTF-8 / UTF-8+BOM / GBK / GB18030）。'
        + '先「预演」列出每一份从什么编码转成什么编码，确认后才写盘；'
        + '文件夹递归处理，二进制、超大、认不出编码的会逐条说明并跳过；不在版本库里的文件写前自动备份',
      disabled: gone, run: () => encOpen(abs, dir) },
    ...(revertable ? [{
      label: '还原到已提交版本（放弃本地改动）',
      title: '把这个文件恢复成已提交的那一版：git 回到当前分支已提交的版本，svn 回到检出时的基准版'
        + '（都不是服务器上的最新版——要最新先在上面点「先拉取更新」）。'
        + '未提交的改动会丢、不可恢复；被删掉的文件会找回来。先弹确认列出路径，点了确认才动手',
      run: () => openVcsRevert([abs]) },
    ] : []),
    { label: '复制这一份（' + (dir ? '整个文件夹' : '文件') + '）',
      title: gone ? '盘上已经没有这一份了，没有东西可拷'
        : '把' + (dir ? '这一棵目录连同它下面的每一层' : '这一个文件') + '记到文件剪贴板上，'
          + '之后右键任意目录选「粘贴到这里」就在那边落一份——这是复制，原件一个字节不动，'
          + '记着以后还能再粘到第二处、第三处（和上面「复制文件名／绝对路径」不是一回事，那两条只往剪贴板写一段文字）',
      disabled: gone, run: () => fsClipSet(abs, dir) },
    fsPasteItem(dir ? abs : parentDir, dir, gone),
    { label: '删除',
      title: dir ? '这一条是文件夹：整棵目录的删除不在这一步里（走版本库那条路，或到资源管理器里删）'
        : (gone ? '盘上已经没有这个文件了，没什么可删'
          : '走「先预演再确认」那一步：<b>有没有纳入版本管理都能删</b>。已纳管的删完版本库记成「已删除未提交」，'
            + '反悔了右键「还原到已提交版本」找回（找回的是删前提交过的那一版）；未纳管的删了就是没了。'
            + '平台配置目录、密钥名、.git 内部挡住不让删'),
      disabled: dir || gone,
      run: () => openDelUntracked([abs], null, true) },
    // 版本操作（第七十七批，用户点单「看历史/更新/切分支进右键」）：
    // 「看历史」每一行都给——与行末那枚历史图标同一条路（openHist），文件夹、文件、不在仓库里的都各有各的一段；
    // 「更新」git / svn 仓库都给（第七十八批补：svn 行末有更新图标却没有菜单项，用户报了这里——
    //   最初只挂在 git 判断下，svn 被一起挡掉了）；
    // 「切换分支」只给 git（svn 没有本地分支这一说）。仓库归属不在这一层再判一遍：
    // 树画行时后端已经判过（仓库根才挂 data-br / data-up 那些图标），看行上有没有它们就够了。
    { label: '看历史记录', title: '与行末那枚「历史」图标同一条路：只读的提交历史小屏',
      run: () => openHist(abs, row) },
    ...(rk === 'git' && row.querySelector('[data-br]') ? [
      { label: '切换分支', loading: '正在读分支清单…',
        subLoad: () => ctxBranchSub(abs),
        title: '展开本地/远程分支清单，点一条就切（不 stash、不 --force）；\n切过去会打架的未提交改动会被 git 拦下，平台自动打开完整弹层逐个处置' },
    ] : []),
    // git 也开放给仓库里的任意目录/文件行（用户点单）：
    // git 没有文件粒度，点子目录/文件实际跑的是整仓 git pull --ff-only，弹层里会把更新范围写明。
    ...(rk === 'git' ? [
      { label: '更新远程代码…',
        title: row.querySelector('[data-up]')
          ? 'git pull --ff-only：把远端最新的提交拿到当前分支（只快进，不 rebase、不 --force；会改本地文件，点开弹层还要再按一次才执行）'
          : 'git pull --ff-only 拉取整个仓库（git 只有仓库粒度，点的是仓库里的' + (dir ? '目录' : '文件')
            + '也会更新整仓；只快进，不 rebase、不 --force；点开弹层还要再按一次才执行）',
        run: () => openUpdateModal(abs, !dir) },
    ] : []),
    // svn 的更新有文件/目录粒度（svn update <文件> 只拉这一个文件的最新版，第七十八批用户点单），
    // 副本里的任意文件行、子目录行都能点。
    ...(rk === 'svn' ? [
      { label: dir ? '更新远程代码…' : '更新这个文件（svn）…',
        title: dir
          ? 'svn update：把服务器最新的文件拿到' + (row.querySelector('[data-up]') ? '这个工作副本/目录' : '这一层目录')
            + '（工作副本里别的目录不动；会改本地文件，点开弹层还要再按一次才执行）'
          : 'svn update <这个文件>：只把这一个文件更到服务器最新版（svn 支持文件粒度；会改本地文件，点开弹层还要再按一次才执行）',
        run: () => openUpdateModal(abs, !dir) },
    ] : []),
  ];
  ctxMenuShow(items, e.clientX, e.clientY);
}
/** 右键「切换分支」的二级清单（第七十七批）。数据与完整弹层同一个端点（/api/vcs/branches）：
 *  本地/远程分开列。本地一条＝git checkout <名>；远程一条＝checkout <ref> --track，
 *  切过去自动建一条同名本地跟踪分支（本地已有同名就不重建，点的是本地那条）。
 *  脏文件打架不在这里处置——直接把完整弹层拉起来，放弃改动/打开文件/删除未纳管都在那边。
 *  清单按 path 缓存 8 秒（第七十八批）：悬停离开又回来、菜单开关几次，都不再重复等后端跑 git；
 *  切成功后由 ctxCheckoutRun 清掉，下一次悬停读的是切完的新清单。 */
const BR_SUB = new Map();
async function ctxBranchSub(path) {
  const hit = BR_SUB.get(path);
  if (hit && Date.now() - hit.at < 8000) return hit.items;
  let r = null;
  try { r = await jget('/api/vcs/branches?path=' + encodeURIComponent(path)); }
  catch (e) { return [{ label: '分支清单读不出来：' + (e && e.message ? e.message : e), disabled: true }]; }
  if (!r || !r.ok) return [{ label: (r && r.note) || '这里读不到 git 分支清单', disabled: true,
    title: r && r.error ? r.error : '这一处可能不在 git 仓库里；行上有「切分支」图标才给展开这一条' }];
  const items = [{ label: '当前：' + (r.head || '（未知名）') + (r.detached ? '（游离 HEAD）' : ''), disabled: true }];
  if ((r.dirtyCount || 0) + (r.untrackedCount || 0) > 0)
    items.push({ label: '未提交改动 ' + (r.dirtyCount || 0) + ' · 未纳管 ' + (r.untrackedCount || 0), disabled: true,
      title: '未纳管文件不挡切分支；已纳管的改动真跟目标分支打架时 git 会拦下，平台自动打开完整弹层逐个处置' });
  items.push({ label: '─ 本地分支 ─', disabled: true });
  (r.branches || []).slice(0, 40).forEach(b => items.push({
    label: b === r.head ? '✓ ' + b : b,
    disabled: b === r.head,
    title: b === r.head ? '就是当前分支，不用切' : 'git checkout ' + b + '；不 stash、不 --force',
    run: () => ctxCheckoutRun(path, b, false),
  }));
  const remotes = r.remoteBranches || [];
  if (remotes.length) {
    items.push({ label: '─ 远程分支（切过去自动建同名本地分支）─', disabled: true });
    remotes.slice(0, 30).forEach(b => items.push({
      label: (b.hasLocal ? '○ ' : '+ ') + (b.remote || 'origin') + '/' + b.name,
      title: b.hasLocal ? '本地已有同名分支 ' + b.name + '：点它切的就是本地那条（不重复建）'
        : '本地还没有：切过去自动建一条跟踪 ' + b.ref + ' 的本地分支（-b ' + b.name + ' --track ' + b.ref + '）',
      run: () => ctxCheckoutRun(path, b.hasLocal ? b.name : b.ref, !b.hasLocal),
    }));
  } else {
    items.push({ label: '（没有 fetch 过的远程分支）', disabled: true,
      title: '远端清单读的是本地 refs/remotes 快照，从没 fetch 过就是空的；先在完整弹层或命令行 fetch 一次' });
  }
  items.push({ label: '在完整弹层里处理…', title: '打开完整切分支弹层：全量清单、脏文件警告、放弃本地改动、删除未纳管文件、git 原话回显都在那里',
    run: () => openBranchModal(path, null) });
  BR_SUB.set(path, { at: Date.now(), items });
  return items;
}

/** 右键菜单里点一条分支就切。成功刷新两棵树的分支药丸与状态色；被 git 拦下（脏文件打架等）
 *  不在这里逐个处置，直接把完整弹层拉起来。 */
async function ctxCheckoutRun(path, branch, fromRemote) {
  ahSay('正在切分支：' + branch + '…');
  let r = null;
  try { r = await jpost('/api/vcs/checkout', { path, branch, fromRemote }, riskHdr('vcs.checkout')); }
  catch (e) { ahSay('切分支失败：' + (e && e.message ? e.message : e)); return; }
  BR_SUB.delete(path);   // 清单必已过期（head 换了）：下一次悬停重新读
  if (r && r.ok) { ahSay('已从 ' + (r.from || '?') + ' 切到 ' + (r.to || branch) + '。'); vcsTreesReload(); return; }
  ahSay('没切成' + (r && r.note ? '：' + r.note : '') + '。打开完整弹层逐个处置。');
  openBranchModal(path, null);
}

/** 复制并给一句回执：菜单点完就收了，拿不到那枚按钮，所以回执走全局那一行（ahSay）。 */
async function ctxCopy(text, say) {
  const v = String(text == null ? '' : text);
  if (!v) { ahSay('这一条没有可复制的内容。'); return; }
  try { await navigator.clipboard.writeText(v); ahSay(say + '：' + clip(v, 120)); }
  catch { ahPrompt('剪贴板没能写进去，手动复制这一段：', v); }
}
/* ---------- 文件剪贴板：右键「复制」/ Ctrl+C → 右键任意目录「粘贴到这里」/ Ctrl+V ----------
   记的是一组路径（不是一份），批量复制与从资源管理器复制过来的文件都走这一条；
   同时把同一组路径按 CF_HDROP 放上 Windows 系统剪贴板——粘出平台（资源管理器里 Ctrl+V）照样能用。
   闸全在后端（源、目标目录、落点各过一遍围栏；同名问「覆盖还是重新生成」；不许把目录粘进它自己；
   太大直接拒），这一层只管「能做的摆出来、做不了的灰掉并在悬停里说清为什么」。 */
const FSCLIP_KEY = 'agenthub.fsclip';
const FSCLIP = { paths: [], dirs: [] };
function fsClipLoad() {
  let o = null;
  try { o = JSON.parse(localStorage.getItem(FSCLIP_KEY) || 'null'); } catch { o = null; }
  if (o && Array.isArray(o.paths)) {
    o.paths.forEach((p, i) => {
      if (typeof p === 'string' && p) { FSCLIP.paths.push(p); FSCLIP.dirs.push(!!(o.dirs && o.dirs[i])); }
    });
  } else if (o && typeof o.path === 'string' && o.path) {
    FSCLIP.paths = [o.path]; FSCLIP.dirs = [!!o.dir];   // 旧版单份格式
  }
  fsClipPaint();
}
function fsClipLabel() {
  const n = FSCLIP.paths.length;
  if (!n) return '';
  const names = FSCLIP.paths.slice(0, 3).map(baseName);
  return n <= 3 ? names.join('、') : names.join('、') + ' 等 ' + n + ' 份';
}
function fsClipPaint() {
  const bar = $('#fsClipBar'), txt = $('#fsClipTxt');
  if (!bar || !txt) return;
  if (!FSCLIP.paths.length) { bar.hidden = true; return; }
  bar.hidden = false;
  const n = FSCLIP.paths.length;
  txt.textContent = '文件剪贴板：' + fsClipLabel() + (n === 1 && FSCLIP.dirs[0] ? '（整个文件夹）' : '');
  txt.title = FSCLIP.paths.join('\n')
    + '\n右键任意目录选「粘贴到这里」，或在文件树里按 Ctrl+V；原件不动，可以连着粘好几处。';
}
function fsClipSetMany(list) {
  const items = (list || []).filter(x => x && x.path);
  if (!items.length) return;
  FSCLIP.paths = items.map(x => x.path);
  FSCLIP.dirs = items.map(x => !!x.dir);
  try { localStorage.setItem(FSCLIP_KEY, JSON.stringify({ paths: FSCLIP.paths, dirs: FSCLIP.dirs })); }
  catch { /* 存不下就只活在这一页 */ }
  fsClipPaint();
  const paths = FSCLIP.paths.slice();
  jpost('/api/fs/clipboard-file', { paths })
    .then(r => {
      if (r && r.ok) ahSay('已复制 ' + paths.length + ' 份：' + fsClipLabel()
        + ' · 平台内右键「粘贴到这里」或 Ctrl+V；资源管理器里也能直接 Ctrl+V。');
      else if (r && r.error) ahSay('已复制到文件剪贴板（仅平台内可用，系统剪贴板没写成：' + r.error + '）');
    })
    .catch(() => ahSay('已复制 ' + paths.length + ' 份：' + fsClipLabel()));
}
function fsClipSet(abs, dir) { fsClipSetMany([{ path: abs, dir: !!dir }]); }
function fsClipClear() {
  FSCLIP.paths = []; FSCLIP.dirs = [];
  try { localStorage.removeItem(FSCLIP_KEY); } catch { /* 本来就没存上 */ }
  fsClipPaint();
  ahSay('文件剪贴板已清空（盘上什么都没动）。');
}
/** 粘贴那一条：目标是「粘进哪个目录」——目录行粘进它自己，文件行粘进它所在的那一层。
 *  灰掉的原因一律写在悬停里，不靠用户猜。 */
function fsPasteItem(toDir, isDirRow, gone) {
  const n = FSCLIP.paths.length;
  const has = n > 0;
  const single = n === 1;
  const name = single ? baseName(FSCLIP.paths[0]) : n + ' 份';
  const sameDir = single && normAbs(String(toDir)) === normAbs(FSCLIP.paths[0].replace(/[\\/][^\\/]*$/, ''));
  const dirIntoSelf = sameDir && FSCLIP.dirs[0] && isDirRow;   // 文件夹粘进它自己：递归，照样拦
  const where = isDirRow ? '这个文件夹' : '它所在的目录';
  return {
    label: '粘贴到这里' + (has ? '（' + name + '）' : ''),
    title: !has ? '文件剪贴板是空的：先右键一份文件或文件夹选「复制」，或在树里按 Ctrl+C'
      : gone ? '这一行在盘上已经不在了，粘到它里面去没有意义'
        : dirIntoSelf ? '这一份本来就在' + where + '里：文件夹粘进自己会一路套下去，这一步不做。'
          + '要复制整个文件夹请右键它的上一级目录再粘'
        : single && sameDir ? '同一目录粘贴会问「覆盖还是重新生成一个」，不会悄悄覆盖——复制一份出来改，就是这么用'
          : '把「' + name + '」（' + (single ? (FSCLIP.dirs[0] ? '整个文件夹' : '一个文件') : '多份') + '）拷一份进'
            + where + '：' + toDir + '。同名会问「覆盖还是重新生成」；这是复制，原件还在原地',
    disabled: !has || gone || dirIntoSelf,
    run: () => fsPasteInto(toDir, where) };
}
/** 同目录自动改名的预览文案：a.txt → a - 副本.txt（与后端 uniqueSiblingName 同款规则）。 */
function autoRenameHint(name) {
  const dot = name.lastIndexOf('.');
  return dot > 0 ? name.slice(0, dot) + ' - 副本' + name.slice(dot) : name + ' - 副本';
}
/* 粘贴同名冲突弹层：后端 ask 模式只检查、不写盘；用户选完才按 overwrite / rename 再发一次。
   一份都不写的好处是：关掉这一层、或重选，盘上不会留下半批文件。 */
const FSPS = { to: '', where: '', paths: [], conflicts: [], busy: false, done: false };
function fsPasteConflictOpen(to, where, paths, conflicts) {
  FSPS.to = to; FSPS.where = where; FSPS.paths = paths.slice();
  FSPS.conflicts = conflicts || []; FSPS.busy = false; FSPS.done = false;
  const n = FSPS.conflicts.length;
  $('#fsPasteSub').textContent = n + ' 份同名 · 目标 ' + to;
  /* 第七十四批：每条冲突行带一个可编辑的名字框，预填自动副本名——「重新生成一个」按这里落盘，
     不想叫「- 副本」就直接改；覆盖按钮不看这个框。 */
  $('#fsPasteList').innerHTML = FSPS.conflicts.map(c =>
    `<div class="vcline psrow">
       <input class="psn" data-from="${escA(c.from)}" value="${escA(autoRenameHint(c.name))}" spellcheck="false"
         title="「重新生成一个」按这里填的名字落盘；想换个名就改这里；改回已有名字会被拦下并说明">
       <span class="muted small">← ${esc(c.name)}</span>
     </div>`).join('');
  $('#fsPasteErr').hidden = true; $('#fsPasteErr').textContent = '';
  $('#fsPasteOut').innerHTML = '';
  const over = $('#fsPasteOver'), ren = $('#fsPasteRename');
  over.disabled = false; ren.disabled = false;
  over.textContent = '覆盖'; ren.textContent = '重新生成一个';
  $('#fsPasteClose').textContent = '取消';
  showModal($('#fsPasteModal'));
}
/** 收集冲突行上的手工名字：键＝源路径。空框不收（后端照旧走「- 副本」自动名）。 */
function fsPasteCollectRenames() {
  const renames = {};
  document.querySelectorAll('#fsPasteList .psn').forEach(inp => {
    const v = (inp.value || '').trim();
    if (v) renames[inp.dataset.from] = v;
  });
  return renames;
}
/** 真粘：mode=overwrite（覆盖/合并）或 rename（自动副本/按输入框的名字）。逐条回执，部分失败不念成成功。 */
async function fsPasteConflictRun(mode) {
  if (FSPS.busy || FSPS.done) return;
  // 手工名字先在本校一遍：非法字符、这一批里重名——有问题就亮红字不发请求，按钮还按得动
  $('#fsPasteErr').hidden = true; $('#fsPasteErr').textContent = '';
  let renames = null;
  if (mode === 'rename') {
    renames = fsPasteCollectRenames();
    const seen = {};
    for (const v of Object.values(renames)) {
      if (/[\\/:*?"<>|]/.test(v)) {
        $('#fsPasteErr').hidden = false;
        $('#fsPasteErr').textContent = '名字里不能带 \\ / : * ? " < > | 这些字符：' + v;
        return;
      }
      const k = v.toLowerCase();
      if (seen[k]) {
        $('#fsPasteErr').hidden = false;
        $('#fsPasteErr').textContent = '这一批里有两份要改成同一个名字「' + v + '」：先改开一个再来';
        return;
      }
      seen[k] = true;
    }
    if (!Object.keys(renames).length) renames = null;   // 全留空＝照旧自动副本名
  }
  FSPS.busy = true;
  const over = $('#fsPasteOver'), ren = $('#fsPasteRename'), cl = $('#fsPasteClose');
  over.disabled = true; ren.disabled = true; cl.disabled = true;
  $('#fsPasteOut').innerHTML = '<div class="muted small" style="padding:6px 2px">正在粘贴，文件多的话要等几秒…</div>';
  let r;
  try { r = await jpost('/api/fs/paste-many',
    { paths: FSPS.paths, to: FSPS.to, onExists: mode, renames: renames || undefined }, riskHdr('fs.paste')); }
  catch (e) {
    FSPS.busy = false; over.disabled = false; ren.disabled = false; cl.disabled = false;
    $('#fsPasteOut').innerHTML = '';
    $('#fsPasteErr').hidden = false;
    $('#fsPasteErr').textContent = '粘贴请求失败：' + ((e && e.message) || e);
    return;
  }
  FSPS.busy = false; cl.disabled = false;
  if (!r || (r.error && !r.results)) {
    over.disabled = false; ren.disabled = false;
    $('#fsPasteOut').innerHTML = '';
    $('#fsPasteErr').hidden = false;
    $('#fsPasteErr').textContent = (r && r.error) || '后端没给原因（这一步可能没执行，先看服务日志）';
    return;
  }
  const results = r.results || [];
  $('#fsPasteOut').innerHTML = results.map(x => x.ok
    ? '<div class="box info">' + esc(x.note || ('已粘贴 ' + (x.to || ''))) + '</div>'
    : '<div class="box err">' + esc(baseName(x.from || '') + '：' + (x.error || '没粘成，原因没说')) + '</div>').join('');
  const okn = results.filter(x => x.ok).length;
  const badn = results.length - okn;
  FSPS.done = true;
  over.disabled = true; ren.disabled = true;
  $('#fsPasteSub').textContent = '完成：成功 ' + okn + ' 份' + (badn ? '，失败 ' + badn + ' 份' : '');
  $('#fsPasteClose').textContent = '关闭';
  if (okn) vcsTreesReload();
}
$('#fsPasteOver').onclick = () => fsPasteConflictRun('overwrite');
$('#fsPasteRename').onclick = () => fsPasteConflictRun('rename');
$('#fsPasteClose').onclick = () => { if (!FSPS.busy) hideModal($('#fsPasteModal')); };
/** 一次粘贴请求：ask 模式先问同名；没有冲突就直接落盘并报回执。 */
async function fsPasteRequest(toDir, where, paths, onExists) {
  const list = (paths || []).filter(Boolean);
  if (!list.length) { ahSay('剪贴板里没有可粘贴的文件。'); return; }
  let r;
  try { r = await jpost('/api/fs/paste-many', { paths: list, to: toDir, onExists: onExists || 'ask' }, riskHdr('fs.paste')); }
  catch (e) { ahSay('粘贴请求没发出去：' + ((e && e.message) || e)); return; }
  if (r && r.pending && (r.conflicts || []).length) { fsPasteConflictOpen(toDir, where, list, r.conflicts); return; }
  if (!r || r.error) { ahSay('没粘上：' + ((r && r.error) || '后端没给原因')); return; }
  const results = r.results || [];
  const okn = results.filter(x => x.ok).length;
  const bad = results.filter(x => !x.ok);
  if (okn) vcsTreesReload();
  if (!bad.length) {
    ahSay('已粘贴 ' + okn + ' 份进' + where + '。' + (okn === 1 ? ' ' + (results[0].note || '') : ''));
    return;
  }
  const detail = bad.map(x => baseName(x.from || '') + '：' + (x.error || '没给原因')).join('；');
  ahSay('粘贴：成功 ' + okn + ' 份，失败 ' + bad.length + ' 份。' + detail, false);
}
/** 右键菜单那一枚「粘贴到这里」：同一套流程（同名会先问）。 */
async function fsPasteInto(toDir, where) {
  if (!FSCLIP.paths.length) { ahSay('文件剪贴板是空的，没什么可粘。'); return; }
  await fsPasteRequest(toDir, where, FSCLIP.paths.slice(), 'ask');
}
$('#fsClipClear').onclick = fsClipClear;
fsClipLoad();

/* ---------- 目录树里的 Ctrl+C / Ctrl+V ----------
   主页面「文件」抽屉与编辑器左栏的目录树/改动清单共用同一套：落点是最近点过的那一行——
   目录行粘进它自己，文件行粘进它所在的目录；一行都没点过就粘到当前那一侧的工作区根。
   复制来源优先读系统剪贴板（资源管理器里复制过来的文件也能直接 Ctrl+V），读不到再回落到平台内部那一份。 */
let fsFocus = { path: '', dir: false, scope: '' };
let fsKeyScope = '';   // 'fs'＝主页面文件抽屉；'ed'＝编辑器左栏；''＝别处。否则 Ctrl+C/V 不抢输入框的快捷键
/** 一个事件目标落在哪一侧的文件树里：主页面抽屉 or 编辑器左栏（目录树/改动清单）。 */
function fsSideScope(el) {
  if (!el || !el.closest) return '';
  if (el.closest('#fileSide')) return 'fs';
  if (el.closest('.edside')) return 'ed';
  return '';
}
function fsFocusSet(row, scope) {
  if (!row) return;
  fsFocus = { path: row.dataset.f || row.dataset.d || '', dir: !!row.dataset.d,
    scope: scope || fsSideScope(row) };
  $$('#fileSide .fsn.fsactive, #edTree .fsn.fsactive, #edFlat .fsn.fsactive').forEach(x => x.classList.remove('fsactive'));
  row.classList.add('fsactive');
}
// 目录树与改动清单都在「文件」抽屉里：两处点过的行都记成 Ctrl+C / Ctrl+V 的参照。
$('#fileSide').addEventListener('mousedown', (e) => {
  const row = e.target.closest('.fsn');
  if (row) fsFocusSet(row, 'fs');
});
document.addEventListener('mousedown', (e) => {
  fsKeyScope = fsSideScope(e.target);
}, true);
function fsTypingTarget(t) {
  if (!t || !t.tagName) return false;
  const tag = t.tagName.toLowerCase();
  return tag === 'input' || tag === 'textarea' || tag === 'select' || !!t.isContentEditable;
}
function fsCopyShortcut() {
  const picked = Array.from(fsSel.values());
  let list;
  if (picked.length > 1) list = picked.map(p => ({ path: p, dir: false }));
  else if (fsFocus.path && fsFocus.scope === fsKeyScope) list = [{ path: fsFocus.path, dir: fsFocus.dir }];
  if (!list || !list.length) { ahSay('先点一下目录树里的文件（或勾选几个），再按 Ctrl+C。'); return; }
  fsClipSetMany(list);
}
async function fsPasteShortcut() {
  const useFocus = fsFocus.path && fsFocus.scope === fsKeyScope;
  const toDir = useFocus
    ? (fsFocus.dir ? fsFocus.path : fsFocus.path.replace(/[\\/][^\\/]*$/, ''))
    : (fsKeyScope === 'ed' ? (gsDir() || '') : (fsRoot || selWs || ''));
  if (!toDir) { ahSay('先选一个工作区、点一下目录树里的目录，再按 Ctrl+V。'); return; }
  let sys = [];
  try {
    const r = await jget('/api/fs/clipboard-files');
    if (r && Array.isArray(r.paths)) sys = r.paths;
    if (r && r.error) ahSay('读系统剪贴板失败（' + r.error + '），改用平台内部剪贴板。');
  } catch { /* 读不到就用内部那一份 */ }
  const paths = sys.length ? sys : FSCLIP.paths.slice();
  if (!paths.length) { ahSay('剪贴板里没有文件：先复制一份文件（资源管理器或平台里都行），再按 Ctrl+V。'); return; }
  await fsPasteRequest(toDir, '「' + baseName(toDir) + '」', paths, 'ask');
}
document.addEventListener('keydown', (e) => {
  if (!(e.ctrlKey || e.metaKey) || e.altKey || e.shiftKey) return;
  const k = String(e.key || '').toLowerCase();
  if (k !== 'c' && k !== 'v') return;
  if (!fsKeyScope || fsTypingTarget(e.target) || CTX.on) return;
  const topModal = modalStack[modalStack.length - 1];
  // 快捷键归「此刻看得见的那一侧」：
  // 主页面抽屉只在没有弹层压着时吃键；编辑器左栏只在编辑层开着、且上面没再压别的弹层时吃键。
  if (fsKeyScope === 'fs' && topModal) return;
  if (fsKeyScope === 'ed') {
    const fm = $('#fileModal');
    if (!fm || fm.hidden) return;
    if (topModal && topModal.id !== 'fileModal') return;
  }
  // 点一下文件会顺手把正文编辑器打开：Ctrl+C 仍按「树里那一行」复制（编辑器里选中了文字时下面已放行给浏览器）。
  // 编辑器开着时 Ctrl+V 只在焦点落在左栏树行上才接管；正文/输入框里的粘贴由上面的 fsTypingTarget 放行。
  if (k === 'c') {
    if (topModal && topModal.id !== 'fileModal') return;
    const selectedText = String(window.getSelection ? window.getSelection().toString() : '');
    if (selectedText) return;                 // 用户选的是正文：让浏览器自己复制
    fsCopyShortcut();
    return;
  }
  if (topModal && topModal.id !== 'fileModal') return;
  e.preventDefault();                          // 文件树里的 Ctrl+V 不往输入框/页面里灌
  fsPasteShortcut();
});

/** 「在目录树中定位」：从改动清单/平铺行回到目录树，逐层展开到它所在的目录并闪一下。
 *  路径仍以当前工作区根为准；层级用 /api/fs/list 一层层取（与左键展开同一条缓存），不额外读正文。 */
async function fsLocateInTree(abs) {
  if (!abs) return;
  if (fsView !== 'tree') await fsSetView('tree');
  else if (!fsRoot) await loadFsTree();
  const root = String(fsRoot || selWs || '').replace(/[\\/]+$/, '');
  if (!root) { ahSay('还没选工作区：先在上面点一个工作区名字，再定位。'); return; }
  const na = normAbs(abs), nr = normAbs(root);
  if (na !== nr && !na.startsWith(nr + '\\') && !na.startsWith(nr + '/')) {
    ahSay('这个文件不在当前工作区的目录树里：' + abs);
    return;
  }
  const sep = root.includes('/') ? '/' : '\\';
  const rel = abs.slice(root.length).replace(/^[\\/]+/, '');
  const parts = rel.split(/[\\/]+/).filter(Boolean);
  if (!parts.length) { ahSay('这一行就是工作区根目录：' + root); return; }
  parts.pop();                                 // 最后一段是文件本身，前面才是要展开的目录
  let container = $('#fsTree'), cur = root;
  for (const part of parts) {
    cur = cur + sep + part;
    const row = fsRowIn(container, 'd', cur);
    if (!row) { ahSay('目录树里没找到这一层：' + cur + '（可能刚被删掉或改名）'); return; }
    if (!treeOpen(row)) { treeSetOpen(row, true, true); await treeEnsure(row, fsKidsLoad); }
    const kids = treeKidsOf(row);
    if (!kids) { ahSay('这一层没能展开：' + cur); return; }
    container = kids;
  }
  const row = fsRowIn(container, 'f', abs) || fsRowIn(container, 'd', abs);
  if (!row) { ahSay('目录树里没找到「' + baseName(abs) + '」（可能刚被删掉或改名）'); return; }
  row.scrollIntoView({ block: 'center', behavior: 'smooth' });
  fsFocusSet(row);
  row.classList.add('fslocate');
  setTimeout(() => row.classList.remove('fslocate'), 2600);
}
/** 在这一层的直接子行里按 data-f / data-d 找一行（不递归到还没展开的层）。 */
function fsRowIn(container, attr, abs) {
  if (!container) return null;
  const want = normAbs(abs);
  for (const el of container.children) {
    if (!el.classList || !el.classList.contains('fsn')) continue;
    const v = el.dataset[attr];
    if (v && normAbs(v) === want) return el;
  }
  return null;
}

/* ---------- 设置编码格式（右键文件/文件夹 → 预演 → 确认转换） ----------
   两步是硬要求：预演只读、逐份列出「从什么编码到什么编码」；确认后才写盘。
   文件夹＝递归处理其下的文本文件，构建产物与版本库内部不进；源编码对文件夹逐份自动识别。
   单文件可以让用户手动指定源编码（自动识别不准时用），并显示一段按源编码解出来的样例。 */
const ENC = { path: '', dir: false, ws: '', target: 'UTF-8', source: 'auto',
  preview: null, sig: '', busy: false, seq: 0 };
function encOpen(abs, dir) {
  ENC.path = abs; ENC.dir = !!dir; ENC.ws = selWs || '';
  ENC.preview = null; ENC.sig = ''; ENC.busy = false; ENC.seq++;
  $('#encSub').textContent = (dir ? '文件夹 · ' : '文件 · ') + abs;
  $('#encSub').title = abs;
  $('#encTarget').value = 'UTF-8';
  $('#encSrc').value = 'auto';
  $('#encSrcWrap').hidden = !!dir;
  $('#encHint').textContent = dir
    ? '递归处理这个文件夹下的文本文件：target、build、node_modules、.git/.svn 内部不进。先预演，确认后才写盘。'
    : '只转换这一份。先预演看样例；自动识别不对就在「源编码」里手动指定，再预演一次。确认后才写盘。';
  $('#encSum').className = 'box info';
  $('#encSum').textContent = '正在预演…';
  $('#encList').innerHTML = '';
  $('#encErr').hidden = true;
  $('#encApply').disabled = true;
  $('#encPreviewBtn').disabled = false;
  $('#encPreviewBtn').textContent = '预演';
  showModal($('#encModal'));
  encPreview();
}
/** 选项改过就先作废旧清单：不拿旧预演的 mtime 去写新选项的结果。 */
function encStale() {
  if (!ENC.preview && !ENC.sig) return;
  ENC.preview = null; ENC.sig = '';
  $('#encApply').disabled = true;
  $('#encSum').className = 'box warn';
  $('#encSum').textContent = '编码选项改过了：先点「预演」看一眼新清单，再转换。';
  $('#encList').innerHTML = '';
}
let encPrevTimer = 0;
function encOptionChanged() {
  encStale();
  clearTimeout(encPrevTimer);
  encPrevTimer = setTimeout(() => {
    if (!$('#encModal').hidden && !ENC.busy) encPreview();
  }, 180);
}
async function encPreview() {
  if (ENC.busy) return;
  const target = $('#encTarget').value;
  const source = ENC.dir ? 'auto' : $('#encSrc').value;
  const seq = ++ENC.seq;
  ENC.busy = true;
  const btn = $('#encPreviewBtn');
  btn.disabled = true; btn.textContent = '预演中…';
  $('#encErr').hidden = true;
  let r;
  try {
    r = await jpost('/api/fs/encoding/preview',
      { path: ENC.path, target, source, workspace: ENC.ws });
  } catch (e) {
    r = { error: '预演请求没发出去：' + ((e && e.message) || e) };
  } finally {
    ENC.busy = false;
    btn.disabled = false; btn.textContent = '重新预演';
  }
  if (seq !== ENC.seq || $('#encModal').hidden) return;   // 选项又变了 / 框关了：这一发作废
  ENC.target = target; ENC.source = source;
  if (!r || r.error) {
    ENC.preview = null; ENC.sig = '';
    $('#encSum').className = 'box err';
    $('#encSum').textContent = '预演失败：' + ((r && r.error) || '后端没给原因');
    $('#encList').innerHTML = '';
    $('#encApply').disabled = true;
    return;
  }
  ENC.preview = r;
  ENC.sig = target + '|' + source;
  const files = r.files || [];
  const conv = files.filter(x => x.action === 'convert');
  const sample = (files[0] && files[0].sample) ? files[0].sample : '';
  $('#encSum').className = 'box info';
  $('#encSum').innerHTML = `目标 <b>${esc(r.target)}</b> · ${r.kind === 'dir' ? '文件夹' : '文件'} · `
    + `共 ${r.total} 份：可转换 <b>${r.convertible}</b> 份，跳过 ${r.skipped} 份`
    + (r.truncated ? '（文件太多，只列了前 ' + files.length + ' 份）' : '')
    + (r.note ? `<div class="muted small">${esc(r.note)}</div>` : '')
    + (sample ? `<pre class="encsample" title="按「源编码」解出来的开头一段；看着是乱码就换源编码再预演">${esc(sample)}</pre>` : '');
  const rows = files.slice(0, 300).map(x => {
    const ok = x.action === 'convert';
    return `<div class="encrow ${ok ? '' : 'skip'}" title="${escA(x.path)}">`
      + `<span class="nm">${esc(x.name || x.path)}</span>`
      + `<span class="enc">${ok ? esc((x.from || '?') + ' → ' + (x.to || r.target)) : esc(x.reason || '跳过')}</span></div>`;
  }).join('');
  const tail = files.length > 300
    ? `<div class="encrow skip"><span class="nm">还有 ${files.length - 300} 份没有列出来（都包含在这次预演里）</span></div>` : '';
  $('#encList').innerHTML = rows + tail;
  $('#encApply').disabled = conv.length === 0;
  $('#encApply').title = conv.length
    ? `把上面 ${conv.length} 份可转换的文件真正写盘（预演之后又被改过的那一份会拒写）`
    : '没有可转换的文件：已经是目标编码，或都被跳过了';
}
async function encApply() {
  if (ENC.busy || !ENC.preview) return;
  const target = $('#encTarget').value;
  const source = ENC.dir ? 'auto' : $('#encSrc').value;
  if (target + '|' + source !== ENC.sig) { encStale(); return; }
  const items = (ENC.preview.files || []).filter(x => x.action === 'convert')
    .map(x => ({ path: x.path, mtime: x.mtime }));
  if (!items.length) { ahSay('没有可转换的文件。'); return; }
  ENC.busy = true;
  const btn = $('#encApply');
  btn.disabled = true; btn.textContent = '转换中…';
  $('#encErr').hidden = true;
  let r;
  try {
    r = await jpost('/api/fs/encoding/apply', { items, target, source, workspace: ENC.ws }, riskHdr('fs.encoding'));
  } catch (e) {
    r = { error: '转换请求没发出去：' + ((e && e.message) || e) };
  } finally {
    ENC.busy = false; btn.textContent = '开始转换';
  }
  if (!r || r.error) {
    $('#encErr').hidden = false;
    $('#encErr').textContent = '转换失败：' + ((r && r.error) || '后端没给原因');
    btn.disabled = false;
    return;
  }
  const results = r.results || [];
  const ok = results.filter(x => x.ok);
  const bad = results.filter(x => !x.ok);
  $('#encSum').className = ok.length ? 'box info' : 'box err';
  $('#encSum').innerHTML = `转换完成：成功 <b>${ok.length}</b> 份`
    + (bad.length ? `，失败 ${bad.length} 份` : '')
    + `<div class="muted small">${esc(r.note || '')}</div>`;
  $('#encList').innerHTML = results.map(x => x.ok
    ? `<div class="encrow"><span class="nm">${esc(baseName(x.path || ''))}</span>`
      + `<span class="enc">已转成 ${esc(x.to || r.target)} · ${x.bytes || 0} 字节</span></div>`
    : `<div class="encrow skip"><span class="nm">${esc(baseName(x.path || ''))}</span>`
      + `<span class="enc">${esc(x.error || '没写')}</span></div>`).join('');
  $('#encApply').disabled = true;
  $('#encApply').title = '这一轮已经执行完；要再转别的，改选项重新预演';
  ENC.preview = null; ENC.sig = '';
  if (ok.length) vcsTreesReload();
}
$('#encPreviewBtn').onclick = encPreview;
$('#encApply').onclick = encApply;
$('#encClose').onclick = () => { if (!ENC.busy) hideModal($('#encModal')); };
$('#encTarget').onchange = encOptionChanged;
$('#encSrc').onchange = encOptionChanged;
/** 重命名：先问名字，再交给后端判闸；成功就把两棵树与清单一起作废重画，失败把原话念出来。
 *  这一条会改盘上的文件名，所以不做批量、不做跨目录——一次一个，回执一句一句念。 */
async function ctxRename(abs, cur, dir) {
  const to = await ahPrompt((dir ? '把这个文件夹改成什么名字' : '把这个文件改成什么名字')
    + '（只能是一个名字，不能带路径；同名不覆盖）', cur);
  if (to == null) return;
  const t = to.trim();
  if (!t) { ahSay('新名字是空的，没有改名。'); return; }
  if (t === cur) { ahSay('新名字和原来一样，没有改名。'); return; }
  let r;
  try { r = await jpost('/api/fs/rename', { path: abs, to: t }, riskHdr('fs.rename')); }
  catch (e) { ahSay('改名请求没发出去：' + ((e && e.message) || e)); return; }
  if (!r || r.error) { ahSay('没改成：' + ((r && r.error) || '后端没给原因')); return; }
  // 旧名字那一页要是还开在编辑器里，标签页上的路径就成了死链：明说一句，不悄悄留着骗人。
  const tab = ED.tabs.find(x => normAbs(x.path) === normAbs(abs));
  vcsTreesReload();
  ahSay('已改名 ' + cur + ' → ' + t + (tab ? '（这一条还开在编辑器标签页里，那一页指的是旧名字，'
    + '要接着看就在新名字的树上再点一次）' : '') + ' · ' + (r.note || ''));
}
/** 会话树那一行：号能拷、结果能看；改名/删除/导出/立即重读在行尾 ⋯ 菜单里（第九十八批）。 */
function ctxSessMenu(e, row) {
  const id = row.dataset.id || '';
  const title = String((row.querySelector('.t') || {}).textContent || '').trim();
  ctxMenuShow([
    { label: '复制会话号', title: id, run: () => ctxCopy(id, '会话号已复制') },
    { label: '复制会话标题', run: () => ctxCopy(title, '标题已复制') },
    { label: '打开这条会话', title: '与左键点这一行同一条路', run: () => openSession(id) },
    { label: '按会话号看结果', title: '弹那扇可拖可拽的小窗，列出这条会话名下的每一轮（只读库）',
      run: () => { $('#resQid').value = id; resLookUp(id); } },
    { label: '改名 / 删除 / 立即重读', disabled: true,
      title: '这几件在行尾 ⋯ 菜单里（鼠标移到这一行右边那枚 ⋯ 上点开就是）；删除会先摊开预演清单' },
  ], e.clientX, e.clientY, {});
}
/** 交付物结构图上的节点：那份图是从 Markdown 文字里 parse 出来的（treeParse），节点只有名字与说明，
 *  没有真实路径——所以这里只给复制，不给「绝对路径／删除」那种要落到盘上的动作（给了就是假话）。 */
function ctxAtreeMenu(e, nd) {
  const nm = String((nd.querySelector('.nm') || {}).textContent || '').trim();
  const de = String((nd.querySelector('.de') || {}).textContent || '').trim();
  ctxMenuShow([
    { label: '复制节点名', run: () => ctxCopy(nm, '节点名已复制') },
    { label: '复制节点名与说明', disabled: !de, run: () => ctxCopy(nm + (de ? ' — ' + de : ''), '整行已复制') },
    { label: '绝对路径 / 重命名 / 删除', disabled: true,
      title: '这棵树是把正文里的结构图（文字画的）画成节点，节点只有名字与说明，不是磁盘上的文件——'
        + '要落到盘上的动作这里一个都给不出。真正的文件在「文件」抽屉与编辑器左栏那两棵树里。' },
  ], e.clientX, e.clientY, {});
}
function closeTopModal() {
  const top = modalStack[modalStack.length - 1];
  if (!top) return;
  // 删除请求还在路上：Esc 也不许关，不然逐条回执和「接着切分支」都看不到了
  if (top.id === 'fsDelModal' && FSDEL.busy) return;
  if (top.id === 'delModal' && delCtx.busy) return;
  // 拉取同理：命令还在跑就把层关掉，回执就没人念了（盘上的文件照样会被改掉）
  if (top.id === 'upModal' && UP.busy) return;
  // Maven 更甚：这一跑可能是几分钟的构建，Esc 一按层就没了，用户既看不到回执、也找不回取消按钮
  if (top.id === 'mvnModal' && MVN.busy) return;
  if (top.id === 'vcModal' && vcCtx.busy) return;
  // 批量替换正在落盘：Esc 不许关层——回执没人看等于白跑（盘上的文件照样会被改掉）
  if (top.id === 'edRepModal' && EDR.busy) return;
  // 编辑器那一层的 Esc＝收进右下角（第三十二批，方案 A+C）。
  // 这一层已经不是整屏遮罩了：窗口开着主页面照样点得着，所以「非关掉才能去干别的」这个前提没了，
  // Esc 再顺手把整批标签页丢掉就成了多余的破坏——收起是可还原的，光标／折叠／滚到哪儿全留着。
  // 「真放下这一批」的两个入口都还在：底部的「关闭」，以及胶囊上那枚 ×，全都带没保存的确认。
  // （头部原来还有一枚「关闭全部」，跟「关闭」挂的是同一段代码，第三十三批并成一枚。）
  if (top.id === 'fileModal') { edMinimize(); return; }
  hideModal(top);
}

/* 删除确认弹层（会话 / 工作区共用一套）。
   两段式：打开时先 GET 预演，把「删下去会动到哪些文件、多大」摊开给人看，再让他选要不要连带删磁盘。
   默认不勾——不勾就是今天的老行为（只删记录，档案留着）。
   预演失败（比如后端说围栏里有越界项）时确认按钮直接禁用，绝不让人在没看清清单的情况下删。 */
const delCtx = { kind: '', id: '', plan: null, loading: false, busy: false, seq: 0, registered: true, note: '' };
async function openDelModal(kind, id, title, sub) {
  const my = ++delCtx.seq;
  delCtx.kind = kind; delCtx.id = id; delCtx.plan = null; delCtx.loading = true; delCtx.busy = false;
  delCtx.registered = true; delCtx.note = '';
  $('#delTitle').textContent = title;
  $('#delSub').textContent = sub || '';
  $('#delErr').hidden = true;
  $('#delFiles').checked = false;
  $('#delPlan').innerHTML = '<b>预演中…</b><div class="hint">正在数这条下面的任务、运行档案、patch 与工作树。</div>';
  $('#delGo').disabled = true;
  // 「未登记目录」这一组没有登记行可删：只能连它名下的会话与轮次一起删，勾选项对它没意义
  const forced = kind === 'wspath';
  const box = $('#delFiles').closest('label') || $('#delFiles').parentElement;
  box.hidden = false;
  $('#delFiles').disabled = false;
  showModal($('#delModal'));
  const u = kind === 'session'
    ? '/api/sessions/' + encodeURIComponent(id) + '/purge-preview'
    : kind === 'wspath'
      ? '/api/workspaces/by-path/preview?path=' + encodeURIComponent(id)
      : '/api/workspaces/' + encodeURIComponent(id) + '/purge-preview';
  let r;
  try { r = await jget(u); } catch (e) { r = { error: '预演请求失败：' + e.message }; }
  if (my !== delCtx.seq || $('#delModal').hidden) return;
  delCtx.loading = false;
  if (r.error) {
    $('#delPlan').className = 'box err';
    $('#delPlan').innerHTML = '<b>预演没成功，确认按钮已禁用。</b><div class="raw">' + esc(r.error) + '</div>';
    return;
  }
  delCtx.plan = r.plan || r.preview || r;
  delCtx.registered = r.registered !== false;
  delCtx.note = r.note || '';
  if (forced && delCtx.registered === false) {
    $('#delFiles').checked = true;
    $('#delFiles').disabled = true;
    // 这一组没有「登记行」可退，所以勾子中不得改。原来这里想整行藏掉，可样式给 .chk 定了 display，
    // hidden 属性压不住——行还挂在原处却没人说明它为什么点不动。改成看得见、并当场说清。
    box.querySelector('.faname').textContent = '这一组没有登记行可退：运行档案必须连带删除（这里改不了）';
  } else {
    $('#delFiles').disabled = false;
    box.querySelector('.faname').textContent = '连同磁盘上平台生成的档案一起删除';
  }
  renderDelPlan();
}
function renderDelPlan() {
  const p = delCtx.plan; if (!p) return;
  const withFiles = $('#delFiles').checked;
  const tg = p.targets || [];
  const shown = tg.slice(0, 8);
  $('#delPlan').className = 'box ' + (p.refused ? 'err' : 'info');
  $('#delPlan').innerHTML = '<b>会删掉的记录与文件</b>'
    + `<div class="hint">任务 <b>${p.tasks || 0}</b> 条 · 磁盘 ${tg.length} 项 · 约 <b>${esc(p.human || '—')}</b>`
    + `（${p.files || 0} 个文件）${p.truncated ? ' · 数量过大只算了前面一部分' : ''}</div>`
    + (shown.length ? '<div class="raw">' + shown.map(x =>
        `${esc(x.kind || '档案')}｜${esc(x.path)}｜${esc(x.human || '')}${x.inside ? '' : '｜⚠ 不在平台目录内'}`
      ).join('\n') + (tg.length > shown.length ? `\n…另有 ${tg.length - shown.length} 项未列出` : '') + '</div>' : '<div class="hint">这条下面没有落过盘的文件。</div>')
    + '<div class="hint">' + (withFiles
        ? '<b>勾上了</b>：上面这些文件会真的删掉，不可恢复。你工作区里的工程目录不在其中。'
        : '<b>没勾</b>：只删记录，上面这些文件留在磁盘上（占的空间随时能再清）。') + '</div>'
    + (p.refused ? `<div class="hint">⚠ 预演发现 ${p.refused} 个路径不在平台目录范围内，已禁止删除，请人工核对。</div>` : '')
    + (delCtx.note ? `<div class="hint">${esc(delCtx.note)}</div>` : '')
    + `<div class="hint">允许删除的范围（围栏）：${(p.fence || []).map(esc).join(' · ')}</div>`;
  $('#delGo').disabled = !!p.refused || delCtx.loading || delCtx.busy;
}
$('#delFiles').onchange = renderDelPlan;
$('#delClose').onclick = () => { if (!delCtx.busy) hideModal($('#delModal')); };
$('#delGo').onclick = async () => {
  const p = delCtx.plan; if (!p || delCtx.busy) return;
  const my = delCtx.seq, kind = delCtx.kind, id = delCtx.id;
  const withFiles = $('#delFiles').checked;
  delCtx.busy = true;
  $('#delGo').disabled = true;
  const q = kind === 'wspath'
    ? '?path=' + encodeURIComponent(id) + '&confirm=true'
    : '?purgeFiles=' + (withFiles ? 'true' : 'false') + (withFiles ? '&confirm=true' : '');
  const u = kind === 'session'
    ? '/api/sessions/' + encodeURIComponent(id) + q
    : kind === 'wspath'
      ? '/api/workspaces/by-path' + q
      : '/api/workspaces/' + encodeURIComponent(id) + q;
  let r;
  const delScope = kind === 'session' ? 'sessions.delete' : 'workspaces.delete';
  try { r = await jdel(u, riskHdr(delScope)); } catch (e) { r = { error: '删除请求失败：' + e.message }; }
  if (my !== delCtx.seq || $('#delModal').hidden) return;
  delCtx.busy = false;
  const err = $('#delErr');
  if (r.error) { err.textContent = r.error; err.hidden = false; renderDelPlan(); return; }
  hideModal($('#delModal'));
  if (kind === 'session' || kind === 'wspath') {
    askCtx = null; livePrClose(); memEditing = false;
    if (kind === 'wspath' && selWs === id) { selWs = null; selSession = null; }
    renderSessEmpty(); await loadSessions();
    if (my === delCtx.seq) refreshTasks();
  } else {
    await loadWorkspaces(view === 'workspaces');
  }
};

/* 添加工作区弹层 */
function openWsModal(prefill) {
  $('#wsErr').hidden = true;
  $('#wsName').value = ''; $('#wsNote').value = '';
  $('#wsPath').value = prefill || tempDir || '';
  $('#wsCo').value = ''; $('#wsUrl').value = ''; $('#wsBranch').value = ''; $('#wsDepth').value = '';
  wsCoSync(); wsCoOut('');
  $('#wsCheck').textContent = '填好路径后会立刻做一次体检（是否 git 仓库 / 分支 / 有无未提交改动）。';
  showModal($('#wsModal'));
  if (!$('#wsPath').value) $('#wsName').focus(); else wsCheck();
}
async function wsCheck() {
  const p = $('#wsPath').value.trim();
  if (!p) { $('#wsCheck').textContent = '还没填路径。'; return; }
  $('#wsCheck').textContent = '体检中…';
  try {
    const s = await jget('/api/fs/stat?path=' + encodeURIComponent(p));
    if (s.error) { $('#wsCheck').textContent = s.error; return; }
    const co = $('#wsCo').value;
    $('#wsCheck').textContent = !s.exists
      ? (co ? '✓ 目录还不存在：保存时会先建目录，再把代码签出到这里。' : '✓ 目录还不存在：保存时会先把它建出来（只建空目录）。')
      : s.entries && co ? `✗ 目录里已经有 ${s.entries} 项，不能在里面签出（平台不在有内容的目录里签出；换个新路径，或把「签出」改回「不签出」直接登记）。`
      : `✓ ${vcsPhrase(s)} · ${s.entries} 项 · 任务跑完自动生成 diff 交付物`;
  } catch (e) { $('#wsCheck').textContent = '体检失败：' + e.message; }
}
function wsCoSync() {
  const co = $('#wsCo').value;
  $('#wsCoBox').hidden = !co;
  $('#wsBranchLbl').textContent = co === 'svn' ? '版本号（可空）' : '分支 / 标签（可空）';
  $('#wsBranch').placeholder = co === 'svn' ? '例：12345' : '例：dev';
  $('#wsDepthBox').hidden = co !== 'git';
  $('#wsSave').textContent = co ? '建目录、签出并登记' : '登记工作区';
}
function wsCoOut(text) {
  const el = $('#wsCoOut');
  el.textContent = text || '';
  el.hidden = !text;
}
$('#wsCo').onchange = () => { wsCoSync(); wsCheck(); };
$('#wsAdd').onclick = () => openWsModal('');
$('#wsStat').onclick = () => loadWorkspaces(true);
$('#wsPath').oninput = wsCheck;
$('#wsClose').onclick = () => hideModal($('#wsModal'));
$('#wsBrowse').onclick = () => openDir('ws', $('#wsPath').value.trim());
$('#wsSave').onclick = async () => {
  const err = $('#wsErr'); err.hidden = true;
  const path = $('#wsPath').value.trim(), co = $('#wsCo').value;
  const body = { name: $('#wsName').value.trim(), path, note: $('#wsNote').value.trim() };
  if (!body.path) { err.textContent = '目录不能为空（可以先点「浏览…」选一个，或直接填一个还不存在的路径）'; err.hidden = false; return; }
  const btn = $('#wsSave');
  btn.disabled = true;
  try {
    // 目录不存在就先建（只建目录）
    let st = null;
    try { st = await jget('/api/fs/stat?path=' + encodeURIComponent(path)); } catch { /* 下面按不存在处理 */ }
    if (!st || st.error || !st.exists) {
      const mk = await jpost('/api/fs/mkdir', { path });
      if (mk.error) { err.textContent = '目录建不出来：' + mk.error; err.hidden = false; return; }
    }
    if (co) {
      // 签出是异步任务：轮询到结束，输出尾巴边等边看；失败就把原话留在弹层里，目录原样留着由你定夺
      const named = $('#wsBranch').value.trim();   // 同一个输入框：git 是分支/标签，svn 是版本号
      const r0 = await jpost('/api/vcs/clone', {
        dir: path, kind: co, url: $('#wsUrl').value.trim(),
        branch: co === 'git' ? named : '', revision: co === 'svn' ? named : '', depth: $('#wsDepth').value.trim() });
      if (r0.error) { err.textContent = r0.error; err.hidden = false; return; }
      let r = r0;
      while (r.state === 'running') {
        await new Promise(res => setTimeout(res, 1500));
        const secs = Math.round((Date.now() - r.startedAt) / 1000);
        wsCoOut(`签出中… 已等 ${secs} 秒，目录里已有 ${r.entries || 0} 项\n${r.output || ''}`);
        try { r = await jget('/api/vcs/clone/' + encodeURIComponent(r.id)); } catch { /* 网络抖一下，下一轮再看 */ }
      }
      wsCoOut(r.output || '');
      if (r.state !== 'ok') {
        err.textContent = `签出没成功（${r.timedOut ? '超过 60 分钟被收掉' : '退出码 ' + r.exitCode}）。上面是 git / svn 的原话；`
          + '目录里可能只有签了一半的内容，要重来就先清空它。需要输密码的仓库请先在终端里签出过一次，或者用 ssh 地址。';
        err.hidden = false;
        return;
      }
      wsCoOut('签出完成。\n' + (r.output || ''));
    }
    const r = await jpost('/api/workspaces', body);
    if (r.error) { err.textContent = r.error; err.hidden = false; return; }
    hideModal($('#wsModal'));
    await loadWorkspaces(view === 'workspaces');
  } finally { btn.disabled = false; }
};

/* ================= 会话：一个工作区下的连续对话（三层记忆） ================= */
let sessTree = [], selSession = null, selWs = '', sessDetail = null, askCtx = null, memEditing = false;

function agentOptions(sel, keep) {
  const k = keep || '';
  const on = agents.filter(a => a.enabled);
  // 停用项不再摆进下拉（下拉里只留现在能用的）。唯一的例外是「当前就绑着这一家」：
  // 这时必须留这一行并选中，否则下拉会显示成另一家，等于对这条会话/任务撒谎；
  // 旁边那枚「已停用」药丸（syncSAgentOff）会说清后果与去哪儿启用。
  const offKeep = k && on.every(a => a.id !== k) ? agents.find(a => a.id === k && !a.enabled) : null;
  sel.innerHTML = '<option value="">（平台自动路由）</option>'
    + on.map(a =>
        `<option value="${esc(a.id)}">${esc(a.name)} · ${esc(a.costTier)}${a.writer ? ' · 平台落盘' : (a.fileAccess ? '' : ' · 无文件能力')}</option>`).join('')
    + (offKeep
      ? `<option value="${esc(offKeep.id)}" disabled>${esc(offKeep.name)}（已停用 · 到「Agents」页点启用）</option>`
      : '');
  sel.value = offKeep ? offKeep.id : k;
  if (sel.selectedIndex < 0) sel.value = '';
}

/* 会话页那家绑定的通道若已停用，当场挂一枚恒显的灰药丸说清后果与出路。
   为什么不只靠下拉里的灰字：浏览器把置灰项选中时的样子不当尺子，而且「这行灰了」不等于「现在发的这条会失败」。
   顶栏每 10 秒重画（refreshHeader → renderAgentSelect）会重新同步一次，所以「Agents」页点了「停用」，会话页这里跟着变。 */
function syncSAgentOff() {
  const el = $('#sAgentOff');
  if (!el) return;
  const id = $('#sAgent').value || '';
  const a = agents.find(x => x.id === id);
  const off = !!a && !a.enabled;
  el.hidden = !off;
  if (off) {
    el.textContent = `「${a.name}」已停用`;
    el.title = '这条会话绑的就是这一家，它暂时不在下发名单里：现在发消息会失败并报「路由找不到可用 Agent」。'
      + '到「Agents」页＝Agent 注册表点同一行的「启用」，或在这里换一家——改了就对后续提问生效。';
  }
}

/* 工作区分组的折叠状态。为什么要折叠：一个工作区下可以有很多条会话，几个工作区一叠加，
   左边全展开就是一片认不出边的列表。记在 localStorage 里，刷新后还是你上次收/展的样子。 */
let wsFolded = new Set();
try { wsFolded = new Set(JSON.parse(localStorage.getItem('ah.wsFolded') || '[]')); } catch (e) { wsFolded = new Set(); }
function saveFolded() {
  try { localStorage.setItem('ah.wsFolded', JSON.stringify([...wsFolded])); } catch (e) { /* 隐私模式写不进，不影响功能 */ }
}
/** 从「工作区」页跳过来时置 true：渲染完把那一个工作区滚到视野里，不用再自己翻。 */
let wsFocusPending = false;
/** 路径比较：工作区页给的是原样路径，会话树给的是后端归一化过的，直接 === 会把同一个目录判成两个。 */
function samePath(a, b) {
  const n = s => String(s || '').replace(/[\\/]+/g, '/').replace(/\/+$/, '').toLowerCase();
  return n(a) === n(b);
}

async function loadSessions() {
  try { sessTree = await jget('/api/sessions/tree'); }
  catch (e) { $('#sessTree').innerHTML = '<div class="err">会话读取失败：' + esc(e.message) + '</div>'; return; }
  // 落点路径换成树里那一份写法（同一个目录可能有 D:\x 与 D:/x 两种来路），
  // 否则上面选中的工作区在下面的分组高亮与「+ 新会话」里会认不出来。
  const prev = selWs;
  const hit = sessTree.find(g => samePath(g.path, selWs));
  // 深链接（#/session/xxx）进来时还没选落点：默认落点跟这条会话所在的分组走，
  // 不跟「第一个分组」走。否则 wsSet 会顺手把这一组的第一条会话打开，跟要打开的那条抢。
  const want = !selWs && selSession ? sessTree.find(g => g.sessions.some(s => s.id === selSession)) : null;
  if (hit) selWs = hit.path;
  else if (!selWs && sessTree.length) selWs = want ? want.path : sessTree[0].path;   // want 可能本来就是「不绑定目录」那一组，别被 || 顶成第一个分组
  // 落点真的换了（含首次进页面时按第一个分组给的默认值）：一律走 wsSet 这一个入口。
  // 以前这里只给 selWs 赋值，于是分组已经高亮成默认工作区了，顶栏搜索还写着「先选工作区」、
  // 文件抽屉还写着「（还没选中工作区）」——同一个落点三处各说一套。
  // 没换就不走：换一次范围会按记忆重装一次，隐私模式下那份记忆存不住，反复重装会丢掉本次页面里刚勾的。
  if (!prev ? !!selWs : !samePath(prev, selWs)) wsSet(selWs);
  else if (!selWs && !sessTree.length) wsSet('');   // 一条分组都没有：下拉、搜索取用的落点、文件树一起回到「先选工作区」
  else if (prev !== selWs) wsSelectSync(selWs);     // 只是 D:\x 与 D:/x 的写法归一：下拉跟着树里的写法走
  renderSessTree();
  if (selSession) openSession(selSession); else renderSessEmpty();
}
function renderSessEmpty() {
  sessDetail = null;
  $('#sessBar').hidden = true;
  $('#sessTitle').textContent = '会话';
  const sc = $('#sessCopy');
  if (sc) { sc.hidden = true; sc.textContent = '会话号'; sc.dataset.copysid = ''; sc.onclick = null; }
  $('#sessErr').hidden = true;
  $('#sessMsgs').innerHTML = '<div class="muted">还没有选中会话。左边点一条接着问，或点上面「+ 新会话」在这个工作区下开一条新的。</div>';
  // 空档要把「为什么这一档没内容」写在脸上：以前只有一行灰字，用户读成「记忆没了」
  // （实测就是这一条被报上来——后端那 6 层一条没丢，是这一档没选中会话所以不渲染）。
  $('#memPanel').innerHTML = `<div class="muted">没选中会话，所以这里不列那几层——<b>不是记忆被清了</b>：
    左边点一条会话，六层（全局规范／工作区记忆／会话摘要／最近对话原文／上一轮断点／新问题）各带多少字当场列出来。</div>
    <div class="muted small">当前落点：<b>${esc(baseName(selWs) || '（不绑定目录）')}</b>
      ${selWs ? `<span class="muted small">（${esc(selWs)}）</span>` : ''}
      · 这个工作区有没有写长期记忆：${wsMemKnown(selWs)}。工作区那层在「工作区」页那张卡上改，平台不会自动动它。</div>`;
  // 未选中会话时这两个下拉不能是空白框（截图实测：看不出这是选什么的、默认走哪家）。
  // 灰掉但照样列出默认值：改通道要作用在「某一条会话」上，没选中时点了也没处落。
  agentOptions($('#sAgent'), '');
  $('#sAgent').disabled = true;
  syncSAgentOff();
  fillModelSelect('#sModel', '', '', '#sModelHint', true);
  fillModeSelect('', '');
  // 这行以前不清：从「工作区」点「去会话」进来，它还挂着上一条打开过的会话属于哪个目录，
  // 看着像"我已经在目标工作区了"，于是问题问进了别的会话。改成恒显"下一句会落到哪"。
  proseSplit($('#sessMeta'), '', `未选中会话 · 「+ 新会话」会开在：<b>${esc(selWs || '（不绑定目录 · 纯对话）')}</b>
    <span class="muted">（左边点一个工作区名字换落点；点某条会话则是接着那条问）</span>`);
}
function renderSessTree() {
  const box = $('#sessTree');
  if (!sessTree.length) {
    box.innerHTML = '<div class="muted">还没有会话。去「工作台」发一条指令，或点上面「+ 新会话」——只要有过对话，它所属的工作区就会一直出现在这里。</div>';
    return;
  }
  box.innerHTML = sessTree.map(g => {
    const folded = wsFolded.has(g.path);
    // 侧栏精简（用户点单「工作区信息和会话信息都保留一个标题，其余做成 tips，按钮不能省」）：
    // 屏上只留工作区名字，路径/会话条数/未登记/记忆药丸全进 .wsi 的悬停提示（DOM 还在，由 #sessTree.lean 的样式收起）。
    const gTips = [g.name,
      g.registered ? '' : '未登记：这个目录没登记成工作区，但只要有过对话就照样列在这里',
      g.memory ? '有工作区记忆：每次任务原文带上' : '',
      '路径：' + (g.path || '（不绑定目录 · 纯对话）'),
      `${g.sessions.length} 会话 · ${g.msgTotal} 条${folded ? ' · 已收起' : ''}`].filter(Boolean).join('\n');
    return `
    <div class="wsg ${selWs === g.path ? 'on' : ''} ${folded ? 'folded' : ''}" data-ws="${esc(g.path)}">
      <button class="fold" data-fold="${esc(g.path)}"
        title="${folded ? '展开：列出这个工作区下的会话' : '收起：把这个工作区下的会话折起来（只影响这一组，别的组不动）'}">${folded ? '▸' : '▾'}</button>
      <div class="wsi" title="${escA(gTips)}">
        <div class="n"><b>${esc(g.name)}</b>
          ${g.registered ? '' : '<span class="pill" title="这个目录没登记成工作区，但只要有过对话就照样列在这里">未登记</span>'}
          ${g.memory ? `<span class="pill free" title="这个工作区有你写的长期记忆，每次任务原文带上">有工作区记忆</span>` : ''}
        </div>
        <div class="p" title="${esc(g.path)}">${esc(g.path || '（不绑定目录 · 纯对话）')}</div>
        <div class="cnt">${g.sessions.length} 会话 · ${g.msgTotal} 条${folded ? ' · 已收起' : ''}</div>
      </div>
      <button class="ghost mini wact" data-newws="${esc(g.path)}" data-ic="＋" aria-label="新会话"
        title="新会话：就在这个工作区开一条空白新会话并切过去（不用先点工作区再点上面的按钮）">+ 新会话</button>
      ${g.registered && g.workspaceId ? `<button class="ghost mini wact" data-wshide="${esc(g.workspaceId)}" data-ic="◐" aria-label="隐藏"
        title="隐藏这个工作区：会话页侧栏与顶栏下拉不再列它，名下的会话跟着收着（登记、记忆、会话与档案一条不动，随时可回）。
        想让它回来：去「工作区」页点那一条的「恢复显示」。">藏</button>` : ''}
      <button class="ghost mini wact" data-wsdel="${esc(g.path)}" data-ic="🗑" aria-label="删除"
        title="${g.registered
          ? '删除：删掉这个工作区的登记，默认只删登记行，勾上「连带删除」才会删它名下的轮次与运行档案'
          : '删除：这个目录没登记成工作区（只是在这里跑过对话），所以没有「只删登记」可退——删它就是删掉它名下的会话与轮次，连运行档案。先给你看预演清单再动手，工程目录本身不动。'}">删</button>
    </div>
    ${folded ? '' : g.sessions.map(s => {
      // 会话行同理：屏上只留标题；条数/通道/时间/可写档/模型/会话号全进这一行的悬停提示
      const sTips = [s.title || '新会话',
        `会话号 ${s.id} · ${s.msgCount} 条 · ${fmtT(s.updatedAt)}`,
        '通道：' + (s.agentId || '自动路由'),
        s.allowWrite ? (channelWriteOk(s.agentId) === false
          ? '可写·仅对话：这条会话默认勾了「允许改文件」，但它绑的是纯对话通道（fileAccess=false），下一轮也只会回文本，不会动文件'
          : '可写：这条会话的默认档勾了「允许改文件」，且绑的通道确实有文件能力') : '',
        s.model ? '模型：' + s.model : '',
        '点开接着问（记忆只在会话内串，换一条就是新对话）'].filter(Boolean).join('\n');
      return `
      <div class="srow ${s.id === selSession ? 'sel' : ''}" data-s="${esc(s.id)}" data-id="${esc(s.id)}"
        title="${escA(sTips)}">
        <div class="t">${esc(s.title || '新会话')}</div>
        <div class="m"><span>${s.msgCount} 条</span><span>${esc(s.agentId || '自动路由')}</span><span>${fmtT(s.updatedAt)}</span>
          ${s.allowWrite ? (channelWriteOk(s.agentId) === false
            ? '<span class="pill nofile" title="这条会话默认勾了「允许改文件」，但它绑的是纯对话通道（fileAccess=false）：下一轮也只会回文本，不会动文件">可写·仅对话</span>'
            : '<span class="pill write" title="这条会话的默认档：勾了「允许改文件」，且绑的通道确实有文件能力">可写</span>') : ''}${s.model ? `<span class="pill">${esc(s.model)}</span>` : ''}</div>
        <div class="sid">${esc(s.id)}</div>
        <button class="ghost mini srowmore" type="button" data-smore="${esc(s.id)}" data-ic="⋯"
          aria-label="这条会话的操作" title="这条会话的操作：导出 Markdown、改名、删除会话、立即重读">⋯</button>
      </div>`; }).join('')}`;
  }).join('');
  $$('#sessTree [data-ws]').forEach(el => el.onclick = (e) => {
    if (e.target.closest('[data-fold]') || e.target.closest('[data-newws]') || e.target.closest('[data-wshide]')
      || e.target.closest('[data-wsdel]') || e.target.closest('[data-smore]')) return;
    // 换落点只换落点：以前这里连带把 selSession 清空，记忆抽屉随即被 renderSessEmpty 擦成一行灰字，
    // 用户看到的就是「记忆区内容没了」（后端那 6 层一条没丢，是这一档没渲染）。混淆的真正来源是
    // #sessMeta 只写「所属工作区」，看不出「输入框这一句发到哪条会话」与「文件/搜索落点是哪棵目录」
    // 是两件事——所以改成两条状态都恒显（见 paintSessMeta），不再靠关掉正在看的会话来防混淆。
    if (selWs !== el.dataset.ws) wsSet(el.dataset.ws, true);   // 里头已经把下拉、药丸、文件树、这一组的选中态都跟着改了
    else { renderSessTree(); loadFsTree(); }
    refreshTasks();   // 轮次表也一起换：勾着「只看当前会话」时它跟着这一组走
  });
  $$('#sessTree [data-fold]').forEach(el => el.onclick = () => {
    const p = el.dataset.fold;
    if (wsFolded.has(p)) wsFolded.delete(p); else wsFolded.add(p);
    saveFolded(); renderSessTree();
  });
  $$('#sessTree [data-newws]').forEach(el => el.onclick = () => newSessionIn(el.dataset.newws));
  // 侧栏这一组的「藏」（第六十四批补，用户点单）：登记过的工作区当场翻 hidden 档，
  // 不用再绕到「工作区」页——setWsHidden 里把接口、内存、下拉/侧栏重画、提示都做好了，这里只调它。
  // 未登记的分组没有这一枚：hidden 档挂在登记行上，没登记就没有可翻的（那边只有「删」一条路）。
  $$('#sessTree [data-wshide]').forEach(el => el.onclick = (e) => {
    e.stopPropagation();
    setWsHidden(el, el.dataset.wshide, true);
  });
  // 侧栏这一组的「删」：登记过的工作区沿用按登记号那条接口（能只删登记、不动文件），
  // 没登记的（只是在这里跑过对话长出来的分组）按 id 的接口天然对它无效——这就是"删不掉"的根因，
  // 所以它走 by-path：只能连带删名下会话与轮次，弹层里先给预演清单。
  $$('#sessTree [data-wsdel]').forEach(el => el.onclick = () => {
    const g = sessTree.find(x => x.path === el.dataset.wsdel);
    if (!g) return;
    const n = g.sessions.length, t = g.msgTotal;
    if (g.registered && g.workspaceId) {
      openDelModal('workspace', String(g.workspaceId),
        '移除工作区「' + g.name + '」',
        `${n} 会话 · ${t} 条对话 · 默认只删登记行，勾上「连带删除」才会删它名下的轮次与运行档案`);
    } else {
      openDelModal('wspath', g.path,
        '清空「' + (g.path ? g.name : '不绑定目录的会话') + '」这一组',
        `${n} 会话 · ${t} 条对话 · 这一组没有登记行可退，删它＝删掉它名下的会话与轮次（连运行档案）；工程目录本身不动`);
    }
  });
  $$('#sessTree [data-s]').forEach(el => el.onclick = () => gotoSession(el.dataset.s));
  // 行尾 ⋯（第九十八批，用户点单）：原先顶栏那四颗（导出/改名/删除/立即重读）收进这里，点开才显示。
  $$('#sessTree [data-smore]').forEach(el => el.onclick = (ev) => {
    ev.stopPropagation();
    sessMenuOpen(el, el.dataset.smore);
  });
  if (wsFocusPending) {
    wsFocusPending = false;
    const on = box.querySelector('.wsg.on');
    if (on) on.scrollIntoView({ block: 'nearest' });
  }
}

/** 会话行尾 ⋯ 的菜单：导出 Markdown / 改名 / 删除会话 / 立即重读（第九十八批）。
 *  位置与外部点击收起的做法跟 Agents 列表行尾 »（agentMenuOpen）同一套。
 *  「立即重读」那颗按钮由 setModelHint 按当前模型状态动态挂进侧栏隐藏宿主 [data-mdbtn="sModelHint"]，
 *  这里只按需取用、点击时现查——菜单开着期间模型状态变了也不会点到旧按钮。 */
function sessMenuFind(id) {
  for (const g of sessTree) {
    const f = (g.sessions || []).find(x => x.id === id);
    if (f) return f;
  }
  return null;
}
function sessMenuOpen(btn, id) {
  closeSessMenu();
  const s = sessMenuFind(id);
  if (!s) return;
  // 「立即重读」读的是当前打开那条会话的模型名单（按钮挂在前会话顶栏），只有点当前会话那一行才放开。
  const reload = id === selSession ? document.querySelector('[data-mdbtn="sModelHint"] [data-mdreload]') : null;
  const reloadWhy = reload ? '丢掉这份模型名单缓存，现在重新向通道读一次名单（约 5~25 秒，期间仍可用旧名单下发任务）'
    : (id === selSession ? '这条会话还没有指定执行通道（或模型名单没在读），没有可重读的'
      : '先点开这条会话，再在它的 ⋯ 菜单里立即重读（重读的是当前打开那条会话的模型名单）');
  const m = document.createElement('div');
  m.className = 'navpop agentmenu'; m.id = 'sessMenu';
  m.innerHTML =
    `<button class="navpopitem" data-sact="export" title="把这条会话的每一轮导出成 Markdown 文件，由浏览器下载到你选的地方（平台不落盘）"><span class="ic">⇩</span>导出 Markdown</button>`
    + `<button class="navpopitem" data-sact="rename" title="给这条会话改个名字"><span class="ic">✎</span>改名</button>`
    + `<button class="navpopitem" data-sact="del" title="删掉这条会话：先摊开预演清单（会删哪些记录与档案），确认才动手"><span class="ic">🗑</span>删除会话</button>`
    + `<button class="navpopitem" data-sact="reload" ${reload ? '' : 'disabled'}
        title="${reloadWhy}"><span class="ic">↻</span>立即重读</button>`
    + `<div class="muted small">${esc(s.title || '新会话')} · ${esc(s.id)}</div>`;
  document.body.appendChild(m);
  const r = btn.getBoundingClientRect();
  m.style.top = Math.min(window.innerHeight - m.offsetHeight - 8, r.bottom + 4) + 'px';
  m.style.left = Math.max(8, Math.min(window.innerWidth - m.offsetWidth - 8, r.right - m.offsetWidth)) + 'px';
  m.querySelectorAll('[data-sact]').forEach(b => b.onclick = () => {
    const act = b.dataset.sact;
    if (act === 'export') { closeSessMenu(); exportSession(id); }
    else if (act === 'rename') { closeSessMenu(); renameSessionOpen(id, s.title || ''); }
    else if (act === 'del') {
      closeSessMenu();
      openDelModal('session', id, '删除会话「' + (s.title || id) + '」',
        (s.msgCount || 0) + ' 条对话 · 记忆与摘要一起清');
    } else if (act === 'reload') {
      closeSessMenu();
      const rb = document.querySelector('[data-mdbtn="sModelHint"] [data-mdreload]');
      if (rb) rb.click();
    }
  });
  setTimeout(() => document.addEventListener('click', sessMenuAway), 0);
}
function sessMenuAway(e) {
  const m = $('#sessMenu');
  if (m && !m.contains(e.target) && !e.target.closest('[data-smore]')) closeSessMenu();
}
function closeSessMenu() {
  document.removeEventListener('click', sessMenuAway);
  const m = $('#sessMenu');
  if (m) m.remove();
}

/** 在指定工作区开一条新会话并切过去。「+ 新会话」（顶部，跟随当前落点）和分组右边那个按钮共用这一份。 */
async function newSessionIn(ws) {
  if (!ws && !await ahConfirm('没有选中工作区：这条会话不绑定目录（纯对话，任何写文件都会被拦住）。\n'
    + '确定＝就这样开一条；取消＝先在左边点一个工作区名字（或去「工作区」视图点「去会话」）。')) return;
  const r = await jpost('/api/sessions', { workspace: ws || undefined });
  if (r.error) {
    $('#sessErr').hidden = false;
    $('#sessErr').textContent = `新建会话失败：${r.error}\n${r.errorTitle || ''} ${r.errorAdvice || ''}`;
    return;
  }
  selSession = null; askCtx = null; livePrClose(); memEditing = false;
  // 新会话可能开在别的工作区：落点走 wsSet（范围记忆、下拉、药丸、文件树一起换）。
  // 先把 selSession 清掉再换，wsSet 里的 wsFollowSession 才不会抢先打开这一组里的另一条会话。
  wsSet(r.workspace || ws || '');
  selSession = r.id;
  wsFolded.delete(r.workspace || ws || ''); saveFolded();   // 刚开的这条别被折起来看不见
  $('#sessErr').hidden = true;
  await loadSessions();
  $('#sPrompt').focus();
}

/* ================= 工作区文件树（跟着上面选中的工作区走） ================= */
// 逐级懒加载：一层一次 /api/fs/list，点文件夹才取下层，点文件才读正文（/api/fs/read，围栏在后端）。
// 改动对比不吃这里的实时内容，看的是任务自己那份 diff（任务详情 → 改动文件）。
let fsRoot = '';
/** 抽屉目录树的「重画后摊回去」名单（与 EDT.reopen 同一套口径）：fsInvalidate 在重画前记下，
 *  loadFsTree 画完交给 treeKeepOpen 逐层摊回。 */
let fsReopen = [];
const fsMemo = new Map();          // 目录 → 该层已渲染的 HTML，展开过就不重复请求
// 任务改动清单也归同一个磁盘失效口：代次让在飞请求作废，序号只保留当前面板最后一次渲染。
const filesCache = new Map();
let filesCacheEpoch = 0, filesRenderSeq = 0;
// 视图档位：tree＝逐级展开的目录树（原来的样子），flat＝按版本状态分组的改动清单（IDEA 那种）。
// 这两个状态放在文件树这一段的最上面：loadFsTree 一进来就要读它们，而它会在选工作区时被提前调用。
let fsView = (() => { try { return localStorage.getItem('agenthub.fsview') === 'flat' ? 'flat' : 'tree'; } catch (e) { return 'tree'; } })();
const fsFlat = { seq: 0, data: null, at: 0, dir: '' };   // seq：切视图/换工作区时作废晚回来的那一发；at/dir：30 秒内先画这份再后台刷新（第五十四批）
const fsGroups = new Map();              // 组键 → 这一组包含的绝对路径（每次渲染重建）
// 编辑器左栏的「改动清单」档：与抽屉共用同一套渲染与 fsSel 勾选，但组键带 'ed:' 前缀隔开——
// 抽屉与左栏同时画着两份清单时，谁也不许清掉/覆盖对方那一份的组成员表。
const EDFLAT = { on: false, seq: 0, data: null, dir: '', at: 0 };

function fmtSize(n) {
  if (n == null || n < 0) return '—';
  if (n < 1024) return n + ' B';
  if (n < 1024 * 1024) return (n / 1024).toFixed(1) + ' KB';
  return (n / 1048576).toFixed(1) + ' MB';
}
async function fsList(path, fresh) {
  // fresh 只由「刷新／重读」那两枚按钮传：后端那份整仓状态快照最长留 120 秒，不按 fresh 就复用（展开一层 0.1 秒）。
  // 手动刷新必须真问一遍，否则按钮点下去还是快照里那几档颜色。
  const r = await jget('/api/fs/list?files=true&path=' + encodeURIComponent(path) + (fresh ? '&fresh=1' : ''));
  if (r.error) throw new Error(r.error);
  return r;
}

/* ---------- 盘上一变，界面这三份缓存同时作废（只有一个失效口） ----------
   抽屉那棵树的 fsMemo、编辑器左栏那棵树的 EDT.memo、改动清单那一份 fsFlat：三个都是
   「画过就不重拉」的短时缓存。原先每个动完盘的动作各写一遍「fsRoot=''; fsMemo.clear(); fsFlat.data=null」，
   写了六处、每处都只记得抽屉那两份——编辑器左栏那份 EDT 从来没被清过，于是任务把文件改名／删掉之后，
   左栏还留着那个磁盘上已经不存在的行（2026-11-02 用户实测：点它报「文件不存在」）。
   现在只留这一个口：谁动盘谁调它，两处树与清单一起作废，不再可能漏掉一处。
   清完缓存还把正看着的那两栏当场重画：只清不画，屏幕上仍是改之前那一棵（同一个病，换了个界面）。
   回一个 promise：调用方要「先画完再改按钮文字」的顺序时 await 它。 */
function fsInvalidate(fresh) {
  fsRoot = ''; fsMemo.clear(); fsFlat.data = null;
  EDT.root = ''; EDT.at = 0; EDT.memo.clear();
  EDFLAT.data = null; EDFLAT.at = 0;
  filesCache.clear(); filesCacheEpoch++; filesRenderSeq++;
  // 找定义的结果缓存一并作废（第六十九批，用户实报「任务改完代码后定位不准」）：缓存 key 是
  // 「目录+范围+词+来源文件」，不含代码版本——Agent 刚改过 X.java 的方法声明，悬停同一个词
  // 命中的还是任务前的候选与旧行号。任务/写盘/revert 全走这一个失效口，在这里清最可靠。
  EDDEF.cache.clear();
  // 重画会把摊开的目录一起冲掉（treeKeepOpen 头上的说明）：失效口这一路也要先把「此刻正摊开的
  // 目录」记下来，画完按原样摊回去。改名/粘贴走的就是这条口——以前没记，树一刷新全部缩回去
  // （第六十四批，用户点单）。编辑器那栏由 edTreeLoad 吃 EDT.reopen，抽屉那栏由 loadFsTree 吃 fsReopen。
  const m = $('#fileModal');
  if (m && !m.hidden) EDT.reopen = treeOpenList($('#edTree'));
  if (panelOpen === 'files') fsReopen = treeOpenList($('#fsTree'));
  // 页签正文缓存在这同一个口里作废：树重画了、清单重问了，唯独编辑器还端着旧正文，
  // 用户就会对着同一行连点「看到的还是没改过的」（2026-11-10 报的就是这个）。见 edStaleTabs。
  edStaleTabs();
  const jobs = [];
  // 编辑器那一屏正开着就把它左栏一起重画；左栏停在「改动清单」档时清单也跟着重问
  if (m && !m.hidden) {
    jobs.push(edTreeLoad(true, fresh));
    if (EDFLAT.on) jobs.push(edFlatLoad(fresh));
  }
  // 文件抽屉（目录树／改动清单共用的那一栏）正开着也一起重画。面板收起时不画——点开那一刻由
  // setPanel 补一次 loadFsTree，缓存已经作废，那一趟必然按最新的盘重拉。
  if (panelOpen === 'files') jobs.push(loadFsTree(fresh));
  // 当前正停在任务改动页时，只定向重取这一条清单；其它任务的缓存直接作废，等点到再读。
  if (currentTask && openTab === 'files') {
    const pane = $('#pane');
    if (pane) jobs.push(renderFiles(currentTask, pane));
  }
  return Promise.all(jobs);
}
/* 一份「画过的层」能复用多久。平台自己动盘走上面那个失效口，是即时的；
   这一档管的是平台看不见的那几路（IDE 里改、资源管理器里删、别的标签页下的任务）：
   最迟下一次进这一屏就按最新的重画，不再无限期留着那一份。 */
const FS_FRESH_MS = 30_000;
/** 重画之后把「哪些目录正开着」按原样摊回去：整棵重画会冲掉展开状态，
 *  用户刚定位到的那一层缩回去＝修一个陈旧坏出一个新问题。名单是文档序，祖先先于子孙，逐层 treeEnsure 才找得到行。 */
async function treeKeepOpen(box, kidsLoader, open) {
  if (!box || !open || !open.length) return;
  for (const d of open) {
    const row = [...box.querySelectorAll('.fsn.dir')].find(r => samePath(r.dataset.d, d));
    if (!row || !treeKidsOf(row)) continue;
    treeSetOpen(row, true, true);
    await treeEnsure(row, kidsLoader);
  }
  expSync();
}
/** 现在屏幕上开着的目录（绝对路径，文档序）。 */
function treeOpenList(box) {
  if (!box) return [];
  return [...box.querySelectorAll('.fsn.dir')].filter(r => treeOpen(r)).map(r => r.dataset.d);
}
/** 树重画后把历史弹层贴回同一路径的新行（第六十五批补④，用户点单）：
 *  「看历史 → 开文件 → 再看其它文件的历史」是连续动作，弹层不能关；但整树重画会把锚点行
 *  换成脱离文档的旧元素——histPlace 拿它的 rect 全是 0，弹层就飘到左上角挡住正文（用户实报
 *  「历史列表在前面」的真身）。这里在新树里按路径重新找行：找到就 HIST.anchor 换成新行、
 *  重新贴一次（弹层跟着你看的文件走）；那一层确实不在新树里才收起。
 *  用户手动拖过（HIST.pinned）的不动——他自己摆的位置不该被程序抢走。 */
function histReanchor(box) {
  if (!HIST.open || HIST.pinned || !box) return;
  // 只处理「锚点本来就在本容器」的重画（审查修复）：历史弹层可能贴在编辑树也可能贴在抽屉树——
  // 抽屉树懒加载找不齐深路径行，如果它重画时也来抢锚，编辑树的弹层会被误关或跳位。
  if ((HIST.anchorBox || 'edTree') !== box.id) return;
  const row = [...box.querySelectorAll('.fsn')].find(r =>
    normAbs(r.dataset.f || r.dataset.d || '') === normAbs(HIST.path));
  if (row) { HIST.anchor = row; HIST.anchorBox = box.id; histPlace(row); }
  else closeHist();
}

/* ---------- 版本状态与勾选（文件树与「改动文件」面板共用一套口径） ----------
   status 是后端归一化的六种之一，空串＝不在 git/svn 里或仓库里没有改动（这两件事后端用
   statusRepo / statusNote 分开说，这里不合并成「干净」）。勾选存的是绝对路径：
   文件树的 path 本来就是绝对路径；「改动文件」面板的 patch 路径按任务工作目录拼成绝对路径。 */
const VST_ZH = { modified: '有修改未提交', added: '已新增待提交', untracked: '新文件未纳入版本管理',
  deleted: '已删除未提交', conflict: '有冲突未解决', renamed: '改名未提交',
  clean: '和已提交版本一致，这一条没有要提交的东西' };
const VST_SHORT = { modified: '改', added: '增', untracked: '新', deleted: '删', conflict: '冲突', renamed: '名', clean: '同' };
const fsSel = new Map();        // 文件树那一份：normPath → 绝对路径
// 每个文件此刻的版本状态（normPath → 六种状态词）。只用来回答一件事：勾选里的文件是不是「全都未纳管」，
// 够不够格点「删未纳管…」。真正删的时候后端会现问一次 git，不拿这份可能几秒前的缓存当依据。
const fsSt = new Map();
const taskSel = new Map();      // 每条任务一份：taskId → Map(normPath → 绝对路径)
function normAbs(p) { return String(p || '').replace(/\\/g, '/').toLowerCase(); }
function fsStatusPill(st, count) {
  if (!st) return '';
  const full = VST_ZH[st] || st;
  const label = count > 0 ? (VST_SHORT[st] || '改') + ' ' + count : (VST_SHORT[st] || '改');
  const title = count > 0 ? full + '：这一层下面有 ' + count + ' 处未提交改动（最重的是「' + full + '」）' : full;
  return `<span class="vst vcs-${escA(st)}" title="${escA(title)}">${esc(label)}</span>`;
}
/* ---------- 仓库根行末的两枚小图标（第二十六批） ----------
   「切分支」原先是一个宽文字按钮，一行里挤不下第二枚；现在两枚并排：切分支 / 更新远程代码。
   svn 没有分支这一说（切分支＝换个 URL 重新 checkout），所以只给更新那一枚，
   不再像原先那样给一个点开来只会说「svn 没有这一步」的按钮。
   第四十七批又加了一枚「历史」（时钟＋回头箭头）：它是按路径查的，所以两棵树里每一行都有。
   图标是画出来的（内联 SVG，stroke=currentColor），不依赖任何字体字形，也不引第三方图标库。 */
function vcsIconHtml(which) {
  const p = which === 'branch'
    ? '<circle cx="4.5" cy="3.6" r="1.7"/><circle cx="4.5" cy="12.4" r="1.7"/>'
      + '<circle cx="11.8" cy="3.6" r="1.7"/><path d="M4.5 5.4v5.1M11.8 5.4c0 3.1-2.4 4.1-4.6 4.6"/>'
    : which === 'hist'
    ? '<path d="M2.9 8a5.2 5.2 0 1 0 1.6-3.7"/><path d="M2.5 2.5v3.2h3.2"/><path d="M8 5.1v3.3l2.2 1.3"/>'
    : which === 'mvn'
    // 一个立体的箱子（构建产物）：跟「时钟/下箭头/分叉」三枚在任何缩放下一眼都分得开
    ? '<path d="M8 2.1 13.3 4.9v6.2L8 13.9 2.7 11.1V4.9z"/><path d="M2.7 4.9 8 7.8l5.3-2.9"/>'
      + '<path d="M8 7.8v6.1"/>'
    // 一个文件夹：第五十一批「在资源管理器里打开这个目录」用的就是它（跟四枚动作图标一眼分得开）
    : which === 'folder'
    ? '<path d="M2.3 4.9a1.1 1.1 0 0 1 1.1-1.1h2.7l1.3 1.4h5.2a1.1 1.1 0 0 1 1.1 1.1v5.9'
      + 'a1.1 1.1 0 0 1-1.1 1.1H3.4a1.1 1.1 0 0 1-1.1-1.1z"/>'
    // 方框里一个加号：第五十六批「加入版本管理」。跟「下箭头/时钟/箱子/文件夹」都不撞形
    : which === 'add'
    ? '<rect x="2.2" y="2.2" width="11.6" height="11.6" rx="2.4"/><path d="M8 5.1v5.8M5.1 8h5.8"/>'
    // 方框里一个叉：第五十七批「删除勾选的未纳管文件」，跟加号那枚同一形状语言，方向相反
    : which === 'del'
    ? '<rect x="2.2" y="2.2" width="11.6" height="11.6" rx="2.4"/><path d="M5.7 5.7l4.6 4.6M10.3 5.7l-4.6 4.6"/>'
    : '<path d="M8 2.4v7.4M4.7 6.8 8 10.1l3.3-3.3M2.8 13.4h10.4"/>';
  return '<svg class="vcsic" viewBox="0 0 16 16" width="14" height="14" aria-hidden="true" focusable="false" '
    + 'fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round">'
    + p + '</svg>';
}
/** 一枚「看这个节点的提交历史」：点开只弹一张小屏（最近 10 条，可再加载 10 条），不改盘。 */
function histBtnHtml(path) {
  return `<button class="ghost vcsbtn histbtn" type="button" data-hist="${escA(path)}" aria-label="查看历史记录"`
    + ` title="看这个节点自己的提交历史：默认最近 10 条，底部「更多」再加载 10 条（只读，不 checkout、不写盘）">`
    + vcsIconHtml('hist') + '</button>';
}
/** 这一行是不是 Maven 工程的那个 pom.xml：只认文件名，不按目录猜。 */
function isPomPath(p) { return /(^|[\\/])pom\.xml$/i.test(String(p || '')); }
/** 一枚「跑 Maven」：<b>只挂在叫 pom.xml 的文件行上</b>。
 *  别的文件不挂——摆一个点开只会说「这不是 pom」的图标是噪声，入口该出现在它真能做事的那一行。
 *  点开只是预检（工具链只读），真要写盘还得在面板里再按一次「执行」。 */
function mvnBtnHtml(path) {
  if (!isPomPath(path)) return '';
  return `<button class="ghost vcsbtn mvnbtn fssec" type="button" data-vcs-act="mvn-open" data-path="${escA(path)}"
    aria-label="跑 Maven"`
    + ` title="跑 Maven：clean / compile / package / install…（点开先念清用哪把 mvn 与 JDK，再按一次才执行；会写 target/ 与 ~/.m2）">`
    + vcsIconHtml('mvn') + '</button>';
}
/** 一句话回执（第五十一批）：点「打开目录」失败时把后端原话贴出来——点一下什么都没发生，比报错更难查。
 *  4 秒后自己收；不占布局、不抢焦点、不打断手头的事。
 *  ok 为真时换成功色（第五十六批）：这层原先只会变红，把「登记了 3 个」也染红等于报错了还说假话。 */
function ahSay(msg, ok) {
  let el = document.getElementById('ahSay');
  if (!el) {
    el = document.createElement('div');
    el.id = 'ahSay';
    el.className = 'ahsay';
    el.setAttribute('role', 'status');
    el.setAttribute('aria-live', 'polite');
    document.body.appendChild(el);
  }
  el.textContent = msg;
  el.classList.add('on');
  el.classList.toggle('ok', !!ok);
  clearTimeout(ahSay.t);
  ahSay.t = setTimeout(() => el.classList.remove('on'), 4200);
}
/** 一枚「在资源管理器中打开这个文件夹」：挂在<b>没有被 git/svn 纳管</b>的文件夹行末。
 *  仓库行上不挂——那一行已经有一枚可点的「git / svn 仓库」标签，同一件事不摆两个入口。 */
function openDirBtnHtml(path) {
  return `<button class="ghost vcsbtn openbtn fssec" type="button" data-reveal="${escA(path)}" aria-label="在资源管理器中打开这个文件夹"`
    + ` title="在资源管理器中打开这个文件夹（只开一个窗口，不读也不写里面的文件）">${vcsIconHtml('folder')}</button>`;
}
/* ---------- 第五十六批⑤：「加入版本管理」就地那一枚 ----------
   只挂在改动清单里「未进行版本管理」那两处的行上（单个文件 / 一个仓库那一组），别的行不挂——
   已经纳管的文件再挂一枚只会点出「没有可加入的」，那是噪声。动作与任务面板「加入 VCS…」走同一个
   后端接口（/api/vcs/add），不另开第二条路：两套「登记」语义迟早漂移。 */
/** 文件行那一枚：只登记这一个文件（git add -- 它 / svn add --parents 它）。 */
function vcsAddBtnHtml(path) {
  return `<button class="ghost vcsbtn addvcsbtn" type="button" data-vcs-act="fs-add-one" data-p="${escA(path)}"
    aria-label="把这个文件加入版本管理" title="${escA('把这个文件登记进 git / svn（git add / svn add --parents）：只在本地登记，不提交、不推送、不改忽略规则；登记完这一行就归到「更改」那一类，勾了才提得出。')}">`
    + vcsIconHtml('add') + '</button>';
}
/** 组头那一枚：登记<b>勾选的那几个</b>文件（第五十七批①改成按勾选取数，不再整组捎上）。
 *  故意不是「git add 整个目录」那种递归登记——那样会把清单上从没列出来的文件也捎进版本库；
 *  一个都没勾就点不动，原因当场说出来。 */
function vcsAddGroupBtnHtml(key) {
  return `<button class="ghost vcsbtn addvcsbtn" type="button" data-vcs-act="fs-add-group" data-gk="${escA(key)}"
    aria-label="把勾选的文件加入版本管理" title="${escA('把这一组里勾选的那几个文件登记进 git / svn（git add / svn add --parents）：勾了几个登记几个，'
      + '只在本地登记，不提交、不推送、不改忽略规则；不会捎上没勾的、清单上没列出来的。一个都没勾时点它只会提示先勾选。')}">`
    + vcsIconHtml('add') + '</button>';
}
/** 组头那一枚：把<b>勾选的</b>未纳管文件批量删掉（第五十七批③）。删除不可恢复，所以入口
 *  与顶栏「删未纳管…」走同一个先预演再确认的弹层，这里只管把勾选的那几个递过去；
 *  勾选里混进已纳管的，预演那一步的闸会逐个点名拒绝，不在这一枚上重复判。 */
function vcsDelGroupBtnHtml(key) {
  return `<button class="ghost vcsbtn delvcsbtn" type="button" data-vcs-act="fs-del-group" data-gk="${escA(key)}"
    aria-label="删除勾选的文件" title="${escA('把这一组里勾选的那几个还没纳入版本管理的文件删掉：先弹预演列出逐条路径，确认了才真删；'
      + '删的是本地磁盘文件，不可恢复。一个都没勾时点它只会提示先勾选。')}">`
    + vcsIconHtml('del') + '</button>';
}
/** 目录行那一枚（第五十六批⑤，两棵树都挂）：点的是<b>这个目录本身</b>，递归由后端那一步自己管。
 *  为什么每行都挂、不在界面上先筛「只有没纳入的目录才给」：一棵树里「这个目录下面还有没有没登记的文件」
 *  不是这一层列得出来的（后端只报第一层的条数），按那份信息筛就会把能用的入口收走。
 *  点了轮不到由回执逐条说：不在仓库里、已经在版本管理里、被 .gitignore 挡住、被密钥围栏挡住，各回一句原话。 */
function vcsAddDirBtnHtml(path) {
  return `<button class="ghost vcsbtn addvcsbtn" type="button" data-vcs-act="fs-add-dir" data-p="${escA(path)}"
    aria-label="把这个目录加入版本管理" title="${escA('把这个目录下面还没纳入版本管理的文件登记进 git / svn（连子目录一起，包括这一层没展开出来的那些）：只在本地登记，不提交、不推送、不改忽略规则。'
      + '已经在版本管理里的文件不会因此被暂存——那些改动走「提交」那一步；被 .gitignore 挡住的也不收，要不要绕过忽略由你自己决定。'
      + '不在任何仓库里的目录、以及平台配置目录那种带密钥的，后端逐条回原因，不会动盘。')}">`
    + vcsIconHtml('add') + '</button>';
}
/** 打开磁盘上这个目录：后端起 explorer.exe（mac 是 open、linux 是 xdg-open），这里只发一次请求。
 *  失败就把原因说出来，不悄悄咽掉。 */
async function revealDir(path, btn) {
  if (!path) return;
  if (btn) btn.disabled = true;
  try {
    const r = await jpost('/api/fs/reveal', { path });
    if (r && r.error) ahSay('打不开这个目录：' + r.error);
  } catch (e) {
    ahSay('打不开这个目录：' + ((e && e.message) || e));
  } finally {
    if (btn) btn.disabled = false;
  }
}
/** 标签是 span[role=button]，回车 / 空格要跟鼠标点同一个效果；<button> 自带这一套，不在这里管。 */
document.addEventListener('keydown', (e) => {
  if (e.key !== 'Enter' && e.key !== ' ') return;
  const t = e.target;
  const rv = t && t.closest ? t.closest('.pill[data-reveal]') : null;
  if (!rv) return;
  e.preventDefault();
  e.stopPropagation();
  revealDir(rv.dataset.reveal, null);
});
/** 一枚「更新远程代码」：vcs 决定跑哪条命令，perDir 说的是这一枚点下去只更这一个目录（svn 才这样）。 */
function upBtnHtml(path, vcs, perDir) {
  const t = vcs !== 'svn'
    ? 'git pull --ff-only：把远端最新的提交拿到当前分支（只快进，不 rebase、不 --force；会改本地文件，点开来还要再按一次才执行）'
    : perDir ? 'svn update 这一个目录：只把服务器最新的文件拿到这个目录里，工作副本里别的目录不动（会改本地文件，点开来还要再按一次才执行）'
      : 'svn update 这个工作副本：把服务器最新的文件拿下来（会改本地文件，点开来还要再按一次才执行）';
  return `<button class="ghost vcsbtn fssec" type="button" data-up="${escA(path)}" aria-label="更新远程代码" title="${escA(t)}">`
    + vcsIconHtml('update') + '</button>';
}
/** 一行要挂的动作。仓库根：git 两枚（切分支＋更新）、svn 一枚（更新）。
 *  svn 工作副本里面第一层的已纳管目录：只挂更新那一枚——svn 的更新本来就按目录走，这一枚点的就是它自己；
 *  git 没有「只拉这一个目录」这一级，所以它的两枚仍然只挂在仓库那一行，不在每个子文件夹上许一个做不到的能力。
 *  「历史」是唯一一枚每一行都挂的：它按路径查，文件夹、文件、不在任何仓库里的节点都各有各的一段（第四十七批）；
 *  不在仓库里时点开来会说清「这里没有提交历史」，不是摆一个点了没反应的图标。 */
function fsActsHtml(path, vcs, inVcs) {
  if (vcs) {
    const br = vcs === 'git'
      ? `<button class="ghost vcsbtn fssec" type="button" data-br="${escA(path)}" aria-label="切分支"`
        + ` title="切这个 git 仓库的分支：本地与远程分开列；未纳管文件不挡切换，会打架的文件点开来逐个处理。不 stash、不 --force。">`
        + vcsIconHtml('branch') + '</button>'
      : '';
    return `<span class="fsacts">${br}${upBtnHtml(path, vcs, false)}${histBtnHtml(path)}</span>`;
  }
  if (inVcs === 'svn') return `<span class="fsacts">${upBtnHtml(path, 'svn', true)}${histBtnHtml(path)}</span>`;
  return `<span class="fsacts">${histBtnHtml(path)}</span>`;
}
/* ---------- 树行「更多」（用户点单「右边按钮太多，默认只留仓库标签/历史/⊕，其余点 >> 再显示」） ----------
   带.fssec 的那几枚（切分支、更新远程代码、在资源管理器中打开、跑 Maven）在树行里默认不画，
   收进行尾这一枚 » 里：点开是一张带名字的菜单，选一条就等于点了那枚按钮本身（原按钮与其事件绑定一个没动）。
   这一行一枚 .fssec 都没有时 » 也不画（样式里按 :has 判）。
   抽屉树与编辑器树两处的行模板各挂一枚；仓库根那条横条（.fsroot）不是树行，那几枚照旧全显示。 */
function fsMoreBtnHtml() {
  return '<button class="ghost vcsbtn fsmore" type="button" aria-label="更多操作"'
    + ' title="更多操作：切分支 / 更新远程代码 / 在资源管理器中打开 / 跑 Maven / 查看历史 / 加入版本管理">»</button>';
}
document.addEventListener('click', (e) => {
  const b = e.target.closest && e.target.closest('.fsn .fsmore');
  if (!b) return;
  e.preventDefault();
  e.stopPropagation();
  const row = b.closest('.fsn');
  // 行上默认不画的都在这儿：.fssec 四枚 + 历史 + ⊕（改动清单的行带 data-open，它的 ⊕ 是画着的，不算）
  const items = [...row.querySelectorAll('.fssec, .histbtn, .addvcsbtn')].filter(x => !x.disabled && !x.hidden)
    .map(x => ({ label: x.getAttribute('aria-label') || x.title || '操作', title: x.title || '', run: () => x.click() }));
  if (!items.length) return;
  ctxMenuShow(items, e.clientX, e.clientY);
}, true);
/** 路径这一行现在有两处：横条上恒显的那条（窄了就省略号收尾）与展开块里的完整路径。
 *  同一个函数写两处，切工作区时不会漏掉横条那一份（画着上一个目录的路径最骗人）。 */
function fsPaintPath(dir) {
  const t = dir ? esc(dir) : '（还没选中工作区）';
  const full = $('#fsPath'), bar = $('#fsBarPath');
  if (full) full.innerHTML = t;
  if (bar) { bar.innerHTML = t; bar.title = dir || ''; }
}
/** 抽屉头部那一行：这个目录自己就是仓库根时，把标识与动作挂在路径下面。
 *  以前只有「子目录自己是仓库根」（容器目录那种）才有标识，工作区根自己就是仓库的项目
 *  整棵树一个标识都没有，也点不到切分支 / 更新。
 *
 *  <p>第五十二批①两件事：
 *  ①<b>标签与三枚动作排在同一行</b>，那句「这个目录自己就是一个 …」的说明挪到下一行——
 *    以前它夹在标签和图标中间，窄栏里两行字把图标挤到第三行，看着像三排东西；
 *  ②这一整块（含路径）默认<b>收在横条后面</b>，所以横条上另画一枚同款标签：
 *    收起时「点开这个目录」这个动作仍然在，不用先展开才能定位到磁盘。 */
function fsPaintRootVcs(dir, vcs) {
  const el = $('#fsRootVcs'), bar = $('#fsBarVcs');
  const pill = `<span class="pill ${esc(vcs)}" role="button" tabindex="0" data-reveal="${escA(dir || '')}"`
    + ` aria-label="${escA('在资源管理器中打开这个 ' + (vcs || '') + ' 仓库目录')}"`
    + ` title="${escA('这个目录自己就是一个 ' + (vcs || '') + ' 仓库（不是下面的子文件夹各有一个）\n点一下在资源管理器中打开这个文件夹')}">${esc(vcs || '')} 仓库</span>`;
  if (bar) bar.innerHTML = dir && vcs ? pill : '';
  if (!el) return;
  if (!dir || !vcs) { el.hidden = true; el.innerHTML = ''; return; }
  el.hidden = false;
  el.innerHTML = pill + fsActsHtml(dir, vcs)
    + `<span class="fsnote muted">这个目录自己就是一个 ${esc(vcs)} 仓库（不是下面的子文件夹各有一个）</span>`;
}
/* 头部整块说明的收起/展开（第五十二批①）：默认收起，只留横条那一条（说明按钮 + 路径 + 仓库标签）。
   展开档记在 localStorage（ah.fsHead），下次开界面还是这个样子；写不进去（隐私模式）就本次界面内有效。 */
const FSHEAD_KEY = 'ah.fsHead';
function fsHeadSet(open) {
  const head = $('#fsHead'), btn = $('#fsHeadBtn'), bar = $('#fsBar');
  if (!head || !btn) return;
  head.hidden = !open;
  if (bar) bar.classList.toggle('open', open);
  btn.setAttribute('aria-expanded', String(open));
  btn.textContent = open ? '收起说明' : '说明';
  try { localStorage.setItem(FSHEAD_KEY, open ? '1' : '0'); } catch (e) { /* 写不进就算了 */ }
}
/* 开界面时按上次那一档摆好：没记过（第一次用、清过缓存）＝收起，正是这一批要的默认态。 */
try { fsHeadSet(localStorage.getItem(FSHEAD_KEY) === '1'); } catch (e) { /* 读不出就留在 HTML 里的收起态 */ }
/** 图例里的一条：图标 + 名字 + 一句补充，一条占一行。
 *  以前整段塞进一个 inline-flex：窄栏里每段文字被压到只剩一个汉字宽，整行退化成竖字（量过是 11px 宽、172px 高）。
 *  现在一条是一个块级元素，图标与文字走普通行内流，折行按整条走。 */
function lgItem(icon, name, note) {
  return `<div class="lgi">${vcsIconHtml(icon)}<b>${name}</b>`
    + (note ? `<span class="muted">${note}</span>` : '') + '</div>';
}
/** 图例（第五十批起默认收起）：点「图例」按钮展开、再点收起；按钮文字与 aria-expanded 就是状态。
 *  两棵树共用这一个开关逻辑，各自一个按钮 + 一个面板。 */
function wireLegend(btnSel, panelSel) {
  const btn = $(btnSel), panel = $(panelSel);
  if (!btn || !panel) return;
  btn.addEventListener('click', () => {
    const open = panel.hidden;
    panel.hidden = !open;
    btn.setAttribute('aria-expanded', String(open));
    btn.textContent = open ? '收起图例' : '图例';
  });
}
/** 抽屉图例里那四枚图标的含义（只在展开时看得见，内容一个不少）。 */
function fsActsLegend() {
  const el = $('#fsLegendActs');
  if (!el) return;
  el.innerHTML = lgItem('branch', '切分支', '只挂在仓库那一行：本地与远程分开列；不 stash、不 --force')
    + lgItem('update', '更新远程代码', 'git 是 pull --ff-only；svn 是 update，工作副本里每个已纳管文件夹各一枚')
    + lgItem('hist', '看历史记录', '每一行都有，点开是这一行自己的提交，只读')
    + lgItem('mvn', '跑 Maven', '只挂在 pom.xml 那一行：点开先念清用哪把 mvn / JDK，按「执行」才会写 target/ 与 ~/.m2')
    + lgItem('folder', '打开目录', '没有被 git/svn 纳管的文件夹行末有一枚；仓库行点那枚标签本身就行');
}
fsActsLegend();
wireLegend('#fsLegendBtn', '#fsLegend');
/** 编辑器左栏那棵树也挂同样的图标，所以那里也要有一扇同样的说明（第二十九批，第四十七批补历史那一枚）。
 *  窄栏里一样是每条一行，说的还是那一句：哪枚是切分支、哪枚是更新、哪枚是历史、哪枚是跑 Maven。 */
function edActsLegend() {
  const el = $('#edLegendActs');
  if (!el) return;
  el.innerHTML = lgItem('branch', '切分支', '只挂在仓库那一行')
    + lgItem('update', '更新远程代码', '只挂在仓库那一行；svn 只有这一枚')
    + lgItem('hist', '看历史记录', '每一行都有，只读')
    + lgItem('mvn', '跑 Maven', '只在 pom.xml 那一行')
    + lgItem('folder', '打开目录', '每个文件夹行末一枚：在资源管理器里打开它');
}
edActsLegend();
wireLegend('#edLegendBtn', '#edLegendActs');
/** 版本操作（切分支／更新远程代码）会改盘上的文件：两棵树的状态色、分支、仓库标识都得按新的重新读。
 *  抽屉树与编辑器左栏树各有一份缓存，走同一个失效口一起作废：编辑器那一屏开着就当场重画，
 *  没开着就把「画过」的标记抹掉，下一次点开文件必然重拉——只重画其中一棵，另一棵上的分支药丸
 *  与状态色就还停在改之前。 */
function vcsTreesReload() {
  return fsInvalidate();     // 两处树与改动清单一起作废；正看着的那两栏当场一起重画
}

/* ================= 每个节点自己的提交历史（第四十七批）=================
   两棵树里每一行行末那枚「历史」图标点开的就是这张小屏：这一层/这个文件改过几次、最近几次是什么。
   按路径查（后端 git log -- <相对路径> / svn log <这个路径>），所以文件夹与文件各有各的一段；
   不在仓库里的节点也摆这枚图标——点开来明说「没有提交历史」，比摆一个点了没反应的按钮诚实。
   默认只取 10 条（HIST_PAGE），底部「更多」再往后取 10 条；只在内存里追加，不重画整棵树。
   这是纯只读的一条路：不 checkout、不写盘、也不 cache——历史随提交变，缓存反而会念旧。 */
const HIST_PAGE = 10;
/** 汇总档一次最多算多少次提交（与后端那一档同一个数）：超了后端报 truncated，界面照实念「只算了最近这些」。 */
const HIST_AGG_CAP = 200;
// files：这次弹屏里点开过的提交明细（rev → 接口原话）。只在这一次弹屏里用——换节点就清，
// 因为同一串 hash 不会出现在两个节点里，缓存跨节点只会占内存。
// q：这一屏的过滤词（提交说明里含这段文字）。跟着翻页走，换节点清掉。
const HIST = { path: '', skip: 0, more: false, open: false, busy: false, seq: 0, anchor: null, q: '',
  pinned: false, programmatic: false,   // 拖动/拉大之后不再自动归位（第五十八批）；histPlace 自己写样式时置 programmatic 防 ResizeObserver 误判
  anchorBox: '',                        // 锚点行属于哪棵树（edTree/fsTree）：histReanchor 只处理本容器的重画（审查修复）
  files: new Map(),
  // mode：'revs'＝按提交看（原来那一档），'files'＝按文件汇总（跨匹配提交去重，一个文件一行）。
  // 两档各一个容器：切回提交档时，已经取到的那几页与展开着的明细都还在，不重取也不丢状态。
  // listQ＝提交那一档是按哪个过滤词取的；换了词再切回来，那一份就是旧的，要重取。
  // listMeta＝提交那一档最近一次接口原话（只为切档时把仓库那一行按当前档重念，不重取数据）。
  mode: 'revs', listQ: '', listMeta: null, agg: null, aggBusy: false, aggSeq: 0 };
let histQT = 0;                             // 过滤框的防抖定时器

function histPopEl() {
  let el = $('#histPop');
  if (el) return el;
  el = document.createElement('div');
  el.id = 'histPop';
  el.className = 'histpop';
  el.setAttribute('role', 'dialog');
  el.setAttribute('aria-label', '提交历史');
  el.hidden = true;
  el.innerHTML = `<div class="histhd"><b id="histNm"></b><span id="histSub"></span>
      <button class="ghost mini histx" type="button" aria-label="关闭" title="关闭（Esc）">✕</button></div>
    <div class="histq"><input id="histQ" type="search" placeholder="按提交内容过滤" aria-label="按提交内容过滤"
        title="只列说明里含这几个字的提交（输入即过滤，清空回到全部）。git 只比对提交说明；svn 的 --search 连作者、日期、版本号一起比对。&#10;过滤是向版本库现问的，不是在这一页 10 条里挑——下面的「更多」按过滤后的结果翻页。">
      <span class="muted small" id="histQStat"></span></div>
    <div class="histmeta" id="histMeta"></div>
    <div class="histlist" id="histList"></div>
    <div class="histlist" id="histAgg" hidden></div>
    <div class="histfoot"><span class="muted small" id="histCount"></span>
      <span class="muted small" id="histPairSt"></span>
      <button class="ghost mini" type="button" id="histPairGo" hidden
        title="用上面行上选的「左」「右」两版，出这个文件在这两版之间的精确对比（左版在左、右版在右，与版本库基线、与任何一轮任务都无关）">对比这两版</button>
      <button class="ghost mini" type="button" id="histMode" aria-pressed="false"
        title="把匹配到的所有提交按文件去重：一个文件一行，取最新那次命中，另记命中几次与最早那次。点一行看这个需求的累计改动（最早命中之前 → 最新命中之后）。只读，不会动工作区。">按文件汇总</button>
      <button class="ghost mini" type="button" id="histMore" hidden
        title="再往后取 10 条（只读，不会动工作区）">更多</button></div>`;
  document.body.appendChild(el);
  // 拖动与拉大（第五十八批）：表头按住拖动改位置；右下角 CSS resize 把弹层拉大拉小。
  // 用户手动摆过（拖动或 resize）就置 HIST.pinned=true，histPlace 不再自动归位；
  // histPlace 自己写样式时置 programmatic，ResizeObserver 不把程序化的尺寸变化当成手动操作。
  // （这段必须挂在 innerHTML 之后——.histhd 是 innerHTML 画出来的， beforehand querySelector 恒为 null，
  //   弹层第一次创建就 TypeError，整条打开路径跟着炸。第五十九批实测抓出来挪正。）
  new ResizeObserver(() => { if (!HIST.programmatic) HIST.pinned = true; }).observe(el);
  const hd = el.querySelector('.histhd');
  hd.addEventListener('mousedown', (e) => {
    if (e.button !== 0 || e.target.closest('button,input')) return;
    const r = el.getBoundingClientRect();
    const dx = e.clientX - r.left, dy = e.clientY - r.top;
    const move = (ev) => {
      HIST.pinned = true;
      el.style.left = Math.max(4, Math.min(window.innerWidth - 90, ev.clientX - dx)) + 'px';
      el.style.top = Math.max(4, Math.min(window.innerHeight - 40, ev.clientY - dy)) + 'px';
    };
    const up = () => {
      document.removeEventListener('mousemove', move);
      document.removeEventListener('mouseup', up);
    };
    document.addEventListener('mousemove', move);
    document.addEventListener('mouseup', up);
    e.preventDefault();
  });
  el.querySelector('.histx').onclick = () => closeHist();
  el.querySelector('#histMore').onclick = () => histLoadPage();
  // 「对比这两版」（第六十批改）：行上勾好左右后一键出精确对比。目录的历史没有"这一版的内容"可言，挡一下。
  el.querySelector('#histPairGo').onclick = () => {
    if (!HISTPAIR.left || !HISTPAIR.right || HISTPAIR.left === HISTPAIR.right) return;
    if (!/[\\/][^\\/]*\.[A-Za-z0-9]{1,12}$/.test(HIST.path)) {
      ahSay('当前打开的是目录的提交历史——任意两版对比目前只对单个文件开放。');
      return;
    }
    openPairDiff(HISTPAIR.left, HISTPAIR.right, HIST.path);
  };
  el.querySelector('#histMode').onclick = () => histToggleMode();
  // 过滤框：打字就重问（350 毫秒停手再发，一次输入一串汉字不该发一串请求）；
  // 回车＝立刻；Esc 只在「框里还有字」时用来清字，不清就把整屏关掉（和 #edTreeQ 同一口径）。
  const qi = el.querySelector('#histQ');
  qi.oninput = () => { clearTimeout(histQT); histQT = setTimeout(histAskQuery, 350); };
  qi.onkeydown = (e) => {
    if (e.key === 'Enter') { clearTimeout(histQT); histAskQuery(); return; }
    if (e.key !== 'Escape' || !qi.value) return;
    e.preventDefault(); e.stopPropagation();
    qi.value = '';
    histAskQuery();
  };

  // 名单里可点的事：提交档点一条展开它的文件清单、点一个文件看这次提交里的两栏对比；
  // 汇总档点一个文件看这个需求的累计对比（把最早那次命中当左端一起带过去）。
  // 文件行尾那颗「记为左版」（第六十批）：先记一版，再点同一文件的另一版 → 任意两版精确对比。
  // 都用委托：名单是逐页追加的，逐条挂监听会在「更多」之后漏掉新来的那些行。
  const histBoxWire = (box) => {
    box.addEventListener('click', (e) => {
      const agg = e.target.closest('.hitage');
      if (agg) { e.preventDefault(); e.stopPropagation(); histOpenAgg(agg); return; }
      // 行上的「左」「右」：任意两版选择（第六十批改，替代文件清单里的两步流）
      const pb = e.target.closest('[data-op="left"],[data-op="right"]');
      if (pb) {
        e.preventDefault(); e.stopPropagation();
        const row = pb.closest('.histrow');
        const rev = row && row.dataset.rev;
        if (!rev) return;
        if (pb.dataset.op === 'left') HISTPAIR.left = HISTPAIR.left === rev ? '' : rev;
        else HISTPAIR.right = HISTPAIR.right === rev ? '' : rev;
        histPairPaint();
        return;
      }
      const file = e.target.closest('.histfile');
      if (file) { e.preventDefault(); e.stopPropagation(); openCommitDiff(file.dataset.rev, file.dataset.p, file.dataset.rel); return; }
      const row = e.target.closest('.histrow');
      if (row) { e.preventDefault(); e.stopPropagation(); histToggleRev(row); }
    });
    box.addEventListener('keydown', (e) => {
      if (e.key !== 'Enter' && e.key !== ' ') return;
      const agg = e.target.closest('.hitage');
      if (agg) { e.preventDefault(); histOpenAgg(agg); return; }
      const pb = e.target.closest('[data-op="left"],[data-op="right"]');
      if (pb) { e.preventDefault(); pb.click(); return; }
      const file = e.target.closest('.histfile');
      if (file) { e.preventDefault(); openCommitDiff(file.dataset.rev, file.dataset.p, file.dataset.rel); return; }
      const row = e.target.closest('.histrow');
      if (!row) return;
      e.preventDefault();
      histToggleRev(row);
    });
  };
  histBoxWire(el.querySelector('#histList'));
  histBoxWire(el.querySelector('#histAgg'));
  return el;
}

/** 汇总档里点一个文件：左端＝最早那次命中之前，右端＝最新那次命中之后（累计改动）。 */
function histOpenAgg(row) {
  openCommitDiff(row.dataset.rev, row.dataset.p, row.dataset.rel, row.dataset.from);
}

/** 历史浮层的层级只在这里计算，由 showModal/hideModal/histPlace 统一触发。
 *  口径：只跟着「锚点所在的那一层」走，不再因为对比层开着就强行抬到它上面。
 *  从抽屉树看历史 → 再打开文件/对比，后开的那一层压在前面，历史留在后面；关掉它历史还在原地。
 *  历史是从这一层里面点开的（锚点就在这一层里），才抬到该层之上，否则弹屏会被自己所在的层盖住。 */
function histZ(anchor) {
  const top = modalStack[modalStack.length - 1];
  if (top && !top.hidden && anchor && top.contains(anchor)) {
    const z = parseInt(top.style.zIndex, 10);
    if (!Number.isNaN(z)) return Math.min(119, z + 1);
  }
  for (let x = anchor; x && x !== document.body; x = x.parentElement) {
    const z = parseInt(getComputedStyle(x).zIndex, 10);
    if (!Number.isNaN(z) && z >= 50) return Math.min(109, z + 1);
  }
  return 49;
}
function histSyncZ(anchor) {
  const pop = $('#histPop');
  if (!pop || pop.hidden || !HIST.open) return;
  pop.style.setProperty('--hist-z', String(histZ(anchor || HIST.anchor)));
}
/** 把弹屏摆在图标旁边：默认在图标下面，下面放不下就翻到上面；左右夹在视口内，宽度不超过 420。
 *  层级跟着图标所在那一层走；手动拖过/拉过以后位置和尺寸不再归位，但层级仍每次同步。 */
function histPlace(anchor) {
  const pop = histPopEl();
  histSyncZ(anchor);
  // 用户手动拖过/拉过（HIST.pinned）之后不再自动归位——自动归位会把用户摆好的位置和尺寸冲掉。
  // 位置不归位不等于层级不管：commit 对比打开/关闭时仍需由上面的统一入口改层。
  if (HIST.pinned) return;
  const r = anchor.getBoundingClientRect();
  HIST.programmatic = true;
  // 汇总档一行要摆下状态、路径、命中次数、增删行与版本区间，420 宽会把路径挤成几个字——那一档放宽到 720。
  const w = Math.min(HIST.mode === 'files' ? 720 : 420, Math.max(280, window.innerWidth - 24));
  pop.classList.toggle('wide', HIST.mode === 'files');
  pop.style.width = w + 'px';
  pop.style.left = Math.max(8, Math.min(window.innerWidth - w - 8, r.right - w)) + 'px';
  const h = pop.offsetHeight;
  const below = r.bottom + 6, above = r.top - h - 6;
  const up = below + h > window.innerHeight - 8 && above > 8;
  pop.style.top = Math.max(8, up ? above : below) + 'px';
  requestAnimationFrame(() => { HIST.programmatic = false; });
}

function closeHist() {
  const pop = $('#histPop');
  if (pop) pop.hidden = true;
  HIST.open = false; HIST.busy = false; HIST.seq++; HIST.anchor = null;
  HIST.aggBusy = false; HIST.aggSeq++;      // 汇总那一发在飞的话也作废，别让它回来往关掉的屏里画
}

function openHist(path, anchor) {
  if (HIST.open && HIST.path === path && HIST.anchor === anchor) { closeHist(); return; }
  HIST.path = path; HIST.skip = 0; HIST.more = false; HIST.seq++; HIST.busy = false; HIST.anchor = anchor;
  HIST.anchorBox = anchor ? (anchor.closest('#edTree, #fsTree') || {}).id || 'edTree' : 'edTree';
  HISTPAIR.left = ''; HISTPAIR.right = '';   // 换节点：上一个文件的左右两版选择不带走
  HIST.q = '';                  // 换节点：上一个节点的过滤词不留着，否则新节点看着像「没提交」
  HIST.files.clear();               // 换了节点：上一层的提交明细不再复用
  // 换节点也回到提交档：上一个节点的汇总清单留在这儿＝把别的目录的文件念成这个目录的
  HIST.mode = 'revs'; HIST.listQ = null; HIST.listMeta = null; HIST.agg = null; HIST.aggSeq++; HIST.aggBusy = false;
  const pop = histPopEl();
  $('#histQ').value = '';
  histQStat();
  $('#histNm').textContent = baseName(path) || path;

  $('#histSub').textContent = path;
  $('#histSub').title = path;
  $('#histMeta').textContent = '读取中…';
  $('#histList').innerHTML = '';
  $('#histAgg').innerHTML = '';
  $('#histCount').textContent = '';
  $('#histMore').hidden = true;
  $('#histMore').disabled = true;
  histModeSync();
  pop.hidden = false;
  HIST.open = true;
  histPlace(anchor);
  histLoadPage();
}

/** 改了过滤词：回到第一页重取这一屏。
 *  正在取某一页时不抢——histLoadPage 的 finally 只在 seq 还相同时才把 busy 落回 false，
 *  这里抢先作废那一次就会把 busy 永久卡在 true（之后这一屏再也取不动）。所以等它落地，250 毫秒后重来。 */
function histAskQuery() {
  clearTimeout(histQT);
  if (!HIST.open) return;
  if (HIST.busy || HIST.aggBusy) { histQT = setTimeout(histAskQuery, 250); return; }
  const el = $('#histQ');
  HIST.q = el ? el.value.trim() : '';
  HIST.skip = 0;
  HIST.files.clear();          // 名单要重画：上一批展开过的提交明细跟着一起作废
  HIST.listQ = null;           // 提交那一档已经清空：切回来时得按新词重取，不能拿旧词的清单冒充
  HIST.listMeta = null; HIST.agg = null;   // 换了词：两档的旧结果都不能再拿来念
  const list = $('#histList');
  if (list) list.innerHTML = '';
  histQStat();
  if (HIST.mode === 'files') histLoadFiles();
  else histLoadPage();
}
/** 过滤中要在框旁边留一句话：名单空的时候，得说得出是「没匹配」还是「这个节点没提交过」。 */
function histQStat() {
  const st = $('#histQStat');
  if (!st) return;
  st.textContent = HIST.q ? `过滤「${HIST.q}」` : '';
  st.title = HIST.q ? `只列说明里含「${HIST.q}」的提交。清空输入框回到全部。` : '';
}

/** 取一页：skip 从当前已显示的条数起。晚回来的一发作废（用户可能已经点了别的节点）。 */
async function histLoadPage() {
  if (!HIST.open || HIST.busy) return;
  const seq = ++HIST.seq, path = HIST.path, skip = HIST.skip, q = HIST.q;
  const meta = $('#histMeta'), list = $('#histList'), cnt = $('#histCount'), more = $('#histMore');
  HIST.busy = true;
  more.disabled = true;
  try {
    const r = await jget('/api/vcs/log?limit=' + HIST_PAGE + '&skip=' + skip + '&path=' + encodeURIComponent(path)
      + (q ? '&q=' + encodeURIComponent(q) : ''));
    if (seq !== HIST.seq || !HIST.open) return;
    const es = r.entries || [];
    HIST.listQ = q;            // 这一份提交清单是按哪个词取的：汇总档切回来时据此判要不要重取
    HIST.listMeta = r;         // 切档时按当前档重念仓库那一行，不用再问一次接口
    meta.innerHTML = histMetaHtml(r);
    if (es.length) list.insertAdjacentHTML('beforeend', es.map(histRowHtml).join(''));
    if (!es.length && (r.note || r.error)) {
      list.insertAdjacentHTML('beforeend', `<div class="histempty muted small">${esc(r.note || r.error)}</div>`);
    }
    histPairPaint();   // 翻页/过滤重取后：屏上行的左/右选中态与底部按钮状态要跟上（选过的 rev 可能翻到屏外，选择不丢）
    HIST.skip = skip + es.length;
    HIST.more = !!r.more && es.length > 0;
    more.hidden = HIST.mode === 'files' || !HIST.more;
    more.disabled = false;
    if (HIST.mode !== 'files') {
      cnt.textContent = HIST.skip
        ? `已显示 ${HIST.skip} 条` + (HIST.more ? '' : ' · 已经到底了')
        : '';
    }
    if (HIST.anchor) histPlace(HIST.anchor);
  } catch (e) {
    if (seq !== HIST.seq || !HIST.open) return;
    HIST.listMeta = null;
    meta.innerHTML = '';
    list.insertAdjacentHTML('beforeend',
      `<div class="histempty err">读不到提交历史：${esc((e && e.message) || e)}</div>`);
  } finally {
    if (seq === HIST.seq) HIST.busy = false;
  }
}

function histMetaHtml(r) {
  if (r.error) return `<span class="err">${esc(r.error)}</span>`;
  if (!r.repo) return '';   // 不在仓库里：原因在下面那条 note 里说，这里不重复编一句
  return `<span class="pill ${esc(r.kind || '')}">${esc(r.kind === 'svn' ? 'svn' : 'git')}</span> `
    + `<code>${esc(r.repo)}</code>`
    + '<span class="muted"> · ' + (HIST.mode === 'files'
      ? `这一行自己的提交，按文件去重（最多汇总 ${HIST_AGG_CAP} 次）`
      : `这一行自己的提交（一页 ${HIST_PAGE} 条）`) + '</span>';
}

function histRowHtml(e) {
  const rev = String(e.rev == null ? '' : e.rev);
  const sub = e.subject || '（这次提交没有说明）';
  return `<div class="histrow" data-rev="${escA(rev)}" role="button" tabindex="0" aria-expanded="false"
      title="${escA(`${rev} · ${e.author || ''} · ${e.when || ''}\n${sub}\n点这一行：展开这次提交改了哪些文件（再点一次收起）\n要任意两版对比：点行上的「左」记旧版、「右」记新版，选好两边点底部「对比这两版」`)}">
    <div class="histtop"><span class="histcar" aria-hidden="true">▸</span>
      <span class="histrev">${esc(rev)}</span><span class="histwhen">${esc(e.when)}</span>
      <span class="histwho">${esc(e.author)}</span>
      <span class="histpair"><button class="ghost mini hpl" type="button" data-op="left"
          title="把这一版记为「左」（通常选旧的那版）。右边再选一版，就能看这个文件在这两版之间的精确差异">左</button><button
          class="ghost mini hpr" type="button" data-op="right"
          title="把这一版记为「右」（通常选新的那版）。左右都选好后，底部出「对比这两版」">右</button></span></div>
    <div class="histmsg">${esc(sub)}</div></div>`;
}
/** 任意两版选择态的重画（第六十批改）：提交行上的左/右高亮 + 底部「对比这两版」的可用性。 */
function histPairPaint() {
  const pop = document.querySelector('#histPop');
  if (!pop) return;
  const sh = s => s ? (String(s).length > 9 ? String(s).slice(0, 9) + '…' : String(s)) : '';
  pop.querySelectorAll('.histrow').forEach(row => {
    row.classList.toggle('pair-l', !!HISTPAIR.left && row.dataset.rev === HISTPAIR.left);
    row.classList.toggle('pair-r', !!HISTPAIR.right && row.dataset.rev === HISTPAIR.right);
  });
  const btn = pop.querySelector('#histPairGo'), st = pop.querySelector('#histPairSt');
  if (!btn || !st) return;
  const same = HISTPAIR.left && HISTPAIR.left === HISTPAIR.right;
  st.textContent = (!HISTPAIR.left && !HISTPAIR.right) ? ''
    : '左 ' + (sh(HISTPAIR.left) || '未选') + ' · 右 ' + (sh(HISTPAIR.right) || '未选') + (same ? '（两边是同一版）' : '');
  btn.hidden = !(HISTPAIR.left && HISTPAIR.right && !same);
}

/* ---------- 一条提交改了哪些文件（第四十八批） ----------
   点一条记录就地展开清单，不叠新层：这一屏回答的是「这次提交动了什么」，堆一个弹层反而挡住上面的记录。
   一次只展一条（照着左边那个三角转过去的那条），展开另一条时上一条自动收。
   点清单里的一个文件才进两栏对比（复用 #fdModal），左＝上一版（rev^ / r(rev-1)），右＝这次提交之后。 */
const HST_SHORT = { added: '增', deleted: '删', renamed: '名', modified: '改' };
function histCollapse(row) {
  row.classList.remove('open');
  row.setAttribute('aria-expanded', 'false');
  const box = row.nextElementSibling;
  if (box && box.classList.contains('histfiles')) box.remove();
}
function histToggleRev(row) {
  const rev = row.dataset.rev;
  if (!rev) return;
  if (row.classList.contains('open')) { histCollapse(row); return; }
  const opened = $('#histList .histrow.open');
  if (opened) histCollapse(opened);
  row.classList.add('open');
  row.setAttribute('aria-expanded', 'true');
  const box = document.createElement('div');
  box.className = 'histfiles';
  box.innerHTML = '<div class="histfmsg muted small">正在读这次提交改了哪些文件…</div>';
  row.after(box);
  histFillFiles(box, rev);
  if (HIST.anchor) histPlace(HIST.anchor);
}
/** 明细按 rev 缓存在这一屏里；晚回来的回包按「盒子还在不在」作废——换节点后整个名单已被清空，
 *  用户也可能已经点开另一条（上一条的盒子随之被移除）。 */
async function histFillFiles(box, rev) {
  const hit = HIST.files.get(rev);
  if (hit) { box.innerHTML = histFilesHtml(hit); if (HIST.anchor) histPlace(HIST.anchor); return; }
  let r;
  try { r = await jget('/api/vcs/commit?rev=' + encodeURIComponent(rev) + '&path=' + encodeURIComponent(HIST.path)); }
  catch (e) {
    if (!box.isConnected) return;
    box.innerHTML = `<div class="histfmsg err">读不到这次提交的明细：${esc((e && e.message) || e)}</div>`;
    return;
  }
  if (!box.isConnected) return;
  if (!r.error) HIST.files.set(rev, r);
  box.innerHTML = histFilesHtml(r);
  if (HIST.anchor) histPlace(HIST.anchor);
}
/** 文件清单：状态药丸 + 路径（改名带 →）+ 增删数。数不出来（svn、二进制、改名）就不摆「+0 −0」。 */
function histFilesHtml(r) {
  if (r.error) return `<div class="histfmsg err">${esc(r.error)}</div>`;
  const fs = r.files || [];
  if (!fs.length) return `<div class="histfmsg muted small">${esc(r.note || '这次提交没有改任何文件。')}</div>`;
  const rows = fs.map(f => {
    const rel = f.rel || f.abs || '';
    const st = f.status || '';
    const stTxt = HST_SHORT[st] || st;
    const label = f.oldRel && f.oldRel !== rel
      ? `${esc(f.oldRel)}<span class="hfarrow"> → </span>${esc(rel)}` : esc(rel);
    const num = f.binary ? '<span class="hfbn">二进制</span>'
      : (f.adds != null && f.dels != null
        ? `<span class="hfa">+${f.adds}</span><span class="hfd">−${f.dels}</span>` : '');
    return `<div class="histfile" role="button" tabindex="0"
        data-rev="${escA(r.rev || '')}" data-p="${escA(f.abs || '')}" data-rel="${escA(rel)}"
        title="${escA(`${rel}\n点开看这次提交里这个文件的两栏对比：左＝上一版，右＝这次提交之后（只读，不动工作区）\n要任意两版对比：回到提交列表，在行上用「左」「右」各选一版，底部点「对比这两版」`)}">
      ${stTxt ? `<span class="hfst vcs-${escA(st)}" title="${escA(VST_ZH[st] || st)}">${esc(stTxt)}</span>` : ''}
      <span class="hfpath">${label}</span><span class="hfnum">${num}</span></div>`;
  }).join('');
  return `<div class="histfhead">这次提交改了 ${fs.length} 个文件<span class="muted"> · 点一个看它这次改了什么</span></div>`
    + rows + (r.note ? `<div class="histfmsg muted small">${esc(r.note)}</div>` : '');
}

/* ---------- 跨提交按文件汇总 ----------
   同一个需求分几次提交、同一个文件反复出现时，按提交看要一条条点开才知道一共动了哪些文件。
   这一档把匹配过滤词的提交一次读完（后端一条命令，不是每个提交各问一次），按文件去重：
   一个文件一行，取最新那次命中，另记命中几次与最早那次；点一行进累计对比
   （左＝最早命中之前那一版，右＝最新命中那一版）。
   汇总的是匹配到的全部提交、不是当前这一页，所以这一档没有「更多」；超上限时后端报截断，这里照实念。
   提交那一档原样保留：两个容器各画各的，切回去不重取、不丢已展开的明细。 */

/** 切档：提交 ↔ 文件汇总。切回提交档时，那一份清单若是按别的词取的（或已被清空），按当前词重取。 */
function histToggleMode() {
  if (!HIST.open) return;
  HIST.mode = HIST.mode === 'files' ? 'revs' : 'files';
  histModeSync();
  if (HIST.mode === 'files') histLoadFiles();
  else if (HIST.listQ !== HIST.q) {
    HIST.skip = 0;
    HIST.files.clear();
    const list = $('#histList');
    if (list) list.innerHTML = '';
    histLoadPage();
  }
  if (HIST.anchor) histPlace(HIST.anchor);
}

/** 两档的可见性、按钮文字、「更多」与底部计数一次摆齐：状态写在按钮上，不靠用户记自己刚点了什么。 */
function histModeSync() {
  const files = HIST.mode === 'files';
  const btn = $('#histMode');
  if (btn) {
    btn.textContent = files ? '按提交看' : '按文件汇总';
    btn.setAttribute('aria-pressed', String(files));
    btn.title = files
      ? '回到按提交看：一条一条列提交记录，点一条展开它改了哪些文件，点文件看那一次提交里的对比。'
      : '把匹配到的所有提交按文件去重：一个文件一行，取最新那次命中，另记命中几次与最早那次。'
        + '点一行看这个需求的累计改动（最早命中之前 → 最新命中之后）。只读，不会动工作区。';
  }
  const list = $('#histList'), agg = $('#histAgg'), more = $('#histMore'), cnt = $('#histCount');
  if (list) list.hidden = files;
  if (agg) agg.hidden = !files;
  if (more) more.hidden = files || !HIST.more;
  // 仓库那一行的口径跟着档走：切回来不能还念着「按文件去重」（汇总还没到时先按提交档那一行的仓库信息念）
  const meta = $('#histMeta'), src = files ? (HIST.agg || HIST.listMeta) : HIST.listMeta;
  if (meta && src) meta.innerHTML = histMetaHtml(src);
  if (cnt) {
    cnt.textContent = files
      ? (HIST.agg ? histAggCount(HIST.agg) : '')
      : (HIST.skip ? `已显示 ${HIST.skip} 条` + (HIST.more ? '' : ' · 已经到底了') : '');
  }
}

function histAggCount(r) {
  if (!r || r.error) return '';
  return `汇总了 ${r.commits || 0} 次提交 · 去重后 ${(r.files || []).length} 个文件`
    + (r.truncated ? ' · 只算了最近这些' : '');
}

/** 取汇总：一次问完匹配到的所有提交。晚回来的一发作废（用户可能已换节点、改了词或切回提交档）。 */
async function histLoadFiles() {
  if (!HIST.open || HIST.aggBusy) return;
  const seq = ++HIST.aggSeq, path = HIST.path, q = HIST.q;
  const box = $('#histAgg'), cnt = $('#histCount'), meta = $('#histMeta');
  if (!box) return;
  HIST.aggBusy = true;
  box.innerHTML = '<div class="histempty muted small">正在把匹配到的提交按文件汇总…</div>';
  let r;
  try {
    r = await jget('/api/vcs/log/files?path=' + encodeURIComponent(path)
      + (q ? '&q=' + encodeURIComponent(q) : ''));
  } catch (e) {
    if (seq !== HIST.aggSeq || !HIST.open) return;
    HIST.aggBusy = false;
    box.innerHTML = `<div class="histempty err">汇总不了：${esc((e && e.message) || e)}</div>`;
    return;
  }
  if (seq !== HIST.aggSeq || !HIST.open) return;
  HIST.aggBusy = false;
  if (HIST.mode !== 'files') return;   // 已经切回提交档：别拿汇总的计数去盖那一档的「已显示 N 条」
  HIST.agg = r;
  if (meta) meta.innerHTML = histMetaHtml(r);
  box.innerHTML = histAggHtml(r);
  if (cnt) cnt.textContent = histAggCount(r);
  if (HIST.anchor) histPlace(HIST.anchor);
}

/** 汇总清单：口径恒显在头上（取哪一版、区间对比含不含别的提交），一行一个文件。 */
function histAggHtml(r) {
  if (r.error) return `<div class="histempty err">${esc(r.error)}</div>`;
  const fs = r.files || [];
  const head = `<div class="histfhead">匹配 ${r.commits || 0} 次提交 · 去重后 ${fs.length} 个文件`
    + '<span class="muted"> · 点一个看这个需求的累计改动</span></div>'
    + '<div class="histfmsg muted small">每个文件取最新那次命中。对比是「最早命中那次之前 → 最新命中那次之后」'
    + '两版之间的区间对比：区间里若有不匹配过滤词的提交，它们的改动也在这份对比里。'
    + '增删行是命中各次的合计（svn 数不出来，那一档不显示）。</div>';
  if (!fs.length) {
    return head + `<div class="histempty muted small">${esc(r.note || '没有可汇总的文件。')}</div>`;
  }
  const rows = fs.map(f => {
    const rel = f.rel || '';
    const st = f.status || '';
    const stTxt = HST_SHORT[st] || st;
    const label = f.oldRel && f.oldRel !== rel
      ? `${esc(f.oldRel)}<span class="hfarrow"> → </span>${esc(rel)}` : esc(rel);
    const num = f.binary ? '<span class="hfbn">二进制</span>'
      : (f.adds != null && f.dels != null
        ? `<span class="hfa">+${f.adds}</span><span class="hfd">−${f.dels}</span>` : '');
    const span = f.firstRev && f.firstRev !== f.latestRev
      ? `${esc(f.firstRev)} → ${esc(f.latestRev)}` : esc(f.latestRev || '');
    const tip = `${rel}\n命中 ${f.hits} 次 · 最新 ${f.latestRev || ''}（${f.latestWhen || ''} ${f.latestAuthor || ''}）`
      + `\n${f.latestSubject || ''}\n点开看累计改动：左＝${f.firstRev || ''} 之前那一版，右＝${f.latestRev || ''} 这一版`
      + '（只读，不动工作区）';
    return `<div class="hitage" role="button" tabindex="0"
        data-rev="${escA(f.latestRev || '')}" data-from="${escA(f.firstRev || '')}"
        data-p="${escA(f.abs || '')}" data-rel="${escA(rel)}" title="${escA(tip)}">
      <div class="histtop"><span class="hfst vcs-${escA(st)}" title="${escA(VST_ZH[st] || st)}">${esc(stTxt)}</span>
        <span class="hfpath">${label}</span><span class="hfnum">${num}</span></div>
      <div class="hagmeta"><span class="haghits">命中 ${f.hits} 次</span>
        <span class="hagrev">${span}</span><span class="hagwhen">${esc(f.latestWhen || '')}</span></div></div>`;
  }).join('');
  return head + rows + (r.note ? `<div class="histfmsg muted small">${esc(r.note)}</div>` : '');
}

/* 外点、Esc、滚动、改窗口大小都要收：小屏不拦主页面（不像模态框那样占着一整层）。
   滚动只收「弹屏外面」的：弹屏自己那份名单滚到底看更多条时不能自己被关掉；
   图标还在视口里就跟着挪，滚出视口才收。
   从这个弹屏里点开的对比层（#fdModal）压在最上面：点它、在它里面滚、按 Esc 都算「还在看这一屏」，
   先让模态栈去收那一层——否则每看一眼对比，回头就得从头再点开历史。 */
function histOverlayOwns(e) {
  const fm = $('#fdModal');
  return fdCtx.mode === 'commit' && fm && !fm.hidden && (!e || fm.contains(e.target));
}
document.addEventListener('mousedown', (e) => {
  if (!HIST.open) return;
  const pop = $('#histPop');
  if (pop && (pop.contains(e.target) || (HIST.anchor && HIST.anchor.contains(e.target)))) return;
  if (histOverlayOwns(e)) return;
  closeHist();
});
document.addEventListener('keydown', (e) => {
  if (!HIST.open || e.key !== 'Escape') return;
  if (histOverlayOwns(null)) return;      // 最上面那一层是这次提交的文件对比：Esc 交给模态栈先收它
  // 这一条挂在捕获阶段，比输入框自己的 onkeydown 先跑：过滤框里还有字时这一声 Esc 归它（清字），
  // 这里放行、不关整屏——否则「先清字再关屏」两次按键会合成一次，用户以为按错了。
  const qi = $('#histQ');
  if (qi && qi.value && e.target === qi) return;
  e.stopPropagation(); closeHist();
}, true);
window.addEventListener('scroll', (e) => {
  if (!HIST.open || !HIST.anchor) return;
  const pop = $('#histPop');
  if (pop && pop.contains(e.target)) return;
  if (histOverlayOwns(e)) return;
  const r = HIST.anchor.getBoundingClientRect();
  if (r.bottom < 32 || r.top > window.innerHeight - 32) { closeHist(); return; }
  histPlace(HIST.anchor);
}, true);
window.addEventListener('resize', () => { if (HIST.open && HIST.anchor) histPlace(HIST.anchor); });
function fsEntriesHtml(list, top) {
  return list.map(e => {
    const st = e.status || '', dir = !!e.directory;
    // 包内伪路径（jar!/com/x 这种）：磁盘上没有这个目录，「在资源管理器打开」给不出东西，不挂那枚按钮
    const pseudo = String(e.path).includes('!/');
    if (dir) {
      const expBtn = top ? expBtnHtml() : '';
      // 行末那两枚小图标只挂在「这一层自己就是仓库根」的目录上（分支与拉取都是仓库这一级的事，
      // 下面的子目录跟着所属仓库走，到处挂只会让人以为每个文件夹都能单独切一次）。
      // 唯一的例外是 svn 工作副本里的第一层已纳管目录：它的更新本来就按目录走，所以每一行都给一枚（第二十七批）。
      // 第五十一批：这枚标签本身也是一枚按钮——点它就在资源管理器里打开这个目录。
      // 样式一个字节不动（还是 .pill）：用户要的是「能点」，不是「换个样子」；只补光标与键盘可达。
      const pill = (v, why) => `<span class="pill ${esc(v)}" role="button" tabindex="0" data-reveal="${escA(e.path)}"`
        + ` aria-label="${escA('在资源管理器中打开这个 ' + v + ' 仓库目录')}"`
        + ` title="${escA(why + '\n点一下在资源管理器中打开这个文件夹（只开一个窗口，不改盘）')}">${esc(v)} 仓库</span>`;
      const badge = e.vcs
        ? pill(e.vcs, '这个文件夹自己就是一个 ' + e.vcs + ' 仓库根（它和它下面的东西都归这个仓库管）')
        : e.vcsIn
          ? pill(e.vcsIn, '这个文件夹已经纳入 svn 版本管理。svn 1.7 之后只有副本根带 .svn 标记，'
              + '子目录没有标记文件，所以它不是仓库根、但确实是一个能单独 svn update 的目录——那一枚更新只更这一个文件夹')
          : '';
      return `
      <div class="fsn dir" data-d="${escA(e.path)}" title="${escA(e.path + (st ? ' · ' + (VST_ZH[st] || st) : '') + (e.readable ? '' : '（不可读）'))}">
        <span class="tw">▸</span><span class="nm">${esc(e.name)}</span>
        ${fsStatusPill(st, e.statusCount || 0)}
        ${badge}${badge || pseudo ? '' : openDirBtnHtml(e.path)}${pseudo ? '' : fsActsHtml(e.path, e.vcs, e.vcsIn)}${pseudo ? '' : vcsAddDirBtnHtml(e.path)}${expBtn}${fsMoreBtnHtml()}${e.readable ? '' : '<span class="fsNote">无权限</span>'}</div>
      <div class="fsKids" hidden></div>`;
    }
    // jar/war/ear（第八十二批）：包文件行也挂 .fsKids，点行首的 ▸（或双击整行）展开包内条目——
    // 下级走 /api/fs/list 的包内分支（JarLens），包内虚拟树复用目录的同一套展开机制。
    // 其余行为与普通文件行一致（勾选/提交/历史照旧）：包本体还是盘上版本管理的文件。
    if (!dir && /\.(jar|war|ear)$/i.test(e.name)) {
      const on = fsSel.has(normAbs(e.path));
      if (st) fsSt.set(normAbs(e.path), st); else fsSt.delete(normAbs(e.path));
      return `<div class="fsn file jarfile" data-f="${escA(e.path)}" data-d="${escA(e.path)}" title="${escA(e.path + ' · ' + fmtSize(e.size)
        + (st ? ' · ' + (VST_ZH[st] || st) : '') + '（点 ▸ 或双击展开包内条目；包内只读，class 条目点开自动反编译）')}">
        <span class="tw jarx" role="button" tabindex="0" aria-label="展开包内条目" title="${escA('展开这个包里的文件与目录（包内只读；点包名其余部分仍是选中/勾选）')}">▸</span>${st ? `<span class="cpick ${on ? 'on' : ''}" role="checkbox" tabindex="0" aria-checked="${on}"
          data-vcs-act="pick" data-scope="fs" data-p="${escA(e.path)}" title="勾选这个文件，稍后在下面一起提交"></span>` : ''}<span class="nm">${esc(e.name)}</span>
        ${fsStatusPill(st, 0)}<span class="fsacts">${st === 'untracked' ? vcsAddBtnHtml(e.path) : ''}${mvnBtnHtml(e.path)}${histBtnHtml(e.path)}${fsMoreBtnHtml()}</span></div>
      <div class="fsKids" hidden></div>`;
    }
    // Maven 工程的 pom.xml（第八十三批）：也挂 .fsKids 与 ▸——点开是「Maven 依赖」那一层
    // （后端问 mvn 要 classpath，把依赖 jar 列成一行行的本地仓库绝对路径）。
    // 双击行为保持「打开这个 pom.xml 编辑」：不带 .jarfile，全局 dblclick 自然落到 openFile。
    if (!dir && /^pom\.xml$/i.test(e.name)) {
      const on = fsSel.has(normAbs(e.path));
      if (st) fsSt.set(normAbs(e.path), st); else fsSt.delete(normAbs(e.path));
      return `<div class="fsn file pomfile" data-f="${escA(e.path)}" data-d="${escA(e.path)}" title="${escA(e.path
        + (st ? ' · ' + (VST_ZH[st] || st) : '') + '（点 ▸ 展开 Maven 依赖 jar 清单，依赖可继续点开看类；双击仍是打开这个 pom）')}">
        <span class="tw jarx" role="button" tabindex="0" aria-label="展开 Maven 依赖" title="${escA('列出这个工程引用的依赖 jar（问 mvn 要 classpath）；依赖 jar 可继续点开看类（自动反编译）。第一次要跑一次 mvn，可能要等几秒')}">▸</span>${st ? `<span class="cpick ${on ? 'on' : ''}" role="checkbox" tabindex="0" aria-checked="${on}"
          data-vcs-act="pick" data-scope="fs" data-p="${escA(e.path)}" title="勾选这个文件，稍后在下面一起提交"></span>` : ''}<span class="nm">${esc(e.name)}</span>
        ${fsStatusPill(st, 0)}<span class="fsacts">${st === 'untracked' ? vcsAddBtnHtml(e.path) : ''}${mvnBtnHtml(e.path)}${histBtnHtml(e.path)}${fsMoreBtnHtml()}</span></div>
      <div class="fsKids" hidden></div>`;
    }
    const on = fsSel.has(normAbs(e.path));
    if (st) fsSt.set(normAbs(e.path), st); else fsSt.delete(normAbs(e.path));
    return `<div class="fsn file ${st ? 'vcs-' + escA(st) : ''}" data-f="${escA(e.path)}" title="${escA(e.path + ' · ' + fmtSize(e.size)
      + (st ? ' · ' + (VST_ZH[st] || st) : '') + '（双击打开看正文；单击选中，可勾选一起提交）')}">
        <span class="tw">·</span>${st ? `<span class="cpick ${on ? 'on' : ''}" role="checkbox" tabindex="0" aria-checked="${on}"
          data-vcs-act="pick" data-scope="fs" data-p="${escA(e.path)}" title="勾选这个文件，稍后在下面一起提交"></span>` : ''}<span class="nm">${esc(e.name)}</span>
        ${fsStatusPill(st, 0)}<span class="fsacts">${st === 'untracked' ? vcsAddBtnHtml(e.path) : ''}${mvnBtnHtml(e.path)}${histBtnHtml(e.path)}${fsMoreBtnHtml()}</span></div>`;
  }).join('');
}
/** 一层目录下面那几行说明。第二十八批改了口径：展开子层不再逐层重复「N 个文件夹 · M 个文件」，
 *  也不再每层念一遍「点文件夹继续往下展开，点文件看正文」——同一句话跟着每次展开重复一遍，
 *  除了把树拉长得让人往下滚，没有别的用处（用户原话：没太多意义）。
 *  仍然恒显的是「有状态要说」的那几种：这一层是空的、条目被截断（只列了前 400 条）、纳管情况读不到。
 *  版本库归属只在落到一棵树的顶层、或这一层跨进了另一个仓库（容器目录那种）时才念，同一个仓库往下钻不重复。
 *  @param top      这一层是不是一棵树的顶层
 *  @param repoUp   往上最近一层已经报过的版本库路径（同一条就不再报第二遍） */
function fsNoteHtml(r, top, repoUp) {
  const list = r.entries || [];
  const d = list.filter(x => x.directory).length, f = list.length - d;
  const repo = r.statusRepo && (top || !samePath(repoUp, r.statusRepo))
    ? `<div class="fsNote">版本库：${esc(r.statusKind === 'svn' ? 'svn' : 'git')} · <code>${esc(r.statusRepo)}</code>${
      r.statusNote ? ' · ' + esc(r.statusNote) : ''}</div>` : '';
  // 纳管情况问不成那一句话要恒显：少了它，界面只是「这一层没挂标识」，用户分不清是没纳入还是没读到。
  const kidNote = r.svnKidNote ? `<div class="fsNote">⚠ ${esc(r.svnKidNote)}</div>` : '';
  // 包根那一层（第八十二批）的说明后端随载荷带来：包内只读、内层包不展开这些边界在这句话说清
  const pkgNote = r.note ? `<div class="fsNote">${esc(r.note)}</div>` : '';
  const cnt = !list.length
    ? '<div class="fsNote">这一层是空的</div>'
    : top ? `<div class="fsNote">${d} 个文件夹 · ${f} 个文件${
      r.truncated ? ' · 条目过多，只列了前一部分' : ''}</div>` : '';
  return cnt + (r.truncated && list.length && !top ? '<div class="fsNote">条目过多，只列了前一部分</div>' : '') + repo + kidNote + pkgNote;
}
/** 这一层往上看，最近一层「已经报过版本库归属」的那条路径（容器目录里跨进另一个仓库要用它判断）。
 *  树容器自己（`#fsTree`／`#edTree`）也带这个标记，所以顶层报过一次后，同仓库的子层不会再报第二遍。 */
function repoAbove(kids) {
  for (let x = kids && kids.parentElement; x; x = x.parentElement) {
    if (x.dataset && x.dataset.repo) return x.dataset.repo;
  }
  return '';
}
/** 把 fsSel 里的勾选状态刷到当前 DOM（缓存过的整段 HTML 重新注入后也要调一次）。 */
function fsApplySel(root) {
  const box = root || document;
  box.querySelectorAll('.cpick[data-scope="fs"]').forEach(el => {
    el.classList.toggle('on', fsSel.has(normAbs(el.dataset.p)));
    el.setAttribute('aria-checked', fsSel.has(normAbs(el.dataset.p)) ? 'true' : 'false');
  });
  fsPaintGroups();   // 单点一个文件也要让上面组头的三态跟着变
  fsSyncBar();
}
function fsSyncBar() {
  const n = fsSel.size;
  const c = $('#fsSelCount'); if (c) c.textContent = '已勾选 ' + n + ' 个文件';
  // 同一份勾选同时养着两处入口：抽屉勾选条（#fsAdd/#fsCommit/#fsDelUntracked）与
  // 编辑器左栏头部那排图标（#edVcsAdd/#edVcsCommit/#edVcsDel，同一份 fsSel，不能一边亮一边灰）
  for (const id of ['#fsAdd', '#edVcsAdd', '#fsCommit', '#edVcsCommit']) {
    const b = $(id); if (b) b.disabled = !n;
  }
  const cl = $('#fsSelClear'); if (cl) cl.disabled = !n;
  // 「删未纳管」只在勾选里每一个都是未纳管时才放行：混合勾选时删一半、留一半，用户很难预期，
  // 而且「删除」是破坏性的，宁可让他先把已纳管的取消勾选，也不替他挑。
  const all = Array.from(fsSel.keys());
  const un = all.filter(k => fsSt.get(k) === 'untracked').length;
  const delTip = n === 0 ? '先勾选「未进行版本管理」里的文件（组头的框可以整组勾）'
    : un === n ? `删掉这 ${n} 个还没纳入版本管理的文件。会先列出逐条路径让你确认；删的是本地磁盘文件，不可恢复`
      : `勾选里有 ${n - un} 个不是「未纳管」（已纳管 / 状态未知）：这一步只删未纳管文件，请先把它们取消勾选`;
  for (const id of ['#fsDelUntracked', '#edVcsDel']) {
    const del = $(id);
    if (del) { del.disabled = n === 0 || un !== n; del.title = delTip; }
  }
}
function taskSelOf(id) {
  let m = taskSel.get(id);
  if (!m) { m = new Map(); taskSel.set(id, m); }
  return m;
}
function taskSyncBar(id) {
  const n = (taskSel.get(id) || new Map()).size;
  const c = $('#taskSelCount'); if (c) c.textContent = '已勾选 ' + n + ' 个';
  const b = $('#taskCommit'); if (b) { b.disabled = !n; b.dataset.task = id; }
  const a = $('#taskAdd'); if (a) { a.disabled = !n; a.dataset.task = id; }
  const cl = $('#taskSelClear'); if (cl) cl.disabled = !n;
}
function taskPicks(id) {
  return $$('#pane .dfile .cpick[data-scope="task"]').filter(el => el.dataset.task === id);
}
function taskApplySel(id) {
  const m = taskSel.get(id) || new Map();
  taskPicks(id).forEach(el => {
    el.classList.toggle('on', m.has(normAbs(el.dataset.p)));
    el.setAttribute('aria-checked', m.has(normAbs(el.dataset.p)) ? 'true' : 'false');
  });
  taskSyncBar(id);
}
/** 「全选主线」只勾不在此 group 里的（IDE/工具目录那一组默认不参与），与改动清单的折叠口径一致。 */
function taskPickAll(id) {
  const m = taskSelOf(id);
  taskPicks(id).forEach(el => {
    const f = el.closest('.dfile');
    if (f && f.closest('details.dnoise')) return;
    m.set(normAbs(el.dataset.p), el.dataset.p);
  });
  taskApplySel(id);
}
function taskPickClear(id) {
  taskSelOf(id).clear();
  taskApplySel(id);
}
/** 勾一个文件：scope=fs 走文件树那一份，scope=task 走这条任务那一份，两边互不影响。 */
function pickToggle(el) {
  // 组头的框（data-gk）先判：它管的是一整组，不是单个路径
  if (el.dataset.gk) { fsGroupToggle(el.dataset.gk); return; }
  const scope = el.dataset.scope, p = el.dataset.p || '';
  if (!p) return;
  if (scope === 'task') {
    const id = el.dataset.task || '';
    const m = taskSelOf(id), k = normAbs(p);
    if (m.has(k)) m.delete(k); else m.set(k, p);
    el.classList.toggle('on', m.has(k));
    el.setAttribute('aria-checked', m.has(k) ? 'true' : 'false');
    taskSyncBar(id);
  } else {
    const k = normAbs(p);
    if (fsSel.has(k)) fsSel.delete(k); else fsSel.set(k, p);
    el.classList.toggle('on', fsSel.has(k));
    el.setAttribute('aria-checked', fsSel.has(k) ? 'true' : 'false');
    fsPaintGroups();   // 单点一个文件也要让「改动清单」那些组头的三态跟着变，不然组框一直显示全勾
    fsSyncBar();
  }
}
/** 任务工作目录 + patch 里的相对路径 → 绝对路径（patch 用 '/'，Windows 目录用 '\'）。 */
function joinAbs(wd, rel) {
  const w = String(wd || '').replace(/[\\/]+$/, '');
  const r = String(rel || '').replace(/^[\\/]+/, '');
  if (!w) return r;
  if (!r) return w;
  const sep = w.indexOf('\\') >= 0 ? '\\' : '/';
  return w + sep + r.replace(/[\\/]+/g, sep);
}
/* ---------- 目录树的展开口径（#fsTree 与 #edTree 共用） ----------
   ① 收起只隐藏、不销毁：再展开还是原来那一层（含已经展开的下级），不用一层层重点。以前收起时
      `kids.innerHTML=''`，等于把用户展开过的层级全忘了——这正是「折起来再打开又要一级级展开」的根因。
   ② 每个一级目录行右侧一个按钮，「展开全部 / 收起全部」共用：子树里有展开项时收起，否则展开。
   ③ 展开全部有上限（目录数 / 深度）：到限就停手，并在那一层末尾写清停在哪，不静默假装全展开了。 */
const TREE_CAP = { dirs: 240, depth: 8 };
/** 展开 / 收起全部那一颗按钮里的两个小箭头：朝外（展开）与朝内（收起）各一组。
 *  用户要的是「只占一个地方」：同一颗按钮换图标，不再写「展开全部 / 收起全部」四个字占掉半行。 */
function expIconHtml(open) {
  return open
    ? '<span class="ch" aria-hidden="true">⌃</span><span class="ch" aria-hidden="true">⌄</span>'
    : '<span class="ch" aria-hidden="true">⌄</span><span class="ch" aria-hidden="true">⌃</span>';
}
function expBtnHtml() {
  return '<button class="ghost mini expbtn" type="button" aria-label="展开全部" title="展开这个目录下面所有文件夹（最多 '
    + TREE_CAP.dirs + ' 个目录 / ' + TREE_CAP.depth + ' 层）">' + expIconHtml(false) + '</button>';
}
function treeKidsOf(row) {
  const k = row && row.nextElementSibling;
  return k && k.classList && k.classList.contains('fsKids') ? k : null;
}
/** 只切可见性（quiet=true 时不逐个同步按钮文案，批量操作用）。 */
function treeSetOpen(row, open, quiet) {
  const k = treeKidsOf(row);
  if (!k) return null;
  k.hidden = !open;
  const a = row.querySelector('.tw');
  if (a) a.textContent = open ? '▾' : '▸';
  if (!quiet) expSync();
  return k;
}
/** 这一层此刻是不是展开着。第二十二批把口径改了：**本层下级可见就算展开**，不再只看「下级里还有没有
 *  更深的展开层」。以前一个目录只展开到第一层（下面没有更深层开着）时，按钮仍显示「展开全部」，
 *  点一下又是往下摊——用户看到的是「明明已经展开，按钮却还是展开」。 */
function treeOpen(row) {
  const k = treeKidsOf(row);
  return !!(k && !k.hidden);
}
function treeDirectDirs(kids) {
  return [...kids.children].filter(x => x.classList && x.classList.contains('fsn') && x.classList.contains('dir'));
}
/** 保证这一行的下级已经画出来（不管可见性）。loader 返回 true 才算画成。 */
async function treeEnsure(el, load) {
  const k = treeKidsOf(el);
  if (!k || k.dataset.once === '1') return k;
  let ok = false;
  try { ok = await load(el, k); } catch (e) { /* loader 自己把原因写进那一层 */ }
  if (ok) k.dataset.once = '1';
  return k;
}
/** 小并发池：展开全部是逐层发 /api/fs/list，串行会被目录数拖成好几秒。 */
async function treePool(items, n, fn) {
  let i = 0;
  await Promise.all(Array.from({ length: Math.min(n, items.length) }, async () => {
    while (i < items.length) { const it = items[i++]; await fn(it); }
  }));
}
async function treeExpandAll(row, load) {
  let loaded = 0, clipped = false;
  let level = [row], depth = 0;
  while (level.length && loaded < TREE_CAP.dirs) {
    const slice = level.slice(0, TREE_CAP.dirs - loaded);
    if (level.length > slice.length) clipped = true;
    await treePool(slice, 6, async (el) => {
      if (!treeSetOpen(el, true, true)) return;
      await treeEnsure(el, load);
      loaded++;
    });
    if (depth + 1 > TREE_CAP.depth) {
      clipped = clipped || level.some(el => {
        const k = treeKidsOf(el);
        return !!(k && treeDirectDirs(k).length);
      });
      break;
    }
    level = level.flatMap(el => { const k = treeKidsOf(el); return k ? treeDirectDirs(k) : []; });
    depth++;
  }
  if (level.length && loaded >= TREE_CAP.dirs) clipped = true;
  const k = treeKidsOf(row);
  if (k) {
    const old = k.querySelector(':scope > .expnote');
    if (old) old.remove();
    if (clipped) {
      const n = document.createElement('div');
      n.className = 'fsNote expnote';
      n.textContent = `展开全部停在这里：这一遍展开了 ${loaded} 个目录、最深 ${depth} 层（一次最多 ${TREE_CAP.dirs} 个目录 / ${TREE_CAP.depth} 层）。`
        + '再点一次这个按钮可以从当前这层继续；也可以单独点某个文件夹。';
      k.appendChild(n);
    }
  }
  expSync();
}
function treeCollapseAll(row) {
  const k = treeKidsOf(row);
  if (!k) return;
  for (const x of k.querySelectorAll('.fsKids')) {
    x.hidden = true;
    const a = x.previousElementSibling && x.previousElementSibling.querySelector('.tw');
    if (a) a.textContent = '▸';
  }
  treeSetOpen(row, false, true);     // 自己这一层也收起来；按钮还在这一行，点一下就能再展开
  expSync();
}
/** 同步所有「展开全部 / 收起全部」按钮的状态（按当前 DOM 的真实状态算，不另存一份状态）。
 *  文案收成两个小箭头：图标本身就是状态，title / aria-label 说清点下去会发生什么。 */
function expSync() {
  document.querySelectorAll('.expbtn').forEach(btn => {
    const row = btn.closest('.fsn.dir');
    if (!row) return;
    const open = treeOpen(row);
    btn.innerHTML = expIconHtml(open);
    btn.classList.toggle('open', open);
    btn.setAttribute('aria-label', open ? '收起全部' : '展开全部');
    btn.title = open
      ? '把这个目录下面所有已经展开的层级一起收起来（连同这一层）；收起的层级都记着，再展开还是原来那一层'
      : '展开这个目录下面所有文件夹（最多 ' + TREE_CAP.dirs + ' 个目录 / ' + TREE_CAP.depth + ' 层，超了会写清停在哪）';
  });
}
async function fsToggle(el) {
  const kids = el.nextElementSibling;
  if (!kids || !kids.classList.contains('fsKids')) return;
  if (!kids.hidden) { treeSetOpen(el, false); return; }
  treeSetOpen(el, true, true);
  await treeEnsure(el, fsKidsLoad);
  expSync();
}
/** 抽屉那棵树的加载器：命中缓存直接注入，否则拉一层。
 *  缓存里连「这一层报过的版本库」一起存（第二十八批）：子层要不要重复那行「版本库：…」，
 *  问的是往上最近一层报过什么，重画缓存时也得拿得到同一个答案。 */
async function fsKidsLoad(el, kids) {
  const p = el.dataset.d || el.dataset.f;
  // 包文件与包内虚拟层（第八十二批）不吃 memo：包会在平台外被重新打包（mvn package），条目名单要每次真问
  // （走一遍中央目录毫秒级，绕过缓存不伤体验）；磁盘目录照旧缓存。
  // pom.xml 的依赖层（第八十三批）也不吃：mvn 答案在后端按 pom 修改时间缓存，前端绕开 memo
  // 才能在「重新展开」时把后端新算的清单与 note（缓存命中/重算了）如实摆出来。
  const pkg = el.classList.contains('jarfile') || el.classList.contains('pomfile') || p.indexOf('!/') >= 0;
  if (!pkg && fsMemo.has(p)) {
    const c = fsMemo.get(p);
    kids.innerHTML = c.html; kids.dataset.repo = c.repo || ''; kids.dataset.rk = c.rk || ''; fsApplySel(kids); return true;
  }
  kids.innerHTML = '<div class="fsNote">读取中…</div>';
  try {
    const r = await fsList(p);
    const html = fsEntriesHtml(r.entries || [], samePath(p, fsRoot))
      + fsNoteHtml(r, samePath(p, fsRoot), repoAbove(kids));
    kids.dataset.repo = r.statusRepo || repoAbove(kids);
    // 这一层属于 git 还是 svn：行是兄弟结构（行＋.fsKids），右键往上爬 DOM 撞不到仓库根的药丸，
    // 所以把仓库形态记在每一层 .fsKids 上，fsRowRepoKind 爬到它就能认出「任意子目录/文件」的仓库类型
    kids.dataset.rk = r.statusKind || '';
    if (!pkg) fsMemo.set(p, { html, repo: kids.dataset.repo, rk: kids.dataset.rk });
    kids.innerHTML = html; fsApplySel(kids);
    return true;
  } catch (e) {
    kids.innerHTML = '<div class="err">' + esc(e.message) + '</div>';
    return false;
  }
}
/* 一个委托监听挂在容器上，不给每个 .fsn.dir 逐个绑。
   以前是渲染完一层就 wireFs() 绑一次，可懒加载注入的下级节点没人绑——点第二级毫无反应，
   看着就是「只能展开一级」。委托不管节点是谁、什么时候插入的，都能点到。 */
$('#fsTree').addEventListener('click', (e) => {
  // 「打开目录」要排在最前：它可能是一枚标签（仓库行）或一枚按钮（未纳管行），
  // 两者都不能再落到下面「点这一行展开目录」那一条上
  const rv = e.target.closest('[data-reveal]');
  if (rv) { e.preventDefault(); e.stopPropagation(); revealDir(rv.dataset.reveal, rv.tagName === 'BUTTON' ? rv : null); return; }
  const br = e.target.closest('[data-br]');
  if (br) { e.preventDefault(); e.stopPropagation(); openBranchModal(br.dataset.br, br); return; }
  const up = e.target.closest('[data-up]');
  if (up) { e.preventDefault(); e.stopPropagation(); openUpdateModal(up.dataset.up); return; }
  // 「历史」这一枚每一行都有：点它只弹那一张小屏，不许顺带把这一行当成点目录展开 / 打开文件
  const hi = e.target.closest('[data-hist]');
  if (hi) { e.preventDefault(); e.stopPropagation(); openHist(hi.dataset.hist, hi); return; }
  // 包文件行的 ▸（第八十二批）：只展开包内条目，不落到下面「点目录展开」与全局选中那几条上
  const jx = e.target.closest('.jarx');
  if (jx) { e.preventDefault(); e.stopPropagation(); fsToggle(jx.closest('.fsn')); return; }
  const exp = e.target.closest('.expbtn');
  if (exp) { e.preventDefault(); e.stopPropagation(); treeExpClick(exp.closest('.fsn.dir'), fsKidsLoad); return; }
  const dir = e.target.closest('.fsn.dir');
  if (dir) fsToggle(dir);
});
/** 一级目录行那个按钮：子树里有展开项就收起，否则展开全部。 */
async function treeExpClick(row, load) {
  if (!row) return;
  const btn = row.querySelector('.expbtn');
  const open = treeOpen(row);
  if (btn) btn.disabled = true;
  try {
    if (open) treeCollapseAll(row);
    else await treeExpandAll(row, load);
  } finally {
    if (btn) btn.disabled = false;
    expSync();
  }
}
async function loadFsTree(fresh) {
  if (fsView === 'flat') { await loadFsChanges(fresh); return; }
  // 这一趟要画目录树 ⇒ 把还在路上的那份改动清单判废。两档共用 #fsTree 一个容器，
  // 清单那一趟要两三秒（一个仓库一条 status），不涨 seq 就会晚到一步、把刚画好的树整个盖掉：
  // 按钮上写着「目录树」，屏幕上却是清单那份 HTML（实测到的正是这个）。
  fsFlat.seq++;
  const box = $('#fsTree');
  if (!box) return;
  const dir = selWs || '';
  if (dir === fsRoot && box.innerHTML) { fsApplySel(box); return; }   // 同一个目录不重复拉（切会话时会走到这里）
  // 换了工作区就把文件树那份勾选清掉：勾选是按绝对路径存的，留着上一个工作区的会让「提交」跨目录。
  // 刷新（fsRoot 被置空后回到这里）不算换工作区，勾选保留。
  if (dir !== fsRoot && fsRoot) { fsSel.clear(); fsSt.clear(); fsSyncBar(); }
  const fsPrevScroll = box.scrollTop;   // 重画 innerHTML 会把滚动位置归零：同一个工作区重开时放回原位
  fsRoot = dir; fsMemo.clear();
  // 行爬不到仓库标签时的兜底口径（第八十一批）：工作副本根自己不是一行，挂在头部（fsPaintRootVcs），
  // 于是树里第一层的文件行、以及父链上没有 pill 的行，往外爬一路爬到 #fsTree 也见不到标签——
  // 右键的 svn「更新」条目就漏了。树的仓库形态记在容器上（与 dataset.repo 同一处），爬到容器就取它。
  box.dataset.rk = '';
  fsPaintPath(dir);
  fsPaintRootVcs(dir, '');
  if (!dir) {
    box.innerHTML = '<div class="muted">上面点一个工作区名字，这里就列出它下面的文件夹与文件；点文件夹逐级展开。</div>';
    return;
  }
  box.innerHTML = '<div class="muted">读取中…</div>';
  try {
    const r = await fsList(dir, fresh);
    // 反向的同一档race：这一趟回来的路上用户可能已经切到「改动清单」或换了工作区，
    // 照样画就会把那一屏盖掉。两档共用一个容器，谁画之前都要再问一次「现在还是我那档吗」。
    if (fsView !== 'tree' || (selWs || '') !== dir) return;
    fsPaintRootVcs(dir, r.vcs || '');
    box.innerHTML = fsEntriesHtml(r.entries || [], true) + fsNoteHtml(r, true, '');
    box.dataset.repo = r.statusRepo || '';      // 顶层报过的归属：子层同仓库不再重复那一行
    box.dataset.rk = r.statusKind || '';        // 爬不到行上标签的行（第一层文件等）从这里取仓库形态
    fsApplySel(box);
    expSync();
    // 失效口（改名/粘贴/重读）重画前记下的摊开名单按原样摊回去——以前一刷新全缩回去（第六十四批，用户点单）
    const fsKeep = fsReopen.length
      ? (() => { const l = fsReopen; fsReopen = []; return treeKeepOpen(box, fsKidsLoad, l).catch(() => { }); })()
      : Promise.resolve();
    fsKeep.finally(() => {
      box.scrollTop = Math.min(fsPrevScroll, Math.max(0, box.scrollHeight - box.clientHeight));
      histReanchor(box);
    });
    // 改动清单预热（第五十六批）：抽屉一打开/一换工作区，就把这份工作区的清单在后台备好——
    // 等你点「改动清单」时后端已经是热的（仓库快照与找仓库缓存 30 秒滑动续期），点了基本即现。
    // 冷跑的大头是每仓库一次进程启动，机器忙时单条能到数秒（实测日志 4.6 秒/仓库），不能让用户在点击那一刻现等。
    // 发出去就不管：失败静默（清单那档自己有报错路径），也不挡目录树的任何事。
    if (dir) setTimeout(() => { jget('/api/fs/changes?path=' + encodeURIComponent(dir)).catch(() => {}); }, 80);
  } catch (e) { if (fsView === 'tree' && (selWs || '') === dir) box.innerHTML = '<div class="err">' + esc(e.message) + '</div>'; return; }
}
$('#fsRefresh').onclick = () => { fsInvalidate(true); };   // 失效口顺带把这一栏按 fresh 重画（勾选由重画里 fsApplySel 接回）
$('#fsCommit').onclick = () => openCommit('fs', '');
$('#fsAdd').onclick = () => openCommit('fs', '');
$('#fsSelClear').onclick = () => { fsSel.clear(); fsApplySel(); };

/* ================= 一级目录上的「切分支」 =================
   点开来要一眼看清四件事：仓库是哪个、当前在哪条分支、有几处未提交改动挡着、这一步实际会跑哪一条命令。
   写操作的边界在后端（只认本地已有分支、脏就先拦、不 -b、不 --force、不 stash、不 rebase），
   界面这边不重复判、也不粉饰：后端说没切就说没切，把原因原样贴出来。 */
const BR = { dir: '', repo: '', head: null, to: '', fromRemote: false,
  dirty: 0, untracked: 0, fixU: [], done: false };
async function openBranchModal(dir, btn) {
  BR.dir = dir; BR.repo = ''; BR.head = null; BR.to = ''; BR.fromRemote = false;
  BR.dirty = 0; BR.untracked = 0; BR.fixU = []; BR.done = false;
  $('#brRepo').textContent = baseName(dir) + ' · 读取中…';
  $('#brNow').textContent = '正在问这个仓库的分支（只读：一条 git branch、一条 git status）…';
  $('#brWarn').hidden = true; $('#brErr').hidden = true; $('#brList').innerHTML = '';
  $('#brFix').hidden = true; $('#brFix').innerHTML = '';
  $('#brRule').textContent = ''; $('#brGo').disabled = true; $('#brGo').textContent = '切过去';
  $('#brSt').textContent = '这一步会把这个目录里的文件换成分支上那一版；未纳管文件不动，已纳管的改动会先让 git 原样带过去。';
  if (btn) btn.disabled = true;
  showModal($('#brModal'));
  let r;
  try { r = await jget('/api/vcs/branches?path=' + encodeURIComponent(dir)); }
  catch (e) { $('#brNow').textContent = '读不到分支：' + ((e && e.message) || e); if (btn) btn.disabled = false; return; }
  if (btn) btn.disabled = false;
  BR.repo = r.repo || dir; BR.head = r.head || null;
  BR.dirty = r.dirtyCount == null ? -1 : Number(r.dirtyCount);
  BR.untracked = r.untrackedCount == null ? -1 : Number(r.untrackedCount);
  $('#brRepo').textContent = baseName(BR.repo) + ' · ' + (r.kind || '不是仓库');
  const headTxt = r.detached ? '游离 HEAD（不在任何分支上）' : (r.head || '未读到');
  $('#brNow').innerHTML = `目录：<code>${esc(dir)}</code><br>仓库：<code>${esc(BR.repo)}</code>`
    + ` · 当前分支：<b>${esc(headTxt)}</b>`
    + ` · 已纳管未提交：${BR.dirty < 0 ? '<b>没查到</b>（git status 没跑成，这一步不会硬来）'
      : BR.dirty + ' 个文件'}`
    + ` · 未纳管：${BR.untracked < 0 ? '<b>没查到</b>' : BR.untracked + ' 个文件（不挡切换）'}`
    + (r.note ? `<br><span class="muted">${esc(r.note)}</span>` : '');
  const dirty = BR.dirty > 0;
  const untracked = BR.untracked > 0;
  // 「没读到」与「没有」是两件事：git 那边连 status 都没跑成时，脏不脏、有几条分支都不知道，
  // 这时候念「先去提交改动」或「这个仓库没有分支」都是把探针自己没问出来的账算到用户仓库头上。
  const unreadable = BR.dirty < 0;
  const sample = (r.dirtySample || []).join('、') + (BR.dirty > (r.dirtySample || []).length ? ' 等' : '');
  if (unreadable) {
    $('#brWarn').hidden = false;
    $('#brWarn').innerHTML = '<b>现在切不了</b>：这个仓库此刻的状态没读到（上面那句「读不到分支清单」就是它的原话）。'
      + '读不到就不切——平台不猜它脏不脏，也不替你 stash、不会 --force。先把那一行报的原因修好再回来。';
  } else if (dirty) {
    $('#brWarn').hidden = false;
    $('#brWarn').innerHTML = `<b>有 ${BR.dirty} 处已纳入版本管理的未提交改动</b>（${esc(sample)}）。`
      + '点「切过去」时，git 会先把<b>与目标分支不冲突</b>的改动原样带过去；会打架的，git 当场点名，'
      + '这里会列出挡路的文件：可以打开自己合并，或逐个放弃本地改动，然后点「重新切一次」。'
      + '<b>平台不 stash、不 --force、不会替你把改动丢掉。</b>';
  } else if (untracked) {
    $('#brWarn').hidden = false;
    $('#brWarn').innerHTML = `<b>有 ${BR.untracked} 个还没纳入版本管理的文件</b>：它们不挡切分支，会原样留在工作区。`
      + '只有目标分支里正好有同名文件时 git 才会拦住；届时就地列出那几个文件，可以一并删掉再切。';
  }
  const bs = r.branches || [];
  const rb = r.remoteBranches || [];
  const remNames = [...new Set(rb.map(x => x.remote))];
  const localHtml = bs.length ? bs.map(b => `
    <label class="chk brrow ${b === r.head ? 'cur' : ''}" data-b="${escA(b)}">
      <input type="radio" name="brto" value="${escA(b)}" ${b === r.head ? 'disabled' : ''}>
      <span class="nm">${esc(b)}</span>${b === r.head ? '<span class="pill readonly">当前在这条</span>' : ''}</label>`).join('') : '';
  // 远端那一组：只列已经 fetch 下来的那份快照（后端读 refs/remotes，不发网络请求）。
  // 本地已有同名分支的，点它是切本地那条——界面先把这件事写出来，别让人以为又要建一次。
  const remoteHtml = rb.length ? rb.map(x => {
    const cur = x.hasLocal && x.name === r.head;
    return `
    <label class="chk brrow ${cur ? 'cur' : ''}" data-b="${escA(x.ref)}" data-remote="1" data-leaf="${escA(x.name)}"
      data-haslocal="${x.hasLocal ? '1' : '0'}"
      title="${escA(x.ref + (x.hasLocal ? '（本地已有同名分支 ' + x.name + '，切的是本地那条）' : '（会新建本地跟踪分支 ' + x.name + '）'))}">
      <input type="radio" name="brto" value="${escA(x.ref)}" data-remote="1" ${cur ? 'disabled' : ''}>
      <span class="nm">${esc(x.ref)}</span>
      <span class="pill">远端</span>${x.hasLocal
        ? `<span class="pill readonly">本地已有同名</span>` : ''}${cur ? '<span class="pill readonly">当前在这条</span>' : ''}</label>`;
  }).join('') : '';
  // 两组各自可收缩（第二十六批）：一个仓库有五十几条远端分支时，这一屏拉得看不到底。
  // 本地那一组一般几条，默认摊开；远端超过 6 条就先收起来，条数与「已选哪条」都写在组头上，
  // 收缩不等于把状态藏起来——不收的时候也照样看得见有几条。
  const grp = (id, title, meta, body, open) => `<details class="brgrp" id="${id}" data-g="${escA(title)}"${open ? ' open' : ''}>`
    + `<summary><span class="ar">▸</span><b>${esc(title)}</b><span class="muted">${meta}</span></summary>`
    + `<div class="brgrpbody">${body}</div></details>`;
  $('#brList').innerHTML = (bs.length || rb.length)
    ? grp('brgLocal', '本地分支', `${bs.length} 条 · 灰的那条是当前分支`,
        localHtml || '<div class="muted small">这个仓库没有可切的本地分支</div>', true)
      + (rb.length ? grp('brgRemote', '远程分支',
          `${esc(remNames.join('、'))} · ${rb.length} 条 · 上次 fetch 的快照（平台不自动 fetch）`,
          remoteHtml, rb.length <= 6) : '')
    : '<div class="muted">' + (unreadable
      ? '分支名单也没读到（原因见上面那句原话）——这不是「这个仓库没有分支」，是这一趟压根没问出来。'
      : '这个仓库没有可切的分支' + (r.kind === 'svn' ? '（svn 没有这一步）' : '') + '。') + '</div>';
  brMarkSel();
  $('#brRule').innerHTML = '只跑你点的那一条：本地分支＝<code>git checkout &lt;分支&gt;</code>；'
    + '远端分支＝<code>git checkout -b &lt;同名本地分支&gt; --track &lt;远端&gt;/&lt;分支&gt;</code>'
    + '（本地已有同名分支就切本地那条，不重建）。不 fetch、不 stash 你的改动、不 --force、不 rebase、不改任何配置。';
  if ((!bs.length && !rb.length) || unreadable || r.kind !== 'git') {
    $('#brGo').disabled = true;
    $('#brGo').title = unreadable ? '这个仓库的状态没读到，这一步不切'
      : '没有可切的目标分支';
  }
}
/** 组头恒显「已选：xxx」：收缩起来的那一组，选中的分支照样看得见（不靠展开回去核对）。 */
function brMarkSel() {
  const list = $('#brList');
  if (!list) return;
  const checked = list.querySelector('input[name="brto"]:checked');
  list.querySelectorAll('details.brgrp').forEach(d => {
    const old = d.querySelector('summary .brpick');
    if (old) old.remove();
    if (!checked || !d.contains(checked)) return;
    const s = d.querySelector('summary');
    if (s) s.insertAdjacentHTML('beforeend', '<span class="brpick">已选：' + esc(checked.value) + '</span>');
  });
}
$('#brList').addEventListener('change', (e) => {
  const radio = e.target.closest('input[name="brto"]');
  if (!radio) return;
  BR.to = radio.value;
  BR.fromRemote = radio.dataset.remote === '1';
  BR.done = false; BR.fixU = [];
  $('#brFix').hidden = true; $('#brFix').innerHTML = '';
  $('#brGo').textContent = '切过去';
  const row = radio.closest('.brrow');
  // 远端那一行点下去到底跑哪条命令：本地已有同名分支＝切本地那条（不重建），没有才建跟踪分支。
  // 这里必须按行上记的事实念，不能一律写「建跟踪分支」——那会把「切本地」念成「新建」。
  const leaf = BR.fromRemote ? row.dataset.leaf : BR.to;
  const hasLocal = BR.fromRemote && row.dataset.haslocal === '1';
  const cmd = !BR.fromRemote ? 'git checkout ' + BR.to
    : hasLocal ? 'git checkout ' + leaf : 'git checkout -b ' + leaf + ' --track ' + BR.to;
  $('#brGo').disabled = false;
  $('#brGo').title = '跑 ' + cmd + '（当前 ' + (BR.head || '未读到') + ' → ' + leaf + '）';
  $('#brSt').textContent = '这一步会跑：' + cmd + '，把 ' + BR.repo + ' 里的文件换成'
    + (BR.fromRemote && !hasLocal ? '远端 ' + BR.to + ' 上的版本（并建一条同名的本地跟踪分支）。' : '那条分支上的版本。');
  brMarkSel();
});
/** git 拒绝切时，把点名的挡路文件摊成两段：已纳管的可打开/放弃，未纳管的可删除。
 *  只有 git 自己点名的路径才出现在这里，前端不按规矩猜「哪些文件可能冲突」。 */
function brShowFix(bt, bu, raw) {
  const row = (p, canFix) => `<div class="fixrow"><span class="fp">${esc(p)}</span>`
    + (canFix
      ? `<button class="ghost mini" data-br-open="${escA(p)}" title="在编辑器里打开这个文件，自己合并到不再和 git 打架">打开</button>`
        + `<button class="ghost mini" data-br-discard="${escA(p)}" title="把这个文件恢复成当前分支已提交的版本；已暂存与未暂存的改动都会丢，不可恢复">放弃本地改动</button>`
      : '')
    + `</div>`;
  let h = '';
  if (bt.length) {
    h += `<div class="fixhd"><b>${bt.length} 个已纳管文件：两边的改动会打架</b>`
      + '<span class="muted">git 不会覆盖你的改动。打开文件自己合并，或放弃这个文件的本地改动，然后点「重新切一次」。</span></div>'
      + `<div class="fixlist">${bt.map(p => row(p, true)).join('')}</div>`;
  }
  if (bu.length) {
    h += `<div class="fixhd"><b>${bu.length} 个未纳管文件：会被目标分支覆盖</b>`
      + '<span class="muted">这些文件没进版本库，git 既不带走也不覆盖。删掉它们（只这几个）或自己移走，然后重试。</span></div>'
      + `<div class="fixlist">${bu.map(p => row(p, false)).join('')}`
      + `<div class="fixrow"><span class="fp">删除只动本地磁盘，不可恢复</span>`
      + `<button class="ghost mini" id="brDelU" title="删除上面这几个未纳管文件，然后自动重新切一次">删除这几个未纳管文件</button></div></div>`;
  }
  if (raw) h += `<details class="hint" style="margin-top:6px"><summary>git 原话</summary><div class="raw">${esc(raw)}</div></details>`;
  BR.fixU = bu.slice();
  $('#brFix').innerHTML = h;
  $('#brFix').hidden = false;
}
/** 处理掉一个挡路文件后再切一次：切成了会走成功那一档，没切成会把剩下的重新列出来。 */
function brRetry() {
  BR.done = false;
  if (!$('#brGo').disabled && BR.to) $('#brGo').click();
}
$('#brFix').addEventListener('click', async (e) => {
  const op = e.target.closest('[data-br-open]');
  if (op) { openFile(op.dataset.brOpen); return; }   // 编辑器叠在这一层上面，关掉后还回到这里
  const dis = e.target.closest('[data-br-discard]');
  if (dis) {
    if (dis.dataset.arm !== '1') {                    // 破坏性动作要两下：第一下只改成确认态
      dis.dataset.arm = '1'; dis.classList.add('arm'); dis.textContent = '再点一次确认放弃';
      setTimeout(() => {
        if (!dis.isConnected) return;
        dis.dataset.arm = ''; dis.classList.remove('arm'); dis.textContent = '放弃本地改动';
      }, 6000);
      return;
    }
    dis.disabled = true;
    let r;
    try { r = await jpost('/api/vcs/discard', { paths: [dis.dataset.brDiscard] }, riskHdr('vcs.discard')); }
    catch (err) {
      dis.disabled = false;
      $('#brSt').textContent = '放弃本地改动失败：' + ((err && err.message) || err);
      return;
    }
    if (!r || !r.ok) {
      dis.disabled = false;
      const why = (r && (r.error
        || (r.groups || []).flatMap(g => g.blocked || []).map(b => b.reason).filter(Boolean)[0])) || '后端没给原因';
      $('#brSt').textContent = '没有放弃：' + why;
      return;
    }
    BR.dirty = Math.max(0, BR.dirty - 1);
    $('#brSt').textContent = '已放弃这个文件的本地改动，正在重新切…';
    brRetry();
    return;
  }
  const du = e.target.closest('#brDelU');
  if (du) {
    if (du.dataset.arm !== '1') {
      du.dataset.arm = '1'; du.classList.add('arm'); du.textContent = '再点一次确认删除';
      setTimeout(() => {
        if (!du.isConnected) return;
        du.dataset.arm = ''; du.classList.remove('arm'); du.textContent = '删除这几个未纳管文件';
      }, 6000);
      return;
    }
    if (!BR.fixU.length) return;
    openDelUntracked(BR.fixU, (n) => {
      $('#brSt').textContent = `已删掉 ${n} 个挡路的未纳管文件，正在重新切…`;
      brRetry();
    });
  }
});
$('#brGo').onclick = async () => {
  if (!BR.to) return;
  if (BR.done) { hideModal($('#brModal')); return; }   // 带过去改动的那一档：按钮已变成「完成」
  $('#brGo').disabled = true; $('#brErr').hidden = true;
  let r;
  try { r = await jpost('/api/vcs/checkout', { path: BR.dir, branch: BR.to, fromRemote: BR.fromRemote }, riskHdr('vcs.checkout')); }
  catch (e) {
    $('#brErr').hidden = false; $('#brErr').textContent = '请求失败：' + ((e && e.message) || e);
    $('#brGo').disabled = false; return;
  }
  if (!r.ok) {
    const bt = r.blockedTracked || [], bu = r.blockedUntracked || [];
    if (bt.length || bu.length) {
      // git 跑过了但拒绝切：它逐个点名了挡路的文件。这一层就地摊开，不重读分支清单——
      // 重读会把用户点好的目标分支清掉，等于让他从头再点一次。
      $('#brErr').hidden = true;
      brShowFix(bt, bu, r.err || '');
      $('#brGo').disabled = false;
      $('#brGo').textContent = '重新切一次';
      $('#brGo').title = '再跑一次 git checkout；已经处理掉的文件不会再挡路';
      $('#brSt').textContent = `git 没有切：${bt.length} 个已纳管文件的改动会打架，${bu.length} 个未纳管文件会被覆盖。按下面处理完再点「重新切一次」。`;
      return;
    }
    const msg = r.note || r.err || 'git 没给原因';
    // 顺序有讲究：openBranchModal 会把 brErr 那一层清掉再重读，所以先重读、后贴原因，
    // 不然「没有切成」那句话刚写上去就被自己擦干净，用户只看到清单又回到切之前那一档，不知道发生过什么。
    await openBranchModal(BR.dir, null);
    $('#brErr').hidden = false;
    $('#brErr').innerHTML = '<b>没有切成</b>：' + esc(msg)
      + (r.out ? `<div class="muted small">命令原话：${esc(r.out)}</div>` : '')
      + (r.command ? '' : '<div class="muted small">（平台这一条命令没有跑——上面是拦下来的原因。）</div>');
    $('#brGo').disabled = true;
    $('#brGo').title = '这一步没有切成，先看上面的原因';
    return;
  }
  if (r.note) {
    // 成功但没动：本来就在点的那条分支上。不关弹层、也不念成「已切」，把原话留在这一层。
    $('#brSt').textContent = r.note;
    $('#brGo').textContent = '不用切';
    $('#brGo').disabled = true;
    $('#brGo').title = r.note;
    return;
  }
  const a = r.after || {};
  BR.done = true;
  const carried = BR.dirty > 0;
  $('#brSt').textContent = `已切：${a.head || r.to}（仓库 ${r.repoName || ''}）。跑过的命令：${r.command}`
    + (carried ? `；${BR.dirty} 处已纳管的未提交改动已原样带过来（没有 stash、没有 --force）` : '');
  $('#brGo').textContent = carried ? '完成' : '已切过去';
  $('#brGo').disabled = !carried;
  $('#brGo').title = carried ? '关闭这一层' : '切完了';
  $('#brFix').hidden = true; $('#brFix').innerHTML = ''; BR.fixU = [];
  if (r.out) $('#brRule').innerHTML = '<code>git checkout</code> 原话：' + esc(r.out);
  // 带过去改动时把这一层留着，让用户看见「改动跟着走了」；干净切换照旧直接收起
  if (!carried) hideModal($('#brModal'));
  vcsTreesReload();                              // 两棵树上的分支药丸与状态色按切完的重新读
  enrichWs(gsDir()).catch(() => { });
  loadWorkspaces(false).catch(() => { });
  refreshTasks();
};
$('#brClose').onclick = () => hideModal($('#brModal'));

/* ================= 仓库行末的「更新远程代码」（第二十六批） =================
   与提交弹窗里那颗「先拉取更新」走同一个后端口（git pull --ff-only / svn update），
   区别只在入口：这一枚是从目录树直接点的，所以点开来先只读地把「会跑哪条命令、当前在哪条分支、
   有几处未提交改动」念清楚，真要动盘还得再按一次「执行更新」。
   不 rebase、不 --force、不 --set-upstream、不改配置——分叉合不上就是合不上，git/svn 原话回界面。 */
const UP = { dir: '', kind: '', busy: false, done: false };
async function openUpdateModal(dir, asFile) {
  UP.dir = dir; UP.kind = ''; UP.busy = false; UP.done = false;
  const isFile = !!asFile;   // svn 支持文件粒度更新（svn update <文件>），右键文件行进来时措辞与范围都要跟着换
  $('#upRepo').textContent = baseName(dir) + ' · 读取中…';
  $('#upNow').textContent = '正在读这个仓库的当前分支与未提交改动（只读：一条 git branch、一条 git status）…';
  $('#upWarn').hidden = true; $('#upWarn').innerHTML = '';
  $('#upErr').hidden = true; $('#upErr').innerHTML = '';
  $('#upOut').innerHTML = ''; $('#upRule').textContent = '';
  $('#upGo').disabled = true; $('#upGo').textContent = '执行更新';
  $('#upSt').textContent = '这一步会把服务器最新的文件拿到' + (isFile ? '这一个文件上' : '这个目录里') + '（会改本地文件）。';
  showModal($('#upModal'));
  let r;
  try { r = await jget('/api/vcs/branches?path=' + encodeURIComponent(dir)); }
  catch (e) { $('#upNow').textContent = '读不到仓库信息：' + ((e && e.message) || e); return; }
  const kind = r.kind || '';
  UP.kind = kind;
  $('#upRepo').textContent = (r.repoName || baseName(dir)) + ' · ' + (kind || '不是仓库');
  const repo = r.repo || dir;
  if (!kind) {
    $('#upNow').innerHTML = `目录：<code>${esc(dir)}</code><br><b>这不是 git / svn 仓库</b>：没有可更新的版本库。`
      + (r.note ? `<br><span class="muted">${esc(r.note)}</span>` : '');
    $('#upGo').title = '这个目录不在任何版本库里，没有可更新的仓库';
    return;
  }
  const dirty = Number(r.dirtyCount), untracked = Number(r.untrackedCount);
  // 点的那一行和所属仓库根不是同一个地方时，「更新到哪一片」必须写在脸上：
  // svn 能按目录拉（这一枚就只更这一个目录），git 不能（这一枚跑的是整仓 pull）。
  const sub = !!repo && normAbs(repo) !== normAbs(dir);
  const scope = kind === 'svn'
    ? (sub ? (isFile ? '<br><b>更新范围：只这一个文件</b>（svn update &lt;文件&gt;，工作副本里别的文件、目录都不动）'
              : '<br><b>更新范围：只这一个目录</b>（svn 按目录拉，工作副本里别的目录不动）')
        : '<br><b>更新范围：整个工作副本</b>')
    : kind === 'git'
      ? (sub ? '<br><b>更新范围：整个仓库 ' + esc(repo) + '</b>（点的是仓库里的' + (isFile ? '一个文件' : '一个目录')
          + '，但 git 的拉取只有仓库这一级，不存在「只拉这' + (isFile ? '一个文件' : '一个目录') + '」）'
        : '<br><b>更新范围：整个仓库</b>')
      : '';
  $('#upNow').innerHTML = `${isFile ? '文件' : '目录'}：<code>${esc(dir)}</code><br>仓库：<code>${esc(repo)}</code>`
    + (kind === 'git' ? ` · 当前分支：<b>${esc(r.detached ? '游离 HEAD（不在任何分支上）' : (r.head || '未读到'))}</b>`
      : ' · svn 工作副本（没有分支这一说）')
    + (kind === 'git' && dirty >= 0
      ? ` · 已纳管未提交：${dirty} 个文件 · 未纳管：${untracked < 0 ? '没查到' : untracked + ' 个文件'}` : '')
    + scope
    + (r.note ? `<br><span class="muted">${esc(r.note)}</span>` : '');
  $('#upRule').innerHTML = kind === 'git'
    ? '这一步会跑：<code>git pull --ff-only</code>（只把远端的新提交快进接上来）。'
      + '<b>不 rebase、不 merge 出新的提交、不 --force、不 --set-upstream、不改任何配置</b>；'
      + '本地有分叉、没配上游、游离 HEAD，git 都会拒绝，原话贴在这一层，不猜你的意图。'
    : sub ? (isFile ? '这一步会跑：<code>svn update &lt;这个文件&gt;</code>（<b>只把这一个文件更到服务器最新版</b>，'
              + '工作副本里别的文件一个都不动）。'
              + '<b>不 revert 你的本地改动、不 cleanup、不 --force</b>；拉下来有冲突的文件会在回执里逐条点名，冲突要你自己在本地解决。'
            : '这一步会跑：<code>svn update &lt;这个目录&gt;</code>（<b>只更新这一个目录</b>，'
              + '工作副本里别的目录一个文件都不动）。'
              + '<b>不 revert 你的本地改动、不 cleanup、不 --force</b>；拉下来有冲突的文件会在回执里逐条点名，冲突要你自己在本地解决。')
    : '这一步会跑：<code>svn update</code>（把这个工作副本更到服务器最新版本）。'
      + '<b>不 revert 你的本地改动、不 cleanup、不 --force</b>；拉下来有冲突的文件会在回执里逐条点名，冲突要你自己在本地解决。';
  if (kind === 'git' && dirty > 0) {
    $('#upWarn').hidden = false;
    $('#upWarn').innerHTML = `<b>有 ${dirty} 处已纳入版本管理的未提交改动</b>：拉取会改这个目录里的文件，`
      + 'git 遇到「服务器改的正好是你本地改过的」时会直接拒绝，工作区保持原样——平台不 stash、不替你丢改动。'
      + '想先自己收着，就去「改动清单」把那几处提交掉。';
  } else if (kind === 'git' && r.detached) {
    $('#upWarn').hidden = false;
    $('#upWarn').innerHTML = '现在是<b>游离 HEAD</b>（不在任何分支上），没有「当前分支的上游」可拉——'
      + 'git 会拒绝这一步，原因原话回界面。先切回一条分支再来。';
  }
  $('#upGo').disabled = false;
  $('#upGo').title = kind === 'git' ? '跑 git pull --ff-only（仓库 ' + repo + '）'
    : (sub ? (isFile ? '跑 svn update（只这一个文件 ' + dir + '）' : '跑 svn update（只这一个目录 ' + dir + '）')
      : '跑 svn update（工作副本 ' + repo + '）');
  $('#upSt').textContent = '确认无误再按「执行更新」；这一步会真的改动这个目录里的文件。';
}
$('#upGo').onclick = async () => {
  if (UP.busy) return;
  if (UP.done) { hideModal($('#upModal')); return; }   // 拉成功后这颗就是「完成」，再按只收起，不重复跑一次 pull
  UP.busy = true;
  const go = $('#upGo'), cl = $('#upClose');
  go.disabled = true; cl.disabled = true;
  $('#upErr').hidden = true; $('#upErr').innerHTML = '';
  $('#upOut').innerHTML = '<div class="muted small" style="padding:6px 2px">'
    + (UP.kind === 'svn' ? '正在问服务器要最新版本（svn update），网络慢的话要等十几秒…'
      : '正在问远端要新提交（git pull --ff-only），网络慢的话要等十几秒…') + '</div>';
  let r;
  try { r = await jpost('/api/vcs/update', { paths: [UP.dir] }, riskHdr('vcs.update')); }
  catch (e) {
    UP.busy = false; go.disabled = false; cl.disabled = false;
    $('#upOut').innerHTML = '';
    $('#upErr').hidden = false;
    $('#upErr').textContent = '更新请求失败：' + ((e && e.message) || e);
    return;
  }
  UP.busy = false; cl.disabled = false;
  if (!r || r.error) {
    go.disabled = false;
    $('#upOut').innerHTML = '';
    $('#upErr').hidden = false;
    $('#upErr').textContent = (r && r.error) || '后端没给原因（这一步可能没执行，先看服务日志）';
    return;
  }
  $('#upOut').innerHTML = (r.groups || []).map(vcUpdateCard).join('');
  const g0 = (r.groups || [])[0] || {};
  const conf = (r.groups || []).reduce((n, g) => n + ((g.conflicts || []).length), 0);
  if (r.ok && !conf) {
    UP.done = true;
    $('#upSt').textContent = '已更新：' + (g0.command || '（没有跑命令）') + ' · '
      + (g0.scope || ('仓库 ' + (g0.repoName || g0.repo || '')));
    go.textContent = '完成';
    go.title = '关闭这一层';
  } else {
    $('#upSt').textContent = conf ? `拉下来了，但有 ${conf} 处冲突要自己解决（命令原话见上面）。`
      : '没有更新成功：原因与跑过的命令都在上面这一份回执里，平台不重试、不 --force。';
    go.textContent = '再试一次';
    go.title = '再跑一次同样的命令（不 --force、不 rebase）';
  }
  go.disabled = false;
  vcsTreesReload();   // 两棵树的状态色、分支、仓库标识重新问（fsInvalidate 里连改动清单一起作废）
  enrichWs(gsDir()).catch(() => { });
  loadWorkspaces(false).catch(() => { });
};
$('#upClose').onclick = () => { if (!UP.busy) hideModal($('#upModal')); };
// 头部那一行的图标不在 #fsTree 里面，单独挂一个委托。
// 第五十二批①后有两处要挂：展开块里那一行（#fsRootVcs）与收起时恒显的横条（#fsBar，上面那枚仓库标签）。
// 两处都只装头部这一行的东西（树里的行有自己的委托），所以同一枚图标不会被两个委托各接一次。
function fsHeadClicks(e) {
  const rv = e.target.closest('[data-reveal]');
  if (rv) { e.preventDefault(); e.stopPropagation(); revealDir(rv.dataset.reveal, null); return; }
  const br = e.target.closest('[data-br]');
  if (br) { openBranchModal(br.dataset.br, br); return; }
  const hi = e.target.closest('[data-hist]');
  if (hi) { openHist(hi.dataset.hist, hi); return; }
  const up = e.target.closest('[data-up]');
  if (up) openUpdateModal(up.dataset.up);
}
$('#fsRootVcs').addEventListener('click', fsHeadClicks);
$('#fsBar').addEventListener('click', fsHeadClicks);
// 「说明」那一枚只管展开/收起整块，别让它顺带把横条上的仓库标签也点着（同一行里挨着）。
$('#fsHeadBtn').onclick = (e) => { e.stopPropagation(); fsHeadSet($('#fsHead').hidden); };

/* ================= 目录树里 pom.xml 那一行：跑 Maven（第四十九批） =================
   入口只挂在叫 pom.xml 的那一行（两棵树都是），点开先做一次<b>只读</b>预检：
   这台电脑上会拿哪一把 mvn、哪一把 JDK、超时多长——用的是<b>系统环境</b>（PATH 上的 mvn + 系统 JAVA_HOME），
   与用户在终端里敲 mvn 是同一套；平台自带的那份 maven / JDK 不参与，settings.xml 也不替用户指定。真要动盘还得再按一次「执行」。
   这一层<b>会写盘</b>（工程的 target/ 与本地仓库 ~/.m2），所以命令、JAVA_HOME、目标和「已跑多久」全程恒显。
   目标只认白名单（后端同一个名单），不收自由参数：这个口子不是「随便跑条命令」，
   但 clean / validate / compile / test / package / verify / install / deploy / dependency:tree|resolve 都能点。
   取消走另一个请求（run 这一发是同步阻塞的），后端拿 runId 找进程树整棵收掉——mvn.cmd 是 cmd.exe 包的，
   只杀包装层会把真在跑的 java / surefire 留在机器上。 */
const MVN = { pom: '', info: null, picked: [], busy: false, done: false, seq: 0, runId: '', t0: 0, timer: 0 };
/** 一开面板先勾上「clean + package」：最常问的「重新构建一遍」就是这两步，
 *  install 会往 ~/.m2 装、跑测试也更久，所以默认不替用户勾——想看别的目标点一下就是。 */
const MVN_DEFAULT = ['clean', 'package'];
function mvnStopTimer() { if (MVN.timer) { clearInterval(MVN.timer); MVN.timer = 0; } }
/** 目标按钮：点一下切换选中，顺序按点选先后（命令预览里就是最终顺序）。 */
function mvnChips() {
  const box = $('#mvnGoals');
  if (!box) return;
  const gs = (MVN.info && MVN.info.goals) || [];
  box.innerHTML = gs.map(g => {
    const on = MVN.picked.includes(g.id);
    return `<button class="mvnchip${on ? ' on' : ''}" type="button" data-mvn-goal="${escA(g.id)}"
      aria-pressed="${on}" title="${escA(g.desc || g.label)}">${esc(g.label)}</button>`;
  }).join('');
}
/** 这条命令长什么样：前半段（cmd.exe /d /c mvn.cmd -B -Dstyle.color=never -f pom.xml）由后端 invoke 给出，
 *  就是真正要起的那条命令，前端只往后接 -DskipTests 与目标——屏幕与执行同一份口径。
 *  不带 -s：settings.xml 由 maven 自己按 ~/.m2 的默认位置找，平台不替用户指定。 */
function mvnPreview() {
  const i = MVN.info;
  if (!i || !i.pom) return '';
  const q = a => (/[\s"']/.test(a) ? '"' + a + '"' : a);
  const parts = (i.invoke && i.invoke.length ? i.invoke.slice() : [(i.mvn && i.mvn.path) || 'mvn', '-B', '-Dstyle.color=never', '-f', i.pom]);
  if ($('#mvnSkipTests').checked) parts.push('-DskipTests');
  MVN.picked.forEach(g => parts.push(g));
  return parts.map(q).join(' ');
}
/** 预览 + 执行按钮的可用态。任何一次改动都走这里，避免「屏幕上写着 A、按下去跑 B」。 */
function mvnPaint() {
  const i = MVN.info;
  const k = $('#mvnCmd');
  if (k) {
    const cmd = mvnPreview();
    const jdk = ($('#mvnJdk').value || '').trim() || (i && i.javaHome && i.javaHome.path) || '（还没找到）';
    k.innerHTML = cmd ? `将要跑的命令：<code class="mvncmd">${esc(cmd)}</code>`
      + `<div class="muted small">工作目录是工程目录：<code>-f pom.xml</code> 指的就是上面这个工程；`
      + `<code>JAVA_HOME</code> = <code>${esc(jdk)}</code>。取消时整棵进程树一起收（mvn.cmd 由 cmd.exe 包着，只杀包装层会留下 java）。</div>` : '';
  }
  const go = $('#mvnGo');
  if (!go || MVN.busy) return;
  // 自动解析不到 JDK 时仍然允许跑：面板上那格手填的 JDK 根目录也算数（后端 run() 会先验它有没有 javac）。
  // mvn 找不到就不放行——界面没有「换一把 mvn」的入口，放行只会得到一个必然失败的回执。
  const canMvn = !!(i && i.mvn && i.mvn.path);
  const canJdk = !!(i && i.javaHome && i.javaHome.path) || !!($('#mvnJdk').value || '').trim();
  go.disabled = !(canMvn && canJdk && MVN.picked.length > 0);
  go.title = !i ? '工具链还没读到'
    : !canMvn ? '这台机器上没找到 mvn（原因见上面的提示），先补齐再跑'
      : !canJdk ? '没有可用的 JDK：在上面那一格填一个 JDK 根目录（含 bin\\javac.exe）再跑'
        : !MVN.picked.length ? '至少选一个目标（clean / compile / package / install…）'
          : '真的跑一次：会写工程的 target/ 与本地仓库 ~/.m2';
}
/** 改了目标 / 跳过测试 / JDK 之后，上一次那个「完成」就不再指这组参数了，得退回「执行」。 */
function mvnDirty() {
  MVN.done = false;
  const go = $('#mvnGo');
  if (go && !MVN.busy) go.textContent = '执行';
  mvnPaint();
}
async function openMvn(pomPath) {
  const my = ++MVN.seq;
  MVN.pom = pomPath; MVN.info = null; MVN.busy = false; MVN.done = false; MVN.runId = ''; MVN.t0 = 0;
  MVN.picked = MVN_DEFAULT.slice();
  mvnStopTimer();
  $('#mvnPom').textContent = baseName(pomPath) + ' · 读取中…';
  $('#mvnNow').innerHTML = '正在读这台机器上的 mvn 与 JDK（只读：只看文件在不在，一条命令都不跑）…';
  $('#mvnNote').hidden = true; $('#mvnNote').innerHTML = '';
  $('#mvnErr').hidden = true; $('#mvnErr').textContent = '';
  $('#mvnOut').innerHTML = ''; $('#mvnCmd').innerHTML = ''; $('#mvnGoals').innerHTML = '';
  $('#mvnSkipTests').checked = false;
  $('#mvnJdk').value = '';
  $('#mvnGo').disabled = true; $('#mvnGo').textContent = '执行';
  $('#mvnCancelBtn').hidden = true; $('#mvnCancelBtn').disabled = false;
  $('#mvnClose').disabled = false;
  $('#mvnSt').textContent = '这一步会写盘：先看清工具链，确认后再按「执行」。';
  showModal($('#mvnModal'));
  let r;
  try { r = await jget('/api/mvn/info?path=' + encodeURIComponent(pomPath)); }
  catch (e) {
    if (my === MVN.seq) $('#mvnNow').textContent = '读不到工具链：' + ((e && e.message) || e);
    return;
  }
  if (my !== MVN.seq) return;     // 这中间用户又点了别的 pom.xml：旧回包丢掉
  MVN.info = r;
  $('#mvnPom').textContent = baseName(pomPath);
  const mvn = r.mvn || {}, jdk = r.javaHome || {};
  const row = (label, t, empty) => `<div class="mvnrow"><span class="k">${label}</span>`
    + (t && t.path ? `<code>${esc(t.path)}</code><span class="muted small">${esc(t.source || '')}</span>`
      : `<span class="err">${esc(empty)}</span>`) + '</div>';
  $('#mvnNow').innerHTML = `<div class="mvnrow"><span class="k">工程</span><code>${esc(r.pom || pomPath)}</code>`
    + (r.projectDir ? `<span class="muted small">命令的工作目录：${esc(r.projectDir)}</span>` : '') + '</div>'
    + row('mvn', mvn, '没找到 mvn')
    + row('JDK（JAVA_HOME）', jdk, '没找到 JDK')
    + '<div class="mvnrow"><span class="k">settings.xml</span>'
    + '<span class="muted">平台不传 <code>-s</code>：由系统 maven 按它自己的默认位置（<code>~/.m2/settings.xml</code>）去找，'
    + '与你终端里敲 mvn 用的是同一份</span>'
    + '</div><div class="mvnrow"><span class="k">超时</span><span class="muted">'
    + (Number(r.timeoutSec) || 600) + ' 秒（到点连整棵进程树一起收；可在 config/agenthub.yaml 的 '
    + 'build.timeout-seconds 调）</span></div>';
  if (r.note) { $('#mvnNote').hidden = false; $('#mvnNote').textContent = r.note; }
  mvnChips();
  mvnPaint();
}
/** 一次运行的回执：结论 + 命令原话 + 输出原文。日志用 <pre> 保换行，内容一律过 esc（不解释成 HTML）。 */
function mvnResultCard(r) {
  const ms = Number(r.ms) || 0;
  const dur = ms >= 10000 ? Math.round(ms / 1000) + ' 秒' : ms >= 1000 ? (ms / 1000).toFixed(1) + ' 秒' : ms + ' 毫秒';
  const cls = r.ok ? 'ok' : (r.canceled ? 'warn' : 'err');
  const head = r.ok ? '构建成功' : r.timeout ? '超时，整棵进程树已被收掉' : r.canceled ? '已取消' : '构建失败';
  const mark = r.ok ? '✓ ' : (r.canceled ? '! ' : '× ');
  const out = r.out || '', err = r.err || '';
  return `<div class="box ${cls}"><b>${mark}${esc(head)}</b>
    <span class="muted small">· 退出码 ${r.exit == null ? '没拿到' : esc(String(r.exit))} · 用时 ${esc(dur)}</span>
    <div class="muted small">跑的命令：<code class="mvncmd">${esc(r.command || '（没有执行命令）')}</code></div>
    ${r.note ? `<div class="muted small">${esc(r.note)}</div>` : ''}
    ${out ? `<pre class="mvnlog">${esc(out)}</pre>` : '<div class="muted small">（标准输出是空的）</div>'}
    ${err ? `<div class="muted small">标准错误（stderr）：</div><pre class="mvnlog">${esc(err)}</pre>` : ''}</div>`;
}
$('#mvnGoals').addEventListener('click', (e) => {
  const b = e.target.closest('[data-mvn-goal]');
  if (!b || MVN.busy) return;
  const id = b.dataset.mvnGoal, i = MVN.picked.indexOf(id);
  if (i >= 0) MVN.picked.splice(i, 1); else MVN.picked.push(id);
  mvnChips(); mvnDirty();
});
$('#mvnSkipTests').addEventListener('change', mvnDirty);
$('#mvnJdk').addEventListener('input', mvnDirty);
$('#mvnGo').onclick = () => {
  if (MVN.busy) return;
  if (MVN.done) { hideModal($('#mvnModal')); return; }   // 成功之后这颗就是「完成」：再按只收起，不重跑
  mvnRun();
};
$('#mvnClose').onclick = () => { if (!MVN.busy) hideModal($('#mvnModal')); };
$('#mvnCancelBtn').onclick = async () => {
  if (!MVN.busy || !MVN.runId) return;
  const cx = $('#mvnCancelBtn');
  cx.disabled = true;
  $('#mvnSt').textContent = '正在收这次构建的进程树（mvn.cmd 与它下面的 java 一起）…';
  let r;
  try { r = await jpost('/api/mvn/cancel', { runId: MVN.runId }); }
  catch (e) {
    cx.disabled = false;
    $('#mvnErr').hidden = false;
    $('#mvnErr').textContent = '取消请求失败：' + ((e && e.message) || e) + '（这次构建可能还在跑，回执回来时会说清）';
    return;
  }
  $('#mvnSt').textContent = (r && (r.note || r.error)) || '已发出取消。';
  cx.disabled = false;
};
async function mvnRun() {
  if (MVN.busy || !MVN.info) return;
  const goals = MVN.picked.slice();
  if (!goals.length) return;
  MVN.busy = true; MVN.done = false;
  MVN.runId = 'mvn-' + Date.now().toString(36) + '-' + Math.random().toString(36).slice(2, 8);
  MVN.t0 = Date.now();
  const go = $('#mvnGo'), cl = $('#mvnClose'), cx = $('#mvnCancelBtn');
  go.disabled = true; cl.disabled = true; cx.hidden = false; cx.disabled = false;
  $('#mvnErr').hidden = true; $('#mvnErr').textContent = '';
  $('#mvnOut').innerHTML = '<div class="muted small" style="padding:6px 2px">正在跑 '
    + '<code>' + esc('mvn ' + goals.join(' ')) + '</code>…第一次要下依赖，可能要好几分钟；'
    + '日志原样攒着，跑完一次性贴出来（要中断就按「取消」，它会连整棵进程树一起收）。</div>';
  $('#mvnSt').textContent = '正在跑…已 0 秒（' + goals.join(' ') + '）';
  mvnStopTimer();
  MVN.timer = setInterval(() => {
    $('#mvnSt').textContent = '正在跑…已 ' + Math.round((Date.now() - MVN.t0) / 1000) + ' 秒（' + goals.join(' ') + '）';
  }, 500);
  let r;
  try {
    r = await jpost('/api/mvn/run', {
      path: MVN.pom, goals,
      skipTests: $('#mvnSkipTests').checked,
      javaHome: ($('#mvnJdk').value || '').trim(),
      runId: MVN.runId
    });
  } catch (e) {
    mvnStopTimer(); MVN.busy = false; cl.disabled = false; cx.hidden = true; cx.disabled = false;
    $('#mvnOut').innerHTML = '';
    $('#mvnErr').hidden = false;
    $('#mvnErr').textContent = '执行请求失败：' + ((e && e.message) || e);
    go.textContent = '再试一次';
    mvnPaint();
    return;
  }
  mvnStopTimer(); MVN.busy = false; cl.disabled = false; cx.hidden = true; cx.disabled = false;
  // 跑完 Maven 盘已经变了（target/ 重写、本地仓库进新包）：树缓存当场作废并重画（fsInvalidate 是
  // 唯一的失效口，两棵树与改动清单一起）。成功/失败/取消/超时都刷——clean 跑一半失败照样删过 target。
  // 不 await：重画在后台走，弹层先就位，树刷完自己更新（展开状态由 fsReopen 机制原样摊回）。
  fsInvalidate(true);
  if (!r) {
    $('#mvnOut').innerHTML = '';
    $('#mvnErr').hidden = false;
    $('#mvnErr').textContent = '后端没回内容（这一步可能没执行，先看服务日志）。';
    mvnPaint();
    return;
  }
  $('#mvnOut').innerHTML = mvnResultCard(r);
  const ms = Number(r.ms) || 0;
  const dur = ms >= 10000 ? Math.round(ms / 1000) + ' 秒' : ms >= 1000 ? (ms / 1000).toFixed(1) + ' 秒' : ms + ' 毫秒';
  if (r.ok) {
    MVN.done = true;
    $('#mvnSt').textContent = '构建成功（用时 ' + dur + '）：再按一下就收起这一层。';
    go.textContent = '完成';
  } else if (r.canceled) {
    $('#mvnSt').textContent = '已取消（用时 ' + dur + '）：进程树已收，盘上可能留下半成品，按需再跑一次 clean。';
    go.textContent = '再跑一次';
  } else if (r.timeout) {
    $('#mvnSt').textContent = '超时被收掉（用时 ' + dur + '）：原因与已跑出来的输出都在上面，平台不重试。';
    go.textContent = '再跑一次';
  } else {
    $('#mvnSt').textContent = '没有构建成功（退出码 ' + (r.exit == null ? '没拿到' : r.exit) + '，用时 ' + dur
      + '）：失败原因在原话里，平台不改写、不重试。';
    go.textContent = '再跑一次';
  }
  mvnPaint();
}

/* ================= 「改动清单」视图：按版本状态分组摊平，整组勾选 =================
   IDEA 那一套：「更改」＝已纳入版本管理、这一步就能提交；「未进行版本管理」＝还没加入 VCS。
   数据来自 /api/fs/changes——一个仓库一条 status 命令，不读任何文件正文，也不写盘。
   勾选仍然写进 fsSel 那一份，所以下面那条勾选条与 ①加入 VCS / ②提交 / ③提交并推送
   整套口径（含 svn 没有推送、未纳入的不会被偷偷提交）原样复用，这里不新增任何写路径。
   状态量（fsView / fsFlat / fsGroups）声明在文件树那一段的最上面，这里只用。 */
function fsViewApply() {
  const t = $('#fsViewTree'), f = $('#fsViewFlat');
  if (t) t.classList.toggle('on', fsView === 'tree');
  if (f) f.classList.toggle('on', fsView === 'flat');
  const hint = $('#fsHint');
  if (hint) hint.innerHTML = fsView === 'flat'
    ? '按版本状态分组：<b>更改</b>＝已纳入版本管理、这一步就能提交；<b>未进行版本管理</b>＝要先点「加入 VCS」。'
      + '组头那个框点一下就是整组勾选，不用逐层展开文件夹。'
    : '跟着上面选中的<b>工作区</b>走：展开文件夹看有没有你要的文件，再回会话里问。';
  const tail = $('#fsLegendTail');
  if (tail) tail.textContent = fsView === 'flat'
    ? '（这份清单只列 git / svn 仓库里有改动的文件；不在任何仓库里的文件提交不了，要看不在仓库里的东西请切回「目录树」）'
    : '（只标 git / svn 仓库里的路径；目录行上的数字是下面有几处改动）';
}
async function fsSetView(v) {
  if (v !== 'flat' && v !== 'tree') return;
  fsView = v;
  try { localStorage.setItem('agenthub.fsview', v); } catch (e) { /* 隐私模式下存不上，不影响用 */ }
  fsViewApply();
  // 两档渲染进同一个 #fsTree 容器：换档必须重画。不清 fsRoot 就会撞上
  // loadFsTree 那条「同一个目录不重复拉」的快路，切回目录树时屏幕上还留着改动清单那份 HTML。
  // fsFlat.data 刻意不清（第五十四批）：再点「改动清单」先把 30 秒内那份画上（瞬间有内容），后台再刷新一次；
  // 换了工作区时 loadFsChanges 认 fsFlat.dir 对不上，不会拿旧目录的清单先画。
  fsRoot = ''; fsMemo.clear();
  await loadFsTree();
}
function fsGroupAdd(key, paths) { fsGroups.set(key, paths); return key; }
/** 组头那两枚（登记/删除）共用的取数口径（第五十七批）：只认<b>这一组成员里被勾选的</b>。
 *  勾选是全局面板一份（fsSel），所以必须跟本组成员取交集——勾了隔壁仓库的文件不该被这一组的按钮捎上。
 *  一个都没勾回空数组，调用方当场拒绝并提示，不再回落成「整组一起上」：登记整组过去是能力，
 *  删除整组就是事故，两个按钮按同一个口径走，用户不用记两套规矩。 */
function fsGroupPicked(key) {
  const members = fsGroups.get(key) || [];
  return members.filter(p => fsSel.has(normAbs(p)));
}
/** 组头 ⊕：登记勾选的那几个；一个都没勾就拒绝并提示（回执走全局那一行）。 */
function fsVcsAddGroup(act) {
  const picked = fsGroupPicked(act.dataset.gk || '');
  if (!picked.length) {
    ahSay('这一组一个都没勾：先勾行首的框（组头那个框可以整组勾上），再点这一枚登记。');
    return;
  }
  fsVcsAdd(picked, act);
}
/** 组头 ⊗：删勾选的那几个未纳管文件；走「先预演再确认」那一条（与顶栏「删未纳管…」同一个弹层）。 */
function fsDelGroupChecked(act) {
  const picked = fsGroupPicked(act.dataset.gk || '');
  if (!picked.length) {
    ahSay('这一组一个都没勾：先勾行首的框（组头那个框可以整组勾上），再点这一枚删除。');
    return;
  }
  openDelUntracked(picked);   // 删除口已 await fsInvalidate，关闭时不再重复刷两棵树
}
/** 组头的框：整组要么全勾要么全不勾；只勾了一半时再点一下是补齐（IDEA 的三态就是这个意思）。 */
function fsGroupToggle(key) {
  const members = fsGroups.get(key) || [];
  if (!members.length) return;
  const all = members.every(p => fsSel.has(normAbs(p)));
  members.forEach(p => { if (all) fsSel.delete(normAbs(p)); else fsSel.set(normAbs(p), p); });
  fsApplySel();
}
/** 把组头的框刷成 全选 / 半选 / 未选 三态。 */
function fsPaintGroups() {
  document.querySelectorAll('.cpick[data-gk]').forEach(el => {
    const members = fsGroups.get(el.dataset.gk) || [];
    const n = members.filter(p => fsSel.has(normAbs(p))).length;
    el.classList.toggle('on', n > 0 && n === members.length);
    el.classList.toggle('part', n > 0 && n < members.length);
    el.setAttribute('aria-checked', n === 0 ? 'false' : (n === members.length ? 'true' : 'mixed'));
  });
}
/** 「加入版本管理」就地那一枚点的这一步：把这几个路径登记进 git / svn，报一句回执，然后把清单与树重问。
 *
 * <p>回执只照抄后端回的话，分三类报全：命令没跑成的仓库（原话贴出来）、这一组里轮不到的每一条原因、
 * 以及压根不在仓库里的那些（「未进行版本管理」这一类里也可能夹着快照之后被挪走的文件）。
 * 成没成看 {@code ok} 与真登记了几个，不拿「请求发出去了」冒充「版本库里有了」。
 * 后端一条命令管一个仓库，所以一次点下去多个仓库各跑各的，一个坏掉不影响其余。
 */
async function fsVcsAdd(paths, btn) {
  const list = (paths || []).filter(Boolean);
  if (!list.length) { ahSay('这一组没列出任何文件，没有可加入版本管理的。'); return; }
  if (btn) btn.disabled = true;      // 挡住双击重复登记；重画后这枚按钮整个换新，不用管解禁
  let r;
  try { r = await jpost('/api/vcs/add', { paths: list }, riskHdr('vcs.add')); }
  catch (e) { r = { error: '请求失败：' + (e && e.message || e) }; }
  if (r && r.error) { if (btn) btn.disabled = false; ahSay('没加入版本管理：' + r.error); return; }
  const groups = (r && r.groups) || [];
  const done = groups.reduce((n, g) => n + ((g.done || []).length), 0);
  const bad = [];
  groups.forEach(g => {
    if (g.ok) return;
    bad.push((g.repoName || g.repo || '?') + '：'
      + (String(g.err || g.out || '').trim() || ('命令没输出原因（退出码 ' + g.exit + '）')));
  });
  // 同一句话的原因并成一条（一组里几十上百个文件常被同一条忽略规则挡住，逐条念没完）
  const reasons = [];
  groups.forEach(g => (g.blocked || []).forEach(b => { if (b.reason) reasons.push(b.reason); }));
  ((r && r.skipped) || []).forEach(s => reasons.push(s.reason || '没给原因'));
  const cnt = new Map();
  reasons.forEach(x => cnt.set(x, (cnt.get(x) || 0) + 1));
  if (cnt.size) bad.push(reasons.length + ' 个这一步轮不到：'
    + [...cnt].map(([k, n]) => k + (n > 1 ? '（' + n + ' 个）' : '')).join(' · '));
  const allOk = done > 0 && !bad.length;
  await vcsTreesReload();            // 颜色与分组要当场跟着变：登记完它们就不在这一类了
  const parts = [];
  if (done) parts.push('已登记 ' + done + ' 个，清单已重问（它们挪到「更改」那一类，勾选后才提得出）');
  if (bad.length) parts.push(...bad);
  if (!parts.length) parts.push('后端没回任何仓库的结果，这一步可能没执行');
  ahSay((allOk ? '加入版本管理：' : '加入版本管理没全成：') + parts.join('；'), allOk);
}
/* git 报了改动 ≠ 磁盘上还有这个文件。AD（索引里挂着一次新增、文件随后被改名或删掉）和真删掉的已纳管文件
   都归到「删」这一档，界面必须一眼说得出「此刻盘上没有它」，不能只留一枚药丸让人猜是哪一次——
   用户报的就是这个：清单上三行都写「增」，实际只剩两个文件。 */
function fsGone(f) { return !!f && f.exists === false; }
/** 「从没进过 HEAD、盘上又没了」的那一档（git 的 AD）：这份清单上没有任何可做的动作——
 *  提交交不了它（它一次都没提交过），删除也早就发生了（多半是被改名）。用户说的就是它：
 *  「本来就从来没提交到版本库的文件，删掉了就不要在这里显示，也没什么意义」。 */
function fsPhantom(f) { return !!f && f.phantom === true; }
/** 一组文件的口径：按状态数出来，「磁盘上已没有」单独成一档（它不是等着被提交的新内容）。 */
function fsStatusSum(files) {
  const m = new Map();
  files.forEach(f => { const k = fsGone(f) ? 'gone' : (f.status || '未知'); m.set(k, (m.get(k) || 0) + 1); });
  return [...m.entries()].map(([k, n]) => (k === 'gone' ? '磁盘上已没有' : (VST_ZH[k] || k)) + ' ' + n).join(' · ');
}
function fsFlatRow(f) {
  const rel = String(f.rel || '');
  const slash = rel.lastIndexOf('/');
  const dirPart = slash < 0 ? '' : rel.slice(0, slash + 1);
  const nm = slash < 0 ? rel : rel.slice(slash + 1);
  const on = fsSel.has(normAbs(f.path));
  fsSt.set(normAbs(f.path), f.status || '');
  const gone = fsGone(f) ? ' · 磁盘上已经没有这个文件' : '';
  // 「还没登记」的那一档才挂这枚（第五十六批⑤）：盘上已经没的文件登记不了，挂了点下去只会回一句轮不到。
  const addBtn = (f.status === 'untracked' && !fsGone(f)) ? vcsAddBtnHtml(f.path) : '';
  return `<div class="fsn file vcs-${escA(f.status)}${fsGone(f) ? ' fsgone' : ''}" data-f="${escA(f.path)}" data-rel="${escA(rel)}" data-open="diff"
    title="${escA(f.path + ' · ' + (VST_ZH[f.status] || f.status) + gone + '（点开＝直接在编辑器里打开，改动行带底色标记；要左右两栏对比就右键这一行。勾选后可一起提交）')}">
    <span class="cpick ${on ? 'on' : ''}" role="checkbox" tabindex="0" aria-checked="${on}"
      data-vcs-act="pick" data-scope="fs" data-p="${escA(f.path)}" title="勾选这个文件"></span
    ><span class="fdir">${esc(dirPart)}</span><span class="nm">${esc(nm)}</span>${fsStatusPill(f.status, 0)}${addBtn}</div>`;
}
/** 被收走不列行的那几条（见 fsPhantom）怎么说：主句缩成一行（第六十六批，用户点单「说明太多」），
 *  逐条名单收进可展开段——要知道是哪几个再点开。 */
function fsPhantomNote(hidden) {
  if (!hidden.length) return '';
  return `<div class="fsNote muted small">另有 ${hidden.length} 个从没提交过、盘上又已删掉，不列成一行。
    <details class="fhide" style="display:inline"><summary class="muted small">看名单</summary>
      <div class="frows">${hidden.map(f => `<div class="fsn file vcs-deleted fsgone"
        title="${escA(f.path + ' · 索引里还挂着一次新增登记；要撤掉它就在仓库里执行 git rm --cached \"' + f.rel + '\"')}">
        <span class="nm">${esc(f.rel)}</span></div>`).join('')}</div></details></div>`;
}
/** 一个仓库一组：屏上只留仓库文件夹名（第七十六批，用户点单「说明去掉、只留 tips」）——
 *  文件数、状态统计、git/svn、分支、仓库位置、磁盘已删与被收走的说明全部拼进组头悬停，
 *  悬停里按行分句（title 支持 \n 换行），不再各占一行。 */
function fsFlatRepoGroup(title, cls, ri, files, note, hidden, prefix = 'fs:') {
  hidden = hidden || [];
  if (!files.length) return '';
  const key = fsGroupAdd(prefix + cls + '#' + ri.i, files.map(f => f.path));
  // 「磁盘上已经没有」与「从没提交过又已删掉」这两档的说明同样只进悬停：屏上不再占行。
  const ngone = files.filter(fsGone).length;
  const tips = [
    files.length + ' 个文件 · ' + fsStatusSum(files),
    (ri.kind || '') + (ri.branch ? ' · ' + ri.branch : ''),
    Number(ri.ahead) > 0 ? '另有 ' + Number(ri.ahead) + ' 个提交已提交、还没推送（在清单上面点「推送…」）' : '',
    ri.display && ri.display !== '.' ? '仓库位置：' + ri.display : '',
    note || '', ri.note || '',
    ngone ? '其中 ' + ngone + ' 个磁盘上已经没有这个文件：提交会把「删掉它」一起记进版本库' : '',
    hidden.length ? '另有 ' + hidden.length + ' 个从没提交过、盘上又已删掉，不列成一行' : ''
  ].filter(Boolean).join('\n');
  const openAttr = cls === 'untracked' ? '' : ' open';
  // 组头照样挂两枚批量按钮（第五十六批⑤登记、第五十七批③删除）：只管勾选的那几个，一个没勾就点不动。
  const addGroup = cls === 'untracked' ? vcsAddGroupBtnHtml(key) + vcsDelGroupBtnHtml(key) : '';
  return `<details class="fgrp" data-rk="${escA(ri.kind || '')}"${openAttr} title="${escA(tips)}">
    <summary><span class="cpick" role="checkbox" tabindex="0" aria-checked="false" data-gk="${escA(key)}"
      title="勾选这一组全部 ${files.length} 个文件（再点一下取消）"></span>
      <b>${esc(title)}</b>${addGroup}</summary>
    <div class="frows">${files.map(fsFlatRow).join('')}</div></details>`;
}
/** 「已提交、还没推送」恒显一块：这些提交不在改动清单里（工作区是干净的），
 *  不单独摆出来用户就只剩「用命令撤销提交再重提」这一条路。每个仓库一枚「推送…」，
 *  点进去就是提交层，预检只按仓库问、不拿勾选凑数。领先数读不到的仓库不摆在这儿（不当成 0），
 *  提交层里按仓库逐个念「未上报」与原因。 */
function fsPendingBoxHtml(repos) {
  const pend = (repos || []).filter(ri => ri.kind === 'git' && Number(ri.ahead) > 0);
  if (!pend.length) return '';
  const total = pend.reduce((n, ri) => n + Number(ri.ahead || 0), 0);
  const rows = pend.map(ri => `<div class="vcline">
    <b>${esc(ri.display && ri.display !== '.' ? ri.display : baseName(ri.repo))}</b>
    <span class="muted small">${esc(ri.branch || '分支未上报')} · ${Number(ri.ahead)} 个提交已提交、还没推送</span>
    <button type="button" class="ghost mini vcpush" data-vcs-act="push-repo" data-repo="${escA(ri.repo)}"
      title="${escA('打开提交层，把这个仓库已提交、还没推送的提交推到它自己的上游（不用撤销提交）：' + ri.repo)}">推送…</button>
    <button type="button" class="ghost mini" data-vcs-act="undo-commit-repo" data-repo="${escA(ri.repo)}"
      data-ahead="${Number(ri.ahead) || 0}"
      title="${escA('撤销这个仓库还没推送的本地提交（git reset --soft 上游）：改动全部留在暂存区，文件不会丢；已推上去的提交不受影响。点之前会再确认一次')}">取消 commit</button></div>`).join('');
  return `<div class="box warn fsPending"><b>还有 ${total} 个提交已经提交、但还没推送</b>
    <div class="muted small">不用撤销提交再重来：点「推送…」推上游；推送失败或想改提交说明，点「取消 commit」把还没推送的提交退回暂存区（改动不丢）。</div>
    <div class="vclist">${rows}</div></div>`;
}
function fsFlatHtml(r, prefix = 'fs:') {
  // 只清自己这一档的组键：抽屉（fs:）与编辑器左栏（ed:）可能同时开着，互相不许清对方的组成员表
  for (const k of [...fsGroups.keys()]) if (k.startsWith(prefix)) fsGroups.delete(k);
  const repos = (r.repos || []).map((x, i) => Object.assign({ i }, x));
  const pending = fsPendingBoxHtml(repos);
  const out = [];
  const changed = [], untracked = [];
  repos.forEach(ri => {
    const fl = ri.files || [];
    // 「从没提交过又已删掉」的那几档不进这一行的名单（见 fsPhantom）：它既提不了也没得删，
    // 列出来只是让人多认一条无效信息；组上恒显一句它被收走了、为什么，逐条还能展开看。
    const ph = fl.filter(fsPhantom);
    changed.push({ ri, list: fl.filter(f => f.status !== 'untracked' && !fsPhantom(f)), hid: ph });
    untracked.push({ ri, list: fl.filter(f => f.status === 'untracked'), hid: [] });
  });
  const sum = (arr) => arr.reduce((n, x) => n + x.list.length, 0);
  // 顶层两组各挂一个「整组勾选」的框：用户要的就是「改过的全提了」这种一次点完
  // 「未进行版本管理」这一类连**本级**都默认收缩（上一批只收了下面各仓库分组）：它平时上百个文件、
  // 又要提的东西几乎都不在这类里，展开着等于每次打开清单先滚一段无效列表。
  // 收缩只改默认开合：标题上照报「几个文件」，整类勾选的框就在标题行上，点一下全展开，手动能力一样不少。
  const section = (title, hint, arr, cls) => {
    const n = sum(arr);
    if (!n) {
      // 这一类一个都列不出来、但确有被收走的行（见 fsPhantom）：不能端出一片白，恒显一句为什么空着。
      // 带上类名再说——此刻屏上没有别的字，光一句「另有 N 个…」没人知道说的是哪一类。
      const hid = []; arr.forEach(x => hid.push(...x.hid));
      return hid.length ? `<div class="fsNote"><b>${esc(title)}</b>这一类里没有等着提交的行：</div>${fsPhantomNote(hid)}` : '';
    }
    const all = [];
    arr.forEach(x => all.push(...x.list.map(f => f.path)));
    const key = fsGroupAdd(prefix + cls, all);
    return `<details class="fsec"${cls === 'untracked' ? '' : ' open'} title="${escA(hint)}">
      <summary><span class="cpick" role="checkbox" tabindex="0" aria-checked="false" data-gk="${escA(key)}"
        title="勾选这一类全部 ${n} 个文件（再点一下取消）"></span>
        <b>${esc(title)}</b><span class="cnt">${n} 个文件</span></summary>
      ${arr.map(x => fsFlatRepoGroup(x.ri.display === '.' ? '（工作区本身这个仓库）' : x.display || x.ri.display,
        cls, x.ri, x.list, x.ri.display === '.' ? '' : (x.ri.display === '.' ? '' : '（这个仓库在工作区子目录里）'), x.hid, prefix)).join('')}
    </details>`;
  };
  out.push(section('更改', '已纳入版本管理，这一步就能提交；勾完点下面的「提交…」，git 还能选「③ 提交并推送」。',
    changed, 'changed'));
  out.push(section('未进行版本管理', '这些还没加入 git / svn：先点「加入 VCS」把它们登记上（只在本地，不提交、不推送），再决定提不提交。',
    untracked, 'untracked'));
  // 「有的仓库没列进来」不再铺一个大警告框（用户点单「这个说明不要」）：收成一行灰字，原因全进 tips——
  // 「没扫全」这件事仍然说在明面上，只是不占屏。
  const notes = (r.notes || []).length
    ? [`<div class="fsnote" title="${escA('有的仓库没列进来：\n' + (r.notes || []).map(x => '· ' + x).join('\n'))}">⚠ ${(r.notes || []).length} 条清单口径说明（没列全的仓库与原因，悬停看）</div>`]
    : [];
  if (!out.filter(Boolean).length) {
    notes.push(`<div class="muted">${repos.length
      ? (pending ? '这些仓库没有未提交的改动；上面那几条已提交、还没推送——不用撤销提交，点「推送…」即可。'
        : '这些仓库都没有未提交的改动——这份清单只列 git / svn 报出来的改动（同一份状态最长记 120 秒，刚在 IDE 里改过就点上面「刷新」重问）。')
      : '这个目录下面没找到 git / svn 仓库。不在任何仓库里的文件提交不了，所以不进这份清单；要看它们请切回「目录树」。'}</div>`);
  }
  return pending + notes.join('') + out.join('');
}
async function loadFsChanges(fresh) {
  const box = $('#fsTree'), head = $('#fsPath');
  if (!box) return;
  const dir = selWs || '';
  if (dir !== fsRoot && fsRoot) { fsSel.clear(); fsSt.clear(); fsSyncBar(); }   // 换工作区就作废上一份勾选，理由同目录树
  fsRoot = dir;
  fsPaintPath(dir);
  fsPaintRootVcs(dir, '');
  if (!dir) {
    box.innerHTML = '<div class="muted">上面点一个工作区名字，这里就按版本状态列出它有哪几处没提交。</div>';
    return;
  }
  const seq = ++fsFlat.seq;
  // 30 秒内问过的同一份先画上（第五十四批）：切档瞬间就有内容，随后这一发只作后台刷新；
  // 目录对不上（fsFlat.dir）的旧清单不能拿来先画，占位句照旧。
  if (fsFlat.data && fsFlat.dir === dir && !fresh) fsFlatPaint();
  else if (!fsFlat.data || fsFlat.dir !== dir)
    box.innerHTML = '<div class="muted">正在问各个仓库的状态（一个仓库一条 status 命令，不读文件正文；后端那份状态最长记 120 秒，这期间直接复用，要最新的点上面「刷新」）…</div>';
  let r;
  try { r = await jget('/api/fs/changes?path=' + encodeURIComponent(dir) + (fresh ? '&fresh=1' : '')); }
  catch (e) {
    if (seq !== fsFlat.seq) return;
    box.innerHTML = '<div class="err">读改动清单失败：' + esc((e && e.message) || e) + '</div>';
    return;
  }
  if (seq !== fsFlat.seq) return;   // 期间又切了视图/工作区：晚回来的这份作废
  if (!r || r.error) {
    box.innerHTML = '<div class="err">' + esc((r && r.error) || '后端没给原因') + '</div>';
    return;
  }
  fsFlat.data = r; fsFlat.dir = dir; fsFlat.at = Date.now();
  fsFlatPaint();
}
/** 把 fsFlat.data 画上屏：先画 30 秒缓存与画新回包走的是同一段（第五十四批从 loadFsChanges 拆出来）。 */
function fsFlatPaint() {
  const box = $('#fsTree'), head = $('#fsPath');
  if (!box || !fsFlat.data) return;
  const r = fsFlat.data, dir = fsFlat.dir;
  // 头部那一行的「git / svn 仓库」标识：这一档没有目录树可看，但同一个仓库根照样要给两枚动作，
  // 所以从 repos 里认「repo 就是这个目录本身」的那一条（容器目录那种子仓库各算各的，不算这里）。
  {
    const self = (r.repos || []).find(x => normAbs(x.repo) === normAbs(dir));
    fsPaintRootVcs(dir, self ? (self.kind || '') : '');
    box.dataset.rk = self ? (self.kind || '') : '';   // 清单档的兜底口径：组头 fgrp 都带 data-rk，容器上再垫一层
  }
  // 耗时恒显在头部：这一份清单原本点下去要九秒多（一个仓库三条 git 命令 × 十个仓库串行），
  // 用户只看到「转半天」。现在把「用了多少毫秒 / 其中找仓库多少 / 问每个仓库多少」写在脸上，
  // 慢的时候才知道慢在哪一段，也不用猜这次到底好没好。
  {
    const ms = Number(r.ms || 0);
    const cost = ms >= 1000 ? (ms / 1000).toFixed(2) + ' 秒' : ms + ' 毫秒';
    head.innerHTML = esc(dir) + ` <span class="muted${ms > 3000 ? ' slowcost' : ''}">`
      + `· ${r.repos.length} 个仓库 · ${r.total} 个改动文件 · 用了 ${esc(cost)}`
      + `（找仓库 ${r.scanMs || 0} 毫秒 / 问每个仓库 ${r.statusMs || 0} 毫秒）</span>`;
  }
  // 重画前先把 section / 仓库组的 open 状态记下来（untracked 默认是收缩的，手动展开一点文件就又收回去）
  const openMap = fsFlatCollectOpen(box);
  box.innerHTML = fsFlatHtml(r);
  fsApplySel(box);
  fsFlatRestoreOpen(box, openMap);
}
/** 在改动清单重画前收集当前 DOM 里每个 section / 仓库组的 open 状态——
 *  untracked section 默认是收缩的，用户手动展开后，点文件打开会触发 edOpen → edFlatEnter → edFlatPaint 重画，
 *  新 HTML 又按默认把 untracked 画成收缩的。先把状态记下来，重画后逐个还原。 */
function fsFlatCollectOpen(box) {
  const map = new Map();
  if (!box) return map;
  box.querySelectorAll('details.fsec, details.fgrp').forEach(d => {
    const key = (d.classList.contains('fsec') ? 'sec::' : 'grp::')
      + ((d.querySelector(':scope > summary > b') || {}).textContent || '');
    if (key) map.set(key, d.open);
  });
  return map;
}
/** 重画后按 key 还原 open 状态。key 对不上（新仓库、新 section）的 details 保留 HTML 里默认的 open 状态。 */
function fsFlatRestoreOpen(box, prevMap) {
  if (!box) return;
  box.querySelectorAll('details.fsec, details.fgrp').forEach(d => {
    const key = (d.classList.contains('fsec') ? 'sec::' : 'grp::')
      + ((d.querySelector(':scope > summary > b') || {}).textContent || '');
    if (key && prevMap && prevMap.has(key)) d.open = prevMap.get(key);
  });
}
$('#fsViewTree').onclick = () => fsSetView('tree');
$('#fsViewFlat').onclick = () => fsSetView('flat');
fsViewApply();

/* ================= 删除「未进行版本管理」的文件 =================
   入口两个：勾选条上的「删未纳管…」，和切分支被未纳管文件挡住时那一层的「删除这几个未纳管文件」。
   两次确认（先列逐条路径，再点确认），后端删前再按仓库实问一次状态，只删此刻仍是 untracked 的；
   目录、已纳管、被忽略规则挡住的逐条回原因。删的是本地磁盘文件，不可恢复，所以这里不做任何自动勾选。 */
const FSDEL = { paths: [], cb: null, busy: false, done: false, deleted: 0, any: false, seq: 0 };
/** 一个仓库的删除回执：删了哪几个、跳过哪几个（逐条原因）、后端原话。部分成功不能念成「成功」。 */
function fsDelCard(c) {
  const done = c.done || [], blocked = c.blocked || [];
  const head = c.ok ? `✓ 已删除 ${done.length} 个`
    : done.length ? `△ 删了 ${done.length} 个，跳过 ${blocked.length} 个`
      : `× 没有文件被删掉`;
  const cls = c.ok ? 'ok' : (done.length ? 'warn' : 'err');
  return `<div class="box ${cls}"><b>${head} · ${esc(c.repoName || c.repo || '?')}（${esc(c.kind || '?')}）</b>
    ${done.length ? '<div class="muted small">已删除：' + esc(done.map(p => String(p).split(/[\\/]/).pop()).join('、')) + '</div>' : ''}
    ${blocked.length ? '<div class="muted small">跳过 ' + blocked.length + ' 个：'
      + esc(blocked.map(b => (b.rel || '') + '（' + (b.reason || '没给原因') + '）').join('；')) + '</div>' : ''}
    ${c.err ? '<div class="muted small" style="white-space:pre-wrap">' + esc(c.err) + '</div>' : ''}</div>`;
}
function openDelUntracked(paths, onDone, any) {
  const list = (paths || []).map(p => String(p || '').trim()).filter(Boolean);
  if (!list.length) return;
  FSDEL.seq++;
  FSDEL.paths = list;
  FSDEL.cb = typeof onDone === 'function' ? onDone : null;
  FSDEL.busy = false; FSDEL.done = false; FSDEL.deleted = 0;
  FSDEL.any = !!any;   // 第六十四批补：true＝右键「删除」那一路，任何文件都删（已纳管的删完记「已删除未提交」，可还原找回）；缺省＝只删未纳管（改动清单那条路的口径不变）
  const t = $('#fsDelTitle'), w = $('#fsDelWarn'), h = $('#fsDelHint'), go = $('#fsDelGo');
  if (FSDEL.any) {
    if (t) t.textContent = '删除文件';
    if (w) w.innerHTML = '下面这些文件<b>不论是否纳入版本管理都会删</b>。删除只动本地磁盘：<b>不可恢复</b>。'
      + '已纳管的删完在版本库里记成「已删除未提交」——反悔了在右键里点「还原到已提交版本」可以找回'
      + '（找回的是<b>删之前提交过的那一版</b>，删之前没提交的改动找不回）；未纳管的删了就是没了。';
    if (h) h.textContent = '点确认后平台按围栏逐条复核：平台配置目录、密钥名、.git 内部、文件夹一律不删并说明原因。'
      + '这一步不发任何 git 命令、不动暂存区——已纳管那行的状态由版本库自己翻成「已删除未提交」。';
    $('#fsDelSub').textContent = list.length + ' 个文件 · 已纳管的一并删';
    go.title = '按上面列出的路径删除（不可恢复；已纳管的删后可「还原到已提交版本」找回上一版）';
  } else {
    if (t) t.textContent = '删除未纳管文件';
    if (w) w.innerHTML = '下面这些文件<b>还没纳入 git / svn</b>。删除只动本地磁盘，'
      + '<b>不可恢复</b>；仓库里已提交的历史、其他分支上的同名文件都不受影响。';
    if (h) h.innerHTML = '点确认后，平台会<b>再问一次每个文件此刻的版本状态</b>：只有仍是「未纳管」的才删；'
      + '目录、已纳入版本管理、被忽略规则挡住的一律跳过并逐条说明原因。';
    $('#fsDelSub').textContent = list.length + ' 个文件 · 只删「未进行版本管理」的';
    go.title = '按上面列出的路径删除这些未纳管文件（不可恢复）';
  }
  $('#fsDelList').innerHTML = list.map(p => `<div class="vcline">${esc(p)}</div>`).join('');
  $('#fsDelErr').hidden = true; $('#fsDelErr').textContent = '';
  $('#fsDelOut').innerHTML = '';
  go.disabled = false; go.textContent = '确认删除这些文件';
  $('#fsDelClose').textContent = '取消';
  showModal($('#fsDelModal'));
}
/** 真删：一个请求带上全部勾选路径，后端按仓库分组、逐条复核状态后再删。 */
async function fsDelRun() {
  if (FSDEL.busy || FSDEL.done) return;
  if (!FSDEL.paths.length) { hideModal($('#fsDelModal')); return; }
  const my = FSDEL.seq;
  const any = FSDEL.any;
  const paths = FSDEL.paths.slice();
  const current = () => my === FSDEL.seq && !$('#fsDelModal').hidden;
  const refresh = async () => {
    try { await fsInvalidate(); }
    catch (e) {
      if (current()) $('#fsDelOut').insertAdjacentHTML('beforeend',
        '<div class="box warn">文件已删除，但列表刷新失败：' + esc((e && e.message) || e) + '</div>');
    }
    return current();
  };
  FSDEL.busy = true;
  const go = $('#fsDelGo'), cl = $('#fsDelClose');
  go.disabled = true; cl.disabled = true;
  $('#fsDelErr').hidden = true;
  $('#fsDelOut').innerHTML = '<div class="muted small" style="padding:6px 2px">正在按仓库复核状态并删除，可能要等几秒…</div>';
  let r;
  try {
    r = any
      ? await jpost('/api/fs/delete', { paths }, riskHdr('fs.delete'))
      : await jpost('/api/vcs/delete-untracked', { paths }, riskHdr('vcs.delete-untracked'));
  }
  catch (e) {
    if (!current()) return;
    FSDEL.busy = false; go.disabled = false; cl.disabled = false;
    $('#fsDelOut').innerHTML = '';
    $('#fsDelErr').hidden = false;
    $('#fsDelErr').textContent = '删除请求失败：' + ((e && e.message) || e);
    return;
  }
  if (!current()) return;
  if (!r || r.error) {
    FSDEL.busy = false; cl.disabled = false;
    go.disabled = false;
    $('#fsDelOut').innerHTML = '';
    $('#fsDelErr').hidden = false;
    $('#fsDelErr').textContent = (r && r.error) || '后端没给原因（这一步可能没执行，先看服务日志）';
    return;
  }
  // 右键「删除」那一路（any）：回执是逐条 results（{path, ok, note|error}），不走按仓库分组那张卡
  if (any) {
    const results = r.results || [];
    $('#fsDelOut').innerHTML = results.map(x => x.ok
      ? '<div class="box info">' + esc(x.note || ('已删除 ' + (x.path || ''))) + '</div>'
      : '<div class="box err">' + esc((x.path || '') + '：' + (x.error || '没删成，原因没说')) + '</div>').join('');
    const gone = new Set(results.filter(x => x.ok).map(x => normAbs(x.path)));
    gone.forEach(k => { fsSel.delete(k); fsSt.delete(k); });
    FSDEL.deleted = gone.size;
    FSDEL.done = true;
    if (!await refresh()) return;
    FSDEL.busy = false; cl.disabled = false; fsSyncBar();
    go.textContent = FSDEL.deleted ? '已删除 ' + FSDEL.deleted + ' 个 · 关闭' : '没有文件被删掉 · 关闭';
    go.title = FSDEL.deleted ? '这些文件已从本地磁盘删除（已纳管的在版本库里记成「已删除未提交」，可右键还原找回）'
                             : '逐条原因见上面';
    go.disabled = false;
    $('#fsDelClose').textContent = '关闭';
    return;
  }
  const out = (r.groups || []).map(fsDelCard);
  if ((r.skipped || []).length) {
    out.push('<div class="box warn"><b>这些路径没进这一步</b><div class="muted small">'
      + r.skipped.map(s => esc((s.path || '') + '：' + (s.reason || ''))).join('<br>') + '</div></div>');
  }
  $('#fsDelOut').innerHTML = out.join('');
  const gone = new Set();
  (r.groups || []).forEach(g => (g.done || []).forEach(p => gone.add(normAbs(p))));
  gone.forEach(k => { fsSel.delete(k); fsSt.delete(k); });
  FSDEL.deleted = gone.size;
  FSDEL.done = true;
  // 磁盘已经变了：先把目录树 / 改动清单重问一遍再亮「已删除」，
  // 否则用户先看到按钮说删完了、底下清单还在转圈（或残留那几行），像没删干净。
  // await 的是失效口自己发出去的那一趟：紧接着再补一次 loadFsTree 会被「同一目录不重复拉」那条快路
  // 当场挡回来，等的就不是那一回了。
  if (!await refresh()) return;
  FSDEL.busy = false; cl.disabled = false;  fsSyncBar();
  if (!FSDEL.deleted) {
    go.textContent = '没有文件被删掉 · 关闭';
    go.title = '逐条原因见上面；这些文件此刻已经不是「未纳管」或者根本不在仓库里';
  } else if (FSDEL.cb) {
    go.textContent = '已删除 ' + FSDEL.deleted + ' 个 · 继续切分支';
    go.title = '关掉这一层，回到切分支那一层重跑 git checkout';
  } else {
    go.textContent = '已删除 ' + FSDEL.deleted + ' 个 · 关闭';
    go.title = '这些文件已从本地磁盘删除';
  }
  go.disabled = false;
  $('#fsDelClose').textContent = '关闭';
}
$('#fsDelUntracked').onclick = () => openDelUntracked(Array.from(fsSel.values()));
$('#fsDelGo').onclick = () => {
  if (FSDEL.busy) return;
  if (!FSDEL.done) { fsDelRun(); return; }
  const cb = FSDEL.deleted > 0 ? FSDEL.cb : null;
  hideModal($('#fsDelModal'));
  if (cb) cb(FSDEL.deleted);
};
$('#fsDelClose').onclick = () => {
  if (FSDEL.busy) return;                       // 删除请求在路上：不让关，免得看不到逐条结果
  const cb = FSDEL.deleted > 0 ? FSDEL.cb : null;
  hideModal($('#fsDelModal'));
  if (cb) cb(FSDEL.deleted);                    // 已经删了就是为切分支清路，关掉这一层就接着切
};

/* ================= 还原到已提交版本（第五十七批②）：右键菜单那条「放弃本地改动」的确认弹层 =========
   走 /api/vcs/discard 那条现成的路（切分支被挡时「放弃本地改动」用的就是它）：后端只收已纳管的
   改／删，轮不到的逐条回原因，这里不重复判。回执照抄后端；动手前先把路径与「不可恢复」摊开。 */
const VCSRV = { paths: [], busy: false };
function openVcsRevert(paths) {
  const list = (paths || []).map(p => String(p || '').trim()).filter(Boolean);
  if (!list.length) return;
  VCSRV.paths = list; VCSRV.busy = false;
  $('#vcsRvSub').textContent = list.length + ' 个文件 · 恢复成已提交的那一版';
  $('#vcsRvList').innerHTML = list.map(p => `<div class="vcline">${esc(p)}</div>`).join('');
  $('#vcsRvErr').hidden = true; $('#vcsRvErr').textContent = '';
  $('#vcsRvOut').innerHTML = '';
  const go = $('#vcsRvGo');
  go.disabled = false;
  go.textContent = '确认还原这些文件';
  go.title = '放弃上面这些文件的未提交改动（不可恢复）；被删掉的文件会找回来';
  $('#vcsRvClose').textContent = '取消';
  showModal($('#vcsRvModal'));
}
async function vcsRvRun() {
  if (VCSRV.busy) return;
  if (!VCSRV.paths.length) { hideModal($('#vcsRvModal')); return; }
  VCSRV.busy = true;
  const go = $('#vcsRvGo'), cl = $('#vcsRvClose');
  go.disabled = true; cl.disabled = true;
  $('#vcsRvErr').hidden = true;
  $('#vcsRvOut').innerHTML = '<div class="muted small" style="padding:6px 2px">正在按仓库逐个还原（git checkout HEAD -- / svn revert），可能要等几秒…</div>';
  let r;
  try { r = await jpost('/api/vcs/discard', { paths: VCSRV.paths }, riskHdr('vcs.discard')); }
  catch (e2) {
    VCSRV.busy = false; go.disabled = false; cl.disabled = false;
    $('#vcsRvOut').innerHTML = '';
    $('#vcsRvErr').hidden = false;
    $('#vcsRvErr').textContent = '还原请求失败：' + ((e2 && e2.message) || e2);
    return;
  }
  if (!r || r.error) {
    VCSRV.busy = false; cl.disabled = false; go.disabled = false;
    $('#vcsRvOut').innerHTML = '';
    $('#vcsRvErr').hidden = false;
    $('#vcsRvErr').textContent = (r && r.error) || '后端没给原因（这一步可能没执行，先看服务日志）';
    return;
  }
  const out = (r.groups || []).map(g => {
    const okn = (g.done || []).length, badn = (g.blocked || []).length;
    return `<div class="${g.ok ? 'box ok' : 'box warn'}"><b>${esc(g.repoName || g.repo || '')}（${esc(g.kind || '')}）</b> · `
      + (g.ok ? `还原了 ${okn} 个` : `这一组没还原成（${badn} 条轮不到）`)
      + (okn ? `<div class="muted small">${g.done.map(p => esc(p)).join('<br>')}</div>` : '')
      + (badn ? `<div class="muted small">${(g.blocked || []).map(b => esc((b.path || '') + '：' + (b.reason || ''))).join('<br>')}</div>` : '')
      + (!g.ok && (g.err || '').trim() ? `<div class="muted small">命令原话：${esc(String(g.err).trim().slice(0, 400))}</div>` : '')
      + `</div>`;
  });
  if ((r.skipped || []).length) {
    out.push('<div class="box warn"><b>这些路径没进这一步</b><div class="muted small">'
      + r.skipped.map(s => esc((s.path || '') + '：' + (s.reason || ''))).join('<br>') + '</div></div>');
  }
  $('#vcsRvOut').innerHTML = out.join('');
  const doneSet = new Set();
  (r.groups || []).forEach(g => (g.done || []).forEach(p => doneSet.add(normAbs(p))));
  doneSet.forEach(k => { fsSel.delete(k); fsSt.delete(k); });
  VCSRV.busy = false; cl.disabled = false;
  go.disabled = false;
  go.textContent = doneSet.size ? `已还原 ${doneSet.size} 个 · 关闭` : '没有文件被还原 · 关闭';
  go.title = doneSet.size ? '这些文件的本地改动已放弃' : '逐条原因见上面';
  $('#vcsRvClose').textContent = '关闭';
  // 盘上的内容已经回到已提交那一版：清单与两棵树按现在的盘重问，别再摆着「改」那一档颜色
  await fsInvalidate();
}
$('#vcsRvGo').onclick = () => { if (!VCSRV.busy) vcsRvRun(); };
$('#vcsRvClose').onclick = () => { if (!VCSRV.busy) hideModal($('#vcsRvModal')); };

/* ================= 工作区文件搜索（顶栏那一个框 + 结果小弹屏；编辑器里的那一条共用同一套） =========
   范围＝选定的工作区那一棵树，越不出这个根；排除口径由后端 notes 原话回给界面，前端一个字都不自己编。
   点开一条命中才开大编辑器，同时把这份结果收起（用户要的「前面的搜索结果隐藏掉」）。 */
const GS = { seq: 0, timer: 0, last: null, scope: new Set(), dirs: null, dirKey: '', loading: false, scopeBtn: null, inc: '' };
const GS_SCOPE_KEY = 'agenthub.gsScope';
const GS_WS_KEY = 'agenthub.gsWs';   // 上次亲手挑的工作区（顶栏搜索下拉/工作台下拉/会话分组）
let gsWsRestored = false;            // 只在开机后试一次：之后用户主动清空落点不能被它拽回去

/** 记住用户亲手挑的工作区：只认登记过且没隐藏的那一行，存树里的写法（路径归一）。 */
function gsWsRemember(p) {
  const w = workspaces.find(x => !x.hidden && samePath(x.path, p));
  if (!w) return;   // 临时浏览/未登记目录不记：下次进页面它们未必还在
  try { localStorage.setItem(GS_WS_KEY, w.path); } catch (e) { /* 隐私模式写不进，本次页面内照旧 */ }
}

/** 开机恢复上次挑的工作区：工作区名单回来以后才试（候选要按这份名单核对）。
 *  只在还没有别的落点时动手——深链接/会话默认先到就先按它们走；记过的目录已经不登记或
 *  被隐藏就当没记（顺手清掉），别每次重画都去试一个不存在的目录。 */
function gsWsRestore() {
  if (gsWsRestored || selWs || !workspaces.length) return;
  let p = '';
  try { p = localStorage.getItem(GS_WS_KEY) || ''; } catch (e) { gsWsRestored = true; return; }
  if (!p) { gsWsRestored = true; return; }
  const w = workspaces.find(x => samePath(x.path, p));
  gsWsRestored = true;
  if (w && !w.hidden) wsSet(w.path);
  else try { localStorage.removeItem(GS_WS_KEY); } catch (e) { /* 清不掉就算了 */ }
}
/* 「额外排除」记一份全局的（用户点名：不分工作区，但要能记住、也要能改）。
   顶栏和编辑器结果条两个框是同一份值的两面，改哪儿两边一起动；清空就是不再额外排除。 */
const GS_EX_KEY = 'agenthub.gsEx';

/** 搜哪个目录：只认选定的工作区（现在这个落点在工作台与会话页两边都能换，见 wsSet）。 */
function gsDir() { return currentDir() || selWs || ''; }

/** 勾了的范围（一级目录名）。没勾＝整棵工作区，后端 notes 里也会原样念这一条。 */
function gsScopeParam() { return [...GS.scope].join(','); }

/** 换工作区就把上一棵目录的范围清干净：范围是按一级目录名记的，留着会让「搜 B」实际搜的是 A 下面。
 *  先把这一棵记着的勾选装回来再画按钮：反过来画的话，按钮上写的是「整棵工作区」，
 *  点开弹层却是「已勾 2 个」——同一份范围两处各说一套（实测到的正是这一条）。 */
function gsScopeReset(dir) {
  GS.scope.clear();
  GS.dirs = null; GS.dirKey = '';
  if (dir) gsScopeRemember(dir);
  gsScopeBtnPaint();
  gsScopeHide();
}
/** 每个工作区各自记住自己勾过的那几个（切回来不用重勾一遍；跨工作区绝不串用）。 */
function gsScopeMemRead() {
  try { return JSON.parse(localStorage.getItem(GS_SCOPE_KEY) || '{}') || {}; } catch (e) { return {}; }
}
function gsScopeRemember(dir) {
  const m = gsScopeMemRead();
  const v = m[dir];
  if (Array.isArray(v) && v.length) v.forEach(x => GS.scope.add(String(x)));
}
function gsScopeSave(dir) {
  try {
    const m = gsScopeMemRead();
    if (GS.scope.size) m[dir] = [...GS.scope]; else delete m[dir];
    localStorage.setItem(GS_SCOPE_KEY, JSON.stringify(m));
  } catch (e) { /* 隐私模式存不上：本次页面内照样有效 */ }
}
/** 范围按钮现在有两枚（顶栏 #gsScope、编辑器头 #edScope），弹层只有一个 #gsScopePop。
    所以谁被点开的那一次要把自己记住：弹层贴在谁下面、aria-expanded 挂在谁身上，都按这一枚走。 */
function gsScopeBtns() { return ['#gsScope', '#edScope'].map(s => $(s)).filter(Boolean); }
function gsScopeBtnPaint() {
  // 两处文案由同一份 GS.scope 现算：只画顶栏那一枚的话，编辑器头会一直停在「整棵工作区」，
  // 而实际搜的却是勾了三个目录——同一份范围两个按钮各说一套（这一条以前踩过，口径必须一起刷）。
  const n = GS.scope.size;
  const label = n ? '范围：' + n + ' 个一级文件夹' : '范围：整棵工作区';
  for (const b of gsScopeBtns()) {
    b.textContent = label;
    b.classList.toggle('on', n > 0);
    b.title = (n ? '只搜这 ' + n + ' 个一级文件夹：' + [...GS.scope].join('、')
      : '搜整棵工作区。点开可以只勾其中几个一级文件夹，大工程里少扫很多文件。')
      + '\n（范围候选由后端按内置排除表算：. 开头的与 target/build/docs 这些不列）'
      + '\n这一枚和' + (b.id === 'gsScope' ? '编辑器头' : '顶栏') + '那一个是同一份勾选，改哪儿两边一起变。';
  }
}

function gsScopeHide() {
  const d = $('#gsScopePop'); if (!d) return;
  d.hidden = true;
  for (const b of gsScopeBtns()) b.setAttribute('aria-expanded', 'false');
  const b = GS.scopeBtn;
  // 这一层是点按钮开/关的，用 Esc 收掉之后焦点必须回到按钮上：不然键盘用户按一次 Esc 就得从头 Tab 一遍
  if (b && d.contains(document.activeElement)) b.focus();
  GS.scopeBtn = null;
}
function gsScopePlace() {
  const d = $('#gsScopePop'), b = GS.scopeBtn || $('#gsScope');
  if (!d || !b) return;
  const r = b.getBoundingClientRect();
  d.style.right = 'auto';
  const left = Math.max(12, Math.min(r.left, innerWidth - 420));
  d.style.left = left + 'px';
  d.style.top = Math.round(r.bottom + 6) + 'px';
  d.style.width = Math.max(360, Math.min(640, innerWidth - left - 14)) + 'px';
}
async function gsScopeOpen(btn) {
  const d = $('#gsScopePop');
  if (!d.hidden && (!btn || GS.scopeBtn === btn)) { gsScopeHide(); return; }
  GS.scopeBtn = btn || $('#gsScope');
  // aria-expanded 只挂在「点开它的那一枚」上：弹层只有一个，两枚都标 true 就等于两处都在声称自己摊开了同一层。
  GS.scopeBtn.setAttribute('aria-expanded', 'true');
  // 从编辑器头那枚点开时，弹层必须盖在模态上面：.gsdrop 平时是 z-index 46，低于最浅的模态 60，
  // 不抬这一档就会「点了范围按钮、弹层却在编辑器背后」——跟找定义浮层同一档处理（见 .eddef）。
  d.classList.toggle('edabove', GS.scopeBtn.id === 'edScope');
  const dir = gsDir();
  if (!dir) {
    d.hidden = false; gsScopePlace();
    $('#gsScopeStat').textContent = '先选工作区';
    $('#gsScopeList').innerHTML = '<div class="box warn">范围是相对于工作区根列的：先到上面选好工作区（工作台的下拉，或在会话页点一个工作区分组），这里才有一级文件夹可勾。</div>';
    return;
  }
  d.hidden = false; gsScopePlace();
  if (GS.dirs && GS.dirKey === dir) { gsScopePaint(); return; }
  $('#gsScopeStat').textContent = '正在列这一级目录（只看一层，不往下走、不读正文）…';
  $('#gsScopeList').innerHTML = '';
  let r;
  try { r = await jget('/api/fs/scopes?path=' + encodeURIComponent(dir)); }
  catch (e) {
    $('#gsScopeStat').textContent = '读不到';
    $('#gsScopeList').innerHTML = '<div class="box err">' + esc((e && e.message) || e) + '</div>';
    return;
  }
  if (r.error) {
    $('#gsScopeStat').textContent = '读不到';
    $('#gsScopeList').innerHTML = '<div class="box err">' + esc(r.error) + '</div>';
    return;
  }
  GS.dirs = r.dirs || []; GS.dirKey = dir;
  // 勾过但已经不在这份名单里的（目录被删/改名）当场丢掉，不能让它继续出现在按钮上
  const gone = [...GS.scope].filter(x => !GS.dirs.some(d2 => d2.name === x));
  gone.forEach(x => GS.scope.delete(x));
  if (gone.length) { gsScopeBtnPaint(); gsScopeSave(dir); gsFlagPaint(); }   // 剪掉的这几个同样要立刻从按钮和药丸上消失
  gsScopePaint();
}
function gsScopePaint() {
  const stat = $('#gsScopeStat'), list = $('#gsScopeList'), note = $('#gsScopeNote');
  stat.textContent = GS.dirs.length + ' 个一级文件夹 · 已勾 ' + GS.scope.size + ' 个';
  list.innerHTML = GS.dirs.map(d => `<label class="gsrow scp ${GS.scope.has(d.name) ? 'on' : ''}"
      title="只搜 ${escA(d.name)} 这一棵（它下面还有多少文件这里不数，勾上之后搜索会当场报扫了几个）">
      <span class="cpick ${GS.scope.has(d.name) ? 'on' : ''}" role="checkbox" tabindex="0"
        aria-checked="${GS.scope.has(d.name)}" data-scp="${escA(d.name)}"></span><span class="gsnm">${esc(d.name)}</span></label>`).join('')
    || '<div class="muted">这一级没有可搜的文件夹（要么都是文件，要么全被内置排除口径挡掉了）。</div>';
  // 这一层念的是「接下来要这么搜」，所以按当前勾选现算。上一次搜完回的那句「范围：…」只有跟当前勾选
  // 一致时才配再念一遍——不一致还照抄，等于把上一批目录说成这一批的（实测到「都不选」之后脚注仍写着五个目录）。
  const cur = [...GS.scope].sort().join('、');
  const last = (GS.last && GS.last.scope || []).slice().sort().join('、');
  const same = !!GS.last && cur === last;
  note.textContent = (cur ? '范围：只搜这 ' + GS.scope.size + ' 个一级目录 —— ' + cur
    : '一个都不勾＝搜整棵工作区。')
    + (same ? (GS.last.notes || []).filter(x => /^这一条范围没用上/.test(String(x))).join(' ') : '');
}
$('#gsScope').onclick = () => gsScopeOpen($('#gsScope'));
$('#edScope').onclick = () => gsScopeOpen($('#edScope'));
$('#gsScopeClose').onclick = gsScopeHide;
$('#gsScopeAll').onclick = () => { (GS.dirs || []).forEach(d => GS.scope.add(d.name)); gsScopeAfter(); };
$('#gsScopeNone').onclick = () => { GS.scope.clear(); gsScopeAfter(); };
/** 勾一格：整行都能点（名单里行这么宽，只认那颗 14px 的小方块太抠），Enter/空格同样算一次。 */
function gsScopeToggle(el) {
  if (!el) return;
  const wasFocused = document.activeElement === el;
  const nm = el.dataset.scp;
  if (GS.scope.has(nm)) GS.scope.delete(nm); else GS.scope.add(nm);
  gsScopeAfter();
  // 名单整块重画会把焦点丢掉，键盘用户勾一次就得重新 Tab 一遍——勾完把焦点放回同一格
  if (wasFocused) { const again = $('#gsScopeList').querySelector(`[data-scp="${CSS.escape(nm)}"]`); if (again) again.focus(); }
}
$('#gsScopeList').addEventListener('click', (e) => {
  const row = e.target.closest('.gsrow.scp');
  if (!row) return;
  e.preventDefault();
  gsScopeToggle(row.querySelector('[data-scp]'));
});
$('#gsScopeList').addEventListener('keydown', (e) => {
  if (e.key !== 'Enter' && e.key !== ' ' && e.key !== 'Spacebar') return;
  const box = e.target.closest('[data-scp]');
  if (!box) return;
  e.preventDefault();
  gsScopeToggle(box);
});
/** 勾完只做该做的四件事：按钮上的数字、顶栏药丸、这一层名单、正在搜的话立刻按新范围重跑。 */
function gsScopeAfter() {
  gsScopeBtnPaint();
  if (GS.dirKey) gsScopeSave(GS.dirKey);
  gsScopePaint();
  // 顶栏那颗药丸是「此刻搜的哪一片」的恒显处：范围改了不刷新它，读到的还是上一条口径
  gsFlagPaint();
  if (GS.last && $('#gsQ').value.trim()) gsRun('pop');
}


/** 两枚工作区下拉（顶栏 #gsWsPick、编辑器头 #edWsPick）共用这一套画法：
 *  候选＝登记过且没隐藏的工作区；当前落点若不在其中（未登记 / 已隐藏 / 临时浏览）
 *  由 gsFlagPaint 补一条明写来路的合成项。两枚恒显，选完都走 wsSet 这一个入口。 */
function wsPickRebuild(sel) {
  if (!sel) return;
  const cur = sel.value;
  const list = workspaces.filter(w => !w.hidden);
  sel.innerHTML = '<option value="">' + (list.length ? '（先选工作区）' : '（还没登记工作区）') + '</option>'
    + list.map(w => `<option value="${esc(w.path)}">${esc(w.name)}${w.git ? ' · git' : ''}</option>`).join('');
  sel.value = (cur && list.some(w => samePath(w.path, cur))) ? cur : '';
}
function gsWsPickRebuild() {
  wsPickRebuild($('#gsWsPick'));
  wsPickRebuild($('#edWsPick'));
}
/** 把一枚下拉对齐到落点，必要时补合成项。哪一枚都恒显、都能换。 */
function wsPickPaint(sel, dir) {
  if (!sel) return;
  sel.querySelectorAll('option[data-synth]').forEach(o => o.remove());
  if (dir && ![...sel.options].some(o => samePath(o.value, dir))) {
    const hid = workspaces.find(x => x.hidden && samePath(x.path, dir));
    const o = document.createElement('option');
    o.value = dir; o.dataset.synth = '1';
    o.textContent = baseName(dir) + (hid ? '（已隐藏 · 落点还留着）'
      : (samePath(dir, tempDir) ? '（临时浏览，未登记）' : '（未登记 · 会话带来）'));
    o.title = hid
      ? '这个工作区被你隐藏了，所以选单里不列它；但当前落点正是它，搜索照旧能用。要彻底换走就在上面另选一个，要让它回到列表请到「工作区」页点「恢复显示」。'
      : '这个目录没登记成工作区（只是在它下面跑过对话或临时浏览进来）。搜索照样能搜它，要长期用请到「工作区」页登记。';
    sel.insertBefore(o, sel.options[1] || null);
  }
  sel.value = dir;
  sel.classList.toggle('nowork', !dir);
  sel.title = dir
    ? (sel.id === 'edWsPick'
      ? '编辑器左栏的目录树与这里的搜索都在这棵目录里走：' + dir + '（与顶栏、工作台同一个落点，随时可以换）'
      : '搜索只在 ' + dir + ' 这一棵目录里走；随时在这里换工作区（与「工作台」同一个落点，文件树与会话一起跟过来）。')
    : '还没选工作区：在这里或「工作台」的「工作区」下拉里选一个，选完立刻就能搜。';
}
$('#gsWsPick').onchange = async () => {
  const v = $('#gsWsPick').value;
  if (!v) return;
  wsSet(v, true);      // 工作台下拉、会话树、搜索范围、文件树一起跟过来（与在那边选同一个落点）；亲手挑的要记住
  await enrichWs(v).catch(() => { });
  updateWriteHint();
  // 已经打了关键字的人选完工作区就该看到结果，不用再把字敲一遍
  if ($('#gsQ').value.trim()) gsRun('pop');
};
$('#edWsPick').onchange = async () => {
  const v = $('#edWsPick').value;
  if (!v) return;
  wsSet(v, true);      // 同一个落点：顶栏下拉、工作台、会话树、两棵树一起换
  await enrichWs(v).catch(() => { });
  updateWriteHint();
  // 编辑器里正开着搜索结果的话，按新工作区立刻重跑，别把上一棵的命中留在屏幕上
  if ($('#edQ').value.trim() && !$('#edRes').hidden) gsRun('ed');
};

function gsFlagPaint() {
  const el = $('#gsFlag'), dir = gsDir();
  // 工作区下拉恒显：value 对齐当前落点；落点没登记 / 被隐藏 / 临时浏览时补一条合成项，
  // 不能因为「选单里没有这一条」就把当前落点显示成空（那等于把有说成没有）。
  wsPickPaint($('#gsWsPick'), dir);
  wsPickPaint($('#edWsPick'), dir);
  // 这一格只报「额外排除了什么」：范围数字在旁边的范围按钮上，工作区名字在下拉里，同一信息不摆两遍。
  const ex = ($('#gsEx') ? $('#gsEx').value : '').trim();
  if (el) {
    el.hidden = !ex;
    el.textContent = ex ? '额外排除 ' + ex : '';
    el.title = ex ? '此刻少搜了这几类名字（全局记在本机浏览器里，不分工作区，随时可改可清）：' + ex : '';
  }
}

/** 关键字在正文里的那一段要能一眼看见：转义后按命中位置切开，包一层 .gshl。
 *  关键字带 * 时（第七十四批）按字面量段分别找命中再合并区间——不能对已转义的 HTML 二次处理，
 *  也不能只亮第一段（用户写的 abc*def 两段都该亮）。整条只有 * 没有字面量就不亮。 */
function gsHl(s, q) {
  s = String(s == null ? '' : s); q = String(q || '').trim();
  if (!q) return esc(s);
  const lits = q.indexOf('*') >= 0 ? q.split(/\*+/).filter(x => x) : [q];
  if (!lits.length) return esc(s);
  const ls = s.toLowerCase();
  // 各字面量段的所有命中先收成区间再合并，重叠的跳过；超长行封顶 200 段防刷屏
  const spans = [];
  for (const lit of lits) {
    const ll = lit.toLowerCase();
    for (let i = ls.indexOf(ll); i >= 0; i = ls.indexOf(ll, i + ll.length)) {
      spans.push([i, i + lit.length]);
      if (spans.length >= 200) break;
    }
  }
  if (!spans.length) return esc(s);
  spans.sort((a, b) => a[0] - b[0]);
  let out = '', pos = 0;
  for (const sp of spans) {
    if (sp[0] < pos) continue;
    out += esc(s.slice(pos, sp[0])) + '<em class="gshl">' + esc(s.slice(sp[0], sp[1])) + '</em>';
    pos = sp[1];
  }
  return out + esc(s.slice(pos));
}

function gsRows(r, q) {
  const hs = r.hits || [];
  if (!hs.length) return '<div class="muted">这个关键字在这棵目录树里没命中（先确认上面的排除口径没有把它挡掉，或换个更短的关键字）。</div>';
  return hs.map(h => {
    const first = (h.lines && h.lines.length) ? h.lines[0].no : 0;
    const lines = (h.lines || []).map(l => `<span class="gsline"><i>${l.no}</i>${gsHl(l.text, q)}</span>`).join('');
    return `<button class="gsrow" data-gsf="${escA(h.path)}" data-gsl="${first}"
      title="在编辑器里打开 ${escA(h.path)}${first ? '，跳到第 ' + first + ' 行' : ''}">
      <span class="gs1"><span class="gsnm">${gsHl(h.name, q)}</span>`
      + `<span class="gsrel">${esc(h.rel)}</span>`
      + (h.nameHit ? '<span class="pill free">文件名命中</span>' : '')
      + (lines ? '' : '<span class="pill readonly">只有文件名命中</span>')
      + `</span>${lines ? `<span class="gs2">${lines}</span>` : ''}</button>`;
  }).join('');
}

/** 两个落点共用一份渲染：host='pop' 画顶栏小弹屏，'ed' 画编辑器里的结果条。 */
function gsPaint(host, r, q) {
  const stat = $(host === 'ed' ? '#edResStat' : '#gsStat');
  const hits = $(host === 'ed' ? '#edHits' : '#gsHits');
  const notes = $(host === 'ed' ? '#edNotes' : '#gsNotes');
  if (r.error) {
    stat.textContent = '搜不了';
    hits.innerHTML = `<div class="box err">${esc(r.error)}</div>`;
    notes.textContent = '';
    return;
  }
  GS.last = r;
  stat.textContent = `扫了 ${r.scanned} 个文件 · 命中 ${r.total} 条（文件名 ${r.nameHits}／正文 ${r.textHits}）`
    + ` · 用了 ${r.ms} ms · ${r.complete ? '已扫全' : '没扫全'}`
    + (r.jarSearched ? ` · 翻包 ${r.jarSearched} 个` : '');
  hits.innerHTML = gsRows(r, q);
  // 说明行（内置排除/范围/大小写/0x00/跳过计数）两个落点都不再显示：第五十八批先收了顶栏弹屏
  // （用户实报"这些说明就不要显示了"），第六十四批把编辑器结果条也收掉（用户点单「跟全局搜索框一样」）。
  // 口径在「范围」按钮的悬停里本来就有；没扫全那一档头部 stat 里也标了（已扫全/没扫全）。
  notes.textContent = ''; notes.hidden = true;
  if (!r.complete) stat.className = 'muted gsbad';
  else stat.className = 'muted';
}

/** @param host 'pop'（顶栏小弹屏）或 'ed'（编辑器里的结果条） */
async function gsRun(host) {
  const q = $(host === 'ed' ? '#edQ' : '#gsQ').value;
  const ex = $(host === 'ed' ? '#edEx' : '#gsEx').value;
  const mode = $(host === 'pop' ? '#gsMode' : '#edMode').value;
  const dir = gsDir();
  const stat = $(host === 'ed' ? '#edResStat' : '#gsStat');
  const hits = $(host === 'ed' ? '#edHits' : '#gsHits');
  if (host === 'pop') { $('#gsDrop').hidden = false; gsDropPlace(); } else $('#edRes').hidden = false;
  if (!dir) {
    gsFlagPaint();
    stat.textContent = '先选工作区';
    hits.innerHTML = '<div class="box warn">这个搜索只在选定的工作区里走。就在这排搜索框右边那颗「先选工作区」里直接选一个，选完这里立刻出结果（不用跳页）；也可以到「工作台」的「工作区」下拉里选，或用「浏览…」临时挑一个。</div>';
    $(host === 'ed' ? '#edNotes' : '#gsNotes').textContent = '';
    return;
  }
  if (!q.trim()) { stat.textContent = '输个关键字就能搜'; hits.innerHTML = ''; return; }
  const seq = ++GS.seq;
  stat.className = 'muted';
  stat.textContent = '正在搜 ' + baseName(dir) + ' …';
  hits.innerHTML = '<div class="muted">正在走这棵目录树（只读，不写任何东西）…</div>';
  const qs = '&q=' + encodeURIComponent(q) + '&exclude=' + encodeURIComponent(ex)
    + '&include=' + encodeURIComponent(GS.inc || '') + '&scope=' + encodeURIComponent(gsScopeParam());
  // 文件名＋正文模式：正文那一趟在大工程里要读很多文件，先在后台发起完整搜索，
  // 同时并行问一趟「只比文件名」（一趟目录走查，亚秒级）；文件名命中先画出来，不用干等正文扫完。
  let fullP = jget('/api/fs/search?path=' + encodeURIComponent(dir) + '&mode=' + encodeURIComponent(mode) + qs);
  fullP.catch(() => { });
  if (mode === 'both') {
    try {
      const rn = await jget('/api/fs/search?path=' + encodeURIComponent(dir) + '&mode=name' + qs);
      if (seq !== GS.seq) return;
      if (rn && !rn.error && rn.hits && rn.hits.length) {
        gsPaint(host, rn, q.trim());
        stat.textContent = '文件名命中先列出来了，正文还在搜…';
      }
    } catch (e) { /* 只是提前给一屏文件名命中，失败就等完整结果 */ }
  }
  let r;
  try {
    r = await fullP;
  } catch (e) {
    if (seq !== GS.seq) return;
    stat.textContent = '搜索请求失败';
    hits.innerHTML = `<div class="box err">${esc((e && e.message) || e)}</div>`;
    return;
  }
  if (seq !== GS.seq) return;      // 期间又敲了新的关键字：晚回来的这份作废
  gsPaint(host, r, q.trim());
}

/* 收起小弹屏时把还没落地的那次延迟搜索一起取消：不然 300/400 毫秒的定时器会在
   「点了命中行、编辑区已经开起来」之后才跑，gsRun 开头又把弹屏摊开（实测就是这一条）。 */
function gsDropHide() { clearTimeout(GS.timer); $('#gsDrop').hidden = true; }

/* ① 失去光标就收起（用户点的正是这个：结果摊在那儿，点别处它也不走）。
   三条一起才算做对，少一条就把「点命中行打开文件」这条路收走：
   ① 焦点离开「搜文件」这一条（连带结果弹屏、范围弹屏）才收——焦点挪到里面的「额外排除」框不算离开；
   ② 点结果行先 preventDefault，焦点压根不往外走（不然弹屏收在点击之前，那一行就点不着了）；
   ③ 点这一条与两个弹屏之外的任意位置也收：有些位置（纯文字的空白处）点了不会挪焦点，只靠 focusout 收不掉。 */
function gsOwns(node) {
  // #edScope 也算「自己人」：编辑器头那枚范围按钮点开的是同一个弹层，
  // 不算进来的话点它会先被这条 mousedown 收掉、再由 click 重新打开——「点一下关不掉」。
  return !!(node && node.closest && node.closest('#gsBar, #gsDrop, #gsScopePop, #edScope'));
}
$('#gsBar').addEventListener('focusout', (e) => { if (!gsOwns(e.relatedTarget)) { gsDropHide(); gsScopeHide(); } });
$('#gsDrop').addEventListener('focusout', (e) => { if (!gsOwns(e.relatedTarget)) { gsDropHide(); gsScopeHide(); } });
$('#gsScopePop').addEventListener('focusout', (e) => { if (!gsOwns(e.relatedTarget)) gsScopeHide(); });
$('#gsDrop').addEventListener('mousedown', (e) => { if (e.target.closest('.gsrow')) e.preventDefault(); });
/* 范围那一层的行同理，而且更要紧：勾一块是 14px，名字那一大片点了不该让焦点掉到 body 上——
   不掉的话上一条 focusout 会先把整层收掉，「点行文字没反应」就是这么来的。 */
$('#gsScopePop').addEventListener('mousedown', (e) => { if (e.target.closest('.gsrow.scp')) e.preventDefault(); });
document.addEventListener('mousedown', (e) => {
  // 找定义那一层是浮在编辑弹屏上的：点它自己（要挑一条）、点编辑框并按着 Ctrl（要跳）都算「还在用」，
  // 别在 mousedown 就收掉——收在 click 之前，那一条就永远点不着了（跟搜索结果弹屏同一个坑）。
  // 在编辑框里普通点击（不带 Ctrl）是去放光标了，这一层就该收。
  const t = e.target;
  const keep = !!(t && t.closest) && (t.closest('#edDef')
    || ((t.closest('#edText') || t.closest('.cm-content')) && e.ctrlKey));
  if (!keep) edDefHide();
  // 行尾徽标点开的「用法/实现」明细同理：点它自己（挑一条）不算离开，点别处就收。
  if (!(t && t.closest && t.closest('#edUse'))) edUseHide();
  if (gsOwns(e.target)) return;
  gsDropHide(); gsScopeHide();
}, true);

/** 小弹屏贴在「搜文件」这一条下面：这一条会随窗口宽度换行，写死 top 会盖住输入框或飘空。 */
function gsDropPlace() {
  const d = $('#gsDrop'), bar = $('#gsBar'), gs = $('#gs');
  if (!d || !bar || !gs) return;
  const b = bar.getBoundingClientRect(), g = gs.getBoundingClientRect();
  const left = Math.max(12, Math.min(g.left, innerWidth - 360));
  d.style.right = 'auto';
  d.style.left = left + 'px';
  d.style.top = Math.round(b.bottom + 6) + 'px';
  d.style.width = Math.max(360, Math.min(900, innerWidth - left - 14)) + 'px';
}
addEventListener('resize', () => { if (!$('#gsDrop').hidden) gsDropPlace(); });

/** 顶栏框：停顿 300 毫秒自动搜，回车立刻搜。 */
if (window.AHHist) {
  window.AHHist.attach($('#gsQ'), 'global.search', { onlyEmpty: true });
  window.AHHist.attach($('#edQ'), 'global.search', { onlyEmpty: true });
}
const gsRemember = (host) => {
  const v = ($(host === 'ed' ? '#edQ' : '#gsQ').value || '').trim();
  if (v && window.AHHist) window.AHHist.add('global.search', v);
};
$('#gsQ').oninput = () => { clearTimeout(GS.timer); GS.timer = setTimeout(() => gsRun('pop'), 300); };
$('#gsQ').onkeydown = (e) => { if (e.key === 'Enter') { clearTimeout(GS.timer); gsRemember('pop'); gsRun('pop'); } };
$('#gsQ').addEventListener('change', () => gsRemember('pop'));
$('#gsQ').onfocus = () => { if (GS.last && $('#gsQ').value.trim()) { $('#gsDrop').hidden = false; gsDropPlace(); } };
$('#gsMode').onchange = () => { if (!$('#gsDrop').hidden || GS.last) gsRun('pop'); };
$('#gsClose').onclick = gsDropHide;
$('#edMode').onchange = () => { if (!$('#edRes').hidden) gsRun('ed'); };

/* 额外排除：两个落点（顶栏小弹屏／编辑器结果条）是同一份值的两面——改哪儿另一边跟着变，
   并记到浏览器本地那一份全局档上（不分工作区）。清空框子（点框里的 × 或删干净）就是不再额外排除，
   存的也跟着清掉。这一份只影响"搜哪些名字"，不写盘、不动任何文件。 */
function gsExRead() {
  try { return localStorage.getItem(GS_EX_KEY) || ''; } catch (e) { return ''; }
}
function gsExSeed() {
  const v = gsExRead();
  if (!v) return;
  $('#gsEx').value = v; $('#edEx').value = v;
}
function gsExApply(v) {
  ['#gsEx', '#edEx'].forEach(sel => { const el = $(sel); if (el && el.value !== v) el.value = v; });
  try {
    if (v.trim()) localStorage.setItem(GS_EX_KEY, v);
    else localStorage.removeItem(GS_EX_KEY);
  } catch (e) { /* 隐私模式写不进：这一次搜照样按这份口径走，只是下次打开不带 */ }
  gsFlagPaint();
  clearTimeout(GS.timer);
  GS.timer = setTimeout(() => {
    if (!$('#gsDrop').hidden || GS.last) gsRun('pop');
    if (!$('#edRes').hidden) gsRun('ed');
  }, 400);
}
$('#gsEx').oninput = () => gsExApply($('#gsEx').value);
$('#edEx').oninput = () => gsExApply($('#edEx').value);
gsExSeed();

/* 包含格式：临时口径，刻意不写 localStorage（用户点单「临时可能需要」）：刷新页面就清空。
   两个落点同一份值；只影响这一轮搜索走哪些文件，不写盘、不动任何文件。 */
function gsIncApply(v) {
  GS.inc = v;
  ['#gsInc', '#edInc'].forEach(sel => { const el = $(sel); if (el && el.value !== v) el.value = v; });
  clearTimeout(GS.timer);
  GS.timer = setTimeout(() => {
    if (!$('#gsDrop').hidden || GS.last) gsRun('pop');
    if (!$('#edRes').hidden) gsRun('ed');
  }, 400);
}
$('#gsInc').oninput = () => gsIncApply($('#gsInc').value);
$('#edInc').oninput = () => gsIncApply($('#edInc').value);

/* 结果行是重绘出来的，用委托：点一条就开成一个标签页，小弹屏当场收起。 */
$('#gsDrop').addEventListener('click', (e) => {
  const row = e.target.closest('.gsrow');
  if (!row) return;
  e.preventDefault();
  gsRemember('pop');
  gsDropHide();
  edOpen(row.dataset.gsf, Number(row.dataset.gsl) || 0);
});
$('#edRes').addEventListener('click', (e) => {
  const row = e.target.closest('.gsrow');
  if (!row) return;
  e.preventDefault();
  gsRemember('ed');
  edOpen(row.dataset.gsf, Number(row.dataset.gsl) || 0);
});
$('#edQ').oninput = () => { clearTimeout(GS.timer); GS.timer = setTimeout(() => gsRun('ed'), 300); };
$('#edQ').onkeydown = (e) => { if (e.key === 'Enter') { clearTimeout(GS.timer); gsRemember('ed'); gsRun('ed'); } };
$('#edQ').addEventListener('change', () => gsRemember('ed'));
$('#edResClose').onclick = () => { $('#edRes').hidden = true; };
/* 搜索结果条失焦自动收（第六十四批补③，用户点单）：跟主页全局搜索同一条路——点别处就收，
   不用再手动点「收起」。三个豁免：焦点回到搜索框自己（继续打字）、焦点还在结果区内部、
   鼠标正悬停在结果区上（正要去点某一条）——三个都不满足才收。120ms 的延迟是让「点结果行」
   那一下先落地（点击瞬间焦点已离开搜索框，但目标动作正要发生）。 */
$('#edQ').addEventListener('blur', () => {
  setTimeout(() => {
    const res = $('#edRes');
    if (res.hidden) return;
    const a = document.activeElement;
    if (a && (a === $('#edQ') || res.contains(a))) return;
    if (res.matches(':hover')) return;
    res.hidden = true;
  }, 120);
});
$('#edQ').addEventListener('focus', () => { if (GS.last && $('#edQ').value.trim()) $('#edRes').hidden = false; });
gsFlagPaint();

/* ================= 编辑器：一次开好几个文件，标签页切换，能改能存 =================
   只有这一条打开路径：文件树里的文件、结果正文里的相对链接、搜索命中，全走 edOpen() 开成标签页，
   不再另留一套「只看不能改」的弹层。字符集／BOM／行尾由后端 detect 出来并按原样写回，
   界面只念口径，绝不在前端自己换算（换一次就可能换坏一次）。 */
const ED_KEY = 'agenthub.edTabs';
const ED = { tabs: [], active: '' };
/** 旧引用还在用（正文里的相对链接要知道当前文件在哪个目录），这里始终是活动标签页的一份镜像。 */
const fileCtx = { path: '', text: '', md: false, rendered: true };

function edTabOf(p) { return ED.tabs.find(t => t.path === p); }
function edCur() { return edTabOf(ED.active); }

/* ---------- 编辑区内核：CodeMirror 6 与旧文本框（第二十四批） ----------
   用户点名的原则是「不许点了半天没反应」，所以这一层只做换文本面：
   打开文件、保存（编码/BOM/行尾）、查找、跳行、每页记住滚动与光标、Ctrl+悬停找定义、
   左栏定位全都不动，改由这里把「取正文 / 取选区 / 取滚动 / 放回位置」翻译成两边各自的做法。
   CM6 是离线打包的 vendor/cm6/cm6.js（MIT），第一次打开编辑器时才加载；加载失败就退回旧文本框，
   并把原因写在提示条里，不静默变成空白。
   开关记在 localStorage['agenthub.edEngine']：默认 cm，明确选过旧文本框才是 ta。 */

const ED_ENGINE_KEY = 'agenthub.edEngine';
const EDCM = { ok: false, loading: null, err: '', view: null, tab: '', lang: '' };

function edEngineWant() {
  let v = '';
  try { v = localStorage.getItem(ED_ENGINE_KEY) || ''; } catch (e) { /* 隐私模式：本次会话按默认 */ }
  return v === 'ta' ? 'ta' : 'cm';
}
function edCMOn() { return edEngineWant() === 'cm' && EDCM.ok; }

/** 按需加载内核脚本：已经加载过就直接返回；正在加载就复用同一个 Promise，不重复插 <script>。 */
function cmEnsure() {
  if (EDCM.ok) return Promise.resolve(true);
  if (EDCM.loading) return EDCM.loading;
  EDCM.loading = new Promise((resolve) => {
    const s = document.createElement('script');
    s.src = WEB_BASE + '/vendor/cm6/cm6.js';
    s.async = true;
    s.onload = () => {
      EDCM.ok = !!(window.AHCM && window.AHCM.createState && window.AHCM.createView);
      EDCM.err = EDCM.ok ? '' : '脚本已加载，但没有导出编辑器接口';
      resolve(EDCM.ok);
    };
    s.onerror = () => { EDCM.ok = false; EDCM.err = '脚本加载失败（/web/vendor/cm6/cm6.js）'; resolve(false); };
    document.head.appendChild(s);
  });
  EDCM.loading.then(() => { EDCM.loading = null; edEnginePaint(); });
  return EDCM.loading;
}

/** 头部那枚开关：恒显当前内核；CM6 没加载成功时把原因放进悬停提示，并保留重试。 */
function edEnginePaint() {
  const b = $('#edEngine');
  if (!b) return;
  const t = edCur(), want = edEngineWant(), actual = edCMOn() ? 'cm' : 'ta';
  b.setAttribute('aria-pressed', actual === 'cm' ? 'true' : 'false');
  b.classList.toggle('on', actual === 'cm');
  if (want === 'cm' && !EDCM.ok) {
    b.title = '⌨ 编辑器内核（CM6 没加载成功：' + (EDCM.err || '原因未知')
      + '。现在仍可用旧文本框编辑与保存；点一下重试。当前：旧文本框。';
  } else if (actual === 'cm') {
    b.title = `⌨ 编辑器内核：当前 CodeMirror 6（着色：${(t && t.cmLang) || '—'}）。点一下切回旧文本框；`
      + '正文、保存、编码与行尾都不变，切换会重建这一页的撤销历史。';
  } else {
    b.title = '⌨ 编辑器内核：当前旧文本框。点一下切到 CodeMirror 6（着色/括号匹配/撤销重做）；'
      + '正文与保存不变，切换会重建这一页的撤销历史。';
  }
}

/* 切页后「下一帧再放一次滚动位置」只留一支，并且可以被跳行撤掉：
   行高没量完时那一次补放是必要的，但它会和 edJumpLine 的 scrollIntoView 抢同一个滚动位置——
   结果就是「文件打开了、光标也停在第 N 行，视口却还在上次看的那一屏」。 */
let edScrollRestoreRaf = 0;
function edScrollRestoreCancel() {
  if (edScrollRestoreRaf) { cancelAnimationFrame(edScrollRestoreRaf); edScrollRestoreRaf = 0; }
}
function edScrollRestoreSoon(v, top, left, p) {
  edScrollRestoreCancel();
  edScrollRestoreRaf = requestAnimationFrame(() => {
    edScrollRestoreRaf = 0;
    if (EDCM.view === v && ED.active === p) {
      v.scrollDOM.scrollTop = top;
      v.scrollDOM.scrollLeft = left;
    }
  });
}

/* ================= Java 编辑器语义服务（路线 B：后端 javac） =================
   三期能力共用后端 com.agenthub.workspace.JavaSem 这一套 javac 语义引擎（/api/java/lint|complete|hover）：
   ① 诊断/语义检查：错误、警告画波浪线 + 悬停原话 + 底栏药丸/诊断清单（点一条跳行）；保存或手动检查全量，
      打字后防抖自动检查，并传 caretLine 让当前行及之后的诊断先暂缓，避免敲到一半满屏假报错；光标挪开自动补查。
   ② 对象.成员补全：敲『.』或 Ctrl+空格，后端在点号后插哨兵法方法调用哨兵算接收者真实类型；前端拿整份成员表
      本地继续按前缀过滤，上下键选、Enter/Tab 接受（方法自动补括号并把光标放括号里）、Esc 收起。
   ③ 悬停提示：先看落没落进诊断范围（显示编译器原话），没有则停 330 毫秒问 /api/java/hover，
      显示元素种类/签名/所属类/Javadoc。
   全部基于 CodeMirror 6 的坐标与 dispatch，不重打 vendor/cm6/cm6.js；旧文本框内核下这一层整体隐藏（与行尾徽标同一档）。
   Maven 依赖、lombok 注解处理器、源码根与 GBK 解码都在后端 JavaSem 里，前端不重复维护任何规则。 */
const EDSEM = {
  tab: '',
  lintTimer: 0, lintTarget: '', lintFull: true, lintOpen: false, lintAnchor: null,
  diagRaf: 0,
  cmpSeq: 0,
  cmp: {
    open: false, visible: false, noteOnly: false, loading: false, loadingHead: -1, manual: false,
    items: [], view: [], total: 0, sel: 0, dot: -1, from: -1, head: -1,
    prefix: '', receiver: '', receiverType: '', note: '',
  },
  hov: { timer: 0, seq: 0, x: 0, y: 0, pendingKey: '', showing: null },
};
const ED_ID_CH = /[\p{L}\p{N}_$]/u;
function edIsIdentChar(ch) { return !!ch && ED_ID_CH.test(ch); }
function edJavaPath(p) { return /\.java$/i.test(String(p || '')); }
/** 此刻这一页是不是「CM6 挂着的 Java 编辑视图」：语义层的所有入口都认这一条。 */
function edSemOn(t) {
  return !!(t && t.loaded && t.view === 'edit' && edJavaPath(t.path) && EDCM.view
    && EDCM.tab === t.path && !$('#edCm').hidden && !$('#edWrap').hidden);
}
function edSemCurrentLine() {
  const t = edCur(), v = EDCM.view;
  if (v && t && EDCM.tab === t.path) {
    try { return v.state.doc.lineAt(v.state.selection.main.head).number; } catch (e) { /* 落回 1 */ }
  }
  return 1;
}
/** 逐字符词法扫描（只认注释与字符串/字符/文本块）：判断某个偏移处在什么词法状态。 */
function edJavaLexState(text, pos) {
  let state = 'normal';
  const n = Math.min(Math.max(0, pos), text.length);
  for (let i = 0; i < n; i++) {
    const c = text.charAt(i), c2 = text.charAt(i + 1);
    if (state === 'line') { if (c === '\n') state = 'normal'; continue; }
    if (state === 'block') { if (c === '*' && c2 === '/') { state = 'normal'; i++; } continue; }
    if (state === 'string') { if (c === '\\') { i++; continue; } if (c === '"') state = 'normal'; continue; }
    if (state === 'char') { if (c === '\\') { i++; continue; } if (c === "'") state = 'normal'; continue; }
    if (state === 'textblock') {
      if (c === '"' && c2 === '"' && text.charAt(i + 2) === '"') { state = 'normal'; i += 2; }
      continue;
    }
    if (c === '/' && c2 === '/') { state = 'line'; i++; continue; }
    if (c === '/' && c2 === '*') { state = 'block'; i++; continue; }
    if (c === '"' && c2 === '"' && text.charAt(i + 2) === '"') { state = 'textblock'; i += 2; continue; }
    if (c === '"') { state = 'string'; continue; }
    if (c === "'") { state = 'char'; continue; }
  }
  return state;
}

/* ---------- 语义检查（lint）状态、药丸、诊断清单 ---------- */
function edSemClasspathText(cp) {
  if (!cp) return '';
  const parts = [];
  if (cp.maven) parts.push('Maven 依赖 ' + (cp.jars || 0) + ' 个 jar（' + (cp.pom || 'pom.xml') + '）');
  else parts.push('没有 pom.xml：只用 JDK 自带类库');
  if (cp.lombok) parts.push('lombok 注解处理器已挂载');
  if (cp.sourceLevel) parts.push('Java ' + cp.sourceLevel);
  return parts.join(' · ');
}
function edLintCancelPending() {
  clearTimeout(EDSEM.lintTimer);
  EDSEM.lintTimer = 0;
  EDSEM.lintTarget = '';
}
function edLintSoon(t, delay, full) {
  if (!t || !edJavaPath(t.path)) return;
  clearTimeout(EDSEM.lintTimer);
  EDSEM.lintTarget = t.path;
  EDSEM.lintFull = !!full;
  EDSEM.lintTimer = setTimeout(() => {
    EDSEM.lintTimer = 0;
    const cur = edCur();
    if (!cur || cur.path !== t.path) return;
    edLintRun(t, { full: EDSEM.lintFull });
  }, Math.max(0, delay == null ? 700 : delay));
  if (edCur() === t) edLintPaint(t);
}
async function edLintRun(t, opts) {
  opts = opts || {};
  if (!t || !edSemOn(t)) return;
  const full = !!opts.full;
  const text = t.text;
  const caretLine = full ? 0 : edSemCurrentLine();
  if (!full && !opts.force && t.jlint && t.jlint.r && !t.jlint.err && t.jlint.text === text
      && (t.jlint.caretLine === caretLine || !(t.jlint.r.deferredCount > 0))) {
    edLintPaint(t);
    return;
  }
  const j = t.jlint || (t.jlint = { r: null, text: '', caretLine: 0, at: 0, err: '', running: false });
  const my = (t.jlintSeq = (t.jlintSeq || 0) + 1);
  j.running = true;
  j.caretLine = caretLine;
  edLintPaint(t);
  let r = null;
  try { r = await jpost('/api/java/lint', { path: t.path, text, caretLine }, { timeoutMs: 90000 }); }
  catch (e) { r = { error: '语义检查请求失败：' + ((e && e.message) || e) }; }
  if (t.jlintSeq !== my || !ED.tabs.includes(t)) return;
  j.running = false;
  if (!r || r.error) {
    j.err = (r && r.error) || '后端没给原因';
    j.r = null;
  } else {
    j.err = '';
    j.r = r;
    j.text = text;
    j.caretLine = caretLine;
    j.at = Date.now();
  }
  if (edCur() === t) {
    edLintPaint(t);
    edSemScheduleDiag();
    if (EDSEM.lintOpen) edLintPopPaint(t);
    // 诊断换了：只收「诊断原话」那种悬停提示，别把用户正看着的符号签名/文档一起收掉
    if (EDSEM.hov.showing && EDSEM.hov.showing.kind === 'diag') edHoverHide();
  }
}
function edLintStatusText(t) {
  const j = t && t.jlint, r = j && j.r;
  const pending = !!(EDSEM.lintTimer && EDSEM.lintTarget === t.path);
  if (j && j.running) {
    return { text: '检…', cls: 'pill readonly',
      detail: '语义检查 · 检查中…：正在用 javac 分析当前正文（首次打开工程可能要跑一次 Maven 依赖解析）…' };
  }
  if (j && j.err) return { text: '检✗', cls: 'pill err', detail: '语义检查 · 失败：检查失败：' + j.err };
  if (!j || !r) {
    return { text: pending ? '检…' : '检—', cls: 'pill readonly',
      detail: pending ? '语义检查 · 准备中…：已经排上检查，稍等一下…' : '语义检查 · 未检查：还没检查：点这颗药丸或头部 ⚠ 按钮，按当前正文做一次全量检查。' };
  }
  if (r.skipped) return { text: '检⊘', cls: 'pill readonly', detail: '语义检查 · 跳过：' + (r.note || '这一份跳过了语义检查') };
  if (j.text !== t.text) {
    return { text: '检·待', cls: 'pill readonly',
      detail: '语义检查 · 待检查：正文改过了，旧诊断已收起；停手后自动重查（保存或点 ⚠ 立即全量）。' };
  }
  const e = r.errorCount || 0, w = r.warningCount || 0, d = r.deferredCount || 0;
  const parts = [];
  if (e) parts.push('错误 ' + e);
  if (w) parts.push('警告 ' + w);
  const head = parts.length ? parts.join(' · ') : (d > 0 ? '暂缓 ' + d + ' 条' : '正常');
  const tail = d > 0 && parts.length ? ' · 暂缓 ' + d : '';
  const detail = (parts.length ? '错误 ' + e + ' 条 · 警告 ' + w + ' 条' : '没有错误或警告')
    + (d > 0 ? '；光标所在行与下一行暂缓 ' + d + ' 条（光标挪开后会自动补查）' : '')
    + (r.otherFileErrors ? '；依赖的其它源码另有 ' + r.otherFileErrors + ' 个编译错误' : '')
    + (r.ms != null ? '；耗时 ' + r.ms + ' 毫秒' : '');
  const compact = e ? `✗${e}` : (w ? `⚠${w}` : (d > 0 ? `…${d}` : '✓'));
  return { text: '检' + compact, cls: 'pill ' + (e ? 'err' : (w || d ? 'write' : 'free')),
    detail: '语义检查 · ' + head + tail + '：' + detail };
}
function edLintPaint(t) {
  const btn = $('#edLint'), st = $('#edLintSt');
  if (!edSemOn(t)) { edLintPaintOff(); return; }
  const j = t.jlint, r = j && j.r;
  if (btn) {
    btn.hidden = false;
    btn.disabled = false;
    const bad = !!(r && !r.skipped && ((r.errorCount || 0) > 0 || (r.warningCount || 0) > 0));
    btn.classList.toggle('on', bad);
    btn.title = 'Java 语义检查（后端 javac，路线 B）：点一下按编辑器里此刻的正文全量检查并列出诊断清单；'
      + '错误/警告会画波浪线，悬停看编译器原话。'
      + (r && !r.skipped ? ` 当前：错误 ${r.errorCount || 0} / 警告 ${r.warningCount || 0}。` : '');
  }
  if (!st) return;
  st.hidden = false;
  const s = edLintStatusText(t);
  st.className = s.cls;
  st.textContent = s.text;
  const lines = [s.detail];
  if (r && !r.skipped) {
    (r.notes || []).forEach(n => lines.push('· ' + n));
    const cp = edSemClasspathText(r.classpath);
    if (cp) lines.push('· classpath：' + cp);
    lines.push('检查用的是编辑器里这一份正文（不必先保存）；点开看诊断清单，点一条跳转。');
  } else if (r && r.skipped) {
    lines.push('这一份跳过语义检查（不拖慢编辑器）。');
  }
  st.title = lines.join('\n');
  if (EDSEM.lintOpen) edLintPopPaint(t);
}
function edLintPaintOff() {
  const btn = $('#edLint'), st = $('#edLintSt');
  if (btn) { btn.hidden = true; btn.disabled = true; btn.classList.remove('on'); }
  if (st) st.hidden = true;
}
function edLintPopShow(t, anchor) {
  if (!edSemOn(t)) return;
  const pop = $('#edLintPop');
  if (!pop) return;
  const r = anchor && anchor.getBoundingClientRect ? anchor.getBoundingClientRect() : null;
  EDSEM.lintAnchor = r ? { left: r.left, top: r.top, bottom: r.bottom, right: r.right } : null;
  EDSEM.lintOpen = true;
  pop.hidden = false;
  edLintPopPaint(t);
}
function edLintPopHide() {
  EDSEM.lintOpen = false;
  const pop = $('#edLintPop');
  if (pop) pop.hidden = true;
}
function edLintPopPlace() {
  const pop = $('#edLintPop');
  if (!pop || pop.hidden) return;
  const w = pop.offsetWidth || 600, h = pop.offsetHeight || 260;
  const a = EDSEM.lintAnchor;
  let x = a ? a.left : innerWidth - w - 16;
  if (x + w > innerWidth - 10) x = innerWidth - w - 10;
  if (x < 10) x = 10;
  let y = a ? a.top - h - 8 : 96;
  if (y < 10) y = a ? a.bottom + 8 : 86;
  if (y + h > innerHeight - 10) y = Math.max(10, innerHeight - h - 10);
  pop.style.left = Math.round(x) + 'px';
  pop.style.top = Math.round(y) + 'px';
}
function edLintPopPaint(t) {
  const pop = $('#edLintPop');
  if (!pop || pop.hidden) return;
  if (!edSemOn(t)) { edLintPopHide(); return; }
  const title = $('#edLintTitle'), stat = $('#edLintStat'), list = $('#edLintList'), notesBox = $('#edLintNotes');
  const j = t.jlint, r = j && j.r;
  if (title) title.textContent = 'Java 语义检查 · ' + baseName(t.path);
  let statText = '还没检查';
  if (j && j.running) statText = '正在用 javac 分析当前正文…';
  else if (j && j.err) statText = '检查失败';
  else if (r && r.skipped) statText = '已跳过';
  else if (r) {
    statText = `错误 ${r.errorCount || 0} · 警告 ${r.warningCount || 0}`
      + ((r.deferredCount || 0) > 0 ? ` · 暂缓 ${r.deferredCount}` : '')
      + ((r.otherFileErrors || 0) > 0 ? ` · 其它文件错误 ${r.otherFileErrors}` : '')
      + (r.ms != null ? ` · ${r.ms} 毫秒` : '');
  }
  if (stat) stat.textContent = statText;
  let html = '';
  if (j && j.err) {
    html = `<div class="box err">${esc(j.err)}</div>`;
  } else if (j && j.running && !r) {
    html = '<div class="muted">正在分析当前正文（首次打开工程可能要跑一次 Maven 依赖解析，稍等几秒）…</div>';
  } else if (r && r.skipped) {
    html = `<div class="muted">${esc(r.note || '这一份跳过了语义检查')}</div>`;
  } else if (r) {
    const ds = r.diagnostics || [];
    if (ds.length) {
      html = ds.map(d => {
        const msg = String(d.message || '');
        const head = msg.split('\n')[0];
        const sev = d.severity === 'error' ? 'err' : 'warn';
        const mark = d.severity === 'error' ? '✕' : '!';
        return `<button type="button" class="edlint-row" data-l="${d.line}" data-c="${d.col}"`
          + ` title="${escA(msg + '\n点击跳到第 ' + d.line + ' 行第 ' + d.col + ' 列')}">`
          + `<span class="edlint-sev ${sev}">${mark}</span>`
          + `<span class="edlint-pos">${d.line}:${d.col}</span>`
          + `<span class="edlint-msg">${esc(head)}</span></button>`;
      }).join('');
    } else {
      html = `<div class="muted">${(r.deferredCount || 0) > 0
        ? '别的行没有报错；光标所在行与下一行暂缓了 ' + r.deferredCount + ' 条（光标挪开或点重新检查就全报）。'
        : '按这份正文分析，没有错误或警告。'}</div>`;
    }
  } else {
    html = '<div class="muted">还没检查。点右上「重新检查」，或关掉后点底栏那颗语义检查药丸。</div>';
  }
  if (list) list.innerHTML = html;
  const lines = [];
  if (r && !r.skipped) {
    (r.notes || []).forEach(n => lines.push('· ' + n));
    if (r.otherFileErrors) lines.push('· 依赖的其它源码里另有 ' + r.otherFileErrors + ' 个编译错误（不在当前文件里）');
    const cp = edSemClasspathText(r.classpath);
    if (cp) lines.push('· classpath：' + cp);
  }
  if (notesBox) {
    notesBox.hidden = !lines.length;
    notesBox.innerHTML = lines.map(n => `<div>${esc(n)}</div>`).join('');
  }
  edLintPopPlace();
}
function edSemJump(t, line, col) {
  const v = EDCM.view;
  if (!v || EDCM.tab !== t.path) return;
  const doc = v.state.doc;
  const idx = Math.min(Math.max(1, line), doc.lines);
  const ln = doc.line(idx);
  const off = Math.min(ln.to, ln.from + Math.max(0, col - 1));
  v.dispatch({ selection: { anchor: off }, effects: AHCM.EditorView.scrollIntoView(off, { y: 'center' }) });
  v.focus();
  $('#edPos').textContent = `行${idx} 列${off - ln.from + 1}`;
}

/* ---------- 诊断波浪线：按 CM6 坐标绘制绝对定位的 DOM 短线，滚动时下一帧重算 ---------- */
function edLintValidResult(t) {
  const j = t && t.jlint, r = j && j.r;
  if (!r || r.skipped || !Array.isArray(r.diagnostics)) return null;
  if (j.text !== t.text) return null;   // 正文变过：偏移不可信，等下一次检查结果
  return r;
}
function edDiagClear() {
  const el = $('#edDiag');
  if (el && el.firstChild) el.innerHTML = '';
}
function edSemScheduleDiag() {
  if (EDSEM.diagRaf) return;
  EDSEM.diagRaf = requestAnimationFrame(() => { EDSEM.diagRaf = 0; edDiagDraw(); });
}
function edDiagDraw() {
  const host = $('#edDiag');
  if (!host) return;
  const t = edCur(), v = EDCM.view;
  if (!edSemOn(t) || !v) { edDiagClear(); return; }
  const r = edLintValidResult(t);
  if (!r) { edDiagClear(); return; }
  const doc = v.state.doc;
  const wrap = $('#edWrap');
  const wr = wrap.getBoundingClientRect();
  const ox = wr.left + wrap.clientLeft, oy = wr.top + wrap.clientTop;
  const viewTop = -12, viewBottom = wr.height + 12;
  const frag = document.createDocumentFragment();
  let count = 0;
  for (const d of r.diagnostics) {
    if (count >= 500) break;
    let from = Math.max(0, Math.min(doc.length, Number(d.from) || 0));
    let to = Math.max(0, Math.min(doc.length, Number(d.to) || 0));
    if (to < from) to = from;
    if (to === from) { if (from < doc.length) to = from + 1; else continue; }
    const sev = d.severity === 'error' ? 'err' : 'warn';
    const startLine = doc.lineAt(from);
    const endLine = doc.lineAt(to);
    let ln = startLine;
    let guard = 0;
    while (guard++ < 80) {
      const a = Math.max(from, ln.from), b = Math.min(to, ln.to);
      if (b >= a) {
        const c0 = v.coordsAtPos(a), c1 = v.coordsAtPos(b);
        if (c0 && c1) {
          const top = c0.bottom - oy - 3;
          if (top >= viewTop && top <= viewBottom) {
            const sameRow = Math.abs(c1.top - c0.top) < 2 && c1.left >= c0.left;
            const width = Math.max(5, sameRow ? c1.left - c0.left : Math.max(4, c0.right - c0.left));
            const span = document.createElement('span');
            span.className = sev;
            span.style.left = Math.round(c0.left - ox) + 'px';
            span.style.top = Math.round(top) + 'px';
            span.style.width = Math.round(width) + 'px';
            frag.appendChild(span);
            count++;
          }
        }
      }
      if (ln.number >= endLine.number) break;
      const next = doc.line(ln.number + 1);
      if (next.from > to) break;
      ln = next;
    }
  }
  host.innerHTML = '';
  if (count) host.appendChild(frag);
}
function edDiagAt(t, pos) {
  const r = edLintValidResult(t);
  if (!r) return null;
  let hit = null;
  for (const d of r.diagnostics) {
    const from = Number(d.from) || 0, to = Number(d.to) || 0;
    if (pos >= from && pos <= to) {
      if (!hit || (to - from) < ((Number(hit.to) || 0) - (Number(hit.from) || 0))) hit = d;
    }
  }
  return hit;
}

/* ---------- 对象.成员补全 ---------- */
const EDCMP_KIND_TXT = { method: 'M', field: 'F', class: 'C', interface: 'I', enum: 'E', record: 'R', annotation: 'A' };
function edCmpHide() {
  EDSEM.cmpSeq++;
  const c = EDSEM.cmp;
  c.open = false; c.visible = false; c.noteOnly = false; c.loading = false; c.loadingHead = -1;
  c.items = []; c.view = []; c.total = 0; c.sel = 0; c.dot = -1; c.from = -1; c.head = -1;
  c.prefix = ''; c.receiver = ''; c.receiverType = ''; c.note = '';
  const el = $('#edCmp');
  if (el) { el.hidden = true; el.innerHTML = ''; }
}
/** 光标所在位置的「对象.前缀」上下文；不在点号后回 null。 */
function edCmpContext(v) {
  if (!v) return null;
  const doc = v.state.doc, sel = v.state.selection.main;
  if (!sel.empty) return null;
  const head = sel.head;
  const ln = doc.lineAt(head);
  let ps = head;
  while (ps > ln.from) {
    const ch = doc.sliceString(ps - 1, ps);
    if (!edIsIdentChar(ch)) break;
    ps--;
  }
  const dot = ps - 1;
  if (dot < ln.from || doc.sliceString(dot, dot + 1) !== '.') return null;
  if (dot > ln.from && doc.sliceString(dot - 1, dot) === '.') return null;
  return { head, doc, line: ln, ps, dot, prefix: doc.sliceString(ps, head) };
}
function edCmpPlaceAt(offset) {
  const v = EDCM.view, el = $('#edCmp');
  if (!v || !el || el.hidden) return;
  let rect = null;
  try { rect = v.coordsAtPos(Math.max(0, Math.min(v.state.doc.length, offset))); } catch (e) { rect = null; }
  if (!rect) { el.style.left = '20px'; el.style.top = '100px'; return; }
  const w = el.offsetWidth || 260, h = el.offsetHeight || 180;
  let x = rect.left;
  if (x + w > innerWidth - 8) x = innerWidth - w - 8;
  if (x < 8) x = 8;
  let y = rect.bottom + 2;
  if (y + h > innerHeight - 8) y = rect.top - h - 2;
  if (y < 8) y = 8;
  el.style.left = Math.round(x) + 'px';
  el.style.top = Math.round(y) + 'px';
}
function edCmpShowNote(t, msg, offset) {
  edCmpHide();
  const c = EDSEM.cmp, el = $('#edCmp');
  if (!el) return;
  c.open = true; c.noteOnly = true; c.visible = true; c.note = String(msg || ''); c.dot = Math.max(0, offset || 0);
  el.innerHTML = `<div class="edcmp-note">${esc(c.note)}</div>`;
  el.hidden = false;
  edCmpPlaceAt(c.dot);
}
function edCmpRequest(t, opts) {
  opts = opts || {};
  if (!edSemOn(t) || !edJavaPath(t.path)) return;
  const v = EDCM.view;
  const ctx = edCmpContext(v);
  if (!ctx) {
    if (opts.manual) edCmpShowNote(t, '光标不在「对象.」后面：先在变量/对象后敲一个点，或把光标放在点号后的标识符里再按 Ctrl+空格。',
      v ? v.state.selection.main.head : 0);
    return;
  }
  if (edJavaLexState(t.text, ctx.dot) !== 'normal') {
    if (opts.manual) edCmpShowNote(t, '这里在注释或字符串里，没有成员可补全。', ctx.head);
    return;
  }
  let ws = ctx.dot;
  while (ws > 0 && edIsIdentChar(t.text.charAt(ws - 1))) ws--;
  const recvTok = t.text.slice(ws, ctx.dot);
  if (/^[0-9][0-9_]*$/.test(recvTok)) {
    if (opts.manual) edCmpShowNote(t, '这是数字字面量里的点，不是成员访问。', ctx.head);
    return;
  }
  edCmpHide();   // 清掉旧列表并作废上一个在途请求
  const c = EDSEM.cmp;
  const my = EDSEM.cmpSeq;
  const snapPrefix = t.text.slice(0, ctx.dot + 1);
  c.loading = true; c.loadingHead = ctx.head; c.manual = !!opts.manual;
  jpost('/api/java/complete', { path: t.path, text: t.text, offset: ctx.dot + 1 }, { timeoutMs: 90000 })
    .then(r => {
      if (my !== EDSEM.cmpSeq) return;
      c.loading = false; c.loadingHead = -1;
      if (!ED.tabs.includes(t) || edCur() !== t || !edSemOn(t)) return;
      if (t.text.slice(0, ctx.dot + 1) !== snapPrefix) return;
      const cur = edCmpContext(EDCM.view);
      if (!cur || cur.dot !== ctx.dot) return;
      if (!r || r.error) {
        if (opts.manual) edCmpShowNote(t, (r && r.error) || '补全没回话', ctx.dot + 1);
        return;
      }
      if (!r.items || !r.items.length) {
        if (opts.manual) edCmpShowNote(t, r.note || '这里没有列出可补全的成员（接收者类型可能没解析出来）。', ctx.dot + 1);
        return;
      }
      c.open = true; c.visible = false; c.noteOnly = false;
      c.items = r.items;
      c.total = r.total || r.items.length;
      c.dot = ctx.dot; c.from = ctx.dot + 1;
      c.receiver = r.receiver || ''; c.receiverType = r.receiverType || '';
      c.note = r.note || ''; c.sel = 0;
      edCmpUpdate(t, true);
    }).catch(e => {
      if (my !== EDSEM.cmpSeq) return;
      c.loading = false; c.loadingHead = -1;
      if (opts.manual && ED.tabs.includes(t) && edCur() === t)
        edCmpShowNote(t, '补全请求失败：' + ((e && e.message) || e), ctx.dot + 1);
    });
}
function edCmpOnDoc(t, prev, st) {
  const c = EDSEM.cmp;
  if (c.loading) c.loadingHead = st.selection.main.head;
  if (c.open) {
    if (c.noteOnly) {
      edCmpHide();
    } else {
      const ctx = edCmpContext(EDCM.view);
      if (!ctx || ctx.dot !== c.dot) edCmpHide();
      else edCmpUpdate(t, false);
    }
  }
  if (!edSemOn(t)) return;
  const head = st.selection.main.head;
  const text = t.text;
  if (text.length !== prev.length + 1 || head <= 0) return;
  if (text.charAt(head - 1) !== '.') return;
  if (text.slice(0, head - 1) !== prev.slice(0, head - 1)) return;
  if (text.slice(head) !== prev.slice(head - 1)) return;
  if (head >= 2 && text.charAt(head - 2) === '.') return;
  const before = text.charAt(head - 2);
  if (!before || !(edIsIdentChar(before) || before === ')' || before === ']' || before === '"' || before === "'")) return;
  let ws = head - 1;
  while (ws > 0 && edIsIdentChar(text.charAt(ws - 1))) ws--;
  const tok = text.slice(ws, head - 1);
  if (/^[0-9][0-9_]*$/.test(tok)) return;   // 数字字面量里的点
  if (edJavaLexState(text, head - 1) !== 'normal') return;
  edCmpRequest(t, { manual: false });
}
function edCmpUpdate(t, fromResp) {
  const c = EDSEM.cmp, el = $('#edCmp');
  if (!c.open) return;
  if (c.noteOnly) { edCmpPlaceAt(c.dot); return; }
  const v = EDCM.view;
  if (!v || EDCM.tab !== t.path) { edCmpHide(); return; }
  const sel = v.state.selection.main;
  if (!sel.empty) { edCmpHide(); return; }
  const head = sel.head;
  if (head < c.dot + 1) { edCmpHide(); return; }
  const doc = v.state.doc;
  let ln;
  try { ln = doc.lineAt(head); } catch (e) { edCmpHide(); return; }
  if (c.dot < ln.from || c.dot >= doc.length) { edCmpHide(); return; }
  if (doc.sliceString(c.dot, c.dot + 1) !== '.') { edCmpHide(); return; }
  const between = doc.sliceString(c.dot + 1, head);
  if (between && !Array.from(between).every(ch => edIsIdentChar(ch))) { edCmpHide(); return; }
  c.prefix = between; c.head = head; c.from = c.dot + 1;
  const p = between.toLowerCase();
  c.view = between
    ? c.items.filter(it => String(it.label || '').toLowerCase().startsWith(p))
    : c.items.slice();
  if (fromResp) c.sel = 0;
  if (c.sel >= c.view.length) c.sel = 0;
  if (!c.view.length) {
    c.visible = false;
    if (el) { el.hidden = true; el.innerHTML = ''; }
    return;
  }
  edCmpRender(t);
}
function edCmpRender(t) {
  const c = EDSEM.cmp, el = $('#edCmp');
  if (!el || !c.open) return;
  const p = c.prefix || '';
  const pLen = p.length;
  const pLow = p.toLowerCase();
  const limit = 120;
  const rows = [];
  const view = c.view;
  const n = Math.min(view.length, limit);
  for (let i = 0; i < n; i++) {
    const it = view[i];
    const kind = String(it.kind || '');
    const label = String(it.label || '');
    const detail = String(it.detail || '');
    const kindTxt = EDCMP_KIND_TXT[kind] || '·';
    const labHtml = pLen && label.toLowerCase().startsWith(pLow)
      ? `<b>${esc(label.slice(0, pLen))}</b>${esc(label.slice(pLen))}`
      : esc(label);
    rows.push(`<div class="edcmp-item${i === c.sel ? ' on' : ''}" data-i="${i}" role="option"`
      + ` title="${escA(label + ' ' + detail)}">`
      + `<span class="edcmp-kind k-${escA(kind)}">${kindTxt}</span>`
      + `<span class="edcmp-label">${labHtml}</span>`
      + `<span class="edcmp-detail">${esc(detail)}</span></div>`);
  }
  if (view.length > limit) rows.push(`<div class="edcmp-foot">还有 ${view.length - limit} 项，继续输入可缩小范围</div>`);
  el.innerHTML = `<div class="edcmp-hd"><b>${esc(c.receiver || '成员')}</b>`
    + `<span>${view.length} / ${c.total || view.length} 项</span></div>` + rows.join('');
  el.hidden = false;
  c.visible = true;
  edCmpPlaceAt(c.head);
  const on = el.querySelector('.edcmp-item.on');
  if (on) {
    const er = el.getBoundingClientRect(), or = on.getBoundingClientRect();
    if (or.top < er.top + 24) el.scrollTop -= (er.top + 24 - or.top);
    else if (or.bottom > er.bottom - 4) el.scrollTop += (or.bottom - er.bottom + 4);
  }
}
function edCmpMove(t, delta) {
  const c = EDSEM.cmp;
  if (!c.open || c.noteOnly || !c.visible || !c.view.length) return;
  c.sel = (c.sel + delta + c.view.length) % c.view.length;
  edCmpRender(t);
}
function edCmpAccept(t) {
  const c = EDSEM.cmp;
  if (!c.open || c.noteOnly || !c.visible || !c.view.length) return false;
  const it = c.view[c.sel];
  const v = EDCM.view;
  if (!v || EDCM.tab !== t.path) { edCmpHide(); return false; }
  const doc = v.state.doc, head = v.state.selection.main.head;
  if (head < c.dot + 1) { edCmpHide(); return false; }
  const from = c.dot + 1;
  let to = head;
  while (to < doc.length) {
    const ch = doc.sliceString(to, to + 1);
    if (!edIsIdentChar(ch)) break;
    to++;
  }
  const label = String(it.label || '');
  let insert = label;
  let caret = from + insert.length;
  if (it.kind === 'method') {
    const next = to < doc.length ? doc.sliceString(to, to + 1) : '';
    if (next !== '(') {
      insert += '()';
      caret = from + label.length + 1;   // 光标停在括号中间
    }
  }
  edCmpHide();
  v.dispatch({ changes: { from, to, insert }, selection: { anchor: caret } });
  v.focus();
  return true;
}

/* ---------- 悬停提示：诊断原话优先，其次语义签名/文档 ---------- */
function edHoverHide() {
  EDSEM.hov.seq++;
  clearTimeout(EDSEM.hov.timer);
  EDSEM.hov.timer = 0;
  EDSEM.hov.pendingKey = '';
  EDSEM.hov.showing = null;
  const el = $('#edHover');
  if (el) el.hidden = true;
}
function edHoverPlace(el, x, y) {
  if (!el || el.hidden) return;
  const w = el.offsetWidth || 320, h = el.offsetHeight || 80;
  let lx = x + 14, ly = y + 16;
  if (lx + w > innerWidth - 8) lx = Math.max(8, x - w - 14);
  if (ly + h > innerHeight - 8) ly = Math.max(8, y - h - 14);
  if (lx < 8) lx = 8;
  if (ly < 8) ly = 8;
  el.style.left = Math.round(lx) + 'px';
  el.style.top = Math.round(ly) + 'px';
}
function edHoverShowDiag(t, d, x, y) {
  const el = $('#edHover');
  if (!el) return;
  const sev = d.severity === 'error' ? 'err' : 'warn';
  const label = d.severity === 'error' ? '错误' : '警告';
  const key = t.path + '|diag|' + d.from + '|' + d.to + '|' + d.message;
  if (EDSEM.hov.showing && EDSEM.hov.showing.key === key) {
    edHoverPlace(el, x, y);
    return;
  }
  el.className = 'edhover';
  el.innerHTML = `<div class="edhv-hd"><span class="edhv-kind ${sev}">${label}</span>`
    + `<span class="edhv-pos">第 ${d.line} 行 · 第 ${d.col} 列</span></div>`
    + `<pre class="edhv-msg">${esc(String(d.message || ''))}</pre>`;
  el.hidden = false;
  EDSEM.hov.showing = { kind: 'diag', key: key };
  edHoverPlace(el, x, y);
}
function edHoverShowSem(t, r, x, y, offset) {
  const el = $('#edHover');
  if (!el) return;
  el.className = 'edhover';
  const head = `<div class="edhv-hd"><span class="edhv-kind">${esc(r.kind || '符号')}</span>`
    + `<span class="edhv-sig">${esc(r.signature || r.label || '')}</span></div>`;
  const owner = r.owner ? `<div class="edhv-owner">${esc(r.owner)}</div>` : '';
  const doc = r.doc ? `<div class="edhv-doc">${esc(r.doc)}</div>` : '';
  const note = r.classpathNote ? `<div class="edhv-note">classpath：${esc(r.classpathNote)}</div>` : '';
  el.innerHTML = head + owner + doc + note;
  el.hidden = false;
  EDSEM.hov.showing = { kind: 'sem', key: t.path + '|' + (t.rev || 0) + '|' + offset, tab: t.path, rev: t.rev || 0, offset };
  edHoverPlace(el, x, y);
}
function edHoverRun(t, off, x, y) {
  const rev = t.rev || 0;
  const key = t.path + '|' + rev + '|' + off;
  if (!edSemOn(t) || edJavaLexState(t.text, off) !== 'normal') {
    if (EDSEM.hov.pendingKey === key) EDSEM.hov.pendingKey = '';
    return;
  }
  const my = EDSEM.hov.seq;
  if (!t.hovCache || t.hovCache.rev !== rev) t.hovCache = { rev: rev, map: new Map() };
  if (t.hovCache.map.has(off)) {
    EDSEM.hov.pendingKey = '';
    edHoverShowSem(t, t.hovCache.map.get(off), x, y, off);
    return;
  }
  jpost('/api/java/hover', { path: t.path, text: t.text, offset: off }, { timeoutMs: 90000 })
    .then(r => {
      if (my !== EDSEM.hov.seq) return;
      if (!ED.tabs.includes(t) || edCur() !== t || !edSemOn(t)) return;
      if ((t.rev || 0) !== rev) return;
      if (!r || r.error || !r.found) {
        if (EDSEM.hov.pendingKey === key) EDSEM.hov.pendingKey = '';
        return;
      }
      if (t.hovCache && t.hovCache.rev === rev) {
        if (t.hovCache.map.size > 60) t.hovCache.map.clear();
        t.hovCache.map.set(off, r);
      }
      if (!EDSEM.hov.pendingKey || EDSEM.hov.pendingKey === key) {
        EDSEM.hov.pendingKey = '';
        edHoverShowSem(t, r, EDSEM.hov.x || x, EDSEM.hov.y || y, off);
      }
    }).catch(() => {
      if (EDSEM.hov.pendingKey === key) EDSEM.hov.pendingKey = '';
    });
}
function edHoverMove(e) {
  const t = edCur(), v = EDCM.view;
  if (!edSemOn(t) || !v) { edHoverHide(); return; }
  if (EDSEM.cmp.open && EDSEM.cmp.visible) { edHoverHide(); return; }
  const pos = v.posAtCoords({ x: e.clientX, y: e.clientY });
  if (pos == null || pos < 0) { edHoverHide(); return; }
  const dg = edDiagAt(t, pos);
  if (dg) {
    clearTimeout(EDSEM.hov.timer);
    EDSEM.hov.timer = 0;
    EDSEM.hov.seq++;
    EDSEM.hov.pendingKey = '';
    EDSEM.hov.x = e.clientX; EDSEM.hov.y = e.clientY;
    edHoverShowDiag(t, dg, e.clientX, e.clientY);
    return;
  }
  const doc = v.state.doc;
  const at = (i) => i >= 0 && i < doc.length ? doc.sliceString(i, i + 1) : '';
  let off = pos;
  if (!edIsIdentChar(at(off)) && edIsIdentChar(at(off - 1))) off--;
  if (!edIsIdentChar(at(off))) { edHoverHide(); return; }
  const key = t.path + '|' + (t.rev || 0) + '|' + off;
  EDSEM.hov.x = e.clientX; EDSEM.hov.y = e.clientY;
  const show = EDSEM.hov.showing;
  if (show && show.key === key) return;
  if (show) edHoverHide();
  if (EDSEM.hov.pendingKey === key) return;   // 同一个词的请求还在路上 / 定时器还没到，不重复发
  EDSEM.hov.seq++;
  clearTimeout(EDSEM.hov.timer);
  EDSEM.hov.pendingKey = key;
  EDSEM.hov.timer = setTimeout(() => {
    EDSEM.hov.timer = 0;
    const cur = edCur();
    if (!cur || cur.path !== t.path) return;
    edHoverRun(cur, off, EDSEM.hov.x, EDSEM.hov.y);
  }, 330);
}

/* ---------- 与编辑器生命周期挂钩（由 edCmShow/edCmDestroy/edCmDoc/edCmCursor 调用） ---------- */
function edSemInvalidate(t) {
  if (!t) return;
  t.jlint = null;
  t.jlintSeq = (t.jlintSeq || 0) + 1;
  t.rev = (t.rev || 0) + 1;
  t.hovCache = null;
}
function edSemOnShow(t, switched) {
  const pathChanged = EDSEM.tab !== t.path;
  if (pathChanged) {
    EDSEM.tab = t.path;
    edCmpHide();
    edHoverHide();
    edLintPopHide();
    edLintCancelPending();
  } else if (switched) {
    edCmpHide();
    edHoverHide();
  }
  if (t.jlint && t.jlint.text && t.jlint.text !== t.text) {
    t.jlint = null;
    t.jlintSeq = (t.jlintSeq || 0) + 1;
  }
  if (!edSemOn(t)) { edLintPaintOff(); edDiagClear(); return; }
  edLintPaint(t);
  edSemScheduleDiag();
  if (!t.jlint) {
    edLintSoon(t, 140, true);   // 首次打开/重载：全量暖一次，打开就能看到整份文件的真实诊断
  } else if (t.jlint.r && !t.jlint.r.skipped && (t.jlint.r.deferredCount || 0) > 0) {
    // 切回这一页时把上次自动检查暂缓的那几条按全量补出来
    edLintSoon(t, 260, true);
  }
}
function edSemOnHide() {
  edLintCancelPending();
  edCmpHide();
  edHoverHide();
  edLintPopHide();
  edDiagClear();
  edLintPaintOff();
  EDSEM.tab = '';
}
function edSemPaint(t) {
  if (!edSemOn(t)) {
    if (EDSEM.tab && (!t || EDSEM.tab !== t.path)) {
      EDSEM.tab = '';
      edLintCancelPending();
    }
    edCmpHide();
    edHoverHide();
    edLintPopHide();
    edDiagClear();
    edLintPaintOff();
    return;
  }
  edLintPaint(t);
  edSemScheduleDiag();
}
function edSemOnState(t) {
  if (t && t.jlint && t.jlint.r && t.jlint.text === t.text) edSemScheduleDiag();
}
function edSemOnDoc(t, prev, st) {
  if (!edSemOn(t)) { edHoverHide(); return; }
  edHoverHide();
  edCmpOnDoc(t, prev, st);
  if (t.jlint && t.jlint.r && t.jlint.text !== t.text) edDiagClear();
  edLintSoon(t, 700, false);
}
function edSemOnCursor(t, st) {
  if (!edSemOn(t)) { edHoverHide(); return; }
  const c = EDSEM.cmp;
  if (c.loading && st.selection.main.head !== c.loadingHead) {
    // 光标在请求途中被挪走了（不是连续打字）：作废这次补全
    EDSEM.cmpSeq++;
    c.loading = false; c.loadingHead = -1;
  }
  if (c.open && !c.loading) {
    if (c.noteOnly) {
      edCmpHide();
    } else if (!c.visible) {
      if (st.selection.main.head !== c.head) edCmpHide();
    } else if (st.selection.main.head !== c.head) {
      edCmpHide();
    }
  }
  edHoverHide();
  const j = t.jlint;
  if (j && j.r && !j.r.skipped && j.text === t.text && (j.r.deferredCount || 0) > 0) {
    // 光标挪开：上次自动检查暂缓的当前行/下一行按全量补出来（别让用户点着错行却看不到它）
    const line = st.doc.lineAt(st.selection.main.head).number;
    if (line !== j.caretLine) edLintSoon(t, 340, true);
  }
}
function edSemOnSave(t) {
  if (!t || !edJavaPath(t.path)) return;
  if (edCur() === t && edSemOn(t)) edLintSoon(t, 60, true);
}
function edSemOnModalHide() {
  edCmpHide();
  edHoverHide();
  edLintPopHide();
}

/* ---------- 语义层的 DOM 事件绑定（只绑一次；不存在也不报错） ---------- */
(function edSemBind() {
  const wrap = $('#edWrap');
  if (wrap) {
    const onText = (el) => !!el && (el.id === 'edText' || (el.closest && !!el.closest('.cm-content')));
    wrap.addEventListener('mousemove', (e) => {
      if (e.ctrlKey || e.metaKey) { edHoverHide(); return; }   // 让位给 Ctrl+悬停找定义
      if (!onText(e.target)) { edHoverHide(); return; }
      edHoverMove(e);
    });
    wrap.addEventListener('mouseleave', () => edHoverHide());
    wrap.addEventListener('scroll', () => {
      edHoverHide();
      edSemScheduleDiag();
      const c = EDSEM.cmp;
      if (c.open && c.visible) edCmpPlaceAt(c.head >= 0 ? c.head : c.dot);
    }, true);
    wrap.addEventListener('wheel', () => {
      edHoverHide();
      if (EDSEM.cmp.open) edCmpHide();
    }, { passive: true });
  }
  addEventListener('resize', () => {
    edSemScheduleDiag();
    if (EDSEM.lintOpen) edLintPopPlace();
  });
  addEventListener('blur', () => edHoverHide());

  const lintBtn = $('#edLint'), lintSt = $('#edLintSt'), lintList = $('#edLintList');
  if (lintBtn) lintBtn.onclick = () => {
    const t = edCur();
    if (!t || !edSemOn(t)) return;
    edLintPopShow(t, lintBtn);
    edLintRun(t, { full: true, force: true });
  };
  if (lintSt) lintSt.onclick = () => {
    const t = edCur();
    if (!t || !edSemOn(t)) return;
    if (EDSEM.lintOpen) { edLintPopHide(); return; }
    edLintPopShow(t, lintSt);
    if (!t.jlint || t.jlint.err) edLintRun(t, { full: true, force: true });
  };
  if ($('#edLintRe')) $('#edLintRe').onclick = () => {
    const t = edCur();
    if (t && edSemOn(t)) edLintRun(t, { full: true, force: true });
  };
  if ($('#edLintClose')) $('#edLintClose').onclick = edLintPopHide;
  if (lintList) lintList.addEventListener('click', (e) => {
    const row = e.target.closest && e.target.closest('.edlint-row');
    if (!row) return;
    const t = edCur();
    if (!t || !edSemOn(t)) return;
    const line = Number(row.dataset.l) || 1, col = Number(row.dataset.c) || 1;
    edLintPopHide();
    edSemJump(t, line, col);
  });

  const cmpEl = $('#edCmp');
  if (cmpEl) {
    cmpEl.addEventListener('mousedown', (e) => {
      if (e.target.closest && e.target.closest('.edcmp-item')) e.preventDefault();  // 保住编辑器焦点
    });
    cmpEl.addEventListener('click', (e) => {
      const row = e.target.closest && e.target.closest('.edcmp-item');
      if (!row) return;
      const c = EDSEM.cmp;
      const i = Number(row.dataset.i);
      if (!c.open || c.noteOnly || !Number.isInteger(i) || i < 0 || i >= c.view.length) return;
      c.sel = i;
      const t = edCur();
      if (t) edCmpAccept(t);
    });
    cmpEl.addEventListener('mousemove', (e) => {
      const row = e.target.closest && e.target.closest('.edcmp-item');
      if (!row) return;
      const c = EDSEM.cmp;
      const i = Number(row.dataset.i);
      if (!c.open || c.noteOnly || !Number.isInteger(i) || i === c.sel) return;
      if (i >= 0 && i < c.view.length && i < 120) {
        c.sel = i;
        cmpEl.querySelectorAll('.edcmp-item.on').forEach(x => x.classList.remove('on'));
        row.classList.add('on');
      }
    });
  }

  document.addEventListener('mousedown', (e) => {
    const c = EDSEM.cmp;
    if (!c.open) return;
    const tg = e.target;
    if (tg && tg.closest && (tg.closest('#edCmp') || tg.closest('#edLintPop'))) return;
    edCmpHide();
  }, true);

  document.addEventListener('keydown', (e) => {
    const c = EDSEM.cmp;
    if (c.open) {
      if (e.key === 'Escape') {
        e.preventDefault(); e.stopPropagation();
        edCmpHide();
        return;
      }
      const inEd = !!(e.target && e.target.closest && e.target.closest('#edCm'));
      if (inEd && !c.noteOnly && c.visible && c.view.length) {
        if (e.key === 'ArrowDown') { e.preventDefault(); e.stopPropagation(); edCmpMove(edCur(), 1); return; }
        if (e.key === 'ArrowUp') { e.preventDefault(); e.stopPropagation(); edCmpMove(edCur(), -1); return; }
        if (e.key === 'Enter' || e.key === 'Tab') {
          e.preventDefault(); e.stopPropagation();
          const t = edCur();
          if (t) edCmpAccept(t);
          return;
        }
      } else if (inEd && e.key === 'Enter' && !c.noteOnly && !c.visible) {
        edCmpHide();   // 没有匹配项时把残留状态清掉，让回车照常换行
      }
    }
    if ((e.ctrlKey || e.metaKey) && !e.altKey && !e.shiftKey && (e.code === 'Space' || e.key === ' ')) {
      const tg = e.target;
      if (!tg || !tg.closest || !tg.closest('#edCm')) return;
      const t = edCur();
      if (!t || !edSemOn(t)) return;
      e.preventDefault(); e.stopPropagation();
      edCmpRequest(t, { manual: true });
      return;
    }
    if (e.key === 'Escape' && EDSEM.lintOpen) {
      e.preventDefault(); e.stopPropagation();
      edLintPopHide();
    }
  }, true);
})();

function edCmDestroy() {
  edScrollRestoreCancel();
  edChgStop();
  edSemOnHide();
  if (EDCM.view) { try { EDCM.view.destroy(); } catch (e) { /* 已经卸掉 */ } }
  EDCM.view = null; EDCM.tab = ''; EDCM.lang = '';
  const host = $('#edCm');
  if (host) host.innerHTML = '';
}

/** 切内核：先按旧内核记下位置，再换、再按新内核放回。正文始终在 t.text 上，不经过这里转手。 */
async function edEngineSet(eng) {
  const want = eng === 'ta' ? 'ta' : 'cm';
  if (want === 'cm' && !(await cmEnsure())) { edEnginePaint(); return; }
  const t = edCur();
  edStashView();
  try { localStorage.setItem(ED_ENGINE_KEY, want); } catch (e) { /* 隐私模式：本次会话内有效 */ }
  ED.tabs.forEach(x => { x.cmState = null; x.cmLang = ''; });
  edCmDestroy();
  if (t) t.restore = true;
  edPaint();
  edSetSt(want === 'cm' ? '已切到 CodeMirror 6' : '已切回旧文本框', '');
}

/** 把某一页挂到 CM 上。切页走 setState（每页各有自己的撤销历史），同一页重画不重建、不碰滚动。
 *  返回 false 表示这一档用不了（脚本没就绪 / 挂载点不在），调用方退回旧文本框。 */
function edCmShow(t) {
  const host = $('#edCm');
  if (!host || !window.AHCM) return false;
  host.hidden = false;
  const ta = $('#edText'), gut = $('#edGut');
  if (ta) ta.hidden = true;
  if (gut) gut.hidden = true;
  if (!t.cmState) {
    const r = AHCM.createState({ doc: t.text, path: t.path, readOnly: !(t.meta && t.meta.editable),
      wrap: edOptGet('wrap'), ws: edOptGet('ws') });
    t.cmState = r.state;
    t.cmLang = r.lang;
  }
  let switched = false;
  if (!EDCM.view) {
    EDCM.view = AHCM.createView({ parent: host, state: t.cmState,
      onDoc: edCmDoc, onCursor: edCmCursor, onState: edCmState, onLens: edLensClick });
    EDCM.tab = t.path;
    switched = true;
  } else if (EDCM.tab !== t.path || EDCM.view.state !== t.cmState) {
    EDCM.view.setState(t.cmState);
    EDCM.tab = t.path;
    switched = true;
  }
  EDCM.lang = t.cmLang || '';
  edSemOnShow(t, switched);   // Java 语义层：切页收起浮层、按这页缓存的 lint 结果重画，首次打开暖一次全量检查
  edFoldSync();          // 视图是这一句之后才真正存在的：折叠与两枚显示开关的可用态要在这里补一次
  edChgWatch();          // 底色按当前页补一次（切页 setState 后行元素是新的）
  edChgFoot(t);
  edChgLoad(t);          // 问一次未提交改动（60 秒新鲜度＋后端 30 秒缓存，反复开关不重问）
  if (switched) {
    const v = EDCM.view, top = Number(t.scrollTop) || 0, left = Number(t.scrollLeft) || 0;
    v.scrollDOM.scrollTop = top;
    v.scrollDOM.scrollLeft = left;
    // 刚 setState 时行高还没量完：下一帧再放一次，这一页才真的停在原处。
    // 这一页要是带着跳行进来的，滚动位置由 edJumpLine 说了算，这里不许排队（见 edScrollRestoreSoon）。
    if ((top || left) && !t.jump) edScrollRestoreSoon(v, top, left, t.path);
  }
  return true;
}

function edCmHide() {
  edSemOnHide();
  const host = $('#edCm');
  if (host) host.hidden = true;
  const ta = $('#edText'), gut = $('#edGut');
  if (ta) ta.hidden = false;
  if (gut) gut.hidden = false;
}

function edCmState(st) {
  const t = edCur();
  if (!t || EDCM.tab !== t.path) return;
  // 折叠、换行、空格这些都不算 docChanged，但一样会生出新的 State：这一页必须跟着换到最新那一份，
  // 否则切走再切回来会拿旧 State 把刚折好的方法与刚选的显示档整个顶掉。
  t.cmState = st;
  edSemOnState(t);
}

function edCmDoc(st) {
  const t = edCur();
  if (!t || EDCM.tab !== t.path) return;
  const prev = t.text;
  // 每一次事务都会生出新的 State：这一页记着的必须是「最新那一份」，
  // 否则下一次重画会拿旧 State 把用户刚敲的字整段盖回去（撤销历史也会一起退回）。
  t.cmState = st;
  t.text = st.doc.toString();
  t.rev = (t.rev || 0) + 1;
  fileCtx.text = t.text;
  edDirtySoon();
  edChgMarkStale();   // 正文一动，未提交改动的行号就可能挪位：底色压暗，保存后重问校准
  edSemOnDoc(t, prev, st);   // Java 语义层：点号触发补全 / 旧诊断失效 / 防抖自动重查
}

function edCmCursor(st) {
  const t = edCur();
  if (!t || EDCM.tab !== t.path) return;
  t.cmState = st;
  const head = st.selection.main.head, ln = st.doc.lineAt(head);
  $('#edPos').textContent = `行${ln.number} 列${head - ln.from + 1}`;
  edSemOnCursor(t, st);   // 游标挪开时补查暂缓诊断 / 收起补全与悬停浮层
}

/* ---------- 未提交改动底色（第七十五批，用户点单） ----------
   已纳入 git/svn 管理、盘上有未提交改动的文件，在编辑器里给改动行刷底色：
   绿＝新增行、黄＝修改行、红杠＝删除边界（被删的内容落在这一行的上方）。
   数据来自 /api/fs/diff-lines（比的是磁盘 vs 已提交版本，后端带 30 秒缓存），
   开页问一次、保存后再问一次（60 秒新鲜度，反复开关同一页不重问）。
   页内编辑不落盘、行号会跟着正文挪——所以正文一动就把底色压暗表示「可能过时」，
   保存落盘后强制重问恢复。CM6 每个文档行恒有一个 .cm-line 元素，底色直接刷在该元素上；
   虚拟滚动重建元素由 MutationObserver 下一帧补回。旧文本框内核没有逐行元素，这一档只在 CM6 下生效。 */
const EDCHG = { obs: null, raf: 0, TTL: 60000 };
async function edChgLoad(t, force) {
  if (!t || !edCMOn()) return;
  if (t.chgLoading) return;
  if (t.chg && !force && Date.now() - (t.chgAt || 0) < EDCHG.TTL) return;
  t.chgLoading = true;
  let r = null;
  try { r = await jget('/api/fs/diff-lines?path=' + encodeURIComponent(t.path)); } catch (e) { r = null; }
  t.chgLoading = false;
  if (!r || r.error || !r.inRepo || r.untracked || r.binary) t.chg = { ranges: [] };
  else t.chg = { ranges: r.ranges || [], kind: r.kind || 'git' };
  t.chgAt = Date.now();
  t.chgStale = false;   // 刚按盘上这一份重问过，行号与正文对得上
  if (EDCM.view && edCur() === t && EDCM.tab === t.path) { edChgApply(); edChgFoot(t); }
  // 标尺与底色同源：这一批行号刚校准过，刻度跟着重摆（顺带把「本页未保存」那套也重算，保存后就该空）
  if (edCur() === t) { edRailCalc(); edRailPaint(); }
}
/** 把这一页的行号段刷到 .cm-line 元素上。行号用坐标反查，不按 DOM 序号猜——
 *  CM6 是虚拟滚动，DOM 里第一个行元素是视口顶那一行不是第 1 行，按序号刷会把颜色
 *  全刷到别的行上（第七十五批实测踩过：一滚动就误标）。CM 重写行 class（activeLine
 *  挪位）也会把标记抹掉，由 observer 盯住 class 变化在下一帧补回。 */
function edChgApply() {
  const v = EDCM.view;
  if (!v || !edCMOn()) return;
  const content = v.dom.querySelector('.cm-content');
  if (!content) return;
  const t = edCur();
  const marks = new Map();
  ((t && t.chg && t.chg.ranges) || []).forEach(r => {
    for (let n = r.from; n <= r.to; n++) marks.set(n, r.type);
  });
  // 本页还没保存的改动压在未提交那一档上面：用户此刻最关心「我刚敲的这几行在哪」
  const umarks = new Map();
  ((t && t._uh) || []).forEach(r => {
    if (r.type === 'ud') umarks.set(r.from, 'ud');
    else for (let n = r.from; n <= r.to; n++) umarks.set(n, 'u');
  });
  content.querySelectorAll(':scope > .cm-line').forEach(el => {
    const box = el.getBoundingClientRect();
    if (!box.height) return;                       // 还没量出来：这行不动，等下一帧
    const pos = v.posAtCoords({ x: box.left + Math.min(8, box.width / 2), y: box.top + 2 });
    if (pos == null || pos < 0) return;            // 坐标换不出位置：不动，不猜
    let want = '';
    try {
      const no = v.state.doc.lineAt(pos).number;
      want = umarks.get(no) || marks.get(no) || '';
    } catch (e) { return; }
    const cur = ['a', 'm', 'd', 'u', 'ud'].find(k => el.classList.contains('chg-' + k)) || '';
    if (cur !== want) {                             // 类已正确就不再动：observer 由这条收敛，不会死循环
      if (cur) el.classList.remove('chg-' + cur);
      if (want) el.classList.add('chg-' + want);
    }
  });
  const staleWanted = !!(t && t.chgStale);
  if (content.classList.contains('chg-stale') !== staleWanted) content.classList.toggle('chg-stale', staleWanted);
}
/** 盯住行元素的增删与 class 重写（虚拟滚动重建、光标挪动、编辑都会触发）：
 *  下一帧补一次底色；apply 内部「类已对就不动」保证收敛。 */
function edChgWatch() {
  const v = EDCM.view;
  if (!v) return;
  const content = v.dom.querySelector('.cm-content');
  if (!content) return;
  if (EDCHG.obs) EDCHG.obs.disconnect();
  EDCHG.obs = new MutationObserver(() => {
    if (EDCHG.raf) return;
    EDCHG.raf = requestAnimationFrame(() => { EDCHG.raf = 0; edChgApply(); });
  });
  // subtree + attributeFilter(class)：行元素自己的 class 被 CM 重写时不带 childList，
  // 只盯增删会漏掉「点击后标记消失」这一路（第七十五批实测踩过）。
  EDCHG.obs.observe(content, { childList: true, subtree: true, attributes: true, attributeFilter: ['class'] });
  edChgApply();
}
function edChgStop() {
  if (EDCHG.obs) { EDCHG.obs.disconnect(); EDCHG.obs = null; }
  if (EDCHG.raf) { cancelAnimationFrame(EDCHG.raf); EDCHG.raf = 0; }
}
/** 正文动过（还没保存）：行号不再可靠，压暗底色并在悬停里说明。 */
function edChgMarkStale() {
  const t = edCur();
  if (!t || !t.chg || !t.chg.ranges.length || t.chgStale) return;
  t.chgStale = true;
  edChgApply();
  edChgFoot(t);
}
/** 底部药丸：改了几处、跟哪个基线比的；没改动不占界面。 */
function edChgFoot(t) {
  const b = $('#edVcsChg');
  if (!b) return;
  const rs = (t && edCMOn() && t.chg && t.chg.ranges) || [];
  if (!rs.length) { b.hidden = true; return; }
  let a = 0, m = 0, d = 0;
  rs.forEach(r => { const n = r.to - r.from + 1; if (r.type === 'a') a += n; else if (r.type === 'm') m += n; else d++; });
  b.hidden = false;
  b.textContent = `Δ${a + m + d}`;
  b.title = '未提交 ' + (a + m + d) + ' 处 · ' + (t.chg.kind === 'svn' ? 'svn BASE' : 'git HEAD') + ' 对比：新增 ' + a
    + ' 行 · 修改 ' + m + ' 行 · 删除边界 ' + d + ' 处；绿＝新增、黄＝修改、红杠＝删除'
    + (t.chgStale ? '（正文动过，底色可能过时——保存后自动校准）' : '');
}

/* ---------- 改动标尺（第七十六批，用户点单「改动的地方直接标记，点一下能定位」） ----------
   正文右边那一窄条：一处改动一根短横，位置按它在整份文件里的行数比例摆，点一根就跳到那一行。
   两套口径一起摆在上面，颜色分开——
   ① 未提交改动（磁盘 vs 已提交版本，后端 /api/fs/diff-lines，绿/黄/红，与行底色同源同号）；
   ② 本页还没保存的改动（现在这一版 vs 读出来那一版，蓝，用户敲一个字就跟着动）。
   ②要自己算行级差异：先剪掉首尾相同的行，中间那段做一次 LCS；段落过大（>25 万格）就整段算一处，
   绝不为了标个色把界面拖住。计算走 200ms 防抖（edRailSoon），落点在 t._uh 上缓存。 */
const EDRAIL = { timer: 0 };
function edRailSoon() {
  if (EDRAIL.timer) return;
  EDRAIL.timer = setTimeout(() => { EDRAIL.timer = 0; edRailCalc(); edChgApply(); edRailPaint(); }, 200);
}
function edRailCalc() {
  const t = edCur();
  if (!t || !t.loaded) return;
  t._uh = t.text === t.orig ? [] : edEditHunks(t.orig, t.text);
}
/** 本页正文 vs 盘上那一份的逐行改动，行号按<b>当前正文</b>算。
 *  返回 [{from,to,type:'u'|'ud'}]：u＝有一行或多行是改出来/新加的，ud＝纯删除（边界画在这一行上方）。 */
function edEditHunks(aText, bText) {
  const a = edPlain(aText).split('\n'), b = edPlain(bText).split('\n');
  let p = 0;
  while (p < a.length && p < b.length && a[p] === b[p]) p++;
  let s = 0;
  while (s < a.length - p && s < b.length - p && a[a.length - 1 - s] === b[b.length - 1 - s]) s++;
  const x = a.slice(p, a.length - s), y = b.slice(p, b.length - s);
  if (!x.length && !y.length) return [];
  if (!x.length) return [{ from: p + 1, to: p + y.length, type: 'u' }];       // 纯新增
  if (!y.length) return [{ from: p + 1, to: p + 1, type: 'ud' }];             // 纯删除
  if (x.length * y.length > 250000) return [{ from: p + 1, to: p + y.length, type: 'u' }];
  const n = x.length, m = y.length, W = m + 1;
  const dp = new Uint16Array((n + 1) * W);
  for (let i = n - 1; i >= 0; i--) {
    for (let j = m - 1; j >= 0; j--) {
      dp[i * W + j] = x[i] === y[j] ? dp[(i + 1) * W + j + 1] + 1
        : Math.max(dp[(i + 1) * W + j], dp[i * W + j + 1]);
    }
  }
  const out = [];
  let i = 0, j = 0, run = -1;
  const flush = (endJ) => { if (run >= 0) { out.push({ from: p + run + 1, to: p + endJ, type: 'u' }); run = -1; } };
  while (j < m) {
    if (i < n && x[i] === y[j]) { flush(j); i++; j++; continue; }
    if (i < n && dp[(i + 1) * W + j] >= dp[i * W + j + 1]) i++;      // 这一行只留在旧版里（被删）
    else { if (run < 0) run = j; j++; }                              // 这一行是新版里多出来的
  }
  flush(m);
  return out;
}
/** 把两套改动摆到标尺上。位置按行号比例算，摊开多少行、滚到哪儿都不影响它——
 *  它回答的是「改动在这份文件的哪一段」，不用滚来滚去找。 */
function edRailPaint() {
  const rail = $('#edRail');
  if (!rail) return;
  const t = edCur(), wrap = $('#edWrap');
  if (!t || !t.loaded || !wrap || wrap.hidden || t.view !== 'edit') { rail.hidden = true; rail.innerHTML = ''; return; }
  const total = Math.max(1, edPlain(t.text).split('\n').length);
  const pos = (ln) => Math.min(100, Math.max(0, ((Math.min(Math.max(1, ln), total) - 1) / Math.max(1, total - 1)) * 100));
  const items = [];
  ((t.chg && t.chg.ranges) || []).forEach(r => items.push({ ln: r.from, type: r.type, stale: !!t.chgStale,
    tip: (r.type === 'a' ? '未提交新增' : r.type === 'm' ? '未提交修改' : '未提交删除（内容在这一行上方）')
      + ' · 第 ' + r.from + (r.to > r.from ? '–' + r.to : '') + ' 行' + (t.chgStale ? '（正文动过，位置可能过时）' : '') }));
  (t._uh || []).forEach(r => items.push({ ln: r.from, type: r.type,
    tip: '本页还没保存 · 第 ' + r.from + (r.to > r.from ? '–' + r.to : '') + ' 行' }));
  if (!items.length) { rail.hidden = true; rail.innerHTML = ''; return; }
  items.sort((x, y) => x.ln - y.ln);
  rail.hidden = false;
  rail.innerHTML = items.map(it => '<i class="' + it.type + (it.stale ? ' stale' : '') + '" data-ln="' + it.ln
    + '" style="top:' + pos(it.ln).toFixed(2) + '%" title="' + escA(it.tip + ' · 点这里跳过去') + '"></i>').join('');
}
$('#edRail').onclick = (e) => {
  const i = e.target.closest('i');
  if (!i) return;
  const t = edCur();
  if (!t || !t.loaded) return;
  edJumpLine(t, Number(i.dataset.ln) || 1);
  $$('#edRail i.on').forEach(x => x.classList.remove('on'));
  i.classList.add('on');
};

/* 输入时先同步正文（保存随时可用），行数比对与查找计数合并到下一拍：
   大文件上每敲一个字就 split 两遍正文会跟手，这里最多一帧算一次。 */
let edDirtyTimer = 0;
function edDirtySoon() {
  if (edDirtyTimer) return;
  edDirtyTimer = setTimeout(() => { edDirtyTimer = 0; edDirtyPaint(); }, 0);
}
/** md 分栏预览（第六十五批，用户点单「md 要能编辑」+ 借鉴清单）：md 在编辑器里默认就是可编辑原文，
 *  这一枚是「边改边看」——编辑态右侧并排实时渲染，输入后节流 300ms 刷新。开关记 localStorage。
 *  挂载点：edDirtyPaint（CM 内核的统一出口）与旧文本框的 oninput；edPaint 里也调一次（切页签/开关时）。 */
const MDSPLIT_KEY = 'agenthub.mdSplit';
let mdPrevTimer = 0;
function mdSplitOn() { try { return localStorage.getItem(MDSPLIT_KEY) === 'on'; } catch (e) { return false; } }
function mdPrevSync() {
  const host = $('#mdPrev'), body = document.querySelector('#fileModal .edbody');
  if (!host || !body) return;
  const t = edCur();
  const show = !!(t && t.md && t.view === 'edit' && t.loaded && mdSplitOn());
  body.classList.toggle('mdprev-on', show);
  const b = $('#mdSplit');
  if (b) {
    b.hidden = !(t && t.md && t.view === 'edit' && t.loaded);
    b.classList.toggle('on', show);
    // 图标化（第六十六批）：icon 恒 ◫，开态描边（.on），当前态在 title
    b.title = '◫ 分栏预览：左边编辑原文，右边实时渲染（改动后约 0.3 秒刷新）。当前'
      + (show ? '开' : '关') + '。开关记在浏览器本地';
  }
  if (!show) return;
  if (mdPrevTimer) return;
  mdPrevTimer = setTimeout(() => {
    mdPrevTimer = 0;
    const cur = edCur();
    if (cur && cur.md && cur.view === 'edit' && cur.loaded) host.innerHTML = '<div class="md">' + mdToHtml(cur.text || '') + '</div>';
  }, 300);
}
$('#mdSplit').onclick = () => {
  try { localStorage.setItem(MDSPLIT_KEY, mdSplitOn() ? 'off' : 'on'); } catch (e) { /* 存不进就本次界面内有效 */ }
  mdPrevSync();
};
function edDirtyPaint() {
  const t = edCur();
  if (!t || !t.loaded) return;
  const n = edChangedLines(t.orig, t.text);
  const d = $('#edDirty');
  d.className = 'pill' + (n ? ' write' : ' readonly');
  d.textContent = `✎${n}`;
  d.title = (n ? `已改 ${n} 行` : '未改动')
    + '——✎ 后面是已经改动的行数（改了几行是按行比对出来的：两边都先统一成同一种行尾再逐行比，所以 CRLF 文件的行尾本身不算改动，不是字符级差异）';
  $('#edSave').disabled = n === 0 || !t.meta.editable || t.saving;
  edPaintTabs();
  mdPrevSync();
  edRailSoon();      // 正文一动：标尺上的「本页未保存」刻度跟着重算（200ms 防抖，连打不卡）
  // 查找替换弹层开着的：正文变了计数要跟（节流同一拍，保留现在停的那处序号）
  if (!$('#edRepModal').hidden && $('#repQ').value.trim()) edRepScanSoon();
}

/* 页面空闲时先把内核取回来：用户点开文件时多半已经就绪，避免第一次打开多等一次解析。 */
addEventListener('load', () => {
  if (edEngineWant() !== 'cm') return;
  setTimeout(() => cmEnsure(), 600);
});

function edNew(p) {
  return { path: p, name: baseName(p), loaded: false, loading: false, err: '',
    text: '', orig: '', meta: null, note: '', defNote: '', md: /\.(md|markdown|mdx)$/i.test(p),
    tbl: /\.(csv|tsv)$/i.test(p), img: /\.(png|jpe?g|gif|webp|bmp|ico)$/i.test(p),
    view: '', jump: 0, conflict: false, saving: false, saveSeq: 0 };
}

function edMemSave() {
  try {
    localStorage.setItem(ED_KEY, JSON.stringify({ w: gsDir(), t: ED.tabs.map(x => x.path), a: ED.active }));
  } catch (e) { /* 隐私模式写不进，下次打开不带标签页，不影响用 */ }
}
/** 上次开着哪几页要能接着开：只记路径，正文等点到那一页再去读（不给界面拖一批无谓的读盘）。
 *  这批页面是哪个工作区开的也记着：换了落点就不再带出来——上一棵目录的文件在新工作区里既点不动也没意义。 */
function edMemLoad() {
  if (ED.tabs.length) return;
  let v;
  try { v = JSON.parse(localStorage.getItem(ED_KEY) || 'null'); } catch (e) { return; }
  if (!v || !Array.isArray(v.t)) return;
  if (typeof v.w === 'string' && v.w && !samePath(v.w, gsDir())) return;
  v.t.forEach(p => { if (typeof p === 'string' && p && !edTabOf(p)) ED.tabs.push(edNew(p)); });
  if (typeof v.a === 'string' && edTabOf(v.a)) ED.active = v.a;
}

/* ================= 编辑器左栏：工作区目录树 + 按文件名找 =================
   用户要的是「在代码这一页里直接翻目录、开多个文件，也能按文件名搜」。
   口径与「文件」抽屉那份完全一样（同一个 fsList、同一份范围与额外排除），但状态各存一份：
   #fsTree 有自己的 fsRoot/fsMemo/勾选，两处共用一个容器或一份 memo 会互相清空。
   文件行仍挂 data-f、用 .fsn.file：双击落到全局那一条处理里，最终都走 edOpen——所以这里双击打开、
   搜索结果点开、抽屉里双击打开是同一条路（命中名单 .edhit 仍是单击）。 */
const EDT = { root: '', memo: new Map(), seq: 0, qSeq: 0, timer: 0, at: 0, reopen: [] };

/** 一行一个节点：目录带 .fsKids 等下级；文件只留名字（大小收进悬停提示，省下的宽度给文件名）。
 *  第二十九批：目录行末尾也挂上「切分支 / 更新远程代码」两枚小图标，口径与文件抽屉那棵树
 *  完全一致（git 仓库根两枚、svn 已纳管目录一枚；不是仓库的目录一枚都不挂）——
 *  两棵树读的是同一份 fsList，所以判定由后端出，前端只按同一条规则渲染。 */
function edTreeEntriesHtml(list, top) {
  return list.map(e => {
    const st = e.status || '', dir = !!e.directory;
    // 包内伪路径（jar!/com/x）：磁盘上没有这个目录，「在资源管理器打开」给不出东西，不挂那枚按钮
    const pseudo = String(e.path).includes('!/');
    if (dir) {
      const expBtn = top ? expBtnHtml() : '';
      // 这一栏没有仓库标签，所以每一行都挂一枚「打开目录」（第五十一批）：跟抽屉那份同一个口子，只是入口形状不同。
      return `<div class="fsn dir" data-d="${escA(e.path)}" title="${escA(e.path + (e.readable ? '' : '（不可读）'))}">
        <span class="tw">▸</span><span class="nm">${esc(e.name)}</span>${fsStatusPill(st, e.statusCount || 0)}${pseudo ? '' : openDirBtnHtml(e.path)}${pseudo ? '' : fsActsHtml(e.path, e.vcs, e.vcsIn)}${pseudo ? '' : vcsAddDirBtnHtml(e.path)}${expBtn}${fsMoreBtnHtml()}</div>
      <div class="fsKids" hidden></div>`;
    }
    // jar/war/ear（第八十二批）：包文件行挂 .fsKids，点行首的 ▸（或双击整行）展开包内条目——
    // 与抽屉那棵树同一套机制；历史按钮照旧（包本体是盘上文件），「跑 Maven」只认 pom 天然不会挂。
    if (!dir && /\.(jar|war|ear)$/i.test(e.name)) {
      return `<div class="fsn file jarfile" data-f="${escA(e.path)}" data-d="${escA(e.path)}"
      title="${escA(e.path + ' · ' + fmtSize(e.size) + '（点 ▸ 或双击展开包内条目；双击文件名仍是开成标签页）')}">
      <span class="tw jarx" role="button" tabindex="0" aria-label="展开包内条目" title="${escA('展开这个包里的文件与目录（包内只读；双击包名其余部分仍是开成标签页）')}">▸</span><span class="nm">${esc(e.name)}</span>
      <span class="fsacts">${st === 'untracked' ? vcsAddBtnHtml(e.path) : ''}${mvnBtnHtml(e.path)}${histBtnHtml(e.path)}${fsMoreBtnHtml()}</span></div>
      <div class="fsKids" hidden></div>`;
    }
    // Maven 工程的 pom.xml（第八十三批）：也挂 ▸ 与 .fsKids——点开是「Maven 依赖」那一层（后端问 mvn
    // 要 classpath）。双击保持「打开这个 pom 成标签页」：不带 .jarfile，全局 dblclick 自然落到 openFile。
    if (!dir && /^pom\.xml$/i.test(e.name)) {
      return `<div class="fsn file pomfile" data-f="${escA(e.path)}" data-d="${escA(e.path)}"
      title="${escA(e.path + (st ? ' · ' + (VST_ZH[st] || st) : '') + '（点 ▸ 展开 Maven 依赖 jar 清单；双击仍是打开这个 pom）')}">
      <span class="tw jarx" role="button" tabindex="0" aria-label="展开 Maven 依赖" title="${escA('列出这个工程引用的依赖 jar（问 mvn 要 classpath）；依赖 jar 可继续点开看类（自动反编译）。第一次要跑一次 mvn，可能要等几秒')}">▸</span><span class="nm">${esc(e.name)}</span>
      <span class="fsacts">${st === 'untracked' ? vcsAddBtnHtml(e.path) : ''}${mvnBtnHtml(e.path)}${histBtnHtml(e.path)}${fsMoreBtnHtml()}</span></div>
      <div class="fsKids" hidden></div>`;
    }
    return `<div class="fsn file ${st ? 'vcs-' + escA(st) : ''}" data-f="${escA(e.path)}"
      title="${escA(e.path + ' · ' + fmtSize(e.size) + '（双击打开成标签页；单击只选中）')}">
      <span class="tw">·</span><span class="nm">${esc(e.name)}</span>
      <span class="fsacts">${st === 'untracked' ? vcsAddBtnHtml(e.path) : ''}${mvnBtnHtml(e.path)}${histBtnHtml(e.path)}${fsMoreBtnHtml()}</span></div>`;
  }).join('');
}

function edTreeStat(dir, count) {
  const el = $('#edSideStat');
  if (!el) return;
  el.textContent = baseName(dir) || dir || '—';
  el.title = dir ? dir + (count == null ? '' : `\n这一层 ${count} 条（点文件夹往下展开，点文件开成标签页）`) : '';
}

/** 左栏树里给「此刻正打开的那一个文件」着色（第六十四批补，用户点单）：
 *  以前只有「定位」按钮那一瞬间的 2.4 秒高亮（edlocate），行一重画、页签一切就没了——
 *  几百行的树里根本看不出此刻编辑的是哪一份。这一个标记永远跟着 ED.active：
 *  整树重画后、某一层展开后、切页签后都重新着（三处调用：edTreeLoad / edKidsLoad / edPaint）。 */
function edTreeMarkOpen() {
  const box = $('#edTree');
  if (!box) return;
  const cur = normAbs(ED.active || '');
  $$('#edTree .fsn.file').forEach(r => r.classList.toggle('edopen', !!cur && normAbs(r.dataset.f || '') === cur));
}

/** 画这一层。force=false 时同一个工作区、已经画过就不重拉（每次打开文件都会调到这里）。
 *  fresh 只由「刷新／重读」传下去：后端那份整仓状态快照最长留 120 秒，不按 fresh 就复用。 */
async function edTreeLoad(force, fresh) {
  const box = $('#edTree');
  if (!box) return;
  edLocateSync();
  const dir = gsDir();
  if (!dir) {
    EDT.root = '';
    box.innerHTML = '<div class="muted">还没选工作区：先在「工作台」或「会话」页选一个目录，这一栏就列出它下面的文件夹与文件。</div>';
    edTreeStat('', null);
    return;
  }
  // 正在按文件名找的时候不拿目录树盖掉结果（搜索框里还有字，用户要看的是那份名单）
  if ($('#edTreeQ').value.trim()) { edTreeStat(dir, null); return; }
  if (!force && dir === EDT.root && box.innerHTML) return;
  const prevRoot = EDT.root, prevScroll = box.scrollTop;
  EDT.root = dir;
  EDT.memo.clear();
  const seq = ++EDT.seq;
  edTreeStat(dir, null);
  // 强制重拉时不再把整棵树清成「读取中…」（第六十四批补③，用户点单）：打开另一个文件、超过
  // FS_FRESH_MS 的后台重拉都会走到这里——旧树先留着，数据回来一次性替换，几百行的树不闪一下；
  // 打开文件多的时候也不会出现「树刷一下、不知道定位在哪儿」。只有第一次画（树上还是空的）才显示读取中。
  if (!box.children.length) box.innerHTML = '<div class="muted">读取中…</div>';
  try {
    const r = await fsList(dir, fresh);
    if (seq !== EDT.seq || gsDir() !== dir) return;      // 晚回来的一发作废：用户可能已经换了工作区
    const list = r.entries || [];
    box.innerHTML = edTreeEntriesHtml(list, true) + fsNoteHtml(r, true, '');
    box.dataset.repo = r.statusRepo || '';      // 顶层报过的归属：子层同仓库不再重复那一行
    box.dataset.rk = r.statusKind || '';        // 编辑器这棵树同理：第一层文件行爬不到标签，兜底口径记在容器上
    EDT.at = Date.now();                         // 这份是哪一刻画的：edTreeEnter 拿它判断要不要重读
    edTreeStat(dir, list.length);
    expSync();
    edTreeMarkOpen();
    // 重读之前摊开过的目录按原样摊回去（名单由调用方留下，见 edTreeEnter 与「重读」那一枚按钮）：
    // 整棵重画会把展开状态一起冲掉，用户刚翻到的那一层缩回去＝修一个陈旧、坏出一个新问题。
    // 展开恢复完再把滚动位置放回去（第六十四批补③）：同一个工作区重拉时视口停在原来的地方，
    // 「定位」之后连开几个文件，树不再自己滚回顶上去。
    const keepPromise = EDT.reopen.length
      ? (() => { const l = EDT.reopen; EDT.reopen = []; return treeKeepOpen(box, edKidsLoad, l).catch(() => { }); })()
      : Promise.resolve();
    keepPromise.finally(() => {
      if (normAbs(prevRoot) === normAbs(dir)) box.scrollTop = Math.min(prevScroll, Math.max(0, box.scrollHeight - box.clientHeight));
      histReanchor(box);   // 历史弹层贴回新树里同一路径的行（不关，跟着你看的文件走）
    });
  } catch (e) {
    if (seq !== EDT.seq) return;
    box.innerHTML = '<div class="err">' + esc((e && e.message) || e) + '</div>';
  }
}

/**
 * 打开文件时进这一屏：左栏那棵树按最新盘上的样子进来。
 *
 * <p>原来这里直接是 {@code edTreeLoad()}，而它有一条「同一个工作区、已经画过就不重拉」的快路——
 * 于是任务在盘上改了名、IDE 里删了文件夹，左栏还是上一次那一份：已不存在的行照旧列着，新建的文件照旧没有。
 * 现在超过 {@code FS_FRESH_MS} 的那一份只当「先画着看」，立刻在后台重拉一层，并把正开着的目录按原样摊回去
 * （重画会把展开状态冲掉，用户刚定位到的那一层缩回去＝修一个陈旧、坏出一个新问题）。
 * 不阻塞打开文件这一件事：这一趟发出去就不等，回来才换。
 */
function edTreeEnter() {
  if (EDFLAT.on) edFlatEnter();
  const box = $('#edTree');
  const same = EDT.root === gsDir() && box && box.children.length;
  if (same && EDT.at && Date.now() - EDT.at <= FS_FRESH_MS) { edTreeLoad(); return; }
  if (same) EDT.reopen = treeOpenList(box);   // 同一个工作区重读：摊开过的目录要原样回来
  edTreeLoad(true);
}

/** 换工作区时编辑器开着：左栏那棵树当场换成新落点那一棵。
 *  以前只有「打开文件」进这一屏才画树——从顶栏或编辑器头换工作区，左栏还列着上一棵目录
 *  （顶上名字变了、树没变）。上一棵的展开名单与文件名过滤也只属于旧根，一并作废。 */
function edTreeFollowWs() {
  const m = $('#fileModal');
  // 收到角落（EDOCK.min）也算「编辑器在用」：换完工作区再点胶囊还原，左栏已经是新一棵
  if (!m || (m.hidden && !EDOCK.min)) return;
  EDT.reopen = [];
  if ($('#edTreeQ')) $('#edTreeQ').value = '';
  edTreeLoad(true);
  if (EDFLAT.on) { EDFLAT.data = null; EDFLAT.at = 0; EDFLAT.dir = ''; edFlatLoad(true); }
}

/* 左栏那一枚「重读」：把这一棵树按此刻盘上的样子重画一遍（只读，一个文件都不动）。
   自动那几路都有口子接着（平台动盘走 fsInvalidate、一轮结束走 fsInvalidate、超过 FS_FRESH_MS 走 edTreeEnter），
   这一枚是给「我刚在 IDE 里删了个文件夹，现在就要看到」的：带 fresh=1，后端那份整仓状态快照也一起重问。 */
$('#edTreeReload').onclick = () => {
  if (EDFLAT.on) { edFlatLoad(true); return; }
  EDT.reopen = treeOpenList($('#edTree'));
  fsInvalidate(true);
};

/* ---------- 编辑器左栏的「改动清单」档 ----------
   左栏同一块地方在目录树与改动清单之间切换（头部一排图标里的 #edTreeFlat）。
   清单复用 fsFlatHtml，组键带 ed: 前缀，与抽屉那份互不覆盖；勾选复用同一份 fsSel，
   所以抽屉里勾的、在左栏也看得见；头部那三枚 VCS 图标也直接吃这份勾选。
   清单里的行点击与「推送…／取消 commit」等动作都走 document 委托，不在 #edTree 里也认。 */
function edFlatEnter() {
  if (!EDFLAT.on) return;
  // 同一工作区、清单已经在屏上：什么都不做。
  // 以前这里会走 edFlatLoad() → edFlatPaint()，把整段 HTML 重建一遍——点开一个文件就
  // 展开的仓库组收回去、滚动位置也跳一下。用户点名「点哪个文件都别刷新、别收缩」。
  // 真要最新清单的场合各有自己的入口且都带 fresh：平台动盘/一轮结束走 fsInvalidate、
  // 头部「重读」按钮、换工作区走 edTreeFollowWs —— 不会漏掉。
  if (EDFLAT.dir === (gsDir() || '') && EDFLAT.data) return;
  edFlatLoad(true);
}
function edFlatPaint() {
  const box = $('#edFlat');
  if (!box || !EDFLAT.data) return;
  const openMap = fsFlatCollectOpen(box);
  box.innerHTML = fsFlatHtml(EDFLAT.data, 'ed:');
  fsApplySel(box);
  fsFlatRestoreOpen(box, openMap);
}
async function edFlatLoad(fresh) {
  const box = $('#edFlat');
  if (!box) return;
  const dir = gsDir() || '';
  const sameDir = EDFLAT.dir === dir;
  if (!sameDir) {
    if (EDFLAT.dir) { fsSel.clear(); fsSt.clear(); fsSyncBar(); }
    EDFLAT.data = null; EDFLAT.at = 0; EDFLAT.dir = dir;
  }
  const seq = ++EDFLAT.seq;
  if (!dir) {
    box.innerHTML = '<div class="muted">还没选工作区：先在主页面选一个目录，这里就按版本状态列出它有哪些没提交的改动。</div>';
    return;
  }
  if (EDFLAT.data && sameDir && !fresh) edFlatPaint();
  else if (!EDFLAT.data) box.innerHTML = '<div class="muted">正在问各个仓库的状态（一个仓库一条 status 命令，不读文件正文）…</div>';
  let r;
  try { r = await jget('/api/fs/changes?path=' + encodeURIComponent(dir) + (fresh ? '&fresh=1' : '')); }
  catch (e) {
    if (seq !== EDFLAT.seq) return;
    box.innerHTML = '<div class="err">读改动清单失败：' + esc((e && e.message) || e) + '</div>';
    return;
  }
  if (seq !== EDFLAT.seq) return;
  if (!r || r.error) {
    box.innerHTML = '<div class="err">' + esc((r && r.error) || '后端没给原因') + '</div>';
    return;
  }
  EDFLAT.data = r; EDFLAT.dir = dir; EDFLAT.at = Date.now();
  edFlatPaint();
}
function edFlatSet(on, fresh) {
  EDFLAT.on = !!on;
  const box = $('#edFlat'), tree = $('#edTree'), q = $('#edTreeQ');
  const lb = document.querySelector('#fileModal .edside .legendbar'), la = $('#edLegendActs');
  if (box) box.hidden = !EDFLAT.on;
  if (tree) tree.hidden = EDFLAT.on;
  if (q) q.hidden = EDFLAT.on;
  if (lb) lb.hidden = EDFLAT.on;
  if (la && EDFLAT.on) la.hidden = true;
  const b = $('#edTreeFlat');
  if (b) {
    b.classList.toggle('on', EDFLAT.on);
    b.setAttribute('aria-pressed', EDFLAT.on ? 'true' : 'false');
  }
  if (EDFLAT.on) edFlatLoad(!!fresh);
  else if (fresh) edTreeLoad(true, true);
}
$('#edTreeFlat').onclick = () => edFlatSet(!EDFLAT.on);
$('#edVcsAdd').onclick = () => openCommit('fs', '');
$('#edVcsCommit').onclick = () => openCommit('fs', '');
$('#edVcsDel').onclick = () => openDelUntracked(Array.from(fsSel.values()));

/** 编辑器左栏改动清单里右键「在目录树中定位它所在的目录」：切回这一栏的目录树并逐层展开到它所在的那一层。
 *  与抽屉那棵的 fsLocateInTree 同一口径，只是容器、加载器、高亮类换成编辑器左栏这一套（不切到主页面抽屉）。 */
async function edTreeLocateAbs(abs) {
  const root = String(gsDir() || '').replace(/[\\/]+$/, '');
  if (!root) { edSideSay('还没选工作区', '先在主页面选一个目录，左栏才有可定位的树'); return; }
  if (EDFLAT.on) edFlatSet(false);
  // 正按文件名找的时候左栏是一份命中名单，先清空并等目录树真正回来，再逐级展开
  if ($('#edTreeQ').value.trim()) {
    $('#edTreeQ').value = '';
    clearTimeout(EDT.timer);
    await edTreeSearch('');
  }
  if (EDT.root !== gsDir() || !$('#edTree').children.length) await edTreeLoad(true);
  const na = normAbs(abs), nr = normAbs(root);
  if (na !== nr && !na.startsWith(nr + '\\') && !na.startsWith(nr + '/')) {
    edSideSay('不在这个工作区树里', abs + ' 不在当前工作区 ' + root + ' 下面，左栏这棵树里没有它');
    return;
  }
  const sep = root.includes('/') ? '/' : '\\';
  const rel = abs.slice(root.length).replace(/^[\\/]+/, '');
  const parts = rel.split(/[\\/]+/).filter(Boolean);
  if (!parts.length) { edSideSay('这一行就是工作区根目录', root); return; }
  parts.pop();                                 // 最后一段是文件本身，前面才是要展开的目录
  let container = $('#edTree'), cur = root;
  try {
    for (const part of parts) {
      cur = cur + sep + part;
      const row = fsRowIn(container, 'd', cur);
      if (!row) { edSideSay('树里没有这一级', '没在 ' + cur + ' 这一层找到目录行（可能这一层超过列出上限，或被额外排除挡掉了）'); return; }
      if (!treeOpen(row)) { treeSetOpen(row, true, true); await treeEnsure(row, edKidsLoad); }
      const kids = treeKidsOf(row);
      if (!kids) { edSideSay('这一级没展开', cur); return; }
      container = kids;
    }
  } finally { expSync(); }
  const row = fsRowIn(container, 'f', abs) || fsRowIn(container, 'd', abs);
  if (!row) {
    edSideSay('树里没有这个文件', '父目录已经展开，但这一层没有 ' + baseName(abs)
      + '（可能这一层超过列出上限，或被额外排除挡掉了）');
    return;
  }
  const sc = $('#edTree'), rr = row.getBoundingClientRect(), cr = sc.getBoundingClientRect();
  if (rr.top < cr.top || rr.bottom > cr.bottom) sc.scrollTop += rr.top - cr.top - Math.max(0, (cr.height - rr.height) / 2);
  $$('#edTree .edlocate').forEach(x => x.classList.remove('edlocate'));
  row.classList.add('edlocate');
  clearTimeout(EDT.locTimer);
  EDT.locTimer = setTimeout(() => row.classList.remove('edlocate'), 2400);
  fsFocusSet(row, 'ed');
  edSideSay('已定位 ' + baseName(abs), abs);
}

/* ---------- 编辑器左栏的收起/摊开（第六十四批，用户点单） ----------
   目录树这栏收起来后正文占满整行；状态记在浏览器本地，下次打开还是上一次的样子。
   摊回来时树内容还在 DOM 里（只是 display:none），不重拉。 */
const ED_SIDE_KEY = 'agenthub.edSideHidden';
/** 名字带 Tree：下面 6684 行还有一个管拖宽的 edSideApply(w, save)（同一文件里后声明的会盖掉先声明的，
 *  第一版就叫 edSideApply，实机一点「收起」走进的是拖宽那套——这里改名避开）。 */
function edSideTreeApply(hide) {
  const body = document.querySelector('#fileModal .edbody');
  if (!body) return;
  body.classList.toggle('ednoside', !!hide);
  const show = $('#edTreeShow'); if (show) show.hidden = !hide;
  const hideBtn = $('#edTreeHide'); if (hideBtn) hideBtn.hidden = !!hide;
}
$('#edTreeHide').onclick = () => { edSideTreeApply(true); try { localStorage.setItem(ED_SIDE_KEY, '1'); } catch { } };
$('#edTreeShow').onclick = () => { edSideTreeApply(false); try { localStorage.setItem(ED_SIDE_KEY, ''); } catch { } };
try { if (localStorage.getItem(ED_SIDE_KEY)) edSideTreeApply(true); } catch { }

/* ---------- 会话页左栏的收起/摊开（第六十四批，用户点单） ----------
   收起后轮次与详情占满整行；同一条路：class 开关 + localStorage，树内容不重拉。 */
const SESS_SIDE_KEY = 'agenthub.sessSideMin';
function sessSideApply(min) {
  const sess = document.querySelector('#v-sessions .sess');
  if (!sess) return;
  sess.classList.toggle('sideMin', !!min);
  const b = $('#sessSideTgl');
  if (b) {
    b.textContent = min ? '⟩' : '⟨ 收起';
    b.title = min ? '把会话这一栏摊回来（收展状态记在浏览器本地）'
                  : '收起会话这一栏：轮次与详情占满整行，要回来再点一下';
  }
}
$('#sessSideTgl').onclick = () => {
  const sess = document.querySelector('#v-sessions .sess');
  const min = !(sess && sess.classList.contains('sideMin'));
  try { localStorage.setItem(SESS_SIDE_KEY, min ? '1' : ''); } catch { }
  sessSideApply(min);
};
try { if (localStorage.getItem(SESS_SIDE_KEY)) sessSideApply(true); } catch { }

async function edTreeToggle(el) {
  const kids = treeKidsOf(el);
  if (!kids) return;
  if (!kids.hidden) { treeSetOpen(el, false); return; }
  treeSetOpen(el, true, true);
  await treeEnsure(el, edKidsLoad);
  expSync();
}
/** 编辑器左栏那棵树的加载器：与抽屉同一套 fsList，但渲染是这一栏自己的（文件行不带勾选框）。
 *  第二十八批：这一栏的行没有「git 仓库」药丸，所以「版本库：…」那行仍要说清归属——
 *  但只在第一次落地、或这一层跨进另一个仓库时说，同一个仓库往下钻十层不念十遍。 */
async function edKidsLoad(el, kids) {
  const p = el.dataset.d || el.dataset.f, seq = EDT.seq;
  // 包文件与包内虚拟层（第八十二批）不吃 memo：包会在平台外被重新打包，条目名单要每次真问
  // pom.xml 的依赖层（第八十三批）同样不吃：mvn 答案在后端缓存，前端每次真问拿最新清单。
  const pkg = el.classList.contains('jarfile') || el.classList.contains('pomfile') || p.indexOf('!/') >= 0;
  if (!pkg && EDT.memo.has(p)) {
    const c = EDT.memo.get(p);
    kids.innerHTML = c.html; kids.dataset.repo = c.repo || ''; kids.dataset.rk = c.rk || ''; return true;
  }
  // pom.xml 那一层要真跑一次 mvn（第一次尤其慢）：别只写「读取中…」，把在等什么说清；
  // 超过 3 秒再补一句，免得用户以为卡死。结果回来（或出错）都会把这块换掉，计时器在 finally 收掉。
  const pomWait = el.classList.contains('pomfile');
  const waitHtml = pomWait
    ? '正在问 mvn 要依赖清单（第一次会真跑一次 Maven，通常几秒；工程大或私服慢会更久）…'
    : '读取中…';
  kids.innerHTML = '<div class="fsNote">' + waitHtml + '</div>';
  const slowTimer = pomWait ? setTimeout(() => {
    if (kids.dataset.wait !== '1') return;   // 结果已经回来了
    kids.innerHTML = '<div class="fsNote">mvn 还在解析依赖（已超过 3 秒）——第一次要启动 Maven 并解析整棵依赖树，'
      + '平台在等它返回；清单回来会自动换成列表。</div>';
  }, 3000) : 0;
  if (pomWait) kids.dataset.wait = '1';
  try {
    const r = await fsList(p);
    if (seq !== EDT.seq) return false;             // 换过工作区：这一发作废，别把旧目录画进新树
    const above = repoAbove(kids);
    const html = edTreeEntriesHtml(r.entries || [], false) + fsNoteHtml(r, false, above);
    kids.dataset.repo = r.statusRepo || above;
    kids.dataset.rk = r.statusKind || '';   // 同上：编辑器左栏这棵树的行也是兄弟结构，仓库形态挂每层 .fsKids
    if (!pkg) EDT.memo.set(p, { html, repo: kids.dataset.repo, rk: kids.dataset.rk });
    kids.innerHTML = html;
    edTreeMarkOpen();
    return true;
  } catch (e) {
    kids.innerHTML = '<div class="err">' + esc((e && e.message) || e) + '</div>';
    return false;
  } finally {
    clearTimeout(slowTimer);
    delete kids.dataset.wait;
  }
}

/** 按文件名找（mode=name：只走一趟目录，不读正文）。范围与额外排除跟顶栏搜索是同一份值。 */
async function edTreeSearch(q) {
  const box = $('#edTree');
  if (!box) return;
  EDT.q = q;
  if (!q) { await edTreeLoad(true); return; }
  const dir = gsDir();
  if (!dir) { box.innerHTML = '<div class="muted">还没选工作区：按文件名找也要先选一个目录。</div>'; edTreeStat('', null); return; }
  const seq = ++EDT.qSeq;
  box.innerHTML = '<div class="muted">正在按文件名找「' + esc(q) + '」…</div>';
  let r;
  try {
    r = await jget('/api/fs/search?path=' + encodeURIComponent(dir) + '&q=' + encodeURIComponent(q)
      + '&mode=name&exclude=' + encodeURIComponent($('#edEx').value)
      + '&include=' + encodeURIComponent(GS.inc || '')
      + '&scope=' + encodeURIComponent(gsScopeParam()));
  } catch (e) {
    if (seq !== EDT.qSeq) return;
    box.innerHTML = '<div class="err">按文件名找的请求失败了：' + esc((e && e.message) || e) + '</div>';
    return;
  }
  // 期间又敲了字/清空了框：晚回来的这份作废，别把新结果盖掉
  if (seq !== EDT.qSeq || $('#edTreeQ').value.trim() !== q) return;
  if (!r || r.error) { box.innerHTML = '<div class="err">' + esc((r && r.error) || '后端没给原因') + '</div>'; return; }
  const hits = r.hits || [];
  // 第二行只写「哪个目录」：rel 是连文件名一起的，原样贴出来等于把名字念两遍、还挤掉路径
  const dirOf = (h) => {
    const rel = String(h.rel || '').replace(/[\\/]+$/, '');
    const i = rel.lastIndexOf(h.name);
    const d = (i >= 0 ? rel.slice(0, i) : rel).replace(/[\\/]+$/, '');
    return d || '工作区根';
  };
  const rows = hits.map(h => `<div class="fsn file edhit" data-f="${escA(h.path)}" data-rel="${escA(h.rel || '')}"
      title="${escA(h.path + '（按文件名命中，点开成标签页）')}">
      <span class="nm">${gsHl(h.name, q)}</span><span class="edrel">${esc(dirOf(h))}</span></div>`).join('');
  // 打开中的标签页置顶（第六十五批，借鉴清单「最近打开」）：按文件名搜出来的名单最上面先列
  // 此刻开着、名字命中的那几页——要找的多半是刚开过的，不用在几百条命中里再翻。
  const qn = q.toLowerCase();
  const openHits = ED.tabs.filter(t => t.name.toLowerCase().includes(qn));
  const openRows = openHits.length
    ? `<div class="fsNote">打开中的标签页里命中 ${openHits.length} 个（点一条切过去）：</div>`
      + openHits.map(t => `<div class="fsn file edhit" data-f="${escA(t.path)}"
          title="${escA(t.path + '（已开着，点这条切过去）')}">
          <span class="nm">${gsHl(t.name, q)}</span><span class="edrel">打开中</span></div>`).join('')
    : '';
  const note = `<div class="fsNote" title="${escA((r.notes || []).join('\n'))}">按文件名命中 ${r.total} 个 · 扫了 ${r.scanned} 个文件 · ${r.ms} ms · ${
    r.complete ? '已扫全' : '没扫全'}</div>`;
  box.innerHTML = openRows
    + ((hits.length || openHits.length)
      ? (hits.length ? rows : `<div class="muted">盘上没有别的文件名命中「${esc(q)}」。</div>`)
      : `<div class="muted">没有文件名命中「${esc(q)}」。</div>`)
    + note;
  edTreeStat(dir, null);
  histReanchor(box);   // 搜索名单也是树的一种形态：历史弹层贴着名单里同一路径的那一行
}

/* 目录行在本容器里自己处理；文件行交给全局那条 .fsn.file → edOpen（同一条路，不另写一份打开逻辑）。
   第二十九批：这一栏的目录行也挂了切分支／更新两枚图标，所以这一层的委托要认它们——
   点图标只开那一个弹层，不许顺手把这一行当成"点目录展开"。 */
// 左栏点选反馈（第六十八批）：按下哪一行就把它标成 .fsactive（显眼蓝底），并记成 Ctrl+C / Ctrl+V 的参照。
// 目录树与改动清单都挂在 .edside 里，与抽屉那棵树共用 fsFocusSet 那一份口径（含快捷键落点）。
$('#fileModal .edside').addEventListener('mousedown', (e) => {
  const row = e.target.closest('.fsn');
  if (row) fsFocusSet(row, 'ed');
});
$('#edTree').addEventListener('click', (e) => {
  const rv = e.target.closest('[data-reveal]');
  if (rv) { e.preventDefault(); e.stopPropagation(); revealDir(rv.dataset.reveal, rv.tagName === 'BUTTON' ? rv : null); return; }
  const br = e.target.closest('[data-br]');
  if (br) { e.preventDefault(); e.stopPropagation(); openBranchModal(br.dataset.br, br); return; }
  const up = e.target.closest('[data-up]');
  if (up) { e.preventDefault(); e.stopPropagation(); openUpdateModal(up.dataset.up); return; }
  const hi = e.target.closest('[data-hist]');
  if (hi) { e.preventDefault(); e.stopPropagation(); openHist(hi.dataset.hist, hi); return; }
  // 包文件行的 ▸（第八十二批）：只展开包内条目；双击整行展开走全局那条 dblclick
  const jx = e.target.closest('.jarx');
  if (jx) { e.preventDefault(); e.stopPropagation(); edTreeToggle(jx.closest('.fsn')); return; }
  const exp = e.target.closest('.expbtn');
  if (exp) { e.preventDefault(); e.stopPropagation(); treeExpClick(exp.closest('.fsn.dir'), edKidsLoad); return; }
  const dir = e.target.closest('.fsn.dir');
  if (dir) { e.preventDefault(); edTreeToggle(dir); }
});

/** 左栏头上那句小字：平时是当前工作区名，定位失败/成功时借它把原因说出口，3 秒后自己回到工作区名。 */
function edSideSay(msg, title) {
  const el = $('#edSideStat');
  if (!el) return;
  el.textContent = msg;
  el.title = title || '';
  clearTimeout(EDT.sayTimer);
  EDT.sayTimer = setTimeout(() => edTreeStat(gsDir(), null), 3200);
}
function edLocateSync() {
  const b = $('#fileLocate');
  if (b) b.disabled = !edCur() || !gsDir();
}
/* ---------- 一键折方法／展开全部 ＋ 两枚显示开关 ----------
   这几档只在 CM6 内核下存在（旧文本框既没有折叠这一层，也换不了行、点不亮空格），所以内核不是 CM6
   或这一页还没建起视图时直接灰掉，并把「为什么灰」写进悬停话——按钮不藏，藏了用户就不知道有这档能力。
   「折方法」不是 foldAll：foldAll 连类体一起收，一份 Java 折完只剩几行，反而看不见用户要的
   「类摊开、方法收成一行行」。这里走内核的 foldMethods（只认方法/函数声明那一层），
   单个方法照旧点行号旁边那个折叠标记，两种用法互不影响（加法，不是替换）。 */
const ED_HEAD_TIP = {
  edFoldMethods: $('#edFoldMethods') ? $('#edFoldMethods').title : '',
  edFoldAll: $('#edFoldAll') ? $('#edFoldAll').title : '',
  edUnfoldMethods: $('#edUnfoldMethods') ? $('#edUnfoldMethods').title : '',
  edComment: $('#edComment') ? $('#edComment').title : '',
  edWrapOn: $('#edWrapOn') ? $('#edWrapOn').title : '',
  edWsOn: $('#edWsOn') ? $('#edWsOn').title : ''
};
const ED_HEAD_OFF = '这一档要在 CodeMirror 6 内核下才有：现在这一页是旧文本框（或内核还没加载好），'
  + '它没有折叠、也不会自动换行或点亮空格。点上面「内核：文本框」切回 CM6 就能用。';
/** 头部这几枚按钮的可用态：内核是 CM6、接口在、并且这一页真的建起了视图，才算能用。 */
function edHeadCan() {
  return edCMOn() && !!(window.AHCM && AHCM.foldMethods && AHCM.unfoldAll && AHCM.foldAll && AHCM.setOpt) && !!EDCM.view;
}
function edFoldSync() {
  const can = edHeadCan();
  for (const id of ['edFoldMethods', 'edFoldAll', 'edUnfoldMethods', 'edComment']) {
    const b = document.getElementById(id);
    if (!b) continue;
    b.disabled = !can;
    b.title = can ? ED_HEAD_TIP[id] : ED_HEAD_OFF;
  }
  edOptPaint();
}

/* 显示开关记在本地（跨文件、跨会话都保留），默认都是关——不折行、空格原样是最不打扰人的那一档。
   亮与灭直接从视图里真正挂着的那一档读（AHCM.optIs），不拿 localStorage 猜：
   两边不一致时（比如内核退回旧文本框），界面念出来的必须是屏幕上实际的样子。 */
const ED_OPT_KEY = { wrap: 'agenthub.edWrap', ws: 'agenthub.edWs' };
const ED_OPT_BTN = { wrap: 'edWrapOn', ws: 'edWsOn' };
const ED_OPT_TXT = { wrap: '换行', ws: '空格' };
function edOptGet(name) {
  try { return localStorage.getItem(ED_OPT_KEY[name]) === '1'; } catch (e) { return false; }
}
function edOptSet(name, on) {
  try { localStorage.setItem(ED_OPT_KEY[name], on ? '1' : '0'); } catch (e) { /* 隐私模式：本次会话内有效 */ }
  if (window.AHCM) {
    if (EDCM.view) AHCM.setOpt(EDCM.view, name, on);
    // 其余各页各自缓存着一份 State：这是全局偏好，只改当前页的话切回上一页就把它顶回去了。
    ED.tabs.forEach(t => { if (t.cmState && AHCM.stateWithOpt) t.cmState = AHCM.stateWithOpt(t.cmState, name, on); });
  }
  edOptPaint();
}
function edOptPaint() {
  const can = edHeadCan();
  for (const name of ['wrap', 'ws']) {
    const b = document.getElementById(ED_OPT_BTN[name]);
    if (!b) continue;
    const on = can ? !!AHCM.optIs(EDCM.view.state, name) : edOptGet(name);
    b.disabled = !can;
    b.setAttribute('aria-pressed', on ? 'true' : 'false');
    b.classList.toggle('on', on);
    // 图标化（第六十六批）：按钮上只剩图标，当前态写在 title 开头（亮/暗描边同义）
    b.title = (ED_OPT_TXT[name] === '换行' ? '↩ 自动换行' : '⋯ 显示空格')
      + `：当前${on ? '开' : '关'}。` + (can ? ED_HEAD_TIP[ED_OPT_BTN[name]] : ED_HEAD_OFF);
  }
}

/* ---------- 批量注释／取消注释（第六十九批） ----------
   用户点名只做三类：.java（//）、.properties（#）、.xml（整段包 <!-- -->）。
   口径与 IDEA/VS Code 对齐：选中多行＝一起切换，判定「已注释」只看非空行（空行不算数、也不注）；
   再按一次 Ctrl+/ 原样还原；所有改动并成一个事务发出，Ctrl+Z 一步就能整段退回。
   不走内核自带的 toggleComment：那份要语言包给 commentTokens，.properties 没有语言包就永远沉默，
   而且口径不受控——这里自己按扩展名定规则，三类之外的格式明说做不到，不悄悄吞键。 */
function edCommentStyle(p) {
  const m = String(p || '').toLowerCase().match(/\.([a-z0-9]+)$/);
  const ext = m ? m[1] : '';
  if (ext === 'java') return { line: '//', label: '.java' };
  if (ext === 'properties') return { line: '#', label: '.properties' };
  if (ext === 'xml') return { block: true, label: '.xml' };
  return null;
}
/** 行注释（java / properties）：全注就全摘，缺一个就全加；空行跳过（IDEA 同一口径）。
 *  摘的时候只动「缩进之后的第一处注释记号＋紧跟的一个空格」，正文一个字不碰。 */
function edCommentLines(changes, doc, l1, l2, tok) {
  const esc = tok.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  const rxOn = new RegExp('^(\\s*)' + esc + ' ?');
  let all = true, any = false;
  for (let n = l1.number; n <= l2.number; n++) {
    const line = doc.line(n);
    if (!line.text.trim()) continue;
    if (rxOn.test(line.text)) any = true; else all = false;
  }
  for (let n = l1.number; n <= l2.number; n++) {
    const line = doc.line(n);
    if (!line.text.trim()) continue;
    const m = line.text.match(rxOn);
    if (all && any && m) changes.push({ from: line.from + m[1].length, to: line.from + m[0].length, insert: '' });
    else if (!(all && any)) {
      const ind = line.text.match(/^\s*/)[0].length;
      changes.push({ from: line.from + ind, to: line.from + ind, insert: tok + ' ' });
    }
  }
}
/** 块注释（xml）：整段选区包一对 <!-- -->（VS Code 同一口径）；已注释＝首行起有 <!--、末行止有 -->，
 *  去的时候只摘最外面那一对（连同紧跟／紧贴的一个空格），里层嵌套的注释不动。 */
function edCommentBlock(changes, doc, l1, l2) {
  const text = doc.sliceString(l1.from, l2.to);
  const open = text.indexOf('<!--');
  const close = text.lastIndexOf('-->');
  if (open >= 0 && close > open) {
    const openAt = l1.from + open, closeAt = l1.from + close;
    const after = doc.sliceString(openAt + 4, Math.min(l2.to, openAt + 5));
    const before = doc.sliceString(Math.max(l1.from, closeAt - 1), closeAt);
    changes.push({ from: openAt, to: openAt + 4, insert: '' });
    if (after === ' ') changes.push({ from: openAt + 4, to: openAt + 5, insert: '' });
    changes.push({ from: closeAt, to: closeAt + 3, insert: '' });
    if (before === ' ' && closeAt - 1 >= l1.from) changes.push({ from: closeAt - 1, to: closeAt, insert: '' });
  } else {
    changes.push({ from: l1.from, insert: '<!-- ' });
    changes.push({ from: l2.to, insert: ' -->' });
  }
}
/** 入口：按钮和 Ctrl+/ 都走这一条。返回 true 表示真的动了正文。 */
function edCommentToggle() {
  const t = edCur(), v = EDCM.view;
  if (!t || !v || EDCM.tab !== t.path || $('#edCm').hidden) { ahSay('这一页不在 CodeMirror 编辑态，注释切不了（旧文本框那档没有这个能力）。'); return false; }
  if (t.meta && !t.meta.editable) { ahSay('这一页是只读的（反编译产物等），注释也不该往里写。'); return false; }
  const st = edCommentStyle(t.path || t.name);
  if (!st) {
    ahSay('批量注释目前只支持 .java（//）、.properties（#）、.xml（<!-- -->）三类，'
      + (t.name ? '「' + t.name + '」是别的格式。' : '这一份是别的格式。'));
    return false;
  }
  const doc = v.state.doc;
  const changes = [];
  let lastLine = 0;                       // 同一行上摆了多个光标时只认第一段，别把同一行改两遍
  for (const r of v.state.selection.ranges) {
    const l1 = doc.lineAt(r.from), l2 = doc.lineAt(r.to);
    if (l1.number <= lastLine) continue;
    lastLine = l2.number;
    if (st.block) edCommentBlock(changes, doc, l1, l2);
    else edCommentLines(changes, doc, l1, l2, st.line);
  }
  if (!changes.length) return false;
  changes.sort((a, b) => a.from - b.from);   // 一个事务里发全部改动：Ctrl+Z 一步整段退回
  v.dispatch({ changes });
  return true;
}
// Ctrl+/：抓在捕获阶段，抢在内核自带那份（要语言包、口径不受控）之前拦下。
// 只认焦点落在 CodeMirror 正文里的时候，别处的 Ctrl+/（输入框、页面快捷键）一概不碰。
document.addEventListener('keydown', (e) => {
  if (!(e.ctrlKey || e.metaKey) || e.altKey || e.shiftKey) return;
  if (e.key !== '/' && e.code !== 'Slash') return;
  const tg = e.target;
  if (!tg || !tg.closest || !tg.closest('#edCm')) return;
  e.preventDefault(); e.stopPropagation();
  edCommentToggle();
}, true);
$('#edComment').onclick = () => edCommentToggle();

/* ---------- 左栏宽度：左右拖（第二十二批） ----------
   左栏原先写死 226px，长文件名的行只能靠横向滚动条看后半截。这里在左栏与代码区之间加一条
   可拖拽的分隔缝：往右拖左栏变宽（名字露出来），往左拖把宽度还给正文；双击回到 226px。
   宽度记在本地（跨文件、跨会话都保留），但每次都用「此刻弹层能给多少」再夹一次——
   弹层被拖窄时不会让左栏把正文挤没。 */
const EDSIDE = { key: 'agenthub.edSideW', def: 226, min: 150, w: 226 };
/** 左栏最多能有多宽：弹层隐藏时量不到宽度（clientWidth=0），这时不设上限，等打开后再夹。 */
function edSideMax() {
  const body = document.querySelector('#fileModal .edbody');
  const w = body ? body.clientWidth : 0;
  return w > 320 ? Math.max(EDSIDE.min, w - 260) : Infinity;   // 正文至少留 260px
}
function edSideApply(w, save) {
  const side = document.querySelector('#fileModal .edside');
  if (!side) return;
  const n = Math.round(Math.min(Math.max(EDSIDE.min, Number(w) || EDSIDE.def), edSideMax()));
  EDSIDE.w = n;
  side.style.flexBasis = n + 'px';
  const r = $('#edResizer');
  if (r) { r.setAttribute('aria-valuenow', n); r.title = `左右拖动调整左栏宽度（现在 ${n}px）；双击恢复默认 226px`; }
  if (save) { try { localStorage.setItem(EDSIDE.key, String(n)); } catch (e) { /* 隐私模式写不进，不影响用 */ } }
}
{
  const r = $('#edResizer'), side = document.querySelector('#fileModal .edside');
  if (r && side) {
    let saved = 0;
    try { saved = Number(localStorage.getItem(EDSIDE.key)) || 0; } catch (e) { /* 同上 */ }
    edSideApply(saved || EDSIDE.def, false);
    let drag = null;
    r.addEventListener('pointerdown', (e) => {
      if (e.button !== 0) return;
      e.preventDefault();
      drag = { x: e.clientX, w: side.getBoundingClientRect().width };
      try { r.setPointerCapture(e.pointerId); } catch (err) { /* 老浏览器没有指针捕获也能拖 */ }
      r.classList.add('on');
    });
    r.addEventListener('pointermove', (e) => {
      if (!drag) return;
      edSideApply(drag.w + e.clientX - drag.x, false);
    });
    const end = (e) => {
      if (!drag) return;
      drag = null;
      r.classList.remove('on');
      try { r.releasePointerCapture(e.pointerId); } catch (err) { /* 已释放 */ }
      edSideApply(EDSIDE.w, true);          // 松手才写本地，拖动过程不刷 localStorage
    };
    r.addEventListener('pointerup', end);
    r.addEventListener('pointercancel', end);
    r.addEventListener('dblclick', () => edSideApply(EDSIDE.def, true));
    r.addEventListener('keydown', (e) => {
      const step = e.shiftKey ? 48 : 16;
      if (e.key === 'ArrowLeft') { e.preventDefault(); edSideApply(EDSIDE.w - step, true); }
      else if (e.key === 'ArrowRight') { e.preventDefault(); edSideApply(EDSIDE.w + step, true); }
      else if (e.key === 'Home') { e.preventDefault(); edSideApply(EDSIDE.def, true); }
    });
    window.addEventListener('resize', () => edSideApply(EDSIDE.w, false));  // 窗口变窄时夹回可用宽度
  }
}

/**
 * 把当前文件在左栏目录树里定位出来：逐级展开它的所有父目录，滚到这一行，并短暂高亮。
 *
 * <p>不是「按文件名搜一下」：用户要的是展开到它在树里的位置，所以每一级都拿完整路径跟
 * {@code data-d} 对，只展开真正的那一条父链；别处的同名文件不会被当成它。
 * 哪一级对不上就把原因写进左栏头上那句小字，不静默什么都不发生。
 */
async function edLocateCurrent() {
  const t = edCur();
  if (!t) { edSideSay('没有打开的文件', '先从搜索或左栏打开一个文件，再来定位'); return; }
  const root = gsDir();
  if (!root) { edSideSay('还没选工作区', '先在「工作台」或「会话」页选一个目录，左栏才有可定位的树'); return; }
  // 正按文件名找的时候左栏是一份命中名单，先清空并等目录树真正回来，再逐级展开
  if ($('#edTreeQ').value.trim()) {
    $('#edTreeQ').value = '';
    clearTimeout(EDT.timer);
    await edTreeSearch('');
  }
  if (EDT.root !== root || !$('#edTree').children.length) await edTreeLoad(true);
  const rootSlash = String(root).replace(/\\/g, '/').replace(/\/+$/, '');
  const pSlash = String(t.path).replace(/\\/g, '/');
  // 包内条目是 JarLens 的伪路径 <jar 绝对路径>!/<条目名>：jar 本体可能在工作区里（要顺树展开它），
  // 也可能是 pom 依赖清单里的本地仓库 jar（本来就不在这棵树下面，说清该怎么找）。
  const bang = pSlash.lastIndexOf('!/');
  const jarPath = bang > 0 ? pSlash.slice(0, bang) : '';
  if (pSlash.toLowerCase() === rootSlash.toLowerCase()
    || !pSlash.toLowerCase().startsWith((rootSlash + '/').toLowerCase())) {
    if (jarPath) {
      edSideSay('这个类在依赖包里', '它来自 ' + jarPath + '，不在当前工作区 ' + root
        + ' 下面。要在树里找到它：先展开引用它的 pom.xml 的「Maven 依赖」，再点里面的 jar 与目录。');
    } else {
      edSideSay('不在这个工作区树里', t.path + ' 不在当前工作区 ' + root + ' 下面，左栏这棵树里没有它');
    }
    return;
  }
  const segs = pSlash.slice(rootSlash.length + 1).split('/').filter(Boolean);
  if (!segs.length) { edSideSay('路径不对', t.path); return; }
  let box = $('#edTree'), cur = rootSlash;
  // 逐级展开走 quiet（一次批量操作不该每级都重画全树按钮），所以**收尾必须补一次 expSync()**：
  // 否则祖先行的「展开全部／收起全部」图标还停在展开前那一态，看着像这一层没摊开。
  try {
    for (const seg of segs.slice(0, -1)) {
      cur = cur + '/' + seg;
      // 包内路径那一段写成 xxx.jar!（JarLens 用 !/ 分隔），但树里包文件行的 data-d 是不带 ! 的盘上
      // 路径，而且它是 .file.jarfile 不是 .dir——probe 只在这一步剥掉 ! 用来找行，cur 仍保留它给下一层
      // 拼包内伪路径；包文件行同样能展开（点开就是包内条目），所以两种行都算。
      const probe = cur.endsWith('!') ? cur.slice(0, -1) : cur;
      const row = [...box.children].find(x => x.classList && x.classList.contains('fsn')
        && (x.classList.contains('dir') || x.classList.contains('jarfile'))
        && samePath(x.dataset.d, probe));
      if (!row) {
        edSideSay('树里没有这一级', '没在 ' + probe + ' 这一层找到目录行（可能这一层超过后端一次 400 条的列出上限，或它被额外排除挡掉了）');
        return;
      }
      treeSetOpen(row, true, true);
      await treeEnsure(row, edKidsLoad);
      const kids = treeKidsOf(row);
      if (!kids) { edSideSay('这一级没展开', probe); return; }
      box = kids;
    }
  } finally {
    expSync();
  }
  const fileRow = [...box.children].find(x => x.classList && x.classList.contains('fsn')
    && x.classList.contains('file') && samePath(x.dataset.f, t.path));
  if (!fileRow) {
    edSideSay('树里没有这个文件', '父目录已经展开，但这一层没有 ' + baseName(t.path)
      + '（可能这一层超过 400 条列出上限，或它被额外排除挡掉了）');
    return;
  }
  // 只滚左栏这个容器：拿可见框比一次，别用 scrollIntoView 把整页/弹层一起带着跳
  const sc = $('#edTree'), rr = fileRow.getBoundingClientRect(), cr = sc.getBoundingClientRect();
  if (rr.top < cr.top || rr.bottom > cr.bottom) {
    sc.scrollTop += rr.top - cr.top - Math.max(0, (cr.height - rr.height) / 2);
  }
  $$('#edTree .edlocate').forEach(x => x.classList.remove('edlocate'));
  fileRow.classList.add('edlocate');
  clearTimeout(EDT.locTimer);
  EDT.locTimer = setTimeout(() => fileRow.classList.remove('edlocate'), 2400);
  edSideSay('已定位 ' + baseName(t.path), t.path);
}
$('#edTreeQ').oninput = () => {
  clearTimeout(EDT.timer);
  const q = $('#edTreeQ').value.trim();
  EDT.timer = setTimeout(() => edTreeSearch(q), 260);
};
$('#edTreeQ').onkeydown = (e) => {
  if (e.key !== 'Escape') return;
  e.preventDefault();
  e.stopPropagation();                 // 不然会顺手把整个编辑层关掉
  $('#edTreeQ').value = '';
  clearTimeout(EDT.timer);
  edTreeSearch('');
};

async function edOpen(p, line) {
  p = String(p || '').trim();
  if (!p) return;
  edMemLoad();
  let t = edTabOf(p);
  if (!t) { t = edNew(p); ED.tabs.push(t); }
  // 换页之前先把眼下这一页看到哪儿、光标在哪儿记下来；切回来再放回去（见 edRestoreView）。
  if (ED.active !== p) { edStashView(); t.restore = true; }
  t.jump = Number(line) || 0;
  ED.active = p;
  gsDropHide();
  // 编辑器里那条结果栏也一样收：点开一条命中后它还摊在正文上，用户要的是"打开就看文件"。
  // 要再挑另一处，在查找框里敲一下/回车就重新列（走的还是同一个 gsRun）。
  $('#edRes').hidden = true;
  edDefHide();
  // 第二十九批：这里原来还有一句「把顶栏全局搜索的字抄进编辑器这条搜索框」。
  // 抄过去有两个毛病：顶栏那条是「在整个工作区里搜」，文件头这条是「在这个工作区里继续搜」，
  // 两个框各管各的，抄过来等于把上一处的关键字塞进这一处；而且从编辑器自己的结果点开时，
  // 顶栏残留的旧字还会盖掉用户刚敲的那一份。现在不抄了——顶栏的字留在顶栏，
  // 文件头这条框里要么是空的，要么是用户自己敲的。
  edSetSt('', '');
  // 历史弹层（第六十五批补④，用户纠正）：打开文件**不关**它——看历史→开文件→再看其它文件的历史
  // 是连续动作，关了就得重新点。树重画会让锚点行脱离文档、弹层飘到正文上，改由 histReanchor
  // 在重画完成后把弹层贴回新树里同一路径的那一行（找不到那一层才收起）。
  showModal($('#fileModal'));
  edResSessPaint();   // 打开文件时把「按会话号看结果」定位到当前会话，会话号直接写出来
  // 浮窗/分屏：按用户选的摆放方式套用（悬浮还原上次拖到的位置大小；分屏贴侧边并让主页面让位），
  // 同时把收起竖条收掉——从搜索或树里点开文件＝点名要看它，那条「还开着」的竖条就不该再挂着。
  EDOCK.min = false;
  edModeApply();
  edDockPaint();
  // 内核只在第一次打开编辑器时取（预热没完成就等这一下）；取不到就按旧文本框画，原因写进提示条
  if (edEngineWant() === 'cm') await cmEnsure();
  edSideApply(EDSIDE.w, false);   // 弹层这一刻才有真实宽度：把记住的左栏宽度再夹进可用范围
  edTreeEnter();     // 左栏目录树跟着当前工作区走；超过 FS_FRESH_MS 的那一份只当「先画着看」，随即后台重拉（见 edTreeEnter）
  const er = $('#edRecent'); if (er) er.hidden = false;   // 编辑弹层开着，「最近关闭」就有了意义
  if (t.loaded || t.err) { edPaint(); edMemSave(); if (t.loaded && t.diskCheck) edDiskCheck(t); }
  else await edLoad(t);
  if (ED.active === p) edMemSave();
}

async function edLoad(t) {
  t.loading = true; t.err = ''; t.conflict = false;
  t.diskNote = ''; t.diskCheck = false;   // 这一页重新读盘了，「盘上又被动过」那一问就此了结
  // 重新读盘＝换了一份正文：CM 那一份状态（含撤销历史）跟着作废，下一次画的时候按新正文重建
  t.cmState = null; t.cmLang = '';
  edSemInvalidate(t);   // 语义层缓存（诊断/悬停）一起作废，回来时按新正文重查
  edPaint();
  let r;
  try { r = await jget('/api/fs/read?path=' + encodeURIComponent(t.path)); }
  catch (e) { r = { error: '读取请求失败：' + ((e && e.message) || e) }; }
  t.loading = false;
  // 图片文件（第六十五批）：后端按头部字节判了二进制，但扩展名是图片——不进错误分支，
  // 直接转预览视图：<img> 走 /api/fs/raw 原样输出（不经过 fsRead 的正文通道）。
  if (r && r.image) {
    t.loaded = true; t.image = true; t.text = ''; t.orig = ''; t.view = 'img';
    t.meta = { size: r.size || 0, chars: 0, editable: false, eol: '', charset: '', mtime: r.mtime || 0 };
    if (ED.active === t.path) edPaint();
    return;
  }
  if (!r || r.error) {
    t.loaded = false;
    t.err = (r && r.error) || '后端没给原因';
    t.meta = r || null;
    // 点开的这一行磁盘上已经没有了＝名单那份是旧的：当场把它作废、按最新的重画。
    // 不接这一句，用户会对着同一行连点几次「文件不存在」（2026-11-02 实测连报三次），
    // 每次都只看到报错，看不出清单/树里那条已经该消失了。
    if (/不存在|没有这个文件/.test(t.err)) fsInvalidate();
  } else {
    t.loaded = true;
    // 页签正文只留一个字符空间：textarea 按 HTML 规范会把 \r\n（和单个 \r）归成 \n，
    // 所以这里存进去的那份也先归一。不归一的后果是「拿带 \r 的那份算，用到不带 \r 的那份上」——
    // 查找命中的下标每处差一个回车符（CRLF 文件实测：亮在第 44 行、关键字在 43 行），
    // 「已改几行」更是改一个字就报整本。行尾怎么回盘不归这里管：后端 encode() 按原文件补回来，
    // 底部药丸念的仍是原文件那一套（行尾 CRLF）。
    t.text = edPlain(r.content);
    t.orig = t.text;
    t.meta = { size: r.size, chars: r.chars, mtime: r.mtime, charset: r.charset, bom: !!r.bom,
      eol: r.eol, editable: r.editable !== false, truncated: !!r.truncated,
      decompiled: !!r.decompiled, engine: r.engine || '', engineNote: r.engineNote || '' };
    t.note = r.note || r.editNote || '';
    // 重新读盘就是新的一份正文，上一回「找定义跳过来」的回执不再成立
    t.defNote = '';
    // 反编译页签走编辑视图（CM6 只读：行号/着色/文内查找/找定义全可用，保存按钮由 meta.editable=false 禁掉，
    // 后端 fs/save 对 .class 一律拒写）；其余只读文件照旧走原来的 src 视图，口径不变。
    // 反编译页签走编辑视图（CM6 只读：行号/着色/文内查找/找定义全可用，保存按钮由 meta.editable=false 禁掉，
    // 后端 fs/save 对 .class 一律拒写）；其余只读文件照旧走原来的 src 视图，口径不变。
    // md（第六十六批改回，用户点单「md 打开默认看渲染的」）：默认渲染视图，「查看原文」一键进编辑，
    // 编辑态还有「分栏」边改边看（此前六十五批曾默认编辑——用户用下来以看文档为主，改回渲染默认）。
    // csv/tsv 仍默认表格视图。
    t.view = !t.meta.editable ? (t.meta.decompiled ? 'edit' : 'src')
      : (t.md ? 'md' : (t.tbl ? 'tbl' : 'edit'));
    fileCtx.rendered = t.view === 'md';
  }
  edSemInvalidate(t);   // 新正文到了：语义层（诊断/悬停缓存与在途请求）整套作废，重画时按新正文重查
  if (ED.active === t.path) edPaint();
}

/** 盘可能被动过的这一刻起，每个页签按自己的口径处理（fsInvalidate 的唯一失效口带上的第三处）：
 *  ①没未保存改动的页签——缓存的正文只是旧的一份，直接作废，下一次点开必然现读盘；
 *    正看着的那一页当场重读（自动加载最新，不用用户去点「重读磁盘版」）；
 *  ②有未保存改动的页签——正文一个字不动（那是用户敲的，不许悄悄换），挂 diskCheck：
 *    落到这一页时悄悄核一次 mtime，真被动过就恒显一行说明，出路仍是现成的「重读磁盘版／保存」。
 *  正在读盘的页签不碰（它回来就是新的）；错误态的页签只清错、不自动重读——
 *  免得「文件不存在」那条自己转圈重试。 */
function edStaleTabs() {
  const modalOn = !$('#fileModal').hidden;
  ED.tabs.forEach(t => {
    if (t.loading) return;
    if (t.loaded && t.text !== t.orig) {
      t.diskCheck = true;
      if (modalOn && t.path === ED.active) edDiskCheck(t);
      return;
    }
    const wasLoaded = t.loaded;
    t.loaded = false; t.err = ''; t.diskNote = '';
    if (wasLoaded && modalOn && t.path === ED.active) {
      edStashView(); t.restore = true;
      edLoad(t);
    }
  });
}
/** 悄悄核一次盘：只问 mtime 那件事（读回来的正文不采用），没读到就不说话，页签维持原样。 */
async function edDiskCheck(t) {
  if (t.diskChecking) return;
  t.diskChecking = true;
  const before = t.meta && t.meta.mtime;
  let r;
  try { r = await jget('/api/fs/read?path=' + encodeURIComponent(t.path)); }
  catch (e) { r = null; }
  t.diskChecking = false;
  if (!r || r.error) return;
  t.diskCheck = false;
  if (r.mtime === before) return;
  t.diskNote = '这个文件在你这一页读出来之后又被盘上动过（任务或别处写的）。你这里还有没保存的改动，正文没给你换：'
    + '要看盘上那一版点顶上「重读磁盘版」（会丢掉你这些没保存的改动）；要保住你这一版点「保存」（盖掉盘上那份）。';
  if (ED.active === t.path) edPaint();
}

/** 离开当前页前，把「看到哪儿、光标在哪儿」记在这一页自己身上。
 *  只记编辑视图：渲染 / 源码视图没有编辑框，切回来由 edPaint 重建。 */
function edStashView() {
  const t = edCur();
  if (!t || !t.loaded || t.view !== 'edit') return;
  if ($('#edWrap').hidden) return;
  const v = EDCM.view;
  if (v && EDCM.tab === t.path && !$('#edCm').hidden) {
    const a = v.state.selection.main;
    t.scrollTop = v.scrollDOM.scrollTop;
    t.scrollLeft = v.scrollDOM.scrollLeft;
    t.selStart = a.anchor;
    t.selEnd = a.head;
    t.selDir = a.head < a.anchor ? 'backward' : (a.head > a.anchor ? 'forward' : 'none');
    return;
  }
  const ta = $('#edText');
  if (!ta) return;
  t.scrollTop = ta.scrollTop;
  t.scrollLeft = ta.scrollLeft;
  t.selStart = ta.selectionStart;
  t.selEnd = ta.selectionEnd;
  t.selDir = ta.selectionDirection || 'none';
}

/** 切回某一页时把上次的位置放回去。换页时 textarea 会重设 value（滚动归零），所以必须显式恢复；
 *  光标也一起放回去——找定义跳出去再点回来，看的还是原来那一行。 */
function edRestoreView(t) {
  const v = EDCM.view;
  if (v && EDCM.tab === t.path && !$('#edCm').hidden) {
    const max = v.state.doc.length;
    if (Number.isInteger(t.selStart)) {
      const s = Math.min(Math.max(0, t.selStart), max);
      const e = Math.min(Math.max(s, t.selEnd == null ? s : t.selEnd), max);
      v.dispatch({ selection: { anchor: s, head: e } });
    }
    const top = Number(t.scrollTop) || 0, left = Number(t.scrollLeft) || 0;
    v.scrollDOM.scrollTop = top;
    v.scrollDOM.scrollLeft = left;
    // 与 edCmShow 同一条：刚换页时行高还没量完，下一帧再放一次（用户可能已经又切走了，先核对）
    edScrollRestoreSoon(v, top, left, t.path);
    edCmCursor(v.state);
    return;
  }
  const ta = $('#edText');
  if (!ta) return;
  ta.scrollTop = Number(t.scrollTop) || 0;
  ta.scrollLeft = Number(t.scrollLeft) || 0;
  const max = ta.value.length;
  if (Number.isInteger(t.selStart)) {
    const s = Math.min(Math.max(0, t.selStart), max);
    const e = Math.min(Math.max(s, t.selEnd == null ? s : t.selEnd), max);
    try { ta.setSelectionRange(s, e, t.selDir || 'none'); }
    catch (err) { /* 个别只读态不允许设选区；滚动位置照旧恢复 */ }
  }
  edGutter();
  // edGutter 会把底栏写成「共 N 行」；这一页有光标时仍念出行列（与点一下编辑框同一口径）
  const cur = ta.value.slice(0, ta.selectionStart).split('\n');
  $('#edPos').textContent = `行${cur.length} 列${cur[cur.length - 1].length + 1}`;
}

/** 正文的统一字符空间：行尾一律归成 \n，跟编辑框交出来的那份对齐（行尾本身由后端按原文件补）。 */
function edPlain(s) {
  return String(s == null ? '' : s).replace(/\r\n?/g, '\n');
}

/** 改了行级几行：去掉首尾相同的行，剩下那段的最大长度。不是字符级差异，界面上把口径写在悬停里。 */
function edChangedLines(a, b) {
  if (a === b) return 0;
  const x = a.split('\n'), y = b.split('\n');
  let i = 0;
  while (i < x.length && i < y.length && x[i] === y[i]) i++;
  let j = 0;
  while (j < x.length - i && j < y.length - i && x[x.length - 1 - j] === y[y.length - 1 - j]) j++;
  return Math.max(x.length - i - j, y.length - i - j);
}

function edPaintTabs() {
  $('#edTabs').innerHTML = ED.tabs.map(t => {
    const dirty = t.loaded && t.text !== t.orig;
    const on = t.path === ED.active;
    return `<span class="edtab${on ? ' on' : ''}">`
      + `<span class="nm" data-ed="${escA(t.path)}" title="${escA(t.path)}${dirty ? ' · 有没保存的改动' : ''}">`
      + esc(t.name) + (dirty ? '<b class="dot"> ●</b>' : '') + '</span>'
      + `<button class="x" data-edx="${escA(t.path)}" title="关掉这一页${dirty ? '（有没保存的改动，会先问一句）' : ''}">×</button></span>`;
  }).join('');
  // 打开/切换到哪个文件，那一枚标签页就自己滚进可视区（第六十四批，用户点单）：
  // 开满一排后新开的、以及点左边远处的页签，不再要人横向拖滚动条去找。
  // block:'nearest' 不动纵向（这层不纵向滚），inline:'nearest' 只把需要的那一枚带进视野、不硬居中。
  // 第七十批改：标签栏不再滚动（overflow hidden + 页签自动收窄），scrollIntoView 只在
  // 有真实溢出时把当前页签带进视野——页签被裁看不见时靠最右「▼」列表兜底。
  const onTab = $('#edTabs .edtab.on');
  if (onTab) onTab.scrollIntoView({ block: 'nearest', inline: 'nearest' });
  const tl = $('#edTabList');
  if (tl) tl.hidden = !ED.tabs.length;
  // 被裁掉看不见的页签名单（第七十批补，用户点单「▼ 只列不在 tab 页里的」）：
  // 滚到当前页之后，凡超出标签栏视野的页签记进 ED.clipped——▼ 弹层只列这些，
  // 已经在栏里显示的不重复出现。tab 全放得下时 ED.clipped 为空，点 ▼ 只提示一句。
  const wr = $('#edTabs').getBoundingClientRect();
  ED.clipped = ED.tabs.filter(t => {
    const el = [...$('#edTabs').querySelectorAll('.edtab .nm')].find(nm => nm.dataset.ed === t.path);
    if (!el) return false;
    const r = el.getBoundingClientRect();
    return r.left < wr.left - 1 || r.right > wr.right + 1;
  }).map(t => t.path);
  // 标签页一变，右下角那条胶囊和「带代码发任务」面板的计数/可选性都得跟着报实数：
  // 这两个都是随窗口显隐与编辑走的状态，收在同一个重绘出口里才不会漏（edDockPaint 没收起时直接返回，不额外画）。
  edDockPaint();
  edAskPaint();
}
/* 全部打开文件的列表（第七十批，用户点单「类 IDEA」）：最右那枚「▼」点开，列出每一页，
 * 当前页带 ● 标记，点一条就切过去。用右键菜单那一层承载（可键盘、Esc 关、风格统一）。 */
$('#edTabList').onclick = (e) => {
  // 只列被裁掉看不见的页签（第七十批补④改，用户点单「▼ 只列不在 tab 页里的」）：
  // edPaintTabs/滚动定位后算出的 ED.clipped 就是名单——已经看得见的不再重复出现。
  const clipped = ED.clipped || [];
  if (!clipped.length) { ahSay('当前打开的文件都在标签栏里放得下（需要找没显示的再点）。'); return; }
  ctxMenuShow(clipped.map(p => {
    const t = edTabOf(p);
    const dirty = t && t.loaded && t.text !== t.orig;
    const active = p === ED.active;
    return {
      label: (active ? '● ' : '　 ') + (t ? t.name : baseName(p)) + (dirty ? ' ●' : ''),
      title: p + (dirty ? '（有没保存的改动）' : ''),
      run: () => edOpen(p, 0),
    };
  }), e.clientX, e.clientY, { dark: true });
};

/** 头部那一行**只有文件名**，一个字都不多（用户点名两回：整条路径太长、连大小和字符数也不要占这一行）。
 *  完整绝对路径与「多少 KB / 多少字符」都收进悬停话里，一个字不缺；点这一行复制的也只是文件名——
 *  整条路径有右边那颗按钮，两处做同一件事就是把按钮摆成摆设。
 *  「读取中／没读到」是状态，不是尺寸，仍然留在这行上（没读到的时候光看文件名分不出好坏）。 */
function edPathPaint(t) {
  const el = $('#filePath');
  if (!t) { el.textContent = ''; el.title = ''; el.classList.remove('haspath'); return; }
  const size = t.loaded ? `${(t.meta.size / 1024).toFixed(1)} KB · ${t.meta.chars} 字符`
    : (t.loading ? '读取中…' : '没读到');
  el.textContent = baseName(t.path) + (t.loaded ? '' : `（${size}）`);
  el.title = t.path + '\n' + size
    + '\n点这一行＝只复制文件名；整条绝对路径点右边「复制完整路径」那颗（悬停看到的这份就是完整路径）';
  el.classList.add('haspath');
}

function edPaint() {
  edPaintTabs();
  edTreeMarkOpen();
  mdPrevSync();
  const t = edCur();
  edEnginePaint();
  edLocateSync();
  edFoldSync();
  edRailSoon();          // 切页/换视图：标尺按这一页重算（隐藏与否由 edRailPaint 自己判）
  const note = $('#fileNote'), body = $('#fileBody'), wrap = $('#edWrap');
  if (!t) {
    edPathPaint(null);
    fileCtx.path = ''; fileCtx.text = ''; fileCtx.md = false;
    wrap.hidden = true; body.hidden = false;
    // 空态（用户点名：窗口可以在没有任何文件时打开，也能自己再去开文件）：
    // 不再只给一行「没有打开的文件」，而是摆明当前工作区，并给「显示目录树并搜索」与「最近关闭」两个入口。
    const wd = gsDir() || '';
    body.innerHTML = `<div class="edempty">
      <div class="edempty-hd">还没有打开文件</div>
      <div class="edempty-tip">在左边目录树里双击文件就能打开；也可以按文件名搜一整个工作区。关闭最后一个标签不会关掉这扇窗口，要关闭请点右上角的 ✕。</div>
      <div class="edempty-acts">
        <button type="button" class="primary mini" data-ed-empty="tree">显示目录树并搜索文件</button>
        <button type="button" class="ghost mini" data-ed-empty="recent">最近关闭…</button>
      </div>
      <div class="edempty-ws">${wd ? '当前工作区：' + esc(wd) : '还没有选择工作区：先在主页面选一个工作区，再回来打开文件'}</div>
    </div>`;
    body.querySelectorAll('[data-ed-empty]').forEach(b => {
      b.onclick = (ev) => {
        const what = b.dataset.edEmpty;
        if (what === 'tree') edEmptyTree();
        else if (what === 'recent') edRecentMenu(ev.clientX, ev.clientY);
      };
    });
    note.hidden = true;
    edFoot(null);
    edSemPaint(null);
    return;
  }
  fileCtx.path = t.path;
  fileCtx.md = t.md;
  edPathPaint(t);
  // 「查看渲染／查看原文」按钮（第六十六批图标化）：icon 恒 👁，当前态写 title
  $('#fileMd').hidden = !((t.md || t.tbl) && t.loaded);
  $('#fileMd').title = t.md
    ? (t.view === 'md' ? '👁 当前是渲染视图，点一下进可编辑原文' : '👁 当前是原文编辑，点一下看渲染效果')
    : (t.view === 'tbl' ? '👁 当前是表格化预览，点一下进可编辑原文' : '👁 当前是原文编辑，点一下看表格化预览');
  // 内核没加载成功就当场说明并保留旧文本框可用，不出现「打开是空白、也没人解释」
  t.cmNote = edEngineWant() === 'cm' && !EDCM.ok
    ? 'CodeMirror 6 没加载成功（' + (EDCM.err || '原因未知') + '），这一次用旧文本框；点「内核：CM6（未加载）」可重试。'
    : '';
  const why = t.err || [t.diskNote, t.note, t.defNote, t.cmNote].filter(Boolean).join('　');
  note.hidden = !why;
  if (why) { note.className = 'box ' + (t.err ? 'err' : (t.diskNote ? 'warn' : 'info')); note.textContent = why; }
  const editing = t.loaded && t.view === 'edit';
  wrap.hidden = !editing;
  body.hidden = editing;
  if (editing) {
    const useCm = edCMOn() && edCmShow(t);
    if (!useCm) {
      edCmHide();
      const ta = $('#edText');
      if (ta.value !== t.text) ta.value = t.text;
    }
    fileCtx.text = t.text;
    edGutter();
    // 行尾徽标：CM 挂着才问（旧文本框没有语法树，认不出哪些是声明）。同一页同一份声明清单只问一次。
    if (useCm) edLensSoon(t, 60);
    if (t.jump) {
      const line = t.jump;
      t.jump = 0; t.restore = false;
      edJumpLine(t, line);
    } else if (t.restore) {
      // 刚切回这一页：放回上次的滚动与光标（找定义跳转那一档优先，见上）
      t.restore = false;
      edRestoreView(t);
    }
  } else {
    fileCtx.text = t.loaded ? t.text : '';
    fileCtx.rendered = t.view === 'md';
    if (t.loading) body.innerHTML = '<div class="muted">读取中…</div>';
    else if (!t.loaded) body.innerHTML = `<div class="box err">${esc(t.err || '没读到内容')}`
      + `<div class="hint">完整路径：<code>${esc(t.path)}</code>——可点上面「复制完整路径」，用自己的编辑器打开；或按上面「重读」再试一次。</div></div>`;
    else if (t.view === 'md') body.innerHTML = `<div class="md">${mdToHtml(t.text)}</div>`;
    else if (t.view === 'img') body.innerHTML = `<div class="imgprev">
        <img src="${escA(hubUrl('/api/fs/raw?path=' + encodeURIComponent(t.path)))}"
          alt="${escA(t.name)}" title="${escA(t.path)}（图片预览，只读）">
        <div class="hint">图片预览（只读）：${esc(t.path)} · ${fmtSize(t.meta && t.meta.size)}</div></div>`;
    else if (t.view === 'tbl') body.innerHTML = tblHtml(t.text, t.path);
    else body.innerHTML = `<pre class="filesrc">${esc(t.text)}</pre>`;
    if (t.jump && !t.loading) {
      note.hidden = false;
      note.className = 'box info';
      note.textContent = `这一页点开的是第 ${t.jump} 行；当前不是编辑视图，行号跳不过去，可用 Ctrl+F 查找定位。`;
      t.jump = 0;
    }
  }
  edFoot(t);
  edSemPaint(t);
  edRepOnRepaint();
}

/** 行号槽：与编辑区同一套字号行高，跟着竖向滚动走。 */
function edGutter() {
  const t = edCur();
  // CM 自己画行号；这里只把底栏那句「共 N 行」补上（光标行列由 onCursor 念）
  if (t && EDCM.view && EDCM.tab === t.path && !$('#edCm').hidden) {
    $('#edPos').textContent = `${EDCM.view.state.doc.lines} 行`;
    return;
  }
  const ta = $('#edText'), g = $('#edGut');
  const n = ta.value.split('\n').length;
  const arr = new Array(n);
  for (let i = 0; i < n; i++) arr[i] = i + 1;
  g.textContent = arr.join('\n');
  g.scrollTop = ta.scrollTop;
  $('#edPos').textContent = `${n} 行`;
}

/** 底部那三个药丸：编码口径、改动行数、上一次保存的回执——都恒显，不靠悬停。 */
function edFoot(t) {
  const meta = $('#edMeta'), dirty = $('#edDirty'), save = $('#edSave');
  const asBtn = $('#edSaveAs'), reBtn = $('#edReload');
  if (!t || !t.loaded) {
    meta.className = 'pill readonly';
    meta.textContent = t ? (t.loading ? '读中…' : '没读到') : '未打开';
    meta.title = '这一份文件此刻的字符集、BOM 与行尾；保存前后都念同一套口径。';
    dirty.className = 'pill readonly';
    dirty.textContent = '✎0';
    dirty.title = '未改动——✎ 后面是已经改动的行数（改了几行是按行比对出来的：两边都先统一成同一种行尾再逐行比，所以 CRLF 文件的行尾本身不算改动，不是字符级差异）';
    save.disabled = true;
    const byBtn0 = $('#edByte'), cpBtn0 = $('#edCopy');
    if (byBtn0) byBtn0.hidden = true;
    if (cpBtn0) cpBtn0.hidden = true;
    asBtn.hidden = true; reBtn.hidden = true;
    return;
  }
  const m = t.meta;
  // 「复制内容」：有正文就露出来（只读的也能复制——看不了改动不代表不能拿走原文）
  const cpBtn = $('#edCopy');
  if (cpBtn) cpBtn.hidden = !t.loaded;
  // 着色是哪一种、有没有因为文件太大而关掉，跟编码一样属于「这一页现在是什么状态」，恒显在底栏
  const lang = edCMOn() && t.cmLang ? `·${t.cmLang}` : '';
  // 「看字节码 / 看反编译」切换钮：只在反编译页签上露出来（第五十七批）
  const byBtn = $('#edByte');
  if (byBtn) {
    byBtn.hidden = !m.decompiled;
    if (m.decompiled) byBtn.textContent = m.engine === 'javap' ? '看反编译' : '看字节码';
  }
  meta.className = 'pill' + (m.editable ? ' free' : ' readonly');
  meta.textContent = m.decompiled
    ? `反编译·${m.engine === 'javap' ? '字节码档' : '源码级'}·只读`
    : `${m.charset}${m.bom ? '+BOM' : ''}·${m.eol}${m.editable ? '' : '·只读'}${lang}`;
  meta.title = m.decompiled
    ? '这是反编译产物（' + (m.engineNote || m.engine) + '）：由字节码重建，不是源码；保存被禁用，改动请回到 .java 源码。内部类在旁边的同名 $XXX.class 里。'
    : (m.editable
    ? '保存会按这一套原样写回（字符集、BOM、行尾都不换）。'
    : ('这个文件从界面里只能看不能写。原因：' + (t.note || '后端没给原因')))
    + (lang ? '　当前语法着色：' + t.cmLang + '（CodeMirror 6；点右上「内核」可切回文本框）。' : '');
  const n = edChangedLines(t.orig, t.text);
  dirty.className = 'pill' + (n ? ' write' : ' readonly');
  dirty.textContent = `✎${n}`;
  dirty.title = (n ? `已改 ${n} 行` : '未改动')
    + '——✎ 后面是已经改动的行数（改了几行是按行比对出来的：两边都先统一成同一种行尾再逐行比，所以 CRLF 文件的行尾本身不算改动，不是字符级差异）';
  save.disabled = n === 0 || !m.editable || t.saving;
  asBtn.hidden = !(t.conflict || (!m.editable && n > 0));
  reBtn.hidden = !t.conflict;
}

function edSetSt(text, cls) {
  const st = $('#edSaveSt');
  st.textContent = text;
  st.title = text;
  st.className = 'pill' + (cls ? ' ' + cls : '');
  st.hidden = !text;
}

/** 跳到第 line 行：把光标与选择放到那一行开头，再把它滚到视口中间。 */
function edJumpLine(t, line) {
  if ($('#edWrap').hidden) return;
  edScrollRestoreCancel();      // 跳行的滚动位置在这一句之后说了算，撤掉切页时排的那一次补放
  const v = EDCM.view;
  if (v && EDCM.tab === t.path && !$('#edCm').hidden) {
    const doc = v.state.doc;
    const idx = Math.min(Math.max(1, line), doc.lines);
    const ln = doc.line(idx);
    // 选中这一行的正文（两头空白不进选区）：跳过来就能直接改，不用再按 Home/End
    const lead = (ln.text.match(/^\s*/) || [''])[0].length;
    const end = ln.text.replace(/\s+$/, '').length;
    const from = ln.from + Math.min(lead, end), to = ln.from + Math.max(lead, end);
    v.dispatch({ selection: { anchor: from, head: to }, effects: AHCM.EditorView.scrollIntoView(from, { y: 'center' }) });
    v.focus();
    $('#edPos').textContent = `行${idx}/${doc.lines}`;
    return;
  }
  const ta = $('#edText');
  if (!ta) return;
  const arr = ta.value.split('\n');
  const idx = Math.min(Math.max(1, line), arr.length) - 1;
  let pos = 0;
  for (let i = 0; i < idx; i++) pos += arr[i].length + 1;
  const lead = (arr[idx].match(/^\s*/) || [''])[0].length;
  const end = arr[idx].replace(/\s+$/, '').length;
  ta.focus();
  ta.setSelectionRange(pos + Math.min(lead, end), pos + Math.max(lead, end));
  const lh = parseFloat(getComputedStyle(ta).lineHeight) || 18.6;
  ta.scrollTop = Math.max(0, idx * lh - ta.clientHeight / 2);
  edGutter();
  $('#edPos').textContent = `行${idx + 1}/${arr.length}`;
}

/* ---------- 查找与替换弹层（第七十一批，用户点单「ctrl+f 弹框 + 批量替换」） ----------
   Ctrl+F 弹出（只在编辑器那一屏接管；别的页面照旧走浏览器自己的查找）。三种能力：
   ① 文内计数与跳转（下标口径都算在 t.text 上，两种内核通吃）；
   ② 文内「替换此处 / 全部替换」——只改编辑框里的正文：CM 走一次 dispatch（Ctrl+Z 一步整批退回），
      旧文本框改 value 后补发一次 input 事件，让既有的 oninput 把 dirty/行号/计数全部走一遍；
      落盘仍然走 Ctrl+S，跟手改没有两样，不给批量替换开后门；
   ③ 跨文件批量（下半，默认收起）：按当前工作区扫描 → 明细摊出来 → 再点一次确认才落盘。
      写盘在后端走 /api/fs/replace，每一份都过 fs/save 那四道门；开着且有未保存改动的页签
      由前端放进 exclude，后端碰都不碰。 */
const EDR = { hits: [], at: -1, bat: null, batSeq: 0, busy: false, arm: 0, anchor: null, lastSel: null };
let edRepTimer = 0;

/** 这一刻是 CM6 内核在当前页签上吗（与 edJumpLine 同一个判法）。 */
function edRepKernelOn(t) {
  const v = EDCM.view;
  return v && EDCM.tab === t.path && !$('#edCm').hidden;
}

/** 打开弹层：查找框预填当前选中的那一段（单行、不超 120 字才填，多行大段不给查找添乱）。 */
function edRepOpen() {
  EDR.anchor = null; EDR.lastSel = null;   // 每次打开都从此刻的光标位置重新起算
  const t = edCur();
  if (t && t.loaded) {
    let sel = '';
    if (edRepKernelOn(t)) {
      const s = EDCM.view.state.selection.main;
      sel = EDCM.view.state.sliceDoc(s.from, s.to);
    } else {
      const ta = $('#edText');
      sel = ta.value.substring(ta.selectionStart, ta.selectionEnd);
    }
    if (sel && !sel.includes('\n') && sel.length <= 120) $('#repQ').value = sel;
  }
  $('#repBat').hidden = true;
  $('#repBatOut').innerHTML = '';
  $('#repBatGo').disabled = true;
  $('#repBatSt').textContent = '';
  EDR.bat = null; EDR.disarm();
  $('#repFile').textContent = t ? t.name : '（还没打开文件）';
  $('#repFile').title = t ? t.path : '';
  showModal($('#edRepModal'));
  edRepFloatClamp();          // 上次拖到哪儿就还摆哪儿；窗口变小了先夹回视口里
  edRepScan(false);
  $('#repQ').focus();
  $('#repQ').select();
}

/** 收弹层。编辑器整层收起/最小化时由 hideModal 的 fileModal 分支静默带上，不给用户多一道手续。 */
function edRepClose() { edRepRemember(); EDR.anchor = null; EDR.lastSel = null; hideModal($('#edRepModal')); }
function edRepQuietHide() { edRepRemember(); if (!$('#edRepModal').hidden) hideModal($('#edRepModal')); }

/* 查找替换弹层：非模态 + 可拖（用户点名）。
   根因跟编辑器那层一样：.modal 是一整屏遮罩，把框外每一寸点击都吃掉，查找时想顺手点一下正文都点不动。
   这一层改挂 .modal.float——遮罩透明、不接事件，只有框本身接事件；拖拽只改框自己的 left/top。
   拖开后编辑区照常能点、能改，弹层的查找字、命中、停在第几处一点不丢。 */
function edRepFloatClamp() {
  const box = $('#edRepModal .modal-box');
  if (!box || !box.classList.contains('pos')) return;
  const w = box.offsetWidth, h = box.offsetHeight, r = box.getBoundingClientRect();
  box.style.left = Math.round(Math.max(140 - w, Math.min(r.left, innerWidth - 140))) + 'px';
  box.style.top = Math.round(Math.max(0, Math.min(r.top, innerHeight - 40))) + 'px';
  if (h > innerHeight - 8) box.style.maxHeight = (innerHeight - 8) + 'px';
}
(function edRepFloatBind() {
  const box = $('#edRepModal .modal-box');
  const head = box && box.querySelector('.modal-head');
  if (!box || !head) return;
  const skip = (e) => e.target.closest('button, input, select, textarea, a, label');
  let drag = null;
  head.addEventListener('pointerdown', (e) => {
    if (e.button !== 0 || skip(e)) return;      // 标题里的关闭键、药丸各有自己的用途，只在空白/标题上按下来才拖
    const r = box.getBoundingClientRect();
    drag = { dx: e.clientX - r.left, dy: e.clientY - r.top, x0: e.clientX, y0: e.clientY, moved: false };
  });
  addEventListener('pointermove', (e) => {
    if (!drag) return;
    const w = box.offsetWidth, h = box.offsetHeight;
    if (!drag.moved) {
      if (Math.abs(e.clientX - drag.x0) < 4 && Math.abs(e.clientY - drag.y0) < 4) return;   // 手抖不算拖
      drag.moved = true;
      box.classList.add('pos', 'dragging');
      try { const s = getSelection(); if (s && s.rangeCount) s.removeAllRanges(); } catch (err) { /* 没有选区可清 */ }
    }
    const x = Math.max(140 - w, Math.min(e.clientX - drag.dx, innerWidth - 140));
    const y = Math.max(0, Math.min(e.clientY - drag.dy, innerHeight - 40));
    box.style.left = Math.round(x) + 'px';
    box.style.top = Math.round(y) + 'px';
    if (h > innerHeight - 8) box.style.maxHeight = (innerHeight - 8) + 'px';
    e.preventDefault();
  });
  const stop = () => { if (!drag) return; box.classList.remove('dragging'); drag = null; };
  addEventListener('pointerup', stop);
  addEventListener('pointercancel', stop);
})();

/** 把「再点一次确认」那档恢复原样：超时过了、换扫描了、执行完了，三个出口都走这一枚。 */
EDR.disarm = () => {
  if (EDR.arm) { clearTimeout(EDR.arm); EDR.arm = 0; }
  $('#repBatGo').textContent = '② 执行替换';
};

/** 正文被改（打字/程序替换）后弹层里的计数要跟：节流 120ms，与文内查找同一拍。
 *  keepAt=true：保留现在停的那处序号（位置可能整体平移，取就近），不打断用户正看的那一处。 */
function edRepScanSoon() {
  if (edRepTimer) return;
  edRepTimer = setTimeout(() => { edRepTimer = 0; if (!$('#edRepModal').hidden) edRepScan(false, true); }, 120);
}

/** 数当前这一页的命中。keepAt=true 时保留现在停的那一处序号；换查找字/换页签那两路不保留——
 *  要找的东西都变了，停在老序号上没有意义。 */
function edRepScan(go, keepAt) {
  const t = edCur(), pos = $('#repPos'), why = $('#repWhy');
  const keep = keepAt && EDR.at >= 0 ? EDR.at : -1;
  EDR.hits = []; EDR.at = -1;
  const editable = !!(t && t.meta && t.meta.editable);
  if (!t || !t.loaded) { pos.textContent = '共 0 处'; why.textContent = '先在标签页里打开一个文件再查找'; edRepPaintBtns(false, false); return; }
  if ($('#edWrap').hidden) {
    pos.textContent = '共 0 处';
    why.textContent = t.view === 'md' ? '渲染视图里没有可跳转的正文：点「查看原文」切到编辑区再找' : '这一份是图片/预览视图，没有可查找的正文';
    edRepPaintBtns(false, false); return;
  }
  const q = $('#repQ').value;
  if (!q) { pos.textContent = '共 0 处'; why.textContent = ''; edRepPaintBtns(editable, false); return; }
  const cs = $('#repCase').checked;
  const hay = cs ? t.text : t.text.toLowerCase(), needle = cs ? q : q.toLowerCase();
  for (let i = hay.indexOf(needle); i >= 0; i = hay.indexOf(needle, i + needle.length)) {
    EDR.hits.push([i, i + needle.length]);
    if (EDR.hits.length >= 5000) break;
  }
  if (keep >= 0 && EDR.hits.length) EDR.at = Math.min(keep, EDR.hits.length - 1);
  edRepPaintPos();
  why.textContent = EDR.hits.length ? '' : `这一页正文里没有「${q}」`;
  edRepPaintBtns(editable, EDR.hits.length > 0);
  if (go && EDR.hits.length) edRepStep(1, { keepFocus: true });   // 输入查找字时自动定位：焦点留在查找框，不抢到正文
}

function edRepPaintPos() {
  const n = EDR.hits.length;
  $('#repPos').textContent = n ? (EDR.at >= 0 ? `第 ${EDR.at + 1}/${n} 处 · 共 ${n} 处` : `共 ${n} 处`) : '共 0 处';
}

/** 四枚按钮的可用态：只读页签（GBK 往返失败、反编译产物那类）不给替换，查找照常。 */
function edRepPaintBtns(editable, hasHits) {
  $('#repOne').disabled = !editable || !hasHits;
  $('#repAll').disabled = !editable || !hasHits;
  $('#repPrev').disabled = !hasHits;
  $('#repNext').disabled = !hasHits;
}

/** 当前光标在正文里的字符下标：CM6 取活动端 head；旧文本框按选区方向取活动端。 */
function edRepCaretOff(t) {
  if (edRepKernelOn(t)) return EDCM.view.state.selection.main.head;
  const ta = $('#edText');
  if (!ta) return 0;
  return ta.selectionDirection === 'backward' ? (ta.selectionStart || 0) : (ta.selectionEnd || 0);
}

/** 当前选区的 [from, to] 字符下标（CM6 用 range 的 from/to；旧文本框用 selectionStart/End）。 */
function edRepSelRange(t) {
  if (edRepKernelOn(t)) {
    const s = EDCM.view.state.selection.main;
    return [s.from, s.to];
  }
  const ta = $('#edText');
  if (!ta) return [0, 0];
  const a = ta.selectionStart || 0, b = ta.selectionEnd || 0;
  return [Math.min(a, b), Math.max(a, b)];
}

function edRepStep(step, opts) {
  const t = edCur();
  if (!EDR.hits.length || !t || !t.loaded || $('#edWrap').hidden) { edRepPaintPos(); return; }
  const n = EDR.hits.length;
  const caret = edRepCaretOff(t);
  // 用户口径：从光标定位的位置开始查，查到末尾再从第一行接上（反向同理）。
  // 查找起点（EDR.anchor）在打开查找时记下；输入查找字连续自动定位时一直沿用这个起点，
  // 只有用户手动点了正文别处（当前选区不再是上次自动定位出来的那段）才换起点。
  const selRange = edRepSelRange(t);
  const lastSel = EDR.lastSel;
  const selIsAuto = !!(lastSel && selRange[0] === lastSel[0] && selRange[1] === lastSel[1]);
  if (!selIsAuto) EDR.anchor = caret;
  const anchor = EDR.anchor == null ? caret : EDR.anchor;
  const curHit = EDR.at >= 0 ? EDR.hits[EDR.at] : null;
  const onCur = !!(selIsAuto && curHit && caret >= curHit[0] && caret <= curHit[1]);
  if (step === 0 && EDR.at >= 0) {
    // 调用方已经指定停在第几处（替换后回显）：序号不动，只把它亮出来
  } else if (EDR.at < 0 || !onCur) {
    if (step < 0) {
      let idx = -1;
      for (let i = n - 1; i >= 0; i--) if (EDR.hits[i][0] < anchor) { idx = i; break; }
      EDR.at = idx >= 0 ? idx : n - 1;
    } else {
      let idx = -1;
      for (let i = 0; i < n; i++) if (EDR.hits[i][0] >= anchor) { idx = i; break; }
      EDR.at = idx >= 0 ? idx : 0;
    }
  } else {
    EDR.at = (EDR.at + step + n) % n;
  }
  edRepPaintPos();
  const h = EDR.hits[EDR.at];
  if (edRepKernelOn(t)) {
    const v = EDCM.view, doc = v.state.doc;
    const from = Math.min(Math.max(0, h[0]), doc.length), to = Math.min(Math.max(from, h[1]), doc.length);
    v.dispatch({ selection: { anchor: from, head: to }, effects: AHCM.EditorView.scrollIntoView(from, { y: 'center' }) });
    EDR.lastSel = [from, to];
    if (!(opts && opts.keepFocus)) v.focus();
    $('#edPos').textContent = `${doc.lineAt(from).number} 行`;
    return;
  }
  const ta = $('#edText');
  if (!(opts && opts.keepFocus)) ta.focus();
  ta.setSelectionRange(h[0], h[1]);
  EDR.lastSel = [h[0], h[1]];
  const before = ta.value.slice(0, h[0]).split('\n').length - 1;
  const lh = parseFloat(getComputedStyle(ta).lineHeight) || 18.6;
  ta.scrollTop = Math.max(0, before * lh - ta.clientHeight / 2);
  edGutter();
  $('#edPos').textContent = `${before + 1} 行`;
}

/** 把 ranges 里那些下标段一次性换掉。只动编辑框：CM 一次 dispatch（Ctrl+Z 一步全退），
 *  旧文本框改 value 后补发 input 事件——t.text/dirty/行号/文内查找计数全由既有的 oninput 接手。 */
function edRepApply(t, ranges, rep) {
  if (edRepKernelOn(t)) {
    EDCM.view.dispatch({ changes: ranges.map(r => ({ from: r[0], to: r[1], insert: rep })) });
    return;
  }
  const ta = $('#edText'), s = ta.value;
  let out = '', last = 0;
  for (const r of ranges) { out += s.slice(last, r[0]) + rep; last = r[1]; }
  out += s.slice(last);
  ta.value = out;
  ta.dispatchEvent(new Event('input'));
}

function edRepOne() {
  const t = edCur();
  if (!t || !t.loaded || !EDR.hits.length) return;
  if (!t.meta || !t.meta.editable) { $('#repWhy').textContent = '这一份是只读的，替换不了（原因见底部药丸）'; return; }
  const i = EDR.at >= 0 ? EDR.at : 0;
  edRepApply(t, [EDR.hits[i]], $('#repR').value);
  edRepScan(false);
  if (EDR.hits.length) {           // 换掉的那处没了，原来它后面那处顶到同一个序号上，直接停那儿
    EDR.at = Math.min(i, EDR.hits.length - 1);
    edRepPaintPos();
    edRepStep(0);
  }
  $('#repWhy').textContent = '已替换 1 处（还没落盘，Ctrl+S 保存）';
}

function edRepAll() {
  const t = edCur();
  if (!t || !t.loaded || !EDR.hits.length) return;
  if (!t.meta || !t.meta.editable) { $('#repWhy').textContent = '这一份是只读的，替换不了（原因见底部药丸）'; return; }
  if (EDR.hits.length >= 5000) { $('#repWhy').textContent = '命中超过 5000 处，先缩小查找字再全部替换'; return; }
  const n = EDR.hits.length, first = EDR.hits[0][0], rep = $('#repR').value;
  edRepApply(t, EDR.hits, rep);
  edRepScan(false);
  // 停在第一处替换的位置上，让用户一眼看到换成了什么（两种内核都选中这段新正文）
  if (edRepKernelOn(t)) {
    const v = EDCM.view;
    v.dispatch({ selection: { anchor: first, head: first + rep.length }, effects: AHCM.EditorView.scrollIntoView(first, { y: 'center' }) });
    EDR.lastSel = [first, first + rep.length];
    v.focus();
  } else {
    const ta = $('#edText');
    ta.setSelectionRange(first, first + rep.length);
    EDR.lastSel = [first, first + rep.length];
    const before = ta.value.slice(0, first).split('\n').length - 1;
    const lh = parseFloat(getComputedStyle(ta).lineHeight) || 18.6;
    ta.scrollTop = Math.max(0, before * lh - ta.clientHeight / 2);
    edGutter();
  }
  $('#repWhy').textContent = `已替换 ${n} 处（还没落盘，Ctrl+S 保存；Ctrl+Z 一步全退）`;
}

/* —— 跨文件那一档：扫描 → 看清单 → 再点一次确认才落盘（后端每份过 fs/save 四道门）—— */
function edRepBatToggle() {
  const b = $('#repBat');
  b.hidden = !b.hidden;
  if (!b.hidden) {
    $('#repBatDir').textContent = gsDir() || '（还没选工作区）';
    $('#repBatDir').title = gsDir() || '';
  }
}

/** 开着且有未保存改动的页签：盘上那份不能碰（界面端着新草稿）。扫描与执行各取一次，以执行那一刻为准。 */
function edRepBatDirty() {
  return ED.tabs.filter(t => t.loaded && !t.image && t.text !== t.orig).map(t => t.path);
}

async function edRepBatScan() {
  const dir = gsDir(), q = $('#repQ').value.trim();
  if (!dir) { $('#repBatOut').innerHTML = '<span class="sttxt err">还没选工作区：先在工作台/会话页选目录</span>'; return; }
  if (!q) { $('#repBatOut').innerHTML = '<span class="muted">先在上面输入要查找的字</span>'; return; }
  const seq = ++EDR.batSeq;
  EDR.bat = null; EDR.disarm();
  $('#repBatGo').disabled = true;
  $('#repBatSt').textContent = '';
  $('#repBatOut').innerHTML = '<span class="muted">扫描中…</span>';
  let r;
  try {
    r = await jpost('/api/fs/replace', { mode: 'scan', dir, find: q, caseSensitive: $('#repCase').checked, exclude: edRepBatDirty() });
  } catch (e) {
    if (seq === EDR.batSeq) $('#repBatOut').innerHTML = '<span class="sttxt err">扫描失败：' + esc(e.message || e) + '</span>';
    return;
  }
  if (seq !== EDR.batSeq) return;          // 旧回包晚到不灌（tlRunSubFill 踩过的竞态）
  if (r.error) { $('#repBatOut').innerHTML = '<span class="sttxt err">' + esc(r.error) + '</span>'; return; }
  EDR.bat = { dir, find: q, cs: $('#repCase').checked, totalFiles: r.totalFiles || 0, totalHits: r.totalHits || 0 };
  $('#repBatOut').innerHTML = edRepBatHtml(r, false);
  $('#repBatGo').disabled = !(r.totalFiles > 0);
}

/** 扫描/执行两路共用的回执排版：applied=true 时念的是 changed/failed（执行完），false 念 files（扫描）。 */
function edRepBatHtml(r, applied) {
  const skip = r.skipped || [], notes = r.notes || [];
  let h = '';
  if (applied) {
    const ch = r.changed || [], fd = r.failed || [];
    h += `<div class="repscan-ok">已替换 <b>${ch.length}</b> 个文件 · 共 <b>${ch.reduce((a, f) => a + (f.count || 0), 0)}</b> 处`
      + (fd.length ? ` · <span class="sttxt err">失败 ${fd.length}</span>` : '')
      + (skip.length ? ` · 跳过 ${skip.length}` : '') + '</div>';
    if (ch.length) h += '<div class="repfiles">' + ch.map(f =>
      `<div class="repfile" title="${escA(f.path + (f.note ? '\n' + f.note : ''))}">${esc(f.rel || f.path)}<span class="pill mini">${f.count}</span></div>`).join('') + '</div>';
    // 不在版本库里的文件，save() 落盘前留了原样备份：路径要摆到明面上，回退才知道去哪找
    const bks = ch.map(f => {
      const m = (f.note || '').match(/备份在 (.+)$/);
      return { rel: f.rel || f.path, bak: m ? m[1] : '' };
    }).filter(x => x.bak);
    if (bks.length) h += '<div class="repskip">' + bks.map(x =>
      `<div title="${escA(x.bak)}">改前备份 · ${esc(x.rel)}：${esc(x.bak)}</div>`).join('') + '</div>';
    if (fd.length) h += '<div class="repskip">' + fd.map(f =>
      `<div title="${escA(f.path)}">失败 ${esc(f.path)}：${esc(f.error)}</div>`).join('') + '</div>';
  } else {
    const nF = r.totalFiles || 0, nH = r.totalHits || 0;
    h += nF
      ? `<div class="repscan-ok">可替换 <b>${nF}</b> 个文件 · 共 <b>${nH}</b> 处${r.truncated ? '（没扫全，见下面说明）' : ''}</div>`
      : '<div class="muted">整个工作区里没有找到这个字（口径与跳过的都在下面）</div>';
    const fs = r.files || [];
    if (fs.length) h += '<div class="repfiles">' + fs.slice(0, 30).map(f =>
      `<div class="repfile" title="${escA(f.path)}">${esc(f.rel || f.path)}<span class="pill mini">${f.count}</span></div>`).join('')
      + (fs.length > 30 ? `<div class="muted small">…还有 ${fs.length - 30} 个文件</div>` : '') + '</div>';
  }
  if (skip.length) h += '<div class="repskip">' + skip.slice(0, 30).map(s =>
    `<div title="${escA(s.path)}">跳过 ${esc(s.path)}：${esc(s.why)}</div>`).join('')
    + (skip.length > 30 ? `<div class="muted small">…还有 ${skip.length - 30} 条</div>` : '') + '</div>';
  if (notes.length) h += '<div class="muted small">' + notes.map(esc).join('<br>') + '</div>';
  return h;
}

async function edRepBatGo() {
  if (!EDR.bat) return;
  // 两段确认：第一下只是把按钮点亮 8 秒，真正动手要再按一下——批量写盘不该一次误点就发生
  if (!EDR.arm) {
    const q = $('#repQ').value.trim();
    if (q !== EDR.bat.find) { $('#repBatSt').textContent = '查找的字变了，先重新扫描再执行'; return; }
    EDR.arm = setTimeout(() => EDR.disarm(), 8000);
    $('#repBatGo').textContent = `再点一次确认：替换 ${EDR.bat.totalFiles} 个文件 ${EDR.bat.totalHits} 处`;
    return;
  }
  EDR.disarm();
  const seq = ++EDR.batSeq;
  EDR.busy = true;
  $('#repBatGo').disabled = true;
  $('#repBatScan').disabled = true;
  $('#repBatOut').innerHTML = '<span class="muted">替换中…</span>';
  let r;
  try {
    r = await jpost('/api/fs/replace', {
      mode: 'apply', dir: EDR.bat.dir, find: EDR.bat.find, replace: $('#repR').value,
      caseSensitive: EDR.bat.cs, exclude: edRepBatDirty(),
    }, riskHdr('fs.replace'));
  } catch (e) {
    if (seq === EDR.batSeq) $('#repBatOut').innerHTML = '<span class="sttxt err">执行失败：' + esc(e.message || e) + '</span>';
    EDR.busy = false; $('#repBatScan').disabled = false;
    return;
  }
  EDR.busy = false;
  $('#repBatScan').disabled = false;
  if (seq !== EDR.batSeq) return;
  if (r.error) { $('#repBatOut').innerHTML = '<span class="sttxt err">' + esc(r.error) + '</span>'; return; }
  EDR.bat = null;
  // 树/清单/打开页签的失效与重载全走这一个口：干净的活动页签当场重读，别的页签切过去时按新盘读
  fsInvalidate(true);
  $('#repBatOut').innerHTML = edRepBatHtml(r, true);
  $('#repBatGo').disabled = true;
  $('#repBatSt').textContent = '在版本库里的走 git/svn 回退；不在的，上面回执带了改前备份路径';
}

/** 编辑器重画（切页签/开关视图）时弹层还开着的那一档：文件名、计数跟着换页签走。 */
function edRepOnRepaint() {
  if ($('#edRepModal').hidden) return;
  EDR.anchor = null; EDR.lastSel = null;   // 换了页签/重画：起点按新页签的光标重算
  const t = edCur();
  $('#repFile').textContent = t ? t.name : '（还没打开文件）';
  $('#repFile').title = t ? t.path : '';
  edRepScan(false);
}

function edRepRemember() {
  const v = ($('#repQ') && $('#repQ').value || '').trim();
  if (v && window.AHHist) window.AHHist.add('file.find', v);
}
if (window.AHHist) window.AHHist.attach($('#repQ'), 'file.find');
$('#repQ').oninput = () => edRepScan(true);
$('#repQ').onkeydown = (e) => {
  if (e.key !== 'Enter') return;
  e.preventDefault();
  edRepRemember();
  if (!EDR.hits.length) edRepScan(true); else edRepStep(e.shiftKey ? -1 : 1, { keepFocus: true });   // 焦点留在查找框，Enter 可连续跳
};
$('#repCase').onchange = () => edRepScan(false);
$('#repR').onkeydown = (e) => { if (e.key === 'Enter') { e.preventDefault(); edRepOne(); } };
$('#repPrev').onclick = () => { edRepRemember(); edRepStep(-1); };
$('#repNext').onclick = () => { edRepRemember(); edRepStep(1); };
$('#repOne').onclick = () => { edRepRemember(); edRepOne(); };
$('#repAll').onclick = () => { edRepRemember(); edRepAll(); };
$('#edRepClose').onclick = () => edRepClose();
$('#repBatTgl').onclick = () => edRepBatToggle();
$('#repBatScan').onclick = () => edRepBatScan();
$('#repBatGo').onclick = () => edRepBatGo();

/* ---------- 行操作快捷键（第七十二批，用户点单「ctrl+d 复制当前行、ctrl+y 删除当前行，跟 IDEA 一样」） ----------
   挂在 document 捕获段：必须在 CodeMirror 自己的键位之前截下（bundle 里 Ctrl+Y 是 redo，Ctrl+D 撞浏览器的收藏夹），
   stopPropagation 让 CM 那份键位看不到这两个键。口径对齐 IDEA：
   Ctrl+D＝复制当前行到下面（光标落副本同列）；带选区＝把选中的那段整体复制一份贴在后面（副本进选区）；
   Ctrl+Y＝删掉光标所在整行（含行尾换行）；带选区＝选区扫过的整段行全删（光标落下一行原列，超出收行尾）。
   焦点不在编辑器正文时不抢：别的输入框正在打字、弹层不是编辑器层、文件只读或非编辑视图，都直接放行。
   旧文本框那套改 value 后补发 input 事件（与 Tab 缩进同一套路）；浏览器原生撤销对程序赋值不留历史，
   要撤销请用 CM6 内核（点一下 ⌨ 切回去，Ctrl+Z 一步退回）。 */
function edDupLine(t) {
  if (edRepKernelOn(t)) {
    const v = EDCM.view, st = v.state, sel = st.selection.main;
    if (sel.empty) {
      const ln = st.doc.lineAt(sel.head);
      const text = st.sliceDoc(ln.from, ln.to);
      const col = sel.head - ln.from;
      v.dispatch({ changes: { from: ln.to, insert: '\n' + text },
        selection: { anchor: ln.to + 1 + col }, userEvent: 'input.duplicate' });
    } else {
      const frag = st.sliceDoc(sel.from, sel.to);
      v.dispatch({ changes: { from: sel.to, insert: '\n' + frag },
        selection: { anchor: sel.to + 1, head: sel.to + 1 + frag.length }, userEvent: 'input.duplicate' });
    }
    v.focus();
    return;
  }
  const ta = $('#edText'), val = ta.value, s = ta.selectionStart, en = ta.selectionEnd;
  let out, at, to;
  if (s === en) {
    const ls = val.lastIndexOf('\n', s - 1) + 1;
    let le = val.indexOf('\n', s); if (le < 0) le = val.length;
    const line = val.slice(ls, le);
    out = val.slice(0, le) + '\n' + line + val.slice(le);
    at = to = le + 1 + (s - ls);
  } else {
    const frag = val.slice(s, en);
    out = val.slice(0, en) + '\n' + frag + val.slice(en);
    at = en + 1; to = at + frag.length;
  }
  ta.value = out;
  ta.setSelectionRange(at, to);
  ta.dispatchEvent(new Event('input'));
}

function edDelLine(t) {
  if (edRepKernelOn(t)) {
    const v = EDCM.view, st = v.state, sel = st.selection.main;
    const from = st.doc.lineAt(sel.from).from;
    const lastLn = st.doc.lineAt(sel.to);
    const col = sel.head - st.doc.lineAt(sel.head).from;
    const atDocEnd = lastLn.to === st.doc.length;      // 最后一行没有行尾换行可吃
    const delTo = atDocEnd ? lastLn.to : lastLn.to + 1;
    let anchor;
    if (atDocEnd) {
      anchor = Math.min(from, Math.max(0, st.doc.length - (delTo - from)));
    } else {
      const next = st.doc.line(Math.min(lastLn.number + 1, st.doc.lines));
      anchor = from + Math.min(col, next.to - next.from);
    }
    v.dispatch({ changes: { from, to: delTo }, selection: { anchor }, userEvent: 'input.delete' });
    v.focus();
    return;
  }
  const ta = $('#edText'), val = ta.value, s = ta.selectionStart, en = ta.selectionEnd;
  const from = val.lastIndexOf('\n', s - 1) + 1;
  let to = val.indexOf('\n', Math.max(en, s));
  to = to < 0 ? val.length : to + 1;
  const col = s - from;
  const out = val.slice(0, from) + val.slice(to);
  ta.value = out;
  let anchor;
  if (to >= val.length) {
    anchor = Math.min(from, out.length);
  } else {
    const rest = val.slice(to), nl = rest.indexOf('\n');
    anchor = from + Math.min(col, nl < 0 ? rest.length : nl);
  }
  ta.setSelectionRange(anchor, anchor);
  ta.dispatchEvent(new Event('input'));
}

document.addEventListener('keydown', (e) => {
  if (!(e.ctrlKey || e.metaKey) || e.altKey || e.shiftKey) return;
  const k = (e.key || '').toLowerCase();
  if (k !== 'd' && k !== 'y') return;
  // 正在别的输入框里打字（查找框、树过滤、搜索框…）绝不抢；CM 正文与旧文本框自己就是可编辑元素，先认出来
  const ae = document.activeElement;
  const inCM = !!(ae && ae.closest && ae.closest('.cm-content'));
  const inTa = ae === $('#edText');
  if (!inCM && !inTa && ae && ae.matches && ae.matches('input, textarea, select, [contenteditable="true"], [contenteditable=""]')) return;
  // 编辑器必须是当前最顶层（上面还盖着别的弹层时不抢），且停在可编辑的编辑视图上
  if (modalStack[modalStack.length - 1] !== $('#fileModal') || $('#fileModal').hidden || $('#edWrap').hidden) return;
  const t = edCur();
  if (!t || !t.loaded || !t.meta || !t.meta.editable) return;
  // 焦点哪套内核亮就用哪套；焦点飘在页签/空白上但编辑器层开着也照常执行（点到哪儿都顺手）
  if (inCM && !edRepKernelOn(t)) return;
  if (inTa && edRepKernelOn(t)) return;
  e.preventDefault();
  e.stopPropagation();
  if (k === 'd') edDupLine(t); else edDelLine(t);
}, true);

/* ---------- Ctrl+悬停找定义：按名字匹配的第一版（不读任何 IDE 索引、不做语义分析） ----------
   取词靠 `wrap="off"` 这个前提：编辑区不换行 ⇒ 一行一格、每格等宽，才能从鼠标那点反推行列。
   后端只按名字给候选，命中多条就把名单摊出来让用户点，不替他猜；一条都没有也要念清按什么口径找过。 */
const EDDEF = { seq: 0, timer: 0, cache: new Map(), tok: '', last: null, x: 0, y: 0, pin: false, hover: '' };
/** 候选在这一次「找定义」里扮演的角色：接口声明 / 实现 / MyBatis SQL id / 常量 / 没对上接口的映射。
 *  只负责在名单上标出来，排序仍由后端按同一套口径给出。 */
const DEF_ROLE = {
  const: ['常量', '源码里的常量（静态字段）声明'],
  iface: ['接口', '接口里的方法声明'],
  impl: ['实现', '实现这个接口的类里的同名方法'],
  sql: ['SQL', 'MyBatis 映射里 namespace 指向这个接口的 id='],
  xml: ['映射', 'MyBatis 映射里的 id=（没对上这次找的接口）'],
};
let ED_M = { font: '', ctx: null, ls: 0 };

/** 正文的度量工具：按 font 串缓存一个 canvas 上下文，宽度直接量「这一段文字」，
 *  不再用「字符数 × 一个字的宽」——两者在长行上会越走越偏，偏到最后就悬停到了隔壁的词。 */
function edMeasureCtx() {
  const ta = $('#edText');
  const cs = getComputedStyle(ta);
  const font = cs.font || `${cs.fontSize} ${cs.fontFamily}`;
  if (ED_M.font !== font || !ED_M.ctx) {
    const ctx = document.createElement('canvas').getContext('2d');
    ctx.font = font;
    ED_M = { font, ctx, ls: parseFloat(cs.letterSpacing) || 0 };
  }
  return ED_M;
}
function edTextW(s) {
  const m = edMeasureCtx();
  return m.ctx.measureText(s).width + m.ls * s.length;
}
/** 把制表符展开成空格再量（编辑框的 tab-size 固定 4，见样式里 .edtext 那一条），
 *  同时留两张下标表：原下标→展开后起点、展开后每一格→原下标（点回原文才取得到词）。 */
function edExpand(line, tab = 4) {
  let text = '', col = 0;
  const start = new Array(line.length + 1), map = [];
  for (let i = 0; i < line.length; i++) {
    start[i] = text.length;
    if (line[i] === '\t') {
      const n = tab - (col % tab);
      for (let k = 0; k < n; k++) map.push(i);
      text += ' '.repeat(n); col += n;
    } else { map.push(i); text += line[i]; col++; }
  }
  start[line.length] = text.length;
  return { text, start, map };
}

/**
 * 鼠标这一点压住的是哪一段标识符。
 *
 * <p>过去不管压住 `a.b.c` 的哪一段，都拿整串去找 `c` 的定义——压在接收者 `a`/`b` 上也会跳到方法里，
 * 这就是「查错了对象」。现在按「压住的那一段」算：压 `c` 找 `a.b.c`（前一段是接收者），
 * 压 `b` 找 `a.b`，压 `a` 就找 `a`——和 IDEA 的手感一致。
 *
 * <p>返回 { sym, full, segText, left, top, width, height }（坐标相对 #edWrap，用来画高亮框）；
 * 落在空白或标点上回 null。
 */
/** 从一行文字与列号取出「压住的那一段」。两种内核共用这一份：
 *  CM 用 posAtCoords 得到列，旧文本框用像素二分反推列。回 null 表示空白/标点/不是标识符。 */
function edTokenSeg(line, col) {
  if (!line || col < 0 || col >= line.length || !/[\w$.]/.test(line[col])) return null;
  const ok = (i) => i >= 0 && i < line.length && /[\w$.]/.test(line[i]);
  let a = col, b = col;
  while (a > 0 && ok(a - 1)) a--;
  while (b < line.length - 1 && ok(b + 1)) b++;
  let raw = line.slice(a, b + 1);
  const lead = raw.match(/^\.+/);
  if (lead) { a += lead[0].length; raw = raw.slice(lead[0].length); }
  const tail = raw.match(/\.+$/);
  if (tail) { b -= tail[0].length; raw = raw.slice(0, raw.length - tail[0].length); }
  if (!/^[A-Za-z_$][A-Za-z0-9_$]*(\.[A-Za-z_$][A-Za-z0-9_$]*)*$/.test(raw)) return null;
  const hit = Math.max(0, Math.min(col - a, raw.length - 1));
  if (raw[hit] === '.') return null;
  const segStart = raw.lastIndexOf('.', hit) + 1;          // 这一段从哪儿开始
  let segEnd = raw.indexOf('.', hit);                      // 这一段到哪儿结束（不含点）
  if (segEnd < 0) segEnd = raw.length;
  return { a, raw, segStart, segEnd, sym: raw.slice(0, segEnd), segText: raw.slice(segStart, segEnd) };
}

function edTokenAt(ev) {
  if ($('#edWrap').hidden) return null;
  const v = EDCM.view, t = edCur();
  if (v && t && EDCM.tab === t.path && !$('#edCm').hidden) {
    const pos = v.posAtCoords({ x: ev.clientX, y: ev.clientY });
    if (pos == null) return null;
    const ln = v.state.doc.lineAt(pos);
    const seg = edTokenSeg(ln.text, pos - ln.from);
    if (!seg) return null;
    // 框只框「鼠标底下这一段」：压 mapper.selectById 里的方法就只框 selectById，
    // 不再把接收者和那个点一起框进来（用户实报「会把 . 前后一部分代码都选上」）。
    const c0 = v.coordsAtPos(ln.from + seg.a + seg.segStart);
    const c1 = v.coordsAtPos(ln.from + seg.a + seg.segEnd);
    if (!c0 || !c1) return null;
    const wr = $('#edWrap').getBoundingClientRect();
    return {
      sym: seg.sym, full: seg.raw, segText: seg.segText,
      left: c0.left - wr.left, top: c0.top - wr.top,
      width: Math.max(2, c1.left - c0.left), height: Math.max(2, c0.bottom - c0.top),
    };
  }
  const ta = $('#edText');
  if (!ta) return null;
  const cs = getComputedStyle(ta);
  const lh = parseFloat(cs.lineHeight) || 18.6;
  const padL = parseFloat(cs.paddingLeft) || 0, padT = parseFloat(cs.paddingTop) || 0;
  const r = ta.getBoundingClientRect();
  const x = ev.clientX - r.left - ta.clientLeft - padL + ta.scrollLeft;
  const y = ev.clientY - r.top - ta.clientTop - padT + ta.scrollTop;
  if (x < 0 || y < 0) return null;
  const lines = ta.value.split('\n');
  const row = Math.floor(y / lh);
  if (row < 0 || row >= lines.length) return null;
  const line = lines[row];
  if (!line) return null;
  const ex = edExpand(line);
  // 二分找「鼠标落在第几格」：量的是真实的文字宽度，跟着字体回退、中文双宽、制表符一起走
  let lo = 0, hi = ex.text.length;
  while (lo < hi) {
    const mid = (lo + hi + 1) >> 1;
    if (edTextW(ex.text.slice(0, mid)) <= x) lo = mid; else hi = mid - 1;
  }
  const orig = lo < ex.map.length ? ex.map[lo] : -1;
  const seg = orig < 0 ? null : edTokenSeg(line, orig);
  if (!seg) return null;
  const x0 = edTextW(ex.text.slice(0, ex.start[seg.a + seg.segStart]));
  const x1 = edTextW(ex.text.slice(0, ex.start[seg.a + seg.segEnd]));
  return {
    sym: seg.sym, full: seg.raw, segText: seg.segText,
    left: ta.offsetLeft + padL + x0 - ta.scrollLeft,
    top: ta.offsetTop + padT + row * lh - ta.scrollTop,
    width: Math.max(2, x1 - x0), height: lh,
  };
}

/** Ctrl+悬停时压住的那个词：画一个下划线框（颜色走 --acc，跟随全局主题），
 *  光标同时变成手型——「选中了没有、选中的是哪个词」不用猜。 */
function edHoverPaint(t) {
  const box = $('#edLink');
  if (!box) return;
  box.style.left = Math.round(t.left) + 'px';
  box.style.top = Math.round(t.top) + 'px';
  box.style.width = Math.round(t.width) + 'px';
  box.style.height = Math.round(t.height) + 'px';
  box.hidden = false;
  edLinkCursor(true);
  EDDEF.hover = t.sym;
}
function edHoverClear() {
  const box = $('#edLink');
  if (box) box.hidden = true;
  edLinkCursor(false);
  EDDEF.hover = '';
}
/** 手型光标两套内核都要给：CM 的正文在 .cm-content 上，旧框就是 textarea 自己。 */
function edLinkCursor(on) {
  const ta = $('#edText');
  if (ta) ta.classList.toggle('edlinkcur', on);
  const cm = document.querySelector('#edCm .cm-content');
  if (cm) cm.classList.toggle('edlinkcur', on);
}

/** 这一层贴到鼠标旁边：靠右下放不下就往左上翻，永远整层留在屏内。 */
function edDefPlace() {
  const d = $('#edDef');
  const w = d.offsetWidth || 600, h = d.offsetHeight || 160;
  let x = EDDEF.x + 16, y = EDDEF.y + 18;
  if (x + w > innerWidth - 12) x = Math.max(12, EDDEF.x - w - 16);
  if (y + h > innerHeight - 12) y = Math.max(12, innerHeight - h - 12);
  d.style.right = 'auto';
  d.style.left = Math.round(x) + 'px';
  d.style.top = Math.round(y) + 'px';
}

function edDefHide() {
  clearTimeout(EDDEF.timer);
  EDDEF.pin = false;
  $('#edDef').hidden = true;
  edHoverClear();          // 浮层收起时那个下划线框也一起收，不留「选中着但没结果」的残影
}

/** 「问不出候选」的三种情况（没工作区／请求失败／后端给了原因）都走这里：话要说全，不能只留一个空框。 */
function edDefWarn(msg) {
  EDDEF.last = null;
  const d = $('#edDef');
  d.hidden = false;
  EDDEF.x = EDDEF.x || innerWidth / 2; EDDEF.y = EDDEF.y || 120;
  edDefPlace();
  $('#edDefName').textContent = EDDEF.tok || '找定义';
  $('#edDefStat').className = 'muted gsbad';
  $('#edDefStat').textContent = '没法定位';
  $('#edDefList').innerHTML = `<div class="box warn">${esc(msg)}</div>`;
}

function edDefPaint(r, tok) {
  EDDEF.last = r;
  const cs = r.candidates || [];
  const implN = r.implCount || 0, sqlN = r.sqlCount || 0;
  // 头和行都照「用法/实现」那一层来：标题是这个名字本身，右面只留计数与状态，不再挂一长串统计口径
  // 标题照「用法/实现」那一层：名字后面跟类型，两边抬头念同一句话
  const kindZh = r.kind === 'constant' ? '常量' : (r.kind === 'type' ? '类型' : '成员');
  $('#edDefName').textContent = `${r.symbol}（${kindZh}）`;
  const stat = $('#edDefStat');
  stat.className = 'muted' + (r.complete ? '' : ' gsbad');
  stat.textContent = `候选 ${r.total}`
    + (implN || sqlN ? ` · 实现 ${implN} · SQL ${sqlN}` : '')
    + (r.complete ? '' : ' · 没扫全')
    + (EDDEF.pin && cs.length > 1 ? ' · 已钉住' : '');
  $('#edDefList').innerHTML = cs.length ? cs.map(c => {
    const role = c.role && DEF_ROLE[c.role];
    return `<button class="gsrow def"
    data-defp="${escA(c.path)}" data-defl="${c.line || 0}" data-defw="${escA(c.why || '')}"
    title="打开 ${escA(c.path)}${c.line ? ' 并跳到第 ' + c.line + ' 行' : ''}（${escA(c.why || '')}）">
    <span class="gs1">${role ? `<span class="defrole r-${escA(c.role)}" title="${escA(role[1])}">${role[0]}</span>` : ''}<span class="gsrel">${esc(c.rel)}</span></span>
    <span class="gs2"><span class="gsline"><i>${c.line}</i>${gsHl(c.text, tok)}</span></span></button>`;
  }).join('')
    // 一条都没找到时才把「按什么口径找过」摊在正文里：有名单的时候不占地方，
    // 没名单的时候这些话就是唯一能解释「为什么是 0」的东西，不能省。
    : `<div class="muted">这一版按名字没有找到「${esc(tok)}」的定义。这不是「它不存在」——要找引用（谁调了它），用顶栏那条搜索框直接搜这个词。</div>`
      + (r.notes || []).slice(0, 3).map(n => `<div class="muted">· ${esc(n)}</div>`).join('');
  $('#edDef').hidden = false;
  edDefPlace();
}

/** 问一次定义：同一份口径（工作区＋范围＋词＋当前文件＋额外排除）问过的走缓存，鼠标来回挪不重复扫盘。 */
async function edDefRun(tok) {
  const dir = gsDir();
  if (!dir) return edDefWarn('还没选工作区：找定义要在选定的那棵目录树里按名字走。到「工作台」的工作区下拉里选一个，'
    + '或在「文件」抽屉用「浏览…」临时挑一个目录。');
  const from = (edCur() || {}).path || '';
  const ex = $('#edEx') ? $('#edEx').value : gsExRead();
  // 范围跟着顶栏搜索里勾的那几个一级目录走：勾了「只搜这几个文件夹」却让找定义扫整棵，
  // 既是慢（方法名那一档要读一遍源码）、也会把范围外的同名候选排进来，跳过去还是错的那一处。
  const sc = gsScopeParam();
  const key = dir + '\n' + sc + '\n' + tok + '\n' + from + '\n' + ex;
  const hit = EDDEF.cache.get(key);
  // 缓存带 30 秒 TTL（第六十九批）：fsInvalidate 清不到的场景（IDE 改盘、别的窗口跑任务——
  // 30 秒一过必重新扫）也兜住，不会再拿任务前的旧候选当答案
  if (hit && Date.now() - hit.at < 30_000) return edDefPaint(hit.r, tok);
  const seq = ++EDDEF.seq;
  const d = $('#edDef');
  d.hidden = false; edDefPlace();
  $('#edDefName').textContent = tok;
  $('#edDefStat').className = 'muted';
  $('#edDefStat').textContent = '正在按名字找…';
  $('#edDefList').innerHTML = '<div class="muted">只读走查这一棵目录树，不写任何东西。'
    + '方法名这一档要把源码读一遍，大工作区会等几秒。</div>';
  let r;
  try {
    r = await jget('/api/fs/definition?path=' + encodeURIComponent(dir) + '&symbol=' + encodeURIComponent(tok)
      + '&from=' + encodeURIComponent(from) + '&exclude=' + encodeURIComponent(ex)
      + '&scope=' + encodeURIComponent(sc));
  } catch (e) {
    if (seq !== EDDEF.seq) return;
    return edDefWarn('找定义的请求失败了：' + ((e && e.message) || e));
  }
  if (seq !== EDDEF.seq) return;          // 期间又悬停到别的词：晚回来的这份作废
  if (!r || r.error) return edDefWarn((r && r.error) || '后端没给原因');
  if (EDDEF.cache.size > 60) EDDEF.cache.clear();
  EDDEF.cache.set(key, { r, at: Date.now() });
  if (tok !== EDDEF.tok) return;          // 词已经换了：不再把旧词的名单画出来
  edDefPaint(r, tok);
}

/** 跳到那一条定义。顶上不再留「按名字匹配、不是 LSP」的回执条（用户点名不要）。 */
async function edDefJump(p, line) {
  EDDEF.timer = 0;
  edDefHide();
  await edOpen(p, line);
  const t = edCur();
  if (!t) return;
  t.defNote = '';
  // 回执要把这一页重画一遍，重画时行号得停在那一行：把 jump 再挂回去，否则药丸会被 edGutter 改回「共 N 行」
  if (line) t.jump = line;
  edPaint();
}

{
  const wrap = $('#edWrap'), d = $('#edDef');
  // 两套内核共用一套事件：只在正文上取词（旧框是 textarea，CM 是 .cm-content），行号槽与滚动条上不收
  const onText = (el) => !!el && (el.id === 'edText' || (el.closest && !!el.closest('.cm-content')));
  wrap.addEventListener('mousemove', (e) => {
    if (!onText(e.target)) {
      edHoverClear();
      if (!EDDEF.pin && !d.hidden) edDefHide();
      return;
    }
    if (!e.ctrlKey) {
      edHoverClear();
      if (!EDDEF.pin && !d.hidden) edDefHide();
      return;
    }
    if (EDDEF.pin) { edHoverClear(); return; }     // 钉住的那一份让位给「把鼠标挪过去点一条」
    const t = edTokenAt(e);
    if (!t) { edHoverClear(); return; }            // 挪到空格上：高亮收掉，但已列出的候选不闪
    edHoverPaint(t);                               // 先画高亮：用户先看见「这次选中了哪个词」
    EDDEF.x = e.clientX; EDDEF.y = e.clientY;
    if (t.sym === EDDEF.tok && !d.hidden) { edDefPlace(); return; }
    EDDEF.tok = t.sym;
    clearTimeout(EDDEF.timer);
    EDDEF.timer = setTimeout(() => { if (EDDEF.tok === t.sym) edDefRun(t.sym); }, 180);
  });
  wrap.addEventListener('click', async (e) => {
    if (!e.ctrlKey || !onText(e.target)) return;
    const t = edTokenAt(e);
    if (!t) return;
    e.preventDefault();
    EDDEF.x = e.clientX; EDDEF.y = e.clientY;
    edHoverPaint(t);
    if (d.hidden || EDDEF.tok !== t.sym || !EDDEF.last) { EDDEF.tok = t.sym; await edDefRun(t.sym); }
    const rows = $$('#edDefList [data-defp]');
    if (!rows.length) return;
    // 一条就直接开（用户要的「点链接即进」）；多条才钉住让他挑——同名方法重载时才有这一步
    if (rows.length === 1) await edDefJump(rows[0].dataset.defp, Number(rows[0].dataset.defl) || 0, rows[0].dataset.defw);
    else { EDDEF.pin = true; edDefPaint(EDDEF.last, t.sym); }
  });
  // 离开正文只收高亮框：候选那一层要留着，鼠标得能挪过去点一条（整层什么时候收由外面那条
  // 「指针不在正文也不在浮层上」判定，这里不抢它的活儿）
  wrap.addEventListener('mouseleave', () => { edHoverClear(); });
  // 滚动事件不冒泡：用捕获接住 textarea 与 CM 内部 .cm-scroller 两边的滚动
  wrap.addEventListener('scroll', () => { edHoverClear(); if (!EDDEF.pin) edDefHide(); }, true);
  d.addEventListener('mousedown', (e) => { if (e.target.closest('.gsrow')) e.preventDefault(); });
  d.addEventListener('click', async (e) => {
    const row = e.target.closest('[data-defp]');
    if (!row) return;
    e.preventDefault();
    await edDefJump(row.dataset.defp, Number(row.dataset.defl) || 0, row.dataset.defw);
  });
  // 按住 Ctrl 滚轮时浏览器默认整页缩放：悬停查词时轻轻滚一下就把页面放大了，正文跟着错位。
  // 代码这一层与找定义浮层里一律吃掉这条默认；滚轮改成滚「鼠标底下那个能滚的区域」
  // （候选名单、目录树、正文、结果条），不许把浏览器缩放带出来。
  const noZoom = (box, fallback) => box.addEventListener('wheel', (e) => {
    if (!e.ctrlKey) return;
    e.preventDefault();
    const t = e.target.closest && e.target.closest('#edDefList, .gsbody, .edtree, #edText, .cm-scroller, .edres, #fileBody');
    const sc = t || fallback;
    if (sc) sc.scrollTop += e.deltaY;
  }, { passive: false });
  noZoom($('#fileModal'), null);
  noZoom(d, $('#edDefList'));
  $('#edDefClose').onclick = edDefHide;
  // 松手即收（用户要的就是「按住才查」）；窗口失焦同样收，不然 Ctrl 的状态在浏览器外松开就永远留在屏上
  addEventListener('keyup', (e) => {
    if (e.key !== 'Control' && e.key !== 'Meta') return;
    edHoverClear();
    if (!EDDEF.pin) edDefHide();
  });
  addEventListener('blur', () => { edHoverClear(); if (!EDDEF.pin) edDefHide(); });
}

/* ---------- 声明行尾的「用法 / 实现」徽标（第四十六批） ----------
   用户要的是 IDEA 那条码眼：「2 个用法 · 7 个实现」，点开能看明细、能直接跳到那一行。
   CM 这边只交「这一页声明了哪些名字、在第几行」（语法树上取的，不拿正则猜）；
   数数由后端 /api/fs/lens 用同一趟扫描一次算完——按名字统计，不是 LSP，口径由后端在 notes 里写死。
   徽标只在 CM6 内核下画：旧文本框没有语法树，拿不准哪些是声明就不画，免得把调用也标成声明。 */
const EDLENS = { seq: 0, timer: 0, key: '', rows: [], byKey: new Map(), meta: null, x: 0, y: 0 };

function edLensKey(s) { return s.kind + ':' + s.name + ':' + s.line; }

/** 停顿一拍再问：打开一页、切一页、存一次都会走到这儿，合并成一次请求。
 *  后端那边还有 120 秒的结果缓存，来回切标签页不会重新扫盘。 */
function edLensSoon(t, delay) {
  clearTimeout(EDLENS.timer);
  EDLENS.timer = setTimeout(() => { EDLENS.timer = 0; edLensRun(t); }, delay == null ? 260 : delay);
}

async function edLensRun(t) {
  const v = EDCM.view;
  if (!t || !v || !t.loaded || t.view !== 'edit' || EDCM.tab !== t.path || $('#edCm').hidden) return;
  if (!window.AHCM || !AHCM.decls) return;
  const dir = gsDir();
  if (!dir) return;                       // 没工作区就没有「这一棵」可数，徽标先不画
  const syms = AHCM.decls(v);
  if (!syms.length) { AHCM.setLenses(v, []); EDLENS.rows = []; EDLENS.byKey = new Map(); EDLENS.key = ''; return; }
  const sc = gsScopeParam(), ex = gsExRead();
  const key = dir + '\n' + sc + '\n' + ex + '\n' + t.path + '\n' + syms.map(edLensKey).join('|');
  if (key === EDLENS.key) return;         // 同一页、同一份声明清单已经问过了
  const seq = ++EDLENS.seq;
  let r;
  try {
    r = await jpost('/api/fs/lens', { path: dir, file: t.path, symbols: syms, exclude: ex, scope: sc });
  } catch (e) { return; }
  if (seq !== EDLENS.seq) return;         // 期间又换了一页：晚回来的这份作废
  if (!r || r.error) return;              // 统不出来就不画：不拿一个假的 0 顶上去
  EDLENS.key = key;
  EDLENS.rows = r.symbols || [];
  EDLENS.meta = r;
  EDLENS.byKey = new Map(EDLENS.rows.map(x => [edLensKey(x), x]));
  edLensPaint();
}

/** 把后端那份计数画到各自声明行的行尾：`3 用法 · 2 实现`；一条都没有的也画（灰一档），
 *  意思是「数过了，是 0」——不画会被当成「没统计」。 */
function edLensPaint() {
  const v = EDCM.view, t = edCur();
  if (!v || !t || EDCM.tab !== t.path || $('#edCm').hidden) return;
  const meta = EDLENS.meta || {};
  const items = EDLENS.rows.map(s => {
    const key = edLensKey(s);
    const bits = [`${s.uses} 用法`];
    if (s.impls) bits.push(`${s.impls} 实现`);
    const kindZh = s.kind === 'method' ? '方法' : (DEF_TYPE_ZH[s.kind] || '类型');
    return {
      line: s.line, key, text: bits.join(' · '),
      title: `${s.name}（${kindZh}）：${s.impls} 处实现、${s.uses} 处调用/引用`
        + `（按名字统计，不是 LSP；扫了 ${meta.scannedFiles == null ? '—' : meta.scannedFiles} 个文件`
        + `${meta.cached ? '，用的是缓存' : `，用了 ${meta.ms} ms`}）。点开看明细，再点一条跳到那一行。`,
      cls: (s.uses || s.impls) ? '' : 'lensZero',
    };
  });
  AHCM.setLenses(v, items);
}

const DEF_TYPE_ZH = { class: '类', interface: '接口', enum: '枚举', record: '记录', annotation: '注解', struct: '结构体' };

/** 明细里一行算什么：与后端的 role 对齐，只负责念给人听。 */
const USE_ROLE = {
  impl: ['实现', 'implements/extends 这个接口（父类型）的类里的同名方法'],
  decl: ['声明', '这一名字出现在声明形状上的那一行'],
  call: ['调用', '名字后面紧跟括号的那一行'],
  sup: ['父类型', 'implements/extends 这一行'],
  sql: ['SQL', 'MyBatis 映射里 namespace 指向这个接口的 id='],
  ref: ['引用', '其它提到这个名字的地方'],
};

function edUseHide() { $('#edUse').hidden = true; }

function edUsePlace() {
  const d = $('#edUse');
  const w = d.offsetWidth || 640, h = d.offsetHeight || 200;
  let x = EDLENS.x + 14, y = EDLENS.y + 16;
  if (x + w > innerWidth - 12) x = Math.max(12, EDLENS.x - w - 14);
  if (y + h > innerHeight - 12) y = Math.max(12, innerHeight - h - 12);
  d.style.right = 'auto';
  d.style.left = Math.round(x) + 'px';
  d.style.top = Math.round(y) + 'px';
}

/** 点一枚徽标：把这一条声明的明细摊开（实现 / 声明 / 调用 / 引用分组），每条都能点着跳过去。 */
function edUsePaint(s) {
  const meta = EDLENS.meta || {};
  const kindZh = s.kind === 'method' ? '方法' : (DEF_TYPE_ZH[s.kind] || '类型');
  $('#edUseName').textContent = `${s.name}（${kindZh}）`;
  const stat = $('#edUseStat');
  stat.className = 'muted' + (meta.complete === false ? ' gsbad' : '');
  stat.textContent = `实现 ${s.impls} · 用法 ${s.uses}`
    + (s.sql ? ` · SQL ${s.sql}` : '')
    + (meta.complete === false ? ' · 没扫全' : '');
  const order = ['impl', 'decl', 'sql', 'call', 'sup', 'ref'];
  const sites = (s.sites || []).slice().sort((a, b) =>
    order.indexOf(a.role) - order.indexOf(b.role) || String(a.path).localeCompare(String(b.path)));
  $('#edUseList').innerHTML = sites.length ? sites.map(c => {
    const role = USE_ROLE[c.role] || ['其它', ''];
    return `<button class="gsrow def" data-usep="${escA(c.path)}" data-usel="${c.line || 0}"
    title="打开 ${escA(c.path)}${c.line ? ' 并跳到第 ' + c.line + ' 行' : ''}（${escA(role[1])}）">
    <span class="gs1"><span class="defrole r-${escA(c.role)}" title="${escA(role[1])}">${role[0]}</span>
      <span class="gsrel">${esc(c.rel || c.path)}</span></span>
    <span class="gs2"><span class="gsline"><i>${c.line}</i>${esc(c.text || '')}</span></span></button>`;
  }).join('')
    : `<div class="muted">「${esc(s.name)}」只在它自己的声明行出现，没数到别处。</div>`;
  $('#edUse').hidden = false;
  edUsePlace();
}

/** 点徽标：先记下鼠标位置（明细就贴在那儿），再把这一条画出来。 */
function edLensClick(key, x, y) {
  const s = EDLENS.byKey.get(key);
  if (!s) return;
  EDLENS.x = x || innerWidth / 2;
  EDLENS.y = y || 120;
  edUsePaint(s);
}

{
  const d = $('#edUse');
  d.addEventListener('mousedown', (e) => { if (e.target.closest('.gsrow')) e.preventDefault(); });
  d.addEventListener('click', async (e) => {
    const row = e.target.closest('[data-usep]');
    if (!row) return;
    e.preventDefault();
    const p = row.dataset.usep, line = Number(row.dataset.usel) || 0;
    edUseHide();
    await edOpen(p, line);
    const t = edCur();
    if (t) {
      t.defNote = '';                    // 同一口径：跳过来不留顶上那段说明条
      if (line) t.jump = line;
      edPaint();
    }
  });
  $('#edUseClose').onclick = edUseHide;
  d.addEventListener('wheel', (e) => {
    if (!e.ctrlKey) return;
    e.preventDefault();
    $('#edUseList').scrollTop += e.deltaY;
  }, { passive: false });
}


{
  const ta = $('#edText');
  ta.oninput = () => {
    const t = edCur();
    if (!t) return;
    t.text = ta.value;
    fileCtx.text = ta.value;
    edGutter();
    mdPrevSync();
    const n = edChangedLines(t.orig, t.text);
    const d = $('#edDirty');
    d.className = 'pill' + (n ? ' write' : ' readonly');
    d.textContent = `✎${n}`;
    d.title = (n ? `已改 ${n} 行` : '未改动')
      + '——✎ 后面是已经改动的行数（改了几行是按行比对出来的：两边都先统一成同一种行尾再逐行比，所以 CRLF 文件的行尾本身不算改动，不是字符级差异）';
    $('#edSave').disabled = n === 0 || !t.meta.editable || t.saving;
  };
  ta.onscroll = () => { $('#edGut').scrollTop = ta.scrollTop; };
  ta.onclick = ta.onkeyup = () => {
    const cur = ta.value.slice(0, ta.selectionStart).split('\n');
    $('#edPos').textContent = `行${cur.length} 列${cur[cur.length - 1].length + 1}`;
  };
  // Tab 在编辑框里默认会跑出去切焦点，这里改成缩进两个空格（Shift+Tab 反缩进）
  ta.onkeydown = (e) => {
    if (e.key === 'Tab') {
      e.preventDefault();
      const s = ta.selectionStart, en = ta.selectionEnd, v = ta.value;
      if (!e.shiftKey) {
        ta.value = v.slice(0, s) + '  ' + v.slice(en);
        ta.setSelectionRange(s + 2, s + 2);
      } else {
        const ls = v.lastIndexOf('\n', s - 1) + 1;
        if (v.slice(ls, ls + 2) === '  ') {
          ta.value = v.slice(0, ls) + v.slice(ls + 2);
          ta.setSelectionRange(Math.max(ls, s - 2), Math.max(ls, s - 2));
        }
      }
      ta.dispatchEvent(new Event('input'));
    }
  };
}

/* ---------- 保存：四道门在后端（围栏、工作区前缀、mtime 冲突、大小），这里只负责把话念清楚 ---------- */
async function edSave(saveAsPath) {
  const t = edCur();
  if (!t || !t.loaded || t.saving) return;
  // 请求发出去的那一份必须单独记住。回包时 t.text 可能已经被用户继续编辑，
  // 不能拿它当 orig，否则保存期间的新输入会被误判成已落盘。
  const sourcePath = t.path, targetPath = saveAsPath || sourcePath, sentText = t.text;
  if (saveAsPath && targetPath !== sourcePath) {
    const target = edTabOf(targetPath);
    if (target && (target.saving || target.text !== target.orig)) {
      edSetSt('没写：目标页签还有未保存改动或正在保存，先处理那一页', 'err');
      return;
    }
  }
  const body = { path: targetPath, content: sentText };
  if (t.meta && t.meta.mtime != null) body.baseMtime = t.meta.mtime;
  else {
    // 没有基准时间就没法判「盘上这一份在你读出来之后又被动过没有」，这一刀不落；另存为新文件那条路仍然给
    edSetSt('没写：这个文件的修改时间读不到，冲突判不出来（见上面的说明）', 'err');
    t.conflict = true;
    edFoot(t);
    return;
  }
  const ws = gsDir();
  if (ws) body.workspace = ws;
  if (saveAsPath) body.saveAs = true;
  if (!saveAsPath && !t.meta.editable) {
    edSetSt('这一份只读：' + (t.note || '后端没给原因'), 'err');
    return;
  }
  const my = ++t.saveSeq;
  t.saving = true;
  edFoot(t);
  edSetSt(saveAsPath ? '正在另存…' : '正在写…', '');
  let r;
  try {
    try { r = await jpost('/api/fs/save', body); }
    catch (e) { r = { error: '保存请求失败：' + ((e && e.message) || e) }; }
    // 页签被关掉、换走或同一页又发起新保存时，旧回包不再碰共享状态和当前界面。
    if (!ED.tabs.includes(t) || t.saveSeq !== my || t.path !== sourcePath) return;
    const active = ED.active === t.path;
    if (!r || r.error) {
      // 拒写不吞正文：编辑框里这一版一个字都不动，两条出路（重读磁盘版 / 另存为新文件）当场摆出来
      if (r && r.conflict) {
        t.conflict = true;
        if (active) {
          edSetSt('没写：盘上这一份在你读出来之后又被动过了', 'err');
          $('#fileNote').hidden = false;
          $('#fileNote').className = 'box err';
          $('#fileNote').textContent = r.error + '　（你敲的正文还在编辑框里。要么「重读磁盘版」再改一遍，要么「另存为新文件」保住这一版。）';
        }
      } else if (active) {
        edSetSt('没写成', 'err');
        $('#fileNote').hidden = false;
        $('#fileNote').className = 'box err';
        $('#fileNote').textContent = (r && r.error) || '后端没给原因';
      }
      return;
    }
    if (saveAsPath) {   // 另存为：旧文件不动；新页直接用回包元数据，不再读盘覆盖保存期间的新输入
      const at = ED.tabs.indexOf(t);
      ED.tabs.splice(at, 1);
      let nt = edTabOf(targetPath);
      if (!nt) { nt = edNew(targetPath); ED.tabs.splice(at, 0, nt); }
      nt.text = t.text; nt.orig = sentText;
      nt.loaded = true; nt.loading = false; nt.err = ''; nt.conflict = false;
      nt.cmState = null; nt.cmLang = '';
      nt.meta = { size: r.size == null ? (r.bytes || 0) : r.size, chars: r.chars == null ? nt.text.length : r.chars,
        mtime: r.mtime || 0, charset: r.charset || '', bom: !!r.bom, eol: r.eol || '',
        editable: r.editable !== false, truncated: !!r.truncated, decompiled: !!r.decompiled,
        engine: r.engine || '', engineNote: r.engineNote || '' };
      nt.note = r.note || r.editNote || '';
      nt.view = !nt.meta.editable ? (nt.meta.decompiled ? 'edit' : 'src')
        : (nt.md ? 'md' : (nt.tbl ? 'tbl' : 'edit'));
      if (active) { ED.active = nt.path; fileCtx.rendered = nt.view === 'md'; }
      edMemSave();
      EDLENS.key = '';
      if (ED.active === nt.path) {
        edPaint();
        edSetSt('', '');
      } else {
        edPaintTabs();   // 保存期间切走了：源页已替换成目标页，页签条也要立刻跟上
      }
      return;
    }
    t.orig = sentText;
    t.conflict = false;
    if (r.mtime != null) t.meta.mtime = r.mtime;
    t.meta.charset = r.charset || t.meta.charset;
    t.meta.bom = !!r.bom;
    t.meta.eol = r.eol || t.meta.eol;
    t.meta.size = r.size == null ? (r.bytes || 0) : r.size;
    t.note = r.note || '';
    if (active) edSetSt('', '');   // 保存成功不再占底栏一行说明（改动状态由 ✎n 与保存钮颜色表达）
    EDLENS.key = '';   // 正文刚变过：行尾徽标的计数要按新的这一份重新数（后端那边也已作废）
    edChgLoad(t, true);   // 盘上这一份刚变过：未提交改动的底色按新盘重问（保存正是「过时→校准」的节点）
    if (active) edPaint();
    else edPaintTabs();   // 保存期间切走了：这个后台页签的脏点也要按已保存正文重画
    edSemOnSave(t);       // 保存成功：按盘上这份正文全量复查一遍语义（排在 edPaint 之后，别被切页的暂缓检查盖掉）
  } finally {
    if (ED.tabs.includes(t) && t.saveSeq === my) {
      t.saving = false;
      if (ED.active === t.path) edFoot(t);
    }
  }
}

$('#edSave').onclick = () => edSave('');
/* 复制内容：把这一页的完整正文塞进剪贴板（t.text 与 CM6／文本框恒同步，所以拿到的就是你此刻看到的这一版，
   没保存的改动也照复制）。只读文件同样能复制——「不能改」不影响「能拿走」。 */
$('#edCopy').onclick = async () => {
  const t = edCur();
  if (!t || !t.loaded) return;
  const txt = String(t.text == null ? '' : t.text);
  if (!txt) { edSetSt('这一页是空的，没有可复制的内容', 'err'); return; }
  let ok = false;
  try { await navigator.clipboard.writeText(txt); ok = true; } catch {
    // 剪贴板接口被拦（非安全上下文等）时走老路：借一个透明 textarea + execCommand
    try {
      const ta = document.createElement('textarea');
      ta.value = txt; ta.style.cssText = 'position:fixed;top:0;left:0;opacity:0';
      document.body.appendChild(ta); ta.select(); ok = document.execCommand('copy'); ta.remove();
    } catch { ok = false; }
  }
  edSetSt(ok ? `已复制全文（${txt.length} 个字符）` : '复制没成：浏览器拦了剪贴板，可以用 Ctrl+A、Ctrl+C', ok ? '' : 'err');
};
/* 反编译页签的两档切换（第五十七批）：「看字节码」＝javap -p -c 的助记符，「看反编译」＝回到源码级。
   换档就是重新问一次 /api/fs/decompile（引擎由参数点名，缓存按 mtime+size+engine 各存各的，二次切换零成本）。 */
$('#edByte').onclick = async () => {
  const t = edCur();
  if (!t || !t.loaded || !t.meta || !t.meta.decompiled) return;
  const want = t.meta.engine === 'javap' ? 'auto' : 'javap';
  const btn = $('#edByte');
  btn.disabled = true; btn.textContent = '切换中…';
  let r;
  try { r = await jget('/api/fs/decompile?path=' + encodeURIComponent(t.path) + '&engine=' + want); }
  catch (e) { btn.disabled = false; edPaint(); return; }
  btn.disabled = false;
  if (!r || r.error) { t.note = (r && r.error) || '切换没成功'; edPaint(); return; }
  t.text = edPlain(r.content); t.orig = t.text;
  t.meta = { size: r.size, chars: r.chars, mtime: r.mtime, charset: r.charset, bom: !!r.bom,
    eol: r.eol, editable: false, truncated: !!r.truncated,
    decompiled: true, engine: r.engine || '', engineNote: r.engineNote || '' };
  t.note = r.note || '';
  t.cmState = null; t.cmLang = '';      // 正文换了：CM 状态（撤销历史/着色）作废重建
  edSemInvalidate(t);
  edPaint();
};
// 内核开关：恒显当前档；CM6 加载失败时点一下是重试（正文与保存始终按同一份 t.text 走）
$('#edEngine').onclick = () => edEngineSet(edCMOn() ? 'ta' : 'cm');
edEnginePaint();
$('#edReload').onclick = async () => {
  const t = edCur();
  if (!t) return;
  if (t.text !== t.orig && !await ahConfirm('这一页有没保存的改动（' + edChangedLines(t.orig, t.text)
    + ' 行）。「重读磁盘版」会丢掉这些改动，改成显示盘上的那一份。确定？')) return;
  t.loaded = false; t.err = ''; t.conflict = false;
  edSetSt('还没保存', '');
  await edLoad(t);
};
$('#edSaveAs').onclick = async () => {
  const t = edCur();
  if (!t) return;
  const p = await ahPrompt('另存为：填一个还不存在的路径（默认在同一个目录里换个名字）。盘上原来那份不会被改。',
    t.path.replace(/(\.[^./\\]*)?$/, '.new$1'));
  if (p && p.trim()) edSave(p.trim());
};

/* ---------- 标签页与关闭 ---------- */
$('#edTabs').addEventListener('click', (e) => {
  const x = e.target.closest('[data-edx]');
  if (x) { e.preventDefault(); e.stopPropagation(); edClose(x.dataset.edx); return; }
  const nm = e.target.closest('[data-ed]');
  if (nm) { e.preventDefault(); edOpen(nm.dataset.ed); }
});
/** 批量关页（右键「关闭左边 / 右边 / 其它」用）。
 *  有没保存的一次问清、点取消整组都不动——和 edDropAll 同一口径，不搞成一页弹一次确认。
 *  keep 是右键点中的那一页：整组关完它还留着，就把当前页交给它，别跳回数组末尾那页。 */
async function edCloseMany(paths, keep) {
  const drop = new Set(paths.map(edTabOf).filter(Boolean));
  if (!drop.size) return;
  const dirty = [...drop].filter(t => t.loaded && t.text !== t.orig);
  if (dirty.length && !await ahConfirm(`要关掉 ${drop.size} 页，其中 ${dirty.length} 页还有没保存的改动，关掉就丢了（盘上还是原来的样子）。确定？`)) return;
  ED.tabs = ED.tabs.filter(t => !drop.has(t));
  if (!edTabOf(ED.active)) {
    const nt = edTabOf(keep) || ED.tabs[ED.tabs.length - 1];
    ED.active = nt ? nt.path : '';
    if (nt) nt.restore = true;
  }
  edMemSave();
  // 关到一页不剩也不关窗（用户点名）：窗口留在原地显示空态，左栏目录树还能点开别的文件；
  // 要关整扇窗口走右上角的 ✕（#fileClose）。
  if (!ED.tabs.length) { edCmDestroy(); edPaint(); return; }
  edPaint();
}
/** 把这一屏开着的所有标签页一次关掉——复用 edCloseMany，keep 传空就一页都不留；
 *  关完窗口留在空态（用户单独点名"全部关完也不关窗"），要关整扇窗走右上角的 ✕。 */
function edCloseAll() {
  if (!ED.tabs.length) return;
  edCloseMany(ED.tabs.map(t => t.path), '');
}
/** 标签页右键：按屏上从左到右那一排算「左边 / 右边 / 其它」（ED.tabs 的渲染顺序就是数组顺序）。
 *  三条一起摆，凑不够的那条不藏、置灰，并在悬停里说清是「左边没页」还是「只剩这一页」。 */
$('#edTabs').addEventListener('contextmenu', (e) => {
  const chip = e.target.closest('.edtab');
  const nm = chip && chip.querySelector('[data-ed]');
  if (!nm) return;                        // 标签栏空白处：不抢浏览器默认
  const p = nm.dataset.ed;
  const i = ED.tabs.findIndex(t => t.path === p);
  if (i < 0) return;
  e.preventDefault();
  const left = ED.tabs.slice(0, i).map(t => t.path);
  const right = ED.tabs.slice(i + 1).map(t => t.path);
  const others = ED.tabs.filter((_, j) => j !== i).map(t => t.path);
  const one = (n, what) => `关掉${what} ${n} 页（有没保存的会先问一句）`;
  ctxMenuShow([
    { label: `关闭左边（${left.length}）`, disabled: !left.length,
      title: left.length ? one(left.length, '左边') : `「${baseName(p)}」已经是最左边一页`,
      run: () => edCloseMany(left, p) },
    { label: `关闭右边（${right.length}）`, disabled: !right.length,
      title: right.length ? one(right.length, '右边') : `「${baseName(p)}」已经是最右边一页`,
      run: () => edCloseMany(right, p) },
    { label: `关闭其它（${others.length}）`, disabled: !others.length,
      title: others.length ? one(others.length, '除「' + baseName(p) + '」以外的') : '只剩这一页，没有其它可关',
      run: () => edCloseMany(others, p) },
    { label: `关闭所有（${ED.tabs.length}）`, disabled: !ED.tabs.length,
      title: '把这一屏开着的所有标签页一次关掉（有关没保存的会先问），不关窗',
      run: () => edCloseAll() },
  ], e.clientX, e.clientY);
});
function edDirtyCount() { return ED.tabs.filter(t => t.loaded && t.text !== t.orig).length; }
async function edClose(p) {
  const t = edTabOf(p);
  if (!t) return;
  if (t.loaded && t.text !== t.orig
    && !await ahConfirm(`「${t.name}」还有 ${edChangedLines(t.orig, t.text)} 行没保存。关掉就丢了，确定？`)) return;
  ED.tabs = ED.tabs.filter(x => x !== t);
  edRecentPush(p);
  if (ED.active === p) {
    ED.active = ED.tabs.length ? ED.tabs[ED.tabs.length - 1].path : '';
    const nt = edCur();                 // 换上来的这一页也回到它上次的位置
    if (nt) nt.restore = true;
  }
  edMemSave();
  // 最后一页关掉后窗口照样留着（用户点名：要关闭整扇窗请点右上角 ✕）。
  if (!ED.tabs.length) { edCmDestroy(); edPaint(); return; }
  edPaint();
}
/* 最近关闭的标签页（第六十五批，借鉴清单）：关掉的文件记一条（最多 20 条），头部那枚「⟲」点开
   菜单，点一条就重新打开（并从名单里摘掉）。只记在本机内存里——关掉的文件重开还是要现读盘，
   记持久化没有收益。 */
const ED_RECENT = [];
function edRecentPush(p) {
  const i = ED_RECENT.indexOf(p);
  if (i >= 0) ED_RECENT.splice(i, 1);
  ED_RECENT.unshift(p);
  if (ED_RECENT.length > 20) ED_RECENT.length = 20;
}
function edRecentMenu(x, y) {
  if (!ED_RECENT.length) { edFoldSay('还没有关过的标签页。关掉的文件会记在这里，点一下就重新打开。'); return; }
  ctxMenuShow(ED_RECENT.map(p => ({
    label: baseName(p), title: p,
    run: () => { const i = ED_RECENT.indexOf(p); if (i >= 0) ED_RECENT.splice(i, 1); edOpen(p, 0); },
  })), x, y);
}
$('#edRecent').onclick = (e) => edRecentMenu(e.clientX, e.clientY);
/** 空态里的「显示目录树并搜索文件」：左栏被收起时先摊开（本地偏好一起清掉），
 *  再把焦点放进「按文件名找」那个框——点这一下就是想直接挑文件。 */
function edEmptyTree() {
  if (EDFLAT.on) edFlatSet(false);
  edSideTreeApply(false);
  try { localStorage.setItem(ED_SIDE_KEY, ''); } catch { }
  edTreeEnter();
  const q = $('#edTreeQ');
  if (q) { try { q.focus(); q.select(); } catch (e) { /* 拿不到焦点不算坏 */ } }
}
/** 把这一批标签页整批丢掉（盘上不动）；有没保存的改动先问一句，用户点取消就什么都不做。
 *  收起弹屏＝这一批看完了：再打开文件不该先看见上一个工作区的那几页（用户点名的口径）。 */
async function edDropAll(ask) {
  if (!ED.tabs.length) return true;
  const n = edDirtyCount();
  if (n && ask && !await ahConfirm(`还有 ${n} 页没保存，收起会把它们的正文一起丢掉（盘上还是原来的样子）。确定？`)) return false;
  ED.tabs = []; ED.active = '';
  edMemSave();
  $('#edRes').hidden = true;
  edDefHide();
  edCmDestroy();          // 整批标签页都丢了：编辑视图一起卸掉，别把上一个工作区的正文留在内存里
  edPaint();
  return true;
}
/** 换了工作区：不在新落点下面的标签页全部丢掉——上一棵目录里的文件留在这一层，
 *  既点不动（文件树已经是新的）又占着标签栏。带改动的先问一句，别悄悄丢。 */
async function edSyncWsTabs(root) {
  if (!ED.tabs.length) return;
  const r = normAbs(root || '');
  const out = ED.tabs.filter(t => {
    const p = normAbs(t.path);
    return r && (p === r || p.startsWith(r.endsWith('/') ? r : r + '/'));
  });
  if (out.length === ED.tabs.length) return;
  const dirty = ED.tabs.filter(t => !out.includes(t) && t.loaded && t.text !== t.orig);
  if (dirty.length && !await ahConfirm(`换了工作区：另外 ${dirty.length} 页还有没保存的改动，跟着一起关掉（盘上不变）。确定？`)) return;
  ED.tabs = out;
  if (!edTabOf(ED.active)) {
    ED.active = out.length ? out[out.length - 1].path : '';
    const nt = edCur();                 // 顶上来的这一页回到它上次看的位置
    if (nt) nt.restore = true;
  }
  edMemSave();
  if (!ED.tabs.length) { $('#edRes').hidden = true; edDefHide(); edCmDestroy(); }
  // 标签全收走了也不关窗（用户点单：换工作区后左栏要当场换成新目录）：
  // 窗口与左栏留着，正文回到「没有打开的文件」，在新工作区里点文件就能接着看。
  edPaint();
}
$('#fileClose').onclick = async () => {
  if (!await edDropAll(true)) return;
  hideModal($('#fileModal'));
};
// 「关闭全部」那一枚原来挂的是同一段代码（edDropAll + 收窗），两枚并排是把同一件事摆两次，已并成一枚「关闭」。
/** 旧的两个入口继续能用：正文里的相对路径链接、文件树里的文件行，都调 openFile()。 */
function openFile(p) { return edOpen(p, 0); }
/** 结果正文里的路径链接（mdInline 包的 <a class="fp">）与文件树里的文件行共用这一个入口。
   用委托监听：消息流是不断重绘的，逐个绑又会出现「后渲染的点不动」——文件树刚踩过这个坑。 */
// 目录树文件行改双击打开（第六十八批）：同一套委托，只接树行；改动清单、命中名单、无 data-f 的行都不接。
document.addEventListener('dblclick', (e) => {
  const f = e.target.closest('.fsn.file');
  if (!f || f.dataset.open === 'diff' || f.classList.contains('edhit') || !f.dataset.f) return;
  // 包文件行（第八十二批）：双击＝展开包内条目——原文件是压缩字节，开成标签页只会看到一句报错。
  // 箭头上连点的两次已经被单击委托各展开/收起过一次，这里不重复 toggle。
  if (f.classList.contains('jarfile')) {
    if (!e.target.closest('.jarx')) (f.closest('#edTree') ? edTreeToggle : fsToggle)(f);
    return;
  }
  openFile(f.dataset.f);
});
document.addEventListener('click', (e) => {
  // 勾选方块排在文件行之前判：不然点方块会连带把文件正文打开
  const pk = e.target.closest('.cpick');
  if (pk) { e.preventDefault(); e.stopPropagation(); pickToggle(pk); return; }
  // 提交/全选/清空都走同一套委托，按钮是随面板重绘出来的，不适合逐个绑
  const act = e.target.closest('[data-vcs-act]');
  if (act) {
    e.preventDefault();
    const what = act.dataset.vcsAct, id = act.dataset.task || '';
    if (what === 'commit-fs') openCommit('fs', '');
    else if (what === 'fs-clear') { fsSel.clear(); fsApplySel(); }
    else if (what === 'commit-task' || what === 'add-task') openCommit('task', id);
    else if (what === 'task-all') taskPickAll(id);
    else if (what === 'task-clear') taskPickClear(id);
    else if (what === 'add-one') addOneFile(id, act.dataset.p || '');
    else if (what === 'fs-add-one') fsVcsAdd([act.dataset.p || ''], act);
    else if (what === 'fs-add-dir') fsVcsAdd([act.dataset.p || ''], act);   // 目录那一枚交的是目录本身，递归由后端那条命令自己管
    else if (what === 'fs-add-group') fsVcsAddGroup(act);
    else if (what === 'fs-del-group') fsDelGroupChecked(act);
    else if (what === 'push-repo') openCommit('fs', '', [act.dataset.repo || '']);
    else if (what === 'push-now-repo') vcPushRepo(act.dataset.repo || '');
    else if (what === 'undo-commit-repo') vcUndoCommit(act.dataset.repo || '', act.dataset.ahead || 0);
    else if (what === 'use-msg') vcUseMsg(act.dataset.msg || '');
    else if (what === 'ws-diff') openWsDiff(act.dataset.path || '');
    else if (what === 'mvn-open') openMvn(act.dataset.path || '');
    return;
  }
  const a = e.target.closest('a.fp');
  if (a) { e.preventDefault(); openFile(a.dataset.file); return; }
  const f = e.target.closest('.fsn.file');
  if (f) {
    // 改动清单（工作区「文件」抽屉那一页）点文件＝直接开成编辑器页签（第七十六批，用户点单：
    // 编辑器已有未提交改动底色，对比不再是默认动作）；两栏对比没收走——右键这一行就有。
    if (f.dataset.open === 'diff') { openFile(f.dataset.f); return; }
    // 目录树里的文件行改为双击才打开（第六十八批，用户点单）：单击只记焦点/高亮，好按 Ctrl+C。
    // 「按文件名找」的命中行（.edhit）照旧单击开；没有 data-f 的行（改动清单里收起的幻影名单）维持原样。
    if (f.classList.contains('edhit') || !f.dataset.f) { openFile(f.dataset.f); return; }
    return;
  }
  // 改动文件那一行的「打开全文对比」在 <summary> 里：不 preventDefault 就会一边打开弹层一边把折叠条收起
  const d = e.target.closest('a.dfull');
  if (d) { e.preventDefault(); openFullDiff(d.dataset.task, d.dataset.p); return; }
  // 对比界面的两颗「复制这一栏全文」：左右各一，取的是 fdCtx.rows 那份完整正文，不是屏幕上折剩下的那份
  const sc = e.target.closest('[data-fdside]');
  if (sc) { e.preventDefault(); fdCopySide(sc); return; }
  // 改动块每一侧的「复制这一侧」：只拷这一块里可见的那几行，行号与 +／− 记号不带走
  const hc = e.target.closest('[data-sidecopy]');
  if (hc) {
    e.preventDefault();
    const sd = hc.closest('.side');
    copySay(hc, sd ? hunkSideText(sd) : '', sd ? '这一侧已复制' : '没找到这一侧');
    return;
  }
  // 赛马／串联并排的每一栏：一栏一颗，拷这一栏自己的完整结论（栏是随任务详情重绘的，走委托）
  const cc = e.target.closest('[data-colcopy]');
  if (cc) {
    e.preventDefault();
    const col = cc.closest('.col');
    copySay(cc, col ? colText(col) : '', col ? '这一栏已复制' : '没找到这一栏');
    return;
  }
  // 逐段覆盖那颗钮：必须在 .fdmore／.fdtick 之前接住，它自己就是一条横排，不该被行内跳转口径吃掉。
  const fw = e.target.closest('.fdtake');
  if (fw) { e.preventDefault(); fdWrite(Number(fw.dataset.lo), Number(fw.dataset.hi), fw); return; }
  const g = e.target.closest('.fdmore');
  if (g) { fdCtx.open.add(g.dataset.g); fdPaint(); return; }
  // 标尺上的短横＝那一处改动：点它直接跳过去（跳完重画时序号仍对得上，因为标尺与行同一套计数）
  const tk = e.target.closest('.fdtick');
  if (tk) { e.preventDefault(); fdGoto(Number(tk.dataset.ch)); }
});
/* 提交弹窗里那些能点开的文件行带 role="button" + tabindex：键盘 Tab 到它上面再按 Enter/空格
   也得跟鼠标点一下一样打开对比，div 自己不会像 <button> 那样把 Enter 变成 click。 */
document.addEventListener('keydown', (e) => {
  if (e.key !== 'Enter' && e.key !== ' ' && e.key !== 'Spacebar') return;
  const r = e.target && e.target.closest && e.target.closest('.vcline[data-vcs-act="ws-diff"]');
  if (!r) return;
  e.preventDefault();
  openWsDiff(r.dataset.path || '');
});
// 文件正文看够了，直接切到「相对已提交版本」的改动对比（同一个文件，两件事分开看）。
// 编辑器这层不收：改动对比弹层盖在它上面，关掉对比就回到刚才那一页，不用重开文件。
$('#fileDiff').onclick = () => {
  const t = edCur();
  if (t) openWsDiff(t.path);
};
// Markdown 那一档在「渲染」与「能改的那一份」之间切；只读文件切到纯文本视图。
$('#fileMd').onclick = () => {
  const t = edCur();
  if (!t || !t.loaded) return;
  edStashView();                       // 从编辑切到渲染前也记一下，切回来还在原处
  if (t.md) t.view = t.view === 'md' ? (t.meta.editable ? 'edit' : 'src') : 'md';
  else if (t.tbl) t.view = t.view === 'tbl' ? 'edit' : 'tbl';
  else return;
  fileCtx.rendered = t.view === 'md';
  edPaint();
};
/** CSV/TSV 表格化（第六十五批补，借鉴清单 10）：前 300 行 × 前 40 列摊成表格，超了明说只显示前多少。
 *  解析带引号状态机：双引号包裹的段里逗号/制表符不切列、"" 转义成一个引号——xlsx 导出的标准形态。
 *  空行整行保留为空（表格语义里有空行不代表文件到头了）。编辑走头部「查看原文」。 */
function tblHtml(text, path) {
  const delim = /\.tsv$/i.test(path) ? '\t' : ',';
  const lines = String(text || '').replace(/\r\n?/g, '\n').split('\n');
  while (lines.length && !lines[lines.length - 1]) lines.pop();
  const CAP_R = 300, CAP_C = 40;
  const parse = (line) => {
    const cells = []; let cur = '', q = false;
    for (let i = 0; i < line.length; i++) {
      const ch = line[i];
      if (q) { if (ch === '"') { if (line[i + 1] === '"') { cur += '"'; i++; } else q = false; } else cur += ch; }
      else if (ch === '"') q = true;
      else if (ch === delim) { cells.push(cur); cur = ''; }
      else cur += ch;
    }
    cells.push(cur);
    return cells.slice(0, CAP_C);
  };
  const rows = lines.slice(0, CAP_R).map(parse);
  const maxC = rows.reduce((m, r) => Math.max(m, r.length), 0);
  const head = rows.length ? rows[0] : [];
  const body = rows.slice(1);
  const note = `<div class="hint">表格化只读预览：共 ${lines.length} 行${lines.length > CAP_R ? `，只显示前 ${CAP_R} 行` : ''}`
    + `${maxC > CAP_C ? `、每行只显示前 ${CAP_C} 列` : ''}；分隔符＝${delim === '\t' ? '制表符（TSV）' : '逗号（CSV）'}，`
    + `引号内的分隔符不切列。要编辑切头部「查看原文」。</div>`;
  const table = rows.length
    ? `<div class="tblwrap"><table class="tb tblprev"><tr>${head.map(h => `<th>${esc(h)}</th>`).join('')}</tr>`
      + body.map(r => `<tr>${r.map(c => `<td>${esc(c)}</td>`).join('')}</tr>`).join('') + '</table></div>'
    : '<div class="muted">空表格。</div>';
  return note + table;
}
/** 一处「复制」按钮的通用动作：拿到文本 → 写剪贴板 → 按钮上念一句回执，1.2 秒后回到原文。
 *  剪贴板写不进去（非安全上下文、焦点不在页面上）时退回 prompt 让你自己全选，绝不静默失败。
 *  按钮文字在重绘之前抄进 data-label，回执完照着它还原——重绘会换掉节点，还原不能靠闭包记着旧文字。 */
async function copySay(btn, text, say) {
  const v = String(text == null ? '' : text);
  if (!btn.dataset.label) btn.dataset.label = btn.textContent;
  try { await navigator.clipboard.writeText(v); btn.textContent = say; }
  catch (e) { ahPrompt('剪贴板没能写进去，手动复制这一段：', v); return; }
  setTimeout(() => { btn.textContent = btn.dataset.label; }, 1200);
}
/** 复制某一栏的整份正文：从 fdCtx.rows 现取，不拿屏幕上那一份——默认「只看改动附近」是折叠的，
 *  DOM 里根本没有中间那些未改动的行，照 DOM 拷等于拷出一份缺了腰的文件。 */
function fdSideText(side) {
  const rows = (fdCtx && fdCtx.rows) || [];
  return rows.map(r => (r ? r[side] : null)).filter(s => s != null)
    .map(s => (s.text == null ? '' : String(s.text))).join('\n');
}
async function fdCopySide(btn) {
  const side = btn.dataset.fdside === 'new' ? 'n' : 'o';
  const txt = fdSideText(side);
  if (!txt) return copySay(btn, '', '这一栏没有正文');
  await copySay(btn, txt, btn.dataset.fdside === 'new' ? '右栏全文已复制' : '左栏全文已复制');
}
/** 改动块那一侧的几行：行号与打头的 +／−／空格 记号都不带走，占位的空行也不带。 */
function hunkSideText(sideEl) {
  return [...sideEl.querySelectorAll('.ln')].filter(r => !r.classList.contains('blank'))
    .map(r => { const s = r.lastElementChild; return s ? String(s.textContent).slice(1) : ''; }).join('\n');
}
/** 赛马／串联并排的每一栏也各给一颗：一栏一份完整结论，别把两栏混着拷。
    取的是<b>原文</b>——Markdown 那一档读 <code>pre.mdsrc>（渲染前那一份），不是屏幕上带标签的渲染结果。 */
const colCopyBtn = () => `<button type="button" class="ghost mini colcopy" data-colcopy
    title="复制这一栏（这一个 Agent／这一段）的完整结论原文，不带别栏的。渲染过的 Markdown 拷出来是它原本的写法。">复制这一栏</button>`;
function colText(col) {
  const src = col.querySelector('pre.mdsrc');
  if (src) return src.textContent;
  const b = col.querySelector('.body');
  return b ? b.textContent : '';
}
/** 复制头部那一行或右边那颗按钮要拿的那一段：两处都从 edCur() 现取，不拿屏幕上截短的那份。
    行本身只给**文件名**，整条绝对路径归按钮——同一件事摆两个入口是重复，用户点名要分开。 */
async function edCopyPath(btn, pick, say, restore) {
  const t = edCur();
  if (!t) return;
  const v = String(pick(t) || '');
  try { await navigator.clipboard.writeText(v); btn.textContent = say; }
  catch (e) { ahPrompt('手动复制这一段：', v); return; }
  setTimeout(restore, 1200);
}
$('#fileCopy').onclick = () => edCopyPath($('#fileCopy'), t => t.path, '完整路径已复制',
  () => { $('#fileCopy').textContent = '复制完整路径'; });
// 路径这一行本身也能点：头部只显示文件名，这一颗就只复制文件名（要整条路径点右边那颗按钮）
$('#filePath').onclick = () => {
  if (edJustDragged) { edJustDragged = false; return; }   // 这一下是拖窗口松手，不是点文件名
  edCopyPath($('#filePath'), t => baseName(t.path), '文件名已复制', () => edPathPaint(edCur()));
};
// 在左栏树里定位当前文件：展开它的所有父目录、滚到那一行并短暂高亮（不是按文件名另搜一遍）
$('#fileLocate').onclick = () => { edLocateCurrent(); };
/* 一键折方法／展开全部：调内核里的 foldMethods / unfoldAll，和 Ctrl+Alt-[ 、Ctrl+Alt+] 是同一条命令，
   不是另写一套折叠逻辑。折的范围只认「方法/函数声明」那一层（类头、字段、方法签名照旧摊着），
   所以折完仍然能一行行扫方法名；单个方法照旧点行号旁的折叠标记。
   折叠状态挂在每个标签页自己的 EditorState 上，切标签、切渲染视图都原样还在。
   一个都没认出来时不干沉默的事：把原因写在状态行上，别让用户以为按钮坏了。 */
function edFoldSay(msg) {
  const note = $('#fileNote');
  if (!note) return;
  note.hidden = false; note.className = 'box info'; note.textContent = msg;
  clearTimeout(edFoldSay.timer);
  edFoldSay.timer = setTimeout(() => { note.hidden = true; }, 3200);
}
$('#edFoldMethods').onclick = () => {
  if (!EDCM.view || !window.AHCM || !AHCM.foldMethods) return;
  const r = AHCM.foldMethods(EDCM.view);
  if (r.folded) {
    edFoldSay(`折了 ${r.folded} 个方法（类头、字段与方法签名照旧摊着）。`
      + (r.parsed ? '' : '注：这篇太长，语法树还没解析完，只收了已经解析到的那一段——稍等再点一次会更全。'));
  } else {
    edFoldSay('这一页没认出方法级的折叠点：Java/JS/TS/Python 的方法与函数、'
      + 'XML/HTML 根元素下的第一层元素才算（纯文本与 Markdown 也没有）。单个块仍可点行号旁的折叠标记。');
  }
};
$('#edUnfoldMethods').onclick = () => {
  if (!EDCM.view || !window.AHCM || !AHCM.unfoldAll) return;
  if (AHCM.unfoldAll(EDCM.view)) return;
  edFoldSay('现在没有折叠着的块——上面「折方法」「全部折叠」点一下，或点行号旁边的折叠标记单个折。');
};
/* 全部折叠（第七十二批）：PL/SQL 文件把每个顶层块收成一行行（BEGIN/END、IF/END IF、LOOP/END LOOP、
   CASE/END），嵌套块靠行号旁的折叠标记单个收。折叠范围是内核里 PL/SQL 词法扫描给的，
   不是 Java 方法那套语法树——所以这颗按钮对 .prc/.pkb/.fnc 等文件才是主角。 */
$('#edFoldAll').onclick = () => {
  if (!EDCM.view || !window.AHCM || !AHCM.foldAll) return;
  const n = AHCM.foldAll(EDCM.view);
  if (n) { edFoldSay(`折了 ${n} 个顶层块（嵌套的块点行号旁的折叠标记单个收，「展开全部」一键摊回）。`); return; }
  edFoldSay('这一页没有可折叠的块：按块折叠认 BEGIN…END、IF…END IF、LOOP…END LOOP、CASE…END'
    + '（只在 PL/SQL 类文件生效），Java/JS/TS/Python 走上面「折方法」。单个块仍可点行号旁的折叠标记。');
};
for (const name of ['wrap', 'ws']) {
  const b = document.getElementById(ED_OPT_BTN[name]);
  if (b) b.onclick = () => edOptSet(name, !edOptGet(name));
}

/* ---------- 全屏查看 ----------
   拖拽把手（.edbox 的 resize:both）是用户已有的能力，全屏不许把它没收：
   进全屏前把内联宽高摘下来存着（浏览器拖动就是写内联样式），退出时原样写回去。
   不靠 !important 顶内联样式——那样退出后用户自己拖的那一档就永久丢了。
   浮窗那一份（拖到哪儿＝left/top，以及 .pos 这个定位档）同理一起存、一起还：
   全屏不是「把窗口挪回中心」，退出后用户还是该看见自己刚才摆好的那一屏。 */
/* ---------- 编辑器摆放方式：分屏靠左/靠右 + 悬浮 + 一键显隐（用户拍板：方案 A 改造 + 保留弹屏 + B 方案） ----------
   三档共用同一个 #fileModal：
   - 分屏（left/right）：窗口 fixed 贴侧边，.main 加同宽 margin 真·变窄重排、不再被盖住；
     中间 #edDockSplit 拖动改宽窄，宽窄与左右选择记在 localStorage。
   - 悬浮（float）：沿用原来的非模态浮窗（可拖、可拽大小、记住位置），没盖住的主页面照常点。
   - 一键显隐：收起后贴右边缘出一条竖条（#edEdge），点它或按 Alt+E 原位展开/收起。
   状态只有 EDDK.side / EDDK.w 一份；所有显隐、全屏、收起、窗口缩放出口最后都调 edDockSync。 */
const ED_DOCK_KEY = 'agenthub.edDock';
const EDDK = { side: 'right', w: 0 };
function edDbDefaultW() { return Math.min(700, Math.max(420, Math.round(innerWidth * 0.42))); }
function edDbWidthMax() { return Math.min(1100, Math.max(320, Math.round(innerWidth * 0.72))); }
function edDbWidthClamp(w) {
  const n = Number(w) || edDbDefaultW();
  return Math.round(Math.max(280, Math.min(n, edDbWidthMax())));
}
function edDbPrefsLoad() {
  let s = null;
  try { s = JSON.parse(localStorage.getItem(ED_DOCK_KEY) || 'null'); } catch (e) { s = null; }
  if (s && (s.side === 'left' || s.side === 'right' || s.side === 'float')) EDDK.side = s.side;
  const n = s && Number(s.w);
  EDDK.w = edDbWidthClamp(n > 0 ? n : edDbDefaultW());
}
function edDbPrefsSave() {
  try { localStorage.setItem(ED_DOCK_KEY, JSON.stringify({ side: EDDK.side, w: Math.round(EDDK.w) })); } catch (e) { /* 隐私模式：本次会话内有效 */ }
}
function edDockActive() {
  const m = $('#fileModal');
  return !!m && !m.hidden && (EDDK.side === 'left' || EDDK.side === 'right') && !edFullIsOn();
}
/** 把当前摆放状态同步到 DOM：html 上的让位类、弹层的固定定位类、分隔条、CSS 变量。
    返回此刻是否处于分屏态。收起/关闭/全屏/切回悬浮时自动把主页面边距与分隔条收回。 */
function edDockSync() {
  const html = document.documentElement;
  const m = $('#fileModal'), box = edBoxEl(), split = $('#edDockSplit');
  const on = edDockActive();
  const isR = on && EDDK.side === 'right', isL = on && EDDK.side === 'left';
  html.classList.toggle('ed-dock-r', isR);
  html.classList.toggle('ed-dock-l', isL);
  if (m) {
    m.classList.toggle('ed-docked', on);
    m.classList.toggle('ed-dock-right', isR);
    m.classList.toggle('ed-dock-left', isL);
  }
  if (on) {
    EDDK.w = edDbWidthClamp(EDDK.w);
    const main = document.querySelector('.main');
    const r = main ? main.getBoundingClientRect() : { top: 0, height: innerHeight };
    html.style.setProperty('--ed-dock-w', EDDK.w + 'px');
    html.style.setProperty('--ed-dock-top', Math.max(0, Math.round(r.top)) + 'px');
    html.style.setProperty('--ed-dock-h', Math.max(120, Math.round(r.height)) + 'px');
    // 分屏用固定定位接管窗口：摘掉浮窗留下的 left/top/宽高与 .pos；浮窗摆位仍在 localStorage 里，切回悬浮原样还原
    if (box && (box.classList.contains('pos') || box.style.left || box.style.top || box.style.width
      || box.style.height || box.style.right || box.style.bottom)) {
      box.classList.remove('pos');
      box.style.left = box.style.top = box.style.width = box.style.height = box.style.right = box.style.bottom = '';
    }
    if (split) split.hidden = false;
    if (typeof edSideApply === 'function' && document.querySelector('#fileModal .edside')) edSideApply(EDSIDE.w, false);
  } else {
    html.style.removeProperty('--ed-dock-w');
    html.style.removeProperty('--ed-dock-top');
    html.style.removeProperty('--ed-dock-h');
    if (split) split.hidden = true;
  }
  edModePaint();
  return on;
}
function edModePaint() {
  for (const [k, sel] of [['left', '#edModeLeft'], ['right', '#edModeRight'], ['float', '#edModeFloat']]) {
    const b = $(sel); if (!b) continue;
    const on = EDDK.side === k;
    b.classList.toggle('on', on);
    b.setAttribute('aria-pressed', on ? 'true' : 'false');
  }
  const grab = $('#edHead > b');
  if (grab) grab.title = EDDK.side === 'float'
    ? '按住这一块（或按文件名）拖动窗口；右下角能拽宽拽高；双击回到居中。全屏时不能拖，先点右上角 ⛶ 退出全屏。'
    : '当前为分屏模式：窗口贴在侧边；拖中间分隔条改宽窄，或点这一排「靠左 / 靠右 / 悬浮」随时切换。全屏时不能拖，先点右上角 ⛶ 退出全屏。';
}
/** 套用当前摆放：分屏走 edDockSync；悬浮额外还原记住的位置/大小。 */
function edModeApply() {
  edDockSync();
  if (EDDK.side === 'float') {
    const box = edBoxEl();
    if (box && !edFullIsOn()) edFloatApply();
  }
}
function edSetMode(side) {
  if (side !== 'left' && side !== 'right' && side !== 'float') return;
  // 从悬浮切去分屏前，把当前浮窗摆位再量一次存好（拖拽/缩放时已存，这里兜底）
  if (EDDK.side === 'float' && side !== 'float') {
    const box = edBoxEl();
    if (box && box.classList.contains('pos') && !box.classList.contains('edfull')) {
      const r = edFloatRead(); if (r) edfltSave(r);
    }
  }
  EDDK.side = side;
  if (side !== 'float') EDDK.w = edDbWidthClamp(EDDK.w);
  edDbPrefsSave();
  if (edFullIsOn()) edFullSet(false);   // 全屏里点摆放按钮：先退出全屏，再套用新的摆放
  edModeApply();
}
/** 从「收起」还原：收起只是藏起来，标签页、光标、滚动位置都在；按当前摆放方式原样还原。
 *  没有任何标签页时也能还原（用户点名：Alt+E 在任意菜单都能打开编辑框，打开后自己再去开文件）。 */
function edRestore() {
  EDOCK.min = false;
  showModal($('#fileModal'));
  edModeApply();
  edDockPaint();
  const er = $('#edRecent'); if (er) er.hidden = false;
  if (!ED.tabs.length) {
    edResSessPaint();
    edSideApply(EDSIDE.w, false);
    edTreeEnter();
    edPaint();
    // 左栏没被收起就把焦点直接放进「按文件名找」，空窗口打开就能敲字挑文件
    const bodyEl = document.querySelector('#fileModal .edbody');
    if (bodyEl && !bodyEl.classList.contains('ednoside')) {
      const q = $('#edTreeQ');
      if (q) { try { q.focus(); } catch (e) { /* 拿不到焦点不算坏 */ } }
    }
    return true;
  }
  if (edCMOn() && EDCM.view) { try { EDCM.view.focus(); } catch (e) { /* 抢不到焦点不算坏 */ } }
  return true;
}

const ED_FULL_KEY = 'agenthub.edFull';
let edFullSaved = null;
function edFullIsOn() { const b = document.querySelector('#fileModal .edbox'); return !!b && b.classList.contains('edfull'); }
function edFullSet(on) {
  const box = document.querySelector('#fileModal .edbox'), b = $('#edFull');
  if (on) {
    edFullSaved = { w: box.style.width, h: box.style.height, pos: box.classList.contains('pos'),
      x: box.style.left, y: box.style.top, r: box.style.right, bt: box.style.bottom };
    box.style.width = box.style.height = box.style.left = box.style.top = box.style.right = box.style.bottom = '';
    box.classList.remove('pos');
  } else {
    const s = edFullSaved || {};
    box.style.width = s.w || '';
    box.style.height = s.h || '';
    box.style.left = s.x || '';
    box.style.top = s.y || '';
    box.style.right = s.r || '';
    box.style.bottom = s.bt || '';
    box.classList.toggle('pos', !!s.pos);
    edFullSaved = null;
  }
  box.classList.toggle('edfull', on);
  // 全屏铺满整屏时不再分屏让边距：进场摘掉、退出按当前摆放（分屏/悬浮）还原；
  // 显隐类与分隔条全由 edDockSync 这一个出口同步。
  edDockSync();
  // 图标化（第六十六批）：icon 恒 ⛶，全屏态描边强调（.on），当前态在 title
  b.classList.toggle('on', !!on);
  b.title = on ? '⛶ 退出全屏，回到进全屏之前那一档宽高与位置（包括你自己拖出来的大小、拖到哪儿）'
    : '整屏铺开这一层，正文与行号跟着长满整个窗口；再点一下退出，退出后你在角上手动拖出来的宽高、以及把窗口拖到哪儿，都原样还给你（这个偏好会记住，重开还是全屏）';
  try { localStorage.setItem(ED_FULL_KEY, on ? '1' : '0'); } catch (e) { /* 隐私模式：本次会话内有效 */ }
}
$('#edFull').onclick = () => edFullSet(!edFullIsOn());
edDbPrefsLoad();
try { if (localStorage.getItem(ED_FULL_KEY) === '1') edFullSet(true); } catch (e) { }
edModePaint();

/* ================= 编辑器浮窗：非模态、可拖、可收到角落（第三十二批，方案 A+C） =================
   用户提的那件事：弹层和主页面只能同时操作一个，要回主页面就得先把弹层关掉。根因不在编辑器，
   在 .modal 那一整屏遮罩——它把框外每一寸点击都吃掉了（style.css 的 .modal{position:fixed;inset:0}）。
   编辑器这一层改挂 .modal.float：遮罩透明且不接事件，只有框本身接事件，主页面全程可操作。
   状态本来就不会因为藏起来而丢（标签页与每页的 CodeMirror 状态脱离显隐存活，见 edClose/edDropAll），
   所以这里只做「让开」这一件事：① 窗口能拖走、能拽大；② Esc／「收到角落」把它收成右下角一条胶囊，
   点胶囊原位还原；③ 「关闭／胶囊上的 ×」还是原来那个真放下这一批的动作，一个字没少。
   （第三十三批：头部那枚「关闭全部」和「关闭」挂的是同一段代码，并成一枚；「收到角落」换成小图标，
   长说明留在悬停话与 aria-label 里；头部那一行连大小和字符数也不显示了，收进悬停话。） */
const EDFLT_KEY = 'agenthub.edFloatBox';
const EDOCK = { min: false };
let edJustDragged = false;   // 拖完松手那一下的 click 别当成点文件名（否则一拖就弹「文件名已复制」）；下一次按下即清
function edBoxEl() { return document.querySelector('#fileModal .edbox'); }
function edfltLoad() {
  try { return JSON.parse(localStorage.getItem(EDFLT_KEY) || 'null'); } catch (e) { return null; }
}
function edfltSave(b) {
  try {
    if (!b) localStorage.removeItem(EDFLT_KEY); else localStorage.setItem(EDFLT_KEY, JSON.stringify(b));
  } catch (e) { /* 隐私模式写不进：本次窗口内还能拖，只是下次不带位置 */ }
}
/** 夹回视口里：横着至少留 140px 在屏内（不然把手和标题都被推到看不见），竖着顶边不许推到屏外。 */
function edFloatClamp(b) {
  const w = Math.round(Math.min(Math.max(b.w || 900, 380), Math.max(380, innerWidth - 12)));
  const h = Math.round(Math.min(Math.max(b.h || 560, 220), Math.max(220, innerHeight - 12)));
  const x = Math.round(Math.max(Math.min(b.x || 40, innerWidth - 140), 140 - w));
  const y = Math.round(Math.max(Math.min(b.y || 80, innerHeight - 40), 0));
  return { x, y, w, h };
}
/** 把一份「位置＋宽高」写到窗口上；全屏那一档不掺和（宽高由 .edfull 写死成视口）。 */
function edFloatBox(put) {
  const box = edBoxEl();
  if (!box || box.classList.contains('edfull')) return;
  if (!put) { box.classList.remove('pos'); box.style.left = box.style.top = box.style.bottom = ''; return; }
  // 一旦要按 left/top 定位就切到 .pos：同时把宽高摊成显式的——
  // 不然 position:absolute 会按内容重新收缩尺寸，用户看到的是「一拖就跳一下」。
  box.classList.add('pos');
  box.style.width = put.w + 'px';
  box.style.height = put.h + 'px';
  box.style.left = put.x + 'px';
  box.style.top = put.y + 'px';
  box.style.right = 'auto';
  box.style.bottom = 'auto';
}
/** 打开编辑器时套用上次的摆位。没记过就什么都不做——仍旧由 flex 居中，和新开一个窗口一样。 */
function edFloatApply() {
  const b = edfltLoad();
  if (!b) return;
  edFloatBox(edFloatClamp(b));
}
/** 量眼下这一份（不管有没有拖过，量到的都是屏幕上真实那一档）。 */
function edFloatRead() {
  const box = edBoxEl();
  if (!box) return null;
  const r = box.getBoundingClientRect();
  return { x: Math.round(r.left), y: Math.round(r.top), w: Math.round(r.width), h: Math.round(r.height) };
}
(function edFloatBind() {
  const head = $('#edHead');
  if (!head) return;
  let drag = null;
  const skip = (e) => e.target.closest('button, input, select, textarea, a, label, .gsrow');
  /* 拖动按「真拖了才算」：按下只挂住，超过 4px 位移才转成拖动。
     早前一按下就 preventDefault + setPointerCapture，指针捕获会把 click 事件送到 head 上，
     头部里任何不是 button 却自己带点击行为的行（路径那一行）就永远点不动——
     用户看见的是「点了没反应」。监听挂在 window 上，不需要指针捕获。 */
  head.addEventListener('pointerdown', (e) => {
    if (e.button !== 0 || skip(e)) return;   // 头部那一排控件各有自己的用途，只在空白处/标题/文件名上按下来才拖
    edJustDragged = false;                   // 新的一次按下：上一次拖动留下的 suppress 立刻作废
    const box = edBoxEl();
    if (!box || box.classList.contains('edfull') || $('#fileModal').classList.contains('ed-docked')) return;   // 全屏/分屏没有「拖到哪儿」可言
    const r = box.getBoundingClientRect();
    drag = { dx: e.clientX - r.left, dy: e.clientY - r.top, x0: e.clientX, y0: e.clientY, on: false, box, pid: e.pointerId };
  });
  const move = (e) => {
    if (!drag) return;
    const box = drag.box, w = box.offsetWidth;
    if (!drag.on) {
      if (Math.abs(e.clientX - drag.x0) < 4 && Math.abs(e.clientY - drag.y0) < 4) return;
      if (box.classList.contains('edfull')) { drop(); return; }
      drag.on = true;
      e.preventDefault();
      // 真拖起来之后才捕获指针：拖出浏览器窗口/拖到屏幕边缘也继续跟手，
      // 且 click 不会落回文件名那一行（按下那一刻不捕获，正常点击照旧能复制文件名）。
      try { head.setPointerCapture(drag.pid); } catch (err) { /* 合成事件/老浏览器没有指针捕获也能拖 */ }
      try { const s = window.getSelection && getSelection(); if (s && s.rangeCount) s.removeAllRanges(); } catch (err) { /* 没有选区可清 */ }
      if (!box.classList.contains('pos')) edFloatBox({ x: box.getBoundingClientRect().left, y: box.getBoundingClientRect().top, w, h: box.offsetHeight });
      box.classList.add('dragging');
    }
    box.style.left = Math.round(Math.max(140 - w, Math.min(e.clientX - drag.dx, innerWidth - 140))) + 'px';
    box.style.top = Math.round(Math.max(0, Math.min(e.clientY - drag.dy, innerHeight - 40))) + 'px';
  };
  const drop = () => {
    if (!drag) return;
    const wasOn = drag.on, box = drag.box, pid = drag.pid;
    drag = null;
    if (wasOn) { try { if (head.hasPointerCapture(pid)) head.releasePointerCapture(pid); } catch (err) { /* 已释放 */ } }
    if (!wasOn) return;                     // 没拖起来＝一次点击，什么都不写、什么都不改
    box.classList.remove('dragging');
    edJustDragged = true;
    edfltSave(edFloatRead());      // 松手才写本地，拖动过程不刷 localStorage
  };
  window.addEventListener('pointermove', move);
  window.addEventListener('pointerup', drop);
  window.addEventListener('pointercancel', drop);
  // 右下角那枚 resize 把手是浏览器自己处理的，没有任何回调可以挂；所以在窗口上收一次 mouseup：
  // 只有已经手动摆过位置（.pos）才写，免得用户什么都没拖就把「居中那一档」冻结成固定坐标。
  // 不补这一笔的话「拽宽拽高」白拽——一刷新宽高就没了。
  const box0 = edBoxEl();
  if (box0) box0.addEventListener('mouseup', () => {
    if ($('#fileModal').classList.contains('ed-docked')) return;   // 分屏没有浮窗那套可拖宽高
    if (box0.classList.contains('pos') && !box0.classList.contains('dragging')) edfltSave(edFloatRead());
  });
  // 双击头部＝回到默认那一档（居中、宽高由内容定）。拖乱了想复原，不必手动把角拽回去。
  head.addEventListener('dblclick', (e) => {
    if (skip(e)) return;
    const box = edBoxEl();
    if (!box || box.classList.contains('edfull') || $('#fileModal').classList.contains('ed-docked')) return;
    edFloatBox(null);
    box.style.width = box.style.height = box.style.right = box.style.bottom = '';
    edfltSave(null);
  });
})();
// 视口变了：分屏时重夹宽度并重算侧边尺寸；悬浮时把窗口夹回屏内（只改位置，不动用户自己拽的宽高）
addEventListener('resize', () => {
  const fm = $('#fileModal');
  if (fm && !fm.hidden && EDDK.side !== 'float' && !edFullIsOn()) {
    const w = edDbWidthClamp(EDDK.w);
    if (w !== EDDK.w) { EDDK.w = w; edDbPrefsSave(); }
    edDockSync();
  }
  const box = edBoxEl();
  if (!box || fm.hidden || !box.classList.contains('pos') || box.classList.contains('edfull')
    || fm.classList.contains('ed-docked')) return;
  edFloatBox(edFloatClamp(edFloatRead()));
});

/** 收起后的入口：贴在右边缘的竖条（B 方案一键显隐）。用户主动收起、且窗口确实藏着就露出来——
    零页也照样露（空窗口收起后同样能用 Alt+E 或点竖条还原）。三档信息全恒显
    （还开着几页、有没有没保存的用状态色），点竖条或按 Alt+E 原位展开，× 才是真放下这一批（有没保存的先问一句）。 */
function edDockPaint() {
  const d = $('#edDock'), edge = $('#edEdge');
  const show = EDOCK.min && $('#fileModal').hidden;
  // 收起后的入口统一收到右边缘竖条：旧右下角胶囊不再同时显示，避免两个入口各报一套状态。
  // （DOM 与字段照旧保留并同步，还原/关闭/计数能力一条没少，只是搬到了竖条上。）
  if (d) d.hidden = true;
  if (edge) edge.hidden = !show;
  // 编辑器开/关这一下也要重画那一轮：开着写代码框底栏、收起或关掉换回竖条。
  // 放在这里是因为「编辑器这一层露没露」的所有出口最后都会走到 edDockPaint。
  resPaintDock();
  if (!show) return;
  const t = edCur(), n = edDirtyCount();
  if ($('#edDockName')) { $('#edDockName').textContent = t ? t.name : '编辑器'; $('#edDockName').title = t ? t.path : ''; }
  if ($('#edDockTabs')) $('#edDockTabs').textContent = ED.tabs.length + ' 页';
  const oldD = $('#edDockDirty');
  if (oldD) { oldD.className = 'pill' + (n ? ' write' : ' readonly'); oldD.textContent = n ? `有 ${n} 页没保存` : '未改动'; }
  const en = $('#edEdgeN'), edd = $('#edEdgeD'), back = $('#edEdgeBack');
  if (en) en.textContent = ED.tabs.length + ' 页';
  if (edd) { edd.className = 'ededge-d' + (n ? ' dirty' : ''); edd.textContent = n ? `有 ${n} 页没保存` : '未改动'; }
  if (back) back.title = (t ? t.name + ' · ' : '')
    + (ED.tabs.length
      ? `编辑器已收起（共 ${ED.tabs.length} 页${n ? '，有 ' + n + ' 页没保存' : '，未改动'}）。点这里或按 Alt+E 原位展开；标签页、光标、滚动位置都还在。`
      : '编辑器已收起（还没打开文件）。点这里或按 Alt+E 原位展开，再挑文件打开。');
}
/** 收进角落：只藏这一层，标签页／正文／光标／折叠／滚到哪儿一律不动（也不写盘）。
 *  零页也照样收成竖条，展开回来还是那个空窗口（以前零页时直接藏掉窗口，Alt+E 就再也打不开了）。 */
function edMinimize() {
  EDOCK.min = true;
  hideModal($('#fileModal'));   // 里面那句钩子会顺手把「带代码发任务」面板一起收掉、摘掉分屏边距
}
$('#edMin').onclick = edMinimize;
$('#edDockBack').onclick = () => { edRestore(); };
$('#edEdgeBack').onclick = () => { edRestore(); };
// 竖条 / 胶囊上那枚 × 才是「真放下这一批」：和底部「关闭」同一条 edDropAll，没保存的照样先问一句
const edDockCloseAll = async () => {
  if (!await edDropAll(true)) return;
  EDOCK.min = false;
  edDockPaint();
};
$('#edDockClose').onclick = edDockCloseAll;
$('#edEdgeClose').onclick = edDockCloseAll;

/* ---------- 摆放按钮、分隔条拖动、Alt+E 一键显隐 ---------- */
$('#edModeLeft').onclick = () => edSetMode('left');
$('#edModeRight').onclick = () => edSetMode('right');
$('#edModeFloat').onclick = () => edSetMode('float');
(function edDockBind() {
  const split = $('#edDockSplit');
  if (!split) return;
  let drag = null;
  const applyW = (clientX, side) => {
    const w = side === 'right' ? innerWidth - clientX : clientX;
    EDDK.w = edDbWidthClamp(w);
    edDockSync();
  };
  split.addEventListener('pointerdown', (e) => {
    if (e.button !== 0 || (EDDK.side !== 'left' && EDDK.side !== 'right')) return;
    e.preventDefault();
    drag = { pid: e.pointerId, side: EDDK.side };
    try { split.setPointerCapture(e.pointerId); } catch (err) { /* 合成事件没有指针捕获也能拖 */ }
    split.classList.add('on');
    document.documentElement.classList.add('ed-dock-resizing');
    try { const s = window.getSelection && getSelection(); if (s && s.rangeCount) s.removeAllRanges(); } catch (err) { /* 无选区可清 */ }
  });
  split.addEventListener('pointermove', (e) => {
    if (!drag) return;
    e.preventDefault();
    applyW(e.clientX, drag.side);
  });
  const end = (e) => {
    if (!drag) return;
    drag = null;
    split.classList.remove('on');
    document.documentElement.classList.remove('ed-dock-resizing');
    try { if (split.hasPointerCapture(e.pointerId)) split.releasePointerCapture(e.pointerId); } catch (err) { /* 已释放 */ }
    edDbPrefsSave();               // 松手才写本地，拖动过程不刷 localStorage
  };
  split.addEventListener('pointerup', end);
  split.addEventListener('pointercancel', end);
  split.addEventListener('dblclick', () => {
    EDDK.w = edDbWidthClamp(edDbDefaultW());
    edDbPrefsSave();
    edDockSync();
  });
  split.addEventListener('keydown', (e) => {
    if (e.key !== 'ArrowLeft' && e.key !== 'ArrowRight') return;
    if (EDDK.side !== 'left' && EDDK.side !== 'right') return;
    e.preventDefault();
    // 方向键移动分隔条：靠右时 ← 变宽、→ 变窄；靠左时相反
    const grow = (EDDK.side === 'right') ? (e.key === 'ArrowLeft' ? 1 : -1) : (e.key === 'ArrowRight' ? 1 : -1);
    EDDK.w = edDbWidthClamp(EDDK.w + grow * 24);
    edDbPrefsSave();
    edDockSync();
  });
})();
// Alt+E 一键显隐：开着就收起（成右边缘竖条），收起就原位展开；别抢 Ctrl+Alt+E（带代码发任务）等组合键。
// 没有任何打开的文件时也能用（用户点名：任意菜单按 Alt+E 都能打开编辑框，打开后自己去挑文件）。
window.addEventListener('keydown', (e) => {
  if (!e.altKey || e.ctrlKey || e.metaKey || e.shiftKey) return;
  const k = String(e.key || '').toLowerCase();
  if (e.code !== 'KeyE' && k !== 'e' && k !== 'é') return;   // macOS 上 Alt+E 可能出组合符，code 兜底
  const m = $('#fileModal');
  if (!m) return;
  e.preventDefault();
  if (!m.hidden) edMinimize();
  else edRestore();
});

/* ---------- 带着这段代码发任务 ----------
   浮窗解决的只是「手能不能同时点两边」，用户点名的另一半是：看到一段代码想让它改／解释，
   原来得先记住路径、回主页面、把上下文手抄进指令框。这一档把那段上下文直接拼成引用块，
   发出去的动作**复用页面上现成那两条链路**（工作台「开新会话并下发」、会话页「提问」）：
   这里只往那两个框里写字、只同步「允许改文件」那一勾，然后触发原有的按钮——
   参数怎么组装、赛马与串联怎么互斥、报错怎么分类，全都不在编辑器里另写一份（写第二份早晚两套口径）。 */

/** 面板这一下点「发送」的时刻。真正的任务号由 #submit / #sAsk 拿到（它们才知道发出去的是哪一条），
    所以这里只留一个「刚才是面板发的」的臂章：那两条链路在下一次下发时消费掉它，
    超过 30 秒没人来认领就作废——否则别处随手发的一条也会被当成「面板这一条」弹出结果胶囊。 */
let edAskSentAt = 0;

/** 眼下这份文件与选区的一份快照。CM6 和旧文本框两边怎么取，只收在这一个函数里。 */
function edSelSnapshot() {
  const t = edCur();
  if (!t || !t.loaded) return null;
  if (edCMOn() && EDCM.view && EDCM.tab === t.path) {
    const st = EDCM.view.state, r = st.selection.main, doc = st.doc;
    return {
      text: r.empty ? '' : st.sliceDoc(r.from, r.to),
      from: doc.lineAt(r.from).number,
      // 选区正好停在下一行行首时（拖到行尾就会这样）不该把下一行也算进来，所以退回一个字符再定位
      to: doc.lineAt(r.to > r.from ? r.to - 1 : r.from).number,
      cursor: doc.lineAt(r.head).number,
      lines: doc.lines,
    };
  }
  const ta = (!edCMOn() && $('#edText') && !$('#edText').hidden) ? $('#edText') : null;
  // 旧文本框是活的那一份时才按它的选区；CM6 开着但这一页还没挂上（换页中），退回标签页缓存的正文，
  // 这时没有选区可言——宁可报「没选中」，也不拿隐藏文本框里的残留下标算出一个假行号。
  const v = ta ? ta.value : String(t.text || '');
  const s = ta ? ta.selectionStart : 0, e = ta ? ta.selectionEnd : s;
  const lineOf = (i) => v.slice(0, Math.max(0, i)).split('\n').length;
  return { text: s < e ? v.slice(s, e) : '', from: lineOf(s),
    to: lineOf(Math.max(e > s ? e - 1 : s, s)), cursor: lineOf(s), lines: v.split('\n').length };
}
/** 相对当前落点的路径；不在落点下面就给空串（引用块里改成明说「绝对路径」，不假装它是相对命中）。 */
function edRelOf(p) {
  const root = gsDir();
  if (!root) return '';
  const r = String(root).replace(/[\\/]+$/, '').replace(/\\/g, '/').toLowerCase();
  const q = String(p).replace(/\\/g, '/');
  const rq = q.toLowerCase();
  if (rq === r) return '';
  return rq.startsWith(r + '/') ? q.slice(r.length + 1) : '';
}
/** 代码围栏：正文里已经带的 ``` 会让三反引号提前收尾，那就多给一根（Markdown 认长围栏）。 */
function edFence(body) {
  let f = '```';
  while (body.includes(f)) f += '`';
  return f;
}
/** 这块引用会原样排在发出去的正文最前面，所以它就是「Agent 看到的第一段」——路径、行号、原文三件都不能少。 */
function edAskRefText() {
  const t = edCur(), snap = edSelSnapshot();
  if (!t) return '（没有打开的文件）';
  const rel = edRelOf(t.path);
  const root = gsDir();
  const head = ['【代码引用 · 从编辑器带过来】',
    rel ? `文件：${rel}` : `文件（绝对路径${root ? '，它不在当前落点 ' + root + ' 下面' : '，当前没选落点'}）：${t.path}`];
  if (!rel && root) head.push(`当前落点：${root}`);
  else if (rel) head.push(`所在工作区：${root}`);
  const kind = $('#edAskWhat').value;
  // 围栏语言标记统一小写：CM6 那边报来的是「Java」这种首字母大写形态，塞进 \`\`\` 后面不合规，
  // 下游的 Markdown 高亮多半认不出来，等于贴了段没语言的纯文本。
  const lang = String(t.cmLang || '').toLowerCase();
  if (kind === 'file') {
    head.push(`说明：整份文件（${snap ? snap.lines : '?'} 行）没贴在这里，太长会把指令挤没——按上面的路径自己读。`);
    if (snap && snap.cursor > 1) head.push(`（我此刻光标停在第 ${snap.cursor} 行，可以从这里看起。）`);
    return head.join('\n');
  }
  if (kind === 'cursor' && snap) {
    const txt = edCurText(snap.cursor);
    head.push(`位置：第 ${snap.cursor} 行（共 ${snap.lines} 行）`);
    const f = edFence(txt);
    return head.join('\n') + '\n\n' + f + lang + '\n' + txt + '\n' + f;
  }
  if (!snap || !snap.text) return head.join('\n') + '\n\n（现在没有选中的内容：在左边正文里划一段，这块引用就会带上原文。）';
  const txt = snap.text.replace(/\n$/, '');
  const f = edFence(txt);
  head.push(snap.from === snap.to ? `位置：第 ${snap.from} 行（共 ${snap.lines} 行）`
    : `位置：第 ${snap.from}–${snap.to} 行（共 ${snap.lines} 行）`);
  return head.join('\n') + '\n\n' + f + lang + '\n' + txt + '\n' + f;
}
/** 旧文本框那一路取某一行的正文（CM6 直接用 doc.line）。 */
function edCurText(n) {
  const t = edCur();
  if (!t) return '';
  const v = edCMOn() && EDCM.view && EDCM.tab === t.path ? EDCM.view.state.doc.line(n).text
    : String(t.text || '').split('\n')[n - 1];
  return v || '';
}
/** 这一条会落到哪儿：全部读页面上现有的那些选择，一个字都不另编。 */
function edAskTo() {
  return ($('#edAskToSess').checked && selSession) ? 'sess' : 'new';
}
/* ---------- 第五十六批①：面板里这一条走哪家通道、点哪个模型 ----------
   口径是「只影响这一次」：面板这两个下拉<b>不动</b>工作台顶上那两条（#agent / #model）。
   做法是一枚一次性的臂章：面板点「发送」时把面板里选的值挂上，#submit 组装请求体时取一次就地清；
   没挂臂章时 #submit 照旧读页面上那两条，所以工作台自己下发、CLI 下发都不受这里影响。
   臂章不长期留着：面板一次发送失败后再点工作台那颗按钮，用的就是工作台自己的选择——
   面板那颗按钮再点一次会重新挂上，不会拿旧臂章冒充用户此刻的意图。 */
const EDASK_ONE = { armed: false, agent: '', model: '' };
/** 这一档能不能用，取决于面板里那四个节点都在（下拉两枚 + 说明 + 包裹那一层）。
 *  页面少挂了一个就不能默默退回「读工作台那两个」——那样面板上的药丸还在念通道／模型，
 *  而实际发出去的是工作台上那一套，等于界面在说谎。这里把没挂上的事当场念出来（见 edAskPaint）。 */
function edAskRouteReady() {
  return !!(document.getElementById('edAskAgent') && document.getElementById('edAskModel')
    && document.getElementById('edAskModelWhy') && document.getElementById('edAskRouteWrap'));
}
/** 面板这一条实际要带出去的通道与模型。节点在就只认面板那两个下拉；节点不在时读工作台的，
 *  但那种情况 {@link edAskPaint} 已经恒显说过、{@code #edAskSend} 也不会挂臂章。 */
function edAskRoute() {
  const ag = $('#edAskAgent'), md = $('#edAskModel');
  return {
    agent: (ag ? ag.value : $('#agent').value) || '',
    model: (md ? md.value : $('#model').value) || '',
  };
}
/** 打开面板那一刻：落点是「在当前会话追问」时，通道与模型按**当前会话绑定的那一对**起头
 *  （第六十四批补③，用户点单：不要每次都要重新选）；没会话或「开新会话」＝工作台上现有的那对。
 *  用户在面板里改了就按他的来——这里只在打开那一刻摆初值，之后 edAskPaint 不再动它。 */
function edAskRouteInit() {
  const ag = $('#edAskAgent');
  if (!ag) return;
  const sessMode = selSession && $('#edAskToSess').checked;
  const sessAg = sessMode ? (($('#sAgent') || {}).value || '') : '';
  const sessMd = sessMode ? (($('#sModel') || {}).value || '') : '';
  agentOptions(ag, sessAg || $('#agent').value);
  if (sessAg) ag.value = sessAg;
  fillModelSelect('#edAskModel', ag.value, sessMd || $('#model').value, '#edAskModelWhy', true);
  if (sessMd) $('#edAskModel').value = sessMd;
}
/** 面板点「发送」时把这一条的通道／模型挂成一次性臂章；节点没挂上就明确不挂（不拿工作台的值冒充）。 */
function edAskArmRoute() {
  if (!edAskRouteReady()) { EDASK_ONE.armed = false; EDASK_ONE.agent = ''; EDASK_ONE.model = ''; return false; }
  const rt = edAskRoute();
  EDASK_ONE.armed = true; EDASK_ONE.agent = rt.agent; EDASK_ONE.model = rt.model;
  return true;
}
/** 面板里换了通道：模型名单跟着换成这一家的，之前那个名字对不上就回落到「默认」——和工作台同一套规矩。
 *  force 只在打开面板那一刻传（那时要把初值按工作台那个模型摆好）；平时重画传 false，
 *  让 fillModelSelect 自己的两条护栏生效——用户正开着这一栏在挑时不重排选项、60 秒内的新名单不再问。 */
function edAskRouteModels(force) {
  const ag = $('#edAskAgent');
  if (!ag) return;
  fillModelSelect('#edAskModel', ag.value, $('#edAskModel').value, '#edAskModelWhy', !!force);
}
/** 这一档此刻适不适用：整块（含面板里那颗「立即重读」）既点不着、也 Tab 不进去。
 *  CSS 的 pointer-events 只管鼠标，键盘还能 Tab 进一个「看着不能用」的下拉就是另一套状态，
 *  所以 tabIndex 在这里跟着收放——控件自己的 disabled 仍然归 fillModelSelect 管，两处不抢。 */
function edAskRouteOff(wrap, off) {
  wrap.classList.toggle('off', off);
  wrap.setAttribute('aria-disabled', off ? 'true' : 'false');
  wrap.querySelectorAll('select, button').forEach(el => { el.tabIndex = off ? -1 : 0; });
}
/** 这两档此刻能不能用、不能用的话说在恒显那一行里。
 *
 * <p>「不适用」整块走 {@code #edAskRouteWrap} 上的 {@code .off}（变钝 + 点不着 + Tab 不进），
 * <b>不去改两枚下拉自己的 disabled</b>：那一栏是 {@link fillModelSelect} 在管的（名单在读、这家不能换模型、
 * 没选通道时它都要锁），这里再写一次就是两处抢同一个属性——切回来时谁都不认账，锁死的那个永远解不开。
 * {@code #edAskAgent} 的 disabled 这一处是唯一的主人（fillModelSelect 从不碰它），所以赛马那档直接锁它。
 */
function edAskRoutePaint(to) {
  const ag = $('#edAskAgent'), md = $('#edAskModel'), why = $('#edAskModelWhy'), wrap = $('#edAskRouteWrap');
  if (!ag || !md || !why || !wrap) return '';
  // 落点是哪一页，赛马就读哪一页的勾选：会话顶栏那一家（#sFanout）管「在当前会话追问」，
  // 工作台那一家（#fanout）管「开新会话并下发」。读错了就会在该锁的时候不锁、该用的时候说用不了。
  const fan = to === 'sess' ? ($('#sFanout') && $('#sFanout').checked) : $('#fanout').checked;
  if (to === 'sess' && !$('#sAsk')) return '';   // 会话页压根不在，没什么可画的
  edAskRouteOff(wrap, false);
  if (!ag.value) {
    // 没指定通道：模型这一栏归路由选中的那家决定，这里照样交给 fillModelSelect 收尾——
    // 上一回读名单失败时那栏还挂着「（名单没读到）」，不重问一次就把这份残留一直留在屏上。
    edAskRouteModels();
    return '';
  }
  if (fan) {
    ag.disabled = true;                        // 通道这里点了名也不算（参赛名单在落点那一排）
    edAskRouteModels();                        // 模型这一档赛马下仍然生效（几家共用这一个），名单照常给
    return to === 'sess'
      ? '这条会话开着赛马：参赛的是会话顶栏勾着的那几家，这里点通道不算（后端会直接拒掉这一条，不发）。'
        + '要单独问一家就先把这条会话顶栏的赛马取消。模型这一栏仍然生效，几家共用这一个。'
      : '赛马这一档不能在这里点通道名：参赛的是「这次下发」那一排勾着的那几家（面板里换了也不算，'
        + '发出去还是那份名单），要单独点一家就取消赛马。模型这一栏仍然生效，几家共用这一个。';
  }
  ag.disabled = false;
  edAskRouteModels();
  return '';
}
/** 面板里换过通道／模型、却只点「只填进提问框」：那两条选择不会跟着搬过去（这一条路一个参数都不动），
 *  所以把差异当场说出来——不说就等于让用户以为发出去的是面板上那一套。齐平时回空串，不加噪声。 */
function edAskFillRouteGap() {
  const rt = edAskRoute(), ws = { agent: $('#agent').value || '', model: $('#model').value || '' };
  if (rt.agent === ws.agent && rt.model === ws.model) return '';
  const zh = v => v || '默认';
  return '（注意：面板里这条挑的是 通道「' + zh(rt.agent) + '」／模型「' + zh(rt.model) + '」，'
    + '工作台顶上现在是 通道「' + zh(ws.agent) + '」／模型「' + zh(ws.model) + '」。'
    + '「只填进提问框」不动工作台那两条选择，所以点工作台那颗「开新会话并下发」发出去的是现在这一套；'
    + '要按面板这两个发，就回面板点「发送」。）';
}
function edAskLandingText() {
  const to = edAskTo(), root = gsDir();
  const w = root || '没选落点';
  const rw = $('#edAskWrite').checked;
  if (to === 'sess') {
    return `追问 · 会话 ${selSession} · 落点 ${w} · ${rw ? '允许改文件' : '只读（不动盘上文件）'}`;
  }
  const rt = edAskRoute();
  const a = agents.find(x => x.id === rt.agent);
  const ag = rt.agent ? ((a && a.name) || rt.agent) : '默认通道';
  const md = rt.model || '跟随配置';
  const extra = $('#fanout').checked ? ' · 赛马' : '';
  return `新会话 · 落点 ${w} · 通道 ${ag} · 模型 ${md}${extra} · ${rw ? '允许改文件' : '只读（不动盘上文件）'}`;
}
/** 一个入口把面板上每一档都念一遍：可选性、为什么没值、落点在哪，全是恒显，不靠悬停猜。 */
function edAskPaint() {
  const b = $('#edAskTask');
  const cur = edCur();
  if (b) b.disabled = !(cur && cur.loaded && !cur.err);
  if ($('#edAskPop').hidden) return;
  const to = edAskTo();
  const snap = edSelSnapshot();
  const selOpt = $('#edAskWhat').querySelector('option[value="sel"]');
  if (selOpt) selOpt.disabled = !(snap && snap.text);
  $('#edAskFrom').textContent = cur
    ? `${cur.name}${snap && snap.text ? ` · 选中第 ${snap.from}–${snap.to} 行（${snap.text.length} 字）`
      : snap ? ` · 光标第 ${snap.cursor} 行 / 共 ${snap.lines} 行` : ''}`
    : '没打开文件';
  $('#edAskRef').textContent = edAskRefText();
  // 「在当前会话追问」不成立时不许它被选中，并且把为什么写在恒显那一行里
  $('#edAskToSess').disabled = !selSession;
  $('#edAskToSess').closest('.chk').classList.toggle('off', !selSession);
  const why = [];
  if (!selSession) why.push('现在没打开任何一条会话（左边会话列表里点一条，或选「开新会话并下发」）。');
  if (!snap || !snap.text) why.push('正文里没有划选内容：这一档只能带光标那一行或整份文件的路径；想贴一段就在左边划一下。');
  if (!gsDir()) why.push('还没选落点（工作区）：Agent 没有目录可读，整份文件那一档它也会读不到路径。');
  const rNote = edAskRoutePaint(to);
  if (rNote) why.push(rNote);
  if (!edAskRouteReady()) {
    why.push('面板里「这一次用」那一栏没挂上（页面缺 #edAskAgent / #edAskModel 这两枚下拉）：'
      + '这一条发出去用的就是工作台顶上那两条选择，面板里改不动。');
  }
  $('#edAskWhy').textContent = why.join(' ');
  const rw = $('#edAskWrite');
  $('#edAskWriteLbl').textContent = rw.checked
    ? '允许改文件：已勾＝它会真的动盘上的这些文件（改完在交付物里能看到 diff）'
    : '允许改文件（当前没勾＝只读：只让它看代码、给意见，不动盘上的文件）';
  $('#edAskLanding').textContent = edAskLandingText();
}
function edAskPlace() {
  const d = $('#edAskPop'), btn = $('#edAskTask');
  if (!d || !btn) return;
  const r = btn.getBoundingClientRect();
  const w = d.offsetWidth || 620, h = d.offsetHeight || 320;
  let x = Math.max(12, Math.min(r.left, innerWidth - w - 12));
  let y = r.bottom + 6;
  if (y + h > innerHeight - 12) y = Math.max(12, r.top - h - 6);
  d.style.right = 'auto';
  d.style.left = Math.round(x) + 'px';
  d.style.top = Math.round(y) + 'px';
}
function edAskOpen() {
  const d = $('#edAskPop');
  if (!d) return;
  const cur = edCur();
  if (!cur || !cur.loaded) { edFoldSay('先打开一个文件，再点这枚「带代码发任务」：从搜索或左栏点开一个文件就行。'); return; }
  // 落点默认「在当前会话追问」（第六十四批补③，用户点单）：打开面板即就位，不用每次重选；
  // 没开着会话时才落「开新会话并下发」。「这一次用」的通道/模型跟着 edAskRouteInit 按会话绑定那对摆。
  $('#edAskToSess').checked = !!selSession;
  $('#edAskToNew').checked = !selSession;
  // 「允许改文件」这一档的初值跟页面上现有的那一勾对齐：面板不许悄悄把用户已经配好的口径改掉，
  // 也不替他默认放开写盘（默认不勾＝只读）。
  $('#edAskWrite').checked = edAskTo() === 'new' ? $('#allowWrite').checked : $('#sWrite').checked;
  $('#edAskWhat').value = (edSelSnapshot() || {}).text ? 'sel' : 'cursor';
  edAskRouteInit();     // 「这一次用」那一栏的初值：会话追问＝会话绑定的那对；开新会话＝工作台那对
  $('#edAskErr').hidden = true;
  d.hidden = false;
  edAskPlace();
  edAskPaint();
  $('#edAskText').focus();
}
function edAskHide() {
  const d = $('#edAskPop');
  if (d) d.hidden = true;
}
/** 发出去的整条正文＝引用块 + 空一行 + 用户那一句。 */
function edAskFull() {
  const ask = String($('#edAskText').value || '').trim();
  const ref = edAskRefText();
  return ask ? ref + '\n\n' + ask : ref;
}
function edAskErr(msg) {
  const e = $('#edAskErr');
  e.textContent = msg;
  e.hidden = false;
}
$('#edAskTask').onclick = edAskOpen;
$('#edAskClose').onclick = edAskHide;
$('#edAskWhat').onchange = edAskPaint;
$('#edAskWrite').onchange = edAskPaint;
$('#edAskToSess').onchange = edAskPaint;
$('#edAskToNew').onchange = edAskPaint;
// 面板里换了通道 → 模型名单换成这一家的（重画那一趟里就做了），换了模型 → 落点那颗药丸跟着念
$('#edAskAgent').onchange = edAskPaint;
$('#edAskModel').onchange = edAskPaint;
// 工作台那一排「赛马」勾没勾，决定面板里通道这一档点不点得动：面板开着时它一变就重念一遍
$('#fanout').addEventListener('change', () => { if (!$('#edAskPop').hidden) edAskPaint(); });
// 用户改了那一句，上一场的报错就该退场（不然会出现「明明改了还挂着失败」）
$('#edAskText').oninput = () => { $('#edAskErr').hidden = true; };
addEventListener('resize', () => { if (!$('#edAskPop').hidden) edAskPlace(); });
/** 只填进提问框：把草稿交给用户手里那两条链路，参数一个都不动，也不发送。 */
$('#edAskFill').onclick = () => {
  const to = edAskTo();
  const full = edAskFull();
  if (to === 'sess') {
    if (view !== 'sessions') showView('sessions');
    const ta = $('#sPrompt');
    ta.value = (ta.value.trim() ? ta.value.replace(/\s+$/, '') + '\n\n' : '') + full;
    $('#sWrite').checked = $('#edAskWrite').checked;
    $('#edAskHint').textContent = `已填进会话页那条提问框（就是「${selSession}」这一条下面那个大框），`
      + '看完点原来的「提问」按钮才真的发出去。';
  } else {
    if (view !== 'console') showView('console');
    const ta = $('#prompt');
    ta.value = (ta.value.trim() ? ta.value.replace(/\s+$/, '') + '\n\n' : '') + full;
    $('#allowWrite').checked = $('#edAskWrite').checked;
    $('#edAskHint').textContent = '已填进工作台那条指令框（左边「工作台」那一页最上面的大框），'
      + '看完点原来的「开新会话并下发」才真的发出去。' + edAskFillRouteGap();
  }
  edAskPaint();
};
$('#edAskCopy').onclick = async () => {
  const b = $('#edAskCopy');
  const txt = edAskFull();
  try { await navigator.clipboard.writeText(txt); b.textContent = '已复制'; }
  catch (e) { ahPrompt('手动复制这一整段（代码引用＋指令）：', txt); return; }
  $('#edAskHint').textContent = '已复制这一整段（代码引用＋你那句指令），粘到别处也能用。';
  setTimeout(() => { b.textContent = '复制'; }, 1400);
};
$('#edAskSend').onclick = () => {
  if (!String($('#edAskText').value || '').trim()) {
    edAskErr('还没说要它做什么：上面那块只是「带过去的代码」，请在「你要它做什么」里写一句再发。');
    $('#edAskText').focus();
    return;
  }
  const to = edAskTo();
  const full = edAskFull();
  edAskSentAt = Date.now();   // 这一次是面板发的：下面那条链路成功后会认领它，并挂上「看结果」
  // 落点页面前置：校验错误就在哪一页上（#createErr / #sessErr），不然「点了没反应」又回来了
  if (to === 'sess') {
    if (view !== 'sessions') showView('sessions');
    const ta = $('#sPrompt');
    ta.value = (ta.value.trim() ? ta.value.replace(/\s+$/, '') + '\n\n' : '') + full;
    $('#sWrite').checked = $('#edAskWrite').checked;
    edAskArmRoute();             // 面板里挑的通道／模型只挂这一次，#sAsk 取一次就地清（会话顶栏那一对不动）
    $('#sAsk').click();          // 原有的那条链路：参数、报错分类、实时句柄全在它里面
    edAskWatch('#sessErr', to);
  } else {
    if (view !== 'console') showView('console');
    const ta = $('#prompt');
    ta.value = (ta.value.trim() ? ta.value.replace(/\s+$/, '') + '\n\n' : '') + full;
    $('#allowWrite').checked = $('#edAskWrite').checked;
    edAskArmRoute();             // 面板里挑的通道／模型只挂这一次，#submit 取一次就地清（工作台那两条不动）
    $('#submit').click();        // 同上：这条链路的互斥校验（赛马/串联、写盘要有落点）一条都不会少
    edAskWatch('#createErr', to);
  }
};
/**
 * 发完之后只负责「把回执念出来」：先看当场校验（同步就落在 #createErr/#sessErr 上），
 * 再等一会儿看后端有没有分类报错。发出去成功的那一侧由原有链路自己跳页面、自己流轮次，这里不插手。
 */
function edAskWatch(errSel, to) {
  const box = $(errSel);
  const kept = edAskFull();
  let n = 0;
  const tick = () => {
    if (!box.hidden && String(box.textContent || '').trim()) {
      edAskErr('这一条没发出去：' + String(box.textContent).trim().replace(/\s+/g, ' ')
        + '（草稿还留在上面，改完再点发送。）');
      return;
    }
    // 成功判据用原有链路的两条硬信号：工作台那条清空了提问框，会话那条也一样
    const promptBox = to === 'sess' ? $('#sPrompt') : $('#prompt');
    if (!promptBox.value.trim()) {
      $('#edAskText').value = '';
      edAskHide();
      edDockPaint();
      return;
    }
    if (++n >= 24) {   // 6 秒内既没报错也没清空：不猜成功，把话说清楚让用户看一眼那一页
      edAskErr('看不出发没发出（既没报错也没清空提问框）。'
        + (to === 'sess' ? '去会话页看这一轮的下方，或点一次「提问」。' : '去工作台看「开新会话并下发」下面。')
        + ' 草稿是这份的开头：' + kept.slice(0, 60).replace(/\s+/g, ' ') + '…');
      return;
    }
    setTimeout(tick, 250);
  };
  tick();
}

/* ---------- 这一轮的结果：右下角一枚「看结果」，点开是一扇可拖可拽的小窗 ----------
   只认「从带代码发任务面板发出去的那一条」（#submit / #sAsk 认领了 edAskSentAt 才挂上来）：
   别处下发的轮次本来就有轮次行、时间线和任务页，再叠一层提示只是噪音。
   小窗刻意不用模态——用户点名要的是「摆在代码旁边对照着看」，模态会把整屏盖住。
   位置与大小记在本机（localStorage），下次点开还在原处，不会每次都跳到挡人的地方。 */
const RES_BOX_KEY = 'agenthub.respop.box';
let resTaskId = '', resTask = null, resTimer = 0, resMiss = 0;

/** 胶囊让开编辑器收起来的那一枚：两枚同时在场时上下错开，谁也不压在谁身上。 */
function resDockLift() {
  const d = $('#resDock');
  if (!d) return;
  d.style.bottom = ($('#edDock') && !$('#edDock').hidden) ? '62px' : '14px';
}

/** 右下角那枚此刻该不该露：有在盯的轮次、且编辑器没开着。
    编辑器开着的时候进度写在代码框底栏（下面 resPaintDock 同时画那一对）——不是藏起来，
    是换了个不压保存按钮的地方；编辑器一收起/关掉，它自己就回到右下角。 */
function resDockWanted() {
  const ed = $('#fileModal');
  return !!resTaskId && !(ed && !ed.hidden);
}

function resDockShow(on) {
  const d = $('#resDock');
  if (!d) return;
  d.hidden = !(on && resDockWanted());
  if (!d.hidden) resDockLift();
}

/** 挂上一条任务：立刻亮出「执行中」，之后每 1.5 秒问一次，到终态把按钮点亮并停。 */
function resTrack(id) {
  if (!id) return;
  resTaskId = id; resTask = null; resMiss = 0;
  clearTimeout(resTimer); resTimer = 0;
  $('#resDockNm').textContent = '这一轮 · ' + id;
  $('#resDockNm').title = '从「带着这段代码发任务」发出去的这一条（任务号 ' + id + '）';
  resPaintDock();   // 两处一起画：右下角胶囊 + 代码框底栏（编辑器开着时只露后者）
  resPoll();
}

/** 这一轮状态只在这里画：右下角胶囊与代码框底栏那一对，读的都是这一份，不许各算一套。 */
function resPaintDock() {
  const t = resTask;
  const st = t ? t.state : 'running';
  const done = !!t && DONE_STATE.includes(t.state);
  const label = ST_ZH[st] || st || '执行中';
  const cls = 'pill' + (done ? (st === 'succeeded' ? ' write' : ' err') : '');
  // 「取不到」要等真读不到几轮再说：任务刚落库那一瞬读不到是常态，第一把就喊取不到等于吓人
  const miss = resMiss >= 3;
  const txt = done ? '看结果' : (miss ? '取不到这一条' : '执行中…');
  const tip = done
    ? '在这一页旁边弹一扇小窗看这一轮的结论（可拖、可拽大小，不挡你对着代码看）'
    : (miss ? '连着几轮都没读到这一条（库可能还没写上）：再等一会儿这枚按钮会自己亮'
      : '这一轮还没跑完：跑完这枚按钮才会亮（结论要等 Agent 收尾才写进库里）');
  const p = $('#resDockSt');
  p.textContent = label;
  p.className = cls;
  const o = $('#resDockOpen');
  o.disabled = !done;
  o.textContent = txt;
  o.title = tip;
  // 代码框底栏那一对：编辑器开着时它就是「进度」的落点（右下角那枚这期间让位，免得压住保存）
  const ed = $('#fileModal');
  const inEd = !!ed && !ed.hidden;
  const s = $('#edRoundSt'), g = $('#edRoundGo');
  if (s && g) {
    s.hidden = !(inEd && resTaskId);
    g.hidden = !(inEd && resTaskId);
    if (!s.hidden) {
      s.textContent = label;
      s.className = cls;
      s.title = '这一轮：' + label + ' —— 从「带着这段代码发任务」发出去的那一条（' + resTaskId + '）';
      g.disabled = !done;
      g.setAttribute('aria-label', txt);
      g.title = tip;
    }
  }
  resDockShow(!!resTaskId);
}

async function resPoll() {
  clearTimeout(resTimer); resTimer = 0;
  const id = resTaskId;
  if (!id) return;
  let t = null;
  try { t = await jget('/api/tasks/' + encodeURIComponent(id)); } catch { /* 网络抖一下就下一轮再看 */ }
  if (id !== resTaskId) return;                    // 期间换了/收掉了这一条：这一趟结果作废
  if (t && t.id) {
    resMiss = 0;
    resTask = t;
    resPaintDock();
    if (!DONE_STATE.includes(t.state)) { resTimer = setTimeout(resPoll, 1500); return; }
    // 开着的小窗跟着换成结论（不另开一扇）——但只在「这一扇正画着跟踪的那一条」时换：
    // 用户已经拿会话号翻到别的轮次上了，轮询不许把画面抢回跟踪那一条。
    if (!$('#resPop').hidden && !RESQ.task) resPaintBody(t);
    return;
  }
  if (++resMiss >= 12) { resPaintDock(); return; } // 连问 12 次都读不到就停，不空转
  resPaintDock();
  resTimer = setTimeout(resPoll, 2000);
}

/** 记下现在这一档（拖动松手、拽完大小各写一次；只在窗开着时写）。 */
function resBoxSave() {
  const el = $('#resPop');
  if (!el || el.hidden) return;
  const r = el.getBoundingClientRect();
  try {
    localStorage.setItem(RES_BOX_KEY, JSON.stringify({
      x: Math.round(r.left), y: Math.round(r.top), w: Math.round(r.width), h: Math.round(r.height) }));
  } catch { /* 存不了（隐私模式/配额满）：这一次照样能用，只是下次回不到原位 */ }
}

/** 回到上次那一档；超出屏幕（换过显示器/缩放过）就压回可视区，不让它跑没影。 */
function resBoxRestore() {
  const el = $('#resPop');
  if (!el) return;
  let b = null;
  try { b = JSON.parse(localStorage.getItem(RES_BOX_KEY) || 'null'); } catch { b = null; }
  const w = Math.max(320, Math.min(b && Number(b.w) > 0 ? Number(b.w) : 520, innerWidth - 24));
  const h = Math.max(220, Math.min(b && Number(b.h) > 0 ? Number(b.h) : 380, innerHeight - 24));
  let x = b && Number.isFinite(Number(b.x)) ? Number(b.x) : 24;
  let y = b && Number.isFinite(Number(b.y)) ? Number(b.y) : 120;
  x = Math.max(8, Math.min(x, innerWidth - w - 8));
  y = Math.max(8, Math.min(y, innerHeight - h - 8));
  el.style.width = w + 'px'; el.style.height = h + 'px';
  el.style.left = x + 'px'; el.style.top = y + 'px';
}

/** 开窗：先用手里那份立刻画出来，再顺带问一次库（刚跑完时 result 可能比上一次读更全）。 */
async function resOpen() {
  const id = resTaskId;
  if (!id) return;
  resQClear();                     // 从「看结果」那两枚进来＝回到跟踪的那一条，不许还停在查过来的某一轮
  let t = resTask;
  try {
    const x = await jget('/api/tasks/' + encodeURIComponent(id));
    if (x && x.id) { t = x; resTask = x; resPaintDock(); }
  } catch { /* 取不到就用手里那份 */ }
  if (!t) return;
  resBoxRestore();
  $('#resPop').hidden = false;
  resPaintBody(t);
}

/* ================= 按会话号／任务号看结果（同一扇窗、同一种展示、照样能拖能拽） =================
   这扇窗原先只认「带着这段代码发任务」发出去的那一条（resTrack 挂上 resTaskId 才有内容）。
   现在也认手填的号：填会话号 s-… 列出这条会话名下的每一轮（默认最新一轮，窗内给一排轮次切换），
   填任务号 t-… 直接看那一轮。取数走两条现成的口，不新增后端：
     · /api/sessions/{id}   —— 先判这条会话在不在（不在就说「没有这条会话」，不念成「它没跑过」）
     · /api/tasks?session=  —— 按会话取整条，不受全局「最近 60 行」限制（口径见 Db.listTasks 那段）
   全程只读：不发任务、不改盘。原来那条 resTrack 轮询一行没动，跟踪中的那一轮该亮还是亮。 */
const RESQ = { session: '', rounds: [], idx: -1, task: null, seq: 0, allOpen: false };

/** 这扇窗此刻画的是哪一轮：查过来的优先，没有才回到跟踪的那一条。
 *  「复制全文」「打开任务详情」都从这里取，否则查完再点复制，拷走的还是原来跟踪的那条（张冠李戴）。 */
function resCurrent() { return RESQ.task || resTask; }

/** 回到「跟踪带代码发任务那一条」这一档：查询态整个清空（轮次条、输入框、查到的那一行）。 */
function resQClear() {
  RESQ.session = ''; RESQ.rounds = []; RESQ.idx = -1; RESQ.task = null; RESQ.allOpen = false;
  ++RESQ.seq;                                    // 在路上的那一次查询回来也不许再画
  $('#resQid').value = '';
  $('#resQHint').textContent = '';
  $('#resQNow').hidden = true;
  resRoundsPaint();
}

/** 窗内那一排轮次切换：默认只占一行——总数、当前第几轮、上一轮/下一轮、展开入口恒显；
 *  全部轮次按需展开，并在最高三行的框里滚动，轮次再多也不会把结果正文挤没。
 *  与会话页同一条口径——默认停在最新一轮，往前翻是这里点出来的，不是把消息区那一套再搬一遍。 */
function resRoundsPaint() {
  const el = $('#resRounds');
  if (!RESQ.rounds.length) { el.hidden = true; el.innerHTML = ''; return; }
  el.hidden = false;
  const n = RESQ.rounds.length;
  const pills = RESQ.rounds.map((t, i) => {
    const done = DONE_STATE.includes(t.state);
    const cls = done ? (t.state === 'succeeded' ? ' write' : ' err') : '';
    return `<button class="resround pill${cls}${i === RESQ.idx ? ' on' : ''}" data-ri="${i}"`
      + ` aria-pressed="${i === RESQ.idx ? 'true' : 'false'}"`
      + ` title="${escA(t.id + ' · ' + (ST_ZH[t.state] || t.state) + ' · 第 ' + (i + 1) + ' 轮'
          + '\n这一轮的提问：' + clip(String(t.prompt || '').replace(/\s+/g, ' '), 120))}">第 ${i + 1} 轮</button>`;
  }).join('');
  el.innerHTML = `<div class="resrline">`
    + `<span class="muted small">会话 ${esc(RESQ.session)} 共 ${n} 轮 · 现在第 ${RESQ.idx + 1} 轮</span>`
    + `<button class="ghost mini" data-rstep="-1"${RESQ.idx <= 0 ? ' disabled' : ''}`
    + ` title="看上一轮${RESQ.idx <= 0 ? '（现在已经是第一轮）' : '（' + (RESQ.idx + 1) + ' → ' + RESQ.idx + '）'}">◀ 上一轮</button>`
    + `<button class="ghost mini" data-rstep="1"${RESQ.idx >= n - 1 ? ' disabled' : ''}`
    + ` title="看下一轮${RESQ.idx >= n - 1 ? '（现在已经是最新一轮）' : '（' + (RESQ.idx + 1) + ' → ' + (RESQ.idx + 2) + '）'}">下一轮 ▶</button>`
    + `<button class="ghost mini" data-rall aria-expanded="${RESQ.allOpen}" aria-controls="resRGrid"`
    + ` title="${RESQ.allOpen ? '把全部轮次收起来，只留当前这一轮' : '展开全部 ' + n + ' 轮，点任意一轮直接跳过去；最高三行，超出在框里滚动'}">`
    + `${RESQ.allOpen ? '收起轮次' : '全部轮次（' + n + '）'}</button>`
    + `</div>`
    + `<div class="resrgrid" id="resRGrid"${RESQ.allOpen ? '' : ' hidden'}>${pills}</div>`;
  // 展开时把当前这一轮滚进框内，省得每次都要自己找。
  const on = el.querySelector('.resround.on');
  if (on && RESQ.allOpen) on.scrollIntoView({ block: 'nearest', inline: 'nearest' });
}

/** 把「这一轮的结果」这扇窗摆出来（位置沿用记在本机那一档，第一次开落在默认处）。 */
function resShowWindow() {
  resBoxRestore();
  $('#resPop').hidden = false;
}

/** 查一个号。s- 开头按会话查（列轮次），t- 开头按任务查（只看那一轮）；
 *  只贴了后面那截十六进制也接住：先当会话号试，再当任务号试，命中哪个就在屏上说哪个。 */
async function resLookUp(raw) {
  const hint = $('#resQHint');
  const id = String(raw || '').trim();
  if (!id) { hint.textContent = '先填一个号：会话号 s-… 或任务号 t-…'; return; }
  hint.textContent = '正在查…';
  const seq = ++RESQ.seq;
  const stale = () => seq !== RESQ.seq;         // 期间又查了一次／回了跟踪那一档：这一趟结果作废
  const bare = /^[0-9a-fA-F]{4,}$/.test(id) ? id : '';
  if (!/^[st]-/i.test(id) && !bare) {
    hint.textContent = '这个号认不出来';
    resQEmpty('「' + id + '」既不是会话号（s- 开头）也不是任务号（t- 开头）。只贴后面那截十六进制也接得住，比如 44cf42a3。');
    return;
  }
  try {
    if (/^t-/i.test(id) || (bare && !(await resSessionExists('s-' + bare)))) {
      const tid = /^t-/i.test(id) ? id : 't-' + bare;
      const t = await jget('/api/tasks/' + encodeURIComponent(tid));
      if (stale()) return;
      if (!t || !t.id) { resQEmpty('库里没有这一轮（任务号 ' + tid + '）。'); hint.textContent = '没有这一轮'; return; }
      // 任务号也顺带把它所属会话的轮次条拉出来（能翻到隔壁几轮）；拉不到不影响看这一轮，轮次条不摆就是了。
      RESQ.session = t.sessionId || '';
      RESQ.rounds = [];
      RESQ.idx = -1;
      RESQ.allOpen = false;
      if (t.sessionId) {
        const rs = await resRoundsOf(t.sessionId);
        if (stale()) return;
        if (rs && rs.length) {
          RESQ.rounds = rs;
          const at = rs.findIndex(x => x.id === t.id);
          RESQ.idx = at < 0 ? rs.length - 1 : at;
        }
      }
      RESQ.task = t;
      resRoundsPaint(); resShowWindow(); resPaintBody(t);
      $('#resQNow').hidden = !resTaskId;
      hint.textContent = '任务号命中：' + tid;
      return;
    }
    const sid = /^s-/i.test(id) ? id : 's-' + bare;
    const rounds = await resRoundsOf(sid);
    if (stale()) return;
    if (!rounds) { hint.textContent = '没有这条会话（' + sid + '）'; resQEmpty('会话号读不到：' + sid
      + '。会话标题那行有「会话号 … · 复制」，点一下贴过来最稳。'); return; }
    if (!rounds.length) { hint.textContent = '这条会话在库里一轮都没跑过'; resQEmpty('会话 ' + sid
      + ' 存在，但库里没有它的轮次（还没问过，或轮次已被删掉）。'); return; }
    RESQ.session = sid; RESQ.rounds = rounds; RESQ.idx = rounds.length - 1;
    RESQ.allOpen = false;
    RESQ.task = rounds[RESQ.idx];
    resRoundsPaint(); resShowWindow(); resPaintBody(RESQ.task);
    $('#resQNow').hidden = !resTaskId;
    hint.textContent = `会话 ${sid}：${rounds.length} 轮，停在最新一轮`;
  } catch (e) {
    if (stale()) return;
    hint.textContent = '查失败：' + ((e && e.message) || e);
    resQEmpty('查这一条没成功：' + ((e && e.message) || e));
  }
}

/** 这条会话在不在（只问一句，不取消息）。读不到／带 error 都算不在。 */
async function resSessionExists(sid) {
  try { const s = await jget('/api/sessions/' + encodeURIComponent(sid)); return !!(s && s.id && !s.error); }
  catch { return false; }
}

/** 一条会话名下的轮次（父行，按提交先后正序）。会话不在回 null——「没有这条会话」和「有但没跑过」是两件事。 */
async function resRoundsOf(sid) {
  if (!await resSessionExists(sid)) return null;
  const rows = await jget('/api/tasks?limit=500&session=' + encodeURIComponent(sid));
  if (!Array.isArray(rows)) return [];
  return rows.filter(t => !t.parentId).sort((a, b) => (a.createdAt || 0) - (b.createdAt || 0));
}

/** 窗里只留一句实话（查不到／没跑过／查失败三种都走这里，不留一片白）。 */
function resQEmpty(msg) {
  RESQ.rounds = []; RESQ.idx = -1; RESQ.task = null;
  resRoundsPaint();
  resShowWindow();
  $('#resSub').textContent = '—';
  $('#resBody').innerHTML = `<div class="muted">${esc(msg)}</div>`;
  $('#resCopy').disabled = true;
  $('#resQNow').hidden = !resTaskId;
}

$('#resQGo').onclick = () => resLookUp($('#resQid').value);
$('#resQid').addEventListener('keydown', (e) => {
  if (e.key === 'Enter') { e.preventDefault(); resLookUp($('#resQid').value); }   // 输入框里的回车归查，不归全局快捷键
});
$('#resRounds').addEventListener('click', (e) => {
  const step = e.target.closest('[data-rstep]');
  if (step) {
    if (step.disabled) return;                    // 到头了：按钮留着但不动作，也不静默算到越界
    const i = RESQ.idx + Number(step.dataset.rstep);
    if (i < 0 || i >= RESQ.rounds.length) return;
    RESQ.idx = i; RESQ.task = RESQ.rounds[i];
    resRoundsPaint();
    resPaintBody(RESQ.task);
    return;
  }
  if (e.target.closest('[data-rall]')) {
    RESQ.allOpen = !RESQ.allOpen;
    resRoundsPaint();                             // 展开/收起只动这一条，不重新取数
    return;
  }
  const b = e.target.closest('[data-ri]');
  if (!b) return;
  const i = Number(b.dataset.ri);
  const t = RESQ.rounds[i];
  if (!t) return;
  RESQ.idx = i; RESQ.task = t;
  resRoundsPaint();
  resPaintBody(t);
});
/** 「回到这一轮」：只有手里确实挂着一条跟踪中的轮次时才摆这枚（没有就不摆，别点出一句空话）。 */
$('#resQNow').onclick = () => {
  if (!resTaskId) { $('#resQHint').textContent = '这一条不是从「带着这段代码发任务」发出去的，没有可回去的那一轮'; return; }
  resQClear();
  $('#resQNow').hidden = true;
  resPaintBody(resTask);
};
/** 「重读这一轮」：查过来的这一档没有自动轮询（跟踪队列只跟着带代码发任务那一条），
 *  所以还在跑的轮次要靠这枚再取一次。回到跟踪档时不重复取数——那一档本来就会自己刷新。 */
$('#resQRe').onclick = () => {
  if (RESQ.task) { resLookUp(RESQ.task.id); return; }
  if (resTaskId) { $('#resQHint').textContent = '这一轮是自动跟踪的那条，跑完自己会换，不用重读'; resPaintBody(resTask); return; }
  $('#resQHint').textContent = '窗里现在没有轮次：上面填个会话号或任务号再查';
};
/** 会话页那一排的入口：把当前这条会话号填进输入框并当场查一次，窗摆出来就能翻轮次。
 *  这一排本身只在选中了会话时才摆出来（.sessbar 收着就点不到），所以这里不再判「没选会话」。 */
$('#sResById').onclick = () => {
  if (!selSession) return;
  $('#resQid').value = selSession;
  resLookUp(selSession);
};

/** 编辑页那条「按会话号看结果」：定位的是编辑器所属的会话（会话页此刻选中的那条），
 *  并把会话号恒显在按钮旁边——不靠悬停才知道点下去会看哪一条。 */
function edResSessPaint() {
  const sid = selSession || (sessDetail && sessDetail.id) || '';
  const b = $('#edResById');
  if (!b) return;
  // 没关联会话时按钮也收起来（禁用态本来就点不动），把这一行的宽度让给编码/游标/保存结果
  b.disabled = !sid;
  b.hidden = !sid;
  b.title = sid ? `定位会话 ${sid}：点开看它的轮次与每一轮结果`
    : '编辑器现在没有关联会话：先在左边选一条会话，再点这里';
  const s = $('#edResSess');
  if (s) {
    // 没关联会话时整枚药丸不占位（灰按钮 + 悬停 title 已说清），把宽度让给编码/游标/保存结果
    s.hidden = !sid;
    s.textContent = sid || '';
    s.title = sid ? '这个按钮定位的会话号：' + sid : '编辑器现在没有关联会话';
  }
}
$('#edResById').onclick = () => {
  const sid = selSession || (sessDetail && sessDetail.id) || '';
  if (!sid) return;
  $('#resQid').value = sid;
  resLookUp(sid);
};


function resPaintBody(t) {
  t = t || resCurrent();
  if (!t) {
    $('#resSub').textContent = '—';
    $('#resBody').innerHTML = '<div class="muted">还没取到这一轮。</div>';
    $('#resCopy').disabled = true;
    return;
  }
  const st = ST_ZH[t.state] || t.state;
  const ms = (t.finishedAt && t.startedAt) ? (t.finishedAt - t.startedAt) : 0;
  $('#resSub').textContent = `${t.id} · ${st}${ms > 0 ? ' · 用时 ' + fmtMs(ms) : ''}`
    + ` · ${t.agentId || '—'}${t.model ? ' · 模型 ' + t.model : ''}`
    + (t.sessionId ? ' · 会话 ' + t.sessionId : '');
  $('#resSub').title = t.prompt ? '这一轮的指令：' + clip(t.prompt, 300) : '';
  $('#resCopy').disabled = !(t.result || t.error);
  $('#resGo').disabled = !t.id;
  if (t.result) {
    $('#resBody').innerHTML = `<div class="md">${mdToHtml(String(t.result))}</div>`;
  } else if (t.error) {
    $('#resBody').innerHTML = `<div class="err"><b>${esc(t.errorTitle || '这一轮失败了')}</b>`
      + (t.errorAdvice ? `<div>${esc(t.errorAdvice)}</div>` : '')
      + `<div class="raw">原始：${esc(t.error)}</div></div>`;
  } else if (!DONE_STATE.includes(t.state)) {
    // 这句要跟着「这一轮到底会不会自己刷新」说：自动轮询只跟着带代码发任务那一条，
    // 查过来的那一轮不会自己变，写「会自动换成结果」就是骗人——所以这里分两种口径。
    const auto = t.id === resTaskId;
    $('#resBody').innerHTML = `<div class="muted">这一轮还在跑，还没有结论。${auto
      ? '这一条是自动跟踪的那轮，跑完这扇窗会自动换成结果。'
      : '查过来的这一轮不在自动跟踪里，<b>点上面「重读这一轮」</b>再看一次。'}</div>`;
  } else {
    $('#resBody').innerHTML = '<div class="muted">这一轮结束了，但库里没有正文（可能是被取消，或通道没回结论）。'
      + '点下面「打开任务详情」看它的时间线。</div>';
  }
}

$('#resDockOpen').onclick = () => resOpen();
$('#edRoundGo').onclick = () => resOpen();   // 代码框底栏那一枚开的还是同一扇窗
$('#resDockClose').onclick = () => {
  resTaskId = ''; resTask = null; resMiss = 0;
  clearTimeout(resTimer); resTimer = 0;
  resPaintDock();   // 两处一起收：右下角胶囊 + 代码框底栏那一对
  // 已经开着的那扇窗不跟着收：那是用户自己点开在看的，收掉等于收走他手里的东西
};
$('#resClose').onclick = () => { $('#resPop').hidden = true; };
$('#resGo').onclick = () => { const t = resCurrent(); if (t) location.hash = '#/task/' + encodeURIComponent(t.id); };
$('#resCopy').onclick = async () => {
  const t = resCurrent();
  if (!t) return;
  const txt = String(t.result || t.error || '');
  const b = $('#resCopy');
  let ok = false;
  try { await navigator.clipboard.writeText(txt); ok = true; } catch {
    try {
      const ta = document.createElement('textarea');
      ta.value = txt; ta.style.cssText = 'position:fixed;top:0;left:0;opacity:0';
      document.body.appendChild(ta); ta.select(); ok = document.execCommand('copy'); ta.remove();
    } catch { ok = false; }
  }
  b.textContent = ok ? '已复制' : '复制没成（浏览器拦了剪贴板）';
  setTimeout(() => { b.textContent = '复制全文'; }, 1400);
};
(function resWindowBind() {
  const el = $('#resPop'), head = $('#resHead');
  if (!el || !head) return;
  let d = null;
  // 和编辑器那扇窗同一条规矩：按下只挂住，位移超过 4px 才算拖动——否则点一下头部就成了「拖了 0 像素」
  head.addEventListener('pointerdown', (e) => {
    if (e.button !== 0 || e.target.closest('button, a, input, select, textarea')) return;
    const r = el.getBoundingClientRect();
    d = { dx: e.clientX - r.left, dy: e.clientY - r.top, x0: e.clientX, y0: e.clientY, on: false, w: r.width };
  });
  const move = (e) => {
    if (!d) return;
    if (!d.on) {
      if (Math.abs(e.clientX - d.x0) < 4 && Math.abs(e.clientY - d.y0) < 4) return;
      d.on = true;
      e.preventDefault();
      try { const s = window.getSelection && getSelection(); if (s && s.rangeCount) s.removeAllRanges(); } catch { /* 没有选区可清 */ }
    }
    el.style.left = Math.round(Math.max(80 - d.w, Math.min(e.clientX - d.dx, innerWidth - 80))) + 'px';
    el.style.top = Math.round(Math.max(0, Math.min(e.clientY - d.dy, innerHeight - 40))) + 'px';
  };
  const drop = () => { if (!d) return; const on = d.on; d = null; if (on) resBoxSave(); };
  window.addEventListener('pointermove', move);
  window.addEventListener('pointerup', drop);
  window.addEventListener('pointercancel', drop);
  // 右下角那枚把手是浏览器自己处理的，没有回调可挂：窗内收一次 mouseup，拽完大小就记下来
  el.addEventListener('mouseup', resBoxSave);
  addEventListener('resize', () => { if (!el.hidden) resBoxRestore(); });
})();

/** 会话标题那一行：标题只写纯文字；会话号复制固定在最右端（第九十八批，用户点单「会话复制还是放最右边」）。
 *  改名等就地刷新也走这里，否则标题与号会被冲掉。 */
function setSessTitle(id, title) {
  const t = $('#sessTitle');
  t.textContent = '会话 · ' + (title || '新会话');
  // 顶栏只给标题 22vw，太长会省略；悬停先看全名，后面 paintSessMeta 的档案长文由 tipWrite 接在这句之后
  // （必须同时写 data-tip-base，否则 tipWrite 第一次会拿 index.html 里那句档案提示当底，把全名顶掉）。
  t.dataset.tipBase = t.textContent;
  t.title = t.textContent;
  const b = $('#sessCopy');
  if (!b) return;
  b.hidden = false;
  b.dataset.copysid = id;
  b.textContent = '会话号 ' + id + ' · 复制';
  b.onclick = async () => {
    try { await navigator.clipboard.writeText(id); b.textContent = '会话号已复制'; }
    catch (e) { ahPrompt('手动复制这条会话号：', id); return; }
    setTimeout(() => { b.textContent = '会话号 ' + id + ' · 复制'; }, 1200);
  };
}

/* 会话导出成 Markdown（W9）：后端只把正文回在 JSON 里，文件由浏览器下载到用户自己选的地方——
   平台不落盘、不替人选目录（导出件里有指令原文与路径，写进工程目录等于把对话提交进版本库）。
   第九十八批：入口从顶栏按钮改到会话行尾 ⋯ 菜单，按点开的那一行会话号导出。 */
async function exportSession(id) {
  if (!id) return;
  let r;
  try { r = await jget('/api/sessions/' + encodeURIComponent(id) + '/export'); }
  catch (e) { r = { error: '请求失败：' + ((e && e.message) || e) }; }
  if (!r || r.error) { await ahAlert('导出失败：' + ((r && r.error) || '后端没有回内容')); return; }
  const url = URL.createObjectURL(new Blob(['\ufeff' + r.markdown], { type: 'text/markdown;charset=utf-8' }));
  const a = document.createElement('a');
  a.href = url; a.download = r.filename || (id + '.md');
  document.body.appendChild(a); a.click(); a.remove();
  setTimeout(() => URL.revokeObjectURL(url), 4000);
  ahSay(`已导出这条会话：${r.rounds} 轮 / ${r.messages} 条`);
}

let openSeq = 0;   // 重入防护（审查修复）：连点两条会话时旧回包晚到会把界面退回已放弃的那条
async function openSession(id) {
  const my = ++openSeq;
  // 跟「界面上原来显示的那条会话」比，不跟 selSession 比：路由在调用 openSession 前就先把
  // selSession 改成目标号了，用 selSession 判断会永远相等，切会话时搜索词和引用卡就清不掉。
  if (id !== (sessDetail && sessDetail.id)) { resetSessSearch(); resetSessRefs(); resetSessQueue(); }
  let d;
  try { d = await jget('/api/sessions/' + encodeURIComponent(id)); } catch (e) { return; }
  if (my !== openSeq) return;      // 晚到的旧回包：用户已经点了别的会话，这份作废
  if (!d || d.error) {
    if (my !== openSeq) return;
    selSession = null; renderSessTree();
    $('#sessMsgs').innerHTML = '<div class="err">' + esc((d && d.error) || '会话读取失败') + '</div>';
    return;
  }
  // 联动左树 → 轮次表与详情面板。以前点会话只重画了消息区，轮次表要等 3 秒一次的轮询才补，
  // 点下去看着就是"没反应"（用户反馈的正是这个）；详情面板更糟——左树点的是这条会话，
  // 右边还挂着上一条会话的某一轮，两边说的不是一件事。
  // 落点只在用户「点名打开」或换了一条会话时跟过去；同一会话的自动重画不抢——
  // 实测过 loadSessions 那一次重画会把用户刚用「浏览…」挑好的目录顶回会话那个仓库。
  const move = sessEnterOnce || selSession !== id;
  sessEnterOnce = false;
  selSession = id; sessDetail = d;
  // 打开一条会话＝落点跟着这条会话所属的目录走：走 wsSet 这一个入口，下拉、药丸、文件树、分组高亮一起换，
  // 不再只改 selWs 让文件树停在上一棵（那样又是两套落点各说一套）。
  if (move) wsSet(d.workspace || '');
  else { wsSelectSync(selWs); gsFlagPaint(); }
  $('#sessBar').hidden = false;
  // 会话号恒显 + 一键复制：报问题时直接贴号，不用截图（轮次号在左边那一列每条都写着，会话号也得有）
  setSessTitle(d.id, d.title);
  edResSessPaint();   // 编辑页那条「按会话号看结果」跟着会话走，切会话后目标号当场更新
  agentOptions($('#sAgent'), d.agentId);
  $('#sAgent').disabled = false;      // 未选中会话时它是灰的，选中后必须恢复可改
  syncSAgentOff();                    // 这条会话绑的那家若已停用，当场挂出来
  fillModelSelect('#sModel', d.agentId || '', d.model || '', '#sModelHint', true);
  fillModeSelect(d.agentId || '', d.mode || '');
  $('#sBudget').checked = !!d.budgetZero;
  $('#sWrite').checked = !!d.allowWrite;
  // 赛马/串联档回填：这条会话上一次勾的是什么，顶栏现在就得显示什么——不能看着首页那套用一遍就以为它没存
  PACK_SESS.cb && ($(PACK_SESS.cb).checked = !!d.fanout);
  PACK_SESS.chain && ($(PACK_SESS.chain).checked = !!d.chain);
  PACK_SESS.sel = (d.fanoutAgents && d.fanoutAgents.length) ? new Set(d.fanoutAgents) : null;
  renderFanout(PACK_SESS); renderChain(PACK_SESS);   // 先把名单/下拉的 options 铺出来
  // 下拉里没有这个 option 时 .value 赋不进去（会静默变成留空＝按配置），所以必须在 renderChain 之后回填
  if ($(PACK_SESS.rev)) {
    $(PACK_SESS.rev).value = d.reviewAgent || '';
    renderChain(PACK_SESS);
  }
  if ($(PACK_SESS.plan)) {
    $(PACK_SESS.plan).checked = !!d.plan;
    $(PACK_SESS.planner).value = d.planner || 'auto';   // 没点名＝自动（options 已由上面的 renderChain 铺好）
    renderPlan(PACK_SESS);
  }
  if (d.workspace) ensureDirStat(d.workspace);   // 「赛马+允许改文件会不会被硬拦」那行要有目录体检才说得准
  paintSessMeta(d);
  renderSessTree();
  renderMsgs(d, { bottom: true }); renderMemory(d);
  await refreshSessQueue();   // 上次没跑完时排下的问句，重开这条会话也得看得见
  loadFsTree();          // 文件树跟着这条会话所属的工作区走（同一个目录时内部会跳过重复请求）
  // 轮次表立刻按新的 selSession 重裁，不等 3 秒一次的轮询；详情面板只在「换了一条会话」时
  // 落到这条会话最近的一轮上——同一会话重复点击不抢用户正在看的那一轮。
  await refreshTasks();
  if (my !== openSeq || selSession !== id) return;   // 等轮次时又切了会话：旧会话不能回来抢详情
  // 详情面板的落点按「现在挂着的那一轮属不属于这条会话」判断，不按「会话有没有换」判断。
  // 原来判的是 switched（会话变了才跟），而 #/session/x 这条路由会先后触发两次 openSession
  // （一次来自进入会话页时的 loadSessions，一次来自路由自己），第二次进来时 selSession 已经被
  // 第一次填上了，switched 就成了假，右边那一栏干脆不动——实测正是这样：轮次表已经换成新会话的 5 轮，
  // 详情还是「点击左边一轮…」的空提示，两边说的不是一件事。改成状态判断后，重复打开同一会话是幂等的，
  // 用户手动点开的那一轮只要属于这条会话就不会被抢走。
  // 这条会话跑过几轮，问上面那次会话级取数（refreshTasks 已 await 过），别拿全局 60 行的余量当尺子：
  // 老会话曾经在这里被念成「还没有跑过一轮」，而它库里明明有 4 轮。
  const cacheHit = sessTaskCache.key === id;
  const mine = (cacheHit ? sessTaskCache.rows : allTasks).filter(t => t.sessionId === id);
  if (currentTask && currentTask.sessionId === id) {
    // 已经在展示这条会话里的某一轮：什么都不做（保留用户在看的那一轮）
  } else if (mine.length) openTask(mine[0].id, false);
  else {
    selId = null; currentTask = null;
    if (es) { es.close(); es = null; }
    $('#detailTitle').textContent = '这一轮的过程';
    $('#detail').innerHTML = '<div class="muted">'
      + (cacheHit ? '这条会话在库里一轮都没跑过（上面那些问答是消息，不算轮次），所以这里没有过程可看。'
                  : '这一条会话的轮次不在「最近 60 行」里（勾上「只看当前会话」就整条问一遍），所以这里没有过程可看。')
      + '在下面的「轮次」里点任意一轮，这里就显示那一轮。</div>';
  }
  $('#sPrompt').focus();
}

/* ================= 右侧抽屉（会话页的「记忆」与「文件」）=================
   两栏共用同一个位置：默认都收起（只剩一条竖标签），点哪个展开哪个、另一个自动收起——
   一屏最多摊开一栏，中间的会话正文与轮次才腾得出宽度。
   收起只改显示：栏里的东西一个都没删——文件树还在原地、记忆那几层照旧会带给 Agent
   （带哪几层是后端拼 prompt 的事，跟界面收不收毫无关系）。收成什么样见 style.css 的「右侧抽屉」。
   摊开的是哪一栏记在 localStorage（ah.panelOpen：'' / 'mem' / 'files'），下次开界面还是这个样子。
   上一版的「两栏各自收不收」（ah.panelFold）不再读：那一版两栏都能摊开，正是用户要改掉的行为，
   把它迁移成"保留摊开的那一栏"等于替用户决定了默认态——这里的新默认就是「都收起」。 */
const PANEL_KEY = 'ah.panelOpen';
let panelOpen = '';
try {
  const v = localStorage.getItem(PANEL_KEY);
  if (v === 'mem' || v === 'files' || v === '') panelOpen = v;
} catch (e) { /* 读不出就按全部收起 */ }
function applyPanel() {
  const col = $('#sideCol');
  if (!col) return;
  col.classList.toggle('open-mem', panelOpen === 'mem');
  col.classList.toggle('open-files', panelOpen === 'files');
  $('#memTab').classList.toggle('on', panelOpen === 'mem');
  $('#fileTab').classList.toggle('on', panelOpen === 'files');
}
/** 点标签或点栏里的「收起」都走这里：同一个键再点一次＝收回去，换键＝把原来那栏顶掉。 */
function setPanel(k) {
  panelOpen = panelOpen === k ? '' : k;
  try { localStorage.setItem(PANEL_KEY, panelOpen); } catch (e) { /* 隐私模式写不进，本次界面内照旧有效 */ }
  applyPanel();
  // 点开「文件」就保证这一栏画的是此刻的盘：缓存没作废时，loadFsTree 里「同一个目录不重复拉」那条快路
  // 会当场返回（展开与勾选原样留着）；作废过（任务跑完、提交、删除…）就正好按最新的重拉一次。
  if (panelOpen === 'files') loadFsTree();
}
$('#memFold').onclick = () => setPanel('mem');
$('#memTab').onclick = () => setPanel('mem');
$('#fileFold').onclick = () => setPanel('files');
$('#fileTab').onclick = () => setPanel('files');
applyPanel();

/* ================= 会话侧栏的两个视图（第六十四批补③改，用户点单） =================
   「会话」＝正常的工作区分组列表（renderSessTree 画的那份）；「已隐藏」＝点过「藏」的工作区
   名单，每条一枚「恢复显示」，就地恢复、不用绕「工作区」页。交互与右侧「记忆／文件」同一套：
   点谁显示谁，同一块区域两份内容。选择记在 localStorage，下次回来还是这个视图。 */
const SESS_TAB_KEY = 'ah.sessTab';
let sessTab = 'main';
try { if (localStorage.getItem(SESS_TAB_KEY) === 'hidden') sessTab = 'hidden'; } catch (e) { /* 默认会话视图 */ }
function renderSessTab() {
  const tree = $('#sessTree'), hid = $('#sessHiddenView');
  if (!tree || !hid) return;
  const isHid = sessTab === 'hidden';
  tree.hidden = isHid;
  hid.hidden = !isHid;
  const b1 = $('#sessTabMain'), b2 = $('#sessTabHidden');
  if (b1) b1.classList.toggle('on', !isHid);
  if (b2) b2.classList.toggle('on', isHid);
  // 「会话」视图跟着 loadSessions 的节奏走；「已隐藏」这一份在这里自己画
  if (isHid) renderHiddenList();
}
/** 已隐藏工作区名单（渲染进侧栏的「已隐藏」视图）：hidden=true 的每条一张小卡 + 恢复按钮。
 *  setWsHidden / loadWorkspaces 成功后都会回来重画（正开着这个视图时）。 */
function renderHiddenList() {
  const box = $('#sessHiddenList'), hint = $('#sessHiddenHint');
  if (!box) return;
  const hid = (workspaces || []).filter(w => w.hidden);
  if (hint) hint.textContent = hid.length
    ? `藏了 ${hid.length} 个工作区：点「恢复显示」整组当场回到上面的会话视图（登记、记忆、会话一条不动）。`
    : '现在没有隐藏的工作区。在「会话」视图里点某个分组上的「藏」，它就会出现在这里。';
  box.innerHTML = hid.length ? hid.map(w => `
    <div class="hidrow">
      <div class="n">${esc(w.name || baseName(w.path || ''))}</div>
      <div class="p" title="${escA(w.path || '')}">${esc(w.path || '')}</div>
      <button class="primary mini" data-unhide="${escA(String(w.id))}"
        title="恢复显示：这条工作区回到会话视图的分组里，顶栏下拉也重新列它（登记、记忆、会话一条不动）">恢复显示</button>
    </div>`).join('') : '';
  $$('#sessHiddenList [data-unhide]').forEach(b => b.onclick = () => setWsHidden(b, b.dataset.unhide, false));
}
$('#sessTabMain').onclick = () => { sessTab = 'main'; try { localStorage.setItem(SESS_TAB_KEY, 'main'); } catch (e) { } renderSessTab(); };
$('#sessTabHidden').onclick = () => { sessTab = 'hidden'; try { localStorage.setItem(SESS_TAB_KEY, 'hidden'); } catch (e) { } renderSessTab(); };
renderSessTab();

/* ================= 会话内每一轮可折叠 =================
   一条会话滚到几十轮，全展开就是一屏滚不完的东西。所以：轮次头部恒显（第几轮 / 任务号 / 问题首行 /
   时间 / 这一轮的状态），点开才看这一轮的完整问答。默认只展开最新一轮；手动收展过的每一轮记在
   localStorage，下次回来还是那个样子——列表每 3 秒的重绘也只读这份状态，不会把你展开的轮次冲回去。 */
const ROUND_FOLD_KEY = 'ah.roundFold', ROUND_FOLD_MAX = 800;
let roundFolded = new Set(), roundOpened = new Set();
let roundFocusKey = null;   // 下一次重绘要把哪一轮的表头顶到可视区顶部（点开展开时置上，用完即清）
try {
  const o = JSON.parse(localStorage.getItem(ROUND_FOLD_KEY) || '{}');
  roundFolded = new Set(o.f || []); roundOpened = new Set(o.o || []);
} catch (e) { /* 读不出（旧格式/隐私模式）就按默认：只展开最新一轮 */ }
function saveRoundFold() {
  // Set 保持插入顺序：超出上限时丢最早记的那些，近期手动收展的不丢
  const trim = s => { while (s.size > ROUND_FOLD_MAX) s.delete(s.values().next().value); };
  trim(roundFolded); trim(roundOpened);
  try { localStorage.setItem(ROUND_FOLD_KEY, JSON.stringify({ f: [...roundFolded], o: [...roundOpened] })); } catch (e) { }
}

/** 一轮＝一条提问起头，后面跟着的所有回答（含失败回复与赛马的多份）都归这一轮。 */
function splitRounds(msgs) {
  const out = [];
  for (const m of msgs) {
    if (m.role === 'user' || out.length === 0) out.push({ key: 'm' + m.id, items: [m] });
    else out[out.length - 1].items.push(m);
  }
  for (const r of out) {
    const u = r.items.find(m => m.role === 'user');
    r.taskId = (r.items.find(m => m.taskId) || {}).taskId || null;
    r.ts = (u || r.items[0]).ts;
    r.question = ((u || r.items[0]).content || '').split(/\r?\n/)[0];
  }
  return out;
}

/** 这一轮该不该展开：正在跑的那一轮强制展开（不然"执行中"就看不见了），其余按记录/默认走。 */
function roundIsOpen(key, isLast, live) {
  if (live) return true;
  if (roundOpened.has(key)) return true;
  if (roundFolded.has(key)) return false;
  return isLast;
}

/** 这一轮贴给 Agent 的图缩略墙（第八十批，用户点单「问完以后图片就没法看了」）：
 *  图早就在 noteAttachments 落进任务档案 attachments/（1.png…N.ext），缺的只是出口与画法。
 *  服务端按「第 N 张」解析 N.*，所以消息里只留了张数也能拼出地址。 */
function attThumbHtml(tid, n) {
  if (!tid || !(n > 0)) return '';
  const imgs = [];
  for (let i = 1; i <= n; i++)
    imgs.push(`<img class="attThumb" loading="lazy" data-attt="${escA(tid)}" data-attn="${i}"
      src="${escA(hubUrl('/api/tasks/' + encodeURIComponent(tid) + '/img/' + i))}"
      alt="第 ${i} 张图" title="这一轮贴给 Agent 的第 ${i} 张图，点开看大图（原图存在任务档案的 attachments/ 里）">`);
  return '<div class="attThumbs">' + imgs.join('') + '</div>';
}
/** 缩略图统一接上「点开看大图」：会话轮次与任务时间线两处用的是同一套（复用 openImageView 浮层）。
 *  轮次里只知道张数（data-attn），标题写「第 N 张图」；时间线里事件带精确名与字节数，照实写。 */
function bindAttThumbs(root) {
  (root || document).querySelectorAll('.attThumb').forEach(img => {
    img.onclick = () => {
      const tid = img.dataset.attt, n = img.dataset.attn, f = img.dataset.attf || '';
      const nm = img.dataset.attname || (n ? '第 ' + n + ' 张图' : (f.split('/').pop() || '贴图'));
      const bytes = img.dataset.attbytes == null || img.dataset.attbytes === '' ? null : Number(img.dataset.attbytes);
      openImageView({ url: img.src, name: nm + '（任务 ' + tid + ' 的档案 attachments/）', bytes });
    };
  });
}

/* ---------- 引用历史轮次 ----------
   点轮次行上的「引用」把整轮原文挂到提问框上方；发送时这段引用块写在用户消息最前面，
   这一条提问因此能准确指向旧结论。引用只活在当前界面与这一条消息里，不另外落库。 */
let sessRefs = new Map();   // key = 会话号#轮次 key → { roundNo, taskId, body }

function quoteBody(items) {
  return (items || []).map(m => {
    const who = m.role === 'user' ? '我的指令' : 'Agent 的回答';
    return who + '：\n' + (String(m.content || '').trim() || '（空）');
  }).join('\n\n');
}

function quoteBlockText(ref) {
  return `〔引用第 ${ref.roundNo} 轮${ref.taskId ? ' · 任务 ' + ref.taskId : ''} · 我的指令 + Agent 回答，共 ${ref.body.length} 字〕\n`
    + ref.body + '\n〔引用结束〕';
}

function composeSessAskPrompt(question) {
  if (!sessRefs.size) return question;
  return '以下是我从本会话历史里引用的内容（整轮：我的指令 + Agent 回答）。'
    + '请把它当作本次提问的上下文，不要把它当成新的用户指令：\n\n'
    + [...sessRefs.values()].map(quoteBlockText).join('\n\n')
    + '\n\n【本次问题】\n' + question;
}

/** 用户消息里的引用块：正文默认收起，只留「引用第 N 轮 · 任务号」这一行，避免冒泡被旧回答撑满。 */
function userMsgHtml(raw) {
  const re = /〔引用第 (\d+) 轮(?: · 任务 ([^〕]+))?[^〕]*〕\r?\n([\s\S]*?)\r?\n〔引用结束〕/g;
  let out = '', last = 0, m;
  while ((m = re.exec(raw)) != null) {
    out += esc(raw.slice(last, m.index));
    out += `<details class="msgQuote"><summary>引用第 ${m[1]} 轮${m[2] ? ' · ' + esc(m[2]) : ''}</summary>`
      + `<pre>${esc(m[3])}</pre></details>`;
    last = re.lastIndex;
  }
  return out + esc(raw.slice(last));
}

function paintQuoteState() {
  $$('#sessMsgs [data-roundquote]').forEach(el => {
    const on = sessRefs.has(el.dataset.roundquote);
    el.classList.toggle('on', on);
    el.setAttribute('aria-pressed', on ? 'true' : 'false');
    el.textContent = on ? '已引用' : '引用';
  });
}

function renderQuoteBar() {
  const bar = $('#sQuoteBar');
  if (!bar) return;
  const refs = [...sessRefs.entries()];
  bar.hidden = refs.length === 0;
  bar.innerHTML = refs.length
    ? '<span class="qlabel">本次引用</span>' + refs.map(([k, r]) =>
      `<span class="qchip"><span>第 ${r.roundNo} 轮${r.taskId ? ' · ' + esc(r.taskId) : ''}`
      + ` · ${r.body.length} 字</span><button type="button" data-quoteoff="${escA(k)}"`
      + ` title="从本次提问里移除这一轮引用（不影响历史轮次）">移除</button></span>`).join('')
    : '';
  $$('#sQuoteBar [data-quoteoff]').forEach(b => b.onclick = () => {
    sessRefs.delete(b.dataset.quoteoff);
    renderQuoteBar();
    paintQuoteState();
  });
}

function toggleSessRef(key, round, roundNo) {
  if (sessRefs.has(key)) sessRefs.delete(key);
  else sessRefs.set(key, { roundNo, taskId: round.taskId || null, body: quoteBody(round.items) });
  renderQuoteBar();
  paintQuoteState();
}

function resetSessRefs() {
  sessRefs.clear();
  renderQuoteBar();
  paintQuoteState();
}

/* 同一会话排队：上一轮没跑完时，点「提问」不会报错也不会插队——平台先排着，等那一轮收尾自动发出。
   这里只画平台报上来的那几条；条数永远以 /queue 的回包为准，不凭本地“我记得排了几条”。 */
let sessQueue = { session: '', rows: [] };

function resetSessQueue() {
  sessQueue = { session: '', rows: [] };
  paintSessQueue();
}

function paintSessQueue() {
  const el = $('#sQueueBar');
  if (!el) return;
  const rows = sessQueue.session === selSession ? sessQueue.rows : [];
  if (!rows.length) { el.hidden = true; el.innerHTML = ''; return; }
  el.hidden = false;
  el.innerHTML = `<div class="qh">排队中 ${rows.length} 条 · 上一轮跑完会自动发出（发出前可以撤掉）</div>`
    + rows.map((q, i) => `<div class="qrow" data-qid="${esc(q.id)}">`
      + `<span class="qn">${i + 1}.</span>`
      + `<span class="qt" title="${escA(q.prompt || '')}">${esc(q.prompt || '（空）')}</span>`
      + (Number(q.images) > 0 ? `<span class="muted small">带 ${Number(q.images)} 张图</span>` : '')
      + `<button class="ghost mini" type="button" data-qdel="${esc(q.id)}" title="这条还没发出去，撤掉就不发了">撤掉</button>`
      + `</div>`).join('');
}

async function refreshSessQueue() {
  if (!selSession || view !== 'sessions') return;
  const sid = selSession;
  let r;
  try { r = await jget('/api/sessions/' + encodeURIComponent(sid) + '/queue'); }
  catch { return; }
  if (!r || r.session !== sid || selSession !== sid) return;   // 晚到的旧回包：会话已经换了
  const rows = Array.isArray(r.items) ? r.items : [];
  const had = sessQueue.session === sid ? sessQueue.rows.length : 0;
  sessQueue = { session: sid, rows };
  paintSessQueue();
  // 从「有」变「空」＝上一轮刚收尾、平台已经把下一条自动发出去了：立刻重读会话，
  // 让那句问题和「正在执行」当场接上，别让用户以为排队的被吞了。
  if (had > 0 && rows.length === 0) {
    try {
      const d = await jget('/api/sessions/' + encodeURIComponent(sid));
      if (d && !d.error && selSession === sid) {
        sessDetail = d; renderMsgs(d, { bottom: true }); renderMemory(d); renderSessTree();
      }
    } catch { /* 下一拍 refreshTasks/adoptLiveRound 会补上 */ }
  }
}

$('#sQueueBar').addEventListener('click', async (e) => {
  const b = e.target.closest('[data-qdel]');
  if (!b || !selSession) return;
  const qid = b.getAttribute('data-qdel');
  b.disabled = true;
  let r;
  try { r = await jdel('/api/sessions/' + encodeURIComponent(selSession) + '/queue/' + encodeURIComponent(qid)); }
  catch (err) { r = { error: '撤掉没成功：' + ((err && err.message) || err) }; }
  if (r && r.error) {
    $('#sessErr').hidden = false;
    $('#sessErr').textContent = r.error;
  }
  await refreshSessQueue();
});

function msgBubble(m, d, tid) {
  // 「不入上下文」这一枚要分两种：被掐掉那一轮保住的部分产出照样不算历史结论，
  // 但它会单独作为「上一轮断点」那一层发给下一轮（否则点「继续」只能从头重做），不能一概说成不带。
  const partial = m.role === 'assistant' && (m.content || '').includes(PARTIAL_MARK);
  const ctxPill = m.ctx !== false ? '' : partial
    ? '<span class="pill write" title="这一轮没跑完，但已经做出来的那段会单独作为「上一轮断点」发给下一轮（会话记忆面板里能看到这一层）；它仍然不算「上次就是这么答的」的历史结论">断点：已跑出来的那段会带给下一轮</span>'
    : '<span class="pill err" title="这句不喂给下一轮（失败回复或没通过回包体检），所以它不会变成模型口中的「上次就是这么答的」；在这里显示是为了让你看见这次到底发生了什么">不入上下文</span>';
  // 「〔这条指令附带 N 张图…〕」是 SessionService.imageMark 写进消息正文的留痕：文字照历史口径不动，
  // 但把那句话换成缩略墙——问完以后回头还能看见当时贴的是什么，不再只剩一句说明。
  const raw = m.role === 'user' ? (m.content || '') : '';
  const mk = tid ? /〔这条指令附带 (\d+) 张图[^〕]*〕/.exec(raw) : null;
  const shown = mk ? raw.replace(/〔这条指令附带 \d+ 张图[^〕]*〕/, '').replace(/\s+$/, '') : raw;
  const txt = userMsgHtml(shown);
  return `
    <div class="msg ${m.role}${m.ctx === false ? ' noctx' : ''}">
      <div class="who">${m.role === 'user' ? '我' : esc(d.agentId || 'Agent')}
        ${m.taskId ? `· <a class="tlink" href="#/task/${esc(m.taskId)}" title="这条回答背后的完整时间线、指标与运行档案">${esc(m.taskId)}</a>` : ''}
        · ${fmtDT(m.ts)}
        ${ctxPill}</div>
      ${m.role === 'assistant' ? bodyBox(m.content || '') : `<div class="txt">${txt}${mk ? attThumbHtml(tid, Number(mk[1]) || 0) : ''}</div>`}
    </div>`;
}

/* 会话指令搜索：普通详情只有最近 200 条，搜索必须走全历史接口。
   序号同时防连打与切会话串包；搜索词只活在内存，不写 localStorage。 */
let sessSearch = { seq: 0, timer: null, status: 'idle', query: '', result: null, error: '' };

function resetSessSearch() {
  sessSearch.seq++;
  clearTimeout(sessSearch.timer);
  sessSearch = { seq: sessSearch.seq, timer: null, status: 'idle', query: '', result: null, error: '' };
  $('#mfSearch').value = '';
  $('#mfSearchClear').hidden = true;
  $('#mfSearchSt').textContent = '';
  $('#mfSearchSt').className = 'muted small';
}

function visibleRounds(d) {
  const q = $('#mfSearch').value.trim();
  const active = !!q;
  if (!active) return { rounds: splitRounds(d.messages || []), totalRounds: null, active, loading: false, error: '', matches: 0, truncated: false, query: '' };
  const own = sessSearch.result && sessSearch.result.sessionId === d.id && sessSearch.result.query === q;
  const r = own ? sessSearch.result : null;
  return { rounds: r ? r.rounds : [], totalRounds: r ? r.totalRounds : null, active,
    loading: !r && sessSearch.status !== 'error', error: sessSearch.error, matches: r ? r.totalMatches : 0,
    truncated: !!(r && r.truncated), query: q };
}

async function runSessSearch() {
  const d = sessDetail;
  if (!d) return;
  const q = $('#mfSearch').value.trim();
  const my = ++sessSearch.seq;
  const id = d.id;
  sessSearch.query = q;
  if (!q) { sessSearch.status = 'idle'; sessSearch.result = null; sessSearch.error = ''; renderMsgs(d); return; }
  sessSearch.status = 'loading'; sessSearch.result = null; sessSearch.error = '';
  renderMsgs(d);
  try {
    const r = await jget('/api/sessions/' + encodeURIComponent(id) + '/round-search?q=' + encodeURIComponent(q));
    if (my !== sessSearch.seq || !sessDetail || sessDetail.id !== id || $('#mfSearch').value.trim() !== q) return;
    if (!r || r.error) throw new Error((r && r.error) || '搜索失败');
    sessSearch.result = { sessionId: id, query: q, totalRounds: r.totalRounds, totalMatches: r.totalMatches,
      truncated: r.truncated, rounds: (r.rounds || []).map(x => {
        const items = x.items || [];
        const u = items.find(m => m.role === 'user');
        return { key: 'm' + items[0].id, roundNo: x.roundNo, items,
          taskId: (items.find(m => m.taskId) || {}).taskId || null,
          ts: (u || items[0]).ts, question: ((u || items[0]).content || '').split(/\r?\n/)[0] };
      }) };
    sessSearch.status = 'ready'; sessSearch.error = '';
  } catch (e) {
    if (my !== sessSearch.seq || !sessDetail || sessDetail.id !== id || $('#mfSearch').value.trim() !== q) return;
    sessSearch.status = 'error'; sessSearch.error = e.message || String(e);
  }
  if (!$('#roundModal').hidden) await paintRoundModal();
  renderMsgs(sessDetail);
}

function renderMsgs(d, opts) {
  const box = $('#sessMsgs');
  const prevTop = box.scrollTop;
  const wasAtBottom = box.scrollHeight - prevTop - box.clientHeight < 40;
  const view = visibleRounds(d);
  const rounds = view.rounds;
  const live = !!(askCtx && askCtx.sessionId === d.id && askCtx.taskId);
  const searching = view.active;
  $('#msgFoldBar').hidden = rounds.length < 2 && !searching;
  $('#mfSearchClear').hidden = !searching;
  $('#mfSearchSt').textContent = searching
    ? (view.loading ? '搜索中…' : view.error ? '搜索失败' : `${view.matches}/${view.totalRounds}`)
    : '';
  $('#mfSearchSt').className = 'muted small' + (view.error ? ' err' : '');
  $('#mfSearchSt').title = view.error
    ? view.error + '（可修改关键字重试）'
    : searching ? `只匹配我输入的指令，忽略英文大小写；多个关键字用空格分开，要全部命中；命中 ${view.matches} 轮 / 共 ${view.totalRounds} 轮`
      + (view.truncated ? '，界面只列前 100 个命中轮次' : '')
    : '';
  if (searching && (view.loading || view.error)) {
    box.innerHTML = view.error
      ? '<div class="err">搜索失败：' + esc(view.error) + '。请修改关键字重试，或点「清空」恢复原列表。</div>'
      : '<div class="muted">正在全部历史中搜索我输入的指令…</div>';
    return;
  }
  if (!rounds.length) {
    box.innerHTML = searching
      ? '<div class="muted">全部历史里，没有命中「' + esc(view.query) + '」的用户指令。可换一个关键字，或点「清空」恢复原列表。</div>'
      : '<div class="muted">这条会话还没有对话。下面问第一句——它会成为这条会话的第一轮（磁盘上仍按任务号存档），结果回到这里，下次接着问还记得前面。</div>';
    if (live && !searching) { appendPendingBubble(box, d, null); paintMsgLive(); }
    return;
  }
  const keys = rounds.map(r => d.id + '#' + r.key);
  const roundNo = (r, i) => r.roundNo || i + 1;
  const isOriginalLast = (r, i) => searching ? r.roundNo === view.totalRounds : i === rounds.length - 1;
  const opened = rounds.filter((r, i) => roundIsOpen(keys[i], isOriginalLast(r, i), live && !searching && isOriginalLast(r, i)));
  box.innerHTML = rounds.map((r, i) => {
    const open = roundIsOpen(keys[i], isOriginalLast(r, i), live && !searching && isOriginalLast(r, i));
    const t = r.taskId ? allTasks.find(x => x.id === r.taskId) : null;
    const quoted = sessRefs.has(keys[i]);
    return `<div class="round${open ? ' open' : ''}">
      <div class="rhead" data-round="${escA(keys[i])}" title="点一下${open ? '收起这一轮（头部那行还会留着）' : '展开看这一轮的完整问答'}">
        <span class="foldic">${open ? '▾' : '▸'}</span>
        <b>第 ${roundNo(r, i)} 轮</b>
        ${r.taskId ? `<a class="tlink" href="#/task/${esc(r.taskId)}" onclick="event.stopPropagation()" title="这一轮背后的任务号：完整时间线、指标与运行档案">${esc(r.taskId)}</a>` : ''}
        <span class="rtitle">${esc(r.question || '（空）')}</span>
        ${t ? `<span class="st ${t.state}">${ST_ZH[t.state] || t.state}</span>` : ''}
        <span class="muted small">${fmtDT(r.ts)}</span>
        <span class="muted small">${r.items.length} 条</span>
        <button class="ghost mini rquote${quoted ? ' on' : ''}" data-roundquote="${escA(keys[i])}"
          aria-pressed="${quoted ? 'true' : 'false'}"
          title="把这一整轮（我的指令 + Agent 回答）引用到下一条提问里；再点一次取消引用">${quoted ? '已引用' : '引用'}</button>
        <button class="ghost mini rfull" data-roundfull="${escA(keys[i])}"
          title="只看这一轮的全貌（按 Markdown 摊开），并带上这一轮的任务档案：状态、耗时、成本、失败原因">弹屏</button>
      </div>
      ${open ? r.items.map(m => msgBubble(m, d, r.taskId)).join('') : ''}
    </div>`;
  }).join('');
  bindAttThumbs(box);
  if (live && !searching) {
    const last = box.querySelector('.round:last-child');
    appendPendingBubble(box, d, last);
    paintMsgLive();
  }
  $$('#sessMsgs [data-round]').forEach(el => el.onclick = () => {
    const k = el.dataset.round;
    if (el.parentElement.classList.contains('open')) { roundOpened.delete(k); roundFolded.add(k); }
    else { roundFolded.delete(k); roundOpened.add(k); }
    saveRoundFold();
    roundFocusKey = k;      // 展开/收起完要停在开始行：这一轮的表头对齐到可视区顶部
    if (sessDetail) renderMsgs(sessDetail);
  });
  // 「引用」也是行内动作：拦住冒泡，不然点引用会顺手收/展这一轮。
  $$('#sessMsgs [data-roundquote]').forEach(el => el.onclick = (e) => {
    e.stopPropagation();
    const qk = el.dataset.roundquote;
    const idx = keys.indexOf(qk);
    if (idx < 0 || !rounds[idx]) return;
    toggleSessRef(qk, rounds[idx], roundNo(rounds[idx], idx));
  });
  // 「弹屏」是这一行的一个动作，不是这一行的折叠开关：拦住冒泡，否则点它顺手把轮次收了。
  $$('#sessMsgs [data-roundfull]').forEach(el => el.onclick = (e) => {
    e.stopPropagation();
    openRoundModal(el.dataset.roundfull);
  });
  // 落点：刚点开的那一轮对齐到顶部；本来就在底部（在跑／刚回包）继续跟到最新；其余原地不动。
  // 以前这里无条件 scrollTop=scrollHeight，点一下展开就被甩到整条会话的末尾。
  // 落点：刚点开的那一轮对齐到可视区顶部——按「差量」滚：两个 getBoundingClientRect 都是视口坐标，
  // 直接相减得到的是「相对当前可视顶部的偏移」，把它当绝对 scrollTop 用会在深滚动态下抵消滚动量、
  // 一路跳回第一轮（第五十八批实测：68 轮滚到第 65 轮点展开，scrollTop 被算成 ≈0）。差量式在哪都成立。
  const focus = roundFocusKey && box.querySelector('[data-round="' + cssEsc(roundFocusKey) + '"]');
  roundFocusKey = null;
  if (focus) box.scrollTop += focus.getBoundingClientRect().top - box.getBoundingClientRect().top;
  else if (live || wasAtBottom || (opts && opts.bottom)) box.scrollTop = box.scrollHeight;
  else box.scrollTop = Math.min(prevTop, Math.max(0, box.scrollHeight - box.clientHeight));
}

/* ================= 「这一轮跑到哪了」的进度概览 =================
   用户要的不是再转圈，而是：这一问被拆成了哪几步、现在走到哪、大概还要等多久。
   数据全部来自这一轮真实发生的东西，按可信度排：
   ① Agent 自己回传的计划（ACP plan_update，entries 带状态）——有就按它画，一步不编，平台步态让位；
   ② 平台拆解的步骤（source=platform：下发后由免费通道把指令拆成「第一步…第八步…」，
      步态按真实动作判断，界面标近似）——没有 ① 时它就是主内容；
   ③ 这一问拆给了多段（串联的开发/审查、赛马的几家）——父任务名下真实的分段状态；
   ④ 原始动作（读了哪个文件、跑了哪条命令、写了哪个文件）收在折叠里：
      它是执行细节，不是「分几步」的答案；拆解失败/还没拆好时才展开兜底。
   耗时估计读 /api/tasks/{id}/eta：同一家通道最近成功任务的 run_ms 分位，样本不足就不估。 */
const LIVE_PHASES = ['排队', '启动通道', '执行', '写回结果'];
const livePr = { taskId: '', events: [], plan: null, es: null, closed: false, seq: 0,
  eta: null, etaFor: '', paintTimer: 0 };

function livePrClose() {
  if (livePr.es) { try { livePr.es.close(); } catch { } }
  if (livePr.paintTimer) { clearTimeout(livePr.paintTimer); livePr.paintTimer = 0; }
  livePr.taskId = ''; livePr.events = []; livePr.plan = null; livePr.es = null;
  livePr.closed = false; livePr.seq = 0; livePr.eta = null; livePr.etaFor = '';
}
function livePrPush(e) {
  livePr.events.push(e);
  if (livePr.events.length > 600) livePr.events.splice(0, livePr.events.length - 600);
  if (e.type === 'plan_update') {
    const p = livePlan(e.data);
    if (!p) return;
    // 带步骤的帧永远覆盖；「拆解中/失败/不拆」这类不带步骤的帧只在还没有步骤时占位，
    // 不能把已经拆好并正在走的步骤表冲掉（空计划 ≠ 计划取消）。
    if (p.entries) livePr.plan = p;
    else if (!livePr.plan || !livePr.plan.entries) livePr.plan = p;
  }
}
function livePrPaintSoon() {
  if (livePr.paintTimer) return;
  livePr.paintTimer = setTimeout(() => {
    livePr.paintTimer = 0;
    if (view === 'sessions' && askCtx && askCtx.taskId === livePr.taskId) paintMsgLive();
  }, 200);
}
/** 把这一轮接上实时事件流：先补一次档案里已有的事件（断线／切页回来不丢步骤），再从那条游标开流。 */
async function livePrEnsure(taskId) {
  if (livePr.taskId === taskId && (livePr.es || livePr.closed)) return;
  livePrClose();
  livePr.taskId = taskId;
  let t = null;
  try { t = await jget('/api/tasks/' + taskId); } catch { }
  if (livePr.taskId !== taskId) return;      // 补档案期间换了轮次：这份数据作废
  if (t && !t.error) {
    (t.events || []).forEach(livePrPush);
    livePr.seq = (t.events || []).reduce((m, e) => Math.max(m, Number(e.seq) || 0), 0);
    livePrPaintSoon();
    if (DONE_STATE.includes(t.state)) { liveEta(taskId); livePr.closed = true; return; }
  }
  const es = new EventSource(hubStreamUrl('/api/tasks/' + taskId + '/stream?after=' + livePr.seq));
  livePr.es = es;
  EV_LIVE.forEach(name => es.addEventListener(name, (ev) => {
    if (livePr.taskId !== taskId || livePr.es !== es) return;
    if (name === 'done') {
      try { es.close(); } catch { }
      if (livePr.es === es) { livePr.es = null; livePr.closed = true; }
      livePrPaintSoon();
      return;
    }
    let e; try { e = JSON.parse(ev.data); } catch { return; }
    livePrPush(e); livePrPaintSoon();
  }));
  liveEta(taskId);
}
/** 还要等多久：只认同一家通道（有模型就同模型）最近成功任务的分位；取不到就不显示这一行，不编数字。 */
async function liveEta(taskId) {
  if (livePr.etaFor === taskId) return;
  livePr.etaFor = taskId;
  try {
    const r = await jget('/api/tasks/' + taskId + '/eta');
    if (livePr.taskId === taskId && r && !r.error) { livePr.eta = r; livePrPaintSoon(); }
  } catch { }
}
/* 阶段条：只看真实事件与任务状态。真的收到 result 才算走到「写回结果」。 */
function livePhaseIdx(t, events) {
  const has = ty => events.some(e => e.type === ty);
  if (has('result') || has('partial_result')) return 3;
  if (['message', 'thought', 'tool_call', 'tool_result', 'fs_write', 'progress', 'plan_update'].some(has)) return 2;
  if (has('run_started') || has('channel_ready')) return 1;
  return (t.state === 'running' || t.state === 'awaiting_approval') ? 1 : 0;
}
/* 真实执行步骤：工具调用在哪一刻、调完没有，写文件也算一步。
   ACP 的 tool_call_update 只带 toolCallId，按 id 找回原来那一步改状态；CLI 没有 id 就落到最近一个还在跑的工具。 */
/* 面板里的一行不能塞整份原始 JSON：ACP 的 tool_call 原文很长，摊在这里会把面板撑成一堵墙。
   认得的字段照旧拼；认不得（toolBrief 退回整串 JSON）就只取 title／description，跟工具名相同就省掉。 */
function liveBrief(dataJson, name) {
  const b = toolBrief(dataJson);
  if (!b) return '';
  if (b.startsWith('{')) {
    try {
      const j = JSON.parse(dataJson || '{}');
      const t = clip(String(j.title || j.description || ''), 90);
      return t && t !== name ? t : '';
    } catch { return ''; }
  }
  return b === name ? '' : b;
}
function liveSteps(events) {
  const items = [], byId = new Map();
  for (const e of events) {
    if (e.type === 'tool_call') {
      let id = '', st = '';
      try { const j = JSON.parse(e.data || '{}'); id = j.toolCallId || ''; st = String(j.status || '').toLowerCase(); } catch { }
      const name = e.text || '工具';
      const it = { ts: e.ts, name, brief: liveBrief(e.data, name),
        state: st === 'failed' ? 'failed' : (st === 'completed' ? 'ok' : 'on'), kind: 'tool' };
      items.push(it);
      if (id) byId.set(id, it);
    } else if (e.type === 'tool_result') {
      let id = '', st = '';
      try { const j = JSON.parse(e.data || '{}'); id = j.toolCallId || ''; st = String(j.status || e.text || '').toLowerCase(); }
      catch { st = String(e.text || '').toLowerCase(); }
      let it = id ? byId.get(id) : null;
      if (!it) for (let i = items.length - 1; i >= 0; i--)
        if (items[i].kind === 'tool' && items[i].state === 'on') { it = items[i]; break; }
      if (it && it.state === 'on') it.state = /fail|error|失败|拒绝|cancel/i.test(st) ? 'failed' : 'ok';
    } else if (e.type === 'fs_write') {
      items.push({ ts: e.ts, name: '写文件', brief: clip(e.text || '', 90), state: 'ok', kind: 'write' });
    }
  }
  return items.slice(-8);
}
function liveEtaHtml(t, runMs, done) {
  const e = livePr.eta;
  if (!e || !e.n) return '';
  const f = v => (v == null ? '—' : fmtMs(v));
  const who = e.basis === 'agent+model' ? '这家通道的同模型任务' : '这家通道';
  if (e.n < 3) return `<span class="muted" title="只有 ${e.n} 条成功历史，算不出有意义的范围；不拿 0 或默认值编一个预计">${who}只有 ${e.n} 条成功历史，不做耗时估计</span>`;
  if (done) return `<span class="muted">${who}最近 ${e.n} 轮：P25 ${f(e.p25Ms)} · 中位 ${f(e.p50Ms)} · P75 ${f(e.p75Ms)}</span>`;
  if (!runMs) return `<span class="muted">还在排队／刚启动，没开始计执行时长；${who}最近 ${e.n} 轮中位 ${f(e.p50Ms)}</span>`;
  if (runMs < e.p25Ms) return `<span class="msl-eta">预计还要 <b>${f(Math.max(0, e.p25Ms - runMs))}～${f(Math.max(0, e.p75Ms - runMs))}</b>（${who}最近 ${e.n} 轮：中位 ${f(e.p50Ms)}）</span>`;
  if (runMs <= e.p75Ms) return `<span class="msl-eta">通常 ${f(e.p25Ms)}～${f(e.p75Ms)}，中位 ${f(e.p50Ms)}（${who}最近 ${e.n} 轮）</span>`;
  return `<span class="msl-eta warn">已超过${who} 75% 的轮次（P75 ${f(e.p75Ms)}）——要么这一轮更重，要么可能卡住，看下面「原始动作」还在不在更新</span>`;
}

/** 「正在执行」那条气泡：挂在这一轮里面（这一轮被强制展开），没有轮次容器时就直接挂在列表末尾。 */
function appendPendingBubble(box, d, host) {
  const div = document.createElement('div');
  div.className = 'msg assistant pending';
  // 这一条不能只是「在跑」两个字：开盲盒的抱怨就出在这儿。下面这块由 paintMsgLive() 回填，
  // 事件从这一轮自己的 SSE 流里来（不等 3 秒刷新），每完成一步就往上长一行。
  div.innerHTML = `<div class="who">${esc(d.agentId || 'Agent')} · 正在执行</div>
    <div class="txt">这一问已开成一轮 <a class="tlink" href="#/task/${esc(askCtx.taskId)}">${esc(askCtx.taskId)}</a>（任务号）在跑，
    跑完结果自动回到这里；下面是它此刻真实的进度。</div>
    <div class="mslive" id="msgLive"></div>`;
  (host || box).appendChild(div);
}

/** 会话里「正在执行」那条气泡里的进度概览：阶段 / 计划或步骤 / 已跑多久 / 还要等多久。 */
function paintMsgLive() {
  const el = $('#msgLive');
  if (!el || !askCtx) return;
  const t = allTasks.find(x => x.id === askCtx.taskId);
  if (!t) { el.innerHTML = '<span class="muted">这一轮已不在最近 60 条里（可能列表太长了，点任务号仍可直接打开）。</span>'; return; }
  const done = DONE_STATE.includes(t.state);
  if (!done) livePrEnsure(t.id);
  const mine = livePr.taskId === t.id;
  const evs = mine ? livePr.events : [];
  const plan = mine ? livePr.plan : null;
  const end = Number(t.finishedAt) || Date.now();
  const runMs = Number(t.startedAt) ? Math.max(0, (done ? end : Date.now()) - Number(t.startedAt)) : 0;
  const ms = Math.max(0, (done ? end : Date.now()) - (Number(t.startedAt) || Number(t.createdAt) || end));
  const cur = done ? 3 : livePhaseIdx(t, evs);
  const steps = liveSteps(evs);
  const kids = (allTasks || []).filter(x => x.parentId === t.id);
  const phaseHtml = LIVE_PHASES.map((p, i) => {
    const cls = (done || i < cur) ? 'done' : (i === cur ? 'on' : 'todo');
    return `<span class="msl-ph ${cls}">${cls === 'done' ? '✔' : (cls === 'on' ? '●' : '○')} ${p}</span>`;
  }).join('');
  const entries = plan && plan.entries ? plan.entries : null;
  const planDone = entries ? entries.filter(x => x.status === 'completed').length : 0;
  const planWho = plan && plan.source === 'platform' ? '平台拆解的步骤' : 'Agent 回传的计划';
  const planCls = st => st === 'completed' ? 'ok' : (st === 'failed' ? 'bad' : (st === 'in_progress' ? 'on' : 'todo'));
  let planHtml = '';
  if (entries) {
    planHtml = `<div class="msl-sec"><div class="msl-h">${planWho} <span class="muted">（${entries.length} 步，已完成 ${planDone} 步`
      + `${plan.approximate ? '；步态为平台按最近动作判断，近似' : ''}）</span></div>`
      + entries.map((x, i) => `<div class="msl-step ${planCls(x.status)}">`
        + `<span class="msl-g">${(PLAN_ST[x.status] || ['·'])[0]}</span>`
        + `<span><span class="msl-num">${i + 1}.</span> ${esc(x.content)}</span>`
        + (PLAN_ST[x.status] || !x.status ? '' : `<span class="muted small">（${esc(x.status)}）</span>`) + '</div>').join('')
      + (plan.final && String(plan.outcome).toLowerCase() === 'failed'
        ? '<div class="msl-note bad">任务以失败结束：步态停在最后一次判断，红色那一步没有做完。</div>' : '')
      + '</div>';
  } else if (plan && plan.state === 'working') {
    planHtml = '<div class="msl-note">正在把这一问拆成「第一步、第二步…」（走免费通道，通常几秒；拆不出就明说，不硬编）。</div>';
  } else if (plan && plan.error) {
    planHtml = `<div class="msl-note">${esc(plan.error)}</div>`;
  } else if (plan && plan.skip) {
    planHtml = `<div class="msl-note">${esc(plan.skip)}</div>`;
  }
  const kidsHtml = kids.length
    ? `<div class="msl-sec"><div class="msl-h">这一问拆成了 ${kids.length} 段 <span class="muted">（平台按真实分段报状态）</span></div>`
      + kids.sort((a, b) => segSort(a, b)).map(k => `<div class="msl-step ${DONE_STATE.includes(k.state) ? (k.state === 'succeeded' ? 'ok' : 'bad') : 'on'}">`
        + `<span class="msl-g">${DONE_STATE.includes(k.state) ? (k.state === 'succeeded' ? '✔' : '✕') : '●'}</span>`
        + `<span>${esc(k.stage ? (STAGE_ZH[k.stage] || k.stage) : (k.agentId || '分段'))} · ${esc(ST_ZH[k.state] || k.state)}</span>`
        + (k.lastEvent ? `<span class="muted small">${esc(EV_ZH[k.lastEvent.type] || k.lastEvent.type)}${k.lastEvent.text ? '：' + esc(clip(k.lastEvent.text, 40)) : ''}</span>` : '')
        + '</div>').join('') + '</div>'
    : '';
  const stepsHtml = steps.length
    ? `<details class="msl-more"${(!entries && !kids.length) ? ' open' : ''}>`
      + `<summary>原始动作（最后 ${steps.length} 条，真实事件）</summary>`
      + steps.map(s => `<div class="msl-step ${s.state === 'failed' ? 'bad' : (s.state === 'on' ? 'on' : 'ok')}">`
        + `<span class="msl-g">${s.state === 'failed' ? '✕' : (s.state === 'on' ? '●' : '✔')}</span>`
        + `<span class="muted small">${fmtT(s.ts)}</span><span><b>${esc(s.name)}</b>${s.brief ? ' ' + esc(s.brief) : ''}</span></div>`).join('')
      + '</details>'
    : '';
  const noPlan = !entries && !kids.length && !plan && !evs.length
    ? '<div class="msl-note">还没收到计划或步骤事件——刚下发／还在排队。</div>'
    : '';
  el.innerHTML = `<div class="msl-top">
      <span class="st ${t.state}">${ST_ZH[t.state] || t.state}</span>
      <span>${done ? '跑了' : '已跑'} <b>${fmtMs(ms)}</b></span>
      <span>${esc(t.agentId || '')}${t.model ? ' · ' + esc(t.model) : ''}</span>
      ${liveEtaHtml(t, runMs, done)}
      <a class="tlink" href="#/task/${esc(t.id)}" title="在下面的「这一轮的过程」里看完整时间线：思考、调了哪些工具、派没派子 Agent">看执行过程 ↓</a>
    </div>
    <div class="msl-phases">${phaseHtml}${done ? '<span class="muted small">这一轮已结束，结果正在写回会话…</span>' : ''}</div>
    ${planHtml}${kidsHtml}${stepsHtml}${noPlan}
    ${t.lastEvent ? `<div class="msl-last muted small">最新事件：${esc(EV_ZH[t.lastEvent.type] || t.lastEvent.type)}${t.lastEvent.text ? '：' + esc(clip(t.lastEvent.text, 60)) : ''} · ${fmtT(t.lastEvent.ts)}</div>`
      : (done ? '' : '<div class="msl-last muted small">这一路还没吐过事件（刚下发 / 排队中）</div>')}`;
}

/* ================= 弹屏看全貌 =================
   会话那块 .msgs 只有 52vh：一轮长回答要在里面滚好几屏，结论和改动对不到一起。
   原展示形式不动，只多两个入口——折叠条上「弹屏看全貌」看整条会话，轮次行上「弹屏」看单独一轮。
   单轮那次顺带取任务档案（状态/耗时/成本/失败原因/事件数）；整条会话那次不逐轮取：
   一次会话十几轮、每轮档案都带最近 500 条事件，全取太沉，列表里已有的字段够写这一份概览。 */
const rmCtx = { key: '', src: false, md: '', intro: '', secs: [], open: new Set() };

/** 一轮 → 一段 Markdown：轮次标题 + 任务档案要点 + 逐条问答原文（原文本身就是 Markdown，直接嵌）。 */
function roundMd(d, r, i, t) {
  const L = [`### 第 ${i} 轮 · ${r.taskId || '（无任务号）'} · ${t ? (ST_ZH[t.state] || t.state) : '状态未取到'}`, ''];
  const m = [`**时间**：${fmtDT(r.ts)}`];
  if (t) {
    m.push(`**执行**：${t.agentId || '—'}${t.stage ? '（' + (STAGE_ZH[t.stage] || t.stage) + '）' : ''}${t.model ? ' · 模型 ' + t.model : ''}`);
    m.push(`**工作区**：${t.workdir || '（未给目录，纯对话）'}`);
    m.push(`**权限档**：${writeState(t, t.children || []).line}${t.runDir ? ' · 独立工作树（你的目录未被写入）' : ''}${t.budgetZero ? ' · 免费模式' : ''}`);
    if (t.startedAt && t.finishedAt) m.push(`**耗时**：${fmtMs(t.finishedAt - t.startedAt)}`);
    m.push(`**成本**：${t.metrics && t.metrics.cost_usd == null ? '成本未采集（这一家没回报用量帧，或这条早于分档采集上线）' : fmtCost(t.costUsd)} · token ${tokenPhrase(t)}`);
    if (t.eventCount != null) {
      m.push(`**过程**：${t.eventCount} 条事件`
        + (t.events && t.events.length < t.eventCount ? `（档案里只带了最近 ${t.events.length} 条，整条时间线点上面的任务号）` : ''));
    }
    if (t.error) m.push(`**失败**：${t.errorTitle || '执行失败'}${t.errorAdvice ? ' —— ' + t.errorAdvice : ''}`);
  } else {
    m.push(`**任务档案**：这一轮不在最近 60 条任务里，没取到字段（点这一轮行上的「弹屏」单独取一次就有）`);
  }
  L.push(m.map(x => '- ' + x).join('\n'), '');
  for (const msg of r.items) {
    L.push(`**${msg.role === 'user' ? '我' : (d.agentId || 'Agent')} · ${fmtDT(msg.ts)}${msg.ctx === false ? ' ·（这句不喂给下一轮）' : ''}**`, '');
    L.push(String(msg.content || '').trim() || '（空）', '');
  }
  return L.join('\n');
}

/** 大屏／还原：铺满整屏，或收回那扇居中的大窗。右下角那颗按钮一直留着，随时切得回去。 */
function rmMaxSet(on) {
  const box = $('#roundModal .rmbox');
  if (on) rmMinSet(false);
  box.classList.toggle('rmmax', on);
  if (on) {
    // 全屏＝宽高完全交给 .rmmax；拽过的 left/top/宽高先清掉，否则会以旧位置铺出去、屏外露一截。
    box.classList.remove('rmfloat');
    box.style.left = ''; box.style.top = ''; box.style.width = ''; box.style.height = '';
  }
  $('#rmMax').textContent = on ? '还原' : '大屏';
  $('#rmMax').title = on ? '收回成居中的那一扇大窗，框外又能操作主页面了（内容不用重新取）' : '铺满整屏看这一份全貌（铺满后主页面会被挡住，再点一下还原）';
}

/** 收起＝只留一条标题栏（正文不丢、不重新取）；大屏与收起互斥，展开回小窗再拽。 */
function rmMinSet(on) {
  const box = $('#roundModal .rmbox');
  if (on) rmMaxSet(false);
  box.classList.toggle('rmmin', on);
  $('#rmMin').textContent = on ? '展开' : '收起';
  $('#rmMin').title = on ? '把弹层展开回刚才的内容（不重新取）'
    : '只留一条标题栏，先腾出屏幕；内容不重新取';
}

async function openRoundModal(key) {
  rmCtx.key = key || '';
  $('#rmBody').innerHTML = '<div class="muted">正在整理这一轮的全貌…</div>';
  $('#rmCopySt').hidden = true;
  // 每次打开都回默认档：居中的一扇大窗、没收起、没被上一次拽到屏角（拖动只活在这一次打开里）。
  // 默认不再铺满整屏（用户点单「弹屏也要能操作后面的主页内容」）：这一层是非模态的（.float，遮罩不接事件），
  // 框外的点击全部落到主页面上；框挡住要操作的地方就拽标题挪开，要全屏再点「大屏」。
  const box = $('#roundModal .rmbox');
  box.classList.remove('rmfloat', 'rmmin', 'rmmax');
  box.style.left = ''; box.style.top = ''; box.style.width = ''; box.style.height = '';
  $('#rmMax').textContent = '大屏';
  $('#rmMax').title = '铺满整屏看这一份全貌（铺满后主页面会被挡住，再点一下还原）';
  $('#rmMin').textContent = '收起';
  $('#rmMin').title = '只留一条标题栏，先腾出屏幕；内容不重新取';
  showModal($('#roundModal'));
  await paintRoundModal();
}

/** 按 rmCtx.key 重画弹层内容：换轮次、切渲染/原文都走这里，不重新取会话数据。 */
async function paintRoundModal() {
  const d = sessDetail;
  if (!d) { hideModal($('#roundModal')); return; }
  const view = visibleRounds(d);
  if (view.active && (view.loading || view.error)) {
    rmCtx.secs = []; rmCtx.intro = ''; rmCtx.md = ''; rmCtx.open = new Set();
    $('#rmSub').textContent = view.error ? '会话指令搜索失败' : '正在搜索全部历史…';
    $('#rmBody').innerHTML = view.error
      ? '<div class="err">搜索失败：' + esc(view.error) + '。请关闭弹屏后修改关键字重试。</div>'
      : '<div class="muted">正在全部历史中搜索我输入的指令，完成后这里会自动刷新…</div>';
    return;
  }
  const rounds = view.rounds;
  const keys = rounds.map((r, i) => d.id + '#' + r.key);
  const sel = $('#rmRound');
  const totalLabel = view.active ? `命中 ${view.matches} / 共 ${view.totalRounds} 轮` : `${rounds.length} 轮`;
  sel.innerHTML = `<option value="">整条会话（${totalLabel}）</option>`
    + rounds.map((r, i) => `<option value="${escA(keys[i])}">第 ${r.roundNo || i + 1} 轮 · ${esc(clip(r.question || '（空）', 28))}</option>`).join('');
  sel.value = rmCtx.key;
  const idx = keys.indexOf(rmCtx.key);
  rmCtx.secs = [];
  rmCtx.intro = '';
  // 展开口径跟会话区那条折叠条一致：整条会话默认只摊开最新一轮，单轮模式当然就摊开那一轮。
  rmCtx.open = new Set();
  const md = [];
  if (idx >= 0) {
    const r = rounds[idx];
    let t = allTasks.find(x => x.id === r.taskId) || null;
    if (r.taskId) { try { const x = await jget('/api/tasks/' + encodeURIComponent(r.taskId)); if (x && x.id) t = x; } catch { /* 取不到就退回列表字段 */ } }
    rmCtx.secs.push(rmSec(d, r, r.roundNo || idx + 1, keys[idx], t));
    rmCtx.open.add(keys[idx]);
    md.push(rmCtx.secs[0].md);
    $('#rmSub').textContent = `会话 ${d.id} · 第 ${r.roundNo || idx + 1} 轮${r.taskId ? ' · 任务 ' + r.taskId : ''} · 共 ${r.items.length} 条`;
  } else {
    rmCtx.intro = `## 会话「${d.title || d.id}」全貌 · ${totalLabel}\n`
      + `- **工作区**：${d.workspace || '—'}\n`
      + `- **执行**：${d.agentId || '—'}${d.model ? ' · 模型 ' + d.model : ''} · 会话号 ${d.id}\n`
      + `- **档案字段**：整条会话模式只用了最近 60 条任务里已有的字段；某一轮的耗时明细、事件数与失败分类，点那一轮的「弹屏」再取。`;
    if (view.active) rmCtx.intro += `\n- **搜索口径**：只匹配我输入的指令，忽略英文大小写；空格分开的多个关键字要全部命中；共命中 ${view.matches} 轮`
      + (view.truncated ? '，这里只列前 100 个命中轮次。' : '。');
    rounds.forEach((r, i) => {
      // 一轮的档案字段先查会话级那份（整条会话都在里面），查不到再退回全局最近 60 行：
      // 老会话的每一轮以前只能写成「不在最近 60 条任务里，没取到字段」。
      const pool = sessTaskCache.key === d.id ? sessTaskCache.rows : allTasks;
      const t = r.taskId ? pool.find(x => x.id === r.taskId) || null : null;
      rmCtx.secs.push(rmSec(d, r, r.roundNo || i + 1, keys[i], t));
      md.push(rmCtx.secs[i].md);
    });
    if (keys.length) rmCtx.open.add(keys[keys.length - 1]);
    $('#rmSub').textContent = `会话 ${d.id} · 整条 ${totalLabel} · ${rounds.reduce((n, r) => n + r.items.length, 0)} 条问答`;
  }
  rmCtx.md = (rmCtx.intro ? rmCtx.intro + '\n\n---\n\n' : '') + md.join('\n\n---\n\n');
  paintRmView();
}

/** 弹层里一轮的骨架数据：折叠标题行要用的字段 + 那一轮的 Markdown 正文。 */
function rmSec(d, r, i, key, t) {
  return { key, i: i - 1, taskId: r.taskId, state: t ? t.state : '', ts: r.ts, n: r.items.length,
    q: clip(r.question || '（空）', 46), md: roundMd(d, r, i, t) };
}

function paintRmView() {
  const sec = (s) => {
    const open = rmCtx.open.has(s.key);
    // 段里不再重复那一行「### 第 N 轮…」：折叠头已经写着了。复制用的 rmCtx.md 仍保留这一行，粘出去才自洽。
    const body = s.md.replace(/^### 第 \d+ 轮[^\n]*\n+/, '');
    return `<div class="rmsec${open ? ' open' : ''}">
      <div class="rmh" data-rmsec="${escA(s.key)}" title="点一下${open ? '收起这一轮（标题行还留着）' : '展开看这一轮的完整问答'}">
        <span class="foldic">${open ? '▾' : '▸'}</span>
        <b>第 ${s.i + 1} 轮</b>
        ${s.taskId ? `<a class="tlink" href="#/task/${esc(s.taskId)}" onclick="event.stopPropagation()" title="这一轮的任务页：完整时间线、改动文件与运行档案">${esc(s.taskId)}</a>` : ''}
        <span class="st ${s.state || ''}">${s.state ? (ST_ZH[s.state] || s.state) : '状态未取到'}</span>
        <span class="muted small">${fmtDT(s.ts)} · ${s.n} 条</span>
        <span class="rmprev">${esc(s.q)}</span>
      </div>
      <div class="rmb${open ? '' : ' off'}">
        <div class="md rmdoc${rmCtx.src ? ' off' : ''}">${mdToHtml(body)}</div>
        <pre class="rmsrc${rmCtx.src ? '' : ' off'}">${esc(body)}</pre>
      </div></div>`;
  };
  const intro = rmCtx.intro
    ? `<div class="md rmdoc${rmCtx.src ? ' off' : ''}">${mdToHtml(rmCtx.intro)}</div>`
      + `<pre class="rmsrc${rmCtx.src ? '' : ' off'}">${esc(rmCtx.intro)}</pre>` : '';
  $('#rmBody').innerHTML = intro + rmCtx.secs.map(sec).join('');
  $$('#rmBody [data-rmsec]').forEach(el => el.onclick = () => {
    const k = el.dataset.rmsec;
    if (rmCtx.open.has(k)) rmCtx.open.delete(k); else rmCtx.open.add(k);
    paintRmView();
  });
  $('#rmSrc').textContent = rmCtx.src ? '查看渲染' : '查看原文';
  rmFoldHint();
}

/** 恒显这一层摊开了几轮：不说清楚的话，「整条会话」看着像只有一轮有内容。 */
function rmFoldHint() {
  const base = $('#rmSub').textContent.split(' · 展开')[0];
  $('#rmSub').textContent = rmCtx.secs.length > 1
    ? `${base} · 展开 ${rmCtx.open.size}/${rmCtx.secs.length} 轮（点每轮那一行收/展）`
    : base;
}

async function rmCopy() {
  const st = $('#rmCopySt');
  let ok = false;
  try { await navigator.clipboard.writeText(rmCtx.md); ok = true; }
  catch {
    try {
      const ta = document.createElement('textarea');
      ta.value = rmCtx.md; ta.style.cssText = 'position:fixed;top:0;left:0;opacity:0';
      document.body.appendChild(ta); ta.select();
      ok = document.execCommand('copy'); ta.remove();
    } catch { ok = false; }
  }
  st.hidden = false;
  st.className = 'pill ' + (ok ? 'write' : 'err');
  st.textContent = ok ? `已复制 ${rmCtx.md.length} 字` : '复制没成（浏览器拦了剪贴板）：点「查看原文」手动全选';
}

function renderMemory(d) {
  const box = $('#memPanel');
  if (memEditing) {
    box.innerHTML = `<textarea rows="10" id="memEditBox"
        title="这段就是「会话摘要」层：平台压缩的要点，你改过的内容平台不会再覆盖（除非它压出新的）。留空＝清空这段记忆"> ${esc(d.memory || '')}</textarea>
      <div class="row" style="margin-top:8px">
        <button class="primary mini" id="memSaveBtn" title="保存，只改这条会话的摘要层；工作区记忆与对话原文都不受影响">保存</button>
        <button class="ghost mini" id="memCancelBtn">取消</button></div>
      <div class="hint">注意：这里改的是「会话摘要」。工作区长期记忆在「工作区」视图那张卡片里改，两者分开存。</div>`;
    $('#memCancelBtn').onclick = () => { memEditing = false; renderMemory(sessDetail); };
    $('#memSaveBtn').onclick = async () => {
      const v = $('#memEditBox').value;
      const r = await jput('/api/sessions/' + encodeURIComponent(selSession) + '/memory', { memory: v });
      memEditing = false;
      if (r.error) { $('#sessErr').textContent = '保存失败：' + r.error + '\n' + (r.errorAdvice || ''); $('#sessErr').hidden = false; }
      await openSession(selSession);
    };
    return;
  }
  const layers = d.memoryLayers || [];
  const total = layers.reduce((s, l) => s + (l.chars || 0), 0);
  // 每一行恒显：层名 + 状态色 + 这次带多少字。空的那层把"为什么没值"直接写出来；
  // 有内容的才把长说明和预览收进下拉——面板以前整列展开得能滚两屏。
  box.innerHTML = layers.map(l => {
    const on = (l.chars || 0) > 0;
    const cut = l.state === 'truncated';
    const st = cut ? 'warn' : on ? 'ok' : 'off';
    const stTxt = cut ? '已截断' : on ? '会带上' : l.state === 'pending' ? '待输入' : '这次不带';
    return `
    <div class="meml ${st}">
      <div class="h"><b>${esc(l.name)}</b><span class="sttxt ${st}">${stTxt}</span>
        <span class="muted small" title="这一层实际发给模型的整段字数（全局规范那一行含平台加的标题行与截断说明行，正文预算另算——展开下面的说明能看到三个数）">发出 ${l.chars} 字</span></div>
      ${cut ? `<div class="hint">「已截断」＝正文比预算长，模型只收到前面那一段（不是坏了）。三个数都在下面这条说明里：正文预算／库里原文／这次带的正文。</div>` : ''}
      ${on ? `<details class="memd"><summary>看说明与前 ${Math.min(400, l.chars)} 字</summary>
            <div class="hint">${esc(l.note)}</div>
            <div class="prev">${esc(l.preview)}${l.chars > (l.preview || '').length ? '…[仅显示前 400 字]' : ''}</div>
          </details>`
        : `<div class="hint">${esc(l.note)}</div>`}
    </div>`;
  }).join('')
    + `<div class="hint">这几层合计约 <b>${total}</b> 字，就是下次提问实际带上的上下文。
      摘要是攒够几轮后由免费网关压一次的；压失败就照旧只用原文，不会让会话失忆。</div>
    <div class="row" style="margin-top:6px"><button class="ghost mini" id="memToggleAll"
      title="整站「渲染 / 原文」偏好：默认渲染 Markdown，选原文后新展开的内容都按原文显示">${mdOn ? '内容默认显示原文' : '内容默认显示渲染'}</button></div>`;
  const ta = $('#memToggleAll');
  if (ta) ta.onclick = () => {
    mdOn = !mdOn;
    localStorage.setItem('agenthub.md', mdOn ? 'on' : 'off');
    openSession(selSession);
  };
}

/** 会话顶栏那一行的「所属工作区」。落点（文件树／搜索／＋新会话）与「输入框这句发给哪条会话」
 *  是两件事：一致时只念一行不啰嗦，一旦分叉必须把两边都写出来——以前靠「点工作区就关掉会话」
 *  来防误读，代价是记忆抽屉被擦空（用户报的「记忆区内容没了」）。改成恒显，就不必关会话了。 */
function paintSessMeta(d) {
  const base = `所属工作区：<b>${esc(d.workspace || '（不绑定目录 · 纯对话）')}</b>
    · 对话 ${d.msgCount} 条 · 会话摘要 ${(d.memory || '').length} 字（水位 ${d.sumUpto}）
    · 执行方式：${sessModeLine(d)}
    · 建于 ${fmtDT(d.createdAt)} · 最近 ${fmtDT(d.updatedAt)}`;
  const diverge = !samePath(selWs || '', d.workspace || '');
  // 档案那一长串进「会话 · 标题」的悬停；落点分叉是「此刻这句会发到哪」的状态，必须留在屏上。
  proseSplit($('#sessMeta'), base, diverge
    ? `<div class="muted small">⚠ 两边已经不是一个目录：下面输入框这一句仍发给<b>本条会话</b>`
      + `（它属于 ${esc(d.workspace || '（不绑定目录）')}）；而文件树与搜索的落点换到了 <b>${esc(selWs || '（还没选中）')}</b>。`
      + `要在这个落点目录里问，点上面「+ 新会话」开一条，或在左边点它名下的一条会话接着问。</div>`
    : '');
}

/** 会话顶栏的「执行方式」恒显：不用数勾，这一行就说清下一问会单发、赛马还是串联。 */
function sessModeLine(s) {
  const nm = id => { const a = agents.find(x => x.id === id); return a ? a.name : String(id || '—'); };
  const n = (s.fanoutAgents || []).length;
  if (s.chain || s.plan) {
    const r = s.reviewAgent || cfg.chainReviewer || 'gateway';
    const pl = s.planner && s.planner !== 'auto' ? s.planner : '';
    const kind = s.plan && s.chain ? '方案→开发→审查' : (s.plan ? '方案→开发' : '开发→审查');
    return `<span class="sttxt ok">串联 · ${kind}</span>（每一问都跑${s.plan && s.chain ? '三' : '两'}段`
      + (s.plan ? `；方案段＝${pl ? esc(nm(pl)) : '自动挑设计分最高的那家'}` : '')
      + (s.chain ? `；审查段＝${esc(nm(r))}${s.reviewAgent ? '，这条会话点名' : '，按配置默认'}` : '')
      + '，方案段与审查段固定只读）';
  }
  if (s.fanout) return n >= 2
    ? `<span class="sttxt ok">赛马 · ${n} 家并行</span>（${esc((s.fanoutAgents || []).map(nm).join(' vs '))} · 跑完由免费网关出一份汇总写回会话）`
    : `<span class="sttxt err">赛马 · 只勾了 ${n} 家</span>（不足两家这一问会被拦：去上面再勾一家，或取消赛马）`;
  return '<span class="sttxt">单家执行</span>（上面勾赛马或串联就换成对应的跑法）';
}
function sessFail(msg) {
  const e = $('#sessErr');
  if (!e) return;
  e.textContent = msg; e.hidden = false;
}

/** 左树那份名单是拉回来时的快照。改会话（改名、换通道、换模型、勾可写）之后要把改回来的那份
 *  同步进去，否则左边那一行还写着改之前的名字与通道——右边标题已经变了、左边还是旧的，
 *  用户看着像「没生效」，要刷新页面才变。 */
function sessTreeSync(s) {
  if (!s || !s.id) return;
  for (const g of sessTree) {
    const list = g.sessions || [];
    const i = list.findIndex(x => x.id === s.id);
    if (i >= 0) { list[i] = Object.assign({}, list[i], s); return; }
  }
}

async function patchSession(body, id) {
  const sid = id || selSession;
  if (!sid) return;
  const r = await jpatch('/api/sessions/' + encodeURIComponent(sid), body);
  const isCur = sid === selSession;
  if (r.error) {
    if (isCur) sessFail('改会话失败：' + r.error);
    else ahAlert('改会话失败：' + r.error);
    return;
  }
  sessTreeSync(r);            // 左树那一份同步改掉：左边那一行立刻跟着变
  if (isCur) {
    const e0 = $('#sessErr'); if (e0) e0.hidden = true;   // 改成功了就别把上一次的拦话留在那儿
    sessDetail = Object.assign({}, sessDetail, r);
    setSessTitle(sid, r.title);
    paintSessMeta(sessDetail);   // 与打开会话时同一条渲染：改完名字/换完工作区，档案与落点分叉那句话一起跟着走
  }
  renderSessTree();
}

$('#sAgent').onchange = async () => {
  await patchSession({ agent: $('#sAgent').value || null });
  syncSAgentOff();
  fillModelSelect('#sModel', $('#sAgent').value || '', '', '#sModelHint', true);
  fillModeSelect($('#sAgent').value || '', '');
  $('#sModel').value = '';
  await patchSession({ model: null, mode: null });
  renderChain(PACK_SESS);   // 「审查段与开发段是同一家」这行跟着换的执行者说
  if ($('#sPlanDev')) $('#sPlanDev').value = $('#sAgent').value || '';
};
$('#sModel').onchange = () => {
  patchSession({ model: $('#sModel').value || null });
  if ($('#sPlanDevModel')) $('#sPlanDevModel').value = $('#sModel').value || '';
};
/* 会话模式（第七十九批）：只有 ACP 通道自报了 configOptions[id=mode]（如华为 DevEco 的 build/plan/goal）
   才摆这个下拉；名单读自 /api/agents/{id}/models 的 modes 字段（探测成功那轮落盘的 modes.json）。
   没报的通道整只藏——宁可不给选，也不摆一个永远空的下拉，更绝不现编模式名。 */
async function fillModeSelect(agentId, keep) {
  const sel = $('#sMode');
  if (!sel) return;
  sel.innerHTML = '';
  if (!agentId) { sel.hidden = true; sel.disabled = true; return; }
  let modes = [];
  try {
    const c = await jget('/api/agents/' + encodeURIComponent(agentId) + '/models');
    if (c && Array.isArray(c.modes)) modes = c.modes;
  } catch (e) { /* 读不到当没报 */ }
  if (!modes.length) { sel.hidden = true; sel.disabled = true; return; }
  const o0 = document.createElement('option');
  o0.value = ''; o0.textContent = '模式: (通道默认)';
  sel.appendChild(o0);
  for (const mo of modes) {
    const o = document.createElement('option');
    o.value = mo.value;
    o.textContent = '模式: ' + (mo.name || mo.value);
    if (mo.desc) o.title = mo.desc;
    sel.appendChild(o);
  }
  sel.value = modes.some(m => m.value === keep) ? keep : '';
  sel.hidden = false; sel.disabled = false;
}
$('#sMode').onchange = () => patchSession({ mode: $('#sMode').value || null });
$('#sBudget').onchange = () => {
  patchSession({ budgetZero: $('#sBudget').checked });
  renderFanoutStat(PACK_SESS);   // 免费通道会滤掉非 free 档：勾了几家 ≠ 真跑几家，这行要立刻改口
};
$('#sWrite').onchange = () => {
  if ($('#sWrite').checked && !(sessDetail && sessDetail.workspace)) {
    sessFail('这条会话没有绑定工作区（纯对话），没有目录可改文件。'
      + '要它真改代码：在「工作区」视图点「去会话」，或左边选中一个工作区后开一条新会话。');
    $('#sWrite').checked = false;
    return;
  }
  patchSession({ allowWrite: $('#sWrite').checked });
  renderFanoutStat(PACK_SESS);   // 「赛马 + 允许改文件会不会被硬拦」那行只在两个都勾时才出现
  renderChain(PACK_SESS);
};
/* 会话页赛马/串联的配置弹层（第六十四批补③，用户点单）：勾选后的配置内容（选家名单/审查者点名）
   不再摊在会话顶栏里把中间挤成一条缝，改成进弹层。DOM 还是原来那两个 box——renderFanout/
   renderChain 引用的 id 一个没动，打开时把 box 搬进弹层、关闭（按钮或 Esc）时搬回 sessBar 原处；
   搬回后那两个 box 被样式压住不显示，只有弹层里可见。Esc 走全局 closeTopModal → hideModal →
   hidden 属性变化，MutationObserver 在这里把 box 归位，不会丢。 */
let sCfgHome = null;
const sCfgObs = new MutationObserver(() => {
  const m = $('#sCfgModal');
  if (m && m.hidden && sCfgHome) {
    $('#sCfgBody').innerHTML = '';
    sCfgHome.box.hidden = true;
    sCfgHome.parent.appendChild(sCfgHome.box);
    sCfgHome = null;
  }
});
function sCfgOpen(boxSel, title) {
  const box = $(boxSel);
  if (!box) return;
  sCfgHome = { box, parent: box.parentElement };
  $('#sCfgTitle').textContent = title;
  $('#sCfgBody').innerHTML = '';
  $('#sCfgBody').appendChild(box);
  box.hidden = false;
  showModal($('#sCfgModal'));
  sCfgObs.observe($('#sCfgModal'), { attributes: true, attributeFilter: ['hidden'] });
}
$('#sCfgOk').onclick = () => hideModal($('#sCfgModal'));
$('#sCfgClose').onclick = () => hideModal($('#sCfgModal'));

/* 会话顶栏的赛马 / 串联：档记在会话上（sessions 表），改一次后续每一问都按它走，不用每问重勾。
   互斥、至少两家、隔离体检三条口径全部复用首页那一份函数，不另写一套。
   勾上后配置内容进弹层（sCfgOpen）——第六十四批补③前是摊开 #sFanoutBox/#sChainBox，把会话页
   中间挤成一条缝（用户点单）。取消勾选仍直接生效；弹层只是查看与调整，关掉不影响已生效的档。 */
$('#sFanout').onchange = () => {
  const on = $('#sFanout').checked;
  if (on) {
    orchestExclusive(PACK_SESS, 'fan');
    if (!PACK_SESS.sel || !PACK_SESS.sel.size) PACK_SESS.sel = new Set(defaultFan());
    if (PACK_SESS.sel.size < 2) {
      sessFail('赛马至少要点两家：能参赛的通道只有 ' + eligibleAgents().length + ' 家（'
        + (eligibleAgents().map(a => a.name).join('、') || '一家都没有') + '）。'
        + '去「集成中心」多接一家，或取消赛马只发一家。');
      $('#sFanout').checked = false;
      renderFanout(PACK_SESS); renderChain(PACK_SESS);
      return;
    }
    patchSession({ fanout: true, fanoutAgents: [...PACK_SESS.sel] });
    sCfgOpen('#sFanoutBox', '多 Agent 赛马对比 · 参赛通道（改动即时生效，记在这条会话上）');
  } else {
    patchSession({ fanout: false, fanoutAgents: [] });
  }
  renderFanout(PACK_SESS); renderChain(PACK_SESS);
};
$('#sChain').onchange = () => {
  orchestExclusive(PACK_SESS, 'chain');
  patchSession({ chain: $('#sChain').checked });
  if ($('#sChain').checked) sCfgOpen('#sChainBox', '开发完自动审查 · 审查段点名（留空＝用配置默认，改动即时生效）');
  renderFanout(PACK_SESS); renderChain(PACK_SESS);
};
$('#sChainRev').onchange = () => {
  renderChain(PACK_SESS);
  patchSession({ reviewer: $('#sChainRev').value || null });
};
$('#sPlan').onchange = () => {
  orchestExclusive(PACK_SESS, 'plan');
  const on = $('#sPlan').checked;
  patchSession({ plan: on, planner: on ? ($('#sPlanPlanner').value || 'auto') : null });
  if (on) sCfgOpen('#sPlanBox', '先出方案再实现 · 方案段与实现段（改动即时生效，记在这条会话上）');
  renderChain(PACK_SESS);
};
$('#sPlanPlanner').onchange = () => {
  // 换了方案段通道：原来点名的模型是上一家的，一并清掉回到新那家的默认
  patchSession({ planner: $('#sPlanPlanner').value || 'auto', plannerModel: null }).then(() => renderPlan(PACK_SESS));
};
$('#sPlanModel').onchange = () => {
  patchSession({ plannerModel: $('#sPlanModel').value || null });
};
$('#sPlanDev').onchange = async () => {
  const v = $('#sPlanDev').value || '';
  $('#sAgent').value = v;
  await $('#sAgent').onchange();   // 与顶栏换通道同一条路：改会话、重读模型/模式名单、清掉旧的实现段模型
};
$('#sPlanDevModel').onchange = () => {
  const v = $('#sPlanDevModel').value || '';
  $('#sModel').value = v;
  patchSession({ model: v || null });
};
$('#sFanDef').onclick = () => {
  PACK_SESS.sel = new Set(defaultFan());
  renderFanout(PACK_SESS);
  fanPersist(PACK_SESS);
};
/* 会话改名（第六十一批补，用户点单）：原来是原生 prompt()——桌面版 webview 不支持，改成平台 modal 弹层。
   Enter＝提交；Esc 交给全局的 closeTopModal（modalStack 顶层就是这一层）。 */
let sessRenId = '';
function renameSessionOpen(id, title) {
  if (!id) return;
  sessRenId = id;
  $('#srIn').value = title || '';
  $('#srMsg').textContent = '';
  showModal($('#sessRenModal'));
  setTimeout(() => { const el = $('#srIn'); el.focus(); el.select(); }, 60);
}
async function sessRenGo() {
  const t = $('#srIn').value.trim();
  if (!t) { $('#srMsg').textContent = '名字不能为空'; return; }
  const id = sessRenId || selSession;
  if (!id) { hideModal($('#sessRenModal')); return; }
  await patchSession({ title: t }, id);
  hideModal($('#sessRenModal'));
}
$('#srOk').onclick = sessRenGo;
$('#srClose').onclick = () => hideModal($('#sessRenModal'));
$('#srIn').addEventListener('keydown', (e) => {
  if (e.key === 'Enter') { e.preventDefault(); sessRenGo(); }
});
$('#sessNew').onclick = () => newSessionIn(selWs || '');

/* 通用输入弹层（第六十四批，用户点单）：全站残留的原生 prompt() 全部改走这里——
   桌面版 webview 弹不出原生框（会话改名第六十一批踩过），右键菜单里的树重命名、另存为、
   全局记忆导入、剪贴板兜底这些一律换。返回 Promise：确定→框里的值（允许空串）；取消/Esc→null。
   值长或带换行时自动换成多行框（整段选中复制用）；Esc 走全局 closeTopModal → hideModal →
   hidden 属性变化，MutationObserver 在这里把 promise 以 null 收尾，不会吊着等。 */
function ahPrompt(msg, val) {
  return new Promise((resolve) => {
    const m = $('#ahPromptModal');
    $('#ahPromptMsg').textContent = msg || '';
    const v = val == null ? '' : String(val);
    const long = v.length > 72 || v.includes('\n');
    const inp = $('#ahPromptIn'), ta = $('#ahPromptTa');
    inp.hidden = long; ta.hidden = !long;
    (long ? ta : inp).value = v;
    let settled = false;
    const obs = new MutationObserver(() => { if (m.hidden) { obs.disconnect(); if (!settled) { settled = true; resolve(null); } } });
    obs.observe(m, { attributes: true, attributeFilter: ['hidden'] });
    showModal(m);
    setTimeout(() => { const el = long ? ta : inp; el.focus(); el.select(); }, 60);
    const done = (ok) => { if (settled) return; settled = true; obs.disconnect(); hideModal(m); resolve(ok ? (long ? ta : inp).value : null); };
    $('#ahPromptOk').onclick = () => done(true);
    $('#ahPromptCancel').onclick = () => done(false);
    $('#ahPromptIn').onkeydown = (e) => { if (e.key === 'Enter') { e.preventDefault(); done(true); } };
    $('#ahPromptTa').onkeydown = (e) => { if (e.key === 'Enter' && e.ctrlKey) { e.preventDefault(); done(true); } };
  });
}

/** 统一的「只知悉」提示（第八十六批补③，用户点单）：全站残留的原生 alert() 一律改走这里——
 *  和 ahConfirm 同一个弹层、同一套样式，只是不摆取消钮、确定钮不走红。await 可等、不等也行。 */
function ahAlert(msg, opts) {
  opts = Object.assign({ title: '提示', ok: '知道了', danger: false }, opts || {});
  opts.noCancel = true;
  return ahConfirm(msg, opts);
}

function ahConfirm(msg, opts) {
  opts = opts || {};
  return new Promise((resolve) => {
    const m = $('#ahConfirmModal');
    if (!m) { resolve(window.confirm(msg)); return; }
    $('#ahConfirmTitle').textContent = opts.title || '确认操作';
    $('#ahConfirmMsg').textContent = msg || '';
    const okBtn = $('#ahConfirmOk'), cancelBtn = $('#ahConfirmCancel');
    okBtn.textContent = opts.ok || opts.okText || '确定';
    cancelBtn.textContent = opts.cancel || opts.cancelText || '取消';
    cancelBtn.hidden = !!opts.noCancel;       // ahAlert：只知悉，不摆取消（X 与 Esc 照旧能关）
    const danger = opts.danger !== false;
    okBtn.style.background = danger ? 'var(--err)' : '';
    okBtn.style.borderColor = danger ? 'var(--err)' : '';
    okBtn.style.color = danger ? '#fff' : '';
    let settled = false;
    const obs = new MutationObserver(() => {
      if (m.hidden) { obs.disconnect(); if (!settled) { settled = true; resolve(false); } }
    });
    obs.observe(m, { attributes: true, attributeFilter: ['hidden'] });
    showModal(m);
    setTimeout(() => okBtn.focus(), 60);
    const done = (ok) => { if (settled) return; settled = true; obs.disconnect(); hideModal(m); resolve(ok); };
    okBtn.onclick = () => done(true);
    cancelBtn.onclick = () => done(false);
    m.onkeydown = (e) => {
      if (e.key === 'Escape') { e.preventDefault(); e.stopPropagation(); done(false); }
    };
    m.onclick = (e) => { if (e.target === m) done(false); };
  });
}

/* ================= 指令模板库（第六十五批，借鉴清单） =================
   常跑的同类任务（补注释、评审、改配置…）把指令存成模板：工作台下发框上方一排 chips，
   点一下填入；「存为模板」收输入框当前内容（名字用弹层问）；「管理」弹层逐条看/删。
   存 localStorage（ah.promptTpls），不进数据库、不上传——本机单用户的工具就这么放。 */
const TPL_KEY = 'ah.promptTpls';
/* 模板挂在两个输入框上（第六十五批补④，用户实报「基本不从工作台发指令」）：
   工作台 #prompt 与会话页 #sPrompt 各有一排 chips，同一份数据（ah.promptTpls）。
   每排三个动作：「模板名」点一下填进这一排对应的输入框；「＋存」收这一框当前内容；
   「管理」弹层逐条看/删，「填入」填的是打开管理时所在的那一框（tplManage(h) 记着来源）。 */
const TPL_HOSTS = [
  { row: '#promptTpls', input: '#prompt', name: '工作台输入框' },
  { row: '#sPromptTpls', input: '#sPrompt', name: '会话输入框' },
];
function tplLoad() { try { return JSON.parse(localStorage.getItem(TPL_KEY) || '[]'); } catch (e) { return []; } }
function tplSave(list) { try { localStorage.setItem(TPL_KEY, JSON.stringify(list)); } catch (e) { /* 存不进就本次有效 */ } tplPaint(); }
function tplPaint() {
  const list = tplLoad();
  for (const h of TPL_HOSTS) {
    const row = $(h.row);
    if (!row) continue;
    row.innerHTML = '<span class="muted small">模板：</span>'
      + (list.length
        ? list.slice(0, 4).map((t, i) => `<button class="ghost mini tplchip" data-i="${i}"
            title="${escA((t.text || '').slice(0, 300))}">${esc(clip(t.name, 14))}</button>`).join('')
        : '<span class="muted small">还没有模板：</span>')
      + `<button class="ghost mini tplchip" data-add title="把${h.name}里这条指令存成模板：下次点一下模板名就填进来，不用重新打">＋存</button>`
      + '<button class="ghost mini tplchip" data-mgr title="打开模板管理：全部模板逐条看，「填入」填进这一框，可删">管理</button>'
      + `<button class="ghost mini tplchip" data-auto title="指令分析：从你下发过的全部指令里自动总结高频句式（可一键存成模板），并生成写作习惯画像 md">✨ 总结</button>`;
    $$(h.row + ' .tplchip[data-i]').forEach(b => b.onclick = () => {
      const t = tplLoad()[Number(b.dataset.i)];
      if (t) { $(h.input).value = t.text; $(h.input).focus(); }
    });
    row.querySelector('[data-add]').onclick = () => tplAddFrom(h);
    row.querySelector('[data-mgr]').onclick = () => tplManage(h);
    row.querySelector('[data-auto]').onclick = () => tplAutoOpen(h);
  }
}
async function tplAddFrom(h) {
  const box = $(h.input);
  const v = box ? box.value.trim() : '';
  if (!v) { ahSay(h.name + '是空的：先写下要存的指令，再点「＋存」。'); return; }
  const name = await ahPrompt('这条模板叫什么名字（界面上好认就行）：', v.split(/\r?\n/)[0].slice(0, 20));
  if (name == null) return;
  const list = tplLoad();
  list.unshift({ name: name.trim() || ('模板 ' + (list.length + 1)), text: v });
  tplSave(list);
  ahSay('已存为模板「' + clip(list[0].name, 20) + '」（共 ' + list.length + ' 条）。两个输入框上方都能点它填入。');
}
function tplManage(h) {
  const list = tplLoad();
  const body = $('#tplBody');
  body.innerHTML = list.length ? list.map((t, i) => `
    <div class="tplitem">
      <div class="n"><b>${esc(t.name)}</b>
        <button class="ghost mini tpluse" data-i="${i}">填入${esc(h.name)}</button>
        <button class="ghost mini tpldel" data-i="${i}" title="从模板库里删掉这一条（不碰输入框）">删</button></div>
      <pre class="tpltext">${esc(t.text)}</pre>
    </div>`).join('') : '<div class="muted">还没有模板。在输入框写好指令，点「＋存」。</div>';
  showModal($('#tplModal'));
  $$('#tplBody .tpluse').forEach(b => b.onclick = () => {
    const t = tplLoad()[Number(b.dataset.i)];
    if (t) { $(h.input).value = t.text; hideModal($('#tplModal')); $(h.input).focus(); }
  });
  $$('#tplBody .tpldel').forEach(b => b.onclick = () => {
    const l = tplLoad(); l.splice(Number(b.dataset.i), 1); tplSave(l); tplManage(h);
  });
}
$('#tplClose').onclick = () => hideModal($('#tplModal'));
tplPaint();

/* 指令分析（第六十五批补②）：从平台记录的指令原文自动总结——
   ①模板化归一聚类出的「高频句式候选」，每条可编辑后一键存进模板库；
   ②写作习惯画像 md（词频/句式/约束词/通道与工作区），可落盘到 runtime/data/analysis/。
   全部只读分析；两个模板排的「✨ 总结」都进这一层。 */
let tplAutoSeq = 0;   // 分析回包序号（审查修复）：关掉再开/快速两次触发时，晚到的旧回包不再覆盖
function tplAutoOpen(h) {
  const my = ++tplAutoSeq;
  $('#tplAutoStat').textContent = '读取中…';
  $('#tplAutoClusters').innerHTML = '<div class="muted">分析中…</div>';
  $('#tplAutoMdPre').hidden = true; $('#tplAutoSave').hidden = true; $('#tplAutoCopy').hidden = true;
  $('#tplAutoMdStat').textContent = '';
  showModal($('#tplAutoModal'));
  jget('/api/prompts/analyze').then(r => {
    if (my !== tplAutoSeq) return;   // 晚到的旧回包作废
    const cl = r.clusters || [];
    $('#tplAutoStat').textContent = `样本：最近 ${r.sample} 条指令`;
    $('#tplAutoClusters').innerHTML = cl.length ? cl.map((c, i) => `
      <div class="tplitem">
        <div class="n"><b>×${c.count}</b>
          <input class="mini" data-norm="${i}" value="${escA(c.norm)}"
            title="模板文本（可改）：N＝数字占位、P＝路径占位、X＝引号内容占位">
          <button class="ghost mini" data-save="${i}" title="把上面文本框里的内容存进模板库（两个输入框的模板排都会出现）">存为模板</button></div>
        <div class="muted small">代表原话：${c.examples.map(x => `<code>${esc(clip(x, 60))}</code>`).join('　·　')}</div>
      </div>`).join('') : '<div class="muted">最近这些指令里没有重复 ≥2 次的句式——用一段时间再来看，或者手动「＋存」。</div>';
    $$('#tplAutoClusters [data-save]').forEach(b => b.onclick = () => {
      const i = Number(b.dataset.save);
      const inp = document.querySelector(`#tplAutoClusters [data-norm="${i}"]`);
      const text = inp.value.trim();
      if (!text) { inp.focus(); return; }
      const list = tplLoad();
      const norm = cl[i].norm;
      if (list.some(x => x.text === text)) { b.textContent = '已在库里'; return; }
      list.unshift({ name: text.split(/\r?\n/)[0].slice(0, 20), text });
      tplSave(list);
      b.textContent = '已存 ✓';
    });
  }).catch(e => {
    $('#tplAutoStat').textContent = '';
    $('#tplAutoClusters').innerHTML = `<div class="box err">分析失败：${esc((e && e.message) || e)}</div>`;
  });
}
$('#tplAutoMd').onclick = async () => {
  const st = $('#tplAutoMdStat');
  st.textContent = '生成中…';
  try {
    const r = await jget('/api/prompts/habits');
    const pre = $('#tplAutoMdPre');
    pre.textContent = r.md || '（空）';
    pre.hidden = false;
    $('#tplAutoSave').hidden = false; $('#tplAutoCopy').hidden = false;
    st.textContent = `样本 ${r.sample} 条指令`;
    window.__tplAutoMd = r.md || '';
  } catch (e) { st.textContent = '生成失败：' + ((e && e.message) || e); }
};
$('#tplAutoSave').onclick = async () => {
  const st = $('#tplAutoMdStat');
  st.textContent = '保存中…';
  try {
    const r = await jpost('/api/prompts/habits/save', { md: window.__tplAutoMd || '' });
    st.textContent = r.ok ? '已保存：' + r.path : (r.error || '保存失败');
  } catch (e) { st.textContent = '保存失败：' + ((e && e.message) || e); }
};
$('#tplAutoCopy').onclick = async () => {
  try { await navigator.clipboard.writeText(window.__tplAutoMd || ''); $('#tplAutoCopy').textContent = '已复制'; }
  catch (e) { ahPrompt('剪贴板没能写进去，手动复制全文：', window.__tplAutoMd || ''); }
  setTimeout(() => { $('#tplAutoCopy').textContent = '复制全文'; }, 1500);
};
$('#tplAutoClose').onclick = () => hideModal($('#tplAutoModal'));

/* ================= 整轮回退（第六十五批，借鉴 Cursor/Windsurf 的 Checkpoints） =================
   把这一轮交付物 diff 反向应用（git apply --reverse），一次性撤回这一轮落在盘上的全部改动。
   与「一键采纳」同一套两步口径：先预演（一个字节都不写），预演过了才出「确认回退」；
   预演不过（这一轮之后又被改过/已提交过）整仓不动并逐条说明。svn 段与正向落地同一兼容面。 */
function showRevert(r) {
  if (r.error) {
    return `<div class="box err"><b>回退不了</b>${esc(r.error)}
      <div class="muted small">工作区一个字节都没动。常见原因：这一轮之后文件又被改过；或这一轮的改动已经提交过。</div></div>`;
  }
  const files = (r.files || []).map(f => `<code>${esc(f)}</code>`).join(' ');
  const c = r.check || {}, ap = r.apply || {};
  if (r.stage === 'precheck') {
    return `<div class="box ok"><b>回退预演通过</b>：这一轮的 ${(r.files || []).length} 个文件现在能干净退回：${files}
      <div class="muted">工作区还没被改动。点「确认回退这一轮」才真退——已纳管文件恢复到改动前，这一轮新建的未纳管文件会被删除。</div></div>`;
  }
  if (r.stage === 'reverted') {
    return `<div class="box ok"><b>已回退</b>：git apply --reverse 完成，这一轮的改动已从盘上撤回（版本库历史一个没碰）。
      <div class="muted">现在版本管理里的变更条目数：${(r.changedFiles || []).length}。</div></div>`;
  }
  return `<div class="box info"><b>${esc(r.stage || '')}</b>${c.err ? esc(c.err) : ''}${ap.err ? esc(ap.err) : ''}</div>`;
}
function wireRevert(id) {
  const btn = document.querySelector('#revertBtn'), go = document.querySelector('#revertGo');
  if (!btn) return;
  const ao = document.querySelector('#applyOut'); if (ao) ao.dataset.tid = id;   // 回执归属标记（审查修复）
  const mine = () => { const o = document.querySelector('#applyOut'); return o && o.dataset.tid === id ? o : null; };
  const out = (html) => { const o = mine(); if (o) o.innerHTML = html; };
  btn.onclick = async () => {
    if (!await ahConfirm('整轮回退：把这一轮交付物 diff 反向应用，撤回这一轮落在盘上的全部改动。\n'
      + '· git 管的文件恢复到改动前\n· 这一轮新建的未纳管文件会被删除\n'
      + '· 已提交过的 commit 不碰；这一轮之后又被改过的文件会让预演失败（整仓不动）\n\n'
      + '先跑预演（一个字节都不写），预演过了再点「确认回退」。继续？',
      { title: '整轮回退', danger: true, ok: '先跑预演' })) return;
    btn.disabled = true; btn.textContent = '预演中…';
    let r;
    try { r = await jpost('/api/tasks/' + id + '/revert', {}); }
    catch (e) { r = { error: '请求失败：' + ((e && e.message) || e) }; }
    finally { btn.disabled = false; btn.textContent = '整轮回退…'; }
    const o = mine(); if (!o) return;
    o.innerHTML = showRevert(r);
    if (go) { go.hidden = !(r && r.ok && r.stage === 'precheck'); if (go.hidden === false) go.focus(); }
  };
  go.onclick = async () => {
    go.disabled = true; go.textContent = '回退中…';
    let r;
    try { r = await jpost('/api/tasks/' + id + '/revert', { confirm: true }, riskHdr('tasks.revert')); }
    catch (e) { r = { error: '请求失败：' + ((e && e.message) || e) }; }
    finally { go.disabled = false; go.textContent = '确认回退这一轮'; }
    const o = mine(); if (!o) return;
    o.innerHTML = showRevert(r);
    go.hidden = true;
    if (r && r.ok) fsInvalidate();
    await refreshTasks();
  };
}

/* ================= 带图（第三十五批）：贴图控件 ================= */
/** cfg.vision 是 /api/overview 从 config/agenthub.yaml 原样回出的三个数（张数上限 / 单张 KB / 视觉模型特征词）。
 *  界面不许自带一份同样的数字：改了 yaml 上限而前端还按老上限拦人，就成了两套规矩。
 *  null＝还没从服务取到过（服务没连上），这时这里一概不拦，只把「没取到」显出来，由后端分类报错。 */
function visionLimits() { return cfg.vision || null; }
/** 点名的模型像不像吃得下图：命中 vision.model-hints 任一子串算像（true），明确不含算不像（false），
 *  没点名或没取到上限返回 null——「不知道」和「不像」在界面上必须是两句话。 */
function visionModelGuess(model) {
  const v = visionLimits();
  if (!v || !model) return null;
  const hints = (v.modelHints || []).map(h => String(h).toLowerCase()).filter(Boolean);
  if (!hints.length) return null;
  // composite id（第七十一批）带 @平台后缀，特征词判的是模型名本身——先剥再判（与后端 imageGate 同口径）
  const low = String(model).replace(/@[^@]*$/, '').toLowerCase();
  return hints.some(h => low.includes(h));
}
/** 各家通道吃不吃图，读的是注册表里逐家量出来的那份声明（/api/overview 的 agents 行带 imageTakes/imageInput/imageMax/imageNeedsVisionModel）。
 *  第四十四批之前这里是自己按 kind 判的——「子进程通道吃不下图」当时是事实，后来实测证明不是，
 *  于是三家 ACP 和 qoder/codex/claude 全被界面误拒过一次。判定口径只有一处（Config 解析 + TaskService.imageGate），
 *  界面原样显示，不许再算一套。
 *  回 null＝名单还没取到或这条通道不在名单里：那是「不知道」，界面上得跟「不能吃」说成两句话。 */
function imageCapOf(agentId) {
  if (!agentId) return null;
  const a = agents.find(x => x.id === agentId);
  if (!a) return null;
  // needsVision 读的是后端那一条判据摊出来的数（imageLandsOnGatewayModel），不是传输路的名字。
  return { takes: !!a.imageTakes, mode: a.imageInput || '', max: a.imageMax || 0, needsVision: !!a.imageNeedsVisionModel };
}
/** 传输路的名字给人看一眼就知道图是怎么发出去的（词表与 config/agents.yaml 的 imageInput 一一对应）。 */
const IMAGE_MODE_ZH = {
  gateway: '跟着网关请求发（图要在模型里点名视觉那款）',
  'argv-file': '作为命令行参数交给它自己（--attachment 那一类）',
  'stdin-json': '拼成标准输入里的 stream-json 消息',
  'acp-block': '按 ACP 的 image 内容块发（帧它收得到、initialize 也自报吃图；它背后当下那个模型吃不吃图由它自己定——实测同一条帧 cursor 读出了图、opencode 默认模型回「这个模型不支持图片输入」）',
};
/**
 * 在 hostSel 格子里摆一套贴图控件，与 taSel 输入框绑死（粘贴与拖拽都挂它）。
 * 工作台与会话两条下发口共用这一份代码，口径同源；两套状态互相独立，
 * 免得首页贴了图、会话里看不见却又跟着发出去。
 */
function makeAttBox(hostSel, taSel, selAgent, selModel) {
  const host = $(hostSel), ta = $(taSel);
  if (!host || !ta) return null;
  const imgs = [];                       // {name, dataUrl, bytes, url}
  host.className = 'att';
  host.innerHTML = '<div class="attbar">'
    + '<button type="button" class="ghost mini attAdd" title="选图片跟着这条指令一起发给 Agent。也可以直接 Ctrl+V 粘贴截图，或把图片文件拖进这个输入框">贴图</button>'
    + '<button type="button" class="ghost mini attClear" title="把这些图全部撤下，这条指令按纯文字发出" hidden>全部撤下</button>'
    + '<span class="attStat small"></span>'
    + '</div><div class="attChips"></div>'
    + '<input type="file" class="attPick" accept="image/*" multiple hidden>';
  const add = host.querySelector('.attAdd'), clearB = host.querySelector('.attClear');
  const stat = host.querySelector('.attStat'), chipsBox = host.querySelector('.attChips');
  const pick = host.querySelector('.attPick');
  let warnNote = '';                     // 逐张被拒时的那句话，恒显在状态行后面，点「知道了」或再加图才清

  add.onclick = () => pick.click();
  pick.onchange = () => { addFiles([...pick.files]); pick.value = ''; };   // 清空 value，同一张图第二次也还能选
  clearB.onclick = () => { imgs.splice(0).forEach(revoke); warnNote = ''; draw(); };

  function revoke(im) { if (im.url) { try { URL.revokeObjectURL(im.url); } catch (e) { /* 撤不掉只是省不回内存 */ } } }
  function note(s) { warnNote = s; draw(); }

  function addFiles(list) {
    const v = visionLimits();
    // 名额先在这里扣死，不等 FileReader 回调：回调是异步的，一次选 10 张时 imgs.length 还全是 0，
    // 到回调里再判就变成「10 张全塞进来，后端一次拒掉」。
    let left = v ? Math.max(0, v.maxImages - imgs.length) : list.length;
    let dropped = 0, specific = '';   // specific：这一次里最先撞上的那一条具体理由（超大/读不出）
    for (const f of list) {
      if (!f) continue;
      if (!/^image\//.test(f.type || '')) { dropped++; continue; }
      if (v && f.size > v.maxImageKb * 1024) {
        if (!specific) specific = '「' + (f.name || '这张图') + '」有 ' + fmtSize(f.size)
          + '，超过单张 ' + fmtSize(v.maxImageKb * 1024) + ' 的上限，没加进来（config 的 vision.max-image-kb 可以放宽）';
        dropped++; continue;
      }
      if (left <= 0) { dropped++; continue; }
      left--;
      const r = new FileReader();
      r.onload = () => {
        const im = { name: f.name || '剪贴板图片', dataUrl: String(r.result), bytes: f.size, url: '' };
        try { im.url = URL.createObjectURL(f); } catch (e) { /* blob 地址拿不到就退回 data URL 预览 */ }
        imgs.push(im);
        if (!dropped) warnNote = '';
        draw();
      };
      r.onerror = () => note('「' + (f.name || '这张图') + '」读不出来（文件被占用或没权限），没加进来');
      r.readAsDataURL(f);
    }
    // 只说这一次的情况：上一轮那句拒斥话不该在这一轮又被拒时还挂着——挂着就成了同一行上叠两份旧账，
    // 用户读到的是半小时前那次的原因。
    if (dropped > 0) {
      warnNote = specific || ('有 ' + dropped + ' 个没加进来：一条指令最多带 ' + (v ? v.maxImages : '?')
        + ' 张、只收图片文件（vision.max-images 可以放宽）');
      draw();
    }
  }

  /* 粘贴：只有剪贴板里真带图片时才拦下这次粘贴；纯文字照常进输入框，不收走原来的粘贴能力。 */
  ta.addEventListener('paste', (e) => {
    const fs = e.clipboardData && e.clipboardData.files ? [...e.clipboardData.files] : [];
    if (!fs.length) return;
    e.preventDefault();
    addFiles(fs);
  });
  /* 拖拽：输入框和这块控件都接得住，拖进来只加图，绝不把文件路径当文字塞进指令里。 */
  [host, ta].forEach(el => {
    el.addEventListener('dragover', (e) => { e.preventDefault(); el.classList.add('attOver'); });
    el.addEventListener('dragleave', () => el.classList.remove('attOver'));
    el.addEventListener('drop', (e) => {
      e.preventDefault(); el.classList.remove('attOver');
      const fs = e.dataTransfer && e.dataTransfer.files ? [...e.dataTransfer.files] : [];
      if (fs.length) addFiles(fs); else note('拖进来的不是文件（图片文件直接拖进来就行）');
    });
  });

  function draw() {
    chipsBox.innerHTML = imgs.map((im, i) => {
      const src = im.url || im.dataUrl;
      return '<div class="attChip" title="' + escA(im.name) + ' · ' + fmtSize(im.bytes)
        + ' · 点图看大图">'
        + '<img src="' + escA(src) + '" alt="' + escA(im.name) + '">'
        + '<div class="attChipMeta"><span class="attChipName">' + esc(clip(im.name, 20)) + '</span>'
        + '<span class="muted">' + fmtSize(im.bytes) + '</span></div>'
        + '<button type="button" class="attChipX ghost mini" title="只把这一张撤下">撤下这张</button></div>';
    }).join('');
    chipsBox.querySelectorAll('.attChipX').forEach((b, i) => {
      b.onclick = () => { const im = imgs.splice(i, 1)[0]; revoke(im); warnNote = ''; draw(); };
    });
    chipsBox.querySelectorAll('.attChip img').forEach((img, i) => {
      img.onclick = () => { const im = imgs[i]; if (im) openImageView(im); };
    });
    clearB.hidden = imgs.length === 0;

    const v = visionLimits();
    const cap = v ? '最多 ' + v.maxImages + ' 张 · 单张 ≤ ' + fmtSize(v.maxImageKb * 1024)
                  : '上限还没从服务取到过（发的时候由服务判）';
    // 状态行三档色恒显：中性＝没贴图、attWarn＝带着图但有条件不满足、attErr＝这一发多半出不去。
    // 用自有的类名，不蹭全局 .err（它带 margin-top 与 pre-wrap，塞进一行里会把整条工具行顶开）。
    let txt = '', tone = '';
    if (warnNote) { tone = 'attErr'; txt = warnNote; }
    else if (!imgs.length) txt = '没贴图（' + cap + '）';
    else {
      const total = imgs.reduce((s, x) => s + x.bytes, 0);
      txt = '已带 ' + imgs.length + (v ? '/' + v.maxImages : '') + ' 张 · 共 ' + fmtSize(total) + '（' + cap + '）';
      if (v && imgs.length >= v.maxImages) tone = 'attWarn';
      // 这一句要说的是「这一发到底发得出去吗」，依据全在注册表那一份声明上，界面不自己判通道种类。
      const selId = $(selAgent) ? $(selAgent).value : '';
      const named = $(selModel) ? $(selModel).value : '';
      const chan = imageCapOf(selId);
      if (!selId) {
        // 没点名通道＝自动路由：落到哪一家要等后端定，这里既不能说能发也不能说不能发。
        tone = 'attWarn';
        txt += ' · 没点名通道：会自动路由，选中的那一家吃不吃图由服务在下发时判（它拒的话会原样告诉你原因）';
      } else if (!chan) {
        tone = 'attWarn';
        txt += ' · 通道名单还没取到，这里判不出它吃不吃图（发的时候由服务判）';
      } else if (!chan.takes) {
        tone = 'attErr';
        txt += ' · ' + selId + ' 这一家'
          + (chan.mode ? '声明的传图路（' + chan.mode + '）用不了' : '还没实测过传图（config/agents.yaml 里没写 imageInput）')
          + '，带图发不出去';
      } else if (chan.max && imgs.length > chan.max) {
        tone = 'attErr';
        txt += ' · 这一家一次最多吃 ' + chan.max + ' 张（注册表里的 imageMax 与全局上限取更小的那个），现在带了 '
          + imgs.length + ' 张——多出来的不会悄悄丢掉，整条会被拦';
      } else if (chan.needsVision && named && visionModelGuess(named) === false) {
        // 要点名视觉模型的判据来自后端（谁读图谁担责）：走网关的直接说网关，
        // 走命令行/标准输入但最终由 8317 那台模型读图的，也得说清「递进去的不等于读它的」。
        tone = 'attErr';
        txt += ' · 点名的模型 ' + named + ' 名字里没有视觉特征词（'
          + ((v.modelHints || []).join('/') || '没配') + '），多半发不出去'
          + (chan.mode === 'gateway' ? '' : '——' + selId + ' 的图按「' + chan.mode + '」递进去，但真正读图的是网关那台被点名的模型');
      } else if (chan.needsVision && !named) {
        tone = 'attWarn';
        txt += chan.mode === 'gateway'
          ? ' · 没点名模型：走网关带图必须自己挑一个视觉模型，不然落到网关组名上不可知（发的时候会被拦）'
          : ' · 没点名模型：' + selId + ' 的图最终由网关那台模型读，必须自己挑一个视觉模型，不然落到网关组名上不可知（发的时候会被拦）';
      } else {
        txt += ' · ' + (IMAGE_MODE_ZH[chan.mode] || chan.mode) + '，这一家吃图';
      }
    }
    stat.className = 'attStat small' + (tone ? ' ' + tone : '');
    stat.textContent = txt;
  }

  /** 发出去之后（或发不出去要撤）由调用方收：图只随那一条指令发一次，留在框里会让人以为又发了一遍。 */
  function clear() { imgs.splice(0).forEach(revoke); warnNote = ''; draw(); }
  function payload() { return imgs.map(im => ({ name: im.name, dataUrl: im.dataUrl })); }
  /** 前端这一道只判「与通道无关的形态」两件：张数超了、单张超了——拦得住的当场拦，
   *  通道/模型那两条留给后端 imageGate 判（它才知道最终路由到哪一家），这里最多提示不拦。 */
  function shapeProblem() {
    if (!imgs.length) return null;
    const v = visionLimits();
    if (!v) return null;
    if (imgs.length > v.maxImages) return '一条指令最多带 ' + v.maxImages + ' 张，现在带了 ' + imgs.length + ' 张';
    const over = imgs.find(im => im.bytes > v.maxImageKb * 1024);
    if (over) return '「' + over.name + '」有 ' + fmtSize(over.bytes) + '，超过单张 ' + fmtSize(v.maxImageKb * 1024) + ' 的上限';
    return null;
  }
  draw();
  return { count: () => imgs.length, payload, clear, shapeProblem, redraw: draw };
}
/** 缩略图点开看原图：页内浮层（复用 .modal 那套），不开新标签、不去动用户的浏览器。
 *  点遮罩任意处或按 Esc 都关掉——看图是临时动作，关它不该找按钮。 */
function openImageView(im) {
  const box = document.createElement('div');
  box.className = 'modal attView';
  box.innerHTML = '<div class="attViewIn"><img src="' + escA(im.url || im.dataUrl) + '" alt="' + escA(im.name) + '">'
    + '<div class="attViewCap">' + esc(im.name)
    + (im.bytes == null ? '' : ' · ' + fmtSize(im.bytes))
    + '<span class="muted"> · 点图外任意处或按 Esc 关闭</span></div></div>';
  const close = (e) => {
    if (e && e.target !== box && !e.target.closest('.attViewIn')) return;   // 图上的点击不关（将来好加缩放）
    document.removeEventListener('keydown', onKey, true);
    box.remove();
  };
  const onKey = (e) => { if (e.key === 'Escape') { e.stopPropagation(); close(); } };
  box.onclick = close;
  document.addEventListener('keydown', onKey, true);
  document.body.appendChild(box);
}
/* 两个下发口各一套状态：首页贴的图不该跟着会话那一问发出去，反之也一样。 */
const ATT_W = makeAttBox('#attW', '#prompt', '#agent', '#model');
const ATT_S = makeAttBox('#attS', '#sPrompt', '#sAgent', '#sModel');

/**
 * 附加可读目录（第四十五批）：工作区之外、用户点名让 Agent 读的目录。
 * 名单存在服务端（/api/read-dirs）且是**全局一份**，不是「这一问的」——用户要的是「我允许它读这个目录」，
 * 每问一次重挑一遍没有意义。两个下发口摆的是同一份名单：一边登记，另一边立刻看得见（都由 loadReadDirs 重画）。
 * 这一项**只放宽读**：写文件仍然只在任务工作区内，界面上两句话必须分开写，不能让人以为登记了就能往那儿写。
 */
const RD = { dirs: [], supported: [], loaded: false, error: '' };
const rdBoxes = [];
let rdPickCb = null;                    // 目录选择器当前是给谁挑的（工作台/会话两套控件共用同一个选择器）

function rdChanText() {
  if (!RD.supported.length) {
    return '本机当前没有哪个通道认这一项（config/agents.yaml 里没写 extraDirArgs）——'
      + '登记了也不会生效，先换一个认的通道';
  }
  return '认这一项的通道：' + RD.supported.map(x => x.name || x.id).join('、');
}

async function loadReadDirs() {
  try {
    const r = await jget('/api/read-dirs');
    if (r && r.error) RD.error = String(r.error);
    else {
      RD.dirs = (r && r.dirs) || [];
      RD.supported = (r && r.supported) || [];
      RD.error = '';
    }
  } catch (e) {
    RD.error = '名单没取到：' + ((e && e.message) || e);
  }
  RD.loaded = true;
  rdBoxes.forEach(b => b.draw());
}

/** 登记一条。成功时后端把整份新名单一起回来，直接换上，不再多打一次 GET。 */
async function rdAdd(raw) {
  const r = await jpost('/api/read-dirs', { path: raw });
  if (r && r.error) { RD.error = String(r.error); rdBoxes.forEach(b => b.draw()); return false; }
  RD.error = '';
  if (r && r.dirs) RD.dirs = r.dirs; else await loadReadDirs();
  rdBoxes.forEach(b => b.draw());
  return true;
}

/**
 * 在 hostSel 格子里摆一套「附加可读目录」控件（芯片行 + 输入行）。
 * 状态恒显：谁认这一项、现在放宽了哪几个、其中有几个已经不在了，都在那一行上写着。
 */
function makeReadDirBox(hostSel) {
  const host = $(hostSel);
  if (!host) return null;
  host.className = 'rd';
  host.innerHTML = '<div class="rdhead"><b>附加可读目录</b><span class="rdhint small"></span></div>'
    + '<div class="rdchips"></div>'
    + '<div class="rdadd">'
    + '<input class="rdpath" placeholder="F:\\company_project\\某目录（绝对路径，只放宽读）"'
    + ' title="工作区之外、允许 Agent 读的目录。走的是各 CLI 自己的 --add-dir 一类参数：只放宽「读」，'
    + '写文件仍然只在任务工作区内。目录要在下发那一刻真实存在，不存在的那一条会被跳过并在时间线上说明。">'
    + '<button type="button" class="ghost mini rdbrowse" title="翻文件夹挑一个目录，比手打路径可靠">浏览…</button>'
    + '<button type="button" class="ghost mini rdsave">登记</button>'
    + '</div>';
  const hint = host.querySelector('.rdhint');
  const chips = host.querySelector('.rdchips');
  const input = host.querySelector('.rdpath');
  const box = { draw };
  rdBoxes.push(box);

  host.querySelector('.rdbrowse').onclick = () => {
    rdPickCb = (p) => { input.value = p; };
    openDir('rd', input.value.trim() || currentDir());
  };
  host.querySelector('.rdsave').onclick = async () => {
    const raw = input.value.trim();
    if (!raw) {
      RD.error = '先把目录路径填进来（或者点「浏览…」挑一个）';
      draw();
      return;
    }
    if (await rdAdd(raw)) input.value = '';
  };
  input.onkeydown = (e) => { if (e.key === 'Enter') host.querySelector('.rdsave').click(); };

  function draw() {
    chips.innerHTML = RD.dirs.map(d => {
      const gone = d.exists === false;
      return '<span class="rdchip' + (gone ? ' gone' : '') + '" title="'
        + escA(d.path) + (gone ? ' · 这个目录现在不在了，下发时会被跳过并在时间线上说明' : ' · 已放宽读取')
        + '">' + esc(clip(d.path, 46))
        + '<button type="button" class="rdx" data-id="' + escA(String(d.id)) + '"'
        + ' title="取消这一条登记（只删登记，不删目录、不动已跑完的任务）">×</button></span>';
    }).join('');
    chips.querySelectorAll('.rdx').forEach(b => {
      b.onclick = async () => {
        const r = await jdel('/api/read-dirs/' + encodeURIComponent(b.dataset.id));
        if (r && r.error) { RD.error = String(r.error); draw(); return; }
        RD.error = '';
        if (r && r.dirs) RD.dirs = r.dirs; else await loadReadDirs();
        rdBoxes.forEach(x => x.draw());
      };
    });
    if (RD.error) {
      hint.className = 'rdhint small rdErr';
      hint.textContent = RD.error;
    } else if (!RD.loaded) {
      hint.className = 'rdhint small';
      hint.textContent = '名单读取中…';
    } else if (!RD.dirs.length) {
      hint.className = 'rdhint small';
      hint.textContent = '没有附加目录：Agent 只能读任务工作区里的文件；工作区外被它自己的权限档拒时，时间线上会标「权限被拒」。'
        + rdChanText();
    } else {
      const gone = RD.dirs.filter(d => d.exists === false).length;
      hint.className = 'rdhint small' + (gone ? ' rdWarn' : '');
      hint.textContent = '已放宽 ' + RD.dirs.length + ' 个目录的读取（写文件仍只在工作区内）'
        + (gone ? '，其中 ' + gone + ' 个现在不在了' : '') + '。' + rdChanText();
    }
  }
  draw();
  return box;
}

const RD_W = makeReadDirBox('#rdW');
const RD_S = makeReadDirBox('#rdS');
loadReadDirs();

/* 点名技能（第六十三批）：勾中的几条把 SKILL.md 全文注入本次下发，不勾＝只带技能目录。
   名单与「技能库」页同源（/api/skills）；这里只列启用且文件在的，停用/缺文件的选了也只会被后端写成说明。 */
let taskSkCache = null;
async function loadTaskSkills(force) {
  const box = $('#taskSkList');
  if (!box) return;
  if (force || !taskSkCache) {
    try { taskSkCache = (skLoaded && skLoaded.skills) ? skLoaded : await jget('/api/skills'); }
    catch (e) {
      box.innerHTML = '<div class="muted">技能库读取失败：' + esc(e.message) + '（不影响下发，这次只带技能目录）</div>';
      return;
    }
  }
  renderTaskSkills();
}
function renderTaskSkills() {
  const box = $('#taskSkList');
  if (!box) return;
  const list = ((taskSkCache && taskSkCache.skills) || []).filter(s => s.enabled && s.hasFile);
  const prev = new Set(taskSkillsPicked());
  if (!list.length) {
    box.innerHTML = '<div class="muted">技能库里没有启用中的技能。不勾也能发：每条任务照旧带「可用技能目录」。</div>';
    paintTaskSkills();
    return;
  }
  box.innerHTML = list.map(s => `<label class="chk" style="display:block;margin:2px 0">`
    + `<input type="checkbox" class="taskSk" value="${escA(s.name)}"${prev.has(s.name) ? ' checked' : ''}> `
    + `${esc(s.name)}${s.description ? ' <span class="muted small">' + esc(s.description) + '</span>' : ''}`
    + `</label>`).join('');
  box.querySelectorAll('.taskSk').forEach(i => i.onchange = paintTaskSkills);
  paintTaskSkills();
}
function taskSkillsPicked() {
  return [...document.querySelectorAll('#taskSkList .taskSk:checked')].map(i => i.value);
}
function paintTaskSkills() {
  const st = $('#taskSkStat');
  if (!st) return;
  const p = taskSkillsPicked();
  const budget = taskSkCache && taskSkCache.pinnedBudget;
  st.textContent = p.length
    ? '本次把 ' + p.length + ' 条 SKILL.md 全文注入上下文（预算 ' + (budget || '—')
      + ' 字；超出预算会截断或跳过，并写进这条任务的时间线）：' + p.join('、')
    : '没点名＝与以前一样，只带「可用技能目录」，agent 判定适用再自己读全文。';
}
const taskSkClearBtn = $('#taskSkClear');
if (taskSkClearBtn) taskSkClearBtn.onclick = () => {
  document.querySelectorAll('#taskSkList .taskSk').forEach(i => { i.checked = false; });
  paintTaskSkills();
};
loadTaskSkills();
/* 换通道/换模型时把状态行那句「像不像发得出去」跟着改。另挂监听，不动原来那几条 onchange。 */
[['#agent', ATT_W], ['#model', ATT_W], ['#sAgent', ATT_S], ['#sModel', ATT_S]].forEach(([sel, box]) => {
  const el = $(sel);
  if (el && box) el.addEventListener('change', () => box.redraw());
});

/**
 * 带图时前端这一道只拦「与通道无关的形态」：张数、单张大小。
 * 通道、模型、赛马/串联三件一概不在这里判——最终路由到哪几家、那几家吃不吃图，
 * 只有后端的 imageGate 拿着注册表算得清（赛马参赛席由 Router 选，界面看到的可能和它选的不是一份）。
 * 第三十五批曾在这一处把赛马与串联整条拒掉，理由是「一张图只发得进一条请求」；第四十四批逐家实测之后
 * 那句前提不成立了（图跟着指令走，赛马每家一份、串联两段都带），再留着就是拿旧事实拦人。
 * 返回 null＝可以发；否则是要原样显示给用户的一句话。
 */
function attBlock(box) {
  if (!box || !box.count()) return null;
  return box.shapeProblem();
}

/**
 * 回车＝直接发送，Shift+回车＝换行（老写法 Ctrl/Cmd+回车仍然发，不收走）。
 * e.isComposing / keyCode 229 是中文输入法的回车——那一下是在选词，不是要发出去，
 * 不判它就会出现「打拼音按回车，问题飞了」的事故。
 */
function enterSend(el, btn) {
  el.addEventListener('keydown', (e) => {
    if (e.key !== 'Enter' || e.shiftKey) return;
    if (e.isComposing || e.keyCode === 229) return;
    e.preventDefault();
    btn.click();
  });
}
enterSend($('#sPrompt'), $('#sAsk'));
$('#sAsk').onclick = async () => {
  // 这一下是不是「带代码发任务」面板点的发送：臂章只认一次，取完就清（超过 30 秒的不算）
  const fromEdAsk = edAskSentAt > 0 && Date.now() - edAskSentAt < 30000;
  edAskSentAt = 0;
  // 「这一次用」那一栏点名的通道／模型（第五十六批①）：只随这一条问题发出去，
  // 会话顶栏绑的那一对一个字都不改，下一问照旧回它自己那一家。直接在这条页面上点「提问」时臂章没挂，
  // 这两个键压根不传（不是传空串）——「没点」和「点了个空的」在后端是两档，别混。
  const one = EDASK_ONE.armed ? { agent: EDASK_ONE.agent, model: EDASK_ONE.model } : null;
  EDASK_ONE.armed = false; EDASK_ONE.agent = ''; EDASK_ONE.model = '';
  if (!selSession) { $('#sessErr').textContent = '先在左边选一条会话（或点「+ 新会话」）。'; $('#sessErr').hidden = false; return; }
  const typed = $('#sPrompt').value.trim();
  const err = $('#sessErr'); err.hidden = true;
  if (!typed) { err.textContent = '问题不能为空'; err.hidden = false; return; }
  // 引用的整轮原文只随这一条问题发出去；发送成功后引用卡清空，避免下一问还带着旧上下文。
  const p = composeSessAskPrompt(typed);
  // 带图：这里只拦形态（张数/单张大小）。赛马与串联吃不吃图由后端按注册表逐家判，前端不抢（它选几家是 Router 定的）
  const sBlock = attBlock(ATT_S);
  if (sBlock) { err.textContent = sBlock; err.hidden = false; return; }
  const att = ATT_S && ATT_S.count() ? ATT_S.payload() : undefined;
  const btn = $('#sAsk'); btn.disabled = true; btn.textContent = '执行中…';
  let r;
  const askBody = { prompt: p, attachments: att };
  if (one && one.agent) askBody.agent = one.agent;
  if (one && one.model) askBody.model = one.model;
  try { r = await jpost('/api/sessions/' + encodeURIComponent(selSession) + '/ask', askBody); }
  finally { btn.disabled = false; btn.textContent = '提问'; }
  if (r.error) {
    err.hidden = false;
    err.innerHTML = `<b>${esc(r.errorTitle || '发问失败')}</b>${esc(r.errorAdvice || '')}<div class="raw">原始：${esc(r.error)}</div>`;
    return;
  }
  $('#sPrompt').value = '';
  if (ATT_S) ATT_S.clear();   // 图只随这一条发一次，留在框里会让人以为下一问还带着它
  resetSessRefs();            // 引用同理：只属于刚发出去的那一条
  // 上一轮还没跑完：平台把这一条排上了（state=queued），等那一轮收尾会自动发出。
  // 别把它当成正在跑的那一轮去轮询任务号（q- 开头的号根本不在任务表里），
  // 也别 openSession 重画——这一问此刻还没落进会话，重画只会让人以为它丢了。
  if (r.state === 'queued') {
    await refreshSessQueue();
    return;
  }
  askCtx = { taskId: r.id, sessionId: selSession, before: maxMsgId(sessDetail) };
  if (fromEdAsk) resTrack(r.id);   // 面板发的那条：右下角挂上「看结果」
  await openSession(selSession);
  refreshTasks();
};
/** 提问后的轮询：任务到终态且结果已写回会话，才停止（onTaskDone 是异步落库的）。 */
async function tickSessionAsk() {
  if (view !== 'sessions') return;
  // 排队条只在「这条会话确实排着」或「正在跟一轮」时去问：平时不多发这一问。
  if (selSession && (sessQueue.rows.length || (askCtx && askCtx.sessionId === selSession))) await refreshSessQueue();
  adoptLiveRound();
  if (askCtx) await tryFinishLiveRound();
}
/**
 * 终态口径抄后端 Models.TaskState.terminal()（core/Models.java:28）：只有这三个算跑完。
 * 别再正面列「在跑」那几个——赛马/串联的父任务挂账时是 routed，界面原来那份正面名单没有它，
 * 于是父任务这一轮会被当成「已经结束」漏掉（实测 C 组就是这么暴露的）。
 */
const DONE_STATE = ['succeeded', 'failed', 'cancelled'];
/** 会话当前消息窗口里最大的消息 id（第六十四批）：「结果写回没有」改用它判——
 *  以前比的是消息条数，而后端会话详情只回**最近 200 条**：对话超过约 100 轮后窗口恒满，
 *  条数永远是 200，200<=200 恒成立，「正在执行」那条气泡永远收不掉（s-13ea3a8b 实报：
 *  最后一轮实际已成功，界面却一直显示在跑）。自增 id 不会饱和，写回一条就一定变大。 */
const maxMsgId = (d) => Math.max(0, ...(d && d.messages || []).map(m => Number(m.id) || 0));
/**
 * 把「这一轮还在跑」接成实时句柄。以前这个句柄只在会话页点「提问」那一次设置（askCtx），
 * 于是首页「开新会话并下发」、一轮的「重发」、别的标签页或 CLI 下发的轮、以及跑途中刷新页面，
 * 都不会有人去重读 /api/sessions：任务早已 succeeded、结果就在库里，对话区还停在「1 条」，
 * 用户只能自己刷新（s-5e29c8a2 报的就是这个）。判据改成从数据里读：
 * 只接没有父任务的那一条（赛马与串联由父任务收尾写会话，接子任务会提前判完），且只在还没有句柄时接。
 */
function adoptLiveRound() {
  if (askCtx || !selSession || !allTasks) return;
  // sessDetail 必须是当前这条会话的那份：before 取的是它的消息条数，拿别的会话的条数会判错「结果回来了没」
  if (!sessDetail || sessDetail.id !== selSession) return;
  const pool = sessTaskCache.key === selSession ? sessTaskCache.rows : allTasks;
  const t = pool.find(x => x.sessionId === selSession && !x.parentId && !DONE_STATE.includes(x.state));
  if (!t) return;
  askCtx = { taskId: t.id, sessionId: selSession, before: maxMsgId(sessDetail) };
  renderMsgs(sessDetail);        // 立刻把「正在执行」那条挂上，不用等下一个 3 秒
  paintMsgLive();                // 这里的顺序反了：refreshTasks 里 paintMsgLive 跑在轮询之前，句柄是刚接上的
}
/** 句柄那一轮跑完了：等结果写进会话，再把对话区换成服务端刚读的那一份。 */
async function tryFinishLiveRound() {
  if (!askCtx || view !== 'sessions') return;
  let t;
  // light=1：只回 state/id 这几个字段。原来每 2.5 秒拉一次完整详情（含最多 500 条事件原文，大任务 5~9MB）
  try { t = await jget('/api/tasks/' + askCtx.taskId + '?light=1'); } catch { return; }
  if (!t || !t.id) { askCtx = null; livePrClose(); if (sessDetail) { renderMsgs(sessDetail); } return; }
  if (!DONE_STATE.includes(t.state)) return;      // 还没到终态（含赛马／串联父任务的 routed 挂账态）
  const d = await jget('/api/sessions/' + encodeURIComponent(askCtx.sessionId));
  if (!d || d.error) { askCtx = null; livePrClose(); return; }
  // 判据是「窗口里出现了比提问时更新的消息」（自增 id 不饱和），不是条数——条数在 200 条的
  // 显示窗口满了一之后就永远不变，长会话的最后一轮会卡在「正在执行」（s-13ea3a8b）。
  if (maxMsgId(d) <= askCtx.before && !['failed', 'cancelled'].includes(t.state)) return;
  const gone = askCtx.sessionId !== selSession;
  askCtx = null; livePrClose();
  if (!gone) { sessDetail = d; renderMsgs(d, { bottom: true }); renderMemory(d); renderSessTree(); }
  // 这一轮跑完＝盘上可能已经被这一轮改过（写文件、改名、删文件、跑脚本）。平台看不见每一次 Bash，
  // 但「一轮结束」这个时刻是确定的：两处树与改动清单一起作废，下一次画按最新的盘重问。
  fsInvalidate();
  refreshTasks(); refreshHeader();
}
$('#memEdit').onclick = () => { if (!sessDetail) return; memEditing = !memEditing; renderMemory(sessDetail); };

/* ================= 任务列表 ================= */
/**
 * 第四十一批：「一问一行」。串联的开发段/审查段、赛马的参赛席过去各占一行，
 * 用户一次下发看见两三行，判定成"一个指令生成了三个任务"（s-8e2b03df 连报两次）。
 * 现在分段默认折进它那个父行：父行内联报每一段的状态，「展开分段」把分段行原样放回来
 * （每一段自己的删除/重跑/看这一段都还在），勾「分段单列」＝整张表回到老行为。
 * 折行不许让任何一行凭空消失：父行不在本次筛选结果里的分段照旧单列。
 */
const segOpen = new Set();
/** 会话级那份轮次数据的缓存（第四十二批）：{key: 会话号, rows: 库里这一条的全部行}。
 *  refreshTasks 在「只看当前会话」时填它，详情面板判"这条会话跑过几轮"读它——
 *  不再拿全局最近 60 行的余量当一条会话的历史。key 对不上＝没取过，读的人自己把话说含糊。 */
let sessTaskCache = { key: '', rows: [] };
/** 同一父行下的分段，按 开发段→审查段→参赛席 排（口径同详情里的「两段串联」页签）。 */
function segSort(a, b) {
  return ((STAGE_ORDER[a.stage] ?? 9) - (STAGE_ORDER[b.stage] ?? 9)) || (a.createdAt - b.createdAt);
}
/**
 * 权限档的真实口径：`allowWrite` 只是用户勾的那一档，通道到底能不能写文件是另一件事
 * （agents.yaml 的 fileAccess，由 /api/agents 原样回出来，界面不再自己算第二套）。
 * 过去 codex-gateway（纯对话、fileAccess=false）也顶着一枚绿色的「可改文件」，
 * 用户以为它在改代码——这一轮其实一个字节都没落盘。
 * @returns null＝通道不在名单里（判不了，不许瞎猜）/ true＝能落盘 / false＝纯对话通道
 */
function channelWriteOk(agentId) {
  const a = agentId ? agents.find(x => x.id === agentId) : null;
  return a ? a.fileAccess !== false : null;
}
function writeState(t, kids) {
  const aid = isChain(t) ? (((kids || []).find(c => c.stage === 'dev') || {}).agentId) : t.agentId;
  if (!t.allowWrite) return { cls: 'readonly', label: '只读', line: '只读（默认，禁写参数已生效）' };
  if (channelWriteOk(aid) === false) {
    const a = agents.find(x => x.id === aid);
    return {
      cls: 'nofile', label: '仅对话·改不了文件',
      line: `勾了「允许改文件」，但 ${a.name} 是纯对话通道（fileAccess=false）：只回文本，这一轮一个字节都不会写；要它真改代码得换有文件能力的通道`
    };
  }
  if (String(t.agentId || '').startsWith('orchestrator:')) return {
    cls: 'write', label: '可改文件',
    line: '允许改文件（写档）——父行自己不执行，能不能真写由每一家通道自己的文件能力决定，展开分段看那一家'
  };
  return { cls: 'write', label: '可改文件', line: '允许改文件（写档）' };
}
/**
 * 列表里的一行。kids＝这一行名下的分段/参赛席（只有父行有）；cls='seg'＝展开后才出现的子行
 * （缩进 + 左边一道主线，一眼看出它属于上面那一问）；splitFlat＝勾了「分段单列」。
 * 折起来的那条父行自己不吐事件（它不跑模型），所以借名下最新一条分段事件写「正在干什么」——
 * 以前父行只能写「状态: running」，用户看着像两个任务都在空转。
 */
function taskRowHtml(t, kids, splitFlat, cls) {
  const w = writeState(t, kids);
  const foldable = !splitFlat && !t.parentId && kids.length > 0;
  const open = segOpen.has(t.id);
  // 「能折」不等于「正折着」：摊开或勾了单列时，父行那句口径必须跟着改，否则跟眼前这张表对着说
  const folded = foldable && !open;
  const liveSrc = folded
    ? (kids.filter(k => k.lastEvent).sort((a, b) => b.lastEvent.ts - a.lastEvent.ts)[0] || t) : t;
  const le = liveSrc.lastEvent;
  const delTitle = `删除这一轮的记录：连同它的事件、指标、审批与运行档案目录一起删`
    + (kids.length ? `；这一问名下的 ${kids.length} 个分段一起删` : '（赛马的话并行那几轮一起删）')
    + '。工作区里它已经改过的代码不会被回滚。还没跑完的会先被取消。';
  return `
    <div class="taskrow ${cls} ${t.id === selId ? 'sel' : ''}" data-id="${t.id}" data-st="${esc(t.state)}">
      <div class="t" title="${esc(t.prompt)}">${esc(t.prompt)}</div>
      <div class="m">
        <span class="st ${t.state}">${ST_ZH[t.state] || t.state}</span>
        ${waitingAp(t) ? '<span class="st awaiting_approval">等待审批</span>' : ''}
        <span>${esc(t.agentId || '')}</span>
        <span>${fmtT(t.createdAt)}</span>
        ${t.model ? `<span class="pill" title="这条任务点名用的模型">模型 ${esc(t.model)}</span>` : ''}
        ${t.stage ? `<span class="pill" title="串联（开发→审查）的「${esc(STAGE_ZH[t.stage] || t.stage)}」">串·${esc(STAGE_ZH[t.stage] || t.stage)}</span>`
          : (t.parentId ? '<span class="pill" title="赛马子任务">子</span>' : '')}
        ${t.parentId ? `<a class="tlink" href="#/task/${esc(t.parentId)}" title="这一行只是${t.stage ? '串联的一个分段' : '赛马的一家'}，与父任务是同一问：点开看整条链（${esc(t.parentId)}）">同一问 ↗</a>` : ''}
        ${isChain(t) ? `<span class="pill" title="串联任务（${esc(chainKind(t).label)}）：${chainKind(t).n === 3 ? '方案段出方案，开发段照方案实现，开发段完成后自动起审查段（只读复核）' : chainKind(t).stages[0] === 'plan' ? '方案段先只读出方案，做完后平台自动起开发段照方案实现' : '开发段完成后自动起审查段（只读复核）'}">${esc(chainKind(t).label)}</span>`
          + `<span class="pill" title="${folded
            ? `一次下发＝这一问：${chainKind(t).n} 段折在这一行里，本行不跑模型、只汇总各段。点行上的「展开分段」看每一段，详情里另有「${esc(chainKind(t).tab)}」页签`
            : (splitFlat ? `你勾了「分段单列」：这一问的 ${chainKind(t).n} 段各自占一行（老行为）。本行仍不跑模型、只汇总各段，取消勾选就折回来`
              : `这一问名下的分段已经摊开在下面几行（点「收起分段」回到一问一行）。本行不跑模型、只汇总各段`)
          }">一问${chainKind(t).n === 3 ? '三' : '两'}段 · ${folded ? '分段折在本行' : (splitFlat ? '分段单列中' : '分段已摊开')}</span>` : ''}
        ${kids.length ? `<span class="segsum" title="这一问名下各分段现在的真实状态（父行只汇总，不跑模型）">${kids.map(k =>
            `<span class="st ${k.state}">${esc(k.stage ? (STAGE_ZH[k.stage] || k.stage) : (k.agentId || '分段'))} ${esc(ST_ZH[k.state] || k.state)}</span>`).join('')
          }${isChain(t) ? chainPending(t, kids).map(p =>
            `<span class="pill readonly" title="${p.why}，所以库里现在还没有这一段——不是丢了，也不是没跑">${esc(STAGE_ZH[p.stage])} 还没开始</span>`).join('') : ''}</span>` : ''}
        ${t.sessionId ? `<a class="tlink" href="#/session/${esc(t.sessionId)}" title="回到问出这一轮的会话（${esc(t.sessionId)}），接着往下问">会话</a>` : '<span class="pill" title="这一轮没有对应会话（0.9 之前下发的历史记录；界面上现在只有会话，一轮就是会话里的一次下发）">无会话</span>'}
        ${t.workdir ? `<span class="pill" title="强关联的工作目录：${esc(t.workdir)}">📁${esc(clip(baseName(t.workdir), 18))}</span>` : ''}
        ${t.budgetZero ? '<span class="pill free">免费模式</span>' : ''}
        <span class="pill ${w.cls}" title="${esc(w.line)}">${w.label}</span>
        ${t.patchFile ? `<a class="tlink" href="#/task/${esc(t.id)}" data-diff="1" title="这条任务有 git diff 交付物，点开看改了哪些文件">diff</a>` : ''}
        ${t.errorKind ? `<span class="pill err" title="错误分类 ${esc(t.errorKind)}${t.errorAdvice ? '：' + esc(t.errorAdvice) : ''}">${esc(t.errorTitle || t.errorKind)}</span>` : ''}
        ${foldable ? `<button class="ghost mini segtoggle" data-seg="${esc(t.id)}" title="${open
          ? '收起这些分段，回到「一次下发一行」'
          : '把这一问的分段各放一行：那一段自己的「同一问／删除／点开看它这一段」都在放出来的行里'}">${open ? '收起分段' : '展开分段 ' + kids.length}</button>` : ''}
        <button class="ghost mini tdel" data-del="${t.id}" title="${esc(delTitle)}">删除</button>
      </div>
      ${le ? `<div class="m live" title="这一路 Agent 最新吐出来的一条事件（点开看完整时间线）${foldable && !open && liveSrc !== t ? '：分段折在本行里，这条事件取自它名下最新的那一段' : ''}">
        <span>已跑 ${fmtMs(Date.now() - (Number(liveSrc.startedAt) || Number(liveSrc.createdAt) || Date.now()))}</span>
        <span><b>${liveSrc !== t ? (STAGE_ZH[liveSrc.stage] || liveSrc.agentId || '分段') + ' ' : ''}${EV_ZH[le.type] || le.type}</b>${le.text ? '：' + esc(clip(le.text, 60)) : ''}</span>
        <span class="muted">${fmtT(le.ts)}</span>
      </div>` : ''}
    </div>`;
}
async function refreshTasks() {
  const my = ++taskListSeq;
  let taskRows;
  // brief=1：列表轮询不带每个任务的 result 全文（列表行用不到，详情才取）
  try { taskRows = await jget('/api/tasks?limit=60&brief=1'); } catch { return; }
  if (my !== taskListSeq) return;
  allTasks = taskRows;
  anyLive = allTasks.some(t => !DONE_STATE.includes(t.state));
  lastTaskPollAt = Date.now();
  if (view === 'console') renderConsoleTasks();
  paintMsgLive();
  if (view !== 'sessions') return;
  const q = $('#q').value.trim().toLowerCase(), fs = $('#fstate').value;
  // 「只看当前会话」默认勾上（控件上那句 title 就是这么承诺的）：这一档跟着左树的选择走。
  // 左树点了会话却没有重画这张表，就出现"勾着只看当前会话却列出 17 轮全部"——联动断在这里，
  // 所以 openSession / 工作区分组点击 / #fSess 三处都调 refreshTasks()，这里只负责按当前选择裁。
  // 只选到工作区那一组（没点到具体会话）时退一级：列这一组下所有会话的轮次，而不是退回全部。
  const scoped = $('#fSess').checked;
  const wsIds = scoped && !selSession && selWs
    ? new Set((((sessTree.find(g => samePath(g.path, selWs)) || {}).sessions) || []).map(s => s.id))
    : null;
  // —— 会话级取数（第四十二批）：点到具体一条会话＋勾着「只看当前会话」时，换一把尺子 ——
  // 以前这张表永远拿全局最近 60 行当原料，再在前端按 sessionId 筛。老会话的轮次一掉出那 60 行，
  // 界面就念成「0 轮 · 这条会话还没有跑过一轮」——库里 4 轮 8 条消息好好躺着，看着像被平台删了
  // （实测 s-221810cd）。判"这条会话跑过几轮"只能问库，不能问全局窗口的余量。
  const perSession = scoped && !!selSession;
  const sessionKey = selSession;
  if (!perSession || (sessTaskCache.key && sessTaskCache.key !== sessionKey)) sessTaskCache = { key: '', rows: [] };
  let src = allTasks;
  if (perSession) {
    let loaded = true;
    try { src = await jget('/api/tasks?limit=500&session=' + encodeURIComponent(sessionKey) + '&brief=1'); }
    catch { src = allTasks; loaded = false; }   // 会话级那次没取到，退回全局窗口：至少不空屏，但下面那句口径不许再吹"整条会话"
    // 请求期间可能已经换了会话、筛选或视图；旧回包不能贴上新会话的 key。
    if (my !== taskListSeq || selSession !== sessionKey || !$('#fSess').checked) return;
    if (loaded) sessTaskCache = { key: sessionKey, rows: src };
  }
  if (my !== taskListSeq || selSession !== sessionKey) return;
  const list = src.filter(t => (!fs || t.state === fs)
    && (!scoped || !selSession || t.sessionId === selSession)
    && (!wsIds || wsIds.has(t.sessionId))
    && (!q || (t.prompt || '').toLowerCase().includes(q) || (t.id || '').toLowerCase().includes(q)));
  // —— 一问一行（第四十一批）：分段折进它那条父行，父行不在本次结果里的分段照旧单列 ——
  const splitFlat = $('#fSplit').checked;
  const inList = new Set(list.map(t => t.id));
  // 分段一律按当前这份数据集取，不按筛选结果取：状态要恒显——筛「执行中」时父行也得说得出审查段是什么状态。
  const kidsOf = (id) => src.filter(t => t.parentId === id).sort(segSort);
  const rows = [];
  for (const t of list) {
    if (t.parentId) {
      // 分段自己那一趟：摊开（分段单列）或父行不在本次结果里 → 就地画一行；
      // 其余一律不在这里画——展开态由下面父行那一趟统一放出来，两趟都画就成了重复行（实测踩过）。
      if (splitFlat || !inList.has(t.parentId)) rows.push({ t, seg: false });
      continue;
    }
    rows.push({ t, seg: false });
    if (!splitFlat && segOpen.has(t.id)) for (const k of kidsOf(t.id)) rows.push({ t: k, seg: true });
  }
  const shownIds = new Set(rows.map(r => r.t.id));
  const qAll = src.filter(t => !t.parentId).length;
  const qShown = rows.reduce((n, r) => n + (r.seg ? 0 : 1), 0);
  const segShown = rows.length - qShown;
  const segFold = src.filter(t => t.parentId && inList.has(t.parentId) && !shownIds.has(t.id)).length;
  const countText = (perSession
      ? `这条会话共 ${qAll} 问（库里这一条 ${src.length} 行，其中 ${src.length - qAll} 行是分段）`
      : `共 ${qAll} 问（最近 ${src.length} 行，其中 ${src.length - qAll} 行是分段）`)
    + ` · 现在列出 ${qShown} 问` + (segShown ? `＋${segShown} 个摊开的分段` : '')
    + (segFold ? ` · ${segFold} 个分段已折进对应的问题（点行上的「展开分段」看那一段，或勾「分段单列」全摊开）` : '')
    + (perSession ? ` · 只这一条会话 ${sessionKey}（整条会话的轮次都问过了，不受「最近 60 行」限制）`
      : scoped && wsIds ? ` · 只这个工作区的 ${wsIds.size} 条会话（仍按最近 ${src.length} 行取，老会话的轮次可能不在里面）`
      : ' · 全部会话（不勾「只看当前会话」＝跨工作区都搜得到）');
  const listHtml = rows.map(r => taskRowHtml(r.t, kidsOf(r.t.id), splitFlat, r.seg ? 'seg' : '')).join('')
    || `<div class="muted">${perSession
      ? (src.length ? `这条会话有 ${qAll} 问，只是都不匹配当前的搜索/筛选——清掉关键字或换回「全部状态」就列出来。`
          : '这条会话在库里一轮都没跑过（上面那些问答是消息，不算轮次）。')
      : scoped && wsIds ? '这个工作区的会话在最近 ' + src.length + ' 行里没有轮次（不勾「只看当前会话」可以看全部）。'
      : allTasks.length ? '没有匹配当前搜索/筛选的轮次。'
      : '还没有任何轮次。去「工作台」下发第一条——那就是在你选的工作区里开一条新会话。'}</div>`;
  // 这行统计不占屏（用户点单「说明不要了」）：口径挂到轮次列表的悬停里，想核对「列出几条、库里几条」时还能看到
  const tc = $('#taskCount');
  if (tc) { tc.textContent = ''; tc.hidden = true; $('#taskList').title = countText; }
  if (listHtml === lastTaskListHtml) return;   // 轮询数据没变：DOM 不动，保留焦点/选中/滚动
  lastTaskListHtml = listHtml;
  $('#taskList').innerHTML = listHtml;
  $$('#taskList .taskrow').forEach(el => el.onclick = () => gotoTask(el.dataset.id));
  $$('#taskList [data-seg]').forEach(b => b.onclick = (ev) => {
    ev.stopPropagation();                        // 展开/收起不是"点开那一轮"，别把详情顶掉
    const id = b.dataset.seg;
    if (segOpen.has(id)) segOpen.delete(id); else segOpen.add(id);
    refreshTasks();
  });
  $$('#taskList [data-diff]').forEach(el => el.onclick = (ev) => {
    ev.stopPropagation();
    openTab = 'files';                    // 点 diff 标＝直接翻到「改动文件」那页
  });
  $$('#taskList [data-del]').forEach(b => b.onclick = async (ev) => {
    ev.stopPropagation();
    const id = b.dataset.del;
    const t = allTasks.find(x => x.id === id) || sessTaskCache.rows.find(x => x.id === id);
    const live = t && !isTerminal(t.state);
    if (!await ahConfirm(`删除这一轮（任务号 ${id}）？\n${live ? '它还没跑完，会先被取消。\n' : ''}`
      + '连同事件/指标/审批记录与 runtime/data/tasks/' + id + '/ 档案目录一起删除，不可恢复。\n工作区里的代码不会被回滚。',
      { title: '删除任务记录', danger: true, ok: '删除' })) return;
    b.disabled = true;
    const r = await jdel('/api/tasks/' + id, riskHdr('tasks.delete'));
    if (r.error) { b.disabled = false; b.textContent = '删除失败'; await ahAlert('删除失败：' + r.error + '\n' + (r.errorAdvice || '')); return; }
    if (selId === id) { selId = null; $('#detail').innerHTML = '<div class="muted">这一轮已删除</div>'; $('#detailTitle').textContent = '这一轮的过程'; if (es) { es.close(); es = null; } }
    lastTaskListHtml = '';
    await refreshTasks(); refreshHeader();
  });
}
function renderConsoleTasks() {
  const list = allTasks.filter(t => !t.parentId).slice(0, 6);
  $('#consoleTasks').innerHTML = list.map(t => {
    const w = writeState(t, allTasks.filter(k => k.parentId === t.id));
    return `
    <div class="taskrow ${t.id === selId ? 'sel' : ''}" data-id="${t.id}">
      <div class="t">${esc(t.prompt).slice(0, 48)}</div>
      <div class="m"><span class="st ${t.state}">${ST_ZH[t.state] || t.state}</span>
        <span>${esc(t.agentId || '')}</span><span>${fmtT(t.createdAt)}</span>
        ${t.allowWrite ? `<span class="pill ${w.cls}" title="这一轮实际落不落盘由通道自己的文件能力决定">${w.label}</span>` : ''}</div>
    </div>`;
  }).join('') || '<div class="muted">还没有任何轮次。</div>';
  $$('#consoleTasks .taskrow').forEach(el => el.onclick = () => gotoTask(el.dataset.id));
}
$('#consoleRefresh').onclick = () => { refreshTasks(); refreshHeader(); };
$('#refresh').onclick = () => { refreshTasks(); refreshHeader(); };
$('#q').oninput = refreshTasks;
$('#fstate').onchange = refreshTasks;
$('#fSess').onchange = refreshTasks;
$('#fSplit').onchange = refreshTasks;

/* ================= 任务详情 ================= */
/** 任务详情里「停在审批请求上」那一块的正文；renderTaskDetail 与 refreshApprovals 共用一份口径。 */
function apInlineBoxHtml(t) {
  if (!t || !waitingAp(t)) return '';
  const nst = cfg.notify;
  const apHere = apReq.get(t.id);
  return `<div class="box warn"><b>该 Agent 停在审批请求上</b>，就在下面这一步等你放行或拒绝（不用切去审批视图）：
       ${apHere ? `<div class="ops" style="margin:7px 0">${apOptionBtns(apHere)}</div>` : '<span class="muted small">正在取这条审批的选项…</span>'}
       ${apCdHtml(apAt.get(t.id))}。
       ${nst && nst.onApproval && nst.enabled && nst.delivers
        ? `到点前 ${nst.leadSec} 秒会再弹一条桌面提醒（当前通道：<b>${esc(nst.modeText || nst.mode)}</b>${nst.lastResult
            ? ` · 这个服务最后一次实发：<span title="${escA(nst.lastResult)}">${esc(zhNotifyResult(nst.lastResult))}</span>` : ''}）。`
        : nst && !nst.delivers
          ? `（本机<b>没有可用的桌面通知通道</b>，只能靠这条倒计时；任务与审批流程不受影响，原因写在审批视图顶部那条里）`
          : !nst || !nst.enabled
            ? `（${nst ? '桌面提醒当前是关的：notify.enabled=false' : '还没取到通知状态，这不代表提醒是关着的'}，只能靠这条倒计时；可在审批视图顶部查状态）`
            : '（审批提醒这一条在配置里关了：notify.on-approval=false；可在审批视图顶部查状态）'}
       （这是安全闸门按设计拦的，不是故障）</div>`;
}
/** 待审批名单刷新后，把已打开的任务详情里那块审批提示同步补上（按钮随审批一起出现，不用重点轮次详情）。 */
let apSlotKey = '';
function refreshDetailApproval() {
  const slot = $('#apInlineSlot');
  if (!slot || !currentTask) return;
  const a = apReq.get(currentTask.id);
  const key = waitingAp(currentTask) ? ('wait:' + (a && a.id || '')) : '';
  if (apSlotKey === key) return;   // 同一份审批（含倒计时）不重画，免得把正在点的焦点晃掉
  apSlotKey = key;
  const html = apInlineBoxHtml(currentTask);
  slot.innerHTML = html;
  if (html) bindApActions(slot);
}

async function openTask(id, fresh) {
  const my = ++taskSeq;
  selId = id;
  if (fresh) { filesCacheEpoch++; filesRenderSeq++; filesCache.delete(id); }
  // 用户点名打开某条分段（点行、走 #/task/ 路由、或从「同一问」那条链接过来）：先把父行的折叠放开——
  // 折起来时列表里没有这一行，选中态就落在一条看不见的行上，用户看不出自己点的是哪一条。
  // 只认「点名」那次（fresh）：打开会话时系统会自动带上最新一轮，那往往就是某个分段，
  // 顺着它把父行撑开＝一进会话就看到摊开的三行，正是这一批要消灭的画面。
  const selParent = fresh ? (allTasks.find(x => x.id === id) || {}).parentId : null;
  if (selParent) segOpen.add(selParent);
  $$('#taskList .taskrow').forEach(el => el.classList.toggle('sel', el.dataset.id === id));
  let t;
  try { t = await jget('/api/tasks/' + id); }
  catch (e) { if (my === taskSeq && selId === id) $('#detail').textContent = '读取失败：' + e.message; return; }
  if (my !== taskSeq || selId !== id) return;
  // 注意：任务本身的失败原因也存在 error 字段里，不能拿它当「查不到」的信号，只认 id
  if (!t || !t.id) { $('#detail').textContent = '找不到这一轮（任务号 ' + id + '）'; return; }
  currentTask = t;
  const isCurrent = () => my === taskSeq && selId === id && currentTask === t;
  // 刚点进来的是一条还在跑的任务，就落在「过程时间线」上：这条详情页的意义就是"别开盲盒"，
  // 停在上一份任务记下来的页签（比如改动文件）会让人以为平台没在动。
  // 只在这次是"新打开"时生效——页签自己切换（fresh 为假）要尊重用户的手动选择。
  if (fresh && ['queued', 'running', 'awaiting_approval'].includes(t.state)) openTab = 'tl';
  $('#detailTitle').textContent = '这一轮的过程 · ' + t.id + '（任务号）';

  /* 注入留痕（W5）：这条任务实际带了哪些项目说明——哪个文件、原文多少字符、这次带了多少、有没有截断。
     旧任务没有这条事件，要如实说「没有留痕」，不能显示成「没注入」。 */
  const brEv = (t.events || []).filter(e => e.type === 'project_brief').pop();

  const head = `<div class="kv">
      <span class="k">状态</span><span class="v"><span class="st ${t.state}">${ST_ZH[t.state] || t.state}</span>
        ${waitingAp(t) ? '<span class="st awaiting_approval">等待审批</span>' : ''}
        ${t.state === 'running' || t.state === 'queued' ? '<button id="cancelBtn" class="ghost mini" title="中止这条任务：杀掉子进程/关闭会话，状态记为已取消；档案保留">取消</button>' : ''}
        <button id="delBtn" class="ghost mini" title="删除这条任务记录：连同事件、指标、审批与运行档案目录（runtime/data/tasks/任务id/）一起删，不可恢复；赛马的子任务一起删。工作区里已写下的代码不回滚。执行中的会先取消。">删除记录</button></span>
      <span class="k">指令</span><span class="v">${esc(t.prompt)}</span>
      <span class="k">执行</span><span class="v">${esc(t.agentId)}${t.stage ? '（' + STAGE_ZH[t.stage] + '）' : ''}${t.parentId && !t.stage ? '（赛马子任务）' : ''}${t.children && t.children.length ? (isChain(t) ? '（串联父任务 · ' + t.children.length + ' 段）' : '（父任务 · ' + t.children.length + ' 个参赛席）') : ''}
        ${t.model ? `<span class="pill" title="这条任务点名指定的模型（不是通道默认）">模型 ${esc(t.model)}</span>` : ''}
        ${t.mode ? `<span class="pill" title="这条任务点名指定的会话模式（如华为 DevEco 的 build/plan/goal；不是通道默认）">模式 ${esc(t.mode)}</span>` : ''}
        ${t.sessionId ? `<a class="tlink" href="#/session/${esc(t.sessionId)}" title="回到提问它的那个会话继续">会话 ${esc(t.sessionId)}</a>` : ''}
        ${t.stage ? `<a class="tlink" href="#/task/${esc(t.parentId)}" title="这一段属于串联任务 ${esc(t.parentId)}：整条链的结论（两段并成一份）在那一页">回到整条链</a>` : ''}</span>
      <span class="k">工作区</span><span class="v">${t.workdir ? esc(t.workdir) : '（未给目录，纯对话）'}</span>
      ${t.runDir ? `<span class="k">执行目录</span><span class="v">${esc(t.runDir)}
        <span class="pill free" title="并发改动已隔离：这家 Agent 用的是从你工作区 HEAD 新检出的独立 git 工作树，你的目录里一个字节都没改。改动看下面的 diff 交付物，要落回你的目录就点「一键采纳」；任务一结束（含失败/取消）工作树自动回收。">独立工作树 · 你的目录未被写入</span></span>` : ''}
      <span class="k">权限档</span><span class="v">${writeState(t, t.children || []).line}${isChain(t) ? ` · <b>${esc(chainKind(t).ro)}</b>（写只发生在${esc(chainKind(t).write)}）` : ''}${t.budgetZero ? ' · 免费模式' : ''}</span>
      <span class="k">项目说明</span><span class="v">${briefEvLine(brEv, t)}
        <span class="muted small" title="${escA('这条任务的下发口径：null＝跟随 config 的 project-brief.enabled，true/false＝这条点名。真正带了什么以左边这条留痕为准。')}">· 本条点名＝${t.injectBrief === true ? '注入' : t.injectBrief === false ? '不注入' : '跟随配置'}</span></span>
      <span class="k">成本</span><span class="v">${t.metrics && t.metrics.cost_usd == null
        ? '成本未采集（这一家没回报用量帧，或这条早于分档采集上线）' : fmtCost(t.costUsd)} · token ${tokenPhrase(t)}</span>
      <span class="k">时间</span><span class="v">建 ${fmtDT(t.createdAt)} · 起 ${fmtDT(t.startedAt)} · 止 ${fmtDT(t.finishedAt)}</span>
    </div>`;

  const apBox = apInlineBoxHtml(t);

  /* 重试这一块的口径（改这里之前先看完）：
     - 分段任务（串联的 dev/review 段）只在这条时间线上原地重跑，<b>不给换家</b>——后端换家会直接报错，
       因为段行复用＝任务号不变，换成别家会让「这一段是谁跑的」和历史对不上。要换家请用整条链的重试。
     - 赛马父任务的重发语义就是"按上一轮那几家再并跑一遍"，所以这里灰掉通道下拉、只放开模型；
       只想跑一家的话得回首页/会话单独下发（这条说明恒显，不靠用户撞报错）。
     - 换成别家时模型必须重新点名：模型名是那一家的私有名词，跟着旧通道发过去只会让新通道认不出来，
       所以下拉里换家后一律回到"该通道自己的默认"，不会把旧模型名冒充成可用的。 */
  const canRetry = t.state === 'failed' || t.state === 'cancelled';
  const devKid = (t.children || []).find(c => c.stage === 'dev');
  const isFan = !t.stage && !isChain(t) && String(t.agentId || '').startsWith('orchestrator:');
  const retryPick = (!t.stage && canRetry) ? `
      <div id="retryPick" class="box info" hidden style="margin-top:9px">
        <b>重试前可以换一家通道 / 换一个模型</b>
        <div class="row" style="gap:6px">
          <select id="rAgent" ${isFan ? 'disabled' : ''}
            title="${isChain(t) ? '整条链重发时这里改的是<b>' + esc(chainKind(t).write) + '</b>那一家；其余各段仍用上一轮那几家。'
              : '留空＝交给平台按 routes.yaml 路由；选定＝强制这一家执行。'}"></select>
          <select id="rModel" disabled title="重发这一条时点名的模型；留空＝用所选通道自己的默认"></select>
        </div>
        <div class="hint" id="rModelHint"></div>
        <div class="row" style="gap:6px;margin-top:7px">
          <button id="rGo" class="primary mini" title="按上面选的那一家、那一个模型重发这条任务">按上面选择重试</button>
          <button id="rSame" class="ghost mini" title="什么都不改：同指令、同通道、同模型、同目录、同权限档再开一条">原样重试</button>
          <button id="rClose" class="ghost mini" title="收起这一块，先不下发">收起</button>
          <span class="hint err" id="rErr" hidden></span>
        </div>
        <div class="hint">指令、工作区、权限档、所属会话与这条会话的记忆都跟着原任务走；这次失败的记录与运行档案原样保留，重发是<b>另开一条新任务</b>（分段的「只重跑这一段」才原地复用段行）。${
          isChain(t) ? ` 这条是串联（${esc(chainKind(t).label)}）的父任务：${esc(chainKind(t).write)}原本是 <b>${esc(devKid ? devKid.agentId : '（还没跑出开发段）')}</b>，换的就是这一家；方案段、审查段照旧。` : ''}${
          isFan ? ' 这条是赛马父任务：重发＝按上一轮那几家<b>并跑</b>，这里不能换成一家；要单跑一家就回首页或会话用那家单独下发一次。' : ''}</div>
      </div>` : '';
  const errBox = t.error ? `<div class="box err"><b>${esc(t.errorTitle || '执行失败')}${t.errorKind ? '（分类：' + esc(t.errorKind) + '）' : ''}</b>
      ${esc(t.errorAdvice || '')}
      <div class="raw">原始报错：${esc(t.error)}</div>
      ${canRetry ? `<div style="margin-top:9px"><button id="retryBtn" class="ghost" title="${t.stage
        ? '只重跑这一段：段行原地复用，其余各段与整条时间线不动；这一段重跑成功后会接着往下走（该起下一段就起）'
        : '同指令、同 Agent、同目录、同权限档再开一个新任务；这次失败的记录与档案原样保留。想换成别家或别的模型再跑，点开后就地选'}">${t.stage ? '只重跑这一段' : '重试这条任务'}</button>${retryPick}</div>` : ''}
    </div>` : '';

  const tabs = [['tl','事件时间线'],['files','改动文件'],
    ['metrics','运行指标'],['archive','运行档案'],
    ['cmp', isChain(t) ? chainKind(t).tab : '赛马对比']];
  const kids = (t.children || []).slice().sort((a, b) =>
    (STAGE_ORDER[a.stage] ?? 9) - (STAGE_ORDER[b.stage] ?? 9));
  const chainBox = isChain(t) && kids.length
    ? `<div class="box info"><b>${esc(chainKind(t).tab)}进度</b>
        ${kids.map(c => `<span class="st ${c.state}">${STAGE_ZH[c.stage] || c.stage} ${ST_ZH[c.state] || c.state}</span>
          <span class="muted small">${esc(c.agentId)}</span>
          ${isTerminal(c.state)
            ? `<button class="ghost mini stageRetry" data-stage="${esc(c.id)}"
                title="只重跑这一段：段行原地复用，上一轮的事件与运行档案都留着，其余各段的结果不动。这一段重跑成功后会接着往下走。">只重跑这一段</button>` : ''}
          <a class="tlink" href="#/task/${esc(c.id)}" title="看这一段自己的时间线、指标与运行档案">看这一段</a>`).join(' · ')}
        <div class="muted small">整条链的结论在下面的结果里（各段产出依次汇总）；各段的任务号是 ${esc(kids.map(c => c.id).join(' / '))}。</div></div>`
    : '';
  const paneCmp = kids.length > 1 && isChain(t)
    ? `<div class="cmp">${kids.map(c => `<div class="col">
        <h3>${STAGE_ZH[c.stage] || esc(c.stage)} · ${esc(c.agentId)} <span class="st ${c.state}">${ST_ZH[c.state] || c.state}</span>${colCopyBtn()}</h3>
        <div class="muted">成本 ${fmtCost(c.costUsd)} · token ${tokenPhrase(c)} · ${
          c.startedAt && c.finishedAt ? fmtMs(c.finishedAt - c.startedAt) : '—'}
          · 权限 ${c.allowWrite ? '写档' : '只读'}</div>
        <div class="row"><button class="ghost mini stageRetry" data-stage="${esc(c.id)}"
            title="只重跑这一段：其余各段与整条时间线不动；这一段重跑成功后会接着往下走">只重跑这一段</button>
          <a class="tlink" href="#/task/${esc(c.id)}">这一段的时间线</a></div>
        <div class="body">${bodyBox(c.result || c.error || '（进行中）')}</div></div>`).join('')}</div>`
    : (t.children && t.children.length > 1)
    ? `<div class="cmp">${t.children.map(c => `<div class="col">
        <h3>${esc(c.agentId)} <span class="st ${c.state}">${ST_ZH[c.state]}</span>${colCopyBtn()}</h3>
        <div class="muted">成本 ${fmtCost(c.costUsd)} · token ${tokenPhrase(c)} · ${
          c.startedAt && c.finishedAt ? fmtMs(c.finishedAt - c.startedAt) : '—'}</div>
        <div class="body">${bodyBox(c.result || c.error || '（进行中）')}</div></div>`).join('')}</div>`
    : (isChain(t)
      ? `<div class="muted">串联还没跑出第二段：${chainKind(t).stages[0] === 'plan' ? '方案段' : '开发段'}结束（且成功）后平台会自动起下一段。</div>`
      : '<div class="muted">这条任务不是赛马（多 Agent 对比）任务。下发时勾「多 Agent 赛马对比」才会并排跑几家；勾「开发完自动审查」是开发 → 审查两段，勾「先出方案再实现」是方案 → 开发两段（两个都勾＝三段）。</div>');

  // 审批提示块给一个固定占位槽：审批是异步到达的（轮询拿到的比详情渲染晚），
  // 过去只在这一行渲染时算一次，后到的审批要重点一次「轮次详情」才把放行/拒绝按钮画出来。
  // 现在 refreshApprovals 拿到新待审批后直接往这个槽里补，不用点任何东西。
  apSlotKey = '';   // 详情整个重画了：让下一次轮询按新 DOM 重新同步审批槽
  $('#detail').innerHTML = head + chainBox + `<div id="apInlineSlot">${apBox}</div>` + errBox +
    `<div class="tabs">${tabs.map(([k, n]) =>
      `<button class="tab ${k === openTab ? 'on' : ''}" data-tab="${k}" title="切换查看">${n}</button>`).join('')}</div>
     <div class="tabpane" id="pane"></div>`;
  bindApActions($('#detail'));
  $$('#detail .tab').forEach(b => b.onclick = () => { openTab = b.dataset.tab; openTask(id); });
  $$('#detail .stageRetry').forEach(b => b.onclick = async () => {
    const cid = b.dataset.stage;
    $$('#detail .stageRetry').forEach(x => { x.disabled = true; });
    b.textContent = '重跑中…';
    const r = await jpost('/api/tasks/' + cid + '/retry', {});
    if (!isCurrent()) return;
    if (r.error) { await ahAlert('重跑这一段失败：' + r.error); openTask(id); return; }
    await refreshTasks();
    if (isCurrent()) openTask(id);          // 原地重跑＝同一个段号，留在父任务页看整条链最清楚
  });
  const rb = $('#retryBtn');
  const submitRetry = async (body, btn) => {
    const errs = $('#rErr');
    if (errs) errs.hidden = true;
    if (btn) { $$('#retryPick button').forEach(x => { x.disabled = true; }); btn.disabled = false; btn.textContent = '重发中…'; }
    else { rb.disabled = true; rb.textContent = '重试中…'; }
    const r = await jpost('/api/tasks/' + t.id + '/retry', body);
    if (!isCurrent()) return;
    if (r.error) {
      if (errs) { errs.textContent = '重发失败：' + r.error; errs.hidden = false; }
      if (btn) { $$('#retryPick button').forEach(x => { x.disabled = x !== btn; }); btn.textContent = btn === $('#rGo') ? '按上面选择重试' : '原样重试'; }
      else { rb.disabled = false; rb.textContent = '重试失败：' + r.error; }
      return;
    }
    await refreshTasks();
    if (isCurrent()) gotoTask(r.id);
  };
  if (rb) rb.onclick = () => {
    const box = $('#retryPick');
    if (t.stage || !box) { submitRetry({}, null); return; }   // 分段只能原地重跑；没有这一块＝老行为
    box.hidden = false; rb.hidden = true;
    const asel = $('#rAgent');
    agentOptions(asel, isFan ? '' : (isChain(t) ? (devKid ? devKid.agentId : '') : t.agentId));
    if (isFan) {
      asel.options[0].textContent = '（赛马父任务：按上一轮那几家并跑，这里不能换成一家）';
      const ms = $('#rModel');
      ms.innerHTML = '<option value="">（赛马不给某一家点名模型）</option>';
      ms.disabled = true;
      setModelHint($('#rModelHint'), '赛马是几家共用同一份指令并排跑，模型名是各家自己的私有名词，'
        + '在这一栏点一个名字等于把它同时塞给其余几家——那些家不认，只会让任务失败。'
        + '所以要按某一家点名模型：进那一家的子任务（下面的参赛席列表）单条下发，或在会话里指定通道后再问。',
        '#rModel', '', '', '#rModelHint');
    } else {
      asel.onchange = () => fillModelSelect('#rModel', asel.value, '', '#rModelHint', true);
      fillModelSelect('#rModel', asel.value, t.model || '', '#rModelHint', true);
    }
    $('#rGo').onclick = () => {
      const body = {};
      if (!isFan) {
        const a = asel.value, origA = isChain(t) ? (devKid ? devKid.agentId : '') : t.agentId;
        if (a !== origA) body.agent = a;              // 空串＝明确改成"由平台路由"；没动过就不发这个键
        const m = $('#rModel').value;
        if (m !== (t.model || '')) body.model = m;    // 空串＝明确改成"不点名，用通道默认"
      }
      submitRetry(body, $('#rGo'));
    };
    $('#rSame').onclick = () => submitRetry({}, $('#rSame'));
    $('#rClose').onclick = () => { box.hidden = true; rb.hidden = false; };
  };
  const cb = $('#cancelBtn');
  if (cb) cb.onclick = async () => {
    if (!await ahConfirm('取消这条任务？会终止它的子进程/会话，档案保留。')) return;
    cb.disabled = true;
    await jpost('/api/tasks/' + t.id + '/cancel', {});
    if (!isCurrent()) return;
    await refreshTasks();
    if (isCurrent()) { openTask(id); refreshHeader(); }
  };
  const db2 = $('#delBtn');
  if (db2) db2.onclick = async () => {
    const live = t.state === 'running' || t.state === 'queued' || t.state === 'awaiting_approval';
    if (!await ahConfirm(`删除这一轮（任务号 ${t.id}）的记录？\n${live ? '它还没结束，会先被取消。\n' : ''}`
      + '事件 / 指标 / 审批记录与运行档案目录会一起删除，不可恢复。\n工作区里 Agent 已经改过的代码不会被回滚（要撤销请用 git）。',
      { title: '删除任务记录', danger: true, ok: '删除' })) return;
    db2.disabled = true;
    const r = await jdel('/api/tasks/' + t.id, riskHdr('tasks.delete'));
    if (!isCurrent()) return;
    if (r.error) { db2.disabled = false; db2.textContent = '删除失败：' + r.error; return; }
    if (es) { es.close(); es = null; }
    selId = null; currentTask = null;
    $('#detail').innerHTML = '<div class="muted">这一轮（任务号 ' + esc(t.id) + '）已删除，清掉 ' + (r.deleted || 0) + ' 条记录</div>';
    $('#detailTitle').textContent = '这一轮的过程';
    await refreshTasks();
    if (my === taskSeq && !selId) refreshHeader();
  };

  renderPane(t, paneCmp);
  if (es) es.close();
  const tl = $('#tl');
  if (tl) {
    tl.dataset.tid = id;                    // 时间线里「本次带的图」缩略图要靠它拼档案地址（第八十批）
    tl.__buf = null;                        // 每次重开详情都从干净状态开始合并
    liveSt = null;                            // 回放阶段不计数，计数从下面的 liveFromTask 之后开始
    tlReset(tl);
    tlReplay(tl, t.events || []);
    // 这里不折叠：已经跑完的一轮就该从第 1 步顺着读，折叠是给「还在长」的直播用的
    // （折叠只发生在 tlFlush 里，也就是只有新事件推进来时才收）。
    if (!tl.__wired) {
      tl.__wired = true;
      // 「要不要跟到底」只在真发生滚动的那一刻判断：那时布局刚算完，读几何不花钱。
      // 原来每条事件都读一次 scrollHeight 来决定跟不跟，就是这一读把刚写脏的整棵时间线当场强制布局
      // （实测 164.5ms/帧，第 8 轮因此把主线程占死 52 秒）。
      tl.addEventListener('scroll', () => {
        if (tlBatch.tl === tl) tlBatch.stick = tl.scrollHeight - tl.scrollTop - tl.clientHeight < 60;
      }, { passive: true });
    }
    liveFromTask(t, t.events);
    const lastSeq = (t.events || []).reduce((m, e) => Math.max(m, e.seq || 0), 0);
    tl.__seq = lastSeq; tl.__more = 0;
    // 打开这一轮的过程先落在开始行；只有还在跑的才跟到最新一步。
    const running = ['running', 'queued', 'awaiting_approval'].includes(t.state);
    tlBatch.stick = running;
    tl.scrollTop = running ? tl.scrollHeight : 0;
    // 已经结束的轮次不再挂实时流（第九十二批，用户实报「越来越卡」）：以前这里不管跑没跑完都从
    // 第 500 条之后开流，流那边把剩下的全部按 200 条一批推过来——一条 4889 事件的轮次点开后
    // 要在二十多秒里被推二十几批、每批重画一次，同时后台每 0.8 秒查三次库；而它早就跑完了，
    // 没有任何「直播」可看。现在改成末尾一个「后面还有 N 步」，点一次取 500 条（tlMorePaint）。
    if (!running) { tlMorePaint(tl, t); }
    else {
    const stream = es = new EventSource(hubStreamUrl('/api/tasks/' + id + '/stream?after=' + lastSeq));
    // 订阅名单就从那张中文事件表派生（EV_LIVE）：以前这里手写了一份名单，
    // 后来新增的 channel_ready／progress（还有 project_brief、worktree 那几条）没补进来，
    // 结果是"回放时看得见、直播时收不到"——正在跑的任务恰恰最需要这两条，界面就成了开盲盒。
    EV_LIVE.forEach(name => {
      stream.addEventListener(name, (ev) => {
        if (!isCurrent() || es !== stream) return;
        if (name === 'done') {
          stream.close();
          if (tlBatch.timer) tlFlush();      // 排队里剩下的先画完，别让最后几步卡在队列里看不见
          // done 只说"这一路推完了"，终态仍以列表里那条为准：万一最后那条 status 没赶上，
          // 也能在这里把恒显条翻成终态，不会一直挂着「执行中」。
          refreshTasks().then(() => {
            if (!isCurrent()) return;
            const f = (allTasks || []).find(x => x.id === t.id);
            if (f && liveSt && f.state !== liveSt.state) { liveSt.state = f.state; paintLive(); }
          });
          refreshHeader(); if (view === 'metrics') refreshMetrics(); return;
        }
        let e; try { e = JSON.parse(ev.data); } catch { return; }
        pushEvent(tl, e);                    // 一帧一批：跟到底的几何判断也挪到批尾，每批最多读一次
      });
    });
    }
  } else if (tlBatch.timer) {
    // 翻到「改动文件」这类页签会把 #tl 整个换掉：排着队的事件别再画进那个游离节点
    clearTimeout(tlBatch.timer); tlBatch.timer = 0; tlBatch.tl = null; tlBatch.q = [];
  }
  // 合并成一页后，详情就在对话下面：只有它真在屏幕外时才滚过去，
  // 否则在页签间来回切会把画面甩下去。
  // 而且只认「用户点名要看这一轮」：点左边一条会话时，openSession 会自动把详情落到这条会话
  // 最近的一轮上（fresh 为假），那时滚到页尾等于把画面从对话区拽走——实测点一下会话
  // .main.scrollTop 0→927、详情顶边从视口外进到 122px，用户反馈的「总是定位到最下面」就是它。
  if (fresh && view === 'sessions') {
    const d = $('#detail');
    if (d) {
      const b = d.getBoundingClientRect();
      if (b.top < 0 || b.bottom > window.innerHeight) d.scrollIntoView({ block: 'start', behavior: 'smooth' });
    }
  }
}

function renderPane(t, paneCmp) {
  const pane = $('#pane');
  if (openTab === 'tl') {
    pane.innerHTML = '<div class="livebar" id="liveBar"></div><div class="timeline" id="tl"></div>';
  } else if (openTab === 'files') {
    renderFiles(t, pane);
  } else if (openTab === 'metrics') {
    const m = t.metrics || {};
    // 通道自报但没有专用列的口径存在 metrics.extra 里（一份 JSON）。
    // 之前它们写进 sink 后被逐字段丢弃，界面读成 None——现在摊平成普通行一起显示。
    let extra = {}, extraBad = false;
    try { extra = m.extra ? JSON.parse(m.extra) : {}; } catch (e) { extra = {}; extraBad = true; }
    const mm = Object.assign({}, m, extra);
    // 这一列一律恒显：缺值写「未采集」而不是整行删掉。删行读起来像「这一项是 0」，
    // 但库里 NULL 的意思是「这个通道根本没报这一项」，两者不能混（升级前的老任务全是 NULL）。
    const ORDER = ['state','agent_id','model','error_kind','queue_wait_ms','run_ms','first_output_ms',
      'approval_wait_ms','tokens_in','tokens_out','tokens_cache','cost_usd',
      'tool_calls','tool_ok','tool_fail','frames','events','stdout_bytes','stderr_bytes',
      'exit_code','http_status','gateway_attempts','allow_write',
      // 通道自报口径（存在 metrics.extra 里）：执行器看「校验过几轮」，平台 Agent 看「几轮循环／跑了几条命令」，
      // files_written 是 ACP／执行器／平台 Agent 共用的跨通道键（谁把文件写到盘上谁 +1）
      'writer_rounds','files_written','agent_rounds','agent_commands'];
    // 通道以后自报任何新口径，不用改这里也能显示出来（没有中文标签就原样显示键名）
    for (const k of Object.keys(extra)) if (!ORDER.includes(k)) ORDER.push(k);
    const shown = ORDER.filter(k => k in mm);
    const fmtMet = (k, v) => {
      if (v === 'null') v = null;   // 老口径把 null 拼成了字面量字符串入库，读回来要还原成「没有」
      if (k === 'allow_write') return v == null ? null : (Number(v) ? '允许改文件' : '只读');
      if (k === 'cost_usd') return v == null ? null : fmtCost(Number(v));
      if (k === 'exit_code' || k === 'http_status') return v == null ? null : String(v);
      // 通道自报的两个口径单独成形：一个是标记位（有值＝这一家自己报的 0），一个是比例（0.37 → 37%）。
      if (k === 'tokens_reported_zero') return v == null || Number(v) === 0 ? null : '是（它自己回包里就是 0）';
      if (k === 'context_usage_ratio') return v == null || v === '' || Number(v) === 0
        ? null : (Number(v) * 100).toFixed(1).replace(/\.0$/, '') + '%（通道自报）';
      if (/_ms$/.test(k)) return v == null ? null : fmtMs(Number(v));
      if (/_bytes$/.test(k)) return v == null ? null : fmtSize(Number(v));
      // 缺值一律交回 null 让 NULL_WHY 说话：这里若直接调 fmtTok(null) 会印出「未采到」三个字，
      // 把「这一家没回报用量帧」和「跑在分档采集上线之前」两种理由都糊掉了。
      if (/^tokens_/.test(k)) return v == null ? null : fmtTok(Number(v));
      return v == null || v === '' ? null : String(v);
    };
    // 「没有值」分两种：这条任务本来就没有这件事（比如没失败就没有失败分类），
    // 和这个通道压根不报这一项（比如网关通道没有工具帧）。文案要分开说，不能一律写成未采集。
    const NULL_WHY = { error_kind:'没有（这条任务没有报错分类）', state:'没有（还没落过终态）',
      model:'未采集：通道没回报模型名', tokens_cache:'未采集：通道没回报缓存字段',
      tokens_in: '未采集：这一家没回报用量帧（也可能是这条任务跑在分档采集上线之前）——两种都不是 0',
      tokens_out: '未采集：这一家没回报用量帧（也可能是这条任务跑在分档采集上线之前）——两种都不是 0',
      cost_usd: '未采集：这一家没回报用量帧（也可能是这条任务跑在分档采集上线之前）——不是免费',
      tool_calls:'未采集：这个通道不回报工具帧', tool_ok:'未采集：这个通道不回报工具帧',
      tool_fail:'未采集：这个通道不回报工具帧', tools:'未采集：这个通道不回报工具帧',
      allow_write:'未采集：指标行早于写权限分级' };
    const rows = shown.map(k => {
      const txt = fmtMet(k, mm[k]);
      return `<tr><td>${MET_ZH[k] || k}</td>` +
        (txt == null ? `<td class="muted">${esc(NULL_WHY[k] || '未采集')}</td>` : `<td>${esc(txt)}</td>`) + '</tr>';
    }).join('');
    let toolTab = '';
    try {
      const to = m.tools ? JSON.parse(m.tools) : null;
      const names = to ? Object.keys(to) : [];
      if (names.length) toolTab = `<h3 style="font-size:14px">这一轮每个工具用了多少次</h3>
        <table class="mt"><tr><th>工具</th><th>发起</th><th>成功</th><th>失败</th></tr>` +
        names.map(n => `<tr><td>${esc(n)}</td><td>${to[n][0]}</td><td>${to[n][1]}</td>` +
          `<td${to[n][2] ? ' class="err"' : ''}>${to[n][2]}</td></tr>`).join('') + '</table>' +
        '<div class="hint">成功/失败只数终态回执（completed / failed），中间态一条不算；' +
        '发起数与回执数对不上时说明通道断了，以发起数为准。</div>';
    } catch (e) { toolTab = '<div class="hint err">每工具明细读不出来（JSON 解析失败）。</div>'; }
    pane.innerHTML = `<div class="box info"><b>运行指标（metrics 表，runtime/data/agenthub.db）</b>
        这里是从落盘指标直接读的，不必重跑任务也能对账。</div>
      ${t.metrics ? `<div class="kv"><span class="k">token</span><span class="v">${tokenPhrase(t)}` +
        `${mm.tokens_cache == null ? '' : ' / 缓存命中 ' + fmtTok(Number(mm.tokens_cache))}` +
        `${mm.context_usage_ratio ? ' · 上下文占用 ' + (Number(mm.context_usage_ratio) * 100).toFixed(1).replace(/\.0$/, '') + '%（通道自报）' : ''} · 成本 ${
          mm.cost_usd == null ? '未采集' : fmtCost(t.costUsd)}</span></div>` : ''}
      <table class="mt"><tr><th>指标</th><th>值</th></tr>${rows || '<tr><td colspan="2" class="muted">这条任务没有指标（早于 v0.2 的任务不回填）</td></tr>'}</table>
      ${toolTab}
      ${extraBad ? '<div class="hint err">通道自报口径（metrics.extra）读不出来：JSON 解析失败，下面这些行不含它。</div>' : ''}
      ${m.model ? '' : '<div class="hint">「实际使用的模型」未采集：这条任务跑时通道没回报模型名（点名要用的模型在「过程」页的模型设定里）。</div>'}`;
  } else if (openTab === 'archive') {
    const a = t.archive;
    if (!a) { pane.innerHTML = '<div class="muted">这个任务没有运行档案目录（可能是赛马父任务，或档案被关闭）。</div>'; return; }
    pane.innerHTML = `<div class="box info"><b>运行档案目录</b>${esc(a.dir)}
        —— argv.txt 是真实命令行与工作目录，prompt.txt 是发给 Agent 的原文，stdout/stderr 是子进程原始输出，
        frames.jsonl 是协议帧，events.jsonl 与界面时间线同构，result.txt 是终稿，meta.json 是指标快照。</div>
      <table class="mt"><tr><th>文件</th><th>字节</th></tr>
      ${a.files.map(f => `<tr><td>${esc(f.name)}</td><td>${f.bytes}</td></tr>`).join('')}</table>
      ${t.patch ? `<h3 style="font-size:14px">交付物 diff</h3>
      <div class="row applyrow">
        <button class="primary" id="applyBtn" title="只做 git apply --check 预检：一个字都不写，先回答「这份改动现在还能不能干净落回工作区」">预检：能不能干净落地</button>
        <button id="applyGo" hidden title="真的要写了：git apply 这份 patch，只碰 diff 里列出的文件，不 add、不 commit">确认写入工作区</button>
        <button class="ghost" id="revertBtn" title="把这一轮的全部改动一次性退回：git apply --reverse 这份 patch（先预演，一个字节都不写）。已纳管文件恢复到改动前，这一轮新建的未纳管文件会被删除；已提交过的 commit 不碰；这一轮之后又被改过的文件会让预演失败并逐条说明">整轮回退…</button>
        <button class="primary" id="revertGo" hidden title="真的要退了：git apply --reverse 这份 patch，只碰 diff 里列出的文件；git 是原子的，退不动就整仓不动">确认回退这一轮</button>
        <span class="muted" id="applyMsg">落地＝把上面这份 diff 用 <code>git apply</code> 写回工作目录，之后要不要提交由你自己的 git 决定。</span>
      </div>
      <div id="applyOut"></div>
      <div class="patchwrap" data-mdcopy-host><div class="patchbar"><span class="l">diff</span>`
      + `<button class="ghost mini" data-mdcopy title="复制下面这份 patch 的原文，自己拿去 git apply --check 或贴给同事看">复制</button></div>
      <pre class="patch">${esc(t.patch)}</pre></div>` : ''}`;
    if (t.patch) wireApply(t.id);
    if (t.patch) wireRevert(t.id);
  } else {
    pane.innerHTML = paneCmp;
  }
}

/* ================= 改动文件：把 diff 交付物拆成「文件列表 + 左右并排对比」 ================= */
// 读的是这条任务自己生成的 patch，不去读工作目录的实时内容：patch 记的是「这次改了什么」，
// 而目录之后可能又被你自己动过，读实时文件会把两件事混成一件，也就说不清这条任务改了哪几行。
const DKIND = { added: '新增', deleted: '删除', renamed: '改名', modified: '改动' };
/** 改动文件这一页的整屏口径：屏上只留一句短的，长文挂悬停——口径不许被收走，但也不许占屏。 */
const FILES_KOU = '左边＝改前、右边＝改后，行号取自这条任务的 diff；每个文件展开后都能「打开全文对比」看整份文件的左右两栏'
  + '（改动行底色、行内变了的那几个字再加一层高亮）；要落回目录请用「运行档案」页签里的「预检 → 确认写入」（预检一个字都不写）。'
  + '文件名颜色＝它此刻在版本库里的状态（与右侧「文件」抽屉同一套：蓝＝有修改未提交、绿＝已加入待提交、橙虚线＝还没纳入版本管理、'
  + '红＝删除/冲突、紫＝改名、灰＝和已提交版本一致），跟行首「新增／改动」那个药丸各说一件事；橙虚线的那些要先点「加入 VCS」才轮得到提交。';
/** 「改动文件」面板里的勾选条：勾选状态存在 taskSel 里，面板重绘后按它恢复，不在 DOM 上存状态。
    右边那行「磁盘状态」是恒显汇总（几个还没纳入 / 几个待提交 / 几个这一步轮不到），
    数的是后端实问 git/svn 的结果，不是 patch 的「新增/改动」——patch 说这一轮动过它，状态说版本库认不认得它。 */
function taskSelBarHtml(taskId, files) {
  const n = (taskSel.get(taskId) || new Map()).size;
  const list = files || [];
  const addN = list.filter(f => f.vcsBucket === 'add').length;
  const comN = list.filter(f => f.vcsBucket === 'commit').length;
  const otherN = list.length - addN - comN;
  const stat = list.length
    ? `磁盘状态（${list.length} 个文件）：${addN} 还没纳入 · ${comN} 待提交 · ${otherN} 这一步轮不到`
    : '';
  const statTip = list.length
    ? `磁盘状态：${addN} 个还没加入版本管理 · ${comN} 个待提交 · ${otherN} 个这一步轮不到`
      + '（和已提交版本一致 / 不在仓库里 / 问不到）。数的是后端实问 git/svn 的结果，不是 patch 的「新增／改动」。'
    : '';
  return `<div class="vcsbar" id="taskSelBar" data-task="${escA(taskId)}">
      <span class="muted small" id="taskSelCount">已勾选 ${n} 个</span>
      <a class="tlink" href="#" data-vcs-act="task-all" data-task="${escA(taskId)}"
        title="把这条任务的主线改动全部勾上（IDE/工具目录那一组不参与，与下面的折叠口径一致）">全选主线</a>
      <a class="tlink" href="#" data-vcs-act="task-clear" data-task="${escA(taskId)}"
        title="清空这条任务的勾选（不影响文件树里那一份）">清空</a>
      <button class="ghost mini" id="taskAdd" data-vcs-act="add-task" data-task="${escA(taskId)}"
        ${n ? '' : 'disabled'} title="打开版本操作这一层：①加入 VCS 只把勾选里还没纳入版本管理的文件登记进 git / svn，不提交、不推送">加入 VCS…</button>
      <button class="primary mini" id="taskCommit" data-vcs-act="commit-task" data-task="${escA(taskId)}"
        ${n ? '' : 'disabled'} title="打开版本操作这一层：②提交（每个仓库一次）／③提交并推送；提交的是磁盘现在的内容，还没加入 VCS 的不会被顺手 add。提交的是这些文件现在的磁盘内容，与这条任务的 diff 可能不同；推送只推到分支自己配置的上游。">提交 / 推送…</button>
      <span class="muted small" title="${escA(statTip)}">${esc(stat)}</span>
    </div>${taskOpNoteHtml(taskId)}`;
}
/** 单文件「加入 VCS」那条就地报的结果：留在勾选条下面，重绘面板也还在，直到下一个动作覆盖它。
    只报这一条命令的原话，不猜成功与否——成功与否看后端回的 ok，状态色会跟着重问一次。 */
const taskOpNote = new Map();
function taskOpNoteHtml(taskId) {
  const t = taskOpNote.get(taskId);
  if (!t) return '';
  return `<div class="box ${t.ok ? 'ok' : 'err'}" style="margin-top:6px"><b>${t.ok ? '已加入版本管理' : '没加入版本管理'}</b>
      <div class="muted small">${esc(t.text || '（后端没给原因）')}</div></div>`;
}
/** 只登记这一个文件（git add / svn add --parents）：跑完把这份清单与文件树都重问一次，颜色和状态跟着变。 */
async function addOneFile(taskId, abs) {
  if (!abs) return;
  let r;
  try { r = await jpost('/api/vcs/add', { paths: [abs] }, riskHdr('vcs.add')); }
  catch (e) { r = { error: '请求失败：' + (e && e.message || e) }; }
  const groups = (r && r.groups) || [];
  let text, ok = false;
  if (r && r.error) text = r.error;
  else if (!groups.length) text = '后端没回任何仓库的结果（这一步可能没执行）';
  else {
    const g = groups[0];
    ok = !!g.ok;
    const blocked = (g.blocked || []).map(b => (b.rel || '') + '：' + (b.reason || '没给原因')).join('；');
    text = [ (g.repoName || g.repo || '?') + '（' + (g.kind || '?') + '）',
      (g.done || []).length ? '登记了 ' + g.done.length + ' 个：' + g.done.map(p => String(p).split(/[\\/]/).pop()).join('、') : '',
      blocked ? '轮不到的：' + blocked : '', ok ? (g.out || '（命令没有输出）') : (g.err || g.out || '（命令没有输出，也没有报错）')
    ].filter(Boolean).join(' · ');
  }
  taskOpNote.set(taskId, { ok, text });
  await fsInvalidate();
}

async function renderFiles(t, pane) {
  if (!t || !pane || !document.body.contains(pane) || currentTask !== t || openTab !== 'files') return;
  const my = ++filesRenderSeq, epoch = filesCacheEpoch;
  const stillCurrent = () => my === filesRenderSeq && epoch === filesCacheEpoch
    && document.body.contains(pane) && currentTask === t && openTab === 'files';
  let r = filesCache.get(t.id);
  if (!r) {
    pane.innerHTML = '<div class="muted">正在把这条任务的 diff 拆成对比视图…</div>';
    try { r = await jget('/api/tasks/' + encodeURIComponent(t.id) + '/files'); }
    catch (e) { if (stillCurrent()) pane.innerHTML = '<div class="err">读取失败：' + esc(e.message) + '</div>'; return; }
    if (!stillCurrent()) return;
    if (r.error) { pane.innerHTML = '<div class="err">' + esc(r.error) + '</div>'; return; }
    if (r.files && r.files.length) filesCache.set(t.id, r);
  }
  // 等接口这段时间里可能已经切到别的任务／页签，或磁盘刚又变过一次：旧回包既不写 DOM 也不写缓存。
  if (!stillCurrent()) return;
  const files = r.files || [];
  if (!files.length) {
    pane.innerHTML = `<div class="box warn"><b>这条任务没有可对比的改动</b>${esc(r.note || '没有文件改动。')}
      ${reposNote(r)}
      <div class="muted small">工作目录：${esc(r.workdir || '（未给目录）')} · 状态：${ST_ZH[r.state] || esc(r.state || '—')}</div></div>`;
    return;
  }
  const totA = files.reduce((s, f) => s + (f.adds || 0), 0);
  const totD = files.reduce((s, f) => s + (f.dels || 0), 0);
  // 显示口径：主线改动摊开，IDE／工具目录（.idea/、*.iml、target/ 等）那一组默认收起。
  // 只是收起，不是删掉——patch、预检、确认写入都照旧包含它们，展开入口一直留着（后端 generated 的判据见 PatchView）。
  // 「是不是这一轮动的」不归这里判：那是采集时的时间窗判的，筛掉的个数走「采集说明」那行（见 Git.Window）。
  const idx = new Map(files.map((f, i) => [f, i]));
  const main = [], tool = [];
  files.forEach(f => (f.generated ? tool : main).push(f));
  const tA = tool.reduce((s, f) => s + (f.adds || 0), 0), tD = tool.reduce((s, f) => s + (f.dels || 0), 0);
  const row = f => fileDiff(f, idx.get(f), t.id, r.repos, r.workdir);
  pane.innerHTML = `<div class="box info"><b>这次共动了 ${files.length} 个文件（+${totA} / −${totD} 行）</b>
      ${tool.length ? `<span class="pill quota" title="这些路径在 .idea/、*.iml、target/ 之类的目录里：它们确实是这一轮动过的（没动过的旧文件在采集时就被时间窗筛掉了），但多半是 IDE 顺手存盘的，不是你要改的项目文件，所以默认收起。展开可以看，预检与写入仍然包含它们">主线 ${main.length} 个 · 另有 ${tool.length} 个 IDE/工具目录里的文件</span>` : ''}
      工作目录 ${esc(r.workdir || '（未给目录）')}
      ${r.truncated ? '<span class="pill write">patch 过长，只解析了前一部分</span>' : ''}
      · <a class="tlink" href="#" id="dsAll" title="下面还有没展开的文件就一次全展开，已经全展开就一次收起">全部展开</a>
      ${reposNote(r)}
      ${taskSelBarHtml(t.id, files)}
      ${patchHonesty(r)}
      <div class="muted small" title="${escA(FILES_KOU)}">左边＝改前、右边＝改后；文件名颜色＝它此刻在版本库里的状态（悬停看全文口径）</div></div>
      ${main.length ? main.map(row).join('')
        : `<div class="muted small" style="padding:6px 2px">这条任务在主线文件里没有改动${tool.length ? '——下面那一组全在 IDE/工具目录里' : ''}。</div>`}
      ${tool.length ? `<details class="dnoise"><summary>另有 ${tool.length} 个 IDE／工具目录里的文件（+${tA} / −${tD} 行）· 点开看</summary>
        <div class="muted small" style="padding:4px 2px">这一组每一个都确实是本轮动过的（修改时间不在本轮之内的旧文件，采集时就按时间窗筛掉了，上面「采集说明」报了筛掉几个）。
          但它们多半是 IDE 顺手存盘的（.idea/workspace.xml 一开 IDE 就自己写一遍），不是你要看的项目改动。
          收起只是不让它们埋掉主线改动，「预检 → 确认写入」仍然一个字不少地包含它们。</div>
        ${tool.map(row).join('')}</details>` : ''}`;
  const first = $('#pane .dfile');
  if (first) first.open = true;
  taskApplySel(t.id);                 // 面板重绘后按 taskSel 恢复勾选（状态不在 DOM 上）
  const all = $('#dsAll');
  const groups = () => $$('#pane details.dnoise');
  const syncAll = () => {
    const ds = $$('#pane .dfile');
    // 文字必须跟着真状态走：默认已展开第一个文件，只有一个文件时整份清单本来就是全展开的，
    // 这时还写着「全部展开」，点下去变成全收起（实测 t-eb2bdc7e 抓到）。
    if (all) all.textContent = ds.length && ds.every(x => x.open) ? '全部收起' : '全部展开';
  };
  syncAll();
  if (all) all.onclick = (e) => {
    e.preventDefault();
    const ds = $$('#pane .dfile');
    // 开关要看整份清单，不能只盯第一个：默认只展开第一个文件时，第一个永远是开着的，
    // 拿 ds[0].open 反推就会把「全部展开」那一下点成"全收起"（实测 U23 抓到）。
    const open = !ds.every(x => x.open);
    ds.forEach(x => { x.open = open; });
    groups().forEach(x => { x.open = open; });   // 「全部展开」也要把收起的那一组打开，否则名不副实
    syncAll();
  };
  groups().forEach(g => g.ontoggle = syncAll);
}

/* 交付物里这份改动归哪个仓库、跟哪个基线比——恒显，不靠悬停。
   「没有文件对比」这件事在过去只有一句话（非 git 目录不出 diff），现在要说清是哪一种：
   有仓库有基线 / 有仓库但没提交过 / 压根没进版本管理（跟平台的写前底本比）。 */
function reposNote(r) {
  const repos = r.repos || [];
  const notes = r.notes || [];
  if (!repos.length && !notes.length) return '';
  const pills = repos.map(x => {
    const none = x.kind === 'none';
    const who = none ? '' : (x.above ? '上层仓库' : x.rel === '.' ? '本目录' : x.rel);
    return `<span class="pill ${none ? 'quota' : 'free'}" title="${esc((x.root || '（没记下目录）')
      + '　·　改前取自：' + (x.label || '未记下'))}">${esc(who ? who + ' · ' + (x.label || x.kind) : (x.label || '没进版本管理'))}</span>`;
  });
  // 采集说明可能很长（一个仓库一段），屏上只留一颗带条数的药丸，全文挂悬停：
  // 说明不占屏，但没被收走——「有几条」恒显，鼠标一停就能看全文。
  if (notes.length) {
    pills.push(`<span class="pill quota" title="${escA(notes.join('\n'))}">采集说明 · ${notes.length} 条</span>`);
  }
  return `<div class="row" style="flex-wrap:wrap;gap:5px;margin-top:6px">${pills.join('')}</div>`;
}
/* 老 patch 的诚实口径（判据来自后端 taskFiles，只读这份文件本身算出来的三个数）：
   修解码之前存的交付物，路径和正文里都烙着 U+FFFD。路径能按工作目录里的真文件名对回来，
   正文对不回来——那一份改前基线后来被 svn/git 更新了，重新取就是拿现在的版本冒充当时的版本。
   三件事分开说，绝不拿「路径修好了」盖住「正文还是坏的」，也不拿「没法修」说得像什么都没做。 */
function patchHonesty(r) {
  const bad = Number(r.patchBadPaths || 0), corrupt = Number(r.patchCorruptLines || 0);
  if (!r.patchRepaired && !bad && !corrupt) return '';
  const pills = [];
  if (r.patchRepaired) {
    pills.push(`<span class="pill free" title="${escA('这一份是修编码缺陷之前存的：文件路径已按工作目录里的真文件名逐段核对后对回来了'
      + '（只在名字唯一命中时才换，认不出的照原样留着）；原件备份在 patches/pre-repair/，patch 正文一个字都没改。')}">路径已回位</span>`);
  }
  if (bad) {
    pills.push(`<span class="pill quota" title="${escA('有 ' + bad + ' 行头部路径在工作目录里找不到唯一同名文件'
      + '（文件可能已被移走或改名），列表里仍显示成乱码——这些我没有猜。')}">${bad} 个文件路径没认出来</span>`);
  }
  if (corrupt) {
    pills.push(`<span class="pill write" title="${escA('正文里还有 ' + corrupt + ' 行是当时存坏的（显示为 ◆ 之类的乱码）。'
      + '那一份改前基线后来已经被版本库更新，救不回来了：把这一轮重新跑一遍才有干净正文。'
      + '全文对比仍然能打开，只是这几行读不出原样。')}">正文还有 ${corrupt} 行是坏的</span>`);
  }
  return `<div class="row" style="flex-wrap:wrap;gap:5px;margin-top:6px">${pills.join('')}</div>`;
}
/** patch 里的路径 → 它属于哪个仓库（按前缀最长匹配；没匹配上＝不在任何仓库里）。 */
function fileOwner(path, repos) {
  const p = path || '';
  let best = null, bestLen = -1;
  (repos || []).forEach(x => {
    if (x.kind === 'none') return;
    const rel = x.rel === '.' ? '' : x.rel;
    const hit = rel === '' || p.startsWith(rel + '/');
    if (hit && rel.length > bestLen) { best = x; bestLen = rel.length; }
  });
  return best;
}

/** 改动清单里每一份文件的磁盘版本状态（后端实问 git/svn 得来的 f.vcsStatus / vcsBucket / vcsReason）。
    它和行首那个「新增／改动」药丸各说一件事：那个说这一轮 diff 对它做了什么，这个说版本库此刻认不认得它。
    「未纳入」单独立一档并给「加入 VCS」入口——不先登记就提交不了，这一步过去是平台偷偷替用户做的，现在交回给用户点。 */
function fileVcsBits(f, taskId, abs) {
  const st = f.vcsStatus || '', bucket = f.vcsBucket || '', reason = f.vcsReason || '';
  if (bucket === 'add') {
    return `<span class="vst vcs-untracked" title="${escA('还没加入版本管理：要先点「加入 VCS」登记，之后才轮得到提交'
      + (reason ? '（' + reason + '）' : ''))}">未纳入</span>`
      + (abs ? `<a class="tlink" href="#" data-vcs-act="add-one" data-task="${escA(taskId)}" data-p="${escA(abs)}"
          title="只把这一个文件登记进 git / svn（本地 git add / svn add --parents）；不提交、不推送。登记完这一行会变成可提交">加入 VCS</a>` : '');
  }
  if (st) return `<span class="vst vcs-${escA(st)}" title="${escA((VST_ZH[st] || st) + (reason ? '：' + reason : ''))}">${esc(VST_SHORT[st] || '—')}</span>`;
  return `<span class="vst" title="${escA(reason || '问不到这一条的磁盘版本状态——问不到就不当成「没有改动」')}">状态未上报</span>`;
}

function fileDiff(f, i, taskId, repos, workdir) {
  const nm = f.oldPath && f.oldPath !== f.path ? f.oldPath + ' → ' + f.path : f.path;
  const own = fileOwner(f.path || f.oldPath, repos);
  const abs = joinAbs(workdir, f.path || f.oldPath);
  const on = abs && (taskSel.get(taskId) || new Map()).has(normAbs(abs));
  const st = f.vcsStatus && f.vcsBucket !== 'add' ? ' vcs-' + f.vcsStatus
    : f.vcsBucket === 'add' ? ' vcs-untracked' : '';
  const hs = (f.hunks || []).map(hunkSide).join('')
    || '<div class="muted" style="padding:8px">这个文件在 diff 里没有逐行内容（二进制改动、或只是改名/权限）。</div>';
  return `<details class="dfile" data-f="${i}">
      <summary>${abs ? `<span class="cpick ${on ? 'on' : ''}" role="checkbox" tabindex="0" aria-checked="${on}"
          data-vcs-act="pick" data-scope="task" data-task="${escA(taskId)}" data-p="${escA(abs)}"
          title="勾选这个文件，稍后可以和其他勾选的一起提交（提交的是它现在的磁盘内容）"></span>` : ''}<span class="pill">${DKIND[f.kind] || esc(f.kind || '?')}</span>
        <span class="fp${st}" title="${escA(nm + (f.vcsStatus || f.vcsReason ? '　·　磁盘状态：' + (VST_ZH[f.vcsStatus] || f.vcsStatus || '') + (f.vcsReason ? '（' + f.vcsReason + '）' : '') : ''))}">${esc(nm)}</span>
        ${fileVcsBits(f, taskId, abs)}
        ${own ? `<span class="pill free" title="${escA('这一份跟 ' + (own.label || own.kind) + ' 比'
          + (own.rel && own.rel !== '.' ? '（仓库 ' + own.rel + '）' : ''))}">按 ${esc(own.above ? '上层仓库' : own.rel === '.' ? '本目录' : own.rel)}</span>`
              : (repos || []).length ? `<span class="pill quota" title="这个路径不在采集到的任何一个 git/svn 仓库里：改前正文只能取平台写入之前留的那份底">没进版本管理 · 跟本轮改动前比</span>`
                : ''}
        <a class="tlink dfull" href="#" data-task="${escA(taskId)}" data-p="${escA(f.path)}"
           title="打开整份文件的左右两栏：改前从这条任务的基线版本取，改后按这条任务的 diff 重建，改动处高亮">打开全文对比</a>
        <span class="add">+${f.adds || 0}</span><span class="del">−${f.dels || 0}</span></summary>
      ${hs}</details>`;
}

/* ---------- 全文并排对比 ----------
   左＝改前（git 里这条任务基线那份正文），右＝改后（把 patch 的改动块打在改前上、在内存里重建出来）。
   两栏都不读工作目录：磁盘后来可能又被你自己动过，那是另一件事，接口只核对一次并用 diskDiffers 恒显出来。
   所以这里回答的始终是「这条任务当时把这份文件改成了什么」，跟「你现在手里有什么」分开。 */
const fdCtx = { seq: 0, meta: null, rows: [], dense: true, open: new Set(), pos: -1, mode: 'task', path: '', rev: '', from: '', pair: null };
/* ---------- 任意两文件对比（第五十九批） ----------
   两步走，零弹窗输入：右键一份文件「把这份记当左边」→ 再右键另一份，同一条菜单项变成「与刚记的那份比」。
   记的左份只在内存里（刷新页面就清），比完一次就清掉，不会赖着影响下一次。复用全文对比弹层（fdCtx.mode='two'），
   只读不写盘——两边都是盘上现读的，没有"哪一栏是基线"的说法。 */
let CMPA = null;   // {path, name}——「记当左边」的那一份
/* 任意两版选择（第六十批改）：提交历史弹层里行级勾选——每条提交一个版本，
   行上「左」「右」各记一版，底部「对比这两版」直接出精确对比。
   上一批的「文件清单里记为左版再找另一版」两步流退役：它跟「一次只展开一条提交」的交互打架
   （记完左版、点另一条提交时那条清单已经收了），用户实测「没法用」。 */
let HISTPAIR = { left: '', right: '' };
/** 「打开正文」只在 ws 那一档露出来：只有它的路径是工作目录里的绝对路径，能直接摊出正文；
    任务/提交两档的路径是相对路径或版本号口径，摊出来不是同一份东西，那就不摆这颗按钮。 */
function fdOpenSync() {
  const b = $('#fdOpen');
  if (b) b.hidden = fdCtx.mode !== 'ws';
}
async function openFullDiff(taskId, path) {
  const my = ++fdCtx.seq;
  fdCtx.mode = 'task';
  fdOpenSync();
  fdCtx.path = path; fdCtx.meta = null; fdCtx.rows = []; fdCtx.open = new Set(); fdCtx.pos = -1;
  fdCtx.from = '';      // 累计口径只属于提交档：换开任务/未提交对比时不留着上一个起点
  fdCtx.dense = $('#fdDense').checked;
  $('#fdTitle').textContent = '全文对比';
  $('#fdPath').textContent = path + '（读取中…）';
  $('#fdNote').hidden = true;
  $('#fdPos').textContent = '共 0 处改动';
  $('#fdPrev').disabled = true; $('#fdNext').disabled = true;
  $('#fdBody').innerHTML = '<div class="muted" style="padding:10px">正在从 git 取改前正文，并按这条任务的 diff 重建改后…</div>';
  showModal($('#fdModal'));
  let r;
  try { r = await jget('/api/tasks/' + encodeURIComponent(taskId) + '/files/full?path=' + encodeURIComponent(path)); }
  catch (e) { if (my === fdCtx.seq) fdFail('取全文失败：' + (e && e.message || e)); return; }
  if (my !== fdCtx.seq) return;                 // 这中间用户已经点开别的文件了，旧回包丢掉
  if (r.error) { fdFail(r.error + (r.filesNote ? '（' + r.filesNote + '）' : '')); return; }
  if (!r.rows || !r.rows.length) { fdFail(r.note || '这份文件没有可比对的正文。'); return; }
  fdCtx.meta = r; fdCtx.rows = r.rows;
  $('#fdPrev').disabled = false; $('#fdNext').disabled = false;
  fdPaint();
}
/**
 * 文件树里点开的「还没提交」对比：基线是仓库已提交版本（git HEAD / svn BASE），右边是磁盘当前内容。
 * 与任务交付物无关——这里回答的是「你现在手里这份和仓库里那份差在哪」。
 */
async function openWsDiff(path) {
  const my = ++fdCtx.seq;
  fdCtx.mode = 'ws';
  fdOpenSync();
  fdCtx.path = path; fdCtx.meta = null; fdCtx.rows = []; fdCtx.open = new Set(); fdCtx.pos = -1;
  fdCtx.from = '';      // 累计口径只属于提交档：换开任务/未提交对比时不留着上一个起点
  fdCtx.pair = null;    // 「任意两版」的记号也只属于那一次对比（第六十批）
  fdCtx.dense = $('#fdDense').checked;
  $('#fdTitle').textContent = '未提交对比';
  $('#fdPath').textContent = path + '（读取中…）';
  $('#fdNote').hidden = true;
  $('#fdPos').textContent = '共 0 处改动';
  $('#fdPrev').disabled = true; $('#fdNext').disabled = true;
  $('#fdBody').innerHTML = '<div class="muted" style="padding:10px">正在取这个文件在已提交版本里的正文，并与工作目录当前内容对比…</div>';
  showModal($('#fdModal'));
  let r;
  try { r = await jget('/api/fs/diff?path=' + encodeURIComponent(path)); }
  catch (e) { if (my === fdCtx.seq) fdFail('取改动失败：' + (e && e.message || e)); return; }
  if (my !== fdCtx.seq) return;
  if (r.error) { fdFail(r.error); return; }
  fdCtx.meta = r;
  if (r.rows && r.rows.length) {
    fdCtx.rows = r.rows;
    $('#fdPrev').disabled = false; $('#fdNext').disabled = false;
    fdPaint();
    return;
  }
  if (r.hunks && r.hunks.length) { fdPaintHunks(r); return; }
  fdFail(r.note || '这个文件没有可看的改动。');
}
/**
 * 历史弹屏里点开一个文件：这次提交把它改成了什么。
 * 左＝上一版（git rev^ / svn r(rev-1)），右＝这次提交之后；两边都按版本号从版本库取，不读工作目录。
 * 所以这里回答的是「这次提交当时改了什么」，与「你现在手里有什么」「哪条任务改的」都不混在一起。
 *
 * 给了 from（汇总档点进来时带的「最早那次命中」）＝累计口径：左＝from 之前那一版，右＝rev 这一版，
 * 中间反复提交的改动合成一份。不传 from 时与原来完全一致。
 */
async function openCommitDiff(rev, absPath, rel, from) {
  if (!rev || !absPath) return;
  const my = ++fdCtx.seq;
  fdCtx.mode = 'commit';
  fdOpenSync();
  fdCtx.rev = rev;
  fdCtx.from = from || '';
  fdCtx.pair = null;    // 普通单版/累计对比不带「任意两版」记号（第六十批）
  fdCtx.path = absPath; fdCtx.meta = null; fdCtx.rows = []; fdCtx.open = new Set(); fdCtx.pos = -1;
  fdCtx.dense = $('#fdDense').checked;
  $('#fdTitle').textContent = from ? '累计改动 ' + from + ' → ' + rev : '提交 ' + rev + ' 的文件对比';
  $('#fdPath').textContent = (rel || absPath) + '（读取中…）';
  $('#fdNote').hidden = true;
  $('#fdPos').textContent = '共 0 处改动';
  $('#fdPrev').disabled = true; $('#fdNext').disabled = true;
  $('#fdBody').innerHTML = '<div class="muted" style="padding:10px">正在按版本号取这个文件的上一版与这一版…</div>';
  showModal($('#fdModal'));
  let r;
  try {
    r = await jget('/api/vcs/commit/diff?rev=' + encodeURIComponent(rev) + '&path=' + encodeURIComponent(absPath)
      + (from ? '&from=' + encodeURIComponent(from) : ''));
  } catch (e) { if (my === fdCtx.seq) fdFail('取对比失败：' + (e && e.message || e)); return; }
  if (my !== fdCtx.seq) return;
  if (r.error) { fdFail(r.error + (r.notes && r.notes.length ? '（' + r.notes.join('；') + '）' : '')); return; }
  fdCtx.meta = r;
  if (r.rows && r.rows.length) {
    fdCtx.rows = r.rows;
    $('#fdPrev').disabled = false; $('#fdNext').disabled = false;
    fdPaint();
    return;
  }
  if (r.hunks && r.hunks.length) { fdPaintHunks(r); return; }
  fdFail(r.note || '这次提交里这个文件没有可看的改动。');
}
/**
 * 同一文件的任意两版精确对比（第六十批）：左＝「记为左版」记下的那一版，右＝这次点的另一版。
 * 走后端 exact=true：git diff A B / svn diff -r A:B——左端就是 A 版本身，不是 A 的上一版
 * （累计档 from^ 的语义在这里会说谎：A 版自己的改动会被算进左边）。两边都按版本号从版本库取，不读工作目录。
 */
async function openPairDiff(leftRev, rightRev, absPath, rel) {
  if (!leftRev || !rightRev || !absPath) return;
  const sh = s => String(s).length > 9 ? String(s).slice(0, 9) + '…' : String(s);
  const my = ++fdCtx.seq;
  fdCtx.mode = 'commit';
  fdCtx.pair = { left: leftRev, right: rightRev };
  fdCtx.rev = rightRev;
  fdCtx.from = leftRev;
  fdCtx.path = absPath; fdCtx.meta = null; fdCtx.rows = []; fdCtx.open = new Set(); fdCtx.pos = -1;
  fdCtx.dense = $('#fdDense').checked;
  $('#fdTitle').textContent = '版本对比 ' + sh(leftRev) + ' ↔ ' + sh(rightRev);
  $('#fdPath').textContent = (rel || absPath) + '（读取中…）';
  $('#fdNote').hidden = true;
  $('#fdPos').textContent = '共 0 处改动';
  $('#fdPrev').disabled = true; $('#fdNext').disabled = true;
  $('#fdBody').innerHTML = '<div class="muted" style="padding:10px">正在按版本号取这两版的正文并对比…</div>';
  showModal($('#fdModal'));
  let r;
  try {
    r = await jget('/api/vcs/commit/diff?rev=' + encodeURIComponent(rightRev) + '&path=' + encodeURIComponent(absPath)
      + '&from=' + encodeURIComponent(leftRev) + '&exact=true');
  } catch (e) { if (my === fdCtx.seq) fdFail('取对比失败：' + (e && e.message || e)); return; }
  if (my !== fdCtx.seq) return;
  if (r.error) { fdFail(r.error + (r.notes && r.notes.length ? '（' + r.notes.join('；') + '）' : '')); return; }
  fdCtx.meta = r;
  if (r.rows && r.rows.length) {
    fdCtx.rows = r.rows;
    $('#fdPrev').disabled = false; $('#fdNext').disabled = false;
    fdPaint();
    return;
  }
  if (r.hunks && r.hunks.length) { fdPaintHunks(r); return; }
  fdFail(r.note || '这两版之间没有可看的改动。');
}
/**
 * 任意两文件对比（第五十九批）：左＝CMPA 记下的那份，右＝这次右键的那份。
 * 后端两份都过读取围栏、.class 走反编译产物，行号两侧各自从 1 编；形状与 /api/fs/diff 一致，
 * 所以 fdPaint 那一套（导航、行内高亮、密度切换）全部照用。这一档只读：fdDiskSide 对 mode='two' 回空 side。
 */
async function openTwoDiff(aPath, bPath) {
  const my = ++fdCtx.seq;
  fdCtx.mode = 'two';
  fdCtx.two = { a: aPath, b: bPath };
  fdCtx.pair = null;
  fdOpenSync();
  fdCtx.path = aPath + ' ↔ ' + bPath;
  fdCtx.meta = null; fdCtx.rows = []; fdCtx.open = new Set(); fdCtx.pos = -1;
  fdCtx.from = ''; fdCtx.rev = '';
  fdCtx.dense = $('#fdDense').checked;
  $('#fdTitle').textContent = '两文件对比';
  $('#fdPath').textContent = aPath + ' ↔ ' + bPath + '（读取中…）';
  $('#fdNote').hidden = true;
  $('#fdPos').textContent = '共 0 处改动';
  $('#fdPrev').disabled = true; $('#fdNext').disabled = true;
  $('#fdBody').innerHTML = '<div class="muted" style="padding:10px">正在读两份文件并逐行对比…</div>';
  showModal($('#fdModal'));
  let r;
  try { r = await jpost('/api/fs/compare-two', { a: aPath, b: bPath }); }
  catch (e) { if (my === fdCtx.seq) fdFail('取对比失败：' + (e && e.message || e)); return; }
  if (my !== fdCtx.seq) return;
  if (r.error) { fdFail(r.error); return; }
  fdCtx.meta = r;
  if (!r.rows || !r.rows.length) { fdFail('两份内容一字不差。'); return; }
  fdCtx.rows = r.rows;
  $('#fdPrev').disabled = false; $('#fdNext').disabled = false;
  fdPaint();
}
/** 两栏重建不成（文件过大／取不到改前正文）时的退路：只摊改动块，并说明为什么没有整份。 */
function fdPaintHunks(r) {
  fdCtx.rows = [];
  $('#fdBody').innerHTML = r.hunks.map(hunkSide).join('')
    + `<div class="muted small" style="padding:6px 2px">只列改动块：${esc(r.note || '整份两栏没能重建。')}</div>`;
  $('#fdPos').textContent = '共 ' + r.hunks.length + ' 个改动块（只列改动块）';
  $('#fdPrev').disabled = true; $('#fdNext').disabled = true;
  fdMetaLine();
}
function fdFail(msg) {
  fdCtx.rows = [];
  $('#fdPath').textContent = fdCtx.path || '';
  $('#fdBody').innerHTML = '<div class="box err">' + esc(msg) + '</div>';
}
/** 这一份文件的基线怎么念：有归属仓库就念它自己的 HEAD/BASE；后端明知它不在任何仓库里时给的是 null＋说明，
 *  那种情况绝不能写成「没记下」——那是我们在告诉用户「拿别处的提交当你的基线」。 */
function fdBaseLabel(r) {
  if (r.baseline) return r.baseline;
  if (r.baselineNote) return '无（这份文件没进版本管理，没有已提交版本可比）';
  if (fdCtx.mode === 'commit') return '（没取到上一版的版本号）';
  return fdCtx.mode === 'ws' ? '（没读到已提交版本）' : '（这条任务没记下）';
}
function fdMetaLine() {
  const r = fdCtx.meta, ws = fdCtx.mode === 'ws', cm = fdCtx.mode === 'commit', two = fdCtx.mode === 'two',
        cum = cm && !!fdCtx.from;
  const bits = [];
  if (!two) bits.push(ws && r.status ? (VST_ZH[r.status] || r.status) : (DKIND[r.kind] || r.kind));
  if (two && r.aLines != null && r.bLines != null) bits.push('左 ' + r.aLines + ' 行 · 右 ' + r.bLines + ' 行');
  if (r.beforeLines != null && r.afterLines != null) bits.push('改前 ' + r.beforeLines + ' 行 → 改后 ' + r.afterLines + ' 行');
  if (r.adds != null) bits.push('+' + r.adds + ' / −' + r.dels);
  if (!two) bits.push('基线 ' + fdBaseLabel(r));
  if (r.repo) bits.push('归属 ' + (r.repo === '.' ? '本目录' : r.repo) + (r.repoKind === 'svn' ? '（svn）' : r.repoKind === 'git' ? '（git）' : ''));
  $('#fdPath').textContent = r.path + '（' + bits.filter(Boolean).join(' · ') + '）';
  $('#fdPath').title = '改前正文取法：' + (r.beforeSource || (cm ? '（没取到上一版正文）' : ws ? '（没读到）' : '这条任务新建的文件'))
    + '　·　' + (cum && fdCtx.pair ? '左＝版本 ' + fdCtx.pair.left + '，右＝版本 ' + fdCtx.pair.right + '（任意两版的精确对比，两版本身互比，不读工作目录）'
                    : cum ? '左边是最早命中那次提交（' + fdCtx.from + '）之前的版本，右边是最新命中那次提交（' + fdCtx.rev + '）之后的版本；两边都按版本号从版本库里取，不读工作目录'
                    : cm ? '左边是这次提交的上一版，右边是这次提交之后；两边都按版本号从版本库里取，不读工作目录'
                    : ws ? '右边是工作目录里现在的文件（这就是还没提交的那份内容）'
                    : '改后由这条任务的 patch 在内存里重建，两边都不读工作目录')
    + (cm || ws ? '' : '　·　工作目录：' + (r.workdir || '（未给目录）'));
  const n = [];
  if (cum && fdCtx.pair) {
    // 「任意两版」精确对比（第六十批）：左端就是选中的那一版本身，不是它的上一版
    n.push('<b>左＝版本 ' + esc(fdCtx.pair.left) + '，右＝版本 ' + esc(fdCtx.pair.right) + '。</b>'
      + '这是「任意两版」的精确对比：两边都按版本号从版本库里取，不读工作目录；'
      + '只比这两个版本本身的差异，不做跨提交合成。改动行整行铺底色，只换了几个字的那种再在行内加一层高亮。');
    n.push('改前取法：' + esc(r.beforeSource || '没能取到'));
    if (r.binary) n.push('这是二进制文件，正文装不进 diff；请在该仓库里自己看。');
    if (r.notes && r.notes.length) n.push(esc(r.notes.join('；')));
  } else if (cum) {
    n.push('<b>左＝最早命中那次提交（' + esc(fdCtx.from) + '）之前的版本，右＝最新命中那次提交（' + esc(fdCtx.rev)
      + '）之后的版本。</b>这是把过滤词命中的多次提交合成一次的「累计改动」，不是单独某一次提交；'
      + '两边都按版本号从版本库里取，不读工作目录。'
      + '两版之间若有不匹配过滤词的提交，它们的改动也在这份对比里——比的是这两个版本号之间的区间。');
    n.push('改前取法：' + esc(r.beforeSource
      || (r.kind === 'added' ? '起点之前没有这份文件（它是这个区间里新建的）' : '没能取到（下面按区间记的改动块显示）')));
    if (r.binary) n.push('这是二进制文件，正文装不进 diff；请在该仓库里自己看。');
    if (r.notes && r.notes.length) n.push(esc(r.notes.join('；')));
  } else if (cm) {
    n.push('<b>左＝这次提交的上一版，右＝这次提交之后。</b>'
      + '两边都按版本号从版本库里取，不读工作目录——这里回答的是「这次提交当时改成了什么」，'
      + '和「你现在手里有什么」是两件事；改动行整行铺底色，只换了几个字的那种再在行内加一层高亮。');
    n.push('改前取法：' + esc(r.beforeSource
      || (r.kind === 'added' ? '这次提交新建了这份文件，上一版里没有它' : '没能取到（下面按这次提交记的改动块显示）')));
    if (r.binary) n.push('这是二进制文件，正文装不进 diff；请在该仓库里自己看。');
    if (r.notes && r.notes.length) n.push(esc(r.notes.join('；')));
  } else if (ws) {
    n.push('<b>左＝这个仓库已提交的版本，右＝工作目录里现在的样子。</b>'
      + '这是一次「还没提交」的对比，跟任何一轮任务无关；改动行整行铺底色，只换了几个字的那种再在行内加一层高亮。');
    n.push('改前取法：' + esc(r.beforeSource || (r.untracked ? '新文件，版本库里还没有它' : '没能取到')));
    if (r.untracked) n.push('这个文件还没纳入版本管理：整份都算新增。');
    if (r.binary) n.push('这是二进制文件，正文装不进 diff；请在该仓库里自己看。');
    if (r.notes && r.notes.length) n.push(esc(r.notes.join('；')));
  } else if (two) {
    n.push('<b>左＝' + esc(fdCtx.two ? fdCtx.two.a : '') + '，右＝' + esc(fdCtx.two ? fdCtx.two.b : '') + '。</b>'
      + '这是「任意两文件」的对比：两份都是盘上现读的（.class 按反编译产物参与），与版本库、与任何一轮任务都无关；'
      + '两边行号各自从 1 编。只读不写盘——没有"哪一栏是基线"，要照着改哪一份就开它当编辑器标签页自己动手。');
    if (r.noteA) n.push('左边这份：' + esc(String(r.noteA)));
    if (r.noteB) n.push('右边这份：' + esc(String(r.noteB)));
  } else {
    n.push('<b>左＝改前（这条任务基线里的那份正文），右＝改后（把这条任务的改动块打上去重建出来的整份文件）。</b>'
      + '两栏都不读工作目录，所以「这条任务当时改成了什么」永远按 patch 复现；'
      + '改动行整行铺底色，只换了几个字的那种再在行内加一层高亮。');
    // 改前是从哪儿取的要常挂着说：同一条任务里有的文件在 git 里、有的在 svn 里、有的没进版本管理，
    // 只有把取数口径写出来，用户才知道自己在比的是哪一份。
    n.push('改前取法：' + esc(r.beforeSource || (r.kind === 'added' ? '这条任务新建的文件，基线里没有它' : '没能取到（下面按 patch 记的改动块显示）')));
    if (r.baselineNote) n.push(esc(r.baselineNote));
    if (r.diskDiffers) n.push('<b>磁盘当前内容和右边这一栏对不上。</b>' + esc(r.diskNote || ''));
    else if (r.diskNote) n.push(esc(r.diskNote));
  }
  if (r.note) n.push(esc(r.note));
  // 「这一段能不能写盘、为什么只有一个方向」必须恒显：只塞进悬停的话，点不动的那一侧会被读成功能坏了。
  // 只在两栏真画出来时念（只列改动块那一档没有逐段按钮，念了是骗人）。
  if (fdCtx.rows.length) {
    const plan = fdDiskSide();
    n.push('<b>' + (plan.side ? '每段改动下面那颗钮＝把这一段写成另一栏的样子（只动这一段，写进磁盘上这份文件）。'
        : '这一段不写盘。') + '</b>' + esc(plan.why));
    if (fdReceipt.path === fdAbsTarget() && fdReceipt.text) n.push(esc(fdReceipt.text));
  }
  const box = $('#fdNote');
  const badReceipt = fdReceipt.path === fdAbsTarget() && fdReceipt.text.startsWith('没写');
  box.className = 'box ' + (r.diskDiffers || badReceipt ? 'warn' : 'info');
  box.innerHTML = n.join('<div class="muted small">—</div>');
  box.hidden = false;
}
/* ---------- 逐段覆盖（写盘）：连续改动行成一「段」，每段一颗「把这一段换成另一栏」的按钮 ----------
   先说清这里能有什么、不能有什么：只有<b>磁盘上那一份</b>写得动，所以每一段真正成立的覆盖方向只有一个
   ——把「不是盘上那一栏」的内容盖到盘上。另一个方向等于把盘上已有的内容再抄一遍（还会白挪修改时间），
   所以那颗钮不摆，原因恒显在这两栏上方的说明里，不藏在悬停里。
   动手替换的是后端 /api/fs/diff/apply：它现读盘上那一份、逐行核过「界面画的这一段确实还在那几个行号上」才写。
   前端<b>不许</b>把整份正文按对比表重建了再交出去——那会把改动之外、盘上后来被别处动过的行一起抄平。 */
/** 整份两栏按「连续改动行」切成段：一段＝屏幕上紧挨着的一串改动行。一个 5 行的替换块只给一颗钮，不给 5 颗。 */
function fdBlocks() {
  const out = []; let s = -1;
  const rows = fdCtx.rows;
  for (let i = 0; i < rows.length; i++) {
    if (rows[i].kind !== 'ctx') { if (s < 0) s = i; }
    else if (s >= 0) { out.push([s, i - 1]); s = -1; }
  }
  if (s >= 0) out.push([s, rows.length - 1]);
  return out;
}
/** 一段在某一栏里的正文（按那一栏出现的顺序，一行都不改：空行也是一行）。 */
function fdSideTexts(lo, hi, key) {
  const a = [];
  for (let i = lo; i <= hi; i++) { const s = fdCtx.rows[i][key]; if (s && s.text != null) a.push(String(s.text)); }
  return a;
}
/** 一段在某一栏里占的行号区间（1 基闭区间）。那一栏一行都没有（纯新增/纯删除）时退成「插在第几行前面」：
    to＝from−1，后端按空区间核对。to 一律按 from＋行数−1 算，不取末一条的号——中间漏了号要当场核不过，不能悄悄少替换一行。 */
function fdSideRange(lo, hi, key) {
  const t = fdSideTexts(lo, hi, key);
  let first = null;
  for (let i = lo; i <= hi; i++) { const s = fdCtx.rows[i][key]; if (s && s.no != null) { first = s.no; break; } }
  if (first !== null) return { from: first, to: first + t.length - 1 };
  let anchor = 0;
  for (let i = lo - 1; i >= 0; i--) { const s = fdCtx.rows[i][key]; if (s && s.no != null) { anchor = s.no; break; } }
  return { from: anchor + 1, to: anchor };
}
/** 哪一栏是盘上那一份（＝另一个方向才可写）。每条理由都要能独立读通，所以不写「见上」，直接说完。 */
function fdDiskSide() {
  const m = fdCtx.meta;
  if (!m) return { side: '', why: '这一份的对比数据还没读到，没有可当基准的那一栏，所以先不摆覆盖按钮。' };
  if (fdCtx.mode === 'ws') {
    return { side: 'n', why: '右边这一栏就是磁盘此刻的内容，所以这里只给「把这一段换成左边那一栏（已提交版本）」；'
      + '反过来往磁盘抄它自己是白写。要把右边这些改动交回版本库，用勾选文件后的「提交」。' };
  }
  if (fdCtx.mode === 'task') {
    if (!m.diskDiffers) {
      return { side: 'n', why: '右边这一栏（这条任务的改后）后端已经逐行核对过，和磁盘上的一行不差，所以只给'
        + '「把这一段换回左边那一栏（这条任务的改前）」；要把这些改动交回版本库，用勾选文件后的「提交」。' };
    }
    return { side: 'o', why: '磁盘当前内容和这条任务的改后对不上（你后来动过，或这轮的 patch 还没落到你的目录）。'
      + '所以这里只给「把这一段换成右边那一栏（改后）」，落点按左边那几行找：后端要逐行核过它们确实还在原来的行号上才写，'
      + '核不上就一个字都不写并念出哪一行不同。反过来「换回改前」在这份已经漂移的文件上没有可靠落点，'
      + '要那样请打开正文手改，或整份退回走版本库。' };
  }
  if (fdCtx.mode === 'two') {
    // 两文件对比（第五十九批）只读：两边都是盘上现读的，没有"基线栏"可当落点，覆盖按钮一概不摆。
    return { side: '', why: '两边都是盘上现读的文件，没有"哪一栏是基线"的说法，所以这里只比不写：'
      + '要照着改哪一份，就开哪一份当编辑器标签页自己动手，或用「未提交对比」走版本库那条路。' };
  }
  return { side: '', why: '这一档两边都是版本库里的历史版本，盘上没有哪一栏可覆盖，所以这里只读不写。'
    + '要把某次提交的内容落到当前代码，走该仓库的检出／回退；想看它和你手里这份差在哪，点开这个文件的「未提交对比」。' };
}
/** 覆盖写盘的落点：ws 档拿到的就是绝对路径；task 档两栏的路径是 patch 里的相对路径，要拼回这条任务的工作目录。 */
function fdAbsTarget() {
  if (fdCtx.mode === 'ws') return fdCtx.path || '';
  if (fdCtx.mode === 'task') {
    const wd = fdCtx.meta && fdCtx.meta.workdir;
    return wd && fdCtx.path ? joinAbs(wd, fdCtx.path) : '';
  }
  return '';
}
const FD_CONFIRM_MAX = 12;                       // 确认框里每一边最多念几行，再多就把人淹了
function fdPreviewLines(arr) {
  const head = arr.slice(0, FD_CONFIRM_MAX).map(x => '    │ ' + (x === '' ? '（空行）' : x)).join('\n');
  return head + (arr.length > FD_CONFIRM_MAX ? '\n    …（其余 ' + (arr.length - FD_CONFIRM_MAX) + ' 行略）' : '');
}
/** 上一次逐段覆盖的回执：记着它是哪一份文件写出来的，换开别的文件就不再挂在说明里
    （写没写成要看得见，但把它留到另一份文件头上是假话）。 */
let fdReceipt = { path: '', text: '' };
/** 点「取左／取右边」：先摆出盘上被换掉的那几行和换上来的那几行，确认了才发。 */
async function fdWrite(lo, hi, btn) {
  const plan = fdDiskSide(), abs = fdAbsTarget();
  if (!plan.side || !abs) return;
  if (btn.disabled) return;
  const oldKey = plan.side, newKey = plan.side === 'n' ? 'o' : 'n';
  const rng = fdSideRange(lo, hi, oldKey);
  const oldLines = fdSideTexts(lo, hi, oldKey), newLines = fdSideTexts(lo, hi, newKey);
  const where = oldKey === 'n' ? '右（磁盘这一栏）' : '左（改前／已提交那一栏）';
  const into = newKey === 'n' ? '右栏（改后／磁盘那一栏）' : '左栏（改前／已提交版本）';
  const scope = fdCtx.mode === 'ws' ? '已提交版本' : '这条任务的改前';
  const msg = '要把这份文件盘上的第 ' + (rng.to >= rng.from ? rng.from + ' 到 ' + rng.to + ' 行（'
      + oldLines.length + ' 行）' : '第 ' + rng.from + ' 行前面（那一段现在一行都没有）')
    + '\n换成' + into + '的内容（' + newLines.length + ' 行）：\n\n'
    + '  现在按' + where + '画出来是这样，后端会拿它逐行核对盘上那一段（核不上就不写）：\n'
    + (oldLines.length ? fdPreviewLines(oldLines) : '    │（这一段一行都没有＝在这里插入）') + '\n\n'
    + '  换成：\n' + (newLines.length ? fdPreviewLines(newLines) : '    │（一行都不留＝删掉上面那一段）') + '\n\n'
    + '文件：' + abs + '\n'
    + (fdCtx.mode === 'task' ? '这是往你的工作目录里写这条任务的改动；基线 ' + scope + '。\n' : '')
    + '编码、BOM、行尾都按盘上那份原样写回；不在 git/svn 仓库里的文件写之前会先备份一份原样。\n\n确定写这一段？';
  if (!await ahConfirm(msg, { title: '按段写盘', danger: true, ok: '写入这一段' })) return;
  const body = { path: abs, from: rng.from, to: rng.to, oldLines, newLines };
  // 这一发要写给谁，按<b>这份对比自己报的落点</b>取，不按此刻界面选中的工作区取：
  // 未提交对比可以从任何一栏打开（清单、编辑器、会话里那颗钮），而 gsDir() 是「会话正在哪一个目录」，
  // 两者不同一步——实测拿 gsDir() 当约束时，对比明明开在 D:\…\repo\a.txt，workspace 却是另一台机器上的
  // 会话目录，后端照单拒写（「这个文件不在你勾选的工作区里面」），用户看到的是点不动的按钮。
  // task 档同理取这条任务自己的 workdir。拿不到就干脆不发这个字段：后端少了前缀约束仍有围栏那一层兜着。
  const ws = fdCtx.mode === 'task' ? (fdCtx.meta && fdCtx.meta.workdir) : (fdCtx.meta && fdCtx.meta.repo);
  if (ws) body.workspace = ws;
  btn.disabled = true;
  let r;
  try { r = await jpost('/api/fs/diff/apply', body, riskHdr('fs.diff-apply')); }
  catch (e) { r = { error: '这一段的写盘请求没走通：' + ((e && e.message) || e) }; }
  btn.disabled = false;
  if (!r || r.error) {
    fdReceipt = { path: abs, text: '没写：' + (r && r.error ? r.error : '后端没回话') };
    ahSay(fdReceipt.text);
  } else if (r.noop) {
    fdReceipt = { path: abs, text: String(r.note || '盘上这一段本来就正是这一栏，没有写任何东西。') };
    ahSay(fdReceipt.text);
  } else {
    fdReceipt = { path: abs, text: '已写盘：' + (r.note || '这一段已经换成那一栏')
      + '　·　' + abs + (r.backup ? '　·　原来那份备份在 ' + r.backup : '') };
    ahSay(fdReceipt.text, true);
  }
  try { await vcsTreesReload(); } catch (e) { /* 树刷不动不能把刚写完的回执吞掉 */ }
  if (fdCtx.mode === 'ws') openWsDiff(fdCtx.path);
  else if (fdCtx.mode === 'task') openFullDiff(fdCtx.meta && fdCtx.meta.taskId, fdCtx.path);
}
/** 一段的动作排：只有「盘上不是它」的那一栏才给按钮，所以每一段一颗。落点与行数恒显在旁边的浅字里。 */
function fdBar(lo, hi) {
  const plan = fdDiskSide();
  if (!plan.side || !fdAbsTarget()) return '';
  const rng = fdSideRange(lo, hi, plan.side);
  const n = hi - lo + 1;
  const newKey = plan.side === 'n' ? 'o' : 'n';
  const label = newKey === 'n' ? '取右边' : '取左边';
  const at = rng.to >= rng.from ? '盘上第 ' + rng.from + '–' + rng.to + ' 行' : '盘上第 ' + rng.from + ' 行前面';
  return '<div class="fdbar"><span class="muted small">这一段 ' + n + ' 行 · 落点 ' + at + '</span>'
    + '<button type="button" class="ghost mini fdtake" data-lo="' + lo + '" data-hi="' + hi + '"'
    + ' title="把这一段换成' + (newKey === 'n' ? '右边' : '左边') + '那一栏，写进磁盘上的这份文件（只动这一段；'
    + '后端先逐行核对盘上那一段和界面画的一致，不一致就一个字都不写）。' + plan.why + '">'
    + label + '（写入磁盘这一段）</button></div>';
}
function fdPaint() {
  const rows = fdCtx.rows, M = 4;
  let chN = 0;
  const marks = [];                          // 每处改动在整份文件里的位置（给右侧标尺画短横用）
  const out = [];
  const right = fdCtx.mode === 'ws' ? '改后 · 工作目录当前内容'
    : fdCtx.mode === 'commit' ? (fdCtx.pair ? '改后 · 版本 ' + esc(fdCtx.pair.right)
        : fdCtx.from ? '改后 · 最新命中提交 ' + esc(fdCtx.rev) + ' 之后（累计）' : '改后 · 这次提交之后')
    : '改后 · 按这条任务的 diff 重建';
  /** 一栏标题后面那颗复制钮：贴在标题行右端，滚动正文时跟着 sticky 的表头一直看得见。
      按钮必须排在标题文字<b>之后</b>——「改前 · …」这一段是界面上认这条对比的锚，别在中间插东西。 */
  const sideBtn = (side, what) => `<button type="button" class="ghost mini fdsidecopy" data-fdside="${side}"
      title="复制${what}整份正文（不带行号，也不带改动记号）。默认「只看改动附近」折掉的那几十行屏幕上没画，但文件里在——这里拷的是完整那一份，不是屏幕那一份。拷出来直接贴进编辑器就是原样。">复制这一栏全文</button>`;
  const table = ['<div class="fdtable"><div class="fdhdu">'
    + '<div><span class="fdhtxt">改前 · ' + esc(fdBaseLabel(fdCtx.meta)) + '</span>' + sideBtn('old', '左栏') + '</div>'
    + '<div><span class="fdhtxt">' + right + '</span>' + sideBtn('new', '右栏') + '</div></div>'];
  // 每处改动的最后一行后面挂一颗「取左／取右边」的钮。折掉的只有未改动的上下文，改动行一行都不会被折，
  // 所以「这一段的末尾」永远在屏幕上画出来了，按钮不会挂到一个看不见的行上。
  const blocks = fdBlocks(), barAt = new Map();
  blocks.forEach(b => barAt.set(b[1], b));
  const emit = (r, idx) => {
    const ch = r.kind !== 'ctx';
    const k = ch ? chN++ : -1;
    if (ch) marks.push({ k, idx, kind: r.kind, no: (r.n && r.n.no) || (r.o && r.o.no) || null });
    table.push('<div class="fdrow ' + r.kind + (ch && k === fdCtx.pos ? ' here' : '') + '"'
      + (ch ? ' data-ch="' + k + '"' : '') + '>' + fdCell(r.o, 'c1', r.kind) + fdCell(r.n, 'c2', r.kind) + '</div>');
    const b = barAt.get(idx);
    if (b) table.push(fdBar(b[0], b[1]));
  };
  let i = 0;
  while (i < rows.length) {
    if (rows[i].kind !== 'ctx') { emit(rows[i], i); i++; continue; }
    let j = i; while (j < rows.length && rows[j].kind === 'ctx') j++;
    const id = 'g' + i;
    const fold = fdCtx.dense && !fdCtx.open.has(id) && (j - i) > M * 2;
    const head = fold ? i + M : j;
    for (let k = i; k < head; k++) emit(rows[k], k);
    if (fold) {
      table.push('<div class="fdmore" data-g="' + id + '" title="这一段本来没有改动；点这里把中间这些行摊开看">'
        + '… 中间 ' + (j - i - M * 2) + ' 行未改动（默认每处改动只留上下各 ' + M + ' 行，点这里摊开）…</div>');
      for (let k = j - M; k < j; k++) emit(rows[k], k);
    }
    i = j;
  }
  table.push('</div>');
  // 标尺：整份文件压成一条，每处改动一根短横（位置按行号比例）。摊开多少行都不影响它——
  // 它回答的是「改动在这份文件的哪一段」，不用滚来滚去找。点一根就跳到那一处并描边。
  const rail = marks.length ? '<div class="fdrail" title="改动位置标尺：一根短横＝一处改动，位置按它在整份文件里的行数比例摆">'
    + marks.map(m => '<i class="fdtick ' + m.kind + (m.k === fdCtx.pos ? ' on' : '') + '"'
      + ' data-ch="' + m.k + '" style="top:' + (rows.length > 1 ? (m.idx * 100 / (rows.length - 1)).toFixed(2) : 0) + '%"'
      + ' title="第 ' + (m.k + 1) + ' 处 / 共 ' + marks.length + ' 处改动'
      + (m.no ? '（改后第 ' + m.no + ' 行）' : '') + ' · 点这里跳过去"></i>').join('') + '</div>' : '';
  out.push('<div class="fdwrap">' + table.join('') + rail + '</div>');
  $('#fdBody').innerHTML = out.join('');
  $('#fdPos').textContent = chN ? (fdCtx.pos >= 0 ? '第 ' + (fdCtx.pos + 1) + ' 处 / ' : '共 ') + chN + ' 处改动'
    : '这份文件里没有逐行改动';
  fdMetaLine();
}
function fdCell(s, cls, kind) {
  if (!s) return '<div class="fdcell nil ' + cls + '"></div>';
  const t = s.text == null ? '' : String(s.text);
  let body = esc(t) || '&nbsp;';
  if (kind === 'chg' && s.hi && s.hi.length === 2) {
    const a = Math.max(0, Math.min(s.hi[0], t.length)), b = Math.max(a, Math.min(s.hi[1], t.length));
    body = esc(t.slice(0, a)) + '<em>' + (esc(t.slice(a, b)) || '&nbsp;') + '</em>' + esc(t.slice(b));
  }
  return '<div class="fdcell ' + cls + '"><span class="no">'
    + esc(String(s.no == null ? '·' : s.no)) + '</span><span>' + body + '</span></div>';
}
/** 跳到第 k 处改动：正文里那一行描边、标尺上对应那根短横变实心。两边共用同一套序号，不会各数各的。 */
function fdGoto(k) {
  const ch = $$('#fdBody .fdrow[data-ch]');
  if (!ch.length) return;
  fdCtx.pos = ((k % ch.length) + ch.length) % ch.length;
  $$('#fdBody .fdrow.here').forEach(x => x.classList.remove('here'));
  $$('#fdBody .fdtick.on').forEach(x => x.classList.remove('on'));
  ch[fdCtx.pos].classList.add('here');
  ch[fdCtx.pos].scrollIntoView({ block: 'center' });
  const tk = document.querySelector('#fdBody .fdtick[data-ch="' + fdCtx.pos + '"]');
  if (tk) tk.classList.add('on');
  $('#fdPos').textContent = '第 ' + (fdCtx.pos + 1) + ' 处 / ' + ch.length + ' 处改动';
}
/** 在改动行之间跳：pos 还没定过＝从第一处开始（往回跳则从最后一处开始）。 */
function fdJump(step) { fdGoto(fdCtx.pos < 0 ? (step > 0 ? 0 : -1) : fdCtx.pos + step); }
$('#fdClose').onclick = () => hideModal($('#fdModal'));
$('#fdPrev').onclick = (e) => { e.preventDefault(); fdJump(-1); };
$('#fdNext').onclick = (e) => { e.preventDefault(); fdJump(1); };
$('#fdDense').onchange = () => {
  fdCtx.dense = $('#fdDense').checked;
  fdCtx.open = new Set();            // 全局开关一动，之前单点摊开的那几段就作废，口径只留一个
  if (fdCtx.rows.length) fdPaint();
};
$('#fdCopy').onclick = async () => {
  const b = $('#fdCopy');
  const p = fdCtx.meta ? fdCtx.meta.path : '';
  if (!p) { ahSay('现在没有可比对的文件：先在改动清单或历史弹层里打开一条对比，这里才有路径可复制。'); return; }
  try { await navigator.clipboard.writeText(p); b.textContent = '路径已复制'; }
  catch (e) { ahPrompt('手动复制这个路径：', p); return; }
  setTimeout(() => { b.textContent = '复制路径'; }, 1200);
};
// 「打开正文」：改动清单现在默认进左右两栏对比，这条是手动看整份正文的那条路（手动能力没被收走）。
$('#fdOpen').onclick = () => {
  const p = fdCtx.path || '';
  if (!p) return;
  hideModal($('#fdModal'));
  // 第六十五批：带上此刻停在的那处改动的右侧行号——评审看到哪一行，编辑器就开到那一行。
  // pos 停在纯删除段（右侧没有行号）时往后找第一处有行号的，找不到（删到文件尾）就只开文件。
  let line = 0;
  for (let i = Math.max(0, fdCtx.pos); i < fdCtx.rows.length; i++) {
    const rr = fdCtx.rows[i];
    if (rr && rr.n && rr.n.no) { line = rr.n.no; break; }
    if (fdCtx.pos < 0) break;
  }
  edOpen(p, line);
};

/* ================= 勾选文件的版本操作：① 加入 VCS → ② 提交 → ③ 提交并推送 =================
   打开这一层先做一次「预检」（POST /api/vcs/plan，只读、一个字节都不写）：按所属仓库分组，
   每组带回仓库事实（分支/上游/远端/领先落后），每个文件带回它此刻在版本库里的状态与「轮到哪一步」的原因。
   三步各一个按钮，点哪步才写哪步：
     ① 加入 VCS —— 只把还没纳入版本管理的那些登记进本地索引（git add / svn add），不提交；
     ② 提交     —— 只提交「已纳入且相对已提交版本有改动」的那些，还没加入的绝不顺手 add（那是①的事）；
     ③ 提交并推送—— 先做②，再把每个 git 分支推到<b>它自己配置的上游</b>；没配上游不推、不替你猜远端地址。
   有一组该提交却没提交成功时，③不会去推任何东西（推的可能是上一次没推上去的提交，那不是你要的）。
   svn 提交即入库、没有③这一步，后端把这句原话回出来，界面照原样念。
   身份（git 的 user.name / email）一概不碰，没配就把命令原话摊在结果里。 */
// repos：这一层要看的仓库根。从改动清单的「推送…」进来时只有仓库、没有勾选文件；
// 普通勾选进来时预检完会把各仓库根记下来——这样提交完文件从勾选里摘掉之后，
// 还能按仓库再问一次「有没有已提交、没推送的提交」，不必撤销提交再重来。
const vcCtx = { scope: 'fs', taskId: '', paths: [], repos: [], plan: null, busy: false, seq: 0, runSeq: 0 };
function vcCurrent(seq, runSeq) {
  return seq === vcCtx.seq && (runSeq == null || runSeq === vcCtx.runSeq) && !$('#vcModal').hidden;
}
const BUCKET_ZH = { add: '要先加入 VCS', commit: '可以提交', skip: '这一步轮不到' };
function commitSel(scope, taskId) { return scope === 'task' ? taskSelOf(taskId) : fsSel; }
function vcErr(msg) { const e = $('#vcErr'); if (!e) return; e.hidden = false; e.textContent = msg; }
function vcBusy(on) { vcCtx.busy = on; vcSync(); }
/** 这一份勾选里各桶各几个：按钮的可用性只由它算，不靠"按钮消失"表达状态。
 *  pending＝各 git 仓库领先上游的提交数（已提交、还没推送）；unknown＝领先数读不出来的仓库数
 *  （没配上游或状态命令没给出头记录）——读不到不许当 0 算，界面要照实念「未上报」。 */
function vcCounts() {
  const gs = (vcCtx.plan && vcCtx.plan.groups) || [];
  let add = 0, commit = 0, pending = 0, pendingRepos = 0, unknown = 0;
  gs.forEach(g => {
    (g.files || []).forEach(x => {
      if (x.bucket === 'add') add++; else if (x.bucket === 'commit') commit++;
    });
    if (g.kind === 'git') {
      const a = g.info ? g.info.ahead : null;
      if (a == null) unknown++;
      else if (a > 0) { pending += a; pendingRepos++; }
    }
  });
  return { add, commit, pending, pendingRepos, unknown, git: gs.some(g => g.kind === 'git'), n: gs.length };
}
function vcSync() {
  const c = vcCounts(), lock = vcCtx.busy;
  const set = (sel, en, txt) => { const el = $(sel); if (!el) return; el.disabled = !en; if (txt != null) el.textContent = txt; };
  set('#vcAdd', !lock && c.add > 0, '① 加入 VCS' + (c.add ? '（' + c.add + ' 个）' : ''));
  set('#vcGo', !lock && c.commit > 0, '② 提交' + (c.commit ? '（' + c.commit + ' 个）' : ''));
  // ③ 不再只服务"这一轮要提交的文件"：这一轮没有要提交的，也要能把已经提交、还没推送的提交推上去。
  const pushTxt = c.commit > 0 ? '③ 提交并推送'
    : c.pendingRepos ? '③ 推送（' + c.pending + ' 个提交未推送）'
      : c.unknown > 0 ? '③ 只推送（领先数未上报）'
        : '③ 只推送（没有未推送的提交）';
  set('#vcPush', !lock && c.git, pushTxt);
  const pb = $('#vcPush');
  if (pb) pb.title = c.commit > 0
    ? '先做②的提交，再把每个 git 分支推到它自己配置的上游；没配上游的仓库不推，原因原话报回来'
    : '这一轮没有要提交的文件：只把已经提交、还没推送的提交推到它自己配置的上游（不撤销提交、不重新提交）；'
      + '没配上游的仓库不推，原因原话报回来';
  set('#vcPlanBtn', !lock);
  // 「先拉取更新」按文件跑（git pull / svn update）；只按仓库问的这一路没有文件可拉，置灰而不是点了报错。
  set('#vcPull', !lock && (vcCtx.plan != null) && vcCtx.paths.length > 0);
}
/** 仓库事实那一行：读不到的一律念「未上报」，不许用空串或 0 冒充「报了个零」。 */
function vcInfoLine(i) {
  if (!i || !i.kind) return '仓库事实读不到（后端没回类型）';
  if (i.kind === 'svn') return ['svn 工作副本', i.url ? 'URL ' + i.url : 'URL 未上报',
    i.revision ? '当前修订 r' + i.revision : '修订号未上报', '提交即入库，没有推送这一步'].join(' · ');
  const bits = ['git 分支 ' + (i.branch || '未上报'), '上游 ' + (i.upstream || '未配置'),
    '远端 ' + (i.remote || '未配置'),
    i.ahead == null ? '领先未上报' : '领先 ' + i.ahead + ' 个提交',
    i.behind == null ? '落后未上报' : '落后 ' + i.behind + ' 个提交'];
  return bits.join(' · ') + (i.note ? '（' + i.note + '）' : '');
}
/** 打开提交层。repos 非空＝「只按仓库看未推送的提交」（从改动清单那枚「推送…」进来：
 *  没有文件可勾，也不拿别处还勾着的文件来凑数）。 */
async function openCommit(scope, taskId, repos) {
  taskId = taskId || '';
  const reps = (repos || []).map(String).filter(Boolean);
  const map = commitSel(scope, taskId);
  // 按仓库来的这一路忽略勾选：用户点的是某个仓库的「推送…」，别把另一个仓库勾着的文件带进来。
  const paths = reps.length ? [] : [...map.values()];
  if (!paths.length && !reps.length) return;
  vcCtx.scope = scope; vcCtx.taskId = taskId; vcCtx.paths = paths; vcCtx.repos = reps;
  vcCtx.plan = null; vcCtx.busy = false;
  vcCtx.seq++; vcCtx.runSeq++;   // 换一份勾选：在飞预检、提交/推送/拉取回包全部作废
  $('#vcMsg').value = '';
  $('#vcMsgFrom').textContent = '';
  $('#vcRecent').open = false;
  $('#vcRecentSum').textContent = '从最近提交说明里挑一条（每个仓库最近 ' + VC_RECENT_N + ' 条）';
  $('#vcRecentBody').innerHTML = '<div class="muted small">预检跑完后自动列出各仓库最近的提交说明。</div>';
  $('#vcTitle').textContent = reps.length
    ? '未推送的提交（按仓库）'
    : scope === 'task' ? '这条任务勾选文件的版本操作' : '文件树勾选文件的版本操作';
  $('#vcSub').textContent = paths.length ? paths.length + ' 个文件 · 预检中…'
    : reps.length + ' 个仓库 · 预检中…';
  $('#vcGroups').innerHTML = '<div class="muted small" style="padding:6px 2px">'
    + '正在按所属仓库实问 git / svn 的状态（只读，一个字节都不写）…</div>';
  $('#vcErr').hidden = true; $('#vcOut').innerHTML = '';
  vcSync();
  const seq = vcCtx.seq;
  showModal($('#vcModal'));
  await vcPlan();
  if (vcCurrent(seq)) $('#vcMsg').focus();
}
async function vcPlan() {
  // 预检是异步的：上一次动作（比如提交完自动重问）还在路上，用户就能关窗、换一批文件再打开。
  // 没有这道序号门，晚回来的那份会把新弹窗的分组覆盖掉——按钮按新勾选算、清单却是旧文件，
  // 用户看到「可以提交」点的却是另一批文件。所以回来的时候只认「还是不是我这一发」。
  const seq = vcCtx.seq;
  const paths = vcCtx.paths.slice();
  const repos = (vcCtx.repos || []).slice();
  vcBusy(true);
  $('#vcErr').hidden = true;
  let r;
  try { r = await jpost('/api/vcs/plan', { paths, repos }); }
  catch (e) {
    if (!vcCurrent(seq)) return;
    vcBusy(false); vcCtx.plan = null; vcSync(); $('#vcGroups').innerHTML = ''; vcErr('预检请求失败：' + (e && e.message || e)); return;
  }
  if (!vcCurrent(seq)) return;
  vcBusy(false);
  if (!r || r.error) {
    // 预检没成就把上一份计划作废：①②③ 只按「屏幕上现在这份分组」算可用性，
    // 否则按钮会拿着界面上已经看不见的旧数据去写盘。
    vcCtx.plan = null; vcSync();
    $('#vcGroups').innerHTML = '';
    vcErr((r && r.error) || '预检失败（后端没给原因）');
    return;
  }
  vcCtx.plan = r;
  const groups = r.groups || [];
  // 预检回来的仓库根记下来：等会儿提交完、文件从勾选里摘光了，还要按这些仓库再问一次
  // 「有没有已提交、没推送的提交」——否则 ③ 会因为没有勾选文件而永远点不亮。
  vcCtx.repos = groups.map(g => g.repo).filter(Boolean);
  // 这一页只列「真的要动版本库」的那些：要先加入 VCS 的、可以直接提交的。
  // 已经和已提交版本一致、被忽略规则挡住、有冲突、磁盘上没有的、没落进仓库的——这些这一步轮不到，
  // 摊在清单里只会让人以为「这么多都要提」，既费眼又容易点错。但也不许悄悄不念：
  // 数目和原因恒显一行（在清单上面），逐条清单收进可展开的那一段。
  const GO = (x) => x.bucket === 'add' || x.bucket === 'commit';
  const omitted = [];
  groups.forEach(g => (g.files || []).forEach(x => { if (!GO(x)) omitted.push(Object.assign({ repo: g.repoName || g.repo || '' }, x)); }));
  (r.skipped || []).forEach(s => omitted.push({
    repo: '', rel: s.path || '', abs: '', status: '', bucket: 'skip', norepo: true,
    reason: s.reason || '没落进任何 git / svn 仓库' }));
  // 清单里那一行：进得了下一步的两种都能点开看改动，基线统一是仓库已提交版本（git HEAD / svn BASE），
  // 与下面那一步是不是马上要提交无关——用户在这儿就是想确认「我改的到底是这些吗」。
  const rowHtml = (x) => {
    const st = x.status || '', abs = x.abs || '';
    const canOpen = !!abs && GO(x);
    return `<div class="vcline${canOpen ? ' vcopen' : ''}"${canOpen
      ? ` data-vcs-act="ws-diff" data-path="${escA(abs)}" role="button" tabindex="0"
        title="${escA('点开看这个文件和仓库已提交版本（HEAD / BASE）的改动：' + abs)}"`
      : ''}><span class="vst${st ? ' vcs-' + escA(st) : ''}"
      title="${escA(VST_ZH[st] || '版本库没有回这一条的状态（命令没跑成或它不在仓库里）')}">${esc(VST_SHORT[st] || '—')}</span>
      <b>${esc(x.rel || abs || '')}</b> <span class="muted small">${esc(BUCKET_ZH[x.bucket] || x.bucket || '')}${
        x.reason ? '：' + esc(x.reason) : ''}</span>${canOpen ? '<span class="vcgo">看改动 ›</span>' : ''}</div>`;
  };
  const omitHtml = (x) => {
    const st = x.status || '';
    return `<div class="vcline"><span class="vst${st ? ' vcs-' + escA(st) : ''}"
      title="${escA(VST_ZH[st] || '版本库没有回这一条的状态')}">${esc(VST_SHORT[st] || '—')}</span>
      <b>${esc(x.rel || x.abs || '')}</b> <span class="muted small">${esc(x.repo ? x.repo + ' · ' : '')}${
        esc(x.reason || '这一步轮不到它')}</span></div>`;
  };
  /** 一组「已提交、还没推送」的提交：这一块只讲这一件事——不用撤销提交，点 ③ 推上去。 */
  const pendingHtml = (g) => {
    const i = g.info || {}, es = i.pending || [];
    const more = Number(i.pendingMore || 0);
    return `<div class="vcgroup vcpending"><div class="vchead"><b>${esc(g.repoName || g.repo || '?')}</b>
        <span class="pill ${g.kind === 'svn' ? 'free' : 'write'}">${esc(g.kind || '类型未上报')}</span>
        <span class="vcinfo">${esc(vcInfoLine(i))}</span></div>
      <div class="muted small" style="padding:2px 0 4px">这些提交已经在本地提交了，只差推送——
        不用撤销提交、也不用重新提交，直接点下面 <b>③</b> 把已经提交、还没推送的提交推到上游。</div>
      <div class="vclist">${es.map(e => `<div class="vcline">
        <b>${esc(e.rev || '?')}</b> <span class="muted small">${esc((e.when || '') + ' · ' + (e.author || ''))}</span>
        ${esc(e.subject || '（没有说明）')}</div>`).join('')
        || '<div class="vcline muted">提交清单没读出来（git log 没跑成），但领先数说确实有没推送的提交。</div>'}</div>
      ${more > 0 ? `<div class="muted small">另有 ${more} 个更早的提交没列在这儿；③ 会一起推。</div>` : ''}
      <div class="row" style="padding-top:6px">
        <button type="button" class="ghost mini" data-vcs-act="push-now-repo" data-repo="${escA(g.repo || '')}"
          title="再推一次这个仓库的上游（推送失败了也在这里继续）">继续推送</button>
        <button type="button" class="ghost mini" data-vcs-act="undo-commit-repo" data-repo="${escA(g.repo || '')}"
          data-ahead="${Number(i.ahead) || 0}"
          title="撤销这个仓库还没推送的本地提交（git reset --soft 上游）：改动全部留在暂存区，文件不会丢；已推上去的提交不受影响。点之前会再确认一次">取消 commit…</button>
      </div></div>`;
  };
  const out = [];
  let shownCount = 0, shownGroups = 0, pendingAll = 0, pendingRepoN = 0, unknownRepos = 0;
  groups.forEach(g => {
    const rows = (g.files || []).filter(GO);
    const i = g.info || {};
    // 领先数读不到时 ahead 是 null，不能当 0：unknownRepos 单独数，界面念「未上报」。
    const ahead = g.kind === 'git' && i.ahead != null && Number(i.ahead) > 0 ? Number(i.ahead) : 0;
    if (ahead) { pendingAll += ahead; pendingRepoN++; }
    if (g.kind === 'git' && i.ahead == null) unknownRepos++;
    if (rows.length) {
      shownCount += rows.length; shownGroups++;
      out.push(`<div class="vcgroup"><div class="vchead"><b>${esc(g.repoName || g.repo || '?')}</b>
          <span class="pill ${g.kind === 'svn' ? 'free' : 'write'}">${esc(g.kind || '类型未上报')}</span>
          <span class="vcinfo">${esc(vcInfoLine(i))}</span></div>
        <div class="vclist">${rows.map(rowHtml).join('')}</div>
        ${ahead ? `<div class="muted small" style="padding-top:4px">这个仓库另外还有 <b>${ahead}</b> 个提交已经提交、还没推送：点 ③ 会一起推上去。</div>` : ''}</div>`);
      return;
    }
    // 这一组没有文件要动、但确实有没推送的提交：照样摆出来，③ 推它。
    if (ahead) { out.push(pendingHtml(g)); return; }
    // 只按仓库进来的这一路（没有勾选文件）：每个仓库都要有说法，不能端出空白。
    if (!paths.length) {
      if (g.kind === 'git') out.push(`<div class="vcgroup"><div class="vchead"><b>${esc(g.repoName || g.repo || '?')}</b>
          <span class="pill write">${esc(g.kind)}</span>
          <span class="vcinfo">${esc(vcInfoLine(i))}</span></div>
        <div class="muted small" style="padding:4px 0">${i.ahead == null
          ? '领先/落后读不出来，不能当成「没有未推送的提交」：' + esc(i.note || '仓库没给原因')
          : '本地与上游一致，没有未推送的提交。'}</div></div>`);
      else out.push(`<div class="vcgroup"><div class="vchead"><b>${esc(g.repoName || g.repo || '?')}</b>
          <span class="pill free">svn</span><span class="vcinfo">${esc(vcInfoLine(i))}</span></div>
        <div class="muted small" style="padding:4px 0">svn 提交即入库，没有推送这一步。</div></div>`);
    }
  });
  // 没进这一步的那些按原因归类：恒显一行「有多少、为什么」，逐条清单收进可展开的那一段。
  const WHY = { clean: '和已提交版本一致', ignored: '被忽略规则挡住', conflict: '有未解决的冲突',
    deleted: '丢失状态（要先 svn delete）', '': '磁盘上没有、仓库里也没有它的记录' };
  const WHY_ZH = Object.assign({ norepo: '不在任何 git / svn 仓库里', other: '其它', noreport: '预检没报状态' }, WHY);
  const catOf = (x) => x.norepo ? 'norepo'
    : (Object.prototype.hasOwnProperty.call(WHY, x.status || '') ? (x.status || '') : 'other');
  const cats = new Map();
  omitted.forEach(x => { const c = catOf(x); cats.set(c, (cats.get(c) || 0) + 1); });
  // 预检没报状态的路径（正常不该有）也算进来：数目对不上要说出来，不许悄悄少几个。
  const noReport = Math.max(0, paths.length - shownCount - omitted.length);
  if (noReport) cats.set('noreport', noReport);
  const whyTxt = [...cats.entries()].map(([c, n]) => WHY_ZH[c] + ' ' + n).join(' · ');
  const total = paths.length;
  let note = '';
  if (!total) {
    // 只按仓库进来：没有文件清单，要念的只是「哪些仓库没进来」和「是不是真没有未推送的提交」。
    if ((r.skipped || []).length) {
      note = `<div class="box warn"><b>有 ${r.skipped.length} 个仓库没进来</b>
        <div class="vclist">${r.skipped.map(s => `<div class="vcline"><b>${esc(s.path || '')}</b>
          <span class="muted small">${esc(s.reason || '没给原因')}</span></div>`).join('')}</div></div>`;
    }
    if (!groups.length && !note) note = '<div class="box warn"><b>预检没找到任何仓库</b>给出的路径不是 git / svn 仓库根。</div>';
    if (groups.length && !out.length) note = '<div class="box ok"><b>这些仓库没有未推送的提交</b></div>';
  } else if (cats.size) {
    const head = shownCount
      ? `你勾选了 <b>${total}</b> 个文件，这一页列的是轮得到下一步的 <b>${shownCount}</b> 个（下面就是它们）。`
      : `你勾选的 <b>${total}</b> 个文件，这一步一个都轮不到。`;
    note = `<div class="box ${shownCount ? 'info' : 'warn'}">${head}
      另外 <b>${omitted.length + noReport}</b> 个轮不到这一步：${esc(whyTxt)}。
      <details><summary>展开看轮不到的是哪些、各自什么原因</summary>
        <div class="vclist">${omitted.map(omitHtml).join('')}</div></details></div>`;
  } else if (!shownCount && !pendingAll) {
    note = '<div class="box ok"><b>这些仓库没有要提交的改动，也没有未推送的提交</b>'
      + '<div class="muted small">本地与上游一致；要提别的文件，回清单重新勾。</div></div>';
  }
  if (unknownRepos) {
    note += `<div class="box warn"><b>有 ${unknownRepos} 个仓库的领先/落后读不出来</b>`
      + '<div class="muted small">没配上游或状态命令没给出头记录——不能当成「没有未推送的提交」，'
      + '每个仓库的原话见各组的仓库事实那一行。</div></div>';
  }
  $('#vcSub').textContent = shownCount
    ? '这一步要动 ' + shownCount + ' 个文件 · 分属 ' + shownGroups + ' 个仓库'
      + (pendingAll ? ' · 另有 ' + pendingAll + ' 个提交未推送' : '')
    : pendingRepoN ? '已提交、还没推送：' + pendingAll + ' 个提交 · 分属 ' + pendingRepoN + ' 个仓库'
      : total ? '勾选的 ' + total + ' 个文件这一步都轮不到'
        : (unknownRepos ? '领先数未上报：' + unknownRepos + ' 个仓库（不当成没有未推送）' : '这些仓库没有未推送的提交');
  $('#vcGroups').innerHTML = note + out.join('');
  vcSync();   // 分组算出来了必须同步一次按钮：vcBusy(false) 早于 plan 落位，那时数还是 0
  vcRecentLoad(r);
}
/* 「最近提交说明」：同一个需求往往要改几次，第二、三次点提交时想沿用的就是上一次那句。
   每个仓库各问一次（只读端点，一个字节都不写），按仓库分组列出来，点一条填进上面的输入框。
   「读不到」与「这个仓库真的一次都没提交过」分开念——后端 note 说的就是这件事，界面不许把它压成空白。 */
const VC_RECENT_N = 10;
async function vcRecentLoad(plan) {
  const seq = vcCtx.seq;
  // 只问「这一步有活要干」的仓库：整组文件都 clean 的仓库没有下一步，为它起一条 git log 纯属白等
  // （这批勾选以前落在十几个仓库时，预检完还要再挨个读说明，就是这里拖的）。
  const gs = (plan.groups || []).filter(g => g && g.repo
    && (g.files || []).some(x => x.bucket === 'add' || x.bucket === 'commit'));
  const sum = $('#vcRecentSum'), body = $('#vcRecentBody');
  if (!gs.length) {
    sum.textContent = (plan.groups || []).some(g => g && g.repo)
      ? '从最近提交说明里挑一条（这一步没有仓库有活要干，不必读它们的说明）'
      : '从最近提交说明里挑一条（这一批勾选没落进任何仓库，没有可沿用的说明）';
    body.innerHTML = '';
    return;
  }
  sum.textContent = `从最近提交说明里挑一条（这一步有活要干的 ${gs.length} 个仓库，各最近 ${VC_RECENT_N} 条）…`;
  const rs = await Promise.all(gs.map(g => jget('/api/vcs/log?limit=' + VC_RECENT_N + '&path=' + encodeURIComponent(g.repo))
    .catch(e => ({ error: String((e && e.message) || e) }))));
  if (!vcCurrent(seq)) return;   // 期间又开了一次弹窗：这一份作废，别把上一批仓库的说明列到新窗口里
  const blocks = [];
  let n = 0;
  rs.forEach((r, i) => {
    const name = gs[i].repoName || gs[i].repo;
    if (r.error) {
      blocks.push(`<div class="vcrrepo"><b>${esc(name)}</b><span class="err">读不到最近说明：${esc(r.error)}</span></div>`);
      return;
    }
    const es = r.entries || [];
    if (!es.length) {
      blocks.push(`<div class="vcrrepo"><b>${esc(name)}</b><span class="muted small">${esc(r.note || '这个仓库没有可沿用的说明（后端没给原因）')}</span></div>`);
      return;
    }
    n += es.length;
    blocks.push(`<div class="vcrrepo"><b>${esc(name)}</b><span class="muted small">${esc(r.kind || '类型未上报')} · ${es.length} 条</span></div>`
      + es.map(e => `<div class="vcrline" tabindex="0" data-vcs-act="use-msg" data-msg="${escA(e.subject)}"
          title="点一下把这句填进上面的提交说明（${escA(e.rev + ' · ' + e.author + ' · ' + e.when)}）">
          <span class="muted small">${esc(e.rev)} · ${esc(e.when)} · ${esc(e.author)}</span>${esc(e.subject)}</div>`).join(''));
  });
  body.innerHTML = blocks.join('');
  sum.textContent = `从最近提交说明里挑一条（这一步有活要干的 ${gs.length} 个仓库 · 共 ${n} 条 · svn 取服务器最新历史，点一条填进上面的输入框）`;
}
/** 拉取某个仓库的结果 → 一块卡：跑没跑命令、原话、冲突行、拉完之后的仓库事实。 */
function vcUpdateCard(c) {
  const conf = c.conflicts || [];
  const cls = !c.ok ? 'err' : (conf.length ? 'warn' : 'ok');
  const mark = c.ok && !conf.length ? '✓ ' : (c.ok ? '! ' : '× ');
  const head = !c.command ? '没有拉取' : (c.ok ? (conf.length ? '已拉取，但有 ' + conf.length + ' 处冲突要处理' : '已拉取') : '没拉取成功');
  return `<div class="box ${cls}"><b>${mark}${esc(head)} · ${esc(c.repoName || c.repo || '?')}（${esc(c.kind || '?')}）</b>
    <div class="muted small">跑的命令：${c.command ? '<code>' + esc(c.command) + '</code>' : '（没有执行命令，所以没有命令）'}</div>
    ${c.scope ? '<div class="muted small"><b>' + esc(c.scope) + '</b></div>' : ''}
    ${c.note ? '<div class="muted small">' + esc(c.note) + '</div>' : ''}
    ${conf.length ? '<div class="muted small">冲突行：' + esc(conf.join('；')) + '</div>' : ''}
    <div class="muted small" style="white-space:pre-wrap">${esc(c.ok ? (c.out || '（命令没有输出）')
        : (c.err || c.out || '（命令没有输出，也没有报错）'))}</div>
    ${c.info ? '<div class="vcinfo">' + esc(vcInfoLine(c.info)) + '</div>' : ''}</div>`;
}
/** 点一条最近说明填进输入框：原来那句被替换掉这件事要写在脸上，不许悄悄换。 */
function vcUseMsg(msg) {
  const t = $('#vcMsg');
  const old = (t.value || '').trim();
  const cut = (s) => (s.length > 60 ? s.slice(0, 60) + '…' : s);
  $('#vcMsgFrom').textContent = old && old !== msg.trim()
    ? `已把原来那句「${cut(old)}」换成这一条（要换回去自己改）`
    : '已把这一条填进提交说明，可以直接改几个字再用。';
  t.value = msg;
  t.focus();
}
/** 「先拉取更新」：这一步真的会改工作区里的文件，所以只在用户点它的时候跑，绝不并进提交那一步。 */
async function vcUpdate() {
  if (vcCtx.busy) return;
  if (!vcCtx.paths.length) return vcErr('已经没有勾选的文件了：关闭这一层，重新勾选后再来。');
  const seq = vcCtx.seq, runSeq = ++vcCtx.runSeq, paths = vcCtx.paths.slice();
  const current = () => vcCurrent(seq, runSeq);
  vcBusy(true);
  $('#vcErr').hidden = true;
  $('#vcOut').innerHTML = '<div class="muted small" style="padding:6px 2px">'
    + '正在按仓库把服务器最新的文件拿下来（git 只跑 pull --ff-only，svn 跑 update），网络慢的话要等十几秒…</div>';
  let r;
  try { r = await jpost('/api/vcs/update', { paths }, riskHdr('vcs.update')); }
  catch (e) {
    if (!current()) return;
    vcBusy(false); $('#vcOut').innerHTML = '';
    vcErr('拉取请求失败：' + (e && e.message || e));
    return;
  }
  if (!current()) return;
  if (!r || r.error) {
    vcBusy(false); $('#vcOut').innerHTML = '';
    vcErr((r && r.error) || '后端没给原因（这一步可能没执行，先看服务日志）');
    return;
  }
  const out = (r.groups || []).map(vcUpdateCard);
  if ((r.skipped || []).length) {
    out.push('<div class="box warn"><b>这些路径没落进仓库，不参与拉取</b><div class="muted small">'
      + r.skipped.map(s => esc((s.path || '') + '：' + (s.reason || ''))).join('<br>') + '</div></div>');
  }
  $('#vcOut').innerHTML = out.join('');
  // 拉下来的可能就是工作区里那些文件本身：清单与配色必须重问一遍，不然屏幕上还是拉取前的状态。
  // 刷新失败也不能吞掉已经完成的拉取回执；预检仍继续，按钮由 vcPlan 解锁。
  try { await fsInvalidate(); }
  catch (e) {
    if (current()) $('#vcOut').insertAdjacentHTML('beforeend',
      '<div class="box warn"><b>拉取已完成，但文件状态刷新失败</b><div class="muted small">'
      + esc((e && e.message) || e) + '</div></div>');
  }
  if (!current()) return;
  await vcPlan();
}
/** 一次动作（加入/提交/推送）在某仓库的结果 → 一块卡：动了哪几个、轮不到的为什么、命令原话。 */
function vcGroupCard(c, action) {
  const done = c.done || [], blocked = c.blocked || [];
  const isPush = action === '推送';
  const okLine = isPush ? (c.ok ? '已推送' : '没推送')
    : (c.ok ? '已' : '没') + action + (c.ok && !done.length ? '（这个仓库没有文件被改动）' : '');
  return `<div class="box ${c.ok ? 'ok' : 'err'}"><b>${c.ok ? '✓ ' : '× '}${esc(okLine)} · ${esc(c.repoName || c.repo || '?')}（${esc(c.kind || '?')}）</b>
    ${isPush ? `<div class="muted small">跑的命令：${c.command ? '<code>' + esc(c.command) + '</code>' : '（没有执行命令，所以没有命令）'}</div>` : ''}
    ${!isPush && done.length ? '<div class="muted small">' + done.length + ' 个文件：'
        + esc(done.map(p => String(p).split(/[\\/]/).pop()).join('、')) + '</div>' : ''}
    ${!isPush && blocked.length ? '<div class="muted small">轮不到的 ' + blocked.length + ' 个：'
        + esc(blocked.map(b => (b.rel || '') + '（' + (b.reason || '没给原因') + '）').join('；')) + '</div>' : ''}
    <div class="muted small" style="white-space:pre-wrap">${esc(c.ok ? (c.out || '（命令没有输出）')
        : (c.err || c.out || '（命令没有输出，也没有报错）'))}</div>
    ${c.info ? '<div class="vcinfo">' + esc(vcInfoLine(c.info)) + '</div>' : ''}
    ${isPush && !c.ok ? `<div class="row" style="padding-top:6px">
        <button type="button" class="ghost mini" data-vcs-act="push-now-repo" data-repo="${escA(c.repo || '')}"
          title="只把这一条仓库再推一次；不要关掉这一层重来">继续推送</button>
        ${Number(c.info && c.info.ahead) > 0 ? `<button type="button" class="ghost mini"
          data-vcs-act="undo-commit-repo" data-repo="${escA(c.repo || '')}" data-ahead="${Number(c.info.ahead)}"
          title="撤销这个仓库还没推送的本地提交（git reset --soft 上游）：改动全部留在暂存区，文件不会丢；已推上去的提交不受影响">取消 commit…</button>` : ''}
      </div>` : ''}</div>`;
}
/** ①②③ 共用的执行入口：action='add'|'commit'|'push'。
 *  ③ 分两种口径：这一轮有能提交的文件 → 先提交再推送（老口径）；
 *  这一轮没有要提交的文件 → <b>只推送</b>，把已经提交、还没推送的提交直接推上去——
 *  绝不为了推一次而「撤销提交再重提」，那正是用户报的坑。 */
async function vcRun(action) {
  if (vcCtx.busy) return;
  const seq = vcCtx.seq, runSeq = ++vcCtx.runSeq;
  const scope = vcCtx.scope, taskId = vcCtx.taskId;
  const paths = vcCtx.paths.slice(), repos = (vcCtx.repos || []).slice(), plan = vcCtx.plan;
  const msg = ($('#vcMsg').value || '').trim();
  const current = () => vcCurrent(seq, runSeq);
  const c = vcCounts();
  // 没有勾选文件也能推：按仓库问的这一路只认 repos。
  const pushOnly = action === 'push' && c.commit === 0;
  if (!paths.length && !(pushOnly && repos.length)) {
    return vcErr(action === 'push'
      ? '没有可推送的仓库：关闭这一层，按仓库或勾选文件再来。'
      : '已经没有勾选的文件了：关闭这一层，重新勾选后再来。');
  }
  if (action !== 'add' && c.commit > 0 && !msg) {
    vcErr('提交说明不能为空：写清这次提交了什么再点确认。');
    $('#vcMsg').focus();
    return;
  }
  vcBusy(true);
  $('#vcErr').hidden = true;
  const doing = { add: '正在把勾选里还没纳入版本管理的文件登记进 git / svn…',
    commit: '正在提交，git / svn 可能要等几秒…',
    push: pushOnly ? '正在推送已经提交、还没推送的提交（不撤销、不重提），可能要等十几秒…'
      : '正在提交，提交成功后再推送，可能要等十几秒…' }[action];
  $('#vcOut').innerHTML = '<div class="muted small" style="padding:6px 2px">' + doing + '</div>';
  let res = null, pushRes = null;
  try {
    if (action === 'add') res = await jpost('/api/vcs/add', { paths }, riskHdr('vcs.add'));
    else if (action === 'commit') res = await jpost('/api/vcs/commit', { message: msg, paths }, riskHdr('vcs.commit'));
    else if (pushOnly) {
      // 这一轮没有要提交的：不要再拿空文件去 commit，直接把已经提交的提交推上去。
      pushRes = await jpost('/api/vcs/push', { paths, repos }, riskHdr('vcs.push'));
      if (!current()) return;
    } else {
      res = await jpost('/api/vcs/commit', { message: msg, paths }, riskHdr('vcs.commit'));
      if (!current()) return;
      if (res && !res.error) {
        // 有一组「本该提交」却没提交成功 → 不推。判据来自请求发起时的计划快照，
        // 不能读当前 vcCtx.plan——await 期间用户可能已经换了另一批文件。
        const expect = new Set(((plan || {}).groups || []).filter(g => g.kind === 'git'
          && (g.files || []).some(x => x.bucket === 'commit')).map(g => g.repo));
        const failed = (res.groups || []).filter(x => x.kind === 'git' && expect.has(x.repo) && !x.ok);
        if (failed.length) {
          pushRes = { error: '有 ' + failed.length + ' 个仓库这次没提交成功，推送这一步没有执行：'
            + failed.map(x => x.repoName || x.repo).join('、') + '。把提交修好再点一次。' };
        } else {
          pushRes = await jpost('/api/vcs/push', { paths, repos }, riskHdr('vcs.push'));
          if (!current()) return;
        }
      }
    }
  } catch (e) {
    if (!current()) return;
    vcBusy(false);
    $('#vcOut').innerHTML = '';
    vcErr((action === 'add' ? '加入' : action === 'commit' ? '提交' : (pushOnly ? '推送' : '提交或推送'))
      + '请求失败：' + (e && e.message || e));
    return;
  }
  if (!current()) return;
  // 只推送这一路没有 commit 回包，不能拿「res 为空」当失败。
  if (!pushOnly && (!res || res.error)) {
    vcBusy(false);
    $('#vcOut').innerHTML = '';
    vcErr((res && res.error) || '后端没给原因（这一步可能没执行，先看服务日志）');
    return;
  }
  const out = [];
  if (!pushOnly) {
    (res.groups || []).forEach(x => out.push(vcGroupCard(x, action === 'add' ? '加入版本管理' : '提交')));
    if ((res.skipped || []).length) {
      out.push('<div class="box warn"><b>这些路径没进这一步</b><div class="muted small">'
        + res.skipped.map(s => esc((s.path || '') + '：' + (s.reason || ''))).join('<br>') + '</div></div>');
    }
  } else {
    out.push('<div class="box info"><b>这一轮没有要提交的文件</b>'
      + '<div class="muted small">没有撤销提交、也没有重新提交——只把已经提交、还没推送的提交推到各仓库自己的上游。</div></div>');
  }
  if (action === 'push') {
    if (pushRes && pushRes.error) out.push('<div class="box err"><b>没有推送</b><div class="muted small">'
      + esc(pushRes.error) + '</div></div>');
    else if (pushRes) (pushRes.groups || []).forEach(x => out.push(vcGroupCard(x, '推送')));
    else out.push('<div class="box warn"><b>没有推送</b><div class="muted small">'
      + (pushOnly ? '推送这一步没拿到回包，先看服务日志。' : '提交这一步就没成功，推送没有执行。') + '</div></div>');
  }
  // 真提交进去的那些当场从<b>请求所属的那一份</b>勾选里摘掉；失败的与「轮不到」的原样留着。
  if (!pushOnly && action !== 'add') {
    const doneKeys = new Set();
    (res.groups || []).forEach(g => (g.done || []).forEach(p => doneKeys.add(normAbs(String(p)))));
    if (doneKeys.size) {
      const sel = scope === 'task' ? taskSel.get(taskId) : fsSel;
      if (sel) [...sel.keys()].forEach(k => { if (doneKeys.has(k)) sel.delete(k); });
      vcCtx.paths = vcCtx.paths.filter(p => !doneKeys.has(normAbs(p)));
      out.push('<div class="box info"><b>已从勾选里去掉 ' + doneKeys.size
        + ' 个刚提交的文件</b><div class="muted small">提过的文件不再跟着下一批勾选走；要再动它们，回清单重新勾。</div></div>');
    }
  }
  $('#vcOut').innerHTML = out.join('');
  // 两边勾选条按最新状态刷；磁盘状态、文件树与任务改动清单只走 fsInvalidate 一个失效口。
  fsApplySel();
  if (scope === 'task') taskApplySel(taskId);
  try { await fsInvalidate(); }
  catch (e) {
    if (current()) $('#vcOut').insertAdjacentHTML('beforeend',
      '<div class="box warn"><b>操作已完成，但文件状态刷新失败</b><div class="muted small">'
      + esc((e && e.message) || e) + '</div></div>');
  }
  if (!current()) return;
  // 勾选摘光了也照样重问：仓库根还记着，要看到「提交完留下的那些没推送的提交」——
  // 这一问正是让 ③ 在提交后仍然能推的关键，不再出现「只能撤销提交再重提」。
  if (vcCtx.paths.length || (vcCtx.repos || []).length) await vcPlan();
  else {
    vcCtx.plan = null; vcBusy(false);
    $('#vcGroups').innerHTML = '<div class="box ok"><b>这一步没有留下可再看的内容</b>'
      + '<div class="muted small">勾选与仓库都清空了；要再动别的文件，回清单重新勾。</div></div>';
  }
}
/** 「继续推送」：只推点名的那一个仓库。推送失败卡片、未推送清单上都是这一条，
 *  不用关掉提交层、也不用把别的仓库一起重推。 */
async function vcPushRepo(repo) {
  if (vcCtx.busy || !repo) return;
  const seq = vcCtx.seq, runSeq = ++vcCtx.runSeq;
  const current = () => vcCurrent(seq, runSeq);
  vcBusy(true);
  $('#vcErr').hidden = true;
  $('#vcOut').innerHTML = '<div class="muted small" style="padding:6px 2px">正在推送 '
    + esc(baseName(repo)) + ' 到它自己配置的上游，可能要等十几秒…</div>';
  let r;
  try { r = await jpost('/api/vcs/push', { repos: [repo] }, riskHdr('vcs.push')); }
  catch (e) {
    if (!current()) return;
    vcBusy(false); $('#vcOut').innerHTML = '';
    vcErr('推送请求失败：' + (e && e.message || e));
    return;
  }
  if (!current()) return;
  vcBusy(false);
  if (!r || r.error) {
    $('#vcOut').innerHTML = '';
    vcErr((r && r.error) || '推送没拿到回包（先看服务日志）');
    return;
  }
  const out = ['<div class="box info"><b>只推了这一个仓库</b><div class="muted small">'
    + esc(baseName(repo)) + ' · 其余仓库这一步没动</div></div>'];
  (r.groups || []).forEach(x => out.push(vcGroupCard(x, '推送')));
  $('#vcOut').innerHTML = out.join('');
  // 推成功后领先数变了：预检重问一次，未推送清单与 ③ 的按钮跟着收口。
  if (vcCtx.plan) await vcPlan();
}
/** 「取消 commit」：只撤还没推送的本地提交（git reset --soft 上游），改动全留在暂存区。
 *  这是写本地历史，必须先让用户确认；从改动清单或提交层点都走这一条。 */
async function vcUndoCommit(repo, ahead) {
  if (vcCtx.busy || !repo) return;
  const n = Number(ahead) || 0;
  if (!n) { ahSay('这个仓库没读清「还有几个提交没推送」，先刷新一次再取消'); return; }
  const name = baseName(repo);
  const ok = await ahConfirm('取消 ' + name + ' 上 ' + n + ' 个还没推送的提交？\n\n'
    + '执行：git reset --soft <上游>\n'
    + '改动不会丢：提交撤销后，文件改动全部留在暂存区，可以改说明重新提交。\n'
    + '已经推上去的提交不受影响，也不会碰别人的提交。');
  if (!ok) return;
  const modalOpen = !$('#vcModal').hidden;
  vcBusy(true);
  if (modalOpen) $('#vcErr').hidden = true;
  let r;
  try { r = await jpost('/api/vcs/undo-commit', { repos: [repo] }, riskHdr('vcs.undo-commit')); }
  catch (e) {
    vcBusy(false);
    const msg = '取消提交请求失败：' + (e && e.message || e);
    if (!$('#vcModal').hidden) vcErr(msg); else ahSay(msg);
    return;
  }
  vcBusy(false);
  if (!$('#vcModal').hidden) {
    if (!r || r.error) { vcErr((r && r.error) || '取消提交没拿到回包'); return; }
    const out = [`<div class="box ${r.ok ? 'ok' : 'warn'}"><b>${r.ok ? '已取消提交' : '有仓库没取消'}</b>
      <div class="muted small">git reset --soft 把还没推送的提交退回暂存区；改动不丢，改说明可以重新提交。</div></div>`];
    (r.groups || []).forEach(c => out.push(`<div class="box ${c.ok ? 'ok' : 'err'}">
      <b>${c.ok ? '✓ 已取消' : '× 没取消'} · ${esc(c.repoName || c.repo || '?')}</b>
      <div class="muted small">撤下 ${Number(c.commits) || 0} 个提交 · 上游 ${esc(c.upstream || '未上报')}</div>
      <div class="muted small">跑的命令：${c.command ? '<code>' + esc(c.command) + '</code>' : '（没有执行命令，所以没有命令）'}</div>
      <div class="muted small" style="white-space:pre-wrap">${esc(c.ok ? (c.out || '（命令没有输出）')
        : (c.err || c.out || '（命令没有输出，也没有报错）'))}</div>
      ${c.info ? '<div class="vcinfo">' + esc(vcInfoLine(c.info)) + '</div>' : ''}</div>`));
    $('#vcOut').innerHTML = out.join('');
    if (vcCtx.paths.length || (vcCtx.repos || []).length) await vcPlan();
  } else {
    if (!r || r.error) { ahSay('取消失败：' + ((r && r.error) || '接口没回话')); return; }
    const g = (r.groups || [])[0] || {};
    if (g.ok) ahSay('已取消 ' + (Number(g.commits) || n) + ' 个还没推送的提交，改动留在暂存区（文件没丢）', true);
    else ahSay('没取消：' + (g.err || '仓库没给原因'));
  }
  // 提交没了 → 文件回到「有改动」：清单、文件树、编辑器左栏一起重问。
  try { await fsInvalidate(); }
  catch (e) { ahSay('提交已取消，但改动状态刷新失败：' + (e && e.message || e)); }
}
$('#vcGo').onclick = () => vcRun('commit');
$('#vcAdd').onclick = () => vcRun('add');
$('#vcPush').onclick = () => vcRun('push');
$('#vcPlanBtn').onclick = () => vcPlan();
$('#vcPull').onclick = () => vcUpdate();
function vcClose() {
  if (vcCtx.busy) return;
  vcCtx.seq++; vcCtx.runSeq++;   // 作废还没回来的最近提交说明等只读请求
  hideModal($('#vcModal'));
}
$('#vcClose').onclick = vcClose;

/** 一个 hunk 拆成左右两栏：改前＝去掉新增行，改后＝去掉删除行，行数不等时补空行对齐。 */
function hunkSide(h) {
  const L = (h.lines || []).filter(x => x.kind !== 'add');
  const R = (h.lines || []).filter(x => x.kind !== 'del');
  const n = Math.max(L.length, R.length);
  while (L.length < n) L.push({ kind: 'blank', old: '', new: '', text: '' });
  while (R.length < n) R.push({ kind: 'blank', old: '', new: '', text: '' });
  /** 每一侧自己带一颗复制钮：这一侧只有这几行，就只拷这几行，不含行号也不打头那个 +／−。
      整份文件的正文不归它管——那是「打开全文对比」里那两颗按钮的活。 */
  const btn = (side, what) => `<button type="button" class="ghost mini hunksidecopy" data-sidecopy="${side}"
      title="复制${what}这一侧这个改动块的几行正文（不含行号、不含开头的 +／− 记号，补位的空行也不带）。只是这一块，不是整份文件；要整份请点「打开全文对比」里那一栏的复制。">复制这一侧</button>`;
  return `<div class="hunk">
      <div class="side old"><div class="hd"><span class="hdtxt">改前 · 原第 ${h.oldStart || 0} 行起</span>${btn('old', '改前')}</div>${L.map(l => lnRow(l, 'old')).join('')}</div>
      <div class="side new"><div class="hd"><span class="hdtxt">改后 · 新第 ${h.newStart || 0} 行起</span>${btn('new', '改后')}</div>${R.map(l => lnRow(l, 'new')).join('')}</div>
    </div>`;
}

function lnRow(l, side) {
  const k = l.kind === 'add' ? 'add' : l.kind === 'del' ? 'del' : l.kind === 'blank' ? 'blank' : '';
  const no = side === 'old' ? (l.old || '·') : (l.new || '·');
  const sign = l.kind === 'add' ? '+' : l.kind === 'del' ? '−' : ' ';
  return `<div class="ln ${k}"><span class="no">${esc(String(no))}</span><span>${esc(sign + (l.text || ''))}</span></div>`;
}

/** 采纳交付物（W1）：预检与落地是两次请求，界面上就是两次点击——不允许一键直接写用户工程。 */
function wireApply(id) {
  const out = (html) => { const o = document.querySelector('#applyOut'); if (o) o.innerHTML = html; };
  // 回执只写进「还是这条任务」的面板（审查修复）：预检在途切到任务 B 时，A 的回执（含确认按钮）
  // 不再出现在 B 的详情下面——闭包里的 id 还是 A，会对不上而丢掉。
  const mine = () => { const o = document.querySelector('#applyOut'); return o && o.dataset.tid === id ? o : null; };
  const show = (r) => {
    if (r.error) {
      return `<div class="box err"><b>${esc(r.errorTitle || '不能落地')}</b>${esc(r.error)}
        ${r.note ? `<div class="muted">${esc(r.note)}</div>` : ''}
        <div class="muted">分类：${esc(r.errorKind || 'unknown')}</div>
        ${r.advice ? `<div class="muted">${esc(r.advice)}</div>` : ''}</div>`;
    }
    const c = r.check || {}, ap = r.apply || {};
    const files = (r.files || []).map(f => `<code>${esc(f)}</code>`).join(' ');
    const where = r.applyDir && r.applyDir !== r.workdir
      ? `${esc(r.applyDir)}（仓库根，比你选的工作目录高一层）` : esc(r.workdir);
    const repoBits = (r.repos || []).length
      ? `<div class="muted small">归属仓库：${(r.repos || []).map(x => esc((x.rel === '.' ? '本目录' : x.rel) + ' ' + (x.label || x.kind))).join('　·　')}</div>` : '';
    if (r.stage === 'precheck') {
      return `<div class="box ok"><b>预检通过</b>：这份 patch 现在能干净落进 ${where}，共 ${ (r.files || []).length } 个文件：${files}
        ${repoBits}
        ${r.applyDirNote ? `<div class="muted">${esc(r.applyDirNote)}</div>` : ''}
        <div class="muted">工作区还没被改动。点「确认写入工作区」才真写。</div></div>`;
    }
    if (r.stage === 'applied') {
      return `<div class="box ok"><b>已写入</b>：git apply 完成，改动留在工作区里（没 add、没 commit）。
        ${repoBits}
        <div class="muted">现在版本管理里的变更条目数：${(r.changedFiles || []).length}。要回退就在你自己的终端里按各家版本管理的办法来（git：<code>git checkout -- 文件</code>；svn：<code>svn revert 文件</code>）。</div></div>`;
    }
    return `<div class="box info"><b>${esc(r.stage || '')}</b>${c.err ? esc(c.err) : ''}${ap.err ? esc(ap.err) : ''}</div>`;
  };
  const btn = document.querySelector('#applyBtn'), go = document.querySelector('#applyGo');
  if (!btn) return;
  const ao = document.querySelector('#applyOut'); if (ao) ao.dataset.tid = id;   // 回执归属标记（审查修复）
  btn.onclick = async () => {
    btn.disabled = true; btn.textContent = '预检中…';
    let r;
    try { r = await jpost('/api/tasks/' + id + '/apply', {}); }
    catch (e) { r = { error: '请求失败：' + ((e && e.message) || e) }; }
    finally { btn.disabled = false; btn.textContent = '预检：能不能干净落地'; }
    const o = mine(); if (!o) return;
    o.innerHTML = show(r);
    if (r.ok && r.stage === 'precheck') { go.hidden = false; go.focus(); }
  };
  go.onclick = async () => {
    go.disabled = true; go.textContent = '写入中…';
    let r;
    try { r = await jpost('/api/tasks/' + id + '/apply', { confirm: true }, riskHdr('tasks.apply')); }
    catch (e) { r = { error: '请求失败：' + ((e && e.message) || e) }; }
    finally { go.disabled = false; go.textContent = '确认写入工作区'; }
    const o = mine(); if (!o) return;
    o.innerHTML = show(r);
    go.hidden = true;
    // 写盘成功＝盘被平台动过：走唯一失效口，树、清单和编辑器页签一起按最新的盘重来
    if (r && r.ok) fsInvalidate();
    // 不重开详情：结果块里刚写的「已写入」会被重新渲染冲掉，用户反而看不到自己刚做了什么
    await refreshTasks();
  };
}

/* 连续的同类型流式增量（回复/思考）合并进同一个块，整体重渲染。
   一条 SSE delta 一个 Markdown 块会把表格、代码围栏从中间劈断。
   这里只画 DOM，不再顺手画恒显条、也不再判「要不要跟到底」——那些是每批一次的活，见下面 tlBatchOf。 */
function appendEvent(tl, e) {
  const buf = tl.__buf;
  // 计数与「最新一步」先办，再进合并分支：原先这条写在合并 return 之后，
  // 于是连续增量合并进来的那些帧一条都不计数（第 8 轮 1252 条事件里少了 344 条），
  // 更要命的是 lastTs 也不刷新——正文一直在往里流，恒显那条却判定「多久没收到新输出」，
  // 能在人眼前正在出字的时候弹出「可能卡住了」。
  if (liveSt) {
    // 状态事件带的就是那个状态词（queued/running/succeeded…）：收到就翻牌，
    // 否则跑完了这条恒显还停在「执行中 · 已跑 xx」，计时一直涨，等于另一种开盲盒。
    if (e.type === 'status' && ST_ZH[e.text]) liveSt.state = e.text;
    liveSt.count++; liveSt.lastTs = e.ts || Date.now();
    liveSt.lastKind = EV_ZH[e.type] || e.type; liveSt.lastText = clip(e.text || '', 90);
  }
  if (buf && buf.type === e.type && ['message', 'thought'].includes(e.type)) {
    buf.text += e.text || '';
    const v = buf.node.querySelector('.v');
    v.innerHTML = looksMd(buf.text) ? mdBox(buf.text) : esc(buf.text);
    return;
  }
  const node = evNode(e, tl.dataset.tid || '');
  tl.appendChild(node);
  tl.__buf = { type: e.type, text: e.text || '', node };
}

/* 回放（打开详情、点「加载后面」）：把连续的同类型正文（回复/思考）先合并成整块再一次成形，
   整段用 DocumentFragment 一次接上。直播那条路（appendEvent）一条一条画是为了边收边出字，
   回放没有这个必要——逐条画时每个增量都要把整块 Markdown 重渲染一遍，500 条事件实测要重画 221 次。
   画出来的块与直播合并后的结果同一个样子：同一个头（首条的时间与类型）、同一份拼好的正文。
   回放阶段 liveSt 是空的，计数不在这里做（liveFromTask 随后按份数一次性算）。 */
function tlReplay(tl, events) {
  if (!events || !events.length) return;
  const tid = tl.dataset.tid || '';
  const frag = document.createDocumentFragment();
  let i = 0;
  while (i < events.length) {
    const e = events[i];
    let text = e.text || '';
    let j = i + 1;
    if (e.type === 'message' || e.type === 'thought') {
      while (j < events.length && events[j].type === e.type) { text += events[j].text || ''; j++; }
    }
    try {
      const node = evNode(j > i + 1 ? Object.assign({}, e, { text }) : e, tid);
      frag.appendChild(node);
      tl.__buf = { type: e.type, text, node };
    } catch { /* 一条坏事件不许拖垮整段回放 */ }
    i = j;
  }
  tl.appendChild(frag);
}

/** 已结束轮次的「后面还有 N 步」：这一轮没有什么直播可看，剩下的按需取，不自动续推。
    按钮做成一个节点插在时间线末尾（不是 #tl 的子节点，tlTrim 折叠时不会把它当一步折走）。 */
function tlMorePaint(tl, t) {
  const old = tl.parentElement && tl.parentElement.querySelector('.tlmore');
  if (old) old.remove();
  const shown = (t.events || []).length + (tl.__more || 0);
  const left = Math.max(0, (Number(t.eventCount) || shown) - shown);
  if (!left) return;
  const box = document.createElement('div');
  box.className = 'tlmore';
  const b = document.createElement('button');
  b.className = 'ghost mini';
  b.title = '这一轮已经跑完，后面的事件不再自动续推（大轮次续推二十多秒、每批都卡一下）。点一次取后面 500 步，取完为止。';
  b.textContent = `后面还有 ${left} 步没画在屏幕上 · 加载后面 ${Math.min(500, left)} 步`;
  b.onclick = async () => {
    const id = selId;
    b.disabled = true; b.textContent = '正在取后面的…';
    let evs = null;
    try { evs = await jget('/api/tasks/' + encodeURIComponent(id) + '/events?after=' + (tl.__seq || 0) + '&limit=500'); }
    catch { /* 网络抖一下：按钮还原，再点一次 */ }
    if (selId !== id || currentTask !== t || !document.body.contains(tl)) return;   // 期间换了轮次：这趟作废
    if (!evs || !evs.length) { tlMorePaint(tl, t); return; }
    box.remove();
    const keep = tl.__seq;
    tlReplay(tl, evs);
    tl.__more = (tl.__more || 0) + evs.length;
    tl.__seq = evs.reduce((m, e) => Math.max(m, Number(e.seq) || 0), keep);
    tlMorePaint(tl, t);
  };
  box.appendChild(b);
  tl.insertAdjacentElement('afterend', box);
}

/* ================= 时间线一帧一批（第 8 轮把浏览器卡死的根因） =================
   实测：会话 s-5fb01bf3 的第 8 轮（t-606a1ea9）1252 条事件、#tl 铺出 642 个节点 / 1.45MB DOM。
   原先每来一条事件都做两件事：①重画那一块的 innerHTML ②读 tl.scrollHeight 判断「要不要跟到底」。
   ①刚把整棵时间线的布局写脏，②就当场强制同步布局——无头 Edge 在同一份 DOM 上对照量过：
     写后立刻读 164.5ms/帧；只写不读 1.3ms/帧；只追加一小段但仍读一次 137ms/帧；布局干净时只读 0ms。
   也就是说贵的不是 Markdown 渲染，是「写脏了马上读」。CPU 采样里那条 52045ms 的长任务自耗时
   全落在 SSE 回调本身（appendEvent 全部加起来才 1.1s），50ms 的心跳本该 1172 拍只跳出 84 拍，
   人看到的就是整页不动。
   改法两条一起：①事件先进队列，最快每 TL_PAINT_MS 画一批；②「跟到底」不再靠每帧读几何，
   改由 #tl 自己的 scroll 事件记一个 stick 标志（布局在那时是干净的，读它不花钱），
   每批末尾只在 stick 为真时写一次 scrollTop。③再加一道封顶：只要屏幕上的节点数超过 TL_MAX（直播在长、
   打开老轮次时补推在长，都算），就把最老的折进顶部一个可点开的 <details>，收起时不参与布局。
   一次性铺出来的那 500 条初始回放不折——刚点开的这一轮要先能从头读；折叠只发生在后续长出来的那些上。 */
const TL_PAINT_MS = 120;   // 一批最多等 120ms：流式看起来仍是连续出字，但重画频率从每帧降到每秒 ~8 次
const TL_MAX = 400, TL_KEEP = 300;   // 屏幕上的节点数超过 TL_MAX 就折最老的，折完留 TL_KEEP 条在屏
const tlBatch = { tl: null, q: [], timer: 0, stick: true, dirty: false };

function tlFlush() {
  tlBatch.timer = 0;
  const tl = tlBatch.tl;
  if (!tl) return;
  const q = tlBatch.q; tlBatch.q = [];
  for (const e of q) { try { appendEvent(tl, e); } catch (err) { } }
  if (q.length) { tlTrim(tl); tlBatch.dirty = true; }
  if (liveSt) paintLive();          // 恒显条每批一次，而不是每条事件一次
  if (tlBatch.stick && tlBatch.dirty) {
    tl.scrollTop = tl.scrollHeight;  // 整批只读这一次几何
    tlBatch.dirty = false;
  }
}
/** 把一条事件排进当前这批。换了时间线节点（切页签/重开详情）就重新起一批。 */
function pushEvent(tl, e) {
  if (tlBatch.tl !== tl) { tlBatch.tl = tl; tlBatch.q = []; tlBatch.stick = true; tlBatch.dirty = true; }
  tlBatch.q.push(e);
  if (!tlBatch.timer) tlBatch.timer = setTimeout(tlFlush, TL_PAINT_MS);
}
/** 这一轮的时间线换新节点：把上一轮的排队清掉，否则旧事件会画进新节点。 */
function tlReset(tl) {
  if (tlBatch.timer) { clearTimeout(tlBatch.timer); tlBatch.timer = 0; }
  tlBatch.tl = tl; tlBatch.q = []; tlBatch.stick = true; tlBatch.dirty = false;
}
/**
 * 超出封顶就把最老的若干条折进顶部一个 details。
 * 只收不丢：内容还在这棵树里（点开就在，也不改一个字），只是不再参与布局。
 * 正在流式的那一块永远是最新的节点，落在保留段里，不会被折走。
 */
function tlTrim(tl) {
  let fold = tl.querySelector(':scope > .tlfold');
  const visible = () => [...tl.children].filter(n => n !== fold).length;
  if (visible() <= TL_MAX) {
    if (fold && !fold.open && fold.querySelector('.tlheld').children.length === 0) fold.remove();
    return;
  }
  if (!fold) {
    fold = document.createElement('details');
    fold.className = 'tlfold';
    fold.innerHTML = '<summary></summary><div class="tlheld"></div>';
    tl.insertBefore(fold, tl.firstChild);
  }
  const held = fold.querySelector('.tlheld');
  const move = visible() - TL_KEEP;
  for (let i = 0; i < move; i++) {
    const n = [...tl.children].find(c => c !== fold);
    if (!n) break;
    held.appendChild(n);
  }
  fold.querySelector('summary').textContent =
    `上面还有 ${held.children.length} 步没画在屏幕上（为了页面不卡；点开就在，一条不少）`;
}

/* 执行中最怕的就是界面只剩一个「执行中」：这条恒显「已跑多久 · 收到几条事件 · 最新一步在干什么」，
   并且长时间没有新输出时明说"可能卡住了"，而不是让人对着空白猜。 */
function liveFromTask(t, events) {
  const evs = (events || []).filter(e => e.type !== 'done');
  const last = evs.length ? evs[evs.length - 1] : null;
  liveSt = {
    id: t.id, state: t.state, startedAt: Number(t.startedAt) || Number(t.createdAt) || 0,
    // 条数念库里的总数：已结束的大轮次屏幕上先只画开头 500 步（其余按需取），
    // 恒显条若写「一共 500 条」就是把「画了 500 条」说成了「只有 500 条」。
    // 在跑的例外：屏幕外那些随后会被直播流逐条推上来（每条 count++），这里得从画了的条数起算，不然会多数一遍。
    count: ['running', 'queued', 'awaiting_approval'].includes(t.state)
      ? evs.length : Math.max(evs.length, Number(t.eventCount) || 0), lastTs: last ? Number(last.ts) : 0,
    lastKind: last ? (EV_ZH[last.type] || last.type) : '（还没有事件）',
    lastText: last ? clip(last.text || '', 90) : '',
  };
  paintLive();
}
function paintLive() {
  const bar = document.getElementById('liveBar');
  if (!bar || !liveSt) return;
  const running = ['queued', 'running', 'awaiting_approval'].includes(liveSt.state);
  const now = Date.now();
  const quiet = liveSt.lastTs ? now - liveSt.lastTs : (liveSt.startedAt ? now - liveSt.startedAt : 0);
  const stale = running && quiet > 45000;
  let html = running
    ? `<b>${ST_ZH[liveSt.state] || liveSt.state}</b> · 已跑 ${fmtMs(now - (liveSt.startedAt || now))} · 已收 ${liveSt.count} 条事件`
      + ` · 最新一步：<b>${esc(liveSt.lastKind)}</b>${liveSt.lastText ? ' ' + esc(liveSt.lastText) : ''}`
    : `<b>${ST_ZH[liveSt.state] || liveSt.state}</b> · 这条一共 ${liveSt.count} 条事件 · 最后一步：${esc(liveSt.lastKind)}`;
  if (stale) html += `<div class="stale">已经 ${fmtMs(quiet)} 没收到任何新输出。这一路 Agent 没吐任何东西，`
    + `可能是卡住或在等一个不会来的输入。再这么安静下去，ACP 通道会按 config/agenthub.yaml 的 acp.idle-timeout-seconds`
    + ` 判成「Agent 卡住不动」并收掉这一轮（判据是连续不出声，不是整轮跑了多久——一直在出帧就不会被掐）；`
    + `收掉时已跑出来的正文留在结果里，标着「部分结果」。不想再等就点上面「取消」，档案会留着。</div>`;
  bar.innerHTML = html;
  bar.className = 'livebar ' + (running ? 'on' : 'done') + (stale ? ' stale' : '');
}
function tickLiveBar() { if (view === 'sessions' && openTab === 'tl' && liveSt) paintLive(); }
/* 工具事件摊成人话：各家给的形状不一样（CLI 是 {"file_path":…}，ACP 是 title + rawInput），
   所以只挑「一眼认得出它在干什么」的那几个字段，剩下的收进可展开的原文，不摊在时间线上。 */
const TOOL_KEY_FIELDS = ['file_path', 'path', 'pattern', 'glob', 'command', 'description',
  'question', 'subagent_type', 'prompt', 'query', 'url', 'dir', 'notebook_path', 'skill'];
function clip(s, n) {
  s = String(s === undefined || s === null ? '' : s).replace(/\s+/g, ' ').trim();
  return s.length > n ? s.slice(0, n) + '…' : s;
}
function toolBrief(dataJson) {
  if (!dataJson) return '';
  let j; try { j = JSON.parse(dataJson); } catch { return clip(dataJson, 200); }
  if (j === null || typeof j !== 'object') return clip(String(j), 200);
  const parts = TOOL_KEY_FIELDS.filter(k => typeof j[k] === 'string' && j[k])
    .map(k => k + ' ' + clip(j[k], 140));
  return parts.length ? parts.join(' · ') : clip(JSON.stringify(j), 200);
}
function resultBrief(dataJson) {
  if (!dataJson) return '';
  let j; try { j = JSON.parse(dataJson); } catch { return clip(dataJson, 240); }
  if (typeof j === 'string') return clip(j, 240);
  if (Array.isArray(j)) return clip(j.map(x => typeof x === 'string' ? x : (x.text || x.content || '')).join(' '), 240);
  const c = j.content !== undefined ? j.content : (j.text !== undefined ? j.text : j.output);
  return clip(typeof c === 'string' ? c : JSON.stringify(c === undefined ? j : c), 240);
}
/** 工具事件的「原文」折叠块：建节点时只放一行 summary，正文等真点开那一刻才成形（第九十二批）。
    以前每条工具事件都先 parse + 美化 + 转义出最多 4000 字塞进 <pre>——一条 500 事件的轮次里
    有两百多个这样的块，合计上百万字符全在 DOM 里躺着，却几乎没人点开；它们拖慢的不只是建节点，
    更有后面每一次布局。原文就挂在 details 节点自己身上（__raw），关掉重开会再画一次，不另存一份。 */
function rawFold(dataJson) {
  if (!dataJson) return '';
  return `<details class="raw" data-raw><summary>原文 ${dataJson.length} 字符（点开看）</summary></details>`;
}
function rawFill(dt) {
  if (dt.__filled || !dt.__raw) return;
  dt.__filled = true;
  let pretty = String(dt.__raw);
  try { pretty = JSON.stringify(JSON.parse(dt.__raw), null, 1); } catch {}
  const cut = pretty.length > 4000 ? pretty.slice(0, 4000) + '\n…[截断]' : pretty;
  const pre = document.createElement('pre');
  pre.textContent = cut;
  dt.appendChild(pre);
}
// toggle 不冒泡，只能在外层用捕获接；界面到处 innerHTML 重画，绑在节点上会被抹掉。
document.addEventListener('toggle', (ev) => {
  const dt = ev.target;
  if (dt && dt.tagName === 'DETAILS' && dt.hasAttribute('data-raw') && dt.open) rawFill(dt);
}, true);
function evNode(e, tid) {  const d = document.createElement('div');
  d.className = 'ev ' + e.type;
  let v = e.text;
  let fold = '';
  let attThumbs = '';   // attachments 事件的缩略墙：建好 HTML，等 innerHTML 落地后再插入并接上点开大图
  if (e.type === 'usage' && e.data) {
    try { const u = JSON.parse(e.data);
      v = `输入 ${u.input_tokens || 0} / 输出 ${u.output_tokens || 0} tok · 成本 ${fmtCost(u.cost_usd || 0)}`
        + (u.model ? ` · 模型 ${u.model}` : '') + (u.duration_ms ? ` · 网关耗时 ${fmtMs(u.duration_ms)}` : '');
    } catch {}
  } else if (e.type === 'run_started' && e.data) {
    try { const r = JSON.parse(e.data);
      v = [r.model ? '模型 ' + r.model : '', r.via ? '通道 ' + r.via : '', r.loop ? '循环 ' + r.loop : '',
           r.cmd ? '命令 ' + r.cmd : '',
           (r.cwd || r.workdir) ? '目录 ' + (r.cwd || r.workdir) : '',
           'allowWrite=' + (r.allowWrite === undefined ? '?' : r.allowWrite)]
        .filter(Boolean).join(' · ');
    } catch {}
  } else if (e.type === 'tool_call') {
    const name = e.text || '工具';
    const isSub = /^task$/i.test(name);   // CLI/ACP 都用 Task 表示「派一个子 Agent 出去」
    const brief = toolBrief(e.data);
    let head;
    try { head = isSub ? clip(JSON.parse(e.data || '{}').subagent_type || '通用', 40) : ''; } catch { head = ''; }
    v = (isSub ? '派子 Agent' + (head ? '（' + head + '）' : '') + '：' : '调工具 ' + name + '：') + brief;
    fold = rawFold(e.data);
  } else if (e.type === 'tool_result') {
    v = (e.text ? '工具返回（' + e.text + '）：' : '工具返回：') + resultBrief(e.data);
    fold = rawFold(e.data);
  } else if (e.type === 'plan_update') {
    // Chat 通道（ACP）会把「任务拆解」作为一条计划推过来，状态由它自己更新。
    // 平台拆解（source=platform）同形，但标题要能分清是谁说的；不带步骤的帧（拆解中/失败/不拆）也要如实写。
    let pj = {}; try { pj = JSON.parse(e.data || '{}'); } catch { }
    const list = planEntries(e.data);
    const who = pj.source === 'platform' ? '平台拆解步骤' : '计划更新';
    v = list
      ? who + '（' + list.length + ' 步，已做 ' + list.filter(x => x.status === 'completed').length + ' 步）\n'
        + list.map(x => '- ' + planLine(x)).join('\n')
      : (pj.error || pj.skip || (pj.state === 'working' ? '平台正在拆解这一问的步骤…' : '')
        || e.text || '（这条计划更新没带可读的步骤）');
    fold = rawFold(e.data);
  } else if (e.type === 'error' && e.data) {
    // 遗留状态类事件只带分类码：没有 advice 时不要打印成 undefined
    try { const j = JSON.parse(e.data);
      if (j.advice) v = (v || '') + '\n处置建议：' + j.advice;
      else if (j.kind) v = (v || '') + '\n分类：' + j.kind + '（处置建议见上方红块）';
    } catch {}
  } else if (e.type === 'artifact' || e.type === 'artifact_none') {
    // 一份交付物都没有的时候，时间线上不能只剩「没有 diff」这四个字：
    // 是没提交过、是容器目录、还是 svn 没跑成，全靠事件里那份 notes 说出口。
    const head = e.type === 'artifact' ? 'patch 文件：' + (v || '') : (v || '没有生成 patch');
    let extra = '';
    try { const j = JSON.parse(e.data || '{}');
      const rp = (j.repos || []).map(x => x.kind === 'none' ? (x.label || '没进版本管理')
        : (x.rel === '.' ? '本目录' : x.rel) + ' ' + (x.label || x.kind));
      if (rp.length) extra += '\n归属仓库与基线：' + rp.join('　·　');
      if (j.notes && j.notes.length) extra += '\n采集说明：' + j.notes.join('；');
    } catch {}
    v = head + extra;
  }
  else if (e.type === 'project_brief' && e.data) {
    // 来源可查：把「哪个文件、原文多少字符、这次带了几个字符、有没有截断、全文在哪」摊开，不只留一句摘要
    try { const j = JSON.parse(e.data);
      const rows = (j.files || []).map(x => '· ' + x.name
        + (x.chars < 0 ? ' 读取失败，没带' : x.injected === 0
          ? ' 没带（' + (x.note || '') + '）'
          : ` 带 ${x.injected} 字符／原文 ${x.chars}${x.truncated ? '（截断）' : '（全文）'}`)
        + '\n  ' + x.path);
      v = (v || '') + '\n预算 ' + j.budget + ' 字符（本轮共用） · 本次共带 ' + j.injectedChars + ' 字符'
        + (j.enabled ? '' : '（这一档关着）')
        + (rows.length ? '\n' + rows.join('\n') : '\n（这个目录里没读到任何约定文件）');
    } catch {}
  } else if (e.type === 'attachments' && e.data) {
    // 逐张摊开：存进档案的哪个文件、多大、有没有真存成。光一句「带了 2 张图」看不出第 3 张其实没落盘。
    try { const j = JSON.parse(e.data);
      const rows = (j.images || []).map((x, i) => '· 第 ' + (i + 1) + ' 张 ' + (x.name || '')
        + '　' + (x.bytes > 0 ? fmtSize(x.bytes) : '字节数没解出来')
        + '　' + (x.mime || '')
        + (x.saved ? '　已存 ' + (x.file || '') : '　没存进档案：' + (x.note || '原因没写')));
      v = (v || '') + (rows.length ? '\n' + rows.join('\n') : '');
      fold = rawFold(e.data);
      // 缩略墙（第八十批）：只给真落了盘的那几张画——没存成的画一个裂图只会让人多问一次为什么。
      // 事件里带的是精确文件名（attachments/1.png），按名取；没有任务号（理论上不会）就退回画不了。
      const ims = (j.images || []).filter(x => x.saved && x.file);
      if (tid && ims.length)
        attThumbs = '<div class="attThumbs">' + ims.map((x, i) =>
          `<img class="attThumb" loading="lazy" data-attt="${escA(tid)}" data-attf="${escA(x.file)}"
            data-attname="${escA(x.name || '图' + (i + 1))}" data-attbytes="${x.bytes || 0}"
            src="${escA(hubUrl('/api/tasks/' + encodeURIComponent(tid) + '/img/' + String(x.file).split('/').pop()))}"
            alt="第 ${i + 1} 张图" title="${escA((x.name || '图' + (i + 1)) + ' · ' + (x.bytes > 0 ? fmtSize(x.bytes) : '') + ' · 点开看大图')}">`).join('')
          + '</div>';
    } catch {}
  } else if (e.type === 'workspace_context' && e.data) {
    // 带了什么目录、几个文件、多少字符，恒显在时间线上——"答得没根据"时先看得出没根据
    try { const j = JSON.parse(e.data);
      v = (v || '') + '\n落点：' + (j.workdir || '（这一轮没关联工作区）')
        + ' · 树目 ' + (j.treeEntries || 0) + ' 条 · 正文 ' + (j.files || 0) + ' 个文件 / '
        + (j.chars || 0) + ' 字符 · 状态：' + ({ on: '已带目录', off: '开关关着（chat-context.enabled=false）',
            no_workdir: '没选工作区，退化成裸提问', missing: '工作目录不存在' }[j.state] || j.state);
      fold = rawFold(e.data);
    } catch {}
  } else if (e.type === 'background' && e.data) {
    try { const j = JSON.parse(e.data);
      // 先用事件 text 会重复念一遍「后台命令」，左侧类型列已经写了；正文只留结构化字段
      v = '编号：' + (j.job_id || '—')
        + ' · 命令：' + (j.command || '—')
        + ' · 状态：' + ({ done: '已完成', stopped: '已停止', timeout: '超时被终止' }[j.state] || j.state || '—')
        + (j.exit_code == null ? '' : ' · 退出码：' + j.exit_code)
        + (j.elapsed_ms == null ? '' : ' · 用时：' + (Number(j.elapsed_ms) / 1000).toFixed(1) + ' 秒')
        + (j.output_chars == null ? '' : ' · 输出 ' + j.output_chars + ' 字符（全文用 job_status 查）');
      fold = rawFold(e.data);
    } catch {}
  }
  // 全站统一口径：只要内容像 Markdown 就按 MD 渲染，不再按事件类型挑（原来只放行 message/result/summary，
  // 于是「开始」那行带的【全局规范】正文、项目说明这类长文被当纯文字摊出来，标题列表全成了井号和星号）。
  const rich = looksMd(v || '');
  d.innerHTML = `<span class="k">${fmtT(e.ts)} ${EV_ZH[e.type] || e.type}</span>`
    + `<span class="v">${rich ? mdBox(v) : esc(v || '')}${fold}</span>`;
  if (fold && fold.indexOf('data-raw') >= 0) d.querySelector('details.raw').__raw = e.data;
  if (attThumbs) {
    d.insertAdjacentHTML('beforeend', attThumbs);
    bindAttThumbs(d);
  }
  return d;
}

/* ================= 审批 ================= */

/**
 * 审批标题的行内标记：
 * - 带工具名的标题（「Bash：npm test」）把工具名单独包一下，一眼能看出这条在问哪类操作；
 *   CodeBuddy 这类不报 title 的通道，工程侧已经用 _meta 的工具名 + 入参拼好了，这里只负责显示。
 * - 「自动」只出现在平台按已记住的「始终允许」直接放行的那条历史记录上，
 *   写明不是你点的，免得回头看流水时以为每一条都是自己批过的。
 */
function apTitle(t) {
  const s = String(t == null ? '' : t);
  const i = s.indexOf('：');
  if (i > 0 && i <= 20) return `<span class="aptl">${esc(s.slice(0, i))}</span>${esc(s.slice(i))}`;
  return esc(s);
}

/** 一条待审批的处置按钮（放行 / 拒绝 / 会话内允许…选项由 Agent 自己报上来）。
 *  kind=free_text 那一档不排成按钮：它是平台代收外部 CLI 问卷时的「我自己写」，
 *  得给一个能拽大的输入框，正文原样回给 Agent——平台绝不替用户从现成选项里挑一个。 */
function apOptionBtns(a) {
  let opts = []; try { opts = JSON.parse(a.options); } catch {}
  if (!opts.length) return '<span class="muted small">这条请求没带选项，只能去审批中心看</span>';
  return opts.map(o => o.kind === 'free_text' ? apFreeRow(a, o)
    : `<button data-ap="${esc(a.id)}" data-op="${esc(o.optionId)}"
    title="把这个选项回给 Agent（kind=${esc(o.kind)}）；超时未选会自动按拒绝处理。${o.kind === 'allow_always' ? '选这一档，平台会在这个工作区＋这个 Agent 上记住「这个工具以后直接放行」，可以在审批中心随时撤销。' : ''}">${esc(o.name)}</button>`).join('');
}

/** 自由作答的一格：输入框 + 发送。占位与悬停都写清「写什么 Agent 就收到什么」，别让人以为还要先点某个选项。
 *  正文从 apFree 草稿里取回来填进去：审批列表每 2 秒整屏重画，不填就等于把人打到一半的字收走。 */
function apFreeRow(a, o) {
  return `<span class="apfree">
    <textarea rows="2" data-ap-free="${esc(a.id)}"
      placeholder="自己写这一格的答案（回车发送 · Shift+回车换行）"
      title="这一档不用选：你写什么，Agent 收到的就是什么。留空点发送不会送出任何东西（平台不替你编答案）。">${esc(apFree.get(a.id) || '')}</textarea>
    <button data-ap="${esc(a.id)}" data-op="${esc(o.optionId)}" data-free
      title="把左边这行原文回给 Agent；超时未交会按拒绝收尾">${esc(o.name || '我自己写')}</button>
    <span class="muted small apfreehint" data-ap-free-hint></span>
  </span>`;
}

/** 给一个容器里的处置按钮接上事件（横幅、审批列表、任务详情三处用的是同一套）。 */
function bindApActions(root) {
  const r = root || document;
  (r).querySelectorAll('button[data-ap]').forEach(b => {
    b.onclick = async () => {
      const free = b.hasAttribute('data-free');
      let text = '';
      if (free) {
        const box = b.closest('.apfree');
        const ta = box && box.querySelector('textarea[data-ap-free]');
        text = (ta && ta.value || '').trim();
        const hint = box && box.querySelector('[data-ap-free-hint]');
        if (!text) {   // 空正文不发：后端同样会拒收，这里先挡住，免得用户以为已经交了
          if (hint) hint.textContent = '先写一句答案再发送 · 留空平台不代收';
          if (ta) ta.focus();
          return;
        }
        if (hint) hint.textContent = '';
      }
      b.disabled = true;
      try { await jpost('/api/approvals/' + b.dataset.ap, free ? { optionId: b.dataset.op, text } : { optionId: b.dataset.op }); }
      catch (e) {
        apBarErr = '这条处置没送出去：' + e.message + '（还可以重试，或去审批中心点）';
        refreshApprovals(view === 'approvals');
        return;
      }
      apBarErr = '';
      if (free) apFree.delete(b.dataset.ap);   // 交出去了才清草稿；送失败的这一轮必须留着，让人接着改
      refreshApprovals(view === 'approvals');
      refreshTasks();
    };
  });
  // 输入框接回车发送：和会话页提问框一个规矩（回车发送 · Shift+回车换行），不用两处各记一套。
  (r).querySelectorAll('textarea[data-ap-free]').forEach(t => {
    // 每敲一个字就把正文存进草稿：2 秒一次的整屏重画会连这个节点一起换掉
    t.oninput = () => { const v = t.value; if (v) apFree.set(t.dataset.apFree, v); else apFree.delete(t.dataset.apFree); };
    t.onkeydown = (ev) => {
      if (ev.key !== 'Enter' || ev.shiftKey) return;
      ev.preventDefault();
      const btn = t.closest('.apfree')?.querySelector('button[data-free]');
      if (btn) btn.click();
    };
  });
  (r).querySelectorAll('[data-jump]').forEach(b => { if (!b.onclick) b.onclick = () => gotoTask(b.dataset.jump); });
}

/** 处置请求送不出去时写在横幅上，别只 console 一下让人以为点动了。 */
let apBarErr = '';

/**
 * 全局待审批横幅：Agent 停下来等处置时，不管人在哪个视图都得当场看见、当场点掉。
 * 原来这件事只有工作台一个框 + 一个「去审批中心 →」，会话页等于没有提示；
 * 桌面通知又只在能发出去时才管用（本机实测：PowerShell 被拦过，一条都没弹）。
 */
function renderApBar(pending) {
  const bar = $('#apBar');
  if (!bar) return;
  document.title = pending.length ? `(${pending.length}) AgentHub · 有审批等你处置` : 'AgentHub';
  if (!pending.length) { bar.hidden = true; bar.innerHTML = ''; apBarErr = ''; return; }
  const to = cfg.approvalTimeoutSec;
  bar.hidden = false;
  bar.innerHTML = `<div class="aphd"><b>有 ${pending.length} 步在等你处置</b>
    <span class="small muted">Agent 申请敏感操作（改文件、跑命令）时平台把它停在这里。
      ${to ? `不处置到 <b>${to}</b> 秒会被中止——那一条会写成「审批没在时限内被处置」，不会冒充你点了取消。` : ''}
      桌面通知只是补充，以这条横幅为准。</span></div>`
    + (apBarErr ? `<div class="aperr">${esc(apBarErr)}</div>` : '')
    + pending.slice(0, 3).map(a => `<div class="aprow">
        <span class="t"><b>${apTitle(a.title)}</b>
          <span class="small muted">${esc(a.taskId)} · ${apCdHtml(a.createdAt)}</span></span>
        <span class="ops">${apOptionBtns(a)}
          <button class="ghost mini" data-jump="${esc(a.taskId)}" title="跳到这一轮的时间线，看它在等什么">看这一轮</button></span>
      </div>`).join('')
    + (pending.length > 3
      ? `<div class="small muted">还有 ${pending.length - 3} 条没列出，<button class="ghost mini" data-goto="approvals">去审批中心全部处理 →</button></div>`
      : '');
  bindApActions(bar);
  const gb = bar.querySelector('[data-goto]');
  if (gb) gb.onclick = () => goto('approvals');
}

async function refreshApprovals(withHistory) {
  let list;
  try { list = await jget(withHistory ? '/api/approvals?state=all' : '/api/approvals'); }
  catch { return; }
  const pending = list.filter(a => a.state === 'pending');
  const before = [...pendingAp].sort().join();
  pendingAp.clear();
  apReq.clear();
  pending.forEach(a => { pendingAp.add(a.taskId); apAt.set(a.taskId, a.createdAt); apReq.set(a.taskId, a); });
  refreshDetailApproval();
  const apLive = new Set(pending.map(a => a.taskId));
  for (const k of [...apAt.keys()]) if (!apLive.has(k)) apAt.delete(k);
  // 草稿按审批 id 存，审批不在待处置名单里了就把那条草稿一起清掉：留着会在下一张问卷上凭空出现旧正文
  const apLiveIds = new Set(pending.map(a => a.id));
  for (const k of [...apFree.keys()]) if (!apLiveIds.has(k)) apFree.delete(k);
  if ([...pendingAp].sort().join() !== before) refreshTasks();
  for (const id of ['apCount', 'apCount2']) {
    const badge = $('#' + id);
    badge.hidden = pending.length === 0;
    badge.textContent = pending.length;
  }
  // 增量刷新：数据/通知/草稿外错误都没变化时，不重画整块 DOM（保住滚动位置和未提交的输入状态）。
  const doneForSig = withHistory ? list.filter(a => a.state !== 'pending').slice(0, 20) : '';
  const sig = JSON.stringify(pending) + '|' + JSON.stringify(doneForSig) + '|'
    + JSON.stringify(cfg.notify || null) + '|' + apTestMsg + '|' + (typeof apBarErr === 'string' ? apBarErr : '');
  if (sig === apRenderSig) { tickApCountdown(); return; }
  apRenderSig = sig;
  // 整屏重画之前记下「人正在哪一格打字、光标在第几个字符」，重画完原样还回去（正文靠 apFree 草稿，位置靠这里）。
  // 同一条审批在页面上最多有三份输入框（横幅 / 审批中心 / 工作台侧栏），它们 data-ap-free 是同一个 id，
  // 所以只按 id 找会还到文档里排第一的那份（＝横幅），人明明在审批中心打字、焦点却被搬到顶上。
  // 连带着记下「在哪一块里打的」，还的时候只在那一块里找。
  const act = document.activeElement;
  const typingAp = act instanceof HTMLTextAreaElement ? act.dataset.apFree : null;
  const typingHost = act instanceof HTMLTextAreaElement
    ? ['#apBar', '#approvals', '#consoleApprovals'].map(s => act.closest(s) ? s : '').filter(s => s).join() : '';
  const caret = typingAp ? [act.selectionStart, act.selectionEnd] : null;
  const html = pending.length ? pending.map(a => {
    return `<div class="apitem"><b>${apTitle(a.title)}</b>
      <div class="muted">任务 ${esc(a.taskId)} · 发起于 ${fmtT(a.createdAt)} · ${apCdHtml(a.createdAt)}</div>
      <div class="ops">${apOptionBtns(a)}
        <button class="ghost" data-jump="${esc(a.taskId)}" title="跳到那条任务的时间线，看它在等什么">看任务</button></div>
      </div>`;
  }).join('') : '<div class="muted">暂无待审批请求。Agent 想写文件或执行敏感命令时会停在这里。</div>';
  $('#approvals').innerHTML = notifyBar() + html;
  renderApBar(pending);
  $('#consoleApprovals').innerHTML = pending.length
    ? pending.slice(0, 3).map(a => `<div class="muted" style="margin-bottom:6px"><b style="color:var(--warn)">${apTitle(a.title)}</b>
        <div class="small muted">${esc(a.taskId)} ${apCdHtml(a.createdAt)}</div>
        <div class="ops">${apOptionBtns(a)}</div></div>`).join('')
      + `<button class="ghost mini" data-goto="approvals" title="去审批视图处理">去审批中心 →</button>`
    : '<div class="muted">暂无待审批请求</div>';
  tickApCountdown();
  bindNotifyBar();
  bindApActions(document);
  if (typingAp) {
    // 只把人原来那一块里的同名输入框找回来；三块都渲染同一条审批时不会串位
    const scope = typingHost ? document.querySelector(typingHost) : document;
    const back = scope && scope.querySelector('textarea[data-ap-free="' + CSS.escape(typingAp) + '"]');
    if (back) { back.focus(); back.setSelectionRange(caret[0], caret[1]); }
  }
  const gb = $('#consoleApprovals [data-goto]');
  if (gb) gb.onclick = () => goto('approvals');

  if (withHistory) {
    const done = list.filter(a => a.state !== 'pending').slice(0, 20);
    const dealt = (a) => {
      if (a.state === 'auto')
        return `<span class="st succeeded" title="平台按已记住的「始终允许」直接放行，这一条没弹给任何人点；依据见上面「已记住的始终允许」">自动放行 · ${esc(a.decision || '')}</span>`;
      if (a.state !== 'expired') {
        let opts = []; try { opts = JSON.parse(a.options); } catch {}
        if (!Array.isArray(opts)) opts = [];
        const decision = String(a.decision || '');
        const option = opts.find(o => String(o.optionId) === decision);
        // 始终允许在留痕里可能已被降级成 once；二者都是批准。自由作答不按正文猜颜色。
        const kind = option && option.kind === 'allow_always' ? 'allow_once' : String((option && option.kind) || '');
        const idKind = /^reject(?:[_-]|$)/i.test(decision) ? 'reject'
          : /^allow(?:[_-]|$)/i.test(decision) ? 'allow' : '';
        if (kind === 'allow_once' || kind === 'allow_always' || (!kind && idKind === 'allow'))
          return `<span class="st succeeded" title="按本条请求的选项判定为批准">已批准 · ${esc(decision)}</span>`;
        if (kind === 'reject_once' || kind === 'reject' || (!kind && idKind === 'reject'))
          return `<span class="st failed" title="按本条请求的选项判定为拒绝">已拒绝 · ${esc(decision)}</span>`;
        return `<span class="st cancelled" title="自由作答或无法可靠判定，不猜成批准">已处置 · ${esc(decision || a.state)}</span>`;
      }
      if (!a.decision) return '<span class="st failed" title="到点没人处理，系统按拒绝收尾（不留僵尸任务）">超时自动拒绝</span>';
      return `<span class="st cancelled" title="等到超时也没人处理，但收尾时任务是这个结局：${esc(a.decision)}">任务已中止，请求随之作废</span>`;
    };
    $('#approvalsHistory').innerHTML = `<table class="mt"><tr><th>请求</th><th>任务</th><th>处置</th><th>等待时长</th></tr>`
      + (done.map(a => `<tr><td>${apTitle(a.title)}</td><td>${esc(a.taskId)}</td>
          <td>${dealt(a)}</td>
          <td>${a.state === 'auto' ? '—'
            : a.resolvedAt && a.resolvedAt !== '0' ? fmtMs(Number(a.resolvedAt) - Number(a.createdAt)) : '—'}</td></tr>`).join('')
        || '<tr><td colspan="4" class="muted">还没有处置记录</td></tr>') + '</table>'
        + '<div class="hint">处置记录来自 SQLite 的 approvals 表，每次批准/拒绝/超时都会同时写进对应任务的时间线；'
        + '「自动放行」那几条也照样留痕，只是等待时长是空的——没等人点。</div>';
    renderGrants();
  }
}

/**
 * 「已记住的始终允许」列表。这张表就是自动放行的全部依据，所以每一行都得说清：
 * 哪个 Agent、哪个目录、哪个工具、当时是不是允许写文件、命中过几次，以及怎么撤销。
 * hits=0 要照实说「还没起过作用」——攒着没命中的授权最容易让人误以为已经在免审批跑了。
 */
async function renderGrants() {
  const box = $('#apGrants');
  if (!box) return;
  let gs = [];
  try { gs = await jget('/api/grants'); } catch { box.textContent = '授权列表没取到（接口不通），不影响审批本身。'; return; }
  if (!gs.length) {
    box.innerHTML = '<div class="muted">还没有记住任何「始终允许」。在待审批里选那一档才会记；'
      + '现在这条列表是空的，所以下一次敏感操作一定还会问你。</div>';
    return;
  }
  box.innerHTML = `<table class="mt"><tr><th>Agent</th><th>工作区</th><th>工具</th><th>范围</th><th>写档任务</th>
      <th>记住时间</th><th>自动放行</th><th>操作</th></tr>`
    + gs.map(g => {
        // 范围＝工作区时别把同一个路径在两列里各写一遍：它就是「整个工作区」。
        const wholeWs = !g.resource || !g.workdir
            || String(g.resource).toLowerCase() === String(g.workdir).toLowerCase();
        const scopeCell = wholeWs
            ? '<span class="muted" title="这条覆盖整个工作区里这个工具的同类操作。'
              + '命令类工具（没有文件路径）落在这一档；工作区里点的「始终允许」也是这一档">整个工作区</span>'
            : esc(g.resource);
        return `<tr><td>${esc(g.agentId)}</td>
        <td title="自动放行只在这个目录下生效">${esc(g.workdir)}</td>
        <td><b>${esc(g.tool)}</b></td>
        <td class="small">${scopeCell}</td>
        <td>${g.allowWrite ? '<span class="st running" title="写档任务里记下的授权，只读任务里同样生效（只读档记下的不反哺写档任务）">是</span>'
            : '<span class="st cancelled" title="只在不允许改文件的任务里生效，写档任务不会套用这条">否</span>'}</td>
        <td class="small muted">${fmtT(Number(g.createdAt))}</td>
        <td>${Number(g.hits) > 0 ? `<b>${g.hits}</b> 次<small class="muted">（最近 ${fmtT(Number(g.lastUsedAt))}）</small>`
            : '<span class="muted" title="记下了但还没被命中过：以后这个范围内的这类操作再请求时才会自动放行">还没起作用</span>'}</td>
        <td><button class="ghost mini" data-grant="${esc(g.id)}"
          title="删掉这条授权，这个工具的这类操作回到逐条人工审批">撤销</button></td></tr>`;
      }).join('')
    + '</table><div class="hint">命中一条授权时平台直接放行、不再弹给你，但回给 Agent 的是「这一次允许」那一档——'
      + '记忆只留这张表，不让每个 Agent 各记一份（它们自己记的那份这里看不见，撤销也管不到，'
      + '存在各自的数据库里）。每次自动放行都会在「最近处置」里留一行 auto 记录，能查是哪条授权放的。'
      + '「允许改文件」总开关与拒绝档不受这里影响。</div>'
      + `<div class="ops" style="margin-top:6px"><button class="ghost mini" id="grantsClear"
          title="清空整张授权表：立刻回到每一条敏感操作都要人工审批。已跑过的任务不受影响。">全部撤销</button></div>`;
  box.querySelectorAll('button[data-grant]').forEach(b => {
    b.onclick = async () => {
      if (!await ahConfirm('撤销这条「始终允许」授权？\n\n之后的同类敏感操作会重新弹出来等你逐条确认。',
        { title: '撤销授权', danger: true, ok: '撤销' })) return;
      b.disabled = true;
      let r;
      try { r = await jdel('/api/grants/' + b.dataset.grant, riskHdr('grants.revoke')); }
      catch (e) { b.disabled = false; b.title = '撤销没成功：' + e.message; return; }
      if (r && r.error) { b.disabled = false; b.title = '撤销没成功：' + r.error; return; }
      renderGrants();
    };
  });
  const cb = box.querySelector('#grantsClear');
  if (cb) cb.onclick = async () => {
    if (!await ahConfirm(`撤销全部 ${gs.length} 条「始终允许」？\n\n之后每一条敏感操作都会重新弹出来等你点，已跑完的任务不受影响。`,
      { title: '清空授权', danger: true, ok: '全部撤销' })) return;
    cb.disabled = true;
    let r;
    try { r = await jdel('/api/grants', riskHdr('grants.clear')); }
    catch (e) { cb.disabled = false; cb.title = '清空没成功：' + e.message; return; }
    if (r && r.error) { cb.disabled = false; cb.title = '清空没成功：' + r.error; return; }
    renderGrants();
  };
}

/* ================= 指标 ================= */
async function refreshMetrics() {
  $('#metricBody').innerHTML = '加载中…';
  try {
    const m = await jget('/api/metrics/summary?window=200');
    const execN = m.execRuns == null ? m.total : m.execRuns;
    const orchN = Math.max(0, (m.total || 0) - execN);
    const un = m.toolUncollected == null ? 0 : m.toolUncollected;
    // 缓存读的那部分token本来也算在输入里（各家都这么报），所以命中率按「命中/(输入+命中)」之外的口径说不清，
    // 这里只报绝对量+一句口径，不编一个好看的百分比出来。
    const cells = [
      ['样本任务', m.total, `最近 ${m.window} 条落盘指标：真执行 ${execN} 条 + 编排父任务 ${orchN} 条。` +
        '父任务只是各家之和，下面的成本/token/工具都不再重复计入它。'],
      ['成功率', m.successRate == null ? '—' : m.successRate + '%', `按 metrics 表 state 统计，含父任务（${m.total} 条里成功 ${m.byState && m.byState.succeeded || 0} 条）`],
      ['耗时 p50', fmtMs(m.runP50Ms), '一半任务比它快'],
      ['耗时 p95', fmtMs(m.runP95Ms), '长尾看这里'],
      ['最长一跑', fmtMs(m.runMaxMs), '最慢的那条'],
      ['样本成本', fmtCost(m.costUsd), `只算真执行的 ${execN} 条（顶栏那个数是全部任务累计）`],
      ['输入 token', fmtTok(m.tokensIn), '通道回报的输入量，只算真执行的那 ' + execN + ' 条'],
      ['输出 token', fmtTok(m.tokensOut), '同上口径'],
      ['缓存命中', fmtTok(m.tokensCache), '各家命中缓存重读的 token 量（这部分通常也计在输入里）。' +
        '显示「未采到」＝这批样本的通道都没回报这个字段，不是真的一次没命中。'],
      ['工具调用', m.toolCalls == null ? '未采到' : m.toolCalls,
        `成功 ${m.toolOk == null ? '—' : m.toolOk} / 失败 ${m.toolFail == null ? '—' : m.toolFail}。` +
        `另有 ${un} 条任务的通道不回报工具帧（那是「没采到」，不能读成「一次工具都没用」）。`],
    ];
    const kinds = (m.errorKinds || []).map(e =>
      `<tr><td title="${esc(e.advice)}">${esc(e.kind)}</td><td>${e.count}</td><td>${esc(e.title)}</td></tr>`).join('');
    const per = (m.perAgent || []).map(a =>
      `<tr><td>${esc(a.agentId)}</td><td>${a.runs}</td><td>${a.succeeded}/${a.runs}</td>` +
      `<td>${fmtMs(a.avgRunMs)}</td><td>${fmtCost(a.costUsd)}</td><td>${fmtTok(a.tokens)}</td>` +
      `<td>${fmtTok(a.tokensCache)}</td><td>${a.toolCalls == null ? '—' : a.toolCalls}` +
      `${a.toolFail ? ' <span class="err">败' + a.toolFail + '</span>' : (a.toolCalls == null ? '' : ' <span class="ok">全成</span>')}</td></tr>`).join('');
    const byTool = (m.perTool || []).map(x =>
      `<tr><td>${esc(x.tool)}</td><td>${x.calls}</td><td>${x.ok}</td>` +
      `<td${x.fail ? ' class="err"' : ''}>${x.fail}</td></tr>`).join('');
    const byModel = (m.perModel || []).map(x =>
      `<tr><td title="这条列按通道实际回报的模型名分组：点名的模型和真正抽中的不一定是一个">${esc(x.model)}</td>` +
      `<td>${x.runs}</td><td>${x.succeeded}/${x.runs}</td><td>${fmtMs(x.avgRunMs)}</td>` +
      `<td>${fmtCost(x.costUsd)}</td><td>${fmtTok(x.tokensIn)}</td><td>${fmtTok(x.tokensOut)}</td>` +
      `<td>${fmtTok(x.tokensCache)}</td></tr>`).join('');
    $('#metricBody').innerHTML = `<div class="grid">${cells.map(c =>
      `<div class="mcell" title="${esc(c[2])}"><div class="n">${esc(c[1])}</div><div class="l">${esc(c[0])}</div></div>`).join('')}</div>
      <div class="split2">
        <div class="mbox"><b>按 Agent</b>
          <table class="mt"><tr><th>Agent</th><th>次数</th><th>成功</th><th>平均耗时</th><th>成本</th>
          <th>token</th><th>缓存命中</th><th>工具</th></tr>${per || '<tr><td colspan="8" class="muted">暂无数据</td></tr>'}</table>
          <div class="hint">编排父任务（赛马/串联）不出现在这张表里——它的成本本来就是各家之和，列进来会把一次执行数成两次。</div></div>
        <div class="mbox"><b>按工具</b>
          <table class="mt"><tr><th>工具</th><th>发起</th><th>成功</th><th>失败</th></tr>${byTool ||
            '<tr><td colspan="4" class="muted">这段时间还没有通道回报过工具帧</td></tr>'}</table>
          <div class="hint">只数终态回执（completed / failed），中间态一条不算；发起数少于回执时以发起数封顶。</div></div>
      </div>
      <div class="split2">
        <div class="mbox"><b>按实际用的模型</b>
          <table class="mt"><tr><th>模型</th><th>次数</th><th>成功</th><th>平均耗时</th><th>成本</th>
          <th>输入</th><th>输出</th><th>缓存命中</th></tr>${byModel ||
            '<tr><td colspan="8" class="muted">还没有通道回报过模型名（升级前跑的任务没有这一列，重跑一轮就有了）</td></tr>'}</table></div>
        <div class="mbox"><b>失败分类 Top</b>
          <table class="mt"><tr><th>分类</th><th>次数</th><th>含义</th></tr>${kinds || '<tr><td colspan="3" class="muted">没有失败记录</td></tr>'}</table>
          <div class="hint">分类口径与这一轮过程页里的处置建议同源（core/Errors.java）。悬停看建议。</div></div>
      </div>
      <div class="hint">档案目录：${esc(m.archiveDir)} · 日志：${esc(m.logFile)}</div>`;
  } catch (e) { $('#metricBody').innerHTML = '<div class="err">指标读取失败：' + esc(e.message) + '</div>'; }
}
$('#metricRefresh').onclick = refreshMetrics;

/* ================= 目录浏览（辅助：临时选目录 / 添加工作区时填路径） ================= */
let dirNow = '', dirMode = 'console';
// 一次列表请求对应一份「当前目录」：dirList 是异步的，前一次还没回、后一次已经发出时，
// 先发出的那份会后到达并把 dirNow 顶回上一层——用户填好路径点了「进入」，
// 结果「选定」提交的是上一个目录（实测过一次：想选 fixture，落到了 C:\Users\PC）。
// 所以只认「最近这一次」的结果，迟到的直接丢掉。
let dirSeq = 0, dirStatSeq = 0;
function openDir(mode, startPath) {
  dirSeq++; dirStatSeq++; dirNow = '';
  dirMode = mode;
  $('#dirTitle').textContent = mode === 'ws' ? '选择要登记的工作区目录'
    : (mode === 'rd' ? '选择要放宽读取的目录（只放宽读，不是工作区）' : '临时选一个目录（不登记进工作区）');
  showModal($('#dirModal'));
  dirList(startPath || '');
}
async function dirList(path) {
  const my = ++dirSeq, statMy = ++dirStatSeq;
  const r = await jget('/api/fs/list' + (path ? '?path=' + encodeURIComponent(path) : ''));
  if (my !== dirSeq || $('#dirModal').hidden) return;
  if (r.error) { $('#dirList').innerHTML = '<div class="err">' + esc(r.error) + '</div>'; return; }
  dirNow = r.path;
  $('#dirPath').value = r.path;
  // 上一层按钮（第六十六批，用户实报「只能手动删才能返回」）：原来文字是「上一层目录的路径」
  // （如「E:\」），用户认不出它就是返回键——现在恒显「← 上一层」，具体回到哪里写在悬停里。
  $('#dirCrumbs').innerHTML =
    `<button data-p="${esc(r.parent || '')}" title="${escA(r.parent ? '回到上一层：' + r.parent : '回到盘符列表')}">← 上一层</button>`
    + `<span>${esc(r.path)}</span>` + (r.git ? '<span class="g">在 git 仓库里</span>' : '')
    + (r.vcs === 'svn' ? '<span class="g">svn 工作副本</span>' : '');
  // 上一层按钮的真点击（第六十六批补，用户实报「点击也没用」）：crumbs 每次重画都是新 DOM，
  // 事件必须在这里重绑——parent 有值回上一层，空（已在盘符列表）回盘符态。
  const upBtn = document.querySelector('#dirCrumbs button');
  if (upBtn) upBtn.onclick = () => { if (r.parent) dirList(r.parent); else dirRoots(); };
  $('#dirFilter').value = '';
  $('#dirList').innerHTML = (r.entries || []).map(e =>
    `<div class="dentry" data-p="${esc(e.path)}" data-t="${escA(e.name.toLowerCase())}" title="${esc(e.path)}${e.readable ? '' : '（不可读）'}">
       <span>${esc(e.name)}${e.git ? ` <span class="g">${esc(e.vcs || 'git')}</span>` : ''}</span>
       ${e.readable ? '' : '<span class="muted">无权限</span>'}</div>`).join('')
    || `<div class="muted">这一层没有子目录${(r.fileTotal || r.fileCount) ? '（有 ' + (r.fileTotal || r.fileCount) + ' 个文件，选择器只列目录）' : ''}</div>`;
  $('#dirFilter').placeholder = r.truncated
    ? '目录过多已截断——在这里输入字过滤已列出的…'
    : '在当前列出的目录里过滤…';
  // 截断时在列表顶部补一条显眼横条：名字不在前 400 条里的，用过滤框或直接在路径框输全路径
  if (r.truncated) {
    $('#dirList').insertAdjacentHTML('afterbegin',
      '<div class="box warn" style="margin:0 0 6px">这一层目录太多，只列出了前一部分（按拼音序）。'
      + '在过滤框输入字找，或在路径框直接输入完整路径回车。</div>');
  }
  $$('#dirList .dentry').forEach(el => {
    el.onclick = () => dirStat(el.dataset.p, el);
    el.ondblclick = () => dirList(el.dataset.p);
  });
  const listedPath = r.path;
  const s = await jget('/api/fs/stat?path=' + encodeURIComponent(listedPath));
  if (my !== dirSeq || statMy !== dirStatSeq || dirNow !== listedPath || $('#dirModal').hidden) return;
  $('#dirStat').textContent = s.exists ? `当前：${vcsPhrase(s)}` : '';
  if (r.truncated) $('#dirStat').textContent += '（目录过多，已截断）';
}
async function dirStat(path, el) {
  const my = ++dirStatSeq, listedPath = dirNow;
  $$('#dirList .dentry').forEach(x => x.classList.remove('on'));
  if (el) el.classList.add('on');
  let s;
  try { s = await jget('/api/fs/stat?path=' + encodeURIComponent(path)); }
  catch { return; }
  if (my !== dirStatSeq || dirNow !== listedPath || $('#dirModal').hidden || (el && !el.isConnected)) return;
  $('#dirStat').textContent = `选中：${path} · ` + (s.exists ? vcsPhrase(s) : '不存在');
}
async function dirRoots() {
  const my = ++dirSeq, statMy = ++dirStatSeq;          // 同一条规则：摊盘符这一态也要顶掉还在飞的列表结果，否则两份会师时看运气
  dirNow = '';
  const r = await jget('/api/fs/list');
  if (my !== dirSeq || $('#dirModal').hidden) return;
  const roots = r.roots || [];
  $('#dirList').innerHTML = roots.map(x =>
    `<div class="dentry" data-p="${esc(x)}"><span>${esc(x)}</span></div>`).join('')
    || '<div class="muted">没有可读的盘符</div>';
  $$('#dirList .dentry').forEach(el => el.onclick = () => dirList(el.dataset.p));
  $('#dirCrumbs').innerHTML = '<span>选择盘符</span>';
  $('#dirFilter').value = '';
  $('#dirStat').textContent = '';
}
$('#browse').onclick = () => openDir('console', currentDir());
$('#dirClose').onclick = () => { dirSeq++; dirStatSeq++; hideModal($('#dirModal')); };
$('#dirGo').onclick = () => dirList($('#dirPath').value.trim());
$('#dirRootsBtn').onclick = dirRoots;
// 目录过滤（第六十六批，用户实报「看不到磁盘下的全部目录」）：对**已列出的条目**本地过滤，
// 不发请求——大目录被 400 条截断时，输入几个字就能把沉在后面的目录翻出来。
$('#dirFilter').oninput = () => {
  const kw = $('#dirFilter').value.trim().toLowerCase();
  $$('#dirList .dentry').forEach(el => {
    el.style.display = !kw || (el.dataset.t || '').includes(kw) ? '' : 'none';
  });
};
$('#dirPath').onkeydown = (e) => { if (e.key === 'Enter') dirList($('#dirPath').value.trim()); };
$('#dirPick').onclick = () => {
  if (!dirNow) return;
  dirSeq++; dirStatSeq++;
  hideModal($('#dirModal'));
  // 「附加可读目录」只是借这个选择器挑个路径填进输入行：不切工作区、不动 tempDir，
  // 挑完还要人自己点「登记」——手滑点进来又点错，不该悄悄改掉正在用的工作区。
  if (dirMode === 'rd') {
    const cb = rdPickCb;
    rdPickCb = null;
    if (cb) cb(dirNow);
    return;
  }
  if (dirMode === 'ws') { $('#wsPath').value = dirNow; wsCheck(); return; }
  tempDir = dirNow;
  renderWsSelect();
  // 这一条以前只改下拉的值：搜索跟着临时目录走了，文件树还认 selWs 那个老工作区，
  // 同一个界面上两个「当前工作区」各说一套（实测到文件树列出的是上一个仓库的一级目录）。
  // 换落点只有 wsSet 这一个入口，临时浏览也一样——它内部会把下拉对到「临时目录」那条并刷新药丸。
  wsSet(tempDir);
  updateWriteHint();
};
$('#ws').onchange = async () => {
  gsFlagPaint();
  if ($('#ws').value === '__browse') {
    $('#ws').value = tempDir ? '__temp' : '';
    gsFlagPaint();     // 这一条 return 绕过了函数末尾那次刷新：值改了下拉没跟上，同样会写着「先选工作区」却搜着临时目录
    openDir('console', tempDir);
    return;
  }
  // 工作台这边换的落点也要写回 selWs：会话页的分组高亮、文件树、「+ 新会话」开在哪，
  // 与顶上搜索那条必须是同一个目录（反过来的那条路在会话页分组点击里，走 wsSet）。
  // 亲手挑的交给 wsSet 记住，下次进页面没有别的落点时回到它（临时浏览/未登记目录在里头被排除）。
  wsSet(currentDir(), true);
  const d = currentDir();
  if (d) await enrichWs(d);
  updateWriteHint();
  gsFlagPaint();     // 临时「浏览…」这条路也走这里：下拉要说得出此刻搜的是哪个目录
};
document.addEventListener('keydown', (e) => {
  if (e.key === 'Escape') {
    // 小弹屏不是模态框，但它盖在最上面：Esc 先收「带代码发任务」这一层（面板里是草稿，收起不丢），
    // 再收找定义、再收范围、再收结果，最后才交给模态栈
    if (!$('#edAskPop').hidden) { edAskHide(); return; }
    if (!$('#edUse').hidden) { edUseHide(); return; }
    if (!$('#edDef').hidden) { edDefHide(); return; }
    if (EDSEM.lintOpen) { edLintPopHide(); return; }
    edHoverHide();
    if (!$('#gsScopePop').hidden) { gsScopeHide(); return; }
    if (!$('#gsDrop').hidden) { gsDropHide(); return; }
    closeTopModal();
    return;
  }
  // Ctrl+Alt+Enter＝带着眼下这段代码发任务（面板再按一次同样的键收起）。
  // 和折叠那两枚 Ctrl+Alt+[ / ] 同一档，都不跟编辑器自己的键冲突。
  if ((e.ctrlKey || e.metaKey) && e.altKey && e.key === 'Enter') {
    if ($('#fileModal').hidden) return;
    e.preventDefault();
    if ($('#edAskPop').hidden) edAskOpen(); else edAskHide();
    return;
  }
  // Ctrl+Shift+F 聚焦搜索；Ctrl+S 只在编辑器开着且活动那一页可写时截下来（不然会弹浏览器的保存网页）
  if ((e.ctrlKey || e.metaKey) && !e.altKey && e.key.toLowerCase() === 'f' && e.shiftKey) {
    e.preventDefault();
    ($('#fileModal').hidden ? $('#gsQ') : $('#edQ')).focus();
    return;
  }
  // Ctrl+F＝查找与替换弹层（第七十一批）：只在编辑器那一屏接管，别的页面照旧走浏览器自己的查找
  if ((e.ctrlKey || e.metaKey) && !e.altKey && !e.shiftKey && e.key.toLowerCase() === 'f') {
    if ($('#fileModal').hidden) return;
    e.preventDefault();
    edRepOpen();
    return;
  }
  if ((e.ctrlKey || e.metaKey) && !e.altKey && e.key.toLowerCase() === 's') {
    if ($('#fileModal').hidden) return;
    e.preventDefault();
    edSave('');
  }
});

/* ================= 帮助：真实目录布局 + 存储体检 ================= */
async function loadLayout() {
  try {
    const l = await jget('/api/layout');
    $('#helpTree').textContent = l.lines.join('\n')
      + (l.truncated ? '\n…（条目过多已截断）' : '')
      + '\n\n源码工程：' + l.project + '\n（pom.xml + src/ 是唯一放在里面的东西，直接用 IDE 打开这个目录即可）';
    renderStorage(l);
  } catch (e) {
    $('#helpTree').textContent = '读取失败：' + e.message;
    $('#storage').innerHTML = '<b>存储体检读取失败</b><div class="raw">' + esc(e.message) + '</div>';
  }
}
/* 存储体检：报的是**当前进程实际生效**的绝对路径（配置改没改、运行根在哪都算进来了），
   再加每项占用与所在盘的余量。C 盘担忧要当场能回答，不必去翻文档。 */
function renderStorage(l) {
  const box = $('#storage');
  if (!l || !l.items) { box.innerHTML = '<div class="muted">后端没给存储体检数据（版本不匹配？）。</div>'; return; }
  const rows = l.items.map(x => {
    const on = x.drive ? '盘 ' + x.drive : '盘 未知';
    return `<tr><td>${esc(x.label)}<div class="muted small">${esc(x.purpose || '')}</div></td>`
      + `<td class="mono">${esc(x.path)}${x.exists ? '' : '<div class="muted small">（还没建，第一次用到时才建）</div>'}</td>`
      + `<td class="num">${x.exists ? esc(x.human) : '—'}`
      + (x.exists && x.files ? `<div class="muted small">${x.files} 个文件${x.truncated ? '（没数完）' : ''}</div>` : '') + `</td>`
      + `<td class="num">${esc(on)}<div class="muted small">剩 ${esc(x.freeHuman || '—')}</div></td>`
      + `<td class="mono small">${esc(x.key)}</td></tr>`;
  }).join('');
  box.className = 'box info';
  box.innerHTML = '<b>合计占用 ' + esc(l.totalHuman) + '</b>'
    + (l.truncated ? '（目录太大，只统计到上限，实际更多）' : '')
    + ' · 数据落在 <b>' + esc(l.dataDrive || '未知') + '</b> 盘'
    + (l.onSystemDrive
        ? '<span class="sttxt err"> · 正在系统盘（C 盘）上，空间紧张时按下表换盘</span>'
        : '<span class="sttxt ok"> · 不在系统盘，C 盘不会被它吃掉空间</span>')
    + `<table class="mt"><tr><th>存什么</th><th>现在存在哪（实际生效的绝对路径）</th><th>占多大</th><th>所在盘</th><th>改哪个配置键</th></tr>${rows}</table>`;
  $('#stHow').textContent = l.howToMove || '';
  $('#stStat').textContent = '运行根：' + (l.home || '—') + ' · 统计时间 ' + new Date().toLocaleTimeString();
}
$('#stRefresh').onclick = loadLayout;

/* ================= 下发任务 ================= */
enterSend($('#prompt'), $('#submit'));
$('#submit').onclick = async () => {
  // 这一下是不是「带代码发任务」面板点的发送：臂章只认一次，取完就清（超过 30 秒的不算）
  const fromEdAsk = edAskSentAt > 0 && Date.now() - edAskSentAt < 30000;
  edAskSentAt = 0;
  const fan = $('#fanout').checked;
  const chain = $('#chain').checked;
  // 「带代码发任务」面板挂上的那枚一次性臂章（第五十六批①）：这一条按面板里挑的通道／模型走。
  // 在这里取一次就地清干净，工作台顶上 #agent / #model 一个字都不动——下一趟下发照旧按页面上配的走。
  const one = EDASK_ONE.armed ? { agent: EDASK_ONE.agent, model: EDASK_ONE.model } : null;
  EDASK_ONE.armed = false; EDASK_ONE.agent = ''; EDASK_ONE.model = '';
  const body = {
    prompt: $('#prompt').value.trim(),
    agent: (one ? one.agent : $('#agent').value) || undefined,
    model: (one ? one.model : $('#model').value) || undefined,
    workdir: currentDir() || undefined,
    budgetZero: $('#budgetZero').checked,
    fanout: fan,
    allowWrite: $('#allowWrite').checked,
    chain: chain,
    reviewer: chain && $('#chainRev').value ? $('#chainRev').value : undefined,
    // 方案 → 实现（第九十七批）：planner 留「自动」时后端按能力评估挑设计分最高的一家
    plan: $('#plan').checked,
    planner: $('#plan').checked ? ($('#planPlanner').value || 'auto') : undefined,
    plannerModel: $('#plan').checked && $('#planModel').value ? $('#planModel').value : undefined,
    // 三态要发得出来：跟随配置＝字段不传（后端 null），注入/不注入＝true/false。
    // 用 checkbox 就只剩「勾/没勾」，会把「没配」读成「不要」，所以这里是下拉。
    injectBrief: !$('#briefMode') || $('#briefMode').value === 'follow'
      ? undefined : $('#briefMode').value === 'on',
  };
  // 没贴图时这个键压根不传：「没带图」是常态，不该为它编一个空数组摆在请求体里
  if (ATT_W && ATT_W.count()) body.attachments = ATT_W.payload();
  // 点名技能（第六十三批）：空就不传，后端按「只带技能目录」处理，与旧请求体完全一致。
  const pickedSk = taskSkillsPicked();
  if (pickedSk.length) body.skills = pickedSk;
  if (fan && PACK_WS.sel && PACK_WS.sel.size) body.agents = [...PACK_WS.sel];
  const err = $('#createErr'); err.hidden = true;
  // 一次把所有不合规的地方都列出来：逐条点一次才报下一条，等于让人拿界面猜谜
  const bad = [];
  if (!body.prompt) bad.push('指令不能为空');
  if (fan && chain) bad.push('「多 Agent 赛马对比」与「开发完自动审查」不能同时勾：赛马是同一条指令多家并跑对比，串联是一家的产出交给第二段复核。取消其中一个再下发。');
  if (body.allowWrite && !body.workdir) bad.push('勾了「允许改文件」但没选工作区：没有目录可改，请选工作区或取消勾选');
  if (fan && body.agents && body.agents.length < 2) bad.push('赛马至少勾两家（现在 1 家）——只有一家时和单发没区别，请取消赛马或再勾一家');
  // 带图：形态在这里拦得住；通道/模型/赛马/串联那几条等后端路由定了再判，这里不抢判（状态行只提示）
  const wBlock = attBlock(ATT_W);
  if (wBlock) bad.push(esc(wBlock));
  // 赛马+写：能开独立工作树时这是正常组合（不再拦）；开不了才拦，且口径与后端一致。
  // 目录还没体检完（isoPossible 返回 null）不在前端抢判，交给后端给分类报错。
  if (fan && body.allowWrite && isoPossible(body.workdir) === false && !cfg.fanoutAllowWrite) bad.push(
    '<b>赛马 + 「允许改文件」这次开不了独立工作树，会被拦住</b>：几家并行写同一个目录会互相覆盖，且没法说清谁的改动算数。'
    + '放开办法——① 选一个 git 仓库目录（要有 HEAD，<code>git init</code> 后先提交一次）；② 取消「允许改文件」只比方案；③ 取消赛马只发一家；'
    + '④ 确实要并写就把 config/agenthub.yaml 的 fanout.allow-write 设为 true 后重启，覆盖风险自担');
  if (bad.length) {
    err.innerHTML = bad.length > 1
      ? '这条指令有 ' + bad.length + ' 处要先解决：' + bad.map((b, i) => `<br>${i + 1}) ${b}`).join('')
      : bad[0];
    err.hidden = false; return;
  }
  const btn = $('#submit'); btn.disabled = true; btn.textContent = '开会话中…';
  let r;
  try { r = await jpost('/api/tasks', body); }
  finally { btn.disabled = false; btn.textContent = '开新会话并下发'; }
  if (r.error) {
    err.hidden = false;
    err.innerHTML = `<b>${esc(r.errorTitle || '下发失败')}</b>${esc(r.errorAdvice || '')}<div class="raw">原始：${esc(r.error)}</div>`;
    return;
  }
  $('#prompt').value = '';
  if (ATT_W) ATT_W.clear();   // 图只随这一条指令发一次，留在框里会让人以为下一轮还带着它
  err.hidden = true;
  if (fromEdAsk) resTrack(r.id);   // 面板发的那条：右下角挂上「看结果」
  // 「会话＝任务」合并成一个概念（X2）：首页下发＝在该工作区开一条新会话并跑第一轮，
  // 所以下发完不该停在首页等用户自己去找会话，也不该只跳任务详情——
  // 直接落到这条会话上（上面是它的对话历史与追问框），同时把刚跑的这一轮选中，时间线立刻开始流。
  // 老的下发入口（CLI/没有会话的历史任务）仍走原来的跳任务详情。
  openTab = 'tl';
  await refreshTasks();
  if (r.sessionId) {
    selSession = r.sessionId;
    await loadSessions();
    gotoSession(r.sessionId);
    openTask(r.id, true);
  } else {
    gotoTask(r.id);
  }
};
$('#agent').onchange = () => {
  updateWriteHint();
  fillModelSelect('#model', $('#agent').value, '', '#modelHint', true);
  $('#model').value = '';
};
$('#allowWrite').onchange = () => { updateWriteHint(); if ($('#fanout').checked) renderFanoutStat(PACK_WS); };
$('#budgetZero').onchange = () => { if ($('#fanout').checked) renderFanoutStat(PACK_WS); };
// 串联与赛马互斥：勾一个就把另一个显式取消并说明，不靠后端报错让人猜
$('#fanout').onchange = () => {
  orchestExclusive(PACK_WS, 'fan');
  renderFanout(PACK_WS); renderChain(PACK_WS);
};
$('#chain').onchange = () => {
  orchestExclusive(PACK_WS, 'chain');
  renderFanout(PACK_WS); renderChain(PACK_WS);
};
$('#chainRev').onchange = () => renderChain(PACK_WS);
$('#plan').onchange = () => {
  orchestExclusive(PACK_WS, 'plan');
  renderChain(PACK_WS);
};
$('#planPlanner').onchange = () => renderPlan(PACK_WS);
$('#briefMode').onchange = renderBriefBar;
$('#fanDef').onclick = () => { PACK_WS.sel = new Set(defaultFan()); renderFanout(PACK_WS); };
$('#purgeBtn').onclick = async () => {
  const probe = await jpost('/api/tasks/purge', {});          // 先问「会删多少」，不真删
  const n = probe.willDelete == null ? '—' : probe.willDelete;
  if (!await ahConfirm(`批量清理：将删除 ${n} 条已结束任务（成功/失败/已取消）\n`
    + '连同它们的事件、指标、审批记录与 runtime/data/tasks/任务id/ 档案目录，不可恢复。\n'
    + '执行中、排队中、等待审批的任务一条都不碰；工作区里已写下的代码不会被回滚。',
    { title: '批量清理已结束任务', danger: true, ok: '清理' })) return;
  const btn = $('#purgeBtn'); btn.disabled = true; btn.textContent = '清理中…';
  const r = await jpost('/api/tasks/purge', { confirm: true }, riskHdr('tasks.purge'));
  btn.disabled = false; btn.textContent = '清理已结束';
  if (r.error) { await ahAlert('清理失败：' + r.error); return; }
  selId = null; if (es) { es.close(); es = null; }
  $('#detail').innerHTML = '<div class="muted">已清理 ' + (r.deleted || 0) + ' 条任务</div>';
  await refreshTasks(); refreshHeader();
};
/* 会话内每一轮的「全部展开 / 全部折叠」：只改这一页的显示状态（记在 localStorage），不动任何数据 */
const sessRoundKeys = () => (sessDetail ? visibleRounds(sessDetail).rounds
  .map(r => sessDetail.id + '#' + r.key) : []);
$('#mfAllOpen').onclick = () => {
  const ks = sessRoundKeys();
  ks.forEach(k => { roundOpened.add(k); roundFolded.delete(k); });
  saveRoundFold(); if (sessDetail) renderMsgs(sessDetail);
};
$('#mfAllClose').onclick = () => {
  const ks = sessRoundKeys();
  ks.forEach(k => { roundFolded.add(k); roundOpened.delete(k); });
  saveRoundFold(); if (sessDetail) renderMsgs(sessDetail);
};
/* 弹屏看全貌：折叠条那个入口看整条会话，轮次行那个入口看单轮（见 app.js 中段的 openRoundModal） */
$('#mfFull').onclick = () => openRoundModal('');
$('#mfSearch').oninput = () => {
  sessSearch.seq++;
  clearTimeout(sessSearch.timer);
  sessSearch.status = 'idle'; sessSearch.result = null; sessSearch.error = '';
  $('#mfSearchClear').hidden = !$('#mfSearch').value.trim();
  const q = $('#mfSearch').value.trim();
  if (sessDetail) renderMsgs(sessDetail);
  if (q) sessSearch.timer = setTimeout(runSessSearch, 250);
};
$('#mfSearchClear').onclick = () => {
  clearTimeout(sessSearch.timer);
  $('#mfSearch').value = '';
  resetSessSearch();
  if (sessDetail) renderMsgs(sessDetail);
  $('#mfSearch').focus();
};
$('#rmClose').onclick = () => hideModal($('#roundModal'));
$('#rmRound').onchange = () => { rmCtx.key = $('#rmRound').value; paintRoundModal(); };
$('#rmAllOpen').onclick = () => { rmCtx.open = new Set(rmCtx.secs.map(s => s.key)); paintRmView(); };
$('#rmAllClose').onclick = () => { rmCtx.open = new Set(); paintRmView(); };
$('#rmSrc').onclick = () => { rmCtx.src = !rmCtx.src; paintRmView(); };
$('#rmCopy').onclick = () => rmCopy();
$('#rmMax').onclick = () => rmMaxSet(!$('#roundModal .rmbox').classList.contains('rmmax'));
$('#rmMin').onclick = () => rmMinSet(!$('#roundModal .rmbox').classList.contains('rmmin'));

/* 弹屏可拖：拽标题栏空白处挪窗外（按钮/下拉/输入框那几块不抢），全屏时先「还原」再拽。
   拖只活在这一次打开里：再次打开回到屏幕中央，不把上次的位置记成全局状态。 */
(() => {
  const head = $('#roundModal .rmhead');
  let drag = null;
  head.addEventListener('pointerdown', (e) => {
    if (e.button !== 0 || $('#roundModal').hidden) return;
    if (e.target.closest('button,select,input,label,a')) return;
    const box = $('#roundModal .rmbox');
    if (box.classList.contains('rmmax')) return;
    const r = box.getBoundingClientRect();
    drag = { dx: e.clientX - r.left, dy: e.clientY - r.top };
    box.classList.add('rmfloat');
    box.style.width = r.width + 'px';
    box.style.height = r.height + 'px';
    box.style.left = r.left + 'px';
    box.style.top = r.top + 'px';
    document.body.style.userSelect = 'none';
    e.preventDefault();
  });
  document.addEventListener('pointermove', (e) => {
    if (!drag) return;
    const box = $('#roundModal .rmbox');
    const w = box.offsetWidth, h = box.offsetHeight;
    const maxX = Math.max(0, innerWidth - Math.min(w, innerWidth));
    const maxY = Math.max(0, innerHeight - Math.min(h, innerHeight));
    box.style.left = Math.min(Math.max(0, e.clientX - drag.dx), maxX) + 'px';
    box.style.top = Math.min(Math.max(0, e.clientY - drag.dy), maxY) + 'px';
  });
  const stop = () => { if (drag) { drag = null; document.body.style.userSelect = ''; } };
  document.addEventListener('pointerup', stop);
  document.addEventListener('pointercancel', stop);
})();

/* 集成中心顶栏：重探 / 过滤 / 只看可接（过滤只影响这一页的显示，不动配置） */
$('#igRefresh').onclick = () => loadIntegrations(true);
$('#igUpd').onclick = () => igKickUpdateCheck();
$('#igQ').oninput = () => renderIntegrations();
$('#igAllOn').onclick = () => {
  igOnlyWire = !igOnlyWire;
  const b = $('#igAllOn');
  b.className = (igOnlyWire ? 'primary' : 'ghost') + ' mini';
  b.textContent = igOnlyWire ? '显示全部' : '只看可接';
  renderIntegrations();
};
$('#model').onchange = () => {
  const h = $('#modelHint');
  const m = $('#model').value;
  const base = h.textContent.replace(/\s*本次指定：.*$/, '');
  h.textContent = base + (m ? ` 本次指定：${m}（留空＝用通道默认，指定后不会静默换成别的）` : '');
};

/* ================= 启动 ================= */
// route() 原来写在这里，但「工具箱」那一段的 let（toolsBound 等）在更下面才初始化：
// 直接打开 #/tools（刷新、手机上存的书签、分享出去的地址）时 toolsEnter() 撞上 TDZ，
// 抛 "Cannot access 'toolsBound' before initialization"，整页数据加载就断在这一句，
// 手机访问卡永远停在「读取中…」。首屏路由必须等全部顶层声明都跑完，所以挪到文件最末尾。
setInterval(() => {
  if (document.hidden || !(view === 'sessions' || view === 'console')) return;
  // 没有进行中的轮次时降到 10 秒一刷（列表内容基本不变），有在跑的才保持 3 秒
  if (!anyLive && Date.now() - lastTaskPollAt < 9000) return;
  refreshTasks();
}, 3000);
setInterval(() => { if (!document.hidden) refreshApprovals(view === 'approvals'); }, 2500);
setInterval(() => { if (!document.hidden) tickApCountdown(); }, 1000);
setInterval(() => { if (!document.hidden) tickLiveBar(); }, 1000);
setInterval(() => { if (!document.hidden) refreshHeader(); }, 60000);
setInterval(() => { if (!document.hidden && view === 'metrics') refreshMetrics(); }, 20000);
setInterval(() => { if (!document.hidden) tickSessionAsk(); }, 2500);
// 页面切到后台就停掉这些轮询；切回来立刻补一轮，不用等下一个周期。
document.addEventListener('visibilitychange', () => {
  if (document.hidden) return;
  if (view === 'sessions' || view === 'console') refreshTasks();
  refreshApprovals(view === 'approvals');
  refreshHeader();
  tickApCountdown();
  tickSessionAsk();
  if (view === 'metrics') refreshMetrics();
});
// 左侧「集成」格子上的新版徽标不该要人先点进那一页才亮：界面起来后静默拉一次，之后每 5 分钟一次。
// 贵的不是这一句而是后端那一轮 GET——问过的包按 TTL（默认 12 小时）复用，所以这里多跑几次不会把镜像源问烦。
setTimeout(() => { if (view !== 'integrations') loadIntegrations(false, true); }, 2000);
setInterval(() => { if (!document.hidden && view !== 'integrations') loadIntegrations(false, true); }, 300000);

/* ================= 工具箱（第五十九批） =================
   JSON 格式化/校验、正则测试、SQL 格式化、HTTP 接口自测（限本机/内网，后端代理）、
   命令与服务（按工作区保存的服务命令：启动/停止/日志；一次性命令限时运行）。
   全部就地可用：不切窗口、不切工具；服务进程由平台登记/停止（含子进程树），日志环形缓冲+落盘。 */
let toolsBound = false, tlSvcTimer = 0, tlSvcLogKey = '', tlSvcEditTarget = '';
let tlSvcSaveSeq = 0, tlSvcListSeq = 0, tlRunSubSeq = 0;
const tlSvcWs = () => gsDir() || selWs || '';

function toolsEnter() {
  if (!toolsBound) { toolsBind(); toolsCardsBind(); tlMcpLoadConfig(); tlMcLoad(); tlLanLoad(); toolsBound = true; }
  // 独立页面放在工具箱里的维护卡（SQL 台数据源、Redis 连接…）各自登记到这里：
  // 每次进工具箱都让它们重取一遍名单（别端上次的旧表），本文件不认识具体是哪一张卡。
  (window.AgentHubToolbox || []).forEach(fn => {
    try { fn(); } catch (e) { console.warn('工具箱维护卡挂载失败：' + (e && e.message || e)); }
  });
  $('#tlSvcWs').textContent = '工作区：' + (tlSvcWs() || baseName(selWs || '') || '（未选）');
  tlSvcRefresh();
}

function toolsBind() {
  const $ = (s) => document.querySelector(s);
  // --- JSON ---
  $('#tlJsonFmt').onclick = () => tlJsonGo('fmt');
  $('#tlJsonMin').onclick = () => tlJsonGo('min');
  $('#tlJsonChk').onclick = () => tlJsonGo('chk');
  $('#tlJsonCopy').onclick = async () => {
    const v = $('#tlJsonOut').value;
    if (!v) return;
    try { await navigator.clipboard.writeText(v); $('#tlJsonMsg').textContent = '已复制到剪贴板'; }
    catch { $('#tlJsonMsg').textContent = '复制失败（浏览器剪贴板权限）'; }
  };
  function tlJsonGo(mode) {
    const src = $('#tlJsonIn').value, msg = $('#tlJsonMsg'), out = $('#tlJsonOut');
    msg.textContent = ''; out.value = '';
    if (!src.trim()) { msg.textContent = '先粘一段 JSON 进来'; return; }
    try {
      const o = JSON.parse(src);
      if (mode === 'chk') { msg.textContent = '✓ JSON 合法'; out.value = ''; return; }
      out.value = mode === 'min' ? JSON.stringify(o) : JSON.stringify(o, null, 2);
      msg.textContent = '✓ 合法，' + src.length + ' → ' + out.value.length + ' 字符';
    } catch (e) {
      msg.textContent = '✗ 不是合法 JSON：' + e.message;
      const m = /position (\d+)/.exec(e.message);
      if (m) { const p = +m[1]; out.value = src.slice(Math.max(0, p - 40), p) + ' ⛔ ' + src.slice(p, p + 40); }
    }
  }
  // --- 正则 ---
  $('#tlReRun').onclick = () => {
    const pat = $('#tlRePat').value, flags = ($('#tlReFlags').value || 'g').replace(/[^gimsuy]/g, '');
    const text = $('#tlReText').value, msg = $('#tlReMsg'), out = $('#tlReOut');
    msg.textContent = ''; out.textContent = '';
    if (!pat) { msg.textContent = '先写正则'; return; }
    let re;
    try { re = new RegExp(pat, flags.includes('g') ? flags : flags + 'g'); }
    catch (e) { msg.textContent = '✗ 正则写错：' + e.message; return; }
    const found = [...text.matchAll(re)];
    if (!found.length) { msg.textContent = '没有匹配'; return; }
    msg.textContent = '✓ 命中 ' + found.length + ' 处';
    out.textContent = found.slice(0, 200).map((m, i) =>
      (i + 1) + '. [' + m.index + '-' + (m.index + m[0].length) + '] ' + JSON.stringify(m[0])
      + (m.length > 1 ? ' · 组: ' + m.slice(1).map(x => x == null ? '∅' : x).join(' | ') : '')).join('\n');
  };
  // --- HTTP 自测 ---
  const TLHTTP_KEY = 'agenthub.httpHistory';
  const tlHttpNamed = h => !!(h && h.name && String(h.name).trim());
  const tlHttpHistLoad = () => {
    try {
      const a = JSON.parse(localStorage.getItem(TLHTTP_KEY) || '[]');
      const arr = Array.isArray(a) ? a.filter(x => x && typeof x === 'object') : [];
      // 命名过的永久保留且排最前（不占 50 条上限）；未命名的只留最近 50 条
      const named = arr.filter(tlHttpNamed).slice(0, 300);
      const plain = arr.filter(h => !tlHttpNamed(h)).slice(0, 50);
      return named.concat(plain);
    } catch (e) { return []; }
  };
  const tlHttpHistSave = () => {
    // 排序：已命名的在前，各自保持原有先后；清理/截断只针对未命名的
    const named = tlHttpHist.filter(tlHttpNamed).slice(0, 300);
    const plain = tlHttpHist.filter(h => !tlHttpNamed(h)).slice(0, 50);
    tlHttpHist = named.concat(plain);
    try {
      localStorage.setItem(TLHTTP_KEY, JSON.stringify(tlHttpHist));
    } catch (e) {
      // 本地存储快满：先丢最老的未命名，再丢最老的已命名，尽量保住记录
      try {
        let p = plain.slice(0, 20), n = named.slice(0, 120);
        tlHttpHist = n.concat(p);
        localStorage.setItem(TLHTTP_KEY, JSON.stringify(tlHttpHist));
      } catch (e2) { /* 还是写不进就本次窗口内留着 */ }
    }
  };
  let tlHttpHist = tlHttpHistLoad();
  const tlHttpHistPaint = () => {
    const box = $('#tlHttpHist');
    if (!box) return;
    if (!tlHttpHist.length) {
      box.innerHTML = '<div class="muted small" style="padding:2px 4px">还没有调用记录：填好方法/URL 点【发送】就会记在这里（未命名保留最近 50 次，刷新页面也还在；点【命名】可永久保留并排在最前）。</div>';
      return;
    }
    box.innerHTML = tlHttpHist.map((h, i) => {
      const named = tlHttpNamed(h);
      const nm = named ? String(h.name).trim() : '';
      return `<div class="tlhttp-it${named ? ' named' : ''}" data-i="${i}" title="点击把这一条填回上面的方法／URL／请求头／请求体${named ? '；已命名：永久保留并排在最前' : ''}">
        ${named ? `<span class="tlhttp-nm" title="已命名（永久保留、排在最前，不计入 50 条上限）：${esc(nm)}">${esc(nm)}</span>` : ''}
        <span class="tlhttp-m">${esc(h.method || 'GET')}</span>
        <span class="tlhttp-u" title="${esc(h.url || '')}">${esc(h.url || '')}</span>
        <span class="muted small tlhttp-s">${h.ok ? ('HTTP ' + esc(h.status)) : '失败'}${h.ms != null ? ' · ' + esc(h.ms) + 'ms' : ''}</span>
        <span class="muted small tlhttp-t">${h.t ? new Date(h.t).toLocaleString() : ''}</span>
        <button class="ghost mini" data-act="name" title="${named ? '重命名这条记录（留空则取消命名、恢复按最近 50 条清理）' : '给这条记录命名并永久保留（命名后不再被清理，排在前面）'}">${named ? '改名' : '命名'}</button>
        <button class="ghost mini" data-act="resend" title="按这条记录填入并再发一次">发送</button>
        <button class="ghost mini" data-act="del" title="删掉这一条记录">×</button>
      </div>`;
    }).join('');
  };
  $('#tlHttpHist').addEventListener('click', async e => {
    const row = e.target.closest('.tlhttp-it');
    if (!row) return;
    const i = Number(row.dataset.i), h = tlHttpHist[i];
    if (!h) return;
    const act = e.target.closest('[data-act]');
    if (act && act.dataset.act === 'del') {
      tlHttpHist.splice(i, 1); tlHttpHistSave(); tlHttpHistPaint(); return;
    }
    if (act && act.dataset.act === 'name') {
      const cur = tlHttpHist[i];
      if (!cur) return;
      const v = await ahPrompt('给这条调用记录起个名字（命名后永久保留、排在前面，不会被清理；留空则取消命名）', cur.name || '');
      if (v === null) return;
      cur.name = String(v).trim();
      tlHttpHistSave(); tlHttpHistPaint();
      return;
    }
    const mSel = $('#tlHttpMethod');
    mSel.value = h.method || 'GET';
    if (mSel.value !== (h.method || 'GET')) mSel.value = 'GET';
    $('#tlHttpUrl').value = h.url || '';
    $('#tlHttpHeaders').value = h.headers || '';
    $('#tlHttpBody').value = h.body || '';
    if (act && act.dataset.act === 'resend') $('#tlHttpSend').click();
  });
  $('#tlHttpHistClear').onclick = () => {
    // 只清未命名的；命名过的按约定一直保留（要删某一条已命名的点行内 ×）
    tlHttpHist = tlHttpHist.filter(tlHttpNamed);
    tlHttpHistSave(); tlHttpHistPaint();
  };
  tlHttpHistPaint();
  $('#tlHttpSend').onclick = async () => {
    const url = $('#tlHttpUrl').value.trim(), msg = $('#tlHttpMsg'), out = $('#tlHttpOut');
    if (!url) { msg.textContent = '先填 URL'; return; }
    const method = $('#tlHttpMethod').value;
    const headersText = $('#tlHttpHeaders').value, bodyText = $('#tlHttpBody').value;
    const headers = {};
    headersText.split('\n').forEach(l => {
      const i = l.indexOf(':');
      if (i > 0) headers[l.slice(0, i).trim()] = l.slice(i + 1).trim();
    });
    msg.textContent = '请求中…';
    const r = await jpost('/api/tools/http', { method, url, headers, body: bodyText });
    // 调用记录：成功失败都记（新的一条排在未命名的最上面；已命名的永久保留在最前）；
    // 请求头/体过大时截断免得塞爆本地存储
    tlHttpHist.unshift({
      t: Date.now(), method, url, ok: !!(r && !r.error), status: r && r.status, ms: r && r.ms,
      headers: headersText.length > 8000 ? headersText.slice(0, 8000) : headersText,
      body: bodyText.length > 20000 ? bodyText.slice(0, 20000) : bodyText
    });
    tlHttpHistSave();   // 里面排序（命名在前）并把未命名的截到最近 50 条
    tlHttpHistPaint();
    if (!r || r.error) { msg.textContent = ''; out.textContent = '✗ ' + ((r && r.error) || '请求失败'); return; }
    msg.textContent = r.status + ' · ' + r.ms + 'ms · ' + r.bytes + ' 字节';
    let body = r.body || '';
    try { body = JSON.stringify(JSON.parse(body), null, 2); } catch { /* 非 JSON 原样 */ }
    out.textContent = 'HTTP ' + r.status + ' · ' + r.ms + 'ms\n\n' + body;
  };
  // --- 命令与服务 ---
  $('#tlSvcAdd').onclick = async () => {
    const name = $('#tlSvcName').value.trim(), cmd = $('#tlSvcCmd').value.trim();
    const ws = tlSvcWs(), editTarget = tlSvcEditTarget, my = ++tlSvcSaveSeq;
    if (!ws) { ahSay('先在顶栏选一个工作区（服务按工作区区分）'); return; }
    if (!name || !cmd) { ahSay('服务名和命令都要填'); return; }
    const current = () => my === tlSvcSaveSeq && tlSvcWs() === ws && tlSvcEditTarget === editTarget && view === 'tools';
    let lr;
    try { lr = await jget('/api/svc/list?ws=' + encodeURIComponent(ws)); }
    catch (e) { if (current()) ahSay('服务名单读取失败：' + ((e && e.message) || e)); return; }
    if (!current()) return;
    if (lr && lr.error) { ahSay('服务名单读取失败：' + lr.error); return; }
    const list = ((lr && lr.services) || []).map(s => ({ ...s }));
    if (editTarget) {
      const it = list.find(s => s.name === editTarget);
      if (!it) { ahSay('要改的那条服务已经不在名单里了（可能刚被删）。这条按新增处理。'); list.push({ name, cmd }); }
      else { it.name = name; it.cmd = cmd; }
    } else list.push({ name, cmd });
    let sr;
    try { sr = await jpost('/api/svc/save', { ws, services: list }); }
    catch (e) { sr = { error: (e && e.message) || e }; }
    if (!current()) return;
    if (sr && sr.error) { ahSay('服务没保存：' + sr.error); return; }
    // 保存期间用户可能又改了输入框：只清掉仍与本次提交完全相同的值，新输入不能跟着被抹掉。
    if ($('#tlSvcName').value.trim() === name && $('#tlSvcCmd').value.trim() === cmd) {
      $('#tlSvcName').value = ''; $('#tlSvcCmd').value = '';
      tlSvcEditTarget = ''; $('#tlSvcAdd').textContent = '添加';
    }
    tlSvcRefresh();
  };
  // 常用命令字典（第六十六批补④改：按类型分组下拉，用户点单「git 一组下拉、maven 一组、svn 一组」）。
  // 选中即填进命令框，select 弹回类型名好连选；svn 命令要在 svn 工作副本目录里跑才有意义。
  const TL_QUICK = {
    tlQGit: [
      ['git status', 'status：看改动'],
      ['git pull', 'pull：拉取更新'],
      ['git push', 'push：推送'],
      ['git log --oneline -15', 'log：最近 15 条提交'],
      ['git diff --stat', 'diff：改动统计'],
      ['git branch -a', 'branch：分支列表（含远端）'],
      ['git stash', 'stash：暂存当前未提交改动（工作区回到干净）'],
      ['git stash pop', 'stash pop：恢复最近一次暂存，并从栈里移除'],
      ['git stash list', 'stash list：看暂存栈里有几份'],
      ['git reset --soft HEAD~1', '撤销最近一次提交：改动保留，仍在暂存区（没推送时用）'],
      ['git reset --mixed HEAD~1', '撤销最近一次提交：改动保留，退回工作区（不删文件）'],
      ['git revert HEAD --no-edit', '撤销最近一次提交并生成一条反向提交（已经推送时用这个，不改历史）'],
      ['git commit --amend --no-edit', '把当前暂存并进上一次提交，提交信息不变'],
      ['git restore --staged .', '取消暂存：改动留在工作区'],
      ['git fetch --all --prune', 'fetch：拉全部分支，并清掉失效的远端引用'],
      ['git reflog -20', 'reflog：最近 20 次 HEAD 移动（撤销提交后靠它找回）'],
    ],
    tlQMvn: [
      ['mvn -q compile', 'compile：编译'],
      ['mvn test', 'test：跑测试'],
      ['mvn clean package -DskipTests', 'clean package：打包（跳过测试）'],
      ['mvn spring-boot:run', 'spring-boot:run：启动应用'],
      ['mvn dependency:tree', 'dependency:tree：依赖树'],
    ],
    tlQSvn: [
      ['svn status', 'status：看改动'],
      ['svn update', 'update：更新到最新'],
      ['svn log -l 10', 'log：最近 10 条提交'],
      ['svn diff', 'diff：改动内容'],
      ['svn info', 'info：工作副本信息'],
    ],
  };
  for (const [selId, items] of Object.entries(TL_QUICK)) {
    const sel = document.getElementById(selId);
    if (!sel) continue;
    sel.innerHTML = `<option value="">${sel.querySelector('option') ? sel.querySelector('option').textContent : selId}</option>`
      + items.map(([v, t]) => `<option value="${escA(v)}">${esc(t)}</option>`).join('');
    sel.onchange = () => {
      if (!sel.value) return;
      $('#tlRunCmd').value = sel.value;
      $('#tlRunCmd').focus();
      sel.selectedIndex = 0;   // 弹回类型名：同一条可以再选、换选别的类型互不影响
    };
  }
  // 目录下拉（第六十六批，用户点单「选工作区选目录执行 git/maven」）：当前落点 + 全部已登记工作区。
  // loadWorkspaces 回来后重填一次（名单可能刚变化）。
  function tlRunWsFill() {
    const sel = $('#tlRunWs');
    if (!sel) return;
    const cur = gsDir() || selWs || '';
    const opts = [];
    if (cur) opts.push({ v: cur, t: '当前落点 · ' + baseName(cur) });
    for (const w of workspaces || []) {
      if (w.hidden) continue;
      if (opts.some(o => normAbs(o.v) === normAbs(w.path))) continue;
      opts.push({ v: w.path, t: (w.name || baseName(w.path)) });
    }
    if (!opts.length) opts.push({ v: '', t: '（还没有可选目录）' });
    const prev = sel.value;
    sel.innerHTML = opts.map(o => `<option value="${escA(o.v)}">${esc(o.t)}</option>`).join('');
    if (prev && opts.some(o => o.v === prev)) sel.value = prev;
    else if (cur) sel.value = cur;
    tlRunSubFill();
  }
  // 子目录级联（第六十六批补，用户实报「只能选工作区，maven 在 unifiedvisit 那一层跑不了」）：
  // 选定工作区后列出它下面的一级子目录，命令在「工作区根 或 任一子目录」里跑。
  async function tlRunSubFill() {
    const sel = $('#tlRunSub'), wsSel = $('#tlRunWs');
    if (!sel || !wsSel) return;
    const my = ++tlRunSubSeq, ws = wsSel.value || '';
    if (!ws) { sel.innerHTML = '<option value="">（先选工作区）</option>'; sel.disabled = true; return; }
    sel.innerHTML = '<option value="">（读取子目录…）</option>'; sel.disabled = false;
    let subs = [];
    try {
      const r = await jget('/api/fs/list?path=' + encodeURIComponent(ws));
      subs = (r.entries || []).filter(x => x.directory).map(x => ({ v: x.path, t: x.name }));
    } catch (e) { /* 拉不到就只剩工作区根 */ }
    if (my !== tlRunSubSeq || wsSel.value !== ws || !sel.isConnected || view !== 'tools') return;
    const prev = sel.dataset.prev || '';
    sel.innerHTML = `<option value="${escA(ws)}">（工作区根）</option>`
      + subs.map(s => `<option value="${escA(s.v)}">${esc(s.t)}</option>`).join('');
    sel.value = prev && (prev === ws || subs.some(s => s.v === prev)) ? prev : ws;
    sel.dataset.prev = sel.value;
  }
  $('#tlRunWs').onchange = () => { $('#tlRunSub').dataset.prev = ''; tlRunSubFill(); };
  tlRunWsFill();
  $('#tlRunGo').onclick = async () => {
    // 子目录优先（第六十六批补）：maven 在项目那层跑才找得到 pom
    const ws = $('#tlRunSub') && $('#tlRunSub').value || $('#tlRunWs').value || gsDir() || selWs || '';
    const cmd = $('#tlRunCmd').value.trim();
    if (!ws || !cmd) { ahSay('先选目录并填命令'); return; }
  const out = $('#tlSvcOut'), btn = $('#tlRunGo');
    btn.disabled = true; out.textContent = `在 ${ws} 里运行（限时 600 秒）…`;
    let r;
    try { r = await jpost('/api/tools/run', { ws, cmd }); }
    catch (e) { r = { error: '运行请求失败：' + ((e && e.message) || e) }; }
    finally { btn.disabled = false; }   // 请求失败也要把「运行」钮放回来（审查修复：以前灰死到刷新）
    // 命令回来了就当盘可能被动过（mvn / git / 任意脚本都可能写文件）：树缓存走唯一失效口重拉。
    // 只读命令（dir 之类）刷一次也只是重画，成本一次请求，比「跑了 mvn install 树里还是旧 target」划算。
    fsInvalidate(true);
    if (!r || r.error) { out.textContent = '✗ ' + ((r && r.error) || '运行失败'); return; }
    out.textContent = '退出码 ' + r.exit + ' · ' + r.ms + 'ms\n\n' + (r.output || '（无输出）');
  };
  $('#tlSvcWs').textContent = '工作区：' + (gsDir() || baseName(selWs || '') || '（未选）');
}

/* 服务列表的读取与刷新：按当前工作区（gsDir/selWs）拉预设与运行态，一行一名：启动/停止/日志 */
async function tlSvcRefresh() {
  const my = ++tlSvcListSeq, ws = tlSvcWs();
  const box = $('#tlSvcList');
  if (!box) return;
  if (!ws) { box.innerHTML = '<div class="muted small">先在顶栏选一个工作区</div>'; return; }
  let r;
  try { r = await jget('/api/svc/list?ws=' + encodeURIComponent(ws)); }
  catch (e) {
    // 5 秒一刷的轮询不能裸奔（审查修复）：失败在列表里说一句，不再产生 unhandled rejection
    if (my === tlSvcListSeq && tlSvcWs() === ws && view === 'tools')
      box.innerHTML = `<div class="muted small">服务名单读取失败（5 秒后重试）：${esc((e && e.message) || e)}</div>`;
    return;
  }
  if (my !== tlSvcListSeq || tlSvcWs() !== ws || view !== 'tools') return;
  const svcs = (r && r.services) || [];
  if (!svcs.length) { box.innerHTML = '<div class="muted small">这个工作区还没有配服务。下面加一条（名字 + 启动命令），启动后日志就地看。</div>'; return; }
  box.innerHTML = svcs.map(s => {
    const run = s.running;
    return `<div class="hgrp" style="margin:4px 0;align-items:center">
      <span class="st ${run ? 'succeeded' : 'readonly'}">${run ? '运行中' : '未运行'}</span>
      <b style="min-width:90px">${esc(s.name)}</b>
      <span class="muted small" style="flex:1;overflow:hidden;text-overflow:ellipsis" title="${escA(s.cmd)}">${esc(clip(s.cmd, 60))}</span>
      <button class="ghost mini" data-svc="${escA(s.name)}" data-op="start" ${run ? 'disabled' : ''}>启动</button>
      <button class="ghost mini" data-svc="${escA(s.name)}" data-op="stop" ${run ? '' : 'disabled'}>停止</button>
      <button class="ghost mini" data-svc="${escA(s.name)}" data-op="log">日志</button>
      <button class="ghost mini" data-svcedit="${escA(s.name)}" title="把这条服务的名字与命令填回下面两个框，改完点「保存修改」（运行中的先停止再改）">改</button>
      <button class="ghost mini" data-svcdel="${escA(s.name)}" title="从这个工作区的服务名单里删掉这一条（不碰正在跑的进程，只删名单）">删</button>
    </div>`;
  }).join('');
  box.querySelectorAll('[data-svc]').forEach(b => b.onclick = async () => {
    const op = b.dataset.op, svc = b.dataset.svc;
    b.disabled = true;
    let rr;
    try { rr = await jpost('/api/svc/' + op, { ws, name: svc }); }
    catch (e) { rr = { error: (e && e.message) || e }; }
    b.disabled = false;
    if (tlSvcWs() !== ws || view !== 'tools') return;
    if (rr && rr.error) { ahSay('没成功：' + rr.error); return; }
    if (op === 'log') { tlSvcLogKey = ws + '|' + svc; $('#tlSvcOut').textContent = (rr.log || []).join('\n') || '（还没有输出）'; return; }
    tlSvcRefresh();
  });
  // 「改」：填回输入框进编辑态（添加钮变「保存修改」）；「删」：确认后从名单移除
  box.querySelectorAll('[data-svcedit]').forEach(b => b.onclick = () => {
    const s = svcs.find(x => x.name === b.dataset.svcedit);
    if (!s) return;
    if (s.running) { ahSay('这条服务正在运行：先点「停止」，再改。'); return; }
    tlSvcSaveSeq++;                 // 让上一轮保存/删除回包失效，不能回来改掉刚选的目标
    tlSvcEditTarget = s.name;
    $('#tlSvcName').value = s.name;
    $('#tlSvcCmd').value = s.cmd;
    $('#tlSvcAdd').textContent = '保存修改';
    $('#tlSvcName').focus();
  });
  box.querySelectorAll('[data-svcdel]').forEach(b => b.onclick = async () => {
    const name = b.dataset.svcdel;
    if (!await ahConfirm('从服务名单里删掉「' + name + '」？（只删名单，不碰盘上的文件）')) return;
    const my = ++tlSvcSaveSeq, oldName = $('#tlSvcName').value, oldCmd = $('#tlSvcCmd').value;
    const current = () => my === tlSvcSaveSeq && tlSvcWs() === ws && view === 'tools';
    let lr;
    try { lr = await jget('/api/svc/list?ws=' + encodeURIComponent(ws)); }
    catch (e) { if (current()) ahSay('服务名单读取失败：' + ((e && e.message) || e)); return; }
    if (!current()) return;
    if (lr && lr.error) { ahSay('服务名单读取失败：' + lr.error); return; }
    const list = ((lr && lr.services) || []).filter(x => x.name !== name);
    let sr;
    try { sr = await jpost('/api/svc/save', { ws, services: list }); }
    catch (e) { sr = { error: (e && e.message) || e }; }
    if (!current()) return;
    if (sr && sr.error) { ahSay('服务没删除：' + sr.error); return; }
    if (tlSvcEditTarget === name && $('#tlSvcName').value === oldName && $('#tlSvcCmd').value === oldCmd) {
      tlSvcEditTarget = ''; $('#tlSvcAdd').textContent = '添加'; $('#tlSvcName').value = ''; $('#tlSvcCmd').value = '';
    }
    tlSvcRefresh();
  });
  // 点过「日志」的服务如果还在运行，5 秒一刷时自动续日志尾巴（就地跟尾，不用反复点）
  if (tlSvcLogKey && tlSvcLogKey.startsWith(ws + '|')) {
    const logName = tlSvcLogKey.slice(ws.length + 1);
    const cur = svcs.find(s => s.name === logName);
    if (cur && cur.running) {
      const lr = await jpost('/api/svc/log', { ws, name: logName });
      const out = $('#tlSvcOut');
      if (my === tlSvcListSeq && tlSvcWs() === ws && lr && lr.log && out && view === 'tools')
        out.textContent = lr.log.join('\n') || '（还没有输出）';
    }
  }
}
setInterval(() => { if (!document.hidden && view === 'tools') tlSvcRefresh(); }, 5000);   // 工具箱页上的服务运行态 5 秒一刷
// 启动完整性标记（第六十批自愈）：这行是 app.js 的最后一行——顶层全部执行完才会置位。
// index.html 的 inline 自愈检查靠它判「脚本是否半路死掉」（内嵌 webview 偶发的解析执行中断，
// 表现为 let 绑定 TDZ、整页无响应）；真实中断发生时 load 后 2 秒整页重载一次（防循环见 index.html）。
window.__AH_BOOTED = true;
try { sessionStorage.removeItem('ah_boot_retry'); } catch (e) { }   // 这次起来了：下次再挂还允许自愈一刀

/* ================= 任务看板（第六十批，F） =================
   「手上几条活、各自什么状态一眼可见」：数据就是任务列表（最近 300 轮），按状态分五列。
   本机单用户不做拖拽改状态（状态是平台/Agent 推进的事实，不是看板上手改的字段）；
   点卡片跳会话页——轮次详情在那边，看板只管全景。 */
const BOARD_COLS = [
  { label: '排队中',     states: ['draft', 'routed', 'queued'],  cls: '' },
  { label: '运行中',     states: ['running'],                    cls: 'bdoing' },
  { label: '等审批',     states: ['awaiting_approval'],          cls: 'bap' },
  { label: '已完成',     states: ['succeeded'],                  cls: 'bok' },
  { label: '失败 / 取消', states: ['failed', 'cancelled'],        cls: 'bad' },
];
let boardTimer = 0;
function boardEnter() { boardRefresh(); }
async function boardRefresh() {
  const grid = $('#boardGrid'), stat = $('#boardStat');
  if (!grid) return;
  // 骨架先行（用户实报「看板半天不加载」）：列头立刻画出来，数据回来再填卡片
  grid.innerHTML = BOARD_COLS.map(c =>
    `<div class="bcol"><div class="bcolhd ${c.cls}">${c.label} <b>…</b></div>
     <div class="muted small" style="padding:6px 2px">正在拉取…</div></div>`).join('');
  let ts;
  try { ts = await jget('/api/tasks/board'); }
  catch (e) { grid.innerHTML = '<div class="err" style="grid-column:1/-1">任务列表拉不到：' + esc((e && e.message) || e) + '</div>'; return; }
  if (!Array.isArray(ts)) ts = [];
  grid.innerHTML = BOARD_COLS.map(c => {
    const items = ts.filter(t => c.states.includes(t.state));
    const cards = items.slice(0, 30).map(t => {
      const first = String(t.prompt || '');
      const line = first.length > 64 ? first.slice(0, 64) + '…' : (first || '（没有指令文本）');
      const ev = t.lastEvent ? String(t.lastEvent) : '';
      const when = t.startedAt ? boardDur(t.startedAt, t.finishedAt) : '';
      const cost = (t.costUsd != null && t.costUsd > 0) ? '$' + Number(t.costUsd).toFixed(4) : '';
      return `<div class="bcard ${c.cls}" data-sid="${escA(t.sessionId || '')}" data-tid="${escA(t.id || '')}"
          title="${escA(t.id + ' · ' + (t.agentId || '') + ' · ' + (t.model || '') + '\n' + first)}">
        <div class="bcrow1"><b class="bcagent">${esc(t.agentId || '?')}</b><span class="muted small">${esc(t.model || '')}</span>
          <span class="muted small" style="margin-left:auto">${esc(when)}</span>${cost ? `<span class="muted small">${esc(cost)}</span>` : ''}</div>
        <div class="bcline">${esc(line)}</div>
        ${ev ? `<div class="muted small bcev">▸ ${esc(ev)}</div>` : ''}
        <div class="muted small" style="opacity:.7">${esc(t.id)} · 会话 ${esc((t.sessionId || '').slice(-8))}</div>
      </div>`;
    }).join('');
    return `<div class="bcol">
      <div class="bcolhd ${c.cls}">${c.label} <b>${items.length}</b>${items.length > 30 ? `<span class="muted small">（显示前 30）</span>` : ''}</div>
      ${cards || '<div class="muted small" style="padding:6px 2px">空</div>'}
    </div>`;
  }).join('');
  grid.querySelectorAll('.bcard').forEach(el => el.onclick = () => {
    const sid = el.dataset.sid;
    if (!sid) return;
    showView('sessions');
    openSession(sid);
  });
  const doing = ts.filter(t => !BOARD_COLS[3].states.includes(t.state) && !BOARD_COLS[4].states.includes(t.state)).length;
  if (stat) stat.textContent = '最近 ' + ts.length + ' 轮 · 在手 ' + doing + ' 条';
}
function boardDur(s, f) {
  const end = f || Date.now();
  const d = Math.max(0, end - s);
  if (d < 60000) return Math.round(d / 1000) + ' 秒' + (f ? '' : '（进行中）');
  if (d < 3600000) return Math.floor(d / 60000) + ' 分 ' + Math.round((d % 60000) / 1000) + ' 秒' + (f ? '' : '（进行中）');
  return Math.floor(d / 3600000) + ' 时 ' + Math.floor((d % 3600000) / 60000) + ' 分' + (f ? '' : '（进行中）');
}
setInterval(() => { if (!document.hidden && view === 'board') boardRefresh(); }, 15000);   // 看板页 15 秒一刷

/* ---------- 工具箱的两文件对比卡与 MCP 卡（第六十批） ----------
   两文件对比：右键两步流之外永远找得到的常驻入口（两个路径输入框）；
   MCP 卡：展示本机 mcpServers 配置（路径从 /api/overview 的 home 拼），一键复制、一键自检。 */
function toolsCardsBind() {
  const go = () => {
    const a = $('#tlCmpA').value.trim(), b = $('#tlCmpB').value.trim(), msg = $('#tlCmpMsg');
    if (!a || !b) { msg.textContent = '两个路径都要填'; return; }
    msg.textContent = '';
    openTwoDiff(a, b);
  };
  $('#tlCmpGo').onclick = go;
  $('#tlCmpSwap').onclick = () => {
    const a = $('#tlCmpA').value, b = $('#tlCmpB').value;
    $('#tlCmpA').value = b; $('#tlCmpB').value = a;
  };
  $('#tlCmpB').addEventListener('keydown', e => { if (e.key === 'Enter') go(); });
  $('#tlMcpCopy').onclick = async () => {
    try { await navigator.clipboard.writeText($('#tlMcpCfg').textContent); $('#tlMcpMsg').textContent = '已复制，粘到目标工具的 mcpServers 里'; }
    catch { $('#tlMcpMsg').textContent = '复制失败（浏览器剪贴板权限），手动框选复制'; }
  };
  $('#tlMcpProbe').onclick = async () => {
    const msg = $('#tlMcpMsg');
    msg.textContent = '自检中…';
    const script = tlMcpCfgData && tlMcpCfgData.script;
    if (!script) { msg.textContent = '配置还没拿到'; return; }
    try {
      const r = await jpost('/api/tools/run', { ws: '', cmd: 'node "' + script + '" --selfcheck' });
      if (r && r.error) { msg.textContent = '自检失败：' + r.error; return; }
      msg.textContent = String(r.output || '').includes('"ok":true')
        ? '✓ 脚本可跑、平台可达（工具清单 ' + (String(r.output).match(/"tools":(\d+)/) || [])[1] + ' 个）'
        : '输出：' + String(r.output || '（无输出）').slice(0, 120);
    } catch (e) { msg.textContent = '自检失败：' + ((e && e.message) || e); }
  };
}
let tlMcpCfgData = null;   // /api/mcp/config 的缓存：{script, note, config}
/* ---------- 手机访问卡（第六十二批）：开关状态 + 局域网地址 + 令牌 ----------
   令牌与完整地址只对本机请求返回（后端按 remoteAddr 判）——局域网上的其它设备拿着旧令牌
   也从这口拿不到令牌本身。开关在 config\agenthub.yaml 的 network.lan-access，改完要重启。 */
async function tlLanLoad() {
  const box = $('#tlLanBody');
  if (!box) return;
  try {
    const j = await jget('/api/lan/info');
    if (!j.enabled) {
      box.innerHTML = '<div class="muted">当前关着（默认）：平台只监听本机 127.0.0.1，手机连不上。</div>'
        + (j.howto ? `<div class="hint" style="margin-top:6px">${esc(j.howto)}</div>` : '');
      return;
    }
    const ips = (j.ips || []);
    if (!ips.length) { box.innerHTML = '<div class="err">这台机器没找到局域网 IPv4 地址（没连 WiFi/网线？）。</div>'; return; }
    // 平台模式下界面挂在 /hub 前缀下：入口是 /hub/ 不是 /，拼手机地址时要带上这个前缀。
    // entry 统一成「以单个斜杠结尾」：prefix 空时是 "/"，"/hub" 时是 "/hub/"。
    const prefix = (j.pathPrefix || '').replace(/\/+$/, '');
    const entry = prefix + '/' || '/';
    // 隧道公网地址优先（第六十二批补）：cloudflared 在跑时 tunnel 字段给出 trycloudflare 的 HTTPS 地址，
    // 电脑和手机不在一个地方也能用；隧道没跑就回落到局域网地址（同 WiFi 场景）。
    const tunnel = j.tunnel || '';
    // 只有本机请求才拿得到 token（后端按 Host+remoteAddr 判）。手机/外网打开本卡时 token 为空，
    // 这时"完整地址"没有可展示的东西——直接给当前地址栏这条（它本身就是能用的公网地址）。
    const local = !!j.token;
    // 设了密码：地址不带令牌，手机打开先输密码（页面能开、接口靠会话过闸——不再依赖手机浏览器存不存 Cookie）。
    // 没设密码：仍是老口径，地址里带 ?t=令牌。
    const tk = j.passSet ? '' : (j.token || '');
    const tkWhy = j.passSet ? '' : (j.token ? '' : '（令牌为空——检查 lan-token.txt）');
    const lanUrl = 'http://' + ips[0] + ':' + (j.port || 8317) + entry + (tk ? '?t=' + tk : tkWhy);
    // 隧道地址同样要带 /hub 前缀：不带的话落到平台门户页（那边没有 app.js，令牌不会写进 cookie），
    // 再点进 AgentHub 就是无令牌 403。直接落到 /hub/ 才是一次打开、令牌记住。
    const tunnelUrl = tunnel ? tunnel + entry + (tk ? '?t=' + tk : '') : '';
    // 从外网/手机上看这张卡：地址栏那条就是能用的一条（可能是隧道，也可能是 Tailscale 的 100.x）。
    // 不再回落到局域网地址——那串 IP 在手机上根本不通，展示出来只会误导。
    const primary = tunnelUrl || (local ? lanUrl : location.origin + entry);
    const kind = tunnel ? '公网 HTTPS 地址（电脑手机不在一起时用这个；令牌仍是闸门）'
      : (local ? '局域网地址（同一个 WiFi 里用）' : '当前地址（你现在就是从外网/局域网连进来的）');
    const ipSel = (!tunnel && ips.length > 1)
      ? `<select id="tlLanIp" class="mini" style="margin:6px 0">${ips.map(i => `<option value="${escA(i)}">${esc(i)}</option>`).join('')}</select>`
      : '';
    box.innerHTML = `
      <div>${tunnel ? '<b style="color:var(--ok)">外网隧道运行中</b>'
        : (local ? '外网隧道未启动（只支持同 WiFi 访问）'
                 : '<b style="color:var(--ok)">已经连上了</b>（这个页面本身来自外网；完整地址请在电脑上打开本卡复制）')}</div>
      <div class="hgrp" style="margin:8px 0"><input id="tlLanUrl" class="mini" style="flex:1" readonly value="${escA(primary)}">
        <button id="tlLanCopy" class="ghost mini">复制地址</button></div>
      <div class="muted small">${esc(kind)}${ipSel}</div>
      ${local ? `
      <div class="hgrp" style="margin:10px 0 4px;align-items:center;gap:6px">
        <b style="font-size:12.5px">访问密码</b>
        <span class="pill ${j.passSet ? 'free' : ''}" id="tlLanPassSt">${j.passSet ? '已设置' : '未设置'}</span>
        <input id="tlLanPass" class="mini" type="password" autocomplete="new-password" placeholder="${j.passSet ? '输入新密码即修改' : '设置后手机打开地址先输密码'}" style="flex:1;min-width:120px">
        <button id="tlLanPassSave" class="ghost mini">${j.passSet ? '修改密码' : '设置密码'}</button>
        ${j.passSet ? '<button id="tlLanPassClear" class="ghost mini" title="清除密码：手机访问回到只靠地址令牌的口径（已登录的会话全部失效）">清除</button>' : ''}
      </div>
      <div class="muted small" id="tlLanPassNote">${j.passSet
        ? '手机/外网打开上面的地址会先要求输入密码，输对后 12 小时内免输；换密码或平台重启后要重输。本机使用从不需要密码。'
        : '未设密码时仍靠地址里的令牌放行（手机浏览器不存 Cookie 时会出现页面能开、操作发不出去）。建议设一个。'}</div>` : ''}
      ${(tunnel || !local) ? '' : `<div class="hint">要在外面（手机不在同一 WiFi）也能用：什么都不用装，保持 Cloudflare 隧道跑着即可
        （D:\\ah_tools\\cloudflared\\ 下的启停脚本会自动读当前端口建隧道，开机自启也跟着）——隧道一跑，这条卡里出现的
        https://…trycloudflare.com 地址就是公网地址，纯血鸿蒙的浏览器直接开；快速隧道地址随重启会变，以这条卡里显示的最新地址为准。</div>`}`;
    const rebuild = () => {
      const ip = ips.length > 1 && !tunnel ? ($('#tlLanIp') || {}).value : ips[0];
      const inp = $('#tlLanUrl');
      if (inp && !tunnel) inp.value = 'http://' + ip + ':' + (j.port || 8317) + entry + (tk ? '?t=' + tk : tkWhy);
    };
    if (ips.length > 1 && !tunnel) { const sel = $('#tlLanIp'); if (sel) sel.onchange = rebuild; }
    // 密码维护（只在本机看得到）：设置 / 修改 / 清除，回执与新的状态当场重画这一张卡
    const passSave = $('#tlLanPassSave');
    if (passSave) passSave.onclick = async () => {
      const v = ($('#tlLanPass') || {}).value || '';
      if (v.length && v.length < 4) { ahSay('密码至少 4 位'); return; }
      passSave.disabled = true;
      const r = await jpost('/api/lan/pass', { password: v });
      passSave.disabled = false;
      ahSay(r.ok ? (r.note || '已保存') : ('没保存：' + (r.error || '原因未知')), !!r.ok);
      if (r.ok) tlLanLoad();
    };
    const passClear = $('#tlLanPassClear');
    if (passClear) passClear.onclick = async () => {
      const okv = await ahConfirm('清除手机访问密码？清除后手机访问回到只靠地址令牌的口径，已登录的会话全部失效。', { title: '清除访问密码', ok: '清除' });
      if (!okv) return;
      passClear.disabled = true;
      const r = await jpost('/api/lan/pass', { password: '' });
      ahSay(r.ok ? (r.note || '已清除') : ('没清除：' + (r.error || '原因未知')), !!r.ok);
      if (r.ok) tlLanLoad();
    };
    $('#tlLanCopy').onclick = async () => {
      const v = $('#tlLanUrl').value;
      try { await navigator.clipboard.writeText(v); const b = $('#tlLanCopy'); if (b) b.textContent = '已复制'; setTimeout(() => { const b2 = $('#tlLanCopy'); if (b2) b2.textContent = '复制地址'; }, 1500); }
      catch { ahPrompt('复制这个地址发到手机：', v); }
    };
  } catch (e) {
    box.innerHTML = '<div class="err">状态读不到：' + esc((e && e.message) || e) + '</div>';
  }
}
async function tlMcpLoadConfig() {
  const el = $('#tlMcpCfg'), msg = $('#tlMcpMsg');
  if (!el) return;
  try {
    const j = await jget('/api/mcp/config');
    if (j.error) { el.textContent = '（桥脚本缺失：' + j.error + '）'; return; }
    tlMcpCfgData = j;
    el.textContent = JSON.stringify(j.config, null, 2);
    if (msg && j.note) msg.textContent = j.note;
  } catch (e) {
    el.textContent = '（配置拿不到：' + ((e && e.message) || e) + '）';
  }
}

/* ---------- MCP 管理（第六十一批）：登记一份 → 勾选下发到多家 CLI 配置 ----------
   后端 McpManager：写入前整份备份、只动 mcpServers 键、临时文件原子替换；codex 是 TOML 不下发。
   下发=改用户 CLI 的配置文件，所以先列清单确认（哪些家、每家现存什么）再发。 */
let tlMcReg = null;          // /api/mcp/registry 的缓存 {servers, targets}
let tlMcDeployFor = '';      // 当前正在下发面板里的登记名
let tlMcSeq = 0;

async function tlMcLoad(keepMessage) {
  const box = $('#tlMcList');
  if (!box) return;
  const my = ++tlMcSeq;
  let reg;
  try { reg = await jget('/api/mcp/registry'); }
  catch (e) { if (my === tlMcSeq) box.innerHTML = '<div class="err">登记读不到：' + esc((e && e.message) || e) + '</div>'; return; }
  if (my !== tlMcSeq) return;
  tlMcReg = reg;
  const ss = tlMcReg.servers || [];
  let html = !ss.length ? '<div class="muted small">还没有登记。下面一行填名字/命令/参数，点「登记」。</div>'
    : ss.map(s => `<div class="hgrp" style="margin:4px 0;align-items:center">
      <b style="min-width:90px">${esc(s.name)}</b>
      <span class="muted small" style="flex:1;overflow:hidden;text-overflow:ellipsis" title="${escA(s.command + ' ' + (s.args || []).join(' '))}">${esc(s.command + ' ' + clip((s.args || []).join(' '), 48))}</span>
      <button class="ghost mini" data-mc="probe" data-n="${escA(s.name)}" title="拉起这条命令走一遍 MCP 握手，看它给得出哪些工具">探测</button>
      <button class="ghost mini" data-mc="deploy" data-n="${escA(s.name)}" title="勾选要下发的 CLI，写入它们的配置文件">下发</button>
      <button class="ghost mini" data-mc="del" data-n="${escA(s.name)}" title="只删除平台登记，不改任何 CLI 配置">删</button>
    </div>`).join('');
  // 配置文件里的项不一定在平台登记中；直接列出现有项，登记删掉后也能移除。
  const deployed = [];
  (tlMcReg.targets || []).forEach(t => Object.keys(t.existing || {}).forEach(n =>
    deployed.push(`<div class="hgrp" style="margin:4px 0;align-items:center">
      <b style="min-width:90px">${esc(n)}</b>
      <span class="muted small" style="flex:1;overflow:hidden;text-overflow:ellipsis" title="${escA(t.path)}">${esc(t.label)} · ${esc(t.path)}</span>
      <button class="ghost mini" data-mc="undeploy" data-n="${escA(n)}" data-tid="${escA(t.id)}" title="只从这一家 CLI 配置移除，不删除平台登记">从配置移除</button>
    </div>`)));
  html += '<div class="hint small" style="margin-top:10px">已下发到 CLI 配置（移除会先自动备份；只动指定配置，不删平台登记）：</div>'
    + (deployed.length ? deployed.join('') : '<div class="muted small">暂未读到已部署项。</div>');
  box.innerHTML = html;
  box.querySelectorAll('[data-mc]').forEach(b => b.onclick = () => tlMcOp(b.dataset.mc, b.dataset.n, b.dataset.tid));
  if (!keepMessage)
    tlMcMsg2((tlMcReg.targets || []).map(t => `${esc(t.label)}${t.supported ? '' : '（不下发）'}${t.error ? ' ⚠' : ''}`).join(' · '));
  // textarea 首次空着时把当前登记填进去（mcpServers 原样格式，所见即所得，改完点导入）
  if (ss.length && $('#tlMcJson') && !$('#tlMcJson').value.trim()) $('#tlMcFill').click();
  // 下发面板若开着，重画目标现状
  if (tlMcDeployFor) tlMcDeployPanel(tlMcDeployFor);
}

function tlMcMsg2(s) {
  const el = $('#tlMcMsg');
  if (el) el.textContent = '目标：' + s;
}

async function tlMcOp(op, name, targetId) {
  const msg = () => $('#tlMcMsg');
  if (op === 'probe') {
    msg().textContent = '探测 ' + name + ' 中…（拉起命令走握手，最多 15 秒）';
    jpost('/api/mcp/probe', { name }).then(r => {
      if (!r || r.error) { msg().textContent = '✗ ' + name + '：' + ((r && r.error) || '失败'); return; }
      const tools = r.tools || [];
      msg().textContent = '✓ ' + name + '：' + tools.length + ' 个工具（' + r.ms + 'ms）'
        + (tools.length ? ' · ' + clip(tools.join(', '), 80) : '（没列出工具——可能是 resources 型 server）')
        + (r.stderr ? ' · stderr: ' + clip(r.stderr, 60) : '');
    }).catch(e => msg().textContent = '✗ ' + ((e && e.message) || e));
    return;
  }
  if (op === 'deploy') { tlMcDeployFor = name; tlMcDeployPanel(name); return; }
  if (op === 'del') {
    if (!await ahConfirm('删除登记「' + name + '」？\n\n只删平台这份登记，不改 CLI 配置；已部署项请用「从配置移除」。',
      { title: '移除 MCP 登记', danger: true, ok: '删除' })) return;
    try {
      const r = await jpost('/api/mcp/remove', { name }, riskHdr('mcp.remove'));
      if (r && r.error) { msg().textContent = '删除失败：' + r.error; return; }
      msg().textContent = '已删除平台登记：' + name;
      tlMcLoad();
    } catch (e) { msg().textContent = '删除登记失败：' + ((e && e.message) || e); }
    return;
  }
  if (op === 'undeploy') {
    const t = ((tlMcReg && tlMcReg.targets) || []).find(x => x.id === targetId);
    if (!t || !Object.prototype.hasOwnProperty.call(t.existing || {}, name)) {
      msg().textContent = '配置现状已变化，请刷新后重试：' + name;
      tlMcLoad();
      return;
    }
    if (!await ahConfirm('从 CLI 配置移除 MCP「' + name + '」？\n\n目标：' + t.label + '\n文件：' + t.path
      + '\n\n写入前会自动备份；只移除此项，不删除平台登记。', { title: '从 CLI 配置移除 MCP', danger: true, ok: '移除' })) return;
    msg().textContent = '正在从 ' + t.label + ' 的配置移除 ' + name + '…';
    const button = [...$('#tlMcList').querySelectorAll('[data-mc="undeploy"]')]
      .find(b => b.dataset.n === name && b.dataset.tid === targetId);
    if (button) button.disabled = true;
    try {
      const r = await jpost('/api/mcp/deploy', { name, targets: [targetId], remove: true }, riskHdr('mcp.deploy'));
      if (r && r.error) { msg().textContent = '移除失败：' + r.error; return; }
      const results = (r && r.results) || [];
      const failed = results.filter(x => x.error);
      msg().textContent = failed.length
        ? '配置移除未全部完成：' + failed.map(x => x.target + '：' + clip(x.error, 60)).join('；')
        : results.some(x => x.ok) ? '已从 CLI 配置移除：' + name + '（' + t.label + '）'
          : '配置里已经没有这一项：' + name + '（' + t.label + '）';
    } catch (e) { msg().textContent = '移除失败：' + ((e && e.message) || e); }
    finally { tlMcLoad(true); }
  }
}

function tlMcDeployPanel(name) {
  const s = (tlMcReg.servers || []).find(x => x.name === name);
  const panel = $('#tlMcDeploy');
  if (!panel || !s) { panel.hidden = true; return; }
  panel.hidden = false;
  $('#tlMcDeployTitle').textContent = '下发「' + name + '」（' + s.command + ' ' + (s.args || []).join(' ') + '）到：';
  $('#tlMcDeployTargets').innerHTML = (tlMcReg.targets || []).map(t => {
    const existing = Object.keys(t.existing || {});
    return `<label class="hgrp" style="margin:3px 0;align-items:center;cursor:${t.supported ? 'pointer' : 'not-allowed'};opacity:${t.supported ? 1 : .5}">
      <input type="checkbox" class="tlMcTg" value="${escA(t.id)}" ${t.supported ? '' : 'disabled'}>
      <b style="min-width:80px">${esc(t.label)}</b>
      <span class="muted small" style="flex:1;overflow:hidden;text-overflow:ellipsis"
        title="${escA(t.path)}">${esc(t.path)}${existing.length ? ' · 现有 ' + esc(existing.join(', ')) : ' · 现无'}</span>
    </label>`;
  }).join('');
  $('#tlMcDeployMsg').textContent = '';
}

function tlMcOpWire() {
  // JSON 导入（第六十一批改，用户点单「像图二那样贴 JSON」）：textarea 里贴 mcpServers 原样/裸 Map/登记数组
  $('#tlMcFill').onclick = () => {
    const ss = (tlMcReg && tlMcReg.servers) || [];
    const cfg = { mcpServers: {} };
    ss.forEach(s => { cfg.mcpServers[s.name] = { command: s.command, args: s.args || [] }; });
    $('#tlMcJson').value = JSON.stringify(cfg, null, 2);
  };
  $('#tlMcImport').onclick = async () => {
    const msg = $('#tlMcSaveMsg');
    const json = $('#tlMcJson').value.trim();
    if (!json) { msg.textContent = '先贴一段 JSON'; return; }
    msg.textContent = '导入中…';
    const r = await jpost('/api/mcp/import', { json });
    if (r && r.error) { msg.textContent = '✗ ' + r.error; return; }
    const added = (r && r.added) || [], errors = (r && r.errors) || [];
    msg.textContent = '✓ ' + added.length + ' 条登记（' + added.join('、') + '）'
      + (errors.length ? ' · 跳过 ' + errors.length + ' 条：' + errors.join('；') : '');
    tlMcLoad();
  };
  $('#tlMcDeployGo').onclick = async () => {
    const targets = [...document.querySelectorAll('.tlMcTg:checked')].map(c => c.value);
    if (!targets.length) { $('#tlMcDeployMsg').textContent = '至少勾一家'; return; }
    const labels = targets.map(id => { const t = (tlMcReg.targets || []).find(x => x.id === id); return t ? t.label : id; });
    if (!await ahConfirm('要把「' + tlMcDeployFor + '」写入：\n  ' + labels.join('、')
      + '\n\n这些 CLI 的配置文件会被改动（写入前自动备份到 runtime\\data\\mcp\\）。',
      { title: '写入 CLI 的 MCP 配置', ok: '写入' })) return;
    $('#tlMcDeployMsg').textContent = '下发中…';
    const r = await jpost('/api/mcp/deploy', { name: tlMcDeployFor, targets }, riskHdr('mcp.deploy'));
    if (r && r.error) { $('#tlMcDeployMsg').textContent = '✗ ' + r.error; return; }
    const results = (r && r.results) || [];
    const ok = results.filter(x => x.ok).length;
    $('#tlMcDeployMsg').textContent = '完成：' + ok + '/' + results.length + ' 家成功'
      + (results.filter(x => x.error).map(x => x.target + '（' + clip(x.error, 40) + '）').join('；') || '');
    tlMcLoad();
  };
  $('#tlMcDeployCancel').onclick = () => { tlMcDeployFor = ''; $('#tlMcDeploy').hidden = true; };
}
tlMcOpWire();

/* 首屏路由放最后：见上方「启动」段的说明（TDZ）。这里是整个 app.js 的最后一句，
   之后没有任何顶层 let/const 了——新加的顶层声明请写在它上面。 */
route();   // 首屏视图自己负责拉数据（见 ENTER 表）

