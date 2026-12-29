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

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.common.util.KompileCliLauncher;
import ai.kompile.cli.common.web.SdxWebModelRunner;
import ai.kompile.cli.common.web.WebTlsKeystoreManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

/**
 * Built-in, ML-free WebGPU + WebAssembly browser model runner served directly by the
 * Kompile Web Harness (no extra port, no external tool installs).
 *
 * <p>Serves the auto-bundled {@code sdx_web_runtime_bg.wasm} (with in-browser Naga
 * SPIR-V &rarr; WGSL translation), JS host glue, and HTML UI directly from classpath
 * resources in {@code kompile-cli-common}, alongside HTTP {@code Range}-capable streaming
 * of locally cached {@code .sdz} models.</p>
 */
@RestController
@RequestMapping("/api/agents/chat/sources/local-models/web-runner")
public class HarnessWebModelRunnerController {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final String RUNNER_APP_BASE = "/api/agents/chat/sources/local-models/web-runner/app/";
    private static final String RUNNER_MODEL_BASE = "/api/agents/chat/sources/local-models/web-runner/model?modelId=";
    private static final Set<String> ALLOWED_COMPANION_FILES = Set.of(
            "tokenizer.json",
            "tokenizer_config.json",
            "config.json",
            "generation_config.json",
            "special_tokens_map.json",
            "chat_template.jinja"
    );

    private static final long FINISHED_PREPARE_JOB_TTL_MS = 30 * 60_000L;
    private static final int MAX_DIAGNOSTICS_ENTRIES = 100;

    @FunctionalInterface
    interface PrepareProcessLauncher {
        Process start(List<String> cliArgs) throws IOException;
    }

    private final Path kompileHomeOverride;
    private final PrepareProcessLauncher prepareLauncher;
    private final Map<String, WebModelPrepareJob> prepareJobs = new ConcurrentHashMap<>();
    private final Object diagnosticsLock = new Object();
    private final Deque<ObjectNode> recentDiagnostics = new ArrayDeque<>();
    private boolean diagnosticsHydrated = false;

    @Autowired
    public HarnessWebModelRunnerController() {
        this(null, HarnessWebModelRunnerController::launchViaResolvedCli);
    }

    HarnessWebModelRunnerController(Path kompileHomeOverride) {
        this(kompileHomeOverride, HarnessWebModelRunnerController::launchViaResolvedCli);
    }

    HarnessWebModelRunnerController(Path kompileHomeOverride, PrepareProcessLauncher prepareLauncher) {
        this.kompileHomeOverride = kompileHomeOverride;
        this.prepareLauncher = prepareLauncher != null
                ? prepareLauncher
                : HarnessWebModelRunnerController::launchViaResolvedCli;
    }

    public record PackageWebModelRequest(String exportDir, String sourceModelId, String outputName) { }

    public record PrepareWebModelRequest(String modelId, Boolean allowF16, Boolean allowSubgroups, Boolean force) { }

    @PostMapping("/diagnostics")
    public ObjectNode recordDiagnostics(
            @RequestBody(required = false) JsonNode payload,
            HttpServletRequest request) {
        ObjectNode entry = MAPPER.createObjectNode();
        if (payload != null && payload.isObject()) {
            payload.fields().forEachRemaining(f -> entry.set(f.getKey(), f.getValue()));
        } else if (payload != null && !payload.isNull()) {
            entry.set("payload", payload);
        }
        long nowMs = System.currentTimeMillis();
        entry.put("receivedAt", Instant.ofEpochMilli(nowMs).toString());
        entry.put("receivedAtMs", nowMs);
        String clientAddr = extractClientAddress(request);
        if (clientAddr != null && !clientAddr.isBlank()) {
            entry.put("remoteAddr", clientAddr);
        }
        String ua = request != null ? request.getHeader("User-Agent") : null;
        if (ua != null && !ua.isBlank()) {
            entry.put("userAgent", ua.length() > 512 ? ua.substring(0, 512) : ua);
        }

        Path logPath = diagnosticsLogPath();
        int count;
        synchronized (diagnosticsLock) {
            hydrateDiagnosticsIfNeededLocked(logPath);
            recentDiagnostics.addFirst(entry);
            while (recentDiagnostics.size() > MAX_DIAGNOSTICS_ENTRIES) {
                recentDiagnostics.removeLast();
            }
            count = recentDiagnostics.size();
            try {
                if (logPath.getParent() != null) {
                    Files.createDirectories(logPath.getParent());
                }
                String line = MAPPER.writeValueAsString(entry) + "\n";
                Files.writeString(
                        logPath,
                        line,
                        StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE,
                        StandardOpenOption.APPEND);
            } catch (IOException ignored) {
                // Keep in-memory diagnostics available even if log disk write fails.
            }
        }

        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("count", count);
        out.put("logPath", logPath.toString());
        return out;
    }

    @GetMapping("/diagnostics")
    public ObjectNode listDiagnostics(@RequestParam(value = "limit", required = false) Integer limit) {
        int cap = limit == null ? 25 : Math.max(1, Math.min(limit, MAX_DIAGNOSTICS_ENTRIES));
        Path logPath = diagnosticsLogPath();
        List<ObjectNode> snapshot;
        int total;
        synchronized (diagnosticsLock) {
            hydrateDiagnosticsIfNeededLocked(logPath);
            total = recentDiagnostics.size();
            snapshot = new ArrayList<>(Math.min(cap, total));
            for (ObjectNode node : recentDiagnostics) {
                if (snapshot.size() >= cap) {
                    break;
                }
                snapshot.add(node);
            }
        }
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("count", snapshot.size());
        out.put("totalStored", total);
        out.put("logPath", logPath.toString());
        ArrayNode arr = out.putArray("entries");
        for (ObjectNode node : snapshot) {
            arr.add(node);
        }
        return out;
    }

    private Path diagnosticsLogPath() {
        return resolveHome().resolve("logs").resolve("webgpu-diagnostics.jsonl");
    }

    private void hydrateDiagnosticsIfNeededLocked(Path logPath) {
        if (diagnosticsHydrated) {
            return;
        }
        diagnosticsHydrated = true;
        if (!Files.isRegularFile(logPath)) {
            return;
        }
        try {
            List<String> lines = Files.readAllLines(logPath, StandardCharsets.UTF_8);
            int start = Math.max(0, lines.size() - MAX_DIAGNOSTICS_ENTRIES);
            for (int i = start; i < lines.size(); i++) {
                String line = lines.get(i).trim();
                if (line.isEmpty() || !line.startsWith("{")) {
                    continue;
                }
                try {
                    JsonNode parsed = MAPPER.readTree(line);
                    if (parsed instanceof ObjectNode obj) {
                        recentDiagnostics.addFirst(obj);
                    }
                } catch (IOException ignored) {
                    // Ignore malformed lines.
                }
            }
            while (recentDiagnostics.size() > MAX_DIAGNOSTICS_ENTRIES) {
                recentDiagnostics.removeLast();
            }
        } catch (IOException ignored) {
            // Best-effort hydration on restart.
        }
    }

    private static String extractClientAddress(HttpServletRequest request) {
        if (request == null) {
            return "";
        }
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            int comma = forwarded.indexOf(',');
            return (comma >= 0 ? forwarded.substring(0, comma) : forwarded).trim();
        }
        String remote = request.getRemoteAddr();
        return remote != null ? remote.trim() : "";
    }

    @GetMapping("/status")
    public ObjectNode status() {
        Path home = resolveHome();
        ObjectNode out = MAPPER.createObjectNode();
        boolean wasmReady = SdxWebModelRunner.isBundledWasmAvailable();
        long wasmBytes = SdxWebModelRunner.bundledWasmByteSize(null);
        out.put("ok", true);
        out.put("bundledWasmAvailable", wasmReady);
        out.put("bundledWasmBytes", wasmBytes);
        out.put("spirvInBrowserCompiler", true);
        out.put("runnerAppUrl", RUNNER_APP_BASE);

        Map<String, Path> discovered = discoverSdzModels(home);
        ArrayNode models = out.putArray("models");
        int webReady = 0;
        for (Map.Entry<String, Path> entry : discovered.entrySet()) {
            SdxWebModelRunner.SdzInspection info = SdxWebModelRunner.inspectSdz(entry.getValue());
            if (!info.validZip()) {
                continue;
            }
            if (info.hasWebPlan()) {
                webReady++;
            }
            String id = entry.getKey();
            String encodedId = URLEncoder.encode(id, StandardCharsets.UTF_8);
            String modelUrl = RUNNER_MODEL_BASE + encodedId;
            String launchUrl = RUNNER_APP_BASE + "?model=" + URLEncoder.encode(modelUrl, StandardCharsets.UTF_8);

            ObjectNode node = models.addObject();
            node.put("id", id);
            node.put("hasWebPlan", info.hasWebPlan());
            node.put("shaderFormat", info.shaderFormat());
            node.put("spirvShaderCount", info.spirvShaderCount());
            node.put("wgslShaderCount", info.wgslShaderCount());
            node.put("wasmKernelCount", info.wasmKernelCount());
            node.put("sdnbShardCount", info.sdnbShardCount());
            node.put("sdnbTotalBytes", info.sdnbTotalBytes());
            node.put("archiveBytes", info.archiveBytes());
            node.put("modelUrl", modelUrl);
            node.put("launchUrl", launchUrl);
        }
        out.put("totalSdzModels", models.size());
        out.put("webReadyModels", webReady);
        return out;
    }

    @GetMapping("/tls/status")
    public ObjectNode tlsStatus() {
        WebTlsKeystoreManager.TlsStatus status = WebTlsKeystoreManager.inspectStatus(resolveHome(), false);
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("tlsConfigured", status.tlsConfigured());
        out.put("mode", status.mode().name());
        out.put("browserTrustedByDefault", status.browserTrustedByDefault());
        out.put("caCertAvailable", status.caCertAvailable());
        out.put("caTrustedOnHost", status.caCertAvailable()
                && WebTlsKeystoreManager.isLocalRootCaTrustedBySystem(status.caCertPath()));
        String tlsBase = "/api/agents/chat/sources/local-models/web-runner/tls";
        out.put("caDownloadUrl", tlsBase + "/ca.crt");
        ObjectNode installers = out.putObject("installers");
        installers.put("pemUrl", tlsBase + "/ca.crt");
        installers.put("windowsAndroidCerUrl", tlsBase + "/kompile-root-ca.cer");
        installers.put("appleMobileConfigUrl", tlsBase + "/kompile-ca.mobileconfig");
        installers.put("linuxScriptUrl", tlsBase + "/install-ca.sh");
        if (status.caCertPath() != null) {
            out.put("caCertPath", status.caCertPath().toString());
        }
        if (status.caSubject() != null) {
            out.put("caSubject", status.caSubject());
        }
        if (status.caFingerprintSha256() != null) {
            out.put("caFingerprintSha256", status.caFingerprintSha256());
        }
        if (status.leafSubject() != null) {
            out.put("leafSubject", status.leafSubject());
        }
        if (status.leafIssuer() != null) {
            out.put("leafIssuer", status.leafIssuer());
        }
        if (status.leafNotBefore() != null) {
            out.put("leafNotBefore", status.leafNotBefore());
        }
        if (status.leafNotAfter() != null) {
            out.put("leafNotAfter", status.leafNotAfter());
        }
        out.put("leafValidityDays", status.leafValidityDays());
        out.put("leafNeedsUpgrade", status.leafNeedsUpgrade());
        ArrayNode sans = out.putArray("leafSans");
        for (String san : status.leafSans()) {
            sans.add(san);
        }
        if (status.tailscaleDns() != null) {
            out.put("tailscaleDns", status.tailscaleDns());
        }
        if (status.tailscaleHint() != null) {
            out.put("tailscaleHint", status.tailscaleHint());
        }
        ObjectNode commands = out.putObject("trustCommands");
        for (Map.Entry<String, String> entry : status.trustCommands().entrySet()) {
            commands.put(entry.getKey(), entry.getValue());
        }
        return out;
    }

    @RequestMapping(value = "/tls/ca.crt", method = {RequestMethod.GET, RequestMethod.HEAD})
    public ResponseEntity<byte[]> downloadLocalRootCa(HttpMethod method) {
        Path caCert = WebTlsKeystoreManager.rootCaCertPath(resolveHome());
        if (!Files.isRegularFile(caCert)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Kompile local Root CA certificate not found");
        }
        try {
            byte[] bytes = Files.readAllBytes(caCert);
            String pem = new String(bytes, StandardCharsets.UTF_8);
            if (!pem.contains("BEGIN CERTIFICATE") || pem.contains("PRIVATE KEY")) {
                throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Invalid local Root CA certificate file");
            }
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.parseMediaType("application/x-x509-ca-cert"));
            headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"kompile-root-ca.crt\"");
            headers.setCacheControl("no-cache");
            headers.setContentLength(bytes.length);
            if (method == HttpMethod.HEAD) {
                return ResponseEntity.ok().headers(headers).build();
            }
            return ResponseEntity.ok().headers(headers).body(bytes);
        } catch (ResponseStatusException e) {
            throw e;
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Unable to read local Root CA certificate", e);
        }
    }

    @RequestMapping(value = "/tls/kompile-root-ca.cer", method = {RequestMethod.GET, RequestMethod.HEAD})
    public ResponseEntity<byte[]> downloadLocalRootCaDer(HttpMethod method) {
        Path caCert = WebTlsKeystoreManager.rootCaCertPath(resolveHome());
        if (!Files.isRegularFile(caCert)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Kompile local Root CA certificate not found");
        }
        var parsed = WebTlsKeystoreManager.readPemCertificate(caCert);
        if (parsed == null) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Invalid local Root CA certificate file");
        }
        try {
            byte[] der = WebTlsKeystoreManager.buildDerCertificate(parsed);
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.parseMediaType("application/pkix-cert"));
            headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"kompile-root-ca.cer\"");
            headers.setCacheControl("no-cache");
            headers.setContentLength(der.length);
            return method == HttpMethod.HEAD
                    ? ResponseEntity.ok().headers(headers).build()
                    : ResponseEntity.ok().headers(headers).body(der);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Unable to encode local Root CA DER", e);
        }
    }

    @RequestMapping(value = "/tls/kompile-ca.mobileconfig", method = {RequestMethod.GET, RequestMethod.HEAD})
    public ResponseEntity<byte[]> downloadAppleMobileConfig(HttpMethod method) {
        Path caCert = WebTlsKeystoreManager.rootCaCertPath(resolveHome());
        if (!Files.isRegularFile(caCert)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Kompile local Root CA certificate not found");
        }
        var parsed = WebTlsKeystoreManager.readPemCertificate(caCert);
        if (parsed == null) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Invalid local Root CA certificate file");
        }
        try {
            byte[] bytes = WebTlsKeystoreManager.buildAppleMobileConfig(parsed).getBytes(StandardCharsets.UTF_8);
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.parseMediaType("application/x-apple-aspen-config"));
            headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"kompile-ca.mobileconfig\"");
            headers.setCacheControl("no-cache");
            headers.setContentLength(bytes.length);
            return method == HttpMethod.HEAD
                    ? ResponseEntity.ok().headers(headers).build()
                    : ResponseEntity.ok().headers(headers).body(bytes);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Unable to build Apple mobileconfig", e);
        }
    }

    @RequestMapping(value = "/tls/install-ca.sh", method = {RequestMethod.GET, RequestMethod.HEAD})
    public ResponseEntity<byte[]> downloadLinuxInstallScript(HttpMethod method) {
        Path caCert = WebTlsKeystoreManager.rootCaCertPath(resolveHome());
        if (!Files.isRegularFile(caCert)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Kompile local Root CA certificate not found");
        }
        try {
            String pem = Files.readString(caCert, StandardCharsets.UTF_8);
            if (!pem.contains("BEGIN CERTIFICATE") || pem.contains("PRIVATE KEY")) {
                throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Invalid local Root CA certificate file");
            }
            WebTlsKeystoreManager.TlsStatus status = WebTlsKeystoreManager.inspectStatus(resolveHome(), false);
            byte[] bytes = WebTlsKeystoreManager.buildLinuxInstallScript(pem, status.caFingerprintSha256())
                    .getBytes(StandardCharsets.UTF_8);
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.parseMediaType("text/x-shellscript; charset=utf-8"));
            headers.set(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"install-kompile-ca.sh\"");
            headers.setCacheControl("no-cache");
            headers.setContentLength(bytes.length);
            return method == HttpMethod.HEAD
                    ? ResponseEntity.ok().headers(headers).build()
                    : ResponseEntity.ok().headers(headers).body(bytes);
        } catch (ResponseStatusException e) {
            throw e;
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Unable to build Linux CA install script", e);
        }
    }

    @RequestMapping(value = {"/app", "/app/", "/app/index.html"}, method = {RequestMethod.GET, RequestMethod.HEAD})
    public ResponseEntity<byte[]> appIndex(HttpServletRequest request) {
        return serveBundledAsset("/index.html", true, request);
    }

    ResponseEntity<byte[]> appIndex() {
        return appIndex(null);
    }

    @RequestMapping(value = "/app/sdx-web-host.js", method = {RequestMethod.GET, RequestMethod.HEAD})
    public ResponseEntity<byte[]> appHostJs() {
        return serveBundledAsset("/sdx-web-host.js", false, null);
    }

    @RequestMapping(value = "/app/pkg/sdx_web_runtime.js", method = {RequestMethod.GET, RequestMethod.HEAD})
    public ResponseEntity<byte[]> appPkgJs() {
        return serveBundledAsset("/pkg/sdx_web_runtime.js", false, null);
    }

    @RequestMapping(value = "/app/pkg/sdx_web_runtime_bg.wasm", method = {RequestMethod.GET, RequestMethod.HEAD})
    public ResponseEntity<byte[]> appPkgWasm() {
        return serveBundledAsset("/pkg/sdx_web_runtime_bg.wasm", false, null);
    }

    @RequestMapping(value = "/model", method = {RequestMethod.GET, RequestMethod.HEAD})
    public ResponseEntity<Resource> serveModel(
            @RequestParam("modelId") String modelId,
            @RequestHeader(value = HttpHeaders.RANGE, required = false) String rangeHeader,
            HttpMethod method) {
        if (modelId == null || modelId.isBlank() || modelId.contains("..") || modelId.contains("\\")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid modelId");
        }
        Path modelPath = resolveModelPath(resolveHome(), modelId.trim());
        if (modelPath == null || !Files.isRegularFile(modelPath)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Local .sdz model not found: " + modelId);
        }

        try {
            long totalLen = Files.size(modelPath);
            long lastModifiedMillis = Files.getLastModifiedTime(modelPath).toMillis();
            long start = 0L;
            long end = totalLen > 0 ? totalLen - 1 : 0L;
            HttpStatus status = HttpStatus.OK;

            if (rangeHeader != null && rangeHeader.startsWith("bytes=") && totalLen > 0) {
                String spec = rangeHeader.substring("bytes=".length()).trim();
                int dash = spec.indexOf('-');
                if (dash >= 0) {
                    String sPart = spec.substring(0, dash).trim();
                    String ePart = spec.substring(dash + 1).trim();
                    try {
                        long parsedStart = sPart.isEmpty() ? 0L : Long.parseLong(sPart);
                        long parsedEnd = ePart.isEmpty() ? totalLen - 1 : Math.min(Long.parseLong(ePart), totalLen - 1);
                        if (parsedStart >= 0 && parsedStart <= parsedEnd && parsedStart < totalLen) {
                            start = parsedStart;
                            end = parsedEnd;
                            status = HttpStatus.PARTIAL_CONTENT;
                        }
                    } catch (NumberFormatException ignored) {
                    }
                }
            }

            long length = totalLen == 0 ? 0L : (end - start + 1);

            HttpHeaders headers = subresourceSecurityHeaders();
            headers.setContentType(MediaType.APPLICATION_OCTET_STREAM);
            headers.set(HttpHeaders.ACCEPT_RANGES, "bytes");
            headers.setLastModified(lastModifiedMillis);
            headers.setETag("\"" + totalLen + "-" + lastModifiedMillis + "\"");
            headers.setContentLength(length);
            if (status == HttpStatus.PARTIAL_CONTENT) {
                headers.set(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + end + "/" + totalLen);
            }
            if (HttpMethod.HEAD.equals(method)) {
                return new ResponseEntity<>(null, headers, status);
            }
            final Path targetFile = modelPath;
            final long sliceStart = start;
            final long sliceLength = length;
            InputStream sliceStream = new FileRangeInputStream(targetFile, sliceStart, sliceLength);
            Resource body = new InputStreamResource(sliceStream) {
                @Override
                public long contentLength() {
                    return sliceLength;
                }
            };
            return new ResponseEntity<>(body, headers, status);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage(), e);
        }
    }

    /**
     * Serve an allowlisted companion asset ({@code tokenizer.json}, {@code tokenizer_config.json},
     * {@code config.json}, {@code generation_config.json}, etc.) located beside a local {@code .sdz}
     * model so the in-browser WebGPU chat engine can tokenize and format chat prompts even when
     * companion JSON files are stored next to the archive rather than embedded inside it.
     */
    @RequestMapping(value = "/companion", method = {RequestMethod.GET, RequestMethod.HEAD})
    public ResponseEntity<byte[]> serveCompanion(
            @RequestParam("modelId") String modelId,
            @RequestParam("file") String file,
            HttpMethod method) {
        if (modelId == null || modelId.isBlank() || modelId.contains("..") || modelId.contains("\\")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid modelId");
        }
        String cleanFile = file == null ? "" : file.trim();
        if (!ALLOWED_COMPANION_FILES.contains(cleanFile)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unsupported companion file: " + cleanFile);
        }
        Path modelPath = resolveModelPath(resolveHome(), modelId.trim());
        if (modelPath == null || !Files.isRegularFile(modelPath)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Local .sdz model not found: " + modelId);
        }
        Path parentDir = modelPath.getParent();
        Path companion = parentDir != null ? parentDir.resolve(cleanFile).normalize() : null;
        if (companion == null || !companion.startsWith(parentDir) || !Files.isRegularFile(companion)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Companion file not found: " + cleanFile);
        }
        try {
            long size = Files.size(companion);
            HttpHeaders headers = subresourceSecurityHeaders();
            headers.setContentType(cleanFile.endsWith(".json")
                    ? MediaType.APPLICATION_JSON
                    : MediaType.TEXT_PLAIN);
            headers.setContentLength(size);
            if (HttpMethod.HEAD.equals(method)) {
                return new ResponseEntity<>(null, headers, HttpStatus.OK);
            }
            return new ResponseEntity<>(Files.readAllBytes(companion), headers, HttpStatus.OK);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage(), e);
        }
    }

    @PostMapping("/package")
    public ObjectNode packageModel(@RequestBody PackageWebModelRequest req) {
        if (req == null || req.exportDir() == null || req.exportDir().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "exportDir is required");
        }
        Path home = resolveHome();
        Path exportDir = Path.of(req.exportDir().trim()).toAbsolutePath().normalize();
        if (!Files.isDirectory(exportDir) || !Files.isRegularFile(exportDir.resolve("plan.bin"))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "exportDir must contain plan.bin");
        }
        Path sourceSdz = null;
        if (req.sourceModelId() != null && !req.sourceModelId().isBlank()) {
            sourceSdz = discoverSdzModels(home).get(req.sourceModelId().trim());
        }
        String rawName = (req.outputName() != null && !req.outputName().isBlank())
                ? req.outputName().trim().replaceAll("[^A-Za-z0-9._-]", "_")
                : exportDir.getFileName().toString().replaceAll("[^A-Za-z0-9._-]", "_");
        if (!rawName.endsWith(".sdz")) {
            rawName = rawName + ".sdz";
        }
        Path outSdz = home.resolve("models").resolve("web").resolve(rawName);
        try {
            Path written = SdxWebModelRunner.packageWebSdz(exportDir, sourceSdz, outSdz);
            SdxWebModelRunner.SdzInspection info = SdxWebModelRunner.inspectSdz(written);
            String modelId = "web/" + rawName.substring(0, rawName.length() - 4);
            String modelUrl = RUNNER_MODEL_BASE + URLEncoder.encode(modelId, StandardCharsets.UTF_8);
            String launchUrl = RUNNER_APP_BASE + "?model=" + URLEncoder.encode(modelUrl, StandardCharsets.UTF_8);

            ObjectNode out = MAPPER.createObjectNode();
            out.put("ok", true);
            out.put("id", modelId);
            out.put("outputPath", written.toString());
            out.put("hasWebPlan", info.hasWebPlan());
            out.put("shaderFormat", info.shaderFormat());
            out.put("archiveBytes", info.archiveBytes());
            out.put("modelUrl", modelUrl);
            out.put("launchUrl", launchUrl);
            return out;
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage(), e);
        }
    }

    /**
     * Prepare a local {@code .sdz} model for in-browser WebGPU + WebAssembly execution.
     *
     * <p>If the model already embeds {@code plan.bin} (or an up-to-date compiled web bundle already
     * exists under {@code ~/.kompile/models/web/}), returns {@code status: "ready"} immediately.
     * Otherwise starts (or joins an in-flight) asynchronous compilation subprocess whose live
     * progress streams over {@code GET /web-runner/prepare/{jobId}/stream}.</p>
     */
    @PostMapping("/prepare")
    public ObjectNode prepareModel(@RequestBody PrepareWebModelRequest req) {
        if (req == null || req.modelId() == null || req.modelId().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "modelId is required");
        }
        String cleanId = req.modelId().trim();
        if (cleanId.contains("..") || cleanId.contains("\\")) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid modelId");
        }
        boolean allowF16 = Boolean.TRUE.equals(req.allowF16());
        boolean allowSubgroups = Boolean.TRUE.equals(req.allowSubgroups());
        boolean force = Boolean.TRUE.equals(req.force());

        Path home = resolveHome();
        Path sourceSdz = resolveModelPath(home, cleanId);
        if (sourceSdz == null || !Files.isRegularFile(sourceSdz)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Local .sdz model not found: " + cleanId);
        }

        SdxWebModelRunner.SdzInspection srcInfo = SdxWebModelRunner.inspectSdz(sourceSdz);
        if (!srcInfo.validZip()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Local model is not a valid .sdz archive: " + cleanId);
        }
        if (srcInfo.hasWebPlan() && !force) {
            return buildImmediateReadySnapshot(cleanId, cleanId, sourceSdz, srcInfo);
        }

        String slug = defaultWebSlug(cleanId, sourceSdz);
        String defaultReadyId = "web/" + slug + "/model";
        Path defaultOutPath = home.resolve("models").resolve("web").resolve(slug).resolve("model.sdz")
                .toAbsolutePath().normalize();
        if (!force && Files.isRegularFile(defaultOutPath) && isUpToDate(defaultOutPath, sourceSdz)) {
            SdxWebModelRunner.SdzInspection cached = SdxWebModelRunner.inspectSdz(defaultOutPath);
            if (cached.hasWebPlan()) {
                return buildImmediateReadySnapshot(cleanId, defaultReadyId, defaultOutPath, cached);
            }
        }

        pruneExpiredPrepareJobs();
        if (!force) {
            for (WebModelPrepareJob existing : prepareJobs.values()) {
                if (existing.isActive() && existing.modelId.equalsIgnoreCase(cleanId)) {
                    return existing.toSnapshot();
                }
            }
        }

        String jobId = "webprep-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        WebModelPrepareJob job = new WebModelPrepareJob(jobId, cleanId, defaultReadyId, defaultOutPath);
        prepareJobs.put(jobId, job);

        List<String> cliArgs = new ArrayList<>();
        cliArgs.add("local-models");
        cliArgs.add("web-compile");
        cliArgs.add(cleanId);
        cliArgs.add("--output");
        cliArgs.add(defaultOutPath.toString());
        cliArgs.add("--progress-jsonl");
        cliArgs.add("--json");
        if (allowF16) {
            cliArgs.add("--allow-f16");
        }
        if (allowSubgroups) {
            cliArgs.add("--allow-subgroups");
        }
        if (force) {
            cliArgs.add("--force");
        }

        Thread worker = new Thread(() -> runPrepareJob(job, cliArgs), "kompile-web-prepare-" + jobId);
        worker.setDaemon(true);
        worker.start();
        return job.toSnapshot();
    }

    @GetMapping("/prepare")
    public ObjectNode listPrepareJobs() {
        pruneExpiredPrepareJobs();
        List<WebModelPrepareJob> ordered = new ArrayList<>(prepareJobs.values());
        ordered.sort(Comparator.comparing(WebModelPrepareJob::isActive).reversed()
                .thenComparing(Comparator.comparingLong((WebModelPrepareJob j) -> j.startedAtMs).reversed()));
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        ArrayNode arr = out.putArray("jobs");
        for (WebModelPrepareJob job : ordered) {
            arr.add(job.toSnapshot());
        }
        return out;
    }

    @GetMapping("/prepare/{jobId}")
    public ObjectNode getPrepareJob(@PathVariable("jobId") String jobId) {
        WebModelPrepareJob job = findPrepareJob(jobId);
        if (job == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "WebGPU compile job not found: " + jobId);
        }
        return job.toSnapshot();
    }

    @GetMapping(value = "/prepare/{jobId}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamPrepareJob(@PathVariable("jobId") String jobId) {
        SseEmitter emitter = new SseEmitter(0L);
        WebModelPrepareJob job = findPrepareJob(jobId);
        if (job == null) {
            try {
                ObjectNode err = MAPPER.createObjectNode()
                        .put("ok", false)
                        .put("jobId", jobId == null ? "" : jobId)
                        .put("status", "not_found")
                        .put("error", "WebGPU compile job not found: " + jobId);
                emitter.send(SseEmitter.event().name("error").data(err));
            } catch (IOException ignored) {
            } finally {
                emitter.complete();
            }
            return emitter;
        }
        emitter.onCompletion(() -> job.emitters.remove(emitter));
        emitter.onTimeout(() -> {
            job.emitters.remove(emitter);
            emitter.complete();
        });
        emitter.onError(ex -> job.emitters.remove(emitter));

        job.emitters.add(emitter);
        try {
            emitter.send(SseEmitter.event().name(job.sseEventName()).data(job.toSnapshot()));
            if (!job.isActive()) {
                job.emitters.remove(emitter);
                emitter.complete();
            }
        } catch (IOException ignored) {
            job.emitters.remove(emitter);
            emitter.complete();
        }
        return emitter;
    }

    @PostMapping("/prepare/{jobId}/cancel")
    public ObjectNode cancelPrepareJob(@PathVariable("jobId") String jobId) {
        WebModelPrepareJob job = findPrepareJob(jobId);
        if (job == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "WebGPU compile job not found: " + jobId);
        }
        if (job.isActive()) {
            job.markCancelled();
            Process proc = job.process.getAndSet(null);
            if (proc != null) {
                terminateProcessTree(proc);
            }
            job.broadcast();
        }
        return job.toSnapshot();
    }

    private void runPrepareJob(WebModelPrepareJob job, List<String> cliArgs) {
        Process proc = null;
        StringBuilder stderrBuf = new StringBuilder();
        try {
            job.updateProgress("starting", 4, "Starting WebGPU/WASM compilation for " + job.modelId + "…");
            job.broadcast();
            proc = prepareLauncher.start(cliArgs);
            job.process.set(proc);
            if ("cancelled".equals(job.status)) {
                terminateProcessTree(proc);
                return;
            }
            final Process activeProc = proc;
            Thread errThread = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(activeProc.getErrorStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (stderrBuf.length() < 65_536) {
                            stderrBuf.append(line).append('\n');
                        }
                    }
                } catch (IOException ignored) {
                }
            }, "kompile-web-prepare-err-" + job.jobId);
            errThread.setDaemon(true);
            errThread.start();

            boolean sawTerminal = false;
            String reportedError = null;
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if ("cancelled".equals(job.status)) {
                        break;
                    }
                    String trimmed = line.trim();
                    if (trimmed.isEmpty()) {
                        continue;
                    }
                    if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
                        try {
                            JsonNode node = MAPPER.readTree(trimmed);
                            if (node.isObject()) {
                                String type = node.path("type").asText("").toLowerCase(Locale.ROOT);
                                if ("done".equals(type) || "complete".equals(type)) {
                                    String readyId = node.path("readyModelId").asText(job.readyModelId);
                                    String outPath = node.path("outputPath").asText(job.outputPath.toString());
                                    int spv = node.path("spirvShaderCount").asInt(0);
                                    long archiveBytes = node.path("archiveBytes").asLong(0L);
                                    String msg = node.path("message").asText("Compiled WebGPU/WASM plan");
                                    job.markReady(readyId, outPath, spv, archiveBytes, msg);
                                    job.broadcast();
                                    sawTerminal = true;
                                } else if ("error".equals(type)) {
                                    reportedError = node.path("error").asText(node.path("message").asText(""));
                                } else {
                                    String stage = node.path("stage").asText(job.stage);
                                    int progress = node.path("progress").asInt(job.progress);
                                    String msg = node.path("message").asText(job.message);
                                    job.updateProgress(stage, progress, msg);
                                    job.broadcast();
                                }
                                continue;
                            }
                        } catch (Exception ignored) {
                        }
                    }
                }
            }

            int exitCode = proc.waitFor();
            errThread.join(3000L);
            job.process.compareAndSet(proc, null);
            if ("cancelled".equals(job.status)) {
                return;
            }
            if (sawTerminal) {
                return;
            }
            if (exitCode == 0 && Files.isRegularFile(job.outputPath)) {
                SdxWebModelRunner.SdzInspection info = SdxWebModelRunner.inspectSdz(job.outputPath);
                if (info.hasWebPlan()) {
                    job.markReady(job.readyModelId, job.outputPath.toString(),
                            info.spirvShaderCount(), info.archiveBytes(),
                            "Compiled WebGPU/WASM plan (" + info.spirvShaderCount() + " SPIR-V shaders)");
                    job.broadcast();
                    return;
                }
            }
            String errMsg = (reportedError != null && !reportedError.isBlank())
                    ? reportedError
                    : extractTailLine(stderrBuf.toString());
            if (errMsg.isBlank()) {
                errMsg = "WebGPU/WASM compilation failed (exit " + exitCode + ")";
            }
            job.markFailed(errMsg);
            job.broadcast();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            if (!"cancelled".equals(job.status)) {
                job.markFailed("WebGPU compilation interrupted");
                job.broadcast();
            }
        } catch (Exception e) {
            if (!"cancelled".equals(job.status)) {
                String msg = e.getMessage() != null && !e.getMessage().isBlank()
                        ? e.getMessage()
                        : e.getClass().getSimpleName();
                job.markFailed(msg);
                job.broadcast();
            }
        } finally {
            if (proc != null) {
                job.process.compareAndSet(proc, null);
            }
        }
    }

    private WebModelPrepareJob findPrepareJob(String jobId) {
        if (jobId == null || jobId.isBlank() || jobId.contains("..") || jobId.contains("/") || jobId.contains("\\")) {
            return null;
        }
        return prepareJobs.get(jobId.trim());
    }

    private void pruneExpiredPrepareJobs() {
        long cutoff = System.currentTimeMillis() - FINISHED_PREPARE_JOB_TTL_MS;
        prepareJobs.entrySet().removeIf(e -> !e.getValue().isActive() && e.getValue().finishedAtMs > 0
                && e.getValue().finishedAtMs < cutoff);
    }

    private static ObjectNode buildImmediateReadySnapshot(
            String requestedModelId,
            String readyModelId,
            Path resolvedPath,
            SdxWebModelRunner.SdzInspection info) {
        ObjectNode out = MAPPER.createObjectNode();
        out.put("ok", true);
        out.put("status", "ready");
        out.put("active", false);
        out.put("alreadyReady", true);
        out.put("stage", "ready");
        out.put("progress", 100);
        out.put("modelId", requestedModelId);
        out.put("readyModelId", readyModelId);
        out.put("outputPath", resolvedPath.toAbsolutePath().normalize().toString());
        out.put("spirvShaderCount", info.spirvShaderCount());
        out.put("wgslShaderCount", info.wgslShaderCount());
        out.put("archiveBytes", info.archiveBytes());
        out.put("message", "WebGPU plan already compiled");
        return out;
    }

    private static String defaultWebSlug(String modelId, Path sourceSdz) {
        String raw = (modelId != null && !modelId.isBlank())
                ? modelId.trim()
                : (sourceSdz != null ? sourceSdz.getFileName().toString() : "model");
        if (raw.startsWith("web/")) {
            raw = raw.substring("web/".length());
        }
        if (raw.endsWith("/model")) {
            raw = raw.substring(0, raw.length() - "/model".length());
        }
        if (raw.toLowerCase(Locale.ROOT).endsWith(".sdz")) {
            raw = raw.substring(0, raw.length() - 4);
        }
        String slug = raw.replace('/', '-').replace('\\', '-').replaceAll("[^A-Za-z0-9._-]", "_");
        while (slug.startsWith(".") || slug.startsWith("-") || slug.startsWith("_")) {
            slug = slug.substring(1);
        }
        return slug.isEmpty() ? "model" : slug;
    }

    private static boolean isUpToDate(Path dst, Path src) {
        try {
            FileTime dstTime = Files.getLastModifiedTime(dst);
            FileTime srcTime = Files.getLastModifiedTime(src);
            return dstTime.compareTo(srcTime) >= 0;
        } catch (IOException ignored) {
            return false;
        }
    }

    private static String extractTailLine(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        String[] lines = text.trim().split("\\r?\\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            String l = lines[i].trim();
            if (!l.isEmpty() && !l.startsWith("at ")) {
                return l;
            }
        }
        return lines[lines.length - 1].trim();
    }

    private static void terminateProcessTree(Process proc) {
        try {
            proc.descendants().forEach(ProcessHandle::destroyForcibly);
        } catch (Exception ignored) {
        }
        try {
            proc.destroyForcibly();
        } catch (Exception ignored) {
        }
    }

    private static Process launchViaResolvedCli(List<String> cliArgs) throws IOException {
        List<String> fullCmd = new ArrayList<>(KompileCliLauncher.resolve());
        fullCmd.addAll(cliArgs);
        return new ProcessBuilder(fullCmd).start();
    }

    private static final class WebModelPrepareJob {
        final String jobId;
        final String modelId;
        final Path outputPath;
        final long startedAtMs;
        final CopyOnWriteArrayList<SseEmitter> emitters = new CopyOnWriteArrayList<>();
        final AtomicReference<Process> process = new AtomicReference<>();

        volatile String status = "compiling";
        volatile String stage = "queued";
        volatile int progress = 2;
        volatile String message;
        volatile String readyModelId;
        volatile String resolvedOutputPath;
        volatile int spirvShaderCount;
        volatile long archiveBytes;
        volatile String error;
        volatile long updatedAtMs;
        volatile long finishedAtMs;

        WebModelPrepareJob(String jobId, String modelId, String readyModelId, Path outputPath) {
            this.jobId = jobId;
            this.modelId = modelId;
            this.readyModelId = readyModelId;
            this.outputPath = outputPath;
            this.resolvedOutputPath = outputPath.toString();
            this.startedAtMs = System.currentTimeMillis();
            this.updatedAtMs = this.startedAtMs;
            this.message = "Queued WebGPU/WASM compilation for " + modelId + "…";
        }

        boolean isActive() {
            return "compiling".equals(status);
        }

        synchronized void updateProgress(String stage, int progress, String message) {
            if (!isActive()) {
                return;
            }
            if (stage != null && !stage.isBlank()) {
                this.stage = stage;
            }
            this.progress = Math.max(0, Math.min(99, progress));
            if (message != null && !message.isBlank()) {
                this.message = message;
            }
            this.updatedAtMs = System.currentTimeMillis();
        }

        synchronized void markReady(String readyModelId, String outPath, int spvCount, long bytes, String msg) {
            this.status = "ready";
            this.stage = "ready";
            this.progress = 100;
            if (readyModelId != null && !readyModelId.isBlank()) {
                this.readyModelId = readyModelId;
            }
            if (outPath != null && !outPath.isBlank()) {
                this.resolvedOutputPath = outPath;
            }
            this.spirvShaderCount = spvCount;
            this.archiveBytes = bytes;
            this.message = msg != null && !msg.isBlank() ? msg : "WebGPU/WASM compilation complete";
            this.error = null;
            this.finishedAtMs = System.currentTimeMillis();
            this.updatedAtMs = this.finishedAtMs;
        }

        synchronized void markFailed(String err) {
            this.status = "error";
            this.stage = "failed";
            this.error = err != null && !err.isBlank() ? err : "WebGPU/WASM compilation failed";
            this.message = this.error;
            this.finishedAtMs = System.currentTimeMillis();
            this.updatedAtMs = this.finishedAtMs;
        }

        synchronized void markCancelled() {
            this.status = "cancelled";
            this.stage = "cancelled";
            this.message = "WebGPU/WASM compilation cancelled";
            this.finishedAtMs = System.currentTimeMillis();
            this.updatedAtMs = this.finishedAtMs;
        }

        String sseEventName() {
            return switch (status) {
                case "ready" -> "done";
                case "error" -> "error";
                case "cancelled" -> "cancelled";
                default -> "progress";
            };
        }

        synchronized ObjectNode toSnapshot() {
            ObjectNode out = MAPPER.createObjectNode();
            out.put("ok", !"error".equals(status));
            out.put("jobId", jobId);
            out.put("modelId", modelId);
            out.put("readyModelId", readyModelId);
            out.put("outputPath", resolvedOutputPath);
            out.put("status", status);
            out.put("active", isActive());
            out.put("alreadyReady", false);
            out.put("stage", stage);
            out.put("progress", progress);
            out.put("message", message != null ? message : "");
            out.put("spirvShaderCount", spirvShaderCount);
            out.put("archiveBytes", archiveBytes);
            if (error != null) {
                out.put("error", error);
            }
            out.put("elapsedMs", Math.max(0L, (finishedAtMs > 0 ? finishedAtMs : System.currentTimeMillis()) - startedAtMs));
            out.put("startedAt", Instant.ofEpochMilli(startedAtMs).toString());
            out.put("updatedAt", Instant.ofEpochMilli(updatedAtMs).toString());
            if (finishedAtMs > 0) {
                out.put("completedAt", Instant.ofEpochMilli(finishedAtMs).toString());
            }
            return out;
        }

        void broadcast() {
            ObjectNode snapshot = toSnapshot();
            String eventName = sseEventName();
            boolean terminal = !isActive();
            for (SseEmitter emitter : emitters) {
                try {
                    emitter.send(SseEmitter.event().name(eventName).data(snapshot));
                    if (terminal) {
                        emitters.remove(emitter);
                        emitter.complete();
                    }
                } catch (Exception ignored) {
                    emitters.remove(emitter);
                    try {
                        emitter.complete();
                    } catch (Exception ignored2) {
                    }
                }
            }
        }
    }

    private ResponseEntity<byte[]> serveBundledAsset(String route, boolean isDocument, HttpServletRequest request) {
        try {
            SdxWebModelRunner.BundledAsset asset = SdxWebModelRunner.loadBundledAsset(route, null);
            if (asset == null) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Bundled web runner asset not found: " + route);
            }
            HttpHeaders headers = isDocument ? documentSecurityHeaders(request) : subresourceSecurityHeaders();
            headers.set(HttpHeaders.CONTENT_TYPE, asset.contentType());
            headers.setContentLength(asset.bytes().length);
            return new ResponseEntity<>(asset.bytes(), headers, HttpStatus.OK);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage(), e);
        }
    }

    /**
     * Document-level isolation headers: browsers reject COOP/COEP on untrustworthy (plain-HTTP
     * non-localhost) origins with a cross-origin security warning, so only emit them when the
     * request is on a trustworthy origin (HTTPS, TLS-terminating proxy, or loopback).
     */
    private static HttpHeaders documentSecurityHeaders(HttpServletRequest request) {
        HttpHeaders headers = new HttpHeaders();
        headers.setCacheControl("no-store");
        if (isTrustworthyOrigin(request)) {
            headers.set("Cross-Origin-Opener-Policy", "same-origin");
            headers.set("Cross-Origin-Embedder-Policy", "require-corp");
        }
        return headers;
    }

    /**
     * Subresource headers for JS, WASM, model, and companion fetches: declare CORP same-origin so
     * cross-origin-isolated documents can load them cleanly without emitting document-only COOP/COEP
     * headers on subresources.
     */
    private static HttpHeaders subresourceSecurityHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setCacheControl("no-store");
        headers.set("Cross-Origin-Resource-Policy", "same-origin");
        return headers;
    }

    static boolean isTrustworthyOrigin(HttpServletRequest request) {
        if (request == null) {
            return true;
        }
        if (request.isSecure()) {
            return true;
        }
        String forwardedProto = request.getHeader("X-Forwarded-Proto");
        if (forwardedProto != null && !forwardedProto.isBlank()) {
            String first = forwardedProto.split(",")[0].trim();
            if ("https".equalsIgnoreCase(first)) {
                return true;
            }
        }
        String forwarded = request.getHeader("Forwarded");
        if (forwarded != null && forwarded.toLowerCase(Locale.ROOT).contains("proto=https")) {
            return true;
        }
        String host = request.getHeader("X-Forwarded-Host");
        if (host == null || host.isBlank()) {
            host = request.getHeader("Host");
        }
        if (host == null || host.isBlank()) {
            host = request.getServerName();
        }
        return SdxWebModelRunner.isLoopbackHost(host);
    }

    private Path resolveHome() {
        return kompileHomeOverride != null ? kompileHomeOverride : KompileHome.homeDirectory().toPath();
    }

    private static Path resolveModelPath(Path kompileHome, String modelId) {
        Map<String, Path> discovered = discoverSdzModels(kompileHome);
        Path direct = discovered.get(modelId);
        if (direct != null) {
            return direct;
        }
        String needle = modelId.toLowerCase(Locale.ROOT);
        String needleStem = needle.endsWith(".sdz") ? needle.substring(0, needle.length() - 4) : needle;
        for (Map.Entry<String, Path> entry : discovered.entrySet()) {
            String key = entry.getKey().toLowerCase(Locale.ROOT);
            if (key.equals(needle) || key.equals(needleStem)) {
                return entry.getValue();
            }
            String fileName = entry.getValue().getFileName().toString().toLowerCase(Locale.ROOT);
            String fileStem = fileName.endsWith(".sdz") ? fileName.substring(0, fileName.length() - 4) : fileName;
            if (fileName.equals(needle) || fileStem.equals(needleStem)) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static Map<String, Path> discoverSdzModels(Path kompileHome) {
        Map<String, Path> out = new LinkedHashMap<>();
        Path modelsRoot = kompileHome.resolve("models");
        // 1. Honor LocalModelCatalog entries (catalog.json) so any catalog ID shown in the
        // Local Models panel resolves directly to its backing .sdz file.
        Path catalogFile = modelsRoot.resolve("catalog.json");
        if (Files.isRegularFile(catalogFile)) {
            try {
                JsonNode root = MAPPER.readTree(catalogFile.toFile());
                JsonNode entries = root.isArray() ? root : root.path("models");
                if (entries.isArray()) {
                    for (JsonNode entry : entries) {
                        String id = entry.path("id").asText("").trim();
                        if (id.isEmpty()) {
                            continue;
                        }
                        Path resolved = resolveCatalogEntrySdz(entry);
                        if (resolved != null) {
                            out.putIfAbsent(id, resolved);
                        }
                    }
                }
            } catch (IOException ignored) {
            }
        }
        // 2. Scan ~/.kompile/models/ and ~/.kompile/sdx-cache/ for .sdz archives.
        scanSdzRoot(modelsRoot, "", out);
        scanSdzRoot(kompileHome.resolve("sdx-cache"), "sdx-cache/", out);
        return out;
    }

    private static Path resolveCatalogEntrySdz(JsonNode entry) {
        String modelFile = entry.path("modelFile").asText("").trim();
        if (!modelFile.isEmpty()) {
            Path p = Path.of(modelFile).toAbsolutePath().normalize();
            if (Files.isRegularFile(p) && p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".sdz")) {
                return p;
            }
        }
        String rawPath = entry.path("path").asText("").trim();
        if (!rawPath.isEmpty()) {
            Path p = Path.of(rawPath).toAbsolutePath().normalize();
            if (Files.isRegularFile(p) && p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".sdz")) {
                return p;
            }
            if (Files.isDirectory(p)) {
                return findFirstSdz(p).orElse(null);
            }
        }
        return null;
    }

    private static Optional<Path> findFirstSdz(Path dir) {
        try (Stream<Path> walk = Files.walk(dir, 2)) {
            return walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".sdz"))
                    .sorted()
                    .findFirst()
                    .map(p -> p.toAbsolutePath().normalize());
        } catch (IOException ignored) {
            return Optional.empty();
        }
    }

    private static void scanSdzRoot(Path root, String idPrefix, Map<String, Path> out) {
        if (!Files.isDirectory(root)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root, 4)) {
            walk.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".sdz"))
                    .sorted()
                    .forEach(p -> {
                        String rel = root.relativize(p).toString().replace('\\', '/');
                        String stem = rel.toLowerCase(Locale.ROOT).endsWith(".sdz")
                                ? rel.substring(0, rel.length() - 4)
                                : rel;
                        out.putIfAbsent(idPrefix + stem, p.toAbsolutePath().normalize());
                    });
        } catch (IOException ignored) {
        }
    }

    private static final class FileRangeInputStream extends InputStream {
        private final FileChannel channel;
        private long remaining;

        FileRangeInputStream(Path file, long start, long length) throws IOException {
            this.channel = FileChannel.open(file, StandardOpenOption.READ);
            try {
                this.channel.position(start);
            } catch (IOException e) {
                this.channel.close();
                throw e;
            }
            this.remaining = Math.max(0L, length);
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : (one[0] & 0xFF);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (remaining <= 0L) {
                return -1;
            }
            int toRead = (int) Math.min(len, remaining);
            if (toRead <= 0) {
                return 0;
            }
            int n = channel.read(ByteBuffer.wrap(b, off, toRead));
            if (n > 0) {
                remaining -= n;
            }
            return n;
        }

        @Override
        public void close() throws IOException {
            channel.close();
        }
    }
}
