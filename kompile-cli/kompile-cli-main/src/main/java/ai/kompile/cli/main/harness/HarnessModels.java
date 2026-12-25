/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.harness;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

/**
 * Canonical JSON protocol models shared across the Kompile Harness Runtime API ({@code /v1/**})
 * and all language SDKs (Java, TypeScript, Python, Go, Rust).
 */
public final class HarnessModels {

    private HarnessModels() {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record HostToolSpec(
            String name,
            String description,
            JsonNode inputSchema) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record HostHooksSpec(
            Boolean preToolUse,
            Boolean postToolUse) {

        public boolean hasPreToolUse() {
            return Boolean.TRUE.equals(preToolUse);
        }

        public boolean hasPostToolUse() {
            return Boolean.TRUE.equals(postToolUse);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record GuardrailPolicy(
            String mode, // "off" | "advisory" | "strict"
            List<String> deniedTools,
            List<String> allowedTools,
            Integer maxSteps,
            Double maxCostUsd,
            Long maxTokens) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record MemoryOptions(
            String threadId,
            String resourceId,
            Boolean recall,
            Boolean save,
            Integer topK,
            Boolean includeHarnesses,
            Boolean includePeers) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record AgentSpec(
            String id,
            String name,
            String description,
            String instructions,
            String provider,
            String model,
            String thinking,
            List<String> tools,
            List<String> deniedTools,
            List<HostToolSpec> hostTools,
            HostHooksSpec hostHooks,
            GuardrailPolicy guardrails,
            MemoryOptions memory,
            Boolean builtin) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record AgentRunRequest(
            String prompt,
            String sessionId,
            String threadId,
            String resourceId,
            String instructions,
            String provider,
            String model,
            String thinking,
            List<String> tools,
            List<HostToolSpec> hostTools,
            HostHooksSpec hostHooks,
            JsonNode outputSchema,
            GuardrailPolicy guardrails,
            MemoryOptions memory,
            Integer maxSteps,
            Map<String, Object> metadata) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record UsageSummary(
            Long inputTokens,
            Long outputTokens,
            Long cacheReadTokens,
            Long cacheCreationTokens,
            Double costUsd,
            Long durationMs) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RecordedToolCall(
            String callId,
            String tool,
            String source, // "builtin" | "host" | "blocked"
            JsonNode args,
            String output,
            boolean ok,
            Long durationMs) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record AgentRunResult(
            String runId,
            String agentId,
            String sessionId,
            String status, // "running" | "completed" | "failed" | "cancelled"
            String text,
            JsonNode output,
            String error,
            List<RecordedToolCall> toolCalls,
            UsageSummary usage,
            int steps) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ToolResultSubmission(
            String callId,
            String output,
            JsonNode data,
            Boolean isError,
            String error) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record HookResultSubmission(
            String hookCallId,
            String action, // "allow" | "deny" | "rewrite"
            String reason,
            JsonNode rewrittenArgs,
            String rewrittenOutput) {
    }

    // ── Workflows (both Declarative Server-Side and Hybrid Client-Driven) ───

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record WorkflowCondition(
            String path,     // dot path into context, e.g. "steps.review.output.risk" or "input.env"
            String operator, // "eq" | "neq" | "contains" | "exists" | "gt" | "lt" | "in"
            JsonNode value) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record WorkflowBranch(
            WorkflowCondition when,
            List<WorkflowStepSpec> steps) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record WorkflowStepSpec(
            String id,
            String type, // "agent" | "tool" | "parallel" | "branch" | "foreach" | "transform" | "suspend"
            // agent step
            String agentId,
            String prompt,
            JsonNode outputSchema,
            // tool step
            String tool,
            JsonNode args,
            // parallel step
            List<WorkflowStepSpec> steps,
            // branch step
            List<WorkflowBranch> branches,
            List<WorkflowStepSpec> otherwise,
            // foreach step
            String itemsPath,
            WorkflowStepSpec itemStep,
            // transform step
            JsonNode template,
            // suspend step
            JsonNode suspendPayload,
            WorkflowCondition suspendWhen) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record WorkflowSpec(
            String id,
            String name,
            String description,
            JsonNode inputSchema,
            JsonNode outputSchema,
            List<WorkflowStepSpec> steps) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record WorkflowStepState(
            String stepId,
            String status, // "completed" | "suspended" | "failed" | "skipped"
            JsonNode output,
            String error,
            Long startedAtMs,
            Long finishedAtMs) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record WorkflowRunSnapshot(
            String runId,
            String workflowId,
            String mode,   // "declarative" | "hybrid"
            String status, // "running" | "suspended" | "completed" | "failed" | "cancelled"
            JsonNode input,
            Map<String, WorkflowStepState> steps,
            String suspendedStepId,
            JsonNode suspendPayload,
            JsonNode resumeData,
            JsonNode output,
            String error,
            long createdAtMs,
            long updatedAtMs) {
    }

    // ── Evals / Scorers ─────────────────────────────────────────────────────

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record EvalScoreRequest(
            String scorer, // "exact" | "contains" | "not_contains" | "regex" | "json_schema" | "llm_judge"
            String input,
            String output,
            String expected,
            JsonNode schema,
            String rubric,
            String model,
            String provider) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record EvalScoreResult(
            String scorer,
            double score,
            boolean passed,
            String reason) {
    }
}
