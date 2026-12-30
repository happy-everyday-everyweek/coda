# PR 审查配置

这里记录本仓库接入的自动审查，以及**需要你手动点几下**才能启用的部分（GitHub App 无法由代码仓库自行安装）。

## 一、已随仓库生效（不需要任何密钥）

| 工作流 | 内容 | 是否阻塞 |
| --- | --- | --- |
| `pr-lint.yml` | ktlint + detekt 结果经 reviewdog 发成 PR 行内评论，只报新增行 | 否（`fail-level=none`） |
| `pr-meta.yml` | 标题规范（Conventional Commits）、必须关联 Issue、依赖变更审查、gitleaks 密钥扫描、改动规模标签 | 仅「关联 Issue」失败会红 |
| `codeql.yml` | CodeQL 语义分析（public 仓库免费），push 与每周一跑 | 不参与 PR |

`pr-lint.yml` 的两个 jar 与 `tools/lint.sh` 用同一版本（ktlint 1.8.0、detekt 1.23.8），
本地跑出来的结论与 CI 一致。

`pr-meta.yml` 的 size 标签由工作流自己创建（`size/S`、`size/M`、`size/L`、`size/XL`），无需预建。

## 二、LLM 审查：OpenCodeReview（当前主路径）

仓库使用 [alibaba/open-code-review](https://github.com/alibaba/open-code-review)（Apache-2.0，5.8 万 star）
做 PR 自动审查，工作流在 `.github/workflows/ocr-review.yml`。它采用确定性工程与 Agent 混合架构：
先做精确的文件选择、智能文件打包和规则匹配，再由 Agent 读取完整文件、搜索代码库、
检查其他改动文件，产出带行级定位的结构化评论。

### 门禁规则

OCR 的严重级别分四档，与合并的关系如下：

| 级别 | 是否阻塞合并 | 评论位置 |
| --- | --- | --- |
| critical | 阻塞 | 行内 |
| high | 阻塞 | 行内 |
| medium | 不阻塞 | PR 摘要 |
| low | 不阻塞 | PR 摘要 |

门禁在 `ocr-review.yml` 的 `Enforce severity gate` 步骤里实现：读取 OCR 输出的原始 JSON，
统计 critical 与 high 的数量，大于 0 时让 job 失败。`OpenCodeReview` 已加入 `dev` 与 `main`
的必需检查，因此失败会直接阻止合并。

原则上建议 PR 作者修复 OCR 提出的全部问题，包括不阻塞的 medium 与 low。行内评论可以直接回复讨论，
摘要里的低级别问题集中列在 PR 摘要评论中。

### 启用方式

需要配置两个 secret 和两个 variable（`Settings → Secrets and variables → Actions`）：

- secret `OCR_LLM_URL`：OpenAI 兼容的 LLM 端点；
- secret `OCR_LLM_AUTH_TOKEN`：对应的鉴权 token；
- variable `OCR_LLM_MODEL`：模型名；
- variable `OCR_LLM_USE_ANTHROPIC`：Anthropic 协议填 `true`，OpenAI 兼容填 `false`。

未配置或无法获得 secret（包括 fork / Dependabot 的 `pull_request` 事件）时，门禁失败，
不能以跳过审查代替通过。不要为此把 secret 暴露给不受信任的代码。配置后 PR 自动审查，
有权限的成员也可以在 PR 里评论 `/open-code-review` 手动触发。

### 审查范围与结果验证

已停用智能跳过（#1093）和增量检查点。多个 PR 可以共享同一分支或 head SHA，但目标分支、
审查范围不同；历史 `success` 和某次尝试的 artifact 名称也无法证明报告完整或严重级别门禁通过。
上游 action 甚至会在本仓库门禁执行**之前**写入检查点。旧工作流若从默认分支读取
`tools/ocr_smart_skip.py`，兼容入口也始终返回 `skip=false`。

每次都从 PR 的 merge-base 全量审查到 head，包括同步上游、重跑、编辑 PR（可能更换目标分支）
和手动触发。只接受本次运行、本次尝试的唯一结果 artifact 中的唯一 `ocr-result.json`。
门禁独立计算 merge-base，核对实际范围、审查状态、文件覆盖和问题数。缺失、空白、部分报告，
缺失或未知级别都会失败；级别忽略首尾空白和大小写。完整审查且问题数确为零时才接受
空问题列表（包括 Go 编码的 `null`）。通过前还要核对线上 PR 的 head、base 分支和 SHA；
旧事件快照若已过期，需触发新的审查，不能只重跑旧任务。

## 三、备选路径（OCR 额度用尽时）

### 1. CodeRabbit（开源仓库免费，零配置）

在 GitHub Marketplace 安装 **CodeRabbit** App，授权本仓库即可。它对公开仓库免费，
装好后每个 PR 自动生成摘要与逐行建议，也能在 PR 里用 `@coderabbitai` 对话。
免费范围与额度以官方页面为准，安装需要仓库管理员权限。

### 2. Gemini Code Assist（个人免费额度，零配置）

在 Marketplace 安装 **Gemini Code Assist**（Google 提供）App 并授权仓库。
装好后 PR 里会自动出现 `gemini-code-assist` 的审查评论，也可以用 `/gemini review` 手动触发。
同样需要管理员在 GitHub 上安装，代码侧无需配置。

规则类检查（ktlint/detekt/CodeQL/依赖/密钥）完全不花模型费用，语义与设计类问题
可以交给 CodeRabbit / Gemini 的免费额度。

## 四、分支保护

`dev` 与 `main` 都已开启保护，规则一致：

- 必须通过 PR 合入，不能直接 push（管理员同样受限，`enforce_admins` 为真）；
- 必需检查：`lint`、`compile`、`标题格式`、`关联 Issue`、`依赖变更审查`、`密钥扫描`、`改动规模`、`OpenCodeReview`；
- `strict`：分支落后时先更新再合；
- 禁止 force push、禁止删除分支；对话必须全部解决。

**只有全部必需检查都跑到 `success` 才能合并**。检查还在 `in_progress` 时合并，等于绕过保护；GitHub 会拦住，人为操作（或脚本）也不应该抢跑。

## 五、日常流程

1. 从 `dev` 切分支：`git checkout -b fix/<issue>-<slug> dev`；
2. 改动完成后跑本地三套测试（app 单测 / tools / kernel）；
3. 推分支并开 PR，**PR 描述里写 `Closes #<issue>`**；
4. 等 `pr-lint`、`pr-meta` 与 `OpenCodeReview` 的评论，把新增行的告警与 OCR 指出的问题处理掉；
5. OCR 报出 critical/high 时必须修复后重新推送，medium/low 建议一并处理；
6. 合并到 `dev`，再由 `dev` 合到 `main`。
