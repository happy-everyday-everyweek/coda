//! Mock 适配器（CORE-106）：场景可重复、不伪造能力、崩溃不冒充成功。
use core_journal::adapter::{AdapterHost, MockAdapter, MockScript};
use serde_json::json;

const NOW_MS: u64 = 1_796_524_800_000;

#[test]
fn probe_declares_only_what_is_really_supported() {
    let adapter = MockAdapter::new("ai_mock", MockScript::default());
    let probe = adapter.probe();
    assert_eq!(probe["instanceId"], json!("ai_mock"));
    assert_eq!(probe["provider"], json!("mock"));
    let capabilities = &probe["capabilities"];
    // 明确不支持的能力必须是 false，不能含糊
    assert_eq!(capabilities["tools"]["mcp"], json!(false));
    assert_eq!(capabilities["subagent"]["lifecycle"], json!(false));
    assert_eq!(capabilities["checkpoint"]["consistent"], json!(false));
    assert_eq!(capabilities["approvals"]["patch"], json!(false));
    // 明确支持的
    assert_eq!(capabilities["streaming"]["content"], json!(true));
    assert_eq!(capabilities["turn"]["interrupt"], json!(true));
    // 附件只收文本，且有上限
    assert_eq!(capabilities["attachments"]["input"], json!(["text"]));
    assert_eq!(capabilities["attachments"]["maxBytes"], json!(1_048_576));
}

#[test]
fn send_produces_the_documented_event_sequence() {
    let mut adapter = MockAdapter::new("ai_mock", MockScript::default());
    adapter
        .create_session(Some("ses_1"), NOW_MS)
        .expect("session");
    let outcome = adapter.send("ses_1", "t_1", "hello", NOW_MS).expect("send");

    assert_eq!(outcome.state, "completed");
    let kinds: Vec<&str> = outcome
        .events
        .iter()
        .map(|event| event["kind"].as_str().unwrap_or_default())
        .collect();
    // 顺序是契约的一部分：客户端按这个顺序渲染
    assert_eq!(kinds[0], "turn");
    assert_eq!(kinds[1], "status");
    assert!(kinds.contains(&"message"));
    assert_eq!(*kinds.last().unwrap(), "turn");

    // 第一条 turn 是 running，最后一条是 completed 且带确认信心
    assert_eq!(outcome.events[0]["payload"]["state"], json!("running"));
    let last = outcome.events.last().unwrap();
    assert_eq!(last["payload"]["state"], json!("completed"));
    assert_eq!(last["payload"]["terminalConfidence"], json!("confirmed"));

    // 收尾消息 delta=false 且带完整文本：客户端据此把增量覆盖为最终内容
    let final_message = outcome
        .events
        .iter()
        .rev()
        .find(|event| event["kind"] == json!("message"))
        .expect("final message");
    assert_eq!(final_message["payload"]["delta"], json!(false));
    assert_eq!(final_message["payload"]["complete"], json!(true));
    assert_eq!(final_message["payload"]["text"], json!("mock reply"));
}

#[test]
fn scripted_plan_reasoning_and_tool_are_emitted() {
    let script = MockScript::from_json(&json!({
        "plan": "先读文件",
        "reasoning": "需要上下文",
        "tool": { "name": "read_file", "input": { "path": "/tmp/a" } },
        "messages": ["a", "b"]
    }));
    let mut adapter = MockAdapter::new("ai_mock", script);
    adapter
        .create_session(Some("ses_1"), NOW_MS)
        .expect("session");
    let outcome = adapter.send("ses_1", "t_1", "go", NOW_MS).expect("send");

    let kinds: Vec<&str> = outcome
        .events
        .iter()
        .map(|event| event["kind"].as_str().unwrap_or_default())
        .collect();
    assert!(kinds.contains(&"plan"));
    assert!(kinds.contains(&"reasoning"));
    // 工具必须成对出现 started / finished，缺一个 UI 会一直转圈
    let tool_states: Vec<&str> = outcome
        .events
        .iter()
        .filter(|event| event["kind"] == json!("tool"))
        .map(|event| event["payload"]["state"].as_str().unwrap_or_default())
        .collect();
    assert_eq!(tool_states, vec!["started", "finished"]);

    let final_message = outcome
        .events
        .iter()
        .rev()
        .find(|event| event["kind"] == json!("message"))
        .expect("final");
    assert_eq!(
        final_message["payload"]["text"],
        json!("ab"),
        "多段消息要拼接"
    );
}

#[test]
fn scripted_failure_is_reported_as_failed() {
    let script = MockScript::from_json(&json!({ "fail": true }));
    let mut adapter = MockAdapter::new("ai_mock", script);
    adapter
        .create_session(Some("ses_1"), NOW_MS)
        .expect("session");
    let outcome = adapter.send("ses_1", "t_1", "go", NOW_MS).expect("send");
    assert_eq!(outcome.state, "failed");
    assert_eq!(
        outcome.events.last().unwrap()["payload"]["state"],
        json!("failed")
    );
    assert!(outcome.error.is_some());
}

#[test]
fn scripted_crash_reports_unknown_not_success() {
    let script = MockScript::from_json(&json!({ "crash": true }));
    let mut adapter = MockAdapter::new("ai_mock", script);
    adapter
        .create_session(Some("ses_1"), NOW_MS)
        .expect("session");
    let outcome = adapter.send("ses_1", "t_1", "go", NOW_MS).expect("send");

    // 崩溃时结果未知：既不能报 completed，也不能报 failed
    assert_eq!(outcome.state, "unknown");
    assert_eq!(
        outcome.events.last().unwrap()["payload"]["state"],
        json!("unknown")
    );
    // 崩溃后适配器不再接受新请求
    assert!(adapter.send("ses_1", "t_2", "again", NOW_MS).is_err());
    assert!(adapter.create_session(None, NOW_MS).is_err());
}

#[test]
fn approval_flow_waits_then_resolves() {
    let script = MockScript::from_json(&json!({ "needsApproval": true }));
    let mut adapter = MockAdapter::new("ai_mock", script);
    adapter
        .create_session(Some("ses_1"), NOW_MS)
        .expect("session");
    let outcome = adapter.send("ses_1", "t_1", "go", NOW_MS).expect("send");

    assert_eq!(outcome.state, "awaiting_interaction");
    let request_id = outcome.request_id.expect("request id");
    assert_eq!(adapter.pending_interactions(), vec![request_id.clone()]);
    let interaction = outcome
        .events
        .iter()
        .find(|event| event["kind"] == json!("interaction"))
        .expect("interaction event");
    assert_eq!(interaction["payload"]["interactionKind"], json!("approval"));
    assert_eq!(interaction["payload"]["state"], json!("pending"));

    let answered = adapter
        .answer_interaction(&request_id, "allow")
        .expect("answer");
    assert_eq!(answered["resolved"], json!(true));
    assert!(adapter.pending_interactions().is_empty());
    // 已回答过的请求不能再次回答（不伪造成功）
    assert!(adapter.answer_interaction(&request_id, "allow").is_err());
}

#[test]
fn host_builds_capability_matrix_from_adapters() {
    let mut host = AdapterHost::new();
    host.register(MockAdapter::new("ai_a", MockScript::default()));
    host.register(MockAdapter::new("ai_b", MockScript::default()));
    assert_eq!(host.len(), 2);

    let matrix = host.capability_matrix();
    let rows = matrix.as_array().expect("matrix");
    assert_eq!(rows.len(), 2);
    assert_eq!(rows[0]["instanceId"], json!("ai_a"));
    assert_eq!(rows[0]["provider"], json!("mock"));
    assert_eq!(rows[1]["instanceId"], json!("ai_b"));
    assert_eq!(
        rows[0]["declaration"]["capabilities"]["turn"]["start"],
        json!(true)
    );

    assert!(host.get_mut("ai_a").is_some());
    assert!(host.get_mut("missing").is_none());
}
