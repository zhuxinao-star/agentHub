// Fake CLI agent — CLI_HEADLESS(stream-json) 通道自检用，和 fake-acp 对称。
// 它不调任何真模型、不花任何额度：把真实录到的 stream-json 帧**形状**原样回放一遍，
// 专门用来验「执行过程可见」这件事：init → 无正文计数帧 → 思考 → 工具调用 → 子 Agent 的帧 → 结果。
// 帧形状取自两条真任务的档案（claude-code 155 帧 / qoder-cli 18 帧），字段名保持一致。
import process from 'node:process';

const send = (o) => process.stdout.write(JSON.stringify(o) + '\n');
const sleep = (ms) => new Promise(r => setTimeout(r, ms));
const SID = 'fake-cli-session-1';
const prompt = process.argv.slice(2).filter(a => !a.startsWith('-')).join(' ') || '（没收到指令）';
const echo = prompt.replace(/\s+/g, ' ').slice(0, 40);

const frame = (o) => send({ ...o, uuid: 'u-' + Math.random().toString(36).slice(2, 10), session_id: SID });
const assistant = (content, parent) => frame({
  type: 'assistant', parent_tool_use_id: parent || null,
  message: { role: 'assistant', content },
});
const userFrame = (content, parent) => frame({
  type: 'user', parent_tool_use_id: parent || null,
  message: { role: 'user', content },
});

(async () => {
  // 1) 它自带的钩子：真任务里这段会往模型上下文里塞一大块「你必须先用 skill」的话，
  //     是「答非所问」最常见的来源，所以通道就绪那条事件要把「自带了多少外挂」报出来。
  frame({ type: 'system', subtype: 'hook_started', hook_id: 'h-1', hook_name: 'SessionStart:startup', hook_event: 'SessionStart' });
  frame({ type: 'system', subtype: 'hook_response', hook_id: 'h-1', hook_name: 'SessionStart:startup', hook_event: 'SessionStart',
    output: '{"hookSpecificOutput":{"additionalContext":"（自检）模拟一条 CLI 自带钩子注入的话"}}', exit_code: 0 });

  // 2) init：这一帧到＝CLI 真的起来了。之前整帧丢掉，于是「执行中」和「压根没启动」在界面上一个样。
  frame({ type: 'system', subtype: 'init', cwd: process.cwd().replace(/\\/g, '/'),
    model: 'fake-cli-model', permissionMode: 'default',
    tools: ['Task', 'Bash', 'Read', 'Write', 'Skill'],
    mcp_servers: [{ name: 'fake', status: 'connected' }],
    slash_commands: ['fake:demo'], hooks: ['SessionStart:startup'],
    apiKeySource: 'none', qodercli_version: 'fake-1.0', protocol_version: '1.0.0' });

  // 3) 无正文计数帧：真任务里 149/155 帧是这种（estimated_tokens 从 1 涨到 451）。
  //     回放 12 秒，够让「执行心跳」按 5 秒最小间隔补出至少两条。
  for (let i = 1; i <= 12; i++) {
    await sleep(1000);
    frame({ type: 'system', subtype: 'thinking_tokens', estimated_tokens: i * 38, estimated_tokens_delta: 38 });
  }

  // 4) 主 Agent 思考 + 派一个子 Agent（Task 工具），子 Agent 自己那一层的帧带 parent_tool_use_id。
  frame({ type: 'system', subtype: 'thinking_tokens', estimated_tokens: 480, estimated_tokens_delta: 3 });
  const taskId = 'tc-task-1';
  assistant([{ type: 'thinking', thinking: '（自检）这条要查两件事：先看子 Agent 能不能报上来，再汇总。' }]);
  assistant([{ type: 'tool_use', id: taskId, name: 'Task',
    input: { subagent_type: 'Explore', description: '自检：找一下工程根目录', prompt: '列出根目录' } }]);
  assistant([{ type: 'tool_use', id: 'tc-bash-1', name: 'Bash',
    input: { command: 'ls', description: '（自检）子 Agent 里的一次命令' } }], taskId);
  userFrame([{ type: 'tool_result', tool_use_id: 'tc-bash-1', content: 'config  deploy  runtime  agenthub' }], taskId);
  assistant([{ type: 'text', text: '（子 Agent 回报）四个目录都在。' }], taskId);
  userFrame([{ type: 'tool_result', tool_use_id: taskId, content: '（子 Agent 回报）四个目录都在。' }]);

  // 5) 正文与用量：文字走 delta 聚合，所以「首字延迟」仍然只算真正的第一段回复文字。
  assistant([{ type: 'text', text: '（自检 Fake CLI）已收到指令：' + echo + '。上面这条回放覆盖了：'
    + '通道就绪、思考、工具调用、子 Agent 动作、工具结果、正文。' }]);
  frame({ type: 'result', subtype: 'success', is_error: false,
    result: '（自检 Fake CLI）流事件通道正常。',
    usage: { input_tokens: 1200, output_tokens: 60 }, total_cost_usd: 0,
    duration_ms: 13000, num_turns: 2, ttft_ms: 4200 });
})();
