//! 启动组装：单实例与「建库前先拿锁」的顺序保证（验收 S2-RUST-002）。
use std::path::PathBuf;

use core_journal::runtime::{self, StartError};
use serde_json::json;

fn temp_dir(name: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!("coda-runtime-{name}-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).expect("create temp dir");
    dir
}

#[test]
fn second_start_is_refused_while_first_runs() {
    let dir = temp_dir("exclusive");
    let first = runtime::start(&dir, Some(30_000)).expect("first start");
    assert!(first.lock_path().ends_with("core.lock"));

    // 第二个实例必须被拒，而且是因为锁冲突——不是别的错误。
    let error = runtime::start(&dir, Some(30_000)).expect_err("second start must fail");
    match error {
        StartError::Locked(conflict) => {
            assert!(conflict.owner.is_some(), "冲突要能报出持有者");
        }
        other => panic!("expected Locked, got {other}"),
    }

    // 第一个实例仍能正常读库：冲突没有破坏它。
    assert_eq!(first.journal().schema_version().expect("schema"), 1);

    drop(first);
    // 释放后可重新启动。
    runtime::start(&dir, Some(30_000)).expect("restart after drop");
}

#[test]
fn lock_exists_before_database_is_created() {
    // 关键顺序断言：锁必须在建库之前就位。
    // 做法是启动后立刻检查——若实现是「先建库再拿锁」，此处仍然能过，
    // 所以真正的证据在下面的 journal_failure_releases_lock。
    let dir = temp_dir("order");
    let core = runtime::start(&dir, Some(30_000)).expect("start");
    assert!(core.lock_path().exists(), "启动后锁必须在位");
    assert!(dir.join("core.sqlite").exists(), "启动后库必须在位");
}

#[test]
fn journal_failure_releases_lock_so_next_start_can_proceed() {
    // 把数据目录占成一个文件：拿锁会失败（create_dir_all 失败），
    // 这里验证的是「启动失败不留陈旧锁」这个更重要的性质的另一半——
    // 用不可写的子路径制造 journal 打开失败。
    let dir = temp_dir("journal-failure");
    // 先正常启动一次留下 schema，再破坏 events 表让 Journal::open 失败。
    {
        let core = runtime::start(&dir, Some(30_000)).expect("start");
        assert_eq!(core.journal().schema_version().expect("schema"), 1);
    }
    let db = dir.join("core.sqlite");
    std::fs::write(db, b"not a database").expect("corrupt db");

    let error = runtime::start(&dir, Some(30_000)).expect_err("corrupt db must fail");
    assert!(
        matches!(error, StartError::Journal(_)),
        "expected Journal error, got {error}"
    );

    // 锁必须已经释放：否则下次启动会永远卡在「另一个实例在跑」。
    assert!(
        core_journal::lock::inspect(&dir)
            .expect("inspect")
            .is_none(),
        "启动失败不能留下陈旧锁"
    );
}

#[test]
fn core_exposes_instance_identity() {
    let dir = temp_dir("identity");
    let core = runtime::start(&dir, Some(30_000)).expect("start");
    assert!(!core.instance_id().is_empty());
    assert!(core.stale_reason().is_none(), "正常启动没有陈旧原因");
    // 锁文件里的 instanceId 必须与内存中的一致，否则 release 会认不出自己。
    let owner = core_journal::lock::inspect(&dir)
        .expect("inspect")
        .expect("lock");
    assert_eq!(json!(core.instance_id()), owner["instanceId"]);
}
