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

import ai.kompile.cli.main.sync.SyncCatalog;

import java.nio.file.Path;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Portable agent harness component families addressable through {@link HarnessSource}.
 *
 * <p>Deliberately excludes credentials ({@code auth.json}), machine-bound hardware/GPU configs,
 * caches, and binary runtimes so sources stay safe to mix across hosts, peers, and blob stores.</p>
 */
public enum HarnessComponent {
    MEMORIES("memories", "memory", SyncCatalog.MEMORIES),
    TRANSCRIPTS("transcripts", "conversations", SyncCatalog.TRANSCRIPTS),
    SKILLS("skills", "skills", SyncCatalog.SKILLS),
    ROLES("roles", "roles", SyncCatalog.ROLES),
    PROMPTS("prompts", "system-prompts", SyncCatalog.PROMPTS),
    PROVIDER_SKILLS("provider-skills", "provider-skills", SyncCatalog.PROVIDER_SKILLS),
    AGENTS("agents", "agents", SyncCatalog.AGENTS),
    CONFIG("config", "config", SyncCatalog.CONFIG),
    EXTENSIONS("extensions", "extensions", SyncCatalog.EXTENSIONS);

    private static final Set<String> FORBIDDEN_CONFIG_FILES = Set.of(
            "auth.json",
            "credentials.json",
            "nd4j-environment-config.json",
            "subprocess-backend-config.json",
            "gpu-limits.json",
            "hardware-profile.json",
            "local-serving.json",
            "peer-identity.json",
            "instance-registry.json");

    private static final List<String> TRANSCRIPT_SIDECAR_SUFFIXES = List.of(
            ".chat-config.json",
            ".metrics.json",
            ".state.json",
            ".context.json",
            ".todos.json",
            ".queue.json",
            ".reminders.json",
            ".loops.json",
            ".ledger.jsonl",
            ".subagent-ledger.jsonl",
            ".events.jsonl",
            ".timeline.jsonl",
            ".idx",
            ".tmp");

    private final String id;
    private final String localDirName;
    private final String syncCatalogName;

    HarnessComponent(String id, String localDirName, String syncCatalogName) {
        this.id = id;
        this.localDirName = localDirName;
        this.syncCatalogName = syncCatalogName;
    }

    public String id() {
        return id;
    }

    /** Relative directory name under {@code ~/.kompile/}. */
    public String localDirName() {
        return localDirName;
    }

    /** Matching family name in {@link SyncCatalog}. */
    public String syncCatalogName() {
        return syncCatalogName;
    }

    /** Canonical blob-store key prefix under the {@code components} scope. */
    public String blobPrefix() {
        return "blobs/components/" + id + "/";
    }

    /** Local Kompile home directory backing this component. */
    public Path resolveLocalDir(Path kompileHome) {
        return kompileHome.toAbsolutePath().normalize().resolve(localDirName);
    }

    public static Set<HarnessComponent> defaultSet() {
        return EnumSet.of(MEMORIES, TRANSCRIPTS, SKILLS, ROLES, PROMPTS, AGENTS, CONFIG);
    }

    public static Set<HarnessComponent> all() {
        return EnumSet.allOf(HarnessComponent.class);
    }

    public static List<String> allIds() {
        return List.of(
                MEMORIES.id, TRANSCRIPTS.id, SKILLS.id, ROLES.id, PROMPTS.id,
                PROVIDER_SKILLS.id, AGENTS.id, CONFIG.id, EXTENSIONS.id);
    }

    public static HarnessComponent parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("Component name must not be empty (expected: " + String.join(", ", allIds()) + ")");
        }
        String norm = raw.trim().toLowerCase(Locale.ROOT).replace('_', '-');
        if ("memory".equals(norm)) return MEMORIES;
        if ("transcript".equals(norm) || "conversations".equals(norm) || "chats".equals(norm)) return TRANSCRIPTS;
        if ("skill".equals(norm)) return SKILLS;
        if ("role".equals(norm)) return ROLES;
        if ("prompt".equals(norm)) return PROMPTS;
        if ("agent".equals(norm)) return AGENTS;
        if ("configs".equals(norm)) return CONFIG;
        if ("extension".equals(norm)) return EXTENSIONS;
        for (HarnessComponent c : values()) {
            if (c.id.equals(norm)) {
                return c;
            }
        }
        throw new IllegalArgumentException("Unknown harness component: " + raw
                + " (expected: " + String.join(", ", allIds()) + ")");
    }

    public static Set<HarnessComponent> parseSet(Collection<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return defaultSet();
        }
        EnumSet<HarnessComponent> out = EnumSet.noneOf(HarnessComponent.class);
        for (String item : raw) {
            if (item == null || item.isBlank()) continue;
            for (String token : item.split("[,\\s]+")) {
                String t = token.trim().toLowerCase(Locale.ROOT);
                if (t.isEmpty()) continue;
                if ("all".equals(t) || "*".equals(t)) {
                    out.addAll(all());
                } else if ("default".equals(t) || "portable".equals(t)) {
                    out.addAll(defaultSet());
                } else {
                    out.add(parse(t));
                }
            }
        }
        return out.isEmpty() ? defaultSet() : out;
    }

    /**
     * Validates a relative item path inside a component against traversal, control chars,
     * hidden internal stores, credential files, and machine-bound configs.
     */
    public String validateRelativePath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            throw new IllegalArgumentException("Item path must not be empty");
        }
        String p = rawPath.trim().replace('\\', '/');
        while (p.startsWith("./")) {
            p = p.substring(2);
        }
        if (p.isEmpty() || p.startsWith("/") || p.endsWith("/") || p.length() > 512) {
            throw new IllegalArgumentException("Invalid relative component path: " + rawPath);
        }
        for (int i = 0; i < p.length(); i++) {
            char c = p.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                throw new IllegalArgumentException("Component path contains control characters: " + rawPath);
            }
        }
        String[] segments = p.split("/", -1);
        for (String seg : segments) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
                throw new IllegalArgumentException("Path traversal not allowed in component path: " + rawPath);
            }
            if (seg.startsWith(".") || seg.endsWith(".lock")
                    || seg.endsWith(".db") || seg.endsWith(".db-wal") || seg.endsWith(".db-shm")
                    || seg.endsWith(".sqlite") || seg.endsWith(".sqlite-wal") || seg.endsWith(".sqlite-shm")) {
                throw new IllegalArgumentException("Internal runtime or index path not permitted: " + rawPath);
            }
        }
        String fileName = segments[segments.length - 1].toLowerCase(Locale.ROOT);
        if (fileName.equals("auth.json") || fileName.equals(".credentials.json") || fileName.equals("credentials.json")) {
            throw new IllegalArgumentException("Credential files are never exposed through harness sources: " + rawPath);
        }
        if (this == CONFIG && FORBIDDEN_CONFIG_FILES.contains(fileName)) {
            throw new IllegalArgumentException("Machine-bound or secret config file not permitted in harness sources: " + rawPath);
        }
        if (this == TRANSCRIPTS) {
            for (String suffix : TRANSCRIPT_SIDECAR_SUFFIXES) {
                if (fileName.endsWith(suffix)) {
                    throw new IllegalArgumentException("Internal transcript sidecar file excluded from transcripts: " + rawPath);
                }
            }
        }
        return p;
    }

    /** Non-throwing check used when filtering directory listings. */
    public boolean isAllowedRelativePath(String rawPath) {
        try {
            validateRelativePath(rawPath);
            return true;
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }
}
