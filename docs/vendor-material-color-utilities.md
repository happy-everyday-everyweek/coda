# 第三方代码：material-color-utilities（色板算法）

`app/src/main/java/com/coda/palette/` 下的 34 个上游 `.java` 文件，加上 3 个本地等价注解文件（共 37 个），
不是本项目原创代码，而是 Google 的 [material-color-utilities](https://github.com/material-foundation/material-color-utilities)
`java/` 目录的裁剪副本及其注解替代，用来在 View 体系里由任意种子色生成完整 MD3 色板（见 issue #1104）。

## 出处

| 项 | 值 |
| --- | --- |
| 上游仓库 | `material-foundation/material-color-utilities` |
| 上游提交 | `e7dd2e6b54aa20d9a820aa11598a020e04ff9aa1` |
| 上游路径 | `java/` |
| 许可证 | Apache License 2.0（每个文件保留原始版权头） |

上游**不发布 Maven 制品**（Maven Central 与 Google Maven 均无该 artifact），只发源码，
因此只能 vendor。

## 为什么不直接用 `com.google.android.material:material` 里那份

`material:1.13.0` 的 AAR 里已经打包了同源的 `com.google.android.material.color.utilities.*`
（38 个顶层类），但它有三个问题：

1. **全部标注 `@RestrictTo(LIBRARY_GROUP)`**。Android Lint 的 `RestrictedApi` 是 ERROR 级
   检查，本项目没有 lint baseline，直接用会新增 38 处告警。
2. **API 停在 2021 年那套**：没有 `ColorSpec` / `ColorSpecs` / `SpecVersion`，规范档位被
   锁死；后续升级 material 会静默改变色板输出。
3. 依赖 AAR 内部实现，等同于依赖库作者没有承诺过的接口。

## 改了什么

改动分两类：机械改动 4 类，外加 6 项有意的行为/结构偏离（第 5–10 条）。**算法本身一行未改**——

下面是机械改动：

1. **重命名包**：`blend` / `contrast` / `dislike` / `dynamiccolor` / `hct` / `palettes` /
   `scheme` / `temperature` / `utils` → `com.coda.palette.*` 下同名子包。
   必须改：留在原包名会和 AAR 里的同名类撞车（构建期 duplicate class）。
2. **删掉 `quantize/` 与 `score/`**：那是从图片里抠主题色用的，本需求不需要。
3. **删掉 `ColorSpec2025` / `ColorSpec2026` / `SchemeCmf`**，第一期只上 SPEC_2021
   （2025/2026 规范仍在变动），这一步省掉约 125 KB。配套的 `ColorSpecs` /
   `DynamicScheme` / `MaterialDynamicColors` 改为：只服务 SPEC_2021，其余请求直接报错，
   详见下面「有意偏离上游」的说明。
4. **`com.google.errorprone.annotations` 的 3 个注解**改成本仓库
   `com.coda.palette.annotations` 下的等价声明（errorprone 只是静态分析提示，不在 app
   编译类路径上）。

另有一组**有意偏离上游**（都在评审中确认过的缺陷，逐条改写并保留注释）：

5. **`scheme/Scheme.java` 的 `hashCode()`** 不再用 `System.identityHashCode(this)` 起头，
   改为常量种子加参与 `equals()` 的 29 个颜色字段。上游这版违反 equals/hashCode 契约
   （字段相同的两个实例哈希不同），放进 `HashMap`/`HashSet` 里按等值查不到。该文件上游
   标着「automatically generated. Do not modify it」，所以偏离必须记在这里。
   改动不涉及算法与色值，golden 断言不受影响。`Scheme` 目前在本仓库无人引用，生成器走的
   是按身份比较的 `DynamicScheme` 体系。
6. **`scheme/Scheme.java` 的 `equals()`** 由 `instanceof Scheme` 改为 `getClass() != object.getClass()`：
   上游写法下 `base.equals(sub) == true` 而 `sub.equals(base) == false`，违反对称性；改为同类比较后
   与字段型 `hashCode()` 一致，也不会让子类实例与父类实例互相「等值」。
7. **9 个 `scheme/Scheme*` 子类的列表构造器**：`super(...)` 参数里原先把 `sourceColorHctList.get(0)`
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
或使用只存在于 2025/2026 的 `Variant.CMF`，都在入口直接抛 `IllegalArgumentException`，
而不是静默按 2021 算出一套错误颜色；`MaterialDynamicColors` 也改走 `ColorSpecs.get()`，
让「用哪版规范」只留一个出处。

## 上游既有问题（不修，但已评估影响）

这些是上游 `e7dd2e6` 就存在的缺陷，不是本次移植引入的。是否修，看它对本仓库有没有影响：
**不影响就不改**（保持与上游逐字一致这件事本身是本期验收的锚点）。已向上游提交报告：
<https://github.com/material-foundation/material-color-utilities/issues/208>。

| 位置 | 上游问题 | 对本仓库的影响 | 处理 |
| --- | --- | --- | --- |
| `ColorSpec2021.getTone` 的 `aIsNearer` | `DARKER` 与 `LIGHTER` 都写 `!scheme.isDark`，两者不可区分；`RELATIVE_*` 不匹配任何分支 | **无**。27 个角色用到的 `ToneDeltaPair` 只有 `NEARER` 与（仅 `*Fixed` 系列的）`LIGHTER`，没有 `DARKER`/`RELATIVE_*`；`NEARER` 走第一支、恒为 true | 不改，代码注释里写明 |
| `TonalPalette.KeyColor.maxChroma` | `newChroma != null` 是对 `double` 自动装箱的死判断 | 无（无害） | **已改**（见第 8 条，直接 put） |
| `DynamicColor.hctCache` | 普通 `HashMap`，`getHct` 里 get→clear→put 无同步 | **无**。`MaterialDynamicColors` 每个访问器都 new 新实例，生成器每次 `generate()` 的实例互不共享，缓存不跨线程复用 | 不改，注释写明 |
| `Cam16.tempArray` | 实例级可变缓冲 | **无**。所有内部调用点都是局部 `Cam16`，从不跨线程共享 | 不改，注释写明 |
| `ColorSpec2021.onSecondaryFixed` | 缺 `isMonochrome` 分支（其他 `on*Fixed` 都有） | **无**。27 个角色不包含它，只有 `*Fixed` 系列会用 | 不改，注释写明 |
| `MaterialDynamicColors.allDynamicColors` | SPEC_2021 下 4 个 `*Dim` 为 null | **无**。生成器只调具体 27 个角色访问器，不遍历这张表 | 不改，注释写明 |
| `ColorSpecs.get(SpecVersion, boolean)` | 静默忽略入参、恒返回 SPEC_2021 | 有（会让请求 2025 的调用方拿到错颜色） | **已改**：非 `SPEC_2021` 或 `isExtendedFidelity` 直接抛 `IllegalArgumentException`；`DynamicScheme` 固定 SPEC_2021 并拒绝 `Variant.CMF` |
| `Scheme.hashCode()` | 用 `identityHashCode` 起头，违反 equals/hashCode 契约 | 有（放进 HashMap 查不到） | **已改**：常量种子 + 29 个比较字段 |

结论：`ColorSpecs`、`Scheme.hashCode`/`equals` 与 `Scheme*` 空列表校验影响本仓库或属明确缺陷，
已改（第 5–7 条）；`TonalPalette`、`TemperatureCache`、`DynamicColor.extendSpecVersion` 三处是
不改色值的死代码/空操作，也一并清理（第 8–10 条）。其余几处不影响，不改，理由写在各处代码注释里。

## 正确性

`app/src/test/java/com/coda/palette/SeedPaletteGolden.kt` 里的 486 个参考色值**不是**从
这份 vendor 副本回读的，而是用 `material:1.13.0` AAR 里 Google 官方发布的字节码实际跑出来
的。`SeedPaletteGeneratorTest` 逐值断言两边一致，因此验的是「这份裁剪副本没有偏离官方
实现」，而不是自证。

此外还有一条独立外部锚点：MD3 基线种子 `#6750A4` 在 TonalSpot 浅色下的主色必须是公开
可查的 `#65558F`，该断言不依赖上面那张 golden 表。

## 升级方式

上游更新时，重新拉 `java/`，重复上面 4 步机械改动，并逐项确认第 5–10 条有意偏离以及
「上游既有问题」表里两处已修改是否已被上游采纳（采纳了就退回上游写法）；这些修正均不应改变
golden 色值。然后跑
`./gradlew :app:testDebugUnitTest --tests 'com.coda.palette.*'`。golden 表来自 AAR 而非
vendor 副本，所以升级若带来色值变化，测试会直接失败并指出是哪个角色变了。
