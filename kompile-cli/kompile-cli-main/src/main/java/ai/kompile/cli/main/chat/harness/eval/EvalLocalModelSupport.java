/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.harness.eval;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.DirectLlmClient;
import ai.kompile.cli.main.chat.config.KompileLocalModels;
import ai.kompile.cli.main.models.LocalModelManagerService;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Shared local-model lifecycle and {@link ChatConfig} builder for all native Kompile eval runners.
 *
 * <p>Guarantees three invariants across every eval suite:
 * <ol>
 *   <li>When {@code provider=kompile-local} (or {@code local}) is requested without an explicit
 *       {@code --api-base}, any stale {@code baseUrl} or binding inherited from
 *       {@code ~/.kompile/config} is cleared so {@link DirectLlmClient} resolves or boots the
 *       requested {@code --model} instead of accidentally hitting a different resident server.</li>
 *   <li>Cold local-model staging/boot defaults to {@value #DEFAULT_STARTUP_TIMEOUT_SECONDS}s
 *       (configurable via {@code --startup-timeout}) so large GGUF-to-{@code .sdz} conversions do
 *       not time out at 180s.</li>
 *   <li>Concise phase-deduplicated local startup/staging progress is printed to stderr so cold
 *       model loads never look hung.</li>
 * </ol>
 */
public final class EvalLocalModelSupport {

    public static final int DEFAULT_STARTUP_TIMEOUT_SECONDS = 600;

    private EvalLocalModelSupport() {}

    public static boolean isLocalProvider(String provider) {
        if (provider == null || provider.isBlank()) {
            return false;
        }
        String norm = provider.trim().toLowerCase(Locale.ROOT);
        return "kompile-local".equals(norm) || "local".equals(norm);
    }

    public static ChatConfig buildChatConfig(
            String provider,
            String model,
            String auth,
            String credential,
            String effort,
            String apiBase) {
        return buildChatConfig(provider, model, auth, credential, effort, apiBase, DEFAULT_STARTUP_TIMEOUT_SECONDS);
    }

    public static ChatConfig buildChatConfig(
            String provider,
            String model,
            String auth,
            String credential,
            String effort,
            String apiBase,
            int startupTimeoutSeconds) {
        ChatConfig cfg = ChatConfig.loadOrFromEnv();
        if (cfg == null) {
            cfg = new ChatConfig();
        }
        boolean local = false;
        if (provider != null && !provider.isBlank()) {
            String normalized = "local".equalsIgnoreCase(provider.trim())
                    ? "kompile-local" : provider.trim();
            cfg.setProvider(normalized);
            local = "kompile-local".equalsIgnoreCase(normalized);
        }
        if (model != null && !model.isBlank()) {
            cfg.setModel(model.trim());
        }
        if (auth != null && !auth.isBlank()) {
            cfg.setAuthenticationMethod(auth.trim());
        }
        if (credential != null && !credential.isBlank()) {
            cfg.setCredentialName(credential.trim());
        }
        if (effort != null && !effort.isBlank()) {
            cfg.setThinking(effort.trim());
        }
        if (apiBase != null && !apiBase.isBlank()) {
            cfg.setBaseUrl(apiBase.trim());
        } else if (local) {
            cfg.setBaseUrl(null);
            cfg.setLocalServingBinding(null);
        }
        cfg.setLocalServingStartupTimeoutSeconds(
                startupTimeoutSeconds > 0 ? startupTimeoutSeconds : DEFAULT_STARTUP_TIMEOUT_SECONDS);
        return cfg;
    }

    public static DirectLlmClient createClient(ChatConfig cfg) {
        DirectLlmClient client = new DirectLlmClient(cfg, JsonUtils.standardMapper());
        attachStartupProgress(client);
        return client;
    }

    public static void attachStartupProgress(DirectLlmClient client) {
        if (client == null) {
            return;
        }
        AtomicReference<String> lastStatusPhase = new AtomicReference<>("");
        client.setStatusConsumer(status -> {
            if (status == null) {
                return;
            }
            String key = (status.phase() == null ? "" : status.phase())
                    + ":" + (status.message() == null ? "" : status.message());
            if (!key.equals(lastStatusPhase.getAndSet(key))) {
                System.err.printf(Locale.ROOT, "[kompile-eval:%s] %s%s%n",
                        status.phase() == null ? "status" : status.phase(),
                        status.message() == null ? "" : status.message(),
                        (status.detail() != null && !status.detail().isBlank()) ? " (" + status.detail() + ")" : "");
                System.err.flush();
            }
        });
    }

    /**
     * Resolves a local path or pulls a HuggingFace GGUF quantization when {@code provider} is
     * {@code kompile-local} and {@code quant} is specified for a HuggingFace {@code owner/repo} ID.
     */
    public static String resolveModelOrDownload(
            String provider, String model, String quant, PrintWriter err) throws Exception {
        if (model == null || model.isBlank()) {
            return model;
        }
        String trimmed = model.trim();
        if (!isLocalProvider(provider)) {
            return trimmed;
        }
        if (Files.exists(Path.of(trimmed))) {
            return Path.of(trimmed).toAbsolutePath().normalize().toString();
        }
        if (KompileLocalModels.isHuggingFaceRepoId(trimmed) && quant != null && !quant.isBlank()) {
            Path home = KompileHome.homeDirectory().toPath();
            if (err != null) {
                err.printf(Locale.ROOT, "[kompile-eval] Ensuring HuggingFace model %s (quant=%s)...%n",
                        trimmed, quant.trim());
                err.flush();
            }
            ObjectNode dl = LocalModelManagerService.downloadFromHuggingFace(
                    home, trimmed, null, null, null, quant.trim());
            String dir = dl.path("directory").asText("");
            if (!dir.isBlank()) {
                if (err != null) {
                    err.println("[kompile-eval] Ready at: " + dir);
                    err.flush();
                }
                return dir;
            }
        }
        return trimmed;
    }
}
