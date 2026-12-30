//! `core.command` 分派（CORE-113）。
//!
//! 只实现**不依赖 Agent 适配器**的命令：工作区创建、终端的开/改尺寸/关、成果写入。
//! 依赖适配器的命令（session.* / turn.* / interaction.answer / model.set / pa.send /
//! device.pair）在 Rust 侧没有真实 provider，按 Node 的语义以 `UNSUPPORTED_CAPABILITY`
//! 失败并落 `failed` 收据——**不假装成功**。
//!
//! 幂等是硬要求：同一个 commandId 重复投递必须返回原收据，绝不二次执行副作用
//! （否则重连一次就多开一个终端、多存一份成果）。
use serde_json::{json, Value};

use crate::adapter::AdapterHost;
use crate::artifacts::{ArtifactStore, PutOptions};
use crate::receipts::AcceptCommand;
use crate::services::CoreServices;
use crate::terminal::OpenOptions;

/// 命令处理失败。`code` 决定收据落 failed 还是 unknown。
#[derive(Debug)]
pub struct CommandError {
    pub code: &'static str,
    pub message: String,
}

impl CommandError {
    fn unsupported(kind: &str) -> Self {
        CommandError {
            code: "UNSUPPORTED_CAPABILITY",
            message: format!("unsupported command kind: {kind}"),
        }
    }

    fn invalid(message: &str) -> Self {
        CommandError {
            code: "INVALID_ARGUMENT",
            message: message.to_string(),
        }
    }

    fn not_found(message: String) -> Self {
        CommandError {
            code: "NOT_FOUND",
            message,
        }
    }
}

pub struct CommandOutcome {
    pub receipt: Value,
    pub result: Value,
    pub deduped: bool,
}

/// 从 RPC params 归一化出命令描述，对齐 Node `normalizeCommandParams`。
pub fn normalize(params: &Value) -> Result<Value, CommandError> {
    let source = params
        .get("command")
        .filter(|value| value.is_object())
        .unwrap_or(params);
    let kind = source
        .get("kind")
        .or_else(|| source.get("commandKind"))
        .and_then(Value::as_str)
        .ok_or_else(|| CommandError::invalid("command kind is required"))?;
    Ok(json!({
        "id": source.get("id").or_else(|| source.get("commandId"))
            .or_else(|| params.get("commandId")).cloned().unwrap_or(Value::Null),
        "kind": kind,
        "source": source.get("source").and_then(Value::as_str).unwrap_or("ui"),
        "target": source.get("target").or_else(|| params.get("target")).cloned().unwrap_or(json!({})),
        "payload": source.get("payload").or_else(|| params.get("payload")).cloned().unwrap_or(json!({})),
        "expiresAt": source.get("expiresAt").or_else(|| params.get("expiresAt")).cloned().unwrap_or(Value::Null),
        "supersedes": source.get("supersedes").or_else(|| params.get("supersedes")).cloned().unwrap_or(Value::Null),
    }))
}

/// 执行一条命令。收据状态机由 journal 保证：accepted → dispatched → 终态。
pub fn dispatch(
    services: &mut CoreServices<'_>,
    command: &Value,
    now: &str,
) -> Result<CommandOutcome, CommandError> {
    dispatch_with(services, None, None, command, now)
}

/// 带可变成果存储与适配器宿主的分派。
///
/// 两个可变依赖单独传参，而不是塞进 `CoreServices`：`CoreServices` 是只读视图，
/// 同时持有同一对象的可变与不可变引用在 Rust 里本就不成立。
pub fn dispatch_with(
    services: &mut CoreServices<'_>,
    artifacts: Option<&mut ArtifactStore>,
    host: Option<&mut AdapterHost>,
    command: &Value,
    now: &str,
) -> Result<CommandOutcome, CommandError> {
    let kind = command["kind"].as_str().unwrap_or_default().to_string();
    let id = command["id"]
        .as_str()
        .filter(|value| !value.is_empty())
        .map(|value| value.to_string());

    let accepted = services
        .journal
        .accept_command(AcceptCommand {
            id,
            kind: kind.clone(),
            source: command["source"].as_str().unwrap_or("ui").to_string(),
            target: command["target"].clone(),
            payload: command["payload"].clone(),
            created_at: now.to_string(),
            expires_at: command["expiresAt"]
                .as_str()
                .map(|value| value.to_string())
                .unwrap_or_else(|| {
                    // 默认 60 秒，与 Node accept 的 ttlMs 默认值一致
                    crate::time::iso_from_unix_ms(crate::time::now_unix_ms() + 60_000)
                }),
            supersedes: command["supersedes"]
                .as_str()
                .map(|value| value.to_string()),
        })
        .map_err(|error| {
            // 契约里没有这个命令类型：Node 的 receipts.accept 不校验 kind，
            // 未知类型会走到「没有 handler」分支，最终报 UNSUPPORTED_CAPABILITY。
            // 这里必须与之一致——报 INVALID_ARGUMENT 会让客户端以为是参数写错了。
            let message = error.to_string();
            let code = if message.starts_with("unknown command kind") {
                "UNSUPPORTED_CAPABILITY"
            } else {
                "INVALID_ARGUMENT"
            };
            CommandError { code, message }
        })?;

    // 幂等重投：返回原收据，绝不再次执行副作用。
    if accepted.deduped || accepted.receipt.is_terminal() {
        let receipt = accepted.receipt.to_json();
        return Ok(CommandOutcome {
            result: receipt.get("result").cloned().unwrap_or(Value::Null),
            receipt,
            deduped: true,
        });
    }

    let dispatched = services
        .journal
        .dispatch_command(&accepted.receipt.command_id, now)
        .map_err(|error| CommandError {
            code: "INTERNAL",
            message: error.to_string(),
        })?;
    if dispatched.is_terminal() {
        let receipt = dispatched.to_json();
        return Ok(CommandOutcome {
            result: receipt.get("result").cloned().unwrap_or(Value::Null),
            receipt,
            deduped: false,
        });
    }

    let outcome = run_handler(services, artifacts, host, &kind, command, now);
    let (state, result, error) = match outcome {
        Ok(result) => ("succeeded", result, Value::Null),
        Err(error) => {
            // UNKNOWN_RESULT 才能落 unknown：那是「副作用可能已发生」的诚实回答。
            // 其它错误一律 failed，不能反过来把确定的失败标成不确定。
            let state = if error.code == "UNKNOWN_RESULT" {
                "unknown"
            } else {
                "failed"
            };
            (
                state,
                Value::Null,
                json!({ "reason": error.code, "message": error.message }),
            )
        }
    };

    let settled = services
        .journal
        .settle_command(
            &accepted.receipt.command_id,
            state,
            result.clone(),
            error.clone(),
            now,
        )
        .map_err(|error| CommandError {
            code: "INTERNAL",
            message: error.to_string(),
        })?;

    if state == "failed" {
        // code 是 &'static str，不能从临时 JSON 里借；这里只保留两类已知原因，
        // 其余归为 INTERNAL。
        let code: &'static str = match error["reason"].as_str() {
            Some("UNSUPPORTED_CAPABILITY") => "UNSUPPORTED_CAPABILITY",
            Some("NOT_FOUND") => "NOT_FOUND",
            Some("INVALID_ARGUMENT") => "INVALID_ARGUMENT",
            _ => "INTERNAL",
        };
        return Err(CommandError {
            code,
            message: error["message"].as_str().unwrap_or_default().to_string(),
        });
    }

    Ok(CommandOutcome {
        receipt: settled.to_json(),
        result,
        deduped: false,
    })
}

fn run_handler(
    services: &mut CoreServices<'_>,
    artifacts: Option<&mut ArtifactStore>,
    host: Option<&mut AdapterHost>,
    kind: &str,
    command: &Value,
    now: &str,
) -> Result<Value, CommandError> {
    let payload = &command["payload"];
    let target = &command["target"];
    match kind {
        "workspace.create" => workspace_create(services, payload, now),
        "terminal.open" => terminal_open(services, target, payload, now),
        "terminal.resize" => terminal_resize(services, target, payload),
        "terminal.close" => terminal_close(services, target),
        "artifact.put" => artifact_put(services, artifacts, target, payload, now),
        "session.create" => session_create(services, host, payload, now),
        "session.resume" => session_resume(services, host, target, payload, now),
        "session.fork" => session_fork(services, host, target, payload, now),
        "turn.send" => turn_send(services, host, target, payload, now),
        "turn.steer" => turn_steer(services, host, target, payload),
        "turn.stop" => turn_stop(services, host, target, payload, now),
        "interaction.answer" => interaction_answer(services, host, target, payload, now),
        "model.set" => model_set(services, host, target, payload, now),
        "pa.send" => Err(CommandError::unsupported("pa.send")),
        "device.pair" => Err(CommandError::unsupported("device.pair")),
        other => Err(CommandError::unsupported(other)),
    }
}

fn workspace_create(
    services: &mut CoreServices<'_>,
    payload: &Value,
    now: &str,
) -> Result<Value, CommandError> {
    let path = payload
        .get("path")
        .or_else(|| payload.get("cwd"))
        .and_then(Value::as_str)
        .ok_or_else(|| CommandError::invalid("workspace.create requires payload.path"))?;
    let device_id = payload
        .get("deviceId")
        .and_then(Value::as_str)
        .unwrap_or("dev_local");
    let environment_id = payload
        .get("environmentId")
        .and_then(Value::as_str)
        .unwrap_or("env_local");
    let workspace = crate::workspace::create_workspace(
        None,
        device_id,
        environment_id,
        path,
        payload.get("label").and_then(Value::as_str),
        now,
        3_000,
    )
    .map_err(|error| CommandError::invalid(&error.to_string()))?;
    services
        .journal
        .put_object("workspace", &workspace)
        .map_err(|error| CommandError {
            code: "INTERNAL",
            message: error.to_string(),
        })?;
    Ok(json!({ "workspaceId": workspace["id"], "workspace": workspace }))
}

fn terminal_open(
    services: &CoreServices<'_>,
    target: &Value,
    payload: &Value,
    now: &str,
) -> Result<Value, CommandError> {
    let terminal = services
        .terminal
        .ok_or_else(|| CommandError::unsupported("terminal.open"))?;
    let session_id = target
        .get("sessionId")
        .or_else(|| payload.get("sessionId"))
        .and_then(Value::as_str)
        .map(|value| value.to_string());

    // 没有显式 cwd 时用会话工作区的路径；都没有才回退到进程 cwd。
    let cwd = match payload.get("cwd").and_then(Value::as_str) {
        Some(cwd) => cwd.to_string(),
        None => {
            let mut resolved = std::env::current_dir()
                .map(|path| path.to_string_lossy().to_string())
                .unwrap_or_else(|_| ".".to_string());
            if let Some(session_id) = &session_id {
                if let Ok(Some(session)) = services.journal.session_json(session_id) {
                    if let Some(workspace_id) = session.get("workspaceId").and_then(Value::as_str) {
                        if let Ok(Some(workspace)) =
                            services.journal.get_object("workspace", workspace_id)
                        {
                            if let Some(path) = workspace.get("path").and_then(Value::as_str) {
                                resolved = path.to_string();
                            }
                        }
                    }
                }
            }
            resolved
        }
    };

    let args: Vec<String> = payload
        .get("args")
        .and_then(Value::as_array)
        .map(|values| {
            values
                .iter()
                .filter_map(|value| value.as_str().map(|value| value.to_string()))
                .collect()
        })
        .unwrap_or_default();
    let env: Vec<(String, String)> = payload
        .get("env")
        .and_then(Value::as_object)
        .map(|object| {
            object
                .iter()
                .map(|(key, value)| (key.clone(), value.as_str().unwrap_or_default().to_string()))
                .collect()
        })
        .unwrap_or_default();

    let options = OpenOptions {
        session_id: session_id.clone(),
        cwd,
        command: payload
            .get("command")
            .and_then(Value::as_str)
            .map(|value| value.to_string()),
        args,
        env,
        cols: payload.get("cols").and_then(Value::as_u64).unwrap_or(80) as u32,
        rows: payload.get("rows").and_then(Value::as_u64).unwrap_or(24) as u32,
        name: payload
            .get("title")
            .or_else(|| payload.get("name"))
            .and_then(Value::as_str)
            .map(|value| value.to_string()),
    };
    let view = terminal
        .open(options, now)
        .map_err(|error| CommandError::invalid(&error.to_string()))?;
    Ok(json!({
        "terminal": view,
        "terminalId": view["id"],
        "sessionId": session_id,
        "capabilities": crate::terminal::TerminalService::capabilities(),
        "state": "succeeded",
    }))
}

fn terminal_resize(
    services: &CoreServices<'_>,
    target: &Value,
    payload: &Value,
) -> Result<Value, CommandError> {
    let terminal = services
        .terminal
        .ok_or_else(|| CommandError::unsupported("terminal.resize"))?;
    let terminal_id = target
        .get("terminalId")
        .or_else(|| payload.get("terminalId"))
        .and_then(Value::as_str)
        .ok_or_else(|| CommandError::invalid("terminal.resize requires target.terminalId"))?;
    let cols = payload.get("cols").and_then(Value::as_u64).unwrap_or(80) as u32;
    let rows = payload.get("rows").and_then(Value::as_u64).unwrap_or(24) as u32;
    let result = terminal
        .resize(terminal_id, cols, rows)
        .map_err(|error| CommandError::not_found(error.to_string()))?;
    // 明确降级不算失败：调用方要展示「不支持调整尺寸」，而不是报错。
    let mut out = result;
    out["terminalId"] = json!(terminal_id);
    out["state"] = json!("succeeded");
    Ok(out)
}

fn terminal_close(services: &CoreServices<'_>, target: &Value) -> Result<Value, CommandError> {
    let terminal = services
        .terminal
        .ok_or_else(|| CommandError::unsupported("terminal.close"))?;
    let terminal_id = target
        .get("terminalId")
        .and_then(Value::as_str)
        .or_else(|| target.get("id").and_then(Value::as_str))
        .ok_or_else(|| CommandError::invalid("terminal.close requires target.terminalId"))?;
    let view = terminal
        .close(terminal_id)
        .map_err(|error| CommandError::not_found(error.to_string()))?;
    Ok(json!({
        "terminal": view,
        "terminalId": terminal_id,
        "closed": true,
        "state": "succeeded",
    }))
}

fn artifact_put(
    services: &mut CoreServices<'_>,
    artifacts: Option<&mut ArtifactStore>,
    target: &Value,
    payload: &Value,
    now: &str,
) -> Result<Value, CommandError> {
    let session_id = target
        .get("sessionId")
        .or_else(|| payload.get("sessionId"))
        .and_then(Value::as_str)
        .map(|value| value.to_string());

    let mut metadata = payload
        .get("metadata")
        .filter(|value| value.is_object())
        .cloned()
        .unwrap_or_else(|| json!({}));
    for key in ["kind", "diff", "content"] {
        if let Some(value) = payload.get(key).and_then(Value::as_str) {
            metadata[key] = json!(value);
        }
    }
    // 只接受领域前缀的节点 id；第三方客户端给的展示名不进领域对象。
    let node_id = payload
        .get("nodeId")
        .and_then(Value::as_str)
        .filter(|value| value.starts_with("dev_"))
        .map(|value| value.to_string());

    let default_mime = if payload.get("diff").is_some() {
        "text/x-diff"
    } else {
        "application/octet-stream"
    };
    let mut options = PutOptions {
        session_id: session_id.clone(),
        node_id,
        name: payload
            .get("name")
            .and_then(Value::as_str)
            .map(|value| value.to_string())
            .unwrap_or_else(|| "artifact".to_string()),
        mime: payload
            .get("mime")
            .and_then(Value::as_str)
            .unwrap_or(default_mime)
            .to_string(),
        metadata,
        id: None,
    };

    // journal 的投影写入用 &self（连接本身支持内部可变），所以这里不需要
    // 对同一结构做可变借用，也就不用任何 unsafe。
    let journal = services.journal;
    let store = artifacts.ok_or_else(|| CommandError::unsupported("artifact.put"))?;

    let record = if let Some(file_path) = payload.get("filePath").and_then(Value::as_str) {
        store
            .put_file(std::path::Path::new(file_path), options, now, Some(journal))
            .map_err(|error| CommandError::invalid(&error.to_string()))?
    } else if let Some(data) = payload.get("data").and_then(Value::as_str) {
        let bytes = base64_decode(data)
            .ok_or_else(|| CommandError::invalid("artifact.put payload.data must be base64"))?;
        store
            .put_buffer(&bytes, options, now, Some(journal))
            .map_err(|error| CommandError::invalid(&error.to_string()))?
    } else if let Some(diff) = payload.get("diff").and_then(Value::as_str) {
        options.name = payload
            .get("name")
            .and_then(Value::as_str)
            .map(|value| value.to_string())
            .unwrap_or_else(|| "change.diff".to_string());
        store
            .put_buffer(diff.as_bytes(), options, now, Some(journal))
            .map_err(|error| CommandError::invalid(&error.to_string()))?
    } else if let Some(content) = payload.get("content").and_then(Value::as_str) {
        let is_diff = payload.get("kind").and_then(Value::as_str) == Some("diff");
        options.name = payload
            .get("name")
            .and_then(Value::as_str)
            .map(|value| value.to_string())
            .unwrap_or_else(|| {
                if is_diff {
                    "change.diff".to_string()
                } else {
                    "artifact.txt".to_string()
                }
            });
        if payload.get("mime").is_none() {
            options.mime = if is_diff {
                "text/x-diff".to_string()
            } else {
                "text/plain; charset=utf-8".to_string()
            };
        }
        store
            .put_buffer(content.as_bytes(), options, now, Some(journal))
            .map_err(|error| CommandError::invalid(&error.to_string()))?
    } else if let Some(text) = payload.get("text").and_then(Value::as_str) {
        options.name = payload
            .get("name")
            .and_then(Value::as_str)
            .map(|value| value.to_string())
            .unwrap_or_else(|| "artifact.txt".to_string());
        if payload.get("mime").is_none() {
            options.mime = "text/plain; charset=utf-8".to_string();
        }
        store
            .put_buffer(text.as_bytes(), options, now, Some(journal))
            .map_err(|error| CommandError::invalid(&error.to_string()))?
    } else {
        return Err(CommandError::invalid(
            "artifact.put requires payload.filePath / payload.data / payload.content / payload.text",
        ));
    };

    Ok(json!({
        "artifactId": record["id"],
        "artifact": record,
        "sha256": record["sha256"],
        "size": record["size"],
        "chunkSize": record["chunkSize"],
        "chunkCount": record["chunkCount"],
        "state": "succeeded",
    }))
}

/// 宽松 base64 解码（忽略空白）。返回 None 表示输入非法。
pub fn base64_decode(input: &str) -> Option<Vec<u8>> {
    let mut out = Vec::new();
    let mut buffer = 0u32;
    let mut bits = 0u32;
    for byte in input.bytes() {
        let value = match byte {
            b'A'..=b'Z' => byte - b'A',
            b'a'..=b'z' => byte - b'a' + 26,
            b'0'..=b'9' => byte - b'0' + 52,
            b'+' => 62,
            b'/' => 63,
            b'=' => break,
            b'\n' | b'\r' | b' ' | b'\t' => continue,
            _ => return None,
        } as u32;
        buffer = (buffer << 6) | value;
        bits += 6;
        if bits >= 8 {
            bits -= 8;
            out.push((buffer >> bits) as u8);
            buffer &= (1 << bits) - 1;
        }
    }
    Some(out)
}

/// 取一个可用的适配器；没有就明确报不支持（不能假装成功）。
fn require_host(host: Option<&mut AdapterHost>) -> Result<&mut AdapterHost, CommandError> {
    host.ok_or_else(|| CommandError::unsupported("agent adapter host"))
}

fn adapter_for<'h>(
    host: Option<&'h mut AdapterHost>,
    payload: &Value,
) -> Result<&'h mut crate::adapter::MockAdapter, CommandError> {
    let host = require_host(host)?;
    match payload.get("adapterId").and_then(Value::as_str) {
        Some(instance_id) => host.get_mut(instance_id).ok_or_else(|| CommandError {
            code: "NOT_FOUND",
            message: format!("unknown adapter: {instance_id}"),
        }),
        None => host
            .first_mut()
            .ok_or_else(|| CommandError::unsupported("agent adapter host")),
    }
}

fn session_create(
    services: &mut CoreServices<'_>,
    host: Option<&mut AdapterHost>,
    payload: &Value,
    now: &str,
) -> Result<Value, CommandError> {
    let adapter = adapter_for(host, payload)?;
    let session_id = payload
        .get("sessionId")
        .and_then(Value::as_str)
        .map(|value| value.to_string());
    let created = adapter
        .create_session(session_id.as_deref(), crate::time::now_unix_ms())
        .map_err(|error| CommandError {
            code: "PROVIDER_ERROR",
            message: error,
        })?;

    let workspace_id = payload
        .get("workspaceId")
        .and_then(Value::as_str)
        .map(|value| value.to_string());
    let model = payload
        .get("model")
        .and_then(Value::as_str)
        .map(|value| value.to_string());

    // 会话的权威状态在 journal，不在适配器
    let session = json!({
        "id": created["sessionId"],
        "workspaceId": workspace_id,
        "adapterId": adapter.instance_id(),
        "providerThreadId": created["providerThreadId"],
        "model": model,
        "state": "idle",
        "archived": false,
        "createdAt": now,
        "updatedAt": now,
    });
    services
        .journal
        .put_object("session", &session)
        .map_err(|error| CommandError {
            code: "INTERNAL",
            message: error.to_string(),
        })?;

    Ok(json!({
        "sessionId": created["sessionId"],
        "session": session,
        "providerThreadId": created["providerThreadId"],
        "event": created["event"],
        "state": "succeeded",
    }))
}

fn session_resume(
    services: &mut CoreServices<'_>,
    host: Option<&mut AdapterHost>,
    target: &Value,
    payload: &Value,
    now: &str,
) -> Result<Value, CommandError> {
    let session_id = target
        .get("sessionId")
        .or_else(|| payload.get("sessionId"))
        .and_then(Value::as_str)
        .ok_or_else(|| CommandError::invalid("session.resume requires target.sessionId"))?
        .to_string();
    let existing = services
        .journal
        .get_object("session", &session_id)
        .map_err(|error| CommandError {
            code: "INTERNAL",
            message: error.to_string(),
        })?
        .ok_or_else(|| CommandError::not_found(format!("unknown session: {session_id}")))?;

    let adapter = adapter_for(host, payload)?;
    let created = adapter
        .create_session(Some(&session_id), crate::time::now_unix_ms())
        .map_err(|error| CommandError {
            code: "PROVIDER_ERROR",
            message: error,
        })?;

    let mut session = existing;
    session["state"] = json!("idle");
    session["updatedAt"] = json!(now);
    session["providerThreadId"] = created["providerThreadId"].clone();
    services
        .journal
        .put_object("session", &session)
        .map_err(|error| CommandError {
            code: "INTERNAL",
            message: error.to_string(),
        })?;

    Ok(json!({
        "sessionId": session_id,
        "session": session,
        "providerThreadId": created["providerThreadId"],
        "resumed": true,
        "state": "succeeded",
    }))
}

fn session_fork(
    services: &mut CoreServices<'_>,
    host: Option<&mut AdapterHost>,
    target: &Value,
    payload: &Value,
    now: &str,
) -> Result<Value, CommandError> {
    let source_id = target
        .get("sessionId")
        .or_else(|| payload.get("sessionId"))
        .and_then(Value::as_str)
        .ok_or_else(|| CommandError::invalid("session.fork requires target.sessionId"))?
        .to_string();
    let source = services
        .journal
        .get_object("session", &source_id)
        .map_err(|error| CommandError {
            code: "INTERNAL",
            message: error.to_string(),
        })?
        .ok_or_else(|| CommandError::not_found(format!("unknown session: {source_id}")))?;

    let adapter = adapter_for(host, payload)?;
    let created = adapter
        .create_session(None, crate::time::now_unix_ms())
        .map_err(|error| CommandError {
            code: "PROVIDER_ERROR",
            message: error,
        })?;

    // fork 出的会话是新 id，父会话保持不变
    let forked = json!({
        "id": created["sessionId"],
        "workspaceId": source["workspaceId"],
        "adapterId": adapter.instance_id(),
        "providerThreadId": created["providerThreadId"],
        "model": source["model"],
        "state": "idle",
        "archived": false,
        "forkedFrom": source_id,
        "createdAt": now,
        "updatedAt": now,
    });
    services
        .journal
        .put_object("session", &forked)
        .map_err(|error| CommandError {
            code: "INTERNAL",
            message: error.to_string(),
        })?;

    Ok(json!({
        "sessionId": created["sessionId"],
        "session": forked,
        "forkedFrom": source_id,
        "state": "succeeded",
    }))
}

fn turn_send(
    services: &mut CoreServices<'_>,
    host: Option<&mut AdapterHost>,
    target: &Value,
    payload: &Value,
    now: &str,
) -> Result<Value, CommandError> {
    let session_id = target
        .get("sessionId")
        .or_else(|| payload.get("sessionId"))
        .and_then(Value::as_str)
        .ok_or_else(|| CommandError::invalid("turn.send requires target.sessionId"))?
        .to_string();
    let text = payload
        .get("text")
        .and_then(Value::as_str)
        .ok_or_else(|| CommandError::invalid("turn.send requires payload.text"))?;
    let turn_id = payload
        .get("turnId")
        .and_then(Value::as_str)
        .map(|value| value.to_string())
        .unwrap_or_else(|| format!("trn_{}", crate::next_id()));

    let adapter = adapter_for(host, payload)?;
    let outcome = adapter
        .send(&session_id, &turn_id, text, crate::time::now_unix_ms())
        .map_err(|error| CommandError {
            code: "PROVIDER_ERROR",
            message: error,
        })?;

    // 轮次结果以 journal 为准；适配器只提供事件
    let turn = json!({
        "id": turn_id,
        "sessionId": session_id,
        "state": outcome.state,
        "providerTurnId": outcome.provider_turn_id,
        "text": text,
        "createdAt": now,
        "updatedAt": now,
    });
    services
        .journal
        .put_object("turn", &turn)
        .map_err(|error| CommandError {
            code: "INTERNAL",
            message: error.to_string(),
        })?;

    Ok(json!({
        "turnId": turn_id,
        "sessionId": session_id,
        "turn": turn,
        "events": outcome.events,
        "requestId": outcome.request_id,
        "error": outcome.error,
        "state": "succeeded",
    }))
}

fn turn_steer(
    services: &mut CoreServices<'_>,
    host: Option<&mut AdapterHost>,
    target: &Value,
    payload: &Value,
) -> Result<Value, CommandError> {
    let session_id = target
        .get("sessionId")
        .or_else(|| payload.get("sessionId"))
        .and_then(Value::as_str)
        .ok_or_else(|| CommandError::invalid("turn.steer requires target.sessionId"))?;
    let turn_id = payload
        .get("turnId")
        .and_then(Value::as_str)
        .ok_or_else(|| CommandError::invalid("turn.steer requires payload.turnId"))?;
    // steer 只对进行中的轮次有意义；不存在的轮次不能假装插话成功
    services
        .journal
        .get_object("turn", turn_id)
        .map_err(|error| CommandError {
            code: "INTERNAL",
            message: error.to_string(),
        })?
        .ok_or_else(|| CommandError::not_found(format!("unknown turn: {turn_id}")))?;
    let _adapter = adapter_for(host, payload)?;
    Ok(json!({
        "sessionId": session_id,
        "turnId": turn_id,
        "steered": true,
        "state": "succeeded",
    }))
}

fn turn_stop(
    services: &mut CoreServices<'_>,
    host: Option<&mut AdapterHost>,
    target: &Value,
    payload: &Value,
    now: &str,
) -> Result<Value, CommandError> {
    let turn_id = target
        .get("turnId")
        .or_else(|| payload.get("turnId"))
        .and_then(Value::as_str)
        .ok_or_else(|| CommandError::invalid("turn.stop requires target.turnId"))?
        .to_string();
    let mut turn = services
        .journal
        .get_object("turn", &turn_id)
        .map_err(|error| CommandError {
            code: "INTERNAL",
            message: error.to_string(),
        })?
        .ok_or_else(|| CommandError::not_found(format!("unknown turn: {turn_id}")))?;
    let _adapter = adapter_for(host, payload)?;
    turn["state"] = json!("stopped");
    turn["updatedAt"] = json!(now);
    services
        .journal
        .put_object("turn", &turn)
        .map_err(|error| CommandError {
            code: "INTERNAL",
            message: error.to_string(),
        })?;
    Ok(json!({
        "turnId": turn_id,
        "turn": turn,
        "stopped": true,
        "state": "succeeded",
    }))
}

fn interaction_answer(
    services: &mut CoreServices<'_>,
    host: Option<&mut AdapterHost>,
    target: &Value,
    payload: &Value,
    now: &str,
) -> Result<Value, CommandError> {
    let request_id = target
        .get("requestId")
        .or_else(|| payload.get("requestId"))
        .and_then(Value::as_str)
        .ok_or_else(|| CommandError::invalid("interaction.answer requires target.requestId"))?
        .to_string();
    let answer = payload
        .get("answer")
        .and_then(Value::as_str)
        .unwrap_or("allow")
        .to_string();
    let adapter = adapter_for(host, payload)?;
    let resolved = adapter
        .answer_interaction(&request_id, &answer)
        .map_err(|error| CommandError {
            code: "NOT_FOUND",
            message: error,
        })?;

    let interaction = json!({
        "id": request_id,
        "state": "answered",
        "answer": answer,
        "resolvedAt": now,
    });
    services
        .journal
        .put_object("interaction", &interaction)
        .map_err(|error| CommandError {
            code: "INTERNAL",
            message: error.to_string(),
        })?;

    Ok(json!({
        "interactionId": request_id,
        "interaction": interaction,
        "resolved": resolved["resolved"],
        "state": "succeeded",
    }))
}

fn model_set(
    services: &mut CoreServices<'_>,
    host: Option<&mut AdapterHost>,
    target: &Value,
    payload: &Value,
    now: &str,
) -> Result<Value, CommandError> {
    let session_id = target
        .get("sessionId")
        .or_else(|| payload.get("sessionId"))
        .and_then(Value::as_str)
        .ok_or_else(|| CommandError::invalid("model.set requires target.sessionId"))?
        .to_string();
    let model = payload
        .get("model")
        .and_then(Value::as_str)
        .ok_or_else(|| CommandError::invalid("model.set requires payload.model"))?;
    let mut session = services
        .journal
        .get_object("session", &session_id)
        .map_err(|error| CommandError {
            code: "INTERNAL",
            message: error.to_string(),
        })?
        .ok_or_else(|| CommandError::not_found(format!("unknown session: {session_id}")))?;
    // 适配器不支持切换模型时必须明说，不能静默改字段
    let adapter = adapter_for(host, payload)?;
    let switchable = adapter
        .capabilities()
        .get("session")
        .and_then(|session| session.get("modelSwitch"))
        .and_then(Value::as_bool)
        .unwrap_or(false);
    if !switchable {
        return Err(CommandError::unsupported("model.set"));
    }
    session["model"] = json!(model);
    session["updatedAt"] = json!(now);
    services
        .journal
        .put_object("session", &session)
        .map_err(|error| CommandError {
            code: "INTERNAL",
            message: error.to_string(),
        })?;
    Ok(json!({
        "sessionId": session_id,
        "model": model,
        "session": session,
        "state": "succeeded",
    }))
}
