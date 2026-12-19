//! S2-0104 / S2-RUST-001：事件、命令、收据、游标的跨端对拍。
//!
//! fixture 在 `platform/fixtures/contract-golden/golden.json`，由 `tools/contract-golden.mjs`
//! 从 Node 参考实现生成；Node 侧由 `test/contracts/golden-contracts.test.mjs` 校验。
//! 两端输出必须逐字段相等，任何一侧漂移都要先改 contracts + fixtures。
use serde_json::Value;
use std::path::PathBuf;

use core_domain::{
    advance_cursor, assert_command_transition, assert_receipt_transition, can_resume_from,
    parse_cursor, to_android_receipt_state, to_canonical_receipt_state, validate_event,
    validate_session, CursorError, SESSION_STATES,
};

fn fixture_path() -> PathBuf {
    // CARGO_MANIFEST_DIR = platform/core-rs/crates/core-domain
    let mut path = PathBuf::from(env!("CARGO_MANIFEST_DIR"));
    path.pop(); // crates
    path.pop(); // core-rs
    path.pop(); // platform
    path.push("fixtures");
    path.push("contract-golden");
    path.push("golden.json");
    path
}

fn load_fixture() -> Value {
    let raw = std::fs::read_to_string(fixture_path()).expect("read contract golden fixture");
    serde_json::from_str(&raw).expect("parse contract golden fixture")
}

fn cases(fixture: &Value, section: &str) -> Vec<Value> {
    fixture[section]["cases"]
        .as_array()
        .or_else(|| fixture[section]["advance"].as_array())
        .or_else(|| fixture[section]["parse"].as_array())
        .unwrap_or_else(|| panic!("fixture section {section} has no cases"))
        .clone()
}

#[test]
fn event_vectors_match_node() {
    let fixture = load_fixture();
    for case in cases(&fixture, "events") {
        let name = case["name"].as_str().unwrap();
        let expected: Vec<String> = case["errors"]
            .as_array()
            .unwrap()
            .iter()
            .map(|value| value.as_str().unwrap().to_string())
            .collect();
        assert_eq!(validate_event(&case["event"]), expected, "case {name}");
    }
}

// S2-0209 / S2-RUST-001：会话校验向量，补齐六类覆盖里缺的「会话」。
#[test]
fn session_vectors_match_node() {
    let fixture = load_fixture();
    let states: Vec<String> = fixture["sessions"]["states"]
        .as_array()
        .unwrap()
        .iter()
        .map(|v| v.as_str().unwrap().to_string())
        .collect();
    assert_eq!(
        SESSION_STATES
            .iter()
            .map(|s| s.to_string())
            .collect::<Vec<_>>(),
        states,
        "会话状态枚举必须与 Node 一致"
    );
    for case in cases(&fixture, "sessions") {
        let name = case["name"].as_str().unwrap();
        let expected: Vec<String> = case["errors"]
            .as_array()
            .unwrap()
            .iter()
            .map(|value| value.as_str().unwrap().to_string())
            .collect();
        assert_eq!(validate_session(&case["session"]), expected, "case {name}");
    }
}

#[test]
fn command_state_machine_matches_node() {
    let fixture = load_fixture();
    for item in fixture["commands"]["transitions"].as_array().unwrap() {
        let from = item["from"].as_str().unwrap();
        let to = item["to"].as_str().unwrap();
        let result = assert_command_transition(from, to);
        let ok = item["ok"].as_bool().unwrap();
        assert_eq!(result.is_ok(), ok, "{from} → {to}");
        if !ok {
            assert_eq!(
                result.unwrap_err(),
                item["error"].as_str().unwrap(),
                "{from} → {to} 的拒绝原因必须与 Node 逐字一致"
            );
        }
    }
}

#[test]
fn receipt_mapping_matches_node() {
    let fixture = load_fixture();
    for pair in fixture["receipts"]["pairs"].as_array().unwrap() {
        let from = pair["from"].as_str().unwrap();
        let input = pair["input"].as_str().unwrap();
        let expect = pair["expect"].as_str().map(str::to_string);
        let actual = if from == "android" {
            to_canonical_receipt_state(Some(input))
        } else {
            to_android_receipt_state(Some(input))
        };
        assert_eq!(actual, expect, "{from} {input}");
    }
    for item in fixture["receipts"]["unknown"].as_array().unwrap() {
        let input = item["input"].as_str();
        let expect = item["canonical"].as_str().map(str::to_string);
        assert_eq!(to_canonical_receipt_state(input), expect, "{:?}", input);
    }
    for item in fixture["receipts"]["transitions"].as_array().unwrap() {
        let from = item["from"].as_str().unwrap();
        let to = item["to"].as_str().unwrap();
        let result = assert_receipt_transition(from, to);
        assert_eq!(
            result.is_ok(),
            item["ok"].as_bool().unwrap(),
            "{from} → {to}"
        );
        if let Err(message) = result {
            assert_eq!(message, item["error"].as_str().unwrap(), "{from} → {to}");
        }
    }
}

#[test]
fn cursor_vectors_match_node() {
    let fixture = load_fixture();
    for item in fixture["cursors"]["advance"].as_array().unwrap() {
        let name = item["name"].as_str().unwrap();
        let remote_seq = item["remoteSeq"].as_i64().unwrap();
        let seq = item["seq"].as_i64().unwrap();
        let result = advance_cursor(remote_seq, seq);
        if let Some(error) = item["error"].as_object() {
            let code = error["code"].as_str().unwrap();
            assert_eq!(result.unwrap_err().code(), code, "case {name}");
            continue;
        }
        let outcome = result.unwrap_or_else(|error| panic!("case {name}: unexpected {:?}", error));
        let expected = &item["outcome"];
        assert_eq!(
            outcome.advanced,
            expected["advanced"].as_bool().unwrap(),
            "case {name}"
        );
        assert_eq!(
            outcome.skipped,
            expected["skipped"].as_bool().unwrap(),
            "case {name}"
        );
        assert_eq!(
            outcome.gap,
            expected["gap"].as_i64().unwrap(),
            "case {name}"
        );
        assert_eq!(
            outcome.expected,
            expected["expected"].as_i64(),
            "case {name}: expected 字段"
        );
        assert_eq!(
            outcome.remote_seq,
            expected["remoteSeq"].as_i64().unwrap(),
            "case {name}"
        );
        assert_eq!(
            can_resume_from(outcome.remote_seq, 1),
            item["resumable"].as_bool().unwrap(),
            "case {name}: 可续传判定"
        );
    }
    for item in fixture["cursors"]["parse"].as_array().unwrap() {
        let name = item["name"].as_str().unwrap();
        let json = item["json"].as_str().unwrap();
        let result = parse_cursor(json);
        if item["ok"].as_bool().unwrap() {
            assert_eq!(
                result.unwrap().remote_seq,
                item["remoteSeq"].as_i64().unwrap(),
                "case {name}"
            );
        } else {
            let code = item["code"].as_str().unwrap();
            let expected = match code {
                "CURSOR_PARSE_FAILED" => CursorError::ParseFailed,
                "CURSOR_SCHEMA_MISMATCH" => CursorError::SchemaMismatch,
                "CURSOR_INVALID" => CursorError::Invalid,
                other => panic!("case {name}: unknown code {other}"),
            };
            assert_eq!(result.unwrap_err(), expected, "case {name}");
        }
    }
}
