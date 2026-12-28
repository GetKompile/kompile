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

package ai.kompile.cli.main.serve;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.registry.InstanceInfo;
import ai.kompile.cli.main.CliProcessLauncher;
import ai.kompile.cli.common.registry.InstanceRegistry;
import ai.kompile.cli.main.mcp.McpHttpServer;
import picocli.CommandLine;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;

/**
 * Starts Kompile's MCP server — either as a standard MCP HTTP server
 * (Streamable HTTP {@code /mcp} + Legacy SSE {@code /sse}, when {@code --port} is given)
 * or as the local Unix-domain-socket daemon ({@code ~/.kompile/runtime/kompile.sock})
 * multiplexed by {@code kompile mcp-stdio --daemon}.
 * <p>
 * Usage:
 * <pre>
 *   kompile serve --port 8787                      # Standard MCP HTTP server (/mcp + /sse)
 *   kompile serve --port 8787 --work-dir /my/repo  # Serve MCP tools & memory for a project
 *   kompile serve --port 8787 --token-env MCP_TOKEN
 *   kompile serve                                  # Start shared Unix-socket daemon
 *   kompile serve --detach                         # Fork to background
 * </pre>
 */
@CommandLine.Command(
        name = "serve",
        description = "Start a Kompile MCP server (standard Streamable HTTP / SSE with --port, "
                + "or the local Unix-socket daemon for 'kompile mcp-stdio --daemon').%n%n"
                + "Examples:%n"
                + "  kompile serve --port 8787                     Standard MCP HTTP (/mcp + /sse)%n"
                + "  kompile serve --port 8787 --work-dir /repo    Bind to a project workspace%n"
                + "  kompile serve --detach                        Run in the background%n%n"
                + "Use 'kompile daemon' to inspect the Unix-socket daemon.",
        mixinStandardHelpOptions = true
)
public class ServeCommand implements Callable<Integer> {

    @CommandLine.Option(names = {"--port", "-p"},
            description = "TCP port for standard MCP HTTP (Streamable HTTP /mcp + Legacy SSE /sse). "
                    + "Omit to run the local Unix-socket daemon.")
    private Integer port;

    @CommandLine.Option(names = {"--host"},
            description = "Bind host for HTTP MCP mode (default: 127.0.0.1)",
            defaultValue = "127.0.0.1")
    private String host;

    @CommandLine.Option(names = {"--work-dir", "-d"},
            description = "Workspace directory for HTTP MCP tools and project memory (default: current directory)",
            defaultValue = ".")
    private String workDir;

    @CommandLine.Option(names = {"--profile"},
            description = "MCP tool profile for HTTP mode: full (default), core, explore, minimal, or custom",
            defaultValue = "full")
    private String profile;

    @CommandLine.Option(names = {"--schema-level"},
            description = "MCP schema compaction level for HTTP mode: compact (default), aggressive, moderate, none",
            defaultValue = "compact")
    private String schemaLevel;

    @CommandLine.Option(names = {"--url"},
            description = "Optional distributed Kompile server base URL for HTTP MCP mode")
    private String baseUrl;

    @CommandLine.Option(names = {"--graph-url"},
            description = "Optional graph service base URL for HTTP MCP mode")
    private String graphUrl;

    @CommandLine.Option(names = {"--token-env"},
            description = "Environment variable holding a Bearer token required on HTTP MCP requests")
    private String tokenEnv;

    @CommandLine.Option(names = {"--idle-timeout"},
            description = "Shutdown after this many minutes with zero sessions "
                    + "(default: 30 for Unix-socket daemon, 0 = never for HTTP mode)")
    private Integer idleTimeoutMinutes;

    @CommandLine.Option(names = {"--max-sessions"},
            description = "Maximum concurrent sessions (0 = unlimited, default: 0)",
            defaultValue = "0")
    private int maxSessions;

    @CommandLine.Option(names = {"--detach"},
            description = "Fork to background as a daemon process",
            defaultValue = "false")
    private boolean detach;

    @Override
    public Integer call() {
        if (port != null) {
            return runHttpMcpServer();
        }
        return runUnixDaemon();
    }

    private Integer runHttpMcpServer() {
        if (port < 0 || port > 65535) {
            System.err.println("Invalid --port: " + port + " (expected 0-65535).");
            return 2;
        }
        String bearerToken = null;
        if (tokenEnv != null && !tokenEnv.isBlank()) {
            bearerToken = System.getenv(tokenEnv.trim());
            if (bearerToken == null || bearerToken.isBlank()) {
                System.err.println("Environment variable '" + tokenEnv.trim()
                        + "' specified by --token-env is unset or empty.");
                return 2;
            }
        }
        Path resolvedWorkDir = Path.of(workDir != null && !workDir.isBlank() ? workDir : ".")
                .toAbsolutePath().normalize();
        if (!Files.isDirectory(resolvedWorkDir)) {
            System.err.println("Workspace directory does not exist: " + resolvedWorkDir);
            return 2;
        }

        int effectiveIdleMinutes = idleTimeoutMinutes != null ? Math.max(0, idleTimeoutMinutes) : 0;
        if (detach) {
            return forkHttpToBackground(resolvedWorkDir, effectiveIdleMinutes);
        }

        if (!McpHttpServer.isLoopbackHost(host) && bearerToken == null) {
            System.err.println("[MCP] Warning: binding to non-loopback host '" + host
                    + "' without --token-env. Set --token-env <VAR> to require Bearer auth.");
        }

        long idleMs = effectiveIdleMinutes > 0 ? effectiveIdleMinutes * 60_000L : 0L;
        McpHttpServer server = McpHttpServer.forWorkspace(
                host, port, resolvedWorkDir, profile, schemaLevel,
                baseUrl, graphUrl, bearerToken, maxSessions, idleMs);

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.err.println("[MCP] Shutting down HTTP MCP server...");
            server.close();
        }, "mcp-http-shutdown"));

        try {
            server.start();
            System.err.println("[MCP] Standard MCP HTTP server listening");
            System.err.println("[MCP]   Streamable HTTP: " + server.mcpUrl());
            System.err.println("[MCP]   Legacy SSE:      " + server.sseUrl());
            System.err.println("[MCP]   Harness SDK API: " + server.harnessApiUrl());
            System.err.println("[MCP]   Health:          " + server.healthUrl());
            System.err.println("[MCP]   Workspace:       " + resolvedWorkDir);
            System.err.println("[MCP]   Profile:         " + profile + " (schema=" + schemaLevel + ")");
            if (bearerToken != null) {
                System.err.println("[MCP]   Auth:            Bearer token (from $" + tokenEnv.trim() + ")");
            }
            if (effectiveIdleMinutes > 0) {
                System.err.println("[MCP]   Idle timeout:    " + effectiveIdleMinutes + " minutes");
            }
            System.err.println("[MCP] Press Ctrl+C to stop.");
            server.awaitShutdown();
            return 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            server.close();
            return 0;
        } catch (Exception e) {
            System.err.println("Failed to start MCP HTTP server: " + e.getMessage());
            server.close();
            return 1;
        }
    }

    private Integer runUnixDaemon() {
        int effectiveIdleMinutes = idleTimeoutMinutes != null ? idleTimeoutMinutes : 30;
        // Ensure runtime directory exists
        File runtimeDir = KompileHome.runtimeDirectory();
        runtimeDir.mkdirs();

        // Acquire exclusive lock — prevents multiple daemons
        File lockFile = KompileHome.daemonLockFile();
        try (RandomAccessFile raf = new RandomAccessFile(lockFile, "rw");
             FileChannel lockChannel = raf.getChannel()) {

            FileLock lock = lockChannel.tryLock();
            if (lock == null) {
                System.err.println("Another kompile daemon is already running.");
                System.err.println("Socket: " + KompileHome.daemonSocketFile().getAbsolutePath());

                // Show existing daemon info
                if (DaemonClient.isDaemonAlive()) {
                    System.err.println("Status: alive");
                } else {
                    System.err.println("Status: stale lock — cleaning up");
                    Files.deleteIfExists(KompileHome.daemonSocketFile().toPath());
                    // Retry lock after cleanup
                    lock = lockChannel.tryLock();
                    if (lock == null) {
                        System.err.println("Still locked. Another process holds the lock file.");
                        return 1;
                    }
                    // Fall through to start
                }

                if (lock == null) return 1;
            }

            // Handle --detach: re-exec ourselves with setsid
            if (detach) {
                return forkToBackground(effectiveIdleMinutes);
            }

            // Write PID file
            Path pidFile = runtimeDir.toPath().resolve("kompile.pid");
            Files.writeString(pidFile, String.valueOf(ProcessHandle.current().pid()));

            // Initialize shared resources
            System.err.println("[daemon] Initializing shared resource pool...");
            SharedResourcePool pool = new SharedResourcePool();

            // Register in instance registry
            long pid = ProcessHandle.current().pid();
            InstanceInfo info = InstanceInfo.builder()
                    .name("kompile-daemon").type("daemon").port(0).pid(pid)
                    .jarPath(KompileHome.daemonSocketFile().getAbsolutePath())
                    .startedAt(java.time.Instant.now()).build();
            InstanceRegistry.register(info);

            long idleMs = effectiveIdleMinutes > 0 ? effectiveIdleMinutes * 60_000L : 0;
            DaemonServer server = new DaemonServer(pool, maxSessions, idleMs);

            // Shutdown hook for clean exit
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                System.err.println("[daemon] Shutting down...");
                server.stop();
                pool.close();
                InstanceRegistry.unregister("kompile-daemon");
                try { Files.deleteIfExists(pidFile); } catch (IOException ignored) {}
            }, "daemon-shutdown"));

            // Start — blocks until stop() or idle timeout
            server.start(() -> {
                String socket = KompileHome.daemonSocketFile().getAbsolutePath();
                System.err.println("[daemon] Ready. Socket: " + socket);
                System.err.println("[daemon] PID: " + pid);
                if (effectiveIdleMinutes > 0) {
                    System.err.println("[daemon] Idle timeout: " + effectiveIdleMinutes + " minutes");
                }
                if (maxSessions > 0) {
                    System.err.println("[daemon] Max sessions: " + maxSessions);
                }
                System.err.println("[daemon] Press Ctrl+C to stop.");
            });

            return 0;

        } catch (Exception e) {
            System.err.println("Failed to start daemon: " + e.getMessage());
            e.printStackTrace();
            return 1;
        }
    }

    private int forkHttpToBackground(Path resolvedWorkDir, int effectiveIdleMinutes) {
        try {
            File runtimeDir = KompileHome.runtimeDirectory();
            runtimeDir.mkdirs();
            List<String> args = new ArrayList<>();
            args.add("serve");
            args.add("--port");
            args.add(String.valueOf(port));
            args.add("--host");
            args.add(host);
            args.add("--work-dir");
            args.add(resolvedWorkDir.toString());
            args.add("--profile");
            args.add(profile);
            args.add("--schema-level");
            args.add(schemaLevel);
            if (baseUrl != null && !baseUrl.isBlank()) {
                args.add("--url");
                args.add(baseUrl);
            }
            if (graphUrl != null && !graphUrl.isBlank()) {
                args.add("--graph-url");
                args.add(graphUrl);
            }
            if (tokenEnv != null && !tokenEnv.isBlank()) {
                args.add("--token-env");
                args.add(tokenEnv.trim());
            }
            if (effectiveIdleMinutes > 0) {
                args.add("--idle-timeout");
                args.add(String.valueOf(effectiveIdleMinutes));
            }
            if (maxSessions > 0) {
                args.add("--max-sessions");
                args.add(String.valueOf(maxSessions));
            }
            List<String> command = CliProcessLauncher.commandFor(args);
            ProcessBuilder pb = new ProcessBuilder(command);
            File logFile = new File(runtimeDir, "mcp-http-" + port + ".log");
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile));
            pb.redirectError(ProcessBuilder.Redirect.appendTo(logFile));

            Process child = pb.start();
            String displayHost = host.contains(":") ? "[" + host + "]" : host;
            System.out.println("kompile MCP HTTP server started (PID " + child.pid() + ")");
            System.out.println("Streamable HTTP: http://" + displayHost + ":" + port + McpHttpServer.MCP_PATH);
            System.out.println("Legacy SSE:      http://" + displayHost + ":" + port + McpHttpServer.SSE_PATH);
            System.out.println("Log:             " + logFile.getAbsolutePath());
            return 0;
        } catch (IOException e) {
            System.err.println("Failed to fork MCP HTTP server: " + e.getMessage());
            return 1;
        }
    }

    /**
     * Fork to background using ProcessBuilder. Writes the child PID to stdout
     * so the caller can track it.
     */
    private int forkToBackground(int effectiveIdleMinutes) {
        try {
            // Re-run through the same distributable process ABI as stdio MCP:
            // native executable first, executable JAR via java -jar otherwise.
            List<String> command = CliProcessLauncher.commandFor(List.of(
                    "serve",
                    "--idle-timeout", String.valueOf(effectiveIdleMinutes),
                    "--max-sessions", String.valueOf(maxSessions)));
            ProcessBuilder pb = new ProcessBuilder(command);

            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(
                    new File(KompileHome.runtimeDirectory(), "daemon.log")));
            pb.redirectError(ProcessBuilder.Redirect.appendTo(
                    new File(KompileHome.runtimeDirectory(), "daemon.log")));

            Process child = pb.start();
            long childPid = child.pid();
            System.out.println("kompile daemon started (PID " + childPid + ")");
            System.out.println("Log: " + new File(KompileHome.runtimeDirectory(), "daemon.log").getAbsolutePath());
            System.out.println("Socket: " + KompileHome.daemonSocketFile().getAbsolutePath());
            return 0;

        } catch (IOException e) {
            System.err.println("Failed to fork daemon: " + e.getMessage());
            return 1;
        }
    }
}
