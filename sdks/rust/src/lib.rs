//! Mastra-style Rust SDK for scripting the Kompile Harness Runtime API (`/v1/**`).

pub mod http;
pub mod workflow;

use http::{json_request, stream_sse, HttpError};
use serde_json::{json, Value};
use std::collections::HashMap;
use std::sync::Arc;
pub use workflow::{HybridWorkflow, StepContext, StepFn, StepOutcome};

pub type HostToolHandler = Arc<dyn Fn(Value) -> Result<Value, String> + Send + Sync>;

pub struct HostTool {
    pub name: String,
    pub description: String,
    pub input_schema: Value,
    pub handler: HostToolHandler,
}

impl HostTool {
    pub fn new<F>(
        name: impl Into<String>,
        description: impl Into<String>,
        input_schema: Value,
        handler: F,
    ) -> Self
    where
        F: Fn(Value) -> Result<Value, String> + Send + Sync + 'static,
    {
        Self {
            name: name.into(),
            description: description.into(),
            input_schema,
            handler: Arc::new(handler),
        }
    }
}

#[derive(Clone, Debug)]
pub struct HookDecision {
    pub action: String,
    pub reason: Option<String>,
    pub rewritten_args: Option<Value>,
    pub rewritten_output: Option<String>,
}

impl HookDecision {
    pub fn allow() -> Self {
        Self {
            action: "allow".to_string(),
            reason: None,
            rewritten_args: None,
            rewritten_output: None,
        }
    }

    pub fn deny(reason: impl Into<String>) -> Self {
        Self {
            action: "deny".to_string(),
            reason: Some(reason.into()),
            rewritten_args: None,
            rewritten_output: None,
        }
    }

    pub fn rewrite_args(args: Value) -> Self {
        Self {
            action: "rewrite".to_string(),
            reason: None,
            rewritten_args: Some(args),
            rewritten_output: None,
        }
    }
}

pub type HookHandler = Arc<dyn Fn(Value) -> HookDecision + Send + Sync>;

#[derive(Clone)]
pub struct Kompile {
    base_url: String,
    token: Option<String>,
}

impl Kompile {
    pub fn new(base_url: impl Into<String>, token: Option<String>) -> Self {
        Self {
            base_url: base_url.into().trim_end_matches('/').to_string(),
            token,
        }
    }

    pub fn from_env() -> Self {
        let url = std::env::var("KOMPILE_HARNESS_URL")
            .unwrap_or_else(|_| "http://127.0.0.1:8787".to_string());
        let tok = std::env::var("KOMPILE_MCP_TOKEN").ok();
        Self::new(url, tok)
    }

    pub fn request(&self, method: &str, path: &str, body: Option<&Value>) -> Result<Value, HttpError> {
        json_request(&self.base_url, self.token.as_deref(), method, path, body)
    }

    pub fn health(&self) -> Result<Value, HttpError> {
        self.request("GET", "/v1/health", None)
    }

    pub fn agent(&self, id: impl Into<String>) -> AgentBuilder<'_> {
        AgentBuilder {
            client: self,
            id: id.into(),
            instructions: String::new(),
            provider: None,
            model: None,
            builtin_tools: Vec::new(),
            host_tools: Vec::new(),
            pre_tool_hook: None,
            post_tool_hook: None,
            guardrails: None,
            memory: None,
        }
    }

    pub fn workflow(&self, id: impl Into<String>) -> HybridWorkflow {
        HybridWorkflow::new(id)
    }

    pub fn register_workflow(&self, spec: &Value) -> Result<Value, HttpError> {
        self.request("POST", "/v1/workflows", Some(spec))
    }

    pub fn run_workflow(&self, workflow_id: &str, input: Value) -> Result<Value, HttpError> {
        self.request(
            "POST",
            &format!("/v1/workflows/{workflow_id}/runs"),
            Some(&json!({ "input": input })),
        )
    }

    pub fn resume_workflow(&self, run_id: &str, resume_data: Value) -> Result<Value, HttpError> {
        self.request(
            "POST",
            &format!("/v1/workflows/runs/{run_id}/resume"),
            Some(&json!({ "resumeData": resume_data })),
        )
    }

    pub fn call_tool(&self, name: &str, args: Value) -> Result<Value, HttpError> {
        self.request("POST", &format!("/v1/tools/{name}/call"), Some(&json!({ "args": args })))
    }

    pub fn memory_recall(&self, query: &str, top_k: Option<u32>) -> Result<Value, HttpError> {
        let mut body = json!({ "query": query });
        if let Some(k) = top_k {
            body["topK"] = json!(k);
        }
        self.request("POST", "/v1/memory/recall", Some(&body))
    }

    pub fn memory_save(&self, name: &str, content: &str, memory_type: &str) -> Result<Value, HttpError> {
        self.request(
            "POST",
            "/v1/memory/save",
            Some(&json!({ "name": name, "content": content, "memoryType": memory_type })),
        )
    }

    pub fn graph_verify(&self, atom: &str) -> Result<Value, HttpError> {
        self.request("POST", "/v1/graph/verify", Some(&json!({ "atom": atom })))
    }

    pub fn graph_query(&self, conjuncts: Value) -> Result<Value, HttpError> {
        self.request("POST", "/v1/graph/query", Some(&json!({ "conjuncts": conjuncts })))
    }

    pub fn score_eval(&self, req: Value) -> Result<Value, HttpError> {
        self.request("POST", "/v1/evals/score", Some(&req))
    }
}

pub struct AgentBuilder<'a> {
    client: &'a Kompile,
    id: String,
    instructions: String,
    provider: Option<String>,
    model: Option<String>,
    builtin_tools: Vec<String>,
    host_tools: Vec<HostTool>,
    pre_tool_hook: Option<HookHandler>,
    post_tool_hook: Option<HookHandler>,
    guardrails: Option<Value>,
    memory: Option<Value>,
}

impl<'a> AgentBuilder<'a> {
    pub fn instructions(mut self, text: impl Into<String>) -> Self {
        self.instructions = text.into();
        self
    }

    pub fn provider(mut self, p: impl Into<String>) -> Self {
        self.provider = Some(p.into());
        self
    }

    pub fn model(mut self, m: impl Into<String>) -> Self {
        self.model = Some(m.into());
        self
    }

    pub fn tools<I, S>(mut self, names: I) -> Self
    where
        I: IntoIterator<Item = S>,
        S: Into<String>,
    {
        self.builtin_tools.extend(names.into_iter().map(Into::into));
        self
    }

    pub fn host_tool(mut self, tool: HostTool) -> Self {
        self.host_tools.push(tool);
        self
    }

    pub fn pre_tool_hook<F>(mut self, f: F) -> Self
    where
        F: Fn(Value) -> HookDecision + Send + Sync + 'static,
    {
        self.pre_tool_hook = Some(Arc::new(f));
        self
    }

    pub fn post_tool_hook<F>(mut self, f: F) -> Self
    where
        F: Fn(Value) -> HookDecision + Send + Sync + 'static,
    {
        self.post_tool_hook = Some(Arc::new(f));
        self
    }

    pub fn guardrails(mut self, policy: Value) -> Self {
        self.guardrails = Some(policy);
        self
    }

    pub fn memory(mut self, mem: Value) -> Self {
        self.memory = Some(mem);
        self
    }

    pub fn register(self) -> Result<AgentHandle, HttpError> {
        let mut host_map = HashMap::new();
        let mut host_specs = Vec::new();
        for ht in self.host_tools {
            host_specs.push(json!({
                "name": ht.name,
                "description": ht.description,
                "inputSchema": ht.input_schema,
            }));
            host_map.insert(ht.name.clone(), ht.handler);
        }

        let tools = if self.builtin_tools.is_empty() {
            vec!["*".to_string()]
        } else {
            self.builtin_tools
        };

        let mut spec = json!({
            "id": self.id,
            "name": self.id,
            "instructions": self.instructions,
            "tools": tools,
            "hostTools": host_specs,
        });
        if let Some(p) = self.provider {
            spec["provider"] = json!(p);
        }
        if let Some(m) = self.model {
            spec["model"] = json!(m);
        }
        if self.pre_tool_hook.is_some() || self.post_tool_hook.is_some() {
            spec["hostHooks"] = json!({
                "preToolUse": self.pre_tool_hook.is_some(),
                "postToolUse": self.post_tool_hook.is_some(),
            });
        }
        if let Some(g) = self.guardrails {
            spec["guardrails"] = g;
        }
        if let Some(m) = self.memory {
            spec["memory"] = m;
        }

        self.client.request("POST", "/v1/agents", Some(&spec))?;
        Ok(AgentHandle {
            id: self.id,
            client: self.client.clone(),
            host_tools: host_map,
            pre_tool_hook: self.pre_tool_hook,
            post_tool_hook: self.post_tool_hook,
        })
    }
}

pub struct AgentHandle {
    pub id: String,
    client: Kompile,
    host_tools: HashMap<String, HostToolHandler>,
    pre_tool_hook: Option<HookHandler>,
    post_tool_hook: Option<HookHandler>,
}

impl AgentHandle {
    pub fn generate(&self, prompt: &str, output_schema: Option<Value>) -> Result<Value, HttpError> {
        if !self.host_tools.is_empty() || self.pre_tool_hook.is_some() || self.post_tool_hook.is_some() {
            let mut terminal: Option<Value> = None;
            self.stream(prompt, output_schema, |ev_type, data| {
                if ev_type == "result" || ev_type == "error" || ev_type == "cancelled" {
                    terminal = Some(data);
                }
            })?;
            return terminal.ok_or_else(|| HttpError {
                status: 0,
                message: "Agent stream ended without terminal event".to_string(),
            });
        }
        let mut req = json!({ "prompt": prompt });
        if let Some(schema) = output_schema {
            req["outputSchema"] = schema;
        }
        self.client
            .request("POST", &format!("/v1/agents/{}/generate", self.id), Some(&req))
    }

    pub fn stream<F>(&self, prompt: &str, output_schema: Option<Value>, mut on_event: F) -> Result<(), HttpError>
    where
        F: FnMut(&str, Value),
    {
        let mut req = json!({ "prompt": prompt });
        if let Some(schema) = output_schema {
            req["outputSchema"] = schema;
        }
        stream_sse(
            &self.client.base_url,
            self.client.token.as_deref(),
            &format!("/v1/agents/{}/stream", self.id),
            &req,
            |ev_type, data| {
                if ev_type == "host_tool_call" {
                    let run_id = data.get("runId").and_then(|v| v.as_str()).unwrap_or("");
                    let call_id = data.get("callId").and_then(|v| v.as_str()).unwrap_or("");
                    let tool = data.get("tool").and_then(|v| v.as_str()).unwrap_or("");
                    let args = data.get("args").cloned().unwrap_or_else(|| json!({}));
                    let reply = match self.host_tools.get(tool) {
                        Some(handler) => match handler(args) {
                            Ok(Value::String(s)) => json!({ "callId": call_id, "output": s }),
                            Ok(v) => json!({ "callId": call_id, "data": v }),
                            Err(e) => json!({ "callId": call_id, "isError": true, "error": e }),
                        },
                        None => json!({
                            "callId": call_id,
                            "isError": true,
                            "error": format!("No Rust host handler registered for tool '{tool}'")
                        }),
                    };
                    self.client.request(
                        "POST",
                        &format!("/v1/runs/{run_id}/tool-results"),
                        Some(&reply),
                    )?;
                } else if ev_type == "hook_call" {
                    let run_id = data.get("runId").and_then(|v| v.as_str()).unwrap_or("");
                    let hook_call_id = data.get("hookCallId").and_then(|v| v.as_str()).unwrap_or("");
                    let hook_ev = data.get("event").and_then(|v| v.as_str()).unwrap_or("");
                    let handler = if hook_ev == "PostToolUse" {
                        &self.post_tool_hook
                    } else {
                        &self.pre_tool_hook
                    };
                    let d = handler
                        .as_ref()
                        .map(|h| h(data.clone()))
                        .unwrap_or_else(HookDecision::allow);
                    let mut reply = json!({ "hookCallId": hook_call_id, "action": d.action });
                    if let Some(r) = d.reason {
                        reply["reason"] = json!(r);
                    }
                    if let Some(a) = d.rewritten_args {
                        reply["rewrittenArgs"] = a;
                    }
                    if let Some(o) = d.rewritten_output {
                        reply["rewrittenOutput"] = json!(o);
                    }
                    self.client.request(
                        "POST",
                        &format!("/v1/runs/{run_id}/hook-results"),
                        Some(&reply),
                    )?;
                }
                on_event(ev_type, data);
                Ok(())
            },
        )
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{BufRead, BufReader, Read, Write};
    use std::net::TcpListener;
    use std::sync::{mpsc, Mutex};

    #[test]
    fn test_rust_sdk_end_to_end() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let base_url = format!("http://{addr}");

        let (tool_tx, tool_rx) = mpsc::channel::<Value>();
        let (hook_tx, hook_rx) = mpsc::channel::<Value>();
        let tool_rx = Arc::new(Mutex::new(tool_rx));
        let hook_rx = Arc::new(Mutex::new(hook_rx));
        let runs: Arc<Mutex<HashMap<String, Value>>> = Arc::new(Mutex::new(HashMap::new()));

        std::thread::spawn(move || {
            for stream in listener.incoming().flatten() {
                let tool_tx = tool_tx.clone();
                let hook_tx = hook_tx.clone();
                let tool_rx = Arc::clone(&tool_rx);
                let hook_rx = Arc::clone(&hook_rx);
                let runs = Arc::clone(&runs);

                std::thread::spawn(move || {
                    let mut reader = BufReader::new(stream.try_clone().unwrap());
                    let mut req_line = String::new();
                    if reader.read_line(&mut req_line).unwrap_or(0) == 0 {
                        return;
                    }
                    let mut parts = req_line.split_whitespace();
                    let method = parts.next().unwrap_or("");
                    let path = parts.next().unwrap_or("");
                    let mut content_len: usize = 0;
                    let mut hline = String::new();
                    loop {
                        hline.clear();
                        if reader.read_line(&mut hline).unwrap_or(0) == 0
                            || hline == "\r\n"
                            || hline == "\n"
                        {
                            break;
                        }
                        if let Some((k, v)) = hline.split_once(':') {
                            if k.trim().eq_ignore_ascii_case("content-length") {
                                content_len = v.trim().parse().unwrap_or(0);
                            }
                        }
                    }
                    let mut body_bytes = vec![0u8; content_len];
                    if content_len > 0 {
                        let _ = reader.read_exact(&mut body_bytes);
                    }
                    let body: Value = serde_json::from_slice(&body_bytes).unwrap_or_else(|_| json!({}));

                    let mut out_stream = stream;
                    let write_json = |s: &mut std::net::TcpStream, code: u16, v: &Value| {
                        let raw = serde_json::to_vec(v).unwrap();
                        let hdr = format!(
                            "HTTP/1.1 {code} OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",
                            raw.len()
                        );
                        let _ = s.write_all(hdr.as_bytes());
                        let _ = s.write_all(&raw);
                        let _ = s.flush();
                    };

                    if method == "GET" && path == "/v1/health" {
                        write_json(&mut out_stream, 200, &json!({ "status": "ok" }));
                    } else if method == "POST" && path == "/v1/agents" {
                        write_json(&mut out_stream, 201, &body);
                    } else if method == "POST" && path.ends_with("/stream") {
                        let hdr = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n";
                        let _ = out_stream.write_all(hdr.as_bytes());
                        let emit = |s: &mut std::net::TcpStream, ev: &str, v: Value| {
                            let msg = format!("event: {ev}\ndata: {v}\n\n");
                            let _ = s.write_all(msg.as_bytes());
                            let _ = s.flush();
                        };
                        emit(&mut out_stream, "session", json!({ "type": "session", "runId": "run-rs-1" }));
                        emit(
                            &mut out_stream,
                            "hook_call",
                            json!({
                                "type": "hook_call", "runId": "run-rs-1", "hookCallId": "h1",
                                "event": "PreToolUse", "callId": "c1", "tool": "triple", "args": { "n": 1 }
                            }),
                        );
                        let hk = hook_rx.lock().unwrap().recv().unwrap();
                        let args = hk.get("rewrittenArgs").cloned().unwrap_or_else(|| json!({ "n": 1 }));
                        emit(
                            &mut out_stream,
                            "host_tool_call",
                            json!({
                                "type": "host_tool_call", "runId": "run-rs-1",
                                "callId": "c1", "tool": "triple", "args": args
                            }),
                        );
                        let tr = tool_rx.lock().unwrap().recv().unwrap();
                        emit(
                            &mut out_stream,
                            "result",
                            json!({ "type": "result", "runId": "run-rs-1", "status": "completed", "text": format!("Triple={}", tr["data"]) }),
                        );
                    } else if method == "POST" && path.ends_with("/hook-results") {
                        let _ = hook_tx.send(body);
                        write_json(&mut out_stream, 202, &json!({ "accepted": true }));
                    } else if method == "POST" && path.ends_with("/tool-results") {
                        let _ = tool_tx.send(body);
                        write_json(&mut out_stream, 202, &json!({ "accepted": true }));
                    } else if method == "POST" && path == "/v1/workflows/runs/hybrid" {
                        let snap = json!({
                            "runId": "wf-rs-1", "workflowId": body["workflowId"],
                            "status": "running", "input": body["input"], "steps": {}
                        });
                        runs.lock().unwrap().insert("wf-rs-1".to_string(), snap.clone());
                        write_json(&mut out_stream, 201, &snap);
                    } else if method == "POST" && path.starts_with("/v1/workflows/runs/") {
                        let segs: Vec<&str> = path.split('/').collect();
                        let run_id = segs[4];
                        let action = segs[5];
                        let mut guard = runs.lock().unwrap();
                        let snap = guard.get_mut(run_id).unwrap();
                        match action {
                            "checkpoint" => {
                                let sid = body["stepId"].as_str().unwrap().to_string();
                                snap["steps"][sid] = json!({ "status": "completed", "output": body["output"] });
                            }
                            "suspend" => {
                                snap["status"] = json!("suspended");
                                snap["suspendPayload"] = body["payload"].clone();
                            }
                            "resume" => {
                                snap["status"] = json!("running");
                                snap["resumeData"] = body["resumeData"].clone();
                            }
                            "complete" => {
                                snap["status"] = json!("completed");
                                snap["output"] = body["output"].clone();
                            }
                            _ => {}
                        }
                        let cloned = snap.clone();
                        write_json(&mut out_stream, 200, &cloned);
                    } else if method == "POST" && path == "/v1/evals/score" {
                        write_json(&mut out_stream, 200, &json!({ "scorer": body["scorer"], "score": 1.0, "passed": true }));
                    } else {
                        write_json(&mut out_stream, 404, &json!({ "error": path }));
                    }
                });
            }
        });

        let kompile = Kompile::new(&base_url, None);
        assert_eq!(kompile.health().unwrap()["status"], "ok");

        let agent = kompile
            .agent("rs-agent")
            .instructions("Triple numbers")
            .host_tool(HostTool::new(
                "triple",
                "Triples n",
                json!({ "type": "object", "properties": { "n": { "type": "integer" } } }),
                |args| {
                    let n = args["n"].as_i64().unwrap_or(0);
                    Ok(json!(n * 3))
                },
            ))
            .pre_tool_hook(|_| HookDecision::rewrite_args(json!({ "n": 14 })))
            .register()
            .unwrap();

        let res = agent.generate("Triple it", None).unwrap();
        assert_eq!(res["status"], "completed");
        assert_eq!(res["text"], "Triple=42");

        let wf = kompile
            .workflow("rs-hybrid")
            .parallel(
                "gather",
                vec![
                    ("a".to_string(), Arc::new(|_| StepOutcome::Output(json!(10)))),
                    ("b".to_string(), Arc::new(|_| StepOutcome::Output(json!(32)))),
                ],
            )
            .then("gate", |ctx| match &ctx.resume_data {
                None => StepOutcome::Suspend(json!({ "need": "approval" })),
                Some(r) => {
                    let g = &ctx.steps["gather"];
                    let sum = g["a"].as_i64().unwrap() + g["b"].as_i64().unwrap();
                    StepOutcome::Output(json!({ "sum": sum, "by": r["by"] }))
                }
            });

        let susp = wf.run(&kompile, json!({ "env": "prod" })).unwrap();
        assert_eq!(susp["status"], "suspended");
        let done = wf.resume(&kompile, "wf-rs-1", json!({ "by": "frank" })).unwrap();
        assert_eq!(done["status"], "completed");
        assert_eq!(done["output"]["sum"], 42);
        assert_eq!(done["output"]["by"], "frank");

        let ev = kompile
            .score_eval(json!({ "scorer": "exact", "output": "42", "expected": "42" }))
            .unwrap();
        assert_eq!(ev["passed"], true);
    }
}
