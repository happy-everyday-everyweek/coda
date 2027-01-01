// node --test app/src/test/node/session-model.test.cjs tools/test_automation_dispatch.cjs
// MainSessionTest 检查 Android 发出的实际帧；这里验证随包内核对省略与显式选择的执行、落盘语义。
// test_automation_dispatch.cjs 另行校验 zcode.cjs 与 Android SEA 内嵌主脚本逐字节一致。
const assert = require('node:assert/strict');
const fs = require('node:fs');
const test = require('node:test');

const source = fs.readFileSync(require.resolve('../../main/assets/core/zcode.cjs'), 'utf8');
const start = source.indexOf('var __create = Object.create;');
const end = source.lastIndexOf('void main();');
assert.ok(start >= 0 && end > start, 'unexpected kernel bundle entry point');
const load = new Function('require', 'module', 'exports', '__filename', '__dirname',
  source.slice(start, end) + `
    init_server_operations();
    init_turn();
    return { sendPrompt, executeTurnCommand };
  `);
const { sendPrompt, executeTurnCommand } = load(require, module, exports, __filename, __dirname);

test('session/send uses the target model for this and later turns unless explicitly overridden', async () => {
  const a = { providerId: 'provider-A', modelId: 'model-A', options: { reasoningLevel: 'high' } };
  const b = { providerId: 'provider-B', modelId: 'model-B', options: { reasoningLevel: 'low' } };
  let current = structuredClone(b);
  const executions = [];
  const writes = [];
  // 走真实的 sendPrompt → executeTurnCommand → applySubmissionExecutionState，在模型创建和
  // 持久化之后、进入无关的任务与网络逻辑之前停止。其余异常不能算作成功。
  const observed = new Error('model selection observed');
  const runtime = {
    sessionId: 'B', turnNumber: 1, config: {},
    getSessionModelSelection: () => current,
    setSessionModelSelection(selection) { current = selection; },
    sessionStore: { saveSessionEntry({ sessionID, data }) { writes.push([sessionID, structuredClone(data)]); } },
    modelFactory({ selection }) {
      executions.push(structuredClone(selection));
      return { ...selection, optionSpecs: { reasoningLevel: { values: [] } } };
    },
    agentTelemetry: { turn: () => ({ run: work => work(), finishFailed() {} }) },
    ensureContextInitialized() {}, runSessionStartHooks() { return { additionalContexts: [] }; },
    injectHookAdditionalContextIntoMessageHistory() {}, beginActiveTurn() {}, ensureSessionPersisted() {},
    emitModelSelected() {}, readSessionTargetForContext() { throw observed; },
    releaseTurnStart() {}, finishActiveTurn() {},
  };
  let completion;
  const app = {
    sessionId: 'B', runtime,
    sendInput({ text }, options) {
      completion = executeTurnCommand.call(runtime, text, undefined, options, {
        turnId: options.inputId, traceContext: { traceId: 'trace' },
      });
      return { kind: 'started_turn', completion };
    },
  };
  const target = { app, stateRevision: 0, workspace: { workspacePath: '/B' } };
  const context = { sessions: new Map([['B', target]]), notify() {} };
  async function send(params = {}) {
    const inputId = `input-${runtime.turnNumber++}`;
    completion = undefined;
    const ack = await sendPrompt(context, { sessionId: 'B', content: 'background', inputId, ...params });
    assert.equal(ack.accepted, true);
    await assert.rejects(completion, error => error === observed);
  }

  await send();
  await send();
  assert.deepEqual(executions, [b, b]);
  assert.deepEqual(current, b);
  assert.deepEqual(writes, []);

  await send({ modelSelection: structuredClone(a) });
  assert.deepEqual(current, a);
  await send();
  assert.deepEqual(executions, [b, b, a, a]);
  assert.deepEqual(writes, [['B', a]]);
});
