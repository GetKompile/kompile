import type {
  AgentConfig,
  AgentRunResult,
  EvalScoreRequest,
  EvalScoreResult,
  GenerateOptions,
  GuardrailPolicy,
  HookDecision,
  HookEvent,
  HookHandler,
  HostTool,
  HostToolSpec,
  JsonObject,
  StreamEvent,
  WorkflowRunSnapshot,
  WorkflowSpec,
} from "./types.ts";
import { CommittedWorkflow, createWorkflow, HybridWorkflow } from "./workflow.ts";

export * from "./types.ts";
export { CommittedWorkflow, createWorkflow, HybridWorkflow, WorkflowSuspendSignal } from "./workflow.ts";

export interface KompileOptions {
  /** Base URL of `kompile serve --port` (default: KOMPILE_HARNESS_URL or http://127.0.0.1:8787). */
  baseUrl?: string;
  /** Optional Bearer token (default: KOMPILE_MCP_TOKEN). */
  token?: string;
  /** Custom fetch implementation (defaults to globalThis.fetch). */
  fetch?: typeof globalThis.fetch;
}

export function createTool<TInput = JsonObject, TOutput = unknown>(
  tool: HostTool<TInput, TOutput>
): HostTool<TInput, TOutput> {
  if (!tool.id || !tool.id.trim()) throw new Error("Tool id is required");
  return tool;
}

function normalizeSchema(schema: HostTool["inputSchema"]): JsonObject {
  if (!schema) return { type: "object", properties: {} };
  if (typeof (schema as any).toJsonSchema === "function") {
    return (schema as any).toJsonSchema();
  }
  return schema as JsonObject;
}

export class AgentHandle {
  readonly id: string;
  private readonly client: Kompile;
  private readonly hostTools: Map<string, HostTool<any, any>>;
  private readonly preToolHook?: HookHandler;
  private readonly postToolHook?: HookHandler;

  constructor(
    client: Kompile,
    id: string,
    hostTools: Map<string, HostTool<any, any>>,
    preToolHook?: HookHandler,
    postToolHook?: HookHandler
  ) {
    this.client = client;
    this.id = id;
    this.hostTools = hostTools;
    this.preToolHook = preToolHook;
    this.postToolHook = postToolHook;
  }

  async generate<TOutput = unknown>(
    prompt: string,
    options: GenerateOptions = {}
  ): Promise<AgentRunResult<TOutput>> {
    if (this.hostTools.size > 0 || this.preToolHook || this.postToolHook) {
      let terminal: AgentRunResult<TOutput> | undefined;
      for await (const ev of this.stream(prompt, options)) {
        if (ev.type === "result" || ev.type === "error" || ev.type === "cancelled") {
          terminal = ev as unknown as AgentRunResult<TOutput>;
        }
      }
      if (!terminal) throw new Error("Agent stream ended without terminal event");
      return terminal;
    }
    return this.client.request<AgentRunResult<TOutput>>(
      "POST",
      `/v1/agents/${encodeURIComponent(this.id)}/generate`,
      { prompt, ...options }
    );
  }

  async *stream(
    prompt: string,
    options: GenerateOptions = {}
  ): AsyncGenerator<StreamEvent, void, unknown> {
    const body: JsonObject = { prompt, ...options };
    for await (const ev of this.client.streamSse(`/v1/agents/${encodeURIComponent(this.id)}/stream`, body)) {
      if (ev.type === "host_tool_call") {
        await this.dispatchHostTool(ev);
      } else if (ev.type === "hook_call") {
        await this.dispatchHook(ev as unknown as HookEvent);
      }
      yield ev;
    }
  }

  private async dispatchHostTool(ev: StreamEvent): Promise<void> {
    const runId = String(ev.runId ?? "");
    const callId = String(ev.callId ?? "");
    const toolName = String(ev.tool ?? "");
    const handler = this.hostTools.get(toolName);
    let payload: JsonObject;
    if (!handler) {
      payload = { callId, isError: true, error: `No local handler registered for host tool '${toolName}'` };
    } else {
      try {
        const result = await handler.execute((ev.args ?? {}) as JsonObject);
        payload =
          typeof result === "string"
            ? { callId, output: result }
            : { callId, data: result ?? null };
      } catch (err) {
        payload = {
          callId,
          isError: true,
          error: err instanceof Error ? err.message : String(err),
        };
      }
    }
    await this.client.request("POST", `/v1/runs/${encodeURIComponent(runId)}/tool-results`, payload);
  }

  private async dispatchHook(ev: HookEvent): Promise<void> {
    const handler = ev.event === "PostToolUse" ? this.postToolHook : this.preToolHook;
    let decision: HookDecision = { action: "allow" };
    if (handler) {
      try {
        decision = await handler(ev);
      } catch (err) {
        decision = {
          action: "deny",
          reason: err instanceof Error ? err.message : String(err),
        };
      }
    }
    await this.client.request("POST", `/v1/runs/${encodeURIComponent(ev.runId)}/hook-results`, {
      hookCallId: ev.hookCallId,
      ...decision,
    });
  }
}

export class Kompile {
  readonly baseUrl: string;
  private readonly token?: string;
  private readonly fetchImpl: typeof globalThis.fetch;

  constructor(options: KompileOptions = {}) {
    const rawUrl =
      options.baseUrl ??
      (typeof process !== "undefined" ? process.env.KOMPILE_HARNESS_URL : undefined) ??
      "http://127.0.0.1:8787";
    this.baseUrl = rawUrl.replace(/\/+$/, "");
    this.token =
      options.token ??
      (typeof process !== "undefined" ? process.env.KOMPILE_MCP_TOKEN : undefined);
    this.fetchImpl = options.fetch ?? globalThis.fetch;
  }

  async health(): Promise<JsonObject> {
    return this.request<JsonObject>("GET", "/v1/health");
  }

  /** Register a Mastra-style code-first agent (mixing built-in Kompile tools + native TS host tools). */
  async agent(config: AgentConfig): Promise<AgentHandle> {
    const id = (config.id ?? config.name).trim();
    const builtinTools: string[] = [];
    const hostToolsMap = new Map<string, HostTool<any, any>>();
    const hostToolSpecs: HostToolSpec[] = [];

    for (const item of config.tools ?? ["*"]) {
      if (typeof item === "string") {
        builtinTools.push(item);
      } else {
        hostToolsMap.set(item.id, item);
        hostToolSpecs.push({
          name: item.id,
          description: item.description ?? "",
          inputSchema: normalizeSchema(item.inputSchema),
        });
      }
    }

    await this.request("POST", "/v1/agents", {
      id,
      name: config.name,
      description: config.description,
      instructions: config.instructions ?? "",
      provider: config.provider,
      model: config.model,
      thinking: config.thinking,
      tools: builtinTools,
      deniedTools: config.deniedTools ?? [],
      hostTools: hostToolSpecs,
      hostHooks:
        config.preToolHook || config.postToolHook
          ? {
              preToolUse: Boolean(config.preToolHook),
              postToolUse: Boolean(config.postToolHook),
            }
          : undefined,
      guardrails: config.guardrails,
      memory: config.memory,
    });

    return new AgentHandle(this, id, hostToolsMap, config.preToolHook, config.postToolHook);
  }

  readonly tools = {
    list: () => this.request<{ tools: JsonObject[] }>("GET", "/v1/tools"),
    call: (name: string, args: JsonObject = {}, sessionId?: string) =>
      this.request<JsonObject>("POST", `/v1/tools/${encodeURIComponent(name)}/call`, { args, sessionId }),
  };

  readonly workflows = {
    /** Register a declarative server-side workflow DAG. */
    register: (spec: WorkflowSpec) => this.request<WorkflowSpec>("POST", "/v1/workflows", spec),
    list: () => this.request<{ workflows: WorkflowSpec[] }>("GET", "/v1/workflows"),
    /** Run a declarative server-side workflow. */
    run: <TOutput = unknown>(workflowId: string, input: unknown = {}) =>
      this.request<WorkflowRunSnapshot<TOutput>>(
        "POST",
        `/v1/workflows/${encodeURIComponent(workflowId)}/runs`,
        { input }
      ),
    /** Resume a suspended declarative workflow run. */
    resume: <TOutput = unknown>(runId: string, resumeData: unknown = {}) =>
      this.request<WorkflowRunSnapshot<TOutput>>(
        "POST",
        `/v1/workflows/runs/${encodeURIComponent(runId)}/resume`,
        { resumeData }
      ),
    getRun: <TOutput = unknown>(runId: string) =>
      this.request<WorkflowRunSnapshot<TOutput>>("GET", `/v1/workflows/runs/${encodeURIComponent(runId)}`),
    listRuns: (workflowId?: string) =>
      this.request<{ runs: WorkflowRunSnapshot[] }>(
        "GET",
        workflowId ? `/v1/workflows/runs?workflowId=${encodeURIComponent(workflowId)}` : "/v1/workflows/runs"
      ),
    /** Run a hybrid client-driven committed workflow with durable harness persistence. */
    runHybrid: <TInput, TOutput>(wf: CommittedWorkflow<TInput, TOutput>, input: TInput) =>
      wf.run(this, input),
    /** Resume a suspended hybrid workflow run. */
    resumeHybrid: <TInput, TOutput>(wf: CommittedWorkflow<TInput, TOutput>, runId: string, resumeData?: unknown) =>
      wf.resume(this, runId, resumeData),
  };

  readonly memory = {
    list: (scope?: string) =>
      this.request<JsonObject>("GET", scope ? `/v1/memory?scope=${encodeURIComponent(scope)}` : "/v1/memory"),
    recall: (query: string, opts: { topK?: number; includeHarnesses?: boolean; includePeers?: boolean } = {}) =>
      this.request<JsonObject>("POST", "/v1/memory/recall", { query, ...opts }),
    save: (name: string, content: string, opts: { memoryType?: string; scope?: string; tags?: string[] } = {}) =>
      this.request<JsonObject>("POST", "/v1/memory/save", { name, content, ...opts }),
    search: (query: string, topK?: number) =>
      this.request<JsonObject>("POST", "/v1/memory/search", { query, topK }),
  };

  readonly graph = {
    verify: (atom: string, factSheetId?: string) =>
      this.request<JsonObject>("POST", "/v1/graph/verify", { atom, factSheetId }),
    query: (conjuncts: Array<{ predicate: string; args: string[] }>, factSheetId?: string) =>
      this.request<JsonObject>("POST", "/v1/graph/query", { conjuncts, factSheetId }),
    explain: (atom: string, factSheetId?: string) =>
      this.request<JsonObject>("POST", "/v1/graph/explain", { atom, factSheetId }),
  };

  readonly rag = {
    search: (query: string, topK?: number) =>
      this.request<JsonObject>("POST", "/v1/rag/search", { query, topK }),
  };

  readonly sessions = {
    list: () => this.request<{ sessions: JsonObject[] }>("GET", "/v1/sessions"),
    get: (sessionId: string) =>
      this.request<JsonObject>("GET", `/v1/sessions/${encodeURIComponent(sessionId)}`),
    delete: (sessionId: string) =>
      this.request<JsonObject>("DELETE", `/v1/sessions/${encodeURIComponent(sessionId)}`),
  };

  readonly guardrails = {
    get: () => this.request<GuardrailPolicy>("GET", "/v1/guardrails"),
    set: (policy: GuardrailPolicy) => this.request<GuardrailPolicy>("PUT", "/v1/guardrails", policy),
  };

  readonly evals = {
    score: (req: EvalScoreRequest) => this.request<EvalScoreResult>("POST", "/v1/evals/score", req),
  };

  // ── Transport ─────────────────────────────────────────────────────────────

  async request<T = unknown>(method: string, path: string, body?: unknown): Promise<T> {
    const headers: Record<string, string> = {};
    if (this.token) headers["Authorization"] = `Bearer ${this.token}`;
    if (body !== undefined) headers["Content-Type"] = "application/json";

    const resp = await this.fetchImpl(`${this.baseUrl}${path}`, {
      method,
      headers,
      body: body !== undefined ? JSON.stringify(body) : undefined,
    });
    const text = await resp.text();
    const parsed = text ? JSON.parse(text) : {};
    if (!resp.ok) {
      throw new Error(`Kompile Harness error (${resp.status}): ${parsed.error ?? text}`);
    }
    return parsed as T;
  }

  async *streamSse(path: string, body: unknown): AsyncGenerator<StreamEvent, void, unknown> {
    const headers: Record<string, string> = {
      "Content-Type": "application/json",
      Accept: "text/event-stream",
    };
    if (this.token) headers["Authorization"] = `Bearer ${this.token}`;

    const resp = await this.fetchImpl(`${this.baseUrl}${path}`, {
      method: "POST",
      headers,
      body: JSON.stringify(body),
    });
    if (!resp.ok || !resp.body) {
      throw new Error(`Kompile Harness stream error (${resp.status}): ${await resp.text()}`);
    }

    const reader = resp.body.getReader();
    const decoder = new TextDecoder();
    let buffer = "";
    let currentEvent = "message";
    let dataLines: string[] = [];

    while (true) {
      const { value, done } = await reader.read();
      if (done) break;
      buffer += decoder.decode(value, { stream: true });
      const lines = buffer.split(/\r?\n/);
      buffer = lines.pop() ?? "";

      for (const line of lines) {
        if (line === "") {
          if (dataLines.length > 0) {
            const payload = JSON.parse(dataLines.join("\n")) as StreamEvent;
            if (!payload.type) payload.type = currentEvent;
            yield payload;
            dataLines = [];
            currentEvent = "message";
          }
        } else if (line.startsWith(":")) {
          continue;
        } else if (line.startsWith("event:")) {
          currentEvent = line.slice(6).trim();
        } else if (line.startsWith("data:")) {
          dataLines.push(line.slice(5).trim());
        }
      }
    }
    if (dataLines.length > 0) {
      const payload = JSON.parse(dataLines.join("\n")) as StreamEvent;
      if (!payload.type) payload.type = currentEvent;
      yield payload;
    }
  }
}
