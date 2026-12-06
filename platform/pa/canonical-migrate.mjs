/**
 * 旧数据 → canonical PA 的迁移（S2-0105 / S2-CON-003 / S2-CON-004）。
 *
 * 与 `pa/migration.mjs` 的区别：
 *   - `migration.mjs` 只处理旧 Android `messages.json` 导出（显式 format/version）；
 *   - 本文件处理**任意来源的旧消息数组**：核心投影（profileId/text/createdAt）、
 *     同步日志（author/text/lamport）、以及半迁移数据（部分字段已 canonical）。
 *
 * 三条硬要求（SPEC-S2 §4.3、ACCEPTANCE-S2 S2-CON-003/004）：
 *   1. 迁移后只有一份 canonical 数据，且**始终落在同一个 PA 会话**上；
 *   2. 冲突必须有可审计记录（同 ID 不同正文、同节点同 seq 不同 ID），不能静默挑一个；
 *   3. dry-run 不写库；迁移中断不留半成品；重复执行幂等；可按 migrationId 回滚。
 */
import { mkdirSync, writeFileSync } from "node:fs";
import { randomUUID } from "node:crypto";
import { join } from "node:path";
import { nowIso } from "../contracts/ids.mjs";
import {
  PA_DEFAULT_PROFILE,
  createPaMessage,
  createPaProfile,
  formatHlc,
  legacyIdToMessageId,
  parseHlc,
} from "./schema.mjs";
import { detectLegacyShape, toCanonicalPaMessage } from "../contracts/pa-compat.mjs";
import { canonicalJson, cursorAt, sortPaMessages } from "./merge.mjs";

export const CANONICAL_MIGRATION_FORMAT = "coda.pa.canonical.import";
export const CANONICAL_MIGRATION_VERSION = 1;
export const DEFAULT_MIGRATION_NODE = "dev_legacy_import";

/** 消息 ID 是否已是 canonical 形状（迁移过的数据重复导入时直接沿用）。 */
function isCanonicalId(id) {
  return typeof id === "string" && /^pm_[A-Za-z0-9]{4,}$/.test(id);
}

function physicalOf(message) {
  if (typeof message.hlc === "string") {
    try {
      return parseHlc(message.hlc).physical;
    } catch {
      // 坏 HLC 继续往下走，用墙钟兜底，由校验阶段报告。
    }
  }
  if (Number.isInteger(message.lamport)) return message.lamport;
  const parsed = message.ts ? Date.parse(message.ts) : message.createdAt ? Date.parse(message.createdAt) : NaN;
  return Number.isFinite(parsed) && parsed >= 0 ? parsed : 0;
}

/**
 * 把一批旧消息规范化成 canonical 集合，并给出冲突与游标报告。
 *
 * 纯函数：不读库、不写库，dry-run 与正式迁移共用同一份结果，保证「预览即所得」。
 *
 * @param {object[]} records 旧消息数组（任意上述形状）
 * @param {{paId?: string, sourceNode?: string, defaultRole?: string}} [options]
 */
export function planCanonicalMigration(records, { paId = null, sourceNode = DEFAULT_MIGRATION_NODE, defaultRole = "user" } = {}) {
  if (!Array.isArray(records)) throw new Error("planCanonicalMigration requires an array of records");

  const errors = [];
  const warnings = [];
  const rejected = [];
  const idConflicts = [];
  const shapes = {};
  const byShape = (shape) => {
    shapes[shape] = (shapes[shape] ?? 0) + 1;
  };

  // 第一轮：映射形状 + 补齐 ID/HLC，记录无法映射的记录。
  const mapped = [];
  records.forEach((record, index) => {
    if (!record || typeof record !== "object" || Array.isArray(record)) {
      errors.push(`records[${index}] must be an object`);
      return;
    }
    const shape = detectLegacyShape(record);
    byShape(shape);
    let canonical;
    try {
      canonical = toCanonicalPaMessage(record, { defaultRole, defaultNode: sourceNode });
    } catch (error) {
      rejected.push({ index, id: record.id ?? null, reason: error.message });
      return;
    }
    const message = canonical.message;
    if (!isCanonicalId(message.id)) {
      if (typeof record.id !== "string" || record.id.length === 0) {
        rejected.push({ index, id: null, reason: "missing legacy id" });
        return;
      }
      // 非 UUID 旧 ID 也能稳定映射（migration.mjs 用同一规则）。
      message.id = legacyIdToMessageId(record.id, message.sourceNode ?? sourceNode);
    }
    mapped.push({ index, legacy: record, message, shape });
  });

  // 第二轮：同一 PA 会话 + 逐节点单调 HLC（同一毫秒用 counter 递增，保证唯一且全序稳定）。
  // 缺 paId 的旧记录优先并入唯一显式会话，而不是另起一个默认会话。
  const explicitSessions = new Set(mapped.map((item) => item.message.paId).filter((id) => typeof id === "string" && id.length > 0));
  const fallbackSession = paId ?? (explicitSessions.size === 1 ? [...explicitSessions][0] : PA_DEFAULT_PROFILE.id);
  const sessionIds = new Set();
  for (const item of mapped) {
    const resolved = item.message.paId ?? fallbackSession;
    item.message.paId = resolved;
    sessionIds.add(resolved);
  }
  if (sessionIds.size > 1) {
    errors.push(`records span ${sessionIds.size} PA sessions (${[...sessionIds].sort().join(", ")}); canonical 只允许一个 PA 会话`);
  }

  const lastByNode = new Map();
  const messages = [];
  for (const item of mapped) {
    const message = item.message;
    const node = message.sourceNode ?? sourceNode;
    const physical = physicalOf({ ...item.legacy, ...message });
    const previous = lastByNode.get(node);
    let counter = 0;
    let resolvedPhysical = physical;
    if (previous !== undefined) {
      if (physical > previous.physical) {
        counter = 0;
      } else if (physical === previous.physical) {
        counter = previous.counter + 1;
      } else {
        // 旧数据里时间可能回退：物理时间不可回退，否则全序与游标会倒退。
        resolvedPhysical = previous.physical;
        counter = previous.counter + 1;
        warnings.push(`records[${item.index}] 物理时间回退（${physical} < ${previous.physical}），已归一到不倒退的 HLC`);
      }
    }
    if (counter > 999_999) {
      resolvedPhysical = previous.physical + 1;
      counter = 0;
    }
    lastByNode.set(node, { physical: resolvedPhysical, counter });
    message.hlc = formatHlc({ physical: resolvedPhysical, counter, nodeId: node });
    message.seq = Number.isInteger(message.seq) ? message.seq : 1;
    messages.push({ ...message, legacyIndex: item.index, legacyShape: item.shape });
  }

  // 第三轮：冲突与重复（重复导入时这些 ID 已在库里，由 store 侧按 ID 幂等）。
  const byId = new Map();
  for (const message of messages) {
    const previous = byId.get(message.id);
    if (!previous) {
      byId.set(message.id, message);
      continue;
    }
    const same = canonicalJson(stripMeta(previous)) === canonicalJson(stripMeta(message));
    if (same) {
      warnings.push(`duplicate id ${message.id}（内容相同，按一条处理）`);
      continue;
    }
    const keep = chooseCanonicalWinner(previous, message);
    idConflicts.push({ id: message.id, kept: keep.id, dropped: keep === previous ? message.legacyIndex : previous.legacyIndex });
    byId.set(message.id, keep);
  }
  const unique = [...byId.values()];

  const byNodeSeq = new Map();
  for (const message of unique) {
    const key = `${message.sourceNode}:${message.seq}`;
    if (!byNodeSeq.has(key)) byNodeSeq.set(key, []);
    byNodeSeq.get(key).push(message.id);
  }
  const seqConflicts = [...byNodeSeq.entries()]
    .filter(([, ids]) => ids.length > 1)
    .map(([key, ids]) => {
      const [node, seq] = key.split(":");
      return { sourceNode: node, seq: Number(seq), ids: ids.sort() };
    })
    .sort((a, b) => (a.sourceNode === b.sourceNode ? a.seq - b.seq : a.sourceNode < b.sourceNode ? -1 : 1));

  const ordered = sortPaMessages(unique);
  const cursor = cursorAt(ordered);
  const orphans = ordered
    .filter((message) => message.replyTo && !byId.has(message.replyTo))
    .map((message) => ({ id: message.id, replyTo: message.replyTo }));

  return {
    ok: errors.length === 0,
    errors,
    warnings,
    rejected,
    shapes,
    messages: ordered.map(stripMeta),
    counts: {
      input: records.length,
      accepted: ordered.length,
      rejected: rejected.length,
      duplicates: records.length - mapped.length - rejected.length + (messages.length - unique.length),
    },
    conflicts: { idConflicts, seqConflicts, orphans },
    cursor,
    paId: sessionIds.size === 1 ? [...sessionIds][0] : null,
  };
}

function stripMeta(message) {
  const { legacyIndex, legacyShape, ...rest } = message;
  return rest;
}

/** 同 ID 不同内容时取规范化 JSON 较小者：与 mergePaMessages 的胜者规则一致。 */
function chooseCanonicalWinner(left, right) {
  return canonicalJson(stripMeta(left)) <= canonicalJson(stripMeta(right)) ? left : right;
}

/** dry-run：只报告，不写库、不建目录。 */
export function dryRunCanonicalMigration(records, options = {}) {
  const plan = planCanonicalMigration(records, options);
  return {
    ok: plan.ok,
    phase: "dry-run",
    report: {
      format: CANONICAL_MIGRATION_FORMAT,
      version: CANONICAL_MIGRATION_VERSION,
      counts: plan.counts,
      shapes: plan.shapes,
      conflicts: plan.conflicts,
      cursor: plan.cursor,
      paId: plan.paId,
      errors: plan.errors,
      warnings: plan.warnings,
      rejected: plan.rejected,
      preview: plan.messages.slice(0, 10).map((message) => ({
        id: message.id,
        seq: message.seq,
        role: message.role,
        hlc: message.hlc,
        replyTo: message.replyTo,
      })),
    },
  };
}

/**
 * 正式迁移：单事务写入 + 本地备份 + migration 记录；中断时整批回滚并标 failed 可重试。
 */
export function importCanonicalMigration(
  records,
  { store, dataDir = null, paId = null, sourceNode = DEFAULT_MIGRATION_NODE, defaultRole = "user", now = nowIso } = {},
) {
  if (!store) throw new Error("importCanonicalMigration requires a PA store");
  const plan = planCanonicalMigration(records, { paId, sourceNode, defaultRole });
  if (!plan.ok) return { ok: false, phase: "validation", report: { ...plan, phase: "validation" } };

  const migrationId = randomUUID();
  const at = now();
  let backupPath = null;
  if (dataDir) {
    const backupDir = join(dataDir, "migrations");
    mkdirSync(backupDir, { recursive: true });
    backupPath = join(backupDir, `canonical-${migrationId}.backup.json`);
    writeFileSync(
      backupPath,
      JSON.stringify(
        {
          format: "coda.pa.migration.backup",
          version: 1,
          migrationId,
          at,
          profile: store.getProfile(),
          messages: store.listMessages(),
        },
        null,
        2,
      ),
    );
  }

  const profileBefore = store.getProfile();
  const profileAfter = ensureSingleSessionProfile(store, plan, profileBefore, at);
  const baseRecord = {
    id: migrationId,
    at,
    status: "applying",
    format: CANONICAL_MIGRATION_FORMAT,
    version: CANONICAL_MIGRATION_VERSION,
    sourceNode,
    counts: plan.counts,
    insertedIds: [],
    profileBefore,
    profileAfter,
    cursorBefore: store.metaGet("pa.cursor"),
    cursorAfter: plan.cursor,
    conflicts: plan.conflicts,
    backupPath,
    warnings: plan.warnings,
    errors: [],
  };
  store.insertMigration(baseRecord);

  try {
    const applied = store.transaction(() => {
      const insertedIds = [];
      for (const message of plan.messages) {
        if (store.insertMessage(message)) insertedIds.push(message.id);
      }
      if (profileAfter) store.saveProfile(profileAfter);
      if (plan.cursor) store.metaSet("pa.cursor", plan.cursor);
      const record = store.updateMigration(migrationId, {
        status: "applied",
        appliedAt: now(),
        insertedIds,
        cursorAfter: plan.cursor,
        profileAfter,
      });
      return { insertedIds, record };
    });
    return {
      ok: true,
      phase: "applied",
      migrationId,
      status: "applied",
      inserted: applied.insertedIds.length,
      skipped: plan.messages.length - applied.insertedIds.length,
      cursor: plan.cursor,
      backupPath,
      report: { ...plan, insertedIds: applied.insertedIds },
    };
  } catch (error) {
    let record = null;
    try {
      record = store.updateMigration(migrationId, { status: "failed", failedAt: now(), error: error.message });
    } catch {
      record = { ...baseRecord, status: "failed", error: error.message };
    }
    return { ok: false, phase: "failed", migrationId, status: "failed", recoverable: true, error: error.message, backupPath, record };
  }
}

/** 保证迁移后只有一个 PA 会话：库内已有资料就沿用它的 id，否则新建。 */
function ensureSingleSessionProfile(store, plan, profileBefore, at) {
  if (profileBefore) return null;
  return createPaProfile({ ...PA_DEFAULT_PROFILE, id: plan.paId ?? PA_DEFAULT_PROFILE.id, createdAt: at, updatedAt: at });
}

/**
 * 按 migrationId 回滚：删掉本次插入的消息、恢复游标；迁移之后写入的消息保留，
 * 但若它们 replyTo 被删的消息，作为 orphan 明确报出来（不静默改引用）。
 */
export function rollbackCanonicalMigration({ store, migrationId, now = nowIso } = {}) {
  if (!store) throw new Error("rollbackCanonicalMigration requires a PA store");
  if (typeof migrationId !== "string" || migrationId.length === 0) {
    throw new Error("rollbackCanonicalMigration requires migrationId");
  }
  const record = store.getMigration(migrationId);
  if (!record) return { ok: false, phase: "lookup", error: `migration not found: ${migrationId}` };
  if (record.status === "rolled_back") {
    return { ok: true, phase: "rollback", status: "rolled_back", alreadyRolledBack: true, migrationId };
  }
  if (record.status !== "applied") {
    return { ok: false, phase: "status", migrationId, status: record.status, error: `migration is ${record.status}, only applied migrations can be rolled back` };
  }

  const insertedIds = Array.isArray(record.insertedIds) ? record.insertedIds : [];
  const insertedSet = new Set(insertedIds);
  const orphans = store
    .listMessages()
    .filter((message) => !insertedSet.has(message.id) && message.replyTo && insertedSet.has(message.replyTo))
    .map((message) => message.id);

  const result = store.transaction(() => {
    const removed = store.deleteMessages(insertedIds);
    if (record.cursorBefore === null || record.cursorBefore === undefined) store.metaSet("pa.cursor", "");
    else store.metaSet("pa.cursor", record.cursorBefore);
    const next = store.updateMigration(migrationId, {
      status: "rolled_back",
      rolledBackAt: now(),
      removedIds: removed,
      orphanedIds: orphans,
    });
    return { removed, next };
  });

  return {
    ok: true,
    phase: "rollback",
    status: "rolled_back",
    migrationId,
    removed: result.removed,
    orphans,
    warning: orphans.length > 0 ? "迁移之后写入的消息引用了被回滚的消息，已作为 orphan 报告" : null,
  };
}

export function listCanonicalMigrations({ store } = {}) {
  if (!store) throw new Error("listCanonicalMigrations requires a PA store");
  return store
    .listMigrations()
    .filter((record) => record.format === CANONICAL_MIGRATION_FORMAT)
    .map((record) => ({
      id: record.id,
      at: record.at,
      status: record.status,
      counts: record.counts ?? null,
      conflicts: record.conflicts ?? null,
      cursor: record.cursorAfter ?? null,
    }));
}

export function canonicalMigrationStatus({ store, migrationId } = {}) {
  if (!store) throw new Error("canonicalMigrationStatus requires a PA store");
  const record = store.getMigration(migrationId);
  if (!record) return null;
  return {
    id: record.id,
    status: record.status,
    format: record.format,
    counts: record.counts ?? null,
    conflicts: record.conflicts ?? null,
    cursor: record.cursorAfter ?? null,
  };
}

// createPaMessage 供调用方在测试中构造 canonical 记录，保持导出面稳定。
export { createPaMessage };
