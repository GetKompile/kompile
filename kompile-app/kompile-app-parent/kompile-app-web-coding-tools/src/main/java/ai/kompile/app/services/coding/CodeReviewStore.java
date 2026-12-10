/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.services.coding;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Persists GitHub-PR-style code review state (verdict, viewed files, inline line-level comments,
 * comment replies, resolve state, and timeline events) for sessions/conversations, drafts, and
 * individual diff entries.
 *
 * <p>Stored as one atomic JSON file per target under {@code ~/.kompile/code-reviews/} (overridable
 * for tests) so reviews survive restarts and work across projects without a database.</p>
 */
@Service
public class CodeReviewStore {

    private static final Logger log = LoggerFactory.getLogger(CodeReviewStore.class);

    public static final String STATUS_OPEN = "OPEN";
    public static final String STATUS_APPROVED = "APPROVED";
    public static final String STATUS_CHANGES_REQUESTED = "CHANGES_REQUESTED";
    public static final String STATUS_COMMENTED = "COMMENTED";

    private final Path storageDir;
    private final ObjectMapper mapper;

    public CodeReviewStore() {
        this(defaultStorageDir());
    }

    public CodeReviewStore(Path storageDir) {
        this.storageDir = storageDir.toAbsolutePath().normalize();
        this.mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    }

    private static Path defaultStorageDir() {
        String prop = System.getProperty("kompile.code.reviews.dir");
        if (prop != null && !prop.isBlank()) {
            return Path.of(prop.trim());
        }
        return Path.of(System.getProperty("user.home"), ".kompile", "code-reviews");
    }

    public synchronized CodeReview getOrEmpty(String targetType, String targetId) {
        String normType = normalizeTargetType(targetType);
        String normId = requireTargetId(targetId);
        Path file = reviewFile(normType, normId);
        if (Files.isRegularFile(file)) {
            try {
                CodeReview loaded = mapper.readValue(file.toFile(), CodeReview.class);
                ensureCollections(loaded);
                return loaded;
            } catch (IOException e) {
                log.warn("Failed to read code review {}: {}", file, e.getMessage());
            }
        }
        return emptyReview(normType, normId);
    }

    public synchronized List<CodeReview> list(String targetType, String status, String projectDirectory) {
        if (!Files.isDirectory(storageDir)) {
            return List.of();
        }
        String normType = targetType != null && !targetType.isBlank() ? normalizeTargetType(targetType) : null;
        String normStatus = status != null && !status.isBlank() ? normalizeStatus(status) : null;
        List<CodeReview> out = new ArrayList<>();
        try (Stream<Path> stream = Files.list(storageDir)) {
            stream.filter(p -> p.getFileName().toString().endsWith(".json")).forEach(p -> {
                try {
                    CodeReview review = mapper.readValue(p.toFile(), CodeReview.class);
                    ensureCollections(review);
                    if (normType != null && !normType.equals(review.targetType)) return;
                    if (normStatus != null && !normStatus.equals(review.status)) return;
                    if (projectDirectory != null && !projectDirectory.isBlank()
                            && (review.projectDirectory == null || !review.projectDirectory.equals(projectDirectory))) {
                        return;
                    }
                    out.add(review);
                } catch (IOException e) {
                    log.debug("Skipping unreadable review file {}: {}", p, e.getMessage());
                }
            });
        } catch (IOException e) {
            log.warn("Failed to list code reviews in {}: {}", storageDir, e.getMessage());
        }
        out.sort(Comparator.comparing((CodeReview r) -> r.updatedAt == null ? "" : r.updatedAt).reversed());
        return out;
    }

    public synchronized CodeReview submitDecision(String targetType, String targetId, String status,
                                                  String summary, String reviewer, String projectDirectory) {
        CodeReview review = getOrEmpty(targetType, targetId);
        String normStatus = normalizeStatus(status);
        String now = Instant.now().toString();
        String actor = cleanActor(reviewer);
        review.status = normStatus;
        review.reviewer = actor;
        if (summary != null) {
            review.summary = summary.trim();
        }
        if (projectDirectory != null && !projectDirectory.isBlank()) {
            review.projectDirectory = projectDirectory.trim();
        }
        if (review.createdAt == null) {
            review.createdAt = now;
        }
        review.updatedAt = now;

        ReviewEvent ev = new ReviewEvent();
        ev.id = UUID.randomUUID().toString();
        ev.type = "DECISION";
        ev.status = normStatus;
        ev.author = actor;
        ev.body = review.summary;
        ev.timestamp = now;
        review.events.add(ev);

        save(review);
        return review;
    }

    public synchronized CodeReview setFileViewed(String targetType, String targetId, String filePath,
                                                 boolean viewed, String projectDirectory) {
        if (filePath == null || filePath.isBlank()) {
            throw new IllegalArgumentException("filePath is required");
        }
        CodeReview review = getOrEmpty(targetType, targetId);
        String now = Instant.now().toString();
        if (viewed) {
            review.viewedFiles.put(filePath, true);
        } else {
            review.viewedFiles.remove(filePath);
        }
        if (projectDirectory != null && !projectDirectory.isBlank()) {
            review.projectDirectory = projectDirectory.trim();
        }
        if (review.createdAt == null) {
            review.createdAt = now;
        }
        review.updatedAt = now;
        save(review);
        return review;
    }

    public synchronized CodeReview addComment(String targetType, String targetId, CommentInput input) {
        if (input == null || input.body == null || input.body.isBlank()) {
            throw new IllegalArgumentException("Comment body is required");
        }
        CodeReview review = getOrEmpty(targetType, targetId);
        String now = Instant.now().toString();
        String actor = cleanActor(input.author);

        ReviewComment comment = new ReviewComment();
        comment.id = UUID.randomUUID().toString();
        comment.filePath = input.filePath != null && !input.filePath.isBlank() ? input.filePath.trim() : null;
        comment.side = input.side != null && !input.side.isBlank()
                ? input.side.trim().toLowerCase(Locale.ROOT)
                : (comment.filePath != null ? "new" : "general");
        comment.lineNumber = input.lineNumber;
        comment.hunkHeader = input.hunkHeader;
        comment.entryId = input.entryId;
        comment.author = actor;
        comment.body = input.body.trim();
        comment.resolved = false;
        comment.createdAt = now;
        comment.updatedAt = now;
        comment.replies = new ArrayList<>();
        review.comments.add(comment);

        if (input.projectDirectory != null && !input.projectDirectory.isBlank()) {
            review.projectDirectory = input.projectDirectory.trim();
        }
        if (review.createdAt == null) {
            review.createdAt = now;
        }
        review.updatedAt = now;

        ReviewEvent ev = new ReviewEvent();
        ev.id = UUID.randomUUID().toString();
        ev.type = "COMMENT";
        ev.author = actor;
        ev.filePath = comment.filePath;
        ev.lineNumber = comment.lineNumber;
        ev.body = comment.body;
        ev.timestamp = now;
        review.events.add(ev);

        save(review);
        return review;
    }

    public synchronized CodeReview updateComment(String targetType, String targetId, String commentId,
                                                 CommentUpdateInput input) {
        CodeReview review = getOrEmpty(targetType, targetId);
        ReviewComment target = review.comments.stream()
                .filter(c -> commentId.equals(c.id))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Comment not found: " + commentId));

        String now = Instant.now().toString();
        if (input.body != null && !input.body.isBlank()) {
            target.body = input.body.trim();
            target.updatedAt = now;
        }
        if (input.resolved != null) {
            target.resolved = input.resolved;
            target.updatedAt = now;
            ReviewEvent ev = new ReviewEvent();
            ev.id = UUID.randomUUID().toString();
            ev.type = input.resolved ? "RESOLVED" : "REOPENED";
            ev.author = cleanActor(input.author);
            ev.filePath = target.filePath;
            ev.lineNumber = target.lineNumber;
            ev.timestamp = now;
            review.events.add(ev);
        }
        if (input.replyBody != null && !input.replyBody.isBlank()) {
            CommentReply reply = new CommentReply();
            reply.id = UUID.randomUUID().toString();
            reply.author = cleanActor(input.author);
            reply.body = input.replyBody.trim();
            reply.createdAt = now;
            if (target.replies == null) {
                target.replies = new ArrayList<>();
            }
            target.replies.add(reply);
            target.updatedAt = now;
        }
        review.updatedAt = now;
        save(review);
        return review;
    }

    public synchronized CodeReview deleteComment(String targetType, String targetId, String commentId) {
        CodeReview review = getOrEmpty(targetType, targetId);
        boolean removed = review.comments.removeIf(c -> commentId.equals(c.id));
        if (removed) {
            review.updatedAt = Instant.now().toString();
            save(review);
        }
        return review;
    }

    private void save(CodeReview review) {
        try {
            Files.createDirectories(storageDir);
            Path file = reviewFile(review.targetType, review.targetId);
            Path tmp = storageDir.resolve(file.getFileName().toString() + ".tmp");
            mapper.writeValue(tmp.toFile(), review);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to persist code review: " + e.getMessage(), e);
        }
    }

    private Path reviewFile(String targetType, String targetId) {
        String key = targetType + ":" + targetId;
        String hash = sha256Hex(key);
        return storageDir.resolve(targetType + "-" + hash.substring(0, 24) + ".json");
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return UUID.nameUUIDFromBytes(input.getBytes(StandardCharsets.UTF_8)).toString().replace("-", "");
        }
    }

    private static CodeReview emptyReview(String targetType, String targetId) {
        CodeReview r = new CodeReview();
        r.targetType = targetType;
        r.targetId = targetId;
        r.status = STATUS_OPEN;
        r.viewedFiles = new LinkedHashMap<>();
        r.comments = new ArrayList<>();
        r.events = new ArrayList<>();
        return r;
    }

    private static void ensureCollections(CodeReview review) {
        if (review.status == null || review.status.isBlank()) {
            review.status = STATUS_OPEN;
        }
        if (review.viewedFiles == null) {
            review.viewedFiles = new LinkedHashMap<>();
        }
        if (review.comments == null) {
            review.comments = new ArrayList<>();
        }
        if (review.events == null) {
            review.events = new ArrayList<>();
        }
    }

    public static String normalizeTargetType(String targetType) {
        if (targetType == null || targetType.isBlank()) {
            return "session";
        }
        return switch (targetType.trim().toLowerCase(Locale.ROOT)) {
            case "session", "conversation", "pr" -> "session";
            case "draft" -> "draft";
            case "diff", "entry" -> "diff";
            default -> throw new IllegalArgumentException("Unsupported review targetType: " + targetType);
        };
    }

    public static String normalizeStatus(String status) {
        if (status == null || status.isBlank()) {
            return STATUS_OPEN;
        }
        return switch (status.trim().toUpperCase(Locale.ROOT).replace('-', '_').replace(' ', '_')) {
            case "OPEN", "PENDING", "NEEDS_REVIEW" -> STATUS_OPEN;
            case "APPROVED", "APPROVE" -> STATUS_APPROVED;
            case "CHANGES_REQUESTED", "REQUEST_CHANGES", "REJECTED" -> STATUS_CHANGES_REQUESTED;
            case "COMMENTED", "COMMENT" -> STATUS_COMMENTED;
            default -> throw new IllegalArgumentException("Unsupported review status: " + status);
        };
    }

    private static String requireTargetId(String targetId) {
        if (targetId == null || targetId.isBlank()) {
            throw new IllegalArgumentException("targetId is required");
        }
        return targetId.trim();
    }

    private static String cleanActor(String actor) {
        if (actor != null && !actor.isBlank()) {
            return actor.trim();
        }
        String user = System.getProperty("user.name");
        return user != null && !user.isBlank() ? user : "reviewer";
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class CodeReview {
        public String targetType;
        public String targetId;
        public String projectDirectory;
        public String status;
        public String summary;
        public String reviewer;
        public String createdAt;
        public String updatedAt;
        public Map<String, Boolean> viewedFiles = new LinkedHashMap<>();
        public List<ReviewComment> comments = new ArrayList<>();
        public List<ReviewEvent> events = new ArrayList<>();

        public long unresolvedCommentCount() {
            return comments == null ? 0 : comments.stream().filter(c -> !c.resolved).count();
        }

        public int totalCommentCount() {
            return comments == null ? 0 : comments.size();
        }

        public int viewedFileCount() {
            return viewedFiles == null ? 0 : (int) viewedFiles.values().stream().filter(Boolean::booleanValue).count();
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ReviewComment {
        public String id;
        public String filePath;
        public String side;
        public Integer lineNumber;
        public String hunkHeader;
        public String entryId;
        public String author;
        public String body;
        public boolean resolved;
        public String createdAt;
        public String updatedAt;
        public List<CommentReply> replies = new ArrayList<>();
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class CommentReply {
        public String id;
        public String author;
        public String body;
        public String createdAt;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ReviewEvent {
        public String id;
        public String type;
        public String status;
        public String author;
        public String filePath;
        public Integer lineNumber;
        public String body;
        public String timestamp;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class CommentInput {
        public String filePath;
        public String side;
        public Integer lineNumber;
        public String hunkHeader;
        public String entryId;
        public String author;
        public String body;
        public String projectDirectory;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class CommentUpdateInput {
        public String body;
        public Boolean resolved;
        public String replyBody;
        public String author;
    }
}
