//! Rust 事件日志与投影（S2-0203）。
//!
//! 对应 Node 参考实现 `platform/core/journal.mjs`，只实现能对拍的不变量，不复制全部投影：
//! 1. 事件 seq 全局单调、从 1 开始、严格 +1；
//! 2. 事件写入与投影更新在**同一事务**内，投影失败则事件不落库；
//! 3. 会话投影可从事件重建（`rebuild_projection`），可与增量结果逐字段比对；
//! 4. 断点回放：seq 连续才回放，出现缺口显式报 `Gap`，由调用方重新取快照；
//! 5. 命令收据状态机复用 `core-domain`，存储层不另立一套状态判断。
//!
//! 存储取舍（ADR-0006 未决问题 1）：`rusqlite` + `bundled` SQLite。免去系统预装 sqlite3、
//! 三平台行为一致；代价是编译期多一个 C 源。已实测可在 pin 的 1.75.0 上构建
//! （注意：`cargo fetch` 会额外解析 wasm 目标下要求 edition2024 的包而报错，
//! 但面向本机目标的 `build`/`test`/`clippy` 不受影响）。
//!
//! 本 crate 只读写 `<dataDir>/core.sqlite`，跨进程单写权威由数据目录锁保证（S2-0204）。
pub mod adapter;
pub mod artifacts;
pub mod commands;
pub mod lock;
pub mod pa_audit;
pub mod pa_migrate;
pub mod pa_store;
pub mod receipts;
pub mod recovery;
pub mod restart;
pub mod rpc;
pub mod runtime;
pub mod services;
/// SHA-256（FIPS 180-4）自实现。已上移到纯领域层 `core-domain`，此处再导出以保持兼容。
pub use core_domain::sha256;
pub mod stdio;
pub mod supervisor;
pub mod terminal;
pub mod time;
pub mod workspace;

use std::path::{Path, PathBuf};

use rusqlite::{params, Connection, OptionalExtension, TransactionBehavior};
use serde_json::{json, Value};

use core_domain::{assert_receipt_transition, validate_event, COMMAND_STATES};

/// 生成短 ID（命令 ID 用）。不引 uuid：这里只需要进程内唯一，不承担安全语义。
pub(crate) fn next_id() -> String {
    use std::sync::atomic::{AtomicU64, Ordering};
    use std::time::{SystemTime, UNIX_EPOCH};
    static COUNTER: AtomicU64 = AtomicU64::new(0);
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| duration.as_nanos())
        .unwrap_or(0);
    let count = COUNTER.fetch_add(1, Ordering::Relaxed);
    format!("{nanos:x}{count:x}")
}

/// 与 Node `journal.mjs` 的 MIGRATIONS.version 对齐；升级必须同时改两端。
pub const SCHEMA_VERSION: i64 = 1;

#[derive(Debug)]
pub enum JournalError {
    /// 参数或语义不合法（对应 Node 的 ValidationError）。
    Validation(String),
    /// 事件 ID 已存在：重复写入必须被拒绝，而不是覆盖。
    DuplicateId(String),
    /// 回放遇到缺口：调用方必须重新取快照，不能跳过。
    Gap { expected: i64, actual: i64 },
    /// 底层存储错误。
    Storage(String),
}

impl std::fmt::Display for JournalError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            JournalError::Validation(message) => write!(f, "{message}"),
            JournalError::DuplicateId(id) => write!(f, "event already exists: {id}"),
            JournalError::Gap { expected, actual } => {
                write!(f, "event log gap: expected seq {expected}, got {actual}")
            }
            JournalError::Storage(message) => write!(f, "storage error: {message}"),
        }
    }
}

impl std::error::Error for JournalError {}

impl From<rusqlite::Error> for JournalError {
    fn from(error: rusqlite::Error) -> Self {
        JournalError::Storage(error.to_string())
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct StoredEvent {
    pub id: String,
    pub seq: i64,
    pub kind: String,
    pub session_id: Option<String>,
    pub ts: String,
    pub payload: Value,
}

/// 待追加事件。`seq` 由日志分配，调用方不得指定，避免跳号。
#[derive(Clone, Debug)]
pub struct NewEvent {
    pub id: String,
    pub kind: String,
    pub session_id: Option<String>,
    pub ts: String,
    pub payload: Value,
}

impl NewEvent {
    pub fn new(id: &str, kind: &str, session_id: Option<&str>, ts: &str, payload: Value) -> Self {
        NewEvent {
            id: id.to_string(),
            kind: kind.to_string(),
            session_id: session_id.map(str::to_string),
            ts: ts.to_string(),
            payload,
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Replay {
    pub events: Vec<StoredEvent>,
    /// 是否因 limit 截断（后面还有事件没读完）。
    pub truncated: bool,
}

/// 读取全部事件（重建投影用）。按 seq 升序，保证投影是「事件顺序」的函数。
fn read_all_events(tx: &rusqlite::Transaction<'_>) -> Result<Vec<StoredEvent>, JournalError> {
    let mut statement =
        tx.prepare("SELECT id, seq, kind, session_id, ts, payload FROM events ORDER BY seq ASC")?;
    let rows = statement.query_map([], |row| {
        let payload: String = row.get(5)?;
        Ok(StoredEvent {
            id: row.get(0)?,
            seq: row.get(1)?,
            kind: row.get(2)?,
            session_id: row.get(3)?,
            ts: row.get(4)?,
            payload: serde_json::from_str(&payload).unwrap_or(Value::Null),
        })
    })?;
    let mut events = Vec::new();
    for row in rows {
        events.push(row?);
    }
    Ok(events)
}

/// 事件 → 投影。目前只对齐 Node `applyEventToProjection` 里的 session 一类：
/// 其余类别还没人验证，宁可先不做，也不写一个看起来像样的影子实现。
fn project_event(tx: &rusqlite::Transaction<'_>, event: &StoredEvent) -> Result<(), JournalError> {
    match event.kind.as_str() {
        "turn" => return project_turn(tx, event),
        "run" => return project_run(tx, event),
        "interaction" => return project_interaction(tx, event),
        "artifact" => return project_artifact(tx, event),
        "notification" => return project_notification(tx, event),
        "session" => {}
        _ => {}
    }
    if event.kind != "session" {
        // 非 session 事件也要保证会话行存在，否则 last_seq 推进不到它。
        if let Some(session_id) = event.session_id.clone().filter(|id| !id.is_empty()) {
            tx.execute(
                "INSERT OR IGNORE INTO sessions(session_id, state, last_seq, updated_at, json) \
                 VALUES(?, 'idle', 0, ?, ?)",
                params![
                    session_id,
                    event.ts,
                    json!({ "id": session_id, "state": "idle" }).to_string()
                ],
            )?;
            bump_last_seq(tx, &session_id, event.seq, &event.ts)?;
        }
        return Ok(());
    }
    let payload = &event.payload;
    let input = match payload.get("session").filter(|value| value.is_object()) {
        Some(session) => {
            let mut session = session.clone();
            if session.get("id").is_none() {
                if let Some(id) = event.session_id.clone() {
                    session["id"] = Value::String(id);
                }
            }
            session
        }
        None => {
            let Some(session_id) = event.session_id.clone().filter(|id| !id.is_empty()) else {
                return Ok(());
            };
            let mut map = serde_json::Map::new();
            for key in [
                "state",
                "title",
                "model",
                "providerThreadId",
                "nodeId",
                "environmentId",
                "agentInstanceId",
                "workspaceId",
            ] {
                if let Some(value) = payload.get(key) {
                    map.insert(key.to_string(), value.clone());
                }
            }
            map.insert("id".to_string(), Value::String(session_id));
            map.insert(
                "lastActivityAt".to_string(),
                Value::String(event.ts.clone()),
            );
            Value::Object(map)
        }
    };
    upsert_session(tx, &input, &event.ts)?;

    // Node 在投影之后单独推进 last_seq：事件 seq 才是断点回放的依据，
    // 不能指望 payload 里带 lastSeq（多数事件根本不带）。
    if let Some(session_id) = event.session_id.clone().filter(|id| !id.is_empty()) {
        bump_last_seq(tx, &session_id, event.seq, &event.ts)?;
    }
    Ok(())
}

/// 推进会话的 last_seq。只增不减，避免乱序写入把回放位置倒退。
fn bump_last_seq(
    tx: &rusqlite::Transaction<'_>,
    session_id: &str,
    seq: i64,
    ts: &str,
) -> Result<(), JournalError> {
    tx.execute(
        "UPDATE sessions SET last_seq = CASE WHEN last_seq < ? THEN ? ELSE last_seq END, \
         updated_at = COALESCE(updated_at, ?) WHERE session_id = ?",
        params![seq, seq, ts, session_id],
    )?;
    Ok(())
}

/// 会话合并语义对齐 Node `upsertSession`：已有 JSON 打底 → 输入覆盖 → 补默认值，
/// `lastSeq` 只取更大值。时间基准用事件 ts（Node 侧用固定 clock 时两边可逐字段比对）。
fn upsert_session(
    tx: &rusqlite::Transaction<'_>,
    input: &Value,
    now: &str,
) -> Result<(), JournalError> {
    let Some(object) = input.as_object() else {
        return Err(JournalError::Validation(
            "session must be a plain object".to_string(),
        ));
    };
    let id = object
        .get("id")
        .or_else(|| object.get("sessionId"))
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_string();
    if id.is_empty() {
        return Err(JournalError::Validation(
            "session id is required".to_string(),
        ));
    }

    let existing_row: Option<(Option<String>, i64, String)> = tx
        .query_row(
            "SELECT node_id, last_seq, json FROM sessions WHERE session_id = ?",
            params![id],
            |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)),
        )
        .optional()?;
    let (existing, existing_last_seq) = match existing_row {
        Some((_, last_seq, text)) => (
            serde_json::from_str::<Value>(&text).unwrap_or_else(|_| json!({})),
            last_seq,
        ),
        None => (json!({}), 0),
    };

    let mut merged = existing.as_object().cloned().unwrap_or_default();
    for (key, value) in object {
        merged.insert(key.clone(), value.clone());
    }
    merged.insert("id".to_string(), Value::String(id.clone()));

    let pick = |map: &serde_json::Map<String, Value>, key: &str| -> Option<Value> {
        map.get(key).filter(|value| !value.is_null()).cloned()
    };
    let fallback = |map: &serde_json::Map<String, Value>, key: &str, default: Value| -> Value {
        pick(map, key).unwrap_or(default)
    };

    let defaults = [
        ("state", Value::String("idle".to_string())),
        ("createdAt", Value::String(now.to_string())),
        ("updatedAt", Value::String(now.to_string())),
        ("lastActivityAt", Value::Null),
        ("options", json!({})),
        ("archived", Value::Bool(false)),
        ("unread", json!(0)),
    ];
    for (key, default) in defaults {
        let value = fallback(&merged, key, default);
        merged.insert(key.to_string(), value);
    }

    let input_last_seq = object.get("lastSeq").and_then(Value::as_i64).unwrap_or(0);
    let last_seq = existing_last_seq.max(input_last_seq);
    merged.remove("lastSeq");

    let node_id = merged
        .get("nodeId")
        .and_then(Value::as_str)
        .map(str::to_string);
    let state = merged
        .get("state")
        .and_then(Value::as_str)
        .unwrap_or("idle")
        .to_string();
    let updated_at = merged
        .get("updatedAt")
        .and_then(Value::as_str)
        .map(str::to_string)
        .unwrap_or_else(|| now.to_string());
    let json = Value::Object(merged).to_string();

    tx.execute(
        "INSERT INTO sessions(session_id, node_id, state, last_seq, updated_at, json)
         VALUES(?, ?, ?, ?, ?, ?)
         ON CONFLICT(session_id) DO UPDATE SET
           node_id = excluded.node_id,
           state = excluded.state,
           last_seq = excluded.last_seq,
           updated_at = excluded.updated_at,
           json = excluded.json",
        params![id, node_id, state, last_seq, updated_at, json],
    )?;
    Ok(())
}

/// `turn` 事件 → turns 表。字段白名单与默认值对齐 Node `upsertTurn`。
fn project_turn(tx: &rusqlite::Transaction<'_>, event: &StoredEvent) -> Result<(), JournalError> {
    let payload = &event.payload;
    let mut input = match payload.get("turn").filter(|value| value.is_object()) {
        Some(turn) => turn.clone(),
        None => {
            let mut map = serde_json::Map::new();
            for key in [
                "turnId",
                "runId",
                "state",
                "providerTurnId",
                "terminalConfidence",
                "stopReason",
                "endedAt",
            ] {
                if let Some(value) = payload.get(key) {
                    map.insert(key.to_string(), value.clone());
                }
            }
            map.insert(
                "sessionId".to_string(),
                event
                    .session_id
                    .clone()
                    .map(Value::String)
                    .unwrap_or(Value::Null),
            );
            map.insert("updatedAt".to_string(), Value::String(event.ts.clone()));
            Value::Object(map)
        }
    };
    if input.get("id").is_none() {
        if let Some(id) = payload.get("turnId").cloned() {
            input["id"] = id;
        }
    }
    upsert_row(
        tx,
        &input,
        "turn",
        "turns",
        "turn_id",
        "queued",
        event.ts.as_str(),
        &[("session_id", "sessionId"), ("run_id", "runId")],
    )
}

/// `run` 事件 → runs 表。
fn project_run(tx: &rusqlite::Transaction<'_>, event: &StoredEvent) -> Result<(), JournalError> {
    let payload = &event.payload;
    let mut input = match payload.get("run").filter(|value| value.is_object()) {
        Some(run) => run.clone(),
        None => {
            let mut map = serde_json::Map::new();
            for key in ["runId", "state", "reason", "replacementOf", "endedAt"] {
                if let Some(value) = payload.get(key) {
                    map.insert(key.to_string(), value.clone());
                }
            }
            map.insert(
                "sessionId".to_string(),
                event
                    .session_id
                    .clone()
                    .map(Value::String)
                    .unwrap_or(Value::Null),
            );
            map.insert("updatedAt".to_string(), Value::String(event.ts.clone()));
            Value::Object(map)
        }
    };
    if input.get("id").is_none() {
        if let Some(id) = payload.get("runId").cloned() {
            input["id"] = id;
        }
    }
    upsert_row(
        tx,
        &input,
        "run",
        "runs",
        "run_id",
        "queued",
        event.ts.as_str(),
        &[("session_id", "sessionId")],
    )
}

/// turn/run 共用的合并与写入：已有 JSON 打底 → 输入覆盖 → 补 state/createdAt/updatedAt，
/// 列（session_id 等）从合并结果里取，与 Node 的 upsert 语义一致。
#[allow(clippy::too_many_arguments)]
fn upsert_row(
    tx: &rusqlite::Transaction<'_>,
    input: &Value,
    label: &str,
    table: &str,
    id_column: &str,
    default_state: &str,
    now: &str,
    extra_columns: &[(&str, &str)],
) -> Result<(), JournalError> {
    let Some(object) = input.as_object() else {
        return Err(JournalError::Validation(format!(
            "{label} must be a plain object"
        )));
    };
    let id = object
        .get("id")
        .or_else(|| object.get(format!("{label}Id").as_str()))
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_string();
    if id.is_empty() {
        return Err(JournalError::Validation(format!("{label} id is required")));
    }

    let existing: Option<String> = tx
        .query_row(
            &format!("SELECT json FROM {table} WHERE {id_column} = ?"),
            params![id],
            |row| row.get(0),
        )
        .optional()?;
    let mut merged = existing
        .and_then(|text| serde_json::from_str::<Value>(&text).ok())
        .and_then(|value| value.as_object().cloned())
        .unwrap_or_default();
    for (key, value) in object {
        merged.insert(key.clone(), value.clone());
    }
    merged.insert("id".to_string(), Value::String(id.clone()));

    let pick = |map: &serde_json::Map<String, Value>, key: &str| -> Option<Value> {
        map.get(key).filter(|value| !value.is_null()).cloned()
    };
    let fallback = |map: &serde_json::Map<String, Value>, key: &str, default: Value| -> Value {
        pick(map, key).unwrap_or(default)
    };

    for (key, default) in [
        ("state", Value::String(default_state.to_string())),
        ("createdAt", Value::String(now.to_string())),
        ("updatedAt", Value::String(now.to_string())),
    ] {
        let value = fallback(&merged, key, default);
        merged.insert(key.to_string(), value);
    }

    let state = merged
        .get("state")
        .and_then(Value::as_str)
        .unwrap_or(default_state)
        .to_string();
    let json = Value::Object(merged.clone()).to_string();

    let mut columns = vec![id_column.to_string()];
    let mut values: Vec<Box<dyn rusqlite::ToSql>> = vec![Box::new(id.clone())];
    for (column, source) in extra_columns {
        columns.push((*column).to_string());
        values.push(Box::new(json_to_text(
            merged.get(*source).cloned().unwrap_or(Value::Null),
        )));
    }
    columns.push("state".to_string());
    values.push(Box::new(state));
    columns.push("json".to_string());
    values.push(Box::new(json));

    let placeholders = std::iter::repeat("?")
        .take(columns.len())
        .collect::<Vec<_>>()
        .join(", ");
    let updates = columns
        .iter()
        .filter(|column| column.as_str() != id_column)
        .map(|column| format!("{column} = excluded.{column}"))
        .collect::<Vec<_>>()
        .join(", ");
    let sql = format!(
        "INSERT INTO {table}({}) VALUES({placeholders}) ON CONFLICT({id_column}) DO UPDATE SET {updates}",
        columns.join(", ")
    );
    let params: Vec<&dyn rusqlite::ToSql> = values
        .iter()
        .map(|value| value as &dyn rusqlite::ToSql)
        .collect();
    tx.execute(&sql, params.as_slice())?;
    Ok(())
}

/// 列里存文本：JSON null 存 NULL，字符串原样，其它类型退化成序列化文本。
fn json_to_text(value: Value) -> Option<String> {
    match value {
        Value::Null => None,
        Value::String(text) => Some(text),
        other => Some(other.to_string()),
    }
}

/// `interaction` 事件 → interactions 表。语义对齐 Node `upsertInteraction`：
/// 默认 state 是 pending，且**没有** updatedAt 默认值——多补一个字段就会与 Node 漂移。
fn project_interaction(
    tx: &rusqlite::Transaction<'_>,
    event: &StoredEvent,
) -> Result<(), JournalError> {
    let payload = &event.payload;
    let mut input = match payload.get("request").filter(|value| value.is_object()) {
        Some(request) => request.clone(),
        None => {
            let mut map = serde_json::Map::new();
            for key in [
                "requestId",
                "turnId",
                "interactionKind",
                "kind",
                "state",
                "prompt",
                "answeredAt",
            ] {
                if let Some(value) = payload.get(key) {
                    map.insert(key.to_string(), value.clone());
                }
            }
            map.insert(
                "sessionId".to_string(),
                event
                    .session_id
                    .clone()
                    .map(Value::String)
                    .unwrap_or(Value::Null),
            );
            Value::Object(map)
        }
    };
    if input.get("id").is_none() {
        if let Some(id) = payload.get("requestId").cloned() {
            input["id"] = id;
        }
    }

    let Some(object) = input.as_object() else {
        return Err(JournalError::Validation(
            "interaction must be a plain object".to_string(),
        ));
    };
    let id = object
        .get("id")
        .or_else(|| object.get("requestId"))
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_string();
    if id.is_empty() {
        return Err(JournalError::Validation(
            "interaction id is required".to_string(),
        ));
    }

    let existing: Option<String> = tx
        .query_row(
            "SELECT json FROM interactions WHERE request_id = ?",
            params![id],
            |row| row.get(0),
        )
        .optional()?;
    let mut merged = existing
        .and_then(|text| serde_json::from_str::<Value>(&text).ok())
        .and_then(|value| value.as_object().cloned())
        .unwrap_or_default();
    for (key, value) in object {
        merged.insert(key.clone(), value.clone());
    }
    merged.insert("id".to_string(), Value::String(id.clone()));
    for (key, default) in [
        ("state", Value::String("pending".to_string())),
        ("createdAt", Value::String(event.ts.clone())),
    ] {
        let missing = merged.get(key).map(Value::is_null).unwrap_or(true);
        if missing {
            merged.insert(key.to_string(), default);
        }
    }

    let session_id = merged
        .get("sessionId")
        .and_then(Value::as_str)
        .map(str::to_string);
    let state = merged
        .get("state")
        .and_then(Value::as_str)
        .unwrap_or("pending")
        .to_string();
    let json = Value::Object(merged).to_string();

    tx.execute(
        "INSERT INTO interactions(request_id, session_id, state, json) VALUES(?, ?, ?, ?)
         ON CONFLICT(request_id) DO UPDATE SET session_id = excluded.session_id, \
         state = excluded.state, json = excluded.json",
        params![id, session_id, state, json],
    )?;
    Ok(())
}

/// `artifact` 事件 → artifacts 表。Node 这里没有 state/createdAt 默认值，
/// 只有 id 与两个冗余列（session_id、sha256）用于索引。
fn project_artifact(
    tx: &rusqlite::Transaction<'_>,
    event: &StoredEvent,
) -> Result<(), JournalError> {
    let payload = &event.payload;
    let mut input = match payload.get("artifact").filter(|value| value.is_object()) {
        Some(artifact) => artifact.clone(),
        None => {
            let mut map = serde_json::Map::new();
            for key in ["artifactId", "sha256", "kind", "name", "sizeBytes"] {
                if let Some(value) = payload.get(key) {
                    map.insert(key.to_string(), value.clone());
                }
            }
            map.insert(
                "sessionId".to_string(),
                event
                    .session_id
                    .clone()
                    .map(Value::String)
                    .unwrap_or(Value::Null),
            );
            Value::Object(map)
        }
    };
    if input.get("id").is_none() {
        if let Some(id) = payload.get("artifactId").cloned() {
            input["id"] = id;
        }
    }

    let Some(object) = input.as_object() else {
        return Err(JournalError::Validation(
            "artifact must be a plain object".to_string(),
        ));
    };
    let id = object
        .get("id")
        .or_else(|| object.get("artifactId"))
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_string();
    if id.is_empty() {
        return Err(JournalError::Validation(
            "artifact id is required".to_string(),
        ));
    }

    let existing: Option<String> = tx
        .query_row(
            "SELECT json FROM artifacts WHERE artifact_id = ?",
            params![id],
            |row| row.get(0),
        )
        .optional()?;
    let mut merged = existing
        .and_then(|text| serde_json::from_str::<Value>(&text).ok())
        .and_then(|value| value.as_object().cloned())
        .unwrap_or_default();
    for (key, value) in object {
        merged.insert(key.clone(), value.clone());
    }
    merged.insert("id".to_string(), Value::String(id.clone()));

    let session_id = merged
        .get("sessionId")
        .and_then(Value::as_str)
        .map(str::to_string);
    let sha256 = merged
        .get("sha256")
        .and_then(Value::as_str)
        .map(str::to_string);
    let json = Value::Object(merged).to_string();

    tx.execute(
        "INSERT INTO artifacts(artifact_id, session_id, sha256, json) VALUES(?, ?, ?, ?)
         ON CONFLICT(artifact_id) DO UPDATE SET session_id = excluded.session_id, sha256 = excluded.sha256, json = excluded.json",
        params![id, session_id, sha256, json],
    )?;
    Ok(())
}

/// `notification` 事件 → notifications 表。字段有默认值（type=info、title=""、
/// level=info、read=false）；冲突时 Node 只更新 read 与 json，不改 type/created_at。
fn project_notification(
    tx: &rusqlite::Transaction<'_>,
    event: &StoredEvent,
) -> Result<(), JournalError> {
    let payload = &event.payload;
    let base = match payload
        .get("notification")
        .filter(|value| value.is_object())
    {
        Some(notification) => notification.clone(),
        None => {
            let mut map = serde_json::Map::new();
            for key in [
                "notificationId",
                "notificationType",
                "type",
                "title",
                "body",
                "level",
            ] {
                if let Some(value) = payload.get(key) {
                    map.insert(key.to_string(), value.clone());
                }
            }
            map.insert(
                "sessionId".to_string(),
                event
                    .session_id
                    .clone()
                    .map(Value::String)
                    .unwrap_or(Value::Null),
            );
            Value::Object(map)
        }
    };

    let Some(object) = base.as_object() else {
        return Err(JournalError::Validation(
            "notification must be a plain object".to_string(),
        ));
    };
    let id = object
        .get("id")
        .or_else(|| object.get("notificationId"))
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_string();
    if id.is_empty() {
        return Err(JournalError::Validation(
            "notification id is required".to_string(),
        ));
    }

    let pick =
        |key: &str| -> Option<Value> { object.get(key).filter(|value| !value.is_null()).cloned() };
    let record = json!({
        "id": id,
        "type": pick("type").or_else(|| pick("notificationType")).unwrap_or_else(|| json!("info")),
        "sessionId": pick("sessionId").unwrap_or(Value::Null),
        "title": pick("title").unwrap_or_else(|| json!("")),
        "body": object.get("body").cloned().unwrap_or(Value::Null),
        "level": pick("level").unwrap_or_else(|| json!("info")),
        "read": object.get("read").and_then(Value::as_bool).unwrap_or(false),
        "createdAt": pick("createdAt").unwrap_or_else(|| Value::String(event.ts.clone())),
    });

    let session_id = record
        .get("sessionId")
        .and_then(Value::as_str)
        .map(str::to_string);
    let kind = record
        .get("type")
        .and_then(Value::as_str)
        .unwrap_or("info")
        .to_string();
    let created_at = record
        .get("createdAt")
        .and_then(Value::as_str)
        .unwrap_or(&event.ts)
        .to_string();
    let read = record.get("read").and_then(Value::as_bool).unwrap_or(false);

    tx.execute(
        "INSERT INTO notifications(notification_id, session_id, type, created_at, read, json) VALUES(?, ?, ?, ?, ?, ?)
         ON CONFLICT(notification_id) DO UPDATE SET read = excluded.read, json = excluded.json",
        params![id, session_id, kind, created_at, if read { 1 } else { 0 }, record.to_string()],
    )?;
    Ok(())
}

/// 投影各表行数，用于重放前后比对。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ProjectionCounts {
    pub events: i64,
    pub latest_seq: i64,
    pub sessions: i64,
    pub runs: i64,
    pub turns: i64,
    pub interactions: i64,
    pub artifacts: i64,
    pub notifications: i64,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ReplayVerification {
    /// 重放后的计数是否与现状一致（notifications 除外，它是有界派生缓存）。
    pub ok: bool,
    pub replayed: usize,
    pub before: ProjectionCounts,
    pub after: ProjectionCounts,
    /// 事件 seq 缺口；非空说明日志不完整，重建也补不回来。
    pub gaps: Vec<(i64, i64)>,
}

fn counts(conn: &Connection) -> Result<ProjectionCounts, JournalError> {
    let one =
        |sql: &str| -> Result<i64, JournalError> { Ok(conn.query_row(sql, [], |row| row.get(0))?) };
    Ok(ProjectionCounts {
        events: one("SELECT COUNT(*) FROM events")?,
        latest_seq: one("SELECT COALESCE(MAX(seq), 0) FROM events")?,
        sessions: one("SELECT COUNT(*) FROM sessions")?,
        runs: one("SELECT COUNT(*) FROM runs")?,
        turns: one("SELECT COUNT(*) FROM turns")?,
        interactions: one("SELECT COUNT(*) FROM interactions")?,
        artifacts: one("SELECT COUNT(*) FROM artifacts")?,
        notifications: one("SELECT COUNT(*) FROM notifications")?,
    })
}

/// 断点续传的判定结果。`reason` 取值与 Node 逐字一致，客户端靠它决定是否重建基线。
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ResumeReason {
    UpToDate,
    ClientAhead,
    Trimmed,
    Contiguous,
}

impl ResumeReason {
    pub fn as_str(&self) -> &'static str {
        match self {
            ResumeReason::UpToDate => "up-to-date",
            ResumeReason::ClientAhead => "client-ahead",
            ResumeReason::Trimmed => "trimmed",
            ResumeReason::Contiguous => "contiguous",
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ResumeDecision {
    Replay {
        from_seq: i64,
        latest_seq: i64,
        reason: ResumeReason,
    },
    Snapshot {
        from_seq: i64,
        latest_seq: i64,
        reason: ResumeReason,
    },
}

impl ResumeDecision {
    pub fn reason(&self) -> ResumeReason {
        match self {
            ResumeDecision::Replay { reason, .. } | ResumeDecision::Snapshot { reason, .. } => {
                *reason
            }
        }
    }

    /// 需要重取快照而不是回放事件。
    pub fn needs_snapshot(&self) -> bool {
        matches!(self, ResumeDecision::Snapshot { .. })
    }
}

pub struct Journal {
    conn: Connection,
    path: PathBuf,
}

impl Journal {
    /// 打开（必要时创建）`<dataDir>/core.sqlite` 并跑到最新 schema。
    pub fn open(data_dir: &Path) -> Result<Journal, JournalError> {
        std::fs::create_dir_all(data_dir)
            .map_err(|error| JournalError::Storage(error.to_string()))?;
        let path = data_dir.join("core.sqlite");
        let conn = Connection::open(&path)?;
        conn.execute_batch("PRAGMA journal_mode = WAL; PRAGMA foreign_keys = ON;")?;
        let mut journal = Journal { conn, path };
        journal.migrate()?;
        Ok(journal)
    }

    pub fn path(&self) -> &Path {
        &self.path
    }

    /// 建表语句必须与 Node `platform/core/journal.mjs` 的 MIGRATIONS v1 **逐字一致**。
    /// 两个实现共用同一个 `<dataDir>/core.sqlite`，谁先建库都不能让对方迁移失败：
    /// Node 的 v1 用的是不带 `IF NOT EXISTS` 的 `CREATE TABLE`，所以这里也不能只建自己用到的那几张表。
    fn migrate(&mut self) -> Result<(), JournalError> {
        self.conn.execute_batch(
            r#"
            CREATE TABLE IF NOT EXISTS schema_migrations (
              version INTEGER PRIMARY KEY,
              applied_at TEXT NOT NULL
            );
            "#,
        )?;
        let applied: Option<i64> =
            self.conn
                .query_row("SELECT MAX(version) FROM schema_migrations", [], |row| {
                    row.get(0)
                })?;
        if applied.unwrap_or(0) >= SCHEMA_VERSION {
            return Ok(());
        }
        let tx = self
            .conn
            .transaction_with_behavior(TransactionBehavior::Immediate)?;
        tx.execute_batch(
            r#"
            CREATE TABLE meta (
              key TEXT PRIMARY KEY,
              value TEXT NOT NULL
            );

            CREATE TABLE events (
              seq INTEGER PRIMARY KEY,
              id TEXT NOT NULL UNIQUE,
              kind TEXT NOT NULL,
              session_id TEXT,
              ts TEXT NOT NULL,
              payload TEXT NOT NULL
            );
            CREATE INDEX idx_events_session ON events(session_id, seq);

            CREATE TABLE sessions (
              session_id TEXT PRIMARY KEY,
              node_id TEXT,
              state TEXT NOT NULL DEFAULT 'idle',
              last_seq INTEGER NOT NULL DEFAULT 0,
              updated_at TEXT,
              json TEXT NOT NULL
            );
            CREATE INDEX idx_sessions_updated ON sessions(updated_at DESC);

            CREATE TABLE runs (
              run_id TEXT PRIMARY KEY,
              session_id TEXT,
              state TEXT NOT NULL,
              json TEXT NOT NULL
            );
            CREATE INDEX idx_runs_session ON runs(session_id);

            CREATE TABLE turns (
              turn_id TEXT PRIMARY KEY,
              session_id TEXT,
              run_id TEXT,
              state TEXT NOT NULL,
              json TEXT NOT NULL
            );
            CREATE INDEX idx_turns_session ON turns(session_id, state);

            CREATE TABLE interactions (
              request_id TEXT PRIMARY KEY,
              session_id TEXT,
              state TEXT NOT NULL,
              json TEXT NOT NULL
            );
            CREATE INDEX idx_interactions_session ON interactions(session_id, state);

            CREATE TABLE artifacts (
              artifact_id TEXT PRIMARY KEY,
              session_id TEXT,
              sha256 TEXT,
              json TEXT NOT NULL
            );
            CREATE INDEX idx_artifacts_session ON artifacts(session_id);

            CREATE TABLE notifications (
              notification_id TEXT PRIMARY KEY,
              session_id TEXT,
              type TEXT NOT NULL,
              created_at TEXT NOT NULL,
              read INTEGER NOT NULL DEFAULT 0,
              json TEXT NOT NULL
            );
            CREATE INDEX idx_notifications_created ON notifications(created_at DESC);

            CREATE TABLE objects (
              kind TEXT NOT NULL,
              id TEXT NOT NULL,
              json TEXT NOT NULL,
              updated_at TEXT NOT NULL,
              PRIMARY KEY (kind, id)
            );

            CREATE TABLE commands (
              command_id TEXT PRIMARY KEY,
              kind TEXT NOT NULL,
              source TEXT NOT NULL,
              target TEXT NOT NULL,
              payload TEXT NOT NULL,
              state TEXT NOT NULL,
              supersedes TEXT,
              superseded_by TEXT,
              created_at TEXT NOT NULL,
              expires_at TEXT NOT NULL,
              dispatched_at TEXT,
              settled_at TEXT,
              attempts INTEGER NOT NULL DEFAULT 0,
              result TEXT,
              error TEXT
            );
            CREATE INDEX idx_commands_state ON commands(state, created_at);
            "#,
        )?;
        tx.execute(
            "INSERT INTO schema_migrations(version, applied_at) VALUES(?, 'migration')",
            params![SCHEMA_VERSION],
        )?;
        // 与 Node 同名同义：事件序号在 meta 里，两个实现读同一个键。
        tx.execute(
            "INSERT OR IGNORE INTO meta(key, value) VALUES('event_seq', '0')",
            [],
        )?;
        tx.commit()?;
        Ok(())
    }

    /// 与 Node 的 `migrationVersion()` 同源：都读 `schema_migrations` 的最大版本。
    pub fn schema_version(&self) -> Result<i64, JournalError> {
        let applied: Option<i64> =
            self.conn
                .query_row("SELECT MAX(version) FROM schema_migrations", [], |row| {
                    row.get(0)
                })?;
        Ok(applied.unwrap_or(0))
    }

    pub fn last_seq(&self) -> Result<i64, JournalError> {
        let value: String = self.conn.query_row(
            "SELECT value FROM meta WHERE key = 'event_seq'",
            [],
            |row| row.get(0),
        )?;
        value
            .parse::<i64>()
            .map_err(|_| JournalError::Storage(format!("invalid event_seq: {value}")))
    }

    /// 追加事件：seq 分配、事件插入、会话投影三项在同一事务内完成。
    pub fn append(&mut self, event: NewEvent) -> Result<StoredEvent, JournalError> {
        self.validate(&event)?;
        let tx = self
            .conn
            .transaction_with_behavior(TransactionBehavior::Immediate)?;

        // 重复 ID 必须显式拒绝：静默覆盖会让回放看到与写入不一致的历史。
        let exists: Option<i64> = tx
            .query_row(
                "SELECT seq FROM events WHERE id = ?",
                params![event.id],
                |row| row.get(0),
            )
            .optional()?;
        if let Some(seq) = exists {
            return Err(JournalError::DuplicateId(format!(
                "{} (seq {seq})",
                event.id
            )));
        }

        tx.execute(
            "UPDATE meta SET value = CAST(CAST(value AS INTEGER) + 1 AS TEXT) WHERE key = 'event_seq'",
            [],
        )?;
        let seq: String = tx.query_row(
            "SELECT value FROM meta WHERE key = 'event_seq'",
            [],
            |row| row.get(0),
        )?;
        let seq = seq
            .parse::<i64>()
            .map_err(|_| JournalError::Storage(format!("invalid event_seq: {seq}")))?;

        let payload_text = serde_json::to_string(&event.payload).map_err(|error| {
            JournalError::Validation(format!("payload is not serializable: {error}"))
        })?;
        tx.execute(
            "INSERT INTO events(seq, id, kind, session_id, ts, payload) VALUES(?, ?, ?, ?, ?, ?)",
            params![
                seq,
                event.id,
                event.kind,
                event.session_id,
                event.ts,
                payload_text
            ],
        )?;

        let stored = StoredEvent {
            id: event.id.clone(),
            seq,
            kind: event.kind.clone(),
            session_id: event.session_id.clone(),
            ts: event.ts.clone(),
            payload: event.payload.clone(),
        };
        project_event(&tx, &stored)?;

        tx.commit()?;

        Ok(stored)
    }

    fn validate(&self, event: &NewEvent) -> Result<(), JournalError> {
        if event.id.trim().is_empty() {
            return Err(JournalError::Validation("event id is required".to_string()));
        }
        // 复用 core-domain 的判定，避免存储层自造 kind / sessionId 规则。
        // seq 由日志分配，这里固定填 1 只借它的 kind 与 sessionId 校验。
        let probe = json!({
            "kind": event.kind,
            "sessionId": event.session_id,
            "seq": 1,
        });
        let errors = validate_event(&probe);
        if errors.is_empty() {
            Ok(())
        } else {
            Err(JournalError::Validation(errors.join("; ")))
        }
    }

    pub fn read_since(&self, from_seq: i64, limit: i64) -> Result<Vec<StoredEvent>, JournalError> {
        self.read_since_in(from_seq, limit, None)
    }

    /// 按会话过滤读事件：Node `readSince(fromSeq, { sessionId })` 的等价物。
    /// 过滤发生在 SQL 层，`limit` 也按过滤后的行数算——与 Node 一致。
    pub fn read_session_since(
        &self,
        session_id: &str,
        from_seq: i64,
        limit: i64,
    ) -> Result<Vec<StoredEvent>, JournalError> {
        if session_id.trim().is_empty() {
            return Err(JournalError::Validation(
                "session_id is required for a filtered read".to_string(),
            ));
        }
        self.read_since_in(from_seq, limit, Some(session_id))
    }

    fn read_since_in(
        &self,
        from_seq: i64,
        limit: i64,
        session_id: Option<&str>,
    ) -> Result<Vec<StoredEvent>, JournalError> {
        if from_seq < 0 {
            return Err(JournalError::Validation(
                "from_seq must be >= 0".to_string(),
            ));
        }
        if limit < 1 {
            return Err(JournalError::Validation("limit must be >= 1".to_string()));
        }
        let select = "SELECT id, seq, kind, session_id, ts, payload FROM events WHERE seq > ?";
        let mut events = Vec::new();
        match session_id {
            Some(session_id) => {
                let sql = format!("{select} AND session_id = ? ORDER BY seq ASC LIMIT ?");
                let mut statement = self.conn.prepare(&sql)?;
                let rows = statement.query_map(params![from_seq, session_id, limit], map_event)?;
                for row in rows {
                    events.push(row?);
                }
            }
            None => {
                let sql = format!("{select} ORDER BY seq ASC LIMIT ?");
                let mut statement = self.conn.prepare(&sql)?;
                let rows = statement.query_map(params![from_seq, limit], map_event)?;
                for row in rows {
                    events.push(row?);
                }
            }
        }
        Ok(events)
    }

    /// Node `recentMessages`：按事件数截窗，再按消息 ID 保留最后一条，按 seq 正序输出。
    pub(crate) fn recent_messages(&self, limit: i64) -> Result<Vec<Value>, JournalError> {
        let mut statement = self.conn.prepare(
            "SELECT seq, payload FROM events WHERE kind = 'message' ORDER BY seq DESC LIMIT ?",
        )?;
        let mut rows = statement.query(params![limit])?;
        let mut seen = std::collections::HashSet::new();
        let mut messages = Vec::new();
        while let Some(row) = rows.next()? {
            let payload: String = row.get(1)?;
            let Ok(mut payload) = serde_json::from_str::<Value>(&payload) else {
                continue;
            };
            let Some(message) = payload.get_mut("message") else {
                continue;
            };
            let Some(id) = message["id"].as_str().filter(|id| !id.is_empty()) else {
                continue;
            };
            if !seen.insert(id.to_owned()) {
                continue;
            }
            if !message["order"].is_number() {
                message["order"] = json!(row.get::<_, i64>(0)?);
            }
            messages.push(message.take());
        }
        messages.reverse();
        Ok(messages)
    }

    /// 从游标回放：seq 必须严格连续，遇缺口返回 `Gap`，绝不静默跳过。
    pub fn replay_from(&self, cursor_seq: i64, limit: i64) -> Result<Replay, JournalError> {
        let events = self.read_since(cursor_seq, limit)?;
        let mut expected = cursor_seq + 1;
        for event in &events {
            if event.seq != expected {
                return Err(JournalError::Gap {
                    expected,
                    actual: event.seq,
                });
            }
            expected += 1;
        }
        let truncated = events.len() as i64 == limit && self.last_seq()? >= expected;
        Ok(Replay { events, truncated })
    }

    pub fn session_json(&self, session_id: &str) -> Result<Option<Value>, JournalError> {
        let raw: Option<String> = self
            .conn
            .query_row(
                "SELECT json FROM sessions WHERE session_id = ?",
                params![session_id],
                |row| row.get(0),
            )
            .optional()?;
        Ok(raw.and_then(|text| serde_json::from_str(&text).ok()))
    }

    pub fn session_last_seq(&self, session_id: &str) -> Result<Option<i64>, JournalError> {
        Ok(self
            .conn
            .query_row(
                "SELECT last_seq FROM sessions WHERE session_id = ?",
                params![session_id],
                |row| row.get(0),
            )
            .optional()?)
    }

    /// 各投影表行数，与 Node `projectionCounts()` 同形。
    pub fn projection_counts(&self) -> Result<ProjectionCounts, JournalError> {
        counts(&self.conn)
    }

    /// 按状态统计命令数：**所有**状态都出现（缺的补 0），
    /// 与 Node `countByState` 一样——客户端可以据此判断「某状态确实为 0」而不是「字段缺失」。
    pub fn command_counts_by_state(&self) -> Result<Vec<(String, i64)>, JournalError> {
        let mut out: Vec<(String, i64)> = core_domain::COMMAND_STATES
            .iter()
            .map(|state| (state.to_string(), 0))
            .collect();
        let mut statement = self
            .conn
            .prepare("SELECT state, COUNT(*) FROM commands GROUP BY state")?;
        let rows = statement.query_map([], |row| {
            Ok((row.get::<_, String>(0)?, row.get::<_, i64>(1)?))
        })?;
        for row in rows {
            let (state, count) = row?;
            match out.iter_mut().find(|(name, _)| *name == state) {
                Some(slot) => slot.1 = count,
                // 未知状态也报出来，不能悄悄吞掉——那会掩盖数据损坏。
                None => out.push((state, count)),
            }
        }
        Ok(out)
    }

    /// 全部会话（含 archived）。恢复流程必须看得到归档会话——
    /// 归档不等于「里面的活动回合可以不管」。
    pub fn all_sessions(&self, limit: i64) -> Result<Vec<Value>, JournalError> {
        self.sessions_inner(limit, true)
    }

    /// 某会话下的回合（读投影 json，不重放事件）。
    pub fn list_turns(&self, session_id: &str) -> Result<Vec<Value>, JournalError> {
        self.list_projection_rows(
            "SELECT json FROM turns WHERE session_id = ? ORDER BY rowid",
            Some(session_id),
        )
    }

    /// 某会话下的运行。
    pub fn list_runs(&self, session_id: &str) -> Result<Vec<Value>, JournalError> {
        self.list_projection_rows(
            "SELECT json FROM runs WHERE session_id = ? ORDER BY rowid",
            Some(session_id),
        )
    }

    /// 快照使用最新交互投影而非消息窗口：审批可能早于窗口，或已经被另一端回答。
    pub(crate) fn snapshot_interactions(
        &self,
        session_id: Option<&str>,
    ) -> Result<Vec<Value>, JournalError> {
        self.list_projection_rows(
            "SELECT json FROM interactions WHERE (?1 IS NULL OR session_id = ?1) ORDER BY rowid LIMIT 200",
            session_id,
        )
    }

    fn list_projection_rows(
        &self,
        sql: &str,
        session_id: Option<&str>,
    ) -> Result<Vec<Value>, JournalError> {
        let mut statement = self.conn.prepare(sql)?;
        let rows = statement.query_map(params![session_id], |row| row.get::<_, String>(0))?;
        let mut out = Vec::new();
        for row in rows {
            let text = row?;
            match serde_json::from_str::<Value>(&text) {
                Ok(value) if value.is_object() => out.push(value),
                // 投影行损坏就当没有：恢复流程宁可少改一行，也不要拿坏数据去覆盖。
                _ => {}
            }
        }
        Ok(out)
    }

    /// 与 `list_sessions` 共用行映射：投影列 last_seq 会随事件推进，json 中的 lastSeq 可能滞后。
    pub(crate) fn session_view(&self, session_id: &str) -> Result<Option<Value>, JournalError> {
        Ok(self.conn.query_row(
            "SELECT session_id, node_id, state, last_seq, updated_at, json FROM sessions WHERE session_id = ?",
            params![session_id],
            map_session,
        ).optional()?)
    }

    /// 会话列表，形状对齐 Node `listSessions`：
    /// 行里的 json 展开在外层，再用行上的 id/nodeId/state/lastSeq/updatedAt 覆盖，
    /// 这样即使 json 里是旧值，客户端看到的也是当前值。
    pub fn list_sessions(&self, limit: i64) -> Result<Vec<Value>, JournalError> {
        self.sessions_inner(limit, false)
    }

    fn sessions_inner(
        &self,
        limit: i64,
        include_archived: bool,
    ) -> Result<Vec<Value>, JournalError> {
        if limit < 1 {
            return Err(JournalError::Validation(
                "limit must be a positive integer".to_string(),
            ));
        }
        let mut statement = self.conn.prepare(
            "SELECT session_id, node_id, state, last_seq, updated_at, json FROM sessions
             ORDER BY COALESCE(updated_at, '') DESC, session_id ASC
             LIMIT ?",
        )?;
        let rows = statement.query_map(params![limit], map_session)?;
        let mut sessions = Vec::new();
        for row in rows {
            let value = row?;
            let archived = value
                .get("archived")
                .and_then(Value::as_bool)
                .unwrap_or(false);
            // 恢复流程要看得到归档会话：归档不等于「里面的活动回合可以不管」。
            if include_archived || !archived {
                sessions.push(value);
            }
        }
        Ok(sessions)
    }

    /// 直接写 artifacts 投影（不追加事件），对齐 Node `upsertArtifact`。
    ///
    /// 成果是**内容**而不是**对话**：写文件不产生对话事件，但列表查询要能看到它。
    /// 合并规则与 Node 一致：已有记录为底、新字段覆盖、去掉 null/undefined 字段。
    pub fn upsert_artifact(&self, input: Value) -> Result<Value, JournalError> {
        let object = input.as_object().cloned().ok_or_else(|| {
            JournalError::Validation("artifact must be a plain object".to_string())
        })?;
        let id = object
            .get("id")
            .or_else(|| object.get("artifactId"))
            .and_then(Value::as_str)
            .filter(|value| !value.is_empty())
            .ok_or_else(|| JournalError::Validation("artifact id is required".to_string()))?
            .to_string();

        let existing = self.object_json("artifact", &id)?;
        let mut merged = match existing {
            Some(Value::Object(map)) => map,
            _ => serde_json::Map::new(),
        };
        // prune：null 字段不写入（Node 的 prune 会跳过 undefined，这里把 null 视为同义，
        // 否则「字段没变」和「字段被清空」会在两端产生不同的 json）。
        for (key, value) in object {
            if value.is_null() {
                continue;
            }
            merged.insert(key, value);
        }
        merged.insert("id".to_string(), Value::String(id.clone()));

        let record = Value::Object(merged);
        let session_id = record
            .get("sessionId")
            .and_then(Value::as_str)
            .map(|value| value.to_string());
        let sha256 = record
            .get("sha256")
            .and_then(Value::as_str)
            .map(|value| value.to_string());
        self.conn.execute(
            "INSERT INTO artifacts(artifact_id, session_id, sha256, json) VALUES(?, ?, ?, ?)
             ON CONFLICT(artifact_id) DO UPDATE SET session_id = excluded.session_id, sha256 = excluded.sha256, json = excluded.json",
            params![id, session_id, sha256, record.to_string()],
        )?;
        Ok(self.object_json("artifact", &id)?.unwrap_or(record))
    }

    /// 按会话列成果，按 id 升序（对齐 Node `listArtifacts`）。
    pub fn list_artifacts(&self, session_id: &str) -> Result<Vec<Value>, JournalError> {
        let mut statement = self
            .conn
            .prepare("SELECT json FROM artifacts WHERE session_id = ? ORDER BY artifact_id ASC")?;
        let rows =
            statement.query_map(params![session_id], |row| row.get::<_, Option<String>>(0))?;
        let mut out = Vec::new();
        for row in rows {
            if let Some(raw) = row? {
                if let Ok(value) = serde_json::from_str::<Value>(&raw) {
                    out.push(value);
                }
            }
        }
        Ok(out)
    }

    /// 按表名读一行 JSON（artifact/notification 这类只读用途）。
    pub fn object_json(&self, table: &str, id: &str) -> Result<Option<Value>, JournalError> {
        let (table, id_column) = match table {
            "artifact" => ("artifacts", "artifact_id"),
            "notification" => ("notifications", "notification_id"),
            other => {
                return Err(JournalError::Validation(format!(
                    "unsupported table: {other}"
                )))
            }
        };
        let raw: Option<String> = self
            .conn
            .query_row(
                &format!("SELECT json FROM {table} WHERE {id_column} = ?"),
                params![id],
                |row| row.get(0),
            )
            .optional()?;
        Ok(raw.and_then(|text| serde_json::from_str(&text).ok()))
    }

    /// 写 `objects` 投影（device / environment / workspace / …），对齐 Node `putObject`。
    pub fn put_object(&self, kind: &str, object: &Value) -> Result<Value, JournalError> {
        if kind.is_empty() {
            return Err(JournalError::Validation(
                "object kind is required".to_string(),
            ));
        }
        let id = object
            .get("id")
            .and_then(Value::as_str)
            .filter(|value| !value.is_empty())
            .ok_or_else(|| JournalError::Validation("object id is required".to_string()))?
            .to_string();
        self.conn.execute(
            "INSERT INTO objects(kind, id, json, updated_at) VALUES(?, ?, ?, ?)
             ON CONFLICT(kind, id) DO UPDATE SET json = excluded.json, updated_at = excluded.updated_at",
            params![kind, id, object.to_string(), crate::time::now_iso()],
        )?;
        Ok(object.clone())
    }

    /// 读 `objects` 投影里的一个对象（device / environment / workspace / …）。
    ///
    /// Node 把这些都放在同一张 `objects(kind, id)` 表里，而不是各建一张表——
    /// 富化会话时要用它把 id 换成客户端直接显示的名字。
    pub fn get_object(&self, kind: &str, id: &str) -> Result<Option<Value>, JournalError> {
        let raw: Option<String> = self
            .conn
            .query_row(
                "SELECT json FROM objects WHERE kind = ? AND id = ?",
                params![kind, id],
                |row| row.get(0),
            )
            .optional()?;
        Ok(raw.and_then(|text| serde_json::from_str(&text).ok()))
    }

    /// 列某类对象，按 updated_at 倒序（对齐 Node `listObjects`）。
    pub fn list_objects(&self, kind: &str, limit: i64) -> Result<Vec<Value>, JournalError> {
        let mut statement = self.conn.prepare(
            "SELECT json FROM objects WHERE kind = ? ORDER BY updated_at DESC, id ASC LIMIT ?",
        )?;
        let rows = statement.query_map(params![kind, limit.max(1)], |row| {
            row.get::<_, Option<String>>(0)
        })?;
        let mut out = Vec::new();
        for row in rows {
            if let Some(raw) = row? {
                if let Ok(value) = serde_json::from_str::<Value>(&raw) {
                    out.push(value);
                }
            }
        }
        Ok(out)
    }

    pub fn interaction_json(&self, request_id: &str) -> Result<Option<Value>, JournalError> {
        let raw: Option<String> = self
            .conn
            .query_row(
                "SELECT json FROM interactions WHERE request_id = ?",
                params![request_id],
                |row| row.get(0),
            )
            .optional()?;
        Ok(raw.and_then(|text| serde_json::from_str(&text).ok()))
    }

    pub fn turn_json(&self, turn_id: &str) -> Result<Option<Value>, JournalError> {
        let raw: Option<String> = self
            .conn
            .query_row(
                "SELECT json FROM turns WHERE turn_id = ?",
                params![turn_id],
                |row| row.get(0),
            )
            .optional()?;
        Ok(raw.and_then(|text| serde_json::from_str(&text).ok()))
    }

    pub fn run_json(&self, run_id: &str) -> Result<Option<Value>, JournalError> {
        let raw: Option<String> = self
            .conn
            .query_row(
                "SELECT json FROM runs WHERE run_id = ?",
                params![run_id],
                |row| row.get(0),
            )
            .optional()?;
        Ok(raw.and_then(|text| serde_json::from_str(&text).ok()))
    }

    /// 投影快照：会话 ID 与 JSON 的确定排序，便于与重建结果逐字段比对。
    pub fn projection_snapshot(&self) -> Result<Vec<(String, Value)>, JournalError> {
        let mut statement = self
            .conn
            .prepare("SELECT session_id, json FROM sessions ORDER BY session_id ASC")?;
        let rows = statement.query_map([], |row| {
            let id: String = row.get(0)?;
            let json: String = row.get(1)?;
            Ok((id, json))
        })?;
        let mut snapshot = Vec::new();
        for row in rows {
            let (id, json) = row?;
            snapshot.push((id, serde_json::from_str(&json).unwrap_or(Value::Null)));
        }
        Ok(snapshot)
    }

    /// 从事件重建会话投影，返回重建出的会话数。
    /// 事件是唯一真相，投影只是索引；重建结果必须与增量维护一致。
    pub fn rebuild_projection(&mut self) -> Result<usize, JournalError> {
        let tx = self
            .conn
            .transaction_with_behavior(TransactionBehavior::Immediate)?;
        tx.execute("DELETE FROM sessions", [])?;
        let events = read_all_events(&tx)?;
        for event in &events {
            project_event(&tx, event)?;
        }
        let count: i64 = tx.query_row("SELECT COUNT(*) FROM sessions", [], |row| row.get(0))?;
        tx.commit()?;
        Ok(count as usize)
    }

    /* ------------------------------------------------------------- resume */

    /// 断点续传的判定：与 Node `checkResume` 同一套规则和同一个 `reason` 取值。
    ///
    /// 规则顺序不能换：先比 `from_seq` 与最新，再判是否落后于最旧事件。
    /// 换成「先判缺口」会让客户端领先（from > latest）的情况被误判成 trimmed。
    pub fn check_resume(
        &self,
        from_seq: i64,
        session_id: Option<&str>,
    ) -> Result<ResumeDecision, JournalError> {
        if from_seq < 0 {
            return Err(JournalError::Validation(
                "from_seq must be a non-negative integer".to_string(),
            ));
        }
        let latest = match session_id {
            Some(session_id) => self.session_last_seq(session_id)?.unwrap_or(0),
            None => self.last_seq()?,
        };
        if from_seq == latest {
            return Ok(ResumeDecision::Replay {
                from_seq,
                latest_seq: latest,
                reason: ResumeReason::UpToDate,
            });
        }
        if from_seq > latest {
            return Ok(ResumeDecision::Snapshot {
                from_seq,
                latest_seq: latest,
                reason: ResumeReason::ClientAhead,
            });
        }
        if let Some(oldest) = self.oldest_seq()? {
            // 客户端要的起点早于最旧事件的前一条：中间已被裁剪，必须重取快照。
            if from_seq < oldest - 1 {
                return Ok(ResumeDecision::Snapshot {
                    from_seq,
                    latest_seq: latest,
                    reason: ResumeReason::Trimmed,
                });
            }
        }
        Ok(ResumeDecision::Replay {
            from_seq,
            latest_seq: latest,
            reason: ResumeReason::Contiguous,
        })
    }

    /// 最旧事件序号；空日志返回 None（与 Node `oldestSeq` 一致）。
    pub fn oldest_seq(&self) -> Result<Option<i64>, JournalError> {
        Ok(self
            .conn
            .query_row("SELECT MIN(seq) FROM events", [], |row| row.get(0))?)
    }

    /* ------------------------------------------------------------- recovery */

    /// 校验投影：在事务里把六类投影清空后从事件重放，比较前后计数，
    /// 然后**回滚**——只诊断，绝不破坏现有数据（对齐 Node `verifyReplay`）。
    /// 顺带报出事件 seq 的缺口：有缺口说明日志本身不完整，重建也不能修复。
    pub fn verify_replay(&mut self) -> Result<ReplayVerification, JournalError> {
        let before = counts(&self.conn)?;
        let gaps = self.seq_gaps()?;

        let tx = self
            .conn
            .transaction_with_behavior(TransactionBehavior::Immediate)?;
        tx.execute(
            "DELETE FROM sessions; DELETE FROM runs; DELETE FROM turns; \
             DELETE FROM interactions; DELETE FROM artifacts; DELETE FROM notifications;",
            [],
        )?;
        let events = read_all_events(&tx)?;
        let replayed = events.len();
        for event in &events {
            project_event(&tx, event)?;
        }
        let after = counts(&tx)?;
        // tx 不 commit：drop 即回滚，原数据保持不变。
        drop(tx);

        // notifications 是有界派生缓存（Node 会按容量裁剪），不参与一致性判定。
        let ok = before.sessions == after.sessions
            && before.runs == after.runs
            && before.turns == after.turns
            && before.interactions == after.interactions
            && before.artifacts == after.artifacts;

        Ok(ReplayVerification {
            ok,
            replayed,
            before,
            after,
            gaps,
        })
    }

    /// 事件 seq 里缺失的区间；空表示从头到尾连续。
    pub fn seq_gaps(&self) -> Result<Vec<(i64, i64)>, JournalError> {
        let mut statement = self
            .conn
            .prepare("SELECT seq FROM events ORDER BY seq ASC")?;
        let rows = statement.query_map([], |row| row.get::<_, i64>(0))?;
        let mut gaps = Vec::new();
        let mut expected = 1;
        for row in rows {
            let seq = row?;
            if seq > expected {
                gaps.push((expected, seq - 1));
            }
            expected = seq + 1;
        }
        Ok(gaps)
    }

    /* ------------------------------------------------------------- receipts */

    /// 收据就是命令行本身的状态：Node `receipts.mjs` 读写的也是 `commands.state`。
    /// 另存一张表会让两个实现看到不同的真相，所以这里直接读 `commands`。
    pub fn receipt(&self, command_id: &str) -> Result<Option<String>, JournalError> {
        Ok(self
            .conn
            .query_row(
                "SELECT state FROM commands WHERE command_id = ?",
                params![command_id],
                |row| row.get(0),
            )
            .optional()?)
    }

    /// 记录收据状态：迁移合法性交给 `core-domain`；时间列语义对齐 Node
    /// —— dispatched 写 `dispatched_at` 并累加 attempts，终态写 `settled_at`。
    pub fn record_receipt(
        &mut self,
        command_id: &str,
        state: &str,
        at: &str,
    ) -> Result<(), JournalError> {
        if command_id.trim().is_empty() {
            return Err(JournalError::Validation(
                "command_id is required".to_string(),
            ));
        }
        if !COMMAND_STATES.contains(&state) {
            return Err(JournalError::Validation(format!(
                "unknown receipt state: {state}"
            )));
        }
        let current = self
            .receipt(command_id)?
            .ok_or_else(|| JournalError::Validation(format!("unknown command: {command_id}")))?;
        if current == state {
            // 幂等：同状态重复上报不算迁移，也不刷新时间。
            return Ok(());
        }
        assert_receipt_transition(&current, state).map_err(JournalError::Validation)?;
        if state == "dispatched" {
            self.conn.execute(
                "UPDATE commands SET state = ?, dispatched_at = ?, attempts = attempts + 1 \
                 WHERE command_id = ?",
                params![state, at, command_id],
            )?;
        } else {
            self.conn.execute(
                "UPDATE commands SET state = ?, settled_at = ? WHERE command_id = ?",
                params![state, at, command_id],
            )?;
        }
        Ok(())
    }
}

fn map_session(row: &rusqlite::Row<'_>) -> rusqlite::Result<Value> {
    let text: String = row.get(5)?;
    let mut session =
        serde_json::from_str::<serde_json::Map<String, Value>>(&text).unwrap_or_default();
    session.insert("id".into(), json!(row.get::<_, String>(0)?));
    session.insert("state".into(), json!(row.get::<_, String>(2)?));
    session.insert("lastSeq".into(), json!(row.get::<_, i64>(3)?));
    for (column, key) in [(1, "nodeId"), (4, "updatedAt")] {
        if let Some(value) = row.get::<_, Option<String>>(column)? {
            session.insert(key.into(), Value::String(value));
        } else {
            session.entry(key).or_insert(Value::Null);
        }
    }
    Ok(Value::Object(session))
}

/// 行 → 事件。三处查询共用，避免列顺序各自写一遍。
fn map_event(row: &rusqlite::Row<'_>) -> rusqlite::Result<StoredEvent> {
    let payload: String = row.get(5)?;
    Ok(StoredEvent {
        id: row.get(0)?,
        seq: row.get(1)?,
        kind: row.get(2)?,
        session_id: row.get(3)?,
        ts: row.get(4)?,
        payload: serde_json::from_str(&payload).unwrap_or(Value::Null),
    })
}
