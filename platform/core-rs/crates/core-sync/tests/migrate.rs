//! S2-0207 / S2-CON-003/004：迁移计划的跨端对拍。
//!
//! 期望值由 Node `planCanonicalMigration` 对同一份输入实际算出并抄回。
//! 迁移结果是迁移后数据的身份（ID/HLC/游标），两端算得不一样就等于同一批消息被拆成两份，
//! 所以这里逐字段钉死，而不是只断言「结构合理」。
use core_sync::migrate::{legacy_id_to_message_id, plan_canonical_migration, MigrationOptions};
use serde_json::{json, Value};

fn conflict_records() -> Vec<Value> {
    vec![
        json!({"id":"local-1","profileId":"pa_x","text":"hello","createdAt":"2023-11-14T22:13:20.000Z"}),
        json!({"id":"local-2","author":"dev_a","text":"earlier","lamport":5}),
        json!({"id":"local-3","author":"dev_a","text":"regress","ts":"2023-11-14T22:13:19.000Z"}),
        json!({"id":"local-1","profileId":"pa_x","text":"conflict-text","createdAt":"2023-11-14T22:13:20.000Z"}),
        json!({"id":"local-9","author":"dev_a","text":"same-seq","lamport":5}),
        json!({"id":"local-10","author":"dev_a","text":"dangling","lamport":9,"replyTo":"pm_nope"}),
        json!("not-an-object"),
    ]
}

#[test]
fn plan_matches_node_counts_and_cursor() {
    let plan = plan_canonical_migration(
        &conflict_records(),
        MigrationOptions {
            pa_id: Some("pa_x"),
            ..Default::default()
        },
    );
    assert_eq!(plan.counts.input, 7);
    assert_eq!(plan.counts.accepted, 5);
    assert_eq!(plan.counts.rejected, 1);
    assert_eq!(plan.counts.duplicates, 1);
    assert_eq!(
        plan.cursor.as_deref(),
        Some("001700000000000:000001:dev_legacy_import")
    );
    assert_eq!(plan.pa_id.as_deref(), Some("pa_x"));
    assert_eq!(plan.warnings.len(), 2);
    assert!(!plan.ok, "含坏记录时 ok 必须为 false");
}

#[test]
fn plan_matches_node_message_order_and_ids() {
    let plan = plan_canonical_migration(
        &conflict_records(),
        MigrationOptions {
            pa_id: Some("pa_x"),
            ..Default::default()
        },
    );
    let ids: Vec<&str> = plan
        .messages
        .iter()
        .map(|m| m.get("id").and_then(Value::as_str).unwrap())
        .collect();
    assert_eq!(
        ids,
        vec![
            "pm_17172ba61ad1b9560000000000000000",
            "pm_18172d39a0bd83c10000000000000000",
            "pm_1e1736abc44442430000000000000000",
            "pm_e9775519fc8885b80000000000000000",
            "pm_9eb5ce0d654baac30000000000000000",
        ]
    );
    let hlcs: Vec<&str> = plan
        .messages
        .iter()
        .map(|m| m.get("hlc").and_then(Value::as_str).unwrap())
        .collect();
    assert_eq!(
        hlcs,
        vec![
            "000000000000005:000000:dev_a",
            "001699999999000:000000:dev_a",
            "001699999999000:000001:dev_a",
            "001699999999000:000002:dev_a",
            "001700000000000:000001:dev_legacy_import",
        ]
    );
}

#[test]
fn plan_reports_conflicts_like_node() {
    let plan = plan_canonical_migration(
        &conflict_records(),
        MigrationOptions {
            pa_id: Some("pa_x"),
            ..Default::default()
        },
    );
    assert_eq!(plan.id_conflicts.len(), 1);
    assert_eq!(
        plan.id_conflicts[0].id,
        "pm_9eb5ce0d654baac30000000000000000"
    );
    assert_eq!(plan.id_conflicts[0].dropped, Some(0));

    assert_eq!(plan.seq_conflicts.len(), 1);
    assert_eq!(plan.seq_conflicts[0].source_node, "dev_a");
    assert_eq!(plan.seq_conflicts[0].seq, 1);
    assert_eq!(plan.seq_conflicts[0].ids.len(), 4);

    assert_eq!(plan.orphans.len(), 1);
    assert_eq!(
        plan.orphans[0].get("replyTo").and_then(Value::as_str),
        Some("pm_nope")
    );

    assert_eq!(plan.rejected.len(), 1);
    assert_eq!(plan.rejected[0].index, 6);
    assert_eq!(plan.rejected[0].reason, "not an object");
}

#[test]
fn plan_rejects_multiple_pa_sessions() {
    let records = vec![
        json!({"id":"a1","paId":"pa_one","sourceNode":"dev_a","hlc":"0001.0.dev_a","seq":1,"role":"user","content":"x"}),
        json!({"id":"a2","paId":"pa_two","sourceNode":"dev_a","hlc":"0002.0.dev_a","seq":2,"role":"user","content":"y"}),
    ];
    let plan = plan_canonical_migration(&records, MigrationOptions::default());
    assert!(!plan.ok);
    assert!(
        plan.errors.iter().any(|e| e.contains("PA sessions")),
        "跨多个 PA 会话必须报错：{:?}",
        plan.errors
    );
}

// canonical 只允许一个 PA 会话。没有显式 paId、旧数据又不含唯一会话时，
// 必须报错而不是静默产出无主数据（Node 此处会落到 undefined 的默认会话 id）。
#[test]
fn plan_errors_when_no_session_can_be_resolved() {
    let records = vec![json!({"id":"b1","author":"dev_a","text":"x","lamport":1})];
    let plan = plan_canonical_migration(&records, MigrationOptions::default());
    assert!(!plan.ok, "无会话可落时必须失败");
    assert!(!plan.errors.is_empty());
}

#[test]
fn legacy_id_mapping_is_stable_across_calls() {
    let first = legacy_id_to_message_id("local-1", "dev_a").unwrap();
    let second = legacy_id_to_message_id("local-1", "dev_a").unwrap();
    assert_eq!(first, second);
    assert_eq!(first, "pm_16172a1394e5eeeb0000000000000000");
}

// OCR 2026-12-16：`parse_hlc_value` 曾用 '.' 分割 HLC，而 canonical HLC 是冒号分隔
// `PPPPPPPPPPPPPPP:CCCCCC:node`。HLC 解析失败会静默回退到 lamport/ts，于是这种
// 「真带 hlc 的 canonical 记录」被算错物理时间且测试没发现（Api们用例都没走 hlc 分支）。
// 期望值由 Node planCanonicalMigration 对同一份输入算出并抄回。
#[test]
fn plan_parses_canonical_colon_separated_hlc() {
    let records = vec![
        json!({"id":"local-a","paId":"pa_h","sourceNode":"dev_a","hlc":"001700000000000:000000:dev_a","seq":1,"role":"user","content":"a"}),
        json!({"id":"local-b","paId":"pa_h","sourceNode":"dev_a","hlc":"001700000000001:000000:dev_a","seq":2,"role":"user","content":"b"}),
    ];
    let plan = plan_canonical_migration(
        &records,
        MigrationOptions {
            pa_id: Some("pa_h"),
            ..Default::default()
        },
    );
    let hlcs: Vec<&str> = plan
        .messages
        .iter()
        .map(|m| m.get("hlc").and_then(Value::as_str).unwrap())
        .collect();
    assert_eq!(
        hlcs,
        vec![
            "001700000000000:000000:dev_a",
            "001700000000001:000000:dev_a",
        ],
        "赋号必须沿用冒号 HLC 的物理时间"
    );
    assert_eq!(plan.cursor.as_deref(), Some("001700000000001:000000:dev_a"));
}
