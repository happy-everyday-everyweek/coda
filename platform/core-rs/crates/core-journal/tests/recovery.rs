//! 崩溃恢复（CORE-108）：没确认的结果不许猜。
use std::path::PathBuf;

use core_journal::receipts::AcceptCommand;
use core_journal::recovery;
use core_journal::{Journal, NewEvent};
use serde_json::json;

fn temp_dir(name: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!("coda-recovery-{name}-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).expect("create temp dir");
    dir
}

fn active_turn(journal: &mut Journal, session_id: &str, turn_id: &str) {
    journal
        .append(NewEvent::new(
            &format!("evt_{turn_id}"),
            "turn",
            Some(session_id),
            "2026-12-06T00:00:00.000Z",
            json!({ "turn": { "id": turn_id, "sessionId": session_id, "state": "running", "runId": "r_1" } }),
        ))
        .expect("append turn");
}

fn command(id: &str, created: &str, expires: &str) -> AcceptCommand {
    AcceptCommand {
        id: Some(id.to_string()),
        kind: "turn.send".to_string(),
        source: "ui".to_string(),
        target: json!({ "sessionId": "s_1" }),
        payload: json!({}),
        created_at: created.to_string(),
        expires_at: expires.to_string(),
        supersedes: None,
    }
}

#[test]
fn dispatched_commands_become_unknown_never_success() {
    let dir = temp_dir("dispatched");
    let mut journal = Journal::open(&dir).expect("open");
    journal
        .accept_command(command(
            "cmd_1",
            "2026-12-06T00:00:00.000Z",
            "2026-12-06T01:00:00.000Z",
        ))
        .expect("accept");
    journal
        .dispatch_command("cmd_1", "2026-12-06T00:00:05.000Z")
        .expect("dispatch");

    let report = recovery::recover(&mut journal, "2026-12-06T00:10:00.000Z", 200).expect("recover");
    assert_eq!(report.commands.unknown, vec!["cmd_1".to_string()]);
    assert!(report.commands.expired.is_empty());

    let receipt = journal.receipt_row("cmd_1").expect("read").expect("exists");
    // 关键：不能因为「没记到结果」就断言失败或成功。
    assert_eq!(receipt.state, "unknown");
    assert!(receipt.is_terminal());
    assert_eq!(
        receipt.error["reason"],
        json!("core restarted before command result was committed")
    );
}

#[test]
fn accepted_commands_expire_or_stay_pending() {
    let dir = temp_dir("accepted");
    let mut journal = Journal::open(&dir).expect("open");
    // 停机期间就过期
    journal
        .accept_command(command(
            "cmd_old",
            "2026-12-06T00:00:00.000Z",
            "2026-12-06T00:05:00.000Z",
        ))
        .expect("accept old");
    // 还没到期：保持 accepted，等下次正常派发
    journal
        .accept_command(command(
            "cmd_new",
            "2026-12-06T00:00:00.000Z",
            "2026-12-06T02:00:00.000Z",
        ))
        .expect("accept new");

    let report = recovery::recover(&mut journal, "2026-12-06T00:10:00.000Z", 200).expect("recover");
    assert_eq!(report.commands.expired, vec!["cmd_old".to_string()]);
    assert_eq!(report.commands.pending, vec!["cmd_new".to_string()]);

    assert_eq!(
        journal
            .receipt_row("cmd_old")
            .expect("read")
            .expect("exists")
            .state,
        "expired"
    );
    let pending = journal
        .receipt_row("cmd_new")
        .expect("read")
        .expect("exists");
    assert_eq!(pending.state, "accepted", "未到期的命令不该被恢复流程推进");
}

#[test]
fn active_turns_and_runs_become_unknown() {
    let dir = temp_dir("turns");
    let mut journal = Journal::open(&dir).expect("open");
    journal
        .append(NewEvent::new(
            "evt_session",
            "session",
            Some("s_1"),
            "2026-12-06T00:00:00.000Z",
            json!({ "session": { "id": "s_1", "state": "running", "nodeId": "n1" } }),
        ))
        .expect("append session");
    active_turn(&mut journal, "s_1", "t_1");

    let report = recovery::recover(&mut journal, "2026-12-06T00:10:00.000Z", 200).expect("recover");
    assert_eq!(report.turns.len(), 1);
    assert_eq!(report.turns[0].turn_id, "t_1");
    assert_eq!(report.turns[0].from, "running");
    // 会话本身还是活动态、且下面已无活动回合 → 一并收成 unknown。
    assert_eq!(report.sessions.len(), 1);
    assert_eq!(report.sessions[0].session_id, "s_1");

    let turns = journal.list_turns("s_1").expect("list turns");
    let turn = turns.first().expect("turn projected");
    assert_eq!(turn["state"], json!("unknown"));
    assert_eq!(turn["stopReason"], json!(recovery::REASON));
    // terminalConfidence 单独标 unknown：客户端据此知道「结束原因不确定」。
    assert_eq!(turn["terminalConfidence"], json!("unknown"));
    assert!(turn["endedAt"].is_string(), "恢复要写入结束时间");
}

#[test]
fn completed_turns_are_left_alone() {
    let dir = temp_dir("completed");
    let mut journal = Journal::open(&dir).expect("open");
    journal
        .append(NewEvent::new(
            "evt_turn",
            "turn",
            Some("s_1"),
            "2026-12-06T00:00:00.000Z",
            json!({ "turn": { "id": "t_1", "sessionId": "s_1", "state": "succeeded" } }),
        ))
        .expect("append turn");

    let report = recovery::recover(&mut journal, "2026-12-06T00:10:00.000Z", 200).expect("recover");
    assert!(report.turns.is_empty(), "已完成的回合不该被改写");
    // 会话不是活动态，也不该被动。
    assert!(report.sessions.is_empty());
    assert_eq!(
        journal.list_turns("s_1").expect("list")[0]["state"],
        json!("succeeded")
    );
}

#[test]
fn recovery_is_idempotent() {
    let dir = temp_dir("idempotent");
    let mut journal = Journal::open(&dir).expect("open");
    journal
        .accept_command(command(
            "cmd_1",
            "2026-12-06T00:00:00.000Z",
            "2026-12-06T01:00:00.000Z",
        ))
        .expect("accept");
    journal
        .dispatch_command("cmd_1", "2026-12-06T00:00:05.000Z")
        .expect("dispatch");

    let first = recovery::recover(&mut journal, "2026-12-06T00:10:00.000Z", 200).expect("recover");
    assert_eq!(first.commands.unknown.len(), 1);

    // 再跑一次：已经终态，不该再产生新的 unknown 条目或事件。
    let second = recovery::recover(&mut journal, "2026-12-06T00:20:00.000Z", 200).expect("recover");
    assert!(second.commands.unknown.is_empty(), "恢复必须可重复执行");
    let seq_before = journal.last_seq().expect("seq");
    let third = recovery::recover(&mut journal, "2026-12-06T00:30:00.000Z", 200).expect("recover");
    assert!(third.commands.unknown.is_empty());
    assert_eq!(
        journal.last_seq().expect("seq"),
        seq_before,
        "空恢复不该烧事件号"
    );
}

#[test]
fn report_exposes_replay_verification() {
    let dir = temp_dir("replay");
    let mut journal = Journal::open(&dir).expect("open");
    // 恢复按会话遍历，所以必须存在 session 行。
    // 注意：Node 的投影对 turn/run 事件**不会**补建 session 行（只对非 turn/run 的
    // 其它 kind 兜底），因此「只有 turn 事件、没有 session 事件」的回合在两端都不可达。
    // 这是参考实现的既有行为，Rust 侧保持与之一致，不在这里单方面兜底。
    journal
        .append(NewEvent::new(
            "evt_session",
            "session",
            Some("s_1"),
            "2026-12-06T00:00:00.000Z",
            json!({ "session": { "id": "s_1", "state": "running" } }),
        ))
        .expect("append session");
    active_turn(&mut journal, "s_1", "t_1");
    let report = recovery::recover(&mut journal, "2026-12-06T00:10:00.000Z", 200).expect("recover");
    // 恢复写入的事件必须让投影保持一致，否则报告要如实说 ok=false。
    assert!(report.replay.ok, "投影重放应当一致：{:?}", report.replay);
    assert_eq!(report.counts()["replayOk"], json!(true));
    assert_eq!(report.counts()["turnsUnknown"], json!(1));
}
