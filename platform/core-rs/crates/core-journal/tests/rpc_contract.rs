//! RPC 信封与握手辅助函数（S2-0204 / contracts/rpc.mjs）：与 Node 对拍。
//!
//! 覆盖补齐的纯函数：`rpc_request` / `rpc_result` / `rpc_error` / `rpc_notification` /
//! `event_notification` / `is_rpc_request` / `check_protocol_version` / `welcome`。
use std::path::{Path, PathBuf};
use std::process::Command;

use core_journal::rpc::{
    check_protocol_version, event_notification, is_rpc_request, rpc_error, rpc_notification,
    rpc_request, rpc_result, welcome, CORE_VERSION, PROTOCOL_VERSION,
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
    let url = repo_root().join("platform/contracts/rpc.mjs");
    let script = format!(
        "import {{ rpcRequest, rpcResult, rpcError, rpcNotification, isRpcRequest, checkProtocolVersion, welcome }} from {url:?};\n\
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

#[test]
fn envelope_builders_have_expected_shape() {
    assert_eq!(
        rpc_result(json!(1), json!({"ok": true})),
        json!({"jsonrpc": "2.0", "id": 1, "result": {"ok": true}})
    );
    assert_eq!(
        rpc_request("core.hello", json!({"protocolVersion": 1}), json!("abc")),
        json!({"jsonrpc": "2.0", "id": "abc", "method": "core.hello", "params": {"protocolVersion": 1}})
    );
    assert_eq!(
        rpc_notification("core.event", json!({"x": 1})),
        json!({"jsonrpc": "2.0", "method": "core.event", "params": {"x": 1}})
    );
    // data 为 None 时不带 data 字段。
    assert_eq!(
        rpc_error(json!(2), -32601, "missing", None),
        json!({"jsonrpc": "2.0", "id": 2, "error": {"code": -32601, "message": "missing"}})
    );
    // data 存在时带上。
    assert_eq!(
        rpc_error(json!(3), -32001, "bad", Some(json!({"v": 9}))),
        json!({"jsonrpc": "2.0", "id": 3, "error": {"code": -32001, "message": "bad", "data": {"v": 9}}})
    );
    // 事件推送包装成 core.event。
    assert_eq!(
        event_notification(json!({"id": "ev_1"}), "2026-01-01T00:00:00.000Z"),
        json!({"jsonrpc": "2.0", "method": "core.event", "params": {"event": {"id": "ev_1"}, "ts": "2026-01-01T00:00:00.000Z"}})
    );
}

#[test]
fn welcome_matches_node() {
    assert_eq!(
        welcome(None, "2026-01-01T00:00:00.000Z"),
        json!({
            "protocolVersion": PROTOCOL_VERSION,
            "coreVersion": CORE_VERSION,
            "ts": "2026-01-01T00:00:00.000Z",
        })
    );
    // auth 字段被并入。
    let w = welcome(Some(json!({"deviceId": "dev_x"})), "t");
    assert_eq!(w["deviceId"], json!("dev_x"));
    assert_eq!(w["protocolVersion"], json!(PROTOCOL_VERSION));
}

#[test]
fn rpc_envelopes_and_checks_match_node() {
    if !node_available() {
        eprintln!("skip: node 不可用");
        return;
    }
    let out = run_node(
        r#"
const results = {
  result: rpcResult(1, { ok: true }),
  request: rpcRequest("core.hello", { protocolVersion: 1 }, "abc"),
  notification: rpcNotification("core.event", { x: 1 }),
  errorNoData: rpcError(2, -32601, "missing"),
  errorWithData: rpcError(3, -32001, "bad", { v: 9 }),
  isReq: isRpcRequest({ jsonrpc: "2.0", id: 1, method: "core.hello" }),
  isNotif: isRpcRequest({ jsonrpc: "2.0", method: "core.hello" }),
  versionOk1: checkProtocolVersion(1),
  versionBad: checkProtocolVersion(9),
  welcome: welcome({ deviceId: "dev_x" }),
};
delete results.welcome.ts;
console.log(JSON.stringify(results));
"#,
    );
    let node: Value = serde_json::from_str(out.trim()).unwrap();

    assert_eq!(
        rpc_result(json!(1), json!({"ok": true})),
        node["result"],
        "rpcResult"
    );
    assert_eq!(
        rpc_request("core.hello", json!({"protocolVersion": 1}), json!("abc")),
        node["request"],
        "rpcRequest"
    );
    assert_eq!(
        rpc_notification("core.event", json!({"x": 1})),
        node["notification"],
        "rpcNotification"
    );
    assert_eq!(
        rpc_error(json!(2), -32601, "missing", None),
        node["errorNoData"],
        "rpcError(no data)"
    );
    assert_eq!(
        rpc_error(json!(3), -32001, "bad", Some(json!({"v": 9}))),
        node["errorWithData"],
        "rpcError(with data)"
    );
    assert_eq!(
        is_rpc_request(&json!({"jsonrpc": "2.0", "id": 1, "method": "core.hello"})),
        node["isReq"].as_bool().unwrap(),
        "isRpcRequest(请求)"
    );
    assert_eq!(
        is_rpc_request(&json!({"jsonrpc": "2.0", "method": "core.hello"})),
        node["isNotif"].as_bool().unwrap(),
        "isRpcRequest(通知)"
    );
    assert_eq!(check_protocol_version(&json!(1)), node["versionOk1"]);
    assert_eq!(check_protocol_version(&json!(9)), node["versionBad"]);

    let mut w = welcome(Some(json!({"deviceId": "dev_x"})), "t");
    if let Some(object) = w.as_object_mut() {
        object.remove("ts");
    }
    assert_eq!(w, node["welcome"], "welcome(去掉 ts 后)");
}
