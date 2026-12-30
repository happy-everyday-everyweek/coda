/** AGT-130：Android 宿主桥桌面客户端协议测试（假节点，不需要真机）。 */
import test from "node:test";
import assert from "node:assert/strict";
import net from "node:net";
import { once } from "node:events";

import { AndroidNodeClient, AndroidNodeError, AndroidNodeTimeoutError, MAX_FRAME_BYTES, NODE_ERRORS, NODE_METHODS } from "../../sync/android-node.mjs";

async function fakeNode({ token = "secret", reply = "pong", hang = false, flood = false, dupSeq = false, unknownResult = false, seen = [] } = {}) {
  const sockets = new Set();
  // 测试通过这个句柄从「节点侧」主动推事件，验证节点→桌面这个方向。
  const push = (params) => {
    for (const socket of sockets) socket.write(`${JSON.stringify({ jsonrpc: "2.0", method: "node.event", params })}\n`);
  };
  const server = net.createServer((socket) => {
    sockets.add(socket);
    let authed = false;
    let buffer = "";
    const send = (obj) => socket.write(`${JSON.stringify(obj)}\n`);
    socket.setEncoding("utf8");
    socket.on("data", (chunk) => {
      buffer += chunk;
      for (let i = buffer.indexOf("\n"); i >= 0; i = buffer.indexOf("\n")) {
        const line = buffer.slice(0, i);
        buffer = buffer.slice(i + 1);
        if (!line.trim()) continue;
        const req = JSON.parse(line);
        seen.push(req);
        if (req.method === NODE_METHODS.hello) {
          if (req.params?.token !== token) {
            send({ jsonrpc: "2.0", id: req.id, error: { code: NODE_ERRORS.UNAUTHORIZED, message: "invalid token" } });
            continue;
          }
          authed = true;
          send({
            jsonrpc: "2.0",
            id: req.id,
            result: {
              protocolVersion: 1,
              node: { id: "dev1", name: "Coda Android", appVersion: "0.8.4" },
              capabilities: { sessions: true, turns: true, streaming: true },
              sessions: [{ id: "s1", title: "demo", status: "idle" }],
            },
          });
          continue;
        }
        if (!authed) {
          send({ jsonrpc: "2.0", id: req.id, error: { code: NODE_ERRORS.UNAUTHORIZED, message: "hello required" } });
          continue;
        }
        if (req.method === NODE_METHODS.ping) {
          if (hang) continue;
          send({ jsonrpc: "2.0", id: req.id, result: { pong: true } });
        } else if (req.method === NODE_METHODS.messages) {
          send({ jsonrpc: "2.0", id: req.id, result: { messages: [{ id: "m1", role: "user", text: "hi" }] } });
        } else if (req.method === NODE_METHODS.snapshot) send({ jsonrpc: "2.0", id: req.id, result: { sessions: [{ id: "s1" }] } });
        else if (req.method === NODE_METHODS.turnSend) {
          if (unknownResult) {
            send({
              jsonrpc: "2.0",
              id: req.id,
              error: { code: NODE_ERRORS.UNKNOWN_RESULT, message: "result unknown for node.turn.send; check upstream before retrying" },
            });
            continue;
          }
          send({ jsonrpc: "2.0", id: req.id, result: { ok: true } });
          if (flood) {
            socket.write("x".repeat(MAX_FRAME_BYTES + 1024));
            continue;
          }
          const seq = dupSeq ? 5 : 1;
          send({ jsonrpc: "2.0", method: "node.event", params: { type: "message.delta", sessionId: req.params.sessionId, text: reply, seq } });
          if (dupSeq) {
            send({ jsonrpc: "2.0", method: "node.event", params: { type: "message.delta", sessionId: req.params.sessionId, text: "重放", seq } });
          }
        } else send({ jsonrpc: "2.0", id: req.id, result: { ok: true } });
      }
    });
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  return {
    port: server.address().port,
    push,
    close: () => {
      for (const socket of sockets) socket.destroy();
      return new Promise((resolve) => server.close(resolve));
    },
  };
}

test("Android 节点：hello 认证并返回能力/会话", async (t) => {
  const node = await fakeNode();
  t.after(node.close);
  const client = await AndroidNodeClient.connect({ host: "127.0.0.1", port: node.port, token: "secret" });
  t.after(() => client.close());
  assert.equal(client.node.id, "dev1");
  assert.equal(client.capabilities.turns, true);
  assert.equal(client.sessions[0].id, "s1");
  assert.deepEqual(await client.ping(), { pong: true });
  assert.deepEqual(await client.snapshot(), { sessions: [{ id: "s1" }] });
});

test("Android 节点：错误令牌被拒绝", async (t) => {
  const node = await fakeNode();
  t.after(node.close);
  await assert.rejects(
    AndroidNodeClient.connect({ host: "127.0.0.1", port: node.port, token: "wrong" }),
    (error) => error instanceof AndroidNodeError && error.code === NODE_ERRORS.UNAUTHORIZED,
  );
});

test("Android 节点：发送后收到流式事件", async (t) => {
  const node = await fakeNode({ reply: "hello from android" });
  t.after(node.close);
  const client = await AndroidNodeClient.connect({ host: "127.0.0.1", port: node.port, token: "secret" });
  t.after(() => client.close());
  const eventPromise = once(client, "event:message.delta");
  assert.deepEqual(await client.send("s1", "hi"), { ok: true });
  const [event] = await eventPromise;
  assert.equal(event.sessionId, "s1");
  assert.equal(event.text, "hello from android");
});

test("Android 节点：正文可拉取，命令携带 commandId", async (t) => {
  const seen = [];
  const node = await fakeNode({ seen });
  t.after(node.close);
  const client = await AndroidNodeClient.connect({ host: "127.0.0.1", port: node.port, token: "secret" });
  t.after(() => client.close());
  const messages = await client.messages("s1");
  assert.equal(messages[0].id, "m1");
  await client.send("s1", "hi", { commandId: "cmd-1" });
  const sent = seen.find((req) => req.method === NODE_METHODS.turnSend);
  assert.equal(sent.params.commandId, "cmd-1");
});

test("Android 节点：超时落在结果未知，不冒充失败", async (t) => {
  const node = await fakeNode({ hang: true });
  t.after(node.close);
  const client = await AndroidNodeClient.connect({ host: "127.0.0.1", port: node.port, token: "secret" });
  t.after(() => client.close());
  await assert.rejects(
    client.request(NODE_METHODS.ping, {}, { timeoutMs: 80, commandId: "cmd-timeout" }),
    (error) =>
      error instanceof AndroidNodeTimeoutError && error.outcomeUnknown === true && error.commandId === "cmd-timeout",
  );
});

test("Android 节点：结果未知是 outcomeUnknown，不冒充失败", async (t) => {
  const node = await fakeNode({ unknownResult: true });
  t.after(node.close);
  const client = await AndroidNodeClient.connect({ host: "127.0.0.1", port: node.port, token: "secret" });
  t.after(() => client.close());
  await assert.rejects(
    client.send("s1", "hi", { commandId: "cmd-unknown" }),
    (error) =>
      error instanceof AndroidNodeError &&
      error.code === NODE_ERRORS.UNKNOWN_RESULT &&
      error.outcomeUnknown === true,
  );
});

test("Android 节点：seq 重放的事件被丢弃", async (t) => {
  const node = await fakeNode({ dupSeq: true });
  t.after(node.close);
  const client = await AndroidNodeClient.connect({ host: "127.0.0.1", port: node.port, token: "secret" });
  t.after(() => client.close());
  const texts = [];
  client.on("event:message.delta", (event) => texts.push(event.text));
  const duplicated = once(client, "duplicateEvent");
  await client.send("s1", "hi");
  await duplicated;
  assert.deepEqual(texts, ["pong"]);
});

test("Android 节点：超长帧被拒绝并断开", async (t) => {
  const node = await fakeNode({ flood: true });
  t.after(node.close);
  const client = await AndroidNodeClient.connect({ host: "127.0.0.1", port: node.port, token: "secret" });
  const closed = once(client, "close");
  await client.send("s1", "hi").catch(() => {});
  const [reason] = await closed;
  assert.match(reason, /frame too large/);
});

// 双向链路之一：节点 → 桌面。手机侧发生的事（状态变化、通知、回合结束、会话打开）
// 必须按类型各自路由，而不是全挤到同一个 "event" 回调里让界面自己再分一遍。
test("Android 节点：节点事件按类型路由，桌面可分别订阅", async (t) => {
  const node = await fakeNode();
  t.after(node.close);
  const client = await AndroidNodeClient.connect({ host: "127.0.0.1", port: node.port, token: "secret" });

  const seenByType = new Map();
  for (const type of ["state.changed", "notice", "turn.finished", "session.opened"]) {
    client.on(`event:${type}`, (params) => seenByType.set(type, params));
  }
  const all = [];
  client.on("event", (params) => all.push(params));

  node.push({ type: "state.changed", sessionId: "s1", state: "running", seq: 1 });
  node.push({ type: "turn.finished", sessionId: "s1", status: "completed", seq: 2 });
  await new Promise((resolve) => setTimeout(resolve, 120));

  assert.equal(all.length, 2, `应收到 2 条事件，实际 ${all.length}`);
  assert.equal(seenByType.get("state.changed")?.state, "running");
  assert.equal(seenByType.get("turn.finished")?.status, "completed");
  // 路由不能串台：收到 turn.finished 不等于收到 notice。
  assert.equal(seenByType.has("notice"), false);
  assert.equal(seenByType.has("session.opened"), false);
  client.close();
});

// 撤销凭据会让已连接的桌面端立刻知道，而不是等下次请求超时才猜（SPEC 11.3 撤销语义）。
test("Android 节点：bridge.revoke 事件到达桌面并带 credentialId", async (t) => {
  const node = await fakeNode();
  t.after(node.close);
  const client = await AndroidNodeClient.connect({ host: "127.0.0.1", port: node.port, token: "secret" });

  const got = once(client, "event:bridge.revoke");
  node.push({ type: "bridge.revoke", credentialId: "cred_2", seq: 1 });
  const [params] = await got;
  assert.equal(params.type, "bridge.revoke");
  assert.equal(params.credentialId, "cred_2");
  client.close();
});
