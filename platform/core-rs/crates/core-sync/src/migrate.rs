//! 旧数据 → canonical PA 的迁移计划（S2-0105 / S2-0207 / S2-CON-003/004）。
//!
//! 唯一基准是 Node `pa/canonical-migrate.mjs` 的 `planCanonicalMigration` 与
//! `contracts/pa-compat.mjs` 的 `detectLegacyShape` / `toCanonicalPaMessage`。
//!
//! 三条硬要求（SPEC-S2 §4.3）：
//! 1. 迁移后只有一份 canonical 数据，且**始终落在同一个 PA 会话**上；
//! 2. 冲突必须有可审计记录（同 ID 不同正文、同节点同 seq 不同 ID），不能静默挑一个；
//! 3. dry-run 不写库；迁移中断不留半成品；重复执行幂等；可按 migrationId 回滚。
//!
//! 本模块是**纯函数**：不读库、不写库，dry-run 与正式导入共用同一份结果，
//! 保证「预览即所得」。落库、备份、切换与回滚在调用方（`core-journal`）。
use serde_json::{json, Map, Value};

use pa_contract::{canonical_json, format_hlc, parse_hlc};

/// 迁移来源的默认节点 ID，与 Node `DEFAULT_MIGRATION_NODE` 一致。
pub const DEFAULT_MIGRATION_NODE: &str = "dev_legacy_import";
/// 迁移格式标识，与 Node `CANONICAL_MIGRATION_FORMAT` 一致。
pub const CANONICAL_MIGRATION_FORMAT: &str = "coda.pa.canonical.import";
/// 迁移格式版本。
pub const CANONICAL_MIGRATION_VERSION: i64 = 1;

/// 旧消息形状。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum LegacyShape {
    /// 核心投影：`profileId` / `sourceNodeId`。
    Core,
    /// 同步日志：`author` / `lamport`。
    Sync,
    /// 已是 canonical：`paId` + `sourceNode`。
    Canonical,
    /// 无法判定。
    Unknown,
}

impl LegacyShape {
    pub fn as_str(self) -> &'static str {
        match self {
            LegacyShape::Core => "core",
            LegacyShape::Sync => "sync",
            LegacyShape::Canonical => "canonical",
            LegacyShape::Unknown => "unknown",
        }
    }
}

/// 判定一条旧消息属于哪种形状（与 Node `detectLegacyShape` 同序判断）。
pub fn detect_legacy_shape(message: &Value) -> LegacyShape {
    let Some(object) = message.as_object() else {
        return LegacyShape::Unknown;
    };
    if object.contains_key("profileId") || object.contains_key("sourceNodeId") {
        return LegacyShape::Core;
    }
    if object.contains_key("author") || object.contains_key("lamport") {
        return LegacyShape::Sync;
    }
    if object.contains_key("paId") && object.contains_key("sourceNode") {
        return LegacyShape::Canonical;
    }
    LegacyShape::Unknown
}

/// 32 位十六进制稳定哈希，仅用于 ID 映射，不作为安全摘要。
///
/// 必须与 Node `createStableHash` 逐位一致：ID 是迁移后数据的身份，
/// 两端算出不同 ID 就等于同一批消息被拆成两份。
fn stable_hash(text: &str) -> String {
    let mut h1: u32 = 0x811c_9dc5;
    let mut h2: u32 = 0x0100_0193;
    for (index, ch) in text.chars().enumerate() {
        let code = ch as u32;
        h1 = (h1 ^ code).wrapping_mul(0x0100_0193);
        h2 = h2
            .wrapping_add(code)
            .wrapping_add(index as u32)
            .wrapping_mul(0x85eb_ca6b);
    }
    let mut out = format!("{h1:08x}{h2:08x}");
    while out.len() < 32 {
        out.push('0');
    }
    out.truncate(32);
    out
}

fn is_uuid(value: &str) -> bool {
    let bytes = value.as_bytes();
    if bytes.len() != 36 {
        return false;
    }
    for (index, byte) in bytes.iter().enumerate() {
        match index {
            8 | 13 | 18 | 23 => {
                if *byte != b'-' {
                    return false;
                }
            }
            _ => {
                if !byte.is_ascii_hexdigit() {
                    return false;
                }
            }
        }
    }
    true
}

/// 事务性 ID 映射：旧 UUID 直接复用，非 UUID 用确定性哈希（与 Node `legacyIdToMessageId` 一致）。
pub fn legacy_id_to_message_id(legacy_id: &str, source_node: &str) -> Result<String, String> {
    if legacy_id.is_empty() {
        return Err("legacy message id must be a non-empty string".to_string());
    }
    if is_uuid(legacy_id) {
        return Ok(format!("pm_{}", legacy_id.replace('-', "")));
    }
    Ok(format!(
        "pm_{}",
        stable_hash(&format!("{source_node}:{legacy_id}"))
    ))
}

/// 把一条旧格式 PA 消息映射成 canonical 形状（与 Node `toCanonicalPaMessage` 一致）。
pub fn to_canonical_pa_message(
    message: &Value,
    default_role: &str,
    default_node: &str,
) -> Result<(LegacyShape, Value), String> {
    let object = message
        .as_object()
        .ok_or_else(|| "PA message must be an object".to_string())?;
    let shape = detect_legacy_shape(message);

    let source_node = object
        .get("sourceNode")
        .or_else(|| object.get("sourceNodeId"))
        .or_else(|| object.get("author"))
        .and_then(Value::as_str)
        .unwrap_or(default_node)
        .to_string();
    let content = object
        .get("content")
        .or_else(|| object.get("text"))
        .and_then(Value::as_str)
        .unwrap_or("")
        .to_string();
    let seq = object.get("seq").and_then(Value::as_i64).unwrap_or(1);
    let role = object
        .get("role")
        .and_then(Value::as_str)
        .unwrap_or(default_role)
        .to_string();

    // HLC：canonical 已有则沿用；旧 lamport 当作 physical；只有墙钟时用毫秒；都没有则 0。
    let hlc = match object.get("hlc").and_then(Value::as_str) {
        Some(hlc) => hlc.to_string(),
        None => {
            let physical = if let Some(lamport) = object.get("lamport").and_then(Value::as_i64) {
                lamport.max(0) as u64
            } else {
                object
                    .get("ts")
                    .or_else(|| object.get("createdAt"))
                    .and_then(Value::as_str)
                    .and_then(parse_iso_millis)
                    .unwrap_or(0)
            };
            format_hlc(physical, 0, &source_node)?
        }
    };

    let mut out = Map::new();
    out.insert(
        "schemaVersion".to_string(),
        object.get("schemaVersion").cloned().unwrap_or(json!(1)),
    );
    out.insert(
        "id".to_string(),
        object.get("id").cloned().unwrap_or(Value::Null),
    );
    out.insert(
        "paId".to_string(),
        object
            .get("paId")
            .or_else(|| object.get("profileId"))
            .cloned()
            .unwrap_or(Value::Null),
    );
    out.insert("sourceNode".to_string(), json!(source_node));
    out.insert("role".to_string(), json!(role));
    out.insert("content".to_string(), json!(content));
    out.insert(
        "attachments".to_string(),
        match object.get("attachments") {
            Some(Value::Array(items)) => Value::Array(items.clone()),
            _ => json!([]),
        },
    );
    out.insert(
        "replyTo".to_string(),
        object.get("replyTo").cloned().unwrap_or(Value::Null),
    );
    out.insert("seq".to_string(), json!(seq));
    // 与 Node `toCanonicalPaMessage` 一致：ts ?? createdAt ?? new Date(parseHlcSafe(hlc)).toISOString()。
    let ts = object
        .get("ts")
        .or_else(|| object.get("createdAt"))
        .cloned()
        .unwrap_or_else(|| {
            let physical = parse_hlc(&hlc).map(|h| h.physical).unwrap_or(0);
            json!(iso_from_millis(physical))
        });
    out.insert("ts".to_string(), ts);
    out.insert("hlc".to_string(), json!(hlc));
    out.insert(
        "origin".to_string(),
        object
            .get("origin")
            .cloned()
            .unwrap_or_else(|| json!("migration")),
    );
    Ok((shape, Value::Object(out)))
}

/// ISO-8601 → 毫秒。解析不了按 0（映射不因坏数据抛错，交给校验报错）。
fn parse_iso_millis(text: &str) -> Option<u64> {
    // 只接受形如 `YYYY-MM-DDTHH:MM:SS(.sss)?Z` 的 UTC 时间，与 Date.parse 的常见输入一致。
    let bytes = text.as_bytes();
    if bytes.len() < 20 || bytes[4] != b'-' || bytes[7] != b'-' || bytes[10] != b'T' {
        return None;
    }
    let year: i64 = text.get(0..4)?.parse().ok()?;
    let month: i64 = text.get(5..7)?.parse().ok()?;
    let day: i64 = text.get(8..10)?.parse().ok()?;
    let hour: i64 = text.get(11..13)?.parse().ok()?;
    let minute: i64 = text.get(14..16)?.parse().ok()?;
    let second: i64 = text.get(17..19)?.parse().ok()?;
    if !(1..=12).contains(&month) || !(1..=31).contains(&day) {
        return None;
    }
    if hour > 23 || minute > 59 || second > 60 {
        return None;
    }
    let millis: i64 = if bytes.len() > 20 && bytes[19] == b'.' {
        let frac = text.get(20..23).unwrap_or("0");
        format!("{frac:0<3}").parse().unwrap_or(0)
    } else {
        0
    };
    let days = days_from_civil(year, month, day);
    let seconds = days * 86_400 + hour * 3_600 + minute * 60 + second;
    Some((seconds * 1000 + millis).max(0) as u64)
}

/// 毫秒 → ISO-8601 UTC（与 Node `new Date(ms).toISOString()` 同格式）。
fn iso_from_millis(unix_ms: u64) -> String {
    let secs = (unix_ms / 1000) as i64;
    let millis = unix_ms % 1000;
    let days = secs.div_euclid(86_400);
    let seconds_of_day = secs.rem_euclid(86_400);
    let (year, month, day) = civil_from_days(days);
    let hour = seconds_of_day / 3600;
    let minute = (seconds_of_day % 3600) / 60;
    let second = seconds_of_day % 60;
    format!("{year:04}-{month:02}-{day:02}T{hour:02}:{minute:02}:{second:02}.{millis:03}Z")
}

/// Howard Hinnant 的 civil_from_days：把「1970-01-01 起的天数」还原成公历年月日。
fn civil_from_days(days: i64) -> (i64, u32, u32) {
    let z = days + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = (doy - (153 * mp + 2) / 5 + 1) as u32;
    let m = if mp < 10 { mp + 3 } else { mp - 9 } as u32;
    (if m <= 2 { y + 1 } else { y }, m, d)
}

/// 公历日期 → 自 1970-01-01 起的天数（Howard Hinnant 算法）。
fn days_from_civil(year: i64, month: i64, day: i64) -> i64 {
    let year = if month <= 2 { year - 1 } else { year };
    let era = if year >= 0 { year } else { year - 399 } / 400;
    let yoe = year - era * 400;
    let month = if month > 2 { month - 3 } else { month + 9 };
    let doy = (153 * month + 2) / 5 + day - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146_097 + doe - 719_468
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn detects_shapes_like_node() {
        assert_eq!(
            detect_legacy_shape(&json!({"profileId": "pa_1"})),
            LegacyShape::Core
        );
        assert_eq!(
            detect_legacy_shape(&json!({"author": "dev_a"})),
            LegacyShape::Sync
        );
        assert_eq!(
            detect_legacy_shape(&json!({"paId": "pa_1", "sourceNode": "dev_a"})),
            LegacyShape::Canonical
        );
        assert_eq!(detect_legacy_shape(&json!({})), LegacyShape::Unknown);
    }

    #[test]
    fn uuid_ids_keep_their_value() {
        let uuid = "123e4567-e89b-12d3-a456-426614174000";
        assert_eq!(
            legacy_id_to_message_id(uuid, "dev_a").unwrap(),
            "pm_123e4567e89b12d3a456426614174000"
        );
    }

    // 这几个期望值由 Node `legacyIdToMessageId` 实际算出并抄回。
    // ID 是迁移后数据的身份：两端算出不同 ID，同一批消息就会被拆成两份，
    // 所以这里钉死具体值，而不是只断言「两次调用相等」。
    #[test]
    fn stable_hash_matches_node_exactly() {
        assert_eq!(
            legacy_id_to_message_id("local-1", "dev_a").unwrap(),
            "pm_16172a1394e5eeeb0000000000000000"
        );
        assert_eq!(
            legacy_id_to_message_id("abc", "dev_legacy_import").unwrap(),
            "pm_d459402417e27d6a0000000000000000"
        );
        assert_eq!(
            legacy_id_to_message_id("中文-id", "dev_x").unwrap(),
            "pm_d6db8dfb4e1aa53a0000000000000000"
        );
    }

    #[test]
    fn non_uuid_ids_hash_deterministically() {
        let first = legacy_id_to_message_id("local-1", "dev_a").unwrap();
        let second = legacy_id_to_message_id("local-1", "dev_a").unwrap();
        assert_eq!(first, second, "同一输入必须得到同一 ID");
        assert_ne!(
            first,
            legacy_id_to_message_id("local-1", "dev_b").unwrap(),
            "不同来源节点必须得到不同 ID"
        );
    }

    #[test]
    fn iso_millis_parses_utc() {
        assert_eq!(parse_iso_millis("1970-01-01T00:00:00.000Z"), Some(0));
        assert_eq!(
            parse_iso_millis("2023-11-14T22:13:20.000Z"),
            Some(1_700_000_000_000)
        );
        assert_eq!(parse_iso_millis("not-a-date"), None);
    }
}

/* ------------------------------------------------------- 迁移计划（S2-0207） */

/// 迁移计划报告，字段与 Node `planCanonicalMigration` 的返回结构对应。
#[derive(Debug, Clone)]
pub struct MigrationPlan {
    pub ok: bool,
    pub errors: Vec<String>,
    pub warnings: Vec<String>,
    pub rejected: Vec<RejectedRecord>,
    pub shapes: std::collections::BTreeMap<String, i64>,
    pub messages: Vec<Value>,
    pub counts: MigrationCounts,
    pub id_conflicts: Vec<IdConflict>,
    pub seq_conflicts: Vec<SeqConflict>,
    pub orphans: Vec<Value>,
    pub cursor: Option<String>,
    pub pa_id: Option<String>,
}

#[derive(Debug, Clone, Default)]
pub struct MigrationCounts {
    pub input: i64,
    pub accepted: i64,
    pub rejected: i64,
    pub duplicates: i64,
}

#[derive(Debug, Clone)]
pub struct RejectedRecord {
    pub index: i64,
    pub id: Option<String>,
    pub reason: String,
}

#[derive(Debug, Clone)]
pub struct IdConflict {
    pub id: String,
    pub kept: String,
    pub dropped: Option<i64>,
}

#[derive(Debug, Clone)]
pub struct SeqConflict {
    pub source_node: String,
    pub seq: i64,
    pub ids: Vec<String>,
}

/// 迁移计划的选项。字段都是借用，可安全 Copy，方便同一组选项重复使用。
#[derive(Clone, Copy)]
pub struct MigrationOptions<'a> {
    pub pa_id: Option<&'a str>,
    pub source_node: &'a str,
    pub default_role: &'a str,
}

impl Default for MigrationOptions<'_> {
    fn default() -> Self {
        MigrationOptions {
            pa_id: None,
            source_node: DEFAULT_MIGRATION_NODE,
            default_role: "user",
        }
    }
}

/// 把一批旧消息规范化成 canonical 集合，并给出冲突与游标报告。
///
/// 纯函数：不读库、不写库，dry-run 与正式导入共用同一份结果，保证「预览即所得」。
///
/// 与 Node 的一处**有意差异**：Node 在「没有显式 paId、且旧数据不含唯一会话」时
/// 会落到 `PA_DEFAULT_PROFILE.id`，而该字段实际是 `undefined`，于是 `paId` 变成 `null`，
/// 迁移出的消息落在没有会话的状态上。这里改为报错——canonical 只允许一个 PA 会话，
/// 落不到会话上就是迁移失败，不该静默产出无主数据。
pub fn plan_canonical_migration(records: &[Value], options: MigrationOptions<'_>) -> MigrationPlan {
    let mut errors: Vec<String> = Vec::new();
    let mut warnings: Vec<String> = Vec::new();
    let mut rejected: Vec<RejectedRecord> = Vec::new();
    let mut shapes: std::collections::BTreeMap<String, i64> = std::collections::BTreeMap::new();

    // 第一轮：映射形状 + 补齐 ID/HLC，记录无法映射的记录。
    struct Mapped {
        index: i64,
        legacy: Value,
        message: Map<String, Value>,
        shape: LegacyShape,
    }
    let mut mapped: Vec<Mapped> = Vec::new();
    for (index, record) in records.iter().enumerate() {
        let index = index as i64;
        if !record.is_object() {
            errors.push(format!("records[{index}] must be an object"));
            rejected.push(RejectedRecord {
                index,
                id: None,
                reason: "not an object".to_string(),
            });
            continue;
        }
        let shape = detect_legacy_shape(record);
        *shapes.entry(shape.as_str().to_string()).or_insert(0) += 1;

        let (_, canonical) =
            match to_canonical_pa_message(record, options.default_role, options.source_node) {
                Ok(pair) => pair,
                Err(error) => {
                    rejected.push(RejectedRecord {
                        index,
                        id: record.get("id").and_then(Value::as_str).map(str::to_string),
                        reason: error,
                    });
                    continue;
                }
            };
        let mut message = canonical.as_object().cloned().unwrap_or_default();

        // 非 canonical 的旧 ID 按确定性规则映射（与 Node 同一函数）。
        let existing_id = message.get("id").and_then(Value::as_str).unwrap_or("");
        let canonical_id = is_canonical_message_id(existing_id);
        if !canonical_id {
            let legacy_id = record.get("id").and_then(Value::as_str).unwrap_or("");
            if legacy_id.is_empty() {
                rejected.push(RejectedRecord {
                    index,
                    id: None,
                    reason: "missing legacy id".to_string(),
                });
                continue;
            }
            let node = message
                .get("sourceNode")
                .and_then(Value::as_str)
                .unwrap_or(options.source_node)
                .to_string();
            match legacy_id_to_message_id(legacy_id, &node) {
                Ok(id) => {
                    message.insert("id".to_string(), json!(id));
                }
                Err(error) => {
                    rejected.push(RejectedRecord {
                        index,
                        id: Some(legacy_id.to_string()),
                        reason: error,
                    });
                    continue;
                }
            }
        }

        mapped.push(Mapped {
            index,
            legacy: record.clone(),
            message,
            shape,
        });
    }

    // 第二轮：同一 PA 会话 + 逐节点单调 HLC。
    let mut explicit_sessions: std::collections::BTreeSet<String> =
        std::collections::BTreeSet::new();
    for item in &mapped {
        if let Some(id) = item.message.get("paId").and_then(Value::as_str) {
            if !id.is_empty() {
                explicit_sessions.insert(id.to_string());
            }
        }
    }
    let fallback_session = match options.pa_id {
        Some(id) => Some(id.to_string()),
        None if explicit_sessions.len() == 1 => explicit_sessions.iter().next().cloned(),
        None => None,
    };
    let missing_session =
        mapped.iter().any(
            |item| match item.message.get("paId").and_then(Value::as_str) {
                Some(id) => id.is_empty(),
                None => true,
            },
        );
    if fallback_session.is_none() && missing_session {
        errors.push(
            "records have no explicit PA session; pass paId or include exactly one session"
                .to_string(),
        );
    }
    let mut session_ids: std::collections::BTreeSet<String> = std::collections::BTreeSet::new();
    for item in &mut mapped {
        let resolved = item
            .message
            .get("paId")
            .and_then(Value::as_str)
            .filter(|id| !id.is_empty())
            .map(str::to_string)
            .or_else(|| fallback_session.clone());
        if let Some(resolved) = resolved {
            item.message
                .insert("paId".to_string(), json!(resolved.clone()));
            session_ids.insert(resolved);
        }
    }
    if session_ids.len() > 1 {
        errors.push(format!(
            "records span {} PA sessions ({}); canonical 只允许一个 PA 会话",
            session_ids.len(),
            session_ids.iter().cloned().collect::<Vec<_>>().join(", ")
        ));
    }

    // 逐节点 HLC：物理时间不可回退，同毫秒用 counter 递增。
    let mut last_by_node: std::collections::BTreeMap<String, (u64, u32)> =
        std::collections::BTreeMap::new();
    let mut messages: Vec<Value> = Vec::new();
    for item in &mut mapped {
        let node = item
            .message
            .get("sourceNode")
            .and_then(Value::as_str)
            .unwrap_or(options.source_node)
            .to_string();
        let physical = physical_of(&item.legacy, &item.message);
        let (mut resolved_physical, mut counter) = (physical, 0u32);
        if let Some((prev_physical, prev_counter)) = last_by_node.get(&node).copied() {
            match physical.cmp(&prev_physical) {
                std::cmp::Ordering::Greater => counter = 0,
                std::cmp::Ordering::Equal => counter = prev_counter + 1,
                std::cmp::Ordering::Less => {
                    // 旧数据里时间可能回退：物理时间不可回退，否则全序与游标会倒退。
                    resolved_physical = prev_physical;
                    counter = prev_counter + 1;
                    warnings.push(format!(
                        "records[{}] 物理时间回退（{physical} < {prev_physical}），已归一到不倒退的 HLC",
                        item.index
                    ));
                }
            }
        }
        if counter > 999_999 {
            resolved_physical = resolved_physical.saturating_add(1);
            counter = 0;
        }
        last_by_node.insert(node.clone(), (resolved_physical, counter));
        let hlc = match format_hlc(resolved_physical, counter, &node) {
            Ok(hlc) => hlc,
            Err(error) => {
                errors.push(format!("records[{}] HLC 生成失败：{error}", item.index));
                continue;
            }
        };
        item.message.insert("hlc".to_string(), json!(hlc));
        if item.message.get("seq").and_then(Value::as_i64).is_none() {
            item.message.insert("seq".to_string(), json!(1));
        }
        let mut out = item.message.clone();
        out.insert("legacyIndex".to_string(), json!(item.index));
        out.insert("legacyShape".to_string(), json!(item.shape.as_str()));
        messages.push(Value::Object(out));
    }

    // 第三轮：冲突与重复。
    let mut by_id: std::collections::BTreeMap<String, (Value, i64)> =
        std::collections::BTreeMap::new();
    let mut id_conflicts: Vec<IdConflict> = Vec::new();
    for message in &messages {
        let id = message
            .get("id")
            .and_then(Value::as_str)
            .unwrap_or("")
            .to_string();
        let index = message
            .get("legacyIndex")
            .and_then(Value::as_i64)
            .unwrap_or(0);
        match by_id.get(&id) {
            None => {
                by_id.insert(id, (message.clone(), index));
            }
            Some((previous, previous_index)) => {
                let same =
                    canonical_json(&strip_meta(previous)) == canonical_json(&strip_meta(message));
                if same {
                    warnings.push(format!("duplicate id {id}（内容相同，按一条处理）"));
                    continue;
                }
                let keep_incoming =
                    canonical_json(&strip_meta(message)) < canonical_json(&strip_meta(previous));
                let (winner, winner_index, loser_index) = if keep_incoming {
                    (message.clone(), index, *previous_index)
                } else {
                    (previous.clone(), *previous_index, index)
                };
                id_conflicts.push(IdConflict {
                    id: id.clone(),
                    kept: id.clone(),
                    dropped: Some(loser_index),
                });
                by_id.insert(id, (winner, winner_index));
            }
        }
    }
    let unique: Vec<Value> = by_id.values().map(|(message, _)| message.clone()).collect();
    let duplicate_count = messages.len() as i64 - unique.len() as i64;

    // 同节点同 seq 不同 ID：必须报告，不能静默挑一个。
    let mut by_node_seq: std::collections::BTreeMap<(String, i64), Vec<String>> =
        std::collections::BTreeMap::new();
    for message in &unique {
        let node = message
            .get("sourceNode")
            .and_then(Value::as_str)
            .unwrap_or("")
            .to_string();
        let seq = message.get("seq").and_then(Value::as_i64).unwrap_or(1);
        let id = message
            .get("id")
            .and_then(Value::as_str)
            .unwrap_or("")
            .to_string();
        by_node_seq.entry((node, seq)).or_default().push(id);
    }
    let mut seq_conflicts: Vec<SeqConflict> = by_node_seq
        .into_iter()
        .filter(|(_, ids)| ids.len() > 1)
        .map(|((node, seq), mut ids)| {
            ids.sort();
            SeqConflict {
                source_node: node,
                seq,
                ids,
            }
        })
        .collect();
    seq_conflicts.sort_by(|a, b| a.source_node.cmp(&b.source_node).then(a.seq.cmp(&b.seq)));

    let mut ordered = unique.clone();
    ordered.sort_by_key(|message| {
        format!(
            "{}|{}|{}",
            message.get("hlc").and_then(Value::as_str).unwrap_or(""),
            message
                .get("sourceNode")
                .and_then(Value::as_str)
                .unwrap_or(""),
            message.get("id").and_then(Value::as_str).unwrap_or("")
        )
    });
    let cursor = ordered
        .last()
        .and_then(|message| message.get("hlc"))
        .and_then(Value::as_str)
        .map(str::to_string);

    let orphans: Vec<Value> = ordered
        .iter()
        .filter_map(|message| {
            let reply_to = message.get("replyTo").and_then(Value::as_str)?;
            if by_id.contains_key(reply_to) {
                return None;
            }
            Some(json!({
                "id": message.get("id").and_then(Value::as_str).unwrap_or(""),
                "replyTo": reply_to,
            }))
        })
        .collect();

    let pa_id = if session_ids.len() == 1 {
        session_ids.iter().next().cloned()
    } else {
        None
    };

    MigrationPlan {
        ok: errors.is_empty(),
        errors,
        warnings,
        rejected: rejected.clone(),
        shapes,
        messages: ordered.iter().map(strip_meta).collect(),
        counts: MigrationCounts {
            input: records.len() as i64,
            accepted: ordered.len() as i64,
            rejected: rejected.len() as i64,
            duplicates: duplicate_count,
        },
        id_conflicts,
        seq_conflicts,
        orphans,
        cursor,
        pa_id,
    }
}

/// canonical 消息 ID 形状（`pm_` + 至少 4 位字母数字）。
fn is_canonical_message_id(id: &str) -> bool {
    let Some(rest) = id.strip_prefix("pm_") else {
        return false;
    };
    rest.len() >= 4 && rest.chars().all(|ch| ch.is_ascii_alphanumeric())
}

/// 取消息的物理时间：优先 hlc，其次 lamport，最后墙钟。
fn physical_of(legacy: &Value, message: &Map<String, Value>) -> u64 {
    if let Some(hlc) = message.get("hlc").and_then(Value::as_str) {
        if let Ok(parsed) = parse_hlc_value(hlc) {
            return parsed;
        }
    }
    if let Some(lamport) = legacy.get("lamport").and_then(Value::as_i64) {
        return lamport.max(0) as u64;
    }
    legacy
        .get("ts")
        .or_else(|| legacy.get("createdAt"))
        .and_then(Value::as_str)
        .and_then(parse_iso_millis)
        .unwrap_or(0)
}

fn parse_hlc_value(hlc: &str) -> Result<u64, ()> {
    let physical = hlc.split(':').next().ok_or(())?;
    physical.parse::<u64>().map_err(|_| ())
}

/// 去掉迁移内部用的两个字段，得到对外的 canonical 消息。
fn strip_meta(message: &Value) -> Value {
    let mut out = message.clone();
    if let Some(object) = out.as_object_mut() {
        object.remove("legacyIndex");
        object.remove("legacyShape");
    }
    out
}
