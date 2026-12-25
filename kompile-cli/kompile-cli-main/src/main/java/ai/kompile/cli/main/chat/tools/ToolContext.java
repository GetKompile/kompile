/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.agent.DirectSubagentSupervision;
import ai.kompile.cli.main.chat.agent.SessionEnvironment;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.workflow.WorkflowTeamEnforcement;
import ai.kompile.cli.plugin.api.tools.ToolInvocationContext;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Context passed to every tool execution. Contains session info,
 * permission checking, working directory, and cancellation signal.
 */
public class ToolContext implements ToolInvocationContext {
    private static final Set<String> PROVIDER_MEMORY_DIRS = Set.of(
            ".claude", ".codex", ".gemini", ".qwen", ".opencode");

    private final String sessionId;
    private final AgentConfig agent;
    private final PermissionService permissionService;
    private final Path workingDirectory;
    private volatile AtomicBoolean aborted;
    private volatile BooleanSupplier additionalAbortCheck;
    private volatile BooleanSupplier selfBackgroundRequest;
    private final ToolRegistry toolRegistry;
    private volatile Consumer<String> outputConsumer;
    private volatile boolean autoApproveAll = false;
    private DirectSubagentSupervision.Contract subagentSupervision;
    private boolean supervisedChild;
    private boolean hookExecutionSuppressed = "1".equals(SessionEnvironment.get("KOMPILE_HOOK_RUNNING"));

    /** Host-owned recursion state; socket hosts must override the daemon JVM's inherited environment. */
    public boolean isHookExecutionSuppressed() { return hookExecutionSuppressed; }
    public void setHookExecutionSuppressed(boolean suppressed) { hookExecutionSuppressed = suppressed; }
    private ai.kompile.cli.main.chat.enforcer.JudgeControl judgeControl;
    private boolean judgeToolCallScoped;
    private volatile WorkflowTeamEnforcement workflow;
    private volatile String coordinationAgent;
    private volatile ProductManagedWorkTracker productManagedWork;
    private boolean managedWorkOnly;
    /**
     * The session's coordination manager, for tools whose guard lives in the context
     * rather than a constructor argument (the shell tools' edit-lock gate). May be null
     * in schema-only or legacy constructions; every production host sets it.
     */
    private volatile ai.kompile.cli.main.coordination.CoordinationStateManager coordinator;

    /**
     * Notes for writes the {@code /tmp} write ban redirected into the session's scratch
     * directory, drained by the registry into the tool result so the agent learns where
     * the file actually landed.
     */
    private final List<String> tmpRedirectNotes = new ArrayList<>();

    /** Scoped memories already surfaced via action-time delivery in this session (at most once each). */
    private final Set<String> deliveredScopedMemories = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Returns true the first time {@code memoryKey} is surfaced in this session. */
    public boolean markScopedMemoryDelivered(String memoryKey) {
        return memoryKey != null && !memoryKey.isBlank() && deliveredScopedMemories.add(memoryKey);
    }

    /** Records one redirected write for the next result the registry renders. */
    void noteTmpRedirect(String note) {
        if (note != null && !note.isBlank()) tmpRedirectNotes.add(note);
    }

    /**
     * Drains and joins all recorded redirect notes ("path … redirected to path"), or
     * {@code null} when no write was redirected since the last drain.
     */
    public String drainTmpRedirectNotes() {
        if (tmpRedirectNotes.isEmpty()) return null;
        String joined = String.join("\n", tmpRedirectNotes);
        tmpRedirectNotes.clear();
        return joined;
    }

    /** The session's coordination manager, or null when the host did not provide one. */
    public ai.kompile.cli.main.coordination.CoordinationStateManager getCoordinator() {
        return coordinator;
    }

    /** Called once by the host when the session's coordinator is created. */
    public void bindCoordinator(
            ai.kompile.cli.main.coordination.CoordinationStateManager coordinator) {
        this.coordinator = coordinator;
    }

    /** Optional session lifecycle observer; null preserves ordinary tool behavior. */
    public void linkProductManagedWork(ProductManagedWorkTracker tracker) { productManagedWork = tracker; }
    public ProductManagedWorkTracker getProductManagedWork() { return productManagedWork; }

    /**
     * A registered crawl may outlive its initiating turn. This is not a tool-execution
     * capability: no registry, permission service, approval bypass or turn output sink is retained.
     * The product tracker, rather than a completed turn's abort check, owns its lifetime.
     */
    public ToolContext forkForManagedWork(String kind, String id) {
        ProductManagedWorkTracker tracker = productManagedWork;
        if (tracker == null || !tracker.owns(kind, id)) {
            throw new IllegalStateException("Managed worker must be registered before execution");
        }
        ToolContext worker = new ToolContext(sessionId, agent, null, workingDirectory, null);
        worker.productManagedWork = tracker;
        worker.managedWorkOnly = true;
        worker.linkAbortCheck(tracker::isAdmissionStopped);
        return worker;
    }

    public boolean isSupervisedChild() { return supervisedChild; }

    /**
     * Agent identity this context acts as for edit-lock ownership inside the shared
     * coordination session, or {@code null} when none is known. Native subagent runners
     * set it to the subagent's own id, so the edit coordinator and the edit/write tools
     * arbitrate between sibling subagents that share one coordination session, and so that
     * their tool calls renew that subagent's edit-lock lease. MCP tool calls carry no
     * context identity: subagents behind one MCP connection pass {@code agent_name} to
     * {@code edit_coordinator} and the edit tools instead. A known identity here wins over
     * {@code agent_name}.
     */
    public String getCoordinationAgent() { return coordinationAgent; }

    public void setCoordinationAgent(String coordinationAgent) {
        this.coordinationAgent = coordinationAgent == null || coordinationAgent.isBlank()
                ? null : coordinationAgent.trim();
    }

    private String progressSessionId;
    private String progressRunId;

    /**
     * Where an in-process subagent's {@code progress} reports go: the orchestrating
     * session's log, tagged with this child's run id. Null when this context is not a
     * subagent run (managed CLI children carry the same identity in their environment).
     */
    public void bindProgressReport(String sessionId, String runId) {
        this.progressSessionId = sessionId;
        this.progressRunId = runId;
    }

    public String getProgressSessionId() { return progressSessionId; }

    public String getProgressRunId() { return progressRunId; }
    public ai.kompile.cli.main.chat.enforcer.JudgeControl getJudgeControl() { return judgeControl; }
    public boolean isJudgeToolCallScoped() { return judgeToolCallScoped; }
    public void bindJudgeControl(ai.kompile.cli.main.chat.enforcer.JudgeControl control, boolean toolCallScoped) {
        this.judgeControl = control;
        this.judgeToolCallScoped = toolCallScoped;
    }

    public DirectSubagentSupervision.Contract getSubagentSupervision() {
        return subagentSupervision;
    }

    public void setSubagentSupervision(
            DirectSubagentSupervision.Contract contract) {
        this.subagentSupervision = contract;
    }

    public void markSupervisedChild() { supervisedChild = true; }

    /**
     * Binds the workflow participant this context acts as. Every permission check
     * then also applies that participant's capabilities, so a participant without
     * edit rights cannot edit, write, patch, or run state-changing commands, and a
     * chat-only participant cannot use tools at all. {@code null} unbinds.
     */
    public void bindWorkflow(WorkflowTeamEnforcement workflow) { this.workflow = workflow; }

    /** The workflow participant this context acts as, or {@code null} outside a workflow. */
    public WorkflowTeamEnforcement getWorkflow() { return workflow; }

    private volatile String usageParentSessionId;

    /**
     * File-read snapshots keyed by sessionId + path, shared process-wide. Deliberately static:
     * the MCP servers construct short-lived ToolContext instances (McpStdioCommand caches one
     * per pool thread, McpSocketSession builds one per tool call), so instance-scoped snapshots
     * were lost between a read and the following edit/write/patch — every mutation was rejected
     * with "has not been read in this tool session". The sessionId in the key preserves
     * per-session isolation; the access-order LRU bounds memory in long-lived daemons.
     */
    private static final int MAX_FILE_READ_SNAPSHOTS = 8192;
    private static final Map<String, FileSnapshot> FILE_READ_SNAPSHOTS =
            Collections.synchronizedMap(new LinkedHashMap<>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, FileSnapshot> eldest) {
                    return size() > MAX_FILE_READ_SNAPSHOTS;
                }
            });

    public ToolContext(String sessionId, AgentConfig agent,
                       PermissionService permissionService,
                       Path workingDirectory, ToolRegistry toolRegistry) {
        this.sessionId = sessionId;
        this.agent = agent;
        this.permissionService = permissionService;
        this.workingDirectory = workingDirectory;
        this.aborted = new AtomicBoolean(false);
        this.toolRegistry = toolRegistry;
    }

    public String getSessionId() { return sessionId; }

    /**
     * The chat whose usage the subagents of this context roll up under, when that is not
     * {@link #getSessionId()}: an MCP task runs in its own {@code kompile-task-…} session, but its
     * workers' cost belongs to the chat that asked for the task. Null means {@link #getSessionId()}.
     */
    public String getUsageParentSessionId() { return usageParentSessionId; }
    public void setUsageParentSessionId(String sessionId) {
        this.usageParentSessionId = sessionId == null || sessionId.isBlank() ? null : sessionId;
    }

    public AgentConfig getAgent() { return agent; }
    public PermissionService getPermissionService() { return permissionService; }
    public Path getWorkingDirectory() { return workingDirectory; }
    public ToolRegistry getToolRegistry() { return toolRegistry; }

    /**
     * The tool surface this context's activations change. A worker gets its own (its preload
     * set plus what it activates), so its activations never alter the parent chat's tools;
     * null means the registry's shared manager.
     */
    private volatile DynamicToolManager toolSurface;

    public DynamicToolManager getToolSurface() { return toolSurface; }

    public void setToolSurface(DynamicToolManager toolSurface) { this.toolSurface = toolSurface; }

    private volatile ComputerUseRecorder computerUseRecorder;
    private volatile String activeProvider;
    private volatile String activeModel;

    /**
     * Standardized computer-use trajectory recorder for this execution context.
     * Falls back to {@link ComputerReplayStore#sharedRecorder()} unless explicitly overridden
     * or disabled via {@code KOMPILE_COMPUTER_USE_RECORDING=off}.
     */
    public ComputerUseRecorder getComputerUseRecorder() {
        ComputerUseRecorder configured = this.computerUseRecorder;
        if (configured != null) {
            return configured;
        }
        return ComputerReplayStore.sharedRecorder();
    }

    public void setComputerUseRecorder(ComputerUseRecorder recorder) {
        this.computerUseRecorder = recorder;
    }

    public String getActiveProvider() { return activeProvider; }
    public String getActiveModel() { return activeModel; }

    public void setActiveModelMetadata(String provider, String model) {
        this.activeProvider = provider;
        this.activeModel = model;
    }

    public boolean isAborted() {
        BooleanSupplier additional = additionalAbortCheck;
        return aborted.get() || (additional != null && additional.getAsBoolean());
    }
    public void abort() { aborted.set(true); }
    public AtomicBoolean getAbortSignal() { return aborted; }

    /**
     * Makes this context observe the caller's cancellation signal. Child contexts
     * use the exact same flag so an Escape cancellation reaches running tools and
     * nested subagents instead of stopping only the outer agent loop.
     */
    public void linkAbortSignal(AtomicBoolean sharedAbortSignal) {
        if (sharedAbortSignal != null) {
            this.aborted = sharedAbortSignal;
        }
    }

    /** Observe another cancellation source without sharing mutation ownership. */
    public void linkAbortCheck(BooleanSupplier additionalAbortCheck) {
        this.additionalAbortCheck = additionalAbortCheck;
    }

    /**
     * Install the owning turn's backgrounding hook so a tool can detach its own
     * blocking work (the agent-initiated equivalent of the user's Ctrl+B).
     * The supplier returns true only when the request was accepted and the
     * current invocation will be transferred; the caller must then return a
     * placeholder result without running the work synchronously.
     */
    public void linkSelfBackgroundRequest(BooleanSupplier selfBackgroundRequest) {
        this.selfBackgroundRequest = selfBackgroundRequest;
    }

    /**
     * Request that the owning turn detach this tool invocation. Returns false
     * when no hook is installed (headless tools, subagent child contexts,
     * legacy callers) or the turn cannot currently be backgrounded — callers
     * must fall back to synchronous execution.
     */
    public boolean requestSelfBackground() {
        BooleanSupplier supplier = selfBackgroundRequest;
        try {
            return supplier != null && supplier.getAsBoolean();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Returns the output consumer for streaming progress to the caller, or null if not set.
     */
    public Consumer<String> getOutputConsumer() { return outputConsumer; }

    /**
     * Set a consumer that receives progress/output lines from tool execution.
     */
    public void setOutputConsumer(Consumer<String> outputConsumer) {
        this.outputConsumer = outputConsumer;
    }

    /**
     * Create an execution-local view for one synchronous tool call. It shares
     * the turn abort signal and immutable session services, but its output sink
     * can be detached independently if the worker outlives a cancelled owner.
     */
    public ToolContext forkForToolExecution() {
        ToolContext child = new ToolContext(
                sessionId, agent, permissionService, workingDirectory, toolRegistry);
        child.linkAbortSignal(aborted);
        child.linkAbortCheck(additionalAbortCheck);
        child.linkSelfBackgroundRequest(selfBackgroundRequest);
        child.setAutoApproveAll(autoApproveAll);
        child.setOutputConsumer(outputConsumer);
        child.subagentSupervision = subagentSupervision;
        child.supervisedChild = supervisedChild;
        child.hookExecutionSuppressed = hookExecutionSuppressed;
        child.bindJudgeControl(judgeControl, judgeToolCallScoped);
        child.workflow = workflow;
        child.coordinationAgent = coordinationAgent;
        child.coordinator = coordinator;
        child.productManagedWork = productManagedWork;
        child.managedWorkOnly = managedWorkOnly;
        return child;
    }

    /**
     * Emit one display/progress entry through the caller-owned output channel.
     * Interactive standard chat installs a JLine-safe consumer so asynchronous
     * tool and subagent output is inserted above the live input editor. Headless
     * and legacy callers retain stdout as a compatibility fallback.
     */
    public void emitOutput(String output) {
        String line = output == null ? "" : output;
        Consumer<String> consumer = outputConsumer;
        if (consumer != null) {
            consumer.accept(line);
        } else {
            System.out.println(line);
        }
    }

    /**
     * Returns true if all permission prompts should be automatically approved.
     */
    public boolean isAutoApproveAll() { return autoApproveAll; }

    /**
     * Set whether to auto-approve all permission requests without prompting.
     */
    public void setAutoApproveAll(boolean autoApproveAll) {
        this.autoApproveAll = autoApproveAll;
    }

    /**
     * Check permission for a tool action. Throws ToolExecutionException
     * if permission is denied.
     */
    public void checkPermission(String permissionKey, String description) throws ToolExecutionException {
        if (managedWorkOnly) {
            throw new ToolExecutionException("Managed job context cannot execute generic tools", true);
        }
        if (supervisedChild && ai.kompile.cli.main.chat.agent.SubagentDelegationGuard.DELEGATION_TOOLS
                .contains(permissionKey)) {
            throw new ToolExecutionException(
                    ai.kompile.cli.main.chat.agent.SubagentDelegationGuard.message(permissionKey), true);
        }
        WorkflowTeamEnforcement team = workflow;
        if (team != null) {
            WorkflowTeamEnforcement.ToolDecision decision = team.evaluateToolUse(permissionKey);
            if (!decision.allowed()) {
                throw new ToolExecutionException(decision.reason(), true);
            }
        }
        if (supervisedChild && subagentSupervision != null && subagentSupervision.ceiling() != null) {
            var level = subagentSupervision.ceiling().permissions().get(permissionKey);
            if (level != PermissionService.PermissionLevel.ALLOW) {
                throw new ToolExecutionException("Inherited parent permission ceiling: " + permissionKey
                        + " (" + level + "); obtain parent approval before delegating this action", true);
            }
        }
        if (autoApproveAll) {
            return;
        }
        PermissionService.PermissionResult result = permissionService.check(agent, permissionKey, description);
        if (result == PermissionService.PermissionResult.DENIED
                || result == PermissionService.PermissionResult.ASKED_AND_DENIED) {
            throw new ToolExecutionException("Permission denied: " + permissionKey + " - " + description, true);
        }
    }

    /**
     * Resolve a path relative to the working directory.
     * Returns absolute path, ensuring it doesn't escape the working directory
     * without explicit permission.
     */
    public Path resolvePath(String path) throws ToolExecutionException {
        Path resolved = workingDirectory.resolve(path).normalize();
        checkNotAntigravityBrain(path, resolved.toAbsolutePath().normalize());
        if (!resolved.startsWith(workingDirectory)) {
            // External directory access - check permission
            checkPermission("external_directory",
                    "Access path outside working directory: " + resolved);
        }
        return resolved;
    }

    /**
     * Resolve a path for a generic file mutation. Managed memory is not an ordinary
     * project file: its indexes, typed records, and graph state must stay consistent,
     * so only the {@code memory} tool (or a specialized state tool such as
     * {@code todowrite}) may change it.
     */
    public Path resolveMutationPath(String path) throws ToolExecutionException {
        Path candidate = workingDirectory.resolve(path).normalize();
        Path normalized = candidate.toAbsolutePath().normalize();
        checkNotAntigravityBrain(path, normalized);
        if (supervisedChild && (isSupervisionConfiguration(normalized)
                || isSupervisionConfiguration(resolveThroughExistingAncestors(normalized)))) {
            throw new ToolExecutionException("Subagents cannot modify enforcement or configuration: "
                    + normalized, true);
        }
        if (isManagedMemoryPath(normalized)
                || isManagedMemoryPath(resolveThroughExistingAncestors(normalized))) {
            throw new ToolExecutionException(
                    "Direct file mutation of managed memory is blocked: " + normalized
                            + ". Use the `memory` MCP tool instead"
                            + " (`todowrite` for transcript-session task state).",
                    true);
        }
        // Writes to OS temp are banned; scratch files belong to the session under the
        // Kompile home, where transcript retention and the session-tmp gc target own them.
        // Paths inside the working directory are project files wherever the project lives
        // (a project may itself sit under an OS temp root, as in tests) — never redirected.
        if (!normalized.startsWith(workingDirectory.toAbsolutePath().normalize())
                && ai.kompile.cli.common.gc.SessionTmpPaths.osTmpRootOf(normalized) != null) {
            Path redirected = ai.kompile.cli.common.gc.SessionTmpPaths.redirect(sessionId, normalized);
            if (redirected == null) {
                throw new ToolExecutionException(
                        "Writes to " + normalized + " are banned and this session has no scratch"
                                + " directory to redirect into. Write inside the project instead.",
                        true);
            }
            noteTmpRedirect(ai.kompile.cli.common.gc.SessionTmpPaths.redirectNote(normalized, redirected));
            return redirected;
        }
        return resolvePath(path);
    }

    private boolean isSupervisionConfiguration(Path path) {
        Path project = workingDirectory.toAbsolutePath().normalize();
        Path home = Path.of(System.getProperty("user.home")).toAbsolutePath().normalize();
        // Generated-project managed config is rooted at the project, not any source package named config.
        if (path.startsWith(project.resolve("config")) || path.startsWith(home.resolve(".kompile"))) return true;
        for (Path part : path) {
            String name = part.toString().toLowerCase(Locale.ROOT);
            if (PROVIDER_MEMORY_DIRS.contains(name) || name.equals(".kompile")
                    || name.equals("agents.md")
                    || name.equals("claude.md") || name.equals(".mcp.json")
                    || name.equals("gemini.md") || name.equals(".cursorrules")
                    || name.equals(".windsurfrules") || name.equals("copilot-instructions.md")
                    || name.equals("kompile.project.json")
                    || name.equals("system-prompt.md") || name.equals("system-prompts")) return true;
        }
        return false;
    }

    private void checkNotAntigravityBrain(String rawPath, Path normalized) throws ToolExecutionException {
        if (isAntigravityBrainPath(normalized)
                || isAntigravityBrainPath(resolveThroughExistingAncestors(normalized))) {
            throw antigravityBrainException(normalized);
        }
        if (rawPath != null) {
            String trimmed = rawPath.trim();
            if (trimmed.startsWith("~/") || trimmed.startsWith("~\\")) {
                Path expanded = Path.of(System.getProperty("user.home") + trimmed.substring(1))
                        .toAbsolutePath().normalize();
                if (isAntigravityBrainPath(expanded)
                        || isAntigravityBrainPath(resolveThroughExistingAncestors(expanded))) {
                    throw antigravityBrainException(expanded);
                }
            }
        }
    }

    private static ToolExecutionException antigravityBrainException(Path path) {
        return new ToolExecutionException(
                "Direct access to Antigravity's brain directory is blocked: " + path
                        + ". Use Kompile's `memory` MCP tool instead (`mcp_kompile_memory` / `memory` "
                        + "with action=recall, read, list, or save).",
                true);
    }

    /** True when {@code path} is inside Antigravity's {@code brain} directory ({@code antigravity-cli/brain} or {@code antigravity/brain}). */
    public static boolean isAntigravityBrainPath(Path path) {
        if (path == null) return false;
        String previous = null;
        for (Path part : path) {
            String name = part.toString().toLowerCase(Locale.ROOT);
            if ("brain".equals(name)
                    && ("antigravity-cli".equals(previous) || "antigravity".equals(previous))) {
                return true;
            }
            previous = name;
        }
        return false;
    }

    private static boolean isManagedMemoryPath(Path path) {
        if (path == null) return false;
        String previous = null;
        boolean insideProviderState = false;
        for (Path part : path) {
            String name = part.toString().toLowerCase(Locale.ROOT);
            if ("memory".equals(name)
                    && (".kompile".equals(previous) || insideProviderState)) {
                return true;
            }
            if (PROVIDER_MEMORY_DIRS.contains(name)) {
                insideProviderState = true;
            }
            previous = name;
        }
        return false;
    }

    /** Follow an existing symlink ancestor so aliases cannot bypass the memory boundary. */
    private static Path resolveThroughExistingAncestors(Path path) {
        Path existing = path;
        while (existing != null && !Files.exists(existing)) {
            existing = existing.getParent();
        }
        if (existing == null) return path;
        try {
            return existing.toRealPath().resolve(existing.relativize(path)).normalize();
        } catch (IOException ignored) {
            return path;
        }
    }

    /**
     * Record the current file metadata after a successful read or write. Edit/write tools
     * use this to reject stale writes when the file changed after the agent last saw it.
     */
    public void recordFileRead(Path path) {
        try {
            FILE_READ_SNAPSHOTS.put(snapshotKey(path), FileSnapshot.from(path));
        } catch (IOException ignored) {
            FILE_READ_SNAPSHOTS.remove(snapshotKey(path));
        }
    }

    /** Returns true when the file was read in this session and still has the same metadata. */
    public boolean hasFreshFileRead(Path path) {
        FileSnapshot previous = FILE_READ_SNAPSHOTS.get(snapshotKey(path));
        if (previous == null) {
            return false;
        }
        try {
            return previous.equals(FileSnapshot.from(normalizeFilePath(path)));
        } catch (IOException e) {
            return false;
        }
    }

    public String staleReadMessage(Path path, String operation) {
        return "Refusing to " + operation + " " + path
                + " because it has not been read in this tool session or changed since it was read. "
                + "Call read on the file before modifying it.";
    }

    /** Newline separator: cannot occur in a session id or a sane absolute path. */
    private String snapshotKey(Path path) {
        return sessionId + "\n" + normalizeFilePath(path);
    }

    private Path normalizeFilePath(Path path) {
        return path.toAbsolutePath().normalize();
    }

    private record FileSnapshot(FileTime lastModifiedTime, long size, Object fileKey) {
        static FileSnapshot from(Path path) throws IOException {
            BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class);
            return new FileSnapshot(attrs.lastModifiedTime(), attrs.size(), attrs.fileKey());
        }
    }
}
