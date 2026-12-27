# 主色板能力（任意种子色 → 完整 MD3 色板）

对应 issue #1104。四步：生成器 → 接主题 → 三段弧预览 → 风格选择。

## 一、生成器（`com.coda.palette`）

- `app/src/main/java/com/coda/palette/` 是上游 `material-color-utilities` 的裁剪副本，
  出处与改动见 [vendor-material-color-utilities.md](vendor-material-color-utilities.md)。
- `PaletteStyle`：9 种配色风格，`id` 是持久化标识（发布后不能改）。
- `SeedPalette`：27 个角色色值（`md3_*` 的 23 个 + tertiary 系列 4 个）。
- `SeedPaletteGenerator.generate(seedArgb, style, isDark, contrastLevel)`：纯函数，
  零 Android 依赖，JVM 单测直接跑。

正确性由 486 个 golden 色值（9 风格 × 明暗 2 × 27 角色）逐值断言，基准来自
`material:1.13.0` AAR 的官方字节码实跑，不是从 vendor 副本回读。

## 二、接主题：路线 A（代码侧收口）

**为什么不能直接改主题属性**：`?attr/colorPrimary` 的解析走 AssetManager（native），
运行期改不了；`ResourcesLoader` 是 API 30 才有的 API。所以 minSdk 26 想拿到「任意种子色」
只能把**有色角色**从主题属性搬到代码层。

**做法**：

| 层 | 内容 |
| --- | --- |
| `PaletteState` | 当前生效的色板（volatile）、按「种子 × 风格 × 明暗」缓存、后台计算（`Bg`） |
| `PaletteColors` | 与 `MaterialColors.getColor` 同签名的取色入口：有色角色命中色板就返回生成值，否则回落主题属性 |
| `BaseActivity` | 自定义种子色生效时激活色板；没算好时先用回落色板渲染，算完 `recreate()` |
| `CodaApp` | 冷启动在后台线程预热明暗两套色板（主线程只做一次 volatile 读） |

**有色角色 = 12 个**：`colorPrimary` / `colorOnPrimary` / `colorPrimaryContainer` /
`colorOnPrimaryContainer` / `colorSecondary` / `colorOnSecondary` /
`colorSecondaryContainer` / `colorOnSecondaryContainer` / `colorTertiary` /
`colorOnTertiary` / `colorTertiaryContainer` / `colorOnTertiaryContainer`。

**中性角色保持静态**（`surface` / `onSurface` / `outline` 等），这是路线 A 的明确取舍：
75 处 XML 里的 `?attr/color*` 仍是基础主题的中性色。与真实色板的最大单通道偏差约 24/255
（约 9%，见 issue 里的实测表）。Resources 注入（路线 B）留到第二期。

**XML 里 5 处有色角色引用**单独改到代码里设置（`MainActivity.applyPaletteAccents` 等）：
`btn_send_bg` 的圆形底、发送箭头 tint、`model_check` tint、强度卡片的两处 textColor。

**预设与系统取色不受影响**：

- 8 套预设（`ACCENT_THEMES`）继续走固定主题，颜色一像素不变（见 issue 第 7 节）；
- `autoColor` 且系统支持时仍走 `DynamicColors`，此时不激活种子色色板；
- 非自定义种子时 `PaletteState.clearActive()`，所有取色回落主题属性。

## 三、三段弧预览（`PaletteSwatchView`）

外圈是 `primary` 30% 透明的圆角底，里面三段弧：`primaryContainer` 180°、
`secondaryContainer` 90°、`tertiaryContainer` 90°（从正上方顺时针）。
几何与配色在 `PaletteSwatchGeometry`（纯函数，可单测）；色板在后台线程算并缓存。

用在两处：配色风格选择页（每种风格一个色块，切风格能直接看出差别）、
主色卡片里当前种子色的预览。

## 四、配色风格选择

设置 → 外观 → 配色风格（`SettingsStore.paletteStyle`，持久化 `palette_style` 键，
认不出的值回落默认）。9 种风格：标准 / 鲜艳 / 表现力 / 中性 / 单色 / 忠实 / 内容 / 彩虹 / 撞色。
风格只作用于**种子色**（自定义主色）；预设保持原样。
