/*
 *   Copyright 2025 Kompile Inc.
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
 * limitations under the License.
 */

package ai.kompile.cli.main.lsp;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The catalog of configured language servers: the built-in popular-language defaults,
 * deep-merged with an optional user overlay at {@code ~/.kompile/lsp-servers.json}.
 *
 * <p>Overlay format: {@code {"servers": {"<language>": {<partial overrides>}}}}. Every
 * key present in an override replaces the corresponding built-in value; {@code "enabled":
 * false} disables a server; a language absent from the built-ins is added wholesale.</p>
 */
public class LspServerRegistry {

    private final Path configFile;
    private final ObjectMapper mapper;
    private final Map<String, LspServerConfig> servers;

    public LspServerRegistry(Path configFile) {
        this(configFile, JsonUtils.standardMapper());
    }

    public LspServerRegistry(Path configFile, ObjectMapper mapper) {
        this.configFile = configFile;
        this.mapper = mapper;
        this.servers = loadMerged();
    }

    /** Production factory — reads the overlay from {@code ~/.kompile/lsp-servers.json}. */
    public static LspServerRegistry forHome() {
        Path cfg = KompileHome.homeDirectory().toPath().resolve("lsp-servers.json");
        return new LspServerRegistry(cfg);
    }

    /** The merged server table, keyed by language. Unmodifiable. */
    public Map<String, LspServerConfig> servers() {
        return servers;
    }

    public LspServerConfig forLanguage(String language) {
        return servers.get(language);
    }

    // ── Resolution ─────────────────────────────────────────────────────────

    /**
     * The enabled server config that handles {@code file}: an exact {@code filenames} match
     * first (Dockerfile, CMakeLists.txt), then the extension.
     */
    public Optional<LspServerConfig> resolveForFile(Path file) {
        Path name = file.getFileName();
        if (name != null) {
            for (LspServerConfig cfg : servers.values()) {
                if (cfg.enabled() && cfg.filenames().contains(name.toString())) {
                    return Optional.of(cfg);
                }
            }
        }
        String ext = LspLanguages.extensionOf(file);
        if (ext.isEmpty()) {
            return Optional.empty();
        }
        for (LspServerConfig cfg : servers.values()) {
            if (cfg.enabled() && cfg.extensions().contains(ext)) {
                return Optional.of(cfg);
            }
        }
        return Optional.empty();
    }

    /** Convenience: {@link #resolveRoot(Path, LspServerConfig, Path)} with the file's parent as fallback. */
    public Path resolveRoot(Path file, LspServerConfig cfg) {
        Path parent = file.toAbsolutePath().normalize().getParent();
        return resolveRoot(file, cfg, parent);
    }

    /**
     * Walk parent directories from {@code file} up to (and stopping at) the user home
     * or the filesystem root; the first directory containing any {@code rootMarkers}
     * entry wins. Falls back to {@code fallback} when nothing matches.
     */
    public Path resolveRoot(Path file, LspServerConfig cfg, Path fallback) {
        Path start = Files.isDirectory(file) ? file : file.getParent();
        if (start == null) {
            return fallback;
        }
        Path home = userHome();
        Path dir = start.toAbsolutePath().normalize();
        while (dir != null) {
            for (String marker : cfg.rootMarkers()) {
                if (Files.exists(dir.resolve(marker))) {
                    return dir;
                }
            }
            if (home != null && dir.equals(home)) {
                break;
            }
            dir = dir.getParent();
        }
        return fallback != null ? fallback : start.toAbsolutePath().normalize();
    }

    // ── Availability ───────────────────────────────────────────────────────

    /** True if the primary command or any alternative is installed (absolute path or on {@code PATH}). */
    public boolean isAvailable(LspServerConfig cfg) {
        return isAvailable(cfg, System.getenv("PATH"));
    }

    /** Availability against an explicit {@code PATH} value (test seam). */
    public boolean isAvailable(LspServerConfig cfg, String pathEnv) {
        return resolveCommand(cfg, pathEnv).isPresent();
    }

    /** The first installed launch command among the primary command and its alternatives. */
    public Optional<List<String>> resolveCommand(LspServerConfig cfg) {
        return resolveCommand(cfg, System.getenv("PATH"));
    }

    /** {@link #resolveCommand(LspServerConfig)} against an explicit {@code PATH} value (test seam). */
    public Optional<List<String>> resolveCommand(LspServerConfig cfg, String pathEnv) {
        for (List<String> candidate : cfg.commandCandidates()) {
            if (!candidate.isEmpty() && isExecutable(candidate.get(0), pathEnv)) {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
    }

    /** The absolute path of {@code exe} as the launcher would find it, if it is installed. */
    public static Optional<Path> locate(String exe) {
        return locate(exe, System.getenv("PATH"));
    }

    static Optional<Path> locate(String exe, String pathEnv) {
        if (exe == null || exe.isEmpty()) {
            return Optional.empty();
        }
        Path direct = Path.of(exe);
        if (direct.isAbsolute() || exe.indexOf(File.separatorChar) >= 0 || exe.indexOf('/') >= 0) {
            Path abs = direct.toAbsolutePath();
            return Files.isRegularFile(abs) && Files.isExecutable(abs) ? Optional.of(abs) : Optional.empty();
        }
        if (pathEnv == null || pathEnv.isEmpty()) {
            return Optional.empty();
        }
        for (String pathDir : pathEnv.split(File.pathSeparator)) {
            if (pathDir.isEmpty()) {
                continue;
            }
            Path candidate = Path.of(pathDir).resolve(exe);
            if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
    }

    static boolean isExecutable(String exe, String pathEnv) {
        return locate(exe, pathEnv).isPresent();
    }

    // ── Merge ──────────────────────────────────────────────────────────────

    private Map<String, LspServerConfig> loadMerged() {
        Map<String, LspServerConfig> merged = new LinkedHashMap<>(builtIns());
        if (configFile == null || !Files.exists(configFile)) {
            return Collections.unmodifiableMap(merged);
        }
        try {
            JsonNode root = mapper.readTree(Files.readString(configFile));
            JsonNode serversNode = root.path("servers");
            if (serversNode.isObject()) {
                Iterator<Map.Entry<String, JsonNode>> fields = serversNode.fields();
                while (fields.hasNext()) {
                    Map.Entry<String, JsonNode> field = fields.next();
                    String language = field.getKey();
                    LspServerConfig base = merged.get(language);
                    merged.put(language, mergeOverlay(language, base, field.getValue()));
                }
            }
        } catch (Exception e) {
            System.err.println("[LSP] Failed to read overlay " + configFile + ": " + e.getMessage());
        }
        return Collections.unmodifiableMap(merged);
    }

    private LspServerConfig mergeOverlay(String language, LspServerConfig base, JsonNode overlay) {
        LspServerConfig.Builder b = base != null ? base.toBuilder() : LspServerConfig.builder(language);
        if (overlay.has("command")) {
            b.command(toStringList(overlay.get("command")));
            // An explicit command replaces the built-in fallbacks unless the overlay lists its own.
            b.alternatives(List.of());
        }
        if (overlay.has("alternatives")) {
            List<List<String>> alternatives = new ArrayList<>();
            overlay.get("alternatives").forEach(n -> alternatives.add(toStringList(n)));
            b.alternatives(alternatives);
        }
        if (overlay.has("extensions")) {
            b.extensions(toStringSet(overlay.get("extensions")));
        }
        if (overlay.has("filenames")) {
            b.filenames(toStringSet(overlay.get("filenames")));
        }
        if (overlay.has("languageIds")) {
            b.languageIds(toStringMap(overlay.get("languageIds")));
        }
        if (overlay.has("rootMarkers")) {
            b.rootMarkers(toStringList(overlay.get("rootMarkers")));
        }
        if (overlay.has("enabled")) {
            b.enabled(overlay.get("enabled").asBoolean(true));
        }
        if (overlay.has("startupTimeoutMs")) {
            b.startupTimeoutMs(overlay.get("startupTimeoutMs").asLong());
        }
        if (overlay.has("requestTimeoutMs")) {
            b.requestTimeoutMs(overlay.get("requestTimeoutMs").asLong());
        }
        if (overlay.has("env")) {
            b.env(toStringMap(overlay.get("env")));
        }
        if (overlay.has("initializationOptions")) {
            b.initializationOptions(overlay.get("initializationOptions"));
        }
        if (overlay.has("installHint")) {
            b.installHint(overlay.get("installHint").asText(""));
        }
        return b.build();
    }

    private static List<String> toStringList(JsonNode node) {
        ArrayList<String> out = new ArrayList<>();
        if (node != null && node.isArray()) {
            node.forEach(n -> out.add(n.asText()));
        }
        return out;
    }

    private static Set<String> toStringSet(JsonNode node) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (node != null && node.isArray()) {
            node.forEach(n -> out.add(n.asText()));
        }
        return out;
    }

    private static Map<String, String> toStringMap(JsonNode node) {
        LinkedHashMap<String, String> out = new LinkedHashMap<>();
        if (node != null && node.isObject()) {
            node.fields().forEachRemaining(e -> out.put(e.getKey(), e.getValue().asText()));
        }
        return out;
    }

    private static Path userHome() {
        String home = System.getProperty("user.home");
        return home != null ? Path.of(home).toAbsolutePath().normalize() : null;
    }

    // ── Built-in defaults ────────────────────────────────────────────────────

    /**
     * The popular-language default server table, keyed by language. Order matters only
     * where two servers claim the same file (the first enabled one wins); the table keeps
     * every extension owned by exactly one language.
     */
    public static Map<String, LspServerConfig> builtIns() {
        Map<String, LspServerConfig> m = new LinkedHashMap<>();

        // ── JVM ──
        put(m, server("java", "jdtls", "-data", LspServerConfig.DATA_DIR_PLACEHOLDER)
                .extensions(Set.of(".java"))
                .rootMarkers(List.of("pom.xml", "build.gradle", "build.gradle.kts", ".git"))
                .startupTimeoutMs(90_000L)
                .installHint("install Eclipse JDT LS; ensure the `jdtls` launcher is on PATH (needs a JDK 17+)"));
        put(m, server("kotlin", "kotlin-lsp", "--stdio")
                .alternatives(List.of(List.of("kotlin-language-server")))
                .extensions(Set.of(".kt", ".kts"))
                .rootMarkers(List.of("settings.gradle.kts", "settings.gradle", "build.gradle.kts", "pom.xml", ".git"))
                .startupTimeoutMs(90_000L)
                .installHint("install JetBrains kotlin-lsp (github.com/Kotlin/kotlin-lsp) or `kotlin-language-server`"));
        put(m, server("scala", "metals")
                .extensions(Set.of(".scala", ".sc", ".sbt"))
                .rootMarkers(List.of("build.sbt", "build.sc", "build.mill", ".git"))
                .startupTimeoutMs(120_000L)
                .installHint("`cs install metals` (Coursier)"));
        put(m, server("groovy", "groovy-language-server")
                .extensions(Set.of(".groovy", ".gradle"))
                .rootMarkers(List.of("build.gradle", "settings.gradle", ".git"))
                .installHint("build github.com/GroovyLanguageServer/groovy-language-server and put a launcher on PATH"));
        put(m, server("clojure", "clojure-lsp")
                .extensions(Set.of(".clj", ".cljs", ".cljc", ".edn"))
                .rootMarkers(List.of("deps.edn", "project.clj", "shadow-cljs.edn", "bb.edn", ".git"))
                .startupTimeoutMs(60_000L)
                .installHint("install clojure-lsp (brew/nix/GitHub release)"));

        // ── Native / systems ──
        put(m, server("cpp", "clangd", "--background-index", "--log=error")
                .alternatives(List.of(List.of("ccls")))
                .extensions(Set.of(".c", ".h", ".cpp", ".hpp", ".cc", ".hh", ".cxx", ".hxx", ".cu", ".cuh",
                        ".inl", ".ipp", ".tpp", ".m", ".mm"))
                .languageIds(Map.ofEntries(
                        Map.entry(".c", "c"),
                        Map.entry(".h", "cpp"),
                        Map.entry(".cpp", "cpp"),
                        Map.entry(".hpp", "cpp"),
                        Map.entry(".cc", "cpp"),
                        Map.entry(".hh", "cpp"),
                        Map.entry(".cxx", "cpp"),
                        Map.entry(".hxx", "cpp"),
                        Map.entry(".inl", "cpp"),
                        Map.entry(".ipp", "cpp"),
                        Map.entry(".tpp", "cpp"),
                        Map.entry(".cu", "cuda-cpp"),
                        Map.entry(".cuh", "cuda-cpp"),
                        Map.entry(".m", "objective-c"),
                        Map.entry(".mm", "objective-cpp")))
                .rootMarkers(List.of("compile_commands.json", ".clangd", ".git"))
                .startupTimeoutMs(30_000L)
                .installHint("install clangd (LLVM release or distro `clangd`/`clang-tools-extra`); "
                        + "CUDA needs compile flags in compile_commands.json"));
        put(m, server("rust", "rust-analyzer")
                .extensions(Set.of(".rs"))
                .rootMarkers(List.of("Cargo.toml", ".git"))
                .startupTimeoutMs(45_000L)
                .installHint("`rustup component add rust-analyzer`"));
        put(m, server("go", "gopls")
                .extensions(Set.of(".go"))
                .rootMarkers(List.of("go.work", "go.mod", ".git"))
                .startupTimeoutMs(30_000L)
                .installHint("`go install golang.org/x/tools/gopls@latest`"));
        put(m, server("zig", "zls")
                .extensions(Set.of(".zig", ".zon"))
                .rootMarkers(List.of("build.zig", ".git"))
                .installHint("install zls (ziglang/zls release) matching your zig version"));
        put(m, server("swift", "sourcekit-lsp")
                .extensions(Set.of(".swift"))
                .rootMarkers(List.of("Package.swift", ".git"))
                .startupTimeoutMs(45_000L)
                .installHint("ships with the Swift toolchain (swift.org/install)"));
        put(m, server("fortran", "fortls")
                .extensions(Set.of(".f", ".for", ".f77", ".f90", ".f95", ".f03", ".f08"))
                .rootMarkers(List.of(".fortls", "fpm.toml", ".git"))
                .installHint("`pip install fortls`"));

        // ── .NET ──
        put(m, server("csharp", "csharp-ls")
                .alternatives(List.of(List.of("OmniSharp", "-lsp"), List.of("omnisharp", "-lsp")))
                .extensions(Set.of(".cs", ".csx"))
                .rootMarkers(List.of("global.json", "Directory.Build.props", ".git"))
                .startupTimeoutMs(90_000L)
                .installHint("`dotnet tool install --global csharp-ls` (or OmniSharp)"));
        put(m, server("fsharp", "fsautocomplete")
                .extensions(Set.of(".fs", ".fsi", ".fsx"))
                .rootMarkers(List.of("global.json", "Directory.Build.props", ".git"))
                .startupTimeoutMs(90_000L)
                .installHint("`dotnet tool install --global fsautocomplete`"));

        // ── Scripting / dynamic ──
        put(m, server("python", "pyright-langserver", "--stdio")
                .alternatives(List.of(
                        List.of("basedpyright-langserver", "--stdio"),
                        List.of("pylsp"),
                        List.of("jedi-language-server")))
                .extensions(Set.of(".py", ".pyi"))
                .rootMarkers(List.of("pyproject.toml", "setup.py", "setup.cfg", "requirements.txt", ".git"))
                .startupTimeoutMs(30_000L)
                .installHint("`npm i -g pyright` (or `pip install basedpyright` / `python-lsp-server`)"));
        put(m, server("ruby", "ruby-lsp")
                .alternatives(List.of(List.of("solargraph", "stdio")))
                .extensions(Set.of(".rb", ".rake", ".gemspec", ".ru"))
                .filenames(Set.of("Gemfile", "Rakefile"))
                .rootMarkers(List.of("Gemfile", ".git"))
                .installHint("`gem install ruby-lsp` (or `gem install solargraph`)"));
        put(m, server("php", "intelephense", "--stdio")
                .alternatives(List.of(List.of("phpactor", "language-server")))
                .extensions(Set.of(".php", ".phtml"))
                .rootMarkers(List.of("composer.json", ".git"))
                .installHint("`npm i -g intelephense` (or phpactor)"));
        put(m, server("lua", "lua-language-server")
                .extensions(Set.of(".lua"))
                .rootMarkers(List.of(".luarc.json", ".luarc.jsonc", ".stylua.toml", ".git"))
                .installHint("install lua-language-server (LuaLS release / brew / distro package)"));
        put(m, server("perl", "perlnavigator", "--stdio")
                .alternatives(List.of(List.of("pls")))
                .extensions(Set.of(".pl", ".pm", ".t"))
                .rootMarkers(List.of("cpanfile", "Makefile.PL", ".git"))
                .installHint("`npm i -g perlnavigator-server` (or `cpanm PLS`)"));
        put(m, server("r", "R", "--no-echo", "-e", "languageserver::run()")
                .extensions(Set.of(".r", ".rmd"))
                .rootMarkers(List.of("DESCRIPTION", ".Rproj.user", ".git"))
                .installHint("in R: install.packages(\"languageserver\")"));
        put(m, server("julia", "julia", "--startup-file=no", "--history-file=no", "-e",
                        "using LanguageServer; runserver()")
                .extensions(Set.of(".jl"))
                .rootMarkers(List.of("Project.toml", ".git"))
                .startupTimeoutMs(120_000L)
                .installHint("in Julia: ] add LanguageServer"));
        put(m, server("bash", "bash-language-server", "start")
                .extensions(Set.of(".sh", ".bash", ".zsh", ".ksh"))
                .languageIds(Map.of(".sh", "shellscript", ".bash", "shellscript", ".zsh", "shellscript",
                        ".ksh", "shellscript"))
                .rootMarkers(List.of(".git"))
                .installHint("`npm i -g bash-language-server` (+ shellcheck for diagnostics)"));
        put(m, server("powershell", "pwsh", "-NoLogo", "-NoProfile", "-Command",
                        "Import-Module PowerShellEditorServices; Start-EditorServices -Stdio")
                .extensions(Set.of(".ps1", ".psm1", ".psd1"))
                .rootMarkers(List.of(".git"))
                .startupTimeoutMs(60_000L)
                .installHint("install PowerShell 7 and the PowerShellEditorServices module"));

        // ── Functional ──
        put(m, server("haskell", "haskell-language-server-wrapper", "--lsp")
                .alternatives(List.of(List.of("haskell-language-server", "--lsp")))
                .extensions(Set.of(".hs", ".lhs"))
                .rootMarkers(List.of("hie.yaml", "stack.yaml", "cabal.project", "package.yaml", ".git"))
                .startupTimeoutMs(120_000L)
                .installHint("`ghcup install hls`"));
        put(m, server("ocaml", "ocamllsp")
                .extensions(Set.of(".ml", ".mli"))
                .languageIds(Map.of(".ml", "ocaml", ".mli", "ocaml.interface"))
                .rootMarkers(List.of("dune-project", "dune-workspace", ".git"))
                .installHint("`opam install ocaml-lsp-server`"));
        put(m, server("elixir", "elixir-ls")
                .alternatives(List.of(List.of("language_server.sh"), List.of("expert", "--stdio"),
                        List.of("lexical")))
                .extensions(Set.of(".ex", ".exs", ".heex"))
                .rootMarkers(List.of("mix.exs", ".git"))
                .startupTimeoutMs(90_000L)
                .installHint("install elixir-ls (or Expert/Lexical) and put its launcher on PATH"));
        put(m, server("erlang", "elp", "server")
                .alternatives(List.of(List.of("erlang_ls")))
                .extensions(Set.of(".erl", ".hrl"))
                .rootMarkers(List.of("rebar.config", "erlang.mk", ".git"))
                .installHint("install ELP (WhatsApp/erlang-language-platform) or erlang_ls"));
        put(m, server("gleam", "gleam", "lsp")
                .extensions(Set.of(".gleam"))
                .rootMarkers(List.of("gleam.toml", ".git"))
                .installHint("ships with the gleam binary (gleam.run)"));
        put(m, server("elm", "elm-language-server", "--stdio")
                .extensions(Set.of(".elm"))
                .rootMarkers(List.of("elm.json", ".git"))
                .installHint("`npm i -g @elm-tooling/elm-language-server`"));
        put(m, server("dart", "dart", "language-server", "--protocol=lsp")
                .extensions(Set.of(".dart"))
                .rootMarkers(List.of("pubspec.yaml", ".git"))
                .startupTimeoutMs(60_000L)
                .installHint("ships with the Dart / Flutter SDK"));

        // ── Web ──
        put(m, server("typescript", "typescript-language-server", "--stdio")
                .alternatives(List.of(List.of("vtsls", "--stdio")))
                .extensions(Set.of(".ts", ".tsx", ".js", ".jsx", ".mjs", ".cjs", ".mts", ".cts"))
                .languageIds(Map.ofEntries(
                        Map.entry(".ts", "typescript"),
                        Map.entry(".mts", "typescript"),
                        Map.entry(".cts", "typescript"),
                        Map.entry(".tsx", "typescriptreact"),
                        Map.entry(".js", "javascript"),
                        Map.entry(".mjs", "javascript"),
                        Map.entry(".cjs", "javascript"),
                        Map.entry(".jsx", "javascriptreact")))
                .rootMarkers(List.of("tsconfig.json", "jsconfig.json", "package.json", ".git"))
                .startupTimeoutMs(30_000L)
                .installHint("`npm i -g typescript-language-server typescript`"));
        put(m, server("vue", "vue-language-server", "--stdio")
                .extensions(Set.of(".vue"))
                .rootMarkers(List.of("package.json", ".git"))
                .installHint("`npm i -g @vue/language-server`"));
        put(m, server("svelte", "svelteserver", "--stdio")
                .extensions(Set.of(".svelte"))
                .rootMarkers(List.of("svelte.config.js", "package.json", ".git"))
                .installHint("`npm i -g svelte-language-server`"));
        put(m, server("astro", "astro-ls", "--stdio")
                .extensions(Set.of(".astro"))
                .rootMarkers(List.of("astro.config.mjs", "package.json", ".git"))
                .installHint("`npm i -g @astrojs/language-server`"));
        put(m, server("html", "vscode-html-language-server", "--stdio")
                .extensions(Set.of(".html", ".htm", ".xhtml"))
                .languageIds(Map.of(".htm", "html", ".xhtml", "html"))
                .rootMarkers(List.of("package.json", ".git"))
                .installHint("`npm i -g vscode-langservers-extracted`"));
        put(m, server("css", "vscode-css-language-server", "--stdio")
                .extensions(Set.of(".css", ".scss", ".less"))
                .languageIds(Map.of(".scss", "scss", ".less", "less"))
                .rootMarkers(List.of("package.json", ".git"))
                .installHint("`npm i -g vscode-langservers-extracted`"));
        put(m, server("graphql", "graphql-lsp", "server", "-m", "stream")
                .extensions(Set.of(".graphql", ".gql"))
                .rootMarkers(List.of(".graphqlrc", ".graphqlrc.yml", "graphql.config.js", "package.json", ".git"))
                .installHint("`npm i -g graphql-language-service-cli`"));

        // ── Data / config / infra ──
        put(m, server("json", "vscode-json-language-server", "--stdio")
                .extensions(Set.of(".json", ".jsonc"))
                .languageIds(Map.of(".jsonc", "jsonc"))
                .rootMarkers(List.of(".git"))
                .installHint("`npm i -g vscode-langservers-extracted`"));
        put(m, server("yaml", "yaml-language-server", "--stdio")
                .extensions(Set.of(".yaml", ".yml"))
                .languageIds(Map.of(".yml", "yaml"))
                .rootMarkers(List.of(".git"))
                .installHint("`npm i -g yaml-language-server`"));
        put(m, server("toml", "taplo", "lsp", "stdio")
                .extensions(Set.of(".toml"))
                .rootMarkers(List.of(".taplo.toml", "taplo.toml", ".git"))
                .installHint("`cargo install taplo-cli --locked --features lsp` (or npm @taplo/cli)"));
        put(m, server("xml", "lemminx")
                .extensions(Set.of(".xml", ".xsd", ".xsl", ".xslt", ".svg", ".pom"))
                .languageIds(Map.of(".xsd", "xml", ".xsl", "xml", ".xslt", "xml", ".svg", "xml", ".pom", "xml"))
                .rootMarkers(List.of(".git"))
                .installHint("install Eclipse LemMinX (redhat-developer/vscode-xml binary) as `lemminx` on PATH"));
        put(m, server("markdown", "marksman", "server")
                .extensions(Set.of(".md", ".markdown"))
                .languageIds(Map.of(".markdown", "markdown"))
                .rootMarkers(List.of(".marksman.toml", ".git"))
                .installHint("install marksman (artempyanykh/marksman release / brew)"));
        put(m, server("latex", "texlab")
                .extensions(Set.of(".tex", ".bib", ".sty", ".cls"))
                .languageIds(Map.of(".bib", "bibtex"))
                .rootMarkers(List.of(".latexmkrc", "latexmkrc", ".git"))
                .installHint("install texlab (cargo / brew / release)"));
        put(m, server("sql", "sqls")
                .alternatives(List.of(List.of("sql-language-server", "up", "--method", "stdio")))
                .extensions(Set.of(".sql"))
                .rootMarkers(List.of(".git"))
                .installHint("`go install github.com/sqls-server/sqls@latest` (or npm sql-language-server)"));
        put(m, server("dockerfile", "docker-langserver", "--stdio")
                .extensions(Set.of(".dockerfile"))
                .filenames(Set.of("Dockerfile", "Containerfile"))
                .rootMarkers(List.of(".git"))
                .installHint("`npm i -g dockerfile-language-server-nodejs`"));
        put(m, server("terraform", "terraform-ls", "serve")
                .alternatives(List.of(List.of("tofu-ls", "serve")))
                .extensions(Set.of(".tf", ".tfvars"))
                .languageIds(Map.of(".tfvars", "terraform-vars"))
                .rootMarkers(List.of(".terraform", ".git"))
                .installHint("install terraform-ls (HashiCorp release / brew)"));
        put(m, server("nix", "nil")
                .alternatives(List.of(List.of("nixd")))
                .extensions(Set.of(".nix"))
                .rootMarkers(List.of("flake.nix", "default.nix", ".git"))
                .installHint("install nil (or nixd) via nix profile"));
        put(m, server("cmake", "cmake-language-server")
                .alternatives(List.of(List.of("neocmakelsp", "--stdio")))
                .extensions(Set.of(".cmake"))
                .filenames(Set.of("CMakeLists.txt"))
                .rootMarkers(List.of("CMakePresets.json", "CMakeLists.txt", ".git"))
                .installHint("`pip install cmake-language-server` (or neocmakelsp)"));
        put(m, server("protobuf", "buf", "lsp", "serve")
                .alternatives(List.of(List.of("protols")))
                .extensions(Set.of(".proto"))
                .rootMarkers(List.of("buf.yaml", "buf.work.yaml", ".git"))
                .installHint("install buf (buf.build) or protols"));

        return m;
    }

    private static LspServerConfig.Builder server(String language, String... command) {
        return LspServerConfig.builder(language).command(List.of(command));
    }

    private static void put(Map<String, LspServerConfig> m, LspServerConfig.Builder builder) {
        LspServerConfig cfg = builder.build();
        m.put(cfg.language(), cfg);
    }
}
