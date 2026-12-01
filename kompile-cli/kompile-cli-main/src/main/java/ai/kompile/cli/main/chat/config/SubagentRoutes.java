/*
 *   Copyright 2026 Kompile Inc.
 *
 *   Licensed under the Apache License, Version 2.0 (the "License");
 *   you may not use this file except in compliance with the License.
 *   You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 *   Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *   See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package ai.kompile.cli.main.chat.config;

import ai.kompile.cli.main.chat.SessionModelLadder.ModelRung;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Which route and login a Kompile subagent runs on. A subagent never borrows the parent
 * chat's credential: its route comes from the dispatch, else its role's route, else the
 * default route here, and a route that authenticates with a Kompile-held secret must name
 * the stored credential it bills ({@link ChatConfig#usesKompileCredential()}).
 *
 * <p>Stored in {@code ~/.kompile/config/subagent-config.json} next to the admission and
 * harness keys, as references only (never credential values):</p>
 * <pre>
 * "routes": {
 *   "default": {"provider": "openai", "authenticationMethod": "oauth", "credentialName": "work", "model": "gpt-5.1"},
 *   "roles":   {"reviewer": {"provider": "anthropic", "authenticationMethod": "native"}}
 * }
 * </pre>
 * Every field is optional; an omitted provider keeps the parent's provider (but not its login).
 */
public record SubagentRoutes(ModelRung defaultRoute, Map<String, ModelRung> roleRoutes) {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Shared schema text for the dispatch {@code credential} parameter. */
    public static final String CREDENTIAL_PARAM = "Stored credential NAME (never a secret) the child bills, "
            + "from `kompile auth list <provider>`. Overrides the /subagent-config route's credential. A child "
            + "never borrows the delegating session's login: a route that bills a Kompile-held credential "
            + "needs one here or in /subagent-config, else the dispatch is refused.";

    public SubagentRoutes {
        roleRoutes = roleRoutes == null ? Map.of() : Map.copyOf(roleRoutes);
    }

    public static SubagentRoutes none() { return new SubagentRoutes(null, Map.of()); }

    public static Path path() { return SubagentHarnessConfig.path(); }

    public static SubagentRoutes load() throws IOException { return load(path()); }

    /** Unreadable routes fail the dispatch: guessing a route here would pick a login. */
    public static SubagentRoutes load(Path path) throws IOException {
        if (path == null || Files.notExists(path)) return none();
        JsonNode root = JSON.readTree(path.toFile());
        JsonNode routes = root == null ? null : root.get("routes");
        if (routes == null || routes.isNull()) return none();
        try {
            if (!routes.isObject()) throw new IllegalArgumentException("routes must be an object");
            ModelRung fallback = rung(routes.get("default"), "routes.default");
            Map<String, ModelRung> roles = new LinkedHashMap<>();
            JsonNode roleNodes = routes.get("roles");
            if (roleNodes != null && !roleNodes.isNull()) {
                if (!roleNodes.isObject()) throw new IllegalArgumentException("routes.roles must be an object");
                var names = roleNodes.fieldNames();
                while (names.hasNext()) {
                    String role = names.next();
                    ModelRung route = rung(roleNodes.get(role), "routes.roles." + role);
                    if (route != null) roles.put(key(role), route);
                }
            }
            return new SubagentRoutes(fallback, roles);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid subagent routes at " + path + ": " + invalid.getMessage(), invalid);
        }
    }

    /** The role's route, else the default route, else null (no configured route). */
    public ModelRung routeFor(String role) {
        if (role != null && !role.isBlank()) {
            ModelRung route = roleRoutes.get(key(role));
            if (route != null) return route;
        }
        return defaultRoute;
    }

    public SubagentRoutes withDefault(ModelRung route) {
        return new SubagentRoutes(route, roleRoutes);
    }

    public SubagentRoutes withRole(String role, ModelRung route) {
        if (role == null || role.isBlank()) throw new IllegalArgumentException("Role name is required");
        Map<String, ModelRung> roles = new LinkedHashMap<>(roleRoutes);
        if (route == null) roles.remove(key(role)); else roles.put(key(role), route);
        return new SubagentRoutes(defaultRoute, roles);
    }

    /** Rewrites only {@code routes}; the admission and harness keys in the same file are kept. */
    public void save(Path path) throws IOException {
        Path target = path.toAbsolutePath();
        Files.createDirectories(target.getParent());
        ObjectNode root = null;
        if (Files.exists(target)) {
            JsonNode existing = JSON.readTree(target.toFile());
            if (existing != null && existing.isObject()) root = (ObjectNode) existing;
        }
        if (root == null) root = JSON.createObjectNode();
        ObjectNode routes = root.putObject("routes");
        if (defaultRoute != null) write(routes.putObject("default"), defaultRoute);
        if (!roleRoutes.isEmpty()) {
            ObjectNode roles = routes.putObject("roles");
            roleRoutes.forEach((role, route) -> write(roles.putObject(role), route));
        }
        Path temp = Files.createTempFile(target.getParent(), "subagent-config-", ".tmp");
        try {
            JSON.writerWithDefaultPrettyPrinter().writeValue(temp.toFile(), root);
            try { Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException e) { Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(temp); }
    }

    /** One-line form for status output: provider/model, auth method and credential reference. */
    public static String describe(ModelRung route) {
        if (route == null) return "not configured";
        StringBuilder text = new StringBuilder(route.provider() == null ? "(parent provider)" : route.provider());
        if (route.model() != null && !route.model().isBlank()) text.append('/').append(route.model());
        if (route.authenticationMethod() != null) text.append(" auth=").append(route.authenticationMethod());
        if (route.credentialName() != null) text.append(" credential=").append(route.credentialName());
        if (route.thinking() != null) text.append(" thinking=").append(route.thinking());
        return text.toString();
    }

    private static ModelRung rung(JsonNode node, String field) {
        if (node == null || node.isNull()) return null;
        if (!node.isObject()) throw new IllegalArgumentException(field + " must be an object");
        return new ModelRung(text(node, "provider", field), text(node, "model", field),
                text(node, "credentialName", field), null, text(node, "thinking", field),
                text(node, "authenticationMethod", field));
    }

    private static String text(JsonNode node, String name, String field) {
        JsonNode value = node.get(name);
        if (value == null || value.isNull()) return null;
        if (!value.isTextual()) throw new IllegalArgumentException(field + "." + name + " must be a string");
        return value.textValue();
    }

    private static void write(ObjectNode entry, ModelRung route) {
        // Explicit allowlist: references only, never credential values.
        if (route.provider() != null) entry.put("provider", route.provider());
        if (route.model() != null && !route.model().isBlank()) entry.put("model", route.model());
        if (route.authenticationMethod() != null) entry.put("authenticationMethod", route.authenticationMethod());
        if (route.credentialName() != null) entry.put("credentialName", route.credentialName());
        if (route.thinking() != null) entry.put("thinking", route.thinking());
    }

    private static String key(String role) {
        return role.trim().toLowerCase(Locale.ROOT);
    }
}
