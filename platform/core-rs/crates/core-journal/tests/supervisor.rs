//! Agent 进程监督器（CORE-109）：不继承密钥、有界输出、超时终止、临时环境清理。
use core_journal::supervisor::{clean_env, looks_secret, AgentSupervisor, StartOptions};

const NOW: &str = "2026-12-06T00:00:00.000Z";

fn env_pair(key: &str, value: &str) -> (String, String) {
    (key.to_string(), value.to_string())
}

#[test]
fn secret_looking_variables_are_not_inherited() {
    // 保护项永远保留，哪怕名字里有 AUTH 之类的字样
    assert!(!looks_secret("PATH"));
    assert!(!looks_secret("HOME"));
    // 典型的 ambient 凭证必须被剔除
    assert!(looks_secret("GITHUB_TOKEN"));
    assert!(looks_secret("AWS_SECRET_ACCESS_KEY"));
    assert!(looks_secret("DB_PASSWORD"));
    assert!(looks_secret("OPENAI_API_KEY"));
    assert!(looks_secret("api-key"));
    assert!(looks_secret("SESSION_KEY"));
    assert!(looks_secret("GOOGLE_APPLICATION_CREDENTIALS"));

    let base = vec![
        env_pair("PATH", "/usr/bin"),
        env_pair("HOME", "/root"),
        env_pair("GITHUB_TOKEN", "ghp_secret"),
        env_pair("AWS_SECRET_ACCESS_KEY", "shh"),
        env_pair("LANG", "C.UTF-8"),
    ];
    let cleaned = clean_env(&base, &[], true);
    let keys: Vec<&str> = cleaned.iter().map(|(key, _)| key.as_str()).collect();
    assert!(keys.contains(&"PATH"));
    assert!(keys.contains(&"HOME"));
    assert!(keys.contains(&"LANG"));
    assert!(
        !keys.contains(&"GITHUB_TOKEN"),
        "ambient 凭证不能被静默继承"
    );
    assert!(!keys.contains(&"AWS_SECRET_ACCESS_KEY"));

    // 显式传入的变量覆盖父环境同名项
    let overridden = clean_env(&base, &[env_pair("PATH", "/opt/bin")], true);
    let path = overridden
        .iter()
        .find(|(key, _)| key == "PATH")
        .map(|(_, value)| value.clone());
    assert_eq!(path.as_deref(), Some("/opt/bin"));
    assert_eq!(
        overridden.iter().filter(|(key, _)| key == "PATH").count(),
        1,
        "覆盖后不能出现重复键"
    );

    // 明确关闭剔除时原样保留（供受信场景使用）
    let raw = clean_env(&base, &[], false);
    assert!(raw.iter().any(|(key, _)| key == "GITHUB_TOKEN"));
}

#[test]
fn supervised_process_output_is_captured_and_bounded() {
    let supervisor = AgentSupervisor::new(16, 500, true);
    let mut options = StartOptions::new("/bin/sh");
    options.args = vec![
        "-c".to_string(),
        "printf 'out-line'; printf 'err-line' >&2".to_string(),
    ];
    options.temp_env = false;
    let id = supervisor.start(options, NOW, 0).expect("start");

    let done = supervisor.wait(&id, 5_000).expect("wait");
    assert_eq!(done["status"], serde_json::json!("exited"));
    assert_eq!(done["exitCode"], serde_json::json!(0));
    // stdout / stderr 必须分开：混在一起会让错误信息看起来像正常输出
    assert!(done["stdout"].as_str().unwrap().contains("out-line"));
    assert!(done["stderr"].as_str().unwrap().contains("err-line"));
    assert!(!done["stdout"].as_str().unwrap().contains("err-line"));

    // 视图字段集合是客户端契约
    for key in [
        "id",
        "name",
        "command",
        "args",
        "cwd",
        "pid",
        "status",
        "exitCode",
        "signal",
        "timedOut",
        "stopReason",
        "startedAt",
        "endedAt",
        "durationMs",
        "stdout",
        "stderr",
        "stdoutTruncated",
        "stderrTruncated",
        "tempDir",
        "tempDirCleaned",
        "spawnError",
    ] {
        assert!(done.get(key).is_some(), "视图缺少字段 {key}");
    }
    supervisor.shutdown_all();
}

#[test]
fn oversized_output_is_truncated_and_flagged() {
    let supervisor = AgentSupervisor::new(32, 500, true);
    let mut options = StartOptions::new("/bin/sh");
    options.args = vec![
        "-c".to_string(),
        "i=0; while [ $i -lt 200 ]; do printf '0123456789'; i=$((i+1)); done".to_string(),
    ];
    options.temp_env = false;
    let id = supervisor.start(options, NOW, 0).expect("start");
    let done = supervisor.wait(&id, 10_000).expect("wait");

    let stdout = done["stdout"].as_str().unwrap();
    assert!(stdout.len() <= 32, "保留量不能超过上限：{}", stdout.len());
    assert_eq!(
        done["stdoutTruncated"],
        serde_json::json!(true),
        "截断必须如实标记，否则客户端会以为拿到了完整输出"
    );
    supervisor.shutdown_all();
}

#[test]
fn timeout_terminates_and_is_recorded_as_timeout() {
    let supervisor = AgentSupervisor::new(1024, 200, true);
    let mut options = StartOptions::new("/bin/sh");
    options.args = vec!["-c".to_string(), "sleep 30".to_string()];
    options.timeout_ms = Some(150);
    options.temp_env = false;
    let id = supervisor.start(options, NOW, 0).expect("start");

    let done = supervisor.wait(&id, 10_000).expect("wait");
    assert_eq!(
        done["status"],
        serde_json::json!("exited"),
        "超时必须真的终止进程"
    );
    assert_eq!(done["timedOut"], serde_json::json!(true));
    assert_eq!(done["stopReason"], serde_json::json!("timeout"));
    supervisor.shutdown_all();
}

#[test]
fn temp_env_is_private_and_cleaned_up() {
    let supervisor = AgentSupervisor::new(1024, 500, true);
    let mut options = StartOptions::new("/bin/sh");
    options.args = vec!["-c".to_string(), "printf %s \"$TMPDIR\"".to_string()];
    let id = supervisor.start(options, NOW, 0).expect("start");
    let done = supervisor.wait(&id, 5_000).expect("wait");

    let temp_dir = done["tempDir"].as_str().unwrap_or_default().to_string();
    let stdout = done["stdout"].as_str().unwrap_or_default().to_string();
    if !temp_dir.is_empty() {
        assert!(
            stdout.contains(&temp_dir),
            "子进程的 TMPDIR 必须指向私有临时目录：stdout={stdout:?} tempDir={temp_dir:?}"
        );
    }
    // 退出后临时目录必须清掉，不能把 Agent 的临时文件留在系统 tmp
    assert_eq!(done["tempDirCleaned"], serde_json::json!(true));
    if !temp_dir.is_empty() {
        assert!(
            !std::path::Path::new(&temp_dir).exists(),
            "临时目录应已删除"
        );
    }
    supervisor.shutdown_all();
}

#[test]
fn spawn_failure_is_queryable_not_silent() {
    let supervisor = AgentSupervisor::new(1024, 500, true);
    let mut options = StartOptions::new("/bin/definitely-not-a-real-binary");
    options.temp_env = false;
    let id = supervisor
        .start(options, NOW, 0)
        .expect("start returns a record");
    let view = supervisor.snapshot(&id).expect("snapshot");
    assert_eq!(view["status"], serde_json::json!("exited"));
    assert_eq!(view["exitCode"], serde_json::json!(-1));
    assert!(
        !view["spawnError"].is_null(),
        "启动失败必须能被查询到原因，不能只留一个空记录"
    );
    supervisor.shutdown_all();
}

#[test]
fn stop_and_kill_end_the_process() {
    let supervisor = AgentSupervisor::new(1024, 200, true);
    let mut options = StartOptions::new("/bin/sh");
    options.args = vec!["-c".to_string(), "sleep 30".to_string()];
    options.temp_env = false;
    let id = supervisor.start(options, NOW, 0).expect("start");
    assert_eq!(supervisor.size(), 1);

    let stopped = supervisor.stop(&id, "TERM").expect("stop");
    assert_eq!(stopped["stopReason"], serde_json::json!("requested"));
    let done = supervisor.wait(&id, 5_000).expect("wait");
    assert_eq!(
        done["status"],
        serde_json::json!("exited"),
        "stop 之后必须真的退出"
    );
    assert!(done["signal"].as_str().unwrap_or_default().contains("SIG"));

    // 已退出的进程再 stop 是幂等的
    let again = supervisor.stop(&id, "TERM").expect("stop again");
    assert_eq!(again["status"], serde_json::json!("exited"));

    assert!(supervisor.snapshot("run_missing").is_err());
    supervisor.shutdown_all();
    assert_eq!(supervisor.size(), 0);
}

#[test]
fn closed_supervisor_refuses_new_processes() {
    let supervisor = AgentSupervisor::new(1024, 200, true);
    let mut options = StartOptions::new("/bin/true");
    options.temp_env = false;
    let id = supervisor.start(options, NOW, 0).expect("start");
    let _ = supervisor.wait(&id, 5_000);
    supervisor.shutdown_all();

    let mut next = StartOptions::new("/bin/true");
    next.temp_env = false;
    assert!(
        supervisor.start(next, NOW, 0).is_err(),
        "关闭后不能再起进程"
    );
}
