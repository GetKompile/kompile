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
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.gc.SessionTmpPaths;
import ai.kompile.cli.main.chat.permission.PermissionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SessionTmpRedirectTest {

    @TempDir
    Path tempDir;

    private final ObjectMapper mapper = new ObjectMapper();
    private String sessionId;
    private ToolRegistry registry;
    private ToolContext context;
    private Path scratch;

    @BeforeEach
    void setUp() {
        sessionId = "tmp-redirect-" + System.nanoTime();
        PermissionService permissions = new PermissionService();
        permissions.setAutoApproveAll(true);
        registry = new ToolRegistry(mapper);
        registry.register(new WriteTool());
        registry.register(new BashTool());
        context = new ToolContext(sessionId, null, permissions, tempDir, registry);
        scratch = SessionTmpPaths.sessionTmpRoot(sessionId);
    }

    @AfterEach
    void cleanUp() throws IOException {
        Path conversation = scratch.getParent();
        if (Files.isDirectory(conversation)) {
            assertTrue(conversation.getFileName().toString().startsWith("tmp-redirect-"),
                    "refusing to delete unexpected path: " + conversation);
            try (var entries = Files.walk(conversation)) {
                for (Path entry : entries.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(entry);
                }
            }
        }
    }

    @Test
    void writesToOsTmpLandInTheSessionScratchAndSaySo() throws Exception {
        ToolResult result = registry.execute("write",
                mapper.createObjectNode().put("file_path", "/tmp/kompile-test/note.txt")
                        .put("content", "scratch"), context);

        assertFalse(result.isError(), result::getOutput);
        Path redirected = scratch.resolve("kompile-test/note.txt");
        assertEquals("scratch", Files.readString(redirected));
        assertFalse(Files.exists(Path.of("/tmp/kompile-test/note.txt")),
                "the OS temp path itself must never be written");
        assertTrue(result.getOutput().contains("redirected"), result::getOutput);
    }

    @Test
    void editsFollowTheRedirectedPath() throws Exception {
        registry.execute("write",
                mapper.createObjectNode().put("file_path", "/tmp/kompile-test/note.txt")
                        .put("content", "old"), context);

        ToolResult result = new EditTool().execute(
                mapper.createObjectNode().put("file_path", "/tmp/kompile-test/note.txt")
                        .put("old_string", "old").put("new_string", "new"), context);

        assertFalse(result.isError(), result::getOutput);
        assertEquals("new", Files.readString(scratch.resolve("kompile-test/note.txt")));
    }

    @Test
    void withoutASessionTheTmpWriteIsRefused() {
        ToolContext sessionless = new ToolContext(null, null, new PermissionService(), tempDir, null);

        ToolExecutionException error = assertThrows(ToolExecutionException.class,
                () -> sessionless.resolveMutationPath("/tmp/kompile-test/note.txt"));
        assertTrue(error.getMessage().contains("banned"), error::getMessage);
    }

    @Test
    void projectPathsAreNeverRedirectedEvenWhenTheProjectLivesUnderOsTmp() throws Exception {
        assertEquals(tempDir.resolve("notes/output.md"),
                context.resolveMutationPath("notes/output.md"));
        assertEquals(tempDir.resolve("notes/output.md"), context.resolveMutationPath(
                tempDir.resolve("notes/output.md").toString()));
        assertNull(context.drainTmpRedirectNotes(), "no redirect note for project files");
    }

    @Test
    void shellFileAdministrationIsRewrittenIntoTheScratchButProjectPathsStay() throws Exception {
        // Not a project file: copying one of those out is an overlay (see the test below).
        // Not under /tmp either, since the shell rewrite would move a /tmp source too.
        Path source = scratch.resolve("inputs/source.bin");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "payload");

        ToolResult result = registry.execute("bash",
                mapper.createObjectNode().put("command",
                        "cp " + source + " /tmp/kompile-test/copy.bin && cp " + source + " "
                                + tempDir.resolve("copy.bin")), context);

        assertFalse(result.isError(), result::getOutput);
        assertEquals("payload", Files.readString(scratch.resolve("kompile-test/copy.bin")));
        assertEquals("payload", Files.readString(tempDir.resolve("copy.bin")),
                "a project path stays put even though the project lives under the OS temp dir");
        assertFalse(Files.exists(Path.of("/tmp/kompile-test/copy.bin")),
                "the OS temp path itself must never be written");
        assertTrue(result.getOutput().contains("redirected"), result::getOutput);
    }

    @Test
    void shellChildrenGetTheSessionScratchAsTheirTempDirectory() throws Exception {
        // mktemp / tempfile / ${TMPDIR:-/tmp} scripts name no /tmp path a rewrite could see.
        ToolResult result = registry.execute("bash",
                mapper.createObjectNode().put("command", "printenv TMPDIR TMP TEMP"), context);

        assertFalse(result.isError(), result::getOutput);
        String root = scratch.toAbsolutePath().normalize().toString();
        assertEquals(3, result.getOutput().lines().filter(root::equals).count(), result::getOutput);
        assertTrue(Files.isDirectory(scratch), "the scratch dir exists before the command runs");
    }

    @Test
    void aBareTmpReferenceNoRewriteCanFixIsBlocked() throws Exception {
        ToolResult result = registry.execute("bash",
                mapper.createObjectNode().put("command", "cd /tmp && pwd"), context);

        assertTrue(result.isError(), result::getOutput);
        assertTrue(result.getOutput().contains("system temp directory"), result::getOutput);
    }

    @Test
    void copyingAProjectFileIntoTheScratchIsAnOverlayAndIsRefused() throws Exception {
        Path source = tempDir.resolve("source.bin");
        Files.writeString(source, "payload");

        ToolResult result = registry.execute("bash",
                mapper.createObjectNode().put("command",
                        "cp " + source + " /tmp/kompile-test/copy.bin"), context);

        assertTrue(result.isError(), result::getOutput);
        assertTrue(result.getOutput().contains("untracked overlay"), result::getOutput);
        assertFalse(Files.exists(scratch.resolve("kompile-test/copy.bin")), "nothing was copied");
        assertEquals("payload", Files.readString(source));
    }
}
