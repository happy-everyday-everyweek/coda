//! PA 自主提示、一次性确认与行动审计（PA-105，验收 PA-005 / PA-006 / PA-007 / SEC-005）。
//!
//! 唯一基准是 Node `pa/audit.mjs`。产品约束（SPEC 10.3 / 14.2）：
//! - 首启必须明确告知：PA 可自主选择 Agent、创建会话、派发任务、处理审批、跨端操作；
//! - 首版只有「高度自主」一个档位，没有额外自主程度切换，也没有专门的 PA 暂停开关；
//! - 每次 PA 自动审批/派发都必须独立记录：时间、来源节点、目标、参数摘要、决定、结果、决定者；
//!   决定者字段 `actor` 明确区分 `pa` / `user` / `system`，不能把 PA 的决定记到用户头上；
//! - 审计参数摘要里不允许出现 Token、API Key、配对码等秘密（SPEC 14.3 / SEC-001）。
use serde_json::{json, Map, Value};

use crate::pa_store::PaStore;
use crate::time::now_iso;
use crate::JournalError;

pub const AUTONOMY_NOTICE_VERSION: &str = "pa-autonomy-1";

pub const AUTONOMY_NOTICE: &str = "PA 高度自主模式（首版唯一档位，试验性）\n\n\
启用后，PA 可以：\n\
1. 自主选择 Agent、创建会话并派发任务（可自主派发）；\n\
2. 自动处理命令、文件修改等审批（可自主处理审批，也可以拒绝）；\n\
3. 在已配对设备之间发起远程操作（可跨端操作）。\n\n\
每次自主审批与派发都会写入独立审计，记录来源、目标、时间、参数摘要、决定和结果；失败可追踪。\n\
高度自主不能绕过设备配对、目标节点授权或上游 Agent 的真实权限机制。\n\
首版不提供额外的自主程度切换，也没有专门的 PA 暂停开关；你仍可以停止具体 Agent 回合、停止核心或撤销设备授权。";

pub const AUTONOMY_MODES: [&str; 1] = ["high"];
pub const PA_PAUSE_SWITCH: bool = false;

pub const AUDIT_ACTORS: [&str; 3] = ["pa", "user", "system"];
pub const AUDIT_DECISIONS: [&str; 9] = [
    "dispatch",
    "approve",
    "deny",
    "answer",
    "query",
    "acknowledge",
    "migrate",
    "rollback",
    "notify",
];

const MAX_LENGTH: usize = 240;
const MAX_DEPTH: usize = 4;
const MAX_ARRAY: usize = 10;
const MAX_STRING: usize = 120;

fn is_secret_key(key: &str) -> bool {
    let lower = key.to_ascii_lowercase();
    let compact: String = lower
        .chars()
        .filter(|ch| *ch != '_' && *ch != '-' && *ch != ' ')
        .collect();
    compact.contains("apikey")
        || compact.contains("secret")
        || compact.contains("token")
        || compact.contains("passwd")
        || compact.contains("password")
        || compact.contains("credential")
        || compact.contains("authorization")
        || compact.contains("cookie")
}

fn truncate_chars(text: &str, limit: usize) -> String {
    let mut out: String = text.chars().take(limit).collect();
    if text.chars().count() > limit {
        out.push('…');
    }
    out
}

fn sanitize(value: &Value, depth: usize) -> Value {
    match value {
        Value::Null => Value::Null,
        Value::String(text) => Value::String(truncate_chars(text, MAX_STRING)),
        Value::Bool(_) | Value::Number(_) => value.clone(),
        Value::Array(items) => {
            if depth >= MAX_DEPTH {
                return Value::String("[truncated]".to_string());
            }
            let mut out: Vec<Value> = items
                .iter()
                .take(MAX_ARRAY)
                .map(|item| sanitize(item, depth + 1))
                .collect();
            if items.len() > MAX_ARRAY {
                out.push(Value::String(format!("…(+{})", items.len() - MAX_ARRAY)));
            }
            Value::Array(out)
        }
        Value::Object(map) => {
            if depth >= MAX_DEPTH {
                return Value::String("[truncated]".to_string());
            }
            let mut out = Map::new();
            for (key, item) in map {
                if is_secret_key(key) {
                    out.insert(key.clone(), Value::String("[redacted]".to_string()));
                } else {
                    out.insert(key.clone(), sanitize(item, depth + 1));
                }
            }
            Value::Object(out)
        }
    }
}

/// 审计参数摘要：递归截断，敏感键一律替换为 `[redacted]`。
///
/// 与 Node `summarizeForAudit` 同语义：默认 `maxLength=240 / maxDepth=4 /
/// maxArray=10 / maxString=120`，超长截断并补 `…`。
pub fn summarize_for_audit(value: &Value) -> String {
    let sanitized = sanitize(value, 0);
    let text = serde_json::to_string(&sanitized).unwrap_or_else(|_| value.to_string());
    truncate_chars(&text, MAX_LENGTH)
}

/// 与 Node `describeAutonomyControls` 同形。
pub fn describe_autonomy_controls() -> Value {
    json!({
        "highAutonomyOnly": true,
        "modes": [{ "id": "high", "label": "高度自主（首版唯一档位）" }],
        "extraModeSwitch": false,
        "pauseSwitch": false,
        "genericSafetyControls": [
            { "id": "turn.stop", "available": true, "note": "停止具体 Agent 回合" },
            { "id": "core.stop", "available": true, "note": "停止核心" },
            { "id": "device.revoke", "available": true, "note": "撤销设备授权" },
        ],
    })
}

fn is_id_of(value: Option<&str>, prefix: &str) -> bool {
    match value {
        Some(id) => id.starts_with(&format!("{prefix}_")) && id.len() > prefix.len() + 1,
        None => false,
    }
}

fn normalize_result(result: Option<&Value>) -> Value {
    let result = match result {
        Some(value) if !value.is_null() => value,
        _ => return Value::Null,
    };
    match result {
        Value::String(state) => {
            json!({ "state": state, "ok": Value::Null, "duplicate": Value::Null })
        }
        Value::Object(map) => {
            let state = map
                .get("state")
                .and_then(Value::as_str)
                .map(|value| value.to_string())
                .unwrap_or_else(|| {
                    if map.get("ok").and_then(Value::as_bool) == Some(true) {
                        "succeeded".to_string()
                    } else {
                        "unknown".to_string()
                    }
                });
            json!({
                "state": state,
                "ok": map.get("ok").and_then(Value::as_bool),
                "duplicate": map.get("duplicate").and_then(Value::as_bool),
            })
        }
        other => json!({ "state": other.to_string(), "ok": Value::Null, "duplicate": Value::Null }),
    }
}

/// 审计过滤条件（对应 Node `listAudit` 的选项对象）。
#[derive(Debug, Default, Clone)]
pub struct AuditFilter {
    pub limit: Option<i64>,
    pub offset: Option<i64>,
    pub actor: Option<String>,
    pub action: Option<String>,
    pub command_id: Option<String>,
    pub since: Option<String>,
}

/// PA 审计日志与自主提示确认。持有 `&mut PaStore`，接口与 Node `createAuditLog` 对应。
pub struct AuditLog<'a> {
    store: &'a mut PaStore,
}

impl<'a> AuditLog<'a> {
    pub fn new(store: &'a mut PaStore) -> Self {
        AuditLog { store }
    }

    /// 追加审计记录。校验规则与 Node `append` 一致：
    /// `action` / `decision` 必填，`actor` 只能是 pa/user/system，`sourceNode` 必须是 `dev_` ID。
    pub fn append(&mut self, entry: &Value) -> Result<Value, JournalError> {
        let object = entry
            .as_object()
            .ok_or_else(|| JournalError::Validation("audit entry must be an object".to_string()))?;
        let action = object
            .get("action")
            .and_then(Value::as_str)
            .filter(|value| !value.is_empty())
            .ok_or_else(|| JournalError::Validation("audit entry requires action".to_string()))?;
        let decision = object
            .get("decision")
            .and_then(Value::as_str)
            .filter(|value| !value.is_empty())
            .ok_or_else(|| JournalError::Validation("audit entry requires decision".to_string()))?;
        let actor = object.get("actor").and_then(Value::as_str).unwrap_or("pa");
        if !AUDIT_ACTORS.contains(&actor) {
            return Err(JournalError::Validation(format!(
                "audit actor must be one of {}",
                AUDIT_ACTORS.join(", ")
            )));
        }
        if !AUDIT_DECISIONS.contains(&decision) {
            return Err(JournalError::Validation(format!(
                "audit decision must be one of {}",
                AUDIT_DECISIONS.join(", ")
            )));
        }
        let source_node = object.get("sourceNode").and_then(Value::as_str);
        if !is_id_of(source_node, "dev") {
            return Err(JournalError::Validation(
                "audit entry requires sourceNode (dev_ ID)".to_string(),
            ));
        }
        let at = object
            .get("at")
            .and_then(Value::as_str)
            .map(|value| value.to_string())
            .unwrap_or_else(now_iso);
        let params_summary = match object.get("paramsSummary").and_then(Value::as_str) {
            Some(value) => value.to_string(),
            None => summarize_for_audit(object.get("params").unwrap_or(&Value::Object(Map::new()))),
        };
        let record = json!({
            "at": at,
            "actor": actor,
            "action": action,
            "decision": decision,
            "sourceNode": source_node,
            "targetNode": object.get("targetNode").cloned().unwrap_or(Value::Null),
            "targetSessionId": object.get("targetSessionId").cloned().unwrap_or(Value::Null),
            "commandId": object.get("commandId").cloned().unwrap_or(Value::Null),
            "paramsSummary": params_summary,
            "result": normalize_result(object.get("result")),
            "error": object.get("error").and_then(Value::as_str),
            "autonomyMode": "high",
        });
        self.store.append_audit(&record)
    }

    pub fn list(&self, filter: &AuditFilter) -> Result<Vec<Value>, JournalError> {
        self.store.list_audit(
            filter.limit,
            filter.offset,
            filter.actor.as_deref(),
            filter.action.as_deref(),
            filter.command_id.as_deref(),
            filter.since.as_deref(),
        )
    }

    /// 自主提示的当前状态（含是否已确认）。
    pub fn autonomy_state(&self, profile_id: &str) -> Result<Value, JournalError> {
        if !is_id_of(Some(profile_id), "pa") {
            return Err(JournalError::Validation(
                "autonomyState requires a pa_ profile ID".to_string(),
            ));
        }
        let ack = self.store.get_ack(profile_id, AUTONOMY_NOTICE_VERSION)?;
        Ok(json!({
            "profileId": profile_id,
            "required": true,
            "acknowledged": ack.is_some(),
            "acknowledgedAt": ack.as_ref().and_then(|value| value.get("acknowledgedAt")).cloned().unwrap_or(Value::Null),
            "acknowledgedBy": ack.as_ref().and_then(|value| value.get("acknowledgedBy")).cloned().unwrap_or(Value::Null),
            "noticeVersion": AUTONOMY_NOTICE_VERSION,
            "notice": AUTONOMY_NOTICE,
            "modes": AUTONOMY_MODES,
            "extraModeSwitch": false,
            "pauseSwitch": PA_PAUSE_SWITCH,
            "controls": describe_autonomy_controls(),
        }))
    }

    /// 一次性确认：第一次写入确认记录；重复调用返回同一时间戳，不产生第二条记录。
    /// 只有用户能确认；PA 不能替用户确认自己的自主权限。
    pub fn acknowledge(
        &mut self,
        profile_id: &str,
        source_node: &str,
        by: &str,
        at: Option<&str>,
    ) -> Result<Value, JournalError> {
        if !is_id_of(Some(profile_id), "pa") {
            return Err(JournalError::Validation(
                "acknowledge requires a pa_ profile ID".to_string(),
            ));
        }
        if by != "user" {
            return Err(JournalError::Validation(
                "only the user can acknowledge the autonomy notice".to_string(),
            ));
        }
        if !is_id_of(Some(source_node), "dev") {
            return Err(JournalError::Validation(
                "acknowledge requires sourceNode (dev_ ID)".to_string(),
            ));
        }
        let at = at.map(|value| value.to_string()).unwrap_or_else(now_iso);
        if let Some(existing) = self.store.get_ack(profile_id, AUTONOMY_NOTICE_VERSION)? {
            return Ok(json!({
                "acknowledged": true,
                "firstTime": false,
                "acknowledgedAt": existing.get("acknowledgedAt").cloned().unwrap_or(Value::Null),
                "acknowledgedBy": existing.get("acknowledgedBy").cloned().unwrap_or(Value::Null),
                "noticeVersion": AUTONOMY_NOTICE_VERSION,
            }));
        }
        let inserted = self
            .store
            .insert_ack(profile_id, AUTONOMY_NOTICE_VERSION, &at, by)?;
        self.append(&json!({
            "actor": "user",
            "action": "pa.autonomy.acknowledge",
            "decision": "acknowledge",
            "sourceNode": source_node,
            "params": { "noticeVersion": AUTONOMY_NOTICE_VERSION },
            "result": { "state": if inserted { "succeeded" } else { "duplicate" }, "ok": true, "duplicate": !inserted },
            "at": at,
        }))?;
        let record = self.store.get_ack(profile_id, AUTONOMY_NOTICE_VERSION)?;
        Ok(json!({
            "acknowledged": true,
            "firstTime": inserted,
            "acknowledgedAt": record.as_ref().and_then(|value| value.get("acknowledgedAt")).and_then(Value::as_str).map(|value| value.to_string()).unwrap_or_else(|| at.clone()),
            "acknowledgedBy": record.as_ref().and_then(|value| value.get("acknowledgedBy")).and_then(Value::as_str).map(|value| value.to_string()).unwrap_or_else(|| by.to_string()),
            "noticeVersion": AUTONOMY_NOTICE_VERSION,
        }))
    }
}
