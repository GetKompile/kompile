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

import ai.kompile.cli.common.web.KompileDirectCertificateManager.DirectRequest;
import ai.kompile.cli.common.web.WebTlsKeystoreManager.TlsMode;
import ai.kompile.cli.common.web.WebTlsKeystoreManager.WebTlsConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KompileDirectCertificateManagerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final byte[] ED25519_SPKI_PREFIX = new byte[]{
            0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00
    };

    @TempDir
    Path tempDir;

    @Test
    void nodeIdentityIsDeterministicAndSignsBrokerRequestsForWildcardAcmeIssuance() throws Exception {
        Path homeDir = tempDir.resolve("kompile-home");
        List<String> presentedTxt = new CopyOnWriteArrayList<>();
        List<String> cleanedTxt = new CopyOnWriteArrayList<>();
        AtomicInteger acmeOrderCount = new AtomicInteger();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String baseUrl = "http://127.0.0.1:" + port;

        // Mock Kompile Direct Broker verifying Ed25519 signatures identically to the Cloudflare Worker
        server.createContext("/v1/host/register", ex -> {
            byte[] body = ex.getRequestBody().readAllBytes();
            String nodeId = verifyEd25519Headers(ex, "/v1/host/register", body);
            JsonNode json = MAPPER.readTree(body);
            String firstIp = json.path("ips").get(0).asText();
            String host = firstIp.replace('.', '-') + "." + nodeId + ".direct.getkompile.com";
            String resp = "{\"ok\":true,\"nodeId\":\"" + nodeId
                    + "\",\"baseDomain\":\"direct.getkompile.com\",\"wildcardDomain\":\"*."
                    + nodeId + ".direct.getkompile.com\",\"hosts\":[\"" + host + "\"]}";
            sendJson(ex, 200, resp);
        });
        server.createContext("/v1/challenge/present", ex -> {
            byte[] body = ex.getRequestBody().readAllBytes();
            verifyEd25519Headers(ex, "/v1/challenge/present", body);
            presentedTxt.add(MAPPER.readTree(body).path("txtValue").asText());
            sendJson(ex, 200, "{\"ok\":true}");
        });
        server.createContext("/v1/challenge/cleanup", ex -> {
            byte[] body = ex.getRequestBody().readAllBytes();
            verifyEd25519Headers(ex, "/v1/challenge/cleanup", body);
            cleanedTxt.add(MAPPER.readTree(body).path("txtValue").asText());
            sendJson(ex, 200, "{\"ok\":true,\"deleted\":1}");
        });

        // Pre-mint a real wildcard X.509 cert via keytool so ACME finalize returns a valid PKCS12 chain
        KeyPair nodeKeyPre = KompileDirectCertificateManager.loadOrCreateNodeKeyPair(
                WebTlsKeystoreManager.certsDir(homeDir));
        String expectedNodeId = KompileDirectCertificateManager.deriveNodeId(
                KompileDirectCertificateManager.rawEd25519PublicKey(nodeKeyPre.getPublic()));
        String expectedWildcard = "*." + expectedNodeId + ".direct.getkompile.com";
        String certPem = generateSelfSignedWildcardCertPem(tempDir.resolve("mock-ca"), expectedWildcard);

        // Minimal mock ACME v2 server
        server.createContext("/acme/directory", ex -> sendJson(ex, 200,
                "{\"newNonce\":\"" + baseUrl + "/acme/nonce\","
                        + "\"newAccount\":\"" + baseUrl + "/acme/account\","
                        + "\"newOrder\":\"" + baseUrl + "/acme/order\"}"));
        server.createContext("/acme/nonce", ex -> {
            ex.getResponseHeaders().add("Replay-Nonce", "nonce-1");
            ex.sendResponseHeaders(204, -1);
            ex.close();
        });
        server.createContext("/acme/account", ex -> {
            ex.getRequestBody().readAllBytes();
            ex.getResponseHeaders().add("Replay-Nonce", "nonce-2");
            ex.getResponseHeaders().add("Location", baseUrl + "/acme/acct/1");
            sendJson(ex, 201, "{\"status\":\"valid\"}");
        });
        server.createContext("/acme/order", ex -> {
            ex.getRequestBody().readAllBytes();
            acmeOrderCount.incrementAndGet();
            ex.getResponseHeaders().add("Replay-Nonce", "nonce-3");
            ex.getResponseHeaders().add("Location", baseUrl + "/acme/order/1");
            sendJson(ex, 201, "{\"status\":\"pending\",\"authorizations\":[\"" + baseUrl + "/acme/authz/1\"],"
                    + "\"finalize\":\"" + baseUrl + "/acme/finalize/1\"}");
        });
        AtomicInteger authzCalls = new AtomicInteger();
        server.createContext("/acme/authz/1", ex -> {
            ex.getRequestBody().readAllBytes();
            ex.getResponseHeaders().add("Replay-Nonce", "nonce-4");
            int c = authzCalls.incrementAndGet();
            if (c == 1) {
                sendJson(ex, 200, "{\"status\":\"pending\",\"identifier\":{\"type\":\"dns\",\"value\":\""
                        + expectedWildcard + "\"},\"challenges\":[{\"type\":\"dns-01\",\"url\":\""
                        + baseUrl + "/acme/chal/1\",\"token\":\"direct-token-123\"}]}");
            } else {
                sendJson(ex, 200, "{\"status\":\"valid\",\"identifier\":{\"type\":\"dns\",\"value\":\""
                        + expectedWildcard + "\"}}");
            }
        });
        server.createContext("/acme/chal/1", ex -> {
            ex.getRequestBody().readAllBytes();
            ex.getResponseHeaders().add("Replay-Nonce", "nonce-5");
            sendJson(ex, 200, "{\"status\":\"pending\"}");
        });
        server.createContext("/acme/finalize/1", ex -> {
            ex.getRequestBody().readAllBytes();
            ex.getResponseHeaders().add("Replay-Nonce", "nonce-6");
            sendJson(ex, 200, "{\"status\":\"valid\",\"certificate\":\"" + baseUrl + "/acme/cert/1\"}");
        });
        server.createContext("/acme/cert/1", ex -> {
            ex.getRequestBody().readAllBytes();
            ex.getResponseHeaders().add("Replay-Nonce", "nonce-7");
            byte[] pemBytes = certPem.getBytes(StandardCharsets.US_ASCII);
            ex.getResponseHeaders().add("Content-Type", "application/pem-certificate-chain");
            ex.sendResponseHeaders(200, pemBytes.length);
            ex.getResponseBody().write(pemBytes);
            ex.close();
        });

        server.start();
        try {
            DirectRequest req = new DirectRequest(
                    baseUrl,
                    "adam@getkompile.com",
                    false,
                    baseUrl + "/acme/directory",
                    0,
                    List.of("192.168.1.194"));

            WebTlsConfig first = KompileDirectCertificateManager.ensureDirectCertificate(homeDir, req, false);
            assertEquals(TlsMode.ACME_LETS_ENCRYPT, first.mode());
            assertEquals("192-168-1-194." + expectedNodeId + ".direct.getkompile.com", first.primaryHost());
            assertTrue(Files.isRegularFile(first.keystorePath()));
            assertEquals(1, presentedTxt.size(), "DNS-01 challenge must be presented to broker");
            assertEquals(1, cleanedTxt.size(), "DNS-01 challenge must be cleaned up on broker");
            assertEquals(presentedTxt.get(0), cleanedTxt.get(0));
            assertEquals(1, acmeOrderCount.get());

            // Second call must reuse cached wildcard cert without hitting ACME again
            WebTlsConfig second = KompileDirectCertificateManager.ensureDirectCertificate(homeDir, req, false);
            assertEquals(first.primaryHost(), second.primaryHost());
            assertEquals(1, acmeOrderCount.get(), "Cached wildcard cert must be reused");
            assertEquals(first.primaryHost(), KompileDirectCertificateManager.loadSavedPrimaryHost(homeDir));
        } finally {
            server.stop(0);
        }
    }

    private static String verifyEd25519Headers(HttpExchange ex, String path, byte[] body) throws IOException {
        try {
            String nodeId = ex.getRequestHeaders().getFirst("X-Kompile-Node-Id");
            String pubB64 = ex.getRequestHeaders().getFirst("X-Kompile-PubKey");
            String ts = ex.getRequestHeaders().getFirst("X-Kompile-Timestamp");
            String sigB64 = ex.getRequestHeaders().getFirst("X-Kompile-Signature");
            assertNotNull(nodeId);
            assertNotNull(pubB64);
            assertNotNull(ts);
            assertNotNull(sigB64);

            byte[] rawPub = Base64.getUrlDecoder().decode(pubB64);
            assertEquals(32, rawPub.length);
            assertEquals(KompileDirectCertificateManager.deriveNodeId(rawPub), nodeId);

            byte[] spki = new byte[ED25519_SPKI_PREFIX.length + rawPub.length];
            System.arraycopy(ED25519_SPKI_PREFIX, 0, spki, 0, ED25519_SPKI_PREFIX.length);
            System.arraycopy(rawPub, 0, spki, ED25519_SPKI_PREFIX.length, rawPub.length);
            PublicKey pub = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(spki));

            String canonical = "POST\n" + path + "\n" + ts + "\n" + KompileDirectCertificateManager.sha256Hex(body);
            Signature v = Signature.getInstance("Ed25519");
            v.initVerify(pub);
            v.update(canonical.getBytes(StandardCharsets.UTF_8));
            assertTrue(v.verify(Base64.getUrlDecoder().decode(sigB64)), "Ed25519 signature must verify");
            return nodeId;
        } catch (Exception e) {
            throw new IOException("Auth verification failed", e);
        }
    }

    private static String generateSelfSignedWildcardCertPem(Path dir, String wildcardDomain) throws Exception {
        Files.createDirectories(dir);
        Path ks = dir.resolve("mock-wildcard.p12");
        Path pem = dir.resolve("mock-wildcard.pem");
        Process p1 = new ProcessBuilder(
                "keytool", "-genkeypair",
                "-alias", "wc",
                "-keyalg", "RSA", "-keysize", "2048",
                "-validity", "90",
                "-dname", "CN=" + wildcardDomain,
                "-ext", "SAN=dns:" + wildcardDomain,
                "-storetype", "PKCS12",
                "-keystore", ks.toString(),
                "-storepass", "changeit")
                .redirectErrorStream(true)
                .start();
        assertEquals(0, p1.waitFor());
        Process p2 = new ProcessBuilder(
                "keytool", "-exportcert", "-rfc",
                "-alias", "wc",
                "-keystore", ks.toString(),
                "-storepass", "changeit",
                "-file", pem.toString())
                .redirectErrorStream(true)
                .start();
        assertEquals(0, p2.waitFor());
        return Files.readString(pem, StandardCharsets.US_ASCII);
    }

    private static void sendJson(HttpExchange ex, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }
}
