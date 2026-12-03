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

package ai.kompile.cli.main.codeindex;

import ai.kompile.cli.main.chat.BackgroundTaskManager;
import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.agent.CodeNavigationGuidance;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.render.TerminalRenderer;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.cli.main.chat.tools.BackgroundProcessManager;
import ai.kompile.cli.main.chat.tools.CodeSearchTool;
import ai.kompile.cli.main.chat.tools.DraftTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.chat.tui.StatusBar;
import ai.kompile.utils.AnsiConstants;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end verification of:
 * <ul>
 *   <li>Auto-projection defaulting OFF to prevent per-edit heap spikes.</li>
 *   <li>Automatic background indexing on session startup for git/project roots.</li>
 *   <li>Draft create staying isolated from {@code index.db} while {@code draft apply/revert}
 *       batch-update the background code index.</li>
 *   <li>Lock-contention retry preserving dirty paths rather than dropping peer edits.</li>
 *   <li>Single-leader {@code watcher.lock} deduplicating watchers across sessions.</li>
 *   <li>Honest capability gating and harness indicators ({@link StatusBar}, {@link TerminalRenderer}).</li>
 * </ul>
 */
@TemporaryUserHome
class CodeIndexAutoSyncAndHarnessStateTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir Path repo;

    private String previousWatch;
    private String previousAutoProject;
    private String previousReadWait;

    @BeforeEach
    void setUp() {
        previousWatch = System.getProperty("KOMPILE_CODE_INDEX_WATCH");
        previousAutoProject = System.getProperty("KOMPILE_CODE_INDEX_AUTO_PROJECT");
        previousReadWait = System.getProperty("KOMPILE_CODE_INDEX_READ_WAIT_MS");
        System.clearProperty("KOMPILE_CODE_INDEX_AUTO_PROJECT");
        System.setProperty("KOMPILE_CODE_INDEX_WATCH", "false");
        System.setProperty("KOMPILE_CODE_INDEX_READ_WAIT_MS", "5000");
        BackgroundIndexService.resetForTests();
    }

    @AfterEach
    void tearDown() {
        BackgroundIndexService.resetForTests();
        restore("KOMPILE_CODE_INDEX_WATCH", previousWatch);
        restore("KOMPILE_CODE_INDEX_AUTO_PROJECT", previousAutoProject);
        restore("KOMPILE_CODE_INDEX_READ_WAIT_MS", previousReadWait);
    }

    private static void restore(String key, String prev) {
        if (prev == null) System.clearProperty(key);
        else System.setProperty(key, prev);
    }

    private static void awaitTrue(BooleanSupplier cond, long timeoutMs, String what) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!cond.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("Timed out waiting for: " + what);
            }
            try {
                Thread.sleep(40);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("Interrupted waiting for: " + what);
            }
        }
    }

    @Test
    void autoProjectDefaultsOffAndSessionStartAutoIndexesGitRepo() throws Exception {
        Files.createDirectories(repo.resolve(".git"));
        Files.writeString(repo.resolve("App.java"), "public class App { public void boot() {} }\n");

        BackgroundIndexService bg = BackgroundIndexService.getInstance();
        assertFalse(bg.autoProjectEnabled(), "auto KGraph projection must default off");
        AtomicInteger projections = new AtomicInteger();
        bg.setProjectionPublisherForTests((root, id, inc, exc) -> {
            projections.incrementAndGet();
            return null;
        });

        String projectId = bg.ensureSessionIndex(repo);
        assertNotNull(projectId, "git repo below $HOME should auto-start background indexing");

        awaitTrue(() -> bg.stateForProject(projectId, repo).phase() == CodeIndexState.Phase.READY,
                15_000, "background initial index to reach READY");

        assertEquals(0, projections.get(), "default background index must not trigger KGraph projection");
        CodeIndexState ready = bg.stateForProject(projectId, repo);
        assertTrue(ready.isUsable());
        assertEquals(1, ready.filesIndexed());
        assertFalse(new LocalCodeIndexer().search(projectId, "boot", null, 10).isEmpty());

        // Never auto-index $HOME itself.
        Path home = Path.of(System.getProperty("user.home"));
        assertNull(bg.ensureSessionIndex(home));
    }

    @Test
    void draftCreateDoesNotPolluteIndexWhileApplyAndRevertUpdateBackgroundIndex() throws Exception {
        Files.createDirectories(repo.resolve(".git"));
        Path target = repo.resolve("Service.java");
        Files.writeString(target, "public class Service { public void originalOp() {} }\n");

        BackgroundIndexService bg = BackgroundIndexService.getInstance();
        String projectId = bg.ensureSessionIndex(repo);
        assertNotNull(projectId);
        awaitTrue(() -> bg.stateForProject(projectId, repo).phase() == CodeIndexState.Phase.READY,
                15_000, "initial index ready");

        AgentConfig agent = AgentConfig.builder("coder").modelOverride("test-model").build();
        ToolRegistry registry = new ToolRegistry(MAPPER);
        PermissionService perms = new PermissionService();
        ToolContext ctx = new ToolContext("sess-draft", agent, perms, repo, registry);
        ctx.setAutoApproveAll(true);
        DraftTool draftTool = new DraftTool();

        // 1. Unapplied draft create must NOT pollute the working-tree index.
        ObjectNode createParams = MAPPER.createObjectNode();
        createParams.put("action", "create");
        createParams.put("title", "Rename op");
        ArrayNode files = createParams.putArray("files");
        files.addObject()
                .put("file_path", "Service.java")
                .put("content", "public class Service { public void draftedOp() {} }\n");
        ToolResult created = draftTool.execute(createParams, ctx);
        assertFalse(created.isError(), created.getOutput());
        String draftId = String.valueOf(created.getMetadata().get("draft_id"));

        LocalCodeIndexer indexer = new LocalCodeIndexer();
        assertTrue(indexer.search(projectId, "draftedOp", null, 10).isEmpty(),
                "unapplied draft must stay isolated from working-tree code index");

        // 2. draft apply writes to disk and triggers background targeted incremental indexing.
        ObjectNode applyParams = MAPPER.createObjectNode();
        applyParams.put("action", "apply");
        applyParams.put("draft_id", draftId);
        ToolResult applied = draftTool.execute(applyParams, ctx);
        assertFalse(applied.isError(), applied.getOutput());
        String applyId = String.valueOf(applied.getMetadata().get("apply_id"));

        awaitTrue(() -> {
            try {
                return !indexer.search(projectId, "draftedOp", null, 10).isEmpty()
                        && indexer.search(projectId, "originalOp", null, 10).isEmpty();
            } catch (Exception e) {
                return false;
            }
        }, 15_000, "draft apply to update background code index");

        // 3. draft revert restores disk and triggers background index update back to originalOp.
        ObjectNode revertParams = MAPPER.createObjectNode();
        revertParams.put("action", "revert");
        revertParams.put("apply_id", applyId);
        ToolResult reverted = draftTool.execute(revertParams, ctx);
        assertFalse(reverted.isError(), reverted.getOutput());

        awaitTrue(() -> {
            try {
                return !indexer.search(projectId, "originalOp", null, 10).isEmpty()
                        && indexer.search(projectId, "draftedOp", null, 10).isEmpty();
            } catch (Exception e) {
                return false;
            }
        }, 15_000, "draft revert to restore background code index");
    }

    @Test
    void lockContentionRetriesDirtyPathsAndSingleLeaderWatcherHonorsWatcherLock() throws Exception {
        Files.createDirectories(repo.resolve(".git"));
        Path file = repo.resolve("Peer.java");
        Files.writeString(file, "public class Peer { public void v1() {} }\n");

        BackgroundIndexService bg = BackgroundIndexService.getInstance();
        String projectId = bg.ensureSessionIndex(repo);
        awaitTrue(() -> bg.stateForProject(projectId, repo).phase() == CodeIndexState.Phase.READY,
                15_000, "initial index");

        // Hold project.lock briefly in-process via IndexLockManager while a write notification lands.
        Path indexDir = LocalCodeIndexer.getIndexDir(projectId);
        try (IndexLockManager.LockToken lock = IndexLockManager.acquireWriteLock(projectId, indexDir)) {
            Files.writeString(file, "public class Peer { public void v2AfterLock() {} }\n");
            bg.noteFilesWritten(List.of(file));
            Thread.sleep(900); // Allow initial debounce attempt to hit lock contention
        }

        // After lock release, the retry must index v2AfterLock without dropping the edit.
        LocalCodeIndexer indexer = new LocalCodeIndexer();
        awaitTrue(() -> {
            try {
                return !indexer.search(projectId, "v2AfterLock", null, 10).isEmpty();
            } catch (Exception e) {
                return false;
            }
        }, 15_000, "lock-contention retry to index Peer.v2AfterLock");

        // Single-leader watcher.lock check: if watcher.lock is already held, watcher is delegated, not duplicated.
        System.setProperty("KOMPILE_CODE_INDEX_WATCH", "true");
        try (FileChannel ch = FileChannel.open(indexDir.resolve("watcher.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock held = ch.tryLock()) {
            assertNotNull(held);
            bg.prepareForRead(indexer, projectId, repo);
            Thread.sleep(250);
            assertFalse(bg.isWatching(projectId), "peer session holding watcher.lock must prevent duplicate watcher");
        }
    }

    @Test
    void honestGatingAndHarnessIndicatorsReflectLiveIndexState() throws Exception {
        // 1. Guidance never claims index lookup works when UNINDEXED or INDEXING.
        CodeIndexState unindexed = CodeIndexState.unindexed("demo", repo);
        String unindexedGuidance = CodeNavigationGuidance.forState(unindexed, false);
        assertEquals(CodeNavigationGuidance.UNINDEXED_RULE, unindexedGuidance);
        assertFalse(unindexedGuidance.contains("query the kompile code index first"));

        CodeIndexState indexing = new CodeIndexState("demo", repo, CodeIndexState.Phase.INDEXING,
                120, 400, 0, null, "");
        String indexingGuidance = CodeNavigationGuidance.forState(indexing, false);
        assertTrue(indexingGuidance.contains("indexing 120/400"), indexingGuidance);
        assertTrue(indexingGuidance.contains("not ready yet"), indexingGuidance);

        CodeIndexState ready = new CodeIndexState("demo", repo, CodeIndexState.Phase.READY,
                400, 400, 2500, Instant.now(), null);
        assertEquals(CodeNavigationGuidance.RULE, CodeNavigationGuidance.forState(ready, false));
        assertEquals(CodeNavigationGuidance.READ_ONLY_RULE, CodeNavigationGuidance.forState(ready, true));

        // 2. CodeSearchTool attaches indexState metadata and updates harnessIndicator().
        AgentConfig agent = AgentConfig.builder("coder").build();
        ToolRegistry registry = new ToolRegistry(MAPPER);
        PermissionService perms = new PermissionService();
        ToolContext ctx = new ToolContext("sess-search", agent, perms, repo, registry);
        ctx.setAutoApproveAll(true);
        CodeSearchTool searchTool = new CodeSearchTool(null, MAPPER);
        ToolResult res = searchTool.execute(
                MAPPER.createObjectNode().put("action", "search").put("query", "Missing"), ctx);
        assertEquals("unindexed", res.getMetadata().get("indexState"));
        assertTrue(res.getOutput().contains("not indexed yet"), res.getOutput());
        assertNotNull(BackgroundIndexService.getInstance().harnessIndicator());

        // 3. TerminalRenderer renders [index: ...] badge cleanly without leaking raw index* keys.
        TerminalRenderer.ToolRow row = TerminalRenderer.toolRow("code_search", "{\"action\":\"search\"}", res, false);
        assertNotNull(row.metadata());
        assertTrue(row.metadata().contains("[index: unindexed]"), row.metadata());
        assertFalse(row.metadata().contains("indexPhase="), row.metadata());

        // 4. StatusBar renders live code-index segment for active indexing & ready states.
        try (BackgroundProcessManager processes = new BackgroundProcessManager("idx-status-test")) {
            StatusBar bar = new StatusBar(new BackgroundTaskManager(), processes, null, new TerminalRenderer(true));
            bar.setCodeIndexStateSupplierForTests(() -> indexing);
            String renderedIndexing = AnsiConstants.stripAnsi(bar.render(24, 120));
            assertTrue(renderedIndexing.contains("index 120/400"), renderedIndexing);

            bar.setCodeIndexStateSupplierForTests(() -> ready);
            String renderedReady = AnsiConstants.stripAnsi(bar.render(24, 120));
            assertTrue(renderedReady.contains("[index: 400 files]"), renderedReady);
        }
    }
}
