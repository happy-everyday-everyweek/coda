/**
 * S2-0104 / S2-CON-002：跨端契约 golden fixtures 必须在 Node 侧也被执行。
 *
 * `fixtures/contract-golden/golden.json` 由 `tools/contract-golden.mjs` 从 Node 参考实现生成，
 * Rust（`crates/core-domain/tests/golden.rs`）执行同一份。若这里失败，说明 fixture 已经
 * 与参考实现漂移，必须先重新生成再把两端一起对齐。
 */
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

import { validateEvent } from "../../contracts/events.mjs";
import { validateSession } from "../../core/domain.mjs";
import { SESSION_STATES } from "../../contracts/ids.mjs";
import { transition } from "../../contracts/commands.mjs";
import {
  assertReceiptTransition,
  isTerminalReceiptState,
  toAndroidReceiptState,
  toCanonicalReceiptState,
} from "../../contracts/receipts.mjs";
import {
  advanceCursor,
  acknowledgeCursor,
  canResumeFrom,
  contentHash,
  createLamportClock,
  mergeCursors,
  mergePaLog,
  nextExpectedSeq,
  orderOps,
  paOrderKey,
  parseCursor,
  serializeCursor,
  sortPaMessages,
  stableStringify,
} from "../../sync/cursors.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const fixture = JSON.parse(readFileSync(join(here, "..", "..", "fixtures", "contract-golden", "golden.json"), "utf8"));

test("S2-0104: 事件向量与本端校验器一致", () => {
  assert.deepEqual(fixture.events.kinds.sort(), [...new Set(fixture.events.kinds)].sort(), "kind 列表不应重复");
  for (const item of fixture.events.cases) {
    assert.deepEqual(validateEvent(item.event), item.errors, `case ${item.name}`);
  }
});

test("S2-0209: 会话校验向量与本端 validateSession 一致", () => {
  assert.deepEqual(
    [...fixture.sessions.states].sort(),
    [...SESSION_STATES].sort(),
    "会话状态枚举必须与 Rust 侧一致",
  );
  for (const item of fixture.sessions.cases) {
    assert.deepEqual(validateSession(item.session), item.errors, `会话用例 ${item.name}`);
  }
});

test("S2-0104: 命令状态机向量与本端 transition 一致", () => {
  for (const item of fixture.commands.transitions) {
    const command = { id: "cmd_fixture", kind: "turn.send", state: item.from, expiresAt: "2100-01-01T00:00:00.000Z" };
    if (item.ok) {
      assert.doesNotThrow(() => transition(command, item.to), `${item.from} → ${item.to} 应允许`);
      assert.equal(command.state, item.to);
    } else {
      assert.throws(() => transition(command, item.to), { message: item.error }, `${item.from} → ${item.to} 应拒绝`);
      assert.equal(command.state, item.from, "拒绝的迁移不得改动状态");
    }
  }
});

test("S2-0104: 收据映射与终端判定向量一致", () => {
  // 两个方向分别核对：`accepted ↔ STARTED` 是有损映射，不能断言往返相等。
  for (const pair of fixture.receipts.pairs) {
    const actual =
      pair.from === "android" ? toCanonicalReceiptState(pair.input) : toAndroidReceiptState(pair.input);
    assert.equal(actual, pair.expect, `${pair.from} ${pair.input}`);
    if (pair.from === "canonical") {
      assert.equal(isTerminalReceiptState(pair.input), pair.terminal, `terminal ${pair.input}`);
    }
  }
  for (const item of fixture.receipts.unknown) {
    assert.equal(toCanonicalReceiptState(item.input), item.canonical, `input ${JSON.stringify(item.input)}`);
  }
  for (const item of fixture.receipts.transitions) {
    if (item.ok) {
      assert.doesNotThrow(() => assertReceiptTransition(item.from, item.to), `${item.from} → ${item.to}`);
    } else {
      assert.throws(() => assertReceiptTransition(item.from, item.to), { message: item.error }, `${item.from} → ${item.to}`);
    }
  }
});

test("S2-0104: 游标前进/缺口/解析向量一致", () => {
  for (const item of fixture.cursors.advance) {
    const cursor = {
      schemaVersion: fixture.cursors.schemaVersion,
      id: "cur_fixture",
      peerId: "peer_1",
      stream: "ops",
      remoteSeq: item.remoteSeq,
      ackSeq: 0,
      snapshotVersion: 0,
      updatedAt: "2023-11-14T22:13:20.000Z",
      lastError: null,
    };
    if (item.error) {
      assert.throws(
        () => advanceCursor(cursor, item.seq, { at: 1_700_000_000_000 }),
        { code: item.error.code },
        `case ${item.name}`,
      );
      assert.equal(cursor.remoteSeq, item.remoteSeq, "非法 seq 不得改动游标");
      continue;
    }
    const result = advanceCursor(cursor, item.seq, { at: 1_700_000_000_000 });
    assert.deepEqual(
      {
        advanced: result.advanced,
        skipped: result.skipped,
        gap: result.gap,
        expected: result.expected ?? null,
        remoteSeq: result.cursor.remoteSeq,
      },
      item.outcome,
      `case ${item.name}`,
    );
    assert.equal(canResumeFrom(result.cursor, 1), item.resumable, `case ${item.name} 可续传判定`);
  }
  for (const item of fixture.cursors.parse) {
    if (item.ok) {
      const parsed = parseCursor(item.json);
      assert.equal(parsed.remoteSeq, item.remoteSeq, `case ${item.name}`);
    } else {
      assert.throws(() => parseCursor(item.json), { code: item.code }, `case ${item.name}`);
    }
  }
});

test("S2-0201: PA 同步确定性原语向量一致", () => {
  const sync = fixture.sync;
  for (const item of sync.stable) {
    assert.equal(stableStringify(item.value), item.out, `stable ${item.name}`);
  }
  for (const item of sync.hash) {
    assert.equal(contentHash(item.value), item.out, `hash ${item.name}`);
  }
  for (const item of sync.orderKey) {
    assert.equal(paOrderKey(item.message), item.out, `orderKey ${item.name}`);
  }
  for (const item of sync.sort) {
    const sorted = sortPaMessages(item.messages).map((m) => m.id);
    assert.deepEqual(sorted, item.out, `sort ${item.name}`);
  }
  for (const item of sync.mergeLog) {
    const merged = mergePaLog(item.local, item.remote).map((m) => ({
      id: m.id,
      conflict: !!m.conflict,
      alternateHash: m.alternateHash ?? null,
    }));
    assert.deepEqual(merged, item.out, `mergeLog ${item.name}`);
  }
  for (const item of sync.orderOps) {
    const sorted = orderOps(item.ops).map((op) => op.seq);
    assert.deepEqual(sorted, item.out, `orderOps ${item.name}`);
  }
  for (const item of sync.mergeCursors) {
    if (item.error) {
      assert.throws(() => mergeCursors(item.a, item.b, { at: 1_700_000_000_000 }), {
        code: item.error.code,
      }, `mergeCursors ${item.name}`);
    } else {
      const merged = mergeCursors(item.a, item.b, { at: 1_700_000_000_000 });
      assert.equal(merged.peerId, item.out.peerId, `mergeCursors ${item.name} peerId`);
      assert.equal(merged.stream, item.out.stream, `mergeCursors ${item.name} stream`);
      assert.equal(merged.remoteSeq, item.out.remoteSeq, `mergeCursors ${item.name} remoteSeq`);
      assert.equal(merged.ackSeq, item.out.ackSeq, `mergeCursors ${item.name} ackSeq`);
      assert.equal(merged.snapshotVersion ?? 0, item.out.snapshotVersion, `mergeCursors ${item.name} snapshotVersion`);
    }
  }
  for (const item of sync.lamport) {
    const clock = createLamportClock(item.initial);
    for (const step of item.out) {
      const value = step.method === "tick" ? clock.tick() : clock.observe(step.arg);
      assert.equal(value, step.value, `lamport ${item.name} ${step.method}`);
    }
    assert.equal(clock.value(), item.final, `lamport ${item.name} final`);
  }
  for (const item of sync.nextExpected) {
    const cursor = item.remoteSeq === null ? null : { remoteSeq: item.remoteSeq };
    assert.equal(nextExpectedSeq(cursor), item.out, `nextExpected ${item.name}`);
  }
  for (const item of sync.ack) {
    const cursor = { ackSeq: item.before };
    acknowledgeCursor(cursor, item.ackSeq, { at: 1_700_000_000_000 });
    assert.equal(cursor.ackSeq, item.out, `ack ${item.name}`);
  }
  for (const item of sync.serialize) {
    // fixture 只记录期望串；用与生成器 makeFixedCursor 相同形状重建后比对完整串。
    const peer = item.name === "zero" ? "peer_2" : "peer_1";
    const remote = item.name === "zero" ? 0 : 4;
    const cursor = {
      schemaVersion: 1,
      id: "cur_fixture",
      peerId: peer,
      stream: "ops",
      remoteSeq: remote,
      ackSeq: 0,
      snapshotVersion: 0,
      updatedAt: "2023-11-14T22:13:20.000Z",
      lastError: null,
    };
    assert.equal(serializeCursor(cursor), item.out, `serialize ${item.name}`);
  }
});
