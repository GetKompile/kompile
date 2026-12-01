package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.main.chat.config.WorkerToolSurface;
import ai.kompile.cli.main.chat.tools.DynamicToolManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SubagentToolPreloadTest {

    @TempDir
    Path directory;

    @Test
    void theDispatchersChoiceWinsAndTheReportToolIsAlwaysIncluded() {
        assertEquals(List.of("build", "lsp", "progress"),
                SubagentToolPreload.resolve(List.of("mcp__kompile__build", "kompile_LSP", "build"), List.of("read")));
        assertEquals(List.of("read", "progress"), SubagentToolPreload.resolve(null, List.of("read")));
        assertEquals(List.of("progress"), SubagentToolPreload.resolve(List.of(), List.of("read")));
    }

    @Test
    void anArgumentIsAnArrayOrACommaListAndAbsentMeansTheDefault() throws Exception {
        ObjectMapper json = new ObjectMapper();
        assertNull(SubagentToolPreload.fromArgument(null));
        assertNull(SubagentToolPreload.fromArgument(json.nullNode()));
        assertEquals(List.of("read", "grep"), SubagentToolPreload.fromArgument(List.of("read", " grep ")));
        assertEquals(List.of("read", "grep"), SubagentToolPreload.fromArgument(json.readTree("[\"read\",\"grep\"]")));
        assertEquals(List.of("read", "grep", "edit"), SubagentToolPreload.fromArgument("read, grep,edit"));
    }

    @Test
    void everyRoutesNameForAKompileToolIsTheSameTool() throws Exception {
        for (String name : List.of("progress", "mcp__kompile__progress", "kompile_progress", "mcp_kompile_progress")) {
            assertEquals("progress", SubagentToolPreload.bareToolId(name), name);
        }
        ObjectMapper json = new ObjectMapper();
        SubagentToolPreload.Call lazy = SubagentToolPreload.unwrap("call_mcp_tool", json.readTree(
                "{\"ServerName\":\"kompile\",\"ToolName\":\"glob\",\"Arguments\":{\"pattern\":\"AGENTS.md\"}}"));
        assertEquals("glob", lazy.tool());
        assertEquals("AGENTS.md", lazy.arguments().path("pattern").asText());
        assertEquals("call_mcp_tool", SubagentToolPreload.unwrap("call_mcp_tool", json.readTree(
                "{\"ServerName\":\"other\",\"ToolName\":\"glob\"}")).tool(), "another server's tool is not Kompile's");
    }

    @Test
    void anAntigravityWorkersReportCountsWhetherItsProgressToolWasPreloadedOrLazy() throws Exception {
        ObjectMapper json = new ObjectMapper();
        var post = json.readTree("{\"action\":\"post\",\"summary\":\"done\"}");
        // Before 2026-11-21 neither form counted, so every agy worker got two exit-gate turns.
        assertTrue(SubagentReportGate.isReportPost("mcp_kompile_progress", post));
        SubagentToolPreload.Call lazy = SubagentToolPreload.unwrap("call_mcp_tool", json.readTree(
                "{\"ServerName\":\"kompile\",\"ToolName\":\"progress\",\"Arguments\":{\"action\":\"post\",\"summary\":\"done\"}}"));
        assertTrue(SubagentReportGate.isReportPost(lazy.tool(), lazy.arguments()));
        assertTrue(DirectSubagentRunner.isReportTurnTool("mcp_kompile_progress"));
        assertTrue(DirectSubagentRunner.isReportTurnTool("call_mcp_tool"), "agy reaches a lazy report through its loader");
        assertFalse(DirectSubagentRunner.isReportTurnTool("mcp_kompile_grep"));
    }

    @Test
    void anAntigravityLazySkillLoadIsRecordedAsTheSkillItLoaded() {
        SubagentBreakdown b = new SubagentBreakdown("agy-skill");
        b.recordTool("call_mcp_tool",
                "{\"ServerName\":\"kompile\",\"ToolName\":\"skill_manager\",\"Arguments\":{\"action\":\"get_skill\",\"name\":\"dl4j-build\"}}",
                "s".repeat(4_000), false);
        assertTrue(b.lastEvent().startsWith("skill \"dl4j-build\" loaded"), b.lastEvent());
    }

    @Test
    void theConfiguredDefaultIsSavedBesideOtherKeysAndClearedBackToTheBuiltIn() throws Exception {
        Path config = directory.resolve("subagent-config.json");
        Files.writeString(config, "{\"tokenBudget\":60000}");
        assertEquals(SubagentToolPreload.DEFAULT_TOOLS, SubagentToolPreload.configuredDefault(config));

        SubagentToolPreload.saveDefault(config, List.of("read", "Build"));
        assertEquals(List.of("read", "build"), SubagentToolPreload.configuredDefault(config));
        assertTrue(Files.readString(config).contains("tokenBudget"));

        SubagentToolPreload.saveDefault(config, null);
        assertEquals(SubagentToolPreload.DEFAULT_TOOLS, SubagentToolPreload.configuredDefault(config));
        assertTrue(Files.readString(config).contains("tokenBudget"));
    }

    @Test
    void theWorkerSurfaceTravelsThroughTheRuntimeEnvironment() {
        Map<String, String> env = new HashMap<>();
        WorkerToolSurface.applyEnvironment(env, null, WorkerToolSurface.Loader.DEFER);
        assertTrue(env.isEmpty(), "no preload = not a worker");
        assertFalse(WorkerToolSurface.fromEnvironment(env).active());

        WorkerToolSurface.applyEnvironment(env, List.of("read", "progress"), WorkerToolSurface.Loader.ACTIVATE);
        WorkerToolSurface.Spec spec = WorkerToolSurface.fromEnvironment(env);
        assertTrue(spec.active());
        assertEquals(List.of("read", "progress"), spec.preloadTools());
        assertEquals(WorkerToolSurface.Loader.ACTIVATE, spec.loader());

        env.put(WorkerToolSurface.LOADER_ENV, "eager");
        assertFalse(WorkerToolSurface.fromEnvironment(env).active(), "an unknown loader serves no worker");
    }

    @Test
    void aPinnedSurfaceListsOnlyThePreloadAndGrowsWithAnActivatedGroup() {
        DynamicToolManager surface = new DynamicToolManager();
        for (String id : List.of("read", "grep", "bash", "progress", "activate_tools", "webfetch", "websearch", "browser")) {
            surface.register(id, id, null);
        }
        surface.setDynamicMode(true);
        assertTrue(surface.getActiveToolIds().contains("bash"), "unpinned = the core set");

        surface.pinTools(List.of("read", "progress"));
        assertEquals(Set.of("read", "progress", "activate_tools"), surface.getActiveToolIds());

        surface.activateGroup("web");
        assertEquals(Set.of("read", "progress", "activate_tools", "webfetch", "websearch", "browser"),
                surface.getActiveToolIds());

        surface.pinTools(null);
        assertTrue(surface.getActiveToolIds().contains("bash"));
    }
}
