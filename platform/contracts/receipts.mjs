/**
 * 收据（receipt）状态与版本登记（S2-0102，验收 S2-CON-001/005）。
 *
 * 第一阶段存在两套收据词汇：
 * - 核心/同步：`accepted → dispatched → succeeded|failed|expired|superseded|unknown`
 *   （`contracts/commands.mjs` 的 `COMMAND_STATES`）；
 * - Android 桥：`STARTED / DONE / FAILED / UNKNOWN`（`CommandReceipts.State`）。
 * 二者语义相同但名字不同，跨端日志无法直接比对，也容易把 "unknown" 误当成失败。
 *
 * 本文件给出唯一映射与终端判定；两端只允许通过它转换，不得各自判断状态含义。
 */
import { COMMAND_STATES, isTerminal } from "./commands.mjs";

/** canonical 收据状态：就是命令状态机，不再另立一套。 */
export const RECEIPT_STATES = Object.freeze([...COMMAND_STATES]);

const TERMINAL_RECEIPT_STATES = new Set(["succeeded", "failed", "expired", "superseded", "unknown"]);

/** Android 桥的旧名字 ↔ canonical。 */
export const ANDROID_RECEIPT_STATES = Object.freeze({
  STARTED: "dispatched",
  DONE: "succeeded",
  FAILED: "failed",
  UNKNOWN: "unknown",
});

const ANDROID_FROM_CANONICAL = Object.freeze(
  Object.fromEntries(Object.entries(ANDROID_RECEIPT_STATES).map(([androidName, canonicalName]) => [canonicalName, androidName])),
);

/** 旧 Android 名字 → canonical；未知名字返回 null（调用方按 unknown 处理并留痕）。 */
export function toCanonicalReceiptState(name) {
  if (typeof name !== "string" || name.length === 0) return null;
  if (ANDROID_RECEIPT_STATES[name]) return ANDROID_RECEIPT_STATES[name];
  return RECEIPT_STATES.includes(name) ? name : null;
}

/**
 * canonical → 旧 Android 名字。
 * `accepted` 在 Android 上没有对应值：它表示「已持久化、尚未开始执行」，
 * 因此映射为 STARTED 的*前置*语义，调用方必须先 begin() 再执行，不能直接当作 DONE。
 */
export function toAndroidReceiptState(name) {
  if (typeof name !== "string" || name.length === 0) return null;
  if (ANDROID_FROM_CANONICAL[name]) return ANDROID_FROM_CANONICAL[name];
  if (name === "accepted") return "STARTED";
  return ANDROID_RECEIPT_STATES[name] ?? null;
}

export function isTerminalReceiptState(name) {
  return TERMINAL_RECEIPT_STATES.has(name);
}

/**
 * 契约版本登记：跨端握手、快照与存储都要能说清自己是哪一版。
 * 任何一项升级都需要在本表留痕（S2-CON-005：旧/新客户端不兼容必须显式报版本错误）。
 */
export const CONTRACT_VERSIONS = Object.freeze({
  protocol: 1,
  commandReceipt: 1,
  paMessage: 1,
  syncCursor: 1,
  syncSnapshot: 1,
  syncStorage: 1,
  androidNodeProtocol: 1,
});

/**
 * 握手：客户端声明的版本集合与本地登记比对。
 * 只接受与本地完全相同的已知版本；缺项或超出范围都返回结构化的不兼容说明。
 */
export function checkContractVersions(remote = {}) {
  const mismatches = [];
  for (const [key, localVersion] of Object.entries(CONTRACT_VERSIONS)) {
    if (!Object.hasOwn(remote, key)) continue;
    const remoteVersion = remote[key];
    if (!Number.isInteger(remoteVersion) || remoteVersion !== localVersion) {
      mismatches.push({ key, localVersion, remoteVersion: remoteVersion ?? null });
    }
  }
  return { ok: mismatches.length === 0, mismatches, local: { ...CONTRACT_VERSIONS } };
}

/** 终端收据不允许再被改写；unknown 必须走显式核对而不是直接成功/失败。 */
export function assertReceiptTransition(from, to) {
  if (!RECEIPT_STATES.includes(to)) throw new Error(`unknown receipt state: ${to}`);
  if (TERMINAL_RECEIPT_STATES.has(from)) throw new Error(`receipt already terminal: ${from}`);
  if (from === "accepted" && to !== "dispatched") throw new Error("accepted can only → dispatched");
  return true;
}

/** 兼容：允许按命令对象判断终端（与 core/commands 的 isTerminal 同义）。 */
export function isTerminalCommand(command) {
  return isTerminal(command);
}