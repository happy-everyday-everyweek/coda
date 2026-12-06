//! 终端服务（CORE-111）：管道后端、有界回放、detach/重连、明确降级。
use core_journal::terminal::{OpenOptions, TerminalService};

const NOW: &str = "2026-12-06T00:00:00.000Z";

fn sh(script: &str) -> OpenOptions {
    OpenOptions {
        command: Some("/bin/sh".to_string()),
        args: vec!["-c".to_string(), script.to_string()],
        ..OpenOptions::shell("/tmp")
    }
}

#[test]
fn capabilities_say_plainly_that_pty_is_missing() {
    let caps = TerminalService::capabilities();
    assert_eq!(caps["pty"], serde_json::json!(false));
    // 关键：不能假装支持 resize
    assert_eq!(caps["resize"], serde_json::json!("unsupported"));
    assert_eq!(caps["replay"], serde_json::json!(true));
    assert_eq!(caps["detach"], serde_json::json!(true));
}

#[test]
fn output_is_captured_and_replays_in_order() {
    let service = TerminalService::new(64 * 1024, Some("/bin/sh".to_string()), 2_000);
    let view = service
        .open(sh("printf 'hello-from-rust'"), NOW)
        .expect("open");
    let id = view["id"].as_str().unwrap().to_string();
    assert_eq!(view["pty"], serde_json::json!(false));
    // 不要断言 status == "running"：`printf` 可能已经退出，Node 侧同样有这个竞态。

    let waited = service
        .wait_for_output(&id, Some("hello-from-rust"), 5_000)
        .expect("wait");
    assert_eq!(waited["matched"], serde_json::json!(true));
    assert!(service.text(&id).expect("text").contains("hello-from-rust"));

    // 从 0 读：一次拿到全部，nextOffset == totalBytes，没有更多
    let read = service.read(&id, 0, None).expect("read");
    assert_eq!(read["truncated"], serde_json::json!(false));
    let total = read["totalBytes"].as_u64().unwrap();
    assert_eq!(read["nextOffset"].as_u64().unwrap(), total);
    assert_eq!(read["hasMore"], serde_json::json!(false));

    // 分次读：把 maxBytes 设成 4，应逐段推进且不丢不重
    let mut collected = String::new();
    let mut offset = 0u64;
    loop {
        let part = service.read(&id, offset, Some(4)).expect("read part");
        for chunk in part["chunks"].as_array().expect("chunks") {
            collected.push_str(chunk["data"].as_str().unwrap());
        }
        let next = part["nextOffset"].as_u64().unwrap();
        assert!(next >= offset, "nextOffset 不能回退");
        offset = next;
        if !part["hasMore"].as_bool().unwrap() {
            break;
        }
    }
    assert!(collected.contains("hello-from-rust"), "分次读不能丢内容");

    service.shutdown_all();
}

#[test]
fn ring_buffer_drops_oldest_and_reports_the_gap() {
    // 容量 8 字节：输出总量远超容量，必须丢最旧数据并如实报缺口
    let service = TerminalService::new(8, Some("/bin/sh".to_string()), 2_000);
    // 分段输出：环形缓冲按「块」丢弃，单块就超过容量时会把内容全部丢掉，
    // 所以这里让输出分成多块，才能观察到「丢最旧、留最新」。
    let view = service
        .open(
            sh("printf aaaa; sleep 0.05; printf bbbb; sleep 0.05; printf cccc; sleep 0.05; printf zzzz"),
            NOW,
        )
        .expect("open");
    let id = view["id"].as_str().unwrap().to_string();
    service
        .wait_for_output(&id, Some("z"), 5_000)
        .expect("wait for tail");

    let read = service.read(&id, 0, None).expect("read");
    assert_eq!(
        read["truncated"],
        serde_json::json!(true),
        "请求位置早于保留窗口"
    );
    assert!(
        read["droppedBytes"].as_u64().unwrap() > 0,
        "丢了多少必须报出来"
    );
    let text = service.text(&id).expect("text");
    assert!(text.len() <= 8, "保留量不能超过容量：{}", text.len());
    // 真正的不变量：保留的一定是完整输出的**后缀**（丢的只能是最旧的那头）
    assert!(
        "aaaabbbbcccczzzz".ends_with(&text),
        "保留内容必须是最新的一段，实际：{text:?}"
    );
    if text.len() >= 4 {
        assert!(text.ends_with("zzzz"), "保留的尾部必须是最新输出：{text:?}");
    }

    service.shutdown_all();
}

#[test]
fn stdin_reaches_the_process() {
    let service = TerminalService::new(64 * 1024, Some("/bin/sh".to_string()), 2_000);
    // cat 会把 stdin 原样回显
    let mut options = OpenOptions::shell("/tmp");
    options.command = Some("/bin/cat".to_string());
    let view = service.open(options, NOW).expect("open");
    let id = view["id"].as_str().unwrap().to_string();

    let written = service.write(&id, "ping\n").expect("write");
    assert_eq!(written["written"], serde_json::json!(5));
    let waited = service
        .wait_for_output(&id, Some("ping"), 5_000)
        .expect("wait");

    assert_eq!(waited["matched"], serde_json::json!(true));
    service.shutdown_all();
}

#[test]
fn resize_is_declined_instead_of_pretending() {
    let service = TerminalService::new(64 * 1024, Some("/bin/sh".to_string()), 2_000);
    let view = service.open(sh("sleep 5"), NOW).expect("open");
    let id = view["id"].as_str().unwrap().to_string();

    let resized = service.resize(&id, 120, 40).expect("resize");
    assert_eq!(resized["supported"], serde_json::json!(false));
    assert_eq!(resized["applied"], serde_json::json!(false));
    assert_eq!(resized["mode"], serde_json::json!("pipes"));
    // 原始尺寸不变，不能因为「请求过」就当改过
    assert_eq!(resized["previous"]["cols"], serde_json::json!(80));
    assert_eq!(resized["previous"]["rows"], serde_json::json!(24));
    // 非法尺寸必须拒绝
    assert!(service.resize(&id, 0, 40).is_err());

    service.shutdown_all();
}

#[test]
fn detach_keeps_the_process_and_attach_replays() {
    let service = TerminalService::new(64 * 1024, Some("/bin/sh".to_string()), 2_000);
    let mut options = sh("printf 'before-detach'; sleep 30");
    options.session_id = Some("ses_1".to_string());
    let view = service.open(options, NOW).expect("open");
    let id = view["id"].as_str().unwrap().to_string();
    service
        .wait_for_output(&id, Some("before-detach"), 5_000)
        .expect("wait");

    let detached = service.detach(&id).expect("detach");
    assert_eq!(detached["attached"], serde_json::json!(false));
    assert_eq!(detached["detachCount"], serde_json::json!(1));
    // detach 不关进程：仍在 running，输出还能读
    assert_eq!(detached["status"], serde_json::json!("running"));

    let attached = service.attach(&id, Some(0)).expect("attach");
    assert_eq!(attached["attached"], serde_json::json!(true));
    let replay = &attached["replay"];
    assert_eq!(replay["truncated"], serde_json::json!(false));
    let mut text = String::new();
    for chunk in replay["chunks"].as_array().expect("chunks") {
        text.push_str(chunk["data"].as_str().unwrap());
    }
    assert!(text.contains("before-detach"), "重连要能补上错过的输出");

    service.shutdown_all();
}

#[test]
fn close_terminates_a_running_process() {
    let service = TerminalService::new(64 * 1024, Some("/bin/sh".to_string()), 500);
    let view = service.open(sh("sleep 30"), NOW).expect("open");
    let id = view["id"].as_str().unwrap().to_string();
    service.close(&id).expect("close");

    // 宽限期后必须真的退出，不能把「已请求关闭」当成「已关闭」
    let deadline = std::time::Instant::now() + std::time::Duration::from_secs(5);
    loop {
        let read = service.read(&id, u64::MAX, None);
        // 读一次只为确认服务还活着；状态从 list 里取
        assert!(read.is_ok());
        let listed = service.list();
        let status = listed[0]["status"].as_str().unwrap_or_default().to_string();
        if status == "exited" {
            break;
        }
        assert!(
            std::time::Instant::now() < deadline,
            "close 之后进程必须退出，实际状态：{status}"
        );
        std::thread::sleep(std::time::Duration::from_millis(20));
    }

    assert!(service.dispose(&id).expect("dispose"));
    assert!(service.list().is_empty());
    assert!(
        !service.dispose(&id).expect("dispose twice"),
        "重复删除返回 false"
    );
}

#[test]
fn unknown_terminal_is_reported() {
    let service = TerminalService::new(64 * 1024, Some("/bin/sh".to_string()), 2_000);
    assert!(service.read("run_missing", 0, None).is_err());
    assert!(service.write("run_missing", "x").is_err());
    assert!(service.detach("run_missing").is_err());
    assert!(service.resize("run_missing", 80, 24).is_err());
}

#[test]
fn closed_service_rejects_new_terminals() {
    let service = TerminalService::new(64 * 1024, Some("/bin/sh".to_string()), 2_000);
    let view = service.open(sh("printf hi"), NOW).expect("open");
    let id = view["id"].as_str().unwrap().to_string();
    service
        .wait_for_output(&id, Some("hi"), 5_000)
        .expect("wait");
    service.shutdown_all();
    assert!(service.list().is_empty());
    assert!(
        service.open(sh("printf hi"), NOW).is_err(),
        "关闭后不能再开终端"
    );
}
