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
use std::path::{Path, PathBuf};

use rusqlite::{params, Connection, OptionalExtension, TransactionBehavior};
use serde_json::{json, Value};

use core_domain::{assert_receipt_transition, validate_event, COMMAND_STATES};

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

        if let Some(session_id) = event.session_id.as_deref().filter(|id| !id.is_empty()) {
            // 保证会话行存在并推进 last_seq：断点回放的依据。
            let existing: Option<String> = tx
                .query_row(
                    "SELECT json FROM sessions WHERE session_id = ?",
                    params![session_id],
                    |row| row.get(0),
                )
                .optional()?;
            if existing.is_none() {
                let json = json!({ "id": session_id, "state": "idle" }).to_string();
                tx.execute(
                    "INSERT INTO sessions(session_id, state, last_seq, updated_at, json) VALUES(?, 'idle', 0, ?, ?)",
                    params![session_id, event.ts, json],
                )?;
            }
            tx.execute(
                "UPDATE sessions SET last_seq = CASE WHEN last_seq < ? THEN ? ELSE last_seq END, \
                 updated_at = COALESCE(updated_at, ?) WHERE session_id = ?",
                params![seq, seq, event.ts, session_id],
            )?;
        }

        tx.commit()?;

        Ok(StoredEvent {
            id: event.id,
            seq,
            kind: event.kind,
            session_id: event.session_id,
            ts: event.ts,
            payload: event.payload,
        })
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
        if from_seq < 0 {
            return Err(JournalError::Validation(
                "from_seq must be >= 0".to_string(),
            ));
        }
        if limit < 1 {
            return Err(JournalError::Validation("limit must be >= 1".to_string()));
        }
        let mut statement = self.conn.prepare(
            "SELECT id, seq, kind, session_id, ts, payload FROM events WHERE seq > ? ORDER BY seq ASC LIMIT ?",
        )?;
        let rows = statement.query_map(params![from_seq, limit], |row| {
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
        let events: Vec<(i64, Option<String>, String)> = {
            let mut statement =
                tx.prepare("SELECT seq, session_id, ts FROM events ORDER BY seq ASC")?;
            let rows =
                statement.query_map([], |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)))?;
            let mut collected = Vec::new();
            for row in rows {
                collected.push(row?);
            }
            collected
        };
        for (seq, session_id, ts) in events {
            let Some(session_id) = session_id.filter(|id| !id.is_empty()) else {
                continue;
            };
            tx.execute(
                "INSERT OR IGNORE INTO sessions(session_id, state, last_seq, updated_at, json) VALUES(?, 'idle', 0, ?, ?)",
                params![session_id, ts, json!({ "id": session_id, "state": "idle" }).to_string()],
            )?;
            tx.execute(
                "UPDATE sessions SET last_seq = CASE WHEN last_seq < ? THEN ? ELSE last_seq END, \
                 updated_at = COALESCE(updated_at, ?) WHERE session_id = ?",
                params![seq, seq, ts, session_id],
            )?;
        }
        let count: i64 = tx.query_row("SELECT COUNT(*) FROM sessions", [], |row| row.get(0))?;
        tx.commit()?;
        Ok(count as usize)
    }

    /* ------------------------------------------------------------- receipts */

    /// 收据存 `objects(kind='receipt')`：Node v1 schema 里没有独立 receipts 表，
    /// 用通用 objects 表两个实现都能读，不必为一个状态再加一张表。
    pub fn receipt(&self, command_id: &str) -> Result<Option<String>, JournalError> {
        let raw: Option<String> = self
            .conn
            .query_row(
                "SELECT json FROM objects WHERE kind = 'receipt' AND id = ?",
                params![command_id],
                |row| row.get(0),
            )
            .optional()?;
        Ok(raw.and_then(|text| {
            serde_json::from_str::<Value>(&text).ok().and_then(|value| {
                value
                    .get("state")
                    .and_then(Value::as_str)
                    .map(str::to_string)
            })
        }))
    }

    /// 记录收据状态：迁移合法性交给 `core-domain`，存储层不自行判断「已终态」。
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
            .unwrap_or_else(|| "accepted".to_string());
        if current == state {
            // 幂等：同状态重复上报不算迁移，也不刷新时间。
            return Ok(());
        }
        assert_receipt_transition(&current, state).map_err(JournalError::Validation)?;
        self.conn.execute(
            "INSERT INTO objects(kind, id, json, updated_at) VALUES('receipt', ?, ?, ?)
             ON CONFLICT(kind, id) DO UPDATE SET json = excluded.json, updated_at = excluded.updated_at",
            params![command_id, json!({ "state": state }).to_string(), at],
        )?;
        Ok(())
    }
}
