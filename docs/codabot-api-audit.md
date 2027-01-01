This is by an automated agent, not a human.

# CodaBot 前后端 API 与设置项一致性审计（#1102）

审计对象：`app/src/main/java/com/coda/mobileui/personal/*`（Kotlin 宿主侧，下称「前端」）与 `kernel/maibot-lite/src/lite_android_bridge.py`、`lite_coding_tool.py`、`lite_runtime.py`、`src/config/**`（Python 内核侧，下称「后端」）。

本文审计的 **CodaBot 本地 Chaquopy 桥**不走 HTTP。Kotlin 通过 `getModule("src.lite_android_bridge")` 和 `callAttr` 建桥（`CodaBotRuntime.kt:122–128`），Python 侧的工具通过注入的 `_controller` 调用 Kotlin `Listener`（`lite_coding_tool.py:19,366–376,600–747`），消息和错误则直接回调同一个宿主对象（`lite_android_bridge.py:185–190,349–350`）。这里的 API 一致性指跨语言调用约定；另有实验性 Android WebUI 的 HTTP 服务和 ZCode 的 `app-server --stdio` 通道，不适用这个结论。原审计为只读静态核对。

---

> **历史口径说明**：第 1–8 节保留为 #1102 修复前的审计快照，其中的计数与“待修复”状态
> 不代表当前代码；其中的行号也对应当时的源码。当前前端与桥接计数、后续处置见第 9 节。

## 1. 三类缺陷总表（可直接贴回 #1102）

只列三类：(a) 一方调用、另一方不存在或签名不匹配；(b) 后端有设置项、前端未暴露且用户需要调；(c) 字段类型 / 可空性错配。桌面端专有、设备上无意义的内容不在此表。

| # | 类 | 缺陷 | 证据 | 影响 | 建议 |
|---|---|---|---|---|---|
| A1 | a | Kotlin 超时返回 `{"ok":false,"pending":true}`，Python 只读 `ok`/`message`，`pending` 被丢弃 | `CodaBotRuntime.kt:261-266`；`lite_coding_tool.py:629-630` | 超时被报成硬失败，规划模型会重试同一动作，可能重复发任务（#157 类） | Python 侧读 `pending`，返回「已提交、结果待定，不要重试」 |
| A2 | a | Python 读 `max_output_tokens`，Kotlin 从不发该键 | `lite_android_bridge.py:48`；`CodaBotRuntime.kt:604-621` 只有 `context_window`/`supports_tool_call` | `max_tokens` 永不写入，模型输出上限吃内核默认 | 二选一：Kotlin 补发该键，或删掉 `_model_capability_lines` 的死分支 |
| A3 | a | Kotlin 传 `task`，Python 全仓无读取 | `CodaBotRuntime.kt:612`；`lite_android_bridge.py` 内无 `"task"` 字面量 | 死字段，误导后续维护者以为按任务分流 | 删除该键 |
| A4 | a | `context_read_file` 失败时把 `message` 塞进 `content` | `lite_coding_tool.py:571-574` | 失败文案可能被当文件内容回灌给模型 | 失败分支 `content=""` |
| A5 | a（反向） | `sendToSession` / `stopSession` 在 Kotlin 实现，Python 从不调用 | `CodaBotRuntime.kt:162-166`；`lite_coding_tool.py` 仅 7 处 `_controller.*`（:483/:502/:523/:546/:565/:588/:621） | 11 个 Listener 方法中 2 个是死接口；`coding_agent` 的 send/stop 实际走 `controlSession` | 删除两方法，或改为 `controlSession` 的内部实现 |
| A6 | a（反向） | `WebUiHost` 的 4 个路由无任何前端使用 | `WebUiHost.kt:704` `/api/session/new`、`:729` `/api/session/open/{id}`、`:754` `/api/sessions`、`:771` `/api/messages`；`webui/index.html:125,142,159` 只用 `/api/state`、`/api/send`、`/api/stop` | 多会话 WebUI 能力已实现但不可达 | 前端补会话切换，或标注为预留并加注释 |
| B1 | b | `chat.max_context_size` / `max_private_context_size` 未暴露 | `official_configs.py:835,851`；`SettingsData.kt:117-147` 六个 CodaBot 页面无对应项 | 直接决定「记得多少上下文」，默认 30/60 条，用户无法调 | 第一批：放进 `coda_bot_chat` 页 |
| B2 | b | `chat.reply_timing` 的回复频率三件套未暴露 | `official_configs.py:543,560,578`（`talk_value`/`private_talk_value`/`private_reply_paused`） | 用户最想控的「话多话少」完全不可控 | 第一批 |
| B3 | b | `personality.reply_style` / `multiple_reply_style` 未暴露，桥只写 `personality` 与 `behavior_style` | `official_configs.py:188,204`；`lite_android_bridge.py:262-274` | 回复口吻被写死成内核默认，用户填的人设管不到说话风格 | 第一批：与现有「人设」合并成一个页面 |
| B4 | b | `log.log_level` 未暴露 | `official_configs.py:4766` | 出问题时用户无法自行开 DEBUG 取证，只能靠宿主 AppLog | 第三批：作为排障开关 |
| C1 | c | `CodaBotStore.decode` 的 `optString` 未做 `isNull` 守卫 | `CodaBotStore.kt:146-154` | 显式 JSON `null` 被读成字面量 `"null"`，历史里出现「null」气泡 | 照 `ZCodeModels.kt:105-111` 的 `takeIf { !isNull(...) }` 补守卫 |
| C2 | c | 审批事件 `params.optString("toolName").ifBlank { ... }` 同样无 `isNull` 守卫 | `CodaBotRuntime.kt:93` | `toolName: null` 时 `optString` 返回 `"null"`（非空），`ifBlank` 不触发，提示语变成「工具「null」」 | 加 `takeIf { !isNull("toolName") }` |
| C3 | c | `int(invocation.arguments.get("timeout_seconds") or 20)` 未防非整数 | `lite_coding_tool.py:588-591` | 模型传 `"30"` 之外的形态（如 `"30s"`）抛 `ValueError`，被 `except` 吞成通用工具错误 | 先 `str()` 再 `int()` 并容错 |
| C4 | c（风险） | `bool(response.get("ok"))` 宽松转换 | `lite_coding_tool.py:629` | 当前 Kotlin 恒发 JSON boolean，暂无实际故障；若将来发 `"false"` 字符串会判成真 | 加 `is True` 或类型断言 |

合计 **14 项**：a 类 6 项（其中 A5、A6 为反向缺失）、b 类 4 项、c 类 4 项（C4 为风险非现网 bug）。

### 明确不算缺陷（列出以免误判）

- **内核 WebUI 的 376 个路由前端一个都没调**：`src/webui` 根本不在 Android 打包清单里（`tools/sync-maibot-core.sh:19-20` 的 `MODULES` 无 `webui`），且 `lite_runtime.py:128` 强制 `global_config.webui.enabled = False`，`ENABLE_WEBUI` 默认 `False` 且全仓无 setter（`optional_features.py:42-46`）。这些路由在设备上不可能被访问，属于「未打包」而非「前端漏接」。
- **`a_memorix` 27 个配置段前端无体现**：`src/A_memorix` 未打包，`lite_runtime.py:131` 强制关闭 `a_memorix.plugin.enabled`。整个子系统在 lite 下不工作，不应给用户暴露。
- **`webui` / `mcp` / `plugin_runtime` / `agent` / `maim_message` 段**：运行时被硬关（`lite_runtime.py:127-133`），暴露给用户只会造成「设了没效果」。
- **`telemetry.enable`**：唯一消费方 `common/remote.py:175,270` 只被 `src/main.py:231` 引用，而 `main.py` 不在 payload 内（`app/build/maibot-core/` 无此文件），设备上恒不生效。

---

## 2. 调用链总览：Listener 方法 → Python 调用点

`Listener` 接口共 **11 个方法**（`CodaBotRuntime.kt:20-31`），Kotlin 实现于 `:142-184`。全部返回值是 **JSON 字符串**，Python 用 `json.loads(str(...))` 解析，且每个调用点都被 `try/except` 包住并把异常转成 `success=False`。

| Listener 方法 | 签名 | Python 调用点 | 谁触发 | 返回 JSON | 错误约定 |
|---|---|---|---|---|---|
| `onMessage` | `(id, text)` | `lite_android_bridge.py` 的 `on_message` | 内核产出回复 | 无（回调） | 无 |
| `onError` | `(message)` | 同上 `on_error` | 内核异常 | 无（回调） | 无 |
| `controlSession` | `(action, text, sessionId)` | `lite_coding_tool.py:621` | 工具 `coding_agent` | `{ok, message, pending?}` | `success=ok` |
| `listSessions` | `()` | `:483` | 工具 `session_list` | `{ok, current_session_id, sessions[]}` | `!ok` → 工具失败 |
| `sendToSession` | `(sessionId, text)` | **无** | — | `{ok, message}` | 死接口 |
| `stopSession` | `(sessionId)` | **无** | — | `{ok, message}` | 死接口 |
| `listModels` | `(sessionId)` | `:502` | 工具 `model_list` | `{ok, session_id, models[]}` | `!ok` → 工具失败 |
| `selectModel` | `(sessionId, providerId, modelId, level)` | `:523` | 工具 `model_select` | `{ok, message, pending?}` | `success=ok` |
| `approveTool` | `(requestKey, decision)` | `:546` | 工具 `approve_tool` | `{ok, message}` | `success=ok` |
| `readFile` | `(path)` | `:565` | 工具 `context_read_file` | `{ok, content}` / `{ok:false, message}` | 见 A4 |
| `runTerminal` | `(command, timeoutSeconds)` | `:588` | 工具 `context_run_terminal` | `{ok, output, message}` | 见 C3 |

参数与返回形状逐项核对结果：**类型全部对得上**（Kotlin 侧一律 `JSONObject.put` 原生类型，Python 侧 `str()`/`bool()` 读取）。真正的不一致集中在**字段存在性**而非类型：A1（`pending` 单向）、A2/A3（Kotlin 发、Python 不读）、A5（Kotlin 有、Python 不调）。

统一兜底：`guard()` 把任何异常转成 `{ok:false, message:"<tool> 失败：..."}`（`CodaBotRuntime.kt:204-213`），所以 Python 侧 `except` 分支实际很少触发——异常被静默降级成业务失败，这是**排障盲区**（日志只落 `AppLog`，不回传模型）。

---

## 3. 前端调用但后端缺失 / 签名不匹配

| 调用点 | 期望 | 后端实现 | 结论 | 建议 |
|---|---|---|---|---|
| `CodaBotRuntime.kt:261-266` | `pending` 标记可被消费 | `lite_coding_tool.py:629-630` 只读 `ok`/`message` | **不匹配**（A1） | Python 读 `pending` 并改写提示 |
| `lite_android_bridge.py:48` | 宿主提供 `max_output_tokens` | `CodaBotRuntime.kt:604-621` 不提供 | **缺失**（A2） | 补发或删死码 |
| `CodaBotRuntime.kt:612` | `task` 用于任务分流 | Python 无读取 | **多余字段**（A3） | 删除 |
| `lite_coding_tool.py:571-574` | 失败时 `content` 为空 | Kotlin 返回 `{ok:false, message}` | **语义混用**（A4） | 失败置空 |
| `CodaBotRuntime.kt:162-166` | 被 Python 调用 | 无调用点 | **反向缺失**（A5） | 删除或下沉 |
| `WebUiHost.kt:704/729/754/771` | 被 `webui/` 前端调用 | 前端只用 3 个 | **反向缺失**（A6） | 补 UI 或标预留 |
| `lite_coding_tool.py:413-438` `model_select` 的 `level` | 可省略 | `ZController.kt:1726-1728` 省略时取 `defaultLevel`/`levels.firstOrNull()`，都空则报「该模型未声明推理档位」 | 一致（非缺陷） | — |
| `lite_coding_tool.py:279-298` `timeout_seconds` 1–30 | 上限 30 | `CodaBotRuntime.kt:577` `coerceIn(1,30)` | 一致 | — |
| `lite_coding_tool.py:159+` 只读命令白名单 | 与 Kotlin 侧无重复校验 | Kotlin `runContextCommand` 不校验命令，只 `coerceIn` 超时 | 一致（校验单点在 Python） | 保持 |

补充：`lite_coding_tool.py:301-325` 的 `coding_agent` 动作枚举 `{create,send,stop,close}` 与 `CodaBotRuntime.kt:228-249` 的 `when(action)` 分支**完全对应**，无多余分支。

---

## 4. 后端 WebUI 路由清单与前端使用情况

统计口径：`kernel/maibot-lite/src/webui/routers/**` 下 46 个 `.py` 文件，其中 32 个含 endpoint 定义，共 **366 个**；`src/webui/routes.py` 另有 **10 个**；合计 **376 个**。

前端使用情况：**一个都没用**。`app/src/main/java` 全树无 `8001`、无 `api/webui` 字面量；Coda 自己的 `WebUiHost.kt` 是独立实现（`:22-32` 注释明确说明不复用内核 WebSocket RPC，而是桥接 `ZController`）。

| 目录/文件 | 前缀 | 端点数 | 前端是否使用 |
|---|---|---|---|
| `routers/memory.py` | `/memory` | 135 | 否（且 `A_memorix` 未打包） |
| `routers/config.py` | `/config` | 30 | 否 |
| `routers/expression.py` | `/expression` | 27 | 否 |
| `routers/chat/routes.py` | `/api/chat` | 22 | 否 |
| `routers/system.py` | `/system` | 19 | 否 |
| `routers/emoji/routes.py` | `/emoji` | 15 | 否 |
| `routers/plugin/marketplace.py` | `/marketplace` | 14 | 否 |
| `routers/jargon.py` | `/jargon` | 12 | 否 |
| `routers/reasoning_process.py` | `/reasoning-process` | 10 | 否 |
| `routers/plugin/config_routes.py` | 无 | 8 | 否 |
| `routers/agent.py` | `/agent` | 7 | 否（`agent.enabled` 被强制关） |
| `routers/data_transfer.py` | `/data-transfer` | 7 | 否 |
| `routers/model.py` | `/models` | 6 | 否 |
| `routers/person.py` | `/person` | 6 | 否 |
| `routers/statistics.py` | `/statistics` | 5 | 否 |
| `routers/plugin/management.py` | 无 | 5 | 否 |
| `routers/plugin/webui_extensions.py` | 无 | 5 | 否 |
| `routers/bot_accounts.py` | `/bot-accounts` | 4 | 否 |
| `routers/self_update.py` | 无 | 4 | 否 |
| `routers/user_emoji.py` | 无 | 4 | 否 |
| `routers/plugin/runtime_routes.py` | 无 | 4 | 否（`plugin_runtime.enabled` 强制关） |
| `routers/plugin/repository.py` | 无 | 3 | 否 |
| `routers/avatar.py` | `/avatar` | 2 | 否 |
| `routers/mcp.py` | `/mcp` | 2 | 否（`mcp.enable` 强制关） |
| `routers/text_learning.py` | `/learning/text` | 2 | 否 |
| `routers/plugin/icon_routes.py` | 无 | 2 | 否 |
| `routers/news.py` | `/news` | 1 | 否 |
| `routers/search.py` | `/search` | 1 | 否 |
| `routers/plugin/progress.py` | 无 | 1 | 否 |
| `routers/plugin/zip_install.py` | 无 | 1 | 否 |
| `routers/websocket/auth.py` | 无 | 1 | 否 |
| `routers/websocket/unified.py` | 无 | 1 | 否 |
| `routes.py`（`/api/webui` 前缀，`:49`） | `/api/webui` | 10 | 否 |

### 建议接入清单（按用户价值排序，仅列在 lite 下**真正生效**的能力）

1. **`/config` 的读写接口**（30 个）：当前设置只能靠桥在 `create_android_bridge` 时一次性写入（`lite_android_bridge.py:262-274`），改设置必须重建桥。接入后可做「改完即时生效」，是本文第 5 节所有配置项的前置条件。
2. **`/models`**（6 个）：现在模型列表只来自宿主 `ProviderStore`，内核侧的可用性（`client_type` 是否注册）用户看不到。
3. **`/statistics`**（5 个）：Token 消耗是移动端用户最关心的成本项。
4. **`/emoji`**（15 个）+ `/learning/text`（2 个）：表情包与表达学习属于可见效果。
5. 其余（`/memory`、`/agent`、`/mcp`、`/plugin/*`、`/marketplace`、`/system` 的更新类、`/websocket/*`）在 lite 下要么子系统未打包，要么被运行时强制关闭，**不建议接入**。

---

## 5. 配置项对照（修复前快照：后端 63 段 vs 前端 6 个设置页；当前 5 页见第 9 节）

后端 `kernel/maibot-lite/config/bot_config.toml` 共 **63 个 section**、**340 个唯一键**（389 处叶子赋值）。模型侧 `model_config.toml` 另有 `[inner]`、`[web]`、`[[models]]`、`[[api_providers]]`、`[model_task_config.*]` 5 类段。

前端 CodaBot 设置入口（**修复前快照**）：`SettingsData.kt:117-147` 六个分类（外观/人设/提示词/记忆/模型/聊天），实际落到 `CodaBotProfile` 的 **15 个偏好键**（`CodaBotStore.kt:100-112`）：名称、头像皮肤、头像图、人设、系统提示词、用户称呼、用户背景、规划供应商/模型、回复供应商/模型、气泡样式、动画形象、转发 Coding 事件。

即（**修复前快照**）：**后端 340 个键，前端暴露 15 个**。其中桥真正写进内核的只有 3 个——`bot.nickname`、`personality.personality`、`personality.behavior_style`（`lite_android_bridge.py:261-274`）；其余 12 个是纯 UI 偏好。当前字段与桥接键见第 9 节。

### 未暴露但用户需要调（分 3 批）

**第一批（影响每次对话，接入成本低）**

| 配置项 | 证据 | 为什么值得做 |
|---|---|---|
| `chat.max_context_size` | `official_configs.py:835` | 上下文条数，默认 30，直接决定「记不记得上文」 |
| `chat.max_private_context_size` | `:851` | 私聊默认 60，与 CodaBot 的单聊场景强相关 |
| `chat.reply_timing.talk_value` / `private_talk_value` | `:543` / `:560` | 回复频率，用户抱怨最多的项 |
| `chat.reply_timing.private_reply_paused` | `:578` | 一键静音，私聊场景的强需求 |
| `personality.reply_style` | `:188` | 现有「人设」页只影响 planner，说话风格仍是内核默认 |

**第二批（有可见效果，需要新的 UI 控件）**

| 配置项 | 证据 | 备注 |
|---|---|---|
| `personality.multiple_reply_style` / `multiple_probability` | `:204` / `:218` | 需要列表编辑器，UI 成本较高 |
| `expression.expression_checked_only` / `max_expression_learner` | `:4001` / `:4079` | 表达学习开关与并发，默认 3 |
| `emoji.emoji_send_num` / `max_reg_num` | `:4265` / `:4281` | 表情包数量 |
| `response_splitter.enable` / `max_length` / `max_sentence_num` | `:4638` / `:4651` / `:4664` | 长回复切分，移动端观感明显 |
| `chinese_typo.error_rate` | `:4553` | 错别字拟真度 |
| `visual.max_image_num` / `image_quality` | `:325` / `:307` | 图片理解 |

**第三批（排障/进阶，默认隐藏）**

| 配置项 | 证据 | 备注 |
|---|---|---|
| `log.log_level` | `:4766` | 用户自取日志的前提；建议藏在「关于」页长按入口 |
| `keyword_reaction.keyword_rules` / `regex_rules` | `bot_config.toml:396-397` | 消费方 `maisaka_generator_base.py:504-513` 确实在跑，但规则编辑 UI 成本高 |
| `chat.enable_reply_at` | `bot_config.toml:36` | 小众偏好 |
| `debug.show_maisaka_thinking` | `bot_config.toml:446` | 调试用 |

**不建议暴露**：`a_memorix.*`（27 段，未打包）、`webui.*`、`mcp.*`（4 段）、`plugin_runtime.*`（2 段）、`maim_message.*`、`agent.*`、`telemetry.*`、`database.*`（`save_binary_data` 全仓无消费方，仅 `official_configs.py:5446` 定义）——运行时被 `lite_runtime.py:127-133` 强制关闭或无消费方，暴露即「设了没效果」。

### 模板默认值与 schema 默认值漂移（6 处，非类型问题）

| 位置 | 模板值 | schema 默认 | 证据 |
|---|---|---|---|
| `[webui] webui_style` | `0` | `2` | `bot_config.toml:472` vs `official_configs.py:5329-5331` |
| `[mcp] servers[].enabled` | `false` | `True` | `bot_config.toml:486`（`servers = []`，无默认项）vs `official_configs.py:5698-5699`（`default=True`） |
| `[personality] behavior_style` | 短版 | 长版 | `bot_config.toml:30` vs `official_configs.py:148+` |
| `[chat.reply_style] group_chat_prompt` | 短版 | 长版 | `bot_config.toml:67` |
| `[chat.reply_style] private_chat_prompts` | 短版 | 长版 | `bot_config.toml:70` |
| `[a_memorix.image_memory] max_bytes` / `[log] log_file_max_bytes` | 字面整数 | `10 * 1024 * 1024` / `5 * 1024 * 1024` | 语义等价，非缺陷 |

影响面：**Android 不受影响**——`bot_config.toml` 不在 payload 内（`app/build/maibot-core/` 无 `config/` 目录），设备上由 `generate_new_config_file` 从 pydantic 默认值生成（`config.py:772-786`）。漂移只影响桌面端与 WebUI 用户。

---

## 6. 字段类型审计（`optString` / `optInt` / `optBoolean` / `optJSONArray`）

`personal` 包内全部 `opt*` 用法共 **10 处**，逐条核对后端实际类型与可空性：

| 位置 | 字段 | 后端实际类型 | 可空 | 结论 |
|---|---|---|---|---|
| `CodaBotRuntime.kt:93` | `params.toolName` | 来自 `ZController` 审批事件 | 是 | **缺陷 C2**：`optString` 对显式 `null` 返回 `"null"`，`ifBlank` 不触发 |
| `CodaBotStore.kt:146` | `id` | string | 是 | 风险：`"null"` 会通过 `ifEmpty` 检查，成为消息 id |
| `CodaBotStore.kt:147` | `fromUser` | boolean | 是 | 风险：非布尔（如 `"true"`）静默变 `false` |
| `CodaBotStore.kt:148` | `text` | string | 是 | **缺陷 C1**：显式 `null` → 字面量 `"null"` 气泡 |
| `CodaBotStore.kt:151` | `timestamp` | long | 是 | 安全：有 `takeIf { it > 0L }` 守卫（#145 已修） |
| `CodaBotStore.kt:152-153` | `replyToId` / `replyToText` | string | 是 | 风险：`"null"` 会让「回复」气泡显示成引用 null |
| `CodaBotStore.kt:154` | `replyToFromUser` | boolean | 是 | 同 `:147` |
| `CodaBotStore.kt:206` | `optJSONObject(i)` | 数组元素 | 是 | 安全：`decode(null)` 返回 `null` 并计入 `bad` |
| `CodaBotStore.kt:245` | `optJSONObject(i)` | 同上 | 是 | 同上 |
| `CodaBotHistoryBatch.kt` | 无 `opt*` | — | — | 纯切片逻辑，无解析 |

**#947 类 null-coercion 模式**：Android 的 `optString` 对显式 JSON `null` 返回**字面量 `"null"`**（非空串），因此 `ifEmpty`/`isNotEmpty()` 都拦不住。`ZCodeModels.kt:105-111` 已为此写下注释并逐个加 `isNull` 守卫（`:109-110`、`:121`、`:134`、`:159`、`:173`、`:207-209`、`:213`、`:219`、`:233`、`:243`），`parseTodoArray`（`ZCodeModels.kt:479-497`）同样处理。**`personal` 包完全没有跟进这套守卫**——C1、C2 就是同一根因在新代码里的复现。

Python 侧类型转换风险：

| 位置 | 写法 | 风险 |
|---|---|---|
| `lite_coding_tool.py:629` | `bool(response.get("ok"))` | C4：字符串 `"false"` 会被判真 |
| `lite_coding_tool.py:588-591` | `int(...timeout_seconds...)` | C3：非纯数字字符串抛 `ValueError` |
| `lite_android_bridge.py:48` | `int(item.get("max_output_tokens") or 0)` | 宿主若不发（当前正是如此，A2），恒为 0，`max_tokens` 永不写 |
| `lite_coding_tool.py:483/502/565` | `json.loads(str(...))` | 若 Kotlin 返回非 JSON（如异常文本），抛 `JSONDecodeError` 被 `except` 吞成通用错误 |

`_client_type()` 的字符串映射（`lite_android_bridge.py:14-36`）与宿主 `apiType` 取值域的对照：宿主可产出 `openai-chat-completions`、`openai-responses`、`anthropic-messages`、`gemini*`、`doubao-web-anonymous`（`ProviderStore.kt:694`）。映射结果：前三者之外的 `anthropic*` 落 `unsupported`（内核无 anthropic 客户端，#796 已在注释中说明），`doubao-web-anonymous` 是 ASR 专用、不经过内核。**`unsupported` 不会被早期拒绝**——`_write_model_config` 照常写入，失败推迟到请求期抛 `KeyError("... 类型的 Client 未注册")`（`llm_models/model_client/base_client.py:688,696,728`）。建议在桥创建时就报可读错误。

另：`ProviderStore.kt:694` 解析供应商时 `api?.optString("type") ?: "openai-chat-completions"` 用了 `?:`，但 `optString` 返回非空字符串 `"null"` 时 `?:` 不触发，同样属 #947 类；`:549` 的 ASR `optString("apiType").ifEmpty{...}` 同理。

---

## 7. 结论与建议修复批次

**结论**：CodaBot 的跨语言桥在**类型层面是干净的**（11 个方法、参数与 JSON 形状全部对得上，TOML 与 pydantic schema 之间 0 处类型不匹配），问题集中在三处：**单向字段**（A1/A2/A3）、**死接口**（A5/A6）、**null-coercion 未跟进 #947 修法**（C1/C2 及 `ProviderStore` 同类）。配置侧的主要矛盾不是「缺功能」而是「340 个键只暴露 15 个」，且大量段在 lite 下被强制关闭、不该暴露。

**建议修复批次**：

1. **P0（真 bug，小改动）**：C1、C2（补 `isNull` 守卫，与 `ZCodeModels` 对齐）、A1（Python 读 `pending`）、A4（失败时 `content` 置空）、C3（`timeout_seconds` 容错）。
2. **P1（接口清理）**：A5（删 `sendToSession`/`stopSession` 或下沉进 `controlSession`）、A3（删 `task`）、A2（补发 `max_output_tokens` 或删死分支）、A6（WebUI 补会话切换或标预留）。
3. **P2（配置接入）**：第 5 节第一批 5 项，前置是接入 `/config` 读写（第 4 节第 1 项）。
4. **P3**：第 5 节第二批、第三批。
5. **不做**：`a_memorix`、`webui`、`mcp`、`plugin_runtime`、`agent`、`maim_message`、`telemetry`、`database` 的暴露；内核 376 个 WebUI 路由的接入。

---

## 8. 局限（待验证项）

本审计全部基于**静态阅读**，未做任何运行时探测，以下结论有边界：

1. **路由计数是静态正则统计**：376 = `routers/**` 366 + `routes.py` 10，按 `@router.<verb>` / `@main_router.<verb>` 装饰器计数；若存在装饰器工厂、动态注册或 `add_api_route`，实际数会偏小。未启动内核验证。
2. **未运行任何一端**：Python 3.10 环境缺 `tomllib`/`pydantic`/`tomlkit`，无法 import 内核，也无法验证桥的实际 JSON 往返。A1/A2/A3 的结论来自双向 grep（一侧有、另一侧无字面量），而非实测报文。
3. **`#947` 类结论依赖 Android `org.json` 语义**：`optString` 对显式 `null` 返回 `"null"` 是 `ZCodeModels.kt:105-111` 的既有注释结论，本文沿用未再实测。
4. **`params.toolName` 的真实形态未验证**：`CodaBotRuntime.kt:93` 的 `params` 来自 `ZController.Listener.onSessionPermissionRequest`，其上游是内核 bundle（`app/src/main/assets/core/zcode.cjs`），未反查该 JSON 是否会带 `null`。C2 因此标为「缺陷」而非「现网故障」，需抓一次真实审批事件确认。
5. **未覆盖 `app/src/main/java/com/coda/mobileui/core/` 全量**：`ZController.kt`、`ZCodeModels.kt`、`ProviderStore.kt`、`WebUiHost.kt` 只审了与 CodaBot 桥接相关的部分；其余 `opt*` 用法（`ZCodeModels` 有 30+ 处）未逐条核对。
6. **模板漂移的 6 处只做了值比较**，未确认是否有 `legacy_migration.py` 覆盖（该文件存在 `keyword_reaction` 迁移逻辑，`:320-321`），可能有未读到的迁移路径。
7. **本文引用的计数（修复前快照）**：WebUI 路由 376；`bot_config.toml` 63 段 / 340 唯一键；pydantic schema 字段 388；前端 CodaBot 偏好 15 个、设置页 6 个；Listener 方法 11 个（7 个被调用 / 2 个回调 / 2 个死接口）；`personal` 包 `opt*` 用法 10 处；缺陷 14 项。当前前端与桥接计数见第 9 节。
8. **未验证 `a_memorix` 是否真的完全不工作**：`maisaka/memory/heuristic_injector.py:64,176,296` 等确实读 `global_config.a_memorix.integration`，若这些路径在插件关闭时仍被调用，行为是「读了配置但功能不可用」，需要运行期确认。

---

## 9. 修复状态（#1102 收尾）

### 当前前端与桥接计数

以下只按当前源码复核设置入口、个人配置与本地桥，不更新第 1–8 节中的后端路由、模板或 schema 统计：

- `SettingsData.kt:116–148` 的 Coda Bot 一级设置页为 **5 个**：形象与名称、人设与提示词、了解你、规划与回复模型、聊天与数据；系统提示词已并入“人设与提示词”（`SettingsData.kt:1642–1664`），内核调试日志在通用“日志”页（`SettingsData.kt:1799–1812`）。
- `CodaBotProfile`（`CodaBotStore.kt:19–52,80–83`）有 **17 个字段**（`name`、`avatarSkinId`、`avatarUri`、`persona`、`systemPrompt`、`userName`、`userAbout`、`plannerProviderId`、`plannerModel`、`replyProviderId`、`replyModel`、`bubbleStyle`、`petAnimation`、`privateContextSize`、`replyStyle`、`privateReplyPaused`、`kernelDebugLog`）；`forward_coding_events` 仍是独立偏好，不是 profile 字段。
- `create_android_bridge` 除 `instance_dir` 和 `host` 外接收 **10 个**由 profile 派生的参数（`lite_android_bridge.py:354–367`）。建桥时写入 **9 个**独立的 `global_config` 键（`:237–260,283–298,328–348`，不计另写的模型配置文件）：`bot.nickname`、`personality.personality`、`personality.behavior_style`、`chat.max_private_context_size`、`personality.reply_style`、`chat.reply_timing.private_reply_paused`、`log.log_level`、`log.console_log_level`、`log.file_log_level`。
- `CodaBotRuntime.Listener`（`CodaBotRuntime.kt:21–31,122–177`）有 **9 个方法**：7 个工具调用（session、model、审批、文件、终端）与 2 个回调（`onMessage`、`onError`）；`sendToSession` / `stopSession` 已不在接口内。

### 分批处置

原审计的 14 项分三批处置。B 类只选取适合私聊的设置与排障开关，并非所有相关字段均已可配置；下表也不代表端到端验证通过。

| 批次 | 项 | PR |
| --- | --- | --- |
| 第一批（C 类 + A 类真 bug） | C1、C2、C3、C4、A1、A4 | #1124 |
| 第二批（私聊设置） | B1 私聊上下文条数、B2 暂停私聊回复、B3 单一回复口吻 | #1129 |
| 第三批（清理） | A2、A3、A5、A6、B4 | #1130 |

第二批接入 `chat.max_private_context_size`、`chat.reply_timing.private_reply_paused` 与 `personality.reply_style`；未开放群聊 `chat.max_context_size`、`talk_value` / `private_talk_value` 或多口吻选择。

第三批各条的落地方式：

- **A2**：删掉 `_model_capability_lines` 死分支（CodaBot 的 `providerConfig()` 不下发 `max_output_tokens`，原分支无法据此设置 `max_tokens`）。要恢复输出上限，应在 `ProviderStore.Provider` 上加字段并真正下发，而不是复活这段读不到键的代码。
- **A3**：`providerConfig()` 不再传 `task`（这条桥接路径未读取该字段）。
- **A5**：删掉 `Listener.sendToSession` / `Listener.stopSession` 及两个只服务于它们的私有 helper（`coding_agent` 的发送/停止走 `controlSession`）。
- **A6**：实验性 Android `WebUiHost` 的 4 个多会话路由（`/api/session/new`、`/api/session/open/{id}`、`/api/sessions`、`/api/messages`）为保留能力（`WebUiHost.kt:704–798`）。仓内 `webui/index.html:125,142,159` 只调用 `/api/state`、`/api/send`、`/api/stop`。前端不打进 APK，而是按需从 Release 下载 `coda-webui.zip`（`WebUiHost.kt:20–38,145–164`）；设备实际下载版本的调用范围须另核。这与 Python 内核 WebUI 路由统计无关。
- **B4**：设置 → 日志 → 排障中的「内核调试日志」在建桥时生效，修改后需重新打开 Bot 页。`log.log_level`、`log.console_log_level`、`log.file_log_level` 同步设为 DEBUG（开）或 INFO（关）；内核日志模块可用时也更新 `LOG_CONFIG` 和控制台、文件两个 handler（`lite_android_bridge.py:271–298,345–346`）。调试日志可能含敏感信息，请在排障后关闭并重建桥，共享前先脱敏。

**仍未开放的示例（见第 5 节）**：`multiple_reply_style`、`expression.*`、`emoji.*`、`response_splitter.*`、`chinese_typo.*`、`visual.*`、`keyword_reaction.*`、`chat.enable_reply_at`、`debug.show_maisaka_thinking` —— 需要新 UI 控件或属于小众偏好，留待后续按需接入。**不建议暴露**的那些（`a_memorix.*`、`webui.*`、`mcp.*`、`plugin_runtime.*` 等）仍按第 7 节第 5 条不做。
