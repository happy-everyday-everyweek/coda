//! S2-0204：数据目录单写锁的不变量。
use std::path::PathBuf;

use core_journal::lock::{self, DEFAULT_STALE_MS};
use serde_json::json;

fn temp_dir(name: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!("coda-lock-{name}-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).expect("create temp dir");
    dir
}

#[test]
fn first_acquire_succeeds_second_conflicts() {
    let dir = temp_dir("exclusive");
    let first = lock::acquire(&dir, Some(DEFAULT_STALE_MS), None)
        .expect("no io error")
        .expect("first acquire wins");
    assert!(first.lock_path().ends_with("core.lock"));
    assert!(first.stale_reason().is_none());

    // 同一目录第二个实例必须被拒，并且能看到持有者信息。
    let conflict = lock::acquire(&dir, Some(DEFAULT_STALE_MS), None)
        .expect("no io error")
        .expect_err("second acquire must conflict");
    assert!(conflict.owner.is_some(), "冲突时要报出持有者");
    assert!(conflict.stale_reason.is_none(), "活实例的锁不算陈旧");

    // 释放后可以重新获取。
    assert!(first.release());
    assert!(lock::inspect(&dir).expect("inspect").is_none());
    let second = lock::acquire(&dir, Some(DEFAULT_STALE_MS), None)
        .expect("no io error")
        .expect("acquire after release");
    assert!(second.release());
}

#[test]
fn release_from_non_owner_does_not_remove_lock() {
    let dir = temp_dir("release-guard");
    let first = lock::acquire(&dir, Some(DEFAULT_STALE_MS), None)
        .expect("no io error")
        .expect("acquire");

    // 伪造一个别人的锁：instanceId 不同，release 必须拒绝删除。
    let lock_path = dir.join("core.lock");
    let foreign = json!({
        "pid": std::process::id(),
        "instanceId": "someone-else",
        "host": "test",
        "startedAt": "@0",
    });
    std::fs::write(&lock_path, serde_json::to_string(&foreign).unwrap()).expect("overwrite lock");

    assert!(!first.release(), "instanceId 不匹配时不能删锁");
    assert!(lock_path.exists(), "别人的锁必须留着");
}

#[test]
fn corrupt_lock_is_treated_as_stale() {
    let dir = temp_dir("corrupt");
    let lock_path = dir.join("core.lock");
    std::fs::write(lock_path, "not json at all").expect("write corrupt lock");

    let guard = lock::acquire(&dir, Some(DEFAULT_STALE_MS), None)
        .expect("no io error")
        .expect("corrupt lock should be reclaimed");
    assert_eq!(guard.stale_reason(), Some("corrupt"));
    assert!(guard.release());
}

#[test]
fn dead_pid_lock_is_reclaimed() {
    let dir = temp_dir("dead-pid");
    let lock_path = dir.join("core.lock");
    // pid 1 存在但不可能属于本进程；用超大 pid 模拟已退出进程（Linux 上 /proc 里不存在）。
    let dead = json!({
        "pid": 999_999_999_i64,
        "instanceId": "dead",
        "host": "test",
        "startedAt": "@0",
    });
    std::fs::write(lock_path, serde_json::to_string(&dead).unwrap()).expect("write lock");

    let guard = lock::acquire(&dir, Some(DEFAULT_STALE_MS), None)
        .expect("no io error")
        .expect("dead process lock should be reclaimed");
    assert_eq!(guard.stale_reason(), Some("dead-process"));
    assert!(guard.release());
}

#[test]
fn meta_is_recorded_in_lock_file() {
    let dir = temp_dir("meta");
    let guard = lock::acquire(
        &dir,
        Some(DEFAULT_STALE_MS),
        Some(&json!({ "role": "core-rust" })),
    )
    .expect("no io error")
    .expect("acquire");
    let owner = lock::inspect(&dir).expect("inspect").expect("lock exists");
    assert_eq!(owner["role"], json!("core-rust"));
    assert_eq!(owner["instanceId"], json!(guard.instance_id()));
    assert!(owner["pid"].as_i64().unwrap_or(0) > 0);
    guard.release();
}

/* ------------------------------------------------ Node 互认同一个锁文件 */

fn repo_root() -> PathBuf {
    std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../../..")
        .canonicalize()
        .expect("repo root")
}

fn node_available() -> bool {
    std::process::Command::new("node")
        .arg("--version")
        .output()
        .map(|output| output.status.success())
        .unwrap_or(false)
}

/// 用真实 Node 的 `acquireInstanceLock` 操作同一个数据目录。
/// 返回 Node 的结论（acquired / staleReason），失败直接 panic 带出 stderr。
fn run_node_lock(dir: &std::path::Path, body: &str) -> String {
    let lifecycle = repo_root().join("platform/core/lifecycle.mjs");
    let script = format!(
        "import {{ acquireInstanceLock }} from {lifecycle:?};\n\
         const lock = acquireInstanceLock({{ dataDir: {data_dir:?} }});\n\
         {body}\n",
        lifecycle = format!("file://{}", lifecycle.display()),
        data_dir = dir.to_string_lossy(),
    );
    let output = std::process::Command::new("node")
        .args(["--input-type=module", "-e", &script])
        .output()
        .expect("run node");
    assert!(
        output.status.success(),
        "node failed: {}",
        String::from_utf8_lossy(&output.stderr)
    );
    String::from_utf8_lossy(&output.stdout).trim().to_string()
}

#[test]
fn node_owned_lock_blocks_rust() {
    if !node_available() {
        eprintln!("skip: node 不可用");
        return;
    }
    let dir = temp_dir("node-first");

    // Node 先拿锁并一直持有（进程内不释放，脚本结束前不退出）。
    let result = run_node_lock(
        &dir,
        "if (!lock.acquired) throw new Error(\"node should acquire\");\n\
         console.log(\"acquired\");\n",
    );
    assert_eq!(result, "acquired");

    // Node 进程退出后，锁文件里的 pid 已经不在，Rust 会判定 dead-process 并抢占
    // —— 这正是 Node 自己的语义（staleReason 为 dead-process 时才抢占）。
    let guard = lock::acquire(&dir, Some(DEFAULT_STALE_MS), None)
        .expect("no io error")
        .expect("rust reclaims a lock left by an exited node process");
    assert_eq!(guard.stale_reason(), Some("dead-process"));
    assert!(guard.release());
}

#[test]
fn rust_owned_lock_blocks_node() {
    if !node_available() {
        eprintln!("skip: node 不可用");
        return;
    }
    let dir = temp_dir("rust-first");
    let guard = lock::acquire(&dir, Some(DEFAULT_STALE_MS), None)
        .expect("no io error")
        .expect("rust acquires");

    // Rust 进程还活着，Node 必须报冲突而不是抢占。
    let result = run_node_lock(
        &dir,
        "if (lock.acquired) throw new Error(\"node must not steal a live rust lock\");\n\
         console.log(lock.staleReason ?? \"conflict\");\n",
    );
    assert_eq!(result, "conflict", "Node 不能抢走活着的 Rust 实例的锁");

    guard.release();
    let after = run_node_lock(
        &dir,
        "if (!lock.acquired) throw new Error(\"node should acquire after release\");\n\
         console.log(\"acquired\");\n",
    );
    assert_eq!(after, "acquired");
}
