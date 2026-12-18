//! S2-0104 / S2-RUST-001：用同一份 golden fixture 与 Node 参考实现对拍。
//!
//! fixture 在 `platform/fixtures/pa-golden/golden.json`，由 `tools/pa-golden.mjs` 生成；
//! Node 侧由 `test/pa/golden.test.mjs` 校验。两端 output 必须逐字段相等。
use serde_json::Value;
use std::path::PathBuf;

use pa_contract::{evaluate, format_hlc, parse_hlc, validate_pa_message, PaMessage};

fn fixture_path() -> PathBuf {
    // CARGO_MANIFEST_DIR = platform/core-rs/crates/pa-contract
    let mut path = PathBuf::from(env!("CARGO_MANIFEST_DIR"));
    path.pop(); // crates
    path.pop(); // core-rs
    path.pop(); // platform
    path.push("fixtures");
    path.push("pa-golden");
    path.push("golden.json");
    path
}

/// fixture 里的消息省略了 paId（属同一 profile），这里补上，与 Node 侧 golden.test.mjs 一致。
fn with_profile(entries: &[Value], profile_id: &str) -> Vec<Value> {
    entries
        .iter()
        .map(|entry| {
            let mut object = entry.as_object().cloned().unwrap_or_default();
            object.insert("paId".to_string(), Value::String(profile_id.to_string()));
            // 与 Node golden.test.mjs 的 toMessage 一致：createPaMessage 会补 schemaVersion/ts/origin。
            object
                .entry("schemaVersion".to_string())
                .or_insert_with(|| Value::from(1));
            object
                .entry("ts".to_string())
                .or_insert_with(|| Value::String("2026-01-01T00:00:00.000Z".to_string()));
            object
                .entry("origin".to_string())
                .or_insert_with(|| Value::String("local".to_string()));
            Value::Object(object)
        })
        .collect()
}

fn load_fixture() -> Value {
    let raw = std::fs::read_to_string(fixture_path()).expect("read golden fixture");
    serde_json::from_str(&raw).expect("parse golden fixture")
}

#[test]
fn hlc_roundtrip_and_order() {
    let a = format_hlc(1_700_000_000_000, 0, "dev_a").unwrap();
    assert_eq!(a, "001700000000000:000000:dev_a");
    let parsed = parse_hlc(&a).unwrap();
    assert_eq!(parsed.physical, 1_700_000_000_000);
    assert_eq!(parsed.counter, 0);
    assert_eq!(parsed.node, "dev_a");
    assert!(parse_hlc("bogus").is_err());
    assert!(format_hlc(1, 0, "bad:node").is_err());
}

#[test]
fn rejects_invalid_message() {
    let bad: PaMessage = serde_json::from_value(serde_json::json!({
        "id": "ses_wrong",
        "paId": "pa_00000000000000000000000000000001",
        "sourceNode": "dev_a",
        "role": "user",
        "content": "hi",
        "attachments": [],
        "replyTo": null,
        "seq": 1,
        "ts": "2026-01-01T00:00:00.000Z",
        "hlc": "001700000000000:000000:dev_a",
        "schemaVersion": 1
    }))
    .unwrap();
    assert!(!validate_pa_message(&bad).is_empty());
}

#[test]
fn matches_node_golden_scenarios() {
    let fixture = load_fixture();
    let scenarios = fixture["scenarios"].as_array().expect("scenarios array");
    assert!(!scenarios.is_empty());
    for scenario in scenarios {
        let name = scenario["name"].as_str().unwrap();
        let profile_id = fixture["profileId"].as_str().unwrap();
        let local = with_profile(scenario["local"].as_array().unwrap(), profile_id);
        let incoming = with_profile(scenario["incoming"].as_array().unwrap(), profile_id);
        let expect = &scenario["expect"];

        // 两种输入顺序必须得到同一结果（与 Node 侧同一条不变量）。
        let forward = evaluate(&local, &incoming);
        let reverse = evaluate(&incoming, &local);
        assert_eq!(
            forward["order"], reverse["order"],
            "{name}: order depends on input"
        );

        assert_eq!(&forward["order"], &expect["order"], "{name}: order");
        assert_eq!(&forward["view"], &expect["view"], "{name}: view");
        assert_eq!(&forward["added"], &expect["added"], "{name}: added");
        assert_eq!(
            &forward["duplicates"], &expect["duplicates"],
            "{name}: duplicates"
        );
        assert_eq!(
            &forward["nextCursor"], &expect["nextCursor"],
            "{name}: nextCursor"
        );
        assert_eq!(
            &forward["seqConflicts"], &expect["seqConflicts"],
            "{name}: seqConflicts"
        );
        assert_eq!(
            &forward["idConflicts"], &expect["idConflicts"],
            "{name}: idConflicts"
        );
        assert_eq!(&forward["orphans"], &expect["orphans"], "{name}: orphans");
        assert_eq!(
            &forward["rejectedIds"], &expect["rejectedIds"],
            "{name}: rejectedIds"
        );
    }
}
