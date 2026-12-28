"""Fluent Mastra-style hybrid workflow engine backed by Kompile Harness durable checkpoints."""

from __future__ import annotations

from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
from typing import Any, Callable, Dict, List, Optional, Tuple
from urllib.parse import quote


class WorkflowSuspend(Exception):
    """Raised by StepContext.suspend() to durably pause a hybrid workflow run."""

    def __init__(self, step_id: str, payload: Any = None):
        super().__init__(f"Workflow suspended at step {step_id}")
        self.step_id = step_id
        self.payload = payload


@dataclass
class StepContext:
    run_id: str
    step_id: str
    input: Any
    prev: Any
    resume_data: Any
    steps: Dict[str, Any]

    def suspend(self, payload: Any = None) -> None:
        raise WorkflowSuspend(self.step_id, payload)


class Workflow:
    """Fluent builder for hybrid client-driven workflows with durable harness persistence."""

    def __init__(self, workflow_id: str):
        if not workflow_id or not workflow_id.strip():
            raise ValueError("workflow_id is required")
        self.id = workflow_id.strip()
        self._nodes: List[Tuple[str, str, Any]] = []

    def then(self, step_id: str, fn: Callable[[StepContext], Any]) -> "Workflow":
        self._nodes.append(("seq", step_id, fn))
        return self

    def parallel(self, step_id: str, branches: Dict[str, Callable[[StepContext], Any]]) -> "Workflow":
        self._nodes.append(("parallel", step_id, dict(branches)))
        return self

    def branch(
        self,
        step_id: str,
        when: Callable[[StepContext], bool],
        then_fn: Callable[[StepContext], Any],
        else_fn: Optional[Callable[[StepContext], Any]] = None,
    ) -> "Workflow":
        self._nodes.append(("branch", step_id, (when, then_fn, else_fn)))
        return self

    def dowhile(
        self,
        step_id: str,
        body: Callable[[StepContext], Any],
        condition: Callable[[StepContext, Any, int], bool],
        max_iterations: int = 16,
    ) -> "Workflow":
        self._nodes.append(("dowhile", step_id, (body, condition, max_iterations)))
        return self

    def commit(self) -> "CommittedWorkflow":
        return CommittedWorkflow(self.id, list(self._nodes))


class CommittedWorkflow:
    def __init__(self, workflow_id: str, nodes: List[Tuple[str, str, Any]]):
        self.id = workflow_id
        self._nodes = nodes

    def run(self, client: Any, input_data: Any = None) -> Dict[str, Any]:
        snap = client.request(
            "POST",
            "/v1/workflows/runs/hybrid",
            {"workflowId": self.id, "input": {} if input_data is None else input_data},
        )
        return self._drive(client, snap, None)

    def resume(self, client: Any, run_id: str, resume_data: Any = None) -> Dict[str, Any]:
        snap = client.request(
            "POST",
            f"/v1/workflows/runs/{quote(run_id, safe='')}/resume",
            {"resumeData": {} if resume_data is None else resume_data},
        )
        return self._drive(client, snap, resume_data)

    def _drive(self, client: Any, snap: Dict[str, Any], active_resume_data: Any) -> Dict[str, Any]:
        run_id = snap["runId"]
        wf_input = snap.get("input")
        completed: Dict[str, Any] = {}
        prev: Any = wf_input

        for sid, state in (snap.get("steps") or {}).items():
            if state.get("status") == "completed":
                completed[sid] = state.get("output")
                prev = state.get("output")

        def make_ctx(step_id: str, cur_prev: Any = None) -> StepContext:
            return StepContext(
                run_id=run_id,
                step_id=step_id,
                input=wf_input,
                prev=prev if cur_prev is None else cur_prev,
                resume_data=active_resume_data,
                steps=dict(completed),
            )

        try:
            for kind, node_id, payload in self._nodes:
                if node_id in completed:
                    prev = completed[node_id]
                    continue

                if kind == "seq":
                    out = payload(make_ctx(node_id))
                elif kind == "parallel":
                    with ThreadPoolExecutor(max_workers=max(1, len(payload))) as pool:
                        futures = {
                            k: pool.submit(fn, make_ctx(k)) for k, fn in payload.items()
                        }
                        out = {k: fut.result() for k, fut in futures.items()}
                elif kind == "branch":
                    when_fn, then_fn, else_fn = payload
                    ctx = make_ctx(node_id)
                    if when_fn(ctx):
                        out = then_fn(ctx)
                    elif else_fn is not None:
                        out = else_fn(ctx)
                    else:
                        out = prev
                elif kind == "dowhile":
                    body_fn, cond_fn, max_iters = payload
                    iteration = 0
                    iter_out = prev
                    while iteration < max_iters:
                        ctx = make_ctx(node_id, iter_out)
                        iter_out = body_fn(ctx)
                        iteration += 1
                        if not cond_fn(ctx, iter_out, iteration):
                            break
                    out = iter_out
                else:
                    raise ValueError(f"Unsupported workflow node kind: {kind}")

                client.request(
                    "POST",
                    f"/v1/workflows/runs/{quote(run_id, safe='')}/checkpoint",
                    {"stepId": node_id, "status": "completed", "output": out},
                )
                completed[node_id] = out
                prev = out

            return client.request(
                "POST",
                f"/v1/workflows/runs/{quote(run_id, safe='')}/complete",
                {"output": prev},
            )
        except WorkflowSuspend as susp:
            return client.request(
                "POST",
                f"/v1/workflows/runs/{quote(run_id, safe='')}/suspend",
                {"stepId": susp.step_id, "payload": susp.payload},
            )
        except Exception as exc:
            return client.request(
                "POST",
                f"/v1/workflows/runs/{quote(run_id, safe='')}/complete",
                {"error": str(exc)},
            )
