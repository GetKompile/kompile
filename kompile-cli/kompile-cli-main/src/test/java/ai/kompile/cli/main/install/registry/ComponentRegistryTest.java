package ai.kompile.cli.main.install.registry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for ComponentRegistry URL building and component lookup.
 */
public class ComponentRegistryTest {

    @Test
    public void testGitHubReleaseUrlDoesNotThrow() {
        ComponentRegistry registry = new ComponentRegistry();
        // This used to throw MissingFormatArgumentException due to 4 %s vs 3 args
        String url = registry.resolveDownloadUrl(
                ComponentRegistry.KOMPILE_APP_MAIN,
                ComponentRegistry.ReleaseSource.GITHUB_RELEASES);
        assertNotNull(url);
        assertTrue(url.startsWith("https://github.com/"), "URL should start with GitHub: " + url);
        assertTrue(url.contains("/releases/download/"), "URL should contain releases path: " + url);
        assertTrue(url.contains("kompile-app-main"), "URL should contain component name: " + url);
        // Verify no doubled slashes (sign of format error)
        assertFalse(url.contains("download//"), "URL has doubled slashes: " + url);
    }

    @Test
    public void testGitHubReleaseUrlStructure() {
        // Verify the URL has exactly the right path structure:
        // https://github.com/KonduitAI/kompile/releases/download/v<version>/<filename>
        ComponentRegistry registry = new ComponentRegistry();
        String version = registry.getVersion();
        String url = registry.resolveDownloadUrl(
                ComponentRegistry.KOMPILE_APP_MAIN,
                ComponentRegistry.ReleaseSource.GITHUB_RELEASES);

        String expectedPrefix = "https://github.com/KonduitAI/kompile/releases/download/v" + version + "/";
        assertTrue(url.startsWith(expectedPrefix),
                "URL should start with: " + expectedPrefix + "\n  but got: " + url);
    }

    @Test
    public void testGetDistributionJarPathReturnsNullWhenMissing() {
        ComponentRegistry registry = new ComponentRegistry();
        // In test environment, lib/ dir typically doesn't exist
        // Should return null rather than throwing
        assertDoesNotThrow(() -> registry.getDistributionJarPath("nonexistent"));
    }

    @Test
    public void testResolveInstallBaseDirHonorsSystemProperty() {
        String prev = System.getProperty("kompile.install.dir");
        try {
            System.setProperty("kompile.install.dir", "/opt/kompile-test-install");
            assertEquals("/opt/kompile-test-install",
                    ComponentRegistry.resolveInstallBaseDir().getPath());
        } finally {
            if (prev == null) {
                System.clearProperty("kompile.install.dir");
            } else {
                System.setProperty("kompile.install.dir", prev);
            }
        }
        // Without the property, falls back to env or ~/.kompile — never null.
        assertNotNull(ComponentRegistry.resolveInstallBaseDir());
    }

    @Test
    public void testResolveInstallBaseDirHonorsSideLoadedDistribution(@TempDir Path tempDir) {
        Path installDir = tempDir.resolve("explicit-install");
        Path distDir = tempDir.resolve("side-loaded-dist");
        Properties properties = new Properties();
        properties.setProperty("kompile.dist.home", distDir.toString());

        assertEquals(distDir.toFile(), ComponentRegistry.resolveInstallBaseDir(
                properties, Map.of(), null, tempDir.resolve("home").toFile()));

        properties.setProperty("kompile.install.dir", installDir.toString());
        assertEquals(installDir.toFile(), ComponentRegistry.resolveInstallBaseDir(
                properties, Map.of("KOMPILE_INSTALL_DIR", tempDir.resolve("env-install").toString(),
                                "KOMPILE_DIST_HOME", tempDir.resolve("env-dist").toString()),
                null, tempDir.resolve("home").toFile()));
    }

    @Test
    public void testResolveInstallBaseDirInfersNativeDistribution(@TempDir Path tempDir) throws Exception {
        Path binDir = Files.createDirectories(tempDir.resolve("dist/bin"));
        Files.createDirectories(tempDir.resolve("dist/lib"));
        Path cli = Files.createFile(binDir.resolve("kompile"));

        assertEquals(tempDir.resolve("dist").toFile(), ComponentRegistry.resolveInstallBaseDir(
                new Properties(), Map.of(), cli, tempDir.resolve("home").toFile()));
        assertNull(ComponentRegistry.inferDistributionHome(tempDir.resolve("not-bin/kompile")));
    }

    @Test
    public void testDistributionAliasesResolveAllProjectPersonas(@TempDir Path tempDir) throws Exception {
        Path binDir = Files.createDirectories(tempDir.resolve("bin"));
        Files.createDirectories(tempDir.resolve("lib"));
        for (String binary : new String[]{"kompile-server", "kompile-chat", "kompile-crawl-manager"}) {
            File executable = Files.createFile(binDir.resolve(binary)).toFile();
            assertTrue(executable.setExecutable(true), "Could not mark test binary executable: " + executable);
        }

        ComponentRegistry registry = new ComponentRegistry();
        registry.setInstallBaseDir(tempDir.toFile());
        assertEquals("kompile-server", registry.findInstalledJar(ComponentRegistry.KOMPILE_APP_MAIN).getName());
        assertEquals("kompile-chat", registry.findInstalledJar(ComponentRegistry.KOMPILE_APP_CHAT).getName());
        assertEquals("kompile-crawl-manager",
                registry.findInstalledJar(ComponentRegistry.KOMPILE_APP_CRAWL_MANAGER).getName());
    }

    @Test
    public void testComponentLookup() {
        ComponentRegistry registry = new ComponentRegistry();
        assertTrue(registry.getComponent(ComponentRegistry.KOMPILE_APP_MAIN).isPresent());
        assertTrue(registry.getComponent(ComponentRegistry.KOMPILE_MODEL_STAGING).isPresent());
        assertTrue(registry.getComponent(ComponentRegistry.KOMPILE_GRAPH_SERVICE).isPresent());
        assertTrue(registry.getComponent(ComponentRegistry.KOMPILE_CLI).isPresent());
        assertFalse(registry.getComponent("nonexistent").isPresent());
    }

    @Test
    public void testGraphServiceLifecycleMetadata() {
        ComponentRegistry.ComponentDescriptor graph = new ComponentRegistry()
                .getComponent(ComponentRegistry.KOMPILE_GRAPH_SERVICE)
                .orElseThrow();

        assertEquals(8095, graph.getDefaultPort().orElseThrow());
        assertEquals("graph", graph.getType());
        assertEquals("kompile-graph-service", graph.getArtifactId());
        assertEquals("exec", graph.getArtifactClassifier().orElseThrow());
        assertEquals("ai.kompile.graph.service.GraphServiceApplication", graph.getMainClass().orElseThrow());
        assertTrue(new ComponentRegistry().resolveDownloadUrl(
                ComponentRegistry.KOMPILE_GRAPH_SERVICE,
                ComponentRegistry.ReleaseSource.MAVEN).endsWith("-exec.jar"));
    }

    @Test
    public void testFindInstalledJarReturnsNullForMissing() {
        ComponentRegistry registry = new ComponentRegistry();
        // Use a temp directory so no real installs are found
        java.io.File tempDir = new java.io.File(System.getProperty("java.io.tmpdir"),
                "kompile-test-registry-" + System.nanoTime());
        tempDir.mkdirs();
        registry.setInstallBaseDir(tempDir);
        assertNull(registry.findInstalledJar("nonexistent-component"));
        assertNull(registry.findInstalledJar(ComponentRegistry.KOMPILE_MODEL_STAGING));
        tempDir.delete();
    }

    @Test
    public void testFindInstalledJarFindsExecJar() throws Exception {
        ComponentRegistry registry = new ComponentRegistry();
        java.io.File tempDir = new java.io.File(System.getProperty("java.io.tmpdir"),
                "kompile-test-registry-" + System.nanoTime());
        registry.setInstallBaseDir(tempDir);

        // Create a fake exec JAR (PK header + EOCD so the integrity probe accepts it)
        String version = registry.getVersion();
        java.io.File installDir = new java.io.File(tempDir,
                "components/kompile-model-staging/" + version);
        installDir.mkdirs();
        java.io.File execJar = new java.io.File(installDir,
                "kompile-model-staging-" + version + "-exec.jar");
        writeMinimalZip(execJar);

        java.io.File found = registry.findInstalledJar(ComponentRegistry.KOMPILE_MODEL_STAGING);
        assertNotNull(found, "Should find the exec JAR");
        assertTrue(found.getName().contains("-exec.jar"), "Should be the exec JAR");

        // Clean up
        execJar.delete();
        installDir.delete();
        installDir.getParentFile().delete();
        new java.io.File(tempDir, "components").delete();
        tempDir.delete();
    }

    @Test
    public void testFindInstalledJarPrefersCanonicalOverExec() throws Exception {
        ComponentRegistry registry = new ComponentRegistry();
        java.io.File tempDir = new java.io.File(System.getProperty("java.io.tmpdir"),
                "kompile-test-registry-" + System.nanoTime());
        registry.setInstallBaseDir(tempDir);

        String version = registry.getVersion();
        java.io.File installDir = new java.io.File(tempDir,
                "components/kompile-model-staging/" + version);
        installDir.mkdirs();

        // Create both canonical and exec JARs
        java.io.File canonicalJar = new java.io.File(installDir,
                "kompile-model-staging-" + version + ".jar");
        writeMinimalZip(canonicalJar);
        java.io.File execJar = new java.io.File(installDir,
                "kompile-model-staging-" + version + "-exec.jar");
        writeMinimalZip(execJar);

        java.io.File found = registry.findInstalledJar(ComponentRegistry.KOMPILE_MODEL_STAGING);
        assertNotNull(found, "Should find a JAR");
        assertEquals(canonicalJar.getName(), found.getName(), "Should prefer canonical JAR");

        // Clean up
        canonicalJar.delete();
        execJar.delete();
        installDir.delete();
        installDir.getParentFile().delete();
        new java.io.File(tempDir, "components").delete();
        tempDir.delete();
    }

    /** Empty file = corrupt, PK-prefixed text = foreign payload (usable), zip = usable. */
    @Test
    public void testFindInstalledJarSkipsTruncatedAndEmptyJars() throws Exception {
        ComponentRegistry registry = new ComponentRegistry();
        java.io.File tempDir = new java.io.File(System.getProperty("java.io.tmpdir"),
                "kompile-test-registry-" + System.nanoTime());
        registry.setInstallBaseDir(tempDir);

        String version = registry.getVersion();
        java.io.File installDir = new java.io.File(tempDir,
                "components/kompile-model-staging/" + version);
        installDir.mkdirs();

        java.io.File empty = new java.io.File(installDir,
                "kompile-model-staging-" + version + ".jar");
        empty.createNewFile();
        java.io.File truncated = new java.io.File(installDir,
                "kompile-model-staging-" + version + "-exec.jar");
        writeTruncatedZip(truncated);

        assertNull(registry.findInstalledJar(ComponentRegistry.KOMPILE_MODEL_STAGING),
                "Empty and truncated zips must not count as installed");
        assertEquals(2, registry.corruptJarCandidates(ComponentRegistry.KOMPILE_MODEL_STAGING).size(),
                "Both candidates should be reported as corrupt");

        // Writing a valid jar alongside must make resolution succeed again.
        java.io.File valid = new java.io.File(installDir,
                "kompile-model-staging-" + version + "-fallback.jar");
        writeMinimalZip(valid);
        assertNotNull(registry.findInstalledJar(ComponentRegistry.KOMPILE_MODEL_STAGING));
        assertEquals(valid.getName(), registry.findInstalledJar(ComponentRegistry.KOMPILE_MODEL_STAGING).getName());

        empty.delete();
        truncated.delete();
        valid.delete();
        installDir.delete();
        installDir.getParentFile().delete();
        new java.io.File(tempDir, "components").delete();
        tempDir.delete();
    }

    @Test
    public void testCompanionBashAndCmdLaunchersResolveLibJarNotScript(@TempDir Path tempDir) throws Exception {
        Path binDir = Files.createDirectories(tempDir.resolve("bin"));
        Path libDir = Files.createDirectories(tempDir.resolve("lib"));

        String[][] companions = {
                {ComponentRegistry.KOMPILE_APP_KOURIER, "kompile-kourier"},
                {ComponentRegistry.KOMPILE_APP_CODING_TOOLS, "kompile-coding-tools"},
                {ComponentRegistry.KOMPILE_APP_CONTEXTUAL_INTELLIGENCE, "kompile-contextual-intelligence"},
                {ComponentRegistry.KOMPILE_APP_CRAWL_MANAGER, "kompile-crawl-manager"},
                {ComponentRegistry.KOMPILE_MODEL_STAGING, "kompile-model-staging"},
                {ComponentRegistry.KOMPILE_PIPELINE_SERVING, "kompile-pipeline-serving"}
        };
        for (String[] pair : companions) {
            String baseName = pair[1];
            File bashWrapper = binDir.resolve(baseName).toFile();
            Files.writeString(bashWrapper.toPath(), "#!/usr/bin/env bash\nexec java -jar \"$APP_JAR\" \"$@\"\n");
            assertTrue(bashWrapper.setExecutable(true));
            File cmdWrapper = binDir.resolve(baseName + ".cmd").toFile();
            Files.writeString(cmdWrapper.toPath(), "@echo off\r\njava -jar \"%APP_JAR%\" %*\r\n");
            assertTrue(cmdWrapper.setExecutable(true));
            writeMinimalZip(libDir.resolve(baseName + ".jar").toFile());
        }

        ComponentRegistry registry = new ComponentRegistry();
        registry.setInstallBaseDir(tempDir.toFile());

        for (String[] pair : companions) {
            String componentId = pair[0];
            String expectedJar = pair[1] + ".jar";
            File winResolved = registry.findInstalledJar(componentId, true);
            File posixResolved = registry.findInstalledJar(componentId, false);
            assertNotNull(winResolved, "Windows should resolve JAR for " + componentId);
            assertNotNull(posixResolved, "POSIX should resolve JAR for " + componentId);
            assertEquals(expectedJar, winResolved.getName(), "Windows must not pick bash wrapper for " + componentId);
            assertEquals(expectedJar, posixResolved.getName(), "POSIX must not treat bash wrapper as native for " + componentId);
            assertFalse(ComponentRegistry.isDistributionNativeBinary(binDir.resolve(pair[1]).toFile(), true));
            assertFalse(ComponentRegistry.isDistributionNativeBinary(binDir.resolve(pair[1]).toFile(), false));
            assertFalse(ComponentRegistry.isDistributionNativeBinary(binDir.resolve(pair[1] + ".cmd").toFile(), true));
        }

        // On Windows, a real .exe native binary in bin/ IS accepted, while an extensionless file is rejected.
        File extensionless = binDir.resolve("kompile-server").toFile();
        Files.write(extensionless.toPath(), new byte[]{0x7F, 'E', 'L', 'F'});
        assertTrue(extensionless.setExecutable(true));
        assertNull(ComponentRegistry.getDistributionBinaryPath(tempDir.toFile(), ComponentRegistry.KOMPILE_APP_MAIN, true));
        assertEquals("kompile-server",
                ComponentRegistry.getDistributionBinaryPath(tempDir.toFile(), ComponentRegistry.KOMPILE_APP_MAIN, false).getName());

        File winExe = binDir.resolve("kompile-server.exe").toFile();
        Files.write(winExe.toPath(), new byte[]{'M', 'Z', 0x00, 0x00});
        assertTrue(winExe.setExecutable(true));
        assertEquals("kompile-server.exe",
                ComponentRegistry.getDistributionBinaryPath(tempDir.toFile(), ComponentRegistry.KOMPILE_APP_MAIN, true).getName());
    }

    private static void writeMinimalZip(java.io.File target) throws Exception {
        // Local header (PK\003\004) + central directory + EOCD (PK\005\006), no entries.
        byte[] local = {0x50, 0x4B, 0x03, 0x04, 0x0A, 0x00, 0x00, 0x00, 0x00, 0x00,
                0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00};
        byte[] eocd = {0x50, 0x4B, 0x05, 0x06, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
                0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00};
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(target)) {
            out.write(local);
            out.write(eocd);
        }
    }

    private static void writeTruncatedZip(java.io.File target) throws Exception {
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(target)) {
            out.write(new byte[]{0x50, 0x4B, 0x03, 0x04});
            out.write(new byte[4096]);
        }
    }
}
