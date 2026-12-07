/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class SpinToolTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path temp;

    @Test
    void statusInspectsInstalledSpinAndV2SourceDirectory() throws Exception {
        Files.createDirectories(temp.resolve(".kompile"));
        Files.writeString(temp.resolve(".kompile/spin.json"), """
                {"id":"demo-spin","displayName":"Demo Spin","version":"1.2.0","delivery":"embedded","role":"demo-role"}
                """);
        Files.writeString(temp.resolve("spin.yaml"), "schemaVersion: '2'\nmetadata:\n  id: demo-spin\n");
        Files.createDirectories(temp.resolve("project"));
        Files.writeString(temp.resolve("project/kompile.project.json"), """
                {"schemaVersion":1,"distribution":{"delivery":"native","software":[{"id":"a"}],"targets":[{"id":"t1"}]},"models":[],"pipelines":[],"components":[]}
                """);

        SpinTool tool = new SpinTool(JSON, temp);
        ObjectNode params = JSON.createObjectNode().put("action", "status");
        ToolResult result = tool.execute(params, null);
        assertFalse(result.isError());
        String text = result.getOutput();
        assertTrue(text.contains("demo-spin"));
        assertTrue(text.contains("v2 (project-backed)"));
        assertTrue(text.contains("Software:    1 item(s)"));
        assertTrue(text.contains("Targets:     1 target(s)"));
    }
}
