/**
 * PA 资料与单会话消息 schema（SPEC 10 / 13.1，PA-101）。
 *
 * 设计约束：
 * - PA 独立于 Coding Agent：这里没有 Session/Turn/AgentInstance 字段，也不引用适配器。
 * - 单用户、单会话：一个 PAProfile 对应一条连续会话；PAMessage 用 paId 归属，不另建会话表。
 * - 跨端：每条消息都有全局 ID、来源节点、混合逻辑时钟（HLC）和 replyTo。
 *
 * 确定性排序规则（v1，跨端一致）：
 *   1. HLC 物理毫秒（15 位十进制，左补零）
 *   2. HLC 计数器（6 位十进制，左补零）
 *   3. HLC 节点 ID（码点序，不是 localeCompare）
 *   4. 消息 ID（码点序）
 * 因为 HLC 节点必须等于 sourceNode（校验强制），上述顺序对同一消息集合是唯一的，
 * 不依赖输入顺序、本机时钟或操作系统 locale。
 */
import { makeId, isIdOf, nowIso } from "../contracts/ids.mjs";
// S2-0101/0103：canonical PA 消息形状与校验唯一定义在 contracts/pa.mjs，这里原样再导出。
import {
  PA_MESSAGE_ORIGINS as CANONICAL_PA_MESSAGE_ORIGINS,
  PA_SCHEMA_VERSION as CANONICAL_PA_SCHEMA_VERSION,
  assertSinglePaSession as canonicalAssertSinglePaSession,
} from "../contracts/pa.mjs";

export {
  PA_MESSAGE_ORIGINS,
  PA_SCHEMA_VERSION,
  assertSinglePaSession,
  comparePaMessages,
  createPaMessage,
  normalizeAttachments,
  validatePaMessage,
} from "../contracts/pa.mjs";
// S2-0101：HLC 与码点序比较只有一份实现，位于 contracts/hlc.mjs。
// pa/ 从这里再导出，保持既有公开 API；不得在 pa/ 内另写一套。
import {
  HLC_MAX_COUNTER,
  HLC_MAX_PHYSICAL,
  HLC_PATTERN,
  compareHlc,
  compareStrings,
  createHybridClock,
  formatHlc,
  parseHlc,
  tsForHlc,
} from "../contracts/hlc.mjs";

export {
  HLC_MAX_COUNTER,
  HLC_MAX_PHYSICAL,
  HLC_PATTERN,
  compareHlc,
  compareStrings,
  createHybridClock,
  formatHlc,
  parseHlc,
  tsForHlc,
};

const PA_SCHEMA_VERSION = CANONICAL_PA_SCHEMA_VERSION;

/** 单会话规则：同一 PAProfile 只有一条连续会话，消息只允许属于该 paId。 */
export const PA_SINGLE_SESSION = true;

// PA_MESSAGE_ROLES 是 pa/ 自己的枚举，canonical 里也有同名常量；这里以 canonical 为准再导出，
// 避免两处取值漂移。
export { PA_MESSAGE_ROLES } from "../contracts/pa.mjs";

/** 旧 Android CodaBotProfile 的默认值（app/src/main/java/com/coda/mobileui/personal）。 */
export const PA_DEFAULT_PROFILE = Object.freeze({
  name: "麦麦",
  avatarSkinId: "clawd",
  avatarUri: "",
  persona: "温和、真诚、有分寸，以自然的方式陪我聊天。",
  systemPrompt: "",
  userName: "你",
  userAbout: "",
  plannerProviderId: "",
  plannerModel: "",
  replyProviderId: "",
  replyModel: "",
  bubbleStyle: 0,
  petAnimation: true,
});

const SECRET_KEY_PATTERN = /(api[_-]?key|secret|token|password|credential|authorization|cookie)/i;
const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export function isUuid(value) {
  return typeof value === "string" && UUID_PATTERN.test(value);
}

/** 事务性 ID 映射：旧 Android UUID 直接复用，非 UUID 用确定性哈希。 */
export function legacyIdToMessageId(legacyId, sourceNode) {
  if (typeof legacyId !== "string" || legacyId.length === 0) {
    throw new Error("legacy message id must be a non-empty string");
  }
  if (isUuid(legacyId)) return makeId("pm", legacyId);
  // makeId 只接受 UUID；非 UUID 的旧 ID（例如 "local-1"）用稳定哈希映射。
  return `pm_${createStableHash(`${sourceNode}:${legacyId}`)}`;
}

/** 32 位十六进制稳定哈希，仅用于 ID 映射，不作为安全摘要。 */
function createStableHash(text) {
  // 轻量 FNV-1a 变体 + 两轮混合，避免为了一个 ID 引入 node:crypto 的异步/平台差异。
  let h1 = 0x811c9dc5;
  let h2 = 0x1000193;
  for (let i = 0; i < text.length; i += 1) {
    const code = text.charCodeAt(i);
    h1 = Math.imul(h1 ^ code, 0x01000193) >>> 0;
    h2 = Math.imul(h2 + code + i, 0x85ebca6b) >>> 0;
  }
  return (h1.toString(16).padStart(8, "0") + h2.toString(16).padStart(8, "0")).padEnd(32, "0").slice(0, 32);
}

export function validatePaProfile(profile) {
  const errors = [];
  if (!profile || typeof profile !== "object" || Array.isArray(profile)) {
    return ["profile must be an object"];
  }
  if (!isIdOf(profile.id, "pa")) errors.push("id must be a pa_ prefixed ID");
  if (typeof profile.name !== "string" || profile.name.trim().length === 0) errors.push("name is required");
  if (typeof profile.userName !== "string" || profile.userName.trim().length === 0) errors.push("userName is required");
  for (const key of [
    "avatarSkinId",
    "avatarUri",
    "persona",
    "systemPrompt",
    "userAbout",
    "plannerProviderId",
    "plannerModel",
    "replyProviderId",
    "replyModel",
  ]) {
    if (typeof profile[key] !== "string") errors.push(`${key} must be a string`);
  }
  if (!Number.isInteger(profile.bubbleStyle) || profile.bubbleStyle < 0) errors.push("bubbleStyle must be a non-negative integer");
  if (typeof profile.petAnimation !== "boolean") errors.push("petAnimation must be a boolean");
  if (!Number.isInteger(profile.schemaVersion) || profile.schemaVersion < 1) errors.push("schemaVersion must be a positive integer");
  if (typeof profile.createdAt !== "string" || Number.isNaN(Date.parse(profile.createdAt))) errors.push("createdAt must be an ISO timestamp");
  if (typeof profile.updatedAt !== "string" || Number.isNaN(Date.parse(profile.updatedAt))) errors.push("updatedAt must be an ISO timestamp");
  for (const key of Object.keys(profile)) {
    if (SECRET_KEY_PATTERN.test(key)) {
      errors.push(`profile must not contain secrets (${key}); keep credentials in platform secure storage`);
    }
  }
  return errors;
}

export function createPaProfile(overrides = {}) {
  const now = overrides.createdAt ?? nowIso();
  const profile = {
    ...PA_DEFAULT_PROFILE,
    ...overrides,
    id: overrides.id ?? makeId("pa"),
    schemaVersion: PA_SCHEMA_VERSION,
    createdAt: now,
    updatedAt: overrides.updatedAt ?? now,
  };
  const errors = validatePaProfile(profile);
  if (errors.length) throw new Error(`invalid PA profile: ${errors.join("; ")}`);
  return profile;
}



