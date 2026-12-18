//! PA 同步确定性原语（S2-0201 的 `sync` crate）。
//!
//! 唯一基准是 Node 参考实现 `sync/cursors.mjs`：稳定序列化、内容哈希、PA 全序键与排序、
//! 日志确定性合并、操作排序、游标合并/确认/序列化、Lamport 时钟、下一期望序号。
//! 这里只做确定性判定，不做 IO；两端用同一份 `fixtures/contract-golden/golden.json`
//! 的 `sync` 段对拍（tests/golden.rs）。发现语义不足时先改 contracts + fixtures，
//! 再同步两端，禁止在此处自造规则。
//!
//! SHA-256 复用 `core-domain` 的自实现（ADR-0006 零运行时依赖），PA 全序比较复用
//! `pa-contract` 的 HLC 比较，本 crate 不重复实现这些底层算法。
use serde_json::Value;
use std::collections::BTreeMap;

pub mod migrate;

use core_domain::sha256;

/// 与 Node `cursors.mjs` 的 `CURSOR_SCHEMA_VERSION` 一致。
pub const CURSOR_SCHEMA_VERSION: i64 = 1;

/// 与 Node `CursorError.code` 同名，供 fixture 逐字比对。
#[derive(Debug, PartialEq, Eq)]
pub enum CursorError {
    PeerRequired,
    InvalidSeq,
    ParseFailed,
    SchemaMismatch,
    Invalid,
    Mismatch,
}

impl CursorError {
    pub fn code(self) -> &'static str {
        match self {
            CursorError::PeerRequired => "PEER_REQUIRED",
            CursorError::InvalidSeq => "INVALID_SEQ",
            CursorError::ParseFailed => "CURSOR_PARSE_FAILED",
            CursorError::SchemaMismatch => "CURSOR_SCHEMA_MISMATCH",
            CursorError::Invalid => "CURSOR_INVALID",
            CursorError::Mismatch => "CURSOR_MISMATCH",
        }
    }
}

/// 稳定序列化：对象键按码点序排序，数组保序。与 Node `stableStringify` 逐字一致。
///
/// 数字、布尔、字符串、null 的字面量格式必须与 `JSON.stringify` 相同，否则内容哈希
/// 会与 Node 算出不同值，两端选不出同一个「赢家」。
pub fn stable_stringify(value: &Value) -> String {
    match value {
        Value::Null => "null".to_string(),
        Value::Bool(b) => b.to_string(),
        Value::Number(n) => n.to_string(),
        Value::String(s) => serde_json::to_string(s).unwrap_or_default(),
        Value::Array(items) => {
            let parts: Vec<String> = items.iter().map(stable_stringify).collect();
            format!("[{}]", parts.join(","))
        }
        Value::Object(map) => {
            let mut keys: Vec<&String> = map.keys().collect();
            keys.sort();
            let parts: Vec<String> = keys
                .iter()
                .map(|key| {
                    format!(
                        "{}:{}",
                        serde_json::to_string(key).unwrap_or_default(),
                        stable_stringify(&map[*key])
                    )
                })
                .collect();
            format!("{{{}}}", parts.join(","))
        }
    }
}

/// 内容哈希：SHA-256(稳定序列化)。与 Node `contentHash` 一致。
pub fn content_hash(value: &Value) -> String {
    sha256::digest_hex(stable_stringify(value).as_bytes())
}

/// PA 全序键：`${hlc}|${sourceNode}|${id}`（与 Node `paOrderKey` 一致）。
///
/// 仅当消息已带 `hlc` 与 `sourceNode` 字符串时直接拼接；否则回退到 canonical 映射
/// （此处只处理 canonical 形状，历史形状由调用方先经兼容层归一）。
pub fn pa_order_key(message: &Value) -> String {
    let hlc = message.get("hlc").and_then(Value::as_str).unwrap_or("");
    let source = message
        .get("sourceNode")
        .and_then(Value::as_str)
        .unwrap_or("");
    let id = message.get("id").and_then(Value::as_str).unwrap_or("");
    format!("{hlc}|{source}|{id}")
}

/// 按 PA 全序键码点序排序，与到达顺序、运行环境无关（与 Node `sortPaMessages` 一致）。
pub fn sort_pa_messages(messages: &[Value]) -> Vec<Value> {
    let mut out: Vec<Value> = messages.to_vec();
    out.sort_by_key(pa_order_key);
    out
}

/// 合并两端 PA 日志（与 Node `mergePaLog` 一致）。
///
/// - 按 id 去重；
/// - 同 id 同内容（哈希相等）静默忽略；
/// - 同 id 不同内容（分叉）按内容哈希字典序取小者为赢家，标记 `conflict` 并记录
///   落选方的 `alternateHash`，保证两端一致；
/// - 输出按 PA 全序排列。
///
/// 返回每条消息的 `{ id, conflict, alternateHash }`，与 fixture 逐字段对拍。
pub fn merge_pa_log(local: &[Value], remote: &[Value]) -> Vec<Value> {
    #[derive(Clone)]
    struct Entry {
        message: Value,
        hash: String,
    }

    let mut by_id: BTreeMap<String, Entry> = BTreeMap::new();

    let mut ingest = |message: &Value| {
        let id = match message.get("id").and_then(Value::as_str) {
            Some(id) if !id.is_empty() => id.to_string(),
            _ => return,
        };
        let hash = content_hash(message);
        let existing = by_id.get(&id).cloned();
        match existing {
            None => {
                by_id.insert(
                    id,
                    Entry {
                        message: message.clone(),
                        hash,
                    },
                );
            }
            Some(prev) => {
                if prev.hash == hash {
                    return;
                }
                let keep_incoming = hash < prev.hash;
                let (winner, winner_hash, loser_hash) = if keep_incoming {
                    (message.clone(), hash, prev.hash)
                } else {
                    (prev.message.clone(), prev.hash, hash)
                };
                let mut winner = winner;
                winner["conflict"] = Value::Bool(true);
                winner["alternateHash"] = Value::String(loser_hash);
                by_id.insert(
                    id,
                    Entry {
                        message: winner,
                        hash: winner_hash,
                    },
                );
            }
        }
    };

    for message in local {
        ingest(message);
    }
    for message in remote {
        ingest(message);
    }

    let merged: Vec<Value> = by_id.into_values().map(|entry| entry.message).collect();
    sort_pa_messages(&merged)
        .into_iter()
        .map(|message| {
            let conflict = message
                .get("conflict")
                .and_then(Value::as_bool)
                .unwrap_or(false);
            let alternate = message
                .get("alternateHash")
                .and_then(Value::as_str)
                .map(str::to_string);
            serde_json::json!({
                "id": message.get("id").and_then(Value::as_str).unwrap_or(""),
                "conflict": conflict,
                "alternateHash": alternate,
            })
        })
        .collect()
}

/// 操作按 `seq` 升序排序（与 Node `orderOps` 一致）。
pub fn order_ops(ops: &[Value]) -> Vec<Value> {
    let mut out: Vec<Value> = ops.to_vec();
    out.sort_by(|a, b| {
        let sa = a.get("seq").and_then(Value::as_i64).unwrap_or(0);
        let sb = b.get("seq").and_then(Value::as_i64).unwrap_or(0);
        sa.cmp(&sb)
    });
    out
}

/// 合并两个游标，取确定的最大进度（与 Node `mergeCursors` 一致）。
///
/// peer/stream 不一致时报 `CURSOR_MISMATCH`，不静默合并。
///
/// 基准选择顺序与 Node 完全相同：先比 `remoteSeq`，相等时比 `updatedAt`（字符串比较，
/// ISO 时间可直接比），最后才取 `a`。`updatedAt` 若只按「相等就取 a」处理，两副本
/// `remoteSeq` 相同但 `updatedAt` 不同时就会选错基准，把较新的 `lastError` 等字段丢掉。
pub fn merge_cursors(a: &Value, b: &Value) -> Result<Value, CursorError> {
    match (a.is_null(), b.is_null()) {
        (true, _) => return Ok(b.clone()),
        (_, true) => return Ok(a.clone()),
        _ => {}
    }
    let ap = a.get("peerId").and_then(Value::as_str).unwrap_or("");
    let bp = b.get("peerId").and_then(Value::as_str).unwrap_or("");
    let as_ = a.get("stream").and_then(Value::as_str).unwrap_or("");
    let bs = b.get("stream").and_then(Value::as_str).unwrap_or("");
    if ap != bp || as_ != bs {
        return Err(CursorError::Mismatch);
    }

    let ar = a.get("remoteSeq").and_then(Value::as_i64).unwrap_or(0);
    let br = b.get("remoteSeq").and_then(Value::as_i64).unwrap_or(0);
    let aack = a.get("ackSeq").and_then(Value::as_i64).unwrap_or(0);
    let back = b.get("ackSeq").and_then(Value::as_i64).unwrap_or(0);
    let asnapshot = a
        .get("snapshotVersion")
        .and_then(Value::as_i64)
        .unwrap_or(0);
    let bsnapshot = b
        .get("snapshotVersion")
        .and_then(Value::as_i64)
        .unwrap_or(0);
    let aupdated = a.get("updatedAt").and_then(Value::as_str).unwrap_or("");
    let bupdated = b.get("updatedAt").and_then(Value::as_str).unwrap_or("");

    let base = if ar > br {
        a
    } else if br > ar {
        b
    } else if aupdated >= bupdated {
        a
    } else {
        b
    };
    let mut out = base.clone();
    out["peerId"] = Value::String(ap.to_string());
    out["stream"] = Value::String(as_.to_string());
    out["remoteSeq"] = Value::from(ar.max(br));
    out["ackSeq"] = Value::from(aack.max(back));
    out["snapshotVersion"] = Value::from(asnapshot.max(bsnapshot));
    Ok(out)
}

/// Lamport 时钟：本地 tick 自增，远端 observe 取较大值（与 Node `createLamportClock` 一致）。
pub struct LamportClock {
    value: i64,
}

impl LamportClock {
    pub fn new(initial: i64) -> Self {
        LamportClock {
            value: if initial >= 0 { initial } else { 0 },
        }
    }
    pub fn tick(&mut self) -> i64 {
        self.value += 1;
        self.value
    }
    pub fn observe(&mut self, remote: i64) -> i64 {
        if remote > self.value {
            self.value = remote;
        }
        self.value
    }
    pub fn value(&self) -> i64 {
        self.value
    }
}

/// 下一期望序号：`remoteSeq + 1`，缺省按 0（与 Node `nextExpectedSeq` 一致）。
pub fn next_expected_seq(cursor: Option<&Value>) -> i64 {
    let remote = cursor
        .and_then(|c| c.get("remoteSeq"))
        .and_then(Value::as_i64);
    (remote.unwrap_or(0)) + 1
}

/// 确认游标：`ackSeq` 只前进（与 Node `acknowledgeCursor` 一致）。
///
/// 返回确认后的新 `ackSeq`；`seq` 非正整数时报错。
pub fn acknowledge_cursor(cursor: &mut Value, seq: i64) -> Result<i64, CursorError> {
    if seq < 0 {
        return Err(CursorError::InvalidSeq);
    }
    let ack = cursor.get("ackSeq").and_then(Value::as_i64).unwrap_or(0);
    if seq > ack {
        cursor["ackSeq"] = Value::from(seq);
    }
    Ok(cursor.get("ackSeq").and_then(Value::as_i64).unwrap_or(0))
}

/// 生成游标 ID。Node 用 `randomUUID`（`cur_` + 32 位十六进制）；这里没有 uuid 依赖，
/// 用「时间 + 单调计数」的 SHA-256 派生，保证唯一且可复现（与 `pa_migrate` 同思路）。
static CURSOR_COUNTER: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);

fn new_cursor_id(now_iso: &str) -> String {
    let count = CURSOR_COUNTER.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
    let seed = format!("coda-sync-cursor:{now_iso}:{count}");
    format!("cur_{}", &sha256::digest_hex(seed.as_bytes())[..32])
}

/// 新建同步游标（与 Node `createSyncCursor` 同形）。
///
/// Node 的 `id` 是随机 UUID、`updatedAt` 取当前时间；这里 `id` 由时间+计数派生，
/// `updatedAt` 由调用方传入（Rust 侧不内置系统时钟读取，保持纯函数、可测试）。
pub fn create_sync_cursor(
    peer_id: &str,
    stream: &str,
    now_iso: &str,
) -> Result<Value, CursorError> {
    if peer_id.is_empty() {
        return Err(CursorError::PeerRequired);
    }
    Ok(serde_json::json!({
        "schemaVersion": CURSOR_SCHEMA_VERSION,
        "id": new_cursor_id(now_iso),
        "peerId": peer_id,
        "stream": stream,
        "remoteSeq": 0,
        "ackSeq": 0,
        "snapshotVersion": 0,
        "updatedAt": now_iso,
        "lastError": Value::Null,
    }))
}

/// `advanceCursor` 的结果。字段与 Node 返回对象对应。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AdvanceOutcome {
    /// 是否前进了一格（`seq == remoteSeq + 1`）。
    pub advanced: bool,
    /// 是否因重复（`seq <= remoteSeq`）被跳过。
    pub skipped: bool,
    /// 跳号缺口大小（`seq > remoteSeq + 1` 时为正）。
    pub gap: i64,
    /// 期望的下一个序号（仅跳号时给出）。
    pub expected: Option<i64>,
}

/// 前进一格；跳号返回 gap 且**不修改游标**（与 Node `advanceCursor` 一致）。
pub fn advance_cursor(
    cursor: &mut Value,
    seq: i64,
    at_iso: &str,
) -> Result<AdvanceOutcome, CursorError> {
    if seq < 1 {
        return Err(CursorError::InvalidSeq);
    }
    let remote = cursor.get("remoteSeq").and_then(Value::as_i64).unwrap_or(0);
    if seq <= remote {
        return Ok(AdvanceOutcome {
            advanced: false,
            skipped: true,
            gap: 0,
            expected: None,
        });
    }
    if seq != remote + 1 {
        return Ok(AdvanceOutcome {
            advanced: false,
            skipped: false,
            gap: seq - remote - 1,
            expected: Some(remote + 1),
        });
    }
    cursor["remoteSeq"] = Value::from(seq);
    cursor["updatedAt"] = Value::from(at_iso);
    Ok(AdvanceOutcome {
        advanced: true,
        skipped: false,
        gap: 0,
        expected: None,
    })
}

/// 解析游标（与 Node `parseCursor` 一致）：接受 JSON 字符串或对象；
/// JSON 非法或非对象报 `CURSOR_PARSE_FAILED`，schema 版本不符报 `CURSOR_SCHEMA_MISMATCH`，
/// 缺 `peerId`/`remoteSeq` 或 `remoteSeq` 为负报 `CURSOR_INVALID`。
pub fn parse_cursor(input: &Value) -> Result<Value, CursorError> {
    let parsed = match input {
        Value::String(text) => {
            serde_json::from_str::<Value>(text).map_err(|_| CursorError::ParseFailed)?
        }
        other => other.clone(),
    };
    if !parsed.is_object() {
        return Err(CursorError::ParseFailed);
    }
    let schema = parsed.get("schemaVersion").and_then(Value::as_i64);
    if schema != Some(CURSOR_SCHEMA_VERSION) {
        return Err(CursorError::SchemaMismatch);
    }
    let peer_ok = parsed
        .get("peerId")
        .and_then(Value::as_str)
        .map(|value| !value.is_empty())
        .unwrap_or(false);
    let remote_ok = parsed
        .get("remoteSeq")
        .and_then(Value::as_i64)
        .map(|value| value >= 0)
        .unwrap_or(false);
    if !peer_ok || !remote_ok {
        return Err(CursorError::Invalid);
    }
    Ok(parsed)
}

/// 能否从 `earliestRetainedSeq` 起续传：`remoteSeq + 1 >= earliestRetainedSeq`。
/// 与 Node `canResumeFrom` 一致；没有游标时一律 false。
pub fn can_resume_from(cursor: Option<&Value>, earliest_retained_seq: i64) -> bool {
    match cursor {
        None => false,
        Some(value) => {
            let remote = value.get("remoteSeq").and_then(Value::as_i64).unwrap_or(0);
            remote + 1 >= earliest_retained_seq
        }
    }
}

/// 序列化游标，键顺序与 Node `serializeCursor`（`JSON.stringify` 的插入序）一致。
///
/// 不能依赖 `serde_json` 默认的键排序，否则键顺序与 Node 不同、fixture 对不上。
pub fn serialize_cursor(cursor: &Value) -> String {
    let schema = cursor
        .get("schemaVersion")
        .and_then(Value::as_i64)
        .unwrap_or(CURSOR_SCHEMA_VERSION);
    let id = cursor.get("id").and_then(Value::as_str).unwrap_or("");
    let peer = cursor.get("peerId").and_then(Value::as_str).unwrap_or("");
    let stream = cursor.get("stream").and_then(Value::as_str).unwrap_or("");
    let remote = cursor.get("remoteSeq").and_then(Value::as_i64).unwrap_or(0);
    let ack = cursor.get("ackSeq").and_then(Value::as_i64).unwrap_or(0);
    let snapshot = cursor
        .get("snapshotVersion")
        .and_then(Value::as_i64)
        .unwrap_or(0);
    let updated = cursor
        .get("updatedAt")
        .and_then(Value::as_str)
        .unwrap_or("");
    let last_error = match cursor.get("lastError") {
        Some(Value::String(s)) => serde_json::to_string(s).unwrap_or_default(),
        Some(Value::Null) | None => "null".to_string(),
        Some(other) => other.to_string(),
    };
    format!(
        "{{\"schemaVersion\":{schema},\"id\":{idj},\"peerId\":{peerj},\"stream\":{streamj},\"remoteSeq\":{remote},\"ackSeq\":{ack},\"snapshotVersion\":{snapshot},\"updatedAt\":{updatedj},\"lastError\":{last_error}}}",
        idj = serde_json::to_string(id).unwrap_or_default(),
        peerj = serde_json::to_string(peer).unwrap_or_default(),
        streamj = serde_json::to_string(stream).unwrap_or_default(),
        updatedj = serde_json::to_string(updated).unwrap_or_default(),
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn stable_stringify_matches_node() {
        assert_eq!(
            stable_stringify(&json!({"b": 2, "a": 1, "c": {"z": 1, "a": 2}})),
            "{\"a\":1,\"b\":2,\"c\":{\"a\":2,\"z\":1}}"
        );
        assert_eq!(
            stable_stringify(&json!([1, "two", {"b": 1, "a": 2}, null, true])),
            "[1,\"two\",{\"a\":2,\"b\":1},null,true]"
        );
        assert_eq!(
            stable_stringify(&json!({"n": 3.5, "s": "x", "b": false, "nil": null})),
            "{\"b\":false,\"n\":3.5,\"nil\":null,\"s\":\"x\"}"
        );
    }

    #[test]
    fn content_hash_matches_node() {
        assert_eq!(
            content_hash(&json!({"b": 2, "a": 1})),
            "43258cff783fe7036d8a43033f830adfc60ec037382473548ac742b888292777"
        );
        assert_eq!(
            content_hash(&json!("hello")),
            "5aa762ae383fbb727af3c7a36d4940a5b8c40a989452d2304fc958ff3f354e7a"
        );
    }

    #[test]
    fn merge_pa_log_conflict_picks_smaller_hash() {
        let local = json!([{"id": "pm_1", "paId": "pa_sync", "sourceNode": "dev_a", "hlc": "0001.0.dev_a", "seq": 1, "role": "user", "content": "c-pm_1"}]);
        let remote = json!([{"id": "pm_1", "paId": "pa_sync", "sourceNode": "dev_a", "hlc": "0001.0.dev_a", "seq": 1, "role": "user", "content": "different"}]);
        let local = local.as_array().unwrap();
        let remote = remote.as_array().unwrap();
        let merged = merge_pa_log(local, remote);
        assert_eq!(merged.len(), 1);
        assert_eq!(merged[0]["conflict"], json!(true));
        assert_eq!(
            merged[0]["alternateHash"],
            json!("f2dd4a4305eb0b1c2d5f66f2b064863d1ab462d8b5dcd25dcd5f57f1525fb6b0")
        );
    }
}
