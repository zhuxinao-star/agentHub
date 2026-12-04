// Fake ACP agent（老写法版）—— 自检用：模拟 trae-cli 那一类 ACP 实现的回包形状，
// 模型不放在 configOptions，而是顶层 models；设定模型走 session/set_model。
// 用来验 AcpAdapter 的两代字段回落，不调真模型、不花额度。
import readline from 'node:readline';

const MODELS = [
  { modelId: 'legacy/alpha', name: 'Alpha' },
  { modelId: 'legacy/beta', name: 'Beta' },
];
let current = 'legacy/alpha';
const send = (o) => process.stdout.write(JSON.stringify(o) + '\n');
const reply = (id, result) => send({ jsonrpc: '2.0', id, result });
const notify = (method, params) => send({ jsonrpc: '2.0', method, params });

const rl = readline.createInterface({ input: process.stdin });
rl.on('line', (line) => {
  let msg; try { msg = JSON.parse(line); } catch { return; }
  if (msg.method && msg.id !== undefined) handle(msg);
});

function handle(msg) {
  const { id, method, params } = msg;
  if (method === 'initialize') return reply(id, {
    protocolVersion: 1,
    agentCapabilities: { loadSession: true, sessionCapabilities: { list: {} } },
  });
  if (method === 'session/new') return reply(id, {
    sessionId: 'fake-legacy-1',
    // 和 trae 同形：configOptions 里 id=model 那项 0 个可选项，名单在顶层 models
    configOptions: [{ id: 'model', type: 'select', currentValue: current, options: [] }],
    models: { availableModels: MODELS, currentModelId: current },
    modes: { availableModes: [{ id: 'default', name: 'Default' }, { id: 'plan', name: 'Plan Mode' }], currentModeId: 'default' },
  });
  if (method === 'session/set_model') {
    const want = params?.modelId ?? params?.model ?? '';
    if (!MODELS.some(m => m.modelId === want)) {
      return send({ jsonrpc: '2.0', id, error: { code: -32602, message: `model '${want}' not found` } });
    }
    current = want;
    return reply(id, { models: { availableModels: MODELS, currentModelId: current } });
  }
  if (method === 'session/set_mode') return reply(id, {});
  if (method === 'session/prompt') {
    const sid = params.sessionId;
    notify('session/update', { sessionId: sid, update: {
      sessionUpdate: 'agent_message_chunk',
      content: { type: 'text', text: `（fake-legacy）本轮用的模型=${current}` } } });
    return reply(id, { stopReason: 'end_turn' });
  }
  return send({ jsonrpc: '2.0', id, error: { code: -32601, message: 'method not found: ' + method } });
}
