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
package ai.kompile.cli.main.sync;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@ResourceLock("java.lang.System.properties")
@ResourceLock("SYSTEM_OUT")
@ResourceLock("SYSTEM_ERR")
class SyncBootstrapAndCatalogTest {

    @TempDir
    Path temp;

    @Test
    void presetsExcludeAndArtifactValidationWork() {
        List<String> portable = SyncCatalog.validate(List.of("portable"));
        assertTrue(portable.containsAll(List.of("skills", "memories", "roles", "prompts", "provider-skills", "agents", "config")));
        assertFalse(SyncCatalog.includesSensitive(portable));

        List<String> filtered = SyncCatalog.validate(List.of("portable"), List.of("config,prompts"));
        assertFalse(filtered.contains("config"));
        assertFalse(filtered.contains("prompts"));
        assertTrue(filtered.contains("agents"));

        assertThrows(IllegalArgumentException.class,
                () -> SyncCatalog.validate(List.of("skills"), List.of("skills")));

        List<String> cliAll = SyncCatalog.validateArtifacts(List.of("cli-all"));
        assertEquals(SyncCatalog.CLI_ARTIFACTS, cliAll);
        List<String> harness = SyncCatalog.validateArtifacts(List.of("harness"));
        assertEquals(SyncCatalog.HARNESS_ARTIFACTS, harness);
        assertFalse(SyncCatalog.isBackendCoupledArtifact("launcher"));
        assertFalse(SyncCatalog.isBackendCoupledArtifact("remote-cli"));
        assertFalse(SyncCatalog.isBackendCoupledArtifact("cli-harness"));
        assertFalse(SyncCatalog.isBackendCoupledArtifact("chat-harness"));
        assertTrue(SyncCatalog.isBackendCoupledArtifact("cli"));
        assertTrue(SyncCatalog.isBackendCoupledArtifact("local-runtime"));
    }

    @Test
    void portableConfigSyncExcludesMachineBoundFilesAndExtendedHarnessesScanCleanly() throws Exception {
        Path profile = temp.resolve("profile");
        Path kompile = profile.resolve(".kompile");
        write(kompile.resolve("config/subagent-config.json"), "{\"default\":\"claude\"}");
        write(kompile.resolve("config/model-prices.json"), "{}");
        write(kompile.resolve("config/nd4j-environment-config.json"), "{\"backend\":\"cuda\"}");
        write(kompile.resolve("config/subprocess-backend-config.json"), "{}");
        write(kompile.resolve("config/gpu-limits.json"), "{}");
        write(kompile.resolve("config/auth.json"), "{\"secret\":\"never\"}");
        write(kompile.resolve("agents/reviewer.md"), "# reviewer");
        write(profile.resolve(".gemini/settings.json"), "{\"model\":\"gemini\"}");
        write(profile.resolve(".config/opencode/opencode.json"), "{\"model\":\"oc\"}");
        write(profile.resolve(".pi/agent/settings.json"), "{\"model\":\"pi\"}");

        SyncPaths paths = new SyncPaths(kompile, SyncScope.GLOBAL, profile);
        var inv = SyncInventoryScanner.scan(paths,
                List.of(SyncCatalog.CONFIG, SyncCatalog.AGENTS, SyncCatalog.HARNESS_SETTINGS));

        assertEquals(List.of("model-prices.json", "subagent-config.json"),
                inv.get(SyncCatalog.CONFIG).stream().map(SyncEntry::relativePath).toList());
        assertEquals(List.of("reviewer.md"),
                inv.get(SyncCatalog.AGENTS).stream().map(SyncEntry::relativePath).toList());
        assertEquals(List.of("gemini/settings.json", "opencode/opencode.json", "pi/settings.json"),
                inv.get(SyncCatalog.HARNESS_SETTINGS).stream().map(SyncEntry::relativePath).toList());
    }

    @Test
    void sshTargetValidatorAcceptsAliasesAndUserAtHostAndRejectsInjections() {
        assertTrue(SyncTransport.isValidSshTarget("bazzite"));
        assertTrue(SyncTransport.isValidSshTarget("bazzite@192.168.1.50"));
        assertTrue(SyncTransport.isValidSshTarget("user@my-box.local"));
        assertTrue(SyncTransport.isValidSshTarget("user@[::1]"));

        assertFalse(SyncTransport.isValidSshTarget("-oProxyCommand=id"));
        assertFalse(SyncTransport.isValidSshTarget("host;rm -rf /"));
        assertFalse(SyncTransport.isValidSshTarget("user@host extra"));
        assertFalse(SyncTransport.isValidSshTarget(""));
    }

    @Test
    void parsesBazziteEmptyInstallProbeAndInstalledNvidiaProbe() {
        RemoteInstallProbe bazzite = RemoteInstallProbe.parseProbeOutput("""
                REAL_HOME=/var/home/bazzite
                KOMPILE_HOME=/var/home/bazzite/.kompile
                OS=Linux
                ARCH=x86_64
                KOMPILE_BIN=
                HAS_RSYNC=true
                JAVA_VERSION=openjdk version "17.0.17"
                DETECTED_BACKEND=vulkan
                """);
        assertEquals("/var/home/bazzite", bazzite.realHome());
        assertEquals("/var/home/bazzite/.kompile", bazzite.kompileHome());
        assertEquals("linux-x86_64", bazzite.platform());
        assertTrue(bazzite.emptyInstall());
        assertTrue(bazzite.hasRsync());
        assertEquals("vulkan", bazzite.effectiveBackend());

        RemoteInstallProbe nvidia = RemoteInstallProbe.parseProbeOutput("""
                REAL_HOME=/home/dev
                KOMPILE_HOME=/home/dev/.kompile
                OS=Linux
                ARCH=x86_64
                KOMPILE_BIN=/home/dev/.kompile/bin/kompile
                HAS_RSYNC=true
                JAVA_VERSION=openjdk version "17.0.17"
                DETECTED_BACKEND=cuda-12.9
                DIST_BACKEND=cuda-12.9
                DIST_VARIANT=cli-only
                DIST_VERSION=0.1.0-SNAPSHOT
                """);
        assertFalse(nvidia.emptyInstall());
        assertEquals("/home/dev/.kompile/bin/kompile", nvidia.kompileBinary());
        assertEquals("cuda-12.9", nvidia.effectiveBackend());
    }

    @Test
    void nvidiaHostDefaultsToTheCudaLineBuiltForItsPlatform() {
        assertEquals("cuda-13.1", RemoteInstallProbe.defaultCudaProfile("linux-arm64"));
        assertEquals("cuda-12.9", RemoteInstallProbe.defaultCudaProfile("linux-x86_64"));
        assertEquals("cuda-12.9", RemoteInstallProbe.defaultCudaProfile("windows-x86_64"));

        String script = RemoteInstallProbe.buildRemoteProbeScript(null);
        assertTrue(script.contains("Linux-aarch64|Linux-arm64) BACKEND=cuda-13.1;;"), script);
        assertTrue(script.contains("*) BACKEND=cuda-12.9;;"), script);
    }

    @Test
    void artifactDeployerHandlesEmptyBootstrapAndCrossBackendPolicies() throws Exception {
        Path localInstall = temp.resolve("local-install");
        write(localInstall.resolve("bin/kompile"), "#!/usr/bin/env bash\necho 0.1.0-SNAPSHOT\n");
        localInstall.resolve("bin/kompile").toFile().setExecutable(true);
        write(localInstall.resolve("lib/kompile-cli.jar"), "synthetic-cli-jar");
        write(localInstall.resolve("lib/kompile-remote.jar"), "synthetic-remote-jar");
        write(localInstall.resolve(".dist-info.json"), """
                {"version":"0.1.0-SNAPSHOT","variant":"cli-only","platform":"linux-x86_64","backendProfile":"cuda-12.9"}
                """);

        RemoteInstallProbe localProbe = RemoteInstallProbe.probeLocal(localInstall);
        RemoteInstallProbe emptySameBackend = new RemoteInstallProbe(
                "/var/home/bazzite", temp.resolve("empty-target").toString(),
                localProbe.platform(), "17", false, null, true, "cuda-12.9", "", "", "");
        RemoteInstallProbe emptyVulkan = new RemoteInstallProbe(
                "/var/home/bazzite", "/var/home/bazzite/.kompile",
                localProbe.platform(), "17", false, null, true, "vulkan", "", "", "");

        // 1. Same backend -> DIRECT_COPY onto empty target, purges stale .boot-inf-extracted, writes .dist-info.json.
        Path emptyTarget = temp.resolve("empty-target");
        write(emptyTarget.resolve("lib/.boot-inf-extracted/stale.txt"), "stale");
        var directPlan = SyncArtifactDeployer.plan(
                List.of("launcher", "cli"), "auto", localInstall, localProbe, emptySameBackend, null, false);
        assertEquals(SyncArtifactDeployer.Strategy.DIRECT_COPY, directPlan.strategy());
        SyncArtifactDeployer.executeLocal(directPlan, emptyTarget, s -> { });
        assertTrue(Files.isExecutable(emptyTarget.resolve("bin/kompile")));
        assertEquals("synthetic-cli-jar", Files.readString(emptyTarget.resolve("lib/kompile-cli.jar")));
        assertFalse(Files.exists(emptyTarget.resolve("lib/.boot-inf-extracted")));
        assertTrue(Files.isDirectory(emptyTarget.resolve("logs")));
        assertTrue(Files.isDirectory(emptyTarget.resolve("extensions")));
        JsonNode distInfo = SyncProtocol.mapper().readTree(emptyTarget.resolve(".dist-info.json").toFile());
        assertEquals("cuda-12.9", distInfo.path("backendProfile").asText());

        // 2. Lane-agnostic artifacts (launcher + remote-cli) allow DIRECT_COPY even across backends.
        var agnosticPlan = SyncArtifactDeployer.plan(
                List.of("launcher", "remote-cli"), "vulkan", localInstall, localProbe, emptyVulkan, null, false);
        assertEquals(SyncArtifactDeployer.Strategy.DIRECT_COPY, agnosticPlan.strategy());

        // 3. Backend-coupled artifact with mismatched backend fails closed when no repo and no --from-release.
        IOException mismatch = assertThrows(IOException.class, () -> SyncArtifactDeployer.plan(
                List.of("launcher", "cli"), "vulkan", localInstall, localProbe, emptyVulkan, null, false));
        assertTrue(mismatch.getMessage().contains("Backend mismatch"), mismatch.getMessage());

        // 4. With local repo checkout on same platform -> LOCAL_CROSS_BACKEND_BUILD.
        Path fakeRepo = temp.resolve("repo");
        write(fakeRepo.resolve("pom.xml"), "<project/>");
        write(fakeRepo.resolve("kompile-cli/pom.xml"), "<project/>");
        var buildPlan = SyncArtifactDeployer.plan(
                List.of("launcher", "cli"), "vulkan", localInstall, localProbe, emptyVulkan, fakeRepo, false);
        assertEquals(SyncArtifactDeployer.Strategy.LOCAL_CROSS_BACKEND_BUILD, buildPlan.strategy());
        assertEquals("vulkan", buildPlan.targetBackend());

        // 5. With --from-release -> REMOTE_INSTALL_SCRIPT even cross-OS.
        RemoteInstallProbe macTarget = new RemoteInstallProbe(
                "/Users/dev", "/Users/dev/.kompile", "macosx-arm64", "17", false, null, true, "cpu", "", "", "");
        var releasePlan = SyncArtifactDeployer.plan(
                List.of("launcher", "cli"), "cpu", localInstall, localProbe, macTarget, null, true);
        assertEquals(SyncArtifactDeployer.Strategy.REMOTE_INSTALL_SCRIPT, releasePlan.strategy());

        // 6. Slim harness preset (launcher, cli-harness, chat-harness, remote-cli) uses DIRECT_COPY
        //    even across DIFFERENT OS/arch AND DIFFERENT GPU backends, and NEVER pushes a full
        //    cli-only jar as cli-harness — it resolves the slim cli-harness jar from repo target/ instead.
        write(localInstall.resolve("lib/kompile-chat-harness.jar"), "fake-chat-harness");
        write(localInstall.resolve("lib/kompile-remote.jar"), "fake-remote-cli");
        assertThrows(IOException.class, () -> SyncArtifactDeployer.plan(
                SyncCatalog.HARNESS_ARTIFACTS, "cpu", localInstall, localProbe, macTarget, null, false));
        Path builtHarnessJar = fakeRepo.resolve("kompile-cli/kompile-cli-harness/target/kompile-cli-harness-0.1.0-SNAPSHOT-shaded.jar");
        write(builtHarnessJar, "slim-cli-harness-jar");
        var crossOsHarnessPlan = SyncArtifactDeployer.plan(
                SyncCatalog.HARNESS_ARTIFACTS, "cpu", localInstall, localProbe, macTarget, fakeRepo, false);
        assertEquals(SyncArtifactDeployer.Strategy.DIRECT_COPY, crossOsHarnessPlan.strategy());
        assertEquals(4, crossOsHarnessPlan.items().size());
        var harnessItem = crossOsHarnessPlan.items().stream()
                .filter(i -> SyncCatalog.ARTIFACT_CLI_HARNESS.equals(i.spec().family()))
                .findFirst().orElseThrow();
        assertEquals(builtHarnessJar, harnessItem.localSource());

        // 6b. Deploying cli-harness to a CUDA host must write a backend-agnostic .dist-info.json
        //     classifier (cli-harness-<platform>, never cli-harness-<platform>-cuda-13.1) so
        //     subsequent `kompile update` resolves the release catalog cleanly.
        RemoteInstallProbe sparkTarget = new RemoteInstallProbe(
                "/home/dev", "/home/dev/.kompile", "linux-arm64", "21", true, "/home/dev/.kompile/bin/kompile",
                true, "cuda-13.1", "cuda-13.1", "cli-harness", "0.1.0-rc.3");
        var sparkHarnessPlan = SyncArtifactDeployer.plan(
                SyncCatalog.HARNESS_ARTIFACTS, "cuda-13.1", localInstall, localProbe, sparkTarget, fakeRepo, false);
        JsonNode sparkDistInfo = SyncProtocol.mapper().readTree(
                SyncArtifactDeployer.buildDistInfoJson(sparkHarnessPlan, sparkTarget));
        assertEquals("cli-harness", sparkDistInfo.path("variant").asText());
        assertEquals("linux-arm64", sparkDistInfo.path("platform").asText());
        assertEquals("none", sparkDistInfo.path("backendProfile").asText());
        assertEquals("none", sparkDistInfo.path("backend").asText());
        assertEquals("cli-harness-linux-arm64", sparkDistInfo.path("distributionClassifier").asText());

        // 7. Follow-on local-runtime companion IS backend-coupled and fails closed across mismatched lanes.
        write(localInstall.resolve("lib/kompile-local-runtime.jar"), "fake-local-runtime");
        IOException companionMismatch = assertThrows(IOException.class, () -> SyncArtifactDeployer.plan(
                List.of("local-runtime"), "vulkan", localInstall, localProbe, emptyVulkan, null, false));
        assertTrue(companionMismatch.getMessage().contains("Backend mismatch"), companionMismatch.getMessage());
    }

    @Test
    void resetBaselineRecoversFromMountIdentityChange() throws Exception {
        String prevHome = System.getProperty("user.home");
        try {
            Path localProfile = temp.resolve("local-user");
            Path remoteProfile = temp.resolve("remote-user");
            Files.createDirectories(localProfile.resolve(".kompile"));
            Files.createDirectories(remoteProfile.resolve(".kompile"));
            System.setProperty("user.home", localProfile.toString());

            write(localProfile.resolve(".kompile/skills/a/SKILL.md"), "skill-a");
            var store = new SyncPeerStore(localProfile.resolve(".kompile"));
            ObjectNode peer = SyncProtocol.mapper().createObjectNode();
            peer.put("name", "bazzite");
            peer.put("ssh", "bazzite@192.168.1.50");
            store.savePeer("bazzite", peer);
            // Seed a baseline with an old mountIdentity (simulating /home -> /var/home change).
            store.saveBaseline("bazzite", SyncScope.parse("global"),
                    Map.of("skills/a/SKILL.md", "stale-hash"),
                    Map.of("mountIdentity", "old-mount-identity"));

            SyncCommand cmd = new SyncCommand() {
                @Override
                SyncTransport buildTransport(ObjectNode p, List<String> c, SyncScope s) {
                    try {
                        var handler = SyncServeHandler.create(
                                new SyncPaths(remoteProfile.resolve(".kompile"), "global", remoteProfile), c, null);
                        return new InProcessTransport(handler);
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    }
                }
            };
            int exit = executeCapturing(cmd, "bazzite", "--only", "skills", "--reset-baseline", "--yes").exit;
            assertEquals(0, exit);
            assertEquals("skill-a", Files.readString(remoteProfile.resolve(".kompile/skills/a/SKILL.md")));
        } finally {
            if (prevHome == null) System.clearProperty("user.home");
            else System.setProperty("user.home", prevHome);
        }
    }

    @Test
    void helloHandshakeCarriesPlatformBackendAndVersionMetadata() throws Exception {
        Path remoteHome = Files.createDirectories(temp.resolve("remote-home"));
        SyncServeHandler handler = SyncServeHandler.create(remoteHome, List.of("skills"), null);
        try (SyncSession session = new SyncSession(new InProcessTransport(handler),
                Map.of("skills", List.of()), Map.of(), e -> new byte[0], s -> { })) {
            session.handshake();
            assertFalse(session.remotePlatform().isBlank());
            assertFalse(session.remoteBackendProfile().isBlank());
            assertFalse(session.remoteCliVersion().isBlank());
        }
    }

    @Test
    void bootstrapArtifactsOnlyPopulatesEmptyLocalInstallAndUpdatesDistInfo() throws Exception {
        String prevHome = System.getProperty("user.home");
        String prevInstall = System.getProperty("kompile.install.dir");
        try {
            Path localProfile = Files.createDirectories(temp.resolve("src-profile"));
            Path localInstall = localProfile.resolve(".kompile");
            write(localInstall.resolve("bin/kompile"), "#!/usr/bin/env bash\necho 0.1.0-SNAPSHOT\n");
            localInstall.resolve("bin/kompile").toFile().setExecutable(true);
            write(localInstall.resolve("lib/kompile-remote.jar"), "remote-jar-bytes");
            write(localInstall.resolve(".dist-info.json"),
                    "{\"version\":\"0.1.0-SNAPSHOT\",\"variant\":\"cli-only\",\"platform\":\""
                            + RemoteInstallProbe.currentPlatform() + "\",\"backendProfile\":\"cuda-12.9\"}");
            System.setProperty("user.home", localProfile.toString());
            System.setProperty("kompile.install.dir", localInstall.toString());

            Path targetEmpty = temp.resolve("empty-bazzite-home");
            CliOut out = executeCapturing(new SyncCommand(),
                    "--ssh", "bazzite@192.168.1.50",
                    "--local", "--home", targetEmpty.toString(),
                    "--artifacts", "launcher,remote-cli",
                    "--artifacts-only",
                    "--backend", "vulkan",
                    "--yes");
            assertEquals(0, out.exit, out.output);
            assertTrue(Files.isExecutable(targetEmpty.resolve("bin/kompile")));
            assertEquals("remote-jar-bytes", Files.readString(targetEmpty.resolve("lib/kompile-remote.jar")));
            assertTrue(Files.isRegularFile(targetEmpty.resolve(".dist-info.json")));
            JsonNode dist = SyncProtocol.mapper().readTree(targetEmpty.resolve(".dist-info.json").toFile());
            assertEquals("vulkan", dist.path("backendProfile").asText());
        } finally {
            if (prevHome == null) System.clearProperty("user.home");
            else System.setProperty("user.home", prevHome);
            if (prevInstall == null) System.clearProperty("kompile.install.dir");
            else System.setProperty("kompile.install.dir", prevInstall);
        }
    }

    @Test
    void sshDryRunOnEmptyInstallPrintsBootstrapPlanWithoutOpeningServeSession() throws Exception {
        String prevHome = System.getProperty("user.home");
        String prevInstall = System.getProperty("kompile.install.dir");
        try {
            Path localProfile = Files.createDirectories(temp.resolve("dry-profile"));
            Path localInstall = localProfile.resolve(".kompile");
            write(localInstall.resolve("bin/kompile"), "#!/usr/bin/env bash\n");
            write(localInstall.resolve("lib/kompile-remote.jar"), "remote-jar");
            System.setProperty("user.home", localProfile.toString());
            System.setProperty("kompile.install.dir", localInstall.toString());

            SyncCommand cmd = new SyncCommand() {
                @Override
                RemoteInstallProbe probeTarget(ObjectNode peer) {
                    return new RemoteInstallProbe("/var/home/bazzite", "/var/home/bazzite/.kompile",
                            RemoteInstallProbe.currentPlatform(), "openjdk 17", false, null, true, "vulkan", "", "", "");
                }

                @Override
                SyncTransport buildTransport(ObjectNode p, List<String> c, SyncScope s) {
                    fail("Dry run on empty install must not attempt SSH serve session");
                    return null;
                }
            };
            CliOut out = executeCapturing(cmd, "bazzite@192.168.1.50",
                    "--artifacts", "launcher,remote-cli", "--dry-run");
            assertEquals(0, out.exit, out.output);
            assertTrue(out.output.contains("Runtime artifact plan"), out.output);
            assertTrue(out.output.contains("/var/home/bazzite/.kompile"), out.output);
        } finally {
            if (prevHome == null) System.clearProperty("user.home");
            else System.setProperty("user.home", prevHome);
            if (prevInstall == null) System.clearProperty("kompile.install.dir");
            else System.setProperty("kompile.install.dir", prevInstall);
        }
    }

    private static void write(Path path, String text) throws IOException {
        Files.createDirectories(path.getParent());
        Files.writeString(path, text, StandardCharsets.UTF_8);
    }

    private record CliOut(int exit, String output) { }

    private static CliOut executeCapturing(SyncCommand cmd, String... args) {
        PrintStream oldOut = System.out, oldErr = System.err;
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        PrintStream capture = new PrintStream(buf, true, StandardCharsets.UTF_8);
        System.setOut(capture);
        System.setErr(capture);
        try {
            int exit = new CommandLine(cmd).execute(args);
            return new CliOut(exit, buf.toString(StandardCharsets.UTF_8));
        } finally {
            System.setOut(oldOut);
            System.setErr(oldErr);
        }
    }

    private static final class InProcessTransport implements SyncTransport {
        private final SyncServeHandler handler;
        private final java.io.PipedOutputStream toServer = new java.io.PipedOutputStream();
        private final java.io.PipedInputStream fromServer;

        InProcessTransport(SyncServeHandler handler) throws IOException {
            this.handler = handler;
            var serverIn = new java.io.PipedInputStream(toServer, 65536);
            var serverOut = new java.io.PipedOutputStream();
            this.fromServer = new java.io.PipedInputStream(serverOut, 65536);
            Thread t = new Thread(() -> {
                try (var reader = SyncProtocol.reader(serverIn);
                     var writer = new java.io.BufferedWriter(new java.io.OutputStreamWriter(serverOut, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (line.isBlank()) continue;
                        var resp = handler.handle(SyncProtocol.mapper().readTree(line));
                        writer.write(SyncProtocol.toLine(resp));
                        writer.newLine();
                        writer.flush();
                    }
                } catch (IOException ignored) { }
            }, "sync-inprocess-test");
            t.setDaemon(true);
            t.start();
        }

        @Override public java.io.OutputStream stdin() { return toServer; }
        @Override public java.io.InputStream stdout() { return fromServer; }
        @Override public String describe() { return "in-process"; }
        @Override public void close() {
            try { toServer.close(); } catch (IOException ignored) { }
            handler.close();
        }
    }
}
