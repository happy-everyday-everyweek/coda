/**
 * PA 兼容映射（S2-0103）：三套历史数据结构 → 唯一 canonical 契约。
 *
 * 背景：第一阶段同时存在三种 PA 消息写法，导致「本地合并正确 ≠ 跨端可互操作」：
 *   1. `pa/schema.mjs`（canonical）：`paId / sourceNode / seq / role / content / attachments / ts / hlc / replyTo`
 *   2. `core/domain.mjs`（旧核心投影）：`profileId / sourceNodeId / text / createdAt`（无 role/hlc）
 *   3. `sync/cursors.mjs`（旧同步日志）：`author / text / lamport`
 *
 * 本文件是三者之间**唯一**的映射表；任何模块不得再各自定义字段或排序规则。
 * 映射到 canonical 时补默认值并给出 `legacy` 标记，调用方据此打「过期格式」告警，
 * 而不是继续读写旧形状（SPEC-S2 §4.3、CONTRACT.md §9）。
 */
import { formatHlc, parseHlc } from "../pa/schema.mjs";

/** 旧字段 → canonical 字段。 */
export const LEGACY_FIELD_MAP = Object.freeze({
  // core/domain.mjs 旧投影
  profileId: "paId",
  sourceNodeId: "sourceNode",
  text: "content",
  createdAt: "ts",
  // sync/cursors.mjs 旧日志
  author: "sourceNode",
  lamport: "hlc",
});

/** 哪些字段组合被判定为旧格式。 */
export function detectLegacyShape(message) {
  if (!message || typeof message !== "object") return "unknown";
  if ("profileId" in message || "sourceNodeId" in message) return "core";
  if ("author" in message || "lamport" in message) return "sync";
  if ("paId" in message && "sourceNode" in message) return "canonical";
  return "unknown";
}

/**
 * 把一条旧格式 PA 消息映射成 canonical 形状。
 *
 * @param {object} message
 * @param {{defaultRole?: string, defaultNode?: string}} [opts]
 * @returns {{message: object, legacy: string}}
 */
export function toCanonicalPaMessage(message, { defaultRole = "user", defaultNode = "dev_unknown" } = {}) {
  if (!message || typeof message !== "object") throw new Error("PA message must be an object");
  const shape = detectLegacyShape(message);

  const sourceNode = message.sourceNode ?? message.sourceNodeId ?? message.author ?? defaultNode;
  const content = message.content ?? message.text ?? "";
  const seq = Number.isInteger(message.seq) ? message.seq : 1;
  const role = message.role ?? defaultRole;

  // HLC：canonical 已有则沿用；旧 lamport 用 formatHlc 归一（lamport 当作 physical）；
  // 只有墙钟时用 createdAt 的毫秒；都没有则 0。这样旧数据也能进入同一全序。
  let hlc = message.hlc;
  if (typeof hlc !== "string") {
    if (Number.isInteger(message.lamport)) {
      hlc = formatHlc({ physical: message.lamport, counter: 0, nodeId: sourceNode });
    } else {
      const physical = message.ts ? Date.parse(message.ts) : message.createdAt ? Date.parse(message.createdAt) : 0;
      hlc = formatHlc({ physical: Number.isFinite(physical) && physical >= 0 ? physical : 0, counter: 0, nodeId: sourceNode });
    }
  }

  const ts = message.ts ?? message.createdAt ?? (typeof hlc === "string" ? new Date(parseHlcSafe(hlc)).toISOString() : null);

  return {
    legacy: shape,
    message: {
      schemaVersion: message.schemaVersion ?? 1,
      id: message.id,
      paId: message.paId ?? message.profileId,
      sourceNode,
      role,
      content,
      attachments: Array.isArray(message.attachments) ? message.attachments : [],
      replyTo: message.replyTo ?? null,
      seq,
      ts,
      hlc,
      origin: message.origin ?? "migration",
    },
  };
}

/** HLC → 毫秒；格式非法时按 0（映射不因坏数据抛错，交给校验报错）。 */
function parseHlcSafe(hlc) {
  try {
    return parseHlc(hlc).physical;
  } catch {
    return 0;
  }
}

/**
 * 打一次「旧格式」告警（每个来源只提示一次，避免刷屏）。
 */
export function createLegacyWarner(log = (msg) => console.warn(msg)) {
  const seen = new Set();
  return function warnLegacy(shape, context = "") {
    if (shape === "canonical" || seen.has(shape)) return false;
    seen.add(shape);
    log(`[pa-compat] 检测到旧 PA 消息格式 "${shape}"${context ? `（${context}）` : ""}；已按 canonical 契约映射，请迁移到 pa/schema.mjs 形状。`);
    return true;
  };
}
