//! Coda canonical PA 契约（S2-0101 / S2-0104）。
//!
//! 唯一基准是 `platform/pa/schema.mjs` + `platform/pa/merge.mjs`：
//! - HLC 格式 `PPPPPPPPPPPPPPP:CCCCCC:node`，全序 = 物理毫秒 → 计数器 → 节点 ID → 消息 ID；
//! - 合并 = 按消息 ID 去重、同 ID 内容分叉按规范化 JSON 码点序取较小者、同节点同 seq 不同 ID
//!   全部保留并报告冲突、replyTo 只解析关系（孤儿保留）、结果与输入顺序无关。
//!
//! 本 crate 不做 IO、不读数据库、不调用适配器：它只定义领域形状与确定性算法，
//! 用同一份 `fixtures/pa-golden/golden.json` 与 Node 参考实现对拍（tests/golden.rs）。
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};

pub const PA_SCHEMA_VERSION: u32 = 1;
pub const PA_MESSAGE_ROLES: [&str; 3] = ["user", "assistant", "system"];
pub const PA_MESSAGE_ORIGINS: [&str; 3] = ["local", "sync", "migration"];

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq, Eq)]
pub struct Attachment {
    #[serde(rename = "artifactId")]
    pub artifact_id: String,
    pub name: String,
    #[serde(rename = "mimeType")]
    pub mime_type: String,
    pub size: i64,
}

#[derive(Serialize, Deserialize, Clone, Debug)]
pub struct PaMessage {
    pub id: String,
    #[serde(rename = "paId")]
    pub pa_id: String,
    #[serde(rename = "sourceNode")]
    pub source_node: String,
    pub role: String,
    pub content: String,
    #[serde(default)]
    pub attachments: Vec<Attachment>,
    #[serde(rename = "replyTo", default)]
    pub reply_to: Option<String>,
    pub seq: i64,
    pub ts: String,
    pub hlc: String,
    #[serde(rename = "schemaVersion")]
    pub schema_version: i64,
    #[serde(default)]
    pub origin: Option<String>,
}

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq, Eq)]
pub struct Hlc {
    pub physical: u64,
    pub counter: u32,
    pub node: String,
}

pub fn format_hlc(physical: u64, counter: u32, node: &str) -> Result<String, String> {
    if physical > 999_999_999_999_999 {
        return Err(format!("invalid HLC physical: {physical}"));
    }
    if counter > 999_999 {
        return Err(format!("invalid HLC counter: {counter}"));
    }
    if node.is_empty() || node.contains(':') {
        return Err(format!("invalid HLC nodeId: {node}"));
    }
    Ok(format!("{physical:015}:{counter:06}:{node}"))
}

pub fn parse_hlc(hlc: &str) -> Result<Hlc, String> {
    let parts: Vec<&str> = hlc.split(':').collect();
    if parts.len() != 3 {
        return Err(format!("invalid HLC: {hlc}"));
    }
    let physical = parts[0]
        .parse::<u64>()
        .map_err(|_| format!("invalid HLC: {hlc}"))?;
    let counter = parts[1]
        .parse::<u32>()
        .map_err(|_| format!("invalid HLC: {hlc}"))?;
    let node = parts[2];
    if parts[0].len() != 15 || parts[1].len() != 6 || node.is_empty() {
        return Err(format!("invalid HLC: {hlc}"));
    }
    Ok(Hlc {
        physical,
        counter,
        node: node.to_string(),
    })
}

/// 码点序比较（Rust 字符串字节序对 ASCII/UTF-8 与码点序一致，不含 locale 影响）。
fn cmp_str(a: &str, b: &str) -> std::cmp::Ordering {
    a.cmp(b)
}

pub fn compare_hlc(a: &str, b: &str) -> Result<std::cmp::Ordering, String> {
    let left = parse_hlc(a)?;
    let right = parse_hlc(b)?;
    Ok(left
        .physical
        .cmp(&right.physical)
        .then(left.counter.cmp(&right.counter))
        .then_with(|| cmp_str(&left.node, &right.node)))
}

pub fn compare_pa_messages(a: &PaMessage, b: &PaMessage) -> Result<std::cmp::Ordering, String> {
    Ok(compare_hlc(&a.hlc, &b.hlc)?
        .then_with(|| cmp_str(&a.source_node, &b.source_node))
        .then_with(|| cmp_str(&a.id, &b.id)))
}

fn is_id_of(id: &str, prefix: &str) -> bool {
    id.starts_with(&format!("{prefix}_")) && id.len() > prefix.len() + 1
}

/// 粗略的 ISO-8601 校验，镜像 Node `Date.parse(ts)` 的常见输入：
/// `YYYY-MM-DD` 或 `YYYY-MM-DDTHH:MM[:SS[.sss]](Z|±HH:MM)?`，并要求月/日/时/分/秒在合法范围。
fn is_iso_timestamp(text: &str) -> bool {
    let bytes = text.as_bytes();
    if bytes.len() < 10 || bytes[4] != b'-' || bytes[7] != b'-' {
        return false;
    }
    let parse_num = |range: std::ops::Range<usize>| -> Option<i64> {
        text.get(range).and_then(|part| part.parse::<i64>().ok())
    };
    let Some(year) = parse_num(0..4) else {
        return false;
    };
    let Some(month) = parse_num(5..7) else {
        return false;
    };
    let Some(day) = parse_num(8..10) else {
        return false;
    };
    if !(1..=12).contains(&month) || day < 1 || day > days_in_month(year, month) {
        return false;
    }
    if bytes.len() == 10 {
        return true;
    }
    if !matches!(bytes[10], b'T' | b' ') {
        return false;
    }
    let rest = &text[11..];
    // 时间部分：HH:MM[:SS[.sss]]
    let (clock, _zone) = match rest.find(|c| matches!(c, 'Z' | 'z' | '+' | '-')) {
        Some(index) => (&rest[..index], &rest[index..]),
        None => (rest, ""),
    };
    let mut parts = clock.split(':');
    let Some(hour) = parts.next().and_then(|v| v.parse::<i64>().ok()) else {
        return false;
    };
    let Some(minute) = parts.next().and_then(|v| v.parse::<i64>().ok()) else {
        return false;
    };
    if hour > 23 || minute > 59 {
        return false;
    }
    if let Some(second_part) = parts.next() {
        let second = second_part
            .split('.')
            .next()
            .unwrap_or("")
            .parse::<i64>()
            .ok();
        match second {
            Some(value) if (0..=60).contains(&value) => {}
            _ => return false,
        }
    }
    true
}

fn days_in_month(year: i64, month: i64) -> i64 {
    match month {
        1 | 3 | 5 | 7 | 8 | 10 | 12 => 31,
        4 | 6 | 9 | 11 => 30,
        2 => {
            if (year % 4 == 0 && year % 100 != 0) || year % 400 == 0 {
                29
            } else {
                28
            }
        }
        _ => 0,
    }
}

pub fn validate_pa_message(m: &PaMessage) -> Vec<String> {
    let mut errors = Vec::new();
    if !is_id_of(&m.id, "pm") {
        errors.push("id must be a pm_ prefixed ID".to_string());
    }
    if !is_id_of(&m.pa_id, "pa") {
        errors.push("paId must be a pa_ prefixed ID".to_string());
    }
    if !is_id_of(&m.source_node, "dev") {
        errors.push("sourceNode must be a dev_ prefixed ID".to_string());
    }
    if !PA_MESSAGE_ROLES.contains(&m.role.as_str()) {
        errors.push("role must be one of user, assistant, system".to_string());
    }
    if m.role == "user" && m.content.trim().is_empty() {
        errors.push("user message content must not be empty".to_string());
    }
    for (index, attachment) in m.attachments.iter().enumerate() {
        if !is_id_of(&attachment.artifact_id, "art") {
            errors.push(format!(
                "attachments[{index}].artifactId must be an art_ ID"
            ));
        }
        if attachment.name.is_empty() {
            errors.push(format!("attachments[{index}].name is required"));
        }
        if attachment.mime_type.is_empty() {
            errors.push(format!("attachments[{index}].mimeType is required"));
        }
        if attachment.size < 0 {
            errors.push(format!(
                "attachments[{index}].size must be a non-negative integer"
            ));
        }
    }
    if let Some(reply) = &m.reply_to {
        if !is_id_of(reply, "pm") {
            errors.push("replyTo must be null or a pm_ ID".to_string());
        }
        if reply == &m.id {
            errors.push("replyTo must not reference the message itself".to_string());
        }
    }
    if m.seq < 1 {
        errors.push("seq must be a positive integer".to_string());
    }
    if !is_iso_timestamp(&m.ts) {
        errors.push("ts must be an ISO timestamp".to_string());
    }
    match parse_hlc(&m.hlc) {
        Ok(hlc) => {
            if hlc.node != m.source_node {
                errors.push("hlc node must equal sourceNode".to_string());
            }
        }
        Err(error) => errors.push(error),
    }
    if let Some(origin) = &m.origin {
        if !PA_MESSAGE_ORIGINS.contains(&origin.as_str()) {
            errors.push("origin must be one of local, sync, migration".to_string());
        }
    }
    if m.schema_version < 1 {
        errors.push("schemaVersion must be a positive integer".to_string());
    }
    errors
}

/// 规范化 JSON：对象键按码点序递归输出，用于分叉判定与幂等比较。
pub fn canonical_json(value: &Value) -> String {
    match value {
        Value::Null => "null".to_string(),
        Value::Bool(b) => b.to_string(),
        Value::Number(n) => n.to_string(),
        Value::String(s) => serde_json::to_string(s).unwrap_or_default(),
        Value::Array(items) => {
            let parts: Vec<String> = items.iter().map(canonical_json).collect();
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
                        canonical_json(&map[*key])
                    )
                })
                .collect();
            format!("{{{}}}", parts.join(","))
        }
    }
}

#[derive(Serialize, Clone, Debug)]
pub struct ViewEntry {
    pub message: PaMessage,
    #[serde(rename = "replyToResolved")]
    pub reply_to_resolved: Option<bool>,
    #[serde(rename = "replyToMissing")]
    pub reply_to_missing: bool,
}

#[derive(Serialize, Clone, Debug)]
pub struct SeqConflict {
    #[serde(rename = "sourceNode")]
    pub source_node: String,
    pub seq: i64,
    pub ids: Vec<String>,
    pub kept: Vec<String>,
}

#[derive(Serialize, Clone, Debug)]
pub struct IdConflict {
    pub id: String,
    pub kept: String,
}

#[derive(Serialize, Clone, Debug)]
pub struct MergeOutcome {
    pub messages: Vec<PaMessage>,
    pub view: Vec<ViewEntry>,
    pub added: usize,
    pub duplicates: usize,
    #[serde(rename = "nextCursor")]
    pub next_cursor: Option<String>,
    #[serde(rename = "seqConflicts")]
    pub seq_conflicts: Vec<SeqConflict>,
    #[serde(rename = "idConflicts")]
    pub id_conflicts: Vec<IdConflict>,
    pub orphans: Vec<String>,
    pub gaps: Vec<Value>,
    #[serde(rename = "rejectedIds")]
    pub rejected_ids: Vec<Option<String>>,
}

fn parse_valid(entries: &[Value], rejected: &mut Vec<Option<String>>) -> Vec<(PaMessage, Value)> {
    let mut valid = Vec::new();
    for entry in entries {
        let id = entry
            .get("id")
            .and_then(|v| v.as_str())
            .map(|s| s.to_string());
        match serde_json::from_value::<PaMessage>(entry.clone()) {
            Ok(message) => {
                if validate_pa_message(&message).is_empty() {
                    valid.push((message, entry.clone()));
                } else {
                    rejected.push(id);
                }
            }
            Err(_) => rejected.push(id),
        }
    }
    valid
}

fn find_seq_conflicts(messages: &[PaMessage]) -> Vec<SeqConflict> {
    use std::collections::BTreeMap;
    let mut groups: BTreeMap<(String, i64), Vec<String>> = BTreeMap::new();
    for message in messages {
        groups
            .entry((message.source_node.clone(), message.seq))
            .or_default()
            .push(message.id.clone());
    }
    let mut conflicts = Vec::new();
    for ((source_node, seq), ids) in groups {
        let mut unique: Vec<String> = ids.clone();
        unique.sort();
        unique.dedup();
        if unique.len() > 1 {
            conflicts.push(SeqConflict {
                source_node,
                seq,
                ids: unique.clone(),
                kept: unique,
            });
        }
    }
    conflicts
}

/// 报告每个来源节点的 seq 缺口（例如 1,2,4 缺 3）。缺口只用于诊断/游标，不影响合并顺序。
/// 与 Node `findSeqGaps` 同语义：按 sourceNode 升序、missing 最多 `limit` 条、`truncated` 标出截断。
pub fn find_seq_gaps(messages: &[Value], limit: usize) -> Vec<Value> {
    use std::collections::{BTreeMap, BTreeSet};
    let mut by_node: BTreeMap<String, BTreeSet<i64>> = BTreeMap::new();
    for message in messages {
        let source = message
            .get("sourceNode")
            .and_then(Value::as_str)
            .unwrap_or("");
        let seq = message.get("seq").and_then(Value::as_i64).unwrap_or(0);
        by_node.entry(source.to_string()).or_default().insert(seq);
    }
    let mut gaps = Vec::new();
    for (source_node, seqs) in by_node {
        let min = *seqs.iter().next().unwrap_or(&0);
        let max = *seqs.iter().next_back().unwrap_or(&0);
        if max - min + 1 == seqs.len() as i64 {
            continue;
        }
        let mut missing: Vec<i64> = Vec::new();
        let mut count: i64 = 0;
        for seq in min..=max {
            if seqs.contains(&seq) {
                continue;
            }
            count += 1;
            if (missing.len() as i64) < limit as i64 {
                missing.push(seq);
            }
        }
        gaps.push(json!({
            "sourceNode": source_node,
            "from": min,
            "to": max,
            "count": count,
            "missing": missing,
            "truncated": count > missing.len() as i64,
        }));
    }
    gaps
}

/// 只解析 replyTo 关系，供 UI/同步层复用（与 Node `resolveReplyRelations` 同形）。
pub fn resolve_reply_relations(messages: &[Value]) -> Vec<Value> {
    use std::collections::HashSet;
    let ids: HashSet<&str> = messages
        .iter()
        .filter_map(|m| m.get("id").and_then(Value::as_str))
        .collect();
    messages
        .iter()
        .map(|message| {
            let reply_to = message.get("replyTo").cloned().unwrap_or(Value::Null);
            let resolved = if reply_to.is_null() {
                Value::Null
            } else {
                Value::Bool(reply_to.as_str().map(|s| ids.contains(s)).unwrap_or(false))
            };
            json!({
                "id": message.get("id").cloned().unwrap_or(Value::Null),
                "replyTo": reply_to,
                "resolved": resolved,
            })
        })
        .collect()
}

/// 同步游标：返回消息集合中最大的 HLC；空集合返回 None（与 Node `cursorAt` 一致）。
pub fn cursor_at(messages: &[Value]) -> Option<String> {
    let mut parsed: Vec<PaMessage> = messages
        .iter()
        .filter_map(|m| serde_json::from_value(m.clone()).ok())
        .collect();
    if parsed.is_empty() {
        return None;
    }
    parsed.sort_by(|a, b| compare_pa_messages(a, b).unwrap_or(std::cmp::Ordering::Equal));
    parsed.last().map(|m| m.hlc.clone())
}

/// 合并本地与远端消息，算法与 pa/merge.mjs 完全一致。
pub fn merge_pa_messages(local: &[Value], incoming: &[Value]) -> MergeOutcome {
    let mut rejected = Vec::new();
    let local_valid = parse_valid(local, &mut rejected);
    let incoming_valid = parse_valid(incoming, &mut rejected);

    let local_ids: std::collections::HashSet<String> =
        local_valid.iter().map(|(m, _)| m.id.clone()).collect();

    // 按 ID 去重；同 ID 内容分叉按规范化 JSON 码点序取较小者。
    let mut by_id: Vec<(PaMessage, Value)> = Vec::new();
    let mut id_conflicts = Vec::new();
    for (message, raw) in local_valid.iter().chain(incoming_valid.iter()) {
        if let Some(slot) = by_id.iter_mut().find(|(m, _)| m.id == message.id) {
            let existing_json = canonical_json(&slot.1);
            let next_json = canonical_json(raw);
            if existing_json == next_json {
                continue;
            }
            if next_json < existing_json {
                *slot = (message.clone(), raw.clone());
            }
            id_conflicts.push(IdConflict {
                id: message.id.clone(),
                kept: message.id.clone(),
            });
        } else {
            by_id.push((message.clone(), raw.clone()));
        }
    }

    let mut messages: Vec<PaMessage> = by_id.into_iter().map(|(m, _)| m).collect();
    messages.sort_by(|a, b| compare_pa_messages(a, b).unwrap_or(std::cmp::Ordering::Equal));

    let known: std::collections::HashSet<String> = messages.iter().map(|m| m.id.clone()).collect();
    let view: Vec<ViewEntry> = messages
        .iter()
        .map(|m| ViewEntry {
            message: m.clone(),
            reply_to_resolved: m.reply_to.as_ref().map(|reply| known.contains(reply)),
            reply_to_missing: m
                .reply_to
                .as_ref()
                .map(|reply| !known.contains(reply))
                .unwrap_or(false),
        })
        .collect();

    let seq_conflicts = find_seq_conflicts(&messages);
    let orphans: Vec<String> = view
        .iter()
        .filter(|entry| entry.reply_to_missing)
        .map(|entry| entry.message.id.clone())
        .collect();

    let mut added_ids: Vec<String> = Vec::new();
    for (message, _) in &incoming_valid {
        if !local_ids.contains(&message.id) && !added_ids.contains(&message.id) {
            added_ids.push(message.id.clone());
        }
    }
    let duplicates = incoming_valid.len() - added_ids.len();

    let message_values: Vec<Value> = messages
        .iter()
        .map(|m| serde_json::to_value(m).unwrap_or(Value::Null))
        .collect();
    let gaps = find_seq_gaps(&message_values, 100);

    MergeOutcome {
        next_cursor: messages.last().map(|m| m.hlc.clone()),
        messages,
        view,
        added: added_ids.len(),
        duplicates,
        seq_conflicts,
        id_conflicts,
        orphans,
        gaps,
        rejected_ids: rejected,
    }
}

/// 把合并结果压成与 golden fixture 的 `expect` 相同的形状，供对拍。
pub fn evaluate(local: &[Value], incoming: &[Value]) -> Value {
    let outcome = merge_pa_messages(local, incoming);
    json!({
        "order": outcome.view.iter().map(|e| e.message.id.clone()).collect::<Vec<_>>(),
        "view": outcome.view.iter().map(|e| json!({
            "id": e.message.id,
            "replyTo": e.message.reply_to,
            "replyToResolved": e.reply_to_resolved,
            "replyToMissing": e.reply_to_missing,
        })).collect::<Vec<_>>(),
        "added": outcome.added,
        "duplicates": outcome.duplicates,
        "nextCursor": outcome.next_cursor,
        "seqConflicts": outcome.seq_conflicts,
        "idConflicts": outcome.id_conflicts,
        "orphans": outcome.orphans,
        "gaps": outcome.gaps,
        "rejectedIds": outcome.rejected_ids,
    })
}
