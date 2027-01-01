# 内置 Linux 终端环境设计

## 1. 目标与约束

目标是让 Coda 在设备内自带一套完整 Linux 用户空间：离线可起 shell，预装 git、gh、curl 等常用工具；
启动信息沿用现有的终端扩展契约。离线归档不含 Python 3；联网后可尝试 `apk add python3`，本次未验证联网安装。

这里的 Python 3 指 Linux 终端内的命令行工具，不是 CodaBot 使用的 Chaquopy 运行时。

当前方案不依赖设备 root 或硬件虚拟化。应用以 `targetSdk=28` 构建，依赖系统允许从应用数据目录
执行 `files/core/zcode` 和 `files/linux/bin/proot`。终端面板由 Node 内核（`zcode app-server --stdio`）
通过 node-pty 拉起，启动参数和环境变量由宿主与内核共同约定。设备上的执行权限仍需实机核对。

## 2. 参照实现（历史调研，不是 Coda 的装配流程）

以下是选型时对 Operit 样本的观察。Coda 的目录锁、绑定和探测策略见第 4 节。

引导层只有一个目录 `files/usr/bin`，里面真正独立的二进制只有四个：`proot`、`busybox`、`bash`、`file`，外加一个 2 字节的 `sudo` 占位；其余约 37 个名字全是 busybox 的硬链接。这些二进制本身不占引导目录的空间，它们是指向 APK 原生库目录的符号链接（`/data/app/.../lib/arm64/liboperit_proot.so` 等），也就是说 Operit 用 jniLibs 携带可执行文件，`usr/bin` 只是给 PATH 用的软链层。

rootfs 是一个 proot-distro 格式的预置镜像 `ubuntu-noble-aarch64-pd-v4.18.0.tar.xz`，64,133,552 字节，解压到 `files/usr/var/lib/proot-distro/installed-rootfs/ubuntu`，装完即删包。

该样本的引导脚本 `common.sh` 有以下做法，和 Coda 当前实现不同。安装用目录锁加 pid 文件互斥，最多等 120 秒，解压到临时目录再整体 `mv` 就位，最后写一个 `.installed_ok` 标记。运行前先探测 proot 能否启动、再探测 `--link2symlink` 是否支持，两次探测都通过才开始拼参数。绑定用"逐项探测再追加"的策略，每个待绑路径先拿当前的绑定组合试跑一次 proot，成功才把这一项加进去，失败就静默跳过，这样宿主上某些路径缺失不会导致整个环境起不来。proot 的参数为 `-0 -r <rootfs> --link2symlink -w /root`，认证与就绪状态靠往 stdout 打 `LOGIN_SUCCESSFUL` 与 `TERMINAL_READY` 两个标记回传给 UI。

另外它用 `setup_fake_sysdata.sh` 在 rootfs 内伪造 `/proc` 里 Android 受限的条目（`stat`、`loadavg`、`uptime`、`version`、`vmstat`、`sys/kernel/cap_last_cap`、`sys/fs/inotify/max_user_watches`），启动时按"宿主上不存在才绑假文件"的规则补上。

## 3. 选型结论

### 3.1 rootfs 选 Alpine minirootfs

选型时对照的 `alpine-minirootfs-3.24.2-aarch64.tar.gz` 约 3.8 MB，指上游基础镜像，
不是 Coda 补齐工具后的归档（见第 6 节）。软件仓库中可选的包也不等于离线已装的包。
Alpine 使用 musl，不能假定仅支持 glibc 的二进制可直接运行。

### 3.2 执行层选 PRoot

PRoot 在应用权限内运行，无需设备 root。`-0` 模拟容器内的 root 身份，不提升宿主权限，也不提供安全隔离。

### 3.3 引导集清单（仓库资产）

| 文件 | 大小 | 来源 |
| --- | --- | --- |
| `bin/proot` | 247,488 B | `packages.termux.dev/apt/termux-main/pool/main/p/proot/proot_5.1.107.96_aarch64.deb` |
| `bin/loader` | 18,136 B | 同包的 `usr/libexec/proot/loader` |
| `lib/libtalloc.so.2` | 33,592 B | `libtalloc_2.5.0_aarch64.deb` |
| `lib/libandroid-shmem.so` | 14,432 B | `libandroid-shmem_0.7_aarch64.deb` |

上表来源指原始包，不代表现在仍依赖 Termux 的绝对库路径。本地 `readelf -l`、`readelf -d`
核对随包文件：`proot` 的解释器是 `/system/bin/linker64`，RUNPATH 为 `$ORIGIN/../lib`，
两个共享库的 RUNPATH 均为 `$ORIGIN`。`PROOT_LOADER` 指向随包 `bin/loader`，不另带 32 位 loader。

## 4. 分层架构

### 4.1 随包内置

资产在 `app/src/main/assets/linux/`，包含上述引导集、`version.txt` 和 `rootfs.tar.gz`。
`LinuxEnv` 依次尝试 `rootfs.tar`、`rootfs.tar.gz`，按内容开头的 gzip 魔数决定是否解压。
曾见 APK 使用未压缩的 `rootfs.tar`，仅为旧样本，未核验本版 APK。引导文件的执行位由
`CoreRuntime.kt` 中的 `CorePayload` 设置，tar 普通文件按成员 mode 尝试 `chmod`，不靠 `chmodTree`。

`etc/apk/repositories`、`root/.bashrc`、`etc/profile.d/coda.sh` 和初始 `etc/resolv.conf`
已在归档内。宿主的 `LinuxEnv.builder()` 会检查 DNS：已有 `nameserver` 行就沿用；需要补写时
优先用系统网络提供的 DNS（优先 IPv4），取不到则回退到公共 DNS。当前装配流程不注入 fake sysdata。

### 4.2 装配、探测与重试

`LinuxEnv.kt` 以 `files/linux/` 为装配目录，当前资产版本取自 `version.txt`。

1. 快路要求 `.installed` 内容去掉首尾空白后匹配版本、`rootfs/` 目录存在，且四个引导文件存在、
   可执行并通过 `.bootstrap` 记录和长度检查。命中就返回，不会每次都重算已释放文件的摘要、
   检查 `bin/sh` 或启动 PRoot 探测。
2. 否则用 `.installing` **目录锁**互斥，不靠 PID。等待上限为 180 秒，超过该时长未刷新的锁可被回收。
   持锁后先逐文件校验、修复引导集（没有 `.installed` 文件时要求全验）。此时若版本标记、目录
   和引导文件已就绪，可直接复用，包括同版只有 `.installed`、缺 `.rootfs-version` 的旧备份，
   无需补写后者或重新探测。
3. 其余情况才核对 `.rootfs-version` 与 `rootfs/bin/sh`。若提取版本不匹配、缺标记或 shell 缺失，
   先清除旧的 `.installed` 和 `.rootfs-version`，解到 `rootfs.staging`，再把旧树移到 `rootfs.bak`、整树换入新目录；就位后删除旧树。
   确认 `bin/sh` 存在后写 `.rootfs-version`，它只表示提取完成。
4. 依次探测 **有 `--link2symlink` 完整绑定 → 有链接选项最小绑定 → 无链接选项完整绑定 →
   无链接选项最小绑定**。候选宿主路径逐项检查是否存在，另绑定应用文件目录及可用的临时目录；
   每档按整组运行 PRoot 和 `/bin/true`，不是每加一项就试跑。每档进程等待超时参数为 20 秒，
   不是整个启动的时限。首个成功档写 `.link2symlink`、`.minimalbinds`，再写 `.installed`。

单纯探测失败不清空刚提取的同版 rootfs，下次可复用完整提取结果再试。
**版本变化或提取不完整时，整树替换可能丢失用户自装内容，请在升级或恢复前另行备份。**
内置环境不可用时，`CoreRuntime` 只会尝试已声明的终端扩展；未配置时不保证终端可用。

### 4.3 与备份的边界

`.installed` 表示某档探测曾成功，不保证当前能导出或恢复。普通导入若含 Linux 数据，
`DataBackup.kt` 要求包内有且仅有一个 `files/linux/.installed` 普通文件，大小 1–4096 字节，
内容 `trim` 后须匹配当前资产版本。本机旧标记、链接和 `.rootfs-version` 都不能代替它。
本机回滚点不受这项版本检查限制，以便保存未完成的现场。与集成前（`49412e15`）不同，
普通导出若选中 Linux 且预扫发现 Linux 数据，会在打开目标前校验本机标记（不跟随链接），
并写入这次校验的内容，不在遍历时重读。不确定时取消勾选 Linux 并单独保存重要文件。

核心启动先在备份事务门内处理待恢复数据；回滚失败且仍有可重试的回滚点时会阻止启动，须重启重试。
之后 Linux 装配可与核心解包重叠，但持门的父线程需等待两者完成，子线程不重复取门。
工作台在解析根目录和挂载页面前等待恢复，独立装配也通过 `ensureWorkspaceReady()` 在恢复门内执行。
备份事务门用于协调装配与备份、恢复，不替代 `.installing` 目录锁。

### 4.4 GitHub 凭据与信任边界

核心启动且 Linux 就绪时，以及登录、令牌更新或登出时，宿主尝试将应用凭据同步到已有 rootfs。
有令牌时写 `root/.config/gh/hosts.yml`（尝试设置权限 0600），无令牌时尝试删除；另重写
`root/.gitconfig`，只有登录时才加入 `gh auth git-credential` 助手。手改此配置可能被覆盖。
这里没有通过 stdin 登录的流程。

`hosts.yml` 含令牌，PRoot 也能看到应用文件目录；容器内 Git 配置有全局 `safe.directory = *`
豁免。不要把它当作隔离不可信代码的边界。登出或切号后请核实实际账号和旧凭据是否已清除；
妥善保管含 Linux 数据或凭据的备份，不要发送给不可信方。

## 5. 镜像精简策略

制作镜像时可评估裁剪文档与初始化设施、清理 `var/cache/apk`，但应保留 `apk`、`busybox` 和 `bin/sh`。
这不是每次装配时清理用户目录的步骤。

## 6. 归档体积（静态核对）与启动路径（耗时待测）

仓库中四个引导文件合计 313,648 B。`rootfs.tar.gz` 为 27,240,987 B，SHA-256 为
`57a8e58e0f8edec774562d74e3417190f10bf0dce45b7f5410fc3a78b9226708`。
只读解析得到 1,910 个成员：1,015 个常规文件、141 个目录、754 个符号链接。
这些数字不代表 APK 增量或安装后占用。尚无本版 Android 启动耗时样本；首次提取、命中快路、
探测失败后重试及实际打开终端的路径和性能都需在设备上验证。

## 7. 终端接入（当前实现）

宿主 `app/src/main/java/com/coda/mobileui/core/LinuxEnv.kt` 生成启动参数，由 `CoreRuntime.kt`
合并环境。内核 `kernel/zcode/apps/zcode-cli/packages/adapters/src/exec/` 下的
`bash-shell-provider.ts` 解析启动器；`execution-command.ts` 通过 `ResolvedShellLaunch`
保存前缀、入口与登录状态，更换命令或登录模式时据此重组参数。`args[0]` 判断只用于兼容旧形状。
面板使用 `kernel/zcode/packages/services/src/terminal/terminalService.ts`，把实际参数传给 node-pty。

## 8. 预装范围

归档内 apk 数据库有 44 个包，含 git、github-cli（gh）、curl、OpenSSH 客户端、ca-certificates、
bash、tzdata、nano、less、xz，不含 python3。首次提取不依赖联网。原 busybox 终端扩展已删除，
不要与 Alpine 自带的 busybox 混淆。

## 9. 内核契约

宿主通过环境变量声明启动方式，与既有 `ZCODE_TERMINAL_*` 同风格：

| 变量 | 含义 |
| --- | --- |
| `ZCODE_TERMINAL_SHELL` | 启动器可执行文件路径（这里即 proot） |
| `ZCODE_TERMINAL_DIALECT` | `posix` |
| `ZCODE_TERMINAL_LOGIN` | `0` 或 `1`，声明是否用登录 shell |
| `ZCODE_TERMINAL_PATH` | 容器内的 PATH |
| `ZCODE_TERMINAL_LAUNCH_EXEC` | Bash 工具的启动器路径，缺省退回 `ZCODE_TERMINAL_SHELL` |
| `ZCODE_TERMINAL_LAUNCH_PREFIX` | JSON 字符串数组，启动器参数 |
| `ZCODE_TERMINAL_LAUNCH_ENTRY` | JSON 字符串数组，启动器之后到命令之前的固定 argv |

两个 JSON 数组各自解析，缺省、无效或并非字符串数组时该项视为空；就参数声明而言，
两者都为空才按无启动器处理。实际还需要可用的可执行文件。内置环境把 `SHELL` 和 `LAUNCH_EXEC`
这两个 `ZCODE_TERMINAL_` 变量都设为 PRoot，但消费方式不同：

- Bash 工具执行 `ZCODE_TERMINAL_LAUNCH_EXEC`（缺省用 `ZCODE_TERMINAL_SHELL`），
  参数顺序是 `prefix + entry + ["-c"] + (登录时追加 ["-l"]) + [command]`。
- Android 终端面板执行 `ZCODE_TERMINAL_SHELL`，不直接读取 `LAUNCH_EXEC`。有启动器时参数是
  `prefix + entry + ["-l"]`，否则参数为空。

`prefix` 包含根目录、工作目录及所选档的链接选项与绑定。`entry` 固定为
`/usr/bin/env -i HOME=/root SHELL=/bin/bash TERM=xterm-256color LANG=C.UTF-8 PATH=<guest path> /bin/bash`，
本身不含 `-l`。

宿主合并终端环境后，另将**核心**的 `LD_LIBRARY_PATH` 指向 `files/core/lib`（见
[内核载荷构建](kernel-build.md)）。宿主直接调用的 `builder()`、`probe()` 及使用启动器的面板
会在启动 PRoot 前清除该变量。Bash 工具的 `node-execution-adapter-process.ts` 跳过被启动器
包裹的 shell 初始化快照，避免误跑 `proot -c -l script`；未见同样的显式库路径清理，须单独上机核对。
`env -i` 清的是进入容器后的环境，不是加载 PRoot 之前的环境。

## 10. 镜像制作与验证记录（历史）

rootfs 用 `apk.static` 在宿主上直接铺：`apk.static --root <dir> --arch aarch64 --initdb --no-cache --repository <main> --repository <community> add git github-cli curl openssh-client ca-certificates bash tzdata nano less xz`，44 个包、安装体积 71.6 MiB，装成 git 2.54.0、gh 2.97.0、curl 8.22.0、openssh 10.3p1。

打包时的坑：制作终端本身跑在 proot 里，proot 的 `--link2symlink` 会把任何 `link()` 静默改写成符号链接并留下 `.l2s.*` 中间条目，直接 tar 会报"符号链接层级过深"。正确做法是不执行任何硬链接操作，把归档里的硬链接条目改为逐条复制内容——tzdata 的 254 个硬链接就是这么重建的（`usr/share/zoneinfo` 下 603 个文件全是真实文件）。日后在 rootfs 内装包、复制大目录时都要避开 `link()`。

验证用 chroot 做，不依赖 proot：把 entry 那串 argv 直接交给 `chroot <rootfs>`，实测 `git version 2.54.0`、`gh version 2.97.0` 均在 PATH 上，`TZ=Asia/Shanghai` 解析为 `CST+0800`，`$SHELL` 保持 `/bin/bash`。

这份历史 chroot 记录只涉及工具版本、PATH、时区与 shell，不是 Android PRoot 首启、重试或性能实测。
