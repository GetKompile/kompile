/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.web.controllers;

import ai.kompile.app.services.agent.HarnessComputerWebService;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class HarnessComputerControllerTest {

    @TempDir
    Path temp;

    @Test
    void statusScreenshotConfirmedActionAndReplaysForwardToKompileComputerCli() throws Exception {
        AtomicReference<List<String>> lastArgs = new AtomicReference<>();
        HarnessComputerWebService service = new HarnessComputerWebService((args, timeout) -> {
            lastArgs.set(args);
            if (args.contains("status")) {
                return new HarnessComputerWebService.CommandOutcome(0,
                        "{\"ok\":true,\"target\":\"local\",\"backend\":\"docker:sandbox\",\"available\":true,\"screenWidth\":1280,\"screenHeight\":720}",
                        "");
            }
            if (args.contains("screenshot")) {
                return new HarnessComputerWebService.CommandOutcome(0,
                        "{\"ok\":true,\"target\":\"workstation\",\"image\":{\"mimeType\":\"image/png\",\"dataUrl\":\"data:image/png;base64,iVBORw0KGgo=\",\"width\":1280,\"height\":720}}",
                        "");
            }
            if (args.contains("replay") && args.contains("list")) {
                return new HarnessComputerWebService.CommandOutcome(0,
                        "{\"ok\":true,\"recordings\":[{\"recordingId\":\"rec-1\",\"eventCount\":3,\"uniqueFrames\":2}]}",
                        "");
            }
            if (args.contains("replay") && args.contains("show")) {
                return new HarnessComputerWebService.CommandOutcome(0,
                        "{\"ok\":true,\"meta\":{\"recordingId\":\"rec-1\"},\"events\":[{\"seq\":1,\"action\":\"click\",\"frameFile\":\"f-00001.jpg\"}]}",
                        "");
            }
            if (args.contains("replay") && args.contains("delete")) {
                return new HarnessComputerWebService.CommandOutcome(0,
                        "{\"ok\":true,\"recordingId\":\"rec-1\",\"deleted\":true}",
                        "");
            }
            return new HarnessComputerWebService.CommandOutcome(0,
                    "{\"ok\":true,\"output\":\"Clicked left at (640, 360)\",\"image\":{\"mimeType\":\"image/png\",\"dataUrl\":\"data:image/png;base64,AAAA\"}}",
                    "");
        });

        HarnessComputerController controller = new HarnessComputerController(service);

        ObjectNode st = controller.status(null);
        assertTrue(st.path("ok").asBoolean());
        assertEquals(List.of("computer", "status", "--json"), lastArgs.get());

        ObjectNode shot = controller.screenshot(new HarnessComputerController.ScreenshotRequest("workstation", "rec-1"));
        assertTrue(shot.path("ok").asBoolean());
        assertTrue(shot.path("image").path("dataUrl").asText().startsWith("data:image/"));
        assertEquals(List.of("computer", "screenshot", "--json", "--peer", "workstation", "--record", "rec-1"), lastArgs.get());

        // Mutating action without confirm=true must fail with 400 BAD_REQUEST
        ResponseStatusException unconfirmed = assertThrows(ResponseStatusException.class, () ->
                controller.action(new HarnessComputerWebService.ActionRequest(
                        "click", 500.0, 500.0, null, null, null, null, null, null, null,
                        null, null, null, "normalized-1000", "workstation", "rec-1", false, true)));
        assertEquals(400, unconfirmed.getStatusCode().value());

        // Confirmed action succeeds and passes --confirm, --with-screenshot, --peer, and --record
        ObjectNode clicked = controller.action(new HarnessComputerWebService.ActionRequest(
                "click", 500.0, 500.0, null, null, null, null, null, null, null,
                null, null, null, "normalized-1000", "workstation", "rec-1", true, true));
        assertTrue(clicked.path("ok").asBoolean());
        assertTrue(lastArgs.get().contains("--confirm"));
        assertTrue(lastArgs.get().contains("--with-screenshot"));
        assertTrue(lastArgs.get().contains("workstation"));
        assertTrue(lastArgs.get().contains("rec-1"));

        // Stream endpoint sets MJPEG multipart content-type & no-buffering headers
        ResponseEntity<StreamingResponseBody> streamResp = controller.stream(4, "workstation", "rec-1");
        assertEquals(200, streamResp.getStatusCode().value());
        assertTrue(streamResp.getHeaders().getContentType().toString().contains("multipart/x-mixed-replace"));
        assertEquals("no", streamResp.getHeaders().getFirst("X-Accel-Buffering"));

        // Replay list / show / delete
        assertEquals(1, controller.listReplays().path("recordings").size());
        assertEquals("rec-1", controller.getReplay("rec-1").path("meta").path("recordingId").asText());
        assertTrue(controller.deleteReplay("rec-1").path("deleted").asBoolean());
        assertThrows(ResponseStatusException.class, () -> controller.getReplay("../escape"));

        // Direct replay frame read via KompileHome
        String prevHome = System.getProperty("user.home");
        try {
            System.setProperty("user.home", temp.toString());
            Path frameDir = Files.createDirectories(temp.resolve(".kompile/computer-replays/rec-1/frames"));
            byte[] jpegBytes = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xD9};
            Files.write(frameDir.resolve("f-00001.jpg"), jpegBytes);

            ResponseEntity<StreamingResponseBody> frameResp = controller.getReplayFrame("rec-1", "f-00001.jpg");
            assertEquals("image/jpeg", frameResp.getHeaders().getContentType().toString());
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            frameResp.getBody().writeTo(out);
            assertArrayEquals(jpegBytes, out.toByteArray());

            assertThrows(ResponseStatusException.class, () -> controller.getReplayFrame("rec-1", "../meta.json"));
        } finally {
            if (prevHome != null) System.setProperty("user.home", prevHome);
        }
    }

    @Test
    void computerPermissionGetAndSetPersistsWebPermissionSettingsSchema() throws Exception {
        HarnessComputerWebService service = new HarnessComputerWebService((args, timeout) ->
                new HarnessComputerWebService.CommandOutcome(0, "{\"ok\":true}", ""));
        HarnessComputerController controller = new HarnessComputerController(service);

        String prevHome = System.getProperty("user.home");
        try {
            System.setProperty("user.home", temp.toString());

            // Blank sessionId returns default ask without persisting
            ObjectNode unmanaged = controller.getPermission(null, null);
            assertTrue(unmanaged.path("ok").asBoolean());
            assertEquals("ask", unmanaged.path("level").asText());
            assertFalse(unmanaged.path("managed").asBoolean());

            // Valid sessionId before any override exists returns default ask
            ObjectNode initial = controller.getPermission("session_cu_1", null);
            assertTrue(initial.path("ok").asBoolean());
            assertEquals("ask", initial.path("level").asText());
            assertFalse(initial.path("persisted").asBoolean());
            assertTrue(initial.path("managed").asBoolean());
            String canonicalId = initial.path("sessionId").asText();
            String workspace = initial.path("workspace").asText();
            assertFalse(canonicalId.isBlank());
            assertFalse(workspace.isBlank());

            // Unconfirmed POST or invalid level must fail with 400
            ResponseStatusException noConfirm = assertThrows(ResponseStatusException.class, () ->
                    controller.setPermission(new HarnessComputerWebService.PermissionRequest(
                            "session_cu_1", null, "allow", false)));
            assertEquals(400, noConfirm.getStatusCode().value());

            ResponseStatusException badLevel = assertThrows(ResponseStatusException.class, () ->
                    controller.setPermission(new HarnessComputerWebService.PermissionRequest(
                            "session_cu_1", null, "yolo", true)));
            assertEquals(400, badLevel.getStatusCode().value());

            ResponseStatusException badSession = assertThrows(ResponseStatusException.class, () ->
                    controller.setPermission(new HarnessComputerWebService.PermissionRequest(
                            "../escape", null, "allow", true)));
            assertEquals(400, badSession.getStatusCode().value());

            // Confirmed POST writes exact WebPermissionSettings v1 schema
            ObjectNode savedAllow = controller.setPermission(new HarnessComputerWebService.PermissionRequest(
                    "session_cu_1", null, "ALLOW", true));
            assertTrue(savedAllow.path("ok").asBoolean());
            assertEquals("allow", savedAllow.path("level").asText());
            assertTrue(savedAllow.path("persisted").asBoolean());

            Path storeFile = temp.resolve(".kompile/conversations").resolve(canonicalId + ".web-permissions.json");
            assertTrue(Files.isRegularFile(storeFile));
            String rawJson = Files.readString(storeFile);
            assertTrue(rawJson.contains("\"version\":1") || rawJson.contains("\"version\" : 1"));
            assertTrue(rawJson.contains("\"computer\":\"allow\"") || rawJson.contains("\"computer\" : \"allow\""));

            // Unrelated override keys are preserved when updating computer permission
            ObjectNode seed = (ObjectNode) ai.kompile.cli.common.util.JsonUtils.standardMapper().readTree(rawJson);
            ((ObjectNode) seed.get("overrides")).put("bash", "allow");
            ai.kompile.cli.common.util.JsonUtils.standardMapper().writeValue(storeFile.toFile(), seed);

            ObjectNode savedDeny = controller.setPermission(new HarnessComputerWebService.PermissionRequest(
                    "session_cu_1", null, "deny", true));
            assertEquals("deny", savedDeny.path("level").asText());
            ObjectNode afterUpdate = (ObjectNode) ai.kompile.cli.common.util.JsonUtils.standardMapper().readTree(storeFile.toFile());
            assertEquals("allow", afterUpdate.path("overrides").path("bash").asText());
            assertEquals("deny", afterUpdate.path("overrides").path("computer").asText());

            ObjectNode readBack = controller.getPermission("session_cu_1", null);
            assertEquals("deny", readBack.path("level").asText());
            assertTrue(readBack.path("persisted").asBoolean());

            // Workspace scope mismatch fails closed with 400
            afterUpdate.put("workspace", "/nonexistent-other-workspace");
            ai.kompile.cli.common.util.JsonUtils.standardMapper().writeValue(storeFile.toFile(), afterUpdate);
            ResponseStatusException scopeMismatch = assertThrows(ResponseStatusException.class, () ->
                    controller.getPermission("session_cu_1", null));
            assertEquals(400, scopeMismatch.getStatusCode().value());
        } finally {
            if (prevHome != null) System.setProperty("user.home", prevHome);
        }
    }
}
