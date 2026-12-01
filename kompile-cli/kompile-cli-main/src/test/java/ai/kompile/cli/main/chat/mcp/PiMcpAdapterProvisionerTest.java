/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.mcp;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class PiMcpAdapterProvisionerTest {

    @TempDir
    Path tempDir;

    @Test
    void bootstrapsOnDemandAndReusesCacheWithoutReinstalling() throws Exception {
        withIsolatedHome(tempDir.resolve("home-cache"), () -> {
            AtomicInteger calls = new AtomicInteger();
            PiMcpAdapterProvisioner.AdapterInstaller installer = (stagingDir, packageSpec) -> {
                calls.incrementAndGet();
                assertEquals("pi-mcp-adapter@2.21.0", packageSpec);
                writeFakeAdapterPackage(stagingDir);
            };

            Path first = PiMcpAdapterProvisioner.ensureProvisioned(installer);
            assertEquals("pi-mcp-adapter", first.getFileName().toString());
            assertEquals("node_modules", first.getParent().getFileName().toString());
            assertTrue(Files.isRegularFile(first.resolve("package.json")));
            assertTrue(Files.isRegularFile(first.getParent().getParent().resolve(".complete")));
            assertEquals(1, calls.get());

            Path second = PiMcpAdapterProvisioner.ensureProvisioned(installer);
            assertEquals(first, second);
            assertEquals(1, calls.get());
        });
    }

    @Test
    void replacesLegacyCacheDirectoryMissingNodeModulesPackage() throws Exception {
        Path home = tempDir.resolve("home-legacy");
        withIsolatedHome(home, () -> {
            // Seed a legacy classpath-extracted cache directory (package.json at root, no node_modules/pi-mcp-adapter).
            Path versionDir = home.resolve(".kompile/cache/pi-mcp-adapter").resolve(PiMcpAdapterProvisioner.ADAPTER_VERSION);
            AtomicInteger calls = new AtomicInteger();
            Path first = PiMcpAdapterProvisioner.ensureProvisioned((stagingDir, spec) -> {
                calls.incrementAndGet();
                writeFakeAdapterPackage(stagingDir);
            });
            Path cacheRoot = first.getParent().getParent();
            // Simulate legacy layout at cacheRoot
            Files.delete(first.resolve("package.json"));
            Files.writeString(cacheRoot.resolve("package.json"), "{\"name\":\"pi-mcp-adapter\"}");
            Files.writeString(cacheRoot.resolve(".complete"), "2.21.0\n");

            Path refreshed = PiMcpAdapterProvisioner.ensureProvisioned((stagingDir, spec) -> {
                calls.incrementAndGet();
                writeFakeAdapterPackage(stagingDir);
            });
            assertEquals(2, calls.get(), "legacy cache without node_modules/pi-mcp-adapter must re-bootstrap");
            assertTrue(Files.isRegularFile(refreshed.resolve("package.json")));
            assertTrue(versionDir.toAbsolutePath().normalize().equals(cacheRoot.getParent().toAbsolutePath().normalize()));
        });
    }

    @Test
    void explicitOverrideBypassesBootstrapAndRejectsMissingPath() throws Exception {
        Path overrideDir = Files.createDirectories(tempDir.resolve("custom-adapter"));
        withIsolatedHome(tempDir.resolve("home-override"), () -> {
            String previous = System.getProperty("kompile.pi.adapter.path");
            try {
                System.setProperty("kompile.pi.adapter.path", overrideDir.toString());
                Path resolved = PiMcpAdapterProvisioner.ensureProvisioned((dir, spec) ->
                        fail("explicit override must not invoke bootstrap installer"));
                assertEquals(overrideDir.toAbsolutePath().normalize(), resolved);

                System.setProperty("kompile.pi.adapter.path", tempDir.resolve("does-not-exist").toString());
                IOException missing = assertThrows(IOException.class, () ->
                        PiMcpAdapterProvisioner.ensureProvisioned((dir, spec) ->
                                fail("missing override must fail without running installer")));
                assertTrue(missing.getMessage().contains("does not exist"), missing.getMessage());
            } finally {
                restoreProperty("kompile.pi.adapter.path", previous);
            }
        });
    }

    @Test
    void cleansUpStagingDirectoryWhenBootstrapFails() throws Exception {
        Path home = tempDir.resolve("home-failure");
        withIsolatedHome(home, () -> {
            IOException ex = assertThrows(IOException.class, () ->
                    PiMcpAdapterProvisioner.ensureProvisioned((stagingDir, spec) -> {
                        Files.writeString(stagingDir.resolve("partial.txt"), "incomplete");
                        throw new IOException("simulated npm offline failure");
                    }));
            assertTrue(ex.getMessage().contains("simulated npm offline failure"));

            Path versionDir = home.resolve(".kompile/cache/pi-mcp-adapter")
                    .resolve(PiMcpAdapterProvisioner.ADAPTER_VERSION);
            try (var entries = Files.list(versionDir)) {
                List<String> names = entries.map(p -> p.getFileName().toString()).toList();
                assertTrue(names.stream().noneMatch(n -> n.contains(".tmp-")),
                        "failed staging dir must be cleaned up, found: " + names);
            }
        });
    }

    @Test
    void failsClearlyWhenInstallerProducesNoPackageJson() throws Exception {
        withIsolatedHome(tempDir.resolve("home-incomplete"), () -> {
            IOException ex = assertThrows(IOException.class, () ->
                    PiMcpAdapterProvisioner.ensureProvisioned((stagingDir, spec) -> {
                        // Installer returns normally without installing pi-mcp-adapter
                    }));
            assertTrue(ex.getMessage().contains("pi-mcp-adapter/package.json"), ex.getMessage());
        });
    }

    @Test
    void buildsPlatformAppropriateNpmCommand() {
        Path staging = Path.of("/tmp/pi-staging");
        assertEquals(
                List.of("npm", "--prefix", staging.toString(), "install", "--no-save", "--omit=dev", "pi-mcp-adapter@2.21.0"),
                PiMcpAdapterProvisioner.npmCommand(staging, "pi-mcp-adapter@2.21.0", false));
        assertEquals(
                List.of("npm.cmd", "--prefix", staging.toString(), "install", "--no-save", "--omit=dev", "pi-mcp-adapter@2.21.0"),
                PiMcpAdapterProvisioner.npmCommand(staging, "pi-mcp-adapter@2.21.0", true));
    }

    @Test
    void noVendoredPiAdapterResourcesExistOnClasspath() {
        ClassLoader cl = PiMcpAdapterProvisioner.class.getClassLoader();
        assertNull(cl.getResource("pi-mcp-adapter/adapter.zip"),
                "pi-mcp-adapter/adapter.zip must not be bundled in the JAR");
        assertNull(cl.getResource("pi-mcp-adapter/package.json"),
                "pi-mcp-adapter/package.json must not be vendored in the source tree");
        assertNull(cl.getResource("pi-mcp-adapter/index.ts"),
                "pi-mcp-adapter/index.ts must not be vendored in the source tree");
    }

    private static void writeFakeAdapterPackage(Path stagingDir) throws IOException {
        Path pkg = stagingDir.resolve("node_modules").resolve(PiMcpAdapterProvisioner.ADAPTER_PACKAGE);
        Files.createDirectories(pkg);
        Files.writeString(pkg.resolve("package.json"), "{\"name\":\"pi-mcp-adapter\",\"version\":\"2.21.0\"}");
        Files.writeString(pkg.resolve("index.ts"), "export default function () {}\n");
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static void withIsolatedHome(Path home, ThrowingRunnable body) throws Exception {
        String previousHome = System.getProperty("user.home");
        String previousAdapter = System.getProperty("kompile.pi.adapter.path");
        Files.createDirectories(home);
        try {
            System.setProperty("user.home", home.toString());
            System.clearProperty("kompile.pi.adapter.path");
            body.run();
        } finally {
            restoreProperty("user.home", previousHome);
            restoreProperty("kompile.pi.adapter.path", previousAdapter);
        }
    }

    private static void restoreProperty(String key, String previous) {
        if (previous == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, previous);
        }
    }
}
