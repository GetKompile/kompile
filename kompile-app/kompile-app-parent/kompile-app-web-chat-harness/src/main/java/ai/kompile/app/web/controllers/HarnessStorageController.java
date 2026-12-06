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

import ai.kompile.app.services.agent.HarnessStorageWebService;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.List;

/**
 * Web harness REST surface for auditing and managing disk space across {@code ~/.kompile} and the
 * active project: overview with non-overlapping aspect breakdown, interactive directory/file
 * browser, all {@code kompile gc} / {@code /gc} actions, conversation pin/unpin/restore and
 * scratch cleanup, and {@code gc-config.json} / {@code log-retention.json} policy editing.
 */
@RestController
@RequestMapping("/api/agents/chat/storage")
public class HarnessStorageController {

    private static final Logger log = LoggerFactory.getLogger(HarnessStorageController.class);

    public record GcExecuteRequest(
            String action,
            List<String> targets,
            boolean apply,
            boolean confirmIrreversible,
            Long olderThanDays,
            Long graceDays,
            String sessionId,
            String workingDirectory) { }

    public record UpdateGcConfigRequest(
            Long chatMaxAgeDays,
            Long chatMaxTotalMb,
            Integer chatMaxPerSource,
            Long trashGraceDays,
            Long sessionTmpMaxIdleDays,
            Long processOutputMaxIdleDays,
            Long auxMaxAgeDays,
            Integer memoryBackupsKeep,
            Integer libBackupsKeep,
            Boolean autoArchiveAtStartup,
            Boolean resetDefaults) { }

    public record UpdateLogRetentionRequest(
            Long maxAgeDays,
            Long maxTotalMb,
            Integer maxFilesPerAgent,
            Boolean archiveEnabled,
            Long coldRetentionDays,
            Boolean resetDefaults) { }

    public record PinSessionRequest(boolean pinned) { }

    public record ClearCacheRequest(
            String cacheId,
            String subpath,
            boolean confirmIrreversible,
            String workingDirectory) { }

    public record ClearSystemTmpRequest(boolean confirmIrreversible) { }

    private final HarnessStorageWebService service;

    public HarnessStorageController(HarnessStorageWebService service) {
        this.service = service;
    }

    @GetMapping
    public ObjectNode overview(@RequestParam(required = false) String workingDirectory) {
        return invoke(() -> service.overview(workingDirectory));
    }

    @GetMapping("/browse")
    public ObjectNode browse(@RequestParam(defaultValue = "kompile-home") String root,
                             @RequestParam(required = false) String path,
                             @RequestParam(required = false) String workingDirectory) {
        return invoke(() -> service.browse(root, path, workingDirectory));
    }

    @PostMapping("/gc")
    public ObjectNode executeGc(@RequestBody(required = false) GcExecuteRequest request) {
        GcExecuteRequest req = request != null
                ? request
                : new GcExecuteRequest("report", List.of(), false, false, null, null, null, null);
        return invoke(() -> service.executeGc(
                req.action(),
                req.targets(),
                req.apply(),
                req.confirmIrreversible(),
                req.olderThanDays(),
                req.graceDays(),
                req.sessionId(),
                req.workingDirectory()));
    }

    @GetMapping("/config")
    public ObjectNode getConfig() {
        return service.getConfig();
    }

    @PutMapping("/config")
    public ObjectNode updateConfig(@RequestBody(required = false) UpdateGcConfigRequest request) {
        UpdateGcConfigRequest req = request != null
                ? request
                : new UpdateGcConfigRequest(null, null, null, null, null, null, null, null, null, null, false);
        return invoke(() -> service.updateConfig(
                req.chatMaxAgeDays(),
                req.chatMaxTotalMb(),
                req.chatMaxPerSource(),
                req.trashGraceDays(),
                req.sessionTmpMaxIdleDays(),
                req.processOutputMaxIdleDays(),
                req.auxMaxAgeDays(),
                req.memoryBackupsKeep(),
                req.libBackupsKeep(),
                req.autoArchiveAtStartup(),
                req.resetDefaults()));
    }

    @PutMapping("/log-retention")
    public ObjectNode updateLogRetention(@RequestBody(required = false) UpdateLogRetentionRequest request) {
        UpdateLogRetentionRequest req = request != null
                ? request
                : new UpdateLogRetentionRequest(null, null, null, null, null, false);
        return invoke(() -> service.updateLogRetention(
                req.maxAgeDays(),
                req.maxTotalMb(),
                req.maxFilesPerAgent(),
                req.archiveEnabled(),
                req.coldRetentionDays(),
                req.resetDefaults()));
    }

    @PostMapping("/sessions/{sessionId}/pin")
    public ObjectNode pinSession(@PathVariable String sessionId,
                                 @RequestBody(required = false) PinSessionRequest request) {
        boolean pinned = request == null || request.pinned();
        return invoke(() -> service.pinSession(sessionId, pinned));
    }

    @PostMapping("/sessions/{sessionId}/restore")
    public ObjectNode restoreSession(@PathVariable String sessionId) {
        return invoke(() -> service.restoreSession(sessionId));
    }

    @DeleteMapping("/sessions/{sessionId}/tmp")
    public ObjectNode cleanSessionTmp(@PathVariable String sessionId) {
        return invoke(() -> service.cleanSessionTmp(sessionId));
    }

    @PostMapping("/caches/clear")
    public ObjectNode clearCache(@RequestBody(required = false) ClearCacheRequest request) {
        ClearCacheRequest req = request != null
                ? request
                : new ClearCacheRequest(null, null, false, null);
        return invoke(() -> service.clearCache(
                req.cacheId(),
                req.subpath(),
                req.confirmIrreversible(),
                req.workingDirectory()));
    }

    @PostMapping("/tmp/system/clear")
    public ObjectNode clearSystemTmp(@RequestBody(required = false) ClearSystemTmpRequest request) {
        boolean confirmed = request != null && request.confirmIrreversible();
        return invoke(() -> service.clearSystemTmp(confirmed));
    }

    @FunctionalInterface
    private interface Action {
        ObjectNode run() throws IOException;
    }

    private ObjectNode invoke(Action action) {
        try {
            return action.run();
        } catch (IllegalArgumentException bad) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, bad.getMessage(), bad);
        } catch (IOException io) {
            log.warn("Storage operation failed: {}", io.getMessage());
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, io.getMessage(), io);
        }
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<ObjectNode> handleStatus(ResponseStatusException ex) {
        ObjectNode body = JsonUtils.standardMapper().createObjectNode();
        body.put("ok", false);
        body.put("error", ex.getReason() != null ? ex.getReason() : ex.getMessage());
        return ResponseEntity.status(ex.getStatusCode()).body(body);
    }
}
