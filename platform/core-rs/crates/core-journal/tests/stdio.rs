//! stdio 传输层的契约细节。
use std::io::Cursor;
use std::path::PathBuf;

use core_journal::rpc::errors;
use core_journal::stdio;
use core_journal::{Journal, NewEvent};
use serde_json::json;

fn temp_dir(name: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!("coda-stdio-{name}-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).expect("create temp dir");
    dir
}

fn journal(name: &str, events: i64) -> Journal {
    let mut journal = Journal::open(&temp_dir(name)).expect("open journal");
    for index in 1..=events {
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
    journal
}

#[test]
fn one_response_per_line() {
    let journal = journal("one-per-line", 1);
    let mut input = Cursor::new(
        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"core.hello\",\"params\":{}}\n\
         {\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"core.diagnostics\"}\n",
    );
    let mut output = Vec::new();
    let handled = stdio::serve(&journal, &mut input, &mut output).expect("serve");
    assert_eq!(handled, 2);

    let text = String::from_utf8(output).expect("utf8");
    let lines: Vec<&str> = text.lines().collect();
    assert_eq!(lines.len(), 2, "两行输入必须得到两行输出");
    // 每行都必须是独立可解析的完整 JSON——拼在一起客户端就读错了。
    for line in &lines {
        serde_json::from_str::<serde_json::Value>(line).expect("each line parses");
    }
    assert!(lines[0].contains("\"id\":1"));
    assert!(lines[1].contains("\"id\":2"));
}

#[test]
fn blank_lines_are_skipped_without_output() {
    let journal = journal("blank", 0);
    let mut input = Cursor::new("\n   \n\t\n");
    let mut output = Vec::new();
    let handled = stdio::serve(&journal, &mut input, &mut output).expect("serve");
    // 空行不算处理过的消息，也不产生输出。
    assert_eq!(handled, 3);
    assert!(output.is_empty(), "空行不能产出任何字节");
}

#[test]
fn notifications_produce_no_output() {
    let journal = journal("notification", 0);
    let mut input = Cursor::new("{\"jsonrpc\":\"2.0\",\"method\":\"core.hello\"}\n");
    let mut output = Vec::new();
    stdio::serve(&journal, &mut input, &mut output).expect("serve");
    // 通知不产生响应：不能写 null，也不能写空行。
    assert!(output.is_empty(), "通知不应产生任何输出");
}

#[test]
fn malformed_json_reports_parse_error_and_keeps_going() {
    let journal = journal("bad-json", 0);
    let mut input = Cursor::new(
        "not json at all\n\
         {\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"core.diagnostics\"}\n",
    );
    let mut output = Vec::new();
    let handled = stdio::serve(&journal, &mut input, &mut output).expect("serve");
    assert_eq!(handled, 2);

    let lines: Vec<String> = String::from_utf8(output)
        .expect("utf8")
        .lines()
        .map(|line| line.to_string())
        .collect();
    assert_eq!(lines.len(), 2, "坏行之后必须继续处理下一行");

    let first: serde_json::Value = serde_json::from_str(&lines[0]).expect("parse error envelope");
    assert_eq!(first["error"]["code"], json!(errors::PARSE_ERROR));
    assert!(first["id"].is_null(), "-32700 的 id 必须是 null");

    let second: serde_json::Value = serde_json::from_str(&lines[1]).expect("second response");
    assert_eq!(second["id"], json!(7), "后续消息仍必须被处理");
}

#[test]
fn trailing_newline_is_not_required() {
    let journal = journal("no-trailing-newline", 0);
    // 客户端最后一条消息没有换行符也要处理，否则进程退出前会丢掉最后一条。
    let mut input = Cursor::new("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"core.hello\"}");
    let mut output = Vec::new();
    let handled = stdio::serve(&journal, &mut input, &mut output).expect("serve");
    assert_eq!(handled, 1);
    assert_eq!(String::from_utf8(output).expect("utf8").lines().count(), 1);
}
