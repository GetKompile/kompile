export type JsonObject = Record<string, unknown>;

export interface GuardrailPolicy {
  mode?: "off" | "advisory" | "strict";
  deniedTools?: string[];
  allowedTools?: string[];
  maxSteps?: number;
  maxCostUsd?: number;
  maxTokens?: number;
}

export interface MemoryOptions {
  threadId?: string;
  resourceId?: string;
  recall?: boolean;
  save?: boolean;
  topK?: number;
  includeHarnesses?: boolean;
  includePeers?: boolean;
}

export interface HostToolSpec {
  name: string;
  description?: string;
  inputSchema?: JsonObject;
}

export interface HostTool<TInput = JsonObject, TOutput = unknown> {
  id: string;
  description?: string;
  inputSchema?: JsonObject | { _def?: unknown; safeParse?: (v: unknown) => unknown };
  execute: (input: TInput) => Promise<TOutput> | TOutput;
}

export interface HookEvent {
  runId: string;
  hookCallId: string;
  event: "PreToolUse" | "PostToolUse";
  callId: string;
  tool: string;
  args?: JsonObject;
  output?: string;
}

export interface HookDecision {
  action: "allow" | "deny" | "rewrite";
  reason?: string;
  rewrittenArgs?: JsonObject;
  rewrittenOutput?: string;
}

export type HookHandler = (event: HookEvent) => Promise<HookDecision> | HookDecision;

export interface AgentConfig {
  id?: string;
  name: string;
  description?: string;
  instructions?: string;
  provider?: string;
  model?: string;
  thinking?: string;
  /** Mix built-in Kompile tool names ("read", "grep", "lsp", ...) and native HostTool objects. */
  tools?: Array<string | HostTool<any, any>>;
  deniedTools?: string[];
  preToolHook?: HookHandler;
  postToolHook?: HookHandler;
  guardrails?: GuardrailPolicy;
  memory?: MemoryOptions;
}

export interface GenerateOptions {
  sessionId?: string;
  threadId?: string;
  resourceId?: string;
  instructions?: string;
  provider?: string;
  model?: string;
  thinking?: string;
  outputSchema?: JsonObject;
  guardrails?: GuardrailPolicy;
  memory?: MemoryOptions;
  maxSteps?: number;
  metadata?: JsonObject;
}

export interface UsageSummary {
  inputTokens?: number;
  outputTokens?: number;
  cacheReadTokens?: number;
  cacheCreationTokens?: number;
  costUsd?: number;
  durationMs?: number;
}

export interface RecordedToolCall {
  callId: string;
  tool: string;
  source: "builtin" | "host" | "blocked";
  args?: JsonObject;
  output?: string;
  ok: boolean;
  durationMs?: number;
}

export interface AgentRunResult<TOutput = unknown> {
  runId: string;
  agentId: string;
  sessionId: string;
  status: "running" | "completed" | "failed" | "cancelled";
  text: string;
  output?: TOutput;
  error?: string;
  toolCalls?: RecordedToolCall[];
  usage?: UsageSummary;
  steps: number;
}

export interface StreamEvent {
  seq?: number;
  type:
    | "session"
    | "text"
    | "thinking"
    | "tool_start"
    | "host_tool_call"
    | "hook_call"
    | "tool_end"
    | "usage"
    | "result"
    | "error"
    | "cancelled"
    | string;
  [key: string]: unknown;
}

export interface WorkflowCondition {
  path: string;
  operator?: "eq" | "neq" | "contains" | "exists" | "gt" | "lt" | "in";
  value?: unknown;
}

export interface WorkflowStepSpec {
  id: string;
  type: "agent" | "tool" | "parallel" | "branch" | "foreach" | "transform" | "suspend";
  agentId?: string;
  prompt?: string;
  outputSchema?: JsonObject;
  tool?: string;
  args?: JsonObject;
  steps?: WorkflowStepSpec[];
  branches?: Array<{ when?: WorkflowCondition; steps: WorkflowStepSpec[] }>;
  otherwise?: WorkflowStepSpec[];
  itemsPath?: string;
  itemStep?: WorkflowStepSpec;
  template?: unknown;
  suspendPayload?: unknown;
  suspendWhen?: WorkflowCondition;
}

export interface WorkflowSpec {
  id: string;
  name?: string;
  description?: string;
  inputSchema?: JsonObject;
  outputSchema?: JsonObject;
  steps: WorkflowStepSpec[];
}

export interface WorkflowStepState {
  stepId: string;
  status: "completed" | "suspended" | "failed" | "skipped";
  output?: unknown;
  error?: string;
  startedAtMs?: number;
  finishedAtMs?: number;
}

export interface WorkflowRunSnapshot<TOutput = unknown> {
  runId: string;
  workflowId: string;
  mode: "declarative" | "hybrid";
  status: "running" | "suspended" | "completed" | "failed" | "cancelled";
  input?: unknown;
  steps: Record<string, WorkflowStepState>;
  suspendedStepId?: string;
  suspendPayload?: unknown;
  resumeData?: unknown;
  output?: TOutput;
  error?: string;
  createdAtMs: number;
  updatedAtMs: number;
}

export interface EvalScoreRequest {
  scorer: "exact" | "contains" | "not_contains" | "regex" | "json_schema" | "llm_judge";
  input?: string;
  output: string;
  expected?: string;
  schema?: JsonObject;
  rubric?: string;
  model?: string;
  provider?: string;
}

export interface EvalScoreResult {
  scorer: string;
  score: number;
  passed: boolean;
  reason: string;
}
