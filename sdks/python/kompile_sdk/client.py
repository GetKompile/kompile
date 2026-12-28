"""Zero-dependency Python client for the Kompile Harness Runtime API (/v1/**)."""

from __future__ import annotations

import http.client
import inspect
import json
import os
from dataclasses import dataclass
from typing import Any, Callable, Dict, Iterator, List, Optional, Sequence, Union
from urllib.parse import quote, urlparse

from .workflow import CommittedWorkflow


def _python_type_to_json_schema(ann: Any) -> Dict[str, Any]:
    if ann is str:
        return {"type": "string"}
    if ann is int:
        return {"type": "integer"}
    if ann is float:
        return {"type": "number"}
    if ann is bool:
        return {"type": "boolean"}
    if ann is list or getattr(ann, "__origin__", None) is list:
        return {"type": "array"}
    if ann is dict or getattr(ann, "__origin__", None) is dict:
        return {"type": "object"}
    return {"type": "string"}


def _infer_schema_from_callable(fn: Callable[..., Any]) -> Dict[str, Any]:
    sig = inspect.signature(fn)
    props: Dict[str, Any] = {}
    required: List[str] = []
    for name, param in sig.parameters.items():
        if name in ("self", "cls"):
            continue
        props[name] = _python_type_to_json_schema(param.annotation)
        if param.default is inspect.Parameter.empty:
            required.append(name)
    schema: Dict[str, Any] = {"type": "object", "properties": props}
    if required:
        schema["required"] = required
    return schema


def _normalize_output_schema(output_schema: Any) -> Optional[Dict[str, Any]]:
    if output_schema is None:
        return None
    if isinstance(output_schema, dict):
        return output_schema
    # Duck-type Pydantic v2 (model_json_schema) and v1 (schema)
    if hasattr(output_schema, "model_json_schema"):
        return output_schema.model_json_schema()
    if hasattr(output_schema, "schema"):
        return output_schema.schema()
    raise TypeError("output_schema must be a JSON Schema dict or Pydantic model class")


@dataclass
class HostTool:
    name: str
    description: str
    input_schema: Dict[str, Any]
    fn: Callable[..., Any]

    def execute(self, args: Dict[str, Any]) -> Any:
        return self.fn(**(args or {}))


def tool(
    fn: Optional[Callable[..., Any]] = None,
    *,
    name: Optional[str] = None,
    description: Optional[str] = None,
    input_schema: Optional[Dict[str, Any]] = None,
) -> Any:
    """Decorator turning a Python function into a Kompile Harness HostTool."""

    def wrap(target: Callable[..., Any]) -> HostTool:
        tool_name = (name or target.__name__).strip()
        desc = (description or inspect.getdoc(target) or "").strip()
        schema = input_schema or _infer_schema_from_callable(target)
        return HostTool(name=tool_name, description=desc, input_schema=schema, fn=target)

    if fn is not None:
        return wrap(fn)
    return wrap


class AgentHandle:
    def __init__(
        self,
        client: "Kompile",
        agent_id: str,
        host_tools: Dict[str, HostTool],
        pre_tool_hook: Optional[Callable[[Dict[str, Any]], Dict[str, Any]]] = None,
        post_tool_hook: Optional[Callable[[Dict[str, Any]], Dict[str, Any]]] = None,
    ):
        self._client = client
        self.id = agent_id
        self._host_tools = host_tools
        self._pre_tool_hook = pre_tool_hook
        self._post_tool_hook = post_tool_hook

    def generate(
        self,
        prompt: str,
        *,
        session_id: Optional[str] = None,
        thread_id: Optional[str] = None,
        resource_id: Optional[str] = None,
        output_schema: Any = None,
        guardrails: Optional[Dict[str, Any]] = None,
        memory: Optional[Dict[str, Any]] = None,
        max_steps: Optional[int] = None,
    ) -> Dict[str, Any]:
        if self._host_tools or self._pre_tool_hook or self._post_tool_hook:
            terminal: Optional[Dict[str, Any]] = None
            for ev in self.stream(
                prompt,
                session_id=session_id,
                thread_id=thread_id,
                resource_id=resource_id,
                output_schema=output_schema,
                guardrails=guardrails,
                memory=memory,
                max_steps=max_steps,
            ):
                if ev.get("type") in ("result", "error", "cancelled"):
                    terminal = ev
            if terminal is None:
                raise RuntimeError("Agent stream ended without a terminal event")
            return terminal

        payload = self._build_payload(
            prompt, session_id, thread_id, resource_id, output_schema, guardrails, memory, max_steps
        )
        return self._client.request("POST", f"/v1/agents/{quote(self.id, safe='')}/generate", payload)

    def stream(
        self,
        prompt: str,
        *,
        session_id: Optional[str] = None,
        thread_id: Optional[str] = None,
        resource_id: Optional[str] = None,
        output_schema: Any = None,
        guardrails: Optional[Dict[str, Any]] = None,
        memory: Optional[Dict[str, Any]] = None,
        max_steps: Optional[int] = None,
    ) -> Iterator[Dict[str, Any]]:
        payload = self._build_payload(
            prompt, session_id, thread_id, resource_id, output_schema, guardrails, memory, max_steps
        )
        for ev in self._client.stream_sse(f"/v1/agents/{quote(self.id, safe='')}/stream", payload):
            ev_type = ev.get("type")
            if ev_type == "host_tool_call":
                self._dispatch_host_tool(ev)
            elif ev_type == "hook_call":
                self._dispatch_hook(ev)
            yield ev

    def _build_payload(
        self, prompt, session_id, thread_id, resource_id, output_schema, guardrails, memory, max_steps
    ) -> Dict[str, Any]:
        payload: Dict[str, Any] = {"prompt": prompt}
        if session_id:
            payload["sessionId"] = session_id
        if thread_id:
            payload["threadId"] = thread_id
        if resource_id:
            payload["resourceId"] = resource_id
        schema = _normalize_output_schema(output_schema)
        if schema is not None:
            payload["outputSchema"] = schema
        if guardrails is not None:
            payload["guardrails"] = guardrails
        if memory is not None:
            payload["memory"] = memory
        if max_steps is not None:
            payload["maxSteps"] = max_steps
        return payload

    def _dispatch_host_tool(self, ev: Dict[str, Any]) -> None:
        run_id = str(ev.get("runId", ""))
        call_id = str(ev.get("callId", ""))
        tool_name = str(ev.get("tool", ""))
        ht = self._host_tools.get(tool_name)
        if ht is None:
            reply: Dict[str, Any] = {
                "callId": call_id,
                "isError": True,
                "error": f"No Python host handler registered for tool '{tool_name}'",
            }
        else:
            try:
                res = ht.execute(ev.get("args") or {})
                if isinstance(res, str):
                    reply = {"callId": call_id, "output": res}
                else:
                    reply = {"callId": call_id, "data": res}
            except Exception as exc:
                reply = {"callId": call_id, "isError": True, "error": str(exc)}
        self._client.request("POST", f"/v1/runs/{quote(run_id, safe='')}/tool-results", reply)

    def _dispatch_hook(self, ev: Dict[str, Any]) -> None:
        run_id = str(ev.get("runId", ""))
        hook_call_id = str(ev.get("hookCallId", ""))
        handler = self._post_tool_hook if ev.get("event") == "PostToolUse" else self._pre_tool_hook
        if handler is None:
            decision: Dict[str, Any] = {"action": "allow"}
        else:
            try:
                decision = handler(ev) or {"action": "allow"}
            except Exception as exc:
                decision = {"action": "deny", "reason": str(exc)}
        reply = {"hookCallId": hook_call_id, **decision}
        self._client.request("POST", f"/v1/runs/{quote(run_id, safe='')}/hook-results", reply)


class _ToolsFacade:
    def __init__(self, client: "Kompile"):
        self._c = client

    def list(self) -> Dict[str, Any]:
        return self._c.request("GET", "/v1/tools")

    def call(self, name: str, args: Optional[Dict[str, Any]] = None, session_id: Optional[str] = None) -> Dict[str, Any]:
        return self._c.request("POST", f"/v1/tools/{quote(name, safe='')}/call", {"args": args or {}, "sessionId": session_id})


class _WorkflowsFacade:
    def __init__(self, client: "Kompile"):
        self._c = client

    def register(self, spec: Dict[str, Any]) -> Dict[str, Any]:
        return self._c.request("POST", "/v1/workflows", spec)

    def list(self) -> Dict[str, Any]:
        return self._c.request("GET", "/v1/workflows")

    def run(self, workflow_id: str, input_data: Any = None) -> Dict[str, Any]:
        return self._c.request("POST", f"/v1/workflows/{quote(workflow_id, safe='')}/runs", {"input": input_data})

    def resume(self, run_id: str, resume_data: Any = None) -> Dict[str, Any]:
        return self._c.request("POST", f"/v1/workflows/runs/{quote(run_id, safe='')}/resume", {"resumeData": resume_data})

    def get_run(self, run_id: str) -> Dict[str, Any]:
        return self._c.request("GET", f"/v1/workflows/runs/{quote(run_id, safe='')}")

    def run_hybrid(self, workflow: CommittedWorkflow, input_data: Any = None) -> Dict[str, Any]:
        return workflow.run(self._c, input_data)

    def resume_hybrid(self, workflow: CommittedWorkflow, run_id: str, resume_data: Any = None) -> Dict[str, Any]:
        return workflow.resume(self._c, run_id, resume_data)


class _MemoryFacade:
    def __init__(self, client: "Kompile"):
        self._c = client

    def list(self, scope: Optional[str] = None) -> Dict[str, Any]:
        path = f"/v1/memory?scope={quote(scope, safe='')}" if scope else "/v1/memory"
        return self._c.request("GET", path)

    def recall(self, query: str, *, top_k: Optional[int] = None, include_harnesses: bool = False, include_peers: bool = False) -> Dict[str, Any]:
        body: Dict[str, Any] = {"query": query, "includeHarnesses": include_harnesses, "includePeers": include_peers}
        if top_k is not None:
            body["topK"] = top_k
        return self._c.request("POST", "/v1/memory/recall", body)

    def save(self, name: str, content: str, *, memory_type: str = "project", scope: str = "project", tags: Optional[List[str]] = None) -> Dict[str, Any]:
        body: Dict[str, Any] = {"name": name, "content": content, "memoryType": memory_type, "scope": scope}
        if tags:
            body["tags"] = tags
        return self._c.request("POST", "/v1/memory/save", body)

    def search(self, query: str, top_k: Optional[int] = None) -> Dict[str, Any]:
        body: Dict[str, Any] = {"query": query}
        if top_k is not None:
            body["topK"] = top_k
        return self._c.request("POST", "/v1/memory/search", body)


class _GraphFacade:
    def __init__(self, client: "Kompile"):
        self._c = client

    def verify(self, atom: str, fact_sheet_id: Optional[str] = None) -> Dict[str, Any]:
        return self._c.request("POST", "/v1/graph/verify", {"atom": atom, "factSheetId": fact_sheet_id})

    def query(self, conjuncts: List[Dict[str, Any]], fact_sheet_id: Optional[str] = None) -> Dict[str, Any]:
        return self._c.request("POST", "/v1/graph/query", {"conjuncts": conjuncts, "factSheetId": fact_sheet_id})

    def explain(self, atom: str, fact_sheet_id: Optional[str] = None) -> Dict[str, Any]:
        return self._c.request("POST", "/v1/graph/explain", {"atom": atom, "factSheetId": fact_sheet_id})


class _RagFacade:
    def __init__(self, client: "Kompile"):
        self._c = client

    def search(self, query: str, top_k: Optional[int] = None) -> Dict[str, Any]:
        body: Dict[str, Any] = {"query": query}
        if top_k is not None:
            body["topK"] = top_k
        return self._c.request("POST", "/v1/rag/search", body)


class _SessionsFacade:
    def __init__(self, client: "Kompile"):
        self._c = client

    def list(self) -> Dict[str, Any]:
        return self._c.request("GET", "/v1/sessions")

    def get(self, session_id: str) -> Dict[str, Any]:
        return self._c.request("GET", f"/v1/sessions/{quote(session_id, safe='')}")

    def delete(self, session_id: str) -> Dict[str, Any]:
        return self._c.request("DELETE", f"/v1/sessions/{quote(session_id, safe='')}")


class _GuardrailsFacade:
    def __init__(self, client: "Kompile"):
        self._c = client

    def get(self) -> Dict[str, Any]:
        return self._c.request("GET", "/v1/guardrails")

    def set(self, policy: Dict[str, Any]) -> Dict[str, Any]:
        return self._c.request("PUT", "/v1/guardrails", policy)


class _EvalsFacade:
    def __init__(self, client: "Kompile"):
        self._c = client

    def score(self, request: Dict[str, Any]) -> Dict[str, Any]:
        return self._c.request("POST", "/v1/evals/score", request)


class Kompile:
    """Mastra-style Python client for the Kompile Harness Runtime API (/v1/**)."""

    def __init__(self, base_url: Optional[str] = None, token: Optional[str] = None, timeout: float = 300.0):
        raw = base_url or os.environ.get("KOMPILE_HARNESS_URL") or "http://127.0.0.1:8787"
        self.base_url = raw.rstrip("/")
        self.token = token if token is not None else os.environ.get("KOMPILE_MCP_TOKEN")
        self.timeout = timeout

        self.tools = _ToolsFacade(self)
        self.workflows = _WorkflowsFacade(self)
        self.memory = _MemoryFacade(self)
        self.graph = _GraphFacade(self)
        self.rag = _RagFacade(self)
        self.sessions = _SessionsFacade(self)
        self.guardrails = _GuardrailsFacade(self)
        self.evals = _EvalsFacade(self)

    def health(self) -> Dict[str, Any]:
        return self.request("GET", "/v1/health")

    def agent(
        self,
        name: str,
        *,
        agent_id: Optional[str] = None,
        instructions: str = "",
        provider: Optional[str] = None,
        model: Optional[str] = None,
        thinking: Optional[str] = None,
        tools: Optional[Sequence[Union[str, HostTool]]] = None,
        denied_tools: Optional[Sequence[str]] = None,
        pre_tool_hook: Optional[Callable[[Dict[str, Any]], Dict[str, Any]]] = None,
        post_tool_hook: Optional[Callable[[Dict[str, Any]], Dict[str, Any]]] = None,
        guardrails: Optional[Dict[str, Any]] = None,
        memory: Optional[Dict[str, Any]] = None,
    ) -> AgentHandle:
        aid = (agent_id or name).strip()
        builtin_tools: List[str] = []
        host_tools: Dict[str, HostTool] = {}
        host_tool_specs: List[Dict[str, Any]] = []

        for item in tools if tools is not None else ["*"]:
            if isinstance(item, str):
                builtin_tools.append(item)
            elif isinstance(item, HostTool):
                host_tools[item.name] = item
                host_tool_specs.append({
                    "name": item.name,
                    "description": item.description,
                    "inputSchema": item.input_schema,
                })
            else:
                raise TypeError(f"Unsupported tool item: {item!r}")

        spec: Dict[str, Any] = {
            "id": aid,
            "name": name,
            "instructions": instructions,
            "tools": builtin_tools,
            "deniedTools": list(denied_tools or []),
            "hostTools": host_tool_specs,
        }
        if provider:
            spec["provider"] = provider
        if model:
            spec["model"] = model
        if thinking:
            spec["thinking"] = thinking
        if pre_tool_hook or post_tool_hook:
            spec["hostHooks"] = {
                "preToolUse": pre_tool_hook is not None,
                "postToolUse": post_tool_hook is not None,
            }
        if guardrails is not None:
            spec["guardrails"] = guardrails
        if memory is not None:
            spec["memory"] = memory

        self.request("POST", "/v1/agents", spec)
        return AgentHandle(self, aid, host_tools, pre_tool_hook, post_tool_hook)

    # ── HTTP / SSE transport ────────────────────────────────────────────────

    def _open_connection(self) -> tuple[http.client.HTTPConnection, str]:
        parsed = urlparse(self.base_url)
        host = parsed.hostname or "127.0.0.1"
        port = parsed.port or (443 if parsed.scheme == "https" else 80)
        if parsed.scheme == "https":
            conn: http.client.HTTPConnection = http.client.HTTPSConnection(host, port, timeout=self.timeout)
        else:
            conn = http.client.HTTPConnection(host, port, timeout=self.timeout)
        base_path = parsed.path.rstrip("/")
        return conn, base_path

    def request(self, method: str, path: str, body: Any = None) -> Any:
        conn, base_path = self._open_connection()
        try:
            headers: Dict[str, str] = {}
            if self.token:
                headers["Authorization"] = f"Bearer {self.token}"
            payload_bytes: Optional[bytes] = None
            if body is not None:
                headers["Content-Type"] = "application/json"
                payload_bytes = json.dumps(body).encode("utf-8")
            conn.request(method, base_path + path, body=payload_bytes, headers=headers)
            resp = conn.getresponse()
            raw = resp.read().decode("utf-8")
            parsed = json.loads(raw) if raw.strip() else {}
            if resp.status >= 400:
                msg = parsed.get("error", raw) if isinstance(parsed, dict) else raw
                raise RuntimeError(f"Kompile Harness error ({resp.status}): {msg}")
            return parsed
        finally:
            conn.close()

    def stream_sse(self, path: str, body: Any) -> Iterator[Dict[str, Any]]:
        conn, base_path = self._open_connection()
        try:
            headers: Dict[str, str] = {
                "Content-Type": "application/json",
                "Accept": "text/event-stream",
            }
            if self.token:
                headers["Authorization"] = f"Bearer {self.token}"
            conn.request("POST", base_path + path, body=json.dumps(body).encode("utf-8"), headers=headers)
            resp = conn.getresponse()
            if resp.status >= 400:
                err = resp.read().decode("utf-8", errors="replace")
                raise RuntimeError(f"Kompile Harness stream error ({resp.status}): {err}")

            event_type = "message"
            data_lines: List[str] = []
            while True:
                raw_line = resp.readline()
                if not raw_line:
                    break
                line = raw_line.decode("utf-8").rstrip("\r\n")
                if line == "":
                    if data_lines:
                        ev = json.loads("\n".join(data_lines))
                        if isinstance(ev, dict) and "type" not in ev:
                            ev["type"] = event_type
                        yield ev
                        data_lines = []
                        event_type = "message"
                elif line.startswith(":"):
                    continue
                elif line.startswith("event:"):
                    event_type = line[6:].strip()
                elif line.startswith("data:"):
                    data_lines.append(line[5:].strip())
            if data_lines:
                ev = json.loads("\n".join(data_lines))
                if isinstance(ev, dict) and "type" not in ev:
                    ev["type"] = event_type
                yield ev
        finally:
            conn.close()
