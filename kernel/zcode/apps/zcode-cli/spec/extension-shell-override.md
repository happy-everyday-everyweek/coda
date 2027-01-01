# Bash 扩展终端：同进程选择和执行

`posix-bash` 是运行时内部的执行协议；不增加 RPC 字段。宿主声明扩展终端，
会话持有 `ExecutionShellSelection`，不持有可执行的启动参数或命令环境。

```text
宿主 env → 初选（用户配置优先，否则扩展或 legacy）→ 会话 selection
宿主 env + 可执行性检查 ──────────┐                       ↓ Bash shellOverride
                               └→ adapter 重解扩展并校验 → file + argv + SHELL
命令 env（base / set / unset）────────────────────────────→ 子进程环境
```

- 初选和执行均以 bootstrap 注入的宿主环境为准（未注入才默认进程环境）。
  `resolveExecutionCommand` 可单独接收 `shellSelectionEnv`；已有直接调用未分离环境时使用传入的 `env`。
  `exists` 检查适用于两次解析；缺省按原有执行权限检查。命令 overlay 不参与 Bash 终端选择或校验。
- 扩展 override 使用与初选相同的解析器和宿主声明。校验路径、方言和选择 id；
  启动器 id 包含启动配置的摘要，不把 prefix/entry 明文写入快照。同路径的直接 shell
  与启动器不是同一选择，替换 guest、前缀或登录模式也不能沿用旧启动器选择。
  初选时无可用扩展可退回 legacy；已有扩展选择失效则在 spawn 前报错（`spawn_error`），
  不运行别的程序、不把启动器当裸 shell，也不为启动器旁路执行 shell 初始化快照。
- 合法启动器按 `prefix → entry → -c → 可选 -l → command` 组装，`SHELL` 取 entry
  末尾或宿主声明的 shell。保留前缀或入口单独声明、未指定 LAUNCH_EXEC 时使用声明的 shell
  的兼容性。每项 JSON 数组解析失败仍按该项为空处理；若明确提供 LAUNCH_EXEC 却无任何有效参数，
  视为不可用而非裸 shell。直接 shell、用户配置、通用 shell 和 argv 模式不借用其它终端的启动参数。
- 冷恢复维持原策略：持久化的 `source: extension` 判为 invalid，不安装到 runtime；
  由当前宿主重新选择。既有用户配置快照的恢复规则不变。

验收覆盖同进程初选到 override（全局环境缺失或指向别的程序、注入 exists、启动配置失效）、
真实 ExecutionPort 子进程的 argv 和环境、命令 overlay、直接和用户指定 shell、Bash 工具传参及冷恢复。
