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

import ai.kompile.cli.common.registry.KompileHomeIdentity;
import ai.kompile.cli.main.chat.tools.ProcessLogBrowser;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Base64;

/**
 * Server-side read-only log browsing handler for {@link PeerServer}.
 *
 * <p>Delegates strictly to {@link ProcessLogBrowser} so authenticated mTLS peers can list,
 * tail, page, search, regex-grep, and stream raw chunks of this host's managed logs
 * (subprocess, model-serving, runtime/CLI, LSP, project/global process logs) with full
 * symlink/path-escape confinement.</p>
 */
public final class PeerLogHandler {

    public static final String OP_LOGS_LIST = "peer_logs_list";
    public static final String OP_LOG_READ = "peer_log_read";
    public static final String OP_LOG_CHUNK = "peer_log_chunk";

    static final int DEFAULT_CHUNK_BYTES = 512 * 1024;
    static final int MAX_CHUNK_BYTES = 1024 * 1024;

    private final Path kompileHome;
    private final Path projectDir;
    private final CoordinationStateManager coordination;
    private final boolean allowLogs;

    public PeerLogHandler(Path kompileHome,
                          Path projectDir,
                          CoordinationStateManager coordination,
                          boolean allowLogs) {
        this.kompileHome = kompileHome.toAbsolutePath().normalize();
        this.projectDir = projectDir == null ? this.kompileHome : projectDir.toAbsolutePath().normalize();
        this.coordination = coordination;
        this.allowLogs = allowLogs;
    }

    public static boolean isLogOp(String op) {
        return OP_LOGS_LIST.equals(op) || OP_LOG_READ.equals(op) || OP_LOG_CHUNK.equals(op);
    }

    public ObjectNode handle(JsonNode request) throws IOException {
        int id = request.path("id").asInt();
        String op = request.path("op").asText("");
        if (!allowLogs) {
            throw new IOException("Remote peer log browsing is disabled on this listener.");
        }
        return switch (op) {
            case OP_LOGS_LIST -> handleList(id, request);
            case OP_LOG_READ -> handleRead(id, request);
            case OP_LOG_CHUNK -> handleChunk(id, request);
            default -> SyncProtocol.error(id, "Unsupported log operation.");
        };
    }

    private ObjectNode handleList(int id, JsonNode request) {
        String scope = request.path("scope").asText(ProcessLogBrowser.SCOPE_ALL);
        String query = request.path("query").asText("");
        int offset = Math.max(0, request.path("offset").asInt(0));
        int limit = Math.max(1, Math.min(request.path("limit").asInt(50), 200));

        ObjectNode listed = ProcessLogBrowser.listLogs(
                projectDir, kompileHome, scope, query, offset, limit, coordination);
        ObjectNode response = SyncProtocol.ok(id);
        response.setAll(listed);
        response.put("ok", true);
        response.put("id", id);
        response.put("hostname", KompileHomeIdentity.localHostname());
        return response;
    }

    private ObjectNode handleRead(int id, JsonNode request) throws IOException {
        String logId = request.path("logId").asText("").trim();
        if (logId.isEmpty()) {
            throw new IllegalArgumentException("logId is required.");
        }
        String mode = request.path("mode").asText(ProcessLogBrowser.MODE_TAIL);
        long offset = request.path("offset").asLong(0L);
        int limit = request.path("limit").asInt(0);
        int tail = request.path("tail").asInt(150);
        String query = request.hasNonNull("query") ? request.get("query").asText() : null;
        String pattern = request.hasNonNull("pattern") ? request.get("pattern").asText() : null;
        Boolean caseInsensitive = request.hasNonNull("caseInsensitive")
                ? request.get("caseInsensitive").asBoolean() : null;
        int context = request.path("context").asInt(0);
        int maxMatches = request.path("maxMatches").asInt(0);

        ObjectNode read = ProcessLogBrowser.readLog(
                projectDir, kompileHome, logId, mode, offset, limit, tail,
                query, pattern, caseInsensitive, context, maxMatches, coordination, null);
        ObjectNode response = SyncProtocol.ok(id);
        response.setAll(read);
        response.put("ok", true);
        response.put("id", id);
        response.put("hostname", KompileHomeIdentity.localHostname());
        return response;
    }

    private ObjectNode handleChunk(int id, JsonNode request) throws IOException {
        String logId = request.path("logId").asText("").trim();
        if (logId.isEmpty()) {
            throw new IllegalArgumentException("logId is required.");
        }
        long offsetBytes = Math.max(0L, request.path("offsetBytes").asLong(0L));
        int maxBytes = Math.max(1, Math.min(request.path("maxBytes").asInt(DEFAULT_CHUNK_BYTES), MAX_CHUNK_BYTES));

        ProcessLogBrowser.LogEntry target = ProcessLogBrowser.resolveLogTarget(
                projectDir, kompileHome, logId, coordination, null);
        if (target == null) {
            throw new IOException("Process log not found: " + logId);
        }
        ObjectNode response = SyncProtocol.ok(id);
        response.put("logId", target.logId());
        response.put("fileName", target.fileName() != null ? target.fileName() : "");
        response.put("hostname", KompileHomeIdentity.localHostname());
        if (target.filePath() == null || !Files.isRegularFile(target.filePath(), LinkOption.NOFOLLOW_LINKS)) {
            response.put("sizeBytes", 0L);
            response.put("offsetBytes", offsetBytes);
            response.put("bytesRead", 0);
            response.put("eof", true);
            response.put("dataBase64", "");
            return response;
        }
        try (FileChannel channel = FileChannel.open(target.filePath(), StandardOpenOption.READ)) {
            long sizeBytes = channel.size();
            response.put("sizeBytes", sizeBytes);
            response.put("offsetBytes", offsetBytes);
            if (offsetBytes >= sizeBytes) {
                response.put("bytesRead", 0);
                response.put("eof", true);
                response.put("dataBase64", "");
                return response;
            }
            int toRead = (int) Math.min(maxBytes, sizeBytes - offsetBytes);
            byte[] buf = new byte[toRead];
            ByteBuffer bb = ByteBuffer.wrap(buf);
            long pos = offsetBytes;
            int totalRead = 0;
            while (totalRead < toRead) {
                int n = channel.read(bb, pos);
                if (n <= 0) {
                    break;
                }
                totalRead += n;
                pos += n;
            }
            byte[] slice = totalRead == buf.length ? buf : Arrays.copyOf(buf, totalRead);
            response.put("bytesRead", totalRead);
            response.put("eof", offsetBytes + totalRead >= sizeBytes);
            response.put("dataBase64", Base64.getEncoder().encodeToString(slice));
            return response;
        }
    }
}
