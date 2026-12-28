import json
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any, Dict

from kompile_sdk import Kompile, Workflow, tool


class _MockState:
    def __init__(self) -> None:
        self.runs: Dict[str, Dict[str, Any]] = {}
        self.tool_events: Dict[str, threading.Event] = {}
        self.tool_results: Dict[str, Dict[str, Any]] = {}
        self.hook_events: Dict[str, threading.Event] = {}
        self.hook_results: Dict[str, Dict[str, Any]] = {}


def _make_handler(state: _MockState):
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, format: str, *args: Any) -> None:
            pass

        def _read_json(self) -> Dict[str, Any]:
            length = int(self.headers.get("Content-Length", "0"))
            raw = self.rfile.read(length) if length > 0 else b""
            return json.loads(raw.decode("utf-8")) if raw else {}

        def _send_json(self, code: int, obj: Any) -> None:
            data = json.dumps(obj).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def do_GET(self) -> None:
            if self.path == "/v1/health":
                return self._send_json(200, {"status": "ok", "apiVersion": "v1"})
            return self._send_json(404, {"error": self.path})

        def do_POST(self) -> None:
            body = self._read_json()
            if self.path == "/v1/agents":
                return self._send_json(201, body)
            if self.path.endswith("/stream"):
                run_id = "run-py-1"
                self.send_response(200)
                self.send_header("Content-Type", "text/event-stream")
                self.end_headers()

                def emit(ev: str, data: Dict[str, Any]) -> None:
                    msg = f"event: {ev}\ndata: {json.dumps(data)}\n\n".encode("utf-8")
                    self.wfile.write(msg)
                    self.wfile.flush()

                emit("session", {"seq": 1, "type": "session", "runId": run_id, "sessionId": "s1"})

                hook_ev = threading.Event()
                state.hook_events["h1"] = hook_ev
                emit("hook_call", {
                    "seq": 2, "type": "hook_call", "runId": run_id, "hookCallId": "h1",
                    "event": "PreToolUse", "callId": "c1", "tool": "add_nums", "args": {"a": 2, "b": 3},
                })
                hook_ev.wait(timeout=5)
                args = state.hook_results["h1"].get("rewrittenArgs") or {"a": 2, "b": 3}

                tool_ev = threading.Event()
                state.tool_events["c1"] = tool_ev
                emit("host_tool_call", {
                    "seq": 3, "type": "host_tool_call", "runId": run_id,
                    "callId": "c1", "tool": "add_nums", "args": args,
                })
                tool_ev.wait(timeout=5)
                t_res = state.tool_results["c1"]
                val = t_res.get("data", t_res.get("output"))
                text = f"Sum={val}"
                emit("text", {"seq": 4, "type": "text", "delta": text})
                emit("result", {"seq": 5, "type": "result", "runId": run_id, "status": "completed", "text": text, "steps": 2})
                return

            if self.path.endswith("/hook-results"):
                hid = body["hookCallId"]
                state.hook_results[hid] = body
                if hid in state.hook_events:
                    state.hook_events[hid].set()
                return self._send_json(202, {"accepted": True})

            if self.path.endswith("/tool-results"):
                cid = body["callId"]
                state.tool_results[cid] = body
                if cid in state.tool_events:
                    state.tool_events[cid].set()
                return self._send_json(202, {"accepted": True})

            if self.path == "/v1/workflows/runs/hybrid":
                snap = {"runId": "wf-py-1", "workflowId": body["workflowId"], "mode": "hybrid",
                        "status": "running", "input": body["input"], "steps": {}}
                state.runs[snap["runId"]] = snap
                return self._send_json(201, snap)

            if self.path.startswith("/v1/workflows/runs/"):
                parts = self.path.split("/")
                run_id, action = parts[4], parts[5]
                snap = state.runs[run_id]
                if action == "checkpoint":
                    snap["steps"][body["stepId"]] = {"stepId": body["stepId"], "status": "completed", "output": body["output"]}
                elif action == "suspend":
                    snap["status"] = "suspended"
                    snap["suspendedStepId"] = body["stepId"]
                    snap["suspendPayload"] = body["payload"]
                elif action == "resume":
                    snap["status"] = "running"
                    snap["resumeData"] = body["resumeData"]
                elif action == "complete":
                    snap["status"] = "failed" if body.get("error") else "completed"
                    snap["output"] = body.get("output")
                return self._send_json(200, snap)

            if self.path == "/v1/workflows":
                return self._send_json(201, body)
            if self.path == "/v1/workflows/decl-py/runs":
                return self._send_json(201, {"runId": "wf-d-py", "status": "completed", "output": {"ok": True}})
            if self.path == "/v1/evals/score":
                return self._send_json(200, {"scorer": body["scorer"], "score": 1.0, "passed": True, "reason": "ok"})
            return self._send_json(404, {"error": self.path})

    return Handler


class KompilePythonSdkTest(unittest.TestCase):
    def test_end_to_end_sdk(self) -> None:
        state = _MockState()
        server = ThreadingHTTPServer(("127.0.0.1", 0), _make_handler(state))
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            port = server.server_address[1]
            kompile = Kompile(base_url=f"http://127.0.0.1:{port}")
            self.assertEqual(kompile.health()["status"], "ok")

            @tool
            def add_nums(a: int, b: int) -> int:
                """Add two integers."""
                return a + b

            self.assertEqual(add_nums.input_schema["properties"]["a"]["type"], "integer")

            agent = kompile.agent(
                "math-py",
                instructions="Do math",
                tools=["read", add_nums],
                pre_tool_hook=lambda ev: {"action": "rewrite", "rewrittenArgs": {"a": 20, "b": 22}},
            )
            res = agent.generate("Add numbers")
            self.assertEqual(res["status"], "completed")
            self.assertEqual(res["text"], "Sum=42")

            wf = (
                Workflow("py-hybrid")
                .parallel("gather", {"x": lambda ctx: 10, "y": lambda ctx: 32})
                .then(
                    "gate",
                    lambda ctx: ctx.suspend({"need": "signoff"})
                    if ctx.resume_data is None
                    else {"total": ctx.steps["gather"]["x"] + ctx.steps["gather"]["y"], "by": ctx.resume_data["by"]},
                )
                .commit()
            )
            suspended = kompile.workflows.run_hybrid(wf, {"env": "prod"})
            self.assertEqual(suspended["status"], "suspended")
            self.assertEqual(suspended["suspendPayload"]["need"], "signoff")

            done = kompile.workflows.resume_hybrid(wf, suspended["runId"], {"by": "dave"})
            self.assertEqual(done["status"], "completed")
            self.assertEqual(done["output"], {"total": 42, "by": "dave"})

            kompile.workflows.register({"id": "decl-py", "steps": [{"id": "s1", "type": "transform", "template": {"ok": True}}]})
            decl = kompile.workflows.run("decl-py", {})
            self.assertEqual(decl["status"], "completed")

            score = kompile.evals.score({"scorer": "exact", "output": "ok", "expected": "ok"})
            self.assertTrue(score["passed"])
        finally:
            server.shutdown()
            server.server_close()


if __name__ == "__main__":
    unittest.main()
