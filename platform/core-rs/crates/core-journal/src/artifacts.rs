//! 成果（Artifact）服务（CORE-112 / ART-001、ART-003）。
//!
//! 关键约束：
//! - **内容寻址**：sha256 决定 blob 路径，重复内容只存一份；
//! - **按需读取**：只在被请求时读/复制单个成果，不镜像整个工作区；
//! - **源缺失不伪造**：blob 不在时返回 `available:false` 并拒绝读出内容，
//!   绝不生成空文件冒充成果——客户端必须能区分「成果是空的」和「成果拿不到」。
use std::collections::BTreeMap;
use std::path::{Path, PathBuf};

use serde_json::{json, Map, Value};

use crate::sha256::{self, Sha256};
use crate::Journal;

pub const DEFAULT_CHUNK_SIZE: u64 = 64 * 1024;

#[derive(Debug)]
pub enum ArtifactError {
    NotFound(String),
    Unavailable(String),
    Validation(String),
    Io(String),
}

impl std::fmt::Display for ArtifactError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            ArtifactError::NotFound(id) => write!(f, "unknown artifact: {id}"),
            ArtifactError::Unavailable(id) => write!(f, "artifact blob unavailable: {id}"),
            ArtifactError::Validation(message) => write!(f, "{message}"),
            ArtifactError::Io(message) => write!(f, "{message}"),
        }
    }
}

impl std::error::Error for ArtifactError {}

/// 写入成果时的元数据。
#[derive(Clone, Debug)]
pub struct PutOptions {
    pub id: Option<String>,
    pub session_id: Option<String>,
    pub node_id: Option<String>,
    pub name: String,
    pub mime: String,
    pub metadata: Value,
}

impl Default for PutOptions {
    fn default() -> Self {
        PutOptions {
            id: None,
            session_id: None,
            node_id: None,
            name: "artifact".to_string(),
            mime: "application/octet-stream".to_string(),
            metadata: json!({}),
        }
    }
}

pub struct ArtifactStore {
    blob_dir: PathBuf,
    index_path: PathBuf,
    tmp_dir: PathBuf,
    chunk_size: u64,
    /// id → 记录。BTreeMap 让 JSON 输出稳定，便于对拍与 diff。
    index: BTreeMap<String, Value>,
}

impl ArtifactStore {
    pub fn open(data_dir: &Path, chunk_size: u64) -> Result<Self, ArtifactError> {
        if chunk_size < 1 {
            return Err(ArtifactError::Validation(
                "chunkSize must be a positive integer".to_string(),
            ));
        }
        let blob_dir = data_dir.join("blobs");
        let tmp_dir = data_dir.join("tmp");
        let index_path = data_dir.join("index.json");
        std::fs::create_dir_all(&blob_dir).map_err(|error| ArtifactError::Io(error.to_string()))?;
        std::fs::create_dir_all(&tmp_dir).map_err(|error| ArtifactError::Io(error.to_string()))?;

        let mut store = ArtifactStore {
            blob_dir,
            index_path,
            tmp_dir,
            chunk_size,
            index: BTreeMap::new(),
        };
        store.load()?;
        Ok(store)
    }

    pub fn chunk_size(&self) -> u64 {
        self.chunk_size
    }

    /// 索引损坏时以空索引继续：受影响的成果仍可按 sha 寻址，不会伪造内容。
    fn load(&mut self) -> Result<(), ArtifactError> {
        if !self.index_path.exists() {
            return Ok(());
        }
        let raw = std::fs::read_to_string(&self.index_path)
            .map_err(|error| ArtifactError::Io(error.to_string()))?;
        let parsed: Value = match serde_json::from_str(&raw) {
            Ok(value) => value,
            Err(_) => return Ok(()),
        };
        if let Some(artifacts) = parsed.get("artifacts").and_then(Value::as_object) {
            for (id, record) in artifacts {
                self.index.insert(id.clone(), record.clone());
            }
        }
        Ok(())
    }

    fn save(&self) -> Result<(), ArtifactError> {
        let mut artifacts = Map::new();
        for (id, record) in &self.index {
            artifacts.insert(id.clone(), record.clone());
        }
        let payload = json!({ "version": 1, "artifacts": artifacts });
        let tmp = self
            .tmp_dir
            .join(format!("index-{}.json", crate::next_id()));
        std::fs::write(
            &tmp,
            serde_json::to_string_pretty(&payload).unwrap_or_default(),
        )
        .map_err(|error| ArtifactError::Io(error.to_string()))?;
        // 先写临时文件再 rename：进程被杀也不会留下半个索引。
        std::fs::rename(&tmp, &self.index_path)
            .map_err(|error| ArtifactError::Io(error.to_string()))
    }

    pub fn blob_path(&self, sha256: &str) -> PathBuf {
        self.blob_dir.join(&sha256[..2]).join(sha256)
    }

    /// 写 blob；已存在则复用（内容寻址的天然去重）。
    fn write_blob(&self, data: &[u8], sha256: &str) -> Result<bool, ArtifactError> {
        let target = self.blob_path(sha256);
        if target.exists() {
            return Ok(false);
        }
        if let Some(parent) = target.parent() {
            std::fs::create_dir_all(parent)
                .map_err(|error| ArtifactError::Io(error.to_string()))?;
        }
        let tmp = self.tmp_dir.join(format!("blob-{}", crate::next_id()));
        std::fs::write(&tmp, data).map_err(|error| ArtifactError::Io(error.to_string()))?;
        std::fs::rename(&tmp, &target).map_err(|error| ArtifactError::Io(error.to_string()))?;
        Ok(true)
    }

    fn record(
        &mut self,
        options: PutOptions,
        sha256: &str,
        size: u64,
        now: &str,
        journal: Option<&mut Journal>,
    ) -> Result<Value, ArtifactError> {
        let id = options
            .id
            .clone()
            .unwrap_or_else(|| format!("art_{}", crate::next_id()));
        let available = self.blob_path(sha256).exists();
        let chunk_count = std::cmp::max(1, size.div_ceil(self.chunk_size));
        let record = json!({
            "id": id,
            "sessionId": options.session_id,
            "nodeId": options.node_id,
            "sha256": sha256,
            "size": size,
            "mime": options.mime,
            "name": options.name,
            "metadata": if options.metadata.is_null() { json!({}) } else { options.metadata },
            "createdAt": now,
            "chunkSize": self.chunk_size,
            "chunkCount": chunk_count,
            "blobPath": self.blob_path(sha256).to_string_lossy(),
            "available": available,
        });
        self.index.insert(id.clone(), record.clone());
        self.save()?;
        if let Some(journal) = journal {
            journal
                .upsert_artifact(record.clone())
                .map_err(|error| ArtifactError::Validation(error.to_string()))?;
        }
        Ok(record)
    }

    /// 从内存写入成果。
    pub fn put_buffer(
        &mut self,
        data: &[u8],
        options: PutOptions,
        now: &str,
        journal: Option<&mut Journal>,
    ) -> Result<Value, ArtifactError> {
        let sha256 = sha256::digest_hex(data);
        self.write_blob(data, &sha256)?;
        self.record(options, &sha256, data.len() as u64, now, journal)
    }

    /// 从文件写入成果；流式哈希，不把大文件整个读进内存。
    pub fn put_file(
        &mut self,
        file_path: &Path,
        mut options: PutOptions,
        now: &str,
        journal: Option<&mut Journal>,
    ) -> Result<Value, ArtifactError> {
        let stat = std::fs::metadata(file_path).map_err(|_| {
            ArtifactError::NotFound(format!("file not found: {}", file_path.display()))
        })?;
        if !stat.is_file() {
            return Err(ArtifactError::Validation(format!(
                "not a regular file: {}",
                file_path.display()
            )));
        }

        let tmp = self.tmp_dir.join(format!("upload-{}", crate::next_id()));
        let mut hasher = Sha256::new();
        let mut size = 0u64;
        {
            use std::io::{Read, Write};
            let mut source = std::fs::File::open(file_path)
                .map_err(|error| ArtifactError::Io(error.to_string()))?;
            let mut sink = std::fs::File::create(&tmp)
                .map_err(|error| ArtifactError::Io(error.to_string()))?;
            let mut buffer = vec![0u8; 64 * 1024];
            loop {
                let read = source
                    .read(&mut buffer)
                    .map_err(|error| ArtifactError::Io(error.to_string()))?;
                if read == 0 {
                    break;
                }
                hasher.update(&buffer[..read]);
                size += read as u64;
                sink.write_all(&buffer[..read])
                    .map_err(|error| ArtifactError::Io(error.to_string()))?;
            }
        }
        let sha256 = hasher.finish_hex();

        let target = self.blob_path(&sha256);
        if target.exists() {
            let _ = std::fs::remove_file(&tmp);
        } else {
            if let Some(parent) = target.parent() {
                std::fs::create_dir_all(parent)
                    .map_err(|error| ArtifactError::Io(error.to_string()))?;
            }
            std::fs::rename(&tmp, &target).map_err(|error| ArtifactError::Io(error.to_string()))?;
        }

        if options.name.is_empty() || options.name == "artifact" {
            if let Some(name) = file_path.file_name().and_then(|value| value.to_str()) {
                options.name = name.to_string();
            }
        }
        self.record(options, &sha256, size, now, journal)
    }

    /// 读记录，并按磁盘现状刷新 `available`。
    pub fn get(&self, id: &str) -> Option<Value> {
        let record = self.index.get(id)?;
        let mut record = record.clone();
        let available = record
            .get("blobPath")
            .and_then(Value::as_str)
            .map(|path| Path::new(path).exists())
            .unwrap_or(false);
        record["available"] = json!(available);
        Some(record)
    }

    pub fn stat(&self, id: &str) -> Result<Value, ArtifactError> {
        let record = self
            .get(id)
            .ok_or_else(|| ArtifactError::NotFound(id.to_string()))?;
        let size = record["size"].as_u64().unwrap_or(0);
        let mut stat = record.clone();
        stat["available"] = json!(record["available"]);
        stat["chunkSize"] = json!(self.chunk_size);
        stat["chunkCount"] = json!(std::cmp::max(1, size.div_ceil(self.chunk_size)));
        stat["downloaded"] = json!(record["available"]);
        Ok(stat)
    }

    pub fn list(&self, session_id: Option<&str>) -> Vec<Value> {
        let mut out: Vec<Value> = self
            .index
            .values()
            .filter_map(|record| {
                let id = record.get("id").and_then(Value::as_str)?;
                let record = self.get(id)?;
                if let Some(session) = session_id {
                    if record.get("sessionId").and_then(Value::as_str) != Some(session) {
                        return None;
                    }
                }
                Some(record)
            })
            .collect();
        // 按 createdAt 升序；同一时刻用 id 兜底，保证顺序确定。
        out.sort_by(|left, right| {
            let left_key = (
                left["createdAt"].as_str().unwrap_or("").to_string(),
                left["id"].as_str().unwrap_or("").to_string(),
            );
            let right_key = (
                right["createdAt"].as_str().unwrap_or("").to_string(),
                right["id"].as_str().unwrap_or("").to_string(),
            );
            left_key.cmp(&right_key)
        });
        out
    }

    fn read_blob(&self, id: &str, offset: u64, length: u64) -> Result<Vec<u8>, ArtifactError> {
        let record = self
            .get(id)
            .ok_or_else(|| ArtifactError::NotFound(id.to_string()))?;
        let blob_path = record
            .get("blobPath")
            .and_then(Value::as_str)
            .map(|path| path.to_string())
            .unwrap_or_default();
        if !Path::new(&blob_path).exists() {
            // 绝不返回空内容冒充成果：调用方要把 available=false 展示为「源不可用」。
            return Err(ArtifactError::Unavailable(id.to_string()));
        }
        use std::io::{Read, Seek, SeekFrom};
        let size = record["size"].as_u64().unwrap_or(0);
        let remaining = size.saturating_sub(offset);
        let to_read = length.min(remaining);
        if to_read == 0 {
            return Ok(Vec::new());
        }
        let mut file = std::fs::File::open(&blob_path)
            .map_err(|error| ArtifactError::Io(error.to_string()))?;
        file.seek(SeekFrom::Start(offset))
            .map_err(|error| ArtifactError::Io(error.to_string()))?;
        let mut buffer = vec![0u8; to_read as usize];
        let read = file
            .read(&mut buffer)
            .map_err(|error| ArtifactError::Io(error.to_string()))?;
        buffer.truncate(read);
        Ok(buffer)
    }

    pub fn read_chunk(&self, id: &str, index: u64) -> Result<Value, ArtifactError> {
        let record = self.stat(id)?;
        let chunk_count = record["chunkCount"].as_u64().unwrap_or(1);
        if index >= chunk_count {
            return Err(ArtifactError::Validation(format!(
                "chunk index out of range: {index}"
            )));
        }
        let size = record["size"].as_u64().unwrap_or(0);
        let offset = index * self.chunk_size;
        let length = std::cmp::min(self.chunk_size, size.saturating_sub(offset));
        let data = self.read_blob(id, offset, length)?;
        Ok(json!({
            "artifactId": id,
            "index": index,
            "offset": offset,
            "length": length,
            "last": index == chunk_count - 1,
            "chunkCount": chunk_count,
            "sha256": record["sha256"],
            "data": data,
        }))
    }

    /// 批量读取（下载用）；`max_chunks` 防止一次拉太多。
    pub fn read_chunks(
        &self,
        id: &str,
        from_chunk: u64,
        max_chunks: u64,
    ) -> Result<Value, ArtifactError> {
        if max_chunks < 1 {
            return Err(ArtifactError::Validation(
                "maxChunks must be a positive integer".to_string(),
            ));
        }
        let record = self.stat(id)?;
        let chunk_count = record["chunkCount"].as_u64().unwrap_or(1);
        let end = std::cmp::min(chunk_count, from_chunk.saturating_add(max_chunks));
        let mut chunks = Vec::new();
        let mut index = from_chunk;
        while index < end {
            chunks.push(self.read_chunk(id, index)?);
            index += 1;
        }
        Ok(json!({
            "artifactId": id,
            "chunks": chunks,
            "nextChunk": end,
            "complete": end >= chunk_count,
            "chunkCount": chunk_count,
        }))
    }

    /// 任意区间读取（支持 Range 语义）。
    pub fn read_range(&self, id: &str, offset: u64, length: u64) -> Result<Vec<u8>, ArtifactError> {
        if length < 1 {
            return Err(ArtifactError::Validation(
                "length must be a positive integer".to_string(),
            ));
        }
        let record = self.stat(id)?;
        let size = record["size"].as_u64().unwrap_or(0);
        if offset >= size && size > 0 {
            return Err(ArtifactError::Validation(
                "offset beyond end of artifact".to_string(),
            ));
        }
        self.read_blob(id, offset, length)
    }

    /// 断点续传元数据：客户端报 receivedBytes，服务端告诉下一块与剩余量。
    pub fn resume_metadata(&self, id: &str, received_bytes: u64) -> Result<Value, ArtifactError> {
        let record = self.stat(id)?;
        let size = record["size"].as_u64().unwrap_or(0);
        let clamped = std::cmp::min(received_bytes, size);
        let chunk_count = record["chunkCount"].as_u64().unwrap_or(1);
        Ok(json!({
            "artifactId": id,
            "sha256": record["sha256"],
            "size": size,
            "chunkSize": self.chunk_size,
            "chunkCount": chunk_count,
            "receivedBytes": clamped,
            "nextChunk": std::cmp::min(chunk_count, clamped / self.chunk_size),
            "chunkOffset": clamped % self.chunk_size,
            "remainingBytes": size - clamped,
            "complete": clamped >= size,
            "available": record["available"],
        }))
    }

    /// 重新计算哈希，校验内容未损坏。
    pub fn verify(&self, id: &str) -> Result<Value, ArtifactError> {
        let record = self
            .get(id)
            .ok_or_else(|| ArtifactError::NotFound(id.to_string()))?;
        let blob_path = record
            .get("blobPath")
            .and_then(Value::as_str)
            .unwrap_or_default()
            .to_string();
        if !Path::new(&blob_path).exists() {
            return Ok(json!({
                "artifactId": id,
                "ok": false,
                "available": false,
                "reason": "blob-missing",
                "expected": record["sha256"],
            }));
        }
        let data =
            std::fs::read(&blob_path).map_err(|error| ArtifactError::Io(error.to_string()))?;
        let actual = sha256::digest_hex(&data);
        Ok(json!({
            "artifactId": id,
            "ok": actual == record["sha256"].as_str().unwrap_or_default(),
            "available": true,
            "expected": record["sha256"],
            "actual": actual,
            "size": record["size"],
        }))
    }

    /// 保存到客户端指定路径（按需复制，不镜像工作区）。
    pub fn copy_out(&self, id: &str, destination: &Path) -> Result<Value, ArtifactError> {
        let record = self
            .get(id)
            .ok_or_else(|| ArtifactError::NotFound(id.to_string()))?;
        if !record["available"].as_bool().unwrap_or(false) {
            return Err(ArtifactError::Unavailable(id.to_string()));
        }
        let blob_path = record
            .get("blobPath")
            .and_then(Value::as_str)
            .unwrap_or_default();
        if let Some(parent) = destination.parent() {
            std::fs::create_dir_all(parent)
                .map_err(|error| ArtifactError::Io(error.to_string()))?;
        }
        std::fs::copy(blob_path, destination)
            .map_err(|error| ArtifactError::Io(error.to_string()))?;
        Ok(json!({
            "artifactId": id,
            "destination": destination.to_string_lossy(),
            "size": record["size"],
        }))
    }

    /// 删除记录；**仅当没有其它成果引用同一 blob 时**才删内容。
    pub fn remove(&mut self, id: &str) -> Result<bool, ArtifactError> {
        let Some(record) = self.index.remove(id) else {
            return Ok(false);
        };
        self.save()?;
        let sha256 = record
            .get("sha256")
            .and_then(Value::as_str)
            .unwrap_or_default()
            .to_string();
        let still_used = self
            .index
            .values()
            .any(|other| other.get("sha256").and_then(Value::as_str) == Some(sha256.as_str()));
        if !still_used {
            let path = self.blob_path(&sha256);
            if path.exists() {
                let _ = std::fs::remove_file(path);
            }
        }
        Ok(true)
    }
}
