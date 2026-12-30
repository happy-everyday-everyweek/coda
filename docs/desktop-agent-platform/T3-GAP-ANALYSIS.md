# 对照 T3 Code 的能力缺口清单

> 目的：把「本仓库规格 + T3 Code 实际行为」与当前实现的差距逐条列出，作为 PR #13 继续打磨的依据。
>
> 来源分两类，分开标注，不混用：
> - **规格内**：`SPEC.md` / `SPEC-S2.md` / `ACCEPTANCE.md` / `TODO-S2.md` 已经要求，当前未完成；
> - **T3 对照**：T3 Code 有、本仓库规格没写、但产品定位高度重合而值得补齐的能力。
>
> T3 Code 事实来源：`pingdotgg/t3code`（93226 star，TypeScript）`docs/user/` 与 `docs/internals/`。
> 每条都标了具体文档，便于复核。未在仓库中核实到的，明确写「未找到证据」。

## 0. 现状基线

- 分支 `feat/desktop-agent-platform`，head `e9c9d2a8`。
- Node 测试 **432 通过 / 0 失败**；Rust `cargo test --all` **157 通过 / 0 失败**。
- CI 24 通过 / 4 跳过 / 0 失败。
- 核心 RPC：`core.hello/subscribe/resume/snapshot/command/diagnostics/capabilityMatrix`，加终端与成果读取。
- 命令类型 15 种，其中 `pa.send` / `device.pair` 明确报 `UNSUPPORTED_CAPABILITY`。

---

## 1. 权限模式（T3：`docs/user/permission-modes.md`、`managed-policy.md#permission-modes`）

### 1.1 我们缺的

| # | 缺口 | 来源 | 当前事实 |
|---|---|---|---|
| P-1 | 四档权限模式本身（Supervised / Auto-accept edits / Auto / Full access） | T3 对照 | `MOCK_CAPABILITIES.session.permissionMode = false`；各适配器只有 `permissionModeSwitch` 声明位，没有统一四档模型 |
| P-2 | 模式按线程设置，composer 内切换（快捷键 / 模型选择器） | T3 对照 | 无 `permission.set` 命令，无线程级模式字段 |
| P-3 | 新线程默认值在设置配置，项目可覆盖 | T3 对照 | 无设置层，无项目级覆盖 |
| P-4 | 管理员托管策略限制可选模式 | T3 对照 | 无 |
| P-5 | 子 Agent 审批请求带子 Agent 名字出现在父会话，无需切线程 | 规格 9.7 + T3 | **规格已要求**（9.7「审批可以来自主 Agent 或子 Agent，需显示真实来源」），但 `InteractionRequest` 无 `subagentName`/`parentSessionId` 字段，`approvals.subagent = false` |
| P-6 | 低于 Full access 时，内置 PR 工具推送若会触发本地 git hook（`pre-push`、`reference-transaction`、`hook.<name>.command`）则每次确认，列出分支与 hook 文件，拒绝即取消推送，**无「永远允许」** | T3 对照 | 无 PR 工具，无 hook 检测，无该确认流 |
| P-7 | 模式不阻止 agent 追问澄清问题 | T3 对照 | 无模式模型，无从体现 |
| P-8 | 各 provider 的模式差异降级语义（如 OpenCode 无 Auto 则回落询问；Kiro 只有两档） | T3 对照 | 无模式模型 |

### 1.2 判定

P-5 是**规格内缺口**，优先级最高。P-1~P-4、P-6~P-8 是 T3 对照，需要先补模式模型。

---

## 2. 会话与工作区（T3：`diffs.md`、`multi-repo-projects.md`、`source-control.md`）

| # | 缺口 | 来源 | 当前事实 |
|---|---|---|---|
| W-1 | worktree **创建**与隔离（每线程在自己的 worktree 工作） | 规格 9.3 + T3 | 规格 9.3 写「支持时创建隔离 worktree」；实现只有 `git worktree list` 检测，无创建 |
| W-2 | 一键 commit / push / 开 PR | T3 对照 | 仓库内无任何 git 写操作（`commit`/`push`/`add` 均无），无 GitHub 集成 |
| W-3 | 按轮次 diff（只含该轮编辑/提交/冲突修复，排除 pull/merge/rebase 带入的无关文件） | T3 对照 | diff 只作为 artifact 落日志，无轮次归属计算 |
| W-4 | 分支对比（相对基线的全量改动） | T3 对照 | 无 |
| W-5 | diff 源切换器：Turn changes / Uncommitted / Changes / Commits | T3 对照 | 无 |
| W-6 | Commits 视图（最近 100 个本地提交逐个查看） | T3 对照 | 无 |
| W-7 | 多仓项目 + diff 面板仓库选择器 + 线程详情按仓库展开 | T3 对照 | 工作区是单目录模型 |
| W-8 | diff 内查找（`mod+f`，跨已加载文件、自动展开匹配文件） | T3 对照 | 无 |
| W-9 | 行内审阅评论 → composer 的 inline context chips | T3 对照 | 无 |
| W-10 | diff 设置（统一/并排、色盲配色、隐藏空白、默认展开/折叠） | T3 对照 | 无 |

### 判定

W-1 是**规格内缺口**。W-2~W-10 是 T3 对照。W-3/W-4 是「diff 正确性」的核心，值得优先。

---

## 3. PR 与 Issue 工作流（T3：`source-control.md`）

| # | 缺口 | 来源 |
|---|---|---|
| G-1 | 行内评论提交前先存本地草稿 | T3 对照 |
| G-2 | 审阅中新提交必须先 Load new commits 才能合并/提交 | T3 对照 |
| G-3 | 保存视图（筛选/排序按设备存） | T3 对照 |
| G-4 | 标记已看文件（勾选折叠、新推送重新展开、与 GitHub 原生同步） | T3 对照 |
| G-5 | 批量拖拽关闭多个 PR（按 Esc 取消） | T3 对照 |
| G-6 | auto-merge | T3 对照 |
| G-7 | 开回滚 PR | T3 对照 |
| G-8 | 合并时去掉 agent 的 co-author / generated-by trailer（保留人类 co-author） | T3 对照 |
| G-9 | 手机端跨环境看 PR，列表/详情/guide/diff 离线可读 | T3 对照 |
| G-10 | Work on PR → 在 PR 分支上直接开 worktree 线程 | T3 对照 |
| G-11 | Issue 多宿主（GitHub/GitLab/Azure DevOps/Forgejo/Linear/Jira Cloud）浏览筛选搜索评论编辑流转 | T3 对照 |
| G-12 | Review guides（beta）：Guide 标签、Write guide、临时只读 checkout、按序导览、标注 Look closely、机械性改动归后、强调与排序可配置 | T3 对照 |

### 判定

整块**完全缺失**。这是 T3 对照里影响面最大的部分，但它依赖 W-2（git 写操作）与宿主集成，
不是单点可补；需要先有人工确认的取舍。

---

## 4. PR 监听（T3：`source-control.md#linked-pull-requests-and-watching`）

| # | 缺口 | 来源 |
|---|---|---|
| R-1 | 服务端每 **2 分钟**轮询被监听 PR | T3 对照 |
| R-2 | 唤醒事件：检查失败、必需检查通过、他人新评论/审阅、冲突、merge-queue 掉出、合并/关闭 | T3 对照 |
| R-3 | 监听中线程常驻 Working 区，不自动 settle | T3 对照 |
| R-4 | 自动停止：合并/关闭、Stop、settle/archive、连续 10 次纯评论唤醒、连续 8 次读取失败 | T3 对照 |
| R-5 | 子 Agent 不能监听，由父线程监听 | T3 对照 |

### 判定

完全缺失，依赖第 3 节。

---

## 5. GitHub stacks（T3：`source-control.md#github-stacks`）

| # | 缺口 | 来源 |
|---|---|---|
| K-1 | PR 页面显示 stack 层级位置与导航 | T3 对照 |
| K-2 | Merge stack：选中 PR 与其下所有开放层一起合，尊重分支规则与 merge queue | T3 对照 |
| K-3 | Rebase stack：自底向上更新远端分支，不改本地 checkout，可能重写历史并重跑检查 | T3 对照 |

### 判定

完全缺失，依赖第 3 节。

---

## 6. 远程与多端（T3：`remote-access.md`、`internals/05_remote.md`、`06_t3-connect.md`）

| # | 缺口 | 来源 | 当前事实 |
|---|---|---|---|
| M-1 | 长期非对称设备身份、二维码/短码配对、指纹确认、按设备撤销 | **规格 11.3**（S2-0402） | Android 桥仍是对称令牌 + 一次性数字配对码；`SYNC-109` 保持 BLOCKED |
| M-2 | 端到端加密、版本协商、防重放 | **规格 11.3**（S2-0403） | Android 桥明文 TCP；`sync/crypto.mjs` 有 X25519+HKDF+ChaCha20 实现但未接入 Android 桥 |
| M-3 | Keystore/StrongBox 与桌面 OS 秘密存储、凭据迁移 | **规格 11.3**（S2-0404） | 无 |
| M-4 | scope（读/控制/审批/终端/文件/维护）、限流、撤销订阅 | **规格 11.3**（S2-0405） | 无 |
| M-5 | 三种接入：本地网络 / Tailscale / 中继 | 规格 11.2（可选）+ T3 | 只有局域网 TCP；`SYNC-110` OPEN |
| M-6 | PR 共享跨环境路由，凭据不出本机 | T3 对照 | 无 |

### 判定

M-1~M-4 是**规格内 P0 缺口**，正是这次要求里「确认桌面端与 Android 节点桥的双向链路完整可用」的核心。
M-5/M-6 是可选或 T3 对照。

---

## 7. 性能与体验

| # | 缺口 | 来源 | 当前事实 |
|---|---|---|---|
| F-1 | 掉帧当 bug 处理，有可量化标准与回归测试 | 规格 PERF-002/003 + T3 `internals/16_performance-regressions.md` | 交互延迟 PERF-002 无 profiling 基建，`PERF-102` BLOCKED；CI 只有冷启动读数 |
| F-2 | 长列表虚拟化、流式不重建全部消息 | 规格 12.2 | GPUI 壳未做长列表虚拟化 |

### 判定

F-1 规格内已有条目但缺基建；需要先定可测指标。

---

## 8. 结论与建议顺序

### 8.1 可以立即在这轮做的（规格内 + 局部可控）

1. **P-5 子 Agent 审批来源**：给 `InteractionRequest` 加 `subagentName` / `parentSessionId`，
   在审批事件里透出，三端显示。规格 9.7 已明确要求，改动集中。
2. **W-1 worktree 创建**：在 `workspace.mjs` 补 `git worktree add/remove`，带路径校验与清理。
   规格 9.3 已要求。
3. **M-1/M-2 Android 桥接入已有加密与身份**：`sync/crypto.mjs` / `identity.mjs` 已经实现且有测试，
   缺的是接到 Android 桥。这是双向链路可信度的关键一步。

### 8.2 需要先确认取舍的（T3 对照，影响面大）

- **权限模式四档（P-1~P-4）**：要动命令契约、适配器能力矩阵、三端 UI、设置层。
- **GitHub/PR/Issue 整块（第 3~5 节）**：依赖 git 写操作与宿主集成，工作量远超单轮；且「自动推送、
  开 PR、合并」涉及对外副作用，需要明确授权边界。
- **PR 监听与 stacks**：依赖上一项。

### 8.3 本机无法验收的（必须保持 BLOCKED / UNVERIFIED）

- Android 真机：无 adb、无设备、无真实服务账号。S2-0406/0407 无法完成。
- 真实 Agent provider：只有 Mock。S2-11 全部保留 UNVERIFIED。
- 不允许用 mock 网关冒充真机或真实服务验收（SPEC-S2 §2）。

### 8.4 建议

先做 8.1 的三项（规格内、局部、可测），同时把 8.2 的取舍点整理成明确选项交给项目所有者确认，
而不是单方面按 T3 Code 的形状重写产品范围。
