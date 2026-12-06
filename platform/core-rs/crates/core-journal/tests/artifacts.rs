//! 成果服务（CORE-112）：内容寻址、分块读取、断点续传、缺失不伪造。
use std::path::PathBuf;

use core_journal::artifacts::{ArtifactStore, PutOptions};
use serde_json::json;

const NOW: &str = "2026-12-06T00:00:00.000Z";

fn temp_dir(name: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!("coda-art-{name}-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dir);
    std::fs::create_dir_all(&dir).expect("temp dir");
    dir
}

fn options(name: &str) -> PutOptions {
    PutOptions {
        name: name.to_string(),
        ..PutOptions::default()
    }
}

#[test]
fn content_is_addressed_by_hash_and_deduped() {
    let dir = temp_dir("dedupe");
    let mut store = ArtifactStore::open(&dir, 64 * 1024).expect("open");

    let first = store
        .put_buffer(b"hello artifact", options("a.txt"), NOW, None)
        .expect("put");
    let expected = core_journal::sha256::digest_hex(b"hello artifact");
    assert_eq!(first["sha256"], json!(expected));
    assert_eq!(first["size"], json!(14), "'hello artifact' 是 14 字节");
    assert_eq!(first["available"], json!(true));
    // blob 路径由 sha256 决定：sha 前两位做分片目录
    let expected_path = dir.join("blobs").join(&expected[..2]).join(&expected);
    assert!(expected_path.exists(), "blob 应按 sha256 落在分片目录下");
    assert_eq!(first["blobPath"], json!(expected_path.to_string_lossy()));

    // 同样内容再写一次：共享同一 blob，但各自有独立记录
    let second = store
        .put_buffer(b"hello artifact", options("b.txt"), NOW, None)
        .expect("put");
    assert_ne!(first["id"], second["id"], "同内容不同成果应有不同 id");
    assert_eq!(first["sha256"], second["sha256"]);

    // 删掉其中一个不该删掉共享内容
    assert!(store.remove(first["id"].as_str().unwrap()).expect("remove"));
    assert!(expected_path.exists(), "仍有成果引用该 blob，内容必须保留");
    assert!(store
        .remove(second["id"].as_str().unwrap())
        .expect("remove"));
    assert!(!expected_path.exists(), "最后一个引用删掉后内容才删除");

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn chunks_cover_the_whole_content_exactly() {
    let dir = temp_dir("chunks");
    // 故意用不能被 chunk 整除的长度，最后一块必须短一截
    let data: Vec<u8> = (0..1000u32).map(|index| (index % 256) as u8).collect();
    let mut store = ArtifactStore::open(&dir, 256).expect("open");
    let record = store
        .put_buffer(&data, options("blob.bin"), NOW, None)
        .expect("put");
    let id = record["id"].as_str().unwrap().to_string();
    assert_eq!(record["chunkCount"], json!(4), "1000 / 256 向上取整为 4");

    let mut joined = Vec::new();
    for index in 0..4u64 {
        let chunk = store.read_chunk(&id, index).expect("chunk");
        assert_eq!(chunk["index"], json!(index));
        let bytes: Vec<u8> = chunk["data"]
            .as_array()
            .expect("byte array")
            .iter()
            .map(|value| value.as_u64().unwrap() as u8)
            .collect();
        joined.extend_from_slice(&bytes);
        assert_eq!(chunk["last"], json!(index == 3));
    }
    assert_eq!(joined, data, "逐块拼接必须还原原文");

    // 越界块必须报错，而不是返回空内容
    assert!(store.read_chunk(&id, 4).is_err());

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn batch_read_reports_next_chunk_and_completion() {
    let dir = temp_dir("batch");
    let data = vec![7u8; 700];
    let mut store = ArtifactStore::open(&dir, 256).expect("open");
    let record = store
        .put_buffer(&data, options("big.bin"), NOW, None)
        .expect("put");
    let id = record["id"].as_str().unwrap().to_string();

    let batch = store.read_chunks(&id, 0, 2).expect("batch");
    assert_eq!(batch["chunks"].as_array().unwrap().len(), 2);
    assert_eq!(batch["nextChunk"], json!(2));
    assert_eq!(batch["complete"], json!(false));

    let rest = store.read_chunks(&id, 2, 16).expect("batch");
    assert_eq!(rest["complete"], json!(true));
    assert_eq!(rest["nextChunk"], json!(3));
    // maxChunks 至少为 1
    assert!(store.read_chunks(&id, 0, 0).is_err());

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn resume_metadata_tells_client_where_to_continue() {
    let dir = temp_dir("resume");
    let data = vec![1u8; 1000];
    let mut store = ArtifactStore::open(&dir, 256).expect("open");
    let record = store
        .put_buffer(&data, options("r.bin"), NOW, None)
        .expect("put");
    let id = record["id"].as_str().unwrap().to_string();

    let resume = store.resume_metadata(&id, 300).expect("resume");
    assert_eq!(resume["receivedBytes"], json!(300));
    assert_eq!(resume["nextChunk"], json!(1), "300 落在第 1 块");
    assert_eq!(resume["chunkOffset"], json!(44), "300 % 256");
    assert_eq!(resume["remainingBytes"], json!(700));
    assert_eq!(resume["complete"], json!(false));

    // 报超了要夹到 size，不能给出负的剩余量
    let over = store.resume_metadata(&id, 99_999).expect("resume");
    assert_eq!(over["receivedBytes"], json!(1000));
    assert_eq!(over["remainingBytes"], json!(0));
    assert_eq!(over["complete"], json!(true));

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn missing_blob_is_reported_not_faked() {
    let dir = temp_dir("missing");
    let mut store = ArtifactStore::open(&dir, 256).expect("open");
    let record = store
        .put_buffer(b"will vanish", options("gone.txt"), NOW, None)
        .expect("put");
    let id = record["id"].as_str().unwrap().to_string();
    let blob = PathBuf::from(record["blobPath"].as_str().unwrap());
    std::fs::remove_file(blob).expect("remove blob");

    // 绝不能返回空内容冒充成果：客户端要能区分「空」和「拿不到」
    let stat = store.stat(&id).expect("stat");
    assert_eq!(stat["available"], json!(false));
    assert_eq!(stat["size"], json!(11), "元数据里的 size 仍是真实大小");
    assert!(store.read_chunk(&id, 0).is_err(), "缺失时必须报错");
    assert!(store.copy_out(&id, &dir.join("out.txt")).is_err());
    let verified = store.verify(&id).expect("verify");
    assert_eq!(verified["ok"], json!(false));
    assert_eq!(verified["available"], json!(false));
    assert_eq!(verified["reason"], json!("blob-missing"));

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn verify_detects_corrupted_content() {
    let dir = temp_dir("corrupt");
    let mut store = ArtifactStore::open(&dir, 256).expect("open");
    let record = store
        .put_buffer(b"original bytes", options("c.bin"), NOW, None)
        .expect("put");
    let id = record["id"].as_str().unwrap().to_string();
    let blob = PathBuf::from(record["blobPath"].as_str().unwrap());

    let ok = store.verify(&id).expect("verify");
    assert_eq!(ok["ok"], json!(true));

    // 同样长度、不同内容：哈希必须变，不能只看 size
    std::fs::write(blob, b"tampered bytes").expect("tamper");
    let bad = store.verify(&id).expect("verify");
    assert_eq!(bad["ok"], json!(false));
    assert_eq!(bad["available"], json!(true));
    assert_ne!(bad["actual"], bad["expected"]);

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn index_survives_reopen() {
    let dir = temp_dir("reopen");
    let id;
    {
        let mut store = ArtifactStore::open(&dir, 256).expect("open");
        let record = store
            .put_buffer(b"persisted", options("p.txt"), NOW, None)
            .expect("put");
        id = record["id"].as_str().unwrap().to_string();
    }
    // 重新打开：索引必须从磁盘恢复，否则重启后客户端看不到任何成果
    let store = ArtifactStore::open(&dir, 256).expect("reopen");
    let record = store.get(&id).expect("record survives reopen");
    assert_eq!(record["name"], json!("p.txt"));
    assert_eq!(record["available"], json!(true));
    assert_eq!(store.list(None).len(), 1);

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn put_file_streams_and_keeps_basename() {
    let dir = temp_dir("putfile");
    let source = dir.join("report.txt");
    std::fs::write(&source, b"file contents").expect("write");
    let mut store = ArtifactStore::open(&dir, 256).expect("open");
    // 名字留空时用文件名，避免所有文件都叫 "artifact"
    let record = store
        .put_file(&source, PutOptions::default(), NOW, None)
        .expect("put_file");
    assert_eq!(record["name"], json!("report.txt"));
    assert_eq!(record["size"], json!(13));
    assert_eq!(
        record["sha256"],
        json!(core_journal::sha256::digest_hex(b"file contents"))
    );
    // 目录不是普通文件，必须拒绝
    assert!(store
        .put_file(&dir, PutOptions::default(), NOW, None)
        .is_err());

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn list_filters_by_session_and_orders_by_created_at() {
    let dir = temp_dir("list");
    let mut store = ArtifactStore::open(&dir, 256).expect("open");
    let mut first = options("a.txt");
    first.session_id = Some("s_1".to_string());
    store
        .put_buffer(b"a", first, "2026-12-06T00:00:00.000Z", None)
        .expect("put");
    let mut second = options("b.txt");
    second.session_id = Some("s_2".to_string());
    store
        .put_buffer(b"b", second, "2026-12-06T00:00:01.000Z", None)
        .expect("put");
    let mut third = options("c.txt");
    third.session_id = Some("s_1".to_string());
    store
        .put_buffer(b"c", third, "2026-12-06T00:00:02.000Z", None)
        .expect("put");

    assert_eq!(store.list(None).len(), 3);
    let session = store.list(Some("s_1"));
    assert_eq!(session.len(), 2);
    assert_eq!(session[0]["name"], json!("a.txt"));
    assert_eq!(session[1]["name"], json!("c.txt"), "按 createdAt 升序");

    let _ = std::fs::remove_dir_all(&dir);
}

#[test]
fn journal_projection_tracks_artifacts() {
    let dir = temp_dir("journal");
    let data_dir = dir.join("core");
    let mut journal = core_journal::Journal::open(&data_dir).expect("journal");
    let mut store = ArtifactStore::open(&dir, 256).expect("open");
    let mut opts = options("tracked.txt");
    opts.session_id = Some("s_1".to_string());
    let record = store
        .put_buffer(b"tracked", opts, NOW, Some(&mut journal))
        .expect("put");
    let id = record["id"].as_str().unwrap().to_string();

    // 成果写文件不产生对话事件，但列表查询必须看得到
    let listed = journal.list_artifacts("s_1").expect("list");
    assert_eq!(listed.len(), 1);
    assert_eq!(listed[0]["id"], json!(id));
    assert_eq!(listed[0]["sha256"], record["sha256"]);
    // 直接读投影同样一致
    let single = journal
        .object_json("artifact", &id)
        .expect("read")
        .expect("exists");
    assert_eq!(single["name"], json!("tracked.txt"));

    let _ = std::fs::remove_dir_all(&dir);
}
