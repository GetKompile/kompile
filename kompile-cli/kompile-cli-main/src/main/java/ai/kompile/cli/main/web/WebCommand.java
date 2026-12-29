/*
 * Copyright 2025 Kompile Inc.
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

package ai.kompile.cli.main.web;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.registry.InstanceInfo;
import ai.kompile.cli.common.registry.InstanceRegistry;
import ai.kompile.cli.common.routing.ServiceEndpointsConfigManager;
import ai.kompile.cli.common.util.EnvironmentUtils;
import ai.kompile.cli.common.util.JavaRuntimeLocator;
import ai.kompile.cli.common.web.AcmeDns01CertificateManager;
import ai.kompile.cli.common.web.BrowserOriginPolicyManager;
import ai.kompile.cli.common.web.KompileDirectCertificateManager;
import ai.kompile.cli.common.web.KompileDirectCertificateManager.DirectRequest;
import ai.kompile.cli.common.web.LoopbackWebProxy;
import ai.kompile.cli.common.web.WebTlsKeystoreManager;
import ai.kompile.cli.main.GlobalBootstrap;
import ai.kompile.cli.main.Info;
import ai.kompile.cli.main.install.ComponentInstaller;
import ai.kompile.cli.main.install.InstallCodingTools;
import ai.kompile.cli.main.install.InstallContextualIntelligence;
import ai.kompile.cli.main.install.InstallModelStaging;
import ai.kompile.cli.main.install.registry.ComponentRegistry;
import ai.kompile.cli.main.manage.ServiceManager;
import ai.kompile.cli.main.manage.ServiceManager.ComponentStatus;
import ai.kompile.cli.main.manage.ServiceManager.ProcessResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.maven.shared.invoker.*;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.io.*;
import java.lang.reflect.Method;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

/**
 * Launches Kompile web applications (modular companion apps, admin console, or
 * a local Kompile project JAR).
 *
 * <p>Delegates process lifecycle management to {@link ServiceManager} so that
 * instances started via {@code kompile web} are visible to
 * {@code kompile web status/stop}, {@code kompile manage list/status/stop}, and
 * {@code kompile info}.</p>
 */
@Command(name = "web",
        description = "Launch a Kompile web application from the installed distribution.%n%n" +
                "Supported --app targets:%n" +
                "  auto                    (default) Installed Web Chat Harness (:8081); project mode only when --project-dir/--build is given%n" +
                "  chat-harness            Web Chat Harness: chat, /channels, /integrations, /sources (default port 8081)%n" +
                "  crawl-manager           Crawl Manager: crawls, ingest/indexing, document & index browser (default port 8082)%n" +
                "  contextual-intelligence Contextual Intelligence: Graph Explorer, .kgraph, Fact Sheets, reasoning (default port 8083)%n" +
                "  coding-tools            Coding Tools: Diff Index, build provenance, test milestones, scripts (default port 8084)%n" +
                "  kourier                 Kourier: multi-peer scheduling, calendar, agent event index & shared inbox (default port 8085)%n" +
                "  model-staging           Model Staging: HuggingFace downloads, model conversion, OpenAI /v1 serving (default port 8090)%n" +
                "  admin                   Admin Console: kompile-app-main / kompile-server (default port 8080)%n%n" +
                "Examples:%n" +
                "  kompile web start                                # start installed Web Chat Harness on :8081%n" +
                "  kompile web connect <peer|host:port>             # zero-cert http://<peer>.localhost proxy (WebGPU works in Firefox/Chrome/Safari)%n" +
                "  kompile web trust-browser                        # configure Chrome/Edge policy for direct http://<lan-ip>:8081 WebGPU (zero certs)%n" +
                "  kompile web start --acme-domain chat.example.com # real Let's Encrypt HTTPS via DNS-01 (works on LAN/Tailscale, all browsers/phones)%n" +
                "  kompile web start --https                        # serve over HTTPS on the primary port%n" +
                "  kompile web start --daemon                       # start detached in background (survives SSH exit)%n" +
                "  kompile web                                      # same as `kompile web start`%n" +
                "  kompile web --app chat-harness                   # Web Chat Harness on :8081%n" +
                "  kompile web --app crawl-manager                  # Crawl Manager on :8082%n" +
                "  kompile web --app contextual-intelligence        # Contextual Intelligence on :8083%n" +
                "  kompile web --app coding-tools                   # Coding Tools on :8084%n" +
                "  kompile web --app model-staging                  # Model Staging on :8090%n" +
                "  kompile web --app admin                          # Admin Console on :8080%n" +
                "  kompile web --project-dir=./my-rag-app           # start a specific project%n" +
                "  kompile web --app coding-tools --port=9090       # custom port%n" +
                "  kompile web --build                              # rebuild project first%n" +
                "  kompile web --no-staging                         # skip staging server%n" +
                "  kompile web --no-open                            # don't open browser%n" +
                "  kompile web status [--all | --app <name>]        # check running web apps%n" +
                "  kompile web stop [--all | --app <name>]          # stop running web apps%n",
        subcommands = {
                WebCommand.StartCommand.class,
                WebCommand.StopCommand.class,
                WebCommand.StatusCommand.class,
                WebCommand.ConnectCommand.class,
                WebCommand.TrustBrowserCommand.class,
                WebCommand.TrustCaCommand.class
        },
        mixinStandardHelpOptions = true)
public class WebCommand implements Callable<Integer> {

    private static final int DEFAULT_PORT = 8080;
    private static final int STAGING_STARTUP_TIMEOUT_SECONDS = 60;
    private static final int DAEMON_STARTUP_TIMEOUT_SECONDS = 60;
    private static final String TYPE_APP = ComponentRegistry.KOMPILE_APP_MAIN;
    private static final String TYPE_STAGING = ComponentRegistry.KOMPILE_MODEL_STAGING;
    static final String GLOBAL_INSTANCE_NAME = "kompile-web-global";

    enum WebAppTarget {
        CHAT_HARNESS(
                "chat-harness",
                "Kompile Web Chat Harness",
                ComponentRegistry.KOMPILE_APP_CHAT_HARNESS,
                ComponentRegistry.KOMPILE_APP_CHAT,
                "kompile-chat-harness",
                8081,
                "kompile install chat-harness",
                List.of("chat-harness", "chat", "harness", "web-harness", "kompile-chat-harness", "kompile-app-chat-harness", "kompile-app-chat")),
        CRAWL_MANAGER(
                "crawl-manager",
                "Kompile Crawl Manager",
                ComponentRegistry.KOMPILE_APP_CRAWL_MANAGER,
                null,
                "kompile-crawl-manager",
                8082,
                "kompile install crawl-manager",
                List.of("crawl-manager", "crawl", "kompile-crawl-manager", "kompile-app-crawl-manager")),
        CONTEXTUAL_INTELLIGENCE(
                "contextual-intelligence",
                "Kompile Contextual Intelligence",
                ComponentRegistry.KOMPILE_APP_CONTEXTUAL_INTELLIGENCE,
                null,
                "kompile-contextual-intelligence",
                InstallContextualIntelligence.DEFAULT_PORT,
                "kompile install contextual-intelligence",
                List.of("contextual-intelligence", "ci", "ci-app", "graphs", "knowledge-graph", "kompile-contextual-intelligence", "kompile-app-contextual-intelligence")),
        CODING_TOOLS(
                "coding-tools",
                "Kompile Coding Tools",
                ComponentRegistry.KOMPILE_APP_CODING_TOOLS,
                null,
                "kompile-coding-tools",
                InstallCodingTools.DEFAULT_PORT,
                "kompile install coding-tools",
                List.of("coding-tools", "code", "code-review", "diffs", "diff-index", "kompile-coding-tools", "kompile-app-coding-tools")),
        KOURIER(
                "kourier",
                "Kompile Kourier",
                ComponentRegistry.KOMPILE_APP_KOURIER,
                null,
                "kompile-kourier",
                ai.kompile.cli.common.routing.CompanionModuleDetector.KOURIER_DEFAULT_PORT,
                "kompile install kourier",
                List.of("kourier", "inbox", "calendar", "schedule", "schedule-inbox", "kompile-kourier", "kompile-app-kourier")),
        MODEL_STAGING(
                "model-staging",
                "Kompile Model Staging",
                ComponentRegistry.KOMPILE_MODEL_STAGING,
                null,
                "kompile-model-staging",
                InstallModelStaging.DEFAULT_PORT,
                "kompile install model-staging",
                List.of("model-staging", "staging", "models", "kompile-model-staging")),
        ADMIN(
                "admin",
                "Kompile Admin Console",
                ComponentRegistry.KOMPILE_APP_MAIN,
                null,
                "kompile-web-global",
                DEFAULT_PORT,
                "kompile install full",
                List.of("admin", "server", "main", "kompile-app-main", "kompile-app-admin", "kompile-server"));

        private final String canonicalName;
        private final String displayName;
        private final String componentId;
        private final String fallbackComponentId;
        private final String instancePrefix;
        private final int defaultPort;
        private final String installCommand;
        private final List<String> aliases;

        WebAppTarget(
                String canonicalName,
                String displayName,
                String componentId,
                String fallbackComponentId,
                String instancePrefix,
                int defaultPort,
                String installCommand,
                List<String> aliases) {
            this.canonicalName = canonicalName;
            this.displayName = displayName;
            this.componentId = componentId;
            this.fallbackComponentId = fallbackComponentId;
            this.instancePrefix = instancePrefix;
            this.defaultPort = defaultPort;
            this.installCommand = installCommand;
            this.aliases = aliases;
        }

        String canonicalName() { return canonicalName; }
        String displayName() { return displayName; }
        String componentId() { return componentId; }
        String fallbackComponentId() { return fallbackComponentId; }
        String instancePrefix() { return instancePrefix; }
        int defaultPort() { return defaultPort; }
        String installCommand() { return installCommand; }

        boolean matchesInstanceType(String type) {
            if (type == null) {
                return false;
            }
            return componentId.equals(type)
                    || (fallbackComponentId != null && fallbackComponentId.equals(type));
        }

        static Optional<WebAppTarget> resolve(String raw) {
            if (raw == null || raw.isBlank()) {
                return Optional.empty();
            }
            String norm = raw.trim().toLowerCase(Locale.ROOT);
            for (WebAppTarget target : values()) {
                if (target.aliases.contains(norm)) {
                    return Optional.of(target);
                }
            }
            return Optional.empty();
        }

        static String validNamesSummary() {
            return "auto, chat-harness, crawl-manager, contextual-intelligence, coding-tools, kourier, model-staging, admin";
        }
    }

    static boolean isAutoPersona(String raw) {
        return raw == null || raw.isBlank() || "auto".equalsIgnoreCase(raw.trim());
    }

    static boolean isWebInstanceType(String type) {
        if (type == null || type.isBlank()) {
            return false;
        }
        for (WebAppTarget target : WebAppTarget.values()) {
            if (target.matchesInstanceType(type)) {
                return true;
            }
        }
        return false;
    }

    static int resolveEffectivePort(Integer explicitPort, WebAppTarget target) {
        if (explicitPort != null) {
            return explicitPort;
        }
        return target != null ? target.defaultPort() : DEFAULT_PORT;
    }

    private final ServiceManager serviceManager = new ServiceManager();

    @Option(names = {"--project-dir", "-d"},
            description = "Path to the kompile project directory. Forces project mode.")
    private File projectDir;

    @Option(names = {"--app"},
            description = "Web application to launch: auto (default), chat-harness (:8081), crawl-manager (:8082), " +
                    "contextual-intelligence (:8083), coding-tools (:8084), kourier (:8085), model-staging (:8090), admin (:8080).",
            defaultValue = "auto")
    private String appPersona;

    @Option(names = {"--port", "-p"},
            description = "Port for the web application. Defaults to the selected app's port " +
                    "(8080 auto/admin, 8081 chat-harness, 8082 crawl-manager, 8083 contextual-intelligence, " +
                    "8084 coding-tools, 8085 kourier, 8090 model-staging).")
    private Integer appPort;

    @Option(names = {"--staging-port"},
            description = "Port for the model staging server in project mode. Default: 8090",
            defaultValue = "8090")
    private int stagingPort;

    @Option(names = {"--no-staging"},
            description = "Skip starting the model staging server",
            defaultValue = "false")
    private boolean noStaging;

    @Option(names = {"--build", "-b"},
            description = "Rebuild the project before starting (project mode only)",
            defaultValue = "false")
    private boolean rebuild;

    @Option(names = {"--no-open"},
            description = "Do not automatically open the browser",
            defaultValue = "false")
    private boolean noOpenBrowser;

    @Option(names = {"--daemon", "-D"},
            description = "Run detached in the background (survives terminal/SSH close) with logs under ~/.kompile/logs/components/",
            defaultValue = "false")
    private boolean daemon;

    @Option(names = {"--https", "--tls"},
            description = "Serve HTTPS directly on the primary port (plus a zero-warning loopback HTTP companion port). " +
                    "Uses Let's Encrypt (--acme-domain or Tailscale) when configured, otherwise falls back to Local CA.",
            defaultValue = "false")
    private boolean https;

    @Option(names = {"--no-https"},
            description = "Disable automatic companion HTTPS listener (HTTP only).",
            defaultValue = "false")
    private boolean noHttps;

    @Option(names = {"--http-redirect-port"},
            description = "Optional plain-HTTP port that 308-redirects all requests to HTTPS (auto-defaults to 80 when --port=443 with TLS).")
    private Integer httpRedirectPort;

    @Option(names = {"--direct"},
            description = "Zero-config browser-trusted Let's Encrypt HTTPS for LAN/Tailscale via Kompile Direct (*.direct.getkompile.com; no domain or Cloudflare account needed; implies --https).",
            defaultValue = "false")
    private boolean direct;

    @Option(names = {"--direct-broker-url"},
            description = "Override the Kompile Direct DNS-01 broker URL (default: https://direct-dns.getkompile.com).")
    private String directBrokerUrl;

    @Option(names = {"--acme-domain"},
            description = "Obtain/renew a real browser-trusted Let's Encrypt certificate via ACME DNS-01 for this domain (works with private LAN/Tailscale IPs; implies --https).")
    private String acmeDomain;

    @Option(names = {"--acme-email"},
            description = "Optional contact email for Let's Encrypt ACME account registration.")
    private String acmeEmail;

    @Option(names = {"--acme-dns"},
            description = "DNS-01 provider for --acme-domain: cloudflare (default, uses CLOUDFLARE_API_TOKEN) or cmd (uses --acme-dns-cmd).",
            defaultValue = "cloudflare")
    private String acmeDnsProvider;

    @Option(names = {"--acme-dns-cmd"},
            description = "External DNS-01 hook script invoked as `<cmd> present|cleanup <fqdn> <txtValue>`.")
    private String acmeDnsCmd;

    @Option(names = {"--acme-staging"},
            description = "Use Let's Encrypt staging directory for testing ACME DNS-01.",
            defaultValue = "false")
    private boolean acmeStaging;

    @Option(names = {"--tls-cert"},
            description = "Path to a custom PEM certificate/fullchain file (implies --https; pair with --tls-key or KOMPILE_WEB_TLS_KEY).")
    private File tlsCert;

    @Option(names = {"--tls-key"},
            description = "Path to a custom PEM private key file (implies --https; pair with --tls-cert or KOMPILE_WEB_TLS_CERT).")
    private File tlsKey;

    @Option(names = {"--jvm-args"},
            description = "Additional JVM arguments for the web application (comma-separated)",
            split = ",")
    private List<String> jvmArgs;

    @Option(names = {"--javacppPlatform"},
            description = "JavaCPP platform (e.g., linux-x86_64)",
            defaultValue = "linux-x86_64")
    private String javacppPlatform;

    @Option(names = {"--mavenHome"},
            description = "Path to Maven installation")
    private File mavenHome;

    @Override
    public Integer call() throws Exception {
        if (!isAutoPersona(appPersona)) {
            Optional<WebAppTarget> resolved = WebAppTarget.resolve(appPersona);
            if (resolved.isEmpty()) {
                System.err.println("Unknown web application: '" + appPersona + "'");
                System.err.println("Valid --app values: " + WebAppTarget.validNamesSummary());
                System.err.println("Run `kompile web --help` for examples.");
                return 1;
            }
            WebAppTarget target = resolved.get();
            if (target == WebAppTarget.ADMIN) {
                return runGlobalMode(true);
            }
            return runCompanionAppMode(target);
        }
        if (isProjectMode()) {
            return runProjectMode();
        }
        return runCompanionAppMode(WebAppTarget.CHAT_HARNESS);
    }

    private Integer runCompanionAppMode(WebAppTarget target) throws Exception {
        System.out.println(target.displayName());
        System.out.println("=".repeat(target.displayName().length()));
        GlobalBootstrap.ensureHomeDirectory();
        GlobalBootstrap.ensureConfigs();

        int effectivePort = resolveEffectivePort(appPort, target);
        if (serviceManager.checkHealth(effectivePort)) {
            String url = scheme() + "://localhost:" + effectivePort;
            System.out.println("\n  " + target.instancePrefix() + " is already running at " + url);
            if (!noOpenBrowser) {
                openBrowser(url);
            }
            return 0;
        }

        ComponentRegistry registry = new ComponentRegistry();
        File appJar = registry.findInstalledJar(target.componentId());
        String resolvedType = target.componentId();
        if ((appJar == null || !appJar.isFile()) && target.fallbackComponentId() != null) {
            appJar = registry.findInstalledJar(target.fallbackComponentId());
            if (appJar != null && appJar.isFile()) {
                resolvedType = target.fallbackComponentId();
            }
        }
        if (appJar == null || !appJar.isFile()) {
            System.err.println("\n  " + target.instancePrefix() + " is not installed.");
            System.err.println("  Install it with: " + target.installCommand());
            return 1;
        }

        File homeDir = Info.homeDirectory();
        List<String> effectiveJvmArgs = jvmArgs != null ? new ArrayList<>(jvmArgs) : new ArrayList<>();
        String loaderPath = "";
        if (target == WebAppTarget.CONTEXTUAL_INTELLIGENCE) {
            File installRoot = KompileHome.installDirectory();
            loaderPath = resolveContextualIntelligenceLoaderPath(installRoot);
            if (!loaderPath.isEmpty()) {
                effectiveJvmArgs.add("-Dloader.path=" + loaderPath);
            } else {
                System.out.println("  Note: local-runtime not found under " + new File(installRoot, "lib")
                        + " — install via `kompile install local-runtime` if ND4J graph/reasoning compute is needed.");
            }
        }

        List<String> appArgs = new ArrayList<>(buildAppArgsForTarget(target, homeDir));
        WebTlsConfig tlsConfig = applyHttpsIfRequested(homeDir, effectivePort, appArgs);
        String instanceName = target.instancePrefix() + "-" + effectivePort;
        System.out.println("  App JAR: " + appJar.getAbsolutePath());
        System.out.println("  Port:    " + effectivePort);
        printTlsSummary(tlsConfig, effectivePort);
        if (!loaderPath.isEmpty()) {
            System.out.println("  Runtime: " + loaderPath);
        }

        if (daemon) {
            return launchDaemon(
                    instanceName,
                    resolvedType,
                    appJar,
                    effectivePort,
                    homeDir,
                    effectiveJvmArgs,
                    appArgs,
                    ServiceManager.defaultComponentLogDir(),
                    "kompile web stop --app " + target.canonicalName());
        }

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("\nShutting down...");
            try {
                InstanceRegistry.unregister(instanceName);
            } catch (Exception ignored) { }
        }));

        System.out.println("\nStarting " + resolvedType + " on port " + effectivePort + "...");
        System.out.println("  Press Ctrl+C to stop.\n");

        if (!noOpenBrowser) {
            scheduleOpenBrowser(effectivePort);
        }

        Process appProcess = serviceManager.startProjectComponent(
                instanceName,
                resolvedType,
                appJar,
                effectivePort,
                homeDir,
                effectiveJvmArgs,
                appArgs,
                null,
                true);

        System.out.println("  PID: " + appProcess.pid());
        int exitCode = appProcess.waitFor();
        InstanceRegistry.unregister(instanceName);
        return exitCode;
    }

    boolean isDaemon() {
        return daemon;
    }

    boolean isHttps() {
        return https
                || direct
                || resolveCustomTlsCertPath() != null
                || resolveCustomTlsKeyPath() != null
                || (acmeDomain != null && !acmeDomain.isBlank());
    }

    private String scheme() {
        return isHttps() ? "https" : "http";
    }

    private Path resolveCustomTlsCertPath() {
        if (tlsCert != null) {
            return tlsCert.toPath();
        }
        String env = System.getenv("KOMPILE_WEB_TLS_CERT");
        return (env != null && !env.isBlank()) ? Path.of(env.trim()) : null;
    }

    private Path resolveCustomTlsKeyPath() {
        if (tlsKey != null) {
            return tlsKey.toPath();
        }
        String env = System.getenv("KOMPILE_WEB_TLS_KEY");
        return (env != null && !env.isBlank()) ? Path.of(env.trim()) : null;
    }

    @FunctionalInterface
    interface DaemonHealthWaiter {
        boolean waitUntilReady(int port, int timeoutSeconds, Process process);
    }

    @FunctionalInterface
    interface InstanceUnregistrar {
        void unregister(String instanceName);
    }

    private int launchDaemon(String instanceName,
                             String type,
                             File appJar,
                             int port,
                             File workDir,
                             List<String> effectiveJvmArgs,
                             List<String> appArgs,
                             File logDir,
                             String stopHint) throws IOException {
        System.out.println("\nStarting " + type + " in background on port " + port + "...");
        Process appProcess = serviceManager.startProjectComponent(
                instanceName,
                type,
                appJar,
                port,
                workDir,
                effectiveJvmArgs,
                appArgs,
                logDir,
                false);
        System.out.println("  PID:  " + appProcess.pid());
        System.out.println("  Logs: " + new File(logDir, instanceName + ".out.log").getAbsolutePath());
        int exit = waitForDaemonReady(
                instanceName,
                port,
                scheme(),
                logDir,
                stopHint,
                appProcess,
                serviceManager::waitForHealth,
                name -> {
                    try {
                        InstanceRegistry.unregister(name);
                    } catch (Exception ignored) { }
                });
        if (exit == 0 && !noOpenBrowser) {
            openBrowser(scheme() + "://localhost:" + port);
        }
        return exit;
    }

    static int waitForDaemonReady(String instanceName,
                                  int port,
                                  File logDir,
                                  String stopHint,
                                  Process appProcess,
                                  DaemonHealthWaiter waiter,
                                  InstanceUnregistrar unregistrar) {
        return waitForDaemonReady(instanceName, port, "http", logDir, stopHint, appProcess, waiter, unregistrar);
    }

    static int waitForDaemonReady(String instanceName,
                                  int port,
                                  String scheme,
                                  File logDir,
                                  String stopHint,
                                  Process appProcess,
                                  DaemonHealthWaiter waiter,
                                  InstanceUnregistrar unregistrar) {
        System.out.println("  Waiting for service to become ready (timeout: " + DAEMON_STARTUP_TIMEOUT_SECONDS + "s)...");
        boolean healthy = waiter.waitUntilReady(port, DAEMON_STARTUP_TIMEOUT_SECONDS, appProcess);
        String url = (scheme == null || scheme.isBlank() ? "http" : scheme) + "://localhost:" + port;
        if (healthy) {
            System.out.println("  ✓ " + instanceName + " is running in background at " + url);
            System.out.println("  Stop with: " + stopHint);
            return 0;
        }
        if (!appProcess.isAlive()) {
            unregistrar.unregister(instanceName);
            System.err.println("  ✗ " + instanceName + " exited during startup (exit code " + appProcess.exitValue() + ").");
        } else {
            System.err.println("  ✗ " + instanceName + " did not become healthy within "
                    + DAEMON_STARTUP_TIMEOUT_SECONDS + "s (PID " + appProcess.pid() + " is still running).");
        }
        System.err.println("  Check logs:");
        System.err.println("    " + new File(logDir, instanceName + ".out.log").getAbsolutePath());
        System.err.println("    " + new File(logDir, instanceName + ".err.log").getAbsolutePath());
        return 1;
    }

    private List<String> buildAppArgsForTarget(WebAppTarget target, File homeDir) {
        if (target == WebAppTarget.CHAT_HARNESS) {
            return List.of();
        }
        if (target == WebAppTarget.MODEL_STAGING) {
            List<String> args = new ArrayList<>();
            args.add("--server");
            File modelsDir = new File(homeDir, "data/models");
            args.add("--kompile.staging.model-dir=" + modelsDir.getAbsolutePath());
            args.add("--kompile.staging.staging-dir=" + new File(modelsDir, ".staging").getAbsolutePath());
            return args;
        }
        return buildGlobalAppArgs(homeDir);
    }

    static String resolveContextualIntelligenceLoaderPath(File installRoot) {
        return resolveContextualIntelligenceLoaderPath(installRoot, WebCommand::resolveStandaloneBackendJarsReflective);
    }

    static String resolveContextualIntelligenceLoaderPath(
            File installRoot,
            Function<Boolean, List<Path>> fallbackBackendResolver) {
        if (installRoot == null) {
            return "";
        }
        List<String> entries = new ArrayList<>();
        File libDir = new File(installRoot, "lib");
        File localRuntimeJar = new File(libDir, "kompile-local-runtime.jar");
        if (localRuntimeJar.isFile()) {
            entries.add(localRuntimeJar.getAbsolutePath());
        }
        File backendsDir = new File(libDir, "backends");
        if (backendsDir.isDirectory()) {
            entries.add(backendsDir.getAbsolutePath());
        }
        if (!entries.isEmpty()) {
            return String.join(",", entries);
        }

        // Full / dev installs often have no lib/kompile-local-runtime.jar or lib/backends/,
        // relying on ~/.m2 or configured extraJarRoots via SubprocessBackendResolver.
        if (fallbackBackendResolver != null) {
            boolean preferCuda = prefersCudaBackend(installRoot);
            List<Path> resolved = fallbackBackendResolver.apply(preferCuda);
            if (resolved != null && !resolved.isEmpty()) {
                for (Path jar : resolved) {
                    if (jar != null) {
                        entries.add(jar.toAbsolutePath().normalize().toString());
                    }
                }
            }
        }
        return String.join(",", entries);
    }

    static boolean prefersCudaBackend(File installRoot) {
        if (installRoot == null) {
            return true;
        }
        File distInfo = new File(installRoot, ".dist-info.json");
        if (!distInfo.isFile()) {
            return true;
        }
        try {
            String json = Files.readString(distInfo.toPath(), StandardCharsets.UTF_8);
            Matcher m = Pattern.compile("\"(?:backendProfile|backend)\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
            while (m.find()) {
                String value = m.group(1).toLowerCase(Locale.ROOT);
                if (value.contains("cuda") || value.contains("zluda")) {
                    return true;
                }
                if (value.equals("cpu") || value.startsWith("cpu-") || value.contains("nd4j-native")) {
                    return false;
                }
            }
        } catch (IOException ignored) {
            // Fall through to default preference (CUDA with automatic CPU fallback).
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    private static List<Path> resolveStandaloneBackendJarsReflective(boolean preferCuda) {
        try {
            Class<?> resolver = Class.forName("ai.kompile.app.subprocess.SubprocessBackendResolver");
            Method method = resolver.getMethod("resolveStandaloneBackendJars", boolean.class);
            Object result = method.invoke(null, preferCuda);
            if (result instanceof List<?> list) {
                List<Path> out = new ArrayList<>();
                for (Object item : list) {
                    if (item instanceof Path path) {
                        out.add(path);
                    }
                }
                return out;
            }
        } catch (ClassNotFoundException ignored) {
            // Slim CLI harness intentionally omits kompile-app-core; local-runtime handles ND4J there.
        } catch (Throwable ignored) {
            // Best-effort fallback; ContextualIntelligenceApplication still boots in subprocess mode.
        }
        return List.of();
    }

    // ─── Mode detection ────────────────────────────────────────────────────────

    /**
     * Determine whether explicit project mode was requested.
     *
     * <p>Default {@code kompile web} / {@code kompile web start} always launches
     * the installed web harness from {@code ~/.kompile/lib} without inspecting the
     * current directory for a Maven checkout or requiring a build. Project mode is
     * entered only when {@code --project-dir} or {@code --build} is explicitly
     * passed.</p>
     */
    private boolean isProjectMode() {
        return isExplicitProjectMode(projectDir, rebuild);
    }

    static boolean isExplicitProjectMode(File projectDir, boolean rebuild) {
        return projectDir != null || rebuild;
    }

    // ─── Global mode ───────────────────────────────────────────────────────────

    /**
     * Start kompile-app-main from the global install at ~/.kompile/components/.
     * Auto-bootstraps ~/.kompile/ and auto-installs the component if needed.
     */
    private Integer runGlobalMode(boolean forceAdmin) throws Exception {
        System.out.println(forceAdmin ? "Kompile Admin Console" : "Kompile Web");
        System.out.println(forceAdmin ? "=====================" : "===========");

        // 1. Ensure ~/.kompile/ directory layout exists
        System.out.println("  Checking kompile home directory...");
        GlobalBootstrap.ensureHomeDirectory();

        // 2. Bootstrap config files if not already present
        GlobalBootstrap.ensureConfigs();

        int effectivePort = resolveEffectivePort(appPort, WebAppTarget.ADMIN);

        // 3. Check if already running on the target port
        if (serviceManager.checkHealth(effectivePort)) {
            String url = "http://localhost:" + effectivePort;
            System.out.println("\n  kompile-app-main is already running at " + url);
            if (!noOpenBrowser) {
                openBrowser(url);
            }
            return 0;
        }

        // 4. Find or auto-install kompile-app-main JAR; on slim cli-harness installs (in auto mode),
        //    launch the installed chat harness webapp instead of failing on missing server.
        File appJar = findGlobalAppJar();
        File unusableAppJar = null;
        String launcherProblem = appJar == null ? null
                : bootLauncherProblem(appJar.length(), hasNestedLibraries(appJar));
        if (launcherProblem != null) {
            System.out.println("  Skipping " + appJar.getAbsolutePath() + ": " + launcherProblem + ".");
            unusableAppJar = appJar;
            appJar = null;
        }
        boolean harnessChatFallback = false;
        if (appJar == null && !forceAdmin) {
            ComponentRegistry registry = new ComponentRegistry();
            File chatHarness = registry.findInstalledJar(ComponentRegistry.KOMPILE_APP_CHAT_HARNESS);
            if (chatHarness == null) {
                chatHarness = registry.findInstalledJar(ComponentRegistry.KOMPILE_APP_CHAT);
            }
            if (chatHarness != null && chatHarness.isFile()) {
                appJar = chatHarness;
                harnessChatFallback = true;
                System.out.println("  Slim harness install detected — launching " + chatHarness.getName()
                        + " (for full admin/RAG server, run: kompile install full).");
            }
        }
        if (appJar == null && unusableAppJar != null) {
            System.err.println("\nThe installed admin server cannot start. Reinstall it (kompile install full) or remove "
                    + unusableAppJar.getAbsolutePath() + ".");
            return 1;
        }
        if (appJar == null) {
            System.out.println("\n  kompile-app-main not installed. Installing...");
            appJar = autoInstallAppMain();
            if (appJar == null) {
                System.err.println("\nFailed to install kompile-app-main.");
                System.err.println("Install manually with: kompile install full  (or: kompile install kompile-app)");
                System.err.println("Or create a project with: kompile init-project");
                return 1;
            }
        }

        File homeDir = Info.homeDirectory();
        System.out.println("  Mode:    global (~/.kompile)");
        System.out.println("  App JAR: " + appJar.getAbsolutePath());
        System.out.println("  Port:    " + effectivePort);

        // 5. Build app args with absolute paths for global mode
        List<String> appArgs = new ArrayList<>(harnessChatFallback ? List.of() : buildGlobalAppArgs(homeDir));
        WebTlsConfig tlsConfig = applyHttpsIfRequested(homeDir, effectivePort, appArgs);
        printTlsSummary(tlsConfig, effectivePort);
        String launchType = harnessChatFallback ? ComponentRegistry.KOMPILE_APP_CHAT_HARNESS : TYPE_APP;

        if (daemon) {
            return launchDaemon(
                    GLOBAL_INSTANCE_NAME,
                    launchType,
                    appJar,
                    effectivePort,
                    homeDir,
                    jvmArgs,
                    appArgs,
                    ServiceManager.defaultComponentLogDir(),
                    "kompile web stop --app admin");
        }

        // 6. Register shutdown hook
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("\nShutting down...");
            try {
                InstanceRegistry.unregister(GLOBAL_INSTANCE_NAME);
            } catch (Exception ignored) {}
        }));

        // 7. Start the app (foreground, blocks until Ctrl+C)
        System.out.println("\nStarting " + launchType + " on port " + effectivePort + "...");
        System.out.println("  Press Ctrl+C to stop.\n");

        // Open browser after a delay so the app has time to start
        if (!noOpenBrowser) {
            scheduleOpenBrowser(effectivePort);
        }

        Process appProcess = serviceManager.startProjectComponent(
                GLOBAL_INSTANCE_NAME, launchType, appJar, effectivePort,
                homeDir, jvmArgs, appArgs, null, true);

        System.out.println("  PID: " + appProcess.pid());

        // Block until the app process exits
        int exitCode = appProcess.waitFor();

        InstanceRegistry.unregister(GLOBAL_INSTANCE_NAME);
        return exitCode;
    }

    /**
     * Find the kompile-app-main JAR or binary from any known install location.
     * Search order:
     * <ol>
     *   <li>Distribution install: {@code ~/.kompile/lib/kompile-app-main*.jar}</li>
     *   <li>Component install (exact version): {@code ~/.kompile/components/kompile-app-main/<version>/}</li>
     *   <li>Component install (any version): scan versioned directories</li>
     *   <li>Native executable at component root</li>
     * </ol>
     */
    private File findGlobalAppJar() {
        ComponentRegistry registry = new ComponentRegistry();

        // 1. Check distribution install (lib/ directory)
        File distJar = registry.getDistributionJarPath(ComponentRegistry.KOMPILE_APP_MAIN);
        if (distJar != null && distJar.isFile()) return distJar;

        // 2. Try exact version match from component install
        File componentJar = registry.getJarPath(ComponentRegistry.KOMPILE_APP_MAIN);
        if (componentJar.isFile()) return componentJar;

        // 3. Scan versioned directories for any matching JAR (handles version mismatch)
        File globalDir = new File(Info.homeDirectory(),
                "components/" + ComponentRegistry.KOMPILE_APP_MAIN);
        if (globalDir.isDirectory()) {
            File[] versionDirs = globalDir.listFiles(File::isDirectory);
            if (versionDirs != null && versionDirs.length > 0) {
                Arrays.sort(versionDirs, (a, b) -> b.getName().compareTo(a.getName()));
                for (File versionDir : versionDirs) {
                    File[] jars = versionDir.listFiles(
                            (dir, name) -> name.startsWith("kompile-app-main") && name.endsWith(".jar"));
                    if (jars != null && jars.length > 0) return jars[0];
                }
            }

            // 4. Check for native executable at the component root
            File nativeExe = new File(globalDir, "kompile-app-main");
            if (nativeExe.isFile() && nativeExe.canExecute()) return nativeExe;
        }

        return null;
    }

    /**
     * Why the Spring Boot launcher cannot start a jar of this size and layout, or null when it
     * can. The launcher (Spring Boot 3.2) reads the position of each nested library as a signed
     * 32-bit value, so a library stored past 2 GiB fails with "Position must not be negative"
     * the first time a class lookup reaches it.
     */
    static String bootLauncherProblem(long jarBytes, boolean nestedLibraries) {
        if (jarBytes <= Integer.MAX_VALUE || !nestedLibraries) {
            return null;
        }
        return String.format(Locale.ROOT,
                "it is %.1f GB and Spring Boot's launcher cannot read libraries stored past 2 GB of a jar",
                jarBytes / 1e9);
    }

    /** True for a Spring Boot executable jar, which keeps its libraries as nested jars. */
    static boolean hasNestedLibraries(File jar) {
        try (ZipFile zip = new ZipFile(jar)) {
            return zip.getEntry("BOOT-INF/lib/") != null || zip.getEntry("BOOT-INF/classpath.idx") != null;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Download and install kompile-app-main from GitHub Releases.
     */
    private File autoInstallAppMain() {
        try {
            ComponentRegistry registry = new ComponentRegistry();
            ComponentInstaller installer = new ComponentInstaller(registry);
            installer.setVerbose(true);
            return installer.installComponent(
                    ComponentRegistry.KOMPILE_APP_MAIN,
                    ComponentRegistry.ReleaseSource.GITHUB_RELEASES);
        } catch (Exception e) {
            System.err.println("  Auto-install failed: " + e.getMessage());
            return null;
        }
    }

    /**
     * Build application arguments for global mode with absolute paths.
     */
    private List<String> buildGlobalAppArgs(File homeDir) {
        List<String> args = new ArrayList<>();

        // Point at global data directories with absolute paths
        File modelsDir = new File(homeDir, "data/models");
        args.add("--kompile.staging.model-dir=" + modelsDir.getAbsolutePath());

        // Staging control
        if (noStaging) {
            args.add("--kompile.staging.auto-start=false");
        }

        return args;
    }

    /**
     * Open the browser to the given URL.
     */
    private static void openBrowser(String url) {
        try {
            String os = System.getProperty("os.name", "").toLowerCase();
            ProcessBuilder pb;
            if (os.contains("mac")) {
                pb = new ProcessBuilder("open", url);
            } else if (os.contains("win")) {
                pb = new ProcessBuilder("rundll32", "url.dll,FileProtocolHandler", url);
            } else {
                pb = new ProcessBuilder("xdg-open", url);
            }
            Process p = pb.redirectErrorStream(true).start();
            p.getInputStream().transferTo(OutputStream.nullOutputStream());
            p.waitFor(10, TimeUnit.SECONDS);
            p.destroyForcibly();
        } catch (Exception ignored) {
            // Browser open is best-effort
        }
    }

    /**
     * Schedule browser open after a delay to give the app time to start.
     */
    private void scheduleOpenBrowser(int port) {
        String url = scheme() + "://localhost:" + port;
        Thread t = new Thread(() -> {
            // Wait for the app to become healthy before opening browser
            boolean healthy = serviceManager.waitForHealth(port, 60);
            if (healthy) {
                System.out.println("  Opening browser: " + url);
                openBrowser(url);
            }
        });
        t.setDaemon(true);
        t.start();
    }

    static final String WEB_TLS_KEYSTORE_PASSWORD = WebTlsKeystoreManager.WEB_TLS_KEYSTORE_PASSWORD;
    static final String WEB_TLS_KEY_ALIAS = WebTlsKeystoreManager.WEB_TLS_KEY_ALIAS;

    record WebTlsConfig(
            Path keystorePath,
            String password,
            String alias,
            String primaryHost,
            boolean tailscaleTrusted,
            WebTlsKeystoreManager.TlsMode mode,
            Path caCertPath,
            String tailscaleHint) {
        static WebTlsConfig from(WebTlsKeystoreManager.WebTlsConfig cfg) {
            return new WebTlsConfig(
                    cfg.keystorePath(),
                    cfg.password(),
                    cfg.alias(),
                    cfg.primaryHost(),
                    cfg.tailscaleTrusted(),
                    cfg.mode(),
                    cfg.caCertPath(),
                    cfg.tailscaleHint());
        }
    }

    private WebTlsConfig applyHttpsIfRequested(File homeDir, int port, List<String> appArgs) throws IOException {
        Path customCert = resolveCustomTlsCertPath();
        Path customKey = resolveCustomTlsKeyPath();
        if (customCert != null || customKey != null) {
            if (customCert == null || customKey == null) {
                throw new IOException("Both --tls-cert and --tls-key must be specified together (or KOMPILE_WEB_TLS_CERT and KOMPILE_WEB_TLS_KEY).");
            }
            int loopbackHttpPort = WebTlsKeystoreManager.defaultLoopbackHttpPort(port);
            int redirectPort = resolveEffectiveHttpRedirectPort(port);
            WebTlsConfig tls = WebTlsConfig.from(
                    WebTlsKeystoreManager.importCustomCertificate(homeDir.toPath(), customCert, customKey));
            appArgs.addAll(buildTlsAppArgs(tls, loopbackHttpPort, redirectPort));
            return tls;
        }
        if (direct) {
            int loopbackHttpPort = WebTlsKeystoreManager.defaultLoopbackHttpPort(port);
            int redirectPort = resolveEffectiveHttpRedirectPort(port);
            DirectRequest req = new DirectRequest(
                    directBrokerUrl,
                    acmeEmail,
                    acmeStaging,
                    null,
                    15,
                    null);
            WebTlsConfig tls = WebTlsConfig.from(
                    KompileDirectCertificateManager.ensureDirectCertificate(homeDir.toPath(), req, false));
            appArgs.addAll(buildTlsAppArgs(tls, loopbackHttpPort, redirectPort));
            return tls;
        }
        if (acmeDomain != null && !acmeDomain.isBlank()) {
            int loopbackHttpPort = WebTlsKeystoreManager.defaultLoopbackHttpPort(port);
            int redirectPort = resolveEffectiveHttpRedirectPort(port);
            AcmeDns01CertificateManager.AcmeRequest req = new AcmeDns01CertificateManager.AcmeRequest(
                    acmeDomain.trim(),
                    acmeEmail,
                    acmeDnsProvider,
                    null,
                    acmeDnsCmd,
                    acmeStaging,
                    null,
                    15);
            WebTlsConfig tls = WebTlsConfig.from(
                    AcmeDns01CertificateManager.ensureAcmeCertificate(homeDir.toPath(), req, false));
            appArgs.addAll(buildTlsAppArgs(tls, loopbackHttpPort, redirectPort));
            return tls;
        }
        if (https) {
            int loopbackHttpPort = WebTlsKeystoreManager.defaultLoopbackHttpPort(port);
            int redirectPort = resolveEffectiveHttpRedirectPort(port);
            WebTlsConfig tls = ensureWebTlsKeystore(homeDir, true);
            appArgs.addAll(buildTlsAppArgs(tls, loopbackHttpPort, redirectPort));
            return tls;
        }
        if (noHttps) {
            return null;
        }
        // Default mode: only enable automatic dual-stack HTTPS + remote redirect when a real,
        // browser-trusted Let's Encrypt certificate (ACME DNS-01 or Tailscale) is configured.
        // Never force remote LAN browsers into an untrusted self-signed / Local Root CA cert wall;
        // for zero-cert LAN/Tailscale WebGPU, users can run `kompile web connect <host>` (any
        // browser) or `kompile web trust-browser` (Chrome/Edge).
        int companionHttpsPort = WebTlsKeystoreManager.defaultCompanionHttpsPort(port);
        if (companionHttpsPort <= 0) {
            return null;
        }
        try {
            WebTlsKeystoreManager.WebTlsConfig trusted = WebTlsKeystoreManager.findBrowserTrustedCert(homeDir.toPath(), true);
            if (trusted == null) {
                return null;
            }
            appArgs.addAll(WebTlsKeystoreManager.buildCompanionHttpsAppArgs(trusted, companionHttpsPort));
            return WebTlsConfig.from(trusted);
        } catch (IOException e) {
            System.err.println("  ⚠ Companion HTTPS setup skipped (" + e.getMessage() + "); continuing with HTTP only.");
            return null;
        }
    }

    private void printTlsSummary(WebTlsConfig tls, int port) {
        if (tls == null) {
            System.out.println("  Remote:  zero-cert WebGPU on any browser -> run `kompile web connect <this-host>` on client");
            System.out.println("           or direct Chrome/Edge LAN HTTP  -> run `kompile web trust-browser` once");
            System.out.println("           or real Let's Encrypt HTTPS     -> start with `--acme-domain <host>`");
            return;
        }
        String trustLabel;
        if (tls.mode() == WebTlsKeystoreManager.TlsMode.ACME_LETS_ENCRYPT) {
            trustLabel = "Let's Encrypt ACME DNS-01 cert (browser-trusted)";
        } else if (tls.mode() == WebTlsKeystoreManager.TlsMode.CUSTOM_CERT) {
            trustLabel = "custom PEM certificate (" + tls.keystorePath() + ")";
        } else if (tls.tailscaleTrusted()) {
            trustLabel = "Tailscale Let's Encrypt HTTPS cert (browser-trusted)";
        } else {
            trustLabel = "Kompile Local Root CA cert (" + tls.keystorePath() + ")";
        }
        if (isHttps()) {
            int loopbackHttpPort = WebTlsKeystoreManager.defaultLoopbackHttpPort(port);
            System.out.println("  TLS:     enabled (primary HTTPS + same-port HTTP->HTTPS 308 auto-redirect) — " + trustLabel);
            if (loopbackHttpPort > 0) {
                System.out.println("  Local:   http://localhost:" + loopbackHttpPort + "  (zero-warning localhost SecureContext)");
            }
            String portSuffix = (port == 443) ? "" : (":" + port);
            System.out.println("  HTTPS:   https://localhost" + portSuffix);
            if (tls.primaryHost() != null && !tls.primaryHost().isBlank() && !"localhost".equalsIgnoreCase(tls.primaryHost())) {
                System.out.println("  Remote:  https://" + tls.primaryHost() + portSuffix + "  (SecureContext for browser WebGPU)");
            }
            int redirectPort = resolveEffectiveHttpRedirectPort(port);
            if (redirectPort > 0) {
                System.out.println("  HTTP->S: port " + redirectPort + " auto-redirects (308) -> https://"
                        + (tls.primaryHost() != null && !tls.primaryHost().isBlank() ? tls.primaryHost() : "<host>") + portSuffix);
            }
        } else {
            int companionHttpsPort = WebTlsKeystoreManager.defaultCompanionHttpsPort(port);
            System.out.println("  TLS:     dual-stack (auto HTTPS on :" + companionHttpsPort + ") — " + trustLabel);
            System.out.println("  Local:   http://localhost:" + port + "  (zero-warning localhost SecureContext)");
            if (tls.primaryHost() != null && !tls.primaryHost().isBlank() && !"localhost".equalsIgnoreCase(tls.primaryHost())) {
                System.out.println("  Remote:  https://" + tls.primaryHost() + ":" + companionHttpsPort
                        + "  (auto-redirected from http://<host>:" + port + " for browser WebGPU)");
            } else {
                System.out.println("  HTTPS:   https://localhost:" + companionHttpsPort);
            }
        }
        if (tls.mode() == WebTlsKeystoreManager.TlsMode.LOCAL_CA) {
            System.out.println("  Tip:     To skip CA installs completely, use `kompile web connect <host>` (any browser), `kompile web trust-browser` (Chrome/Edge), or `--acme-domain <host>` (Let's Encrypt).");
        }
    }

    private int resolveEffectiveHttpRedirectPort(int httpsPort) {
        if (httpRedirectPort != null) {
            return (httpRedirectPort > 0 && httpRedirectPort <= 65_535 && httpRedirectPort != httpsPort)
                    ? httpRedirectPort : 0;
        }
        return httpsPort == 443 ? 80 : 0;
    }

    static List<String> buildTlsAppArgs(WebTlsConfig tls) {
        return buildTlsAppArgs(tls, 0, 0);
    }

    static List<String> buildTlsAppArgs(WebTlsConfig tls, int loopbackHttpPort) {
        return buildTlsAppArgs(tls, loopbackHttpPort, 0);
    }

    static List<String> buildTlsAppArgs(WebTlsConfig tls, int loopbackHttpPort, int httpRedirectPort) {
        List<String> args = new ArrayList<>();
        args.add("--server.ssl.enabled=true");
        args.add("--server.ssl.key-store=" + tls.keystorePath().toAbsolutePath());
        args.add("--server.ssl.key-store-type=PKCS12");
        args.add("--server.ssl.key-store-password=" + tls.password());
        args.add("--server.ssl.key-alias=" + tls.alias());
        if (loopbackHttpPort > 0 && loopbackHttpPort <= 65_535) {
            args.add("--" + WebTlsKeystoreManager.LOOPBACK_HTTP_PORT_PROPERTY + "=" + loopbackHttpPort);
        }
        if (httpRedirectPort > 0 && httpRedirectPort <= 65_535) {
            args.add("--" + WebTlsKeystoreManager.HTTP_REDIRECT_PORT_PROPERTY + "=" + httpRedirectPort);
        }
        if (tls.mode() == WebTlsKeystoreManager.TlsMode.ACME_LETS_ENCRYPT
                || tls.mode() == WebTlsKeystoreManager.TlsMode.TAILSCALE_LETS_ENCRYPT) {
            args.add("--" + WebTlsKeystoreManager.HSTS_ENABLED_PROPERTY + "=true");
            if (tls.primaryHost() != null
                    && !tls.primaryHost().isBlank()
                    && tls.primaryHost().contains(".")
                    && !tls.primaryHost().startsWith("*.")) {
                args.add("--" + WebTlsKeystoreManager.CANONICAL_HTTPS_HOST_PROPERTY + "=" + tls.primaryHost().trim());
            }
        }
        return List.copyOf(args);
    }

    static WebTlsConfig ensureWebTlsKeystore(File homeDir, boolean allowTailscale) throws IOException {
        return WebTlsConfig.from(WebTlsKeystoreManager.ensureWebTlsKeystore(homeDir.toPath(), allowTailscale));
    }

    // ─── Project mode (existing behavior) ──────────────────────────────────────

    /**
     * Start from a kompile project directory. This is the original behavior
     * of {@code kompile web} — finds the built JAR in target/, starts staging,
     * and launches the app.
     */
    private Integer runProjectMode() throws Exception {
        // 1. Resolve project directory
        File projDir = resolveProjectDir();
        if (projDir == null) {
            return 1;
        }

        System.out.println("Kompile Web");
        System.out.println("===========");
        System.out.println("  Mode:    project");
        System.out.println("  Project: " + projDir.getAbsolutePath());

        // 2. Parse POM to get artifact coordinates
        PomInfo pomInfo = parsePom(projDir);
        if (pomInfo == null) {
            return 1;
        }

        // 3. Rebuild if requested
        if (rebuild) {
            System.out.println("\nRebuilding project...");
            int buildResult = invokeMavenBuild(projDir);
            if (buildResult != 0) {
                System.err.println("Build failed.");
                return 1;
            }
        }

        // 4. Find the built JAR
        File appJar = findAppJar(projDir, pomInfo);
        if (appJar == null) {
            System.err.println("\nNo built JAR found in " + new File(projDir, "target").getAbsolutePath());
            System.err.println("Build the project first:");
            System.err.println("  cd " + projDir.getAbsolutePath());
            System.err.println("  mvn clean package -DskipTests");
            System.err.println("\nOr use --build to rebuild automatically:");
            System.err.println("  kompile web --build");
            return 1;
        }

        int effectivePort = resolveEffectivePort(appPort, null);
        System.out.println("  App JAR: " + appJar.getName());
        System.out.println("  App port: " + effectivePort);

        String webInstanceName = instanceName(projDir, "web");
        String stagingInstanceName = instanceName(projDir, "staging");
        File logDir = new File(projDir, "data/logs");

        // 5. Start staging server (unless --no-staging)
        Process stagingProcess = null;
        if (!noStaging) {
            stagingProcess = startStagingServer(projDir, stagingInstanceName, logDir);
        } else {
            System.out.println("  Staging: skipped (--no-staging)");
        }

        // 6. Build app args
        List<String> appArgs = new ArrayList<>();
        File dataDir = new File(projDir, "data");
        if (dataDir.isDirectory()) {
            File modelsDir = new File(dataDir, "models");
            if (modelsDir.isDirectory()) {
                appArgs.add("--kompile.staging.model-dir=" + modelsDir.getAbsolutePath());
            }
        }
        if (stagingProcess != null) {
            ServiceEndpointsConfigManager.shared().update(Map.of(
                    ServiceEndpointsConfigManager.STAGING_URL_KEY,
                    "http://localhost:" + stagingPort));
            appArgs.add("--kompile.staging.port=" + stagingPort);
        }
        WebTlsConfig tlsConfig = applyHttpsIfRequested(Info.homeDirectory(), effectivePort, appArgs);
        printTlsSummary(tlsConfig, effectivePort);

        if (daemon) {
            int exit = launchDaemon(
                    webInstanceName,
                    TYPE_APP,
                    appJar,
                    effectivePort,
                    projDir,
                    jvmArgs,
                    appArgs,
                    logDir,
                    "kompile web stop --project-dir " + projDir.getAbsolutePath());
            if (exit != 0 && stagingProcess != null) {
                InstanceRegistry.unregister(stagingInstanceName);
                if (stagingProcess.isAlive()) {
                    stagingProcess.destroy();
                }
            }
            return exit;
        }

        // 7. Start main application (foreground, blocks until Ctrl+C)
        System.out.println("\nStarting kompile-app-main on port " + effectivePort + "...");
        System.out.println("  Press Ctrl+C to stop.\n");

        // Register shutdown hook to clean up staging server and registry entries
        final Process stagingRef = stagingProcess;
        final String webName = webInstanceName;
        final String stagName = stagingInstanceName;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("\nShutting down...");
            if (stagingRef != null && stagingRef.isAlive()) {
                stagingRef.destroy();
                try {
                    stagingRef.waitFor();
                } catch (InterruptedException ignored) {}
                System.out.println("  Staging server stopped.");
            }
            try {
                InstanceRegistry.unregister(webName);
                InstanceRegistry.unregister(stagName);
            } catch (Exception ignored) {}
        }));

        // Open browser if requested
        if (!noOpenBrowser) {
            scheduleOpenBrowser(effectivePort);
        }

        // Start main app via ServiceManager (foreground with inherited IO)
        Process appProcess = serviceManager.startProjectComponent(
                webInstanceName, TYPE_APP, appJar, effectivePort, projDir,
                jvmArgs, appArgs, null, true);

        System.out.println("  PID: " + appProcess.pid());

        // Block until the app process exits
        int exitCode = appProcess.waitFor();

        // Clean up registry and staging
        InstanceRegistry.unregister(webInstanceName);
        if (stagingProcess != null) {
            InstanceRegistry.unregister(stagingInstanceName);
            if (stagingProcess.isAlive()) {
                stagingProcess.destroy();
            }
        }

        return exitCode;
    }

    /**
     * Derive a registry instance name from the project directory.
     * Format: projectDirName-suffix (e.g., "my-rag-app-web", "my-rag-app-staging")
     */
    static String instanceName(File projDir, String suffix) {
        return projDir.getName() + "-" + suffix;
    }

    /**
     * Resolve the project directory from --project-dir or the current directory.
     * Validates that it looks like a kompile project.
     */
    private File resolveProjectDir() {
        File dir = projectDir != null ? projectDir : new File(System.getProperty("user.dir"));

        if (!dir.isDirectory()) {
            System.err.println("Not a directory: " + dir.getAbsolutePath());
            return null;
        }

        File pomFile = new File(dir, "pom.xml");
        if (!pomFile.exists()) {
            System.err.println("No pom.xml found in: " + dir.getAbsolutePath());
            System.err.println("Run this command from a kompile project directory,");
            System.err.println("or use --project-dir to specify one.");
            System.err.println("\nCreate a new project with: kompile init-project");
            return null;
        }

        // Verify it's a kompile project by checking for kompile dependencies
        try {
            String pomContent = Files.readString(pomFile.toPath());
            if (!pomContent.contains("ai.kompile")) {
                System.err.println("Directory does not appear to be a kompile project: " + dir.getAbsolutePath());
                System.err.println("The pom.xml does not reference ai.kompile modules.");
                return null;
            }
        } catch (IOException e) {
            System.err.println("Failed to read pom.xml: " + e.getMessage());
            return null;
        }

        return dir;
    }

    /**
     * Parse the pom.xml to extract artifactId and version for JAR discovery.
     */
    private PomInfo parsePom(File projDir) {
        File pomFile = new File(projDir, "pom.xml");
        try {
            String content = Files.readString(pomFile.toPath());

            String artifactId = extractPomElement(content, "artifactId");
            String version = extractPomElement(content, "version");

            if (artifactId == null) {
                System.err.println("Could not parse artifactId from pom.xml");
                return null;
            }
            if (version == null) {
                version = "0.1.0-SNAPSHOT"; // safe default
            }

            return new PomInfo(artifactId, version);
        } catch (IOException e) {
            System.err.println("Failed to read pom.xml: " + e.getMessage());
            return null;
        }
    }

    /**
     * Extract a top-level element from pom.xml content.
     * Skips elements inside &lt;parent&gt; blocks.
     */
    private String extractPomElement(String content, String element) {
        // Remove parent block to avoid matching parent's artifactId/version
        String withoutParent = content.replaceAll("(?s)<parent>.*?</parent>", "");
        Pattern pattern = Pattern.compile("<" + element + ">([^<]+)</" + element + ">");
        Matcher matcher = pattern.matcher(withoutParent);
        if (matcher.find()) {
            return matcher.group(1).trim();
        }
        return null;
    }

    /**
     * Find the built application JAR in the target/ directory.
     * Looks for &lt;artifactId&gt;-&lt;version&gt;.jar first, then falls back to
     * scanning for any Spring Boot fat JAR.
     */
    private File findAppJar(File projDir, PomInfo pomInfo) {
        File targetDir = new File(projDir, "target");
        if (!targetDir.isDirectory()) {
            return null;
        }

        // Try exact match first
        File exactJar = new File(targetDir, pomInfo.artifactId + "-" + pomInfo.version + ".jar");
        if (exactJar.isFile()) {
            return exactJar;
        }

        // Fallback: scan for any JAR that isn't .original (Spring Boot repackaged)
        File[] jars = targetDir.listFiles((dir, name) ->
                name.endsWith(".jar") && !name.endsWith(".original") && !name.endsWith("-sources.jar"));
        if (jars != null && jars.length > 0) {
            // Sort by modification time, most recent first
            Arrays.sort(jars, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            return jars[0];
        }

        return null;
    }

    /**
     * Start the model staging server from the project's staging/ directory
     * or from the global component install, using ServiceManager.
     */
    private Process startStagingServer(File projDir, String stagingInstanceName, File logDir) {
        // Check if already running on the target port
        if (serviceManager.checkHealth(stagingPort)) {
            System.out.println("  Staging: already running on port " + stagingPort);
            return null;
        }

        // Find the staging server JAR/executable
        File stagingJar = findStagingJar(projDir);
        if (stagingJar == null) {
            System.out.println("  Staging: not found (install with: kompile install kompile-model-staging)");
            return null;
        }

        // Build staging-specific app args
        List<String> stagingAppArgs = new ArrayList<>();
        stagingAppArgs.add("--server");
        File modelsDir = new File(projDir, "data/models");
        if (modelsDir.isDirectory()) {
            stagingAppArgs.add("--kompile.staging.model-dir=" + modelsDir.getAbsolutePath());
            stagingAppArgs.add("--kompile.staging.staging-dir=" +
                    new File(modelsDir, ".staging").getAbsolutePath());
        }

        System.out.println("  Starting staging server on port " + stagingPort + "...");

        try {
            Process process = serviceManager.startProjectComponent(
                    stagingInstanceName, TYPE_STAGING, stagingJar, stagingPort,
                    projDir, null, stagingAppArgs, logDir, false);

            // Wait for health
            boolean healthy = false;
            long deadline = System.currentTimeMillis() + (STAGING_STARTUP_TIMEOUT_SECONDS * 1000L);
            while (System.currentTimeMillis() < deadline) {
                if (!process.isAlive()) {
                    System.err.println("  Staging server exited unexpectedly. Check data/logs/" +
                            stagingInstanceName + ".err.log");
                    InstanceRegistry.unregister(stagingInstanceName);
                    return null;
                }
                if (serviceManager.checkHealth(stagingPort)) {
                    healthy = true;
                    break;
                }
                Thread.sleep(2000);
            }

            if (healthy) {
                System.out.println("  Staging: running on port " + stagingPort + " (PID: " + process.pid() + ")");
            } else {
                System.out.println("  Staging: started but health check timed out (PID: " + process.pid() + ")");
                System.out.println("           It may still be initializing. Check data/logs/" +
                        stagingInstanceName + ".out.log");
            }

            return process;
        } catch (Exception e) {
            System.err.println("  Failed to start staging server: " + e.getMessage());
            return null;
        }
    }

    /**
     * Find the staging server JAR — checks project-local staging/ directory first,
     * then falls back to the global component install at ~/.kompile/components/.
     */
    private File findStagingJar(File projDir) {
        File stagingDir = new File(projDir, "staging");

        // 1. Check project-local native executable
        File nativeExe = new File(stagingDir, "kompile-model-staging");
        if (nativeExe.isFile() && nativeExe.canExecute()) {
            return nativeExe;
        }

        // 2. Check project-local JARs
        if (stagingDir.isDirectory()) {
            File[] localJars = stagingDir.listFiles(
                    (dir, name) -> name.startsWith("kompile-model-staging") && name.endsWith(".jar"));
            if (localJars != null && localJars.length > 0) {
                try {
                    return localJars[0].toPath().toRealPath().toFile();
                } catch (IOException e) {
                    return localJars[0];
                }
            }
        }

        // 3. Fallback: global component install
        return findGlobalStagingJar();
    }

    /**
     * Find the staging server JAR from the global component install at
     * ~/.kompile/components/kompile-model-staging/
     */
    private File findGlobalStagingJar() {
        ComponentRegistry registry = new ComponentRegistry();
        File installed = registry.findInstalledJar(ComponentRegistry.KOMPILE_MODEL_STAGING);
        if (installed != null && installed.isFile()) {
            return installed;
        }
        String home = System.getProperty("user.home");
        File globalDir = new File(home, ".kompile/components/kompile-model-staging");
        if (!globalDir.isDirectory()) {
            return null;
        }

        // Check for native image first
        File nativeExe = new File(globalDir, "kompile-model-staging");
        if (nativeExe.isFile() && nativeExe.canExecute()) {
            return nativeExe;
        }

        // Search versioned directories for JAR
        File[] versionDirs = globalDir.listFiles(File::isDirectory);
        if (versionDirs == null || versionDirs.length == 0) {
            return null;
        }

        Arrays.sort(versionDirs, (a, b) -> b.getName().compareTo(a.getName()));

        for (File versionDir : versionDirs) {
            File[] jars = versionDir.listFiles(
                    (dir, name) -> name.startsWith("kompile-model-staging") && name.endsWith(".jar"));
            if (jars != null && jars.length > 0) {
                return jars[0];
            }
        }

        return null;
    }

    /**
     * Invoke Maven to rebuild the project.
     */
    private int invokeMavenBuild(File projDir) throws MavenInvocationException {
        File pomFile = new File(projDir, "pom.xml");
        InvocationRequest request = new DefaultInvocationRequest();
        request.setPomFile(pomFile);

        List<String> goals = new ArrayList<>();
        if (javacppPlatform != null && !javacppPlatform.isEmpty()) {
            goals.add("-Djavacpp.platform=" + javacppPlatform);
            goals.add("-Dorg.eclipse.python4j.numpyimport=false");
        }
        goals.add("clean");
        goals.add("package");
        request.setGoals(goals);

        Properties sysProps = new Properties();
        sysProps.setProperty("skipTests", "true");
        request.setProperties(sysProps);

        Invoker invoker = new DefaultInvoker();
        File effectiveMaven = resolveMavenHome();
        if (effectiveMaven == null) {
            System.err.println("Maven not found. Use --mavenHome to specify.");
            return 1;
        }

        request.setMavenOpts("-Dfile.encoding=UTF-8");
        invoker.setMavenHome(effectiveMaven);
        invoker.setWorkingDirectory(projDir);
        invoker.setOutputHandler(System.out::println);
        invoker.setErrorHandler(System.err::println);

        InvocationResult result = invoker.execute(request);
        if (result.getExitCode() != 0) {
            if (result.getExecutionException() != null) {
                result.getExecutionException().printStackTrace(System.err);
            }
            return 1;
        }

        System.out.println("Build successful.\n");
        return 0;
    }

    private File resolveMavenHome() {
        if (mavenHome != null && mavenHome.exists()) return mavenHome;
        return EnvironmentUtils.defaultMavenHome();
    }

    // ─── Subcommands ────────────────────────────────────────────────────────────

    /**
     * Explicit {@code kompile web start} subcommand. Launches the installed Web Chat
     * Harness on its stable default port (8081) without requiring a build or checkout,
     * or a specific {@code --app} / {@code --project-dir} when requested.
     */
    @Command(name = "start",
            description = "Start the installed Kompile web harness (default: chat-harness on :8081) or a specific --app.",
            mixinStandardHelpOptions = true)
    public static class StartCommand implements Callable<Integer> {

        @Option(names = {"--project-dir", "-d"},
                description = "Path to a kompile project directory. Forces project mode.")
        private File projectDir;

        @Option(names = {"--app"},
                description = "Web application to launch: auto (default, chat-harness :8081), chat-harness (:8081), " +
                        "crawl-manager (:8082), contextual-intelligence (:8083), coding-tools (:8084), kourier (:8085), " +
                        "model-staging (:8090), admin (:8080).",
                defaultValue = "auto")
        private String appPersona;

        @Option(names = {"--port", "-p"},
                description = "Port for the web application. Defaults to the selected app's port " +
                        "(8081 default/chat-harness, 8082 crawl-manager, 8083 contextual-intelligence, " +
                        "8084 coding-tools, 8085 kourier, 8090 model-staging, 8080 admin).")
        private Integer appPort;

        @Option(names = {"--staging-port"},
                description = "Port for the model staging server in project mode. Default: 8090",
                defaultValue = "8090")
        private int stagingPort;

        @Option(names = {"--no-staging"},
                description = "Skip starting the model staging server",
                defaultValue = "false")
        private boolean noStaging;

        @Option(names = {"--build", "-b"},
                description = "Rebuild the project before starting (project mode only)",
                defaultValue = "false")
        private boolean rebuild;

        @Option(names = {"--no-open"},
                description = "Do not automatically open the browser",
                defaultValue = "false")
        private boolean noOpenBrowser;

        @Option(names = {"--daemon", "-D"},
                description = "Run detached in the background (survives terminal/SSH close) with logs under ~/.kompile/logs/components/",
                defaultValue = "false")
        private boolean daemon;

        @Option(names = {"--https", "--tls"},
                description = "Serve HTTPS directly on the primary port (plus a zero-warning loopback HTTP companion port). " +
                        "Uses Let's Encrypt (--acme-domain or Tailscale) when configured, otherwise falls back to Local CA.",
                defaultValue = "false")
        private boolean https;

        @Option(names = {"--no-https"},
                description = "Disable automatic companion HTTPS listener (HTTP only).",
                defaultValue = "false")
        private boolean noHttps;

        @Option(names = {"--http-redirect-port"},
                description = "Optional plain-HTTP port that 308-redirects all requests to HTTPS (auto-defaults to 80 when --port=443 with TLS).")
        private Integer httpRedirectPort;

        @Option(names = {"--direct"},
                description = "Zero-config browser-trusted Let's Encrypt HTTPS for LAN/Tailscale via Kompile Direct (*.direct.getkompile.com; no domain or Cloudflare account needed; implies --https).",
                defaultValue = "false")
        private boolean direct;

        @Option(names = {"--direct-broker-url"},
                description = "Override the Kompile Direct DNS-01 broker URL (default: https://direct-dns.getkompile.com).")
        private String directBrokerUrl;

        @Option(names = {"--acme-domain"},
                description = "Obtain/renew a real browser-trusted Let's Encrypt certificate via ACME DNS-01 for this domain (works with private LAN/Tailscale IPs; implies --https).")
        private String acmeDomain;

        @Option(names = {"--acme-email"},
                description = "Optional contact email for Let's Encrypt ACME account registration.")
        private String acmeEmail;

        @Option(names = {"--acme-dns"},
                description = "DNS-01 provider for --acme-domain: cloudflare (default, uses CLOUDFLARE_API_TOKEN) or cmd (uses --acme-dns-cmd).",
                defaultValue = "cloudflare")
        private String acmeDnsProvider;

        @Option(names = {"--acme-dns-cmd"},
                description = "External DNS-01 hook script invoked as `<cmd> present|cleanup <fqdn> <txtValue>`.")
        private String acmeDnsCmd;

        @Option(names = {"--acme-staging"},
                description = "Use Let's Encrypt staging directory for testing ACME DNS-01.",
                defaultValue = "false")
        private boolean acmeStaging;

        @Option(names = {"--tls-cert"},
                description = "Path to a custom PEM certificate/fullchain file (implies --https; pair with --tls-key or KOMPILE_WEB_TLS_KEY).")
        private File tlsCert;

        @Option(names = {"--tls-key"},
                description = "Path to a custom PEM private key file (implies --https; pair with --tls-cert or KOMPILE_WEB_TLS_CERT).")
        private File tlsKey;

        @Option(names = {"--jvm-args"},
                description = "Additional JVM arguments for the web application (comma-separated)",
                split = ",")
        private List<String> jvmArgs;

        @Option(names = {"--javacppPlatform"},
                description = "JavaCPP platform (e.g., linux-x86_64)",
                defaultValue = "linux-x86_64")
        private String javacppPlatform;

        @Option(names = {"--mavenHome"},
                description = "Path to Maven installation")
        private File mavenHome;

        boolean isDaemon() {
            return daemon;
        }

        boolean isHttps() {
            return https || direct || tlsCert != null || tlsKey != null || (acmeDomain != null && !acmeDomain.isBlank());
        }

        @Override
        public Integer call() throws Exception {
            WebCommand delegate = new WebCommand();
            delegate.projectDir = this.projectDir;
            delegate.appPersona = this.appPersona;
            delegate.appPort = this.appPort;
            delegate.stagingPort = this.stagingPort;
            delegate.noStaging = this.noStaging;
            delegate.rebuild = this.rebuild;
            delegate.noOpenBrowser = this.noOpenBrowser;
            delegate.daemon = this.daemon;
            delegate.https = this.https;
            delegate.noHttps = this.noHttps;
            delegate.httpRedirectPort = this.httpRedirectPort;
            delegate.direct = this.direct;
            delegate.directBrokerUrl = this.directBrokerUrl;
            delegate.acmeDomain = this.acmeDomain;
            delegate.acmeEmail = this.acmeEmail;
            delegate.acmeDnsProvider = this.acmeDnsProvider;
            delegate.acmeDnsCmd = this.acmeDnsCmd;
            delegate.acmeStaging = this.acmeStaging;
            delegate.tlsCert = this.tlsCert;
            delegate.tlsKey = this.tlsKey;
            delegate.jvmArgs = this.jvmArgs;
            delegate.javacppPlatform = this.javacppPlatform;
            delegate.mavenHome = this.mavenHome;
            return delegate.call();
        }
    }

    /**
     * Stop running kompile web instances for a project or the global instance.
     */
    @Command(name = "stop",
            description = "Stop running Kompile web application instances (project, global, or a specific --app).",
            mixinStandardHelpOptions = true)
    public static class StopCommand implements Callable<Integer> {

        @Option(names = {"--project-dir", "-d"},
                description = "Path to the kompile project directory.")
        private File projectDir;

        @Option(names = {"--app"},
                description = "Stop running instances of a specific web app: chat-harness, crawl-manager, " +
                        "contextual-intelligence, coding-tools, kourier, model-staging, admin.")
        private String appPersona;

        @Option(names = {"--all"},
                description = "Stop all running Kompile web instances (admin, chat-harness, crawl-manager, " +
                        "contextual-intelligence, coding-tools, kourier, model-staging) across all projects",
                defaultValue = "false")
        private boolean stopAll;

        @Override
        public Integer call() throws Exception {
            ServiceManager manager = new ServiceManager();

            if (appPersona != null && !appPersona.isBlank() && !isAutoPersona(appPersona)) {
                Optional<WebAppTarget> resolved = WebAppTarget.resolve(appPersona);
                if (resolved.isEmpty()) {
                    System.err.println("Unknown web application: '" + appPersona + "'");
                    System.err.println("Valid --app values: " + WebAppTarget.validNamesSummary());
                    return 1;
                }
                return stopAppInstances(manager, resolved.get());
            }

            if (stopAll) {
                return stopAllWebInstances(manager);
            }

            if (projectDir != null) {
                // Explicit project mode: stop by project dir or name
                String projPath = projectDir.getAbsolutePath();
                List<InstanceInfo> projectInstances = InstanceRegistry.findByProjectDir(projPath);

                if (!projectInstances.isEmpty()) {
                    for (InstanceInfo info : projectInstances) {
                        ProcessResult result = manager.stopByName(info.getName());
                        if (result.hasError()) {
                            System.err.println("  " + result.getMessage());
                        }
                    }
                    return 0;
                }

                // Fallback: try name-based lookup
                boolean stoppedAny = false;
                stoppedAny |= tryStopByName(manager, instanceName(projectDir, "web"), "Web application");
                stoppedAny |= tryStopByName(manager, instanceName(projectDir, "staging"), "Staging server");

                if (!stoppedAny) {
                    System.out.println("No running kompile web instances found for project: " + projectDir.getAbsolutePath());
                    System.out.println("Check all instances with: kompile manage list");
                    System.out.println("Or stop all web instances with: kompile web stop --all");
                }
            } else {
                // Default installed mode: stop running chat-harness (and global admin if running)
                boolean stoppedAny = false;
                for (InstanceInfo info : InstanceRegistry.listAll()) {
                    if (WebAppTarget.CHAT_HARNESS.matchesInstanceType(info.getType())
                            || GLOBAL_INSTANCE_NAME.equals(info.getName())) {
                        ProcessResult result = manager.stopByName(info.getName());
                        if (!result.hasError()) {
                            stoppedAny = true;
                        } else {
                            System.err.println("  " + result.getMessage());
                        }
                    }
                }
                if (!stoppedAny) {
                    System.out.println("No running kompile web harness instance found.");
                    System.out.println("To stop another companion app, pass --app <name> or --all.");
                    System.out.println("Check all instances with: kompile web status --all");
                }
            }

            return 0;
        }

        private int stopAppInstances(ServiceManager manager, WebAppTarget target) throws Exception {
            List<InstanceInfo> allInstances = InstanceRegistry.listAll();
            boolean stoppedAny = false;
            for (InstanceInfo info : allInstances) {
                if (target.matchesInstanceType(info.getType())) {
                    ProcessResult result = manager.stopByName(info.getName());
                    if (!result.hasError()) {
                        stoppedAny = true;
                    } else {
                        System.err.println("  " + result.getMessage());
                    }
                }
            }
            if (!stoppedAny) {
                System.out.println("No running " + target.canonicalName() + " instances found.");
            }
            return 0;
        }

        private int stopAllWebInstances(ServiceManager manager) throws Exception {
            List<InstanceInfo> allInstances = InstanceRegistry.listAll();
            boolean stoppedAny = false;

            for (InstanceInfo info : allInstances) {
                if (isWebInstanceType(info.getType())) {
                    ProcessResult result = manager.stopByName(info.getName());
                    if (!result.hasError()) {
                        stoppedAny = true;
                    }
                }
            }

            if (!stoppedAny) {
                System.out.println("No running kompile web instances found.");
            }
            return 0;
        }

        private boolean tryStopByName(ServiceManager manager, String name, String label) {
            try {
                ProcessResult result = manager.stopByName(name);
                return !result.hasError();
            } catch (Exception e) {
                System.err.println("Failed to stop " + label + ": " + e.getMessage());
                return false;
            }
        }
    }

    /**
     * Show status of kompile web instances for a project, companion apps, or all instances.
     */
    @Command(name = "status",
            description = "Show status of Kompile web application instances (project, global/companions, or a specific --app).",
            mixinStandardHelpOptions = true)
    public static class StatusCommand implements Callable<Integer> {

        @Option(names = {"--project-dir", "-d"},
                description = "Path to the kompile project directory. Default: current directory")
        private File projectDir;

        @Option(names = {"--app"},
                description = "Filter status to a specific web app: chat-harness, crawl-manager, " +
                        "contextual-intelligence, coding-tools, kourier, model-staging, admin.")
        private String appPersona;

        @Option(names = {"--all"},
                description = "Show all Kompile web instances (admin, chat-harness, crawl-manager, " +
                        "contextual-intelligence, coding-tools, kourier, model-staging) across all projects",
                defaultValue = "false")
        private boolean showAll;

        @Option(names = {"--json"},
                description = "Output as JSON",
                defaultValue = "false")
        private boolean jsonOutput;

        @Override
        public Integer call() throws Exception {
            ServiceManager manager = new ServiceManager();

            if (appPersona != null && !appPersona.isBlank() && !isAutoPersona(appPersona)) {
                Optional<WebAppTarget> resolved = WebAppTarget.resolve(appPersona);
                if (resolved.isEmpty()) {
                    System.err.println("Unknown web application: '" + appPersona + "'");
                    System.err.println("Valid --app values: " + WebAppTarget.validNamesSummary());
                    return 1;
                }
                return showAppInstances(manager, resolved.get());
            }

            if (showAll) {
                return showAllWebInstances(manager);
            }

            System.out.println("Kompile Web Status");
            System.out.println("==================");

            if (projectDir != null) {
                System.out.println("  Mode:    project");
                System.out.println("  Project: " + projectDir.getAbsolutePath());
                System.out.println();

                List<InstanceInfo> projectInstances = InstanceRegistry.findByProjectDir(projectDir.getAbsolutePath());

                if (!projectInstances.isEmpty()) {
                    for (InstanceInfo info : projectInstances) {
                        printStatus(manager, info.getName(), info.getType());
                    }
                } else {
                    printStatus(manager, instanceName(projectDir, "web"), "Web Application");
                    printStatus(manager, instanceName(projectDir, "staging"), "Staging Server");
                }
            } else {
                System.out.println("  Mode:    installed (~/.kompile)");
                System.out.println();
                boolean found = false;
                for (InstanceInfo info : InstanceRegistry.listAll()) {
                    if (isWebInstanceType(info.getType())) {
                        found = true;
                        printStatus(manager, info.getName(), info.getName());
                    }
                }
                if (!found) {
                    System.out.println("  chat-harness: not running (default port "
                            + WebAppTarget.CHAT_HARNESS.defaultPort() + ")");
                }
            }

            return 0;
        }

        private int showAppInstances(ServiceManager manager, WebAppTarget target) throws Exception {
            System.out.println("Kompile Web Status (" + target.canonicalName() + ")");
            System.out.println("=".repeat(21 + target.canonicalName().length()));
            System.out.println();
            boolean found = false;
            for (InstanceInfo info : InstanceRegistry.listAll()) {
                if (target.matchesInstanceType(info.getType())) {
                    found = true;
                    printStatus(manager, info.getName(), info.getName());
                }
            }
            if (!found) {
                System.out.println("  " + target.canonicalName() + ": not running (default port " + target.defaultPort() + ")");
            }
            return 0;
        }

        private int showAllWebInstances(ServiceManager manager) throws Exception {
            System.out.println("Kompile Web Instances (all apps & projects)");
            System.out.println("===========================================");
            System.out.println();

            List<InstanceInfo> allInstances = InstanceRegistry.listAll();
            boolean found = false;

            System.out.printf("%-34s %-34s %-10s %-8s %-6s %-30s%n",
                    "INSTANCE", "TYPE", "STATUS", "PID", "PORT", "PROJECT");
            System.out.println("-".repeat(126));

            for (InstanceInfo info : allInstances) {
                if (isWebInstanceType(info.getType())) {
                    found = true;
                    ComponentStatus status = manager.getInstanceStatus(info.getName());
                    String projectLabel = info.getProjectDir() != null ?
                            info.getProjectDir() : "(global)";
                    System.out.printf("%-34s %-34s %s %-8s %-8s %-6s %-30s%n",
                            info.getName(),
                            info.getType(),
                            status.getStatusIcon(),
                            status.getStatus(),
                            status.getPid().map(Object::toString).orElse("-"),
                            status.getPort().map(Object::toString).orElse("-"),
                            projectLabel);
                }
            }

            if (!found) {
                System.out.println("  (no web instances running)");
            }
            System.out.println();

            return 0;
        }

        private void printStatus(ServiceManager manager, String instanceName, String label) {
            ComponentStatus status = manager.getInstanceStatus(instanceName);
            if ("not_running".equals(status.getStatus())) {
                System.out.printf("  %-20s  not running%n", label + ":");
            } else {
                System.out.printf("  %-20s  %s %s  port=%s  pid=%s  %s%n",
                        label + ":",
                        status.getStatusIcon(),
                        status.getStatus(),
                        status.getPort().map(Object::toString).orElse("-"),
                        status.getPid().map(Object::toString).orElse("-"),
                        status.getUrl().orElse(""));
            }
        }
    }

    /**
     * Zero-certificate loopback proxy exposing any remote LAN or Tailscale Kompile web harness at
     * {@code http://<peer>.localhost:<port>} — a full W3C Secure Context (WebGPU + OPFS) in
     * Firefox, Chrome, Safari, and Edge with zero TLS certificate or Root CA installation.
     */
    @Command(name = "connect",
            description = "Open a remote LAN/Tailscale Kompile web harness via a local http://<peer>.localhost proxy (zero certs, full WebGPU in Firefox/Chrome/Safari).",
            mixinStandardHelpOptions = true)
    public static class ConnectCommand implements Callable<Integer> {

        @Parameters(index = "0",
                description = "Registered peer name (e.g. thinkstationpgx-05fc, fedora), host[:port], or http(s):// URL.")
        private String target;

        @Option(names = {"--remote-port"},
                description = "Remote web harness port when not specified in target (default: 8081).",
                defaultValue = "8081")
        private int remotePort;

        @Option(names = {"--port", "-p"},
                description = "Local loopback port to bind on 127.0.0.1 (0 = pick automatically; default: 18081).",
                defaultValue = "18081")
        private int localPort;

        @Option(names = {"--no-open"},
                description = "Do not automatically open the local URL in the browser.",
                defaultValue = "false")
        private boolean noOpen;

        @Override
        public Integer call() throws Exception {
            Path home = Info.homeDirectory().toPath();
            ResolvedTarget resolved = resolveTarget(home, target, remotePort);
            if (resolved == null) {
                System.err.println("Could not resolve remote target: '" + target + "'");
                return 1;
            }
            LoopbackWebProxy proxy;
            try {
                proxy = new LoopbackWebProxy(resolved.host(), resolved.port(), resolved.scheme(), localPort);
            } catch (IOException bindErr) {
                proxy = new LoopbackWebProxy(resolved.host(), resolved.port(), resolved.scheme(), 0);
            }
            try (LoopbackWebProxy active = proxy) {
                active.start();
                boolean tls = active.isUpstreamTls();
                String label = LoopbackWebProxy.toLocalhostLabel(resolved.label());
                String localUrl = "http://" + label + ".localhost:" + active.localPort();
                String ipUrl = "http://127.0.0.1:" + active.localPort();
                System.out.println("Kompile Web Connect (Zero-Cert Secure Context)");
                System.out.println("==============================================");
                System.out.println("  Open:     " + localUrl);
                System.out.println("  Alt URL:  " + ipUrl);
                System.out.println("  Upstream: " + (tls ? "https://" : "http://") + resolved.host() + ":" + resolved.port());
                System.out.println("  Browsers: Firefox, Chrome, Edge, Safari — zero certs, full WebGPU & OPFS.");
                System.out.println("  Press Ctrl+C to disconnect.");
                if (!noOpen) {
                    new WebCommand().openBrowser(localUrl);
                }
                CountDownLatch latch = new CountDownLatch(1);
                Runtime.getRuntime().addShutdownHook(new Thread(latch::countDown));
                latch.await();
            }
            return 0;
        }

        record ResolvedTarget(String label, String host, int port, LoopbackWebProxy.UpstreamScheme scheme) {
        }

        static ResolvedTarget resolveTarget(Path home, String rawTarget, int defaultRemotePort) {
            if (rawTarget == null || rawTarget.isBlank()) {
                return null;
            }
            String trimmed = rawTarget.trim();
            if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
                URI uri = URI.create(trimmed);
                String host = uri.getHost();
                if (host == null || host.isBlank()) {
                    return null;
                }
                boolean isHttps = "https".equalsIgnoreCase(uri.getScheme());
                int port = uri.getPort() > 0 ? uri.getPort() : (isHttps ? 443 : defaultRemotePort);
                return new ResolvedTarget(
                        host,
                        host,
                        port,
                        isHttps ? LoopbackWebProxy.UpstreamScheme.HTTPS : LoopbackWebProxy.UpstreamScheme.HTTP);
            }
            String peerHost = BrowserOriginPolicyManager.resolveRegisteredPeerHost(home, trimmed);
            if (peerHost != null) {
                return new ResolvedTarget(trimmed, peerHost, defaultRemotePort, LoopbackWebProxy.UpstreamScheme.AUTO);
            }
            URI uri = URI.create("tcp://" + trimmed);
            String host = uri.getHost();
            if (host == null || host.isBlank()) {
                return null;
            }
            int port = uri.getPort() > 0 ? uri.getPort() : defaultRemotePort;
            return new ResolvedTarget(host, host, port, LoopbackWebProxy.UpstreamScheme.AUTO);
        }
    }

    /**
     * Configure Chrome / Chromium / Edge / Brave to treat plain-HTTP LAN/Tailscale Kompile origins
     * as full Secure Contexts (unlocking WebGPU + OPFS with zero HTTPS certs or warnings).
     */
    @Command(name = "trust-browser",
            description = "Configure Chrome/Chromium/Edge/Brave policy (OverrideSecurityRestrictionsOnInsecureOrigin) for zero-cert LAN/Tailscale HTTP WebGPU.",
            mixinStandardHelpOptions = true)
    public static class TrustBrowserCommand implements Callable<Integer> {

        @Parameters(arity = "0..*",
                description = "Optional explicit origins or hosts (e.g. http://192.168.1.194:8081 192.168.1.174). Defaults to local LAN/Tailscale IPs + registered peers.")
        private List<String> origins;

        @Option(names = {"--port", "-p"},
                description = "Default port for bare hostnames/IPs (default: 8081).",
                defaultValue = "8081")
        private int defaultPort;

        @Option(names = {"--no-auto"},
                description = "Do not auto-add local LAN IPs and registered Kompile peers; only use explicit arguments.",
                defaultValue = "false")
        private boolean noAuto;

        @Option(names = {"--gui"},
                description = "Use OS graphical elevation prompt (pkexec on Linux) when writing /etc/opt/chrome/policies/managed.",
                defaultValue = "false")
        private boolean gui;

        @Option(names = {"--print-only"},
                description = "Print generated policy JSON and commands without modifying system files.",
                defaultValue = "false")
        private boolean printOnly;

        @Option(names = {"--json"},
                description = "Output result as JSON.",
                defaultValue = "false")
        private boolean json;

        @Override
        public Integer call() throws Exception {
            Path home = Info.homeDirectory().toPath();
            List<String> resolved = BrowserOriginPolicyManager.collectOrigins(home, origins, defaultPort, !noAuto);
            BrowserOriginPolicyManager.PolicyResult result =
                    BrowserOriginPolicyManager.installPolicy(home, resolved, printOnly, gui);
            if (json) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("appliedLocally", result.appliedLocally());
                out.put("origins", result.origins());
                out.put("writtenPaths", result.writtenPaths().stream().map(Path::toString).toList());
                out.put("summary", result.summary());
                out.put("manualCommands", result.manualCommands());
                System.out.println(new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(out));
                return 0;
            }
            System.out.println();
            System.out.println(result.summary());
            System.out.println("  Origins: " + String.join(", ", result.origins()));
            if (!result.writtenPaths().isEmpty()) {
                System.out.println("  Files:   " + result.writtenPaths());
            }
            System.out.println();
            System.out.println("Manual / Remote Client Commands:");
            for (Map.Entry<String, String> e : result.manualCommands().entrySet()) {
                System.out.printf("  %-26s %s%n", e.getKey() + ":", e.getValue());
            }
            System.out.println();
            System.out.println("Note: Chrome/Chromium/Edge/Brave support direct HTTP LAN Secure Contexts.");
            System.out.println("      For Firefox or Safari, use `kompile web connect <host>` (zero certs) or `--acme-domain <domain>` (Let's Encrypt).");
            System.out.println();
            return 0;
        }
    }

    /**
     * Generate/upgrade Kompile's Local Root CA and install or print trust instructions so browsers
     * trust {@code kompile web --https} without insecure-encryption warnings.
     */
    @Command(name = "trust-ca",
            description = "Install or print trust instructions for Kompile's Local Root CA so browsers trust HTTPS with zero warnings.",
            mixinStandardHelpOptions = true)
    public static class TrustCaCommand implements Callable<Integer> {

        @Option(names = {"--regen", "--regenerate"},
                description = "Force regeneration of the CA-signed server leaf certificate (keeps the Root CA if valid).",
                defaultValue = "false")
        private boolean regenerate;

        @Option(names = {"--print-path"},
                description = "Print only the path to kompile-root-ca.crt and exit.",
                defaultValue = "false")
        private boolean printPath;

        @Option(names = {"--gui"},
                description = "Use the OS graphical authorization prompt (pkexec on Linux desktop) to install the CA system-wide without manual commands.",
                defaultValue = "false")
        private boolean gui;

        @Option(names = {"--json"},
                description = "Output TLS status and trust commands as JSON.",
                defaultValue = "false")
        private boolean json;

        @Override
        public Integer call() throws Exception {
            Path home = Info.homeDirectory().toPath();
            WebTlsKeystoreManager.TrustInstallResult result =
                    WebTlsKeystoreManager.installLocalRootCa(home, regenerate, gui);
            WebTlsKeystoreManager.TlsStatus status = WebTlsKeystoreManager.inspectStatus(home, true);

            if (printPath) {
                System.out.println(result.caCertPath().toAbsolutePath());
                return 0;
            }
            if (json) {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("installedLocally", result.installedLocally());
                payload.put("summary", result.summary());
                payload.put("caCertPath", result.caCertPath().toAbsolutePath().toString());
                payload.put("caFingerprintSha256", result.caFingerprintSha256());
                payload.put("mode", status.mode().name());
                payload.put("leafValidityDays", status.leafValidityDays());
                payload.put("leafSans", status.leafSans());
                payload.put("tailscaleDns", status.tailscaleDns());
                payload.put("tailscaleHint", status.tailscaleHint());
                payload.put("manualCommands", result.manualCommands());
                System.out.println(new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(payload));
                return 0;
            }

            System.out.println();
            System.out.println(result.summary());
            System.out.println("  CA Cert:     " + result.caCertPath().toAbsolutePath());
            if (result.caFingerprintSha256() != null && !result.caFingerprintSha256().isBlank()) {
                System.out.println("  SHA-256:     " + result.caFingerprintSha256());
            }
            System.out.println("  Leaf Valid:  " + status.leafValidityDays() + " days (SANs: " + String.join(", ", status.leafSans()) + ")");
            System.out.println();
            System.out.println("System / Browser Trust Commands (run once per client machine):");
            for (Map.Entry<String, String> entry : result.manualCommands().entrySet()) {
                System.out.printf("  %-18s %s%n", entry.getKey() + ":", entry.getValue());
            }
            System.out.println();
            System.out.println("Remote LAN / Mobile Clients:");
            System.out.println("  Download CA directly from a running HTTPS harness at:");
            System.out.println("    /api/agents/chat/sources/local-models/web-runner/tls/ca.crt");
            if (status.tailscaleHint() != null && !status.tailscaleHint().isBlank()) {
                System.out.println();
                System.out.println("Zero-Setup Tailscale Alternative:");
                System.out.println("  " + status.tailscaleHint());
            }
            System.out.println();
            return 0;
        }
    }

    // ─── Internal types ─────────────────────────────────────────────────────────

    private static class PomInfo {
        final String artifactId;
        final String version;

        PomInfo(String artifactId, String version) {
            this.artifactId = artifactId;
            this.version = version;
        }
    }
}
