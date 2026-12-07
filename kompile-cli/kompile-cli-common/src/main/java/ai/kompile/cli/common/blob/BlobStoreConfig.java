/*
 *   Copyright 2026 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package ai.kompile.cli.common.blob;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Multi-store blob-store configuration persisted at {@code <kompile-home>/config/blob-store.json}.
 *
 * <p>Never stores raw secrets (access secret keys or bearer tokens). Credentials live in
 * {@code ~/.kompile/auth.json} (via {@code CredentialStore} under provider key
 * {@code blob-store:<storeName>}), environment variables, or an owner-only secret file.</p>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public final class BlobStoreConfig {

    public static final String PROVIDER_S3 = "s3";
    public static final String PROVIDER_FILESYSTEM = "filesystem";
    public static final String PROVIDER_KOMPILE_HTTP = "kompile-http";

    public static final List<String> ALL_SCOPES = List.of(
            "chats", "logs", "config-archives", "memory-backups", "enforcer-archive", "components");
    public static final int DEFAULT_INDEX_REFRESH_TTL_SECONDS = 60;
    public static final long DEFAULT_CACHE_MAX_MB = 512;
    public static final int DEFAULT_SERVE_PORT = 8443;

    private static final Logger log = LoggerFactory.getLogger(BlobStoreConfig.class);
    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    /** Default named store used for GC auto-sync and bare {@code sync} push. */
    public String defaultPush;
    /** Stable host identifier used to partition remote index manifests without write contention. */
    public String hostId;
    /** Minimum interval before lazy ETag refresh of remote index manifests on search. */
    public int indexRefreshTtlSeconds = DEFAULT_INDEX_REFRESH_TTL_SECONDS;
    /** Local cache budget under {@code ~/.kompile/cache/remote-archives/} in MiB. */
    public long cacheMaxMb = DEFAULT_CACHE_MAX_MB;
    /** Harness-side server configuration for sharing this instance's transcripts/archives. */
    public ServeConfig serve = new ServeConfig();
    /** Named remote/local stores keyed by short identifier (e.g. {@code r2-archive}, {@code gpu-box}). */
    public Map<String, StoreEntry> stores = new LinkedHashMap<>();

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class ServeConfig {
        public boolean enabled = false;
        public String bind = "127.0.0.1";
        public int port = DEFAULT_SERVE_PORT;
        public boolean readOnly = true;
        public boolean shareLiveTranscripts = true;
        /** Optional backing root for writable mode (defaults to {@code <kompile-home>/blob-server}). */
        public String storagePath;
        /** Optional TLS identity dir (defaults to {@code <kompile-home>/blob-server/identity}). */
        public String identityPath;
        public List<String> scopes = new ArrayList<>(List.of("chats", "logs", "components"));
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class StoreEntry {
        public boolean enabled = true;
        /** {@code s3}, {@code filesystem}, or {@code kompile-http}. */
        public String provider = PROVIDER_S3;
        /** Base URL for {@code s3} or {@code kompile-http}. */
        public String endpoint;
        /** S3 region (e.g. {@code us-east-1}, {@code auto}). */
        public String region = "us-east-1";
        /** S3 bucket name. */
        public String bucket;
        /** Optional key prefix (e.g. {@code kompile/}). */
        public String prefix = "";
        /** S3 path-style URLs ({@code endpoint/bucket/key}); recommended for R2/MinIO/custom endpoints. */
        public boolean pathStyle = true;
        /** Filesystem root directory for {@code filesystem} provider. */
        public String localPath;
        /** Optional SHA-256 TLS certificate fingerprint (64 hex chars) for {@code kompile-http}. */
        public String fingerprint;
        /** Optional path to owner-only token/secret file (alternative to {@code auth.json}). */
        public String secretFile;
        /** Whether to fall back to environment variables ({@code KOMPILE_BLOB_*}, {@code AWS_*}) for auth. */
        public boolean useEnvCredentials = true;
        /** Read-only stores are searched/read/restored from, never pushed to. */
        public boolean readOnly = false;
        /** Whether {@code /gc run} automatically pushes newly packed archives to this store. */
        public boolean autoSyncOnGc = false;
        /** Whether verified uploads may be evicted locally to reclaim disk space. */
        public boolean evictLocalAfterSync = false;
        /** Archive scopes synced to/from this store. */
        public List<String> scopes = new ArrayList<>(ALL_SCOPES);
    }

    public String effectiveHostId() {
        if (hostId != null && !hostId.isBlank()) {
            return sanitizeHostId(hostId);
        }
        try {
            String name = InetAddress.getLocalHost().getHostName();
            if (name != null && !name.isBlank()) {
                return sanitizeHostId(name);
            }
        } catch (IOException ignored) {
            // Fall through to user-name fallback.
        }
        String user = System.getProperty("user.name", "local");
        return sanitizeHostId(user + "-host");
    }

    public static String sanitizeHostId(String raw) {
        String cleaned = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9._-]+", "-")
                .replaceAll("^-+|-+$", "");
        if (cleaned.isEmpty() || cleaned.equals(".") || cleaned.equals("..")) {
            return "local-host";
        }
        return cleaned.length() > 64 ? cleaned.substring(0, 64) : cleaned;
    }

    public static boolean isValidStoreName(String name) {
        return name != null && name.matches("[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}");
    }

    /** {@code <kompile-home>/config/blob-store.json} */
    public static Path configFile(Path kompileHome) {
        return kompileHome.toAbsolutePath().normalize().resolve("config").resolve("blob-store.json");
    }

    public static Path configFile() {
        return configFile(KompileHome.homeDirectory().toPath());
    }

    public static BlobStoreConfig load() {
        return load(configFile());
    }

    public static BlobStoreConfig load(Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            return new BlobStoreConfig();
        }
        try {
            BlobStoreConfig cfg = MAPPER.readValue(file.toFile(), BlobStoreConfig.class);
            if (cfg == null) {
                return new BlobStoreConfig();
            }
            if (cfg.stores == null) {
                cfg.stores = new LinkedHashMap<>();
            }
            if (cfg.serve == null) {
                cfg.serve = new ServeConfig();
            }
            return cfg;
        } catch (IOException e) {
            log.warn("Failed to read {}: {}", file, e.getMessage());
            return new BlobStoreConfig();
        }
    }

    public void save() throws IOException {
        save(configFile());
    }

    public void save(Path file) throws IOException {
        Path normalized = file.toAbsolutePath().normalize();
        Path parent = normalized.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tmp = Files.createTempFile(parent, ".blob-store-", ".json.tmp");
        try {
            String json = MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(this);
            Files.writeString(tmp, json, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, normalized, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(tmp, normalized, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    public static File cacheDirectory(Path kompileHome) {
        return kompileHome.toAbsolutePath().normalize()
                .resolve("cache").resolve("remote-archives").toFile();
    }
}
