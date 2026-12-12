/**
 * HLC（混合逻辑时钟）原语（S2-0101）：跨端唯一实现。
 *
 * 格式 `PPPPPPPPPPPPPPP:CCCCCC:node`：15 位物理毫秒 + 6 位计数器 + 节点 ID。
 * 全序 = 物理毫秒 → 计数器 → 节点 ID（码点序），**不是** localeCompare。
 *
 * 依赖方向：本文件只依赖 node 内置能力，位于 `contracts/`；
 * `pa/schema.mjs`、`core/domain.mjs`、`sync/cursors.mjs` 一律从这里取得时钟，
 * 不得各自实现格式、解析或比较规则（CONTRACT.md §9）。
 */

export const HLC_PATTERN = /^(\d{15}):(\d{6}):([A-Za-z0-9_.-]+)$/;
export const HLC_MAX_PHYSICAL = 999_999_999_999_999;
export const HLC_MAX_COUNTER = 999_999;

/** 码点序比较；不使用 localeCompare，避免跨端/跨 locale 排序漂移。 */
export function compareStrings(a, b) {
  if (a === b) return 0;
  return a < b ? -1 : 1;
}

export function formatHlc({ physical, counter = 0, nodeId }) {
  if (!Number.isSafeInteger(physical) || physical < 0 || physical > HLC_MAX_PHYSICAL) {
    throw new Error(`invalid HLC physical: ${physical}`);
  }
  if (!Number.isInteger(counter) || counter < 0 || counter > HLC_MAX_COUNTER) {
    throw new Error(`invalid HLC counter: ${counter}`);
  }
  if (typeof nodeId !== "string" || nodeId.length === 0 || nodeId.includes(":")) {
    throw new Error(`invalid HLC nodeId: ${String(nodeId)}`);
  }
  return `${String(physical).padStart(15, "0")}:${String(counter).padStart(6, "0")}:${nodeId}`;
}

export function parseHlc(hlc) {
  if (typeof hlc !== "string") throw new Error("hlc must be a string");
  const match = HLC_PATTERN.exec(hlc);
  if (!match) throw new Error(`invalid HLC: ${hlc}`);
  return { physical: Number(match[1]), counter: Number(match[2]), node: match[3] };
}

export function compareHlc(a, b) {
  const left = parseHlc(a);
  const right = parseHlc(b);
  if (left.physical !== right.physical) return left.physical < right.physical ? -1 : 1;
  if (left.counter !== right.counter) return left.counter < right.counter ? -1 : 1;
  return compareStrings(left.node, right.node);
}

export function tsForHlc(hlc) {
  return new Date(parseHlc(hlc).physical).toISOString();
}

/**
 * 混合逻辑时钟：单调、可观察远端 HLC，保证并发消息有确定顺序。
 * now 可注入，测试中不依赖真实时间。
 */
export function createHybridClock({ nodeId, now = () => Date.now() } = {}) {
  if (typeof nodeId !== "string" || nodeId.length === 0) {
    throw new Error("createHybridClock requires nodeId");
  }
  if (typeof now !== "function") throw new Error("createHybridClock requires now()");
  let lastPhysical = -1;
  let counter = 0;

  function tick() {
    const wall = Number(now());
    if (!Number.isFinite(wall)) throw new Error("clock.now() must return a finite millisecond value");
    if (wall > lastPhysical) {
      lastPhysical = wall;
      counter = 0;
    } else {
      counter += 1;
      if (counter > HLC_MAX_COUNTER) {
        lastPhysical += 1;
        counter = 0;
      }
    }
    return formatHlc({ physical: lastPhysical, counter, nodeId });
  }

  return {
    nodeId,
    now: tick,
    observe(remoteHlc) {
      const remote = parseHlc(remoteHlc);
      if (remote.physical > lastPhysical) {
        lastPhysical = remote.physical;
        counter = remote.counter;
      } else if (remote.physical === lastPhysical && remote.counter > counter) {
        counter = remote.counter;
      }
      return lastPhysical < 0 ? null : formatHlc({ physical: lastPhysical, counter, nodeId });
    },
    current() {
      return lastPhysical < 0 ? null : formatHlc({ physical: lastPhysical, counter, nodeId });
    },
  };
}