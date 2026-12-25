/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.sync;

import ai.kompile.cli.main.chat.tools.ComputerBackend;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.*;

class PeerHostComputerTest {

    @TempDir
    Path temp;

    @AfterEach
    void clearOverride() {
        PeerHostControlHandler.setTestComputerBackendOverride(null);
    }

    @Test
    void peerHostComputerIsFailClosedWhenDisabledAndWorksOverMtlsWhenOptedIn() throws Exception {
        List<String> recorded = new ArrayList<>();
        PeerHostControlHandler.setTestComputerBackendOverride(new ComputerBackend() {
            @Override public BackendStatus status() {
                return new BackendStatus(true, "docker:peer-desktop", 1280, 720, "Peer desktop ready");
            }
            @Override public byte[] captureScreenshot() throws IOException {
                BufferedImage img = new BufferedImage(320, 180, BufferedImage.TYPE_INT_RGB);
                Graphics2D g = img.createGraphics();
                g.setColor(Color.BLUE);
                g.fillRect(0, 0, 320, 180);
                g.dispose();
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                ImageIO.write(img, "png", baos);
                return baos.toByteArray();
            }
            @Override public void click(int x, int y, MouseButton button, int count) {
                recorded.add("click:" + x + "," + y);
            }
            @Override public void moveMouse(int x, int y) { }
            @Override public void drag(int sx, int sy, int ex, int ey) { }
            @Override public void typeText(String text) { recorded.add("type:" + text); }
            @Override public void pressKey(String keyCombo) { }
            @Override public void scroll(int x, int y, int dx, int dy) { }
            @Override public void releaseAllInputs() { }
        });

        Path serverHome = Files.createDirectories(temp.resolve("srv-cua"));
        Path clientHome = Files.createDirectories(temp.resolve("cli-cua"));
        Path project = Files.createDirectories(temp.resolve("proj-cua"));
        Path idDir = serverHome.resolve("peer/identity");
        PeerTls.init(idDir);
        String token = PeerTls.readSecret(idDir.resolve("token"));
        String fingerprint = PeerTls.fingerprint(idDir.resolve("identity.p12"), idDir.resolve("password"));
        SyncPaths mounts = SyncPaths.configured(serverHome, SyncScope.GLOBAL, temp);
        CoordinationStateManager srvCoord = new CoordinationStateManager(project, "srv-cua", SyncProtocol.mapper());
        CoordinationStateManager cliCoord = new CoordinationStateManager(project, "cli-cua", SyncProtocol.mapper());

        // 1. Fail-closed when allowHostControl=false
        try (PeerServer closedServer = new PeerServer("127.0.0.1", 0,
                PeerTls.serverContext(idDir.resolve("identity.p12"), idDir.resolve("password")),
                token,
                () -> PeerService.handler(mounts, List.of("skills"), srvCoord, false, false, false,
                        false, true, true, false, List.of("skills"), new ReentrantLock(), null, null, project))) {
            registerPeer(clientHome, "closed-box", "127.0.0.1", closedServer.port(), fingerprint, token);
            PeerService client = new PeerService(clientHome, project, cliCoord);
            IOException denied = assertThrows(IOException.class, () -> client.execute(
                    SyncProtocol.mapper().createObjectNode()
                            .put("action", "host_computer")
                            .put("subAction", "screenshot")
                            .put("peer", "closed-box")));
            assertTrue(denied.getMessage().toLowerCase().contains("disabled"));
        }

        // 2. Allowed when allowHostControl=true
        try (PeerServer openServer = new PeerServer("127.0.0.1", 0,
                PeerTls.serverContext(idDir.resolve("identity.p12"), idDir.resolve("password")),
                token,
                () -> PeerService.handler(mounts, List.of("skills"), srvCoord, false, false, false,
                        false, true, true, true, List.of("skills"), new ReentrantLock(), null, null, project))) {
            registerPeer(clientHome, "desktop-box", "127.0.0.1", openServer.port(), fingerprint, token);
            PeerService client = new PeerService(clientHome, project, cliCoord);

            ObjectNode shot = client.execute(SyncProtocol.mapper().createObjectNode()
                    .put("action", "host_computer")
                    .put("subAction", "screenshot")
                    .put("peer", "desktop-box"));
            assertTrue(shot.path("ok").asBoolean(), "shot=" + shot);
            assertTrue(shot.path("image").path("dataUrl").asText().startsWith("data:image/"));

            // Mutating click requires confirmed=true
            assertThrows(IllegalArgumentException.class, () -> client.execute(
                    SyncProtocol.mapper().createObjectNode()
                            .put("action", "host_computer")
                            .put("subAction", "click")
                            .put("x", 500).put("y", 500)
                            .put("coord_mode", "normalized-1000")
                            .put("peer", "desktop-box")));

            // Confirmed click + updated screenshot succeeds
            ObjectNode clicked = client.execute(SyncProtocol.mapper().createObjectNode()
                    .put("action", "host_computer")
                    .put("subAction", "click")
                    .put("x", 500).put("y", 500)
                    .put("coord_mode", "normalized-1000")
                    .put("withScreenshot", true)
                    .put("confirmed", true)
                    .put("peer", "desktop-box"));
            assertTrue(clicked.path("ok").asBoolean(), "clicked=" + clicked);
            assertTrue(clicked.path("image").path("dataUrl").asText().startsWith("data:image/"));
            assertEquals(List.of("click:640,360"), recorded);
        }
    }

    private static void registerPeer(Path clientHome, String name, String host, int port,
                                     String fingerprint, String token) throws IOException {
        Path tokens = Files.createDirectories(clientHome.resolve("peer/tokens"));
        Path tokenFile = tokens.resolve(name + ".token");
        Files.writeString(tokenFile, token + "\n", StandardCharsets.UTF_8);
        try {
            Files.setPosixFilePermissions(tokenFile, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException ignored) {
        }
        SyncPeerStore store = new SyncPeerStore(clientHome);
        ObjectNode peer = SyncProtocol.mapper().createObjectNode()
                .put("address", "tls://" + host + ":" + port)
                .put("fingerprint", fingerprint)
                .put("tokenFile", tokenFile.toString());
        store.savePeer(name, peer);
    }
}
