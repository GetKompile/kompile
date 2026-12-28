import test from "node:test";
import assert from "node:assert/strict";
import http from "node:http";
import { Kompile, createTool, createWorkflow } from "../src/index.ts";

/** Spins up a protocol-faithful mock Kompile Harness HTTP+SSE server for fast offline SDK verification. */
function startMockHarnessServer() {
  const agents = new Map<string, any>();
  const workflows = new Map<string, any>();
  const runs = new Map<string, any>();
  const pendingTools = new Map<string, (val: any) => void>();
  const pendingHooks = new Map<string, (val: any) => void>();

  const server = http.createServer(async (req, res) => {
    const url = new URL(req.url ?? "/", "http://127.0.0.1");
    const chunks: Buffer[] = [];
    for await (const c of req) chunks.push(c as Buffer);
    const body = chunks.length ? JSON.parse(Buffer.concat(chunks).toString("utf8")) : {};

    const json = (code: number, obj: unknown) => {
      res.writeHead(code, { "Content-Type": "application/json" });
      res.end(JSON.stringify(obj));
    };

    if (req.method === "GET" && url.pathname === "/v1/health") {
      return json(200, { status: "ok", apiVersion: "v1" });
    }
    if (req.method === "POST" && url.pathname === "/v1/agents") {
      agents.set(body.id, body);
      return json(201, body);
    }
    if (req.method === "POST" && url.pathname.endsWith("/stream")) {
      const runId = "run-ts-1";
      res.writeHead(200, { "Content-Type": "text/event-stream", "Cache-Control": "no-cache" });
      const send = (ev: string, data: unknown) =>
        res.write(`event: ${ev}\ndata: ${JSON.stringify(data)}\n\n`);

      send("session", { seq: 1, type: "session", runId, sessionId: "s1" });

      const hookP = new Promise<any>((resolve) => pendingHooks.set("hook-1", resolve));
      send("hook_call", {
        seq: 2,
        type: "hook_call",
        runId,
        hookCallId: "hook-1",
        event: "PreToolUse",
        callId: "c1",
        tool: "lookup_ticket",
        args: { id: "T-1" },
      });
      const hookDecision = await hookP;
      const effectiveArgs = hookDecision.rewrittenArgs ?? { id: "T-1" };

      const toolP = new Promise<any>((resolve) => pendingTools.set("c1", resolve));
      send("host_tool_call", {
        seq: 3,
        type: "host_tool_call",
        runId,
        callId: "c1",
        tool: "lookup_ticket",
        args: effectiveArgs,
      });
      const toolResult = await toolP;
      const text = `Ticket=${JSON.stringify(toolResult.data ?? toolResult.output)}`;
      send("text", { seq: 4, type: "text", delta: text });
      send("result", {
        seq: 5,
        type: "result",
        runId,
        agentId: "reviewer",
        sessionId: "s1",
        status: "completed",
        text,
        steps: 2,
      });
      return res.end();
    }
    if (req.method === "POST" && url.pathname.endsWith("/hook-results")) {
      pendingHooks.get(body.hookCallId)?.(body);
      return json(202, { accepted: true });
    }
    if (req.method === "POST" && url.pathname.endsWith("/tool-results")) {
      pendingTools.get(body.callId)?.(body);
      return json(202, { accepted: true });
    }
    if (req.method === "POST" && url.pathname === "/v1/workflows/runs/hybrid") {
      const snap = {
        runId: "wf-ts-1",
        workflowId: body.workflowId,
        mode: "hybrid",
        status: "running",
        input: body.input,
        steps: {},
        createdAtMs: Date.now(),
        updatedAtMs: Date.now(),
      };
      runs.set(snap.runId, snap);
      return json(201, snap);
    }
    const wfMatch = url.pathname.match(/^\/v1\/workflows\/runs\/([^/]+)\/(checkpoint|suspend|resume|complete)$/);
    if (req.method === "POST" && wfMatch) {
      const [, runId, action] = wfMatch;
      const snap = runs.get(runId);
      if (action === "checkpoint") {
        snap.steps[body.stepId] = { stepId: body.stepId, status: body.status, output: body.output };
      } else if (action === "suspend") {
        snap.status = "suspended";
        snap.suspendedStepId = body.stepId;
        snap.suspendPayload = body.payload;
      } else if (action === "resume") {
        snap.status = "running";
        snap.resumeData = body.resumeData;
      } else if (action === "complete") {
        snap.status = body.error ? "failed" : "completed";
        snap.output = body.output;
        snap.error = body.error;
      }
      return json(200, snap);
    }
    if (req.method === "POST" && url.pathname === "/v1/workflows") {
      workflows.set(body.id, body);
      return json(201, body);
    }
    if (req.method === "POST" && url.pathname === "/v1/workflows/decl-1/runs") {
      return json(201, { runId: "wf-d-1", workflowId: "decl-1", mode: "declarative", status: "completed", steps: {}, output: { ok: true }, createdAtMs: 1, updatedAtMs: 1 });
    }
    if (req.method === "POST" && url.pathname === "/v1/evals/score") {
      return json(200, { scorer: body.scorer, score: 1.0, passed: true, reason: "ok" });
    }
    return json(404, { error: `Unhandled ${req.method} ${url.pathname}` });
  });

  return new Promise<{ baseUrl: string; close: () => Promise<void> }>((resolve) => {
    server.listen(0, "127.0.0.1", () => {
      const addr = server.address() as any;
      resolve({
        baseUrl: `http://127.0.0.1:${addr.port}`,
        close: () => new Promise((r) => server.close(() => r())),
      });
    });
  });
}

test("TypeScript SDK: agent host tool + preToolHook + hybrid suspend/resume + declarative workflow + eval", async () => {
  const srv = await startMockHarnessServer();
  try {
    const kompile = new Kompile({ baseUrl: srv.baseUrl });
    assert.equal((await kompile.health()).status, "ok");

    const lookupTicket = createTool({
      id: "lookup_ticket",
      description: "Fetch ticket",
      inputSchema: { type: "object", properties: { id: { type: "string" } } },
      execute: async ({ id }: { id: string }) => ({ id, state: "OPEN" }),
    });

    const reviewer = await kompile.agent({
      name: "reviewer",
      instructions: "Audit PRs",
      tools: ["read", "lsp", lookupTicket],
      preToolHook: async (ev) => ({
        action: "rewrite",
        rewrittenArgs: { id: `${ev.args?.id}-REWRITTEN` },
      }),
    });

    const res = await reviewer.generate("Check ticket");
    assert.equal(res.status, "completed");
    assert.match(res.text, /T-1-REWRITTEN/);

    // Hybrid durable workflow with parallel + suspend/resume
    const wf = createWorkflow<{ env: string }>({ id: "ts-hybrid" })
      .parallel("checks", {
        lint: async () => "pass",
        tests: async () => 12,
      })
      .then("approve", async ({ steps, resumeData, suspend }) => {
        if (!resumeData) suspend({ reason: "Sign off needed" });
        return { checks: steps.checks, approver: (resumeData as any).by };
      })
      .commit();

    const suspended = await kompile.workflows.runHybrid(wf, { env: "prod" });
    assert.equal(suspended.status, "suspended");
    assert.deepEqual(suspended.suspendPayload, { reason: "Sign off needed" });

    const done = await kompile.workflows.resumeHybrid(wf, suspended.runId, { by: "carol" });
    assert.equal(done.status, "completed");
    assert.deepEqual(done.output, { checks: { lint: "pass", tests: 12 }, approver: "carol" });

    // Declarative server-side workflow
    await kompile.workflows.register({ id: "decl-1", steps: [{ id: "s1", type: "transform", template: { ok: true } }] });
    const decl = await kompile.workflows.run("decl-1", {});
    assert.equal(decl.status, "completed");

    // Eval scorer
    const score = await kompile.evals.score({ scorer: "exact", output: "ok", expected: "ok" });
    assert.equal(score.passed, true);
  } finally {
    await srv.close();
  }
});
