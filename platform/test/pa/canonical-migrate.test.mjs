/**
 * S2-0105：任意来源旧消息 → canonical PA 的迁移（S2-CON-003/004）。
 *
 * 覆盖点与验收表一一对应：
 *   - S2-CON-003：旧 HLC / Lamport / wall-clock 数据迁移后产生**唯一** canonical 数据，
 *     冲突与游标可审计，且不会生成第二个 PA 会话；
 *   - S2-CON-004：dry-run 不写库、迁移中断整批回滚、重复导入不产生重复消息、
 *     回滚按 migrationId 只撤本次插入。
 */
import test from "node:test";
import assert from "node:assert/strict";
import { mkdtempSync, readFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

import { createPaStore } from "../../pa/store.mjs";
import {
  CANONICAL_MIGRATION_FORMAT,
  dryRunCanonicalMigration,
  importCanonicalMigration,
  listCanonicalMigrations,
  planCanonicalMigration,
  rollbackCanonicalMigration,
} from "../../pa/canonical-migrate.mjs";

const UUID_A = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
const UUID_B = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";

function coreRecords() {
  return [
    { id: UUID_A, profileId: "pa_legacy_1", sourceNodeId: "dev_phone", text: "第一条", createdAt: "2023-11-14T22:13:20.000Z" },
    { id: UUID_B, profileId: "pa_legacy_1", sourceNodeId: "dev_phone", text: "第二条", createdAt: "2023-11-14T22:13:21.000Z" },
  ];
}

function withStore(fn) {
  const dir = mkdtempSync(join(tmpdir(), "pa-canonical-"));
  const store = createPaStore({ dataDir: dir });
  try {
    return fn({ dir, store });
  } finally {
    store.close();
    rmSync(dir, { recursive: true, force: true });
  }
}

test("S2-0105: 三种旧形状都映射成 canonical，并生成唯一 PA 会话", () => {
  const plan = planCanonicalMigration([
    { id: UUID_A, profileId: "pa_legacy_1", sourceNodeId: "dev_phone", text: "核心投影", createdAt: "2023-11-14T22:13:20.000Z" },
    { id: "sync-1", author: "dev_desktop", text: "同步日志", lamport: 1_700_000_000_500 },
  ]);
  assert.equal(plan.ok, true);
  assert.deepEqual(plan.shapes, { core: 1, sync: 1 });
  assert.equal(plan.messages.length, 2);
  assert.equal(plan.paId, "pa_legacy_1", "旧数据只允许落在一个 PA 会话上");
  for (const message of plan.messages) {
    assert.match(message.id, /^pm_/);
    assert.match(message.hlc, /^\d{15}:\d{6}:[A-Za-z0-9_.-]+$/);
    assert.match(message.ts, /^\d{4}-\d{2}-\d{2}T/);
  }
  // 全序稳定：HLC 升序。
  const hlcs = plan.messages.map((message) => message.hlc);
  assert.deepEqual(hlcs, [...hlcs].sort());
});

test("S2-0105: 跨多个 PA 会话的旧数据被拒绝，不静默合并", () => {
  const plan = planCanonicalMigration([
    { id: UUID_A, profileId: "pa_one", sourceNodeId: "dev_a", text: "a", createdAt: "2023-11-14T22:13:20.000Z" },
    { id: UUID_B, profileId: "pa_two", sourceNodeId: "dev_b", text: "b", createdAt: "2023-11-14T22:13:21.000Z" },
  ]);
  assert.equal(plan.ok, false);
  assert.equal(plan.paId, null);
  assert.match(plan.errors.join(" "), /PA sessions/);
});

test("S2-0105: 冲突可审计——同 ID 不同正文、同节点同 seq 不同 ID、悬空 replyTo", () => {
  const plan = planCanonicalMigration([
    // 同 ID、同节点、同 seq，但正文不同 → 按规范化 JSON 取较小者并报告。
    { id: UUID_A, profileId: "pa_x", sourceNodeId: "dev_a", text: "zzz", seq: 1, createdAt: "2023-11-14T22:13:20.000Z" },
    { id: UUID_A, profileId: "pa_x", sourceNodeId: "dev_a", text: "aaa", seq: 1, createdAt: "2023-11-14T22:13:20.000Z" },
    // 同节点同 seq、不同 ID → 两条都保留并报告序号冲突。
    { id: UUID_B, profileId: "pa_x", sourceNodeId: "dev_a", text: "other", seq: 1, createdAt: "2023-11-14T22:13:21.000Z" },
    // 引用不存在的消息 → orphan 报告，不静默改写引用。
    {
      id: "orphan-1",
      paId: "pa_x",
      sourceNode: "dev_a",
      role: "assistant",
      content: "reply",
      seq: 2,
      ts: "2023-11-14T22:13:22.000Z",
      hlc: "001700000000003:000000:dev_a",
      replyTo: "pm_missing000000000000000000000000000000",
      attachments: [],
    },
  ]);

  assert.equal(plan.conflicts.idConflicts.length, 1);
  assert.equal(plan.conflicts.idConflicts[0].id, "pm_aaaaaaaaaaaa4aaa8aaaaaaaaaaaaaaa");
  assert.equal(plan.conflicts.seqConflicts.length, 1);
  assert.equal(plan.conflicts.seqConflicts[0].ids.length, 2);
  assert.equal(plan.conflicts.orphans.length, 1);
  assert.equal(plan.conflicts.orphans[0].replyTo, "pm_missing000000000000000000000000000000");
  // 胜者与合并规则一致：内容较小的 canonical JSON 留下。
  const kept = plan.messages.find((message) => message.id === plan.conflicts.idConflicts[0].id);
  assert.equal(kept.content, "aaa");
});

test("S2-0105: 物理时间回退的旧数据被归一到不倒退的 HLC 并告警", () => {
  const plan = planCanonicalMigration([
    { id: UUID_A, profileId: "pa_x", sourceNodeId: "dev_a", text: "late", createdAt: "2023-11-14T22:14:00.000Z" },
    { id: UUID_B, profileId: "pa_x", sourceNodeId: "dev_a", text: "early", createdAt: "2023-11-14T22:13:00.000Z" },
  ]);
  assert.equal(plan.ok, true);
  const [first, second] = plan.messages;
  assert.ok(second.hlc > first.hlc, "时间回退不得让 HLC 倒退");
  assert.match(plan.warnings.join(" "), /物理时间回退/);
});

test("S2-0105: dry-run 不写库、不建迁移记录", () => {
  withStore(({ store }) => {
    const before = store.countMessages();
    const dry = dryRunCanonicalMigration(coreRecords());
    assert.equal(dry.ok, true);
    assert.equal(dry.report.phase, undefined, "dry-run 报告不带写入阶段");
    assert.equal(dry.report.counts.input, 2);
    assert.equal(dry.report.preview.length, 2);
    assert.equal(store.countMessages(), before);
    assert.deepEqual(listCanonicalMigrations({ store }), []);
  });
});

test("S2-0105: 正式迁移写入 canonical 数据、游标与迁移记录，重复导入幂等", () => {
  withStore(({ dir, store }) => {
    const first = importCanonicalMigration(coreRecords(), { store, dataDir: dir });
    assert.equal(first.ok, true);
    assert.equal(first.inserted, 2);
    assert.equal(store.countMessages(), 2);
    const cursor = store.metaGet("pa.cursor");
    assert.equal(cursor, first.cursor);

    // 迁移记录可列出，冲突/游标随记录持久化。
    const listed = listCanonicalMigrations({ store });
    assert.equal(listed.length, 1);
    assert.equal(listed[0].status, "applied");
    assert.equal(listed[0].cursor, cursor);
    assert.equal(store.getMigration(first.migrationId).format, CANONICAL_MIGRATION_FORMAT);

    // 备份文件落盘，含迁移前快照。
    const backup = JSON.parse(readFileSync(first.backupPath, "utf8"));
    assert.equal(backup.format, "coda.pa.migration.backup");

    // 重复导入：零新增，游标不变。
    const second = importCanonicalMigration(coreRecords(), { store, dataDir: dir });
    assert.equal(second.ok, true);
    assert.equal(second.inserted, 0);
    assert.equal(store.countMessages(), 2);
    assert.equal(store.metaGet("pa.cursor"), cursor);
  });
});

test("S2-0105: 迁移中断整批回滚，记录标 failed 且可重试", () => {
  withStore(({ dir, store }) => {
    // 让插入在第二条时抛错：模拟写库中途崩溃。
    const original = store.insertMessage;
    let calls = 0;
    store.insertMessage = (message) => {
      calls += 1;
      if (calls === 2) throw new Error("simulated disk failure");
      return original(message);
    };

    const failed = importCanonicalMigration(coreRecords(), { store, dataDir: dir });
    assert.equal(failed.ok, false);
    assert.equal(failed.phase, "failed");
    assert.equal(failed.recoverable, true);
    assert.equal(store.countMessages(), 0, "中断后不能留半成品");
    assert.equal(store.getMigration(failed.migrationId).status, "failed");

    // 恢复后重试：结果与一次成功一致。
    store.insertMessage = original;
    const retried = importCanonicalMigration(coreRecords(), { store, dataDir: dir });
    assert.equal(retried.ok, true);
    assert.equal(retried.inserted, 2);
    assert.equal(store.countMessages(), 2);
  });
});

test("S2-0105: 回滚只撤本次插入，保留之后的消息并报告 orphan", () => {
  withStore(({ dir, store }) => {
    const applied = importCanonicalMigration(coreRecords(), { store, dataDir: dir });
    const [first, second] = store.listMessages();
    assert.ok(first && second);

    // 迁移之后新增一条引用迁移消息的回复。
    const later = {
      schemaVersion: 1,
      id: "pm_cccccccccccc4ccc8ccccccccccccccc",
      paId: first.paId,
      sourceNode: "dev_late",
      role: "assistant",
      content: "later",
      attachments: [],
      replyTo: second.id,
      seq: 1,
      ts: "2023-11-15T00:00:00.000Z",
      hlc: "001700000086400:000000:dev_late",
      origin: "local",
    };
    store.insertMessage(later);

    const rolled = rollbackCanonicalMigration({ store, migrationId: applied.migrationId });
    assert.equal(rolled.ok, true);
    assert.equal(rolled.removed, 2);
    assert.equal(store.metaGet("pa.cursor"), null, "迁移前没有游标，回滚后不应留空串");
    assert.deepEqual(rolled.orphans, [later.id]);
    assert.equal(store.countMessages(), 1, "迁移之后的消息保留");
    assert.equal(store.getMessage(later.id).id, later.id);

    // 再回滚一次是幂等的。
    const again = rollbackCanonicalMigration({ store, migrationId: applied.migrationId });
    assert.equal(again.alreadyRolledBack, true);
    assert.equal(store.countMessages(), 1);
  });
});