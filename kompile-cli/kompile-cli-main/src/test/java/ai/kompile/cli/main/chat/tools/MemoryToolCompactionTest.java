/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Save-time deduplication, the compact action, and the memory a subagent starts with. */
@TemporaryUserHome
class MemoryToolCompactionTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path tempDir;

    @Test
    void savingANearDuplicateUpdatesTheExistingMemoryInsteadOfAddingACopy() throws Exception {
        MemoryTool tool = new MemoryTool(tempDir.resolve(".claude"));
        ToolContext context = newContext();
        ToolResult first = tool.execute(save("never broad pkill",
                "Never run broad pkill or killall; kill only the exact PID you spawned yourself."), context);
        assertFalse(first.isError(), first::getOutput);

        ToolResult second = tool.execute(save("no pkill please",
                "Never run broad pkill or killall: kill only the exact PID you spawned yourself."), context);

        assertFalse(second.isError(), second::getOutput);
        assertTrue(second.getOutput().contains("merged into never_broad_pkill.md"), second.getOutput());
        assertTrue(second.getOutput().contains("Saved typed memory 'never broad pkill' (type=feedback) to "),
                "the compaction working set tracks saves by this line: " + second.getOutput());
        Path dir = memoryDir();
        assertFalse(Files.exists(dir.resolve("no_pkill_please.md")));
        String index = Files.readString(dir.resolve("MEMORY.md"));
        assertEquals(1, index.split("\\]\\(never_broad_pkill\\.md\\)", -1).length - 1, index);
    }

    @Test
    void saveWithoutADescriptionIndexesItsFirstLineOfProse() throws Exception {
        MemoryTool tool = new MemoryTool(tempDir.resolve(".claude"));
        ObjectNode params = save("mvn location", "## Where\n\nMaven lives at ~/dev-apps/mvn/bin/mvn.");
        params.remove("description");

        ToolResult result = tool.execute(params, newContext());

        assertFalse(result.isError(), result::getOutput);
        String memory = Files.readString(memoryDir().resolve("mvn_location.md"));
        assertTrue(memory.contains("description: Where\n"), memory);
        assertTrue(Files.readString(memoryDir().resolve("MEMORY.md"))
                .contains("(mvn_location.md) — [feedback] Where"));
    }

    @Test
    void compactActionReportsByDefaultAndCollapsesOnlyWithApply() throws Exception {
        Path dir = memoryDir();
        Files.createDirectories(dir);
        for (int attempt = 1; attempt <= 3; attempt++) {
            Path file = dir.resolve("vulkan_apk_build_attempt_" + attempt + ".md");
            Files.writeString(file, "---\nname: vulkan apk build attempt " + attempt
                    + "\ndescription: attempt " + attempt + "\ntype: project\n---\n\n"
                    + "Offline Vulkan APK build for the tensor flavor, attempt " + attempt
                    + " outcome recorded.\n");
            Files.setLastModifiedTime(file, FileTime.fromMillis(1_700_000_000_000L + attempt * 60_000L));
        }
        MemoryTool tool = new MemoryTool(tempDir.resolve(".claude"));
        ObjectNode dryRun = MAPPER.createObjectNode().put("action", "compact").put("scope", "project");

        ToolResult report = tool.execute(dryRun, newContext());

        assertFalse(report.isError(), report::getOutput);
        assertTrue(report.getOutput().contains("Would collapse 2 duplicate file(s) into 1 memory"),
                report.getOutput());
        assertTrue(Files.exists(dir.resolve("vulkan_apk_build_attempt_1.md")));

        ToolResult applied = tool.execute(dryRun.deepCopy().put("apply", true), newContext());

        assertFalse(applied.isError(), applied::getOutput);
        assertTrue(applied.getOutput().contains("Collapsed 2 duplicate file(s)"), applied.getOutput());
        assertTrue(Files.exists(dir.resolve("vulkan_apk_build_attempt_3.md")));
        assertFalse(Files.exists(dir.resolve("vulkan_apk_build_attempt_1.md")));
        assertFalse(Files.exists(dir.resolve("vulkan_apk_build_attempt_2.md")));
    }

    @Test
    void mergeCollapsesParaphrasedMemoriesInPlaceInTheIndex() throws Exception {
        Path dir = memoryDir();
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("feedback_wizard_must_be_default_login.md"),
                "---\nname: wizard default login\ndescription: Wizards must BE the default command path\n"
                        + "type: feedback\n---\n\nThe login wizard is the default path, not a setup subcommand.\n");
        Files.writeString(dir.resolve("feedback_bare_command_launches_wizard.md"),
                "---\nname: bare command launches wizard\ndescription: bare commands run their wizard\n"
                        + "type: feedback\n---\n\nAn interactive-first command invoked bare runs its wizard.\n");
        Files.writeString(dir.resolve("MEMORY.md"), String.join("\n",
                "# Kompile Memory Index", "", "## Standing guidance",
                "- [wizard default login](feedback_wizard_must_be_default_login.md) — [feedback] Wizards must BE the default",
                "- [bare command launches wizard](feedback_bare_command_launches_wizard.md) — [feedback] bare commands",
                "", "## Project", "- [other](other.md) — [project] other", ""));
        Files.writeString(dir.resolve("other.md"), "---\nname: other\ndescription: other\ntype: project\n---\n\nx\n");
        MemoryTool tool = new MemoryTool(tempDir.resolve(".claude"));
        ObjectNode params = MAPPER.createObjectNode().put("action", "merge").put("scope", "project")
                .put("name", "wizard is the default path")
                .put("description", "Interactive commands run their wizard when invoked bare; it is the default path")
                .put("content", "Every interactive-first command runs its wizard when invoked bare. "
                        + "The wizard IS the default path (login included), never an extra setup subcommand.");
        params.putArray("names").add("feedback_wizard_must_be_default_login.md").add("bare command launches wizard");

        ToolResult result = tool.execute(params, newContext());

        assertFalse(result.isError(), result::getOutput);
        assertFalse(Files.exists(dir.resolve("feedback_wizard_must_be_default_login.md")));
        assertFalse(Files.exists(dir.resolve("feedback_bare_command_launches_wizard.md")));
        String merged = Files.readString(dir.resolve("wizard_is_the_default_path.md"));
        assertTrue(merged.contains("type: feedback"), merged);
        assertTrue(merged.contains("never an extra setup subcommand"), merged);
        String index = Files.readString(dir.resolve("MEMORY.md"));
        int standing = index.indexOf("## Standing guidance");
        int line = index.indexOf("- [wizard is the default path](wizard_is_the_default_path.md) — [feedback] Interactive");
        assertTrue(standing >= 0 && line > standing && line < index.indexOf("## Project"),
                "the merged memory keeps its place in the curated section:\n" + index);
        assertEquals(1, index.split("wizard_is_the_default_path\\.md", -1).length - 1, index);

        ObjectNode single = MAPPER.createObjectNode().put("action", "merge").put("scope", "project");
        single.putArray("names").add("other.md");
        assertTrue(tool.execute(single, newContext()).isError(), "one memory is not a merge");
    }

    @Test
    void subagentsStartWithTheParentsSelectedMemoryIndex() throws Exception {
        assertEquals("", MemoryTool.subagentMemoryBrief(tempDir), "no memory, no brief");
        Files.createDirectories(memoryDir());
        Files.writeString(memoryDir().resolve("MEMORY.md"),
                "- [heavy builds](heavy_builds.md) — [feedback] run heavy builds in the foreground\n");

        String brief = MemoryTool.subagentMemoryBrief(tempDir);

        assertTrue(brief.startsWith("# Kompile memory"), brief);
        assertTrue(brief.contains("run heavy builds in the foreground"), brief);
        assertTrue(brief.contains("memory action=recall"), brief);
    }

    private ObjectNode save(String name, String content) {
        return MAPPER.createObjectNode()
                .put("action", "save")
                .put("scope", "project")
                .put("memoryType", "feedback")
                .put("name", name)
                .put("description", name)
                .put("content", content);
    }

    private Path memoryDir() {
        return tempDir.resolve(".kompile").resolve("memory");
    }

    private ToolContext newContext() {
        PermissionService permissions = new PermissionService();
        permissions.setAutoApproveAll(true);
        return new ToolContext("memory-compaction-test-" + System.nanoTime(), null,
                permissions, tempDir, new ToolRegistry(MAPPER));
    }
}
