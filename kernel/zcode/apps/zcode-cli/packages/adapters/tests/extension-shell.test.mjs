import assert from "node:assert/strict";
import { mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import {
  createNodeExecutionAdapter,
  resolveEffectiveBashShellSelection as resolve,
  resolveExecutionCommand,
} from "../src/exec/index.ts";

const file = "/mock/launcher";
const prefix = ["-r", "/mock/root fs"];
const entry = ["/usr/bin/env", "-i", "/guest/bash"];
const host = {
  ZCODE_TERMINAL_SHELL: file,
  ZCODE_TERMINAL_DIALECT: "posix",
  ZCODE_TERMINAL_LOGIN: "0",
  ZCODE_TERMINAL_LAUNCH_EXEC: file,
  ZCODE_TERMINAL_LAUNCH_PREFIX: JSON.stringify(prefix),
  ZCODE_TERMINAL_LAUNCH_ENTRY: JSON.stringify(entry),
};
const options = { env: host, exists: (path) => path === file, platform: "linux" };
const bash = (shellOverride) => ({
  mode: "shell",
  shellProfile: "posix-bash",
  command: "echo test",
  shellOverride,
});

// node:test 在单独的进程内执行本文件。让真实全局环境与宿主注入值明确不一致。
for (const key of Object.keys(host)) delete process.env[key];

test("session override retains host prefix, entry, guest SHELL and login mode without ambient env", () => {
  const initial = resolve(options);
  assert.equal(initial.selection.source, "extension");
  assert.equal(initial.selection.path, file);
  assert.equal(initial.selection.display.name, "bash");
  assert.ok(!JSON.stringify(initial.selection).includes(prefix[1]));
  const command = resolveExecutionCommand(bash(initial.selection), options);
  assert.equal(command.file, initial.selection.path);
  assert.deepEqual(command.args, [...prefix, ...entry, "-c", "echo test"]);
  assert.equal(command.envOverlay.SHELL, entry.at(-1));
  assert.equal(command.shell, false);
});

test("override rechecks the host launcher with the injected exists, never process.env", (t) => {
  const { selection } = resolve(options);
  Object.assign(process.env, host, { ZCODE_TERMINAL_LAUNCH_EXEC: process.execPath });
  t.after(() => {
    for (const key of Object.keys(host)) delete process.env[key];
  });
  const checked = [];
  const exists = (path) => {
    checked.push(path);
    return path === file;
  };
  const command = resolveExecutionCommand(bash(selection), { ...options, exists });
  assert.equal(command.file, selection.path);
  assert.deepEqual(checked, [file]);
  assert.throws(() => resolve({ ...options, exists: () => false, override: selection }));
});

test("stale launcher never degrades to bare exec or silently switches providers", () => {
  const { selection } = resolve(options);
  const cases = [
    {},
    { ZCODE_TERMINAL_SHELL: file },
    { ...host, ZCODE_TERMINAL_LAUNCH_EXEC: "/other" },
    { ...host, ZCODE_TERMINAL_LAUNCH_PREFIX: "[]", ZCODE_TERMINAL_LAUNCH_ENTRY: "[]" },
    { ...host, ZCODE_TERMINAL_LAUNCH_PREFIX: JSON.stringify(["-r", "/other"]) },
    { ...host, ZCODE_TERMINAL_LAUNCH_ENTRY: JSON.stringify(["/other/bash"]) },
    { ...host, ZCODE_TERMINAL_DIALECT: "git-bash" },
    { ...host, ZCODE_TERMINAL_LOGIN: "1" },
    { ...host, ZCODE_TERMINAL_LAUNCH_PREFIX: "invalid JSON" },
  ];
  for (const env of cases) {
    assert.throws(() => resolveExecutionCommand(bash(selection), { env, exists: () => true }));
  }
});

test("unusable launcher declarations do not select a bare executable", () => {
  for (const env of [
    { ...host, ZCODE_TERMINAL_LAUNCH_EXEC: "/missing" },
    { ...host, ZCODE_TERMINAL_LAUNCH_PREFIX: "[]", ZCODE_TERMINAL_LAUNCH_ENTRY: "[]" },
    { ...host, ZCODE_TERMINAL_LAUNCH_PREFIX: "invalid JSON", ZCODE_TERMINAL_LAUNCH_ENTRY: "[1]" },
  ]) {
    assert.equal(resolve({ ...options, env }).selection.source, "legacy-fallback");
  }
});

test("prefix-only and entry-only launchers preserve the declared shell and default login", () => {
  const prefixOnly = {
    ...host,
    ZCODE_TERMINAL_SHELL: "/guest/zsh",
    ZCODE_TERMINAL_LAUNCH_ENTRY: undefined,
  };
  const entryOnly = {
    ...host,
    ZCODE_TERMINAL_LAUNCH_EXEC: undefined,
    ZCODE_TERMINAL_LAUNCH_PREFIX: undefined,
  };
  for (const [input, argv, shell] of [
    [prefixOnly, prefix, "/guest/zsh"],
    [entryOnly, entry, entry.at(-1)],
    [{ ...entryOnly, ZCODE_TERMINAL_LAUNCH_PREFIX: "invalid JSON" }, entry, entry.at(-1)],
  ]) {
    const env = { ...input, ZCODE_TERMINAL_LOGIN: undefined, ZCODE_TERMINAL_DIALECT: "git-bash" };
    const { selection } = resolve({ ...options, env });
    const command = resolveExecutionCommand(bash(selection), { ...options, env });
    assert.equal(command.file, file);
    assert.equal(command.cwdDialect, "git-bash");
    assert.deepEqual(command.args, [...argv, "-c", "-l", "echo test"]);
    assert.equal(command.envOverlay.SHELL, shell);
  }
});

test("direct extension, user-config, cmd and generic shell do not borrow launcher args", () => {
  const env = { ZCODE_TERMINAL_SHELL: "/mock/ash", ZCODE_TERMINAL_LOGIN: "0" };
  const exists = () => true;
  const direct = resolve({ ...options, env, exists });
  assert.deepEqual(resolve({ ...options, env, exists, override: direct.selection }), direct);
  const user = { ...direct.selection, source: "user-config", path: "/user/zsh" };
  const command = resolveExecutionCommand(bash(user), { ...options, exists });
  assert.equal(command.file, user.path);
  assert.equal(command.envOverlay.SHELL, user.path);
  assert.deepEqual(command.args, ["-c", "-l", "echo test"]);
  const windows = {
    platform: "win32",
    exists: () => false,
    env: { ZCODE_TERMINAL_SHELL: "cmd.exe", ZCODE_TERMINAL_DIALECT: "cmd" },
  };
  const cmd = resolve(windows);
  assert.deepEqual(resolve({ ...windows, override: cmd.selection }), cmd);
  const generic = resolveExecutionCommand(
    { ...bash(resolve(options).selection), shellProfile: undefined },
    options,
  );
  assert.equal(generic.shell, true);
  assert.deepEqual(generic.args, []);
});

test("ExecutionPort uses host launcher despite an empty base and conflicting command overlay", async (t) => {
  const root = await mkdtemp(join(tmpdir(), "zcode-shell-"));
  // Node 代替真实容器启动器，原样回传它收到的参数和环境，不执行命令内容。
  const probe =
    "console.log(JSON.stringify({ argv: process.argv.slice(1), shell: process.env.SHELL, marker: process.env.MARKER }))";
  const env = {
    ...host,
    ZCODE_TERMINAL_SHELL: process.execPath,
    ZCODE_TERMINAL_LAUNCH_EXEC: process.execPath,
    ZCODE_TERMINAL_LAUNCH_PREFIX: JSON.stringify(["-e", probe, "--"]),
  };
  const { selection } = resolve({ env, platform: process.platform });
  const port = createNodeExecutionAdapter({ processEnv: env, outputRootDir: root });
  t.after(async () => {
    await port.close();
    await rm(root, { recursive: true, force: true });
  });
  for (const override of [selection, undefined]) {
    const result = await port.run({
      command: bash(override),
      env: { base: "empty", set: { ...host, SHELL: "/other", MARKER: "child only" } },
      captureCwdAfterSuccess: true,
      cwd: root,
    });
    assert.equal(result.status, "completed", result.error?.message ?? result.stdout.text);
    const child = JSON.parse(result.stdout.text);
    assert.deepEqual(child.argv.slice(0, -1), [...entry, "-c"]);
    assert.match(child.argv.at(-1), /echo test/);
    assert.equal(child.shell, entry.at(-1));
    assert.equal(child.marker, "child only");
  }
  delete env.ZCODE_TERMINAL_LAUNCH_ENTRY;
  const stale = await port.run({ command: bash(selection), cwd: root });
  assert.equal(stale.status, "spawn_error");
  assert.equal(stale.pid, undefined);
});
