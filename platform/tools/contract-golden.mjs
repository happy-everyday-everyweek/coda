#!/usr/bin/env node
/**
 * 生成跨端契约 golden fixtures（S2-0104 / S2-RUST-001）。
 *
 * 目前只有 PA 一类向量（`fixtures/pa-golden/golden.json`），ADR-0006 的未决问题 2 明确要求
 * 「会话/事件/命令/审批/PA/游标」都要有向量。本工具先补事件、命令状态机、收据映射与游标四类，
 * 会话/审批属于存储层（S2-0203/0205），等 Rust 存储落地后再补。
 *
 * 基准是 Node 参考实现（contracts/events.mjs、contracts/commands.mjs、contracts/receipts.mjs、
 * sync/cursors.mjs）。fixture 只记录「输入 → 期望输出」，Rust 必须逐字段相等，
 * 不允许任一端自造规则。
 *
 * 用法：node tools/contract-golden.mjs [--check]
 */
import { readFileSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

import { EVENT_KINDS, validateEvent } from "../contracts/events.mjs";
import { COMMAND_KINDS, COMMAND_STATES, transition } from "../contracts/commands.mjs";
import {
  ANDROID_RECEIPT_STATES,
  RECEIPT_STATES,
  assertReceiptTransition,
  isTerminalReceiptState,
  toAndroidReceiptState,
  toCanonicalReceiptState,
} from "../contracts/receipts.mjs";
import { CURSOR_SCHEMA_VERSION, advanceCursor, canResumeFrom, parseCursor } from "../sync/cursors.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const outFile = join(here, "..", "fixtures", "contract-golden", "golden.json");

const CORE_SCOPED = ["notification", "session"];
const FIXED_AT = 1_700_000_000_000;

/* ------------------------------------------------------------------ events */

function eventCase(name, event) {
  return { name, event, errors: validateEvent(event) };
}

const events = {
  kinds: [...EVENT_KINDS],
  coreScoped: CORE_SCOPED,
  cases: [
    eventCase("session-without-sessionId", { kind: "session", sessionId: null, payload: {}, seq: 1, ts: "" }),
    eventCase("message-without-sessionId", { kind: "message", sessionId: null, payload: {}, seq: 1, ts: "" }),
    eventCase("tool-with-sessionId", { kind: "tool", sessionId: "s_1", payload: {}, seq: 7, ts: "" }),
    eventCase("unknown-kind", { kind: "nope", sessionId: "s_1", payload: {}, seq: 1, ts: "" }),
    eventCase("zero-seq", { kind: "message", sessionId: "s_1", payload: {}, seq: 0, ts: "" }),
    eventCase("fractional-seq", { kind: "message", sessionId: "s_1", payload: {}, seq: 1.5, ts: "" }),
    eventCase("not-an-object", "message"),
  ],
};

/* ---------------------------------------------------------------- commands */

/** 枚举状态机里每对 (from, to)，记录是否允许与拒绝原因。 */
function transitions() {
  const out = [];
  for (const from of COMMAND_STATES) {
    for (const to of COMMAND_STATES) {
      const command = { id: "cmd_fixture", kind: "turn.send", state: from, expiresAt: "2100-01-01T00:00:00.000Z" };
      let error = null;
      try {
        transition(command, to, null);
      } catch (caught) {
        error = caught.message;
      }
      out.push({ from, to, ok: error === null, error });
    }
  }
  return out;
}

const commands = {
  kinds: [...COMMAND_KINDS],
  states: [...COMMAND_STATES],
  transitions: transitions(),
};

/* ---------------------------------------------------------------- receipts */

/**
 * 两个方向分开记录，不要写成「往返相等」。
 * `accepted` 在 Android 侧没有对应名字，按契约映射成 STARTED 的前置语义；
 * 而 STARTED 的 canonical 是 dispatched —— 这是刻意的有损映射，不是 bug。
 */
const receiptPairs = [];
for (const androidName of Object.keys(ANDROID_RECEIPT_STATES)) {
  receiptPairs.push({ from: "android", input: androidName, expect: toCanonicalReceiptState(androidName) });
}
for (const canonicalName of RECEIPT_STATES) {
  receiptPairs.push({
    from: "canonical",
    input: canonicalName,
    expect: toAndroidReceiptState(canonicalName),
    terminal: isTerminalReceiptState(canonicalName),
  });
}

/** 收据迁移矩阵：与命令状态机同源，单独钉一遍防止两端各自判断「已终态」。 */
function receiptTransitions() {
  const out = [];
  for (const from of RECEIPT_STATES) {
    for (const to of RECEIPT_STATES) {
      let error = null;
      try {
        assertReceiptTransition(from, to);
      } catch (caught) {
        error = caught.message;
      }
      out.push({ from, to, ok: error === null, error });
    }
  }
  return out;
}

const receipts = {
  states: [...RECEIPT_STATES],
  androidNames: { ...ANDROID_RECEIPT_STATES },
  pairs: receiptPairs,
  unknown: [
    { input: "DONE ", canonical: toCanonicalReceiptState("DONE ") },
    { input: "succeeded", canonical: toCanonicalReceiptState("succeeded") },
    { input: "", canonical: toCanonicalReceiptState("") },
    { input: null, canonical: toCanonicalReceiptState(null) },
  ],
  transitions: receiptTransitions(),
};

/* ----------------------------------------------------------------- cursors */

function advanceCase(name, remoteSeq, seq) {
  const cursor = {
    schemaVersion: CURSOR_SCHEMA_VERSION,
    id: "cur_fixture",
    peerId: "peer_1",
    stream: "ops",
    remoteSeq,
    ackSeq: 0,
    snapshotVersion: 0,
    updatedAt: new Date(FIXED_AT).toISOString(),
    lastError: null,
  };
  let error = null;
  let outcome = null;
  try {
    const result = advanceCursor(cursor, seq, { at: FIXED_AT });
    outcome = {
      advanced: result.advanced,
      skipped: result.skipped,
      gap: result.gap,
      expected: result.expected ?? null,
      remoteSeq: result.cursor.remoteSeq,
    };
  } catch (caught) {
    error = { code: caught.code, message: caught.message };
  }
  const resumable = canResumeFrom({ remoteSeq }, 1);
  return { name, remoteSeq, seq, outcome, error, resumable };
}

function parseCase(name, json) {
  try {
    const parsed = parseCursor(json);
    return { name, json: typeof json === "string" ? json : JSON.stringify(json), ok: true, code: null, remoteSeq: parsed.remoteSeq };
  } catch (caught) {
    return { name, json: typeof json === "string" ? json : JSON.stringify(json), ok: false, code: caught.code, remoteSeq: null };
  }
}

const cursors = {
  schemaVersion: CURSOR_SCHEMA_VERSION,
  advance: [
    advanceCase("advance-by-one", 0, 1),
    advanceCase("advance-from-middle", 5, 6),
    advanceCase("gap", 5, 9),
    advanceCase("already-seen", 5, 3),
    advanceCase("duplicate", 5, 5),
    advanceCase("invalid-zero", 0, 0),
    advanceCase("invalid-negative", 0, -2),
  ],
  parse: [
    parseCase("valid", JSON.stringify({ schemaVersion: CURSOR_SCHEMA_VERSION, peerId: "peer_1", remoteSeq: 4 })),
    parseCase("bad-json", "{not json"),
    parseCase("not-object", "3"),
    parseCase("schema-mismatch", JSON.stringify({ schemaVersion: CURSOR_SCHEMA_VERSION + 1, peerId: "peer_1", remoteSeq: 4 })),
    parseCase("missing-peer", JSON.stringify({ schemaVersion: CURSOR_SCHEMA_VERSION, remoteSeq: 4 })),
    parseCase("negative-seq", JSON.stringify({ schemaVersion: CURSOR_SCHEMA_VERSION, peerId: "peer_1", remoteSeq: -1 })),
  ],
};

const fixture = {
  format: "coda.contract.golden",
  version: 1,
  generatedBy: "tools/contract-golden.mjs",
  events,
  commands,
  receipts,
  cursors,
};

const text = `${JSON.stringify(fixture, null, 2)}\n`;

if (process.argv.includes("--check")) {
  let actual = "";
  try {
    actual = readFileSync(outFile, "utf8");
  } catch {
    console.error(`fixture 缺失：${outFile}；运行 node tools/contract-golden.mjs`);
    process.exit(1);
  }
  if (actual.replaceAll("\r\n", "\n") !== text) {
    console.error("fixtures/contract-golden/golden.json 已过期；运行 node tools/contract-golden.mjs 重新生成");
    process.exit(1);
  }
  console.log("契约 golden fixtures 未过期");
} else {
  writeFileSync(outFile, text);
  console.log(`已写入 ${outFile}`);
}
