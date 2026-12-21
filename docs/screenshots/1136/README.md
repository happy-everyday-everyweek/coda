# #1136 UI 从 XML View 迁移到 Jetpack Compose：设置二级页改前改后对比

本次迁移覆盖 6 个 Activity、CodaSheet 半屏卡片、设置动态行与 13 个自定义 View，
删除全部 18 个 layout XML。界面从 View 树整体换成 Jetpack Compose，**用户可见的
页面结构、文案与交互保持一致**。这里给出 9 个设置二级页的并排对比图：

- 左边：**改前**，`dev` @ `07491e755`（迁移起点，commit `07491e7559d4546fab22492db9d79b6cb61bfa06`），
  `SettingsDetailActivity → SettingsData.xxx() → SettingsViewBuilder.render`（View 树）。
- 右边：**改后**，迁移分支 `agent/compose-ui-migration-158cc4cb24d3` @ `e44f7c3c3`
  （PR 头，UI 最终状态；之后如只有测试/文档提交，UI 不变），
  `SettingsDetailActivity → SettingsData.xxx() → Compose SettingsList`。

每个 `*.before-after.png` 是 2168×2400 的并排图（1080 + 8px 分隔条 + 1080），
两侧同一视口（1080px 宽 / density 2.75 / zh-rCN / 浅色主题 / 全新安装状态）。
左侧整页截图裁到 2400 高，与右侧 Compose 页的 1080×2400 视口对齐——因此
**右侧只展示滚动视口内的前 2400px**，长页面（系统提示词）在改后图中下方内容需滚动查看。

`*.rows.before.txt` / `*.rows.after.txt` 是渲染时从真实界面树导出的文本行清单：
改前是 View 树（`hdr:` 分组、`row:` 条目、`cat:` 分类、`view:` 辅助节点），
改后是 Compose 语义树（`text:` 节点，标题与副标题合并为一个节点）。
对比两份清单可以核对可见文案没有丢失。

## 怎么截的

容器里没有模拟器、没有系统镜像、没有 `/dev/kvm`、`adb devices` 为空，所以使用
Robolectric 4.18.1 的 `GraphicsMode.NATIVE`（aarch64 原生 Skia），分别跑真的
`SettingsDetailActivity`，再把真实根视图 `draw(Canvas)` 进 Bitmap：

- 改前：`SettingsViewBuilder.render` 走原生 View 测量/绘制/布局；
- 改后：Compose 走 `setCodaContent` → `CodaTheme` → `SettingsList`，视口内
  `verticalScroll` 滚动，画到 1080×2400 位图。语义树通过 `AndroidComposeView`
  的 `getSemanticsOwner()` 反射读取（`AndroidComposeView` 在 compose-ui 是
  internal，无法直接 import）。

截图生成代码放在临时验证脚本里，未入库（与 #1106 / #1115 同一做法）；入库的只有
PNG、行清单与本说明。

## 不忠实 / 缺口

1. **没有系统状态栏与导航栏**：画面只有 App 自己绘制的视图树。
2. **字体**：两侧都用 Robolectric android-all 里的 Noto Sans CJK，不是 OEM 字体，
   字形宽度可能与真机差 1–2 个字。
3. **状态是全新安装**：宠物默认关闭、Web UI 未下载、日志只有测试写入的几行内容，
   真机有用户数据时动态数字会不同（05-logs 的行内容在两侧因此略有差异）。
4. **模糊/玻璃未体现在截图中**：设置二级页顶栏在真机上可开启跨窗口模糊（backdrop），
   离屏渲染下 `backdrop` 走无模糊兜底，与关闭模糊时的真机画面一致。
5. **关闭 `CodaSheet` 的页面**（如系统提示词的卡片、目录选择器）需要真实交互才能
   弹出，不在静态对比图内；它们由 `ComposeSheetTest` / `OAuthBotComposeTest` 等覆盖。
6. **主界面 / 工作区 / OAuth 面板 / 宠物页**等其它迁移页面没有离屏截图对比
   （它们依赖更复杂的状态注入），由纯逻辑测试与源码守卫覆盖。

## 本地验证记录

- `assembleDebug` 在迁移前基线工程上已验证成功后，迁移分支持续用
  `:app:compileDebugKotlin` 与 `:app:testDebugUnitTest` 验证（JDK 17，CI 同款）。
- 迁移后全量单测：137 个测试类 / 1203 个测试 / 0 失败 / 0 错误 / 11 跳过
  （11 个跳过均为既有或 JDK 17 限制：`ComposeSheetTest` 的 backdrop 渲染测试在
  JDK 17 下无法加载 Java 21 字节码的 `backdrop` 类，测试内 `Assume` 跳过；
  以及网络门控的 OAuth release artifact 测试）。
- 本地用 JDK 21（`/opt/jdk21`）额外跑过 9 页离屏截图，验证 backdrop/Compose
  在 JDK 21 下真实可渲染；CI 仍是 JDK 17。
- ktlint 1.8.0 / detekt 1.23.8：本次分支改动文件 ktlint 0 issue；detekt 剩余
  11 条均为仓库既有（`core/` 与 `EditorSavePolicy.kt` 等），迁移未新增。
