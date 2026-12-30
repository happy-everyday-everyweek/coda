//! RPC 消息分派（S2-0204，契约 v1）。
//!
//! 对齐 Node `platform/core/server.mjs` 的 `handleRpc` 与 `platform/contracts/rpc.mjs`：
//! 这里只做「消息 → 响应」的纯函数式分派，不实现传输层（stdio/WebSocket），
//! 这样 TUI/GUI/Android 桥都能接同一套逻辑，也便于契约测试。
//!
//! 刻意保持的几处契约细节：
//! 1. 信封校验的顺序与 Node 一致（非对象 → jsonrpc → method），错误码随之固定；
//! 2. 无 `id` 视为通知，**返回 None**（不产生响应）；
//! 3. 未知方法必须报 `-32601`，不能退化成 internal；
//! 4. 内部错误码到 RPC 错误码的映射与 `CORE_ERROR_CODES` 逐项一致。
use serde_json::{json, Value};

use crate::{Journal, JournalError, ResumeDecision};

pub const PROTOCOL_VERSION: i64 = 1;
pub const MIN_CLIENT_PROTOCOL: i64 = 1;
pub const CORE_VERSION: &str = "0.1.0";

/// 契约 v1 的 JSON-RPC 错误码。
pub mod errors {
    pub const PARSE_ERROR: i64 = -32700;
    pub const INVALID_REQUEST: i64 = -32600;
    pub const METHOD_NOT_FOUND: i64 = -32601;
    pub const INVALID_PARAMS: i64 = -32602;
    pub const INTERNAL: i64 = -32603;
    pub const VERSION_MISMATCH: i64 = -32001;
    pub const UNAUTHORIZED: i64 = -32002;
    pub const NOT_FOUND: i64 = -32003;
    pub const CONFLICT: i64 = -32004;
    pub const EXPIRED: i64 = -32005;
    pub const UNKNOWN_RESULT: i64 = -32006;
    pub const UNSUPPORTED_CAPABILITY: i64 = -32007;
}

/// 核心方法名。版本化契约，客户端不得自造。
pub mod methods {
    pub const HELLO: &str = "core.hello";
    pub const SUBSCRIBE: &str = "core.subscribe";
    pub const RESUME: &str = "core.resume";
    pub const SNAPSHOT: &str = "core.snapshot";
    pub const DIAGNOSTICS: &str = "core.diagnostics";
    pub const COMMAND: &str = "core.command";
    pub const CAPABILITY_MATRIX: &str = "core.capabilityMatrix";
    // provisional：终端回放与成果读取（CORE-111/112），与 Node 的实现对齐。
    pub const TERMINAL_READ: &str = "core.terminal.read";
    pub const TERMINAL_LIST: &str = "core.terminal.list";
    pub const ARTIFACT_STAT: &str = "core.artifact.stat";
    pub const ARTIFACT_READ_CHUNK: &str = "core.artifact.readChunk";
    pub const ARTIFACT_GET: &str = "core.artifact.get";
}

/// JSON-RPC 2.0 请求信封（与 Node `rpcRequest` 同形）。
pub fn rpc_request(method: &str, params: Value, id: Value) -> Value {
    json!({ "jsonrpc": "2.0", "id": id, "method": method, "params": params })
}

/// 成功响应信封（与 Node `rpcResult` 同形）。
pub fn rpc_result(id: Value, result: Value) -> Value {
    // result 可能包含整份重连快照；直接移入信封，避免 json! 再复制一遍。
    let mut response = json!({ "jsonrpc": "2.0", "id": id });
    response["result"] = result;
    response
}

/// 错误响应信封（与 Node `rpcError` 同形）；`data` 为 `None` 时不带该字段。
pub fn rpc_error(id: Value, code: i64, message: &str, data: Option<Value>) -> Value {
    let mut error = json!({ "code": code, "message": message });
    if let Some(data) = data {
        if let Some(object) = error.as_object_mut() {
            object.insert("data".to_string(), data);
        }
    }
    json!({ "jsonrpc": "2.0", "id": id, "error": error })
}

/// 通知（无 id，与 Node `rpcNotification` 同形）。
pub fn rpc_notification(method: &str, params: Value) -> Value {
    json!({ "jsonrpc": "2.0", "method": method, "params": params })
}

/// 订阅推送：把事件包成 `core.event` 通知（与 Node `eventNotification` 同形）。
pub fn event_notification(event: Value, ts: &str) -> Value {
    rpc_notification("core.event", json!({ "event": event, "ts": ts }))
}

/// 是否为合法 RPC 请求（与 Node `isRpcRequest` 一致：对象 + jsonrpc==="2.0" +
/// method 为字符串 + 存在 id 字段；无 id 即通知，返回 false）。
pub fn is_rpc_request(message: &Value) -> bool {
    message.is_object()
        && message.get("jsonrpc").and_then(Value::as_str) == Some("2.0")
        && message.get("method").and_then(Value::as_str).is_some()
        && message.get("id").is_some()
}

/// 校验客户端协议版本；不合法返回 `{ok:false, code, message}`（与 Node `checkProtocolVersion` 同形）。
pub fn check_protocol_version(client_version: &Value) -> Value {
    let valid = matches!(client_version.as_i64(), Some(v) if (MIN_CLIENT_PROTOCOL..=PROTOCOL_VERSION).contains(&v));
    if valid {
        return json!({ "ok": true });
    }
    let display = match client_version {
        Value::String(text) => text.clone(),
        Value::Number(number) => number.to_string(),
        other => other.to_string(),
    };
    json!({
        "ok": false,
        "code": errors::VERSION_MISMATCH,
        "message": format!("unsupported protocol version {display}"),
    })
}

/// 欢迎帧（与 Node `welcome` 同形）：`{ protocolVersion, coreVersion, ...auth, ts }`。
/// 注意 spread 顺序与 Node 一致——`auth` 可覆盖前两个固定字段，`ts` 最终覆盖。
pub fn welcome(auth: Option<Value>, ts: &str) -> Value {
    let mut out = serde_json::Map::new();
    out.insert("protocolVersion".to_string(), json!(PROTOCOL_VERSION));
    out.insert("coreVersion".to_string(), json!(CORE_VERSION));
    if let Some(Value::Object(map)) = auth {
        for (key, value) in map {
            out.insert(key, value);
        }
    }
    out.insert("ts".to_string(), json!(ts));
    Value::Object(out)
}

/// 内部错误码 → RPC 错误码，与 Node `CORE_ERROR_CODES` 逐项一致。
pub fn rpc_code_for(core_code: &str) -> i64 {
    match core_code {
        "INVALID_ARGUMENT" => errors::INVALID_PARAMS,
        "METHOD_NOT_FOUND" => errors::METHOD_NOT_FOUND,
        "VERSION_MISMATCH" => errors::VERSION_MISMATCH,
        "UNAUTHORIZED" => errors::UNAUTHORIZED,
        "NOT_FOUND" => errors::NOT_FOUND,
        "CONFLICT" => errors::CONFLICT,
        "EXPIRED" => errors::EXPIRED,
        "UNKNOWN_RESULT" => errors::UNKNOWN_RESULT,
        "UNSUPPORTED_CAPABILITY" => errors::UNSUPPORTED_CAPABILITY,
        // INTERNAL 与 CLOSED 都落到 -32603。
        _ => errors::INTERNAL,
    }
}

fn rpc_error_core(id: Value, code: i64, message: &str, core_code: Option<&str>) -> Value {
    let mut error = json!({ "code": code, "message": message });
    if let Some(core_code) = core_code {
        error["data"] = json!({ "coreCode": core_code });
    }
    json!({ "jsonrpc": "2.0", "id": id, "error": error })
}

fn validation(message: &str) -> Value {
    rpc_error_core(
        Value::Null,
        errors::INVALID_REQUEST,
        message,
        Some("INVALID_ARGUMENT"),
    )
}

/// 分派一条消息。
///
/// 返回 `None` 表示这条消息是通知（无 `id`），不产生响应——
/// 与 Node 的 `if (msg.id === undefined) return null` 等价。
pub fn handle(journal: &Journal, message: &Value) -> Option<Value> {
    handle_with(
        &crate::services::CoreServices::journal_only(journal),
        message,
    )
}

/// 可变分派：`core.command` 会写收据与投影，需要可变借用。
pub fn handle_mut(
    services: &mut crate::services::CoreServices<'_>,
    message: &Value,
) -> Option<Value> {
    handle_mut_with(services, None, None, message)
}

/// 可变分派 + 可变成果存储（`core.command` 的 `artifact.put` 需要）。
pub fn handle_mut_with(
    services: &mut crate::services::CoreServices<'_>,
    artifacts: Option<&mut crate::artifacts::ArtifactStore>,
    host: Option<&mut crate::adapter::AdapterHost>,
    message: &Value,
) -> Option<Value> {
    let readonly = crate::services::CoreServices {
        journal: services.journal,
        terminal: services.terminal,
        artifacts: services.artifacts,
        adapters: services.adapters.clone(),
    };
    dispatch(Some(services), artifacts, host, &readonly, message)
}

/// 带服务容器的分派。终端/成果未接上时，对应方法明确报不可用。
pub fn handle_with(services: &crate::services::CoreServices<'_>, message: &Value) -> Option<Value> {
    dispatch(None, None, None, services, message)
}

fn dispatch(
    mutable: Option<&mut crate::services::CoreServices<'_>>,
    artifacts: Option<&mut crate::artifacts::ArtifactStore>,
    host: Option<&mut crate::adapter::AdapterHost>,
    services: &crate::services::CoreServices<'_>,
    message: &Value,
) -> Option<Value> {
    let journal = services.journal;
    let Some(object) = message.as_object() else {
        return Some(validation("request must be a JSON object"));
    };
    let id = object.get("id").cloned();
    if object.get("jsonrpc").and_then(Value::as_str) != Some("2.0") {
        return Some(validation_with_id(id, "jsonrpc must be '2.0'"));
    }
    let Some(method) = object.get("method").and_then(Value::as_str) else {
        return Some(validation_with_id(id, "method is required"));
    };
    // 通知：没有 id 就不回包。
    let id = id?;
    let params = object
        .get("params")
        .filter(|value| value.is_object())
        .cloned()
        .unwrap_or_else(|| json!({}));

    Some(match method {
        methods::HELLO => hello(id, &params),
        methods::RESUME => reconnect(services, id, &params, false),
        methods::SNAPSHOT => snapshot_response(services, id, &params),
        methods::SUBSCRIBE => reconnect(services, id, &params, true),
        methods::DIAGNOSTICS => diagnostics(journal, id),
        methods::COMMAND => match mutable {
            Some(mutable) => command(mutable, artifacts, host, id, &params),
            None => rpc_error_core(
                id,
                errors::UNSUPPORTED_CAPABILITY,
                "core.command requires a mutable core (not available in read-only dispatch)",
                Some("UNSUPPORTED_CAPABILITY"),
            ),
        },
        methods::CAPABILITY_MATRIX => rpc_result(
            id,
            json!({
                "matrix": services.capability_matrix(),
                "protocolVersion": PROTOCOL_VERSION,
            }),
        ),
        methods::TERMINAL_LIST => terminal_list(services, id),
        methods::TERMINAL_READ => terminal_read(services, id, &params),
        methods::ARTIFACT_STAT => artifact_stat(services, id, &params),
        methods::ARTIFACT_READ_CHUNK => artifact_read_chunk(services, id, &params),
        methods::ARTIFACT_GET => artifact_get(services, id, &params),
        other => rpc_error_core(
            id,
            errors::METHOD_NOT_FOUND,
            &format!("unknown method: {other}"),
            Some("METHOD_NOT_FOUND"),
        ),
    })
}

fn validation_with_id(id: Option<Value>, message: &str) -> Value {
    rpc_error_core(
        id.unwrap_or(Value::Null),
        errors::INVALID_REQUEST,
        message,
        Some("INVALID_ARGUMENT"),
    )
}

/// `core.hello`：版本协商 + capabilities。
fn hello(id: Value, params: &Value) -> Value {
    let requested = params
        .get("protocolVersion")
        .and_then(Value::as_i64)
        .unwrap_or(PROTOCOL_VERSION);
    if requested < MIN_CLIENT_PROTOCOL || requested > PROTOCOL_VERSION {
        return rpc_error_core(
            id,
            errors::VERSION_MISMATCH,
            &format!("unsupported protocol version {requested}"),
            Some("VERSION_MISMATCH"),
        );
    }
    rpc_result(
        id,
        json!({
            "protocolVersion": PROTOCOL_VERSION,
            "coreVersion": CORE_VERSION,
            "clientType": params
                .get("clientType")
                .or_else(|| params.get("client"))
                .and_then(Value::as_str)
                .unwrap_or("unknown"),
            "capabilities": { "snapshot": true, "resume": true, "events": true },
        }),
    )
}

/// `core.subscribe` 和 `core.resume` 共用游标、事件分页与缺口快照（C-01）。
/// 区别是订阅从 0 开始要给基线，而 resume 从 0 开始可以回放第一条事件。
fn reconnect(
    services: &crate::services::CoreServices<'_>,
    id: Value,
    params: &Value,
    subscribe: bool,
) -> Value {
    let journal = services.journal;
    let from_seq = match params.get("fromSeq").and_then(Value::as_i64) {
        Some(seq) if seq >= 0 => seq,
        None if subscribe => 0,
        _ if subscribe => return invalid_params(id, "fromSeq must be a non-negative integer"),
        _ => return invalid_params(id, "resume requires a non-negative integer params.fromSeq"),
    };
    let session_id = params.get("sessionId").and_then(Value::as_str);
    if let Some(session_id) = session_id {
        match journal.session_last_seq(session_id) {
            Ok(None) => {
                return rpc_error_core(
                    id,
                    errors::NOT_FOUND,
                    &format!("unknown session: {session_id}"),
                    Some("NOT_FOUND"),
                )
            }
            Ok(Some(_)) => {}
            Err(error) => return journal_error(id, error),
        }
    }
    let limit = params
        .get("limit")
        .and_then(Value::as_i64)
        .map(|n| n.max(1));
    let gap = if subscribe && from_seq == 0 {
        None
    } else {
        match journal.check_resume(from_seq, session_id) {
            Ok(ResumeDecision::Snapshot { reason, .. }) => Some(reason),
            Ok(ResumeDecision::Replay {
                reason, latest_seq, ..
            }) => {
                let limit = limit.unwrap_or(1000);
                let events = match session_id {
                    Some(session_id) => journal.read_session_since(session_id, from_seq, limit),
                    None => journal.read_since(from_seq, limit),
                };
                let events = match events {
                    Ok(events) => events,
                    Err(error) => return journal_error(id, error),
                };
                let next_seq = events.last().map(|event| event.seq).unwrap_or(latest_seq);
                // 不能给连续回放添加 gap:false：客户端按字段是否存在区分快照。
                let mut result = json!({
                    "type": "events",
                    "reason": reason.as_str(),
                    "fromSeq": from_seq,
                    "seq": next_seq,
                    "latestSeq": latest_seq,
                    "nextSeq": next_seq,
                    "events": events.iter().map(event_json).collect::<Vec<_>>(),
                    "hasMore": next_seq < latest_seq,
                });
                if subscribe {
                    result["resumed"] = json!(true);
                }
                return rpc_result(id, result);
            }
            Err(error) => return journal_error(id, error),
        }
    };
    let mut result = match snapshot_result(services, limit.unwrap_or(200), session_id) {
        Ok(result) => result,
        Err(error) => return journal_error(id, error),
    };
    if let Some(reason) = gap {
        result["reason"] = json!(reason.as_str());
        result["fromSeq"] = json!(from_seq);
        result["gap"] = json!(true);
        if subscribe {
            result["resumed"] = json!(false);
        }
    } else {
        result["subscribed"] = json!(true);
        result["push"] = json!("events");
    }
    rpc_result(id, result)
}

/// `core.diagnostics`：运维/排障用的核心自述。
///
/// 只报这一层**真的知道**的字段：版本、pid、schema 版本、游标、各投影行数与命令状态统计。
/// Node 还会并入 notifications/terminals/supervised/adapters/lifecycle 等来自其他模块的信息，
/// 那些模块（S2-0205）在 Rust 侧尚未移植，这里如实给 `null` / `[]`——
/// 宁可在字段上暴露「没有」，也不要编一个看起来健康的值。
fn diagnostics(journal: &Journal, id: Value) -> Value {
    let counts = match journal.projection_counts() {
        Ok(counts) => counts,
        Err(error) => return journal_error(id, error),
    };
    let schema_version = match journal.schema_version() {
        Ok(version) => version,
        Err(error) => return journal_error(id, error),
    };
    let commands = match journal.command_counts_by_state() {
        Ok(commands) => commands,
        Err(error) => return journal_error(id, error),
    };
    let seq = match journal.last_seq() {
        Ok(seq) => seq,
        Err(error) => return journal_error(id, error),
    };
    let commands: serde_json::Map<String, Value> = commands
        .into_iter()
        .map(|(state, count)| (state, json!(count)))
        .collect();

    rpc_result(
        id,
        json!({
            "coreVersion": CORE_VERSION,
            "protocolVersion": PROTOCOL_VERSION,
            "pid": std::process::id(),
            "schemaVersion": schema_version,
            "seq": seq,
            "counts": {
                "events": counts.events,
                "latestSeq": counts.latest_seq,
                "sessions": counts.sessions,
                "runs": counts.runs,
                "turns": counts.turns,
                "interactions": counts.interactions,
                "artifacts": counts.artifacts,
                "notifications": counts.notifications,
            },
            "commands": commands,
            // 以下来自尚未移植的模块（S2-0205），显式置空而不是伪造。
            "notifications": Value::Null,
            "terminals": json!([]),
            "supervised": json!([]),
            "adapters": json!([]),
            "recovery": Value::Null,
            "lifecycle": Value::Null,
        }),
    )
}

/// `core.snapshot`：无 sessionId 给会话列表，有 sessionId 给该会话投影。
fn snapshot_response(
    services: &crate::services::CoreServices<'_>,
    id: Value,
    params: &Value,
) -> Value {
    let limit = params.get("limit").and_then(Value::as_i64).unwrap_or(200);
    if limit < 1 {
        return invalid_params(id, "limit must be a positive integer");
    }
    let session_id = params.get("sessionId").and_then(Value::as_str);
    match snapshot_result(services, limit, session_id) {
        Ok(result) => rpc_result(id, result),
        Err(error) => journal_error(id, error),
    }
}

/// 显式快照、首次订阅和断点缺口都必须给客户端同一份可用基线。
fn snapshot_result(
    services: &crate::services::CoreServices<'_>,
    limit: i64,
    session_id: Option<&str>,
) -> Result<Value, JournalError> {
    let base = snapshot(services.journal, &crate::time::now_iso(), limit, session_id)?;
    let snapshot = enriched_snapshot(services, base, limit, session_id)?;
    let mut result = json!({ "type": "snapshot", "seq": snapshot["seq"] });
    result["snapshot"] = snapshot;
    Ok(result)
}

/// 富化快照：补齐客户端直接插值的字段（node/environment/workspace/agent）与
/// 最近消息、审批/提问、能力矩阵、终端与成果。
///
/// 不富化的快照只有 id，客户端只能显示 `dev_1`、`env_1` 这样的内部标识。
fn enriched_snapshot(
    services: &crate::services::CoreServices<'_>,
    base: Value,
    limit: i64,
    session_id: Option<&str>,
) -> Result<Value, JournalError> {
    let journal = services.journal;
    let mut out = base;

    let sessions: Vec<Value> = out["sessions"]
        .as_array()
        .into_iter()
        .flatten()
        .map(|session| enrich_session(journal, session))
        .collect();

    // 终端：只带该会话的，输出最多 20k，超出标 truncated
    let terminals: Vec<Value> = match services.terminal {
        Some(terminal) => terminal
            .list()
            .into_iter()
            .filter(|view| {
                session_id
                    .map(|id| view["sessionId"] == json!(id))
                    .unwrap_or(true)
            })
            .take(50)
            .map(|view| {
                let id = view["id"].as_str().unwrap_or_default().to_string();
                let bytes = view["bytes"].as_u64().unwrap_or(0);
                let mut output = String::new();
                let mut truncated = view["truncated"].as_bool().unwrap_or(false);
                let offset = bytes.saturating_sub(20_000);
                if let Ok(replay) = terminal.read(&id, offset, Some(20_000)) {
                    for chunk in replay["chunks"].as_array().cloned().unwrap_or_default() {
                        output.push_str(chunk["data"].as_str().unwrap_or_default());
                    }
                    truncated = truncated || replay["truncated"].as_bool().unwrap_or(false);
                }
                let mut summary = view.clone();
                summary["output"] = json!(output);
                summary["fullLength"] = json!(bytes.max(output.len() as u64));
                summary["truncated"] = json!(truncated);
                summary
            })
            .collect(),
        None => Vec::new(),
    };

    // 与 Node makeSnapshot 一致：会话内保留事件窗口中的各条消息（含流式增量），
    // 全局只取最近的消息事件，不能从某个会话的游标推断全局消息窗口。
    let (messages, interactions, artifacts, current) = if let Some(id) = session_id {
        let projection = &out["session"];
        let rows = |key: &str| projection[key].as_array().into_iter().flatten();
        let messages = rows("events")
            .map(|event| &event["payload"]["message"])
            .filter(|message| message.is_object())
            .cloned()
            .collect();
        let interactions = rows("interactions")
            .map(|request| enrich_interaction(request, Some(id)))
            .collect();
        let artifacts = rows("artifacts")
            .map(|record| enrich_artifact(record, None, None))
            .collect();
        (
            messages,
            interactions,
            artifacts,
            projection["session"]["model"].clone(),
        )
    } else {
        let messages = journal.recent_messages(limit.saturating_mul(2).clamp(50, 500))?;
        let interactions = journal
            .snapshot_interactions(None)?
            .iter()
            .map(|request| enrich_interaction(request, None))
            .collect();
        let artifacts = services
            .artifacts
            .into_iter()
            .flat_map(|store| store.list(None))
            .take(100)
            .map(|record| enrich_artifact(&record, None, None))
            .collect();
        // buildModels 固定查看最近 200 个会话，不随客户端的列表分页缩小。
        let current_model = |sessions: &[Value]| {
            sessions
                .iter()
                .find_map(|session| {
                    session["model"]
                        .as_str()
                        .filter(|m| !m.is_empty())
                        .map(Value::from)
                })
                .unwrap_or(Value::Null)
        };
        let current = if limit == 200 {
            current_model(&sessions)
        } else {
            current_model(&journal.list_sessions(200)?)
        };
        (messages, interactions, artifacts, current)
    };

    out["protocolVersion"] = json!(PROTOCOL_VERSION);
    out["sessions"] = Value::Array(sessions);
    out["terminals"] = Value::Array(terminals);
    out["artifacts"] = Value::Array(artifacts);
    out["messages"] = Value::Array(messages);
    out["interactions"] = Value::Array(interactions);
    out["models"] = json!({ "current": current, "options": [] });
    out["capabilities"] = json!({
        "protocolVersion": PROTOCOL_VERSION,
        "instances": services.capability_matrix(),
    });
    // 通知服务尚未接入。
    out["notifications"] = json!([]);
    Ok(out)
}

/// 按 Node normalizePayload("interaction") 展开审批/提问状态和子 Agent 来源。
fn enrich_interaction(request: &Value, session_id: Option<&str>) -> Value {
    let mut out = request.clone();
    let source = request
        .get("source")
        .filter(|v| !v.is_null())
        .cloned()
        .unwrap_or_else(|| json!({}));
    let state = request["state"].as_str().unwrap_or("pending");
    let status = match state {
        "answered" | "expired" | "superseded" | "cancelled" => state,
        _ => "pending",
    };
    out["state"] = json!(state);
    out["status"] = json!(status);
    if out["kind"].is_null() {
        out["kind"] = request["interactionKind"]
            .as_str()
            .unwrap_or("approval")
            .into();
    }
    if !out["options"].is_array() {
        out["options"] = json!([]);
    }
    for (key, default) in [
        ("sessionId", json!(session_id)),
        ("prompt", json!("")),
        ("answer", Value::Null),
        ("expiresAt", Value::Null),
        ("providerRequestId", Value::Null),
        ("subagentName", source["subagentName"].clone()),
        ("subagentId", source["subagentId"].clone()),
        ("origin", source["origin"].as_str().unwrap_or("main").into()),
    ] {
        if out[key].is_null() {
            out[key] = default;
        }
    }
    if out["subagentName"].as_str().unwrap_or_default().is_empty() {
        out["subagentName"] = Value::Null;
    }
    out["source"] = source;
    out
}

/// 会话富化：把内部 id 换成客户端要显示的名字，并附上对象详情。
fn enrich_session(journal: &Journal, session: &Value) -> Value {
    let node_id = session.get("nodeId").and_then(Value::as_str);
    let environment_id = session.get("environmentId").and_then(Value::as_str);
    let workspace_id = session.get("workspaceId").and_then(Value::as_str);

    let node_object = node_id.and_then(|id| journal.get_object("device", id).ok().flatten());
    let environment_object =
        environment_id.and_then(|id| journal.get_object("environment", id).ok().flatten());
    let workspace_object =
        workspace_id.and_then(|id| journal.get_object("workspace", id).ok().flatten());

    let node = node_object
        .as_ref()
        .and_then(|object| object.get("name").cloned())
        .or_else(|| node_id.map(|id| json!(id)))
        .unwrap_or(Value::Null);
    let environment = environment_object
        .as_ref()
        .and_then(|object| object.get("name").cloned())
        .or_else(|| environment_id.map(|id| json!(id)))
        .unwrap_or(Value::Null);
    let workspace = workspace_object
        .as_ref()
        .and_then(|object| object.get("path").cloned())
        .unwrap_or(Value::Null);

    let mut out = session.clone();
    out["sessionId"] = session.get("id").cloned().unwrap_or(Value::Null);
    out["node"] = node;
    out["environment"] = environment;
    out["workspace"] = workspace;
    out["nodeObject"] = node_object.unwrap_or(Value::Null);
    out["environmentObject"] = environment_object.unwrap_or(Value::Null);
    out["workspaceObject"] = workspace_object.unwrap_or(Value::Null);
    // agent 展示字段：provider + version，例如 "claude 2.0"
    let agent = session
        .get("agentInstanceId")
        .and_then(Value::as_str)
        .map(|id| json!(id))
        .unwrap_or(Value::Null);
    out["agent"] = agent;
    out["agentObject"] = session
        .get("agentInstanceId")
        .map(|id| json!({ "id": id }))
        .unwrap_or(Value::Null);
    out["capabilities"] = session.get("capabilities").cloned().unwrap_or(Value::Null);
    out["models"] = json!({
        "current": session.get("model").cloned().unwrap_or(Value::Null),
        "options": [],
    });
    out
}

fn invalid_params(id: Value, message: &str) -> Value {
    rpc_error_core(
        id,
        errors::INVALID_PARAMS,
        message,
        Some("INVALID_ARGUMENT"),
    )
}

/// 事件的线上形状，与 Node `readSince` 的返回一致。
fn event_json(event: &crate::StoredEvent) -> Value {
    json!({
        "id": event.id,
        "seq": event.seq,
        "kind": event.kind,
        "sessionId": event.session_id,
        "ts": event.ts,
        "payload": event.payload,
    })
}

fn journal_error(id: Value, error: JournalError) -> Value {
    match error {
        JournalError::Validation(message) => rpc_error_core(
            id,
            errors::INVALID_PARAMS,
            &message,
            Some("INVALID_ARGUMENT"),
        ),
        JournalError::DuplicateId(message) => {
            rpc_error_core(id, errors::CONFLICT, &message, Some("CONFLICT"))
        }
        JournalError::Gap { expected, actual } => rpc_error_core(
            id,
            errors::CONFLICT,
            &format!("event log gap: expected seq {expected}, got {actual}"),
            Some("CONFLICT"),
        ),
        JournalError::Storage(message) => {
            rpc_error_core(id, errors::INTERNAL, &message, Some("INTERNAL"))
        }
    }
}

/// `core.snapshot` 的响应：
/// 无 sessionId 时给会话列表；有 sessionId 时给该会话的完整投影。
///
/// 形状照抄 Node `journal.snapshot`（version/seq/generatedAt/sessions[/session]）。
/// `generatedAt` 由调用方注入，这样同一批事件能被反复生成同一个快照——可对拍。
pub fn snapshot(
    journal: &Journal,
    generated_at: &str,
    limit: i64,
    session_id: Option<&str>,
) -> Result<Value, JournalError> {
    let limit = limit.max(1);
    match session_id {
        Some(session_id) => {
            let session = journal.session_view(session_id)?;
            let last_seq = session
                .as_ref()
                .and_then(|s| s["lastSeq"].as_i64())
                .unwrap_or(0);
            let mut projection = json!({
                "sessionId": session_id, "session": session, "lastSeq": last_seq,
                "runs": [], "turns": [], "interactions": [], "artifacts": [], "events": [],
            });
            if session.is_some() {
                // Node sessionProjection 固定使用最后 200 个全局 seq 内的本会话事件。
                let events =
                    journal.read_session_since(session_id, (last_seq - 200).max(0), 200)?;
                projection["events"] = Value::Array(events.iter().map(event_json).collect());
                projection["runs"] = Value::Array(journal.list_runs(session_id)?);
                projection["turns"] = Value::Array(journal.list_turns(session_id)?);
                projection["interactions"] =
                    Value::Array(journal.snapshot_interactions(Some(session_id))?);
                projection["artifacts"] = Value::Array(journal.list_artifacts(session_id)?);
            }
            let mut result = json!({
                "version": 1,
                "seq": last_seq,
                "generatedAt": generated_at,
                "sessionId": session_id,
                "sessions": session.into_iter().collect::<Vec<_>>(),
            });
            result["session"] = projection;
            Ok(result)
        }
        None => Ok(json!({
            "version": 1,
            "seq": journal.last_seq()?,
            "generatedAt": generated_at,
            "sessions": journal.list_sessions(limit)?,
        })),
    }
}

/* ------------------------------------------------------- 终端与成果 RPC */

fn unavailable(id: Value, what: &str) -> Value {
    // 明确报不可用，而不是返回空结果：空列表会让客户端以为「确实没有」。
    rpc_error_core(
        id,
        errors::UNSUPPORTED_CAPABILITY,
        &format!("{what} service is not attached to this core"),
        Some("UNSUPPORTED_CAPABILITY"),
    )
}

fn terminal_list(services: &crate::services::CoreServices<'_>, id: Value) -> Value {
    let Some(terminal) = services.terminal else {
        return unavailable(id, "terminal");
    };
    rpc_result(
        id,
        json!({
            "terminals": terminal.list(),
            "capabilities": crate::terminal::TerminalService::capabilities(),
        }),
    )
}

fn terminal_read(services: &crate::services::CoreServices<'_>, id: Value, params: &Value) -> Value {
    let Some(terminal) = services.terminal else {
        return unavailable(id, "terminal");
    };
    let terminal_id = params
        .get("terminalId")
        .or_else(|| params.get("id"))
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_string();
    if terminal_id.is_empty() {
        return rpc_error_core(
            id,
            errors::INVALID_PARAMS,
            "core.terminal.read requires params.terminalId",
            Some("INVALID_ARGUMENT"),
        );
    }
    let from_offset = params
        .get("fromOffset")
        .and_then(Value::as_u64)
        .unwrap_or(0);
    let max_bytes = params
        .get("maxBytes")
        .and_then(Value::as_u64)
        .map(|value| value as usize);
    match terminal.read(&terminal_id, from_offset, max_bytes) {
        Ok(replay) => {
            let view = terminal
                .list()
                .into_iter()
                .find(|terminal| terminal["id"] == json!(terminal_id));
            let mut out = replay;
            out["terminalId"] = json!(terminal_id);
            out["terminal"] = view.unwrap_or(Value::Null);
            out["capabilities"] = crate::terminal::TerminalService::capabilities();
            rpc_result(id, out)
        }
        Err(error) => rpc_error_core(id, errors::NOT_FOUND, &error.to_string(), Some("NOT_FOUND")),
    }
}

fn artifact_id(params: &Value, method: &str) -> Result<String, Value> {
    let id = params
        .get("artifactId")
        .or_else(|| params.get("id"))
        .and_then(Value::as_str)
        .unwrap_or_default();
    if id.is_empty() {
        return Err(json!(format!("{method} requires params.artifactId")));
    }
    Ok(id.to_string())
}

/// 成果富化：补齐客户端展示需要的派生字段，对齐 Node `enrichArtifact`。
///
/// 客户端直接插值 `node`/`environment`/`kind`，缺失会显示成空白；
/// `meta` 是 `metadata` 的历史别名，老客户端还在读它。
fn enrich_artifact(raw: &Value, node_name: Option<&str>, environment_name: Option<&str>) -> Value {
    let metadata = raw
        .get("metadata")
        .filter(|value| value.is_object())
        .cloned()
        .unwrap_or_else(|| json!({}));
    let mut out = raw.clone();
    let kind = raw
        .get("kind")
        .cloned()
        .or_else(|| metadata.get("kind").cloned())
        .unwrap_or_else(|| json!("file"));
    let node = raw
        .get("node")
        .cloned()
        .or_else(|| raw.get("nodeId").cloned())
        .or_else(|| node_name.map(|name| json!(name)))
        .unwrap_or(Value::Null);
    let environment = raw
        .get("environment")
        .cloned()
        .or_else(|| environment_name.map(|name| json!(name)))
        .unwrap_or(Value::Null);
    out["kind"] = kind;
    out["node"] = node;
    out["environment"] = environment;
    out["meta"] = raw.get("meta").cloned().unwrap_or_else(|| metadata.clone());
    if out.get("chunkSize").is_none() {
        out["chunkSize"] = Value::Null;
    }
    if out.get("chunkCount").is_none() {
        out["chunkCount"] = Value::Null;
    }
    if out.get("available").is_none() {
        out["available"] = Value::Null;
    }
    if out.get("cachePath").is_none() {
        out["cachePath"] = Value::Null;
    }
    // diff/content 只在不大时才内联：几 MB 的 diff 塞进列表响应会拖垮客户端。
    for key in ["diff", "content"] {
        let inline = raw
            .get(key)
            .and_then(Value::as_str)
            .map(|value| value.len() <= 20_000)
            .unwrap_or(false);
        let from_meta = metadata
            .get(key)
            .and_then(Value::as_str)
            .map(|value| value.len() <= 20_000)
            .unwrap_or(false);
        if inline {
            continue;
        }
        if from_meta {
            out[key] = metadata[key].clone();
        } else {
            out.as_object_mut().map(|object| object.remove(key));
        }
    }
    out
}

fn artifact_stat(services: &crate::services::CoreServices<'_>, id: Value, params: &Value) -> Value {
    let Some(artifacts) = services.artifacts else {
        return unavailable(id, "artifact");
    };
    let artifact_id = match artifact_id(params, "core.artifact.stat") {
        Ok(value) => value,
        Err(message) => {
            return rpc_error_core(
                id,
                errors::INVALID_PARAMS,
                message.as_str().unwrap_or_default(),
                Some("INVALID_ARGUMENT"),
            )
        }
    };
    match artifacts.stat(&artifact_id) {
        Ok(artifact) => rpc_result(
            id,
            json!({ "artifact": enrich_artifact(&artifact, None, None) }),
        ),
        Err(error) => rpc_error_core(id, errors::NOT_FOUND, &error.to_string(), Some("NOT_FOUND")),
    }
}

fn artifact_read_chunk(
    services: &crate::services::CoreServices<'_>,
    id: Value,
    params: &Value,
) -> Value {
    let Some(artifacts) = services.artifacts else {
        return unavailable(id, "artifact");
    };
    let artifact_id = match artifact_id(params, "core.artifact.readChunk") {
        Ok(value) => value,
        Err(message) => {
            return rpc_error_core(
                id,
                errors::INVALID_PARAMS,
                message.as_str().unwrap_or_default(),
                Some("INVALID_ARGUMENT"),
            )
        }
    };
    let index = params
        .get("index")
        .or_else(|| params.get("chunk"))
        .and_then(Value::as_u64)
        .unwrap_or(0);
    match artifacts.read_chunk(&artifact_id, index) {
        Ok(chunk) => {
            // 线上传 base64：JSON 里塞字节数组会让体积翻好几倍。
            let data: Vec<u8> = chunk["data"]
                .as_array()
                .map(|values| {
                    values
                        .iter()
                        .filter_map(|value| value.as_u64().map(|byte| byte as u8))
                        .collect()
                })
                .unwrap_or_default();
            rpc_result(
                id,
                json!({
                    "artifactId": chunk["artifactId"],
                    "index": chunk["index"],
                    "offset": chunk["offset"],
                    "length": chunk["length"],
                    "last": chunk["last"],
                    "chunkCount": chunk["chunkCount"],
                    "sha256": chunk["sha256"],
                    "dataBase64": base64(&data),
                }),
            )
        }
        Err(error) => rpc_error_core(id, errors::NOT_FOUND, &error.to_string(), Some("NOT_FOUND")),
    }
}

fn artifact_get(services: &crate::services::CoreServices<'_>, id: Value, params: &Value) -> Value {
    let Some(artifacts) = services.artifacts else {
        return unavailable(id, "artifact");
    };
    let artifact_id = match artifact_id(params, "core.artifact.get") {
        Ok(value) => value,
        Err(message) => {
            return rpc_error_core(
                id,
                errors::INVALID_PARAMS,
                message.as_str().unwrap_or_default(),
                Some("INVALID_ARGUMENT"),
            )
        }
    };
    let record = match artifacts.stat(&artifact_id) {
        Ok(record) => record,
        Err(error) => {
            return rpc_error_core(id, errors::NOT_FOUND, &error.to_string(), Some("NOT_FOUND"))
        }
    };
    let available = record["available"].as_bool().unwrap_or(false);
    // 单次最多 1 MiB：防止一次调用把内存打爆。
    let max_bytes = params
        .get("maxBytes")
        .and_then(Value::as_u64)
        .map(|value| (value as usize).min(1024 * 1024))
        .unwrap_or(256 * 1024);
    let size = record["size"].as_u64().unwrap_or(0);
    let content = if available {
        match artifacts.read_range(&artifact_id, 0, max_bytes as u64) {
            Ok(bytes) => Some(String::from_utf8_lossy(&bytes).to_string()),
            Err(_) => None,
        }
    } else {
        None
    };
    rpc_result(
        id,
        json!({
            "artifact": enrich_artifact(&record, None, None),
            "content": content,
            "truncated": available && size > max_bytes as u64,
            "sha256": record["sha256"],
        }),
    )
}

/// 标准 base64（无换行）。用例里有已知向量，防止编码错位。
pub fn base64(data: &[u8]) -> String {
    const TABLE: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::with_capacity(data.len().div_ceil(3) * 4);
    for chunk in data.chunks(3) {
        let byte0 = chunk[0] as u32;
        let byte1 = *chunk.get(1).unwrap_or(&0) as u32;
        let byte2 = *chunk.get(2).unwrap_or(&0) as u32;
        let triple = (byte0 << 16) | (byte1 << 8) | byte2;
        out.push(TABLE[(triple >> 18) as usize & 0x3f] as char);
        out.push(TABLE[(triple >> 12) as usize & 0x3f] as char);
        out.push(if chunk.len() > 1 {
            TABLE[(triple >> 6) as usize & 0x3f] as char
        } else {
            '='
        });
        out.push(if chunk.len() > 2 {
            TABLE[triple as usize & 0x3f] as char
        } else {
            '='
        });
    }
    out
}

/// `core.command`：归一化 → 收据状态机 → 处理器。
///
/// 客户端既读顶层常用字段（`artifactId`/`terminalId` 等），也读完整 `result`。
fn command(
    services: &mut crate::services::CoreServices<'_>,
    artifacts: Option<&mut crate::artifacts::ArtifactStore>,
    host: Option<&mut crate::adapter::AdapterHost>,
    id: Value,
    params: &Value,
) -> Value {
    let normalized = match crate::commands::normalize(params) {
        Ok(value) => value,
        Err(error) => {
            return rpc_error_core(
                id,
                errors::INVALID_PARAMS,
                &error.message,
                Some("INVALID_ARGUMENT"),
            )
        }
    };
    let now = crate::time::now_iso();
    match crate::commands::dispatch_with(services, artifacts, host, &normalized, &now) {
        Ok(outcome) => {
            let mut result = json!({
                "commandId": outcome.receipt["commandId"],
                "kind": outcome.receipt["kind"],
                "state": outcome.receipt["state"],
                "receipt": outcome.receipt,
                "result": outcome.result,
                "deduped": outcome.deduped,
            });
            // 顶层常用字段：客户端不必解包 result 就能拿到 id
            if let Some(flat) = outcome.result.as_object() {
                for key in [
                    "sessionId",
                    "turnId",
                    "terminalId",
                    "artifactId",
                    "interactionId",
                    "workspaceId",
                    "model",
                    "duplicate",
                    "stopped",
                    "reason",
                ] {
                    if let Some(value) = flat.get(key) {
                        result[key] = value.clone();
                    }
                }
            }
            rpc_result(id, result)
        }
        Err(error) => rpc_error_core(
            id,
            rpc_code_for(error.code),
            &error.message,
            Some(error.code),
        ),
    }
}
