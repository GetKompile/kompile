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
package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.install.ArtifactSourceCatalog;
import ai.kompile.cli.main.sources.HarnessComponent;
import ai.kompile.cli.main.sources.HarnessSourceConfig;
import ai.kompile.cli.main.sources.HarnessSourceService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Unified MCP tool ({@code sources}) and shared {@code /sources} + {@code kompile sources} command
 * surface for mixing TLS peers, blob stores (S3/R2/MinIO, filesystem, kompile-http), local/shared
 * directories, and external CLI harness transcript stores to read, write, search, pull, and push
 * agent harness components (memories, transcripts, skills, roles, prompts, agents, portable config).
 */
public final class SourcesTool implements CliTool {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    private static final Set<String> ACTIONS = Set.of(
            "status", "list", "discover", "add", "configure", "remove", "auto_attach",
            "test", "search", "items", "read", "write", "delete", "pull", "push",
            "catalog", "install", "publish");

    private static final Set<String> READ_ONLY_ACTIONS = Set.of(
            "status", "list", "discover", "test", "search", "items", "read", "catalog");

    private static final Set<String> DRY_RUN_CAPABLE_ACTIONS = Set.of(
            "auto_attach", "pull", "push", "install", "publish");

    public static final String COMMAND_HELP = """
            /sources                                                           show configured sources & discovered backends
            /sources list                                                      list configured sources
            /sources discover                                                  discover peers, blob stores & external harnesses
            /sources auto-attach [--yes]                                       attach all discovered peers, blob stores & harnesses
            /sources add <name> type=peer|blob-store|github-releases|github-repo|local-dir|external-harness|integration ref=<target> [mode=read-write|read-only] [components=memories,skills,...] [priority=N] [prefix=...]
            /sources add <name> type=github-repo ref=<owner>/<repo>[@<branch|tag|sha>][:<subdir>] [credential=<github credential>] [components=...]
                                                                               read a GitHub repo's files (project-scoped: <project>/.kompile/config/sources.json)
            /sources config <name> [enabled=true|false] [mode=...] [components=...] [priority=N] [prefix=...] [auto_search=true|false] [credential=...]
            /sources remove <name>                                             remove a configured source
            /sources test [<name>]                                             test connectivity and readability/writability
            /sources catalog <source> [--kind all|local-runtime|backend-libs|extension|distribution]
                                                                               list installable runtimes, backend libs & extensions in a source
            /sources install <source> [artifactId] [--kind ...] [--backend ...] [--replace] [--yes]
                                                                               install a local-runtime, backend-libs, extension or dist from a source
            /sources publish <source> <file> --kind local-runtime|backend-libs|extension|distribution [--version ...] [--name ...] [--platform ...] [--backend ...] [--yes]
                                                                               publish an artifact + SHA-256 sidecar to a writable source
            /sources search <query> [--component memories,transcripts,...] [--source <name>|all] [--no-local] [--limit N]
            /sources items <source> <component> [--prefix ...]                 list items in a source component
            /sources read <source> <component> <path> [--offset N] [--limit M] page an item from any source
            /sources write <source> <component> <path> --file <path>|--content <text> --yes
            /sources delete <source> <component> <path> --yes                  delete an item from a writable source
            /sources pull <source> [--components memories,skills,...] [--yes]  pull/import components into local Kompile home (project sources: into <project>/.kompile)
            /sources push <source> [--components memories,skills,...] [--yes]  push/export local components to a writable source""";

    public record Command(ObjectNode params, String message, boolean dryRunNotice, boolean jsonOutput) {
        public boolean runs() {
            return params != null;
        }

        public boolean changes() {
            if (params == null) return false;
            String action = params.path("action").asText("");
            if (READ_ONLY_ACTIONS.contains(action)) return false;
            if (DRY_RUN_CAPABLE_ACTIONS.contains(action)) {
                return !params.path("dryRun").asBoolean(true);
            }
            return true;
        }
    }

    @Override
    public String id() {
        return "sources";
    }

    @Override
    public String permissionKey() {
        return "edit";
    }

    @Override
    public String description() {
        return "Unified multi-source system for reading, writing, searching, pulling, pushing, and installing agent harness components, "
                + "local runtimes, backend libraries, and process extensions across mixed TLS peers, blob stores (S3/R2/MinIO, filesystem, kompile-http), "
                + "GitHub Releases (owner/repo), local/shared directories, and external CLI harnesses. "
                + "action=status|list|discover|auto_attach|add|configure|remove|test|catalog|install|publish|search|items|read|write|delete|pull|push. "
                + "Read/search/list/catalog actions are read-only and available to delegated children. "
                + "Mutating actions (add, configure, remove, write, delete, and auto_attach/pull/push/install/publish with dryRun=false) require confirmed=true.";
    }

    @Override
    public String compactHint() {
        return "Mix peers, blob stores (S3/HTTP/FS), GitHub Releases, local dirs & external harnesses for memories, skills, configs, local runtimes & extensions.";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectNode schema = MAPPER.createObjectNode().put("type", "object").put("additionalProperties", false);
        ObjectNode props = schema.putObject("properties");

        ArrayNode actEnum = props.putObject("action").put("type", "string").putArray("enum");
        ACTIONS.stream().sorted().forEach(actEnum::add);

        props.putObject("name").put("type", "string").put("description", "Source identifier (for add/configure/remove/test)");
        props.putObject("source").put("type", "string").put("description", "Source id or 'all' / 'local' (for search/items/read/write/delete/pull/push/catalog/install/publish)");
        props.putObject("type").put("type", "string")
                .put("description", "For action=add: peer|blob-store|github-releases|github-repo|local-dir|external-harness|integration");
        props.putObject("credential").put("type", "string")
                .put("description", "For github-repo add/configure: name of a stored github credential (default: the active one, then GITHUB_TOKEN/GH_TOKEN; public repos need none)");
        props.putObject("ref").put("type", "string")
                .put("description", "For action=add: peer name, blob store name, GitHub owner/repo (github-repo: <owner>/<repo>[@<ref>][:<subdir>]), local directory path, external harness adapter id, or integration ref (<provider>[:<locator>] e.g. obsidian:work, reddit:r/LocalLLaMA, notion:<page-or-db-id>)");
        props.putObject("mode").put("type", "string")
                .put("description", "Access mode: read-write (default), read-only, or write-only");
        props.putObject("enabled").put("type", "boolean");
        props.putObject("priority").put("type", "integer").put("description", "Lower priority numbers are queried first (default 100)");
        props.putObject("prefix").put("type", "string").put("description", "Optional namespace/key prefix");
        props.putObject("autoIncludeInSearch").put("type", "boolean");
        props.putObject("description").put("type", "string");
        props.putObject("component").put("type", "string")
                .put("description", "Component family: memories|transcripts|skills|roles|prompts|provider-skills|agents|config|extensions");
        props.putObject("components").put("type", "array").putObject("items").put("type", "string");
        props.putObject("defaultWriteFor").put("type", "array").putObject("items").put("type", "string");
        props.putObject("query").put("type", "string").put("description", "For action=search: search query");
        props.putObject("includeLocal").put("type", "boolean").put("description", "For action=search: also search local Kompile home (default true)");
        props.putObject("path").put("type", "string").put("description", "Relative item path within component (for read/write/delete)");
        props.putObject("paths").put("type", "array").putObject("items").put("type", "string");
        props.putObject("content").put("type", "string").put("description", "UTF-8 text content for action=write");
        props.putObject("localFile").put("type", "string").put("description", "Local file path for action=write or action=publish");
        props.putObject("kind").put("type", "string").put("description", "Artifact kind for catalog/install/publish: all|local-runtime|backend-libs|extension|distribution");
        props.putObject("artifactId").put("type", "string").put("description", "Optional artifact id or name for action=install");
        props.putObject("artifactName").put("type", "string").put("description", "Optional extension/artifact name for action=publish");
        props.putObject("version").put("type", "string").put("description", "Optional artifact version for action=publish");
        props.putObject("platform").put("type", "string").put("description", "Optional platform tag (e.g. linux-x86_64, any) for action=publish");
        props.putObject("backend").put("type", "string").put("description", "Optional backend profile (e.g. auto, cpu, cuda-12.9, zluda) for install/publish");
        props.putObject("replace").put("type", "boolean").put("description", "Replace existing extension or runtime version on action=install");
        props.putObject("installDir").put("type", "string").put("description", "Optional Kompile install root override for action=catalog/install");
        props.putObject("offset").put("type", "integer").put("description", "1-based start line for action=read");
        props.putObject("limit").put("type", "integer").put("description", "Max hits (search) or max lines (read)");
        props.putObject("dryRun").put("type", "boolean").put("description", "For auto_attach/pull/push/install/publish: preview without writing (default true)");
        props.putObject("confirmed").put("type", "boolean").put("description", "Required true for mutating actions");
        props.putObject("format").put("type", "string").put("description", "Output format: json (default) or text");

        schema.putArray("required").add("action");
        return schema;
    }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) throws ToolExecutionException {
        return executeWithHome(params, context, KompileHome.homeDirectory().toPath());
    }

    public ToolResult executeWithHome(JsonNode params, ToolContext context, Path kompileHome) throws ToolExecutionException {
        if (params == null || !params.isObject()) {
            return ToolResult.error("Parameters must be a JSON object.");
        }
        String action = params.path("action").asText("").trim().toLowerCase(Locale.ROOT);
        if (!ACTIONS.contains(action)) {
            return ToolResult.error("Unknown sources action: " + action
                    + " (expected: " + String.join(", ", ACTIONS.stream().sorted().toList()) + ")");
        }
        boolean dryRun = params.path("dryRun").asBoolean(true);
        boolean isWrite = !READ_ONLY_ACTIONS.contains(action)
                && !(DRY_RUN_CAPABLE_ACTIONS.contains(action) && dryRun);
        if (isWrite && context.isSupervisedChild()) {
            return ToolResult.error("Delegated children cannot modify Kompile sources or write remote harness components.");
        }
        context.checkPermission(isWrite ? "edit" : "webfetch", "Sources: " + action);

        boolean confirmed = params.path("confirmed").asBoolean(false);
        if (isWrite && !confirmed) {
            return ToolResult.error("Explicit operator authorization required: pass confirmed=true for action=" + action + ".");
        }

        HarnessSourceService svc = new HarnessSourceService(kompileHome, context.getWorkingDirectory());
        try {
            ObjectNode result = switch (action) {
                case "status", "list" -> svc.status();
                case "discover" -> svc.discover();
                case "auto_attach" -> svc.autoAttach(dryRun, confirmed);
                case "add" -> svc.addSource(
                        params.path("name").asText("").trim(),
                        params.path("type").asText("").trim(),
                        params.path("ref").asText("").trim(),
                        params.path("mode").asText(HarnessSourceConfig.MODE_READ_WRITE),
                        stringList(params.path("components")),
                        params.has("priority") ? params.path("priority").asInt(100) : null,
                        params.path("prefix").asText(""),
                        params.has("autoIncludeInSearch") ? params.path("autoIncludeInSearch").asBoolean(true) : null,
                        stringList(params.path("defaultWriteFor")),
                        params.hasNonNull("description") ? params.path("description").asText() : null,
                        params.hasNonNull("credential") ? params.path("credential").asText() : null);
                case "configure" -> svc.configureSource(
                        params.path("name").asText(params.path("source").asText("")).trim(), params);
                case "remove" -> svc.removeSource(
                        params.path("name").asText(params.path("source").asText("")).trim());
                case "test" -> svc.test(params.path("name").asText(params.path("source").asText("all")).trim());
                case "search" -> {
                    List<String> comps = stringList(params.path("components"));
                    if (comps.isEmpty() && !params.path("component").asText("").isBlank()) {
                        comps = List.of(params.path("component").asText("").trim());
                    }
                    yield svc.search(
                            params.path("query").asText(""),
                            comps.isEmpty() ? HarnessComponent.defaultSet() : HarnessComponent.parseSet(comps),
                            params.path("source").asText("all"),
                            params.path("includeLocal").asBoolean(true),
                            false,
                            params.path("limit").asInt(25));
                }
                case "items" -> svc.listItems(
                        requireSource(params),
                        HarnessComponent.parse(params.path("component").asText("")),
                        params.path("prefix").asText(""),
                        params.path("query").asText(""),
                        params.path("offset").asInt(0),
                        params.path("limit").asInt(0));
                case "read" -> svc.read(
                        requireSource(params),
                        HarnessComponent.parse(params.path("component").asText("")),
                        params.path("path").asText(""),
                        params.path("offset").asInt(1),
                        params.path("limit").asInt(200));
                case "write" -> {
                    String content = params.has("content") ? params.path("content").asText("") : null;
                    if (content == null && !params.path("localFile").asText("").isBlank()) {
                        Path file = Path.of(params.path("localFile").asText().trim());
                        if (!file.isAbsolute() && context.getWorkingDirectory() != null) {
                            file = context.getWorkingDirectory().resolve(file).normalize();
                        }
                        content = Files.readString(file, StandardCharsets.UTF_8);
                    }
                    if (content == null) {
                        throw new IllegalArgumentException("Either content or localFile is required for action=write.");
                    }
                    yield svc.write(
                            requireSource(params),
                            HarnessComponent.parse(params.path("component").asText("")),
                            params.path("path").asText(""),
                            content);
                }
                case "delete" -> svc.deleteItem(
                        requireSource(params),
                        HarnessComponent.parse(params.path("component").asText("")),
                        params.path("path").asText(""));
                case "pull" -> {
                    List<String> comps = stringList(params.path("components"));
                    if (comps.isEmpty() && !params.path("component").asText("").isBlank()) {
                        comps = List.of(params.path("component").asText("").trim());
                    }
                    yield svc.pull(
                            requireSource(params),
                            comps.isEmpty() ? null : HarnessComponent.parseSet(comps),
                            stringList(params.path("paths")),
                            dryRun,
                            confirmed);
                }
                case "push" -> {
                    List<String> comps = stringList(params.path("components"));
                    if (comps.isEmpty() && !params.path("component").asText("").isBlank()) {
                        comps = List.of(params.path("component").asText("").trim());
                    }
                    yield svc.push(
                            requireSource(params),
                            comps.isEmpty() ? null : HarnessComponent.parseSet(comps),
                            stringList(params.path("paths")),
                            dryRun,
                            confirmed);
                }
                case "catalog" -> ArtifactSourceCatalog.listCatalog(
                        kompileHome,
                        resolveInstallRoot(params, kompileHome),
                        requireSource(params),
                        params.path("kind").asText("all"));
                case "install" -> ArtifactSourceCatalog.installFromSource(
                        kompileHome,
                        resolveInstallRoot(params, kompileHome),
                        requireSource(params),
                        params.path("artifactId").asText("").trim(),
                        params.path("kind").asText("all"),
                        params.path("backend").asText("auto"),
                        params.path("replace").asBoolean(false),
                        dryRun);
                case "publish" -> {
                    String localFileStr = params.path("localFile").asText("").trim();
                    if (localFileStr.isEmpty()) {
                        throw new IllegalArgumentException("localFile is required for action=publish.");
                    }
                    Path file = Path.of(localFileStr);
                    if (!file.isAbsolute() && context.getWorkingDirectory() != null) {
                        file = context.getWorkingDirectory().resolve(file).normalize();
                    }
                    yield ArtifactSourceCatalog.publishToSource(
                            kompileHome,
                            requireSource(params),
                            file,
                            params.path("kind").asText(""),
                            params.path("version").asText(""),
                            params.path("artifactName").asText(""),
                            params.path("platform").asText(""),
                            params.path("backend").asText(""),
                            dryRun);
                }
                default -> throw new IllegalArgumentException("Unknown action: " + action);
            };

            String format = params.path("format").asText("json");
            String rendered;
            if ("text".equalsIgnoreCase(format)) {
                rendered = switch (action) {
                    case "status", "list" -> HarnessSourceService.formatStatusText(result);
                    case "search" -> HarnessSourceService.formatSearchText(result);
                    case "read" -> result.path("content").asText("");
                    case "catalog" -> ArtifactSourceCatalog.formatCatalogText(result);
                    case "install", "publish" -> formatArtifactActionText(result);
                    default -> result.toPrettyString();
                };
            } else {
                rendered = result.toPrettyString();
            }
            return result.path("ok").asBoolean(false)
                    ? ToolResult.success("sources: " + action, rendered)
                    : ToolResult.error(rendered);
        } catch (Exception e) {
            return ToolResult.error("Sources " + action + " failed: "
                    + (e.getMessage() != null ? e.getMessage() : e.toString()));
        }
    }

    /** Shared grammar parser for {@code /sources}, {@code kompile sources}, and web chat {@code /sources}. */
    public static Command parseCommand(String rest) {
        List<String> tokens = tokenize(rest);
        boolean jsonFlag = false;
        List<String> cleaned = new ArrayList<>(tokens.size());
        for (String t : tokens) {
            if ("--json".equals(t)) {
                jsonFlag = true;
            } else {
                cleaned.add(t);
            }
        }
        String sub = cleaned.isEmpty() ? "" : cleaned.get(0).toLowerCase(Locale.ROOT);
        ObjectNode params = MAPPER.createObjectNode();
        if (!jsonFlag) {
            params.put("format", "text");
        }

        switch (sub) {
            case "", "status" -> {
                params.put("action", "status");
                return new Command(params, null, false, jsonFlag);
            }
            case "list", "ls" -> {
                params.put("action", "list");
                return new Command(params, null, false, jsonFlag);
            }
            case "discover" -> {
                params.put("action", "discover");
                return new Command(params, null, false, jsonFlag);
            }
            case "help", "-h", "--help" -> {
                return new Command(null, COMMAND_HELP, false, jsonFlag);
            }
            case "auto-attach", "auto_attach" -> {
                boolean yes = cleaned.contains("--yes") || cleaned.contains("-y");
                params.put("action", "auto_attach").put("dryRun", !yes).put("confirmed", yes);
                return new Command(params, null, !yes, jsonFlag);
            }
            case "add" -> {
                if (cleaned.size() < 2) {
                    return new Command(null, "Usage: /sources add <name> type=peer|blob-store|github-releases|github-repo|local-dir|external-harness|integration ref=<target> [mode=...] [components=...] [credential=...]", false, jsonFlag);
                }
                params.put("action", "add").put("name", cleaned.get(1)).put("confirmed", true);
                parseKeyValues(cleaned, 2, params);
                return new Command(params, null, false, jsonFlag);
            }
            case "config", "configure" -> {
                if (cleaned.size() < 2) {
                    return new Command(null, "Usage: /sources config <name> [enabled=true|false] [mode=...] [components=...] [priority=N]", false, jsonFlag);
                }
                params.put("action", "configure").put("name", cleaned.get(1)).put("confirmed", true);
                parseKeyValues(cleaned, 2, params);
                return new Command(params, null, false, jsonFlag);
            }
            case "remove", "rm", "delete-source" -> {
                if (cleaned.size() < 2) {
                    return new Command(null, "Usage: /sources remove <name>", false, jsonFlag);
                }
                params.put("action", "remove").put("name", cleaned.get(1)).put("confirmed", true);
                return new Command(params, null, false, jsonFlag);
            }
            case "test" -> {
                params.put("action", "test");
                if (cleaned.size() >= 2) {
                    params.put("name", cleaned.get(1));
                }
                return new Command(params, null, false, jsonFlag);
            }
            case "search" -> {
                params.put("action", "search");
                List<String> queryParts = new ArrayList<>();
                for (int i = 1; i < cleaned.size(); i++) {
                    String t = cleaned.get(i);
                    if (("--component".equals(t) || "--components".equals(t)) && i + 1 < cleaned.size()) {
                        addCsvArray(params, "components", cleaned.get(++i));
                    } else if ("--source".equals(t) && i + 1 < cleaned.size()) {
                        params.put("source", cleaned.get(++i));
                    } else if ("--limit".equals(t) && i + 1 < cleaned.size()) {
                        params.put("limit", Integer.parseInt(cleaned.get(++i)));
                    } else if ("--no-local".equals(t)) {
                        params.put("includeLocal", false);
                    } else {
                        queryParts.add(t);
                    }
                }
                if (queryParts.isEmpty()) {
                    return new Command(null, "Usage: /sources search <query> [--component memories,skills,...] [--source NAME|all] [--no-local]", false, jsonFlag);
                }
                params.put("query", String.join(" ", queryParts));
                return new Command(params, null, false, jsonFlag);
            }
            case "items", "browse" -> {
                if (cleaned.size() < 3) {
                    return new Command(null, "Usage: /sources items <source> <component> [--prefix ...] [--query ...] [--offset N] [--limit M]", false, jsonFlag);
                }
                params.put("action", "items").put("source", cleaned.get(1)).put("component", cleaned.get(2));
                for (int i = 3; i < cleaned.size(); i++) {
                    String tok = cleaned.get(i);
                    if ("--prefix".equals(tok) && i + 1 < cleaned.size()) {
                        params.put("prefix", cleaned.get(++i));
                    } else if ("--query".equals(tok) && i + 1 < cleaned.size()) {
                        params.put("query", cleaned.get(++i));
                    } else if ("--offset".equals(tok) && i + 1 < cleaned.size()) {
                        params.put("offset", Integer.parseInt(cleaned.get(++i)));
                    } else if ("--limit".equals(tok) && i + 1 < cleaned.size()) {
                        params.put("limit", Integer.parseInt(cleaned.get(++i)));
                    }
                }
                return new Command(params, null, false, jsonFlag);
            }
            case "read", "get" -> {
                if (cleaned.size() < 4) {
                    return new Command(null, "Usage: /sources read <source> <component> <path> [--offset N] [--limit M]", false, jsonFlag);
                }
                params.put("action", "read")
                        .put("source", cleaned.get(1))
                        .put("component", cleaned.get(2))
                        .put("path", cleaned.get(3));
                for (int i = 4; i < cleaned.size(); i++) {
                    String t = cleaned.get(i);
                    if ("--offset".equals(t) && i + 1 < cleaned.size()) params.put("offset", Integer.parseInt(cleaned.get(++i)));
                    else if ("--limit".equals(t) && i + 1 < cleaned.size()) params.put("limit", Integer.parseInt(cleaned.get(++i)));
                }
                return new Command(params, null, false, jsonFlag);
            }
            case "write", "put" -> {
                if (cleaned.size() < 4) {
                    return new Command(null, "Usage: /sources write <source> <component> <path> --file <local>|--content <text> --yes", false, jsonFlag);
                }
                boolean yes = false;
                params.put("action", "write")
                        .put("source", cleaned.get(1))
                        .put("component", cleaned.get(2))
                        .put("path", cleaned.get(3));
                for (int i = 4; i < cleaned.size(); i++) {
                    String t = cleaned.get(i);
                    if ("--file".equals(t) && i + 1 < cleaned.size()) params.put("localFile", cleaned.get(++i));
                    else if ("--content".equals(t) && i + 1 < cleaned.size()) params.put("content", cleaned.get(++i));
                    else if ("--yes".equals(t) || "-y".equals(t)) yes = true;
                }
                params.put("confirmed", yes);
                return new Command(params, null, !yes, jsonFlag);
            }
            case "delete" -> {
                if (cleaned.size() < 4) {
                    return new Command(null, "Usage: /sources delete <source> <component> <path> --yes", false, jsonFlag);
                }
                boolean yes = cleaned.contains("--yes") || cleaned.contains("-y");
                params.put("action", "delete")
                        .put("source", cleaned.get(1))
                        .put("component", cleaned.get(2))
                        .put("path", cleaned.get(3))
                        .put("confirmed", yes);
                return new Command(params, null, !yes, jsonFlag);
            }
            case "pull", "import" -> {
                if (cleaned.size() < 2) {
                    return new Command(null, "Usage: /sources pull <source> [--components memories,skills,...] [--paths a,b] [--yes]", false, jsonFlag);
                }
                return parseTransfer("pull", cleaned, params, jsonFlag);
            }
            case "push", "export" -> {
                if (cleaned.size() < 2) {
                    return new Command(null, "Usage: /sources push <source> [--components memories,skills,...] [--paths a,b] [--yes]", false, jsonFlag);
                }
                return parseTransfer("push", cleaned, params, jsonFlag);
            }
            case "catalog", "artifacts", "releases" -> {
                if (cleaned.size() < 2) {
                    return new Command(null, "Usage: /sources catalog <source> [--kind all|local-runtime|backend-libs|extension|distribution]", false, jsonFlag);
                }
                params.put("action", "catalog").put("source", cleaned.get(1));
                for (int i = 2; i < cleaned.size(); i++) {
                    String t = cleaned.get(i);
                    if ("--kind".equals(t) && i + 1 < cleaned.size()) {
                        params.put("kind", cleaned.get(++i));
                    } else if ("--dir".equals(t) && i + 1 < cleaned.size()) {
                        params.put("installDir", cleaned.get(++i));
                    }
                }
                return new Command(params, null, false, jsonFlag);
            }
            case "install" -> {
                if (cleaned.size() < 2) {
                    return new Command(null, "Usage: /sources install <source> [artifactId] [--kind local-runtime|backend-libs|extension|distribution] [--backend auto|cpu|cuda-12.9|...] [--replace] [--yes]", false, jsonFlag);
                }
                boolean yes = false;
                params.put("action", "install").put("source", cleaned.get(1));
                for (int i = 2; i < cleaned.size(); i++) {
                    String t = cleaned.get(i);
                    if ("--kind".equals(t) && i + 1 < cleaned.size()) {
                        params.put("kind", cleaned.get(++i));
                    } else if ("--backend".equals(t) && i + 1 < cleaned.size()) {
                        params.put("backend", cleaned.get(++i));
                    } else if ("--artifact".equals(t) && i + 1 < cleaned.size()) {
                        params.put("artifactId", cleaned.get(++i));
                    } else if ("--dir".equals(t) && i + 1 < cleaned.size()) {
                        params.put("installDir", cleaned.get(++i));
                    } else if ("--replace".equals(t) || "--force".equals(t)) {
                        params.put("replace", true);
                    } else if ("--yes".equals(t) || "-y".equals(t)) {
                        yes = true;
                    } else if (!t.startsWith("-") && !params.has("artifactId")) {
                        params.put("artifactId", t);
                    }
                }
                params.put("dryRun", !yes).put("confirmed", yes);
                return new Command(params, null, !yes, jsonFlag);
            }
            case "publish", "upload" -> {
                if (cleaned.size() < 3) {
                    return new Command(null, "Usage: /sources publish <source> <localFile> --kind local-runtime|backend-libs|extension|distribution [--version ...] [--name ...] [--platform ...] [--backend ...] [--yes]", false, jsonFlag);
                }
                boolean yes = false;
                params.put("action", "publish")
                        .put("source", cleaned.get(1))
                        .put("localFile", cleaned.get(2));
                for (int i = 3; i < cleaned.size(); i++) {
                    String t = cleaned.get(i);
                    if ("--kind".equals(t) && i + 1 < cleaned.size()) {
                        params.put("kind", cleaned.get(++i));
                    } else if ("--version".equals(t) && i + 1 < cleaned.size()) {
                        params.put("version", cleaned.get(++i));
                    } else if ("--name".equals(t) && i + 1 < cleaned.size()) {
                        params.put("artifactName", cleaned.get(++i));
                    } else if ("--platform".equals(t) && i + 1 < cleaned.size()) {
                        params.put("platform", cleaned.get(++i));
                    } else if ("--backend".equals(t) && i + 1 < cleaned.size()) {
                        params.put("backend", cleaned.get(++i));
                    } else if ("--yes".equals(t) || "-y".equals(t)) {
                        yes = true;
                    }
                }
                params.put("dryRun", !yes).put("confirmed", yes);
                return new Command(params, null, !yes, jsonFlag);
            }
            default -> {
                return new Command(null, "Unknown /sources subcommand '" + sub + "'.\n\n" + COMMAND_HELP, false, jsonFlag);
            }
        }
    }

    private static Command parseTransfer(String action, List<String> cleaned, ObjectNode params, boolean jsonFlag) {
        boolean yes = false;
        params.put("action", action).put("source", cleaned.get(1));
        for (int i = 2; i < cleaned.size(); i++) {
            String t = cleaned.get(i);
            if (("--components".equals(t) || "--component".equals(t)) && i + 1 < cleaned.size()) {
                addCsvArray(params, "components", cleaned.get(++i));
            } else if ("--paths".equals(t) && i + 1 < cleaned.size()) {
                addCsvArray(params, "paths", cleaned.get(++i));
            } else if ("--yes".equals(t) || "-y".equals(t)) {
                yes = true;
            }
        }
        params.put("dryRun", !yes).put("confirmed", yes);
        return new Command(params, null, !yes, jsonFlag);
    }

    private static void parseKeyValues(List<String> tokens, int start, ObjectNode params) {
        for (int i = start; i < tokens.size(); i++) {
            String tok = tokens.get(i);
            if ("--read-only".equals(tok) || "--readonly".equals(tok)) {
                params.put("mode", HarnessSourceConfig.MODE_READ_ONLY);
            } else if ("--read-write".equals(tok) || "--writable".equals(tok)) {
                params.put("mode", HarnessSourceConfig.MODE_READ_WRITE);
            } else if ("--disabled".equals(tok)) {
                params.put("enabled", false);
            } else if ("--enabled".equals(tok)) {
                params.put("enabled", true);
            } else if (tok.contains("=")) {
                int eq = tok.indexOf('=');
                String k = tok.substring(0, eq).replace('-', '_').toLowerCase(Locale.ROOT);
                String v = tok.substring(eq + 1);
                switch (k) {
                    case "type" -> params.put("type", v);
                    case "ref", "target", "path", "peer", "store" -> params.put("ref", v);
                    case "mode" -> params.put("mode", v);
                    case "prefix" -> params.put("prefix", v);
                    case "description", "desc" -> params.put("description", v);
                    case "credential", "cred" -> params.put("credential", v);
                    case "priority" -> params.put("priority", Integer.parseInt(v));
                    case "enabled" -> params.put("enabled", Boolean.parseBoolean(v));
                    case "auto_search", "auto_include_in_search", "autoincludeinsearch" ->
                            params.put("autoIncludeInSearch", Boolean.parseBoolean(v));
                    case "components", "component" -> addCsvArray(params, "components", v);
                    case "default_write_for", "defaultwritefor" -> {
                        if ("none".equalsIgnoreCase(v.trim()) || "local".equalsIgnoreCase(v.trim())
                                || "off".equalsIgnoreCase(v.trim()) || "clear".equalsIgnoreCase(v.trim())
                                || v.trim().isEmpty()) {
                            params.putArray("defaultWriteFor");
                        } else {
                            addCsvArray(params, "defaultWriteFor", v);
                        }
                    }
                    default -> params.put(k, v);
                }
            }
        }
    }

    private static void addCsvArray(ObjectNode node, String field, String csv) {
        ArrayNode arr = node.putArray(field);
        for (String part : csv.split(",")) {
            if (!part.isBlank()) arr.add(part.trim());
        }
    }

    private static Path resolveInstallRoot(JsonNode params, Path kompileHome) {
        String override = params.path("installDir").asText("").trim();
        if (!override.isEmpty()) {
            return Path.of(override).toAbsolutePath().normalize();
        }
        Path normHome = kompileHome.toAbsolutePath().normalize();
        Path defaultHome = KompileHome.homeDirectory().toPath().toAbsolutePath().normalize();
        if (normHome.equals(defaultHome)) {
            return KompileHome.installDirectory().toPath().toAbsolutePath().normalize();
        }
        return normHome;
    }

    private static String formatArtifactActionText(ObjectNode result) {
        StringBuilder sb = new StringBuilder();
        boolean dryRun = result.path("dryRun").asBoolean(false);
        String msg = result.path("message").asText("");
        if (dryRun) {
            sb.append("[DRY RUN] ");
        }
        if (!msg.isBlank()) {
            sb.append(msg);
        } else {
            JsonNode art = result.path("item");
            sb.append(art.path("kind").asText("")).append(" ").append(art.path("id").asText(""));
        }
        String sha = result.path("sha256").asText("");
        if (!sha.isBlank()) {
            sb.append("\n  sha256: ").append(sha);
            if (result.has("sha256Verified")) {
                sb.append(result.path("sha256Verified").asBoolean(false) ? " (verified)" : " (no published sidecar)");
            }
        }
        String target = result.path("key").asText(result.path("targetInstallRoot").asText(""));
        if (!target.isBlank()) {
            sb.append("\n  target: ").append(target);
        }
        return sb.toString();
    }

    private static String requireSource(JsonNode params) {
        String s = params.path("source").asText(params.path("name").asText("")).trim();
        if (s.isEmpty()) {
            throw new IllegalArgumentException("source parameter is required.");
        }
        return s;
    }

    private static List<String> stringList(JsonNode node) {
        List<String> out = new ArrayList<>();
        if (node == null || node.isNull()) return out;
        if (node.isArray()) {
            node.forEach(n -> {
                String v = n.asText("").trim();
                if (!v.isEmpty()) out.add(v);
            });
        } else if (node.isTextual()) {
            for (String p : node.asText().split("[,\\s]+")) {
                if (!p.isBlank()) out.add(p.trim());
            }
        }
        return out;
    }

    private static List<String> tokenize(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null || raw.isBlank()) return out;
        StringBuilder cur = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                } else if (c == '\\' && i + 1 < raw.length()) {
                    cur.append(raw.charAt(++i));
                } else {
                    cur.append(c);
                }
            } else if (c == '\'' || c == '"') {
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
}
