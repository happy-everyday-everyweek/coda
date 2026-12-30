#!/usr/bin/env node
/**
 * S2-RUST-006 / S2-0209：核心领域模块的「实现归属」边界检查。
 *
 * 验收要求原文：Given 新功能（目标/记忆/SSH/容器/配置）；When 检查实现归属；
 * Then 领域逻辑在 Rust 核心，不只新增在 Node 参考实现。
 *
 * 这条要求没法靠「读代码觉得差不多」来满足，得有个可执行的判定。做法是维护一份清单：
 * 每个 Node 领域模块必须显式标注它的 Rust 对应物与迁移状态。新增 Node 模块而不登记，
 * 或者标了 `rust` 却找不到对应文件，脚本就失败——这样「只在 Node 加功能」会被挡下来。
 *
 * 状态语义：
 *   - `rust`      领域逻辑已在 Rust 实现，Node 保留为参考实现；
 *   - `reference` Node 仍是唯一实现，且**明确记录**了理由与后续任务（迁移未完成的部分）；
 *   - `shared`    纯契约/常量，两端共用同一份定义，没有独立领域逻辑。
 *
 * 用法：node platform/tools/core-boundary.mjs [--check]
 */
import { existsSync, readdirSync } from "node:fs";
import { dirname, join, relative } from "node:path";
import { fileURLToPath } from "node:url";

const here = dirname(fileURLToPath(import.meta.url));
const platformRoot = join(here, "..");
const repoRoot = join(platformRoot, "..");

/**
 * 清单：Node 模块 → Rust 对应物 → 状态。
 *
 * `rustPaths` 是相对 `platform/core-rs/crates/` 的路径；`reference` 状态下可以为空，
 * 但必须写 `reason`，把「为什么还没迁」和「归哪个任务」讲清楚，不能留空。
 */
const BOUNDARY = {
  "core/domain.mjs": {
    status: "rust",
    rustPaths: ["core-domain/src/lib.rs"],
    note: "会话/回合/运行/交互等实体校验与状态机",
  },
  "core/journal.mjs": {
    status: "rust",
    rustPaths: ["core-journal/src/lib.rs"],
    note: "事件日志与投影（S2-0203）",
  },
  "core/receipts.mjs": {
    status: "rust",
    rustPaths: ["core-journal/src/receipts.rs"],
    note: "命令收据状态机（S2-0203）",
  },
  "core/recovery.mjs": {
    status: "rust",
    rustPaths: ["core-journal/src/recovery.rs"],
    note: "崩溃恢复与 unknown 收口（S2-0203）",
  },
  "core/artifacts.mjs": {
    status: "rust",
    rustPaths: ["core-journal/src/artifacts.rs"],
    note: "成果内容寻址与分块（S2-0205）",
  },
  "core/workspace.mjs": {
    status: "rust",
    rustPaths: ["core-journal/src/workspace.rs"],
    note: "工作区路径归一化（S2-0205）",
  },
  "core/terminal.mjs": {
    status: "rust",
    rustPaths: ["core-journal/src/terminal.rs"],
    note: "终端管道与环形缓冲；真实 PTY 未实现（S2-0205）",
  },
  "core/supervisor.mjs": {
    status: "rust",
    rustPaths: ["core-journal/src/supervisor.rs"],
    note: "Agent 监督器：秘密剥离、有界缓冲（S2-0205）",
  },
  "core/mock.mjs": {
    status: "rust",
    rustPaths: ["core-journal/src/adapter.rs"],
    note: "Mock 适配器（CORE-106）",
  },
  "core/notifications.mjs": {
    status: "rust",
    rustPaths: ["core-journal/src/lib.rs"],
    note: "通知投影随事件投影一起迁移（S2-0203）",
  },
  "core/diagnostics.mjs": {
    status: "rust",
    rustPaths: ["core-journal/src/rpc.rs"],
    note: "诊断响应随 RPC 分派迁移（S2-0204）",
  },
  "core/errors.mjs": {
    status: "shared",
    rustPaths: ["core-domain/src/lib.rs"],
    note: "错误码为纯常量，两端同源",
  },
  "core/eventbus.mjs": {
    status: "reference",
    rustPaths: [],
    reason: "进程内订阅分发；Rust 侧 subscribe 已在 rpc.rs 覆盖协议语义，进程内总线形态随 S2-0208 切换时再定",
  },
  "core/lifecycle.mjs": {
    status: "reference",
    rustPaths: ["core-journal/src/runtime.rs"],
    reason: "启动组装已迁（runtime.rs），服务托管形态依赖 S2-0301 的用户级后台服务设计",
  },
  "core/maintenance.mjs": {
    status: "reference",
    rustPaths: [],
    reason: "维护任务（清理/压缩）尚未迁移，归 S2-0303 升级与数据迁移",
  },
  "core/server.mjs": {
    status: "reference",
    rustPaths: ["core-journal/src/rpc.rs"],
    reason: "消息→响应纯分派已迁；传输层 Node 也只有 stdio，WebSocket 待决策",
  },
  "core/index.mjs": {
    status: "shared",
    rustPaths: [],
    note: "模块聚合入口，无独立领域逻辑",
  },
  "contracts/events.mjs": {
    status: "rust",
    rustPaths: ["core-domain/src/lib.rs"],
    note: "事件 kind 与校验（validate_event）",
  },
  "contracts/commands.mjs": {
    status: "rust",
    rustPaths: ["core-domain/src/lib.rs", "core-journal/src/commands.rs"],
    note: "命令 kind/状态机与分派",
  },
  "contracts/receipts.mjs": {
    status: "rust",
    rustPaths: ["core-domain/src/lib.rs"],
    note: "收据状态映射（Android 名 ↔ canonical）",
  },
  "contracts/ids.mjs": {
    status: "rust",
    rustPaths: ["core-domain/src/lib.rs"],
    note: "ID 前缀、状态枚举与 isIdOf 规则",
  },
  "contracts/hlc.mjs": {
    status: "rust",
    rustPaths: ["pa-contract/src/lib.rs"],
    note: "HLC 格式化与解析",
  },
  "contracts/pa.mjs": {
    status: "rust",
    rustPaths: ["pa-contract/src/lib.rs", "core-sync/src/lib.rs"],
    note: "PA 消息校验、全序、合并与同步原语",
  },
  "contracts/pa-compat.mjs": {
    status: "rust",
    rustPaths: ["core-sync/src/migrate.rs"],
    note: "旧形状检测与 canonical 映射",
  },
  "contracts/rpc.mjs": {
    status: "rust",
    rustPaths: ["core-journal/src/rpc.rs"],
    note: "RPC 信封、错误码与方法表",
  },
  "contracts/capabilities.mjs": {
    status: "rust",
    rustPaths: ["core-journal/src/adapter.rs"],
    note: "能力声明形状",
  },
  "contracts/adapter.mjs": {
    status: "rust",
    rustPaths: ["core-journal/src/adapter.rs"],
    note: "适配器接口契约",
  },
  "pa/store.mjs": {
    status: "rust",
    rustPaths: ["core-journal/src/pa_store.rs"],
    note: "PA 存储层（独立 pa.sqlite）",
  },
  "pa/canonical-migrate.mjs": {
    status: "rust",
    rustPaths: ["core-sync/src/migrate.rs", "core-journal/src/pa_migrate.rs"],
    note: "迁移计划与落库/回滚",
  },
  "pa/schema.mjs": {
    status: "rust",
    rustPaths: ["pa-contract/src/lib.rs", "core-sync/src/migrate.rs"],
    note: "PA 形状、HLC、ID 映射",
  },
  "sync/cursors.mjs": {
    status: "rust",
    rustPaths: ["core-sync/src/lib.rs"],
    note: "同步确定性原语（S2-0201）",
  },

  /* ---------------------------------------------------------- PA 其余模块 */

  "pa/merge.mjs": {
    status: "rust",
    rustPaths: ["pa-contract/src/lib.rs", "core-sync/src/lib.rs"],
    note: "PA 合并与全序（合并规则在 pa-contract，同步原语在 core-sync）",
  },
  "pa/migration.mjs": {
    status: "rust",
    rustPaths: ["core-sync/src/migrate.rs", "core-journal/src/pa_migrate.rs"],
    note: "旧 Android messages.json 导出迁移，与 canonical 迁移共用同一套映射与落库",
  },
  "pa/audit.mjs": {
    status: "rust",
    rustPaths: ["core-journal/src/pa_audit.rs", "core-journal/src/pa_store.rs"],
    note: "PA 自主提示、一次性确认与行动审计（PA-105），含参数摘要脱敏与 Node 对拍",
  },
  "pa/runner.mjs": {
    status: "reference",
    rustPaths: [],
    reason: "PA 运行时编排（planner/reply 调用），依赖真实 Agent provider 接入，属 S2-0205 未完成项",
  },
  "pa/tools.mjs": {
    status: "reference",
    rustPaths: [],
    reason: "PA 工具调用封装，依赖 runner 与真实 provider，随 S2-0205 一起迁",
  },
  "pa/index.mjs": {
    status: "shared",
    rustPaths: [],
    note: "模块聚合入口，无独立领域逻辑",
  },

  /* -------------------------------------------------------- sync 其余模块 */

  "sync/storage.mjs": {
    status: "rust",
    rustPaths: ["core-journal/src/pa_store.rs"],
    note: "同步侧持久化复用 PA 存储层",
  },
  "sync/artifacts.mjs": {
    status: "rust",
    rustPaths: ["core-journal/src/artifacts.rs"],
    note: "成果同步（内容寻址、分块、断点续传）",
  },
  "sync/commands-queue.mjs": {
    status: "reference",
    rustPaths: [],
    reason: "跨节点命令队列与审批竞争；Rust 侧命令收据已有（receipts.rs），队列调度归 S2-0208 切换时补",
  },
  "sync/identity.mjs": {
    status: "reference",
    rustPaths: [],
    reason: "ed25519 设备身份、指纹、配对与撤销。Rust 侧未实现；与 Android 加密方向是同一个产品决策点（S2-0402）",
  },
  "sync/pairing.mjs": {
    status: "reference",
    rustPaths: [],
    reason: "二维码/短码配对流程，依赖 identity，随 S2-0402 决策一起定",
  },
  "sync/crypto.mjs": {
    status: "reference",
    rustPaths: [],
    reason: "传输加密与密钥协商，受 ADR-0006 零运行时依赖约束，属 S2-0402/0403 决策点",
  },
  "sync/transport.mjs": {
    status: "reference",
    rustPaths: [],
    reason: "节点间传输（TCP/WebSocket）；Rust 侧只有 stdio，WebSocket 待决策（S2-0204）",
  },
  "sync/discovery.mjs": {
    status: "reference",
    rustPaths: [],
    reason: "局域网节点发现，依赖 transport 形态，随 S2-0204/0208 定",
  },
  "sync/android-node.mjs": {
    status: "reference",
    rustPaths: [],
    reason: "Android 节点桥（明文 TCP + 对称 token），需真机验证，归 S2-0407 环境",
  },
  "sync/interactions-sync.mjs": {
    status: "reference",
    rustPaths: [],
    reason: "交互（审批/提问）跨节点同步，依赖 commands-queue",
  },
  "sync/reliability.mjs": {
    status: "reference",
    rustPaths: [],
    reason: "重连/重试/背压策略，依赖 transport 与 commands-queue",
  },
  "sync/perf.mjs": {
    status: "reference",
    rustPaths: [],
    reason: "同步性能度量与批量调优，依赖 transport 落地后再做",
  },
  "sync/sync-service.mjs": {
    status: "reference",
    rustPaths: [],
    reason: "同步服务编排入口，依赖上述 transport/queue/reliability",
  },
  "sync/index.mjs": {
    status: "shared",
    rustPaths: [],
    note: "模块聚合入口，无独立领域逻辑",
  },
};

/** 清单里提到、但 Node 侧不存在的模块（防止清单腐烂成臆造条目）。 */
function actualNodeModules() {
  const out = [];
  for (const [dir, prefix] of [["core", "core/"], ["contracts", "contracts/"], ["pa", "pa/"], ["sync", "sync/"]]) {
    const full = join(platformRoot, dir);
    if (!existsSync(full)) continue;
    for (const name of readdirSync(full)) {
      if (name.endsWith(".mjs")) out.push(`${prefix}${name}`);
    }
  }
  return out.sort();
}

function main() {
  const problems = [];
  const actual = actualNodeModules();
  const declared = Object.keys(BOUNDARY).sort();

  // 1. Node 侧每个领域模块都必须登记，否则「只在 Node 加功能」会漏过去。
  for (const module of actual) {
    if (!BOUNDARY[module]) {
      problems.push(`未登记实现归属：platform/${module}（请在 core-boundary.mjs 的 BOUNDARY 里声明状态与 Rust 对应物）`);
    }
  }

  // 2. 清单里不能有已删除的模块。
  for (const module of declared) {
    if (!actual.includes(module)) {
      problems.push(`清单条目已失效：platform/${module} 不存在`);
    }
  }

  // 3. 标了 rust/shared 的必须有真实存在的 Rust 文件；标 reference 的必须写理由。
  for (const [module, entry] of Object.entries(BOUNDARY)) {
    if (entry.status === "reference") {
      if (!entry.reason || entry.reason.trim().length < 10) {
        problems.push(`platform/${module} 标为 reference 但没有写清理由`);
      }
      continue;
    }
    // `shared` 是纯聚合入口/常量，可以没有独立 Rust 文件；`rust` 必须有。
    if (entry.status === "shared" && (!entry.rustPaths || entry.rustPaths.length === 0)) {
      continue;
    }
    if (!Array.isArray(entry.rustPaths) || entry.rustPaths.length === 0) {
      problems.push(`platform/${module} 标为 ${entry.status} 但没有列出 Rust 对应文件`);
      continue;
    }
    for (const rustPath of entry.rustPaths) {
      const full = join(platformRoot, "core-rs", "crates", rustPath);
      if (!existsSync(full)) {
        problems.push(`platform/${module} 声明的 Rust 文件不存在：crates/${rustPath}`);
      }
    }
  }

  const counts = { rust: 0, reference: 0, shared: 0 };
  for (const entry of Object.values(BOUNDARY)) counts[entry.status] += 1;

  if (problems.length > 0) {
    console.error("核心实现归属边界检查失败：");
    for (const problem of problems) console.error(`  - ${problem}`);
    process.exit(1);
  }

  console.log(
    `核心实现归属检查通过：${declared.length} 个模块（Rust 已实现 ${counts.rust}、` +
      `Node 独占 ${counts.reference}、共用契约 ${counts.shared}）`,
  );
  for (const [module, entry] of Object.entries(BOUNDARY)) {
    if (entry.status === "reference") {
      console.log(`  未迁移：platform/${module} —— ${entry.reason}`);
    }
  }
}

main();
