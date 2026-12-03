/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.main.sync;

import ai.kompile.cli.common.SafePaths;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Server-side handler for chunked runtime artifact deployment over an authenticated
 * {@link PeerServer} TLS session — enables {@code kompile sync <peer> --artifacts ...}
 * and {@code kompile peer sync <peer> --artifacts ...} with zero SSH.
 *
 * <p>Mutating operations require explicit listener opt-in ({@code allowArtifacts == true}),
 * strict allowlist matching against {@link SyncArtifactDeployer#allowedRelativeDests()},
 * SHA-256 verification before atomic replacement, and automatic staging cleanup on abort
 * or disconnect.</p>
 */
final class PeerArtifactHandler implements AutoCloseable {

    static final String OP_PROBE = "artifact_probe";
    static final String OP_BEGIN = "artifact_begin";
    static final String OP_CHUNK = "artifact_chunk";
    static final String OP_COMMIT = "artifact_commit";
    static final String OP_ABORT = "artifact_abort";
    static final String OP_FINALIZE = "artifact_finalize";
    static final String OP_FETCH_BEGIN = "artifact_fetch_begin";
    static final String OP_FETCH_CHUNK = "artifact_fetch_chunk";
    static final String OP_FETCH_CLOSE = "artifact_fetch_close";

    static final int DEFAULT_CHUNK_BYTES = 1024 * 1024;
    private static final int MAX_CHUNK_BYTES = 4 * 1024 * 1024;
    private static final long MAX_ARTIFACT_BYTES = 2L * 1024 * 1024 * 1024;
    private static final int MAX_DIST_INFO_BYTES = 64 * 1024;

    private final Path installRoot;
    private final boolean allowArtifacts;
    private final Map<String, ActiveTransfer> transfers = new HashMap<>();
    private final Map<String, ActiveFetch> fetches = new HashMap<>();

    private static final class ActiveFetch {
        final String relativeDest;
        final SeekableByteChannel channel;
        final long size;

        ActiveFetch(String relativeDest, SeekableByteChannel channel, long size) {
            this.relativeDest = relativeDest;
            this.channel = channel;
            this.size = size;
        }
    }

    private static final class ActiveTransfer {
        final String relativeDest;
        final Path destination;
        final Path stagingFile;
        final OutputStream out;
        final MessageDigest digest;
        final long expectedSize;
        final String expectedSha256;
        final boolean executable;
        long receivedBytes;

        ActiveTransfer(String relativeDest, Path destination, Path stagingFile, OutputStream out,
                       MessageDigest digest, long expectedSize, String expectedSha256, boolean executable) {
            this.relativeDest = relativeDest;
            this.destination = destination;
            this.stagingFile = stagingFile;
            this.out = out;
            this.digest = digest;
            this.expectedSize = expectedSize;
            this.expectedSha256 = expectedSha256;
            this.executable = executable;
        }
    }

    PeerArtifactHandler(Path installRoot, boolean allowArtifacts) {
        this.installRoot = SafePaths.resolveTrustedPrefix(installRoot);
        this.allowArtifacts = allowArtifacts;
    }

    static boolean isArtifactOp(String op) {
        return OP_PROBE.equals(op)
                || OP_BEGIN.equals(op)
                || OP_CHUNK.equals(op)
                || OP_COMMIT.equals(op)
                || OP_ABORT.equals(op)
                || OP_FINALIZE.equals(op)
                || OP_FETCH_BEGIN.equals(op)
                || OP_FETCH_CHUNK.equals(op)
                || OP_FETCH_CLOSE.equals(op);
    }

    ObjectNode handle(JsonNode request) throws IOException {
        int id = request.path("id").asInt();
        String op = request.path("op").asText("");
        return switch (op) {
            case OP_PROBE -> handleProbe(id);
            case OP_BEGIN -> handleBegin(id, request);
            case OP_CHUNK -> handleChunk(id, request);
            case OP_COMMIT -> handleCommit(id, request);
            case OP_ABORT -> handleAbort(id, request);
            case OP_FINALIZE -> handleFinalize(id, request);
            case OP_FETCH_BEGIN -> handleFetchBegin(id, request);
            case OP_FETCH_CHUNK -> handleFetchChunk(id, request);
            case OP_FETCH_CLOSE -> handleFetchClose(id, request);
            default -> SyncProtocol.error(id, "Unsupported artifact operation.");
        };
    }

    private ObjectNode handleProbe(int id) {
        RemoteInstallProbe local = RemoteInstallProbe.probeLocal(installRoot);
        SyncArtifactDeployer.ArtifactInventory inventory = SyncArtifactDeployer.scanLocalArtifacts(installRoot);
        ObjectNode response = SyncProtocol.ok(id);
        response.put("realHome", local.realHome());
        response.put("kompileHome", local.kompileHome());
        response.put("platform", local.platform());
        response.put("javaVersion", local.javaVersion());
        response.put("kompileInstalled", local.kompileInstalled());
        if (local.kompileBinary() != null) {
            response.put("kompileBinary", local.kompileBinary());
        }
        response.put("detectedBackend", local.detectedBackend());
        response.put("installedBackend", local.installedBackend());
        response.put("effectiveBackend", local.effectiveBackend());
        response.put("installedVariant", local.installedVariant());
        response.put("installedVersion", local.installedVersion());
        response.put("allowArtifacts", allowArtifacts);
        response.put("chunkSize", DEFAULT_CHUNK_BYTES);
        ArrayNode filesArr = response.putArray("availableArtifacts");
        for (SyncArtifactDeployer.RemoteArtifactFile f : inventory.files()) {
            filesArr.addObject()
                    .put("family", f.family())
                    .put("relativeDest", f.relativeDest())
                    .put("size", f.size())
                    .put("executable", f.executable())
                    .put("backendCoupled", f.backendCoupled());
        }
        response.set("installedFamilies", SyncProtocol.mapper().valueToTree(inventory.installedFamilies()));
        response.set("installedBackends", SyncProtocol.mapper().valueToTree(inventory.installedBackends()));
        response.set("installedPlugins", SyncProtocol.mapper().valueToTree(inventory.installedPlugins()));
        return response;
    }

    private ObjectNode handleBegin(int id, JsonNode request) throws IOException {
        requireAllowed();
        if (!transfers.isEmpty()) {
            throw new IOException("Another artifact transfer is already in progress on this session.");
        }
        String relativeDest = request.path("relativeDest").asText("");
        if (!SyncArtifactDeployer.isAllowedRelativeDest(relativeDest)) {
            throw new IOException("Artifact destination is not allowlisted: " + relativeDest);
        }
        long expectedSize = request.path("size").asLong(-1);
        if (expectedSize < 0 || expectedSize > MAX_ARTIFACT_BYTES
                || (expectedSize == 0 && !SyncArtifactDeployer.isAllowedPluginRelativeDest(relativeDest))) {
            throw new IOException("Invalid artifact size: " + expectedSize);
        }
        String expectedSha = request.path("sha256").asText("").toLowerCase(Locale.ROOT);
        if (!expectedSha.matches("[a-f0-9]{64}")) {
            throw new IOException("Expected a 64-hex SHA-256 digest.");
        }

        Path destination = resolveAllowlistedDest(relativeDest);
        Files.createDirectories(destination.getParent());
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(destination)) {
            throw new IOException("Refusing to overwrite symlink artifact destination: " + relativeDest);
        }

        String transferId = UUID.randomUUID().toString();
        Path staging = destination.resolveSibling("." + destination.getFileName() + ".peer-" + transferId + ".tmp");
        OutputStream out = Files.newOutputStream(staging);
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            out.close();
            Files.deleteIfExists(staging);
            throw new IOException("SHA-256 unavailable", e);
        }
        boolean executable = SyncArtifactDeployer.isExecutableDest(relativeDest)
                || (SyncArtifactDeployer.isAllowedPluginRelativeDest(relativeDest)
                && request.path("executable").asBoolean(false));
        transfers.put(transferId, new ActiveTransfer(
                relativeDest, destination, staging, out, digest, expectedSize, expectedSha, executable));

        return SyncProtocol.ok(id)
                .put("transferId", transferId)
                .put("chunkSize", DEFAULT_CHUNK_BYTES);
    }

    private ObjectNode handleChunk(int id, JsonNode request) throws IOException {
        requireAllowed();
        String transferId = request.path("transferId").asText("");
        ActiveTransfer transfer = transfers.get(transferId);
        if (transfer == null) {
            throw new IOException("Unknown artifact transferId.");
        }
        long offset = request.path("offset").asLong(-1);
        if (offset != transfer.receivedBytes) {
            abortTransfer(transferId);
            throw new IOException("Out-of-order artifact chunk offset: expected " + transfer.receivedBytes + ", got " + offset);
        }
        String dataBase64 = request.path("dataBase64").asText("");
        if (dataBase64.isEmpty() || dataBase64.length() > ((MAX_CHUNK_BYTES * 4) / 3) + 16) {
            abortTransfer(transferId);
            throw new IOException("Invalid artifact chunk payload size.");
        }
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(dataBase64);
        } catch (IllegalArgumentException e) {
            abortTransfer(transferId);
            throw new IOException("Invalid base64 artifact chunk.", e);
        }
        if (bytes.length == 0 || bytes.length > MAX_CHUNK_BYTES
                || transfer.receivedBytes + bytes.length > transfer.expectedSize) {
            abortTransfer(transferId);
            throw new IOException("Artifact chunk exceeds expected size.");
        }
        transfer.out.write(bytes);
        transfer.digest.update(bytes);
        transfer.receivedBytes += bytes.length;
        return SyncProtocol.ok(id).put("receivedBytes", transfer.receivedBytes);
    }

    private ObjectNode handleCommit(int id, JsonNode request) throws IOException {
        requireAllowed();
        String transferId = request.path("transferId").asText("");
        ActiveTransfer transfer = transfers.remove(transferId);
        if (transfer == null) {
            throw new IOException("Unknown artifact transferId.");
        }
        try {
            transfer.out.close();
            if (transfer.receivedBytes != transfer.expectedSize) {
                throw new IOException("Artifact size mismatch: expected " + transfer.expectedSize
                        + ", received " + transfer.receivedBytes);
            }
            String actualSha = hex(transfer.digest.digest());
            if (!transfer.expectedSha256.equals(actualSha)) {
                throw new IOException("Artifact SHA-256 verification failed for " + transfer.relativeDest);
            }
            if (transfer.executable) {
                setExecutable(transfer.stagingFile);
            }
            moveAtomically(transfer.stagingFile, transfer.destination);
            if (transfer.relativeDest.startsWith("lib/")) {
                SyncArtifactDeployer.purgeBootInfExtracted(installRoot.resolve("lib"));
            }
            return SyncProtocol.ok(id)
                    .put("relativeDest", transfer.relativeDest)
                    .put("size", transfer.receivedBytes)
                    .put("sha256", actualSha);
        } finally {
            try { transfer.out.close(); } catch (IOException ignored) { }
            try { Files.deleteIfExists(transfer.stagingFile); } catch (IOException ignored) { }
        }
    }

    private ObjectNode handleAbort(int id, JsonNode request) {
        String transferId = request.path("transferId").asText("");
        boolean aborted = abortTransfer(transferId);
        return SyncProtocol.ok(id).put("aborted", aborted);
    }

    private ObjectNode handleFinalize(int id, JsonNode request) throws IOException {
        requireAllowed();
        String distInfoJson = request.path("distInfoJson").asText("");
        byte[] bytes = distInfoJson.getBytes(StandardCharsets.UTF_8);
        if (bytes.length == 0 || bytes.length > MAX_DIST_INFO_BYTES) {
            throw new IOException("Invalid dist-info payload size.");
        }
        JsonNode parsed = SyncProtocol.mapper().readTree(distInfoJson);
        if (parsed == null || !parsed.isObject()) {
            throw new IOException("dist-info payload must be a JSON object.");
        }
        Files.createDirectories(installRoot);
        Path target = installRoot.resolve(".dist-info.json");
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(target)) {
            throw new IOException("Refusing to overwrite symlink .dist-info.json.");
        }
        Path tmp = installRoot.resolve(".dist-info-" + UUID.randomUUID() + ".tmp");
        try {
            Files.write(tmp, bytes);
            moveAtomically(tmp, target);
        } finally {
            Files.deleteIfExists(tmp);
        }
        return SyncProtocol.ok(id).put("updated", ".dist-info.json");
    }

    private ObjectNode handleFetchBegin(int id, JsonNode request) throws IOException {
        if (fetches.size() >= 4) {
            throw new IOException("Too many concurrent artifact fetches on this session.");
        }
        String relativeDest = request.path("relativeDest").asText("");
        if (!SyncArtifactDeployer.isAllowedRelativeDest(relativeDest)) {
            throw new IOException("Artifact path is not allowlisted: " + relativeDest);
        }
        Path source = resolveAllowlistedDest(relativeDest);
        if (!Files.exists(source, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Artifact not found on peer: " + relativeDest);
        }
        if (Files.isSymbolicLink(source) || !Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Refusing to serve non-regular or symlink artifact: " + relativeDest);
        }
        long size = Files.size(source);
        if (size < 0 || size > MAX_ARTIFACT_BYTES) {
            throw new IOException("Artifact size out of bounds: " + size);
        }
        String sha256 = SyncInventoryScanner.sha256(source);
        boolean executable = SyncArtifactDeployer.isExecutableDest(relativeDest) || Files.isExecutable(source);
        SeekableByteChannel channel = Files.newByteChannel(source, StandardOpenOption.READ);
        String transferId = UUID.randomUUID().toString();
        fetches.put(transferId, new ActiveFetch(relativeDest, channel, size));
        return SyncProtocol.ok(id)
                .put("transferId", transferId)
                .put("relativeDest", relativeDest)
                .put("size", size)
                .put("sha256", sha256)
                .put("executable", executable)
                .put("chunkSize", DEFAULT_CHUNK_BYTES);
    }

    private ObjectNode handleFetchChunk(int id, JsonNode request) throws IOException {
        String transferId = request.path("transferId").asText("");
        ActiveFetch fetch = fetches.get(transferId);
        if (fetch == null) {
            throw new IOException("Unknown artifact fetch transferId.");
        }
        long offset = request.path("offset").asLong(-1L);
        if (offset < 0 || offset > fetch.size) {
            throw new IOException("Invalid artifact fetch offset: " + offset);
        }
        int requestedLen = request.path("length").asInt(DEFAULT_CHUNK_BYTES);
        int toRead = (int) Math.min(Math.max(1, Math.min(requestedLen, MAX_CHUNK_BYTES)), fetch.size - offset);
        if (toRead <= 0) {
            return SyncProtocol.ok(id)
                    .put("offset", offset)
                    .put("bytesRead", 0)
                    .put("eof", true)
                    .put("dataBase64", "");
        }
        fetch.channel.position(offset);
        byte[] buf = new byte[toRead];
        ByteBuffer bb = ByteBuffer.wrap(buf);
        int totalRead = 0;
        while (bb.hasRemaining()) {
            int n = fetch.channel.read(bb);
            if (n < 0) {
                break;
            }
            totalRead += n;
        }
        byte[] slice = totalRead == buf.length ? buf : Arrays.copyOf(buf, totalRead);
        boolean eof = (offset + totalRead) >= fetch.size;
        return SyncProtocol.ok(id)
                .put("offset", offset)
                .put("bytesRead", totalRead)
                .put("eof", eof)
                .put("dataBase64", Base64.getEncoder().encodeToString(slice));
    }

    private ObjectNode handleFetchClose(int id, JsonNode request) {
        String transferId = request.path("transferId").asText("");
        boolean closed = closeFetch(transferId);
        return SyncProtocol.ok(id).put("closed", closed);
    }

    private boolean closeFetch(String transferId) {
        ActiveFetch fetch = fetches.remove(transferId);
        if (fetch == null) {
            return false;
        }
        try { fetch.channel.close(); } catch (IOException ignored) { }
        return true;
    }

    private void requireAllowed() throws IOException {
        if (!allowArtifacts) {
            throw new IOException("Remote artifact deployment disabled; restart listener with --allow-artifacts.");
        }
    }

    private Path resolveAllowlistedDest(String relativeDest) throws IOException {
        Path candidate = installRoot.resolve(relativeDest).normalize();
        if (!candidate.startsWith(installRoot)) {
            throw new IOException("Artifact destination escapes install root.");
        }
        Path current = installRoot;
        Path rel = installRoot.relativize(candidate);
        for (int i = 0; i < rel.getNameCount() - 1; i++) {
            current = current.resolve(rel.getName(i));
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(current)) {
                throw new IOException("Refusing to traverse symlink parent: " + current);
            }
        }
        return candidate;
    }

    private boolean abortTransfer(String transferId) {
        ActiveTransfer transfer = transfers.remove(transferId);
        if (transfer == null) {
            return false;
        }
        try { transfer.out.close(); } catch (IOException ignored) { }
        try { Files.deleteIfExists(transfer.stagingFile); } catch (IOException ignored) { }
        return true;
    }

    @Override
    public void close() {
        for (String transferId : List.copyOf(transfers.keySet())) {
            abortTransfer(transferId);
        }
        for (String transferId : List.copyOf(fetches.keySet())) {
            closeFetch(transferId);
        }
    }

    private static void setExecutable(Path file) throws IOException {
        try {
            if (Files.getFileStore(file).supportsFileAttributeView("posix")) {
                Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"));
                return;
            }
        } catch (UnsupportedOperationException ignored) {
            // Fall back to File.setExecutable.
        }
        file.toFile().setExecutable(true, false);
    }

    private static void moveAtomically(Path tmp, Path target) throws IOException {
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xf, 16));
            sb.append(Character.forDigit(b & 0xf, 16));
        }
        return sb.toString();
    }
}
