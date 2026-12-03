/*
 * Copyright 2026 Kompile Inc.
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
package ai.kompile.cli.main.sync;

import ai.kompile.cli.main.sources.HarnessSourceConfig;
import ai.kompile.cli.main.sources.HarnessSourceService;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SyncWizardTest {

    @TempDir
    Path tempDir;

    private record RecordedInvocation(String command, List<String> args) { }

    @Test
    void unifiedMenuListsSourcesAndPeersAndDispatchesTlsPeerSyncByNumbers() throws Exception {
        Path home = tempDir.resolve("home");
        Path workDir = tempDir.resolve("work");
        Path sourceDir = tempDir.resolve("shared-dir");
        Files.createDirectories(home);
        Files.createDirectories(workDir);
        Files.createDirectories(sourceDir);

        // Register 1 local-dir source (#1) and 1 TLS peer (#2)
        HarnessSourceService sourceService = new HarnessSourceService(home, workDir);
        sourceService.addSource("team-notes", HarnessSourceConfig.TYPE_LOCAL_DIR, sourceDir.toString(),
                HarnessSourceConfig.MODE_READ_WRITE, null, 100, "", true, null, "Shared folder");

        SyncPeerStore peerStore = new SyncPeerStore(home);
        ObjectNode peer = SyncProtocol.mapper().createObjectNode();
        peer.put("name", "workstation");
        peer.put("address", "tls://10.0.0.5:7337");
        peer.put("fingerprint", "abcdef0123456789abcdef0123456789");
        peerStore.savePeer("workstation", peer);

        // Choices:
        // 2 -> select TLS peer "workstation"
        // 1 -> Sync bidirectional
        // 1 -> Default (skills, memories, roles)
        // 1 -> None (state sync only)
        // 1 -> Global scope
        // 1 -> Apply now
        // (EOF exits the outer menu cleanly)
        String input = String.join("\n", "2", "1", "1", "1", "1", "1") + "\n";

        List<RecordedInvocation> calls = new ArrayList<>();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        SyncWizard wizard = new SyncWizard(
                new BufferedReader(new StringReader(input)),
                new PrintStream(baos, true, StandardCharsets.UTF_8),
                home, workDir,
                (cmd, args) -> {
                    calls.add(new RecordedInvocation(cmd, List.of(args)));
                    return 0;
                });

        int rc = wizard.runLoop(SyncWizard.EntryMode.SYNC);
        assertEquals(0, rc);

        String transcript = baos.toString(StandardCharsets.UTF_8);
        assertTrue(transcript.contains("1. team-notes"), "Configured source must appear in unified numbered menu: " + transcript);
        assertTrue(transcript.contains("2. workstation"), "Paired TLS peer must appear in unified numbered menu: " + transcript);

        assertEquals(1, calls.size(), "Expected exactly one peer sync invocation");
        assertEquals("peer", calls.get(0).command());
        List<String> args = calls.get(0).args();
        assertTrue(args.contains("sync"));
        assertTrue(args.contains("workstation"));
        assertTrue(args.contains("--only"));
        assertTrue(args.contains("--apply"));
        assertTrue(args.contains("--yes"));
    }

    @Test
    void unifiedMenuPullsFromConfiguredHarnessSourceWithNumberedPrompts() throws Exception {
        Path home = tempDir.resolve("home-pull");
        Path workDir = tempDir.resolve("work-pull");
        Path sourceDir = tempDir.resolve("source-pull");
        Files.createDirectories(home);
        Files.createDirectories(workDir);
        Files.createDirectories(sourceDir.resolve("memory"));
        Files.writeString(sourceDir.resolve("memory/team_note.md"), "# Team Note\nRemember numbered wizards.\n", StandardCharsets.UTF_8);

        HarnessSourceService sourceService = new HarnessSourceService(home, workDir);
        sourceService.addSource("team-notes", HarnessSourceConfig.TYPE_LOCAL_DIR, sourceDir.toString(),
                HarnessSourceConfig.MODE_READ_WRITE, null, 100, "", true, null, "Shared folder");

        // Choices:
        // 1 -> select source "team-notes"
        // 1 -> Pull components into local Kompile home
        // 2 -> Memories & Transcripts
        // 2 -> Apply now
        // 6 -> Back from source action menu
        // (EOF exits outer menu)
        String input = String.join("\n", "1", "1", "2", "2", "6") + "\n";

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        SyncWizard wizard = new SyncWizard(
                new BufferedReader(new StringReader(input)),
                new PrintStream(baos, true, StandardCharsets.UTF_8),
                home, workDir,
                (cmd, args) -> 0);

        int rc = wizard.runLoop(SyncWizard.EntryMode.SOURCES);
        assertEquals(0, rc);

        String transcript = baos.toString(StandardCharsets.UTF_8);
        assertTrue(transcript.contains("=== Kompile Sources & Peers ==="));
        assertTrue(transcript.contains("Applied: 1 item(s)"));
        assertTrue(Files.exists(home.resolve("memory/team_note.md")),
                "Pulled memory file should exist in local Kompile home");
    }

    @Test
    void peerEntryModeStartsLocalTlsListenerWithNumberedChoicesAndToggleChecklist() throws Exception {
        Path home = tempDir.resolve("home-peer");
        Path workDir = tempDir.resolve("work-peer");
        Files.createDirectories(home);
        Files.createDirectories(workDir);

        // Choices in EntryMode.PEER:
        // 3 -> Start local TLS peer listener
        // 1 -> Local TLS identity not initialized -> Yes, initialize TLS identity and continue
        // 2 -> Bind address: 0.0.0.0 (LAN / remote peers)
        // 7447 -> Custom TLS port
        // 1 -> Exposed families: Default (skills, memories, roles)
        // 2 -> Toggle "runtime-artifacts" ON in optional capabilities checklist
        // 5 -> Done — confirm selection (options 1..4 + 5 Done + 6 Cancel)
        // 9 -> Back / Exit
        String input = String.join("\n", "3", "1", "2", "7447", "1", "2", "5", "9") + "\n";

        List<RecordedInvocation> calls = new ArrayList<>();
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        SyncWizard wizard = new SyncWizard(
                new BufferedReader(new StringReader(input)),
                new PrintStream(baos, true, StandardCharsets.UTF_8),
                home, workDir,
                (cmd, args) -> {
                    calls.add(new RecordedInvocation(cmd, List.of(args)));
                    return 0;
                });

        int rc = wizard.runLoop(SyncWizard.EntryMode.PEER);
        assertEquals(0, rc);

        assertEquals(2, calls.size(), "Expected peer init followed by peer listen");
        assertEquals("peer", calls.get(0).command());
        assertEquals(List.of("init", "--yes"), calls.get(0).args());

        assertEquals("peer", calls.get(1).command());
        List<String> listenArgs = calls.get(1).args();
        assertTrue(listenArgs.contains("listen"));
        assertTrue(listenArgs.contains("--bind"));
        assertTrue(listenArgs.contains("0.0.0.0"));
        assertTrue(listenArgs.contains("--port"));
        assertTrue(listenArgs.contains("7447"));
        assertTrue(listenArgs.contains("--allow-artifacts"));
        assertTrue(listenArgs.contains("--yes"));
    }

    @Test
    void numberedPromptRepromptsOnInvalidInputAndRespectsDefault() throws Exception {
        Path home = tempDir.resolve("home-prompt");
        Path workDir = tempDir.resolve("work-prompt");
        Files.createDirectories(home);
        Files.createDirectories(workDir);

        // Invalid text, out-of-range number, then blank line (accepts default = 2)
        String input = "not-a-number\n99\n\n";
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        SyncWizard wizard = new SyncWizard(
                new BufferedReader(new StringReader(input)),
                new PrintStream(baos, true, StandardCharsets.UTF_8),
                home, workDir,
                (cmd, args) -> 0);

        Integer idx = wizard.promptNumberedChoice("Pick an option", List.of("First", "Second", "Third"), 2);
        assertEquals(1, idx, "Blank input should select 1-based default 2 (0-based index 1)");

        String transcript = baos.toString(StandardCharsets.UTF_8);
        assertTrue(transcript.contains("Please enter a number between 1 and 3."));
    }
}
