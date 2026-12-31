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
| `core/lib/*.so` | 上述 node 的共享库，运行时经 `LD_LIBRARY_PATH` 加载 | 否，固定跟踪 |
| `core/rg` | 原生搜索工具 | 否，固定跟踪 |
| `core/provider/zcode-builtin.json` | 内核内置 provider 清单 | 否，固定跟踪 |
| `core/payload.txt` | 载荷清单，记录各载荷文件的字节数与 sha256 | 是，随重建生成 |

## 重建流程

一条命令：

```bash
tools/build-core-payload.sh
```

它按顺序做四件事：

1. `pnpm install --frozen-lockfile` 安装内核依赖。
2. 构建 workspace 依赖包，再用 esbuild 把 CLI 打成单文件 `apps/zcode-cli/packages/cli/dist/zcode.cjs`。
3. 调内核自己的 `scripts/build-sea.mjs`，把 bundle 与内嵌资源注入 node 基础镜像，并在注入之后
   写入安卓 bionic 兼容修复：`--target linux-arm64 --node-binary linux-arm64=app/src/main/assets/core/node`。
4. 把产物回填到 `assets/core/zcode` 与 `assets/core/zcode.cjs`。

可选环境变量：`SKIP_INSTALL=1` 跳过依赖安装，`DRY_RUN=1` 只打印将执行的命令，
`CODA_NODE_BASE` 指定其他基础镜像，`CODA_SEA_TARGET` 改目标名。

回填时会一并写出 `assets/core/payload.txt`，每行都是“相对文件名、字节数、SHA-256”；应用以它为随包
载荷的事实清单。解包目录中的 `.ready` 以 `m8` 记录格式版本，并为每个托管文件记录版本、大小、
摘要与 mtime：缺失或不匹配时，只对对应文件先写临时文件，校验大小和 SHA-256 后再原子替换，校验或
替换失败就不发布坏文件。首次安装以及上次启动未收到健康响应后的重试会做完整摘要校验；旧清单移除的
托管文件才会清理，目录内不在清单中的其它文件不会被删。

直接从源码构建的 APK 可能没有 `payload.txt`，这时应用按 APK 资产计算一次清单并缓存到
`cache/core-payload.txt`；APK 的路径、大小或 mtime 变化时会重新计算。`payload.txt` 本身仍是构建产物，
不入库。

仓库跟踪的 Android 版 `zcode` 只用于 `app-server --stdio`。完整 SEA 超出 GitHub 单文件
限制，入库时从 `dist/sea-config-linux-arm64.json` 的 `assets` 中去掉 `zcode-tui-runtime/`
前缀的桌面 TUI 资源，再用同一份 `dist/zcode.cjs` 生成 blob、注入基础镜像并应用 bionic 修复。
正式 APK 工作流仍重建完整载荷，不做这个裁剪。`node --test tools/test_automation_dispatch.cjs`
从 SEA 中直接读取主脚本，逐字节比对旁边的 CJS，并在主脚本上验证定时任务协议。

## 安卓 bionic 兼容修复

postject 的 ELF 查找回调假定 `dl_iterate_phdr` 遍历到的第一个对象就是主程序，取到它的
`dl_phdr_info` 就停止。bionic 的第一个对象是静态 `libdl_info`，主程序排在第二个，回调因此
拿到错误的程序头表，其中没有 `PT_NOTE`，node 扫不到 `NODE_SEA_BLOB`，按空数据解析后进程被
`SIGSEGV` 杀死，应用侧看到退出码 139。glibc 保证第一个对象是主程序，所以同一份二进制在桌面
Linux 上正常，问题只在 Android 上出现。

修复写在内核自己的 SEA 构建里，位于 `kernel/zcode/apps/zcode-cli/packages/cli/scripts/`：
`sea-android-bionic-fix.mjs` 负责写入，`build-sea.mjs` 在 postject 注入之后、签名之前调用它，
且只对 `linux-arm64` 目标生效。它用一条跳转替换回调里的 `mov` 指令，跳到 `.text` 中的零填充区，
用 `getauxval` 取 `AT_PHDR`（程序头表地址）和 `AT_PHNUM`（程序头数量），并由首项 `PT_PHDR`
的 `p_vaddr` 反推主程序基址。回调将数量写入 `dl_phdr_info.dlpi_phnum`，作为遍历上限；
`AT_PHENT` 是单项字节数，不能作为数量。

注入会把基础镜像内容整体后移一页，模块按入口地址换算落点，写入前逐项断言原始字节。
已有跳板时，完整匹配当前补丁则跳过；仅第二次调用误用 `AT_PHENT` 的旧版补丁可原位修正，
其他不匹配则报错。`tools/verify-sea-payload.py` 只核对跳板和代码洞入口等结构，不能验证
`getauxval` 参数或代替 Android 真机启动测试。

## 为什么目标名是 linux-arm64

内核 `scripts/sea-targets.mjs` 的目标白名单只含桌面平台，不含 android。Android aarch64 与
linux-arm64 同为 arm64 ELF，差异只在运行时识别：内核已打补丁，`sea-runtime-tools.ts` 的
平台白名单加入 `"android"`，设备上按 `process.platform` 正常运行。基础镜像则通过
`--node-binary` 直接替换成 Android 的 node，因此产物是 bionic 可执行的。

## 不重建基础镜像的原因

Android 的 node 不来自 nodejs.org 官方发行（官方不提供 Android 目标），是独立准备好的
bionic 构建，连同 `lib/*.so` 一起固定在仓库中。它们与内核源码无关，重建无收益，反而会引入
不可复现的下载源。内核侧的变更只影响 bundle 与 SEA，二者由上面的脚本重编。

## CI 中的位置

两条工作流都先跑本脚本再打包，顺序不能颠倒：

- `.github/workflows/release.yml`：只为 `main` 历史上的稳定版 Tag（如 `v0.1.0`）重建载荷，
  然后 `assembleRelease`，产出正式发行版本。推送及手动补发要求见[正式版发布条件](build-signing.md#正式版发布条件)。
- `.github/workflows/dev-prerelease.yml`：`dev` 分支变更时重建载荷，然后 `assembleDebug`，
  更新那一个固定的预发行版本 `dev-latest`。

### `dev-latest` 上线核对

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
