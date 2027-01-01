// Coda Web 前端的纯逻辑层：不碰 DOM，便于 node --test 直接驱动。
// index.html 只负责把这些函数的结果贴到页面上。
//
// 拆出来的原因（对应 issue）：
//   #682 无变化判定只看条数，而 /api/state 只回最后 200 条，窗口滑动后条数恒定。
//   #683 运行中每 1.5s 整表重建，选中文字与滚动位置一起被冲掉。
//   #684 poll() 同时被定时链与 send()/stop() 调用，无单飞与乱序保护。
//   #685 结果未知就清空输入框，且请求在途时按钮仍可点。
//   #686 指示灯恒为 on，断线时仍是绿的。

/**
 * 快照指纹。必须覆盖四种变化：条数变、窗口滑动（条数不变但首条换了）、
 * 末条文本原地增长（流式输出）、以及任意位置消息的原地更新（OCR #819：
 * planRender 支持 update 任意下标，早先的工具结果消息补齐时末条可能没变，
 * 只看首末会让 UI 停在旧内容）。对全部消息的文本逐字符做一遍折叠摘要。
 */
export function snapshotSig(msgs) {
  const list = msgs || [];
  if (list.length === 0) return '0::';
  const first = list[0];
  const last = list[list.length - 1];
  const text = last.text || '';
  let digest = 0;
  for (let i = 0; i < list.length; i++) {
    const t = list[i].text || '';
    // 逐字符折叠：只看长度+末字符会漏掉保长改中部的原地更新（#819 的
    // 工具结果补齐恰好就是这种形态）；逐字符覆盖任意位置的改动与 id 无关的
    // 文本差异，仍是纯整数运算且不复制文本。
    for (let k = 0; k < t.length; k++) {
      digest = (digest * 31 + t.charCodeAt(k)) | 0;
    }
  }
  return [
    list.length,
    first.id ?? '',
    last.id ?? '',
    last.ts ?? '',
    text.length,
    text.slice(-32),
    digest,
  ].join('|');
}

/**
 * 计算增量渲染计划。
 * rebuild=true 表示必须整表重建（窗口滑动、条数变少、id 序列错位）；
 * 否则给出需要追加的消息与需要就地改文本的消息，调用方只动这些节点。
 */
export function planRender(prev, next) {
  const a = prev || [];
  const b = next || [];
  if (b.length < a.length) return { rebuild: true, append: [], update: [] };
  for (let i = 0; i < a.length; i++) {
    // /api/state 的每条消息都带 id（服务端对缺 id 消息合成稳定 id，见
    // WebUiHost.stateJson/ZParse）。两侧都缺 id 时 `undefined !== undefined`
    // 恒为 false，同长窗口滑动会被误判成就地更新——显式把缺 id 当作对不
    // 上，按错位整表重建，宁可重建也不静默错位。
    if (!a[i].id || !b[i].id || a[i].id !== b[i].id) {
      return { rebuild: true, append: [], update: [] };
    }
  }
  const update = [];
  for (let i = 0; i < a.length; i++) {
    if ((a[i].text || '') !== (b[i].text || '')) update.push(b[i]);
  }
  return { rebuild: false, append: b.slice(a.length), update };
}

/** 指示灯只跟真实轮询结果与内核就绪态走。 */
export function dotOn({ ok, state }) {
  if (!ok) return false;
  return !state || state.kernelReady !== false;
}

/** 轮询间隔：运行中 1.5s、空闲 3s；页面隐藏时退到 15s，别在后台空转。 */
export function nextDelay({ running, hidden }) {
  if (hidden) return 15000;
  return running ? 1500 : 3000;
}

/**
 * 单飞轮询器。in-flight 期间的重复调用直接丢弃并返回 `{ skipped: true }`，
 * 但会记下这次被丢弃的刷新（send()/stop() 触发的立即刷新就落在这条路径上）：
 * 那次请求发出在写入之前，它的快照并不包含新状态（刚发出的消息 / 刚翻回
 * false 的运行态），直接丢掉要等下一个定时 tick（1.5s 运行 / 3s 空闲）才补上。
 * 在途请求落地后用微任务立即补刷一次，让立即刷新真正生效。
 *
 * 因为同一时刻最多只有一个请求在飞，响应必然按发出顺序落地，
 * 不需要再记序号做乱序保护（旧代码里的 `mine < applied` 分支不可达）。
 */
export function createPoller({ fetchState, render, onError }) {
  let inFlight = false;
  let pending = false;
  async function poll() {
    if (inFlight) {
      pending = true;
      return { skipped: true };
    }
    inFlight = true;
    try {
      const r = await fetchState();
      if (!r || !r.ok) {
        // onError 由调用方注入：若它抛错，会被下面的 catch 再调一次并可能
        // 让 poll() reject，打断「await poll() 后再 schedule()」的定时链。
        // 与 finally 里的补刷一样显式吞掉，把失败限死在 onError 内。
        try { onError(new Error('状态请求失败（HTTP ' + (r ? r.status : '?') + '）')); } catch (_) {}
        return { ok: false };
      }
      const state = await r.json();
      render(state);
      return { ok: true, state };
    } catch (e) {
      // 同上：onError 自身抛错不能让 poll() reject。
      try { onError(e); } catch (_) {}
      return { ok: false, error: e };
    } finally {
      inFlight = false;
      if (pending) {
        pending = false;
        // onError 由调用方注入，若其抛出，这个未被 await 的 promise 会变成
        // unhandled rejection；且 index.html 的定时链是 await poll() 后再
        // schedule()，poll 一旦 reject 轮询链会永久停掉。显式吞掉，把失败
        // 限死在 onError 内。
        queueMicrotask(() => { poll().catch(() => {}); });
      }
    }
  }
  return { poll, inFlight: () => inFlight };
}

/**
 * 读响应体的 JSON，容忍非 JSON（解析失败或空响应）：一律退化成空对象 {}。
 * 发送、停止失败判定与停止请求共用这条容忍策略，避免各调用点各自
 * `r.json().catch(() => ({}))` / `j && j.error` 分散后对契约理解不一致。
 *
 * 注意 `Response.json()` 对 `null` 这样的合法 JSON 体是成功返回 `null`（不抛错），
 * 所以这里也要兜住 null，否则调用方的 `j.error` 会抛 TypeError，把可诊断的
 * HTTP 失败盖成一条笼统的「网络错误」。
 */
export async function readJson(r) {
  try {
    return (await r.json()) ?? {};
  } catch {
    return {};
  }
}

/**
 * 网络层失败的提示文案：收、发两侧（createSender 的 catch 与 index.html 的 stop()）
 * 共用，避免「发送失败」「停止失败」两处各写一份、改文案时只改到一处。
 * HTTP 层失败（带状态码或服务端 error 字段）仍走 stopErrorMessage / sender 的分支。
 */
export function failureMessage(prefix, e) {
  return prefix + '：' + (e && e.message ? e.message : '网络错误');
}

/**
 * HTTP 层失败的提示文案：HTTP 非 2xx 或服务端带 error 字段时给出可诊断的原因，
 * 无需提示（成功）时返回空串。createSender 与 stopErrorMessage 共用，避免
 * 「发送失败（HTTP …）」「停止失败（HTTP …）」两处各自拼装、改格式时只改到一处。
 */
export function httpFailureMessage(prefix, r, j) {
  const err = (j && j.error) || '';
  if (!r || !r.ok || err) {
    return err || prefix + '（HTTP ' + (r ? r.status : '?') + '）';
  }
  return '';
}

/**
 * 发送器。成功且提交后未编辑才清空输入框；失败保留原文并给出可诊断的原因。
 * 在途时拒绝第二次发送，避免服务端回「Agent 正在运行中，请先停止」。
 *
 * 分类与副作用分两步（#862）：先在 try 里只判定网络/HTTP 结果，成功副作用
 * （clearInput/refresh）放到受保护区域之外执行。早先它们写在 try 内，DOM
 * 回调抛错会被 catch 重新分类成「网络失败」，而服务端其实已收下消息、
 * 输入框甚至已清空，用户看到「发送失败」就会重发。
 */
export function createSender({ post, alert, clearInput, refresh, setBusy, isRunning }) {
  let busy = false;
  // 按 input 事件计数，改完又改回相同内容也算新草稿（#1155）。
  let inputRevision = 0;
  function onInput() { inputRevision++; }
  const busyTo = (v) => {
    busy = v;
    // 与 alert/clearInput/refresh 一致：注入的 setBusy 抛错不能让 busy 卡死，
    // 也不能把已分类的返回值变成 rejection（否则调用方可能重发已送达的消息）。
    if (setBusy) {
      try { setBusy(v); } catch (_) {}
    }
  };
  async function send(raw) {
    const text = (raw || '').trim();
    if (!text) return { sent: false, reason: 'empty' };
    // isRunning 同样是注入回调：它抛错时若直接冒泡，send() 会变成一个没有
    // 分类的 rejection，调用方既不知道消息是否发出、也拿不到 'running' 语义。
    let running = false;
    try {
      running = !!(isRunning && isRunning());
    } catch (_) {}
    if (running) return { sent: false, reason: 'running' };
    if (busy) return { sent: false, reason: 'busy' };
    const submittedRevision = inputRevision;
    busyTo(true);
    try {
      // 内层 try 只做「请求 + 分类」（#862）：成功副作用留在它之外，DOM 回调
      // 抛错就不会被下面的 catch 当成网络异常。早先 clearInput/refresh 写在
      // 这个 try 里，任一 DOM 回调抛错都会提示「发送失败」，而服务端其实已
      // 收下消息、输入框甚至已清空，用户照着提示就会重发。
      let outcome;
      try {
        const r = await post(text);
        const j = await readJson(r);
        // HTTP 层失败文案与停止侧共用同一套拼装（服务端 error 优先，其次状态码）。
        const msg = httpFailureMessage('发送失败', r, j);
        if (msg) {
          // alert 同样由调用方注入：若它抛错会被下面的 catch 重新分类成
          // 「网络失败」，把可诊断的 HTTP 失败盖成断线文案。兜住，分类保持不变。
          try { alert(msg); } catch (_) {}
          outcome = { sent: false, reason: 'error' };
        } else {
          outcome = { sent: true };
        }
      } catch (e) {
        // alert 同样由调用方注入：兜住，保证网络失败也稳定返回
        // { sent: false, reason: 'network' }——否则它抛错会让 send() reject，
        // 调用方（未 await/catch）拿到 unhandled rejection 还丢掉失败分类。
        try { alert(failureMessage('发送失败', e)); } catch (_) {}
        outcome = { sent: false, reason: 'network' };
      }
      // 分类已定：只有确认送达才跑成功副作用，且两个回调各自兜一层——
      // 一个抛错既不能反转分类，也不能把另一个一起跳过（#862）。
      if (outcome.sent) {
        if (inputRevision === submittedRevision) {
          try { clearInput(); } catch (_) {}
        }
        try { refresh(); } catch (_) {}
      }
      return outcome;
    } finally {
      // busy 在成功副作用之后才放开，与刷新时序保持一致（#970）。
      busyTo(false);
    }
  }
  return { send, onInput, busy: () => busy };
}

/**
 * 停止请求的失败提示：HTTP 非 2xx、服务端带 error 字段时给出可诊断的原因，
 * 正常停止返回空串表示不需要提示。保留为独立导出（既有测试直接驱动它）。
 */
export function stopErrorMessage(r, j) {
  return httpFailureMessage('停止失败', r, j);
}

/**
 * 停止器：把停止请求的编排（发请求、读 JSON、区分 HTTP 失败与网络异常、
 * 结束后刷新运行态）从 DOM 层抽出来，index.html 只注入依赖，node --test
 * 可覆盖整条停止路径（失败时是否 notify、网络异常时是否置断线态、是否刷新）。
 */
export function createStopper({ request, notify, onNetworkError, refresh }) {
  async function stop() {
    let ok = false;
    let j = {};
    let message = '';
    try {
      const r = await request();
      j = await readJson(r);
      message = stopErrorMessage(r, j);
      ok = !message;
    } catch (e) {
      // 这里只兜请求/网络异常。onNetworkError 同样由调用方注入：若它自身抛错，
      // 会从 catch 里逃出去让 stop() reject，丢掉 finally 之后的 notify 与
      // { ok, stopped } 返回值。与 poller 的 onError 一样兜住，把失败限死在钩子内。
      try { if (onNetworkError) onNetworkError(); } catch (_) {}
      message = failureMessage('停止失败', e);
    } finally {
      // 不论成败都刷新一次，让运行态/按钮跟随服务端真实状态。
      // refresh 同样由调用方注入：若在 finally 里抛错，会盖掉返回值并跳过
      // 下面的 notify，所以也兜住。
      try { if (refresh) refresh(); } catch (_) {}
    }
    // 提示放到 try/catch 之外：注入的 notifier 若抛错，不再影响失败分类。
    // 该传播行为是既有契约（tools/test_webui_client.mjs
    // 'stopper does not misclassify a throwing notifier as a network error'
    // 断言 stop() 以 notifier 的错误 reject）：分类不受影响，同时让调用方
    // 感知通知失败，而不是静默吞掉。
    if (message) notify(message);
    // 与服务端契约对齐：ok 表示请求本身成功；stopped 取服务端的 stopped 字段
    // （无事可停时服务端回 ok:true / stopped:false），不要用「无 error」冒充已停。
    return { ok, stopped: j.stopped === true };
  }
  return { stop };
}
