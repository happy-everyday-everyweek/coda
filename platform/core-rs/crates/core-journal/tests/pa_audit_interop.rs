//! PA 审计与自主提示确认的跨实现互操作验证。
//!
//! Node 与 Rust 共用同一个 `pa.sqlite`。这里直接调真实 Node 实现，验证：
//! Node 写的审计与确认记录 Rust 能读、Rust 写的 Node 能读，字段形状逐项一致。
use std::path::{Path, PathBuf};
use std::process::Command;

use core_journal::pa_audit::{AuditFilter, AuditLog};
use core_journal::pa_store::PaStore;
use serde_json::{json, Value};

fn repo_root() -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../../..")
        .canonicalize()
        .expect("repo root")
}

fn temp_dir(name: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!(
        "coda-pa-audit-interop-{name}-{}",
        std::process::id()
    ));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).expect("create temp dir");
    dir
}

fn node_available() -> bool {
    Command::new("node")
        .arg("--version")
        .output()
        .map(|output| output.status.success())
        .unwrap_or(false)
}

fn path_to_file_url(path: &Path) -> String {
    format!("file://{}", path.display())
}

/// 用真实 Node 实现跑一段脚本，返回它的 stdout（脚本里自行 console.log JSON）。
fn run_node(dir: &Path, body: &str) -> String {
    let store_url = repo_root().join("platform/pa/store.mjs");
    let audit_url = repo_root().join("platform/pa/audit.mjs");
    let script = format!(
        "import {{ createPaStore }} from {store_url:?};\n\
         import {{ createAuditLog, summarizeForAudit }} from {audit_url:?};\n\
         const store = createPaStore({{ dataDir: {data_dir:?} }});\n\
         const audit = createAuditLog(store);\n\
         {body}\n\
         store.close();\n",
        store_url = path_to_file_url(&store_url),
        audit_url = path_to_file_url(&audit_url),
        data_dir = dir.to_string_lossy(),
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
fn rust_reads_audit_written_by_node() {
    if !node_available() {
        eprintln!("skip: node 不可用");
        return;
    }
    let dir = temp_dir("node-audit");
    let out = run_node(
        &dir,
        r#"
audit.append({
  actor: "pa",
  action: "session.create",
  decision: "dispatch",
  sourceNode: "dev_a",
  targetNode: "dev_b",
  params: { agentInstanceId: "ai_demo", apiKey: "sk-live-secret" },
  result: { state: "succeeded", ok: true },
});
console.log(JSON.stringify({ count: audit.list().length }));
"#,
    );
    let parsed: Value = serde_json::from_str(out.trim()).expect("node json");
    assert_eq!(parsed["count"], json!(1));

    let store = PaStore::open(&dir).unwrap();
    let entries = store
        .list_audit(None, None, None, Some("session.create"), None, None)
        .unwrap();
    assert_eq!(entries.len(), 1, "Rust 应读到 Node 写的审计记录");
    let entry = &entries[0];
    assert_eq!(entry["actor"], json!("pa"));
    assert_eq!(entry["decision"], json!("dispatch"));
    assert_eq!(entry["sourceNode"], json!("dev_a"));
    assert_eq!(entry["targetNode"], json!("dev_b"));
    assert_eq!(entry["result"]["state"], json!("succeeded"));
    let summary = entry["paramsSummary"].as_str().unwrap();
    assert!(summary.contains("[redacted]"));
    assert!(!summary.contains("sk-live-secret"));
    store.close().unwrap();
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn node_reads_audit_and_ack_written_by_rust() {
    if !node_available() {
        eprintln!("skip: node 不可用");
        return;
    }
    let dir = temp_dir("rust-audit");
    {
        let mut store = PaStore::open(&dir).unwrap();
        {
            let mut audit = AuditLog::new(&mut store);
            audit
                .append(&json!({
                    "actor": "pa",
                    "action": "turn.stop",
                    "decision": "deny",
                    "sourceNode": "dev_a",
                    "params": { "sessionId": "ses_x", "apiKey": "sk-live-secret" },
                    "result": { "state": "succeeded", "ok": true },
                }))
                .unwrap();
            audit.acknowledge("pa_test", "dev_a", "user", None).unwrap();
        }
        store.close().unwrap();
    }

    let out = run_node(
        &dir,
        r#"
const stopped = audit.list({ action: "turn.stop" });
const ack = audit.autonomyState("pa_test");
console.log(JSON.stringify({
  stopped: stopped.length,
  entry: stopped[0] ?? null,
  acknowledged: ack.acknowledged,
  acknowledgedBy: ack.acknowledgedBy,
  noticeVersion: ack.noticeVersion,
}));
"#,
    );
    let parsed: Value = serde_json::from_str(out.trim()).expect("node json");
    assert_eq!(parsed["stopped"], json!(1), "Node 应读到 Rust 写的审计记录");
    assert_eq!(parsed["entry"]["actor"], json!("pa"));
    assert_eq!(parsed["entry"]["decision"], json!("deny"));
    assert_eq!(parsed["entry"]["result"]["state"], json!("succeeded"));
    let summary = parsed["entry"]["paramsSummary"].as_str().unwrap();
    assert!(summary.contains("ses_x"));
    assert!(!summary.contains("sk-live-secret"));
    assert_eq!(
        parsed["acknowledged"],
        json!(true),
        "Node 应读到 Rust 写的确认记录"
    );
    assert_eq!(parsed["acknowledgedBy"], json!("user"));
    assert_eq!(parsed["noticeVersion"], json!("pa-autonomy-1"));
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn audit_summary_matches_node_for_same_input() {
    if !node_available() {
        eprintln!("skip: node 不可用");
        return;
    }
    let dir = temp_dir("summary-parity");
    let input = json!({
        "agentInstanceId": "ai_demo",
        "apiKey": "sk-live-secret",
        "nested": { "password": "p@ss", "keep": "visible" },
        "token": "pairing-token",
        "items": [1, 2, 3],
    });
    let input_json = serde_json::to_string(&input).unwrap();
    let out = run_node(
        &dir,
        &format!(
            r#"
console.log(JSON.stringify(summarizeForAudit({input_json})));
"#,
        ),
    );
    let node_summary: String = serde_json::from_str(out.trim()).expect("node json");
    let rust_summary = core_journal::pa_audit::summarize_for_audit(&input);
    assert_eq!(
        rust_summary, node_summary,
        "同一份输入的参数摘要必须逐字一致"
    );
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn rust_list_filters_match_node_semantics() {
    let dir = temp_dir("filters");
    let mut store = PaStore::open(&dir).unwrap();
    {
        let mut audit = AuditLog::new(&mut store);
        for index in 0..5 {
            audit
                .append(&json!({
                    "actor": if index % 2 == 0 { "pa" } else { "user" },
                    "action": "sessions.list",
                    "decision": "query",
                    "sourceNode": "dev_a",
                    "params": { "index": index },
                }))
                .unwrap();
        }
        // limit 上限夹到 500；offset 负数按 0 处理（与 Node 相同）。
        assert_eq!(
            audit
                .list(&AuditFilter {
                    limit: Some(9999),
                    ..Default::default()
                })
                .unwrap()
                .len(),
            5
        );
        assert_eq!(
            audit
                .list(&AuditFilter {
                    limit: Some(2),
                    offset: Some(-3),
                    ..Default::default()
                })
                .unwrap()
                .len(),
            2
        );
        assert_eq!(
            audit
                .list(&AuditFilter {
                    actor: Some("user".to_string()),
                    ..Default::default()
                })
                .unwrap()
                .len(),
            2
        );
    }
    let _ = store.close();
    let _ = std::fs::remove_dir_all(&dir);
}
