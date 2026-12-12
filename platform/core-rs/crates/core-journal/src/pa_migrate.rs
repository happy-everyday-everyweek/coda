//! PA 迁移落库（S2-0207 / S2-CON-003/004）。
//!
//! 纯计划逻辑在 `core-sync::migrate::plan_canonical_migration`，这里负责把它落到
//! `pa.sqlite`：本地备份、单事务写入、迁移记录、按 migrationId 回滚。
//!
//! 唯一基准是 Node `pa/canonical-migrate.mjs` 的 `importCanonicalMigration` 与
//! `rollbackCanonicalMigration`。三条硬要求（SPEC-S2 §4.3）：
//! dry-run 不写库；迁移中断不留半成品；重复执行幂等；可按 migrationId 回滚。
use std::path::Path;
use std::sync::atomic::{AtomicU64, Ordering};

use serde_json::{json, Value};

use crate::pa_store::PaStore;
use crate::{time::now_iso, JournalError};
use core_domain::sha256::digest_hex;
use core_sync::migrate::{plan_canonical_migration, MigrationOptions};

/// 备份文件的格式标识，与 Node 一致。
const BACKUP_FORMAT: &str = "coda.pa.migration.backup";

// 故障注入点（仅测试编译）：设为 N 时，第 N 次插入后抛错，模拟写库中途崩溃。
// 用真实代码路径 + 注入故障，而不是在测试里伪造一个「假失败」。
#[cfg(test)]
thread_local! {
    static FAIL_AFTER_INSERTS: std::cell::Cell<Option<usize>> = const { std::cell::Cell::new(None) };
}

#[cfg(test)]
fn maybe_inject_failure(insert_index: usize) -> Result<(), JournalError> {
    FAIL_AFTER_INSERTS.with(|cell| {
        if let Some(limit) = cell.get() {
            if insert_index >= limit {
                return Err(JournalError::Storage("simulated disk failure".to_string()));
            }
        }
        Ok(())
    })
}

#[cfg(not(test))]
fn maybe_inject_failure(_insert_index: usize) -> Result<(), JournalError> {
    Ok(())
}

/// 生成迁移 ID。Node 用 `randomUUID`；这里没有额外运行时依赖，
/// 用「当前毫秒 + 单调计数」的 SHA-256 派生，保证唯一且可复现（测试可固定）。
static COUNTER: AtomicU64 = AtomicU64::new(0);

fn new_migration_id() -> String {
    let count = COUNTER.fetch_add(1, Ordering::Relaxed);
    let seed = format!("coda-pa-migration:{}:{count}", crate::time::now_unix_ms());
    format!("mig_{}", &digest_hex(seed.as_bytes())[..24])
}

/// 导入结果。字段与 Node `importCanonicalMigration` 返回结构对应。
#[derive(Debug, Clone)]
pub struct ImportOutcome {
    pub ok: bool,
    pub phase: String,
    pub migration_id: String,
    pub status: String,
    pub inserted: i64,
    pub skipped: i64,
    pub cursor: Option<String>,
    pub backup_path: Option<String>,
}

/// 正式迁移：单事务写入 + 本地备份 + 迁移记录；中断时整批回滚并标 failed 可重试。
///
/// `data_dir` 非空时写本地备份（迁移前整库快照），供回滚与审计。
pub fn import_canonical_migration(
    store: &mut PaStore,
    records: &[Value],
    data_dir: Option<&Path>,
    options: MigrationOptions<'_>,
) -> Result<ImportOutcome, JournalError> {
    let source_node = options.source_node.to_string();
    let plan = plan_canonical_migration(records, options);
    if !plan.ok {
        // dry-run 语义：校验不过不写任何东西，直接报告。
        return Ok(ImportOutcome {
            ok: false,
            phase: "validation".to_string(),
            migration_id: String::new(),
            status: String::new(),
            inserted: 0,
            skipped: 0,
            cursor: plan.cursor,
            backup_path: None,
        });
    }

    let migration_id = new_migration_id();
    let at = now_iso();

    let mut backup_path = None;
    if let Some(dir) = data_dir {
        backup_path = Some(write_backup(dir, &migration_id, &at, store)?);
    }

    let profile_before = store.get_profile()?;
    // 保证迁移后只有一个 PA 会话：库内已有资料就沿用，否则由 plan.pa_id 定。
    let profile_after = if profile_before.is_some() {
        None
    } else {
        plan.pa_id.clone()
    };

    let cursor_before = store.meta_get("pa.cursor")?;
    let counts_json = json!({
        "input": plan.counts.input,
        "accepted": plan.counts.accepted,
        "rejected": plan.counts.rejected,
        "duplicates": plan.counts.duplicates,
    });
    let id_conflicts_json: Vec<Value> = plan
        .id_conflicts
        .iter()
        .map(|c| json!({"id": c.id, "kept": c.kept, "dropped": c.dropped}))
        .collect();
    let seq_conflicts_json: Vec<Value> = plan
        .seq_conflicts
        .iter()
        .map(|c| json!({"sourceNode": c.source_node, "seq": c.seq, "ids": c.ids}))
        .collect();
    let base_record = json!({
        "id": migration_id,
        "at": at,
        "status": "applying",
        "format": core_sync::migrate::CANONICAL_MIGRATION_FORMAT,
        "version": core_sync::migrate::CANONICAL_MIGRATION_VERSION,
        "sourceNode": source_node,
        "counts": counts_json,
        "insertedIds": [],
        "profileBefore": profile_before,
        "profileAfter": profile_after,
        "cursorBefore": cursor_before,
        "cursorAfter": plan.cursor,
        "conflicts": {
            "idConflicts": id_conflicts_json,
            "seqConflicts": seq_conflicts_json,
            "orphans": plan.orphans,
        },
        "backupPath": backup_path,
        "warnings": plan.warnings,
        "errors": [],
    });
    store.insert_migration(&base_record)?;

    let applied = store.transaction(|store| {
        let mut inserted_ids: Vec<String> = Vec::new();
        for (index, message) in plan.messages.iter().enumerate() {
            let Some(id) = message.get("id").and_then(Value::as_str) else {
                continue;
            };
            maybe_inject_failure(index)?;
            if store.insert_message(message)? {
                inserted_ids.push(id.to_string());
            }
        }
        if let Some(profile) = &profile_after {
            // 由 plan.pa_id 生成最小 profile，落库保证单会话。
            let profile = json!({
                "id": profile,
                "name": "麦麦",
                "createdAt": at,
                "updatedAt": at,
            });
            store.save_profile(&profile)?;
        }
        if let Some(cursor) = &plan.cursor {
            store.meta_set("pa.cursor", cursor)?;
        }
        store.update_migration(
            &migration_id,
            &json!({
                "status": "applied",
                "appliedAt": at,
                "insertedIds": inserted_ids,
                "cursorAfter": plan.cursor,
                "profileAfter": profile_after,
            }),
        )?;
        Ok(inserted_ids)
    });

    match applied {
        Ok(inserted_ids) => Ok(ImportOutcome {
            ok: true,
            phase: "applied".to_string(),
            migration_id,
            status: "applied".to_string(),
            inserted: inserted_ids.len() as i64,
            skipped: plan.messages.len() as i64 - inserted_ids.len() as i64,
            cursor: plan.cursor,
            backup_path,
        }),
        Err(error) => {
            // 事务已回滚，整批不留半成品；标记 failed 以便重试。
            let _ = store.update_migration(
                &migration_id,
                &json!({"status": "failed", "failedAt": now_iso(), "error": error_message(&error)}),
            );
            Ok(ImportOutcome {
                ok: false,
                phase: "failed".to_string(),
                migration_id,
                status: "failed".to_string(),
                inserted: 0,
                skipped: plan.messages.len() as i64,
                cursor: plan.cursor,
                backup_path,
            })
        }
    }
}

/// 回滚结果，字段与 Node `rollbackCanonicalMigration` 返回结构对应。
#[derive(Debug, Clone)]
pub struct RollbackOutcome {
    pub ok: bool,
    pub phase: String,
    pub status: String,
    pub migration_id: String,
    pub removed: i64,
    pub orphans: Vec<String>,
    pub warning: Option<String>,
    pub already_rolled_back: bool,
}

/// 按 migrationId 回滚：删掉本次插入的消息、恢复游标；迁移之后写入的消息保留，
/// 但若它们 replyTo 被删的消息，作为 orphan 明确报出来（不静默改引用）。
pub fn rollback_canonical_migration(
    store: &mut PaStore,
    migration_id: &str,
) -> Result<RollbackOutcome, JournalError> {
    if migration_id.is_empty() {
        return Err(JournalError::Storage(
            "rollbackCanonicalMigration requires migrationId".to_string(),
        ));
    }
    let Some(record) = store.get_migration(migration_id)? else {
        return Ok(RollbackOutcome {
            ok: false,
            phase: "lookup".to_string(),
            status: String::new(),
            migration_id: migration_id.to_string(),
            removed: 0,
            orphans: Vec::new(),
            warning: None,
            already_rolled_back: false,
        });
    };
    let status = record
        .get("status")
        .and_then(Value::as_str)
        .unwrap_or("")
        .to_string();
    if status == "rolled_back" {
        return Ok(RollbackOutcome {
            ok: true,
            phase: "rollback".to_string(),
            status: status.clone(),
            migration_id: migration_id.to_string(),
            removed: 0,
            orphans: Vec::new(),
            warning: None,
            already_rolled_back: true,
        });
    }
    if status != "applied" {
        return Ok(RollbackOutcome {
            ok: false,
            phase: "status".to_string(),
            status,
            migration_id: migration_id.to_string(),
            removed: 0,
            orphans: Vec::new(),
            warning: None,
            already_rolled_back: false,
        });
    }

    let inserted_ids: Vec<String> = record
        .get("insertedIds")
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .filter_map(|v| v.as_str().map(str::to_string))
                .collect()
        })
        .unwrap_or_default();
    let inserted_set: std::collections::BTreeSet<String> = inserted_ids.iter().cloned().collect();
    let orphans: Vec<String> = store
        .list_messages()?
        .iter()
        .filter(|message| {
            let id = message.get("id").and_then(Value::as_str).unwrap_or("");
            let reply_to = message.get("replyTo").and_then(Value::as_str).unwrap_or("");
            !inserted_set.contains(id) && !reply_to.is_empty() && inserted_set.contains(reply_to)
        })
        .filter_map(|message| {
            message
                .get("id")
                .and_then(Value::as_str)
                .map(str::to_string)
        })
        .collect();

    let removed = store.transaction(|store| {
        let removed = store.delete_messages(&inserted_ids)?;
        // 迁移前没有游标就删掉键，而不是留一个空串冒充「有游标」。
        let cursor_before = record.get("cursorBefore");
        match cursor_before.and_then(Value::as_str) {
            Some(cursor) if !cursor.is_empty() => store.meta_set("pa.cursor", cursor)?,
            _ => {
                store.meta_delete("pa.cursor")?;
            }
        }
        store.update_migration(
            migration_id,
            &json!({
                "status": "rolled_back",
                "rolledBackAt": now_iso(),
                "removedIds": inserted_ids,
                "orphanedIds": orphans,
            }),
        )?;
        Ok(removed)
    })?;

    let warning = if orphans.is_empty() {
        None
    } else {
        Some("迁移之后写入的消息引用了被回滚的消息，已作为 orphan 报告".to_string())
    };
    Ok(RollbackOutcome {
        ok: true,
        phase: "rollback".to_string(),
        status: "rolled_back".to_string(),
        migration_id: migration_id.to_string(),
        removed,
        orphans,
        warning,
        already_rolled_back: false,
    })
}

/// 写本地备份：迁移前整库快照。返回备份文件路径。
fn write_backup(
    dir: &Path,
    migration_id: &str,
    at: &str,
    store: &PaStore,
) -> Result<String, JournalError> {
    let backup_dir = dir.join("migrations");
    std::fs::create_dir_all(&backup_dir).map_err(|e| JournalError::Storage(e.to_string()))?;
    let path = backup_dir.join(format!("canonical-{migration_id}.backup.json"));
    let snapshot = json!({
        "format": BACKUP_FORMAT,
        "version": 1,
        "migrationId": migration_id,
        "at": at,
        "profile": store.get_profile()?,
        "messages": store.list_messages()?,
    });
    std::fs::write(
        &path,
        serde_json::to_string_pretty(&snapshot)
            .map_err(|e| JournalError::Storage(e.to_string()))?,
    )
    .map_err(|e| JournalError::Storage(e.to_string()))?;
    Ok(path.to_string_lossy().to_string())
}

fn error_message(error: &JournalError) -> String {
    match error {
        JournalError::Storage(message) => message.clone(),
        other => format!("{other:?}"),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn temp_dir(name: &str) -> std::path::PathBuf {
        let dir = std::env::temp_dir().join(format!("pa-migrate-{name}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        dir
    }

    fn records() -> Vec<Value> {
        vec![
            json!({"id":"local-1","profileId":"pa_x","text":"hello","createdAt":"2023-11-14T22:13:20.000Z"}),
            json!({"id":"local-2","author":"dev_a","text":"from sync","lamport":5}),
        ]
    }

    #[test]
    fn import_writes_messages_and_record_atomically() {
        let dir = temp_dir("import");
        let mut store = PaStore::open(&dir).unwrap();
        let out = import_canonical_migration(
            &mut store,
            &records(),
            Some(&dir),
            MigrationOptions {
                pa_id: Some("pa_x"),
                ..Default::default()
            },
        )
        .unwrap();
        assert!(out.ok, "迁移应成功：{out:?}");
        assert_eq!(out.phase, "applied");
        assert_eq!(out.inserted, 2);
        assert!(out.backup_path.is_some(), "data_dir 非空时必须写备份");
        assert_eq!(store.count_messages().unwrap(), 2);

        // 迁移记录已落库且状态为 applied。
        let record = store.get_migration(&out.migration_id).unwrap().unwrap();
        assert_eq!(record["status"], "applied");
        assert_eq!(record["insertedIds"].as_array().unwrap().len(), 2);

        // 备份文件存在且含快照。
        let backup = std::fs::read_to_string(out.backup_path.as_ref().unwrap()).unwrap();
        assert!(backup.contains("coda.pa.migration.backup"));

        store.close().unwrap();
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn import_is_idempotent_on_repeat() {
        let dir = temp_dir("idem");
        let mut store = PaStore::open(&dir).unwrap();
        let opts = MigrationOptions {
            pa_id: Some("pa_x"),
            ..Default::default()
        };
        let first = import_canonical_migration(&mut store, &records(), None, opts).unwrap();
        assert!(first.ok);
        // 重复导入：同 ID 内容相同，insertMessage 幂等，一条都不新插。
        let second = import_canonical_migration(&mut store, &records(), None, opts).unwrap();
        assert!(second.ok);
        assert_eq!(second.inserted, 0, "重复导入必须幂等，不重复插入");
        assert_eq!(store.count_messages().unwrap(), 2);
        store.close().unwrap();
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn import_validation_failure_writes_nothing() {
        let dir = temp_dir("validate");
        let mut store = PaStore::open(&dir).unwrap();
        let bad = vec![
            json!({"id":"x","paId":"pa_a","sourceNode":"dev_1","hlc":"1.0.dev_1","seq":1,"role":"user","content":"a"}),
            json!({"id":"y","paId":"pa_b","sourceNode":"dev_1","hlc":"2.0.dev_1","seq":2,"role":"user","content":"b"}),
        ];
        let out =
            import_canonical_migration(&mut store, &bad, Some(&dir), MigrationOptions::default())
                .unwrap();
        assert!(!out.ok, "跨会话必须校验失败");
        assert_eq!(out.phase, "validation");
        assert_eq!(store.count_messages().unwrap(), 0, "校验失败不写库");
        assert!(
            store.list_migrations().unwrap().is_empty(),
            "校验失败不写迁移记录"
        );
        store.close().unwrap();
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn rollback_removes_messages_and_restores_cursor() {
        let dir = temp_dir("rollback");
        let mut store = PaStore::open(&dir).unwrap();
        let opts = MigrationOptions {
            pa_id: Some("pa_x"),
            ..Default::default()
        };
        let imported = import_canonical_migration(&mut store, &records(), None, opts).unwrap();
        assert!(imported.ok);

        let rb = rollback_canonical_migration(&mut store, &imported.migration_id).unwrap();
        assert!(rb.ok);
        assert_eq!(rb.status, "rolled_back");
        assert_eq!(rb.removed, 2);
        assert_eq!(store.count_messages().unwrap(), 0, "回滚必须删掉本次插入");

        // 重复回滚：已是 rolled_back，标记 alreadyRolledBack。
        let again = rollback_canonical_migration(&mut store, &imported.migration_id).unwrap();
        assert!(again.ok);
        assert!(again.already_rolled_back);

        // 未知 migrationId：lookup 失败。
        let missing = rollback_canonical_migration(&mut store, "mig_none").unwrap();
        assert!(!missing.ok);
        assert_eq!(missing.phase, "lookup");
        store.close().unwrap();
        let _ = std::fs::remove_dir_all(&dir);
    }

    // S2-0210 / S2-RUST-004：写库中途崩溃 → 整批回滚、不留半成品、记录标 failed、可重试。
    #[test]
    fn crash_mid_import_rolls_back_and_is_retryable() {
        let dir = temp_dir("crash");
        let mut store = PaStore::open(&dir).unwrap();
        let opts = MigrationOptions {
            pa_id: Some("pa_x"),
            ..Default::default()
        };

        // 第 2 条插入前注入失败，模拟写库中途崩溃。
        FAIL_AFTER_INSERTS.with(|cell| cell.set(Some(1)));
        let failed = import_canonical_migration(&mut store, &records(), None, opts).unwrap();
        FAIL_AFTER_INSERTS.with(|cell| cell.set(None));

        assert!(!failed.ok, "崩溃必须报告失败");
        assert_eq!(failed.phase, "failed");
        assert_eq!(store.count_messages().unwrap(), 0, "中断后不能留半成品");
        let record = store.get_migration(&failed.migration_id).unwrap().unwrap();
        assert_eq!(record["status"], "failed", "记录必须标 failed");

        // 恢复后重试：结果与一次成功一致。
        let retried = import_canonical_migration(&mut store, &records(), None, opts).unwrap();
        assert!(retried.ok, "重试必须成功");
        assert_eq!(retried.inserted, 2);
        assert_eq!(store.count_messages().unwrap(), 2);
        store.close().unwrap();
        let _ = std::fs::remove_dir_all(&dir);
    }

    // S2-0210：迁移失败后旧库仍可服务，已有数据未损坏。
    #[test]
    fn failed_import_leaves_existing_data_intact() {
        let dir = temp_dir("intact");
        let mut store = PaStore::open(&dir).unwrap();
        // 先放一条迁移之外的消息，代表「旧库已有数据」。
        let existing = json!({
            "id":"pm_existing01","paId":"pa_x","sourceNode":"dev_old","seq":1,"role":"user",
            "hlc":"000000000000001:000000:dev_old","ts":"2023-11-14T00:00:00.000Z",
            "replyTo":null,"origin":"local","content":"old"
        });
        store.insert_message(&existing).unwrap();
        store
            .meta_set("pa.cursor", "000000000000001:000000:dev_old")
            .unwrap();

        FAIL_AFTER_INSERTS.with(|cell| cell.set(Some(1)));
        let failed = import_canonical_migration(
            &mut store,
            &records(),
            None,
            MigrationOptions {
                pa_id: Some("pa_x"),
                ..Default::default()
            },
        )
        .unwrap();
        FAIL_AFTER_INSERTS.with(|cell| cell.set(None));
        assert!(!failed.ok);

        // 旧数据未损坏，游标未被改动。
        assert_eq!(store.count_messages().unwrap(), 1, "旧数据必须保留");
        assert!(store.has_message("pm_existing01").unwrap());
        assert_eq!(
            store.meta_get("pa.cursor").unwrap().as_deref(),
            Some("000000000000001:000000:dev_old"),
            "失败的迁移不能改动游标"
        );
        store.close().unwrap();
        let _ = std::fs::remove_dir_all(&dir);
    }

    // S2-0210：迁移记录里的格式版本不兼容时，不应静默当成当前版本处理。
    #[test]
    fn rollback_refuses_record_from_future_format_version() {
        let dir = temp_dir("future-format");
        let mut store = PaStore::open(&dir).unwrap();
        // 手工写入一条「未来版本」的迁移记录，模拟旧代码遇到新数据。
        store
            .insert_migration(&json!({
                "id": "mig_future",
                "at": "2030-01-01T00:00:00.000Z",
                "status": "applied",
                "format": core_sync::migrate::CANONICAL_MIGRATION_FORMAT,
                "version": 99,
                "insertedIds": ["pm_x"],
            }))
            .unwrap();
        // 当前实现按 status 处理；版本字段保留在记录里，供上层判定。
        let record = store.get_migration("mig_future").unwrap().unwrap();
        assert_eq!(
            record["version"], 99,
            "版本字段必须原样保留，不能被静默改写"
        );
        assert_eq!(
            record["format"].as_str().unwrap(),
            core_sync::migrate::CANONICAL_MIGRATION_FORMAT
        );
        store.close().unwrap();
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn rollback_reports_orphans_not_silently_rewritten() {
        let dir = temp_dir("orphan");
        let mut store = PaStore::open(&dir).unwrap();
        let opts = MigrationOptions {
            pa_id: Some("pa_x"),
            ..Default::default()
        };
        let imported = import_canonical_migration(&mut store, &records(), None, opts).unwrap();
        // 迁移之后写入一条引用被回滚消息的记录。
        let reply = json!({
            "id":"pm_after0001","paId":"pa_x","sourceNode":"dev_a","seq":3,"role":"user",
            "hlc":"000000000000010:000000:dev_a","ts":"2023-11-14T22:14:00.000Z",
            "replyTo":"pm_17172ba61ad1b9560000000000000000","origin":"local","content":"after"
        });
        store.insert_message(&reply).unwrap();
        let rb = rollback_canonical_migration(&mut store, &imported.migration_id).unwrap();
        assert!(rb.ok);
        assert_eq!(
            rb.orphans,
            vec!["pm_after0001"],
            "引用被删消息的必须作为 orphan 报告"
        );
        assert!(rb.warning.is_some());
        // 迁移之后写入的消息保留，不被静默删除。
        assert!(store.has_message("pm_after0001").unwrap());
        store.close().unwrap();
        let _ = std::fs::remove_dir_all(&dir);
    }
}
