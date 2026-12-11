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

import ai.kompile.app.services.coding.CodeReviewStore;
import ai.kompile.app.services.coding.FakeGitHubCli;
import ai.kompile.app.services.coding.GitHubPullRequestService;
import ai.kompile.app.services.coding.GitHubPullRequestService.CliOutcome;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class GitHubReviewControllerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tempDir;

    private String repo;
    private FakeGitHubCli cli;
    private MockMvc mvc;

    @BeforeEach
    void setUp() throws Exception {
        repo = Files.createDirectories(tempDir.resolve("repo")).toString();
        CodeReviewStore store = new CodeReviewStore(tempDir.resolve("home/.kompile/code-reviews"));
        cli = new FakeGitHubCli();
        mvc = MockMvcBuilders.standaloneSetup(
                new GitHubReviewController(new GitHubPullRequestService(store, cli)),
                new CodeReviewController(store)).build();
    }

    @Test
    void importListGetAndPublishRouteAheadOfTheGenericReviewEndpoints() throws Exception {
        mvc.perform(post("/api/code-reviews/github/import").contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("projectDirectory", repo, "ref", "acme/widgets#7", "credential", "work"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.targetId").value("acme:widgets:7"))
                .andExpect(jsonPath("$.review.github.repo").value("acme/widgets"))
                .andExpect(jsonPath("$.pullRequest.files[0].path").value("src/Widget.java"));

        mvc.perform(get("/api/code-reviews/github").param("projectDirectory", repo))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reviews.length()").value(1))
                .andExpect(jsonPath("$.reviews[0].targetType").value("github-pr"));

        // /github/pull is GitHubReviewController, not the generic /{targetType}/{targetId} with id "pull".
        mvc.perform(get("/api/code-reviews/github/pull").param("projectDirectory", repo).param("targetId", "acme:widgets:7"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pullRequest.title").value("Add widget"));

        // The generic endpoints address the same review with the colon id.
        mvc.perform(get("/api/code-reviews/github-pr/acme:widgets:7").param("projectDirectory", repo))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.github.number").value(7))
                .andExpect(jsonPath("$.comments.length()").value(2));
        mvc.perform(post("/api/code-reviews/github-pr/acme:widgets:7/comments").contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("projectDirectory", repo, "filePath", "src/Widget.java", "side", "new",
                                "lineNumber", 3, "body", "Rename this."))))
                .andExpect(status().isOk());

        mvc.perform(post("/api/code-reviews/github/publish").contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("projectDirectory", repo, "targetId", "acme:widgets:7", "event", "COMMENT"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.published.event").value("COMMENT"))
                .andExpect(jsonPath("$.review.github.lastPublishedReviewId").value(502));
        assertEquals(1, MAPPER.readTree(cli.stdins.get(1)).path("comments").size());
    }

    @Test
    void errorsMapToStatusCodesAndWritesAcceptJsonOnly() throws Exception {
        mvc.perform(get("/api/code-reviews/github/pull").param("projectDirectory", repo).param("targetId", "acme/widgets#7"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").exists());
        mvc.perform(get("/api/code-reviews/github"))
                .andExpect(status().isBadRequest());

        mvc.perform(post("/api/code-reviews/github/publish").contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("projectDirectory", repo, "targetId", "acme:widgets:9"))))
                .andExpect(status().isConflict());

        // A cross-site HTML form cannot publish: only application/json is accepted.
        mvc.perform(post("/api/code-reviews/github/publish").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("projectDirectory", repo).param("targetId", "acme:widgets:7"))
                .andExpect(status().isUnsupportedMediaType());

        cli.failure = new CliOutcome(1, "{\"ok\":false,\"error\":\"GitHub rejected the token (HTTP 401)\"}", "");
        mvc.perform(post("/api/code-reviews/github/import").contentType(MediaType.APPLICATION_JSON)
                        .content(json(Map.of("projectDirectory", repo, "ref", "acme/widgets#7"))))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error").value("GitHub rejected the token (HTTP 401)"));
        assertEquals(1, cli.calls.size(), "only the import reached the CLI");
    }

    private static String json(Map<String, ?> body) throws Exception {
        return MAPPER.writeValueAsString(body);
    }
}
