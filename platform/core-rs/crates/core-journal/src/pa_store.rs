//! PA 存储层（`pa.sqlite`），逐字复刻 Node `platform/pa/store.mjs`。
//!
//! 这是 S2-0207 迁移落库的前提：迁移计划（`core-sync::migrate`）算出的 canonical 消息，
//! 要落到这个库、写迁移记录、可按 migrationId 回滚。两个实现**共用同一个 `pa.sqlite`**，
//! 所以建表语句必须与 Node 的 `SCHEMA_SQL` 逐字一致——谁先建库都不能让对方失败。
//!
//! 与 `core-journal`（`core.sqlite`，事件溯源）是两个独立库：PA 数据走这里，核心事件走那里。
use std::path::{Path, PathBuf};

use rusqlite::{params, Connection, OptionalExtension};
use serde_json::{json, Value};

use crate::JournalError;

/// 建表语句，必须与 Node `platform/pa/store.mjs` 的 `SCHEMA_SQL` **逐字一致**。
const SCHEMA_SQL: &str = r#"
CREATE TABLE IF NOT EXISTS pa_profile (
  id TEXT PRIMARY KEY,
  data TEXT NOT NULL,
  updated_at TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS pa_message (
  id TEXT PRIMARY KEY,
  pa_id TEXT NOT NULL,
  source_node TEXT NOT NULL,
  seq INTEGER NOT NULL,
  role TEXT NOT NULL,
  hlc TEXT NOT NULL,
  ts TEXT NOT NULL,
  reply_to TEXT,
  origin TEXT NOT NULL,
  data TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_pa_message_hlc ON pa_message(hlc);
CREATE INDEX IF NOT EXISTS idx_pa_message_node_seq ON pa_message(source_node, seq);
CREATE TABLE IF NOT EXISTS pa_meta (
  key TEXT PRIMARY KEY,
  value TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS pa_audit (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  at TEXT NOT NULL,
  actor TEXT NOT NULL,
  action TEXT NOT NULL,
  decision TEXT NOT NULL,
  source_node TEXT NOT NULL,
  target_node TEXT,
  target_session_id TEXT,
  command_id TEXT,
  result_state TEXT,
  data TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_pa_audit_at ON pa_audit(at);
CREATE INDEX IF NOT EXISTS idx_pa_audit_command ON pa_audit(command_id);
CREATE TABLE IF NOT EXISTS pa_ack (
  profile_id TEXT NOT NULL,
  notice_version TEXT NOT NULL,
  acknowledged_at TEXT NOT NULL,
  acknowledged_by TEXT NOT NULL,
  PRIMARY KEY (profile_id, notice_version)
);
CREATE TABLE IF NOT EXISTS pa_migration (
  id TEXT PRIMARY KEY,
  at TEXT NOT NULL,
  status TEXT NOT NULL,
  data TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS pa_cursor (
  node_id TEXT PRIMARY KEY,
  hlc TEXT NOT NULL,
  updated_at TEXT NOT NULL
);
"#;

/// PA 存储。持有 `pa.sqlite` 的连接，接口与 Node `store` 一一对应。
pub struct PaStore {
    conn: Connection,
    path: PathBuf,
    closed: bool,
    /// 事务深度。Node 用闭包变量跟踪，这里用字段，避免把内部状态写进 `pa_meta`
    /// 污染库、破坏与 Node 的对拍。
    tx_depth: usize,
}

impl PaStore {
    /// 打开（必要时创建）`<dataDir>/pa.sqlite` 并建表。
    pub fn open(data_dir: &Path) -> Result<PaStore, JournalError> {
        std::fs::create_dir_all(data_dir)
            .map_err(|error| JournalError::Storage(error.to_string()))?;
        Self::open_at(&data_dir.join("pa.sqlite"))
    }

    /// 在指定路径打开（或创建）`pa.sqlite`。`:memory:` 表示内存库。
    pub fn open_at(path: &Path) -> Result<PaStore, JournalError> {
        if path.to_string_lossy() != ":memory:" {
            if let Some(parent) = path.parent() {
                if !parent.as_os_str().is_empty() {
                    std::fs::create_dir_all(parent)
                        .map_err(|error| JournalError::Storage(error.to_string()))?;
                }
            }
        }
        let conn = Connection::open(path)?;
        conn.execute_batch("PRAGMA journal_mode = WAL; PRAGMA busy_timeout = 5000;")?;
        conn.execute_batch(SCHEMA_SQL)?;
        Ok(PaStore {
            conn,
            path: path.to_path_buf(),
            closed: false,
            tx_depth: 0,
        })
    }

    fn ensure_open(&self) -> Result<(), JournalError> {
        if self.closed {
            return Err(JournalError::Storage("PA store is closed".to_string()));
        }
        Ok(())
    }

    pub fn db_path(&self) -> &Path {
        &self.path
    }

    /// 与 Node `transactionSync` 同语义：最外层 `BEGIN IMMEDIATE`，嵌套用 SAVEPOINT，
    /// 出错回滚到上一层而不是整库。事务函数必须同步返回。
    pub fn transaction<T>(
        &mut self,
        f: impl FnOnce(&mut Self) -> Result<T, JournalError>,
    ) -> Result<T, JournalError> {
        self.ensure_open()?;
        let depth = self.tx_depth;
        if depth == 0 {
            self.conn.execute_batch("BEGIN IMMEDIATE")?;
        } else {
            self.conn
                .execute_batch(&format!("SAVEPOINT pa_sp_{depth}"))?;
        }
        self.tx_depth = depth + 1;
        match f(self) {
            Ok(value) => {
                let depth = self.tx_depth;
                let outcome = if depth == 1 {
                    self.conn.execute_batch("COMMIT")
                } else {
                    self.conn
                        .execute_batch(&format!("RELEASE pa_sp_{}", depth - 1))
                };
                // 无论 COMMIT/RELEASE 成败都要递减：若 COMMIT 失败就提前 return，
                // tx_depth 会永远卡在「开事务中」，之后的事务会发出没有配对 BEGIN 的
                // SAVEPOINT，嵌套/回滚语义全乱（OCR 2026-12-16）。
                self.tx_depth = depth - 1;
                outcome?;
                Ok(value)
            }
            Err(error) => {
                let depth = self.tx_depth;
                let outcome = if depth == 1 {
                    self.conn.execute_batch("ROLLBACK")
                } else {
                    self.conn.execute_batch(&format!(
                        "ROLLBACK TO pa_sp_{}; RELEASE pa_sp_{};",
                        depth - 1,
                        depth - 1
                    ))
                };
                self.tx_depth = depth - 1;
                outcome?;
                Err(error)
            }
        }
    }

    pub fn get_profile(&self) -> Result<Option<Value>, JournalError> {
        self.ensure_open()?;
        let row = self
            .conn
            .query_row("SELECT data FROM pa_profile LIMIT 1", [], |row| {
                row.get::<_, String>(0)
            })
            .optional()?;
        match row {
            Some(raw) => Ok(Some(parse_json(&raw, "profile")?)),
            None => Ok(None),
        }
    }

    pub fn save_profile(&mut self, profile: &Value) -> Result<(), JournalError> {
        self.ensure_open()?;
        let id = profile.get("id").and_then(Value::as_str).unwrap_or("");
        let at = profile
            .get("updatedAt")
            .or_else(|| profile.get("createdAt"))
            .and_then(Value::as_str)
            .unwrap_or("");
        self.conn.execute(
            "INSERT INTO pa_profile (id, data, updated_at) VALUES (?, ?, ?) ON CONFLICT(id) DO UPDATE SET data = excluded.data, updated_at = excluded.updated_at",
            params![id, serde_json::to_string(profile).map_err(|e| JournalError::Storage(e.to_string()))?, at],
        )?;
        Ok(())
    }

    pub fn list_messages(&self) -> Result<Vec<Value>, JournalError> {
        self.ensure_open()?;
        let mut stmt = self.conn.prepare("SELECT data FROM pa_message")?;
        let rows = stmt.query_map([], |row| row.get::<_, String>(0))?;
        let mut out = Vec::new();
        for row in rows {
            out.push(parse_json(&row?, "message")?);
        }
        Ok(out)
    }

    pub fn get_message(&self, id: &str) -> Result<Option<Value>, JournalError> {
        self.ensure_open()?;
        let row = self
            .conn
            .query_row(
                "SELECT data FROM pa_message WHERE id = ?",
                params![id],
                |row| row.get::<_, String>(0),
            )
            .optional()?;
        match row {
            Some(raw) => Ok(Some(parse_json(&raw, "message")?)),
            None => Ok(None),
        }
    }

    pub fn has_message(&self, id: &str) -> Result<bool, JournalError> {
        self.ensure_open()?;
        let row = self
            .conn
            .query_row(
                "SELECT 1 AS present FROM pa_message WHERE id = ?",
                params![id],
                |row| row.get::<_, i64>(0),
            )
            .optional()?;
        Ok(row.is_some())
    }

    /// 与 Node `insertMessage` 一致：`INSERT OR IGNORE`，返回是否真的插入（幂等）。
    pub fn insert_message(&mut self, message: &Value) -> Result<bool, JournalError> {
        self.ensure_open()?;
        let id = message.get("id").and_then(Value::as_str).ok_or_else(|| {
            JournalError::Storage("insertMessage requires a message with id".to_string())
        })?;
        let changes = self.conn.execute(
            "INSERT OR IGNORE INTO pa_message (id, pa_id, source_node, seq, role, hlc, ts, reply_to, origin, data) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            params![
                id,
                message.get("paId").and_then(Value::as_str).unwrap_or(""),
                message.get("sourceNode").and_then(Value::as_str).unwrap_or(""),
                message.get("seq").and_then(Value::as_i64).unwrap_or(1),
                message.get("role").and_then(Value::as_str).unwrap_or("user"),
                message.get("hlc").and_then(Value::as_str).unwrap_or(""),
                message.get("ts").and_then(Value::as_str).unwrap_or(""),
                message.get("replyTo").and_then(Value::as_str),
                message.get("origin").and_then(Value::as_str).unwrap_or("local"),
                serde_json::to_string(message).map_err(|e| JournalError::Storage(e.to_string()))?,
            ],
        )?;
        Ok(changes > 0)
    }

    /// 批量插入（单事务），返回真正插入的 id 列表。
    pub fn insert_messages(&mut self, messages: &[Value]) -> Result<Vec<String>, JournalError> {
        self.transaction(|store| {
            let mut inserted = Vec::new();
            for message in messages {
                if store.insert_message(message)? {
                    if let Some(id) = message.get("id").and_then(Value::as_str) {
                        inserted.push(id.to_string());
                    }
                }
            }
            Ok(inserted)
        })
    }

    pub fn count_messages(&self) -> Result<i64, JournalError> {
        self.ensure_open()?;
        let count: i64 =
            self.conn
                .query_row("SELECT COUNT(*) AS count FROM pa_message", [], |row| {
                    row.get(0)
                })?;
        Ok(count)
    }

    pub fn delete_messages(&mut self, ids: &[String]) -> Result<i64, JournalError> {
        self.ensure_open()?;
        if ids.is_empty() {
            return Ok(0);
        }
        let removed = self.transaction(|store| {
            let mut local = 0i64;
            for id in ids {
                local += store
                    .conn
                    .execute("DELETE FROM pa_message WHERE id = ?", params![id])?
                    as i64;
            }
            Ok(local)
        })?;
        Ok(removed)
    }

    pub fn next_seq(&self, source_node: &str) -> Result<i64, JournalError> {
        self.ensure_open()?;
        let next: i64 = self.conn.query_row(
            "SELECT COALESCE(MAX(seq), 0) + 1 AS next FROM pa_message WHERE source_node = ?",
            params![source_node],
            |row| row.get(0),
        )?;
        Ok(next)
    }

    pub fn meta_get(&self, key: &str) -> Result<Option<String>, JournalError> {
        self.ensure_open()?;
        let row = self
            .conn
            .query_row(
                "SELECT value FROM pa_meta WHERE key = ?",
                params![key],
                |row| row.get::<_, String>(0),
            )
            .optional()?;
        Ok(row)
    }

    pub fn meta_set(&mut self, key: &str, value: &str) -> Result<(), JournalError> {
        self.ensure_open()?;
        self.conn.execute(
            "INSERT INTO pa_meta (key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value",
            params![key, value],
        )?;
        Ok(())
    }

    pub fn meta_delete(&mut self, key: &str) -> Result<i64, JournalError> {
        self.ensure_open()?;
        let changes = self
            .conn
            .execute("DELETE FROM pa_meta WHERE key = ?", params![key])?;
        Ok(changes as i64)
    }

    pub fn insert_migration(&mut self, record: &Value) -> Result<(), JournalError> {
        self.ensure_open()?;
        let id = record.get("id").and_then(Value::as_str).ok_or_else(|| {
            JournalError::Storage("insertMigration requires a record with id".to_string())
        })?;
        self.conn.execute(
            "INSERT INTO pa_migration (id, at, status, data) VALUES (?, ?, ?, ?)",
            params![
                id,
                record.get("at").and_then(Value::as_str).unwrap_or(""),
                record.get("status").and_then(Value::as_str).unwrap_or(""),
                serde_json::to_string(record).map_err(|e| JournalError::Storage(e.to_string()))?,
            ],
        )?;
        Ok(())
    }

    /// 合并 patch 更新迁移记录（patch 里不覆盖 id）。
    pub fn update_migration(&mut self, id: &str, patch: &Value) -> Result<Value, JournalError> {
        self.ensure_open()?;
        let row = self
            .conn
            .query_row(
                "SELECT data FROM pa_migration WHERE id = ?",
                params![id],
                |row| row.get::<_, String>(0),
            )
            .optional()?;
        let Some(raw) = row else {
            return Err(JournalError::Storage(format!("migration not found: {id}")));
        };
        let mut next = parse_json(&raw, "migration")?;
        if let (Some(object), Some(patch_object)) = (next.as_object_mut(), patch.as_object()) {
            for (key, value) in patch_object {
                object.insert(key.clone(), value.clone());
            }
        }
        object_set(&mut next, "id", json!(id));
        let status = next
            .get("status")
            .and_then(Value::as_str)
            .unwrap_or("")
            .to_string();
        self.conn.execute(
            "UPDATE pa_migration SET status = ?, data = ? WHERE id = ?",
            params![
                status,
                serde_json::to_string(&next).map_err(|e| JournalError::Storage(e.to_string()))?,
                id
            ],
        )?;
        Ok(next)
    }

    pub fn get_migration(&self, id: &str) -> Result<Option<Value>, JournalError> {
        self.ensure_open()?;
        let row = self
            .conn
            .query_row(
                "SELECT data FROM pa_migration WHERE id = ?",
                params![id],
                |row| row.get::<_, String>(0),
            )
            .optional()?;
        match row {
            Some(raw) => Ok(Some(parse_json(&raw, "migration")?)),
            None => Ok(None),
        }
    }

    pub fn list_migrations(&self) -> Result<Vec<Value>, JournalError> {
        self.ensure_open()?;
        let mut stmt = self
            .conn
            .prepare("SELECT data FROM pa_migration ORDER BY at DESC, id DESC")?;
        let rows = stmt.query_map([], |row| row.get::<_, String>(0))?;
        let mut out = Vec::new();
        for row in rows {
            out.push(parse_json(&row?, "migration")?);
        }
        Ok(out)
    }

    /// 追加一条审计记录。与 Node `appendAudit` 同语义：整条 entry 存进 `data` 列，
    /// 同时把常用字段拆出来建索引；返回带 `id` 的完整记录。
    pub fn append_audit(&mut self, entry: &Value) -> Result<Value, JournalError> {
        self.ensure_open()?;
        let text = serde_json::to_string(entry)
            .map_err(|error| JournalError::Storage(error.to_string()))?;
        let result_state = entry
            .get("result")
            .and_then(|result| result.get("state"))
            .and_then(Value::as_str)
            .map(|value| value.to_string());
        self.conn.execute(
            "INSERT INTO pa_audit (at, actor, action, decision, source_node, target_node, target_session_id, command_id, result_state, data) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            params![
                entry.get("at").and_then(Value::as_str).unwrap_or(""),
                entry.get("actor").and_then(Value::as_str).unwrap_or(""),
                entry.get("action").and_then(Value::as_str).unwrap_or(""),
                entry.get("decision").and_then(Value::as_str).unwrap_or(""),
                entry.get("sourceNode").and_then(Value::as_str).unwrap_or(""),
                entry.get("targetNode").and_then(Value::as_str),
                entry.get("targetSessionId").and_then(Value::as_str),
                entry.get("commandId").and_then(Value::as_str),
                result_state,
                text,
            ],
        )?;
        let mut out = entry.clone();
        object_set(
            &mut out,
            "id",
            serde_json::json!(self.conn.last_insert_rowid()),
        );
        Ok(out)
    }

    /// 查询审计记录（按 `at DESC, id DESC`）。过滤与分页规则同 Node `listAudit`。
    pub fn list_audit(
        &self,
        limit: Option<i64>,
        offset: Option<i64>,
        actor: Option<&str>,
        action: Option<&str>,
        command_id: Option<&str>,
        since: Option<&str>,
    ) -> Result<Vec<Value>, JournalError> {
        self.ensure_open()?;
        let safe_limit = limit.map(|value| value.clamp(1, 500)).unwrap_or(50);
        let safe_offset = offset.filter(|value| *value > 0).unwrap_or(0);
        let mut clauses: Vec<&str> = Vec::new();
        if actor.is_some() {
            clauses.push("actor = ?");
        }
        if action.is_some() {
            clauses.push("action = ?");
        }
        if command_id.is_some() {
            clauses.push("command_id = ?");
        }
        if since.is_some() {
            clauses.push("at >= ?");
        }
        let where_clause = if clauses.is_empty() {
            String::new()
        } else {
            format!(" WHERE {}", clauses.join(" AND "))
        };
        let sql = format!(
            "SELECT data FROM pa_audit{where_clause} ORDER BY at DESC, id DESC LIMIT ? OFFSET ?"
        );
        let mut bound: Vec<rusqlite::types::Value> = Vec::new();
        if let Some(value) = actor {
            bound.push(value.to_string().into());
        }
        if let Some(value) = action {
            bound.push(value.to_string().into());
        }
        if let Some(value) = command_id {
            bound.push(value.to_string().into());
        }
        if let Some(value) = since {
            bound.push(value.to_string().into());
        }
        bound.push(safe_limit.into());
        bound.push(safe_offset.into());
        let mut stmt = self.conn.prepare(&sql)?;
        let rows = stmt.query_map(rusqlite::params_from_iter(bound), |row| {
            row.get::<_, String>(0)
        })?;
        let mut out = Vec::new();
        for row in rows {
            out.push(parse_json(&row?, "audit")?);
        }
        Ok(out)
    }

    /// 统计审计记录数（过滤规则同 Node `countAudit`：只看 actor / action / commandId）。
    pub fn count_audit(
        &self,
        actor: Option<&str>,
        action: Option<&str>,
        command_id: Option<&str>,
    ) -> Result<i64, JournalError> {
        self.ensure_open()?;
        let mut clauses: Vec<&str> = Vec::new();
        if actor.is_some() {
            clauses.push("actor = ?");
        }
        if action.is_some() {
            clauses.push("action = ?");
        }
        if command_id.is_some() {
            clauses.push("command_id = ?");
        }
        let where_clause = if clauses.is_empty() {
            String::new()
        } else {
            format!(" WHERE {}", clauses.join(" AND "))
        };
        let sql = format!("SELECT COUNT(*) AS count FROM pa_audit{where_clause}");
        let mut bound: Vec<rusqlite::types::Value> = Vec::new();
        if let Some(value) = actor {
            bound.push(value.to_string().into());
        }
        if let Some(value) = action {
            bound.push(value.to_string().into());
        }
        if let Some(value) = command_id {
            bound.push(value.to_string().into());
        }
        let count: i64 = self
            .conn
            .query_row(&sql, rusqlite::params_from_iter(bound), |row| row.get(0))?;
        Ok(count)
    }

    /// 写入一次性确认记录；已存在则不改（`INSERT OR IGNORE`）。
    /// 返回是否真的插入了（Node `insertAck` 的 `changes > 0`）。
    pub fn insert_ack(
        &mut self,
        profile_id: &str,
        notice_version: &str,
        acknowledged_at: &str,
        acknowledged_by: &str,
    ) -> Result<bool, JournalError> {
        self.ensure_open()?;
        let changes = self.conn.execute(
            "INSERT OR IGNORE INTO pa_ack (profile_id, notice_version, acknowledged_at, acknowledged_by) VALUES (?, ?, ?, ?)",
            params![profile_id, notice_version, acknowledged_at, acknowledged_by],
        )?;
        Ok(changes > 0)
    }

    /// 读取确认记录（与 Node `getAck` 同形：没有则返回 `None`）。
    pub fn get_ack(
        &self,
        profile_id: &str,
        notice_version: &str,
    ) -> Result<Option<Value>, JournalError> {
        self.ensure_open()?;
        let row = self
            .conn
            .query_row(
                "SELECT profile_id AS profileId, notice_version AS noticeVersion, acknowledged_at AS acknowledgedAt, acknowledged_by AS acknowledgedBy FROM pa_ack WHERE profile_id = ? AND notice_version = ?",
                params![profile_id, notice_version],
                |row| {
                    Ok(serde_json::json!({
                        "profileId": row.get::<_, String>(0)?,
                        "noticeVersion": row.get::<_, String>(1)?,
                        "acknowledgedAt": row.get::<_, String>(2)?,
                        "acknowledgedBy": row.get::<_, String>(3)?,
                    }))
                },
            )
            .optional()?;
        Ok(row)
    }

    /// 关闭连接。按值接收 `self`：rusqlite 的 `close` 要消费 `Connection`，
    /// 从 `&mut` 里移不出来，所以这里直接收下整个 store。
    pub fn close(mut self) -> Result<(), JournalError> {
        if self.closed {
            return Ok(());
        }
        self.closed = true;
        // close() 的错误是 (Connection, Error) 元组，不实现 Display，用 Debug 格式化。
        self.conn
            .close()
            .map_err(|e| JournalError::Storage(format!("{e:?}")))?;
        Ok(())
    }
}

fn object_set(value: &mut Value, key: &str, new: Value) {
    if let Some(object) = value.as_object_mut() {
        object.insert(key.to_string(), new);
    }
}

/// 与 Node `parseJson` 同语义：解析失败给出带上下文的错误。
fn parse_json(raw: &str, kind: &str) -> Result<Value, JournalError> {
    serde_json::from_str(raw)
        .map_err(|error| JournalError::Storage(format!("invalid {kind} JSON: {error}")))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn temp_dir(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!("pa-store-test-{name}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        dir
    }

    #[test]
    fn schema_matches_node_shape() {
        let dir = temp_dir("schema");
        let mut store = PaStore::open(&dir).unwrap();
        // 建表后能读写，且建表语句与 Node 逐字一致（同一批表名/列名）。
        let msg = json!({
            "id": "pm_aaaa1111", "paId": "pa_x", "sourceNode": "dev_a",
            "seq": 1, "role": "user", "hlc": "000000000000005:000000:dev_a",
            "ts": "2023-11-14T22:13:20.000Z", "replyTo": null, "origin": "local",
            "content": "hi"
        });
        assert!(store.insert_message(&msg).unwrap());
        assert!(!store.insert_message(&msg).unwrap(), "重复插入必须幂等");
        assert_eq!(store.count_messages().unwrap(), 1);
        assert_eq!(store.get_message("pm_aaaa1111").unwrap().unwrap(), msg);
        store.close().unwrap();
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn transaction_rolls_back_on_error() {
        let dir = temp_dir("tx");
        let mut store = PaStore::open(&dir).unwrap();
        let msg = json!({"id":"pm_bbbb2222","paId":"pa_x","sourceNode":"dev_a","seq":1,"role":"user","hlc":"000000000000005:000000:dev_a","ts":"2023-11-14T22:13:20.000Z","replyTo":null,"origin":"local","content":"a"});
        let result: Result<(), JournalError> = store.transaction(|s| {
            s.insert_message(&msg)?;
            Err(JournalError::Storage("boom".to_string()))
        });
        assert!(result.is_err());
        assert_eq!(store.count_messages().unwrap(), 0, "事务失败必须回滚");
        store.close().unwrap();
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn migration_records_round_trip() {
        let dir = temp_dir("mig");
        let mut store = PaStore::open(&dir).unwrap();
        let record = json!({"id":"mig-1","at":"2023-11-14T22:13:20.000Z","status":"applying","counts":{"input":3}});
        store.insert_migration(&record).unwrap();
        let updated = store
            .update_migration("mig-1", &json!({"status":"applied","insertedIds":["pm_x"]}))
            .unwrap();
        assert_eq!(updated["status"], "applied");
        assert_eq!(updated["id"], "mig-1", "patch 不能覆盖 id");
        let fetched = store.get_migration("mig-1").unwrap().unwrap();
        assert_eq!(fetched["status"], "applied");
        let all = store.list_migrations().unwrap();
        assert_eq!(all.len(), 1);
        store.close().unwrap();
        let _ = std::fs::remove_dir_all(&dir);
    }
}
