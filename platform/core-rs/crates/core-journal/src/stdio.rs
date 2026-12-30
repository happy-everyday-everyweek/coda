//! stdio 传输层（NDJSON）。
//!
//! 对齐 Node `platform/core/index.mjs` 的 `runStdioCore`：
//! 一行一条 JSON-RPC 消息，一行一个响应；空行跳过。
//!
//! 三处容易做错的契约细节，这里刻意照抄 Node：
//! 1. **JSON 解析失败不退出进程**——回 `-32700` 后继续读下一行。客户端发错一行
//!    就把整条连接断掉，排障时根本拿不到后面的信息。
//! 2. 通知（无 `id`）**不产生任何输出**，不能写出空行或 `null`。
//! 3. 消息按到达顺序逐条处理，不并发——收据与事件日志的副作用必须可预测。
use std::io::{BufRead, Write};

use serde_json::Value;

use crate::rpc;
use crate::Journal;

/// 处理一行输入，返回需要写回的响应（`None` 表示这一行不产生输出）。
///
/// 这是传输层的纯函数核心：不碰进程 I/O，因此可以用字符串直接测。
pub fn handle_line(journal: &Journal, line: &str) -> Option<Value> {
    let text = line.trim();
    if text.is_empty() {
        return None;
    }
    match serde_json::from_str::<Value>(text) {
        Ok(message) => rpc::handle(journal, &message),
        Err(error) => Some(serde_json::json!({
            "jsonrpc": "2.0",
            "id": Value::Null,
            "error": {
                "code": rpc::errors::PARSE_ERROR,
                "message": format!("invalid JSON: {error}"),
            },
        })),
    }
}

/// 在给定的读写流上跑传输循环，直到输入结束。
///
/// 返回处理过的行数（不含空行），便于测试与诊断确认「确实读到了多少条」。
pub fn serve<R: BufRead, W: Write>(
    journal: &Journal,
    input: &mut R,
    output: &mut W,
) -> std::io::Result<usize> {
    let mut handled = 0;
    let mut line = String::new();
    loop {
        line.clear();
        let read = input.read_line(&mut line)?;
        if read == 0 {
            return Ok(handled);
        }
        if let Some(response) = handle_line(journal, &line) {
            // 一行一个响应：写完必须换行，否则客户端会把两条响应拼成一条。
            writeln!(output, "{response}")?;
            output.flush()?;
        }
        handled += 1;
    }
}
