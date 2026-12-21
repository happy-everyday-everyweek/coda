//! S2-0201 / S2-RUST-001：PA 同步确定性原语的跨端对拍。
//!
//! fixture 在 `platform/fixtures/contract-golden/golden.json` 的 `sync` 段，
//! 由 `tools/contract-golden.mjs` 从 Node 参考实现 `sync/cursors.mjs` 生成；
//! Node 侧由 `test/contracts/golden-contracts.test.mjs` 校验。
//! 两端输出必须逐字段相等，任何一侧漂移都要先改 contracts + fixtures。
use serde_json::Value;
use std::path::PathBuf;

use core_sync::{
    acknowledge_cursor, content_hash, merge_cursors, merge_pa_log, next_expected_seq, order_ops,
    pa_order_key, serialize_cursor, sort_pa_messages, stable_stringify, CursorError, LamportClock,
};

fn fixture_path() -> PathBuf {
    // CARGO_MANIFEST_DIR = platform/core-rs/crates/core-sync
    let mut path = PathBuf::from(env!("CARGO_MANIFEST_DIR"));
    path.pop(); // crates
    path.pop(); // core-rs
    path.pop(); // platform
    path.push("fixtures");
    path.push("contract-golden");
    path.push("golden.json");
    path
}

fn load_sync() -> Value {
    let raw = std::fs::read_to_string(fixture_path()).expect("read contract golden fixture");
    let fixture: Value = serde_json::from_str(&raw).expect("parse contract golden fixture");
    fixture["sync"].clone()
}

#[test]
fn stable_stringify_matches_node() {
    let sync = load_sync();
    for case in sync["stable"].as_array().unwrap() {
        let name = case["name"].as_str().unwrap();
        let expected = case["out"].as_str().unwrap();
        assert_eq!(stable_stringify(&case["value"]), expected, "case {name}");
    }
}

#[test]
fn content_hash_matches_node() {
    let sync = load_sync();
    for case in sync["hash"].as_array().unwrap() {
        let name = case["name"].as_str().unwrap();
        let expected = case["out"].as_str().unwrap();
        assert_eq!(content_hash(&case["value"]), expected, "case {name}");
    }
}

#[test]
fn pa_order_key_matches_node() {
    let sync = load_sync();
    for case in sync["orderKey"].as_array().unwrap() {
        let name = case["name"].as_str().unwrap();
        let expected = case["out"].as_str().unwrap();
        assert_eq!(pa_order_key(&case["message"]), expected, "case {name}");
    }
}

#[test]
fn sort_pa_messages_matches_node() {
    let sync = load_sync();
    for case in sync["sort"].as_array().unwrap() {
        let name = case["name"].as_str().unwrap();
        let messages = case["messages"].as_array().unwrap();
        let expected: Vec<&str> = case["out"]
            .as_array()
            .unwrap()
            .iter()
            .map(|value| value.as_str().unwrap())
            .collect();
        let sorted = sort_pa_messages(messages);
        let actual: Vec<&str> = sorted
            .iter()
            .map(|message| message["id"].as_str().unwrap())
            .collect();
        assert_eq!(actual, expected, "case {name}");
    }
}

#[test]
fn merge_pa_log_matches_node() {
    let sync = load_sync();
    for case in sync["mergeLog"].as_array().unwrap() {
        let name = case["name"].as_str().unwrap();
        let local = case["local"].as_array().unwrap();
        let remote = case["remote"].as_array().unwrap();
        let expected = &case["out"];
        let merged = merge_pa_log(local, remote);
        assert_eq!(
            merged.len(),
            expected.as_array().unwrap().len(),
            "case {name}"
        );
        for (actual, want) in merged.iter().zip(expected.as_array().unwrap()) {
            assert_eq!(actual["id"], want["id"], "case {name} id");
            assert_eq!(actual["conflict"], want["conflict"], "case {name} conflict");
            let actual_alt = actual["alternateHash"].as_str();
            let want_alt = want["alternateHash"].as_str();
            assert_eq!(actual_alt, want_alt, "case {name} alternateHash");
        }
    }
}

#[test]
fn order_ops_matches_node() {
    let sync = load_sync();
    for case in sync["orderOps"].as_array().unwrap() {
        let name = case["name"].as_str().unwrap();
        let ops = case["ops"].as_array().unwrap();
        let expected: Vec<i64> = case["out"]
            .as_array()
            .unwrap()
            .iter()
            .map(|value| value.as_i64().unwrap())
            .collect();
        let sorted = order_ops(ops);
        let actual: Vec<i64> = sorted
            .iter()
            .map(|op| op["seq"].as_i64().unwrap())
            .collect();
        assert_eq!(actual, expected, "case {name}");
    }
}

#[test]
fn merge_cursors_matches_node() {
    let sync = load_sync();
    for case in sync["mergeCursors"].as_array().unwrap() {
        let name = case["name"].as_str().unwrap();
        let a = &case["a"];
        let b = &case["b"];
        let result = merge_cursors(a, b);
        match &case["error"] {
            Value::Null => {
                let merged = result.expect("expected ok");
                let expected = &case["out"];
                assert_eq!(merged["peerId"], expected["peerId"], "case {name} peerId");
                assert_eq!(merged["stream"], expected["stream"], "case {name} stream");
                assert_eq!(
                    merged["remoteSeq"], expected["remoteSeq"],
                    "case {name} remoteSeq"
                );
                assert_eq!(merged["ackSeq"], expected["ackSeq"], "case {name} ackSeq");
                assert_eq!(
                    merged["snapshotVersion"], expected["snapshotVersion"],
                    "case {name} snapshotVersion"
                );
            }
            _ => {
                let err = result.expect_err("expected error");
                assert_eq!(
                    err.code(),
                    case["error"]["code"].as_str().unwrap(),
                    "case {name}"
                );
            }
        }
    }
}

#[test]
fn lamport_clock_matches_node() {
    let sync = load_sync();
    for case in sync["lamport"].as_array().unwrap() {
        let name = case["name"].as_str().unwrap();
        let initial = case["initial"].as_i64().unwrap();
        let mut clock = LamportClock::new(initial);
        let expected: &Value = &case["out"];
        for (actual, want) in expected.as_array().unwrap().iter().enumerate() {
            let method = want["method"].as_str().unwrap();
            let value = match method {
                "tick" => clock.tick(),
                "observe" => clock.observe(want["arg"].as_i64().unwrap()),
                other => panic!("unknown method {other}"),
            };
            assert_eq!(
                value,
                want["value"].as_i64().unwrap(),
                "case {name} step {actual}"
            );
        }
        assert_eq!(
            clock.value(),
            case["final"].as_i64().unwrap(),
            "case {name} final"
        );
    }
}

#[test]
fn next_expected_seq_matches_node() {
    let sync = load_sync();
    for case in sync["nextExpected"].as_array().unwrap() {
        let name = case["name"].as_str().unwrap();
        let remote = case["remoteSeq"].as_i64();
        let cursor = remote.map(|seq| serde_json::json!({ "remoteSeq": seq }));
        let expected = case["out"].as_i64().unwrap();
        assert_eq!(next_expected_seq(cursor.as_ref()), expected, "case {name}");
    }
}

#[test]
fn acknowledge_cursor_matches_node() {
    let sync = load_sync();
    for case in sync["ack"].as_array().unwrap() {
        let name = case["name"].as_str().unwrap();
        let ack = case["ackSeq"].as_i64().unwrap();
        let mut cursor = serde_json::json!({ "ackSeq": case["before"].as_i64().unwrap() });
        let result = acknowledge_cursor(&mut cursor, ack).expect("ack should be valid");
        assert_eq!(result, case["out"].as_i64().unwrap(), "case {name}");
    }
}

#[test]
fn serialize_cursor_matches_node() {
    let sync = load_sync();
    for case in sync["serialize"].as_array().unwrap() {
        let name = case["name"].as_str().unwrap();
        // fixture 只记录期望输出串；这里用固定形状的游标重建并比对完整串。
        // 期望串由 Node 用 makeFixedCursor 生成，键顺序与插入序一致。
        let expected = case["out"].as_str().unwrap();
        // 重建与生成器 makeFixedCursor 相同形状的游标。
        let peer = if name == "zero" { "peer_2" } else { "peer_1" };
        let remote = if name == "zero" { 0 } else { 4 };
        let cursor = serde_json::json!({
            "schemaVersion": 1,
            "id": "cur_fixture",
            "peerId": peer,
            "stream": "ops",
            "remoteSeq": remote,
            "ackSeq": 0,
            "snapshotVersion": 0,
            "updatedAt": "2023-11-14T22:13:20.000Z",
            "lastError": null,
        });
        assert_eq!(serialize_cursor(&cursor), expected, "case {name}");
    }
}

#[test]
fn cursor_error_codes_match_node() {
    // 与 Node CursorError.code 同名，供 fixture 逐字比对。
    assert_eq!(CursorError::Mismatch.code(), "CURSOR_MISMATCH");
    assert_eq!(CursorError::InvalidSeq.code(), "INVALID_SEQ");
}
