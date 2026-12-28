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

import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SdxWebModelRunnerTest {

    @Test
    void bundlesWasmPackagesStoredAndServesWithRange(@TempDir Path tempDir) throws Exception {
        assertTrue(SdxWebModelRunner.isBundledWasmAvailable());
        assertTrue(SdxWebModelRunner.bundledWasmByteSize(null) > 100_000L);

        Path sourceSdz = tempDir.resolve("source.sdz");
        byte[] sdnbBytes = "SDNB_WEIGHT_PAYLOAD_TEST".getBytes(StandardCharsets.UTF_8);
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(sourceSdz))) {
            zos.setMethod(ZipOutputStream.STORED);
            ZipEntry e = new ZipEntry("weights.sdnb");
            e.setSize(sdnbBytes.length);
            e.setCompressedSize(sdnbBytes.length);
            CRC32 crc = new CRC32();
            crc.update(sdnbBytes);
            e.setCrc(crc.getValue());
            zos.putNextEntry(e);
            zos.write(sdnbBytes);
            zos.closeEntry();
        }

        Path exportDir = tempDir.resolve("export");
        Files.createDirectories(exportDir.resolve("artifacts/webgpu"));
        Files.write(exportDir.resolve("plan.bin"), "SDWP_TEST_PLAN".getBytes(StandardCharsets.UTF_8));
        Files.write(exportDir.resolve("artifacts/webgpu/k0.spv"), new byte[]{3, 2, 0x23, 7, 0, 0, 0, 0});

        try (SdxWebModelRunner runner = SdxWebModelRunner.serveExport(exportDir, sourceSdz, "127.0.0.1", 0, null)) {
            SdxWebModelRunner.SdzInspection inspection = SdxWebModelRunner.inspectSdz(runner.modelPath());
            assertTrue(inspection.validZip());
            assertTrue(inspection.hasWebPlan());
            assertEquals("spirv", inspection.shaderFormat());
            assertEquals(1, inspection.spirvShaderCount());
            assertEquals(1, inspection.sdnbShardCount());

            HttpURLConnection htmlConn = (HttpURLConnection) new URL(runner.url()).openConnection();
            assertEquals(200, htmlConn.getResponseCode());
            assertEquals("same-origin", htmlConn.getHeaderField("Cross-Origin-Opener-Policy"));
            assertEquals("require-corp", htmlConn.getHeaderField("Cross-Origin-Embedder-Policy"));
            String html = new String(htmlConn.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(html.contains("sdx-web-host.js"));

            HttpURLConnection wasmConn = (HttpURLConnection) new URL(runner.url() + "pkg/sdx_web_runtime_bg.wasm").openConnection();
            assertEquals(200, wasmConn.getResponseCode());
            assertEquals("application/wasm", wasmConn.getContentType());
            assertEquals("same-origin", wasmConn.getHeaderField("Cross-Origin-Resource-Policy"));
            assertNull(wasmConn.getHeaderField("Cross-Origin-Opener-Policy"));
            assertNull(wasmConn.getHeaderField("Cross-Origin-Embedder-Policy"));
            byte[] wasm = wasmConn.getInputStream().readAllBytes();
            assertEquals(0x00, wasm[0]);
            assertEquals('a', wasm[1]);
            assertEquals('s', wasm[2]);
            assertEquals('m', wasm[3]);

            HttpURLConnection rangeConn = (HttpURLConnection) new URL(runner.url() + "model.sdz").openConnection();
            rangeConn.setRequestProperty("Range", "bytes=0-15");
            assertEquals(206, rangeConn.getResponseCode());
            assertEquals("same-origin", rangeConn.getHeaderField("Cross-Origin-Resource-Policy"));
            assertNull(rangeConn.getHeaderField("Cross-Origin-Opener-Policy"));
            assertEquals(16, rangeConn.getInputStream().readAllBytes().length);

            assertTrue(SdxWebModelRunner.isLoopbackHost("localhost:8081"));
            assertTrue(SdxWebModelRunner.isLoopbackHost("127.0.0.1:8081"));
            assertTrue(SdxWebModelRunner.isLoopbackHost("[::1]:8081"));
            assertTrue(SdxWebModelRunner.isLoopbackHost("app.localhost"));
            assertFalse(SdxWebModelRunner.isLoopbackHost("fedora.tail883e56.ts.net:8081"));
            assertFalse(SdxWebModelRunner.isLoopbackHost("100.76.202.79:8081"));
        }
    }
}
