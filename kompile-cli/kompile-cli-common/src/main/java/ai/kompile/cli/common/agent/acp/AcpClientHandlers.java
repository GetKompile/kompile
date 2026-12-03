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
package ai.kompile.cli.common.agent.acp;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Client-side callback interfaces and default local implementations for ACP v1
 * Agent -> Client requests ({@code session/request_permission}, {@code fs/*}, and
 * {@code terminal/*}).
 */
public final class AcpClientHandlers {

    private AcpClientHandlers() {}

    public record PermissionRequest(
            String sessionId,
            String toolCallId,
            String title,
            String name,
            String kind,
            JsonNode rawInput,
            List<AcpProtocol.PermissionOption> options) {
        public PermissionRequest {
            options = options == null ? List.of() : List.copyOf(options);
        }
    }

    public record PermissionDecision(String optionId, boolean cancelled) {
        public static PermissionDecision select(String optionId) {
            return new PermissionDecision(Objects.requireNonNull(optionId, "optionId"), false);
        }

        public static PermissionDecision cancel() {
            return new PermissionDecision(null, true);
        }
    }

    public record TerminalOutput(String output, boolean truncated, Integer exitCode, String signal, boolean exited) {}

    public record TerminalExitStatus(Integer exitCode, String signal) {}

    @FunctionalInterface
    public interface PermissionHandler {
        PermissionDecision decide(PermissionRequest request);
    }

    public interface FileSystemHandler {
        String readTextFile(String sessionId, Path path, Integer startLine, Integer limit) throws IOException;

        void writeTextFile(String sessionId, Path path, String content) throws IOException;
    }

    public interface TerminalHandler extends AutoCloseable {
        String create(String sessionId, String command, List<String> args, Map<String, String> env,
                      Path cwd, Integer outputByteLimit) throws IOException;

        TerminalOutput output(String sessionId, String terminalId) throws IOException;

        TerminalExitStatus waitForExit(String sessionId, String terminalId) throws IOException, InterruptedException;

        void kill(String sessionId, String terminalId) throws IOException;

        void release(String sessionId, String terminalId) throws IOException;

        @Override
        void close();
    }

    /** Policy-based permission handler: auto-approve or auto-reject using ACP option kinds. */
    public static PermissionHandler policyPermissionHandler(boolean allowAll) {
        return request -> {
            String[] preferred = allowAll
                    ? new String[]{AcpProtocol.PERM_ALLOW_ALWAYS, AcpProtocol.PERM_ALLOW_ONCE}
                    : new String[]{AcpProtocol.PERM_REJECT_ONCE, AcpProtocol.PERM_REJECT_ALWAYS};
            for (String kind : preferred) {
                for (AcpProtocol.PermissionOption option : request.options()) {
                    if (kind.equals(option.kind())) {
                        return PermissionDecision.select(option.optionId());
                    }
                }
            }
            return PermissionDecision.cancel();
        };
    }

    /**
     * Local workspace-scoped implementation of {@link FileSystemHandler} and {@link TerminalHandler}.
     * Enforces root containment so an external ACP agent cannot read, write, or execute outside
     * the session's workspace roots.
     */
    public static final class LocalHandlers implements FileSystemHandler, TerminalHandler {

        private static final int DEFAULT_OUTPUT_BYTE_LIMIT = 1024 * 1024;

        private final List<Path> allowedRoots;
        private final ConcurrentHashMap<String, ManagedTerminal> terminals = new ConcurrentHashMap<>();

        public LocalHandlers(Path primaryRoot, List<Path> additionalRoots) {
            List<Path> roots = new ArrayList<>();
            if (primaryRoot != null) {
                roots.add(primaryRoot.toAbsolutePath().normalize());
            }
            if (additionalRoots != null) {
                for (Path p : additionalRoots) {
                    if (p != null) {
                        roots.add(p.toAbsolutePath().normalize());
                    }
                }
            }
            if (roots.isEmpty()) {
                roots.add(Path.of(".").toAbsolutePath().normalize());
            }
            this.allowedRoots = List.copyOf(roots);
        }

        private Path requireContained(Path path) throws IOException {
            Objects.requireNonNull(path, "path");
            if (!path.isAbsolute()) {
                throw new IOException("ACP path must be absolute: " + path);
            }
            Path normalized = path.normalize();
            Path checkTarget = Files.exists(normalized) ? normalized.toRealPath() : normalized;
            for (Path root : allowedRoots) {
                Path realRoot = Files.exists(root) ? root.toRealPath() : root;
                if (checkTarget.startsWith(realRoot)) {
                    return normalized;
                }
            }
            throw new IOException("Path is outside allowed workspace roots: " + normalized);
        }

        @Override
        public String readTextFile(String sessionId, Path path, Integer startLine, Integer limit) throws IOException {
            Path target = requireContained(path);
            if (!Files.exists(target)) {
                throw new IOException("File not found: " + target);
            }
            String full = Files.readString(target, StandardCharsets.UTF_8);
            if (startLine == null && limit == null) {
                return full;
            }
            String[] lines = full.split("\n", -1);
            int from = startLine == null ? 0 : Math.max(0, startLine - 1);
            if (from >= lines.length) {
                return "";
            }
            int end = limit == null ? lines.length : Math.min(lines.length, from + Math.max(0, limit));
            StringBuilder out = new StringBuilder();
            for (int i = from; i < end; i++) {
                if (i > from) out.append('\n');
                out.append(lines[i]);
            }
            return out.toString();
        }

        @Override
        public void writeTextFile(String sessionId, Path path, String content) throws IOException {
            Path target = requireContained(path);
            Path parent = target.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(target, content == null ? "" : content, StandardCharsets.UTF_8);
        }

        @Override
        public String create(String sessionId, String command, List<String> args, Map<String, String> env,
                             Path cwd, Integer outputByteLimit) throws IOException {
            if (command == null || command.isBlank()) {
                throw new IOException("Terminal command is required");
            }
            Path resolvedCwd = cwd == null ? allowedRoots.get(0) : requireContained(cwd);
            List<String> argv = new ArrayList<>();
            argv.add(command);
            if (args != null) {
                argv.addAll(args);
            }
            ProcessBuilder pb = new ProcessBuilder(argv);
            pb.directory(resolvedCwd.toFile());
            pb.redirectErrorStream(true);
            if (env != null && !env.isEmpty()) {
                pb.environment().putAll(env);
            }
            Process process = pb.start();
            String id = "term_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
            int limit = (outputByteLimit != null && outputByteLimit > 0)
                    ? outputByteLimit : DEFAULT_OUTPUT_BYTE_LIMIT;
            ManagedTerminal terminal = new ManagedTerminal(id, process, limit);
            terminals.put(id, terminal);
            terminal.startDrain();
            return id;
        }

        @Override
        public TerminalOutput output(String sessionId, String terminalId) throws IOException {
            ManagedTerminal terminal = requireTerminal(terminalId);
            return terminal.snapshot();
        }

        @Override
        public TerminalExitStatus waitForExit(String sessionId, String terminalId)
                throws IOException, InterruptedException {
            ManagedTerminal terminal = requireTerminal(terminalId);
            return terminal.waitForExit();
        }

        @Override
        public void kill(String sessionId, String terminalId) throws IOException {
            ManagedTerminal terminal = requireTerminal(terminalId);
            terminal.kill();
        }

        @Override
        public void release(String sessionId, String terminalId) throws IOException {
            ManagedTerminal terminal = terminals.remove(terminalId);
            if (terminal == null) {
                throw new IOException("Unknown terminalId: " + terminalId);
            }
            terminal.release();
        }

        @Override
        public void close() {
            for (ManagedTerminal terminal : terminals.values()) {
                terminal.release();
            }
            terminals.clear();
        }

        private ManagedTerminal requireTerminal(String terminalId) throws IOException {
            ManagedTerminal terminal = terminalId == null ? null : terminals.get(terminalId);
            if (terminal == null) {
                throw new IOException("Unknown or released terminalId: " + terminalId);
            }
            return terminal;
        }

        private static final class ManagedTerminal {
            private final String id;
            private final Process process;
            private final int maxBytes;
            private final Object bufferLock = new Object();
            private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            private boolean truncated;
            private volatile Thread drainThread;

            ManagedTerminal(String id, Process process, int maxBytes) {
                this.id = id;
                this.process = process;
                this.maxBytes = maxBytes;
            }

            void startDrain() {
                Thread t = new Thread(this::drainLoop, "acp-term-" + id);
                t.setDaemon(true);
                this.drainThread = t;
                t.start();
            }

            private void drainLoop() {
                byte[] chunk = new byte[4096];
                try (InputStream in = process.getInputStream()) {
                    int n;
                    while ((n = in.read(chunk)) != -1) {
                        appendBytes(chunk, n);
                    }
                } catch (IOException ignored) {
                }
            }

            private void appendBytes(byte[] data, int len) {
                synchronized (bufferLock) {
                    buffer.write(data, 0, len);
                    if (buffer.size() > maxBytes) {
                        byte[] all = buffer.toByteArray();
                        int drop = all.length - maxBytes;
                        // Advance past UTF-8 continuation bytes (10xxxxxx) to preserve char boundary.
                        while (drop < all.length && (all[drop] & 0xC0) == 0x80) {
                            drop++;
                        }
                        buffer.reset();
                        if (drop < all.length) {
                            buffer.write(all, drop, all.length - drop);
                        }
                        truncated = true;
                    }
                }
            }

            TerminalOutput snapshot() {
                boolean alive = process.isAlive();
                Integer exitCode = alive ? null : process.exitValue();
                String text;
                boolean wasTruncated;
                synchronized (bufferLock) {
                    text = buffer.toString(StandardCharsets.UTF_8);
                    wasTruncated = truncated;
                }
                return new TerminalOutput(text, wasTruncated, exitCode, null, !alive);
            }

            TerminalExitStatus waitForExit() throws InterruptedException {
                int code = process.waitFor();
                Thread t = drainThread;
                if (t != null) {
                    t.join(2000L);
                }
                return new TerminalExitStatus(code, null);
            }

            void kill() {
                if (process.isAlive()) {
                    process.destroy();
                    try {
                        if (!process.waitFor(2, TimeUnit.SECONDS)) {
                            process.destroyForcibly();
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        process.destroyForcibly();
                    }
                }
            }

            void release() {
                kill();
            }
        }
    }
}
