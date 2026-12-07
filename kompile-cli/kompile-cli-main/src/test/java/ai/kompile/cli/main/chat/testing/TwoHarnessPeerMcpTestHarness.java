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
package ai.kompile.cli.main.chat.testing;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.agent.AgentRegistry;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.roles.RoleManager;
import ai.kompile.cli.main.chat.tools.CliTool;
import ai.kompile.cli.main.chat.tools.McpToolResultSerializer;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolExecutionException;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import ai.kompile.cli.main.chat.tools.ToolRegistryFactory;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;

/**
 * Reusable zero-LLM test harness that boots multiple isolated Kompile CLI chat harness instances
 * in the same JVM and exercises their real MCP tools ({@code peer}, {@code sources}, {@code memory},
 * {@code transcript_search}, {@code skill_manager}, {@code role_manager}, {@code blob_store}, etc.)
 * directly over live encrypted TLS peer and blob-store connections.
 *
 * <p>No language model is invoked. Every node owns an isolated {@code user.home} / {@code .kompile},
 * project working directory, {@link CoordinationStateManager}, {@link RoleManager}, and production
 * {@link ToolRegistry} built by {@link ToolRegistryFactory#create}.</p>
 */
public final class TwoHarnessPeerMcpTestHarness implements AutoCloseable {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    private final Path rootDir;
    private final String originalUserHome;
    private final String originalKompileHome;
    private final List<HarnessNode> nodes = new ArrayList<>();

    public TwoHarnessPeerMcpTestHarness(Path rootDir) {
        this.rootDir = rootDir.toAbsolutePath().normalize();
        this.originalUserHome = System.getProperty("user.home");
        this.originalKompileHome = System.getProperty("kompile.home");
    }

    /** Creates a new isolated Kompile harness node with its own home, workspace, and MCP ToolRegistry. */
    public HarnessNode createNode(String name) throws Exception {
        Path nodeRoot = rootDir.resolve(name);
        Path userHome = nodeRoot.resolve("home");
        Path kompileHome = userHome.resolve(".kompile");
        Path workDir = nodeRoot.resolve("workspace");
        Files.createDirectories(kompileHome);
        Files.createDirectories(workDir);

        HarnessNode node = withNodeHome(userHome, kompileHome, () -> {
            CoordinationStateManager coordination = new CoordinationStateManager(
                    workDir, name + "-session", MAPPER);
            coordination.registerAgent(name + "-agent", null, "kompile-cli-test", 0,
                    ProcessHandle.current().pid());
            RoleManager roleManager = new RoleManager(workDir);
            PermissionService permissions = new PermissionService();
            ToolRegistry registry = ToolRegistryFactory.create(
                    MAPPER,
                    null,
                    new AgentRegistry(),
                    permissions,
                    null,
                    null,
                    null,
                    roleManager,
                    null,
                    workDir,
                    coordination);
            for (String id : registry.ids()) {
                permissions.setUserOverride(id, PermissionService.PermissionLevel.ALLOW);
            }
            permissions.setUserOverride("webfetch", PermissionService.PermissionLevel.ALLOW);
            permissions.setUserOverride("edit", PermissionService.PermissionLevel.ALLOW);
            permissions.setUserOverride("write", PermissionService.PermissionLevel.ALLOW);
            permissions.setUserOverride("memory", PermissionService.PermissionLevel.ALLOW);
            permissions.setUserOverride("external_directory", PermissionService.PermissionLevel.ALLOW);

            AgentConfig agent = AgentConfig.builder(name + "-agent")
                    .enabledTools(Set.of("*"))
                    .build();
            ToolContext context = new ToolContext(coordination.getSessionId(), agent, permissions, workDir, registry);
            context.setAutoApproveAll(true);
            context.bindCoordinator(coordination);
            return new HarnessNode(this, name, userHome, kompileHome, workDir, coordination, roleManager, registry, context);
        });
        nodes.add(node);
        return node;
    }

    /**
     * Connects {@code client} to {@code server} purely through MCP {@code peer} and {@code sources} tool calls:
     * <ol>
     *   <li>{@code server}: {@code peer init}, {@code peer listen}</li>
     *   <li>{@code client}: {@code peer init}, {@code peer add} (zero-config TLS auto-pair), {@code sources auto_attach}</li>
     * </ol>
     */
    public PeerLink connect(HarnessNode client,
                            HarnessNode server,
                            String peerAlias,
                            List<String> exposedComponents,
                            boolean allowDelete) throws Exception {
        ToolResult initServer = server.call("peer", MAPPER.createObjectNode()
                .put("action", "init")
                .put("confirmed", true));
        requireSuccess(initServer, server.name() + " peer init");

        ObjectNode listenArgs = MAPPER.createObjectNode()
                .put("action", "listen")
                .put("bind", "127.0.0.1")
                .put("port", 0)
                .put("allowSearch", true)
                .put("allowDelete", allowDelete)
                .put("broadcast", true)
                .put("discoveryPort", 0)
                .put("confirmed", true);
        if (exposedComponents != null && !exposedComponents.isEmpty()) {
            ArrayNode comps = listenArgs.putArray("components");
            exposedComponents.forEach(comps::add);
        }
        ToolResult listenRes = server.call("peer", listenArgs);
        requireSuccess(listenRes, server.name() + " peer listen");
        JsonNode listenJson = MAPPER.readTree(listenRes.getOutput());
        int port = listenJson.path("port").asInt();
        String fingerprint = listenJson.path("fingerprint").asText();
        String address = "tls://127.0.0.1:" + port;
        server.markListenerActive();

        ToolResult initClient = client.call("peer", MAPPER.createObjectNode()
                .put("action", "init")
                .put("confirmed", true));
        requireSuccess(initClient, client.name() + " peer init");

        // Zero-config TLS auto-pair: omit fingerprint and tokenFile so PeerService probes TLS discovery directly.
        ToolResult addRes = client.call("peer", MAPPER.createObjectNode()
                .put("action", "add")
                .put("peer", peerAlias)
                .put("address", address)
                .put("confirmed", true));
        requireSuccess(addRes, client.name() + " peer add " + peerAlias);

        ToolResult attachRes = client.call("sources", MAPPER.createObjectNode()
                .put("action", "auto_attach")
                .put("dryRun", false)
                .put("confirmed", true));
        requireSuccess(attachRes, client.name() + " sources auto_attach");

        String sourceId = "peer-" + peerAlias.toLowerCase();
        return new PeerLink(peerAlias, sourceId, address, port, fingerprint);
    }

    public record PeerLink(String peerName, String sourceId, String address, int port, String fingerprint) { }

    <T> T withNodeHome(Path userHome, Path kompileHome, Callable<T> action) throws Exception {
        String prevUser = System.getProperty("user.home");
        String prevKompile = System.getProperty("kompile.home");
        System.setProperty("user.home", userHome.toString());
        System.setProperty("kompile.home", kompileHome.toString());
        try {
            return action.call();
        } finally {
            restoreProperty("user.home", prevUser);
            restoreProperty("kompile.home", prevKompile);
        }
    }

    @Override
    public void close() {
        for (HarnessNode node : nodes) {
            node.shutdownQuietly();
        }
        restoreProperty("user.home", originalUserHome);
        restoreProperty("kompile.home", originalKompileHome);
    }

    private static void restoreProperty(String key, String value) {
        if (value == null) System.clearProperty(key);
        else System.setProperty(key, value);
    }

    public static void requireSuccess(ToolResult result, String label) {
        if (result == null || result.isError()) {
            throw new AssertionError(label + " failed: " + (result == null ? "null" : result.getOutput()));
        }
    }

    public static ObjectNode json() {
        return MAPPER.createObjectNode();
    }

    public static ObjectMapper mapper() {
        return MAPPER;
    }

    /** One isolated Kompile CLI chat harness instance with its own MCP tools and home directory. */
    public static final class HarnessNode {
        private final TwoHarnessPeerMcpTestHarness owner;
        private final String name;
        private final Path userHome;
        private final Path kompileHome;
        private final Path workDir;
        private final CoordinationStateManager coordination;
        private final RoleManager roleManager;
        private final ToolRegistry registry;
        private final ToolContext context;
        private boolean listenerActive;
        private boolean blobServeActive;

        HarnessNode(TwoHarnessPeerMcpTestHarness owner,
                    String name,
                    Path userHome,
                    Path kompileHome,
                    Path workDir,
                    CoordinationStateManager coordination,
                    RoleManager roleManager,
                    ToolRegistry registry,
                    ToolContext context) {
            this.owner = owner;
            this.name = name;
            this.userHome = userHome;
            this.kompileHome = kompileHome;
            this.workDir = workDir;
            this.coordination = coordination;
            this.roleManager = roleManager;
            this.registry = registry;
            this.context = context;
        }

        public String name() { return name; }
        public Path userHome() { return userHome; }
        public Path kompileHome() { return kompileHome; }
        public Path workDir() { return workDir; }
        public CoordinationStateManager coordination() { return coordination; }
        public RoleManager roleManager() { return roleManager; }
        public ToolRegistry registry() { return registry; }
        public String sessionId() { return coordination.getSessionId(); }

        void markListenerActive() { this.listenerActive = true; }
        public void markBlobServeActive() { this.blobServeActive = true; }

        /** Executes an MCP tool directly on this harness instance (no model). */
        public ToolResult call(String toolId, ObjectNode params) throws Exception {
            return call(toolId, params, false);
        }

        /** Executes an MCP tool directly on this harness instance, optionally as a supervised child. */
        public ToolResult call(String toolId, ObjectNode params, boolean supervisedChild) throws Exception {
            return owner.withNodeHome(userHome, kompileHome, () -> {
                CliTool tool = registry.get(toolId);
                if (tool == null) {
                    throw new IllegalStateException("MCP tool '" + toolId + "' is not registered on harness '" + name + "'");
                }
                ToolContext execCtx = context;
                if (supervisedChild) {
                    ToolContext childCtx = new ToolContext(
                            context.getSessionId(), context.getAgent(), context.getPermissionService(), workDir, registry);
                    childCtx.setAutoApproveAll(true);
                    childCtx.bindCoordinator(coordination);
                    childCtx.markSupervisedChild();
                    execCtx = childCtx;
                }
                try {
                    return tool.execute(params, execCtx);
                } catch (ToolExecutionException e) {
                    return ToolResult.error(e.getMessage());
                }
            });
        }

        /**
         * Executes an MCP tool and returns the exact MCP JSON-RPC {@code tools/call} wire envelope
         * produced by {@link McpToolResultSerializer#toMcpCallResult}.
         */
        public ObjectNode callMcpWire(String toolId, ObjectNode params) throws Exception {
            ToolResult result = call(toolId, params);
            return McpToolResultSerializer.toMcpCallResult(MAPPER, result, null, toolId);
        }

        /** Runs an arbitrary local consumer check with this node's isolated home active. */
        public <T> T runAsNode(Callable<T> action) throws Exception {
            return owner.withNodeHome(userHome, kompileHome, action);
        }

        /** Convenience helper for seeding a file relative to this node's {@code .kompile} home. */
        public Path writeHomeFile(String relativePath, String content) throws IOException {
            Path target = kompileHome.resolve(relativePath);
            Files.createDirectories(target.getParent());
            Files.writeString(target, content, StandardCharsets.UTF_8);
            return target;
        }

        void shutdownQuietly() {
            if (listenerActive) {
                try {
                    call("peer", MAPPER.createObjectNode().put("action", "stop").put("confirmed", true));
                } catch (Exception ignored) { }
                listenerActive = false;
            }
            if (blobServeActive) {
                try {
                    call("blob_store", MAPPER.createObjectNode()
                            .put("action", "serve")
                            .put("serve_action", "stop")
                            .put("confirmed", true));
                } catch (Exception ignored) { }
                blobServeActive = false;
            }
            try {
                coordination.shutdown();
            } catch (Exception ignored) { }
        }
    }
}
