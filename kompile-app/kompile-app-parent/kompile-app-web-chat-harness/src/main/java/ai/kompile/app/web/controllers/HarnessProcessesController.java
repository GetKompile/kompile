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
package ai.kompile.app.web.controllers;

import ai.kompile.app.services.agent.HarnessProcessesWebService;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.NoSuchFileException;

/**
 * Web harness REST surface for inspecting and managing background processes, live logs,
 * active coordinated agent sessions, subagents, token breakdowns, and process/subagent limits.
 */
@RestController
@RequestMapping("/api/agents/chat/processes")
public class HarnessProcessesController {

    private static final Logger log = LoggerFactory.getLogger(HarnessProcessesController.class);

    public record KillProcessRequest(String sessionId, String workingDirectory, boolean force) { }

    public record CleanupRequest(String workingDirectory) { }

    private final HarnessProcessesWebService service;

    public HarnessProcessesController(HarnessProcessesWebService service) {
        this.service = service;
    }

    @GetMapping
    public ObjectNode list(@RequestParam(required = false) String workingDirectory,
                           @RequestParam(defaultValue = "all") String state,
                           @RequestParam(defaultValue = "all") String kind) {
        return invoke(() -> service.list(workingDirectory, state, kind));
    }

    @GetMapping("/logs")
    public ObjectNode listLogs(@RequestParam(required = false) String workingDirectory,
                               @RequestParam(defaultValue = "all") String scope,
                               @RequestParam(required = false) String query,
                               @RequestParam(defaultValue = "0") Integer offset,
                               @RequestParam(defaultValue = "50") Integer limit,
                               @RequestParam(required = false) String peer) {
        return invoke(() -> service.listLogs(workingDirectory, scope, query, offset, limit, peer));
    }

    @GetMapping("/logs/read")
    public ObjectNode readLog(@RequestParam String logId,
                              @RequestParam(defaultValue = "tail") String mode,
                              @RequestParam(required = false) Long offset,
                              @RequestParam(required = false) Integer limit,
                              @RequestParam(required = false) Integer tail,
                              @RequestParam(required = false) String query,
                              @RequestParam(required = false) String pattern,
                              @RequestParam(required = false) Boolean caseInsensitive,
                              @RequestParam(required = false) Integer context,
                              @RequestParam(required = false) Integer maxMatches,
                              @RequestParam(required = false) String workingDirectory,
                              @RequestParam(required = false) String peer) {
        return invoke(() -> service.readLog(
                logId, mode, offset, limit, tail, query, pattern,
                caseInsensitive, context, maxMatches, workingDirectory, peer));
    }

    @GetMapping(value = "/logs/raw")
    public ResponseEntity<StreamingResponseBody> readRawLog(@RequestParam String logId,
                                                            @RequestParam(required = false) Integer tail,
                                                            @RequestParam(required = false) String workingDirectory,
                                                            @RequestParam(defaultValue = "false") boolean download,
                                                            @RequestParam(defaultValue = "false") boolean full,
                                                            @RequestParam(required = false) String peer) {
        try {
            HarnessProcessesWebService.RawLogStream raw = service.openRawLogStream(
                    logId, tail, workingDirectory, download, full, peer);
            String disposition = (download ? "attachment" : "inline")
                    + "; filename=\"" + raw.fileName() + "\"";
            MediaType contentType = download
                    ? MediaType.APPLICATION_OCTET_STREAM
                    : new MediaType(MediaType.TEXT_PLAIN, StandardCharsets.UTF_8);
            ResponseEntity.BodyBuilder builder = ResponseEntity.ok()
                    .contentType(contentType)
                    .header(HttpHeaders.CONTENT_DISPOSITION, disposition)
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .header("X-Content-Type-Options", "nosniff");
            if (raw.contentLength() != null && raw.contentLength() >= 0) {
                builder.contentLength(raw.contentLength());
            }
            StreamingResponseBody body = outputStream -> raw.writer().writeTo(outputStream);
            return builder.body(body);
        } catch (IllegalArgumentException badReq) {
            log.warn("Processes raw log validation error (400): {}", badReq.getMessage());
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, badReq.getMessage(), badReq);
        } catch (NoSuchFileException missing) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, missing.getMessage(), missing);
        } catch (IOException io) {
            log.warn("Processes raw log backend error (502): {}", io.getMessage(), io);
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, io.getMessage(), io);
        }
    }

    ResponseEntity<StreamingResponseBody> readRawLog(String logId,
                                                     Integer tail,
                                                     String workingDirectory,
                                                     boolean download,
                                                     String peer) {
        return readRawLog(logId, tail, workingDirectory, download, false, peer);
    }

    @GetMapping("/{id}/output")
    public ObjectNode output(@PathVariable String id,
                             @RequestParam(required = false) String sessionId,
                             @RequestParam(required = false) String workingDirectory,
                             @RequestParam(required = false) Integer tail) {
        return invoke(() -> service.output(id, sessionId, workingDirectory, tail));
    }

    @PostMapping("/{id}/kill")
    public ObjectNode kill(@PathVariable String id,
                           @RequestBody(required = false) KillProcessRequest req) {
        String sessionId = req != null ? req.sessionId() : null;
        String workDir = req != null ? req.workingDirectory() : null;
        boolean force = req != null && req.force();
        return invoke(() -> service.kill(id, sessionId, workDir, force));
    }

    @PostMapping("/cleanup")
    public ObjectNode cleanup(@RequestBody(required = false) CleanupRequest req) {
        String workDir = req != null ? req.workingDirectory() : null;
        return invoke(() -> service.cleanup(workDir));
    }

    @GetMapping("/config")
    public ObjectNode getProcessConfig() {
        return invoke(service::getProcessConfig);
    }

    @PutMapping("/config")
    public ObjectNode saveProcessConfig(@RequestBody JsonNode draft) {
        return invoke(() -> service.saveProcessConfig(draft));
    }

    @GetMapping("/subagents")
    public ObjectNode listSubagents(@RequestParam(required = false) String workingDirectory) {
        return invoke(() -> service.listSubagents(workingDirectory));
    }

    @GetMapping("/subagents/{sessionId}")
    public ObjectNode showSubagent(@PathVariable String sessionId,
                                   @RequestParam(required = false) String workingDirectory) {
        return invoke(() -> service.showSubagent(sessionId, workingDirectory));
    }

    @GetMapping("/subagents/{id}/breakdown")
    public ObjectNode subagentBreakdown(@PathVariable String id,
                                        @RequestParam(required = false) String workingDirectory) {
        return invoke(() -> service.subagentBreakdown(id, workingDirectory));
    }

    @PutMapping("/subagents/config")
    public ObjectNode saveSubagentConfig(@RequestBody JsonNode draft) {
        return invoke(() -> service.saveSubagentConfig(draft));
    }

    @GetMapping("/enforcers")
    public ObjectNode getEnforcers() {
        return invoke(service::getEnforcers);
    }

    @PutMapping("/enforcers/process")
    public ObjectNode saveProcessEnforcer(@RequestBody JsonNode draft) {
        return invoke(() -> service.saveProcessEnforcer(draft));
    }

    @PutMapping("/enforcers/build")
    public ObjectNode saveBuildEnforcer(@RequestBody JsonNode draft) {
        return invoke(() -> service.saveBuildEnforcer(draft));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<ObjectNode> handleStatusException(ResponseStatusException ex) {
        String reason = ex.getReason() != null && !ex.getReason().isBlank()
                ? ex.getReason()
                : ex.getStatusCode().toString();
        ObjectNode body = JsonUtils.standardMapper().createObjectNode()
                .put("ok", false)
                .put("status", ex.getStatusCode().value())
                .put("error", reason)
                .put("message", reason);
        return ResponseEntity.status(ex.getStatusCode()).body(body);
    }

    @FunctionalInterface
    private interface Action {
        ObjectNode run() throws IOException;
    }

    private static ObjectNode invoke(Action action) {
        try {
            return action.run();
        } catch (IllegalArgumentException badReq) {
            log.warn("Processes API validation error (400): {}", badReq.getMessage());
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, badReq.getMessage(), badReq);
        } catch (IOException io) {
            log.warn("Processes API backend error (502): {}", io.getMessage(), io);
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, io.getMessage(), io);
        }
    }
}
