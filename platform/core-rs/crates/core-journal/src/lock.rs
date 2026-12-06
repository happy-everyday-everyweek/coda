//! 数据目录单写锁（S2-0204）。
//!
//! 对齐 Node `platform/core/lifecycle.mjs` 的 `acquireInstanceLock`：
//! 同一数据目录只允许一个核心实例写入，锁文件是 `<dataDir>/core.lock`。
//! 两个实现必须能互认同一个锁文件，否则迁移期会出现「Node 认为独占、Rust 也认为独占」。
//!
//! 陈旧锁的判定顺序也与 Node 一致：`corrupt` → `stale-mtime` → `dead-process`。
//! 只有判定为陈旧才抢占；判定不出来就返回冲突，绝不「猜一个」把活着的实例挤掉。
use std::fs::{self, OpenOptions};
use std::io::Write;
use std::path::{Path, PathBuf};
use std::time::{SystemTime, UNIX_EPOCH};

use serde_json::{json, Value};

/// 与 Node `LOCK_FILE` 一致。
pub const LOCK_FILE: &str = "core.lock";

/// 默认陈旧阈值，与 Node 一致（30 秒）。
pub const DEFAULT_STALE_MS: u64 = 30_000;

#[derive(Debug)]
pub enum LockError {
    Io(String),
}

impl std::fmt::Display for LockError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            LockError::Io(message) => write!(f, "lock io error: {message}"),
        }
    }
}

impl std::error::Error for LockError {}

/// 锁的持有结果。
#[derive(Debug)]
pub struct LockGuard {
    lock_path: PathBuf,
    instance_id: String,
    /// 抢占时看到的陈旧原因；正常获取为 None。
    stale_reason: Option<&'static str>,
}

impl LockGuard {
    pub fn lock_path(&self) -> &Path {
        &self.lock_path
    }

    pub fn instance_id(&self) -> &str {
        &self.instance_id
    }

    pub fn stale_reason(&self) -> Option<&'static str> {
        self.stale_reason
    }

    /// 释放锁：只有 instanceId 仍是自己时才删除，
    /// 避免把后来者的锁误删（Node 的 `release` 同样比对 instanceId）。
    pub fn release(self) -> bool {
        self.release_inner()
    }

    fn release_inner(&self) -> bool {
        match read_lock(&self.lock_path) {
            Ok(Some(existing)) => {
                if existing.instance_id() != Some(self.instance_id.as_str()) {
                    return false;
                }
                fs::remove_file(&self.lock_path).is_ok()
            }
            _ => false,
        }
    }
}

/// 离开作用域即释放，避免 panic 或提前 return 把锁泄漏给后续启动。
///
/// 重复释放在这里是无害的：instanceId 已经不在文件里，`release_inner` 会拒绝删除。
impl Drop for LockGuard {
    fn drop(&mut self) {
        self.release_inner();
    }
}

/// 获取失败时返回的冲突信息。
#[derive(Debug)]
pub struct LockConflict {
    pub lock_path: PathBuf,
    /// 现存锁的持有者记录；锁文件损坏时为 None。
    pub owner: Option<Value>,
    /// 现存锁为何**不**算陈旧（None 表示确实有活实例）。
    pub stale_reason: Option<&'static str>,
}

impl std::fmt::Display for LockConflict {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(
            f,
            "another core instance already owns this data directory: {}",
            self.lock_path.display()
        )
    }
}

impl std::error::Error for LockConflict {}

struct ExistingLock {
    json: Option<Value>,
    mtime_ms: u64,
}

impl ExistingLock {
    fn instance_id(&self) -> Option<&str> {
        self.json
            .as_ref()
            .and_then(|value| value.get("instanceId"))
            .and_then(Value::as_str)
    }
}

/// 获取单实例锁。
///
/// `stale_ms` 为 `None` 时不做基于 mtime 的陈旧判定（与 Node 传非有限值等价）。
pub fn acquire(
    data_dir: &Path,
    stale_ms: Option<u64>,
    meta: Option<&Value>,
) -> Result<Result<LockGuard, LockConflict>, LockError> {
    fs::create_dir_all(data_dir).map_err(|error| LockError::Io(error.to_string()))?;
    let lock_path = data_dir.join(LOCK_FILE);
    let instance_id = new_instance_id();
    let record = lock_record(&instance_id, meta);

    match create_exclusive(&lock_path, &record) {
        Ok(()) => {
            return Ok(Ok(LockGuard {
                lock_path,
                instance_id,
                stale_reason: None,
            }))
        }
        Err(CreateError::Exists) => {}
        Err(CreateError::Other(message)) => return Err(LockError::Io(message)),
    }

    // 已存在：读一次，判断是否陈旧。
    let Some(existing) = read_lock(&lock_path)? else {
        // 竞态：刚才还在的锁被释放了，重试一次。
        return match create_exclusive(&lock_path, &record) {
            Ok(()) => Ok(Ok(LockGuard {
                lock_path,
                instance_id,
                stale_reason: None,
            })),
            Err(_) => {
                let existing = read_lock(&lock_path)?;
                Ok(Err(LockConflict {
                    lock_path,
                    owner: existing.as_ref().and_then(|lock| lock.json.clone()),
                    stale_reason: None,
                }))
            }
        };
    };

    let reason = stale_reason(&existing, stale_ms);
    if let Some(reason) = reason {
        // 判定为陈旧才抢占：删掉旧锁后重新独占创建。
        if fs::remove_file(&lock_path).is_ok() && create_exclusive(&lock_path, &record).is_ok() {
            return Ok(Ok(LockGuard {
                lock_path,
                instance_id,
                stale_reason: Some(reason),
            }));
        }
        // 抢占失败就按冲突返回，不重试循环。
    }

    Ok(Err(LockConflict {
        lock_path,
        owner: existing.json.clone(),
        stale_reason: reason,
    }))
}

/// 只读探测：不创建、不抢占，用于诊断与测试。
pub fn inspect(data_dir: &Path) -> Result<Option<Value>, LockError> {
    Ok(read_lock(&data_dir.join(LOCK_FILE))?.and_then(|lock| lock.json))
}

fn create_exclusive(lock_path: &Path, record: &Value) -> Result<(), CreateError> {
    match OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(lock_path)
    {
        Ok(mut file) => {
            let body = serde_json::to_string_pretty(record).unwrap_or_else(|_| "{}".to_string());
            file.write_all(body.as_bytes())
                .map_err(|error| CreateError::Other(error.to_string()))?;
            file.write_all(b"\n")
                .map_err(|error| CreateError::Other(error.to_string()))?;
            Ok(())
        }
        Err(error) if error.kind() == std::io::ErrorKind::AlreadyExists => Err(CreateError::Exists),
        Err(error) => Err(CreateError::Other(error.to_string())),
    }
}

enum CreateError {
    Exists,
    Other(String),
}

impl std::fmt::Display for CreateError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            CreateError::Exists => write!(f, "lock file already exists"),
            CreateError::Other(message) => write!(f, "{message}"),
        }
    }
}

fn read_lock(lock_path: &Path) -> Result<Option<ExistingLock>, LockError> {
    let metadata = match fs::metadata(lock_path) {
        Ok(metadata) => metadata,
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => return Ok(None),
        Err(error) => return Err(LockError::Io(error.to_string())),
    };
    let raw = fs::read_to_string(lock_path).map_err(|error| LockError::Io(error.to_string()))?;
    let json = serde_json::from_str::<Value>(&raw).ok();
    let mtime_ms = metadata
        .modified()
        .ok()
        .and_then(|time| time.duration_since(UNIX_EPOCH).ok())
        .map(|duration| duration.as_millis() as u64)
        .unwrap_or(0);
    Ok(Some(ExistingLock { json, mtime_ms }))
}

/// 与 Node `staleReason` 同序：corrupt → stale-mtime → dead-process。
fn stale_reason(existing: &ExistingLock, stale_ms: Option<u64>) -> Option<&'static str> {
    let Some(json) = existing.json.as_ref() else {
        return Some("corrupt");
    };
    let Some(pid) = json.get("pid").and_then(Value::as_i64) else {
        return Some("corrupt");
    };
    if let Some(stale_ms) = stale_ms {
        let now_ms = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|duration| duration.as_millis() as u64)
            .unwrap_or(0);
        if now_ms.saturating_sub(existing.mtime_ms) > stale_ms {
            return Some("stale-mtime");
        }
    }
    if !process_alive(pid) {
        return Some("dead-process");
    }
    None
}

/// 进程存活探测。
///
/// Linux 走 `/proc/<pid>`，无依赖。其它平台返回 `true`（保守）：判不出来时宁可认为对方活着，
/// 让冲突暴露给人，也不要抢走一个可能正在写数据的实例。代价是崩溃后要等 mtime 超时才恢复。
fn process_alive(pid: i64) -> bool {
    if pid <= 0 {
        return false;
    }
    #[cfg(target_os = "linux")]
    {
        Path::new(&format!("/proc/{pid}")).exists()
    }
    #[cfg(not(target_os = "linux"))]
    {
        let _ = pid;
        true
    }
}

fn lock_record(instance_id: &str, meta: Option<&Value>) -> Value {
    let mut record = serde_json::Map::new();
    record.insert("pid".to_string(), json!(std::process::id()));
    record.insert("instanceId".to_string(), json!(instance_id));
    record.insert("host".to_string(), json!(hostname()));
    record.insert("startedAt".to_string(), json!(crate::time::now_iso()));
    if let Some(Value::Object(extra)) = meta {
        for (key, value) in extra {
            record.insert(key.clone(), value.clone());
        }
    }
    Value::Object(record)
}

fn hostname() -> String {
    fs::read_to_string("/etc/hostname")
        .map(|text| text.trim().to_string())
        .ok()
        .filter(|text| !text.is_empty())
        .or_else(|| std::env::var("HOSTNAME").ok())
        .or_else(|| std::env::var("COMPUTERNAME").ok())
        .unwrap_or_else(|| "unknown".to_string())
}

/// 实例 ID：pid + 纳秒时间戳 + 进程内计数。
///
/// 不用 uuid crate（ADR-0006 只允许零运行时依赖）；锁文件里这个值只用于
/// 「释放时确认锁还是自己的」，不承担安全语义。
fn new_instance_id() -> String {
    use std::sync::atomic::{AtomicU64, Ordering};
    static COUNTER: AtomicU64 = AtomicU64::new(0);
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| duration.as_nanos())
        .unwrap_or(0);
    let count = COUNTER.fetch_add(1, Ordering::Relaxed);
    format!("{:x}-{:x}-{:x}", std::process::id(), nanos, count)
}
