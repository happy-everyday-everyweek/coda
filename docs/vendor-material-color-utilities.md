# 第三方代码：material-color-utilities（色板算法）

[色板目录](../app/src/main/java/com/coda/palette/) 中有 **37 个 Java 文件**：34 个取自
Google 的 [material-color-utilities](https://github.com/material-foundation/material-color-utilities)
`java/`，另有 3 个本地等价注解声明。此数不含 3 个 Kotlin 文件：`PaletteStyle.kt`、
`SeedPalette.kt` 和 `SeedPaletteGenerator.kt`。应用用它们从种子色生成 MD3 色板（#1104）。

## 出处

| 项 | 值 |
| --- | --- |
| 上游仓库 | `material-foundation/material-color-utilities` |
| 上游提交 | `e7dd2e6b54aa20d9a820aa11598a020e04ff9aa1` |
| 上游路径 | [固定提交的 java 目录](https://github.com/material-foundation/material-color-utilities/tree/e7dd2e6b54aa20d9a820aa11598a020e04ff9aa1/java) |
| 许可证 | Apache License 2.0（每个文件保留原始版权头） |

本项目选择固定源码版本，避免让 AAR 内部实现的变化隐式改变应用配色。

## 为什么不直接用 `com.google.android.material:material` 里那份

`material:1.13.0` 的 AAR 里已经打包了同源的 `com.google.android.material.color.utilities.*`
（38 个顶层类），但它有三个问题：

1. 这 38 个顶层类均标注 `@RestrictTo(LIBRARY_GROUP)`，跨库调用有 `RestrictedApi` 风险。
   类数不是实际 Lint 报告数。
2. 没有 `ColorSpec` / `ColorSpecs` / `SpecVersion` 这套规范选择接口。
3. 依赖 AAR 内部实现，等同于依赖库作者没有承诺过的接口。

## 改了什么

改动分两类：机械改动 4 类，外加 6 项有意的行为/结构偏离（第 5–10 条）。目标是保持受支持的
SPEC_2021 色值计算结果，不是保证文件与上游逐字相同。

下面是机械改动：

1. **重命名包**：`blend` / `contrast` / `dislike` / `dynamiccolor` / `hct` / `palettes` /
   `scheme` / `temperature` / `utils` → `com.coda.palette.*` 下同名子包。
   本地命名空间与 AAR 的 `com.google.android.material.color.utilities` 分开；短类名相同不等于全限定名冲突。
2. **删掉 `quantize/` 与 `score/`**：那是从图片里抠主题色用的，本需求不需要。
3. **删掉 `ColorSpec2025` / `ColorSpec2026` / `SchemeCmf`**，第一期只上 SPEC_2021。
   配套的 `ColorSpecs` /
   `DynamicScheme` / `MaterialDynamicColors` 改为：只服务 SPEC_2021，其余请求直接报错，
   详见第 10 条后的规范说明。
4. **`com.google.errorprone.annotations` 的 3 个注解**改成本仓库
   `com.coda.palette.annotations` 下的 `CanIgnoreReturnValue`、`CheckReturnValue`、`Var`。
   三者只替代这里需要的源码标注（`RetentionPolicy.SOURCE`），不提供 Error Prone 分析能力。

以下是 6 项**有意偏离上游**，不含前述裁剪的配套改动：

5. **`scheme/Scheme.java` 的 `hashCode()`** 不再用 `System.identityHashCode(this)` 起头，
   改为常量种子加参与 `equals()` 的 29 个颜色字段。上游这版违反 equals/hashCode 契约
   （字段相同的实例可能得到不同哈希），可能导致 `HashMap`/`HashSet` 按等值查找失败。该文件上游
   标着「automatically generated. Do not modify it」，所以偏离必须记在这里。
   生成器走 `DynamicScheme`，不用遗留 `Scheme`；后者仍有专门的等值和哈希测试。
6. **`scheme/Scheme.java` 的 `equals()`** 由 `instanceof Scheme` 改为 `getClass() != object.getClass()`：
   明确排除父子类跨类型相等，避免子类另定等值规则时可能出现的不对称；同类实例仍按字段比较。
7. **`scheme/` 下 9 个 `DynamicScheme` 子类的列表构造器**：`super(...)` 参数里原先把 `sourceColorHctList.get(0)`
   直接写进各 `get*Palette(...)` 调用，Java 先求值参数再进父类构造器，空列表会先抛
   `IndexOutOfBoundsException`，绕过 `DynamicScheme` 构造器里的空列表校验。现在统一调用
   `DynamicScheme.requireSourceColorHct(sourceColorHctList)`（先校验 null/空，抛
   `IllegalArgumentException("sourceColorHctList cannot be empty")`，与父类一致，再返回首个种子色）。
8. **`palettes/TonalPalette.java`**：去掉 `KeyColor.maxChroma` 里对原始 `double` 自动装箱后的
   死判断 `newChroma != null`（直接 put）；`averageArgb` 末尾的 `>>> 0` 是移位 0 的空操作，去掉。
   两处都不改变计算结果。
9. **`temperature/TemperatureCache.java`**：顺时针循环里 `index` 从 `i`（≥1）开始，其后的
   `while (index < 0)` 永远进不去（是从逆时针循环抄过来的），删掉该死循环；保留 `index >= size`
   的取模归一。
10. **`dynamiccolor/DynamicColor.java`**：删掉 `Builder.extendSpecVersion(...)` 与
    `validateExtendedColor(...)`——本期只保留 SPEC_2021 规范，这两个方法只会被已删掉的
    2025/2026 规范调用，本仓库没有任何调用方，留着是死代码（同时去掉不再使用的 `SpecVersion` import）。

配合第 3 条，`dynamiccolor/ColorSpecs.java`、`dynamiccolor/DynamicScheme.java` 与
`dynamiccolor/MaterialDynamicColors.java` 都只服务 SPEC_2021：请求非 `SPEC_2021` 的规范版本、
向 `ColorSpecs.get` 传 `isExtendedFidelity = true` 或在 `DynamicScheme` 选 `Variant.CMF`，
都会抛 `IllegalArgumentException`，
而不是静默按 2021 算出一套错误颜色；`MaterialDynamicColors` 也改走 `ColorSpecs.get()`，
让「用哪版规范」只留一个出处。早期本地裁剪版（`9eb65288`）的 `ColorSpecs.get` 曾忽略入参、
恒返回 SPEC_2021；这是本地裁剪造成的问题，已在 `07ffb7c0` 修正，不是上游既有问题。

## 上游既有问题（含已修改项）

按当前生成器的调用范围评估。表内两处已改项分别对应第 8、5 条，不重复计入偏离数。
相关上游报告：<https://github.com/material-foundation/material-color-utilities/issues/208>。

| 位置 | 上游问题 | 对本仓库的影响 | 处理 |
| --- | --- | --- | --- |
| `ColorSpec2021.getTone` 的 `aIsNearer` | `DARKER` 与 `LIGHTER` 都写 `!scheme.isDark`，两者不可区分；`RELATIVE_*` 不匹配任何分支 | **无**。所取 27 个角色中用到的 `ToneDeltaPair` 只有 `NEARER`；`LIGHTER` 只出现在未取的 `*Fixed` 系列 | 不改，代码注释里写明 |
| `TonalPalette.KeyColor.maxChroma` | `newChroma != null` 是对 `double` 自动装箱的死判断 | 无（无害） | **已改**（见第 8 条，直接 put） |
| `DynamicColor.hctCache` | 普通 `HashMap`，`getHct` 里 get→clear→put 无同步 | **无**。生成器共享 `MaterialDynamicColors`，但取用的角色访问器返回新 `DynamicColor`，不跨调用复用其缓存 | 不改，注释写明 |
| `Cam16.tempArray` | 实例级可变缓冲 | **无**。所有内部调用点都是局部 `Cam16`，从不跨线程共享 | 不改，注释写明 |
| `ColorSpec2021.onSecondaryFixed` | 缺 `isMonochrome` 分支（其他 `on*Fixed` 都有） | **无**。27 个角色不包含它，只有 `*Fixed` 系列会用 | 不改，注释写明 |
| `MaterialDynamicColors.allDynamicColors` | SPEC_2021 下 `primaryDim`、`secondaryDim`、`tertiaryDim`、`errorDim` 的供应函数返回 null | **无**。生成器只调具体 27 个角色访问器，不遍历这张表 | 不改，注释写明 |
| `Scheme.hashCode()` | 用 `identityHashCode` 起头，违反 equals/hashCode 契约 | 遗留类按等值查找可能失败，生成器不用它 | **已改**：常量种子 + 29 个比较字段 |

## 正确性与覆盖边界

[SeedPaletteGolden.kt](../app/src/test/java/com/coda/palette/SeedPaletteGolden.kt) 记录的参考值来自
`material:1.13.0` AAR 的官方字节码，不是从本地副本回读。矩阵只覆盖种子 `#3A7BD5`、
标准对比度 0、9 种风格、明暗 2 档、27 个角色，共 **486 个色值**。
[SeedPaletteGeneratorTest.kt](../app/src/test/java/com/coda/palette/SeedPaletteGeneratorTest.kt)
逐值比较，并独立断言 `#6750A4` 在 TonalSpot 浅色下的主色为 `#65558F`。

预期上述偏离不改变这组 golden：生成器不走第 5–6 条的遗留 `Scheme`，有效种子不触发第 7 条
的异常路径，第 8–9 条去掉死判断和空操作，第 10 条删除的是本地未调用的扩展方法。
这是源码层面的理由，不是本次运行测试的结果，也不能外推到任意种子、对比度或规范。

## 升级方式

1. 记录新上游提交，重做第 1–4 条，复核包名、文件清单、注解、版权头和规范边界，特别是
   `ColorSpecs` 拒绝不支持的参数、`DynamicScheme` 拒绝 `Variant.CMF` 的行为。
2. 逐项核对第 5–10 条及上表，检查两处已修改项是否已由上游修正；等价修复不重复移植。
   若增加角色或共享缓存，也需重新评估表中未改项。
3. 运行 `./gradlew :app:testDebugUnitTest --tests 'com.coda.palette.*'`。除色值外，检查规范选择、
   `Scheme` 哈希和等值，以及 [SchemeBehaviorTest.kt](../app/src/test/java/com/coda/palette/SchemeBehaviorTest.kt)
   的父子类比较与 9 个空列表构造器断言。若色值变化，先核对角色映射、规范和独立参考来源，
   不要用待测副本的输出直接覆盖 golden。
