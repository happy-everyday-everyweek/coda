//! 同步游标原语（S2-0201 / S2-SYNC）：与 Node `sync/cursors.mjs` 对拍。
//!
//! 覆盖补齐的四个函数：`create_sync_cursor` / `advance_cursor` / `parse_cursor` /
//! `can_resume_from`。`advance`/`parse`/`canResume` 的语义直接调真实 Node 实现比对。
use std::path::{Path, PathBuf};
use std::process::Command;

use core_sync::{
    advance_cursor, can_resume_from, create_sync_cursor, parse_cursor, CursorError,
    CURSOR_SCHEMA_VERSION,
};
use serde_json::{json, Value};

fn repo_root() -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../../..")
        .canonicalize()
        .expect("repo root")
}

fn node_available() -> bool {
    Command::new("node")
        .arg("--version")
        .output()
        .map(|output| output.status.success())
        .unwrap_or(false)
}

fn run_node(body: &str) -> String {
    let cursors_url = repo_root().join("platform/sync/cursors.mjs");
    let script = format!(
        "import {{ createSyncCursor, advanceCursor, parseCursor, canResumeFrom }} from {url:?};\n\
         {body}\n",
        url = format!("file://{}", cursors_url.display()),
    );
    let output = Command::new("node")
        .args(["--input-type=module", "-e", &script])
        .output()
        .expect("run node");
    assert!(
        output.status.success(),
        "node failed: {}\n{}",
        String::from_utf8_lossy(&output.stderr),
        String::from_utf8_lossy(&output.stdout)
    );
    String::from_utf8_lossy(&output.stdout).to_string()
}

#[test]
fn create_cursor_has_expected_shape() {
    let cursor = create_sync_cursor("dev_peer", "ops", "2026-01-01T00:00:00.000Z").unwrap();
    assert_eq!(cursor["schemaVersion"], json!(CURSOR_SCHEMA_VERSION));
    let id = cursor["id"].as_str().unwrap();
    assert!(id.starts_with("cur_"), "id 前缀");
    assert_eq!(
        id.trim_start_matches("cur_").len(),
        32,
        "id 为 32 位十六进制"
    );
    assert_eq!(cursor["peerId"], json!("dev_peer"));
    assert_eq!(cursor["stream"], json!("ops"));
    assert_eq!(cursor["remoteSeq"], json!(0));
    assert_eq!(cursor["ackSeq"], json!(0));
    assert_eq!(cursor["snapshotVersion"], json!(0));
    assert_eq!(cursor["updatedAt"], json!("2026-01-01T00:00:00.000Z"));
    assert_eq!(cursor["lastError"], Value::Null);

    // 空 peerId 必须报 PEER_REQUIRED。
    assert_eq!(
        create_sync_cursor("", "ops", "2026-01-01T00:00:00.000Z"),
        Err(CursorError::PeerRequired)
    );
}

#[test]
fn advance_reports_gap_skips_duplicates_and_advances_in_order() {
    let mut cursor = create_sync_cursor("dev_peer", "ops", "2026-01-01T00:00:00.000Z").unwrap();

    // 跳号：不前进，报告 gap=2 与期望 1。
    let gap = advance_cursor(&mut cursor, 3, "t1").unwrap();
    assert!(!gap.advanced && !gap.skipped);
    assert_eq!(gap.gap, 2);
    assert_eq!(gap.expected, Some(1));

    // 顺序前进。
    for seq in 1..=3 {
        let outcome = advance_cursor(&mut cursor, seq, "t2").unwrap();
        assert!(outcome.advanced, "seq {seq} 应前进");
    }
    assert_eq!(cursor["remoteSeq"], json!(3));

    // 重复（seq <= remoteSeq）：跳过，不改。
    let dup = advance_cursor(&mut cursor, 2, "t3").unwrap();
    assert!(!dup.advanced && dup.skipped);
    assert_eq!(dup.gap, 0);
    assert_eq!(cursor["remoteSeq"], json!(3));

    // 非法 seq。
    assert_eq!(
        advance_cursor(&mut cursor, 0, "t4"),
        Err(CursorError::InvalidSeq)
    );
}

#[test]
fn parse_validates_schema_and_required_fields() {
    let cursor = create_sync_cursor("dev_peer", "ops", "2026-01-01T00:00:00.000Z").unwrap();
    // 对象直接解析。
    let parsed = parse_cursor(&cursor).unwrap();
    assert_eq!(parsed["peerId"], json!("dev_peer"));
    // JSON 字符串解析。
    let text = serde_json::to_string(&cursor).unwrap();
    let parsed2 = parse_cursor(&Value::String(text)).unwrap();
    assert_eq!(parsed2["remoteSeq"], json!(0));

    // 非对象。
    assert_eq!(parse_cursor(&json!([1, 2])), Err(CursorError::ParseFailed));
    // 非法 JSON 字符串。
    assert_eq!(
        parse_cursor(&Value::String("{not json".to_string())),
        Err(CursorError::ParseFailed)
    );
    // schema 版本不符。
    assert_eq!(
        parse_cursor(&json!({ "schemaVersion": 999, "peerId": "x", "remoteSeq": 0 })),
        Err(CursorError::SchemaMismatch)
    );
    // 缺 peerId。
    assert_eq!(
        parse_cursor(&json!({ "schemaVersion": 1, "remoteSeq": 0 })),
        Err(CursorError::Invalid)
    );
    // remoteSeq 为负。
    assert_eq!(
        parse_cursor(&json!({ "schemaVersion": 1, "peerId": "x", "remoteSeq": -1 })),
        Err(CursorError::Invalid)
    );
}

#[test]
fn can_resume_from_checks_earliest_retained() {
    let cursor = create_sync_cursor("dev_peer", "ops", "2026-01-01T00:00:00.000Z").unwrap();
    // remoteSeq=0 -> 下一期望序号=1
    assert!(can_resume_from(Some(&cursor), 1));
    assert!(!can_resume_from(Some(&cursor), 2));
    // 没有游标一律 false。
    assert!(!can_resume_from(None, 1));
}

#[test]
fn advance_and_can_resume_match_node() {
    if !node_available() {
        eprintln!("skip: node 不可用");
        return;
    }
    // Node：对同一串序列算 advance 结果与 canResumeFrom。
    let out = run_node(
        r#"
const cursor = createSyncCursor({ peerId: "dev_peer" });
const seqs = [3, 1, 2, 3, 2];
const results = seqs.map((seq) => {
  const r = advanceCursor(cursor, seq);
  return { advanced: r.advanced, skipped: r.skipped, gap: r.gap, expected: r.expected ?? null, remoteSeq: cursor.remoteSeq };
});
const canResume = [1, 2, 3, 4].map((earliest) => canResumeFrom(cursor, earliest));
console.log(JSON.stringify({ results, canResume }));
"#,
    );
    let node: Value = serde_json::from_str(out.trim()).unwrap();

    let mut cursor = create_sync_cursor("dev_peer", "ops", "2026-01-01T00:00:00.000Z").unwrap();
    let seqs = [3, 1, 2, 3, 2];
    let rust_results: Vec<Value> = seqs
        .iter()
        .map(|seq| {
            let outcome = advance_cursor(&mut cursor, *seq, "t").unwrap();
            json!({
                "advanced": outcome.advanced,
                "skipped": outcome.skipped,
                "gap": outcome.gap,
                "expected": outcome.expected,
                "remoteSeq": cursor["remoteSeq"],
            })
        })
        .collect();
    assert_eq!(
        Value::Array(rust_results),
        node["results"],
        "advance 结果必须与 Node 一致"
    );

    let rust_can: Vec<bool> = [1, 2, 3, 4]
        .iter()
        .map(|earliest| can_resume_from(Some(&cursor), *earliest))
        .collect();
    let rust_can_json = serde_json::to_value(rust_can).unwrap();
    assert_eq!(
        rust_can_json, node["canResume"],
        "canResumeFrom 必须与 Node 一致"
    );
}
