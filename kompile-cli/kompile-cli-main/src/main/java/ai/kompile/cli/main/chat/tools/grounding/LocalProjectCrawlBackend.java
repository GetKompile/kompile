/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.tools.grounding;

import ai.kompile.cli.common.gc.SessionTmpPaths;
import ai.kompile.cli.main.CliProcessLauncher;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ProductManagedWorkTracker;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.project.ChatModelPipelineRunner;
import ai.kompile.cli.main.project.LocalCrawlCapabilities;
import ai.kompile.cli.main.project.NativeChatModels;
import ai.kompile.cli.main.project.LocalCrawlRunner;
import ai.kompile.cli.main.project.LocalCorpusPublication;
import ai.kompile.cli.main.project.LocalExternalSourceLoaderRegistry;
import ai.kompile.cli.main.project.LocalModelPipelineRunner;
import ai.kompile.cli.main.project.LocalProjectModelBootstrap;
import ai.kompile.cli.main.project.LocalSubprocessWatchdog;
import ai.kompile.cli.main.project.ProjectAutoDetection;
import ai.kompile.cli.main.project.ProjectCrawlCommand;
import ai.kompile.crawl.graph.CrawlPipelineStepRegistry;
import ai.kompile.pipeline.serving.definition.UnifiedPipelineDefinition;
import ai.kompile.project.KompileCodingProject;
import ai.kompile.project.KompileProjectCrawlProfile;
import ai.kompile.project.KompileProjectInitRequest;
import ai.kompile.project.KompileProjectManifest;
import ai.kompile.project.KompileProjectPipeline;
import ai.kompile.project.KompileProjectStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

    /**
     * Project-local implementation of the crawl MCP contract.
     *
     * <p>The distributed crawl manager and this class deliberately share the agent-facing tools.
     * When no manager URL is configured, selected files are indexed by a bounded MCP-owned
     * asynchronous job. Repeated calls merge source roots, so {@code crawl_documents} has additive
     * "put these documents in this KB" semantics. Set {@code async=false} when a JVM embedder
     * explicitly needs the legacy blocking behavior.</p>
     */
public final class LocalProjectCrawlBackend {
    static final int MAX_REMOTE_SOURCE_BYTES = 25 * 1024 * 1024;
    private static final List<String> DEFAULT_CODE_EXCLUDES = List.of(
            "**/.git/**", "**/.kompile/**", "**/target/**", "**/build/**",
            "**/.gradle/**", "**/.idea/**", "**/node_modules/**",
            "**/data/crawls/**", "**/data/markdown/**");
    private static final Map<String, String> CONTENT_TYPE_SUFFIXES = Map.ofEntries(
            Map.entry("text/html", ".html"),
            Map.entry("application/xhtml+xml", ".html"),
            Map.entry("application/pdf", ".pdf"),
            Map.entry("text/markdown", ".md"),
            Map.entry("text/x-markdown", ".md"),
            Map.entry("application/json", ".json"),
            Map.entry("application/xml", ".xml"),
            Map.entry("text/xml", ".xml"),
            Map.entry("text/csv", ".csv"),
            Map.entry("application/vnd.openxmlformats-officedocument.wordprocessingml.document", ".docx"),
            Map.entry("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", ".xlsx"),
            Map.entry("application/vnd.openxmlformats-officedocument.presentationml.presentation", ".pptx"),
            Map.entry("application/msword", ".doc"),
            Map.entry("application/vnd.ms-excel", ".xls"),
            Map.entry("application/vnd.ms-powerpoint", ".ppt"),
            Map.entry("application/vnd.oasis.opendocument.text", ".odt"),
            Map.entry("application/vnd.oasis.opendocument.spreadsheet", ".ods"),
            Map.entry("application/vnd.oasis.opendocument.presentation", ".odp"));
    private static final Set<String> TEXT_LIKE_URL_EXTENSIONS = Set.of(
            ".txt", ".md", ".markdown", ".rst", ".json", ".xml", ".csv", ".yaml", ".yml",
            ".java", ".js", ".ts", ".py", ".c", ".cpp", ".h", ".hpp", ".go", ".rs", ".rb",
            ".sh", ".sql", ".html", ".htm", ".css", ".log", ".ini", ".toml", ".properties");
    private static final ConcurrentHashMap<String, ReentrantLock> CRAWL_LOCKS = new ConcurrentHashMap<>();

    private final ObjectMapper mapper;
    private final KompileProjectStore store;
    private final LocalProjectGraphBackend graphBackend;
    private final ProjectCrawlCommand.ModelPipelineExecutor modelPipelineExecutor;
    private final LocalProjectRagSearch ragSearch;

    public LocalProjectCrawlBackend(ObjectMapper mapper) {
        this(mapper, new LocalProjectGraphBackend(mapper), null);
    }

    /**
     * Create a project-local backend with an explicit model-pipeline boundary.
     *
     * <p>This is used by JVM embedders and integration harnesses. Normal MCP construction uses the
     * pooled unified runtime supervisor.</p>
     */
    public LocalProjectCrawlBackend(
            ObjectMapper mapper,
            ProjectCrawlCommand.ModelPipelineExecutor modelPipelineExecutor) {
        this(mapper, new LocalProjectGraphBackend(mapper), modelPipelineExecutor);
    }

    LocalProjectCrawlBackend(ObjectMapper mapper, LocalProjectGraphBackend graphBackend) {
        this(mapper, graphBackend, null);
    }

    LocalProjectCrawlBackend(
            ObjectMapper mapper,
            LocalProjectGraphBackend graphBackend,
            ProjectCrawlCommand.ModelPipelineExecutor modelPipelineExecutor) {
        this.mapper = mapper;
        this.store = new KompileProjectStore();
        this.graphBackend = graphBackend;
        this.modelPipelineExecutor = modelPipelineExecutor;
        this.ragSearch = new LocalProjectRagSearch(mapper);
    }

    private boolean asyncRequested(JsonNode params) {
        if (params == null || params.path("_asyncWorker").asBoolean(false)
                || params.path("dryRun").asBoolean(false)) {
            return false;
        }
        if (params.has("waitForCompletion") && params.path("waitForCompletion").asBoolean(false)) {
            return false;
        }
        return !params.has("async") || params.path("async").asBoolean(true);
    }

    private ToolResult submitAsync(JsonNode params, ToolContext context) {
        String jobId = LocalCrawlJobRegistry.newJobId();
        String knowledgeBase = knowledgeBaseHint(params);
        // The root the worker's crawl uses, so job state lands beside the project it initialises.
        Path localStateRoot = project(context.getWorkingDirectory()).root();
        ObjectNode workerParams = params.deepCopy();
        workerParams.put("_asyncWorker", true);
        workerParams.put("_asyncJobId", jobId);
        workerParams.remove("async");
        workerParams.remove("waitForCompletion");

        // A queued crawl outlives the initiating tool call. Give it a request-scoped context so
        // cancelling this job cannot abort the agent session (or another concurrently running job).
        ProductManagedWorkTracker tracker = context.getProductManagedWork();
        ToolContext workerContext = new ToolContext(
                context.getSessionId(),
                context.getAgent(),
                tracker == null ? context.getPermissionService() : null,
                context.getWorkingDirectory(),
                tracker == null ? context.getToolRegistry() : null);
        if (tracker == null) {
            workerContext.setAutoApproveAll(context.isAutoApproveAll());
            workerContext.setOutputConsumer(context.getOutputConsumer());
        } else {
            workerContext.linkProductManagedWork(tracker);
        }
        LocalCrawlJobRegistry.submit(jobId, knowledgeBase, localStateRoot, params,
                tracker == null ? workerContext::abort : null,
                () -> crawlDocuments(workerParams, tracker == null ? workerContext
                        : workerContext.forkForManagedWork(ProductManagedWorkTracker.CRAWL, jobId)), tracker);

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("backend", "project-local");
        metadata.put("jobId", jobId);
        metadata.put("status", "QUEUED");
        metadata.put("stage", "QUEUED");
        metadata.put("progressPercent", 0);
        metadata.put("terminal", false);
        metadata.put("pollAfterMs", LocalCrawlJobRegistry.DEFAULT_POLL_AFTER_MS);
        ObjectNode payload = mapper.createObjectNode()
                .put("schema", "kompile-crawl-result/v1")
                .put("backend", "project-local")
                .put("jobId", jobId)
                .put("status", "QUEUED")
                .put("stage", "QUEUED")
                .put("stageDetail", "Waiting for a project-local crawl worker")
                .put("progressPercent", 0)
                .put("terminal", false)
                .put("pollAfterMs", LocalCrawlJobRegistry.DEFAULT_POLL_AFTER_MS);
        if (knowledgeBase != null) {
            payload.put("knowledgeBase", knowledgeBase);
            metadata.put("knowledgeBase", knowledgeBase);
        }
        CrawlResultHandle.from(payload, "project-local", jobId, knowledgeBase).attachTo(metadata);
        String output;
        try {
            output = "Project-local crawl accepted asynchronously. Poll crawl_control with operation=status "
                    + "and jobId=" + jobId + " (pollAfterMs="
                    + LocalCrawlJobRegistry.DEFAULT_POLL_AFTER_MS + "), then call crawl_result "
                    + "with the same jobId after terminal=true.\n"
                    + mapper.writerWithDefaultPrettyPrinter().writeValueAsString(metadata.get("crawlResult"));
        } catch (Exception e) {
            output = "Project-local crawl accepted asynchronously; jobId=" + jobId
                    + ". Poll crawl_control operation=status.";
        }
        return ToolResult.success("crawl_documents", output, metadata);
    }

    private String knowledgeBaseHint(JsonNode params) {
        JsonNode value = params == null ? null : params.get("knowledgeBase");
        if (value == null || value.isNull()) return null;
        if (value.isTextual() || value.isNumber()) return value.asText();
        if (value.isObject()) {
            String id = text(value, "id");
            return firstNonBlank(id, text(value, "name"));
        }
        return null;
    }

    public ToolResult crawlDocuments(JsonNode params, ToolContext context) {
        ProductManagedWorkTracker tracker = context.getProductManagedWork();
        if (tracker != null) {
            try {
                if (context.isAborted() || tracker.isAdmissionStopped()) {
                    throw new IOException("Product work admission is closed or revoked");
                }
                // This validator is a strict allowlist: exact lexical steps, literal local
                // standard-text selection, disabled training/learning, no routing or runtime options.
                LocalCorpusPublication.validateRequest(params);
                Path root = project(context.getWorkingDirectory()).root().toRealPath();
                Path selection = Path.of(params.path("documents").get(0).path("path").asText()).toRealPath();
                if (!selection.startsWith(root)) throw new IOException("Product lexical sources must be within the project");
            } catch (Exception invalid) {
                return ToolResult.error("Product lexical crawl rejected: " + message(invalid));
            }
        }
        if (params.path("config").isObject()) {
            ObjectNode merged = flattenConfig(params);
            merged.remove("sources"); // explicit documents replace config.sources
            return crawlDocuments(merged, context);
        }
        // Fail before queued-job snapshots, project registration, source downloads, or index writes.
        ProjectState discovered = project(context.getWorkingDirectory());
        final boolean preservingCorpus;
        final LocalCrawlJobRegistry.AsyncJob owningJob;
        try {
            // Internal selectors are capabilities of the registry-owned worker, not
            // caller-supplied authorization to update another job or publish a corpus.
            if (params.has("_asyncWorker") || params.has("_asyncJobId")) {
                if (!params.path("_asyncWorker").isBoolean()
                        || !params.path("_asyncWorker").booleanValue()
                        || !params.path("_asyncJobId").isTextual()) {
                    throw new IOException("Internal crawl selectors require the owning durable crawl worker");
                }
                owningJob = LocalCrawlJobRegistry.get(text(params, "_asyncJobId"));
                if (owningJob == null) {
                    throw new IOException("Internal crawl selectors require the owning durable crawl worker");
                }
                owningJob.submittedRequest(discovered.root());
                if (tracker != null && !tracker.owns(ProductManagedWorkTracker.CRAWL, owningJob.jobId())) {
                    throw new IOException("Crawl worker is not owned by this product session");
                }
            } else {
                owningJob = null;
            }
            preservingCorpus = LocalCorpusPublication.isRequested(params);
            if (preservingCorpus) {
                LocalCorpusPublication.validateRequest(params);
                if (!dryRun(params) && !asyncRequested(params)
                        && owningJob == null) {
                    return ToolResult.error("Preserving corpus publication requires a durable asynchronous crawl job.");
                }
            } else {
                graphBackend.preflightNativeChat(discovered.root(), params);
            }
        } catch (Exception invalid) {
            return ToolResult.error("Local crawl preflight failed: " + message(invalid));
        }
        if (asyncRequested(params)) {
            String refusal = autoInitRefusal(discovered);
            if (refusal != null) {
                return ToolResult.error("Project-local crawl failed: " + refusal);
            }
            try { return submitAsync(params, context); }
            catch (RuntimeException rejected) {
                return ToolResult.error("Project-local crawl submission failed: " + message(rejected));
            }
        }
        List<Path> temporarySources = new ArrayList<>();
        ReentrantLock crawlLock = null;
        CrossProcessCrawlLock crossProcessLock = null;
        String crawlLockKey = null;
        try {
            reportStage(params, "VALIDATING", "Validating project, sources, and pipeline bindings", 10);
            ProjectState project = dryRun(params) || tracker != null
                    ? project(context.getWorkingDirectory())
                    : ensureDirectoryProject(context.getWorkingDirectory());
            LocalCorpusPublication.Context publication = null;
            if (preservingCorpus && !dryRun(params)) {
                LocalCrawlJobRegistry.AsyncJob job = owningJob;
                if (job == null) {
                    throw new IOException("Preserving corpus publication requires the owning durable crawl worker");
                }
                publication = new LocalCorpusPublication.Context(text(params, "_asyncJobId"),
                        job.submittedRequest(project.root()), job::commitCorpus);
            }
            KnowledgeBaseRef knowledgeBase = knowledgeBase(params.get("knowledgeBase"), project);
            if (knowledgeBase.error() != null) {
                return ToolResult.error(knowledgeBase.error());
            }
            crawlLockKey = project.root() + "\n" + knowledgeBase.id();
            crawlLock = CRAWL_LOCKS.computeIfAbsent(crawlLockKey, ignored -> new ReentrantLock());
            crawlLock.lockInterruptibly();
            if (!dryRun(params)) {
                Path lockPath = project.root().resolve("data/crawls")
                        .resolve(knowledgeBase.id())
                        .resolve(".crawl.lock");
                crossProcessLock = acquireCrossProcessCrawlLock(lockPath);
            }

            LinkedHashSet<String> sources = new LinkedHashSet<>();
            LinkedHashSet<String> includePatterns = new LinkedHashSet<>();
            LinkedHashSet<String> excludePatterns = new LinkedHashSet<>();
            List<String> warnings = new ArrayList<>();
            JsonNode documents = params.get("documents");
            boolean isolatedExplicitPreview = preservingCorpus || (dryRun(params)
                    && documents != null && documents.isArray() && !documents.isEmpty());
            ObjectNode previous = isolatedExplicitPreview
                    ? mapper.createObjectNode()
                    : readSummary(project.root(), knowledgeBase.id());
            LinkedHashMap<String, ObjectNode> sourceConfigs = new LinkedHashMap<>();
            if (isolatedExplicitPreview) {
                warnings.add(preservingCorpus
                        ? "Explicit lexical selection replaces only selected sources; unrelated corpus entries are preserved."
                        : "Explicit dry-run documents are isolated from prior crawl sources.");
            } else {
                mergePrevious(previous, sources, includePatterns, excludePatterns, warnings);
                sourceConfigs.putAll(previousSourceConfigs(
                        project.root(), knowledgeBase.id(), previous, sources));
            }

            int explicitDocuments = 0;
            boolean unrestrictedSource = false;
            if (documents != null && documents.isArray()) {
                for (int i = 0; i < documents.size(); i++) {
                    JsonNode document = documents.get(i);
                    if (!document.isObject()) {
                        return ToolResult.error("documents[" + i + "] must be an object.");
                    }
                    String path = text(document, "path");
                    String url = text(document, "url");
                    String requestedSourceType = firstNonBlank(text(document, "sourceType"), "FILE");
                    if ((path == null) == (url == null)
                            && !LocalExternalSourceLoaderRegistry.identityWithoutLocator(
                                    requestedSourceType, propertiesMap(document.path("properties"), mapper))) {
                        return ToolResult.error(
                                "documents[" + i + "] must provide exactly one of path or url.");
                    }
                    if (LocalExternalSourceLoaderRegistry.downloadsOriginalFiles(requestedSourceType)) {
                        // File-backed providers: download originals, then process each file
                        // through its content-type pipeline exactly like local files
                        // (PDF → pdf/VLM OCR, xlsx → excel, ...).
                        Path directory = materializeExternalSourceDirectory(
                                document, requestedSourceType, firstNonBlank(path, url),
                                project, knowledgeBase, dryRun(params));
                        if (dryRun(params)) {
                            temporarySources.add(directory);
                            sources.add(directory.toString());
                            explicitDocuments++;
                            unrestrictedSource = true;
                            continue;
                        }
                        List<Path> downloaded;
                        try {
                            Map<String, Object> properties = document.path("properties").isObject()
                                    ? mapper.convertValue(document.path("properties"),
                                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {})
                                    : Map.of();
                            int maxDocuments = document.path("maxDocuments").asInt(0);
                            LocalExternalSourceLoaderRegistry.MaterializedFiles materialized =
                                    LocalExternalSourceLoaderRegistry.materializeFiles(requestedSourceType,
                                            firstNonBlank(path, url), properties, directory, maxDocuments);
                            downloaded = materialized.files();
                            warnings.addAll(materialized.warnings());
                        } catch (Exception error) {
                            return ToolResult.error("Source download failed for "
                                    + requestedSourceType + ": "
                                    + firstNonBlank(error.getMessage(), error.getClass().getSimpleName()));
                        }
                        if (downloaded.isEmpty()) {
                            return ToolResult.error("Source " + requestedSourceType
                                    + " produced no downloadable files");
                        }
                        String label = firstNonBlank(text(document, "label"), requestedSourceType);
                        for (Path file : downloaded) {
                            sources.add(file.toString());
                            ObjectNode sourceConfig = mapper.createObjectNode()
                                    .put("path", file.toString())
                                    .put("sourceType", "FILE")
                                    .put("label", label + ": " + file.getFileName());
                            copyMaterializedPipelineOptions(document, sourceConfig);
                            sourceConfig.putObject("properties")
                                    .put("externalSourceType", requestedSourceType.toUpperCase(Locale.ROOT));
                            sourceConfigs.put(file.toString(), sourceConfig);
                        }
                        explicitDocuments += downloaded.size();
                        unrestrictedSource = true;
                        continue;
                    }
                    if (LocalExternalSourceLoaderRegistry.supports(requestedSourceType)) {
                        String locator = firstNonBlank(path, url);
                        Path resolved = materializeExternalSource(document, requestedSourceType, locator,
                                project, knowledgeBase, dryRun(params));
                        if (dryRun(params)) temporarySources.add(resolved);
                        sources.add(resolved.toString());
                        ObjectNode sourceConfig = mapper.createObjectNode()
                                .put("path", resolved.toString())
                                .put("sourceType", "FILE")
                                .put("loaderName", "external-materialized")
                                .put("label", firstNonBlank(text(document, "label"), requestedSourceType));
                        copyMaterializedPipelineOptions(document, sourceConfig);
                        sourceConfig.putObject("properties")
                                .put("externalSourceType", requestedSourceType.toUpperCase(Locale.ROOT))
                                .put("externalLoader", text(document, "loaderName") == null
                                        ? "automatic" : text(document, "loaderName"));
                        sourceConfigs.put(resolved.toString(), sourceConfig);
                        explicitDocuments++;
                        unrestrictedSource = true;
                        continue;
                    }
                    if ("WEB_CRAWL".equalsIgnoreCase(requestedSourceType)) {
                        if (url == null) {
                            return ToolResult.error(
                                    "documents[" + i + "] WEB_CRAWL requires url as the crawl seed.");
                        }
                        Path directory = materializeExternalSourceDirectory(
                                document, requestedSourceType, url, project, knowledgeBase, dryRun(params));
                        if (dryRun(params)) {
                            temporarySources.add(directory);
                            sources.add(directory.toString());
                            explicitDocuments++;
                            unrestrictedSource = true;
                            continue;
                        }
                        int webCrawlMaxDepth = document.path("maxDepth").asInt(1);
                        int webCrawlMaxDocuments = document.path("maxDocuments").asInt(0);
                        WebCrawlFetcher.Result crawlResult;
                        try {
                            crawlResult = WebCrawlFetcher.crawl(url, webCrawlMaxDepth, webCrawlMaxDocuments,
                                    strings(document.get("includePatterns")),
                                    strings(document.get("excludePatterns")),
                                    directory, allowPrivateNetworkUrls(project));
                        } catch (Exception error) {
                            return ToolResult.error("WEB_CRAWL failed for " + url + ": "
                                    + firstNonBlank(error.getMessage(), error.getClass().getSimpleName()));
                        }
                        warnings.addAll(crawlResult.warnings());
                        String label = firstNonBlank(text(document, "label"), url);
                        for (WebCrawlFetcher.Page page : crawlResult.pages()) {
                            sources.add(page.file().toString());
                            ObjectNode pageConfig = mapper.createObjectNode()
                                    .put("path", page.file().toString())
                                    .put("sourceType", "FILE")
                                    .put("loaderName", "external-materialized")
                                    .put("label", label + ": " + page.url());
                            copyMaterializedPipelineOptions(document, pageConfig);
                            pageConfig.putObject("properties")
                                    .put("externalSourceType", "WEB_CRAWL")
                                    .put("sourceUrl", page.url());
                            sourceConfigs.put(page.file().toString(), pageConfig);
                        }
                        explicitDocuments += crawlResult.pages().size();
                        unrestrictedSource = true;
                        continue;
                    }
                    Path resolved;
                    if ("OBSIDIAN".equalsIgnoreCase(requestedSourceType)) {
                        if (path == null) return ToolResult.error("Obsidian local crawl requires a vault path.");
                        resolved = context.resolvePath(path).toAbsolutePath().normalize();
                    } else if (url != null) {
                        String label = firstNonBlank(text(document, "label"), url);
                        resolved = materializeRemoteSource(
                                url, label, project, knowledgeBase, dryRun(params));
                        if (dryRun(params)) {
                            temporarySources.add(resolved);
                        }
                    } else {
                        resolved = context.resolvePath(path).toAbsolutePath().normalize();
                    }
                    if (!Files.exists(resolved)) {
                        return ToolResult.error("Local crawl source does not exist: " + resolved);
                    }
                    sources.add(resolved.toString());
                    ObjectNode sourceConfig = mapper.createObjectNode().put("path", resolved.toString());
                    copyDocumentOptions(document, sourceConfig);
                    if ("OBSIDIAN".equalsIgnoreCase(requestedSourceType)) {
                        sourceConfig.put("sourceType", "FILE");
                        sourceConfig.putObject("properties").put("externalSourceType", "OBSIDIAN");
                        excludePatterns.add("**/.obsidian/**");
                        excludePatterns.add("**/.trash/**");
                        excludePatterns.add("**/.git/**");
                    }
                    if (url != null) {
                        JsonNode configuredProperties = sourceConfig.get("properties");
                        ObjectNode properties = configuredProperties != null && configuredProperties.isObject()
                                ? (ObjectNode) configuredProperties
                                : mapper.createObjectNode();
                        properties.put("sourceUrl", url);
                        properties.put("externalSourceType", "URL");
                        sourceConfig.set("properties", properties);
                    }
                    sourceConfigs.put(resolved.toString(), sourceConfig);
                    explicitDocuments++;
                    List<String> selectedIncludes = strings(document.get("includePatterns"));
                    if (selectedIncludes.isEmpty()) {
                        unrestrictedSource = true;
                    } else {
                        includePatterns.addAll(selectedIncludes);
                    }
                    excludePatterns.addAll(strings(document.get("excludePatterns")));
                }
            }

            JsonNode codeProjectSelectors = params.get("codeProjects");
            boolean noDocuments = documents == null || documents.isNull() || documents.isEmpty();
            boolean noCodeProjects = codeProjectSelectors == null
                    || codeProjectSelectors.isNull() || codeProjectSelectors.isEmpty();
            boolean folderBootstrap = noDocuments && noCodeProjects;
            if (folderBootstrap) {
                String folder = project.root().toString();
                sources.add(folder);
                sourceConfigs.putIfAbsent(folder, mapper.createObjectNode().put("path", folder));
                unrestrictedSource = true;
                excludePatterns.addAll(DEFAULT_CODE_EXCLUDES);
                codeProjectSelectors = mapper.createArrayNode().add(project.id());
            }
            CodeProjectSelection selectedProjects = selectCodeProjects(
                    codeProjectSelectors, project);
            if (selectedProjects.error() != null) {
                return ToolResult.error(selectedProjects.error());
            }
            for (SelectedCodeProject selected : selectedProjects.projects()) {
                if (!Files.exists(selected.root())) {
                    return ToolResult.error("Registered code project source does not exist: "
                            + selected.root());
                }
                sources.add(selected.root().toString());
                ObjectNode sourceConfig = sourceConfigs.computeIfAbsent(selected.root().toString(),
                        ignored -> mapper.createObjectNode().put("path", selected.root().toString()));
                if (!folderBootstrap) {
                    sourceConfig.put("pipelineId", LocalCrawlCapabilities.CODE_PIPELINE);
                }
                includePatterns.addAll(selected.includePatterns());
                excludePatterns.addAll(DEFAULT_CODE_EXCLUDES);
                excludePatterns.addAll(selected.excludePatterns());
            }

            if (sources.isEmpty()) {
                return ToolResult.error("Provide at least one local document or codeProjects selector.");
            }
            if (unrestrictedSource) {
                includePatterns.clear();
            }

            for (String source : sources) {
                sourceConfigs.computeIfAbsent(source,
                        ignored -> mapper.createObjectNode().put("path", source));
            }
            ObjectNode executionRequest = params.deepCopy();
            executionRequest.remove("_asyncWorker");
            executionRequest.remove("_asyncJobId");
            ArrayNode normalizedDocuments = executionRequest.putArray("documents");
            sourceConfigs.values().forEach(normalizedDocuments::add);
            String projectPipelineError = preservingCorpus ? null
                    : registerProjectPipelines(executionRequest, project);
            if (projectPipelineError != null) {
                return ToolResult.error(projectPipelineError);
            }
            String validationError = LocalCrawlCapabilities.validationError(executionRequest);
            if (validationError != null) {
                return ToolResult.error(validationError);
            }
            String pipelineValidationError =
                    preservingCorpus ? null : LocalModelPipelineRunner.validatePipelineDefinitions(
                            project.root(), executionRequest);
            if (pipelineValidationError != null) {
                return ToolResult.error(pipelineValidationError);
            }
            addUnsupportedWarnings(executionRequest, warnings);
            List<String> configurationWarnings =
                    CrawlDocumentsTool.pipelineConfigurationWarnings(executionRequest);
            warnings.addAll(configurationWarnings);

            if (!dryRun(params) && !preservingCorpus) {
                LocalSubprocessWatchdog.CapacityAdmission admission =
                        LocalSubprocessWatchdog.get().awaitCrawlCapacity(reason ->
                                reportStage(params, "WAITING_FOR_CAPACITY",
                                        "Waiting for local hardware capacity: " + reason, 20));
                if (!admission.admitted()) {
                    String disposition = "TIMED_OUT".equals(admission.outcome())
                            ? "timed out after " + admission.waitedMs() + " ms"
                            : "was rejected immediately";
                    return ToolResult.error("Project-local crawl hardware-capacity admission "
                            + disposition + ": " + admission.reason()
                            + ". Configure admissionMode=wait|fail|off and RAM/GPU thresholds "
                            + "through subprocess_watchdog config_update.");
                }
                if (admission.waited()) {
                    reportStage(params, "CAPACITY_ADMITTED",
                            "Local hardware capacity became available after "
                                    + admission.waitedMs() + " ms", 25);
                }
            }

            KompileProjectCrawlProfile profile = new KompileProjectCrawlProfile();
            profile.setId(knowledgeBase.id());
            profile.setName(knowledgeBase.name());
            profile.setDescription("Project-local MCP knowledge base");
            profile.setSources(new ArrayList<>(sources));
            profile.setMaxDepth(64);
            profile.setMaxDocuments(0);
            profile.setIncludePatterns(new ArrayList<>(includePatterns));
            profile.setExcludePatterns(new ArrayList<>(excludePatterns));
            profile.setLoader("auto");
            profile.setChunker("recursive-character");
            profile.setCollection(knowledgeBase.name());
            profile.setSourceType("FILE");
            profile.setFactSheetName(knowledgeBase.name());
            profile.setGraphLocal(true);
            profile.setGraphAutoStart(true);
            profile.setMetadata(new LinkedHashMap<>(Map.of(
                    "backend", "project-local",
                    "graphFile", LocalProjectGraphBackend.GRAPH_FILE)));

            boolean dryRun = params.path("dryRun").asBoolean(false);
                List<LocalProjectGraphBackend.CodeProjectSource> graphCodeProjects =
                        selectedProjects.projects().stream()
                                .map(selected -> new LocalProjectGraphBackend.CodeProjectSource(
                                        selected.root(), selected.codeProjectId(), selected.name(),
                                        selected.includePatterns(), selected.excludePatterns()))
                                .toList();
                LocalCrawlRunner.GraphContext graphContext =
                        new LocalCrawlRunner.GraphContext(
                                knowledgeBase.id(), knowledgeBase.name(), knowledgeBase.factSheetId(),
                                project.id(), graphCodeProjects, text(params, "_asyncJobId"));
                reportStage(params, "DOCUMENT_PROCESSING",
                        "Loading and extracting project documents", 30);
                ProjectCrawlCommand.ModelPipelineExecutor reportingModelExecutor =
                        (root, file, pipeline, loadedText) -> {
                            if (preservingCorpus || tracker != null) {
                                throw new IOException("Model execution is forbidden for preserving lexical corpus updates");
                            }
                            reportStage(params, "MODEL_INITIALIZATION",
                                    "Initializing or running the selected model-backed document pipeline",
                                    30);
                            try {
                                if (modelPipelineExecutor != null) {
                                    return modelPipelineExecutor.extract(root, file, pipeline, loadedText);
                                }
                                return LocalModelPipelineRunner.extract(
                                        root, file, pipeline, loadedText,
                                        progress -> reportPipelineProgress(
                                                params, file, pipeline, progress));
                            } finally {
                                reportStage(params, "DOCUMENT_PROCESSING",
                                        "Processing extracted documents", 60);
                            }
                        };
                LocalCrawlRunner.ExecutionResult lifecycle =
                        LocalCrawlRunner.execute(
                                profile, project.root(), dryRun, executionRequest,
                                graphContext, mapper, reportingModelExecutor, graphBackend, publication);
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedException("Project-local crawl cancelled before persistence");
                }
                reportStage(params, "PERSISTENCE",
                        "Persisting crawl metadata, graph updates, and searchable artifacts", 85);
                ProjectCrawlCommand.LocalCrawlExecution execution = lifecycle.crawlExecution();
                LocalProjectGraphBackend.GraphUpdate graphUpdate = lifecycle.graphUpdate();
                if (!dryRun && !preservingCorpus) {
                    // Preserving jobs already persisted a request-bound immutable receipt. No
                    // fallible metadata writes may turn a successful corpus commit into failure.
                    persistRequest(execution.outputDirectory(), executionRequest, project, knowledgeBase);
                    if (graphUpdate != null) {
                        persistProjectGraphProfile(project, profile, knowledgeBase,
                                selectedProjects.projects(), graphUpdate);
                    }
                }
                ObjectNode summary = dryRun
                        ? dryRunSummary(project.root(), profile, execution, executionRequest,
                                warnings, explicitDocuments, isolatedExplicitPreview)
                        : readSummary(project.root(), knowledgeBase.id());
                String effectiveStatus = execution.status();
                if (graphUpdate != null && !graphUpdate.semanticExtractionErrors().isEmpty()
                        && !"FAILED".equals(effectiveStatus)) {
                    effectiveStatus = "COMPLETED_WITH_ERRORS";
                }
                reportStage(params, "FINALIZING", "Finalizing the crawl result and next actions", 95);
                summary.put("backend", "project-local");
                summary.put("distributed", false);
                summary.put("projectRoot", project.root().toString());
                summary.put("codeProjectId", project.id());
                summary.put("projectManifest", project.root().resolve("kompile.project.json").toString());
                String resultJobId = owningJob == null ? knowledgeBase.id() : owningJob.jobId();
                summary.put("jobId", resultJobId);
                summary.put("status", effectiveStatus);

                Map<String, Object> metadata = new LinkedHashMap<>();
                metadata.put("jobId", resultJobId);
                metadata.put("status", effectiveStatus);
                metadata.put("backend", "project-local");
                metadata.put("distributed", false);
                metadata.put("executionMode", LocalCrawlRunner.executionMode());
                metadata.put("projectRoot", project.root().toString());
                metadata.put("codeProjectId", project.id());
                metadata.put("projectManifest", project.root().resolve("kompile.project.json").toString());
                KompileCodingProject directoryProject =
                        findDirectoryCodingProject(project.manifest(), project.root());
                if (directoryProject != null && firstNonBlank(directoryProject.getMetadataPath()) != null) {
                    metadata.put("projectMetadata", project.root()
                            .resolve(directoryProject.getMetadataPath()).normalize().toString());
                }
                metadata.put("knowledgeBase", knowledgeBase.id());
                metadata.put("sourceCount", sources.size());
                metadata.put("addedDocumentSelectors", explicitDocuments);
                metadata.put("codeProjectCount", selectedProjects.projects().size());
                metadata.put("documentCount", execution.documentCount());
                metadata.put("chunkCount", execution.chunkCount());
                if (execution.corpusReceipt() != null) {
                    metadata.put("corpusReceipt", mapper.convertValue(execution.corpusReceipt(), Map.class));
                    metadata.put("corpusUpdate", LocalCorpusPublication.UPDATE);
                    metadata.put("scope", "LEXICAL_ONLY");
                }
                metadata.put("failedDocumentCount", execution.documentFailures().size());
                metadata.put("documentFailures", execution.documentFailures());
                if (knowledgeBase.factSheetId() != null) {
                    metadata.put("factSheetId", knowledgeBase.factSheetId());
                }
                if (graphUpdate != null) {
                    metadata.put("graphPath", graphUpdate.graphPath().toString());
                    metadata.put("graphEntityCount", graphUpdate.entities());
                    metadata.put("graphRelationCount", graphUpdate.relations());
                    metadata.put("codeEntityCount", graphUpdate.codeEntities());
                    metadata.put("semanticEntityCount", graphUpdate.semanticEntities());
                    metadata.put("semanticRelationCount", graphUpdate.semanticRelations());
                    metadata.put("semanticExtractionErrors", graphUpdate.semanticExtractionErrors());
                    metadata.put("entityResolutionEnabled", graphUpdate.entityResolutionEnabled());
                    metadata.put("entityResolutionMergedCount", graphUpdate.entitiesMerged());
                    metadata.put("entityResolutionTypeCorrectionCount",
                            graphUpdate.entityTypesCorrected());
                    metadata.put("entityResolutionIdentifierLinkCount",
                            graphUpdate.identifierLinksCreated());
                    metadata.put("embeddingVectorCount", graphUpdate.embeddingVectors());
                    if (graphUpdate.embeddingAlgorithm() != null) {
                    metadata.put("embeddingAlgorithm", graphUpdate.embeddingAlgorithm());
                    }
                    metadata.put("enrichmentRequested", graphUpdate.enrichmentRequested());
                    metadata.put("reasoningLearningEnabled",
                            graphUpdate.reasoningLearningEnabled());
                    metadata.put("folPslLearned", graphUpdate.folPslLearned());
                    metadata.put("mebnLearned", graphUpdate.mebnLearned());
                    metadata.put("reasoningModelsTrained",
                            graphUpdate.reasoningModelsTrained());
                    metadata.put("pslRuleCount", graphUpdate.pslRuleCount());
                    metadata.put("mebnFragmentCount", graphUpdate.mebnFragmentCount());
                }
                metadata.put("warnings", warnings);
                metadata.put("configurationWarnings", configurationWarnings);
                metadata.put("requestedConfiguration", LocalCrawlJobStore.redact(params));
                metadata.put("effectiveConfiguration", LocalCrawlJobStore.redact(executionRequest));
                if (dryRun) {
                    metadata.put("preview", mapper.convertValue(summary,
                            new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() { }));
                }
                metadata.put("nextTools", List.of(
                        "knowledge_search", "knowledge_status", "crawl_control", "crawl_result",
                        "graph_reasoning_query", "graph_reason", "ask_graph_mebn", "graph_embeddings",
                        "graph_export", "graph_import", "memory"));
                CrawlResultHandle.from(summary, "project-local", knowledgeBase.id(),
                        knowledgeBase.id()).attachTo(metadata);

                StringBuilder output = new StringBuilder();
                output.append(dryRun ? "Project-local crawl preview complete."
                                : "FAILED".equals(effectiveStatus)
                                ? "Project-local crawl failed."
                                : "COMPLETED_WITH_ERRORS".equals(effectiveStatus)
                                ? "Project-local knowledge base updated with extraction errors."
                                : "Project-local knowledge base updated.")
                        .append(" Knowledge base: ").append(knowledgeBase.id()).append(". ")
                        .append("Sources: ").append(sources.size()).append(". ");
                if (!dryRun) {
                    output.append("Documents: ").append(execution.documentCount()).append(". ")
                            .append("Chunks: ").append(execution.chunkCount()).append(". ");
                    if (graphUpdate != null) {
                        output.append("Graph entities: ").append(graphUpdate.entities()).append(". ")
                                .append("Relations: ").append(graphUpdate.relations()).append(". ")
                                .append("Semantic entities: ").append(graphUpdate.semanticEntities()).append(". ")
                                .append("Semantic relations: ").append(graphUpdate.semanticRelations()).append(". ")
                                .append("Entity merges: ").append(graphUpdate.entitiesMerged()).append(". ")
                                .append("Entity type corrections: ")
                                .append(graphUpdate.entityTypesCorrected()).append(". ")
                                .append("Identifier links: ")
                                .append(graphUpdate.identifierLinksCreated()).append(". ")
                                .append("Embedding vectors: ").append(graphUpdate.embeddingVectors()).append(". ")
                                .append("FOL/PSL learned: ").append(graphUpdate.folPslLearned()).append(". ")
                                .append("MEBN learned: ").append(graphUpdate.mebnLearned()).append(". ");
                    }
                }
                if (!execution.documentFailures().isEmpty()) {
                    output.append(" Failed documents: ").append(execution.documentFailures().size()).append(".");
                    for (ProjectCrawlCommand.LocalCrawlFailure failure : execution.documentFailures()) {
                        output.append("\n- ")
                                .append(firstNonBlank(failure.relativePath(), failure.source(), failure.documentId()))
                                .append(": ").append(firstNonBlank(failure.message(), "Document extraction failed"));
                    }
                }
                if (graphUpdate != null && !graphUpdate.semanticExtractionErrors().isEmpty()) {
                    output.append(" Semantic extraction errors: ")
                            .append(graphUpdate.semanticExtractionErrors().size()).append(".");
                    for (String error : graphUpdate.semanticExtractionErrors()) {
                        output.append("\n- ").append(error);
                    }
                }
                output.append(" Backend: project-local MCP host ("
                        + LocalCrawlRunner.executionMode() + ", blocking compatibility mode).");
                if (!warnings.isEmpty()) {
                    output.append(" Warnings: ").append(String.join(" ", warnings));
                }
                output.append("\n").append(summary.toPrettyString());
                return new ToolResult("crawl_documents", output.toString(), metadata,
                        "FAILED".equals(effectiveStatus));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ToolResult.error("Project-local crawl cancelled: " + message(e));
        } catch (Exception e) {
            return ToolResult.error("Project-local crawl failed: " + message(e));
        } finally {
            for (Path temporarySource : temporarySources) {
                try {
                    deleteRecursively(temporarySource);
                } catch (IOException ignored) {
                    // Best-effort cleanup of a dry-run download.
                }
            }
            if (crossProcessLock != null) {
                crossProcessLock.close();
            }
            if (crawlLock != null && crawlLock.isHeldByCurrentThread()) {
                crawlLock.unlock();
                // Retain lock identities: removing an unlocked entry can split concurrent writers.
            }
        }
    }

    static CrossProcessCrawlLock acquireCrossProcessCrawlLock(Path lockPath)
            throws IOException, InterruptedException {
        Path normalized = lockPath.toAbsolutePath().normalize();
        Path parent = normalized.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        FileChannel channel = FileChannel.open(
                normalized, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            while (true) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedException("Interrupted while waiting for crawl lock " + normalized);
                }
                try {
                    FileLock lock = channel.tryLock();
                    if (lock != null) {
                        return new CrossProcessCrawlLock(channel, lock);
                    }
                } catch (OverlappingFileLockException ignored) {
                    // Another thread in this JVM holds the channel lock; retry briefly.
                }
                Thread.sleep(25L);
            }
        } catch (Throwable failure) {
            try {
                channel.close();
            } catch (IOException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            if (failure instanceof IOException io) {
                throw io;
            }
            if (failure instanceof InterruptedException ie) {
                throw ie;
            }
            if (failure instanceof RuntimeException re) {
                throw re;
            }
            throw new IOException("Failed to acquire crawl file lock " + normalized, failure);
        }
    }

    static final class CrossProcessCrawlLock implements AutoCloseable {
        private final FileChannel channel;
        private final FileLock lock;

        CrossProcessCrawlLock(FileChannel channel, FileLock lock) {
            this.channel = channel;
            this.lock = lock;
        }

        @Override
        public void close() {
            try {
                if (lock != null && lock.isValid()) {
                    lock.release();
                }
            } catch (IOException ignored) {
                // Best-effort unlock.
            } finally {
                try {
                    if (channel != null && channel.isOpen()) {
                        channel.close();
                    }
                } catch (IOException ignored) {
                    // Best-effort close.
                }
            }
        }
    }

    private ObjectNode flattenConfig(JsonNode params) {
        ObjectNode merged = params.path("config").deepCopy();
        params.fields().forEachRemaining(field -> {
            if (!"config".equals(field.getKey())) merged.set(field.getKey(), field.getValue());
        });
        merged.remove("config");
        return merged;
    }

    public ToolResult crawlSource(JsonNode params, ToolContext context) {
        if (params.path("config").isObject()) return crawlSource(flattenConfig(params), context);
        String path = text(params, "path");
        String url = text(params, "url");
        String inline = text(params, "text");
        boolean dryRun = params.path("dryRun").asBoolean(false);

        try {
            ObjectNode request = params.deepCopy();
            request.remove("path");
            request.remove("url");
            request.remove("text");
            request.remove("title");
            request.remove("factSheetId");
            request.put("dryRun", dryRun);
            String provider = firstNonBlank(text(params, "provider"), text(params, "llmProvider"));
            String model = text(params, "model");
            String thinking = text(params, "thinking");
            if (provider != null || model != null || thinking != null) {
                ObjectNode extraction = request.path("graphExtraction").isObject()
                        ? request.path("graphExtraction").deepCopy() : mapper.createObjectNode();
                if (provider != null) extraction.put("llmProvider", provider);
                if (model != null) extraction.put("modelName", model);
                if (thinking != null) extraction.put("thinking", thinking);
                request.set("graphExtraction", extraction);
            }
            request.remove(List.of("provider", "llmProvider", "model", "thinking"));
            List<Map<String, Object>> nativeSelections = graphBackend.preflightNativeChat(
                    project(context.getWorkingDirectory()).root(), request);
            String title = firstNonBlank(text(params, "title"), path, url, "inline knowledge");
            String pipelineId = text(params, "pipelineId");
            request.remove("pipelineId");
            if (params.hasNonNull("factSheetId")) {
                request.putObject("knowledgeBase").put("id", params.path("factSheetId").asInt());
            }
            if (path != null) {
                ObjectNode doc = request.putArray("documents").addObject().put("path", path).put("label", title);
                if (pipelineId != null) doc.put("pipelineId", pipelineId);
                return crawlDocuments(request, context);
            }
            if (url != null) {
                ObjectNode doc = request.putArray("documents").addObject().put("url", url).put("label", title);
                if (pipelineId != null) doc.put("pipelineId", pipelineId);
                return crawlDocuments(request, context);
            }
            if (inline == null) {
                return ToolResult.error("Provide exactly one of: path, url, or text.");
            }
            if (dryRun) {
                return ToolResult.success("crawl_source",
                        "Project-local inline configuration preview complete; no model call, source or index artifacts were written.",
                        Map.of("backend", "project-local", "status", "DRY_RUN", "persisted", false,
                                "graphExtractionResolution", nativeSelections,
                                "effectiveRequest", LocalCrawlJobStore.redact(request)));
            }

            ProjectState project = ensureDirectoryProject(context.getWorkingDirectory());
            KnowledgeBaseRef kb = knowledgeBase(request.get("knowledgeBase"), project);
            if (kb.error() != null) {
                return ToolResult.error(kb.error());
            }
            Path sourceDirectory = project.root().resolve("data/knowledge-sources")
                    .resolve(kb.id()).normalize();
            if (!sourceDirectory.startsWith(project.root())) {
                return ToolResult.error("Inline knowledge source escapes the project root.");
            }
            Files.createDirectories(sourceDirectory);
            String fileName = slug(title) + "-" + Integer.toUnsignedString(inline.hashCode(), 16) + ".md";
            Path source = sourceDirectory.resolve(fileName);
            String markdown = "# " + title + "\n\n" + inline.strip() + "\n";
            Files.writeString(source, markdown, StandardCharsets.UTF_8);
            ObjectNode inlineDoc = request.putArray("documents").addObject()
                    .put("path", source.toString())
                    .put("label", title);
            if (pipelineId != null) inlineDoc.put("pipelineId", pipelineId);
            return crawlDocuments(request, context);
        } catch (Exception e) {
            return ToolResult.error("Project-local crawl_source failed: " + message(e));
        }
    }

    public ToolResult discover(String section, Path workingDirectory) {
        try {
            ProjectState project = project(workingDirectory);
            ObjectNode catalog = mapper.createObjectNode();
            catalog.put("section", section);
            ObjectNode backend = catalog.putObject("backend")
                    .put("mode", "project-local")
                    .put("projectRoot", project.root().toString())
                    .put("codeProjectId", project.id())
                    .put("projectManifest", project.root().resolve("kompile.project.json").toString())
                    .put("distributed", false)
                    .put("coordination", "stdio MCP host with pooled model-runtime children")
                    .put("executionMode", LocalCrawlRunner.executionMode())
                    .put("autoConfigureDirectoryMetadataOnWrite", true);
            KompileCodingProject directoryProject =
                    findDirectoryCodingProject(project.manifest(), project.root());
            backend.put("directoryMetadataConfigured", directoryProject != null
                    && !requiresDirectoryProjectMetadata(project.root(), directoryProject));

            if (matches(section, "sources")) {
                ArrayNode types = catalog.putArray("sourceTypes");
                sourceType(types, "FILE", true, "One explicit local file.");
                sourceType(types, "DIRECTORY", true, "A local directory tree.");
                sourceType(types, "CODE_PROJECT", true,
                        "A code project registered in kompile.project.json, or the current directory.");
                sourceType(types, "URL", true,
                        "Fetched directly by the in-process MCP worker over HTTP or HTTPS.");
                sourceType(types, "WEB_CRAWL", true,
                        "Bounded same-origin breadth-first crawl from a url seed (maxDepth default 1, "
                                + "maxDocuments default 25); follows <a href> links, http/https only.");
                sourceType(types, "INLINE_TEXT", true, "Use crawl_source text=... .");
                for (String external : LocalExternalSourceLoaderRegistry.sourceTypes().stream().sorted().toList()) {
                    String description = LocalExternalSourceLoaderRegistry.downloadsOriginalFiles(external)
                            ? "Managed connector: downloads ORIGINAL FILES, then processes each "
                              + "through its content-type pipeline (pdf, pipelineId=vlm-ocr-pdf for "
                              + "scanned PDFs, excel, ...). Identify via properties.fileIds/itemIds, "
                              + "properties.folderId, or path."
                            : "Loaded in-process from a connected account or a stored channel "
                              + "connection (properties.fromChannelConnection); no app server or "
                              + "pasted credentials required.";
                    if (ai.kompile.source.erp.ErpSourceConfiguration.isErp(external)) {
                        description = "Read-only Camel HTTP ingestion: service-root url (or properties.serviceRoot), "
                                + "properties.entitySet and optional connectionName from 'kompile auth source erp'. "
                                + "SAP V2/OData V4, Dynamics F&O, NetSuite REST records, Odoo 19 search_read or Salesforce query; bounded by maxDocuments/maxRecords and maxPages. "
                                + "No RFC, mutations or arbitrary Camel routes.";
                    }
                    sourceType(types, external, true, description);
                }
                sourceType(types, "OBSIDIAN", true,
                        "A local Obsidian vault crawled as a typed Markdown directory source.");
            }
            if (matches(section, "pipelines")) {
                ObjectNode capabilities = LocalCrawlCapabilities.catalog(
                        mapper, LocalCrawlRunner.executionMode());
                ArrayNode pipelines = catalog.putArray("pipelineTypes");
                JsonNode builtinTypes = capabilities.path("pipelineRegistry").path("builtinPipelineTypes");
                if (builtinTypes.isArray()) {
                    for (JsonNode type : builtinTypes) {
                        localPipeline(pipelines, type.asText(), true, "Registered built-in crawl preset.");
                    }
                }
                localPipeline(pipelines, "*", true,
                        "Arbitrary portable pipeline type; execution is selected by its registered processor.");
                ArrayNode projectPipelines = projectPipelineDefaults(project);
                catalog.set("projectRegisteredPipelines", projectPipelines);
                for (JsonNode registered : projectPipelines) {
                    String type = registered.path("pipelineType").asText("CUSTOM");
                    boolean alreadyListed = false;
                    for (JsonNode existing : pipelines) {
                        if (type.equalsIgnoreCase(existing.path("id").asText())) {
                            alreadyListed = true;
                            break;
                        }
                    }
                    if (!alreadyListed) localPipeline(pipelines, type, true, "Project-registered crawl pipeline.");
                }
                ArrayNode steps = (ArrayNode) capabilities.remove("steps");
                steps.addObject().put("id", "GRAPH_EXTRACTION").put("available", true)
                        .put("backend", "project-local")
                        .put("engine", "GraphExtractionOrchestrator")
                        .put("configuration", "graphExtraction + processingRoute")
                        .put("modelExecution", "CHAT_MODEL native text chat, CLI_AGENT, API_AGENT, or LOCAL_MODEL/serving")
                        .put("artifact", "data/crawls/<knowledge-base>/graph.kgraph");
                for (String id : List.of("VECTOR_INDEXING", "ENTITY_RESOLUTION", "LEARNING")) {
                    steps.addObject().put("id", id).put("available", true)
                            .put("backend", "project-local")
                            .put("artifact", "data/crawls/<knowledge-base>/graph.kgraph");
                }
                steps.addObject().put("id", "ENRICHMENT").put("available", true)
                        .put("local", true)
                        .put("engine", "UnifiedGraphReasoningLifecycle")
                        .put("orchestration", "FinalGraphLearningResolutionPipeline")
                        .put("configuration", "steps + hydration + reasoningLearning + runtimeConfig")
                        .put("artifact", "data/crawls/<knowledge-base>/graph.kgraph");
                catalog.set("steps", steps);
                catalog.set("pipelineTemplates", capabilities.remove("pipelineTemplates"));
                catalog.set("loaders", capabilities.remove("loaders"));
                catalog.set("chunkers", capabilities.remove("chunkers"));
                catalog.set("routing", capabilities.remove("routing"));
                catalog.set("modelProcessing", capabilities.remove("modelProcessing"));
                catalog.put("pipelineSystems", capabilities.remove("pipelineSystems"));
                catalog.set("wiringRecipe", capabilities.remove("wiringRecipe"));
                catalog.set("pipelineTypeGuide", capabilities.remove("pipelineTypeGuide"));
                catalog.put("executionMode", LocalCrawlRunner.executionMode());
                catalog.set("requestShape", localRequestShape());
                catalog.set("nativeChat", mapper.valueToTree(Map.of(
                        "backendType", "CHAT_MODEL", "execution", "native-chat",
                        "selector", "graphExtraction.llmProvider=chat[:provider]",
                        "capabilities", List.of("text", "llm"), "providers", NativeChatModels.providers(),
                        "note", "Metadata only; no authentication/inference proof. Tools, VLM and embeddings are not graph-route capabilities.")));
            }
            if (matches(section, "runtime")) {
                catalog.putObject("processingCapacity")
                        .put("backend", "project-local")
                        .put("synchronousCompatibility", true)
                        .put("asynchronousDefault", true)
                        .put("distributed", false)
                        .put("runtimePool", "bounded reusable stdio sessions")
                        .put("runtimeProcesses", "started on demand and owned until the crawl job reaches terminal state")
                        .put("hardwareAdmission", "subprocess_watchdog gates non-dry-run crawls with configurable wait/fail/off behavior")
                        .put("jobLifecycle", "crawl_documents/crawl_source return jobId; crawl_control status polls; crawl_result retrieves terminal output")
                        .put("pollAfterMs", LocalCrawlJobRegistry.DEFAULT_POLL_AFTER_MS)
                        .put("registeredProjectPipelines", projectPipelineDefaults(project).size())
                        .put("executionMode", LocalCrawlRunner.executionMode());
                catalog.putObject("runtimeConfig")
                        .put("incrementalSources", true)
                        .put("incrementalGraph", true)
                        .put("storage", "data/crawls/<knowledge-base>")
                        .put("graphStorage", "data/crawls/<knowledge-base>/graph.kgraph")
                        .put("reasoning", "in-process queries over subprocess-trained portable graph models")
                        .put("embeddingTraining", "bounded learning subprocess: TRANSE/ROTATE + PSL/MEBN with portable write-back")
                        .put("memory", ".kompile/memory via memory and semantic_memory MCP tools");
                catalog.set("subprocessWatchdog",
                        mapper.valueToTree(LocalSubprocessWatchdog.get().statusMap()));
                catalog.put("subprocessWatchdogTool", "subprocess_watchdog");
            }
            if (matches(section, "models")) {
                List<Map<String, Object>> modelInventory =
                        LocalProjectModelBootstrap.inventory(project.root());
                catalog.set("models", mapper.valueToTree(modelInventory));
                catalog.set("sharedModels", mapper.valueToTree(
                        ai.kompile.cli.main.chat.config.KompileLocalModels.discover().stream()
                                .map(ai.kompile.cli.main.chat.config.LiveModelDiscovery.Model::id)
                                .toList()));
                catalog.set("pipelineModelReadiness",
                        projectPipelineModelReadiness(project, modelInventory));
                boolean nativeChildren = CliProcessLauncher.requiresNativeChildren();
                catalog.putObject("modelRuntime")
                        .put("tool", "model_runtime")
                        .put("artifactMode", nativeChildren ? "native-image" : "jar-or-native")
                        .put("artifactTiers", nativeChildren
                                ? "native child executables required"
                                : "native executable or packaged executable JAR")
                        .put("developmentClasspath", false)
                        .put("centralizedService", false)
                        .put("storage", "data/models")
                        .put("lifecycle", "request-scoped staging and serving subprocesses");
            }
            if (matches(section, "knowledge_bases")) {
                catalog.set("knowledgeBases", listKnowledgeBases(project.root()));
            }
            if (matches(section, "code_projects")) {
                catalog.set("codeProjects", codeProjects(project));
            }

            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("section", section);
            metadata.put("backend", "project-local");
            metadata.put("distributed", false);
            metadata.put("endpointsSucceeded", 0);
            metadata.put("endpointsFailed", 0);
            return ToolResult.success("crawl_discover (project-local)",
                    catalog.toPrettyString(), metadata);
        } catch (Exception e) {
            return ToolResult.error("Project-local crawl discovery failed: " + message(e));
        }
    }

    public ToolResult control(JsonNode params, ToolContext context) {
        String operation = params.path("operation").asText("").trim()
                .toLowerCase(Locale.ROOT);
        if (operation.isBlank()) {
            return ToolResult.error("operation is required");
        }
        try {
            String jobId = text(params, "jobId");
            ProductManagedWorkTracker tracker = context.getProductManagedWork();
            if (tracker != null && ("list".equals(operation)
                    || (Set.of("status", "cancel", "transcript").contains(operation)
                    && !tracker.owns(ProductManagedWorkTracker.CRAWL, jobId)))) {
                return ToolResult.error("Product crawl control requires a jobId owned by this session");
            }
            boolean localAsyncJob = LocalCrawlJobRegistry.isJobId(jobId);
            ProjectState discovered = project(context.getWorkingDirectory());
            Path localStateRoot = discovered.root();
            ProjectState project = (localAsyncJob
                    && ("status".equals(operation) || "cancel".equals(operation)
                    || "transcript".equals(operation)))
                    ? null : discovered;
            switch (operation) {
                case "preflight":
                    if (params.path("body").isObject() || params.path("request").isObject()) {
                        return startControlRequest(params, context);
                    }
                    return discover("all", context.getWorkingDirectory());
                case "start":
                    return startControlRequest(params, context);
                case "status":
                    if (jobId == null) {
                        ObjectNode active = mapper.createObjectNode();
                        active.put("backend", "project-local");
                        active.put("activeJobs", LocalCrawlJobRegistry.activeCount());
                        active.set("trackedJobs", mapper.valueToTree(
                                LocalCrawlJobRegistry.activeSummary().get("trackedJobs")));
                        active.put("pollable", true);
                        active.put("pollAfterMs", LocalCrawlJobRegistry.DEFAULT_POLL_AFTER_MS);
                        active.put("reason", "Start returns immediately; poll this operation with the returned jobId.");
                        return ToolResult.success("crawl_status", active.toPrettyString());
                    }
                    LocalCrawlJobRegistry.AsyncJob asyncJob = LocalCrawlJobRegistry.get(jobId);
                    if (asyncJob != null) {
                        return LocalCrawlJobRegistry.status(jobId, mapper, localStateRoot);
                    }
                    if (localAsyncJob) {
                        return LocalCrawlJobRegistry.status(jobId, mapper, localStateRoot);
                    }
                    return localJobResult("status", project.root(), jobId);
                case "list": {
                    ObjectNode result = mapper.createObjectNode();
                    result.put("backend", "project-local");
                    result.put("activeJobs", LocalCrawlJobRegistry.activeCount());
                    result.put("pollable", true);
                    result.put("pollAfterMs", LocalCrawlJobRegistry.DEFAULT_POLL_AFTER_MS);
                    result.set("jobs", listKnowledgeBases(project.root()));
                    result.set("crawlJobs", LocalCrawlJobRegistry.retainedJobs(
                            project.root(), mapper));
                    return ToolResult.success("crawl_list", result.toPrettyString());
                }
                case "transcript":
                    if (jobId == null) {
                        return ToolResult.error("transcript requires jobId");
                    }
                    if (localAsyncJob) {
                        return LocalCrawlJobRegistry.transcript(jobId, mapper, localStateRoot);
                    }
                    return localTranscript(project.root(), jobId);
                case "source_types":
                    return discover("sources", context.getWorkingDirectory());
                case "runtime_config":
                    return discover("runtime", context.getWorkingDirectory());
                case "graph_stats": {
                    LocalProjectGraphBackend.GraphStats stats =
                            graphBackend.stats(context.getWorkingDirectory(), jobId);
                    ObjectNode graph = mapper.createObjectNode();
                    graph.put("backend", "project-local");
                    graph.put("available", true);
                    graph.put("entities", stats.entities());
                    graph.put("relations", stats.relations());
                    graph.put("embeddingVectors", stats.embeddingVectors());
                    graph.put("graphPath", stats.graphPath());
                    return ToolResult.success("crawl_graph_stats", graph.toPrettyString());
                }
                case "cancel":
                    if (jobId == null) {
                        return ToolResult.error("cancel requires jobId");
                    }
                    if (LocalCrawlJobRegistry.cancel(jobId)) {
                        return LocalCrawlJobRegistry.status(jobId, mapper);
                    }
                    return ToolResult.error("Unknown or terminal project-local crawl job: " + jobId
                            + ". synchronous project-local crawls cannot be cancelled; configure a distributed manager "
                            + "for cancellable step-level control.");
                case "retry":
                case "run_step":
                case "archive_step":
                case "clear_graph":
                    return ToolResult.error("crawl_control " + operation
                            + " is unavailable for project-local jobs. Use operation=status/result/cancel "
                            + "for the MCP-owned asynchronous lifecycle, or configure a distributed manager "
                            + "for step-level control.");
                default:
                    return ToolResult.error("Unknown operation: " + operation);
            }
        } catch (Exception e) {
            return ToolResult.error("Project-local crawl_control " + operation
                    + " failed: " + message(e));
        }
    }

    public ToolResult result(String jobId, ToolContext context) {
        if (jobId == null || jobId.isBlank()) {
            return ToolResult.error("crawl_result requires jobId");
        }
        ProductManagedWorkTracker tracker = context.getProductManagedWork();
        if (tracker != null && !tracker.owns(ProductManagedWorkTracker.CRAWL, jobId)) {
            return ToolResult.error("Crawl result is not owned by this product session");
        }
        LocalCrawlJobRegistry.AsyncJob asyncJob = LocalCrawlJobRegistry.get(jobId);
        Path localStateRoot = project(context.getWorkingDirectory()).root();
        if (asyncJob != null) {
            return LocalCrawlJobRegistry.result(jobId, mapper, localStateRoot);
        }
        if (LocalCrawlJobRegistry.isJobId(jobId)) {
            return LocalCrawlJobRegistry.result(jobId, mapper, localStateRoot);
        }
        try {
            ProjectState project = project(context.getWorkingDirectory());
            return localJobResult("result", project.root(), jobId);
        } catch (Exception e) {
            return ToolResult.error("Project-local crawl_result failed: " + message(e));
        }
    }

    public ToolResult search(String query, String knowledgeBase, int limit, ToolContext context) {
        return search(query, null, knowledgeBase, limit, context);
    }

    public ToolResult search(String query, String topic, String knowledgeBase, int limit, ToolContext context) {
        // Product reads must not enter project initialisation, inventory aliases, crawl bootstrap,
        // encoder startup or semantic-cache publication, even if a caller omits its selector.
        if (context.getProductManagedWork() != null) {
            try {
                Path corpus = productReadDirectory(knowledgeBase, context);
                if (corpus == null) return productReadNotReady();
                Path root = context.getWorkingDirectory().toAbsolutePath().normalize();
                return ragSearch.searchLexical(root, List.of(root.resolve("data/crawls").resolve(knowledgeBase)),
                        query, topic, limit);
            } catch (Exception failure) {
                return ToolResult.error("Pinned local knowledge read failed: " + message(failure));
            }
        }
        String selected = knowledgeBase;
        if (selected == null || selected.isBlank()) {
            selected = defaultKnowledgeBaseId(context.getWorkingDirectory());
            ToolResult bootstrap = ensureFolderKnowledgeBase(context);
            if (bootstrap.isError()) {
                return bootstrap;
            }
        }
        return search(query, topic, selected, limit, context.getWorkingDirectory());
    }

    public ToolResult search(String query, String knowledgeBase, int limit, Path workingDirectory) {
        return search(query, null, knowledgeBase, limit, workingDirectory);
    }

    public ToolResult search(String query, String topic, String knowledgeBase, int limit,
                             Path workingDirectory) {
        try {
            ProjectState project = project(workingDirectory);
            ArrayNode bases = listKnowledgeBases(project.root());
            List<Path> selected = new ArrayList<>();
            for (JsonNode base : bases) {
                if (knowledgeBase == null || knowledgeBase.isBlank()
                        || matchesKnowledgeBase(base, knowledgeBase)) {
                    selected.add(Path.of(base.path("path").asText()));
                }
            }
            if (selected.isEmpty()) {
                return ToolResult.error("No project-local knowledge base matches '" + knowledgeBase
                        + "'. Call crawl_discover section=knowledge_bases.");
            }
            return ragSearch.search(project.root(), selected, query, topic, limit);
        } catch (Exception e) {
            return ToolResult.error("Project-local knowledge search failed: " + message(e));
        }
    }

    public ToolResult status(String knowledgeBase, ToolContext context) {
        if (context.getProductManagedWork() != null) {
            try {
                Path corpus = productReadDirectory(knowledgeBase, context);
                if (corpus == null) return productReadNotReady();
                ObjectNode summary = readJson(corpus.resolve("crawl-result.json"));
                ObjectNode result = mapper.createObjectNode().put("available", true).put("backend", "project-local")
                        .put("knowledgeBase", knowledgeBase).put("projectRoot", context.getWorkingDirectory().toString())
                        .put("knowledge_base_count", 1).put("documents_indexed", summary.path("documentCount").asLong())
                        .put("chunks_indexed", summary.path("chunkCount").asLong());
                result.set("summary", summary);
                return ToolResult.success("knowledge_status", result.toString(), Map.of("available", true,
                        "backend", "project-local", "knowledgeBaseCount", 1));
            } catch (Exception failure) {
                return ToolResult.error("Pinned local knowledge status failed: " + message(failure));
            }
        }
        String selected = knowledgeBase;
        if (selected == null || selected.isBlank()) {
            Path workingDirectory = context.getWorkingDirectory();
            try {
                ProjectState project = project(workingDirectory);
                // Status is an inventory operation. If this project already has persisted crawl
                // summaries, report them without implicitly re-running a possibly expensive or
                // incomplete default crawl. Fresh directories still get the historical bootstrap
                // behavior so status remains useful before the first explicit crawl.
                if (!listKnowledgeBases(project.root()).isEmpty()) {
                    return status(null, project.root());
                }
            } catch (Exception e) {
                return ToolResult.error("Project-local knowledge status failed: " + message(e));
            }
            selected = defaultKnowledgeBaseId(workingDirectory);
            ToolResult bootstrap = ensureFolderKnowledgeBase(context);
            if (bootstrap.isError()) {
                return bootstrap;
            }
        }
        return status(selected, context.getWorkingDirectory());
    }

    /** Read-only product branch: the canonical direct KB is mandatory; never enumerate siblings. */
    private Path productReadDirectory(String knowledgeBase, ToolContext context) throws IOException {
        if (knowledgeBase == null || !knowledgeBase.matches("[a-z0-9][a-z0-9._-]{0,127}")
                || !knowledgeBase.equals(slug(knowledgeBase)))
            throw new IOException("An explicit canonical product knowledge base is required");
        Path root = context.getWorkingDirectory().toAbsolutePath().normalize();
        if (!store.findProjectRoot(root).orElse(root).equals(root)) throw new IOException("Foreign project root");
        Path directory = root.resolve("data/crawls").resolve(knowledgeBase);
        ai.kompile.cli.common.SafePaths.requireNoUntrustedSymlinks(directory, "Symbolic-link knowledge root");
        Path corpus = ai.kompile.cli.main.project.LocalCorpusPublication.resolveReadDirectory(root, knowledgeBase);
        for (String name : List.of("crawl-result.json", "chunks.jsonl")) {
            Path file = corpus.resolve(name);
            if (Files.isSymbolicLink(file)) throw new IOException("Symbolic-link corpus artifact");
            if (!Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return null;
        }
        ObjectNode summary = readJson(corpus.resolve("crawl-result.json"));
        if (!"COMPLETED".equals(summary.path("status").asText())) return null;
        for (String key : List.of("documentCount", "chunkCount"))
            if (!summary.path(key).isIntegralNumber() || !summary.path(key).canConvertToLong() || summary.path(key).longValue() < 0)
                throw new IOException("Incomplete corpus summary");
        return corpus;
    }

    private ToolResult productReadNotReady() {
        return new ToolResult("native_knowledge_read", mapper.createObjectNode()
                .put("code", "NATIVE_KNOWLEDGE_NOT_READY").put("status", "NOT_READY")
                .put("message", "The pinned knowledge index is not available; no crawl was started").toString(),
                Map.of("code", "NATIVE_KNOWLEDGE_NOT_READY", "status", "NOT_READY"), true);
    }

    public ToolResult status(String knowledgeBase, Path workingDirectory) {
        try {
            ProjectState project = project(workingDirectory);
            ArrayNode bases = listKnowledgeBases(project.root());
            ArrayNode selected = mapper.createArrayNode();
            long sources = 0;
            long documents = 0;
            long chunks = 0;
            long graphEntities = 0;
            long graphRelations = 0;
            long embeddingVectors = 0;
            for (JsonNode base : bases) {
                if (knowledgeBase != null && !knowledgeBase.isBlank()
                        && !matchesKnowledgeBase(base, knowledgeBase)) {
                    continue;
                }
                selected.add(base);
                sources += base.path("sourceCount").asLong();
                documents += base.path("documentCount").asLong();
                chunks += base.path("chunkCount").asLong();
                graphEntities += base.path("graphEntityCount").asLong();
                graphRelations += base.path("graphRelationCount").asLong();
                embeddingVectors += base.path("embeddingVectorCount").asLong();
            }

            ObjectNode result = mapper.createObjectNode();
            result.put("available", !selected.isEmpty());
            result.putArray("backends").add("project-local-text").add("project-local-kgraph");
            result.put("projectRoot", project.root().toString());
            result.put("knowledge_base_count", selected.size());
            result.put("sources_count", sources);
            result.put("documents_indexed", documents);
            result.put("chunks_indexed", chunks);
            result.put("graph_entities", graphEntities);
            result.put("graph_relations", graphRelations);
            result.put("embedding_vectors", embeddingVectors);
            result.set("knowledgeBases", selected);
            return ToolResult.success("knowledge_status", result.toPrettyString(),
                    Map.of("available", !selected.isEmpty(), "backend", "project-local",
                            "knowledgeBaseCount", selected.size(),
                            "documentsIndexed", documents, "chunksIndexed", chunks,
                            "graphEntities", graphEntities, "graphRelations", graphRelations,
                            "embeddingVectors", embeddingVectors));
        } catch (Exception e) {
            return ToolResult.error("Project-local knowledge status failed: " + message(e));
        }
    }

    private ToolResult startControlRequest(JsonNode params, ToolContext context) {
        try {
            return crawlDocuments(controlRequest(params), context);
        } catch (IllegalArgumentException e) {
            return ToolResult.error(e.getMessage());
        }
    }

    /** Adapt legacy source locators without dropping native routes, model bindings or future request fields. */
    ObjectNode controlRequest(JsonNode params) {
        JsonNode body = params.path("body");
        if (!body.isObject()) body = params.path("request");
        if (!body.isObject()) {
            throw new IllegalArgumentException("start/preflight requires body containing a UnifiedCrawlRequest.");
        }
        if (body.hasNonNull("config") && !body.path("config").isObject()) {
            throw new IllegalArgumentException("config must be an object.");
        }
        ObjectNode request = body.path("config").isObject() ? flattenConfig(body) : body.deepCopy();
        if (!request.hasNonNull("knowledgeBase")) {
            if (request.hasNonNull("factSheetName")) {
                request.putObject("knowledgeBase").put("name", request.path("factSheetName").asText());
            } else if (request.hasNonNull("factSheetId")) {
                request.putObject("knowledgeBase").set("id", request.get("factSheetId"));
            } else if (params.hasNonNull("factSheetId")) {
                request.putObject("knowledgeBase").set("id", params.get("factSheetId"));
            }
        }
        request.remove(List.of("factSheetName", "factSheetId"));
        if (!request.has("documents") && request.has("sources")) {
            JsonNode sources = request.get("sources");
            if (!sources.isArray()) throw new IllegalArgumentException("sources must be an array.");
            ArrayNode documents = request.putArray("documents");
            for (JsonNode source : sources) {
                if (!source.isObject()) throw new IllegalArgumentException("Each source must be an object.");
                ObjectNode document = source.deepCopy();
                String value = text(source, "pathOrUrl");
                String sourceType = text(source, "sourceType");
                if (sourceType != null) {
                    sourceType = sourceType.toUpperCase(Locale.ROOT).replace('-', '_');
                    document.put("sourceType", sourceType);
                }
                if (value != null && !document.hasNonNull("path") && !document.hasNonNull("url")) {
                    boolean logicalExternal = sourceType != null
                            && (LocalExternalSourceLoaderRegistry.supports(sourceType) || "OBSIDIAN".equals(sourceType));
                    document.put(!logicalExternal && (value.startsWith("http://") || value.startsWith("https://"))
                            ? "url" : "path", value);
                }
                document.remove("pathOrUrl");
                documents.add(document);
            }
        }
        request.remove("sources"); // explicit documents replace legacy/config sources
        if (request.hasNonNull("documents") && !request.path("documents").isArray()) {
            throw new IllegalArgumentException("documents must be an array.");
        }
        if (!request.has("async") && params.has("async")) request.set("async", params.get("async"));
        if ("preflight".equalsIgnoreCase(params.path("operation").asText().trim())) {
            // Preflight is never a start, even if the submitted body explicitly requests persistence.
            request.put("dryRun", true).put("async", false).put("waitForCompletion", false);
        }
        return request;
    }

    private ToolResult localJobResult(String operation, Path root, String jobId) throws IOException {
        if (LocalCrawlJobRegistry.isJobId(jobId)) {
            return ToolResult.error("Unknown project-local crawl job: " + jobId);
        }
        ObjectNode summary = readSummary(root, slug(stripLocalPrefix(jobId)));
        if (summary.isEmpty()) {
            return ToolResult.error("Unknown project-local crawl/knowledge base: " + jobId);
        }
        summary.put("backend", "project-local");
        summary.put("distributed", false);
        summary.put("terminal", true);
        String normalizedJobId = slug(stripLocalPrefix(jobId));
        summary.put("jobId", normalizedJobId);
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("backend", "project-local");
        metadata.put("jobId", normalizedJobId);
        CrawlResultHandle.from(summary, "project-local", normalizedJobId,
                normalizedJobId).attachTo(metadata);
        return ToolResult.success("crawl_" + operation, summary.toPrettyString(), metadata);
    }

    private ToolResult localTranscript(Path root, String jobId) throws IOException {
        String id = slug(stripLocalPrefix(jobId));
        Path directory = root.resolve("data/crawls").resolve(id);
        ObjectNode result = mapper.createObjectNode();
        result.put("backend", "project-local");
        result.put("jobId", id);
        ObjectNode summary = readSummary(root, id);
        if (summary.isEmpty()) {
            return ToolResult.error("Unknown project-local crawl/knowledge base: " + jobId);
        }
        result.set("result", summary);
        Path request = directory.resolve("mcp-request.json");
        if (Files.isRegularFile(request)) {
            result.set("request", readJson(request));
        }
        result.put("message", "Project-local crawl jobs are asynchronous by default; this transcript contains the persisted request and terminal result.");
        return ToolResult.success("crawl_transcript", result.toPrettyString());
    }

    private CodeProjectSelection selectCodeProjects(JsonNode selectors, ProjectState project) {
        if (selectors == null || selectors.isNull() || selectors.isEmpty()) {
            return new CodeProjectSelection(List.of(), null);
        }
        if (!selectors.isArray()) {
            return new CodeProjectSelection(List.of(), "codeProjects must be an array.");
        }
        LinkedHashSet<String> requested = new LinkedHashSet<>();
        for (int i = 0; i < selectors.size(); i++) {
            JsonNode selector = selectors.get(i);
            if (!selector.isTextual() || selector.asText().isBlank()) {
                return new CodeProjectSelection(List.of(),
                        "codeProjects[" + i + "] must be a non-blank id or name.");
            }
            requested.add(selector.asText().trim().toLowerCase(Locale.ROOT));
        }
        boolean all = requested.remove("*");
        List<SelectedCodeProject> available = availableCodeProjects(project);
        List<SelectedCodeProject> selected = new ArrayList<>();
        Set<String> matched = new LinkedHashSet<>();
        for (SelectedCodeProject candidate : available) {
            boolean match = all || candidate.aliases().stream()
                    .map(value -> value.toLowerCase(Locale.ROOT))
                    .anyMatch(requested::contains);
            if (match) {
                selected.add(candidate);
                candidate.aliases().stream().map(value -> value.toLowerCase(Locale.ROOT))
                        .filter(requested::contains).forEach(matched::add);
            }
        }
        requested.removeAll(matched);
        if (!requested.isEmpty()) {
            return new CodeProjectSelection(selected,
                    "Unknown or inactive Kompile codeProjects selectors: " + requested);
        }
        if (selected.isEmpty()) {
            return new CodeProjectSelection(List.of(),
                    "No active Kompile code projects matched codeProjects.");
        }
        return new CodeProjectSelection(selected, null);
    }

    private List<SelectedCodeProject> availableCodeProjects(ProjectState project) {
        List<SelectedCodeProject> projects = new ArrayList<>();
        if (project.manifest() != null && project.manifest().getCodingProjects() != null) {
            for (KompileCodingProject candidate : project.manifest().getCodingProjects()) {
                if (candidate.getLifecycle() != null
                        && !"ACTIVE".equalsIgnoreCase(candidate.getLifecycle().name())) {
                    continue;
                }
                String rootPath = firstNonBlank(candidate.getRootPath(), project.root().toString());
                Path root = Path.of(rootPath);
                if (!root.isAbsolute()) {
                    root = project.root().resolve(root);
                }
                List<String> aliases = new ArrayList<>();
                for (String alias : List.of(
                        firstNonBlank(candidate.getId(), ""),
                        firstNonBlank(candidate.getCodeProjectId(), ""),
                        firstNonBlank(candidate.getName(), ""))) {
                    if (!alias.isBlank()) {
                        aliases.add(alias);
                    }
                }
                if (aliases.isEmpty()) {
                    aliases.add(root.getFileName() != null
                            ? root.getFileName().toString() : "project");
                }
                projects.add(new SelectedCodeProject(root.toAbsolutePath().normalize(), aliases,
                        csv(candidate.getIncludePatterns()), csv(candidate.getExcludePatterns()),
                        firstNonBlank(candidate.getName(), aliases.get(0)),
                        firstNonBlank(candidate.getCodeProjectId(), candidate.getId(), aliases.get(0)),
                        candidate.getFactSheetId(), candidate));
            }
        }
        if (projects.isEmpty()) {
            String implicit = firstNonBlank(project.id(), project.name(),
                    project.root().getFileName() != null
                            ? project.root().getFileName().toString() : "project");
            projects.add(new SelectedCodeProject(project.root(), List.of(implicit, project.name()),
                    List.of(), DEFAULT_CODE_EXCLUDES, project.name(), implicit, null, null));
        }
        return projects;
    }

    private ArrayNode codeProjects(ProjectState project) {
        ArrayNode result = mapper.createArrayNode();
        for (SelectedCodeProject selected : availableCodeProjects(project)) {
            ObjectNode node = result.addObject();
            node.put("id", selected.aliases().get(0));
            node.put("name", selected.name());
            node.put("rootPath", selected.root().toString());
            node.put("lifecycle", "ACTIVE");
            node.put("backend", "project-local");
            node.put("codeProjectId", selected.codeProjectId());
            if (selected.factSheetId() != null) {
                node.put("factSheetId", selected.factSheetId());
            }
            ArrayNode aliases = node.putArray("aliases");
            selected.aliases().forEach(aliases::add);
            ArrayNode includes = node.putArray("includePatterns");
            selected.includePatterns().forEach(includes::add);
            ArrayNode excludes = node.putArray("excludePatterns");
            selected.excludePatterns().forEach(excludes::add);
        }
        return result;
    }

    private LinkedHashMap<String, ObjectNode> previousSourceConfigs(
            Path projectRoot,
            String knowledgeBaseId,
            ObjectNode previousSummary,
            Set<String> previousSources) throws IOException {
        LinkedHashMap<String, ObjectNode> result = new LinkedHashMap<>();
        Path persistedRequest = projectRoot.resolve("data/crawls")
                .resolve(knowledgeBaseId).resolve("mcp-request.json");
        ObjectNode previousRequest = Files.isRegularFile(persistedRequest)
                ? readJson(persistedRequest) : mapper.createObjectNode();
        JsonNode requestBody = previousRequest.path("request");
        JsonNode documents = requestBody.isObject() ? requestBody.get("documents") : null;
        if (documents != null && documents.isArray()) {
            for (JsonNode document : documents) {
                String value = text(document, "path");
                if (value == null) continue;
                try {
                    Path path = Path.of(value);
                    if (!path.isAbsolute()) path = projectRoot.resolve(path);
                    path = path.toAbsolutePath().normalize();
                    if (!previousSources.contains(path.toString()) || !Files.exists(path)) continue;
                    ObjectNode copy = mapper.createObjectNode().put("path", path.toString());
                    copyDocumentOptions(document, copy);
                    result.put(path.toString(), copy);
                } catch (Exception ignored) {
                    // mergePrevious already reports invalid or missing persisted sources.
                }
            }
        }
        for (String source : previousSources) {
            ObjectNode fallback = result.computeIfAbsent(source,
                    ignored -> mapper.createObjectNode().put("path", source));
            if (!fallback.hasNonNull("loaderName")
                    && isSpecificPipelineComponent(previousSummary.get("loader"))) {
                fallback.set("loaderName", previousSummary.get("loader").deepCopy());
            }
            if (!fallback.hasNonNull("chunkerName")
                    && isSpecificPipelineComponent(previousSummary.get("chunker"))) {
                fallback.set("chunkerName", previousSummary.get("chunker").deepCopy());
            }
        }
        return result;
    }

    /** Aggregate crawl summaries use {@code mixed} as reporting metadata, not a runnable component. */
    private static boolean isSpecificPipelineComponent(JsonNode value) {
        return value != null && !value.isNull() && !value.asText().isBlank()
                && !"mixed".equalsIgnoreCase(value.asText().trim());
    }

    private void copyDocumentOptions(JsonNode source, ObjectNode target) {
        for (String field : List.of("label", "sourceType", "pipelineId", "loaderName",
                "chunkerName", "chunkSize", "chunkOverlap", "chunkerOptions",
                "executorId", "processor", "pipelineDefinitionId", "pipelineDefinitionPath",
                "allowedContentTypes", "properties", "includePatterns", "excludePatterns")) {
            copy(source, target, field);
        }
    }

    private void copyMaterializedPipelineOptions(JsonNode source, ObjectNode target) {
        for (String field : List.of("label", "pipelineId", "chunkerName", "chunkSize",
                "chunkOverlap", "chunkerOptions", "executorId", "processor",
                "pipelineDefinitionId", "pipelineDefinitionPath")) {
            copy(source, target, field);
        }
    }

    private void mergePrevious(ObjectNode previous,
                               Set<String> sources,
                               Set<String> includePatterns,
                               Set<String> excludePatterns,
                               List<String> warnings) {
        if (previous == null || previous.isEmpty()) {
            return;
        }
        for (String source : strings(previous.get("sources"))) {
            try {
                if (Files.exists(Path.of(source))) {
                    sources.add(source);
                } else {
                    warnings.add("Dropped missing previous source " + source + ".");
                }
            } catch (Exception e) {
                warnings.add("Dropped invalid previous source " + source + ".");
            }
        }
        includePatterns.addAll(strings(previous.get("includePatterns")));
        excludePatterns.addAll(strings(previous.get("excludePatterns")));
    }

    private void addUnsupportedWarnings(JsonNode params, List<String> warnings) {
        List<String> configured = new ArrayList<>();
        for (String field : List.of("distribution",
                "preprocessing")) {
            if (params.hasNonNull(field)) {
                configured.add(field);
            }
        }
        if (!configured.isEmpty()) {
            warnings.add("The project-local backend ignored distributed-only configuration: "
                    + configured + ".");
        }
        JsonNode steps = params.get("steps");
        if (steps != null && steps.isArray()) {
            List<String> unsupported = new ArrayList<>();
            for (JsonNode step : steps) {
                String id = step.asText("").toUpperCase(Locale.ROOT);
                if (!LocalCrawlCapabilities.supportedSteps().contains(id)) {
                    unsupported.add(id);
                }
            }
            if (!unsupported.isEmpty()) {
                warnings.add("Distributed-only steps were not run locally: " + unsupported + ".");
            }
        }
        JsonNode archivedSteps = params.get("archivedSteps");
        if (archivedSteps != null && archivedSteps.isArray()) {
            List<String> nonArchivable = new ArrayList<>();
            for (JsonNode step : archivedSteps) {
                String rawId = step == null || step.isNull() ? null : step.asText("");
                String id = LocalProjectGraphBackend.sharedLifecycleStepId(rawId);
                CrawlPipelineStepRegistry.StepDescriptor descriptor =
                        CrawlPipelineStepRegistry.get(id);
                if (descriptor != null && !descriptor.archivable()) {
                    nonArchivable.add(id);
                }
            }
            if (!nonArchivable.isEmpty()) {
                warnings.add("Archived steps are not archivable locally and will still run: "
                        + nonArchivable + ".");
            }
        }
    }

    private ArrayNode listKnowledgeBases(Path root) throws IOException {
        ArrayNode result = mapper.createArrayNode();
        Path crawls = root.resolve("data/crawls");
        if (!Files.isDirectory(crawls)) {
            return result;
        }
        try (Stream<Path> directories = Files.list(crawls)) {
            List<Path> sorted = directories.filter(Files::isDirectory)
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                    .toList();
            for (Path directory : sorted) {
                Path summaryPath = directory.resolve("crawl-result.json");
                if (!Files.isRegularFile(summaryPath)) {
                    continue;
                }
                ObjectNode summary = readJson(summaryPath);
                ObjectNode item = result.addObject();
                item.put("id", directory.getFileName().toString());
                item.put("name", firstNonBlank(text(summary, "name"),
                        directory.getFileName().toString()));
                item.put("collection", firstNonBlank(text(summary, "collection"),
                        directory.getFileName().toString()));
                item.put("status", summary.path("status").asText("UNKNOWN"));
                item.put("finishedAt", summary.path("finishedAt").asText(""));
                item.put("sourceCount", summary.path("sources").size());
                item.put("documentCount", summary.path("documentCount").asInt());
                item.put("chunkCount", summary.path("chunkCount").asInt());
                item.put("graphEntityCount", summary.path("graphEntityCount").asInt());
                item.put("graphRelationCount", summary.path("graphRelationCount").asInt());
                item.put("codeEntityCount", summary.path("codeEntityCount").asInt());
                item.put("embeddingVectorCount", summary.path("embeddingVectorCount").asInt());
                item.put("embeddingAlgorithm", summary.path("embeddingAlgorithm").asText(""));
                if (summary.hasNonNull("factSheetId")) {
                    item.put("factSheetId", summary.path("factSheetId").asLong());
                }
                Path graphPath = directory.resolve(LocalProjectGraphBackend.GRAPH_FILE);
                if (Files.isRegularFile(graphPath)) {
                    item.put("graphPath", graphPath.toAbsolutePath().normalize().toString());
                }
                item.put("path", directory.toAbsolutePath().normalize().toString());
                item.put("backend", "project-local");
                item.put("distributed", false);
            }
        }
        return result;
    }

    ArrayNode knowledgeBaseInventory(Path workingDirectory) throws IOException {
        ProjectState project = project(workingDirectory);
        return listKnowledgeBases(project.root());
    }

    /** The project a working directory belongs to, found without initialising anything. */
    Path projectRoot(Path workingDirectory) {
        return project(workingDirectory).root();
    }

    private ProjectState project(Path workingDirectory) {
        Path working = workingDirectory.toAbsolutePath().normalize();
        // An uninitialised checkout is one project at its top level, never one per sub-directory.
        Path root = store.findProjectRoot(working)
                .orElseGet(() -> ProjectAutoDetection.autoInitRoot(working).orElse(working));
        KompileProjectManifest manifest = null;
        try {
            manifest = store.load(root);
        } catch (Exception ignored) {
            // Read-only discovery can describe an uninitialized directory without mutating it.
        }
        return projectState(root, manifest);
    }

    private ProjectState ensureDirectoryProject(Path workingDirectory) {
        ProjectState existing = project(workingDirectory);
        Path root = existing.root();
        KompileProjectManifest manifest = existing.manifest();
        if (manifest == null) {
            String refusal = autoInitRefusal(existing);
            if (refusal != null) {
                throw new IllegalStateException(refusal);
            }
            KompileProjectInitRequest request = new KompileProjectInitRequest();
            String name = root.getFileName() != null ? root.getFileName().toString() : "project";
            request.setName(name);
            request.setIncludeStandardComponents(false);
            request.setTags(List.of("auto-detected", "code", "directory-project", "local-stdio"));
            request.getCodingProjects().add(ProjectAutoDetection.buildDirectoryCodingProject(root));
            manifest = store.init(root, request);
        } else {
            KompileCodingProject directoryProject = findDirectoryCodingProject(manifest, root);
            if (directoryProject == null) {
                manifest = store.registerCodingProject(
                        root, ProjectAutoDetection.buildDirectoryCodingProject(root));
            } else if (requiresDirectoryProjectMetadata(root, directoryProject)) {
                manifest = store.registerCodingProject(root, directoryProject);
            }
        }
        return projectState(root, manifest);
    }

    /** Why no project may be created for this uninitialised directory; null when one exists or may be created. */
    private static String autoInitRefusal(ProjectState project) {
        if (project.manifest() != null || ProjectAutoDetection.autoInitRoot(project.root()).isPresent()) {
            return null;
        }
        return "No kompile project covers " + project.root() + ", and none is created automatically in the home "
                + "directory, its parents, or a checkout that contains the home directory. Run `kompile project init` "
                + "in a project directory, or start the session in one.";
    }

    private ProjectState projectState(Path root, KompileProjectManifest manifest) {
        String fallback = root.getFileName() != null ? root.getFileName().toString() : "project";
        KompileCodingProject directoryProject = findDirectoryCodingProject(manifest, root);
        String id = directoryProject == null
                ? fallback
                : firstNonBlank(directoryProject.getCodeProjectId(), directoryProject.getId(), fallback);
        String name = manifest == null
                ? id : firstNonBlank(manifest.getName(),
                directoryProject == null ? null : directoryProject.getName(), id);
        return new ProjectState(root, manifest, id, name);
    }

    private KompileCodingProject findDirectoryCodingProject(
            KompileProjectManifest manifest, Path projectRoot) {
        if (manifest == null || manifest.getCodingProjects() == null) return null;
        for (KompileCodingProject candidate : manifest.getCodingProjects()) {
            if (candidate == null || candidate.getLifecycle() != null
                    && !"ACTIVE".equalsIgnoreCase(candidate.getLifecycle().name())) {
                continue;
            }
            String configuredRoot = firstNonBlank(candidate.getRootPath());
            if (configuredRoot == null) continue;
            try {
                Path candidateRoot = Path.of(configuredRoot);
                if (!candidateRoot.isAbsolute()) candidateRoot = projectRoot.resolve(candidateRoot);
                if (projectRoot.equals(candidateRoot.toAbsolutePath().normalize())) return candidate;
            } catch (Exception ignored) {
                // Invalid external registrations do not replace the current directory identity.
            }
        }
        return null;
    }

    private boolean requiresDirectoryProjectMetadata(Path root, KompileCodingProject project) {
        if (firstNonBlank(project.getContextPath()) == null
                || firstNonBlank(project.getAgentsMdPath()) == null
                || firstNonBlank(project.getChatsPath()) == null
                || firstNonBlank(project.getMetadataPath()) == null
                || firstNonBlank(project.getIndexPath()) == null) {
            return true;
        }
        try {
            Path metadata = Path.of(project.getMetadataPath());
            if (!metadata.isAbsolute()) metadata = root.resolve(metadata);
            metadata = metadata.toAbsolutePath().normalize();
            return !metadata.startsWith(root)
                    || !Files.isRegularFile(metadata.resolve("project.json"))
                    || !Files.isRegularFile(metadata.resolve("index-plan.json"));
        } catch (Exception ignored) {
            return true;
        }
    }

    String defaultKnowledgeBaseId(Path workingDirectory) {
        ProjectState project = project(workingDirectory);
        return knowledgeBase(null, project).id();
    }

    ToolResult ensureFolderKnowledgeBase(ToolContext context) {
        ProjectState project;
        try {
            project = ensureDirectoryProject(context.getWorkingDirectory());
        } catch (RuntimeException unavailable) {
            return ToolResult.error(message(unavailable));
        }
        String id = knowledgeBase(null, project).id();
        Path graph = project.root().resolve("data/crawls").resolve(id)
                .resolve(LocalProjectGraphBackend.GRAPH_FILE);
        if (Files.isRegularFile(graph)) {
            return ToolResult.success("knowledge_bootstrap",
                    "Using folder knowledge base " + id + ".",
                    Map.of("backend", "project-local", "knowledgeBase", id,
                            "projectRoot", project.root().toString(),
                            "graphPath", graph.toString(), "bootstrapped", false));
        }
        ObjectNode bootstrapRequest = mapper.createObjectNode().put("async", false);
        return crawlDocuments(bootstrapRequest, context);
    }

    private KnowledgeBaseRef knowledgeBase(JsonNode selected, ProjectState project) {
        if (selected != null && !selected.isNull() && !selected.isObject()) {
            return new KnowledgeBaseRef(null, null, null, "knowledgeBase must be an object.");
        }
        if (selected != null && selected.isObject()) {
            boolean hasId = selected.hasNonNull("id");
            String name = text(selected, "name");
            boolean hasName = name != null;
            if (hasId == hasName) {
                return new KnowledgeBaseRef(null, null, null,
                        "knowledgeBase must provide exactly one of id or name.");
            }
            if (hasName) {
                return new KnowledgeBaseRef(slug(name), name, null, null);
            }
            long id = selected.path("id").asLong(-1);
            if (id < 0) {
                return new KnowledgeBaseRef(null, null, null,
                        "knowledgeBase.id must be a non-negative integer.");
            }
            return new KnowledgeBaseRef("kb-" + id, "Knowledge base " + id, id, null);
        }
        String id = slug(firstNonBlank(project.id(), project.name(), "project")) + "-knowledge";
        return new KnowledgeBaseRef(id, project.name() + " knowledge", null, null);
    }

    private ObjectNode readSummary(Path root, String id) throws IOException {
        Path summary = root.resolve("data/crawls").resolve(slug(id))
                .resolve("crawl-result.json").normalize();
        if (!summary.startsWith(root) || !Files.isRegularFile(summary)) {
            return mapper.createObjectNode();
        }
        return readJson(summary);
    }

    private ObjectNode readJson(Path path) throws IOException {
        JsonNode value = mapper.readTree(path.toFile());
        return value != null && value.isObject()
                ? (ObjectNode) value : mapper.createObjectNode();
    }

    private void persistProjectGraphProfile(
            ProjectState project,
            KompileProjectCrawlProfile profile,
            KnowledgeBaseRef knowledgeBase,
            List<SelectedCodeProject> codeProjects,
            LocalProjectGraphBackend.GraphUpdate graphUpdate) throws IOException {
        if (project.manifest() == null) {
            return;
        }
        Map<String, String> metadata = new LinkedHashMap<>();
        if (profile.getMetadata() != null) {
            metadata.putAll(profile.getMetadata());
        }
        metadata.put("graphPath", project.root().relativize(graphUpdate.graphPath()).toString());
        metadata.put("graphEntityCount", Integer.toString(graphUpdate.entities()));
        metadata.put("graphRelationCount", Integer.toString(graphUpdate.relations()));
        metadata.put("entityResolutionMergedCount",
                Integer.toString(graphUpdate.entitiesMerged()));
        metadata.put("entityResolutionTypeCorrectionCount",
                Integer.toString(graphUpdate.entityTypesCorrected()));
        metadata.put("entityResolutionIdentifierLinkCount",
                Integer.toString(graphUpdate.identifierLinksCreated()));
        metadata.put("embeddingVectorCount", Integer.toString(graphUpdate.embeddingVectors()));
        metadata.put("reasoningLearningEnabled",
                Boolean.toString(graphUpdate.reasoningLearningEnabled()));
        metadata.put("folPslLearned", Boolean.toString(graphUpdate.folPslLearned()));
        metadata.put("mebnLearned", Boolean.toString(graphUpdate.mebnLearned()));
        metadata.put("reasoningModelsTrained",
                Integer.toString(graphUpdate.reasoningModelsTrained()));
        if (knowledgeBase.factSheetId() != null) {
            metadata.put("factSheetId", Long.toString(knowledgeBase.factSheetId()));
        }
        profile.setMetadata(metadata);

        List<KompileProjectCrawlProfile> profiles = new ArrayList<>();
        if (project.manifest().getCrawlProfiles() != null) {
            profiles.addAll(project.manifest().getCrawlProfiles());
        }
        profiles.removeIf(candidate -> profile.getId().equals(candidate.getId()));
        profiles.add(profile);
        project.manifest().setCrawlProfiles(profiles);

        if (knowledgeBase.factSheetId() != null) {
            for (SelectedCodeProject selected : codeProjects) {
                if (selected.definition() != null) {
                    selected.definition().setFactSheetId(knowledgeBase.factSheetId());
                }
            }
        }
        store.save(project.root(), project.manifest());
    }

    private void persistRequest(Path outputDirectory, JsonNode params,
                                ProjectState project, KnowledgeBaseRef knowledgeBase) throws IOException {
        ObjectNode request = mapper.createObjectNode();
        request.put("backend", "project-local");
        request.put("distributed", false);
        request.put("executedAt", Instant.now().toString());
        request.put("projectRoot", project.root().toString());
        request.put("knowledgeBase", knowledgeBase.id());
        if (knowledgeBase.factSheetId() != null) {
            request.put("factSheetId", knowledgeBase.factSheetId());
        }
        request.set("request", LocalCrawlJobStore.redact(params));
        mapper.writerWithDefaultPrettyPrinter()
                .writeValue(outputDirectory.resolve("mcp-request.json").toFile(), request);
    }

    /** Deterministic per-source materialization directory (no content written here). */
    private Path materializeExternalSourceDirectory(
            JsonNode document,
            String sourceType,
            String locator,
            ProjectState project,
            KnowledgeBaseRef knowledgeBase,
            boolean temporary) throws Exception {
        if (temporary) {
            return SessionTmpPaths.createTempDirectory("kompile-local-source-");
        }
        Map<String, Object> scope = document.path("properties").isObject()
                ? mapper.convertValue(document.path("properties"),
                new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {}) : Map.of();
        String identity = LocalExternalSourceLoaderRegistry.identityKey(sourceType, locator, scope);
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(identity.getBytes(StandardCharsets.UTF_8))).substring(0, 24);
        return project.root().resolve("data/knowledge-sources")
                .resolve(knowledgeBase.id()).resolve("external")
                .resolve(sourceType.toLowerCase(Locale.ROOT) + "-" + digest).normalize();
    }

    private Path materializeExternalSource(
            JsonNode document,
            String sourceType,
            String locator,
            ProjectState project,
            KnowledgeBaseRef knowledgeBase,
            boolean temporary) throws Exception {
        Path directory = materializeExternalSourceDirectory(
                document, sourceType, locator, project, knowledgeBase, temporary);
        Map<String, Object> properties = document.path("properties").isObject()
                ? mapper.convertValue(document.path("properties"),
                new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {})
                : Map.of();
        int maxDocuments = document.path("maxDocuments").asInt(0);
        LocalExternalSourceLoaderRegistry.materialize(
                sourceType, locator, properties, directory, maxDocuments, mapper);
        return directory;
    }

    static void deleteRecursively(Path path) throws IOException {
        if (path == null || !Files.exists(path)) return;
        if (Files.isDirectory(path)) {
            try (Stream<Path> walk = Files.walk(path)) {
                for (Path candidate : walk.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(candidate);
                }
            }
        } else {
            Files.deleteIfExists(path);
        }
    }

    private ObjectNode dryRunSummary(Path projectRoot,
                                     KompileProjectCrawlProfile profile,
                                     ProjectCrawlCommand.LocalCrawlExecution execution,
                                     ObjectNode executionRequest,
                                     List<String> warnings,
                                     int explicitDocuments,
                                     boolean isolatedExplicitPreview) throws IOException {
        ObjectNode result = mapper.createObjectNode();
        result.put("profileId", profile.getId());
        result.put("name", profile.getName());
        result.put("status", "DRY_RUN");
        result.put("persistentWrites", false);
        result.put("isolatedExplicitPreview", isolatedExplicitPreview);
        result.put("requestedDocumentCount", explicitDocuments);
        result.set("sources", mapper.valueToTree(profile.getSources()));
        result.set("effectiveDocuments", LocalCrawlJobStore.redact(executionRequest.path("documents")));
        result.set("resolvedDocuments",
                resolvedDryRunDocuments(projectRoot, profile, executionRequest));
        result.put("collection", profile.getCollection());
        result.put("outputPath", execution.outputDirectory().toString());
        result.put("markdownPath", execution.markdownDirectory().toString());
        result.set("warnings", mapper.valueToTree(warnings));

        ObjectNode pipelineResolution = result.putObject("pipelineResolution");
        copyIfPresent(executionRequest, pipelineResolution, "defaultPipelineId");
        copyIfPresent(executionRequest, pipelineResolution, "pipelines");
        copyIfPresent(executionRequest, pipelineResolution, "pipelineRegistry");
        copyIfPresent(executionRequest, pipelineResolution, "processingRoute");
        copyIfPresent(executionRequest, pipelineResolution, "modelRuntime");
        copyIfPresent(executionRequest, pipelineResolution, "modelId");
        copyIfPresent(executionRequest, pipelineResolution, "vlmModel");
        result.set("pipelineResolution", LocalCrawlJobStore.redact(pipelineResolution));
        result.set("graphExtractionResolution", mapper.valueToTree(
                graphBackend.preflightNativeChat(projectRoot, executionRequest)));

        ObjectNode wouldWrite = result.putObject("wouldWrite");
        wouldWrite.put("crawlArtifacts", false);
        wouldWrite.put("projectManifest", false);
        wouldWrite.put("modelManifest", false);
        wouldWrite.put("targetOutputPath", execution.outputDirectory().toString());
        wouldWrite.put("targetMarkdownPath", execution.markdownDirectory().toString());
        result.set("effectiveRequest", LocalCrawlJobStore.redact(executionRequest));
        return result;
    }

    private ArrayNode resolvedDryRunDocuments(
            Path projectRoot, KompileProjectCrawlProfile profile, ObjectNode request) {
        ArrayNode result = mapper.createArrayNode();
        JsonNode documents = request.path("documents");
        if (!documents.isArray()) return result;
        for (JsonNode document : documents) {
            ObjectNode preview = result.addObject();
            preview.set("document", LocalCrawlJobStore.redact(document));
            String configuredPath = text(document, "path");
            if (configuredPath == null) {
                preview.put("resolutionStatus", "UNAVAILABLE");
                preview.put("resolutionError", "Normalized document has no local path.");
                continue;
            }
            Path file = Path.of(configuredPath).toAbsolutePath().normalize();
            if (!Files.isRegularFile(file)) {
                preview.put("resolutionStatus", Files.isDirectory(file)
                        ? "DEFERRED_UNTIL_FILE_ENUMERATION" : "UNAVAILABLE");
                continue;
            }
            try {
                Path sourceRoot = file.getParent() == null ? projectRoot : file.getParent();
                LocalCrawlCapabilities.ResolvedPipeline pipeline =
                        LocalCrawlCapabilities.resolve(request, profile, sourceRoot, file);
                preview.put("resolutionStatus", "RESOLVED");
                preview.set("resolvedPipeline", LocalCrawlJobStore.redact(mapper.valueToTree(pipeline)));
                preview.put("routeDecision", pipeline.pipelineId());
                preview.put("loader", pipeline.loaderName());
                    preview.put("chunker", pipeline.chunkerName());

                String processorType = String.valueOf(
                        pipeline.processor().getOrDefault("type", ""));
                if (ChatModelPipelineRunner.PROCESSOR_TYPE.equalsIgnoreCase(processorType)) {
                    preview.set("modelResolution", mapper.valueToTree(
                            ChatModelPipelineRunner.previewSelection(projectRoot, pipeline, file)));
                } else {
                    Object inline = pipeline.processor().get("pipelineDefinition");
                    UnifiedPipelineDefinition definition = inline == null ? null
                            : mapper.convertValue(inline, UnifiedPipelineDefinition.class);
                    LocalModelPipelineRunner.ResolvedModelContext models =
                            LocalModelPipelineRunner.resolveBoundModels(
                                    projectRoot, pipeline, definition, false);
                    ObjectNode modelResolution = preview.putObject("modelResolution");
                    modelResolution.put("status", "RESOLVED");
                    modelResolution.set("bindings", mapper.valueToTree(models.bindings()));
                    modelResolution.set("resolvedModels", mapper.valueToTree(models.resolvedModels()));
                }
            } catch (Exception failure) {
                String error = firstNonBlank(failure.getMessage(), failure.getClass().getName());
                if (!preview.has("resolutionStatus")) {
                    preview.put("resolutionStatus", "UNAVAILABLE");
                    preview.put("resolutionError", error);
                } else {
                    ObjectNode modelResolution = preview.putObject("modelResolution");
                    modelResolution.put("status", "UNAVAILABLE");
                    modelResolution.put("error", error);
                }
            }
        }
        return (ArrayNode) LocalCrawlJobStore.redact(result);
    }

    private static void copyIfPresent(ObjectNode source, ObjectNode target, String field) {
        JsonNode value = source.get(field);
        if (value != null && !value.isNull()) target.set(field, value.deepCopy());
    }

    private boolean matchesKnowledgeBase(JsonNode candidate, String selector) {
        String normalized = selector.trim().toLowerCase(Locale.ROOT);
        for (String field : List.of("id", "name", "collection")) {
            String value = text(candidate, field);
            if (value != null && value.toLowerCase(Locale.ROOT).equals(normalized)) {
                return true;
            }
        }
        String candidateId = candidate.path("id").asText();
        return slug(selector).equals(candidateId)
                || ("kb-" + normalized).equals(candidateId);
    }

    private String registerProjectPipelines(ObjectNode request, ProjectState project) {
        ArrayNode projectDefaults = projectPipelineDefaults(project);
        if (projectDefaults.isEmpty()) return null;
        JsonNode existing = request.get("pipelineRegistry");
        ObjectNode registry;
        if (existing == null || existing.isNull()) {
            registry = request.putObject("pipelineRegistry");
        } else if (existing.isObject()) {
            registry = (ObjectNode) existing;
        } else {
            return "pipelineRegistry must be an object.";
        }
        JsonNode defaultsValue = registry.get("defaults");
        ArrayNode defaults;
        if (defaultsValue == null || defaultsValue.isNull()) {
            defaults = registry.putArray("defaults");
        } else if (defaultsValue.isArray()) {
            defaults = (ArrayNode) defaultsValue;
        } else {
            return "pipelineRegistry.defaults must be an array.";
        }
        Set<String> ids = new LinkedHashSet<>();
        for (JsonNode definition : defaults) {
            String id = text(definition, "pipelineId");
            if (id != null) ids.add(id);
        }
        // Keep the project default even when a request pipeline uses the same id. The request
        // entry may then inherit that project-owned definition via registeredPipelineId.
        for (JsonNode definition : projectDefaults) {
            String id = text(definition, "pipelineId");
            if (id != null && ids.add(id)) defaults.add(definition.deepCopy());
        }
        return null;
    }

    ArrayNode projectPipelineDefaults(Path projectRoot) {
        return projectPipelineDefaults(project(projectRoot));
    }

    private ArrayNode projectPipelineDefaults(ProjectState project) {
        ArrayNode result = mapper.createArrayNode();
        if (project == null || project.manifest() == null || project.manifest().getPipelines() == null) {
            return result;
        }
        for (KompileProjectPipeline pipeline : project.manifest().getPipelines()) {
            if (pipeline == null || !pipeline.isActive()) continue;
            String id = firstNonBlank(pipeline.getPipelineId(), pipeline.getId());
            if (id == null) continue;
            ObjectNode registered = result.addObject();
            registered.put("pipelineId", id);
            registered.put("displayName", firstNonBlank(pipeline.getName(), id));
            String pipelineType = pipeline.getMetadata() == null ? null
                    : firstNonBlank(pipeline.getMetadata().get("pipelineType"),
                    pipeline.getMetadata().get("type"));
            String role = pipeline.getRole() == null ? "" : pipeline.getRole().toUpperCase(Locale.ROOT);
            if (pipelineType == null && (role.contains("VLM") || role.contains("OCR"))) {
                // Project manifests may reference the high-level compatibility JSON without copying
                // its pipelineType into metadata. Preserve the established crawl adapter contract.
                pipelineType = "VLM";
            }
            pipelineType = firstNonBlank(pipelineType, "CUSTOM");
            registered.put("pipelineType", pipelineType);
            boolean modelDocumentPipeline = "VLM".equalsIgnoreCase(pipelineType)
                    || "OCR".equalsIgnoreCase(pipelineType);
            registered.put("executionModel", "CHAT_MODEL".equalsIgnoreCase(pipelineType)
                    ? "mcp-host-chat-provider" : "unified-pipeline-runtime");
            registered.put("configurationSource", "kompile.project.json");
            registered.put("inheritanceContract",
                    "Use pipelines[].registeredPipelineId to inherit this definition; override model and "
                            + "model-backed options under pipelines[].modelId/modelBindings/options.");
            if (modelDocumentPipeline) {
                registered.put("supportedInputTypes", "application/pdf");
                registered.put("configurationHint",
                        "VLM/OCR callers should explicitly set modelId/modelBindings and options.outputFormat, "
                                + "maxResponseBytes, pdfRenderDpi, pageBatchSize, temperature, and doSample. Omit "
                                + "maxNewTokens for normal EOS/context generation and set it only as an explicit "
                                + "diagnostic limit; dryRun=true "
                                + "shows the effective per-document resolution.");
            }
            ObjectNode options = registered.putObject("options");
            options.put("projectRegistered", true);
            if (pipeline.getRole() != null) options.put("role", pipeline.getRole());
            if (pipeline.getVersion() != null) options.put("version", pipeline.getVersion());
            if (pipeline.getRegistryPath() != null) options.put("registryPath", pipeline.getRegistryPath());
            if (pipeline.getModelRefs() != null && !pipeline.getModelRefs().isEmpty()) {
                ArrayNode refs = options.putArray("modelRefs");
                pipeline.getModelRefs().forEach(refs::add);
            }
            if (pipeline.getMetadata() != null) {
                pipeline.getMetadata().forEach(options::put);
                copyMetadataField(pipeline, registered, "loaderName");
                copyMetadataField(pipeline, registered, "chunkerName");
            }
            ObjectNode processor;
            if ("CHAT_MODEL".equalsIgnoreCase(pipelineType)) {
                processor = registered.putObject("processor").put("type", "CHAT_MODEL");
                for (String field : List.of("provider", "modelId", "prompt", "systemPrompt", "outputFormat", "timeoutMinutes")) {
                    if (options.hasNonNull(field)) processor.set(field, options.get(field));
                }
                if (pipeline.getModelRefs() != null && pipeline.getModelRefs().size() == 1)
                    processor.putObject("modelBindings").put("default", pipeline.getModelRefs().get(0));
            } else if (modelDocumentPipeline) {
                processor = mapper.valueToTree(
                        LocalCrawlCapabilities.builtinModelProcessor(pipelineType));
                registered.set("processor", processor);
            } else {
                processor = registered.putObject("processor");
                processor.put("type", "UNIFIED_PIPELINE");
                if (firstNonBlank(pipeline.getDefinitionPath()) != null) {
                    processor.put("pipelineDefinitionPath", pipeline.getDefinitionPath());
                } else if (firstNonBlank(pipeline.getRegistryPath()) != null
                        && pipeline.getRegistryPath().endsWith(".json")) {
                    processor.put("pipelineDefinitionPath", pipeline.getRegistryPath());
                } else {
                    processor.put("pipelineDefinitionId", id);
                }
            }
            processor.put("registeredBy", "kompile.project.json");
        }
        return result;
    }

    private ArrayNode projectPipelineModelReadiness(
            ProjectState project, List<Map<String, Object>> models) {
        ArrayNode result = mapper.createArrayNode();
        if (project == null || project.manifest() == null
                || project.manifest().getPipelines() == null) {
            return result;
        }
        for (KompileProjectPipeline pipeline : project.manifest().getPipelines()) {
            if (pipeline == null || !pipeline.isActive()) continue;
            ObjectNode item = result.addObject();
            String pipelineId = firstNonBlank(pipeline.getPipelineId(), pipeline.getId());
            item.put("pipelineId", pipelineId == null ? "unknown" : pipelineId);
            ArrayNode bindings = item.putArray("models");
            ArrayNode errors = item.putArray("errors");
            String pipelineType = pipeline.getMetadata() == null ? null
                    : firstNonBlank(pipeline.getMetadata().get("pipelineType"),
                    pipeline.getMetadata().get("type"));
            String role = pipeline.getRole() == null ? "" : pipeline.getRole().toUpperCase(Locale.ROOT);
            if (pipelineType == null && (role.contains("VLM") || role.contains("OCR"))) {
                // Match projectPipelineDefaults: a manifest role may point at the high-level
                // compatibility config without duplicating pipelineType in metadata.
                pipelineType = "VLM";
            }
            item.put("pipelineType", firstNonBlank(pipelineType, "CUSTOM"));
            item.put("executionModel", "unified-pipeline-runtime");
            if ("CHAT_MODEL".equalsIgnoreCase(pipelineType)) {
                item.put("executionModel", "mcp-host-chat-provider");
                item.put("status", "NOT_PROBED");
                item.put("ready", false);
                item.put("note", "Native chat needs no local artifact. Use pipeline capabilities with provider/model and explicit probe to check readiness.");
                continue;
            }
            if ("VLM".equalsIgnoreCase(pipelineType) || "OCR".equalsIgnoreCase(pipelineType)) {
                item.put("supportedInputTypes", "application/pdf");
            }
            List<String> refs = pipeline.getModelRefs() == null
                    ? List.of() : pipeline.getModelRefs();
            for (String ref : refs) {
                Map<String, Object> model = models.stream()
                        .filter(candidate -> modelReferenceMatches(candidate, ref))
                        .findFirst().orElse(null);
                ObjectNode binding = bindings.addObject().put("reference", ref);
                if (model == null) {
                    binding.put("ready", false);
                    errors.add("Unknown project model: " + ref);
                    continue;
                }
                binding.put("modelId", firstNonBlank(
                        stringValue(model.get("modelId")), stringValue(model.get("id")), ref));
                binding.put("role", firstNonBlank(stringValue(model.get("role")), "default"));
                boolean ready = Boolean.TRUE.equals(model.get("ready"));
                binding.put("ready", ready);
                if (model.get("resolvedArtifact") != null) {
                    binding.put("resolvedArtifact", String.valueOf(model.get("resolvedArtifact")));
                }
                if (!ready) errors.add("Model artifact is not ready: " + ref);
            }
            item.put("modelCount", refs.size());
            item.put("ready", errors.isEmpty());
            String status = errors.isEmpty()
                    ? (refs.isEmpty() ? "UNBOUND" : "READY") : "NOT_READY";
            item.put("status", status);
        }
        return result;
    }

    private boolean modelReferenceMatches(Map<String, Object> model, String reference) {
        return reference != null && (reference.equals(stringValue(model.get("id")))
                || reference.equals(stringValue(model.get("modelId")))
                || reference.equals(stringValue(model.get("registryModelId"))));
    }

    private void copyMetadataField(KompileProjectPipeline pipeline, ObjectNode target, String field) {
        String value = pipeline.getMetadata().get(field);
        if (value != null && !value.isBlank()) target.put(field, value);
    }

    private ObjectNode localRequestShape() {
        ObjectNode shape = mapper.createObjectNode();
        shape.put("startTool", "crawl_documents");
        shape.put("documents", "documents=[{path|url, pipelineId?, loaderName?, chunkerName?, chunkSize?, chunkOverlap?, chunkerOptions?, includePatterns?, excludePatterns?}]");
        shape.put("pipelines", "pipelines=[{pipelineId(required),pipelineType,registeredPipelineId?,executorId?,loaderName?,chunkerName?,modelId?,vlmModel?,modelSetId?,modelBindings?,modelRefs?,options?,processor?,pipelineDefinition|pipelineDefinitionPath|pipelineDefinitionId?}]");
        shape.put("pipelineRegistry", "pipelineRegistry={models:[{id,modelId?,role?,source?,repository?,revision?,runtime?}], defaults:[ingest pipeline defaults with modelBindings?], definitions:[{pipelineId,pipelineSpec:{@class,...}}], executors:[{executorId,type:UNIFIED_PIPELINE,...}]} ; active project pipelines and modelRefs are registered automatically");
        shape.put("pipelineExecution", "Artifact-backed pipelines execute through pooled stdio runtimes; CHAT_MODEL text/document stages execute through isolated native chat calls in the MCP host");
        shape.put("runtimeConfig", "generic crawl/runtime tuning only; callers never configure executables or processes; use dryRun=true for validation without persistence");
        shape.put("modelRuntime", "modelRuntime={localPath?,servingExecutable?,servingJar?,javaExecutable?,heapSize?,timeoutMinutes?,environment?}; read-only execution over artifacts provisioned by model_runtime, with MCP-owned pooled encoder/serving children and no staging fallback");
        shape.put("routing", "document.pipelineId > routeRules > defaultPipelineId > automatic file routing");
        shape.put("codeProjects", "omit to use and auto-configure the current directory code project; codeProjects=[id|name|*] is an explicit opt-in for additional manifest registrations");
        shape.put("knowledgeBase", "knowledgeBase={name:<string>} or {id:<number>}; repeated calls add sources");
        shape.put("externalSources",
                "documents=[{sourceType:GDRIVE|ONEDRIVE|GMAIL|SLACK|...}] run managed connectors in-process. "
                        + "File-backed types GDRIVE and ONEDRIVE DOWNLOAD ORIGINAL FILES into "
                        + "data/knowledge-sources/<kb>/external/ and then process each file through its "
                        + "content-type pipeline (pdf text or pipelineId=vlm-ocr-pdf for scanned PDFs, "
                        + "excel for xlsx, ...). Identify them with properties.fileIds/itemIds, a single "
                        + "properties.folderId, or pathOrUrl; cap with properties.maxFiles. Credentials "
                        + "come from a connected account automatically (connect with `kompile auth login "
                        + "<provider>`); Slack/Discord/email can instead reference a stored channel "
                        + "connection with properties.fromChannelConnection. Never ask the user to paste "
                        + "tokens or passwords into chat. Text connectors (GMAIL, SLACK, NOTION, REDDIT, "
                        + "...) materialize text directly and accept provider-native query properties "
                        + "(e.g. GMAIL gmailQuery).");
        shape.put("execution", "asynchronous MCP-host job by default: start returns jobId; the worker may report WAITING_FOR_CAPACITY according to subprocess_watchdog admission config; poll crawl_control operation=status and respect pollAfterMs=1000; call crawl_result at terminal=true; async=false or waitForCompletion=true enables blocking compatibility");
        shape.put("progress", "crawl_control status reports stage, stageDetail, progressPercent, stageUpdatedAt, and request-scoped pipelineProgress including currentPage/totalPages when available");
        shape.put("graph", "portable incremental snapshot at data/crawls/<knowledge-base>/graph.kgraph");
        shape.put("graphExtraction", "graphExtraction={llmProvider:chat[:provider],modelName?} selects host-native text chat; bare codex/claude aliases remain CLI_AGENT. Alternatively processingRoute={fallbackEnabled:false,backends:[{id,type:CHAT_MODEL,provider?,modelName?,capabilities:[llm]}]}; no request credentials/endpoints, embeddings, VLM or tool-choice claims.");
        shape.put("embeddingTraining", "embeddingTraining={enabled?,algorithm:TRANSE|ROTATE,embeddingDim?,epochs?}");
        shape.put("reasoningLearning", "reasoningLearning={enabled?,pslSteps?,mebnEpochs?,consensusRounds?,consensusWeight?,maxRelationTypes?}; FOL/PSL/MEBN artifacts are stored in graph.kgraph");
        shape.put("retrieval", "knowledge_search query=... knowledgeBase=<name-or-id>");
        shape.put("reasoning", "graph_reasoning_query, graph_reason, and ask_graph_mebn query the folder .kgraph directly when no manager URL is configured");
        shape.put("portability", "graph_export and graph_import read/write .kgraph locally");
        shape.put("memory", "memory and semantic_memory remain available in the same stdio MCP session");
        return shape;
    }

    private void reportStage(JsonNode params, String stage, String detail, int progressPercent) {
        String jobId = text(params, "_asyncJobId");
        if (jobId != null) {
            LocalCrawlJobRegistry.updateStage(jobId, stage, detail, progressPercent);
        }
    }

    private void reportPipelineProgress(JsonNode params,
                                        Path file,
                                        LocalCrawlCapabilities.ResolvedPipeline pipeline,
                                        Map<String, Object> progress) {
        String jobId = text(params, "_asyncJobId");
        if (jobId == null || progress == null || progress.isEmpty()) return;
        Map<String, Object> snapshot = new LinkedHashMap<>(progress);
        snapshot.put("pipelineId", pipeline.pipelineId());
        snapshot.put("document", file.toAbsolutePath().normalize().toString());
        String phase = String.valueOf(snapshot.getOrDefault("phase", "VLM_EXTRACTION"));
        Object rawPercent = snapshot.containsKey("progressPercent")
                ? snapshot.get("progressPercent") : snapshot.get("percent");
        int pipelinePercent = rawPercent instanceof Number number ? number.intValue() : 0;
        int crawlPercent = 30 + Math.round(Math.max(0, Math.min(100, pipelinePercent)) * 29 / 100.0f);
        String detail = String.valueOf(snapshot.getOrDefault("message",
                snapshot.getOrDefault("currentStep", "Running model-backed document pipeline")));
        LocalCrawlJobRegistry.updatePipelineProgress(
                jobId, phase, detail, crawlPercent, snapshot);
    }

    private void sourceType(ArrayNode target, String type, boolean available, String useWhen) {
        target.addObject().put("type", type).put("available", available).put("useWhen", useWhen);
    }

    private void localPipeline(ArrayNode target, String id, boolean available, String useWhen) {
        target.addObject().put("id", id).put("available", available).put("useWhen", useWhen);
    }

    private Path materializeRemoteSource(String rawUrl,
                                         String label,
                                         ProjectState project,
                                         KnowledgeBaseRef knowledgeBase,
                                         boolean temporary) throws Exception {
        URI uri = URI.create(rawUrl);
        RemoteFetchGuard.FetchResult fetched = RemoteFetchGuard.fetch(uri, target -> HttpRequest.newBuilder(target)
                .timeout(Duration.ofSeconds(60))
                .header("Accept", "text/html,application/xhtml+xml,application/pdf,text/plain,text/markdown,application/json,*/*;q=0.5")
                .header("User-Agent", "Kompile-MCP/0.1")
                .GET()
                .build(), allowPrivateNetworkUrls(project));
        HttpResponse<InputStream> response = fetched.response();
        URI finalUri = fetched.uri();
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            response.body().close();
            throw new IOException("URL crawl returned HTTP " + response.statusCode() + " for " + rawUrl);
        }
        long declaredLength = response.headers().firstValueAsLong("Content-Length").orElse(-1L);
        if (declaredLength > MAX_REMOTE_SOURCE_BYTES) {
            response.body().close();
            throw new IOException("URL crawl source exceeds the 25 MiB in-process limit: " + rawUrl);
        }

        byte[] content;
        try (InputStream input = response.body()) {
            content = input.readNBytes(MAX_REMOTE_SOURCE_BYTES + 1);
        }
        if (content.length > MAX_REMOTE_SOURCE_BYTES) {
            throw new IOException("URL crawl source exceeds the 25 MiB in-process limit: " + rawUrl);
        }
        if (content.length == 0) {
            throw new IOException("URL crawl returned an empty response: " + rawUrl);
        }

        String suffix = remoteSuffix(finalUri, response.headers().firstValue("Content-Type").orElse(""));
        Path destination;
        if (temporary) {
            destination = SessionTmpPaths.createTempFile("kompile-url-crawl-", suffix);
        } else {
            Path sourceDirectory = project.root().resolve("data/knowledge-sources")
                    .resolve(knowledgeBase.id()).normalize();
            if (!sourceDirectory.startsWith(project.root())) {
                throw new IOException("Remote knowledge source escapes the project root.");
            }
            Files.createDirectories(sourceDirectory);
            String stem = slug(firstNonBlank(label, uri.getHost(), "remote-source"));
            if (stem.length() > 80) {
                stem = stem.substring(0, 80);
            }
            destination = sourceDirectory.resolve(stem + "-"
                    + Integer.toUnsignedString(rawUrl.hashCode(), 16) + suffix);
        }
        Files.write(destination, content);
        return destination.toAbsolutePath().normalize();
    }

    /**
     * Content-Type decides the staged file suffix; the URL path extension is only a fallback
     * for a missing or generic Content-Type (octet-stream), or to keep a known text/code
     * extension when the server merely says {@code text/plain}. This avoids mis-suffixing pages
     * such as {@code .../wiki/Node.js} (served as {@code text/html}) with {@code .js}.
     */
    static String remoteSuffix(URI uri, String contentType) {
        String normalized = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT).trim();
        int semicolon = normalized.indexOf(';');
        if (semicolon >= 0) {
            normalized = normalized.substring(0, semicolon).trim();
        }
        if (normalized.isBlank() || normalized.equals("application/octet-stream")
                || normalized.equals("binary/octet-stream")) {
            String urlExtension = urlExtension(uri);
            return urlExtension != null ? urlExtension : ".bin";
        }
        String mapped = CONTENT_TYPE_SUFFIXES.get(normalized);
        if (mapped != null) {
            return mapped;
        }
        if (normalized.equals("text/plain")) {
            String urlExtension = urlExtension(uri);
            return urlExtension != null && TEXT_LIKE_URL_EXTENSIONS.contains(urlExtension)
                    ? urlExtension : ".txt";
        }
        if (normalized.startsWith("text/")) {
            return ".txt";
        }
        if (normalized.startsWith("image/")) {
            String subtype = normalized.substring("image/".length())
                    .replace("svg+xml", "svg").replace("jpeg", "jpg");
            return subtype.matches("[a-z0-9]{1,8}") ? "." + subtype : ".bin";
        }
        return ".bin";
    }

    private static String urlExtension(URI uri) {
        String path = uri.getPath();
        if (path == null) {
            return null;
        }
        int slash = path.lastIndexOf('/');
        String name = slash >= 0 ? path.substring(slash + 1) : path;
        int dot = name.lastIndexOf('.');
        if (dot < 0) {
            return null;
        }
        String suffix = name.substring(dot).toLowerCase(Locale.ROOT);
        return suffix.matches("\\.[a-z0-9]{1,8}") ? suffix : null;
    }

    private boolean dryRun(JsonNode params) {
        return params.path("dryRun").asBoolean(false);
    }

    /**
     * Reads the project's opt-in for private-network URL fetches
     * ({@code crawl.allowPrivateNetworkUrls} in {@code kompile.project.json} metadata). Defaults
     * to false: SSRF protection is opt-in only via project configuration, never a request
     * parameter, so an LLM or crawled page can never self-authorize internal-network access.
     */
    private static boolean allowPrivateNetworkUrls(ProjectState project) {
        if (project == null || project.manifest() == null) {
            return false;
        }
        Map<String, String> metadata = project.manifest().getMetadata();
        return metadata != null && Boolean.parseBoolean(metadata.get("crawl.allowPrivateNetworkUrls"));
    }

    private boolean matches(String requested, String candidate) {
        return "all".equals(requested) || candidate.equals(requested);
    }

    private void copy(JsonNode source, ObjectNode target, String field) {
        if (source.has(field) && !source.get(field).isNull()) {
            target.set(field, source.get(field).deepCopy());
        }
    }

    private List<String> strings(JsonNode value) {
        List<String> result = new ArrayList<>();
        if (value != null && value.isArray()) {
            for (JsonNode item : value) {
                if (item.isTextual() && !item.asText().isBlank()) {
                    result.add(item.asText().trim());
                }
            }
        } else if (value != null && value.isTextual()) {
            result.addAll(csv(value.asText()));
        }
        return result;
    }

    private List<String> csv(String value) {
        List<String> result = new ArrayList<>();
        if (value == null || value.isBlank()) {
            return result;
        }
        for (String item : value.split(",")) {
            if (!item.isBlank()) {
                result.add(item.trim());
            }
        }
        return result;
    }

    private String stripLocalPrefix(String value) {
        return value != null && value.startsWith("local:") ? value.substring(6) : value;
    }

    private String slug(String value) {
        String result = firstNonBlank(value, "knowledge")
                .toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9._-]+", "-")
                .replaceAll("^-+|-+$", "");
        return result.isBlank() ? "knowledge" : result;
    }

    private String text(JsonNode node, String field) {
        if (node == null || !node.isObject() || !node.hasNonNull(field)) {
            return null;
        }
        String value = node.path(field).asText("").trim();
        return value.isBlank() ? null : value;
    }

    /**
     * Converts a JSON properties node into the plain map
     * {@link LocalExternalSourceLoaderRegistry#identityWithoutLocator} expects. Shared by the
     * local ({@link #crawlDocuments}) and remote-delegating ({@link CrawlDocumentsTool}) document
     * validation call sites so the conversion isn't duplicated inline in both.
     */
    static Map<String, Object> propertiesMap(JsonNode properties, ObjectMapper mapper) {
        return properties != null && properties.isObject()
                ? mapper.convertValue(properties,
                        new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {})
                : Map.of();
    }

    private String stringValue(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private String firstNonBlank(String... values) {
        if (values != null) {
            for (String value : values) {
                if (value != null && !value.isBlank()) {
                    return value;
                }
            }
        }
        return null;
    }

    private String message(Exception exception) {
        String message = exception.getMessage();
        return message == null || message.isBlank()
                ? exception.getClass().getSimpleName() : message;
    }

    private record ProjectState(Path root, KompileProjectManifest manifest, String id, String name) {
    }

    private record KnowledgeBaseRef(String id, String name, Long factSheetId, String error) {
    }

    private record SelectedCodeProject(Path root,
                                       List<String> aliases,
                                       List<String> includePatterns,
                                       List<String> excludePatterns,
                                       String name,
                                       String codeProjectId,
                                       Long factSheetId,
                                       KompileCodingProject definition) {
    }

    private record CodeProjectSelection(List<SelectedCodeProject> projects, String error) {
    }

}
