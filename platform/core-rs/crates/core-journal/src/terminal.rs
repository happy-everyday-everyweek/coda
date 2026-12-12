//! 终端服务（CORE-111）。
//!
//! **没有真 PTY。** 零依赖约束下不能引入 `node-pty` 或 `libc`，因此与 Node 参考实现一样
//! 用子进程管道模拟：
//! - 可写 stdin、分离读 stdout/stderr、可回放有界输出、可 detach/重连（进程不退出）；
//! - `resize` 明确返回 unsupported，不假装改了上游窗口大小；
//! - 全屏 TUI、依赖 `isatty()` 的行为、Ctrl-C 信号语义与真 PTY 不同，是已知限制。
//!
//! **与 Node 的已知差异**：Node 的 `close()` 先发 SIGTERM，宽限期后再 SIGKILL；
//! 这里通过 `/bin/kill` 发 SIGTERM（Rust 标准库只能发 SIGKILL，发任意信号需要 libc，
//! 而 ADR-0006 禁止新增依赖）。`/bin/kill` 不可用时直接 SIGKILL，属降级。
//!
//! 容量策略：输出存环形缓冲，超过 `maxBytes` 丢最旧数据并报缺口，
//! 客户端可从 `next_offset` 续读，不会无界占内存。
use std::collections::HashMap;
use std::io::{Read, Write};
use std::process::{Child, ChildStdin, Command, Stdio};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use serde_json::{json, Value};

#[derive(Debug)]
pub enum TerminalError {
    NotFound(String),
    Conflict(String),
    Validation(String),
    Closed,
}

impl std::fmt::Display for TerminalError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            TerminalError::NotFound(id) => write!(f, "unknown terminal: {id}"),
            TerminalError::Conflict(message) => write!(f, "{message}"),
            TerminalError::Validation(message) => write!(f, "{message}"),
            TerminalError::Closed => write!(f, "terminal service is closed"),
        }
    }
}

impl std::error::Error for TerminalError {}

#[derive(Clone, Debug)]
pub struct OpenOptions {
    pub session_id: Option<String>,
    pub cwd: String,
    pub command: Option<String>,
    pub args: Vec<String>,
    pub env: Vec<(String, String)>,
    pub cols: u32,
    pub rows: u32,
    pub name: Option<String>,
}

impl OpenOptions {
    pub fn shell(cwd: &str) -> Self {
        OpenOptions {
            session_id: None,
            cwd: cwd.to_string(),
            command: None,
            args: Vec::new(),
            env: Vec::new(),
            cols: 80,
            rows: 24,
            name: None,
        }
    }
}

struct Record {
    id: String,
    session_id: Option<String>,
    name: String,
    cwd: String,
    cols: u32,
    rows: u32,
    started_at: String,
    status: String,
    exit_code: Option<i32>,
    signal: Option<String>,
    pid: Option<u32>,
    stdin: Option<Arc<Mutex<ChildStdin>>>,
    child: Arc<Mutex<Child>>,
    stdin_closed: bool,
    attached: bool,
    detach_count: u64,
    chunks: Vec<(u64, Vec<u8>)>,
    retained_bytes: usize,
    total_bytes: u64,
    dropped_bytes: u64,
    truncated: bool,
}

impl Record {
    fn push(&mut self, chunk: &[u8], max_bytes: usize) {
        if chunk.is_empty() {
            return;
        }
        self.chunks.push((self.total_bytes, chunk.to_vec()));
        self.total_bytes += chunk.len() as u64;
        self.retained_bytes += chunk.len();
        while self.retained_bytes > max_bytes && !self.chunks.is_empty() {
            let (_, dropped) = self.chunks.remove(0);
            self.retained_bytes -= dropped.len();
            self.dropped_bytes += dropped.len() as u64;
            self.truncated = true;
        }
    }

    fn text(&self) -> String {
        let mut bytes = Vec::with_capacity(self.retained_bytes);
        for (_, data) in &self.chunks {
            bytes.extend_from_slice(data);
        }
        String::from_utf8_lossy(&bytes).to_string()
    }

    fn view(&self) -> Value {
        json!({
            "id": self.id,
            "sessionId": self.session_id,
            "name": self.name,
            "cwd": self.cwd,
            "pid": self.pid,
            "status": self.status,
            "exitCode": self.exit_code,
            "signal": self.signal,
            "cols": self.cols,
            "rows": self.rows,
            "pty": false,
            "resize": "unsupported",
            "attached": self.attached,
            "detachCount": self.detach_count,
            "startedAt": self.started_at,
            "bytes": self.total_bytes,
            "retainedBytes": self.retained_bytes,
            "droppedBytes": self.dropped_bytes,
            "truncated": self.truncated,
        })
    }
}

struct ServiceState {
    closed: bool,
    records: HashMap<String, Arc<Mutex<Record>>>,
    /// 保持插入顺序，`list()` 输出才有确定顺序。
    order: Vec<String>,
}

pub struct TerminalService {
    max_bytes: usize,
    default_shell: String,
    kill_grace_ms: u64,
    state: Arc<Mutex<ServiceState>>,
}

impl TerminalService {
    pub fn new(max_bytes: usize, default_shell: Option<String>, kill_grace_ms: u64) -> Self {
        TerminalService {
            max_bytes,
            default_shell: default_shell.unwrap_or_else(|| {
                std::env::var("SHELL").unwrap_or_else(|_| "/bin/sh".to_string())
            }),
            kill_grace_ms,
            state: Arc::new(Mutex::new(ServiceState {
                closed: false,
                records: HashMap::new(),
                order: Vec::new(),
            })),
        }
    }

    pub fn capabilities() -> Value {
        json!({
            "pty": false,
            "resize": "unsupported",
            "replay": true,
            "detach": true,
            "reason": "no PTY backend available in zero-dependency runtime; using pipes",
        })
    }

    fn record(&self, id: &str) -> Result<Arc<Mutex<Record>>, TerminalError> {
        let state = self.state.lock().expect("terminal state");
        if state.closed {
            return Err(TerminalError::Closed);
        }
        state
            .records
            .get(id)
            .cloned()
            .ok_or_else(|| TerminalError::NotFound(id.to_string()))
    }

    pub fn list(&self) -> Vec<Value> {
        let state = self.state.lock().expect("terminal state");
        state
            .order
            .iter()
            .filter_map(|id| state.records.get(id))
            .map(|record| record.lock().expect("record").view())
            .collect()
    }

    pub fn open(&self, options: OpenOptions, now: &str) -> Result<Value, TerminalError> {
        if options.cwd.is_empty() {
            return Err(TerminalError::Validation("cwd is required".to_string()));
        }
        {
            let state = self.state.lock().expect("terminal state");
            if state.closed {
                return Err(TerminalError::Closed);
            }
        }

        let command = options
            .command
            .clone()
            .unwrap_or_else(|| self.default_shell.clone());
        let mut builder = Command::new(&command);
        builder
            .args(&options.args)
            .current_dir(&options.cwd)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());
        for (key, value) in &options.env {
            builder.env(key, value);
        }

        let id = format!("run_{}", crate::next_id());
        let mut child = match builder.spawn() {
            Ok(child) => child,
            Err(error) => {
                // 启动失败不能吞掉：客户端要能看到「终端没起来」而不是一个空终端。
                return Err(TerminalError::Validation(format!("spawn failed: {error}")));
            }
        };
        let pid = Some(child.id());
        let stdin = child.stdin.take().map(|stdin| Arc::new(Mutex::new(stdin)));

        let record = Arc::new(Mutex::new(Record {
            id: id.clone(),
            session_id: options.session_id.clone(),
            name: options
                .name
                .clone()
                .unwrap_or_else(|| options.command.clone().unwrap_or(command.clone())),
            cwd: options.cwd.clone(),
            cols: options.cols,
            rows: options.rows,
            started_at: now.to_string(),
            status: "running".to_string(),
            exit_code: None,
            signal: None,
            pid,
            stdin,
            child: Arc::new(Mutex::new(child)),
            stdin_closed: false,
            attached: true,
            detach_count: 0,
            chunks: Vec::new(),
            retained_bytes: 0,
            total_bytes: 0,
            dropped_bytes: 0,
            truncated: false,
        }));

        // stdout / stderr 各起一个读线程，合并进同一个环形缓冲（顺序即到达顺序）。
        {
            let guard = record.lock().expect("record");
            let child = guard.child.clone();
            drop(guard);
            let mut child_guard = child.lock().expect("child");
            if let Some(stdout) = child_guard.stdout.take() {
                self.spawn_reader(record.clone(), stdout);
            }
            if let Some(stderr) = child_guard.stderr.take() {
                self.spawn_reader(record.clone(), stderr);
            }
        }

        // 等待退出的线程：轮询 try_wait，避免持锁阻塞 kill。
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
                    if guard.exit_code.is_none() {
                        guard.exit_code = status.code();
                    }
                    if let Some(signal) = exit_signal(&status) {
                        if guard.signal.is_none() {
                            guard.signal = Some(signal);
                        }
                    }
                    guard.status = "exited".to_string();
                    guard.stdin_closed = true;
                    break;
                }
                std::thread::sleep(Duration::from_millis(10));
            });
        }

        let view = record.lock().expect("record").view();
        let mut state = self.state.lock().expect("terminal state");
        state.order.push(id.clone());
        state.records.insert(id, record);
        Ok(view)
    }

    fn spawn_reader<R: Read + Send + 'static>(&self, record: Arc<Mutex<Record>>, mut source: R) {
        let max_bytes = self.max_bytes;
        std::thread::spawn(move || {
            let mut buffer = vec![0u8; 8192];
            loop {
                match source.read(&mut buffer) {
                    Ok(0) => break,
                    Ok(read) => {
                        let mut guard = record.lock().expect("record");
                        guard.push(&buffer[..read], max_bytes);
                    }
                    Err(_) => break,
                }
            }
        });
    }

    pub fn text(&self, id: &str) -> Result<String, TerminalError> {
        Ok(self.record(id)?.lock().expect("record").text())
    }

    /// 回放输出；`from_offset` 早于保留窗口时从最早可用位置开始并标 `truncated`。
    pub fn read(
        &self,
        id: &str,
        from_offset: u64,
        max_bytes: Option<usize>,
    ) -> Result<Value, TerminalError> {
        let record = self.record(id)?;
        let guard = record.lock().expect("record");
        let first_offset = guard
            .chunks
            .first()
            .map(|(offset, _)| *offset)
            .unwrap_or(guard.total_bytes);
        let start = from_offset.max(first_offset);
        let truncated = from_offset < first_offset;
        let limit = max_bytes
            .unwrap_or(self.max_bytes)
            .clamp(1, self.max_bytes.max(1));

        let mut out = Vec::new();
        let mut emitted = 0usize;
        let mut cursor = start;
        for (offset, data) in &guard.chunks {
            let chunk_end = offset + data.len() as u64;
            if chunk_end <= start {
                continue;
            }
            if emitted >= limit {
                break;
            }
            let local_start = start.saturating_sub(*offset) as usize;
            let remaining = limit - emitted;
            let slice_end = (local_start + remaining).min(data.len());
            if slice_end <= local_start {
                continue;
            }
            let slice = &data[local_start..slice_end];
            out.push(json!({
                "offset": offset + local_start as u64,
                "data": String::from_utf8_lossy(slice),
            }));
            emitted += slice.len();
            cursor = offset + slice_end as u64;
        }

        Ok(json!({
            "chunks": out,
            "nextOffset": cursor,
            "totalBytes": guard.total_bytes,
            "truncated": truncated,
            "droppedBytes": guard.dropped_bytes,
            "hasMore": guard.total_bytes > cursor,
            "status": guard.status,
        }))
    }

    pub fn write(&self, id: &str, data: &str) -> Result<Value, TerminalError> {
        let record = self.record(id)?;
        let guard = record.lock().expect("record");
        if guard.status != "running" {
            return Err(TerminalError::Conflict(
                "terminal stdin is closed".to_string(),
            ));
        }
        let stdin = guard
            .stdin
            .clone()
            .ok_or_else(|| TerminalError::Conflict("terminal stdin is closed".to_string()))?;
        drop(guard);
        let mut stdin = stdin.lock().expect("stdin");
        stdin
            .write_all(data.as_bytes())
            .and_then(|_| stdin.flush())
            .map_err(|error| {
                TerminalError::Conflict(format!("terminal stdin is closed: {error}"))
            })?;
        Ok(json!({ "terminalId": id, "written": data.len() }))
    }

    /// 关闭视图 ≠ 关闭进程：detach 只解除绑定，进程与回放缓冲保留。
    pub fn detach(&self, id: &str) -> Result<Value, TerminalError> {
        let record = self.record(id)?;
        let mut guard = record.lock().expect("record");
        guard.attached = false;
        guard.detach_count += 1;
        Ok(guard.view())
    }

    pub fn attach(&self, id: &str, from_offset: Option<u64>) -> Result<Value, TerminalError> {
        let view = {
            let record = self.record(id)?;
            let mut guard = record.lock().expect("record");
            guard.attached = true;
            guard.view()
        };
        let mut out = view;
        if let Some(offset) = from_offset {
            out["replay"] = self.read(id, offset, None)?;
        }
        Ok(out)
    }

    /// 真 PTY 才支持 resize；这里明确降级，不改上游窗口。
    pub fn resize(&self, id: &str, cols: u32, rows: u32) -> Result<Value, TerminalError> {
        if cols == 0 || rows == 0 {
            return Err(TerminalError::Validation(
                "cols and rows must be positive integers".to_string(),
            ));
        }
        let record = self.record(id)?;
        let guard = record.lock().expect("record");
        Ok(json!({
            "terminalId": id,
            "supported": false,
            "applied": false,
            "mode": "pipes",
            "reason": "PTY unavailable: pipe backend cannot change terminal window size",
            "cols": cols,
            "rows": rows,
            "previous": { "cols": guard.cols, "rows": guard.rows },
        }))
    }

    pub fn close(&self, id: &str) -> Result<Value, TerminalError> {
        let record = self.record(id)?;
        let (view, pid, running) = {
            let guard = record.lock().expect("record");
            (guard.view(), guard.pid, guard.status == "running")
        };
        if !running {
            return Ok(view);
        }

        // 先 SIGTERM 给进程收尾机会；`/bin/kill` 缺失时降级为直接 SIGKILL。
        let term_sent = pid
            .map(|pid| {
                Command::new("/bin/kill")
                    .args(["-TERM", &pid.to_string()])
                    .stdout(Stdio::null())
                    .stderr(Stdio::null())
                    .status()
                    .map(|status| status.success())
                    .unwrap_or(false)
            })
            .unwrap_or(false);

        if !term_sent {
            let child = record.lock().expect("record").child.clone();
            if let Ok(mut child) = child.lock() {
                let _ = child.kill();
            }
            return Ok(view);
        }

        // 宽限期后仍未退出则强杀。
        let grace = self.kill_grace_ms;
        let record_for_kill = record.clone();
        std::thread::spawn(move || {
            let started = Instant::now();
            while started.elapsed() < Duration::from_millis(grace) {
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

    pub fn dispose(&self, id: &str) -> Result<bool, TerminalError> {
        let exists = {
            let state = self.state.lock().expect("terminal state");
            state.records.contains_key(id)
        };
        if !exists {
            return Ok(false);
        }
        let _ = self.close(id);
        let mut state = self.state.lock().expect("terminal state");
        state.records.remove(id);
        state.order.retain(|existing| existing != id);
        Ok(true)
    }

    /// 等待输出出现（首屏与测试用）。用墙钟计时：注入的 clock 可能固定，不能当超时来源。
    pub fn wait_for_output(
        &self,
        id: &str,
        pattern: Option<&str>,
        timeout_ms: u64,
    ) -> Result<Value, TerminalError> {
        let record = self.record(id)?;
        let started = Instant::now();
        loop {
            let text = record.lock().expect("record").text();
            let matched = match pattern {
                None => true,
                Some(needle) => text.contains(needle),
            };
            if matched {
                return Ok(json!({ "matched": true, "text": text }));
            }
            if started.elapsed() >= Duration::from_millis(timeout_ms) {
                return Ok(json!({ "matched": false, "text": text }));
            }
            std::thread::sleep(Duration::from_millis(10));
        }
    }

    /// 关闭全部：先礼后兵，最后强杀仍未退出的进程。
    pub fn shutdown_all(&self) -> usize {
        let ids: Vec<String> = {
            let state = self.state.lock().expect("terminal state");
            state.order.clone()
        };
        for id in &ids {
            let _ = self.close(id);
        }
        let deadline = Instant::now() + Duration::from_millis(2_000);
        loop {
            let running = {
                let state = self.state.lock().expect("terminal state");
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
        let records: Vec<Arc<Mutex<Record>>> = {
            let state = self.state.lock().expect("terminal state");
            state.records.values().cloned().collect()
        };
        for record in records {
            let mut guard = record.lock().expect("record");
            if guard.status == "running" {
                let child = guard.child.clone();
                if let Ok(mut child) = child.lock() {
                    let _ = child.kill();
                }
                guard.status = "exited".to_string();
            }
        }
        let mut state = self.state.lock().expect("terminal state");
        state.records.clear();
        state.order.clear();
        state.closed = true;
        ids.len()
    }
}

fn exit_signal(status: &std::process::ExitStatus) -> Option<String> {
    #[cfg(unix)]
    {
        use std::os::unix::process::ExitStatusExt;
        // 仅为诊断用途：把信号编号报给客户端，便于区分「正常退出」与「被杀」。
        if let Some(signal) = status.signal() {
            return Some(format!("SIG{signal}"));
        }
    }
    let _ = status;
    None
}
