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

未配置时 `guard` job 会直接跳过审查，不会让 PR 变红。配置后每个 PR 自动审查，
也可以在 PR 里评论 `/open-code-review` 手动触发。

### 智能跳过（工单 #1093）

每次同步上游都要重跑十几分钟的全量扫描是纯浪费：同步本身不改代码。工作流因此加入了
**规则 3：纯同步直通**（`ocr-review.yml` 的 `Smart skip decision` 步骤 + `tools/ocr_smart_skip.py`）。

满足以下全部条件时，本次跳过 OCR，直接按「继承上一次审查结论」通过，并在日志里打
`::notice::` 说明原因：

1. 该分支上存在上一次**确实通过**的审查：提交上有 `OpenCodeReview` 的 success 结论，
   而且那次运行留下了 `ocr-review-result-*` artifact。只有 success 结论、没有 artifact
   的运行（未配置 secret 时 guard 的跳过）不算审查证据；
2. 那个提交仍在当前 head 的历史上（rebase / 强推过就不能继承）；
3. 它之后的每个提交要么已经在上游 `dev` / `main` 里，要么是**只合并上游**的双父合并
   提交；分支自己新写的提交、合并其它特性分支、八爪鱼合并都不算；
4. 每个同步合并在临时 worktree 里用同样两个父提交重放一次，结果 tree 必须与原始合并
   提交**完全一致**。合并时手工解冲突、顺手改内容都会让 tree 不同，此时不跳过。

判定算法在 `tools/ocr_smart_skip.py` 的模块注释里，用例在 `tools/test_ocr_smart_skip.py`
（用真实的临时 git 仓库构造历史，不 mock git），由 `build.yml` 的
`python3 -m unittest discover -s tools` 一并执行。

**fail-closed**：判定默认 `skip=false`。拿不到历史、base 上还没有这个脚本、GitHub API
失败、合并冲突、重放 tree 不一致、脚本异常——任何一项都只打 `::notice::` 并照原逻辑跑
完整审查，绝不「未审放行」。判定脚本从 **base 分支**取出后执行，不执行 PR head 里的代码。

fork PR 永远走完整审查：它的 head 提交不在本仓库的分支里，拿不到可继承的历史。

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

注意 `OpenCodeReview` 在未配置 secret 时是跳过而非失败，因此它不会阻塞存量 PR；
配置完成后新 PR 才会真正执行门禁。

## 五、日常流程

1. 从 `dev` 切分支：`git checkout -b fix/<issue>-<slug> dev`；
2. 改动完成后跑本地三套测试（app 单测 / tools / kernel）；
3. 推分支并开 PR，**PR 描述里写 `Closes #<issue>`**；
4. 等 `pr-lint`、`pr-meta` 与 `OpenCodeReview` 的评论，把新增行的告警与 OCR 指出的问题处理掉；
5. OCR 报出 critical/high 时必须修复后重新推送，medium/low 建议一并处理；
6. 合并到 `dev`，再由 `dev` 合到 `main`。
