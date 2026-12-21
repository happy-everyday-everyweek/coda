//! 适配器宿主与 Mock 适配器（CORE-106 / AGT-101）。
//!
//! 适配器只做两件事：把上游协议翻译成统一事件，把核心命令翻译成上游调用。
//! **不持久化会话权威状态**——那是 journal 的事；也不把原始帧直接发给 UI。
//!
//! Mock 适配器的存在意义：三种界面（TUI/GUI/Web）用同一套场景验证「相同输入 → 相同状态、
//! 相同事件语义」，不依赖任何真实 Agent 进程。它**不伪造真实能力**：能力声明来自构造参数，
//! 未声明的能力为 false。
use serde_json::{json, Value};

use crate::time::iso_from_unix_ms;

/// Mock 能力声明，与 Node `MOCK_CAPABILITIES` 逐字段一致。
pub fn mock_capabilities() -> Value {
    json!({
        "session": { "multiThread": false, "modelSwitch": true, "permissionMode": false, "resume": true, "persistentRequests": true },
        "thread": { "empty": true, "snapshot": false, "fork": true, "fromTurn": false, "nativeThreadId": true },
        "turn": { "start": true, "end": true, "interrupt": true, "steer": true, "queue": true, "trustedTerminal": true },
        "streaming": { "content": true, "reasoning": true, "toolOutput": true, "planText": true, "messageComplete": true },
        "tools": { "id": true, "start": true, "end": true, "output": true, "mcp": false, "dynamicCallback": false },
        "approvals": { "command": true, "fileRead": true, "fileWrite": true, "patch": false, "subagent": false, "nativeRequestId": true },
        "plan": { "todo": false, "structured": true, "executable": false, "questions": true },
        "subagent": { "lifecycle": false, "thread": false, "wait": false, "close": false, "fork": false },
        "context": { "system": true, "summary": false, "fullHandoff": false, "incrementalHandoff": false },
        "checkpoint": { "fileSnapshot": false, "sessionRollback": false, "consistent": false },
        "identity": { "thread": true, "turn": true, "entry": false, "request": true },
        "attachments": { "input": ["text"], "maxBytes": 1_048_576, "output": true },
    })
}

/// Mock 场景脚本，与 Node `DEFAULT_SCRIPT` 同形。
#[derive(Clone, Debug)]
pub struct MockScript {
    pub reasoning: Option<String>,
    pub plan: Option<String>,
    pub messages: Vec<String>,
    pub tool: Option<(String, Value)>,
    pub needs_approval: bool,
    pub approval_prompt: String,
    pub fail: bool,
    pub crash: bool,
}

impl Default for MockScript {
    fn default() -> Self {
        MockScript {
            reasoning: None,
            plan: None,
            messages: vec!["mock reply".to_string()],
            tool: None,
            needs_approval: false,
            approval_prompt: "允许执行 mock 工具吗？".to_string(),
            fail: false,
            crash: false,
        }
    }
}

impl MockScript {
    /// 从 JSON 读脚本（未给的字段用默认值）。
    pub fn from_json(value: &Value) -> Self {
        let mut script = MockScript::default();
        if let Some(reasoning) = value.get("reasoning").and_then(Value::as_str) {
            script.reasoning = Some(reasoning.to_string());
        }
        if let Some(plan) = value.get("plan").and_then(Value::as_str) {
            script.plan = Some(plan.to_string());
        }
        if let Some(messages) = value.get("messages").and_then(Value::as_array) {
            script.messages = messages
                .iter()
                .filter_map(|value| value.as_str().map(|text| text.to_string()))
                .collect();
        }
        if let Some(tool) = value.get("tool").filter(|value| value.is_object()) {
            script.tool = Some((
                tool.get("name")
                    .and_then(Value::as_str)
                    .unwrap_or("mock_tool")
                    .to_string(),
                tool.get("input").cloned().unwrap_or(json!({})),
            ));
        }
        script.needs_approval = value
            .get("needsApproval")
            .and_then(Value::as_bool)
            .unwrap_or(false);
        script.fail = value.get("fail").and_then(Value::as_bool).unwrap_or(false);
        script.crash = value.get("crash").and_then(Value::as_bool).unwrap_or(false);
        script
    }
}

/// 一次 `send` 的结果。
#[derive(Clone, Debug)]
pub struct MockSendOutcome {
    pub state: String,
    pub events: Vec<Value>,
    pub request_id: Option<String>,
    pub provider_turn_id: String,
    pub error: Option<Value>,
}

/// Mock 适配器：只产生事件，不碰存储。
#[derive(Debug)]
pub struct MockAdapter {
    instance_id: String,
    provider: String,
    version: String,
    environment: String,
    script: MockScript,
    session_id: Option<String>,
    provider_thread_id: Option<String>,
    turn_seq: u64,
    request_seq: u64,
    pending: Vec<String>,
    crashed: bool,
}

impl MockAdapter {
    pub fn new(instance_id: &str, script: MockScript) -> Self {
        MockAdapter {
            instance_id: instance_id.to_string(),
            provider: "mock".to_string(),
            version: "1.0.0".to_string(),
            environment: "host".to_string(),
            script,
            session_id: None,
            provider_thread_id: None,
            turn_seq: 0,
            request_seq: 0,
            pending: Vec::new(),
            crashed: false,
        }
    }

    pub fn instance_id(&self) -> &str {
        &self.instance_id
    }

    pub fn capabilities(&self) -> Value {
        mock_capabilities()
    }

    /// 无副作用的能力探测：返回声明，不改状态。
    pub fn probe(&self) -> Value {
        json!({
            "instanceId": self.instance_id,
            "provider": self.provider,
            "version": self.version,
            "environment": self.environment,
            "capabilities": self.capabilities(),
        })
    }

    pub fn create_session(
        &mut self,
        session_id: Option<&str>,
        now_ms: u64,
    ) -> Result<Value, String> {
        if self.crashed {
            return Err("mock adapter crashed".to_string());
        }
        let session_id = session_id
            .map(|value| value.to_string())
            .or_else(|| self.session_id.clone())
            .unwrap_or_else(|| format!("ses_{}", crate::next_id()));
        self.session_id = Some(session_id.clone());
        let thread = format!("mock-thread-{}", now_ms % 1_000_000);
        self.provider_thread_id = Some(thread.clone());
        Ok(json!({
            "sessionId": session_id,
            "providerThreadId": thread,
            "event": {
                "kind": "session",
                "sessionId": session_id,
                "payload": {
                    "sessionId": session_id,
                    "state": "idle",
                    "providerThreadId": thread,
                    "mock": true,
                },
            },
        }))
    }

    /// 发送一轮对话。事件序列与 Node `MockAdapter.send` 一致：
    /// turn(running) → status → [plan] → [reasoning] → [tool×2] → 消息增量 → 收尾消息 → turn(completed)。
    pub fn send(
        &mut self,
        session_id: &str,
        turn_id: &str,
        text: &str,
        now_ms: u64,
    ) -> Result<MockSendOutcome, String> {
        if self.crashed {
            return Err("mock adapter crashed".to_string());
        }
        self.session_id = Some(session_id.to_string());
        self.turn_seq += 1;
        let provider_turn_id = format!("mock-turn-{}", self.turn_seq);
        let mut events = Vec::new();
        let push = |kind: &str, payload: Value, events: &mut Vec<Value>| {
            events.push(json!({
                "kind": kind,
                "sessionId": session_id,
                "ts": iso_from_unix_ms(now_ms),
                "payload": payload,
            }));
        };

        push(
            "turn",
            json!({ "turnId": turn_id, "providerTurnId": provider_turn_id, "state": "running", "text": text, "mock": true }),
            &mut events,
        );
        push(
            "status",
            json!({ "state": "running", "providerTurnId": provider_turn_id, "mock": true }),
            &mut events,
        );

        if let Some(plan) = &self.script.plan {
            push(
                "plan",
                json!({ "text": plan, "turnId": turn_id, "mock": true }),
                &mut events,
            );
        }
        if let Some(reasoning) = &self.script.reasoning {
            push(
                "reasoning",
                json!({ "text": reasoning, "turnId": turn_id, "delta": false, "mock": true }),
                &mut events,
            );
        }
        if let Some((name, input)) = &self.script.tool {
            let tool_id = format!("mock-tool-{}", self.turn_seq);
            push(
                "tool",
                json!({ "toolId": tool_id, "name": name, "state": "started", "input": input, "turnId": turn_id, "mock": true }),
                &mut events,
            );
            push(
                "tool",
                json!({ "toolId": tool_id, "state": "finished", "output": "ok", "turnId": turn_id, "mock": true }),
                &mut events,
            );
        }

        if self.script.fail {
            let error = json!({ "message": "mock failure", "retryable": false });
            push(
                "turn",
                json!({ "turnId": turn_id, "providerTurnId": provider_turn_id, "state": "failed", "error": error, "mock": true }),
                &mut events,
            );
            return Ok(MockSendOutcome {
                state: "failed".to_string(),
                events,
                request_id: None,
                provider_turn_id,
                error: Some(error),
            });
        }

        if self.script.crash {
            self.crashed = true;
            push(
                "turn",
                json!({ "turnId": turn_id, "providerTurnId": provider_turn_id, "state": "unknown", "reason": "scripted crash", "mock": true }),
                &mut events,
            );
            // 崩溃时结果未知：不能报 completed，也不能报 failed。
            return Ok(MockSendOutcome {
                state: "unknown".to_string(),
                events,
                request_id: None,
                provider_turn_id,
                error: Some(json!({ "message": "scripted crash", "retryable": false })),
            });
        }

        if self.script.needs_approval {
            self.request_seq += 1;
            let request_id = format!("mock-request-{}", self.request_seq);
            self.pending.push(request_id.clone());
            push(
                "interaction",
                json!({
                    "requestId": request_id,
                    "interactionKind": "approval",
                    "state": "pending",
                    "turnId": turn_id,
                    "prompt": self.script.approval_prompt,
                    "options": [
                        { "id": "allow", "label": "允许" },
                        { "id": "deny", "label": "拒绝" },
                    ],
                    "mock": true,
                }),
                &mut events,
            );
            return Ok(MockSendOutcome {
                state: "awaiting_interaction".to_string(),
                events,
                request_id: Some(request_id),
                provider_turn_id,
                error: None,
            });
        }

        for chunk in &self.script.messages {
            push(
                "message",
                json!({ "role": "assistant", "text": chunk, "delta": true, "turnId": turn_id, "mock": true }),
                &mut events,
            );
        }
        // 收尾消息带完整文本且 delta=false：客户端按同一 message 覆盖为最终内容。
        push(
            "message",
            json!({
                "role": "assistant",
                "text": self.script.messages.join(""),
                "delta": false,
                "streaming": false,
                "complete": true,
                "turnId": turn_id,
                "mock": true,
            }),
            &mut events,
        );
        push(
            "turn",
            json!({ "turnId": turn_id, "providerTurnId": provider_turn_id, "state": "completed", "terminalConfidence": "confirmed", "mock": true }),
            &mut events,
        );

        Ok(MockSendOutcome {
            state: "completed".to_string(),
            events,
            request_id: None,
            provider_turn_id,
            error: None,
        })
    }

    /// 回答审批/提问；找不到就报错，**不伪造成功**。
    pub fn answer_interaction(&mut self, request_id: &str, answer: &str) -> Result<Value, String> {
        let index = self
            .pending
            .iter()
            .position(|existing| existing == request_id)
            .ok_or_else(|| format!("unknown mock interaction: {request_id}"))?;
        self.pending.remove(index);
        Ok(json!({
            "requestId": request_id,
            "answer": answer,
            "resolved": true,
        }))
    }

    pub fn crash(&mut self, reason: &str) -> Value {
        self.crashed = true;
        json!({ "crashed": true, "reason": reason })
    }

    pub fn pending_interactions(&self) -> Vec<String> {
        self.pending.clone()
    }
}

/// 适配器宿主：按 instanceId 管理多个适配器。
#[derive(Default)]
pub struct AdapterHost {
    adapters: Vec<MockAdapter>,
}

impl AdapterHost {
    pub fn new() -> Self {
        AdapterHost {
            adapters: Vec::new(),
        }
    }

    pub fn register(&mut self, adapter: MockAdapter) {
        self.adapters.push(adapter);
    }

    pub fn len(&self) -> usize {
        self.adapters.len()
    }

    pub fn is_empty(&self) -> bool {
        self.adapters.is_empty()
    }

    pub fn get_mut(&mut self, instance_id: &str) -> Option<&mut MockAdapter> {
        self.adapters
            .iter_mut()
            .find(|adapter| adapter.instance_id() == instance_id)
    }

    pub fn first_mut(&mut self) -> Option<&mut MockAdapter> {
        self.adapters.first_mut()
    }

    /// 能力矩阵：每个适配器的声明，供 `core.capabilityMatrix` 使用。
    pub fn capability_matrix(&self) -> Value {
        Value::Array(
            self.adapters
                .iter()
                .map(|adapter| {
                    let probe = adapter.probe();
                    json!({
                        "instanceId": probe["instanceId"],
                        "provider": probe["provider"],
                        "declaration": {
                            "provider": probe["provider"],
                            "version": probe["version"],
                            "capabilities": probe["capabilities"],
                        },
                    })
                })
                .collect(),
        )
    }
}
