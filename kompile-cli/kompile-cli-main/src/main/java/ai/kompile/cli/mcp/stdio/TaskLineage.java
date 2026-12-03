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
import ai.kompile.cli.main.chat.tools.BackgroundProcessManager;
import ai.kompile.cli.main.chat.tools.ToolResult;

import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.function.Consumer;

/**
 * Durable lineage for delegated work. Every delegation call ({@code task}, {@code multi_task},
 * {@code quorum_task}, a {@code subagent_resume} resume) and every subagent it launches is a
 * {@link TaskRecord} in the project's {@link TaskRegistry}, linked by {@code parentTaskId}. The
 * id a caller was handed (a {@code bg-task-…} id, a subagent session id) therefore resolves to
 * the children doing the work and to their live output, from any process, while they run.
 *
 * <p>The parent id travels in the {@link SessionEnvironment} overlay, which every hand-off to
 * another thread already carries (background submission, multi_task subtasks, quorum voters),
 * so a child records its parent without any caller passing it down.</p>
 *
 * <p>Recording is best effort: a registry that cannot be written never fails the delegation.</p>
 */
public final class TaskLineage {

    /** The delegation or subagent this thread works for; what it launches records it as parent. */
    public static final String PARENT_TASK_KEY = "KOMPILE_PARENT_TASK_ID";
    /** The id {@link AsyncToolExecutor} returned for the background call this thread runs. */
    public static final String BACKGROUND_TASK_KEY = "KOMPILE_BACKGROUND_TASK_ID";
    /** The multi_task subtask or quorum voter label this thread runs as. */
    public static final String SUBTASK_NAME_KEY = "KOMPILE_SUBTASK_NAME";

    /** Record type of a launched child, as opposed to the delegation tool that launched it. */
    public static final String SUBAGENT_TYPE = "subagent";

    private static final Set<String> DELEGATION_TOOLS = Set.of("task", "multi_task", "quorum_task");
    private static final int PROMPT_SUMMARY_CHARS = 300;
    private static final int RESULT_SUMMARY_CHARS = 500;

    private TaskLineage() {
    }

    /** Whether some call of {@code toolName} launches subagents. */
    public static boolean mayDelegate(String toolName) {
        return DELEGATION_TOOLS.contains(toolName) || "subagent_resume".equals(toolName);
    }

    /** Whether this call of {@code toolName} launches subagents and so gets a lineage record. */
    public static boolean isDelegation(String toolName, Map<String, Object> arguments) {
        if (DELEGATION_TOOLS.contains(toolName)) return true;
        return "subagent_resume".equals(toolName) && arguments != null
                && "resume".equals(String.valueOf(arguments.get("action")));
    }

    /**
     * The registry for work started from {@code workDir}: the project that owns the nearest
     * {@code .kompile} directory, where its process-output logs also live, so a task launched
     * from a subdirectory is found from the project root and the other way round.
     */
    public static TaskRegistry registry(Path workDir) {
        Path kompileDir = BackgroundProcessManager.locateOutputRoot(workDir);
        Path owner = kompileDir.getParent();
        return new TaskRegistry(owner != null ? owner : kompileDir);
    }

    /** The task this thread works for, or null. */
    public static String currentParent() {
        return blankToNull(SessionEnvironment.get(PARENT_TASK_KEY));
    }

    /** Run {@code work} as task {@code taskId}: the subagents it launches record it as their parent. */
    public static <T> T callAs(String taskId, Callable<T> work) throws Exception {
        return SessionEnvironment.call(childOverlay(SessionEnvironment.current(), taskId), work);
    }

    /**
     * The identity work done for task {@code taskId} carries: {@code base} with {@code taskId} as
     * parent, minus the single-use keys that belong to the caller (its background id, its
     * subtask label), so nothing below it records under the caller's ids.
     */
    public static Map<String, String> childOverlay(Map<String, String> base, String taskId) {
        Map<String, String> overlay = new LinkedHashMap<>(base == null ? Map.of() : base);
        overlay.remove(BACKGROUND_TASK_KEY);
        overlay.remove(SUBTASK_NAME_KEY);
        if (taskId != null && !taskId.isBlank()) overlay.put(PARENT_TASK_KEY, taskId);
        return overlay;
    }

    /**
     * {@code work} bound to the calling thread's session and running as subtask {@code name},
     * for handing to another thread; the subagent it launches records the name.
     */
    public static <T> Callable<T> wrapNamed(String name, Callable<T> work) {
        Map<String, String> overlay = new LinkedHashMap<>(SessionEnvironment.current());
        if (name != null && !name.isBlank()) overlay.put(SUBTASK_NAME_KEY, name);
        return () -> SessionEnvironment.call(overlay, work);
    }

    /**
     * Run a delegation call under a lineage record: the background id it was returned as, or a
     * fresh id for a call its caller waits on. Its subagents record it as their parent.
     */
    public static ToolResult track(Path workDir, String toolName, Map<String, Object> arguments,
                                   Callable<ToolResult> work) throws Exception {
        if (!isDelegation(toolName, arguments)) return work.call();
        if (arguments == null) arguments = Map.of();
        evictStale(workDir);
        String background = blankToNull(SessionEnvironment.get(BACKGROUND_TASK_KEY));
        String id = background != null ? background : TaskRegistry.generateId(toolName);
        Handle handle = start(workDir, TaskRecord.builder()
                .taskId(id)
                .taskType(toolName)
                .agentName(text(arguments.get("agent")))
                .roleName(text(arguments.get("role")))
                .description(text(arguments.get("description")))
                .promptSummary(promptSummary(toolName, arguments))
                .build());
        try {
            ToolResult result = callAs(id, work);
            if (result == null) handle.failed("No result");
            else if (result.isError()) handle.failed(result.getOutput());
            else handle.completed(result.getOutput());
            return result;
        } catch (InterruptedException e) {
            handle.cancelled(e.getMessage());
            throw e;
        } catch (Exception | Error e) {
            handle.failed(e.getClass().getSimpleName() + ": " + e.getMessage());
            throw e;
        }
    }

    /**
     * Persist {@code record} as RUNNING, owned by this process. Parent and subtask label default
     * to the ones this thread works under.
     */
    public static Handle start(Path workDir, TaskRecord record) {
        TaskRegistry registry = null;
        try {
            registry = registry(workDir);
            Instant now = Instant.now();
            if (record.getParentTaskId() == null) {
                String parent = currentParent();
                if (parent != null && !parent.equals(record.getTaskId())) record.setParentTaskId(parent);
            }
            if (record.getSubtaskName() == null) {
                record.setSubtaskName(blankToNull(SessionEnvironment.get(SUBTASK_NAME_KEY)));
            }
            if (record.getChildTaskIds() == null) record.setChildTaskIds(new java.util.ArrayList<>());
            record.setPromptSummary(clip(record.getPromptSummary(), PROMPT_SUMMARY_CHARS));
            record.setStatus(TaskRecord.Status.RUNNING);
            record.setPid(-1);
            record.setOwnerPid(ProcessHandle.current().pid());
            record.setExitCode(-1);
            record.setCreatedAt(now);
            record.setStartedAt(now);
            record.setLastActivity(now);
            if (record.getWorkDir() == null && workDir != null) {
                record.setWorkDir(workDir.toAbsolutePath().normalize().toString());
            }
            registry.create(record);
        } catch (RuntimeException e) {
            System.err.println("[TaskLineage] Could not record task " + record.getTaskId() + ": " + e.getMessage());
            registry = null;
        }
        return new Handle(registry, record.getTaskId());
    }

    /** Drop records that ended more than a day ago, so the registry stays bounded. */
    public static void evictStale(Path workDir) {
        try {
            registry(workDir).evictStale();
        } catch (RuntimeException e) {
            System.err.println("[TaskLineage] Could not evict stale tasks: " + e.getMessage());
        }
    }

    /** Point the recorded task {@code taskId} at live output another component writes for it. */
    public static void attachOutput(Path workDir, String taskId, String outputPath, String transcriptPath) {
        if (taskId == null || taskId.isBlank()) return;
        try {
            registry(workDir).update(taskId, record -> {
                if (outputPath != null) record.setOutputPath(outputPath);
                if (transcriptPath != null) record.setTranscriptPath(transcriptPath);
            });
        } catch (RuntimeException e) {
            System.err.println("[TaskLineage] Could not attach output to task " + taskId + ": " + e.getMessage());
        }
    }

    /** A recorded task's terminal transition; each method is a no-op once the record ended. */
    public static final class Handle {
        private final TaskRegistry registry;
        private final String taskId;
        private volatile boolean ended;

        private Handle(TaskRegistry registry, String taskId) {
            this.registry = registry;
            this.taskId = taskId;
        }

        public String taskId() {
            return taskId;
        }

        /** Amend the running record (e.g. a transcript path known only after launch). */
        public void update(Consumer<TaskRecord> mutator) {
            if (registry == null || ended) return;
            try {
                registry.update(taskId, mutator);
            } catch (RuntimeException e) {
                System.err.println("[TaskLineage] Could not update task " + taskId + ": " + e.getMessage());
            }
        }

        public void completed(String summary) {
            end(record -> record.markCompleted(0, clip(summary, RESULT_SUMMARY_CHARS), null));
        }

        public void failed(String error) {
            end(record -> record.markFailed(1, clip(error, RESULT_SUMMARY_CHARS)));
        }

        public void cancelled(String reason) {
            end(record -> {
                record.markCancelled();
                record.setResultSummary(clip(reason, RESULT_SUMMARY_CHARS));
            });
        }

        private void end(Consumer<TaskRecord> transition) {
            if (ended) return;
            ended = true;
            if (registry == null) return;
            try {
                registry.update(taskId, transition);
            } catch (RuntimeException e) {
                System.err.println("[TaskLineage] Could not finish task " + taskId + ": " + e.getMessage());
            }
        }
    }

    // ── Helpers ──────────────────────────────────────────────────────────

    private static String promptSummary(String toolName, Map<String, Object> arguments) {
        if ("multi_task".equals(toolName) && arguments.get("subtasks") instanceof List<?> subtasks) {
            StringBuilder names = new StringBuilder(subtasks.size() + " subtasks:");
            for (Object subtask : subtasks) {
                Object name = subtask instanceof Map<?, ?> map ? map.get("name") : null;
                names.append(' ').append(name == null ? "?" : name);
            }
            return names.toString();
        }
        if ("subagent_resume".equals(toolName)) {
            return "resume " + text(arguments.get("session_id")) + ": " + text(arguments.get("prompt"));
        }
        return text(arguments.get("prompt"));
    }

    private static String text(Object value) {
        return value == null ? null : blankToNull(String.valueOf(value));
    }

    static String clip(String value, int max) {
        if (value == null) return null;
        String stripped = value.strip();
        return stripped.length() <= max ? stripped : stripped.substring(0, max - 1) + "…";
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
