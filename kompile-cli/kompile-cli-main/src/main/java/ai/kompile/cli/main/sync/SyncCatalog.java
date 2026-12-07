/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.main.sync;

import java.util.List;
import java.util.Map;

/**
 * Static description of everything {@code kompile sync} may synchronize.
 *
 * <p>Sync transfers portable, user-managed content only. Platform binaries,
 * model weights, caches, and logs are deliberately outside this
 * catalog; distribution updates remain the job of {@code kompile update}.
 * External harness settings and file-based credentials require explicit selection.</p>
 */
public final class SyncCatalog {

    private SyncCatalog() {
    }

    /** Protocol marker for this sync implementation. */
    public static final String PROTOCOL = "kompile-sync";
    /** Current protocol version; both peers must match. */
    public static final int PROTOCOL_VERSION = 2;

    /** Portable component families that sync can transfer. */
    public static final String SKILLS = "skills";
    public static final String MEMORIES = "memories";
    public static final String ROLES = "roles";
    public static final String PROMPTS = "prompts";
    public static final String PROVIDER_SKILLS = "provider-skills";
    public static final String AGENTS = "agents";
    public static final String CONFIG = "config";
    public static final String EXTENSIONS = "extensions";

    public static final String HARNESS_SETTINGS = "harness-settings";
    public static final String HARNESS_CREDENTIALS = "harness-credentials";
    public static final String CLI_SETTINGS = "cli-settings";
    public static final String CREDENTIALS = "credentials";
    public static final String TRANSCRIPTS = "transcripts";
    public static final String JUDGE_RECORDS = "judge-records";

    /** Runtime/install artifact families deployed via artifact sync or --bootstrap. */
    public static final String ARTIFACT_LAUNCHER = "launcher";
    public static final String ARTIFACT_CLI = "cli";
    public static final String ARTIFACT_CLI_HARNESS = "cli-harness";
    public static final String ARTIFACT_LOCAL_RUNTIME = "local-runtime";
    public static final String ARTIFACT_AGENT_CLI = "agent-cli";
    public static final String ARTIFACT_APP_CLI = "app-cli";
    public static final String ARTIFACT_MODEL_CLI = "model-cli";
    public static final String ARTIFACT_COMPONENT_CLI = "component-cli";
    public static final String ARTIFACT_REMOTE_CLI = "remote-cli";
    public static final String ARTIFACT_CHAT = "chat";
    public static final String ARTIFACT_CHAT_HARNESS = "chat-harness";
    public static final String ARTIFACT_CONTEXTUAL_INTELLIGENCE = "contextual-intelligence";
    public static final String ARTIFACT_SERVING = "serving";
    public static final String ARTIFACT_BACKEND_LIBS = "backend-libs";
    public static final String ARTIFACT_PLUGINS = "plugins";

    public static final List<String> ARTIFACTS = List.of(
            ARTIFACT_LAUNCHER, ARTIFACT_CLI, ARTIFACT_CLI_HARNESS, ARTIFACT_LOCAL_RUNTIME,
            ARTIFACT_CONTEXTUAL_INTELLIGENCE,
            ARTIFACT_BACKEND_LIBS, ARTIFACT_PLUGINS,
            ARTIFACT_AGENT_CLI, ARTIFACT_APP_CLI,
            ARTIFACT_MODEL_CLI, ARTIFACT_COMPONENT_CLI, ARTIFACT_REMOTE_CLI,
            ARTIFACT_CHAT, ARTIFACT_CHAT_HARNESS, ARTIFACT_SERVING);

    public static final List<String> RUNTIME_ARTIFACTS = List.of(
            ARTIFACT_LOCAL_RUNTIME, ARTIFACT_SERVING, ARTIFACT_BACKEND_LIBS);

    public static final List<String> CLI_ARTIFACTS = List.of(
            ARTIFACT_LAUNCHER, ARTIFACT_CLI, ARTIFACT_AGENT_CLI, ARTIFACT_APP_CLI,
            ARTIFACT_MODEL_CLI, ARTIFACT_COMPONENT_CLI, ARTIFACT_REMOTE_CLI);

    /** Backend-agnostic slim CLI + slim webapp preset (safe for direct copy across OS/arch/GPU lanes). */
    public static final List<String> HARNESS_ARTIFACTS = List.of(
            ARTIFACT_LAUNCHER, ARTIFACT_CLI_HARNESS, ARTIFACT_CHAT_HARNESS, ARTIFACT_REMOTE_CLI);

    /** Portable non-secret component preset. */
    public static final List<String> PORTABLE_COMPONENTS = List.of(
            SKILLS, MEMORIES, ROLES, PROMPTS, PROVIDER_SKILLS, AGENTS, CONFIG);

    /** All opt-in chat state can contain secrets, including transcripts and judge inputs. */
    public static boolean isCliState(String component) {
        return List.of(CLI_SETTINGS, CREDENTIALS, TRANSCRIPTS, JUDGE_RECORDS).contains(component);
    }
    public static boolean isSensitive(String component) { return isHarness(component) || isCliState(component); }
    public static boolean includesSensitive(List<String> components) { return components.stream().anyMatch(SyncCatalog::isSensitive); }

    public static final List<String> COMPONENTS =
            List.of(SKILLS, MEMORIES, ROLES, PROMPTS, PROVIDER_SKILLS, AGENTS, CONFIG, EXTENSIONS,
                    HARNESS_SETTINGS, HARNESS_CREDENTIALS, CLI_SETTINGS, CREDENTIALS, TRANSCRIPTS, JUDGE_RECORDS);

    /** Named presets accepted in --only and --exclude. */
    public static final Map<String, List<String>> PRESETS = Map.of(
            "default", List.of(SKILLS, MEMORIES, ROLES),
            "portable", PORTABLE_COMPONENTS,
            "harnesses", List.of(HARNESS_SETTINGS, HARNESS_CREDENTIALS),
            "cli-state", List.of(CLI_SETTINGS, CREDENTIALS, TRANSCRIPTS, JUDGE_RECORDS),
            "all", COMPONENTS);

    public static boolean isBackendCoupledArtifact(String artifact) {
        return !ARTIFACT_LAUNCHER.equals(artifact)
                && !ARTIFACT_REMOTE_CLI.equals(artifact)
                && !ARTIFACT_CLI_HARNESS.equals(artifact)
                && !ARTIFACT_CHAT_HARNESS.equals(artifact)
                && !ARTIFACT_CONTEXTUAL_INTELLIGENCE.equals(artifact)
                && !ARTIFACT_PLUGINS.equals(artifact);
    }

    public static boolean isArtifact(String name) {
        return ARTIFACTS.contains(name);
    }

    /** Validates and expands requested runtime artifact names/presets. */
    public static List<String> validateArtifacts(List<String> requested) {
        if (requested == null || requested.isEmpty()) {
            return List.of();
        }
        java.util.LinkedHashSet<String> picked = new java.util.LinkedHashSet<>();
        for (String raw : requested) {
            if (raw == null) continue;
            for (String part : raw.split("[,\\s]+")) {
                String token = part.trim().toLowerCase(java.util.Locale.ROOT);
                if (token.isEmpty()) continue;
                switch (token) {
                    case "harness" -> picked.addAll(HARNESS_ARTIFACTS);
                    case "cli-all" -> picked.addAll(CLI_ARTIFACTS);
                    case "runtime" -> picked.addAll(RUNTIME_ARTIFACTS);
                    case "native-runtime" -> picked.add(ARTIFACT_LOCAL_RUNTIME);
                    case "backends", "native-libs" -> picked.add(ARTIFACT_BACKEND_LIBS);
                    case "extensions" -> picked.add(ARTIFACT_PLUGINS);
                    case "all", "all-artifacts" -> picked.addAll(ARTIFACTS);
                    default -> {
                        if (isArtifact(token)) {
                            picked.add(token);
                        } else {
                            throw new IllegalArgumentException("Unknown sync artifact: " + raw
                                    + " (available: " + String.join(", ", ARTIFACTS) + ", harness, runtime, cli-all, all)");
                        }
                    }
                }
            }
        }
        return List.copyOf(picked);
    }

    public static boolean isHarness(String component) {
        return HARNESS_SETTINGS.equals(component) || HARNESS_CREDENTIALS.equals(component);
    }

    public static boolean includesHarness(List<String> components) {
        return components.stream().anyMatch(SyncCatalog::isHarness);
    }

    public static final String HARNESS_WARNING =
            "WARNING: Harness sync copies external agent (Codex/Claude/Gemini/OpenCode/Qwen/Pi/Agy) provider/model settings and, when selected, login credentials. "
            + "Settings may also contain API keys. Only sync to a trusted account/device; close active harnesses first. "
            + "Existing files are replaced, not merged. Claude global state includes MCP settings and project trust decisions. "
            + "Keychain/environment-only credentials are NOT copied; copied refresh tokens may expire or invalidate another login.";

    /** Default selection: the three first-class families. */
    public static final List<String> DEFAULT_COMPONENTS = List.of(SKILLS, MEMORIES, ROLES);

    /**
     * Machine-scoped names that must never be classified into any synced
     * component family. Providers, runtimes, caches, logs, sessions,
     * instances, archives, and credentials all live here.
     */
    public static final List<String> NEVER_SYNCED_NAMES = List.of(
            "bin", "lib", "mvn", "graalvm", "python", "cmake", "backends",
            "components", "models", "llm-cache", "archives", "instances",
            "sessions", "run", "logs", "cache", "config", "conversations",
            "credentials", "auth", "auth.json", "credentials.json",
            "subprocesses", "lsp", "tool-results", "test-milestones",
            "index", "indices", "memory-index", "semantic", "daemon");

    /** Top-level home entries that sync never reads, even when listed explicitly. */
    public static final List<String> NEVER_SYNCED_TOP_LEVEL = List.of(
            "memory/graph.jsonl.tmp", "archived");

    public static boolean isComponent(String name) {
        return COMPONENTS.contains(name);
    }

    /** Validates and normalizes a user-supplied component list. */
    public static List<String> validate(List<String> requested) {
        return validate(requested, List.of());
    }

    /** Validates and normalizes requested components/presets, then removes any excluded entries. */
    public static List<String> validate(List<String> requested, List<String> excluded) {
        java.util.LinkedHashSet<String> picked = new java.util.LinkedHashSet<>();
        if (requested == null || requested.isEmpty()) {
            picked.addAll(DEFAULT_COMPONENTS);
        } else {
            expandInto(requested, picked);
        }
        if (excluded != null && !excluded.isEmpty()) {
            java.util.LinkedHashSet<String> drop = new java.util.LinkedHashSet<>();
            expandInto(excluded, drop);
            picked.removeAll(drop);
            if (picked.isEmpty()) {
                throw new IllegalArgumentException("No sync components remain after applying --exclude.");
            }
        }
        return List.copyOf(picked);
    }

    private static void expandInto(List<String> rawList, java.util.Set<String> target) {
        for (String raw : rawList) {
            if (raw == null) continue;
            for (String part : raw.split("[,\\s]+")) {
                String token = part.trim().toLowerCase(java.util.Locale.ROOT);
                if (token.isEmpty()) continue;
                List<String> preset = PRESETS.get(token);
                if (preset != null) {
                    target.addAll(preset);
                } else if ("plugins".equals(token)) {
                    target.add(EXTENSIONS);
                } else if (isComponent(token)) {
                    target.add(token);
                } else {
                    throw new IllegalArgumentException("Unknown sync component: " + raw
                            + " (available: " + String.join(", ", COMPONENTS)
                            + "; presets: " + String.join(", ", PRESETS.keySet()) + ")");
                }
            }
        }
    }

    /**
     * Resolves the home-relative directory for a component family within a
     * scope root. Global scope roots at the kompile home; project scope roots
     * at the project's {@code .kompile} directory.
     */
    public static String componentDir(String scope, String component) {
        String base = SyncScope.PROJECT.equals(scope) ? ".kompile" : "";
        String leaf;
        switch (component) {
            case SKILLS: leaf = "skills"; break;
            case MEMORIES: leaf = "memory"; break;
            case ROLES: leaf = "roles"; break;
            case PROMPTS: leaf = "system-prompts"; break;
            case PROVIDER_SKILLS: leaf = "provider-skills"; break;
            case AGENTS: leaf = "agents"; break;
            case CONFIG: leaf = "config"; break;
            case EXTENSIONS: leaf = "extensions"; break;
            // Logical mounts only: SyncPaths resolves the allowlisted external files.
            case HARNESS_SETTINGS: leaf = "harness-settings"; break;
            case HARNESS_CREDENTIALS: leaf = "harness-credentials"; break;
            case CLI_SETTINGS, CREDENTIALS: leaf = ""; break;
            case TRANSCRIPTS: leaf = "conversations"; break;
            case JUDGE_RECORDS: leaf = "sessions"; break;
            default: throw new IllegalArgumentException("Unknown component: " + component);
        }
        return base.isEmpty() ? leaf : base + "/" + leaf;
    }

    /** Which home-relative prefix each component mounts for a scope. */
    public static Map<String, String> componentDirs(String scope) {
        java.util.Map<String, String> dirs = new java.util.LinkedHashMap<>();
        for (String c : COMPONENTS) {
            dirs.put(c, componentDir(scope, c));
        }
        return dirs;
    }

    @Override
    public String toString() {
        return "SyncCatalog[" + String.join(", ", COMPONENTS) + "]";
    }
}
