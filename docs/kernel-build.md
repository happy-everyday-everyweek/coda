# 内核载荷构建

`app/src/main/assets/core/` 下的运行时载荷不是纯静态文件：其中可执行文件 `zcode` 是
「Android aarch64 的 node 基础镜像 + 内核 bundle 注入」的产物。内核源码变更后必须重编，
否则应用跑的还是旧内核。

## 载荷构成

| 文件 | 角色 | 是否随源码变更 |
| --- | --- | --- |
| `core/zcode` | SEA 可执行文件，应用以 `zcode app-server --stdio` 启动 | 是，需重编 |
| `core/zcode.cjs` | 内核 bundle，也用于远程 agent 场景 | 是，需重编 |
| `core/node` | SEA 基础镜像，Android aarch64 node v24.18.0 | 否，固定跟踪 |
| `core/lib/*.so*` | 递归收集的共享库，含必需的版本化库 `libz.so.1` 等 | 否，固定跟踪 |
| `core/rg` | 原生搜索工具 | 否，固定跟踪 |
| `core/provider/zcode-builtin.json` | 内核内置 provider 清单 | 否，固定跟踪 |
| `core/payload.txt` | 载荷清单，记录各载荷文件的字节数与 sha256 | 是，随重建生成 |

## 重建流程

一条命令：

```bash
tools/build-core-payload.sh
```

脚本先计算输入指纹（目标、内核源码、基础镜像、脚本和随包运行时输入等），然后按需为
已有的 `zcode`、`zcode.cjs`、`node` 和 `rg` 补齐执行位。若指纹与 `assets/core/kernel.stamp`
首行一致，且 `zcode`、`zcode.cjs` 都存在并分别命中戳里记录的 SHA-256，
就只刷新 `payload.txt`，跳过重编。`FORCE_REBUILD=1` 可强制重编；
`tools/build-core-payload.sh --fingerprint` 只输出指纹。

完整重建的主要步骤：

1. `pnpm install --frozen-lockfile` 安装内核依赖。
2. 构建 workspace 依赖包，再用 esbuild 把 CLI 打成单文件 `apps/zcode-cli/packages/cli/dist/zcode.cjs`，
   再单独用 `tsc` 编译 `@zcode/shared`，供 SEA 内嵌的 TUI 运行时使用。
3. 调内核自己的 `scripts/build-sea.mjs`，把 bundle 与内嵌资源注入 node 基础镜像，并在注入之后
   写入安卓 bionic 兼容修复：`--target linux-arm64 --node-binary linux-arm64=app/src/main/assets/core/node`。
4. 把产物回填到 `assets/core/zcode` 与 `assets/core/zcode.cjs`，更新清单和 `kernel.stamp`。

可选环境变量：`SKIP_INSTALL=1` 跳过依赖安装，`DRY_RUN=1` 只打印将执行的命令，
`CODA_NODE_BASE` 指定其他基础镜像，`CODA_SEA_TARGET` 改目标名。

## 运行时装配与重试

`assets/core/payload.txt` 每行是相对路径、字节数、SHA-256。它和构建用的 `kernel.stamp`
都不入库。`CoreRuntime` 要求随包清单格式正确且文件集合与预期一致；清单损坏或不完整会报错。
只有**缺少**清单时（如直接从源码打包），才按 APK 资产计算清单并尝试缓存到
`cache/core-payload.txt`。缓存绑定 APK 路径、大小和 mtime，失效则重算。这不是跳过正式重建的理由。

`files/core/.ready` 的首行是全局格式标记 `m8`，其后每行记录路径、字节数、摘要和 mtime。
`CorePayload` 按文件装配：

- 常规复用要求文件长度正确且记录命中，不每次重读内容算摘要。记录失配或要求全验时，
  对长度正确的现有文件计算摘要；内容正确就更新记录，不重拷文件。缺执行位时另行补齐。
- 文件缺失、长度或摘要不符时，先从资产写临时文件，校验长度和 SHA-256 并设置执行位，
  再逐文件 `rename`。校验失败不替换该项；这不是整套原子事务，也不是防篡改机制。
- 只清理旧 `.ready` 中有效记录登记、而新清单已移除的托管文件，不递归清空目录。

启动 `zcode app-server --stdio` 前，先合并内置 Linux 或扩展的终端环境，**再**将核心进程的
`LD_LIBRARY_PATH` 指向 `files/core/lib`，避免终端环境的空值覆盖它（#880）。这与直接启动
PRoot 时清除库路径是两条路径，详见[内核契约](linux-env.md#9-内核契约)。

同一 `CoreRuntime` 实例在 `pb.start()` 前将内存标志 `verifyOnRetry` 置位。新进程的首帧是
只读的 `session/list`（`limit: 1`）。须在期限内收到同代、同 ID 的非错误响应，且
`result.sessions` 为数组；启动结算时进程仍存活、写通道仍在，才清除标志并报告启动成功。
这不同于集成前（`49412e15`）先回调启动成功、再靠与 `pending` 匹配的首个非错误 `result`
确认健康的流程。若在置位后、清除前再次装配核心，会要求全验；不能由此推断应用进程重建、
尚未尝试拉起就装配失败或健康后崩溃都一定触发全验。

## 仓库中的精简 SEA

仓库跟踪的 Android 版 `zcode` 只用于 `app-server --stdio`。完整 SEA 超出 GitHub 单文件
限制，入库时从 `dist/sea-config-linux-arm64.json` 的 `assets` 中去掉 `zcode-tui-runtime/`
前缀的桌面 TUI 资源，再用同一份 `dist/zcode.cjs` 生成 blob、注入基础镜像并应用 bionic 修复。
正式 APK 工作流仍重建完整载荷，不做这个裁剪。`node --test tools/test_automation_dispatch.cjs`
从 SEA 中直接读取主脚本，逐字节比对旁边的 CJS，并在主脚本上验证定时任务协议。

## 安卓 bionic 兼容修复

postject 的 ELF 查找回调假定 `dl_iterate_phdr` 遍历到的第一个对象就是主程序，取到它的
`dl_phdr_info` 就停止。bionic 的第一个对象是静态 `libdl_info`，主程序排在第二个，回调因此
拿到错误的程序头表，其中没有 `PT_NOTE`，node 扫不到 `NODE_SEA_BLOB`，按空数据解析后进程被
`SIGSEGV` 杀死，应用侧看到退出码 139。这是本项目当时在 Android 上遇到的启动问题。

修复写在内核自己的 SEA 构建里，位于 `kernel/zcode/apps/zcode-cli/packages/cli/scripts/`：
`sea-android-bionic-fix.mjs` 负责写入，`build-sea.mjs` 在 postject 注入之后、签名之前调用它，
且只对 `linux-arm64` 目标生效。它用一条跳转替换回调里的 `mov` 指令，跳到 `.text` 中的零填充区，
用 `getauxval` 取 `AT_PHDR`（程序头表地址）和 `AT_PHNUM`（5，程序头数量），并由首项 `PT_PHDR`
的 `p_vaddr` 反推主程序基址。回调将数量写入 `dl_phdr_info.dlpi_phnum`，作为遍历上限；
旧版第二次调用误取的 `AT_PHENT`（4）是单项字节数，不能作为数量。

脚本按入口地址识别注入后的一页位移，写入前检查落点处的原始指令和填充区。
已有跳板时，完整匹配当前补丁则跳过；仅第二次调用参数不同的旧版补丁可原位修正，
其他不匹配则报错。更换基础镜像或布局时必须重新核对，不能假定这段修复通用。
本次脚本修复未重建仓库中的精简 `zcode`，其中仍是旧版指令；要使用新补丁需重建载荷。

CI 在构建脚本之后**单独**运行 `python3 tools/verify-sea-payload.py app/src/main/assets/core/zcode`。
其中对 ARM64 修复只检查回调入口、跳板与修复区首条指令，无法验证 `getauxval` 参数，
也不能代替 Android 真机启动测试。本地只运行 `build-core-payload.sh` 不会自动执行此检查。

## 为什么目标名是 linux-arm64

内核 `scripts/sea-targets.mjs` 没有独立的 Android 目标。构建时选 `linux-arm64`，但通过
`--node-binary` 指定 Android 的 bionic 版 node，而非桌面 Linux 的 node。运行时
`src/sea-runtime-tools.ts:260–269` 的 `runtimeTarget()` 把 `android` 归一为 `linux`，
使 ARM64 设备上的目标名与 SEA 内嵌清单的 `linux-arm64` 一致。

## 不重建基础镜像的原因

Android 的 node 不来自 nodejs.org 官方发行（官方不提供 Android 目标），是独立准备好的
bionic 构建，连同 `lib/*.so*` 一起固定在仓库中。它们与内核源码无关，重建无收益，反而会引入
不可复现的下载源。内核侧的变更只影响 bundle 与 SEA，二者由上面的脚本重编。

## CI 中的位置

两条工作流都按构建或复用载荷、独立验证 SEA、Gradle 打包的顺序执行：

- `.github/workflows/release.yml`：只为 `main` 历史上的稳定版 Tag（如 `v0.1.0`）重建载荷，
  然后 `assembleRelease`，产出正式发行版本。推送及手动补发要求见[正式版发布条件](build-signing.md#正式版发布条件)。
- `.github/workflows/dev-prerelease.yml`：`dev` 分支变更时重建载荷，然后 `assembleDebug`，
  更新那一个固定的预发行版本 `dev-latest`。

### `dev-latest` 上线核对（PR #1158 上线前记录，非当前线上状态）

1. **无论同步前后，都不要重跑修复前的 `dev` 或 `main` 运行（包括单个失败任务）。**
   重跑沿用原事件的 `GITHUB_REF` 和 `GITHUB_SHA`，仍会执行旧版。需要重试时，在包含修复的
   `dev` 最新提交上发起新运行。
2. 另开 PR 将 `.github/workflows/dev-prerelease.yml` 和 `tools/publish_dev_prerelease.py`
   一起同步到 `main`。同步前禁止从 `main` 手动触发：旧版会取消同组发布并用 `--clobber`
   覆盖附件。同步后确认只有 `dev` 能运行发布任务，后续推送排队而不打断发布。
3. PR #1158 上线前只读核对时，线上标签和 Release 目标仍为 `3cff1afb`。首次真实 `dev` 发布时
   确认令牌能移动标签；若因工作流差异被拒绝，由维护者检查权限，必要时在本仓库配置
   `CODA_DEV_RELEASE_TOKEN`。确认原预发行版的 ID 不变，`dev-latest` 标签、Release 的
   `target_commitish` 和 `update-dev.json` 的 `sourceCommit` 都等于该次发布的完整提交 SHA。
4. 核对四个附件的标签均为 `文件名 @ 完整提交 SHA`，下载后比对 GitHub 返回的 SHA-256。
   从清单的固定 `releases/download/dev-latest/coda-dev.apk` 地址下载 APK，确认大小及摘要与清单相符，
   摘要也与 `sha256.txt` 一致。

发布和回滚期间不要从工作流以外修改标签、Release 或附件。回滚前的归属复核（GET）和删除
（DELETE）不是原子操作；两次请求之间的外部写入仍可能被误删。发生并发修改时先人工核对上述各项。
