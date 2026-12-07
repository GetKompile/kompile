/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.agent.spin;

import ai.kompile.utils.HashUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.*;

class SpinLifecycleAndDistributionTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void verticalHarnessPacksMaterializeAndGenerateDeterministicCycloneDxSbom(@TempDir Path temp) throws Exception {
        Path spinDir = temp.resolve("vertical-spin");
        assertEquals(0, new CommandLine(new SpinCommand()).execute(
                "init", spinDir.toString(), "--id", "acme-ops", "--version", "1.0.0", "--display-name", "Acme Ops"));

        // Add vertical harness components: extra role, hook, workflow, enforcer, permissions, knowledge-pack
        Path roleFile = temp.resolve("triage.md");
        Files.writeString(roleFile, "---\nname: triage\ntools: read\n---\nTriage agent role.\n");
        Path hookFile = temp.resolve("pre-check.sh");
        Files.writeString(hookFile, "#!/usr/bin/env sh\necho ok\n");
        Path workflowFile = temp.resolve("audit.py");
        Files.writeString(workflowFile, "print('audit')\n");
        Path enforcerFile = temp.resolve("enforcer-config.json");
        Files.writeString(enforcerFile, "{\"mode\":\"strict\"}\n");
        Path permsFile = temp.resolve("permissions.json");
        Files.writeString(permsFile, "{\"allow\":[\"read\"]}\n");
        Path kbDir = temp.resolve("runbooks");
        Files.createDirectories(kbDir);
        Files.writeString(kbDir.resolve("incident-response.md"), "# Runbook\nCheck logs first.\n");

        assertTrue(SpinComponentManager.add(spinDir, req("role", "triage", roleFile)).contains("roles/triage.md"));
        assertTrue(SpinComponentManager.add(spinDir, req("hook", "pre-check", hookFile)).contains("hooks/pre-check.sh"));
        assertTrue(SpinComponentManager.add(spinDir, req("workflow", "audit", workflowFile)).contains("workflows/audit.py"));
        assertTrue(SpinComponentManager.add(spinDir, req("enforcer", null, enforcerFile)).contains("enforcer/enforcer-config.json"));
        assertTrue(SpinComponentManager.add(spinDir, req("permissions", null, permsFile)).contains("enforcer/permissions.json"));
        assertTrue(SpinComponentManager.add(spinDir, req("knowledge-pack", "runbooks", kbDir)).contains("knowledge/runbooks"));

        String summary = SpinComponentManager.listSummary(spinDir);
        assertTrue(summary.contains("Roles (1):"));
        assertTrue(summary.contains("Hooks (1):"));
        assertTrue(summary.contains("Workflows (1):"));
        assertTrue(summary.contains("Enforcer (2):"));
        assertTrue(summary.contains("Knowledge packs (1):"));

        // Build twice and assert byte-for-byte determinism including CycloneDX 1.5 SBOM
        Path archive1 = temp.resolve("acme-1.kspin");
        Path archive2 = temp.resolve("acme-2.kspin");
        SpinArchive.BuildResult r1 = SpinArchive.build(spinDir, archive1, null);
        SpinArchive.BuildResult r2 = SpinArchive.build(spinDir, archive2, null);
        assertEquals(r1.sha256(), r2.sha256(), "Spin archives with SBOM must be byte-for-byte deterministic");

        try (ZipFile zip = new ZipFile(archive1.toFile())) {
            var sbomEntry = zip.getEntry(SpinDefinition.SBOM_FILE);
            assertNotNull(sbomEntry, "spin-sbom.cdx.json must be packaged in .kspin");
            JsonNode sbom = JSON.readTree(zip.getInputStream(sbomEntry));
            assertEquals("CycloneDX", sbom.path("bomFormat").asText());
            assertEquals("1.5", sbom.path("specVersion").asText());
            assertEquals("acme-ops", sbom.path("metadata").path("component").path("name").asText());
            assertEquals("1.0.0", sbom.path("metadata").path("component").path("version").asText());
        }

        // Install and verify workspace materialization of all harness packs
        Path home = temp.resolve("home");
        SpinInstallation.Installed installed = SpinInstallation.install(archive1, home);
        Path ws = installed.workspace();
        assertTrue(Files.isRegularFile(ws.resolve(".kompile/roles/triage.md")));
        assertTrue(Files.isRegularFile(ws.resolve(".kompile/hooks/pre-check.sh")));
        assertTrue(Files.isRegularFile(ws.resolve(".kompile/workflows/audit.py")));
        assertTrue(Files.isRegularFile(ws.resolve(".kompile/enforcer-config.json")));
        assertTrue(Files.isRegularFile(ws.resolve(".kompile/permissions.json")));
        Path kbMeta = ws.resolve(".kompile/spin.json");
        JsonNode spinMeta = JSON.readTree(kbMeta.toFile());
        assertEquals(1, spinMeta.path("knowledgePacks").size());
        Path packDir = ws.resolve(spinMeta.path("knowledgePacks").get(0).asText());
        assertTrue(Files.isRegularFile(packDir.resolve("incident-response.md")));
    }

    @Test
    void upgradeRollbackListQualifySupportBundleAndUninstallLifecycle(@TempDir Path temp) throws Exception {
        // Build v1 and v2
        Path srcV1 = temp.resolve("src-v1");
        assertEquals(0, new CommandLine(new SpinCommand()).execute(
                "init", srcV1.toString(), "--id", "ops-bot", "--version", "1.0.0", "--display-name", "Ops Bot"));
        Path kspinV1 = temp.resolve("ops-bot-1.0.0.kspin");
        SpinArchive.BuildResult b1 = SpinArchive.build(srcV1, kspinV1, null);

        Path srcV2 = temp.resolve("src-v2");
        assertEquals(0, new CommandLine(new SpinCommand()).execute(
                "init", srcV2.toString(), "--id", "ops-bot", "--version", "2.0.0", "--display-name", "Ops Bot"));
        Path kspinV2 = temp.resolve("ops-bot-2.0.0.kspin");
        SpinArchive.BuildResult b2 = SpinArchive.build(srcV2, kspinV2, null);

        Path baseDir = temp.resolve("user-home");
        Path home = baseDir.resolve(".ops-bot");

        // Install v1
        SpinInstallation.Installed inst1 = SpinInstallation.install(kspinV1, home);
        Files.writeString(inst1.workspace().resolve("user-notes.txt"), "keep my notes across upgrades");

        // Upgrade with bad sha256 fails closed
        assertThrows(Exception.class, () -> SpinLifecycleOps.upgrade(
                kspinV2.toUri().toString(), home, null, null, "0".repeat(64)));
        assertEquals("1.0.0", SpinInstallation.current(home).definition().version());

        // Upgrade via file:// URL with valid sha256 succeeds and records previous pointer
        SpinLifecycleOps.UpgradeResult upgraded = SpinLifecycleOps.upgrade(
                kspinV2.toUri().toString(), home, null, null, b2.sha256());
        assertEquals(inst1.releaseId(), upgraded.previousReleaseId());
        assertEquals("2.0.0", upgraded.installed().definition().version());

        // List releases & installed homes
        List<SpinInstallation.ReleaseInfo> releases = SpinInstallation.listReleases(home);
        assertEquals(2, releases.size());
        assertTrue(releases.stream().anyMatch(r -> r.version().equals("2.0.0") && r.active() && !r.previous()));
        assertTrue(releases.stream().anyMatch(r -> r.version().equals("1.0.0") && !r.active() && r.previous()));

        List<SpinInstallation.InstalledSpinSummary> discovered = SpinInstallation.listInstalledHomes(baseDir);
        assertEquals(1, discovered.size());
        assertEquals("ops-bot", discovered.get(0).spinId());
        assertEquals("2.0.0", discovered.get(0).version());

        // Qualify writes receipt without mutating release checksums
        SpinLifecycleOps.QualificationResult qual = SpinLifecycleOps.qualify(home);
        assertTrue(qual.passed());
        assertTrue(Files.isRegularFile(qual.receiptPath()));
        JsonNode receipt = JSON.readTree(qual.receiptPath().toFile());
        assertEquals("PASSED", receipt.path("status").asText());
        assertEquals(64, receipt.path("receiptSha256").asText().length());
        SpinArchive.verifyDirectory(SpinInstallation.current(home).release());

        // Support bundle redacts secrets and private keys from logs
        Path logDir = Files.createDirectories(home.resolve("logs"));
        Files.writeString(logDir.resolve("runtime.log"),
                "Authorization: Bearer topsecret-bearer-token\n"
                + "API_KEY=sk-1234567890abcdefghijklmnop\n"
                + "-----BEGIN PRIVATE KEY-----\nSUPERSECRETKEYDATA\n-----END PRIVATE KEY-----\n"
                + "normal diagnostic line\n");
        Path bundleZip = temp.resolve("support.zip");
        SpinLifecycleOps.SupportBundleResult bundle = SpinLifecycleOps.supportBundle(home, bundleZip);
        assertTrue(Files.isRegularFile(bundle.archivePath()));
        try (ZipFile zip = new ZipFile(bundleZip.toFile())) {
            assertNotNull(zip.getEntry("summary.txt"));
            assertNotNull(zip.getEntry("release/spin-sbom.cdx.json"));
            var logEntry = zip.getEntry("logs/runtime.log");
            assertNotNull(logEntry);
            String redactedLog = new String(zip.getInputStream(logEntry).readAllBytes(), StandardCharsets.UTF_8);
            assertFalse(redactedLog.contains("topsecret-bearer-token"));
            assertFalse(redactedLog.contains("sk-1234567890abcdefghijklmnop"));
            assertFalse(redactedLog.contains("SUPERSECRETKEYDATA"));
            assertTrue(redactedLog.contains("[REDACTED]"));
            assertTrue(redactedLog.contains("[REDACTED-PRIVATE-KEY]"));
            assertTrue(redactedLog.contains("normal diagnostic line"));
        }

        // Rollback atomically returns to v1
        SpinInstallation.Current rolled = SpinInstallation.rollback(home, null);
        assertEquals("1.0.0", rolled.definition().version());
        assertEquals(inst1.releaseId(), rolled.releaseId());
        assertEquals("keep my notes across upgrades",
                Files.readString(rolled.workspace().resolve("user-notes.txt")));

        // Uninstall preserves workspace by default
        SpinInstallation.UninstallResult soft = SpinInstallation.uninstall(home, false);
        assertTrue(soft.workspacePreserved());
        assertFalse(Files.exists(home.resolve("components")));
        assertFalse(Files.exists(home.resolve("bin")));
        assertTrue(Files.isRegularFile(home.resolve("workspace/user-notes.txt")));

        // Uninstall with purgeWorkspace removes everything
        SpinInstallation.UninstallResult hard = SpinInstallation.uninstall(home, true);
        assertTrue(hard.workspacePurged());
        assertFalse(Files.exists(home));
    }

    @Test
    void selfExtractingInstallersAndPinnedAssetProvisionerWorkEndToEnd(@TempDir Path temp) throws Exception {
        Path spinDir = temp.resolve("dist-spin");
        assertEquals(0, new CommandLine(new SpinCommand()).execute(
                "init", spinDir.toString(), "--id", "field-agent", "--version", "1.2.3"));

        Path privKey = temp.resolve("pub-private.pem");
        Path pubKey = temp.resolve("pub-public.pem");
        SpinSignature.generateKeyPair(privKey, pubKey, false);

        Path kspin = temp.resolve("field-agent-1.2.3.kspin");
        SpinArchive.BuildResult built = SpinArchive.build(spinDir, kspin, null);
        SpinSignature.Signed signed = SpinSignature.sign(kspin, privKey, SpinSignature.defaultSignaturePath(kspin));

        // Build both .sh and .ps1 installers with embedded signature + trusted key
        Path shInstaller = temp.resolve("field-agent-installer.sh");
        SpinInstallerBuilder.BuiltInstaller builtSh = SpinInstallerBuilder.build(
                kspin, shInstaller, "sh", signed.signatureFile(), pubKey);
        assertEquals("sh", builtSh.format());
        assertTrue(builtSh.embeddedSignature());
        assertEquals(built.sha256(), builtSh.archiveSha256());

        Path ps1Installer = temp.resolve("field-agent-installer.ps1");
        SpinInstallerBuilder.BuiltInstaller builtPs1 = SpinInstallerBuilder.build(
                kspin, ps1Installer, "ps1", signed.signatureFile(), pubKey);
        assertEquals("ps1", builtPs1.format());
        assertTrue(builtPs1.embeddedSignature());
        String ps1Text = Files.readString(ps1Installer);
        assertTrue(ps1Text.contains("__KSPIN_ARCHIVE_BELOW__"));
        assertTrue(ps1Text.contains(built.sha256()));

        // Verify POSIX installer syntax and execute --verify-only on Unix hosts
        if (!System.getProperty("os.name", "").toLowerCase().contains("win")) {
            Process syntax = new ProcessBuilder("sh", "-n", shInstaller.toString()).start();
            assertEquals(0, syntax.waitFor(), "Generated .sh installer must pass sh -n");
            Process verify = new ProcessBuilder("sh", shInstaller.toString(), "--verify-only").start();
            String output = new String(verify.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(0, verify.waitFor(), "Installer --verify-only must extract and verify SHA-256");
            assertTrue(output.contains("Verified archive SHA-256: " + built.sha256()));
        }

        // Test SpinProvisioner with pinned file:// asset
        Path home = temp.resolve("provision-home");
        SpinInstallation.Installed installed = SpinInstallation.install(kspin, home, signed.signatureFile(), pubKey);
        Path remotePayload = temp.resolve("large-model.bin");
        Files.writeString(remotePayload, "pinned-model-weights-v1");
        String payloadSha = HashUtils.sha256Hex(remotePayload);

        Path manifest = temp.resolve("provision-manifest.json");
        Files.writeString(manifest, """
                {
                  "schemaVersion": 1,
                  "assets": [
                    {
                      "id": "demo-weights",
                      "url": "%s",
                      "sha256": "%s",
                      "targetPath": "models/demo-weights.bin"
                    }
                  ]
                }
                """.formatted(remotePayload.toUri(), payloadSha));

        SpinProvisioner.ProvisionResult first = SpinProvisioner.provision(home, manifest);
        assertEquals(1, first.assets().size());
        assertEquals("downloaded", first.assets().get(0).status());
        assertTrue(Files.isRegularFile(first.assetsRoot().resolve("models/demo-weights.bin")));
        assertTrue(Files.isRegularFile(first.receiptPath()));

        // Re-running uses cached verified asset
        SpinProvisioner.ProvisionResult second = SpinProvisioner.provision(home, manifest);
        assertEquals("cached", second.assets().get(0).status());

        // Signed release itself was never touched
        SpinArchive.verifyDirectory(installed.release());

        // Tampered hash fails closed
        Path badManifest = temp.resolve("bad-provision.json");
        Files.writeString(badManifest, Files.readString(manifest).replace(payloadSha, "f".repeat(64)));
        assertThrows(Exception.class, () -> SpinProvisioner.provision(home, badManifest));
    }

    private static SpinComponentManager.AddRequest req(String type, String id, Path source) {
        return new SpinComponentManager.AddRequest(
                type, id, null, null, source, null, null, null, false,
                null, null, null, false, false, null, null, null, null,
                null, null, null, null, null, null, null, false);
    }
}
