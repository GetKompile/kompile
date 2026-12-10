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

import ai.kompile.app.services.contextualintelligence.FactSheetSourcesService;
import ai.kompile.app.services.contextualintelligence.FactSheetSourcesService.CapabilitiesResponse;
import ai.kompile.app.services.contextualintelligence.FactSheetSourcesService.ConnectorSourceRequest;
import ai.kompile.app.services.contextualintelligence.FactSheetSourcesService.CrawlLaunchResponse;
import ai.kompile.app.services.contextualintelligence.FactSheetSourcesService.CrawlRequest;
import ai.kompile.app.services.contextualintelligence.FactSheetSourcesService.CrawlResultResponse;
import ai.kompile.app.services.contextualintelligence.FactSheetSourcesService.CrawlRunRecord;
import ai.kompile.app.services.contextualintelligence.FactSheetSourcesService.CrawlStatusResponse;
import ai.kompile.app.services.contextualintelligence.FactSheetSourcesService.ForkResult;
import ai.kompile.app.services.contextualintelligence.FactSheetSourcesService.GraphLinkInfo;
import ai.kompile.app.services.contextualintelligence.FactSheetSourcesService.IntegrationsOverviewResponse;
import ai.kompile.app.services.contextualintelligence.FactSheetSourcesService.ManagedSource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * Clean per-Fact-Sheet sources and harness-backed crawl surface for Contextual Intelligence (:8083).
 *
 * <p>Manages uploaded documents (PDFs, Office docs, text, Markdown, CSV, images), inline plain-text
 * notes, local file/folder paths, and web URLs per Fact Sheet, and delegates crawl discovery,
 * dry-run previews, job launches, status polling, cancellation, and result retrieval to the
 * Kompile CLI MCP harness.</p>
 */
@RestController
@RequestMapping("/api/fact-sheets/{factSheetId}/sources")
@CrossOrigin(origins = "*")
public class FactSheetSourcesController {

    private final FactSheetSourcesService service;

    public FactSheetSourcesController(FactSheetSourcesService service) {
        this.service = service;
    }

    public record InlineTextRequest(
            String title,
            String content,
            String format,
            String preferredPipelineId
    ) {}

    public record LocalPathRequest(
            String path,
            String label,
            String sourceType,
            String preferredPipelineId
    ) {}

    public record UrlSourceRequest(
            String url,
            String label,
            String sourceType,
            Integer maxDepth,
            Integer maxDocuments,
            String preferredPipelineId
    ) {}

    @GetMapping
    public ResponseEntity<List<ManagedSource>> listSources(@PathVariable Long factSheetId) throws IOException {
        return ResponseEntity.ok(service.listSources(factSheetId));
    }

    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<?> uploadFiles(
            @PathVariable Long factSheetId,
            @RequestParam("files") List<MultipartFile> files,
            @RequestParam(value = "preferredPipelineId", required = false) String preferredPipelineId) {
        try {
            return ResponseEntity.ok(service.uploadFiles(factSheetId, files, preferredPipelineId));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (IOException e) {
            return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/text")
    public ResponseEntity<?> addInlineText(
            @PathVariable Long factSheetId,
            @RequestBody InlineTextRequest request) {
        try {
            if (request == null) {
                return ResponseEntity.badRequest().body(Map.of("error", "Request body is required"));
            }
            return ResponseEntity.ok(service.addInlineText(
                    factSheetId, request.title(), request.content(), request.format(), request.preferredPipelineId()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (IOException e) {
            return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/path")
    public ResponseEntity<?> addLocalPath(
            @PathVariable Long factSheetId,
            @RequestBody LocalPathRequest request) {
        try {
            if (request == null) {
                return ResponseEntity.badRequest().body(Map.of("error", "Request body is required"));
            }
            return ResponseEntity.ok(service.addLocalPath(
                    factSheetId, request.path(), request.label(), request.sourceType(), request.preferredPipelineId()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (IOException e) {
            return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/url")
    public ResponseEntity<?> addUrl(
            @PathVariable Long factSheetId,
            @RequestBody UrlSourceRequest request) {
        try {
            if (request == null) {
                return ResponseEntity.badRequest().body(Map.of("error", "Request body is required"));
            }
            return ResponseEntity.ok(service.addUrl(
                    factSheetId,
                    request.url(),
                    request.label(),
                    request.sourceType(),
                    request.maxDepth(),
                    request.maxDocuments(),
                    request.preferredPipelineId()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (IOException e) {
            return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
        }
    }

    @DeleteMapping("/{sourceId}")
    public ResponseEntity<?> deleteSource(
            @PathVariable Long factSheetId,
            @PathVariable String sourceId) throws IOException {
        boolean deleted = service.deleteSource(factSheetId, sourceId);
        if (!deleted) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(Map.of("deleted", true, "id", sourceId));
    }

    @GetMapping("/capabilities")
    public ResponseEntity<CapabilitiesResponse> discoverCapabilities(@PathVariable Long factSheetId) {
        return ResponseEntity.ok(service.discoverCapabilities(factSheetId));
    }

    @GetMapping("/integrations")
    public ResponseEntity<IntegrationsOverviewResponse> getIntegrationsOverview(@PathVariable Long factSheetId) {
        return ResponseEntity.ok(service.getIntegrationsOverview(factSheetId));
    }

    @PostMapping("/connector")
    public ResponseEntity<?> addConnectorSource(
            @PathVariable Long factSheetId,
            @RequestBody ConnectorSourceRequest request) {
        try {
            if (request == null) {
                return ResponseEntity.badRequest().body(Map.of("error", "Request body is required"));
            }
            return ResponseEntity.ok(service.addConnectorSource(factSheetId, request));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (IOException e) {
            return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/connector/test")
    public ResponseEntity<?> testConnector(
            @PathVariable Long factSheetId,
            @RequestBody ConnectorSourceRequest request) {
        try {
            if (request == null) {
                return ResponseEntity.badRequest().body(Map.of("error", "Request body is required"));
            }
            return ResponseEntity.ok(service.testConnector(factSheetId, request));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (IOException e) {
            return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/crawl")
    public ResponseEntity<?> startCrawl(
            @PathVariable Long factSheetId,
            @RequestBody(required = false) CrawlRequest request) {
        try {
            CrawlLaunchResponse response = service.startCrawl(factSheetId, request);
            return ResponseEntity.ok(response);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (IOException e) {
            return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping("/crawls")
    public ResponseEntity<List<CrawlRunRecord>> listCrawls(@PathVariable Long factSheetId) throws IOException {
        return ResponseEntity.ok(service.listCrawls(factSheetId));
    }

    @GetMapping("/crawls/{jobId}")
    public ResponseEntity<?> getCrawlStatus(
            @PathVariable Long factSheetId,
            @PathVariable String jobId) {
        try {
            CrawlStatusResponse response = service.getCrawlStatus(factSheetId, jobId);
            return ResponseEntity.ok(response);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (IOException e) {
            return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/crawls/{jobId}/cancel")
    public ResponseEntity<?> cancelCrawl(
            @PathVariable Long factSheetId,
            @PathVariable String jobId) {
        try {
            CrawlStatusResponse response = service.cancelCrawl(factSheetId, jobId);
            return ResponseEntity.ok(response);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (IOException e) {
            return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
        }
    }

    public record AttachKgraphRequest(String archivePath) {}

    public record ForkKgraphRequest(
            String archivePath,
            String newSheetName,
            Boolean copySources
    ) {}

    @GetMapping("/graph-link")
    public ResponseEntity<GraphLinkInfo> getGraphLink(@PathVariable Long factSheetId) {
        return ResponseEntity.ok(service.getGraphLink(factSheetId));
    }

    @PostMapping("/kgraph/attach")
    public ResponseEntity<?> attachKgraph(
            @PathVariable Long factSheetId,
            @RequestBody AttachKgraphRequest request) {
        try {
            if (request == null || request.archivePath() == null || request.archivePath().isBlank()) {
                return ResponseEntity.badRequest().body(Map.of("error", "archivePath is required"));
            }
            return ResponseEntity.ok(service.attachKgraphToFactSheet(factSheetId, request.archivePath()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (IOException e) {
            return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/kgraph/fork")
    public ResponseEntity<?> forkKgraph(
            @PathVariable Long factSheetId,
            @RequestBody(required = false) ForkKgraphRequest request) {
        try {
            String archivePath = request != null ? request.archivePath() : null;
            String newName = request != null ? request.newSheetName() : null;
            boolean copySources = request != null && Boolean.TRUE.equals(request.copySources());
            ForkResult forked = service.forkKgraphToManagedSheet(factSheetId, archivePath, newName, copySources);
            return ResponseEntity.ok(forked);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (IOException e) {
            return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping("/kgraph/export")
    public ResponseEntity<?> exportKgraph(@PathVariable Long factSheetId) {
        try {
            byte[] bytes = service.exportFactSheetKgraph(factSheetId);
            GraphLinkInfo link = service.getGraphLink(factSheetId);
            String slug = (link.factSheetName() != null ? link.factSheetName() : ("fact-sheet-" + factSheetId))
                    .replaceAll("[^A-Za-z0-9._-]+", "-")
                    .replaceAll("^-+|-+$", "");
            if (slug.isBlank()) {
                slug = "fact-sheet-" + factSheetId;
            }
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_OCTET_STREAM);
            headers.setContentDisposition(ContentDisposition.attachment().filename(slug + ".kgraph").build());
            return ResponseEntity.ok().headers(headers).body(bytes);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (IOException e) {
            return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping("/crawls/{jobId}/result")
    public ResponseEntity<?> getCrawlResult(
            @PathVariable Long factSheetId,
            @PathVariable String jobId) {
        try {
            CrawlResultResponse response = service.getCrawlResult(factSheetId, jobId);
            return ResponseEntity.ok(response);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (IOException e) {
            return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
        }
    }
}
