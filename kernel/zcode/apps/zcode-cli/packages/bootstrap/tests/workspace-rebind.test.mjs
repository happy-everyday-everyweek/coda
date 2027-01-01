import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { registerHooks } from "node:module";
import test from "node:test";

// 与 CLI esbuild 的 .md: text 保持一致，源码测试无需生成 SEA。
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
const { rebindSessionWorkspace: rebind, closeSession } =
  await import("../src/zcode-protocol/server-operations.ts");
const { ZCodeProtocolAgentServer } = await import("../src/zcode-protocol/server.ts");
const { SqliteSessionStore } = await import("@zcode/adapters/storage");
const { zcodeProtocolErrorCodes, zcodeSessionRebindWorkspaceResultSchema } =
  await import("@zcode/shared");

const sessionId = "session-1";
const target = { sessionId, workspace: { workspacePath: "/new", workspaceKey: "/new" } };
const row = {
  id: sessionId,
  projectID: "old",
  workspaceID: "old-key",
  directory: "/old",
  path: "/old",
  time: { created: 1, updated: 2 },
  slug: "slug",
  version: "1",
  title: "history",
};
const unavailable = { code: zcodeProtocolErrorCodes.sessionUnavailable };

function fixture() {
  const events = [];
  const live = {
    persistence: "immediate",
    workspace: { workspaceKey: "old-key" },
    updatedAt: 1,
    unsubscribe: () => events.push("unsubscribe"),
    app: {
      close: async () => events.push("close"),
      runtime: { hasResidencyBlockingWork: () => false },
    },
    eventStore: { deleteSession: async () => events.push("events") },
  };
  const store = {
    getSession: async () => row,
    rebindSessionWorkspace: async () => {
      events.push("CAS");
      return true;
    },
  };
  const context = {
    sessions: new Map([[sessionId, live]]),
    deps: { sessionStore: store },
    v4Gateway: {
      disposeSession: () => {
        assert.equal(context.sessions.get(sessionId), live);
        events.push("dispose");
      },
    },
  };
  return { context, events, live, store };
}

for (const outcome of ["zero rows", "bind error"]) {
  test(`failed CAS preserves runtime, publisher and events: ${outcome}`, async () => {
    const { context, events, live, store } = fixture();
    store.rebindSessionWorkspace = async () => {
      events.push("CAS");
      if (outcome === "bind error") throw new Error("bind failed");
      return false;
    };
    await assert.rejects(
      rebind(context, target),
      outcome === "bind error" ? /bind failed/ : unavailable,
    );
    assert.equal(context.sessions.get(sessionId), live);
    assert.deepEqual(events, ["CAS"]);
  });
}

test("changed record or persistence and busy runtime reject before CAS", async () => {
  for (const condition of [
    "replacement",
    "promotion",
    "hasPendingInteractions",
    "hasResidencyBlockingWork",
    "hasQueuedCommands",
  ]) {
    const { context, events, live, store } = fixture();
    live.persistence = condition === "promotion" ? "deferred" : "immediate";
    store.getSession = async () => {
      if (condition === "replacement") context.sessions.set(sessionId, { ...live });
      if (condition === "promotion") live.persistence = "immediate";
      return row;
    };
    context.sessionResidentPool = { readResidencyFacts: () => ({ [condition]: true }) };
    await assert.rejects(rebind(context, target), unavailable);
    assert.deepEqual(events, []);
    assert.deepEqual(await closeSession(context, { sessionId, expectedPersistence: "deferred" }), {
      closed: false,
    });
  }
});

test("SQLite CAS commits before close and same-key retries preserve a resumed session", async (t) => {
  const { context, events, live } = fixture();
  const db = new SqliteSessionStore({ dbPath: ":memory:" });
  t.after(() => db.close());
  await db.createSession(row);
  context.deps.sessionStore = db;
  live.app.close = async () => {
    assert.equal((await db.getSession(sessionId)).directory, "/new");
    events.push("close");
  };
  const result = zcodeSessionRebindWorkspaceResultSchema.parse(await rebind(context, target));
  assert.equal(result.previousWorkspaceKey, "old-key");
  assert.equal(result.closedActiveSession, true);
  assert.equal(result.session.title, row.title);
  assert.equal(context.sessions.size, 0);
  assert.deepEqual(events.sort(), ["close", "dispose", "events", "unsubscribe"]);
  const resumed = { ...live, workspace: target.workspace };
  context.sessions.set(sessionId, resumed);
  assert.equal((await rebind(context, target)).closedActiveSession, false);
  assert.equal(context.sessions.get(sessionId), resumed);
  assert.equal(events.length, 4);
});

test("post-commit close failure cannot leave a stale runtime in the registry", async () => {
  const { context, events, live } = fixture();
  live.app.close = async () => {
    throw new Error("shutdown failed");
  };
  await assert.rejects(rebind(context, target), /committed.*shutdown failed/i);
  assert.equal(context.sessions.size, 0);
  assert.deepEqual(events, ["CAS", "unsubscribe", "dispose", "events"]);
});

test("protocol excludes overlapping requests only for this session until rebind settles", async () => {
  const { live, store } = fixture();
  const entered = Promise.withResolvers();
  const finish = Promise.withResolvers();
  store.rebindSessionWorkspace = async () => {
    entered.resolve();
    return finish.promise;
  };
  const server = new ZCodeProtocolAgentServer({ sessionStore: store });
  server.context.sessions.set(sessionId, live);
  const request = (id, method, params) => server.handleMessage({ id, method, params });
  const pending = request(1, "session/rebindWorkspace", target);
  await entered.promise;
  try {
    const close = await request(2, "session/close", { sessionId });
    assert.equal(close.error.code, unavailable.code);
    assert.equal(server.context.sessions.get(sessionId), live);
    const other = await request(3, "session/close", { sessionId: "other" });
    assert.match(other.error.message, /not active/);
  } finally {
    finish.resolve(false);
  }
  assert.equal((await pending).error.code, unavailable.code);
  assert.deepEqual((await request(4, "session/close", { sessionId })).result, { closed: true });
});

test("rebind refuses a lease held by a concurrent request, then accepts a retry", async () => {
  const { live, store, events } = fixture();
  const server = new ZCodeProtocolAgentServer({ sessionStore: store });
  server.context.sessions.set(sessionId, live);
  const release = await server.context.sessionResidentPool.acquireOperation(sessionId);
  const request = (id) =>
    server.handleMessage({ id, method: "session/rebindWorkspace", params: target });
  assert.equal((await request(1)).error.code, unavailable.code);
  assert.deepEqual(events, []);
  release();
  assert.equal((await request(2)).result.closedActiveSession, true);
  assert.equal(events[0], "CAS");
});

test("retry after an external workspace change retires only a stale runtime", async () => {
  const { context, events, store } = fixture();
  store.getSession = async () => ({ ...row, workspaceID: "/new", directory: "/new", path: "/new" });
  const result = await rebind(context, target);
  assert.equal(result.closedActiveSession, true);
  assert.equal(context.sessions.size, 0);
  assert.ok(!events.includes("CAS"));
  assert.equal((await rebind(context, target)).closedActiveSession, false);
});
