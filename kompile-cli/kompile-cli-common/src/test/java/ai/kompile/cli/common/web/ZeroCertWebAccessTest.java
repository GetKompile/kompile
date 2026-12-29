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

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ZeroCertWebAccessTest {

    @Test
    void browserOriginPolicyCollectsPeersMergesJsonAndFormatsManualCommands(@TempDir Path tempHome) throws Exception {
        Path syncPeersDir = tempHome.resolve("sync").resolve("peers");
        Files.createDirectories(syncPeersDir);
        Files.writeString(syncPeersDir.resolve("thinkstationpgx-05fc.json"), """
                {"name": "thinkstationpgx-05fc", "address": "tls://192.168.1.174:7337", "remoteHostname": "thinkstationpgx-05fc"}
                """, StandardCharsets.UTF_8);
        Files.writeString(syncPeersDir.resolve("bazzite.json"), """
                {"name": "bazzite", "address": "tls://192.168.1.204:7337"}
                """, StandardCharsets.UTF_8);

        assertEquals("192.168.1.174", BrowserOriginPolicyManager.resolveRegisteredPeerHost(tempHome, "thinkstationpgx-05fc"));
        assertEquals("192.168.1.204", BrowserOriginPolicyManager.resolveRegisteredPeerHost(tempHome, "bazzite"));

        List<String> origins = BrowserOriginPolicyManager.collectOrigins(
                tempHome,
                List.of("192.168.1.194", "http://192.168.1.50:9090"),
                8081,
                true);
        assertTrue(origins.contains("http://192.168.1.194:8081"), "origins=" + origins);
        assertTrue(origins.contains("http://192.168.1.50:9090"), "origins=" + origins);
        assertTrue(origins.contains("http://192.168.1.174:8081"), "origins=" + origins);
        assertTrue(origins.contains("http://192.168.1.204:8081"), "origins=" + origins);

        String merged = BrowserOriginPolicyManager.buildPolicyJson(
                List.of("http://192.168.1.194:8081", "http://192.168.1.174:8081"),
                "{\"OverrideSecurityRestrictionsOnInsecureOrigin\":[\"http://10.0.0.5:8081\"]}");
        assertTrue(merged.contains("http://10.0.0.5:8081"));
        assertTrue(merged.contains("http://192.168.1.194:8081"));
        assertTrue(merged.contains("http://192.168.1.174:8081"));

        BrowserOriginPolicyManager.PolicyResult dryRun =
                BrowserOriginPolicyManager.installPolicy(tempHome, List.of("http://192.168.1.194:8081"), true, false);
        assertFalse(dryRun.appliedLocally());
        assertTrue(dryRun.manualCommands().containsKey("Chrome Flags (any OS)"));
        assertTrue(dryRun.manualCommands().containsKey("Windows (Admin PowerShell)"));
    }

    @Test
    void loopbackWebProxyForwardsHttpRequestsAndRewritesHostHeader() throws Exception {
        HttpServer upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String[] seenHost = new String[1];
        upstream.createContext("/ping", ex -> {
            seenHost[0] = ex.getRequestHeaders().getFirst("Host");
            byte[] body = "pong-from-lan".getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "text/plain");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        upstream.start();
        int upPort = upstream.getAddress().getPort();

        try (LoopbackWebProxy proxy = new LoopbackWebProxy("127.0.0.1", upPort, LoopbackWebProxy.UpstreamScheme.AUTO, 0)) {
            proxy.start();
            assertFalse(proxy.isUpstreamTls());
            HttpClient client = HttpClient.newHttpClient();
            HttpResponse<String> resp = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + proxy.localPort() + "/ping")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, resp.statusCode());
            assertEquals("pong-from-lan", resp.body());
            assertEquals("127.0.0.1:" + upPort, seenHost[0]);
        } finally {
            upstream.stop(0);
        }

        assertEquals("thinkstationpgx-05fc", LoopbackWebProxy.toLocalhostLabel("thinkstationpgx-05fc.tail883e56.ts.net"));
        assertEquals("192-168-1-174", LoopbackWebProxy.toLocalhostLabel("192.168.1.174"));
    }

    @Test
    void acmeDns01CompletesFullRfc8555OrderAgainstMockServer(@TempDir Path tempHome) throws Exception {
        // Generate a real test leaf certificate for the mock ACME server to issue back.
        WebTlsKeystoreManager.WebTlsConfig sample = WebTlsKeystoreManager.ensureWebTlsKeystore(tempHome.resolve("ca-fixture"), false);
        KeyStore fixtureKs = KeyStore.getInstance("PKCS12");
        try (var in = Files.newInputStream(sample.keystorePath())) {
            fixtureKs.load(in, sample.password().toCharArray());
        }
        X509Certificate issuedLeaf = (X509Certificate) fixtureKs.getCertificate(sample.alias());
        String issuedPem = "-----BEGIN CERTIFICATE-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                        .encodeToString(issuedLeaf.getEncoded())
                + "\n-----END CERTIFICATE-----\n";

        AtomicInteger nonceSeq = new AtomicInteger(1);
        HttpServer mockAcme = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = mockAcme.getAddress().getPort();
        String base = "http://127.0.0.1:" + port;

        mockAcme.createContext("/directory", ex -> {
            String json = "{\"newNonce\":\"" + base + "/nonce\","
                    + "\"newAccount\":\"" + base + "/acct\","
                    + "\"newOrder\":\"" + base + "/order\"}";
            byte[] b = json.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        mockAcme.createContext("/nonce", ex -> {
            ex.getResponseHeaders().set("Replay-Nonce", "nonce-" + nonceSeq.getAndIncrement());
            ex.sendResponseHeaders(204, -1);
            ex.close();
        });
        mockAcme.createContext("/acct", ex -> {
            ex.getRequestBody().readAllBytes();
            ex.getResponseHeaders().set("Replay-Nonce", "nonce-" + nonceSeq.getAndIncrement());
            ex.getResponseHeaders().set("Location", base + "/acct/1");
            byte[] b = "{\"status\":\"valid\"}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(201, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        mockAcme.createContext("/order", ex -> {
            ex.getRequestBody().readAllBytes();
            ex.getResponseHeaders().set("Replay-Nonce", "nonce-" + nonceSeq.getAndIncrement());
            ex.getResponseHeaders().set("Location", base + "/order/1");
            byte[] b = ("{\"status\":\"pending\",\"authorizations\":[\"" + base + "/authz/1\"],"
                    + "\"finalize\":\"" + base + "/finalize/1\"}").getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(201, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        mockAcme.createContext("/authz/1", ex -> {
            ex.getRequestBody().readAllBytes();
            ex.getResponseHeaders().set("Replay-Nonce", "nonce-" + nonceSeq.getAndIncrement());
            // First fetch returns pending with dns-01 challenge; poll after trigger returns valid.
            boolean afterTrigger = nonceSeq.get() > 5;
            String body = afterTrigger
                    ? "{\"status\":\"valid\",\"identifier\":{\"type\":\"dns\",\"value\":\"spark.example.test\"}}"
                    : "{\"status\":\"pending\",\"identifier\":{\"type\":\"dns\",\"value\":\"spark.example.test\"},"
                      + "\"challenges\":[{\"type\":\"dns-01\",\"url\":\"" + base + "/chall/1\",\"token\":\"tok-abc-123\"}]}";
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        mockAcme.createContext("/chall/1", ex -> {
            ex.getRequestBody().readAllBytes();
            ex.getResponseHeaders().set("Replay-Nonce", "nonce-" + nonceSeq.getAndIncrement());
            byte[] b = "{\"status\":\"pending\"}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        mockAcme.createContext("/finalize/1", ex -> {
            ex.getRequestBody().readAllBytes();
            ex.getResponseHeaders().set("Replay-Nonce", "nonce-" + nonceSeq.getAndIncrement());
            byte[] b = ("{\"status\":\"valid\",\"certificate\":\"" + base + "/cert/1\"}").getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        mockAcme.createContext("/cert/1", ex -> {
            ex.getRequestBody().readAllBytes();
            ex.getResponseHeaders().set("Replay-Nonce", "nonce-" + nonceSeq.getAndIncrement());
            byte[] b = issuedPem.getBytes(StandardCharsets.US_ASCII);
            ex.getResponseHeaders().set("Content-Type", "application/pem-certificate-chain");
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        mockAcme.start();

        List<String> presented = new ArrayList<>();
        List<String> cleaned = new ArrayList<>();
        AcmeDns01CertificateManager.Dns01Solver solver = new AcmeDns01CertificateManager.Dns01Solver() {
            @Override
            public void present(String fqdn, String txtValue) {
                presented.add(fqdn + "=" + txtValue);
            }

            @Override
            public void cleanup(String fqdn, String txtValue) {
                cleaned.add(fqdn + "=" + txtValue);
            }
        };

        try {
            Path acmeHome = tempHome.resolve("acme-home");
            AcmeDns01CertificateManager.AcmeRequest req = new AcmeDns01CertificateManager.AcmeRequest(
                    "spark.example.test",
                    "ops@example.test",
                    "cmd",
                    null,
                    "hook",
                    true,
                    base + "/directory",
                    0);
            WebTlsKeystoreManager.WebTlsConfig cfg = AcmeDns01CertificateManager.obtainCertificate(
                    acmeHome, req, solver, HttpClient.newHttpClient());
            assertEquals(WebTlsKeystoreManager.TlsMode.ACME_LETS_ENCRYPT, cfg.mode());
            assertTrue(Files.isRegularFile(cfg.keystorePath()));
            assertEquals(1, presented.size());
            assertTrue(presented.get(0).startsWith("_acme-challenge.spark.example.test="));
            assertEquals(presented, cleaned);

            WebTlsKeystoreManager.TlsStatus status = WebTlsKeystoreManager.inspectStatus(acmeHome, false);
            assertEquals(WebTlsKeystoreManager.TlsMode.ACME_LETS_ENCRYPT, status.mode());
            assertTrue(status.browserTrustedByDefault());

            // Verify pure-Java PKCS#10 CSR builder produces a valid DER SEQUENCE.
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
            kpg.initialize(2048);
            KeyPair kp = kpg.generateKeyPair();
            byte[] csr = AcmeDns01CertificateManager.buildPkcs10CsrDer("spark.example.test", kp);
            assertNotNull(csr);
            assertEquals(0x30, csr[0] & 0xff);
        } finally {
            mockAcme.stop(0);
        }
    }
}
