import { hash } from "node:crypto";
import { accessSync, constants as fsConstants } from "node:fs";
import { basename } from "node:path";
import { type ExecutionShellDialect, type ExecutionShellSelection } from "@zcode/contracts";

type PosixShellKind = "bash" | "zsh";
type ExecutableCheck = (path: string) => boolean;
type EffectiveBashShellResolveOptions = {
  env: NodeJS.ProcessEnv;
  platform: NodeJS.Platform | string;
  exists?: ExecutableCheck;
  override?: ExecutionShellSelection;
};

/**
 * 终端拓展注入的环境变量。
 *
 * 新架构里"有哪些终端"由宿主的终端分类拓展决定：拓展自带 shell 可执行文件与工具目录，
 * 宿主启动内核时用这几个变量声明。内核不再扫描目录猜测环境里有什么 shell——那种探测依赖
 * 具体设备的布局（Android 上既没有 /bin/bash 也没有 /bin/sh），且在拓展体系下属于重复判断。
 * 既没有用户指定、也没有拓展声明时退回 legacy shell，与旧调用方保持兼容。
 *
 * 拓展还可以声明一层启动器包裹（`ZCODE_TERMINAL_LAUNCH_*`）：可执行文件不是 shell 本身，
 * 而是先跑启动器再进 shell，典型是移动端用 PRoot 进入随包携带的 Linux 环境。
 */
const EXTENSION_SHELL = "ZCODE_TERMINAL_SHELL";
const EXTENSION_DIALECT = "ZCODE_TERMINAL_DIALECT";
const EXTENSION_LOGIN = "ZCODE_TERMINAL_LOGIN";
const EXTENSION_LAUNCH_EXEC = "ZCODE_TERMINAL_LAUNCH_EXEC";
const EXTENSION_LAUNCH_PREFIX = "ZCODE_TERMINAL_LAUNCH_PREFIX";
const EXTENSION_LAUNCH_ENTRY = "ZCODE_TERMINAL_LAUNCH_ENTRY";

/**
 * 启动器包裹的终端：真正的 shell 不在宿主路径上，需要先跑一个启动器。
 *
 * 内置 Linux 环境（PRoot）就是这种形态：可执行文件是 proot，前面有 `-0 -r <rootfs> -w /root`
 * 之类的参数，后面跟着 `env -i ... /bin/bash` 这段固定 argv，命令再拼在最后。
 * 宿主通过三个环境变量声明，内核只负责按顺序拼 argv，不认识 proot 本身。
 */
interface ExtensionShellLauncher {
  entry: string[];
  file: string;
  prefix: string[];
}

export interface BashShellProvider {
  dialect: ExecutionShellDialect;
  envOverlay?: Record<string, string>;
  file: string;
  shell: boolean | string;
  /**
   * 是否以登录 shell 执行。拓展可以声明不需要登录 shell（例如 busybox ash），
   * 未声明时按登录 shell 处理，与内核原有行为一致。
   */
  loginShell?: boolean;
  /** 启动器参数，紧跟 file 之后；普通 shell 为空。 */
  prefixArgs?: string[];
  /** 启动器之后到命令之前的固定 argv；普通 shell 未声明。 */
  entryArgs?: string[];
}

interface EffectiveBashShellResolution {
  selection: ExecutionShellSelection;
  provider?: BashShellProvider;
}

export function resolveEffectiveBashShellSelection(
  options: EffectiveBashShellResolveOptions,
): EffectiveBashShellResolution {
  const snapshotResolution = resolveShellSnapshotSelection(options);
  if (snapshotResolution) {
    return snapshotResolution;
  }

  const configuredResolution = resolveConfiguredShellSelection(options);
  if (configuredResolution) {
    return configuredResolution;
  }

  // 可用的终端由宿主的终端拓展提供，内核不再探测环境里有哪些 shell。
  const extensionResolution = resolveExtensionShellSelection(options);
  if (extensionResolution) {
    return extensionResolution;
  }

  return legacyShellSelection();
}

/** 用户在设置里显式指定的 shell 优先于拓展声明。 */
function resolveConfiguredShellSelection(
  options: EffectiveBashShellResolveOptions,
): EffectiveBashShellResolution | undefined {
  const override = options.override;
  if (override?.source !== "user-config" || !override.path) {
    return undefined;
  }

  if (override.dialect === "git-bash" && isExecutableCandidate(override.path, options.exists)) {
    return {
      provider: createGitBashProvider(override.path),
      selection: shellSelection({
        dialect: "git-bash",
        displayName: "Git Bash",
        id: override.id,
        label: override.label,
        path: override.path,
        source: "user-config",
      }),
    };
  }

  if (override.dialect === "cmd") {
    const cmdPath = resolveWindowsCmdOverridePath(override.path, options.exists);
    if (!cmdPath) {
      return undefined;
    }
    return {
      provider: createWindowsCmdProvider(cmdPath),
      selection: shellSelection({
        dialect: "cmd",
        displayName: "CMD",
        id: override.id,
        label: override.label,
        path: cmdPath,
        source: "user-config",
      }),
    };
  }

  if (override.dialect === "posix" && isExecutableCandidate(override.path, options.exists)) {
    return {
      provider: createPosixShellProvider(override.path),
      selection: shellSelection({
        dialect: "posix",
        displayName: basename(override.path) || "sh",
        id: override.id,
        label: override.label,
        path: override.path,
        source: "user-config",
      }),
    };
  }

  return undefined;
}

/** 终端拓展声明的 shell。 */
function resolveExtensionShellSelection(
  options: EffectiveBashShellResolveOptions,
): EffectiveBashShellResolution | undefined {
  const shellPath = options.env[EXTENSION_SHELL]?.trim();
  if (!shellPath) {
    return undefined;
  }

  // 参数仍按项解析，但不能把没有有效参数的启动器当普通 shell；移动端的 SHELL 本身也可能是启动器。
  const prefix = parseArgv(options.env[EXTENSION_LAUNCH_PREFIX]);
  const entry = parseArgv(options.env[EXTENSION_LAUNCH_ENTRY]);
  const file = options.env[EXTENSION_LAUNCH_EXEC]?.trim();
  const wrapped = prefix.length > 0 || entry.length > 0;
  if (file && !wrapped) return undefined;

  const dialect = options.env[EXTENSION_DIALECT]?.trim().toLowerCase();
  if (dialect === "cmd") {
    if (wrapped) return undefined;
    const cmdPath = resolveWindowsCmdOverridePath(shellPath, options.exists);
    if (!cmdPath) {
      return undefined;
    }
    return {
      provider: createWindowsCmdProvider(cmdPath),
      selection: shellSelection({
        dialect: "cmd",
        displayName: "CMD",
        id: "extension:cmd",
        label: `终端拓展：${cmdPath}`,
        path: cmdPath,
        source: "extension",
      }),
    };
  }

  const execPath = file || shellPath;
  const launcher = wrapped ? { entry, file: execPath, prefix } : undefined;

  if (!isExecutableCandidate(execPath, options.exists)) {
    return undefined;
  }

  const loginShell = options.env[EXTENSION_LOGIN]?.trim() !== "0";
  const gitBash = dialect === "git-bash";
  const guestShell = launcher?.entry.at(-1);
  const name = basename(guestShell ?? shellPath) || (gitBash ? "bash" : "sh");
  // 同一路径可能改作直接 shell，或切换容器/入口。只把启动配置的摘要放进选择 id，不持久化 argv。
  const id = launcher
    ? `extension:${name}:${hash("sha256", JSON.stringify([shellPath, prefix, entry, loginShell]))}`
    : `extension:${name}`;
  return {
    provider: gitBash
      ? createGitBashProvider(shellPath, loginShell, launcher)
      : createPosixShellProvider(shellPath, loginShell, launcher),
    selection: shellSelection({
      dialect: gitBash ? "git-bash" : "posix",
      displayName: name,
      id,
      label: `终端拓展：${execPath}`,
      path: execPath,
      source: "extension",
    }),
  };
}

function parseArgv(raw: string | undefined): string[] {
  const text = raw?.trim();
  if (!text) return [];

  try {
    const parsed: unknown = JSON.parse(text);
    if (!Array.isArray(parsed)) return [];
    return parsed.every((item) => typeof item === "string") ? (parsed as string[]) : [];
  } catch {
    return [];
  }
}

function resolveShellSnapshotSelection(
  options: EffectiveBashShellResolveOptions,
): EffectiveBashShellResolution | undefined {
  const selection = options.override;
  if (!selection || selection.source === "user-config") {
    return undefined;
  }
  if (selection.source === "extension") {
    // 快照不含启动参数。必须用初选的宿主环境和可执行性检查重建，不能从全局环境借用启动器。
    const current = resolveExtensionShellSelection(options);
    if (
      !current ||
      current.selection.path !== selection.path ||
      current.selection.dialect !== selection.dialect ||
      current.selection.id !== selection.id
    ) {
      throw new Error(
        "Session terminal extension is unavailable or has changed. Start a new session.",
      );
    }
    return { provider: current.provider, selection };
  }
  return {
    provider: createShellProviderFromSelection(selection),
    selection,
  };
}

function createShellProviderFromSelection(
  selection: ExecutionShellSelection,
): BashShellProvider | undefined {
  if (!selection.path) return undefined;
  if (selection.dialect === "git-bash") {
    return createGitBashProvider(selection.path);
  }
  if (selection.dialect === "cmd") {
    return createWindowsCmdProvider(selection.path);
  }
  if (selection.dialect === "posix") {
    return createPosixShellProvider(selection.path);
  }
  return undefined;
}

function createGitBashProvider(
  shellPath: string,
  loginShell?: boolean,
  launcher?: ExtensionShellLauncher,
): BashShellProvider {
  return {
    dialect: "git-bash",
    envOverlay: {
      GIT_EDITOR: "true",
      SHELL: guestShellPath(shellPath, launcher),
    },
    entryArgs: launcher?.entry,
    file: launcher?.file ?? shellPath,
    loginShell,
    prefixArgs: launcher?.prefix,
    shell: false,
  };
}

function createPosixShellProvider(
  shellPath: string,
  loginShell?: boolean,
  launcher?: ExtensionShellLauncher,
): BashShellProvider {
  return {
    dialect: "posix",
    envOverlay: {
      GIT_EDITOR: "true",
      SHELL: guestShellPath(shellPath, launcher),
    },
    entryArgs: launcher?.entry,
    file: launcher?.file ?? shellPath,
    loginShell,
    prefixArgs: launcher?.prefix,
    shell: false,
  };
}

/**
 * SHELL 要报给 shell 自己的路径：容器里宿主的可执行文件路径不存在，
 * 有启动器时用 entry 末尾的容器内 shell 路径。
 */
function guestShellPath(shellPath: string, launcher?: ExtensionShellLauncher): string {
  return launcher?.entry.at(-1) ?? shellPath;
}

function createWindowsCmdProvider(shellPath: string): BashShellProvider {
  return {
    dialect: "cmd",
    file: shellPath,
    shell: shellPath,
  };
}

function resolveWindowsCmdOverridePath(
  shellPath: string,
  exists?: ExecutableCheck,
): string | undefined {
  if (isExecutableCandidate(shellPath, exists)) {
    return shellPath;
  }
  // 设置页在 ComSpec 缺失时会暴露系统默认 cmd.exe fallback；它和 generic
  // Windows shell fallback 一样不能依赖 accessSync 预校验，否则用户显式选择会被忽略。
  return isWindowsCmdFallback(shellPath) ? shellPath : undefined;
}

function isWindowsCmdFallback(shellPath: string): boolean {
  return (
    !shellPath.includes("\\") && !shellPath.includes("/") && shellPath.toLowerCase() === "cmd.exe"
  );
}

function shellSelection(options: {
  dialect: ExecutionShellDialect;
  displayName: string;
  id?: string;
  label?: string;
  path: string;
  source: "user-config" | "extension";
}): ExecutionShellSelection {
  return {
    dialect: options.dialect,
    display: { name: options.displayName },
    id: options.id,
    label: options.label,
    path: options.path,
    source: options.source,
  };
}

function legacyShellSelection(): EffectiveBashShellResolution {
  return {
    selection: {
      dialect: "legacy-shell",
      display: { name: "system shell" },
      source: "legacy-fallback",
    },
  };
}

function posixShellKind(path: string): PosixShellKind | undefined {
  const name = basename(path);
  if (name.includes("bash")) return "bash";
  if (name.includes("zsh")) return "zsh";
  return undefined;
}

export function isExecutableCandidate(path: string, exists?: ExecutableCheck): boolean {
  if (exists) {
    return exists(path);
  }

  try {
    accessSync(path, fsConstants.X_OK);
    return true;
  } catch {
    return false;
  }
}
