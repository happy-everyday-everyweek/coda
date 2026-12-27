// node --test tools/test_automation_dispatch.cjs
// 与 AutomationDispatchTest 共用 RPC 帧；直接验证 APK 携带的内核，不启动 CLI 或模型。
const assert = require('node:assert/strict');
const fs = require('node:fs');
const test = require('node:test');
const frames = require('../app/src/test/resources/automation-dispatch.json');

const source = fs.readFileSync(require.resolve('../app/src/main/assets/core/zcode.cjs'), 'utf8');
const start = source.indexOf('var __create = Object.create;');
const end = source.lastIndexOf('void main();');
assert.ok(start >= 0 && end > start, 'unexpected kernel bundle entry point');
const loadProtocol = new Function('require', 'module', 'exports', '__filename', '__dirname',
  source.slice(start, end) + `
    init_server_operations();
    init_v4_gateway();
    init_command_inbox();
    init_persistent_command_facts();
    return { CommandInbox, loadPersistentCommandFacts, zcodeSessionResumeParamsSchema,
      activateSessionForResume, ConversationV4Gateway, SessionEventType };
  `);
const { CommandInbox, loadPersistentCommandFacts, zcodeSessionResumeParamsSchema,
  activateSessionForResume, ConversationV4Gateway, SessionEventType } =
  loadProtocol(require, module, exports, __filename, __dirname);
const command = frames['v4/command'];
const { commandId, sessionId } = command;
const coldHost = { getRevision: () => null, getLogEpoch: () => null };

test('bound resume leaves persisted workspace intact, and duplicate sendText is not executed', async () => {
  const sessions = new Map([['foreground', {}]]);
  const inbox = new CommandInbox({ ...coldHost, getRevision: id => sessions.has(id) ? 0 : null });
  assert.equal((await inbox.handle(command)).ack.reasonCode, 'proto.sessionNotFound');
  const resume = zcodeSessionResumeParamsSchema.parse(frames['session/resume']);
  assert.deepEqual(resume, { sessionId });
  // 调用 session/resume 实际的冷激活逻辑，只替换磁盘、Host 和模型运行时。
  let resumed = 0;
  const context = {
    sessions,
    appRuntimePreferences: {},
    v4Interactions: { initializeAskUserQuestionAutoResolutionEnabled() {} },
    requestClient: async () => ({}),
    deps: {
      cwd: '/foreground',
      sessionStore: {
        getSession: async id => ({ id, path: '/persisted', directory: '/persisted', workspaceID: 'override-id' }),
        messages: async () => [],
      },
      createSessionEventStore: () => ({}),
      createZCodeApp: async ({ runtimeConfig }) => {
        assert.equal(runtimeConfig.workspacePath, '/persisted');
        assert.equal(runtimeConfig.workspaceIdentity, 'override-id');
        return {
          sessionId,
          runtime: { subscribeEvents() {} },
          resume: async () => { resumed++; return {}; },
        };
      },
    },
  };
  const { record } = await activateSessionForResume(context, resume);
  assert.equal(resumed, 1);
  assert.equal(record.workspace.workspaceKey, 'override-id');
  assert.deepEqual([...sessions.keys()], ['foreground', sessionId]);
  const first = await inbox.handle(command);
  assert.equal(first.kind, 'execute');
  first.settle({ status: 'accepted' });
  assert.equal((await inbox.handle(command)).ack.status, 'duplicate');
});

test('real sendText model schema rejects missing providerId', async () => {
  const invalid = structuredClone(command);
  delete invalid.payload.modelSelection.providerId;
  const inbox = new CommandInbox(coldHost);
  assert.equal((await inbox.handle(invalid)).ack.reasonCode, 'proto.invalidPayload');
});

test('replay after losing an ACK finds the durable input before attempting cold resume', async () => {
  const facts = await loadPersistentCommandFacts({
    messages: async () => [{ parts: [], info: { anchor: { sourceCommandId: commandId } } }],
  }, sessionId);
  const gateway = new ConversationV4Gateway({
    sessionExists: () => false,
    lookupTranscriptCommand: key => facts.transcript.find(ack => ack.commandId === key.commandId),
  });
  const { results } = await gateway.queryCommands(frames['v4/commands/query']);
  assert.deepEqual(results[0].key, { sessionId, commandId });
  assert.equal(results[0].result.status, 'accepted');
  assert.equal((await gateway.handleCommand(command)).status, 'duplicate');
});

async function removeQueuedInput(type, reason) {
  let pendingInputId;
  const emit = (type, payload, sequenceNumber) => gateway.ingestNormalizedEvent(sessionId, {
    type, payload, sessionId, id: `e-${sequenceNumber}`, sequenceNumber, timestamp: new Date(),
  });
  const gateway = new ConversationV4Gateway({
    sessionExists: id => id === sessionId,
    executeCommand(envelope, admission) {
      assert.equal(pendingInputId, undefined, 'replay must not execute the command again');
      pendingInputId = admission.queueItemId;
      emit(SessionEventType.TurnSteerQueued, {
        pendingInputId, inputId: envelope.commandId, input: envelope.payload.text, delivery: 'queue',
      }, 1);
    },
  });
  assert.equal((await gateway.handleCommand(command)).status, 'accepted');
  assert.equal(gateway.getQueueItem(sessionId, pendingInputId).sourceCommandId, commandId);
  const query = await gateway.queryCommands(frames['v4/commands/query']);
  assert.equal(query.results[0].result.status, 'accepted');
  emit(type, { pendingInputIds: [pendingInputId], reason }, 2);
  assert.equal(gateway.getQueueItem(sessionId, pendingInputId), null);
  assert.equal(gateway.hasResidencyBlockingCommands(sessionId), reason === 'promoted');
  return gateway;
}

test('user removal overrides accepted for both query and replay before and after restart', async () => {
  const live = await removeQueuedInput(SessionEventType.TurnSteerDiscarded, 'user_removed');
  const facts = await loadPersistentCommandFacts({
    messages: async () => [],
    listSessionInputs: async ({ status }) => status === 'cancelled'
      ? [{ status, statusReason: 'user_removed', delivery: 'queue', payload: { intent: { sourceCommandId: commandId } } }]
      : [],
  }, sessionId);
  const restarted = new ConversationV4Gateway({
    sessionExists: () => false,
    lookupDiscardedCommand: key => facts.discarded.find(ack => ack.commandId === key.commandId),
  });
  for (const gateway of [live, restarted]) {
    const { results } = await gateway.queryCommands(frames['v4/commands/query']);
    const ack = await gateway.handleCommand(command);
    assert.equal(ack.status, 'failed');
    assert.equal(ack.reasonCode, 'fault.command.inputCancelled');
    assert.deepEqual(results[0].result, ack);
    assert.deepEqual(ack, facts.discarded[0]);
  }
});

test('draining, promotion and lifecycle discards are not user cancellation', async () => {
  for (const [type, reason] of [
    [SessionEventType.TurnSteerDrained, undefined],
    [SessionEventType.TurnSteerDiscarded, 'promoted'],
    [SessionEventType.TurnSteerDiscarded, 'turn_cancelled'],
    [SessionEventType.TurnSteerDiscarded, 'turn_failed'],
    [SessionEventType.TurnSteerDiscarded, 'session_resumed'],
  ]) {
    const gateway = await removeQueuedInput(type, reason);
    assert.equal((await gateway.handleCommand(command)).status, 'duplicate');
  }
});
