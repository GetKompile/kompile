/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.sync.PeerHostControlHandler;
import ai.kompile.cli.main.sync.PeerServer;
import ai.kompile.cli.main.sync.PeerService;
import ai.kompile.cli.main.sync.PeerTls;
import ai.kompile.cli.main.sync.SyncProtocol;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies:
 * 1. DynamicToolManager exposes the {@code computer} group (computer/phone/browser) and aliases.
 * 2. PeerTool exposes {@code action="host_computer"} with computer-permission gating,
 *    supervised-child protection, batch support, and inline multimodal screenshot forwarding
 *    over a real pinned-TLS loopback PeerServer + PeerHostControlHandler.
 */
class ComputerDiscoveryAndPeerHostControlTest {

    private static final ObjectMapper OM = JsonUtils.standardMapper();

    @Test
    void dynamicToolManagerExposesComputerGroupAndAliases() {
        DynamicToolManager dtm = new DynamicToolManager();
        ComputerTool computer = new ComputerTool();
        PhoneTool phone = new PhoneTool();
        BrowserTool browser = new BrowserTool();
        dtm.register(computer.id(), computer.description(), computer.parameterSchema());
        dtm.register(phone.id(), phone.description(), phone.parameterSchema());
        dtm.register(browser.id(), browser.description(), browser.parameterSchema());

        assertTrue(dtm.isGroupKnown("computer"));
        for (String alias : List.of("gui", "desktop", "screen", "mouse", "phone", "mobile")) {
            assertEquals("computer", DynamicToolManager.resolveGroupName(alias),
                    "alias '" + alias + "' should map to computer group");
        }
        assertFalse(dtm.getActiveToolIds().contains("computer"));
        assertFalse(dtm.getActiveToolIds().contains("phone"));

        List<String> activated = dtm.activateGroup("gui");
        assertTrue(activated.containsAll(List.of("computer", "phone", "browser")),
                "activating computer/gui group must expose computer, phone, and browser: " + activated);
        assertTrue(dtm.getActiveToolIds().containsAll(List.of("computer", "phone", "browser")));
        assertEquals(List.of("computer"), dtm.findGroupsForTool("computer"));
        assertEquals(List.of("computer"), dtm.findGroupsForTool("phone"));
    }

    @Test
    void peerToolEnforcesComputerPermissionAndSupervisedChildForHostComputer(@TempDir Path temp) throws Exception {
        PeerTool tool = new PeerTool(null, temp);
        assertTrue(tool.parameterSchema().path("properties").path("action").toString().contains("host_computer"));
        assertTrue(tool.parameterSchema().path("properties").has("subAction"));
        assertTrue(tool.parameterSchema().path("properties").has("withScreenshot"));
        assertTrue(tool.parameterSchema().path("properties").has("actions"));

        // Supervised child cannot execute mutating host_computer actions
        ToolContext childCtx = new ToolContext("child", null, null, temp, null);
        childCtx.markSupervisedChild();
        ObjectNode move = OM.createObjectNode()
                .put("action", "host_computer")
                .put("peer", "workstation")
                .put("subAction", "move")
                .put("x", 100)
                .put("y", 200)
                .put("confirmed", true);
        ToolResult childRes = tool.execute(move, childCtx);
        assertTrue(childRes.isError());
        assertTrue(childRes.getOutput().contains("Delegated children"));

        // Permission check uses "computer" (DENY must block even when webfetch is ALLOW)
        PermissionService perms = new PermissionService();
        perms.setUserOverride("webfetch", PermissionService.PermissionLevel.ALLOW);
        perms.setUserOverride("computer", PermissionService.PermissionLevel.DENY);
        ToolContext deniedCtx = new ToolContext("sess", null, perms, temp, null);
        assertThrows(ToolExecutionException.class, () -> tool.execute(move, deniedCtx));

        // Missing subAction fails cleanly
        ToolResult badSub = tool.execute(OM.createObjectNode().put("action", "host_computer").put("peer", "x"),
                new ToolContext("sess", null, null, temp, null));
        assertTrue(badSub.isError());
        assertTrue(badSub.getOutput().contains("subAction"));
    }

    @Test
    void peerToolHostComputerMovesMouseAndForwardsInlineScreenshotOverMtls(@TempDir Path temp) throws Exception {
        Path serverHome = temp.resolve("server-home");
        Path serverProj = temp.resolve("server-proj");
        Path clientHome = temp.resolve("client-home");
        Path clientProj = temp.resolve("client-proj");
        var serverCoord = new CoordinationStateManager(serverProj, "host", OM);
        var clientCoord = new CoordinationStateManager(clientProj, "phone", OM);

        try {
            // Initialize server TLS identity + token
            var serverService = new PeerService(serverHome, serverProj, serverCoord);
            ObjectNode initRes = serverService.execute(OM.createObjectNode().put("action", "init").put("confirmed", true));
            String fingerprint = initRes.path("fingerprint").asText();
            Path tokenFile = serverHome.resolve("peer/identity/token");
            String token = PeerTls.readSecret(tokenFile);

            List<String> recordedActions = new ArrayList<>();
            byte[] pngBytes = tinyPng();
            ComputerBackend fakeBackend = new ComputerBackend() {
                @Override public BackendStatus status() {
                    return new BackendStatus(true, "fake-desktop", 1920, 1080, "ok");
                }
                @Override public byte[] captureScreenshot() { return pngBytes; }
                @Override public void click(int x, int y, MouseButton button, int clickCount) {
                    recordedActions.add("click:" + x + "," + y);
                }
                @Override public void moveMouse(int x, int y) {
                    recordedActions.add("move:" + x + "," + y);
                }
                @Override public void drag(int sx, int sy, int ex, int ey) {
                    recordedActions.add("drag:" + sx + "," + sy + "->" + ex + "," + ey);
                }
                @Override public void typeText(String text) { recordedActions.add("type:" + text); }
                @Override public void pressKey(String combo) { recordedActions.add("key:" + combo); }
                @Override public void scroll(int x, int y, int dx, int dy) { recordedActions.add("scroll:" + dx + "," + dy); }
                @Override public void releaseAllInputs() {}
            };

            var overrideMethod = PeerHostControlHandler.class.getDeclaredMethod(
                    "setTestComputerBackendOverride", ComputerBackend.class);
            overrideMethod.setAccessible(true);
            overrideMethod.invoke(null, fakeBackend);
            PeerHostControlHandler handler = new PeerHostControlHandler(
                    serverHome, serverProj, serverCoord, true);

            try (PeerServer server = new PeerServer(
                    "127.0.0.1", 0,
                    PeerTls.serverContext(serverHome.resolve("peer/identity/identity.p12"),
                            serverHome.resolve("peer/identity/password")),
                    token,
                    () -> req -> {
                        if (PeerHostControlHandler.OP_HOST_COMPUTER.equals(req.path("op").asText())) {
                            try {
                                return handler.handle(req);
                            } catch (java.io.IOException e) {
                                return SyncProtocol.error(req.path("id").asInt(), e.getMessage());
                            }
                        }
                        return SyncProtocol.ok(req.path("id").asInt());
                    })) {

                // Pair clientHome -> server
                var clientService = new PeerService(clientHome, clientProj, clientCoord);
                clientService.execute(OM.createObjectNode()
                        .put("action", "add")
                        .put("peer", "my-pc")
                        .put("address", "tls://127.0.0.1:" + server.port())
                        .put("fingerprint", fingerprint)
                        .put("tokenFile", tokenFile.toString())
                        .put("confirmed", true));

                PermissionService perms = new PermissionService();
                perms.setUserOverride("computer", PermissionService.PermissionLevel.ALLOW);
                ToolContext ctx = new ToolContext("phone-chat", null, perms, clientProj, null);
                PeerTool peerTool = new PeerTool(clientCoord, clientHome);

                // 1. Move mouse + request inline screenshot
                ObjectNode moveArgs = OM.createObjectNode()
                        .put("action", "host_computer")
                        .put("peer", "my-pc")
                        .put("subAction", "move")
                        .put("x", 420)
                        .put("y", 240)
                        .put("confirmed", true)
                        .put("withScreenshot", true);
                ToolResult moveResult = peerTool.execute(moveArgs, ctx);
                assertFalse(moveResult.isError(), "host_computer move failed: " + moveResult.getOutput());
                assertTrue(recordedActions.contains("move:420,240"), "Backend should receive move: " + recordedActions);
                assertTrue(moveResult.hasImages(), "withScreenshot=true must attach inline ImageContent");
                assertEquals(1, moveResult.getImages().size());
                ToolResult.ImageContent img = moveResult.getImages().get(0);
                assertTrue(img.mimeType().startsWith("image/"));
                assertTrue(Base64.getDecoder().decode(img.base64Data()).length > 0);
                assertFalse(moveResult.getOutput().contains("data:image/"),
                        "Text output must not dump raw base64 dataUrl: " + moveResult.getOutput());
                assertTrue(moveResult.getOutput().contains("<inline image attached>"));

                // 2. Batch multiple mouse moves in one turn
                ObjectNode batchArgs = OM.createObjectNode()
                        .put("action", "host_computer")
                        .put("peer", "my-pc")
                        .put("subAction", "batch")
                        .put("confirmed", true);
                ArrayNode steps = batchArgs.putArray("actions");
                steps.addObject().put("action", "move").put("x", 100).put("y", 100);
                steps.addObject().put("action", "move").put("x", 300).put("y", 300);
                ToolResult batchResult = peerTool.execute(batchArgs, ctx);
                assertFalse(batchResult.isError(), "host_computer batch failed: " + batchResult.getOutput());
                assertTrue(recordedActions.contains("move:100,100"));
                assertTrue(recordedActions.contains("move:300,300"));
            } finally {
                overrideMethod.invoke(null, new Object[]{null});
            }
        } finally {
            serverCoord.shutdown();
            clientCoord.shutdown();
        }
    }

    private static byte[] tinyPng() throws Exception {
        BufferedImage img = new BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB);
        img.setRGB(0, 0, 0xFF336699);
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ImageIO.write(img, "png", baos);
        return baos.toByteArray();
    }
}
