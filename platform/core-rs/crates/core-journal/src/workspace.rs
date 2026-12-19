//! 工作区规范化与 Git 探测（CORE-110 / WORK-001、WORK-002）。
//!
//! 不变量：
//! - 工作区身份 = 节点 + 执行环境 + 规范化绝对路径；
//! - 相对路径、含 `..` 逃逸的路径一律拒绝；
//! - Git 不可用或目录不是仓库时**降级返回** `is_repo: false, degraded: true`，绝不抛错——
//!   用户在一个非 Git 目录里开会话是完全正常的事。
//!
//! 路径规范化自己实现：Node 用 `path.posix/win32.normalize`，这里按同样的规则折叠
//! `.`/`..`、合并重复分隔符、去尾部分隔符，并统一盘符大小写。
use serde_json::{json, Value};

#[derive(Debug, PartialEq, Eq)]
pub enum WorkspaceError {
    NotAString,
    Empty,
    Blank,
    HasNul,
    NotAbsolute(String),
    EscapesWorkspace(String),
}

impl std::fmt::Display for WorkspaceError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            WorkspaceError::NotAString => write!(f, "workspace path must be a non-empty string"),
            WorkspaceError::Empty => write!(f, "workspace path must be a non-empty string"),
            WorkspaceError::Blank => write!(f, "workspace path must not be blank"),
            WorkspaceError::HasNul => write!(f, "workspace path must not contain NUL"),
            WorkspaceError::NotAbsolute(path) => {
                write!(f, "workspace path must be absolute: {path}")
            }
            WorkspaceError::EscapesWorkspace(path) => {
                write!(f, "path escapes workspace: {path}")
            }
        }
    }
}

impl std::error::Error for WorkspaceError {}

/// 形如 `C:\...` / `C:/...` 或 UNC `\\host\share`。
pub fn is_windows_path(path: &str) -> bool {
    let bytes = path.as_bytes();
    if bytes.len() >= 3
        && bytes[0].is_ascii_alphabetic()
        && bytes[1] == b':'
        && (bytes[2] == b'\\' || bytes[2] == b'/')
    {
        return true;
    }
    // UNC：两个反斜杠 + 非空 host + 分隔符 + 非空 share
    path.starts_with("\\\\") && path.trim_start_matches('\\').contains('\\')
}

/// 是否为绝对路径（供调用方在规范化前判断）。
pub fn is_absolute_path(path: &str, windows: bool) -> bool {
    if windows {
        is_windows_path(path)
    } else {
        path.starts_with('/')
    }
}

/// 规范化工作区路径。
///
/// `windows` 为 true 时按 Windows 规则（反斜杠分隔、盘符大写、UNC 保留）；
/// 否则按 POSIX 规则。两者都必须拒绝相对路径与 NUL。
pub fn normalize_workspace_path(input: &str, windows: bool) -> Result<String, WorkspaceError> {
    if input.is_empty() {
        return Err(WorkspaceError::Empty);
    }
    if input.contains('\0') {
        return Err(WorkspaceError::HasNul);
    }
    let trimmed = input.trim();
    if trimmed.is_empty() {
        return Err(WorkspaceError::Blank);
    }
    if !is_absolute_path(trimmed, windows) {
        return Err(WorkspaceError::NotAbsolute(input.to_string()));
    }
    if windows {
        normalize_windows(trimmed).ok_or_else(|| WorkspaceError::NotAbsolute(input.to_string()))
    } else {
        normalize_posix(trimmed)
    }
}

fn normalize_posix(path: &str) -> Result<String, WorkspaceError> {
    let mut parts: Vec<&str> = Vec::new();
    for segment in path.split('/') {
        match segment {
            "" | "." => continue,
            ".." => {
                // 根目录之上的 `..` 在 posix.normalize 里被吞掉（结果仍是绝对路径）。
                parts.pop();
            }
            other => parts.push(other),
        }
    }
    let mut out = String::from("/");
    out.push_str(&parts.join("/"));
    Ok(out)
}

fn normalize_windows(path: &str) -> Option<String> {
    // UNC 前缀单独处理，否则 `\\host\share` 的折叠规则与盘符路径不同。
    let (prefix, rest) = if path.starts_with("\\\\") {
        let trimmed = path.trim_start_matches('\\');
        let mut segments = trimmed.split(['\\', '/']);
        let host = segments.next()?;
        let share = segments.next()?;
        if host.is_empty() || share.is_empty() {
            return None;
        }
        let consumed = 2 + host.len() + 1 + share.len();
        let rest = path.get(consumed..).unwrap_or("");
        (format!("\\\\{host}\\{share}"), rest.to_string())
    } else {
        let bytes = path.as_bytes();
        if bytes.len() < 3 {
            return None;
        }
        let drive = (bytes[0] as char).to_ascii_uppercase();
        (format!("{drive}:"), path[2..].to_string())
    };

    let mut parts: Vec<&str> = Vec::new();
    for segment in rest.split(['\\', '/']) {
        match segment {
            "" | "." => continue,
            ".." => {
                parts.pop();
            }
            other => parts.push(other),
        }
    }
    // 两种前缀都补一个反斜杠：UNC → `\\host\share\dir`，盘符 → `C:\x`。
    let separator = "\\";
    if parts.is_empty() {
        // `C:\` 保留尾部分隔符（长度 3 的情况 Node 不剥）。
        return Some(if prefix.starts_with("\\\\") {
            prefix
        } else {
            format!("{prefix}{separator}")
        });
    }
    Some(format!("{prefix}{separator}{}", parts.join(separator)))
}

/// target 是否位于 root 内（含 root 本身）。
pub fn is_path_inside(root: &str, target: &str, windows: bool) -> Result<bool, WorkspaceError> {
    let root = normalize_workspace_path(root, windows)?;
    let target = normalize_workspace_path(target, windows)?;
    let separator = if windows { '\\' } else { '/' };
    if root == target {
        return Ok(true);
    }
    // 必须按「父目录 + 分隔符」比较，否则 /a/bc 会被误判为在 /a/b 内。
    let mut prefix = root.clone();
    if !prefix.ends_with(separator) {
        prefix.push(separator);
    }
    Ok(target.starts_with(&prefix))
}

/// 在授权工作区内解析相对路径；越界直接拒绝。
pub fn resolve_inside_workspace(
    workspace_path: &str,
    relative: &str,
) -> Result<String, WorkspaceError> {
    let windows = is_windows_path(workspace_path);
    let separator = if windows { '\\' } else { '/' };
    let base = normalize_workspace_path(workspace_path, windows)?;
    if relative.is_empty() {
        return Ok(base);
    }
    let candidate = if is_absolute_path(relative, windows) {
        normalize_workspace_path(relative, windows)?
    } else {
        let mut joined = base.clone();
        if !joined.ends_with(separator) {
            joined.push(separator);
        }
        joined.push_str(relative);
        normalize_workspace_path(&joined, windows)?
    };
    if !is_path_inside(&base, &candidate, windows)? {
        return Err(WorkspaceError::EscapesWorkspace(relative.to_string()));
    }
    Ok(candidate)
}

/// 解析 `git worktree list --porcelain`。
pub fn parse_worktree_list(text: &str) -> Vec<Value> {
    let mut entries = Vec::new();
    for block in text.split("\n\n") {
        let mut path: Option<String> = None;
        let mut head: Option<String> = None;
        let mut branch: Option<String> = None;
        let mut bare = false;
        let mut detached = false;
        for line in block.split('\n') {
            if let Some(value) = line.strip_prefix("worktree ") {
                path = Some(value.trim().to_string());
            } else if let Some(value) = line.strip_prefix("HEAD ") {
                head = Some(value.trim().to_string());
            } else if let Some(value) = line.strip_prefix("branch ") {
                branch = Some(value.trim().to_string());
            } else if line.trim() == "bare" {
                bare = true;
            } else if line.trim() == "detached" {
                detached = true;
            }
        }
        if let Some(path) = path {
            entries.push(json!({
                "path": path,
                "head": head,
                "branch": branch,
                "bare": bare,
                "detached": detached,
            }));
        }
    }
    entries
}

/// 与 Node `emptyRepoInfo` 同形的空仓库信息。
pub fn empty_repo_info() -> Value {
    json!({
        "isRepo": false,
        "root": Value::Null,
        "branch": Value::Null,
        "head": Value::Null,
        "worktree": false,
        "worktreePath": Value::Null,
        "remote": Value::Null,
        "degraded": false,
        "error": Value::Null,
    })
}

/// 执行 git 子命令；失败一律返回 Err，由调用方降级。
fn run_git(args: &[&str], cwd: &str, timeout_ms: u64) -> Result<String, String> {
    use std::process::{Command, Stdio};
    use std::time::{Duration, Instant};

    let mut child = Command::new("git")
        .args(args)
        .current_dir(cwd)
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .map_err(|error| error.to_string())?;

    // 超时保护：git 在坏仓库上可能长时间不返回，调用方要的是「快速降级」。
    let started = Instant::now();
    loop {
        match child.try_wait() {
            Ok(Some(_)) => break,
            Ok(None) => {
                if started.elapsed() >= Duration::from_millis(timeout_ms) {
                    let _ = child.kill();
                    let _ = child.wait();
                    return Err("git timed out".to_string());
                }
                std::thread::sleep(Duration::from_millis(10));
            }
            Err(error) => return Err(error.to_string()),
        }
    }
    let output = child
        .wait_with_output()
        .map_err(|error| error.to_string())?;
    if output.status.success() {
        Ok(String::from_utf8_lossy(&output.stdout).to_string())
    } else {
        Err(String::from_utf8_lossy(&output.stderr).to_string())
    }
}

/// 检测 Git 仓库信息。**任何失败都降级，不抛错。**
pub fn inspect_git(cwd: &str, timeout_ms: u64) -> Value {
    let mut repo = empty_repo_info();
    if cwd.is_empty() {
        repo["degraded"] = json!(true);
        repo["error"] = json!("cwd is required");
        return repo;
    }

    let top = match run_git(&["rev-parse", "--show-toplevel"], cwd, timeout_ms) {
        Ok(stdout) => stdout,
        Err(message) => {
            // 「不是仓库」是正常情形，不算降级；其它失败才算降级。
            let not_repo = message.to_lowercase().contains("not a git repository");
            repo["degraded"] = json!(!not_repo);
            repo["error"] = json!(if not_repo {
                "not-a-git-repository".to_string()
            } else {
                message
            });
            return repo;
        }
    };
    repo["isRepo"] = json!(true);
    let root = top.trim().to_string();
    repo["root"] = json!(root);

    let branch = run_git(&["rev-parse", "--abbrev-ref", "HEAD"], cwd, timeout_ms).ok();
    let head = run_git(&["rev-parse", "HEAD"], cwd, timeout_ms).ok();
    let remote = run_git(&["config", "--get", "remote.origin.url"], cwd, timeout_ms).ok();
    repo["branch"] = branch
        .as_ref()
        .map(|value| json!(value.trim()))
        .unwrap_or(Value::Null);
    repo["head"] = head
        .as_ref()
        .map(|value| json!(value.trim()))
        .unwrap_or(Value::Null);
    repo["remote"] = remote
        .as_ref()
        .map(|value| {
            let trimmed = value.trim();
            if trimmed.is_empty() {
                Value::Null
            } else {
                json!(trimmed)
            }
        })
        .unwrap_or(Value::Null);

    if let Ok(worktrees) = run_git(&["worktree", "list", "--porcelain"], cwd, timeout_ms) {
        let list = parse_worktree_list(&worktrees);
        let current = list
            .iter()
            .find(|entry| entry["path"] == json!(root))
            .cloned();
        let first_is_root = list
            .first()
            .map(|entry| entry["path"] == json!(root))
            .unwrap_or(true);
        let is_worktree = list.len() > 1 && current.is_some() && !first_is_root;
        repo["worktree"] = json!(is_worktree);
        repo["worktreePath"] = if is_worktree {
            json!(root)
        } else {
            Value::Null
        };
    }

    if repo["branch"].is_null() && repo["head"].is_null() {
        repo["degraded"] = json!(true);
        repo["error"] = json!("git metadata unavailable");
    }
    repo
}

/// 工作区身份：节点 + 执行环境 + 规范化绝对路径。
pub fn workspace_identity(device_id: &str, environment_id: &str, path: &str) -> String {
    format!("{device_id}::{environment_id}::{path}")
}

/// 只读探测：不创建任何文件、不改工作区。
pub fn inspect_workspace(path: &str, timeout_ms: u64) -> Result<Value, WorkspaceError> {
    let windows = is_windows_path(path);
    let normalized = normalize_workspace_path(path, windows)?;
    let repo = inspect_git(&normalized, timeout_ms);
    Ok(json!({ "path": normalized, "repo": repo }))
}

/// 构建 Workspace 领域对象（与 Node `createWorkspace` 同形）。
#[allow(clippy::too_many_arguments)]
pub fn create_workspace(
    id: Option<&str>,
    device_id: &str,
    environment_id: &str,
    path: &str,
    label: Option<&str>,
    now: &str,
    timeout_ms: u64,
) -> Result<Value, WorkspaceError> {
    let inspected = inspect_workspace(path, timeout_ms)?;
    let normalized = inspected["path"].as_str().unwrap_or(path).to_string();
    let repo = inspected["repo"].clone();
    let base_label = label
        .map(|value| value.to_string())
        .or_else(|| {
            normalized
                .split(['\\', '/'])
                .filter(|segment| !segment.is_empty())
                .next_back()
                .map(|segment| segment.to_string())
        })
        .unwrap_or_else(|| "workspace".to_string());

    Ok(json!({
        "id": id.map(|value| value.to_string()).unwrap_or_else(|| format!("ws_{}", crate::next_id())),
        "deviceId": device_id,
        "environmentId": environment_id,
        "path": normalized,
        "displayPath": path,
        "label": base_label,
        "repo": repo,
        "createdAt": now,
        "updatedAt": now,
    }))
}

/// 把路径解析为真实路径（尽量 realpath；路径不存在时逐级解析父目录再拼回文件名）。
///
/// 与 Node `canonicalPath` 同义：macOS 的 `/var` → `/private/var` 这类符号链接必须归一，
/// 否则越界判断与 `git worktree list` 的比对会拿两种写法互相比较，误判成越界或不存在。
pub fn canonical_path(input: &str) -> String {
    let normalized = match normalize_workspace_path(input, is_windows_path(input)) {
        Ok(value) => value,
        Err(_) => return String::new(),
    };
    if normalized.is_empty() {
        return String::new();
    }
    if let Ok(real) = std::fs::canonicalize(&normalized) {
        return real.to_string_lossy().to_string();
    }
    let path = std::path::Path::new(&normalized);
    let parent = match path.parent() {
        Some(parent) => parent,
        None => return normalized,
    };
    let parent_text = parent.to_string_lossy().to_string();
    if parent_text.is_empty() || parent_text == normalized {
        return normalized;
    }
    let parent_real = canonical_path(&parent_text);
    if parent_real.is_empty() {
        return normalized;
    }
    match path.file_name() {
        Some(name) => {
            let mut joined = parent_real;
            let separator = if is_windows_path(&normalized) {
                '\\'
            } else {
                '/'
            };
            if !joined.ends_with(separator) {
                joined.push(separator);
            }
            joined.push_str(&name.to_string_lossy());
            joined
        }
        None => normalized,
    }
}

/// 为某线程创建隔离 worktree（SPEC 9.3「支持时创建隔离 worktree」）。
///
/// 与 Node `createWorktree` 同语义同返回形状。约束都返回明确错误码，不静默降级：
/// - `baseRepo` 必须是真实 Git 仓库，否则 `not-a-git-repository`；
/// - `targetPath` 必须严格位于 `rootDir` 之内，否则 `outside-root`；
/// - `targetPath` 已存在则 `already-exists`，不覆盖用户目录；
/// - 分支已存在时直接挂上，不擅自重置用户分支（不用 `-B`）。
pub fn create_worktree(
    base_repo: &str,
    target_path: &str,
    branch: &str,
    root_dir: Option<&str>,
    start_point: Option<&str>,
    timeout_ms: u64,
) -> Value {
    let repo = inspect_git(base_repo, timeout_ms);
    if repo["isRepo"] != json!(true) || repo["root"].is_null() {
        return json!({
            "ok": false,
            "code": "not-a-git-repository",
            "message": "baseRepo is not a git repository root",
        });
    }
    let repo_root = repo["root"].as_str().unwrap_or("").to_string();
    let root = canonical_path(root_dir.unwrap_or(&repo_root));
    let target = canonical_path(target_path);
    if target.is_empty() {
        return json!({
            "ok": false,
            "code": "invalid-target",
            "message": "targetPath is required",
        });
    }
    // 不允许 target 就是 root 本身，否则等于把主工作区当成 worktree 覆盖掉。
    let inside = is_path_inside(&root, &target, is_windows_path(&root)).unwrap_or(false);
    if target == root || !inside {
        return json!({
            "ok": false,
            "code": "outside-root",
            "message": "targetPath must be inside rootDir",
        });
    }
    if branch.is_empty() {
        return json!({
            "ok": false,
            "code": "invalid-branch",
            "message": "branch is required",
        });
    }
    if std::path::Path::new(&target).exists() {
        return json!({
            "ok": false,
            "code": "already-exists",
            "message": "targetPath already exists",
        });
    }

    // `-B` 会重置已有分支，风险太大；先探测分支是否存在，存在就直接挂，不存在才新建。
    let branch_ref = format!("refs/heads/{branch}");
    let branch_exists = run_git(
        &["rev-parse", "--verify", "--quiet", &branch_ref],
        &repo_root,
        timeout_ms,
    )
    .is_ok();
    let added = if branch_exists {
        run_git(
            &["worktree", "add", &target, branch],
            &repo_root,
            timeout_ms,
        )
    } else {
        run_git(
            &[
                "worktree",
                "add",
                "-b",
                branch,
                &target,
                start_point.unwrap_or("HEAD"),
            ],
            &repo_root,
            timeout_ms,
        )
    };
    if let Err(message) = added {
        return json!({
            "ok": false,
            "code": "git-failed",
            "message": message,
            "stderr": message,
        });
    }
    let after = inspect_git(&target, timeout_ms);
    json!({ "ok": true, "path": target, "branch": branch, "repo": after })
}

/// 移除 worktree。只移除登记在册的路径，不 rm 任意目录。
pub fn remove_worktree(
    base_repo: &str,
    target_path: &str,
    force: bool,
    root_dir: Option<&str>,
    timeout_ms: u64,
) -> Value {
    let repo = inspect_git(base_repo, timeout_ms);
    if repo["isRepo"] != json!(true) || repo["root"].is_null() {
        return json!({
            "ok": false,
            "code": "not-a-git-repository",
            "message": "baseRepo is not a git repository root",
        });
    }
    let repo_root = repo["root"].as_str().unwrap_or("").to_string();
    let target = canonical_path(target_path);
    let listed = match run_git(&["worktree", "list", "--porcelain"], &repo_root, timeout_ms) {
        Ok(stdout) => stdout,
        Err(message) => return json!({ "ok": false, "code": "git-failed", "message": message }),
    };
    let entries = parse_worktree_list(&listed);
    let mut known = entries
        .iter()
        .any(|entry| entry["path"].as_str() == Some(target.as_str()));
    if !known {
        // git 回报的是真实路径，调用方给的可能是符号链接写法；逐条归一后再比一次。
        for entry in &entries {
            if let Some(path) = entry["path"].as_str() {
                if canonical_path(path) == target {
                    known = true;
                    break;
                }
            }
        }
    }
    if !known {
        return json!({
            "ok": false,
            "code": "unknown-worktree",
            "message": "targetPath is not a registered worktree",
        });
    }
    if let Some(dir) = root_dir {
        let root = canonical_path(dir);
        let inside = is_path_inside(&root, &target, is_windows_path(&root)).unwrap_or(false);
        if target == root || !inside {
            return json!({
                "ok": false,
                "code": "outside-root",
                "message": "targetPath must be inside rootDir",
            });
        }
    }
    let removed = if force {
        run_git(
            &["worktree", "remove", &target, "--force"],
            &repo_root,
            timeout_ms,
        )
    } else {
        run_git(&["worktree", "remove", &target], &repo_root, timeout_ms)
    };
    match removed {
        Ok(_) => json!({ "ok": true, "path": target }),
        Err(message) => json!({
            "ok": false,
            "code": "git-failed",
            "message": message,
            "stderr": message,
        }),
    }
}
