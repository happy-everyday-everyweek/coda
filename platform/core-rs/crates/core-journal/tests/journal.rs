//! S2-0203：事件日志的不变量与投影一致性。
//!
//! 这些用例对应 Node `test/core/journal.test.mjs` 里同名的语义要求，
//! 不追求逐行覆写，而是钉住「跳号、重复、投影可重建、回放缺口」这四个必须成立的点。
use std::path::PathBuf;

use core_journal::{Journal, JournalError, NewEvent};
use serde_json::json;

/// 每个用例独立数据目录，避免共享状态让用例互相影响。
fn temp_dir(name: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!("coda-core-journal-{name}-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).expect("create temp dir");
    dir
}

fn event(id: &str, kind: &str, session: Option<&str>) -> NewEvent {
    NewEvent::new(
        id,
        kind,
        session,
        "2026-12-06T00:00:00.000Z",
        json!({ "state": "idle" }),
    )
}

#[test]
fn seq_starts_at_one_and_increments_by_one() {
    let dir = temp_dir("seq");
    let mut journal = Journal::open(&dir).expect("open journal");
    assert_eq!(journal.last_seq().unwrap(), 0);
    assert_eq!(journal.schema_version().unwrap(), 1);

    let first = journal
        .append(event("evt_1", "session", Some("s_1")))
        .unwrap();
    let second = journal
        .append(event("evt_2", "session", Some("s_1")))
        .unwrap();
    assert_eq!((first.seq, second.seq), (1, 2));
    assert_eq!(journal.last_seq().unwrap(), 2);

    // 投影跟随事件推进：last_seq 是断点回放的依据。
    assert_eq!(journal.session_last_seq("s_1").unwrap(), Some(2));
}

#[test]
fn duplicate_id_is_rejected_without_advancing_seq() {
    let dir = temp_dir("duplicate");
    let mut journal = Journal::open(&dir).expect("open journal");
    journal
        .append(event("evt_1", "session", Some("s_1")))
        .unwrap();

    let error = journal
        .append(event("evt_1", "session", Some("s_1")))
        .unwrap_err();
    assert!(
        matches!(error, JournalError::DuplicateId(_)),
        "unexpected: {error}"
    );
    // 关键：失败不得消耗 seq，否则日志会留下空洞。
    assert_eq!(journal.last_seq().unwrap(), 1);
    assert_eq!(journal.read_since(0, 10).unwrap().len(), 1);
}

#[test]
fn invalid_events_are_rejected_before_any_write() {
    let dir = temp_dir("invalid");
    let mut journal = Journal::open(&dir).expect("open journal");

    // message 事件必须带 sessionId（core-scoped 的 session 才可缺省）。
    let missing_session = journal.append(event("evt_1", "message", None)).unwrap_err();
    assert!(
        matches!(missing_session, JournalError::Validation(_)),
        "unexpected: {missing_session}"
    );

    let unknown_kind = journal
        .append(event("evt_2", "nope", Some("s_1")))
        .unwrap_err();
    assert!(
        matches!(unknown_kind, JournalError::Validation(_)),
        "unexpected: {unknown_kind}"
    );

    assert_eq!(journal.last_seq().unwrap(), 0);
    assert!(journal.read_since(0, 10).unwrap().is_empty());
}

#[test]
fn replay_detects_gap_instead_of_skipping() {
    let dir = temp_dir("gap");
    let mut journal = Journal::open(&dir).expect("open journal");
    for index in 1..=3 {
        journal
            .append(event(&format!("evt_{index}"), "session", Some("s_1")))
            .unwrap();
    }

    let replay = journal.replay_from(0, 10).unwrap();
    assert_eq!(replay.events.len(), 3);
    assert!(!replay.truncated);

    // 直接删掉中间一条事件，模拟日志损坏：回放必须报缺口。
    let conn = rusqlite::Connection::open(journal.path()).expect("open raw sqlite");
    conn.execute("DELETE FROM events WHERE seq = 2", [])
        .expect("delete seq 2");
    drop(conn);

    let error = journal.replay_from(0, 10).unwrap_err();
    match error {
        JournalError::Gap { expected, actual } => {
            assert_eq!(expected, 2);
            assert_eq!(actual, 3);
        }
        other => panic!("expected gap, got {other}"),
    }
}

#[test]
fn projection_can_be_rebuilt_from_events() {
    let dir = temp_dir("rebuild");
    let mut journal = Journal::open(&dir).expect("open journal");
    journal
        .append(event("evt_1", "session", Some("s_1")))
        .unwrap();
    journal
        .append(event("evt_2", "message", Some("s_1")))
        .unwrap();
    journal
        .append(event("evt_3", "session", Some("s_2")))
        .unwrap();

    let incremental = journal.projection_snapshot().unwrap();
    assert_eq!(incremental.len(), 2);

    let rebuilt_count = journal.rebuild_projection().unwrap();
    assert_eq!(rebuilt_count, 2);
    // 事件是唯一真相：重建结果必须与增量维护逐字段一致。
    assert_eq!(journal.projection_snapshot().unwrap(), incremental);
    assert_eq!(journal.session_last_seq("s_1").unwrap(), Some(2));
    assert_eq!(journal.session_last_seq("s_2").unwrap(), Some(3));
}

#[test]
fn reopening_keeps_seq_and_projection() {
    let dir = temp_dir("reopen");
    {
        let mut journal = Journal::open(&dir).expect("open journal");
        journal
            .append(event("evt_1", "session", Some("s_1")))
            .unwrap();
        journal
            .append(event("evt_2", "session", Some("s_1")))
            .unwrap();
    }
    let mut journal = Journal::open(&dir).expect("reopen journal");
    assert_eq!(journal.last_seq().unwrap(), 2);
    assert_eq!(journal.session_last_seq("s_1").unwrap(), Some(2));
    // 重开后继续追加，seq 必须接着走而不是回到 1。
    let next = journal
        .append(event("evt_3", "session", Some("s_1")))
        .unwrap();
    assert_eq!(next.seq, 3);
}

#[test]
fn receipts_follow_the_command_state_machine() {
    let dir = temp_dir("receipts");
    let mut journal = Journal::open(&dir).expect("open journal");
    let at = "2026-12-06T00:00:00.000Z";

    // 收据挂在命令行上：没有命令行就没有收据可记（Node 抛 NotFoundError，这里给 Validation）。
    let missing = journal
        .record_receipt("cmd_missing", "dispatched", at)
        .unwrap_err();
    assert!(
        matches!(missing, JournalError::Validation(_)),
        "unexpected: {missing}"
    );

    {
        let conn = rusqlite::Connection::open(journal.path()).expect("open raw sqlite");
        for (id, state) in [("cmd_1", "accepted"), ("cmd_2", "accepted")] {
            conn.execute(
                "INSERT INTO commands(command_id, kind, source, target, payload, state, created_at, expires_at)
                 VALUES(?, 'turn.send', 'android', 'node', '{}', ?, ?, '2030-01-01T00:00:00.000Z')",
                rusqlite::params![id, state, at],
            )
            .expect("insert command");
        }
    }

    journal.record_receipt("cmd_1", "dispatched", at).unwrap();
    assert_eq!(
        journal.receipt("cmd_1").unwrap().as_deref(),
        Some("dispatched")
    );
    // 幂等：重复上报同状态不算迁移。
    journal.record_receipt("cmd_1", "dispatched", at).unwrap();

    let attempts: i64 = {
        let conn = rusqlite::Connection::open(journal.path()).expect("open raw sqlite");
        conn.query_row(
            "SELECT attempts FROM commands WHERE command_id = 'cmd_1'",
            [],
            |row| row.get(0),
        )
        .expect("attempts")
    };
    assert_eq!(attempts, 1, "只有首次 dispatched 才累加 attempts");

    journal.record_receipt("cmd_1", "succeeded", at).unwrap();
    let settled: Option<String> = {
        let conn = rusqlite::Connection::open(journal.path()).expect("open raw sqlite");
        conn.query_row(
            "SELECT settled_at FROM commands WHERE command_id = 'cmd_1'",
            [],
            |row| row.get(0),
        )
        .expect("settled_at")
    };
    assert_eq!(settled.as_deref(), Some(at));

    // 已终态不得再改写。
    let error = journal.record_receipt("cmd_1", "failed", at).unwrap_err();
    assert!(
        matches!(error, JournalError::Validation(_)),
        "unexpected: {error}"
    );
    assert_eq!(
        journal.receipt("cmd_1").unwrap().as_deref(),
        Some("succeeded")
    );

    // accepted 只能进 dispatched：直接跳到 succeeded 必须拒绝。
    let skip = journal
        .record_receipt("cmd_2", "succeeded", at)
        .unwrap_err();
    assert!(
        matches!(skip, JournalError::Validation(_)),
        "unexpected: {skip}"
    );
}

#[test]
fn session_filtered_read_matches_node_semantics() {
    let dir = temp_dir("read-session");
    let mut journal = Journal::open(&dir).expect("open journal");
    journal
        .append(event("evt_1", "session", Some("s_1")))
        .unwrap();
    journal
        .append(event("evt_2", "session", Some("s_2")))
        .unwrap();
    journal
        .append(event("evt_3", "message", Some("s_1")))
        .unwrap();

    let all = journal.read_since(0, 10).unwrap();
    assert_eq!(all.len(), 3);

    // 过滤在 SQL 里做：只返回该会话的事件，limit 也按过滤后的行数算。
    let only_s1 = journal.read_session_since("s_1", 0, 10).unwrap();
    assert_eq!(
        only_s1.iter().map(|event| event.seq).collect::<Vec<_>>(),
        vec![1, 3]
    );
    let one = journal.read_session_since("s_1", 0, 1).unwrap();
    assert_eq!(one.len(), 1);
    assert_eq!(one[0].seq, 1);

    let empty = journal.read_session_since("s_missing", 0, 10).unwrap();
    assert!(empty.is_empty());

    let invalid = journal.read_session_since("  ", 0, 10).unwrap_err();
    assert!(
        matches!(invalid, JournalError::Validation(_)),
        "unexpected: {invalid}"
    );
}

#[test]
fn verify_replay_is_read_only_and_reports_consistency() {
    let dir = temp_dir("verify");
    let mut journal = Journal::open(&dir).expect("open journal");
    journal
        .append(event("evt_1", "session", Some("s_1")))
        .unwrap();
    journal
        .append(event("evt_2", "message", Some("s_1")))
        .unwrap();

    let report = journal.verify_replay().unwrap();
    assert!(report.ok, "投影与重放一致时 ok 必须为真");
    assert_eq!(report.replayed, 2);
    assert_eq!(report.before.sessions, 1);
    assert_eq!(report.after.sessions, 1);
    assert!(report.gaps.is_empty());

    // 关键：校验不得改动现有数据（Node 用 SAVEPOINT 回滚，这里靠不 commit 的事务）。
    assert_eq!(journal.session_last_seq("s_1").unwrap(), Some(2));
    assert_eq!(journal.read_since(0, 10).unwrap().len(), 2);
}

#[test]
fn verify_replay_detects_drift_without_repairing() {
    let dir = temp_dir("verify-drift");
    let mut journal = Journal::open(&dir).expect("open journal");
    journal
        .append(event("evt_1", "session", Some("s_1")))
        .unwrap();

    // 人为删掉投影行，制造「投影落后于事件」的漂移。
    {
        let conn = rusqlite::Connection::open(journal.path()).expect("open raw sqlite");
        conn.execute("DELETE FROM sessions", [])
            .expect("drop projection");
    }

    let report = journal.verify_replay().unwrap();
    assert!(!report.ok, "投影缺失时必须报不一致");
    assert_eq!(report.before.sessions, 0);
    assert_eq!(report.after.sessions, 1, "重放能看到本该存在的会话");
    // 只诊断不修复：校验后投影仍然是缺的，修复要显式调用 rebuild_projection。
    assert!(journal.session_json("s_1").unwrap().is_none());

    journal.rebuild_projection().unwrap();
    assert!(journal.session_json("s_1").unwrap().is_some());
}

#[test]
fn seq_gaps_are_reported_explicitly() {
    let dir = temp_dir("gaps");
    let mut journal = Journal::open(&dir).expect("open journal");
    for index in 1..=4 {
        journal
            .append(event(&format!("evt_{index}"), "session", Some("s_1")))
            .unwrap();
    }
    assert!(journal.seq_gaps().unwrap().is_empty());

    {
        let conn = rusqlite::Connection::open(journal.path()).expect("open raw sqlite");
        conn.execute("DELETE FROM events WHERE seq = 3", [])
            .expect("drop event");
    }

    assert_eq!(journal.seq_gaps().unwrap(), vec![(3, 3)]);
    let report = journal.verify_replay().unwrap();
    assert_eq!(report.gaps, vec![(3, 3)]);
    assert_eq!(report.replayed, 3);
}

#[test]
fn resume_decisions_follow_node_rules() {
    use core_journal::ResumeReason;

    let dir = temp_dir("resume");
    let mut journal = Journal::open(&dir).expect("open journal");
    for index in 1..=3 {
        journal
            .append(event(&format!("evt_{index}"), "session", Some("s_1")))
            .unwrap();
    }

    // 已经是最新：回放（空）。
    let up_to_date = journal.check_resume(3, None).unwrap();
    assert!(!up_to_date.needs_snapshot());
    assert_eq!(up_to_date.reason(), ResumeReason::UpToDate);

    // 落后但连续：回放。
    let contiguous = journal.check_resume(1, None).unwrap();
    assert!(!contiguous.needs_snapshot());
    assert_eq!(contiguous.reason(), ResumeReason::Contiguous);

    // 客户端领先（服务端数据被换过）：必须重取快照，不能假装能回放。
    let ahead = journal.check_resume(9, None).unwrap();
    assert!(ahead.needs_snapshot());
    assert_eq!(ahead.reason(), ResumeReason::ClientAhead);

    // 按会话：最新取该会话的 last_seq。
    let scoped = journal.check_resume(3, Some("s_1")).unwrap();
    assert_eq!(scoped.reason(), ResumeReason::UpToDate);
}

#[test]
fn resume_reports_trimmed_when_events_were_pruned() {
    use core_journal::ResumeReason;

    let dir = temp_dir("resume-trimmed");
    let mut journal = Journal::open(&dir).expect("open journal");
    for index in 1..=4 {
        journal
            .append(event(&format!("evt_{index}"), "session", Some("s_1")))
            .unwrap();
    }

    // 模拟裁剪：删掉最旧的两条，最旧变成 seq 3。
    {
        let conn = rusqlite::Connection::open(journal.path()).expect("open raw sqlite");
        conn.execute("DELETE FROM events WHERE seq <= 2", [])
            .expect("trim events");
    }
    assert_eq!(journal.oldest_seq().unwrap(), Some(3));

    // from=1 早于 oldest-1=2，中间被裁掉：重取快照。
    let trimmed = journal.check_resume(1, None).unwrap();
    assert!(trimmed.needs_snapshot());
    assert_eq!(trimmed.reason(), ResumeReason::Trimmed);

    // from=2 正好接上最旧的前一条：仍可回放。
    let ok = journal.check_resume(2, None).unwrap();
    assert!(!ok.needs_snapshot());
    assert_eq!(ok.reason(), ResumeReason::Contiguous);
}
