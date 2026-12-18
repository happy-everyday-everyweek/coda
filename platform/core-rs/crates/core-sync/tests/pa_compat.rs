//! PA 旧格式 → canonical 映射（S2-0103）：与 Node `contracts/pa-compat.mjs::toCanonicalPaMessage`
//! 对拍，重点覆盖 ts 的回退（ts ?? createdAt ?? HLC 物理毫秒 → ISO）。
use std::path::{Path, PathBuf};
use std::process::Command;

use core_sync::migrate::to_canonical_pa_message;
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

fn run_node(records_json: &str) -> Value {
    let url = repo_root().join("platform/contracts/pa-compat.mjs");
    let script = format!(
        "import {{ toCanonicalPaMessage }} from {url:?};\n\
         const records = {records_json};\n\
         console.log(JSON.stringify(records.map((r) => toCanonicalPaMessage(r, {{ defaultRole: 'user', defaultNode: 'dev_unknown' }}).message)));\n",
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
    serde_json::from_str(&String::from_utf8_lossy(&output.stdout)).expect("node json")
}

fn sample_records() -> Vec<Value> {
    vec![
        // canonical 已有 ts
        json!({"id": "pm_a", "paId": "pa_x", "sourceNode": "dev_a", "role": "user", "content": "hi",
               "attachments": [], "replyTo": null, "seq": 1, "ts": "2023-11-14T22:13:20.000Z",
               "hlc": "001700000001000:000000:dev_a", "schemaVersion": 1, "origin": "local"}),
        // 只有 createdAt（core 旧形状）
        json!({"id": "pm_b", "profileId": "pa_x", "sourceNodeId": "dev_a", "text": "hello",
               "seq": 1, "createdAt": "2023-11-14T22:13:20.000Z"}),
        // sync 旧形状：只有 lamport，没有 ts/createdAt -> ts 由 HLC 物理毫秒派生
        json!({"id": "pm_c", "author": "dev_b", "text": "yo", "lamport": 1_700_000_000_000i64}),
        // 没有任何时间字段，HLC 会落到 0 -> 1970-01-01T00:00:00.000Z
        json!({"id": "pm_d", "author": "dev_c", "text": "old"}),
    ]
}

#[test]
fn canonical_ts_matches_node() {
    if !node_available() {
        eprintln!("skip: node 不可用");
        return;
    }
    let records = sample_records();
    let node = run_node(&serde_json::to_string(&records).unwrap());
    let node_messages = node.as_array().expect("node array");
    assert_eq!(node_messages.len(), records.len());

    for (record, node_message) in records.iter().zip(node_messages.iter()) {
        let (_, rust_message) =
            to_canonical_pa_message(record, "user", "dev_unknown").expect("to_canonical");
        assert_eq!(
            rust_message["ts"], node_message["ts"],
            "ts 回退不一致（record {}）",
            record["id"]
        );
    }

    // 明确断言：没有 ts/createdAt 时由 lamport 派生的 HLC 得到同一 ISO。
    let (_, from_lamport) = to_canonical_pa_message(&records[2], "user", "dev_unknown").unwrap();
    assert_eq!(from_lamport["ts"], json!("2023-11-14T22:13:20.000Z"));

    let (_, from_zero) = to_canonical_pa_message(&records[3], "user", "dev_unknown").unwrap();
    assert_eq!(from_zero["ts"], json!("1970-01-01T00:00:00.000Z"));
}
