//! 命令收据的契约不变量（CONTRACT.md §3 / SPEC 11.5）。
use std::path::PathBuf;

use core_journal::receipts::AcceptCommand;
use core_journal::Journal;
use serde_json::json;

fn temp_dir(name: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!("coda-receipts-{name}-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).expect("create temp dir");
    dir
}

fn journal(name: &str) -> Journal {
    Journal::open(&temp_dir(name)).expect("open journal")
}

fn command(id: &str, kind: &str) -> AcceptCommand {
    AcceptCommand {
        id: Some(id.to_string()),
        kind: kind.to_string(),
        source: "android".to_string(),
        target: json!({ "nodeId": "n1" }),
        payload: json!({ "text": "hi" }),
        created_at: "2026-12-06T00:00:00.000Z".to_string(),
        expires_at: "2026-12-06T00:01:00.000Z".to_string(),
        supersedes: None,
    }
}

#[test]
fn accept_is_idempotent_per_command_id() {
    let mut journal = journal("accept");
    let first = journal
        .accept_command(command("cmd_1", "turn.send"))
        .expect("accept");
    assert!(first.created);
    assert!(!first.deduped);
    assert_eq!(first.receipt.state, "accepted");

    // 同一 commandId 再投一次：返回原收据，不产生新副作用。
    let second = journal
        .accept_command(command("cmd_1", "turn.send"))
        .expect("accept again");
    assert!(!second.created);
    assert!(second.deduped);
    assert_eq!(second.receipt.created_at, first.receipt.created_at);
}

#[test]
fn unknown_command_kind_is_rejected() {
    let mut journal = journal("bad-kind");
    let error = journal
        .accept_command(command("cmd_1", "not.a.kind"))
        .expect_err("unknown kind must be rejected");
    assert!(
        error.to_string().contains("unknown command kind"),
        "unexpected: {error}"
    );
    assert!(journal.receipt_row("cmd_1").expect("read").is_none());
}

#[test]
fn expired_on_accept_goes_straight_to_terminal() {
    let mut journal = journal("expired-accept");
    let mut input = command("cmd_1", "turn.send");
    input.expires_at = input.created_at.clone();
    let outcome = journal.accept_command(input).expect("accept");
    assert_eq!(outcome.receipt.state, "expired");
    assert!(outcome.receipt.is_terminal());
    assert_eq!(
        outcome.receipt.error["reason"],
        json!("expired-before-accept")
    );
}

#[test]
fn dispatch_then_settle_follows_the_state_machine() {
    let mut journal = journal("dispatch-settle");
    journal
        .accept_command(command("cmd_1", "turn.send"))
        .expect("accept");

    let dispatched = journal
        .dispatch_command("cmd_1", "2026-12-06T00:00:05.000Z")
        .expect("dispatch");
    assert_eq!(dispatched.state, "dispatched");
    assert_eq!(dispatched.attempts, 1);

    // 重复 dispatch 不累加 attempts。
    let again = journal
        .dispatch_command("cmd_1", "2026-12-06T00:00:06.000Z")
        .expect("dispatch again");
    assert_eq!(again.attempts, 1);

    let settled = journal
        .settle_command(
            "cmd_1",
            "succeeded",
            json!({ "ok": true }),
            serde_json::Value::Null,
            "2026-12-06T00:00:07.000Z",
        )
        .expect("settle");
    assert_eq!(settled.state, "succeeded");
    assert!(settled.is_terminal());
    assert_eq!(settled.result["ok"], json!(true));
    assert_eq!(settled.envelope()["at"], json!("2026-12-06T00:00:07.000Z"));
}

#[test]
fn settle_requires_dispatched_and_terminal_target() {
    let mut journal = journal("settle-guards");
    journal
        .accept_command(command("cmd_1", "turn.send"))
        .expect("accept");

    // 未 dispatched 不能结算。
    let early = journal
        .settle_command(
            "cmd_1",
            "succeeded",
            json!(null),
            json!(null),
            "2026-12-06T00:00:05.000Z",
        )
        .expect_err("must be dispatched first");
    assert!(
        early.to_string().contains("must be dispatched"),
        "unexpected: {early}"
    );

    // 非终态不能作为 settle 目标。
    let bad = journal
        .settle_command(
            "cmd_1",
            "dispatched",
            json!(null),
            json!(null),
            "2026-12-06T00:00:05.000Z",
        )
        .expect_err("non-terminal target must be rejected");
    assert!(
        bad.to_string().contains("terminal state"),
        "unexpected: {bad}"
    );
}

#[test]
fn unknown_is_a_real_terminal_state() {
    let mut journal = journal("unknown");
    journal
        .accept_command(command("cmd_1", "turn.send"))
        .expect("accept");

    // 未 dispatched 不允许标 unknown（否则等于把「没发出去」伪装成「结果未知」）。
    let too_early = journal
        .mark_command_unknown("cmd_1", "boom", "2026-12-06T00:00:05.000Z")
        .expect_err("must be dispatched");
    assert!(
        too_early.to_string().contains("never dispatched"),
        "unexpected: {too_early}"
    );

    journal
        .dispatch_command("cmd_1", "2026-12-06T00:00:05.000Z")
        .expect("dispatch");
    let unknown = journal
        .mark_command_unknown("cmd_1", "timeout after send", "2026-12-06T00:00:09.000Z")
        .expect("mark unknown");
    assert_eq!(unknown.state, "unknown");
    assert!(unknown.is_terminal(), "unknown 是合法终态");
    assert_eq!(unknown.error["reason"], json!("timeout after send"));

    // 终态不可再改写。
    let after = journal
        .settle_command(
            "cmd_1",
            "succeeded",
            json!(null),
            json!(null),
            "2026-12-06T00:00:10.000Z",
        )
        .expect("terminal is idempotent");
    assert_eq!(after.state, "unknown");
}

#[test]
fn supersede_marks_old_command_and_links_new_one() {
    let mut journal = journal("supersede");
    journal
        .accept_command(command("cmd_old", "turn.send"))
        .expect("accept old");

    let mut replacement = command("cmd_new", "turn.send");
    replacement.supersedes = Some("cmd_old".to_string());
    journal.accept_command(replacement).expect("accept new");

    let old = journal
        .receipt_row("cmd_old")
        .expect("read")
        .expect("exists");
    assert_eq!(old.state, "superseded");
    assert_eq!(old.superseded_by.as_deref(), Some("cmd_new"));
    assert!(old.is_terminal());
}

#[test]
fn dispatched_command_can_also_be_superseded() {
    let mut journal = journal("supersede-dispatched");
    journal
        .accept_command(command("cmd_old", "turn.send"))
        .expect("accept");
    journal
        .dispatch_command("cmd_old", "2026-12-06T00:00:05.000Z")
        .expect("dispatch");

    let old = journal
        .supersede_command("cmd_old", Some("cmd_new"), "2026-12-06T00:00:06.000Z")
        .expect("supersede");
    assert_eq!(old.state, "superseded");
    assert_eq!(old.result["supersededBy"], json!("cmd_new"));
}

#[test]
fn terminal_command_is_not_resettled() {
    let mut journal = journal("idempotent-terminal");
    journal
        .accept_command(command("cmd_1", "turn.send"))
        .expect("accept");
    journal
        .dispatch_command("cmd_1", "2026-12-06T00:00:05.000Z")
        .expect("dispatch");
    journal
        .settle_command(
            "cmd_1",
            "failed",
            json!(null),
            json!({ "reason": "x" }),
            "2026-12-06T00:00:06.000Z",
        )
        .expect("settle");

    // 已终态：再结算返回原收据，不覆盖失败原因。
    let again = journal
        .settle_command(
            "cmd_1",
            "succeeded",
            json!(null),
            json!(null),
            "2026-12-06T00:00:07.000Z",
        )
        .expect("idempotent");
    assert_eq!(again.state, "failed");
    assert_eq!(again.error["reason"], json!("x"));
}
