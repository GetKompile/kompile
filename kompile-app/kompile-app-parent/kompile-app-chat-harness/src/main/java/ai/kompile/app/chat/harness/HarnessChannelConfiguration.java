/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.app.chat.harness;

import ai.kompile.app.services.agent.ChatHarnessClient;
import ai.kompile.app.web.dto.AgentChatRequest;
import ai.kompile.channel.api.ChannelControlHeaders;
import ai.kompile.channel.runtime.HarnessChannelExecutor;
import ai.kompile.channel.runtime.HarnessChannelService;
import ai.kompile.cli.common.ChatWorkspaceStore;
import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.WebChatContext;
import ai.kompile.cli.common.chat.sources.adapters.KompileAdapter;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.common.web.WebHarnessUrlBuilder;
import ai.kompile.kclaw.task.KompileCliRunner;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;

import java.io.File;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Set;

/**
 * Slim, ML-free channel runtime wiring for {@code kompile-app-chat-harness} (:8081).
 * Lives exclusively in {@code kompile-app-chat-harness} so full {@code kompile-app-chat}
 * (which runs alongside {@code kompile-app-admin}) does not compete for channel leases.
 */
@Configuration(proxyBeanMethods = false)
public class HarnessChannelConfiguration {

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    public HarnessChannelExecutor harnessChannelExecutor(
            @Value("${kompile.cli.binary-path:}") String binaryPath,
            @Value("${kompile.cli.timeout-ms:0}") long timeoutMs,
            @Value("${kompile.data.dir:${user.home}/.kompile}") String dataDir,
            ObjectProvider<ChatHarnessClient> chatHarnessClientProvider) {
        String configuredDir = System.getProperty(WebChatContext.WORKING_DIRECTORY);
        File workDir = configuredDir != null && !configuredDir.isBlank()
                ? new File(configuredDir)
                : new File(System.getProperty("user.dir", "."));
        KompileCliRunner runner = new KompileCliRunner(
                JsonUtils.standardMapper(), binaryPath, timeoutMs, workDir);
        Path homeDir = Path.of(dataDir).toAbsolutePath().normalize();
        Path sessionState = homeDir.resolve("kclaw").resolve("harness-channel-sessions.json");
        HarnessChannelExecutor executor = new HarnessChannelExecutor(runner, workDir, sessionState);
        ChatHarnessClient chatHarnessClient = chatHarnessClientProvider.getIfAvailable();
        if (chatHarnessClient != null) {
            executor.setPersistentChatLauncher(buildPersistentChatLauncher(homeDir, workDir, chatHarnessClient));
        }
        return executor;
    }

    static HarnessChannelExecutor.PersistentChatLauncher buildPersistentChatLauncher(
            Path kompileHome,
            File defaultWorkDir,
            ChatHarnessClient chatHarnessClient) {
        return (sessionId, title, prompt, agentName, model, requestedDir, onComplete) -> {
            Path resolvedDir = resolvePersistentWorkDir(kompileHome, sessionId, requestedDir, defaultWorkDir);
            ChatWorkspaceStore workspaceStore = new ChatWorkspaceStore();
            ChatWorkspaceStore.Project project = workspaceStore.register(resolvedDir);
            if (sessionId != null && sessionId.matches("[A-Za-z0-9_-]+")
                    && workspaceStore.findChat(resolvedDir, sessionId) == null) {
                String safeTitle = (title == null || title.isBlank()) ? sessionId : title.strip();
                if (safeTitle.length() > 256) {
                    safeTitle = safeTitle.substring(0, 253) + "...";
                }
                safeTitle = safeTitle.replaceAll("[\\p{Cntrl}]", " ").trim();
                try {
                    workspaceStore.createChat(project.id(), safeTitle, "standard",
                            (model == null || model.isBlank()) ? null : model.trim(), sessionId);
                } catch (IOException ignored) {
                    // Project is already registered; transcript still persists and opens via deep link.
                }
            }

            AgentChatRequest req = new AgentChatRequest();
            req.setSessionId(sessionId);
            req.setMessage(prompt);
            req.setWorkingDirectory(resolvedDir.toString());
            if (agentName != null && !agentName.isBlank() && !"default".equalsIgnoreCase(agentName.trim())) {
                req.setAgentName(agentName.trim());
            }
            req.setTimeoutSeconds(0); // Unlimited: work takes time.
            req.setSkipPermissions(true);
            req.setEnableMemory(true);

            String runId = chatHarnessClient.startBackgroundChat(req, bgResult -> {
                if (onComplete == null) return;
                if (bgResult == null) {
                    onComplete.accept(new KompileCliRunner.Result(false, "", "Persistent chat ended without result"));
                } else {
                    onComplete.accept(new KompileCliRunner.Result(
                            bgResult.success(), bgResult.output(), bgResult.error()));
                }
            });
            String chatUrl = WebHarnessUrlBuilder.buildChatUrl(kompileHome, null, sessionId, resolvedDir, title);
            return new HarnessChannelExecutor.PersistentChatLaunch(
                    runId, sessionId, resolvedDir.toFile(), chatUrl);
        };
    }

    private static Path resolvePersistentWorkDir(
            Path kompileHome,
            String sessionId,
            File requestedDir,
            File defaultWorkDir) throws IOException {
        Path conversationsDir = kompileHome.resolve("conversations");
        if (sessionId != null && Files.isRegularFile(conversationsDir.resolve(sessionId + ".txt"))) {
            try {
                KompileAdapter adapter = new KompileAdapter(conversationsDir);
                Path recorded = adapter.resolveWorkingDirectory(sessionId).orElse(null);
                if (recorded != null && Files.isDirectory(recorded)) {
                    return recorded.toRealPath();
                }
            } catch (Exception ignored) {
            }
        }
        File dir = (requestedDir != null && requestedDir.isDirectory()) ? requestedDir : defaultWorkDir;
        if (dir == null || !dir.isDirectory()) {
            dir = new File(System.getProperty("user.dir", "."));
        }
        return dir.toPath().toAbsolutePath().normalize().toRealPath();
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    public HarnessChannelService harnessChannelService(
            @Value("${kompile.data.dir:${user.home}/.kompile}") String dataDir,
            @Value("${kompile.oauth.encryption-key:${KOMPILE_OAUTH_KEY:}}") String encryptionKey,
            HarnessChannelExecutor executor) throws IOException {
        return new HarnessChannelService(
                Path.of(dataDir),
                executor,
                null,
                System::getenv,
                encryptionKey);
    }

    @Bean
    @ConditionalOnMissingBean
    public HarnessChannelControlToken harnessChannelControlToken(
            @Value("${KOMPILE_CHANNEL_ADMIN_TOKEN:}") String configuredToken,
            @Value("${kompile.data.dir:${user.home}/.kompile}") String dataDir) {
        return new HarnessChannelControlToken(configuredToken, Path.of(dataDir));
    }

    @Bean
    public SupervisorStarter harnessChannelSupervisorStarter(
            HarnessChannelService service,
            @Value("${kompile.channels.auto-start:true}") boolean autoStart) {
        return new SupervisorStarter(service, autoStart);
    }

    public static final class SupervisorStarter {
        private final HarnessChannelService service;
        private final boolean autoStart;

        public SupervisorStarter(HarnessChannelService service, boolean autoStart) {
            this.service = service;
            this.autoStart = autoStart;
        }

        @EventListener(ApplicationReadyEvent.class)
        public void onReady() {
            if (autoStart) {
                service.startSupervisor();
            }
        }

        @PreDestroy
        public void onStop() {
            service.close();
        }
    }

    /** Loads or atomically publishes the shared channel-admin bearer token file. */
    public static final class HarnessChannelControlToken {
        private final String token;
        private final Path projectTokenPath;

        public HarnessChannelControlToken(String configuredToken, Path dataDir) {
            try {
                if (configuredToken != null && !configuredToken.isBlank()) {
                    this.token = configuredToken.trim();
                    this.projectTokenPath = null;
                } else {
                    this.token = loadOrCreate(dataDir.resolve("config")
                            .resolve(ChannelControlHeaders.TOKEN_FILE_NAME));
                    Path projToken = resolveProjectTokenPath(dataDir);
                    this.projectTokenPath = projToken;
                }
            } catch (IOException e) {
                throw new IllegalStateException("Could not initialize harness channel control token", e);
            }
        }

        public boolean matches(String supplied) {
            if (supplied == null || supplied.isBlank()) return false;
            if (token != null && constantTimeEquals(token, supplied)) {
                return true;
            }
            if (projectTokenPath != null && Files.isRegularFile(projectTokenPath)) {
                try {
                    String projToken = Files.readString(projectTokenPath, StandardCharsets.UTF_8).trim();
                    if (!projToken.isEmpty() && constantTimeEquals(projToken, supplied)) {
                        return true;
                    }
                } catch (IOException ignored) {
                    // Fall through to unauthorized.
                }
            }
            return false;
        }

        private static boolean constantTimeEquals(String expected, String supplied) {
            return MessageDigest.isEqual(
                    expected.getBytes(StandardCharsets.UTF_8),
                    supplied.getBytes(StandardCharsets.UTF_8));
        }

        private static Path resolveProjectTokenPath(Path dataDir) {
            try {
                Path projDir = KompileHome.resolvedProjectDirectory().toPath().toAbsolutePath().normalize();
                Path normalizedData = dataDir.toAbsolutePath().normalize();
                if (!projDir.equals(normalizedData)) {
                    return projDir.resolve("config").resolve(ChannelControlHeaders.TOKEN_FILE_NAME);
                }
            } catch (Exception ignored) {
                // No project directory resolved.
            }
            return null;
        }

        private static String loadOrCreate(Path tokenPath) throws IOException {
            if (Files.isRegularFile(tokenPath)) {
                return Files.readString(tokenPath, StandardCharsets.UTF_8).trim();
            }
            Files.createDirectories(tokenPath.getParent());
            byte[] random = new byte[32];
            new SecureRandom().nextBytes(random);
            String generated = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
            Path temp = Files.createTempFile(tokenPath.getParent(), ".channel-admin-", ".tmp");
            try {
                Files.writeString(temp, generated, StandardCharsets.UTF_8,
                        StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
                restrict(temp);
                try (FileChannel ch = FileChannel.open(temp, StandardOpenOption.WRITE)) {
                    ch.force(true);
                }
                try {
                    Files.createLink(tokenPath, temp);
                    return generated;
                } catch (FileAlreadyExistsException raced) {
                    return Files.readString(tokenPath, StandardCharsets.UTF_8).trim();
                } catch (UnsupportedOperationException | IOException ignored) {
                    try {
                        Files.move(temp, tokenPath, StandardCopyOption.ATOMIC_MOVE);
                    } catch (AtomicMoveNotSupportedException ex) {
                        Files.move(temp, tokenPath);
                    }
                    return generated;
                }
            } finally {
                Files.deleteIfExists(temp);
            }
        }

        private static void restrict(Path path) {
            try {
                Files.setPosixFilePermissions(path, Set.of(
                        PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE));
            } catch (UnsupportedOperationException | IOException ignored) {
                path.toFile().setReadable(false, false);
                path.toFile().setWritable(false, false);
                path.toFile().setReadable(true, true);
                path.toFile().setWritable(true, true);
            }
        }
    }
}
