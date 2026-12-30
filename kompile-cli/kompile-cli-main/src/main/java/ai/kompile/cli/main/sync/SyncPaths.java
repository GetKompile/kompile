package ai.kompile.cli.main.sync;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Explicit mounts and the shared read/write boundary for both ends of sync. */
final class SyncPaths {
    private static final List<String> SETTINGS = List.of(
            "codex/config.toml", "claude/settings.json", "claude/settings.local.json",
            "claude/global-state.json",
            "gemini/settings.json", "opencode/config.json", "opencode/opencode.json",
            "qwen/settings.json", "pi/settings.json", "agy/settings.json");
    private static final List<String> CREDENTIALS = List.of(
            "codex/auth.json", "claude/.credentials.json",
            "gemini/oauth_creds.json", "opencode/auth.json", "pi/auth.json");
    /** Machine-bound config files under ~/.kompile/config that are never synced across hosts. */
    private static final java.util.Set<String> MACHINE_BOUND_CONFIGS = java.util.Set.of(
            "nd4j-environment-config.json",
            "subprocess-backend-config.json",
            "gpu-limits.json",
            "hardware-profile.json",
            "local-serving.json",
            "auth.json",
            "credentials.json",
            "peer-identity.json",
            "instance-registry.json");

    private final Path scopeRoot;
    private final String scope;
    private final Path userHome;
    private final Path codexHome;
    private final Path claudeHome;
    private final Path claudeGlobalState;

    SyncPaths(Path scopeRoot, String scope, Path userHome) {
        this(scopeRoot, scope, userHome, userHome.resolve(".codex"), userHome.resolve(".claude"));
    }

    SyncPaths(Path scopeRoot, String scope, Path userHome, Path codexHome, Path claudeHome) {
        this(scopeRoot, scope, userHome, codexHome, claudeHome,
                claudeHome.toAbsolutePath().normalize().equals(userHome.resolve(".claude").toAbsolutePath().normalize())
                        ? userHome.resolve(".claude.json") : claudeHome.resolve(".claude.json"));
    }

    private SyncPaths(Path scopeRoot, String scope, Path userHome, Path codexHome, Path claudeHome, Path claudeGlobalState) {
        this.scopeRoot = expandHome(scopeRoot).toAbsolutePath().normalize();
        if (!SyncScope.GLOBAL.equals(scope) && !SyncScope.PROJECT.equals(scope)) {
            throw new IllegalArgumentException("Unknown sync scope: " + scope);
        }
        this.scope = scope;
        this.userHome = expandHome(userHome).toAbsolutePath().normalize();
        this.codexHome = expandHome(codexHome).toAbsolutePath().normalize();
        this.claudeHome = expandHome(claudeHome).toAbsolutePath().normalize();
        this.claudeGlobalState = expandHome(claudeGlobalState).toAbsolutePath().normalize();
    }

    static SyncPaths configured(Path root, String scope, Path explicitUserHome) {
        if (explicitUserHome != null) return new SyncPaths(root, scope, explicitUserHome);
        Path home = ai.kompile.cli.common.KompileHome.userHomeDirectory();
        String codex = System.getProperty("kompile.codex.home");
        if (codex == null || codex.isBlank()) codex = System.getenv("CODEX_HOME");
        String claude = System.getenv("CLAUDE_CONFIG_DIR");
        boolean customClaude = claude != null && !claude.isBlank();
        Path claudeRoot = customClaude ? Path.of(claude) : home.resolve(".claude");
        return new SyncPaths(root, scope, home,
                codex == null || codex.isBlank() ? home.resolve(".codex") : Path.of(codex),
                claudeRoot, customClaude ? claudeRoot.resolve(".claude.json") : home.resolve(".claude.json"));
    }

    static Path expandHome(Path path) {
        if (!path.isAbsolute() && path.getNameCount() > 0 && path.getName(0).toString().equals("~")) {
            Path home = ai.kompile.cli.common.KompileHome.userHomeDirectory();
            return path.getNameCount() == 1 ? home : home.resolve(path.subpath(1, path.getNameCount()));
        }
        return path;
    }

    String scope() { return scope; }

    Path scopeRoot() { return scopeRoot; }

    /** Stable profile identity, never credential contents. */
    String mountIdentity() {
        return SyncSession.sha256((scope + "\n" + scopeRoot + "\n" + userHome + "\n"
                + codexHome + "\n" + claudeHome + "\n" + claudeGlobalState).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    void validateComponents(List<String> components) {
        if (SyncScope.PROJECT.equals(scope) && SyncCatalog.includesSensitive(components)) {
            throw new IllegalArgumentException("Harness and CLI state require --scope global; they are never copied into projects.");
        }
    }

    Path componentRoot(String component) {
        return scopeRoot.resolve(SyncCatalog.componentDir(SyncScope.GLOBAL, component));
    }

    Map<String, Path> harnessFiles(String component) {
        validateComponents(List.of(component));
        List<String> names = switch (component) {
            case SyncCatalog.HARNESS_SETTINGS -> SETTINGS;
            case SyncCatalog.HARNESS_CREDENTIALS -> CREDENTIALS;
            default -> throw new IllegalArgumentException("Not a harness component: " + component);
        };
        Map<String, Path> paths = new LinkedHashMap<>();
        for (String name : names) {
            Path path;
            if (name.equals("claude/global-state.json")) {
                // Claude's default global preferences/MCP state lives BESIDE .claude.
                // With CLAUDE_CONFIG_DIR it lives in that directory as .claude.json.
                path = claudeGlobalState;
            } else if (name.startsWith("codex/")) {
                path = codexHome.resolve(name.substring("codex/".length()));
            } else if (name.startsWith("claude/")) {
                path = claudeHome.resolve(name.substring("claude/".length()));
            } else if (name.startsWith("gemini/")) {
                path = userHome.resolve(".gemini").resolve(name.substring("gemini/".length()));
            } else if (name.equals("opencode/auth.json")) {
                path = userHome.resolve(".local").resolve("share").resolve("opencode").resolve("auth.json");
            } else if (name.startsWith("opencode/")) {
                path = userHome.resolve(".config").resolve("opencode").resolve(name.substring("opencode/".length()));
            } else if (name.startsWith("qwen/")) {
                path = userHome.resolve(".qwen").resolve(name.substring("qwen/".length()));
            } else if (name.startsWith("pi/")) {
                path = userHome.resolve(".pi").resolve("agent").resolve(name.substring("pi/".length()));
            } else if (name.startsWith("agy/")) {
                path = userHome.resolve(".agy").resolve(name.substring("agy/".length()));
            } else {
                continue;
            }
            paths.put(name, path);
        }
        return paths;
    }

    static boolean allowedCliPath(String component, String path) {
        return switch (component) {
            case SyncCatalog.CLI_SETTINGS -> List.of("chat-config.json", "harness-config.json", "judge-defaults.json").contains(path);
            case SyncCatalog.CREDENTIALS -> "auth.json".equals(path);
            case SyncCatalog.TRANSCRIPTS -> path.matches("[A-Za-z0-9][A-Za-z0-9._-]*\\.txt");
            case SyncCatalog.JUDGE_RECORDS -> path.matches("[A-Za-z0-9][A-Za-z0-9._-]*/judgements\\.jsonl");
            case SyncCatalog.CONFIG -> path.endsWith(".json")
                    && !path.contains("..")
                    && !path.startsWith(".")
                    && !path.contains("/.")
                    && !MACHINE_BOUND_CONFIGS.contains(path.toLowerCase(java.util.Locale.ROOT));
            case SyncCatalog.MEMORIES -> !path.contains("..")
                    && !path.startsWith(".")
                    && !path.contains("/.")
                    && !path.toLowerCase(java.util.Locale.ROOT).endsWith(".lock")
                    && !path.toLowerCase(java.util.Locale.ROOT).endsWith(".db")
                    && !path.toLowerCase(java.util.Locale.ROOT).endsWith(".db-wal")
                    && !path.toLowerCase(java.util.Locale.ROOT).endsWith(".db-shm")
                    && !path.toLowerCase(java.util.Locale.ROOT).endsWith(".sqlite")
                    && !path.toLowerCase(java.util.Locale.ROOT).endsWith(".sqlite-wal")
                    && !path.toLowerCase(java.util.Locale.ROOT).endsWith(".sqlite-shm");
            default -> true;
        };
    }

    Path resolve(SyncEntry entry) throws IOException {
        validateComponents(List.of(entry.component()));
        if (!allowedCliPath(entry.component(), entry.relativePath())) throw new IOException("CLI path is not allowlisted: " + entry.packagePath());
        Path target;
        if (SyncCatalog.isHarness(entry.component())) {
            target = harnessFiles(entry.component()).get(entry.relativePath());
            if (target == null) throw new IOException("Harness path is not allowlisted: " + entry.packagePath());
        } else {
            Path root = componentRoot(entry.component()).toAbsolutePath().normalize();
            target = entry.toPath(root).toAbsolutePath().normalize();
            if (!target.startsWith(root)) throw new IOException("Path escapes sync root: " + entry.packagePath());
        }
        rejectLinks(target);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                && !Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Not a regular sync file: " + entry.packagePath());
        }
        return target;
    }

    static void rejectLinks(Path path) throws IOException {
        ai.kompile.cli.common.SafePaths.requireNoUntrustedSymlinks(path, "Symlinks are not allowed in sync paths");
    }

    static volatile boolean disableSecureHandlesForTests = false;
    static volatile boolean simulateNonPosixForTests = false;

    static boolean supportsPosix(Path path) {
        if (simulateNonPosixForTests || path == null) return false;
        try {
            return Files.getFileStore(path).supportsFileAttributeView("posix");
        } catch (IOException | UnsupportedOperationException ignored) {
            return false;
        }
    }

    static byte[] readAnchoredBytes(Path target, int maximum) throws IOException {
        Path safeTarget = ai.kompile.cli.common.SafePaths.requireNoUntrustedSymlinks(
                target, "Symlinks are not allowed in sync paths");
        if (!Files.isRegularFile(safeTarget, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Not a regular file: " + safeTarget);
        }
        try (var parent = openSecureParentIfSupported(safeTarget)) {
            if (parent != null) {
                try (var channel = parent.newByteChannel(safeTarget.getFileName(),
                        java.util.Set.of(java.nio.file.StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
                    return readLimited(java.nio.channels.Channels.newInputStream(channel), maximum);
                }
            }
        }
        try (var channel = Files.newByteChannel(safeTarget,
                java.util.Set.of(java.nio.file.StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
            return readLimited(java.nio.channels.Channels.newInputStream(channel), maximum);
        }
    }

    private static byte[] readLimited(java.io.InputStream in, int maximum) throws IOException {
        byte[] data = in.readNBytes(maximum + 1);
        if (data.length > maximum) throw new IOException("Peer credential file too large.");
        return data;
    }

    byte[] read(SyncEntry entry) throws IOException {
        Path target = resolve(entry);
        if (!SyncCatalog.isSensitive(entry.component())) {
            try (var in = Files.newInputStream(target, LinkOption.NOFOLLOW_LINKS)) { return boundedBytes(in); }
        }
        try (var parent = openSecureParentIfSupported(target)) {
            if (parent != null) {
                try (var channel = parent.newByteChannel(target.getFileName(),
                        java.util.Set.of(java.nio.file.StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
                    return boundedBytes(java.nio.channels.Channels.newInputStream(channel));
                }
            }
        }
        try (var channel = Files.newByteChannel(target,
                java.util.Set.of(java.nio.file.StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
            return boundedBytes(java.nio.channels.Channels.newInputStream(channel));
        }
    }

    private static byte[] boundedBytes(java.io.InputStream in) throws IOException {
        byte[] bytes = in.readNBytes(16 * 1024 * 1024 + 1);
        if (bytes.length > 16 * 1024 * 1024) throw new IOException("Sync file exceeds the 16MiB transfer limit; archive or split it first.");
        return bytes;
    }

    /**
     * Traverse from the filesystem root using anchored, no-follow directory handles when the
     * underlying OS/JDK provider supports {@link java.nio.file.SecureDirectoryStream} (Linux),
     * or returns {@code null} on platforms without it (macOS, Windows) after verifying no
     * untrusted symlinks exist along {@code target}.
     *
     * <p>On sandboxed mobile OSes (Android {@code untrusted_app}, iOS App Sandbox) and multi-user
     * Unix hosts with traverse-only ({@code 0711}/{@code 0111}) ancestor directories such as
     * {@code /} or {@code /data/user/0}, {@code opendir()} on an ancestor fails with
     * {@link java.nio.file.AccessDeniedException} even though {@code lstat()} and direct access to
     * the app/user-owned parent directory succeed. In that case we fall back to opening a
     * {@link java.nio.file.SecureDirectoryStream} directly on the verified parent directory, or
     * return {@code null} so the caller uses direct {@code NOFOLLOW_LINKS} file operations.</p>
     */
    static java.nio.file.SecureDirectoryStream<Path> openSecureParentIfSupported(Path target) throws IOException {
        Path absolute = ai.kompile.cli.common.SafePaths.requireNoUntrustedSymlinks(
                target, "Symlinks are not allowed in sync paths");
        if (disableSecureHandlesForTests) {
            return null;
        }
        Path parentDir = absolute.getParent();
        if (parentDir == null) {
            return null;
        }
        try {
            var rootStream = Files.newDirectoryStream(absolute.getRoot());
            if (!(rootStream instanceof java.nio.file.SecureDirectoryStream<Path> current)) {
                rootStream.close();
                return null;
            }
            try {
                for (Path segment : absolute.getRoot().relativize(parentDir)) {
                    var next = current.newDirectoryStream(segment, LinkOption.NOFOLLOW_LINKS);
                    current.close();
                    current = next;
                }
                return current;
            } catch (IOException | RuntimeException e) {
                current.close();
                throw e;
            }
        } catch (java.nio.file.AccessDeniedException | SecurityException unreadableAncestor) {
            return openDirectSecureParentIfSupported(parentDir);
        }
    }

    private static java.nio.file.SecureDirectoryStream<Path> openDirectSecureParentIfSupported(Path parentDir)
            throws IOException {
        ai.kompile.cli.common.SafePaths.requireNoUntrustedSymlinks(
                parentDir, "Symlinks are not allowed in sync paths");
        try {
            var parentStream = Files.newDirectoryStream(parentDir);
            if (parentStream instanceof java.nio.file.SecureDirectoryStream<Path> secure) {
                try {
                    ai.kompile.cli.common.SafePaths.requireNoUntrustedSymlinks(
                            parentDir, "Symlinks are not allowed in sync paths");
                    return secure;
                } catch (IOException | RuntimeException e) {
                    secure.close();
                    throw e;
                }
            }
            parentStream.close();
            return null;
        } catch (java.nio.file.AccessDeniedException | SecurityException unreadableParent) {
            return null;
        }
    }

    /** Traverse from the filesystem root using anchored, no-follow directory handles. */
    static java.nio.file.SecureDirectoryStream<Path> secureParent(Path target) throws IOException {
        Path absolute = ai.kompile.cli.common.SafePaths.requireNoUntrustedSymlinks(
                target, "Symlinks are not allowed in sync paths");
        var current = requireSecure(Files.newDirectoryStream(absolute.getRoot()));
        try {
            for (Path segment : absolute.getRoot().relativize(absolute.getParent())) {
                var next = current.newDirectoryStream(segment, LinkOption.NOFOLLOW_LINKS);
                current.close();
                current = next;
            }
            return current;
        } catch (IOException | RuntimeException e) {
            current.close();
            throw e;
        }
    }

    static java.nio.file.SecureDirectoryStream<Path> requireSecure(java.nio.file.DirectoryStream<Path> stream) throws IOException {
        if (stream instanceof java.nio.file.SecureDirectoryStream<Path> secure) return secure;
        stream.close();
        throw new IOException("Secure directory handles are required for harness sync on this filesystem.");
    }

    void checkUnchanged(SyncEntry entry, String expected) throws IOException {
        Path path = resolve(entry);
        String actual;
        if (SyncCatalog.isSensitive(entry.component())) {
            try { actual = SyncSession.sha256(read(entry)); }
            catch (java.nio.file.NoSuchFileException missing) { actual = null; }
        } else {
            actual = Files.exists(path, LinkOption.NOFOLLOW_LINKS) ? SyncInventoryScanner.sha256(path) : null;
        }
        if (!Objects.equals(expected, actual)) {
            throw new IOException("Sync target changed since inventory; retry: " + entry.packagePath());
        }
    }

    void write(SyncEntry entry, byte[] bytes) throws IOException {
        Path target = resolve(entry);
        boolean sensitive = SyncCatalog.isSensitive(entry.component());
        createParents(target.getParent(), sensitive);
        rejectLinks(target);
        if (sensitive) {
            writeHarness(target, bytes);
            return;
        }
        // Random, privately created temporary files: never follow a predictable .tmp symlink.
        boolean posix = supportsPosix(target.getParent());
        String perms = (entry.executable() && SyncCatalog.EXTENSIONS.equals(entry.component()))
                ? "rwx------" : "rw-------";
        Path tmp = posix ? Files.createTempFile(target.getParent(), ".kompile-sync-", ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(perms)))
                : Files.createTempFile(target.getParent(), ".kompile-sync-", ".tmp");
        try {
            Files.write(tmp, bytes);
            rejectLinks(target);
            moveReplacing(tmp, target);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static void writeHarness(Path target, byte[] bytes) throws IOException {
        boolean posix = supportsPosix(target.getParent());
        try (var parent = openSecureParentIfSupported(target)) {
            if (parent != null) {
                boolean parentPosix = posix
                        && parent.getFileAttributeView(java.nio.file.attribute.PosixFileAttributeView.class) != null;
                Path tmp = Path.of(".kompile-sync-" + java.util.UUID.randomUUID() + ".tmp");
                boolean created = false;
                try {
                    var options = java.util.Set.<java.nio.file.OpenOption>of(
                            java.nio.file.StandardOpenOption.CREATE_NEW,
                            java.nio.file.StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                    try (var channel = parentPosix
                            ? parent.newByteChannel(tmp, options,
                                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
                            : parent.newByteChannel(tmp, options)) {
                        created = true;
                        var buffer = java.nio.ByteBuffer.wrap(bytes);
                        while (buffer.hasRemaining()) channel.write(buffer);
                        parent.move(tmp, parent, target.getFileName());
                        created = false;
                    }
                } finally {
                    if (created) parent.deleteFile(tmp);
                }
                return;
            }
        }
        rejectLinks(target);
        Path tmp = posix
                ? Files.createTempFile(target.getParent(), ".kompile-sync-", ".tmp",
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
                : Files.createTempFile(target.getParent(), ".kompile-sync-", ".tmp");
        try {
            try (var channel = Files.newByteChannel(tmp,
                    java.util.Set.of(java.nio.file.StandardOpenOption.WRITE,
                            java.nio.file.StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS))) {
                var buffer = java.nio.ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) channel.write(buffer);
            }
            if (!posix) {
                java.io.File f = tmp.toFile();
                f.setReadable(false, false);
                f.setWritable(false, false);
                f.setReadable(true, true);
                f.setWritable(true, true);
            }
            rejectLinks(target);
            moveReplacing(tmp, target);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static void moveReplacing(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException fallback) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void createParents(Path path, boolean sensitive) throws IOException {
        rejectLinks(path);
        if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return;
        if (path.getParent() != null) createParents(path.getParent(), sensitive);
        if (sensitive && supportsPosix(path.getParent())) {
            Files.createDirectory(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        } else {
            Files.createDirectory(path);
        }
    }

    void delete(SyncEntry entry) throws IOException {
        Path target = resolve(entry);
        if (!SyncCatalog.isSensitive(entry.component())) {
            Files.deleteIfExists(target);
            return;
        }
        try (var parent = openSecureParentIfSupported(target)) {
            if (parent != null) {
                parent.deleteFile(target.getFileName());
                return;
            }
        } catch (java.nio.file.NoSuchFileException missing) {
            // Already absent, including an absent provider directory.
            return;
        }
        rejectLinks(target);
        Files.deleteIfExists(target);
    }
}
