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
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.app.web.controllers;

import ai.kompile.app.services.diffindex.DiffIndexService;
import ai.kompile.app.services.diffindex.DiffIndexEntry;
import ai.kompile.app.services.diffindex.TranscriptContextResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * REST controller for the diff index browser UI.
 * Exposes search, project listing, agent listing, and reindex endpoints.
 */
@RestController
@RequestMapping("/api/diff-index")
@CrossOrigin(origins = "*")
public class DiffIndexController {

    private static final Logger log = LoggerFactory.getLogger(DiffIndexController.class);

    private final DiffIndexService diffIndexService;
    private final AtomicLong lastDiskSyncAtMs = new AtomicLong(0L);
    private static final long DISK_SYNC_TTL_MS = 5_000L;

    @Autowired
    public DiffIndexController(@Autowired(required = false) DiffIndexService diffIndexService) {
        this.diffIndexService = diffIndexService;
    }

    private void syncFromDiskDebounced() {
        if (diffIndexService == null) return;
        long now = System.currentTimeMillis();
        long prev = lastDiskSyncAtMs.get();
        if (now - prev >= DISK_SYNC_TTL_MS && lastDiskSyncAtMs.compareAndSet(prev, now)) {
            diffIndexService.loadNewFromDisk();
        }
    }

    @GetMapping("/search")
    public ResponseEntity<List<DiffIndexEntry>> search(
            @RequestParam(required = false) String agent,
            @RequestParam(required = false) String projectDirectory,
            @RequestParam(required = false) String filePath,
            @RequestParam(required = false) String contentQuery,
            @RequestParam(required = false) String source,
            @RequestParam(required = false) String since,
            @RequestParam(required = false) String until,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String sortBy,
            @RequestParam(required = false) String sortDir,
            @RequestParam(required = false) Integer offset,
            @RequestParam(required = false) String sessionId,
            @RequestParam(required = false) String model,
            @RequestParam(required = false) String draftId,
            @RequestParam(required = false) String diffType,
            @RequestParam(required = false) String conversation,
            @RequestParam(required = false) String conversationTitle,
            @RequestParam(required = false, defaultValue = "true") boolean includeContent) {
        if (diffIndexService == null) {
            return ResponseEntity.ok(List.of());
        }
        syncFromDiskDebounced();
        String convQuery = (conversation != null && !conversation.isBlank()) ? conversation : conversationTitle;
        return ResponseEntity.ok(diffIndexService.search(
                agent, projectDirectory, filePath, contentQuery, source, since, until,
                limit, sortBy, sortDir, offset, sessionId, model, draftId, diffType, convQuery, includeContent));
    }

    @GetMapping("/entries/{id}")
    public ResponseEntity<DiffIndexEntry> getEntry(
            @PathVariable String id,
            @RequestParam(required = false, defaultValue = "false") boolean diffOnly) {
        if (diffIndexService == null) {
            return ResponseEntity.notFound().build();
        }
        syncFromDiskDebounced();
        DiffIndexEntry entry = diffIndexService.get(id, diffOnly);
        if (entry == null) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(entry);
    }

    /**
     * Windowed surrounding conversation transcript anchored to where the given diff entry occurred.
     * Supports progressive browsing earlier/later in the transcript via {@code startIndex}/{@code count}
     * or expanding around the anchor via {@code before}/{@code after}.
     */
    @GetMapping("/entries/{id}/transcript-context")
    public ResponseEntity<TranscriptContextResponse> getEntryTranscriptContext(
            @PathVariable String id,
            @RequestParam(required = false) Integer before,
            @RequestParam(required = false) Integer after,
            @RequestParam(required = false) Integer startIndex,
            @RequestParam(required = false) Integer count) {
        if (diffIndexService == null) {
            return ResponseEntity.ok(TranscriptContextResponse.unavailable(
                    null, null, null, null, id, null, null, "Diff index service is not available."));
        }
        syncFromDiskDebounced();
        return ResponseEntity.ok(diffIndexService.transcriptContextService()
                .forEntry(id, before, after, startIndex, count));
    }

    /**
     * Windowed surrounding conversation transcript for a session, optionally anchored by an
     * {@code entryId}, {@code timestamp}, and/or {@code filePath}.
     */
    @GetMapping("/sessions/{sessionId}/transcript-context")
    public ResponseEntity<TranscriptContextResponse> getSessionTranscriptContext(
            @PathVariable String sessionId,
            @RequestParam(required = false) String entryId,
            @RequestParam(required = false) String timestamp,
            @RequestParam(required = false) String filePath,
            @RequestParam(required = false) String source,
            @RequestParam(required = false) Integer before,
            @RequestParam(required = false) Integer after,
            @RequestParam(required = false) Integer startIndex,
            @RequestParam(required = false) Integer count) {
        if (diffIndexService == null) {
            return ResponseEntity.ok(TranscriptContextResponse.unavailable(
                    sessionId, null, null, source, entryId, filePath, timestamp,
                    "Diff index service is not available."));
        }
        syncFromDiskDebounced();
        return ResponseEntity.ok(diffIndexService.transcriptContextService()
                .forSession(sessionId, entryId, timestamp, filePath, source, before, after, startIndex, count));
    }

    @GetMapping("/projects")
    public ResponseEntity<List<Map<String, Object>>> listProjects() {
        if (diffIndexService == null) {
            return ResponseEntity.ok(List.of());
        }
        syncFromDiskDebounced();
        return ResponseEntity.ok(diffIndexService.listProjects());
    }

    @GetMapping("/agents")
    public ResponseEntity<List<Map<String, Object>>> listAgents() {
        if (diffIndexService == null) {
            return ResponseEntity.ok(List.of());
        }
        syncFromDiskDebounced();
        return ResponseEntity.ok(diffIndexService.listAgents());
    }

    @GetMapping("/models")
    public ResponseEntity<List<Map<String, Object>>> listModels() {
        if (diffIndexService == null) {
            return ResponseEntity.ok(List.of());
        }
        syncFromDiskDebounced();
        return ResponseEntity.ok(diffIndexService.listModels());
    }

    @GetMapping("/files")
    public ResponseEntity<List<Map<String, Object>>> listFiles(
            @RequestParam(required = false) String projectDirectory) {
        if (diffIndexService == null) {
            return ResponseEntity.ok(List.of());
        }
        syncFromDiskDebounced();
        return ResponseEntity.ok(diffIndexService.listFiles(projectDirectory));
    }

    /** Per-session aggregates for browsing the mined diffs across transcript sessions. */
    @GetMapping("/sessions")
    public ResponseEntity<List<Map<String, Object>>> listSessions(
            @RequestParam(required = false) String query) {
        if (diffIndexService == null) {
            return ResponseEntity.ok(List.of());
        }
        syncFromDiskDebounced();
        return ResponseEntity.ok(diffIndexService.listSessions(query));
    }

    /** All diff entries belonging to a single transcript session. */
    @GetMapping("/sessions/{sessionId}")
    public ResponseEntity<List<DiffIndexEntry>> sessionEntries(
            @PathVariable String sessionId,
            @RequestParam(required = false, defaultValue = "true") boolean includeContent) {
        if (diffIndexService == null) {
            return ResponseEntity.ok(List.of());
        }
        syncFromDiskDebounced();
        return ResponseEntity.ok(diffIndexService.sessionEntries(sessionId, includeContent));
    }

    @GetMapping("/stats")
    public ResponseEntity<Map<String, Object>> getStats() {
        if (diffIndexService == null) {
            return ResponseEntity.ok(Map.of("totalEntries", 0));
        }
        syncFromDiskDebounced();
        return ResponseEntity.ok(diffIndexService.getStats());
    }

    @PostMapping("/reindex")
    public ResponseEntity<Map<String, Object>> reindex() {
        if (diffIndexService == null) {
            return ResponseEntity.status(503).body(Map.of("status", "error", "error", "Service not available"));
        }
        if (diffIndexService.isIndexing()) {
            return ResponseEntity.ok(Map.of("status", "info", "message", "Already indexing"));
        }
        diffIndexService.reindexAll();
        return ResponseEntity.ok(Map.of("status", "success", "message", "Reindex started"));
    }
}
