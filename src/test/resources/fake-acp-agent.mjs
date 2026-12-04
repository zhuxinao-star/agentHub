// Fake ACP agent — 契约自检用（开发计划 M1.3）：脚本化流事件，验证 AcpAdapter 全链路。
// 协议：stdio 换行分隔 JSON-RPC 2.0（ACP v1）。
import readline from 'node:readline';
import path from 'node:path';

const send = (o) => process.stdout.write(JSON.stringify(o) + '\n');
const reply = (id, result) => send({ jsonrpc: '2.0', id, result });
const notify = (method, params) => send({ jsonrpc: '2.0', method, params });
const sleep = (ms) => new Promise(r => setTimeout(r, ms));

let reqSeq = 1;
const pending = new Map();

const rl = readline.createInterface({ input: process.stdin });
rl.on('line', (line) => {
  let msg; try { msg = JSON.parse(line); } catch { return; }
  if (msg.id !== undefined && (msg.result !== undefined || msg.error !== undefined)) {   // 客户端对我们请求的响应
    const f = pending.get(msg.id); if (f) { pending.delete(msg.id); f(msg); }
    return;
  }
  if (msg.method && msg.id !== undefined) handleRequest(msg);
});

/** 反向请求客户端（审批 / 文件桥），返回原始响应消息（含 result 或 error）。 */
function askClient(method, params, timeoutMs = 8000) {
  const rid = reqSeq++;
  return new Promise((res) => {
    const timer = setTimeout(() => { pending.delete(rid); res(null); }, timeoutMs);
    pending.set(rid, (m) => { clearTimeout(timer); res(m); });
    send({ jsonrpc: '2.0', id: rid, method, params });
  });
}

/** 要一次权限，等平台答复。审批要等人点，所以等得比普通回包久得多（120 秒）。
 *  返回 selected:<optionId> / cancelled / timeout / no-answer。 */
function askPerm(sid, filePath, n) {
  const rid = reqSeq++;
  return new Promise((res) => {
    const timer = setTimeout(() => { pending.delete(rid); res('timeout'); }, 120000);
    pending.set(rid, (m) => {
      clearTimeout(timer);
      const oc = m?.result?.outcome;
      res(oc?.outcome === 'selected' ? 'selected:' + oc.optionId : (oc?.outcome || 'no-answer'));
    });
    send({ jsonrpc: '2.0', id: rid, method: 'session/request_permission', params: {
      sessionId: sid,
      toolCall: {
        toolCallId: 'tc-probe-' + n,
        title: 'probe ' + filePath,
        rawInput: { file_path: filePath },
        _meta: { 'probe.ai/toolName': 'Edit' },
      },
      options: [
        { optionId: 'allow_always', name: 'Always Allow', kind: 'allow_always' },
        { optionId: 'allow', name: 'Allow', kind: 'allow_once' },
        { optionId: 'reject', name: 'Reject', kind: 'reject_once' },
      ],
    }});
  });
}

async function handleRequest(msg) {
  const { id, method, params } = msg;
  if (method === 'initialize') return reply(id, {
    protocolVersion: 1,
    agentCapabilities: { prompt: { image: false, audio: false }, loadSession: false },
  });
  if (method === 'session/new') return reply(id, { sessionId: 'fake-session-1' });
  if (method === 'session/prompt') {
    const sid = params.sessionId;
    const promptText = (params.prompt || []).map(p => p.text || '').join(' ');
    const upd = (update) => notify('session/update', { sessionId: sid, update });
    // 「早退」自检：立刻退出进程，用来验证 Hub 会马上把挂着的请求判失败（而不是等 8 分钟超时）。
    if (/早退|exit[- ]?now/i.test(promptText)) {
      process.stderr.write('fake-acp 按指令立即退出（自检）\n');
      process.exit(7);
    }
    upd({ sessionUpdate: 'plan', entries: [{ content: '自检：流事件 → 审批 → 文件桥', status: 'pending' }] });
    upd({ sessionUpdate: 'agent_thought_chunk', content: { type: 'text', text: '（fake）先想一想…' } });

    // 超时口径自检。老口径是一堵写死的 480 秒整轮墙（出帧再勤到点也掐），现在改成
    // 「连续不出声才算卡死 + 可选的运行上限」，所以必须能造出三种场景：
    //   长流式 N 秒 每 M 秒一帧 → 一直出声，跑过多久都不该被掐（也用来撞 max-runtime 上限）
    //   静默 N 秒            → 先正常出三帧然后彻底不吭声、也不退出，该被判「agent 卡住」
    let lm = /长流式\s*(\d+)\s*秒[^\d]*(\d+(?:\.\d+)?)\s*秒/.exec(promptText);
    if (lm || /LONG_STREAM/i.test(promptText)) {
      const totalSec = lm ? Number(lm[1]) : 30;
      const everySec = lm ? Number(lm[2]) : 5;
      const t1 = Date.now();
      let n = 0;
      while (Date.now() - t1 < totalSec * 1000) {
        await sleep(everySec * 1000);
        n++;
        upd({ sessionUpdate: 'agent_message_chunk',
          content: { type: 'text', text: `第 ${n} 帧（累计 ${Math.round((Date.now() - t1) / 1000)} 秒）\n` } });
      }
      upd({ sessionUpdate: 'agent_message_chunk',
        content: { type: 'text', text: `（长流式跑完：${n} 帧 / ${Math.round((Date.now() - t1) / 1000)} 秒）` } });
      return reply(id, { stopReason: 'end_turn' });
    }
    lm = /静默\s*(\d+)\s*秒/.exec(promptText);
    if (lm || /SILENCE_HANG/i.test(promptText)) {
      const holdSec = lm ? Number(lm[1]) : 600;
      for (let i = 1; i <= 3; i++) {
        upd({ sessionUpdate: 'agent_message_chunk', content: { type: 'text', text: `出声第 ${i} 帧\n` } });
        await sleep(200);
      }
      process.stderr.write(`fake-acp 按指令开始静默 ${holdSec} 秒（不回包、不退出，自检用）\n`);
      await sleep(holdSec * 1000);
      return reply(id, { stopReason: 'end_turn' });
    }
    await sleep(200);
    for (const chunk of ['你好，', '我是 Fake ACP Agent，', '流式事件通道正常。']) {
      upd({ sessionUpdate: 'agent_message_chunk', content: { type: 'text', text: chunk } });
      await sleep(250);
    }

    // 客户端文件桥自检：指令里带「读文件」就读 config/agents.yaml，带「写文件」就尝试写 runtime 下的档案文件。
    if (/读文件|read[- ]?file/i.test(promptText)) {
      const r = await askClient('fs/read_text_file', { path: 'config/agents.yaml', line: 1, limit: 20 });
      const okLine = r?.result?.content ? r.result.content.split('\n')[0] : null;
      upd({ sessionUpdate: 'agent_message_chunk',
        content: { type: 'text', text: okLine
          ? `\n（读文件成功，第一行：${okLine}）`
          : `\n（读文件被拒：${r?.error?.message || '无响应'}）` } });
    }
    if (/写文件|write[- ]?file/i.test(promptText)) {
      const r = await askClient('fs/write_text_file',
        { path: 'runtime/data/probe-from-agent.txt', content: 'fake-acp 写入的探针文件\n' });
      upd({ sessionUpdate: 'agent_message_chunk',
        content: { type: 'text', text: r?.error
          ? `（写文件被拦：${r.error.message}）`
          : '（写文件已放行并落盘）' } });
    }
    // 「审批路径探针」自检：连着要三次权限，路径分别在两个真实目录和一个不存在的目录里。
    // 用来验「记住一条授权」之后范围到底盖不盖得住：换一个目录应当自动放行，
    // 不存在的路径应当照旧弹给人看。选项形状照 CodeBuddy 的真样子
    // （optionId 与名字随各家变，kind 才是协议里定死的判别字段）。
    if (/审批路径探针/i.test(promptText)) {
      const base = process.cwd();
      const probePaths = [
        path.join(base, 'dirA', 'a.txt'),
        path.join(base, 'dirB', 'b.txt'),
        path.join(base, 'no-such-dir', 'nope.txt'),
      ];
      for (let i = 0; i < probePaths.length; i++) {
        const p = probePaths[i];
        const r = await askPerm(sid, p, i);
        upd({ sessionUpdate: 'agent_message_chunk', content: { type: 'text',
          text: `探针${i + 1} ${p} → ${r}` } });
      }
      return reply(id, { stopReason: 'end_turn' });
    }
    // 「写代码」自检：往工作目录里新建一个源文件，用来验证 git 交付物能收到未跟踪的新文件。
    if (/写代码|改代码|write[- ]?code/i.test(promptText)) {
      const body = 'package demo;\n\n/** 由 fake-acp 生成的演示文件。 */\npublic class HelloWritten {\n'
        + '    public static String greet() { return "written by fake-acp"; }\n}\n';
      const r = await askClient('fs/write_text_file', { path: 'demo/HelloWritten.java', content: body });
      upd({ sessionUpdate: 'agent_message_chunk',
        content: { type: 'text', text: r?.error
          ? `（写代码被拦：${r.error.message}）`
          : '（写代码已放行：新建 demo/HelloWritten.java）' } });
    }

    upd({ sessionUpdate: 'tool_call', title: 'fake: 演示敏感操作（触发审批中心）', status: 'pending',
          toolCallId: 'tc-1', kind: 'execute' });
    // 主动向客户端请求权限——验证审批流转
    const rid = reqSeq++;
    const perm = await new Promise((res) => {
      pending.set(rid, res);
      send({ jsonrpc: '2.0', id: rid, method: 'session/request_permission', params: {
        sessionId: sid,
        toolCall: { toolCallId: 'tc-1', title: 'fake: 演示敏感操作（触发审批中心）' },
        options: [
          { optionId: 'allow_once', name: '本次允许', kind: 'allow_once' },
          { optionId: 'reject_once', name: '拒绝', kind: 'reject_once' },
        ],
      }});
    });
    // 只认 ACP 规范的平铺判别式：{outcome:'selected',optionId} / {outcome:'cancelled'}。
    // 这里原先跟着实现的错形状写（outcome.selected.optionId），平台发错了自检也照样绿——
    // 真实 agent（CodeBuddy，实测 t-1cc7e6f6）会把它判成没授权，用户点了允许却回「已取消」。
    const oc = perm.result?.outcome;
    const chosen = oc?.outcome === 'selected' ? oc.optionId : null;
    if (oc && oc.outcome !== 'selected' && oc.outcome !== 'cancelled') {
      upd({ sessionUpdate: 'tool_call_update', toolCallId: 'tc-1', status: 'failed' });
      upd({ sessionUpdate: 'agent_message_chunk', content: { type: 'text',
        text: `（自检失败：客户端的审批应答不是 ACP 判别式形状，收到 ${JSON.stringify(oc)}）` } });
      return reply(id, { stopReason: 'refusal' });
    }
    // 没拿到授权时回 cancelled（真实 agent 就是这么结束这一轮的）——但只在指令点名要测这条路时做，
    // 否则串联/赛马那几项自检会连带变成「审查段被中止」，把无关的自检也带坏。
    if (!chosen && /审批超时|APPROVAL_ABORT/i.test(promptText)) {
      upd({ sessionUpdate: 'tool_call_update', toolCallId: 'tc-1', status: 'failed' });
      return reply(id, { stopReason: 'cancelled' });
    }
    const picked = chosen ?? 'reject_once';
    upd({ sessionUpdate: 'tool_call_update', toolCallId: 'tc-1', status: picked === 'allow_once' ? 'completed' : 'failed' });
    upd({ sessionUpdate: 'agent_message_chunk', content: { type: 'text', text: `（审批结果：${picked}）` } });
    await sleep(150);
    return reply(id, { stopReason: 'end_turn' });
  }
  return send({ jsonrpc: '2.0', id, error: { code: -32601, message: 'method not found: ' + method } });
}
