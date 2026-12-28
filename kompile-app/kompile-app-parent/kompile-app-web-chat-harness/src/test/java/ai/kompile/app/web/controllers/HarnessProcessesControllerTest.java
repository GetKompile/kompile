/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.app.web.controllers;

import ai.kompile.app.services.agent.HarnessProcessesWebService;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class HarnessProcessesControllerTest {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @Test
    void delegatesProcessAndSubagentOperationsWithValidation() throws Exception {
        List<List<String>> captured = new ArrayList<>();
        HarnessProcessesWebService service = new HarnessProcessesWebService((args, timeout) -> {
            captured.add(List.copyOf(args));
            if (args.size() >= 2 && "list".equals(args.get(1))) {
                return new HarnessProcessesWebService.CommandOutcome(0,
                        "{\"ok\":true,\"summary\":{\"runningProcesses\":2,\"activeSubagents\":1},\"processes\":[{\"id\":\"proc-001\",\"state\":\"RUNNING\"}],\"agents\":[],\"instances\":[]}", "");
            }
            if (args.size() >= 2 && "output".equals(args.get(1))) {
                return new HarnessProcessesWebService.CommandOutcome(0,
                        "{\"ok\":true,\"processId\":\"proc-001\",\"output\":\"hello log\",\"tailLines\":200}", "");
            }
            if (args.size() >= 2 && "kill".equals(args.get(1))) {
                return new HarnessProcessesWebService.CommandOutcome(0,
                        "{\"ok\":true,\"processId\":\"proc-001\",\"killed\":true,\"state\":\"KILLED\"}", "");
            }
            if (args.size() >= 2 && "subagents".equals(args.get(1))) {
                return new HarnessProcessesWebService.CommandOutcome(0,
                        "{\"ok\":true,\"types\":[{\"name\":\"general\"}],\"activeProcesses\":[],\"activeAgents\":[],\"saved\":[],\"breakdowns\":[],\"config\":{\"maxConcurrent\":4}}", "");
            }
            return new HarnessProcessesWebService.CommandOutcome(0, "{\"ok\":true}", "");
        });

        HarnessProcessesController controller = new HarnessProcessesController(service);

        ObjectNode listed = controller.list(null, "running", "subagent");
        assertTrue(listed.path("ok").asBoolean());
        assertEquals(2, listed.path("summary").path("runningProcesses").asInt());
        assertTrue(captured.get(0).contains("running"));
        assertTrue(captured.get(0).contains("subagent"));

        ObjectNode out = controller.output("proc-001", "sess-1", null, 200);
        assertEquals("hello log", out.path("output").asText());
        assertTrue(captured.get(1).contains("--session-id"));

        ObjectNode killed = controller.kill("proc-001", new HarnessProcessesController.KillProcessRequest("sess-1", null, true));
        assertTrue(killed.path("killed").asBoolean());
        assertTrue(captured.get(2).contains("--force"));

        ObjectNode subs = controller.listSubagents(null);
        assertEquals(4, subs.path("config").path("maxConcurrent").asInt());

        // Save config writes temp file and passes --file.
        ObjectNode cfgDraft = MAPPER.createObjectNode().put("enabled", true).put("maxConcurrent", 5);
        ObjectNode cfgSaved = controller.saveProcessConfig(cfgDraft);
        assertTrue(cfgSaved.path("ok").asBoolean());
        assertTrue(captured.get(captured.size() - 1).contains("--file"));

        // Invalid state / traversal IDs are rejected with 400.
        assertThrows(ResponseStatusException.class, () -> controller.list(null, "bogus", "all"));
        assertThrows(ResponseStatusException.class, () -> controller.output("../etc/passwd", null, null, 50));
        assertThrows(ResponseStatusException.class, () -> controller.showSubagent("not-a-subagent", null));
    }

    @Test
    void listsAndReadsProcessLogsWithValidation() {
        List<List<String>> captured = new ArrayList<>();
        HarnessProcessesWebService service = new HarnessProcessesWebService((args, timeout) -> {
            captured.add(List.copyOf(args));
            if (args.size() >= 2 && "logs".equals(args.get(1))) {
                return new HarnessProcessesWebService.CommandOutcome(0,
                        "{\"ok\":true,\"scope\":\"project-process\",\"totalCount\":1,\"count\":1,\"hasMore\":false,\"logs\":[{\"logId\":\"project:sess-1/proc-001.log\",\"fileName\":\"proc-001.log\",\"sizeBytes\":128}]}", "");
            }
            if (args.size() >= 2 && "log".equals(args.get(1))) {
                return new HarnessProcessesWebService.CommandOutcome(0,
                        "{\"ok\":true,\"logId\":\"project:sess-1/proc-001.log\",\"mode\":\"grep\",\"totalLines\":50,\"totalMatches\":2,\"output\":\"12:ERROR boom\"}", "");
            }
            return new HarnessProcessesWebService.CommandOutcome(0, "{\"ok\":true}", "");
        });
        HarnessProcessesController controller = new HarnessProcessesController(service);

        ObjectNode listed = controller.listLogs(null, "project-process", "proc-001", 0, 25, "spark");
        assertTrue(listed.path("ok").asBoolean());
        assertEquals(1, listed.path("totalCount").asInt());
        assertEquals("logs", captured.get(0).get(1));
        assertTrue(captured.get(0).contains("project-process"));
        assertTrue(captured.get(0).contains("--peer"));
        assertTrue(captured.get(0).contains("spark"));

        ObjectNode read = controller.readLog("peer:spark/subprocess:model-serving/run-1.log", "grep", 1L, 200, 150,
                null, "ERROR", true, 2, 100, null, "spark");
        assertTrue(read.path("ok").asBoolean());
        assertEquals(2, read.path("totalMatches").asInt());
        assertEquals("log", captured.get(1).get(1));
        assertEquals("peer:spark/subprocess:model-serving/run-1.log", captured.get(1).get(2));
        assertTrue(captured.get(1).contains("--pattern"));
        assertTrue(captured.get(1).contains("ERROR"));
        assertTrue(captured.get(1).contains("--peer"));

        // Validation guards reject traversal logId, unknown mode/scope, invalid peer, and missing pattern for grep.
        assertThrows(ResponseStatusException.class, () -> controller.listLogs(null, "bogus", null, 0, 50, null));
        assertThrows(ResponseStatusException.class, () -> controller.listLogs(null, "all", null, 0, 50, "../evil"));
        assertThrows(ResponseStatusException.class, () -> controller.readLog("../secret.log", "tail", null, null, 100, null, null, null, null, null, null, null));
        assertThrows(ResponseStatusException.class, () -> controller.readLog("runtime:peer-listener.log", "delete", null, null, 100, null, null, null, null, null, null, null));
        assertThrows(ResponseStatusException.class, () -> controller.readLog("runtime:peer-listener.log", "grep", null, null, 100, null, "", null, null, null, null, null));
    }

    @Test
    void servesRawPlainTextLogsInlineAndStreamsCompleteDownload() throws Exception {
        Path workDir = Path.of("target/test-raw-log-" + UUID.randomUUID()).toAbsolutePath().normalize();
        Path projectLog = workDir.resolve(".kompile/process-output/sess-1/proc-001.log");
        Files.createDirectories(projectLog.getParent());
        try {
            StringBuilder fullLog = new StringBuilder();
            for (int i = 1; i <= 2505; i++) {
                fullLog.append("raw-line-").append(i).append(" no-line-number-prefix\n");
            }
            Files.writeString(projectLog, fullLog.toString(), StandardCharsets.UTF_8);

            List<List<String>> captured = new ArrayList<>();
            HarnessProcessesWebService service = new HarnessProcessesWebService((args, timeout) -> {
                captured.add(List.copyOf(args));
                if (args.contains("--raw-stdout")) {
                    return new HarnessProcessesWebService.CommandOutcome(0, "peer-line-1\npeer-line-2505\n", "");
                }
                if (args.contains("project:sess-1/proc-001.log")) {
                    return new HarnessProcessesWebService.CommandOutcome(0,
                            "{\"ok\":true,\"logId\":\"project:sess-1/proc-001.log\",\"fileName\":\"proc-001.log\",\"path\":\""
                                    + projectLog.toString().replace("\\", "\\\\") + "\",\"output\":\"2505\\ttruncated\"}", "");
                }
                return new HarnessProcessesWebService.CommandOutcome(0,
                        "{\"ok\":true,\"logId\":\"peer:spark/subprocess:model-serving-8095.log\",\"fileName\":\"model-serving-8095.log\",\"path\":\"/tmp/model-serving-8095.log\",\"output\":\"DSP_DIAG line 1\\nKERNEL_FAILURE (50)\"}", "");
            });
            HarnessProcessesController controller = new HarnessProcessesController(service);

            var inline = controller.readRawLog("peer:spark/subprocess:model-serving-8095.log", 1500, null, false, "spark");
            assertEquals(200, inline.getStatusCode().value());
            assertEquals("DSP_DIAG line 1\nKERNEL_FAILURE (50)", readBody(inline.getBody()));
            assertEquals("inline; filename=\"model-serving-8095.log\"", inline.getHeaders().getFirst("Content-Disposition"));
            assertTrue(captured.get(0).contains("--tail"));
            assertTrue(captured.get(0).contains("1500"));
            assertTrue(captured.get(0).contains("--peer"));
            assertTrue(captured.get(0).contains("spark"));

            // Local full download streams raw bytes chunked directly from disk (>2000 lines, no line-number prefixes)
            var localDownload = controller.readRawLog("project:sess-1/proc-001.log", null, workDir.toString(), true, false, null);
            assertEquals(200, localDownload.getStatusCode().value());
            assertEquals("attachment; filename=\"proc-001.log\"", localDownload.getHeaders().getFirst("Content-Disposition"));
            assertEquals("no-store", localDownload.getHeaders().getFirst("Cache-Control"));
            assertEquals("application/octet-stream", String.valueOf(localDownload.getHeaders().getContentType()));
            assertEquals(-1L, localDownload.getHeaders().getContentLength());
            String localBody = readBody(localDownload.getBody());
            assertEquals(fullLog.toString(), localBody);
            assertTrue(localBody.startsWith("raw-line-1 "));
            assertTrue(localBody.endsWith("raw-line-2505 no-line-number-prefix\n"));

            // Remote peer full download invokes --raw-stdout over the peer channel
            var peerDownload = controller.readRawLog("peer:spark/subprocess:model-serving-8095.log", null, null, true, false, "spark");
            assertEquals(200, peerDownload.getStatusCode().value());
            assertEquals("attachment; filename=\"model-serving-8095.log\"", peerDownload.getHeaders().getFirst("Content-Disposition"));
            assertEquals("peer-line-1\npeer-line-2505\n", readBody(peerDownload.getBody()));
            assertTrue(captured.stream().anyMatch(cmd -> cmd.contains("--raw-stdout") && cmd.contains("spark")));

            assertThrows(ResponseStatusException.class,
                    () -> controller.readRawLog("../etc/passwd", 200, null, false, null));
        } finally {
            try (var walk = Files.walk(workDir)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (IOException ignored) { }
                });
            }
        }
    }

    @Test
    void getAndSaveCommandEnforcersRouteThroughCliBridge() {
        List<List<String>> captured = new ArrayList<>();
        HarnessProcessesWebService service = new HarnessProcessesWebService((args, timeout) -> {
            captured.add(List.copyOf(args));
            if (args.contains("enforcers")) {
                return new HarnessProcessesWebService.CommandOutcome(0,
                        "{\"ok\":true,\"processEnforcer\":{\"menu\":\"process-enforcer\",\"enabled\":true,\"bannedPatterns\":[\"pkill\"]},"
                                + "\"buildEnforcer\":{\"menu\":\"build-enforcer\",\"enabled\":true,\"bannedPatterns\":[\"mvn.*deploy\"]}}",
                        "");
            }
            return new HarnessProcessesWebService.CommandOutcome(0,
                    "{\"ok\":true,\"message\":\"Saved\",\"config\":{\"enabled\":true,\"bannedPatterns\":[\"mvn.*deploy\"]}}",
                    "");
        });
        HarnessProcessesController controller = new HarnessProcessesController(service);

        ObjectNode fetched = controller.getEnforcers();
        assertTrue(fetched.path("ok").asBoolean());
        assertEquals("pkill", fetched.path("processEnforcer").path("bannedPatterns").get(0).asText());
        assertEquals(List.of("processes", "enforcers", "--json"), captured.get(0));

        ObjectNode draft = JsonUtils.standardMapper().createObjectNode();
        draft.put("enabled", true);
        draft.putArray("bannedPatterns").add("mvn.*deploy");
        ObjectNode savedBuild = controller.saveBuildEnforcer(draft);
        assertTrue(savedBuild.path("ok").asBoolean());
        assertTrue(captured.get(1).contains("enforcer-save"));
        assertTrue(captured.get(1).contains("build"));

        ObjectNode savedProc = controller.saveProcessEnforcer(draft);
        assertTrue(savedProc.path("ok").asBoolean());
        assertTrue(captured.get(2).contains("enforcer-save"));
        assertTrue(captured.get(2).contains("process"));

        // Non-object payload returns 400
        assertThrows(ResponseStatusException.class,
                () -> controller.saveProcessEnforcer(JsonUtils.standardMapper().createArrayNode()));
    }

    private static String readBody(StreamingResponseBody body) throws IOException {
        assertNotNull(body);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        body.writeTo(out);
        return out.toString(StandardCharsets.UTF_8);
    }
}
