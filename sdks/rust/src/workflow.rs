use crate::http::HttpError;
use crate::Kompile;
use serde_json::{json, Map, Value};
use std::collections::HashMap;
use std::sync::Arc;

pub enum StepOutcome {
    Output(Value),
    Suspend(Value),
    Error(String),
}

#[derive(Clone)]
pub struct StepContext {
    pub run_id: String,
    pub step_id: String,
    pub input: Value,
    pub prev: Value,
    pub resume_data: Option<Value>,
    pub steps: HashMap<String, Value>,
}

pub type StepFn = Arc<dyn Fn(&StepContext) -> StepOutcome + Send + Sync>;

enum WorkflowNode {
    Seq {
        id: String,
        fn_box: StepFn,
    },
    Parallel {
        id: String,
        branches: Vec<(String, StepFn)>,
    },
    Branch {
        id: String,
        when: Arc<dyn Fn(&StepContext) -> bool + Send + Sync>,
        then_fn: StepFn,
        else_fn: Option<StepFn>,
    },
}

/// Mastra-style fluent hybrid workflow executed natively in Rust while persisting durable
/// step checkpoints and suspend/resume state inside the Kompile Harness.
pub struct HybridWorkflow {
    pub id: String,
    nodes: Vec<WorkflowNode>,
}

impl HybridWorkflow {
    pub fn new(id: impl Into<String>) -> Self {
        Self {
            id: id.into(),
            nodes: Vec::new(),
        }
    }

    pub fn then<F>(mut self, step_id: impl Into<String>, f: F) -> Self
    where
        F: Fn(&StepContext) -> StepOutcome + Send + Sync + 'static,
    {
        self.nodes.push(WorkflowNode::Seq {
            id: step_id.into(),
            fn_box: Arc::new(f),
        });
        self
    }

    pub fn parallel(mut self, step_id: impl Into<String>, branches: Vec<(String, StepFn)>) -> Self {
        self.nodes.push(WorkflowNode::Parallel {
            id: step_id.into(),
            branches,
        });
        self
    }

    pub fn branch<W, T>(
        mut self,
        step_id: impl Into<String>,
        when: W,
        then_fn: T,
        else_fn: Option<StepFn>,
    ) -> Self
    where
        W: Fn(&StepContext) -> bool + Send + Sync + 'static,
        T: Fn(&StepContext) -> StepOutcome + Send + Sync + 'static,
    {
        self.nodes.push(WorkflowNode::Branch {
            id: step_id.into(),
            when: Arc::new(when),
            then_fn: Arc::new(then_fn),
            else_fn,
        });
        self
    }

    pub fn run(&self, client: &Kompile, input: Value) -> Result<Value, HttpError> {
        let snap = client.request(
            "POST",
            "/v1/workflows/runs/hybrid",
            Some(&json!({ "workflowId": self.id, "input": input })),
        )?;
        self.drive(client, snap, None)
    }

    pub fn resume(&self, client: &Kompile, run_id: &str, resume_data: Value) -> Result<Value, HttpError> {
        let snap = client.request(
            "POST",
            &format!("/v1/workflows/runs/{run_id}/resume"),
            Some(&json!({ "resumeData": resume_data })),
        )?;
        self.drive(client, snap, Some(resume_data))
    }

    fn drive(&self, client: &Kompile, snap: Value, active_resume: Option<Value>) -> Result<Value, HttpError> {
        let run_id = snap
            .get("runId")
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .to_string();
        let input = snap.get("input").cloned().unwrap_or_else(|| json!({}));
        let mut completed: HashMap<String, Value> = HashMap::new();
        let mut prev = input.clone();

        if let Some(steps_obj) = snap.get("steps").and_then(|v| v.as_object()) {
            for (sid, st) in steps_obj {
                if st.get("status").and_then(|v| v.as_str()) == Some("completed") {
                    let out = st.get("output").cloned().unwrap_or(Value::Null);
                    completed.insert(sid.clone(), out.clone());
                    prev = out;
                }
            }
        }

        for node in &self.nodes {
            let node_id = match node {
                WorkflowNode::Seq { id, .. }
                | WorkflowNode::Parallel { id, .. }
                | WorkflowNode::Branch { id, .. } => id.clone(),
            };
            if let Some(existing) = completed.get(&node_id) {
                prev = existing.clone();
                continue;
            }

            let ctx = StepContext {
                run_id: run_id.clone(),
                step_id: node_id.clone(),
                input: input.clone(),
                prev: prev.clone(),
                resume_data: active_resume.clone(),
                steps: completed.clone(),
            };

            let outcome = match node {
                WorkflowNode::Seq { fn_box, .. } => fn_box(&ctx),
                WorkflowNode::Parallel { branches, .. } => {
                    let mut handles = Vec::with_capacity(branches.len());
                    for (name, f) in branches {
                        let b_name = name.clone();
                        let b_fn = Arc::clone(f);
                        let mut b_ctx = ctx.clone();
                        b_ctx.step_id = b_name.clone();
                        handles.push((
                            b_name,
                            std::thread::spawn(move || b_fn(&b_ctx)),
                        ));
                    }
                    let mut merged = Map::new();
                    let mut err_or_susp: Option<StepOutcome> = None;
                    for (name, h) in handles {
                        match h.join() {
                            Ok(StepOutcome::Output(v)) => {
                                merged.insert(name, v);
                            }
                            Ok(other) => {
                                if err_or_susp.is_none() {
                                    err_or_susp = Some(other);
                                }
                            }
                            Err(_) => {
                                if err_or_susp.is_none() {
                                    err_or_susp = Some(StepOutcome::Error(format!(
                                        "Parallel branch '{name}' panicked"
                                    )));
                                }
                            }
                        }
                    }
                    err_or_susp.unwrap_or(StepOutcome::Output(Value::Object(merged)))
                }
                WorkflowNode::Branch {
                    when,
                    then_fn,
                    else_fn,
                    ..
                } => {
                    if when(&ctx) {
                        then_fn(&ctx)
                    } else if let Some(ef) = else_fn {
                        ef(&ctx)
                    } else {
                        StepOutcome::Output(prev.clone())
                    }
                }
            };

            match outcome {
                StepOutcome::Output(out) => {
                    client.request(
                        "POST",
                        &format!("/v1/workflows/runs/{run_id}/checkpoint"),
                        Some(&json!({ "stepId": node_id, "status": "completed", "output": out })),
                    )?;
                    completed.insert(node_id, out.clone());
                    prev = out;
                }
                StepOutcome::Suspend(payload) => {
                    return client.request(
                        "POST",
                        &format!("/v1/workflows/runs/{run_id}/suspend"),
                        Some(&json!({ "stepId": node_id, "payload": payload })),
                    );
                }
                StepOutcome::Error(err) => {
                    return client.request(
                        "POST",
                        &format!("/v1/workflows/runs/{run_id}/complete"),
                        Some(&json!({ "error": err })),
                    );
                }
            }
        }

        client.request(
            "POST",
            &format!("/v1/workflows/runs/{run_id}/complete"),
            Some(&json!({ "output": prev })),
        )
    }
}
