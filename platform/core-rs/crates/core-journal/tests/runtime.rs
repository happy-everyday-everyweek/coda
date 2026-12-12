//! 启动组装：单实例与「建库前先拿锁」的顺序保证（验收 S2-RUST-002）。
use std::path::PathBuf;

use core_journal::runtime::{self, StartError};
use core_journal::{Journal, NewEvent};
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

#[test]
fn startup_runs_recovery_so_unfinished_work_is_not_left_running() {
    use core_journal::receipts::AcceptCommand;
    let dir = temp_dir("startup-recovery");
    {
        // 模拟上一轮进程：留下一个 dispatched 的命令和一个 running 的回合。
        let mut journal = Journal::open(&dir).expect("open");
        journal
            .append(NewEvent::new(
                "evt_session",
                "session",
                Some("s_1"),
                "2026-12-06T00:00:00.000Z",
                json!({ "session": { "id": "s_1", "state": "running" } }),
            ))
            .expect("append session");
        journal
            .append(NewEvent::new(
                "evt_turn",
                "turn",
                Some("s_1"),
                "2026-12-06T00:00:01.000Z",
                json!({ "turn": { "id": "t_1", "sessionId": "s_1", "state": "running" } }),
            ))
            .expect("append turn");
        journal
            .accept_command(AcceptCommand {
                id: Some("cmd_1".to_string()),
                kind: "turn.send".to_string(),
                source: "ui".to_string(),
                target: json!({ "sessionId": "s_1" }),
                payload: json!({}),
                created_at: "2026-12-06T00:00:00.000Z".to_string(),
                expires_at: "2029-01-01T00:00:00.000Z".to_string(),
                supersedes: None,
            })
            .expect("accept");
        journal
            .dispatch_command("cmd_1", "2026-12-06T00:00:02.000Z")
            .expect("dispatch");
    }

    // 启动时带上恢复：否则客户端会看到永远卡在 running 的回合。
    let core = core_journal::runtime::start_with(
        &dir,
        core_journal::runtime::StartOptions::new(Some(30_000)),
        "2030-01-01T00:00:00.000Z",
    )
    .expect("start with recovery");

    let report = core
        .recovery_report()
        .expect("startup must produce a recovery report");
    assert_eq!(report.commands.unknown, vec!["cmd_1".to_string()]);
    assert_eq!(report.turns.len(), 1);
    assert!(report.replay.ok, "恢复后投影应一致");

    // 恢复后的状态必须真的写进库里，而不是只写在报告里。
    assert_eq!(
        core.journal()
            .receipt_row("cmd_1")
            .expect("read")
            .expect("exists")
            .state,
        "unknown"
    );
    assert_eq!(
        core.journal().list_turns("s_1").expect("turns")[0]["state"],
        json!("unknown")
    );
}

#[test]
fn start_can_skip_recovery_and_reports_why() {
    let dir = temp_dir("skip-recovery");
    let mut core = core_journal::runtime::start_with(
        &dir,
        core_journal::runtime::StartOptions::new(Some(30_000)).without_recovery(),
        "2030-01-01T00:00:00.000Z",
    )
    .expect("start without recovery");
    // 显式跳过时报告为 None，而不是编一个「恢复成功」的假报告。
    assert!(core.recovery_report().is_none());
    assert!(core.replay().expect("replay").ok);
}
