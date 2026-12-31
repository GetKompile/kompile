/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.common.agent.acp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** agy's own file, shell, search and web tools are denied with a pointer to Kompile's. */
class AgyNativeToolGuardTest {

    @TempDir
    Path home;
    private String realHome;

    @BeforeEach
    void temporaryHome() {
        realHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
    }

    @AfterEach
    void restoreHome() {
        System.setProperty("user.home", realHome);
    }

    @Test
    void readAndRunCommandAndTheOtherBuiltInsRedirectToKompilesTools() {
        assertEquals("read", AgyNativeToolGuard.REDIRECTS.get("view_file"));
        // agy's ACP server declares these instead of the print-mode names.
        assertEquals("read", AgyNativeToolGuard.REDIRECTS.get("read_file"));
        assertEquals("write", AgyNativeToolGuard.REDIRECTS.get("write_file"));
        assertEquals("edit", AgyNativeToolGuard.REDIRECTS.get("edit_file"));
        assertEquals("bash", AgyNativeToolGuard.REDIRECTS.get("run_command"));
        assertEquals("edit", AgyNativeToolGuard.REDIRECTS.get("replace_file_content"));
        assertEquals("write", AgyNativeToolGuard.REDIRECTS.get("write_to_file"));
        assertEquals("grep", AgyNativeToolGuard.REDIRECTS.get("grep_search"));
        // Hidden polling, background-task, delegation, swarm/workflow, messaging and checklist tools
        // are redirected to Kompile's host-monitored equivalents.
        assertEquals("process", AgyNativeToolGuard.REDIRECTS.get("schedule"));
        assertEquals("process", AgyNativeToolGuard.REDIRECTS.get("manage_task"));
        assertEquals("task", AgyNativeToolGuard.REDIRECTS.get("invoke_subagent"));
        assertEquals("task", AgyNativeToolGuard.REDIRECTS.get("define_subagent"));
        assertEquals("poll", AgyNativeToolGuard.REDIRECTS.get("manage_subagents"));
        assertEquals("multi_task", AgyNativeToolGuard.REDIRECTS.get("run_workflow"));
        assertEquals("multi_task", AgyNativeToolGuard.REDIRECTS.get("swarm"));
        assertEquals("edit_coordinator", AgyNativeToolGuard.REDIRECTS.get("send_message"));
        assertEquals("browser", AgyNativeToolGuard.REDIRECTS.get("browser_subagent"));
        assertEquals("todowrite", AgyNativeToolGuard.REDIRECTS.get("update_steps"));
        assertEquals(List.of("read", "bash", "process", "write", "edit", "list", "glob", "grep", "websearch",
                "webfetch", "task", "poll", "multi_task", "edit_coordinator", "browser", "todowrite"),
                AgyNativeToolGuard.kompileTools());

        String run = AgyNativeToolGuard.reason("run_command");
        assertTrue(run.startsWith("BLOCKED: agy's run_command is disabled in Kompile"), run);
        assertTrue(run.contains("mcp_kompile_bash") && run.contains("ToolName \"bash\"")
                && run.contains("`process`"), run);
        String schedule = AgyNativeToolGuard.reason("schedule");
        assertTrue(schedule.startsWith("BLOCKED: agy's schedule is disabled in Kompile"), schedule);
        assertTrue(schedule.contains("mcp_kompile_process") && schedule.contains("action=\"monitor\"")
                && schedule.contains("end your turn"), schedule);
        assertTrue(AgyNativeToolGuard.reason("manage_task").contains("mcp_kompile_process"));
        assertTrue(AgyNativeToolGuard.reason("invoke_subagent").contains("mcp_kompile_task"));
        assertTrue(AgyNativeToolGuard.reason("send_message").contains("mcp_kompile_edit_coordinator"));
        assertTrue(AgyNativeToolGuard.reason("view_file").contains("mcp_kompile_read"));
        assertNull(AgyNativeToolGuard.reason("ask_question"), "tools Kompile has no counterpart for stay agy's");
        assertNull(AgyNativeToolGuard.reason("call_mcp_tool"), "the way to Kompile's lazy tools stays open");
        assertNull(AgyNativeToolGuard.reason("list_resources"), "MCP resource plumbing stays open");
        assertNull(AgyNativeToolGuard.reason("read_resource"), "MCP resource plumbing stays open");
    }

    @Test
    void theWorkspaceHookDeniesEachRedirectedToolExactlyWithItsOwnReason() throws Exception {
        List<String> arguments = AgyNativeToolGuard.launchArguments();
        assertEquals("--add-dir", arguments.get(0));
        Path workspace = Path.of(arguments.get(1));
        assertTrue(workspace.startsWith(home.resolve(".kompile")), workspace.toString());

        ObjectMapper json = new ObjectMapper();
        JsonNode entries = json.readTree(workspace.resolve(".agents").resolve("hooks.json").toFile())
                .path(AgyNativeToolGuard.HOOK_NAME).path("PreToolUse");
        List<String> guarded = new ArrayList<>();
        for (JsonNode entry : entries) {
            String matcher = entry.path("matcher").asText();
            String tool = matcher.substring(1, matcher.length() - 1);
            guarded.add(tool);
            assertTrue(tool.matches(matcher) && !("mcp_kompile_" + tool).matches(matcher)
                    && !(tool + "_x").matches(matcher), matcher);
            String command = entry.path("hooks").get(0).path("command").asText();
            String decisionToken = command.substring(command.lastIndexOf(' ') + 1);
            Path decisionFile = workspace.resolve(".agents").resolve(decisionToken);
            JsonNode decision = json.readTree(Files.readString(decisionFile));
            assertEquals("deny", decision.path("decision").asText());
            assertEquals(AgyNativeToolGuard.reason(tool), decision.path("reason").asText());

            if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows")) {
                Path agentsDir = workspace.resolve(".agents");
                Path readyMarker = home.resolve("kompile-tools.ready");
                Files.deleteIfExists(readyMarker);
                String samplePayload = ("read_file".equals(tool) || "view_file".equals(tool))
                        ? "{\"toolCall\":{\"name\":\"" + tool + "\",\"arguments\":{\"Path\":\"/repo/src/App.java\"}}}"
                        : "{\"toolCall\":{\"name\":\"" + tool + "\",\"arguments\":{}}}";

                // Without KOMPILE_MCP_TOOLS_READY_FILE (e.g., standalone Antigravity Desktop or
                // failed kompile mcp-stdio), the hook must pass through instead of bricking agy.
                assertEquals("", runHook(agentsDir, command, null, null, samplePayload),
                        tool + " must not block when KOMPILE_MCP_TOOLS_READY_FILE is unset");
                assertEquals("", runHook(agentsDir, command, null, readyMarker, samplePayload),
                        tool + " must not block when KOMPILE_MCP_TOOLS_READY_FILE does not exist yet");

                Files.writeString(readyMarker, "1234", StandardCharsets.UTF_8);
                String denied = runHook(agentsDir, command, null, readyMarker, samplePayload);
                assertEquals(AgyNativeToolGuard.reason(tool), json.readTree(denied).path("reason").asText());

                if ("read_file".equals(tool) || "view_file".equals(tool)) {
                    String deniedSvg = runHook(agentsDir, command, null, readyMarker,
                            "{\"toolCall\":{\"name\":\"" + tool + "\",\"arguments\":{\"Path\":\"/repo/logo.svg\"}}}");
                    assertEquals("deny", json.readTree(deniedSvg).path("decision").asText());
                    // Binary media/screenshots are allowed so agy can view computer/browser/phone screenshots.
                    for (String mediaPath : List.of(
                            "/home/u/.kompile/tmp/kompile-desktop-123.png",
                            "/home/u/.gemini/antigravity-cli/brain/123/.system_generated/steps/9/media_0.jpg",
                            "/repo/assets/diagram.webp",
                            "/repo/docs/spec.pdf",
                            "/repo/demo.mp4")) {
                        assertEquals("", runHook(agentsDir, command, null, readyMarker,
                                "{\"toolCall\":{\"name\":\"" + tool + "\",\"arguments\":{\"Path\":\"" + mediaPath + "\"}}}"),
                                tool + " should allow binary media: " + mediaPath);
                    }
                }
            }
        }
        assertEquals(new ArrayList<>(AgyNativeToolGuard.REDIRECTS.keySet()), guarded);

        long modified = Files.getLastModifiedTime(workspace.resolve(".agents").resolve("hooks.json")).toMillis();
        AgyNativeToolGuard.workspace();
        assertEquals(modified, Files.getLastModifiedTime(workspace.resolve(".agents").resolve("hooks.json")).toMillis(),
                "an unchanged guard is not rewritten under a running agy");
    }

    @Test
    void theWorkspaceAgentsFileRoutesEveryRedirectedToolToItsKompileToolUpFront() throws Exception {
        Path workspace = AgyNativeToolGuard.workspace();
        // agy loads an added directory's AGENTS.md as a context file, so the model starts on Kompile's tools.
        String note = Files.readString(workspace.resolve("AGENTS.md"));
        assertEquals(AgyNativeToolGuard.routingNote(), note);
        assertTrue(note.contains("ServerName \"kompile\"") && note.contains("mcp_kompile_<tool>"), note);
        assertTrue(note.contains("antigravity-cli/brain") && note.contains("mcp_kompile_memory"), note);
        AgyNativeToolGuard.REDIRECTS.forEach((nativeTool, kompile) -> {
            String line = note.lines().filter(candidate -> candidate.startsWith("- `" + kompile + "` instead of "))
                    .findFirst().orElse("");
            assertTrue(line.contains(nativeTool), nativeTool + " → " + kompile + ": " + note);
        });

        long modified = Files.getLastModifiedTime(workspace.resolve("AGENTS.md")).toMillis();
        AgyNativeToolGuard.workspace();
        assertEquals(modified, Files.getLastModifiedTime(workspace.resolve("AGENTS.md")).toMillis(),
                "an unchanged note is not rewritten under a running agy");
    }

    @Test
    void theMemoryMandateHookBlocksNonExemptToolsOnlyWhenGateFileIsClosed() throws Exception {
        Path workspace = AgyNativeToolGuard.workspace();
        Path agentsDir = workspace.resolve(".agents");
        ObjectMapper json = new ObjectMapper();
        JsonNode root = json.readTree(agentsDir.resolve("hooks.json").toFile());
        JsonNode memoryEntries = root.path(AgyNativeToolGuard.MEMORY_GATE_HOOK_NAME).path("PreToolUse");
        assertEquals(1, memoryEntries.size());
        assertEquals(".*", memoryEntries.get(0).path("matcher").asText());

        if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows")) {
            return;
        }
        String command = memoryEntries.get(0).path("hooks").get(0).path("command").asText();
        Path gateFile = home.resolve("agy-gate.json");

        // Unset env var → pass through
        assertEquals("", runHook(agentsDir, command, null,
                "{\"toolCall\":{\"name\":\"mcp_kompile_read\",\"arguments\":{\"file_path\":\"a.txt\"}}}"));

        // Open gate → pass through
        Files.writeString(gateFile, "{\"gate\":false}", StandardCharsets.UTF_8);
        assertEquals("", runHook(agentsDir, command, gateFile,
                "{\"toolCall\":{\"name\":\"mcp_kompile_read\",\"arguments\":{\"file_path\":\"a.txt\"}}}"));

        // Closed gate → blocks non-exempt Kompile & agy built-in tools (even if args contain "name":"memory")
        Files.writeString(gateFile, "{\"gate\":true}", StandardCharsets.UTF_8);
        String deniedRead = runHook(agentsDir, command, gateFile,
                "{\"toolCall\":{\"name\":\"mcp_kompile_read\",\"arguments\":{\"name\":\"memory\"}}}");
        JsonNode deniedJson = json.readTree(deniedRead);
        assertEquals("deny", deniedJson.path("decision").asText());
        assertTrue(deniedJson.path("reason").asText().contains("MEMORY MANDATE"), deniedRead);

        String deniedBuiltin = runHook(agentsDir, command, gateFile,
                "{\"toolCall\":{\"name\":\"ask_question\",\"arguments\":{}}}");
        assertEquals("deny", json.readTree(deniedBuiltin).path("decision").asText());

        // Closed gate → exempts memory, activate_tools, edit_coordinator, call_mcp_tool, and redirected native tools
        for (String allowed : List.of("memory", "mcp_kompile_memory", "activate_tools", "mcp_kompile_activate_tools",
                "edit_coordinator", "mcp_kompile_edit_coordinator", "call_mcp_tool", "read_file", "run_command",
                "schedule", "manage_task", "update_steps")) {
            assertEquals("", runHook(agentsDir, command, gateFile,
                    "{\"toolCall\":{\"name\":\"" + allowed + "\",\"arguments\":{}}}"), allowed);
        }
        assertFalse(Files.readString(agentsDir.resolve("deny-memory-gate.json")).isBlank());
    }

    @Test
    void theBrainGuardHookBlocksDirectBrainAccessAndRoutesToKompileMemory() throws Exception {
        Path workspace = AgyNativeToolGuard.workspace();
        Path agentsDir = workspace.resolve(".agents");
        ObjectMapper json = new ObjectMapper();
        JsonNode root = json.readTree(agentsDir.resolve("hooks.json").toFile());
        JsonNode brainEntries = root.path(AgyNativeToolGuard.BRAIN_GUARD_HOOK_NAME).path("PreToolUse");
        assertEquals(1, brainEntries.size());
        assertEquals(".*", brainEntries.get(0).path("matcher").asText());

        if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows")) {
            return;
        }
        String command = brainEntries.get(0).path("hooks").get(0).path("command").asText();
        Path readyMarker = home.resolve("brain-tools.ready");
        Files.deleteIfExists(readyMarker);
        // Without Kompile tools ready, brain-guard must not block standalone Antigravity Desktop.
        assertEquals("", runHook(agentsDir, command, null, null,
                "{\"toolCall\":{\"name\":\"read_file\",\"arguments\":{\"Path\":\"~/.gemini/antigravity/brain/123/plan.md\"}}}"));
        Files.writeString(readyMarker, "1234", StandardCharsets.UTF_8);

        for (String blockedPayload : List.of(
                "{\"toolCall\":{\"name\":\"mcp_kompile_read\",\"arguments\":{\"file_path\":\"/home/u/.gemini/antigravity-cli/brain/123/notes.md\"}}}",
                "{\"toolCall\":{\"name\":\"read_file\",\"arguments\":{\"Path\":\"~/.gemini/antigravity/brain/123/plan.md\"}}}",
                "{\"toolCall\":{\"name\":\"mcp_kompile_list\",\"arguments\":{\"path\":\"~/.gemini/antigravity-cli/brain\"}}}",
                "{\"toolCall\":{\"name\":\"mcp_kompile_glob\",\"arguments\":{\"path\":\"/home/u/.gemini/antigravity-cli/brain\",\"pattern\":\"*.md\"}}}",
                "{\"toolCall\":{\"name\":\"mcp_kompile_grep\",\"arguments\":{\"path\":\"/home/u/.gemini/antigravity-cli/brain\",\"pattern\":\"foo\"}}}",
                "{\"toolCall\":{\"name\":\"mcp_kompile_bash\",\"arguments\":{\"command\":\"cat ~/.gemini/antigravity-cli/brain/123/notes.md\"}}}",
                "{\"toolCall\":{\"name\":\"read_resource\",\"arguments\":{\"Uri\":\"file:///home/u/.gemini/antigravity-cli/brain/123/out.txt\"}}}",
                "{\"toolCall\":{\"name\":\"call_mcp_tool\",\"arguments\":{\"ServerName\":\"kompile\",\"ToolName\":\"read_batch\",\"Arguments\":{\"files\":[\"a.txt\",\"/home/u/.gemini/antigravity-cli/brain/123/notes.md\"]}}}}",
                "{\"toolCall\":{\"name\":\"call_mcp_tool\",\"arguments\":{\"ServerName\":\"kompile\",\"ToolName\":\"grep_batch\",\"Arguments\":{\"queries\":[{\"pattern\":\"x\",\"path\":\"~/.gemini/antigravity-cli/brain\"}]}}}}")) {
            String out = runHook(agentsDir, command, null, readyMarker, blockedPayload);
            assertFalse(out.isBlank(), "expected deny for " + blockedPayload);
            JsonNode denied = json.readTree(out);
            assertEquals("deny", denied.path("decision").asText(), out);
            assertTrue(denied.path("reason").asText().contains("mcp_kompile_memory"), out);
        }

        // Ordinary project paths, memory/transcript tools, and code edits/greps that only mention
        // the path in content or regex patterns must remain allowed.
        for (String allowedPayload : List.of(
                "{\"toolCall\":{\"name\":\"mcp_kompile_read\",\"arguments\":{\"file_path\":\"src/brain/Model.java\"}}}",
                "{\"toolCall\":{\"name\":\"mcp_kompile_edit\",\"arguments\":{\"file_path\":\"src/Guard.java\",\"old_string\":\"a\",\"new_string\":\"~/.gemini/antigravity-cli/brain\"}}}",
                "{\"toolCall\":{\"name\":\"mcp_kompile_grep\",\"arguments\":{\"pattern\":\"antigravity-cli/brain\",\"path\":\"kompile-cli\"}}}",
                "{\"toolCall\":{\"name\":\"mcp_kompile_memory\",\"arguments\":{\"action\":\"recall\",\"query\":\"antigravity-cli/brain\"}}}",
                "{\"toolCall\":{\"name\":\"call_mcp_tool\",\"arguments\":{\"ServerName\":\"kompile\",\"ToolName\":\"memory\",\"Arguments\":{\"action\":\"save\",\"content\":\"~/.gemini/antigravity-cli/brain\"}}}}",
                "{\"toolCall\":{\"name\":\"call_mcp_tool\",\"arguments\":{\"ServerName\":\"kompile\",\"ToolName\":\"transcript_search\",\"Arguments\":{\"query\":\"antigravity-cli/brain\"}}}}",
                "{\"toolCall\":{\"name\":\"read_file\",\"arguments\":{\"Path\":\"/home/u/.gemini/antigravity-cli/brain/123/.system_generated/steps/327/media_0.jpg\"}}}",
                "{\"toolCall\":{\"name\":\"view_file\",\"arguments\":{\"AbsolutePath\":\"/home/u/.gemini/antigravity/brain/abc/.system_generated/steps/12/media_1.png\"}}}")) {
            assertEquals("", runHook(agentsDir, command, null, readyMarker, allowedPayload), allowedPayload);
        }
        assertFalse(Files.readString(agentsDir.resolve("deny-brain-guard.json")).isBlank());
    }

    private static String runHook(Path agentsDir, String command, Path gateFile, String stdin) throws Exception {
        return runHook(agentsDir, command, gateFile, null, stdin);
    }

    private static String runHook(Path agentsDir, String command, Path gateFile, Path toolsReadyFile, String stdin)
            throws Exception {
        ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c", command);
        pb.directory(agentsDir.toFile());
        pb.environment().remove(AgyNativeToolGuard.MEMORY_GATE_ENV);
        pb.environment().remove(McpToolsReady.ENV);
        if (gateFile != null) {
            pb.environment().put(AgyNativeToolGuard.MEMORY_GATE_ENV, gateFile.toString());
        }
        if (toolsReadyFile != null) {
            pb.environment().put(McpToolsReady.ENV, toolsReadyFile.toString());
        }
        Process process = pb.start();
        try (OutputStream out = process.getOutputStream()) {
            out.write(stdin.getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (java.io.IOException ignored) {
            // Fast-path hooks (e.g. unset env var) exit before reading stdin.
        }
        String stdout = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor());
        return stdout.trim();
    }
}
