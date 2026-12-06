#!/usr/bin/env node
/**
 * 生成 canonical PA golden fixtures（S2-0104）。
 *
 * 基准只有一处：`pa/schema.mjs` 的全序与 `pa/merge.mjs` 的合并规则。
 * 这里把若干「容易分歧」的场景跑一遍，把输入与期望输出钉成 JSON，
 * 供 Node（test/pa/golden.test.mjs）与 Rust（crates/pa-contract/tests/golden.rs）分别执行。
 * 两个实现输出必须与 fixture 逐字节一致，否则 S2-CON-001/002 不成立。
 *
 * 用法：node tools/pa-golden.mjs [--check]
 */
import { readFileSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

import { mergePaMessages } from "../pa/merge.mjs";
import { createPaMessage, createPaProfile, formatHlc } from "../pa/schema.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const outFile = join(here, "..", "fixtures", "pa-golden", "golden.json");

const PROFILE_ID = "pa_00000000000000000000000000000001";
const FIXED_MS = 1_700_000_000_000;

function hlc(node, physical, counter = 0) {
  return formatHlc({ physical, counter, nodeId: node });
}

/** 用 canonical 工厂造一条消息，保证 fixture 自身合法。 */
function msg({ id, node = "dev_a", seq, physical, counter = 0, role = "user", content, replyTo = null, attachments = [], origin = "local" }) {
  return createPaMessage({
    id,
    paId: PROFILE_ID,
    sourceNode: node,
    role,
    content,
    attachments,
    replyTo,
    seq,
    hlc: hlc(node, FIXED_MS + physical, counter),
    origin,
  });
}

/** 只保留跨实现必须一致的字段（其它字段由各端工厂补默认值）。 */
function project(message) {
  return {
    id: message.id,
    hlc: message.hlc,
    seq: message.seq,
    sourceNode: message.sourceNode,
    role: message.role,
    content: message.content,
    replyTo: message.replyTo,
    attachments: message.attachments.map((a) => ({
      artifactId: a.artifactId,
      name: a.name,
      mimeType: a.mimeType,
      size: a.size,
    })),
  };
}

function scenario(name, { local, incoming }) {
  // 两种输入顺序必须得到同一结果：这是「不依赖到达顺序」的硬要求。
  const forward = mergePaMessages({ local, incoming });
  const reverse = mergePaMessages({ local: incoming, incoming: local });
  const forwardIds = forward.view.map((m) => m.id);
  const reverseIds = reverse.view.map((m) => m.id);
  if (JSON.stringify(forwardIds) !== JSON.stringify(reverseIds)) {
    throw new Error(`scenario ${name}: order-dependent result ${forwardIds} vs ${reverseIds}`);
  }
  return {
    name,
    local: local.map(project),
    incoming: incoming.map(project),
    expect: {
      order: forwardIds,
      view: forward.view.map((m) => ({
        id: m.id,
        replyTo: m.replyTo,
        replyToResolved: m.replyToResolved,
        replyToMissing: m.replyToMissing,
      })),
      added: forward.added,
      duplicates: forward.duplicates,
      nextCursor: forward.nextCursor,
      seqConflicts: forward.seqConflicts,
      idConflicts: forward.idConflicts.map((c) => ({ id: c.id, kept: c.kept })),
      orphans: forward.orphans,
      rejectedIds: forward.rejected.map((r) => r.id),
    },
  };
}

const scenarios = [];

// 1) 两端并发 + reply_to + 乱序。
scenarios.push(
  scenario("interleave-reply", {
    local: [
      msg({ id: "pm_a1", node: "dev_a", seq: 1, physical: 1000, content: "a1" }),
      msg({ id: "pm_a2", node: "dev_a", seq: 2, physical: 3000, role: "assistant", content: "a2" }),
    ],
    incoming: [
      msg({ id: "pm_b1", node: "dev_b", seq: 1, physical: 2000, role: "assistant", content: "b1", replyTo: "pm_a1" }),
      msg({ id: "pm_b2", node: "dev_b", seq: 2, physical: 4000, role: "assistant", content: "b2" }),
    ],
  }),
);

// 2) 同一 HLC 物理毫秒、不同计数器与节点，验证 tie-break。
scenarios.push(
  scenario("hlc-tiebreak", {
    local: [msg({ id: "pm_c1", node: "dev_a", seq: 1, physical: 5000, counter: 0, content: "c1" })],
    incoming: [
      msg({ id: "pm_c2", node: "dev_b", seq: 1, physical: 5000, counter: 0, content: "c2" }),
      msg({ id: "pm_c3", node: "dev_a", seq: 2, physical: 5000, counter: 1, content: "c3" }),
    ],
  }),
);

// 3) 重复与幂等：incoming 与 local 有重叠。
scenarios.push(
  scenario("duplicate-idempotent", {
    local: [msg({ id: "pm_d1", node: "dev_a", seq: 1, physical: 100, content: "d1" })],
    incoming: [
      msg({ id: "pm_d1", node: "dev_a", seq: 1, physical: 100, content: "d1" }),
      msg({ id: "pm_d2", node: "dev_b", seq: 1, physical: 200, role: "assistant", content: "d2" }),
    ],
  }),
);

// 4) 孤儿 reply_to：指向不存在消息，保留消息并标记 orphan。
scenarios.push(
  scenario("orphan-reply", {
    local: [],
    incoming: [msg({ id: "pm_e1", node: "dev_a", seq: 1, physical: 100, role: "assistant", content: "e1", replyTo: "pm_missing" })],
  }),
);

// 5) 附件引用：跨端必须原样保留 artifactId/name/mimeType/size。
scenarios.push(
  scenario("attachments", {
    local: [],
    incoming: [
      msg({
        id: "pm_f1",
        node: "dev_a",
        seq: 1,
        physical: 100,
        content: "see attached",
        attachments: [
          { artifactId: "art_00000000000000000000000000000001", name: "note.txt", mimeType: "text/plain", size: 12 },
        ],
      }),
    ],
  }),
);

// 6) 来源节点序号冲突：同节点同 seq 不同 ID，全部保留并报告冲突。
scenarios.push(
  scenario("seq-conflict", {
    local: [msg({ id: "pm_g1", node: "dev_a", seq: 1, physical: 100, content: "g1" })],
    incoming: [msg({ id: "pm_g2", node: "dev_a", seq: 1, physical: 200, content: "g2" })],
  }),
);

const document = {
  schemaVersion: 1,
  profileId: PROFILE_ID,
  fixedMs: FIXED_MS,
  note: "由 tools/pa-golden.mjs 生成；基准是 pa/schema.mjs + pa/merge.mjs，Node 与 Rust 必须逐字段一致。",
  scenarios,
};

const serialized = `${JSON.stringify(document, null, 2)}\n`;

if (process.argv.includes("--check")) {
  // Windows runner 上 git 默认按 core.autocrlf 检出为 CRLF；比较前统一成 LF，
  // 否则同一份文件在 Windows 上会误报「不一致」。
  const current = readFileSync(outFile, "utf8").replace(/\r\n/g, "\n");
  if (current !== serialized) {
    console.error("PA golden fixtures 与生成规则不一致，请运行 node tools/pa-golden.mjs 重新生成");
    process.exit(1);
  }
  console.log("PA golden fixtures 一致");
} else {
  writeFileSync(outFile, serialized);
  console.log(`已写入 ${outFile}（${scenarios.length} 个场景）`);
}
