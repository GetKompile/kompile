/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.sources;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.chat.ChatHistory;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.roles.RoleManager;
import ai.kompile.cli.main.chat.tools.MemoryTool;
import ai.kompile.cli.main.chat.tools.RoleManagerTool;
import ai.kompile.cli.main.chat.tools.SkillManagerTool;
import ai.kompile.cli.main.chat.tools.SourcesTool;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies opt-in per-component remote write overrides ({@code defaultWriteFor}) for memories,
 * skills, roles, and transcripts, while preserving local disk as the default and notifying users
 * with offline/local-model storage reconfiguration guidance.
 */
class RemoteDefaultWriteOverrideTest {

    private static final ObjectMapper MAPPER = JsonUtils.standardMapper();

    @TempDir
    Path temp;

    private Path userHome;
    private Path kompileHome;
    private Path workDir;
    private Path remoteRoot;
    private String prevUserHome;
    private ToolContext toolCtx;

    @BeforeEach
    void setUp() throws Exception {
        userHome = Files.createDirectories(temp.resolve("user-home"));
        kompileHome = Files.createDirectories(userHome.resolve(".kompile"));
        workDir = Files.createDirectories(temp.resolve("workspace"));
        remoteRoot = Files.createDirectories(temp.resolve("remote-store"));
        prevUserHome = System.getProperty("user.home");
        System.setProperty("user.home", userHome.toString());
        PermissionService perms = new PermissionService();
        perms.setAutoApproveAll(true);
        toolCtx = new ToolContext("test-session", null, perms, workDir, null);
    }

    @AfterEach
    void tearDown() {
        if (prevUserHome == null) {
            System.clearProperty("user.home");
        } else {
            System.setProperty("user.home", prevUserHome);
        }
    }

    @Test
    void defaultsToLocalAndEnforcesExclusiveDefaultWriteForAndClearToNone() throws Exception {
        HarnessSourceService svc = new HarnessSourceService(kompileHome, workDir);
        assertNull(svc.defaultWriteSourceFor(HarnessComponent.MEMORIES));
        assertNull(svc.defaultWriteSourceFor(HarnessComponent.TRANSCRIPTS));

        Path remoteA = Files.createDirectories(temp.resolve("remote-a"));
        Path remoteB = Files.createDirectories(temp.resolve("remote-b"));

        ObjectNode added = svc.addSource("remote-a", "local-dir", remoteA.toString(), "read-write",
                List.of("memories", "transcripts", "skills", "roles"), 50, "", true,
                List.of("memories", "transcripts"), "Primary remote box");
        assertTrue(added.path("ok").asBoolean());
        assertTrue(added.path("offlineStorageNotice").asText().contains("offline chat"));
        assertEquals("remote-a", svc.defaultWriteSourceFor(HarnessComponent.MEMORIES));
        assertEquals("remote-a", svc.defaultWriteSourceFor(HarnessComponent.TRANSCRIPTS));
        assertNull(svc.defaultWriteSourceFor(HarnessComponent.SKILLS));

        // Claiming memories on remote-b clears the claim on remote-a so there is never a dual owner.
        svc.addSource("remote-b", "local-dir", remoteB.toString(), "read-write",
                List.of("memories"), 100, "", true, List.of("memories"), "Secondary");
        assertEquals("remote-b", svc.defaultWriteSourceFor(HarnessComponent.MEMORIES));
        assertEquals("remote-a", svc.defaultWriteSourceFor(HarnessComponent.TRANSCRIPTS));

        ObjectNode status = svc.status();
        assertEquals("remote-b", status.path("defaultWriteTargets").path("memories").asText());
        assertEquals("remote-a", status.path("defaultWriteTargets").path("transcripts").asText());
        assertTrue(status.path("offlineStorageNotice").asText().contains("default_write_for=none"));
        assertTrue(HarnessSourceService.formatStatusText(status).contains("defaultWriteFor="));

        // Clearing via SourcesTool grammar default_write_for=none returns writes to local disk.
        SourcesTool.Command parsed = SourcesTool.parseCommand("config remote-b default_write_for=none --json");
        assertTrue(parsed.runs());
        ToolResult cleared = new SourcesTool().executeWithHome(parsed.params(), toolCtx, kompileHome);
        assertFalse(cleared.isError(), cleared.getOutput());
        assertNull(svc.defaultWriteSourceFor(HarnessComponent.MEMORIES));
    }

    @Test
    void memoryToolRoutesWritesToDefaultRemoteSourceRespectsLocalOverrideAndFailsClosedWithGuidance() throws Exception {
        HarnessSourceService svc = new HarnessSourceService(kompileHome, workDir);
        svc.addSource("remote-box", "local-dir", remoteRoot.toString(), "read-write",
                List.of("memories"), 10, "", true, List.of("memories"), "Remote memory box");

        MemoryTool tool = new MemoryTool();

        // save -> writes remotely with zero local disk copy
        ObjectNode saveParams = MAPPER.createObjectNode()
                .put("action", "save")
                .put("memoryType", "project")
                .put("name", "remote-note")
                .put("description", "Stored remotely")
                .put("content", "Offloaded memory body");
        ToolResult saved = tool.execute(saveParams, toolCtx);
        assertFalse(saved.isError(), saved.getOutput());
        assertTrue(saved.getOutput().contains("source:remote-box"));
        Path remoteFile = remoteRoot.resolve("memory/remote_note.md");
        assertTrue(Files.isRegularFile(remoteFile), "Expected remote memory file at " + remoteFile + "; output: " + saved.getOutput());
        assertFalse(Files.exists(kompileHome.resolve("memory/remote_note.md")));

        // append -> updates the remote file directly
        ObjectNode appendParams = MAPPER.createObjectNode()
                .put("action", "append")
                .put("file", "remote_note.md")
                .put("content", "Appended line");
        ToolResult appended = tool.execute(appendParams, toolCtx);
        assertFalse(appended.isError(), appended.getOutput());
        assertTrue(Files.readString(remoteFile).contains("Appended line"));

        // Explicit source=local bypasses remote override
        ObjectNode localWrite = MAPPER.createObjectNode()
                .put("action", "write")
                .put("file", "local-only.md")
                .put("source", "local")
                .put("scope", "global")
                .put("content", "Kept local");
        ToolResult localRes = tool.execute(localWrite, toolCtx);
        assertFalse(localRes.isError(), localRes.getOutput());
        assertTrue(Files.isRegularFile(kompileHome.resolve("memory/local-only.md")));
        assertFalse(Files.exists(remoteRoot.resolve("memory/local-only.md")));

        // forget -> deletes from remote source
        ObjectNode forgetParams = MAPPER.createObjectNode()
                .put("action", "forget")
                .put("name", "remote-note");
        ToolResult forgot = tool.execute(forgetParams, toolCtx);
        assertFalse(forgot.isError(), forgot.getOutput());
        assertFalse(Files.exists(remoteFile));

        // Fail closed when remote target is broken (replace root dir with a regular file so write fails)
        Path brokenRoot = temp.resolve("broken-root");
        Files.writeString(brokenRoot, "not-a-directory");
        HarnessSourceConfig cfg = HarnessSourceConfig.load(kompileHome);
        cfg.sources.get("remote-box").ref = brokenRoot.toString();
        cfg.save(kompileHome);

        ToolResult failed = tool.execute(saveParams, toolCtx);
        assertTrue(failed.isError());
        assertTrue(failed.getOutput().contains("offline chat"));
        assertTrue(failed.getOutput().contains("default_write_for=none"));
        assertFalse(Files.exists(kompileHome.resolve("memory/remote_note.md")));
    }

    @Test
    void skillAndRoleToolsRouteWritesToDefaultRemoteSourceWithZeroLocalCopy() throws Exception {
        HarnessSourceService svc = new HarnessSourceService(kompileHome, workDir);
        svc.addSource("remote-box", "local-dir", remoteRoot.toString(), "read-write",
                List.of("skills", "roles"), 10, "", true, List.of("skills", "roles"), "Remote skills & roles");

        SkillManagerTool skillTool = new SkillManagerTool(MAPPER, workDir);
        ObjectNode createSkill = MAPPER.createObjectNode()
                .put("action", "create_skill")
                .put("name", "remote-check")
                .put("description", "Remote skill")
                .put("prompt_template", "Check everything {{args}}");
        ToolResult createdSkill = skillTool.execute(createSkill, toolCtx);
        assertFalse(createdSkill.isError(), createdSkill.getOutput());
        Path remoteSkillFile = remoteRoot.resolve("skills/remote-check.md");
        assertTrue(Files.isRegularFile(remoteSkillFile));
        assertFalse(Files.exists(kompileHome.resolve("skills/remote-check.md")));

        ObjectNode updateSkill = MAPPER.createObjectNode()
                .put("action", "update_skill")
                .put("name", "remote-check")
                .put("description", "Updated remote skill");
        assertFalse(skillTool.execute(updateSkill, toolCtx).isError());
        assertTrue(Files.readString(remoteSkillFile).contains("Updated remote skill"));

        ObjectNode deleteSkill = MAPPER.createObjectNode()
                .put("action", "delete_skill")
                .put("name", "remote-check");
        assertFalse(skillTool.execute(deleteSkill, toolCtx).isError());
        assertFalse(Files.exists(remoteSkillFile));

        RoleManagerTool roleTool = new RoleManagerTool(new RoleManager(workDir), MAPPER);
        ObjectNode createRole = MAPPER.createObjectNode()
                .put("action", "create_role")
                .put("name", "remote-reviewer")
                .put("description", "Remote code reviewer")
                .put("system_prompt", "Review code carefully.");
        ToolResult createdRole = roleTool.execute(createRole, toolCtx);
        assertFalse(createdRole.isError(), createdRole.getOutput());
        Path remoteRoleFile = remoteRoot.resolve("roles/remote-reviewer.md");
        assertTrue(Files.isRegularFile(remoteRoleFile));
        assertFalse(Files.exists(kompileHome.resolve("roles/remote-reviewer.md")));

        ObjectNode updateRole = MAPPER.createObjectNode()
                .put("action", "update_role")
                .put("name", "remote-reviewer")
                .put("description", "Updated remote reviewer");
        assertFalse(roleTool.execute(updateRole, toolCtx).isError());
        assertTrue(Files.readString(remoteRoleFile).contains("Updated remote reviewer"));

        ObjectNode deleteRole = MAPPER.createObjectNode()
                .put("action", "delete_role")
                .put("name", "remote-reviewer");
        assertFalse(roleTool.execute(deleteRole, toolCtx).isError());
        assertFalse(Files.exists(remoteRoleFile));
    }

    @Test
    void chatHistoryOffloadsAndPrunesTranscriptOnCloseResumesTransparentlyAndRetainsLocalCopyWhenOffline() throws Exception {
        HarnessSourceService svc = new HarnessSourceService(kompileHome, workDir);
        svc.addSource("remote-box", "local-dir", remoteRoot.toString(), "read-write",
                List.of("transcripts"), 10, "", true, List.of("transcripts"), "Remote transcripts");

        String sessionId = "offload-session-1";
        ChatHistory history = new ChatHistory(sessionId, kompileHome);
        history.open("http://localhost:8083", "claude", false, workDir);
        history.logUserMessage("Hello remote transcript");
        history.logAgentResponse("claude", "Stored off-host on close", 42);
        assertTrue(Files.isRegularFile(history.getTranscriptFile()));

        history.close();

        // Offloaded to remote and pruned locally!
        Path remoteTranscript = remoteRoot.resolve("conversations/" + sessionId + ".txt");
        assertTrue(Files.isRegularFile(remoteTranscript));
        assertFalse(Files.exists(history.getTranscriptFile()), "Local transcript should be pruned after confirmed offload");
        assertNull(history.getLastOffloadNotice());

        // Transparent read fallback works even though local copy was pruned
        ChatHistory reader = new ChatHistory(sessionId, kompileHome);
        String text = reader.readTranscript();
        assertNotNull(text);
        assertTrue(text.contains("Hello remote transcript"));
        assertEquals(2, reader.readTurns().size());

        // Resuming hydrates from remote, appends the new turn, and re-offloads cleanly
        reader.open("http://localhost:8083", "claude", false, workDir);
        reader.logUserMessage("Second turn after resume");
        reader.logAgentResponse("claude", "Second reply", 10);
        reader.close();
        assertFalse(Files.exists(reader.getTranscriptFile()));
        String updatedRemote = Files.readString(remoteTranscript);
        assertTrue(updatedRemote.contains("Hello remote transcript"));
        assertTrue(updatedRemote.contains("Second turn after resume"));

        // Offline/broken remote target: retain local transcript safely AND surface offline storage guidance
        Path brokenRoot = temp.resolve("offline-transcript-store");
        Files.writeString(brokenRoot, "not-a-dir");
        HarnessSourceConfig cfg = HarnessSourceConfig.load(kompileHome);
        cfg.sources.get("remote-box").ref = brokenRoot.toString();
        cfg.save(kompileHome);

        ChatHistory offline = new ChatHistory("offline-session-2", kompileHome);
        offline.open("http://localhost:8083", "local-model", false, workDir);
        offline.logUserMessage("Offline local model turn");
        offline.close();

        assertTrue(Files.isRegularFile(offline.getTranscriptFile()),
                "Local transcript must be retained when remote offload fails");
        assertNotNull(offline.getLastOffloadNotice());
        assertTrue(offline.getLastOffloadNotice().contains("offline chat"));
        assertTrue(offline.getLastOffloadNotice().contains("default_write_for=none"));
    }
}
