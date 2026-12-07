/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.config;

import ai.kompile.cli.common.agent.acp.AgyAcpSession;
import ai.kompile.core.llm.ModelContextWindows;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies zero-prompt ACP context window probing for the Antigravity ({@code agy}) / Gemini
 * route, cache integration in {@link ModelDiscoveryHttp} / {@link ModelContextResolver}, and live
 * {@code usage_update} propagation in {@link DirectLlmClient}.
 */
class AgyContextWindowProbeTest {

    @TempDir
    Path tempDir;

    @AfterEach
    void resetCaches() {
        AgyContextWindowProbe.setTestProber(null);
        ModelDiscoveryHttp.clearCache();
    }

    @Test
    void probeReadsExactWindowsAcrossModelFamiliesWithoutSendingAnyPrompt() throws Exception {
        Path log = tempDir.resolve("probe-acp.log");
        Path fakeAgy = writeProbeFakeAgy(tempDir);

        AgyContextWindowProbe.ProbeResult result = AgyContextWindowProbe.probe(
                new ChatConfig.AgyLogin("studio", "AIza-probe-key"),
                fakeAgy.toString(),
                tempDir,
                Map.of(
                        "FAKE_PROBE_LOG", log.toString(),
                        "DISPLAY", ":0",
                        "WAYLAND_DISPLAY", "wayland-0",
                        "BROWSER", "/usr/bin/firefox"));

        assertTrue(result.isUsable(), "probe should return offered models: " + result.problem());
        Map<String, LiveModelDiscovery.Model> byId = new java.util.LinkedHashMap<>();
        for (LiveModelDiscovery.Model model : result.models()) {
            byId.put(model.id(), model);
        }

        assertEquals(1_048_576, byId.get("gemini-4-neon-high").contextWindow());
        assertEquals(1_048_576, byId.get("gemini-4-neon-low").contextWindow());
        assertEquals(1_048_576, byId.get("gemini-4-carbon-high").contextWindow(),
                "unchanged size after family switch must retain current window");
        assertEquals(1_000_000, byId.get("claude-opus-5-5-high").contextWindow());
        assertEquals(1_000_000, byId.get("claude-opus-5-5-low").contextWindow());
        assertEquals(262_144, byId.get("standalone-preview").contextWindow(),
                "availableModel outside configOptions must be probed directly");

        List<String> lines = Files.readAllLines(log);
        assertFalse(lines.stream().anyMatch(l -> l.contains("METHOD session/prompt")),
                "context window probe must never send a prompt: " + lines);
        assertTrue(lines.stream().anyMatch(l -> l.equals("ENV CI=true")),
                "probe must set CI=true: " + lines);
        assertTrue(lines.stream().anyMatch(l -> l.equals("ENV GEMINI_API_KEY=AIza-probe-key")),
                "probe must apply the selected AgyLogin key: " + lines);
        assertTrue(lines.stream().anyMatch(l -> l.equals("ENV GUI_VARS=||")),
                "probe must strip GUI browser-launch vars: " + lines);
    }

    @Test
    void refreshContextMetadataAndResolverConsumeProbedAgyWindows() {
        AtomicInteger probeCalls = new AtomicInteger();
        AgyContextWindowProbe.setTestProber(login -> {
            probeCalls.incrementAndGet();
            return new AgyContextWindowProbe.ProbeResult(List.of(
                    new LiveModelDiscovery.Model("gemini-4-neon-high",
                            List.of("gemini-4-neon-high"),
                            Map.of("gemini-4-neon-high", "Gemini 4 Neon (High)"),
                            "", false, "", 1_048_576, 0),
                    new LiveModelDiscovery.Model("gemini-4-neon-low",
                            List.of("gemini-4-neon-low"),
                            Map.of("gemini-4-neon-low", "Gemini 4 Neon (Low)"),
                            "", false, "", 1_048_576, 0),
                    new LiveModelDiscovery.Model("claude-opus-5-5-high",
                            List.of("claude-opus-5-5-high"),
                            Map.of("claude-opus-5-5-high", "Claude Opus 5.5 (High)"),
                            "", false, "", 1_000_000, 0)), null);
        });

        ChatConfig config = new ChatConfig("gemini", null, "gemini-4-neon-high", null);
        config.setAuthenticationMethod("native");
        ModelContextResolver resolver = new ModelContextResolver(uri -> {
            throw new AssertionError("Unexpected HTTP probe: " + uri);
        });

        // Before probing: unknown model falls back to default and is marked provisional.
        assertEquals(ModelContextWindows.DEFAULT_CONTEXT_WINDOW, resolver.resolveContextWindow(config, null));
        assertTrue(resolver.isContextWindowProvisional(config, null));

        // After refreshContextMetadata: probed agy windows resolve non-provisionally.
        ModelDiscoveryHttp.refreshContextMetadata(config);
        assertEquals(1, probeCalls.get());
        assertEquals(1_048_576, resolver.resolveContextWindow(config, null));
        assertFalse(resolver.isContextWindowProvisional(config, null));

        // Second refresh within cache TTL reuses the cached probe without re-spawning agy.
        ModelDiscoveryHttp.refreshContextMetadata(config);
        assertEquals(1, probeCalls.get(), "fresh cache should avoid redundant agy acp probes");

        // Bare family id also resolves when all cached variants agree.
        assertEquals(1_048_576, resolver.resolveContextWindow(config, "gemini-4-neon"));
        assertFalse(resolver.isContextWindowProvisional(config, "gemini-4-neon"));

        // Switching to another probed model resolves its distinct window immediately.
        assertEquals(1_000_000, resolver.resolveContextWindow(config, "claude-opus-5-5-high"));
        assertFalse(resolver.isContextWindowProvisional(config, "claude-opus-5-5-high"));

        // Explicit user override still outranks probed metadata.
        config.setContextWindowTokens(500_000);
        assertEquals(500_000, resolver.resolveContextWindow(config, null));
        assertFalse(resolver.isContextWindowProvisional(config, null));
    }

    @Test
    void directLlmClientSurfacesLiveAgyUsageUpdateToLimitsAndContextUsage() {
        ChatConfig config = new ChatConfig("gemini", null, "gemini-4-neon-high", null);
        config.setAuthenticationMethod("native");
        DirectLlmClient client = new DirectLlmClient(config, new ObjectMapper(), tempDir);
        AtomicInteger reportedWindow = new AtomicInteger();
        AtomicLong reportedUsed = new AtomicLong();
        client.setProviderActivityListener(new ProviderActivityListener() {
            @Override
            public void onToolStart(String callId, String name, String input) {
            }

            @Override
            public void onToolComplete(String callId, String name, String output, int exitCode, boolean error) {
            }

            @Override
            public void onModelLimits(int contextWindow, int maxOutputTokens) {
                reportedWindow.set(contextWindow);
            }

            @Override
            public void onContextUsage(long inputTokens) {
                reportedUsed.set(inputTokens);
            }
        });

        DirectLlmClient.StreamResult result = new DirectLlmClient.StreamResult();
        client.onAgyContextUsage("gemini-4-neon-high", result,
                new AgyAcpSession.ContextUsage(42_500L, 1_048_576L));

        assertEquals(1_048_576, reportedWindow.get());
        assertEquals(42_500L, reportedUsed.get());
        assertEquals(42_500L, result.lastRequestInputTokens);
        ModelContextResolver.ModelLimits limits = client.agyReportedLimits(null);
        assertNotNull(limits);
        assertEquals(1_048_576, limits.contextWindow());
        assertEquals(limits, client.reportedNativeLimits(null));

        ModelContextResolver resolver = new ModelContextResolver(uri -> {
            throw new AssertionError("Unexpected HTTP probe: " + uri);
        });
        assertEquals(1_048_576, client.contextBudgetLimits(resolver, null).contextWindow());
    }

    @Test
    @EnabledIfSystemProperty(named = "kompile.test.liveAgyProbe", matches = "true")
    void liveAgyContextWindowProbePopulatesResolverFromRealAgyAcp() {
        ChatConfig config = new ChatConfig("gemini", null, "gemini-4-neon-high", null);
        config.setAuthenticationMethod("native");
        ModelDiscovery.Result discovery = ModelDiscoveryHttp.discoverAgyCliResult(config);
        assertTrue(discovery.isUsable(), "live agy probe failed: " + discovery.message());
        assertFalse(discovery.models().isEmpty());
        for (LiveModelDiscovery.Model model : discovery.models()) {
            assertTrue(model.contextWindow() > 0,
                    "live probed model " + model.id() + " missing contextWindow: " + model);
        }
        ModelContextResolver resolver = new ModelContextResolver(uri -> {
            throw new AssertionError("Unexpected HTTP probe: " + uri);
        });
        LiveModelDiscovery.Model first = discovery.models().get(0);
        assertEquals(first.contextWindow(), resolver.resolveContextWindow(config, first.id()));
        assertFalse(resolver.isContextWindowProvisional(config, first.id()));
    }

    private static Path writeProbeFakeAgy(Path dir) throws IOException {
        Path script = dir.resolve("fake-agy-probe");
        String content = """
                #!/usr/bin/env bash
                log="$FAKE_PROBE_LOG"
                echo "ENV CI=$CI" >> "$log"
                echo "ENV GEMINI_API_KEY=$GEMINI_API_KEY" >> "$log"
                echo "ENV GUI_VARS=${DISPLAY}|${WAYLAND_DISPLAY}|${BROWSER}" >> "$log"
                up() { echo '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"'"$1"'","update":'"$2"'}}'; }
                current_size=1048576
                while IFS= read -r line; do
                  id=""; method=""; sid=""
                  [[ $line =~ \\"id\\":([0-9]+) ]] && id="${BASH_REMATCH[1]}"
                  [[ $line =~ \\"method\\":\\"([^\\"]+)\\" ]] && method="${BASH_REMATCH[1]}"
                  [[ $line =~ \\"sessionId\\":\\"([^\\"]+)\\" ]] && sid="${BASH_REMATCH[1]}"
                  if [[ -z $method ]]; then continue; fi
                  echo "METHOD $method" >> "$log"
                  case "$method" in
                    initialize)
                      echo '{"jsonrpc":"2.0","id":'"$id"',"result":{"protocolVersion":1,"agentInfo":{"name":"Fake Agy Probe","version":"1.5.23"},"agentCapabilities":{},"authMethods":[{"id":"oauth-personal"},{"id":"gemini-api-key"}]}}' ;;
                    authenticate)
                      echo '{"jsonrpc":"2.0","id":'"$id"',"result":{}}' ;;
                    session/new)
                      echo '{"jsonrpc":"2.0","id":'"$id"',"result":{"sessionId":"P1","models":{"currentModelId":"gemini-4-neon-high","availableModels":[{"modelId":"gemini-4-neon-high","name":"Gemini 4 Neon (High)"},{"modelId":"gemini-4-neon-low","name":"Gemini 4 Neon (Low)"},{"modelId":"gemini-4-carbon-high","name":"Gemini 4 Carbon (High)"},{"modelId":"claude-opus-5-5-high","name":"Claude Opus 5.5 (High)"},{"modelId":"claude-opus-5-5-low","name":"Claude Opus 5.5 (Low)"},{"modelId":"standalone-preview","name":"Standalone Preview"}]},"configOptions":[{"id":"model","currentValue":"gemini-4-neon","options":[{"value":"gemini-4-neon","name":"Gemini 4 Neon"},{"value":"gemini-4-carbon","name":"Gemini 4 Carbon"},{"value":"claude-opus-5-5","name":"Claude Opus 5.5"}]}]}}'
                      up "P1" '{"sessionUpdate":"available_commands_update","availableCommands":[]}'
                      up "P1" '{"sessionUpdate":"usage_update","used":0,"size":1048576}' ;;
                    session/set_config_option)
                      val=""
                      [[ $line =~ \\"value\\":\\"([^\\"]+)\\" ]] && val="${BASH_REMATCH[1]}"
                      echo '{"jsonrpc":"2.0","id":'"$id"',"result":{"configOptions":[{"id":"model","currentValue":"'"$val"'"}]}}'
                      up "$sid" '{"sessionUpdate":"config_option_update","configOptions":[]}'
                      up "$sid" '{"sessionUpdate":"available_commands_update","availableCommands":[]}'
                      new_size=$current_size
                      case "$val" in
                        gemini-4-*) new_size=1048576 ;;
                        claude-opus-5-5*) new_size=1000000 ;;
                        standalone-preview) new_size=262144 ;;
                      esac
                      if [[ $new_size -ne $current_size ]]; then
                        current_size=$new_size
                        up "$sid" '{"sessionUpdate":"usage_update","used":0,"size":'"$current_size"'}'
                      fi ;;
                    *)
                      if [[ -n $id ]]; then echo '{"jsonrpc":"2.0","id":'"$id"',"error":{"code":-32601,"message":"unsupported"}}'; fi ;;
                  esac
                done
                """;
        Files.writeString(script, content);
        if (!script.toFile().setExecutable(true)) {
            throw new IOException("Could not mark " + script + " executable");
        }
        return script;
    }
}
