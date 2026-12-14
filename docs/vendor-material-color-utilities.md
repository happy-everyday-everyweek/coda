# 第三方代码：material-color-utilities（色板算法）

`app/src/main/java/com/coda/palette/` 下的 34 个 `.java` 文件不是本项目的代码，而是
Google 的 [material-color-utilities](https://github.com/material-foundation/material-color-utilities)
`java/` 目录的裁剪副本，用来在 View 体系里由任意种子色生成完整 MD3 色板（见 issue #1104）。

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

改动分两类：机械改动 4 处，外加 1 处有意的行为修正（见第 5 条）。**算法本身一行未改**——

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

另有一处**有意偏离上游**：

5. **`scheme/Scheme.java` 的 `hashCode()`** 不再用 `System.identityHashCode(this)` 起头，
   改为常量种子加参与 `equals()` 的 29 个颜色字段。上游这版违反 equals/hashCode 契约
   （字段相同的两个实例哈希不同），放进 `HashMap`/`HashSet` 里按等值查不到。该文件上游
   标着「automatically generated. Do not modify it」，所以偏离必须记在这里。
   改动不涉及算法与色值，golden 断言不受影响。`Scheme` 目前在本仓库无人引用，生成器走的
   是按身份比较的 `DynamicScheme` 体系。

配合第 3 条，`dynamiccolor/ColorSpecs.java`、`dynamiccolor/DynamicScheme.java` 与
`dynamiccolor/MaterialDynamicColors.java` 都只服务 SPEC_2021：请求非 `SPEC_2021` 的规范版本、
或使用只存在于 2025/2026 的 `Variant.CMF`，都在入口直接抛 `IllegalArgumentException`，
而不是静默按 2021 算出一套错误颜色；`MaterialDynamicColors` 也改走 `ColorSpecs.get()`，
让「用哪版规范」只留一个出处。

## 正确性

`app/src/test/java/com/coda/palette/SeedPaletteGolden.kt` 里的 486 个参考色值**不是**从
这份 vendor 副本回读的，而是用 `material:1.13.0` AAR 里 Google 官方发布的字节码实际跑出来
的。`SeedPaletteGeneratorTest` 逐值断言两边一致，因此验的是「这份裁剪副本没有偏离官方
实现」，而不是自证。

此外还有一条独立外部锚点：MD3 基线种子 `#6750A4` 在 TonalSpot 浅色下的主色必须是公开
可查的 `#65558F`，该断言不依赖上面那张 golden 表。

## 升级方式

上游更新时，重新拉 `java/`，重复上面 4 步机械改动，并确认第 5 条修正是否已被上游采纳
（采纳了就退回上游写法），然后跑
`./gradlew :app:testDebugUnitTest --tests 'com.coda.palette.*'`。golden 表来自 AAR 而非
vendor 副本，所以升级若带来色值变化，测试会直接失败并指出是哪个角色变了。
