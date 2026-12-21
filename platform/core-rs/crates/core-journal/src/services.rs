//! 核心服务容器：把存储层与新接入的终端/成果/适配器声明绑在一起，
//! 供 RPC 分派使用。
//!
//! 分层的意图：`rpc` 只管消息契约，`services` 负责「哪些能力在当前进程里可用」。
//! 某个服务没接上时，对应方法要**明确报不可用**，不能悄悄返回空结果——
//! 客户端看到空列表会以为「确实没有终端/成果」，看到错误才会去修装配。
use serde_json::{json, Value};

use crate::artifacts::ArtifactStore;
use crate::terminal::TerminalService;
use crate::Journal;

/// 适配器声明（Agent 能力矩阵的输入）。
#[derive(Clone, Debug, Default)]
pub struct AdapterDeclaration {
    pub instance_id: String,
    pub provider: Option<String>,
    pub version: Option<String>,
    pub capabilities: Value,
}

impl AdapterDeclaration {
    pub fn to_json(&self) -> Value {
        json!({
            "instanceId": self.instance_id,
            "provider": self.provider,
            "declaration": {
                "provider": self.provider,
                "version": self.version,
                "capabilities": self.capabilities,
            },
        })
    }
}

pub struct CoreServices<'a> {
    pub journal: &'a Journal,
    pub terminal: Option<&'a TerminalService>,
    pub artifacts: Option<&'a ArtifactStore>,
    pub adapters: Vec<AdapterDeclaration>,
}

impl<'a> CoreServices<'a> {
    /// 只有存储层可用（早期装配或测试）。
    pub fn journal_only(journal: &'a Journal) -> Self {
        CoreServices {
            journal,
            terminal: None,
            artifacts: None,
            adapters: Vec::new(),
        }
    }

    pub fn with_terminal(mut self, terminal: &'a TerminalService) -> Self {
        self.terminal = Some(terminal);
        self
    }

    pub fn with_artifacts(mut self, artifacts: &'a ArtifactStore) -> Self {
        self.artifacts = Some(artifacts);
        self
    }

    pub fn with_adapters(mut self, adapters: Vec<AdapterDeclaration>) -> Self {
        self.adapters = adapters;
        self
    }

    /// 能力矩阵：每个适配器的 provider/version/capabilities。
    pub fn capability_matrix(&self) -> Value {
        Value::Array(
            self.adapters
                .iter()
                .map(AdapterDeclaration::to_json)
                .collect(),
        )
    }
}
