//! 事件、命令状态机、收据映射与同步游标（S2-0102 / S2-0104 / S2-RUST-001）。
//!
//! 唯一基准是 Node 参考实现：`contracts/events.mjs`、`contracts/commands.mjs`、
//! `contracts/receipts.mjs`、`sync/cursors.mjs`。这里只做领域判定，不做 IO。
//! 两端用同一份 `fixtures/contract-golden/golden.json` 对拍（tests/golden.rs）；
//! 发现语义不足时先改 contracts + fixtures，再同步两端，禁止在 Rust 里自造规则。
use serde_json::Value;

/// SHA-256（FIPS 180-4）自实现，ADR-0006 零运行时依赖。
///
/// 从 `core-journal` 上移到纯领域层：内容哈希是 PA 同步原语（`sync` crate）与成果内容寻址
/// 共用的确定性判定，不应让领域层依赖带 rusqlite 的存储层。`core-journal` 通过再导出保持兼容。
pub mod sha256;

pub const EVENT_KINDS: [&str; 14] = [
    "message",
    "reasoning",
    "tool",
    "plan",
    "error",
    "subagent",
    "status",
    "interaction",
    "terminal",
    "artifact",
    "notification",
    "session",
    "turn",
    "run",
];

/// 只有这些事件允许没有 sessionId（与 contracts/events.mjs 的 CORE_SCOPED 一致）。
pub const CORE_SCOPED_EVENT_KINDS: [&str; 2] = ["notification", "session"];

pub const COMMAND_STATES: [&str; 7] = [
    "accepted",
    "dispatched",
    "succeeded",
    "failed",
    "expired",
    "superseded",
    "unknown",
];

pub const TERMINAL_COMMAND_STATES: [&str; 5] =
    ["succeeded", "failed", "expired", "superseded", "unknown"];

pub const COMMAND_KINDS: [&str; 15] = [
    "session.create",
    "session.resume",
    "session.fork",
    "turn.send",
    "turn.steer",
    "turn.stop",
    "interaction.answer",
    "model.set",
    "workspace.create",
    "terminal.open",
    "terminal.resize",
    "terminal.close",
    "artifact.put",
    "pa.send",
    "device.pair",
];

/// Android 桥的旧收据名字 ↔ canonical。两侧只允许通过本表转换。
pub fn android_receipt_state(name: &str) -> Option<&'static str> {
    match name {
        "STARTED" => Some("dispatched"),
        "DONE" => Some("succeeded"),
        "FAILED" => Some("failed"),
        "UNKNOWN" => Some("unknown"),
        _ => None,
    }
}

pub fn canonical_receipt_state(name: &str) -> Option<&'static str> {
    match name {
        "dispatched" => Some("STARTED"),
        "succeeded" => Some("DONE"),
        "failed" => Some("FAILED"),
        "unknown" => Some("UNKNOWN"),
        // accepted 表示「已持久化、尚未开始执行」，Android 侧只能先 begin() 再执行。
        "accepted" => Some("STARTED"),
        _ => None,
    }
}

pub fn to_canonical_receipt_state(name: Option<&str>) -> Option<String> {
    let name = name?;
    if name.is_empty() {
        return None;
    }
    if let Some(canonical) = android_receipt_state(name) {
        return Some(canonical.to_string());
    }
    if COMMAND_STATES.contains(&name) {
        return Some(name.to_string());
    }
    None
}

pub fn to_android_receipt_state(name: Option<&str>) -> Option<String> {
    let name = name?;
    if name.is_empty() {
        return None;
    }
    canonical_receipt_state(name).map(str::to_string)
}

pub fn is_terminal_command_state(state: &str) -> bool {
    TERMINAL_COMMAND_STATES.contains(&state)
}

/// 事件校验：返回错误列表，顺序与 Node `validateEvent` 一致。
pub fn validate_event(event: &Value) -> Vec<String> {
    let Some(object) = event.as_object() else {
        return vec!["event must be object".to_string()];
    };
    let mut errors = Vec::new();
    let kind = object.get("kind").and_then(Value::as_str).unwrap_or("");
    if !EVENT_KINDS.contains(&kind) {
        errors.push("invalid kind".to_string());
    }
    let scoped = CORE_SCOPED_EVENT_KINDS.contains(&kind);
    let has_session = object
        .get("sessionId")
        .and_then(Value::as_str)
        .map(|id| !id.is_empty())
        .unwrap_or(false);
    if !scoped && !has_session {
        errors.push("missing sessionId".to_string());
    }
    let seq_ok = object
        .get("seq")
        .and_then(Value::as_i64)
        .filter(|seq| *seq >= 1)
        .is_some();
    if !seq_ok {
        errors.push("invalid seq".to_string());
    }
    errors
}

/// 命令状态迁移校验：`Ok(())` 表示允许，`Err(message)` 与 Node 抛出的消息逐字一致。
pub fn assert_command_transition(from: &str, to: &str) -> Result<(), String> {
    if !COMMAND_STATES.contains(&to) {
        return Err(format!("unknown state {to}"));
    }
    if TERMINAL_COMMAND_STATES.contains(&from) {
        return Err(format!("command already terminal: {from}"));
    }
    if from == "accepted" && to != "dispatched" {
        return Err("accepted can only → dispatched".to_string());
    }
    Ok(())
}

/// 收据迁移校验：终端收据不得改写，accepted 只能进 dispatched。
pub fn assert_receipt_transition(from: &str, to: &str) -> Result<(), String> {
    if !COMMAND_STATES.contains(&to) {
        return Err(format!("unknown receipt state: {to}"));
    }
    if TERMINAL_COMMAND_STATES.contains(&from) {
        return Err(format!("receipt already terminal: {from}"));
    }
    if from == "accepted" && to != "dispatched" {
        return Err("accepted can only → dispatched".to_string());
    }
    Ok(())
}

pub const CURSOR_SCHEMA_VERSION: i64 = 1;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum CursorError {
    InvalidSeq,
    ParseFailed,
    SchemaMismatch,
    Invalid,
}

impl CursorError {
    /// 与 Node `CursorError.code` 同名，供 fixture 逐字比对。
    pub fn code(self) -> &'static str {
        match self {
            CursorError::InvalidSeq => "INVALID_SEQ",
            CursorError::ParseFailed => "CURSOR_PARSE_FAILED",
            CursorError::SchemaMismatch => "CURSOR_SCHEMA_MISMATCH",
            CursorError::Invalid => "CURSOR_INVALID",
        }
    }
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct AdvanceOutcome {
    pub advanced: bool,
    pub skipped: bool,
    pub gap: i64,
    pub expected: Option<i64>,
    pub remote_seq: i64,
}

/// 游标只前进；跳号返回 gap 且不改动游标（与 `advanceCursor` 一致）。
pub fn advance_cursor(remote_seq: i64, seq: i64) -> Result<AdvanceOutcome, CursorError> {
    if seq < 1 {
        return Err(CursorError::InvalidSeq);
    }
    if seq <= remote_seq {
        return Ok(AdvanceOutcome {
            advanced: false,
            skipped: true,
            gap: 0,
            expected: None,
            remote_seq,
        });
    }
    if seq != remote_seq + 1 {
        return Ok(AdvanceOutcome {
            advanced: false,
            skipped: false,
            gap: seq - remote_seq - 1,
            expected: Some(remote_seq + 1),
            remote_seq,
        });
    }
    Ok(AdvanceOutcome {
        advanced: true,
        skipped: false,
        gap: 0,
        expected: None,
        remote_seq: seq,
    })
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct ParsedCursor {
    pub remote_seq: i64,
}

/// 解析游标：schema 版本不符必须显式报错，不得静默按默认值处理。
pub fn parse_cursor(json: &str) -> Result<ParsedCursor, CursorError> {
    let parsed: Value = serde_json::from_str(json).map_err(|_| CursorError::ParseFailed)?;
    let object = parsed.as_object().ok_or(CursorError::ParseFailed)?;
    let version = object
        .get("schemaVersion")
        .and_then(Value::as_i64)
        .ok_or(CursorError::Invalid)?;
    if version != CURSOR_SCHEMA_VERSION {
        return Err(CursorError::SchemaMismatch);
    }
    let peer_ok = object
        .get("peerId")
        .and_then(Value::as_str)
        .map(|peer| !peer.is_empty())
        .unwrap_or(false);
    let remote_seq = object.get("remoteSeq").and_then(Value::as_i64);
    match (peer_ok, remote_seq) {
        (true, Some(seq)) if seq >= 0 => Ok(ParsedCursor { remote_seq: seq }),
        _ => Err(CursorError::Invalid),
    }
}

pub fn can_resume_from(remote_seq: i64, earliest_retained_seq: i64) -> bool {
    remote_seq + 1 >= earliest_retained_seq
}
