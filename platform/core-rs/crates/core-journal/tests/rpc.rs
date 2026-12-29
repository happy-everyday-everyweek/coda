//! S2-0204：RPC 分派的契约细节。
use std::path::PathBuf;

use core_journal::rpc::{self, errors, methods};
use core_journal::{Journal, NewEvent};
use serde_json::json;

fn temp_dir(name: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!("coda-rpc-{name}-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).expect("create temp dir");
    dir
}

fn journal_with_events(name: &str, count: i64) -> Journal {
    let dir = temp_dir(name);
    let mut journal = Journal::open(&dir).expect("open journal");
    for index in 1..=count {
        journal
            .append(NewEvent::new(
                &format!("evt_{index}"),
                "session",
                Some("s_1"),
                "2026-12-06T00:00:00.000Z",
                json!({ "state": "idle" }),
            ))
            .expect("append");
    }
    journal
}

#[test]
fn invalid_envelopes_report_invalid_request() {
    let journal = journal_with_events("envelope", 0);

    // 非对象
    let response = rpc::handle(&journal, &json!("nope")).expect("response");
    assert_eq!(response["error"]["code"], json!(errors::INVALID_REQUEST));

    // jsonrpc 版本不对
    let response = rpc::handle(
        &journal,
        &json!({ "jsonrpc": "1.0", "id": 1, "method": methods::HELLO }),
    )
    .expect("response");
    assert_eq!(response["error"]["code"], json!(errors::INVALID_REQUEST));

    // 缺 method
    let response = rpc::handle(&journal, &json!({ "jsonrpc": "2.0", "id": 1 })).expect("response");
    assert_eq!(response["error"]["code"], json!(errors::INVALID_REQUEST));
}

#[test]
fn notifications_get_no_response() {
    let journal = journal_with_events("notification", 0);
    // 没有 id 就是通知：分派返回 None，而不是造一个 id=null 的响应。
    let response = rpc::handle(
        &journal,
        &json!({ "jsonrpc": "2.0", "method": methods::HELLO }),
    );
    assert!(response.is_none());
}

#[test]
fn unknown_method_is_method_not_found_not_internal() {
    let journal = journal_with_events("unknown", 0);
    let response = rpc::handle(
        &journal,
        &json!({ "jsonrpc": "2.0", "id": 7, "method": "core.nope" }),
    )
    .expect("response");
    assert_eq!(response["id"], json!(7));
    assert_eq!(response["error"]["code"], json!(errors::METHOD_NOT_FOUND));
    assert_eq!(
        response["error"]["data"]["coreCode"],
        json!("METHOD_NOT_FOUND")
    );
}

#[test]
fn hello_negotiates_protocol_version() {
    let journal = journal_with_events("hello", 0);

    let ok = rpc::handle(
        &journal,
        &json!({ "jsonrpc": "2.0", "id": 1, "method": methods::HELLO, "params": { "protocolVersion": 1, "clientType": "gui" } }),
    )
    .expect("response");
    assert_eq!(ok["result"]["protocolVersion"], json!(1));
    assert_eq!(ok["result"]["clientType"], json!("gui"));
    assert_eq!(ok["result"]["capabilities"]["resume"], json!(true));

    // 版本超范围必须 VERSION_MISMATCH，而不是静默降级。
    let mismatch = rpc::handle(
        &journal,
        &json!({ "jsonrpc": "2.0", "id": 2, "method": methods::HELLO, "params": { "protocolVersion": 99 } }),
    )
    .expect("response");
    assert_eq!(mismatch["error"]["code"], json!(errors::VERSION_MISMATCH));
}

#[test]
fn resume_requires_non_negative_integer() {
    let journal = journal_with_events("resume-params", 2);

    let missing = rpc::handle(
        &journal,
        &json!({ "jsonrpc": "2.0", "id": 1, "method": methods::RESUME, "params": {} }),
    )
    .expect("response");
    assert_eq!(missing["error"]["code"], json!(errors::INVALID_PARAMS));

    let negative = rpc::handle(
        &journal,
        &json!({ "jsonrpc": "2.0", "id": 2, "method": methods::RESUME, "params": { "fromSeq": -1 } }),
    )
    .expect("response");
    assert_eq!(negative["error"]["code"], json!(errors::INVALID_PARAMS));
}

#[test]
fn resume_reports_events_or_snapshot() {
    let journal = journal_with_events("resume", 3);

    let events = rpc::handle(
        &journal,
        &json!({ "jsonrpc": "2.0", "id": 1, "method": methods::RESUME, "params": { "fromSeq": 1 } }),
    )
    .expect("response");
    assert_eq!(events["result"]["type"], json!("events"));
    assert_eq!(events["result"]["reason"], json!("contiguous"));
    assert_eq!(events["result"]["seq"], json!(3));
    assert_eq!(events["result"]["latestSeq"], json!(3));
    assert_eq!(events["result"]["hasMore"], json!(false));
    // events 分支**没有** gap 字段：多写一个 gap=false 会让客户端按 snapshot 语义解析。
    assert!(events["result"].get("gap").is_none());
    // from=1 时该给 seq 2、3 两条事件。
    assert_eq!(
        events["result"]["events"].as_array().map(|a| a.len()),
        Some(2)
    );

    // 客户端领先：要快照，gap=true。
    let snapshot = rpc::handle(
        &journal,
        &json!({ "jsonrpc": "2.0", "id": 2, "method": methods::RESUME, "params": { "fromSeq": 9 } }),
    )
    .expect("response");
    assert_eq!(snapshot["result"]["type"], json!("snapshot"));
    assert_eq!(snapshot["result"]["reason"], json!("client-ahead"));
    assert_eq!(snapshot["result"]["gap"], json!(true));
}

#[test]
fn core_error_codes_map_like_node() {
    // 与 Node CORE_ERROR_CODES 逐项一致；未知码落 INTERNAL，不能漏成成功。
    assert_eq!(
        rpc::rpc_code_for("INVALID_ARGUMENT"),
        errors::INVALID_PARAMS
    );
    assert_eq!(rpc::rpc_code_for("NOT_FOUND"), errors::NOT_FOUND);
    assert_eq!(rpc::rpc_code_for("CONFLICT"), errors::CONFLICT);
    assert_eq!(rpc::rpc_code_for("EXPIRED"), errors::EXPIRED);
    assert_eq!(rpc::rpc_code_for("UNKNOWN_RESULT"), errors::UNKNOWN_RESULT);
    assert_eq!(
        rpc::rpc_code_for("UNSUPPORTED_CAPABILITY"),
        errors::UNSUPPORTED_CAPABILITY
    );
    assert_eq!(rpc::rpc_code_for("CLOSED"), errors::INTERNAL);
    assert_eq!(rpc::rpc_code_for("SOMETHING_NEW"), errors::INTERNAL);
}

#[test]
fn subscribe_without_from_seq_returns_baseline_snapshot() {
    let journal = journal_with_events("subscribe-baseline", 2);
    let response = rpc::handle(
        &journal,
        &json!({ "jsonrpc": "2.0", "id": 1, "method": methods::SUBSCRIBE, "params": {} }),
    )
    .expect("response");
    assert_eq!(response["result"]["type"], json!("snapshot"));
    assert_eq!(response["result"]["subscribed"], json!(true));
    assert_eq!(response["result"]["push"], json!("events"));
    assert_eq!(response["result"]["seq"], json!(2));
}

#[test]
fn subscribe_with_from_seq_resumes_like_resume() {
    let journal = journal_with_events("subscribe-resume", 3);

    let events = rpc::handle(
        &journal,
        &json!({ "jsonrpc": "2.0", "id": 1, "method": methods::SUBSCRIBE, "params": { "fromSeq": 1 } }),
    )
    .expect("response");
    assert_eq!(events["result"]["type"], json!("events"));
    assert_eq!(events["result"]["resumed"], json!(true));
    assert_eq!(
        events["result"]["events"].as_array().map(|a| a.len()),
        Some(2)
    );

    // 客户端领先：给快照并标记 resumed=false，客户端才知道要重建基线。
    let snapshot = rpc::handle(
        &journal,
        &json!({ "jsonrpc": "2.0", "id": 2, "method": methods::SUBSCRIBE, "params": { "fromSeq": 9 } }),
    )
    .expect("response");
    assert_eq!(snapshot["result"]["type"], json!("snapshot"));
    assert_eq!(snapshot["result"]["resumed"], json!(false));
    assert_eq!(snapshot["result"]["gap"], json!(true));
}

#[test]
fn reconnect_to_unknown_session_is_not_found() {
    let journal = journal_with_events("reconnect-missing", 1);
    for (method, params) in [
        (methods::SUBSCRIBE, json!({"sessionId": "s_missing"})),
        (
            methods::SUBSCRIBE,
            json!({"sessionId": "s_missing", "fromSeq": 1}),
        ),
        (
            methods::RESUME,
            json!({"sessionId": "s_missing", "fromSeq": 1}),
        ),
    ] {
        let response =
            rpc::handle(&journal, &rpc::rpc_request(method, params, json!(1))).expect("response");
        // 不能给不存在的会话一份空快照，让客户端以为重连成功。
        assert_eq!(response["error"]["code"], json!(errors::NOT_FOUND));
    }
}

#[test]
fn diagnostics_reports_journal_level_facts() {
    let journal = journal_with_events("diagnostics", 3);
    let response = rpc::handle(
        &journal,
        &json!({ "jsonrpc": "2.0", "id": 1, "method": methods::DIAGNOSTICS }),
    )
    .expect("response");
    let result = &response["result"];
    assert_eq!(result["protocolVersion"], json!(1));
    assert_eq!(result["schemaVersion"], json!(1));
    assert_eq!(result["seq"], json!(3));
    assert_eq!(result["counts"]["events"], json!(3));
    assert_eq!(result["counts"]["sessions"], json!(1));
    // 所有命令状态都要出现（缺的补 0），客户端才能区分「为 0」与「没这个字段」。
    assert_eq!(result["commands"]["accepted"], json!(0));
    assert_eq!(result["commands"]["unknown"], json!(0));
    // 尚未移植的模块显式置空，不伪造健康值。
    assert_eq!(result["terminals"], json!([]));
    assert_eq!(result["adapters"], json!([]));
    assert!(result["lifecycle"].is_null());
}

#[test]
fn diagnostics_counts_commands_by_state() {
    use core_journal::receipts::AcceptCommand;
    let journal = journal_with_events("diagnostics-commands", 1);
    for (index, state) in ["succeeded", "failed"].iter().enumerate() {
        let id = format!("cmd_{index}");
        journal
            .accept_command(AcceptCommand {
                id: Some(id.clone()),
                kind: "turn.send".to_string(),
                source: "ui".to_string(),
                target: json!({}),
                payload: json!({}),
                created_at: "2026-12-06T00:00:00.000Z".to_string(),
                expires_at: "2026-12-06T00:10:00.000Z".to_string(),
                supersedes: None,
            })
            .expect("accept");
        journal
            .dispatch_command(&id, "2026-12-06T00:00:01.000Z")
            .expect("dispatch");
        journal
            .settle_command(
                &id,
                state,
                json!(null),
                json!(null),
                "2026-12-06T00:00:02.000Z",
            )
            .expect("settle");
    }
    let response = rpc::handle(
        &journal,
        &json!({ "jsonrpc": "2.0", "id": 1, "method": methods::DIAGNOSTICS }),
    )
    .expect("response");
    assert_eq!(response["result"]["commands"]["succeeded"], json!(1));
    assert_eq!(response["result"]["commands"]["failed"], json!(1));
    assert_eq!(response["result"]["commands"]["accepted"], json!(0));
}
