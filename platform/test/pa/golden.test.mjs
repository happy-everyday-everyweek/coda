/**
 * S2-0104：canonical PA golden fixtures（Node 侧）。
 *
 * 基准是 pa/schema.mjs + pa/merge.mjs；fixtures/pa-golden/golden.json 由
 * tools/pa-golden.mjs 生成。Rust 侧（crates/pa-contract）执行同一份 fixture，
 * 两端输出必须完全一致，否则 S2-CON-001/002 不成立。
 */
import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

import { mergePaMessages } from "../../pa/merge.mjs";
import { createPaMessage } from "../../pa/schema.mjs";

const here = dirname(fileURLToPath(import.meta.url));
const golden = JSON.parse(readFileSync(join(here, "..", "..", "fixtures", "pa-golden", "golden.json"), "utf8"));

/** fixture 里的消息已是合法字段，这里只补 schemaVersion（工厂会补）。 */
function toMessage(entry) {
  return createPaMessage({ ...entry, paId: golden.profileId, ts: undefined, hlc: entry.hlc, origin: "local" });
}

for (const scenario of golden.scenarios) {
  test(`S2-0104 golden: ${scenario.name}`, () => {
    const local = scenario.local.map(toMessage);
    const incoming = scenario.incoming.map(toMessage);
    const result = mergePaMessages({ local, incoming });

    assert.deepEqual(result.view.map((m) => m.id), scenario.expect.order, "确定性全序与 fixture 不一致");
    assert.deepEqual(
      result.view.map((m) => ({
        id: m.id,
        replyTo: m.replyTo,
        replyToResolved: m.replyToResolved,
        replyToMissing: m.replyToMissing,
      })),
      scenario.expect.view,
      "replyTo 关系解析不一致",
    );
    assert.equal(result.added, scenario.expect.added);
    assert.equal(result.duplicates, scenario.expect.duplicates);
    assert.equal(result.nextCursor, scenario.expect.nextCursor);
    assert.deepEqual(
      result.idConflicts.map((c) => ({ id: c.id, kept: c.kept })),
      scenario.expect.idConflicts,
    );
    assert.deepEqual(result.orphans, scenario.expect.orphans);
    assert.deepEqual(result.rejected.map((r) => r.id), scenario.expect.rejectedIds);
    assert.deepEqual(result.seqConflicts, scenario.expect.seqConflicts);
  });
}

test("S2-0104 golden: 结果与输入顺序无关", () => {
  for (const scenario of golden.scenarios) {
    const local = scenario.local.map(toMessage);
    const incoming = scenario.incoming.map(toMessage);
    const forward = mergePaMessages({ local, incoming }).view.map((m) => m.id);
    const reverse = mergePaMessages({ local: incoming, incoming: local }).view.map((m) => m.id);
    assert.deepEqual(forward, reverse, `${scenario.name} 依赖输入顺序`);
  }
});
