#!/usr/bin/env node
/**
 * 生成跨端契约 golden fixtures（S2-0104 / S2-RUST-001）。
 *
 * 目前只有 PA 一类向量（`fixtures/pa-golden/golden.json`），ADR-0006 的未决问题 2 明确要求
 * 「会话/事件/命令/审批/PA/游标」都要有向量。本工具覆盖事件、命令状态机、收据映射、游标、
 * 会话（`validateSession`）与 PA 同步原语六类。审批的「内容向量」依赖存储层投影（S2-0203），
 * 其状态侧已由收据映射覆盖。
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
import { validateSession } from "../core/domain.mjs";
import { SESSION_STATES } from "../contracts/ids.mjs";
import {
  ANDROID_RECEIPT_STATES,
  RECEIPT_STATES,
  assertReceiptTransition,
  isTerminalReceiptState,
  toAndroidReceiptState,
  toCanonicalReceiptState,
} from "../contracts/receipts.mjs";
import {
  CURSOR_SCHEMA_VERSION,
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
} from "../sync/cursors.mjs";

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

/* ------------------------------------------------------------------- sync */

/**
 * PA 同步确定性原语（S2-0201 的 `sync` crate）。
 *
 * 基准是 `sync/cursors.mjs`：稳定序列化、内容哈希、PA 全序键与排序、日志确定性合并、
 * 操作排序、游标合并/确认/序列化、Lamport 时钟、下一期望序号。两端必须逐字段相等，
 * 尤其 `mergePaLog` 用内容哈希（SHA-256）选赢家、`sortPaMessages` 用码点序，
 * 不允许任一端自造规则。
 */

function paMessage(id, hlc, sourceNode, role = "user", content = `c-${id}`) {
  return { id, paId: "pa_sync", sourceNode, hlc, seq: 1, role, content };
}

function stableCase(name, value) {
  return { name, value, out: stableStringify(value) };
}

function hashCase(name, value) {
  return { name, value, out: contentHash(value) };
}

function orderKeyCase(name, message) {
  return { name, message, out: paOrderKey(message) };
}

function sortCase(name, messages) {
  return {
    name,
    messages,
    out: sortPaMessages(messages).map((message) => message.id),
  };
}

function mergeLogCase(name, local, remote) {
  const merged = mergePaLog(local, remote);
  return {
    name,
    local,
    remote,
    out: merged.map((message) => ({
      id: message.id,
      conflict: !!message.conflict,
      alternateHash: message.alternateHash ?? null,
    })),
  };
}

function orderOpsCase(name, ops) {
  return { name, ops, out: orderOps(ops).map((op) => op.seq) };
}

function mergeCursorsCase(name, a, b) {
  let error = null;
  let out = null;
  try {
    const merged = mergeCursors(a, b, { at: FIXED_AT });
    out = {
      peerId: merged.peerId,
      stream: merged.stream,
      remoteSeq: merged.remoteSeq,
      ackSeq: merged.ackSeq,
      snapshotVersion: merged.snapshotVersion ?? 0,
    };
  } catch (caught) {
    error = { code: caught.code, message: caught.message };
  }
  return { name, a, b, out, error };
}

function lamportCase(name, initial, calls) {
  const clock = createLamportClock(initial);
  const out = [];
  for (const [method, arg] of calls) {
    out.push({ method, arg, value: method === "tick" ? clock.tick() : clock.observe(arg) });
  }
  return { name, initial, calls, out, final: clock.value() };
}

function nextExpectedCase(name, remoteSeq) {
  return { name, remoteSeq, out: nextExpectedSeq({ remoteSeq }) };
}

function makeFixedCursor(peerId, remoteSeq, ackSeq = 0, snapshotVersion = 0) {
  return {
    schemaVersion: CURSOR_SCHEMA_VERSION,
    id: "cur_fixture",
    peerId,
    stream: "ops",
    remoteSeq,
    ackSeq,
    snapshotVersion,
    updatedAt: new Date(FIXED_AT).toISOString(),
    lastError: null,
  };
}

function ackCase(name, remoteSeq, ackSeq) {
  const cursor = makeFixedCursor("peer_1", remoteSeq);
  const before = cursor.ackSeq;
  acknowledgeCursor(cursor, ackSeq, { at: FIXED_AT });
  return { name, remoteSeq, ackSeq, before, out: cursor.ackSeq };
}

function serializeCase(name, peerId, remoteSeq) {
  const cursor = makeFixedCursor(peerId, remoteSeq);
  return { name, out: serializeCursor(cursor) };
}

const m1 = paMessage("pm_1", "0001.0.dev_a", "dev_a");
const m2 = paMessage("pm_2", "0002.0.dev_a", "dev_a");
const m3 = paMessage("pm_3", "0003.0.dev_b", "dev_b");
const m4 = paMessage("pm_4", "0004.0.dev_b", "dev_b");

function sessionCase(name, session) {
  return { name, session, errors: validateSession(session) };
}

const sessions = {
  states: [...SESSION_STATES],
  cases: [
    sessionCase("valid", {
      id: "ses_1", nodeId: "dev_a", environmentId: "env_x", agentInstanceId: "ai_1",
      workspaceId: "ws_1", providerThreadId: null, model: null, options: {},
      state: "idle", title: null, archived: false, unread: 0,
      createdAt: "2023-11-14T22:13:20.000Z", updatedAt: "2023-11-14T22:13:20.000Z",
      lastActivityAt: null,
    }),
    sessionCase("bad-id-and-state", {
      id: "bad", nodeId: "dev_a", environmentId: "env_x", agentInstanceId: "ai_1",
      workspaceId: "ws_1", options: {}, state: "nope", archived: "yes", unread: -1,
      createdAt: "2023-11-14T22:13:20.000Z", updatedAt: "not-iso",
      lastActivityAt: "2023-11-14T22:13:20.000Z",
    }),
    sessionCase("empty", {}),
    sessionCase("fractional-iso", {
      id: "ses_2", nodeId: "dev_b", environmentId: "env_y", agentInstanceId: "ai_2",
      workspaceId: "ws_2", providerThreadId: "thr_1", model: "m1", options: {},
      state: "running", title: "t", archived: false, unread: 3,
      createdAt: "2023-11-14T22:13:20.123Z", updatedAt: "2023-11-14T22:13:21.9Z",
      lastActivityAt: "2023-11-14T22:13:22.123456789Z",
    }),
    sessionCase("null-lastActivityAt", {
      id: "ses_3", nodeId: "dev_c", environmentId: "env_z", agentInstanceId: "ai_3",
      workspaceId: "ws_3", providerThreadId: null, model: null, options: {},
      state: "stopped", title: null, archived: true, unread: 0,
      createdAt: "2023-11-14T22:13:20.000Z", updatedAt: "2023-11-14T22:13:20.000Z",
      lastActivityAt: null,
    }),
  ],
};

const sync = {
  stable: [
    stableCase("object-keys-sorted", { b: 2, a: 1, c: { z: 1, a: 2 } }),
    stableCase("array", [1, "two", { b: 1, a: 2 }, null, true]),
    stableCase("scalars", { n: 3.5, s: "x", b: false, nil: null }),
  ],
  hash: [
    hashCase("object", { b: 2, a: 1 }),
    hashCase("string", "hello"),
    hashCase("nested", { a: [{ z: 1, y: 2 }] }),
  ],
  orderKey: [
    orderKeyCase("canonical", m1),
    orderKeyCase("without-id", { hlc: "0001.0.dev_a", sourceNode: "dev_a" }),
  ],
  sort: [
    sortCase("by-hlc", [m3, m1, m2, m4]),
    sortCase("single", [m2]),
  ],
  mergeLog: [
    mergeLogCase("disjoint", [m1, m2], [m3, m4]),
    mergeLogCase("overlap-identical", [m1, m2], [m2, m1]),
    mergeLogCase("overlap-conflict", [m1], [{ ...m1, content: "different" }]),
    mergeLogCase("empty-local", [], [m1, m3]),
    mergeLogCase("empty-remote", [m2], []),
  ],
  orderOps: [
    orderOpsCase("shuffled", [{ seq: 3 }, { seq: 1 }, { seq: 2 }]),
    orderOpsCase("single", [{ seq: 7 }]),
  ],
  mergeCursors: [
    mergeCursorsCase("a-leads", { peerId: "peer_1", stream: "ops", remoteSeq: 5, ackSeq: 2, snapshotVersion: 1 }, { peerId: "peer_1", stream: "ops", remoteSeq: 3, ackSeq: 1, snapshotVersion: 0 }),
    mergeCursorsCase("b-leads", { peerId: "peer_1", stream: "ops", remoteSeq: 2, ackSeq: 1, snapshotVersion: 0 }, { peerId: "peer_1", stream: "ops", remoteSeq: 8, ackSeq: 4, snapshotVersion: 3 }),
    mergeCursorsCase("mismatch-peer", { peerId: "peer_1", stream: "ops", remoteSeq: 2, ackSeq: 0, snapshotVersion: 0 }, { peerId: "peer_2", stream: "ops", remoteSeq: 3, ackSeq: 0, snapshotVersion: 0 }),
    mergeCursorsCase("mismatch-stream", { peerId: "peer_1", stream: "ops", remoteSeq: 2, ackSeq: 0, snapshotVersion: 0 }, { peerId: "peer_1", stream: "pa", remoteSeq: 3, ackSeq: 0, snapshotVersion: 0 }),
    // remoteSeq 相等时按 updatedAt 选基准：这条专门覆盖「相等就取 a」的错误实现。
    mergeCursorsCase("equal-seq-newer-b", { peerId: "peer_1", stream: "ops", remoteSeq: 4, ackSeq: 1, snapshotVersion: 0, updatedAt: "2023-11-14T22:00:00.000Z" }, { peerId: "peer_1", stream: "ops", remoteSeq: 4, ackSeq: 3, snapshotVersion: 2, updatedAt: "2023-11-14T22:13:20.000Z" }),
  ],
  lamport: [
    lamportCase("tick-only", 0, [["tick", undefined], ["tick", undefined], ["tick", undefined]]),
    lamportCase("observe-advances", 0, [["observe", 5], ["tick", undefined], ["observe", 3], ["tick", undefined]]),
    lamportCase("observe-below-nochange", 5, [["observe", 2], ["observe", 9], ["observe", 7]]),
  ],
  nextExpected: [
    nextExpectedCase("zero", 0),
    nextExpectedCase("mid", 5),
    nextExpectedCase("missing", null),
  ],
  ack: [
    ackCase("increase", 5, 3),
    ackCase("decrease-ignored", 5, 1),
    ackCase("equal-nochange", 5, 5),
  ],
  serialize: [
    serializeCase("basic", "peer_1", 4),
    serializeCase("zero", "peer_2", 0),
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
  sessions,
  sync,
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
