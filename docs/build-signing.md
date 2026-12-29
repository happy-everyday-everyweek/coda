# 出包签名

## 渠道与包名

| 构建 | `applicationId` 默认值 | CI 显式传入的 Gradle 参数 |
| --- | --- | --- |
| `assembleDebug`（本地、手动 APK、`dev-latest`） | `com.coda.dev` | `-PcodaDevApplicationId=com.coda.dev` |
| `assembleRelease`（正式 Tag） | `com.coda.mobile` | `-PcodaReleaseApplicationId=com.coda.mobile` |

两个参数各自只作用于对应变体。Kotlin 包和 `namespace` 保持 `com.coda.mobileui`，不用于判断安装包名。新旧包和两个渠道均不能相互覆盖安装，应用私有数据不自动迁移。应用内更新仅接受与当前安装包的包名、签名一致且版本号符合更新清单的 APK。

## 正式版发布条件

1. 先把目标提交合入 `main`，再推送指向该提交的稳定版 Tag（轻量或附注均可）。只接受 `v主版本.次版本.修订号`，例如 `v0.1.0`；每段除 `0` 外不能有前导零，不接受 `-rc.1`、`+build` 等后缀。`dev-latest` 仍由独立的 `dev-prerelease.yml` 发布。
2. 手动补发时，在 **Release → Run workflow** 选择 `main`，输入仓库中已有的 Tag 短名。不会创建 Tag，也不会把 `v0.1.0` 这样的同名分支当作 Tag。不要重跑使用旧版工作流的历史运行。
3. `release.yml` 从 `main` 取校验脚本及完整历史，按 `refs/tags/` 精确查找并核实提交是 `origin/main` 的祖先（含当前提交）。推送事件还须与该 Tag 一致。校验通过后才按提交 SHA 检出、计算版本号、构建和签名，发布前再比对远端 Tag 对象。缺失、被移动或不符合条件的 Tag 均不能发布。

仓库还应限制 `main` 和正式 Tag 的写入权限，禁止移动或删除正式 Tag。Tag 推送可携带自己的工作流版本，且发布前复核与创建 Release 并非原子操作，工作流内的校验不能代替这些保护。

## 为什么固定签名

CI 每次都在全新 runner 上跑，Gradle 会当场生成一把临时 debug keystore。签名一次一换，设备上装了上一版就装不上下一版，只能卸载重装；本地出的包与 CI 出的包签名也不一致。所以本仓库自带一把固定密钥，本机与 CI 共用。

密钥文件 `keystore/coda-debug.jks`（别名 `androiddebugkey`，口令 `android`，有效期到 2056 年），证书 SHA-256 摘要：

```
05011c837e7fd75ae390c9f5d627f4618324676896ff0fbe04146607db841c35
```

它是调试用途的密钥，仅为让包与包之间签名一致，不用于对外发行的安全承诺。

## 各处的接线

`app/build.gradle.kts` 的 `signingConfigs` 在密钥文件存在时把 `debug` 配置指向它。`release` 不再回落 debug：缺少 `CODA_KEYSTORE_PATH` 等环境变量时直接抛 `GradleException` 中止构建，因为仓库内那把 debug 密钥口令是公开的 `android`，任何人都能用它签出可覆盖安装的包。本机想装调试包请用 `assembleDebug`。
正式发行密钥走环境变量：CI 从 secrets 的 `CODA_KEYSTORE_BASE64`、`CODA_KEYSTORE_PASSWORD`、`CODA_KEY_ALIAS`、`CODA_KEY_PASSWORD` 还原 `CODA_KEYSTORE_PATH`；同时必须提供 `CODA_RELEASE_SIGNER_SHA256`，流水线用它 pin 正式证书指纹，缺这个值同样拒绝发布。

## dev 渠道的签名不具安全性

dev 预览版必然由仓库内公开口令的 debug 密钥签名。这意味着任何人都能签出一个签名一致、可覆盖安装的 dev 包，签名本身不构成防线。为缩小影响面，客户端做了两件事：更新清单只从 github.com 等官方域名直连获取（第三方镜像只用于搬 APK 大文件，不参与提供 sha256），安装前再比对 APK 与本应用的签名证书指纹，不一致就删包拒装。需要真正安全保证的场景请使用正式签名的 release 包。

## 签名方案

`signingConfigs` 里显式打开了 v1、v2、v3 三个方案（`enableV1Signing`、`enableV2Signing`、`enableV3Signing`）。

原因：`minSdk 26` 时 AGP 默认只写 v2 签名，不生成 v1（JAR 签名，即 `META-INF/*.RSA`）。这样的包在 Android 8 以上能正常安装，但只认 v1 的检查工具（`jarsigner -verify`、部分 APK 签名查看器）会把它判成“未签名”。三个方案使用同一把渠道密钥。

用 apksigner 核对 debug 包时，正确的输出应同时满足：v1 为 true、v2 为 true、v3 为 true，且第一签名者证书 SHA-256 摘要为 `05011c83…841c35`。只出现 v2 为 true 而 v1 为 false，说明签名方案开关没生效。

## 核对

`dev-prerelease.yml` 和 `release.yml` 发布前对待上传的 APK 执行 `aapt2 dump badging`，读不到包名或与对应渠道不符就停止发布。旧 Tag 若仍生成旧包名，也不能通过此校验。

`.github/workflows/dev-prerelease.yml` 在收集产物后用 apksigner 打印证书并取第一签名者的 SHA-256 摘要，与 `CODA_SIGNER_SHA256` 比对，不一致直接失败。`release.yml` 的核对更严：读不到摘要、摘要等于仓库内公开 debug 密钥、未配置 `CODA_RELEASE_SIGNER_SHA256`、或摘要与该期望值不符，四种情况都拒绝发布。签名换了，流水线当场报错，不会等到装不上才发现。

## 换签名的一次性代价

签名换了，设备上已装的旧包无法覆盖安装，需要先卸载再装。卸载会一并删掉应用数据，包括内核载荷解包结果与供应商配置，重装后需要重新解包并重新填一次供应商。
