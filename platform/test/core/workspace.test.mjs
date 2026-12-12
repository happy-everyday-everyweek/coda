/** CORE-110：工作区路径规范化、包含关系、Git 探测与失败降级。 */
import test from "node:test";
import assert from "node:assert/strict";
import path from "node:path";
import { mkdtempSync } from "node:fs";
import { realpath } from "node:fs/promises";

import {
  createWorkspaceService,
  inspectGit,
  isPathInside,
  normalizeWorkspacePath,
  parseWorktreeList,
  resolveInsideWorkspace,
} from "../../core/workspace.mjs";
import { workspaceIdentity } from "../../core/domain.mjs";
import { cleanupDir, makeTempDir } from "../../fixtures/core/helpers.mjs";

test("路径规范化：折叠 . / ..、去尾部分隔符、拒绝相对路径", () => {
  assert.equal(normalizeWorkspacePath("/tmp/a/../b/"), "/tmp/b");
  assert.equal(normalizeWorkspacePath("/tmp//a/./b"), "/tmp/a/b");
  assert.equal(normalizeWorkspacePath("/"), "/");
  assert.throws(() => normalizeWorkspacePath("relative/path"), /absolute/);
  assert.throws(() => normalizeWorkspacePath(""), /non-empty/);
  assert.throws(() => normalizeWorkspacePath("/tmp/a\0b"), /NUL/);

  assert.equal(normalizeWorkspacePath("C:\\Work\\Proj\\", { platform: "win32" }), "C:\\Work\\Proj");
  assert.equal(normalizeWorkspacePath("c:\\x", { platform: "win32" }), "C:\\x");
});

test("工作区包含关系拒绝前缀伪装与 .. 逃逸", () => {
  assert.equal(isPathInside("/tmp/ws", "/tmp/ws/a"), true);
  assert.equal(isPathInside("/tmp/ws", "/tmp/ws"), true);
  assert.equal(isPathInside("/tmp/ws", "/tmp/ws-evil/a"), false);
  assert.equal(isPathInside("/tmp/ws", "/tmp/ws/../other"), false);
  assert.equal(isPathInside("C:\\ws", "C:\\ws\\a", { platform: "win32" }), true);
  assert.equal(isPathInside("C:\\ws", "C:\\ws2\\a", { platform: "win32" }), false);
});

test("resolveInsideWorkspace 拒绝越界相对路径", () => {
  const workspace = { path: "/tmp/ws" };
  assert.equal(resolveInsideWorkspace(workspace, "src/a.js"), path.posix.join("/tmp/ws", "src/a.js"));
  assert.throws(() => resolveInsideWorkspace(workspace, "../etc/passwd"), /escapes workspace/);
});

test("worktree 列表解析", () => {
  const text = [
    "worktree /repo/main",
    "HEAD abc123",
    "branch refs/heads/main",
    "",
    "worktree /repo/wt",
    "HEAD def456",
    "branch refs/heads/feature",
    "",
  ].join("\n");
  const entries = parseWorktreeList(text);
  assert.equal(entries.length, 2);
  assert.equal(entries[0].path, "/repo/main");
  assert.equal(entries[1].branch, "refs/heads/feature");
});

test("非 Git 目录降级返回，不抛异常", async () => {
  const dir = makeTempDir("coda-ws-");
  try {
    const info = await inspectGit({ cwd: dir });
    assert.equal(info.isRepo, false);
    assert.equal(typeof info.degraded, "boolean");
    assert.equal(typeof info.error, "string");
  } finally {
    cleanupDir(dir);
  }
});

test("不存在的工作区目录也降级，不阻塞调用方", async () => {
  const dir = makeTempDir("coda-ws-");
  try {
    const info = await inspectGit({ cwd: path.join(dir, "missing-subdir") });
    assert.equal(info.isRepo, false);
    assert.equal(info.degraded, true);
  } finally {
    cleanupDir(dir);
  }
});

test("工作区身份 = 节点 + 环境 + 规范化路径", async () => {
  const dir = makeTempDir("coda-ws-");
  try {
    const service = createWorkspaceService();
    const workspace = await service.create({
      deviceId: "dev_ws",
      environmentId: "env_ws",
      path: `${dir}/`,
      label: "demo",
    });
    assert.equal(workspace.path, dir);
    assert.equal(workspace.deviceId, "dev_ws");
    assert.equal(workspace.environmentId, "env_ws");
    assert.equal(workspace.label, "demo");
    assert.equal(workspaceIdentity(workspace), `dev_ws::env_ws::${dir}`);
    assert.equal(service.identity(workspace), workspaceIdentity(workspace));
    assert.equal(service.resolveInside(workspace, "src/a.js"), path.posix.join(dir, "src/a.js"));
  } finally {
    cleanupDir(dir);
  }
});

/* ------------------------------------------------ worktree（SPEC 9.3）----- */

const mkdtempIn = (dir) => mkdtempSync(path.join(dir, "coda-wt-"));

async function makeRepo(t) {
  const { execFileSync } = await import("node:child_process");
  const dir = makeTempDir("coda-wt-");
  execFileSync("git", ["init", "-q", "-b", "main"], { cwd: dir });
  execFileSync("git", ["-c", "user.email=t@example.com", "-c", "user.name=t", "commit", "-q", "--allow-empty", "-m", "init"], { cwd: dir });
  t.after(() => cleanupDir(dir));
  return dir;
}

test("createWorktree 在 rootDir 内建出隔离 worktree，且分支独立", async (t) => {
  const repoPath = await makeRepo(t);
  const service = createWorkspaceService();
  const target = path.join(repoPath, "wt-one");

  const created = await service.createWorktree({ baseRepo: repoPath, targetPath: target, branch: "feat-one", rootDir: repoPath });
  assert.equal(created.ok, true, JSON.stringify(created));
  // 返回的是真实路径：macOS 上 /var 是 /private/var 的符号链接，两种写法必须归一后再比。
  assert.equal(created.path, await realpath(target));
  assert.equal(created.repo.isRepo, true, "新 worktree 自身应可被识别为 Git 仓库");

  const listed = await inspectGit({ cwd: repoPath });
  // repoPath 可能是符号链接写法（macOS 的 /var 指向 /private/var），而 git 回报真实路径。
  // 直接比字符串会在 macOS 上失败、在 Linux 上恰好通过——所以两边都归一后再比。
  assert.equal(listed.root, await realpath(repoPath));

  // 同路径再建一次必须拒绝，而不是覆盖。
  const again = await service.createWorktree({ baseRepo: repoPath, targetPath: target, branch: "feat-two", rootDir: repoPath });
  assert.equal(again.ok, false);
  assert.equal(again.code, "already-exists");
});

// 这是安全边界：worktree 不能在受控根之外落文件，否则等于给了任意写入点。
test("createWorktree 拒绝逃出 rootDir 的目标路径", async (t) => {
  const repoPath = await makeRepo(t);
  const service = createWorkspaceService();
  const outside = path.join(path.dirname(repoPath), "escape-wt");

  const escaped = await service.createWorktree({ baseRepo: repoPath, targetPath: outside, branch: "feat-escape", rootDir: repoPath });
  assert.equal(escaped.ok, false);
  assert.equal(escaped.code, "outside-root", JSON.stringify(escaped));
});

test("createWorktree 拒绝把 rootDir 自己当成 worktree 目标", async (t) => {
  const repoPath = await makeRepo(t);
  const service = createWorkspaceService();
  const same = await service.createWorktree({ baseRepo: repoPath, targetPath: repoPath, branch: "feat-self", rootDir: repoPath });
  assert.equal(same.ok, false);
  assert.ok(["outside-root", "already-exists"].includes(same.code), JSON.stringify(same));
});

test("createWorktree 在非 Git 目录上明确失败，不伪造成功", async (t) => {
  const plain = makeTempDir("coda-plain-");
  t.after(() => cleanupDir(plain));
  const service = createWorkspaceService();
  const res = await service.createWorktree({ baseRepo: plain, targetPath: path.join(plain, "wt"), branch: "b", rootDir: plain });
  assert.equal(res.ok, false);
  assert.equal(res.code, "not-a-git-repository");
});

test("removeWorktree 只移除登记在册的 worktree", async (t) => {
  const repoPath = await makeRepo(t);
  const service = createWorkspaceService();
  const target = path.join(repoPath, "wt-rm");
  await service.createWorktree({ baseRepo: repoPath, targetPath: target, branch: "feat-rm", rootDir: repoPath });

  const removed = await service.removeWorktree({ baseRepo: repoPath, targetPath: target, rootDir: repoPath });
  assert.equal(removed.ok, true, JSON.stringify(removed));

  // 再删一次：已不在登记表里，必须报 unknown-worktree，而不是去 rm 别的目录。
  const again = await service.removeWorktree({ baseRepo: repoPath, targetPath: target, rootDir: repoPath });
  assert.equal(again.ok, false);
  assert.equal(again.code, "unknown-worktree");
});

// macOS 的 os.tmpdir() 是 /var/... 而真实路径是 /private/var/...：git 回报真实路径，
// 测试拿到的是符号链接写法。这条用例在 Linux 上也能跑（手工造符号链接），
// 让「两种写法必须归一」这件事在 CI 的每个平台都被真正验证，而不是靠 Linux 恰好相等蒙过去。
test("worktree 在符号链接工作区内也能创建与移除（macOS /var 形态）", async (t) => {
  const { execFileSync } = await import("node:child_process");
  const { mkdirSync, symlinkSync } = await import("node:fs");
  const sandbox = makeTempDir("coda-symlink-");
  t.after(() => cleanupDir(sandbox));

  const realParent = path.join(sandbox, "private");
  mkdirSync(realParent);
  const linkParent = path.join(sandbox, "var");
  symlinkSync(realParent, linkParent, "dir");

  const repoLink = mkdtempIn(linkParent);
  execFileSync("git", ["init", "-q", "-b", "main"], { cwd: repoLink });
  execFileSync("git", ["-c", "user.email=t@example.com", "-c", "user.name=t", "commit", "-q", "--allow-empty", "-m", "init"], { cwd: repoLink });

  const service = createWorkspaceService();
  const target = path.join(repoLink, "wt-sym");
  const created = await service.createWorktree({ baseRepo: repoLink, targetPath: target, branch: "feat-sym", rootDir: repoLink });
  assert.equal(created.ok, true, JSON.stringify(created));
  assert.equal(created.path, await realpath(target), "返回真实路径，而不是符号链接写法");

  // 用符号链接写法传参也必须能认出已登记的那个 worktree。
  const removed = await service.removeWorktree({ baseRepo: repoLink, targetPath: target, rootDir: repoLink });
  assert.equal(removed.ok, true, JSON.stringify(removed));
});
