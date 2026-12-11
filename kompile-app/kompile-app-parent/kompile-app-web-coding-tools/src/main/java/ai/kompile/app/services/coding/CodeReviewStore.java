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
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Persists GitHub-PR-style code review state (verdict, viewed files, inline line-level comments,
 * comment replies, resolve state, and timeline events) for sessions/conversations, drafts, and
 * individual diff entries.
 *
 * <p>Reviews belong to a project: one atomic JSON file per target under
 * {@code <project>/.kompile/code-reviews/}, next to the project's {@code drafts.git}. Every call
 * names the project; there is no global fallback store.</p>
 *
 * <p>Reviews written before this layout live in {@code ~/.kompile/code-reviews/}. On first use,
 * each legacy review that records an existing project directory moves into that project. A legacy
 * review with no project moves into the first project that asks for its target. A legacy review
 * whose project already has a review for the same target is left where it is, never overwriting.</p>
 */
@Service
public class CodeReviewStore {

    private static final Logger log = LoggerFactory.getLogger(CodeReviewStore.class);

    public static final String STATUS_OPEN = "OPEN";
    public static final String STATUS_APPROVED = "APPROVED";
    public static final String STATUS_CHANGES_REQUESTED = "CHANGES_REQUESTED";
    public static final String STATUS_COMMENTED = "COMMENTED";

    /** Directory under {@code <project>/.kompile} holding the project's reviews. */
    public static final String STORE_DIR = "code-reviews";

    /** {@link ReviewComment#origin} of a comment imported from a GitHub pull request. */
    public static final String ORIGIN_GITHUB = "github";

    private final Path legacyDir;
    private final ObjectMapper mapper;
    private boolean legacyMigrated;
    /** Directory-mtime-validated index of existing review JSON filenames per store directory. */
    private final Map<Path, CachedDirIndex> dirIndexCache = new LinkedHashMap<>();

    private record CachedDirIndex(boolean exists, long dirMtimeMillis, Set<String> jsonFiles) {}

    public CodeReviewStore() {
        this(defaultLegacyDir());
    }

    /**
     * @param legacyDir the pre-project store ({@code ~/.kompile/code-reviews}); only read to move
     *                  its reviews into their projects
     */
    public CodeReviewStore(Path legacyDir) {
        this.legacyDir = legacyDir.toAbsolutePath().normalize();
        this.mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    }

    private static Path defaultLegacyDir() {
        String prop = System.getProperty("kompile.code.reviews.dir");
        if (prop != null && !prop.isBlank()) {
            return Path.of(prop.trim());
        }
        return Path.of(System.getProperty("user.home"), ".kompile", STORE_DIR);
    }

    /** Where a project's reviews live: {@code <project>/.kompile/code-reviews}. */
    public static Path projectStore(Path project) {
        return project.resolve(".kompile").resolve(STORE_DIR);
    }

    /**
     * The project a review call acts on: an absolute path to an existing directory, normalized.
     *
     * @throws IllegalArgumentException when it is missing, relative, or not a directory
     */
    public static Path requireProject(String projectDirectory) {
        if (projectDirectory == null || projectDirectory.isBlank()) {
            throw new IllegalArgumentException(
                    "projectDirectory is required: code reviews are stored in <project>/.kompile/" + STORE_DIR);
        }
        Path project;
        try {
            project = Path.of(projectDirectory.trim());
        } catch (InvalidPathException e) {
            throw new IllegalArgumentException("Invalid projectDirectory: " + projectDirectory);
        }
        if (!project.isAbsolute()) {
            throw new IllegalArgumentException("projectDirectory must be an absolute path: " + projectDirectory);
        }
        project = project.normalize();
        if (!Files.isDirectory(project)) {
            throw new IllegalArgumentException("projectDirectory is not a directory: " + project);
        }
        return project;
    }

    /** The project's review of a target, or an empty OPEN review attributed to the project. */
    public synchronized CodeReview getOrEmpty(String projectDirectory, String targetType, String targetId) {
        Path project = requireProject(projectDirectory);
        String normType = normalizeTargetType(targetType);
        String normId = requireTargetId(targetId);
        CodeReview review = load(project, normType, normId);
        return review != null ? review : emptyReview(project, normType, normId);
    }

    /**
     * The review of a target that may belong to any of several projects (a conversation can edit
     * more than one): the first project that holds one wins. Candidates that are not valid project
     * directories are skipped, so a listing never fails on one stale path. When none holds a
     * review, the empty review is attributed to the first valid candidate, or to none.
     */
    public synchronized CodeReview find(Collection<String> projectDirectories, String targetType, String targetId) {
        String normType = normalizeTargetType(targetType);
        String normId = requireTargetId(targetId);
        List<Path> projects = new ArrayList<>();
        if (projectDirectories != null) {
            for (String candidate : projectDirectories) {
                try {
                    Path project = requireProject(candidate);
                    if (!projects.contains(project)) projects.add(project);
                } catch (IllegalArgumentException invalid) {
                    // A stale or relative project path just holds no review.
                }
            }
        }
        migrateLegacyOnce();
        for (Path project : projects) {
            CodeReview stored = read(reviewFile(project, normType, normId));
            if (stored != null) return stored;
        }
        if (projects.isEmpty()) {
            return emptyReview(null, normType, normId);
        }
        CodeReview adopted = adoptLegacy(projects.get(0), normType, normId);
        return adopted != null ? adopted : emptyReview(projects.get(0), normType, normId);
    }

    public synchronized List<CodeReview> list(String projectDirectory, String targetType, String status) {
        Path project = requireProject(projectDirectory);
        migrateLegacyOnce();
        Path store = projectStore(project);
        if (!Files.isDirectory(store)) {
            return List.of();
        }
        String normType = targetType != null && !targetType.isBlank() ? normalizeTargetType(targetType) : null;
        String normStatus = status != null && !status.isBlank() ? normalizeStatus(status) : null;
        List<CodeReview> out = new ArrayList<>();
        try (Stream<Path> stream = Files.list(store)) {
            stream.filter(p -> p.getFileName().toString().endsWith(".json")).forEach(p -> {
                CodeReview review = read(p);
                if (review == null) return;
                if (normType != null && !normType.equals(review.targetType)) return;
                if (normStatus != null && !normStatus.equals(review.status)) return;
                out.add(review);
            });
        } catch (IOException e) {
            log.warn("Failed to list code reviews in {}: {}", store, e.getMessage());
        }
        out.sort(Comparator.comparing((CodeReview r) -> r.updatedAt == null ? "" : r.updatedAt).reversed());
        return out;
    }

    public synchronized CodeReview submitDecision(String projectDirectory, String targetType, String targetId,
                                                  String status, String summary, String reviewer) {
        Path project = requireProject(projectDirectory);
        CodeReview review = getOrEmpty(projectDirectory, targetType, targetId);
        String normStatus = normalizeStatus(status);
        String now = Instant.now().toString();
        String actor = cleanActor(reviewer);
        review.status = normStatus;
        review.reviewer = actor;
        if (summary != null) {
            review.summary = summary.trim();
        }
        touch(review, project, now);

        ReviewEvent ev = new ReviewEvent();
        ev.id = UUID.randomUUID().toString();
        ev.type = "DECISION";
        ev.status = normStatus;
        ev.author = actor;
        ev.body = review.summary;
        ev.timestamp = now;
        review.events.add(ev);

        save(project, review);
        return review;
    }

    public synchronized CodeReview setFileViewed(String projectDirectory, String targetType, String targetId,
                                                 String filePath, boolean viewed) {
        if (filePath == null || filePath.isBlank()) {
            throw new IllegalArgumentException("filePath is required");
        }
        Path project = requireProject(projectDirectory);
        CodeReview review = getOrEmpty(projectDirectory, targetType, targetId);
        if (viewed) {
            review.viewedFiles.put(filePath, true);
        } else {
            review.viewedFiles.remove(filePath);
        }
        touch(review, project, Instant.now().toString());
        save(project, review);
        return review;
    }

    public synchronized CodeReview addComment(String projectDirectory, String targetType, String targetId,
                                              CommentInput input) {
        if (input == null || input.body == null || input.body.isBlank()) {
            throw new IllegalArgumentException("Comment body is required");
        }
        Path project = requireProject(projectDirectory);
        CodeReview review = getOrEmpty(projectDirectory, targetType, targetId);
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
        touch(review, project, now);

        ReviewEvent ev = new ReviewEvent();
        ev.id = UUID.randomUUID().toString();
        ev.type = "COMMENT";
        ev.author = actor;
        ev.filePath = comment.filePath;
        ev.lineNumber = comment.lineNumber;
        ev.body = comment.body;
        ev.timestamp = now;
        review.events.add(ev);

        save(project, review);
        return review;
    }

    public synchronized CodeReview updateComment(String projectDirectory, String targetType, String targetId,
                                                 String commentId, CommentUpdateInput input) {
        Path project = requireProject(projectDirectory);
        CodeReview review = getOrEmpty(projectDirectory, targetType, targetId);
        ReviewComment target = review.comments.stream()
                .filter(c -> commentId.equals(c.id))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Comment not found: " + commentId));
        if (ORIGIN_GITHUB.equals(target.origin) && (hasText(input.body) || hasText(input.replyBody))) {
            throw new IllegalArgumentException(importedReadOnly(target));
        }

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
        touch(review, project, now);
        save(project, review);
        return review;
    }

    public synchronized CodeReview deleteComment(String projectDirectory, String targetType, String targetId,
                                                 String commentId) {
        Path project = requireProject(projectDirectory);
        CodeReview review = getOrEmpty(projectDirectory, targetType, targetId);
        for (ReviewComment c : review.comments) {
            if (commentId.equals(c.id) && ORIGIN_GITHUB.equals(c.origin)) {
                throw new IllegalArgumentException(importedReadOnly(c));
            }
        }
        boolean removed = review.comments.removeIf(c -> commentId.equals(c.id));
        if (removed) {
            touch(review, project, Instant.now().toString());
            save(project, review);
        }
        return review;
    }

    // ------------------------------------------------------------------ GitHub pull requests

    /** Review target type of an imported GitHub pull request; its id is {@code owner:repo:number}. */
    public static final String TYPE_GITHUB_PR = "github-pr";

    /**
     * Records an import of a GitHub pull request: the link metadata, and the PR's own review
     * comments, which replace the previously imported ones (keeping their local resolved state).
     * Local comments are kept.
     */
    public synchronized CodeReview recordGitHubImport(String projectDirectory, String targetId, GitHubLink link,
                                                      List<ReviewComment> remoteComments) {
        Path project = requireProject(projectDirectory);
        CodeReview review = getOrEmpty(projectDirectory, TYPE_GITHUB_PR, targetId);
        String now = Instant.now().toString();
        GitHubLink previous = review.github;
        if (previous != null) {
            link.lastPublishedReviewId = previous.lastPublishedReviewId;
            link.lastPublishedAt = previous.lastPublishedAt;
            link.lastPublishedUrl = previous.lastPublishedUrl;
            link.lastPublishedEvent = previous.lastPublishedEvent;
            link.publishedCommentIds = previous.publishedCommentIds;
        }
        if (link.publishedCommentIds == null) {
            link.publishedCommentIds = new ArrayList<>();
        }
        link.importedAt = now;
        review.github = link;
        Set<String> resolvedImports = new HashSet<>();
        for (ReviewComment c : review.comments) {
            if (ORIGIN_GITHUB.equals(c.origin) && c.resolved) resolvedImports.add(c.id);
        }
        review.comments.removeIf(c -> ORIGIN_GITHUB.equals(c.origin));
        if (remoteComments != null) {
            for (ReviewComment c : remoteComments) {
                if (resolvedImports.contains(c.id)) c.resolved = true;
                review.comments.add(c);
            }
        }
        touch(review, project, now);

        ReviewEvent ev = new ReviewEvent();
        ev.id = UUID.randomUUID().toString();
        ev.type = "GITHUB_IMPORT";
        ev.author = cleanActor(null);
        ev.body = link.repo + "#" + link.number + " @ " + link.headSha;
        ev.timestamp = now;
        review.events.add(ev);
        save(project, review);
        return review;
    }

    /** Records a review published to GitHub, so the same local comments are never posted twice. */
    public synchronized CodeReview recordGitHubPublish(String projectDirectory, String targetId, long reviewId,
                                                       String url, String event, List<String> publishedCommentIds) {
        Path project = requireProject(projectDirectory);
        CodeReview review = getOrEmpty(projectDirectory, TYPE_GITHUB_PR, targetId);
        if (review.github == null) {
            throw new IllegalStateException("Pull request " + targetId + " was never imported.");
        }
        String now = Instant.now().toString();
        review.github.lastPublishedReviewId = reviewId;
        review.github.lastPublishedAt = now;
        review.github.lastPublishedUrl = url;
        review.github.lastPublishedEvent = event;
        if (review.github.publishedCommentIds == null) {
            review.github.publishedCommentIds = new ArrayList<>();
        }
        for (String id : publishedCommentIds) {
            if (!review.github.publishedCommentIds.contains(id)) review.github.publishedCommentIds.add(id);
        }
        touch(review, project, now);

        ReviewEvent ev = new ReviewEvent();
        ev.id = UUID.randomUUID().toString();
        ev.type = "GITHUB_PUBLISH";
        ev.status = event;
        ev.author = cleanActor(null);
        ev.body = url;
        ev.timestamp = now;
        review.events.add(ev);
        save(project, review);
        return review;
    }

    /**
     * The imported pull request (files with patches, comments, reviews) lives beside the review in
     * {@code code-reviews/github/}; that subdirectory is never listed as a review.
     */
    public synchronized void saveGitHubSnapshot(String projectDirectory, String targetId, Object snapshot) {
        Path project = requireProject(projectDirectory);
        Path file = githubSnapshotFile(project, requireTargetId(targetId));
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            mapper.writeValue(tmp.toFile(), snapshot);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to persist pull request snapshot: " + e.getMessage(), e);
        }
    }

    public synchronized JsonNode loadGitHubSnapshot(String projectDirectory, String targetId) {
        Path file = githubSnapshotFile(requireProject(projectDirectory), requireTargetId(targetId));
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            return mapper.readTree(file.toFile());
        } catch (IOException e) {
            log.warn("Failed to read pull request snapshot {}: {}", file, e.getMessage());
            return null;
        }
    }

    static Path githubSnapshotFile(Path project, String targetId) {
        return projectStore(project).resolve("github").resolve(fileName(TYPE_GITHUB_PR, targetId));
    }

    // ------------------------------------------------------------------ storage

    private static void touch(CodeReview review, Path project, String now) {
        review.projectDirectory = project.toString();
        if (review.createdAt == null) {
            review.createdAt = now;
        }
        review.updatedAt = now;
    }

    /** The project's stored review, adopting a legacy one for the same target; null when neither exists. */
    private CodeReview load(Path project, String targetType, String targetId) {
        migrateLegacyOnce();
        CodeReview stored = read(reviewFile(project, targetType, targetId));
        return stored != null ? stored : adoptLegacy(project, targetType, targetId);
    }

    private CodeReview read(Path file) {
        Path parent = file.getParent();
        if (parent != null && !dirContainsJsonFile(parent, file.getFileName().toString())) {
            return null;
        }
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try {
            CodeReview loaded = mapper.readValue(file.toFile(), CodeReview.class);
            ensureCollections(loaded);
            return loaded;
        } catch (IOException e) {
            log.warn("Failed to read code review {}: {}", file, e.getMessage());
            return null;
        }
    }

    private boolean dirContainsJsonFile(Path dir, String fileName) {
        try {
            if (!Files.isDirectory(dir)) {
                dirIndexCache.put(dir, new CachedDirIndex(false, -1L, Set.of()));
                return false;
            }
            long mtime = Files.getLastModifiedTime(dir).toMillis();
            CachedDirIndex cached = dirIndexCache.get(dir);
            if (cached != null && cached.exists() && cached.dirMtimeMillis() == mtime
                    && Math.abs(System.currentTimeMillis() - mtime) >= 1_000L) {
                return cached.jsonFiles().contains(fileName);
            }
            Set<String> names = new HashSet<>();
            try (Stream<Path> stream = Files.list(dir)) {
                stream.forEach(p -> {
                    String n = p.getFileName().toString();
                    if (n.endsWith(".json")) {
                        names.add(n);
                    }
                });
            }
            dirIndexCache.put(dir, new CachedDirIndex(true, mtime, Set.copyOf(names)));
            return names.contains(fileName);
        } catch (IOException e) {
            return true;
        }
    }

    private void invalidateDirIndex(Path dir) {
        if (dir != null) {
            dirIndexCache.remove(dir);
        }
    }

    private void save(Path project, CodeReview review) {
        try {
            write(project, review);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to persist code review: " + e.getMessage(), e);
        }
    }

    private void write(Path project, CodeReview review) throws IOException {
        Path store = projectStore(project);
        Files.createDirectories(store);
        Path file = reviewFile(project, review.targetType, review.targetId);
        Path tmp = store.resolve(file.getFileName().toString() + ".tmp");
        mapper.writeValue(tmp.toFile(), review);
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        invalidateDirIndex(store);
    }

    /** Moves every legacy review that names an existing project into that project, once per store. */
    private void migrateLegacyOnce() {
        if (legacyMigrated) {
            return;
        }
        legacyMigrated = true;
        if (!Files.isDirectory(legacyDir)) {
            return;
        }
        List<Path> files;
        try (Stream<Path> stream = Files.list(legacyDir)) {
            files = stream.filter(p -> p.getFileName().toString().endsWith(".json")).toList();
        } catch (IOException e) {
            log.warn("Failed to scan legacy code reviews in {}: {}", legacyDir, e.getMessage());
            return;
        }
        for (Path file : files) {
            CodeReview review = read(file);
            if (review == null || review.targetType == null || review.targetId == null) continue;
            Path project = recordedProject(review);
            if (project != null) {
                moveIntoProject(project, review, file);
            }
        }
    }

    /**
     * A legacy review of this target moves into {@code project} when it records no project (the
     * target ids are unique, so the asking project owns it) or records this one.
     */
    private CodeReview adoptLegacy(Path project, String targetType, String targetId) {
        Path legacy = legacyDir.resolve(fileName(targetType, targetId));
        CodeReview review = read(legacy);
        if (review == null) {
            return null;
        }
        boolean unassigned = review.projectDirectory == null || review.projectDirectory.isBlank();
        if (!unassigned && !project.equals(recordedPath(review))) {
            return null;
        }
        return moveIntoProject(project, review, legacy) ? review : null;
    }

    private boolean moveIntoProject(Path project, CodeReview review, Path legacyFile) {
        Path destination = reviewFile(project, review.targetType, review.targetId);
        if (Files.exists(destination)) {
            log.info("Kept legacy code review {}: {} already has a review for {}:{}",
                    legacyFile, project, review.targetType, review.targetId);
            return false;
        }
        try {
            review.projectDirectory = project.toString();
            write(project, review);
            Files.delete(legacyFile);
            invalidateDirIndex(legacyDir);
            log.info("Moved code review {}:{} from {} into {}", review.targetType, review.targetId,
                    legacyDir, projectStore(project));
            return true;
        } catch (IOException e) {
            log.warn("Failed to move legacy code review {} into {}: {}", legacyFile, project, e.getMessage());
            return false;
        }
    }

    /** The project directory a legacy review records, when it is an existing absolute directory. */
    private static Path recordedProject(CodeReview review) {
        Path path = recordedPath(review);
        return path != null && Files.isDirectory(path) ? path : null;
    }

    private static Path recordedPath(CodeReview review) {
        if (review.projectDirectory == null || review.projectDirectory.isBlank()) {
            return null;
        }
        try {
            Path path = Path.of(review.projectDirectory.trim());
            return path.isAbsolute() ? path.normalize() : null;
        } catch (InvalidPathException e) {
            return null;
        }
    }

    private static Path reviewFile(Path project, String targetType, String targetId) {
        return projectStore(project).resolve(fileName(targetType, targetId));
    }

    private static String fileName(String targetType, String targetId) {
        String hash = sha256Hex(targetType + ":" + targetId);
        return targetType + "-" + hash.substring(0, 24) + ".json";
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return UUID.nameUUIDFromBytes(input.getBytes(StandardCharsets.UTF_8)).toString().replace("-", "");
        }
    }

    private static CodeReview emptyReview(Path project, String targetType, String targetId) {
        CodeReview r = new CodeReview();
        r.targetType = targetType;
        r.targetId = targetId;
        r.projectDirectory = project != null ? project.toString() : null;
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
            case TYPE_GITHUB_PR, "github", "gh-pr" -> TYPE_GITHUB_PR;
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

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    /** Imported GitHub comments are refreshed from GitHub on every import, so they can only be resolved here. */
    private static String importedReadOnly(ReviewComment comment) {
        String where = comment.remoteUrl != null && !comment.remoteUrl.isBlank() ? ": " + comment.remoteUrl : "";
        return "Comment " + comment.id + " was imported from GitHub; it can be resolved here, but edit, reply to or delete it on GitHub" + where;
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
        /** Set for {@code github-pr} reviews: the pull request this review is linked to. */
        public GitHubLink github;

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
        /** {@code github} for a comment imported from the pull request; null for a local one. */
        public String origin;
        /** The GitHub review-comment id of an imported comment. */
        public Long remoteId;
        /** Link to the comment on GitHub, for imported comments. */
        public String remoteUrl;
    }

    /** The GitHub pull request a {@code github-pr} review is linked to, and what was published to it. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class GitHubLink {
        public String repo;
        public int number;
        public String title;
        public String htmlUrl;
        public String state;
        public String author;
        public String baseRef;
        public String headRef;
        public String baseSha;
        public String headSha;
        /** Stored github credential name used for this PR (never the token). */
        public String credential;
        public String importedAt;
        public Long lastPublishedReviewId;
        public String lastPublishedAt;
        public String lastPublishedUrl;
        public String lastPublishedEvent;
        /** Local comment ids already posted to GitHub. */
        public List<String> publishedCommentIds = new ArrayList<>();
    }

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
        public String projectDirectory;
    }
}
