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

package ai.kompile.cli.main.manage;

import ai.kompile.cli.common.logs.LogPaths;
import ai.kompile.cli.common.WebChatContext;
import ai.kompile.cli.common.config.HardwareAutoConfigurator;
import ai.kompile.cli.common.gc.SessionTmpPaths;
import ai.kompile.cli.common.http.KompileHttpClient;
import ai.kompile.cli.common.registry.InstanceInfo;
import ai.kompile.cli.common.registry.InstanceRegistry;
import ai.kompile.cli.common.util.JavaRuntimeLocator;
import ai.kompile.cli.common.JarIntegrity;
import ai.kompile.cli.main.install.registry.ComponentRegistry;
import org.zeroturnaround.exec.ProcessExecutor;
import org.zeroturnaround.exec.stream.LogOutputStream;

import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Manages the lifecycle of Kompile components (start, stop, status, restart).
 * Handles process management, health checking, and instance registration.
 */
public class ServiceManager {

    private static final int DEFAULT_STARTUP_TIMEOUT_SECONDS = 120;
    private static final int HEALTH_CHECK_TIMEOUT_MS = 5000;

    /**
     * Machine-sized default heap for a component/instance type when the caller
     * passed no -Xmx. Replaces the old fixed 4g default, which oversubscribed
     * small boxes and starved large ones.
     */
    private static String defaultHeapFor(String componentOrType) {
        HardwareAutoConfigurator.Tier tier = HardwareAutoConfigurator.currentTier();
        String key = componentOrType == null ? "" : componentOrType.toLowerCase();
        if (key.contains("staging")) {
            return HardwareAutoConfigurator.stagingHeapForTier(tier);
        }
        if (key.contains("serving")) {
            return HardwareAutoConfigurator.servingHeapForTier(tier);
        }
        return HardwareAutoConfigurator.appHeapForTier(tier);
    }

    /** Default directory for detached component stdout/stderr logs ({@code ~/.kompile/logs/components}). */
    public static File defaultComponentLogDir() {
        return new File(LogPaths.logsDirectory(), "components");
    }

    private static File[] componentLogFiles(String componentId) {
        File dir = defaultComponentLogDir();
        String safeName = safeFileName(componentId);
        return new File[] {
                new File(dir, safeName + ".out.log"),
                new File(dir, safeName + ".err.log")
        };
    }

    /**
     * Detaches a background child command into its own POSIX session on Linux when
     * {@code setsid} is available. Because a freshly spawned child is never a process
     * group leader, {@code setsid} calls {@code setsid(2)} in-place and {@code exec}s
     * the target without forking, preserving {@link Process#pid()} while insulating the
     * service from SSH/terminal {@code SIGHUP}.
     */
    public static List<String> detachCommandIfSupported(List<String> command) {
        if (command == null || command.isEmpty()) {
            return command;
        }
        String os = System.getProperty("os.name", "").toLowerCase();
        if (!os.contains("linux")) {
            return command;
        }
        String setsid = resolveSetsidBinary();
        if (setsid == null || setsid.equals(command.get(0))) {
            return command;
        }
        List<String> detached = new ArrayList<>(command.size() + 1);
        detached.add(setsid);
        detached.addAll(command);
        return detached;
    }

    static String resolveSetsidBinary() {
        for (String candidate : new String[] { "/usr/bin/setsid", "/bin/setsid" }) {
            File file = new File(candidate);
            if (file.isFile() && file.canExecute()) {
                return candidate;
            }
        }
        return null;
    }

    private static File nullDevice() {
        String os = System.getProperty("os.name", "").toLowerCase();
        return new File(os.contains("win") ? "NUL" : "/dev/null");
    }

    private static String safeFileName(String value) {
        if (value == null || value.isBlank()) {
            return "_unknown";
        }
        return value.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    /**
     * Start a component as a background process
     */
    public ProcessResult startComponent(String componentId, int port, List<String> jvmArgs, List<String> appArgs) throws Exception {
        ComponentRegistry registry = new ComponentRegistry();
        File jarFile = registry.findInstalledJar(componentId);

        if (jarFile == null) {
            return ProcessResult.error("Component not installed: " + componentId +
                    "\nInstall it with: kompile install " + componentId);
        }

        // Check if already running
        InstanceInfo existing = InstanceRegistry.findByType(componentId);
        if (existing != null) {
            Optional<ProcessHandle> process = ProcessHandle.of(existing.getPid());
            if (process.isPresent() && process.get().isAlive()) {
                return ProcessResult.error("Component already running: " + componentId + 
                        "\n  PID: " + existing.getPid() + 
                        "\n  Port: " + existing.getPort() +
                        "\n  URL: " + existing.getUrl());
            } else {
                // Stale registry entry - clean it up
                InstanceRegistry.unregister(componentId);
            }
        }

        // Build command
        File distributionHome = ComponentRegistry.inferDistributionHome(jarFile.toPath());
        List<String> command = buildLaunchCommand(
                componentId, jarFile, port, jvmArgs, appArgs, distributionHome, isWindowsHost());

        System.out.println("Starting " + componentId + "...");
        System.out.println("  JAR: " + jarFile.getAbsolutePath());
        System.out.println("  Port: " + port);
        System.out.println("  Command: " + String.join(" ", command));

        File[] logFiles = componentLogFiles(componentId);
        java.nio.file.Path logDirPath = ai.kompile.cli.common.SafePaths.resolveTrustedPrefix(logFiles[0].getParentFile().toPath());
        File logDir = logDirPath.toFile();
        if (!java.nio.file.Files.isDirectory(logDirPath)) {
            try {
                java.nio.file.Files.createDirectories(logDirPath);
            } catch (IOException e) {
                throw new IOException("Failed to create log directory: " + logDirPath + " (" + e.getMessage() + ")", e);
            }
        }

        // Start process
        ProcessBuilder componentBuilder = new ProcessBuilder(command)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(logFiles[0]))
                .redirectError(ProcessBuilder.Redirect.appendTo(logFiles[1]));
        SessionTmpPaths.applyTmpEnvironment(componentBuilder.environment(), null);
        Process process = componentBuilder.start();

        long pid = process.pid();
        System.out.println("  PID: " + pid);
        System.out.println("  Logs: " + logDir.getAbsolutePath());

        // Register instance
        InstanceInfo instanceInfo = InstanceInfo.builder()
                .name(componentId).type(componentId).port(port).pid(pid)
                .jarPath(jarFile.getAbsolutePath()).startedAt(java.time.Instant.now()).build();
        InstanceRegistry.register(instanceInfo);

        // Wait for startup
        System.out.println("  Waiting for service to start (timeout: " + DEFAULT_STARTUP_TIMEOUT_SECONDS + "s)...");
        boolean healthy = waitForHealth(port, DEFAULT_STARTUP_TIMEOUT_SECONDS);

        if (healthy) {
            System.out.println("  ✓ " + componentId + " started successfully on port " + port);
            return ProcessResult.success(componentId, pid, port);
        } else {
            System.err.println("  ⚠ Service started but health check failed");
            System.err.println("  Check logs with: kompile manage logs " + componentId);
            return ProcessResult.warning(componentId, pid, port, "Health check failed");
        }
    }

    /**
     * Stop a running component
     */
    public ProcessResult stopComponent(String componentId) throws Exception {
        InstanceInfo info = InstanceRegistry.findByType(componentId);
        
        if (info == null) {
            return ProcessResult.error("Component not found in registry: " + componentId + 
                    "\nList running components: kompile manage list");
        }

        Optional<ProcessHandle> processOpt = ProcessHandle.of(info.getPid());
        if (!processOpt.isPresent() || !processOpt.get().isAlive()) {
            InstanceRegistry.unregister(componentId);
            return ProcessResult.error("Component process not running (stale registry entry)");
        }

        ProcessHandle process = processOpt.get();
        System.out.println("Stopping " + componentId + " (PID: " + info.getPid() + ")...");

        // Try graceful shutdown first (SIGTERM)
        process.destroy();

        // Wait for termination (up to 10 seconds)
        try {
            boolean exited = process.onExit()
                    .get(10, java.util.concurrent.TimeUnit.SECONDS)
                    .isAlive();
            if (exited) {
                // Process still alive after SIGTERM, force kill
                System.out.println("  Graceful shutdown timed out, force killing...");
                process.destroyForcibly();
            }
        } catch (Exception e) {
            // Timeout or interrupted, force kill
            System.out.println("  Graceful shutdown failed, force killing...");
            process.destroyForcibly();
        }

        // Unregister
        InstanceRegistry.unregister(componentId);

        System.out.println("  ✓ " + componentId + " stopped");
        return ProcessResult.success(componentId, info.getPid(), info.getPort(), "stopped");
    }

    /**
     * Get status of a component
     */
    public ComponentStatus getComponentStatus(String componentId) {
        ComponentRegistry registry = new ComponentRegistry();
        boolean installed = registry.isInstalled(componentId);
        
        try {
            InstanceInfo info = InstanceRegistry.findByType(componentId);
            
            if (info == null) {
                return new ComponentStatus(componentId, "not_running", installed, null, null, null);
            }

            Optional<ProcessHandle> processOpt = ProcessHandle.of(info.getPid());
            boolean isAlive = processOpt.isPresent() && processOpt.get().isAlive();
            
            if (!isAlive) {
                // Clean up stale entry
                InstanceRegistry.unregister(componentId);
                return new ComponentStatus(componentId, "dead", installed, info.getPid(), info.getPort(), null);
            }

            // Check health
            boolean healthy = checkHealth(info.getPort());
            String status = healthy ? "running" : "unhealthy";
            
            return new ComponentStatus(componentId, status, installed, info.getPid(), info.getPort(), info.getUrl());

        } catch (Exception e) {
            return new ComponentStatus(componentId, "error", installed, null, null, e.getMessage());
        }
    }

    /**
     * List all components and their statuses
     */
    public List<ComponentStatus> listAllComponents() {
        ComponentRegistry registry = new ComponentRegistry();
        List<ComponentStatus> statuses = new ArrayList<>();

        for (ComponentRegistry.ComponentDescriptor descriptor : registry.listAllComponents()) {
            statuses.add(getComponentStatus(descriptor.getId()));
        }

        return statuses;
    }

    /**
     * Check if a service is healthy on a given port
     */
    public boolean checkHealth(int port) {
        return checkHealth(port, HEALTH_CHECK_TIMEOUT_MS);
    }

    public boolean checkHealth(int port, int timeoutMs) {
        String baseUrl = "http://localhost:" + port;
        if (new KompileHttpClient(baseUrl).isHealthy()) {
            return true;
        }
        // Non-persona services do not mount /api/setup/status. Probe their
        // stable read endpoints after the shared Kompile readiness check.
        if (probeHealthEndpoint(baseUrl + "/api/staging/models", timeoutMs)
                || probeHealthEndpoint(baseUrl + "/health", timeoutMs)
                || probeHealthEndpoint(baseUrl + "/", timeoutMs)) {
            return true;
        }
        // Also support services launched with --https / --tls on loopback.
        String httpsBase = "https://127.0.0.1:" + port;
        return probeLoopbackHttpsHealthEndpoint(httpsBase + "/api/setup/status", timeoutMs)
                || probeLoopbackHttpsHealthEndpoint(httpsBase + "/api/staging/models", timeoutMs)
                || probeLoopbackHttpsHealthEndpoint(httpsBase + "/health", timeoutMs)
                || probeLoopbackHttpsHealthEndpoint(httpsBase + "/", timeoutMs);
    }

    private boolean probeHealthEndpoint(String endpoint, int timeoutMs) {
        try {
            URL url = new URL(endpoint);
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            int responseCode = conn.getResponseCode();
            conn.disconnect();
            return responseCode >= 200 && responseCode < 300;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean probeLoopbackHttpsHealthEndpoint(String endpoint, int timeoutMs) {
        try {
            URL url = new URL(endpoint);
            String host = url.getHost();
            if (!"127.0.0.1".equals(host) && !"localhost".equalsIgnoreCase(host)) {
                return false;
            }
            HttpsURLConnection conn = (HttpsURLConnection) url.openConnection();
            conn.setSSLSocketFactory(loopbackHealthSslContext().getSocketFactory());
            conn.setHostnameVerifier((hostname, session) ->
                    "127.0.0.1".equals(hostname) || "localhost".equalsIgnoreCase(hostname));
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            int responseCode = conn.getResponseCode();
            conn.disconnect();
            return responseCode >= 200 && responseCode < 300;
        } catch (Exception e) {
            return false;
        }
    }

    private static SSLContext loopbackHealthSslContext() throws Exception {
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, new TrustManager[]{new X509TrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType) { }
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType) { }
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        }}, new SecureRandom());
        return ctx;
    }

    /**
     * Wait for service to become healthy
     */
    public boolean waitForHealth(int port, int timeoutSeconds) {
        return waitForHealth(port, timeoutSeconds, null);
    }

    /**
     * Wait for the service to become healthy, aborting as soon as {@code process} exits
     * (pass null for the plain port-only polling of {@link #waitForHealth(int, int)}).
     * When a process is supplied, a heartbeat line is printed every 15 seconds so a slow
     * boot never reads as a silent hang, and a child that died during startup returns
     * immediately instead of burning the rest of the timeout in silence.
     */
    public boolean waitForHealth(int port, int timeoutSeconds, Process process) {
        long startTime = System.currentTimeMillis();
        long timeoutMs = timeoutSeconds * 1000L;
        long nextHeartbeat = startTime + 15000;

        while (System.currentTimeMillis() - startTime < timeoutMs) {
            if (checkHealth(port)) {
                return true;
            }
            if (process != null && !process.isAlive()) {
                // Died on boot — polling a dead process for the rest of the timeout
                // only adds silence before the same error.
                return false;
            }
            if (process != null && System.currentTimeMillis() >= nextHeartbeat) {
                long remaining = Math.max(0, (startTime + timeoutMs - System.currentTimeMillis()) / 1000);
                System.out.println("  Still waiting for the service to accept requests... ("
                        + remaining + "s of " + timeoutSeconds + "s left)");
                nextHeartbeat += 15000;
            }
            try {
                Thread.sleep(2000); // Check every 2 seconds
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }

        return false;
    }

    /**
     * Start a project component from a specific JAR file.
     * Supports foreground (inherited IO) and background modes.
     *
     * @param instanceName registry name for this instance
     * @param type         component type (e.g., "kompile-app-main")
     * @param jarFile      path to the JAR or native executable
     * @param port         port to bind
     * @param workDir      working directory for the process
     * @param jvmArgs      extra JVM flags (may be null)
     * @param appArgs      extra application arguments (may be null)
     * @param logDir       directory for stdout/stderr log files (null = inherited IO)
     * @param foreground   true to inherit IO (blocking), false to redirect to log files
     * @return the started Process
     */
    public Process startProjectComponent(String instanceName, String type, File jarFile,
                                         int port, File workDir,
                                         List<String> jvmArgs, List<String> appArgs,
                                         File logDir, boolean foreground) throws IOException {
        return startProjectComponent(instanceName, type, jarFile, port, workDir,
                jvmArgs, appArgs, logDir, foreground, Map.of());
    }

    /** Explicit process environment works for both native executables and JVM children. */
    public Process startProjectComponent(String instanceName, String type, File jarFile,
                                         int port, File workDir,
                                         List<String> jvmArgs, List<String> appArgs,
                                         File logDir, boolean foreground,
                                         Map<String, String> environment) throws IOException {
        File distributionHome = ComponentRegistry.inferDistributionHome(jarFile.toPath());
        List<String> command = buildLaunchCommand(
                type, jarFile, port, jvmArgs, appArgs, distributionHome, isWindowsHost());

        List<String> launchCommand = (!foreground && logDir != null)
                ? detachCommandIfSupported(command)
                : command;

        ProcessBuilder pb = new ProcessBuilder(launchCommand);
        pb.directory(workDir);
        // Non-Spring managed services (including the endpoint topology REST surface) use this
        // launch context to select <project>/config instead of the standalone ~/.kompile/config.
        configureProjectEnvironment(pb.environment(), distributionHome, workDir, environment);

        if (foreground) {
            pb.inheritIO();
        } else if (logDir != null) {
            logDir.mkdirs();
            File devNull = nullDevice();
            if (devNull.exists()) {
                pb.redirectInput(ProcessBuilder.Redirect.from(devNull));
            }
            pb.redirectOutput(new File(logDir, instanceName + ".out.log"));
            pb.redirectError(new File(logDir, instanceName + ".err.log"));
        } else {
            // Pipe consumers read a single stream; without the merge, launch
            // errors (e.g. invalid jar) land on an unread stderr pipe.
            pb.redirectErrorStream(true);
        }

        Process process = pb.start();

        boolean httpsEnabled = appArgs != null && appArgs.stream()
                .anyMatch(arg -> arg != null && arg.equalsIgnoreCase("--server.ssl.enabled=true"));
        InstanceInfo info = InstanceInfo.builder()
                .name(instanceName).type(type).port(port).pid(process.pid())
                .jarPath(jarFile.getAbsolutePath()).projectDir(workDir.getAbsolutePath())
                .scheme(httpsEnabled ? "https" : "http")
                .startedAt(java.time.Instant.now()).build();
        InstanceRegistry.register(info);

        return process;
    }

    /**
     * Builds the argv for launching a managed component artifact (JAR, native binary, or fallback
     * launcher script).
     *
     * <p>Defense-in-depth for Windows and launcher scripts: if a caller passes a POSIX {@code #!}
     * wrapper script (such as {@code D:\Kompile\bin\kompile-kourier}) or a non-{@code .exe}
     * non-{@code .jar} path on Windows, prefer the sibling {@code lib/<name>.jar} launched via
     * Java (preserving all JVM args), falling back to {@code cmd.exe /c <name>.cmd} rather than
     * handing an extensionless bash script to Win32 {@code CreateProcess} (error 193).</p>
     */
    static List<String> buildLaunchCommand(String type,
                                           File artifact,
                                           int port,
                                           List<String> jvmArgs,
                                           List<String> appArgs,
                                           File distributionHome,
                                           boolean windows) {
        File effectiveArtifact = resolveRunnableArtifact(artifact, distributionHome, windows);
        String lowerName = effectiveArtifact.getName().toLowerCase(Locale.ROOT);
        List<String> command = new ArrayList<>();

        if (lowerName.endsWith(".jar")) {
            command.add(JavaRuntimeLocator.javaExecutable());
            if (jvmArgs != null) {
                command.addAll(jvmArgs);
            }
            boolean hasXmx = jvmArgs != null && jvmArgs.stream().anyMatch(arg -> arg.startsWith("-Xmx"));
            if (!hasXmx) {
                command.add("-Xmx" + defaultHeapFor(type));
            }
            if (!SessionTmpPaths.hasJvmTmpDirArg(jvmArgs)) {
                command.add(SessionTmpPaths.jvmTmpDirPropertyArg());
            }
            if (distributionHome != null) {
                command.add("-Dkompile.dist.home=" + distributionHome.getAbsolutePath());
            }
            command.add("-jar");
            command.add(effectiveArtifact.getAbsolutePath());
        } else if (windows && (lowerName.endsWith(".cmd") || lowerName.endsWith(".bat"))) {
            command.add("cmd.exe");
            command.add("/c");
            command.add(effectiveArtifact.getAbsolutePath());
        } else {
            command.add(effectiveArtifact.getAbsolutePath());
            if (!SessionTmpPaths.hasJvmTmpDirArg(appArgs)) {
                command.add(SessionTmpPaths.jvmTmpDirPropertyArg());
            }
            if (distributionHome != null) {
                command.add("-Dkompile.dist.home=" + distributionHome.getAbsolutePath());
            }
        }

        command.add("--server.port=" + port);
        if (appArgs != null) {
            command.addAll(appArgs);
        }
        return command;
    }

    static File resolveRunnableArtifact(File artifact, File distributionHome, boolean windows) {
        if (artifact == null) {
            return null;
        }
        String name = artifact.getName();
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".jar")) {
            return artifact;
        }
        boolean needsFallback = ComponentRegistry.isLauncherScript(artifact)
                || (windows && !lower.endsWith(".exe"));
        if (!needsFallback) {
            return artifact;
        }

        String baseName = name;
        int dot = baseName.lastIndexOf('.');
        if (dot > 0 && (lower.endsWith(".cmd") || lower.endsWith(".bat") || lower.endsWith(".sh") || lower.endsWith(".ps1"))) {
            baseName = baseName.substring(0, dot);
        }

        File distRoot = distributionHome;
        if (distRoot == null && artifact.getParentFile() != null
                && "bin".equalsIgnoreCase(artifact.getParentFile().getName())) {
            distRoot = artifact.getParentFile().getParentFile();
        }
        if (distRoot != null) {
            File siblingJar = new File(new File(distRoot, "lib"), baseName + ".jar");
            if (siblingJar.isFile() && JarIntegrity.isUsableJar(siblingJar)) {
                return siblingJar;
            }
        }

        if (windows) {
            if (lower.endsWith(".cmd") || lower.endsWith(".bat")) {
                return artifact;
            }
            File parent = artifact.getParentFile();
            if (parent != null) {
                File cmd = new File(parent, baseName + ".cmd");
                if (cmd.isFile()) {
                    return cmd;
                }
                File bat = new File(parent, baseName + ".bat");
                if (bat.isFile()) {
                    return bat;
                }
            }
        }
        return artifact;
    }

    private static boolean isWindowsHost() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    static void configureProjectEnvironment(Map<String, String> environment, File distributionHome,
                                            File workDir, Map<String, String> launchEnvironment) {
        SessionTmpPaths.applyTmpEnvironment(environment, null);
        environment.put("KOMPILE_PROJECT_ROOT", workDir.getAbsolutePath());
        configureDistributionEnvironment(environment, distributionHome);
        // Do not propagate the current CHAT server's context to ordinary managed launches.
        WebChatContext.clearEnvironment(environment);
        environment.putAll(launchEnvironment);
    }

    /**
     * Mirror the distribution launchers for components started indirectly by
     * {@code kompile project start/open}: keep the side-loaded native library
     * directory and backend bundle attached to the child process. This deliberately
     * uses path configuration only; no library is force-loaded.
     */
    static void configureDistributionEnvironment(Map<String, String> environment, File distributionHome) {
        if (distributionHome == null) {
            return;
        }
        File binDir = new File(distributionHome, "bin");
        File libDir = new File(distributionHome, "lib");
        environment.put("KOMPILE_DIST_HOME", distributionHome.getAbsolutePath());
        environment.putIfAbsent("KOMPILE_NATIVE_LIB_DIR", libDir.getAbsolutePath());
        prependPath(environment, "LD_LIBRARY_PATH", List.of(binDir, libDir));
        prependPath(environment, "DYLD_LIBRARY_PATH", List.of(binDir, libDir));
    }

    private static void prependPath(Map<String, String> environment, String key, List<File> directories) {
        String prefix = directories.stream()
                .map(File::getAbsolutePath)
                .reduce((left, right) -> left + File.pathSeparator + right)
                .orElse("");
        String existing = environment.get(key);
        environment.put(key, existing == null || existing.isBlank()
                ? prefix
                : prefix + File.pathSeparator + existing);
    }

    /**
     * Stop a running instance by its registry name.
     */
    public ProcessResult stopByName(String instanceName) throws Exception {
        InstanceInfo info;
        try {
            info = InstanceRegistry.get(instanceName);
        } catch (IOException e) {
            return ProcessResult.error("Failed to read instance registry: " + e.getMessage());
        }

        if (info == null) {
            return ProcessResult.error("Instance not found: " + instanceName);
        }

        Optional<ProcessHandle> processOpt = ProcessHandle.of(info.getPid());
        if (!processOpt.isPresent() || !processOpt.get().isAlive()) {
            InstanceRegistry.unregister(instanceName);
            return ProcessResult.error("Process not running (stale registry entry removed)");
        }

        ProcessHandle process = processOpt.get();
        System.out.println("Stopping " + instanceName + " (PID: " + info.getPid() + ")...");

        process.destroy();
        try {
            process.onExit().get(10, java.util.concurrent.TimeUnit.SECONDS);
        } catch (Exception e) {
            process.destroyForcibly();
        }

        InstanceRegistry.unregister(instanceName);
        System.out.println("  Stopped " + instanceName);
        return ProcessResult.success(instanceName, info.getPid(), info.getPort(), "stopped");
    }

    /**
     * Get the status of a named instance (as opposed to getComponentStatus which looks up by type).
     */
    public ComponentStatus getInstanceStatus(String instanceName) {
        try {
            InstanceInfo info = InstanceRegistry.get(instanceName);

            if (info == null) {
                return new ComponentStatus(instanceName, "not_running", false, null, null, null);
            }

            Optional<ProcessHandle> processOpt = ProcessHandle.of(info.getPid());
            boolean isAlive = processOpt.isPresent() && processOpt.get().isAlive();

            if (!isAlive) {
                InstanceRegistry.unregister(instanceName);
                return new ComponentStatus(instanceName, "dead", false, info.getPid(), info.getPort(), null);
            }

            boolean healthy = checkHealth(info.getPort());
            String status = healthy ? "running" : "unhealthy";
            return new ComponentStatus(instanceName, status, true, info.getPid(), info.getPort(), info.getUrl());

        } catch (Exception e) {
            return new ComponentStatus(instanceName, "error", false, null, null, e.getMessage());
        }
    }

    /**
     * Restart a component
     */
    public ProcessResult restartComponent(String componentId, int port, List<String> jvmArgs, List<String> appArgs) throws Exception {
        // Stop if running
        ProcessResult stopResult = stopComponent(componentId);
        if (stopResult.hasError()) {
            System.out.println("  " + stopResult.getMessage());
        }

        // Small delay to ensure port is freed
        Thread.sleep(2000);

        // Start
        return startComponent(componentId, port, jvmArgs, appArgs);
    }

    /**
     * Component status POJO
     */
    public static class ComponentStatus {
        private String componentId;
        private String status; // running, not_running, dead, unhealthy, error
        private boolean installed;
        private Long pid;
        private Integer port;
        private String url;
        private String message;

        public ComponentStatus(String componentId, String status, boolean installed, 
                               Long pid, Integer port, String urlOrMessage) {
            this.componentId = componentId;
            this.status = status;
            this.installed = installed;
            this.pid = pid;
            this.port = port;
            
            if (urlOrMessage != null && urlOrMessage.startsWith("http")) {
                this.url = urlOrMessage;
            } else {
                this.message = urlOrMessage;
            }
        }

        public String getComponentId() { return componentId; }
        public String getStatus() { return status; }
        public boolean isInstalled() { return installed; }
        public Optional<Long> getPid() { return Optional.ofNullable(pid); }
        public Optional<Integer> getPort() { return Optional.ofNullable(port); }
        public Optional<String> getUrl() { return Optional.ofNullable(url); }
        public Optional<String> getMessage() { return Optional.ofNullable(message); }

        public String getStatusIcon() {
            switch (status) {
                case "running": return "✓";
                case "unhealthy": return "⚠";
                case "not_running": return "✗";
                case "dead": return "✗";
                case "error": return "✗";
                default: return "?";
            }
        }
    }

    /**
     * Process result POJO
     */
    public static class ProcessResult {
        private boolean success;
        private String componentId;
        private Long pid;
        private Integer port;
        private String message;

        private ProcessResult(boolean success, String componentId, Long pid, Integer port, String message) {
            this.success = success;
            this.componentId = componentId;
            this.pid = pid;
            this.port = port;
            this.message = message;
        }

        public static ProcessResult success(String componentId, Long pid, Integer port) {
            return new ProcessResult(true, componentId, pid, port, "Success");
        }

        public static ProcessResult success(String componentId, Long pid, Integer port, String message) {
            return new ProcessResult(true, componentId, pid, port, message);
        }

        public static ProcessResult error(String message) {
            return new ProcessResult(false, null, null, null, message);
        }

        public static ProcessResult warning(String componentId, Long pid, Integer port, String message) {
            return new ProcessResult(true, componentId, pid, port, message);
        }

        public boolean isSuccess() { return success; }
        public boolean hasError() { return !success; }
        public String getComponentId() { return componentId; }
        public Optional<Long> getPid() { return Optional.ofNullable(pid); }
        public Optional<Integer> getPort() { return Optional.ofNullable(port); }
        public String getMessage() { return message; }
    }
}
