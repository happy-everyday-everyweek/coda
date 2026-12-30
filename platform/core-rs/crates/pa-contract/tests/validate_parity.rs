//! PA 消息校验与 Node `contracts/pa.mjs::validatePaMessage` 对拍（S2-0101 / S2-0103）。
//!
//! 补齐后校验项：ts（ISO）、schemaVersion（正整数）、origin（枚举）、attachments 各项。
use std::path::{Path, PathBuf};
use std::process::Command;

use pa_contract::{validate_pa_message, PaMessage};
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

fn run_node(cases_json: &str) -> Vec<bool> {
    let url = repo_root().join("platform/contracts/pa.mjs");
    let script = format!(
        "import {{ validatePaMessage }} from {url:?};\n\
         const cases = {cases_json};\n\
         console.log(JSON.stringify(cases.map((c) => validatePaMessage(c).length === 0)));\n",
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

fn merror(value: &Value) -> bool {
    match serde_json::from_value::<PaMessage>(value.clone()) {
        Ok(message) => validate_pa_message(&message).is_empty(),
        Err(_) => false,
    }
}

fn valid_message() -> Value {
    json!({
        "id": "pm_abc",
        "paId": "pa_x",
        "sourceNode": "dev_a",
        "role": "user",
        "content": "hello",
        "attachments": [],
        "replyTo": null,
        "seq": 1,
        "ts": "2026-01-01T00:00:00.000Z",
        "hlc": "001700000000000:000000:dev_a",
        "schemaVersion": 1,
    })
}

fn cases() -> Vec<(&'static str, Value)> {
    let with = |key: &str, value: Value| {
        let mut message = valid_message();
        message[key] = value;
        message
    };
    let without = |key: &str| {
        let mut message = valid_message();
        if let Some(object) = message.as_object_mut() {
            object.remove(key);
        }
        message
    };
    vec![
        ("valid", valid_message()),
        ("missing ts", without("ts")),
        ("bad ts", with("ts", json!("not-a-date"))),
        ("missing schemaVersion", without("schemaVersion")),
        ("schemaVersion zero", with("schemaVersion", json!(0))),
        ("bogus origin", with("origin", json!("bogus"))),
        ("valid origin local", with("origin", json!("local"))),
        ("valid origin sync", with("origin", json!("sync"))),
        ("valid origin migration", with("origin", json!("migration"))),
        (
            "attachment bad artifactId",
            with(
                "attachments",
                json!([{ "artifactId": "x", "name": "a", "mimeType": "text/plain", "size": 1 }]),
            ),
        ),
        (
            "attachment empty name",
            with(
                "attachments",
                json!([{ "artifactId": "art_1", "name": "", "mimeType": "text/plain", "size": 1 }]),
            ),
        ),
        (
            "attachment empty mimeType",
            with(
                "attachments",
                json!([{ "artifactId": "art_1", "name": "a", "mimeType": "", "size": 1 }]),
            ),
        ),
        (
            "attachment negative size",
            with(
                "attachments",
                json!([{ "artifactId": "art_1", "name": "a", "mimeType": "text/plain", "size": -1 }]),
            ),
        ),
        (
            "attachment valid",
            with(
                "attachments",
                json!([{ "artifactId": "art_1", "name": "a", "mimeType": "text/plain", "size": 1 }]),
            ),
        ),
        ("replyTo self", with("replyTo", json!("pm_abc"))),
        ("bad seq", with("seq", json!(0))),
        (
            "hlc node mismatch",
            with("hlc", json!("001700000000000:000000:dev_b")),
        ),
    ]
}

#[test]
fn validate_pa_message_matches_node() {
    if !node_available() {
        eprintln!("skip: node 不可用");
        return;
    }
    let all = cases();
    let cases_json =
        serde_json::to_string(&all.iter().map(|(_, v)| v.clone()).collect::<Vec<_>>()).unwrap();
    let node_results = run_node(&cases_json);
    for ((name, value), node_ok) in all.iter().zip(node_results.iter()) {
        let rust_ok = merror(value);
        assert_eq!(
            rust_ok, *node_ok,
            "case `{name}`: Rust valid={rust_ok} vs Node valid={node_ok}"
        );
    }
    // 明确断言预期的合法/非法，防止「两端都错」的假对拍。
    assert!(merror(&valid_message()));
    assert!(!merror(&json!({ "id": "pm_abc" })));
}
