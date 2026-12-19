/**
 * S2-RUST-007：Rust 依赖许可审计（自建零依赖版）的判定必须准确。
 *
 * 许可门禁最怕「近似判定」：把 `(MIT OR Apache-2.0) AND GPL-3.0-only` 误判成允许，
 * 门禁就等于没有。这里固定语法树语义、缺失 license 的处理与 workspace 成员许可一致性。
 */
import test from "node:test";
import assert from "node:assert/strict";

import {
  ALLOWED_LICENSES,
  LICENSE_ALIASES,
  WORKSPACE_LICENSE,
  auditLicenses,
  evaluateLicense,
} from "../../tools/rust-license-audit.mjs";

test("S2-RUST-007: SPDX 表达式的 AND/OR 优先级与括号语义", () => {
  const allowed = (expression) => evaluateLicense(expression, ALLOWED_LICENSES).allowed;

  assert.equal(allowed("MIT"), true);
  assert.equal(allowed("MIT OR Apache-2.0"), true);
  assert.equal(allowed("Apache-2.0 WITH LLVM-exception"), true);
  // AND 比 OR 结合更紧：MIT OR (Apache-2.0 AND GPL-3.0-only) 可选 MIT。
  assert.equal(allowed("MIT OR Apache-2.0 AND GPL-3.0-only"), true);
  // 括号改变语义：整体 AND 了不允许的 GPL 就必须拒绝。
  assert.equal(allowed("(MIT OR Apache-2.0) AND GPL-3.0-only"), false);
  assert.equal(allowed("MIT AND GPL-3.0-only"), false);
  assert.equal(allowed("GPL-3.0-only"), false);
  assert.equal(allowed(""), false);
  assert.equal(allowed("MIT OR"), false, "残缺表达式必须拒绝而不是放行");
});

test("S2-RUST-007: 旧版非 SPDX 写法只按登记表归一，不猜", () => {
  // fallible-iterator 这类老 crate 用 `MIT/Apache-2.0` 表示双许可。
  assert.equal(evaluateLicense("MIT/Apache-2.0", ALLOWED_LICENSES).allowed, true);
  assert.ok(Object.hasOwn(LICENSE_ALIASES, "MIT/Apache-2.0"));
  // 表里没有的写法必须失败，避免把未知写法当成允许。
  assert.equal(evaluateLicense("MIT/Unlisted-9.9", ALLOWED_LICENSES).allowed, false);
});

test("S2-RUST-007: 无法判定的依赖必须报出来而不是跳过", () => {
  const metadata = {
    workspace_members: ["ws"],
    packages: [
      { id: "ws", name: "core-domain", version: "0.1.0", license: WORKSPACE_LICENSE },
      { id: "a", name: "no-license", version: "1.0.0" },
      { id: "b", name: "file-only", version: "1.0.0", license_file: "LICENSE" },
      { id: "c", name: "mit", version: "1.0.0", license: "MIT" },
      { id: "d", name: "gpl", version: "1.0.0", license: "GPL-3.0-only" },
    ],
  };
  const result = auditLicenses(metadata);
  assert.equal(result.ok, false);
  const names = result.issues.map((issue) => issue.name).sort();
  assert.deepEqual(names, ["file-only@1.0.0", "gpl@1.0.0", "no-license@1.0.0"]);
  // license_file 不能被当成「已确认」：它没有 SPDX 表达式，必须人工判断。
  assert.match(result.issues.find((issue) => issue.name === "file-only@1.0.0").reason, /license_file/);
  assert.equal(result.dependencyCount, 4);
});

test("S2-RUST-007: workspace 成员许可必须与仓库一致", () => {
  const result = auditLicenses({
    workspace_members: ["ws"],
    packages: [
      { id: "ws", name: "pa-contract", version: "0.1.0", license: "MIT" },
      { id: "a", name: "serde", version: "1.0.229", license: "MIT OR Apache-2.0" },
    ],
  });
  assert.equal(result.ok, false);
  assert.equal(result.issues.length, 1);
  assert.match(result.issues[0].reason, new RegExp(WORKSPACE_LICENSE));
});
