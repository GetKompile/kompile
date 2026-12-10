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
import ai.kompile.app.services.contextualintelligence.HarnessMcpCrawlBridge.McpToolResponse;
import ai.kompile.app.services.contextualintelligence.KgraphWorkspaceService.KgraphActivationResult;
import ai.kompile.app.services.contextualintelligence.KgraphWorkspaceService.KgraphArchiveSummary;
import ai.kompile.cli.common.registry.InstanceInfo;
import ai.kompile.cli.common.registry.InstanceRegistry;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * Per-Fact-Sheet source management and harness-backed crawl orchestration.
 *
 * <p>Each Fact Sheet gets a clean workspace directory under
 * {@code ~/.kompile/data/fact-sheets/fs-<factSheetId>/} holding:</p>
 * <ul>
 *   <li>{@code sources.json} — managed source catalog (uploaded PDFs/docs, inline notes, local paths, URLs)</li>
 *   <li>{@code crawls.json} — crawl run history and sync state</li>
 *   <li>{@code uploads/} — uploaded binary/text documents</li>
 *   <li>{@code notes/} — inline plain-text / Markdown documents</li>
 * </ul>
 *
 * <p>All capability discovery, dry-run previews, crawl launches, status polling, cancellation, and
 * result collection delegate through {@link HarnessMcpCrawlBridge} to the exact MCP tools coding
 * agents use ({@code crawl_discover}, {@code crawl_documents}, {@code crawl_source},
 * {@code crawl_control}, {@code crawl_result}). When a crawl produces a {@code .kgraph} archive,
 * it is automatically imported and activated into the owning Fact Sheet via
 * {@link KgraphWorkspaceService#activateArchive(String, Long, boolean)}.</p>
 */
@Service
public class FactSheetSourcesService {

    private static final Logger log = LoggerFactory.getLogger(FactSheetSourcesService.class);

    private static final Set<String> TERMINAL_STATES = Set.of(
            "COMPLETED", "SUCCEEDED", "SUCCESS", "FINISHED", "DONE",
            "FAILED", "ERROR", "CANCELLED", "CANCELED", "ABORTED");

    private static final Set<String> SUCCESS_STATES = Set.of(
            "COMPLETED", "SUCCEEDED", "SUCCESS", "FINISHED", "DONE");

    private static final Set<String> SUPPORTED_CONNECTOR_TYPES = Set.of(
            "REDDIT", "NOTION", "OBSIDIAN", "CONFLUENCE", "JIRA",
            "SLACK", "SLACK_HISTORY", "DISCORD", "DISCORD_HISTORY",
            "GMAIL", "GDOCS", "GDRIVE", "GOOGLE_WORKSPACE", "ONEDRIVE",
            "EMAIL", "IMAP", "POP3",
            "SAP_NETWEAVER", "ODATA", "DYNAMICS365", "NETSUITE", "ODOO",
            "SALESFORCE", "ORACLE_FUSION", "ORACLE_EBS", "JD_EDWARDS",
            "INFOR_MONGOOSE", "ACUMATICA");

    public enum SourceKind {
        FILE_UPLOAD,
        INLINE_TEXT,
        LOCAL_PATH,
        URL,
        CONNECTOR
    }

    public enum SourceStatus {
        PENDING,
        CRAWLING,
        INDEXED,
        FAILED
    }

    public record ManagedSource(
            String id,
            Long factSheetId,
            String label,
            SourceKind kind,
            String sourceType,
            String location,
            String mimeType,
            long sizeBytes,
            Integer maxDepth,
            Integer maxDocuments,
            String preferredPipelineId,
            SourceStatus status,
            String lastJobId,
            String lastError,
            String createdAt,
            String lastCrawledAt,
            @Nullable Map<String, Object> properties
    ) {
        public ManagedSource(
                String id,
                Long factSheetId,
                String label,
                SourceKind kind,
                String sourceType,
                String location,
                String mimeType,
                long sizeBytes,
                Integer maxDepth,
                Integer maxDocuments,
                String preferredPipelineId,
                SourceStatus status,
                String lastJobId,
                String lastError,
                String createdAt,
                String lastCrawledAt) {
            this(id, factSheetId, label, kind, sourceType, location, mimeType, sizeBytes,
                    maxDepth, maxDocuments, preferredPipelineId, status, lastJobId, lastError,
                    createdAt, lastCrawledAt, null);
        }

        public ManagedSource withStatus(SourceStatus nextStatus, String jobId, String error, String crawledAt) {
            return new ManagedSource(
                    id, factSheetId, label, kind, sourceType, location, mimeType, sizeBytes,
                    maxDepth, maxDocuments, preferredPipelineId, nextStatus,
                    jobId != null ? jobId : lastJobId,
                    error,
                    createdAt,
                    crawledAt != null ? crawledAt : lastCrawledAt,
                    properties
            );
        }
    }

    public record ConnectorSourceRequest(
            String sourceType,
            String locator,
            String label,
            Integer maxDocuments,
            Map<String, Object> properties,
            String preferredPipelineId
    ) {}

    public record ConnectorDescriptor(
            String sourceType,
            String provider,
            String name,
            String category,
            String description,
            boolean connected,
            boolean publicAccess,
            boolean requiresAuth,
            String statusLabel,
            String activeAccount,
            String locatorLabel,
            String locatorPlaceholder,
            String locatorHelp,
            String cliCommand
    ) {}

    public record ObsidianVaultSummary(
            String name,
            String vaultPath,
            boolean enabled,
            boolean hasRestToken
    ) {}

    public record ErpConnectionSummary(
            String name,
            String sourceType,
            String serviceUrl
    ) {}

    public record IntegrationsOverviewResponse(
            boolean harnessAvailable,
            String discoverySource,
            String webHarnessUrl,
            String webHarnessConnectionsUrl,
            String webHarnessSourcesUrl,
            List<ConnectorDescriptor> connectors,
            List<ObsidianVaultSummary> obsidianVaults,
            List<ErpConnectionSummary> erpConnections,
            String warning
    ) {}

    public record CrawlRunRecord(
            String jobId,
            Long factSheetId,
            List<String> sourceIds,
            List<String> sourceLabels,
            String pipelineId,
            List<String> steps,
            boolean deriveOntology,
            String state,
            boolean terminal,
            String currentStep,
            Double progress,
            Integer pollAfterMs,
            String error,
            String startedAt,
            String updatedAt,
            boolean kgraphSynced,
            String syncedKgraphPath,
            Integer syncedNodes,
            Integer syncedEdges,
            Integer syncedAtoms
    ) {}

    public enum CrawlTargetMode {
        /** Merge crawled results into the current Fact Sheet's graph (default for managed sheets). */
        MERGE,
        /** Clear this Fact Sheet's prior local crawl artifacts and rebuild its graph from sources. */
        REBUILD,
        /** Create a new managed Fact Sheet + graph (optionally seeded from the current graph) and crawl there. */
        FORK_NEW_SHEET
    }

    public record GraphLinkInfo(
            Long factSheetId,
            String factSheetName,
            String backingKind,
            String externalKgraphPath,
            String managedKgraphPath,
            String activeKgraphPath,
            long entityCount,
            long relationCount,
            String defaultTargetMode,
            boolean canExport
    ) {}

    public record ForkResult(
            Long factSheetId,
            String factSheetName,
            String managedKgraphPath,
            int copiedSources,
            KgraphActivationResult activation
    ) {}

    public record CrawlRequest(
            List<String> sourceIds,
            boolean dryRun,
            String pipelineId,
            List<String> steps,
            Boolean deriveOntology,
            String provider,
            String model,
            String targetMode,
            String targetSheetName,
            Boolean seedFromCurrentGraph
    ) {
        public CrawlRequest(
                List<String> sourceIds,
                boolean dryRun,
                String pipelineId,
                List<String> steps,
                Boolean deriveOntology,
                String provider,
                String model) {
            this(sourceIds, dryRun, pipelineId, steps, deriveOntology, provider, model, null, null, null);
        }
    }

    public record PipelineOption(
            String id,
            String name,
            String category,
            String description,
            boolean recommended
    ) {}

    public record StepOption(
            String id,
            String label,
            String description,
            boolean defaultEnabled
    ) {}

    public record CapabilitiesResponse(
            boolean harnessAvailable,
            String harnessBinary,
            String discoverySource,
            List<PipelineOption> pipelines,
            List<StepOption> steps,
            List<String> sourceTypes,
            JsonNode rawDiscovery,
            String warning
    ) {}

    public record CrawlLaunchResponse(
            boolean dryRun,
            boolean ok,
            String jobId,
            String state,
            Integer pollAfterMs,
            CrawlRunRecord run,
            JsonNode preview,
            String rawText,
            String error,
            Long targetFactSheetId,
            String targetFactSheetName,
            String resolvedTargetMode
    ) {
        public CrawlLaunchResponse(
                boolean dryRun,
                boolean ok,
                String jobId,
                String state,
                Integer pollAfterMs,
                CrawlRunRecord run,
                JsonNode preview,
                String rawText,
                String error) {
            this(dryRun, ok, jobId, state, pollAfterMs, run, preview, rawText, error, null, null, null);
        }
    }

    public record CrawlStatusResponse(
            CrawlRunRecord run,
            JsonNode rawStatus,
            KgraphActivationResult kgraphActivation,
            String error
    ) {}

    public record CrawlResultResponse(
            CrawlRunRecord run,
            JsonNode result,
            String rawText,
            KgraphActivationResult kgraphActivation,
            String error
    ) {}

    private final Path baseDir;
    private final ObjectMapper objectMapper;
    private final HarnessMcpCrawlBridge bridge;
    @Nullable
    private final KgraphWorkspaceService kgraphWorkspaceService;
    @Nullable
    private final FactSheetService factSheetService;
    private final Map<Long, Object> sheetLocks = new ConcurrentHashMap<>();

    @Autowired
    public FactSheetSourcesService(
            ObjectMapper objectMapper,
            HarnessMcpCrawlBridge bridge,
            @Autowired(required = false) KgraphWorkspaceService kgraphWorkspaceService,
            @Autowired(required = false) FactSheetService factSheetService) {
        this(defaultBaseDir(), objectMapper, bridge, kgraphWorkspaceService, factSheetService);
    }

    /** Test-friendly constructor accepting an explicit workspace root. */
    public FactSheetSourcesService(
            Path baseDir,
            ObjectMapper objectMapper,
            HarnessMcpCrawlBridge bridge,
            @Nullable KgraphWorkspaceService kgraphWorkspaceService) {
        this(baseDir, objectMapper, bridge, kgraphWorkspaceService, null);
    }

    /** Full constructor for unit tests exercising FactSheet fork/seed flows. */
    public FactSheetSourcesService(
            Path baseDir,
            ObjectMapper objectMapper,
            HarnessMcpCrawlBridge bridge,
            @Nullable KgraphWorkspaceService kgraphWorkspaceService,
            @Nullable FactSheetService factSheetService) {
        this.baseDir = baseDir.toAbsolutePath().normalize();
        this.objectMapper = objectMapper;
        this.bridge = bridge;
        this.kgraphWorkspaceService = kgraphWorkspaceService;
        this.factSheetService = factSheetService;
    }

    static Path defaultBaseDir() {
        String override = System.getProperty("kompile.factSheets.dir");
        if (override != null && !override.isBlank()) {
            return Path.of(override.trim());
        }
        return Path.of(System.getProperty("user.home", "."), ".kompile", "data", "fact-sheets");
    }

    public Path sheetDir(Long factSheetId) {
        if (factSheetId == null || factSheetId < 0) {
            throw new IllegalArgumentException("Valid factSheetId is required");
        }
        return baseDir.resolve("fs-" + factSheetId).toAbsolutePath().normalize();
    }

    // ------------------------------------------------------------------
    // Managed Sources CRUD
    // ------------------------------------------------------------------

    public List<ManagedSource> listSources(Long factSheetId) throws IOException {
        synchronized (lockFor(factSheetId)) {
            return new ArrayList<>(readSourcesLocked(factSheetId));
        }
    }

    public List<ManagedSource> uploadFiles(
            Long factSheetId,
            List<MultipartFile> files,
            String preferredPipelineId) throws IOException {
        if (files == null || files.isEmpty()) {
            throw new IllegalArgumentException("At least one file is required");
        }
        synchronized (lockFor(factSheetId)) {
            Path uploadsDir = sheetDir(factSheetId).resolve("uploads");
            Files.createDirectories(uploadsDir);
            List<ManagedSource> catalog = new ArrayList<>(readSourcesLocked(factSheetId));
            List<ManagedSource> added = new ArrayList<>();
            String now = Instant.now().toString();

            for (MultipartFile file : files) {
                if (file == null || file.isEmpty()) {
                    continue;
                }
                String originalName = sanitizeFilename(file.getOriginalFilename(), "document.txt");
                Path target = uniqueTargetPath(uploadsDir, originalName);
                try (var in = file.getInputStream()) {
                    Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
                }
                long size = Files.size(target);
                String mime = file.getContentType();
                if (mime == null || mime.isBlank()) {
                    mime = guessMimeType(originalName);
                }
                ManagedSource item = new ManagedSource(
                        "src-" + UUID.randomUUID().toString().substring(0, 8),
                        factSheetId,
                        originalName,
                        SourceKind.FILE_UPLOAD,
                        "FILE",
                        target.toAbsolutePath().normalize().toString(),
                        mime,
                        size,
                        null,
                        null,
                        blankToNull(preferredPipelineId),
                        SourceStatus.PENDING,
                        null,
                        null,
                        now,
                        null
                );
                catalog.add(0, item);
                added.add(item);
            }

            if (added.isEmpty()) {
                throw new IllegalArgumentException("Uploaded files were empty");
            }
            writeSourcesLocked(factSheetId, catalog);
            return added;
        }
    }

    public ManagedSource addInlineText(
            Long factSheetId,
            String title,
            String content,
            String format,
            String preferredPipelineId) throws IOException {
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException("Text content cannot be empty");
        }
        String cleanTitle = (title == null || title.isBlank()) ? "Untitled Note" : title.trim();
        String ext = "txt".equalsIgnoreCase(format) ? ".txt" : ".md";
        String baseSlug = sanitizeFilename(cleanTitle, "note").replaceAll("\\.[^.]+$", "");
        if (baseSlug.isBlank()) {
            baseSlug = "note";
        }
        synchronized (lockFor(factSheetId)) {
            Path notesDir = sheetDir(factSheetId).resolve("notes");
            Files.createDirectories(notesDir);
            Path target = uniqueTargetPath(notesDir, baseSlug + ext);
            byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
            Files.write(target, bytes);

            String now = Instant.now().toString();
            ManagedSource item = new ManagedSource(
                    "src-" + UUID.randomUUID().toString().substring(0, 8),
                    factSheetId,
                    cleanTitle,
                    SourceKind.INLINE_TEXT,
                    "FILE",
                    target.toAbsolutePath().normalize().toString(),
                    ext.equals(".md") ? "text/markdown" : "text/plain",
                    bytes.length,
                    null,
                    null,
                    blankToNull(preferredPipelineId),
                    SourceStatus.PENDING,
                    null,
                    null,
                    now,
                    null
            );
            List<ManagedSource> catalog = new ArrayList<>(readSourcesLocked(factSheetId));
            catalog.add(0, item);
            writeSourcesLocked(factSheetId, catalog);
            return item;
        }
    }

    public ManagedSource addLocalPath(
            Long factSheetId,
            String rawPath,
            String label,
            String requestedSourceType,
            String preferredPipelineId) throws IOException {
        if (rawPath == null || rawPath.isBlank()) {
            throw new IllegalArgumentException("path is required");
        }
        String expanded = rawPath.trim();
        if (expanded.startsWith("~/")) {
            expanded = System.getProperty("user.home", "") + expanded.substring(1);
        }
        Path p = Path.of(expanded).toAbsolutePath().normalize();
        if (!Files.exists(p)) {
            throw new IllegalArgumentException("Path does not exist on server: " + p);
        }
        boolean isDir = Files.isDirectory(p);
        String sourceType = normalizeLocalSourceType(requestedSourceType, p, isDir);
        String displayLabel = (label != null && !label.isBlank())
                ? label.trim()
                : (p.getFileName() != null ? p.getFileName().toString() : p.toString());
        long size = isDir ? 0L : Files.size(p);
        String mime = isDir ? "inode/directory" : guessMimeType(displayLabel);

        synchronized (lockFor(factSheetId)) {
            String now = Instant.now().toString();
            ManagedSource item = new ManagedSource(
                    "src-" + UUID.randomUUID().toString().substring(0, 8),
                    factSheetId,
                    displayLabel,
                    SourceKind.LOCAL_PATH,
                    sourceType,
                    p.toString(),
                    mime,
                    size,
                    null,
                    null,
                    blankToNull(preferredPipelineId),
                    SourceStatus.PENDING,
                    null,
                    null,
                    now,
                    null
            );
            List<ManagedSource> catalog = new ArrayList<>(readSourcesLocked(factSheetId));
            catalog.add(0, item);
            writeSourcesLocked(factSheetId, catalog);
            return item;
        }
    }

    public ManagedSource addUrl(
            Long factSheetId,
            String rawUrl,
            String label,
            String requestedSourceType,
            Integer maxDepth,
            Integer maxDocuments,
            String preferredPipelineId) throws IOException {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException("url is required");
        }
        String trimmed = rawUrl.trim();
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid URL: " + trimmed);
        }
        String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "";
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalArgumentException("URL must start with http:// or https://");
        }
        String sourceType = "WEB_CRAWL".equalsIgnoreCase(requestedSourceType) ? "WEB_CRAWL" : "URL";
        String displayLabel = (label != null && !label.isBlank())
                ? label.trim()
                : (uri.getHost() != null ? uri.getHost() + (uri.getPath() != null ? uri.getPath() : "") : trimmed);

        synchronized (lockFor(factSheetId)) {
            String now = Instant.now().toString();
            ManagedSource item = new ManagedSource(
                    "src-" + UUID.randomUUID().toString().substring(0, 8),
                    factSheetId,
                    displayLabel,
                    SourceKind.URL,
                    sourceType,
                    trimmed,
                    "text/html",
                    0L,
                    "WEB_CRAWL".equals(sourceType) ? (maxDepth != null ? Math.max(0, maxDepth) : 1) : null,
                    "WEB_CRAWL".equals(sourceType) ? (maxDocuments != null ? Math.max(1, maxDocuments) : 25) : null,
                    blankToNull(preferredPipelineId),
                    SourceStatus.PENDING,
                    null,
                    null,
                    now,
                    null
            );
            List<ManagedSource> catalog = new ArrayList<>(readSourcesLocked(factSheetId));
            catalog.add(0, item);
            writeSourcesLocked(factSheetId, catalog);
            return item;
        }
    }

    public ManagedSource addConnectorSource(Long factSheetId, ConnectorSourceRequest request) throws IOException {
        if (request == null || request.sourceType() == null || request.sourceType().isBlank()) {
            throw new IllegalArgumentException("sourceType is required");
        }
        String normalizedType = request.sourceType().trim().toUpperCase(Locale.ROOT).replace('-', '_');
        if (!SUPPORTED_CONNECTOR_TYPES.contains(normalizedType)) {
            throw new IllegalArgumentException("Unsupported connector sourceType: " + normalizedType);
        }
        String locator = request.locator() == null ? "" : request.locator().trim();
        Map<String, Object> safeProps = sanitizeConnectorProperties(request.properties());
        Integer maxDocs = request.maxDocuments() != null && request.maxDocuments() > 0
                ? request.maxDocuments()
                : null;
        String displayLabel = blankToNull(request.label()) != null
                ? request.label().trim()
                : buildDefaultConnectorLabel(normalizedType, locator, safeProps);

        synchronized (lockFor(factSheetId)) {
            String now = Instant.now().toString();
            ManagedSource item = new ManagedSource(
                    "src-" + UUID.randomUUID().toString().substring(0, 8),
                    factSheetId,
                    displayLabel,
                    SourceKind.CONNECTOR,
                    normalizedType,
                    locator,
                    "application/x-kompile-connector",
                    0L,
                    null,
                    maxDocs,
                    blankToNull(request.preferredPipelineId()),
                    SourceStatus.PENDING,
                    null,
                    null,
                    now,
                    null,
                    safeProps.isEmpty() ? null : safeProps
            );
            List<ManagedSource> catalog = new ArrayList<>(readSourcesLocked(factSheetId));
            catalog.add(0, item);
            writeSourcesLocked(factSheetId, catalog);
            return item;
        }
    }

    public CrawlLaunchResponse testConnector(Long factSheetId, ConnectorSourceRequest request) throws IOException {
        if (request == null || request.sourceType() == null || request.sourceType().isBlank()) {
            throw new IllegalArgumentException("sourceType is required");
        }
        String normalizedType = request.sourceType().trim().toUpperCase(Locale.ROOT).replace('-', '_');
        if (!SUPPORTED_CONNECTOR_TYPES.contains(normalizedType)) {
            throw new IllegalArgumentException("Unsupported connector sourceType: " + normalizedType);
        }
        String locator = request.locator() == null ? "" : request.locator().trim();
        Map<String, Object> safeProps = sanitizeConnectorProperties(request.properties());
        ManagedSource synthetic = new ManagedSource(
                "preview",
                factSheetId,
                blankToNull(request.label()) != null
                        ? request.label().trim()
                        : buildDefaultConnectorLabel(normalizedType, locator, safeProps),
                SourceKind.CONNECTOR,
                normalizedType,
                locator,
                "application/x-kompile-connector",
                0L,
                null,
                request.maxDocuments() != null && request.maxDocuments() > 0 ? request.maxDocuments() : 10,
                blankToNull(request.preferredPipelineId()),
                SourceStatus.PENDING,
                null,
                null,
                Instant.now().toString(),
                null,
                safeProps.isEmpty() ? null : safeProps
        );
        CrawlRequest dryReq = new CrawlRequest(null, true, request.preferredPipelineId(), null, false, null, null);
        Map<String, Object> args = buildCrawlDocumentsArgs(factSheetId, List.of(synthetic), dryReq);
        McpToolResponse resp = bridge.crawlDocuments(sheetDir(factSheetId), args);
        return new CrawlLaunchResponse(
                true,
                resp.ok(),
                null,
                resp.ok() ? "PREVIEW" : "FAILED",
                null,
                null,
                resp.data(),
                resp.rawText(),
                resp.ok() ? null : (resp.error() != null ? resp.error() : "Connector dry-run preview failed"),
                factSheetId,
                null,
                CrawlTargetMode.MERGE.name()
        );
    }

    public IntegrationsOverviewResponse getIntegrationsOverview(Long factSheetId) {
        Path dir = sheetDir(factSheetId);
        String webHarnessUrl = discoverLiveWebHarnessUrl();
        String connectionsUrl = webHarnessUrl != null ? webHarnessUrl + "/#/settings" : null;
        String sourcesUrl = webHarnessUrl != null ? webHarnessUrl + "/#/sources" : null;

        Map<String, Boolean> connectedByProvider = new LinkedHashMap<>();
        Map<String, String> activeByProvider = new LinkedHashMap<>();
        List<ObsidianVaultSummary> vaults = new ArrayList<>();
        List<ErpConnectionSummary> erpConnections = new ArrayList<>();
        String discoverySource = "fallback";
        String warning = null;

        try {
            McpToolResponse resp = bridge.integrationsStatus(dir);
            if (resp.ok() && resp.data() != null) {
                discoverySource = "live-mcp";
                parseProviderStatusArray(resp.data().path("oauthIntegrations"), connectedByProvider, activeByProvider);
                parseProviderStatusArray(resp.data().path("tokenIntegrations"), connectedByProvider, activeByProvider);

                JsonNode vaultArr = resp.data().path("obsidianVaults");
                if (vaultArr.isArray()) {
                    for (JsonNode v : vaultArr) {
                        String name = v.path("name").asText("");
                        String path = v.path("vaultPath").asText(v.path("path").asText(""));
                        if (!name.isBlank() || !path.isBlank()) {
                            vaults.add(new ObsidianVaultSummary(
                                    name.isBlank() ? "default" : name,
                                    path,
                                    v.path("enabled").asBoolean(true),
                                    v.path("hasRestToken").asBoolean(false)
                            ));
                        }
                    }
                }
                JsonNode erpArr = resp.data().path("erpConnections");
                if (erpArr.isArray()) {
                    for (JsonNode e : erpArr) {
                        String name = e.path("name").asText(e.path("connectionName").asText(""));
                        String type = e.path("sourceType").asText(e.path("type").asText(""));
                        String url = e.path("serviceUrl").asText(e.path("url").asText(""));
                        if (!name.isBlank()) {
                            erpConnections.add(new ErpConnectionSummary(name, type, url));
                        }
                    }
                }
            } else {
                warning = resp.error();
            }
        } catch (Exception e) {
            warning = e.getMessage();
            log.debug("Integrations status fallback for fact sheet #{}: {}", factSheetId, e.getMessage());
        }

        List<ConnectorDescriptor> connectors = buildConnectorCatalog(connectedByProvider, activeByProvider, vaults, erpConnections);
        return new IntegrationsOverviewResponse(
                bridge.isHarnessAvailable(),
                discoverySource,
                webHarnessUrl,
                connectionsUrl,
                sourcesUrl,
                connectors,
                vaults,
                erpConnections,
                warning
        );
    }

    private static void parseProviderStatusArray(
            JsonNode arr, Map<String, Boolean> connectedByProvider, Map<String, String> activeByProvider) {
        if (!arr.isArray()) {
            return;
        }
        for (JsonNode node : arr) {
            String provider = node.path("provider").asText("").trim().toLowerCase(Locale.ROOT);
            if (provider.isBlank()) continue;
            connectedByProvider.put(provider, node.path("connected").asBoolean(false));
            String active = node.path("activeCredential").asText(null);
            if (active != null && !active.isBlank()) {
                activeByProvider.put(provider, active);
            }
        }
    }

    private List<ConnectorDescriptor> buildConnectorCatalog(
            Map<String, Boolean> connected,
            Map<String, String> active,
            List<ObsidianVaultSummary> vaults,
            List<ErpConnectionSummary> erps) {
        List<ConnectorDescriptor> list = new ArrayList<>();
        list.add(descriptor("REDDIT", "reddit", "Reddit", "community",
                "Crawl public subreddits or specific post/comment threads (zero auth required for public posts; OAuth optional for home feed).",
                connected.getOrDefault("reddit", false), true, false, active.get("reddit"),
                "Subreddit or Post URL", "r/LocalLLaMA",
                "Enter a subreddit (e.g. r/MachineLearning) or full Reddit post URL.",
                "kompile auth login reddit"));
        list.add(descriptor("NOTION", "notion", "Notion", "knowledge",
                "Crawl your shared Notion workspace, specific pages, subpages, or databases.",
                connected.getOrDefault("notion", false), false, true, active.get("notion"),
                "Workspace, Page ID, or Database ID", "workspace",
                "Use 'workspace' to discover shared pages, or paste a Notion page/database ID.",
                "kompile auth login notion --stdin"));
        list.add(descriptor("OBSIDIAN", "obsidian", "Obsidian Vault", "knowledge",
                "Crawl local Markdown notes, wikilinks, tags, and frontmatter from an Obsidian vault.",
                !vaults.isEmpty(), true, false, vaults.isEmpty() ? null : vaults.get(0).name(),
                "Vault Path or Profile", "/path/to/obsidian-vault",
                "Pick a configured Obsidian vault or enter a local vault directory path.",
                "/integrations obsidian set default path=/path/to/vault"));
        list.add(descriptor("CONFLUENCE", "atlassian", "Confluence", "knowledge",
                "Crawl Confluence Cloud/Server spaces and documentation pages.",
                connected.getOrDefault("atlassian", false), false, true, active.get("atlassian"),
                "Confluence Site / Space URL", "https://your-site.atlassian.net/wiki",
                "Site URL (set Space Key in options to scope the crawl).",
                "kompile auth login atlassian --stdin"));
        list.add(descriptor("JIRA", "atlassian", "Jira", "knowledge",
                "Crawl Jira projects, issues, comments, and status transitions.",
                connected.getOrDefault("atlassian", false), false, true, active.get("atlassian"),
                "Jira Site URL", "https://your-site.atlassian.net",
                "Site URL (use JQL or Project Key below to scope issues).",
                "kompile auth login atlassian --stdin"));
        list.add(descriptor("SLACK", "slack", "Slack", "community",
                "Crawl Slack channel messages and thread discussions.",
                connected.getOrDefault("slack", false), false, true, active.get("slack"),
                "Channel ID(s) or Name", "C0123456789",
                "Comma-separated Slack channel IDs (or leave blank to use connected channel scope).",
                "kompile auth login slack --stdin"));
        list.add(descriptor("DISCORD", "discord", "Discord", "community",
                "Crawl Discord server channels and threads via bot token.",
                connected.getOrDefault("discord", false), false, true, active.get("discord"),
                "Guild ID / Channel IDs", "123456789012345678",
                "Discord server (guild) ID or guildId/channelId.",
                "kompile auth login discord --stdin"));
        list.add(descriptor("GDRIVE", "google", "Google Drive", "knowledge",
                "Download and crawl PDFs, Office docs, and files from Google Drive folders.",
                connected.getOrDefault("google", false), false, true, active.get("google"),
                "Folder ID or File IDs", "root",
                "Drive folder ID, comma-separated file IDs, or 'root'.",
                "kompile auth login google"));
        list.add(descriptor("GDOCS", "google", "Google Docs", "knowledge",
                "Extract structured content from Google Docs documents.",
                connected.getOrDefault("google", false), false, true, active.get("google"),
                "Document ID(s)", "",
                "Comma-separated Google Doc IDs or URLs.",
                "kompile auth login google"));
        list.add(descriptor("GMAIL", "google", "Gmail", "email",
                "Crawl Gmail messages and threads matching a search query.",
                connected.getOrDefault("google", false), false, true, active.get("google"),
                "Gmail Query", "label:inbox",
                "Standard Gmail search query (e.g. label:inbox, from:team@acme.com).",
                "kompile auth login google"));
        list.add(descriptor("ONEDRIVE", "microsoft", "OneDrive", "knowledge",
                "Download and crawl documents from Microsoft OneDrive.",
                connected.getOrDefault("microsoft", false), false, true, active.get("microsoft"),
                "Folder Path or Item IDs", "/",
                "OneDrive folder path or comma-separated item IDs.",
                "kompile auth login microsoft"));
        list.add(descriptor("EMAIL", "email", "Email (IMAP / POP3)", "email",
                "Crawl mailbox folders over IMAP or POP3 using stored credentials.",
                connected.getOrDefault("email", false), false, true, active.get("email"),
                "Mailbox / Folder", "INBOX",
                "Mailbox folder name (e.g. INBOX) — configure host/account in Web Harness.",
                "kompile auth login email --stdin"));
        list.add(descriptor("ODOO", "erp", "Enterprise ERP / CRM", "erp",
                "Crawl OData / ERP entities (Odoo, Salesforce, SAP, NetSuite, Dynamics 365, Oracle, Acumatica).",
                !erps.isEmpty(), false, true, erps.isEmpty() ? null : erps.get(0).name(),
                "Service Root URL", "https://erp.example.com/odata",
                "Pick a configured ERP dialect & connection, plus the target entitySet.",
                "kompile auth source erp"));
        return list;
    }

    private static ConnectorDescriptor descriptor(
            String sourceType, String provider, String name, String category, String description,
            boolean isConnected, boolean publicAccess, boolean requiresAuth, String activeAccount,
            String locatorLabel, String locatorPlaceholder, String locatorHelp, String cliCommand) {
        String statusLabel = isConnected
                ? "Connected"
                : (publicAccess ? "Ready (Public / Local)" : "Connect in Web Harness");
        return new ConnectorDescriptor(
                sourceType, provider, name, category, description,
                isConnected, publicAccess, requiresAuth, statusLabel, activeAccount,
                locatorLabel, locatorPlaceholder, locatorHelp, cliCommand
        );
    }

    private static Map<String, Object> sanitizeConnectorProperties(@Nullable Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : raw.entrySet()) {
            String key = entry.getKey();
            Object val = entry.getValue();
            if (key == null || key.isBlank() || val == null) {
                continue;
            }
            if (val instanceof String s && s.isBlank()) {
                continue;
            }
            String lower = key.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
            if (lower.endsWith("password") || lower.endsWith("token") || lower.endsWith("secret")
                    || lower.equals("accesskey") || lower.equals("secretkey") || lower.equals("apikey")
                    || lower.equals("authorization") || lower.contains("credential")) {
                // Secrets are strictly resolved by the harness from ~/.kompile/auth.json — never stored in Fact Sheet JSON.
                continue;
            }
            out.put(key.trim(), val);
        }
        return out;
    }

    private static String buildDefaultConnectorLabel(String sourceType, String locator, Map<String, Object> props) {
        String pretty = humanizeId(sourceType);
        if (locator != null && !locator.isBlank()) {
            return pretty + ": " + locator;
        }
        Object spaceKey = props.get("spaceKey");
        if (spaceKey != null && !spaceKey.toString().isBlank()) {
            return pretty + ": " + spaceKey;
        }
        Object entitySet = props.get("entitySet");
        if (entitySet != null && !entitySet.toString().isBlank()) {
            return pretty + ": " + entitySet;
        }
        return pretty;
    }

    @Nullable
    private static String discoverLiveWebHarnessUrl() {
        try {
            String envHome = System.getProperty("kompile.home");
            if (envHome == null || envHome.isBlank()) {
                envHome = System.getenv("KOMPILE_HOME");
            }
            Path kompileHome = (envHome != null && !envHome.isBlank())
                    ? Path.of(envHome.trim())
                    : Path.of(System.getProperty("user.home", "."), ".kompile");
            List<InstanceInfo> live = new ArrayList<>(InstanceRegistry.listLiveWebInstances(kompileHome));
            live.removeIf(info -> info == null || info.getUrl() == null || info.getUrl().isBlank());
            if (live.isEmpty()) {
                return null;
            }
            live.sort(Comparator.comparing(
                    (InstanceInfo info) -> info.getStartedAt() == null ? Instant.EPOCH : info.getStartedAt())
                    .reversed());
            String raw = live.get(0).getUrl().trim();
            return raw.endsWith("/") ? raw.substring(0, raw.length() - 1) : raw;
        } catch (Exception ignored) {
            return null;
        }
    }

    public boolean deleteSource(Long factSheetId, String sourceId) throws IOException {
        synchronized (lockFor(factSheetId)) {
            List<ManagedSource> catalog = new ArrayList<>(readSourcesLocked(factSheetId));
            ManagedSource removed = null;
            for (int i = 0; i < catalog.size(); i++) {
                if (Objects.equals(catalog.get(i).id(), sourceId)) {
                    removed = catalog.remove(i);
                    break;
                }
            }
            if (removed == null) {
                return false;
            }
            writeSourcesLocked(factSheetId, catalog);

            // Delete managed uploaded/note files inside this sheet's directory; never touch external user paths.
            if ((removed.kind() == SourceKind.FILE_UPLOAD || removed.kind() == SourceKind.INLINE_TEXT)
                    && removed.location() != null) {
                Path p = Path.of(removed.location()).toAbsolutePath().normalize();
                Path root = sheetDir(factSheetId);
                if (p.startsWith(root) && Files.isRegularFile(p)) {
                    Files.deleteIfExists(p);
                }
            }
            return true;
        }
    }

    // ------------------------------------------------------------------
    // Capability Discovery (via MCP crawl_discover + clean defaults)
    // ------------------------------------------------------------------

    public CapabilitiesResponse discoverCapabilities(Long factSheetId) {
        Path dir = sheetDir(factSheetId);
        List<PipelineOption> defaultPipelines = builtInPipelines();
        List<StepOption> defaultSteps = builtInSteps();
        List<String> defaultSourceTypes = List.of("FILE", "DIRECTORY", "CODE_PROJECT", "URL", "WEB_CRAWL");

        try {
            McpToolResponse resp = bridge.discover(dir, "all");
            if (resp.ok() && resp.data() != null) {
                List<PipelineOption> mergedPipelines = mergeDiscoveredPipelines(resp.data(), defaultPipelines);
                List<StepOption> mergedSteps = mergeDiscoveredSteps(resp.data(), defaultSteps);
                List<String> mergedTypes = mergeDiscoveredSourceTypes(resp.data(), defaultSourceTypes);
                return new CapabilitiesResponse(
                        true,
                        bridge.getResolvedBinaryPath(),
                        "live-mcp",
                        mergedPipelines,
                        mergedSteps,
                        mergedTypes,
                        resp.data(),
                        null
                );
            }
            return new CapabilitiesResponse(
                    bridge.isHarnessAvailable(),
                    bridge.getResolvedBinaryPath(),
                    "fallback",
                    defaultPipelines,
                    defaultSteps,
                    defaultSourceTypes,
                    resp.data(),
                    resp.error() != null ? resp.error() : "Harness returned non-JSON discovery payload"
            );
        } catch (Exception e) {
            log.debug("MCP crawl_discover fallback for fact sheet #{}: {}", factSheetId, e.getMessage());
            return new CapabilitiesResponse(
                    bridge.isHarnessAvailable(),
                    bridge.getResolvedBinaryPath(),
                    "fallback",
                    defaultPipelines,
                    defaultSteps,
                    defaultSourceTypes,
                    null,
                    e.getMessage()
            );
        }
    }

    // ------------------------------------------------------------------
    // Unified Fact Sheet <-> .kgraph Link, Seed, Fork & Export
    // ------------------------------------------------------------------

    public GraphLinkInfo getGraphLink(Long factSheetId) {
        Path dir = sheetDir(factSheetId);
        FactSheet sheet = factSheetService != null
                ? factSheetService.getSheetById(factSheetId).orElse(null)
                : null;
        String sheetName = sheet != null ? sheet.getName() : ("Fact Sheet #" + factSheetId);

        String externalPath = null;
        if (sheet != null) {
            String markerPath = KgraphWorkspaceService.extractKgraphPath(sheet.getDescription());
            if (markerPath != null && !markerPath.isBlank()) {
                Path normalized = Path.of(markerPath).toAbsolutePath().normalize();
                if (!normalized.startsWith(baseDir)) {
                    externalPath = normalized.toString();
                }
            }
        }

        Optional<Path> managedArchive = findProducedKgraph(dir, null);
        String managedPath = managedArchive.map(Path::toString).orElse(null);

        long entities = kgraphWorkspaceService != null ? kgraphWorkspaceService.countSheetEntities(factSheetId) : 0L;
        long relations = 0L;

        String activePath = managedPath != null ? managedPath : externalPath;
        if (activePath != null && kgraphWorkspaceService != null) {
            Optional<KgraphArchiveSummary> summary = kgraphWorkspaceService.summarizeArchiveIfExists(Path.of(activePath));
            if (summary.isPresent()) {
                if (entities == 0L) {
                    entities = summary.get().entityCount();
                }
                relations = summary.get().linkCount();
            }
        }

        String backingKind;
        String defaultTargetMode;
        if (externalPath != null && managedPath == null) {
            backingKind = "EXTERNAL_KGRAPH";
            defaultTargetMode = CrawlTargetMode.FORK_NEW_SHEET.name();
        } else if (managedPath != null || entities > 0) {
            backingKind = "MANAGED";
            defaultTargetMode = CrawlTargetMode.MERGE.name();
        } else {
            backingKind = "EMPTY";
            defaultTargetMode = CrawlTargetMode.MERGE.name();
        }

        boolean canExport = entities > 0 || activePath != null;
        return new GraphLinkInfo(
                factSheetId,
                sheetName,
                backingKind,
                externalPath,
                managedPath,
                activePath,
                entities,
                relations,
                defaultTargetMode,
                canExport
        );
    }

    public KgraphActivationResult attachKgraphToFactSheet(Long factSheetId, String archivePath) throws IOException {
        if (archivePath == null || archivePath.isBlank()) {
            throw new IllegalArgumentException("archivePath is required");
        }
        Path src = Path.of(archivePath.trim()).toAbsolutePath().normalize();
        if (!Files.isRegularFile(src)) {
            throw new IllegalArgumentException("Archive not found: " + src);
        }
        if (kgraphWorkspaceService == null) {
            throw new IllegalStateException("KgraphWorkspaceService is unavailable");
        }
        // Copy into this sheet's managed data/ directory so the Fact Sheet owns a mutable working copy
        Path managedTarget = sheetDir(factSheetId).resolve("data").resolve("knowledge_graph.kgraph");
        Files.createDirectories(managedTarget.getParent());
        if (!src.equals(managedTarget)) {
            Files.copy(src, managedTarget, StandardCopyOption.REPLACE_EXISTING);
        }
        return kgraphWorkspaceService.activateArchive(managedTarget.toString(), factSheetId, true);
    }

    public ForkResult forkKgraphToManagedSheet(
            @Nullable Long sourceFactSheetId,
            @Nullable String archivePath,
            @Nullable String requestedName,
            boolean copySources) throws IOException {
        if (factSheetService == null) {
            throw new IllegalStateException("FactSheetService is required to fork a Fact Sheet");
        }
        Path seedArchive = null;
        if (archivePath != null && !archivePath.isBlank()) {
            Path p = Path.of(archivePath.trim()).toAbsolutePath().normalize();
            if (!Files.isRegularFile(p)) {
                throw new IllegalArgumentException("Archive not found: " + p);
            }
            seedArchive = p;
        } else if (sourceFactSheetId != null) {
            GraphLinkInfo link = getGraphLink(sourceFactSheetId);
            if (link.activeKgraphPath() != null && Files.isRegularFile(Path.of(link.activeKgraphPath()))) {
                seedArchive = Path.of(link.activeKgraphPath());
            }
        }

        String baseName;
        if (requestedName != null && !requestedName.isBlank()) {
            baseName = requestedName.trim();
        } else if (seedArchive != null) {
            String fn = seedArchive.getFileName().toString().replaceFirst("\\.kgraph$", "");
            baseName = fn + " (Editable)";
        } else if (sourceFactSheetId != null) {
            baseName = factSheetService.getSheetById(sourceFactSheetId)
                    .map(s -> s.getName() + " (Branch)")
                    .orElse("Fact Sheet #" + sourceFactSheetId + " (Branch)");
        } else {
            baseName = "Managed Fact Sheet";
        }
        String uniqueName = pickUniqueManagedSheetName(baseName);
        String desc = seedArchive != null
                ? "Managed Fact Sheet seeded from " + seedArchive.getFileName()
                : "Managed Fact Sheet";

        FactSheet created = factSheetService.createSheet(uniqueName, desc, "#2563eb", "library_books");
        Long newId = created.getId();
        Path newDir = sheetDir(newId);
        Files.createDirectories(newDir);

        int copied = 0;
        if (copySources && sourceFactSheetId != null) {
            copied = copySourcesBetweenSheets(sourceFactSheetId, newId, null);
        }

        String managedPath = null;
        KgraphActivationResult activation = null;
        if (seedArchive != null) {
            Path managedTarget = newDir.resolve("data").resolve("knowledge_graph.kgraph");
            Files.createDirectories(managedTarget.getParent());
            Files.copy(seedArchive, managedTarget, StandardCopyOption.REPLACE_EXISTING);
            managedPath = managedTarget.toString();
            if (kgraphWorkspaceService != null) {
                activation = kgraphWorkspaceService.activateArchive(managedPath, newId, true);
            }
        } else if (sourceFactSheetId != null && kgraphWorkspaceService != null
                && kgraphWorkspaceService.countSheetEntities(sourceFactSheetId) > 0) {
            Path managedTarget = newDir.resolve("data").resolve("knowledge_graph.kgraph");
            kgraphWorkspaceService.exportFactSheetKgraphToFile(sourceFactSheetId, managedTarget);
            managedPath = managedTarget.toString();
            activation = kgraphWorkspaceService.activateArchive(managedPath, newId, true);
        } else {
            factSheetService.activateSheet(newId);
        }

        return new ForkResult(newId, created.getName(), managedPath, copied, activation);
    }

    public byte[] exportFactSheetKgraph(Long factSheetId) throws IOException {
        if (kgraphWorkspaceService != null) {
            try {
                byte[] liveBytes = kgraphWorkspaceService.exportFactSheetKgraph(factSheetId);
                if (liveBytes != null && liveBytes.length > 0) {
                    return liveBytes;
                }
            } catch (Exception e) {
                log.debug("Live graph export fallback for fact sheet #{}: {}", factSheetId, e.getMessage());
            }
        }
        GraphLinkInfo link = getGraphLink(factSheetId);
        if (link.activeKgraphPath() != null && Files.isRegularFile(Path.of(link.activeKgraphPath()))) {
            return Files.readAllBytes(Path.of(link.activeKgraphPath()));
        }
        throw new IllegalArgumentException("No graph data or .kgraph archive is available to export for Fact Sheet #" + factSheetId);
    }

    private String pickUniqueManagedSheetName(String baseName) {
        if (factSheetService == null || factSheetService.getSheetByName(baseName).isEmpty()) {
            return baseName;
        }
        for (int i = 2; i < 100; i++) {
            String candidate = baseName + " (" + i + ")";
            if (factSheetService.getSheetByName(candidate).isEmpty()) {
                return candidate;
            }
        }
        return baseName + " (" + System.currentTimeMillis() + ")";
    }

    private int copySourcesBetweenSheets(Long fromSheetId, Long toSheetId, @Nullable List<String> onlySourceIds)
            throws IOException {
        List<ManagedSource> sourceList;
        synchronized (lockFor(fromSheetId)) {
            List<ManagedSource> all = readSourcesLocked(fromSheetId);
            if (onlySourceIds == null || onlySourceIds.isEmpty()) {
                sourceList = new ArrayList<>(all);
            } else {
                Set<String> wanted = Set.copyOf(onlySourceIds);
                sourceList = all.stream().filter(s -> wanted.contains(s.id())).toList();
            }
        }
        if (sourceList.isEmpty()) {
            return 0;
        }
        synchronized (lockFor(toSheetId)) {
            Path targetDir = sheetDir(toSheetId);
            List<ManagedSource> destCatalog = new ArrayList<>(readSourcesLocked(toSheetId));
            String now = Instant.now().toString();
            for (ManagedSource src : sourceList) {
                String destLocation = src.location();
                if ((src.kind() == SourceKind.FILE_UPLOAD || src.kind() == SourceKind.INLINE_TEXT)
                        && src.location() != null) {
                    Path orig = Path.of(src.location());
                    if (Files.isRegularFile(orig)) {
                        Path sub = targetDir.resolve(src.kind() == SourceKind.INLINE_TEXT ? "notes" : "uploads");
                        Files.createDirectories(sub);
                        Path copiedFile = uniqueTargetPath(sub, orig.getFileName().toString());
                        Files.copy(orig, copiedFile, StandardCopyOption.REPLACE_EXISTING);
                        destLocation = copiedFile.toAbsolutePath().normalize().toString();
                    }
                }
                destCatalog.add(new ManagedSource(
                        "src-" + UUID.randomUUID().toString().substring(0, 8),
                        toSheetId,
                        src.label(),
                        src.kind(),
                        src.sourceType(),
                        destLocation,
                        src.mimeType(),
                        src.sizeBytes(),
                        src.maxDepth(),
                        src.maxDocuments(),
                        src.preferredPipelineId(),
                        SourceStatus.PENDING,
                        null,
                        null,
                        now,
                        null,
                        src.properties()
                ));
            }
            writeSourcesLocked(toSheetId, destCatalog);
            return sourceList.size();
        }
    }

    // ------------------------------------------------------------------
    // Crawl Execution, Status Polling, Cancellation & Result Sync
    // ------------------------------------------------------------------

    public CrawlLaunchResponse startCrawl(Long factSheetId, CrawlRequest request) throws IOException {
        CrawlRequest req = request != null ? request : new CrawlRequest(null, false, null, null, null, null, null);
        GraphLinkInfo link = getGraphLink(factSheetId);
        CrawlTargetMode resolvedMode = resolveTargetMode(req.targetMode(), link);

        Long effectiveSheetId = factSheetId;
        String effectiveSheetName = link.factSheetName();
        List<ManagedSource> selected;

        if (!req.dryRun() && resolvedMode == CrawlTargetMode.FORK_NEW_SHEET) {
            if (factSheetService == null) {
                throw new IllegalStateException("FactSheetService is required to fork a crawl into a new Fact Sheet");
            }
            boolean seedGraph = req.seedFromCurrentGraph() != null
                    ? req.seedFromCurrentGraph()
                    : "EXTERNAL_KGRAPH".equals(link.backingKind());

            String baseName = blankToNull(req.targetSheetName()) != null
                    ? req.targetSheetName().trim()
                    : link.factSheetName() + (seedGraph ? " (Editable)" : " — Fresh Graph");
            String uniqueName = pickUniqueManagedSheetName(baseName);
            String desc = seedGraph
                    ? "Forked from " + link.factSheetName()
                    : "Fresh topic graph created from sources in " + link.factSheetName();

            FactSheet created = factSheetService.createSheet(uniqueName, desc, "#2563eb", "library_books");
            effectiveSheetId = created.getId();
            effectiveSheetName = created.getName();

            copySourcesBetweenSheets(factSheetId, effectiveSheetId, req.sourceIds());
            synchronized (lockFor(effectiveSheetId)) {
                selected = new ArrayList<>(readSourcesLocked(effectiveSheetId));
            }

            if (seedGraph && link.activeKgraphPath() != null && Files.isRegularFile(Path.of(link.activeKgraphPath()))) {
                Path seedTarget = sheetDir(effectiveSheetId).resolve("data").resolve("knowledge_graph.kgraph");
                Files.createDirectories(seedTarget.getParent());
                Files.copy(Path.of(link.activeKgraphPath()), seedTarget, StandardCopyOption.REPLACE_EXISTING);
                if (kgraphWorkspaceService != null) {
                    kgraphWorkspaceService.activateArchive(seedTarget.toString(), effectiveSheetId, true);
                }
            } else {
                factSheetService.activateSheet(effectiveSheetId);
            }
        } else {
            synchronized (lockFor(factSheetId)) {
                List<ManagedSource> all = readSourcesLocked(factSheetId);
                if (req.sourceIds() == null || req.sourceIds().isEmpty()) {
                    selected = new ArrayList<>(all);
                } else {
                    Set<String> wanted = Set.copyOf(req.sourceIds());
                    selected = all.stream().filter(s -> wanted.contains(s.id())).toList();
                }
            }
            if (!req.dryRun() && resolvedMode == CrawlTargetMode.REBUILD) {
                clearLocalCrawlDataDir(sheetDir(factSheetId));
            }
        }

        if (selected.isEmpty()) {
            throw new IllegalArgumentException("No sources selected to crawl. Add at least one source first.");
        }

        Path dir = sheetDir(effectiveSheetId);
        Map<String, Object> args = buildCrawlDocumentsArgs(effectiveSheetId, selected, req);
        McpToolResponse resp = bridge.crawlDocuments(dir, args);
        if (!resp.ok()) {
            return new CrawlLaunchResponse(
                    req.dryRun(), false, null, "FAILED", null, null, resp.data(), resp.rawText(),
                    resp.error() != null ? resp.error() : "Crawl invocation failed",
                    effectiveSheetId, effectiveSheetName, resolvedMode.name());
        }

        if (req.dryRun()) {
            return new CrawlLaunchResponse(
                    true, true, null, "PREVIEW", null, null, resp.data(), resp.rawText(), null,
                    effectiveSheetId, effectiveSheetName, resolvedMode.name());
        }

        JsonNode data = resp.data();
        String jobId = extractFirstText(data, "jobId", "id");
        if (jobId == null || jobId.isBlank()) {
            jobId = "crawl-" + UUID.randomUUID().toString().substring(0, 8);
        }
        String state = normalizeState(extractFirstText(data, "state", "status"), "RUNNING");
        boolean terminal = extractBoolean(data, "terminal") || TERMINAL_STATES.contains(state);
        Integer pollAfterMs = extractInt(data, "pollAfterMs", 2000);
        String now = Instant.now().toString();

        CrawlRunRecord run = new CrawlRunRecord(
                jobId,
                effectiveSheetId,
                selected.stream().map(ManagedSource::id).toList(),
                selected.stream().map(ManagedSource::label).toList(),
                blankToNull(req.pipelineId()),
                req.steps() != null ? List.copyOf(req.steps()) : List.of(),
                Boolean.TRUE.equals(req.deriveOntology()),
                state,
                terminal,
                extractFirstText(data, "currentStep", "phase"),
                extractDouble(data, "progress"),
                pollAfterMs,
                null,
                now,
                now,
                false,
                null,
                null,
                null,
                null
        );

        synchronized (lockFor(effectiveSheetId)) {
            List<CrawlRunRecord> runs = new ArrayList<>(readCrawlsLocked(effectiveSheetId));
            runs.add(0, run);
            writeCrawlsLocked(effectiveSheetId, runs);

            SourceStatus nextStatus = terminal
                    ? (SUCCESS_STATES.contains(state) ? SourceStatus.INDEXED : SourceStatus.FAILED)
                    : SourceStatus.CRAWLING;
            updateSourcesStatusLocked(effectiveSheetId, run.sourceIds(), nextStatus, jobId, null, terminal ? now : null);
        }

        if (terminal && SUCCESS_STATES.contains(state)) {
            KgraphActivationResult activation = syncCrawledKgraphIfPresent(effectiveSheetId, dir, data);
            if (activation != null) {
                run = markRunSynced(effectiveSheetId, jobId, activation);
            }
        }

        return new CrawlLaunchResponse(
                false, true, jobId, run.state(), pollAfterMs, run, data, resp.rawText(), null,
                effectiveSheetId, effectiveSheetName, resolvedMode.name());
    }

    private static CrawlTargetMode resolveTargetMode(@Nullable String requested, GraphLinkInfo link) {
        if (requested != null && !requested.isBlank()) {
            try {
                return CrawlTargetMode.valueOf(requested.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ignored) {
                // fall through to smart default
            }
        }
        return "EXTERNAL_KGRAPH".equals(link.backingKind())
                ? CrawlTargetMode.FORK_NEW_SHEET
                : CrawlTargetMode.MERGE;
    }

    private static void clearLocalCrawlDataDir(Path sheetDir) throws IOException {
        Path dataDir = sheetDir.resolve("data");
        if (!Files.isDirectory(dataDir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dataDir)) {
            List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
            for (Path p : paths) {
                Files.deleteIfExists(p);
            }
        }
    }

    public List<CrawlRunRecord> listCrawls(Long factSheetId) throws IOException {
        synchronized (lockFor(factSheetId)) {
            return new ArrayList<>(readCrawlsLocked(factSheetId));
        }
    }

    public CrawlStatusResponse getCrawlStatus(Long factSheetId, String jobId) throws IOException {
        if (jobId == null || jobId.isBlank()) {
            throw new IllegalArgumentException("jobId is required");
        }
        Path dir = sheetDir(factSheetId);
        CrawlRunRecord existing = findRun(factSheetId, jobId).orElse(null);

        McpToolResponse resp = bridge.crawlControl(dir, "status", jobId);
        if (!resp.ok()) {
            return new CrawlStatusResponse(existing, resp.data(), null, resp.error());
        }

        JsonNode data = resp.data();
        String state = normalizeState(extractFirstText(data, "state", "status"),
                existing != null ? existing.state() : "RUNNING");
        boolean terminal = extractBoolean(data, "terminal") || TERMINAL_STATES.contains(state);
        String currentStep = extractFirstText(data, "currentStep", "phase", "step");
        Double progress = extractDouble(data, "progress");
        Integer pollAfterMs = extractInt(data, "pollAfterMs", 2000);
        String error = extractFirstText(data, "error", "errorMessage");
        String now = Instant.now().toString();

        CrawlRunRecord updated = new CrawlRunRecord(
                jobId,
                factSheetId,
                existing != null ? existing.sourceIds() : List.of(),
                existing != null ? existing.sourceLabels() : List.of(),
                existing != null ? existing.pipelineId() : null,
                existing != null ? existing.steps() : List.of(),
                existing != null && existing.deriveOntology(),
                state,
                terminal,
                currentStep != null ? currentStep : (existing != null ? existing.currentStep() : null),
                progress != null ? progress : (existing != null ? existing.progress() : null),
                pollAfterMs,
                error,
                existing != null ? existing.startedAt() : now,
                now,
                existing != null && existing.kgraphSynced(),
                existing != null ? existing.syncedKgraphPath() : null,
                existing != null ? existing.syncedNodes() : null,
                existing != null ? existing.syncedEdges() : null,
                existing != null ? existing.syncedAtoms() : null
        );

        synchronized (lockFor(factSheetId)) {
            upsertRunLocked(factSheetId, updated);
            if (terminal && !updated.sourceIds().isEmpty()) {
                SourceStatus st = SUCCESS_STATES.contains(state) ? SourceStatus.INDEXED : SourceStatus.FAILED;
                updateSourcesStatusLocked(factSheetId, updated.sourceIds(), st, jobId, error, now);
            }
        }

        KgraphActivationResult activation = null;
        if (terminal && SUCCESS_STATES.contains(state) && !updated.kgraphSynced()) {
            activation = syncCrawledKgraphIfPresent(factSheetId, dir, data);
            if (activation != null) {
                updated = markRunSynced(factSheetId, jobId, activation);
            }
        }

        return new CrawlStatusResponse(updated, data, activation, error);
    }

    public CrawlStatusResponse cancelCrawl(Long factSheetId, String jobId) throws IOException {
        if (jobId == null || jobId.isBlank()) {
            throw new IllegalArgumentException("jobId is required");
        }
        Path dir = sheetDir(factSheetId);
        McpToolResponse resp = bridge.crawlControl(dir, "cancel", jobId);
        CrawlRunRecord existing = findRun(factSheetId, jobId).orElse(null);
        String now = Instant.now().toString();

        CrawlRunRecord updated = new CrawlRunRecord(
                jobId,
                factSheetId,
                existing != null ? existing.sourceIds() : List.of(),
                existing != null ? existing.sourceLabels() : List.of(),
                existing != null ? existing.pipelineId() : null,
                existing != null ? existing.steps() : List.of(),
                existing != null && existing.deriveOntology(),
                resp.ok() ? "CANCELLED" : (existing != null ? existing.state() : "CANCELLED"),
                true,
                existing != null ? existing.currentStep() : null,
                existing != null ? existing.progress() : null,
                null,
                resp.ok() ? null : resp.error(),
                existing != null ? existing.startedAt() : now,
                now,
                existing != null && existing.kgraphSynced(),
                existing != null ? existing.syncedKgraphPath() : null,
                existing != null ? existing.syncedNodes() : null,
                existing != null ? existing.syncedEdges() : null,
                existing != null ? existing.syncedAtoms() : null
        );

        synchronized (lockFor(factSheetId)) {
            upsertRunLocked(factSheetId, updated);
            if (!updated.sourceIds().isEmpty()) {
                updateSourcesStatusLocked(factSheetId, updated.sourceIds(), SourceStatus.PENDING, jobId, "Cancelled", null);
            }
        }

        return new CrawlStatusResponse(updated, resp.data(), null, resp.ok() ? null : resp.error());
    }

    public CrawlResultResponse getCrawlResult(Long factSheetId, String jobId) throws IOException {
        if (jobId == null || jobId.isBlank()) {
            throw new IllegalArgumentException("jobId is required");
        }
        Path dir = sheetDir(factSheetId);
        McpToolResponse resp = bridge.crawlResult(dir, jobId);
        CrawlRunRecord existing = findRun(factSheetId, jobId).orElse(null);

        if (!resp.ok()) {
            return new CrawlResultResponse(existing, resp.data(), resp.rawText(), null, resp.error());
        }

        KgraphActivationResult activation = null;
        if (existing == null || !existing.kgraphSynced()) {
            activation = syncCrawledKgraphIfPresent(factSheetId, dir, resp.data());
            if (activation != null && existing != null) {
                existing = markRunSynced(factSheetId, jobId, activation);
            }
        }
        return new CrawlResultResponse(existing, resp.data(), resp.rawText(), activation, null);
    }

    // ------------------------------------------------------------------
    // Payload & Kgraph Sync Helpers
    // ------------------------------------------------------------------

    private Map<String, Object> buildCrawlDocumentsArgs(
            Long factSheetId, List<ManagedSource> sources, CrawlRequest req) {
        Map<String, Object> args = new LinkedHashMap<>();
        List<Map<String, Object>> docs = new ArrayList<>();
        for (ManagedSource src : sources) {
            Map<String, Object> doc = new LinkedHashMap<>();
            doc.put("label", src.label());
            doc.put("sourceType", src.sourceType());
            if (src.kind() == SourceKind.URL) {
                doc.put("url", src.location());
                if (src.maxDepth() != null) {
                    doc.put("maxDepth", src.maxDepth());
                }
                if (src.maxDocuments() != null) {
                    doc.put("maxDocuments", src.maxDocuments());
                }
            } else if (src.kind() == SourceKind.CONNECTOR) {
                String loc = src.location() == null ? "" : src.location().trim();
                if (loc.startsWith("http://") || loc.startsWith("https://")) {
                    doc.put("url", loc);
                } else if (!loc.isBlank()) {
                    doc.put("path", loc);
                }
                if (src.maxDocuments() != null) {
                    doc.put("maxDocuments", src.maxDocuments());
                }
                Map<String, Object> props = sanitizeConnectorProperties(src.properties());
                if (!props.isEmpty()) {
                    doc.put("properties", props);
                }
            } else {
                doc.put("path", src.location());
            }
            String effectivePipeline = blankToNull(src.preferredPipelineId()) != null
                    ? src.preferredPipelineId()
                    : blankToNull(req.pipelineId());
            if (effectivePipeline != null) {
                doc.put("pipelineId", effectivePipeline);
            }
            docs.add(doc);
        }
        args.put("documents", docs);
        args.put("dryRun", req.dryRun());
        args.put("async", !req.dryRun());

        Map<String, Object> kb = new LinkedHashMap<>();
        kb.put("id", factSheetId);
        args.put("knowledgeBase", kb);

        if (blankToNull(req.pipelineId()) != null) {
            args.put("defaultPipelineId", req.pipelineId().trim());
        }
        if (req.steps() != null && !req.steps().isEmpty()) {
            args.put("steps", req.steps());
        }
        if (req.deriveOntology() != null) {
            args.put("deriveOntology", req.deriveOntology());
        }
        if (blankToNull(req.provider()) != null || blankToNull(req.model()) != null) {
            Map<String, Object> ge = new LinkedHashMap<>();
            if (blankToNull(req.provider()) != null) {
                ge.put("llmProvider", req.provider().trim());
            }
            if (blankToNull(req.model()) != null) {
                ge.put("modelName", req.model().trim());
            }
            args.put("graphExtraction", ge);
        }
        return args;
    }

    @Nullable
    private KgraphActivationResult syncCrawledKgraphIfPresent(Long factSheetId, Path sheetDir, @Nullable JsonNode payload) {
        if (kgraphWorkspaceService == null) {
            return null;
        }
        Path archive = findProducedKgraph(sheetDir, payload).orElse(null);
        if (archive == null) {
            return null;
        }
        try {
            KgraphActivationResult activated = kgraphWorkspaceService.activateArchive(
                    archive.toString(), factSheetId, true);
            log.info("Auto-synced crawled archive {} into fact sheet #{}: {} nodes, {} edges",
                    archive.getFileName(), factSheetId, activated.nodes(), activated.edges());
            return activated;
        } catch (Exception e) {
            log.warn("Failed to auto-sync crawled archive {} into fact sheet #{}: {}",
                    archive, factSheetId, e.getMessage());
            return null;
        }
    }

    Optional<Path> findProducedKgraph(Path sheetDir, @Nullable JsonNode payload) {
        // 1. Check explicit path fields in crawl result/status JSON
        if (payload != null) {
            for (String key : List.of("kgraphPath", "archivePath", "graphArchivePath", "knowledgeGraphPath")) {
                String candidate = extractFirstText(payload, key);
                if (candidate != null && candidate.endsWith(".kgraph")) {
                    Path p = Path.of(candidate).toAbsolutePath().normalize();
                    if (Files.isRegularFile(p)) {
                        return Optional.of(p);
                    }
                }
            }
        }
        // 2. Scan the Fact Sheet workspace for the newest .kgraph archive (depth <= 4)
        if (!Files.isDirectory(sheetDir)) {
            return Optional.empty();
        }
        try (Stream<Path> walk = Files.walk(sheetDir, 4)) {
            return walk
                    .filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".kgraph"))
                    .max(Comparator.comparingLong(p -> {
                        try {
                            return Files.getLastModifiedTime(p).toMillis();
                        } catch (IOException e) {
                            return 0L;
                        }
                    }));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    private CrawlRunRecord markRunSynced(Long factSheetId, String jobId, KgraphActivationResult activation)
            throws IOException {
        synchronized (lockFor(factSheetId)) {
            CrawlRunRecord existing = findRunLocked(factSheetId, jobId).orElse(null);
            if (existing == null) {
                return null;
            }
            CrawlRunRecord updated = new CrawlRunRecord(
                    existing.jobId(),
                    existing.factSheetId(),
                    existing.sourceIds(),
                    existing.sourceLabels(),
                    existing.pipelineId(),
                    existing.steps(),
                    existing.deriveOntology(),
                    existing.state(),
                    existing.terminal(),
                    existing.currentStep(),
                    existing.progress(),
                    existing.pollAfterMs(),
                    existing.error(),
                    existing.startedAt(),
                    Instant.now().toString(),
                    true,
                    activation.path(),
                    activation.nodes(),
                    activation.edges(),
                    activation.atoms()
            );
            upsertRunLocked(factSheetId, updated);
            return updated;
        }
    }

    // ------------------------------------------------------------------
    // Persistence Helpers (sources.json & crawls.json)
    // ------------------------------------------------------------------

    private Object lockFor(Long factSheetId) {
        return sheetLocks.computeIfAbsent(factSheetId, k -> new Object());
    }

    private List<ManagedSource> readSourcesLocked(Long factSheetId) throws IOException {
        Path file = sheetDir(factSheetId).resolve("sources.json");
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        return objectMapper.readValue(file.toFile(), new TypeReference<>() {});
    }

    private void writeSourcesLocked(Long factSheetId, List<ManagedSource> sources) throws IOException {
        Path dir = sheetDir(factSheetId);
        Files.createDirectories(dir);
        Path target = dir.resolve("sources.json");
        Path tmp = dir.resolve("sources.json.tmp");
        objectMapper.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), sources);
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private List<CrawlRunRecord> readCrawlsLocked(Long factSheetId) throws IOException {
        Path file = sheetDir(factSheetId).resolve("crawls.json");
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        return objectMapper.readValue(file.toFile(), new TypeReference<>() {});
    }

    private void writeCrawlsLocked(Long factSheetId, List<CrawlRunRecord> runs) throws IOException {
        Path dir = sheetDir(factSheetId);
        Files.createDirectories(dir);
        // Keep the newest 50 runs per sheet
        List<CrawlRunRecord> bounded = runs.size() > 50 ? runs.subList(0, 50) : runs;
        Path target = dir.resolve("crawls.json");
        Path tmp = dir.resolve("crawls.json.tmp");
        objectMapper.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), bounded);
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private Optional<CrawlRunRecord> findRun(Long factSheetId, String jobId) throws IOException {
        synchronized (lockFor(factSheetId)) {
            return findRunLocked(factSheetId, jobId);
        }
    }

    private Optional<CrawlRunRecord> findRunLocked(Long factSheetId, String jobId) throws IOException {
        return readCrawlsLocked(factSheetId).stream()
                .filter(r -> Objects.equals(r.jobId(), jobId))
                .findFirst();
    }

    private void upsertRunLocked(Long factSheetId, CrawlRunRecord run) throws IOException {
        List<CrawlRunRecord> runs = new ArrayList<>(readCrawlsLocked(factSheetId));
        boolean replaced = false;
        for (int i = 0; i < runs.size(); i++) {
            if (Objects.equals(runs.get(i).jobId(), run.jobId())) {
                runs.set(i, run);
                replaced = true;
                break;
            }
        }
        if (!replaced) {
            runs.add(0, run);
        }
        writeCrawlsLocked(factSheetId, runs);
    }

    private void updateSourcesStatusLocked(
            Long factSheetId, List<String> sourceIds, SourceStatus status, String jobId, String error, String crawledAt)
            throws IOException {
        if (sourceIds == null || sourceIds.isEmpty()) {
            return;
        }
        Set<String> targetIds = Set.copyOf(sourceIds);
        List<ManagedSource> catalog = new ArrayList<>(readSourcesLocked(factSheetId));
        boolean changed = false;
        for (int i = 0; i < catalog.size(); i++) {
            ManagedSource src = catalog.get(i);
            if (targetIds.contains(src.id())) {
                catalog.set(i, src.withStatus(status, jobId, error, crawledAt));
                changed = true;
            }
        }
        if (changed) {
            writeSourcesLocked(factSheetId, catalog);
        }
    }

    // ------------------------------------------------------------------
    // Built-in Discovery Defaults & Merging
    // ------------------------------------------------------------------

    private List<PipelineOption> builtInPipelines() {
        return List.of(
                new PipelineOption("standard-text", "Standard Text", "STANDARD_TEXT",
                        "Fast local text extraction for PDFs, Markdown, Word, plain text, and web pages.", true),
                new PipelineOption("chat-model-document", "Chat-Model Document", "CHAT_MODEL",
                        "Uses your configured Kompile chat provider for high-accuracy entity & relation extraction.", false),
                new PipelineOption("vlm-document", "Visual Document (VLM)", "VLM",
                        "Vision-language parsing for slide decks, scanned PDFs, diagrams, and charts.", false),
                new PipelineOption("vlm-ocr-pdf", "OCR PDF", "OCR",
                        "Dedicated OCR extraction for image-heavy or scanned PDF files.", false),
                new PipelineOption("table-aware", "Table-Aware", "TABLE_AWARE",
                        "Preserves multi-column tables, spreadsheets, and structured financial/CSV data.", false),
                new PipelineOption("code", "Code Repository", "CODE",
                        "Symbol- and AST-aware indexing for source code folders and repositories.", false),
                new PipelineOption("keyword-only", "Fast Lexical Only", "KEYWORD_ONLY",
                        "Lightweight keyword search indexing without LLM graph extraction.", false)
        );
    }

    private List<StepOption> builtInSteps() {
        return List.of(
                new StepOption("LOADING", "Load Sources", "Read uploaded files, folders, notes, or web pages.", true),
                new StepOption("MARKDOWN_EXTRACTION", "Extract Markdown", "Normalize PDFs, Office docs, and HTML to clean Markdown.", true),
                new StepOption("CHUNKING", "Chunk Documents", "Split text into retrieval-friendly passages.", true),
                new StepOption("LEXICAL_INDEX", "Keyword Index", "Build fast BM25 full-text search index.", true),
                new StepOption("GRAPH_EXTRACTION", "Extract Entities & Relations", "Build knowledge graph facts from passages.", true),
                new StepOption("VECTOR_INDEXING", "Vector Embeddings", "Compute semantic embeddings for similarity search.", true),
                new StepOption("ENTITY_RESOLUTION", "Resolve Duplicates", "Merge duplicate entities across sources.", true),
                new StepOption("ENRICHMENT", "Graph Enrichment", "Infer summaries, communities, and cross-document links.", false),
                new StepOption("LEARNING", "Learn Weights & Rules", "Train KGE / PSL / MEBN reasoning weights on the graph.", false)
        );
    }

    private List<PipelineOption> mergeDiscoveredPipelines(JsonNode raw, List<PipelineOption> defaults) {
        Map<String, PipelineOption> byId = new LinkedHashMap<>();
        for (PipelineOption opt : defaults) {
            byId.put(opt.id(), opt);
        }
        JsonNode pipelines = raw.path("pipelines");
        if (pipelines.isObject()) {
            for (String field : List.of("registered", "defaults", "standard", "pipelines", "items")) {
                collectPipelinesFromArray(pipelines.path(field), byId);
            }
        } else if (pipelines.isArray()) {
            collectPipelinesFromArray(pipelines, byId);
        }
        return new ArrayList<>(byId.values());
    }

    private void collectPipelinesFromArray(JsonNode arr, Map<String, PipelineOption> byId) {
        if (!arr.isArray()) {
            return;
        }
        for (JsonNode item : arr) {
            String id = item.isTextual()
                    ? item.asText()
                    : extractFirstText(item, "pipelineId", "id", "name");
            if (id == null || id.isBlank() || byId.containsKey(id)) {
                continue;
            }
            String category = item.isObject() ? extractFirstText(item, "pipelineType", "kind", "category") : null;
            String desc = item.isObject() ? extractFirstText(item, "description", "summary") : null;
            byId.put(id, new PipelineOption(
                    id,
                    humanizeId(id),
                    category != null ? category : "CUSTOM",
                    desc != null ? desc : "Registered harness pipeline.",
                    false));
        }
    }

    private List<StepOption> mergeDiscoveredSteps(JsonNode raw, List<StepOption> defaults) {
        Map<String, StepOption> byId = new LinkedHashMap<>();
        for (StepOption opt : defaults) {
            byId.put(opt.id(), opt);
        }
        JsonNode stepsNode = raw.path("pipelines").path("steps");
        if (!stepsNode.isArray()) {
            stepsNode = raw.path("steps");
        }
        if (stepsNode.isArray()) {
            for (JsonNode item : stepsNode) {
                String id = item.isTextual() ? item.asText() : extractFirstText(item, "id", "name", "step");
                if (id == null || id.isBlank() || byId.containsKey(id)) {
                    continue;
                }
                String desc = item.isObject() ? extractFirstText(item, "description") : null;
                byId.put(id, new StepOption(id, humanizeId(id), desc != null ? desc : "Pipeline stage.", false));
            }
        }
        return new ArrayList<>(byId.values());
    }

    private List<String> mergeDiscoveredSourceTypes(JsonNode raw, List<String> defaults) {
        List<String> out = new ArrayList<>(defaults);
        JsonNode srcTypes = raw.path("sources").path("sourceTypes");
        if (!srcTypes.isArray()) {
            srcTypes = raw.path("sourceTypes");
        }
        if (srcTypes.isArray()) {
            for (JsonNode item : srcTypes) {
                String id = item.isTextual() ? item.asText() : extractFirstText(item, "type", "id", "name");
                if (id != null && !id.isBlank() && !out.contains(id)) {
                    out.add(id);
                }
            }
        }
        return out;
    }

    // ------------------------------------------------------------------
    // Utility Helpers
    // ------------------------------------------------------------------

    private static String normalizeLocalSourceType(String requested, Path p, boolean isDir) {
        if (requested != null && !requested.isBlank()) {
            String upper = requested.trim().toUpperCase(Locale.ROOT);
            if (Set.of("FILE", "DIRECTORY", "CODE_PROJECT").contains(upper)) {
                return upper;
            }
        }
        if (!isDir) {
            return "FILE";
        }
        if (Files.exists(p.resolve("pom.xml"))
                || Files.exists(p.resolve("package.json"))
                || Files.exists(p.resolve("pyproject.toml"))
                || Files.exists(p.resolve("Cargo.toml"))
                || Files.exists(p.resolve(".git"))) {
            return "CODE_PROJECT";
        }
        return "DIRECTORY";
    }

    private static String sanitizeFilename(String raw, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String name = Path.of(raw).getFileName().toString();
        String cleaned = name.replaceAll("[^A-Za-z0-9._ -]", "_").trim();
        if (cleaned.isBlank() || cleaned.equals(".") || cleaned.equals("..")) {
            return fallback;
        }
        return cleaned;
    }

    private static Path uniqueTargetPath(Path dir, String filename) {
        Path candidate = dir.resolve(filename);
        if (!Files.exists(candidate)) {
            return candidate;
        }
        int dot = filename.lastIndexOf('.');
        String stem = dot > 0 ? filename.substring(0, dot) : filename;
        String ext = dot > 0 ? filename.substring(dot) : "";
        for (int i = 2; i < 1000; i++) {
            Path next = dir.resolve(stem + "-" + i + ext);
            if (!Files.exists(next)) {
                return next;
            }
        }
        return dir.resolve(stem + "-" + UUID.randomUUID().toString().substring(0, 6) + ext);
    }

    private static String guessMimeType(String filename) {
        String lower = filename == null ? "" : filename.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".pdf")) return "application/pdf";
        if (lower.endsWith(".md") || lower.endsWith(".markdown")) return "text/markdown";
        if (lower.endsWith(".txt") || lower.endsWith(".log")) return "text/plain";
        if (lower.endsWith(".csv")) return "text/csv";
        if (lower.endsWith(".json")) return "application/json";
        if (lower.endsWith(".docx")) return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
        if (lower.endsWith(".pptx")) return "application/vnd.openxmlformats-officedocument.presentationml.presentation";
        if (lower.endsWith(".xlsx")) return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
        if (lower.endsWith(".html") || lower.endsWith(".htm")) return "text/html";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        return "application/octet-stream";
    }

    private static String humanizeId(String id) {
        String[] parts = id.replace('_', ' ').replace('-', ' ').trim().split("\\s+");
        StringBuilder sb = new StringBuilder();
        for (String part : parts) {
            if (part.isEmpty()) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(Character.toUpperCase(part.charAt(0)))
              .append(part.substring(1).toLowerCase(Locale.ROOT));
        }
        return sb.toString();
    }

    private static String blankToNull(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }

    private static String normalizeState(String raw, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        return raw.trim().toUpperCase(Locale.ROOT);
    }

    private static String extractFirstText(@Nullable JsonNode node, String... keys) {
        if (node == null || node.isNull()) {
            return null;
        }
        for (String key : keys) {
            JsonNode direct = node.get(key);
            if (direct != null && direct.isValueNode() && !direct.isNull()) {
                String text = direct.asText();
                if (text != null && !text.isBlank()) {
                    return text;
                }
            }
        }
        // Check one level nested (e.g. data.jobId, job.state, crawlResult.kgraphPath)
        for (String wrapper : List.of("job", "status", "result", "crawlResult", "data", "metadata")) {
            JsonNode child = node.get(wrapper);
            if (child != null && child.isObject()) {
                for (String key : keys) {
                    JsonNode nested = child.get(key);
                    if (nested != null && nested.isValueNode() && !nested.isNull()) {
                        String text = nested.asText();
                        if (text != null && !text.isBlank()) {
                            return text;
                        }
                    }
                }
            }
        }
        return null;
    }

    private static boolean extractBoolean(@Nullable JsonNode node, String key) {
        if (node == null || !node.isObject()) {
            return false;
        }
        JsonNode direct = node.get(key);
        if (direct != null && direct.isBoolean()) {
            return direct.asBoolean();
        }
        for (String wrapper : List.of("job", "status", "result", "data")) {
            JsonNode child = node.path(wrapper).get(key);
            if (child != null && child.isBoolean()) {
                return child.asBoolean();
            }
        }
        return false;
    }

    private static Integer extractInt(@Nullable JsonNode node, String key, Integer fallback) {
        if (node == null || !node.isObject()) {
            return fallback;
        }
        JsonNode direct = node.get(key);
        if (direct != null && direct.isNumber()) {
            return direct.asInt();
        }
        return fallback;
    }

    private static Double extractDouble(@Nullable JsonNode node, String key) {
        if (node == null || !node.isObject()) {
            return null;
        }
        JsonNode direct = node.get(key);
        if (direct != null && direct.isNumber()) {
            return direct.asDouble();
        }
        return null;
    }
}
