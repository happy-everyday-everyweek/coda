//! PA 合并辅助函数（S2-0104 / S2-PA）：`find_seq_gaps` / `resolve_reply_relations` /
//! `cursor_at`，以及与 Node `pa/merge.mjs` 的对拍（含 `mergePaMessages` 的 `gaps` 字段）。
use std::path::{Path, PathBuf};
use std::process::Command;

use pa_contract::{cursor_at, evaluate, find_seq_gaps, merge_pa_messages, resolve_reply_relations};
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
    let url = repo_root().join("platform/pa/merge.mjs");
    let script = format!(
        "import {{ findSeqGaps, resolveReplyRelations, cursorAt, mergePaMessages }} from {url:?};\n\
         {body}\n",
        url = format!("file://{}", url.display()),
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

fn msg(id: &str, source: &str, seq: i64, hlc: &str, reply_to: Option<&str>) -> Value {
    json!({
        "id": id,
        "paId": "pa_x",
        "sourceNode": source,
        "role": "assistant",
        "content": "c",
        "attachments": [],
        "replyTo": reply_to,
        "seq": seq,
        "hlc": hlc,
        "ts": "2026-01-01T00:00:00.000Z",
        "schemaVersion": 1,
    })
}

fn sample_messages() -> Vec<Value> {
    vec![
        msg("pm_a1", "dev_a", 1, "001700000001000:000000:dev_a", None),
        msg(
            "pm_a2",
            "dev_a",
            2,
            "001700000002000:000000:dev_a",
            Some("pm_a9"),
        ),
        msg(
            "pm_a4",
            "dev_a",
            4,
            "001700000004000:000000:dev_a",
            Some("pm_a1"),
        ),
        msg("pm_a7", "dev_a", 7, "001700000007000:000000:dev_a", None),
        msg("pm_b1", "dev_b", 1, "001700000001500:000000:dev_b", None),
        msg(
            "pm_b2",
            "dev_b",
            2,
            "001700000002500:000000:dev_b",
            Some("pm_a1"),
        ),
    ]
}

#[test]
fn find_seq_gaps_reports_missing_per_source_node() {
    let gaps = find_seq_gaps(&sample_messages(), 100);
    assert_eq!(gaps.len(), 1, "只有 dev_a 有缺口");
    let gap = &gaps[0];
    assert_eq!(gap["sourceNode"], json!("dev_a"));
    assert_eq!(gap["from"], json!(1));
    assert_eq!(gap["to"], json!(7));
    assert_eq!(gap["count"], json!(3));
    assert_eq!(gap["missing"], json!([3, 5, 6]));
    assert_eq!(gap["truncated"], json!(false));
}

#[test]
fn find_seq_gaps_honors_limit_and_truncation() {
    let gaps = find_seq_gaps(&sample_messages(), 1);
    let gap = &gaps[0];
    assert_eq!(gap["missing"], json!([3]), "limit 截断 missing 列表");
    assert_eq!(gap["count"], json!(3), "count 仍是完整缺口数");
    assert_eq!(gap["truncated"], json!(true));
}

#[test]
fn resolve_reply_relations_marks_resolved_and_missing() {
    let relations = resolve_reply_relations(&sample_messages());
    assert_eq!(relations.len(), 6);
    // 无 replyTo -> replyTo null、resolved null。
    assert_eq!(
        relations[0],
        json!({"id": "pm_a1", "replyTo": null, "resolved": null})
    );
    // replyTo 指向不存在消息 -> resolved false。
    assert_eq!(
        relations[1],
        json!({"id": "pm_a2", "replyTo": "pm_a9", "resolved": false})
    );
    // replyTo 指向存在消息 -> resolved true。
    assert_eq!(
        relations[2],
        json!({"id": "pm_a4", "replyTo": "pm_a1", "resolved": true})
    );
    assert_eq!(
        relations[5],
        json!({"id": "pm_b2", "replyTo": "pm_a1", "resolved": true})
    );
}

#[test]
fn cursor_at_returns_max_hlc_and_none_for_empty() {
    let messages = sample_messages();
    assert_eq!(
        cursor_at(&messages),
        Some("001700000007000:000000:dev_a".to_string())
    );
    assert_eq!(cursor_at(&[]), None);
}

#[test]
fn merge_outcome_and_evaluate_include_gaps() {
    let messages = sample_messages();
    let outcome = merge_pa_messages(&[], &messages);
    assert_eq!(outcome.gaps.len(), 1, "MergeOutcome 应带 gaps");
    assert_eq!(outcome.gaps[0]["sourceNode"], json!("dev_a"));
    assert_eq!(outcome.gaps[0]["count"], json!(3));

    let view = evaluate(&[], &messages);
    assert_eq!(view["gaps"], json!(outcome.gaps), "evaluate 应暴露 gaps");
}

#[test]
fn merge_helpers_match_node() {
    if !node_available() {
        eprintln!("skip: node 不可用");
        return;
    }
    let messages = sample_messages();
    let messages_json = serde_json::to_string(&messages).unwrap();
    let out = run_node(&format!(
        r#"
const messages = {messages_json};
const gaps = findSeqGaps(messages, 100);
const gapsLimited = findSeqGaps(messages, {{ limit: 1 }});
const relations = resolveReplyRelations(messages);
const cursor = cursorAt(messages);
const empty = cursorAt([]);
const merged = mergePaMessages({{ local: [], incoming: messages }});
console.log(JSON.stringify({{ gaps, gapsLimited, relations, cursor, empty, mergeGaps: merged.gaps }}));
"#
    ));
    let node: Value = serde_json::from_str(out.trim()).unwrap();

    assert_eq!(
        serde_json::to_value(find_seq_gaps(&messages, 100)).unwrap(),
        node["gaps"],
        "findSeqGaps"
    );
    assert_eq!(
        serde_json::to_value(find_seq_gaps(&messages, 1)).unwrap(),
        node["gapsLimited"],
        "findSeqGaps(limit=1)"
    );
    assert_eq!(
        serde_json::to_value(resolve_reply_relations(&messages)).unwrap(),
        node["relations"],
        "resolveReplyRelations"
    );
    assert_eq!(json!(cursor_at(&messages)), node["cursor"], "cursorAt");
    assert_eq!(json!(cursor_at(&[])), node["empty"], "cursorAt(empty)");

    let outcome = merge_pa_messages(&[], &messages);
    assert_eq!(
        serde_json::to_value(outcome.gaps).unwrap(),
        node["mergeGaps"],
        "mergePaMessages.gaps"
    );
}
