package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.agent.AgentRegistry;
import ai.kompile.cli.main.chat.tui.SidePanelManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ToolRegistryTest {

    private ToolRegistry registry;
    private ObjectMapper om;

    @BeforeEach
    void setUp() {
        om = new ObjectMapper();
        registry = new ToolRegistry(om);
    }

    @Test
    void baseToolsExposeAccurateMcpAnnotations() {
        assertEquals(McpToolAnnotations.READ_ONLY, new ReadTool().mcpAnnotations());
        assertEquals(McpToolAnnotations.READ_ONLY, new ReadBatchTool().mcpAnnotations());
        assertEquals(McpToolAnnotations.READ_ONLY, new FileContextTool().mcpAnnotations());
        assertTrue(new FileNoteTool().mcpAnnotations().destructiveHint());
        assertEquals(McpToolAnnotations.READ_ONLY, new GrepBatchTool().mcpAnnotations());
        assertEquals(McpToolAnnotations.READ_ONLY,
                new FetchResultBatchTool(new ToolResultReferenceCache()).mcpAnnotations());
        assertEquals(McpToolAnnotations.READ_ONLY, new GrepTool().mcpAnnotations());
        assertEquals(McpToolAnnotations.READ_ONLY, new GlobTool().mcpAnnotations());
        assertEquals(McpToolAnnotations.READ_ONLY, new ListTool().mcpAnnotations());
        assertEquals(McpToolAnnotations.NETWORK, new WebFetchTool().mcpAnnotations());
        assertEquals(McpToolAnnotations.NETWORK, new WebSearchTool().mcpAnnotations());
        assertEquals(McpToolAnnotations.DESTRUCTIVE, new BashTool().mcpAnnotations());
        assertEquals(McpToolAnnotations.WRITE, new WriteTool().mcpAnnotations());
        assertEquals(McpToolAnnotations.WRITE, new EditTool().mcpAnnotations());
        assertEquals(McpToolAnnotations.WRITE, new EditBatchTool().mcpAnnotations());
        assertEquals(McpToolAnnotations.WRITE, new EditPatchTool().mcpAnnotations());
        assertEquals(McpToolAnnotations.WRITE, new PatchTool().mcpAnnotations());
    }

    @Test
    void specialistsCanActivateEvidenceWithoutGainingTrainingOrSimulation() {
        Set<String> evidence = Set.of("ask_graph_verify", "ask_graph_query", "ask_graph_explain",
                "graph_bayes", "graph_centrality", "ask_graph_mebn");
        evidence.forEach(id -> registry.register(namedTool(id)));
        for (String id : Set.of("graph_embeddings", "graph_simulate", "knowledge_graph", "code_graph")) {
            registry.register(namedTool(id));
        }
        AgentConfig specialist = AgentConfig.builder("explore-deep").enabledTools(Set.of("read")).build();
        registry.getDynamicToolManager().activateGroup("graph_query");
        registry.getDynamicToolManager().activateGroup("graph_analysis");
        Set<String> visible = registry.getProgressiveToolsForAgent(specialist).stream()
                .map(CliTool::id).collect(java.util.stream.Collectors.toSet());
        assertEquals(evidence, visible);
    }

    @Test
    void testRegisterAndGet() {
        TodoWriteTool tool = new TodoWriteTool();
        registry.register(tool);

        assertSame(tool, registry.get("todowrite"));
        assertTrue(registry.ids().contains("todowrite"));
    }

    @Test
    void testUnregister() {
        TodoWriteTool tool = new TodoWriteTool();
        registry.register(tool);
        assertNotNull(registry.get("todowrite"));

        registry.unregister("todowrite");
        assertNull(registry.get("todowrite"));
        assertFalse(registry.ids().contains("todowrite"));
    }

    @Test
    void testUnregisterNonexistent() {
        // Should not throw
        registry.unregister("nonexistent");
    }

    @Test
    void testGetToolsForAgentWithWildcard() {
        registry.register(new TodoWriteTool());
        registry.register(new TodoReadTool());
        registry.register(new ExitPlanModeTool());

        AgentConfig agent = AgentConfig.builder("coder")
                .enabledTools(Set.of("*"))
                .build();

        List<CliTool> tools = registry.getToolsForAgent(agent);
        assertEquals(3, tools.size());
    }

    @Test
    void testGetToolsForAgentFiltered() {
        registry.register(new TodoWriteTool());
        registry.register(new TodoReadTool());
        registry.register(new ExitPlanModeTool());

        AgentConfig agent = AgentConfig.builder("planner")
                .enabledTools(Set.of("todowrite", "todoread"))
                .build();

        List<CliTool> tools = registry.getToolsForAgent(agent);
        assertEquals(2, tools.size());
        assertTrue(tools.stream().anyMatch(t -> "todowrite".equals(t.id())));
        assertTrue(tools.stream().anyMatch(t -> "todoread".equals(t.id())));
        assertFalse(tools.stream().anyMatch(t -> "exit_plan_mode".equals(t.id())));
    }

    @Test
    void testBuildToolDefinitions() {
        registry.register(new ExitPlanModeTool());

        AgentConfig agent = AgentConfig.builder("test")
                .enabledTools(Set.of("*"))
                .build();

        ArrayNode defs = registry.buildToolDefinitions(agent);
        assertEquals(1, defs.size());

        var toolDef = defs.get(0);
        assertEquals("function", toolDef.path("type").asText());
        assertEquals("exit_plan_mode", toolDef.path("function").path("name").asText());
        assertFalse(toolDef.path("function").path("description").asText().isEmpty());
        assertTrue(toolDef.path("function").has("parameters"));
    }

    @Test
    void testBuildDirectToolDefinitionsUsesProviderNeutralShape() {
        registry.register(new ExitPlanModeTool());

        AgentConfig agent = AgentConfig.builder("test")
                .enabledTools(Set.of("*"))
                .build();

        ArrayNode defs = registry.buildDirectToolDefinitions(agent);
        assertEquals(1, defs.size());
        assertEquals("exit_plan_mode", defs.path(0).path("name").asText());
        assertFalse(defs.path(0).path("description").asText().isEmpty());
        assertTrue(defs.path(0).has("inputSchema"));
        assertFalse(defs.path(0).has("function"));
    }

    @Test
    void progressiveDefinitionsStartSmallAndExposeOnlyTheActivatedGroup() {
        registry.register(namedTool("read"));
        registry.register(namedTool("crawl_discover"));
        registry.register(namedTool("knowledge_graph"));
        registry.register(new ActivateToolsTool(registry.getDynamicToolManager()));
        AgentConfig agent = AgentConfig.builder("local-small")
                .enabledTools(Set.of("*"))
                .build();

        ArrayNode initial = registry.buildProgressiveDirectToolDefinitions(agent);
        assertEquals(List.of("read", "activate_tools"), directToolNames(initial));
        assertEquals(4, registry.buildDirectToolDefinitions(agent).size(),
                "the ordinary full-capability surface must remain unchanged");

        assertEquals(List.of("crawl_discover"),
                registry.getDynamicToolManager().activateGroup("crawl"));
        ArrayNode activated = registry.buildProgressiveDirectToolDefinitions(agent);
        assertEquals(List.of("read", "activate_tools", "crawl_discover"),
                directToolNames(activated));
        assertFalse(directToolNames(activated).contains("knowledge_graph"),
                "activating crawl must not leak the graph catalog");
    }

    @Test
    void everyBuiltInSubagentCanDiscoverToolsAndUseWorkflowTracking() {
        for (String id : Set.of("read", "code_search", "websearch", "todowrite", "todoread",
                "todo_apply_batch", "edit", "skill_manager")) registry.register(namedTool(id));
        registry.register(new ActivateToolsTool(registry.getDynamicToolManager()));
        for (AgentConfig agent : new AgentRegistry().getSubagents()) {
            assertTrue(directToolNames(registry.buildProgressiveDirectToolDefinitions(agent))
                    .contains("activate_tools"), agent.getName());
            registry.getDynamicToolManager().activateGroup("workflow");
            assertTrue(directToolNames(registry.buildProgressiveDirectToolDefinitions(agent))
                    .containsAll(List.of("todowrite", "todoread", "todo_apply_batch")), agent.getName());
            if (!agent.getEnabledTools().contains("*")) {
                assertFalse(directToolNames(registry.buildDirectToolDefinitions(agent)).contains("edit"),
                        agent.getName());
                assertFalse(directToolNames(registry.buildDirectToolDefinitions(agent)).contains("skill_manager"),
                        "mixed-action skill mutation tools must not leak to " + agent.getName());
            }
        }
    }

    @Test
    void customRoleCanActivateOnlyItsAllowedTools() {
        for (String id : Set.of("read", "code_search", "todoread", "todowrite", "edit", "task"))
            registry.register(namedTool(id));
        registry.register(new ActivateToolsTool(registry.getDynamicToolManager()));
        AgentConfig role = AgentConfig.builder("custom-read-only")
                .enabledTools(Set.of("read", "code_search", "todoread")).build();
        assertTrue(directToolNames(registry.buildProgressiveDirectToolDefinitions(role)).contains("activate_tools"));
        registry.getDynamicToolManager().activateGroup("code");
        registry.getDynamicToolManager().activateGroup("workflow");
        assertEquals(Set.of("read", "code_search", "todoread", "activate_tools"),
                Set.copyOf(directToolNames(registry.buildProgressiveDirectToolDefinitions(role))));
    }

    @Test
    void codeGroupExposesGraphSearchAndSpecialistsReceiveIt() {
        registry.register(namedTool("read"));
        registry.register(namedTool("code_graph"));
        registry.register(namedTool("graph_search"));
        registry.register(namedTool("graph_reasoning_query"));
        AgentConfig architect = AgentConfig.builder("architect")
                .enabledTools(Set.of("read", "code_graph", "graph_search", "graph_reasoning_query"))
                .build();

        registry.prepareProgressiveTools(architect);
        List<String> names = directToolNames(registry.buildProgressiveDirectToolDefinitions(architect));

        assertTrue(names.contains("code_graph"));
        assertTrue(names.contains("graph_search"));
        assertTrue(names.contains("graph_reasoning_query"));
    }

    @Test
    void progressiveDefinitionsKeepNewUngroupedToolsBehindOtherGroup() {
        registry.register(namedTool("read"));
        registry.register(namedTool("future_special_tool"));
        registry.register(new ActivateToolsTool(registry.getDynamicToolManager()));
        AgentConfig agent = AgentConfig.builder("local-small")
                .enabledTools(Set.of("*"))
                .build();

        assertFalse(directToolNames(registry.buildProgressiveDirectToolDefinitions(agent))
                .contains("future_special_tool"));
        assertTrue(registry.getDynamicToolManager().availableGroupNames().contains("other"));

        assertEquals(List.of("future_special_tool"),
                registry.getDynamicToolManager().activateGroup("other"));
        assertTrue(directToolNames(registry.buildProgressiveDirectToolDefinitions(agent))
                .contains("future_special_tool"));
    }

    @Test
    void fileContextIsCoreAndFileNotesActivateWithFileTools() {
        registry.register(namedTool("read"));
        registry.register(namedTool("file_context"));
        registry.register(namedTool("file_note"));
        registry.register(new ActivateToolsTool(registry.getDynamicToolManager()));
        AgentConfig agent = AgentConfig.builder("local-small")
                .enabledTools(Set.of("*"))
                .build();

        assertTrue(directToolNames(registry.buildProgressiveDirectToolDefinitions(agent))
                .contains("file_context"));
        assertFalse(directToolNames(registry.buildProgressiveDirectToolDefinitions(agent))
                .contains("file_note"));
        assertTrue(registry.getDynamicToolManager().activateGroup("files")
                .contains("file_note"));
        assertTrue(directToolNames(registry.buildProgressiveDirectToolDefinitions(agent))
                .contains("file_note"));
    }

    @Test
    void fetchResultBatchIsCoreBesideFetchResult() {
        registry.register(namedTool("fetch_result"));
        registry.register(namedTool("fetch_result_batch"));
        registry.register(new ActivateToolsTool(registry.getDynamicToolManager()));
        AgentConfig agent = AgentConfig.builder("local-small")
                .enabledTools(Set.of("*"))
                .build();

        List<String> names = directToolNames(registry.buildProgressiveDirectToolDefinitions(agent));
        assertTrue(names.contains("fetch_result"));
        assertTrue(names.contains("fetch_result_batch"),
                "a model holding several handles must not need activate_tools to batch its fetches");
    }

    @Test
    void activationToolSchemaTeachesTheSmallModelValidActionsAndGroups() {
        registry.register(namedTool("crawl_discover"));
        ActivateToolsTool activation = new ActivateToolsTool(registry.getDynamicToolManager());
        registry.register(activation);

        var schema = activation.parameterSchema();
        assertEquals(List.of("list", "describe", "activate"),
                values(schema.path("properties").path("action").path("enum")));
        assertTrue(values(schema.path("properties").path("group").path("enum"))
                .containsAll(List.of("crawl", "all")));
        assertTrue(activation.description().contains("group=crawl"));
        assertTrue(activation.description().contains("next step"));
        assertNotNull(activation.compactHint());
        assertTrue(activation.compactHint().contains("crawl"));
    }

    @Test
    void buildAndScriptToolsLiveInBuildGroupAndOtherIsNeverDuplicated() {
        for (String id : List.of("read", "build", "build_provenance", "script_manager", "script",
                "gc", "future_uncategorized_tool")) {
            registry.register(namedTool(id));
        }
        DynamicToolManager dtm = registry.getDynamicToolManager();

        List<String> groupNames = dtm.availableGroupNames();
        assertTrue(groupNames.contains("build"));
        assertTrue(groupNames.contains("workflow"));
        assertEquals(1, groupNames.stream().filter("other"::equals).count(),
                "other must appear at most once in availableGroupNames: " + groupNames);

        List<String> buildTools = dtm.activateGroup("build");
        assertTrue(buildTools.containsAll(List.of("build", "build_provenance", "script_manager", "script")),
                "build group must expose enforced build/script tools: " + buildTools);
        assertFalse(dtm.activateGroup("other").contains("build"));
    }

    @Test
    void memoryToolFrontLoadsRecallAndSaveInSchemaDescriptionAndCompactHint() {
        MemoryTool memory = new MemoryTool();
        String desc = memory.description();
        String first200 = desc.substring(0, Math.min(200, desc.length()));
        assertTrue(first200.contains("recall"), "MODERATE 200-char prefix must include recall: " + first200);
        assertTrue(first200.contains("save"), "MODERATE 200-char prefix must include save: " + first200);

        String hint = memory.compactHint();
        assertNotNull(hint);
        assertTrue(hint.length() <= 200, "compactHint must stay within 200 chars: " + hint.length());
        assertTrue(hint.contains("recall") && hint.contains("save"), hint);

        var actionEnum = values(memory.parameterSchema().path("properties").path("action").path("enum"));
        assertFalse(actionEnum.isEmpty(), "memory.action must expose an explicit enum");
        assertEquals("recall", actionEnum.get(0));
        assertEquals("save", actionEnum.get(1));
    }

    @Test
    void rejectsBlankToolIdsBeforeTheyReachProviderRequests() {
        CliTool unnamed = new CliTool() {
            @Override public String id() { return " "; }
            @Override public String description() { return "invalid"; }
            @Override public com.fasterxml.jackson.databind.JsonNode parameterSchema() {
                return om.createObjectNode();
            }
            @Override public String permissionKey() { return "invalid"; }
            @Override public ToolResult execute(
                    com.fasterxml.jackson.databind.JsonNode params, ToolContext context) {
                return null;
            }
        };

        IllegalArgumentException error =
                assertThrows(IllegalArgumentException.class, () -> registry.register(unnamed));
        assertTrue(error.getMessage().contains("must not be blank"));
    }

    @Test
    void testRegisterOverwritesExisting() {
        ExitPlanModeTool tool1 = new ExitPlanModeTool();
        ExitPlanModeTool tool2 = new ExitPlanModeTool();

        registry.register(tool1);
        assertSame(tool1, registry.get("exit_plan_mode"));

        registry.register(tool2);
        assertSame(tool2, registry.get("exit_plan_mode"));
    }

    @Test
    void testAllReturnsUnmodifiable() {
        registry.register(new TodoWriteTool());
        assertThrows(UnsupportedOperationException.class, () -> {
            registry.all().clear();
        });
    }

    @Test
    void sidePanelToolExposesVersionedManagerSnapshot() {
        SidePanelManager manager = new SidePanelManager();
        SidePanelTool tool = new SidePanelTool(manager);
        registry.register(tool);

        assertSame(manager, tool.getSidePanelManager());
        assertSame(tool, registry.get("side_panel"));

        long initialVersion = manager.snapshot().version();
        manager.show("Plan", "line one\nline two");
        SidePanelManager.Snapshot shown = manager.snapshot();
        assertTrue(shown.visible());
        assertEquals("Plan", shown.title());
        assertEquals("line one\nline two", shown.content());
        assertTrue(shown.version() > initialVersion);

        manager.hide();
        SidePanelManager.Snapshot hidden = manager.snapshot();
        assertFalse(hidden.visible());
        assertTrue(hidden.version() > shown.version());
    }

    private CliTool namedTool(String id) {
        return new CliTool() {
            @Override public String id() { return id; }
            @Override public String description() { return "Use " + id + " for its focused capability."; }
            @Override public com.fasterxml.jackson.databind.JsonNode parameterSchema() {
                return om.createObjectNode().put("type", "object");
            }
            @Override public String permissionKey() { return "read"; }
            @Override public ToolResult execute(
                    com.fasterxml.jackson.databind.JsonNode params, ToolContext context) {
                return ToolResult.success(id, "ok");
            }
        };
    }

    private static List<String> directToolNames(ArrayNode definitions) {
        java.util.ArrayList<String> names = new java.util.ArrayList<>();
        definitions.forEach(definition -> names.add(definition.path("name").asText()));
        return names;
    }

    private static List<String> values(com.fasterxml.jackson.databind.JsonNode array) {
        java.util.ArrayList<String> values = new java.util.ArrayList<>();
        array.forEach(value -> values.add(value.asText()));
        return values;
    }
}
