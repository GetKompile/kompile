/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.agent.spin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.*;

class SpinComponentManagerTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path temp;

    @Test
    void v2InitAddComponentsBuildLockAndInstallRelocatesAllAssets() throws Exception {
        Path runtime = createFakeJarRuntime(temp.resolve("kompile-dist"));
        Path spinDir = temp.resolve("my-product");

        int initCode = new CommandLine(new SpinCommand()).execute(
                "init", spinDir.toString(), "--project", "--delivery", "jar",
                "--display-name", "My Product", "--runtime-dir", runtime.toString());
        assertEquals(0, initCode);
        assertTrue(Files.isRegularFile(spinDir.resolve("spin.yaml")));
        assertTrue(Files.isRegularFile(spinDir.resolve("project/kompile.project.json")));

        // Add domain software, MCP server, skill, model, pipeline, target, project-component, web-panel, product-profile
        Path engineJar = temp.resolve("inputs/engine.jar");
        jar(engineJar);
        assertEquals(0, new CommandLine(new SpinCommand()).execute(
                "component", "add", spinDir.toString(),
                "--type", "software", "--id", "domain-engine", "--component", "domain-engine",
                "--version", "2.0.0", "--source", engineJar.toString()));

        // Conflicting version for same component must fail
        Path engineJar2 = temp.resolve("inputs/engine2.jar");
        jar(engineJar2);
        assertEquals(1, new CommandLine(new SpinCommand()).execute(
                "component", "add", spinDir.toString(),
                "--type", "software", "--id", "domain-engine-alt", "--component", "domain-engine",
                "--version", "3.0.0", "--source", engineJar2.toString()));

        Path mcpTool = temp.resolve("inputs/my-mcp");
        Files.writeString(mcpTool, "#!/bin/sh\nexit 0\n");
        assertEquals(0, new CommandLine(new SpinCommand()).execute(
                "component", "add", spinDir.toString(),
                "--type", "mcp", "--id", "my-tools", "--source", mcpTool.toString(),
                "--bundled", "--required", "--arg", "--stdio"));

        Path skillFile = temp.resolve("inputs/triage.md");
        Files.writeString(skillFile, "# Triage Skill\nUse tools.\n");
        assertEquals(0, new CommandLine(new SpinCommand()).execute(
                "component", "add", spinDir.toString(),
                "--type", "skill", "--id", "triage", "--source", skillFile.toString()));

        Path modelFile = temp.resolve("inputs/chat.sdz");
        Files.writeString(modelFile, "model-bytes");
        Path tokFile = temp.resolve("inputs/tokenizer.json");
        Files.writeString(tokFile, "{}");
        assertEquals(0, new CommandLine(new SpinCommand()).execute(
                "component", "add", spinDir.toString(),
                "--type", "model", "--id", "chat-model", "--source", modelFile.toString(),
                "--tokenizer", tokFile.toString(), "--default"));

        Path pipeFile = temp.resolve("inputs/pipe.json");
        Files.writeString(pipeFile, "{\"id\":\"chat-pipe\"}");
        assertEquals(0, new CommandLine(new SpinCommand()).execute(
                "component", "add", spinDir.toString(),
                "--type", "pipeline", "--id", "chat-pipe", "--source", pipeFile.toString(),
                "--model-ref", "chat-model"));

        Path targetPayload = temp.resolve("inputs/target-jars");
        jar(targetPayload.resolve("nd4j-native-1.0.jar"));
        String hostOs = System.getProperty("os.name", "linux").toLowerCase().contains("win") ? "windows"
                : System.getProperty("os.name", "linux").toLowerCase().contains("mac") ? "macos" : "linux";
        String hostArch = System.getProperty("os.arch", "x86_64").toLowerCase().contains("arm")
                || System.getProperty("os.arch", "x86_64").toLowerCase().contains("aarch") ? "aarch64" : "x86_64";
        assertEquals(0, new CommandLine(new SpinCommand()).execute(
                "component", "add", spinDir.toString(),
                "--type", "target", "--id", "host-cpu", "--os", hostOs, "--arch", hostArch,
                "--backend", "nd4j-native", "--source", targetPayload.toString()));

        Path docsDir = temp.resolve("inputs/lore");
        Files.createDirectories(docsDir);
        Files.writeString(docsDir.resolve("intro.md"), "Hello lore");
        assertEquals(0, new CommandLine(new SpinCommand()).execute(
                "component", "add", spinDir.toString(),
                "--type", "project-component", "--id", "lore-docs", "--component-type", "MARKDOWN",
                "--source", docsDir.toString()));

        // Add string modules and project/.kompile/skills + mcp.dashboard to verify SpinWorkspace handling
        Path manifestPath = spinDir.resolve("project/kompile.project.json");
        ObjectNode project = (ObjectNode) JSON.readTree(manifestPath.toFile());
        project.withArray("modules").add("core-module").add("extra-module");
        Files.writeString(manifestPath, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(project) + "\n");
        Files.createDirectories(spinDir.resolve("project/.kompile/skills"));
        Files.writeString(spinDir.resolve("project/.kompile/skills/template-skill.md"), "# Template Skill\n");

        // Validate source directory against external runtime
        assertEquals(0, new CommandLine(new SpinCommand()).execute(
                "validate", spinDir.toString(), "--runtime-dir", runtime.toString()));
        assertTrue(SpinComponentManager.listSummary(spinDir).contains("domain-engine"));

        // Build deterministic archive and verify spin-lock.json is present and hashed
        Path archive1 = temp.resolve("my-product-1.kspin");
        Path archive2 = temp.resolve("my-product-2.kspin");
        var build1 = SpinArchive.build(spinDir, archive1, runtime);
        var build2 = SpinArchive.build(spinDir, archive2, runtime);
        assertEquals(build1.sha256(), build2.sha256(), "Archive with spin-lock.json must stay byte-deterministic");
        try (ZipFile zip = new ZipFile(archive1.toFile())) {
            assertNotNull(zip.getEntry(SpinDefinition.LOCK_FILE));
            JsonNode lock = JSON.readTree(zip.getInputStream(zip.getEntry(SpinDefinition.LOCK_FILE)));
            assertEquals("my-product", lock.path("id").asText());
            assertTrue(lock.path("projectBacked").asBoolean());
            assertEquals(1, lock.path("targets").size());
            assertTrue(lock.path("targets").get(0).path("bundledPayload").asBoolean());
        }

        // Install and verify components[].path relocation, modules List<String> preservation, and template skills
        Path home = temp.resolve("installed-home");
        var installed = SpinInstallation.install(archive1, home);
        Path workspace = installed.workspace();
        JsonNode installedManifest = JSON.readTree(workspace.resolve("kompile.project.json").toFile());
        assertEquals(2, installedManifest.path("modules").size());
        assertEquals("core-module", installedManifest.path("modules").get(0).asText());
        String compPath = installedManifest.path("components").get(0).path("path").asText();
        assertTrue(compPath.startsWith("data/models/spin-assets/"), "Project component path must be relocated: " + compPath);
        assertTrue(Files.isDirectory(workspace.resolve(compPath)));
        assertTrue(Files.isRegularFile(workspace.resolve(compPath).resolve("intro.md")));
        assertTrue(Files.isRegularFile(workspace.resolve(".kompile/skills/template-skill.md")));
        assertTrue(Files.isRegularFile(workspace.resolve(".kompile/skills/triage/SKILL.md")));

        // Verify SpinLauncher exports target closure + isolation env vars
        var current = SpinInstallation.current(home);
        var prepared = SpinWorkspace.prepare(current.definition(), home);
        var resolved = SpinLauncher.resolveKompile(current, Map.of());
        var env = SpinLauncher.runtimeEnvironment(current.definition(), prepared, resolved, Map.of());
        assertEquals("true", env.get("KOMPILE_SPIN_ISOLATED"));
        assertEquals("host-cpu", env.get("KOMPILE_SPIN_TARGET"));
        assertEquals("nd4j-native", env.get("KOMPILE_SPIN_TARGET_BACKEND"));
        assertNotNull(env.get("KOMPILE_SPIN_TARGET_DIR"));
        assertTrue(Files.isDirectory(Path.of(env.get("KOMPILE_SPIN_TARGET_DIR"))));

        // Remove component works cleanly
        assertEquals(0, new CommandLine(new SpinCommand()).execute(
                "component", "remove", spinDir.toString(), "--type", "software", "--id", "domain-engine"));
        assertFalse(SpinComponentManager.listSummary(spinDir).contains("domain-engine"));
    }

    @Test
    void entrypointForwardsProjectCrawlServerAndBlocksSpinRecursion() throws Exception {
        Path runtime = createFakeJarRuntime(temp.resolve("dist2"));
        Path spinDir = temp.resolve("prod-spin");
        assertEquals(0, new CommandLine(new SpinCommand()).execute(
                "init", spinDir.toString(), "--project", "--delivery", "jar", "--runtime-dir", runtime.toString()));
        Path ep = temp.resolve("ep-script");
        Files.writeString(ep, "#!/bin/sh\nexit 0\n");
        ep.toFile().setExecutable(true, false);
        assertEquals(0, new CommandLine(new SpinCommand()).execute(
                "component", "add", spinDir.toString(), "--type", "entrypoint", "--source", ep.toString()));

        SpinDefinition def = SpinDefinition.load(spinDir, runtime);
        var prepared = SpinWorkspace.prepareForInstall(def, temp.resolve("ep-home"));
        String adapter = def.project().entrypoint().toString();

        assertEquals(List.of(adapter, "project", "status"),
                SpinLauncher.commandFor(def, prepared, List.of(), List.of("project", "status")));
        assertEquals(List.of(adapter, "crawl", "--offline"),
                SpinLauncher.commandFor(def, prepared, List.of(), List.of("crawl", "--offline")));
        assertEquals(List.of(adapter, "server", "--transport", "stdio"),
                SpinLauncher.commandFor(def, prepared, List.of(), List.of("server", "--transport", "stdio")));
        assertThrows(IOException.class, () -> SpinLauncher.commandFor(def, prepared, List.of(), List.of("spin")));
    }

    private Path createFakeJarRuntime(Path dir) throws IOException {
        for (String name : SpinComponentManager.KOMPILE_RUNTIME_COMPONENTS) {
            jar(dir.resolve("lib/" + name + ".jar"));
        }
        Files.createDirectories(dir.resolve("conf"));
        Files.writeString(dir.resolve("conf/application.properties"), "server.address=127.0.0.1\n");
        Path java = dir.resolve("runtime/bin/java"
                + (System.getProperty("os.name", "").toLowerCase().contains("win") ? ".exe" : ""));
        Files.createDirectories(java.getParent());
        Files.writeString(java, "#!/bin/sh\nexit 0\n");
        java.toFile().setExecutable(true, false);
        return dir;
    }

    private static void jar(Path path) throws IOException {
        Files.createDirectories(path.getParent());
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.MAIN_CLASS, "fixture.Main");
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(path), manifest)) {
            out.putNextEntry(new JarEntry("fixture/Main.class"));
            out.write(new byte[]{(byte) 0xca, (byte) 0xfe, (byte) 0xba, (byte) 0xbe});
            out.closeEntry();
        }
    }
}
