/**
 * Canonical PA 消息契约（S2-0101 / S2-0103）：唯一实现。
 *
 * 三套历史写法（core/domain 的 profileId/text/createdAt、sync 的 author/lamport、
 * pa/ 的 canonical）中，只有这里是权威定义：
 *   { schemaVersion, id, paId, sourceNode, role, content, attachments, replyTo, seq, ts, hlc, origin }
 * 排序 = HLC（见 contracts/hlc.mjs），消息 ID/回复/附件语义都在本文件校验。
 *
 * 依赖方向：contracts/ 只依赖 node 内置与同目录 contracts/*；core、pa、sync 都从
 * 这里取形状与校验，不得各自定义（CONTRACT.md §9）。
 */
import { isIdOf, makeId, nowIso } from "./ids.mjs";
import { compareHlc, parseHlc, tsForHlc } from "./hlc.mjs";

export const PA_SCHEMA_VERSION = 1;
export const PA_MESSAGE_ROLES = Object.freeze(["user", "assistant", "system"]);
export const PA_MESSAGE_ORIGINS = Object.freeze(["local", "sync", "migration"]);

/** 确定性消息全序（HLC → sourceNode → id，均码点序）。 */
export function comparePaMessages(a, b) {
  const byHlc = compareHlc(a.hlc, b.hlc);
  if (byHlc !== 0) return byHlc;
  if (a.sourceNode === b.sourceNode) return a.id === b.id ? 0 : a.id < b.id ? -1 : 1;
  return a.sourceNode < b.sourceNode ? -1 : 1;
}

export function validatePaMessage(message) {
  const errors = [];
  if (!message || typeof message !== "object" || Array.isArray(message)) {
    return ["message must be an object"];
  }
  if (!isIdOf(message.id, "pm")) errors.push("id must be a pm_ prefixed ID");
  if (!isIdOf(message.paId, "pa")) errors.push("paId must be a pa_ prefixed ID");
  if (!isIdOf(message.sourceNode, "dev")) errors.push("sourceNode must be a dev_ prefixed ID");
  if (!PA_MESSAGE_ROLES.includes(message.role)) errors.push(`role must be one of ${PA_MESSAGE_ROLES.join(", ")}`);
  if (typeof message.content !== "string") errors.push("content must be a string");
  if (message.role === "user" && typeof message.content === "string" && message.content.trim().length === 0) {
    errors.push("user message content must not be empty");
  }
  if (!Array.isArray(message.attachments)) {
    errors.push("attachments must be an array");
  } else {
    message.attachments.forEach((attachment, index) => {
      if (!attachment || typeof attachment !== "object") {
        errors.push(`attachments[${index}] must be an object`);
        return;
      }
      if (!isIdOf(attachment.artifactId, "art")) errors.push(`attachments[${index}].artifactId must be an art_ ID`);
      if (typeof attachment.name !== "string" || attachment.name.length === 0) {
        errors.push(`attachments[${index}].name is required`);
      }
      if (typeof attachment.mimeType !== "string" || attachment.mimeType.length === 0) {
        errors.push(`attachments[${index}].mimeType is required`);
      }
      if (!Number.isInteger(attachment.size) || attachment.size < 0) {
        errors.push(`attachments[${index}].size must be a non-negative integer`);
      }
    });
  }
  if (message.replyTo !== null && message.replyTo !== undefined) {
    if (!isIdOf(message.replyTo, "pm")) errors.push("replyTo must be null or a pm_ ID");
    if (message.replyTo === message.id) errors.push("replyTo must not reference the message itself");
  }
  if (!Number.isInteger(message.seq) || message.seq < 1) errors.push("seq must be a positive integer");
  if (typeof message.ts !== "string" || Number.isNaN(Date.parse(message.ts))) errors.push("ts must be an ISO timestamp");
  if (typeof message.hlc !== "string") {
    errors.push("hlc is required");
  } else {
    try {
      const hlc = parseHlc(message.hlc);
      if (hlc.node !== message.sourceNode) errors.push("hlc node must equal sourceNode");
    } catch (error) {
      errors.push(error.message);
    }
  }
  if (message.origin !== undefined && !PA_MESSAGE_ORIGINS.includes(message.origin)) {
    errors.push(`origin must be one of ${PA_MESSAGE_ORIGINS.join(", ")}`);
  }
  if (!Number.isInteger(message.schemaVersion) || message.schemaVersion < 1) {
    errors.push("schemaVersion must be a positive integer");
  }
  return errors;
}

export function createPaMessage({
  id,
  paId,
  sourceNode,
  role,
  content,
  attachments = [],
  replyTo = null,
  seq,
  ts,
  hlc,
  origin = "local",
} = {}) {
  const message = {
    schemaVersion: PA_SCHEMA_VERSION,
    id: id ?? makeId("pm"),
    paId,
    sourceNode,
    role,
    content,
    attachments: normalizeAttachments(attachments),
    replyTo: replyTo ?? null,
    seq,
    ts: ts ?? (typeof hlc === "string" ? tsForHlc(hlc) : nowIso()),
    hlc,
    origin,
  };
  const errors = validatePaMessage(message);
  if (errors.length) throw new Error(`invalid PA message: ${errors.join("; ")}`);
  return message;
}

/** 单会话不变量：一段消息序列只能属于同一个 PA。 */
export function assertSinglePaSession(paId, messages) {
  if (!isIdOf(paId, "pa")) throw new Error("assertSinglePaSession requires a pa_ profile ID");
  if (!Array.isArray(messages)) throw new Error("messages must be an array");
  const foreign = messages.filter((message) => message?.paId !== paId);
  if (foreign.length > 0) {
    throw new Error(`PA single-session rule violated: ${foreign.length} message(s) belong to another PA`);
  }
  return true;
}

function normalizeAttachments(attachments) {
  if (!Array.isArray(attachments)) return attachments;
  return attachments.map((attachment) =>
    attachment && typeof attachment === "object" ? normalizeAttachment(attachment) : attachment,
  );
}

function normalizeAttachment(attachment) {
  return {
    artifactId: attachment.artifactId,
    name: attachment.name,
    mimeType: attachment.mimeType ?? "application/octet-stream",
    size: attachment.size ?? 0,
  };
}

export { normalizeAttachments };
