//! 工作区规范化与 Git 降级（CORE-110 / WORK-001、WORK-002）。
use core_journal::workspace::{
    create_worktree, empty_repo_info, inspect_git, is_path_inside, is_windows_path,
    normalize_workspace_path, parse_worktree_list, remove_worktree, resolve_inside_workspace,
    workspace_identity, WorkspaceError,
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

// ---------------------------------------------------------------- worktree（SPEC 9.3）

fn git(dir: &std::path::Path, args: &[&str]) -> bool {
    std::process::Command::new("git")
        .args(args)
        .current_dir(dir)
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null())
        .status()
        .map(|status| status.success())
        .unwrap_or(false)
}

fn make_repo(tag: &str) -> std::path::PathBuf {
    let dir = std::env::temp_dir().join(format!("coda-wt-{}-{tag}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).expect("temp dir");
    assert!(git(&dir, &["init", "-q", "-b", "main"]), "git init");
    assert!(
        git(
            &dir,
            &[
                "-c",
                "user.email=t@example.com",
                "-c",
                "user.name=t",
                "commit",
                "-q",
                "--allow-empty",
                "-m",
                "init"
            ]
        ),
        "git commit"
    );
    dir
}

#[test]
fn create_worktree_makes_isolated_worktree_inside_root() {
    let repo = make_repo("create");
    let repo_text = repo.to_string_lossy().to_string();
    let target = repo.join("wt-one");
    let target_text = target.to_string_lossy().to_string();

    let created = create_worktree(
        &repo_text,
        &target_text,
        "feat-one",
        Some(&repo_text),
        None,
        5_000,
    );
    assert_eq!(created["ok"], json!(true), "{created}");
    // 返回的是真实路径（macOS 上 /var 是 /private/var 的符号链接）。
    let real_target = std::fs::canonicalize(&target).unwrap();
    assert_eq!(
        created["path"],
        json!(real_target.to_string_lossy().to_string())
    );
    assert_eq!(created["branch"], json!("feat-one"));
    assert_eq!(created["repo"]["isRepo"], json!(true));

    // 同路径再建一次必须拒绝，而不是覆盖。
    let again = create_worktree(
        &repo_text,
        &target_text,
        "feat-two",
        Some(&repo_text),
        None,
        5_000,
    );
    assert_eq!(again["ok"], json!(false));
    assert_eq!(again["code"], json!("already-exists"));

    let _ = std::fs::remove_dir_all(&repo);
}

#[test]
fn create_worktree_rejects_targets_outside_root_and_root_itself() {
    let repo = make_repo("outside");
    let repo_text = repo.to_string_lossy().to_string();
    let outside = repo
        .parent()
        .unwrap()
        .join(format!("coda-wt-escape-{}", std::process::id()));
    let outside_text = outside.to_string_lossy().to_string();

    let escaped = create_worktree(
        &repo_text,
        &outside_text,
        "feat-escape",
        Some(&repo_text),
        None,
        5_000,
    );
    assert_eq!(escaped["ok"], json!(false), "{escaped}");
    assert_eq!(escaped["code"], json!("outside-root"));

    // 不允许把 rootDir 自己当成 worktree 目标。
    let same = create_worktree(
        &repo_text,
        &repo_text,
        "feat-self",
        Some(&repo_text),
        None,
        5_000,
    );
    assert_eq!(same["ok"], json!(false), "{same}");
    assert!(same["code"] == json!("outside-root") || same["code"] == json!("already-exists"));

    let _ = std::fs::remove_dir_all(&repo);
}

#[test]
fn create_worktree_fails_loudly_on_non_git_directory() {
    let plain = std::env::temp_dir().join(format!("coda-plain-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&plain);
    std::fs::create_dir_all(&plain).expect("temp dir");
    let plain_text = plain.to_string_lossy().to_string();
    let target = plain.join("wt");

    let res = create_worktree(
        &plain_text,
        &target.to_string_lossy(),
        "b",
        Some(&plain_text),
        None,
        5_000,
    );
    assert_eq!(res["ok"], json!(false));
    assert_eq!(res["code"], json!("not-a-git-repository"));

    let _ = std::fs::remove_dir_all(&plain);
}

#[test]
fn remove_worktree_only_removes_registered_worktree() {
    let repo = make_repo("remove");
    let repo_text = repo.to_string_lossy().to_string();
    let target = repo.join("wt-rm");
    let target_text = target.to_string_lossy().to_string();

    let created = create_worktree(
        &repo_text,
        &target_text,
        "feat-rm",
        Some(&repo_text),
        None,
        5_000,
    );
    assert_eq!(created["ok"], json!(true), "{created}");

    let removed = remove_worktree(&repo_text, &target_text, false, Some(&repo_text), 5_000);
    assert_eq!(removed["ok"], json!(true), "{removed}");

    // 再删一次：已不在登记表里，必须报 unknown-worktree，而不是去 rm 别的目录。
    let again = remove_worktree(&repo_text, &target_text, false, Some(&repo_text), 5_000);
    assert_eq!(again["ok"], json!(false));
    assert_eq!(again["code"], json!("unknown-worktree"));

    let _ = std::fs::remove_dir_all(&repo);
}

#[test]
fn worktree_through_symlinked_workspace_resolves_real_path() {
    use std::os::unix::fs::symlink;

    let sandbox = std::env::temp_dir().join(format!("coda-symlink-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&sandbox);
    let real_parent = sandbox.join("private");
    std::fs::create_dir_all(&real_parent).expect("real parent");
    let link_parent = sandbox.join("var");
    symlink(&real_parent, &link_parent).expect("symlink");

    let repo_link = link_parent.join("repo");
    std::fs::create_dir_all(&repo_link).expect("repo link dir");
    assert!(git(&repo_link, &["init", "-q", "-b", "main"]), "git init");
    assert!(
        git(
            &repo_link,
            &[
                "-c",
                "user.email=t@example.com",
                "-c",
                "user.name=t",
                "commit",
                "-q",
                "--allow-empty",
                "-m",
                "init"
            ]
        ),
        "git commit"
    );

    let repo_text = repo_link.to_string_lossy().to_string();
    let target = repo_link.join("wt-sym");
    let target_text = target.to_string_lossy().to_string();

    let created = create_worktree(
        &repo_text,
        &target_text,
        "feat-sym",
        Some(&repo_text),
        None,
        5_000,
    );
    assert_eq!(created["ok"], json!(true), "{created}");
    let real_target = std::fs::canonicalize(&target).unwrap();
    assert_eq!(
        created["path"],
        json!(real_target.to_string_lossy().to_string()),
        "返回真实路径，而不是符号链接写法"
    );

    // 用符号链接写法传参也必须能认出已登记的那个 worktree。
    let removed = remove_worktree(&repo_text, &target_text, false, Some(&repo_text), 5_000);
    assert_eq!(removed["ok"], json!(true), "{removed}");

    let _ = std::fs::remove_dir_all(&sandbox);
}
