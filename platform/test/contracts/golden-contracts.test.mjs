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
import { transition } from "../../contracts/commands.mjs";
import {
  assertReceiptTransition,
  isTerminalReceiptState,
  toAndroidReceiptState,
  toCanonicalReceiptState,
} from "../../contracts/receipts.mjs";
import { advanceCursor, canResumeFrom, parseCursor } from "../../sync/cursors.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const fixture = JSON.parse(readFileSync(join(here, "..", "..", "fixtures", "contract-golden", "golden.json"), "utf8"));

test("S2-0104: 事件向量与本端校验器一致", () => {
  assert.deepEqual(fixture.events.kinds.sort(), [...new Set(fixture.events.kinds)].sort(), "kind 列表不应重复");
  for (const item of fixture.events.cases) {
    assert.deepEqual(validateEvent(item.event), item.errors, `case ${item.name}`);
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
