# 主色板 Before / After 视觉证据（#1104）

本目录是 #1104 第 2/3/4 步（接主题、三段弧预览、风格选择）的视觉证据。

## 图

| 文件 | 内容 | 改动前 | 改动后 |
| --- | --- | --- | --- |
| `01-swatch.before-after.png` | 色块预览：纯色圆点 → 三段弧（种子 `#3A7BD5`、标准风格） | 左：纯色圆点（旧 `accentSwatch` 画法） | 右：三段弧 |
| `02-nine-styles.png` | 九种配色风格，同一颗种子的三段弧预览 | 无此功能 | 9 个风格色块 |
| `03-no-snap.png` | 自定义主色 `#3A7BD5` 真正生效、不再吸附 | 左：吸附到预设蓝 `#1D5FD0` | 右：真实种子色主色 `#405F90` |

## 基线与被改版本

- 改动前（「左 / before」侧）：`dev` 分支上的行为——
  - 色块 = `SettingsDetailActivity.accentSwatch()`，即实心圆（`GradientDrawable.OVAL` + `setColor`）；
  - 自定义色经 `SettingsStore.nearestAccentIndex()` 吸附到 8 个预设成品色之一。
- 改动后（「右 / after」侧）：本 PR 分支，色块换成 `PaletteSwatchView`（三段弧），
  主色由 `SeedPaletteGenerator` 从种子色生成、不再吸附。

「改动前」这一侧用的是**改动前那份真实代码路径**（`accentSwatch` 的实心圆、
`nearestAccentIndex` 的吸附逻辑在本仓库里都还在、未被改动），不是手画的示意图。

## 怎么截的

容器里没有模拟器、没有系统镜像、没有 `/dev/kvm`、`adb devices` 为空，跑不起真机/模拟器。
沿用本仓库 #1106 截图同一条路子：用 **Robolectric 4.18.1 的 `GraphicsMode.NATIVE`**
（aarch64 原生 Skia）离屏渲染**真实的 app 视图**——

- 三段弧色块就是 `PaletteSwatchView`（`onDraw` 里真的 `Canvas.drawArc`/`drawRoundRect`）；
- 纯色圆点用与旧 `accentSwatch` 完全相同的 `GradientDrawable(OVAL)+setColor`；
- 色值由真实的 `SeedPaletteGenerator` / `PaletteState` 现算，不是手填。

然后把真实视图树 `View.draw(Canvas)` 进 Bitmap，导出 PNG。视口固定、浅色主题。
（渲染用的临时 harness 与临时 Robolectric 依赖在生成后即删除，仓库里只留图片。）

已核验：`01` 里「改动后」那块的三段弧角度正是 `primaryContainer` 180°、
`secondaryContainer` 90°、`tertiaryContainer` 90°（从正上方起顺时针），色值与
`SeedPaletteGenerator` 现算结果一致；`03` 两侧的 `#1D5FD0` 与 `#405F90` 分别对应
吸附预设与真实种子色。

## 不忠实的部分（看字号/换行时要记住）

1. 不是整屏 App 截图：没有系统状态栏、导航栏、ActionBar，只画了相关组件本身。
2. 字体是 android-all 里的默认字体，不是 OEM 系统字体。
3. `02` 的九宫格是为展示风格差异拼的网格，不是设置页里那一竖列的原始布局；
   设置页里每个风格行还带名称、一句说明和选中勾（见 `pickPaletteStyle()` 源码）。
4. 颜色本身是真实渲染的，但这几张图的**用途是「色板/色块视觉」对比**，
   不代表真机上各控件间距与截屏一致。
