//! 重启退避（CORE-005）：有界指数退避，超过上限就放弃并上报，绝不无限快速重启。
//!
//! 对齐 Node `platform/core/recovery.mjs` 的 `createRestartPolicy` / `createRestartController`。
//!
//! 两条容易做错的规则：
//! 1. **稳定运行会清零尝试次数**：进程撑过 `stable_after_ms` 后再崩，视为新问题，
//!    不该因为历史上崩过多次就直接放弃；
//! 2. **放弃判定发生在延迟计算之前**：已经到上限就立刻 giveUp，不产生一个「还要再等」的假延迟。
use serde_json::{json, Value};

use crate::time::iso_from_unix_ms;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct RestartPolicy {
    pub base_ms: u64,
    pub max_ms: u64,
    pub max_attempts: u32,
    pub stable_after_ms: u64,
}

impl Default for RestartPolicy {
    fn default() -> Self {
        RestartPolicy {
            base_ms: 250,
            max_ms: 30_000,
            max_attempts: 8,
            stable_after_ms: 60_000,
        }
    }
}

#[derive(Debug)]
pub enum PolicyError {
    MaxBelowBase,
    MaxAttemptsZero,
}

impl std::fmt::Display for PolicyError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            PolicyError::MaxBelowBase => write!(f, "max_ms must be >= base_ms"),
            PolicyError::MaxAttemptsZero => {
                write!(f, "max_attempts must be a positive integer")
            }
        }
    }
}

impl std::error::Error for PolicyError {}

impl RestartPolicy {
    pub fn new(
        base_ms: u64,
        max_ms: u64,
        max_attempts: u32,
        stable_after_ms: u64,
    ) -> Result<Self, PolicyError> {
        if max_ms < base_ms {
            return Err(PolicyError::MaxBelowBase);
        }
        if max_attempts < 1 {
            return Err(PolicyError::MaxAttemptsZero);
        }
        Ok(RestartPolicy {
            base_ms,
            max_ms,
            max_attempts,
            stable_after_ms,
        })
    }

    /// 第 `attempt` 次重试前应等待的毫秒数（attempt 从 0 开始）。
    pub fn delay_for(&self, attempt: u32) -> u64 {
        // 指数用 saturating 处理：attempt 很大时直接取 max_ms，不 panic、也不回绕成小值。
        let factor = 1u64.checked_shl(attempt).unwrap_or(u64::MAX);
        self.base_ms.saturating_mul(factor).min(self.max_ms)
    }

    pub fn should_give_up(&self, attempt: u32) -> bool {
        attempt >= self.max_attempts
    }
}

/// 一次崩溃的处理结论。
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct CrashDecision {
    pub give_up: bool,
    pub attempt: u32,
    pub delay_ms: u64,
    pub reason: String,
}

/// 崩溃 → 退避决策。
#[derive(Debug)]
pub struct RestartController {
    policy: RestartPolicy,
    attempts: u32,
    last_start_ms: Option<u64>,
    history: Vec<Value>,
}

impl RestartController {
    pub fn new(policy: RestartPolicy) -> Self {
        RestartController {
            policy,
            attempts: 0,
            last_start_ms: None,
            history: Vec::new(),
        }
    }

    pub fn attempts(&self) -> u32 {
        self.attempts
    }

    pub fn history(&self) -> &[Value] {
        &self.history
    }

    pub fn mark_started(&mut self, now_ms: u64) {
        self.last_start_ms = Some(now_ms);
    }

    /// 记录一次崩溃，返回本次应如何处理。
    pub fn record_crash(&mut self, now_ms: u64, reason: &str) -> CrashDecision {
        // 撑过稳定期再崩：视为新问题，清零重来。
        if let Some(last) = self.last_start_ms {
            if now_ms.saturating_sub(last) >= self.policy.stable_after_ms {
                self.attempts = 0;
            }
        }

        if self.policy.should_give_up(self.attempts) {
            self.history.push(json!({
                "at": iso_from_unix_ms(now_ms),
                "reason": reason,
                "attempt": self.attempts,
                "giveUp": true,
            }));
            return CrashDecision {
                give_up: true,
                attempt: self.attempts,
                delay_ms: 0,
                reason: reason.to_string(),
            };
        }

        let delay_ms = self.policy.delay_for(self.attempts);
        self.attempts += 1;
        self.history.push(json!({
            "at": iso_from_unix_ms(now_ms),
            "reason": reason,
            "attempt": self.attempts,
            "delayMs": delay_ms,
            "giveUp": false,
        }));
        CrashDecision {
            give_up: false,
            attempt: self.attempts,
            delay_ms,
            reason: reason.to_string(),
        }
    }

    pub fn reset(&mut self) {
        self.attempts = 0;
        self.last_start_ms = None;
    }
}
