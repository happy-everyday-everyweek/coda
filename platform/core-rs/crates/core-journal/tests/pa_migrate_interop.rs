//! S2-0207：PA 迁移落库的跨实现互操作验证。
//!
//! Node 与 Rust 共用同一个 `pa.sqlite`。这里直接调真实 Node 实现，
//! 验证：Node 写的迁移记录 Rust 能读、Rust 写的迁移 Node 能读、
//! 两边对同一批旧数据的迁移结果（消息 ID / HLC / 游标）逐字段一致。
use std::path::{Path, PathBuf};
use std::process::Command;

use core_journal::pa_migrate::{import_canonical_migration, rollback_canonical_migration};
use core_journal::pa_store::PaStore;
use core_sync::migrate::MigrationOptions;
use serde_json::{json, Value};

fn repo_root() -> PathBuf {
    Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../../..")
        .canonicalize()
        .expect("repo root")
}

fn temp_dir(name: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!(
        "coda-pa-migrate-interop-{name}-{}",
        std::process::id()
    ));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).expect("create temp dir");
    dir
}

fn node_available() -> bool {
    Command::new("node")
        .arg("--version")
        .output()
        .map(|output| output.status.success())
        .unwrap_or(false)
}

fn path_to_file_url(path: &Path) -> String {
    format!("file://{}", path.display())
}

/// 用真实 Node 实现跑一段脚本，返回它的 stdout（脚本里自行 console.log JSON）。
fn run_node(dir: &Path, body: &str) -> String {
    let store_url = repo_root().join("platform/pa/store.mjs");
    let migrate_url = repo_root().join("platform/pa/canonical-migrate.mjs");
    let script = format!(
        "import {{ createPaStore }} from {store_url:?};\n\
         import {{ importCanonicalMigration, rollbackCanonicalMigration, listCanonicalMigrations }} from {migrate_url:?};\n\
         const store = createPaStore({{ dataDir: {data_dir:?} }});\n\
         {body}\n\
         store.close();\n",
        store_url = path_to_file_url(&store_url),
        migrate_url = path_to_file_url(&migrate_url),
        data_dir = dir.to_string_lossy(),
    );
    let output = Command::new("node")
        .args(["--input-type=module", "-e", &script])
        .output()
        .expect("run node");
    assert!(
        output.status.success(),
        "node failed: {}\n{}",
        String::from_utf8_lossy(&output.stderr),
        String::from_utf8_lossy(&output.stdout)
    );
    String::from_utf8_lossy(&output.stdout).to_string()
}

fn records() -> Vec<Value> {
    vec![
        json!({"id":"local-1","profileId":"pa_x","text":"hello","createdAt":"2023-11-14T22:13:20.000Z"}),
        json!({"id":"local-2","author":"dev_a","text":"from sync","lamport":5}),
        json!({"id":"local-3","author":"dev_a","text":"regress","ts":"2023-11-14T22:13:19.000Z"}),
    ]
}

#[test]
fn rust_reads_migration_written_by_node() {
    if !node_available() {
        eprintln!("skip: node 不可用");
        return;
    }
    let dir = temp_dir("node-first");
    let records_json = serde_json::to_string(&records()).unwrap();
    let out = run_node(
        &dir,
        &format!(
            r#"
const result = importCanonicalMigration({records_json}, {{ store, dataDir: {data_dir:?}, paId: "pa_x" }});
console.log(JSON.stringify({{ ok: result.ok, migrationId: result.migrationId, inserted: result.inserted, cursor: result.cursor }}));
"#,
            data_dir = dir.to_string_lossy(),
        ),
    );
    let parsed: Value = serde_json::from_str(out.trim()).expect("node json");
    assert_eq!(parsed["ok"], true, "Node 迁移应成功");

    // Rust 打开同一个 pa.sqlite：消息数与迁移记录都要对得上。
    let store = PaStore::open(&dir).unwrap();
    assert_eq!(
        store.count_messages().unwrap(),
        3,
        "Rust 应读到 Node 插入的 3 条"
    );
    let migrations = store.list_migrations().unwrap();
    assert_eq!(migrations.len(), 1, "Rust 应读到 Node 写的迁移记录");
    assert_eq!(migrations[0]["status"], "applied");
    assert_eq!(
        migrations[0]["cursorAfter"].as_str().unwrap(),
        parsed["cursor"].as_str().unwrap(),
        "游标必须一致"
    );
    // 消息 ID 与 Node 算出的一致（稳定哈希逐位相同）。
    assert!(store
        .has_message("pm_17172ba61ad1b9560000000000000000")
        .unwrap());
    store.close().unwrap();
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn node_reads_migration_written_by_rust() {
    if !node_available() {
        eprintln!("skip: node 不可用");
        return;
    }
    let dir = temp_dir("rust-first");
    {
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
        assert!(out.ok);
        store.close().unwrap();
    }

    let out = run_node(
        &dir,
        r#"
const migrations = listCanonicalMigrations({ store });
const messages = store.listMessages();
console.log(JSON.stringify({ migrations: migrations.map(m => ({ id: m.id, status: m.status })), messageIds: messages.map(m => m.id).sort() }));
"#,
    );
    let parsed: Value = serde_json::from_str(out.trim()).expect("node json");
    let migrations = parsed["migrations"].as_array().unwrap();
    assert_eq!(migrations.len(), 1, "Node 应读到 Rust 写的迁移记录");
    assert_eq!(migrations[0]["status"], "applied");
    let ids: Vec<&str> = parsed["messageIds"]
        .as_array()
        .unwrap()
        .iter()
        .map(|v| v.as_str().unwrap())
        .collect();
    assert_eq!(
        ids,
        vec![
            "pm_17172ba61ad1b9560000000000000000",
            "pm_9eb5ce0d654baac30000000000000000",
            "pm_18172d39a0bd83c10000000000000000",
        ]
        .into_iter()
        .collect::<std::collections::BTreeSet<_>>()
        .into_iter()
        .collect::<Vec<_>>(),
        "Node 应读到 Rust 插入的消息，ID 与 Node 自身算法一致"
    );
    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn node_and_rust_agree_on_migration_ids_and_hlcs() {
    if !node_available() {
        eprintln!("skip: node 不可用");
        return;
    }
    // Node 与 Rust 各自在独立目录迁移同一批数据，比较消息的 id/hlc/seq。
    let node_dir = temp_dir("parity-node");
    let rust_dir = temp_dir("parity-rust");
    let records_json = serde_json::to_string(&records()).unwrap();

    let node_out = run_node(
        &node_dir,
        &format!(
            r#"
const result = importCanonicalMigration({records_json}, {{ store, dataDir: null, paId: "pa_x" }});
const messages = store.listMessages().map(m => ({{ id: m.id, hlc: m.hlc, seq: m.seq }})).sort((a,b)=>a.id<b.id?-1:1);
console.log(JSON.stringify({{ messages, cursor: result.cursor }}));
"#,
        ),
    );
    let node_parsed: Value = serde_json::from_str(node_out.trim()).expect("node json");

    let rust_parsed = {
        let mut store = PaStore::open(&rust_dir).unwrap();
        let out = import_canonical_migration(
            &mut store,
            &records(),
            None,
            MigrationOptions {
                pa_id: Some("pa_x"),
                ..Default::default()
            },
        )
        .unwrap();
        assert!(out.ok);
        let mut messages: Vec<Value> = store
            .list_messages()
            .unwrap()
            .iter()
            .map(|m| {
                json!({
                    "id": m.get("id").and_then(Value::as_str).unwrap_or(""),
                    "hlc": m.get("hlc").and_then(Value::as_str).unwrap_or(""),
                    "seq": m.get("seq").and_then(Value::as_i64).unwrap_or(0),
                })
            })
            .collect();
        messages.sort_by(|a, b| a["id"].as_str().unwrap().cmp(b["id"].as_str().unwrap()));
        store.close().unwrap();
        json!({ "messages": messages, "cursor": out.cursor })
    };

    assert_eq!(
        rust_parsed["messages"], node_parsed["messages"],
        "Node 与 Rust 的 id/hlc/seq 必须逐字段一致"
    );
    assert_eq!(rust_parsed["cursor"], node_parsed["cursor"], "游标必须一致");
    let _ = std::fs::remove_dir_all(&node_dir);
    let _ = std::fs::remove_dir_all(&rust_dir);
}

#[test]
fn rust_rollback_is_visible_to_node() {
    if !node_available() {
        eprintln!("skip: node 不可用");
        return;
    }
    let dir = temp_dir("rollback-interop");
    let migration_id;
    {
        let mut store = PaStore::open(&dir).unwrap();
        let out = import_canonical_migration(
            &mut store,
            &records(),
            None,
            MigrationOptions {
                pa_id: Some("pa_x"),
                ..Default::default()
            },
        )
        .unwrap();
        assert!(out.ok);
        migration_id = out.migration_id.clone();
        let rb = rollback_canonical_migration(&mut store, &migration_id).unwrap();
        assert!(rb.ok);
        store.close().unwrap();
    }

    let out = run_node(
        &dir,
        r#"
const migrations = listCanonicalMigrations({ store });
const messages = store.listMessages();
console.log(JSON.stringify({ status: migrations[0]?.status, count: messages.length }));
"#,
    );
    let parsed: Value = serde_json::from_str(out.trim()).expect("node json");
    assert_eq!(
        parsed["status"], "rolled_back",
        "Node 应看到 Rust 回滚后的状态"
    );
    assert_eq!(parsed["count"], 0, "Node 应看到消息已被回滚删除");
    let _ = std::fs::remove_dir_all(&dir);
}
