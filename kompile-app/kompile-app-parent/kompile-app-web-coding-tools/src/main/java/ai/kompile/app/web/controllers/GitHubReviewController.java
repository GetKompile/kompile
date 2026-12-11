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

import ai.kompile.app.services.coding.GitHubPullRequestService;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Map;

/**
 * GitHub pull requests in the code-review tool: import a PR into the project's reviews and
 * publish the local review back to GitHub.
 *
 * <p>Publishing acts on GitHub with the user's token, so these routes carry no
 * {@code @CrossOrigin}: only the managed Kompile UIs allowed by the global CORS filter reach them,
 * and the writes accept {@code application/json} only, so a cross-site form post cannot trigger
 * one. Inline comments, decisions and viewed files use the generic
 * {@code /api/code-reviews/github-pr/{owner:repo:number}/...} endpoints.</p>
 */
@RestController
@RequestMapping("/api/code-reviews/github")
public class GitHubReviewController {

    public record ImportRequest(String projectDirectory, String ref, String credential) { }

    public record PublishRequest(String projectDirectory, String targetId, String event, String body) { }

    private final GitHubPullRequestService service;

    public GitHubReviewController(GitHubPullRequestService service) {
        this.service = service;
    }

    @GetMapping
    public ResponseEntity<?> list(@RequestParam(required = false) String projectDirectory) {
        return respond(() -> Map.of("reviews", service.list(projectDirectory)));
    }

    @GetMapping("/pull")
    public ResponseEntity<?> get(@RequestParam(required = false) String projectDirectory,
                                 @RequestParam(required = false) String targetId) {
        return respond(() -> service.get(projectDirectory, targetId));
    }

    @PostMapping(value = "/import", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> importPullRequest(@RequestBody ImportRequest request) {
        if (request == null) return badRequest("Request body required");
        return respond(() -> service.importPullRequest(request.projectDirectory(), request.ref(), request.credential()));
    }

    @PostMapping(value = "/publish", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> publish(@RequestBody PublishRequest request) {
        if (request == null) return badRequest("Request body required");
        return respond(() -> service.publish(request.projectDirectory(), request.targetId(), request.event(), request.body()));
    }

    @FunctionalInterface
    private interface Call {
        Object run() throws IOException;
    }

    private static ResponseEntity<?> respond(Call call) {
        try {
            return ResponseEntity.ok(call.run());
        } catch (IllegalArgumentException bad) {
            return badRequest(bad.getMessage());
        } catch (IllegalStateException conflict) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", String.valueOf(conflict.getMessage())));
        } catch (IOException upstream) {
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Map.of("error", String.valueOf(upstream.getMessage())));
        }
    }

    private static ResponseEntity<?> badRequest(String message) {
        return ResponseEntity.badRequest().body(Map.of("error", String.valueOf(message)));
    }
}
