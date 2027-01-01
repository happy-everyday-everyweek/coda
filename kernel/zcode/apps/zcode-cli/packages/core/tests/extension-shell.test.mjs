import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { registerHooks } from "node:module";
import test from "node:test";

// CLI 的 prompt 模板使用 esbuild 的 .md: text。
registerHooks({
  load(url, context, next) {
    if (!url.endsWith(".md")) return next(url, context);
    const text = readFileSync(new URL(url), "utf8");
    return {
      format: "module",
      shortCircuit: true,
      source: `export default ${JSON.stringify(text)}`,
    };
  },
});
const { createBashToolEntry } = await import("../src/tool/handlers/bash.ts");
const {
  getSessionShellSelection,
  persistSessionShellEnvironmentSnapshot,
  restoreSessionShellEnvironmentSelectionForResume,
} = await import("../src/runtime/methods/session-shell-environment.ts");

const selection = {
  dialect: "posix",
  display: { name: "bash" },
  path: process.execPath,
  source: "extension",
};

test("Bash passes the live session selection to the internal ExecutionPort protocol", async () => {
  const runtime = { config: { bashShellSelection: selection } };
  let request;
  const stop = new Error("stop before spawning");
  const executionPort = {
    async run(input) {
      request = input;
      throw stop;
    },
  };
  await assert.rejects(
    createBashToolEntry().handler(
      { command: "echo test" },
      {
        bashShellSelection: getSessionShellSelection(runtime),
        executionPort,
        workspaceRoot: process.cwd(),
        workingDirectory: process.cwd(),
      },
    ),
    stop,
  );
  assert.deepEqual(request.command, {
    mode: "shell",
    command: "echo test",
    shellProfile: "posix-bash",
    shellOverride: selection,
  });
});

test("cold resume rejects a saved extension even when the launcher path is executable", async () => {
  const entries = [];
  const runtime = {
    config: { bashShellSelection: selection },
    sessionId: "session",
    sessionStore: {
      saveSessionEntry: async (entry) => entries.push(structuredClone(entry)),
      sessionEntries: async () => entries,
    },
  };
  const traceContext = { traceId: "trace", spanId: "span" };
  await persistSessionShellEnvironmentSnapshot(runtime, traceContext);
  assert.deepEqual(entries[0].data, selection);
  const currentSelection = { ...selection, path: "/new/terminal" };
  const resumed = { ...runtime, config: { bashShellSelection: currentSelection } };
  const restore = await restoreSessionShellEnvironmentSelectionForResume(resumed, {
    currentSelection,
    traceContext,
  });
  assert.deepEqual(restore, { status: "invalid" });
  assert.equal(getSessionShellSelection(resumed), currentSelection);
});
