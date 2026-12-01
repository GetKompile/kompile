package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.main.chat.SubagentConfigCommands;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.skill.SkillRegistry;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TemporaryUserHome
class WorkerAgentsMdTest {

    @TempDir
    Path tempDir;

    private Path project;
    private Path module;
    private Path global;

    @BeforeEach
    void projectWithRootModuleAndGlobalInstructions() throws Exception {
        project = tempDir.resolve("project");
        module = Files.createDirectories(project.resolve("module"));
        Files.createDirectories(project.resolve(".git"));
        Files.writeString(project.resolve("AGENTS.md"), "ROOT_RULES");
        Files.writeString(module.resolve("AGENTS.md"), "MODULE_RULES");
        Path home = KompileHome.homeDirectory().toPath();
        Files.createDirectories(home);
        global = home.resolve("AGENTS.md");
        Files.writeString(global, "GLOBAL_KOMPILE_RULES");
    }

    private ProjectChatContext context() {
        return ProjectChatContext.load(module, new SkillRegistry());
    }

    @Test
    void aRuntimeThatLoadsTheProjectsAgentsMdItselfIsSentOnlyKompilesGlobalFile() {
        for (String runtime : List.of(WorkerAgentsMd.AGY, WorkerAgentsMd.OPENCODE)) {
            String prompt = context().renderWorkerSystemPrompt(runtime, WorkerAgentsMd.AUTO);
            assertFalse(prompt.contains("ROOT_RULES"), runtime);
            assertFalse(prompt.contains("MODULE_RULES"), runtime);
            assertTrue(prompt.contains("GLOBAL_KOMPILE_RULES"), runtime);

            var files = context().workerAgentsMd(runtime, WorkerAgentsMd.AUTO);
            assertEquals(List.of(global.toAbsolutePath().normalize()), files.sent(), runtime);
            assertEquals(2, files.runtimeLoaded().size(), runtime);
            // The breakdown names what the runtime loaded, and no longer counts it as sent.
            List<SubagentBreakdown.Section> loaded = context().runtimeLoadedSections(runtime, WorkerAgentsMd.AUTO);
            assertEquals(List.of("ROOT_RULES".length(), "MODULE_RULES".length()),
                    loaded.stream().map(s -> (int) s.chars()).toList(), runtime);
            assertTrue(loaded.get(0).name().contains(WorkerAgentsMd.label(runtime)), runtime);
            assertTrue(context().promptSections(runtime, WorkerAgentsMd.AUTO).stream()
                    .filter(s -> s.name().equals("AGENTS.md"))
                    .allMatch(s -> !s.source().contains(project.resolve("AGENTS.md").toString())), runtime);
        }
    }

    @Test
    void kompilesOwnLoopAndClaudeCodeWithoutAnImportAreSentEveryFile() {
        for (String runtime : List.of(WorkerAgentsMd.PROVIDER, WorkerAgentsMd.CLAUDE_CODE)) {
            String prompt = context().renderWorkerSystemPrompt(runtime, WorkerAgentsMd.AUTO);
            assertTrue(prompt.contains("ROOT_RULES") && prompt.contains("MODULE_RULES")
                    && prompt.contains("GLOBAL_KOMPILE_RULES"), runtime);
            assertTrue(context().runtimeLoadedSections(runtime, WorkerAgentsMd.AUTO).isEmpty(), runtime);
        }
    }

    @Test
    void claudeCodeIsNotSentAFileItsClaudeMdImports() throws Exception {
        Files.writeString(project.resolve("CLAUDE.md"), "# Project\n@AGENTS.md\n");
        String prompt = context().renderWorkerSystemPrompt(WorkerAgentsMd.CLAUDE_CODE, WorkerAgentsMd.AUTO);
        assertFalse(prompt.contains("ROOT_RULES"));
        assertTrue(prompt.contains("MODULE_RULES"));
        // Kompile's own loop does not read CLAUDE.md: it still gets the file.
        assertTrue(context().renderWorkerSystemPrompt(WorkerAgentsMd.PROVIDER, WorkerAgentsMd.AUTO)
                .contains("ROOT_RULES"));
    }

    @Test
    void includeAlwaysSendsAndSkipNeverSends() {
        String included = context().renderWorkerSystemPrompt(WorkerAgentsMd.AGY, WorkerAgentsMd.INCLUDE);
        assertTrue(included.contains("ROOT_RULES") && included.contains("GLOBAL_KOMPILE_RULES"));
        // Sent and still loaded by the runtime: the breakdown shows both.
        assertEquals(2, context().runtimeLoadedSections(WorkerAgentsMd.AGY, WorkerAgentsMd.INCLUDE).size());

        String skipped = context().renderWorkerSystemPrompt(WorkerAgentsMd.PROVIDER, WorkerAgentsMd.SKIP);
        assertFalse(skipped.contains("ROOT_RULES") || skipped.contains("MODULE_RULES")
                || skipped.contains("GLOBAL_KOMPILE_RULES"));
        assertFalse(skipped.contains("# Project Instructions (from AGENTS.md)"));
        assertTrue(context().promptSections(WorkerAgentsMd.PROVIDER, WorkerAgentsMd.SKIP).stream()
                .noneMatch(s -> s.name().equals("AGENTS.md")));
    }

    @Test
    void eachRouteMapsToItsRuntime() {
        assertEquals(WorkerAgentsMd.CLAUDE_CODE, WorkerAgentsMd.runtime(config("anthropic", "native")));
        assertEquals(WorkerAgentsMd.PROVIDER, WorkerAgentsMd.runtime(config("anthropic", "api-key")));
        assertEquals(WorkerAgentsMd.AGY, WorkerAgentsMd.runtime(config("gemini", "oauth")));
        assertEquals(WorkerAgentsMd.OPENCODE, WorkerAgentsMd.runtime(config("opencode", "native")));
        assertEquals(WorkerAgentsMd.PROVIDER, WorkerAgentsMd.runtime(config("deepseek", "api-key")));
        assertEquals(WorkerAgentsMd.PROVIDER, WorkerAgentsMd.runtime(null));
        // The overhead floor and the breakdown key a route by the same runtime name.
        assertEquals("gemini|agy|gemini-3.8-flash-low",
                SubagentOverheadFloor.routeKey(config("gemini", "oauth"), "gemini-3.8-flash-low"));
    }

    private static ChatConfig config(String provider, String authenticationMethod) {
        ChatConfig config = new ChatConfig();
        config.setProvider(provider);
        config.setAuthenticationMethod(authenticationMethod);
        return config;
    }

    @Test
    void theCommandSetsOneRuntimeAndKeepsEveryOtherSetting() throws Exception {
        Path file = tempDir.resolve("subagent-config.json");
        SubagentConfigCommands.command(file, "preload-tools read,grep");
        SubagentConfigCommands.command(file, "agents-md agy skip");
        String status = SubagentConfigCommands.command(file, "agents-md claude include");

        assertEquals(Map.of(WorkerAgentsMd.AGY, WorkerAgentsMd.SKIP, WorkerAgentsMd.CLAUDE_CODE, WorkerAgentsMd.INCLUDE),
                WorkerAgentsMd.configured(file));
        assertTrue(status.contains("agy: skip"), status);
        assertTrue(status.contains("claude-code: include"), status);
        assertTrue(status.contains("opencode: auto — OpenCode loads the project's AGENTS.md itself"), status);

        // Other settings written afterwards keep the modes, and the modes kept the preload.
        SubagentConfigCommands.command(file, "max 3");
        assertEquals(WorkerAgentsMd.SKIP, WorkerAgentsMd.configuredMode(file, WorkerAgentsMd.AGY));
        assertEquals(List.of("read", "grep"), SubagentToolPreload.configuredDefault(file));

        // auto is the default: setting it removes the entry.
        SubagentConfigCommands.command(file, "agents-md agy auto");
        assertEquals(Map.of(WorkerAgentsMd.CLAUDE_CODE, WorkerAgentsMd.INCLUDE), WorkerAgentsMd.configured(file));
        assertEquals(WorkerAgentsMd.AUTO, WorkerAgentsMd.configuredMode(file, WorkerAgentsMd.OPENCODE));

        assertThrows(IllegalArgumentException.class, () -> SubagentConfigCommands.command(file, "agents-md codex skip"));
        assertThrows(IllegalArgumentException.class, () -> SubagentConfigCommands.command(file, "agents-md agy sometimes"));
        assertThrows(IllegalArgumentException.class, () -> SubagentConfigCommands.command(file, "agents-md agy"));
    }

    @Test
    void theBreakdownNamesWhatTheRuntimeLoadedAndKeepsItAcrossSaveAndLoad() throws Exception {
        SubagentBreakdown breakdown = new SubagentBreakdown("worker-agents-md-test");
        breakdown.describe("agy worker", "gemini|agy|gemini-3.8-flash-low", "gemini-3.8-flash-low", List.of("progress"));
        breakdown.addSection("AGENTS.md", global.toString(), 400);
        breakdown.addRuntimeLoaded("AGENTS.md (Antigravity loads it)", project.resolve("AGENTS.md").toString(), 26_800);
        breakdown.save();

        String rendered = SubagentBreakdown.load("worker-agents-md-test").render();
        assertTrue(rendered.contains("Loaded by the runtime itself, not sent by Kompile"), rendered);
        assertTrue(rendered.contains("AGENTS.md (Antigravity loads it)"), rendered);
        assertTrue(rendered.contains("≈6.7k"), rendered);
        // Only what Kompile sent is in its total.
        assertTrue(rendered.matches("(?s).*\\n  total\\s+≈100\\n.*"), rendered);
    }
}
