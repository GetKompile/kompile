/*
 *   Copyright 2026 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.blob.ArchiveBlobStore;
import ai.kompile.cli.common.blob.ArchiveBlobSyncService;
import ai.kompile.cli.common.blob.ArchiveIndexStore;
import ai.kompile.cli.common.blob.BlobStoreConfig;
import ai.kompile.cli.common.gc.GcReport;
import ai.kompile.cli.main.blob.BlobStoreHttpServer;
import ai.kompile.cli.main.blob.BlobStoreRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Unified MCP tool and {@code /blob-store} command backing for configuring remote/local archive
 * blob stores (S3-compatible, filesystem, or another Kompile harness running {@code serve}),
 * syncing archives, searching remote transcripts/archives via cached SQLite FTS5 shards,
 * reading remote transcripts, restoring archived sessions, and serving this harness's own
 * transcripts/archives over pinned TLS.
 */
public final class BlobStoreTool implements CliTool {

    private static final Set<String> ACTIONS = Set.of(
            "status", "list", "add", "configure", "remove", "test",
            "sync", "search", "read", "restore", "serve", "reset");
    private static final Set<String> READ_ONLY_ACTIONS = Set.of("status", "list", "search", "read");

    public static final String COMMAND_HELP = """
            /blob-store                                             status: configured stores, cache & serve state
            /blob-store setup                                       interactive setup wizard (masked secret prompts)
            /blob-store list                                        list configured stores
            /blob-store add <name> provider=s3|filesystem|kompile-http [key=value ...]
            /blob-store config <name> [key=value ...]               update an existing store or top-level setting
            /blob-store remove <name> [--remove-credentials]        remove a configured store
            /blob-store test [<name>]                               verify connectivity and permissions
            /blob-store sync [<name>] [--direction push|pull|both] [--evict] [--yes]
            /blob-store search <query> [--store <name>|all] [--scope live|archived|all] [--kind chats|logs] [--agent X]
            /blob-store read <session-id|key> [--store <name>] [--offset N] [--limit M]
            /blob-store restore <session-id> [--store <name>] [--yes]
            /blob-store serve start|stop|status [--port N] [--bind ADDR] [--writable] [--no-live]
            /blob-store reset [--remove-credentials] [--yes]""";

    private final ObjectMapper mapper;

    public BlobStoreTool(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public record Command(ObjectNode params, String message, boolean dryRunNotice, boolean interactiveSetup) {
        public boolean runs() {
            return params != null;
        }

        public boolean changes() {
            if (params == null) {
                return false;
            }
            String action = params.path("action").asText("");
            if (Set.of("add", "configure", "remove", "serve").contains(action)) {
                return !"status".equalsIgnoreCase(params.path("serve_action").asText(""));
            }
            if (Set.of("sync", "restore", "reset").contains(action)) {
                return params.path("apply").asBoolean(false);
            }
            return false;
        }
    }

    /** Parses the {@code /blob-store} grammar shared by terminal chat, web chat, and CLI. */
    public static Command parseCommand(String rest) {
        List<String> tokens = tokenize(rest);
        String sub = tokens.isEmpty() ? "" : tokens.get(0).toLowerCase(Locale.ROOT);
        ObjectMapper om = new ObjectMapper();
        ObjectNode params = om.createObjectNode();

        switch (sub) {
            case "", "status" -> {
                params.put("action", "status");
                return new Command(params, null, false, false);
            }
            case "help", "-h", "--help" -> {
                return new Command(null, COMMAND_HELP, false, false);
            }
            case "setup", "wizard" -> {
                return new Command(null, null, false, true);
            }
            case "list" -> {
                params.put("action", "list");
                return new Command(params, null, false, false);
            }
            case "add", "configure", "config" -> {
                params.put("action", "add".equals(sub) ? "add" : "configure");
                int start = 1;
                if (tokens.size() > 1 && !tokens.get(1).contains("=") && !tokens.get(1).startsWith("--")) {
                    params.put("name", tokens.get(1));
                    start = 2;
                }
                for (int i = start; i < tokens.size(); i++) {
                    String tok = tokens.get(i);
                    if ("--read-only".equals(tok) || "--readonly".equals(tok)) {
                        params.put("read_only", true);
                    } else if ("--writable".equals(tok)) {
                        params.put("read_only", false);
                    } else if ("--default".equals(tok)) {
                        params.put("default_push", true);
                    } else if ("--auto-sync".equals(tok)) {
                        params.put("auto_sync_on_gc", true);
                    } else if ("--evict".equals(tok)) {
                        params.put("evict_local_after_sync", true);
                    } else if ("--from-env".equals(tok)) {
                        params.put("use_env_credentials", true);
                    } else if (tok.contains("=")) {
                        int eq = tok.indexOf('=');
                        String k = tok.substring(0, eq).replace('-', '_').toLowerCase(Locale.ROOT);
                        if (k.startsWith("__")) {
                            k = k.substring(2);
                        }
                        String v = tok.substring(eq + 1);
                        putTypedOption(params, k, v);
                    }
                }
                return new Command(params, null, false, false);
            }
            case "remove", "rm", "delete" -> {
                if (tokens.size() < 2) {
                    return new Command(null, "Usage: /blob-store remove <name> [--remove-credentials]", false, false);
                }
                params.put("action", "remove");
                params.put("name", tokens.get(1));
                for (int i = 2; i < tokens.size(); i++) {
                    if ("--remove-credentials".equals(tokens.get(i))) {
                        params.put("remove_credentials", true);
                    }
                }
                return new Command(params, null, false, false);
            }
            case "test" -> {
                params.put("action", "test");
                if (tokens.size() >= 2 && !tokens.get(1).startsWith("--")) {
                    params.put("name", tokens.get(1));
                }
                return new Command(params, null, false, false);
            }
            case "sync" -> {
                params.put("action", "sync");
                boolean apply = false;
                for (int i = 1; i < tokens.size(); i++) {
                    String tok = tokens.get(i);
                    if (Set.of("--yes", "-y", "apply").contains(tok.toLowerCase(Locale.ROOT))) {
                        apply = true;
                    } else if ("--evict".equals(tok)) {
                        params.put("evict_local", true);
                    } else if ("--direction".equals(tok) && i + 1 < tokens.size()) {
                        params.put("direction", tokens.get(++i));
                    } else if (tok.startsWith("--direction=")) {
                        params.put("direction", tok.substring("--direction=".length()));
                    } else if ("--scopes".equals(tok) && i + 1 < tokens.size()) {
                        addCsvArray(params, "scopes", tokens.get(++i));
                    } else if (tok.startsWith("--scopes=")) {
                        addCsvArray(params, "scopes", tok.substring("--scopes=".length()));
                    } else if (!tok.startsWith("-") && !params.has("name")) {
                        params.put("name", tok);
                    }
                }
                params.put("apply", apply);
                return new Command(params, null, !apply, false);
            }
            case "search" -> {
                params.put("action", "search");
                List<String> queryWords = new ArrayList<>();
                for (int i = 1; i < tokens.size(); i++) {
                    String tok = tokens.get(i);
                    if ("--store".equals(tok) && i + 1 < tokens.size()) {
                        params.put("store", tokens.get(++i));
                    } else if (tok.startsWith("--store=")) {
                        params.put("store", tok.substring("--store=".length()));
                    } else if ("--scope".equals(tok) && i + 1 < tokens.size()) {
                        params.put("scope", tokens.get(++i));
                    } else if (tok.startsWith("--scope=")) {
                        params.put("scope", tok.substring("--scope=".length()));
                    } else if ("--kind".equals(tok) && i + 1 < tokens.size()) {
                        params.put("kind", tokens.get(++i));
                    } else if (tok.startsWith("--kind=")) {
                        params.put("kind", tok.substring("--kind=".length()));
                    } else if ("--host".equals(tok) && i + 1 < tokens.size()) {
                        params.put("host", tokens.get(++i));
                    } else if (tok.startsWith("--host=")) {
                        params.put("host", tok.substring("--host=".length()));
                    } else if ("--agent".equals(tok) && i + 1 < tokens.size()) {
                        params.put("agent", tokens.get(++i));
                    } else if (tok.startsWith("--agent=")) {
                        params.put("agent", tok.substring("--agent=".length()));
                    } else if ("--project".equals(tok) && i + 1 < tokens.size()) {
                        params.put("project", tokens.get(++i));
                    } else if (tok.startsWith("--project=")) {
                        params.put("project", tok.substring("--project=".length()));
                    } else if ("--limit".equals(tok) && i + 1 < tokens.size()) {
                        params.put("limit", parseIntSafe(tokens.get(++i), 20));
                    } else if (tok.startsWith("--limit=")) {
                        params.put("limit", parseIntSafe(tok.substring("--limit=".length()), 20));
                    } else if ("--offset".equals(tok) && i + 1 < tokens.size()) {
                        params.put("offset", parseIntSafe(tokens.get(++i), 0));
                    } else if ("--no-refresh".equals(tok)) {
                        params.put("refresh", false);
                    } else {
                        queryWords.add(tok);
                    }
                }
                if (queryWords.isEmpty()) {
                    return new Command(null, "Usage: /blob-store search <query> [--store NAME|all] [--scope live|archived|all]", false, false);
                }
                params.put("query", String.join(" ", queryWords));
                return new Command(params, null, false, false);
            }
            case "read" -> {
                params.put("action", "read");
                for (int i = 1; i < tokens.size(); i++) {
                    String tok = tokens.get(i);
                    if ("--store".equals(tok) && i + 1 < tokens.size()) {
                        params.put("store", tokens.get(++i));
                    } else if (tok.startsWith("--store=")) {
                        params.put("store", tok.substring("--store=".length()));
                    } else if ("--offset".equals(tok) && i + 1 < tokens.size()) {
                        params.put("offset", parseIntSafe(tokens.get(++i), 1));
                    } else if ("--limit".equals(tok) && i + 1 < tokens.size()) {
                        params.put("limit", parseIntSafe(tokens.get(++i), 200));
                    } else if (!tok.startsWith("-") && !params.has("key")) {
                        params.put("key", tok);
                    }
                }
                if (!params.has("key")) {
                    return new Command(null, "Usage: /blob-store read <session-id|blob-key> [--store NAME] [--offset N] [--limit M]", false, false);
                }
                return new Command(params, null, false, false);
            }
            case "restore" -> {
                params.put("action", "restore");
                boolean apply = false;
                for (int i = 1; i < tokens.size(); i++) {
                    String tok = tokens.get(i);
                    if (Set.of("--yes", "-y", "apply").contains(tok.toLowerCase(Locale.ROOT))) {
                        apply = true;
                    } else if ("--store".equals(tok) && i + 1 < tokens.size()) {
                        params.put("store", tokens.get(++i));
                    } else if (tok.startsWith("--store=")) {
                        params.put("store", tok.substring("--store=".length()));
                    } else if (!tok.startsWith("-") && !params.has("session_id")) {
                        params.put("session_id", tok);
                    }
                }
                if (!params.has("session_id")) {
                    return new Command(null, "Usage: /blob-store restore <session-id> [--store NAME] [--yes]", false, false);
                }
                params.put("apply", apply);
                return new Command(params, null, !apply, false);
            }
            case "serve" -> {
                params.put("action", "serve");
                String serveSub = tokens.size() >= 2 && !tokens.get(1).startsWith("-")
                        ? tokens.get(1).toLowerCase(Locale.ROOT) : "status";
                params.put("serve_action", serveSub);
                int start = (tokens.size() >= 2 && !tokens.get(1).startsWith("-")) ? 2 : 1;
                for (int i = start; i < tokens.size(); i++) {
                    String tok = tokens.get(i);
                    if ("--port".equals(tok) && i + 1 < tokens.size()) {
                        params.put("port", parseIntSafe(tokens.get(++i), BlobStoreConfig.DEFAULT_SERVE_PORT));
                    } else if (tok.startsWith("--port=")) {
                        params.put("port", parseIntSafe(tok.substring("--port=".length()), BlobStoreConfig.DEFAULT_SERVE_PORT));
                    } else if ("--bind".equals(tok) && i + 1 < tokens.size()) {
                        params.put("bind", tokens.get(++i));
                    } else if (tok.startsWith("--bind=")) {
                        params.put("bind", tok.substring("--bind=".length()));
                    } else if ("--writable".equals(tok)) {
                        params.put("read_only", false);
                    } else if ("--read-only".equals(tok)) {
                        params.put("read_only", true);
                    } else if ("--no-live".equals(tok)) {
                        params.put("share_live_transcripts", false);
                    } else if ("--storage".equals(tok) && i + 1 < tokens.size()) {
                        params.put("storage_path", tokens.get(++i));
                    }
                }
                return new Command(params, null, false, false);
            }
            case "reset", "disable" -> {
                params.put("action", "reset");
                boolean apply = false;
                for (int i = 1; i < tokens.size(); i++) {
                    String tok = tokens.get(i);
                    if (Set.of("--yes", "-y", "apply").contains(tok.toLowerCase(Locale.ROOT))) {
                        apply = true;
                    } else if ("--remove-credentials".equals(tok)) {
                        params.put("remove_credentials", true);
                    }
                }
                params.put("apply", apply);
                return new Command(params, null, !apply, false);
            }
            default -> {
                return new Command(null, "Unknown /blob-store subcommand '" + sub + "'.\n\n" + COMMAND_HELP, false, false);
            }
        }
    }

    @Override
    public String id() {
        return "blob_store";
    }

    @Override
    public String description() {
        return "Configure and use remote/local archive blob stores (S3-compatible, filesystem, or another "
                + "Kompile CLI harness running 'serve'). Sync packed archives, search remote archived and "
                + "live transcripts via cached SQLite FTS5 shards, read transcripts, restore archived "
                + "sessions, or expose this harness's transcripts over pinned TLS. "
                + "Actions: status, list, add, configure, remove, test, sync, search, read, restore, serve, reset.";
    }

    @Override
    public String compactHint() {
        return "blob_store action=status|list|add|configure|remove|test|sync|search|read|restore|serve|reset — "
                + "configure S3/filesystem/kompile-http stores, sync archives, search & read remote transcripts";
    }

    @Override
    public String permissionKey() {
        return "blob_store";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        ArrayNode actions = props.putObject("action").put("type", "string")
                .put("description", "Action: status | list | add | configure | remove | test | sync | search | read | restore | serve | reset")
                .putArray("enum");
        ACTIONS.stream().sorted().forEach(actions::add);

        addStringProp(props, "name", "Named store id (e.g. 'r2-archive', 'gpu-box')");
        addStringProp(props, "store", "Target store name (or 'all') for search/read/restore");
        addStringProp(props, "provider", "Backend provider: s3 | filesystem | kompile-http");
        addStringProp(props, "endpoint", "HTTP/HTTPS endpoint URL for s3 or kompile-http");
        addStringProp(props, "region", "S3 region (default: us-east-1; use 'auto' for Cloudflare R2)");
        addStringProp(props, "bucket", "S3 bucket name");
        addStringProp(props, "prefix", "Optional S3 key prefix (e.g. 'kompile/')");
        addBooleanProp(props, "path_style", "S3 path-style addressing (default true)");
        addStringProp(props, "local_path", "Local/mounted directory path for provider=filesystem");
        addStringProp(props, "fingerprint", "SHA-256 TLS certificate fingerprint (64 hex chars) for kompile-http");
        addStringProp(props, "access_key", "S3 access key id (persisted to ~/.kompile/auth.json, never echoed)");
        addStringProp(props, "secret_key", "S3 secret access key (persisted to ~/.kompile/auth.json, never echoed)");
        addStringProp(props, "token", "Bearer token for kompile-http (persisted to ~/.kompile/auth.json, never echoed)");
        addStringProp(props, "secret_file", "Owner-only secret/token file path (alternative to inline credentials)");
        addBooleanProp(props, "use_env_credentials", "Allow env var fallback (KOMPILE_BLOB_*, AWS_*)");
        addBooleanProp(props, "read_only", "Mark store or server read-only (default false for stores, true for serve)");
        addBooleanProp(props, "default_push", "Set this store as default GC/sync push target");
        addBooleanProp(props, "auto_sync_on_gc", "Automatically push newly packed archives during /gc run");
        addBooleanProp(props, "evict_local_after_sync", "Delete local files.tar.gz after verified remote upload");
        addBooleanProp(props, "enabled", "Enable or disable store");
        addStringProp(props, "host_id", "Override stable host identifier used for index manifests");
        addIntegerProp(props, "index_refresh_ttl_seconds", "Lazy remote index ETag refresh TTL in seconds");
        addArrayProp(props, "scopes", "Archive scopes: chats, logs, config-archives, memory-backups, enforcer-archive");
        addStringProp(props, "direction", "Sync direction: push | pull | both (default: both)");
        addBooleanProp(props, "evict_local", "Evict local chat tarballs after verified push during sync");
        addBooleanProp(props, "apply", "Required true to mutate during sync/restore/reset; false = dry run");
        addStringProp(props, "query", "FTS5 search query for action=search");
        addStringProp(props, "scope", "Search scope: live | archived | all (default: all)");
        addStringProp(props, "kind", "Archive kind filter for search: chats | logs | config-archives | memory-backups | enforcer-archive");
        addStringProp(props, "host", "Host filter substring for search");
        addStringProp(props, "agent", "Agent filter substring for search");
        addStringProp(props, "project", "Project directory filter substring for search");
        addStringProp(props, "session_id", "Session id (or prefix for search; exact id for restore/read)");
        addStringProp(props, "key", "Exact blob key or session id for action=read");
        addIntegerProp(props, "offset", "1-based line offset for read, or 0-based hit offset for search");
        addIntegerProp(props, "limit", "Page size (lines for read, hits for search)");
        addBooleanProp(props, "refresh", "Refresh stale remote indexes before search (default true)");
        addStringProp(props, "serve_action", "For action=serve: start | stop | status");
        addStringProp(props, "bind", "Bind address for action=serve (default 127.0.0.1)");
        addIntegerProp(props, "port", "TLS port for action=serve (default 8443; 0 = ephemeral)");
        addBooleanProp(props, "share_live_transcripts", "Expose live transcripts + live FTS5 snapshot when serving (default true)");
        addStringProp(props, "storage_path", "Backing directory when serving in writable mode");
        addBooleanProp(props, "remove_credentials", "Also delete stored credentials from ~/.kompile/auth.json on remove/reset");
        schema.putArray("required").add("action");
        return schema;
    }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        context.checkPermission(permissionKey(), "Manage or query Kompile archive blob stores");
        String action = params.path("action").asText("").toLowerCase(Locale.ROOT);
        if (!ACTIONS.contains(action)) {
            return ToolResult.error("Unknown blob_store action '" + action + "'. Valid actions: "
                    + String.join(", ", ACTIONS.stream().sorted().toList()));
        }
        boolean isSubagent = context.getAgent() != null && context.getAgent().isSubagent();
        if (isSubagent && !isAllowedForSubagent(action, params)) {
            throw new ToolExecutionException(
                    "blob_store action '" + action + "' is denied to subagents; read-only actions (status, list, search, read) are allowed",
                    true);
        }

        Path kompileHome = KompileHome.homeDirectory().toPath();
        Path workDir = context.getWorkingDirectory();
        return executeWithHome(params, kompileHome, workDir);
    }

    /** Direct entry point usable from standalone CLI and tests with an explicit {@code kompileHome}. */
    public ToolResult executeWithHome(JsonNode params, Path kompileHome, Path workingDirectory) {
        String action = params.path("action").asText("").toLowerCase(Locale.ROOT);
        try {
            return switch (action) {
                case "status" -> doStatus(kompileHome, workingDirectory);
                case "list" -> doList(kompileHome);
                case "add" -> doAddOrConfigure(params, kompileHome, true);
                case "configure" -> doAddOrConfigure(params, kompileHome, false);
                case "remove" -> doRemove(params, kompileHome);
                case "test" -> doTest(params, kompileHome);
                case "sync" -> doSync(params, kompileHome, workingDirectory);
                case "search" -> doSearch(params, kompileHome, workingDirectory);
                case "read" -> doRead(params, kompileHome, workingDirectory);
                case "restore" -> doRestore(params, kompileHome, workingDirectory);
                case "serve" -> doServe(params, kompileHome);
                case "reset" -> doReset(params, kompileHome);
                default -> ToolResult.error("Unhandled blob_store action: " + action);
            };
        } catch (Exception e) {
            return ToolResult.error("blob_store " + action + " failed: " + e.getMessage());
        }
    }

    private static boolean isAllowedForSubagent(String action, JsonNode params) {
        if (READ_ONLY_ACTIONS.contains(action)) {
            return true;
        }
        if ("serve".equals(action) && "status".equalsIgnoreCase(params.path("serve_action").asText("status"))) {
            return true;
        }
        return false;
    }

    private ToolResult doStatus(Path kompileHome, Path workingDirectory) throws IOException {
        Path cfgFile = BlobStoreConfig.configFile(kompileHome);
        BlobStoreConfig cfg = BlobStoreConfig.load(cfgFile);
        BlobStoreRegistry registry = new BlobStoreRegistry(kompileHome);
        ArchiveBlobSyncService syncService = new ArchiveBlobSyncService(kompileHome, workingDirectory);
        List<ArchiveIndexStore.Shard> shards = syncService.listCachedShards(null);
        int localArchives = syncService.countLocalArchives(BlobStoreConfig.ALL_SCOPES);

        StringBuilder sb = new StringBuilder();
        sb.append("Config: ").append(cfgFile).append(Files.isRegularFile(cfgFile) ? "" : " (not yet saved)").append('\n');
        sb.append("Host ID: ").append(cfg.effectiveHostId())
                .append("  |  Default push: ").append(cfg.defaultPush == null || cfg.defaultPush.isBlank() ? "(none)" : cfg.defaultPush)
                .append("  |  Refresh TTL: ").append(cfg.indexRefreshTtlSeconds).append("s\n");
        sb.append("Local packed archives eligible: ").append(localArchives)
                .append("  |  Cached remote index shards: ").append(shards.size()).append('\n');

        Optional<BlobStoreHttpServer> srv = BlobStoreHttpServer.running(kompileHome);
        if (srv.isPresent()) {
            BlobStoreHttpServer.ServerInfo info = srv.get().info();
            sb.append("Serve: RUNNING at ").append(info.endpoint())
                    .append(" (bind=").append(info.bind())
                    .append(", ").append(info.readOnly() ? "read-only" : "writable")
                    .append(", fingerprint=").append(info.fingerprint().substring(0, 16)).append("...)\n");
        } else {
            sb.append("Serve: stopped\n");
        }

        if (cfg.stores.isEmpty()) {
            sb.append("\nNo blob stores configured. Run /blob-store setup or /blob-store add <name> provider=...\n");
        } else {
            sb.append("\nConfigured stores (").append(cfg.stores.size()).append("):\n");
            for (Map.Entry<String, BlobStoreConfig.StoreEntry> e : cfg.stores.entrySet()) {
                sb.append("  ").append(formatStoreLine(e.getKey(), e.getValue(), cfg.defaultPush,
                        registry.hasStoredCredentials(e.getKey()))).append('\n');
            }
        }
        if (!shards.isEmpty()) {
            sb.append("\nCached index shards:\n");
            for (ArchiveIndexStore.Shard s : shards) {
                int items = ArchiveIndexStore.countIndexedItems(s.dbPath());
                sb.append("  ").append(s.storeName()).append(" / ").append(s.hostId())
                        .append(" [").append(s.scope()).append("] — ").append(items).append(" item(s)\n");
            }
        }
        return ToolResult.success("blob_store: status", sb.toString());
    }

    private ToolResult doList(Path kompileHome) {
        BlobStoreConfig cfg = BlobStoreConfig.load(BlobStoreConfig.configFile(kompileHome));
        BlobStoreRegistry registry = new BlobStoreRegistry(kompileHome);
        if (cfg.stores.isEmpty()) {
            return ToolResult.success("blob_store: list", "No blob stores configured.");
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, BlobStoreConfig.StoreEntry> e : cfg.stores.entrySet()) {
            sb.append(formatStoreLine(e.getKey(), e.getValue(), cfg.defaultPush,
                    registry.hasStoredCredentials(e.getKey()))).append('\n');
        }
        return ToolResult.success("blob_store: list", sb.toString(), Map.of("count", cfg.stores.size()));
    }

    private ToolResult doAddOrConfigure(JsonNode params, Path kompileHome, boolean isAdd) throws IOException {
        Path cfgFile = BlobStoreConfig.configFile(kompileHome);
        BlobStoreConfig cfg = BlobStoreConfig.load(cfgFile);
        BlobStoreRegistry registry = new BlobStoreRegistry(kompileHome);

        // Top-level updates allowed with or without store name.
        if (params.has("host_id")) {
            cfg.hostId = BlobStoreConfig.sanitizeHostId(params.path("host_id").asText(""));
        }
        if (params.has("index_refresh_ttl_seconds")) {
            cfg.indexRefreshTtlSeconds = Math.max(0, params.path("index_refresh_ttl_seconds").asInt(60));
        }

        String name = params.path("name").asText("").trim();
        if (name.isEmpty()) {
            if (isAdd) {
                return ToolResult.error("Missing required 'name' for blob_store add.");
            }
            if (cfg.stores.size() == 1) {
                name = cfg.stores.keySet().iterator().next();
            } else if (cfg.defaultPush != null && cfg.stores.containsKey(cfg.defaultPush)) {
                name = cfg.defaultPush;
            } else if (params.has("host_id") || params.has("index_refresh_ttl_seconds")) {
                cfg.save(cfgFile);
                return ToolResult.success("blob_store: configure", "Updated top-level blob store settings in " + cfgFile);
            } else {
                name = "default";
            }
        }
        if (!BlobStoreConfig.isValidStoreName(name)) {
            return ToolResult.error("Invalid store name '" + name + "'. Use 1-64 alphanumeric/._- characters.");
        }

        BlobStoreConfig.StoreEntry entry = cfg.stores.get(name);
        if (isAdd && entry != null) {
            return ToolResult.error("Store '" + name + "' already exists. Use action=configure to modify it.");
        }
        if (entry == null) {
            entry = new BlobStoreConfig.StoreEntry();
            cfg.stores.put(name, entry);
        }

        if (params.has("provider")) {
            String p = params.path("provider").asText("").trim().toLowerCase(Locale.ROOT);
            if (!Set.of(BlobStoreConfig.PROVIDER_S3, BlobStoreConfig.PROVIDER_FILESYSTEM,
                    BlobStoreConfig.PROVIDER_KOMPILE_HTTP).contains(p)) {
                return ToolResult.error("Unsupported provider '" + p + "'. Use s3, filesystem, or kompile-http.");
            }
            entry.provider = p;
        }
        if (params.has("endpoint")) entry.endpoint = params.path("endpoint").asText("").trim();
        if (params.has("region")) entry.region = params.path("region").asText("").trim();
        if (params.has("bucket")) entry.bucket = params.path("bucket").asText("").trim();
        if (params.has("prefix")) entry.prefix = params.path("prefix").asText("").trim();
        if (params.has("path_style")) entry.pathStyle = params.path("path_style").asBoolean(true);
        if (params.has("local_path")) entry.localPath = params.path("local_path").asText("").trim();
        if (params.has("fingerprint")) entry.fingerprint = params.path("fingerprint").asText("").trim();
        if (params.has("secret_file")) entry.secretFile = params.path("secret_file").asText("").trim();
        if (params.has("use_env_credentials")) entry.useEnvCredentials = params.path("use_env_credentials").asBoolean(true);
        if (params.has("read_only")) entry.readOnly = params.path("read_only").asBoolean(false);
        if (params.has("auto_sync_on_gc")) entry.autoSyncOnGc = params.path("auto_sync_on_gc").asBoolean(false);
        if (params.has("evict_local_after_sync")) entry.evictLocalAfterSync = params.path("evict_local_after_sync").asBoolean(false);
        if (params.has("enabled")) entry.enabled = params.path("enabled").asBoolean(true);
        if (params.has("scopes") && params.path("scopes").isArray()) {
            List<String> scopes = new ArrayList<>();
            for (JsonNode n : params.path("scopes")) {
                String s = n.asText("").trim();
                if (!s.isEmpty()) scopes.add(s);
            }
            if (!scopes.isEmpty()) {
                entry.scopes = scopes;
            }
        }

        // Validate provider-specific required fields.
        if (BlobStoreConfig.PROVIDER_S3.equals(entry.provider) && (entry.bucket == null || entry.bucket.isBlank())) {
            return ToolResult.error("S3 store '" + name + "' requires 'bucket'.");
        }
        if (BlobStoreConfig.PROVIDER_FILESYSTEM.equals(entry.provider)
                && (entry.localPath == null || entry.localPath.isBlank())) {
            return ToolResult.error("Filesystem store '" + name + "' requires 'local_path'.");
        }
        if (BlobStoreConfig.PROVIDER_KOMPILE_HTTP.equals(entry.provider)
                && (entry.endpoint == null || entry.endpoint.isBlank())) {
            return ToolResult.error("kompile-http store '" + name + "' requires 'endpoint'.");
        }

        // Persist secrets exclusively in CredentialStore (~/.kompile/auth.json), never in blob-store.json.
        boolean savedSecret = false;
        if (params.has("access_key") || params.has("secret_key")) {
            registry.saveS3Credentials(name,
                    params.path("access_key").asText(null),
                    params.path("secret_key").asText(null));
            savedSecret = true;
        }
        if (params.has("token")) {
            registry.saveBearerToken(name, params.path("token").asText(null));
            savedSecret = true;
        }

        if (params.path("default_push").asBoolean(false)
                || (!entry.readOnly && (cfg.defaultPush == null || cfg.defaultPush.isBlank()))) {
            cfg.defaultPush = name;
        }

        cfg.save(cfgFile);
        StringBuilder out = new StringBuilder();
        out.append("Saved blob store '").append(name).append("' to ").append(cfgFile).append('\n');
        out.append("  ").append(formatStoreLine(name, entry, cfg.defaultPush,
                registry.hasStoredCredentials(name))).append('\n');
        if (savedSecret) {
            out.append("  Credentials saved privately to ").append(registry.credentialStore().getAuthPath())
                    .append(" (redacted).\n");
        }
        return ToolResult.success("blob_store: " + (isAdd ? "add" : "configure"), out.toString());
    }

    private ToolResult doRemove(JsonNode params, Path kompileHome) throws IOException {
        String name = params.path("name").asText("").trim();
        if (name.isEmpty()) {
            return ToolResult.error("Missing required 'name' for remove.");
        }
        Path cfgFile = BlobStoreConfig.configFile(kompileHome);
        BlobStoreConfig cfg = BlobStoreConfig.load(cfgFile);
        if (cfg.stores.remove(name) == null) {
            return ToolResult.error("Unknown blob store: " + name);
        }
        if (name.equals(cfg.defaultPush)) {
            cfg.defaultPush = cfg.stores.entrySet().stream()
                    .filter(e -> !e.getValue().readOnly)
                    .map(Map.Entry::getKey)
                    .findFirst().orElse(null);
        }
        cfg.save(cfgFile);
        boolean credsRemoved = false;
        if (params.path("remove_credentials").asBoolean(false)) {
            new BlobStoreRegistry(kompileHome).deleteCredentials(name);
            credsRemoved = true;
        }
        return ToolResult.success("blob_store: remove",
                "Removed store '" + name + "'" + (credsRemoved ? " and its stored credentials." : "."));
    }

    private ToolResult doTest(JsonNode params, Path kompileHome) throws IOException {
        BlobStoreConfig cfg = BlobStoreConfig.load(BlobStoreConfig.configFile(kompileHome));
        BlobStoreRegistry registry = new BlobStoreRegistry(kompileHome);
        String name = resolveTargetStore(params, cfg, false);
        if (name == null) {
            return ToolResult.error("No blob store configured to test.");
        }
        BlobStoreConfig.StoreEntry entry = cfg.stores.get(name);
        if (entry == null) {
            return ToolResult.error("Unknown blob store: " + name);
        }
        StringBuilder sb = new StringBuilder();
        try (ArchiveBlobStore store = registry.open(name, entry)) {
            List<ArchiveBlobStore.BlobMeta> manifests = store.list("manifests/");
            sb.append("Store '").append(name).append("' (").append(entry.provider).append("): list OK — ")
                    .append(manifests.size()).append(" manifest object(s) visible.\n");
            if (!store.isReadOnly() && !entry.readOnly) {
                Path probe = Files.createTempFile("kompile-blob-probe-", ".txt");
                try {
                    Files.writeString(probe, "kompile-probe", StandardCharsets.UTF_8);
                    String probeKey = ".kompile-probe";
                    store.put(probeKey, probe, null);
                    Optional<ArchiveBlobStore.BlobMeta> head = store.head(probeKey);
                    store.delete(probeKey);
                    if (head.isEmpty()) {
                        return ToolResult.error("Probe upload succeeded but HEAD returned not-found for " + name);
                    }
                    sb.append("Write/HEAD/DELETE probe OK.\n");
                } finally {
                    Files.deleteIfExists(probe);
                }
            } else {
                sb.append("Store is read-only; skipped write probe.\n");
            }
        }
        return ToolResult.success("blob_store: test (" + name + ")", sb.toString());
    }

    private ToolResult doSync(JsonNode params, Path kompileHome, Path workingDirectory) throws IOException {
        BlobStoreConfig cfg = BlobStoreConfig.load(BlobStoreConfig.configFile(kompileHome));
        BlobStoreRegistry registry = new BlobStoreRegistry(kompileHome);
        ArchiveBlobSyncService syncService = new ArchiveBlobSyncService(kompileHome, workingDirectory);
        boolean apply = params.path("apply").asBoolean(false);
        String direction = params.path("direction").asText("both");
        boolean evictFlag = params.path("evict_local").asBoolean(false);
        List<String> scopes = stringList(params.path("scopes"));

        String onlyName = params.path("name").asText("").trim();
        if (onlyName.isEmpty()) {
            onlyName = params.path("store").asText("").trim();
        }

        Map<String, BlobStoreConfig.StoreEntry> targets = new LinkedHashMap<>();
        if (!onlyName.isEmpty() && !"all".equalsIgnoreCase(onlyName)) {
            BlobStoreConfig.StoreEntry e = cfg.stores.get(onlyName);
            if (e == null) {
                return ToolResult.error("Unknown blob store: " + onlyName);
            }
            targets.put(onlyName, e);
        } else {
            for (Map.Entry<String, BlobStoreConfig.StoreEntry> e : cfg.stores.entrySet()) {
                if (e.getValue() != null && e.getValue().enabled) {
                    targets.put(e.getKey(), e.getValue());
                }
            }
        }
        if (targets.isEmpty()) {
            return ToolResult.error("No enabled blob stores configured. Add one with /blob-store add or /blob-store setup.");
        }

        StringBuilder sb = new StringBuilder();
        int totalUploaded = 0;
        int totalPulled = 0;
        List<String> allFailures = new ArrayList<>();

        for (Map.Entry<String, BlobStoreConfig.StoreEntry> t : targets.entrySet()) {
            String storeName = t.getKey();
            BlobStoreConfig.StoreEntry entry = t.getValue();
            boolean evict = evictFlag || entry.evictLocalAfterSync;
            try (ArchiveBlobStore store = registry.open(storeName, entry)) {
                ArchiveBlobSyncService.SyncSummary sum = syncService.sync(
                        storeName, store, cfg, entry, scopes, direction, evict, !apply);
                totalUploaded += sum.uploaded();
                totalPulled += sum.indexesPulled();
                allFailures.addAll(sum.failures());
                sb.append("[").append(storeName).append("] ")
                        .append(apply ? "uploaded=" : "would_upload=").append(sum.uploaded())
                        .append(" (").append(GcReport.formatBytes(sum.uploadedBytes())).append(")")
                        .append(", already_remote=").append(sum.skippedAlreadyRemote())
                        .append(", indexes_pulled=").append(sum.indexesPulled());
                if (sum.evictedLocally() > 0) {
                    sb.append(", ").append(apply ? "evicted=" : "would_evict=").append(sum.evictedLocally())
                            .append(" (").append(GcReport.formatBytes(sum.evictedBytes())).append(")");
                }
                sb.append('\n');
                for (String note : sum.notes()) {
                    sb.append("  ").append(note).append('\n');
                }
                for (String fail : sum.failures()) {
                    sb.append("  ERROR: ").append(fail).append('\n');
                }
            }
        }
        if (!apply) {
            sb.append("Dry run — pass apply=true (or --yes) to sync.\n");
        }
        return ToolResult.success("blob_store: sync" + (apply ? "" : " (dry run)"), sb.toString(),
                Map.of("uploaded", totalUploaded, "indexesPulled", totalPulled, "failures", allFailures.size()));
    }

    private ToolResult doSearch(JsonNode params, Path kompileHome, Path workingDirectory) throws IOException {
        String queryText = params.path("query").asText("").trim();
        if (queryText.isEmpty()) {
            return ToolResult.error("Missing required 'query' for blob_store search.");
        }
        BlobStoreConfig cfg = BlobStoreConfig.load(BlobStoreConfig.configFile(kompileHome));
        BlobStoreRegistry registry = new BlobStoreRegistry(kompileHome);
        ArchiveBlobSyncService syncService = new ArchiveBlobSyncService(kompileHome, workingDirectory);
        String storeFilter = params.path("store").asText("all").trim();
        boolean refresh = params.path("refresh").asBoolean(true);

        ArchiveIndexStore.Query q = new ArchiveIndexStore.Query(
                queryText,
                storeFilter,
                params.path("host").asText("").trim(),
                params.path("kind").asText("").trim(),
                params.path("scope").asText("all").trim(),
                params.path("session_id").asText("").trim(),
                params.path("agent").asText("").trim(),
                params.path("project").asText("").trim(),
                params.path("offset").asInt(0),
                params.path("limit").asInt(25));

        Map<String, ArchiveBlobStore> opened = new LinkedHashMap<>();
        try {
            if (refresh) {
                opened = registry.openStores(cfg, storeFilter);
            }
            ArchiveIndexStore.Page page = syncService.search(opened, cfg, q, refresh);
            if (page.hits().isEmpty()) {
                return ToolResult.success("blob_store: search",
                        "No matches across " + page.shardsSearched() + " cached index shard(s) for: " + queryText,
                        Map.of("count", 0, "shards", page.shardsSearched()));
            }
            StringBuilder sb = new StringBuilder();
            sb.append("Found ").append(page.hits().size()).append(" hit(s) across ")
                    .append(page.shardsSearched()).append(" shard(s):\n\n");
            for (ArchiveIndexStore.Hit h : page.hits()) {
                sb.append(String.format("  [%s/%s %s:%s] session=%s line=%d",
                        h.store(), h.host(), h.scope(), h.kind(), h.sessionId(), h.line()));
                if (!h.agent().isEmpty()) sb.append(" agent=").append(h.agent());
                if (!h.started().isEmpty()) sb.append(" started=").append(h.started());
                sb.append("\n    key: ").append(h.readKey()).append('\n');
                sb.append("    ").append(h.snippet().replace('\n', ' ')).append("\n\n");
            }
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("count", page.hits().size());
            meta.put("offset", page.offset());
            meta.put("shards", page.shardsSearched());
            if (page.nextOffset() != null) {
                meta.put("nextOffset", page.nextOffset());
                sb.append("More results available at offset=").append(page.nextOffset()).append('\n');
            }
            return ToolResult.success("blob_store: search", sb.toString(), meta);
        } finally {
            closeAll(opened);
        }
    }

    private ToolResult doRead(JsonNode params, Path kompileHome, Path workingDirectory) throws IOException {
        String keyOrSession = params.path("key").asText("").trim();
        if (keyOrSession.isEmpty()) {
            keyOrSession = params.path("session_id").asText("").trim();
        }
        if (keyOrSession.isEmpty()) {
            return ToolResult.error("Missing required 'key' or 'session_id' for blob_store read.");
        }
        BlobStoreConfig cfg = BlobStoreConfig.load(BlobStoreConfig.configFile(kompileHome));
        BlobStoreRegistry registry = new BlobStoreRegistry(kompileHome);
        ArchiveBlobSyncService syncService = new ArchiveBlobSyncService(kompileHome, workingDirectory);
        int offset = params.path("offset").asInt(1);
        int limit = params.path("limit").asInt(200);

        String requestedStore = params.path("store").asText("").trim();
        if (requestedStore.isEmpty()) {
            requestedStore = params.path("name").asText("").trim();
        }
        List<String> candidates = new ArrayList<>();
        if (!requestedStore.isEmpty() && !"all".equalsIgnoreCase(requestedStore)) {
            candidates.add(requestedStore);
        } else {
            for (Map.Entry<String, BlobStoreConfig.StoreEntry> e : cfg.stores.entrySet()) {
                if (e.getValue() != null && e.getValue().enabled) {
                    candidates.add(e.getKey());
                }
            }
        }
        if (candidates.isEmpty()) {
            return ToolResult.error("No configured blob stores to read from.");
        }

        IOException lastError = null;
        for (String storeName : candidates) {
            BlobStoreConfig.StoreEntry entry = cfg.stores.get(storeName);
            if (entry == null) {
                return ToolResult.error("Unknown blob store: " + storeName);
            }
            try (ArchiveBlobStore store = registry.open(storeName, entry)) {
                ArchiveBlobSyncService.ReadPage page = syncService.readRemote(storeName, store, keyOrSession, offset, limit);
                StringBuilder sb = new StringBuilder();
                sb.append("Source: ").append(page.storeName()).append(" :: ").append(page.key())
                        .append(" (lines ").append(page.offset()).append('-')
                        .append(page.offset() + page.lines().size() - 1)
                        .append(" of ").append(page.totalLines()).append(")\n\n");
                int lineNo = page.offset();
                for (String line : page.lines()) {
                    sb.append(lineNo++).append('\t').append(line).append('\n');
                }
                Map<String, Object> meta = new LinkedHashMap<>();
                meta.put("store", page.storeName());
                meta.put("key", page.key());
                meta.put("totalLines", page.totalLines());
                if (page.nextOffset() != null) {
                    meta.put("nextOffset", page.nextOffset());
                }
                return ToolResult.success("blob_store: read", sb.toString(), meta);
            } catch (IOException e) {
                lastError = e;
            }
        }
        return ToolResult.error("Could not read '" + keyOrSession + "': "
                + (lastError == null ? "not found" : lastError.getMessage()));
    }

    private ToolResult doRestore(JsonNode params, Path kompileHome, Path workingDirectory) throws IOException {
        String sessionId = params.path("session_id").asText("").trim();
        if (sessionId.isEmpty()) {
            return ToolResult.error("Missing required 'session_id' for restore.");
        }
        boolean apply = params.path("apply").asBoolean(false);
        BlobStoreConfig cfg = BlobStoreConfig.load(BlobStoreConfig.configFile(kompileHome));
        BlobStoreRegistry registry = new BlobStoreRegistry(kompileHome);
        ArchiveBlobSyncService syncService = new ArchiveBlobSyncService(kompileHome, workingDirectory);
        String name = resolveTargetStore(params, cfg, false);
        if (name == null) {
            return ToolResult.error("No blob store configured to restore from.");
        }
        BlobStoreConfig.StoreEntry entry = cfg.stores.get(name);
        if (entry == null) {
            return ToolResult.error("Unknown blob store: " + name);
        }
        try (ArchiveBlobStore store = registry.open(name, entry)) {
            ArchiveBlobSyncService.RestoreSummary sum = syncService.restoreSession(name, store, sessionId, !apply);
            String msg = (sum.dryRun() ? "Would restore " : "Restored ")
                    + "session '" + sum.sessionId() + "' from " + sum.storeName()
                    + " (" + sum.archiveKey() + ", " + GcReport.formatBytes(sum.bytes()) + ")."
                    + (sum.dryRun() ? " Pass apply=true (or --yes) to restore." : "");
            return ToolResult.success("blob_store: restore" + (sum.dryRun() ? " (dry run)" : ""), msg);
        }
    }

    private ToolResult doServe(JsonNode params, Path kompileHome) throws Exception {
        String serveAction = params.path("serve_action").asText("status").toLowerCase(Locale.ROOT);
        Path cfgFile = BlobStoreConfig.configFile(kompileHome);
        BlobStoreConfig cfg = BlobStoreConfig.load(cfgFile);

        switch (serveAction) {
            case "status" -> {
                Optional<BlobStoreHttpServer> srv = BlobStoreHttpServer.running(kompileHome);
                if (srv.isEmpty()) {
                    return ToolResult.success("blob_store: serve status",
                            "Harness blob store server is stopped.");
                }
                BlobStoreHttpServer.ServerInfo info = srv.get().info();
                return ToolResult.success("blob_store: serve status", formatServerInfo(info),
                        Map.of("running", true, "endpoint", info.endpoint(), "port", info.port(),
                                "fingerprint", info.fingerprint(), "tokenFile", info.tokenFile(),
                                "readOnly", info.readOnly()));
            }
            case "stop" -> {
                boolean stopped = BlobStoreHttpServer.stop(kompileHome);
                cfg.serve.enabled = false;
                cfg.save(cfgFile);
                return ToolResult.success("blob_store: serve stop",
                        stopped ? "Stopped harness blob store server." : "Harness blob store server was not running.");
            }
            case "start" -> {
                if (params.has("bind")) cfg.serve.bind = params.path("bind").asText("127.0.0.1").trim();
                if (params.has("port")) cfg.serve.port = params.path("port").asInt(BlobStoreConfig.DEFAULT_SERVE_PORT);
                if (params.has("read_only")) cfg.serve.readOnly = params.path("read_only").asBoolean(true);
                if (params.has("share_live_transcripts")) {
                    cfg.serve.shareLiveTranscripts = params.path("share_live_transcripts").asBoolean(true);
                }
                if (params.has("storage_path")) cfg.serve.storagePath = params.path("storage_path").asText("").trim();
                if (params.has("scopes") && params.path("scopes").isArray()) {
                    List<String> scopes = stringList(params.path("scopes"));
                    if (!scopes.isEmpty()) cfg.serve.scopes = scopes;
                }
                cfg.serve.enabled = true;
                cfg.save(cfgFile);
                BlobStoreHttpServer srv = BlobStoreHttpServer.start(kompileHome, cfg);
                BlobStoreHttpServer.ServerInfo info = srv.info();
                return ToolResult.success("blob_store: serve start", formatServerInfo(info),
                        Map.of("running", true, "endpoint", info.endpoint(), "port", info.port(),
                                "fingerprint", info.fingerprint(), "tokenFile", info.tokenFile(),
                                "readOnly", info.readOnly()));
            }
            default -> {
                return ToolResult.error("Unknown serve_action '" + serveAction + "'. Use start, stop, or status.");
            }
        }
    }

    private ToolResult doReset(JsonNode params, Path kompileHome) throws IOException {
        boolean apply = params.path("apply").asBoolean(false);
        boolean removeCreds = params.path("remove_credentials").asBoolean(false);
        Path cfgFile = BlobStoreConfig.configFile(kompileHome);
        BlobStoreConfig cfg = BlobStoreConfig.load(cfgFile);
        if (!apply) {
            return ToolResult.success("blob_store: reset (dry run)",
                    "Would clear " + cfg.stores.size() + " configured store(s) in " + cfgFile
                            + (removeCreds ? " and delete stored credentials" : "")
                            + ". Pass apply=true (or --yes) to apply.");
        }
        BlobStoreHttpServer.stop(kompileHome);
        if (removeCreds) {
            BlobStoreRegistry registry = new BlobStoreRegistry(kompileHome);
            for (String storeName : cfg.stores.keySet()) {
                registry.deleteCredentials(storeName);
            }
        }
        Files.deleteIfExists(cfgFile);
        return ToolResult.success("blob_store: reset",
                "Cleared blob store configuration" + (removeCreds ? " and credentials." : "."));
    }

    private static String resolveTargetStore(JsonNode params, BlobStoreConfig cfg, boolean writableOnly) {
        String name = params.path("name").asText("").trim();
        if (name.isEmpty()) name = params.path("store").asText("").trim();
        if (!name.isEmpty() && !"all".equalsIgnoreCase(name)) {
            return name;
        }
        if (cfg.defaultPush != null && cfg.stores.containsKey(cfg.defaultPush)) {
            return cfg.defaultPush;
        }
        for (Map.Entry<String, BlobStoreConfig.StoreEntry> e : cfg.stores.entrySet()) {
            if (e.getValue() != null && e.getValue().enabled && (!writableOnly || !e.getValue().readOnly)) {
                return e.getKey();
            }
        }
        return null;
    }

    private static String formatStoreLine(String name, BlobStoreConfig.StoreEntry e,
                                          String defaultPush, boolean hasStoredCreds) {
        StringBuilder sb = new StringBuilder();
        sb.append(name);
        if (name.equals(defaultPush)) sb.append(" [default]");
        if (!e.enabled) sb.append(" [disabled]");
        sb.append("  provider=").append(e.provider);
        if (BlobStoreConfig.PROVIDER_S3.equals(e.provider)) {
            sb.append(" bucket=").append(e.bucket);
            if (e.endpoint != null && !e.endpoint.isBlank()) sb.append(" endpoint=").append(e.endpoint);
            if (e.region != null && !e.region.isBlank()) sb.append(" region=").append(e.region);
            if (e.prefix != null && !e.prefix.isBlank()) sb.append(" prefix=").append(e.prefix);
        } else if (BlobStoreConfig.PROVIDER_FILESYSTEM.equals(e.provider)) {
            sb.append(" path=").append(e.localPath);
        } else if (BlobStoreConfig.PROVIDER_KOMPILE_HTTP.equals(e.provider)) {
            sb.append(" endpoint=").append(e.endpoint);
            if (e.fingerprint != null && !e.fingerprint.isBlank()) {
                sb.append(" pin=").append(e.fingerprint.substring(0, Math.min(12, e.fingerprint.length()))).append("...");
            }
        }
        sb.append(e.readOnly ? " [ro]" : " [rw]");
        if (e.autoSyncOnGc) sb.append(" [auto-gc]");
        if (hasStoredCreds) sb.append(" [auth:stored]");
        else if (e.secretFile != null && !e.secretFile.isBlank()) sb.append(" [auth:file]");
        else if (e.useEnvCredentials) sb.append(" [auth:env]");
        return sb.toString();
    }

    private static String formatServerInfo(BlobStoreHttpServer.ServerInfo info) {
        return "Harness blob store server running:\n"
                + "  Endpoint:    " + info.endpoint() + "\n"
                + "  Bind:        " + info.bind() + ":" + info.port() + "\n"
                + "  Mode:        " + (info.readOnly() ? "read-only (transcript/archive sharing)" : "writable") + "\n"
                + "  Fingerprint: " + info.fingerprint() + "\n"
                + "  Token file:  " + info.tokenFile() + "\n"
                + "Attach from another harness:\n"
                + "  /blob-store add <name> provider=kompile-http endpoint=" + info.endpoint()
                + " fingerprint=" + info.fingerprint() + " secret_file=<copied-token-file> --read-only\n";
    }

    private static void closeAll(Map<String, ArchiveBlobStore> stores) {
        for (ArchiveBlobStore s : stores.values()) {
            try {
                s.close();
            } catch (IOException ignored) {
                // Best-effort close.
            }
        }
    }

    private static void putTypedOption(ObjectNode params, String key, String value) {
        switch (key) {
            case "path_style", "read_only", "default_push", "auto_sync_on_gc",
                    "evict_local_after_sync", "enabled", "use_env_credentials",
                    "share_live_transcripts" -> params.put(key, Boolean.parseBoolean(value));
            case "port", "index_refresh_ttl_seconds" -> params.put(key, parseIntSafe(value, 0));
            case "scopes" -> addCsvArray(params, "scopes", value);
            case "path" -> params.put("local_path", value);
            default -> params.put(key, value);
        }
    }

    private static void addCsvArray(ObjectNode params, String field, String csv) {
        ArrayNode arr = params.putArray(field);
        for (String part : csv.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                arr.add(trimmed);
            }
        }
    }

    private static List<String> tokenize(String rest) {
        List<String> out = new ArrayList<>();
        if (rest == null || rest.isBlank()) {
            return out;
        }
        StringBuilder cur = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < rest.length(); i++) {
            char c = rest.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                } else {
                    cur.append(c);
                }
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (Character.isWhitespace(c)) {
                if (!cur.isEmpty()) {
                    out.add(cur.toString());
                    cur.setLength(0);
                }
            } else {
                cur.append(c);
            }
        }
        if (!cur.isEmpty()) {
            out.add(cur.toString());
        }
        return out;
    }

    private static int parseIntSafe(String s, int fallback) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception ignored) {
            return fallback;
        }
    }

    private static List<String> stringList(JsonNode node) {
        List<String> out = new ArrayList<>();
        if (node != null && node.isArray()) {
            for (JsonNode n : node) {
                String v = n.asText("").trim();
                if (!v.isEmpty()) out.add(v);
            }
        }
        return out;
    }

    private static void addStringProp(ObjectNode props, String name, String desc) {
        ObjectNode p = props.putObject(name);
        p.put("type", "string");
        p.put("description", desc);
    }

    private static void addBooleanProp(ObjectNode props, String name, String desc) {
        ObjectNode p = props.putObject(name);
        p.put("type", "boolean");
        p.put("description", desc);
    }

    private static void addIntegerProp(ObjectNode props, String name, String desc) {
        ObjectNode p = props.putObject(name);
        p.put("type", "integer");
        p.put("description", desc);
    }

    private static void addArrayProp(ObjectNode props, String name, String desc) {
        ObjectNode p = props.putObject(name);
        p.put("type", "array");
        p.put("description", desc);
        p.putObject("items").put("type", "string");
    }
}
