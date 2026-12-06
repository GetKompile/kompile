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

package ai.kompile.cli.common.chat.sources;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Persisted user overrides for external vendor installation locations (CLI binary/install
 * directory and chat/transcript data directory), stored at
 * {@code ~/.kompile/config/vendor-paths.json}.
 *
 * <p>Allows Windows, WSL, portable, and non-standard installations where vendor binaries or
 * chat stores live outside the default Linux/POSIX directories to be detected and loaded
 * reliably across both the CLI and web UI.</p>
 */
public final class ExternalVendorPathsStore {

    public static final String FILE_NAME = "vendor-paths.json";
    public static final String PATH_PROPERTY = "kompile.vendor.paths.file";

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();
    private static final Object IO_LOCK = new Object();

    private static final Map<String, String> ALIASES = Map.ofEntries(
            Map.entry("claude", "claude-code"),
            Map.entry("claude-cli", "claude-code"),
            Map.entry("claude-code", "claude-code"),
            Map.entry("codex", "codex"),
            Map.entry("codex-cli", "codex"),
            Map.entry("gemini", "gemini"),
            Map.entry("gemini-cli", "gemini"),
            Map.entry("opencode", "opencode"),
            Map.entry("opencode-cli", "opencode"),
            Map.entry("agy", "agy"),
            Map.entry("agy-cli", "agy"),
            Map.entry("antigravity", "agy"),
            Map.entry("pi", "pi"),
            Map.entry("pi-cli", "pi"),
            Map.entry("qwen", "qwen"),
            Map.entry("qwen-cli", "qwen"),
            Map.entry("cursor", "cursor"),
            Map.entry("cline", "cline"),
            Map.entry("roo", "cline"),
            Map.entry("continue", "continue"),
            Map.entry("aider", "aider")
    );

    public record VendorPathConfig(String dataDir, String binaryPath) {
        public VendorPathConfig {
            dataDir = cleanPathString(dataDir);
            binaryPath = cleanPathString(binaryPath);
        }

        public boolean isEmpty() {
            return dataDir == null && binaryPath == null;
        }
    }

    private final Path file;

    public ExternalVendorPathsStore() {
        this(defaultFile());
    }

    public ExternalVendorPathsStore(Path file) {
        this.file = file.toAbsolutePath().normalize();
    }

    public static Path defaultFile() {
        String override = System.getProperty(PATH_PROPERTY);
        if (override != null && !override.isBlank()) {
            return Path.of(override.trim()).toAbsolutePath().normalize();
        }
        return KompileHome.homeDirectory().toPath().resolve("config").resolve(FILE_NAME);
    }

    public static ExternalVendorPathsStore defaultStore() {
        return new ExternalVendorPathsStore(defaultFile());
    }

    public Path file() {
        return file;
    }

    /** Canonical vendor key (e.g. {@code claude} / {@code claude-cli} -> {@code claude-code}). */
    public static String canonicalVendorId(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        return ALIASES.getOrDefault(normalized, normalized);
    }

    /** Read all configured vendor path overrides (never throws on missing or unreadable file). */
    public Map<String, VendorPathConfig> loadAll() {
        synchronized (IO_LOCK) {
            if (!Files.isRegularFile(file)) {
                return Collections.emptyMap();
            }
            try {
                JsonNode root = MAPPER.readTree(file.toFile());
                JsonNode vendorsNode = root != null && root.has("vendors") && root.get("vendors").isObject()
                        ? root.get("vendors")
                        : root;
                if (vendorsNode == null || !vendorsNode.isObject()) {
                    return Collections.emptyMap();
                }
                Map<String, VendorPathConfig> out = new LinkedHashMap<>();
                Iterator<Map.Entry<String, JsonNode>> fields = vendorsNode.fields();
                while (fields.hasNext()) {
                    Map.Entry<String, JsonNode> entry = fields.next();
                    String key = canonicalVendorId(entry.getKey());
                    JsonNode val = entry.getValue();
                    if (key.isEmpty() || val == null || !val.isObject()) {
                        continue;
                    }
                    VendorPathConfig cfg = new VendorPathConfig(
                            val.path("dataDir").asText(null),
                            val.path("binaryPath").asText(null));
                    if (!cfg.isEmpty()) {
                        out.put(key, cfg);
                    }
                }
                return Collections.unmodifiableMap(out);
            } catch (Exception ignored) {
                return Collections.emptyMap();
            }
        }
    }

    public Optional<VendorPathConfig> get(String vendorId) {
        String key = canonicalVendorId(vendorId);
        if (key.isEmpty()) {
            return Optional.empty();
        }
        return Optional.ofNullable(loadAll().get(key));
    }

    /** Configured chat/transcript data directory for {@code vendorId}, expanded for {@code ~/}. */
    public Optional<Path> dataDir(String vendorId) {
        return get(vendorId)
                .map(VendorPathConfig::dataDir)
                .map(ExternalVendorPathsStore::expandConfiguredPath);
    }

    /** Configured CLI executable or binary install directory for {@code vendorId}, expanded for {@code ~/}. */
    public Optional<Path> binaryPath(String vendorId) {
        return get(vendorId)
                .map(VendorPathConfig::binaryPath)
                .map(ExternalVendorPathsStore::expandConfiguredPath);
    }

    /** Convenience lookup against the default {@code ~/.kompile/config/vendor-paths.json}. */
    public static Optional<Path> configuredDataDir(String vendorId) {
        return defaultStore().dataDir(vendorId);
    }

    /** Convenience lookup against the default {@code ~/.kompile/config/vendor-paths.json}. */
    public static Optional<Path> configuredBinaryPath(String vendorId) {
        return defaultStore().binaryPath(vendorId);
    }

    /**
     * Save or clear custom paths for one vendor. Passing {@code null} leaves a field unchanged;
     * passing an empty/blank string clears that override.
     */
    public VendorPathConfig save(String vendorId, String dataDir, String binaryPath) throws IOException {
        String key = canonicalVendorId(vendorId);
        if (key.isEmpty()) {
            throw new IllegalArgumentException("Vendor id is required.");
        }
        synchronized (IO_LOCK) {
            Map<String, VendorPathConfig> current = new LinkedHashMap<>(loadAll());
            VendorPathConfig prev = current.getOrDefault(key, new VendorPathConfig(null, null));
            String nextDataDir = dataDir == null ? prev.dataDir() : cleanPathString(dataDir);
            String nextBinaryPath = binaryPath == null ? prev.binaryPath() : cleanPathString(binaryPath);
            VendorPathConfig updated = new VendorPathConfig(nextDataDir, nextBinaryPath);
            if (updated.isEmpty()) {
                current.remove(key);
            } else {
                current.put(key, updated);
            }
            writeAll(current);
            return updated;
        }
    }

    /** Clear all custom overrides for one vendor so auto-detection resumes. */
    public void clear(String vendorId) throws IOException {
        String key = canonicalVendorId(vendorId);
        if (key.isEmpty()) {
            return;
        }
        synchronized (IO_LOCK) {
            Map<String, VendorPathConfig> current = new LinkedHashMap<>(loadAll());
            if (current.remove(key) != null) {
                writeAll(current);
            }
        }
    }

    private void writeAll(Map<String, VendorPathConfig> map) throws IOException {
        Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        ObjectNode root = MAPPER.createObjectNode();
        root.put("version", 1);
        ObjectNode vendors = root.putObject("vendors");
        for (Map.Entry<String, VendorPathConfig> entry : map.entrySet()) {
            VendorPathConfig cfg = entry.getValue();
            if (cfg == null || cfg.isEmpty()) {
                continue;
            }
            ObjectNode node = vendors.putObject(entry.getKey());
            if (cfg.dataDir() != null) {
                node.put("dataDir", cfg.dataDir());
            }
            if (cfg.binaryPath() != null) {
                node.put("binaryPath", cfg.binaryPath());
            }
        }
        String json = MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n";
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(tmp, json, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicUnsupported) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    static String cleanPathString(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() >= 2
                && ((trimmed.startsWith("\"") && trimmed.endsWith("\""))
                || (trimmed.startsWith("'") && trimmed.endsWith("'")))) {
            trimmed = trimmed.substring(1, trimmed.length() - 1).trim();
        }
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Configured path must not contain control characters.");
        }
        return trimmed;
    }

    static Path expandConfiguredPath(String raw) {
        String cleaned = cleanPathString(raw);
        if (cleaned == null) {
            return null;
        }
        String expanded = ChatAdapterSupport.stripWindowsExtendedPrefix(cleaned);
        Path home = ChatAdapterSupport.userHome();
        if (expanded.equals("~")) {
            return home;
        }
        if (expanded.startsWith("~/") || expanded.startsWith("~\\")) {
            return home.resolve(expanded.substring(2)).toAbsolutePath().normalize();
        }
        return Path.of(expanded).toAbsolutePath().normalize();
    }
}
