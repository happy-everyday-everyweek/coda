/**
 * S2-0103 / S2-CON-001：三套历史 PA 写法必须归一到同一 canonical 契约。
 *
 * 第一阶段同时存在：
 *   1. pa/schema.mjs（canonical 基准）
 *   2. core/domain.mjs（旧核心投影：profileId / sourceNodeId / text / createdAt）
 *   3. sync/cursors.mjs（旧同步日志：author / lamport）
 * 这里验证：三种输入映射后字段、排序、合并结果完全一致，且旧字段不再各自定义规则。
 */
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { DatabaseSync } from "node:sqlite";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

import { createPaMessage as createCanonicalMessage } from "../../pa/schema.mjs";
import { METHODS, rpcRequest } from "../../contracts/rpc.mjs";
import { createMockCore } from "../../core/index.mjs";
import { cleanupDir, fixedClock, makeTempDir } from "../../fixtures/core/helpers.mjs";
import { mergePaMessages } from "../../pa/merge.mjs";
import { createPaMessage as createCoreMessage } from "../../core/domain.mjs";
import { paOrderKey, sortPaMessages } from "../../sync/cursors.mjs";
import { createLegacyWarner, detectLegacyShape, toCanonicalPaMessage } from "../../contracts/pa-compat.mjs";
import { validatePaMessage as validateCanonicalMessage } from "../../contracts/pa.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const golden = JSON.parse(readFileSync(join(here, "..", "..", "fixtures", "pa-golden", "golden.json"), "utf8"));
const PROFILE_ID = golden.profileId;

/** 用 canonical 工厂造一条，作为「同一逻辑消息」的参照。 */
function canonical(overrides = {}) {
  return createCanonicalMessage({
    paId: PROFILE_ID,
    sourceNode: "dev_a",
    role: "user",
    content: "hello",
    seq: 1,
    hlc: "001700000000000:000000:dev_a",
    ...overrides,
  });
}

test("S2-0103: core/domain 旧投影映射到 canonical，字段与基准一致", () => {
  const message = createCoreMessage({
    id: "pm_00000000000000000000000000000001",
    profileId: PROFILE_ID,
    sourceNodeId: "dev_a",
    text: "hello",
    seq: 1,
    createdAt: "2023-11-14T22:13:20.000Z",
  });
  const expected = canonical({ id: "pm_00000000000000000000000000000001", ts: "2023-11-14T22:13:20.000Z" });
  assert.deepEqual(message, expected);
  // 核心不再把旧字段当权威：输出里没有 profileId/text/createdAt。
  assert.equal("profileId" in message, false);
  assert.equal("text" in message, false);
  assert.equal("createdAt" in message, false);
});

test("S2-0103: sync 旧日志（author/lamport）映射到 canonical", () => {
  const legacy = { id: "pm_00000000000000000000000000000002", author: "dev_b", text: "yo", lamport: 1_700_000_000_000 };
  assert.equal(detectLegacyShape(legacy), "sync");
  const { message, legacy: shape } = toCanonicalPaMessage(legacy);
  assert.equal(shape, "sync");
  assert.equal(message.sourceNode, "dev_b");
  assert.equal(message.content, "yo");
  assert.equal(message.hlc, "001700000000000:000000:dev_b");
  assert.equal(message.paId, undefined);
});

test("S2-0103: 三种形状的排序与合并结果一致", () => {
  const canonicalSet = [
    canonical({ id: "pm_a1", sourceNode: "dev_a", hlc: "001700000001000:000000:dev_a", seq: 1, content: "a1" }),
    canonical({ id: "pm_b1", sourceNode: "dev_b", hlc: "001700000002000:000000:dev_b", seq: 1, role: "assistant", content: "b1", replyTo: "pm_a1" }),
  ];
  const coreSet = [
    createCoreMessage({
      id: "pm_a1",
      profileId: PROFILE_ID,
      sourceNodeId: "dev_a",
      text: "a1",
      seq: 1,
      createdAt: "2023-11-14T22:13:21.000Z",
    }),
    createCoreMessage({
      id: "pm_b1",
      profileId: PROFILE_ID,
      sourceNodeId: "dev_b",
      text: "b1",
      seq: 1,
      role: "assistant",
      replyTo: "pm_a1",
      createdAt: "2023-11-14T22:13:22.000Z",
    }),
  ];
  const syncSet = [
    { id: "pm_a1", author: "dev_a", text: "a1", lamport: 1_700_000_001_000, seq: 1 },
    { id: "pm_b1", author: "dev_b", text: "b1", lamport: 1_700_000_002_000, seq: 1, replyTo: "pm_a1", role: "assistant" },
  ];

  const orderOf = (set) => sortPaMessages(set.map((m) => toCanonicalPaMessage(m, { defaultRole: "user" }).message)).map((m) => m.id);
  assert.deepEqual(orderOf(coreSet), orderOf(canonicalSet));
  assert.deepEqual(orderOf(syncSet), orderOf(canonicalSet));

  // 字符串序键也必须一致（旧调用点仍可能用 paOrderKey）。
  assert.deepEqual(
    sortPaMessages(canonicalSet).map(paOrderKey),
    sortPaMessages(syncSet).map((m) => paOrderKey(toCanonicalPaMessage(m).message)),
  );

  const merged = mergePaMessages({ local: [], incoming: coreSet });
  assert.deepEqual(merged.view.map((m) => m.id), ["pm_a1", "pm_b1"]);
  assert.equal(merged.view[1].replyToResolved, true);
});

test("S2-0103: core 的 pa.send 写入 canonical 形状（无 profileId/text/createdAt）", async (t) => {
  const dir = makeTempDir("coda-pa-canonical-");
  const core = createMockCore({ dataDir: dir, clock: fixedClock(), lock: false });
  t.after(async () => {
    await core.close();
    cleanupDir(dir);
  });
  const sent = await core.handleRpc(
    rpcRequest(METHODS.command, {
      kind: "pa.send",
      payload: { paId: PROFILE_ID, sourceNodeId: "dev_a", text: "你好" },
    }),
  );
  assert.equal(sent.error, undefined, JSON.stringify(sent.error));
  // 核心没有暴露 objects 读取接口；PA 消息落在 journal 的 objects 表里，这里直接读。
  const db = new DatabaseSync(join(dir, "core.sqlite"), { readOnly: true });
  t.after(() => db.close());
  const rows = db.prepare("SELECT json FROM objects WHERE kind = ?").all("pa_message");
  assert.equal(rows.length, 1);
  const message = JSON.parse(rows[0].json);
  assert.equal(message.paId, PROFILE_ID);
  assert.equal(message.content, "你好");
  assert.equal(message.sourceNode, "dev_a");
  assert.equal("profileId" in message, false);
  assert.equal("text" in message, false);
  assert.equal("createdAt" in message, false);
  assert.deepEqual(validateCanonicalMessage(message), []);
});

test("S2-0103: 旧格式告警只提示一次且不误报 canonical", () => {
  const seen = [];
  const warn = createLegacyWarner((msg) => seen.push(msg));
  assert.equal(warn("canonical"), false);
  assert.equal(warn("core"), true);
  assert.equal(warn("core"), false);
  assert.equal(warn("sync"), true);
  assert.equal(seen.length, 2);
  assert.match(seen[0], /旧 PA 消息格式 "core"/);
});

function requireCompat() {
  // 动态取得，避免上面的静态导入与打包顺序耦合。
  return { createLegacyWarner: createLegacyWarnerRef };
}

import { createLegacyWarner as createLegacyWarnerRef } from "../../contracts/pa-compat.mjs";