//! 崩溃恢复（CORE-108 / SPEC 15.1）。
//!
//! 原则只有一条：**没确认的结果不许猜**。
//! - 已 dispatched 但结果没落库的命令 → `unknown`，绝不盲目重放副作用；
//! - 停机时仍在 queued/running/stopping 的回合、运行 → `unknown`；
//! - 会话本身若还被标成活动态，但下面已经没有活动回合了 → 一并收成 `unknown`；
//! - 最后跑一次重放校验，把不一致暴露在报告里（只诊断，不自动修复）。
//!
//! 恢复本身是「写事件」：投影由 `project_event` 更新，因此恢复后的状态可重放、可对拍。
use serde_json::{json, Value};

use crate::receipts::CrashRecovery;
use crate::{Journal, JournalError, ReplayVerification};

pub const REASON: &str = "core-restarted";

const ACTIVE_TURN_STATES: [&str; 3] = ["queued", "running", "stopping"];
const ACTIVE_RUN_STATES: [&str; 3] = ["queued", "running", "stopping"];
const ACTIVE_SESSION_STATES: [&str; 3] = ["running", "queued", "stopping"];

#[derive(Clone, Debug, PartialEq)]
pub struct TurnRecovery {
    pub session_id: String,
    pub turn_id: String,
    pub from: String,
}

#[derive(Clone, Debug, PartialEq)]
pub struct RunRecovery {
    pub session_id: String,
    pub run_id: String,
    pub from: String,
}

#[derive(Clone, Debug, PartialEq)]
pub struct SessionRecovery {
    pub session_id: String,
    pub from: String,
}

#[derive(Clone, Debug, PartialEq)]
pub struct RecoveryReport {
    pub recovered_at: String,
    pub commands: CrashRecovery,
    pub turns: Vec<TurnRecovery>,
    pub runs: Vec<RunRecovery>,
    pub sessions: Vec<SessionRecovery>,
    pub replay: ReplayVerification,
}

impl RecoveryReport {
    /// 与 Node `report.counts` 同形的计数。
    pub fn counts(&self) -> Value {
        json!({
            "commandsUnknown": self.commands.unknown.len(),
            "commandsExpired": self.commands.expired.len(),
            "turnsUnknown": self.turns.len(),
            "runsUnknown": self.runs.len(),
            "sessionsUpdated": self.sessions.len(),
            "replayOk": self.replay.ok,
        })
    }
}

/// 同步恢复：不询问上游，一律 `unknown`（与 Node `recoverCoreSync` 等价）。
pub fn recover(
    journal: &mut Journal,
    now: &str,
    limit: i64,
) -> Result<RecoveryReport, JournalError> {
    let commands = journal
        .recover_receipts_after_crash(now, "core restarted before command result was committed")?;

    let mut turns = Vec::new();
    let mut runs = Vec::new();
    let mut sessions = Vec::new();

    for session in journal.all_sessions(limit)? {
        let session_id = match session.get("id").and_then(Value::as_str) {
            Some(id) => id.to_string(),
            None => continue,
        };

        for turn in journal.list_turns(&session_id)? {
            let Some(state) = turn.get("state").and_then(Value::as_str) else {
                continue;
            };
            if !ACTIVE_TURN_STATES.contains(&state) {
                continue;
            }
            let Some(turn_id) = turn.get("id").and_then(Value::as_str) else {
                continue;
            };
            let mut next = turn.clone();
            next["state"] = json!("unknown");
            // terminalConfidence 单独标 unknown：客户端据此知道「结束原因不确定」，
            // 而不是把 stopReason 当成真实停止原因展示。
            next["terminalConfidence"] = json!("unknown");
            next["stopReason"] = json!(REASON);
            next["updatedAt"] = json!(now);
            next["endedAt"] = json!(now);
            journal.append(crate::NewEvent::new(
                &format!("evt_rec_{}", crate::next_id()),
                "turn",
                Some(&session_id),
                now,
                json!({
                    "turn": next,
                    "state": "unknown",
                    "reason": REASON,
                    "previousState": state,
                }),
            ))?;
            turns.push(TurnRecovery {
                session_id: session_id.clone(),
                turn_id: turn_id.to_string(),
                from: state.to_string(),
            });
        }

        for run in journal.list_runs(&session_id)? {
            let Some(state) = run.get("state").and_then(Value::as_str) else {
                continue;
            };
            if !ACTIVE_RUN_STATES.contains(&state) {
                continue;
            }
            let Some(run_id) = run.get("id").and_then(Value::as_str) else {
                continue;
            };
            let mut next = run.clone();
            next["state"] = json!("unknown");
            next["reason"] = json!(REASON);
            next["updatedAt"] = json!(now);
            next["endedAt"] = json!(now);
            journal.append(crate::NewEvent::new(
                &format!("evt_rec_{}", crate::next_id()),
                "run",
                Some(&session_id),
                now,
                json!({
                    "run": next,
                    "state": "unknown",
                    "reason": REASON,
                    "previousState": state,
                }),
            ))?;
            runs.push(RunRecovery {
                session_id: session_id.clone(),
                run_id: run_id.to_string(),
                from: state.to_string(),
            });
        }

        let session_state = session.get("state").and_then(Value::as_str).unwrap_or("");
        if ACTIVE_SESSION_STATES.contains(&session_state)
            // 上面的回合刚被收成 unknown；若仍有活动回合，说明还有真实的活在跑，会话不能动。
            && !journal
                .list_turns(&session_id)?
                .iter()
                .any(|turn| {
                    turn.get("state")
                        .and_then(Value::as_str)
                        .map(|state| ACTIVE_TURN_STATES.contains(&state))
                        .unwrap_or(false)
                })
        {
            let mut next = session.clone();
            next["state"] = json!("unknown");
            next["updatedAt"] = json!(now);
            journal.append(crate::NewEvent::new(
                &format!("evt_rec_{}", crate::next_id()),
                "session",
                Some(&session_id),
                now,
                json!({
                    "session": next,
                    "state": "unknown",
                    "reason": REASON,
                }),
            ))?;
            sessions.push(SessionRecovery {
                session_id: session_id.clone(),
                from: session_state.to_string(),
            });
        }
    }

    let replay = journal.verify_replay()?;
    Ok(RecoveryReport {
        recovered_at: now.to_string(),
        commands,
        turns,
        runs,
        sessions,
        replay,
    })
}
