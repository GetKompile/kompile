import type { WorkflowRunSnapshot } from "./types.ts";

export interface HarnessRpc {
  request<T = unknown>(method: string, path: string, body?: unknown): Promise<T>;
}

export class WorkflowSuspendSignal extends Error {
  readonly stepId: string;
  readonly payload: unknown;

  constructor(stepId: string, payload: unknown) {
    super(`Workflow suspended at step ${stepId}`);
    this.stepId = stepId;
    this.payload = payload;
  }
}

export interface StepContext<TInput = any, TPrev = any, TResume = any> {
  runId: string;
  stepId: string;
  input: TInput;
  prev: TPrev;
  resumeData?: TResume;
  steps: Record<string, unknown>;
  suspend: (payload?: unknown) => never;
}

export type StepFn<TInput = any, TPrev = any, TOut = any, TResume = any> = (
  ctx: StepContext<TInput, TPrev, TResume>
) => Promise<TOut> | TOut;

type WorkflowNode =
  | { kind: "seq"; id: string; fn: StepFn }
  | { kind: "parallel"; id: string; branches: Record<string, StepFn> }
  | { kind: "branch"; id: string; when: (ctx: StepContext) => boolean | Promise<boolean>; thenFn: StepFn; elseFn?: StepFn }
  | { kind: "dowhile"; id: string; body: StepFn; condition: (ctx: StepContext, iterOutput: unknown, iteration: number) => boolean | Promise<boolean>; maxIterations: number };

/**
 * Mastra-style fluent hybrid workflow builder:
 * runs native TypeScript step code locally while durably persisting step checkpoints
 * and `suspend()`/`resume()` snapshots on the Kompile Harness server.
 */
export class HybridWorkflow<TInput = any, TOutput = any> {
  readonly id: string;
  private readonly nodes: WorkflowNode[] = [];

  constructor(id: string) {
    if (!id || !id.trim()) throw new Error("Workflow id is required");
    this.id = id.trim();
  }

  then<TNext = any>(stepId: string, fn: StepFn<TInput, any, TNext>): HybridWorkflow<TInput, TNext> {
    this.nodes.push({ kind: "seq", id: stepId, fn });
    return this as unknown as HybridWorkflow<TInput, TNext>;
  }

  parallel(stepId: string, branches: Record<string, StepFn<TInput, any, any>>): HybridWorkflow<TInput, Record<string, unknown>> {
    this.nodes.push({ kind: "parallel", id: stepId, branches });
    return this as unknown as HybridWorkflow<TInput, Record<string, unknown>>;
  }

  branch<TNext = any>(
    stepId: string,
    when: (ctx: StepContext<TInput>) => boolean | Promise<boolean>,
    thenFn: StepFn<TInput, any, TNext>,
    elseFn?: StepFn<TInput, any, TNext>
  ): HybridWorkflow<TInput, TNext> {
    this.nodes.push({ kind: "branch", id: stepId, when, thenFn, elseFn });
    return this as unknown as HybridWorkflow<TInput, TNext>;
  }

  dowhile<TNext = any>(
    stepId: string,
    body: StepFn<TInput, any, TNext>,
    condition: (ctx: StepContext<TInput>, iterOutput: TNext, iteration: number) => boolean | Promise<boolean>,
    maxIterations = 16
  ): HybridWorkflow<TInput, TNext> {
    this.nodes.push({
      kind: "dowhile",
      id: stepId,
      body,
      condition: condition as any,
      maxIterations,
    });
    return this as unknown as HybridWorkflow<TInput, TNext>;
  }

  commit(): CommittedWorkflow<TInput, TOutput> {
    return new CommittedWorkflow<TInput, TOutput>(this.id, [...this.nodes]);
  }
}

export class CommittedWorkflow<TInput = any, TOutput = any> {
  readonly id: string;
  private readonly nodes: WorkflowNode[];

  constructor(id: string, nodes: WorkflowNode[]) {
    this.id = id;
    this.nodes = nodes;
  }

  async run(rpc: HarnessRpc, input: TInput): Promise<WorkflowRunSnapshot<TOutput>> {
    const snap = await rpc.request<WorkflowRunSnapshot<TOutput>>("POST", "/v1/workflows/runs/hybrid", {
      workflowId: this.id,
      input: input ?? {},
    });
    return this.drive(rpc, snap, undefined);
  }

  async resume(rpc: HarnessRpc, runId: string, resumeData?: unknown): Promise<WorkflowRunSnapshot<TOutput>> {
    const snap = await rpc.request<WorkflowRunSnapshot<TOutput>>(
      "POST",
      `/v1/workflows/runs/${encodeURIComponent(runId)}/resume`,
      { resumeData: resumeData ?? {} }
    );
    return this.drive(rpc, snap, resumeData);
  }

  private async drive(
    rpc: HarnessRpc,
    snap: WorkflowRunSnapshot<TOutput>,
    activeResumeData: unknown
  ): Promise<WorkflowRunSnapshot<TOutput>> {
    const runId = snap.runId;
    const input = snap.input as TInput;
    const completed: Record<string, unknown> = {};
    let prev: unknown = input;

    for (const [sid, st] of Object.entries(snap.steps ?? {})) {
      if (st.status === "completed") {
        completed[sid] = st.output;
        prev = st.output;
      }
    }

    const makeCtx = (stepId: string): StepContext<TInput> => ({
      runId,
      stepId,
      input,
      prev,
      resumeData: activeResumeData,
      steps: { ...completed },
      suspend: (payload?: unknown): never => {
        throw new WorkflowSuspendSignal(stepId, payload);
      },
    });

    try {
      for (const node of this.nodes) {
        if (Object.prototype.hasOwnProperty.call(completed, node.id)) {
          prev = completed[node.id];
          continue;
        }
        let out: unknown;
        if (node.kind === "seq") {
          out = await node.fn(makeCtx(node.id));
        } else if (node.kind === "parallel") {
          const entries = Object.entries(node.branches);
          const results = await Promise.all(
            entries.map(async ([k, fn]) => [k, await fn(makeCtx(k))] as const)
          );
          out = Object.fromEntries(results);
        } else if (node.kind === "branch") {
          const ctx = makeCtx(node.id);
          const matched = await node.when(ctx);
          out = matched ? await node.thenFn(ctx) : node.elseFn ? await node.elseFn(ctx) : prev;
        } else if (node.kind === "dowhile") {
          let iter = 0;
          let iterOut: unknown = prev;
          while (iter < node.maxIterations) {
            const ctx = { ...makeCtx(node.id), prev: iterOut };
            iterOut = await node.body(ctx);
            iter++;
            const keepGoing = await node.condition(ctx, iterOut, iter);
            if (!keepGoing) break;
          }
          out = iterOut;
        }
        await rpc.request("POST", `/v1/workflows/runs/${encodeURIComponent(runId)}/checkpoint`, {
          stepId: node.id,
          status: "completed",
          output: out ?? null,
        });
        completed[node.id] = out;
        prev = out;
      }
      return await rpc.request<WorkflowRunSnapshot<TOutput>>(
        "POST",
        `/v1/workflows/runs/${encodeURIComponent(runId)}/complete`,
        { output: prev ?? null }
      );
    } catch (err) {
      if (err instanceof WorkflowSuspendSignal) {
        return await rpc.request<WorkflowRunSnapshot<TOutput>>(
          "POST",
          `/v1/workflows/runs/${encodeURIComponent(runId)}/suspend`,
          { stepId: err.stepId, payload: err.payload ?? null }
        );
      }
      const message = err instanceof Error ? err.message : String(err);
      return await rpc.request<WorkflowRunSnapshot<TOutput>>(
        "POST",
        `/v1/workflows/runs/${encodeURIComponent(runId)}/complete`,
        { error: message }
      );
    }
  }
}

export function createWorkflow<TInput = any>(opts: { id: string }): HybridWorkflow<TInput> {
  return new HybridWorkflow<TInput>(opts.id);
}
