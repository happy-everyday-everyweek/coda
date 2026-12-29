# ADR-0006：Node 参考核心迁移到 Rust 的边界、先行条件与回滚

- 状态：Proposed（只批准「先契约后实现」的迁移顺序；尚无任何模块完成迁移，不产生 S2-RUST-* 通过结论）
- 日期：2026-12-06
- 对应任务：S2-0201
- 对应验收：S2-RUST-001 / 002 / 003 / 004 / 005 / 006 / 007
- 关联文档：[SPEC-S2](../desktop-agent-platform/SPEC-S2.md) §3.4、[ACCEPTANCE-S2](../desktop-agent-platform/ACCEPTANCE-S2.md) §S2-RUST、
  [CONTRACT](../../CONTRACT.md) §9、`contracts/pa.mjs`、`contracts/hlc.mjs`、`core-rs/`

## 背景

SPEC-S2 §3.4 要求把 Node 24 参考核心迁移到 Rust，并给出四条硬约束：

1. 同一数据目录同一时刻只有一个写权威（Node 或 Rust，不能并存）；
2. 先冻结 schema 与 fixtures，再迁移实现；
3. 给定同一份 golden fixtures，Node 与 Rust 必须产出相同的领域事件、错误、命令收据与 PA 合并结果；
4. 迁移后不得只在新语言里加领域新功能，也不得让 Node 侧反向漂移。

第一阶段的核心是 Node 参考实现（`platform/core/`），权威状态、事件日志、命令收据、PA 全序都在那里。
如果直接开始写 Rust 的 SQLite/RPC/进程监督，会先造出第二套领域语义，再回头对齐 —— 这正是第一阶段的
问题（三套 PA 写法）在语言维度上的重演。

## 决策

1. **迁移顺序固定为：契约 → 领域模型 → 存储 → RPC → 进程/适配器 → 切换。**
   每一步都必须先有跨语言的 golden fixtures 与对拍脚本，才能进入下一步。当前只完成第 1~2 步的一部分。
2. **唯一 canonical 契约放在 `contracts/`，两种语言都只是它的实现。**
   `contracts/hlc.mjs`（HLC 格式与码点序比较）、`contracts/pa.mjs`（PA 消息形状、附件、单会话）、
   `contracts/receipts.mjs`（收据状态与版本登记）是 Node 侧定义；Rust 侧 `core-rs/crates/pa-contract`
   按同一份 fixtures 实现对拍。**Rust 不得自造排序、去重或状态语义**；发现契约不足时先改 contracts 与 fixtures，
   再同步两端。
3. **工具链与依赖必须精确 pin。**
   `core-rs/rust-toolchain.toml` 固定到 1.75.0 并带 rustfmt/clippy；依赖只允许 `serde` / `serde_json` 这一类
   无运行时负担的库，新增依赖必须在 PR 中给出 license 与体积理由（S2-RUST-007 的第一层）。
   许可审核目前只有自建的 SPDX 判定（`tools/rust-license-audit.mjs`，已接入 CI）：它拦得住「引入了不允许的许可」，
   但不做漏洞扫描、不归档 license 文本，因此 S2-RUST-007 只能算部分完成，不得据此宣称通过。
4. **单写权威靠外部锁与启动握手保证，不靠「记得别同时开」。**
   切换时 Rust 必须先获取数据目录锁、Node 必须已停止；锁与写者信息落到可审计文件（S2-RUST-002/003）。
   该机制尚未实现，`core-rs` 目前**不读写任何用户数据目录**，因此当前不构成双写风险。
5. **回滚路径与迁移同等重要。**
   切换前后都必须能回到 Node 核心并保证旧库未损坏；未确认的副作用一律是 `unknown`，不得写成成功（S2-RUST-004）。
   在锁、dry-run 与回滚没实现前，**不发布任何「默认用 Rust 核心」的构建**。

## 现状（可核对）

| 项 | 状态 | 证据 |
|---|---|---|
| crate workspace 与工具链 pin | 已完成 | `core-rs/Cargo.toml`、`rust-toolchain.toml`、CI `platform.yml` 的 `rust` job |
| canonical PA 领域模型（Rust） | 已完成 | `crates/pa-contract/src/lib.rs`（HLC、校验、确定性合并、canonical JSON） |
| Node/Rust 同 fixtures 对拍 | 已完成 | `fixtures/pa-golden/golden.json` + `test/pa/golden.test.mjs` + `crates/pa-contract/tests/golden.rs` |
| 事件/命令/收据/游标领域判定（Rust） | 已完成 | `crates/core-domain/src/lib.rs`：`validate_event`、`assert_command_transition`、收据双向映射、`advance_cursor`/`parse_cursor`；无 IO |
| 上述四类的跨端向量 | 已完成 | `fixtures/contract-golden/golden.json` + `test/contracts/golden-contracts.test.mjs` + `crates/core-domain/tests/golden.rs`；CI 用 `--check` 防过期 |
| 会话/审批向量 | 未开始 | 依赖存储层（S2-0203），随投影一起补 |
| Rust 命令收据与游标判定 | 已完成 | `crates/core-domain`（状态机/映射/游标，与 Node 同 fixtures） |
| RPC 富化快照 | 部分完成 | S2-0203：显式快照、首次订阅和缺口重连共用 `snapshot_result`，包含最近消息、审批/提问、会话投影与已接入的终端/成果/能力；`core-journal/tests/interop.rs` 的 `reconnect_snapshots_match_node` 对拍持久日志读取。通知服务、命令事件完整入库和实际客户端重连仍待补 |
| 重启退避 | 完成 | `core-journal::restart`：有界指数退避（`min(base·2^n, max)`）、到上限立刻 giveUp 且不再要求等待、稳定运行超过 `stable_after_ms` 清零尝试次数；与 Node `createRestartPolicy`/`createRestartController` 在同一虚拟时钟序列上逐项对拍（CORE-005） |
| 工作区（CORE-110） | 完成 | 路径规范化（POSIX/Windows/UNC）、越界拒绝、Git 探测只降级不抛错；9 个路径用例 + 6 个包含关系用例与 Node 逐项一致 |
| 成果（CORE-112） | 完成 | 内容寻址（自实现 SHA-256，FIPS 向量 + 流式切分一致性）、分块/Range/续传、缺失 blob 报 available:false 且拒绝读出；与 Node 双向对拍 |
| 终端（CORE-111） | 完成（管道后端） | 无真 PTY，resize 明确 unsupported；有界环形回放、detach 后重连进程不退出；能力/视图/回放字段集合与 Node 对拍 |
| Agent 监督器（CORE-109） | 完成 | 剔除 ambient 凭证、私有临时环境并清理、stdout/stderr 分离、有界输出、超时终止、不留孤儿进程 |
| `core.command` | 部分完成 | 分派骨架 + 收据状态机接线；已实现 workspace.create、terminal.open/resize/close、artifact.put、session.create/resume/fork、turn.send/steer/stop、interaction.answer、model.set（幂等：同 commandId 重投返回原收据、不重复副作用）。`pa.send` 与 `device.pair` 明确报 UNSUPPORTED_CAPABILITY 并落 failed 收据 |
| Mock 适配器（CORE-106） | 完成 | `adapter::MockAdapter` 与 `AdapterHost`；能力声明逐字段对齐 Node `MOCK_CAPABILITIES`，未声明能力为 false；脚本化 plan/reasoning/tool/审批/失败/崩溃；崩溃报 `unknown` 而非成功或失败 |
| 扩展 RPC | 完成 | `core.capabilityMatrix`、`core.terminal.list/read`、`core.artifact.stat/readChunk/get`、富化快照（会话显示名/终端/成果/能力矩阵）；服务未装配时明确报 -32007 |
| 崩溃恢复 | 完成（同步路径） | `core-journal::recovery`：dispatched→`unknown`（绝不乐观标成功）、停机期间过期→`expired`、活动回合/运行/会话→`unknown`，并附重放校验；与 Node `recoverCoreSync` 的报告计数逐项对拍。异步 probe 路径未做 |
| 核心启动组装 | 完成 | `core-journal::runtime::start`：**先拿锁、再开库**（Node 是先开库再拿锁，此处刻意反序，消除同时跑 migration 的窗口）；启动失败由 `LockGuard` 的 Drop 释放锁，不留陈旧锁；跨实现用例验证 Node 持锁时 Rust 被拒。拿到锁后、对外服务前跑崩溃恢复（`StartOptions::recover`，默认开启）。验收 S2-RUST-002 |
| 命令收据 | 完成（存储侧） | `core-journal::receipts`：受理幂等、过期直接落终态、dispatched 才可结算、`unknown` 为合法终态、supersede 放开 accepted；对外形状与 Node `rowToReceipt` 逐字段一致（互操作覆盖 Node 受理→Rust 结算→Node 读回） |
| RPC 消息分派 | 部分完成 | `core-journal::rpc`：信封校验顺序、通知不回包、未知方法 -32601、错误码映射、`core.hello` 版本协商、`core.resume` 响应形状、`core.snapshot`、会话列表与 `core.subscribe`（含 fromSeq 断点语义）与 `core.diagnostics`（journal/收据子集）均与 Node 一致（互操作对拍同一批请求）；stdio 传输层（NDJSON）已实现并与 Node `runStdioCore` 对拍；WebSocket 与其余方法待补 |
| 断点续传判定 | 完成（RPC 前身） | `check_resume`/`oldest_seq` 与 Node `checkResume` 同规则同 reason 取值（up-to-date/client-ahead/trimmed/contiguous），互操作对拍覆盖四种情形 |
| Rust SQLite 事件日志/投影 | 部分完成 | `crates/core-journal`：建表语句与 Node v1 **逐字一致**（Node 的 v1 用不带 `IF NOT EXISTS` 的 `CREATE TABLE`，谁先建库都不能让对方迁移失败）；seq 不变量、事件+投影同事务、`rebuild_projection`、`replay_from` 缺口检测、收据存 `objects(kind='receipt')`；112 个不变量用例 + 22 个 Node↔Rust 互操作用例通过（Node 写→Rust 读→Rust 追加→Node 再读；Rust 先建库 Node 迁移接受；session 与 turn/run 投影合并语义分别与 Node `getSession`/`getRun`/`getTurn` 逐字段一致；收据状态写在 `commands` 上，Node 的 `ReceiptStore` 读得到 Rust 改的状态且 attempts 只累加一次；按会话过滤读的事件集合与 Node `readSince` 一致；interaction 投影（默认 pending、部分更新不丢字段）与 Node `getInteraction` 一致）。六类投影（session/turn/run/interaction/artifact/notification）均已对齐；`verify_replay`（事务内重放后回滚，只诊断不修复）与 seq 缺口检测已实现并与 Node `verifyReplay` 对拍；单写权威：`core-journal::lock` 已实现 `<dataDir>/core.lock`，与 Node `acquireInstanceLock` 互认同一个锁文件（Node 持锁→Rust 报冲突，Rust 持锁→Node 报冲突，死进程锁双方都按 dead-process 抢占） |
| Rust RPC、单实例锁、订阅回放 | 未开始 | — |
| Node→Rust dry-run/导入/回滚 | 未开始 | — |
| 许可审核 | 部分完成 | `tools/rust-license-audit.mjs`：SPDX 表达式（含括号与 WITH 例外）判定 + workspace 成员许可一致性 + 依赖数量，已接入 CI `rust` job。不做漏洞扫描与 license 文本归档，因此不等于 cargo-deny |
| 三平台无 Node 运行依赖 | 未开始 | — |

## 后果

- 正面：迁移有可执行的对照门禁，任何一端漂移都会在 CI 变红；先落地契约让后续 crate 不必重复对齐语义。
- 负面：在存储与 RPC 迁移完成前，Node 仍是唯一权威核心，第二阶段「核心迁移」整体未达成；
  任何把 `core-rs` 当作可运行核心的说法都是错的。
- 约束：后续每条领域新功能（目标/记忆/SSH/容器/配置）都要先判断归属：先落 Rust 领域模型与 fixtures，
  再在 Node 参考实现里跟一遍；不允许只写 Node（S2-RUST-006）。

## 未决问题

1. Rust 存储层用 `rusqlite` 还是自带绑定？**已定：`rusqlite 0.31` + `bundled` SQLite。**
   许可为 MIT（`libsqlite3-sys` 同），`bundled` 免去系统预装 sqlite3、三平台行为一致，
   代价是编译期多一个 C 源。已实测在 pin 的 1.75.0 上可 `build`/`test`/`clippy`，
   `crates/core-journal` 的 7 个不变量用例全部通过。
   一个必须记住的坑：不带平台过滤的 `cargo fetch` / `cargo metadata` 会解析**所有**目标平台，
   wasm 分支会带出要求 `edition2024` 的 `getrandom 0.4.3`，在 1.75.0 上直接解析失败；
   面向本机目标的 `build`/`test`/`clippy` 不受影响。因此凡是读元数据的工具都要带
   `--filter-platform <host triple>`（许可审计脚本已这么做，CI 上真实踩过一次），
   或者在升 pin 之前不要加 `cargo fetch --all-targets` 这类步骤。
2. 迁移期间的 fixtures 覆盖范围：《会话/事件/命令/审批/PA/游标》六类都要有向量。
   已完成 PA、事件、命令、收据（对应审批的状态侧）、游标；会话与审批内容向量依赖存储层投影，随 S2-0203 补。
3. 切换的产品形态：默认 Rust、Node 兜底，还是显式选项？涉及 S2-0303 的升级与回滚设计。