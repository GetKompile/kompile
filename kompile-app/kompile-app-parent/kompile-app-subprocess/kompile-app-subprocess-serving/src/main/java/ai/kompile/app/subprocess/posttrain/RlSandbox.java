/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.subprocess.posttrain;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Per-rollout isolated execution sandbox for RL Environments (RLEs).
 * <p>
 * Each rollout gets a fresh ephemeral directory (optionally seeded from a workspace snapshot
 * or template files), bounded command execution with timeout and output caps, optional Linux
 * {@code bwrap} namespace/network isolation when available and enabled, and guaranteed cleanup
 * on {@link #close()} so parallel rollouts cannot contaminate each other or the host workspace.
 */
public final class RlSandbox implements AutoCloseable {

    private static final int DEFAULT_MAX_OUTPUT_BYTES = 16 * 1024;
    private static final Boolean BWRAP_AVAILABLE = detectBwrap();

    private final Path rootDir;
    private final boolean useBubblewrap;
    private final boolean disableNetwork;
    private final int timeoutSeconds;
    private final int maxOutputBytes;
    private volatile boolean closed;

    public record ExecResult(int exitCode, String stdout, String stderr, boolean timedOut, boolean sandboxedWithBwrap) {
        public String combinedOutput() {
            StringBuilder sb = new StringBuilder();
            if (stdout != null && !stdout.isEmpty()) {
                sb.append(stdout);
            }
            if (stderr != null && !stderr.isEmpty()) {
                if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') sb.append('\n');
                sb.append("[stderr]\n").append(stderr);
            }
            if (timedOut) {
                if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') sb.append('\n');
                sb.append("[timed out]");
            }
            return sb.toString().trim();
        }
    }

    private RlSandbox(Path rootDir,
                      boolean useBubblewrap,
                      boolean disableNetwork,
                      int timeoutSeconds,
                      int maxOutputBytes) {
        this.rootDir = rootDir;
        this.useBubblewrap = useBubblewrap;
        this.disableNetwork = disableNetwork;
        this.timeoutSeconds = Math.max(1, timeoutSeconds);
        this.maxOutputBytes = Math.max(1024, maxOutputBytes);
    }

    public static RlSandbox create(Path seedWorkspace,
                                   Map<String, String> seedFiles,
                                   boolean preferBubblewrap,
                                   boolean disableNetwork,
                                   int timeoutSeconds) throws IOException {
        Path tmpRoot = Files.createTempDirectory("kompile-rle-sandbox-");
        if (seedWorkspace != null && Files.isDirectory(seedWorkspace)) {
            copyWorkspace(seedWorkspace, tmpRoot);
        }
        if (seedFiles != null && !seedFiles.isEmpty()) {
            for (Map.Entry<String, String> entry : seedFiles.entrySet()) {
                if (entry.getKey() == null || entry.getKey().isBlank()) continue;
                Path target = tmpRoot.resolve(entry.getKey()).normalize();
                if (!target.startsWith(tmpRoot)) continue;
                if (target.getParent() != null) Files.createDirectories(target.getParent());
                Files.writeString(target, entry.getValue() != null ? entry.getValue() : "", StandardCharsets.UTF_8);
            }
        }
        boolean bwrap = preferBubblewrap && Boolean.TRUE.equals(BWRAP_AVAILABLE);
        return new RlSandbox(tmpRoot, bwrap, disableNetwork, timeoutSeconds, DEFAULT_MAX_OUTPUT_BYTES);
    }

    public Path rootDir() {
        return rootDir;
    }

    public boolean isBubblewrapEnabled() {
        return useBubblewrap;
    }

    public ExecResult execShell(String shellCommand, Map<String, String> extraEnv, String stdinText) {
        if (closed) {
            return new ExecResult(-1, "", "sandbox closed", false, false);
        }
        if (shellCommand == null || shellCommand.isBlank()) {
            return new ExecResult(0, "", "", false, false);
        }
        boolean isWindows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        List<String> cmd = new ArrayList<>();
        boolean usedBwrap = false;
        if (!isWindows && useBubblewrap) {
            cmd.add("bwrap");
            cmd.add("--ro-bind");
            cmd.add("/usr");
            cmd.add("/usr");
            if (Files.exists(Path.of("/bin"))) {
                cmd.add("--ro-bind");
                cmd.add("/bin");
                cmd.add("/bin");
            }
            if (Files.exists(Path.of("/lib"))) {
                cmd.add("--ro-bind");
                cmd.add("/lib");
                cmd.add("/lib");
            }
            if (Files.exists(Path.of("/lib64"))) {
                cmd.add("--ro-bind");
                cmd.add("/lib64");
                cmd.add("/lib64");
            }
            if (Files.exists(Path.of("/etc"))) {
                cmd.add("--ro-bind");
                cmd.add("/etc");
                cmd.add("/etc");
            }
            cmd.add("--proc");
            cmd.add("/proc");
            cmd.add("--dev");
            cmd.add("/dev");
            cmd.add("--tmpfs");
            cmd.add("/tmp");
            cmd.add("--bind");
            cmd.add(rootDir.toAbsolutePath().toString());
            cmd.add("/workspace");
            cmd.add("--chdir");
            cmd.add("/workspace");
            if (disableNetwork) {
                cmd.add("--unshare-net");
            }
            cmd.add("--die-with-parent");
            cmd.add("/bin/sh");
            cmd.add("-c");
            cmd.add(shellCommand);
            usedBwrap = true;
        } else if (isWindows) {
            cmd.add("cmd.exe");
            cmd.add("/c");
            cmd.add(shellCommand);
        } else {
            cmd.add("/bin/sh");
            cmd.add("-c");
            cmd.add(shellCommand);
        }

        Process proc = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(rootDir.toFile());
            Map<String, String> env = pb.environment();
            // Strip sensitive host credentials by default inside sandbox
            env.keySet().removeIf(k -> {
                String up = k.toUpperCase(Locale.ROOT);
                return up.contains("API_KEY") || up.contains("SECRET") || up.contains("TOKEN") || up.contains("PASSWORD");
            });
            env.put("HOME", rootDir.toAbsolutePath().toString());
            env.put("TMPDIR", rootDir.toAbsolutePath().toString());
            env.put("KOMPILE_RLE_SANDBOX", rootDir.toAbsolutePath().toString());
            if (extraEnv != null) {
                for (Map.Entry<String, String> e : extraEnv.entrySet()) {
                    if (e.getKey() != null && e.getValue() != null) {
                        env.put(e.getKey(), e.getValue());
                    }
                }
            }
            proc = pb.start();
            if (stdinText != null) {
                try (OutputStream os = proc.getOutputStream()) {
                    os.write(stdinText.getBytes(StandardCharsets.UTF_8));
                    os.flush();
                } catch (IOException ignored) {
                }
            } else {
                try {
                    proc.getOutputStream().close();
                } catch (IOException ignored) {
                }
            }

            ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
            ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
            Process finalProc = proc;
            Thread outReader = new Thread(() -> drainBounded(finalProc.getInputStream(), outBuf, maxOutputBytes), "rle-sandbox-out");
            Thread errReader = new Thread(() -> drainBounded(finalProc.getErrorStream(), errBuf, maxOutputBytes), "rle-sandbox-err");
            outReader.setDaemon(true);
            errReader.setDaemon(true);
            outReader.start();
            errReader.start();

            boolean finished = proc.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                proc.destroyForcibly();
                proc.waitFor(2, TimeUnit.SECONDS);
            }
            outReader.join(1000);
            errReader.join(1000);
            int code = finished ? proc.exitValue() : -1;
            return new ExecResult(
                    code,
                    outBuf.toString(StandardCharsets.UTF_8).trim(),
                    errBuf.toString(StandardCharsets.UTF_8).trim(),
                    !finished,
                    usedBwrap);
        } catch (Exception e) {
            if (proc != null) {
                proc.destroyForcibly();
            }
            // If bwrap failed due to host kernel userns restrictions, fall back cleanly once
            if (usedBwrap) {
                return execFallbackPlainShell(shellCommand, extraEnv, stdinText);
            }
            return new ExecResult(-1, "", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName(), false, false);
        }
    }

    private ExecResult execFallbackPlainShell(String shellCommand, Map<String, String> extraEnv, String stdinText) {
        RlSandbox plain = new RlSandbox(rootDir, false, disableNetwork, timeoutSeconds, maxOutputBytes);
        return plain.execShell(shellCommand, extraEnv, stdinText);
    }

    public void writeFile(String relativePath, String content) throws IOException {
        Path target = rootDir.resolve(relativePath).normalize();
        if (!target.startsWith(rootDir)) {
            throw new SecurityException("Sandbox path escape blocked: " + relativePath);
        }
        if (target.getParent() != null) Files.createDirectories(target.getParent());
        Files.writeString(target, content != null ? content : "", StandardCharsets.UTF_8);
    }

    public String readFile(String relativePath) throws IOException {
        Path target = rootDir.resolve(relativePath).normalize();
        if (!target.startsWith(rootDir)) {
            throw new SecurityException("Sandbox path escape blocked: " + relativePath);
        }
        if (!Files.isRegularFile(target)) {
            throw new IOException("File not found in sandbox: " + relativePath);
        }
        byte[] bytes = Files.readAllBytes(target);
        if (bytes.length > maxOutputBytes) {
            return new String(bytes, 0, maxOutputBytes, StandardCharsets.UTF_8) + "\n...[truncated]";
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    @Override
    public void close() {
        closed = true;
        if (rootDir == null || !Files.exists(rootDir)) return;
        try (Stream<Path> walk = Files.walk(rootDir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    private static void drainBounded(InputStream in, ByteArrayOutputStream out, int maxBytes) {
        byte[] buf = new byte[2048];
        int remaining = maxBytes;
        try {
            int n;
            while ((n = in.read(buf)) != -1) {
                if (remaining > 0) {
                    int toWrite = Math.min(n, remaining);
                    out.write(buf, 0, toWrite);
                    remaining -= toWrite;
                }
            }
        } catch (IOException ignored) {
        }
    }

    private static void copyWorkspace(Path source, Path target) throws IOException {
        Files.walkFileTree(source, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                String name = dir.getFileName() != null ? dir.getFileName().toString() : "";
                if (".git".equals(name) || "node_modules".equals(name) || "target".equals(name)) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                Path rel = source.relativize(dir);
                Files.createDirectories(target.resolve(rel));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (attrs.size() > 16L * 1024 * 1024) {
                    return FileVisitResult.CONTINUE;
                }
                Path rel = source.relativize(file);
                Files.copy(file, target.resolve(rel), StandardCopyOption.REPLACE_EXISTING);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static boolean detectBwrap() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (!os.contains("linux")) return false;
        try {
            Process p = new ProcessBuilder("bwrap", "--version").redirectErrorStream(true).start();
            boolean ok = p.waitFor(2, TimeUnit.SECONDS) && p.exitValue() == 0;
            p.destroyForcibly();
            return ok;
        } catch (Exception e) {
            return false;
        }
    }
}
