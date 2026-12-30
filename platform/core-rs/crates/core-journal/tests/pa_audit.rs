//! PA 自主提示、一次性确认与行动审计（PA-105 / PA-005/006/007 / SEC-005）。
//!
//! 用例与 Node `platform/test/pa/audit.test.mjs` 一一对应。
use core_journal::pa_audit::{
    describe_autonomy_controls, summarize_for_audit, AuditFilter, AuditLog, AUDIT_ACTORS,
    AUDIT_DECISIONS, AUTONOMY_MODES, AUTONOMY_NOTICE, AUTONOMY_NOTICE_VERSION, PA_PAUSE_SWITCH,
};
use core_journal::pa_store::PaStore;
use serde_json::{json, Value};

fn temp_dir(name: &str) -> std::path::PathBuf {
    let dir = std::env::temp_dir().join(format!("coda-pa-audit-{name}-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).expect("temp dir");
    dir
}

#[test]
fn autonomy_notice_covers_dispatch_approval_cross_device_and_audit() {
    for needle in ["自主", "派发", "审批", "跨端", "审计", "试验性"] {
        assert!(AUTONOMY_NOTICE.contains(needle), "首启文案缺少「{needle}」");
    }
    assert!(AUTONOMY_NOTICE_VERSION.starts_with("pa-autonomy-"));
    assert_eq!(AUTONOMY_MODES, ["high"]);
    assert_eq!(AUDIT_ACTORS, ["pa", "user", "system"]);
    assert_eq!(AUDIT_DECISIONS.len(), 9);
}

#[test]
fn only_high_autonomy_mode_with_no_extra_switch_or_pause() {
    let controls = describe_autonomy_controls();
    assert_eq!(controls["highAutonomyOnly"], json!(true));
    assert_eq!(controls["modes"][0]["id"], json!("high"));
    assert_eq!(controls["extraModeSwitch"], json!(false));
    assert_eq!(controls["pauseSwitch"], json!(false));
    // 常量与 JSON 里的开关必须一致（拿运行时值比，避免 assert!(常量) 被优化掉）。
    assert_eq!(PA_PAUSE_SWITCH, controls["pauseSwitch"].as_bool().unwrap());
    let ids: Vec<&str> = controls["genericSafetyControls"]
        .as_array()
        .unwrap()
        .iter()
        .map(|item| item["id"].as_str().unwrap())
        .collect();
    assert_eq!(ids, ["turn.stop", "core.stop", "device.revoke"]);
}

#[test]
fn acknowledgement_is_idempotent_and_only_user_can_acknowledge() {
    let dir = temp_dir("ack");
    let mut store = PaStore::open(&dir).unwrap();
    let profile = json!({ "id": "pa_test", "createdAt": "2026-01-01T00:00:00.000Z" });
    store.save_profile(&profile).unwrap();

    {
        let mut audit = AuditLog::new(&mut store);
        let initial = audit.autonomy_state("pa_test").unwrap();
        assert_eq!(initial["acknowledged"], json!(false));
        assert_eq!(initial["required"], json!(true));
        assert_eq!(initial["modes"], json!(["high"]));
        assert_eq!(initial["pauseSwitch"], json!(false));

        let first = audit.acknowledge("pa_test", "dev_a", "user", None).unwrap();
        assert_eq!(first["acknowledged"], json!(true));
        assert_eq!(first["firstTime"], json!(true));

        let second = audit.acknowledge("pa_test", "dev_a", "user", None).unwrap();
        assert_eq!(second["acknowledged"], json!(true));
        assert_eq!(second["firstTime"], json!(false));
        assert_eq!(second["acknowledgedAt"], first["acknowledgedAt"]);
        assert_eq!(
            audit.autonomy_state("pa_test").unwrap()["acknowledged"],
            json!(true)
        );

        let entries = audit
            .list(&AuditFilter {
                action: Some("pa.autonomy.acknowledge".to_string()),
                ..Default::default()
            })
            .unwrap();
        assert_eq!(entries.len(), 1);
        assert_eq!(entries[0]["actor"], json!("user"));
        assert_eq!(entries[0]["decision"], json!("acknowledge"));

        let denied = audit.acknowledge("pa_test", "dev_a", "pa", None);
        assert!(denied.is_err(), "PA 不能替用户确认自主权限");
        assert!(denied.unwrap_err().to_string().contains("only the user"));
    }

    let _ = store.close();
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn audit_record_carries_source_target_params_decision_and_result() {
    let dir = temp_dir("record");
    let mut store = PaStore::open(&dir).unwrap();
    {
        let mut audit = AuditLog::new(&mut store);
        audit
            .append(&json!({
                "actor": "pa",
                "action": "turn.stop",
                "decision": "deny",
                "sourceNode": "dev_a",
                "targetNode": "dev_b",
                "targetSessionId": "ses_x",
                "params": { "sessionId": "ses_x", "reason": "用户要求" },
                "result": { "state": "succeeded", "ok": true },
            }))
            .unwrap();
        let entries = audit
            .list(&AuditFilter {
                action: Some("turn.stop".to_string()),
                ..Default::default()
            })
            .unwrap();
        assert_eq!(entries.len(), 1);
        let entry = &entries[0];
        assert_eq!(entry["sourceNode"], json!("dev_a"));
        assert_eq!(entry["targetNode"], json!("dev_b"));
        assert_eq!(entry["targetSessionId"], json!("ses_x"));
        assert_eq!(entry["actor"], json!("pa"));
        assert_eq!(entry["decision"], json!("deny"));
        assert_eq!(entry["result"]["state"], json!("succeeded"));
        assert!(entry["paramsSummary"].as_str().unwrap().contains("ses_x"));
        assert_eq!(
            audit
                .list(&AuditFilter {
                    action: Some("turn.stop".to_string()),
                    actor: Some("user".to_string()),
                    ..Default::default()
                })
                .unwrap()
                .len(),
            0
        );
    }
    let _ = store.close();
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn audit_distinguishes_pa_and_user_decisions() {
    let dir = temp_dir("actors");
    let mut store = PaStore::open(&dir).unwrap();
    {
        let mut audit = AuditLog::new(&mut store);
        audit
            .append(&json!({ "actor": "pa", "action": "interaction.answer", "decision": "approve", "sourceNode": "dev_a" }))
            .unwrap();
        audit
            .append(&json!({ "actor": "user", "action": "interaction.answer", "decision": "deny", "sourceNode": "dev_b" }))
            .unwrap();
        let pa_entry = audit
            .list(&AuditFilter {
                action: Some("interaction.answer".to_string()),
                actor: Some("pa".to_string()),
                ..Default::default()
            })
            .unwrap();
        let user_entry = audit
            .list(&AuditFilter {
                action: Some("interaction.answer".to_string()),
                actor: Some("user".to_string()),
                ..Default::default()
            })
            .unwrap();
        assert_eq!(pa_entry[0]["decision"], json!("approve"));
        assert_eq!(user_entry[0]["decision"], json!("deny"));
        assert_ne!(pa_entry[0]["sourceNode"], user_entry[0]["sourceNode"]);
    }
    let _ = store.close();
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn audit_params_summary_redacts_secrets() {
    let dir = temp_dir("secrets");
    let mut store = PaStore::open(&dir).unwrap();
    {
        let mut audit = AuditLog::new(&mut store);
        audit
            .append(&json!({
                "actor": "pa",
                "action": "session.create",
                "decision": "dispatch",
                "sourceNode": "dev_a",
                "params": {
                    "agentInstanceId": "ai_demo",
                    "apiKey": "sk-live-secret",
                    "authorization": "Bearer top-secret-token",
                    "nested": { "password": "p@ss", "keep": "visible" },
                    "token": "pairing-token",
                },
                "result": { "state": "succeeded", "ok": true },
            }))
            .unwrap();
        let entries = audit
            .list(&AuditFilter {
                action: Some("session.create".to_string()),
                ..Default::default()
            })
            .unwrap();
        let summary = entries[0]["paramsSummary"].as_str().unwrap();
        assert!(!summary.contains("sk-live-secret"));
        assert!(!summary.contains("top-secret-token"));
        assert!(!summary.contains("pairing-token"));
        assert!(summary.contains("[redacted]"));
        assert!(summary.contains("visible"));

        let direct = summarize_for_audit(&json!({ "apiKey": "x", "keep": "y" }));
        assert!(!direct.contains('x'));
        assert!(direct.contains("keep"));
    }
    let _ = store.close();
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn audit_list_paginates_and_filters() {
    let dir = temp_dir("paging");
    let mut store = PaStore::open(&dir).unwrap();
    {
        let mut audit = AuditLog::new(&mut store);
        for index in 0..5 {
            audit
                .append(&json!({
                    "actor": "pa",
                    "action": "sessions.list",
                    "decision": "query",
                    "sourceNode": "dev_a",
                    "params": { "index": index },
                    "result": { "state": "succeeded", "ok": true },
                }))
                .unwrap();
        }
        let two = audit
            .list(&AuditFilter {
                limit: Some(2),
                ..Default::default()
            })
            .unwrap();
        assert_eq!(two.len(), 2);
        let offset = audit
            .list(&AuditFilter {
                limit: Some(2),
                offset: Some(2),
                ..Default::default()
            })
            .unwrap();
        assert_eq!(offset.len(), 2);
        assert_eq!(
            audit
                .list(&AuditFilter {
                    action: Some("sessions.list".to_string()),
                    ..Default::default()
                })
                .unwrap()
                .len(),
            5
        );
        assert_eq!(
            audit
                .list(&AuditFilter {
                    action: Some("none".to_string()),
                    ..Default::default()
                })
                .unwrap()
                .len(),
            0
        );
        assert_eq!(
            store
                .count_audit(None, Some("sessions.list"), None)
                .unwrap(),
            5
        );
    }
    let _ = store.close();
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn invalid_audit_entries_are_not_persisted() {
    let dir = temp_dir("invalid");
    let mut store = PaStore::open(&dir).unwrap();
    {
        let mut audit = AuditLog::new(&mut store);
        // 缺 action
        let no_action = audit.append(&json!({ "decision": "dispatch", "sourceNode": "dev_a" }));
        assert!(no_action.is_err());
        // 非法 decision
        let bad_decision = audit.append(&json!({
            "action": "x", "decision": "not-a-decision", "sourceNode": "dev_a"
        }));
        assert!(bad_decision.is_err());
        // 非法 actor
        let bad_actor = audit.append(&json!({
            "action": "x", "decision": "dispatch", "actor": "agent", "sourceNode": "dev_a"
        }));
        assert!(bad_actor.is_err());
        // sourceNode 不是 dev_ ID
        let bad_source = audit.append(&json!({
            "action": "x", "decision": "dispatch", "sourceNode": "ses_a"
        }));
        assert!(bad_source.is_err());
        assert_eq!(audit.list(&AuditFilter::default()).unwrap().len(), 0);
    }
    let _ = store.close();
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn summarize_truncates_long_strings_and_arrays() {
    let long = "a".repeat(200);
    let summary = summarize_for_audit(&json!({ "text": long }));
    let value: Value = serde_json::from_str(&summary).unwrap();
    let text = value["text"].as_str().unwrap();
    assert_eq!(text.chars().count(), 121, "120 字符 + 省略号");
    assert!(text.ends_with('…'));

    let items: Vec<Value> = (0..15).map(|index| json!(index)).collect();
    let summary = summarize_for_audit(&json!({ "items": items }));
    assert!(summary.contains("…(+5)"), "超出 maxArray 要标出剩余数量");
}
