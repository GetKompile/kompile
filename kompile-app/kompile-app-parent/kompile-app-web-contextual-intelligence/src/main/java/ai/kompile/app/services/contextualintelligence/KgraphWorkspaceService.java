/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.services.contextualintelligence;

import ai.kompile.app.facts.domain.FactSheet;
import ai.kompile.app.facts.service.FactSheetService;
import ai.kompile.graph.reasoning.confidence.Opinion;
import ai.kompile.graph.reasoning.model.FuzzyTypeMembership;
import ai.kompile.graph.reasoning.model.GraphEntity;
import ai.kompile.graph.reasoning.model.GraphRelation;
import ai.kompile.graph.reasoning.unified.UnifiedGraph;
import ai.kompile.graph.reasoning.unified.UnifiedGraphArchive;
import ai.kompile.knowledgegraph.domain.NodeLevel;
import ai.kompile.knowledgegraph.service.KnowledgeGraphService;
import ai.kompile.knowledgegraph.unified.UnifiedGraphBridge;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

/**
 * Direct portable {@code .kgraph} archive inspection, fuzzy-type &amp; opinion analytics,
 * workspace activation (mounting any {@code .kgraph} as the active Fact Sheet across all pages),
 * and real-time SSE live change broadcasting for Contextual Intelligence (:8083).
 */
@Service
public class KgraphWorkspaceService {

    private static final Logger log = LoggerFactory.getLogger(KgraphWorkspaceService.class);
    private static final int MAX_ARCHIVES = 100;
    private static final int MAX_WALK_DEPTH = 4;
    private static final int DEFAULT_MAX_ENTITIES = 250;
    private static final int DEFAULT_MAX_RELATIONS = 500;
    private static final int MAX_ARTIFACT_PREVIEW_BYTES = 32 * 1024;
    private static final long POLL_INTERVAL_MS = 2_000L;
    private static final long HEARTBEAT_INTERVAL_MS = 25_000L;
    private static final String KGRAPH_MARKER_PREFIX = "[kgraph:";
    private static final String KGRAPH_MARKER_SUFFIX = "]";

    private final FactSheetService factSheetService;
    private final UnifiedGraphBridge unifiedGraphBridge;
    private final KnowledgeGraphService knowledgeGraphService;
    private final List<Path> explicitSearchRoots;
    private final CopyOnWriteArrayList<SseEmitter> emitters = new CopyOnWriteArrayList<>();
    private final Map<Long, Long> importedMtimeBySheetId = new ConcurrentHashMap<>();
    private final AtomicLong revision = new AtomicLong(0L);
    private final AtomicBoolean schedulerStarted = new AtomicBoolean(false);
    private final Object pollLock = new Object();

    private ScheduledExecutorService scheduler;
    private volatile long lastHeartbeatAtMs = System.currentTimeMillis();
    private volatile LiveSnapshotState lastState;

    @Autowired
    public KgraphWorkspaceService(
            @Autowired(required = false) FactSheetService factSheetService,
            @Autowired(required = false) UnifiedGraphBridge unifiedGraphBridge,
            @Autowired(required = false) KnowledgeGraphService knowledgeGraphService) {
        this(factSheetService, unifiedGraphBridge, knowledgeGraphService, null);
    }

    /** Constructor for deterministic unit tests with explicit scan roots. */
    public KgraphWorkspaceService(FactSheetService factSheetService, List<Path> explicitSearchRoots) {
        this(factSheetService, null, null, explicitSearchRoots);
    }

    /** Full constructor for unit tests exercising workspace activation & import. */
    public KgraphWorkspaceService(
            FactSheetService factSheetService,
            UnifiedGraphBridge unifiedGraphBridge,
            KnowledgeGraphService knowledgeGraphService,
            List<Path> explicitSearchRoots) {
        this.factSheetService = factSheetService;
        this.unifiedGraphBridge = unifiedGraphBridge;
        this.knowledgeGraphService = knowledgeGraphService;
        this.explicitSearchRoots = explicitSearchRoots;
    }

    // ------------------------------------------------------------------
    // Archive discovery & inspection
    // ------------------------------------------------------------------

    public List<KgraphArchiveSummary> listArchives(String projectDirectory) {
        List<Path> roots = resolveSearchRoots(projectDirectory);
        Set<Path> discovered = new LinkedHashSet<>();
        for (Path root : roots) {
            if (root == null || !Files.isDirectory(root)) continue;
            try (Stream<Path> walk = Files.walk(root, MAX_WALK_DEPTH, FileVisitOption.FOLLOW_LINKS)) {
                walk.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".kgraph"))
                        .forEach(p -> {
                            if (discovered.size() < MAX_ARCHIVES) {
                                discovered.add(p.toAbsolutePath().normalize());
                            }
                        });
            } catch (Exception e) {
                log.debug("Skipping .kgraph scan under {}: {}", root, e.getMessage());
            }
        }

        List<KgraphArchiveSummary> out = new ArrayList<>();
        for (Path path : discovered) {
            out.add(summarizeArchive(path));
        }
        out.sort(Comparator.comparing(
                KgraphArchiveSummary::lastModified,
                Comparator.nullsLast(Comparator.reverseOrder())));
        return out;
    }

    public KgraphInspectResponse inspectArchive(String archivePath, int maxEntities, int maxRelations) throws IOException {
        if (archivePath == null || archivePath.isBlank()) {
            throw new IllegalArgumentException("path is required");
        }
        Path path = Path.of(archivePath.trim()).toAbsolutePath().normalize();
        if (!Files.isRegularFile(path)) {
            throw new IOException("Archive not found: " + path);
        }

        int entCap = Math.max(1, Math.min(maxEntities > 0 ? maxEntities : DEFAULT_MAX_ENTITIES, 2000));
        int relCap = Math.max(1, Math.min(maxRelations > 0 ? maxRelations : DEFAULT_MAX_RELATIONS, 4000));

        try (UnifiedGraphArchive archive = UnifiedGraphArchive.open(path)) {
            Map<String, Object> manifest = archive.manifest() != null ? archive.manifest() : Map.of();
            Map<String, Object> schemaIndex;
            try {
                schemaIndex = archive.schemaIndex();
            } catch (Exception ignored) {
                schemaIndex = Map.of();
            }

            List<ArtifactSummary> artifactSummaries = new ArrayList<>();
            for (UnifiedGraphArchive.ArtifactInfo info : archive.artifacts()) {
                artifactSummaries.add(new ArtifactSummary(info.name(), info.bytes(), guessContentType(info.name())));
            }

            Map<String, String> labelById = new LinkedHashMap<>();
            Map<String, Integer> crispTypeCounts = new LinkedHashMap<>();
            Map<String, FuzzyTypeBucket> fuzzyBuckets = new LinkedHashMap<>();
            int multiTypeEntities = 0;
            int entityOpinionCount = 0;
            int conflictedOpinions = 0;
            int vacuousOpinions = 0;
            double beliefSum = 0.0;
            double uncertaintySum = 0.0;

            List<EntityView> entityViews = new ArrayList<>();
            Map<String, Integer> predicateCounts = new LinkedHashMap<>();
            int relationOpinionCount = 0;
            List<RelationView> relationViews = new ArrayList<>();
            Map<String, Object> metadata = Map.of();

            boolean withinFullBudget = archive.entityCount() <= entCap && archive.linkCount() <= relCap;
            if (withinFullBudget || !archive.hasCompactTopology()) {
                UnifiedGraph graph = withinFullBudget
                        ? archive.materializeForReasoning(entCap, relCap)
                        : UnifiedGraph.load(path);
                metadata = graph.meta() != null ? graph.meta() : Map.of();

                for (GraphEntity e : graph.entities()) {
                    labelById.put(e.id(), e.label() != null && !e.label().isBlank() ? e.label() : e.id());
                }

                for (GraphEntity e : graph.entities()) {
                    if (entityViews.size() >= entCap) break;
                    String primaryType = e.type() != null && !e.type().isBlank() ? e.type() : "Entity";
                    crispTypeCounts.merge(primaryType, 1, Integer::sum);

                    List<FuzzyMembershipView> fuzzyViews = new ArrayList<>();
                    for (FuzzyTypeMembership fm : e.fuzzyTypeMemberships()) {
                        fuzzyViews.add(new FuzzyMembershipView(fm.type(), fm.degree(), fm.source(), fm.asserted()));
                        fuzzyBuckets.computeIfAbsent(fm.type(), k -> new FuzzyTypeBucket()).add(fm.degree(), fm.asserted());
                    }
                    if (fuzzyViews.size() > 1) {
                        multiTypeEntities++;
                    }

                    Opinion op = graph.entityOpinion(e.id());
                    OpinionView opView = null;
                    if (op != null) {
                        entityOpinionCount++;
                        beliefSum += op.belief();
                        uncertaintySum += op.uncertainty();
                        if (op.isConflicted(0.25)) conflictedOpinions++;
                        if (op.isVacuous()) vacuousOpinions++;
                        opView = toOpinionView(op);
                    }

                    Map<String, Object> safeAttrs = boundedAttributes(e.attributes());
                    entityViews.add(new EntityView(
                            e.id(),
                            labelById.getOrDefault(e.id(), e.id()),
                            primaryType,
                            e.weight(),
                            e.confidence(),
                            List.copyOf(e.tags()),
                            List.copyOf(e.typeMemberships()),
                            fuzzyViews,
                            opView,
                            safeAttrs
                    ));
                }

                Set<String> visibleEntityIds = new LinkedHashSet<>();
                for (EntityView ev : entityViews) {
                    visibleEntityIds.add(ev.id());
                }
                List<GraphRelation> inWindowRels = new ArrayList<>();
                List<GraphRelation> fallbackRels = new ArrayList<>();
                for (GraphRelation r : graph.relations()) {
                    boolean srcIn = visibleEntityIds.contains(r.sourceId());
                    boolean dstIn = visibleEntityIds.contains(r.targetId());
                    if (srcIn && dstIn) {
                        if (inWindowRels.size() < relCap) {
                            inWindowRels.add(r);
                        }
                    } else if ((srcIn || dstIn) && fallbackRels.size() < relCap) {
                        fallbackRels.add(r);
                    }
                    if (inWindowRels.size() >= relCap) break;
                }
                List<GraphRelation> chosenRels = new ArrayList<>(inWindowRels);
                for (GraphRelation r : fallbackRels) {
                    if (chosenRels.size() >= relCap) break;
                    chosenRels.add(r);
                }

                for (GraphRelation r : chosenRels) {
                    String relType = r.type() != null && !r.type().isBlank() ? r.type() : "RELATED_TO";
                    predicateCounts.merge(relType, 1, Integer::sum);

                    Opinion op = graph.relationOpinion(r.id());
                    OpinionView opView = null;
                    if (op != null) {
                        relationOpinionCount++;
                        beliefSum += op.belief();
                        uncertaintySum += op.uncertainty();
                        if (op.isConflicted(0.25)) conflictedOpinions++;
                        if (op.isVacuous()) vacuousOpinions++;
                        opView = toOpinionView(op);
                    }

                    relationViews.add(new RelationView(
                            r.id(),
                            r.sourceId(),
                            labelById.getOrDefault(r.sourceId(), r.sourceId()),
                            r.targetId(),
                            labelById.getOrDefault(r.targetId(), r.targetId()),
                            relType,
                            r.weight(),
                            r.confidence(),
                            r.strength(),
                            r.directed(),
                            opView
                    ));
                }
            } else {
                // Bounded streaming inspection for archives larger than the requested display window:
                // avoids failing with "exceeds archive materialization budget" and streams only the
                // requested slice of entities and connected links.
                Object rawMeta = manifest.get("meta");
                if (rawMeta instanceof Map<?, ?> metaMap) {
                    Map<String, Object> copy = new LinkedHashMap<>();
                    metaMap.forEach((k, v) -> {
                        if (k != null) copy.put(String.valueOf(k), v);
                    });
                    metadata = copy;
                }

                try (UnifiedGraphArchive.EntityRecordCursor cursor = archive.openEntityRecords()) {
                    UnifiedGraphArchive.EntityRecord rec;
                    while (entityViews.size() < entCap && (rec = cursor.next()) != null) {
                        GraphEntity e = rec.entity();
                        String label = e.label() != null && !e.label().isBlank() ? e.label() : e.id();
                        labelById.put(e.id(), label);

                        String primaryType = e.type() != null && !e.type().isBlank() ? e.type() : "Entity";
                        crispTypeCounts.merge(primaryType, 1, Integer::sum);

                        List<FuzzyMembershipView> fuzzyViews = new ArrayList<>();
                        for (FuzzyTypeMembership fm : e.fuzzyTypeMemberships()) {
                            fuzzyViews.add(new FuzzyMembershipView(fm.type(), fm.degree(), fm.source(), fm.asserted()));
                            fuzzyBuckets.computeIfAbsent(fm.type(), k -> new FuzzyTypeBucket()).add(fm.degree(), fm.asserted());
                        }
                        if (fuzzyViews.size() > 1) {
                            multiTypeEntities++;
                        }

                        Opinion op = rec.opinion();
                        OpinionView opView = null;
                        if (op != null) {
                            entityOpinionCount++;
                            beliefSum += op.belief();
                            uncertaintySum += op.uncertainty();
                            if (op.isConflicted(0.25)) conflictedOpinions++;
                            if (op.isVacuous()) vacuousOpinions++;
                            opView = toOpinionView(op);
                        }

                        Map<String, Object> safeAttrs = boundedAttributes(e.attributes());
                        entityViews.add(new EntityView(
                                e.id(),
                                label,
                                primaryType,
                                e.weight(),
                                e.confidence(),
                                List.copyOf(e.tags()),
                                List.copyOf(e.typeMemberships()),
                                fuzzyViews,
                                opView,
                                safeAttrs
                        ));
                    }
                }

                int maxLinkScan = Math.max(relCap * 40, 200_000);
                List<UnifiedGraphArchive.Link> inWindowLinks = new ArrayList<>();
                List<UnifiedGraphArchive.Link> fallbackLinks = new ArrayList<>();
                try (UnifiedGraphArchive.LinkCursor cursor = archive.openLinks()) {
                    UnifiedGraphArchive.Link link;
                    int scanned = 0;
                    while (scanned < maxLinkScan && inWindowLinks.size() < relCap && (link = cursor.next()) != null) {
                        scanned++;
                        boolean srcIn = labelById.containsKey(link.sourceId());
                        boolean dstIn = labelById.containsKey(link.targetId());
                        if (srcIn && dstIn) {
                            inWindowLinks.add(link);
                        } else if ((srcIn || dstIn) && fallbackLinks.size() < relCap) {
                            fallbackLinks.add(link);
                        }
                    }
                }

                List<UnifiedGraphArchive.Link> chosenLinks = new ArrayList<>(inWindowLinks);
                for (UnifiedGraphArchive.Link link : fallbackLinks) {
                    if (chosenLinks.size() >= relCap) break;
                    chosenLinks.add(link);
                }

                for (UnifiedGraphArchive.Link link : chosenLinks) {
                    String relType = link.type() != null && !link.type().isBlank() ? link.type() : "RELATED_TO";
                    predicateCounts.merge(relType, 1, Integer::sum);

                    Opinion op = link.opinion();
                    OpinionView opView = null;
                    if (op != null) {
                        relationOpinionCount++;
                        beliefSum += op.belief();
                        uncertaintySum += op.uncertainty();
                        if (op.isConflicted(0.25)) conflictedOpinions++;
                        if (op.isVacuous()) vacuousOpinions++;
                        opView = toOpinionView(op);
                    }

                    double strength = link.weight() * link.confidence();
                    relationViews.add(new RelationView(
                            link.id(),
                            link.sourceId(),
                            labelById.getOrDefault(link.sourceId(), link.sourceId()),
                            link.targetId(),
                            labelById.getOrDefault(link.targetId(), link.targetId()),
                            relType,
                            link.weight(),
                            link.confidence(),
                            strength,
                            link.directed(),
                            opView
                    ));
                }
            }

            List<FuzzyTypeSummary> fuzzySummaries = new ArrayList<>();
            for (Map.Entry<String, FuzzyTypeBucket> entry : fuzzyBuckets.entrySet()) {
                FuzzyTypeBucket b = entry.getValue();
                fuzzySummaries.add(new FuzzyTypeSummary(
                        entry.getKey(),
                        b.count,
                        b.assertedCount,
                        b.count - b.assertedCount,
                        b.count > 0 ? b.degreeSum / b.count : 0.0
                ));
            }
            fuzzySummaries.sort(Comparator.comparingInt(FuzzyTypeSummary::entityCount).reversed());

            int totalOpinions = entityOpinionCount + relationOpinionCount;
            LogicSummary logicSummary = new LogicSummary(
                    entityOpinionCount,
                    relationOpinionCount,
                    conflictedOpinions,
                    vacuousOpinions,
                    totalOpinions > 0 ? beliefSum / totalOpinions : 0.0,
                    totalOpinions > 0 ? uncertaintySum / totalOpinions : 0.0,
                    multiTypeEntities
            );

            KgraphArchiveSummary summary = summarizeArchive(path);
            return new KgraphInspectResponse(
                    summary,
                    manifest,
                    schemaIndex,
                    metadata,
                    crispTypeCounts,
                    predicateCounts,
                    fuzzySummaries,
                    logicSummary,
                    artifactSummaries,
                    entityViews,
                    relationViews,
                    archive.entityCount() > entityViews.size() || archive.linkCount() > relationViews.size()
            );
        }
    }

    public ArtifactPreview readArtifact(String archivePath, String artifactName) throws IOException {
        if (archivePath == null || archivePath.isBlank()) {
            throw new IllegalArgumentException("path is required");
        }
        if (artifactName == null || artifactName.isBlank()) {
            throw new IllegalArgumentException("name is required");
        }
        Path path = Path.of(archivePath.trim()).toAbsolutePath().normalize();
        if (!Files.isRegularFile(path)) {
            throw new IOException("Archive not found: " + path);
        }
        try (UnifiedGraphArchive archive = UnifiedGraphArchive.open(path)) {
            String trimmedName = artifactName.trim();
            UnifiedGraphArchive.ArtifactContent content = archive.readArtifact(trimmedName, MAX_ARTIFACT_PREVIEW_BYTES);
            if (content == null) {
                throw new IOException("Artifact not found in archive: " + artifactName);
            }
            String text = new String(content.bytes(), StandardCharsets.UTF_8);
            return new ArtifactPreview(trimmedName, guessContentType(trimmedName), text, content.truncated(), content.totalBytes());
        }
    }

    private static String guessContentType(String name) {
        if (name == null) return "application/octet-stream";
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        if (lower.endsWith(".json") || lower.endsWith(".jsonl")) return "application/json";
        if (lower.endsWith(".owl") || lower.endsWith(".xml") || lower.endsWith(".rdf")) return "application/xml";
        if (lower.endsWith(".ttl") || lower.endsWith(".psl") || lower.endsWith(".fol") || lower.endsWith(".txt") || lower.endsWith(".md")) {
            return "text/plain";
        }
        return "application/octet-stream";
    }

    // ------------------------------------------------------------------
    // Workspace Activation (Mount .kgraph as active Fact Sheet for all pages)
    // ------------------------------------------------------------------

    /**
     * Activate a portable {@code .kgraph} archive as the active workspace graph across all
     * Contextual Intelligence pages (Explore, Ask & QA, Build, Ontology, Reasoning, Audit).
     *
     * <p>Finds or creates a dedicated {@link FactSheet} linked to the normalized archive path,
     * imports the archive via {@link UnifiedGraphBridge} if it is newly created, empty, stale,
     * or {@code reload} is requested, and activates that Fact Sheet.</p>
     */
    public KgraphActivationResult activateArchive(String archivePath, Long requestedFactSheetId, boolean reload)
            throws IOException {
        if (archivePath == null || archivePath.isBlank()) {
            throw new IllegalArgumentException("path is required");
        }
        Path path = Path.of(archivePath.trim()).toAbsolutePath().normalize();
        if (!Files.isRegularFile(path)) {
            throw new IOException("Archive not found: " + path);
        }
        if (factSheetService == null || unifiedGraphBridge == null) {
            throw new IllegalStateException("Workspace graph activation requires FactSheetService and UnifiedGraphBridge");
        }

        String normalizedPath = path.toString();
        String fileName = path.getFileName().toString();
        long fileMtime = Files.getLastModifiedTime(path).toMillis();
        String lastModified = Instant.ofEpochMilli(fileMtime).toString();

        FactSheet targetSheet;
        boolean newlyCreated = false;
        if (requestedFactSheetId != null) {
            targetSheet = factSheetService.getSheetById(requestedFactSheetId)
                    .orElseThrow(() -> new IllegalArgumentException("Fact sheet not found: " + requestedFactSheetId));
        } else {
            Optional<FactSheet> existing = findSheetForArchivePath(normalizedPath);
            if (existing.isPresent()) {
                targetSheet = existing.get();
            } else {
                String uniqueName = pickUniqueSheetName(path);
                String desc = KGRAPH_MARKER_PREFIX + normalizedPath + KGRAPH_MARKER_SUFFIX
                        + " Loaded from portable .kgraph archive";
                targetSheet = factSheetService.createSheet(uniqueName, desc, "#2563eb", "hub");
                newlyCreated = true;
            }
        }

        Long sheetId = targetSheet.getId();
        Long lastImported = importedMtimeBySheetId.get(sheetId);
        long existingNodes = countExistingNodes(sheetId);
        boolean needsImport = reload || newlyCreated || lastImported == null || lastImported != fileMtime || existingNodes == 0;

        int nodes;
        int edges;
        int embeddings;
        int atoms;
        boolean imported = false;

        if (needsImport) {
            UnifiedGraphBridge.ImportSummary summary = unifiedGraphBridge.importFromFile(path, sheetId);
            importedMtimeBySheetId.put(sheetId, fileMtime);
            nodes = summary.nodes();
            edges = summary.edges();
            embeddings = summary.embeddings();
            atoms = summary.atoms();
            imported = true;
            log.info("Imported .kgraph archive {} into fact sheet #{} ({}): {} nodes, {} edges, {} atoms",
                    fileName, sheetId, targetSheet.getName(), nodes, edges, atoms);
        } else {
            KgraphArchiveSummary summary = summarizeArchive(path);
            nodes = summary.entityCount();
            edges = summary.linkCount();
            embeddings = 0;
            atoms = 0;
        }

        FactSheet activated = factSheetService.activateSheet(sheetId);
        try {
            pollOnce();
        } catch (Exception ignored) {
            // Best-effort SSE refresh notification
        }

        return new KgraphActivationResult(
                activated.getId(),
                activated.getName(),
                normalizedPath,
                fileName,
                nodes,
                edges,
                embeddings,
                atoms,
                imported,
                lastModified
        );
    }

    /**
     * Returns the currently active {@code .kgraph} archive if the active {@link FactSheet}
     * is backed by a mounted {@code .kgraph} archive, or {@code null} when a regular Fact Sheet is active.
     */
    public ActiveKgraphState getActiveArchive() {
        if (factSheetService == null) {
            return null;
        }
        try {
            FactSheet active = factSheetService.getActiveSheet();
            if (active == null) {
                return null;
            }
            String archivePath = extractKgraphPath(active.getDescription());
            if (archivePath == null || archivePath.isBlank()) {
                return null;
            }
            Path p = Path.of(archivePath);
            String fileName = p.getFileName() != null ? p.getFileName().toString() : archivePath;
            String lastMod = null;
            if (Files.isRegularFile(p)) {
                lastMod = Files.getLastModifiedTime(p).toInstant().toString();
            }
            return new ActiveKgraphState(archivePath, fileName, active.getId(), active.getName(), lastMod);
        } catch (Exception e) {
            log.debug("Could not resolve active .kgraph archive: {}", e.getMessage());
            return null;
        }
    }

    private Optional<FactSheet> findSheetForArchivePath(String normalizedPath) {
        String marker = KGRAPH_MARKER_PREFIX + normalizedPath + KGRAPH_MARKER_SUFFIX;
        List<FactSheet> all = factSheetService.getAllSheets();
        if (all == null) {
            return Optional.empty();
        }
        for (FactSheet sheet : all) {
            if (sheet.getDescription() != null && sheet.getDescription().contains(marker)) {
                return Optional.of(sheet);
            }
        }
        return Optional.empty();
    }

    private String pickUniqueSheetName(Path path) {
        String baseName = path.getFileName().toString();
        if (factSheetService.getSheetByName(baseName).isEmpty()) {
            return baseName;
        }
        Path parent = path.getParent();
        if (parent != null && parent.getFileName() != null) {
            String withParent = parent.getFileName() + " / " + baseName;
            if (factSheetService.getSheetByName(withParent).isEmpty()) {
                return withParent;
            }
        }
        for (int i = 2; i < 100; i++) {
            String numbered = baseName + " (" + i + ")";
            if (factSheetService.getSheetByName(numbered).isEmpty()) {
                return numbered;
            }
        }
        return baseName + " (" + System.currentTimeMillis() + ")";
    }

    public long countSheetEntities(Long sheetId) {
        return countExistingNodes(sheetId);
    }

    public byte[] exportFactSheetKgraph(Long factSheetId) throws IOException {
        if (unifiedGraphBridge == null) {
            throw new IllegalStateException("UnifiedGraphBridge is unavailable for .kgraph export");
        }
        return unifiedGraphBridge.exportBytes(factSheetId);
    }

    public void exportFactSheetKgraphToFile(Long factSheetId, Path target) throws IOException {
        if (unifiedGraphBridge == null) {
            throw new IllegalStateException("UnifiedGraphBridge is unavailable for .kgraph export");
        }
        if (target.getParent() != null) {
            Files.createDirectories(target.getParent());
        }
        unifiedGraphBridge.exportToFile(target, factSheetId);
    }

    public Optional<KgraphArchiveSummary> summarizeArchiveIfExists(Path archivePath) {
        if (archivePath == null || !Files.isRegularFile(archivePath)) {
            return Optional.empty();
        }
        try {
            return Optional.of(summarizeArchive(archivePath));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    private long countExistingNodes(Long sheetId) {
        if (knowledgeGraphService == null || sheetId == null) {
            return 0L;
        }
        try {
            return knowledgeGraphService.countNodesByTypeInFactSheet(sheetId, NodeLevel.ENTITY)
                    + knowledgeGraphService.countNodesByTypeInFactSheet(sheetId, NodeLevel.CUSTOM);
        } catch (Exception e) {
            return 0L;
        }
    }

    public static String extractKgraphPath(String description) {
        if (description == null) {
            return null;
        }
        int start = description.indexOf(KGRAPH_MARKER_PREFIX);
        if (start < 0) {
            return null;
        }
        int pathStart = start + KGRAPH_MARKER_PREFIX.length();
        int end = description.indexOf(KGRAPH_MARKER_SUFFIX, pathStart);
        if (end <= pathStart) {
            return null;
        }
        return description.substring(pathStart, end).trim();
    }

    // ------------------------------------------------------------------
    // Real-Time SSE Live Events
    // ------------------------------------------------------------------

    public SseEmitter subscribe() {
        ensureSchedulerStarted();
        SseEmitter emitter = new SseEmitter(0L);
        emitters.add(emitter);

        Runnable cleanup = () -> emitters.remove(emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(ex -> cleanup.run());

        LiveGraphEvent initial = currentSnapshot();
        try {
            emitter.send(SseEmitter.event()
                    .name("snapshot")
                    .id(String.valueOf(initial.revision()))
                    .data(initial, MediaType.APPLICATION_JSON));
        } catch (Exception e) {
            emitters.remove(emitter);
        }
        return emitter;
    }

    public LiveGraphEvent currentSnapshot() {
        synchronized (pollLock) {
            LiveSnapshotState current = captureLiveState();
            if (lastState == null) {
                lastState = current;
                revision.compareAndSet(0L, 1L);
            }
            return new LiveGraphEvent(
                    "snapshot",
                    revision.get(),
                    current.kgraphs().size(),
                    current.factSheets().size(),
                    current.totalKgraphEntities(),
                    current.totalKgraphLinks(),
                    List.of(),
                    List.of(),
                    Instant.now().toString()
            );
        }
    }

    public LiveGraphEvent pollOnce() {
        synchronized (pollLock) {
            LiveSnapshotState prev = lastState;
            LiveSnapshotState next = captureLiveState();
            if (prev == null) {
                lastState = next;
                revision.compareAndSet(0L, 1L);
                return null;
            }

            List<String> changedKgraphs = diffMapKeys(prev.kgraphs(), next.kgraphs());
            List<Long> changedFactSheets = diffMapKeys(prev.factSheets(), next.factSheets());
            boolean changed = !changedKgraphs.isEmpty()
                    || !changedFactSheets.isEmpty()
                    || prev.kgraphs().size() != next.kgraphs().size()
                    || prev.factSheets().size() != next.factSheets().size();

            if (!changed) {
                return null;
            }

            lastState = next;
            long rev = revision.incrementAndGet();
            LiveGraphEvent event = new LiveGraphEvent(
                    "graph-update",
                    rev,
                    next.kgraphs().size(),
                    next.factSheets().size(),
                    next.totalKgraphEntities(),
                    next.totalKgraphLinks(),
                    changedKgraphs,
                    changedFactSheets,
                    Instant.now().toString()
            );
            broadcast("graph-update", event);
            return event;
        }
    }

    @PreDestroy
    public void shutdown() {
        ScheduledExecutorService exec = scheduler;
        if (exec != null) {
            exec.shutdownNow();
        }
        for (SseEmitter emitter : emitters) {
            try {
                emitter.complete();
            } catch (Exception ignored) { }
        }
        emitters.clear();
    }

    private void ensureSchedulerStarted() {
        if (schedulerStarted.compareAndSet(false, true)) {
            scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "contextual-intelligence-live-events");
                t.setDaemon(true);
                return t;
            });
            scheduler.scheduleWithFixedDelay(this::tick, POLL_INTERVAL_MS, POLL_INTERVAL_MS, TimeUnit.MILLISECONDS);
        }
    }

    private void tick() {
        if (emitters.isEmpty()) {
            return;
        }
        try {
            LiveGraphEvent update = pollOnce();
            long now = System.currentTimeMillis();
            if (update == null && now - lastHeartbeatAtMs >= HEARTBEAT_INTERVAL_MS) {
                lastHeartbeatAtMs = now;
                broadcast("heartbeat", Map.of(
                        "revision", revision.get(),
                        "timestamp", Instant.now().toString(),
                        "subscribers", emitters.size()
                ));
            }
        } catch (Exception e) {
            log.debug("Contextual Intelligence live events tick error: {}", e.getMessage());
        }
    }

    private void broadcast(String eventName, Object payload) {
        if (emitters.isEmpty()) return;
        lastHeartbeatAtMs = System.currentTimeMillis();
        String id = String.valueOf(revision.get());
        List<SseEmitter> dead = new ArrayList<>();
        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(SseEmitter.event()
                        .name(eventName)
                        .id(id)
                        .data(payload, MediaType.APPLICATION_JSON));
            } catch (Exception e) {
                dead.add(emitter);
            }
        }
        if (!dead.isEmpty()) {
            emitters.removeAll(dead);
        }
    }

    private LiveSnapshotState captureLiveState() {
        Map<String, String> kgraphs = new LinkedHashMap<>();
        int totalEntities = 0;
        int totalLinks = 0;
        for (KgraphArchiveSummary a : listArchives(null)) {
            kgraphs.put(a.path(), a.sizeBytes() + "|" + a.lastModified() + "|" + a.entityCount() + "|" + a.linkCount());
            totalEntities += Math.max(0, a.entityCount());
            totalLinks += Math.max(0, a.linkCount());
        }

        Map<Long, String> sheets = new LinkedHashMap<>();
        if (factSheetService != null) {
            try {
                for (FactSheet fs : factSheetService.getAllSheets()) {
                    if (fs.getId() != null) {
                        sheets.put(fs.getId(), String.valueOf(fs.getUpdatedAt()) + "|" + fs.getName());
                    }
                }
            } catch (Exception e) {
                log.debug("FactSheet snapshot skipped during live poll: {}", e.getMessage());
            }
        }
        return new LiveSnapshotState(kgraphs, sheets, totalEntities, totalLinks);
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private KgraphArchiveSummary summarizeArchive(Path path) {
        long size = 0L;
        String lastMod = null;
        try {
            size = Files.size(path);
            lastMod = Files.getLastModifiedTime(path).toInstant().toString();
        } catch (IOException ignored) { }

        int formatVersion = 0;
        int entityCount = 0;
        int linkCount = 0;
        boolean compactTopology = false;
        boolean journalMutations = false;
        String error = null;

        try (UnifiedGraphArchive archive = UnifiedGraphArchive.open(path)) {
            formatVersion = archive.formatVersion();
            entityCount = archive.entityCount();
            linkCount = archive.linkCount();
            compactTopology = archive.hasCompactTopology();
            journalMutations = archive.hasJournalMutations();
        } catch (Exception e) {
            error = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
        }

        String name = path.getFileName() != null ? path.getFileName().toString() : path.toString();
        String parentLabel = path.getParent() != null && path.getParent().getFileName() != null
                ? path.getParent().getFileName().toString()
                : "";

        return new KgraphArchiveSummary(
                path.toString(),
                name,
                parentLabel,
                size,
                lastMod,
                formatVersion,
                entityCount,
                linkCount,
                compactTopology,
                journalMutations,
                error
        );
    }

    private List<Path> resolveSearchRoots(String projectDirectory) {
        if (explicitSearchRoots != null) {
            return explicitSearchRoots;
        }
        Set<Path> roots = new LinkedHashSet<>();
        if (projectDirectory != null && !projectDirectory.isBlank()) {
            Path p = Path.of(projectDirectory.trim()).toAbsolutePath().normalize();
            roots.add(p.resolve("data/crawls"));
            roots.add(p.resolve("data"));
            roots.add(p);
        }
        Path cwd = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        roots.add(cwd.resolve("data/crawls"));
        roots.add(cwd.resolve("data"));
        Path homeKompile = Path.of(System.getProperty("user.home", "."), ".kompile").toAbsolutePath().normalize();
        roots.add(homeKompile.resolve("data/crawls"));
        roots.add(homeKompile.resolve("data/fact-sheets"));
        roots.add(homeKompile.resolve("graphs"));
        roots.add(homeKompile.resolve("fact-sheets"));
        return List.copyOf(roots);
    }

    private static OpinionView toOpinionView(Opinion op) {
        return new OpinionView(
                op.belief(),
                op.disbelief(),
                op.uncertainty(),
                op.baseRate(),
                op.expectation(),
                op.isConflicted(0.25),
                op.isVacuous()
        );
    }

    private static Map<String, Object> boundedAttributes(Map<String, Object> attrs) {
        if (attrs == null || attrs.isEmpty()) return Map.of();
        Map<String, Object> out = new LinkedHashMap<>();
        int count = 0;
        for (Map.Entry<String, Object> entry : attrs.entrySet()) {
            if (count >= 24) break;
            Object val = entry.getValue();
            if (val == null) continue;
            String s = String.valueOf(val);
            if (s.length() > 400) s = s.substring(0, 400) + "…";
            out.put(entry.getKey(), s);
            count++;
        }
        return out;
    }

    private static <K, V> List<K> diffMapKeys(Map<K, V> prev, Map<K, V> next) {
        List<K> changed = new ArrayList<>();
        for (Map.Entry<K, V> e : next.entrySet()) {
            if (!Objects.equals(prev.get(e.getKey()), e.getValue())) {
                changed.add(e.getKey());
            }
        }
        return changed;
    }

    private static final class FuzzyTypeBucket {
        int count;
        int assertedCount;
        double degreeSum;

        void add(double degree, boolean asserted) {
            count++;
            if (asserted) assertedCount++;
            degreeSum += degree;
        }
    }

    private record LiveSnapshotState(
            Map<String, String> kgraphs,
            Map<Long, String> factSheets,
            int totalKgraphEntities,
            int totalKgraphLinks
    ) {}

    public record KgraphArchiveSummary(
            String path,
            String name,
            String parentFolder,
            long sizeBytes,
            String lastModified,
            int formatVersion,
            int entityCount,
            int linkCount,
            boolean compactTopology,
            boolean hasJournalMutations,
            String error
    ) {}

    public record FuzzyMembershipView(
            String type,
            double degree,
            String source,
            boolean asserted
    ) {}

    public record OpinionView(
            double belief,
            double disbelief,
            double uncertainty,
            double baseRate,
            double expectation,
            boolean conflicted,
            boolean vacuous
    ) {}

    public record EntityView(
            String id,
            String label,
            String type,
            double weight,
            double confidence,
            List<String> tags,
            List<String> crispTypes,
            List<FuzzyMembershipView> fuzzyTypes,
            OpinionView opinion,
            Map<String, Object> attributes
    ) {}

    public record RelationView(
            String id,
            String sourceId,
            String sourceLabel,
            String targetId,
            String targetLabel,
            String type,
            double weight,
            double confidence,
            double strength,
            boolean directed,
            OpinionView opinion
    ) {}

    public record FuzzyTypeSummary(
            String type,
            int entityCount,
            int assertedCount,
            int fuzzyCount,
            double averageDegree
    ) {}

    public record LogicSummary(
            int entityOpinionCount,
            int relationOpinionCount,
            int conflictedOpinionCount,
            int vacuousOpinionCount,
            double averageBelief,
            double averageUncertainty,
            int multiTypeEntityCount
    ) {}

    public record ArtifactSummary(
            String name,
            long bytes,
            String contentType
    ) {}

    public record ArtifactPreview(
            String name,
            String contentType,
            String content,
            boolean truncated,
            long totalBytes
    ) {}

    public record KgraphInspectResponse(
            KgraphArchiveSummary summary,
            Map<String, Object> manifest,
            Map<String, Object> schemaIndex,
            Map<String, Object> metadata,
            Map<String, Integer> entityTypeCounts,
            Map<String, Integer> predicateCounts,
            List<FuzzyTypeSummary> fuzzyTypes,
            LogicSummary logicSummary,
            List<ArtifactSummary> artifacts,
            List<EntityView> entities,
            List<RelationView> relations,
            boolean truncated
    ) {}

    public record LiveGraphEvent(
            String type,
            long revision,
            int kgraphCount,
            int factSheetCount,
            int totalKgraphEntities,
            int totalKgraphLinks,
            List<String> changedKgraphs,
            List<Long> changedFactSheetIds,
            String serverTime
    ) {}

    public record ActiveKgraphState(
            String path,
            String name,
            Long factSheetId,
            String factSheetName,
            String lastModified
    ) {}

    public record KgraphActivationResult(
            Long factSheetId,
            String factSheetName,
            String path,
            String name,
            int nodes,
            int edges,
            int embeddings,
            int atoms,
            boolean imported,
            String lastModified
    ) {}
}
