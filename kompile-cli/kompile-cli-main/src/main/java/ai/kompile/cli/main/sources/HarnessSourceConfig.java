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
package ai.kompile.cli.main.sources;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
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
import java.util.Set;

/**
 * Multi-source registry configuration persisted at {@code <kompile-home>/config/sources.json}.
 *
 * <p>Unifies TLS peers, blob stores (S3/R2/MinIO, filesystem, kompile-http), local/shared
 * directories, and external harness transcript stores under named sources. Never stores secrets:
 * credentials remain in {@code ~/.kompile/auth.json}, peer token files, or environment variables.</p>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public final class HarnessSourceConfig {

    public static final String TYPE_PEER = "peer";
    public static final String TYPE_BLOB_STORE = "blob-store";
    public static final String TYPE_LOCAL_DIR = "local-dir";
    public static final String TYPE_EXTERNAL_HARNESS = "external-harness";
    public static final String TYPE_GITHUB_RELEASES = "github-releases";
    /** Files of a GitHub repository (read-only); configured per project in {@code <project>/.kompile/config/sources.json}. */
    public static final String TYPE_GITHUB_REPO = "github-repo";
    public static final String TYPE_INTEGRATION = "integration";

    public static final Set<String> VALID_TYPES = Set.of(
            TYPE_PEER, TYPE_BLOB_STORE, TYPE_LOCAL_DIR, TYPE_EXTERNAL_HARNESS, TYPE_GITHUB_RELEASES,
            TYPE_GITHUB_REPO, TYPE_INTEGRATION);

    private static final String TYPE_LIST =
            "peer, blob-store, local-dir, external-harness, github-releases, github-repo, integration";

    public static final String MODE_READ_WRITE = "read-write";
    public static final String MODE_READ_ONLY = "read-only";
    public static final String MODE_WRITE_ONLY = "write-only";

    public static final Set<String> VALID_MODES = Set.of(
            MODE_READ_WRITE, MODE_READ_ONLY, MODE_WRITE_ONLY);

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    /** Configured named sources in user-preferred order. */
    public Map<String, SourceEntry> sources = new LinkedHashMap<>();

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class SourceEntry {
        public boolean enabled = true;
        /** {@code peer}, {@code blob-store}, {@code local-dir}, or {@code external-harness}. */
        public String type;
        /** Target reference: peer name, blob store name, directory path, or external harness adapter id. */
        public String ref;
        /** Access mode: {@code read-write}, {@code read-only}, or {@code write-only}. */
        public String mode = MODE_READ_WRITE;
        /** Search/resolution priority (lower numbers are queried/preferred first). */
        public int priority = 100;
        /** Optional namespace/key prefix (used by blob stores and local dirs). */
        public String prefix = "";
        /** Whether this source participates when callers pass {@code include_sources=true}. */
        public boolean autoIncludeInSearch = true;
        /** Component families handled by this source (e.g. memories, transcripts, skills, roles, config). */
        public List<String> components = new ArrayList<>(HarnessComponent.defaultSet().stream()
                .map(HarnessComponent::id).toList());
        /** Optional list of components where writes/pushes default to this source. */
        public List<String> defaultWriteFor = new ArrayList<>();
        /** Optional human-readable description. */
        public String description;
        /**
         * Optional name of the stored credential to use ({@code github-repo}: a {@code github}
         * credential in {@code ~/.kompile/auth.json}). Only the name is kept here, never a secret.
         */
        public String credential;

        public boolean allowsRead() {
            return enabled && !MODE_WRITE_ONLY.equalsIgnoreCase(mode);
        }

        public boolean allowsWrite() {
            return enabled && !MODE_READ_ONLY.equalsIgnoreCase(mode);
        }

        public Set<HarnessComponent> componentSet() {
            return HarnessComponent.parseSet(components);
        }
    }

    public static boolean isValidName(String name) {
        return name != null && name.matches("[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}");
    }

    public static String normalizeType(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Source type is required (expected: " + TYPE_LIST + ")");
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT).replace('_', '-');
        if ("blob".equals(norm) || "blobstore".equals(norm) || "s3".equals(norm)) return TYPE_BLOB_STORE;
        if ("dir".equals(norm) || "local".equals(norm) || "filesystem".equals(norm) || "fs".equals(norm)) return TYPE_LOCAL_DIR;
        if ("harness".equals(norm) || "external".equals(norm) || "chat-source".equals(norm)) return TYPE_EXTERNAL_HARNESS;
        if ("github".equals(norm) || "gh-releases".equals(norm) || "releases".equals(norm)) return TYPE_GITHUB_RELEASES;
        if ("gh-repo".equals(norm) || "repo".equals(norm) || "github-files".equals(norm)) return TYPE_GITHUB_REPO;
        if ("connector".equals(norm) || "external-integration".equals(norm) || "workspace".equals(norm)) return TYPE_INTEGRATION;
        if (VALID_TYPES.contains(norm)) return norm;
        throw new IllegalArgumentException("Unknown source type: " + raw + " (expected: " + TYPE_LIST + ")");
    }

    public static String normalizeMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return MODE_READ_WRITE;
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT).replace('_', '-');
        if ("rw".equals(norm) || "readwrite".equals(norm)) return MODE_READ_WRITE;
        if ("ro".equals(norm) || "readonly".equals(norm)) return MODE_READ_ONLY;
        if ("wo".equals(norm) || "writeonly".equals(norm)) return MODE_WRITE_ONLY;
        if (VALID_MODES.contains(norm)) return norm;
        throw new IllegalArgumentException("Unknown source mode: " + raw + " (expected: read-write, read-only, write-only)");
    }

    public static Path configFile(Path kompileHome) {
        return kompileHome.toAbsolutePath().normalize().resolve("config").resolve("sources.json");
    }

    public static Path configFile() {
        return configFile(KompileHome.homeDirectory().toPath());
    }

    public static HarnessSourceConfig load(Path kompileHome) throws IOException {
        Path file = configFile(kompileHome);
        if (!Files.isRegularFile(file)) {
            return new HarnessSourceConfig();
        }
        HarnessSourceConfig cfg = MAPPER.readValue(file.toFile(), HarnessSourceConfig.class);
        if (cfg == null) {
            cfg = new HarnessSourceConfig();
        }
        if (cfg.sources == null) {
            cfg.sources = new LinkedHashMap<>();
        }
        return cfg;
    }

    public void save(Path kompileHome) throws IOException {
        Path file = configFile(kompileHome);
        Files.createDirectories(file.getParent());
        Path tmp = Files.createTempFile(file.getParent(), ".sources-", ".tmp");
        try {
            Files.writeString(tmp, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(this), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
