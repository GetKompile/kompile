/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.common.web;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebTlsKeystoreManagerTest {

    @Test
    void generatesTwoTierLocalRootCaAndCompliantLeafCert(@TempDir Path tempHome) throws Exception {
        WebTlsKeystoreManager.WebTlsConfig tls = WebTlsKeystoreManager.ensureWebTlsKeystore(tempHome, false);

        assertEquals(WebTlsKeystoreManager.TlsMode.LOCAL_CA, tls.mode());
        assertFalse(tls.tailscaleTrusted());
        assertTrue(Files.isRegularFile(tls.keystorePath()));
        assertNotNull(tls.caCertPath());
        assertTrue(Files.isRegularFile(tls.caCertPath()));

        X509Certificate caCert = WebTlsKeystoreManager.readPemCertificate(tls.caCertPath());
        assertNotNull(caCert, "kompile-root-ca.crt must parse as X509Certificate");
        assertTrue(caCert.getBasicConstraints() >= 0, "Root CA must have BasicConstraints CA:TRUE");
        assertTrue(caCert.getSubjectX500Principal().getName().contains(WebTlsKeystoreManager.ROOT_CA_COMMON_NAME));

        Certificate[] chain = WebTlsKeystoreManager.readKeystoreChain(tls.keystorePath());
        assertNotNull(chain);
        assertEquals(2, chain.length, "Server keystore must carry [leaf, root-ca] chain");

        X509Certificate leaf = (X509Certificate) chain[0];
        assertEquals(-1, leaf.getBasicConstraints(), "Server leaf cert must have BasicConstraints CA:FALSE");
        leaf.verify(caCert.getPublicKey());

        long validityDays = Duration.between(leaf.getNotBefore().toInstant(), leaf.getNotAfter().toInstant()).toDays();
        assertTrue(validityDays <= 397L, "Leaf validity must be <= 397 days for Chrome/Safari, got " + validityDays);
        assertTrue(validityDays >= 360L, "Leaf validity should be ~365 days, got " + validityDays);

        List<String> eku = leaf.getExtendedKeyUsage();
        assertNotNull(eku);
        assertTrue(eku.contains("1.3.6.1.5.5.7.3.1"), "Leaf must carry serverAuth EKU");

        List<String> sans = WebTlsKeystoreManager.extractSanStrings(leaf);
        assertTrue(sans.contains("dns:localhost"), "SANs must include dns:localhost: " + sans);
        assertTrue(sans.contains("ip:127.0.0.1"), "SANs must include ip:127.0.0.1: " + sans);
        assertTrue(sans.contains("ip:0:0:0:0:0:0:0:1") || sans.contains("ip:::1"),
                "SANs must include IPv6 loopback ::1: " + sans);

        // Second call must reuse the existing keystore without regenerating it (including IPv6 ::1 normalization).
        long mtimeBefore = Files.getLastModifiedTime(tls.keystorePath()).toMillis();
        WebTlsKeystoreManager.WebTlsConfig second = WebTlsKeystoreManager.ensureWebTlsKeystore(tempHome, false);
        assertEquals(WebTlsKeystoreManager.TlsMode.LOCAL_CA, second.mode());
        assertEquals(mtimeBefore, Files.getLastModifiedTime(second.keystorePath()).toMillis(),
                "Second ensureWebTlsKeystore call should reuse the compliant keystore without regenerating");

        WebTlsKeystoreManager.TlsStatus status = WebTlsKeystoreManager.inspectStatus(tempHome, false);
        assertTrue(status.tlsConfigured());
        assertEquals(WebTlsKeystoreManager.TlsMode.LOCAL_CA, status.mode());
        assertTrue(status.caCertAvailable());
        assertFalse(status.leafNeedsUpgrade());
        assertFalse(status.caFingerprintSha256().isBlank());
        assertTrue(status.trustCommands().containsKey("fedora_rhel"));
        assertTrue(status.trustCommands().containsKey("chrome_manual"));
        assertNotNull(WebTlsKeystoreManager.createLocalWebSslContext(tempHome));
        assertEquals(18081, WebTlsKeystoreManager.defaultLoopbackHttpPort(8081));
        assertEquals(8443, WebTlsKeystoreManager.defaultCompanionHttpsPort(8081));
        assertEquals(8447, WebTlsKeystoreManager.defaultCompanionHttpsPort(8085));
        List<String> companionArgs = WebTlsKeystoreManager.buildCompanionHttpsAppArgs(tls, 8443);
        assertTrue(companionArgs.contains("--kompile.web.https-port=8443"));
        assertTrue(companionArgs.contains("--kompile.web.https-redirect-remote=false"));

        byte[] der = WebTlsKeystoreManager.buildDerCertificate(caCert);
        assertTrue(der.length > 256);
        String mobileConfig = WebTlsKeystoreManager.buildAppleMobileConfig(caCert);
        assertTrue(mobileConfig.contains("com.apple.security.root"));
        assertTrue(mobileConfig.contains("Kompile Local HTTPS Trust"));
        String linuxScript = WebTlsKeystoreManager.buildLinuxInstallScript(
                Files.readString(tls.caCertPath()), status.caFingerprintSha256());
        assertTrue(linuxScript.startsWith("#!/usr/bin/env sh"));
        assertTrue(linuxScript.contains("pkexec"));
        assertTrue(linuxScript.contains("BEGIN CERTIFICATE"));
    }

    @Test
    void upgradesLegacy825DayBareSelfSignedKeystoreAutomatically(@TempDir Path tempHome) throws Exception {
        Path certsDir = WebTlsKeystoreManager.certsDir(tempHome);
        Files.createDirectories(certsDir);
        Path legacyKeystore = certsDir.resolve(WebTlsKeystoreManager.WEB_KEYSTORE_FILENAME);

        Process p = new ProcessBuilder(
                WebTlsKeystoreManager.resolveKeytoolExecutable(),
                "-genkeypair",
                "-alias", WebTlsKeystoreManager.WEB_TLS_KEY_ALIAS,
                "-keyalg", "RSA",
                "-keysize", "2048",
                "-storetype", "PKCS12",
                "-keystore", legacyKeystore.toString(),
                "-storepass", WebTlsKeystoreManager.WEB_TLS_KEYSTORE_PASSWORD,
                "-keypass", WebTlsKeystoreManager.WEB_TLS_KEYSTORE_PASSWORD,
                "-validity", "825",
                "-dname", "CN=localhost, O=Kompile Local",
                "-ext", "SAN=dns:localhost,ip:127.0.0.1")
                .redirectErrorStream(true)
                .start();
        assertEquals(0, p.waitFor());

        WebTlsKeystoreManager.TlsStatus before = WebTlsKeystoreManager.inspectStatus(tempHome, false);
        assertEquals(WebTlsKeystoreManager.TlsMode.LEGACY_SELF_SIGNED, before.mode());
        assertTrue(before.leafNeedsUpgrade());

        WebTlsKeystoreManager.WebTlsConfig upgraded = WebTlsKeystoreManager.ensureWebTlsKeystore(tempHome, false);
        assertEquals(WebTlsKeystoreManager.TlsMode.LOCAL_CA, upgraded.mode());

        WebTlsKeystoreManager.TlsStatus after = WebTlsKeystoreManager.inspectStatus(tempHome, false);
        assertEquals(WebTlsKeystoreManager.TlsMode.LOCAL_CA, after.mode());
        assertFalse(after.leafNeedsUpgrade());
        assertTrue(after.leafValidityDays() <= 397L);
    }

    @Test
    void importsCustomPemCertAndKeyIntoManagedPkcs12(@TempDir Path tempHome) throws Exception {
        Path certPem = tempHome.resolve("custom.crt");
        Path keyPem = tempHome.resolve("custom.key");
        Process p = new ProcessBuilder(
                "openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                "-keyout", keyPem.toString(),
                "-out", certPem.toString(),
                "-days", "30",
                "-subj", "/CN=custom.example.local")
                .redirectErrorStream(true)
                .start();
        if (p.waitFor() != 0) {
            return; // skip cleanly only if openssl is absent in a minimal CI container
        }

        WebTlsKeystoreManager.WebTlsConfig custom =
                WebTlsKeystoreManager.importCustomCertificate(tempHome, certPem, keyPem);
        assertEquals(WebTlsKeystoreManager.TlsMode.CUSTOM_CERT, custom.mode());
        assertEquals("custom.example.local", custom.primaryHost());
        assertTrue(Files.isRegularFile(custom.keystorePath()));
        assertTrue(Files.size(custom.keystorePath()) > 512L);
    }
}
