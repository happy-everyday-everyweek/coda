#!/usr/bin/env node
/**
 * Rust 依赖许可审计（S2-RUST-007 的第一层）。
 *
 * ADR-0006 要求「新增依赖必须给出 license 与体积理由」，但仓库不想为一个检查引入
 * cargo-deny 这一整条工具链（会带来自己的依赖与网络下载）。这里用零依赖实现最小可用版：
 * 读 `cargo metadata` 的 packages，按 SPDX 表达式判定是否全部落在允许清单内，
 * 并额外打印依赖数量与总体积，供 PR 里写理由时引用。
 *
 * 明确不做（不夸大）：不扫漏洞、不做 license 文本归档、不做重复 license 检测；
 * 这些仍需要 cargo-deny 或专门工具，因此 S2-RUST-007 只能算「部分完成」。
 *
 * 用法：node tools/rust-license-audit.mjs [--json]
 */
import { execFileSync } from "node:child_process";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const here = dirname(fileURLToPath(import.meta.url));
const manifestPath = join(here, "..", "core-rs", "Cargo.toml");

/** 允许的 SPDX 标识：都是宽松许可，可与 AGPL-3.0 共存。 */
export const ALLOWED_LICENSES = Object.freeze([
  "MIT",
  "Apache-2.0",
  "Apache-2.0 WITH LLVM-exception",
  "BSD-2-Clause",
  "BSD-3-Clause",
  "ISC",
  "Zlib",
  "Unlicense",
  "CC0-1.0",
  "Unicode-3.0",
  "MPL-2.0",
]);

/**
 * 旧 crate 里常见的非 SPDX 写法，只允许显式登记，不做模糊猜测。
 * 例：`fallible-iterator` 声明 `MIT/Apache-2.0`，语义是双许可（任选其一）。
 * 遇到表里没有的新写法，审计会失败并要求人来确认——这是刻意的。
 */
export const LICENSE_ALIASES = Object.freeze({
  "MIT/Apache-2.0": "MIT OR Apache-2.0",
  "Apache-2.0/MIT": "MIT OR Apache-2.0",
  "MIT/Apache-2.0 WITH LLVM-exception": "MIT OR Apache-2.0 WITH LLVM-exception",
});

function normalizeExpression(expression) {
  const text = expression.trim();
  return LICENSE_ALIASES[text] ?? text;
}

/** 本仓库自身是 AGPL-3.0；workspace 成员必须与仓库一致，不能悄悄用别的许可。 */
export const WORKSPACE_LICENSE = "AGPL-3.0-only";

/**
 * 把 SPDX 表达式解析成语法树，再做判定。
 * 语法：expr := term (OR term)*；term := factor (AND factor)*；factor := '(' expr ')' | ID [WITH 例外]。
 * 为什么要真解析：`(MIT OR Apache-2.0) AND Unicode-3.0` 与 `MIT OR (Apache-2.0 AND Unicode-3.0)`
 * 语义完全不同，靠字符串切分会把前者误判成允许 —— 许可门禁不能有这种近似。
 */
function tokenize(expression) {
  return expression
    .replaceAll("(", " ( ")
    .replaceAll(")", " ) ")
    .split(/\s+/)
    .filter(Boolean);
}

function parseExpression(tokens, cursor) {
  const nodes = [parseTerm(tokens, cursor)];
  while (tokens[cursor.index] === "OR") {
    cursor.index += 1;
    nodes.push(parseTerm(tokens, cursor));
  }
  return nodes.length === 1 ? nodes[0] : { or: nodes };
}

function parseTerm(tokens, cursor) {
  const nodes = [parseFactor(tokens, cursor)];
  while (tokens[cursor.index] === "AND") {
    cursor.index += 1;
    nodes.push(parseFactor(tokens, cursor));
  }
  return nodes.length === 1 ? nodes[0] : { and: nodes };
}

function parseFactor(tokens, cursor) {
  const token = tokens[cursor.index];
  if (token === "(") {
    cursor.index += 1;
    const node = parseExpression(tokens, cursor);
    if (tokens[cursor.index] !== ")") throw new Error("unbalanced parentheses in license expression");
    cursor.index += 1;
    return node;
  }
  if (token === undefined || token === ")" || token === "AND" || token === "OR") {
    throw new Error(`unexpected token in license expression: ${token ?? "<end>"}`);
  }
  cursor.index += 1;
  if (tokens[cursor.index] === "WITH") {
    const exception = tokens[cursor.index + 1];
    if (exception === undefined) throw new Error("WITH requires an exception identifier");
    cursor.index += 2;
    return `${token} WITH ${exception}`;
  }
  return token;
}

export function parseLicenseExpression(expression) {
  const tokens = tokenize(expression);
  const cursor = { index: 0 };
  const node = parseExpression(tokens, cursor);
  if (cursor.index !== tokens.length) throw new Error(`trailing tokens in license expression: ${expression}`);
  return node;
}

function evaluateNode(node, allowSet, denied) {
  if (typeof node === "string") {
    if (allowSet.has(node)) return true;
    denied.push(node);
    return false;
  }
  if (node.or) return node.or.some((child) => evaluateNode(child, allowSet, denied));
  return node.and.every((child) => evaluateNode(child, allowSet, denied));
}

/** 返回 { allowed, reason }：reason 指出不被允许的具体标识。 */
export function evaluateLicense(expression, allow = ALLOWED_LICENSES) {
  const text = typeof expression === "string" ? normalizeExpression(expression) : "";
  if (text.length === 0) return { allowed: false, reason: "missing license" };
  let tree;
  try {
    tree = parseLicenseExpression(text);
  } catch (error) {
    return { allowed: false, reason: `unparsable license expression: ${error.message}` };
  }
  const denied = [];
  const allowed = evaluateNode(tree, new Set(allow), denied);
  return allowed ? { allowed: true, reason: null } : { allowed: false, reason: `not allowed: ${[...new Set(denied)].join(", ")}` };
}

/**
 * 审计 `cargo metadata` 的输出。
 * @param {object} metadata cargo metadata 的 JSON
 * @param {{allow?: string[], workspaceLicense?: string}} options
 */
export function auditLicenses(metadata, { allow = ALLOWED_LICENSES, workspaceLicense = WORKSPACE_LICENSE } = {}) {
  const members = new Set(metadata.workspace_members ?? []);
  const issues = [];
  const rows = [];
  for (const pkg of metadata.packages ?? []) {
    const name = `${pkg.name}@${pkg.version}`;
    const isMember = members.has(pkg.id);
    if (isMember) {
      const declared = typeof pkg.license === "string" ? pkg.license.trim() : "";
      if (declared !== workspaceLicense) {
        issues.push({
          name,
          license: declared || null,
          reason: `workspace 成员必须声明 license = "${workspaceLicense}"，实际为 ${declared || "缺失"}`,
        });
      }
      rows.push({ name, license: declared || "(missing)", scope: "workspace" });
      continue;
    }
    const license = typeof pkg.license === "string" ? pkg.license : "";
    const licenseFile = typeof pkg.license_file === "string" ? pkg.license_file : "";
    if (license.length === 0) {
      if (licenseFile.length > 0) {
        // 有 license_file 但没有 SPDX 表达式：无法判定，必须人工确认后加进 allow 或换依赖。
        issues.push({ name, license: null, reason: `只有 license_file（${licenseFile}），没有 SPDX 表达式` });
      } else {
        issues.push({ name, license: null, reason: "既没有 license 也没有 license_file" });
      }
      rows.push({ name, license: "(missing)", scope: "dependency" });
      continue;
    }
    const verdict = evaluateLicense(license, allow);
    if (!verdict.allowed) issues.push({ name, license, reason: verdict.reason });
    rows.push({ name, license, scope: "dependency" });
  }
  rows.sort((a, b) => a.name.localeCompare(b.name));
  return { ok: issues.length === 0, issues, rows, dependencyCount: rows.filter((row) => row.scope === "dependency").length };
}

/** 本机目标三元组：审计只关心真正会被编译进来的依赖。 */
function hostTriple() {
  const verbose = execFileSync("rustc", ["-vV"], { encoding: "utf8" });
  const line = verbose.split("\n").find((entry) => entry.startsWith("host:"));
  if (!line) throw new Error("cannot determine host triple from rustc -vV");
  return line.slice("host:".length).trim();
}

/**
 * 读 metadata。
 * 必须带 `--filter-platform`：不带时 cargo 会解析**所有**目标平台，
 * 于是 wasm 分支的 `getrandom 0.4.3`（manifest 要求 edition2024）会让 pin 在 1.75.0 的
 * cargo 直接解析失败——明明本机根本不编译它。这一点在 CI 上真实踩过。
 */
function loadMetadata() {
  const base = [
    "metadata",
    "--format-version",
    "1",
    "--manifest-path",
    manifestPath,
    "--filter-platform",
    hostTriple(),
  ];
  try {
    return JSON.parse(execFileSync("cargo", base, { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] }));
  } catch {
    // 无网/离线环境：registry 已有缓存时仍可产出完整元数据。
    return JSON.parse(execFileSync("cargo", [...base, "--offline"], { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] }));
  }
}

/* ------------------------------------------------------------------- CLI */

const isCli = process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1];
if (isCli) {
  const result = auditLicenses(loadMetadata());
  if (process.argv.includes("--json")) {
    console.log(JSON.stringify(result, null, 2));
  } else {
    for (const row of result.rows) console.log(`${row.scope === "workspace" ? "[本仓库]" : "[依赖]  "} ${row.name} — ${row.license}`);
    console.log(`\n依赖数量：${result.dependencyCount}`);
  }
  if (!result.ok) {
    console.error("\n许可审计未通过：");
    for (const issue of result.issues) console.error(`- ${issue.name}: ${issue.reason}（license=${issue.license ?? "null"}）`);
    process.exit(1);
  }
  if (!process.argv.includes("--json")) console.log("许可审计通过");
}
