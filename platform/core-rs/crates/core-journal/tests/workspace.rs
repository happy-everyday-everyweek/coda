//! 工作区规范化与 Git 降级（CORE-110 / WORK-001、WORK-002）。
use core_journal::workspace::{
    empty_repo_info, inspect_git, is_path_inside, is_windows_path, normalize_workspace_path,
    parse_worktree_list, resolve_inside_workspace, workspace_identity, WorkspaceError,
};
use serde_json::json;

#[test]
fn posix_paths_are_normalized_and_relative_rejected() {
    assert_eq!(
        normalize_workspace_path("/srv/app", false).unwrap(),
        "/srv/app"
    );
    // 折叠 `.` 与重复分隔符，去掉尾部分隔符
    assert_eq!(
        normalize_workspace_path("/srv//app/./sub/", false).unwrap(),
        "/srv/app/sub"
    );
    // `..` 在根之上被吞掉，结果仍是绝对路径
    assert_eq!(
        normalize_workspace_path("/srv/app/../..", false).unwrap(),
        "/"
    );
    assert_eq!(
        normalize_workspace_path("/srv/app/../other", false).unwrap(),
        "/srv/other"
    );

    assert!(matches!(
        normalize_workspace_path("relative/dir", false),
        Err(WorkspaceError::NotAbsolute(_))
    ));
    assert!(matches!(
        normalize_workspace_path("   ", false),
        Err(WorkspaceError::Blank)
    ));
    assert!(matches!(
        normalize_workspace_path("/srv/a\0b", false),
        Err(WorkspaceError::HasNul)
    ));
}

#[test]
fn windows_paths_keep_drive_case_and_separators() {
    assert!(is_windows_path("C:\\work"));
    assert!(is_windows_path("d:/work"));
    assert!(is_windows_path("\\\\host\\share\\dir"));
    assert!(!is_windows_path("/srv/app"));

    // 盘符统一大写：C:\x 与 c:\x 必须是同一个工作区，否则会被判成两个
    assert_eq!(
        normalize_workspace_path("c:\\work", true).unwrap(),
        "C:\\work"
    );
    assert_eq!(
        normalize_workspace_path("C:/work/sub/", true).unwrap(),
        "C:\\work\\sub"
    );
    // 根路径保留尾部分隔符
    assert_eq!(normalize_workspace_path("c:\\", true).unwrap(), "C:\\");
    // UNC 主机与共享名保留
    assert_eq!(
        normalize_workspace_path("\\\\host\\share\\dir\\..", true).unwrap(),
        "\\\\host\\share"
    );
    assert!(matches!(
        normalize_workspace_path("work\\dir", true),
        Err(WorkspaceError::NotAbsolute(_))
    ));
}

#[test]
fn inside_check_does_not_fall_for_prefix_tricks() {
    // /a/bc 不在 /a/b 内——按纯字符串前缀比较会错判成「在里面」。
    assert!(!is_path_inside("/a/b", "/a/bc", false).unwrap());
    assert!(is_path_inside("/a/b", "/a/b/c", false).unwrap());
    assert!(is_path_inside("/a/b", "/a/b", false).unwrap());
    assert!(!is_path_inside("/a/b", "/a", false).unwrap());
    assert!(is_path_inside("C:\\a", "C:\\a\\b", true).unwrap());
    assert!(!is_path_inside("C:\\a", "C:\\ab", true).unwrap());
}

#[test]
fn resolve_inside_workspace_rejects_escape() {
    let workspace = "/srv/app";
    assert_eq!(
        resolve_inside_workspace(workspace, "src/main.rs").unwrap(),
        "/srv/app/src/main.rs"
    );
    assert_eq!(resolve_inside_workspace(workspace, "").unwrap(), "/srv/app");
    // 允许在内部回退，但不能逃出去
    assert_eq!(
        resolve_inside_workspace(workspace, "src/../lib").unwrap(),
        "/srv/app/lib"
    );
    assert!(matches!(
        resolve_inside_workspace(workspace, "../etc/passwd"),
        Err(WorkspaceError::EscapesWorkspace(_))
    ));
    assert!(matches!(
        resolve_inside_workspace(workspace, "/etc/passwd"),
        Err(WorkspaceError::EscapesWorkspace(_))
    ));
}

#[test]
fn worktree_list_is_parsed() {
    let text = "worktree /srv/main\nHEAD abc123\nbranch refs/heads/main\n\n\
                worktree /srv/feature\nHEAD def456\nbranch refs/heads/feat\n\n\
                worktree /srv/detached\nHEAD 999aaa\ndetached\n";
    let entries = parse_worktree_list(text);
    assert_eq!(entries.len(), 3);
    assert_eq!(entries[0]["path"], json!("/srv/main"));
    assert_eq!(entries[0]["branch"], json!("refs/heads/main"));
    assert_eq!(entries[1]["path"], json!("/srv/feature"));
    assert_eq!(entries[2]["detached"], json!(true));
    // 空输入不产生条目，也不 panic
    assert!(parse_worktree_list("").is_empty());
}

#[test]
fn git_inspection_degrades_instead_of_failing() {
    // 非仓库目录：降级但不抛错（degraded=false 表示「确知不是仓库」）。
    let dir = std::env::temp_dir().join(format!("coda-ws-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).expect("temp dir");
    let repo = inspect_git(&dir.to_string_lossy(), 3_000);
    assert_eq!(repo["isRepo"], json!(false));
    assert_eq!(repo["error"], json!("not-a-git-repository"));
    assert_eq!(repo["degraded"], json!(false), "确知不是仓库不算降级");

    // cwd 为空：必须降级并说明原因，而不是 panic 或返回「正常」
    let empty = inspect_git("", 3_000);
    assert_eq!(empty["degraded"], json!(true));
    assert_eq!(empty["error"], json!("cwd is required"));
    // 形状与 Node emptyRepoInfo 一致
    assert_eq!(empty["worktree"], json!(false));
    assert!(empty["root"].is_null());
    assert_eq!(empty_repo_info()["isRepo"], json!(false));

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn identity_is_device_environment_path() {
    assert_eq!(
        workspace_identity("dev_1", "env_1", "/srv/app"),
        "dev_1::env_1::/srv/app"
    );
    // 路径里含 `::` 也要能区分开（身份只是拼接，不做解析）
    assert_eq!(
        workspace_identity("dev_1", "env_1", "/srv/a::b"),
        "dev_1::env_1::/srv/a::b"
    );
}
