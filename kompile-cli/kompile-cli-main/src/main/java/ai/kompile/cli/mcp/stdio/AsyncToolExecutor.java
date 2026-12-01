/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.mcp.stdio;

import ai.kompile.cli.main.chat.agent.SessionEnvironment;
import ai.kompile.cli.main.chat.tools.ToolResult;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Executes MCP tool calls in the background, allowing long-running operations
 * to return immediately with a task ID and a one-shot completion monitor.
 *
 * <p>Works at the MCP dispatch level — any tool can be made async by passing
 * {@code _background: true} in the tool arguments. No per-tool changes needed.</p>
 *
 * <p>Completed results are retained for 30 minutes before cleanup.</p>
 */
public class AsyncToolExecutor {

    private static final int MAX_CONCURRENT = 8;
    private static final long RESULT_TTL_MS = 30 * 60 * 1000; // 30 minutes

    private final ExecutorService pool;
    private final ScheduledExecutorService cleanup;
    private final ConcurrentHashMap<String, BackgroundTask> tasks = new ConcurrentHashMap<>();
    private final AtomicInteger taskCounter = new AtomicInteger(0);
    private final McpToolProgressLogger logger;

    public AsyncToolExecutor(McpToolProgressLogger logger) {
        this.logger = logger;
        this.pool = Executors.newFixedThreadPool(MAX_CONCURRENT, r -> {
            Thread t = new Thread(r, "mcp-async-tool-" + taskCounter.incrementAndGet());
            t.setDaemon(true);
            return t;
        });

        // Periodic cleanup of stale completed tasks
        cleanup = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "mcp-async-cleanup");
            t.setDaemon(true);
            return t;
        });
        cleanup.scheduleAtFixedRate(this::cleanupStale, 5, 5, TimeUnit.MINUTES);
    }

    /**
     * Submit a tool call for background execution.
     *
     * @param toolName the tool being called
     * @param callable the actual tool execution
     * @return a task ID for a held completion wait or final result retrieval
     */
    public String submit(String toolName, Callable<ToolResult> callable) {
        return submit(toolName, callable, null);
    }

    /** Install the one-shot completion monitor before the worker can finish. */
    public String submit(String toolName, Callable<ToolResult> callable,
                         java.util.function.Consumer<TaskStatus> completionMonitor) {
        return submit(toolName, callable, null, completionMonitor);
    }

    public String submit(String toolName, Callable<ToolResult> callable,
                         java.util.function.Consumer<TaskStatus> onStarted,
                         java.util.function.Consumer<TaskStatus> completionMonitor) {
        String taskId = "bg-" + toolName.replaceAll("[^A-Za-z0-9._-]", "_") + "-" + System.currentTimeMillis()
                + "-" + taskCounter.incrementAndGet();
        BackgroundTask task = new BackgroundTask(taskId, toolName);
        tasks.put(taskId, task);
        // The pool outlives the call; the work still belongs to the caller's session. It also
        // runs as this background task, so the lineage it records is found by the returned id.
        Map<String, String> overlay = new LinkedHashMap<>(SessionEnvironment.current());
        overlay.put(TaskLineage.BACKGROUND_TASK_KEY, taskId);
        Callable<ToolResult> work = () -> SessionEnvironment.call(overlay, callable);
        if (onStarted != null) {
            try {
                onStarted.accept(task.toStatus());
            } catch (RuntimeException observerFailure) {
                System.err.println("MCP task monitor publication failed: " + observerFailure.getMessage());
            }
        }

        pool.submit(() -> {
            String callId = null;
            long start = System.currentTimeMillis();
            try {
                callId = logger != null ? logger.toolStart(toolName, Map.of("_background", "true")) : null;
                ToolResult result = work.call();
                long elapsed = System.currentTimeMillis() - start;
                task.complete(result, elapsed);
                if (logger != null && callId != null) {
                    logger.toolComplete(callId, toolName, elapsed,
                            McpToolProgressLogger.summarizeResult(result));
                }
            } catch (Throwable e) {
                long elapsed = System.currentTimeMillis() - start;
                task.fail(e.getMessage(), elapsed);
                if (logger != null && callId != null) {
                    logger.toolError(callId, toolName, elapsed, e.getMessage());
                }
            } finally {
                task.finished.complete(null);
                synchronized (task) {
                    task.notifyAll();
                }
                if (completionMonitor != null) {
                    try {
                        completionMonitor.accept(task.toStatus());
                    } catch (RuntimeException observerFailure) {
                        System.err.println("MCP task completion notification failed: " + observerFailure.getMessage());
                    }
                }
            }
        });

        return taskId;
    }

    /** Get the current status of a background task. */
    public TaskStatus getStatus(String taskId) {
        BackgroundTask task = tasks.get(taskId);
        if (task == null) return null;
        return task.toStatus();
    }

    /** Held monitor wait: no model-driven status polling or transcript snapshots. */
    public TaskStatus awaitCompletion(String taskId, long timeoutMs) throws InterruptedException {
        BackgroundTask task = tasks.get(taskId);
        if (task == null) return null;
        try {
            task.finished.get(Math.max(1, Math.min(timeoutMs, 300_000)), TimeUnit.MILLISECONDS);
        } catch (TimeoutException ignored) {
            // The monitor stays installed; a later held wait can resume it.
        } catch (ExecutionException impossible) {
            throw new IllegalStateException(impossible);
        }
        return task.toStatus();
    }

    /** A member (multi_task subtask, quorum voter) of a background batch was launched. */
    public void memberStarted(String taskId, String member) {
        BackgroundTask task = tasks.get(taskId);
        if (task == null || member == null) return;
        synchronized (task) {
            if (!task.members.contains(member)) task.members.add(member);
        }
    }

    /** A member of a background batch ended on its own; wakes any held wait on the batch. */
    public void memberFinished(String taskId, String member, boolean success, String outputFile, String output) {
        BackgroundTask task = tasks.get(taskId);
        if (task == null || member == null) return;
        synchronized (task) {
            if (!task.members.contains(member)) task.members.add(member);
            task.ended.add(new MemberCompletion(member, success, outputFile, output == null ? "" : output));
            task.notifyAll();
        }
    }

    /**
     * Held monitor wait that also ends when a member of the batch ends, so a parent can act
     * on a fast subtask without waiting for the slowest one. Each member completion is
     * returned once; when the batch itself has ended its final status wins.
     *
     * @return null for an unknown task
     */
    public MonitorUpdate awaitCompletionOrMember(String taskId, long timeoutMs) throws InterruptedException {
        BackgroundTask task = tasks.get(taskId);
        if (task == null) return null;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1, Math.min(timeoutMs, 300_000)));
        synchronized (task) {
            while (true) {
                if (task.finished.isDone()) return new MonitorUpdate(task.toStatus(), List.of(), List.of());
                if (task.reported < task.ended.size()) {
                    List<MemberCompletion> fresh = List.copyOf(task.ended.subList(task.reported, task.ended.size()));
                    task.reported = task.ended.size();
                    return new MonitorUpdate(task.toStatus(), fresh, task.runningMembers());
                }
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (remainingMs <= 0) return new MonitorUpdate(task.toStatus(), List.of(), task.runningMembers());
                task.wait(remainingMs);
            }
        }
    }

    /** Get all active (non-completed) tasks. */
    public List<TaskStatus> getActiveTasks() {
        List<TaskStatus> active = new ArrayList<>();
        for (BackgroundTask task : tasks.values()) {
            if (task.status == Status.RUNNING) {
                active.add(task.toStatus());
            }
        }
        return active;
    }

    /** Get all tasks (for full status report). */
    public List<TaskStatus> getAllTasks() {
        List<TaskStatus> all = new ArrayList<>();
        for (BackgroundTask task : tasks.values()) {
            all.add(task.toStatus());
        }
        all.sort(Comparator.comparing(t -> t.taskId));
        return all;
    }

    /** Shutdown the executor. */
    public void shutdown() {
        pool.shutdownNow();
        cleanup.shutdownNow();
    }

    private void cleanupStale() {
        long now = System.currentTimeMillis();
        tasks.entrySet().removeIf(e -> {
            BackgroundTask task = e.getValue();
            return task.status != Status.RUNNING
                    && (now - task.completedAt) > RESULT_TTL_MS;
        });
    }

    // ── Inner types ──────────────────────────────────────────────────────────

    enum Status { RUNNING, COMPLETED, FAILED }

    public record TaskStatus(
            String taskId,
            String toolName,
            String status,
            long elapsedMs,
            String resultSummary,
            ToolResult result
    ) {}

    /** One batch member that ended; {@code output} is its full result. */
    public record MemberCompletion(String member, boolean success, String outputFile, String output) {}

    /** What a held batch wait saw: members that ended since the last wait, and those still running. */
    public record MonitorUpdate(TaskStatus status, List<MemberCompletion> members, List<String> running) {}

    private static class BackgroundTask {
        final String taskId;
        final String toolName;
        final CompletableFuture<Void> finished = new CompletableFuture<>();
        /** Batch members in launch order, members that ended in end order, and how many were reported; guarded by this. */
        final List<String> members = new ArrayList<>();
        final List<MemberCompletion> ended = new ArrayList<>();
        int reported;
        final long startedAt;
        volatile Status status = Status.RUNNING;
        volatile ToolResult result;
        volatile String error;
        volatile long completedAt;
        volatile long durationMs;

        BackgroundTask(String taskId, String toolName) {
            this.taskId = taskId;
            this.toolName = toolName;
            this.startedAt = System.currentTimeMillis();
        }

        void complete(ToolResult result, long durationMs) {
            this.result = result;
            this.durationMs = durationMs;
            this.completedAt = System.currentTimeMillis();
            this.status = result != null && result.isError() ? Status.FAILED : Status.COMPLETED;
        }

        /** Caller holds this task's monitor. */
        List<String> runningMembers() {
            List<String> running = new ArrayList<>(members);
            for (MemberCompletion done : ended) running.remove(done.member());
            return List.copyOf(running);
        }

        void fail(String error, long durationMs) {
            this.error = error;
            this.result = ToolResult.error(error == null ? "Background task failed" : error);
            this.durationMs = durationMs;
            this.completedAt = System.currentTimeMillis();
            this.status = Status.FAILED;
        }

        TaskStatus toStatus() {
            Status snapshot = status;
            long elapsed = snapshot == Status.RUNNING
                    ? System.currentTimeMillis() - startedAt
                    : durationMs;
            String summary = switch (snapshot) {
                case RUNNING -> "running for " + elapsed + "ms";
                case COMPLETED -> result != null
                        ? McpToolProgressLogger.summarizeResult(result)
                        : "completed";
                case FAILED -> "failed: " + (error != null ? error
                        : result != null ? McpToolProgressLogger.summarizeResult(result) : "unknown error");
            };
            return new TaskStatus(taskId, toolName, snapshot.name().toLowerCase(Locale.ROOT),
                    elapsed, summary, snapshot == Status.RUNNING ? null : result);
        }
    }
}
