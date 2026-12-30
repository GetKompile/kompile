/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.main.sources;

import ai.kompile.cli.common.auth.ManagedCredential;
import ai.kompile.cli.common.http.KompileHttpClient;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.auth.source.ErpConnectionCredentials;
import ai.kompile.cli.main.auth.source.LocalChannelCredentialBridge;
import ai.kompile.cli.main.auth.source.ObsidianVaultRegistry;
import ai.kompile.cli.main.auth.source.SourceCredentialResolver;
import ai.kompile.cli.main.project.LocalExternalSourceLoaderRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * First-class read-only {@link HarnessSource} bridging Kompile's workspace &amp; knowledge
 * integrations ({@code obsidian} local or Local REST API, {@code reddit}, {@code notion},
 * {@code slack}, {@code discord}, {@code jira}, {@code confluence}, {@code gmail},
 * {@code gdocs}, {@code gdrive}, {@code google-workspace}, {@code onedrive},
 * {@code email}/{@code imap}/{@code pop3}, and named ERP connections) into the unified
 * {@code kompile sources} / Web Harness {@code /#/sources} browse, search, read, health,
 * and pull APIs.
 *
 * <p>Target references use {@code <provider>} or {@code <provider>:<locator>}, for example:
 * {@code obsidian:work}, {@code obsidian:/path/to/vault}, {@code reddit:r/LocalLLaMA},
 * {@code notion} (workspace discovery), {@code notion:<page-or-db-id>},
 * {@code discord:<guildId>[/<channelIds>]}, {@code jira:https://site.atlassian.net|<PROJ>},
 * {@code confluence:https://site.atlassian.net/wiki|<SPACE>}, {@code gmail:label:inbox},
 * {@code gdrive:folder:<id>}, {@code email:user@imap.example.com}, {@code erp:odoo:prod}.
 * Credentials are never stored in {@code sources.json} — they are resolved at runtime from
 * {@code <kompile-home>/auth.json} via {@link SourceCredentialResolver}.</p>
 */
public final class IntegrationHarnessSource implements HarnessSource {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final int MAX_LIST_FILES = 500;
    private static final int MAX_REST_NOTES = 200;
    private static final long MAX_FILE_BYTES = 262_144L;
    private static final int DEFAULT_MATERIALIZE_LIMIT = 50;
    private static final Duration CACHE_TTL = Duration.ofMinutes(15);

    private static final Pattern CONFLUENCE_SPACE_PATH = Pattern.compile("/spaces/([^/?#]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern JIRA_PROJECT_KEY = Pattern.compile("[A-Za-z][A-Za-z0-9_]{0,15}");

    private static final Set<String> EXCLUDED_DIRS = Set.of(
            ".obsidian", ".trash", ".git", ".hg", ".svn", "node_modules", ".DS_Store", "attachments");

    private static final Set<String> SUPPORTED_PROVIDERS = Set.of(
            "obsidian", "reddit", "notion", "slack", "slack-history",
            "discord", "discord-history", "jira", "confluence",
            "gmail", "gdocs", "gdrive", "google-workspace", "onedrive",
            "email", "imap", "pop3", "erp",
            "sap-netweaver", "odata", "dynamics365", "netsuite", "odoo",
            "salesforce", "oracle-fusion", "oracle-ebs", "jd-edwards",
            "infor-mongoose", "acumatica");

    @FunctionalInterface
    public interface Materializer {
        void materialize(String sourceType, String locator, Map<String, Object> properties,
                         Path targetDir, int maxDocuments) throws Exception;
    }

    public record ParsedRef(String provider, String locator) { }

    public record MaterializeRequest(String sourceType, String locator, Map<String, Object> properties) { }

    private final String id;
    private final String provider;
    private final String locator;
    private final Path kompileHome;
    private final Path workDir;
    private final CredentialStore credentialStore;
    private final ObsidianVaultRegistry obsidianVaults;
    private final Materializer materializer;
    private final boolean readable;

    public IntegrationHarnessSource(String id, String rawRef, Path kompileHome, Path workDir, boolean readable) {
        this(id, rawRef, kompileHome, workDir, readable, null);
    }

    public IntegrationHarnessSource(
            String id,
            String rawRef,
            Path kompileHome,
            Path workDir,
            boolean readable,
            Materializer customMaterializer) {
        ParsedRef parsed = parseRef(rawRef);
        this.id = id;
        this.provider = parsed.provider();
        this.locator = parsed.locator();
        this.kompileHome = kompileHome.toAbsolutePath().normalize();
        this.workDir = (workDir == null ? Path.of(System.getProperty("user.dir", ".")) : workDir)
                .toAbsolutePath().normalize();
        this.credentialStore = new CredentialStore(this.kompileHome.resolve(CredentialStore.AUTH_FILE));
        this.obsidianVaults = new ObsidianVaultRegistry(
                this.kompileHome.resolve("config").resolve(ObsidianVaultRegistry.CONFIG_FILE),
                this.credentialStore);
        this.readable = readable;
        this.materializer = customMaterializer != null ? customMaterializer : defaultMaterializer(this.credentialStore);
    }

    public static boolean isSupportedProvider(String raw) {
        String norm = normalizeProvider(raw);
        return !norm.isEmpty() && SUPPORTED_PROVIDERS.contains(norm);
    }

    public static String normalizeProvider(String raw) {
        if (raw == null) return "";
        String s = raw.trim().toLowerCase(Locale.ROOT).replace('_', '-');
        return switch (s) {
            case "obsidian-vault" -> "obsidian";
            case "google" -> "google-workspace";
            case "microsoft" -> "onedrive";
            case "atlassian" -> "confluence";
            case "google-docs" -> "gdocs";
            case "google-drive" -> "gdrive";
            default -> s;
        };
    }

    public static ParsedRef parseRef(String rawRef) {
        if (rawRef == null || rawRef.isBlank()) {
            throw new IllegalArgumentException(
                    "Integration source requires ref=<provider> or ref=<provider>:<locator> "
                            + "(e.g. obsidian:work, reddit:r/LocalLLaMA, notion, discord:<guildId>, erp:odoo:prod)");
        }
        String trimmed = rawRef.trim();
        int colon = trimmed.indexOf(':');
        String rawProvider;
        String rawLocator;
        if (colon < 0) {
            rawProvider = trimmed;
            rawLocator = "";
        } else {
            rawProvider = trimmed.substring(0, colon).trim();
            rawLocator = trimmed.substring(colon + 1).trim();
        }
        String normProvider = normalizeProvider(rawProvider);
        if (!SUPPORTED_PROVIDERS.contains(normProvider)) {
            throw new IllegalArgumentException("Unsupported integration provider: '" + rawProvider
                    + "' (expected one of: obsidian, reddit, notion, slack, discord, jira, confluence, "
                    + "gmail, gdocs, gdrive, google-workspace, onedrive, email, erp)");
        }
        if ("erp".equals(normProvider) && !rawLocator.isEmpty()) {
            int subColon = rawLocator.indexOf(':');
            if (subColon > 0) {
                String erpType = normalizeProvider(rawLocator.substring(0, subColon));
                String connName = rawLocator.substring(subColon + 1).trim();
                if (SUPPORTED_PROVIDERS.contains(erpType) && ErpConnectionCredentials.isErp(toLoaderSourceType(erpType))) {
                    return new ParsedRef(erpType, connName);
                }
            }
        }
        return new ParsedRef(normProvider, rawLocator);
    }

    public String provider() {
        return provider;
    }

    public String locator() {
        return locator;
    }

    @Override
    public String id() {
        return id;
    }

    @Override
    public String type() {
        return HarnessSourceConfig.TYPE_INTEGRATION;
    }

    @Override
    public Set<HarnessComponent> supportedComponents() {
        return EnumSet.of(HarnessComponent.MEMORIES);
    }

    @Override
    public boolean isReadable() {
        return readable;
    }

    @Override
    public boolean isWritable() {
        return false;
    }

    @Override
    public List<SourceItem> list(HarnessComponent component, String prefix) throws IOException {
        requireReadable(component);
        String cleanPrefix = normalizePrefix(prefix);
        List<IndexedNote> notes = collectNotes(true);
        List<SourceItem> out = new ArrayList<>();
        for (IndexedNote note : notes) {
            if (!cleanPrefix.isEmpty() && !note.relPath().startsWith(cleanPrefix)) {
                continue;
            }
            out.add(new SourceItem(
                    id,
                    type(),
                    HarnessComponent.MEMORIES,
                    note.relPath(),
                    note.size(),
                    note.modifiedAt(),
                    null,
                    provider));
        }
        return out;
    }

    @Override
    public List<SourceHit> search(String query, Set<HarnessComponent> components, int limit) throws IOException {
        if (!readable || query == null || query.isBlank()) {
            return List.of();
        }
        if (components != null && !components.isEmpty() && !components.contains(HarnessComponent.MEMORIES)) {
            return List.of();
        }
        int cap = Math.max(1, Math.min(limit <= 0 ? 30 : limit, 200));
        List<String> terms = SourceTextSupport.tokenizeQuery(query);
        if (terms.isEmpty()) {
            return List.of();
        }
        List<IndexedNote> notes = collectNotes(true);
        List<SourceHit> hits = new ArrayList<>();
        for (IndexedNote note : notes) {
            if (note.size() > MAX_FILE_BYTES) continue;
            String content;
            try {
                content = Files.readString(note.file(), StandardCharsets.UTF_8);
            } catch (IOException ignored) {
                continue;
            }
            SourceTextSupport.Match m = SourceTextSupport.matchText(note.relPath(), content, query, terms);
            if (m == null) continue;
            hits.add(new SourceHit(
                    id,
                    type(),
                    HarnessComponent.MEMORIES,
                    note.relPath(),
                    m.title() != null && !m.title().isBlank() ? m.title() : (provider + ": " + note.relPath()),
                    m.snippet(),
                    m.line(),
                    m.score(),
                    provider));
        }
        hits.sort(Comparator.comparingDouble(SourceHit::score).reversed().thenComparing(SourceHit::path));
        return hits.size() > cap ? new ArrayList<>(hits.subList(0, cap)) : hits;
    }

    @Override
    public SourceContent read(HarnessComponent component, String path, int offset, int limit) throws IOException {
        requireReadable(component);
        String cleanPath = path == null ? "" : path.replace('\\', '/').trim();
        if (cleanPath.isEmpty()) {
            throw new IllegalArgumentException("Item path is required");
        }
        List<IndexedNote> notes = collectNotes(true);
        for (IndexedNote note : notes) {
            if (note.relPath().equals(cleanPath)) {
                String content = Files.readString(note.file(), StandardCharsets.UTF_8);
                return SourceTextSupport.pageText(
                        id, type(), HarnessComponent.MEMORIES, cleanPath, content, offset, limit);
            }
        }
        throw new IOException("Item not found in integration source '" + id + "': " + cleanPath);
    }

    @Override
    public SourceItem write(HarnessComponent component, String path, String content) {
        throw new UnsupportedOperationException(
                "Integration source '" + id + "' (" + provider + ") is read-only. Use pull to import into local Kompile memory.");
    }

    @Override
    public ObjectNode health() {
        ObjectNode out = MAPPER.createObjectNode()
                .put("id", id)
                .put("type", type())
                .put("provider", provider)
                .put("locator", locator)
                .put("readable", readable)
                .put("writable", false);

        if ("obsidian".equals(provider)) {
            Optional<ObsidianResolution> resolved = resolveObsidianVault();
            if (resolved.isEmpty()) {
                out.put("ok", false);
                out.put("error", "Obsidian vault not found"
                        + (locator.isEmpty() ? " (configure one via /integrations obsidian set <name> path=<dir>)" : ": " + locator));
                return out;
            }
            ObsidianResolution obs = resolved.get();
            boolean dirExists = obs.vaultDir() != null && Files.isDirectory(obs.vaultDir());
            boolean hasRest = obs.restApiUrl() != null && !obs.restApiUrl().isBlank();
            out.put("ok", dirExists || hasRest);
            if (obs.vaultName() != null && !obs.vaultName().isBlank()) {
                out.put("vaultName", obs.vaultName());
            }
            if (obs.vaultDir() != null) {
                out.put("vaultPath", obs.vaultDir().toString());
            }
            if (hasRest) {
                out.put("restApiUrl", obs.restApiUrl());
                out.put("hasRestApiToken", obs.hasRestToken());
            }
            if (dirExists) {
                try {
                    List<IndexedNote> notes = scanDirectory(obs.vaultDir(), "");
                    out.put("noteCount", notes.size());
                } catch (IOException ex) {
                    out.put("ok", false);
                    out.put("error", ex.getMessage());
                }
            } else if (hasRest) {
                String token = resolveObsidianRestToken(obs.vaultName());
                if (token == null || token.isBlank()) {
                    out.put("ok", false);
                    out.put("error", "Obsidian Local REST API token not configured (run /integrations obsidian-token " + obs.vaultName() + ").");
                } else {
                    try {
                        boolean reachable = probeObsidianRest(obs.restApiUrl(), token);
                        out.put("ok", reachable);
                        out.put("transport", "rest");
                        if (!reachable) {
                            out.put("error", "Obsidian Local REST API returned non-2xx at " + obs.restApiUrl());
                        }
                    } catch (Exception ex) {
                        out.put("ok", false);
                        out.put("error", ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName());
                    }
                }
            } else {
                out.put("error", "Obsidian vault directory does not exist: " + obs.vaultDir());
            }
            return out;
        }

        // Connector-backed integration health (zero-secret readiness + cached snapshot summary).
        String loaderType = toLoaderSourceType(provider);
        boolean authenticated = hasStoredCredential(provider, loaderType);
        boolean publicRedditReady = "reddit".equals(provider) && !locator.isEmpty();
        List<IndexedNote> cached = collectCachedConnectorNotes();
        out.put("loaderType", loaderType);
        out.put("authenticated", authenticated);
        if (publicRedditReady && !authenticated) {
            out.put("publicFallback", true);
        }
        out.put("cachedItemCount", cached.size());
        boolean ready = authenticated || publicRedditReady || !cached.isEmpty();
        out.put("ok", ready);
        if (!ready) {
            out.put("hint", authHintFor(provider));
        } else if (locator.isEmpty() && cached.isEmpty() && !"notion".equals(provider) && !"reddit".equals(provider)) {
            out.put("hint", locatorHintFor(provider));
        }
        return out;
    }

    /**
     * Translates a concise {@code <provider>:<locator>} source ref into the exact
     * {@link LocalExternalSourceLoaderRegistry} sourceType, locator, and metadata properties
     * expected by each underlying connector loader.
     */
    public MaterializeRequest buildMaterializeRequest() {
        String loaderType = toLoaderSourceType(provider);
        String effectiveLocator = locator;
        Map<String, Object> props = new LinkedHashMap<>();

        if (ErpConnectionCredentials.isErp(loaderType)) {
            if (!locator.isEmpty()) {
                props.put("connectionName", locator);
                effectiveLocator = "";
            }
            return new MaterializeRequest(loaderType, effectiveLocator, props);
        }

        switch (provider) {
            case "notion" -> {
                if (effectiveLocator.isEmpty()) {
                    // Triggers NotionDocumentLoader POST /v1/search workspace discovery.
                    effectiveLocator = "workspace";
                }
            }
            case "reddit" -> {
                if (effectiveLocator.isEmpty()) {
                    // Triggers authenticated RedditDocumentLoader frontpage /hot.json feed.
                    effectiveLocator = "home";
                }
            }
            case "discord", "discord-history" -> {
                int slash = effectiveLocator.indexOf('/');
                if (slash > 0) {
                    String guild = effectiveLocator.substring(0, slash).trim();
                    String channels = effectiveLocator.substring(slash + 1).trim();
                    effectiveLocator = guild;
                    if (!channels.isEmpty()) {
                        props.put("channelIds", channels);
                    }
                }
            }
            case "jira" -> {
                int pipe = effectiveLocator.indexOf('|');
                String site = pipe >= 0 ? effectiveLocator.substring(0, pipe).trim() : effectiveLocator;
                String filter = pipe >= 0 ? effectiveLocator.substring(pipe + 1).trim() : "";
                if (!site.isEmpty() && !site.startsWith("http://") && !site.startsWith("https://")) {
                    // Treat bare value (e.g. jira:ENG) as project key/JQL if stored siteUrl exists.
                    String storedSite = readStoredMetadata("atlassian", "siteUrl");
                    if (storedSite != null && !storedSite.isBlank()) {
                        filter = site;
                        site = storedSite;
                    }
                }
                effectiveLocator = site;
                if (!filter.isEmpty()) {
                    props.put("jql", JIRA_PROJECT_KEY.matcher(filter).matches()
                            ? "project = " + filter.toUpperCase(Locale.ROOT) + " ORDER BY updated DESC"
                            : filter);
                }
            }
            case "confluence" -> {
                int pipe = effectiveLocator.indexOf('|');
                if (pipe >= 0) {
                    String base = effectiveLocator.substring(0, pipe).trim();
                    String space = effectiveLocator.substring(pipe + 1).trim();
                    effectiveLocator = base;
                    if (!space.isEmpty()) {
                        props.put("spaceKey", space);
                    }
                } else if (effectiveLocator.startsWith("http://") || effectiveLocator.startsWith("https://")) {
                    Matcher m = CONFLUENCE_SPACE_PATH.matcher(effectiveLocator);
                    if (m.find()) {
                        props.put("spaceKey", m.group(1));
                        effectiveLocator = effectiveLocator.substring(0, m.start());
                    }
                } else if (!effectiveLocator.isEmpty()) {
                    String storedSite = readStoredMetadata("atlassian", "siteUrl");
                    if (storedSite != null && !storedSite.isBlank()) {
                        props.put("spaceKey", effectiveLocator);
                        effectiveLocator = storedSite.endsWith("/wiki") ? storedSite : storedSite.replaceAll("/+$", "") + "/wiki";
                    }
                }
            }
            case "gmail" -> {
                if (!effectiveLocator.isEmpty()) {
                    props.put("gmailQuery", effectiveLocator);
                    effectiveLocator = "";
                }
            }
            case "google-workspace" -> {
                if (!effectiveLocator.isEmpty()) {
                    if (looksLikeGoogleServices(effectiveLocator)) {
                        props.put("services", effectiveLocator);
                    } else {
                        props.put("gmailQuery", effectiveLocator);
                    }
                    effectiveLocator = "";
                }
            }
            case "gdocs", "gdrive", "onedrive" -> {
                if (effectiveLocator.regionMatches(true, 0, "folder:", 0, 7)) {
                    String folderId = effectiveLocator.substring(7).trim();
                    if (!folderId.isEmpty()) {
                        props.put("folderId", folderId);
                        effectiveLocator = "";
                    }
                }
            }
            case "email", "imap", "pop3" -> {
                parseEmailLocator(effectiveLocator, props);
                effectiveLocator = "";
            }
            default -> { }
        }
        return new MaterializeRequest(loaderType, effectiveLocator, props);
    }

    private static boolean looksLikeGoogleServices(String raw) {
        for (String part : raw.split(",")) {
            String t = part.trim().toLowerCase(Locale.ROOT);
            if (!t.equals("gmail") && !t.equals("drive") && !t.equals("calendar")) {
                return false;
            }
        }
        return !raw.isBlank();
    }

    static void parseEmailLocator(String raw, Map<String, Object> props) {
        if (raw == null || raw.isBlank()) return;
        String trimmed = raw.trim();
        try {
            URI uri = URI.create(trimmed.contains("://") ? trimmed : "imap://" + trimmed);
            if (uri.getUserInfo() != null && !uri.getUserInfo().isBlank()) {
                props.put("username", uri.getUserInfo());
            }
            if (uri.getHost() != null && !uri.getHost().isBlank()) {
                props.put("host", uri.getHost());
            }
            if (uri.getPort() > 0) {
                props.put("port", uri.getPort());
            }
            if (uri.getPath() != null && uri.getPath().length() > 1) {
                props.put("folders", uri.getPath().substring(1));
            }
        } catch (IllegalArgumentException ignored) {
            // Leave metadata to stored credential or explicit properties.
        }
    }

    private void requireReadable(HarnessComponent component) {
        if (!readable) {
            throw new IllegalStateException("Source '" + id + "' is not readable");
        }
        if (component != HarnessComponent.MEMORIES) {
            throw new IllegalArgumentException(
                    "Integration source '" + id + "' (" + provider + ") supports component: [memories]");
        }
    }

    private List<IndexedNote> collectNotes(boolean allowRefresh) throws IOException {
        if ("obsidian".equals(provider)) {
            Optional<ObsidianResolution> resolved = resolveObsidianVault();
            if (resolved.isEmpty()) {
                return List.of();
            }
            ObsidianResolution obs = resolved.get();
            if (obs.vaultDir() != null && Files.isDirectory(obs.vaultDir())) {
                return scanDirectory(obs.vaultDir(), "");
            }
            if (obs.restApiUrl() != null && !obs.restApiUrl().isBlank()) {
                List<IndexedNote> cached = collectCachedConnectorNotes();
                if (allowRefresh && (cached.isEmpty() || isCacheStale())) {
                    try {
                        refreshObsidianRestCache(obs);
                        cached = collectCachedConnectorNotes();
                    } catch (Exception restErr) {
                        if (cached.isEmpty()) {
                            throw new IOException("Could not load Obsidian REST vault '" + id + "': "
                                    + (restErr.getMessage() != null ? restErr.getMessage() : restErr.getClass().getSimpleName()),
                                    restErr);
                        }
                    }
                }
                return cached;
            }
            return List.of();
        }

        List<IndexedNote> cached = collectCachedConnectorNotes();
        if (allowRefresh && shouldRefreshCache(cached)) {
            try {
                refreshConnectorCache();
                cached = collectCachedConnectorNotes();
            } catch (Exception refreshErr) {
                if (cached.isEmpty()) {
                    throw new IOException("Could not load integration source '" + id + "' (" + provider + "): "
                            + (refreshErr.getMessage() != null ? refreshErr.getMessage() : refreshErr.getClass().getSimpleName()),
                            refreshErr);
                }
                // Serve existing cached snapshots if live refresh fails while offline.
            }
        }
        return cached;
    }

    private boolean isCacheStale() {
        Path cacheDir = primaryCacheDir();
        if (!Files.isDirectory(cacheDir)) {
            return true;
        }
        try {
            Instant newest = Files.getLastModifiedTime(cacheDir).toInstant();
            return Duration.between(newest, Instant.now()).compareTo(CACHE_TTL) > 0;
        } catch (IOException ignored) {
            return true;
        }
    }

    private boolean shouldRefreshCache(List<IndexedNote> cached) {
        MaterializeRequest req = buildMaterializeRequest();
        if (!LocalExternalSourceLoaderRegistry.supports(req.sourceType())) {
            return false;
        }
        if (req.locator().isEmpty()
                && !LocalExternalSourceLoaderRegistry.identityWithoutLocator(req.sourceType(), req.properties())
                && !ErpConnectionCredentials.isErp(req.sourceType())) {
            return false;
        }
        if (ErpConnectionCredentials.isErp(req.sourceType()) && !req.properties().containsKey("connectionName")) {
            return false;
        }
        return cached.isEmpty() || isCacheStale();
    }

    private void refreshConnectorCache() throws Exception {
        MaterializeRequest req = buildMaterializeRequest();
        Path targetDir = primaryCacheDir();
        Files.createDirectories(targetDir.getParent());
        materializer.materialize(req.sourceType(), req.locator(), req.properties(), targetDir, DEFAULT_MATERIALIZE_LIMIT);
    }

    private void refreshObsidianRestCache(ObsidianResolution obs) throws Exception {
        String token = resolveObsidianRestToken(obs.vaultName());
        if (token == null || token.isBlank()) {
            throw new IOException("Obsidian Local REST API token not configured for vault '" + obs.vaultName()
                    + "'. Run /integrations obsidian-token " + obs.vaultName() + " or set KOMPILE_OBSIDIAN_TOKEN.");
        }
        String base = obs.restApiUrl().replaceAll("/+$", "");
        HttpClient client = obsidianHttpClient(base);
        Deque<String> dirQueue = new ArrayDeque<>();
        dirQueue.add("");
        Set<String> visitedDirs = new LinkedHashSet<>();
        List<String> notePaths = new ArrayList<>();

        while (!dirQueue.isEmpty() && notePaths.size() < MAX_REST_NOTES) {
            String dir = dirQueue.poll();
            if (!visitedDirs.add(dir)) continue;
            String url = base + "/vault/" + (dir.isEmpty() ? "" : encodeVaultPath(dir) + "/");
            HttpResponse<String> resp = sendObsidianGet(client, url, token, "application/json");
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                throw new IOException("Obsidian Local REST API list failed with HTTP " + resp.statusCode());
            }
            JsonNode filesNode = MAPPER.readTree(resp.body()).path("files");
            if (!filesNode.isArray()) continue;
            for (JsonNode entry : filesNode) {
                String name = entry.asText("").trim();
                if (name.isEmpty()) continue;
                String rel = dir.isEmpty() ? name : (dir + "/" + name);
                if (name.endsWith("/")) {
                    String cleanSub = rel.substring(0, rel.length() - 1);
                    String lastSeg = name.substring(0, name.length() - 1);
                    if (!lastSeg.startsWith(".") && !EXCLUDED_DIRS.contains(lastSeg)) {
                        dirQueue.add(cleanSub);
                    }
                } else {
                    String lower = name.toLowerCase(Locale.ROOT);
                    if (lower.endsWith(".md") || lower.endsWith(".markdown") || lower.endsWith(".txt")) {
                        notePaths.add(rel);
                        if (notePaths.size() >= MAX_REST_NOTES) break;
                    }
                }
            }
        }

        Path targetDir = primaryCacheDir();
        Files.createDirectories(targetDir);
        for (String rel : notePaths) {
            if (rel.contains("..") || rel.startsWith("/")) continue;
            HttpResponse<String> noteResp = sendObsidianGet(
                    client, base + "/vault/" + encodeVaultPath(rel), token, "text/markdown");
            if (noteResp.statusCode() >= 200 && noteResp.statusCode() < 300) {
                Path dest = targetDir.resolve(rel).normalize();
                if (!dest.startsWith(targetDir)) continue;
                Files.createDirectories(dest.getParent());
                Files.writeString(dest, noteResp.body(), StandardCharsets.UTF_8);
            }
        }
    }

    private boolean probeObsidianRest(String restApiUrl, String token) throws Exception {
        String base = restApiUrl.replaceAll("/+$", "");
        HttpClient client = obsidianHttpClient(base);
        HttpResponse<String> resp = sendObsidianGet(client, base + "/vault/", token, "application/json");
        return resp.statusCode() >= 200 && resp.statusCode() < 300;
    }

    private static HttpResponse<String> sendObsidianGet(HttpClient client, String url, String token, String accept)
            throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("Authorization", "Bearer " + token)
                .header("Accept", accept)
                .GET()
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    /** Lazy native-image-safe holder for Obsidian's self-signed loopback HTTPS client. */
    private static final class LoopbackObsidianHttpClient {
        static final HttpClient INSTANCE = create();

        private static HttpClient create() {
            try {
                // Obsidian Local REST API plugin serves a self-signed certificate on 127.0.0.1:27124.
                SSLContext ssl = SSLContext.getInstance("TLS");
                ssl.init(null, new TrustManager[]{new X509TrustManager() {
                    @Override public void checkClientTrusted(X509Certificate[] chain, String authType) { }
                    @Override public void checkServerTrusted(X509Certificate[] chain, String authType) { }
                    @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                }}, new SecureRandom());
                return HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(10))
                        .sslContext(ssl)
                        .build();
            } catch (Exception e) {
                throw new IllegalStateException("Failed to initialize loopback TLS HttpClient for Obsidian REST API", e);
            }
        }
    }

    private static HttpClient obsidianHttpClient(String baseUrl) {
        URI uri = URI.create(baseUrl);
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        boolean isLoopbackHttps = "https".equalsIgnoreCase(uri.getScheme())
                && ("127.0.0.1".equals(host) || "localhost".equals(host) || "::1".equals(host));
        return isLoopbackHttps
                ? LoopbackObsidianHttpClient.INSTANCE
                : KompileHttpClient.sharedHttpClient(Duration.ofSeconds(10));
    }

    private static String encodeVaultPath(String relativePath) {
        String[] parts = relativePath.replace('\\', '/').split("/");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) sb.append('/');
            sb.append(URLEncoder.encode(parts[i], StandardCharsets.UTF_8).replace("+", "%20"));
        }
        return sb.toString();
    }

    private String resolveObsidianRestToken(String vaultName) {
        if (vaultName != null && !vaultName.isBlank()) {
            try {
                String stored = credentialStore.resolveApiKey(ObsidianVaultRegistry.REST_TOKEN_PROVIDER, vaultName, System::getenv);
                if (stored != null && !stored.isBlank()) return stored;
            } catch (IOException ignored) { }
        }
        String env = System.getenv("KOMPILE_OBSIDIAN_TOKEN");
        return env != null && !env.isBlank() ? env.trim() : null;
    }

    private String readStoredMetadata(String providerKey, String metadataKey) {
        try {
            ManagedCredential cred = credentialStore.read(providerKey);
            if (cred == null) return null;
            Object val = cred.getMetadata(metadataKey);
            return val instanceof String s && !s.isBlank() ? s.trim() : null;
        } catch (IOException ignored) {
            return null;
        }
    }

    private Path primaryCacheDir() {
        return kompileHome.resolve("cache")
                .resolve("sources")
                .resolve("integrations")
                .resolve(HarnessSourceRegistry.sanitizeName(id));
    }

    private List<IndexedNote> collectCachedConnectorNotes() {
        Map<String, IndexedNote> byRel = new LinkedHashMap<>();
        Path primary = primaryCacheDir();
        if (Files.isDirectory(primary)) {
            try {
                for (IndexedNote n : scanDirectory(primary, "")) {
                    byRel.putIfAbsent(n.relPath(), n);
                }
            } catch (IOException ignored) { }
        }
        for (Path snapDir : findWorkspaceExternalSnapshotDirs(workDir, toLoaderSourceType(provider))) {
            String bucket = snapDir.getFileName() != null ? snapDir.getFileName().toString() : "snapshot";
            String prefix = "crawl/" + HarnessSourceRegistry.sanitizeName(bucket) + "/";
            try {
                for (IndexedNote n : scanDirectory(snapDir, prefix)) {
                    byRel.putIfAbsent(n.relPath(), n);
                }
            } catch (IOException ignored) { }
        }
        List<IndexedNote> out = new ArrayList<>(byRel.values());
        out.sort(Comparator.comparing(IndexedNote::modifiedAt).reversed().thenComparing(IndexedNote::relPath));
        return out;
    }

    static List<Path> findWorkspaceExternalSnapshotDirs(Path workDir, String loaderType) {
        if (workDir == null || loaderType == null || loaderType.isBlank()) {
            return List.of();
        }
        Path ksRoot = workDir.resolve("data").resolve("knowledge-sources");
        if (!Files.isDirectory(ksRoot)) {
            return List.of();
        }
        String typePrefix = loaderType.toLowerCase(Locale.ROOT) + "-";
        List<Path> matches = new ArrayList<>();
        try (Stream<Path> kbs = Files.list(ksRoot)) {
            for (Path kb : kbs.filter(Files::isDirectory).toList()) {
                Path extDir = kb.resolve("external");
                if (!Files.isDirectory(extDir)) continue;
                try (Stream<Path> dirs = Files.list(extDir)) {
                    for (Path d : dirs.filter(Files::isDirectory).toList()) {
                        String name = d.getFileName() != null ? d.getFileName().toString().toLowerCase(Locale.ROOT) : "";
                        if (name.equals(loaderType.toLowerCase(Locale.ROOT)) || name.startsWith(typePrefix)) {
                            matches.add(d);
                        }
                    }
                } catch (IOException ignored) { }
            }
        } catch (IOException ignored) { }
        matches.sort(Comparator.comparing(Path::toString));
        return matches;
    }

    private Optional<ObsidianResolution> resolveObsidianVault() {
        try {
            List<ObsidianVaultRegistry.VaultProfile> vaults = obsidianVaults.list();
            if (!locator.isEmpty()) {
                for (ObsidianVaultRegistry.VaultProfile v : vaults) {
                    if (v.name().equalsIgnoreCase(locator)) {
                        Path dir = v.vaultPath().isBlank() ? null : Path.of(expandTilde(v.vaultPath())).toAbsolutePath().normalize();
                        return Optional.of(new ObsidianResolution(v.name(), dir, v.restApiUrl(), v.hasRestApiToken()));
                    }
                }
                Path direct = Path.of(expandTilde(locator)).toAbsolutePath().normalize();
                if (Files.isDirectory(direct)) {
                    return Optional.of(new ObsidianResolution(direct.getFileName() != null ? direct.getFileName().toString() : "obsidian",
                            direct, "", false));
                }
                return Optional.of(new ObsidianResolution("", direct, "", false));
            }
            for (ObsidianVaultRegistry.VaultProfile v : vaults) {
                if (!v.enabled()) continue;
                Path dir = v.vaultPath().isBlank() ? null : Path.of(expandTilde(v.vaultPath())).toAbsolutePath().normalize();
                return Optional.of(new ObsidianResolution(v.name(), dir, v.restApiUrl(), v.hasRestApiToken()));
            }
        } catch (IOException ignored) { }
        return Optional.empty();
    }

    private List<IndexedNote> scanDirectory(Path root, String relPrefix) throws IOException {
        if (root == null || !Files.isDirectory(root)) {
            return List.of();
        }
        List<IndexedNote> out = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(root, 8)) {
            walk.filter(Files::isRegularFile).forEach(file -> {
                if (out.size() >= MAX_LIST_FILES) return;
                Path rel = root.relativize(file);
                for (Path part : rel) {
                    String seg = part.toString();
                    if (seg.startsWith(".") || EXCLUDED_DIRS.contains(seg)) {
                        return;
                    }
                }
                String fileName = file.getFileName() != null ? file.getFileName().toString().toLowerCase(Locale.ROOT) : "";
                if (!(fileName.endsWith(".md") || fileName.endsWith(".markdown") || fileName.endsWith(".txt"))) {
                    return;
                }
                try {
                    long size = Files.size(file);
                    Instant mod = Files.getLastModifiedTime(file).toInstant();
                    String relStr = relPrefix + rel.toString().replace('\\', '/');
                    out.add(new IndexedNote(relStr, file, size, mod));
                } catch (IOException ignored) { }
            });
        }
        out.sort(Comparator.comparing(IndexedNote::modifiedAt).reversed().thenComparing(IndexedNote::relPath));
        return out;
    }

    private boolean hasStoredCredential(String prov, String loaderType) {
        if (ErpConnectionCredentials.isErp(loaderType)) {
            try {
                if (!locator.isEmpty()) {
                    return credentialStore.read(ErpConnectionCredentials.provider(loaderType), locator) != null;
                }
                return !credentialStore.list(ErpConnectionCredentials.provider(loaderType)).isEmpty();
            } catch (IOException ignored) {
                return false;
            }
        }
        String oauthProv = SourceCredentialResolver.oauthProviderFor(loaderType);
        List<String> candidates = new ArrayList<>();
        if (oauthProv != null) candidates.add(oauthProv);
        candidates.add(prov);
        if ("imap".equals(prov) || "pop3".equals(prov)) candidates.add("email");
        for (String c : candidates) {
            try {
                ManagedCredential cred = credentialStore.read(c);
                if (cred != null) return true;
            } catch (IOException ignored) { }
        }
        LocalChannelCredentialBridge channelBridge =
                LocalChannelCredentialBridge.forDataDir(credentialStore.getAuthPath().getParent());
        for (String c : candidates) {
            if (channelBridge.hasCredentialForProvider(c)) {
                return true;
            }
        }
        return false;
    }

    public static String toLoaderSourceType(String normalizedProvider) {
        return switch (normalizedProvider) {
            case "reddit" -> "REDDIT";
            case "notion" -> "NOTION";
            case "slack" -> "SLACK";
            case "slack-history" -> "SLACK_HISTORY";
            case "discord" -> "DISCORD";
            case "discord-history" -> "DISCORD_HISTORY";
            case "jira" -> "JIRA";
            case "confluence" -> "CONFLUENCE";
            case "gmail" -> "GMAIL";
            case "gdocs" -> "GDOCS";
            case "gdrive" -> "GDRIVE";
            case "google-workspace" -> "GOOGLE_WORKSPACE";
            case "onedrive" -> "ONEDRIVE";
            case "email" -> "EMAIL";
            case "imap" -> "IMAP";
            case "pop3" -> "POP3";
            default -> normalizedProvider.toUpperCase(Locale.ROOT).replace('-', '_');
        };
    }

    private static Materializer defaultMaterializer(CredentialStore store) {
        SourceCredentialResolver resolver = SourceCredentialResolver.forStore(store);
        return (sourceType, loc, props, targetDir, maxDocs) -> {
            if (LocalExternalSourceLoaderRegistry.downloadsOriginalFiles(sourceType)) {
                LocalExternalSourceLoaderRegistry.MaterializedFiles downloaded =
                        LocalExternalSourceLoaderRegistry.materializeFiles(sourceType, loc, props, targetDir, maxDocs, resolver);
                writeBinaryCatalogIndexIfNeeded(sourceType, targetDir, downloaded.files());
            } else {
                LocalExternalSourceLoaderRegistry.materialize(sourceType, loc, props, targetDir, maxDocs, MAPPER, resolver);
            }
        };
    }

    private static void writeBinaryCatalogIndexIfNeeded(String sourceType, Path targetDir, List<Path> files)
            throws IOException {
        if (files == null || files.isEmpty()) return;
        StringBuilder sb = new StringBuilder("# ").append(sourceType).append(" Downloaded Files\n\n");
        int nonText = 0;
        for (Path f : files) {
            String rel = targetDir.relativize(f).toString().replace('\\', '/');
            String lower = rel.toLowerCase(Locale.ROOT);
            long size = Files.exists(f) ? Files.size(f) : 0L;
            if (!(lower.endsWith(".md") || lower.endsWith(".markdown") || lower.endsWith(".txt"))) {
                nonText++;
            }
            sb.append("- `").append(rel).append("` (").append(size).append(" bytes)\n");
        }
        if (nonText > 0) {
            sb.append("\nRun `crawl_documents` on this source to OCR/extract PDF and Office files into your knowledge graph.\n");
            Files.writeString(targetDir.resolve("_files_index.md"), sb.toString(), StandardCharsets.UTF_8);
        }
    }

    private static String authHintFor(String provider) {
        if (ErpConnectionCredentials.isErp(toLoaderSourceType(provider))) {
            return "Configure ERP connection via '/integrations erp' or Web UI Auth -> ERP tab.";
        }
        return switch (provider) {
            case "reddit" ->
                    "Connect Reddit via 'kompile auth login reddit --oauth', or specify a public subreddit like ref=reddit:r/LocalLLaMA.";
            case "notion", "slack", "slack-history" ->
                    "Connect " + provider + " via 'kompile auth login " + provider.replace("-history", "")
                            + " --oauth' or '/integrations token " + provider.replace("-history", "") + "' (Web UI Auth).";
            case "jira", "confluence" ->
                    "Connect Atlassian via 'kompile auth login atlassian --oauth' or Web UI Auth.";
            case "gmail", "gdocs", "gdrive", "google-workspace" ->
                    "Connect Google via 'kompile auth login google --oauth' or Web UI Auth.";
            case "onedrive" ->
                    "Connect Microsoft via 'kompile auth login microsoft --oauth' or Web UI Auth.";
            case "discord", "discord-history", "email", "imap", "pop3" ->
                    "Configure credentials via '/integrations token " + provider.replace("-history", "")
                            + "' or Web UI Auth.";
            default -> "Connect " + provider + " credentials via '/integrations' or Web UI Auth.";
        };
    }

    private static String locatorHintFor(String provider) {
        if (ErpConnectionCredentials.isErp(toLoaderSourceType(provider))) {
            return "Add a scoped source with ref=erp:" + provider + ":<connectionName>.";
        }
        return switch (provider) {
            case "reddit" -> "Add a scoped source with ref=reddit:r/<subreddit> (e.g. reddit:r/LocalLLaMA) to browse/search posts.";
            case "notion" -> "Connected Notion workspace discovers shared pages automatically, or pass ref=notion:<page-or-database-id>.";
            case "jira" -> "Add a scoped source with ref=jira:https://<site>.atlassian.net|<PROJECT_KEY> to browse/search issues.";
            case "confluence" -> "Add a scoped source with ref=confluence:https://<site>.atlassian.net/wiki|<SPACE_KEY> to browse/search pages.";
            case "slack", "slack-history" -> "Add a scoped source with ref=slack:<channel-name-or-id> to browse/search messages.";
            case "discord", "discord-history" -> "Add a scoped source with ref=discord:<guildId> or ref=discord:<guildId>/<channelIds> to browse/search messages.";
            case "gmail" -> "Add a scoped source with ref=gmail:label:inbox (or any Gmail search query).";
            case "gdocs" -> "Add a scoped source with ref=gdocs:<docIds> or ref=gdocs:folder:<folderId>.";
            case "gdrive" -> "Add a scoped source with ref=gdrive:<fileIds> or ref=gdrive:folder:<folderId>.";
            case "onedrive" -> "Add a scoped source with ref=onedrive:<itemIds> or ref=onedrive:folder:<folderId>.";
            case "email", "imap", "pop3" -> "Add a scoped source with ref=email:<user>@<imap-host>[:<port>][/<folder>].";
            default -> "Add a scoped source with ref=" + provider + ":<target> to browse/search items.";
        };
    }

    private static String normalizePrefix(String prefix) {
        if (prefix == null || prefix.isBlank()) return "";
        return prefix.replace('\\', '/').replaceAll("^/+", "");
    }

    private static String expandTilde(String raw) {
        if (raw.equals("~")) return System.getProperty("user.home", ".");
        if (raw.startsWith("~/")) return System.getProperty("user.home", ".") + raw.substring(1);
        return raw;
    }

    private record IndexedNote(String relPath, Path file, long size, Instant modifiedAt) { }

    private record ObsidianResolution(String vaultName, Path vaultDir, String restApiUrl, boolean hasRestToken) { }
}
