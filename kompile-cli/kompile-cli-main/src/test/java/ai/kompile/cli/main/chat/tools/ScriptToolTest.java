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

import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.scripts.ScriptConfig;
import ai.kompile.cli.main.chat.scripts.ScriptRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Execution tests for the registered-script tool: a script runs through its declared
 * interpreter with shell-quoted args in the project working directory, and failure modes
 * report cleanly.
 */
class ScriptToolTest {

    @TempDir
    Path project;

    private static ToolContext context(Path workDir) {
        return new ToolContext("script-tool-test", null, new PermissionService(), workDir, null);
    }

    private static JsonNode runParams(String name, String... args) {
        var params = JsonUtilsHolder.OM.createObjectNode();
        params.put("name", name);
        var arr = params.putArray("args");
        for (String arg : args) arr.add(arg);
        return params;
    }

    @Test
    void runsARegisteredScriptThroughItsInterpreter() throws Exception {
        ScriptRegistry registry = new ScriptRegistry(project, project.resolve("user-scripts"));
        registry.create(new ScriptConfig("greet", "prints a greeting", "bash", 30),
                "echo \"hello $1 $2\"", true);

        ToolResult result = new ScriptTool().execute(
                runParams("greet", "registered", "world"), context(project));

        assertFalse(result.isError(), result.getOutput());
        assertTrue(result.getOutput().contains("hello registered world"), result.getOutput());
        assertEquals(0, result.getMetadata().get("exitCode"));
    }

    @Test
    void quotesArgumentsSoShellMetacharactersStayLiteral() throws Exception {
        ScriptRegistry registry = new ScriptRegistry(project, project.resolve("user-scripts"));
        registry.create(new ScriptConfig("echo-args", "echoes args", "bash", 10),
                "printf '%s\\n' \"$1\"", true);

        ToolResult result = new ScriptTool().execute(
                runParams("echo-args", "it's a $(rm -rf /) test; `whoami`"), context(project));

        assertFalse(result.isError(), result.getOutput());
        assertTrue(result.getOutput().contains("it's a $(rm -rf /) test; `whoami`"), result.getOutput());
    }

    @Test
    void failingScriptSurfacesExitCodeAndOutput() throws Exception {
        ScriptRegistry registry = new ScriptRegistry(project, project.resolve("user-scripts"));
        registry.create(new ScriptConfig("fail", "always fails", "bash", 10),
                "echo before-failure\nexit 3", true);

        ToolResult result = new ScriptTool().execute(runParams("fail"), context(project));

        assertTrue(result.isError());
        assertTrue(result.getOutput().contains("exited with code 3"), result.getOutput());
        assertTrue(result.getOutput().contains("before-failure"), result.getOutput());
        assertEquals(3, result.getMetadata().get("exitCode"));
    }

    @Test
    void unknownScriptNameNamesTheRegistrationPath() throws Exception {
        ToolResult result = new ScriptTool().execute(runParams("nope"), context(project));
        assertTrue(result.isError());
        assertTrue(result.getOutput().contains("script_manager"), result.getOutput());
    }

    @Test
    void missingNameIsRejectedBeforeAnyExecution() throws Exception {
        var tool = new ScriptTool();
        assertTrue(tool.execute(JsonUtilsHolder.OM.createObjectNode(), context(project)).isError());
    }

    @Test
    void commandBuilderQuotesEveryElement() {
        String command = ScriptTool.buildCommand("/usr/bin/python3", "/home/me dir/script.py",
                java.util.List.of("a b", "it's"));
        assertEquals("'/usr/bin/python3' '/home/me dir/script.py' 'a b' 'it'\\''s'", command);
    }

    /**
     * Strict validators (Claude tool-use API, MCP clients) reject tuple-form items
     * ("items": [{...}]); every array property must declare items as an object schema.
     */
    @Test
    void argsArrayDeclaresItemsAsObjectSchema() {
        var schema = new ScriptTool().parameterSchema();
        JsonNode items = schema.path("properties").path("args").path("items");
        assertTrue(items.isObject(), "args.items must be an object schema, not a tuple array");
        assertEquals("string", items.path("type").asText());
    }

    @Test
    void persistsDurableRunRecordUnderDotKompileScriptRuns() throws Exception {
        ScriptRegistry registry = new ScriptRegistry(project, project.resolve("user-scripts"));
        registry.create(new ScriptConfig("probe", "checks env", "bash", 15, true),
                "echo \"probe-ok $1\"", true);

        ToolResult first = new ScriptTool().execute(runParams("probe", "arg1"), context(project));
        assertFalse(first.isError(), first.getOutput());
        assertNotNull(first.getMetadata().get("runId"));

        // Second identical run hits the verification ledger and also records a cached run entry
        ToolResult second = new ScriptTool().execute(runParams("probe", "arg1"), context(project));
        assertFalse(second.isError(), second.getOutput());
        assertEquals(Boolean.TRUE, second.getMetadata().get("cached"));
        assertNotNull(second.getMetadata().get("runId"));

        var records = ScriptRunStore.loadAll(project);
        assertEquals(2, records.size());
        assertTrue(records.stream().anyMatch(r -> "success".equals(r.get("status"))
                && "probe".equals(r.get("scriptName"))
                && "script-tool-test".equals(r.get("sessionId"))
                && String.valueOf(r.get("outputPreview")).contains("probe-ok arg1")));
        assertTrue(records.stream().anyMatch(r -> "cached".equals(r.get("status"))
                && Boolean.TRUE.equals(r.get("cached"))));
    }

    /** Small holder so the test file needs no static imports on ObjectMapper. */
    private static final class JsonUtilsHolder {
        static final com.fasterxml.jackson.databind.ObjectMapper OM =
                ai.kompile.cli.common.util.JsonUtils.standardMapper();
    }
}
