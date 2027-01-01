/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.app.web.controllers;

import ai.kompile.cli.common.chat.sources.ChatSourceAdapter;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter.RichTurn;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter.ToolCallView;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * File-backed store for explicit, read-only public chat share snapshots under
 * {@code <kompileHome>/shared-chats/<shareId>.json}.
 *
 * <p>Snapshots use cryptographically random unguessable IDs and intentionally omit host working
 * directories and raw tool arguments so shared pages safely display the conversation read-only.
 */
final class SharedChatStore {

    private static final Pattern SAFE_SHARE_ID = Pattern.compile("^[A-Za-z0-9_-]{8,64}$");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    private final Path directory;

    SharedChatStore(Path directory) {
        this.directory = directory;
    }

    public record SharedToolUse(String name, String status, Boolean ok) { }

    public record SharedTurn(
            String role,
            String content,
            String thinking,
            String timestamp,
            List<SharedToolUse> toolUses) {
        public SharedTurn {
            toolUses = toolUses == null ? List.of() : List.copyOf(toolUses);
        }
    }

    public record SharedChatSnapshot(
            String shareId,
            String title,
            String source,
            String sourceDisplayName,
            String model,
            String createdAt,
            int turnCount,
            List<SharedTurn> turns) {
        public SharedChatSnapshot {
            turns = turns == null ? List.of() : List.copyOf(turns);
        }
    }

    SharedChatSnapshot create(
            String title,
            String source,
            String sourceDisplayName,
            String model,
            List<RichTurn> richTurns) throws IOException {
        String shareId = generateShareId();
        List<SharedTurn> sanitized = sanitizeTurns(richTurns);
        String resolvedTitle = (title == null || title.isBlank()) ? "Shared Chat" : title.trim();
        String resolvedSource = (source == null || source.isBlank()) ? "kompile" : source.trim();
        String resolvedDisplay = (sourceDisplayName == null || sourceDisplayName.isBlank())
                ? ("kompile".equalsIgnoreCase(resolvedSource) ? "Kompile" : resolvedSource)
                : sourceDisplayName.trim();
        String resolvedModel = (model == null || model.isBlank()) ? null : model.trim();

        SharedChatSnapshot snapshot = new SharedChatSnapshot(
                shareId,
                resolvedTitle,
                resolvedSource,
                resolvedDisplay,
                resolvedModel,
                Instant.now().toString(),
                sanitized.size(),
                sanitized);

        Files.createDirectories(directory);
        Path target = resolveSafe(shareId);
        Path tmp = directory.resolve(shareId + ".tmp");
        MAPPER.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), snapshot);
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        return snapshot;
    }

    Optional<SharedChatSnapshot> read(String shareId) throws IOException {
        if (!isValidShareId(shareId)) {
            return Optional.empty();
        }
        Path file = resolveSafe(shareId.trim());
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        return Optional.of(MAPPER.readValue(file.toFile(), SharedChatSnapshot.class));
    }

    boolean delete(String shareId) throws IOException {
        if (!isValidShareId(shareId)) {
            return false;
        }
        return Files.deleteIfExists(resolveSafe(shareId.trim()));
    }

    static boolean isValidShareId(String shareId) {
        return shareId != null && SAFE_SHARE_ID.matcher(shareId.trim()).matches();
    }

    private Path resolveSafe(String shareId) {
        Path resolved = directory.resolve(shareId + ".json").normalize();
        if (!resolved.startsWith(directory.normalize())) {
            throw new IllegalArgumentException("Invalid share id");
        }
        return resolved;
    }

    private static String generateShareId() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return "shr_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static List<SharedTurn> sanitizeTurns(List<RichTurn> richTurns) {
        if (richTurns == null || richTurns.isEmpty()) {
            return List.of();
        }
        List<SharedTurn> out = new ArrayList<>(richTurns.size());
        for (RichTurn turn : richTurns) {
            if (turn == null) continue;
            String role = (turn.role() == null || turn.role().isBlank()) ? "assistant" : turn.role().trim();
            String content = turn.content() == null ? "" : turn.content();
            String thinking = (turn.thinking() == null || turn.thinking().isBlank()) ? null : turn.thinking();
            String ts = turn.timestamp() == null ? null : turn.timestamp().toString();
            List<SharedToolUse> tools = new ArrayList<>();
            if (turn.toolUses() != null) {
                for (ToolCallView tc : turn.toolUses()) {
                    if (tc == null) continue;
                    String rawName = tc.detail() != null && tc.detail().displayName() != null && !tc.detail().displayName().isBlank()
                            ? tc.detail().displayName()
                            : (tc.toolName() != null && !tc.toolName().isBlank() ? tc.toolName() : tc.tool());
                    String name = rawName == null || rawName.isBlank()
                            ? "tool"
                            : ChatSourceAdapter.prettifyToolName(rawName);
                    tools.add(new SharedToolUse(name, tc.status(), tc.ok()));
                }
            }
            out.add(new SharedTurn(role, content, thinking, ts, tools));
        }
        return List.copyOf(out);
    }
}
