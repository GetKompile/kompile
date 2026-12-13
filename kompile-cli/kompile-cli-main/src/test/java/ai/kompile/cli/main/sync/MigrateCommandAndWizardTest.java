/*
 *   Copyright 2026 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.main.sync;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.MainCommand;
import ai.kompile.cli.main.chat.ChatCommandCatalog;
import ai.kompile.cli.main.chat.ChatCompleter;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link PeerMigrationService}, {@link MigrateCommand}, {@link MigrateWizard},
 * and CLI chat {@code /migrate} registration.
 */
class MigrateCommandAndWizardTest {

    @TempDir
    static Path shared;

    @TempDir
    Path temp;

    private static Path identityA;
    private static Path identityB;
    private static String pinA;
    private static String pinB;
    private static String tokenA;
    private static String tokenB;

    private final List<CoordinationStateManager> managers = new ArrayList<>();

    @BeforeAll
    static void initIdentities() throws Exception {
        identityA = shared.resolve("id-a");
        identityB = shared.resolve("id-b");
        PeerTls.init(identityA);
        PeerTls.init(identityB);
        pinA = PeerTls.fingerprint(identityA.resolve("identity.p12"), identityA.resolve("password"));
        pinB = PeerTls.fingerprint(identityB.resolve("identity.p12"), identityB.resolve("password"));
        tokenA = PeerTls.readSecret(identityA.resolve("token"));
        tokenB = PeerTls.readSecret(identityB.resolve("token"));
    }

    @AfterEach
    void shutdownManagers() {
        managers.forEach(CoordinationStateManager::shutdown);
        managers.clear();
    }

    private CoordinationStateManager manager(Path project, String session) throws Exception {
        Files.createDirectories(project);
        CoordinationStateManager m = new CoordinationStateManager(
                project, session, JsonUtils.standardMapper(), temp.resolve("coord-sys"), Duration.ofMinutes(10), Clock.systemUTC());
        managers.add(m);
        return m;
    }

    private static void writeFile(Path path, String content) throws Exception {
        Files.createDirectories(path.getParent());
        Files.writeString(path, content, StandardCharsets.UTF_8);
    }

    private PeerServer servePeer(Path home, Path identity, String token, CoordinationStateManager coord,
                                 List<String> components, boolean allowDelete) throws Exception {
        return new PeerServer(
                "127.0.0.1", 0,
                PeerTls.serverContext(identity.resolve("identity.p12"), identity.resolve("password")),
                token,
                () -> PeerService.handler(
                        new SyncPaths(home, SyncScope.GLOBAL, temp.resolve("ext-" + home.getFileName())),
                        components, coord, false, allowDelete));
    }

    private void registerTlsPeer(Path controllerHome, String name, PeerServer server, String pin, Path identity) throws Exception {
        SyncPeerStore store = new SyncPeerStore(controllerHome);
        ObjectNode peer = SyncProtocol.mapper().createObjectNode();
        peer.put("name", name);
        peer.put("address", "tls://127.0.0.1:" + server.port());
        peer.put("fingerprint", pin);
        peer.put("tokenFile", identity.resolve("token").toString());
        store.savePeer(name, peer);
    }

    private record CliExec(int exitCode, String stdout, String stderr) { }

    private CliExec execMigrate(String... args) {
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        CommandLine cmd = new CommandLine(new MigrateCommand(temp));
        cmd.setOut(new PrintWriter(out, true));
        cmd.setErr(new PrintWriter(err, true));
        int rc = cmd.execute(args);
        return new CliExec(rc, out.toString(), err.toString());
    }

    @Test
    void registeredInMainCommandAndChatCatalog() {
        CommandLine root = new CommandLine(new MainCommand());
        assertNotNull(root.getSubcommands().get("migrate"), "MainCommand must register 'migrate'");

        assertTrue(ChatCommandCatalog.isBuiltin("migrate"), "/migrate must be registered in ChatCommandCatalog");
        assertEquals(ChatCommandCatalog.WebSupport.TERMINAL_REQUIRED, ChatCommandCatalog.webSupport("migrate"));

        // Verify completer lists /migrate
        List<org.jline.reader.Candidate> candidates = new ArrayList<>();
        new ChatCompleter(List::of).complete(null, new org.jline.reader.impl.DefaultParser().parse("/mig", 4), candidates);
        assertTrue(candidates.stream().anyMatch(c -> "/migrate".equals(c.value())),
                "ChatCompleter should complete /migrate");
    }

    @Test
    void localToLocalMigratesMemoriesTranscriptsSkillsAndReconcilesIndex() throws Exception {
        Path src = temp.resolve("home-src");
        Path dst = temp.resolve("home-dst");
        writeFile(src.resolve("memory/project_note.md"), "---\nname: project-note\ndescription: alpha\ntype: project\n---\nBody\n");
        writeFile(src.resolve("memory/MEMORY.md"), "# Memory\n- [project-note](project_note.md)\n");
        writeFile(src.resolve("conversations/chat-001.txt"), "User: hello\nAssistant: hi\n");
        writeFile(src.resolve("skills/deploy/SKILL.md"), "# Deploy skill\n");
        writeFile(src.resolve("roles/reviewer.md"), "# Reviewer role\n");
        writeFile(dst.resolve("memory/existing.md"), "---\nname: existing\ndescription: dst\ntype: project\n---\nExisting\n");
        writeFile(dst.resolve("memory/MEMORY.md"), "# Memory\n- [existing](existing.md)\n");

        // Dry run works without --yes even with transcripts
        CliExec dry = execMigrate("--home", src.toString(),
                "--from", "local", "--to", "local:" + dst,
                "--components", "memories,transcripts,skills,roles",
                "--dry-run", "--json");
        assertEquals(0, dry.exitCode(), dry.stderr());
        JsonNode dryJson = SyncProtocol.mapper().readTree(dry.stdout());
        assertTrue(dryJson.path("dryRun").asBoolean());
        assertFalse(dryJson.path("applied").asBoolean());
        assertEquals(4, dryJson.path("summary").path("copy").asInt());
        assertFalse(Files.exists(dst.resolve("conversations/chat-001.txt")));

        // Without --yes, sensitive component transcripts must refuse non-interactively
        CliExec noYes = execMigrate("--home", src.toString(),
                "--from", "local", "--to", "local:" + dst,
                "--components", "memories,transcripts,skills,roles");
        assertEquals(2, noYes.exitCode());

        // Apply with --yes
        CliExec apply = execMigrate("--home", src.toString(),
                "--from", "local", "--to", "local:" + dst,
                "--components", "memories,transcripts,skills,roles",
                "--yes", "--json");
        assertEquals(0, apply.exitCode(), apply.stderr());
        JsonNode applyJson = SyncProtocol.mapper().readTree(apply.stdout());
        assertTrue(applyJson.path("applied").asBoolean());
        assertEquals(4, applyJson.path("summary").path("copy").asInt());

        assertTrue(Files.isRegularFile(dst.resolve("memory/project_note.md")));
        assertTrue(Files.isRegularFile(dst.resolve("memory/existing.md")));
        assertEquals("User: hello\nAssistant: hi\n", Files.readString(dst.resolve("conversations/chat-001.txt")));
        assertEquals("# Deploy skill\n", Files.readString(dst.resolve("skills/deploy/SKILL.md")));
        assertEquals("# Reviewer role\n", Files.readString(dst.resolve("roles/reviewer.md")));

        // Destination MEMORY.md was preserved/reconciled, not blindly clobbered
        String dstIndex = Files.readString(dst.resolve("memory/MEMORY.md"));
        assertTrue(dstIndex.contains("project_note.md"), "Destination MEMORY.md should include migrated memory: " + dstIndex);
        assertTrue(dstIndex.contains("existing.md"), "Destination MEMORY.md should keep existing memory: " + dstIndex);
    }

    @Test
    void conflictPoliciesSkipOverwriteAndAbortBehaveCorrectly() throws Exception {
        Path src = temp.resolve("conflict-src");
        Path dst = temp.resolve("conflict-dst");
        writeFile(src.resolve("skills/shared.md"), "from-source");
        writeFile(src.resolve("skills/only-src.md"), "new-skill");
        writeFile(dst.resolve("skills/shared.md"), "from-dest");

        // 1. Abort leaves destination completely untouched and exits 3
        CliExec aborted = execMigrate("--home", src.toString(),
                "local", "local:" + dst,
                "--components", "skills",
                "--on-conflict", "abort");
        assertEquals(3, aborted.exitCode());
        assertEquals("from-dest", Files.readString(dst.resolve("skills/shared.md")));
        assertFalse(Files.exists(dst.resolve("skills/only-src.md")));

        // 2. Skip copies missing files and preserves differing destination files
        CliExec skipped = execMigrate("--home", src.toString(),
                "local", "local:" + dst,
                "--components", "skills",
                "--on-conflict", "skip");
        assertEquals(0, skipped.exitCode(), skipped.stderr());
        assertEquals("from-dest", Files.readString(dst.resolve("skills/shared.md")));
        assertEquals("new-skill", Files.readString(dst.resolve("skills/only-src.md")));

        // 3. Overwrite replaces differing destination files
        CliExec overwritten = execMigrate("--home", src.toString(),
                "local", "local:" + dst,
                "--components", "skills",
                "--on-conflict", "overwrite");
        assertEquals(0, overwritten.exitCode(), overwritten.stderr());
        assertEquals("from-source", Files.readString(dst.resolve("skills/shared.md")));
    }

    @Test
    void moveModeDeletesMigratedFilesFromSourceAfterVerifiedWrite() throws Exception {
        Path src = temp.resolve("move-src");
        Path dst = temp.resolve("move-dst");
        writeFile(src.resolve("skills/move-me.md"), "moving");
        writeFile(src.resolve("skills/keep-conflict.md"), "src-version");
        writeFile(dst.resolve("skills/keep-conflict.md"), "dst-version");

        // --move requires --yes
        CliExec noYes = execMigrate("--home", src.toString(),
                "--from", "local", "--to", "local:" + dst,
                "--components", "skills", "--move");
        assertEquals(2, noYes.exitCode());

        CliExec moved = execMigrate("--home", src.toString(),
                "--from", "local", "--to", "local:" + dst,
                "--components", "skills", "--on-conflict", "skip", "--move", "--yes", "--json");
        assertEquals(0, moved.exitCode(), moved.stderr());
        JsonNode json = SyncProtocol.mapper().readTree(moved.stdout());
        assertEquals(1, json.path("summary").path("copy").asInt());
        assertEquals(1, json.path("summary").path("skipped").asInt());
        assertEquals(1, json.path("summary").path("deletedFromSource").asInt());

        assertEquals("moving", Files.readString(dst.resolve("skills/move-me.md")));
        assertFalse(Files.exists(src.resolve("skills/move-me.md")), "Migrated file should be removed from source");
        // Skipped conflict must NOT be deleted from source!
        assertTrue(Files.exists(src.resolve("skills/keep-conflict.md")), "Skipped conflict must stay on source");
        assertEquals("dst-version", Files.readString(dst.resolve("skills/keep-conflict.md")));
    }

    @Test
    void tlsPeerToLocalLocalToTlsAndPeerToPeerMigration() throws Exception {
        Path controllerHome = temp.resolve("controller");
        Path peerAHome = temp.resolve("peer-a");
        Path peerBHome = temp.resolve("peer-b");
        Files.createDirectories(controllerHome);
        Files.createDirectories(peerAHome);
        Files.createDirectories(peerBHome);

        writeFile(peerAHome.resolve("memory/from_a.md"), "---\nname: from-a\ndescription: A\ntype: project\n---\nFrom Peer A\n");
        writeFile(peerAHome.resolve("conversations/sess-a.txt"), "Peer A transcript\n");
        writeFile(peerAHome.resolve("skills/a-skill/SKILL.md"), "# Skill from A\n");
        writeFile(controllerHome.resolve("roles/local-role.md"), "# Local role\n");

        List<String> exposed = List.of(SyncCatalog.MEMORIES, SyncCatalog.TRANSCRIPTS, SyncCatalog.SKILLS, SyncCatalog.ROLES);
        var coordA = manager(temp.resolve("proj-a"), "sess-a");
        var coordB = manager(temp.resolve("proj-b"), "sess-b");

        try (PeerServer serverA = servePeer(peerAHome, identityA, tokenA, coordA, exposed, false);
             PeerServer serverB = servePeer(peerBHome, identityB, tokenB, coordB, exposed, false)) {

            registerTlsPeer(controllerHome, "peer-a", serverA, pinA, identityA);
            registerTlsPeer(controllerHome, "peer-b", serverB, pinB, identityB);

            // 1. Peer A -> Peer B (direct peer-to-peer relay migration!)
            CliExec p2p = execMigrate("--home", controllerHome.toString(),
                    "--from", "peer-a", "--to", "peer-b",
                    "--components", "memories,transcripts,skills",
                    "--yes");
            assertEquals(0, p2p.exitCode(), p2p.stderr());
            assertTrue(Files.isRegularFile(peerBHome.resolve("memory/from_a.md")));
            assertEquals("Peer A transcript\n", Files.readString(peerBHome.resolve("conversations/sess-a.txt")));
            assertEquals("# Skill from A\n", Files.readString(peerBHome.resolve("skills/a-skill/SKILL.md")));

            // 2. Peer B -> Local
            CliExec p2l = execMigrate("--home", controllerHome.toString(),
                    "--from", "peer-b", "--to", "local",
                    "--components", "transcripts",
                    "--yes");
            assertEquals(0, p2l.exitCode(), p2l.stderr());
            assertEquals("Peer A transcript\n", Files.readString(controllerHome.resolve("conversations/sess-a.txt")));

            // 3. Local -> Peer B
            CliExec l2p = execMigrate("--home", controllerHome.toString(),
                    "--from", "local", "--to", "peer-b",
                    "--components", "roles",
                    "--yes");
            assertEquals(0, l2p.exitCode(), l2p.stderr());
            assertEquals("# Local role\n", Files.readString(peerBHome.resolve("roles/local-role.md")));

            // 4. Reject migrating peer-a to peer-a
            CliExec self = execMigrate("--home", controllerHome.toString(),
                    "--from", "peer-a", "--to", "peer-a",
                    "--components", "skills");
            assertEquals(2, self.exitCode());

            // 5. --list-peers shows local, peer-a, and peer-b
            CliExec listed = execMigrate("--home", controllerHome.toString(), "--list-peers");
            assertEquals(0, listed.exitCode(), listed.stderr());
            assertTrue(listed.stdout().contains("local"));
            assertTrue(listed.stdout().contains("peer-a"));
            assertTrue(listed.stdout().contains("peer-b"));
        }
    }

    @Test
    void wizardSupportsNumericalNavigationAndZeroForBackAtEveryStep() throws Exception {
        Path home = temp.resolve("wiz-home");
        Path dst = temp.resolve("wiz-dst");
        Files.createDirectories(dst);
        writeFile(home.resolve("memory/wiz_mem.md"), "---\nname: wiz-mem\ndescription: w\ntype: project\n---\nWizard Memory\n");
        writeFile(home.resolve("conversations/wiz-chat.txt"), "Wizard Transcript\n");
        writeFile(home.resolve("skills/wiz-skill.md"), "# Wizard Skill\n");

        // Script exercises 0 = Back across steps AND toggles checklist numerically, then previews & applies:
        // Step 1 (Source):       1 -> local (home)
        // Step 2 (Destination):  0 -> Back to Step 1
        // Step 1 (Source):       1 -> local (home)
        // Step 2 (Destination):  1 -> Custom local path (only custom local + ssh remain since local is source)
        //   Path prompt:         <dst>
        // Step 3 (Components):   0 -> Back to Step 2
        // Step 2 (Destination):  1 -> Custom local path
        //   Path prompt:         <dst>
        // Step 3 (Components):   7 -> Individual toggle checklist
        //   Checklist:           0 -> Back to Step 3 presets
        // Step 3 (Components):   1 -> Memories & Transcripts (sensitive -> skips Step 4 Scope)
        // Step 5 (Policy):       0 -> Back to Step 3 (because Scope was skipped for sensitive!)
        // Step 3 (Components):   1 -> Memories & Transcripts
        // Step 5 (Policy):       1 -> Copy (skip differing)
        // Step 6 (Review):       0 -> Back to Step 5
        // Step 5 (Policy):       1 -> Copy (skip differing)
        // Step 6 (Review):       1 -> Preview plan (dry-run)
        // Preview screen:        1 -> Apply this migration now
        // Confirm sensitive:     1 -> Yes, authorize and apply
        // Complete screen:       0 -> Exit / Done
        String script = String.join("\n",
                "1",
                "0",
                "1",
                "1", dst.toString(),
                "0",
                "1", dst.toString(),
                "7",
                "0",
                "1",
                "0",
                "1",
                "1",
                "0",
                "1",
                "1",
                "1",
                "1",
                "0") + "\n";

        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(outBuf, true, StandardCharsets.UTF_8);
        MigrateWizard wizard = new MigrateWizard(new BufferedReader(new StringReader(script)), out, home, temp);
        int rc = wizard.runLoop();

        String transcript = outBuf.toString(StandardCharsets.UTF_8);
        assertEquals(0, rc, transcript);
        assertTrue(transcript.contains("0. Exit"), transcript);
        assertTrue(transcript.contains("0. Back"), transcript);
        assertTrue(transcript.contains("Step 1/6: Select Source Peer"), transcript);
        assertTrue(transcript.contains("Step 2/6: Select Destination Peer"), transcript);
        assertTrue(transcript.contains("Step 3/6: Select Components"), transcript);
        assertTrue(transcript.contains("Step 5/6: Transfer Mode & Conflicts"), transcript);
        assertTrue(transcript.contains("Step 6/6: Review & Run"), transcript);

        // Verify memories & transcripts were migrated, while skills (not selected) were NOT copied
        assertTrue(Files.isRegularFile(dst.resolve("memory/wiz_mem.md")));
        assertEquals("Wizard Transcript\n", Files.readString(dst.resolve("conversations/wiz-chat.txt")));
        assertFalse(Files.exists(dst.resolve("skills/wiz-skill.md")));
    }

    @Test
    void wizardChecklistAllowsTogglingIndividualComponentsAndBackFromScope() throws Exception {
        Path home = temp.resolve("chk-home");
        Path dst = temp.resolve("chk-dst");
        Files.createDirectories(dst);
        writeFile(home.resolve("skills/only-this.md"), "# Skill\n");
        writeFile(home.resolve("roles/not-this.md"), "# Role\n");

        // Step 1: 1 (local)
        // Step 2: 1 (custom local path) -> dst
        // Step 3: 7 (individual checklist)
        //   Initial defaults checked: 1=memories, 2=transcripts, 3=skills, 4=roles
        //   16 -> Clear all
        //   3  -> Toggle skills ON
        //   17 -> Continue with selected (1)
        // Step 4 (Scope — non-sensitive local!): 0 -> Back to Step 3
        // Step 3: 7 -> checklist (now current has only skills!)
        //   17 -> Continue with selected (1)
        // Step 4 (Scope): 1 -> Global
        // Step 5 (Policy): 0 -> Back to Step 4 (Scope!)
        // Step 4 (Scope): 1 -> Global
        // Step 5 (Policy): 1 -> Copy (skip)
        // Step 6 (Review): 2 -> Run migration now (non-sensitive copy -> no extra auth prompt)
        // Complete: 0 -> Exit
        String script = String.join("\n",
                "1",
                "1", dst.toString(),
                "7",
                "16",
                "3",
                "17",
                "0",
                "7",
                "17",
                "1",
                "0",
                "1",
                "1",
                "2",
                "0") + "\n";

        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(outBuf, true, StandardCharsets.UTF_8);
        int rc = new MigrateWizard(new BufferedReader(new StringReader(script)), out, home, temp).runLoop();

        String transcript = outBuf.toString(StandardCharsets.UTF_8);
        assertEquals(0, rc, transcript);
        assertTrue(transcript.contains("Step 4/6: Select Scope"), transcript);
        assertEquals("# Skill\n", Files.readString(dst.resolve("skills/only-this.md")));
        assertFalse(Files.exists(dst.resolve("roles/not-this.md")));
    }

    @Test
    void wizardExitOnZeroFromFirstStepDoesNothing() {
        Path home = temp.resolve("exit-home");
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(outBuf, true, StandardCharsets.UTF_8);
        int rc = new MigrateWizard(new BufferedReader(new StringReader("0\n")), out, home, temp).runLoop();
        assertEquals(0, rc);
        assertTrue(outBuf.toString(StandardCharsets.UTF_8).contains("0. Exit"));
    }

    @Test
    void chatTuiWizardAdapterRendersPagesWithZeroBackAndMigrates() throws Exception {
        Path home = temp.resolve("chat-home");
        Path dst = temp.resolve("chat-dst");
        Files.createDirectories(dst);
        writeFile(home.resolve("conversations/chat-tui.txt"), "Chat TUI transcript\n");
        writeFile(home.resolve("memory/chat_note.md"), "---\nname: chat-note\ndescription: c\ntype: project\n---\nNote\n");

        // Drive MigrateWizard.runInChat with a mocked LineReader:
        // Step 1: 1 (local) -> Step 2: 1 (custom local) -> dst -> Step 3: 1 (Memories & Transcripts)
        // -> Step 5: 1 (Copy skip) -> Step 6: 2 (Run now) -> Confirm sensitive: 1 (Yes) -> Complete: 0 (Exit)
        org.jline.reader.LineReader mockReader = org.mockito.Mockito.mock(org.jline.reader.LineReader.class);
        org.mockito.Mockito.when(mockReader.readLine(org.mockito.ArgumentMatchers.anyString()))
                .thenReturn("1", "1", dst.toString(), "1", "1", "2", "1", "0");

        List<String> titles = new ArrayList<>();
        List<List<String>> renderedPages = new ArrayList<>();
        boolean[] closed = {false};

        String summary = MigrateWizard.runInChat(mockReader, home, temp, (title, lines) -> {
            titles.add(title);
            renderedPages.add(List.copyOf(lines));
        }, () -> closed[0] = true);

        assertTrue(closed[0], "Chat TUI temporary window must be closed when wizard finishes");
        assertNotNull(summary);
        assertTrue(summary.contains("Migrated 2 file(s)"), "Unexpected summary: " + summary);
        assertTrue(titles.stream().anyMatch(t -> t.contains("Step 1/6")), "Titles: " + titles);
        assertTrue(renderedPages.stream().anyMatch(lines -> lines.stream().anyMatch(l -> l.contains("0. Back"))),
                "Sub-steps in chat TUI must show 0. Back");
        assertEquals("Chat TUI transcript\n", Files.readString(dst.resolve("conversations/chat-tui.txt")));
        assertTrue(Files.isRegularFile(dst.resolve("memory/chat_note.md")));
    }
}
