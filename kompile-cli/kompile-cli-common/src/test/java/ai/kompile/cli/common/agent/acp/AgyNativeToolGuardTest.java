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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
        assertEquals(List.of("read", "bash", "process", "write", "edit", "list", "glob", "grep", "websearch",
                "webfetch"), AgyNativeToolGuard.kompileTools());

        String run = AgyNativeToolGuard.reason("run_command");
        assertTrue(run.startsWith("BLOCKED: agy's run_command is disabled in Kompile"), run);
        assertTrue(run.contains("mcp_kompile_bash") && run.contains("ToolName \"bash\"")
                && run.contains("`process`"), run);
        assertTrue(AgyNativeToolGuard.reason("view_file").contains("mcp_kompile_read"));
        assertNull(AgyNativeToolGuard.reason("ask_question"), "tools Kompile has no counterpart for stay agy's");
        assertNull(AgyNativeToolGuard.reason("call_mcp_tool"), "the way to Kompile's lazy tools stays open");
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
            Path decisionFile = workspace.resolve(".agents").resolve(command.substring(command.indexOf(' ') + 1));
            JsonNode decision = json.readTree(Files.readString(decisionFile));
            assertEquals("deny", decision.path("decision").asText());
            assertEquals(AgyNativeToolGuard.reason(tool), decision.path("reason").asText());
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
}
