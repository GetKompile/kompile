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
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.main;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.util.OSResolver;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Non-blocking, cached startup update checker for managed Kompile distributions.
 *
 * <p>Reads {@code ~/.kompile/cache/update-check.json} synchronously (sub-millisecond) and only
 * pings GitHub Releases asynchronously on a daemon thread when the cache is missing, expired,
 * or from a different channel/distribution. Failures are silent so offline machines or GitHub
 * rate limits never disrupt startup.</p>
 */
public final class UpdateCheckNotifier {

    static final Duration BACKGROUND_CONNECT_TIMEOUT = Duration.ofSeconds(3);
    static final Duration BACKGROUND_REQUEST_TIMEOUT = Duration.ofSeconds(4);

    private static final Set<String> EXCLUDED_TOP_LEVEL_COMMANDS = Set.of(
            "update",
            "chat",
            "passthrough",
            "mcp",
            "mcp-stdio",
            "serve",
            "daemon",
            "exec",
            "lite",
            "edit-coordinator");

    public record Snapshot(
            long checkedAtMillis,
            UpdateChannel channel,
            String installedVersion,
            String distributionClassifier,
            String latestVersion,
            String archiveName) {

        public boolean isFresh(Instant now, Duration ttl) {
            if (checkedAtMillis <= 0 || ttl == null || ttl.isNegative()) {
                return false;
            }
            long ageMillis = now.toEpochMilli() - checkedAtMillis;
            return ageMillis >= 0 && ageMillis < ttl.toMillis();
        }

        public boolean matches(UpdateChannel expectedChannel, UpdateCommand.InstalledDistribution installed) {
            return expectedChannel != null
                    && expectedChannel == channel
                    && installed != null
                    && installed.version().equals(installedVersion)
                    && installed.distributionClassifier().equals(distributionClassifier);
        }

        public boolean hasUpdate() {
            if (latestVersion == null || latestVersion.isBlank()
                    || installedVersion == null || installedVersion.isBlank()) {
                return false;
            }
            try {
                return UpdateCommand.compareVersions(latestVersion, installedVersion) > 0;
            } catch (IllegalArgumentException ignored) {
                return false;
            }
        }
    }

    private final Supplier<Path> installRoot;
    private final Supplier<String> platform;
    private final Supplier<Boolean> managedRuntime;
    private final Map<String, String> environment;
    private final Path configPath;
    private final Path cachePath;
    private final UpdateCommand.ReleaseResolver releaseResolver;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public UpdateCheckNotifier() {
        this(UpdateCommand::currentInstallRoot,
                OSResolver::javacppPlatform,
                UpdateCommand::currentRuntimeIsManaged,
                System.getenv(),
                UpdateConfig.defaultConfigPath(),
                defaultCachePath(),
                new UpdateCommand.DefaultReleaseResolver(
                        new UpdateCommand.JdkTransport(
                                System.getenv(),
                                BACKGROUND_CONNECT_TIMEOUT,
                                BACKGROUND_REQUEST_TIMEOUT),
                        JsonUtils.standardMapper()),
                JsonUtils.standardMapper(),
                Clock.systemUTC());
    }

    UpdateCheckNotifier(
            Supplier<Path> installRoot,
            Supplier<String> platform,
            Supplier<Boolean> managedRuntime,
            Map<String, String> environment,
            Path configPath,
            Path cachePath,
            UpdateCommand.ReleaseResolver releaseResolver,
            ObjectMapper objectMapper,
            Clock clock) {
        this.installRoot = installRoot;
        this.platform = platform;
        this.managedRuntime = managedRuntime;
        this.environment = environment == null ? Map.of() : Map.copyOf(environment);
        this.configPath = configPath;
        this.cachePath = cachePath;
        this.releaseResolver = releaseResolver;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    public static Path defaultCachePath() {
        return KompileHome.homeDirectory().toPath().resolve("cache").resolve("update-check.json");
    }

    /**
     * Entry point for interactive surfaces ({@code kompile chat}, {@code kompile passthrough}).
     * Never throws and never blocks startup on network I/O.
     */
    public static CompletableFuture<Void> startInteractiveCheck(
            Consumer<String> immediateNoticeSink,
            Consumer<String> asyncNoticeSink) {
        try {
            return new UpdateCheckNotifier().checkOnStartup(immediateNoticeSink, asyncNoticeSink);
        } catch (Throwable ignored) {
            return CompletableFuture.completedFuture(null);
        }
    }

    /**
     * Entry point for general interactive CLI commands in {@link MainCommand}.
     * Skips non-TTY sessions, protocol/JSON modes, and commands that handle notices themselves.
     */
    public static void runForCliCommand(String[] args, boolean hasConsole) {
        try {
            if (!shouldCheckCommand(args, hasConsole)) {
                return;
            }
            new UpdateCheckNotifier().checkOnStartup(System.err::println, null);
        } catch (Throwable ignored) {
            // Startup update checks must never fail or disrupt CLI execution.
        }
    }

    static boolean shouldCheckCommand(String[] args, boolean hasConsole) {
        if (!hasConsole || args == null || args.length == 0) {
            return false;
        }
        String first = args[0] == null ? "" : args[0].trim().toLowerCase(Locale.ROOT);
        if (first.isEmpty() || first.startsWith("-") || EXCLUDED_TOP_LEVEL_COMMANDS.contains(first)) {
            return false;
        }
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (arg == null) {
                continue;
            }
            String lower = arg.trim().toLowerCase(Locale.ROOT);
            if ("-h".equals(lower) || "--help".equals(lower)
                    || "-v".equals(lower) || "--version".equals(lower)
                    || "--json".equals(lower)
                    || lower.startsWith("--output-format=json")
                    || lower.startsWith("--format=json")) {
                return false;
            }
            if (("--output-format".equals(lower) || "--format".equals(lower))
                    && i + 1 < args.length
                    && "json".equalsIgnoreCase(args[i + 1])) {
                return false;
            }
        }
        return true;
    }

    /**
     * Inspects the cache synchronously and kicks off a background ping when stale/missing.
     *
     * @param immediateNoticeSink called synchronously when a fresh cache already knows an update is available
     * @param asyncNoticeSink     called on the background daemon thread if a fresh ping discovers an update
     * @return a future completing when any background refresh finishes (completed immediately on cache hit/skip)
     */
    CompletableFuture<Void> checkOnStartup(
            Consumer<String> immediateNoticeSink,
            Consumer<String> asyncNoticeSink) {
        UpdateConfig config = UpdateConfig.load(configPath, objectMapper);
        if (!UpdateConfig.isStartupCheckEnabled(environment, config)) {
            return CompletableFuture.completedFuture(null);
        }
        if (!Boolean.TRUE.equals(managedRuntime.get())) {
            return CompletableFuture.completedFuture(null);
        }

        UpdateChannel channel;
        try {
            channel = UpdateConfig.resolveChannel(null, environment, config).channel();
        } catch (IllegalArgumentException ignored) {
            return CompletableFuture.completedFuture(null);
        }

        UpdateCommand.InstalledDistribution installed;
        try {
            Path root = installRoot.get().toAbsolutePath().normalize();
            installed = UpdateCommand.readInstalledDistribution(root, platform.get(), objectMapper);
        } catch (Exception ignored) {
            return CompletableFuture.completedFuture(null);
        }

        Instant now = clock.instant();
        Duration ttl = Duration.ofHours(config.checkIntervalHours());
        Snapshot cached = readSnapshot(cachePath, objectMapper);
        if (cached != null && cached.matches(channel, installed) && cached.isFresh(now, ttl)) {
            if (cached.hasUpdate() && immediateNoticeSink != null) {
                immediateNoticeSink.accept(formatUpdateNotice(
                        installed.version(), cached.latestVersion(), channel));
            }
            return CompletableFuture.completedFuture(null);
        }

        CompletableFuture<Void> future = new CompletableFuture<>();
        Thread worker = new Thread(() -> {
            try {
                Snapshot refreshed = pingNow(installed, channel);
                if (refreshed != null && refreshed.hasUpdate() && asyncNoticeSink != null) {
                    asyncNoticeSink.accept(formatUpdateNotice(
                            installed.version(), refreshed.latestVersion(), channel));
                }
            } catch (Throwable ignored) {
                // Silent failure on offline or rate-limited environments.
            } finally {
                future.complete(null);
            }
        }, "kompile-update-check");
        worker.setDaemon(true);
        worker.start();
        return future;
    }

    /**
     * Performs a synchronous update ping against the configured resolver and updates the cache.
     */
    Snapshot pingNow(UpdateCommand.InstalledDistribution installed, UpdateChannel channel) {
        try {
            UpdateCommand.ReleaseArtifact artifact = releaseResolver.resolve(
                    installed, null, null, channel.includesPrereleases());
            Snapshot snapshot = new Snapshot(
                    clock.instant().toEpochMilli(),
                    channel,
                    installed.version(),
                    installed.distributionClassifier(),
                    artifact.version(),
                    artifact.archiveName());
            writeSnapshot(cachePath, snapshot, objectMapper);
            return snapshot;
        } catch (Exception ignored) {
            return null;
        }
    }

    public static void recordCheckResult(
            Path cachePath,
            UpdateChannel channel,
            UpdateCommand.InstalledDistribution installed,
            UpdateCommand.ReleaseArtifact artifact,
            Instant now,
            ObjectMapper objectMapper) {
        if (cachePath == null || channel == null || installed == null || artifact == null) {
            return;
        }
        try {
            Snapshot snapshot = new Snapshot(
                    (now != null ? now : Instant.now()).toEpochMilli(),
                    channel,
                    installed.version(),
                    installed.distributionClassifier(),
                    artifact.version(),
                    artifact.archiveName());
            writeSnapshot(cachePath, snapshot, objectMapper);
        } catch (IOException ignored) {
            // Cache write is best-effort.
        }
    }

    public static void invalidateCache(Path cachePath) {
        if (cachePath == null) {
            return;
        }
        try {
            Files.deleteIfExists(cachePath);
        } catch (IOException ignored) {
            // Best-effort invalidation.
        }
    }

    public static Snapshot readSnapshot(Path cachePath, ObjectMapper objectMapper) {
        if (cachePath == null || !Files.isRegularFile(cachePath)) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(cachePath.toFile());
            if (root == null || !root.isObject()) {
                return null;
            }
            long checkedAt = root.path("checkedAtMillis").asLong(0L);
            String channelRaw = root.path("channel").asText("");
            String installedVersion = root.path("installedVersion").asText("");
            String classifier = root.path("distributionClassifier").asText("");
            String latestVersion = root.path("latestVersion").asText("");
            String archiveName = root.path("archiveName").asText("");
            if (checkedAt <= 0 || channelRaw.isBlank() || installedVersion.isBlank()
                    || classifier.isBlank() || latestVersion.isBlank()) {
                return null;
            }
            UpdateChannel channel = UpdateChannel.parse(channelRaw);
            return new Snapshot(checkedAt, channel, installedVersion, classifier, latestVersion, archiveName);
        } catch (Exception ignored) {
            return null;
        }
    }

    static void writeSnapshot(Path cachePath, Snapshot snapshot, ObjectMapper objectMapper) throws IOException {
        Path parent = cachePath.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        ObjectNode node = objectMapper.createObjectNode();
        node.put("checkedAtMillis", snapshot.checkedAtMillis());
        node.put("channel", snapshot.channel().id());
        node.put("installedVersion", snapshot.installedVersion());
        node.put("distributionClassifier", snapshot.distributionClassifier());
        node.put("latestVersion", snapshot.latestVersion());
        if (snapshot.archiveName() != null && !snapshot.archiveName().isBlank()) {
            node.put("archiveName", snapshot.archiveName());
        }

        Path temp = Files.createTempFile(parent != null ? parent : Path.of("."), "update-check-", ".tmp");
        try {
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(temp.toFile(), node);
            try {
                Files.move(temp, cachePath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temp, cachePath, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    public static String formatUpdateNotice(
            String installedVersion,
            String latestVersion,
            UpdateChannel channel) {
        return "Update available: " + installedVersion + " -> " + latestVersion
                + " (" + channel.id() + " channel) — run 'kompile update'";
    }
}
