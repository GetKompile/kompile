/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.web.controllers;

import ai.kompile.cli.common.web.WebTlsKeystoreManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HarnessWebModelRunnerControllerTest {

    @Test
    void documentIsolationHeadersOnlySentOnTrustworthyOrigins(@TempDir Path tempHome) {
        HarnessWebModelRunnerController controller = new HarnessWebModelRunnerController(tempHome);

        // Plain HTTP remote Tailscale / LAN origin must NOT get COOP/COEP (Chrome rejects COOP on untrustworthy origins)
        MockHttpServletRequest plainRemote = new MockHttpServletRequest("GET", "/api/agents/chat/sources/local-models/web-runner/app/");
        plainRemote.setScheme("http");
        plainRemote.setSecure(false);
        plainRemote.setServerName("fedora.tail883e56.ts.net");
        plainRemote.setServerPort(8081);
        plainRemote.addHeader("Host", "fedora.tail883e56.ts.net:8081");
        ResponseEntity<byte[]> plainRemoteResp = controller.appIndex(plainRemote);
        assertEquals(HttpStatus.OK, plainRemoteResp.getStatusCode());
        assertNull(plainRemoteResp.getHeaders().getFirst("Cross-Origin-Opener-Policy"));
        assertNull(plainRemoteResp.getHeaders().getFirst("Cross-Origin-Embedder-Policy"));

        // HTTPS remote origin gets full COOP/COEP cross-origin isolation
        MockHttpServletRequest httpsRemote = new MockHttpServletRequest("GET", "/api/agents/chat/sources/local-models/web-runner/app/");
        httpsRemote.setScheme("https");
        httpsRemote.setSecure(true);
        httpsRemote.setServerName("fedora.tail883e56.ts.net");
        httpsRemote.setServerPort(8081);
        httpsRemote.addHeader("Host", "fedora.tail883e56.ts.net:8081");
        ResponseEntity<byte[]> httpsRemoteResp = controller.appIndex(httpsRemote);
        assertEquals("same-origin", httpsRemoteResp.getHeaders().getFirst("Cross-Origin-Opener-Policy"));
        assertEquals("require-corp", httpsRemoteResp.getHeaders().getFirst("Cross-Origin-Embedder-Policy"));

        // Reverse-proxied HTTPS (e.g. Tailscale Serve X-Forwarded-Proto: https) gets COOP/COEP
        MockHttpServletRequest proxiedHttps = new MockHttpServletRequest("GET", "/api/agents/chat/sources/local-models/web-runner/app/");
        proxiedHttps.setScheme("http");
        proxiedHttps.setSecure(false);
        proxiedHttps.setServerName("fedora.tail883e56.ts.net");
        proxiedHttps.addHeader("Host", "fedora.tail883e56.ts.net");
        proxiedHttps.addHeader("X-Forwarded-Proto", "https");
        ResponseEntity<byte[]> proxiedResp = controller.appIndex(proxiedHttps);
        assertEquals("same-origin", proxiedResp.getHeaders().getFirst("Cross-Origin-Opener-Policy"));
        assertEquals("require-corp", proxiedResp.getHeaders().getFirst("Cross-Origin-Embedder-Policy"));

        // Localhost HTTP is trustworthy per W3C Secure Contexts and keeps COOP/COEP
        MockHttpServletRequest localhostReq = new MockHttpServletRequest("GET", "/api/agents/chat/sources/local-models/web-runner/app/");
        localhostReq.setScheme("http");
        localhostReq.setSecure(false);
        localhostReq.setServerName("localhost");
        localhostReq.setServerPort(8081);
        localhostReq.addHeader("Host", "localhost:8081");
        ResponseEntity<byte[]> localhostResp = controller.appIndex(localhostReq);
        assertEquals("same-origin", localhostResp.getHeaders().getFirst("Cross-Origin-Opener-Policy"));
        assertEquals("require-corp", localhostResp.getHeaders().getFirst("Cross-Origin-Embedder-Policy"));
    }

    @Test
    void servesBundledWasmPackagesAndStreamsLocalSdzWithRange(@TempDir Path tempHome) throws Exception {
        HarnessWebModelRunnerController controller = new HarnessWebModelRunnerController(tempHome);

        // 1. Static bundled assets
        ResponseEntity<byte[]> html = controller.appIndex();
        assertEquals(HttpStatus.OK, html.getStatusCode());
        assertEquals("same-origin", html.getHeaders().getFirst("Cross-Origin-Opener-Policy"));
        assertEquals("require-corp", html.getHeaders().getFirst("Cross-Origin-Embedder-Policy"));
        assertTrue(new String(html.getBody(), StandardCharsets.UTF_8).contains("sdx-web-host.js"));

        ResponseEntity<byte[]> wasm = controller.appPkgWasm();
        assertEquals(HttpStatus.OK, wasm.getStatusCode());
        assertEquals("application/wasm", wasm.getHeaders().getFirst("Content-Type"));
        assertEquals("same-origin", wasm.getHeaders().getFirst("Cross-Origin-Resource-Policy"));
        assertNull(wasm.getHeaders().getFirst("Cross-Origin-Opener-Policy"));
        assertNull(wasm.getHeaders().getFirst("Cross-Origin-Embedder-Policy"));
        assertNotNull(wasm.getBody());
        assertTrue(wasm.getBody().length > 100_000);
        assertEquals(0x00, wasm.getBody()[0]);
        assertEquals('a', wasm.getBody()[1]);
        assertEquals('s', wasm.getBody()[2]);
        assertEquals('m', wasm.getBody()[3]);

        // 2. Package raw export directory into tempHome/models/web/demo-web.sdz
        Path exportDir = tempHome.resolve("raw-export");
        Files.createDirectories(exportDir.resolve("artifacts/webgpu"));
        Files.write(exportDir.resolve("plan.bin"), "SDWP_HARNESS_TEST".getBytes(StandardCharsets.UTF_8));
        Files.write(exportDir.resolve("artifacts/webgpu/k0.spv"), new byte[]{3, 2, 0x23, 7, 0, 0, 0, 0});

        ObjectNode pkg = controller.packageModel(
                new HarnessWebModelRunnerController.PackageWebModelRequest(exportDir.toString(), null, "demo-web"));
        assertTrue(pkg.path("ok").asBoolean());
        assertEquals("web/demo-web", pkg.path("id").asText());
        assertTrue(pkg.path("hasWebPlan").asBoolean());
        assertEquals("spirv", pkg.path("shaderFormat").asText());

        // 3. Status discovers it
        ObjectNode status = controller.status();
        assertTrue(status.path("bundledWasmAvailable").asBoolean());
        assertEquals(1, status.path("webReadyModels").asInt());
        assertEquals("web/demo-web", status.path("models").get(0).path("id").asText());

        // 4. HEAD probe returns Content-Length without reading body, and Range streaming works
        ResponseEntity<Resource> head = controller.serveModel("web/demo-web", null, HttpMethod.HEAD);
        assertEquals(HttpStatus.OK, head.getStatusCode());
        assertEquals("same-origin", head.getHeaders().getFirst("Cross-Origin-Resource-Policy"));
        assertNull(head.getHeaders().getFirst("Cross-Origin-Opener-Policy"));
        assertNull(head.getHeaders().getFirst("Cross-Origin-Embedder-Policy"));
        assertNull(head.getBody());
        assertTrue(head.getHeaders().getContentLength() > 16);
        assertEquals("bytes", head.getHeaders().getFirst("Accept-Ranges"));

        ResponseEntity<Resource> partial = controller.serveModel("web/demo-web", "bytes=0-15", HttpMethod.GET);
        assertEquals(HttpStatus.PARTIAL_CONTENT, partial.getStatusCode());
        assertNotNull(partial.getBody());
        byte[] sliceBytes;
        try (InputStream in = partial.getBody().getInputStream()) {
            sliceBytes = in.readAllBytes();
        }
        assertEquals(16, sliceBytes.length);
        assertTrue(partial.getHeaders().getFirst("Content-Range").startsWith("bytes 0-15/"));

        // 5. Cataloged model ID in models/catalog.json resolves even when nested in a custom directory
        Path customDir = tempHome.resolve("custom-models");
        Files.createDirectories(customDir);
        Path catalogSdz = customDir.resolve("weights.sdz");
        Files.copy(tempHome.resolve("models/web/demo-web.sdz"), catalogSdz);
        String catalogJson = "[{\"id\":\"qwen-custom\",\"path\":\""
                + customDir.toString().replace("\\", "\\\\") + "\"}]";
        Files.writeString(tempHome.resolve("models/catalog.json"), catalogJson, StandardCharsets.UTF_8);

        ResponseEntity<Resource> catalogHead = controller.serveModel("qwen-custom", null, HttpMethod.HEAD);
        assertEquals(HttpStatus.OK, catalogHead.getStatusCode());
        assertEquals(Files.size(catalogSdz), catalogHead.getHeaders().getContentLength());

        // 6. Companion tokenizer.json next to cataloged .sdz is served and non-allowlisted files rejected
        Files.writeString(customDir.resolve("tokenizer.json"), "{\"model\":{\"type\":\"BPE\"}}", StandardCharsets.UTF_8);
        ResponseEntity<byte[]> tokRes = controller.serveCompanion("qwen-custom", "tokenizer.json", HttpMethod.GET);
        assertEquals(HttpStatus.OK, tokRes.getStatusCode());
        assertTrue(new String(tokRes.getBody(), StandardCharsets.UTF_8).contains("BPE"));
        assertThrows(ResponseStatusException.class,
                () -> controller.serveCompanion("qwen-custom", "../secrets.txt", HttpMethod.GET));

        // 7. Path traversal rejected
        assertThrows(ResponseStatusException.class, () -> controller.serveModel("../secret.sdz", null, HttpMethod.GET));
    }

    @Test
    void prepareFastPathsReadyModelAndStreamsAsyncCompileWithCancel(@TempDir Path tempHome) throws Exception {
        // 1. Already web-ready .sdz returns immediately without spawning a compiler subprocess
        Path exportDir = tempHome.resolve("ready-export");
        Files.createDirectories(exportDir.resolve("artifacts/webgpu"));
        Files.write(exportDir.resolve("plan.bin"), "SDWP_READY".getBytes(StandardCharsets.UTF_8));
        Files.write(exportDir.resolve("artifacts/webgpu/k0.spv"), new byte[]{3, 2, 0x23, 7, 0, 0, 0, 0});

        AtomicInteger launchCount = new AtomicInteger();
        HarnessWebModelRunnerController readyCtrl = new HarnessWebModelRunnerController(tempHome, args -> {
            launchCount.incrementAndGet();
            throw new AssertionError("Should not launch compiler for already web-ready model");
        });
        readyCtrl.packageModel(new HarnessWebModelRunnerController.PackageWebModelRequest(
                exportDir.toString(), null, "already-web"));
        ObjectNode fast = readyCtrl.prepareModel(
                new HarnessWebModelRunnerController.PrepareWebModelRequest("web/already-web", false, false, false));
        assertTrue(fast.path("ok").asBoolean());
        assertEquals("ready", fast.path("status").asText());
        assertTrue(fast.path("alreadyReady").asBoolean());
        assertEquals("web/already-web", fast.path("readyModelId").asText());
        assertEquals(0, launchCount.get());

        // 2. Raw .sdz (no plan.bin) launches async compile subprocess, deduplicates, and finishes ready
        Path rawSdz = tempHome.resolve("models/chat/raw-qwen.sdz");
        Files.createDirectories(rawSdz.getParent());
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(rawSdz))) {
            zos.putNextEntry(new ZipEntry("graph.fb"));
            zos.write("RAW_GRAPH".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }

        String ndjson = String.join("\n",
                "{\"type\":\"progress\",\"stage\":\"loading_graph\",\"progress\":20,\"message\":\"Reading graph\"}",
                "{\"type\":\"progress\",\"stage\":\"lowering_spirv\",\"progress\":70,\"message\":\"Lowering SPIR-V\"}",
                "{\"type\":\"done\",\"ok\":true,\"stage\":\"ready\",\"progress\":100,"
                        + "\"readyModelId\":\"web/chat-raw-qwen/model\",\"spirvShaderCount\":4,"
                        + "\"archiveBytes\":4096,\"message\":\"Compiled 4 shaders\"}"
        ) + "\n";

        CountDownLatch releaseCompile = new CountDownLatch(1);
        AtomicInteger rawLaunches = new AtomicInteger();
        HarnessWebModelRunnerController compileCtrl = new HarnessWebModelRunnerController(tempHome, args -> {
            rawLaunches.incrementAndGet();
            assertTrue(args.contains("web-compile"));
            assertTrue(args.contains("--progress-jsonl"));
            return new FakeSubprocess(ndjson, "", 0, releaseCompile);
        });

        ObjectNode started = compileCtrl.prepareModel(
                new HarnessWebModelRunnerController.PrepareWebModelRequest("chat/raw-qwen", false, false, false));
        assertTrue(started.path("ok").asBoolean());
        assertEquals("compiling", started.path("status").asText());
        String jobId = started.path("jobId").asText();
        assertTrue(jobId.startsWith("webprep-"));

        // Deduplicates concurrent prepare request for the same model
        ObjectNode dedup = compileCtrl.prepareModel(
                new HarnessWebModelRunnerController.PrepareWebModelRequest("chat/raw-qwen", false, false, false));
        assertEquals(jobId, dedup.path("jobId").asText());
        assertEquals(1, rawLaunches.get());

        SseEmitter emitter = compileCtrl.streamPrepareJob(jobId);
        assertNotNull(emitter);

        releaseCompile.countDown();
        long deadline = System.currentTimeMillis() + 5000L;
        ObjectNode snap = compileCtrl.getPrepareJob(jobId);
        while ("compiling".equals(snap.path("status").asText()) && System.currentTimeMillis() < deadline) {
            Thread.sleep(20L);
            snap = compileCtrl.getPrepareJob(jobId);
        }
        assertEquals("ready", snap.path("status").asText());
        assertEquals(100, snap.path("progress").asInt());
        assertEquals("web/chat-raw-qwen/model", snap.path("readyModelId").asText());
        assertEquals(4, snap.path("spirvShaderCount").asInt());
        assertFalse(snap.path("active").asBoolean());

        // 3. Cancelling an in-flight compile job terminates subprocess and sets status=cancelled
        CountDownLatch neverFinish = new CountDownLatch(1);
        AtomicBoolean destroyed = new AtomicBoolean();
        HarnessWebModelRunnerController cancelCtrl = new HarnessWebModelRunnerController(tempHome,
                args -> new FakeSubprocess("", "", 0, neverFinish, destroyed));
        ObjectNode cStart = cancelCtrl.prepareModel(
                new HarnessWebModelRunnerController.PrepareWebModelRequest("chat/raw-qwen", false, false, true));
        String cJobId = cStart.path("jobId").asText();
        ObjectNode cancelled = cancelCtrl.cancelPrepareJob(cJobId);
        assertEquals("cancelled", cancelled.path("status").asText());
        assertFalse(cancelled.path("active").asBoolean());
        neverFinish.countDown();
    }

    @Test
    void recordsAndRetrievesWebGpuDiagnosticsWithJsonlPersistence(@TempDir Path tempHome) {
        ObjectMapper mapper = new ObjectMapper();
        HarnessWebModelRunnerController controller = new HarnessWebModelRunnerController(tempHome);

        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/agents/chat/sources/local-models/web-runner/diagnostics");
        req.setRemoteAddr("100.64.0.12");
        req.addHeader("User-Agent", "Mozilla/5.0 Chrome/131.0.0.0");

        ObjectNode loadEvent = mapper.createObjectNode();
        loadEvent.put("event", "load_ready");
        loadEvent.put("modelId", "llm-ggmls/lfm2.5-1.2b-instruct/model");
        loadEvent.put("fusedF16GemvSteps", 94);
        ObjectNode rec1 = controller.recordDiagnostics(loadEvent, req);
        assertTrue(rec1.path("ok").asBoolean());
        assertEquals(1, rec1.path("count").asInt());

        ObjectNode genEvent = mapper.createObjectNode();
        genEvent.put("event", "generation_complete");
        genEvent.put("decodeTokPerSec", 24.5);
        ObjectNode rec2 = controller.recordDiagnostics(genEvent, req);
        assertTrue(rec2.path("ok").asBoolean());
        assertEquals(2, rec2.path("count").asInt());

        ObjectNode latest = controller.listDiagnostics(1);
        assertTrue(latest.path("ok").asBoolean());
        assertEquals(1, latest.path("count").asInt());
        assertEquals(2, latest.path("totalStored").asInt());
        assertEquals("generation_complete", latest.path("entries").get(0).path("event").asText());
        assertEquals("100.64.0.12", latest.path("entries").get(0).path("remoteAddr").asText());
        assertTrue(Files.isRegularFile(tempHome.resolve("logs").resolve("webgpu-diagnostics.jsonl")));

        // Verify persistence across controller restarts.
        HarnessWebModelRunnerController restarted = new HarnessWebModelRunnerController(tempHome);
        ObjectNode hydrated = restarted.listDiagnostics(10);
        assertEquals(2, hydrated.path("count").asInt());
        assertEquals("generation_complete", hydrated.path("entries").get(0).path("event").asText());
        assertEquals("load_ready", hydrated.path("entries").get(1).path("event").asText());
    }

    @Test
    void servesLocalRootCaAndTlsStatusWhenConfigured(@TempDir Path tempHome) throws Exception {
        HarnessWebModelRunnerController controller = new HarnessWebModelRunnerController(tempHome);

        ObjectNode emptyStatus = controller.tlsStatus();
        assertTrue(emptyStatus.path("ok").asBoolean());
        assertFalse(emptyStatus.path("tlsConfigured").asBoolean());
        assertFalse(emptyStatus.path("caCertAvailable").asBoolean());
        ResponseStatusException missingEx = assertThrows(
                ResponseStatusException.class,
                () -> controller.downloadLocalRootCa(HttpMethod.GET));
        assertEquals(HttpStatus.NOT_FOUND, missingEx.getStatusCode());

        WebTlsKeystoreManager.ensureWebTlsKeystore(tempHome, false);

        ObjectNode readyStatus = controller.tlsStatus();
        assertTrue(readyStatus.path("tlsConfigured").asBoolean());
        assertEquals("LOCAL_CA", readyStatus.path("mode").asText());
        assertTrue(readyStatus.path("caCertAvailable").asBoolean());
        assertFalse(readyStatus.path("leafNeedsUpgrade").asBoolean());
        assertTrue(readyStatus.path("leafValidityDays").asLong() <= 397L);
        assertFalse(readyStatus.path("caFingerprintSha256").asText().isBlank());

        ResponseEntity<byte[]> caResp = controller.downloadLocalRootCa(HttpMethod.GET);
        assertEquals(HttpStatus.OK, caResp.getStatusCode());
        String pem = new String(caResp.getBody(), StandardCharsets.UTF_8);
        assertTrue(pem.contains("BEGIN CERTIFICATE"));
        assertFalse(pem.contains("PRIVATE KEY"));

        ResponseEntity<byte[]> derResp = controller.downloadLocalRootCaDer(HttpMethod.GET);
        assertEquals(HttpStatus.OK, derResp.getStatusCode());
        assertTrue(derResp.getBody().length > 256);

        ResponseEntity<byte[]> appleResp = controller.downloadAppleMobileConfig(HttpMethod.GET);
        assertEquals(HttpStatus.OK, appleResp.getStatusCode());
        String plist = new String(appleResp.getBody(), StandardCharsets.UTF_8);
        assertTrue(plist.contains("com.apple.security.root"));
        assertTrue(plist.contains("Kompile Local HTTPS Trust"));

        ResponseEntity<byte[]> linuxResp = controller.downloadLinuxInstallScript(HttpMethod.GET);
        assertEquals(HttpStatus.OK, linuxResp.getStatusCode());
        String sh = new String(linuxResp.getBody(), StandardCharsets.UTF_8);
        assertTrue(sh.startsWith("#!/usr/bin/env sh"));
        assertTrue(sh.contains("BEGIN CERTIFICATE"));
        assertTrue(sh.contains("pkexec"));
        assertFalse(sh.contains("PRIVATE KEY"));
    }

    private static final class FakeSubprocess extends Process {
        private final byte[] stdoutBytes;
        private final byte[] stderrBytes;
        private final int exitCode;
        private final CountDownLatch gate;
        private final AtomicBoolean destroyed;

        FakeSubprocess(String stdout, String stderr, int exitCode, CountDownLatch gate) {
            this(stdout, stderr, exitCode, gate, new AtomicBoolean());
        }

        FakeSubprocess(String stdout, String stderr, int exitCode, CountDownLatch gate, AtomicBoolean destroyed) {
            this.stdoutBytes = stdout.getBytes(StandardCharsets.UTF_8);
            this.stderrBytes = stderr.getBytes(StandardCharsets.UTF_8);
            this.exitCode = exitCode;
            this.gate = gate;
            this.destroyed = destroyed;
        }

        @Override
        public OutputStream getOutputStream() {
            return OutputStream.nullOutputStream();
        }

        @Override
        public InputStream getInputStream() {
            return new InputStream() {
                private final ByteArrayInputStream delegate = new ByteArrayInputStream(stdoutBytes);
                private boolean awaited = false;

                @Override
                public int read() {
                    awaitGate();
                    return delegate.read();
                }

                @Override
                public int read(byte[] b, int off, int len) {
                    awaitGate();
                    return delegate.read(b, off, len);
                }

                private void awaitGate() {
                    if (!awaited && gate != null) {
                        awaited = true;
                        try {
                            gate.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }
            };
        }

        @Override
        public InputStream getErrorStream() {
            return new ByteArrayInputStream(stderrBytes);
        }

        @Override
        public int waitFor() throws InterruptedException {
            if (gate != null) {
                gate.await(5, TimeUnit.SECONDS);
            }
            return destroyed.get() ? 143 : exitCode;
        }

        @Override
        public int exitValue() {
            return destroyed.get() ? 143 : exitCode;
        }

        @Override
        public void destroy() {
            destroyed.set(true);
            if (gate != null) {
                gate.countDown();
            }
        }

        @Override
        public Process destroyForcibly() {
            destroy();
            return this;
        }
    }
}
