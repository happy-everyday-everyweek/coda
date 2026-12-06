//! 核心启动组装（S2-0204 / 验收 S2-RUST-002）。
//!
//! S2-RUST-002 要求「启动 Rust 核心时先停止/接管同一单实例锁，数据目录同一时刻只有一个写者」。
//! 光有锁的实现不够——**建库与加锁的先后顺序**才是这条验收的实质：
//!
//! Node 的 `createCore` 是先 `journal.open()`（会跑 migration）再拿锁。这里刻意反序：
//! 先拿锁、再打开 journal。锁是「写权限」的凭据，任何写入（含建表/迁移）都必须排在它之后，
//! 否则两个实例可能同时跑 migration。反过来若先建库再拿锁，后到的实例已经动过库文件了，
//! 这时才发现抢锁失败已经太晚。
//!
//! 这不是协议改动：锁文件名、陈旧判定顺序、instanceId 释放语义都与 Node 一致，
//! 两端仍可互认同一个 `core.lock`。
use std::path::Path;

use crate::lock::{self, LockConflict, LockGuard};
use crate::{Journal, JournalError};

/// 已启动的核心：持有锁与已打开的日志。
///
/// 字段顺序有意义：`journal` 先于 `lock` 声明，所以 drop 时 journal 先关、锁后放——
/// 释放锁时数据库已经干净收尾，不会留下「锁没了但库还开着」的窗口。
pub struct Core {
    journal: Journal,
    lock: LockGuard,
}

impl std::fmt::Debug for Core {
    /// 只暴露锁的身份，不打印 journal 内部（那对排障没用，且容易泄漏路径细节）。
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Core")
            .field("lock_path", &self.lock.lock_path())
            .field("instance_id", &self.lock.instance_id())
            .finish_non_exhaustive()
    }
}

impl Core {
    pub fn journal(&self) -> &Journal {
        &self.journal
    }

    pub fn journal_mut(&mut self) -> &mut Journal {
        &mut self.journal
    }

    pub fn lock_path(&self) -> &Path {
        self.lock.lock_path()
    }

    pub fn instance_id(&self) -> &str {
        self.lock.instance_id()
    }

    /// 抢占时看到的陈旧原因；正常启动为 None。
    pub fn stale_reason(&self) -> Option<&'static str> {
        self.lock.stale_reason()
    }
}

/// 启动失败的原因。
#[derive(Debug)]
pub enum StartError {
    /// 另一个活实例正持有数据目录。
    Locked(LockConflict),
    /// 拿到锁之后，打开日志失败（锁已被自动释放，不会留下陈旧锁）。
    Journal(JournalError),
    Io(String),
}

impl std::fmt::Display for StartError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            StartError::Locked(conflict) => write!(f, "{conflict}"),
            StartError::Journal(error) => write!(f, "cannot open journal: {error}"),
            StartError::Io(message) => write!(f, "cannot start core: {message}"),
        }
    }
}

impl std::error::Error for StartError {}

/// 启动核心：**先拿锁，再开库**。
///
/// `stale_ms` 为 None 表示不做 mtime 陈旧判定（与 Node 传非有限值等价）。
pub fn start(data_dir: &Path, stale_ms: Option<u64>) -> Result<Core, StartError> {
    let lock = match lock::acquire(data_dir, stale_ms, None)
        .map_err(|error| StartError::Io(error.to_string()))?
    {
        Ok(lock) => lock,
        Err(conflict) => return Err(StartError::Locked(conflict)),
    };
    // 从这里开始任何失败都靠 LockGuard 的 Drop 释放锁，
    // 不会把一个没人持有的 core.lock 留给下次启动。
    match Journal::open(data_dir) {
        Ok(journal) => Ok(Core { journal, lock }),
        Err(error) => Err(StartError::Journal(error)),
    }
}
