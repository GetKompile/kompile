package ai.kompile.cli.main;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CliProcessLauncherTest {

    @TempDir Path tempDir;

    @Test
    void jvmCliDefaultsToSmallStartupHeapIdleCollectionAndBoundedMax() {
        // min(2 GiB, 25% of RAM) + tighter G1 free ratios + bounded GC/JIT threads
        assertEquals(List.of("-Xms64m", "-XX:G1PeriodicGCInterval=60000",
                        "-XX:MinHeapFreeRatio=15", "-XX:MaxHeapFreeRatio=30",
                        "-XX:ParallelGCThreads=2", "-XX:ConcGCThreads=1",
                        "-XX:G1ConcRefinementThreads=2", "-XX:CICompilerCount=2", "-Xmx2048m"),
                CliProcessLauncher.jvmMemoryArguments(Map.of(), 128 * 1024));
        assertEquals(List.of("-Xms64m", "-XX:G1PeriodicGCInterval=60000",
                        "-XX:MinHeapFreeRatio=15", "-XX:MaxHeapFreeRatio=30",
                        "-XX:ParallelGCThreads=2", "-XX:ConcGCThreads=1",
                        "-XX:G1ConcRefinementThreads=2", "-XX:CICompilerCount=2", "-Xmx1024m"),
                CliProcessLauncher.jvmMemoryArguments(Map.of(), 4 * 1024));
        assertEquals(List.of("-Xms64m", "-XX:G1PeriodicGCInterval=60000",
                        "-XX:MinHeapFreeRatio=15", "-XX:MaxHeapFreeRatio=30",
                        "-XX:ParallelGCThreads=2", "-XX:ConcGCThreads=1",
                        "-XX:G1ConcRefinementThreads=2", "-XX:CICompilerCount=2"),
                CliProcessLauncher.jvmMemoryArguments(Map.of(), 0));
        assertEquals(List.of("-Xms128m", "-XX:G1PeriodicGCInterval=0",
                        "-XX:MinHeapFreeRatio=15", "-XX:MaxHeapFreeRatio=30",
                        "-XX:ParallelGCThreads=4", "-XX:ConcGCThreads=1",
                        "-XX:G1ConcRefinementThreads=4", "-XX:CICompilerCount=2", "-Xmx4g"),
                CliProcessLauncher.jvmMemoryArguments(Map.of("KOMPILE_CLI_INITIAL_HEAP", "128m",
                        "KOMPILE_CLI_IDLE_GC_MS", "0", "KOMPILE_CLI_GC_THREADS", "4",
                        "KOMPILE_CLI_MAX_HEAP", "4g"), 128 * 1024));
        assertEquals(List.of("-Xms64m", "-XX:G1PeriodicGCInterval=60000",
                        "-XX:MinHeapFreeRatio=15", "-XX:MaxHeapFreeRatio=30"),
                CliProcessLauncher.jvmMemoryArguments(Map.of(
                        "KOMPILE_CLI_MAX_HEAP", "off",
                        "KOMPILE_CLI_GC_THREADS", "off"), 128 * 1024));
    }

    @Test
    void jvmAcceptsDefaultCliMemoryAndThreadFlags() throws Exception {
        List<String> cmd = new java.util.ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        cmd.addAll(CliProcessLauncher.jvmMemoryArguments(Map.of(), 128 * 1024));
        cmd.add("-version");
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        CliProcessLauncher.applyChildMemoryEnvironment(pb.environment());
        assertEquals("2", pb.environment().get("MALLOC_ARENA_MAX"));
        assertEquals("131072", pb.environment().get("MALLOC_TRIM_THRESHOLD_"));
        Process process = pb.start();
        try {
            assertTrue(process.waitFor(10, TimeUnit.SECONDS), "JVM -version must terminate");
            String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(0, process.exitValue(), output);
        } finally {
            process.destroyForcibly();
        }
    }

    @Test
    void sharedHttpClientsReuseSingletonPerTimeoutAndRedirectPolicy() {
        var c1 = ai.kompile.cli.common.http.KompileHttpClient.sharedHttpClient();
        var c2 = ai.kompile.cli.common.http.KompileHttpClient.sharedHttpClient(java.time.Duration.ofSeconds(10));
        var c3 = ai.kompile.cli.common.http.KompileHttpClient.sharedRedirectingHttpClient(java.time.Duration.ofSeconds(10));
        assertTrue(c1 == c2, "identical connect timeout must reuse the same HttpClient instance");
        assertTrue(c1 != c3, "redirecting policy must use its own shared HttpClient instance");
    }

    @Test
    void distributionLauncherAppliesTheSameMemoryPolicyToChatAndMcp() throws Exception {
        Path repository = Path.of("").toAbsolutePath();
        while (repository != null && !Files.isRegularFile(repository.resolve("kompile-dist/src/main/scripts/kompile.sh"))) {
            repository = repository.getParent();
        }
        assertTrue(repository != null, "repository launcher must be available to this source regression test");
        Path bin = Files.createDirectories(tempDir.resolve("bin"));
        Files.createDirectories(tempDir.resolve("lib"));
        Files.createFile(tempDir.resolve("lib/kompile-cli.jar"));
        Path script = Files.copy(repository.resolve("kompile-dist/src/main/scripts/kompile.sh"), bin.resolve("kompile"));
        Path fakeJava = Files.writeString(tempDir.resolve("fake-java"),
                "#!/usr/bin/env bash\nprintf 'ENV_MALLOC_ARENA_MAX=%s\\nENV_MALLOC_TRIM_THRESHOLD_=%s\\nENV_TMPDIR=%s\\n' \"$MALLOC_ARENA_MAX\" \"$MALLOC_TRIM_THRESHOLD_\" \"$TMPDIR\"\nprintf '%s\\n' \"$@\"\n");
        assertTrue(fakeJava.toFile().setExecutable(true));
        for (boolean scoped : List.of(false, true)) {
            List<String> command = scoped
                    ? List.of("bash", script.toString(), "mcp-stdio", "--transcript-id", "11111111-1111-1111-1111-111111111111")
                    : List.of("bash", script.toString(), "--version");
            ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
            builder.environment().put("HOME", tempDir.toString());
            builder.environment().put("KOMPILE_JAVA", fakeJava.toString());
            for (String key : List.of("KOMPILE_CLI_INITIAL_HEAP", "KOMPILE_CLI_IDLE_GC_MS",
                    "KOMPILE_CLI_MAX_HEAP", "KOMPILE_CLI_GC_THREADS", "KOMPILE_CLI_MALLOC_ARENA_MAX",
                    "KOMPILE_CLI_MALLOC_TRIM_THRESHOLD", "MALLOC_ARENA_MAX", "MALLOC_TRIM_THRESHOLD_",
                    "KOMPILE_TRANSCRIPT_UUID")) {
                builder.environment().remove(key);
            }
            Process process = builder.start();
            try {
                assertTrue(process.waitFor(10, TimeUnit.SECONDS), "fake JVM launcher must terminate");
                String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                assertEquals(0, process.exitValue(), output);
                assertTrue(output.contains("ENV_MALLOC_ARENA_MAX=2\n"), output);
                assertTrue(output.contains("ENV_MALLOC_TRIM_THRESHOLD_=131072\n"), output);
                String expectedTmp = tempDir.toRealPath().resolve(".kompile/tmp").toString();
                assertTrue(output.contains("ENV_TMPDIR=" + expectedTmp + "\n"), output);
                assertTrue(output.contains("-Djava.io.tmpdir=" + expectedTmp + "\n"), output);
                assertTrue(output.contains("-Xms64m\n"), output);
                assertTrue(output.contains("-XX:G1PeriodicGCInterval=60000\n"), output);
                assertTrue(output.contains("-XX:MinHeapFreeRatio=15\n"), output);
                assertTrue(output.contains("-XX:MaxHeapFreeRatio=30\n"), output);
                assertTrue(output.contains("-XX:ParallelGCThreads=2\n"), output);
                assertTrue(output.contains("-XX:ConcGCThreads=1\n"), output);
                assertTrue(output.contains("-XX:G1ConcRefinementThreads=2\n"), output);
                assertTrue(output.contains("-XX:CICompilerCount=2\n"), output);
                long quarterMb = Long.parseLong(Files.readAllLines(Path.of("/proc/meminfo")).stream()
                        .filter(line -> line.startsWith("MemTotal:")).findFirst().orElseThrow()
                        .replaceAll("[^0-9]", "")) / 1024 / 4;
                assertTrue(output.contains("-Xmx" + Math.min(2048, quarterMb) + "m\n"), output);
            } finally {
                process.destroyForcibly();
            }
        }
    }

    @Test
    void jvmLauncherPreservesLocalRuntimeCompanionOnClasspath() throws Exception {
        Path lib = Files.createDirectories(tempDir.resolve("harness/lib"));
        Path cliJar = Files.writeString(lib.resolve("kompile-cli.jar"), "cli");
        Path runtimeJar = Files.writeString(lib.resolve("kompile-local-runtime.jar"), "rt");
        String parentCp = cliJar + File.pathSeparator + runtimeJar;

        CliProcessLauncher.Launcher withRuntime =
                CliProcessLauncher.jvmLauncher(cliJar, parentCp, Map.of());
        List<String> cmd = withRuntime.withArgs(List.of("--version"));
        int cpIdx = cmd.indexOf("-cp");
        assertTrue(cpIdx > 0, cmd.toString());
        assertEquals(parentCp, cmd.get(cpIdx + 1));
        assertEquals(MainCommand.class.getName(), cmd.get(cpIdx + 2));
        assertFalse(cmd.contains("-jar"), cmd.toString());

        CliProcessLauncher.Launcher remoteOnly =
                CliProcessLauncher.jvmLauncher(cliJar, parentCp, Map.of("KOMPILE_CLI_REMOTE_ONLY", "1"));
        List<String> remoteCmd = remoteOnly.withArgs(List.of("--version"));
        assertTrue(remoteCmd.contains("-jar"), remoteCmd.toString());
        assertFalse(remoteCmd.contains("-cp"), remoteCmd.toString());
    }

    @Test
    void jvmLauncherSkipsDuplicateLocalRuntimeWhenCliJarEmbedsIt() throws Exception {
        Path lib = Files.createDirectories(tempDir.resolve("full/lib"));
        Path fullCliJar = lib.resolve("kompile-cli.jar");
        try (java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(Files.newOutputStream(fullCliJar))) {
            zos.putNextEntry(new java.util.zip.ZipEntry("ai/kompile/graph/reasoning/unified/UnifiedGraph.class"));
            zos.write(new byte[]{1, 2, 3});
            zos.closeEntry();
        }
        Path runtimeJar = Files.writeString(lib.resolve("kompile-local-runtime.jar"), "rt");
        String parentCp = fullCliJar + File.pathSeparator + runtimeJar;

        assertTrue(CliProcessLauncher.hasEmbeddedLocalRuntime(fullCliJar));
        CliProcessLauncher.Launcher fullLauncher =
                CliProcessLauncher.jvmLauncher(fullCliJar, parentCp, Map.of());
        List<String> cmd = fullLauncher.withArgs(List.of("--version"));
        assertTrue(cmd.contains("-jar"), cmd.toString());
        assertFalse(cmd.contains("-cp"), cmd.toString());
    }

    @Test
    void distributionLauncherSupervisesChatRestartsInShell() throws Exception {
        Path repository = Path.of("").toAbsolutePath();
        while (repository != null && !Files.isRegularFile(repository.resolve("kompile-dist/src/main/scripts/kompile.sh"))) {
            repository = repository.getParent();
        }
        assertTrue(repository != null, "repository launcher must be available");
        Path bin = Files.createDirectories(tempDir.resolve("bin-restart"));
        Files.createDirectories(tempDir.resolve("lib"));
        Files.createFile(tempDir.resolve("lib/kompile-cli.jar"));
        Path script = Files.copy(repository.resolve("kompile-dist/src/main/scripts/kompile.sh"), bin.resolve("kompile"));
        Path targetDir = Files.createDirectories(tempDir.resolve("target dir"));
        Path mailboxRecorder = tempDir.resolve("mailbox-path.txt");
        Path replacement = Files.writeString(tempDir.resolve("replacement"),
                "#!/usr/bin/env bash\nprintf 'REPLACED cwd=%s args=%s\\n' \"$PWD\" \"$*\"\nexit 7\n");
        assertTrue(replacement.toFile().setExecutable(true));
        Path fakeJava = Files.writeString(tempDir.resolve("fake-java-restart"),
                "#!/usr/bin/env bash\n"
                        + "printf '%s' \"$KOMPILE_RESTART_SHELL_MAILBOX\" > '" + mailboxRecorder + "'\n"
                        + "printf '%s\\0%s\\0%s\\0%s\\0' '" + targetDir + "' '" + replacement + "' 'resume' '--session-id=abc' > \"$KOMPILE_RESTART_SHELL_MAILBOX\"\n"
                        + "exit 75\n");
        assertTrue(fakeJava.toFile().setExecutable(true));

        ProcessBuilder builder = new ProcessBuilder("bash", script.toString(), "chat").redirectErrorStream(true);
        builder.environment().put("HOME", tempDir.toString());
        builder.environment().put("KOMPILE_JAVA", fakeJava.toString());
        builder.environment().remove("KOMPILE_RESTART_SHELL_MAILBOX");
        builder.environment().remove("KOMPILE_TRANSCRIPT_UUID");
        Process process = builder.start();
        try {
            assertTrue(process.waitFor(10, TimeUnit.SECONDS), "shell restart supervisor must finish");
            String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(7, process.exitValue(), output);
            assertTrue(output.contains("REPLACED cwd=" + targetDir + " args=resume --session-id=abc"), output);
            Path mailbox = Path.of(Files.readString(mailboxRecorder).trim());
            assertFalse(Files.exists(mailbox), "shell supervisor must delete its mailbox on exit");
        } finally {
            process.destroyForcibly();
        }
    }

    @Test
    void distributionLauncherRecordsThenAdoptsAClassDataSharingArchive() throws Exception {
        Path repository = Path.of("").toAbsolutePath();
        while (repository != null && !Files.isRegularFile(repository.resolve("kompile-dist/src/main/scripts/kompile.sh"))) {
            repository = repository.getParent();
        }
        assertTrue(repository != null, "repository launcher must be available to this source regression test");
        Path bin = Files.createDirectories(tempDir.resolve("bin"));
        Files.createDirectories(tempDir.resolve("lib"));
        Files.createFile(tempDir.resolve("lib/kompile-cli.jar"));
        Path script = Files.copy(repository.resolve("kompile-dist/src/main/scripts/kompile.sh"), bin.resolve("kompile"));
        // Writes the archive it is asked to record, as a JVM does at exit.
        Path fakeJava = Files.writeString(tempDir.resolve("fake-java"), "#!/usr/bin/env bash\n"
                + "for a in \"$@\"; do case \"$a\" in -XX:ArchiveClassesAtExit=*) printf x > \"${a#*=}\";; esac; done\n"
                + "printf '%s\\n' \"$@\"\n");
        assertTrue(fakeJava.toFile().setExecutable(true));
        Path cache = tempDir.resolve(".kompile/cache/cds");

        String other = runLauncher(script, Map.of(), "--version");
        assertFalse(other.contains("-XX:ArchiveClassesAtExit="), "only an MCP server launch records: " + other);
        assertFalse(other.contains("-XX:SharedArchiveFile="), other);
        assertTrue(other.contains("-Xlog:disable\n-Xlog:all=warning:stderr\n"), "JVM warnings never reach stdout: " + other);

        String recording = runLauncher(script, Map.of(), "mcp-stdio", "--transcript-id", "11111111-1111-1111-1111-111111111111");
        assertTrue(recording.contains("-XX:ArchiveClassesAtExit=" + cache), recording);
        assertFalse(recording.contains("-XX:SharedArchiveFile="), recording);

        String adopted = runLauncher(script, Map.of(), "mcp-stdio", "--transcript-id", "11111111-1111-1111-1111-111111111111");
        assertTrue(adopted.contains("-XX:SharedArchiveFile=" + cache), adopted);
        assertFalse(adopted.contains("-XX:ArchiveClassesAtExit="), adopted);
        try (var entries = Files.list(cache)) {
            assertEquals(List.of(".jsa"), entries.map(p -> p.getFileName().toString())
                    .map(name -> name.substring(name.lastIndexOf('.'))).toList(),
                    "the finished recording becomes the archive and leaves nothing behind");
        }
        assertTrue(runLauncher(script, Map.of(), "--version").contains("-XX:SharedArchiveFile=" + cache),
                "every CLI launch maps the recorded archive");

        String disabled = runLauncher(script, Map.of("KOMPILE_CLI_CDS", "0"), "mcp-stdio");
        assertFalse(disabled.contains("-XX:SharedArchiveFile="), disabled);
        assertFalse(disabled.contains("-XX:ArchiveClassesAtExit="), disabled);
        assertTrue(disabled.contains("-Xlog:all=warning:stderr\n"), disabled);
    }

    private String runLauncher(Path script, Map<String, String> environment, String... args) throws Exception {
        List<String> command = new java.util.ArrayList<>(List.of("bash", script.toString()));
        command.addAll(List.of(args));
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().put("HOME", tempDir.toString());
        builder.environment().put("KOMPILE_JAVA", tempDir.resolve("fake-java").toString());
        for (String key : List.of("KOMPILE_CLI_CDS", "KOMPILE_TRANSCRIPT_UUID")) {
            builder.environment().remove(key);
        }
        builder.environment().putAll(environment);
        Process process = builder.start();
        try {
            assertTrue(process.waitFor(10, TimeUnit.SECONDS), "fake JVM launcher must terminate");
            String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(0, process.exitValue(), output);
            return output;
        } finally {
            process.destroyForcibly();
        }
    }

    @Test
    void nativeParentAcceptsOnlyNativeChildren() {
        assertTrue(CliProcessLauncher.childArtifactCompatible(true, true));
        assertFalse(CliProcessLauncher.childArtifactCompatible(true, false));
    }

    @Test
    void jvmParentRetainsNativeAndExecutableJarDevelopmentTiers() {
        assertTrue(CliProcessLauncher.childArtifactCompatible(false, true));
        assertTrue(CliProcessLauncher.childArtifactCompatible(false, false));
    }

    @Test
    void nativeParentReportsMixedArtifactAsDistributionError() {
        Path jar = Path.of("/opt/kompile/lib/kompile-model-staging.jar");

        IOException error = assertThrows(IOException.class,
                () -> CliProcessLauncher.requireCompatibleChild(
                        "kompile-model-staging", false, jar, true));

        assertTrue(error.getMessage().contains("Native Kompile execution"));
        assertTrue(error.getMessage().contains("bin/kompile-model-staging"));
        assertTrue(error.getMessage().contains("JAR fallbacks are available only"));
        assertDoesNotThrow(() -> CliProcessLauncher.requireCompatibleChild(
                "kompile-model-staging", true,
                Path.of("/opt/kompile/bin/kompile-model-staging"), true));
    }
}
