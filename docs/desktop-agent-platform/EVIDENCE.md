# 第二阶段验收证据规范（S2-0005）

> 对应 ACCEPTANCE-S2 §1：`PASS` 必须可重放，记录 commit、环境、版本、命令、结果和日志位置。
> 本文件定义证据目录、模板与 Gate 归属，避免「代码在、单测过」被当成发布验收。

## 1. 目录与命名

```text
artifacts/acceptance/S2/<gate>/<UTC 时间>-<run 或短 sha>/
  meta.json         # 机器可读：gate/任务 ID、commit、环境、版本、命令、结论
  summary.md        # 人读摘要：做了什么、看到什么、还缺什么
  logs/             # 原始输出（命令 stdout/stderr、CI 日志片段）
  shots/            # 真机/桌面截图或录屏帧；UI 改动必须有改前与改后
```

CI 产物沿用既有 artifact 名并加前缀，便于和本地证据对齐：
`unit-test-reports-<sha>-attempt<attempt>`、`platform-evidence-<sha>`、`android-node-<sha>`。

## 2. meta.json 模板

```json
{
  "schemaVersion": 1,
  "gate": "S2-G4",
  "tasks": ["S2-0401", "S2-0406"],
  "acceptance": ["S2-LIFE-005"],
  "commit": "<40 位 sha>",
  "environment": { "device": "Pixel 7 / Android 14", "desktop": "macOS 15.2 arm64", "network": "同一 LAN、无公网" },
  "versions": { "apk": "<versionName>", "core": "<version>", "protocol": 1 },
  "commands": ["…"],
  "result": "PASS|FAIL|BLOCKED|NOT RUN",
  "evidence": ["logs/android.log", "shots/restart-after-kill.png"],
  "notes": "失败/阻塞时的具体原因与下一步"
}
```

规则：

1. `result` 只写本节四个值；`IMPLEMENTED`、`TESTED(JVM)` 不能出现在这里。
2. 每个 Gate 至少一条 `PASS` 证据，且引用的日志与截图必须在目录内。
3. 复跑覆盖旧证据时新增目录，不覆盖历史；删除证据需在 PR 中说明。

## 3. Gate 归属

| Gate | 责任任务 | 证据重点 |
|---|---|---|
| S2-G0 | S2-0001~S2-0005 | 基线、缺口归属、状态词表、证据规范本体 |
| S2-G1 | S2-0101~S2-0106 | canonical 契约 golden diff、迁移与故障注入报告 |
| S2-G2 | S2-0201~S2-0210 | Node/Rust 对照、单写权威、切换与回滚日志 |
| S2-G3 | S2-0301~S2-0306 | 三平台安装/后台/升级实测与 GPUI 产品链路 |
| S2-G4 | S2-0401~S2-0407 | 真机配对、加密、撤销、双向控制、收据持久化 |
| S2-G5 | S2-0501~S2-0507 | PA 单会话、分区与重连、可靠命令、成果交接 |
| S2-G6 | S2-0601~S2-0607 | 目标版本、暂停、接管与审计 |
| S2-G7 | S2-0701~S2-0710 | 记忆写入/检索/解释/遗忘与敏感边界 |
| S2-G8 | S2-0801~S2-1003 | WSL/SSH/容器、配置预览回滚、Agent 维护 |
| S2-G9 | S2-1101~S2-1105 | 全量真实 Agent 服务与能力矩阵 |
| S2-G10 | S2-1201~S2-1208 | 三平台/真机/故障/性能/许可/发布说明 |

## 4. 当前状态

第二阶段尚未有任何 Gate 通过。已实现但未真机/真实服务验收的项目（例如 S2-0401）只有
JVM 证据，按 ACCEPTANCE-S2 §8 不能计入 Gate。

## 5. 本地契约测试索引（不判定 Gate）

### S2-0203 reconnect

- **范围**：S2-RUST-001 / CORE-003 的已持久化事件读取。2026-12-29，Ubuntu 22.04.5 aarch64，Rust/Cargo 1.75.0、Node 24.18.1、rusqlite 0.31.0（bundled）。提交可用 `git log -1 --format=%H -S reconnect_snapshots_match_node -- platform/core-rs/crates/core-journal/tests/interop.rs` 定位。
- **复现**：在 `platform/core-rs` 执行 `cargo test -p core-journal --test interop --test rpc --test services reconnect`。须安装 Node 24；未安装时互操作用例跳过，不能作为对拍证据。全量日志入口为该提交的 Platform → rust → cargo test 步骤。
- **先失败后修复**：原 `core.resume` 在缺口仅返回游标，订阅快照没有消息，未知会话重连未报错。修复后下列 4 例通过，其中 Node 先写临时库并关闭，Rust 再打开；9 个请求逐字段对比 `result`（仅略过 `generatedAt`）。

```text
test reconnect_snapshots_match_node ... ok
test reconnect_to_unknown_session_is_not_found ... ok
test reconnect_after_trim_restores_attached_services_and_scoped_state ... ok
test reconnect_bounds_messages_and_scoped_events ... ok
```

- **边界**：全局消息按最近 50~500 条消息事件截窗后去重；会话快照只读本会话游标前的 200 个序号窗口（含当前序号）；交互按投影取至多 200 条。测试不涵盖适配器事件完整落库、通知服务、真实 UI/设备重连或切换回滚，S2-G2 不据此通过。
