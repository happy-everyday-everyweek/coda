//! Agent 进程监督器（CORE-109）。
//!
//! 责任：spawn、临时环境清理、stdout/stderr 分离、退出/信号处理、超时终止、有界输出。
//! **明确边界**：这是「进程」监督器，不理解 Agent 协议；协议事件归适配器。
//!
//! 两处安全约束：
//! - **不继承 ambient 凭证**：父进程环境里看着像密钥的变量（TOKEN/SECRET/PASSWORD/API_KEY/
//!   CREDENTIAL/AUTH/SESSION_KEY）默认剔除，只保留 PATH/HOME 这类必要项。静默继承会让
//!   一个本不该有权限的 Agent 拿到用户的云凭证；
//! - **孤儿进程不得留下**：请求停止后宽限期内没退出就强杀。
use std::collections::HashMap;
use std::process::{Child, Command, Stdio};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use serde_json::{json, Value};

use crate::terminal::TerminalError;

/// 保留的环境变量：缺了它们连命令都找不到，且不含敏感信息。
const PRESERVE_ENV: [&str; 12] = [
    "PATH",
    "HOME",
    "LANG",
    "LC_ALL",
    "SHELL",
    "USER",
    "TMPDIR",
    "TMP",
    "TEMP",
    "NODE_OPTIONS",
    "SystemRoot",
    "COMSPEC",
];

const SECRET_MARKERS: [&str; 7] = [
    "TOKEN",
    "SECRET",
    "PASSWORD",
    "PASSWD",
    "API_KEY",
    "CREDENTIAL",
    "AUTH",
];

/// 变量名看着像密钥吗（大小写不敏感）。
pub fn looks_secret(key: &str) -> bool {
    let upper = key.to_ascii_uppercase();
    if PRESERVE_ENV.contains(&key) {
        return false;
    }
    // `API-KEY` 与 `APIKEY` 都算
    let normalized = upper.replace('-', "_");
    SECRET_MARKERS
        .iter()
        .any(|marker| normalized.contains(marker))
        || normalized.contains("SESSION_KEY")
        || normalized.contains("APIKEY")
}

/// 构造受监督进程的环境：父环境去掉密钥，再叠加显式传入的变量。
pub fn clean_env(
    base: &[(String, String)],
    extra: &[(String, String)],
    strip_secrets: bool,
) -> Vec<(String, String)> {
    let mut env: Vec<(String, String)> = Vec::new();
    for (key, value) in base {
        if strip_secrets && looks_secret(key) {
            continue;
        }
        env.push((key.clone(), value.clone()));
    }
    for (key, value) in extra {
        // 显式传入的变量覆盖父环境同名项
        env.retain(|(existing, _)| existing != key);
        env.push((key.clone(), value.clone()));
    }
    env
}

/// 有界文本缓冲：超限丢最旧内容并记截断。
#[derive(Debug, Default)]
pub struct BoundedBuffer {
    pub text: String,
    pub bytes: usize,
    pub truncated: bool,
    max_bytes: usize,
}

impl BoundedBuffer {
    pub fn new(max_bytes: usize) -> Self {
        BoundedBuffer {
            text: String::new(),
            bytes: 0,
            truncated: false,
            max_bytes,
        }
    }

    pub fn push(&mut self, chunk: &str) {
        self.text.push_str(chunk);
        self.bytes += chunk.len();
        while self.bytes > self.max_bytes && !self.text.is_empty() {
            // 按字符边界丢弃：直接切字节会把多字节字符切成乱码。
            let excess = self.bytes - self.max_bytes;
            let mut dropped_bytes = 0usize;
            let mut cut = 0usize;
            for (index, ch) in self.text.char_indices() {
                if dropped_bytes >= excess {
                    cut = index;
                    break;
                }
                dropped_bytes += ch.len_utf8();
                cut = index + ch.len_utf8();
            }
            if cut == 0 {
                break;
            }
            let dropped: String = self.text.drain(..cut).collect();
            self.bytes -= dropped.len();
            if self.bytes > self.max_bytes && retained_is_at_least_one_char(&self.text) {
                continue;
            }
            self.truncated = true;
        }
        if self.bytes > self.max_bytes {
            self.truncated = true;
        }
    }
}

fn retained_is_at_least_one_char(text: &str) -> bool {
    !text.is_empty()
}

struct Record {
    id: String,
    name: String,
    command: String,
    args: Vec<String>,
    cwd: String,
    started_at: String,
    started_at_ms: u64,
    status: String,
    pid: Option<u32>,
    exit_code: Option<i32>,
    signal: Option<String>,
    timed_out: bool,
    stop_reason: Option<String>,
    temp_dir: Option<String>,
    stdout: BoundedBuffer,
    stderr: BoundedBuffer,
    spawn_error: Option<String>,
    ended_at: Option<String>,
    duration_ms: Option<u64>,
    child: Arc<Mutex<Child>>,
}

impl Record {
    fn view(&self) -> Value {
        json!({
            "id": self.id,
            "name": self.name,
            "command": self.command,
            "args": self.args,
            "cwd": self.cwd,
            "pid": self.pid,
            "status": self.status,
            "exitCode": self.exit_code,
            "signal": self.signal,
            "timedOut": self.timed_out,
            "stopReason": self.stop_reason,
            "startedAt": self.started_at,
            "endedAt": self.ended_at,
            "durationMs": self.duration_ms,
            "stdout": self.stdout.text,
            "stderr": self.stderr.text,
            "stdoutTruncated": self.stdout.truncated,
            "stderrTruncated": self.stderr.truncated,
            "tempDir": self.temp_dir,
            "tempDirCleaned": self.temp_dir.is_none(),
            "spawnError": self.spawn_error,
        })
    }
}

#[derive(Clone, Debug)]
pub struct StartOptions {
    pub command: String,
    pub args: Vec<String>,
    pub cwd: Option<String>,
    pub env: Vec<(String, String)>,
    pub name: Option<String>,
    pub timeout_ms: Option<u64>,
    pub temp_env: bool,
}

impl StartOptions {
    pub fn new(command: &str) -> Self {
        StartOptions {
            command: command.to_string(),
            args: Vec::new(),
            cwd: None,
            env: Vec::new(),
            name: None,
            timeout_ms: None,
            temp_env: true,
        }
    }
}

pub struct AgentSupervisor {
    max_output_bytes: usize,
    kill_grace_ms: u64,
    strip_secrets: bool,
    state: Arc<Mutex<SupervisorState>>,
}

struct SupervisorState {
    closed: bool,
    records: HashMap<String, Arc<Mutex<Record>>>,
    order: Vec<String>,
}

impl AgentSupervisor {
    pub fn new(max_output_bytes: usize, kill_grace_ms: u64, strip_secrets: bool) -> Self {
        AgentSupervisor {
            max_output_bytes,
            kill_grace_ms,
            strip_secrets,
            state: Arc::new(Mutex::new(SupervisorState {
                closed: false,
                records: HashMap::new(),
                order: Vec::new(),
            })),
        }
    }

    pub fn size(&self) -> usize {
        self.state.lock().expect("state").records.len()
    }

    pub fn list(&self) -> Vec<Value> {
        let state = self.state.lock().expect("state");
        state
            .order
            .iter()
            .filter_map(|id| state.records.get(id))
            .map(|record| record.lock().expect("record").view())
            .collect()
    }

    fn record(&self, id: &str) -> Result<Arc<Mutex<Record>>, TerminalError> {
        let state = self.state.lock().expect("state");
        state
            .records
            .get(id)
            .cloned()
            .ok_or_else(|| TerminalError::NotFound(format!("unknown supervised process: {id}")))
    }

    pub fn start(
        &self,
        options: StartOptions,
        now: &str,
        now_ms: u64,
    ) -> Result<String, TerminalError> {
        if options.command.is_empty() {
            return Err(TerminalError::Validation("command is required".to_string()));
        }
        {
            let state = self.state.lock().expect("state");
            if state.closed {
                return Err(TerminalError::Validation(
                    "supervisor is closed".to_string(),
                ));
            }
        }

        let cwd = options.cwd.clone().unwrap_or_else(|| {
            std::env::current_dir()
                .unwrap_or_default()
                .to_string_lossy()
                .to_string()
        });

        // 临时环境：把 TMPDIR/TMP/TEMP 指到私有目录，退出时整个删掉，
        // 避免 Agent 的临时文件残留到用户目录里。
        let mut extra_env = options.env.clone();
        let mut temp_dir: Option<String> = None;
        if options.temp_env {
            let dir = std::env::temp_dir().join(format!("coda-agent-{}", crate::next_id()));
            std::fs::create_dir_all(&dir)
                .map_err(|error| TerminalError::Validation(format!("temp dir: {error}")))?;
            let path = dir.to_string_lossy().to_string();
            extra_env.push(("TMPDIR".to_string(), path.clone()));
            extra_env.push(("TMP".to_string(), path.clone()));
            extra_env.push(("TEMP".to_string(), path.clone()));
            temp_dir = Some(path);
        }

        let base: Vec<(String, String)> = std::env::vars().collect();
        let env = clean_env(&base, &extra_env, self.strip_secrets);

        let mut builder = Command::new(&options.command);
        builder
            .args(&options.args)
            .current_dir(&cwd)
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .env_clear();
        for (key, value) in &env {
            builder.env(key, value);
        }

        let id = format!("run_{}", crate::next_id());
        let child = match builder.spawn() {
            Ok(child) => child,
            Err(error) => {
                // spawn 失败也要留下可查询的记录：调用方要能解释「为什么没起来」。
                let record = Arc::new(Mutex::new(Record {
                    id: id.clone(),
                    name: options
                        .name
                        .clone()
                        .unwrap_or_else(|| options.command.clone()),
                    command: options.command.clone(),
                    args: options.args.clone(),
                    cwd,
                    started_at: now.to_string(),
                    started_at_ms: now_ms,
                    status: "exited".to_string(),
                    pid: None,
                    exit_code: Some(-1),
                    signal: None,
                    timed_out: false,
                    stop_reason: None,
                    temp_dir: temp_dir.clone(),
                    stdout: BoundedBuffer::new(self.max_output_bytes),
                    stderr: BoundedBuffer::new(self.max_output_bytes),
                    spawn_error: Some(error.to_string()),
                    ended_at: Some(now.to_string()),
                    duration_ms: Some(0),
                    child: Arc::new(Mutex::new(
                        Command::new("/bin/true")
                            .stdout(Stdio::null())
                            .spawn()
                            .expect("placeholder child"),
                    )),
                }));
                if let Some(dir) = &temp_dir {
                    let _ = std::fs::remove_dir_all(dir);
                }
                record.lock().expect("record").temp_dir = None;
                let mut state = self.state.lock().expect("state");
                state.order.push(id.clone());
                state.records.insert(id.clone(), record);
                return Ok(id);
            }
        };
        let pid = Some(child.id());

        let record = Arc::new(Mutex::new(Record {
            id: id.clone(),
            name: options
                .name
                .clone()
                .unwrap_or_else(|| options.command.clone()),
            command: options.command.clone(),
            args: options.args.clone(),
            cwd,
            started_at: now.to_string(),
            started_at_ms: now_ms,
            status: "running".to_string(),
            pid,
            exit_code: None,
            signal: None,
            timed_out: false,
            stop_reason: None,
            temp_dir: temp_dir.clone(),
            stdout: BoundedBuffer::new(self.max_output_bytes),
            stderr: BoundedBuffer::new(self.max_output_bytes),
            spawn_error: None,
            ended_at: None,
            duration_ms: None,
            child: Arc::new(Mutex::new(child)),
        }));

        // stdout / stderr 分离读取
        {
            let child_arc = record.lock().expect("record").child.clone();
            let mut guard = child_arc.lock().expect("child");
            if let Some(stdout) = guard.stdout.take() {
                self.spawn_reader(record.clone(), stdout, true);
            }
            if let Some(stderr) = guard.stderr.take() {
                self.spawn_reader(record.clone(), stderr, false);
            }
        }

        // 退出等待：轮询，避免持锁阻塞 stop/kill
        {
            let record = record.clone();
            let child = record.lock().expect("record").child.clone();
            std::thread::spawn(move || loop {
                let status = {
                    let mut child = child.lock().expect("child");
                    match child.try_wait() {
                        Ok(Some(status)) => Some(status),
                        Ok(None) => None,
                        Err(_) => Some(std::process::ExitStatus::default()),
                    }
                };
                if let Some(status) = status {
                    let mut guard = record.lock().expect("record");
                    if guard.status == "running" {
                        guard.status = "exited".to_string();
                    }
                    if guard.exit_code.is_none() {
                        guard.exit_code = status.code();
                    }
                    if guard.signal.is_none() {
                        guard.signal = exit_signal(&status);
                    }
                    guard.ended_at = Some(crate::time::now_iso());
                    // 用注入的 started_at_ms 计算时长：客户端据此判断「秒退」还是「跑了很久」
                    guard.duration_ms =
                        Some(crate::time::now_unix_ms().saturating_sub(guard.started_at_ms));
                    // 临时目录必须清掉：Agent 的临时文件不该留在系统 tmp 里
                    if let Some(dir) = guard.temp_dir.take() {
                        let _ = std::fs::remove_dir_all(dir);
                    }
                    break;
                }
                std::thread::sleep(Duration::from_millis(10));
            });
        }

        // 超时终止：先 SIGTERM，宽限期后强杀
        if let Some(timeout) = options.timeout_ms.filter(|value| *value > 0) {
            let record = record.clone();
            std::thread::spawn(move || {
                let deadline = Instant::now() + Duration::from_millis(timeout);
                while Instant::now() < deadline {
                    if record.lock().expect("record").status != "running" {
                        return;
                    }
                    std::thread::sleep(Duration::from_millis(10));
                }
                {
                    let mut guard = record.lock().expect("record");
                    if guard.status != "running" {
                        return;
                    }
                    guard.timed_out = true;
                    guard.stop_reason = Some("timeout".to_string());
                }
                let _ = stop_record(&record, "TERM", 2_000);
            });
        }

        let mut state = self.state.lock().expect("state");
        state.order.push(id.clone());
        state.records.insert(id.clone(), record);
        Ok(id)
    }

    fn spawn_reader<R: std::io::Read + Send + 'static>(
        &self,
        record: Arc<Mutex<Record>>,
        mut source: R,
        is_stdout: bool,
    ) {
        let max_bytes = self.max_output_bytes;
        std::thread::spawn(move || {
            let mut buffer = vec![0u8; 8192];
            loop {
                match source.read(&mut buffer) {
                    Ok(0) => break,
                    Ok(read) => {
                        let text = String::from_utf8_lossy(&buffer[..read]).to_string();
                        let mut guard = record.lock().expect("record");
                        if is_stdout {
                            guard.stdout.push(&text);
                        } else {
                            guard.stderr.push(&text);
                        }
                        // 有界缓冲的实现里 max_bytes 存在对象内，这里无需再传
                        let _ = max_bytes;
                    }
                    Err(_) => break,
                }
            }
        });
    }

    pub fn snapshot(&self, id: &str) -> Result<Value, TerminalError> {
        Ok(self.record(id)?.lock().expect("record").view())
    }

    pub fn stop(&self, id: &str, signal: &str) -> Result<Value, TerminalError> {
        let record = self.record(id)?;
        stop_record(&record, signal, self.kill_grace_ms)
    }

    pub fn kill(&self, id: &str) -> Result<Value, TerminalError> {
        self.stop(id, "KILL")
    }

    /// 等待退出；超时返回当前视图（不抛错），由调用方决定。
    pub fn wait(&self, id: &str, timeout_ms: u64) -> Result<Value, TerminalError> {
        let record = self.record(id)?;
        let deadline = Instant::now() + Duration::from_millis(timeout_ms.max(1));
        loop {
            {
                let guard = record.lock().expect("record");
                if guard.status != "running" {
                    return Ok(guard.view());
                }
            }
            if Instant::now() >= deadline {
                return Ok(record.lock().expect("record").view());
            }
            std::thread::sleep(Duration::from_millis(10));
        }
    }

    pub fn shutdown_all(&self) -> usize {
        let ids: Vec<String> = {
            let state = self.state.lock().expect("state");
            state.order.clone()
        };
        for id in &ids {
            if let Ok(record) = self.record(id) {
                let _ = stop_record(&record, "TERM", self.kill_grace_ms);
            }
        }
        let deadline = Instant::now() + Duration::from_millis(5_000);
        loop {
            let running = {
                let state = self.state.lock().expect("state");
                state
                    .records
                    .values()
                    .filter(|record| record.lock().expect("record").status == "running")
                    .count()
            };
            if running == 0 || Instant::now() >= deadline {
                break;
            }
            std::thread::sleep(Duration::from_millis(10));
        }
        let mut state = self.state.lock().expect("state");
        state.records.clear();
        state.order.clear();
        state.closed = true;
        ids.len()
    }
}

/// 停止一个进程：先发指定信号，宽限期内没退出就强杀。
fn stop_record(
    record: &Arc<Mutex<Record>>,
    signal: &str,
    grace_ms: u64,
) -> Result<Value, TerminalError> {
    let (view, pid, running) = {
        let mut guard = record.lock().expect("record");
        // 只在还没记过原因时才写 requested：超时终止会先记 "timeout"，
        // 那个原因更重要，不能被随后的 stop 覆盖成 "requested"。
        if guard.stop_reason.is_none() && guard.status == "running" {
            guard.stop_reason = Some("requested".to_string());
        }
        (guard.view(), guard.pid, guard.status == "running")
    };
    if !running {
        return Ok(view);
    }

    let sent = match pid {
        Some(pid) => Command::new("/bin/kill")
            .args([format!("-{signal}"), pid.to_string()])
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .status()
            .map(|status| status.success())
            .unwrap_or(false),
        None => false,
    };
    if !sent {
        let child = record.lock().expect("record").child.clone();
        if let Ok(mut child) = child.lock() {
            let _ = child.kill();
        }
        return Ok(view);
    }
    if signal == "KILL" {
        return Ok(view);
    }

    // 宽限期后强杀：绝不留孤儿进程
    let record_for_kill = record.clone();
    std::thread::spawn(move || {
        let started = Instant::now();
        while started.elapsed() < Duration::from_millis(grace_ms) {
            if record_for_kill.lock().expect("record").status != "running" {
                return;
            }
            std::thread::sleep(Duration::from_millis(10));
        }
        let child_arc = record_for_kill.lock().expect("record").child.clone();
        let mut child = child_arc.lock().expect("child");
        let _ = child.kill();
    });
    Ok(view)
}

fn exit_signal(status: &std::process::ExitStatus) -> Option<String> {
    #[cfg(unix)]
    {
        use std::os::unix::process::ExitStatusExt;
        if let Some(signal) = status.signal() {
            return Some(format!("SIG{signal}"));
        }
    }
    let _ = status;
    None
}
