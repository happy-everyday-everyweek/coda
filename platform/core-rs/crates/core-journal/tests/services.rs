//! 服务接线与 RPC 扩展方法：core.capabilityMatrix / terminal.* / artifact.*。
use std::path::PathBuf;

use core_journal::artifacts::{ArtifactStore, PutOptions};
use core_journal::rpc;
use core_journal::services::{AdapterDeclaration, CoreServices};
use core_journal::terminal::{OpenOptions, TerminalService};
use core_journal::Journal;
use serde_json::json;

const NOW: &str = "2026-12-06T00:00:00.000Z";

fn temp_dir(name: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!("coda-svc-{name}-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).expect("temp dir");
    dir
}

fn call(services: &CoreServices<'_>, method: &str, params: serde_json::Value) -> serde_json::Value {
    rpc::handle_with(
        services,
        &json!({ "jsonrpc": "2.0", "id": 1, "method": method, "params": params }),
    )
    .expect("response")
}

#[test]
fn base64_matches_known_vectors() {
    // 编码错一位，客户端解出来的成果就是坏的
    assert_eq!(rpc::base64(b""), "");
    assert_eq!(rpc::base64(b"f"), "Zg==");
    assert_eq!(rpc::base64(b"fo"), "Zm8=");
    assert_eq!(rpc::base64(b"foo"), "Zm9v");
    assert_eq!(rpc::base64(b"foob"), "Zm9vYg==");
    assert_eq!(rpc::base64(b"fooba"), "Zm9vYmE=");
    assert_eq!(rpc::base64(b"foobar"), "Zm9vYmFy");
}

#[test]
fn capability_matrix_lists_each_adapter() {
    let dir = temp_dir("matrix");
    let journal = Journal::open(&dir).expect("journal");
    let services = CoreServices::journal_only(&journal).with_adapters(vec![
        AdapterDeclaration {
            instance_id: "agent_1".to_string(),
            provider: Some("claude".to_string()),
            version: Some("2.0".to_string()),
            capabilities: json!({ "streaming": true, "tools": ["read"] }),
        },
        AdapterDeclaration {
            instance_id: "agent_2".to_string(),
            provider: None,
            version: None,
            capabilities: json!({}),
        },
    ]);

    let response = call(&services, "core.capabilityMatrix", json!({}));
    let matrix = response["result"]["matrix"].as_array().expect("matrix");
    assert_eq!(matrix.len(), 2);
    assert_eq!(matrix[0]["instanceId"], json!("agent_1"));
    assert_eq!(matrix[0]["provider"], json!("claude"));
    assert_eq!(matrix[0]["declaration"]["version"], json!("2.0"));
    assert_eq!(
        matrix[0]["declaration"]["capabilities"]["streaming"],
        json!(true)
    );
    // 没有 provider 的适配器也要出现：漏掉会让客户端以为没有这个实例
    assert_eq!(matrix[1]["instanceId"], json!("agent_2"));
    assert!(matrix[1]["provider"].is_null());
    assert_eq!(response["result"]["protocolVersion"], json!(1));
}

#[test]
fn missing_services_are_reported_not_silently_empty() {
    let dir = temp_dir("missing");
    let journal = Journal::open(&dir).expect("journal");
    let services = CoreServices::journal_only(&journal);

    // 关键：不能返回空列表/空对象，否则客户端会以为「确实没有终端/成果」
    let terminals = call(&services, "core.terminal.list", json!({}));
    assert_eq!(terminals["error"]["code"], json!(-32007));
    assert_eq!(
        terminals["error"]["data"]["coreCode"],
        json!("UNSUPPORTED_CAPABILITY")
    );
    assert!(terminals["result"].is_null());

    let artifacts = call(
        &services,
        "core.artifact.stat",
        json!({ "artifactId": "art_1" }),
    );
    assert_eq!(artifacts["error"]["code"], json!(-32007));
}

#[test]
fn terminal_rpc_reads_replay_with_capabilities() {
    let dir = temp_dir("terminal-rpc");
    let journal = Journal::open(&dir).expect("journal");
    let terminal = TerminalService::new(64 * 1024, Some("/bin/sh".to_string()), 2_000);
    let services = CoreServices::journal_only(&journal).with_terminal(&terminal);

    let options = OpenOptions {
        command: Some("/bin/sh".to_string()),
        args: vec!["-c".to_string(), "printf 'rpc-output'".to_string()],
        ..OpenOptions::shell("/tmp")
    };
    let view = terminal.open(options, NOW).expect("open");
    let terminal_id = view["id"].as_str().unwrap().to_string();
    terminal
        .wait_for_output(&terminal_id, Some("rpc-output"), 5_000)
        .expect("wait");

    let listed = call(&services, "core.terminal.list", json!({}));
    assert_eq!(listed["result"]["terminals"].as_array().unwrap().len(), 1);
    // 能力随列表一起下发，客户端不必额外调用
    assert_eq!(listed["result"]["capabilities"]["pty"], json!(false));

    let read = call(
        &services,
        "core.terminal.read",
        json!({ "terminalId": terminal_id, "fromOffset": 0 }),
    );
    assert_eq!(read["result"]["terminalId"], json!(terminal_id));
    assert_eq!(
        read["result"]["capabilities"]["resize"],
        json!("unsupported")
    );
    let mut text = String::new();
    for chunk in read["result"]["chunks"].as_array().expect("chunks") {
        text.push_str(chunk["data"].as_str().unwrap());
    }
    assert!(text.contains("rpc-output"));

    // 缺 terminalId 必须报参数错误，而不是随便读一个
    let bad = call(&services, "core.terminal.read", json!({}));
    assert_eq!(bad["error"]["code"], json!(-32602));

    let missing = call(
        &services,
        "core.terminal.read",
        json!({ "terminalId": "run_missing" }),
    );
    assert_eq!(missing["error"]["code"], json!(-32003));

    terminal.shutdown_all();
}

#[test]
fn artifact_rpc_returns_metadata_chunks_and_content() {
    let dir = temp_dir("artifact-rpc");
    let journal = Journal::open(&dir).expect("journal");
    let mut store = ArtifactStore::open(&dir, 8).expect("store");
    let record = store
        .put_buffer(b"rpc-artifact-content", PutOptions::default(), NOW, None)
        .expect("put");
    let artifact_id = record["id"].as_str().unwrap().to_string();
    let services = CoreServices::journal_only(&journal).with_artifacts(&store);

    let stat = call(
        &services,
        "core.artifact.stat",
        json!({ "artifactId": artifact_id }),
    );
    assert_eq!(stat["result"]["artifact"]["id"], json!(artifact_id));
    assert_eq!(stat["result"]["artifact"]["available"], json!(true));

    let chunk = call(
        &services,
        "core.artifact.readChunk",
        json!({ "artifactId": artifact_id, "index": 0 }),
    );
    // 线上用 base64，且必须能解回原字节
    let encoded = chunk["result"]["dataBase64"].as_str().expect("base64");
    assert_eq!(encoded, "cnBjLWFydGk="); // "rpc-arti"（chunkSize=8）
    assert_eq!(chunk["result"]["index"], json!(0));
    assert_eq!(chunk["result"]["length"], json!(8));

    let content = call(
        &services,
        "core.artifact.get",
        json!({ "artifactId": artifact_id }),
    );
    assert_eq!(
        content["result"]["content"],
        json!("rpc-artifact-content"),
        "内容应完整返回（未超过上限）"
    );
    assert_eq!(content["result"]["truncated"], json!(false));
    assert_eq!(content["result"]["sha256"], record["sha256"]);

    // 上限压到很小 → truncated 必须为 true，且内容被截断
    let truncated = call(
        &services,
        "core.artifact.get",
        json!({ "artifactId": artifact_id, "maxBytes": 4 }),
    );
    assert_eq!(truncated["result"]["truncated"], json!(true));
    assert_eq!(truncated["result"]["content"], json!("rpc-"));

    let missing = call(
        &services,
        "core.artifact.stat",
        json!({ "artifactId": "art_missing" }),
    );
    assert_eq!(missing["error"]["code"], json!(-32003));
}

#[test]
fn artifact_content_is_null_when_blob_is_gone() {
    let dir = temp_dir("artifact-gone");
    let journal = Journal::open(&dir).expect("journal");
    let mut store = ArtifactStore::open(&dir, 8).expect("store");
    let record = store
        .put_buffer(b"vanishing", PutOptions::default(), NOW, None)
        .expect("put");
    let artifact_id = record["id"].as_str().unwrap().to_string();
    std::fs::remove_file(record["blobPath"].as_str().unwrap()).expect("remove blob");
    let services = CoreServices::journal_only(&journal).with_artifacts(&store);

    let content = call(
        &services,
        "core.artifact.get",
        json!({ "artifactId": artifact_id }),
    );
    // 关键：源缺失时 content 必须是 null，而不是空字符串——空字符串会被当成「成果是空的」
    assert!(content["result"]["content"].is_null());
    assert_eq!(content["result"]["artifact"]["available"], json!(false));
    assert_eq!(content["result"]["truncated"], json!(false));
}

#[test]
fn reconnect_after_trim_restores_attached_services_and_scoped_state() {
    use core_journal::NewEvent;
    let dir = temp_dir("reconnect-trim");
    let mut journal = Journal::open(&dir).expect("journal");
    for (index, (session, kind, payload)) in [
        ("s_1", "session", json!({"title": "keep"})),
        ("s_2", "session", json!({"title": "other"})),
        (
            "s_1",
            "interaction",
            json!({"request": {"id": "req_1", "sessionId": "s_1", "prompt": "allow?"}}),
        ),
        (
            "s_1",
            "message",
            json!({"message": {"id": "m1", "text": "hello"}}),
        ),
        (
            "s_2",
            "message",
            json!({"message": {"id": "m2", "text": "other"}}),
        ),
    ]
    .into_iter()
    .enumerate()
    {
        journal
            .append(NewEvent::new(
                &format!("evt_{index}"),
                kind,
                Some(session),
                NOW,
                payload,
            ))
            .unwrap();
    }
    let path = journal.path().to_owned();
    drop(journal);
    rusqlite::Connection::open(path)
        .unwrap()
        .execute("DELETE FROM events WHERE seq <= 2", [])
        .unwrap();
    let journal = Journal::open(&dir).unwrap();
    let services = CoreServices::journal_only(&journal).with_adapters(vec![AdapterDeclaration {
        instance_id: "agent_1".into(),
        ..Default::default()
    }]);
    for method in ["core.resume", "core.subscribe"] {
        let response = call(&services, method, json!({"sessionId":"s_1", "fromSeq":1}));
        let result = &response["result"];
        assert_eq!(result["reason"], "trimmed");
        assert_eq!(result["gap"], true);
        assert_eq!(result["seq"], 4);
        let snapshot = &result["snapshot"];
        assert_eq!(snapshot["seq"], 4);
        assert_eq!(snapshot["sessions"][0]["lastSeq"], 4);
        assert_eq!(
            snapshot["capabilities"]["instances"][0]["instanceId"],
            "agent_1"
        );
        assert_eq!(snapshot["messages"], json!([{"id":"m1", "text":"hello"}]));
        assert_eq!(snapshot["interactions"][0]["status"], "pending");
        assert_eq!(snapshot["session"]["events"].as_array().unwrap().len(), 2);
        assert_eq!(
            result.get("resumed"),
            (method == "core.subscribe").then_some(&json!(false))
        );
    }
    let response = call(
        &services,
        "core.resume",
        json!({"sessionId":"s_1", "fromSeq":4}),
    );
    assert_eq!(response["result"]["reason"], "up-to-date");
    assert_eq!(response["result"]["events"], json!([]));
}

#[test]
fn reconnect_bounds_messages_and_scoped_events() {
    use core_journal::NewEvent;
    let dir = temp_dir("reconnect-limits");
    let mut journal = Journal::open(&dir).unwrap();
    for seq in 1..=501 {
        journal
            .append(NewEvent::new(
                &format!("evt_{seq}"),
                "message",
                Some("s_1"),
                NOW,
                json!({"message": {"id": format!("msg_{seq}")}}),
            ))
            .unwrap();
    }
    let services = CoreServices::journal_only(&journal);
    for (limit, count) in [(1, 50), (100, 200), (i64::MAX, 500)] {
        let response = call(&services, "core.subscribe", json!({"limit":limit}));
        let messages = response["result"]["snapshot"]["messages"]
            .as_array()
            .unwrap();
        assert_eq!(messages.len(), count);
        assert_eq!(messages[0]["order"], 502 - count);
    }
    let response = call(
        &services,
        "core.resume",
        json!({"sessionId":"s_1", "fromSeq":600}),
    );
    let snapshot = &response["result"]["snapshot"];
    assert_eq!(snapshot["messages"].as_array().unwrap().len(), 200);
    assert_eq!(snapshot["session"]["events"][0]["seq"], 302);
}

#[test]
fn snapshot_enriches_sessions_with_display_names() {
    use core_journal::NewEvent;
    let dir = temp_dir("snapshot");
    let mut journal = Journal::open(&dir).expect("journal");
    // 投影里放好 device / environment / workspace，快照才能把 id 换成名字
    journal
        .put_object("device", &json!({ "id": "dev_1", "name": "本机" }))
        .expect("device");
    journal
        .put_object("environment", &json!({ "id": "env_1", "name": "macOS" }))
        .expect("environment");
    journal
        .put_object("workspace", &json!({ "id": "ws_1", "path": "/srv/app" }))
        .expect("workspace");
    journal
        .append(NewEvent::new(
            "evt_1",
            "session",
            Some("ses_1"),
            NOW,
            json!({ "session": {
                "id": "ses_1",
                "state": "idle",
                "nodeId": "dev_1",
                "environmentId": "env_1",
                "workspaceId": "ws_1",
                "agentInstanceId": "agent_1",
                "model": "claude-3",
            }}),
        ))
        .expect("append");

    let services = CoreServices::journal_only(&journal);
    let response = call(&services, "core.snapshot", json!({}));
    let snapshot = &response["result"]["snapshot"];
    let session = &snapshot["sessions"][0];

    // 客户端直接插值这些字段，缺了会显示成空白或内部 id
    assert_eq!(session["node"], json!("本机"), "node 应显示名字而非 id");
    assert_eq!(session["environment"], json!("macOS"));
    assert_eq!(session["workspace"], json!("/srv/app"));
    assert_eq!(session["sessionId"], json!("ses_1"));
    // 详情仍可读，便于需要完整对象的调用方
    assert_eq!(session["nodeObject"]["id"], json!("dev_1"));
    assert_eq!(session["models"]["current"], json!("claude-3"));

    // 旁路字段不能缺：客户端读 undefined 会崩
    for key in [
        "terminals",
        "artifacts",
        "messages",
        "interactions",
        "notifications",
        "capabilities",
        "protocolVersion",
    ] {
        assert!(snapshot.get(key).is_some(), "快照缺少字段 {key}");
    }
    assert_eq!(snapshot["protocolVersion"], json!(1));
    assert!(snapshot["capabilities"]["instances"].is_array());
}

#[test]
fn snapshot_falls_back_to_ids_when_objects_are_missing() {
    use core_journal::NewEvent;
    let dir = temp_dir("snapshot-fallback");
    let mut journal = Journal::open(&dir).expect("journal");
    // 只有 id、没有对应对象：必须回退到 id，而不是留空
    journal
        .append(NewEvent::new(
            "evt_1",
            "session",
            Some("ses_1"),
            NOW,
            json!({ "session": {
                "id": "ses_1",
                "state": "idle",
                "nodeId": "dev_missing",
                "environmentId": "env_missing",
            }}),
        ))
        .expect("append");

    let services = CoreServices::journal_only(&journal);
    let response = call(&services, "core.snapshot", json!({}));
    let session = &response["result"]["snapshot"]["sessions"][0];
    assert_eq!(session["node"], json!("dev_missing"));
    assert_eq!(session["environment"], json!("env_missing"));
    // workspace 没有 id 时是 null，而不是空字符串
    assert!(session["workspace"].is_null());
    assert!(session["workspaceObject"].is_null());
}
