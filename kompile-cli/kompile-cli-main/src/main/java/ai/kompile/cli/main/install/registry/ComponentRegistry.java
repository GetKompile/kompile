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

package ai.kompile.cli.main.install.registry;

import ai.kompile.cli.common.JarIntegrity;
import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.main.Info;
import ai.kompile.cli.main.util.OSResolver;

import java.io.File;
import java.nio.file.Path;
import java.util.*;

/**
 * Centralized registry for managing downloadable Kompile components.
 * Handles URL resolution, version management, and install path configuration.
 * 
 * Supported release sources:
 * - GitHub Releases (default: KonduitAI/kompile)
 * - Maven Central/Repository
 * - Custom mirror URLs
 */
public class ComponentRegistry {

    // Default repository configuration
    private static final String DEFAULT_GITHUB_REPO = "GetKompile/kompile";
    private static final String GITHUB_RELEASES_BASE = "https://github.com/%s/releases/download/";
    private static final String MAVEN_CENTRAL_BASE = "https://repo1.maven.org/maven2/";
    
    // Component identifiers
    public static final String KOMPILE_APP_MAIN = "kompile-app-main";
    public static final String KOMPILE_APP_CHAT = "kompile-app-chat";
    public static final String KOMPILE_APP_CHAT_HARNESS = "kompile-app-chat-harness";
    public static final String KOMPILE_APP_CRAWL_MANAGER = "kompile-app-crawl-manager";
    public static final String KOMPILE_APP_CONTEXTUAL_INTELLIGENCE = "kompile-app-contextual-intelligence";
    public static final String KOMPILE_APP_CODING_TOOLS = "kompile-app-coding-tools";
    public static final String KOMPILE_APP_KOURIER = "kompile-app-kourier";
    public static final String KOMPILE_MODEL_STAGING = "kompile-model-staging";
    public static final String KOMPILE_MODEL_SERVING = "kompile-model-serving";
    public static final String KOMPILE_PIPELINE_SERVING = "kompile-pipeline-serving";
    public static final String KOMPILE_GRAPH_SERVICE = "kompile-graph-service";
    public static final String KOMPILE_CLI = "kompile-cli";
    public static final String KOMPILE_CLI_HARNESS = "kompile-cli-harness";
    public static final String KOMPILE_LOCAL_RUNTIME = "kompile-local-runtime";
    public static final String KOMPILE_AGENT = "kompile-agent";
    public static final String KOMPILE_REMOTE = "kompile-remote";
    public static final String KOMPILE_LITE = "kompile-lite";

    // Component metadata map
    private static final Map<String, ComponentDescriptor> COMPONENTS = new HashMap<>();

    /**
     * Alternate artifact/binary base names per component. Distributions ship the
     * app as {@code kompile-server} (bin/kompile-server, lib/kompile-server.jar)
     * while the component id stays {@code kompile-app-main}.
     */
    private static final Map<String, List<String>> BINARY_ALIASES = Map.ofEntries(
            Map.entry(KOMPILE_APP_MAIN, List.of("kompile-app-main", "kompile-server")),
            Map.entry(KOMPILE_APP_CHAT, List.of("kompile-app-chat", "kompile-chat", "kompile-app-chat-harness", "kompile-chat-harness")),
            Map.entry(KOMPILE_APP_CHAT_HARNESS, List.of("kompile-app-chat-harness", "kompile-chat-harness")),
            Map.entry(KOMPILE_APP_CRAWL_MANAGER, List.of("kompile-app-crawl-manager", "kompile-crawl-manager")),
            Map.entry(KOMPILE_APP_CONTEXTUAL_INTELLIGENCE, List.of(
                    "kompile-app-contextual-intelligence", "kompile-contextual-intelligence", "contextual-intelligence")),
            Map.entry(KOMPILE_APP_CODING_TOOLS, List.of(
                    "kompile-app-coding-tools", "kompile-coding-tools", "coding-tools", "code-review")),
            Map.entry(KOMPILE_APP_KOURIER, List.of(
                    "kompile-app-kourier", "kompile-kourier", "kourier", "inbox", "schedule-inbox")),
            Map.entry(KOMPILE_MODEL_STAGING, List.of("kompile-model-staging")),
            Map.entry(KOMPILE_MODEL_SERVING, List.of("kompile-model-serving", "kompile-serving", "kompile-app-subprocess-serving")),
            Map.entry(KOMPILE_PIPELINE_SERVING, List.of("kompile-pipeline-serving")),
            Map.entry(KOMPILE_GRAPH_SERVICE, List.of("kompile-graph-service")),
            Map.entry(KOMPILE_CLI, List.of("kompile-cli", "kompile", "kompile-cli-harness")),
            Map.entry(KOMPILE_CLI_HARNESS, List.of("kompile-cli-harness", "kompile-cli")),
            Map.entry(KOMPILE_LOCAL_RUNTIME, List.of("kompile-local-runtime", "local-runtime")),
            Map.entry(KOMPILE_REMOTE, List.of("kompile-remote")));

    private static List<String> aliasesFor(String componentId) {
        return BINARY_ALIASES.getOrDefault(componentId, List.of(componentId));
    }

    static {
        // Register kompile-app-main
        COMPONENTS.put(KOMPILE_APP_MAIN, ComponentDescriptor.builder()
                .id(KOMPILE_APP_MAIN)
                .name("Kompile App Main")
                .description("Spring Boot RAG application with web UI")
                .type("app")
                .defaultPort(8080)
                .mainClass("ai.kompile.app.MainApplication")
                .artifactId("kompile-app-main")
                .groupId("ai.kompile")
                .build());

        // Register kompile-app-chat — the end-user chat persona (chat, agents, RAG,
        // project browsing). Ships an exec jar, unlike app-main's thin library artifact.
        COMPONENTS.put(KOMPILE_APP_CHAT, ComponentDescriptor.builder()
                .id(KOMPILE_APP_CHAT)
                .name("Kompile Chat")
                .description("End-user chat application with project browsing and RAG")
                .type("app")
                .defaultPort(8081)
                .mainClass("ai.kompile.app.chat.ChatApplication")
                .artifactId("kompile-app-chat")
                .artifactClassifier("exec")
                .groupId("ai.kompile")
                .build());

        COMPONENTS.put(KOMPILE_APP_CHAT_HARNESS, ComponentDescriptor.builder()
                .id(KOMPILE_APP_CHAT_HARNESS)
                .name("Kompile Chat Harness (Slim)")
                .description("Lightweight backend-agnostic chat webapp serving the Angular SPA over the CLI harness")
                .type("app")
                .defaultPort(8081)
                .mainClass("ai.kompile.app.chat.harness.HarnessChatApplication")
                .artifactId("kompile-app-chat-harness")
                .artifactClassifier("exec")
                .groupId("ai.kompile")
                .build());

        COMPONENTS.put(KOMPILE_LOCAL_RUNTIME, ComponentDescriptor.builder()
                .id(KOMPILE_LOCAL_RUNTIME)
                .name("Kompile Local Runtime Companion")
                .description("Local ML, ND4J backend, dense embeddings, knowledge graph reasoning, and local crawl runtime companion for slim CLI installs")
                .type("runtime")
                .defaultPort(0)
                .artifactId("kompile-local-runtime")
                .artifactClassifier("shaded")
                .groupId("ai.kompile")
                .build());

        // Register kompile-app-crawl-manager — the end-user ingest persona (crawls,
        // indexing, fact sheets, documents, note sync).
        COMPONENTS.put(KOMPILE_APP_CRAWL_MANAGER, ComponentDescriptor.builder()
                .id(KOMPILE_APP_CRAWL_MANAGER)
                .name("Kompile Crawl Manager")
                .description("End-user crawl, ingest, and index management application")
                .type("app")
                .defaultPort(8082)
                .mainClass("ai.kompile.app.crawlmanager.CrawlManagerApplication")
                .artifactId("kompile-app-crawl-manager")
                .artifactClassifier("exec")
                .groupId("ai.kompile")
                .build());

        COMPONENTS.put(KOMPILE_APP_CONTEXTUAL_INTELLIGENCE, ComponentDescriptor.builder()
                .id(KOMPILE_APP_CONTEXTUAL_INTELLIGENCE)
                .name("Kompile Contextual Intelligence")
                .description("Standalone graphs, ontologies, OWL entailment traces, and reasoning application")
                .type("app")
                .defaultPort(8083)
                .mainClass("ai.kompile.app.contextualintelligence.ContextualIntelligenceApplication")
                .artifactId("kompile-app-contextual-intelligence")
                .artifactClassifier("exec")
                .groupId("ai.kompile")
                .build());

        COMPONENTS.put(KOMPILE_APP_CODING_TOOLS, ComponentDescriptor.builder()
                .id(KOMPILE_APP_CODING_TOOLS)
                .name("Kompile Coding Tools")
                .description("Standalone GitHub-like pull-request/diff/draft reviewer and structural code explorer")
                .type("app")
                .defaultPort(8084)
                .mainClass("ai.kompile.app.codingtools.CodingToolsApplication")
                .artifactId("kompile-app-coding-tools")
                .artifactClassifier("exec")
                .groupId("ai.kompile")
                .build());

        COMPONENTS.put(KOMPILE_APP_KOURIER, ComponentDescriptor.builder()
                .id(KOMPILE_APP_KOURIER)
                .name("Kompile Kourier")
                .description("Standalone multi-peer scheduling, agent event calendar, and shared inbox companion")
                .type("app")
                .defaultPort(8085)
                .mainClass("ai.kompile.app.kourier.KourierApplication")
                .artifactId("kompile-app-kourier")
                .artifactClassifier("exec")
                .groupId("ai.kompile")
                .build());

        // Register kompile-model-staging
        COMPONENTS.put(KOMPILE_MODEL_STAGING, ComponentDescriptor.builder()
                .id(KOMPILE_MODEL_STAGING)
                .name("Kompile Model Staging")
                .description("Model lifecycle management service")
                .type("staging")
                .defaultPort(8090)
                .mainClass("ai.kompile.modelstaging.MainApplication")
                .artifactId("kompile-model-staging")
                .groupId("ai.kompile")
                .build());

        // Register the request-scoped standalone model-serving runtime. This is the narrow
        // ServingSubprocessMain artifact, not the admin application.
        COMPONENTS.put(KOMPILE_MODEL_SERVING, ComponentDescriptor.builder()
                .id(KOMPILE_MODEL_SERVING)
                .name("Kompile Model Serving")
                .description("Standalone local language-model serving subprocess")
                .type("serving")
                .defaultPort(0)
                .mainClass("ai.kompile.app.subprocess.ServingSubprocessMain")
                .artifactId("kompile-app-subprocess-serving")
                .artifactClassifier("exec")
                .groupId("ai.kompile")
                .build());

        COMPONENTS.put(KOMPILE_PIPELINE_SERVING, ComponentDescriptor.builder()
                .id(KOMPILE_PIPELINE_SERVING)
                .name("Kompile Pipeline Serving")
                .description("Standalone request-scoped unified pipeline subprocess")
                .type("serving")
                .defaultPort(0)
                .mainClass("ai.kompile.pipeline.serving.subprocess.PipelineServingSubprocessMain")
                .artifactId("kompile-pipeline-serving")
                .artifactClassifier("exec")
                .groupId("ai.kompile")
                .build());

        // Register the standalone graph persistence and reasoning service
        COMPONENTS.put(KOMPILE_GRAPH_SERVICE, ComponentDescriptor.builder()
                .id(KOMPILE_GRAPH_SERVICE)
                .name("Kompile Graph Service")
                .description("Knowledge-graph persistence, interchange, and reasoning service")
                .type("graph")
                .defaultPort(8095)
                .mainClass("ai.kompile.graph.service.GraphServiceApplication")
                .artifactId("kompile-graph-service")
                .artifactClassifier("exec")
                .groupId("ai.kompile")
                .build());

        // Register kompile-cli
        COMPONENTS.put(KOMPILE_CLI, ComponentDescriptor.builder()
                .id(KOMPILE_CLI)
                .name("Kompile CLI")
                .description("Command-line interface")
                .type("cli")
                .artifactId("kompile-cli-main")
                .groupId("ai.kompile")
                .build());

        // Register kompile-remote — the model-free remote request CLI. Ships an
        // exec jar everywhere and a native binary in dists (bin/kompile-remote).
        COMPONENTS.put(KOMPILE_REMOTE, ComponentDescriptor.builder()
                .id(KOMPILE_REMOTE)
                .name("Kompile Remote CLI")
                .description("Model-free remote request CLI")
                .type("cli")
                .artifactId("kompile-cli-remote")
                .artifactClassifier("exec")
                .groupId("ai.kompile")
                .build());
    }

    private String githubRepo;
    private String mavenRepoUrl;
    private String version;
    private Map<String, String> customUrls;
    private File installBaseDir;

    public ComponentRegistry() {
        this.githubRepo = DEFAULT_GITHUB_REPO;
        this.mavenRepoUrl = MAVEN_CENTRAL_BASE;
        this.version = Info.getVersion();
        this.customUrls = new HashMap<>();
        this.installBaseDir = resolveInstallBaseDir();
    }

    /**
     * Installation base directory holding {@code bin/} native binaries and
     * {@code lib/} distribution jars. Custom install locations
     * ({@code install.sh --dir}, {@code KOMPILE_INSTALL_DIR}) and side-loaded
     * distributions ({@code kompile.dist.home}, {@code KOMPILE_DIST_HOME}) must
     * be honored
     * here — otherwise every component lookup silently falls back to
     * {@code ~/.kompile} and {@code project start} cannot find the installed
     * binaries. User/project STATE remains under {@link Info#homeDirectory()}
     * regardless of where the binaries are installed.
     * Resolution: {@code -Dkompile.install.dir} &gt; {@code $KOMPILE_INSTALL_DIR}
     * &gt; {@code -Dkompile.dist.home} &gt; {@code $KOMPILE_DIST_HOME} &gt; the
     * running native image's distribution root &gt; {@code ~/.kompile}.
     */
    static File resolveInstallBaseDir() {
        return KompileHome.installDirectory();
    }

    static File resolveInstallBaseDir(Properties properties, Map<String, String> environment,
                                      Path executablePath, File homeDirectory) {
        return KompileHome.resolveInstallDirectory(properties, environment, executablePath, homeDirectory);
    }

    /**
     * An artifact in {@code <dist>/bin} or {@code <dist>/lib} belongs to that
     * distribution root. Use the shared runtime executable detector for the CLI
     * call site so this remains a runtime decision and is never frozen to the
     * native-image builder's executable path.
     */
    public static File inferDistributionHome(Path artifactPath) {
        return KompileHome.inferDistributionHome(artifactPath);
    }

    /**
     * Get component descriptor by ID
     */
    public Optional<ComponentDescriptor> getComponent(String componentId) {
        return Optional.ofNullable(COMPONENTS.get(componentId));
    }

    /**
     * List all registered components
     */
    public List<ComponentDescriptor> listAllComponents() {
        return new ArrayList<>(COMPONENTS.values());
    }

    /**
     * Resolve download URL for a component
     */
    public String resolveDownloadUrl(String componentId, ReleaseSource source) {
        // Check for custom URL override
        if (customUrls.containsKey(componentId)) {
            return customUrls.get(componentId);
        }

        ComponentDescriptor descriptor = COMPONENTS.get(componentId);
        if (descriptor == null) {
            throw new IllegalArgumentException("Unknown component: " + componentId);
        }

        String os = OSResolver.os();
        String arch = OSResolver.arch();
        String platform = os + "-" + arch;

        switch (source) {
            case GITHUB_RELEASES:
                return buildGitHubReleaseUrl(componentId, platform);
            case MAVEN:
                return buildMavenUrl(descriptor);
            default:
                throw new IllegalArgumentException("Unknown release source: " + source);
        }
    }

    /**
     * Build GitHub Releases download URL
     */
    private String buildGitHubReleaseUrl(String componentId, String platform) {
        String tagName = "v" + version;
        String ext = platform != null && platform.startsWith("windows-") ? ".zip" : ".tar.gz";
        String fileName = componentId + "-" + version + "-" + platform + ext;
        return String.format(GITHUB_RELEASES_BASE + "%s/%s", githubRepo, tagName, fileName);
    }

    /**
     * Build Maven repository URL for a component
     */
    private String buildMavenUrl(ComponentDescriptor descriptor) {
        String classifier = descriptor.getArtifactClassifier()
                .map(value -> "-" + value)
                .orElse("");
        String artifactPath = descriptor.getGroupId().replace('.', '/') + "/" +
                descriptor.getArtifactId() + "/" +
                version + "/" +
                descriptor.getArtifactId() + "-" + version + classifier + ".jar";
        return mavenRepoUrl + artifactPath;
    }

    /**
     * Get install directory for a component
     */
    public File getInstallDirectory(String componentId) {
        return new File(installBaseDir, "components/" + componentId + "/" + version);
    }

    /**
     * Get the JAR file path for an installed component
     */
    public File getJarPath(String componentId) {
        File installDir = getInstallDirectory(componentId);
        return new File(installDir, componentId + "-" + version + ".jar");
    }

    /**
     * Get the JAR path from a distribution-style install (lib/ directory).
     * Returns null if no matching JAR is found.
     *
     * <p>Candidates that fail the {@link JarIntegrity} probe (truncated or empty
     * zips — the classic disk-full casualty of an install/extract) are skipped so
     * callers fall through to a valid artifact instead of launching a jar the JVM
     * will reject with {@code Error: Invalid or corrupt jarfile}.</p>
     */
    public File getDistributionJarPath(String componentId) {
        File libDir = new File(installBaseDir, "lib");
        if (!libDir.isDirectory()) return null;
        // Exact <alias>.jar wins over the prefix scan: with sibling components sharing a
        // prefix (kompile-chat.jar vs kompile-chat-local.jar) a prefix match is a coin flip.
        for (String alias : aliasesFor(componentId)) {
            File exact = new File(libDir, alias + ".jar");
            if (exact.isFile() && JarIntegrity.isUsableJar(exact)) {
                return exact;
            }
        }
        for (String alias : aliasesFor(componentId)) {
            File[] jars = libDir.listFiles((dir, name) ->
                    name.startsWith(alias) && name.endsWith(".jar"));
            if (jars != null) {
                for (File jar : jars) {
                    if (JarIntegrity.isUsableJar(jar)) {
                        return jar;
                    }
                }
            }
        }
        return null;
    }

    /**
     * Installed jar candidates for the component that exist on disk but fail the
     * {@link JarIntegrity} probe. Empty when every installed artifact is either
     * healthy or absent; used by doctor/bootstrap to report truncation precisely
     * instead of masking it as "not installed" or a generic launch failure.
     */
    public List<File> corruptJarCandidates(String componentId) {
        List<File> corrupt = new ArrayList<>();
        File libDir = new File(installBaseDir, "lib");
        if (libDir.isDirectory()) {
            for (String alias : aliasesFor(componentId)) {
                File exact = new File(libDir, alias + ".jar");
                if (exact.isFile() && !JarIntegrity.isUsableJar(exact)) {
                    corrupt.add(exact);
                }
                File[] jars = libDir.listFiles((dir, name) ->
                        name.startsWith(alias) && name.endsWith(".jar")
                                && !name.equals(exact.getName()));
                if (jars != null) {
                    for (File jar : jars) {
                        if (!JarIntegrity.isUsableJar(jar)) {
                            corrupt.add(jar);
                        }
                    }
                }
            }
        }
        File canonicalJar = getJarPath(componentId);
        if (canonicalJar.isFile() && !JarIntegrity.isUsableJar(canonicalJar)) {
            corrupt.add(canonicalJar);
        }
        File execJar = new File(getInstallDirectory(componentId),
                componentId + "-" + version + "-exec.jar");
        if (execJar.isFile() && !JarIntegrity.isUsableJar(execJar)) {
            corrupt.add(execJar);
        }
        return corrupt;
    }

    /**
     * Get the native executable from a distribution-style install (bin/ directory),
     * e.g. {@code ~/.kompile/bin/kompile-server}. Returns null if none is present.
     *
     * <p>Shell and batch launcher scripts (e.g. {@code bin/kompile-kourier} wrapping
     * {@code lib/kompile-kourier.jar}) are explicitly excluded so callers fall through to
     * {@link #getDistributionJarPath(String)} and launch the JAR directly via Java with full
     * JVM arguments — avoiding Win32 {@code CreateProcess error=193} on Windows and preventing
     * {@code kompile doctor} from misreporting wrapper scripts as native binaries.</p>
     */
    public File getDistributionBinaryPath(String componentId) {
        return getDistributionBinaryPath(installBaseDir, componentId, isWindowsHost());
    }

    static File getDistributionBinaryPath(File installBaseDir, String componentId, boolean windows) {
        File binDir = new File(installBaseDir, "bin");
        if (!binDir.isDirectory()) return null;
        for (String alias : aliasesFor(componentId)) {
            if (windows) {
                File exeWindows = new File(binDir, alias + ".exe");
                if (isDistributionNativeBinary(exeWindows, true)) {
                    return exeWindows;
                }
            } else {
                File exe = new File(binDir, alias);
                if (isDistributionNativeBinary(exe, false)) {
                    return exe;
                }
                File exeWindows = new File(binDir, alias + ".exe");
                if (isDistributionNativeBinary(exeWindows, false)) {
                    return exeWindows;
                }
            }
        }
        return null;
    }

    /**
     * Returns true when {@code file} is an actual runnable native binary on the current host OS
     * (never a JAR, POSIX {@code #!} shell script, or Windows {@code .cmd}/{@code .bat}/{@code .ps1}
     * wrapper; on Windows, only {@code .exe} binaries qualify).
     */
    public static boolean isNativeExecutableArtifact(File file) {
        return isDistributionNativeBinary(file, isWindowsHost());
    }

    static boolean isDistributionNativeBinary(File file, boolean windows) {
        if (file == null || !file.isFile() || !file.canExecute()) {
            return false;
        }
        String lowerName = file.getName().toLowerCase(java.util.Locale.ROOT);
        if (lowerName.endsWith(".jar")
                || lowerName.endsWith(".cmd")
                || lowerName.endsWith(".bat")
                || lowerName.endsWith(".ps1")
                || lowerName.endsWith(".sh")) {
            return false;
        }
        if (windows && !lowerName.endsWith(".exe")) {
            return false;
        }
        return !isLauncherScript(file);
    }

    /**
     * Peeks at the leading bytes of {@code file} to detect POSIX shebang ({@code #!}) or
     * Windows batch ({@code @echo}/{@code @set}/{@code rem }) launcher scripts.
     */
    public static boolean isLauncherScript(File file) {
        if (file == null || !file.isFile()) {
            return false;
        }
        byte[] header = new byte[16];
        int read;
        try (java.io.InputStream in = java.nio.file.Files.newInputStream(file.toPath())) {
            read = in.read(header);
        } catch (java.io.IOException e) {
            return false;
        }
        if (read < 2) {
            return false;
        }
        // POSIX shebang: #!/usr/bin/env bash, #!/bin/sh, etc.
        if (header[0] == '#' && header[1] == '!') {
            return true;
        }
        // Windows batch scripts if somehow saved without a .cmd/.bat suffix.
        String prefix = new String(header, 0, read, java.nio.charset.StandardCharsets.US_ASCII)
                .toLowerCase(java.util.Locale.ROOT);
        return prefix.startsWith("@echo") || prefix.startsWith("@set") || prefix.startsWith("rem ");
    }

    private static boolean isWindowsHost() {
        return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
    }

    /**
     * Check if a component is installed
     */
    public boolean isInstalled(String componentId) {
        return findInstalledJar(componentId) != null;
    }

    /**
     * Find the installed JAR or native executable for a component.
     * Searches multiple locations and naming conventions:
     *   0. Distribution native binary at ~/.kompile/bin/ (AOT-first; aliases apply,
     *      e.g. kompile-app-main resolves bin/kompile-server; shell/batch wrappers are skipped)
     *   1. Distribution install at ~/.kompile/lib/ (aliases apply)
     *   2. Canonical name at ~/.kompile/components/<id>/<version>/<id>-<version>.jar
     *   3. Exec JAR at ~/.kompile/components/<id>/<version>/<id>-<version>-exec.jar
     *   4. Any matching JAR in the latest version directory
     *   5. Native executable at ~/.kompile/components/<id>/<id>
     */
    public File findInstalledJar(String componentId) {
        return findInstalledJar(componentId, isWindowsHost());
    }

    File findInstalledJar(String componentId, boolean windows) {
        // 0. Distribution native binary
        File distBinary = getDistributionBinaryPath(installBaseDir, componentId, windows);
        if (distBinary != null) return distBinary;

        // 1. Distribution install
        File distJar = getDistributionJarPath(componentId);
        if (distJar != null && distJar.isFile()) return distJar;

        // 2. Canonical name
        File canonicalJar = getJarPath(componentId);
        if (canonicalJar.isFile() && JarIntegrity.isUsableJar(canonicalJar)) return canonicalJar;

        // 3. Exec JAR in canonical version dir
        File installDir = getInstallDirectory(componentId);
        File execJar = new File(installDir, componentId + "-" + version + "-exec.jar");
        if (execJar.isFile() && JarIntegrity.isUsableJar(execJar)) return execJar;

        // 4. Any matching JAR in any version dir (newest first)
        File componentDir = new File(installBaseDir, "components/" + componentId);
        if (componentDir.isDirectory()) {
            File[] versionDirs = componentDir.listFiles(File::isDirectory);
            if (versionDirs != null && versionDirs.length > 0) {
                java.util.Arrays.sort(versionDirs, (a, b) -> b.getName().compareTo(a.getName()));
                for (File versionDir : versionDirs) {
                    File[] jars = versionDir.listFiles(
                            (dir, name) -> name.startsWith(componentId) && name.endsWith(".jar"));
                    if (jars != null) {
                        for (File jar : jars) {
                            if (JarIntegrity.isUsableJar(jar)) return jar;
                        }
                    }
                }
            }

            // 5. Native executable at component root
            File nativeExe = new File(componentDir, windows ? componentId + ".exe" : componentId);
            if (isDistributionNativeBinary(nativeExe, windows)) return nativeExe;
        }

        return null;
    }

    // Getters and setters

    public String getGithubRepo() {
        return githubRepo;
    }

    public void setGithubRepo(String githubRepo) {
        this.githubRepo = githubRepo;
    }

    public String getMavenRepoUrl() {
        return mavenRepoUrl;
    }

    public void setMavenRepoUrl(String mavenRepoUrl) {
        this.mavenRepoUrl = mavenRepoUrl;
    }

    public String getVersion() {
        return version;
    }

    public void setVersion(String version) {
        this.version = version;
    }

    public Map<String, String> getCustomUrls() {
        return customUrls;
    }

    public void setCustomUrl(String componentId, String url) {
        this.customUrls.put(componentId, url);
    }

    public File getInstallBaseDir() {
        return installBaseDir;
    }

    public void setInstallBaseDir(File installBaseDir) {
        this.installBaseDir = installBaseDir;
    }

    /**
     * Release source enumeration
     */
    public enum ReleaseSource {
        GITHUB_RELEASES,
        MAVEN,
        CUSTOM
    }

    /**
     * Component descriptor POJO
     */
    public static class ComponentDescriptor {
        private String id;
        private String name;
        private String description;
        private String type;
        private Integer defaultPort;
        private String mainClass;
        private String artifactId;
        private String artifactClassifier;
        private String groupId;

        private ComponentDescriptor(Builder builder) {
            this.id = builder.id;
            this.name = builder.name;
            this.description = builder.description;
            this.type = builder.type;
            this.defaultPort = builder.defaultPort;
            this.mainClass = builder.mainClass;
            this.artifactId = builder.artifactId;
            this.artifactClassifier = builder.artifactClassifier;
            this.groupId = builder.groupId;
        }

        public static Builder builder() {
            return new Builder();
        }

        public String getId() { return id; }
        public String getName() { return name; }
        public String getDescription() { return description; }
        public String getType() { return type; }
        public Optional<Integer> getDefaultPort() { return Optional.ofNullable(defaultPort); }
        public Optional<String> getMainClass() { return Optional.ofNullable(mainClass); }
        public String getArtifactId() { return artifactId; }
        public Optional<String> getArtifactClassifier() { return Optional.ofNullable(artifactClassifier); }
        public String getGroupId() { return groupId; }

        public static class Builder {
            private String id;
            private String name;
            private String description;
            private String type;
            private Integer defaultPort;
            private String mainClass;
            private String artifactId;
            private String artifactClassifier;
            private String groupId;

            public Builder id(String id) { this.id = id; return this; }
            public Builder name(String name) { this.name = name; return this; }
            public Builder description(String description) { this.description = description; return this; }
            public Builder type(String type) { this.type = type; return this; }
            public Builder defaultPort(Integer defaultPort) { this.defaultPort = defaultPort; return this; }
            public Builder mainClass(String mainClass) { this.mainClass = mainClass; return this; }
            public Builder artifactId(String artifactId) { this.artifactId = artifactId; return this; }
            public Builder artifactClassifier(String artifactClassifier) { this.artifactClassifier = artifactClassifier; return this; }
            public Builder groupId(String groupId) { this.groupId = groupId; return this; }

            public ComponentDescriptor build() {
                return new ComponentDescriptor(this);
            }
        }
    }
}
