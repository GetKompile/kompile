package ai.kompile.cli.main.chat;

import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.config.ModelContextResolver;
import ai.kompile.cli.main.chat.config.ModelDiscoveryHttp;
import ai.kompile.cli.main.chat.config.ProviderCompactionCapabilities;
import ai.kompile.cli.main.chat.harness.HarnessConfig;
import ai.kompile.cli.main.chat.mcp.McpBundleToolLoader;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import ai.kompile.cli.main.chat.tools.ToolRegistryFactory;
import org.jline.terminal.Size;
import org.jline.terminal.impl.LineDisciplineTerminal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * Regression tests for CLI {@code /clear} performance bottlenecks:
 * <ul>
 *   <li>{@code ChatRepl.initializeInteractive} must not block on slow provider metadata discovery.</li>
 *   <li>{@code ChatRepl.finishInteractive} on {@code /clear} must tear down slow vendor clients
 *       asynchronously without blocking the fresh prompt, while still running cleanup to completion.</li>
 *   <li>Normal exit ({@code /quit}) must still close {@code DirectLlmClient} synchronously.</li>
 *   <li>{@code ModelDiscoveryHttp.needsContextMetadataRefresh} skips routes that do not need discovery.</li>
 * </ul>
 */
class ChatClearPerformanceTest {

    @AfterEach
    void restoreRefresher() {
        ChatRepl.contextMetadataRefresher = ModelDiscoveryHttp::refreshContextMetadata;
    }

    @Test
    void clearDoesNotBlockOnSlowDirectClientCloseOrSlowMetadataDiscovery(@TempDir Path tempDir) throws Exception {
        Path work = tempDir.resolve("work");
        Path fakeHome = tempDir.resolve("home");
        Path fakeData = fakeHome.resolve(".kompile");
        Files.createDirectories(work);
        Files.createDirectories(fakeData);

        String prevHome = System.getProperty("user.home");
        String prevData = System.getProperty("kompile.data.dir");
        System.setProperty("user.home", fakeHome.toString());
        System.setProperty("kompile.data.dir", fakeData.toString());

        HarnessConfig disabled = new HarnessConfig();
        disabled.setEnabled(false);
        disabled.setJudgeEnabled(false);
        disabled.setJudgeGlobalEnabled(false);
        disabled.setPersistCrossSession(false);

        CountDownLatch slowCloseStarted = new CountDownLatch(1);
        CountDownLatch releaseSlowClose = new CountDownLatch(1);
        AtomicBoolean slowCloseFinished = new AtomicBoolean();
        CountDownLatch slowMetadataStarted = new CountDownLatch(1);
        CountDownLatch releaseSlowMetadata = new CountDownLatch(1);
        AtomicInteger clientIndex = new AtomicInteger();

        McpBundleToolLoader firstMcp = mock(McpBundleToolLoader.class);
        McpBundleToolLoader secondMcp = mock(McpBundleToolLoader.class);
        when(firstMcp.dashboardConfig()).thenReturn(Optional.empty());
        when(secondMcp.dashboardConfig()).thenReturn(Optional.empty());

        ChatRepl.contextMetadataRefresher = cfg -> {
            slowMetadataStarted.countDown();
            try {
                releaseSlowMetadata.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };

        try (MockedStatic<HarnessConfig> harness = mockStatic(HarnessConfig.class);
             MockedStatic<ToolRegistryFactory> tools = mockStatic(ToolRegistryFactory.class);
             MockedStatic<McpBundleToolLoader> mcp = mockStatic(McpBundleToolLoader.class);
             MockedConstruction<DirectLlmClient> clients = mockConstruction(DirectLlmClient.class,
                     (client, context) -> {
                         int idx = clientIndex.getAndIncrement();
                         when(client.compactionCapabilities(nullable(String.class)))
                                 .thenReturn(ProviderCompactionCapabilities.generic());
                         when(client.contextBudgetLimits(any(), nullable(String.class)))
                                 .thenReturn(new ModelContextResolver.ModelLimits(200_000, 8_192));
                         if (idx == 0) {
                             doAnswer(inv -> {
                                 slowCloseStarted.countDown();
                                 releaseSlowClose.await(5, TimeUnit.SECONDS);
                                 slowCloseFinished.set(true);
                                 return null;
                             }).when(client).close();
                         }
                     });
             var term1 = new LineDisciplineTerminal("clear-1", "xterm", new ByteArrayOutputStream(), StandardCharsets.UTF_8);
             var term2 = new LineDisciplineTerminal("clear-2", "xterm", new ByteArrayOutputStream(), StandardCharsets.UTF_8)) {
            term1.setSize(new Size(100, 30));
            term2.setSize(new Size(100, 30));

            harness.when(HarnessConfig::load).thenReturn(disabled);
            harness.when(() -> HarnessConfig.load(any())).thenReturn(disabled);
            tools.when(() -> ToolRegistryFactory.create(any(), anyString(), any(), any(),
                            any(), any(), any(), any(), isNull(), any(), any()))
                    .thenAnswer(inv -> new ToolRegistry(inv.getArgument(0)));
            mcp.when(() -> McpBundleToolLoader.loadInteractive(eq(work), any(), anyString()))
                    .thenReturn(firstMcp, secondMcp);

            ChatConfig cfg = new ChatConfig("gemini", null, "gemini-4-neon-high", null);
            cfg.setAuthenticationMethod("native");

            ChatRepl repl1 = new ChatRepl(null, null, UUID.randomUUID().toString(), false, "coder", false, cfg, work);
            long init1Start = System.nanoTime();
            repl1.initializeInteractive(term1);
            long init1Ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - init1Start);
            assertTrue(init1Ms < 2_000, "initializeInteractive must not wait on slow discovery (took " + init1Ms + " ms)");
            assertTrue(slowMetadataStarted.await(2, TimeUnit.SECONDS), "background discovery should start asynchronously");

            // Simulate /clear while both directClient.close() and metadata discovery would block for 5s each.
            long clearStart = System.nanoTime();
            repl1.requestNewConversation();
            repl1.finishInteractive(true, null);
            repl1.close();

            ChatRepl repl2 = new ChatRepl(null, null, UUID.randomUUID().toString(), false, "coder", false,
                    repl1.getChatConfig().copy(), work);
            repl2.initializeInteractive(term2);
            long clearMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - clearStart);

            assertTrue(clearMs < 2_000, "/clear must not block on slow vendor client close or metadata refresh (took " + clearMs + " ms)");
            assertTrue(slowCloseStarted.await(2, TimeUnit.SECONDS), "old directClient.close() must still execute asynchronously");

            // Release latches and verify background teardown actually completes cleanly.
            releaseSlowClose.countDown();
            releaseSlowMetadata.countDown();
            ChatRepl.drainPendingClearTeardowns(5_000L);
            assertTrue(slowCloseFinished.get(), "async /clear directClient teardown must finish cleanly");

            repl2.finishInteractive(true, null);
            repl2.close();
        } finally {
            releaseSlowClose.countDown();
            releaseSlowMetadata.countDown();
            if (prevHome != null) System.setProperty("user.home", prevHome);
            if (prevData == null) System.clearProperty("kompile.data.dir");
            else System.setProperty("kompile.data.dir", prevData);
        }
    }

    @Test
    void normalExitStillClosesDirectClientSynchronously(@TempDir Path tempDir) throws Exception {
        Path work = tempDir.resolve("work");
        Path fakeHome = tempDir.resolve("home");
        Path fakeData = fakeHome.resolve(".kompile");
        Files.createDirectories(work);
        Files.createDirectories(fakeData);

        String prevHome = System.getProperty("user.home");
        String prevData = System.getProperty("kompile.data.dir");
        System.setProperty("user.home", fakeHome.toString());
        System.setProperty("kompile.data.dir", fakeData.toString());

        HarnessConfig disabled = new HarnessConfig();
        disabled.setEnabled(false);
        disabled.setJudgeEnabled(false);
        disabled.setJudgeGlobalEnabled(false);
        disabled.setPersistCrossSession(false);

        AtomicBoolean closedSynchronously = new AtomicBoolean();
        McpBundleToolLoader bundle = mock(McpBundleToolLoader.class);
        when(bundle.dashboardConfig()).thenReturn(Optional.empty());
        ChatRepl.contextMetadataRefresher = cfg -> { };

        try (MockedStatic<HarnessConfig> harness = mockStatic(HarnessConfig.class);
             MockedStatic<ToolRegistryFactory> tools = mockStatic(ToolRegistryFactory.class);
             MockedStatic<McpBundleToolLoader> mcp = mockStatic(McpBundleToolLoader.class);
             MockedConstruction<DirectLlmClient> clients = mockConstruction(DirectLlmClient.class,
                     (client, context) -> {
                         when(client.compactionCapabilities(nullable(String.class)))
                                 .thenReturn(ProviderCompactionCapabilities.generic());
                         when(client.contextBudgetLimits(any(), nullable(String.class)))
                                 .thenReturn(new ModelContextResolver.ModelLimits(200_000, 8_192));
                         doAnswer(inv -> {
                             closedSynchronously.set(true);
                             return null;
                         }).when(client).close();
                     });
             var term = new LineDisciplineTerminal("quit-1", "xterm", new ByteArrayOutputStream(), StandardCharsets.UTF_8)) {
            term.setSize(new Size(100, 30));
            harness.when(HarnessConfig::load).thenReturn(disabled);
            harness.when(() -> HarnessConfig.load(any())).thenReturn(disabled);
            tools.when(() -> ToolRegistryFactory.create(any(), anyString(), any(), any(),
                            any(), any(), any(), any(), isNull(), any(), any()))
                    .thenAnswer(inv -> new ToolRegistry(inv.getArgument(0)));
            mcp.when(() -> McpBundleToolLoader.loadInteractive(eq(work), any(), anyString())).thenReturn(bundle);

            ChatConfig cfg = new ChatConfig("openai", "sk-test", "gpt-5.4", null);
            ChatRepl repl = new ChatRepl(null, null, UUID.randomUUID().toString(), false, "coder", false, cfg, work);
            repl.initializeInteractive(term);
            // Normal exit (no requestNewConversation) must close directClient synchronously.
            repl.finishInteractive(true, null);
            assertTrue(closedSynchronously.get(), "normal exit must close directClient synchronously");
            repl.close();
        } finally {
            if (prevHome != null) System.setProperty("user.home", prevHome);
            if (prevData == null) System.clearProperty("kompile.data.dir");
            else System.setProperty("kompile.data.dir", prevData);
        }
    }

    @Test
    void needsContextMetadataRefreshSkipsNonDiscoveryRoutes() {
        assertFalse(ModelDiscoveryHttp.needsContextMetadataRefresh(null));

        ChatConfig claudeNative = new ChatConfig("anthropic", null, "claude-sonnet-4-6", null);
        claudeNative.setAuthenticationMethod("native");
        assertFalse(ModelDiscoveryHttp.needsContextMetadataRefresh(claudeNative));

        ChatConfig local = new ChatConfig("kompile-local", null, "qwen", null);
        assertFalse(ModelDiscoveryHttp.needsContextMetadataRefresh(local));

        ChatConfig explicitLimits = new ChatConfig("openai", "sk-test", "gpt-5.4", null);
        explicitLimits.setContextWindowTokens(128_000);
        explicitLimits.setMaxOutputTokens(16_384);
        assertFalse(ModelDiscoveryHttp.needsContextMetadataRefresh(explicitLimits));

        ChatConfig agyDefault = new ChatConfig("gemini", null, "gemini-4-neon-high", null);
        agyDefault.setAuthenticationMethod("native");
        assertTrue(ModelDiscoveryHttp.needsContextMetadataRefresh(agyDefault));

        ChatConfig agyExplicit = new ChatConfig("gemini", null, "gemini-4-neon-high", null);
        agyExplicit.setAuthenticationMethod("native");
        agyExplicit.setContextWindowTokens(1_048_576);
        assertFalse(ModelDiscoveryHttp.needsContextMetadataRefresh(agyExplicit));

        ChatConfig opencode = new ChatConfig("opencode", null, "anthropic/claude-sonnet-4-5", null);
        opencode.setAuthenticationMethod("none");
        assertTrue(ModelDiscoveryHttp.needsContextMetadataRefresh(opencode));
    }
}
