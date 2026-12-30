# 第二阶段实施待办

> 规格：[SPEC-S2.md](./SPEC-S2.md)；验收：[ACCEPTANCE-S2.md](./ACCEPTANCE-S2.md)。
>
> 分支：`feat/desktop-agent-platform`；持续更新 **PR #13，不合并**。
>
> 所有任务默认 `OPEN` / P0；只有完成实现、测试、真实证据与文档才可 `DONE`。

## 0. 状态词表（S2-0003）

只有下列词汇可以出现在状态列，`DONE` 不再直接使用：

| 状态 | 含义 |
|---|---|
| `OPEN` | 可认领，未开始 |
| `IMPLEMENTED` | 代码已写，尚无通过的测试证据 |
| `TESTED(JVM/契约)` | 单元/契约测试通过；不含真机、真实服务与人工验收 |
| `VERIFIED(真机/真实服务)` | 规定环境的验收步骤与证据齐全 |
| `BLOCKED` | 上游接口、设备、账号或环境不可得；必须记录原因与下一步 |
| `RELEASED` | 进入发布物且证据索引可追溯 |

第一阶段 `TODO.md` 里已有的 `DONE` 按此表回读为 `IMPLEMENTED/TESTED`，不构成发布验收。

## 1. Agent 执行规则

1. 认领前阅读对应规格与验收，确认依赖和最新 PR head；不得基于本文件初始 SHA 强行覆盖后续提交。
2. 任务分支/工作树必须最终回到 `feat/desktop-agent-platform`，不另建替代 PR。
3. 新领域功能落在 Rust 核心；Node 仅保留迁移参考、golden fixture 对照与明确的临时代理。
4. 先补契约/失败测试，再实现；提交必须列验收 ID、证据路径、已知限制与回滚方式。
5. 不得把源码存在、单测存在、CI 绿、mock 网关或 fake transport 标为真实发布 PASS。
6. 不把密钥/个人数据写入 fixtures；真实服务验收使用用户提供的专用测试账户或明确授权环境，日志脱敏。
7. 任何商业、接口、设备或环境阻塞保持发布阻塞；需要降范围时先请用户修改 SPEC-S2。

## 2. 任务依赖总览

```text
S2-00 基线/审查/状态模型
 ├─ S2-01 canonical contracts ── S2-04 Android/安全/真机 ── S2-05 PA/同步
 ├─ S2-02 Rust core ─────────────┘             ├─ S2-06 目标/接管
 ├─ S2-03 安装/后台/GPUI/WSL                   └─ S2-07 记忆
 ├─ S2-08 SSH/容器                             S2-09 配置中心
 ├─ S2-10 Agent 维护                            S2-11 全量 Agent 真实验收
 └─ S2-12 三平台/真机/故障/性能/发布证据
```

并行约束：S2-06/S2-07 在 canonical PA + 可靠命令落地后进入跨端接线；S2-02 之后的新功能不得只写 Node 核心。

## 3. S2-00：基线与审查闭环

| ID | 状态 | 任务/产出 | 验收 |
|---|---|---|---|
| S2-0001 | IMPLEMENTED | 记录 PR #13 当前 head、CI、审查发现和“不合并”约束（见 [BASELINE.md](./BASELINE.md)） | S2-DOC-001 |
| S2-0002 | IMPLEMENTED | 将第一阶段每个未验收项标记由 S2 接管；去重 TODO/Gate（见 [BASELINE.md](./BASELINE.md) §2） | S2-DOC-002 |
| S2-0003 | IMPLEMENTED | 统一任务状态：`implemented/tested/verified/released` 与 `DONE` 的门槛，清理“代码在但真机未测即 DONE”（见 §0 词表） | S2-DOC-002/003 |
| S2-0004 | IMPLEMENTED / TESTED(Docs) | SPEC-S2 / ACCEPTANCE-S2 / TODO-S2 / BASELINE / PR13-REVIEW 均在库，`PR13-REVIEW.md` 链接 PR #13 审查记录，`BASELINE.md` 记录分支与未合并状态（本轮修正过期 dev 基线 `b54e4dfc` → `ed9777ca`）。**S2-DOC-004 已完成**：新增 `RULE-VERSIONS.md` 版本表，逐条记录「自主边界与人工接管（替代）/ 目标系统（新增）/ 长期记忆（新增）/ Rust 核心迁移（新增）」四类规则变更，每条指向 `SPEC.md` 与 `SPEC-S2.md` 的具体章节；`SPEC.md` §10.3 与 §10.4 末条已就地标注「已被替代」，原文保留可追溯 | S2-DOC-001/004 |
| S2-0005 | IMPLEMENTED | 建立可追溯验收证据目录、模板和 CI artifact 命名；记录每个 Gate 的负责人（见 [EVIDENCE.md](./EVIDENCE.md)） | S2-DOC-003 |

## 4. S2-01：Canonical 契约与数据迁移

| ID | 状态 | 任务/产出 | 依赖 | 验收 |
|---|---|---|---|---|
| S2-0101 | IMPLEMENTED / TESTED(契约) | 唯一 PA schema、排序/HLC、消息/附件/来源/回复语义：HLC 与码点序比较收敛到 `platform/contracts/hlc.mjs`，消息 shape/校验在 `platform/contracts/pa.mjs`；`pa/schema.mjs` 仅再导出 | S2-0001 | S2-CON-001/002 |
| S2-0102 | IMPLEMENTED / TESTED(契约) | 统一 Command、Receipt、SyncCursor、Interaction 状态与版本：`contracts/receipts.mjs` 给出 canonical 收据状态（= 命令状态机）、Android 旧名 ↔ canonical 唯一映射、终端/unknown 判定与 `CONTRACT_VERSIONS` 握手 | S2-0001 | S2-CON-001/005 |
| S2-0103 | IMPLEMENTED / TESTED(契约) | 三套 PA 真相归一到 `contracts/pa.mjs`；`contracts/pa-compat.mjs` 是唯一旧字段映射表（core 的 `profileId/text/createdAt`、sync 的 `author/lamport`）并带一次性过期告警；`core/domain.mjs` 的 PA 工厂改为 canonical 输出 | S2-0101 | S2-CON-001/003 |
| S2-0104 | IMPLEMENTED / TESTED(Node+Rust+JVM) | PA 向量：`fixtures/pa-golden/golden.json`（6 场景，`tools/pa-golden.mjs` 生成），Node/Rust/Kotlin 执行同一份并逐字段相等。事件/命令/收据/游标向量：`fixtures/contract-golden/golden.json`（`tools/contract-golden.mjs` 生成，含状态机 49 组迁移、收据双向映射 11 组、游标前进/缺口/解析用例），Node `test/contracts/golden-contracts.test.mjs` 与 Rust `core-rs/crates/core-domain/tests/golden.rs` 对拍，CI 两步 `--check` 防过期。版本握手在 `contracts/receipts.mjs` 的 `checkContractVersions` + `test/contracts/receipts.test.mjs` | S2-0101/0102 | S2-CON-002/005 |
| S2-0105 | IN PROGRESS / TESTED(Node) | Node 侧通用迁移已实现：`pa/canonical-migrate.mjs` 把核心投影/同步日志/半迁移三种旧形状归一到 canonical，强制单 PA 会话，物理时间回退归一到不倒退 HLC，冲突（同 ID 不同正文、同节点同 seq、悬空 replyTo）与游标进迁移记录；dry-run 不写库、单事务 + 备份、重复导入幂等、按 migrationId 回滚并报告 orphan。Android SharedPreferences 真实导出与真机执行仍待 S2-0407 环境 | S2-0103 | S2-CON-003/004 |
| S2-0106 | IMPLEMENTED / TESTED(契约) | 故障注入：`test/contracts/pa-faults.test.mjs` 覆盖迁移中断（无半成品、重试确定）、重复导入（零新增、游标不倒退）、游标缺口（拒绝跳号并报告 missing）、ID/seq 冲突（确定赢家、不丢消息）、旧客户端（版本不兼容显式报错、旧字段可映射不猜测） | S2-0104/0105 | S2-CON-004/005 |

## 5. S2-02：Rust 核心迁移

| ID | 状态 | 任务/产出 | 依赖 | 验收 |
|---|---|---|---|---|
| S2-0201 | IN PROGRESS / TESTED(Rust) | ADR 已写（[ADR-0006](../../platform/docs/adr/ADR-0006-rust-core-migration.md)：迁移顺序、单写权威、pin 与回滚）；crate workspace 已建立（`platform/core-rs`，成员 `crates/pa-contract`、`crates/core-domain`、`crates/core-journal`、`crates/core-sync`），工具链 pin 在 `rust-toolchain.toml`（1.75.0），CI 增加 rust job；许可审核用自建零依赖脚本（`platform/tools/rust-license-audit.mjs`，SPDX 表达式判定，已接入 CI，29 个依赖通过），但不做漏洞扫描与 license 文本归档，因此只算第一层；`core-journal` 已含 journal/RPC/收据/恢复/重启退避/锁/启动组装/stdio/工作区/成果/终端/监督器/适配器/Mock；**`core-sync`（PA 同步原语）已落地**：稳定序列化、内容哈希（复用 `core-domain` 自实现 SHA-256）、PA 全序键与排序、日志确定性合并（按内容哈希选赢家并标记 conflict/alternateHash）、操作排序、游标新建/前进(跳号不修改)/解析(schema 校验)/可续传判定/合并/确认/序列化、Lamport 时钟、下一期望序号，全部与 Node `sync/cursors.mjs` 逐字段对拍（`fixtures/contract-golden/golden.json` 的 `sync` 段，12 个 golden 用例） | S2-0001 | S2-RUST-007 |
| S2-0202 | IMPLEMENTED / TESTED(Rust) | `pa-contract` crate：canonical PA 消息、HLC、校验与确定性合并（serde）；已补齐与 Node `validatePaMessage` 同项校验（ts ISO、schemaVersion、origin 枚举、attachments 各项）并把 `PaMessage` 补上 ts/schemaVersion/origin 字段，另补 `find_seq_gaps`/`resolve_reply_relations`/`cursor_at` 与 `MergeOutcome.gaps`；`to_canonical_pa_message` 的 ts 回退（ts ?? createdAt ?? HLC 物理毫秒 → ISO）与 Node 一致（`tests/validate_parity.rs`、`tests/merge_helpers.rs`、`core-sync/tests/pa_compat.rs`）。`core-domain` crate：事件校验、命令状态机、收据双向映射、同步游标（无 IO）。两者都与 Node 执行同一份 fixtures 并逐字段相等 | S2-0101/0102 | S2-RUST-001 |
| S2-0203 | TESTED(JVM/契约) | **本次仅覆盖 Rust RPC 重连读路径**（[契约证据](./EVIDENCE.md#s2-0203-reconnect)）：`core.resume` 遇游标领先或日志裁剪直接返回快照，`core.subscribe` 首连/缺口与 `core.snapshot` 共用富化投影；恢复已落库的消息、审批/提问及会话游标，不存在的会话重连报 NOT_FOUND。**未完成**：Mock 命令返回的事件尚未全部写进事件日志、通知服务未接入快照、异步 probe 与实际客户端重连待补。<br> `crates/core-journal`（rusqlite + bundled SQLite，已在 pin 的 1.75.0 上实测）：事件 seq 严格 +1、事件与投影同事务、重复 ID 拒绝且不消耗 seq、`rebuild_projection` 与增量投影逐字段一致、`replay_from` 遇缺口报错不跳过、收据状态机复用 `core-domain`，不变量与 Node↔Rust 互操作用例通过（Node 写→Rust 读→Rust 追加→Node 再读；Rust 先建库时 Node 的迁移也认为 v1 已应用；session 投影与 Node `getSession`、turn/run 投影与 Node `getTurn`/`getRun` 均逐字段一致；收据状态与 Node `ReceiptStore` 共享同一个 `commands.state`；会话过滤读与 Node `readSince({sessionId})` 事件集合一致；interaction 投影与 Node `getInteraction` 一致）；六类投影（session/turn/run/interaction/artifact/notification）均已与 Node 对齐；`verify_replay` 与 `seq_gaps` 提供只诊断不修复的重放校验（事务内重放后回滚）并与 Node `verifyReplay` 对拍；命令收据存储（`core-journal::receipts`）已实现并与 Node `ReceiptStore` 对拍。RPC 消息分派（`core-journal::rpc`）已实现信封校验、通知语义、错误码映射、hello 协商、resume 响应形状、snapshot/会话列表与 subscribe（含 fromSeq 断点语义）与 diagnostics，并与 Node 逐项对拍；stdio 与剩余传输层缺口见 S2-0204。重启退避（`restart`，CORE-005）已落地并与 Node 对拍。`core.command` 已实现 workspace.create / terminal.open,resize,close / artifact.put / session.create,resume,fork / turn.send,steer,stop / interaction.answer / model.set；Mock 适配器（CORE-106）可驱动会话与轮次；`pa.send` 与 `device.pair` 明确报 UNSUPPORTED_CAPABILITY。崩溃恢复（`recovery`）已落地并与 Node `recoverCoreSync` 对拍：dispatched 的命令一律 unknown、停机期间过期落 expired、活动回合/运行/会话收成 unknown，附重放校验；异步 probe 路径未做。核心启动组装（`runtime::start`）已落地：先拿锁、再开库、再恢复，启动失败自动释放锁，Node 持锁时 Rust 被拒（S2-RUST-002 有跨实现用例）。跨进程单写权威已落地：`core-journal::lock`（`core.lock`）与 Node `acquireInstanceLock` 互认，陈旧判定顺序同为 corrupt→stale-mtime→dead-process，释放前比对 instanceId | S2-0202 | S2-RUST-001/003 |
| S2-0204 | IMPLEMENTED / TESTED(Rust)，WebSocket 待补 | Rust RPC 服务已落地：消息分派（信封校验、通知语义、错误码映射）、hello 协商、resume 断点判定、snapshot/会话列表、subscribe（含 fromSeq 断点语义）、diagnostics、`core.command`；stdio（NDJSON）传输层与 Node `runStdioCore` 对拍，坏 JSON 不退出、通知零输出、一行一响应；单实例锁 `core.lock` 与 Node 互认，陈旧判定 corrupt→stale-mtime→dead-process，释放前比对 instanceId；`runtime::start` 先拿锁再开库再恢复，启动失败自动释放锁，Node 持锁时 Rust 被拒（S2-RUST-002 跨实现用例）。WebSocket 传输与客户端握手（认证）未实现——Node 参考实现同样只有 stdio（`server.mjs` 明确只做「消息 → 响应」纯函数分派，传输层不在其内），因此 Rust 侧与参考实现范围一致；另把 `contracts/rpc.mjs` 的信封/握手纯函数（`rpcRequest`/`rpcResult`/`rpcError`/`rpcNotification`/`eventNotification`/`isRpcRequest`/`checkProtocolVersion`/`welcome`）补成 Rust 公有函数并与 Node 对拍（`tests/rpc_contract.rs`）| S2-0203 | S2-RUST-001/002 |
| S2-0205 | PARTIAL | 工作区（路径归一化、git 检查降级不抛错、`workspace.create`、`create_worktree`/`remove_worktree`——SPEC 9.3「支持时创建隔离 worktree」，与 Node 同语义：`not-a-git-repository`/`outside-root`/`already-exists`/`unknown-worktree` 明确错误码，符号链接路径归一后比对，`canonical_path` 等价 Node `canonicalPath`）、成果（内容寻址、分块、断点续传元数据、缺失 blob 不伪造空文件）、终端（进程管道 + 环形缓冲 + 明确报「无 PTY、resize 不支持」）、Agent 监督器（秘密剥离、私有 TMPDIR 清理、有界缓冲）、Mock 适配器与宿主（CORE-106，能力声明对齐 Node，崩溃报 unknown）均已落地并与 Node 对拍。**未完成**：真实 PTY（`pty=false`，resize 明确 unsupported）、真实 Agent provider 接入（目前只有 Mock）、Windows ConPTY 与 WSL 环境 | S2-0203 | S2-RUST-001 |
| S2-0206 | IN PROGRESS / TESTED(Rust) | Rust PA 模块接口先接 canonical fixtures：`crates/pa-contract` 已实现消息/HLC/校验/合并并与 Node 对拍，另补 `find_seq_gaps`/`resolve_reply_relations`/`cursor_at` 与 `MergeOutcome.gaps`/`evaluate` 的 `gaps` 字段（与 Node `pa/merge.mjs` 对拍 `tests/merge_helpers.rs`）；**PA 审计与自主提示确认已落地**（`core-journal::pa_audit` + `pa_store` 的 `append_audit`/`list_audit`/`count_audit`/`insert_ack`/`get_ack`）：`summarize_for_audit` 参数摘要脱敏、`describe_autonomy_controls`、`AuditLog::append/list/autonomy_state/acknowledge`，9 个用例对应 Node `test/pa/audit.test.mjs`，4 个 Node↔Rust 互操作用例（Node 写→Rust 读、Rust 写→Node 读、摘要逐字一致、过滤语义一致）；目标（Goal）与记忆（Memory）模块接口待 S2-06/S2-07 模型确定后加入 | S2-0202, S2-0101 | S2-RUST-001/006 |
| S2-0207 | IMPLEMENTED / TESTED(Rust) | **迁移全链路已落地**：① 纯计划 `core-sync::migrate`（形状检测、旧 ID 确定性映射、逐节点单调 HLC、单会话约束、可审计冲突、游标计数），6 个用例逐字段等于 Node `planCanonicalMigration`；② PA 存储层 `core-journal::pa_store`（独立 `pa.sqlite`，建表语句与 Node `SCHEMA_SQL` 逐字一致，消息/档案/游标/迁移记录读写，最外层 BEGIN IMMEDIATE + 嵌套 SAVEPOINT 事务）；③ 落库 `core-journal::pa_migrate`（本地备份 + 单事务写入 + 迁移记录 + 按 migrationId 回滚 + orphan 报告，dry-run 校验失败不写库、重复导入幂等）。**跨实现互操作 4 例**：Node 写→Rust 读、Rust 写→Node 读、两端对同一批数据算出相同的 id/hlc/seq/游标、Rust 回滚后 Node 能看到状态与删除结果。**未完成**：崩溃注入与版本不兼容实测属 S2-0210 | S2-0203/0204/0105 | S2-RUST-002/003/004 |
| S2-0208 | OPEN | GPUI/TUI/Web 切到 Rust 核心，验证无 Node 用户运行依赖 | S2-0204/0205 | S2-RUST-005 |
| S2-0209 | IMPLEMENTED / TESTED(Rust) | **实现归属边界检查已落地**（`platform/tools/core-boundary.mjs`，已接入 CI）：51 个 Node 领域模块逐一登记状态与 Rust 对应物——Rust 已实现 29、Node 独占 18（每条写明理由与归属任务）、共用契约 4；新增 Node 模块未登记即 CI 失败，挡住「只在 Node 加功能」。**六类 golden 覆盖已补齐**：`core-domain::validate_session`（会话校验，错误消息与 Node `validateSession` 逐字一致）+ `fixtures/contract-golden/golden.json` 新增 `sessions` 段（5 个用例：合法、坏 ID/状态、空对象、小数秒 ISO、null lastActivityAt），Rust 与 Node 两端执行同一份。至此 events/commands/receipts/cursors/sessions/sync 六类齐备（审批的内容向量仍依赖存储层投影，其状态侧由收据映射覆盖）。**未完成**：冻结策略本身（何时停止在 Node 加功能）需要维护者定，工具只提供可执行的检查 | S2-0207 | S2-RUST-001/006 |
| S2-0210 | IMPLEMENTED / TESTED(Rust) | **故障注入已实测**（`core-journal::pa_migrate`）：① 写库中途崩溃（第 N 次插入注入失败）→ 整批回滚、不留半成品、迁移记录标 `failed`、恢复后重试结果与一次成功一致；② 迁移失败时旧库已有数据与游标不被改动（S2-RUST-004「旧库未损坏」）；③ 未来格式版本（`version: 99`）的迁移记录原样保留、不被静默改写。版本策略已由维护者定（2026-12-13）：**不硬拒绝，与 Node 一致宽容，但留痕迹**——Android 降级是真实场景（装回旧 APK、双端交替），硬拒绝会把用户锁死在某个版本。实现：版本字段原样保留、不应用任何看不懂的迁移操作、打日志 `迁移记录版本 X 高于本核心支持的 Y，已跳过`。**未完成**：真实进程 kill（非注入）与断电级恢复、旧核心在切换后继续服务的端到端演练 | S2-0207 | S2-RUST-004 |

## 6. S2-03：安装、后台、GPUI 与 WSL 收口

| ID | 状态 | 任务/产出 | 依赖 | 验收 |
|---|---|---|---|---|
| S2-0301 | OPEN | Windows/macOS/Linux 用户级后台服务、登录启动、单实例与 crash-loop | S2-0204 | S2-LIFE-001/002/003 |
| S2-0302 | OPEN | 三平台 UI 首装/后装/共存/卸载，复用核心与数据 | S2-0301 | S2-LIFE-001/002 |
| S2-0303 | OPEN | 安全点升级、原子切换、数据迁移、失败回滚与发布包 | S2-0207, S2-0301 | S2-LIFE-004 |
| S2-0304 | OPEN | GPUI 会话流/Composer/审批/提问/终端/Diff/成果/设置/设备管理 | S2-0204/0205 | S2-LIFE-002, S2-PA-003 |
| S2-0305 | OPEN | GPUI 中文 IME、键盘、可访问性、滚动、重连与性能 | S2-0304 | S2-LIFE-002, S2-G10 |
| S2-0306 | OPEN | TUI/Web 使用同一 Rust 投影与错误/能力降级；远程 Web 走认证 | S2-0204 | S2-LIFE-002, S2-TRUST-002 |
| S2-0307 | OPEN | WSL 枚举、环境身份、路径/进程/PTY/Git/Diff/成果 | S2-0205, S2-0301 | S2-ENV-001 |
| S2-0308 | OPEN | WSL 关闭/恢复、双环境同名隔离和真 Windows 端到端 | S2-0307 | S2-ENV-001/004 |

## 7. S2-04：可信 Android 节点与真机

| ID | 状态 | 任务/产出 | 依赖 | 验收 |
|---|---|---|---|---|
| S2-0401 | IMPLEMENTED / TESTED(JVM) | Android 内存 LRU 收据改为执行前持久化、恢复与结果未知核对 | S2-0102 | S2-LIFE-005, S2-SYNC-001 |
| S2-0402 | BLOCKED | 长期非对称设备身份、二维码/短码配对、指纹、撤销。Node 侧 `sync/identity.mjs` 已实现 ed25519 身份、指纹、二维码/短码配对与撤销并有测试；Android 侧受 `minSdk = 26` 限制无法直接使用系统 Ed25519（需 API 33+），需要自实现曲线运算或引入加密库（ADR-0006 不允许新增运行时依赖）。**这是产品决策点，不是实现细节** | S2-0102 | S2-TRUST-001/002/005 |
| S2-0403 | BLOCKED | Android 明文 TCP 桥升级为端到端加密、版本协商、防重放。Node 侧 `sync/crypto.mjs` 已有 X25519+HKDF+ChaCha20-Poly1305、序号防重放、协议协商且测试完整；阻塞在 S2-0402（Android 端无可用曲线原语） | S2-0402 | S2-TRUST-002/003 |
| S2-0404 | OPEN | Android Keystore/StrongBox、桌面 OS 秘密存储与凭据迁移 | S2-0402 | S2-TRUST-004 |
| S2-0405 | OPEN | 读取/控制/审批/终端/文件/维护 scope、限流和撤销订阅 | S2-0403 | S2-TRUST-002/005/006 |
| S2-0406 | OPEN | 真机前台服务、锁屏、后台、进程被杀、重启与通知验收 | S2-0401/0403 | S2-LIFE-005, S2-TRUST-001 |
| S2-0407 | OPEN | Android 控制端/被控端与 Rust 核心双向会话/停止/审批 E2E。**协议层的双向链路已用假节点实测**：桌面→节点 9 个方法（hello/snapshot/session.new/open/turn.send/stop/messages/interaction.answer/ping）+ 节点→桌面事件按类型路由（state.changed/notice/turn.finished/session.opened/bridge.revoke/bridge.reset），见 `test/sync/android-node.test.mjs`。缺的是真机端到端 | S2-0405/0406 | S2-TRUST-001, S2-SYNC-001/003 |

## 8. S2-05：PA 与同步连续性

| ID | 状态 | 任务/产出 | 依赖 | 验收 |
|---|---|---|---|---|
| S2-0501 | OPEN | Android PA 接入 canonical schema 与本地运行，不复制 Agent 内核 | S2-0105, S2-0407 | S2-PA-001/002/003 |
| S2-0502 | OPEN | PA 快照/增量/游标、断连合并、reply_to 和冲突处理 | S2-0501 | S2-PA-001, S2-SYNC-004 |
| S2-0503 | OPEN | 可靠离线命令、重复投递、过期/取代、结果未知与目标确认 | S2-0401/0407 | S2-SYNC-001/002 |
| S2-0504 | OPEN | 多端审批/提问竞争与恢复，避免替换回合误答 | S2-0503 | S2-SYNC-003 |
| S2-0505 | OPEN | 活跃会话/最近窗口/旧历史按需同步与离线阅读 | S2-0502 | S2-SYNC-004 |
| S2-0506 | OPEN | 成果分块、校验、断点续传、控制面背压与离线提示 | S2-0405 | S2-SYNC-005 |
| S2-0507 | OPEN | 双端网络分区、乱序、延迟、双方离线和独立运行 E2E | S2-0501~0506 | S2-PA-001/002, S2-SYNC-001~005 |

## 9. S2-06：目标与人工接管

| ID | 状态 | 任务/产出 | 依赖 | 验收 |
|---|---|---|---|---|
| S2-0601 | OPEN | Goal/GoalVersion/状态/确认/审计模型与 Rust 存储 | S2-0206 | S2-GOAL-001/002/003 |
| S2-0602 | OPEN | PA 创建初始目标与对齐对话；多目标不创建第二 PA 会话 | S2-0601, S2-0501 | S2-GOAL-001/002 |
| S2-0603 | OPEN | 目标范围、Agent/设备/工作区、行动/审批/跟进边界与版本确认 | S2-0601 | S2-GOAL-003/004/007 |
| S2-0604 | OPEN | 目标暂停/恢复/完成/归档，只停新行动，真实展示已运行任务 | S2-0603, S2-0503 | S2-GOAL-005/006 |
| S2-0605 | OPEN | 全局人工接管本端即时生效、跨端同步与离线提示 | S2-0503 | S2-HCTL-001/002/003 |
| S2-0606 | OPEN | 解除接管/恢复/扩权必须用户确认；普通对话扩权拒绝与审计 | S2-0605 | S2-GOAL-004, S2-HCTL-004 |
| S2-0607 | OPEN | 三界面目标管理/接管控件与双端真实场景，保持 PA 无任务卡片约束 | S2-0602~0606 | S2-GOAL-001~007, S2-HCTL-001~004 |

## 10. S2-07：长期记忆

| ID | 状态 | 任务/产出 | 依赖 | 验收 |
|---|---|---|---|---|
| S2-0701 | OPEN | Memory/来源/置信度/敏感级别/版本/冲突/删除墓碑模型与 Rust 存储 | S2-0206 | S2-MEM-001/004 |
| S2-0702 | OPEN | 显式记忆、建议记忆确认、自动提炼策略与幂等任务 | S2-0701 | S2-MEM-001/002/011 |
| S2-0703 | OPEN | 密钥/凭据/敏感正文识别与写入/嵌入阻断 | S2-0701 | S2-MEM-003 |
| S2-0704 | OPEN | 本地结构化检索，可选混合/向量派生索引；最小上下文注入 | S2-0701 | S2-MEM-005/010 |
| S2-0705 | OPEN | 记忆使用解释：使用项、来源、原因与 prompt 审计 | S2-0704 | S2-MEM-006 |
| S2-0706 | OPEN | 查看/搜索/修改/固定/禁用/删除/批量清理/导出 UI | S2-0701 | S2-MEM-001/008 |
| S2-0707 | OPEN | 冲突保留/解决、禁用/删除同步、派生索引与上下文清理 | S2-0701, S2-0502 | S2-MEM-004/008 |
| S2-0708 | OPEN | 敏感记忆仅本机默认、显式加密同步与供应商出境策略 | S2-0403, S2-0704 | S2-MEM-009/012 |
| S2-0709 | OPEN | Agent 越权读取拒绝与 PA 最小任务摘要审计 | S2-0705, S2-0603 | S2-MEM-007 |
| S2-0710 | OPEN | 提炼/检索失败降级、重启幂等、性能和大量记忆测试 | S2-0702/0704 | S2-MEM-010/011 |

## 11. S2-08/S2-09/S2-10：环境、配置与维护

| ID | 状态 | 任务/产出 | 依赖 | 验收 |
|---|---|---|---|---|
| S2-0801 | OPEN | SSH 主机身份、远端核心发现/安装、端口转发、重连与撤销 | S2-0204, S2-0402 | S2-ENV-002 |
| S2-0802 | OPEN | SSH 远端工作区/凭据/终端/成果归属与禁止本地回退 | S2-0801 | S2-ENV-002/004 |
| S2-0803 | OPEN | 容器环境模型、镜像/ID/挂载/网络/资源/生命周期 | S2-0205 | S2-ENV-003 |
| S2-0804 | OPEN | 容器 Agent/工作区/成果/重启销毁 E2E 与宿主隔离 | S2-0803 | S2-ENV-003/004 |
| S2-0901 | OPEN | 配置/MCP/Skills/权限适配描述、扫描和来源模型 | S2-0205 | S2-CFG-001/003 |
| S2-0902 | OPEN | 显式开启、预览 diff、备份、验证、应用与回滚 | S2-0901 | S2-CFG-001/002 |
| S2-0903 | OPEN | 不支持字段、冲突、秘密过滤和原生/托管来源 UI | S2-0902 | S2-CFG-002/003 |
| S2-1001 | OPEN | Agent 安装来源、真实路径、包管理器所有权与版本解析 | S2-0205 | S2-MNT-001 |
| S2-1002 | OPEN | 安装/升级/修复/卸载计划、校验、租约、回滚与失败诊断 | S2-1001 | S2-MNT-001/002/003 |
| S2-1003 | OPEN | 未知所有权手工模式；不猜包管理器、不删用户工作区 | S2-1001 | S2-MNT-001/003 |

## 12. S2-11：全部 Agent 真实验收

对 SUPPORT-MATRIX 每一个首版 Agent 创建 `S2-11xx` 子任务，至少覆盖现有 AGT-111~131 名单，不缩减：

1. 固定真实版本/入口/账户/许可证；真实服务登录。
2. 真实模型服务下创建、流式、工具调用与工具结果。
3. 停止、恢复、排队、插话和已声明审批/提问。
4. 模型/推理、子 Agent、附件、Diff、后台任务与成果。
5. 认证过期、限流、模型失败、断网、崩溃、未知字段。
6. 真实脱敏 fixture、run_id、能力矩阵与已知限制。

| ID | 状态 | 任务/产出 | 验收 |
|---|---|---|---|
| S2-1101 | OPEN | 全量真实服务测试账户/环境准备与秘密管理，不把密钥入仓 | S2-AGT-001 |
| S2-1102 | OPEN | 全量真实服务+工具循环执行器、录制、脱敏和报告生成 | S2-AGT-002~006 |
| S2-1103 | OPEN | Claude/Codex/OpenCode/Kimi/CodeBuddy 等深度验收，其他 Agent 同标准执行 | S2-AGT-001~006 |
| S2-1104 | OPEN | TRAE 商业账号与 WorkBuddy 官方入口形成可执行真实路径；否则请求用户修改范围 | S2-AGT-007/008 |
| S2-1105 | OPEN | 发布矩阵所有首版 Agent 为 Supported，无未解释 UNVERIFIED/EXPERIMENTAL | S2-AGT-008 |

## 13. S2-12：最终发布验证

| ID | 状态 | 任务/产出 | 验收 |
|---|---|---|---|
| S2-1201 | OPEN | 三平台干净安装、共存、后台、升级/回滚与卸载 | S2-G3/G10 |
| S2-1202 | OPEN | Android 真机、双向控制、断连、收据持久化与安全撤销 | S2-G4/G10 |
| S2-1203 | OPEN | PA/目标/记忆/接管双端断连、冲突、扩权和遗忘 E2E | S2-G5/G6/G7 |
| S2-1204 | OPEN | WSL/SSH/容器、配置预览回滚和 Agent 维护 E2E | S2-G8 |
| S2-1205 | OPEN | Rust 核心/长会话/终端洪水/大成果性能与资源测试 | S2-G10 |
| S2-1206 | OPEN | 全量真实 Agent 矩阵与发布说明一致，mock/真实证据分层 | S2-G9/G10 |
| S2-1207 | OPEN | AGPL 源码获取、crate/Android NOTICE、诊断脱敏与发布文档 | S2-G10 |
| S2-1208 | OPEN | 验收索引与 Gate 报告；保持 PR #13 开放，未经用户指令不合并 | S2-DOC-001, S2-G10 |

## 14. 当前最高优先级执行切片

在用户没有另行调整顺序时，推荐下一批开发 Agent 按以下顺序认领：

1. **S2-0001~0005**：审查/范围/状态模型和证据规范。
2. **S2-0101~0106**：先消除三套 PA 与命令/游标语义，跨语言 fixtures。
3. **S2-0201~0204**：Rust 核心最小可对照骨架、单写权威与 RPC。
4. **S2-0401**：Android 持久命令收据，优先消除重复副作用风险。
5. **S2-0301/0304**：三平台后台与 GPUI 产品壳。
6. **S2-0402~0407**：正式加密节点与真机。
7. **S2-05→S2-06→S2-07**：跨端 PA→目标/接管→记忆。

每条切片必须提交可运行测试与证据；若环境不可用，只能保持阻塞并记录下一步，不得将验收改成“静态完成”。