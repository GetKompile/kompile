/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.web.controllers;

import ai.kompile.app.services.coding.CodingFileContextService;
import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.WebChatContext;
import ai.kompile.cli.main.codeindex.ImpactAnalyzer;
import ai.kompile.cli.main.codeindex.IndexDatabase;
import ai.kompile.cli.main.codeindex.LocalCodeIndexer;
import ai.kompile.cli.main.codeindex.ProjectIdResolver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Lightweight Coding Tools Code Index REST controller powered directly by
 * {@code kompile-code-index-core} (SQLite + FTS5, zero ND4J/Hibernate).
 * Lets reviewers inspect index health, search symbols, inspect file outlines,
 * query the {@code file_context}/{@code file_note} MCP store, and run blast-radius
 * impact analysis on files touched in diffs or drafts.
 */
@RestController
@RequestMapping("/api/coding/code-index")
@CrossOrigin(origins = "*")
public class CodingToolsCodeIndexController {

    private static final Logger log = LoggerFactory.getLogger(CodingToolsCodeIndexController.class);

    private final CodingFileContextService fileContextService;

    @Autowired
    public CodingToolsCodeIndexController(CodingFileContextService fileContextService) {
        this.fileContextService = fileContextService;
    }

    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> status(
            @RequestParam(required = false) String projectDirectory,
            @RequestParam(required = false) String projectId) {
        Map<String, Object> body = new LinkedHashMap<>();
        Path baseDir = LocalCodeIndexer.getBaseIndexDir();
        List<String> availableProjects = listIndexedProjectIds(baseDir);
        body.put("availableProjects", availableProjects);

        ResolvedIndex resolved = resolveIndex(projectDirectory, projectId);
        body.put("projectId", resolved.projectId());
        body.put("projectDirectory", resolved.projectRoot().toString());
        body.put("indexed", resolved.exists());

        if (!resolved.exists()) {
            body.put("fileCount", 0);
            body.put("entityCount", 0);
            body.put("message", "No local code index found for project '" + resolved.projectId()
                    + "'. Run 'kompile code-index index' in the project root to build it.");
            return ResponseEntity.ok(body);
        }

        try (IndexDatabase db = IndexDatabase.openReadOnly(resolved.indexDir())) {
            body.put("fileCount", db.getFileCount());
            body.put("entityCount", db.getEntityCount());
            body.put("entityCountsByType", db.getEntityCountsByType());
            body.put("languageCounts", db.getLanguageCounts());
            body.put("indexTimestamp", db.getIndexTimestamp());
        } catch (Exception e) {
            log.warn("Failed reading code index stats for {}: {}", resolved.projectId(), e.getMessage());
            body.put("error", e.getMessage());
        }
        return ResponseEntity.ok(body);
    }

    @GetMapping("/search")
    public ResponseEntity<Map<String, Object>> search(
            @RequestParam String query,
            @RequestParam(required = false) String entityType,
            @RequestParam(required = false) String projectDirectory,
            @RequestParam(required = false) String projectId,
            @RequestParam(required = false, defaultValue = "40") int limit) {
        ResolvedIndex resolved = resolveIndex(projectDirectory, projectId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("projectId", resolved.projectId());
        body.put("indexed", resolved.exists());
        if (!resolved.exists() || query == null || query.isBlank()) {
            body.put("results", List.of());
            return ResponseEntity.ok(body);
        }
        int bounded = Math.max(1, Math.min(limit, 200));
        try (IndexDatabase db = IndexDatabase.openReadOnly(resolved.indexDir())) {
            List<Map<String, Object>> results = db.search(
                    query.trim(),
                    entityType != null && !entityType.isBlank() ? entityType.trim() : null,
                    bounded);
            body.put("results", results);
        } catch (Exception e) {
            log.warn("Code index search failed: {}", e.getMessage());
            body.put("results", List.of());
            body.put("error", e.getMessage());
        }
        return ResponseEntity.ok(body);
    }

    @GetMapping("/file")
    public ResponseEntity<Map<String, Object>> fileOutline(
            @RequestParam String filePath,
            @RequestParam(required = false) String projectDirectory,
            @RequestParam(required = false) String projectId) {
        ResolvedIndex resolved = resolveIndex(projectDirectory, projectId);
        String relPath = toRelativePath(filePath, resolved.projectRoot());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("projectId", resolved.projectId());
        body.put("filePath", relPath);
        body.put("indexed", resolved.exists());
        if (!resolved.exists()) {
            body.put("entities", List.of());
            return ResponseEntity.ok(body);
        }
        try (IndexDatabase db = IndexDatabase.openReadOnly(resolved.indexDir())) {
            Map<String, List<Map<String, Object>>> byFile = db.getEntitiesForFiles(Set.of(relPath), 200);
            body.put("entities", byFile.getOrDefault(relPath, List.of()));
            body.put("graph", db.getFileGraph(relPath, 25));
        } catch (Exception e) {
            log.warn("Code index file outline failed for {}: {}", relPath, e.getMessage());
            body.put("entities", List.of());
            body.put("error", e.getMessage());
        }
        return ResponseEntity.ok(body);
    }

    @GetMapping("/impact")
    public ResponseEntity<Map<String, Object>> impact(
            @RequestParam List<String> filePaths,
            @RequestParam(required = false) String projectDirectory,
            @RequestParam(required = false) String projectId,
            @RequestParam(required = false, defaultValue = "3") int maxDepth) {
        ResolvedIndex resolved = resolveIndex(projectDirectory, projectId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("projectId", resolved.projectId());
        body.put("indexed", resolved.exists());
        if (!resolved.exists() || filePaths == null || filePaths.isEmpty()) {
            body.put("totalUniqueImpact", 0);
            body.put("allImpacted", List.of());
            body.put("allAffectedTests", List.of());
            body.put("allAffectedRoutes", List.of());
            body.put("fileImpacts", List.of());
            return ResponseEntity.ok(body);
        }
        List<String> relPaths = filePaths.stream()
                .filter(p -> p != null && !p.isBlank())
                .map(p -> toRelativePath(p, resolved.projectRoot()))
                .distinct()
                .toList();
        try {
            ImpactAnalyzer.ImpactReport report = ImpactAnalyzer.analyzeFiles(
                    relPaths, resolved.indexDir(), Math.max(1, Math.min(maxDepth, 6)));
            body.put("totalUniqueImpact", report.totalUniqueImpact());
            body.put("allImpacted", report.allImpacted());
            body.put("allAffectedTests", report.allAffectedTests());
            body.put("allAffectedRoutes", report.allAffectedRoutes());
            body.put("fileImpacts", report.fileImpacts());
        } catch (Exception e) {
            log.warn("Impact analysis failed: {}", e.getMessage());
            body.put("error", e.getMessage());
            body.put("totalUniqueImpact", 0);
            body.put("fileImpacts", List.of());
        }
        return ResponseEntity.ok(body);
    }

    /**
     * Full {@code file_context} MCP view for a single file: durable notes, indexed symbols,
     * incoming/outgoing structural relations, blast-radius dependents &amp; tests, project
     * incidents, recent diff/conversation history, and plain-text MCP rendering.
     */
    @GetMapping("/file-context")
    public ResponseEntity<CodingFileContextService.FileContextResponse> fileContext(
            @RequestParam String filePath,
            @RequestParam(required = false) String projectDirectory,
            @RequestParam(required = false) String projectId) {
        return ResponseEntity.ok(fileContextService.lookup(filePath, projectDirectory, projectId));
    }

    /**
     * Add a durable per-file note (same {@code kompile-file-notes/v1} store as {@code file_note} MCP).
     */
    @PostMapping("/file-context/notes")
    public ResponseEntity<?> addFileNote(@RequestBody Map<String, Object> body) {
        String filePath = body != null && body.get("filePath") != null ? body.get("filePath").toString() : null;
        String content = body != null && body.get("content") != null ? body.get("content").toString() : null;
        String author = body != null && body.get("author") != null ? body.get("author").toString() : null;
        String sessionId = body != null && body.get("sessionId") != null ? body.get("sessionId").toString() : null;
        String projectDirectory = body != null && body.get("projectDirectory") != null ? body.get("projectDirectory").toString() : null;
        String projectId = body != null && body.get("projectId") != null ? body.get("projectId").toString() : null;
        try {
            return ResponseEntity.ok(fileContextService.addNote(
                    filePath, projectDirectory, projectId, content, author, sessionId));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (IOException e) {
            return ResponseEntity.status(500).body(Map.of("error", e.getMessage()));
        }
    }

    /**
     * Delete a durable per-file note by ID (same {@code kompile-file-notes/v1} store as {@code file_note} MCP).
     */
    @DeleteMapping("/file-context/notes/{noteId}")
    public ResponseEntity<?> deleteFileNote(
            @PathVariable String noteId,
            @RequestParam String filePath,
            @RequestParam(required = false) String projectDirectory,
            @RequestParam(required = false) String projectId) {
        try {
            return ResponseEntity.ok(fileContextService.deleteNote(
                    filePath, projectDirectory, projectId, noteId));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (IOException e) {
            return ResponseEntity.status(404).body(Map.of("error", e.getMessage()));
        }
    }

    private ResolvedIndex resolveIndex(String projectDirectory, String explicitProjectId) {
        Path root = resolveProjectRoot(projectDirectory);
        Path baseDir = LocalCodeIndexer.getBaseIndexDir();
        ProjectIdResolver.Resolution res = ProjectIdResolver.resolve(explicitProjectId, root);
        Path indexDir = baseDir.resolve(res.projectId());
        boolean exists = Files.isRegularFile(indexDir.resolve("index.db"));
        return new ResolvedIndex(res.projectId(), root, indexDir, exists);
    }

    private static Path resolveProjectRoot(String projectDirectory) {
        if (projectDirectory != null && !projectDirectory.isBlank()) {
            Path p = Path.of(projectDirectory.trim()).toAbsolutePath().normalize();
            if (Files.isDirectory(p)) return p;
        }
        String ctx = System.getProperty(WebChatContext.WORKING_DIRECTORY);
        if (ctx != null && !ctx.isBlank()) {
            Path p = Path.of(ctx.trim()).toAbsolutePath().normalize();
            if (Files.isDirectory(p)) return p;
        }
        try {
            Path p = KompileHome.resolvedProjectDirectory().toPath().toAbsolutePath().normalize();
            if (Files.isDirectory(p)) return p;
        } catch (Exception ignored) { }
        return Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
    }

    private static String toRelativePath(String filePath, Path projectRoot) {
        if (filePath == null) return "";
        String trimmed = filePath.trim();
        try {
            Path p = Path.of(trimmed);
            if (p.isAbsolute()) {
                Path norm = p.toAbsolutePath().normalize();
                if (norm.startsWith(projectRoot)) {
                    return projectRoot.relativize(norm).toString().replace('\\', '/');
                }
            }
        } catch (Exception ignored) { }
        return trimmed.replace('\\', '/');
    }

    private static List<String> listIndexedProjectIds(Path baseDir) {
        List<String> ids = new ArrayList<>();
        if (!Files.isDirectory(baseDir)) return ids;
        try (Stream<Path> s = Files.list(baseDir)) {
            s.filter(Files::isDirectory)
                    .filter(d -> Files.isRegularFile(d.resolve("index.db")))
                    .map(d -> d.getFileName().toString())
                    .sorted()
                    .forEach(ids::add);
        } catch (Exception ignored) { }
        return ids;
    }

    private record ResolvedIndex(String projectId, Path projectRoot, Path indexDir, boolean exists) {}
}
