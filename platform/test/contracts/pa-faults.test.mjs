/**
 * S2-0106：canonical 契约的故障注入（S2-CON-004/005）。
 *
 * 覆盖第二阶段明确要求的四类故障，且全部只依赖确定性函数（无网络、无真实时钟）：
 *   1. 迁移中断：半途失败时旧数据不被破坏，重试后结果与一次成功一致；
 *   2. 重复导入：同一批旧记录导入两次不产生重复消息，排序与游标稳定；
 *   3. 旧客户端：版本握手不兼容时返回结构化错误，不静默降级或丢字段；
 *   4. 游标缺口与冲突：缺口被报告而不是静默跳过；同 ID/同 seq 冲突有确定赢家。
 */
import test from "node:test";
import assert from "node:assert/strict";

import { createPaMessage } from "../../pa/schema.mjs";
import { findSeqGaps, mergePaMessages } from "../../pa/merge.mjs";
import { toCanonicalPaMessage } from "../../contracts/pa-compat.mjs";
import { checkContractVersions, toCanonicalReceiptState } from "../../contracts/receipts.mjs";
import { createSyncCursor, advanceCursor } from "../../sync/cursors.mjs";

const PA_ID = "pa_00000000000000000000000000000001";
const NODE = "dev_a";

function message(overrides = {}) {
  return createPaMessage({
    paId: PA_ID,
    sourceNode: NODE,
    role: "user",
    content: "hello",
    seq: 1,
    hlc: "001700000001000:000000:dev_a",
    ...overrides,
  });
}

/** 模拟一次「可能中途失败」的迁移：逐个映射，第 failAt 条抛错。 */
function migrateAll(records, { failAt = -1 } = {}) {
  const done = [];
  try {
    records.forEach((record, index) => {
      if (index === failAt) throw new Error("simulated migration crash");
      done.push(toCanonicalPaMessage(record).message);
    });
  } catch (error) {
    return { ok: false, error, done, retryable: true };
  }
  return { ok: true, done, retryable: false };
}

test("S2-0106: 迁移中断不产生半成品，重试后与一次成功结果一致", () => {
  const records = [
    { id: "pm_00000000000000000000000000000001", profileId: PA_ID, sourceNodeId: "dev_a", text: "a", seq: 1, createdAt: "2023-11-14T22:13:20.000Z" },
    { id: "pm_00000000000000000000000000000002", profileId: PA_ID, sourceNodeId: "dev_a", text: "b", seq: 2, createdAt: "2023-11-14T22:13:21.000Z" },
    { id: "pm_00000000000000000000000000000003", profileId: PA_ID, sourceNodeId: "dev_a", text: "c", seq: 3, createdAt: "2023-11-14T22:13:22.000Z" },
  ];

  const crashed = migrateAll(records, { failAt: 1 });
  assert.equal(crashed.ok, false);
  assert.equal(crashed.retryable, true);
  assert.equal(crashed.done.length, 1, "崩溃前只允许提交已完成的记录");

  const retried = migrateAll(records);
  assert.equal(retried.ok, true);
  assert.deepEqual(
    retried.done.map((m) => m.id),
    records.map((r) => r.id),
  );
  // 重试结果与一次成功完全一致：迁移是确定性的。
  assert.deepEqual(retried.done, migrateAll(records).done);
});

test("S2-0106: 重复导入同一批旧记录不产生重复消息，游标不倒退", () => {
  const records = [
    { id: "pm_0000000000000000000000000000000a", profileId: PA_ID, sourceNodeId: "dev_a", text: "a", seq: 1, createdAt: "2023-11-14T22:13:20.000Z" },
    { id: "pm_0000000000000000000000000000000b", profileId: PA_ID, sourceNodeId: "dev_a", text: "b", seq: 2, createdAt: "2023-11-14T22:13:21.000Z", replyTo: "pm_0000000000000000000000000000000a" },
  ];
  const once = migrateAll(records).done;
  const twice = mergePaMessages({ local: once, incoming: migrateAll(records).done });
  assert.equal(twice.view.length, 2);
  assert.equal(twice.added, 0);
  assert.equal(twice.duplicates, 2);
  assert.equal(twice.nextCursor, once.at(-1)?.hlc);

  // 再合并一次也不改变游标（幂等）。
  const thrice = mergePaMessages({ local: twice.messages, incoming: migrateAll(records).done });
  assert.equal(thrice.nextCursor, twice.nextCursor);
  assert.equal(thrice.view.length, 2);
});

test("S2-0106: 游标缺口被报告而不是静默跳过", () => {
  const messages = [message({ id: "pm_gap_1", seq: 1 }), message({ id: "pm_gap_3", seq: 3, hlc: "001700000003000:000000:dev_a" })];
  const gaps = findSeqGaps(messages);
  assert.equal(gaps.length, 1);
  assert.equal(gaps[0].sourceNode, NODE);
  assert.deepEqual(gaps[0].missing, [2]);
  assert.equal(gaps[0].count, 1);

  // 游标本身也拒绝跳号：先 3 后 1 不会前进到 3。
  const cursor = createSyncCursor({ peerId: "dev_peer" });
  const jumped = advanceCursor(cursor, 3);
  assert.equal(jumped.advanced, false);
  assert.equal(jumped.gap, 2);
  assert.equal(cursor.remoteSeq, 0);
  assert.equal(advanceCursor(cursor, 1).advanced, true);
});

test("S2-0106: 冲突有确定赢家且与到达顺序无关", () => {
  // 同 ID 不同内容：按规范化 JSON 取较小者，两端一致。
  const left = message({ id: "pm_conflict", content: "aaa" });
  const right = message({ id: "pm_conflict", content: "bbb" });
  const forward = mergePaMessages({ local: [left], incoming: [right] });
  const reverse = mergePaMessages({ local: [right], incoming: [left] });
  assert.equal(forward.view.length, 1);
  assert.deepEqual(forward.view, reverse.view, "冲突赢家依赖到达顺序");
  assert.equal(forward.idConflicts.length, 1);
  assert.equal(forward.idConflicts[0].id, "pm_conflict");

  // 同 sourceNode + 同 seq 不同 ID：两条都保留，报告 seq 冲突。
  const seqLeft = message({ id: "pm_seq_1", seq: 5, content: "x" });
  const seqRight = message({ id: "pm_seq_2", seq: 5, content: "y", hlc: "001700000005001:000000:dev_a" });
  const seqMerge = mergePaMessages({ local: [seqLeft], incoming: [seqRight] });
  assert.equal(seqMerge.view.length, 2, "序号冲突不得静默丢消息");
  assert.equal(seqMerge.seqConflicts.length, 1);
  assert.deepEqual(seqMerge.seqConflicts[0].ids, ["pm_seq_1", "pm_seq_2"]);
});

test("S2-0106: 旧客户端/旧字段不会被静默丢弃或猜测", () => {
  // 版本不兼容：显式报错，不降级。
  const stale = checkContractVersions({ protocol: 99 });
  assert.equal(stale.ok, false);
  assert.equal(stale.mismatches[0].key, "protocol");

  // Android 旧收据名可映射；无法识别的名字返回 null 由调用方留痕，而不是猜成成功。
  assert.equal(toCanonicalReceiptState("DONE"), "succeeded");
  assert.equal(toCanonicalReceiptState("SOMETHING_NEW"), null);

  // 旧同步格式（author/lamport）映射后 HLC 节点与来源一致，不产生非法消息。
  const legacy = toCanonicalPaMessage({ id: "pm_legacy", author: "dev_b", text: "hi", lamport: 1_700_000_000_000 });
  assert.equal(legacy.legacy, "sync");
  assert.equal(legacy.message.sourceNode, "dev_b");
  assert.equal(legacy.message.hlc, "001700000000000:000000:dev_b");
});