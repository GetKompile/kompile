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
 *  limitations under the License.
 */

package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.ChatWorkspaceStore;
import ai.kompile.cli.common.gc.KnownProjects;
import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** GcTool behaviour over a temporary user home: never touches the real ~/.kompile. */
@TemporaryUserHome
class GcToolTest {

    private static final ObjectMapper OM = new ObjectMapper();

    private static ToolContext context(Path project) {
        AgentConfig agent = AgentConfig.builder("gc-test").enabledTools(Set.of("*")).build();
        PermissionService permissions = new PermissionService();
        permissions.setUserOverride("gc", PermissionService.PermissionLevel.ALLOW);
        return new ToolContext("gc-tool-test", agent, permissions, project, null);
    }

    private static ToolResult run(ToolContext context, ObjectNode params) {
        try {
            return new GcTool(OM).execute(params, context);
        } catch (ToolExecutionException e) {
            return ToolResult.error(e.getMessage());
        }
    }

    @Test
    void reportIsDryRunAndSizesTheTempHome(@TempDir Path project) throws Exception {
        Path conversations = Path.of(System.getProperty("user.home"), ".kompile", "conversations");
        Files.createDirectories(conversations);
        Files.writeString(conversations.resolve("session-a.txt"), "hello");

        ToolResult result = run(context(project), OM.createObjectNode().put("action", "report"));
        assertFalse(result.isError(), result.getOutput());
        assertTrue(result.getOutput().contains("Dry run"), result.getOutput());
        assertTrue(result.getOutput().contains("chats"), result.getOutput());
    }

    @Test
    void allProjectsParsesForReportRunPurgeAndCompressAndIsNeverATarget() {
        GcTool.Command bare = GcTool.parseCommand("--all-projects");
        assertEquals("report", bare.params().path("action").asText());
        assertTrue(bare.params().path("all_projects").asBoolean(), bare.params().toString());
        assertTrue(GcTool.parseCommand("report --all-projects").params().path("all_projects").asBoolean());
        assertFalse(GcTool.parseCommand("").params().has("all_projects"));
        assertFalse(GcTool.parseCommand("run").params().has("all_projects"));

        GcTool.Command purge = GcTool.parseCommand("purge journals --all-projects --yes");
        assertTrue(purge.params().path("all_projects").asBoolean());
        assertEquals("[\"journals\"]", purge.params().path("targets").toString(), "the flag is not a target id");
        assertTrue(purge.changes());

        GcTool.Command compress = GcTool.parseCommand("compress --all-projects");
        assertTrue(compress.params().path("all_projects").asBoolean());
        assertFalse(compress.changes(), "without --yes compress stays a dry run");
    }

    @Test
    void allProjectsExtendsTheRunFromTheCurrentProjectToEveryRegisteredProject(@TempDir Path work) throws Exception {
        Path current = Files.createDirectories(work.resolve("current/.kompile/drafts.git")).getParent().getParent().toRealPath();
        Path other = Files.createDirectories(work.resolve("other/.kompile/drafts.git")).getParent().getParent().toRealPath();
        Files.writeString(current.resolve(".kompile/drafts.git/HEAD"), "ref: refs/heads/main\n");
        Path otherHead = Files.writeString(other.resolve(".kompile/drafts.git/HEAD"), "ref: refs/heads/main\n");
        Path kompileHome = Files.createDirectories(Path.of(System.getProperty("user.home"), ".kompile"));
        new ChatWorkspaceStore(kompileHome.resolve(KnownProjects.WORKSPACE_FILE)).register(other);

        String currentOnly = run(context(current), GcTool.parseCommand("run drafts").params()).getOutput();
        assertTrue(currentOnly.contains("repacks loose JGit objects"), currentOnly);
        assertFalse(currentOnly.contains(other.toString()), "without --all-projects other projects are untouched: " + currentOnly);

        String everyProject = run(context(current), GcTool.parseCommand("run drafts --all-projects").params()).getOutput();
        assertTrue(everyProject.contains(current + ": repacks loose JGit objects"), everyProject);
        assertTrue(everyProject.contains(other + ": repacks loose JGit objects"), everyProject);
        assertEquals("ref: refs/heads/main\n", Files.readString(otherHead), "a dry run changes nothing");

        String report = run(context(current), GcTool.parseCommand("").params()).getOutput();
        assertTrue(report.contains("projects") && report.contains(other + "/.kompile"),
                "the report lists every known project's store even without the flag: " + report);
    }

    @Test
    void unknownTargetIsRejectedBeforeAnyRun(@TempDir Path project) {
        ObjectNode params = OM.createObjectNode().put("action", "run");
        params.putArray("targets").add("not-a-target");
        ToolResult result = run(context(project), params);
        assertTrue(result.isError(), "unknown target must fail fast: " + result.getOutput());
    }

    @Test
    void runWithoutApplyChangesNothing(@TempDir Path project) {
        ToolResult result = run(context(project), OM.createObjectNode().put("action", "run"));
        assertFalse(result.isError(), result.getOutput());
        assertTrue(result.getOutput().contains("Dry run"), result.getOutput());
        assertTrue(result.getOutput().contains("apply=true"), result.getOutput());
    }

    @Test
    void pinAndUnpinWriteAndRemoveTheMarker(@TempDir Path project) throws Exception {
        ToolContext context = context(project);
        assertTrue(run(context, OM.createObjectNode()
                .put("action", "pin").put("session_id", "s1")).getOutput().contains("Pinned"));
        Path marker = Path.of(System.getProperty("user.home"), ".kompile", "conversations", "s1.pinned");
        assertTrue(Files.isRegularFile(marker), "pin must create the marker");

        assertTrue(run(context, OM.createObjectNode()
                .put("action", "unpin").put("session_id", "s1")).getOutput().contains("Unpinned"));
        assertFalse(Files.exists(marker), "unpin must remove the marker");
    }

    @Test
    void restoreWithoutSessionIdFails(@TempDir Path project) {
        ToolResult result = run(context(project), OM.createObjectNode().put("action", "restore"));
        assertTrue(result.isError(), result.getOutput());
    }

    @Test
    void subagentsAreRefused(@TempDir Path project) {
        AgentConfig agent = AgentConfig.builder("child").enabledTools(Set.of("*")).isSubagent(true).build();
        PermissionService permissions = new PermissionService();
        permissions.setUserOverride("gc", PermissionService.PermissionLevel.ALLOW);
        ToolContext subContext = new ToolContext("gc-sub-test", agent, permissions, project, null);
        ToolResult result = run(subContext, OM.createObjectNode().put("action", "report"));
        assertTrue(result.isError(), "subagent use must be refused: " + result.getOutput());
    }

    @Test
    void memoryAndSearchIndexTargetsDoNotThrowUnknownTarget(@TempDir Path project) {
        GcTool.Command memCmd = GcTool.parseCommand("memory");
        ToolResult memRes = run(context(project), memCmd.params());
        assertFalse(memRes.isError(), "memory target must work: " + memRes.getOutput());
        assertTrue(memRes.getOutput().contains("memory"), memRes.getOutput());

        ObjectNode idxParams = OM.createObjectNode().put("action", "run");
        idxParams.putArray("targets").add("search-index");
        ToolResult idxRes = run(context(project), idxParams);
        assertFalse(idxRes.isError(), "search-index target must work: " + idxRes.getOutput());
        assertTrue(idxRes.getOutput().contains("search-index"), idxRes.getOutput());
    }

    @Test
    void purgeWithoutTargetsSelectsJournalsAndSearchIndexWithoutTrash(@TempDir Path project) {
        ToolResult result = run(context(project), OM.createObjectNode().put("action", "purge"));
        assertFalse(result.isError(), result.getOutput());
        String out = result.getOutput();
        assertFalse(out.contains("trash "), "default purge must NOT select trash: " + out);
        assertTrue(out.contains("journals"), "purge must select journals: " + out);
        assertTrue(out.contains("search-index"), "purge must select search-index: " + out);
        assertFalse(out.contains("chats "), "purge must not silently archive chats: " + out);
        assertFalse(out.contains("memory "), "purge must not silently compact memory: " + out);
    }

    @Test
    void purgeRefusesTrashDeletionWithoutExplicitDeleteConversationsFlag(@TempDir Path project) throws Exception {
        Path conversations = Files.createDirectories(Path.of(System.getProperty("user.home"), ".kompile", "conversations"));
        Path transcript = Files.writeString(conversations.resolve("old-chat.txt"), "user\nassistant\n");
        Files.setLastModifiedTime(transcript, java.nio.file.attribute.FileTime.from(
                java.time.Instant.now().minus(java.time.Duration.ofDays(45))));

        // Archive via chats
        GcTool.Command chatsCmd = GcTool.parseCommand("chats --yes");
        ToolResult archived = run(context(project), chatsCmd.params());
        assertFalse(archived.isError(), archived.getOutput());
        assertFalse(Files.exists(transcript));
        Path archiveDir = conversations.resolve(
                Files.readString(conversations.resolve(".retired/old-chat")).strip());
        Path manifestPath = archiveDir.resolve("manifest.json");
        ObjectNode manifest = (ObjectNode) OM.readTree(manifestPath.toFile());
        manifest.put("retiredAt", java.time.Instant.now().minus(java.time.Duration.ofDays(10)).toEpochMilli());
        OM.writeValue(manifestPath.toFile(), manifest);

        // 1. Default `/gc purge --yes` leaves archived conversation intact
        ToolResult defaultPurge = run(context(project), GcTool.parseCommand("purge --yes").params());
        assertFalse(defaultPurge.isError(), defaultPurge.getOutput());
        assertTrue(Files.exists(archiveDir), "default /gc purge --yes must NOT delete archived conversations");

        // 2. Explicit `/gc purge trash --yes` without --delete-conversations is refused
        ToolResult refused = run(context(project), GcTool.parseCommand("purge trash --yes").params());
        assertTrue(refused.isError(), "purge trash --yes without --delete-conversations must fail: " + refused.getOutput());
        assertTrue(refused.getOutput().contains("--delete-conversations"), refused.getOutput());
        assertTrue(Files.exists(archiveDir), "refused purge must keep archived conversation");

        // 3. Explicit `/gc purge trash --delete-conversations --yes` deletes past grace
        GcTool.Command explicitDelete = GcTool.parseCommand("purge trash --delete-conversations --yes");
        assertTrue(explicitDelete.params().path("allow_conversation_deletion").asBoolean(false));
        ToolResult deleted = run(context(project), explicitDelete.params());
        assertFalse(deleted.isError(), deleted.getOutput());
        assertFalse(Files.exists(archiveDir), "explicit --delete-conversations must delete aged archive");
    }

    @Test
    void runRejectsIrreversiblePurgeTargetsAndDoesNotSilentlyCompactMemory(@TempDir Path project) {
        ObjectNode bad = OM.createObjectNode().put("action", "run");
        bad.putArray("targets").add("trash");
        ToolResult rejected = run(context(project), bad);
        assertTrue(rejected.isError(), "action=run must reject trash: " + rejected.getOutput());

        ToolResult bareRun = run(context(project), OM.createObjectNode().put("action", "run"));
        assertFalse(bareRun.isError(), bareRun.getOutput());
        assertTrue(bareRun.getOutput().contains("process-output"), bareRun.getOutput());
        assertTrue(bareRun.getOutput().contains("aux-state"), bareRun.getOutput());
        assertFalse(bareRun.getOutput().contains("memory "), "bare run must not silently compact memory");
    }

    @Test
    void searchIndexApplyRebuildsCompactDatabaseAndReclaimsDeadPages(@TempDir Path project) throws Exception {
        Path conversations = Files.createDirectories(Path.of(System.getProperty("user.home"), ".kompile", "conversations"));
        Path db = conversations.resolve(".search-index.db");
        // Seed a bloated database with 1 MiB of padding that a fresh rebuild will drop.
        Files.write(db, new byte[1024 * 1024]);
        Files.writeString(conversations.resolve("s1.txt"), "hello world\n");

        ObjectNode params = OM.createObjectNode().put("action", "run").put("apply", true);
        params.putArray("targets").add("search-index");
        ToolResult res = run(context(project), params);
        assertFalse(res.isError(), res.getOutput());
        assertTrue(Files.isRegularFile(db), "rebuilt db must exist");
        assertTrue(Files.size(db) < 512 * 1024, "rebuilt db must reclaim bloated space, was " + Files.size(db));
        assertTrue(res.getOutput().contains("rebuilt compact projection"), res.getOutput());
        try (var entries = Files.list(conversations)) {
            assertTrue(entries.noneMatch(p -> p.getFileName().toString().contains(".gc-rebuild-")),
                    "staging file must be swapped or cleaned up");
        }
    }

    @Test
    void standaloneGcCommandAndRegistrarWork(@TempDir Path project) throws Exception {
        picocli.CommandLine root = new picocli.CommandLine(picocli.CommandLine.Model.CommandSpec.create());
        new ai.kompile.cli.main.GcCommandRegistrar().registerCommands(root);
        assertTrue(root.getSubcommands().containsKey("gc"), "GcCommandRegistrar must register gc");
        int exit = root.execute("gc", "report");
        assertEquals(0, exit);
        assertEquals(0, root.execute("gc", "compress"));

        GcTool.Command compressCmd = GcTool.parseCommand("compress --yes");
        assertTrue(compressCmd.runs());
        assertTrue(compressCmd.changes());
        ToolResult compressRes = run(context(project), compressCmd.params());
        assertFalse(compressRes.isError(), compressRes.getOutput());
        assertTrue(compressRes.getOutput().contains("compress"), compressRes.getOutput());

        // Also exercise DraftStore.gc() through the drafts GC target.
        try (var drafts = ai.kompile.cli.main.chat.drafts.DraftStore.open(project)) {
            assertTrue(drafts.gc() >= 0L);
        }
        ObjectNode draftParams = OM.createObjectNode().put("action", "run").put("apply", true);
        draftParams.putArray("targets").add("drafts");
        ToolResult draftRes = run(context(project), draftParams);
        assertFalse(draftRes.isError(), draftRes.getOutput());
        assertTrue(draftRes.getOutput().contains("drafts"), draftRes.getOutput());
    }

    @Test
    void parseCommandSupportsBareApplyDryRunDraftsAndHelpfulErrors(@TempDir Path project) {
        for (String bare : List.of("--yes", "-y", "--apply", "--dry-run=false")) {
            GcTool.Command cmd = GcTool.parseCommand(bare);
            assertTrue(cmd.runs(), bare + ": " + cmd.message());
            assertEquals("run", cmd.params().path("action").asText(), bare);
            assertTrue(cmd.params().path("apply").asBoolean(), bare);
            assertTrue(cmd.changes(), bare);
        }

        GcTool.Command allApply = GcTool.parseCommand("--all-projects --yes");
        assertEquals("run", allApply.params().path("action").asText());
        assertTrue(allApply.params().path("apply").asBoolean());
        assertTrue(allApply.params().path("all_projects").asBoolean());

        GcTool.Command reportApply = GcTool.parseCommand("report --yes");
        assertFalse(reportApply.runs());
        assertTrue(reportApply.message().contains("read-only"), reportApply.message());

        GcTool.Command conflict = GcTool.parseCommand("run --yes --dry-run=true");
        assertFalse(conflict.runs());
        assertTrue(conflict.message().contains("Cannot combine"), conflict.message());

        GcTool.Command unknownOpt = GcTool.parseCommand("run --bogus");
        assertFalse(unknownOpt.runs());
        assertTrue(unknownOpt.message().contains("Unknown option"), unknownOpt.message());

        GcTool.Command drafts = GcTool.parseCommand("drafts --all-projects --apply");
        assertTrue(drafts.runs(), drafts.message());
        assertEquals("run", drafts.params().path("action").asText());
        assertEquals("[\"drafts\"]", drafts.params().path("targets").toString());
        assertTrue(drafts.params().path("all_projects").asBoolean());
        assertTrue(drafts.params().path("apply").asBoolean());

        GcTool.Command targetAsSub = GcTool.parseCommand("cache");
        assertFalse(targetAsSub.runs());
        assertTrue(targetAsSub.message().contains("/gc run cache"), targetAsSub.message());

        // Report renders extra targets before total/Dry run without saying 'reclaimed'
        ToolResult report = run(context(project), OM.createObjectNode().put("action", "report"));
        String out = report.getOutput();
        int extraIdx = out.indexOf("search-index");
        int totalIdx = out.indexOf("total");
        int dryIdx = out.indexOf("Dry run: nothing was changed.");
        assertTrue(extraIdx >= 0 && extraIdx < totalIdx, out);
        assertTrue(totalIdx < dryIdx, out);
        assertFalse(out.contains("reclaimed"), "dry run report must use 'would reclaim', not 'reclaimed': " + out);

        // Unknown target error dynamically lists external-caches
        ObjectNode badTarget = OM.createObjectNode().put("action", "run");
        badTarget.putArray("targets").add("not-a-target");
        ToolResult err = run(context(project), badTarget);
        assertTrue(err.isError());
        assertTrue(err.getOutput().contains("external-caches"), err.getOutput());
    }
}
