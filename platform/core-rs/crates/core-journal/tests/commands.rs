//! `core.command`：幂等、收据状态机、明确失败。
use std::path::PathBuf;

use core_journal::artifacts::ArtifactStore;
use core_journal::rpc;
use core_journal::services::CoreServices;
use core_journal::terminal::TerminalService;
use core_journal::Journal;
use serde_json::json;

fn temp_dir(name: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!("coda-cmd-{name}-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).expect("temp dir");
    dir
}

fn call(
    services: &mut CoreServices<'_>,
    method: &str,
    params: serde_json::Value,
) -> serde_json::Value {
    call_with(services, None, method, params)
}

fn call_with(
    services: &mut CoreServices<'_>,
    artifacts: Option<&mut ArtifactStore>,
    method: &str,
    params: serde_json::Value,
) -> serde_json::Value {
    rpc::handle_mut_with(
        services,
        artifacts,
        &json!({ "jsonrpc": "2.0", "id": 1, "method": method, "params": params }),
    )
    .expect("response")
}

#[test]
fn base64_decode_handles_padding_and_whitespace() {
    use core_journal::commands::base64_decode;
    assert_eq!(base64_decode("Zm9v").unwrap(), b"foo");
    assert_eq!(base64_decode("Zm8=").unwrap(), b"fo");
    assert_eq!(base64_decode("Zg==").unwrap(), b"f");
    assert_eq!(base64_decode("").unwrap(), Vec::<u8>::new());
    // 换行不应破坏解码（多行 base64 很常见）
    assert_eq!(base64_decode("Zm9v\nYmFy").unwrap(), b"foobar");
    assert!(base64_decode("!!!!").is_none());
}

#[test]
fn workspace_create_returns_id_and_persists_object() {
    let dir = temp_dir("ws");
    let journal = Journal::open(&dir).expect("journal");
    let mut services = CoreServices::journal_only(&journal);

    let response = call(
        &mut services,
        "core.command",
        json!({
            "kind": "workspace.create",
            "payload": { "path": dir.to_string_lossy(), "deviceId": "dev_1", "environmentId": "env_1" }
        }),
    );
    assert_eq!(response["result"]["state"], json!("succeeded"));
    let workspace_id = response["result"]["workspaceId"]
        .as_str()
        .expect("workspaceId")
        .to_string();
    assert!(workspace_id.starts_with("ws_"));
    // 顶层扁平字段也要有：客户端不必解包 result
    assert_eq!(response["result"]["workspaceId"], json!(workspace_id));

    // 必须真的写进 objects 投影，否则重启后查不到
    let stored = journal
        .get_object("workspace", &workspace_id)
        .expect("read")
        .expect("exists");
    assert_eq!(stored["id"], json!(workspace_id));

    // 缺 path 必须报参数错误
    let bad = call(
        &mut services,
        "core.command",
        json!({ "kind": "workspace.create", "payload": {} }),
    );
    assert_eq!(bad["error"]["code"], json!(-32602));
}

#[test]
fn duplicate_command_never_runs_twice() {
    let dir = temp_dir("dedupe");
    let journal = Journal::open(&dir).expect("journal");
    let mut services = CoreServices::journal_only(&journal);

    let command = json!({
        "id": "cmd_fixed",
        "kind": "workspace.create",
        "payload": { "path": dir.to_string_lossy() }
    });
    let first = call(&mut services, "core.command", command.clone());
    assert_eq!(first["result"]["deduped"], json!(false));
    let first_id = first["result"]["workspaceId"].as_str().unwrap().to_string();

    // 重投同一个 commandId：必须返回原收据，且不产生第二个工作区
    let second = call(&mut services, "core.command", command);
    assert_eq!(
        second["result"]["deduped"],
        json!(true),
        "重投必须标记 deduped"
    );
    assert_eq!(
        second["result"]["workspaceId"],
        json!(first_id),
        "不能创建第二个工作区"
    );
    assert_eq!(
        second["result"]["receipt"]["commandId"],
        json!("cmd_fixed"),
        "返回的必须是原收据"
    );

    // 工作区确实只有一个
    let workspaces = journal.list_objects("workspace", 10).expect("list");
    assert_eq!(workspaces.len(), 1);
}

#[test]
fn unsupported_kind_fails_instead_of_pretending() {
    let dir = temp_dir("unsupported");
    let journal = Journal::open(&dir).expect("journal");
    let mut services = CoreServices::journal_only(&journal);

    // turn.send 需要 Agent 适配器，Rust 侧没有真实 provider
    let response = call(
        &mut services,
        "core.command",
        json!({ "id": "cmd_turn", "kind": "turn.send", "payload": {} }),
    );
    assert_eq!(response["error"]["code"], json!(-32007));
    assert_eq!(
        response["error"]["data"]["coreCode"],
        json!("UNSUPPORTED_CAPABILITY")
    );

    // 收据必须落 failed，而不是留在 dispatched（否则恢复会把它当「未确认」）
    let receipt = journal
        .receipt_row("cmd_turn")
        .expect("read")
        .expect("exists");
    assert_eq!(receipt.state, "failed");
    assert!(receipt.error.to_string().contains("UNSUPPORTED_CAPABILITY"));
}

#[test]
fn unknown_kind_is_rejected_by_state_machine() {
    let dir = temp_dir("unknown-kind");
    let journal = Journal::open(&dir).expect("journal");
    let mut services = CoreServices::journal_only(&journal);
    let response = call(
        &mut services,
        "core.command",
        json!({ "kind": "not.a.real.kind", "payload": {} }),
    );
    // 契约里没有这个命令类型：Node 报 UNSUPPORTED_CAPABILITY（receipts.accept 不校验
    // kind，未知类型落到「没有 handler」分支），Rust 必须与之一致。
    assert_eq!(response["error"]["code"], json!(-32007));
    // 缺少 kind 同样拒绝
    let missing = call(&mut services, "core.command", json!({}));
    assert_eq!(missing["error"]["code"], json!(-32602));
}

#[test]
fn terminal_and_artifact_commands_work_end_to_end() {
    let dir = temp_dir("e2e");
    let journal = Journal::open(&dir).expect("journal");
    let terminal = TerminalService::new(64 * 1024, Some("/bin/sh".to_string()), 500);
    // 命令路径通过可变参数写成果，不再把同一个 store 同时挂进只读 services
    // （那会形成「同时可变与不可变借用」，Rust 正确地拒绝了这种设计）。
    let mut store = ArtifactStore::open(&dir, 8).expect("store");
    let mut services = CoreServices::journal_only(&journal).with_terminal(&terminal);

    // terminal.open：真的起一个进程
    let opened = call(
        &mut services,
        "core.command",
        json!({
            "id": "cmd_term",
            "kind": "terminal.open",
            "payload": { "cwd": "/tmp", "command": "/bin/sh", "args": ["-c", "printf hello-cmd"] }
        }),
    );
    assert_eq!(opened["result"]["state"], json!("succeeded"));
    let terminal_id = opened["result"]["terminalId"]
        .as_str()
        .expect("terminalId")
        .to_string();
    assert!(terminal_id.starts_with("run_"));
    // 能力在完整 result 里（顶层扁平字段只有 Node 白名单那 10 个），客户端不用再问一次
    assert_eq!(
        opened["result"]["result"]["capabilities"]["pty"],
        json!(false)
    );

    // terminal.resize：明确降级但仍算成功
    let resized = call(
        &mut services,
        "core.command",
        json!({
            "id": "cmd_resize",
            "kind": "terminal.resize",
            "target": { "terminalId": terminal_id },
            "payload": { "cols": 120, "rows": 40 }
        }),
    );
    assert_eq!(resized["result"]["state"], json!("succeeded"));
    assert_eq!(resized["result"]["result"]["supported"], json!(false));
    assert_eq!(resized["result"]["result"]["applied"], json!(false));

    // artifact.put：写入成果并进投影
    let put = call_with(
        &mut services,
        Some(&mut store),
        "core.command",
        json!({
            "id": "cmd_art",
            "kind": "artifact.put",
            "target": { "sessionId": "ses_1" },
            "payload": { "content": "hello artifact", "name": "hello.txt" }
        }),
    );
    assert_eq!(put["result"]["state"], json!("succeeded"));
    let artifact_id = put["result"]["artifactId"]
        .as_str()
        .expect("artifactId")
        .to_string();
    assert!(artifact_id.starts_with("art_"));
    // size/sha256 在完整 result 里，不在顶层扁平字段里（与 Node 一致）
    assert_eq!(put["result"]["result"]["size"], json!(14));
    assert_eq!(
        put["result"]["result"]["sha256"],
        json!(core_journal::sha256::digest_hex(b"hello artifact"))
    );
    let stored = journal
        .object_json("artifact", &artifact_id)
        .expect("read")
        .expect("exists");
    assert_eq!(stored["name"], json!("hello.txt"));

    // terminal.close：关闭并确认
    let closed = call(
        &mut services,
        "core.command",
        json!({
            "id": "cmd_close",
            "kind": "terminal.close",
            "target": { "terminalId": terminal_id }
        }),
    );
    assert_eq!(closed["result"]["result"]["closed"], json!(true));

    terminal.shutdown_all();
}

#[test]
fn artifact_put_accepts_base64_and_rejects_missing_payload() {
    let dir = temp_dir("art-base64");
    let journal = Journal::open(&dir).expect("journal");
    let mut store = ArtifactStore::open(&dir, 8).expect("store");
    let mut services = CoreServices::journal_only(&journal);

    // base64 载荷（"hello" → aGVsbG8=）
    let put = call_with(
        &mut services,
        Some(&mut store),
        "core.command",
        json!({
            "id": "cmd_b64",
            "kind": "artifact.put",
            "payload": { "data": "aGVsbG8=", "name": "b64.txt" }
        }),
    );
    assert_eq!(put["result"]["result"]["size"], json!(5));

    // 没有 filePath/data/content/text：必须拒绝，不能存一个空成果
    let bad = call_with(
        &mut services,
        Some(&mut store),
        "core.command",
        json!({ "id": "cmd_empty", "kind": "artifact.put", "payload": {} }),
    );
    assert_eq!(bad["error"]["code"], json!(-32602));
    // 非法 base64 也要拒绝
    let bad64 = call_with(
        &mut services,
        Some(&mut store),
        "core.command",
        json!({ "id": "cmd_bad64", "kind": "artifact.put", "payload": { "data": "!!!!" } }),
    );
    assert_eq!(bad64["error"]["code"], json!(-32602));
}

#[test]
fn read_only_dispatch_cannot_run_commands() {
    let dir = temp_dir("readonly");
    let journal = Journal::open(&dir).expect("journal");
    let services = CoreServices::journal_only(&journal);
    // 只读分派（handle_with）没有可变核心，必须明确报不可用而不是假装执行
    let response = rpc::handle_with(
        &services,
        &json!({ "jsonrpc": "2.0", "id": 1, "method": "core.command", "params": { "kind": "workspace.create" } }),
    )
    .expect("response");
    assert_eq!(response["error"]["code"], json!(-32007));
}
