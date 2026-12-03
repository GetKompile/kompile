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

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UpdateChannelAndNotifierTest {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @Test
    void defaultChannelIsPrereleaseAndParsesStable() {
        assertEquals(UpdateChannel.PRERELEASE, UpdateChannel.DEFAULT);
        assertTrue(UpdateChannel.PRERELEASE.includesPrereleases());
        assertFalse(UpdateChannel.STABLE.includesPrereleases());
        assertEquals(UpdateChannel.PRERELEASE, UpdateChannel.parse("PRERELEASE"));
        assertEquals(UpdateChannel.STABLE, UpdateChannel.parse("  stable "));
        assertThrows(IllegalArgumentException.class, () -> UpdateChannel.parse("nightly"));
        assertTrue(UpdateChannel.isPrereleaseVersion("0.1.0-rc.1"));
        assertFalse(UpdateChannel.isPrereleaseVersion("0.1.0"));
    }

    @Test
    void configChannelResolutionPrecedenceAndEnvOptOuts(@TempDir Path tempDir) throws Exception {
        Path configPath = tempDir.resolve("config/update.json");

        // Missing file falls back to prerelease default.
        UpdateConfig defaults = UpdateConfig.load(configPath, MAPPER);
        assertEquals(UpdateChannel.PRERELEASE,
                UpdateConfig.resolveChannel(null, Map.of(), defaults).channel());
        assertEquals(UpdateConfig.ChannelSource.DEFAULT,
                UpdateConfig.resolveChannel(null, Map.of(), defaults).source());

        // Persisted stable overrides default.
        UpdateConfig.save(configPath, new UpdateConfig(UpdateChannel.STABLE, true, 24), MAPPER);
        UpdateConfig persisted = UpdateConfig.load(configPath, MAPPER);
        assertEquals(UpdateChannel.STABLE,
                UpdateConfig.resolveChannel(null, Map.of(), persisted).channel());
        assertEquals(UpdateConfig.ChannelSource.CONFIG,
                UpdateConfig.resolveChannel(null, Map.of(), persisted).source());

        // Environment overrides persisted config.
        assertEquals(UpdateChannel.PRERELEASE,
                UpdateConfig.resolveChannel(null, Map.of(UpdateConfig.ENV_CHANNEL, "prerelease"), persisted).channel());
        assertEquals(UpdateConfig.ChannelSource.ENVIRONMENT,
                UpdateConfig.resolveChannel(null, Map.of(UpdateConfig.ENV_CHANNEL, "prerelease"), persisted).source());

        // CLI flag overrides environment.
        assertEquals(UpdateChannel.STABLE,
                UpdateConfig.resolveChannel(UpdateChannel.STABLE,
                        Map.of(UpdateConfig.ENV_CHANNEL, "prerelease"), persisted).channel());
        assertEquals(UpdateConfig.ChannelSource.CLI,
                UpdateConfig.resolveChannel(UpdateChannel.STABLE,
                        Map.of(UpdateConfig.ENV_CHANNEL, "prerelease"), persisted).source());

        // Startup check opt-outs.
        assertTrue(UpdateConfig.isStartupCheckEnabled(Map.of(), persisted));
        assertFalse(UpdateConfig.isStartupCheckEnabled(Map.of(UpdateConfig.ENV_NO_UPDATE_CHECK, "1"), persisted));
        assertFalse(UpdateConfig.isStartupCheckEnabled(Map.of("CI", "true"), persisted));
        assertFalse(UpdateConfig.isStartupCheckEnabled(Map.of(), new UpdateConfig(UpdateChannel.STABLE, false, 24)));
    }

    @Test
    void updateCommandDefaultsToPrereleaseAndAllowsStableFlag(@TempDir Path tempDir) throws Exception {
        writeMetadata(tempDir, "0.1.0-rc.1", "cli-harness", "linux-x86_64", "none", "cli-harness-linux-x86_64");
        Path configPath = tempDir.resolve("config/update.json");
        Path cachePath = tempDir.resolve("cache/update-check.json");

        String releasesJson = """
                [
                  {"tag_name":"v0.1.0-rc.2","draft":false,"prerelease":true,"assets":[
                    {"name":"kompile-dist-0.1.0-rc.2-cli-harness-linux-x86_64.zip",
                     "browser_download_url":"https://example.test/rc2.zip"},
                    {"name":"kompile-dist-0.1.0-rc.2-cli-harness-linux-x86_64.zip.sha256",
                     "browser_download_url":"https://example.test/rc2.zip.sha256"}
                  ]},
                  {"tag_name":"v0.0.9","draft":false,"prerelease":false,"assets":[
                    {"name":"kompile-dist-0.0.9-cli-harness-linux-x86_64.zip",
                     "browser_download_url":"https://example.test/009.zip"},
                    {"name":"kompile-dist-0.0.9-cli-harness-linux-x86_64.zip.sha256",
                     "browser_download_url":"https://example.test/009.zip.sha256"}
                  ]}
                ]
                """;
        UpdateCommand.ReleaseResolver resolver = new UpdateCommand.DefaultReleaseResolver(
                uri -> releasesJson, MAPPER);

        // Default channel (prerelease) resolves 0.1.0-rc.2 and populates cache.
        StringWriter defaultOut = new StringWriter();
        StringWriter defaultErr = new StringWriter();
        UpdateCommand defaultCmd = new UpdateCommand(
                () -> tempDir, () -> "linux-x86_64", () -> true, Map.of(),
                resolver, () -> tempDir.resolve("installer.sh"), (a, e) -> 0,
                MAPPER, new PrintWriter(defaultOut, true), new PrintWriter(defaultErr, true),
                configPath, cachePath);

        assertEquals(0, new CommandLine(defaultCmd).execute("--check"));
        assertTrue(defaultOut.toString().contains("Channel:    prerelease (default)"), defaultOut.toString());
        assertTrue(defaultOut.toString().contains("Update available: 0.1.0-rc.1 -> 0.1.0-rc.2"), defaultOut.toString());

        UpdateCheckNotifier.Snapshot cached = UpdateCheckNotifier.readSnapshot(cachePath, MAPPER);
        assertNotNull(cached);
        assertEquals(UpdateChannel.PRERELEASE, cached.channel());
        assertEquals("0.1.0-rc.2", cached.latestVersion());

        // --channel stable ignores the prerelease and resolves only stable 0.0.9 (without downgrading).
        StringWriter stableOut = new StringWriter();
        UpdateCommand stableCmd = new UpdateCommand(
                () -> tempDir, () -> "linux-x86_64", () -> true, Map.of(),
                resolver, () -> tempDir.resolve("installer.sh"), (a, e) -> 0,
                MAPPER, new PrintWriter(stableOut, true), new PrintWriter(new StringWriter(), true),
                configPath, cachePath);

        assertEquals(0, new CommandLine(stableCmd).execute("--channel", "stable", "--check"));
        assertTrue(stableOut.toString().contains("Channel:    stable (--channel)"), stableOut.toString());
        assertTrue(stableOut.toString().contains("No newer compatible release was found (newest: 0.0.9)"),
                stableOut.toString());
    }

    @Test
    void stableChannelRejectsHyphenatedVersionEvenWhenGithubPrereleaseFlagIsFalse(@TempDir Path tempDir)
            throws Exception {
        UpdateCommand.InstalledDistribution installed = new UpdateCommand.InstalledDistribution(
                tempDir, "0.1.0-rc.1", "cli-harness", "linux-x86_64", "none", "cli-harness-linux-x86_64");
        String response = """
                [
                  {"tag_name":"v0.1.0-rc.2","draft":false,"prerelease":false,"assets":[
                    {"name":"kompile-dist-0.1.0-rc.2-cli-harness-linux-x86_64.zip",
                     "browser_download_url":"https://example.test/rc2.zip"},
                    {"name":"kompile-dist-0.1.0-rc.2-cli-harness-linux-x86_64.zip.sha256",
                     "browser_download_url":"https://example.test/rc2.zip.sha256"}
                  ]}
                ]
                """;
        UpdateCommand.DefaultReleaseResolver resolver = new UpdateCommand.DefaultReleaseResolver(
                uri -> response, MAPPER);

        IOException err = assertThrows(IOException.class,
                () -> resolver.resolve(installed, null, null, false));
        assertTrue(err.getMessage().contains("newest prerelease: 0.1.0-rc.2"), err.getMessage());
        assertEquals("0.1.0-rc.2", resolver.resolve(installed, null, null, true).version());
    }

    @Test
    void conflictingChannelFlagsAreRejected(@TempDir Path tempDir) throws Exception {
        writeMetadata(tempDir, "0.1.0-rc.1", "cli-harness", "linux-x86_64", "none", "cli-harness-linux-x86_64");
        StringWriter err = new StringWriter();
        UpdateCommand cmd = new UpdateCommand(
                () -> tempDir, () -> "linux-x86_64", () -> true, Map.of(),
                (installed, version, baseUrl, includePrerelease) ->
                        artifact("0.2.0", installed.distributionClassifier()),
                () -> tempDir.resolve("installer.sh"), (a, e) -> 0,
                MAPPER, new PrintWriter(new StringWriter(), true), new PrintWriter(err, true),
                tempDir.resolve("config/update.json"), tempDir.resolve("cache/update-check.json"));

        assertEquals(2, new CommandLine(cmd).execute("--prerelease", "--stable", "--check"));
        assertTrue(err.toString().contains("Cannot combine --prerelease and --stable"));
    }

    @Test
    void channelSubcommandPersistsChannelTogglesStartupCheckAndInvalidatesCache(@TempDir Path tempDir)
            throws Exception {
        Path configPath = tempDir.resolve("config/update.json");
        Path cachePath = tempDir.resolve("cache/update-check.json");
        UpdateCheckNotifier.writeSnapshot(cachePath, new UpdateCheckNotifier.Snapshot(
                Instant.now().toEpochMilli(), UpdateChannel.PRERELEASE, "0.1.0-rc.1",
                "cli-harness-linux-x86_64", "0.1.0-rc.2", "kompile.zip"), MAPPER);
        assertTrue(Files.isRegularFile(cachePath));

        StringWriter setOut = new StringWriter();
        UpdateCommand setCmd = new UpdateCommand(
                () -> tempDir, () -> "linux-x86_64", () -> true, Map.of(),
                (installed, version, baseUrl, includePrerelease) ->
                        artifact("0.2.0", installed.distributionClassifier()),
                () -> tempDir.resolve("installer.sh"), (a, e) -> 0,
                MAPPER, new PrintWriter(setOut, true), new PrintWriter(new StringWriter(), true),
                configPath, cachePath);

        assertEquals(0, new CommandLine(setCmd).execute("channel", "stable", "--startup-check", "off"));
        assertTrue(setOut.toString().contains("Update channel set to: stable"));
        assertTrue(setOut.toString().contains("Startup update checks: disabled"));
        assertFalse(Files.exists(cachePath), "Switching channel must invalidate cached update snapshot");

        UpdateConfig saved = UpdateConfig.load(configPath, MAPPER);
        assertEquals(UpdateChannel.STABLE, saved.channel());
        assertFalse(saved.checkOnStartup());

        StringWriter showOut = new StringWriter();
        UpdateCommand showCmd = new UpdateCommand(
                () -> tempDir, () -> "linux-x86_64", () -> true, Map.of(),
                (installed, version, baseUrl, includePrerelease) ->
                        artifact("0.2.0", installed.distributionClassifier()),
                () -> tempDir.resolve("installer.sh"), (a, e) -> 0,
                MAPPER, new PrintWriter(showOut, true), new PrintWriter(new StringWriter(), true),
                configPath, cachePath);

        assertEquals(0, new CommandLine(showCmd).execute("channel"));
        assertTrue(showOut.toString().contains("Active:        stable (config)"), showOut.toString());
        assertTrue(showOut.toString().contains("Startup check: disabled"), showOut.toString());
    }

    @Test
    void notifierPingsAsyncOnColdCacheThenUsesFreshCacheWithoutNetwork(@TempDir Path tempDir)
            throws Exception {
        writeMetadata(tempDir, "0.1.0-rc.1", "cli-harness", "linux-x86_64", "none", "cli-harness-linux-x86_64");
        Path configPath = tempDir.resolve("config/update.json");
        Path cachePath = tempDir.resolve("cache/update-check.json");
        Instant now = Instant.parse("2026-12-03T12:00:00Z");
        Clock fixedClock = Clock.fixed(now, ZoneOffset.UTC);

        AtomicInteger resolverCalls = new AtomicInteger();
        AtomicBoolean sawIncludePrerelease = new AtomicBoolean();
        UpdateCommand.ReleaseResolver resolver = (installed, version, baseUrl, includePrerelease) -> {
            resolverCalls.incrementAndGet();
            sawIncludePrerelease.set(includePrerelease);
            return artifact("0.1.0-rc.2", installed.distributionClassifier());
        };

        UpdateCheckNotifier notifier = new UpdateCheckNotifier(
                () -> tempDir, () -> "linux-x86_64", () -> true, Map.of(),
                configPath, cachePath, resolver, MAPPER, fixedClock);

        // Cold cache: no immediate notice, async ping runs and delivers notice + populates cache.
        AtomicReference<String> immediate1 = new AtomicReference<>();
        AtomicReference<String> async1 = new AtomicReference<>();
        notifier.checkOnStartup(immediate1::set, async1::set).get(5, TimeUnit.SECONDS);

        assertNull(immediate1.get());
        assertNotNull(async1.get());
        assertTrue(async1.get().contains("0.1.0-rc.1 -> 0.1.0-rc.2"), async1.get());
        assertTrue(async1.get().contains("prerelease channel"), async1.get());
        assertTrue(sawIncludePrerelease.get());
        assertEquals(1, resolverCalls.get());

        // Warm cache (within 24h): immediate notice delivered, ZERO network calls.
        AtomicReference<String> immediate2 = new AtomicReference<>();
        AtomicReference<String> async2 = new AtomicReference<>();
        notifier.checkOnStartup(immediate2::set, async2::set).get(5, TimeUnit.SECONDS);

        assertNotNull(immediate2.get());
        assertTrue(immediate2.get().contains("0.1.0-rc.1 -> 0.1.0-rc.2"));
        assertNull(async2.get());
        assertEquals(1, resolverCalls.get(), "Warm cache must not hit the network");

        // Expired cache (>24h later): triggers a fresh background ping.
        Clock laterClock = Clock.fixed(now.plus(Duration.ofHours(25)), ZoneOffset.UTC);
        UpdateCheckNotifier laterNotifier = new UpdateCheckNotifier(
                () -> tempDir, () -> "linux-x86_64", () -> true, Map.of(),
                configPath, cachePath, resolver, MAPPER, laterClock);
        laterNotifier.checkOnStartup(null, null).get(5, TimeUnit.SECONDS);
        assertEquals(2, resolverCalls.get(), "Expired cache must refresh");
    }

    @Test
    void notifierIsSilentWhenUpToDateOfflineUnmanagedOrOptedOut(@TempDir Path tempDir) throws Exception {
        writeMetadata(tempDir, "0.1.0-rc.1", "cli-harness", "linux-x86_64", "none", "cli-harness-linux-x86_64");
        Path configPath = tempDir.resolve("config/update.json");
        Path cachePath = tempDir.resolve("cache/update-check.json");
        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-03T12:00:00Z"), ZoneOffset.UTC);

        // Opt-out via KOMPILE_NO_UPDATE_CHECK=1 never touches resolver.
        AtomicInteger calls = new AtomicInteger();
        UpdateCheckNotifier optedOut = new UpdateCheckNotifier(
                () -> tempDir, () -> "linux-x86_64", () -> true,
                Map.of(UpdateConfig.ENV_NO_UPDATE_CHECK, "1"),
                configPath, cachePath,
                (installed, v, b, pre) -> {
                    calls.incrementAndGet();
                    return artifact("0.2.0", installed.distributionClassifier());
                },
                MAPPER, fixedClock);
        optedOut.checkOnStartup(msg -> { throw new AssertionError(msg); },
                msg -> { throw new AssertionError(msg); }).get(5, TimeUnit.SECONDS);
        assertEquals(0, calls.get());

        // Unmanaged runtime never pings.
        UpdateCheckNotifier unmanaged = new UpdateCheckNotifier(
                () -> tempDir, () -> "linux-x86_64", () -> false, Map.of(),
                configPath, cachePath,
                (installed, v, b, pre) -> {
                    calls.incrementAndGet();
                    return artifact("0.2.0", installed.distributionClassifier());
                },
                MAPPER, fixedClock);
        unmanaged.checkOnStartup(msg -> { throw new AssertionError(msg); },
                msg -> { throw new AssertionError(msg); }).get(5, TimeUnit.SECONDS);
        assertEquals(0, calls.get());

        // Offline / resolver error fails completely silently.
        UpdateCheckNotifier offline = new UpdateCheckNotifier(
                () -> tempDir, () -> "linux-x86_64", () -> true, Map.of(),
                configPath, cachePath,
                (installed, v, b, pre) -> {
                    throw new IOException("offline");
                },
                MAPPER, fixedClock);
        offline.checkOnStartup(msg -> { throw new AssertionError(msg); },
                msg -> { throw new AssertionError(msg); }).get(5, TimeUnit.SECONDS);
        assertFalse(Files.exists(cachePath));

        // Up-to-date result caches quietly and emits no notice.
        UpdateCheckNotifier upToDate = new UpdateCheckNotifier(
                () -> tempDir, () -> "linux-x86_64", () -> true, Map.of(),
                configPath, cachePath,
                (installed, v, b, pre) -> artifact("0.1.0-rc.1", installed.distributionClassifier()),
                MAPPER, fixedClock);
        upToDate.checkOnStartup(msg -> { throw new AssertionError(msg); },
                msg -> { throw new AssertionError(msg); }).get(5, TimeUnit.SECONDS);
        assertNotNull(UpdateCheckNotifier.readSnapshot(cachePath, MAPPER));
    }

    @Test
    void cliStartupGateExcludesNonInteractiveAndProtocolCommands() {
        assertTrue(UpdateCheckNotifier.shouldCheckCommand(new String[]{"doctor"}, true));
        assertTrue(UpdateCheckNotifier.shouldCheckCommand(new String[]{"status"}, true));
        assertFalse(UpdateCheckNotifier.shouldCheckCommand(new String[]{"doctor"}, false));
        assertFalse(UpdateCheckNotifier.shouldCheckCommand(new String[]{"mcp-stdio"}, true));
        assertFalse(UpdateCheckNotifier.shouldCheckCommand(new String[]{"update", "--check"}, true));
        assertFalse(UpdateCheckNotifier.shouldCheckCommand(new String[]{"chat"}, true));
        assertFalse(UpdateCheckNotifier.shouldCheckCommand(new String[]{"passthrough", "claude"}, true));
        assertFalse(UpdateCheckNotifier.shouldCheckCommand(new String[]{"status", "--json"}, true));
        assertFalse(UpdateCheckNotifier.shouldCheckCommand(new String[]{"--version"}, true));
        assertFalse(UpdateCheckNotifier.shouldCheckCommand(new String[]{"doctor", "--help"}, true));
    }

    @Test
    void installScriptResolvesPrereleaseByDefaultAndFiltersPrereleasesOnStableChannel(@TempDir Path tempDir)
            throws Exception {
        Path repoInstaller = Path.of("").toAbsolutePath();
        while (repoInstaller != null && !Files.isRegularFile(repoInstaller.resolve("install.sh"))) {
            repoInstaller = repoInstaller.getParent();
        }
        assertNotNull(repoInstaller, "Could not locate repository root install.sh");
        Path installSh = repoInstaller.resolve("install.sh");

        String releasesJson = """
                [
                  {"tag_name":"v0.2.0-rc.1","draft":false,"prerelease":true},
                  {"tag_name":"v0.1.0","draft":false,"prerelease":false}
                ]
                """;
        Path fakeBin = tempDir.resolve("fake-bin");
        Files.createDirectories(fakeBin);
        Path fakeCurl = fakeBin.resolve("curl");
        Files.writeString(fakeCurl, "#!/usr/bin/env bash\nprintf '%s' '" + releasesJson.replace("\n", " ") + "'\n");
        fakeCurl.toFile().setExecutable(true);

        // Source only resolve_version by invoking bash with a tiny harness after extracting the function.
        // Instead, invoke install.sh with --channel bogus to verify validation and check resolve_version directly.
        ProcessBuilder badChannel = new ProcessBuilder("bash", installSh.toString(), "--channel", "bogus", "--version", "0.1.0");
        badChannel.redirectErrorStream(true);
        Process badProc = badChannel.start();
        String badOut = new String(badProc.getInputStream().readAllBytes());
        assertEquals(1, badProc.waitFor(), badOut);
        assertTrue(badOut.contains("Unsupported release channel 'bogus'"), badOut);

        // Extract and invoke resolve_version directly for both default (prerelease) and stable channels.
        String probe = """
                set -euo pipefail
                GITHUB_REPO="GetKompile/kompile"
                VERSION=""
                CHANNEL="$1"
                eval "$(sed -n '/^resolve_version()/,/^}/p' "$2")"
                resolve_version
                """;
        for (Map.Entry<String, String> expected : Map.of("prerelease", "0.2.0-rc.1", "stable", "0.1.0").entrySet()) {
            ProcessBuilder pb = new ProcessBuilder("bash", "-c", probe, "probe", expected.getKey(), installSh.toString());
            pb.environment().put("PATH", fakeBin + ":" + System.getenv("PATH"));
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes()).trim();
            assertEquals(0, p.waitFor(), "channel=" + expected.getKey() + " output=" + out);
            assertEquals(expected.getValue(), out, "channel=" + expected.getKey());
        }
    }

    private static UpdateCommand.ReleaseArtifact artifact(String version, String classifier) {
        String name = "kompile-dist-" + version + "-" + classifier + ".zip";
        return new UpdateCommand.ReleaseArtifact(
                version, name,
                URI.create("https://example.test/" + name),
                URI.create("https://example.test/" + name + ".sha256"));
    }

    private static void writeMetadata(
            Path root,
            String version,
            String variant,
            String platform,
            String backendProfile,
            String classifier) throws IOException {
        Files.writeString(root.resolve(".dist-info.json"), """
                {
                  "version": "%s",
                  "variant": "%s",
                  "platform": "%s",
                  "backendProfile": "%s",
                  "distributionClassifier": "%s"
                }
                """.formatted(version, variant, platform, backendProfile, classifier));
    }
}
