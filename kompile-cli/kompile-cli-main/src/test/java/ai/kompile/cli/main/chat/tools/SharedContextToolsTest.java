package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.scripts.ScriptConfig;
import ai.kompile.cli.main.chat.scripts.ScriptRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** E9 + E10 tool wiring: shared-read annotation and memoized verification runs. */
class SharedContextToolsTest {

    @TempDir
    Path project;

    private static ToolContext context(Path workDir, String sessionId) {
        return new ToolContext(sessionId, null, new PermissionService(), workDir, null);
    }

    // ── E9: read coverage annotation ────────────────────────────────────

    @Test
    void secondSessionFullReadCarriesTheSharedReadAnnotation() throws Exception {
        Path file = project.resolve("ADRs/0184.md");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "the governing contract\nline two\nline three\n");

        ToolResult first = new ReadTool().execute(
                params("file_path", file.toString()), context(project, "session-a"));
        assertFalse(first.getOutput().contains("[shared-read]"), first.getOutput());

        ToolResult second = new ReadTool().execute(
                params("file_path", file.toString()), context(project, "session-b"));
        assertTrue(second.getOutput().contains("[shared-read]"), second.getOutput());
        assertTrue(second.getOutput().contains("session(s)"), second.getOutput());
    }

    @Test
    void windowedReadsDoNotEstablishOrTriggerCoverage() throws Exception {
        Path file = project.resolve("BigTable.cpp");
        Files.writeString(file, "one\ntwo\nthree\nfour\n");

        ObjectNode window = (ObjectNode) params("file_path", file.toString());
        window.put("offset", 2);
        window.put("limit", 1);

        new ReadTool().execute(window, context(project, "session-a"));
        ToolResult second = new ReadTool().execute(window, context(project, "session-b"));
        assertFalse(second.getOutput().contains("[shared-read]"), second.getOutput());
    }

    @Test
    void readBatchAnnotatesWholeFileEntriesOnly() throws Exception {
        Path whole = project.resolve("Whole.java");
        Files.writeString(whole, "class Whole {}\n");
        Path windowed = project.resolve("Windowed.java");
        Files.writeString(windowed, "l1\nl2\nl3\nl4\nl5\nl6\nl7\nl8\nl9\nl10\n");

        JsonNode batch = batchParams(
                "{\"file_path\": \"" + whole + "\"}",
                "{\"file_path\": \"" + windowed + "\", \"offset\": 3, \"limit\": 2}");
        new ReadBatchTool().execute(batch, context(project, "session-a"));
        ToolResult second = new ReadBatchTool().execute(batch, context(project, "session-b"));

        String output = second.getOutput();
        int wholeAt = output.indexOf(whole.getFileName().toString());
        int windowedAt = output.indexOf(windowed.getFileName().toString());
        assertTrue(wholeAt >= 0 && windowedAt >= 0, output);
        // The [shared-read] annotation precedes the whole-file section only.
        int annotationAt = output.indexOf("[shared-read]");
        assertTrue(annotationAt >= 0, output);
        assertTrue(annotationAt < windowedAt, "annotation must sit in the whole-file section");
    }

    // ── E10: script verification caching ────────────────────────────────

    @Test
    void cacheResultsScriptAnswersGreenRunsFromTheLedger() throws Exception {
        Path checked = project.resolve("Kernels.cu");
        Files.writeString(checked, "int ok;\n");
        ScriptRegistry registry = new ScriptRegistry(project, project.resolve("user-scripts"));
        registry.create(new ScriptConfig("check-file", "pure syntax check", "bash", 30,
                        Boolean.TRUE),
                "echo \"checked $1\"", true);

        ScriptTool tool = new ScriptTool();
        ObjectNode run = (ObjectNode) params("name", "check-file");
        run.putArray("args").add(checked.toString());

        ToolResult first = tool.execute(run, context(project, "session-a"));
        assertFalse(first.getOutput().contains("[cached]"), first.getOutput());
        assertTrue(first.getOutput().contains("checked"), first.getOutput());

        ToolResult second = tool.execute(run, context(project, "session-b"));
        assertTrue(second.getOutput().contains("[cached]"), second.getOutput());
        assertTrue(second.getOutput().contains("checked"), second.getOutput());
        assertTrue(second.getMetadata().containsKey("cached"));
    }

    @Test
    void changedFileInputForcesARealReRun() throws Exception {
        Path checked = project.resolve("Kernels.cu");
        Files.writeString(checked, "int ok;\n");
        ScriptRegistry registry = new ScriptRegistry(project, project.resolve("user-scripts"));
        registry.create(new ScriptConfig("check-file", "pure syntax check", "bash", 30,
                        Boolean.TRUE),
                "echo \"checked $1\"", true);

        ScriptTool tool = new ScriptTool();
        ObjectNode run = (ObjectNode) params("name", "check-file");
        run.putArray("args").add(checked.toString());
        tool.execute(run, context(project, "session-a"));

        Files.writeString(checked, "int changed;\n");
        ToolResult rerun = tool.execute(run, context(project, "session-b"));
        assertFalse(rerun.getOutput().contains("[cached]"), rerun.getOutput());
    }

    @Test
    void noCacheOverrideAlwaysReallyRuns() throws Exception {
        Path checked = project.resolve("Kernels.cu");
        Files.writeString(checked, "int ok;\n");
        ScriptRegistry registry = new ScriptRegistry(project, project.resolve("user-scripts"));
        registry.create(new ScriptConfig("check-file", "pure syntax check", "bash", 30,
                        Boolean.TRUE),
                "echo \"checked $1\"", true);

        ScriptTool tool = new ScriptTool();
        ObjectNode run = (ObjectNode) params("name", "check-file");
        run.putArray("args").add(checked.toString());
        tool.execute(run, context(project, "session-a"));

        run.put("no_cache", true);
        ToolResult forced = tool.execute(run, context(project, "session-b"));
        assertFalse(forced.getOutput().contains("[cached]"), forced.getOutput());
    }

    @Test
    void scriptsWithoutTheFlagNeverCache() throws Exception {
        Path checked = project.resolve("Kernels.cu");
        Files.writeString(checked, "int ok;\n");
        ScriptRegistry registry = new ScriptRegistry(project, project.resolve("user-scripts"));
        registry.create(new ScriptConfig("plain-run", "a build-ish script", "bash", 30),
                "echo \"ran $1\"", true);

        ScriptTool tool = new ScriptTool();
        ObjectNode run = (ObjectNode) params("name", "plain-run");
        run.putArray("args").add(checked.toString());
        tool.execute(run, context(project, "session-a"));
        ToolResult second = tool.execute(run, context(project, "session-b"));
        assertFalse(second.getOutput().contains("[cached]"), second.getOutput());
    }

    // ── helpers ─────────────────────────────────────────────────────────

    private static JsonNode params(String key, String value) {
        ObjectMapper om = JsonUtils.standardMapper();
        ObjectNode node = om.createObjectNode();
        node.put(key, value);
        return node;
    }

    private static JsonNode batchParams(String... fileEntries) throws Exception {
        ObjectMapper om = JsonUtils.standardMapper();
        ObjectNode node = om.createObjectNode();
        var files = node.putArray("files");
        for (String entry : fileEntries) files.add(om.readTree(entry));
        return node;
    }
}
