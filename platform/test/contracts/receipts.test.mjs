/**
 * S2-0102 / S2-CON-001/005：收据状态与版本登记必须两端同名同义。
 *
 * 第一阶段 Android 桥用 STARTED/DONE/FAILED/UNKNOWN，核心用
 * accepted/dispatched/succeeded/failed/...；本测试锁定唯一映射，
 * 并验证版本登记覆盖所有跨端契约。
 */
import test from "node:test";
import assert from "node:assert/strict";

import { COMMAND_STATES, isTerminal } from "../../contracts/commands.mjs";
import {
  ANDROID_RECEIPT_STATES,
  CONTRACT_VERSIONS,
  RECEIPT_STATES,
  assertReceiptTransition,
  checkContractVersions,
  isTerminalReceiptState,
  toAndroidReceiptState,
  toCanonicalReceiptState,
} from "../../contracts/receipts.mjs";
import { PROTOCOL_VERSION } from "../../contracts/rpc.mjs";
import { PA_SCHEMA_VERSION } from "../../contracts/pa.mjs";
import { CURSOR_SCHEMA_VERSION } from "../../sync/cursors.mjs";
import { ACP_PROTOCOL_VERSION } from "../../adapters/index.mjs";
import { ANDROID_NODE_PROTOCOL_VERSION } from "../../sync/android-node.mjs";

test("S2-0102: canonical 收据状态就是命令状态机，不另立一套", () => {
  assert.deepEqual(RECEIPT_STATES, COMMAND_STATES);
  for (const name of COMMAND_STATES) {
    assert.equal(isTerminalReceiptState(name), isTerminal({ state: name }), `${name} 终端判定不一致`);
  }
});

test("S2-0102: Android 旧名字 ↔ canonical 双向映射且语义正确", () => {
  assert.deepEqual(ANDROID_RECEIPT_STATES, {
    STARTED: "dispatched",
    DONE: "succeeded",
    FAILED: "failed",
    UNKNOWN: "unknown",
  });
  for (const [androidName, canonicalName] of Object.entries(ANDROID_RECEIPT_STATES)) {
    assert.equal(toCanonicalReceiptState(androidName), canonicalName);
    assert.equal(toAndroidReceiptState(canonicalName), androidName);
  }
  // accepted 没有 Android 对应值：它是「已持久化、尚未执行」。
  assert.equal(toAndroidReceiptState("accepted"), "STARTED");
  // 未知名字不猜测，交给调用方按 unknown 处理。
  assert.equal(toCanonicalReceiptState("RUNNING"), null);
  assert.equal(toCanonicalReceiptState(""), null);
  assert.equal(toCanonicalReceiptState(undefined), null);
});

test("S2-0102: 终端收据不可改写，unknown 不能直接变成 success", () => {
  assert.equal(assertReceiptTransition("accepted", "dispatched"), true);
  assert.equal(assertReceiptTransition("dispatched", "succeeded"), true);
  assert.equal(assertReceiptTransition("dispatched", "unknown"), true);
  assert.throws(() => assertReceiptTransition("accepted", "succeeded"), /accepted can only/);
  assert.throws(() => assertReceiptTransition("unknown", "succeeded"), /already terminal/);
  assert.throws(() => assertReceiptTransition("dispatched", "bogus"), /unknown receipt state/);
});

test("S2-0102: 版本登记与各模块实际版本一致", () => {
  assert.equal(CONTRACT_VERSIONS.protocol, PROTOCOL_VERSION);
  assert.equal(CONTRACT_VERSIONS.paMessage, PA_SCHEMA_VERSION);
  assert.equal(CONTRACT_VERSIONS.syncCursor, CURSOR_SCHEMA_VERSION);
  // 适配器与 Android 节点各自有协议版本；它们也必须被登记表覆盖，否则跨端没有共同语言。
  assert.equal(CONTRACT_VERSIONS.androidNodeProtocol, ANDROID_NODE_PROTOCOL_VERSION);
  assert.ok(ACP_PROTOCOL_VERSION >= 1);
});

test("S2-0102: 版本握手对不兼容版本返回结构化错误，不静默降级", () => {
  assert.equal(checkContractVersions({}).ok, true);
  assert.equal(checkContractVersions({ protocol: 1, paMessage: 1 }).ok, true);

  const stale = checkContractVersions({ protocol: 0 });
  assert.equal(stale.ok, false);
  assert.equal(stale.mismatches[0].key, "protocol");
  assert.equal(stale.mismatches[0].localVersion, 1);

  const future = checkContractVersions({ paMessage: 2 });
  assert.equal(future.ok, false);
  assert.deepEqual(future.mismatches[0], { key: "paMessage", localVersion: 1, remoteVersion: 2 });

  const bogus = checkContractVersions({ syncCursor: "1" });
  assert.equal(bogus.ok, false);
  assert.equal(bogus.mismatches[0].remoteVersion, "1");
});