//! S2-0203：Node 与 Rust 共用同一个 `core.sqlite` 的互操作验证。
//!
//! ADR-0006 要求「单写权威 + 冻结 schema」：迁移期两个实现读同一个库，
//! 所以建表语句必须逐字一致，且任一端写入的事件另一端都能读到。
//! 这里直接调 `node` 跑真实的 Node 实现，而不是在 Rust 里模拟它的行为。
use std::path::{Path, PathBuf};
use std::process::Command;

use core_journal::{Journal, NewEvent};
use serde_json::{json, Value};

fn repo_root() -> PathBuf {
    // crates/core-journal → crates → core-rs → platform → repo
    Path::new(env!("CARGO_MANIFEST_DIR"))
        .join("../../../..")
        .canonicalize()
        .expect("repo root")
}

fn temp_dir(name: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!(
        "coda-journal-interop-{name}-{}",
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

/// 用真实的 Node 实现打开同一个数据目录并执行一段脚本。
fn run_node(dir: &Path, body: &str) {
    run_node_with(dir, body)
}

/// 同上，但允许 body 自带 import（例如 ReceiptStore）。
fn run_node_with(dir: &Path, body: &str) {
    let journal_url = repo_root().join("platform/core/journal.mjs");
    let script = format!(
        "import {{ pathToFileURL }} from 'node:url';\n\
         import {{ Journal }} from {journal_url:?};\n\
         const journal = new Journal({{ dataDir: {data_dir:?} }});\n\
         journal.open();\n\
         {body}\n\
         journal.close();\n",
        journal_url = path_to_file_url(&journal_url),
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
}

fn path_to_file_url(path: &Path) -> String {
    format!("file://{}", path.display())
}

#[test]
fn rust_reads_events_written_by_node() {
    if !node_available() {
        eprintln!("skip: node 不可用，互操作用例需要真实 Node 实现");
        return;
    }
    let dir = temp_dir("node-first");

    // 1. Node 建库并写两条事件（它就是当前的写权威）。
    run_node(
        &dir,
        r#"
const first = journal.appendEvent({ kind: "session", sessionId: "s_1", payload: { state: "idle" } });
const second = journal.appendEvent({ kind: "message", sessionId: "s_1", payload: { text: "hi" } });
console.log(JSON.stringify({ first: first.seq, second: second.seq }));
"#,
    );

    // 2. Rust 打开同一个库：schema 版本、seq、事件内容都要对得上。
    let mut journal = Journal::open(&dir).expect("rust opens node-created db");
    assert_eq!(journal.schema_version().unwrap(), 1);
    assert_eq!(journal.last_seq().unwrap(), 2);
    let events = journal.read_since(0, 10).unwrap();
    assert_eq!(events.len(), 2);
    assert_eq!(events[0].kind, "session");
    assert_eq!(events[1].payload["text"], json!("hi"));

    // 3. Rust 追加一条，seq 必须接着 Node 的走。
    let appended = journal
        .append(NewEvent::new(
            "evt_rust_1",
            "session",
            Some("s_1"),
            "2026-12-06T01:00:00.000Z",
            json!({ "state": "running" }),
        ))
        .expect("rust appends into node db");
    assert_eq!(appended.seq, 3);
    drop(journal);

    // 4. Node 再打开，必须能看到 Rust 写的那条，且 seq 连续。
    run_node(
        &dir,
        r#"
const events = journal.readSince(0, { limit: 10 });
if (events.length !== 3) throw new Error(`expected 3 events, got ${events.length}`);
const last = events[events.length - 1];
if (last.seq !== 3) throw new Error(`expected seq 3, got ${last.seq}`);
if (last.payload.state !== "running") throw new Error("payload mismatch");
console.log("node saw rust event", last.id);
"#,
    );
}

#[test]
fn rust_schema_is_accepted_by_node_migrations() {
    if !node_available() {
        eprintln!("skip: node 不可用");
        return;
    }
    let dir = temp_dir("rust-first");
    {
        let mut journal = Journal::open(&dir).expect("rust creates db");
        journal
            .append(NewEvent::new(
                "evt_1",
                "session",
                Some("s_1"),
                "2026-12-06T00:00:00.000Z",
                json!({ "state": "idle" }),
            ))
            .unwrap();
    }

    // Rust 先建库时，Node 的 MIGRATIONS 必须认为 v1 已应用、不再重复建表。
    run_node(
        &dir,
        r#"
if (journal.schemaVersion() !== 1) throw new Error("schema version mismatch");
const events = journal.readSince(0, { limit: 10 });
if (events.length !== 1) throw new Error(`expected 1 event, got ${events.length}`);
console.log("node read", events[0].seq);
"#,
    );
}

/// 投影合并语义对拍：Node 用固定 clock 写事件并给出它自己的 `getSession`，
/// Rust 从同一批事件重建投影后必须逐字段一致。
#[test]
fn session_projection_matches_node() {
    if !node_available() {
        eprintln!("skip: node 不可用");
        return;
    }
    let dir = temp_dir("session-parity");

    // Node 侧：固定 clock，写两条 session 事件（第二条带部分字段，验证合并与默认值）。
    let script = r#"
import { pathToFileURL } from "node:url";
import { Journal } from __JOURNAL__;
const fixed = new Date("2026-12-06T00:00:00.000Z");
const journal = new Journal({ dataDir: __DATA_DIR__, clock: () => fixed });
journal.open();
journal.appendEvent({ kind: "session", sessionId: "s_1", payload: { state: "idle", title: "first" }, ts: "2026-12-06T00:00:00.000Z" });
journal.appendEvent({ kind: "session", sessionId: "s_1", payload: { state: "running", model: "m1" }, ts: "2026-12-06T00:00:05.000Z" });
const session = journal.getSession("s_1");
console.log(JSON.stringify(session));
journal.close();
"#;
    let journal_url = repo_root().join("platform/core/journal.mjs");
    let body = script
        .replace(
            "__JOURNAL__",
            &format!("{:?}", path_to_file_url(&journal_url)),
        )
        .replace("__DATA_DIR__", &format!("{:?}", dir.to_string_lossy()));
    let output = Command::new("node")
        .args(["--input-type=module", "-e", &body])
        .output()
        .expect("run node");
    assert!(
        output.status.success(),
        "node failed: {}",
        String::from_utf8_lossy(&output.stderr)
    );
    let node_session: serde_json::Value =
        serde_json::from_str(String::from_utf8_lossy(&output.stdout).trim())
            .expect("node session json");

    // Rust 侧：只从事件重建，然后拼出与 getSession 同等形状的视图再比对。
    let mut journal = Journal::open(&dir).expect("open journal");
    journal.rebuild_projection().expect("rebuild projection");
    let rust_session = journal
        .session_json("s_1")
        .expect("session json")
        .expect("session exists");
    let last_seq = journal
        .session_last_seq("s_1")
        .expect("last seq")
        .unwrap_or(0);

    assert_eq!(rust_session["id"], node_session["id"]);
    assert_eq!(rust_session["state"], node_session["state"]);
    assert_eq!(rust_session["title"], node_session["title"]);
    assert_eq!(rust_session["model"], node_session["model"]);
    assert_eq!(rust_session["options"], node_session["options"]);
    assert_eq!(rust_session["archived"], node_session["archived"]);
    assert_eq!(rust_session["unread"], node_session["unread"]);
    assert_eq!(rust_session["createdAt"], node_session["createdAt"]);
    assert_eq!(rust_session["updatedAt"], node_session["updatedAt"]);
    assert_eq!(
        rust_session["lastActivityAt"],
        node_session["lastActivityAt"]
    );
    assert_eq!(json!(last_seq), node_session["lastSeq"]);

    // session_json 里不含 lastSeq（Node 也是从列里取的），两边形状一致。
    assert!(rust_session.get("lastSeq").is_none());
}

/// turn/run 投影对拍：Node 写事件并给出自己的 `getTurn`/`getRun`，
/// Rust 只从事件重建后逐字段比对。
#[test]
fn turn_and_run_projections_match_node() {
    if !node_available() {
        eprintln!("skip: node 不可用");
        return;
    }
    let dir = temp_dir("turn-run-parity");
    let journal_url = repo_root().join("platform/core/journal.mjs");
    let body = format!(
        r#"
import {{ pathToFileURL }} from "node:url";
import {{ Journal }} from {journal_url:?};
const fixed = new Date("2026-12-06T00:00:00.000Z");
const journal = new Journal({{ dataDir: {data_dir:?}, clock: () => fixed }});
journal.open();
journal.appendEvent({{ kind: "run", sessionId: "s_1", payload: {{ runId: "r_1", state: "running" }}, ts: "2026-12-06T00:00:00.000Z" }});
journal.appendEvent({{ kind: "turn", sessionId: "s_1", payload: {{ turnId: "t_1", runId: "r_1", state: "started" }}, ts: "2026-12-06T00:00:01.000Z" }});
journal.appendEvent({{ kind: "turn", sessionId: "s_1", payload: {{ turnId: "t_1", state: "done", stopReason: "end_turn" }}, ts: "2026-12-06T00:00:02.000Z" }});
console.log(JSON.stringify({{ run: journal.getRun("r_1"), turn: journal.getTurn("t_1") }}));
journal.close();
"#,
        journal_url = path_to_file_url(&journal_url),
        data_dir = dir.to_string_lossy(),
    );
    let output = Command::new("node")
        .args(["--input-type=module", "-e", &body])
        .output()
        .expect("run node");
    assert!(
        output.status.success(),
        "node failed: {}",
        String::from_utf8_lossy(&output.stderr)
    );
    let node: serde_json::Value =
        serde_json::from_str(String::from_utf8_lossy(&output.stdout).trim()).expect("node json");

    let mut journal = Journal::open(&dir).expect("open journal");
    journal.rebuild_projection().expect("rebuild projection");
    let rust_run = journal
        .run_json("r_1")
        .expect("run json")
        .expect("run exists");
    let rust_turn = journal
        .turn_json("t_1")
        .expect("turn json")
        .expect("turn exists");

    for key in ["id", "sessionId", "state", "createdAt", "updatedAt"] {
        assert_eq!(rust_run[key], node["run"][key], "run.{key}");
    }
    for key in [
        "id",
        "sessionId",
        "runId",
        "state",
        "createdAt",
        "updatedAt",
        "stopReason",
    ] {
        assert_eq!(rust_turn[key], node["turn"][key], "turn.{key}");
    }

    // 只比 json 会漏掉列填充错误：json 里 sessionId 是对的，
    // 但 turns.session_id / runs.session_id 可能一直是 NULL（按会话查询就全空）。
    // 这里直接把列读出来断言，防止那类缺陷再次静默存在。
    let conn = rusqlite::Connection::open(journal.path()).expect("open raw sqlite");
    let turn_session: Option<String> = conn
        .query_row(
            "SELECT session_id FROM turns WHERE turn_id = 't_1'",
            [],
            |row| row.get(0),
        )
        .expect("turn session_id column");
    assert_eq!(
        turn_session.as_deref(),
        Some("s_1"),
        "turns.session_id 列必须被填充"
    );
    let run_session: Option<String> = conn
        .query_row(
            "SELECT session_id FROM runs WHERE run_id = 'r_1'",
            [],
            |row| row.get(0),
        )
        .expect("run session_id column");
    assert_eq!(
        run_session.as_deref(),
        Some("s_1"),
        "runs.session_id 列必须被填充"
    );
}

/// 收据是两端共享的状态：Node 建命令、Rust 标 dispatched、Node 再读，必须看到同一个状态。
#[test]
fn receipts_are_shared_with_node() {
    if !node_available() {
        eprintln!("skip: node 不可用");
        return;
    }
    let dir = temp_dir("receipts-parity");
    let receipts_url = repo_root().join("platform/core/receipts.mjs");

    run_node_with(
        &dir,
        &format!(
            "import {{ ReceiptStore }} from {receipts:?};\n\
             const store = new ReceiptStore({{ journal }});\n\
             const created = store.accept({{ id: \"cmd_1\", kind: \"turn.send\" }});\n\
             if (created.receipt.state !== \"accepted\") throw new Error(\"expected accepted\");\n",
            receipts = path_to_file_url(&receipts_url)
        ),
    );

    let mut journal = Journal::open(&dir).expect("open journal");
    assert_eq!(
        journal.receipt("cmd_1").unwrap().as_deref(),
        Some("accepted")
    );
    journal
        .record_receipt("cmd_1", "dispatched", "2026-12-06T00:00:01.000Z")
        .expect("rust dispatches");
    assert_eq!(
        journal.receipt("cmd_1").unwrap().as_deref(),
        Some("dispatched")
    );
    drop(journal);

    run_node_with(
        &dir,
        &format!(
            "import {{ ReceiptStore }} from {receipts:?};\n\
             const store = new ReceiptStore({{ journal }});\n\
             const receipt = store.get(\"cmd_1\");\n\
             if (!receipt) throw new Error(\"command missing\");\n\
             if (receipt.state !== \"dispatched\") throw new Error(`expected dispatched, got ${{receipt.state}}`);\n\
             const row = journal.db.prepare(\"SELECT attempts FROM commands WHERE command_id = ?\").get(\"cmd_1\");\n\
             if (Number(row.attempts) !== 1) throw new Error(`expected 1 attempt, got ${{row.attempts}}`);\n",
            receipts = path_to_file_url(&receipts_url)
        ),
    );
}

/// 会话过滤读的事件集合必须与 Node 完全一致（含顺序与条数）。
#[test]
fn session_filtered_read_matches_node() {
    if !node_available() {
        eprintln!("skip: node 不可用");
        return;
    }
    let dir = temp_dir("read-filter-parity");
    run_node(
        &dir,
        r#"
journal.appendEvent({ kind: "session", sessionId: "s_1", ts: "2026-12-06T00:00:00.000Z" });
journal.appendEvent({ kind: "session", sessionId: "s_2", ts: "2026-12-06T00:00:01.000Z" });
journal.appendEvent({ kind: "message", sessionId: "s_1", ts: "2026-12-06T00:00:02.000Z" });
const seqs = journal.readSince(0, { limit: 10, sessionId: "s_1" }).map((event) => event.seq);
console.log(JSON.stringify(seqs));
"#,
    );

    let journal = Journal::open(&dir).expect("open journal");
    let seqs: Vec<i64> = journal
        .read_session_since("s_1", 0, 10)
        .expect("filtered read")
        .into_iter()
        .map(|event| event.seq)
        .collect();
    assert_eq!(seqs, vec![1, 3]);
}

/// interaction 投影对拍：默认 state 是 pending，第二次事件只改 answeredAt/state 时不得丢原字段。
#[test]
fn interaction_projection_matches_node() {
    if !node_available() {
        eprintln!("skip: node 不可用");
        return;
    }
    let dir = temp_dir("interaction-parity");
    run_node(
        &dir,
        r#"
journal.appendEvent({ kind: "interaction", sessionId: "s_1", payload: { requestId: "req_1", turnId: "t_1", kind: "approval", prompt: "run tests?" }, ts: "2026-12-06T00:00:00.000Z" });
journal.appendEvent({ kind: "interaction", sessionId: "s_1", payload: { requestId: "req_1", state: "answered", answeredAt: "2026-12-06T00:00:05.000Z" }, ts: "2026-12-06T00:00:05.000Z" });
console.log(JSON.stringify(journal.getInteraction("req_1")));
"#,
    );

    let mut journal = Journal::open(&dir).expect("open journal");
    journal.rebuild_projection().expect("rebuild projection");
    let rust = journal
        .interaction_json("req_1")
        .expect("interaction json")
        .expect("interaction exists");

    let node: serde_json::Value = {
        let journal_url = repo_root().join("platform/core/journal.mjs");
        let body = format!(
            "import {{ Journal }} from {journal_url:?};\n\
             const journal = new Journal({{ dataDir: {data_dir:?} }});\n\
             journal.open();\n\
             console.log(JSON.stringify(journal.getInteraction(\"req_1\")));\n\
             journal.close();\n",
            journal_url = path_to_file_url(&journal_url),
            data_dir = dir.to_string_lossy(),
        );
        let output = Command::new("node")
            .args(["--input-type=module", "-e", &body])
            .output()
            .expect("run node");
        assert!(
            output.status.success(),
            "node failed: {}",
            String::from_utf8_lossy(&output.stderr)
        );
        serde_json::from_str(String::from_utf8_lossy(&output.stdout).trim()).expect("node json")
    };

    for key in [
        "id",
        "sessionId",
        "state",
        "turnId",
        "kind",
        "prompt",
        "answeredAt",
        "createdAt",
    ] {
        assert_eq!(rust[key], node[key], "interaction.{key}");
    }
}

/// artifact / notification 投影对拍。
#[test]
fn artifact_and_notification_projections_match_node() {
    if !node_available() {
        eprintln!("skip: node 不可用");
        return;
    }
    let dir = temp_dir("artifact-notification-parity");
    run_node(
        &dir,
        r#"
const fixed = "2026-12-06T00:00:00.000Z";
journal.appendEvent({ kind: "artifact", sessionId: "s_1", payload: { artifactId: "a_1", sha256: "deadbeef", name: "log.txt" }, ts: fixed });
journal.appendEvent({ kind: "notification", sessionId: "s_1", payload: { notificationId: "n_1", title: "done", type: "turn", level: "info" }, ts: fixed });
const all = journal.listNotifications({ limit: 10 });
console.log(JSON.stringify({ artifact: journal.getArtifact("a_1"), notification: all.find((n) => n.id === "n_1") }));
"#,
    );

    let mut journal = Journal::open(&dir).expect("open journal");
    journal.rebuild_projection().expect("rebuild projection");

    let node: serde_json::Value = {
        let journal_url = repo_root().join("platform/core/journal.mjs");
        let body = format!(
            "import {{ Journal }} from {journal_url:?};\n\
             const journal = new Journal({{ dataDir: {data_dir:?} }});\n\
             journal.open();\n\
             const all = journal.listNotifications({{ limit: 10 }});\n\
             console.log(JSON.stringify({{ artifact: journal.getArtifact(\"a_1\"), notification: all.find((n) => n.id === \"n_1\") }}));\n\
             journal.close();\n",
            journal_url = path_to_file_url(&journal_url),
            data_dir = dir.to_string_lossy(),
        );
        let output = Command::new("node")
            .args(["--input-type=module", "-e", &body])
            .output()
            .expect("run node");
        assert!(
            output.status.success(),
            "node failed: {}",
            String::from_utf8_lossy(&output.stderr)
        );
        serde_json::from_str(String::from_utf8_lossy(&output.stdout).trim()).expect("node json")
    };

    let rust_artifact = journal
        .object_json("artifact", "a_1")
        .expect("artifact json")
        .expect("artifact exists");
    let rust_notification = journal
        .object_json("notification", "n_1")
        .expect("notification json")
        .expect("notification exists");

    for key in ["id", "sessionId", "sha256", "name"] {
        assert_eq!(rust_artifact[key], node["artifact"][key], "artifact.{key}");
    }
    for key in [
        "id",
        "sessionId",
        "type",
        "title",
        "level",
        "read",
        "createdAt",
    ] {
        assert_eq!(
            rust_notification[key], node["notification"][key],
            "notification.{key}"
        );
    }
}

/// 重放校验对拍：同一个库，Node `verifyReplay()` 与 Rust `verify_replay()` 结论一致。
#[test]
fn replay_verification_matches_node() {
    if !node_available() {
        eprintln!("skip: node 不可用");
        return;
    }
    let dir = temp_dir("verify-parity");
    let node_report = {
        let journal_url = repo_root().join("platform/core/journal.mjs");
        let body = format!(
            "import {{ Journal }} from {journal_url:?};\n\
             const journal = new Journal({{ dataDir: {data_dir:?} }});\n\
             journal.open();\n\
             journal.appendEvent({{ kind: \"session\", sessionId: \"s_1\", ts: \"2026-12-06T00:00:00.000Z\" }});\n\
             journal.appendEvent({{ kind: \"turn\", sessionId: \"s_1\", payload: {{ turnId: \"t_1\", state: \"started\" }}, ts: \"2026-12-06T00:00:01.000Z\" }});\n\
             const report = journal.verifyReplay();\n\
             console.log(JSON.stringify({{ ok: report.ok, replayed: report.replayed }}));\n\
             journal.close();\n",
            journal_url = path_to_file_url(&journal_url),
            data_dir = dir.to_string_lossy(),
        );
        let output = Command::new("node")
            .args(["--input-type=module", "-e", &body])
            .output()
            .expect("run node");
        assert!(
            output.status.success(),
            "node failed: {}",
            String::from_utf8_lossy(&output.stderr)
        );
        serde_json::from_str::<serde_json::Value>(String::from_utf8_lossy(&output.stdout).trim())
            .expect("node json")
    };

    let mut journal = Journal::open(&dir).expect("open journal");
    let rust_report = journal.verify_replay().expect("verify");
    assert_eq!(json!(rust_report.ok), node_report["ok"]);
    assert_eq!(json!(rust_report.replayed), node_report["replayed"]);
}

/// 断点续传判定对拍：四种情形下 Node `checkResume` 与 Rust `check_resume` 的 mode/reason 必须一致。
#[test]
fn resume_decisions_match_node() {
    if !node_available() {
        eprintln!("skip: node 不可用");
        return;
    }
    let dir = temp_dir("resume-parity");
    run_node(
        &dir,
        r#"
for (let i = 1; i <= 3; i += 1) {
  journal.appendEvent({ kind: "session", sessionId: "s_1", ts: `2026-12-06T00:00:0${i}.000Z` });
}
"#,
    );

    let node_script = r#"
const cases = [3, 1, 9].map((fromSeq) => {
  const decision = journal.checkResume(fromSeq);
  return { fromSeq, mode: decision.mode, reason: decision.reason };
});
console.log(JSON.stringify(cases));
"#;
    let journal_url = repo_root().join("platform/core/journal.mjs");
    let body = format!(
        "import {{ Journal }} from {journal_url:?};\n\
         const journal = new Journal({{ dataDir: {data_dir:?} }});\n\
         journal.open();\n\
         {node_script}\n\
         journal.close();\n",
        journal_url = path_to_file_url(&journal_url),
        data_dir = dir.to_string_lossy(),
    );
    let output = Command::new("node")
        .args(["--input-type=module", "-e", &body])
        .output()
        .expect("run node");
    assert!(
        output.status.success(),
        "node failed: {}",
        String::from_utf8_lossy(&output.stderr)
    );
    let node_cases: Vec<serde_json::Value> =
        serde_json::from_str(String::from_utf8_lossy(&output.stdout).trim()).expect("node json");

    let journal = Journal::open(&dir).expect("open journal");
    for case in &node_cases {
        let from_seq = case["fromSeq"].as_i64().expect("fromSeq");
        let decision = journal.check_resume(from_seq, None).expect("check resume");
        let mode = if decision.needs_snapshot() {
            "snapshot"
        } else {
            "replay"
        };
        assert_eq!(json!(mode), case["mode"], "mode for fromSeq={from_seq}");
        assert_eq!(
            json!(decision.reason().as_str()),
            case["reason"],
            "reason for fromSeq={from_seq}"
        );
    }
}

/// RPC 契约对拍：同一批请求分别喂给 Node `createRpcServer` 与 Rust `rpc::handle`，
/// 逐项比对 result.type/reason/gap 或 error.code。
///
/// 这里检查信封及游标；重连快照内容另由 `reconnect_snapshots_match_node` 逐字段对拍。
#[test]
fn rpc_dispatch_matches_node() {
    if !node_available() {
        eprintln!("skip: node 不可用");
        return;
    }
    let dir = temp_dir("rpc-parity");
    let mut journal = Journal::open(&dir).expect("open journal");
    for index in 1..=3 {
        journal
            .append(NewEvent::new(
                &format!("evt_{index}"),
                "session",
                Some("s_1"),
                "2026-12-06T00:00:00.000Z",
                json!({ "state": "idle" }),
            ))
            .expect("append");
    }
    drop(journal);

    // Node 侧：用真实 server 处理同一批请求。
    let server_url = repo_root().join("platform/core/server.mjs");
    let journal_url = repo_root().join("platform/core/journal.mjs");
    let body = format!(
        r#"
import {{ Journal }} from {journal_url:?};
import {{ createRpcServer }} from {server_url:?};
const journal = new Journal({{ dataDir: {data_dir:?} }});
journal.open();
// 本组请求不挂接外设，Node makeSnapshot 读到空列表。
const server = createRpcServer({{
  journal,
  notifications: {{ list: () => [] }},
  terminal: {{ list: () => [], read: () => ({{ chunks: [], truncated: false }}) }},
  artifacts: {{ list: () => [] }},
  receipts: {{ countByState: () => ({{ accepted: 0, dispatched: 0, succeeded: 0, failed: 0, expired: 0, superseded: 0, unknown: 0 }}) }},
}});
const requests = [
  {{ jsonrpc: "2.0", id: 1, method: "core.hello", params: {{ protocolVersion: 1 }} }},
  {{ jsonrpc: "2.0", id: 2, method: "core.hello", params: {{ protocolVersion: 99 }} }},
  {{ jsonrpc: "2.0", id: 3, method: "core.resume", params: {{ fromSeq: 1 }} }},
  {{ jsonrpc: "2.0", id: 4, method: "core.resume", params: {{ fromSeq: 9 }} }},
  {{ jsonrpc: "2.0", id: 5, method: "core.nope" }},
  {{ jsonrpc: "2.0", id: 6, method: "core.resume", params: {{ fromSeq: -1 }} }},
  {{ jsonrpc: "2.0", id: 7, method: "core.subscribe", params: {{}} }},
  {{ jsonrpc: "2.0", id: 8, method: "core.diagnostics" }},
];
const out = [];
for (const request of requests) {{
  const response = await server.handleRpc(request);
  out.push({{
    id: request.id,
    code: response?.error?.code ?? null,
    type: response?.result?.type ?? null,
    reason: response?.result?.reason ?? null,
    gap: response?.result?.gap ?? null,
    latestSeq: response?.result?.latestSeq ?? null,
    nextSeq: response?.result?.nextSeq ?? null,
    hasMore: response?.result?.hasMore ?? null,
    eventCount: Array.isArray(response?.result?.events) ? response.result.events.length : null,
    subscribed: response?.result?.subscribed ?? null,
    protocolVersion2: response?.result?.protocolVersion ?? null,
    schemaVersion: response?.result?.schemaVersion ?? null,
    diagnosticsSeq: response?.result?.seq ?? null,
    eventsCount: response?.result?.counts?.events ?? null,
    protocolVersion: response?.result?.protocolVersion ?? null,
  }});
}}
console.log(JSON.stringify(out));
journal.close();
"#,
        journal_url = path_to_file_url(&journal_url),
        server_url = path_to_file_url(&server_url),
        data_dir = dir.to_string_lossy(),
    );
    let output = Command::new("node")
        .args(["--input-type=module", "-e", &body])
        .output()
        .expect("run node");
    assert!(
        output.status.success(),
        "node failed: {}",
        String::from_utf8_lossy(&output.stderr)
    );
    let node_rows: Vec<serde_json::Value> =
        serde_json::from_str(String::from_utf8_lossy(&output.stdout).trim()).expect("node json");

    let journal = Journal::open(&dir).expect("reopen journal");
    let requests = [
        json!({ "jsonrpc": "2.0", "id": 1, "method": "core.hello", "params": { "protocolVersion": 1 } }),
        json!({ "jsonrpc": "2.0", "id": 2, "method": "core.hello", "params": { "protocolVersion": 99 } }),
        json!({ "jsonrpc": "2.0", "id": 3, "method": "core.resume", "params": { "fromSeq": 1 } }),
        json!({ "jsonrpc": "2.0", "id": 4, "method": "core.resume", "params": { "fromSeq": 9 } }),
        json!({ "jsonrpc": "2.0", "id": 5, "method": "core.nope" }),
        json!({ "jsonrpc": "2.0", "id": 6, "method": "core.resume", "params": { "fromSeq": -1 } }),
        json!({ "jsonrpc": "2.0", "id": 7, "method": "core.subscribe", "params": {} }),
        json!({ "jsonrpc": "2.0", "id": 8, "method": "core.diagnostics" }),
    ];

    for (request, node_row) in requests.iter().zip(node_rows.iter()) {
        let response = core_journal::rpc::handle(&journal, request).expect("response");
        let code = response
            .get("error")
            .and_then(|error| error.get("code"))
            .cloned()
            .unwrap_or(Value::Null);
        assert_eq!(code, node_row["code"], "error.code for {request}");
        let result = response.get("result").cloned().unwrap_or(Value::Null);
        for key in [
            "type",
            "reason",
            "gap",
            "protocolVersion",
            "latestSeq",
            "nextSeq",
            "hasMore",
            "subscribed",
            "schemaVersion",
        ] {
            let rust_value = result.get(key).cloned().unwrap_or(Value::Null);
            assert_eq!(rust_value, node_row[key], "result.{key} for {request}");
        }
        // diagnostics 的 counts.events 是嵌套字段，单独取出来比。
        if request["method"] == json!("core.diagnostics") {
            let rust_events = result
                .get("counts")
                .and_then(|counts| counts.get("events"))
                .cloned()
                .unwrap_or(Value::Null);
            assert_eq!(
                rust_events, node_row["eventsCount"],
                "counts.events for {request}"
            );
        }
        // events 数组不逐字比对（Node 侧元素字段更多），只比条数。
        let rust_event_count = result
            .get("events")
            .and_then(Value::as_array)
            .map(|events| json!(events.len()))
            .unwrap_or(Value::Null);
        assert_eq!(
            rust_event_count, node_row["eventCount"],
            "result.events.length for {request}"
        );
    }
}

/// S2-0203 / CORE-003：重连不能只返回游标；同一份持久日志在两端必须能重建相同的客户端基线。
#[test]
fn reconnect_snapshots_match_node() {
    if !node_available() {
        eprintln!("skip: node 不可用");
        return;
    }
    let dir = temp_dir("reconnect");
    let requests = json!([
        { "id": 1, "jsonrpc": "2.0", "method": "core.resume", "params": { "fromSeq": 99 } },
        { "id": 2, "jsonrpc": "2.0", "method": "core.subscribe", "params": { "limit": 1 } },
        { "id": 3, "jsonrpc": "2.0", "method": "core.subscribe", "params": { "sessionId": "s_1", "fromSeq": 99 } },
        { "id": 4, "jsonrpc": "2.0", "method": "core.resume", "params": { "sessionId": "s_1", "fromSeq": 99 } },
        { "id": 5, "jsonrpc": "2.0", "method": "core.snapshot", "params": { "sessionId": "s_1" } },
        { "id": 6, "jsonrpc": "2.0", "method": "core.resume", "params": { "sessionId": "s_1", "fromSeq": 1, "limit": 2 } },
        { "id": 7, "jsonrpc": "2.0", "method": "core.subscribe", "params": { "fromSeq": 1, "limit": 2 } },
        { "id": 8, "jsonrpc": "2.0", "method": "core.subscribe", "params": { "sessionId": "s_1", "fromSeq": 0 } },
        { "id": 9, "jsonrpc": "2.0", "method": "core.resume", "params": { "sessionId": "s_1", "fromSeq": 0 } }
    ]);
    let script = format!(
        r#"
import {{ Journal }} from {journal_url:?};
import {{ createRpcServer }} from {server_url:?};
const journal = new Journal({{ dataDir: {data_dir:?} }});
journal.open();
const add = (sessionId, kind, payload) => journal.appendEvent({{ sessionId, kind, payload }});
add("s_1", "session", {{ session: {{ id: "s_1", model: "test", nodeId: "dev_1" }} }});
add("s_1", "turn", {{ turn: {{ id: "t_1", sessionId: "s_1", state: "running" }} }});
add("s_1", "run", {{ run: {{ id: "r_1", sessionId: "s_1", state: "running" }} }});
add("s_1", "message", {{ message: {{ id: "msg_1", sessionId: "s_1", text: "partial" }} }});
add("s_2", "message", {{ message: {{ id: "msg_2", sessionId: "s_2", text: "other" }} }});
add("s_1", "interaction", {{ request: {{ id: "req_1", sessionId: "s_1", prompt: "approve?", source: {{ subagentName: "helper", origin: "subagent" }} }} }});
add("s_1", "message", {{ message: {{ id: "msg_1", sessionId: "s_1", text: "final", order: 42 }} }});
add("s_2", "interaction", {{ request: {{ id: "req_2", sessionId: "s_2", kind: "question", prompt: "which?" }} }});
add("s_2", "interaction", {{ request: {{ id: "req_2", sessionId: "s_2", kind: "question", state: "answered", answer: "ok" }} }});
const server = createRpcServer({{
  journal, notifications: {{ list: () => [] }}, terminal: {{ list: () => [] }}, artifacts: {{ list: () => [] }},
}});
const out = [];
for (const request of {requests}) {{
  const response = await server.handleRpc(request);
  if (response.error) throw new Error(JSON.stringify(response.error));
  if (response.result.snapshot) delete response.result.snapshot.generatedAt;
  out.push(response.result);
}}
journal.close();
console.log(JSON.stringify(out));
"#,
        journal_url = path_to_file_url(&repo_root().join("platform/core/journal.mjs")),
        server_url = path_to_file_url(&repo_root().join("platform/core/server.mjs")),
        data_dir = dir.to_string_lossy(),
    );
    let output = Command::new("node")
        .args(["--input-type=module", "-e", &script])
        .output()
        .expect("run node");
    assert!(
        output.status.success(),
        "{}",
        String::from_utf8_lossy(&output.stderr)
    );
    let expected: Vec<Value> = serde_json::from_slice(&output.stdout).expect("node json");
    let journal = Journal::open(&dir).expect("reopen");
    let requests = requests.as_array().unwrap();
    assert_eq!(expected.len(), requests.len());
    for (request, expected) in requests.iter().zip(expected) {
        let mut response = core_journal::rpc::handle(&journal, request).expect("response");
        let result = &mut response["result"];
        if let Some(snapshot) = result.get_mut("snapshot").and_then(Value::as_object_mut) {
            assert!(snapshot.remove("generatedAt").unwrap().is_string());
        }
        assert_eq!(*result, expected, "RPC result for {request}");
    }
}

/// 收据生命周期对拍：Node 的 ReceiptStore 与 Rust 的 receipts 模块在同一库上
/// 走完整条 accepted → dispatched → succeeded，对外形状逐字段一致。
#[test]
fn receipt_lifecycle_matches_node() {
    if !node_available() {
        eprintln!("skip: node 不可用");
        return;
    }
    let dir = temp_dir("receipt-lifecycle");
    let receipts_url = repo_root().join("platform/core/receipts.mjs");

    // Node 受理并 dispatch，然后把它的收据形状打出来。
    // 注意：body 里不能再写 import（ESM 会把 import 提到顶部，反而先于 journal 定义执行），
    // 所以这里整段脚本自带 ReceiptStore 的 import。
    let receipts_url = path_to_file_url(&receipts_url);
    let journal_url = path_to_file_url(&repo_root().join("platform/core/journal.mjs"));
    let script = format!(
        "import {{ Journal }} from {journal_url:?};\n\
         import {{ ReceiptStore }} from {receipts_url:?};\n\
         const journal = new Journal({{ dataDir: {data_dir:?} }});\n\
         journal.open();\n\
         const store = new ReceiptStore({{ journal }});\n\
         store.accept({{ id: \"cmd_1\", kind: \"turn.send\", source: \"android\", target: {{ nodeId: \"n1\" }}, payload: {{ text: \"hi\" }} }});\n\
         store.dispatch(\"cmd_1\");\n\
         const before = store.get(\"cmd_1\");\n\
         if (before.state !== \"dispatched\") throw new Error(`expected dispatched, got ${{before.state}}`);\n\
         journal.close();\n\
         console.log(\"ok\");\n",
        journal_url = journal_url,
        receipts_url = receipts_url,
        data_dir = dir.to_string_lossy(),
    );
    let output = Command::new("node")
        .args(["--input-type=module", "-e", &script])
        .output()
        .expect("run node");
    assert!(
        output.status.success(),
        "node failed: {}",
        String::from_utf8_lossy(&output.stderr)
    );

    let journal = Journal::open(&dir).expect("open journal");
    let rust_dispatched = journal
        .dispatch_command("cmd_1", "2026-12-06T00:00:05.000Z")
        .expect("rust sees dispatched");
    assert_eq!(rust_dispatched.state, "dispatched");

    // Rust 结算，Node 再读回，状态与终态标记必须一致。
    let settled = journal
        .settle_command(
            "cmd_1",
            "succeeded",
            json!({ "ok": true }),
            Value::Null,
            "2026-12-06T00:00:07.000Z",
        )
        .expect("rust settles");
    assert_eq!(settled.state, "succeeded");
    let rust_json = settled.to_json();
    drop(journal);

    let node_after = {
        let script = format!(
            "import {{ Journal }} from {journal_url:?};\n\
             import {{ ReceiptStore }} from {receipts_url:?};\n\
             const journal = new Journal({{ dataDir: {data_dir:?} }});\n\
             journal.open();\n\
             const store = new ReceiptStore({{ journal }});\n\
             const receipt = store.get(\"cmd_1\");\n\
             if (receipt.state !== \"succeeded\") throw new Error(`expected succeeded, got ${{receipt.state}}`);\n\
             if (receipt.terminal !== true) throw new Error(\"terminal must be true\");\n\
             if (receipt.result?.ok !== true) throw new Error(\"result lost\");\n\
             journal.close();\n\
             console.log(JSON.stringify(receipt));\n",
            journal_url = journal_url,
            receipts_url = receipts_url,
            data_dir = dir.to_string_lossy(),
        );
        let output = Command::new("node")
            .args(["--input-type=module", "-e", &script])
            .output()
            .expect("run node");
        assert!(
            output.status.success(),
            "node failed: {}",
            String::from_utf8_lossy(&output.stderr)
        );
        serde_json::from_str::<Value>(String::from_utf8_lossy(&output.stdout).trim())
            .expect("node json")
    };

    for key in [
        "commandId",
        "kind",
        "source",
        "state",
        "terminal",
        "attempts",
        "createdAt",
        "expiresAt",
        "settledAt",
    ] {
        assert_eq!(rust_json[key], node_after[key], "receipt.{key}");
    }
    assert_eq!(rust_json["result"]["ok"], node_after["result"]["ok"]);
    assert_eq!(
        rust_json["receipt"]["state"],
        node_after["receipt"]["state"]
    );
    assert_eq!(rust_json["receipt"]["at"], node_after["receipt"]["at"]);
}

/// 会话列表与快照对拍：Node `listSessions`/`snapshot` 与 Rust 同形。
#[test]
fn snapshot_and_session_list_match_node() {
    if !node_available() {
        eprintln!("skip: node 不可用");
        return;
    }
    let dir = temp_dir("snapshot-parity");
    let journal_url = path_to_file_url(&repo_root().join("platform/core/journal.mjs"));
    let script = format!(
        "import {{ Journal }} from {journal_url:?};\n\
         const journal = new Journal({{ dataDir: {data_dir:?} }});\n\
         journal.open();\n\
         journal.upsertSession({{ id: \"s_1\", nodeId: \"n1\", state: \"idle\", model: \"m\" }});\n\
         journal.appendEvent({{ kind: \"session\", sessionId: \"s_1\", ts: \"2026-12-06T00:00:01.000Z\" }});\n\
         journal.upsertSession({{ id: \"s_2\", nodeId: \"n2\", state: \"running\" }});\n\
         const snapshot = journal.snapshot();\n\
         journal.close();\n\
         console.log(JSON.stringify({{ snapshot, sessions: snapshot.sessions }}));\n",
        journal_url = journal_url,
        data_dir = dir.to_string_lossy(),
    );
    let output = Command::new("node")
        .args(["--input-type=module", "-e", &script])
        .output()
        .expect("run node");
    assert!(
        output.status.success(),
        "node failed: {}",
        String::from_utf8_lossy(&output.stderr)
    );
    let node: Value =
        serde_json::from_str(String::from_utf8_lossy(&output.stdout).trim()).expect("node json");

    let journal = Journal::open(&dir).expect("open journal");
    let rust_sessions = journal.list_sessions(200).expect("list sessions");
    let node_sessions = node["sessions"].as_array().expect("node sessions").clone();
    assert_eq!(rust_sessions.len(), node_sessions.len(), "session count");

    // 顺序也要一致（updated_at DESC, session_id ASC）。
    for (rust, node) in rust_sessions.iter().zip(node_sessions.iter()) {
        for key in ["id", "nodeId", "state", "lastSeq"] {
            assert_eq!(rust[key], node[key], "session.{key}");
        }
    }

    let snapshot = core_journal::rpc::snapshot(&journal, "2026-12-06T00:00:00.000Z", 200, None)
        .expect("snapshot");
    assert_eq!(snapshot["version"], node["snapshot"]["version"]);
    // Node 的 seq 是 latestSeq；Rust 用 last_seq 表值，两者必须相同。
    assert_eq!(snapshot["seq"], node["snapshot"]["seq"]);
}

/// 传输层对拍：把同一段 NDJSON（含空行、通知、坏 JSON）喂给 Node `runStdioCore`
/// 与 Rust `stdio::serve`，逐行比对响应。
#[test]
fn stdio_transport_matches_node() {
    if !node_available() {
        eprintln!("skip: node 不可用");
        return;
    }
    let dir = temp_dir("stdio-parity");
    let journal = Journal::open(&dir).expect("open journal");
    drop(journal);

    let input = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"core.hello\",\"params\":{\"protocolVersion\":1}}\n\
                 \n\
                 {\"jsonrpc\":\"2.0\",\"method\":\"core.hello\"}\n\
                 not json\n\
                 {\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"core.diagnostics\"}\n";

    // Node 侧：runStdioCore 从 stdin 读、往 stdout 写。
    let index_url = path_to_file_url(&repo_root().join("platform/core/index.mjs"));
    let script = format!(
        "import {{ runStdioCore }} from {index_url:?};\n\
         await runStdioCore({{ dataDir: {data_dir:?} }});\n",
        index_url = index_url,
        data_dir = dir.to_string_lossy(),
    );
    let mut child = Command::new("node")
        .args(["--input-type=module", "-e", &script])
        .stdin(std::process::Stdio::piped())
        .stdout(std::process::Stdio::piped())
        .stderr(std::process::Stdio::piped())
        .spawn()
        .expect("spawn node");
    {
        use std::io::Write as _;
        let stdin = child.stdin.as_mut().expect("stdin");
        stdin.write_all(input.as_bytes()).expect("write input");
    }
    // 关掉 stdin，Node 会在 close 时收尾退出。
    drop(child.stdin.take());
    let output = child.wait_with_output().expect("wait node");
    assert!(
        output.status.success(),
        "node failed: {}",
        String::from_utf8_lossy(&output.stderr)
    );
    let node_lines: Vec<Value> = String::from_utf8_lossy(&output.stdout)
        .lines()
        .filter(|line| !line.trim().is_empty())
        .map(|line| serde_json::from_str(line).expect("node line json"))
        .collect();

    let journal = Journal::open(&dir).expect("reopen journal");
    let mut rust_output = Vec::new();
    core_journal::stdio::serve(&journal, &mut std::io::Cursor::new(input), &mut rust_output)
        .expect("serve");
    let rust_lines: Vec<Value> = String::from_utf8(rust_output)
        .expect("utf8")
        .lines()
        .map(|line| serde_json::from_str(line).expect("rust line json"))
        .collect();

    // 通知不产出，所以两边的行数都应当是 4（hello、坏 JSON、diagnostics 共 3 条 + …）；
    // 直接比较条数即可发现「通知被写成了空响应」这类偏差。
    assert_eq!(rust_lines.len(), node_lines.len(), "response line count");

    for (index, (rust, node)) in rust_lines.iter().zip(node_lines.iter()).enumerate() {
        assert_eq!(rust["id"], node["id"], "id of response {index}");
        assert_eq!(
            rust["error"]["code"], node["error"]["code"],
            "error.code of response {index}"
        );
    }
}

/// 跨实现单实例：Node 启动核心后，Rust 启动必须被锁挡住（S2-RUST-002）。
#[test]
fn rust_refuses_to_start_while_node_core_runs() {
    if !node_available() {
        eprintln!("skip: node 不可用");
        return;
    }
    let dir = temp_dir("cross-instance");
    let index_url = path_to_file_url(&repo_root().join("platform/core/index.mjs"));
    // Node 启动核心、打印 ready 后等待 stdin 关闭才退出——期间一直持锁。
    let script = format!(
        "import {{ createCore }} from {index_url:?};\n\
         const core = createCore({{ dataDir: {data_dir:?} }});\n\
         console.log(\"ready\");\n\
         process.stdin.resume();\n\
         process.stdin.on(\"end\", async () => {{ await core.close(); process.exit(0); }});\n",
        index_url = index_url,
        data_dir = dir.to_string_lossy(),
    );
    let mut child = Command::new("node")
        .args(["--input-type=module", "-e", &script])
        .stdin(std::process::Stdio::piped())
        .stdout(std::process::Stdio::piped())
        .stderr(std::process::Stdio::piped())
        .spawn()
        .expect("spawn node");
    {
        use std::io::{BufRead, BufReader};
        let stdout = child.stdout.take().expect("stdout");
        let mut reader = BufReader::new(stdout);
        let mut line = String::new();
        reader.read_line(&mut line).expect("read ready");
        assert_eq!(line.trim(), "ready", "node core should announce itself");
    }

    // Node 还活着并持锁：Rust 必须被拒。
    let error = core_journal::runtime::start(&dir, Some(30_000)).expect_err("rust must not start");
    let message = error.to_string();
    assert!(
        message.contains("another core instance"),
        "expected lock conflict, got: {message}"
    );

    // 收尾：关掉 Node 的 stdin 让它退出并释放锁。
    drop(child.stdin.take());
    let output = child.wait_with_output().expect("wait node");
    assert!(output.status.success(), "node exit: {:?}", output.status);

    // Node 正常 close() 会主动释放锁，所以这里应当没有陈旧锁残留：
    // Rust 是干净获取，staleReason 必须为 None。
    // （dead-process 只用于「进程崩溃、锁文件还在」的情形，两者不能混为一谈。）
    assert!(
        core_journal::lock::inspect(&dir)
            .expect("inspect")
            .is_none(),
        "node close() must remove its lock"
    );
    let core =
        core_journal::runtime::start(&dir, Some(30_000)).expect("rust starts after node exits");
    assert!(
        core.stale_reason().is_none(),
        "clean shutdown 不应产生陈旧原因"
    );
}

/// 崩溃恢复对拍：同样的库状态分别交给 Node `recoverCoreSync` 与 Rust `recovery::recover`，
/// 报告计数必须一致。
#[test]
fn crash_recovery_matches_node() {
    if !node_available() {
        eprintln!("skip: node 不可用");
        return;
    }
    let journal_url = path_to_file_url(&repo_root().join("platform/core/journal.mjs"));
    let receipts_url = path_to_file_url(&repo_root().join("platform/core/receipts.mjs"));
    let recovery_url = path_to_file_url(&repo_root().join("platform/core/recovery.mjs"));

    // 两个目录灌入完全相同的初始状态，避免「谁先恢复」互相污染。
    let dirs = [temp_dir("recovery-node"), temp_dir("recovery-rust")];
    for dir in &dirs {
        let setup = format!(
            "import {{ Journal }} from {journal_url:?};\n\
             import {{ ReceiptStore }} from {receipts_url:?};\n\
             const journal = new Journal({{ dataDir: {data_dir:?} }});\n\
             journal.open();\n\
             journal.appendEvent({{ kind: \"session\", sessionId: \"s_1\", ts: \"2026-12-06T00:00:00.000Z\", \
               payload: {{ session: {{ id: \"s_1\", state: \"running\", nodeId: \"n1\" }} }} }});\n\
             journal.appendEvent({{ kind: \"turn\", sessionId: \"s_1\", ts: \"2026-12-06T00:00:01.000Z\", \
               payload: {{ turn: {{ id: \"t_1\", sessionId: \"s_1\", state: \"running\" }} }} }});\n\
             const store = new ReceiptStore({{ journal }});\n\
             store.accept({{ id: \"cmd_sent\", kind: \"turn.send\", source: \"ui\", target: {{ sessionId: \"s_1\" }}, \
               payload: {{}}, createdAt: \"2026-12-06T00:00:00.000Z\", expiresAt: \"2029-01-01T00:00:00.000Z\" }});\n\
             store.dispatch(\"cmd_sent\");\n\
             store.accept({{ id: \"cmd_expired\", kind: \"turn.send\", source: \"ui\", target: {{ sessionId: \"s_1\" }}, \
               payload: {{}}, createdAt: \"2026-12-06T00:00:00.000Z\", expiresAt: \"2029-06-01T00:00:00.000Z\" }});\n\
             journal.close();\n",
            journal_url = journal_url,
            receipts_url = receipts_url,
            data_dir = dir.to_string_lossy(),
        );
        let output = Command::new("node")
            .args(["--input-type=module", "-e", &setup])
            .output()
            .expect("run node setup");
        assert!(
            output.status.success(),
            "node setup failed: {}",
            String::from_utf8_lossy(&output.stderr)
        );
    }

    // Node 侧恢复并打印计数。
    let node_script = format!(
        "import {{ Journal }} from {journal_url:?};\n\
         import {{ ReceiptStore }} from {receipts_url:?};\n\
         import {{ recoverCoreSync }} from {recovery_url:?};\n\
         const journal = new Journal({{ dataDir: {data_dir:?} }});\n\
         journal.open();\n\
         // 必须把同一个 clock 也传给 ReceiptStore：它内部的 now() 决定过期判定，
         // 只给 recoverCoreSync 传 clock 是不够的（两边会拿不同时刻比 expiresAt）。
         const receipts = new ReceiptStore({{ journal, clock: () => new Date(\"2030-01-01T00:00:00.000Z\") }});\n\
         const report = recoverCoreSync({{ journal, receipts, clock: () => new Date(\"2030-01-01T00:00:00.000Z\") }});\n\
         console.log(JSON.stringify(report.counts));\n\
         journal.close();\n",
        journal_url = journal_url,
        receipts_url = receipts_url,
        recovery_url = recovery_url,
        data_dir = dirs[0].to_string_lossy(),
    );
    let output = Command::new("node")
        .args(["--input-type=module", "-e", &node_script])
        .output()
        .expect("run node recovery");
    assert!(
        output.status.success(),
        "node recovery failed: {}",
        String::from_utf8_lossy(&output.stderr)
    );
    let node_counts: Value =
        serde_json::from_str(String::from_utf8_lossy(&output.stdout).trim()).expect("node counts");

    // Rust 侧在同一初始状态的另一份库上恢复。
    let mut journal = Journal::open(&dirs[1]).expect("open rust journal");
    let report = core_journal::recovery::recover(&mut journal, "2030-01-01T00:00:00.000Z", 200)
        .expect("recover");
    let rust_counts = report.counts();

    for key in [
        "commandsUnknown",
        "commandsExpired",
        "turnsUnknown",
        "runsUnknown",
        "sessionsUpdated",
        "replayOk",
    ] {
        assert_eq!(
            rust_counts[key], node_counts[key],
            "report.counts.{key}\nrust={rust_counts}\nnode={node_counts}"
        );
    }
    // 时间轴说明：受理时用真实当前时间（2026），所以两条命令都不会在受理阶段过期；
    // 恢复时钟设到 2030，于是 cmd_expired 在「停机期间」过期，cmd_sent 是已发出未落结果。
    // 具体到这一份数据：一条已发出、一条停机期间过期、一个活动回合、一个活动会话。
    assert_eq!(rust_counts["commandsUnknown"], json!(1));
    assert_eq!(rust_counts["commandsExpired"], json!(1));
    assert_eq!(rust_counts["turnsUnknown"], json!(1));
}

/// 重启退避对拍：同一串虚拟时钟下的崩溃序列，Node 与 Rust 的判定必须逐项一致。
#[test]
fn restart_backoff_matches_node() {
    if !node_available() {
        eprintln!("skip: node 不可用");
        return;
    }
    let recovery_url = path_to_file_url(&repo_root().join("platform/core/recovery.mjs"));
    let script = format!(
        "import {{ createRestartPolicy, createRestartController }} from {recovery_url:?};\n\
         const policy = createRestartPolicy({{ baseMs: 250, maxMs: 30000, maxAttempts: 3, stableAfterMs: 60000 }});\n\
         let current = 0;\n\
         const controller = createRestartController({{ policy, clock: () => new Date(current) }});\n\
         const steps = [\n\
           {{ at: 0, start: true }},\n\
           {{ at: 1000, reason: \"crash\" }},\n\
           {{ at: 2000, reason: \"crash\" }},\n\
           {{ at: 3000, reason: \"crash\" }},\n\
           {{ at: 4000, reason: \"crash\" }},\n\
           {{ at: 100000, start: true }},\n\
           {{ at: 161000, reason: \"crash\" }},\n\
         ];\n\
         const out = [];\n\
         for (const step of steps) {{\n\
           current = step.at;\n\
           if (step.start) {{ controller.markStarted(); out.push({{ start: true, attempts: controller.attempts }}); }}\n\
           else {{ const d = controller.recordCrash(step.reason); out.push(d); }}\n\
         }}\n\
         console.log(JSON.stringify(out));\n",
        recovery_url = recovery_url,
    );
    let output = Command::new("node")
        .args(["--input-type=module", "-e", &script])
        .output()
        .expect("run node");
    assert!(
        output.status.success(),
        "node failed: {}",
        String::from_utf8_lossy(&output.stderr)
    );
    let node_rows: Vec<Value> =
        serde_json::from_str(String::from_utf8_lossy(&output.stdout).trim()).expect("node json");

    let policy = core_journal::restart::RestartPolicy::new(250, 30_000, 3, 60_000).expect("policy");
    let mut controller = core_journal::restart::RestartController::new(policy);
    let steps: [(u64, Option<&str>); 7] = [
        (0, None), // markStarted
        (1_000, Some("crash")),
        (2_000, Some("crash")),
        (3_000, Some("crash")),
        (4_000, Some("crash")),
        (100_000, None), // markStarted again
        (161_000, Some("crash")),
    ];

    assert_eq!(steps.len(), node_rows.len(), "step count");
    for (index, (at, reason)) in steps.iter().enumerate() {
        let node_row = &node_rows[index];
        match reason {
            None => {
                controller.mark_started(*at);
                assert_eq!(
                    json!(controller.attempts()),
                    node_row["attempts"],
                    "attempts after markStarted at {at}"
                );
            }
            Some(reason) => {
                let decision = controller.record_crash(*at, reason);
                assert_eq!(
                    json!(decision.give_up),
                    node_row["giveUp"],
                    "giveUp at {at}"
                );
                assert_eq!(
                    json!(decision.delay_ms),
                    node_row["delayMs"],
                    "delayMs at {at}"
                );
                assert_eq!(
                    json!(decision.attempt),
                    node_row["attempt"],
                    "attempt at {at}"
                );
            }
        }
    }
}

/// 工作区路径规则对拍：同一批输入分别交给 Node `normalizeWorkspacePath`/`isPathInside`
/// 与 Rust 实现，结果必须逐项一致（路径折叠规则最容易写得「看着对」）。
#[test]
fn workspace_paths_match_node() {
    if !node_available() {
        eprintln!("skip: node 不可用");
        return;
    }
    let workspace_url = path_to_file_url(&repo_root().join("platform/core/workspace.mjs"));
    let cases = [
        "/srv/app",
        "/srv//app/./sub/",
        "/srv/app/../..",
        "/srv/app/../other",
        "/",
        "C:\\work",
        "c:/work/sub/",
        "c:\\",
        "\\\\host\\share\\dir\\..",
    ];
    let script = format!(
        "import {{ normalizeWorkspacePath, isPathInside }} from {workspace_url:?};\n\
         const cases = {cases:?};\n\
         const out = cases.map((path) => {{\n\
           const platform = /^[a-zA-Z]:[\\\\/]|^\\\\\\\\/.test(path) ? \"win32\" : \"linux\";\n\
           let normalized = null, error = null;\n\
           try {{ normalized = normalizeWorkspacePath(path, {{ platform }}); }} catch (e) {{ error = e.code ?? \"ERROR\"; }}\n\
           return {{ path, normalized, error }};\n\
         }});\n\
         const inside = [\n\
           [\"/a/b\", \"/a/bc\"], [\"/a/b\", \"/a/b/c\"], [\"/a/b\", \"/a/b\"], [\"/a/b\", \"/a\"],\n\
           [\"C:\\\\\\\\a\", \"C:\\\\\\\\a\\\\\\\\b\"], [\"C:\\\\\\\\a\", \"C:\\\\\\\\ab\"],\n\
         ].map(([root, target]) => isPathInside(root, target, {{ platform: root.includes(\":\") ? \"win32\" : \"linux\" }}));\n\
         console.log(JSON.stringify({{ out, inside }}));\n",
        workspace_url = workspace_url,
        cases = cases,
    );
    let output = Command::new("node")
        .args(["--input-type=module", "-e", &script])
        .output()
        .expect("run node");
    assert!(
        output.status.success(),
        "node failed: {}",
        String::from_utf8_lossy(&output.stderr)
    );
    let node: Value =
        serde_json::from_str(String::from_utf8_lossy(&output.stdout).trim()).expect("node json");

    for (index, case) in cases.iter().enumerate() {
        let windows =
            case.starts_with('\\') || (case.as_bytes().len() >= 2 && case.as_bytes()[1] == b':');
        let rust = core_journal::workspace::normalize_workspace_path(case, windows);
        let node_row = &node["out"][index];
        match rust {
            Ok(normalized) => {
                assert_eq!(
                    json!(normalized),
                    node_row["normalized"],
                    "normalize({case}) 与 Node 不一致"
                );
                assert!(
                    node_row["error"].is_null(),
                    "Node 报了错而 Rust 没有：{case}"
                );
            }
            Err(error) => {
                assert!(
                    !node_row["error"].is_null(),
                    "Rust 拒绝了 {case}（{error}）但 Node 接受了：{}",
                    node_row["normalized"]
                );
            }
        }
    }

    let inside_cases: [(&str, &str, bool); 6] = [
        ("/a/b", "/a/bc", false),
        ("/a/b", "/a/b/c", true),
        ("/a/b", "/a/b", true),
        ("/a/b", "/a", false),
        ("C:\\a", "C:\\a\\b", true),
        ("C:\\a", "C:\\ab", false),
    ];
    for (index, (root, target, _)) in inside_cases.iter().enumerate() {
        let rust = core_journal::workspace::is_path_inside(root, target, root.contains(':'))
            .expect("inside check");
        assert_eq!(
            json!(rust),
            node["inside"][index],
            "isPathInside({root}, {target})"
        );
    }
}

/// 成果存储对拍：Node 写、Rust 读，再 Rust 写、Node 读。
///
/// 两端共用同一个数据目录，所以 blob 路径、index.json 布局、分块数、续传元数据
/// 必须完全一致——否则切换实现后客户端会看到「成果还在但内容拿不到」。
#[test]
fn artifact_store_is_shared_with_node() {
    if !node_available() {
        eprintln!("skip: node 不可用");
        return;
    }
    let dir = temp_dir("artifact-parity");
    let artifacts_url = path_to_file_url(&repo_root().join("platform/core/artifacts.mjs"));
    let chunk_size = 256u64;
    let data: Vec<u8> = (0..1000u32).map(|index| (index % 251) as u8).collect();

    // Node 侧写入两条：一条同内容重复（验证去重），一条不同内容。
    let script = format!(
        "import {{ ArtifactStore }} from {artifacts_url:?};\n\
         const store = new ArtifactStore({{ dataDir: {data_dir:?}, chunkSize: {chunk_size} }});\n\
         const data = Buffer.from({data:?});\n\
         const a = store.putBuffer(data, {{ name: \"node-a.bin\", sessionId: \"ses_1\" }});\n\
         const b = store.putBuffer(Buffer.from(\"second\"), {{ name: \"node-b.txt\", sessionId: \"ses_2\" }});\n\
         const c = store.putBuffer(data, {{ name: \"node-c.bin\", sessionId: null }});\n\
         console.log(JSON.stringify({{ a, b, c, resume: store.resumeMetadata(a.id, {{ receivedBytes: 300 }}), stat: store.stat(a.id) }}));\n",
        artifacts_url = artifacts_url,
        data_dir = dir.to_string_lossy(),
        chunk_size = chunk_size,
        data = data,
    );
    let output = Command::new("node")
        .args(["--input-type=module", "-e", &script])
        .output()
        .expect("run node");
    assert!(
        output.status.success(),
        "node failed: {}",
        String::from_utf8_lossy(&output.stderr)
    );
    let node: Value =
        serde_json::from_str(String::from_utf8_lossy(&output.stdout).trim()).expect("node json");

    let mut store = core_journal::artifacts::ArtifactStore::open(&dir, chunk_size).expect("open");
    let id_a = node["a"]["id"].as_str().unwrap().to_string();

    // 1) Rust 必须看到 Node 写的记录与分块信息
    let stat = store.stat(&id_a).expect("stat");
    assert_eq!(stat["sha256"], node["a"]["sha256"], "sha256 必须一致");
    assert_eq!(stat["size"], node["a"]["size"]);
    assert_eq!(stat["chunkCount"], node["a"]["chunkCount"]);
    assert_eq!(stat["blobPath"], node["a"]["blobPath"], "blob 路径必须一致");
    assert_eq!(stat["available"], json!(true));

    // 2) 分块读出必须还原 Node 写入的原文
    let mut joined = Vec::new();
    let chunk_count = stat["chunkCount"].as_u64().unwrap();
    for index in 0..chunk_count {
        let chunk = store.read_chunk(&id_a, index).expect("chunk");
        assert_eq!(chunk["sha256"], node["a"]["sha256"]);
        for value in chunk["data"].as_array().expect("bytes") {
            joined.push(value.as_u64().unwrap() as u8);
        }
    }
    assert_eq!(joined, data, "Rust 读出的内容必须与 Node 写入的一致");

    // 3) 续传元数据逐字段一致
    let resume = store.resume_metadata(&id_a, 300).expect("resume");
    for key in [
        "size",
        "chunkSize",
        "chunkCount",
        "receivedBytes",
        "nextChunk",
        "chunkOffset",
        "remainingBytes",
        "complete",
    ] {
        assert_eq!(resume[key], node["resume"][key], "resume.{key}");
    }

    // 4) Node 的同内容去重：两条记录共享一个 blob，Rust 也必须这样看
    let id_c = node["c"]["id"].as_str().unwrap().to_string();
    assert_eq!(node["a"]["sha256"], node["c"]["sha256"]);
    assert_eq!(
        store.get(&id_a).unwrap()["blobPath"],
        store.get(&id_c).unwrap()["blobPath"]
    );
    // 删掉其中一条，共享 blob 必须保留
    assert!(store.remove(&id_a).expect("remove"));
    assert!(
        store.get(&id_c).unwrap()["available"].as_bool().unwrap(),
        "仍有成果引用该 blob，内容不能删"
    );

    // 5) 反向：Rust 写、Node 读
    let opts = core_journal::artifacts::PutOptions {
        name: "rust.txt".to_string(),
        session_id: Some("ses_1".to_string()),
        ..Default::default()
    };
    let rust_record = store
        .put_buffer(b"written by rust", opts, "2026-12-06T00:00:00.000Z", None)
        .expect("put");
    let rust_id = rust_record["id"].as_str().unwrap().to_string();

    let read_back = format!(
        "import {{ ArtifactStore }} from {artifacts_url:?};\n\
         const store = new ArtifactStore({{ dataDir: {data_dir:?}, chunkSize: {chunk_size} }});\n\
         const record = store.get({rust_id:?});\n\
         const chunk = store.readChunk({rust_id:?}, 0);\n\
         const verify = store.verify({rust_id:?});\n\
         const list = store.list({{ sessionId: \"ses_1\" }}).map((r) => r.id);\n\
         const flat = {{ ...chunk, data: Array.from(chunk.data) }};\n\
         console.log(JSON.stringify({{ record, chunk: flat, verify, list }}));\n",
        artifacts_url = artifacts_url,
        data_dir = dir.to_string_lossy(),
        chunk_size = chunk_size,
        rust_id = rust_id,
    );
    let output = Command::new("node")
        .args(["--input-type=module", "-e", &read_back])
        .output()
        .expect("run node read-back");
    assert!(
        output.status.success(),
        "node read-back failed: {}",
        String::from_utf8_lossy(&output.stderr)
    );
    let back: Value =
        serde_json::from_str(String::from_utf8_lossy(&output.stdout).trim()).expect("node json");
    assert_eq!(back["record"]["name"], json!("rust.txt"));
    assert_eq!(back["record"]["sha256"], rust_record["sha256"]);
    assert_eq!(
        back["verify"]["ok"],
        json!(true),
        "Node 校验 Rust 写入的内容必须通过"
    );
    let bytes: Vec<u8> = back["chunk"]["data"]
        .as_array()
        .expect("bytes")
        .iter()
        .map(|value| value.as_u64().unwrap() as u8)
        .collect();
    assert_eq!(
        bytes,
        b"written by rust".to_vec(),
        "Node 读出 Rust 写入的原文"
    );
    assert!(
        back["list"]
            .as_array()
            .unwrap()
            .iter()
            .any(|id| id == &json!(rust_id)),
        "Rust 写入的成果必须出现在 Node 的会话列表里"
    );
}

/// 终端对拍：能力声明、视图字段集合、resize 降级语义、回放不变量。
///
/// 两端各起自己的子进程，输出时序无法逐字节对齐，所以比的是**契约形状与语义**：
/// 字段集合、明确降级（pty=false / resize=unsupported）、回放偏移单调且不越界。
#[test]
fn terminal_contract_matches_node() {
    if !node_available() {
        eprintln!("skip: node 不可用");
        return;
    }
    let terminal_url = path_to_file_url(&repo_root().join("platform/core/terminal.mjs"));
    let script = format!(
        "import {{ TerminalService }} from {terminal_url:?};\n\
         const service = new TerminalService({{ maxBytes: 8, defaultShell: \"/bin/sh\" }});\n\
         const view = service.open({{ cwd: \"/tmp\", command: \"/bin/sh\", args: [\"-c\", \"printf aaaa; sleep 0.05; printf bbbb; sleep 3\"] }});\n\
         await service.waitForOutput(view.id, {{ pattern: \"bbbb\", timeoutMs: 5000 }});\n\
         const resize = service.resize(view.id, 120, 40);\n\
         const read = service.read(view.id, {{ fromOffset: 0 }});\n\
         const detached = service.detach(view.id);\n\
         const caps = service.capabilities();\n\
         await service.shutdownAll();\n\
         console.log(JSON.stringify({{\n\
           caps,\n\
           viewKeys: Object.keys(view).sort(),\n\
           view: {{ pty: view.pty, resize: view.resize, cols: view.cols, rows: view.rows, attached: view.attached, detachCount: view.detachCount, sessionId: view.sessionId }},\n\
           resize: {{ supported: resize.supported, applied: resize.applied, mode: resize.mode, previous: resize.previous, cols: resize.cols, rows: resize.rows }},\n\
           read: {{ truncated: read.truncated, hasMore: read.hasMore, chunkKeys: read.chunks.length ? Object.keys(read.chunks[0]).sort() : [], status: read.status }},\n\
           detached: {{ attached: detached.attached, detachCount: detached.detachCount, status: detached.status }},\n\
         }}));\n",
        terminal_url = terminal_url,
    );
    let output = Command::new("node")
        .args(["--input-type=module", "-e", &script])
        .output()
        .expect("run node");
    assert!(
        output.status.success(),
        "node failed: {}",
        String::from_utf8_lossy(&output.stderr)
    );
    let node: Value =
        serde_json::from_str(String::from_utf8_lossy(&output.stdout).trim()).expect("node json");

    let service =
        core_journal::terminal::TerminalService::new(8, Some("/bin/sh".to_string()), 2_000);
    let options = core_journal::terminal::OpenOptions {
        command: Some("/bin/sh".to_string()),
        args: vec![
            "-c".to_string(),
            // 末尾挂一个短 sleep：进程在 detach 时仍 running，status 才是确定的；
            // 短命进程的 status 是竞态，断言它会让用例随机失败。3 秒足够，
            // 太长会让收尾变慢（sh 收到 TERM 后仍要等子进程）。
            "printf aaaa; sleep 0.05; printf bbbb; sleep 3".to_string(),
        ],
        ..core_journal::terminal::OpenOptions::shell("/tmp")
    };
    let view = service
        .open(options, "2026-12-06T00:00:00.000Z")
        .expect("open");
    let id = view["id"].as_str().unwrap().to_string();
    service
        .wait_for_output(&id, Some("bbbb"), 5_000)
        .expect("wait");
    let resized = service.resize(&id, 120, 40).expect("resize");
    let read = service.read(&id, 0, None).expect("read");
    let detached = service.detach(&id).expect("detach");

    // 1) 能力声明的**语义字段**必须一致：客户端据此决定是否显示「窗口可变」等 UI。
    //    但 `reason` 是各实现对自己环境的说明——Rust 照抄「Node runtime」会变成假话，
    //    所以只要求它非空且点明是 PTY 的缘故。
    let rust_caps = core_journal::terminal::TerminalService::capabilities();
    for key in ["pty", "resize", "replay", "detach"] {
        assert_eq!(rust_caps[key], node["caps"][key], "capabilities.{key}");
    }
    for (label, caps) in [("rust", &rust_caps), ("node", &node["caps"])] {
        let reason = caps["reason"].as_str().unwrap_or_default();
        assert!(!reason.is_empty(), "{label} 必须说明降级原因");
        assert!(
            reason.to_lowercase().contains("pty"),
            "{label} 的降级原因必须点明 PTY"
        );
    }

    // 2) 视图字段集合一致（多一个少一个都会让客户端取不到值）
    let mut rust_keys: Vec<String> = view
        .as_object()
        .expect("view object")
        .keys()
        .cloned()
        .collect();
    rust_keys.sort();
    let node_keys: Vec<String> = node["viewKeys"]
        .as_array()
        .expect("node keys")
        .iter()
        .map(|value| value.as_str().unwrap().to_string())
        .collect();
    assert_eq!(rust_keys, node_keys, "终端视图字段集合必须一致");

    // 3) 明确降级的字段
    for key in ["pty", "resize", "cols", "rows"] {
        assert_eq!(view[key], node["view"][key], "view.{key}");
    }

    // 4) resize 必须承认「没改」：supported=false，且 previous 是原尺寸
    for key in ["supported", "applied", "mode"] {
        assert_eq!(resized[key], node["resize"][key], "resize.{key}");
    }
    assert_eq!(
        resized["previous"], node["resize"]["previous"],
        "resize.previous"
    );

    // 5) 回放不变量：块字段一致、偏移单调、不越界
    let mut rust_chunk_keys: Vec<String> = read["chunks"]
        .as_array()
        .expect("chunks")
        .first()
        .and_then(|chunk| chunk.as_object())
        .map(|object| object.keys().cloned().collect())
        .unwrap_or_default();
    rust_chunk_keys.sort();
    let node_chunk_keys: Vec<String> = node["read"]["chunkKeys"]
        .as_array()
        .expect("node chunk keys")
        .iter()
        .map(|value| value.as_str().unwrap().to_string())
        .collect();
    assert_eq!(rust_chunk_keys, node_chunk_keys, "回放块字段集合必须一致");
    let total = read["totalBytes"].as_u64().unwrap();
    let next = read["nextOffset"].as_u64().unwrap();
    assert!(next <= total, "nextOffset 不能超过 totalBytes");
    assert_eq!(
        read["hasMore"],
        json!(total > next),
        "hasMore 必须与偏移一致"
    );

    // 6) detach 只解除绑定，不杀进程
    assert_eq!(detached["attached"], node["detached"]["attached"]);
    assert_eq!(detached["detachCount"], node["detached"]["detachCount"]);
    assert_eq!(
        detached["status"], node["detached"]["status"],
        "进程仍在跑，两端 detach 后的状态都应是 running"
    );
    assert_eq!(detached["status"], json!("running"));

    service.shutdown_all();
}

/// 扩展 RPC 方法对拍：`core.terminal.list` / `core.terminal.read` /
/// `core.artifact.stat` / `core.artifact.readChunk` 的结果形状。
///
/// 这些方法名在 Node 侧标着 provisional，行为已实现并有测试；两端字段集合必须一致，
/// 否则客户端在 Node 与 Rust 核心之间切换时会取不到字段。
#[test]
fn extended_rpc_shapes_match_node() {
    if !node_available() {
        eprintln!("skip: node 不可用");
        return;
    }
    let server_url = path_to_file_url(&repo_root().join("platform/core/server.mjs"));
    let artifacts_url = path_to_file_url(&repo_root().join("platform/core/artifacts.mjs"));
    let dir = temp_dir("rpc-shapes");

    // Node 侧：起一个真实 RPC server（只需终端/成果相关的 ctx）
    let script = format!(
        "import {{ createRpcServer }} from {server_url:?};\n\
         import {{ ArtifactStore }} from {artifacts_url:?};\n\
         const store = new ArtifactStore({{ dataDir: {data_dir:?}, chunkSize: 8 }});\n\
         const record = store.putBuffer(Buffer.from(\"rpc-artifact-content\"), {{ name: \"a.txt\" }});\n\
         const journal = {{ listSessions: () => [], getObject: () => null, listTurns: () => [], listRuns: () => [], listArtifacts: () => [] }};\n\
         const server = createRpcServer({{\n\
           journal, receipts: {{ countByState: () => ({{}}) }},\n\
           bus: {{ subscribe: () => () => {{}}, publish: () => {{}} }},\n\
           diagnostics: {{ log: () => {{}}, recordError: () => {{}}, snapshot: () => ({{}}) }},\n\
           notifications: {{ list: () => [] }},\n\
           adapters: [],\n\
           terminal: {{ list: () => [], capabilities: () => ({{ pty: false, resize: \"unsupported\", replay: true, detach: true, reason: \"x\" }}), read: () => ({{ chunks: [], nextOffset: 0, totalBytes: 0, truncated: false, droppedBytes: 0, hasMore: false, status: \"exited\" }}) }},\n\
           artifacts: store,\n\
           workspaces: {{}},\n\
         }});\n\
         const list = await server.handleRpc({{ jsonrpc: \"2.0\", id: 1, method: \"core.terminal.list\", params: {{}} }});\n\
         const stat = await server.handleRpc({{ jsonrpc: \"2.0\", id: 2, method: \"core.artifact.stat\", params: {{ artifactId: record.id }} }});\n\
         const chunk = await server.handleRpc({{ jsonrpc: \"2.0\", id: 3, method: \"core.artifact.readChunk\", params: {{ artifactId: record.id, index: 0 }} }});\n\
         const get = await server.handleRpc({{ jsonrpc: \"2.0\", id: 4, method: \"core.artifact.get\", params: {{ artifactId: record.id, maxBytes: 4 }} }});\n\
         console.log(JSON.stringify({{\n\
           listKeys: Object.keys(list.result).sort(),\n\
           listCapsKeys: Object.keys(list.result.capabilities).sort(),\n\
           statKeys: Object.keys(stat.result).sort(),\n\
           statArtifactKeys: Object.keys(stat.result.artifact).sort(),\n\
           chunkKeys: Object.keys(chunk.result).sort(),\n\
           getKeys: Object.keys(get.result).sort(),\n\
           chunkBase64: chunk.result.dataBase64,\n\
           getContent: get.result.content,\n\
           getTruncated: get.result.truncated,\n\
         }}));\n",
        server_url = server_url,
        artifacts_url = artifacts_url,
        data_dir = dir.to_string_lossy(),
    );
    let output = Command::new("node")
        .args(["--input-type=module", "-e", &script])
        .output()
        .expect("run node");
    assert!(
        output.status.success(),
        "node failed: {}",
        String::from_utf8_lossy(&output.stderr)
    );
    let node: Value =
        serde_json::from_str(String::from_utf8_lossy(&output.stdout).trim()).expect("node json");

    // Rust 侧同样的装配
    let journal_dir = temp_dir("rpc-shapes-rust");
    let journal = Journal::open(&journal_dir).expect("journal");
    let mut store = core_journal::artifacts::ArtifactStore::open(&dir, 8).expect("store");
    let record = store
        .put_buffer(
            b"rpc-artifact-content",
            core_journal::artifacts::PutOptions::default(),
            "2026-12-06T00:00:00.000Z",
            None,
        )
        .expect("put");
    let artifact_id = record["id"].as_str().unwrap().to_string();
    // 终端也要接上：否则 terminal.list 会（正确地）返回「服务未装配」，
    // 那样比字段集合就变成了拿错误响应去对成功响应。
    let terminal =
        core_journal::terminal::TerminalService::new(64 * 1024, Some("/bin/sh".to_string()), 2_000);
    let services = core_journal::services::CoreServices::journal_only(&journal)
        .with_artifacts(&store)
        .with_terminal(&terminal);

    let list = call_rpc(&services, "core.terminal.list", json!({}));
    let stat = call_rpc(
        &services,
        "core.artifact.stat",
        json!({ "artifactId": artifact_id }),
    );
    let chunk = call_rpc(
        &services,
        "core.artifact.readChunk",
        json!({ "artifactId": artifact_id, "index": 0 }),
    );
    let get = call_rpc(
        &services,
        "core.artifact.get",
        json!({ "artifactId": artifact_id, "maxBytes": 4 }),
    );

    // 顶层字段集合必须一致
    assert_eq!(
        sorted_keys(&list["result"]),
        node["listKeys"],
        "terminal.list 字段集合"
    );
    assert_eq!(
        sorted_keys(&stat["result"]),
        node["statKeys"],
        "artifact.stat 字段集合"
    );
    assert_eq!(
        sorted_keys(&stat["result"]["artifact"]),
        node["statArtifactKeys"],
        "artifact.stat.artifact 字段集合"
    );
    assert_eq!(
        sorted_keys(&chunk["result"]),
        node["chunkKeys"],
        "artifact.readChunk 字段集合"
    );
    assert_eq!(
        sorted_keys(&get["result"]),
        node["getKeys"],
        "artifact.get 字段集合"
    );

    // 内容与截断语义必须一致
    assert_eq!(
        chunk["result"]["dataBase64"], node["chunkBase64"],
        "base64 必须一致"
    );
    assert_eq!(
        get["result"]["content"], node["getContent"],
        "截断后的内容必须一致"
    );
    assert_eq!(get["result"]["truncated"], node["getTruncated"]);
}

/// 排序后的字段名，返回 `Value` 以便直接与 Node 侧的 JSON 数组比较。
fn sorted_keys(value: &Value) -> Value {
    let mut keys: Vec<String> = value
        .as_object()
        .map(|object| object.keys().cloned().collect())
        .unwrap_or_default();
    keys.sort();
    json!(keys)
}

fn call_rpc(
    services: &core_journal::services::CoreServices<'_>,
    method: &str,
    params: Value,
) -> Value {
    core_journal::rpc::handle_with(
        services,
        &json!({ "jsonrpc": "2.0", "id": 1, "method": method, "params": params }),
    )
    .expect("response")
}

/// `core.command` 对拍：同一条命令分别交给 Node 与 Rust，比较结果形状与收据状态。
///
/// 关注两件容易做错的事：顶层扁平字段集合（客户端不解包就能用），
/// 以及重复投递必须返回原收据、不产生第二个副作用。
#[test]
fn command_dispatch_matches_node() {
    if !node_available() {
        eprintln!("skip: node 不可用");
        return;
    }
    let server_url = path_to_file_url(&repo_root().join("platform/core/server.mjs"));
    let dir = temp_dir("command-parity");
    let node_dir = temp_dir("command-parity-node");
    let workspace_path = dir.to_string_lossy().to_string();

    let script = format!(
        "import {{ createRpcServer }} from {server_url:?};\n\
         const objects = new Map();\n\
         const journal = {{\n\
           listSessions: () => [], getObject: (k, id) => objects.get(`${{k}}:${{id}}`) ?? null,\n\
           putObject: (k, v) => {{ objects.set(`${{k}}:${{v.id}}`, v); return v; }},\n\
           listTurns: () => [], listRuns: () => [], listArtifacts: () => [], listObjects: () => [],\n\
         }};\n\
         const receipts = {{\n\
           countByState: () => ({{}}),\n\
           accept: (input) => ({{ receipt: {{ commandId: input.id ?? \"cmd_x\", kind: input.kind, state: \"accepted\" }}, deduped: false }}),\n\
           dispatch: (id) => ({{ receipt: {{ commandId: id, state: \"dispatched\" }} }}),\n\
           settle: (id, state, payload) => ({{ commandId: id, state, result: payload?.result ?? null, error: payload?.error ?? null }}),\n\
         }};\n\
         const server = createRpcServer({{\n\
           journal, receipts,\n\
           bus: {{ subscribe: () => () => {{}}, publish: () => {{}} }},\n\
           diagnostics: {{ log: () => {{}}, recordError: () => {{}}, snapshot: () => ({{}}) }},\n\
           notifications: {{ list: () => [] }}, adapters: [],\n\
           terminal: {{ list: () => [], capabilities: () => ({{ pty: false }}), open: () => ({{ id: \"run_1\" }}) }},\n\
           artifacts: {{ list: () => [], stat: () => ({{}}), readChunk: () => ({{}}) }},\n\
           workspaces: {{\n\
             create: async ({{ path }}) => ({{ id: \"ws_1\", path, deviceId: \"dev_1\", environmentId: \"env_1\", label: \"x\", repo: {{}} }}),\n\
           }},\n\
         }});\n\
         const created = await server.handleRpc({{ jsonrpc: \"2.0\", id: 1, method: \"core.command\", params: {{\n\
           id: \"cmd_ws\", kind: \"workspace.create\", payload: {{ path: {workspace_path:?} }},\n\
         }} }});\n\
         const unsupported = await server.handleRpc({{ jsonrpc: \"2.0\", id: 2, method: \"core.command\", params: {{\n\
           id: \"cmd_bad\", kind: \"not.a.real.kind\", payload: {{}},\n\
         }} }});\n\
         console.log(JSON.stringify({{\n\
           createdKeys: Object.keys(created.result).sort(),\n\
           createdState: created.result.state,\n\
           unsupportedCode: unsupported.error?.code ?? null,\n\
           unsupportedCoreCode: unsupported.error?.data?.coreCode ?? null,\n\
         }}));\n",
        server_url = server_url,
        workspace_path = workspace_path,
    );
    let output = Command::new("node")
        .args(["--input-type=module", "-e", &script])
        .output()
        .expect("run node");
    assert!(
        output.status.success(),
        "node failed: {}",
        String::from_utf8_lossy(&output.stderr)
    );
    let node: Value =
        serde_json::from_str(String::from_utf8_lossy(&output.stdout).trim()).expect("node json");

    // Rust 侧
    let journal = Journal::open(&node_dir).expect("journal");
    let mut services = core_journal::services::CoreServices::journal_only(&journal);
    let created = call_rpc_mut(
        &mut services,
        "core.command",
        json!({ "id": "cmd_ws", "kind": "workspace.create", "payload": { "path": workspace_path } }),
    );
    let unsupported = call_rpc_mut(
        &mut services,
        "core.command",
        json!({ "id": "cmd_bad", "kind": "not.a.real.kind", "payload": {} }),
    );

    // 顶层字段集合必须一致
    assert_eq!(
        sorted_keys(&created["result"]),
        node["createdKeys"],
        "core.command 顶层字段集合"
    );
    assert_eq!(created["result"]["state"], node["createdState"]);

    // 不支持的命令类型：错误码与内部原因必须一致
    assert_eq!(unsupported["error"]["code"], node["unsupportedCode"]);
    assert_eq!(
        unsupported["error"]["data"]["coreCode"],
        node["unsupportedCoreCode"]
    );

    // 重复投递：必须是 deduped 且不产生第二个工作区
    let again = call_rpc_mut(
        &mut services,
        "core.command",
        json!({ "id": "cmd_ws", "kind": "workspace.create", "payload": { "path": workspace_path } }),
    );
    assert_eq!(again["result"]["deduped"], json!(true));
    assert_eq!(
        journal.list_objects("workspace", 10).expect("list").len(),
        1,
        "重投不能创建第二个工作区"
    );
}

fn call_rpc_mut(
    services: &mut core_journal::services::CoreServices<'_>,
    method: &str,
    params: Value,
) -> Value {
    core_journal::rpc::handle_mut(
        services,
        &json!({ "jsonrpc": "2.0", "id": 1, "method": method, "params": params }),
    )
    .expect("response")
}
