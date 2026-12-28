// Web 前端测试：node --test tools/test_webui_client.mjs
// 覆盖 #682 截断后签名失效、#683 增量渲染与滚动、#684 单飞串行、#685 发送态、#686 指示灯、
// #862 成功副作用不得被 DOM 回调抛错反转成「发送失败」。
import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { setImmediate } from 'node:timers/promises';
import { runInNewContext } from 'node:vm';
import * as client from '../webui/client.mjs';

const {
  snapshotSig,
  planRender,
  createPoller,
  createSender,
  createStopper,
  stopErrorMessage,
  readJson,
  failureMessage,
  httpFailureMessage,
  dotOn,
  nextDelay,
} = client;

const msg = (id, text, ts = 1) => ({ id, role: 'assistant', text, ts });

// ---------------------------------------------------------------- #682 签名
test('sig changes when a truncated 200-message window slides', () => {
  const old = Array.from({ length: 200 }, (_, i) => msg('m' + i, 't' + i));
  const slid = [...old.slice(1), msg('m200', 't200')];
  assert.equal(old.length, slid.length);
  assert.notEqual(snapshotSig(old), snapshotSig(slid));
});

test('sig changes when last message text is edited in place', () => {
  const a = [msg('a', 'hello')];
  const b = [msg('a', 'hello world')];
  assert.notEqual(snapshotSig(a), snapshotSig(b));
});

test('sig stable for identical snapshot', () => {
  const a = [msg('a', 'x'), msg('b', 'y')];
  assert.equal(snapshotSig(a), snapshotSig([...a]));
});

test('sig handles empty list', () => {
  assert.equal(typeof snapshotSig([]), 'string');
  assert.notEqual(snapshotSig([]), snapshotSig([msg('a', '')]));
});

// ---------------------------------------------------------------- #683 渲染计划
test('append plan keeps existing nodes when list only grows at tail', () => {
  const prev = [msg('a', 'one'), msg('b', 'two')];
  const next = [...prev, msg('c', 'three')];
  const plan = planRender(prev, next);
  assert.equal(plan.rebuild, false);
  assert.deepEqual(plan.append.map((m) => m.id), ['c']);
  assert.deepEqual(plan.update, []);
});

test('in-place text update yields update, not rebuild', () => {
  const prev = [msg('a', 'one'), msg('b', 'two')];
  const next = [msg('a', 'one'), msg('b', 'two more')];
  const plan = planRender(prev, next);
  assert.equal(plan.rebuild, false);
  assert.deepEqual(plan.append, []);
  assert.deepEqual(plan.update.map((m) => m.id), ['b']);
});

test('sliding window forces rebuild instead of silently dropping head', () => {
  const prev = [msg('a', '1'), msg('b', '2')];
  const next = [msg('b', '2'), msg('c', '3')];
  assert.equal(planRender(prev, next).rebuild, true);
});

test('shrink forces rebuild', () => {
  assert.equal(planRender([msg('a', '1'), msg('b', '2')], [msg('a', '1')]).rebuild, true);
});

test('empty next clears', () => {
  const plan = planRender([msg('a', '1')], []);
  assert.equal(plan.rebuild, true);
  assert.deepEqual(plan.append, []);
});

// ---------------------------------------------------------------- #684 单飞串行
test('poller drops overlapping call while one is in flight', async () => {
  let resolveFirst;
  const calls = [];
  const fetchState = () => {
    calls.push(1);
    if (calls.length === 1) return new Promise((r) => { resolveFirst = r; });
    return Promise.resolve({ ok: true, json: async () => ({ messages: [] }) });
  };
  const seen = [];
  const poller = createPoller({ fetchState, render: (s) => seen.push(s), onError: () => {} });
  const p1 = poller.poll();
  const p2 = poller.poll();
  await p2;
  assert.equal(calls.length, 1, 'second poll must not issue a request');
  resolveFirst({ ok: true, json: async () => ({ messages: [msg('a', 'x')] }) });
  await p1;
  // 被丢弃的刷新在上一轮完成后自动补发一次。轮询等待刷新真正落地，
  // 而不是依赖单次 setTimeout(0) 恰好冲掉整条微任务链（链上一变长就会误判）。
  for (let i = 0; i < 20 && (calls.length < 2 || seen.length < 2); i++) {
    await new Promise((r) => setTimeout(r, 5));
  }
  assert.equal(calls.length, 2, 'dropped refresh must be re-issued once');
  assert.equal(seen.length, 2);
});

// #861/#863：单飞就等于串行，因此不需要序号记账。
// 这里断言两件事：在途期间的调用被丢弃，且被丢弃的刷新会在上一轮落地后自动补刷
// （send()/stop() 的立即刷新若撞上在途请求，不会拖到下一个定时 tick）。
test('poller serializes polls and re-polls a dropped refresh', async () => {
  const seen = [];
  const gates = [];
  const fetchState = () => {
    const i = gates.length;
    return new Promise((r) => { gates[i] = r; });
  };
  const poller = createPoller({ fetchState, render: (s) => seen.push(s.tag), onError: () => {} });
  const p1 = poller.poll();
  assert.deepEqual(await poller.poll(), { skipped: true }, 'in-flight 期间的调用必须被丢弃');
  assert.equal(gates.length, 1, '同一时刻只能有一个在飞请求');
  gates[0]({ ok: true, json: async () => ({ tag: 'first', messages: [] }) });
  await p1;
  // 被丢弃的刷新记为 pending，上一轮落地后自动补发一次，而不是等定时器。
  assert.equal(gates.length, 2, '被丢弃的刷新必须在上一轮完成后自动补发');
  gates[1]({ ok: true, json: async () => ({ tag: 'second', messages: [] }) });
  // 让补刷的 fetch/json 微任务全部落地。
  await new Promise((r) => setTimeout(r, 0));
  assert.deepEqual(seen, ['first', 'second']);
});

// 在途请求失败时，被丢弃的刷新同样要在 finally 里补发一次，而不是失败后饿死。
test('poller re-polls a dropped refresh after the in-flight request fails', async () => {
  let rejectFirst;
  let calls = 0;
  const fetchState = () => {
    calls++;
    if (calls === 1) return new Promise((_, rej) => { rejectFirst = rej; });
    return Promise.resolve({ ok: true, json: async () => ({ messages: [] }) });
  };
  const seen = [];
  const errs = [];
  const poller = createPoller({ fetchState, render: (s) => seen.push(s), onError: (e) => errs.push(e) });
  const p1 = poller.poll();
  assert.deepEqual(await poller.poll(), { skipped: true });
  rejectFirst(new Error('offline'));
  await p1;
  await new Promise((r) => setTimeout(r, 0));
  assert.equal(errs.length, 1, '在途失败必须经 onError 上报');
  assert.equal(calls, 2, '失败落地后仍要补发被丢弃的刷新');
  assert.equal(seen.length, 1, '补刷成功后渲染一次');
});

test('poller treats non-ok response as error, keeps last state untouched', async () => {
  const seen = [];
  const errs = [];
  const poller = createPoller({
    fetchState: async () => ({ ok: false, status: 500 }),
    render: (s) => seen.push(s),
    onError: (e) => errs.push(e),
  });
  await poller.poll();
  assert.equal(seen.length, 0);
  assert.equal(errs.length, 1);
});

test('poller reports network failure', async () => {
  const errs = [];
  const poller = createPoller({
    fetchState: async () => { throw new Error('offline'); },
    render: () => {},
    onError: (e) => errs.push(e),
  });
  await poller.poll();
  assert.equal(errs.length, 1);
});

test('poller can poll again after failure', async () => {
  let n = 0;
  const seen = [];
  const poller = createPoller({
    fetchState: async () => {
      n++;
      if (n === 1) throw new Error('x');
      return { ok: true, json: async () => ({ tag: 'ok', messages: [] }) };
    },
    render: (s) => seen.push(s.tag),
    onError: () => {},
  });
  await poller.poll();
  await poller.poll();
  assert.deepEqual(seen, ['ok']);
});

test('nextDelay skips work while hidden and adapts to running', () => {
  assert.equal(nextDelay({ running: true, hidden: false }), 1500);
  assert.equal(nextDelay({ running: false, hidden: false }), 3000);
  assert.ok(nextDelay({ running: true, hidden: true }) > 3000);
});

// ---------------------------------------------------------------- #686 指示灯
test('dot follows poll outcome, not a constant', () => {
  assert.equal(dotOn({ ok: true, state: { kernelReady: true } }), true);
  assert.equal(dotOn({ ok: true, state: { kernelReady: false } }), false);
  assert.equal(dotOn({ ok: false }), false);
});

// ---------------------------------------------------------------- #685 发送
test('sender keeps text and reports error on non-2xx', async () => {
  const alerts = [];
  const cleared = [];
  const sender = createSender({
    post: async () => ({ ok: false, status: 500, json: async () => ({}) }),
    alert: (m) => alerts.push(m),
    clearInput: () => cleared.push(1),
    refresh: () => {},
  });
  const r = await sender.send('hi');
  assert.equal(r.sent, false);
  assert.equal(cleared.length, 0, 'must not clear input on failure');
  assert.equal(alerts.length, 1);
  assert.match(alerts[0], /500/);
});

test('sender surfaces server error field even on 200', async () => {
  const alerts = [];
  const sender = createSender({
    post: async () => ({ ok: true, status: 200, json: async () => ({ error: '内核未就绪' }) }),
    alert: (m) => alerts.push(m),
    clearInput: () => { throw new Error('should not clear'); },
    refresh: () => {},
  });
  const r = await sender.send('hi');
  assert.equal(r.sent, false);
  assert.deepEqual(alerts, ['内核未就绪']);
});

test('sender clears input only after success', async () => {
  const cleared = [];
  const sender = createSender({
    post: async () => ({ ok: true, status: 200, json: async () => ({ ok: true }) }),
    alert: () => { throw new Error('should not alert'); },
    clearInput: () => cleared.push(1),
    refresh: () => {},
  });
  sender.onInput();
  const r = await sender.send('hi');
  assert.equal(r.sent, true);
  assert.deepEqual(cleared, [1]);
});

for (const edits of [['B'], ['B', 'A']]) {
  test(`sender keeps edits made before success (A → ${edits.join(' → ')})`, async () => {
    let gate;
    let input = 'A';
    let refreshed = 0;
    const sender = createSender({
      post: () => new Promise((resolve) => { gate = resolve; }),
      alert: () => {},
      clearInput: () => { input = ''; },
      refresh: () => { refreshed++; },
    });
    const pending = sender.send(input);
    for (const edit of edits) {
      input = edit;
      sender.onInput();
    }
    gate({ ok: true, status: 200, json: async () => ({ ok: true }) });
    assert.equal((await pending).sent, true);
    assert.equal(input, edits.at(-1));
    assert.equal(refreshed, 1);
    assert.equal(sender.busy(), false);
  });
}

// #1155：执行页面自身的事件绑定，直接调用 sender.onInput 测不出 textarea 监听器缺失。
function loadPage(fetch) {
  const html = readFileSync(new URL('../webui/index.html', import.meta.url), 'utf8');
  const [, source] = html.match(/<script type="module">([\s\S]*?)<\/script>/);
  // vm 脚本不支持静态 import，只将该行改为从真实客户端模块解构。
  const script = source.replace(/import\s+(\{[^}]+\})\s+from\s+['"]\.\/client\.mjs['"]/, 'const $1 = client');
  const input = new EventTarget();
  const btnSend = Object.assign(new EventTarget(), { style: {} });
  // Node 的 EventTarget 不会自动调用 onclick 属性。
  btnSend.addEventListener('click', (e) => btnSend.onclick?.(e));
  const elements = {
    input, btnSend, btnStop: { style: {} }, list: {}, state: {}, dot: { classList: { toggle() {} } },
  };
  const document = new EventTarget();
  document.getElementById = (id) => elements[id];
  runInNewContext(script, {
    client, document, fetch, AbortSignal, setTimeout() {}, clearTimeout() {},
  }, { filename: 'webui/index.html' });
  return { input, btnSend };
}

for (const [via, edits] of [['click', ['B']], ['Enter', ['B', 'A']], ['click', []]]) {
  test(`page sends via ${via} and clears only unedited input (${['A', ...edits].join(' → ')})`, async () => {
    const posts = [];
    let finish, polls = 0;
    const { input, btnSend } = loadPage((url, options) => {
      if (url === '/api/state') {
        polls++;
        return { ok: true, json: async () => ({}) };
      }
      if (url === '/api/send') {
        posts.push(JSON.parse(options.body));
        return new Promise((resolve) => { finish = resolve; });
      }
    });
    const type = (value) => {
      input.value = value;
      input.dispatchEvent(new Event('input'));
    };
    type('A');
    if (via === 'click') {
      btnSend.dispatchEvent(new Event('click'));
    } else {
      const enter = Object.assign(new Event('keydown', { cancelable: true }), { key: 'Enter' });
      input.dispatchEvent(enter);
      assert.equal(enter.defaultPrevented, true);
    }
    assert.deepEqual(posts, [{ text: 'A' }]);
    assert.equal(btnSend.disabled, true);
    assert.notEqual(input.disabled, true);
    assert.notEqual(input.readOnly, true);
    assert.equal(input.value, 'A');
    for (const edit of edits) type(edit);
    const before = polls;
    finish({ ok: true, json: async () => ({ ok: true }) });
    await setImmediate(); // Enter 监听器不返回 Promise，等本轮发送和刷新完成。
    assert.equal(input.value, edits.at(-1) ?? '');
    assert.equal(btnSend.disabled, false);
    assert.equal(polls, before + 1);
  });
}

test('sender passes trimmed text to post and refreshes after success', async () => {
  const bodies = [];
  let refreshed = 0;
  const sender = createSender({
    post: async (text) => { bodies.push(text); return { ok: true, status: 200, json: async () => ({ ok: true }) }; },
    alert: () => {},
    clearInput: () => {},
    refresh: () => { refreshed++; },
  });
  await sender.send('  hi  ');
  assert.deepEqual(bodies, ['hi']);
  assert.equal(refreshed, 1);
});

test('sender blocks a second send while in flight', async () => {
  let gate;
  let posts = 0;
  const states = [];
  const sender = createSender({
    post: () => { posts++; return new Promise((r) => { gate = r; }); },
    alert: () => {},
    clearInput: () => {},
    refresh: () => {},
    setBusy: (b) => states.push(b),
  });
  const p1 = sender.send('one');
  const r2 = await sender.send('two');
  assert.equal(r2.sent, false);
  assert.equal(r2.reason, 'busy');
  assert.equal(posts, 1);
  gate({ ok: true, status: 200, json: async () => ({ ok: true }) });
  await p1;
  assert.deepEqual(states, [true, false]);
});

test('sender releases busy flag after network failure', async () => {
  const states = [];
  const sender = createSender({
    post: async () => { throw new Error('offline'); },
    alert: () => {},
    clearInput: () => {},
    refresh: () => {},
    setBusy: (b) => states.push(b),
  });
  await sender.send('x');
  assert.deepEqual(states, [true, false]);
  assert.equal(sender.busy(), false);
});

test('sender ignores blank text', async () => {
  const sender = createSender({
    post: async () => { throw new Error('should not post'); },
    alert: () => {},
    clearInput: () => {},
    refresh: () => {},
  });
  const r = await sender.send('   ');
  assert.equal(r.sent, false);
});

test('sender refuses while agent running', async () => {
  const sender = createSender({
    post: async () => { throw new Error('should not post'); },
    alert: () => {},
    clearInput: () => {},
    refresh: () => {},
    isRunning: () => true,
  });
  const r = await sender.send('x');
  assert.equal(r.sent, false);
  assert.equal(r.reason, 'running');
});

// OCR #970：补齐 #684/#685 的协作路径——refresh 触发的轮询恰好在途时不能丢，
// 以及 post 在 busy 判定之后才落地时不能串到第二次发送上。
test('sender refresh while the poller is in flight still lands a fresh state', async () => {
  let gate;
  let fetches = 0;
  let renders = 0;
  const poller = createPoller({
    fetchState: () => { fetches++; return new Promise((r) => { gate = r; }); },
    render: () => { renders++; },
    onError: () => {},
  });
  const sender = createSender({
    post: async () => ({ ok: true, status: 200, json: async () => ({}) }),
    alert: () => {},
    clearInput: () => {},
    // send() 在 finally 清 busy 之前调 refresh：此时轮询在途，flush 必须排队而不是丢弃。
    refresh: () => { poller.poll(); },
  });
  const inFlight = poller.poll();
  const r = await sender.send('x');
  assert.equal(r.sent, true);
  gate({ ok: true, json: async () => ({}) });
  await inFlight;
  await new Promise((resolve) => setTimeout(resolve, 0));
  assert.equal(fetches, 2);
  assert.equal(renders, 1);
});

test('sender returns busy without consuming the in-flight post result', async () => {
  let gate;
  let cleared = 0;
  const sender = createSender({
    post: () => new Promise((resolve) => { gate = resolve; }),
    alert: () => {},
    clearInput: () => { cleared++; },
    refresh: () => {},
  });
  const p1 = sender.send('one');
  const r2 = await sender.send('two');
  assert.equal(r2.sent, false);
  assert.equal(r2.reason, 'busy');
  // 第一次 post 在 busy 判定之后才落地：仍按原调用返回 sent=true，且只清一次输入框。
  gate({ ok: true, status: 200, json: async () => ({}) });
  const r1 = await p1;
  assert.equal(r1.sent, true);
  assert.equal(cleared, 1);
  assert.equal(sender.busy(), false);
});

// OCR #971：注入回调抛错不能让发送器卡在 busy 或把已分类结果变成 rejection。
test('sender survives a throwing setBusy hook', async () => {
  const sender = createSender({
    post: async () => ({ ok: true, status: 200, json: async () => ({}) }),
    alert: () => {},
    clearInput: () => {},
    refresh: () => {},
    setBusy: () => { throw new Error('boom'); },
  });
  const r = await sender.send('x');
  assert.equal(r.sent, true);
  assert.equal(sender.busy(), false);
});

test('sender treats a throwing isRunning hook as not running', async () => {
  const sender = createSender({
    post: async () => ({ ok: true, status: 200, json: async () => ({}) }),
    alert: () => {},
    clearInput: () => {},
    refresh: () => {},
    isRunning: () => { throw new Error('boom'); },
  });
  const r = await sender.send('x');
  assert.equal(r.sent, true);
});

// #862：成功副作用不能在 try 内，否则 DOM 回调抛错会被重新分类成「发送失败」。
test('sender reports success when a success-path DOM callback throws', async () => {
  const alerts = [];
  const cleared = [];
  const sender = createSender({
    post: async () => ({ ok: true, status: 200, json: async () => ({}) }),
    alert: (m) => alerts.push(m),
    clearInput: () => { cleared.push(1); throw new Error('input node gone'); },
    refresh: () => {},
  });
  const r = await sender.send('hi');
  assert.deepEqual(r, { sent: true });
  assert.deepEqual(alerts, [], 'a DOM failure after delivery must not be reported as 发送失败');
  assert.deepEqual(cleared, [1]);
});

test('sender still refreshes when clearInput throws', async () => {
  let refreshed = 0;
  const sender = createSender({
    post: async () => ({ ok: true, status: 200, json: async () => ({}) }),
    alert: () => {},
    clearInput: () => { throw new Error('input node gone'); },
    refresh: () => { refreshed++; },
  });
  const r = await sender.send('hi');
  assert.equal(r.sent, true);
  assert.equal(refreshed, 1, 'clearInput failing must not skip the refresh');
});

test('sender reports success when refresh throws', async () => {
  const alerts = [];
  const sender = createSender({
    post: async () => ({ ok: true, status: 200, json: async () => ({}) }),
    alert: (m) => alerts.push(m),
    clearInput: () => {},
    refresh: () => { throw new Error('render failed'); },
  });
  const r = await sender.send('hi');
  assert.deepEqual(r, { sent: true });
  assert.deepEqual(alerts, []);
});

test('sender keeps the network classification when a DOM callback throws too', async () => {
  const alerts = [];
  const sender = createSender({
    post: async () => { throw new Error('offline'); },
    alert: (m) => alerts.push(m),
    clearInput: () => { throw new Error('input node gone'); },
    refresh: () => { throw new Error('render failed'); },
  });
  const r = await sender.send('hi');
  assert.deepEqual(r, { sent: false, reason: 'network' });
  assert.equal(alerts.length, 1);
  assert.match(alerts[0], /offline/);
});

test('sender does not run success side effects on HTTP failure', async () => {
  const cleared = [];
  let refreshed = 0;
  const sender = createSender({
    post: async () => ({ ok: false, status: 500, json: async () => ({}) }),
    alert: () => {},
    clearInput: () => cleared.push(1),
    refresh: () => { refreshed++; },
  });
  const r = await sender.send('hi');
  assert.equal(r.sent, false);
  assert.deepEqual(cleared, [], 'failed sends must keep the draft');
  assert.equal(refreshed, 0);
});

test('sender releases busy even when success side effects throw', async () => {
  const states = [];
  const sender = createSender({
    post: async () => ({ ok: true, status: 200, json: async () => ({}) }),
    alert: () => {},
    clearInput: () => { throw new Error('input node gone'); },
    refresh: () => { throw new Error('render failed'); },
    setBusy: (b) => states.push(b),
  });
  const r = await sender.send('hi');
  assert.equal(r.sent, true);
  assert.deepEqual(states, [true, false]);
  assert.equal(sender.busy(), false);
});

test('sender tolerates non-JSON body', async () => {
  const alerts = [];
  const sender = createSender({
    post: async () => ({ ok: false, status: 502, json: async () => { throw new Error('bad json'); } }),
    alert: (m) => alerts.push(m),
    clearInput: () => {},
    refresh: () => {},
  });
  const r = await sender.send('x');
  assert.equal(r.sent, false);
  assert.match(alerts[0], /502/);
});

// ---------------------------------------------------------------- #685 停止提示
test('stopErrorMessage stays silent on a successful stop', () => {
  assert.equal(stopErrorMessage({ ok: true, status: 200 }, {}), '');
  // body 解析成 null 时按空对象处理，不能因访问 .error 抛错。
  assert.equal(stopErrorMessage({ ok: true, status: 200 }, null), '');
});

test('stopErrorMessage reports HTTP failure with status', () => {
  assert.equal(stopErrorMessage({ ok: false, status: 503 }, {}), '停止失败（HTTP 503）');
});

test('stopErrorMessage prefers the server error field', () => {
  assert.equal(stopErrorMessage({ ok: false, status: 503 }, { error: '正在运行中' }), '正在运行中');
  assert.equal(stopErrorMessage({ ok: true, status: 200 }, { error: '正在运行中' }), '正在运行中');
});

test('stopErrorMessage handles a missing response defensively', () => {
  // 唯一调用方总传真实 Response，这里固定住防御分支，避免以后误删或误改。
  assert.equal(stopErrorMessage(undefined, {}), '停止失败（HTTP ?）');
});

test('httpFailureMessage prefers server error, then status', () => {
  assert.equal(httpFailureMessage('发送失败', { ok: false, status: 502 }, {}), '发送失败（HTTP 502）');
  assert.equal(httpFailureMessage('发送失败', { ok: false, status: 502 }, { error: 'boom' }), 'boom');
  assert.equal(httpFailureMessage('发送失败', { ok: true, status: 200 }, {}), '');
});

// ---------------------------------------------------------------- 停止编排（createStopper）
test('stopper notifies on HTTP failure and still refreshes', async () => {
  const notes = [];
  let refreshed = 0;
  const stopper = createStopper({
    request: async () => ({ ok: false, status: 503, json: async () => ({ error: '内核未就绪' }) }),
    notify: (m) => notes.push(m),
    onNetworkError: () => { throw new Error('HTTP 失败不应置断线态'); },
    refresh: () => { refreshed++; },
  });
  const r = await stopper.stop();
  assert.equal(r.ok, false);
  assert.equal(r.stopped, false);
  assert.deepEqual(notes, ['内核未就绪']);
  assert.equal(refreshed, 1);
});

test('stopper stays silent and mirrors the server stopped flag on success', async () => {
  const notes = [];
  let refreshed = 0;
  const stopper = createStopper({
    request: async () => ({ ok: true, status: 200, json: async () => ({ ok: true, stopped: true }) }),
    notify: (m) => notes.push(m),
    refresh: () => { refreshed++; },
  });
  const r = await stopper.stop();
  assert.equal(r.ok, true);
  assert.equal(r.stopped, true);
  assert.deepEqual(notes, []);
  assert.equal(refreshed, 1);
});

test('stopper reports ok but stopped=false for an idempotent no-op', async () => {
  const notes = [];
  const stopper = createStopper({
    request: async () => ({ ok: true, status: 200, json: async () => ({ ok: true, stopped: false }) }),
    notify: (m) => notes.push(m),
    refresh: () => {},
  });
  const r = await stopper.stop();
  // 无事可停：请求成功但服务端 stopped=false，不能冒充「已停」。
  assert.equal(r.ok, true);
  assert.equal(r.stopped, false);
  assert.deepEqual(notes, []);
});

test('stopper marks offline and notifies on network error', async () => {
  const notes = [];
  let offline = 0;
  let refreshed = 0;
  const stopper = createStopper({
    request: async () => { throw new Error('offline'); },
    notify: (m) => notes.push(m),
    onNetworkError: () => { offline++; },
    refresh: () => { refreshed++; },
  });
  const r = await stopper.stop();
  assert.equal(r.ok, false);
  assert.equal(r.stopped, false);
  assert.deepEqual(notes, ['停止失败：offline']);
  assert.equal(offline, 1);
  assert.equal(refreshed, 1);
});

test('stopper does not misclassify a throwing notifier as a network error', async () => {
  let offline = 0;
  const stopper = createStopper({
    request: async () => ({ ok: false, status: 503, json: async () => ({ error: '失败' }) }),
    notify: () => { throw new Error('alert blocked'); },
    onNetworkError: () => { offline++; },
    refresh: () => {},
  });
  // notifier 在 try 之外调用：它抛错向外传播，但绝不能被算成网络异常。
  await assert.rejects(stopper.stop(), /alert blocked/);
  assert.equal(offline, 0);
});

// ---------------------------------------------------------------- readJson / 网络错误文案
test('readJson parses JSON and tolerates non-JSON bodies', async () => {
  assert.deepEqual(await readJson({ json: async () => ({ ok: true }) }), { ok: true });
  assert.deepEqual(await readJson({ json: async () => { throw new Error('bad json'); } }), {});
  // `null` 是合法 JSON：Response.json() 会成功返回 null（不抛错），必须兜成空对象，
  // 否则 createSender 里的 `j.error` 会抛 TypeError、把本可按状态码诊断的失败盖成网络错误。
  assert.deepEqual(await readJson({ json: async () => null }), {});
});

test('failureMessage formats network errors consistently', () => {
  assert.equal(failureMessage('停止失败', new Error('offline')), '停止失败：offline');
  assert.equal(failureMessage('发送失败', null), '发送失败：网络错误');
  assert.equal(failureMessage('切换失败', {}), '切换失败：网络错误');
});
