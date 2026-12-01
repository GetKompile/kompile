package ai.kompile.cli.main.chat.enforcer;

import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The draft enforcer blocks the out-of-tree overlay/backup/manifest workflow (as improvised by
 * agent swarms under ~/.cache) for native/MCP file mutations and shell commands, and leaves
 * ordinary work alone.
 */
@TemporaryUserHome
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class DraftEnforcerPolicyTest {

    private static final ObjectMapper OM = new ObjectMapper();

    @TempDir Path project;
    private Path home;

    @BeforeEach
    void setUp() throws Exception {
        DraftEnforcerPolicy.testOverride = true;
        home = Path.of(System.getProperty("user.home"));
        Files.createDirectories(project.resolve(".git"));
        Files.createDirectories(project.resolve("libnd4j/include/graph"));
        Files.writeString(project.resolve("libnd4j/include/graph/Program.h"), "// header\n");
        Files.createDirectories(project.resolve("config"));
        Files.writeString(project.resolve("config/nd4j-environment-config.json"), "{}\n");
        Files.createDirectories(project.resolve("target"));
        Files.writeString(project.resolve("target/app.jar"), "jar");
    }

    @AfterEach
    void tearDown() {
        DraftEnforcerPolicy.testOverride = null;
    }

    private EnforcerToolCallDecision write(Path target, String content) {
        ObjectNode args = OM.createObjectNode();
        args.put("file_path", target.toString());
        args.put("content", content);
        return ShellMandatePolicy.evaluateFromSerializedArgs("write", args.toString(), project);
    }

    private EnforcerToolCallDecision bash(String command) {
        ObjectNode args = OM.createObjectNode();
        args.put("command", command);
        return ShellMandatePolicy.evaluateFromSerializedArgs("bash", args.toString(), project);
    }

    private static void assertBlocked(EnforcerToolCallDecision decision, String fragment) {
        assertNotNull(decision, "expected a block");
        assertEquals(EnforcerToolCallDecision.Action.BLOCK, decision.getAction());
        String text = String.join("\n", decision.getViolations()) + "\n" + decision.getCorrectionPrompt();
        assertTrue(text.contains(fragment), text);
        assertTrue(text.contains("`draft`"), "the correction points at the draft tool: " + text);
    }

    @Test
    void overlayCopiesInScratchDirectoriesAreBlocked() {
        assertBlocked(write(home.resolve(".cache/c658a921-overlay-v11/libnd4j/include/graph/Program.h"), "x"),
                "draft enforcer");
        assertBlocked(write(home.resolve(".cache/c658a921-adr0178/stage1-draft.md"), "hunks"), "draft enforcer");
        assertBlocked(write(home.resolve(".cache/c658a921-backup-v8/notes.txt"), "x"), "draft enforcer");
    }

    @Test
    void shadowCopiesOfProjectFilesAreBlockedWhateverTheDirectoryIsCalled() {
        assertBlocked(write(home.resolve(".cache/anything/libnd4j/include/graph/Program.h"), "x"),
                "shadow copy of project file `libnd4j/include/graph/Program.h`");
        assertBlocked(write(home.resolve("work/libnd4j/include/graph/Program.h"), "x"), "shadow copy");
    }

    @Test
    void manifestsAndSaveScriptsAreBlocked() {
        String manifest = "OVERLAY=/x\nlibnd4j/include/graph/Program.h|"
                + "37a1e04bf1500efea01e4c85005da60f033cb8c41c1905fe613c817c5c96263e|"
                + "6e7b9e55a6421ae6ae6bc251103205ab5293ccba726f8a3228b24c386b3960cf\n";
        assertBlocked(write(home.resolve("notes/v8.txt"), manifest), "sha256 manifests");
        assertBlocked(write(home.resolve(".cache/scripts/apply.sh"),
                "ROOT=" + project + "\nsha256sum \"$f\"\ncp \"$f\" \"$ROOT/$rel\"\n"), "save/restore");
    }

    @Test
    void theDraftRepositoryIsOnlyWrittenByTheDraftTool() {
        assertBlocked(write(project.resolve(".kompile/drafts.git/refs/kompile/drafts/x"), "0000"),
                "managed by the `draft` tool");
    }

    @Test
    void nativeBatchEditsAreInspectedPerEntry() {
        ObjectNode args = OM.createObjectNode();
        args.putArray("edits").addObject()
                .put("file_path", home.resolve(".cache/s1-overlay/libnd4j/include/graph/Program.h").toString())
                .put("old_string", "a").put("new_string", "b");
        assertBlocked(ShellMandatePolicy.evaluateFromSerializedArgs("mcp__kompile__edit_batch",
                args.toString(), project), "draft enforcer");
    }

    @Test
    void ordinaryWritesStayAllowed() throws Exception {
        assertNull(write(project.resolve("libnd4j/include/graph/Program.h"), "// edited\n"));
        assertNull(write(project.resolve("docs/adr/0180-draft.md"), "# ADR draft in the tree"));
        assertNull(write(home.resolve(".cache/notes.txt"), "scratch"));
        assertNull(write(home.resolve(".kompile/config/nd4j-environment-config.json"), "{}"),
                "a global config named like a project config is not a shadow copy");
        Path sibling = project.resolveSibling(project.getFileName() + "-other-checkout");
        Files.createDirectories(sibling.resolve(".git"));
        ObjectNode siblingWrite = OM.createObjectNode()
                .put("file_path", sibling.resolve("libnd4j/include/graph/Program.h").toString()).put("content", "x");
        assertNull(DraftEnforcerPolicy.mutationViolation(siblingWrite, project),
                "another git work tree is a real checkout, not an overlay");
        // JUnit puts that checkout under the system temp dir, which the OS-temp ban refuses on its own.
        assertTrue(write(sibling.resolve("libnd4j/include/graph/Program.h"), "x")
                .getCorrectionPrompt().contains("system temp directory"));
    }

    @Test
    void shellOverlayWorkflowIsBlocked() {
        assertBlocked(bash("cp -r libnd4j " + home.resolve(".cache/c658a921-copy")), "out of the tree");
        assertBlocked(bash("mkdir -p " + home.resolve(".cache/c658a921-overlay-v12")), "draft enforcer");
        assertBlocked(bash("rsync -a libnd4j/include/ ~/.cache/stage/"), "out of the tree");
        assertBlocked(bash("diff3 -m mine base theirs"), "draft action=rebase");
    }

    @Test
    void ordinaryShellWorkStaysAllowed() {
        assertNull(bash("mkdir generated"));
        assertNull(bash("cp source.txt destination.txt"));
        assertNull(bash("cp target/app.jar " + home.resolve(".kompile/components/app/1.0/app-1.0.jar")),
                "installing a build output is not an overlay");
        assertNull(bash("git status"));
    }

    @Test
    void disabledEnforcerAllowsEverything() {
        DraftEnforcerPolicy.testOverride = false;
        assertNull(write(home.resolve(".cache/c658a921-overlay-v11/libnd4j/include/graph/Program.h"), "x"));
        assertNull(bash("diff3 -m mine base theirs"));
    }
}
