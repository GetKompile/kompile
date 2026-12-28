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

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.stream.Stream;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Self-contained, zero-ML, zero-install browser WebGPU + WebAssembly runner for SDX
 * {@code .sdz} models shared across the Kompile CLI, Web Harness, and Mobile Harness.
 *
 * <p>Bundles the compiled {@code sdx_web_runtime_bg.wasm} (including in-browser Naga
 * SPIR-V &rarr; WGSL translation), JS host glue, and HTML UI directly as classpath
 * resources under {@value #RESOURCE_ROOT}.</p>
 */
public final class SdxWebModelRunner implements AutoCloseable {

    public static final String RESOURCE_ROOT = "/ai/kompile/sdx/web/";

    private static final Map<String, AssetSpec> STATIC_ROUTES = new LinkedHashMap<>();
    static {
        STATIC_ROUTES.put("/", new AssetSpec("index.html", "text/html; charset=utf-8"));
        STATIC_ROUTES.put("", new AssetSpec("index.html", "text/html; charset=utf-8"));
        STATIC_ROUTES.put("/index.html", new AssetSpec("index.html", "text/html; charset=utf-8"));
        STATIC_ROUTES.put("/sdx-web-host.js", new AssetSpec("sdx-web-host.js", "application/javascript; charset=utf-8"));
        STATIC_ROUTES.put("/pkg/sdx_web_runtime.js", new AssetSpec("pkg/sdx_web_runtime.js", "application/javascript; charset=utf-8"));
        STATIC_ROUTES.put("/pkg/sdx_web_runtime_bg.wasm", new AssetSpec("pkg/sdx_web_runtime_bg.wasm", "application/wasm"));
    }

    public record BundledAsset(String relativePath, String contentType, byte[] bytes) { }

    public record SdzInspection(
            boolean validZip,
            boolean hasWebPlan,
            int spirvShaderCount,
            int wgslShaderCount,
            int wasmKernelCount,
            int sdnbShardCount,
            long sdnbTotalBytes,
            long archiveBytes) {
        public String shaderFormat() {
            if (wgslShaderCount > 0 && spirvShaderCount == 0) {
                return "wgsl";
            }
            if (spirvShaderCount > 0 && wgslShaderCount == 0) {
                return "spirv";
            }
            if (spirvShaderCount > 0 && wgslShaderCount > 0) {
                return "mixed";
            }
            return "none";
        }
    }

    private final HttpServer server;
    private final String host;
    private final int port;
    private final Path modelSdz;
    private final Path tempOwnedDir;
    private final Path assetsDirOverride;

    private SdxWebModelRunner(
            HttpServer server,
            String host,
            int port,
            Path modelSdz,
            Path tempOwnedDir,
            Path assetsDirOverride) {
        this.server = server;
        this.host = host;
        this.port = port;
        this.modelSdz = modelSdz;
        this.tempOwnedDir = tempOwnedDir;
        this.assetsDirOverride = assetsDirOverride;
    }

    /** Check whether the bundled {@code sdx_web_runtime_bg.wasm} asset is present. */
    public static boolean isBundledWasmAvailable() {
        return isBundledWasmAvailable(null);
    }

    public static boolean isBundledWasmAvailable(Path assetsDirOverride) {
        Path override = resolveAssetsDirOverride(assetsDirOverride);
        if (override != null && Files.isRegularFile(override.resolve("pkg/sdx_web_runtime_bg.wasm"))) {
            return true;
        }
        return SdxWebModelRunner.class.getResource(RESOURCE_ROOT + "pkg/sdx_web_runtime_bg.wasm") != null;
    }

    /** Size in bytes of the bundled {@code sdx_web_runtime_bg.wasm}, or 0 if unavailable. */
    public static long bundledWasmByteSize(Path assetsDirOverride) {
        try {
            BundledAsset asset = loadBundledAsset("/pkg/sdx_web_runtime_bg.wasm", assetsDirOverride);
            return asset == null ? 0L : asset.bytes().length;
        } catch (IOException e) {
            return 0L;
        }
    }

    /** Load one of the bundled browser runner assets by route (e.g. {@code /index.html}). */
    public static BundledAsset loadBundledAsset(String route, Path assetsDirOverride) throws IOException {
        String normalized = normalizeRoute(route);
        AssetSpec spec = STATIC_ROUTES.get(normalized);
        if (spec == null) {
            return null;
        }
        Path override = resolveAssetsDirOverride(assetsDirOverride);
        if (override != null) {
            Path file = override.resolve(spec.relativePath);
            if (Files.isRegularFile(file)) {
                return new BundledAsset(spec.relativePath, spec.contentType, Files.readAllBytes(file));
            }
        }
        try (InputStream is = SdxWebModelRunner.class.getResourceAsStream(RESOURCE_ROOT + spec.relativePath)) {
            if (is == null) {
                return null;
            }
            return new BundledAsset(spec.relativePath, spec.contentType, readAllBytesCompat(is));
        }
    }

    /** Inspect a {@code .sdz} archive to determine WebGPU plan readiness and `.sdnb` shards. */
    public static SdzInspection inspectSdz(Path sdzPath) {
        if (sdzPath == null || !Files.isRegularFile(sdzPath)) {
            return new SdzInspection(false, false, 0, 0, 0, 0, 0L, 0L);
        }
        long archiveBytes;
        try {
            archiveBytes = Files.size(sdzPath);
        } catch (IOException e) {
            return new SdzInspection(false, false, 0, 0, 0, 0, 0L, 0L);
        }
        boolean hasPlan = false;
        int spv = 0;
        int wgsl = 0;
        int wasm = 0;
        int sdnb = 0;
        long sdnbBytes = 0L;
        try (ZipFile zf = new ZipFile(sdzPath.toFile())) {
            Enumeration<? extends ZipEntry> entries = zf.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                if (e.isDirectory()) {
                    continue;
                }
                String name = e.getName();
                if ("plan.bin".equals(name)) {
                    hasPlan = true;
                } else if (name.endsWith(".spv")) {
                    spv++;
                } else if (name.endsWith(".wgsl")) {
                    wgsl++;
                } else if (name.endsWith(".wasm")) {
                    wasm++;
                } else if (name.endsWith(".sdnb")) {
                    sdnb++;
                    if (e.getSize() > 0) {
                        sdnbBytes += e.getSize();
                    }
                }
            }
            return new SdzInspection(true, hasPlan, spv, wgsl, wasm, sdnb, sdnbBytes, archiveBytes);
        } catch (IOException e) {
            return new SdzInspection(false, false, 0, 0, 0, 0, 0L, archiveBytes);
        }
    }

    /**
     * Package a raw {@code sdxExportWebPlan} directory (and optional source {@code .sdz}
     * carrying {@code .sdnb} weight shards) into an uncompressed ({@link ZipEntry#STORED})
     * browser-ready {@code .sdz}.
     */
    public static Path packageWebSdz(Path exportDir, Path sourceSdz, Path outputSdz)
            throws IOException {
        Objects.requireNonNull(exportDir, "exportDir");
        Objects.requireNonNull(outputSdz, "outputSdz");
        Path planFile = exportDir.resolve("plan.bin");
        if (!Files.isRegularFile(planFile)) {
            throw new IOException("Export directory does not contain plan.bin: " + exportDir);
        }
        if (outputSdz.getParent() != null) {
            Files.createDirectories(outputSdz.getParent());
        }

        Set<String> writtenEntries = new HashSet<>();
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(outputSdz))) {
            zos.setMethod(ZipOutputStream.STORED);

            if (sourceSdz != null && Files.isRegularFile(sourceSdz)) {
                try (ZipFile zf = new ZipFile(sourceSdz.toFile())) {
                    Enumeration<? extends ZipEntry> entries = zf.entries();
                    while (entries.hasMoreElements()) {
                        ZipEntry srcEntry = entries.nextElement();
                        if (srcEntry.isDirectory()) {
                            continue;
                        }
                        String name = srcEntry.getName();
                        if ((name.endsWith(".sdnb") || isCompanionAssetEntry(name))
                                && writtenEntries.add(name)) {
                            writeStoredFromZip(zos, zf, srcEntry, name);
                        }
                    }
                }
            }

            try (Stream<Path> walk = Files.walk(exportDir)) {
                walk.filter(Files::isRegularFile)
                        .sorted()
                        .forEach(file -> {
                            String rel = exportDir.relativize(file).toString().replace('\\', '/');
                            if (writtenEntries.add(rel)) {
                                try {
                                    writeStoredFile(zos, file, rel);
                                } catch (IOException e) {
                                    throw new UncheckedIoWrapper(e);
                                }
                            }
                        });
            } catch (UncheckedIoWrapper wrapped) {
                throw wrapped.cause;
            }

            if (writtenEntries.add("manifest.json")) {
                byte[] manifest = ("{\n  \"target\": \"web-wasm-webgpu\",\n  \"plan\": \"plan.bin\"\n}\n")
                        .getBytes(StandardCharsets.UTF_8);
                writeStoredBytes(zos, "manifest.json", manifest);
            }
        }
        return outputSdz.toAbsolutePath().normalize();
    }

    /** Start serving a WebGPU {@code .sdz} model on {@code host:port} (pass 0 for ephemeral port). */
    public static SdxWebModelRunner serve(
            Path modelSdz, String host, int port, Path assetsDirOverride) throws IOException {
        return startServer(modelSdz, host, port, resolveAssetsDirOverride(assetsDirOverride), null);
    }

    public static SdxWebModelRunner serve(Path modelSdz, int port) throws IOException {
        return serve(modelSdz, "127.0.0.1", port, null);
    }

    /** Package a raw export directory (+ optional source {@code .sdz}) and serve it immediately. */
    public static SdxWebModelRunner serveExport(
            Path exportDir, Path sourceSdz, String host, int port, Path assetsDirOverride)
            throws IOException {
        Path tempDir = Files.createTempDirectory("kompile-sdx-web-");
        Path packaged = packageWebSdz(exportDir, sourceSdz, tempDir.resolve("model-web.sdz"));
        return startServer(packaged, host, port, resolveAssetsDirOverride(assetsDirOverride), tempDir);
    }

    private static SdxWebModelRunner startServer(
            Path modelSdz,
            String host,
            int port,
            Path assetsDirOverride,
            Path tempOwnedDir) throws IOException {
        Objects.requireNonNull(modelSdz, "modelSdz");
        if (!Files.isRegularFile(modelSdz)) {
            throw new IOException("Model .sdz not found: " + modelSdz);
        }
        String bindHost = (host == null || host.isBlank()) ? "127.0.0.1" : host.trim();
        HttpServer server = HttpServer.create(new InetSocketAddress(bindHost, port), 0);
        int actualPort = server.getAddress().getPort();
        SdxWebModelRunner runner = new SdxWebModelRunner(
                server, bindHost, actualPort, modelSdz.toAbsolutePath().normalize(),
                tempOwnedDir, assetsDirOverride);
        server.createContext("/", runner::handleExchange);
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "kompile-sdx-web-http");
            t.setDaemon(true);
            return t;
        }));
        server.start();
        return runner;
    }

    public String url() {
        return "http://" + host + ":" + port + "/";
    }

    public String host() {
        return host;
    }

    public int port() {
        return port;
    }

    public Path modelPath() {
        return modelSdz;
    }

    public boolean openInBrowser() {
        String targetUrl = url();
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String[] cmd;
        if (os.contains("mac")) {
            cmd = new String[]{"open", targetUrl};
        } else if (os.contains("win")) {
            cmd = new String[]{"cmd", "/c", "start", "", targetUrl};
        } else {
            cmd = new String[]{"xdg-open", targetUrl};
        }
        try {
            new ProcessBuilder(cmd).redirectErrorStream(true).start();
            return true;
        } catch (IOException ignored) {
            return false;
        }
    }

    @Override
    public void close() {
        server.stop(0);
        if (tempOwnedDir != null && Files.exists(tempOwnedDir)) {
            try (Stream<Path> walk = Files.walk(tempOwnedDir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                    }
                });
            } catch (IOException ignored) {
            }
        }
    }

    private void handleExchange(HttpExchange exchange) throws IOException {
        try {
            String method = exchange.getRequestMethod();
            if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) {
                sendBytes(exchange, 405, "text/plain; charset=utf-8",
                        "Method Not Allowed".getBytes(StandardCharsets.UTF_8), false);
                return;
            }
            boolean headOnly = "HEAD".equalsIgnoreCase(method);
            String path = exchange.getRequestURI().getPath();
            if (path == null || path.isEmpty()) {
                path = "/";
            }
            if ("/health".equals(path)) {
                sendBytes(exchange, 200, "application/json",
                        "{\"status\":\"ok\"}".getBytes(StandardCharsets.UTF_8), headOnly);
                return;
            }
            if ("/model.sdz".equals(path)) {
                serveModelWithRange(exchange, headOnly);
                return;
            }
            BundledAsset asset = loadBundledAsset(path, assetsDirOverride);
            if (asset == null) {
                sendBytes(exchange, 404, "text/plain; charset=utf-8",
                        "Not Found".getBytes(StandardCharsets.UTF_8), headOnly);
                return;
            }
            sendBytes(exchange, 200, asset.contentType(), asset.bytes(), headOnly);
        } finally {
            exchange.close();
        }
    }

    private void serveModelWithRange(HttpExchange exchange, boolean headOnly) throws IOException {
        long totalLen = Files.size(modelSdz);
        Headers resp = exchange.getResponseHeaders();
        addSubresourceSecurityHeaders(resp);
        resp.set("Content-Type", "application/octet-stream");
        resp.set("Accept-Ranges", "bytes");

        String rangeHeader = exchange.getRequestHeaders().getFirst("Range");
        long start = 0;
        long end = totalLen - 1;
        int status = 200;

        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            String spec = rangeHeader.substring("bytes=".length()).trim();
            int dash = spec.indexOf('-');
            if (dash >= 0) {
                String startPart = spec.substring(0, dash).trim();
                String endPart = spec.substring(dash + 1).trim();
                try {
                    long parsedStart = startPart.isEmpty() ? 0 : Long.parseLong(startPart);
                    long parsedEnd = endPart.isEmpty() ? totalLen - 1 : Math.min(Long.parseLong(endPart), totalLen - 1);
                    if (parsedStart >= 0 && parsedStart <= parsedEnd && parsedStart < totalLen) {
                        start = parsedStart;
                        end = parsedEnd;
                        status = 206;
                        resp.set("Content-Range", "bytes " + start + "-" + end + "/" + totalLen);
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }

        long contentLen = (totalLen == 0) ? 0 : (end - start + 1);
        if (headOnly) {
            resp.set("Content-Length", Long.toString(contentLen));
            exchange.sendResponseHeaders(status, -1);
            return;
        }
        exchange.sendResponseHeaders(status, contentLen);
        try (FileChannel ch = FileChannel.open(modelSdz, StandardOpenOption.READ);
             OutputStream os = exchange.getResponseBody()) {
            ch.position(start);
            ByteBuffer buf = ByteBuffer.allocate(65536);
            long remaining = contentLen;
            while (remaining > 0) {
                buf.clear();
                if (remaining < buf.capacity()) {
                    buf.limit((int) remaining);
                }
                int n = ch.read(buf);
                if (n < 0) {
                    break;
                }
                os.write(buf.array(), 0, n);
                remaining -= n;
            }
        }
    }

    private static void sendBytes(
            HttpExchange exchange, int status, String contentType, byte[] body, boolean headOnly)
            throws IOException {
        Headers resp = exchange.getResponseHeaders();
        if (contentType != null && contentType.toLowerCase(Locale.ROOT).startsWith("text/html")) {
            addDocumentSecurityHeaders(exchange, resp);
        } else {
            addSubresourceSecurityHeaders(resp);
        }
        resp.set("Content-Type", contentType);
        if (headOnly) {
            resp.set("Content-Length", Integer.toString(body.length));
            exchange.sendResponseHeaders(status, -1);
            return;
        }
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(body);
        }
    }

    private static void addDocumentSecurityHeaders(HttpExchange exchange, Headers headers) {
        headers.set("Cache-Control", "no-store");
        if (isTrustworthyOrigin(exchange)) {
            headers.set("Cross-Origin-Opener-Policy", "same-origin");
            headers.set("Cross-Origin-Embedder-Policy", "require-corp");
        }
    }

    private static void addSubresourceSecurityHeaders(Headers headers) {
        headers.set("Cache-Control", "no-store");
        headers.set("Cross-Origin-Resource-Policy", "same-origin");
    }

    private static boolean isTrustworthyOrigin(HttpExchange exchange) {
        if (exchange == null) {
            return true;
        }
        Headers reqHeaders = exchange.getRequestHeaders();
        if (reqHeaders != null) {
            String forwardedProto = reqHeaders.getFirst("X-Forwarded-Proto");
            if (forwardedProto != null && !forwardedProto.isBlank()) {
                String first = forwardedProto.split(",")[0].trim();
                if ("https".equalsIgnoreCase(first)) {
                    return true;
                }
            }
            String forwarded = reqHeaders.getFirst("Forwarded");
            if (forwarded != null && forwarded.toLowerCase(Locale.ROOT).contains("proto=https")) {
                return true;
            }
            String host = reqHeaders.getFirst("X-Forwarded-Host");
            if (host == null || host.isBlank()) {
                host = reqHeaders.getFirst("Host");
            }
            if (host != null && !host.isBlank()) {
                return isLoopbackHost(host);
            }
        }
        InetSocketAddress local = exchange.getLocalAddress();
        return local != null && local.getAddress() != null && local.getAddress().isLoopbackAddress();
    }

    /**
     * Returns true when the given {@code Host} header or hostname refers to a browser-trustworthy
     * loopback origin ({@code localhost}, {@code *.localhost}, {@code 127.0.0.1}, or {@code ::1}).
     */
    public static boolean isLoopbackHost(String rawHost) {
        if (rawHost == null || rawHost.isBlank()) {
            return false;
        }
        String host = rawHost.split(",")[0].trim().toLowerCase(Locale.ROOT);
        if (host.startsWith("[")) {
            int close = host.indexOf(']');
            if (close > 1) {
                host = host.substring(1, close);
            }
        } else {
            int firstColon = host.indexOf(':');
            int lastColon = host.lastIndexOf(':');
            if (firstColon > 0 && firstColon == lastColon) {
                host = host.substring(0, firstColon);
            }
        }
        if (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        return "localhost".equals(host)
                || host.endsWith(".localhost")
                || "127.0.0.1".equals(host)
                || "::1".equals(host)
                || "0:0:0:0:0:0:0:1".equals(host);
    }

    private static String normalizeRoute(String route) {
        if (route == null || route.isEmpty()) {
            return "/";
        }
        return route.startsWith("/") ? route : "/" + route;
    }

    private static Path resolveAssetsDirOverride(Path explicit) {
        if (explicit != null) {
            return explicit;
        }
        String env = System.getenv("SDX_WEB_ASSETS_DIR");
        if (env != null && !env.isBlank()) {
            Path p = Path.of(env.trim());
            if (Files.isDirectory(p)) {
                return p;
            }
        }
        return null;
    }

    private static boolean isCompanionAssetEntry(String entryName) {
        if (entryName == null || entryName.isBlank()) {
            return false;
        }
        String clean = entryName.replace('\\', '/');
        int slash = clean.lastIndexOf('/');
        String base = slash >= 0 ? clean.substring(slash + 1) : clean;
        return "tokenizer.json".equals(base)
                || "tokenizer_config.json".equals(base)
                || "config.json".equals(base)
                || "generation_config.json".equals(base)
                || "special_tokens_map.json".equals(base)
                || "chat_template.jinja".equals(base);
    }

    private static void writeStoredFile(ZipOutputStream zos, Path file, String entryName)
            throws IOException {
        long size = Files.size(file);
        CRC32 crc = new CRC32();
        byte[] buf = new byte[65536];
        try (InputStream is = Files.newInputStream(file)) {
            int n;
            while ((n = is.read(buf)) > 0) {
                crc.update(buf, 0, n);
            }
        }
        ZipEntry entry = new ZipEntry(entryName);
        entry.setMethod(ZipEntry.STORED);
        entry.setSize(size);
        entry.setCompressedSize(size);
        entry.setCrc(crc.getValue());
        zos.putNextEntry(entry);
        try (InputStream is = Files.newInputStream(file)) {
            int n;
            while ((n = is.read(buf)) > 0) {
                zos.write(buf, 0, n);
            }
        }
        zos.closeEntry();
    }

    private static void writeStoredFromZip(
            ZipOutputStream zos, ZipFile zf, ZipEntry srcEntry, String entryName)
            throws IOException {
        long size = srcEntry.getSize();
        long crcVal = srcEntry.getCrc();
        byte[] buf = new byte[65536];
        if (size < 0 || crcVal < 0) {
            CRC32 crc = new CRC32();
            long counted = 0;
            try (InputStream is = zf.getInputStream(srcEntry)) {
                int n;
                while ((n = is.read(buf)) > 0) {
                    crc.update(buf, 0, n);
                    counted += n;
                }
            }
            size = counted;
            crcVal = crc.getValue();
        }
        ZipEntry dst = new ZipEntry(entryName);
        dst.setMethod(ZipEntry.STORED);
        dst.setSize(size);
        dst.setCompressedSize(size);
        dst.setCrc(crcVal);
        zos.putNextEntry(dst);
        try (InputStream is = zf.getInputStream(srcEntry)) {
            int n;
            while ((n = is.read(buf)) > 0) {
                zos.write(buf, 0, n);
            }
        }
        zos.closeEntry();
    }

    private static void writeStoredBytes(ZipOutputStream zos, String entryName, byte[] data)
            throws IOException {
        CRC32 crc = new CRC32();
        crc.update(data);
        ZipEntry entry = new ZipEntry(entryName);
        entry.setMethod(ZipEntry.STORED);
        entry.setSize(data.length);
        entry.setCompressedSize(data.length);
        entry.setCrc(crc.getValue());
        zos.putNextEntry(entry);
        zos.write(data);
        zos.closeEntry();
    }

    private static byte[] readAllBytesCompat(InputStream is) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = is.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static final class AssetSpec {
        final String relativePath;
        final String contentType;

        AssetSpec(String relativePath, String contentType) {
            this.relativePath = relativePath;
            this.contentType = contentType;
        }
    }

    private static final class UncheckedIoWrapper extends RuntimeException {
        final IOException cause;

        UncheckedIoWrapper(IOException cause) {
            super(cause);
            this.cause = cause;
        }
    }
}
