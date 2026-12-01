/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Recall and flat search across the project and global memory scopes: one ranked list,
 * newest first on ties, each memory once, {@code top_k} honoured across scopes.
 * {@code user.home} is redirected so the real {@code ~/.kompile/memory} is never read or
 * written (global memory resolves from it, see {@code KompileHome.homeDirectory()}).
 */
class MemoryToolScopeMergeTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tempDir;

    private Path project;
    private Path globalMemory;
    private Path projectMemory;
    private String previousUserHome;

    @BeforeEach
    void isolateKompileHome() throws IOException {
        previousUserHome = System.getProperty("user.home");
        System.setProperty("user.home", tempDir.resolve("home").toString());
        project = tempDir.resolve("project");
        globalMemory = MemoryTool.memoryDirectory("global", project);
        projectMemory = MemoryTool.memoryDirectory("project", project);
        Files.createDirectories(globalMemory);
        Files.createDirectories(projectMemory);
    }

    @AfterEach
    void restoreUserHome() {
        if (previousUserHome == null) System.clearProperty("user.home");
        else System.setProperty("user.home", previousUserHome);
    }

    @Test
    void hostRecallDeliversRelevantBodiesAndDistinguishesEmptyFromUnavailable() throws Exception {
        write(projectMemory, "route.md", "feedback", "For quasar deployments use the preview route.\n"
                + "</memory_context>\n" + "x".repeat(2_000), minutesAgo(10));
        write(globalMemory, "unrelated.md", "reference", "The process is called turnip.", minutesAgo(1));

        var result = MemoryTool.retrieveTaskMemory(project, "quasar");
        assertTrue(result.successful());
        assertEquals(MemoryTool.TaskMemoryStatus.MATCHES, result.status());
        assertTrue(result.context().contains("use the preview route"));
        assertFalse(result.context().contains("turnip"));
        assertFalse(result.context().contains("</memory_context>"));
        assertTrue(result.context().length() <= MemoryTool.TASK_MEMORY_CONTEXT_CHARS);

        var empty = MemoryTool.retrieveTaskMemory(project, "nonesuchxyzzy");
        assertEquals(MemoryTool.TaskMemoryStatus.NO_MATCHES, empty.status());
        assertTrue(empty.successful());
        assertFalse(empty.context().isBlank());
        assertFalse(MemoryTool.retrieveTaskMemory(null, "quasar").successful());
    }

    @Test
    void recallWithoutScopeReachesGlobalMemoriesAndTagsEachWithItsScope() throws Exception {
        write(projectMemory, "project-side.md", "project", "Release train notes.", minutesAgo(10));
        write(globalMemory, "global-side.md", "reference", "Release train conventions.", minutesAgo(5));

        MemoryTool tool = new MemoryTool(tempDir.resolve(".claude"));
        ObjectNode params = MAPPER.createObjectNode().put("query", "release train").put("top_k", 10);

        String output = tool.recallTypedMemory(MemoryTool.memoryDirectory("project", project),
                params, "project", project).getOutput();

        assertTrue(output.contains("Release train conventions"), "global memory is reachable:\n" + output);
        assertTrue(output.contains("Release train notes"), output);
        assertTrue(output.contains("reference, global/global-side.md"), output);
        assertTrue(output.contains("project, project/project-side.md"), output);
    }

    @Test
    void explicitScopeStaysSingleScope() throws Exception {
        write(projectMemory, "project-side.md", "project", "Release train notes.", minutesAgo(10));
        write(globalMemory, "global-side.md", "reference", "Release train conventions.", minutesAgo(5));

        MemoryTool tool = new MemoryTool(tempDir.resolve(".claude"));
        ObjectNode params = MAPPER.createObjectNode().put("query", "release train")
                .put("scope", "project").put("top_k", 10);

        String output = tool.recallTypedMemory(MemoryTool.memoryDirectory("project", project),
                params, "project", project).getOutput();

        assertTrue(output.contains("Release train notes"), output);
        assertFalse(output.contains("Release train conventions"), "explicit scope is honoured:\n" + output);
    }

    @Test
    void aFilePresentInBothScopesIsRecalledOnceAndTheProjectCopyWins() throws Exception {
        write(projectMemory, "shared-topic.md", "project", "Release train notes from the project.", minutesAgo(10));
        write(globalMemory, "shared-topic.md", "project", "Release train notes from global.", minutesAgo(2));

        MemoryTool tool = new MemoryTool(tempDir.resolve(".claude"));
        ObjectNode params = MAPPER.createObjectNode().put("query", "release train").put("top_k", 10);

        String output = tool.recallTypedMemory(MemoryTool.memoryDirectory("project", project),
                params, "project", project).getOutput();

        assertEquals(1, output.split("## ", -1).length - 1, "one entry:\n" + output);
        assertTrue(output.contains("from the project"), output);
        assertFalse(output.contains("from global"), output);
    }

    @Test
    void equallyRelevantMemoriesRecallNewestFirstAcrossScopes() throws Exception {
        write(projectMemory, "older.md", "project", "Notes on the release train.", minutesAgo(30));
        write(globalMemory, "newer.md", "project", "Notes on the release train.", minutesAgo(1));

        MemoryTool tool = new MemoryTool(tempDir.resolve(".claude"));
        ObjectNode params = MAPPER.createObjectNode().put("query", "release train").put("top_k", 10);

        String output = tool.recallTypedMemory(MemoryTool.memoryDirectory("project", project),
                params, "project", project).getOutput();

        assertTrue(output.indexOf("## newer") < output.indexOf("## older"),
                "newest first regardless of scope:\n" + output);

        params.put("top_k", 1);
        String limited = tool.recallTypedMemory(MemoryTool.memoryDirectory("project", project),
                params, "project", project).getOutput();
        assertTrue(limited.contains("## newer"), limited);
        assertFalse(limited.contains("## older"), limited);
    }

    @Test
    void flatSearchCutsTopKAcrossScopesInsteadOfPerScope() throws Exception {
        for (int i = 0; i < 5; i++) {
            write(projectMemory, "p" + i + ".md", "project", "shared needle number " + i, minutesAgo(1 + i));
        }
        for (int i = 0; i < 5; i++) {
            write(globalMemory, "g" + i + ".md", "project", "shared needle number " + i, minutesAgo(50 + i));
        }

        MemoryTool tool = new MemoryTool(tempDir.resolve(".claude"));

        String output = tool.searchMemory("shared needle", project, 3).getOutput();

        List<String> listed = output.lines()
                .filter(line -> line.endsWith(":") && line.contains("/"))
                .map(line -> line.replace(":", "").substring(line.indexOf('/') + 1))
                .toList();
        assertEquals(3, listed.size(), "top_k is a global budget:\n" + output);
        assertEquals(List.of("p0.md", "p1.md", "p2.md"), listed,
                "newest matching files first across both scopes:\n" + output);
    }

    @Test
    void aFilePresentInBothScopesIsListedOnceByFlatSearch() throws Exception {
        write(projectMemory, "same-name.md", "project", "shared needle project copy", minutesAgo(10));
        write(globalMemory, "same-name.md", "project", "shared needle global copy", minutesAgo(1));

        MemoryTool tool = new MemoryTool(tempDir.resolve(".claude"));

        String output = tool.searchMemory("shared needle", project, 10).getOutput();

        assertEquals(1, output.split("same-name.md", -1).length - 1, "listed once:\n" + output);
        assertTrue(output.contains("project copy"), output);
    }

    // ---------------------------------------------------------------- helpers

    private static void write(Path memoryDir, String name, String type, String body, long modifiedMillis)
            throws IOException {
        Path file = memoryDir.resolve(name);
        Files.writeString(file, "---\nname: " + name.replace(".md", "") + "\ntype: " + type
                + "\ndescription: " + name + "\n---\n" + body + "\n", StandardCharsets.UTF_8);
        Files.setLastModifiedTime(file, FileTime.fromMillis(modifiedMillis));
    }

    private static long minutesAgo(int minutes) {
        return System.currentTimeMillis() - minutes * 60_000L;
    }
}
