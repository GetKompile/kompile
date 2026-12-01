/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.config;

import ai.kompile.cli.common.agent.acp.AgyNativeToolGuard;
import ai.kompile.cli.main.chat.PassthroughStreamParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The chat's agy transport against the real {@code agy acp} on agy's own login. Opt-in
 * ({@code -Dkompile.agy.live=true}): it spends a few small turns of the signed-in account.
 * <p>
 * Kompile's tools come from the user-wide {@code ~/.gemini/config/mcp_config.json}, the only
 * MCP config agy reads over ACP. Live chats share that file, so this test never writes it: run
 * it while a Kompile chat has injected its server there.
 */
@EnabledIfSystemProperty(named = "kompile.agy.live", matches = "true")
class AgyAcpLiveTest {

    @TempDir
    Path workspace;

    @Test
    void realTurnsStreamToolsAndTextAndKeepTheConversation() throws Exception {
        Path hello = workspace.resolve("hello.txt").toAbsolutePath();
        Files.writeString(hello, "The secret word is PELICAN-42.\n");
        AgyCliClient client = new AgyCliClient(workspace.toString());
        try {
            List<PassthroughStreamParser.PassthroughEvent> events = new CopyOnWriteArrayList<>();
            String first = client.send(null, "Read the file " + hello + ", then reply with only the secret word.",
                    events::add);
            assertTrue(first.contains("PELICAN-42"), first);
            assertTrue(events.stream().anyMatch(PassthroughStreamParser.ToolUse.class::isInstance), events.toString());
            assertTrue(events.stream().anyMatch(PassthroughStreamParser.ToolComplete.class::isInstance), events.toString());
            // The file was read through Kompile's tools; agy's own file tool never succeeded.
            assertTrue(events.stream().anyMatch(event -> event instanceof PassthroughStreamParser.ToolComplete done
                    && !done.error() && isKompileTool(done.name())), events.toString());
            assertFalse(events.stream().anyMatch(event -> event instanceof PassthroughStreamParser.ToolComplete done
                    && !done.error() && AgyNativeToolGuard.REDIRECTS.containsKey(done.name())), events.toString());
            PassthroughStreamParser.TurnComplete usage = events.stream()
                    .filter(PassthroughStreamParser.TurnComplete.class::isInstance)
                    .map(PassthroughStreamParser.TurnComplete.class::cast).findFirst().orElseThrow();
            assertTrue(usage.inputTokens() > 0 && usage.outputTokens() > 0, usage.toString());
            String session = client.nativeSessionId();
            assertNotNull(session);

            String second = client.send(null, "What secret word did you read? Reply with just the word.", e -> { });
            assertTrue(second.contains("PELICAN-42"), second);
            assertEquals(session, client.nativeSessionId(), "the second turn stays in the same conversation");

            // A restarted server resumes the conversation.
            client.close();
            String third = client.send(null, "Repeat the secret word once more, just the word.", e -> { });
            assertTrue(third.contains("PELICAN-42"), third);
            assertEquals(session, client.nativeSessionId());
        } finally {
            client.close();
        }
    }

    /** agy names a loaded Kompile tool mcp_kompile_<tool> and reaches a lazy one through call_mcp_tool. */
    private static boolean isKompileTool(String name) {
        return name != null && (name.startsWith("mcp_kompile_") || name.equals("call_mcp_tool"));
    }
}
