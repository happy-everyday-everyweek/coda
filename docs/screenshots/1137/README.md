# #1137 思考中加载动画由 Lattice 改为 corner-dots：改前改后对比

把推理块 header（「思考中 3.2s ⌄」）与「正在生成」行的加载指示器，从 #1136/#1138 迁移后的
`LatticeLoader`（3×3 点阵脉冲）换成按
[sentacraft/corner-dots](https://github.com/sentacraft/corner-dots)（MIT，Copyright 2026
SentaCraft）独立重写的 **六态 corner-dots** Compose Canvas 动画（不引入新 View、不拷贝
任何素材）。这里给出 5 个活动状态在同一场景下的改前改后对比图：

- 左侧：**改前**，`agent/compose-ui-migration-158cc4cb24d3` (#1138) @ `9662ced9a28f2113fda49726cc6dc40b6478cf59`
  （#1137 分支的基线），`MainReasoningBlock` 里是 `LatticeLoader`（22dp 槽位）。
- 右侧：**改后**，`agent/corner-dots-animation-8bb1190835de` 的实现提交
  `c4fcc42e5383132f155136d4548d3296fc88b6a0`，`MainReasoningBlock` 里是 `CornerDots`（24dp，中性色
  `onSurfaceVariant`）；之后的提交仅做 ktlint 格式修正与截图文档（界面/行为未变，截图不重拍）。

每个 `*.before-after.png` 是 2168×760 的并排图（1080 + 8px 分隔条 + 1080），截取 1080×2400
视口顶部的 760px（顶栏、用户气泡、「思考中 3.2s」推理块 header、工具行/正文开头）。
`*.header-zoom.before-after.png` 是对推理块 header 行（y 440..570，130px 高）的等比例放大对比。
两侧同一视口（1080px 宽 / density 2.75 / zh-rCN / 浅色主题）、同一注入状态（同一条用户消息、
同一段推理文本、`running=true`、计时 3.2s），每个状态都在推进 6000ms 虚拟时钟后截取，
所以 corner-dots 已走完 hub 过渡进入循环态。

| 文件 | 场景 | corner-dots 状态 |
| --- | --- | --- |
| `01-think.before-after.png` | 思考中，无运行中工具 | THINK（默认） |
| `02-read.before-after.png` | 工具 `Read` running | READ |
| `03-write.before-after.png` | 工具 `Write` running | WRITE |
| `04-search.before-after.png` | 工具 `Grep` running | SEARCH |
| `05-code.before-after.png` | 工具 `Bash` running | CODE |

## 改前图为什么只有空槽位

改前（#1138 head）的 `LatticeLoader` 用 `Modifier.defaultSize(22.dp)`（`widthIn(min)` +
`heightIn(min)`，没有固定尺寸）套 `Canvas`。在 Compose 1.10 下 `Canvas` 的 `Spacer` 在非固定
约束里量得 0×0（探针：`Size(0.0, 0.0)`），header 里仍占着 22dp 的宽度但**画不出任何像素**——
这是基线分支上已经存在的问题（#1138 的守卫测试用非白色背景做「有像素」断言，没能发现）。
所以改前截图里「思考中」前面是空的槽位，改后则能看到六态点阵；改后用显式
`Modifier.size(...)` 的 Canvas 绘制，截图里有实际像素（同一区域统计：before 0 个非背景像素，
after 244–552 个，按状态分别是 THINK/READ/WRITE/SEARCH/CODE 的 3–4 点帧）。

## 怎么截的

容器里没有模拟器、没有系统镜像、没有 `/dev/kvm`、`adb devices` 为空，所以使用
Robolectric 4.18.1 的 `GraphicsMode.NATIVE`，分别跑真的 `MainActivity`（`createAndroidComposeRule`，
`mainClock.autoAdvance = false` 手动逐帧推进），通过反射写 `ZController.running` /
`MainUiState.chatVisible` 等注入会话状态，再把 decorView `measure/layout` 到 1080×2400 并
`draw(Canvas)` 进白色 Bitmap。两侧各用同一份临时 `Shot1137Test`（不入库），
由于 `backdrop` 库类文件是 Java 21 字节码，截图运行临时把测试 JVM 指到 `/opt/jdk21`
（CI 与常规单测仍是 JDK 17，相关改动未提交）。截图生成代码放在临时验证脚本里，未入库
（与 #1106 / #1115 / #1136 同一做法）；入库的只有 PNG 与本说明。

## 不忠实 / 缺口

1. **静态截图看不到动画过程**：hub 过渡（`seam → out 0.18s → hub → in 0.22s → loop`）与
   `cut` 模式由 `CornerDotsMachineTest` / `CornerDotsModelTest` 的逐帧采样断言覆盖，另有
   `CornerDotsCanvasTest` 验证帧推进后位图变化；没有真机录屏/动图。
2. **没有系统状态栏与导航栏**：画面只有 App 自己绘制的视图树。
3. **字体**：用 Robolectric android-all 里的 Noto Sans CJK，不是 OEM 字体；计时文案宽度
   可能与真机差 1–2 个像素。
4. **没有系统「移除动画」的视觉对比**：减少动画时停在静止帧（THINK/READ/… 各自的静止
   姿态，切换状态直接生效）由 `CornerDotsCanvasTest.systemReducedMotionKeepsStaticFrameAndAppliesStateImmediately`
   与 `CornerDotsMachineTest` 的 reducedMotion 项覆盖，未单独出图。
5. **离窗/暂停**：由 `CornerDotsCanvasTest.lifecycleStopPausesAndStartResumes`、
   `windowInvisiblePausesFrameLoopAndResumesWithoutStackingClock`（模拟窗口不可见 → 冻结、
   恢复可见 → 继续、且不叠加暂停时间）与 `animating=False` 用例覆盖（帧循环在 `!resumed` /
   window 不可见 / `!animating` 时退出），离屏截图不体现。
6. **「正在生成」行**的 CornerDots 与推理块共用同一组件，截图场景只覆盖推理块 header。
7. 工具映射只验证了 Read/Write/Grep/Bash 四个名字到 READ/WRITE/SEARCH/CODE 的截图，其余
   别名（edit/run/read_file/...）与未知工具→CODE、空/非运行→THINK 由
   `CornerDotsModelTest` / `CornerDotsActivityTest` 覆盖。

## 本地验证记录

- 编译：`./gradlew :app:compileDebugKotlin -x installDebugPythonRequirements --offline`
  通过（JDK 17，CI 同款）。
- 全量单测：`./gradlew :app:testDebugUnitTest -x installDebugPythonRequirements --offline`
  通过：126 个测试类 / 1265 个测试 / 0 失败 / 0 错误 / 11 跳过（11 个跳过与 #1136 记录的
  既有跳过一致：backdrop 渲染在 JDK 17 下 `Assume` 跳过 + 网络门控测试）。
- 新增/改动的测试：
  - `CornerDotsModelTest`（20 项）：`evaluateState` / `evaluateHubTransition` / `STATE_CONFIGS`
    / `HUB` 采样与参考实现 `tests/corner-dots.test.mjs` 的公式一致；
  - `CornerDotsMachineTest`（24 项）：`seam → out(0.18s) → hub → in(0.22s) → loop` 状态机、
    hub/cut 模式、排队状态、速度、reducedMotion 立即切态；
  - `CornerDotsCanvasTest`（10 项）：六态非空像素且互不相同、24–48dp 缩放并居中、`animating=false`
    静态且不跑时钟、系统减少动画静止帧 + 立即切态 + 关闭后恢复循环、`respectReducedMotion=false`
    、`readAnimatorDurationScale`/`isReducedMotionFromScale`、帧推进后位图变化、生命周期 STOP
    暂停 START 恢复、窗口不可见暂停 / 恢复继续且不叠加时钟、源码守卫（Canvas-only、手动帧循环、
    无新 View、许可注释）；
  - `CornerDotsActivityTest`（14 项）：`cornerDotsStateForTool` 六态映射与 `cornerDotsStateForTurn`
    （只在最后一条用户消息之后看运行中工具，非运行→THINK，工具名映射）；
  - `CodaWidgetsTest` / `ComposeUiContractTest` 更新为要求 corner-dots 并断言
    `CodaWidgets.kt` 不再有 `LatticeLoader`；删除 `LatticeLoaderViewLifecycleGuardTest`。
- lint：本次改动文件 `ktlint` 0 条、`detekt` 0 条（`ktlint --format` 清掉 33 条格式告警，
  `CornerDots` 按仓库约定加 `@Suppress("FunctionName")`；`CornerDotsMachineTest` 改用
  `assertThrows` 清掉 `SwallowedException`）；仓库既有基线告警未动。
