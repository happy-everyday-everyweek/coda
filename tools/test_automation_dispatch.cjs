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
    init_command_inbox();
    init_persistent_command_facts();
    return { CommandInbox, loadPersistentCommandFacts, zcodeSessionResumeParamsSchema };
  `);
const { CommandInbox, loadPersistentCommandFacts, zcodeSessionResumeParamsSchema } =
  loadProtocol(require, module, exports, __filename, __dirname);
const command = frames['v4/command'];
const { commandId, sessionId } = command;
const coldHost = { getRevision: () => null, getLogEpoch: () => null };

test('bound resume leaves persisted workspace intact, and duplicate sendText is not executed', async () => {
  const sessions = new Set(['foreground']);
  const inbox = new CommandInbox({ ...coldHost, getRevision: id => sessions.has(id) ? 0 : null });
  assert.equal((await inbox.handle(command)).ack.reasonCode, 'proto.sessionNotFound');
  const resume = zcodeSessionResumeParamsSchema.parse(frames['session/resume']);
  assert.deepEqual(resume, { sessionId });
  sessions.add(resume.sessionId);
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
  const inbox = new CommandInbox({ ...coldHost,
    lookupTranscriptCommand: key => facts.transcript.find(ack => ack.commandId === key.commandId),
  });
  assert.equal((await inbox.handle(command)).ack.status, 'duplicate');
});

test('a cancelled queue item remains a terminal failure when replayed', async () => {
  const facts = await loadPersistentCommandFacts({
    messages: async () => [],
    listSessionInputs: async ({ status }) => status === 'cancelled'
      ? [{ status, delivery: 'queue', payload: { intent: { sourceCommandId: commandId } } }]
      : [],
  }, sessionId);
  const inbox = new CommandInbox({ ...coldHost,
    lookupDiscardedCommand: key => facts.discarded.find(ack => ack.commandId === key.commandId),
  });
  const { ack } = await inbox.handle(command);
  assert.equal(ack.status, 'failed');
  assert.equal(ack.reasonCode, 'fault.command.inputCancelled');
});
