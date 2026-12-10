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

import ai.kompile.app.services.diffindex.DiffIndexEntry;
import ai.kompile.app.services.diffindex.DiffIndexService;
import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.WebChatContext;
import ai.kompile.cli.main.codeindex.ImpactAnalyzer;
import ai.kompile.cli.main.codeindex.IndexDatabase;
import ai.kompile.cli.main.codeindex.IndexFileStore;
import ai.kompile.cli.main.codeindex.LocalCodeIndexer;
import ai.kompile.cli.main.codeindex.ProjectIdResolver;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

/**
 * Slim, backend-agnostic File Context service for Coding Tools (:8084) mirroring the
 * {@code file_context} and {@code file_note} MCP tools without pulling ND4J/KGraph
 * reasoning runtimes onto the companion classpath.
 *
 * <p>Combines:
 * <ul>
 *   <li>Indexed declarations &amp; incoming/outgoing structural relations from
 *       {@code kompile-code-index-core} ({@link IndexDatabase})</li>
 *   <li>Blast-radius dependents &amp; affected tests ({@link ImpactAnalyzer})</li>
 *   <li>Durable per-file notes using the exact {@code kompile-file-notes/v1} JSON store
 *       ({@code data/code-projects/<projectId>/metadata/file-notes.json}) shared with
 *       the CLI {@code file_context}/{@code file_note} MCP tools</li>
 *   <li>Project incidents from {@code .kompile/incidents/*.json} matching the file</li>
 *   <li>Recent edit / conversation history for the file from {@link DiffIndexService}</li>
 *   <li>Exact plain-text rendering of the {@code file_context} MCP payload</li>
 * </ul>
 */
@Service
public class CodingFileContextService {

    private static final Logger log = LoggerFactory.getLogger(CodingFileContextService.class);

    public static final String NOTE_SCHEMA = "kompile-file-notes/v1";
    private static final String NOTE_FILE = "file-notes.json";
    private static final int MAX_NOTES_PER_FILE = 12;
    private static final int MAX_NOTE_CHARS = 4_000;
    private static final int MAX_SYMBOLS = 48;
    private static final int MAX_INDEX_ENTITIES = 96;
    private static final int MAX_INDEX_RELATIONS = 64;
    private static final int MAX_INCIDENTS = 12;
    private static final int MAX_RECENT_EDITS = 30;
    private static final Set<String> SKIP_SYMBOL_TYPES = Set.of("FILE", "PACKAGE", "IMPORT");

    private static final Map<Path, ReentrantLock> NOTE_LOCKS = new ConcurrentHashMap<>();

    private final ObjectMapper mapper;
    private final DiffIndexService diffIndexService;

    @Autowired
    public CodingFileContextService(@Autowired(required = false) DiffIndexService diffIndexService) {
        this.diffIndexService = diffIndexService;
        this.mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    }

    public FileContextResponse lookup(String requestedFilePath,
                                      String projectDirectory,
                                      String explicitProjectId) {
        if (requestedFilePath == null || requestedFilePath.isBlank()) {
            return FileContextResponse.unavailable("", "filePath is required");
        }

        ResolvedTarget target = resolveTarget(requestedFilePath.trim(), projectDirectory, explicitProjectId);
        List<String> warnings = new ArrayList<>();

        List<FileNoteView> notes = readNotes(target.notePath(), target.relativePath(), warnings);
        List<SymbolView> symbols = new ArrayList<>();
        List<RelationView> outgoingRelations = new ArrayList<>();
        List<RelationView> incomingRelations = new ArrayList<>();
        int entityCount = 0;
        int relationCount = 0;
        String indexStatus = target.indexExists() ? "AVAILABLE" : "UNINDEXED";
        String indexGeneration = null;

        if (target.indexExists()) {
            try (IndexDatabase db = IndexDatabase.openReadOnly(target.indexDir())) {
                Map<String, Object> fileGraph = db.getFileGraph(
                        target.relativePath(), MAX_INDEX_ENTITIES, MAX_INDEX_RELATIONS);
                indexGeneration = text(db.getIndexGeneration());
                List<Map<String, Object>> entities = maps(fileGraph.get("entities"));
                entityCount = number(fileGraph.get("entityCount"));
                for (Map<String, Object> entity : entities) {
                    String type = text(entity.get("entityType"));
                    if (symbols.size() < MAX_SYMBOLS && !SKIP_SYMBOL_TYPES.contains(type)) {
                        symbols.add(new SymbolView(
                                type,
                                text(entity.get("name")),
                                text(entity.get("fullyQualifiedName")),
                                text(entity.get("signature")),
                                integer(entity.get("startLine")),
                                integer(entity.get("endLine"))
                        ));
                    }
                }
                outgoingRelations.addAll(extractRelations(maps(fileGraph.get("outgoingRelations")), "outgoing"));
                incomingRelations.addAll(extractRelations(maps(fileGraph.get("incomingRelations")), "incoming"));
                relationCount = outgoingRelations.size() + incomingRelations.size();
            } catch (Exception e) {
                indexStatus = "ERROR";
                warnings.add("Code index lookup failed: " + concise(e));
            }
        } else {
            warnings.add("No local code index found for project '" + target.codeProjectId()
                    + "'. Run 'kompile code-index index' in the project root to populate symbols and relations.");
        }

        List<String> impactedFiles = List.of();
        List<String> affectedTests = List.of();
        List<String> affectedRoutes = List.of();
        if ("AVAILABLE".equals(indexStatus)) {
            try {
                ImpactAnalyzer.ImpactReport impact = ImpactAnalyzer.analyzeFiles(
                        List.of(target.relativePath()), target.indexDir(), 2);
                impactedFiles = List.copyOf(impact.allImpacted());
                affectedTests = List.copyOf(impact.allAffectedTests());
                affectedRoutes = List.copyOf(impact.allAffectedRoutes());
            } catch (Exception e) {
                log.debug("Impact lookup skipped for {}: {}", target.relativePath(), e.getMessage());
            }
        }

        List<IncidentView> incidents = findMatchingIncidents(target.projectRoot(), target.relativePath(), target.absolutePath());
        List<RecentFileEditView> recentEdits = findRecentEdits(target.relativePath(), target.absolutePath());

        String graphStatus = target.graphPath() != null && Files.isRegularFile(target.graphPath())
                ? "PROJECTED"
                : "NOT_PROJECTED";

        boolean fileExists = Files.isRegularFile(target.absolutePath());
        long fileSizeBytes = 0L;
        if (fileExists) {
            try {
                fileSizeBytes = Files.size(target.absolutePath());
            } catch (IOException ignored) { }
        }

        FileContextResponse provisional = new FileContextResponse(
                true,
                fileExists,
                fileSizeBytes,
                target.absolutePath().toString(),
                target.projectRoot().toString(),
                target.codeProjectId(),
                target.relativePath(),
                indexStatus,
                indexGeneration,
                graphStatus,
                target.graphPath() != null ? target.graphPath().toString() : null,
                entityCount,
                relationCount,
                notes,
                symbols,
                outgoingRelations,
                incomingRelations,
                impactedFiles,
                affectedTests,
                affectedRoutes,
                incidents,
                recentEdits,
                warnings,
                ""
        );

        String rendered = renderMcpText(provisional);
        return new FileContextResponse(
                provisional.available(),
                provisional.fileExists(),
                provisional.fileSizeBytes(),
                provisional.absolutePath(),
                provisional.projectRoot(),
                provisional.codeProjectId(),
                provisional.filePath(),
                provisional.indexStatus(),
                provisional.indexGeneration(),
                provisional.graphStatus(),
                provisional.graphPath(),
                provisional.indexedEntityCount(),
                provisional.indexedRelationCount(),
                provisional.notes(),
                provisional.symbols(),
                provisional.outgoingRelations(),
                provisional.incomingRelations(),
                provisional.impactedFiles(),
                provisional.affectedTests(),
                provisional.affectedRoutes(),
                provisional.incidents(),
                provisional.recentEdits(),
                provisional.warnings(),
                rendered
        );
    }

    public NoteMutationResponse addNote(String requestedFilePath,
                                        String projectDirectory,
                                        String explicitProjectId,
                                        String content,
                                        String author,
                                        String sessionId) throws IOException {
        if (requestedFilePath == null || requestedFilePath.isBlank()) {
            throw new IllegalArgumentException("filePath is required");
        }
        String normalizedContent = content == null ? "" : content.trim();
        if (normalizedContent.isEmpty()) {
            throw new IllegalArgumentException("Note content must not be blank");
        }
        if (normalizedContent.length() > MAX_NOTE_CHARS) {
            throw new IllegalArgumentException("Note content exceeds " + MAX_NOTE_CHARS + " characters");
        }

        ResolvedTarget target = resolveTarget(requestedFilePath.trim(), projectDirectory, explicitProjectId);
        String noteId = UUID.randomUUID().toString();
        String effAuthor = (author != null && !author.isBlank()) ? bounded(author.trim(), 120) : "reviewer";
        String effSession = (sessionId != null && !sessionId.isBlank()) ? bounded(sessionId.trim(), 200) : "";

        mutateNotes(target.notePath(), root -> {
            ArrayNode arr = notesArray(root, target.relativePath(), true);
            if (arr.size() >= MAX_NOTES_PER_FILE) {
                throw new IOException("File already has the maximum " + MAX_NOTES_PER_FILE + " notes");
            }
            ObjectNode note = arr.addObject();
            note.put("id", noteId);
            note.put("content", normalizedContent);
            note.put("author", effAuthor);
            note.put("sessionId", effSession);
            note.put("createdAt", Instant.now().toString());
        });

        return new NoteMutationResponse(noteId, lookup(requestedFilePath, projectDirectory, explicitProjectId));
    }

    public NoteMutationResponse deleteNote(String requestedFilePath,
                                           String projectDirectory,
                                           String explicitProjectId,
                                           String noteId) throws IOException {
        if (requestedFilePath == null || requestedFilePath.isBlank()) {
            throw new IllegalArgumentException("filePath is required");
        }
        String targetId = noteId == null ? "" : noteId.trim();
        if (targetId.isEmpty()) {
            throw new IllegalArgumentException("noteId is required");
        }

        ResolvedTarget target = resolveTarget(requestedFilePath.trim(), projectDirectory, explicitProjectId);
        mutateNotes(target.notePath(), root -> {
            ArrayNode arr = notesArray(root, target.relativePath(), false);
            if (arr == null) {
                throw new IOException("File note not found: " + targetId);
            }
            for (int i = 0; i < arr.size(); i++) {
                if (targetId.equals(arr.get(i).path("id").asText())) {
                    arr.remove(i);
                    if (arr.isEmpty() && root.path("files") instanceof ObjectNode filesObj) {
                        filesObj.remove(target.relativePath());
                    }
                    return;
                }
            }
            throw new IOException("File note not found: " + targetId);
        });

        return new NoteMutationResponse(targetId, lookup(requestedFilePath, projectDirectory, explicitProjectId));
    }

    // ------------------------------------------------------------------
    // Target resolution (mirrors FileContextService + CodingToolsCodeIndexController)
    // ------------------------------------------------------------------

    private ResolvedTarget resolveTarget(String requestedFilePath,
                                         String projectDirectory,
                                         String explicitProjectId) {
        Path baseRoot = resolveProjectRoot(projectDirectory);
        Path requested = Path.of(requestedFilePath);
        Path absFile = requested.isAbsolute()
                ? requested.toAbsolutePath().normalize()
                : baseRoot.resolve(requested).toAbsolutePath().normalize();

        // If the file itself sits inside an indexed project root, prefer that project
        Path probeDir = Files.isRegularFile(absFile) && absFile.getParent() != null
                ? absFile.getParent()
                : baseRoot;

        ProjectIdResolver.Resolution resolution = ProjectIdResolver.resolve(explicitProjectId, probeDir);
        String projectId = resolution.projectId();
        Path indexDir = LocalCodeIndexer.getIndexDir(projectId);
        boolean indexExists = Files.isRegularFile(indexDir.resolve("index.db"));

        Path codeRoot = baseRoot;
        if (indexExists) {
            try {
                Map<String, Object> stats = new IndexFileStore(indexDir, mapper).loadMetadata();
                String rootText = text(stats.get("rootPath"));
                if (!rootText.isBlank()) {
                    Path metaRoot = Path.of(rootText).toAbsolutePath().normalize();
                    if (Files.isDirectory(metaRoot)) {
                        codeRoot = metaRoot;
                    }
                }
            } catch (Exception ignored) { }
        } else if (explicitProjectId == null || explicitProjectId.isBlank()) {
            // Fall back to baseRoot resolution if probeDir didn't resolve an indexed project
            ProjectIdResolver.Resolution baseRes = ProjectIdResolver.resolve(null, baseRoot);
            Path baseIdx = LocalCodeIndexer.getIndexDir(baseRes.projectId());
            if (Files.isRegularFile(baseIdx.resolve("index.db"))) {
                projectId = baseRes.projectId();
                indexDir = baseIdx;
                indexExists = true;
            }
        }

        // Compute normalized relative path
        String relPath;
        if (absFile.startsWith(codeRoot)) {
            relPath = codeRoot.relativize(absFile).toString().replace('\\', '/');
        } else if (!requested.isAbsolute()) {
            relPath = requestedFilePath.replace('\\', '/');
            absFile = codeRoot.resolve(relPath).toAbsolutePath().normalize();
        } else {
            relPath = requestedFilePath.replace('\\', '/');
        }

        Path metadataDir = resolveMetadataDir(codeRoot, projectId);
        Path notePath = metadataDir.resolve(NOTE_FILE).normalize();
        Path graphPath = resolveGraphPath(codeRoot, projectId);

        return new ResolvedTarget(absFile, codeRoot, projectId, relPath, indexDir, indexExists, notePath, graphPath);
    }

    private Path resolveMetadataDir(Path projectRoot, String projectId) {
        Path manifest = projectRoot.resolve("kompile.project.json");
        if (Files.isRegularFile(manifest)) {
            try {
                JsonNode root = mapper.readTree(manifest.toFile());
                JsonNode codingProjects = root.path("codingProjects");
                if (codingProjects.isArray()) {
                    for (JsonNode cp : codingProjects) {
                        String id = firstNonBlank(cp.path("codeProjectId").asText(""), cp.path("id").asText(""));
                        if (projectId.equals(id)) {
                            String metaPath = cp.path("metadataPath").asText("");
                            if (!metaPath.isBlank()) {
                                Path configured = Path.of(metaPath);
                                return configured.isAbsolute()
                                        ? configured.normalize()
                                        : projectRoot.resolve(configured).normalize();
                            }
                        }
                    }
                }
            } catch (Exception ignored) { }
        }
        return projectRoot.resolve("data/code-projects").resolve(projectId).resolve("metadata").normalize();
    }

    private Path resolveGraphPath(Path projectRoot, String projectId) {
        Path manifest = projectRoot.resolve("kompile.project.json");
        if (Files.isRegularFile(manifest)) {
            try {
                JsonNode root = mapper.readTree(manifest.toFile());
                JsonNode codingProjects = root.path("codingProjects");
                if (codingProjects.isArray()) {
                    for (JsonNode cp : codingProjects) {
                        String id = firstNonBlank(cp.path("codeProjectId").asText(""), cp.path("id").asText(""));
                        if (projectId.equals(id)) {
                            JsonNode meta = cp.path("metadata");
                            String configured = meta.path("graphPath").asText("");
                            if (configured.isBlank()) {
                                String kb = meta.path("knowledgeBaseId").asText("");
                                if (!kb.isBlank() && !kb.contains("/") && !kb.contains("\\")) {
                                    configured = "data/crawls/" + kb + "/graph.kgraph";
                                }
                            }
                            if (!configured.isBlank()) {
                                Path p = Path.of(configured);
                                return p.isAbsolute() ? p.normalize() : projectRoot.resolve(p).normalize();
                            }
                        }
                    }
                }
            } catch (Exception ignored) { }
        }
        return null;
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

    // ------------------------------------------------------------------
    // Durable file notes (kompile-file-notes/v1)
    // ------------------------------------------------------------------

    private List<FileNoteView> readNotes(Path notePath, String relativePath, List<String> warnings) {
        if (notePath == null || !Files.isRegularFile(notePath)) {
            return List.of();
        }
        try {
            JsonNode root = mapper.readTree(notePath.toFile());
            if (!root.isObject() || !NOTE_SCHEMA.equals(root.path("schema").asText())) {
                return List.of();
            }
            JsonNode arr = root.path("files").path(relativePath);
            if (!arr.isArray()) {
                return List.of();
            }
            List<FileNoteView> out = new ArrayList<>();
            for (JsonNode n : arr) {
                if (!n.isObject()) continue;
                String id = n.path("id").asText("");
                String content = n.path("content").asText("");
                if (id.isBlank() || content.isBlank()) continue;
                String noteSessionId = n.path("sessionId").asText("");
                String noteConvTitle = resolveConversationTitle(noteSessionId, null);
                out.add(new FileNoteView(
                        id,
                        content,
                        n.path("author").asText(""),
                        noteSessionId,
                        noteConvTitle,
                        n.path("createdAt").asText("")
                ));
            }
            // Newest first (matching FileContextService)
            out.sort(Comparator.comparing(FileNoteView::createdAt, Comparator.nullsLast(Comparator.reverseOrder())));
            return out;
        } catch (Exception e) {
            warnings.add("Failed reading file notes: " + concise(e));
            return List.of();
        }
    }

    private interface NoteStoreMutator {
        void mutate(ObjectNode root) throws IOException;
    }

    private void mutateNotes(Path notePath, NoteStoreMutator mutator) throws IOException {
        ReentrantLock lock = NOTE_LOCKS.computeIfAbsent(notePath.toAbsolutePath().normalize(), k -> new ReentrantLock());
        lock.lock();
        try {
            Files.createDirectories(notePath.getParent());
            ObjectNode root;
            if (Files.isRegularFile(notePath)) {
                JsonNode parsed = mapper.readTree(notePath.toFile());
                if (parsed instanceof ObjectNode obj && NOTE_SCHEMA.equals(obj.path("schema").asText())) {
                    root = obj;
                } else {
                    root = emptyNoteStore();
                }
            } else {
                root = emptyNoteStore();
            }
            mutator.mutate(root);
            root.put("schema", NOTE_SCHEMA);
            root.put("updatedAt", Instant.now().toString());

            Path tmp = notePath.getParent().resolve("." + NOTE_FILE + "." + UUID.randomUUID() + ".tmp");
            try {
                byte[] bytes = (mapper.writeValueAsString(root) + "\n").getBytes(StandardCharsets.UTF_8);
                Files.write(tmp, bytes);
                Files.move(tmp, notePath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicEx) {
                if (Files.exists(tmp)) {
                    Files.move(tmp, notePath, StandardCopyOption.REPLACE_EXISTING);
                } else {
                    throw atomicEx;
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
        } finally {
            lock.unlock();
        }
    }

    private ObjectNode emptyNoteStore() {
        ObjectNode root = mapper.createObjectNode();
        root.put("schema", NOTE_SCHEMA);
        root.put("updatedAt", Instant.now().toString());
        root.putObject("files");
        return root;
    }

    private static ArrayNode notesArray(ObjectNode root, String relativePath, boolean create) throws IOException {
        JsonNode filesNode = root.path("files");
        ObjectNode files;
        if (filesNode instanceof ObjectNode existing) {
            files = existing;
        } else {
            if (!create) return null;
            files = root.putObject("files");
        }
        JsonNode existing = files.get(relativePath);
        if (existing == null) {
            return create ? files.putArray(relativePath) : null;
        }
        if (!(existing instanceof ArrayNode arr)) {
            throw new IOException("File note entry is not an array for " + relativePath);
        }
        return arr;
    }

    // ------------------------------------------------------------------
    // Project incidents (.kompile/incidents/*.json)
    // ------------------------------------------------------------------

    private List<IncidentView> findMatchingIncidents(Path projectRoot, String relPath, Path absPath) {
        Path incidentsDir = projectRoot.resolve(".kompile/incidents");
        if (!Files.isDirectory(incidentsDir)) {
            return List.of();
        }
        String relLower = relPath.toLowerCase(Locale.ROOT);
        String fileName = absPath.getFileName() != null ? absPath.getFileName().toString() : relPath;
        String fileNameLower = fileName.toLowerCase(Locale.ROOT);
        int dot = fileNameLower.lastIndexOf('.');
        String stemLower = dot > 2 ? fileNameLower.substring(0, dot) : fileNameLower;

        List<IncidentView> matches = new ArrayList<>();
        try (Stream<Path> stream = Files.list(incidentsDir)) {
            List<Path> jsonFiles = stream
                    .filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".json"))
                    .toList();
            for (Path file : jsonFiles) {
                try {
                    JsonNode node = mapper.readTree(file.toFile());
                    if (!node.isObject()) continue;
                    String status = node.path("status").asText("open");
                    if ("resolved".equalsIgnoreCase(status) || "superseded".equalsIgnoreCase(status)) {
                        continue;
                    }
                    String searchable = (
                            node.path("title").asText("") + " "
                            + node.path("symptom").asText("") + " "
                            + node.path("cause").asText("") + " "
                            + node.path("invariant").asText("") + " "
                            + node.path("scope").toString() + " "
                            + node.path("evidence").toString() + " "
                            + node.path("guardrail").toString()
                    ).toLowerCase(Locale.ROOT);

                    boolean matched = searchable.contains(relLower)
                            || (fileNameLower.length() >= 5 && searchable.contains(fileNameLower))
                            || (stemLower.length() >= 6 && searchable.contains(stemLower));
                    if (!matched) continue;

                    matches.add(new IncidentView(
                            node.path("id").asText(file.getFileName().toString()),
                            node.path("title").asText(""),
                            status,
                            node.path("verification").asText(""),
                            node.path("severity").asText(""),
                            node.path("invariant").asText(""),
                            node.path("guardrail").path("guidance").asText("")
                    ));
                    if (matches.size() >= MAX_INCIDENTS) break;
                } catch (Exception ignored) { }
            }
        } catch (IOException ignored) { }
        return matches;
    }

    // ------------------------------------------------------------------
    // Recent diff history for this file across conversations
    // ------------------------------------------------------------------

    private List<RecentFileEditView> findRecentEdits(String relPath, Path absPath) {
        if (diffIndexService == null) {
            return List.of();
        }
        String absStr = absPath.toString().replace('\\', '/');
        String relNorm = relPath.replace('\\', '/');
        String fileNeedle = absPath.getFileName() != null ? absPath.getFileName().toString() : relNorm;
        List<DiffIndexEntry> raw = diffIndexService.search(
                null, null, fileNeedle, null, null, null, null, 200, "timestamp", "desc");
        List<RecentFileEditView> out = new ArrayList<>();
        for (DiffIndexEntry e : raw) {
            if (e.getFilePath() == null) continue;
            String ep = e.getFilePath().replace('\\', '/');
            if (!ep.equals(absStr) && !ep.equals(relNorm) && !ep.endsWith("/" + relNorm)) {
                continue;
            }
            String convTitle = e.getConversationTitle();
            if (convTitle == null || convTitle.isBlank()) {
                convTitle = resolveConversationTitle(e.getSessionId(), e.getSource());
            }
            out.add(new RecentFileEditView(
                    e.getId(),
                    e.getSessionId(),
                    convTitle,
                    e.getAgent(),
                    e.getSource(),
                    e.getModel(),
                    e.getDiffType() != null ? e.getDiffType() : e.getToolName(),
                    e.getDraftId(),
                    e.getLinesAdded(),
                    e.getLinesRemoved(),
                    e.getTimestamp()
            ));
            if (out.size() >= MAX_RECENT_EDITS) break;
        }
        return out;
    }

    // ------------------------------------------------------------------
    // Exact plain-text rendering matching the file_context MCP tool
    // ------------------------------------------------------------------

    private static String renderMcpText(FileContextResponse ctx) {
        StringBuilder out = new StringBuilder();
        if (!ctx.incidents().isEmpty()) {
            out.append("[Relevant incidents — warn-only historical evidence]\n");
            for (IncidentView inc : ctx.incidents()) {
                out.append("- ").append(inc.id()).append(": ").append(inc.title());
                if (!inc.invariant().isBlank()) {
                    out.append(" | Invariant: ").append(singleLine(inc.invariant(), 260));
                }
                out.append('\n');
            }
            out.append('\n');
        }
        out.append("--- File context (not file contents) ---\n");
        out.append("Identity: ").append(ctx.codeProjectId()).append(':').append(ctx.filePath()).append('\n');
        out.append("Index: ").append(ctx.indexStatus())
                .append(" (entities ").append(ctx.indexedEntityCount())
                .append(", relations ").append(ctx.indexedRelationCount()).append(")\n");
        out.append("KGraph: ").append(ctx.graphStatus());
        if (ctx.graphPath() != null) {
            out.append(" [").append(ctx.graphPath()).append(']');
        }
        out.append('\n');

        if (!ctx.notes().isEmpty()) {
            out.append("Notes (newest first):\n");
            for (FileNoteView note : ctx.notes()) {
                out.append("- [").append(note.id()).append("]");
                if (!note.author().isBlank()) out.append(" (").append(note.author()).append(')');
                out.append(' ').append(singleLine(note.content(), 800)).append('\n');
            }
        }
        if (!ctx.symbols().isEmpty()) {
            out.append("Indexed symbols:\n");
            for (SymbolView s : ctx.symbols()) {
                out.append("- ").append(s.type()).append(' ')
                        .append(firstNonBlank(s.fullyQualifiedName(), s.name()));
                if (s.line() != null) out.append(" @").append(s.line());
                if (!s.signature().isBlank()) out.append(" — ").append(singleLine(s.signature(), 300));
                out.append('\n');
            }
        }
        List<RelationView> allRels = new ArrayList<>(ctx.outgoingRelations());
        allRels.addAll(ctx.incomingRelations());
        if (!allRels.isEmpty()) {
            out.append("Related graph edges:\n");
            for (RelationView r : allRels) {
                out.append("- [").append(r.direction()).append("] ")
                        .append(singleLine(r.source(), 180)).append(" -")
                        .append(r.type()).append("-> ")
                        .append(singleLine(r.target(), 180)).append('\n');
            }
        }
        if (!ctx.impactedFiles().isEmpty()) {
            out.append("Dependents (").append(ctx.impactedFiles().size()).append("): ")
                    .append(String.join(", ", ctx.impactedFiles().subList(0, Math.min(12, ctx.impactedFiles().size()))))
                    .append('\n');
        }
        for (String w : ctx.warnings()) {
            out.append("Warning: ").append(singleLine(w, 500)).append('\n');
        }
        return out.toString();
    }

    // ------------------------------------------------------------------
    // Helpers & DTOs
    // ------------------------------------------------------------------

    private static List<RelationView> extractRelations(List<Map<String, Object>> rows, String direction) {
        List<RelationView> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Map<String, Object> row : rows) {
            String type = firstNonBlank(text(row.get("relationType")), text(row.get("type")));
            String source = firstNonBlank(
                    text(row.get("sourceFqn")),
                    text(row.get("sourceName")),
                    text(row.get("source")));
            String target = firstNonBlank(
                    text(row.get("targetFqn")),
                    text(row.get("targetName")),
                    text(row.get("target")));
            String sourceFile = text(row.get("sourceFile"));
            String targetFile = text(row.get("targetFile"));
            if (type.isBlank() || (source.isBlank() && target.isBlank())) continue;
            String key = direction + "|" + type + "|" + source + "|" + target;
            if (seen.add(key)) {
                out.add(new RelationView(type, source, target, sourceFile, targetFile, direction, "index"));
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> maps(Object value) {
        if (!(value instanceof List<?> list)) return List.of();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                out.add((Map<String, Object>) map);
            }
        }
        return out;
    }

    private static String text(Object v) {
        return v == null ? "" : v.toString().trim();
    }

    private static int number(Object v) {
        return v instanceof Number n ? n.intValue() : 0;
    }

    private static Integer integer(Object v) {
        return v instanceof Number n ? n.intValue() : null;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v;
        }
        return "";
    }

    private static String bounded(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static String singleLine(String s, int max) {
        if (s == null) return "";
        String cleaned = s.replaceAll("[\\r\\n\\t]+", " ").trim();
        return cleaned.length() <= max ? cleaned : cleaned.substring(0, max) + "…";
    }

    private static String concise(Throwable t) {
        if (t == null) return "unknown error";
        return t.getMessage() != null && !t.getMessage().isBlank() ? t.getMessage() : t.getClass().getSimpleName();
    }

    private record ResolvedTarget(
            Path absolutePath,
            Path projectRoot,
            String codeProjectId,
            String relativePath,
            Path indexDir,
            boolean indexExists,
            Path notePath,
            Path graphPath
    ) {}

    private String resolveConversationTitle(String sessionId, String sourceHint) {
        if (diffIndexService == null || sessionId == null || sessionId.isBlank()) {
            return null;
        }
        List<String> hints = (sourceHint != null && !sourceHint.isBlank()) ? List.of(sourceHint) : List.of();
        return diffIndexService.titleResolver().resolveTitle(sessionId, hints, true);
    }

    public record FileNoteView(
            String id,
            String content,
            String author,
            String sessionId,
            String conversationTitle,
            String createdAt
    ) {}

    public record SymbolView(
            String type,
            String name,
            String fullyQualifiedName,
            String signature,
            Integer line,
            Integer endLine
    ) {}

    public record RelationView(
            String type,
            String source,
            String target,
            String sourceFile,
            String targetFile,
            String direction,
            String origin
    ) {}

    public record IncidentView(
            String id,
            String title,
            String status,
            String verification,
            String severity,
            String invariant,
            String guidance
    ) {}

    public record RecentFileEditView(
            String entryId,
            String sessionId,
            String conversationTitle,
            String agent,
            String source,
            String model,
            String diffType,
            String draftId,
            long linesAdded,
            long linesRemoved,
            String timestamp
    ) {}

    public record FileContextResponse(
            boolean available,
            boolean fileExists,
            long fileSizeBytes,
            String absolutePath,
            String projectRoot,
            String codeProjectId,
            String filePath,
            String indexStatus,
            String indexGeneration,
            String graphStatus,
            String graphPath,
            int indexedEntityCount,
            int indexedRelationCount,
            List<FileNoteView> notes,
            List<SymbolView> symbols,
            List<RelationView> outgoingRelations,
            List<RelationView> incomingRelations,
            List<String> impactedFiles,
            List<String> affectedTests,
            List<String> affectedRoutes,
            List<IncidentView> incidents,
            List<RecentFileEditView> recentEdits,
            List<String> warnings,
            String rendered
    ) {
        static FileContextResponse unavailable(String filePath, String reason) {
            return new FileContextResponse(
                    false, false, 0L, filePath, "", "", filePath,
                    reason, null, "UNAVAILABLE", null, 0, 0,
                    List.of(), List.of(), List.of(), List.of(),
                    List.of(), List.of(), List.of(), List.of(), List.of(),
                    List.of(reason), "--- File context ---\nUnavailable: " + reason + "\n"
            );
        }
    }

    public record NoteMutationResponse(
            String noteId,
            FileContextResponse context
    ) {}
}
