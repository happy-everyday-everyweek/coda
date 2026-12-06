//! 命令收据（S2-0204 的收据侧）。
//!
//! 对齐 Node `platform/core/receipts.mjs`。契约不变量（CONTRACT.md §3 / SPEC 11.5）：
//! 1. 命令先落库为 `accepted`，再执行外部 I/O；结果写回后才进终态；
//! 2. 同一 `commandId` 重复投递只返回原收据，不产生新副作用；
//! 3. `accepted → dispatched → succeeded|failed|expired|superseded|unknown`；
//! 4. 「结果未知」是合法终态——超时/崩溃后不得伪造成成功或失败。
//!
//! 状态转移一律走 `core-domain` 的状态机，这一层不另写规则。
use rusqlite::{params, OptionalExtension};
use serde_json::{json, Value};

use core_domain::{assert_receipt_transition, COMMAND_KINDS, COMMAND_STATES};

use crate::{Journal, JournalError};

/// 终态集合，与 Node `TERMINAL` 一致。
pub const TERMINAL_STATES: [&str; 5] = ["succeeded", "failed", "expired", "superseded", "unknown"];

/// 对外收据形状，字段名与 Node `rowToReceipt` 逐个对应（客户端只读这个）。
#[derive(Clone, Debug, PartialEq)]
pub struct Receipt {
    pub command_id: String,
    pub kind: String,
    pub source: String,
    pub target: Value,
    pub payload: Value,
    pub state: String,
    pub supersedes: Option<String>,
    pub superseded_by: Option<String>,
    pub created_at: String,
    pub expires_at: String,
    pub dispatched_at: Option<String>,
    pub settled_at: Option<String>,
    pub attempts: i64,
    pub result: Value,
    pub error: Value,
}

impl Receipt {
    pub fn is_terminal(&self) -> bool {
        TERMINAL_STATES.contains(&self.state.as_str())
    }

    /// 与 Node 的 `receipt` 子对象同形：state + at + result + error。
    pub fn envelope(&self) -> Value {
        let at = self
            .settled_at
            .clone()
            .or_else(|| self.dispatched_at.clone())
            .unwrap_or_else(|| self.created_at.clone());
        json!({
            "state": self.state,
            "at": at,
            "result": self.result,
            "error": self.error,
        })
    }

    pub fn to_json(&self) -> Value {
        json!({
            "commandId": self.command_id,
            "kind": self.kind,
            "source": self.source,
            "target": self.target,
            "payload": self.payload,
            "state": self.state,
            "supersedes": self.supersedes,
            "supersededBy": self.superseded_by,
            "createdAt": self.created_at,
            "expiresAt": self.expires_at,
            "dispatchedAt": self.dispatched_at,
            "settledAt": self.settled_at,
            "attempts": self.attempts,
            "result": self.result,
            "error": self.error,
            "terminal": self.is_terminal(),
            "receipt": self.envelope(),
        })
    }
}

/// 受理新命令的参数。
#[derive(Clone, Debug)]
pub struct AcceptCommand {
    pub id: Option<String>,
    pub kind: String,
    pub source: String,
    pub target: Value,
    pub payload: Value,
    pub created_at: String,
    pub expires_at: String,
    pub supersedes: Option<String>,
}

#[derive(Clone, Debug, PartialEq)]
pub struct AcceptOutcome {
    pub receipt: Receipt,
    /// 同一 commandId 已存在：返回原收据，不产生新副作用。
    pub deduped: bool,
    pub created: bool,
}

impl Journal {
    pub fn receipt_row(&self, command_id: &str) -> Result<Option<Receipt>, JournalError> {
        let row = self
            .conn
            .query_row(
                "SELECT command_id, kind, source, target, payload, state, supersedes, superseded_by,
                        created_at, expires_at, dispatched_at, settled_at, attempts, result, error
                 FROM commands WHERE command_id = ?",
                params![command_id],
                |row| {
                    // target/payload/result/error 是 JSON 文本列，先按 String 取再解析。
                    Ok(Receipt {
                        command_id: row.get(0)?,
                        kind: row.get(1)?,
                        source: row.get(2)?,
                        target: json_text(row.get(3)?, json!({})),
                        payload: json_text(row.get(4)?, json!({})),
                        state: row.get(5)?,
                        supersedes: row.get(6)?,
                        superseded_by: row.get(7)?,
                        created_at: row.get(8)?,
                        expires_at: row.get(9)?,
                        dispatched_at: row.get(10)?,
                        settled_at: row.get(11)?,
                        attempts: row.get(12)?,
                        result: json_text(row.get(13)?, Value::Null),
                        error: json_text(row.get(14)?, Value::Null),
                    })
                },
            )
            .optional()?;
        Ok(row)
    }

    /// 受理命令：幂等落库为 `accepted`（已过期则直接 `expired`）。
    pub fn accept_command(&mut self, input: AcceptCommand) -> Result<AcceptOutcome, JournalError> {
        if !COMMAND_KINDS.contains(&input.kind.as_str()) {
            return Err(JournalError::Validation(format!(
                "unknown command kind: {}",
                input.kind
            )));
        }
        let id = input
            .id
            .clone()
            .unwrap_or_else(|| format!("cmd_{}", crate::next_id()));
        if let Some(existing) = self.receipt_row(&id)? {
            return Ok(AcceptOutcome {
                receipt: existing,
                deduped: true,
                created: false,
            });
        }

        // 已过期就在受理时直接落终态，避免「先 accepted 再立刻 expired」的两步假象。
        let expired = input.expires_at.as_str() <= input.created_at.as_str();
        let state = if expired { "expired" } else { "accepted" };
        let settled_at = if expired {
            Some(input.created_at.clone())
        } else {
            None
        };
        let error: Option<Value> = if expired {
            Some(json!({ "reason": "expired-before-accept" }))
        } else {
            None
        };

        self.conn.execute(
            "INSERT INTO commands(
               command_id, kind, source, target, payload, state, supersedes, superseded_by,
               created_at, expires_at, dispatched_at, settled_at, attempts, result, error
             ) VALUES(?, ?, ?, ?, ?, ?, ?, NULL, ?, ?, NULL, ?, 0, NULL, ?)",
            params![
                id,
                input.kind,
                input.source,
                input.target.to_string(),
                input.payload.to_string(),
                state,
                input.supersedes,
                input.created_at,
                input.expires_at,
                settled_at,
                error.map(|value| value.to_string()),
            ],
        )?;

        if let Some(old_id) = input.supersedes.clone() {
            self.supersede_within(&old_id, &id, &input.created_at)?;
        }

        Ok(AcceptOutcome {
            receipt: self.receipt_row(&id)?.ok_or_else(|| {
                JournalError::Storage("command vanished after insert".to_string())
            })?,
            deduped: false,
            created: true,
        })
    }

    /// accepted → dispatched。已终态或已 dispatched 时幂等返回原收据。
    pub fn dispatch_command(&mut self, id: &str, at: &str) -> Result<Receipt, JournalError> {
        let Some(existing) = self.receipt_row(id)? else {
            return Err(JournalError::Validation(format!("unknown command: {id}")));
        };
        if existing.is_terminal() {
            return Ok(existing);
        }
        if existing.state != "accepted" {
            // 已经 dispatched：重复投递，不增加副作用。
            return Ok(existing);
        }
        // 过期检查用字符串比较（ISO-8601 定长，字典序即时间序）。
        if existing.expires_at.as_str() <= at {
            return self.settle_command(
                id,
                "expired",
                Value::Null,
                json!({ "reason": "expired-before-dispatch" }),
                at,
            );
        }
        assert_receipt_transition("accepted", "dispatched").map_err(JournalError::Validation)?;
        self.conn.execute(
            "UPDATE commands SET state = 'dispatched', dispatched_at = ?, attempts = attempts + 1
             WHERE command_id = ?",
            params![at, id],
        )?;
        self.receipt_row(id)?
            .ok_or_else(|| JournalError::Storage(format!("command vanished: {id}")))
    }

    /// 结算到终态。必须已 dispatched；已终态幂等返回原收据。
    pub fn settle_command(
        &mut self,
        id: &str,
        state: &str,
        result: Value,
        error: Value,
        at: &str,
    ) -> Result<Receipt, JournalError> {
        if !TERMINAL_STATES.contains(&state) {
            return Err(JournalError::Validation(format!(
                "settle requires a terminal state, got {state}"
            )));
        }
        if !COMMAND_STATES.contains(&state) {
            return Err(JournalError::Validation(format!(
                "unknown receipt state: {state}"
            )));
        }
        let Some(existing) = self.receipt_row(id)? else {
            return Err(JournalError::Validation(format!("unknown command: {id}")));
        };
        if existing.is_terminal() {
            return Ok(existing);
        }
        if existing.state != "dispatched" {
            return Err(JournalError::Validation(format!(
                "command {id} must be dispatched before settle (state={})",
                existing.state
            )));
        }
        assert_receipt_transition("dispatched", state).map_err(JournalError::Validation)?;
        self.conn.execute(
            "UPDATE commands SET state = ?, settled_at = ?, result = ?, error = ?
             WHERE command_id = ?",
            params![state, at, result.to_string(), error.to_string(), id],
        )?;
        self.receipt_row(id)?
            .ok_or_else(|| JournalError::Storage(format!("command vanished: {id}")))
    }

    /// 结果未知：只能从 dispatched 进入，且永不重试副作用。
    pub fn mark_command_unknown(
        &mut self,
        id: &str,
        reason: &str,
        at: &str,
    ) -> Result<Receipt, JournalError> {
        let Some(existing) = self.receipt_row(id)? else {
            return Err(JournalError::Validation(format!("unknown command: {id}")));
        };
        if existing.is_terminal() {
            return Ok(existing);
        }
        if existing.state != "dispatched" {
            return Err(JournalError::Validation(format!(
                "command {id} was never dispatched; cannot mark unknown"
            )));
        }
        assert_receipt_transition("dispatched", "unknown").map_err(JournalError::Validation)?;
        self.settle_command(id, "unknown", Value::Null, json!({ "reason": reason }), at)
    }

    /// 新命令取代尚未执行的旧命令。
    ///
    /// 契约状态机不允许 accepted 直接跳 superseded（只能先 dispatched），
    /// 但 SPEC 11.5 要求新命令可以让尚未执行的旧命令失效——与 Node 一致，这里显式放开 accepted。
    pub fn supersede_command(
        &mut self,
        old_id: &str,
        superseded_by: Option<&str>,
        at: &str,
    ) -> Result<Receipt, JournalError> {
        let Some(existing) = self.receipt_row(old_id)? else {
            return Err(JournalError::Validation(format!(
                "unknown command: {old_id}"
            )));
        };
        if existing.is_terminal() {
            return Ok(existing);
        }
        match existing.state.as_str() {
            "dispatched" => {
                assert_receipt_transition("dispatched", "superseded")
                    .map_err(JournalError::Validation)?;
            }
            "accepted" => {}
            other => {
                return Err(JournalError::Validation(format!(
                    "cannot supersede command in state {other}"
                )))
            }
        }
        self.supersede_within(old_id, superseded_by.unwrap_or(""), at)?;
        self.receipt_row(old_id)?
            .ok_or_else(|| JournalError::Storage(format!("command vanished: {old_id}")))
    }

    /// 恢复专用的结算：**不走**状态机校验，也不要求先 dispatched。
    ///
    /// 契约状态机规定 `accepted` 只能 → `dispatched`，但崩溃恢复必须能把
    /// 「停机期间就过期、从未发出」的命令直接收成 `expired`——它不可能是
    /// dispatched，也没有副作用需要担心。Node 的 `recoverAfterCrash` 同样用内部
    /// `#settleRow` 绕过校验，这里与它保持一致。
    ///
    /// 除恢复外不要调用它：普通路径必须走 `settle_command`。
    fn settle_after_crash(
        &mut self,
        id: &str,
        state: &str,
        error: Value,
        at: &str,
    ) -> Result<(), JournalError> {
        if !TERMINAL_STATES.contains(&state) {
            return Err(JournalError::Validation(format!(
                "crash settle requires a terminal state, got {state}"
            )));
        }
        let Some(existing) = self.receipt_row(id)? else {
            return Err(JournalError::Validation(format!("unknown command: {id}")));
        };
        if existing.is_terminal() {
            return Ok(());
        }
        self.conn.execute(
            "UPDATE commands SET state = ?, settled_at = ?, result = ?, error = ?
             WHERE command_id = ?",
            params![state, at, Value::Null.to_string(), error.to_string(), id],
        )?;
        Ok(())
    }

    fn supersede_within(
        &mut self,
        old_id: &str,
        new_id: &str,
        at: &str,
    ) -> Result<(), JournalError> {
        let Some(existing) = self.receipt_row(old_id)? else {
            return Ok(());
        };
        if existing.is_terminal() {
            return Ok(());
        }
        self.conn.execute(
            "UPDATE commands SET state = 'superseded', superseded_by = ?, settled_at = ?,
             result = ? WHERE command_id = ?",
            params![
                if new_id.is_empty() {
                    None
                } else {
                    Some(new_id)
                },
                at,
                json!({ "supersededBy": new_id }).to_string(),
                old_id
            ],
        )?;
        Ok(())
    }
}

/// JSON 文本列 → 值。空串与 NULL 都退化成调用方给的兜底值。
fn json_text(raw: Option<String>, fallback: Value) -> Value {
    match raw {
        Some(text) if !text.is_empty() => serde_json::from_str(&text).unwrap_or(fallback),
        _ => fallback,
    }
}

/// 崩溃恢复结果：与 Node `recoverAfterCrash` 的返回同形。
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct CrashRecovery {
    /// 已发给外部但结果没落库：一律 unknown，绝不盲目重放副作用。
    pub unknown: Vec<String>,
    /// 停机期间就已经过期的命令。
    pub expired: Vec<String>,
    /// 还没发出去、也没过期：保持 accepted，等下次正常派发。
    pub pending: Vec<String>,
}

impl Journal {
    /// 崩溃恢复：收据侧的三种归类。
    ///
    /// 关键不变量：**`dispatched` 一律进 `unknown`，不冒充 succeeded 也不冒充 failed**。
    /// 副作用可能已经发生，我们不能凭「没记到结果」就断言它没发生。
    pub fn recover_receipts_after_crash(
        &mut self,
        now: &str,
        reason: &str,
    ) -> Result<CrashRecovery, JournalError> {
        let rows: Vec<(String, String, String)> = {
            let mut statement = self.conn.prepare(
                "SELECT command_id, state, expires_at FROM commands
                 WHERE state IN ('accepted', 'dispatched') ORDER BY rowid",
            )?;
            let rows = statement.query_map([], |row| {
                Ok((
                    row.get::<_, String>(0)?,
                    row.get::<_, String>(1)?,
                    row.get::<_, String>(2)?,
                ))
            })?;
            rows.collect::<Result<Vec<_>, _>>()?
        };

        let mut recovery = CrashRecovery::default();
        for (command_id, state, expires_at) in rows {
            if state == "dispatched" {
                self.settle_after_crash(&command_id, "unknown", json!({ "reason": reason }), now)?;
                recovery.unknown.push(command_id);
            } else if expires_at.as_str() <= now {
                self.settle_after_crash(
                    &command_id,
                    "expired",
                    json!({ "reason": "expired while core was down" }),
                    now,
                )?;
                recovery.expired.push(command_id);
            } else {
                recovery.pending.push(command_id);
            }
        }
        Ok(recovery)
    }
}
