package ai.kompile.app.web.controllers;

import ai.kompile.cli.common.ChatWorkspaceStore;
import ai.kompile.cli.common.WebChatContext;
import ai.kompile.cli.common.chat.sources.ChatSessionSummary;
import ai.kompile.cli.common.chat.sources.ChatSourceAdapter;
import ai.kompile.cli.common.chat.sources.ChatSourceRegistry;
import ai.kompile.cli.common.chat.sources.ChatTurn;
import ai.kompile.cli.common.chat.sources.CliLiveEventLog;
import ai.kompile.cli.common.chat.sources.KompileTranscriptFormat;
import ai.kompile.cli.common.chat.sources.SourceInfo;
import ai.kompile.cli.common.chat.sources.adapters.KompileAdapter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class ChatWorkspaceControllerTest {
    @TempDir Path temp;
    String mode, directory;
    ChatWorkspaceController controller;
    @BeforeEach void setup() {
        mode = System.getProperty(WebChatContext.MODE);
        directory = System.getProperty(WebChatContext.WORKING_DIRECTORY);
        System.setProperty(WebChatContext.MODE, "workspace");
        System.setProperty(WebChatContext.WORKING_DIRECTORY, temp.toString());
        controller = new ChatWorkspaceController(new ChatWorkspaceStore(temp.resolve(".kompile/chat-workspace.json")),
                new KompileAdapter(temp.resolve("conversations")));
    }
    @AfterEach void restore() {
        restore(WebChatContext.MODE, mode); restore(WebChatContext.WORKING_DIRECTORY, directory);
    }
    @Test void setupCatalogDelegatesToCliInTheRegisteredProjectWithoutCreatingChat() throws Exception {
        var harness = org.mockito.Mockito.mock(ai.kompile.app.services.agent.ChatHarnessClient.class);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "harness", harness);
        var project = controller.addProject(new ChatWorkspaceController.ProjectRequest(temp.toString()));
        var options = ai.kompile.cli.common.util.JsonUtils.standardMapper().createObjectNode().put("available", true);
        org.mockito.Mockito.when(harness.setupChat(org.mockito.ArgumentMatchers.eq(temp.toRealPath().toString()), org.mockito.ArgumentMatchers.any())).thenReturn(options);
        assertSame(options, controller.setupOptions(project.id(), new ChatWorkspaceController.SetupRequest(null,
                ai.kompile.cli.common.util.JsonUtils.standardMapper().createObjectNode().put("runtime", "direct"))));
        assertTrue(controller.workspace().projects().get(0).chats().isEmpty());
        org.mockito.Mockito.verify(harness).setupChat(org.mockito.ArgumentMatchers.eq(temp.toRealPath().toString()),
                org.mockito.ArgumentMatchers.argThat(p -> "catalog".equals(p.path("action").asText())
                        && "direct".equals(p.path("selection").path("runtime").asText())
                        && !p.path("refresh").asBoolean(false)));

        controller.setupOptions(project.id(), new ChatWorkspaceController.SetupRequest(null,
                ai.kompile.cli.common.util.JsonUtils.standardMapper().createObjectNode().put("runtime", "direct"), true));
        org.mockito.Mockito.verify(harness).setupChat(org.mockito.ArgumentMatchers.eq(temp.toRealPath().toString()),
                org.mockito.ArgumentMatchers.argThat(p -> "catalog".equals(p.path("action").asText())
                        && p.path("refresh").asBoolean(false)));
    }
    @Test void configuredChatUsesTheSameSessionIdForCliPinsAndWorkspaceMetadata() throws Exception {
        var harness = org.mockito.Mockito.mock(ai.kompile.app.services.agent.ChatHarnessClient.class);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "harness", harness);
        var project = controller.addProject(new ChatWorkspaceController.ProjectRequest(temp.toString()));
        var result = ai.kompile.cli.common.util.JsonUtils.standardMapper().createObjectNode().put("ok", true).put("framework", "standard").put("model", "fresh-model");
        org.mockito.Mockito.when(harness.setupChat(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any())).thenReturn(result);
        var chat = controller.setupCreate(project.id(), new ChatWorkspaceController.SetupRequest("New configured chat",
                ai.kompile.cli.common.util.JsonUtils.standardMapper().createObjectNode().put("model", "fresh-model")));
        assertEquals("fresh-model", chat.model());
        org.mockito.Mockito.verify(harness).setupChat(org.mockito.ArgumentMatchers.eq(temp.toRealPath().toString()),
                org.mockito.ArgumentMatchers.argThat(p -> "create".equals(p.path("action").asText()) && chat.id().equals(p.path("sessionId").asText())));
        assertEquals(chat, controller.workspace().projects().get(0).chats().get(0));
    }
    @Test void rejectedSetupDoesNotRegisterAnUnconfiguredConversation() throws Exception {
        var harness = org.mockito.Mockito.mock(ai.kompile.app.services.agent.ChatHarnessClient.class);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "harness", harness);
        var project = controller.addProject(new ChatWorkspaceController.ProjectRequest(temp.toString()));
        org.mockito.Mockito.when(harness.setupChat(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(ai.kompile.cli.common.util.JsonUtils.standardMapper().createObjectNode().put("ok", false).put("status", "Unsupported model option"));
        assertThrows(ResponseStatusException.class, () -> controller.setupCreate(project.id(), new ChatWorkspaceController.SetupRequest("Rejected",
                ai.kompile.cli.common.util.JsonUtils.standardMapper().createObjectNode())));
        assertTrue(controller.workspace().projects().get(0).chats().isEmpty());
        assertThrows(ResponseStatusException.class, () -> controller.setupOptions("unregistered", null));
        org.mockito.Mockito.verify(harness, org.mockito.Mockito.times(1)).setupChat(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any());
    }
    static void restore(String key, String value) {
        if (value == null) System.clearProperty(key); else System.setProperty(key, value);
    }
    private ai.kompile.cli.common.chat.sources.ChatSourceAdapter nativeReader(String source, Path transcript, Path cwd) {
        return new ai.kompile.cli.common.chat.sources.ChatSourceAdapter() {
            public String id() { return source; }
            public String displayName() { return source.equals("claude-code") ? "Claude Code" : source; }
            public ai.kompile.cli.common.chat.sources.SourceInfo discover() { throw new AssertionError("Do not enumerate twice"); }
            public java.util.List<ai.kompile.cli.common.chat.sources.ChatSessionSummary> list() throws java.io.IOException {
                if (!Files.exists(transcript)) throw new java.io.IOException("Vendor store unavailable");
                return java.util.List.of(new ai.kompile.cli.common.chat.sources.ChatSessionSummary(
                        "original-id", source, "Original title", source, 1, 1, cwd.toString()));
            }
            public java.util.Optional<Path> resolveWorkingDirectory(String id) {
                return "original-id".equals(id) ? java.util.Optional.of(cwd) : java.util.Optional.empty();
            }
            public java.util.List<ai.kompile.cli.common.chat.sources.ChatTurn> readTurns(String id) throws java.io.IOException {
                assertEquals("original-id", id);
                return java.util.List.of(new ai.kompile.cli.common.chat.sources.ChatTurn("assistant", Files.readString(transcript)));
            }
        };
    }

    @Test void projectVendorDiscoveryUsesScopedResumeReaderAndCanonicalDirectory() throws Exception {
        Path root = Files.createDirectory(temp.resolve("project"));
        Path nested = Files.createDirectory(root.resolve("nested"));
        Path other = Files.createDirectory(temp.resolve("other"));
        Path alias = Files.createSymbolicLink(temp.resolve("alias"), root);
        var scans = new java.util.concurrent.atomic.AtomicInteger();
        var reader = new ai.kompile.cli.common.chat.sources.ChatSourceAdapter() {
            public String id() { return "claude-code"; }
            public String displayName() { return "Claude Code"; }
            public ai.kompile.cli.common.chat.sources.SourceInfo discover() { throw new AssertionError("No discovery scan"); }
            public java.util.List<ai.kompile.cli.common.chat.sources.ChatSessionSummary> list() {
                throw new AssertionError("Use resume's project-scoped reader");
            }
            public java.util.List<ai.kompile.cli.common.chat.sources.ChatSessionSummary> list(Path directory) {
                assertEquals(root, directory);
                scans.incrementAndGet();
                return java.util.List.of(
                        summary("exact", root.toString()), summary("alias", alias.toString()),
                        summary("fallback", null), summary("unknown", null),
                        summary("nested", nested.toString()), summary("other", other.toString()),
                        summary("relative", "project"), summary("removed", temp.resolve("removed").toString()),
                        summary("subagent-child", root.toString()), summary("malformed", Character.toString(0)));
            }
            private ai.kompile.cli.common.chat.sources.ChatSessionSummary summary(String id, String cwd) {
                return new ai.kompile.cli.common.chat.sources.ChatSessionSummary(id, id(), id, id(), 1, 1, cwd);
            }
            public java.util.Optional<Path> resolveWorkingDirectory(String id) {
                return "fallback".equals(id) ? java.util.Optional.of(root) : java.util.Optional.empty();
            }
            public java.util.List<ai.kompile.cli.common.chat.sources.ChatTurn> readTurns(String id) {
                throw new AssertionError("Listing must not read or import turns");
            }
        };
        var store = new ChatWorkspaceStore(temp.resolve("workspace.json"));
        controller = new ChatWorkspaceController(store, new KompileAdapter(temp.resolve("conversations")),
                ai.kompile.cli.common.chat.sources.ChatSourceRegistry.of(java.util.List.of(reader,
                        nativeReader("codex", temp.resolve("missing"), other))));
        var project = controller.addProject(new ChatWorkspaceController.ProjectRequest(root.toString()));
        assertEquals(2, controller.nativeSources().size());
        assertEquals(0, scans.get(), "Folders must appear before transcript scans");
        var folder = controller.projectNativeFolder(project.id(), "claude-code");
        assertNull(folder.error());
        assertEquals(java.util.List.of("exact", "alias", "fallback"),
                folder.chats().stream().map(ai.kompile.cli.common.chat.sources.ChatSessionSummary::sessionId).toList());
        assertEquals(1, scans.get());
        assertTrue(store.read().projects().get(0).chats().isEmpty());
        assertFalse(Files.exists(temp.resolve("conversations")));
    }

    @Test void projectVendorFailuresAreIsolatedAndRequestsValidateScope() throws Exception {
        Path transcript = temp.resolve("vendor.jsonl"); Files.writeString(transcript, "unchanged");
        controller = new ChatWorkspaceController(new ChatWorkspaceStore(temp.resolve("workspace.json")),
                new KompileAdapter(temp.resolve("conversations")),
                ai.kompile.cli.common.chat.sources.ChatSourceRegistry.of(java.util.List.of(
                        nativeReader("claude-code", temp.resolve("missing"), temp),
                        nativeReader("codex", transcript, temp))));
        var project = controller.addProject(new ChatWorkspaceController.ProjectRequest(temp.toString()));
        var unavailable = controller.projectNativeFolder(project.id(), "claude-code");
        assertEquals("Vendor store unavailable", unavailable.error());
        assertTrue(unavailable.chats().isEmpty());
        assertEquals(1, controller.projectNativeFolder(project.id(), "codex").chats().size());
        assertEquals("unchanged", Files.readString(transcript));
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> controller.projectNativeFolder("unknown", "codex")).getStatusCode().value());
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> controller.projectNativeFolder(project.id(), "cursor")).getStatusCode().value());
        System.setProperty(WebChatContext.MODE, "single");
        assertEquals(409, assertThrows(ResponseStatusException.class, controller::nativeSources).getStatusCode().value());
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> controller.projectNativeFolder(project.id(), "codex")).getStatusCode().value());
    }

    @Test void nativeFoldersReadOriginalStoresWithoutRegisteringOrImporting() throws Exception {
        Path transcript = temp.resolve("vendor.jsonl"); Files.writeString(transcript, "original");
        var store = new ChatWorkspaceStore(temp.resolve("workspace.json"));
        var registry = ai.kompile.cli.common.chat.sources.ChatSourceRegistry.of(java.util.List.of(
                nativeReader("claude-code", transcript, temp), nativeReader("codex", transcript, temp),
                nativeReader("cursor", transcript, temp)));
        controller = new ChatWorkspaceController(store, new KompileAdapter(temp.resolve("conversations")), registry);
        var folders = controller.nativeFolders();
        assertEquals(2, folders.size());
        assertEquals("Claude Code", folders.get(0).name());
        assertEquals("original-id", folders.get(0).chats().get(0).sessionId());
        assertTrue(store.read().projects().isEmpty());
        assertFalse(Files.exists(temp.resolve("conversations")));
        assertEquals("original", Files.readString(transcript));
    }

    @Test void openingNativeChatStoresOnlyReferenceAndReadsLiveOriginalTranscript() throws Exception {
        Path transcript = temp.resolve("vendor.jsonl"); Files.writeString(transcript, "original");
        var store = new ChatWorkspaceStore(temp.resolve("workspace.json"));
        controller = new ChatWorkspaceController(store, new KompileAdapter(temp.resolve("conversations")),
                ai.kompile.cli.common.chat.sources.ChatSourceRegistry.of(java.util.List.of(nativeReader("claude-code", transcript, temp))));
        var request = new ChatWorkspaceController.NativeRequest("claude-code", "original-id");
        var selected = controller.openNative(request);
        assertEquals(selected.chat(), controller.openNative(request).chat());
        // Opens directly in the vendor's native framework so typing is bidirectional by default.
        assertEquals("claude", selected.chat().framework());
        assertEquals("claude-code", selected.chat().nativeSource());
        assertEquals("original-id", selected.chat().nativeSessionId());
        assertEquals(selected.chat(), controller.workspace().projects().get(0).chats().get(0));
        var original = controller.transcript(temp.toString(), selected.chat().id());
        assertEquals(selected.chat().id(), original.sessionId());
        assertEquals("original", original.turns().get(0).content());
        Files.writeString(transcript, "updated in vendor");
        assertEquals("updated in vendor", controller.transcript(temp.toString(), selected.chat().id()).turns().get(0).content());
        assertThrows(ResponseStatusException.class, () -> controller.renameChat(selected.project().id(), selected.chat().id(),
                new ChatWorkspaceController.ChatRequest("changed")));
        assertFalse(Files.exists(temp.resolve("conversations")));
        assertEquals("updated in vendor", Files.readString(transcript));

        // Once the first Kompile turn carried the vendor's turns over, the chat's own transcript is shown.
        Path conversations = Files.createDirectories(temp.resolve("conversations"));
        Files.writeString(conversations.resolve(selected.chat().id() + ".txt"), String.join("\n",
                "CWD:     " + temp.toRealPath(), "",
                "[system] " + ai.kompile.cli.common.chat.sources.KompileTranscriptFormat.carriedOverEvent("claude-code", "original-id"), "",
                "< updated in vendor", "", "> on kompile", "", "< kompile answer", ""));
        var carried = controller.transcript(temp.toString(), selected.chat().id());
        assertEquals(selected.chat().id(), carried.sessionId());
        assertEquals(java.util.List.of("updated in vendor", "on kompile", "kompile answer"),
                carried.turns().stream().map(ai.kompile.cli.common.chat.sources.ChatTurn::content).toList());
    }

    @Test void aTranscriptCarriedOverFromAnotherVendorSessionDoesNotReplaceTheVendorView() throws Exception {
        Path transcript = temp.resolve("vendor.jsonl"); Files.writeString(transcript, "original");
        var store = new ChatWorkspaceStore(temp.resolve("workspace.json"));
        controller = new ChatWorkspaceController(store, new KompileAdapter(temp.resolve("conversations")),
                ai.kompile.cli.common.chat.sources.ChatSourceRegistry.of(java.util.List.of(nativeReader("codex", transcript, temp))));
        var chat = controller.openNative(new ChatWorkspaceController.NativeRequest("codex", "original-id")).chat();
        Path conversations = Files.createDirectories(temp.resolve("conversations"));
        Files.writeString(conversations.resolve(chat.id() + ".txt"), String.join("\n",
                "CWD:     " + temp.toRealPath(), "",
                "[system] " + ai.kompile.cli.common.chat.sources.KompileTranscriptFormat.carriedOverEvent("codex", "other-id"), "",
                "< not this session", ""));
        assertEquals(java.util.List.of("original"), controller.transcript(temp.toString(), chat.id()).turns().stream()
                .map(ai.kompile.cli.common.chat.sources.ChatTurn::content).toList());
    }

    @Test void kompileTurnsOfAChatOpenedBeforeCarryOverAreShownAfterTheVendorTurns() throws Exception {
        Path transcript = temp.resolve("vendor.jsonl"); Files.writeString(transcript, "original");
        var store = new ChatWorkspaceStore(temp.resolve("workspace.json"));
        controller = new ChatWorkspaceController(store, new KompileAdapter(temp.resolve("conversations")),
                ai.kompile.cli.common.chat.sources.ChatSourceRegistry.of(java.util.List.of(nativeReader("codex", transcript, temp))));
        // Opened as the vendor framework, then answered in Kompile: no carry-over marker.
        var chat = store.referenceNativeChat(temp, "codex", "original-id", "codex", "Original");
        Path conversations = Files.createDirectories(temp.resolve("conversations"));
        Files.writeString(conversations.resolve(chat.id() + ".txt"), String.join("\n",
                "CWD:     " + temp.toRealPath(), "", "> asked in kompile", "", "< answered in kompile", ""));
        var shown = controller.transcript(temp.toString(), chat.id());
        assertEquals(java.util.List.of("original", "Turns taken in Kompile chat:", "asked in kompile", "answered in kompile"),
                shown.turns().stream().map(ai.kompile.cli.common.chat.sources.ChatTurn::content).toList());
        assertEquals("system", shown.turns().get(1).role());
    }

    @Test void untouchedLegacyStandardNativeChatsUpgradeToBilateralNativeFramework() throws Exception {
        Path transcript = temp.resolve("vendor.jsonl"); Files.writeString(transcript, "original");
        var store = new ChatWorkspaceStore(temp.resolve("workspace.json"));
        controller = new ChatWorkspaceController(store, new KompileAdapter(temp.resolve("conversations")),
                ai.kompile.cli.common.chat.sources.ChatSourceRegistry.of(java.util.List.of(nativeReader("codex", transcript, temp))));
        var unstarted = store.referenceNativeChat(temp, "codex", "original-id", "standard", "Original");
        var started = store.referenceNativeChat(temp, "codex", "started-id", "standard", "Started");
        Path conversations = Files.createDirectories(temp.resolve("conversations"));
        Files.writeString(conversations.resolve(started.id() + ".txt"), String.join("\n",
                "CWD:     " + temp.toRealPath(), "", "> asked", "", "< answered", ""));
        var listed = controller.workspace().projects().get(0).chats();
        assertEquals("codex", listed.get(0).framework());
        assertEquals("codex", listed.get(0).nativeSource());
        assertEquals("codex", store.findChat(temp, unstarted.id()).framework());
        // One that already ran Kompile-only turns keeps the settings its own session recorded.
        assertEquals("standard", listed.get(1).framework());
        assertEquals("codex",
                controller.openNative(new ChatWorkspaceController.NativeRequest("codex", "original-id")).chat().framework());
    }

    @Test void everyVendorOpensInItsBilateralNativeFrameworkAndDeduplicatesSyncedTurns() throws Exception {
        var adapters = new java.util.ArrayList<ai.kompile.cli.common.chat.sources.ChatSourceAdapter>();
        var transcriptsByVendor = new java.util.LinkedHashMap<String, Path>();
        for (String source : java.util.List.of("claude-code", "codex", "gemini", "qwen", "opencode", "pi", "agy")) {
            Path file = temp.resolve(source + ".jsonl");
            Files.writeString(file, "original-" + source);
            transcriptsByVendor.put(source, file);
            adapters.add(nativeReader(source, file, temp));
        }
        var store = new ChatWorkspaceStore(temp.resolve("workspace.json"));
        controller = new ChatWorkspaceController(store, new KompileAdapter(temp.resolve("conversations")),
                ai.kompile.cli.common.chat.sources.ChatSourceRegistry.of(adapters));

        for (var entry : ChatWorkspaceStore.NATIVE_FRAMEWORKS.entrySet()) {
            var opened = controller.openNative(new ChatWorkspaceController.NativeRequest(entry.getKey(), "original-id"));
            assertEquals(entry.getValue(), opened.chat().framework(),
                    "Expected bilateral native framework for vendor " + entry.getKey());
            assertEquals(entry.getKey(), opened.chat().nativeSource());
        }

        // Bilateral turns written to BOTH the vendor transcript and Kompile ChatHistory must not duplicate.
        Path codexFile = transcriptsByVendor.get("codex");
        var codexChat = controller.openNative(new ChatWorkspaceController.NativeRequest("codex", "original-id")).chat();
        Files.writeString(codexFile, "synced reply");
        Path conversations = Files.createDirectories(temp.resolve("conversations"));
        Files.writeString(conversations.resolve(codexChat.id() + ".txt"), String.join("\n",
                "CWD:     " + temp.toRealPath(), "", "< synced reply", ""));
        var shown = controller.transcript(temp.toString(), codexChat.id());
        assertEquals(java.util.List.of("synced reply"),
                shown.turns().stream().map(ai.kompile.cli.common.chat.sources.ChatTurn::content).toList());
        var shownRich = controller.richTranscript(temp.toString(), codexChat.id());
        assertEquals(java.util.List.of("synced reply"),
                shownRich.turns().stream().map(ai.kompile.cli.common.chat.sources.ChatSourceAdapter.RichTurn::content).toList());
    }

    @Test void unknownNativeIdsAndSourcesAreRejectedAndUnavailableVendorsAreIsolated() throws Exception {
        Path transcript = temp.resolve("vendor.jsonl"); Files.writeString(transcript, "original");
        var store = new ChatWorkspaceStore(temp.resolve("workspace.json"));
        controller = new ChatWorkspaceController(store, new KompileAdapter(temp.resolve("conversations")),
                ai.kompile.cli.common.chat.sources.ChatSourceRegistry.of(java.util.List.of(
                        nativeReader("claude-code", temp.resolve("missing"), temp), nativeReader("codex", transcript, temp))));
        var folders = controller.nativeFolders();
        assertNotNull(folders.get(0).error());
        assertEquals(1, folders.get(1).chats().size());
        assertThrows(ResponseStatusException.class, () -> controller.openNative(new ChatWorkspaceController.NativeRequest("codex", "../../file")));
        assertThrows(ResponseStatusException.class, () -> controller.openNative(new ChatWorkspaceController.NativeRequest("cursor", "original-id")));
        assertTrue(store.read().projects().isEmpty());
        System.setProperty(WebChatContext.MODE, "single");
        assertThrows(ResponseStatusException.class, controller::nativeFolders);
        assertThrows(ResponseStatusException.class, () -> controller.openNative(new ChatWorkspaceController.NativeRequest("codex", "original-id")));
    }

    @Test void nativeTranscriptCannotEscapeRegisteredWorkingDirectory() throws Exception {
        Path other = Files.createDirectory(temp.resolve("other"));
        Path transcript = temp.resolve("vendor.jsonl"); Files.writeString(transcript, "original");
        var store = new ChatWorkspaceStore(temp.resolve("workspace.json"));
        var chat = store.referenceNativeChat(temp, "codex", "original-id", "codex", "Original");
        controller = new ChatWorkspaceController(store, new KompileAdapter(temp.resolve("conversations")),
                ai.kompile.cli.common.chat.sources.ChatSourceRegistry.of(java.util.List.of(nativeReader("codex", transcript, other))));
        assertThrows(ResponseStatusException.class, () -> controller.transcript(temp.toString(), chat.id()));
    }

    @Test void frameworkRouteSurvivesListingTranscriptTitleMergeAndRename() throws Exception {
        var project = controller.addProject(new ChatWorkspaceController.ProjectRequest(temp.toString()));
        var chat = controller.createChat(project.id(), new ChatWorkspaceController.ChatRequest("Z.ai", "opencode", "zai/glm-5"));
        assertEquals("opencode", controller.workspace().projects().get(0).chats().get(0).framework());
        var renamed = controller.renameChat(project.id(), chat.id(), new ChatWorkspaceController.ChatRequest("GLM chat"));
        assertEquals("opencode", renamed.framework()); assertEquals("zai/glm-5", renamed.model());
        var listed = controller.workspace().projects().get(0).chats().get(0);
        assertEquals("GLM chat", listed.name()); assertEquals("opencode", listed.framework()); assertEquals("zai/glm-5", listed.model());
        // A vendor switch the CLI recorded is listed and survives renaming; the launch selection is kept.
        new ChatWorkspaceStore(temp.resolve(".kompile/chat-workspace.json")).recordRoute(temp, chat.id(), "anthropic / claude-opus-5-5");
        assertEquals("anthropic / claude-opus-5-5", controller.workspace().projects().get(0).chats().get(0).route());
        var switched = controller.renameChat(project.id(), chat.id(), new ChatWorkspaceController.ChatRequest("Switched"));
        assertEquals("anthropic / claude-opus-5-5", switched.route()); assertEquals("opencode", switched.framework());
        assertThrows(ResponseStatusException.class, () -> controller.createChat(project.id(),
                new ChatWorkspaceController.ChatRequest("invalid", "../../claude", "model")));
    }
    @Test void projectAndChatCreationArePersisted() throws Exception {
        var first = controller.addProject(new ChatWorkspaceController.ProjectRequest(temp.toString()));
        Path other = Files.createDirectory(temp.resolve("other"));
        var second = controller.addProject(new ChatWorkspaceController.ProjectRequest(other.toString()));
        var a = controller.createChat(first.id(), new ChatWorkspaceController.ChatRequest("A"));
        var b = controller.createChat(second.id(), new ChatWorkspaceController.ChatRequest("B"));
        var reopened = new ChatWorkspaceController(new ChatWorkspaceStore(temp.resolve(".kompile/chat-workspace.json")),
                new KompileAdapter(temp.resolve("conversations"))).workspace();
        assertTrue(reopened.enabled());
        assertEquals(2, reopened.projects().size());
        assertEquals(a, reopened.projects().get(0).chats().get(0));
        assertEquals(b, reopened.projects().get(1).chats().get(0));
    }
    @Test void renamePersistsBeforeFirstTurnAndRejectsBlankOrForeignChats() throws Exception {
        var project = controller.addProject(new ChatWorkspaceController.ProjectRequest(temp.toString()));
        var chat = controller.createChat(project.id(), new ChatWorkspaceController.ChatRequest("Original"));
        String title = "Full title ".repeat(30) + "ending";
        var renamed = controller.renameChat(project.id(), chat.id(), new ChatWorkspaceController.ChatRequest(title));
        assertEquals(title, renamed.name());
        var reopened = new ChatWorkspaceController(new ChatWorkspaceStore(temp.resolve(".kompile/chat-workspace.json")),
                new KompileAdapter(temp.resolve("conversations")));
        assertEquals(title, reopened.workspace().projects().get(0).chats().get(0).name());
        assertThrows(ResponseStatusException.class, () -> controller.renameChat(project.id(), chat.id(),
                new ChatWorkspaceController.ChatRequest("  ")));
        var other = controller.addProject(new ChatWorkspaceController.ProjectRequest(Files.createDirectory(temp.resolve("other")).toString()));
        assertThrows(ResponseStatusException.class, () -> controller.renameChat(other.id(), chat.id(),
                new ChatWorkspaceController.ChatRequest("Wrong project")));
        assertEquals(title, new KompileAdapter(temp.resolve("conversations")).readTitle(chat.id()));
    }

    @Test void newProjectIsARegisteredLocalFolderThatCanStartChats() throws Exception {
        var project = controller.newProject(new ChatWorkspaceController.NewProjectRequest(temp.toString(), "new-project"));
        assertEquals(temp.resolve("new-project").toRealPath().toString(), project.workingDirectory());
        assertTrue(project.chats().isEmpty());
        var chat = controller.createChat(project.id(), new ChatWorkspaceController.ChatRequest("First"));
        assertEquals(chat, controller.workspace().projects().get(0).chats().get(0));
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> controller.newProject(
                new ChatWorkspaceController.NewProjectRequest(temp.toString(), "new-project"))).getStatusCode().value());
        for (String name : new String[] {"../outside", "a/b", ""}) {
            assertEquals(400, assertThrows(ResponseStatusException.class, () -> controller.newProject(
                    new ChatWorkspaceController.NewProjectRequest(temp.toString(), name))).getStatusCode().value());
        }
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> controller.newProject(null)).getStatusCode().value());
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> controller.newProject(
                new ChatWorkspaceController.NewProjectRequest("relative", "new"))).getStatusCode().value());
    }

    @Test void singleModeCannotExpandItsDirectoryBoundary() throws Exception {
        System.setProperty(WebChatContext.MODE, "single");
        assertFalse(controller.workspace().enabled());
        assertTrue(controller.workspace().projects().isEmpty());
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> controller.addProject(new ChatWorkspaceController.ProjectRequest(temp.toString()))).getStatusCode().value());
        assertEquals(409, assertThrows(ResponseStatusException.class,
                () -> controller.createChat("unknown", null)).getStatusCode().value());
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> controller.newProject(
                new ChatWorkspaceController.NewProjectRequest(temp.toString(), "new"))).getStatusCode().value());
        assertFalse(Files.exists(temp.resolve("new")));
    }
    @Test void existingNativeChatsAreListedAndReadWithoutImportPrefixes() throws Exception {
        controller.addProject(new ChatWorkspaceController.ProjectRequest(temp.toString()));
        Path conversations = Files.createDirectory(temp.resolve("conversations"));
        Files.writeString(conversations.resolve("existing-cli.txt"), "CWD: " + temp.toRealPath() + "\n> earlier question\n\n< earlier answer\n");
        Files.writeString(conversations.resolve("subagent-child.txt"), "CWD: " + temp.toRealPath() + "\n> private child\n");
        var registered = controller.addProject(new ChatWorkspaceController.ProjectRequest(temp.toString()));
        assertEquals("existing-cli", registered.chats().get(0).id());
        assertEquals("earlier question", registered.chats().get(0).name());
        assertEquals("existing-cli", controller.workspace().projects().get(0).chats().get(0).id());
        assertEquals(1, controller.workspace().projects().get(0).chats().size());
        var transcript = controller.transcript(temp.toString(), "existing-cli");
        assertEquals("existing-cli", transcript.sessionId());
        assertEquals(2, transcript.turns().size());
        assertEquals("earlier question", transcript.turns().get(0).content());
        assertEquals("earlier answer", transcript.turns().get(1).content());
        assertTrue(controller.transcript(temp.toString(), "new-uuid").turns().isEmpty());
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> controller.transcript(temp.toString(), "../escape")).getStatusCode().value());
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> controller.transcript(temp.toString(), "subagent-child")).getStatusCode().value());
        Path other = Files.createDirectory(temp.resolve("different"));
        controller.addProject(new ChatWorkspaceController.ProjectRequest(other.toString()));
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> controller.transcript(other.toString(), "existing-cli")).getStatusCode().value());
    }

    @Test void symlinkTranscriptDirectoriesBelongToTheirCanonicalProject() throws Exception {
        Path alias = Files.createSymbolicLink(temp.resolveSibling(temp.getFileName() + "-alias"), temp);
        try {
            controller.addProject(new ChatWorkspaceController.ProjectRequest(temp.toString()));
            Path conversations = Files.createDirectory(temp.resolve("conversations"));
            Files.writeString(conversations.resolve("aliased-cli.txt"), "CWD: " + alias + "\n> aliased question\n");
            Files.writeString(conversations.resolve("unavailable-cli.txt"), "CWD: " + temp.resolve("removed") + "\n> old question\n");
            var chats = controller.workspace().projects().get(0).chats();
            assertEquals(1, chats.size());
            assertEquals("aliased-cli", chats.get(0).id());
            assertEquals("aliased question", controller.transcript(temp.toString(), "aliased-cli").turns().get(0).content());
        } finally { Files.delete(alias); }
    }

    @Test void offlineProjectReportsAvailableFalseAndDoesNotReturn400ForNativeFolders() throws Exception {
        Path gone = Files.createDirectory(temp.resolve("ephemeral-project"));
        var store = new ChatWorkspaceStore(temp.resolve("workspace.json"));
        controller = new ChatWorkspaceController(store, new KompileAdapter(temp.resolve("conversations")),
                ai.kompile.cli.common.chat.sources.ChatSourceRegistry.of(java.util.List.of(
                        nativeReader("pi", temp.resolve("pi.jsonl"), gone))));
        var added = controller.addProject(new ChatWorkspaceController.ProjectRequest(gone.toString()));
        assertTrue(added.available());

        // Simulate a deleted /tmp project folder remaining in chat-workspace.json.
        Files.delete(gone);
        var listed = controller.workspace().projects();
        assertEquals(1, listed.size());
        assertFalse(listed.get(0).available());

        // Direct native-folder probe on a registered-but-offline project returns an inline error instead of 400.
        var folder = controller.projectNativeFolder(added.id(), "pi");
        assertEquals("pi", folder.source());
        assertTrue(folder.chats().isEmpty());
        assertNotNull(folder.error());

        // Unknown project IDs and unsupported sources still fail closed with 400.
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> controller.projectNativeFolder("nonexistent-id", "pi")).getStatusCode().value());
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> controller.projectNativeFolder(added.id(), "cursor")).getStatusCode().value());
    }

    @Test void unavailableProjectDoesNotBreakOtherChats() throws Exception {
        Path offline = Files.createDirectory(temp.resolve("offline"));
        var project = controller.addProject(new ChatWorkspaceController.ProjectRequest(offline.toString()));
        controller.createChat(project.id(), new ChatWorkspaceController.ChatRequest("Offline chat"));
        Files.delete(offline);
        controller.addProject(new ChatWorkspaceController.ProjectRequest(temp.toString()));
        assertEquals(2, controller.workspace().projects().size());
        assertEquals("Offline chat", controller.workspace().projects().get(0).chats().get(0).name());
    }

    @Test void legacyWorkspaceAliasAndActualTranscriptAreOneChat() throws Exception {
        var project = controller.addProject(new ChatWorkspaceController.ProjectRequest(temp.toString()));
        var chat = controller.createChat(project.id(), new ChatWorkspaceController.ChatRequest("Legacy chat"));
        String legacy = KompileAdapter.legacyBrowserSessionId(temp.toRealPath(), chat.id());
        Path conversations = Files.createDirectory(temp.resolve("conversations"));
        Files.writeString(conversations.resolve(legacy + ".txt"), "CWD: " + temp.toRealPath() + "\n> original\n\n< reply\n");
        var chats = controller.workspace().projects().get(0).chats();
        assertEquals(1, chats.size());
        assertEquals(legacy, chats.get(0).id());
        assertEquals("original", chats.get(0).name());
        Files.writeString(conversations.resolve(legacy + ".txt"), "[title] Renamed in resume\n", java.nio.file.StandardOpenOption.APPEND);
        assertEquals("Renamed in resume", controller.workspace().projects().get(0).chats().get(0).name());
        assertEquals(legacy, controller.transcript(temp.toString(), chat.id()).sessionId());
        assertEquals(legacy, controller.transcript(temp.toString(), legacy).sessionId());
    }

    @Test void invalidHostDirectoriesAndUnknownProjectsAreRejected() {
        for (String path : new String[] {"relative", temp.resolve("missing").toString(), ""}) {
            assertEquals(400, assertThrows(ResponseStatusException.class,
                    () -> controller.addProject(new ChatWorkspaceController.ProjectRequest(path))).getStatusCode().value());
        }
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> controller.createChat("unknown", null)).getStatusCode().value());
    }

    @Test void removeProjectDeletesOnlyWorkspaceIndexEntryAndNativeSourcesExcludeKompile() throws Exception {
        Path keep = Files.createDirectory(temp.resolve("keep"));
        Path drop = Files.createDirectory(temp.resolve("drop"));
        controller = new ChatWorkspaceController(
                new ChatWorkspaceStore(temp.resolve(".kompile/chat-workspace.json")),
                new KompileAdapter(temp.resolve("conversations")),
                ai.kompile.cli.common.chat.sources.ChatSourceRegistry.of(java.util.List.of(
                        nativeReader("kompile", temp.resolve("kompile.txt"), keep),
                        nativeReader("claude-code", temp.resolve("claude.jsonl"), keep),
                        nativeReader("codex", temp.resolve("codex.jsonl"), keep))));
        var kept = controller.addProject(new ChatWorkspaceController.ProjectRequest(keep.toString()));
        var dropped = controller.addProject(new ChatWorkspaceController.ProjectRequest(drop.toString()));
        assertEquals(java.util.List.of("claude-code", "codex"),
                controller.nativeSources().stream().map(ChatWorkspaceController.NativeSource::source).toList());
        controller.removeProject(dropped.id());
        assertEquals(java.util.List.of(kept.id()),
                controller.workspace().projects().stream().map(ChatWorkspaceController.WorkspaceProject::id).toList());
        assertTrue(Files.isDirectory(drop));
        assertEquals(404, assertThrows(ResponseStatusException.class,
                () -> controller.removeProject(dropped.id())).getStatusCode().value());
    }

    @Test void discoversCodeFoldersUnderCentralKompileDirectoryAndBrowsesHostDirectories() throws Exception {
        Path kompileHome = Files.createDirectories(temp.resolve("central-kompile"));
        Path repoA = Files.createDirectories(temp.resolve("repos/alpha"));
        Files.createDirectories(repoA.resolve(".git"));
        Path repoB = Files.createDirectories(temp.resolve("repos/beta"));
        Path projC = Files.createDirectories(kompileHome.resolve("projects/gamma"));
        Files.createDirectories(temp.resolve("repos/.hidden"));

        // 1. Indexed codebase in ~/.kompile/code-index/alpha/metadata.json
        Path idxA = Files.createDirectories(kompileHome.resolve("code-index/alpha"));
        Files.writeString(idxA.resolve("metadata.json"),
                "{\"projectId\":\"alpha\",\"rootPath\":\"" + repoA.toRealPath() + "\",\"indexedAt\":\"2026-12-05T01:00:00Z\"}");
        // Deleted indexed folder must be ignored silently.
        Path idxMissing = Files.createDirectories(kompileHome.resolve("code-index/deleted"));
        Files.writeString(idxMissing.resolve("metadata.json"),
                "{\"projectId\":\"deleted\",\"rootPath\":\"" + temp.resolve("does-not-exist") + "\"}");

        // 2. Conversation transcript referencing repoB
        Path conversations = Files.createDirectories(temp.resolve("conversations"));
        Files.writeString(conversations.resolve("conv-beta.txt"),
                "CWD: " + repoB.toRealPath() + "\n> hello beta\n\n< hi\n");

        controller = new ChatWorkspaceController(
                new ChatWorkspaceStore(temp.resolve(".kompile/chat-workspace.json")),
                new KompileAdapter(conversations),
                ai.kompile.cli.common.chat.sources.ChatSourceRegistry.of(java.util.List.of()),
                kompileHome);
        controller.addProject(new ChatWorkspaceController.ProjectRequest(repoA.toString()));

        var view = controller.workspace();
        assertTrue(view.enabled());
        var discovered = view.discoveredProjects();
        assertEquals(3, discovered.size());
        var byPath = discovered.stream().collect(java.util.stream.Collectors.toMap(
                ChatWorkspaceController.DiscoveredProject::workingDirectory, p -> p));
        assertTrue(byPath.get(repoA.toRealPath().toString()).registered());
        assertEquals("code-index", byPath.get(repoA.toRealPath().toString()).source());
        assertFalse(byPath.get(repoB.toRealPath().toString()).registered());
        assertEquals("conversations", byPath.get(repoB.toRealPath().toString()).source());
        assertFalse(byPath.get(projC.toRealPath().toString()).registered());
        assertEquals("projects", byPath.get(projC.toRealPath().toString()).source());
        assertEquals(discovered, controller.discoveredProjects());

        // Host directory browsing lists visible subdirectories and detects git repos.
        var browsed = controller.browse(temp.resolve("repos").toString());
        assertEquals(temp.resolve("repos").toRealPath().toString(), browsed.path());
        assertEquals(temp.toRealPath().toString(), browsed.parent());
        assertEquals(java.util.List.of("alpha", "beta"),
                browsed.directories().stream().map(ChatWorkspaceController.BrowseEntry::name).toList());
        assertTrue(browsed.directories().get(0).gitRepo());
        assertFalse(browsed.directories().get(1).gitRepo());
        assertFalse(browsed.roots().isEmpty());
        assertNotNull(browsed.home());

        // includeHidden=true reveals dot-directories (useful for .codex / .gemini / .kompile browsing).
        var browsedHidden = controller.browse(temp.resolve("repos").toString(), true);
        assertTrue(browsedHidden.directories().stream().anyMatch(e -> ".hidden".equals(e.name())));

        // Creating a new project folder returns an immediately available WorkspaceProject.
        var createdProject = controller.newProject(new ChatWorkspaceController.NewProjectRequest(
                temp.resolve("repos").toString(), "gamma"));
        assertTrue(createdProject.available());
        assertEquals("gamma", createdProject.name());
        assertEquals(temp.resolve("repos").resolve("gamma").toRealPath().toString(), createdProject.workingDirectory());

        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> controller.browse("relative/path")).getStatusCode().value());
    }

    @Test void transcriptSupportsTailPaginationAndCursorBackPaging() throws Exception {
        controller.addProject(new ChatWorkspaceController.ProjectRequest(temp.toString()));
        Path conversations = Files.createDirectory(temp.resolve("conversations"));
        StringBuilder sb = new StringBuilder();
        sb.append("CWD: ").append(temp.toRealPath()).append("\n\n");
        for (int i = 0; i < 10; i++) {
            sb.append(i % 2 == 0 ? "> " : "< ").append("turn-").append(i).append("\n\n");
        }
        Files.writeString(conversations.resolve("large-chat.txt"), sb.toString());

        // Default omitted pagination returns the full transcript for backwards compatibility.
        var full = controller.transcript(temp.toString(), "large-chat");
        assertEquals(10, full.turns().size());
        assertEquals(10, full.totalTurns());
        assertEquals(0, full.startIndex());
        assertFalse(full.hasMore());

        // Tail page returns the latest `limit` turns and reports startIndex/hasMore.
        var tail = controller.transcript(temp.toString(), "large-chat", 3, null);
        assertEquals(java.util.List.of("turn-7", "turn-8", "turn-9"),
                tail.turns().stream().map(ai.kompile.cli.common.chat.sources.ChatTurn::content).toList());
        assertEquals(10, tail.totalTurns());
        assertEquals(7, tail.startIndex());
        assertTrue(tail.hasMore());

        // Next older page before=7 returns turns [4, 5, 6].
        var older = controller.transcript(temp.toString(), "large-chat", 3, tail.startIndex());
        assertEquals(java.util.List.of("turn-4", "turn-5", "turn-6"),
                older.turns().stream().map(ai.kompile.cli.common.chat.sources.ChatTurn::content).toList());
        assertEquals(10, older.totalTurns());
        assertEquals(4, older.startIndex());
        assertTrue(older.hasMore());

        // Final older page clamps to 0 and reports hasMore=false.
        var first = controller.transcript(temp.toString(), "large-chat", 5, older.startIndex());
        assertEquals(java.util.List.of("turn-0", "turn-1", "turn-2", "turn-3"),
                first.turns().stream().map(ai.kompile.cli.common.chat.sources.ChatTurn::content).toList());
        assertEquals(10, first.totalTurns());
        assertEquals(0, first.startIndex());
        assertFalse(first.hasMore());

        // Invalid pagination arguments fail closed with 400.
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> controller.transcript(temp.toString(), "large-chat", 0, null)).getStatusCode().value());
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> controller.transcript(temp.toString(), "large-chat", 3, -1)).getStatusCode().value());
    }

    @Test void projectNativeFolderCachesPopulatesResolvedPathAndInvalidates() throws Exception {
        Path root = Files.createDirectory(temp.resolve("cached-project"));
        AtomicInteger scans = new AtomicInteger();
        ChatSourceAdapter adapter = new ChatSourceAdapter() {
            @Override public String id() { return "codex"; }
            @Override public String displayName() { return "Codex"; }
            @Override public SourceInfo discover() {
                return SourceInfo.available("codex", "Codex", temp.resolve(".codex").toString(), 1);
            }
            @Override public List<ChatSessionSummary> list() { return List.of(); }
            @Override public List<ChatSessionSummary> list(Path dir) {
                scans.incrementAndGet();
                return List.of(new ChatSessionSummary("s1", "codex", "First", "codex", 1, 100L, dir.toString()));
            }
            @Override public Optional<Path> resolveWorkingDirectory(String id) { return Optional.of(root); }
            @Override public List<ChatTurn> readTurns(String id) { return List.of(); }
        };
        controller = new ChatWorkspaceController(
                new ChatWorkspaceStore(temp.resolve(".kompile/chat-workspace.json")),
                new KompileAdapter(temp.resolve("conversations")),
                ChatSourceRegistry.of(List.of(adapter)));
        var project = controller.addProject(new ChatWorkspaceController.ProjectRequest(root.toString()));

        var first = controller.projectNativeFolder(project.id(), "codex", false);
        assertEquals(1, first.chats().size());
        assertEquals(1, scans.get());

        // Second call hits the 20s TTL cache
        var cached = controller.projectNativeFolder(project.id(), "codex", false);
        assertEquals(1, cached.chats().size());
        assertEquals(1, scans.get());

        // refresh=true bypasses cache
        controller.projectNativeFolder(project.id(), "codex", true);
        assertEquals(2, scans.get());

        // invalidateNativeFolderCache() forces a fresh scan on next non-refresh read
        controller.invalidateNativeFolderCache();
        controller.projectNativeFolder(project.id(), "codex", false);
        assertEquals(3, scans.get());
    }

    @Test void openNativeUsesFallbackWorkingDirectoryAndProjectIdForSessionsWithoutEmbeddedCwd() throws Exception {
        Path root = Files.createDirectory(temp.resolve("agy-desktop-project"));
        Path unregistered = Files.createDirectory(temp.resolve("unregistered-dir"));
        ChatSourceAdapter agyDesktop = new ChatSourceAdapter() {
            @Override public String id() { return "agy"; }
            @Override public String displayName() { return "Antigravity"; }
            @Override public SourceInfo discover() {
                return SourceInfo.available("agy", "Antigravity", temp.resolve(".gemini/antigravity").toString(), 1);
            }
            @Override public List<ChatSessionSummary> list() {
                return List.of(new ChatSessionSummary("pb-session-1", "agy", "(antigravity desktop) pb-session", "agy", 0, 100L, null));
            }
            @Override public Optional<Path> resolveWorkingDirectory(String id) {
                return Optional.empty();
            }
            @Override public List<ChatTurn> readTurns(String id) throws IOException {
                return List.of();
            }
        };
        controller = new ChatWorkspaceController(
                new ChatWorkspaceStore(temp.resolve(".kompile/chat-workspace.json")),
                new KompileAdapter(temp.resolve("conversations")),
                ChatSourceRegistry.of(List.of(agyDesktop)));
        var project = controller.addProject(new ChatWorkspaceController.ProjectRequest(root.toString()));

        // Without fallback workingDirectory or projectId, an unattributed .pb session still fails closed with 400.
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> controller.openNative(new ChatWorkspaceController.NativeRequest("agy", "pb-session-1"))).getStatusCode().value());

        // With projectId fallback, opening attaches cleanly to the registered project.
        var openedByProject = controller.openNative(
                new ChatWorkspaceController.NativeRequest("agy", "pb-session-1", null, project.id()));
        assertEquals(project.id(), openedByProject.project().id());
        assertEquals("agy", openedByProject.chat().nativeSource());
        assertEquals("pb-session-1", openedByProject.chat().nativeSessionId());

        // With registered workingDirectory fallback, opening also succeeds.
        var openedByDir = controller.openNative(
                new ChatWorkspaceController.NativeRequest("agy", "pb-session-1", root.toString(), null));
        assertEquals(project.id(), openedByDir.project().id());

        // Unregistered workingDirectory is rejected with 400 (cannot escape workspace boundary).
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> controller.openNative(new ChatWorkspaceController.NativeRequest(
                        "agy", "pb-session-1", unregistered.toString(), null))).getStatusCode().value());

        // Reading transcript & polling status for a Desktop session without embedded workspace URI also succeeds.
        assertTrue(controller.transcript(root.toString(), openedByProject.chat().id()).turns().isEmpty());
        var status = controller.transcriptStatus(root.toString(), openedByProject.chat().id());
        assertEquals(openedByProject.chat().id(), status.sessionId());
        assertEquals("agy", status.source());
    }

    @Test void transcriptStatusDetectsLiveUpdatesForKompileCliAndExternalVendorChats() throws Exception {
        Path root = Files.createDirectory(temp.resolve("live-poll-project"));
        Path conversations = Files.createDirectories(temp.resolve("conversations"));
        Path vendorFile = temp.resolve("codex-rollout.jsonl");
        Files.writeString(vendorFile, "turn 1");

        ChatSourceAdapter liveVendor = new ChatSourceAdapter() {
            @Override public String id() { return "codex"; }
            @Override public String displayName() { return "Codex"; }
            @Override public SourceInfo discover() {
                return SourceInfo.available("codex", "Codex", temp.toString(), 1);
            }
            @Override public List<ChatSessionSummary> list() {
                return List.of(new ChatSessionSummary("codex-live-1", "codex", "Live Codex", "codex", 1, 100L, root.toString()));
            }
            @Override public Optional<Path> resolveWorkingDirectory(String id) { return Optional.of(root); }
            @Override public List<ChatTurn> readTurns(String id) throws IOException {
                return List.of(new ChatTurn("assistant", Files.readString(vendorFile)));
            }
            @Override public Optional<SessionFingerprint> sessionFingerprint(String id) throws IOException {
                long mtime = Files.getLastModifiedTime(vendorFile).toMillis();
                return Optional.of(new SessionFingerprint(mtime + ":" + Files.size(vendorFile), mtime));
            }
        };

        controller = new ChatWorkspaceController(
                new ChatWorkspaceStore(temp.resolve(".kompile/chat-workspace.json")),
                new KompileAdapter(conversations),
                ChatSourceRegistry.of(List.of(liveVendor)));
        var project = controller.addProject(new ChatWorkspaceController.ProjectRequest(root.toString()));

        // 1. Kompile CLI chat: fingerprint advances when transcript grows. An idle owner.pid with
        // no turn or background process running stays idle (surfaced only via recentSessionMillis);
        // starting a live turn marks it active ("CLI responding").
        var cliChat = controller.createChat(project.id(), new ChatWorkspaceController.ChatRequest("Monitored CLI"));
        Path cliTranscript = conversations.resolve(cliChat.id() + ".txt");
        Files.writeString(cliTranscript, "CWD: " + root.toRealPath() + "\n> hello\n");
        var beforeCli = controller.transcriptStatus(root.toString(), cliChat.id());
        assertEquals("kompile", beforeCli.source());

        // Write a live owner.pid marker for our current JVM process with no active turn yet.
        Path markerDir = Files.createDirectories(conversations.resolve(cliChat.id()));
        Files.writeString(markerDir.resolve("owner.pid"), Long.toString(ProcessHandle.current().pid()));
        Files.writeString(cliTranscript, "CWD: " + root.toRealPath() + "\n> hello\n\n< streaming from terminal CLI\n");

        var idleCli = controller.transcriptStatus(root.toString(), cliChat.id());
        assertNotEquals(beforeCli.fingerprint(), idleCli.fingerprint());
        assertFalse(idleCli.externallyActive(), "Idle CLI prompt with no running turn/process must not be marked active");
        assertNull(idleCli.activeReason());
        var idleView = controller.workspace();
        assertFalse(idleView.activeCliSessions().contains(cliChat.id()));
        assertTrue(idleView.recentSessionMillis().containsKey(cliChat.id()),
                "Recently modified idle chat should be surfaced via recentSessionMillis");

        // Once a live turn starts, the CLI chat becomes active.
        ai.kompile.cli.common.chat.sources.CliLiveEventLog.turnStart(conversations, cliChat.id(), "run checks");
        var afterCli = controller.transcriptStatus(root.toString(), cliChat.id());
        assertTrue(afterCli.externallyActive());
        assertEquals("CLI responding", afterCli.activeReason());
        assertTrue(controller.workspace().activeCliSessions().contains(cliChat.id()));

        // 2. External vendor chat: fingerprint advances when vendor transcript file grows,
        // and file mtime alone does not mark it active without a live process/turn.
        var openedVendor = controller.openNative(
                new ChatWorkspaceController.NativeRequest("codex", "codex-live-1", root.toString(), project.id()));
        var beforeVendor = controller.transcriptStatus(root.toString(), openedVendor.chat().id());
        assertEquals("codex", beforeVendor.source());
        assertFalse(beforeVendor.externallyActive());
        assertNull(beforeVendor.activeReason());

        Files.writeString(vendorFile, "turn 1\nturn 2 appended externally");
        var afterVendor = controller.transcriptStatus(root.toString(), openedVendor.chat().id());
        assertNotEquals(beforeVendor.fingerprint(), afterVendor.fingerprint());
    }

    @Test void liveCliEventLogStreamsThinkingAndToolCardsIntoRichTranscriptAndSse() throws Exception {
        Path root = Files.createDirectory(temp.resolve("cli-live-pair"));
        Path conversations = Files.createDirectories(temp.resolve("conversations"));
        controller = new ChatWorkspaceController(
                new ChatWorkspaceStore(temp.resolve(".kompile/chat-workspace.json")),
                new KompileAdapter(conversations),
                ChatSourceRegistry.of(List.of()));
        var project = controller.addProject(new ChatWorkspaceController.ProjectRequest(root.toString()));
        var cliChat = controller.createChat(project.id(), new ChatWorkspaceController.ChatRequest("Paired CLI"));
        Path cliTranscript = conversations.resolve(cliChat.id() + ".txt");
        Files.writeString(cliTranscript, "CWD: " + root.toRealPath() + "\n> First question\n\n< First answer\n");

        // Simulate an active terminal CLI turn streaming thinking + running tool + partial text.
        CliLiveEventLog.turnStart(conversations, cliChat.id(), "Inspect build");
        CliLiveEventLog.thinking(conversations, cliChat.id(), "Checking pom dependencies");
        CliLiveEventLog.toolStart(conversations, cliChat.id(), "call-42", "read", "{\"file_path\":\"pom.xml\"}");

        var status = controller.transcriptStatus(root.toString(), cliChat.id());
        assertTrue(status.externallyActive());
        assertEquals("CLI responding", status.activeReason());

        var rich = controller.richTranscript(root.toString(), cliChat.id());
        assertTrue(rich.externallyActive());
        assertEquals("CLI responding", rich.activeReason());
        assertEquals(4, rich.turns().size());
        assertEquals("Inspect build", rich.turns().get(2).content());
        var liveAssistant = rich.turns().get(3);
        assertEquals("assistant", liveAssistant.role());
        assertEquals("Checking pom dependencies", liveAssistant.thinking());
        assertTrue(liveAssistant.streaming());
        assertEquals(1, liveAssistant.toolUses().size());
        assertEquals("started", liveAssistant.toolUses().get(0).status());
        assertEquals("read", liveAssistant.toolUses().get(0).toolName());

        // Complete the tool and stream partial answer text.
        CliLiveEventLog.toolEnd(conversations, cliChat.id(), "call-42", "read", "{\"file_path\":\"pom.xml\"}",
                true, "<project/>", null);
        CliLiveEventLog.chunk(conversations, cliChat.id(), "Build looks healthy.");

        var updated = controller.richTranscript(root.toString(), cliChat.id());
        var updatedAssistant = updated.turns().get(3);
        assertEquals("Build looks healthy.", updatedAssistant.content());
        assertEquals("completed", updatedAssistant.toolUses().get(0).status());
        assertEquals(Boolean.TRUE, updatedAssistant.toolUses().get(0).ok());
        assertEquals("<project/>", updatedAssistant.toolUses().get(0).detail().preview());

        // Opening the live SSE endpoint validates and returns an emitter cleanly.
        var emitter = controller.liveTranscript(root.toString(), cliChat.id(), 50);
        assertNotNull(emitter);
        emitter.complete();

        CliLiveEventLog.turnEnd(conversations, cliChat.id());
        controller.shutdownLiveStreamExecutor();
    }

    @Test void kompileChatRichTranscriptRetainsPersistedThinkingAcrossMultipleTurns() throws Exception {
        Path root = Files.createDirectory(temp.resolve("local-thinking-project"));
        Path conversations = Files.createDirectories(temp.resolve("conversations-local-thinking"));
        controller = new ChatWorkspaceController(
                new ChatWorkspaceStore(temp.resolve(".kompile/chat-workspace-local-thinking.json")),
                new KompileAdapter(conversations),
                ChatSourceRegistry.of(List.of()));
        var project = controller.addProject(new ChatWorkspaceController.ProjectRequest(root.toString()));
        var created = controller.createChat(project.id(), new ChatWorkspaceController.ChatRequest("Local thinking"));

        Path transcript = conversations.resolve(created.id() + ".txt");
        try (var writer = new java.io.PrintWriter(Files.newBufferedWriter(transcript, java.nio.charset.StandardCharsets.UTF_8))) {
            writer.println("CWD: " + root.toRealPath());
            writer.println();
            KompileTranscriptFormat.writeTurn(writer, "user", "First local question");
            writer.println("[agent:coder]");
            KompileTranscriptFormat.writeTurn(writer, "assistant", "First local answer",
                    "Reasoning for turn 1", java.time.Instant.parse("2026-12-20T12:00:00Z"));
            KompileTranscriptFormat.writeTurn(writer, "user", "Second local question");
            writer.println("[agent:coder]");
            KompileTranscriptFormat.writeTurn(writer, "assistant", "Second local answer",
                    "Reasoning for turn 2", java.time.Instant.parse("2026-12-20T12:01:00Z"));
        }

        var rich = controller.richTranscript(root.toString(), created.id(), 50, null);
        assertEquals(4, rich.turns().size());
        assertEquals("First local answer", rich.turns().get(1).content());
        assertEquals("Reasoning for turn 1", rich.turns().get(1).thinking());
        assertEquals("Second local answer", rich.turns().get(3).content());
        assertEquals("Reasoning for turn 2", rich.turns().get(3).thinking());
    }

    @Test void nativeVendorChatsSurfaceThinkingAndConversationMetadataOnOpenAndRichPoll() throws Exception {
        Path root = Files.createDirectory(temp.resolve("vendor-meta-project"));
        Path conversations = Files.createDirectories(temp.resolve("conversations-meta"));

        ChatSourceAdapter fakeClaude = new ChatSourceAdapter() {
            @Override public String id() { return "claude-code"; }
            @Override public String displayName() { return "Claude Code"; }
            @Override public SourceInfo discover() { return SourceInfo.available(id(), displayName(), root.toString(), 1); }
            @Override public List<ChatSessionSummary> list() {
                return List.of(new ChatSessionSummary(
                        "claude-meta-1", id(), "Fix CUDA kernel", id(), 4,
                        System.currentTimeMillis(), root.toString(),
                        "claude-opus-4-6", "anthropic", "high"));
            }
            @Override public List<ChatTurn> readTurns(String sessionId) {
                return List.of(new ChatTurn("user", "Inspect kernel"), new ChatTurn("assistant", "Found issue."));
            }
            @Override public Optional<Path> resolveWorkingDirectory(String sessionId) {
                return Optional.of(root);
            }
            @Override public Optional<SessionMetadata> readMetadata(String sessionId) {
                return Optional.of(new SessionMetadata("claude-opus-4-6", "anthropic", "high", "main"));
            }
            @Override public List<RichTurn> readRichTurns(String sessionId) {
                return List.of(
                        new RichTurn("user", "Inspect kernel", null, List.of(), null, false),
                        new RichTurn("assistant", "Found issue.", "Tracing launch config and shared memory.",
                                List.of(ToolCallView.completed("tc-1", "read", "kernel.cu", true, 0, "ok", null)),
                                null, true));
            }
        };

        controller = new ChatWorkspaceController(
                new ChatWorkspaceStore(temp.resolve(".kompile/chat-workspace-meta.json")),
                new KompileAdapter(conversations),
                ChatSourceRegistry.of(List.of(fakeClaude)));
        var project = controller.addProject(new ChatWorkspaceController.ProjectRequest(root.toString()));

        // 1. Listing vendor folder exposes model/provider/thinkingLevel on ChatSessionSummary.
        var folder = controller.projectNativeFolder(project.id(), "claude-code", true);
        assertEquals(1, folder.chats().size());
        assertEquals("claude-opus-4-6", folder.chats().get(0).model());
        assertEquals("anthropic", folder.chats().get(0).provider());
        assertEquals("high", folder.chats().get(0).thinkingLevel());

        // 2. Opening the vendor chat hydrates its display route from vendor metadata.
        var opened = controller.openNative(
                new ChatWorkspaceController.NativeRequest("claude-code", "claude-meta-1", root.toString(), project.id()));
        assertEquals("Claude Code · claude-opus-4-6 · high", opened.chat().route());

        // 3. Polling richTranscript preserves both thinking blocks and structured ChatMetadata.
        var rich = controller.richTranscript(root.toString(), opened.chat().id());
        assertNotNull(rich.metadata());
        assertEquals("claude-code", rich.metadata().source());
        assertEquals("Claude Code", rich.metadata().sourceDisplayName());
        assertEquals("anthropic", rich.metadata().provider());
        assertEquals("claude-opus-4-6", rich.metadata().model());
        assertEquals("high", rich.metadata().thinkingLevel());
        assertEquals("main", rich.metadata().gitBranch());
        assertEquals(2, rich.turns().size());
        assertEquals("Tracing launch config and shared memory.", rich.turns().get(1).thinking());
        assertTrue(rich.turns().get(1).streaming());
    }

    @Test void nativeVendorTranscriptStatusAndRichTranscriptContinuePollingAfterCarryOver() throws Exception {
        Path root = Files.createDirectory(temp.resolve("vendor-carryover-poll"));
        Path conversations = Files.createDirectories(temp.resolve("conversations-carryover"));
        Path vendorFile = Files.writeString(temp.resolve("claude-live.jsonl"), "turn-1");
        AtomicBoolean appendedExternally = new AtomicBoolean(false);

        ChatSourceAdapter fakeClaude = new ChatSourceAdapter() {
            @Override public String id() { return "claude-code"; }
            @Override public String displayName() { return "Claude Code"; }
            @Override public SourceInfo discover() { return SourceInfo.available(id(), displayName(), root.toString(), 1); }
            @Override public List<ChatSessionSummary> list() {
                return List.of(new ChatSessionSummary(
                        "claude-co-1", id(), "Bilateral session", id(), 2,
                        System.currentTimeMillis(), root.toString()));
            }
            @Override public List<ChatTurn> readTurns(String sessionId) {
                if (appendedExternally.get()) {
                    return List.of(
                            new ChatTurn("user", "Initial prompt"),
                            new ChatTurn("assistant", "Initial answer"),
                            new ChatTurn("user", "External follow-up"),
                            new ChatTurn("assistant", "External reply"));
                }
                return List.of(
                        new ChatTurn("user", "Initial prompt"),
                        new ChatTurn("assistant", "Initial answer"));
            }
            @Override public Optional<Path> resolveWorkingDirectory(String sessionId) {
                return Optional.of(root);
            }
            @Override public Optional<SessionLiveState> sessionLiveState(String sessionId) throws IOException {
                long mtime = Files.getLastModifiedTime(vendorFile).toMillis();
                long size = Files.size(vendorFile);
                return Optional.of(new SessionLiveState("v:" + size + ":" + mtime, mtime, true, "Updating in Claude Code"));
            }
        };

        controller = new ChatWorkspaceController(
                new ChatWorkspaceStore(temp.resolve(".kompile/chat-workspace-carryover.json")),
                new KompileAdapter(conversations),
                ChatSourceRegistry.of(List.of(fakeClaude)));
        var project = controller.addProject(new ChatWorkspaceController.ProjectRequest(root.toString()));
        var opened = controller.openNative(
                new ChatWorkspaceController.NativeRequest("claude-code", "claude-co-1", root.toString(), project.id()));

        // Simulate a carried-over Kompile transcript (created after a bilateral turn).
        Path kompileTranscript = conversations.resolve(opened.chat().id() + ".txt");
        Files.writeString(kompileTranscript,
                "CWD: " + root.toRealPath() + "\n"
                + "[system] " + KompileTranscriptFormat.carriedOverEvent("claude-code", "claude-co-1") + "\n\n"
                + "> Initial prompt\n\n"
                + "< Initial answer\n");

        var before = controller.transcriptStatus(root.toString(), opened.chat().id());
        assertEquals("claude-code", before.source());
        assertTrue(before.externallyActive());
        assertEquals("Updating in Claude Code", before.activeReason());

        // Simulate an external turn written in Claude Code after carry-over.
        appendedExternally.set(true);
        Files.writeString(vendorFile, "turn-1\nturn-2-external-update");

        var after = controller.transcriptStatus(root.toString(), opened.chat().id());
        assertEquals("claude-code", after.source());
        assertNotEquals(before.fingerprint(), after.fingerprint());
        assertTrue(after.externallyActive());

        var rich = controller.richTranscript(root.toString(), opened.chat().id());
        assertEquals(4, rich.turns().size(), "Should return live external turns without duplicating carried-over turns");
        assertEquals("External reply", rich.turns().get(3).content());
    }

    @Test void peerChatFederationListsPeersBrowsesRichTranscriptAndResumesWithProjectAutoMatch() throws Exception {
        Path projAlpha = Files.createDirectory(temp.resolve("alpha-repo"));
        Path projBeta = Files.createDirectory(temp.resolve("beta-repo"));
        controller.addProject(new ChatWorkspaceController.ProjectRequest(projAlpha.toString()));
        var betaProject = controller.addProject(new ChatWorkspaceController.ProjectRequest(projBeta.toString()));

        var sourcesSvc = org.mockito.Mockito.mock(ai.kompile.app.services.agent.HarnessSourcesWebService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "sourcesWebService", sourcesSvc);
        var mapper = ai.kompile.cli.common.util.JsonUtils.standardMapper();

        // 1. peer-sources returns paired TLS peers + inbound-only status.
        var peersPayload = mapper.createObjectNode().put("ok", true);
        var peersArr = peersPayload.putArray("peers");
        peersArr.addObject()
                .put("name", "spark")
                .put("address", "tls://10.0.0.5:7337")
                .put("remoteHostname", "dgx-spark")
                .put("validSyncPeer", true)
                .put("reciprocal", true)
                .put("remoteAllowChats", true);
        peersArr.addObject()
                .put("name", "laptop")
                .put("address", "")
                .put("inboundOnly", true);
        org.mockito.Mockito.when(sourcesSvc.listPeers()).thenReturn(peersPayload);

        var sources = controller.peerSources();
        assertEquals(2, sources.size());
        assertEquals("spark", sources.get(0).name());
        assertTrue(sources.get(0).allowChats());
        assertTrue(sources.get(0).reciprocal());
        assertEquals("laptop", sources.get(1).name());
        assertTrue(sources.get(1).inboundOnly());
        assertFalse(sources.get(1).allowChats());

        // 2. peer-folders/{peer} lists remote chats cleanly.
        var chatsPayload = mapper.createObjectNode().put("ok", true).put("peer", "spark").put("available", true);
        chatsPayload.putArray("chats").addObject()
                .put("peer", "spark")
                .put("sessionId", "remote-sess-1")
                .put("source", "kompile")
                .put("sourceDisplayName", "Kompile")
                .put("title", "Optimize Triton matmul")
                .put("messageCount", 6)
                .put("lastModifiedMillis", 1_700_000_000_000L)
                .put("workingDirectory", "/home/remote/beta-repo")
                .put("projectName", "beta-repo")
                .put("model", "qwen3.8-27b")
                .put("liveActive", true)
                .put("activeReason", "Active on peer");
        org.mockito.Mockito.when(sourcesSvc.peerChats("spark", null, null, true, 50, false))
                .thenReturn(chatsPayload);

        var folder = controller.peerFolder("spark", false, null, null, true, null);
        assertTrue(folder.available());
        assertNull(folder.error());
        assertEquals(1, folder.chats().size());
        assertEquals("Optimize Triton matmul", folder.chats().get(0).title());
        assertEquals("beta-repo", folder.chats().get(0).projectName());
        assertTrue(folder.chats().get(0).liveActive());

        // 3. peer-transcript parses rich turns (thinking + tool call cards + metadata + pagination).
        var readPayload = mapper.createObjectNode()
                .put("ok", true).put("peer", "spark").put("source", "kompile")
                .put("sourceDisplayName", "Kompile").put("sessionId", "remote-sess-1")
                .put("title", "Optimize Triton matmul").put("workingDirectory", "/home/remote/beta-repo")
                .put("projectName", "beta-repo").put("totalTurns", 4).put("startIndex", 2)
                .put("hasMore", true).put("nextBefore", 2).put("externallyActive", false);
        readPayload.putObject("metadata").put("source", "kompile").put("sourceDisplayName", "Kompile")
                .put("provider", "kompile-local").put("model", "qwen3.8-27b");
        var turnsArr = readPayload.putArray("turns");
        turnsArr.addObject().put("role", "user").put("content", "Profile kernel").putArray("toolUses");
        var aTurn = turnsArr.addObject().put("role", "assistant").put("content", "Found warp stall.")
                .put("thinking", "Inspecting SM occupancy");
        var tc = aTurn.putArray("toolUses").addObject()
                .put("callId", "c1").put("tool", "read").put("toolName", "read")
                .put("input", "matmul.cu").put("status", "completed").put("ok", true);
        tc.putObject("detail").put("displayName", "read").put("preview", "ok");
        org.mockito.Mockito.when(sourcesSvc.peerChatRead("spark", "remote-sess-1", "kompile", 100, null))
                .thenReturn(readPayload);

        var transcript = controller.peerTranscript("spark", "remote-sess-1", "kompile", null, null);
        assertEquals("spark", transcript.peer());
        assertEquals("Optimize Triton matmul", transcript.title());
        assertEquals(2, transcript.turns().size());
        assertEquals("Inspecting SM occupancy", transcript.turns().get(1).thinking());
        assertEquals("read", transcript.turns().get(1).toolUses().get(0).tool());
        assertEquals(Integer.valueOf(2), transcript.nextBefore());
        assertEquals("qwen3.8-27b", transcript.metadata().model());

        // 4. peer/resume auto-matches local "beta-repo" project from remoteWorkingDirectory!
        var resumePayload = mapper.createObjectNode()
                .put("ok", true).put("peer", "spark").put("remoteSessionId", "remote-sess-1")
                .put("source", "kompile").put("reused", false).put("turnsImported", 4)
                .put("remoteWorkingDirectory", "/home/remote/beta-repo");
        resumePayload.putObject("project")
                .put("id", betaProject.id()).put("name", betaProject.name())
                .put("workingDirectory", betaProject.workingDirectory());
        resumePayload.putObject("chat")
                .put("id", "local-resumed-1").put("name", "Optimize Triton matmul")
                .put("framework", "standard").put("route", "peer:spark");
        org.mockito.Mockito.when(sourcesSvc.peerChatResume(
                "spark", "remote-sess-1", "kompile", projBeta.toRealPath().toString(), false))
                .thenReturn(resumePayload);

        var resumed = controller.resumePeerChat(new ChatWorkspaceController.PeerResumeRequest(
                "spark", "remote-sess-1", "kompile", null, null, "/home/remote/beta-repo", false));
        assertEquals(betaProject.id(), resumed.project().id());
        assertEquals("local-resumed-1", resumed.chat().id());
        assertEquals("peer:spark", resumed.chat().route());
        assertEquals(4, resumed.turnsImported());
        assertFalse(resumed.reused());
    }

    @Test void workspaceSortsActiveCliAndRunningProcessChatsToTopAndSyncsProcessStatus() throws Exception {
        Path root = Files.createDirectories(temp.resolve("active-sort-project"));
        Path homeDir = Files.createDirectories(temp.resolve("kompile-home-sort"));
        Path conversations = Files.createDirectories(homeDir.resolve("conversations"));
        controller = new ChatWorkspaceController(
                new ChatWorkspaceStore(homeDir.resolve("chat-workspace.json")),
                new KompileAdapter(conversations),
                ChatSourceRegistry.of(List.of()),
                homeDir);
        var project = controller.addProject(new ChatWorkspaceController.ProjectRequest(root.toString()));

        // Create 3 chats in order: old-proc, old-cli, newest-idle
        var procChat = controller.createChat(project.id(), new ChatWorkspaceController.ChatRequest("Running Build"));
        var cliChat = controller.createChat(project.id(), new ChatWorkspaceController.ChatRequest("Live CLI"));
        var newestIdle = controller.createChat(project.id(), new ChatWorkspaceController.ChatRequest("Newest Idle"));

        long now = System.currentTimeMillis();
        Path procFile = conversations.resolve(procChat.id() + ".txt");
        Path cliFile = conversations.resolve(cliChat.id() + ".txt");
        Path idleFile = conversations.resolve(newestIdle.id() + ".txt");
        Files.writeString(procFile, "CWD: " + root.toRealPath() + "\n> run build\n\n< launched\n");
        Files.writeString(cliFile, "CWD: " + root.toRealPath() + "\n> check\n\n< working\n");
        Files.writeString(idleFile, "CWD: " + root.toRealPath() + "\n> hi\n\n< bye\n");
        // Make newestIdle have the freshest mtime, while procChat is oldest on disk.
        Files.setLastModifiedTime(procFile, java.nio.file.attribute.FileTime.fromMillis(now - 600_000L));
        Files.setLastModifiedTime(cliFile, java.nio.file.attribute.FileTime.fromMillis(now - 300_000L));
        Files.setLastModifiedTime(idleFile, java.nio.file.attribute.FileTime.fromMillis(now - 60_000L));

        // Mark cliChat active via live responding CLI turn and procChat active via a running background process
        long alivePid = ProcessHandle.current().pid();
        Files.createDirectories(conversations.resolve(cliChat.id()));
        Files.writeString(conversations.resolve(cliChat.id()).resolve("owner.pid"), Long.toString(alivePid));
        ai.kompile.cli.common.chat.sources.CliLiveEventLog.turnStart(conversations, cliChat.id(), "check");
        Path coordProcs = Files.createDirectories(root.resolve(".kompile/coordination/processes"));
        new com.fasterxml.jackson.databind.ObjectMapper().writeValue(
                coordProcs.resolve(procChat.id() + "-bg1.proc.json").toFile(),
                java.util.Map.of(
                        "processId", "bg1",
                        "sessionId", procChat.id(),
                        "pid", alivePid,
                        "state", "RUNNING"));

        var view = controller.workspace();
        var ids = view.projects().get(0).chats().stream().map(ChatWorkspaceStore.Chat::id).toList();
        assertEquals(List.of(cliChat.id(), procChat.id(), newestIdle.id()), ids,
                "Active CLI and active-process chats must sort ahead of newer idle chats");
        assertTrue(view.activeCliSessions().contains(cliChat.id()));
        assertTrue(view.activeCliSessions().contains(procChat.id()));
        assertEquals(Integer.valueOf(1), view.activeProcessSessions().get(procChat.id()));
        assertEquals("1 active process", view.activeSessionReasons().get(procChat.id()));

        // transcriptStatus must report the running-process chat as externallyActive so live SSE stays attached.
        var procStatus = controller.transcriptStatus(root.toString(), procChat.id());
        assertTrue(procStatus.externallyActive());
        assertEquals("1 active process", procStatus.activeReason());
        assertTrue(procStatus.fingerprint().contains("|p:1"));

        var idleStatus = controller.transcriptStatus(root.toString(), newestIdle.id());
        assertFalse(idleStatus.externallyActive());
    }

    @Test void transcriptStatusAndRichTranscriptExposeLiveCliInputAndQueueUpdates() throws Exception {
        Path root = Files.createDirectories(temp.resolve("live-queue-project"));
        Path homeDir = Files.createDirectories(temp.resolve("kompile-home-live-queue"));
        Path conversationsDir = Files.createDirectories(homeDir.resolve("conversations"));
        controller = new ChatWorkspaceController(
                new ChatWorkspaceStore(homeDir.resolve("workspaces.json")),
                new KompileAdapter(conversationsDir),
                ChatSourceRegistry.of(List.of()),
                homeDir);

        var project = controller.addProject(new ChatWorkspaceController.ProjectRequest(root.toString()));
        var chat = controller.createChat(project.id(), new ChatWorkspaceController.ChatRequest("Running CLI chat"));
        Files.writeString(conversationsDir.resolve(chat.id() + ".txt"),
                "CWD: " + root.toRealPath() + "\n> Initial prompt\n\n< Working on it\n");

        ai.kompile.cli.common.chat.SessionChannelInbox.registerListener(conversationsDir, chat.id());
        try {
            var beforeQueue = controller.transcriptStatus(root.toString(), chat.id());
            assertFalse(beforeQueue.externallyActive(),
                    "Idle listening CLI with no running turn or process must remain idle");
            assertTrue(beforeQueue.liveCliAcceptingInput());
            assertTrue(beforeQueue.liveQueuedMessages().isEmpty());

            String reqId = ai.kompile.cli.common.chat.SessionChannelInbox.enqueue(
                    conversationsDir, chat.id(), ai.kompile.cli.common.chat.SessionChannelInbox.SOURCE_WEB,
                    "Follow up from web");
            assertNotNull(reqId);

            var afterQueue = controller.transcriptStatus(root.toString(), chat.id());
            assertTrue(afterQueue.liveCliAcceptingInput());
            assertEquals(List.of("Follow up from web"), afterQueue.liveQueuedMessages());
            assertNotEquals(beforeQueue.fingerprint(), afterQueue.fingerprint());

            var rich = controller.richTranscript(root.toString(), chat.id());
            assertTrue(rich.liveCliAcceptingInput());
            assertEquals(List.of("Follow up from web"), rich.liveQueuedMessages());
        } finally {
            ai.kompile.cli.common.chat.SessionChannelInbox.unregisterListener(conversationsDir, chat.id());
        }
    }

    @Test void richTranscriptCachesByFingerprintAcrossPaginationAndOpenNativeSkipsVendorListScan() throws Exception {
        Path root = Files.createDirectories(temp.resolve("cache-speed-project"));
        Path homeDir = Files.createDirectories(temp.resolve("kompile-home-cache-speed"));
        Path conversationsDir = Files.createDirectories(homeDir.resolve("conversations"));

        var listCalls = new java.util.concurrent.atomic.AtomicInteger();
        var richReadCalls = new java.util.concurrent.atomic.AtomicInteger();
        var fingerprintToken = new java.util.concurrent.atomic.AtomicReference<>("fp-v1");
        var turnCount = new java.util.concurrent.atomic.AtomicInteger(6);

        ChatSourceAdapter countedVendor = new ChatSourceAdapter() {
            @Override public String id() { return "claude-code"; }
            @Override public String displayName() { return "Claude"; }
            @Override public SourceInfo discover() {
                return SourceInfo.available("claude-code", "Claude", temp.toString(), 1);
            }
            @Override public List<ChatSessionSummary> list() {
                listCalls.incrementAndGet();
                return List.of(new ChatSessionSummary("fast-1", "claude-code", "Fast Chat", "claude-code", 6, 100L, root.toString()));
            }
            @Override public Optional<Path> resolveWorkingDirectory(String id) { return Optional.of(root); }
            @Override public String resolveTitle(String id) { return "Fast Chat"; }
            @Override public Optional<SessionFingerprint> sessionFingerprint(String id) {
                return "fast-1".equals(id) ? Optional.of(new SessionFingerprint(fingerprintToken.get(), 100L)) : Optional.empty();
            }
            @Override public List<ChatTurn> readTurns(String id) { return List.of(); }
            @Override public List<RichTurn> readRichTurns(String id) {
                richReadCalls.incrementAndGet();
                List<RichTurn> out = new java.util.ArrayList<>();
                for (int i = 0; i < turnCount.get(); i++) {
                    out.add(new RichTurn(i % 2 == 0 ? "user" : "assistant", "msg-" + i, null, List.of(), null, false));
                }
                return out;
            }
        };

        controller = new ChatWorkspaceController(
                new ChatWorkspaceStore(homeDir.resolve("workspaces.json")),
                new KompileAdapter(conversationsDir),
                ChatSourceRegistry.of(List.of(countedVendor)),
                homeDir);

        var project = controller.addProject(new ChatWorkspaceController.ProjectRequest(root.toString()));

        // openNative should probe the session directly without calling adapter.list().
        var opened = controller.openNative(
                new ChatWorkspaceController.NativeRequest("claude-code", "fast-1", root.toString(), project.id()));
        assertEquals(0, listCalls.get(), "openNative should skip full adapter.list() scan when direct probe succeeds");

        // Initial tail page parses once.
        var page1 = controller.richTranscript(root.toString(), opened.chat().id(), 2, null);
        assertEquals(1, richReadCalls.get());
        assertEquals(2, page1.turns().size());
        assertEquals(4, page1.startIndex());
        assertEquals("msg-4", page1.turns().get(0).content());
        assertTrue(page1.hasMore());

        // Scroll-up older page hits the fingerprint cache (zero extra adapter parses).
        var page2 = controller.richTranscript(root.toString(), opened.chat().id(), 2, page1.startIndex());
        assertEquals(1, richReadCalls.get(), "Older page with unchanged fingerprint must hit richTranscriptCache");
        assertEquals(2, page2.startIndex());
        assertEquals("msg-2", page2.turns().get(0).content());

        // Advancing fingerprint invalidates the cache and re-parses cleanly.
        fingerprintToken.set("fp-v2");
        turnCount.set(8);
        var updated = controller.richTranscript(root.toString(), opened.chat().id(), 2, null);
        assertEquals(2, richReadCalls.get(), "Changed fingerprint must invalidate richTranscriptCache");
        assertEquals(8, updated.totalTurns());
        assertEquals("msg-7", updated.turns().get(1).content());
    }

    @Test
    void resumableListsProjectAndAllScopesAcrossKompileAndNativeWithFilters() throws Exception {
        Path rootA = Files.createDirectories(temp.resolve("proj-a")).toRealPath();
        Path rootB = Files.createDirectories(temp.resolve("proj-b")).toRealPath();
        Path conversations = Files.createDirectories(temp.resolve("conversations"));
        Path homeDir = Files.createDirectories(temp.resolve("home"));

        Path recentKompile = conversations.resolve("cli-recent-a.txt");
        Files.writeString(recentKompile, "CWD: " + rootA + "\n[title] Fix CUDA kernel\n> fix it\n\n< done\n");
        Path oldKompile = conversations.resolve("cli-old-a.txt");
        Files.writeString(oldKompile, "CWD: " + rootA + "\n[title] Ancient refactor\n> old\n\n< old reply\n");
        Files.setLastModifiedTime(oldKompile,
                java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - 4L * 3600_000L));
        Path otherProjectKompile = conversations.resolve("cli-other-b.txt");
        Files.writeString(otherProjectKompile, "CWD: " + rootB + "\n[title] Other repo work\n> hi\n\n< ok\n");
        Files.writeString(conversations.resolve("subagent-hidden.txt"),
                "CWD: " + rootA + "\n> hidden subagent\n\n< hidden\n");

        long now = System.currentTimeMillis();
        Path vendorFileA = Files.writeString(temp.resolve("codex-a.jsonl"), "turn 1");
        Files.writeString(temp.resolve("codex-b.jsonl"), "turn 1");
        ChatSourceAdapter codexAdapter = new ChatSourceAdapter() {
            @Override public String id() { return "codex"; }
            @Override public String displayName() { return "Codex"; }
            @Override public SourceInfo discover() { return SourceInfo.available("codex", "Codex", vendorFileA.getParent().toString(), 2); }
            @Override public List<ChatSessionSummary> list() {
                return List.of(
                        new ChatSessionSummary("codex-a-1", "codex", "Optimize matmul", "codex", 4, now - 60_000L, rootA.toString(), "gpt-5.4", "openai", "high"),
                        new ChatSessionSummary("codex-b-1", "codex", "Deploy service", "codex", 2, now - 120_000L, rootB.toString(), "gpt-5.4", "openai", null),
                        new ChatSessionSummary("subagent-codex-1", "codex", "Child task", "codex", 1, now, rootA.toString()));
            }
            @Override public List<ChatTurn> readTurns(String sessionId) {
                return List.of(new ChatTurn("user", "hello " + sessionId));
            }
            @Override public Optional<Path> resolveWorkingDirectory(String sessionId) {
                if ("codex-a-1".equals(sessionId)) return Optional.of(rootA);
                if ("codex-b-1".equals(sessionId)) return Optional.of(rootB);
                return Optional.empty();
            }
        };

        controller = new ChatWorkspaceController(
                new ChatWorkspaceStore(homeDir.resolve("workspaces.json")),
                new KompileAdapter(conversations),
                ChatSourceRegistry.of(List.of(codexAdapter)),
                homeDir);
        var projectA = controller.addProject(new ChatWorkspaceController.ProjectRequest(rootA.toString()));

        // Project scope includes Kompile + native sessions for proj-a only, excluding subagents & proj-b.
        var projectRes = controller.resumable(projectA.id(), "project", "all", null, null, null, false);
        assertEquals(3, projectRes.sessions().size());
        assertTrue(projectRes.sessions().stream().noneMatch(s -> s.sessionId().startsWith("subagent-")));
        assertTrue(projectRes.sessions().stream().anyMatch(s -> "cli-recent-a".equals(s.sessionId()) && "kompile".equals(s.source())));
        assertTrue(projectRes.sessions().stream().anyMatch(s -> "codex-a-1".equals(s.sessionId()) && "codex".equals(s.source())));
        assertEquals(List.of("kompile", "codex"), projectRes.sources().stream().map(ChatWorkspaceController.NativeSource::source).toList());

        // All-projects scope surfaces unregistered proj-b sessions too.
        var allRes = controller.resumable(projectA.id(), "all", "all", null, null, null, false);
        assertEquals(5, allRes.sessions().size());
        assertTrue(allRes.sessions().stream().anyMatch(s -> "cli-other-b".equals(s.sessionId()) && "proj-b".equals(s.projectName())));
        assertTrue(allRes.sessions().stream().anyMatch(s -> "codex-b-1".equals(s.sessionId()) && "proj-b".equals(s.projectName())));

        // Source + query + activeWithinMinutes filters compose cleanly.
        var codexOnly = controller.resumable(projectA.id(), "all", "codex", "matmul", null, null, false);
        assertEquals(1, codexOnly.sessions().size());
        assertEquals("codex-a-1", codexOnly.sessions().get(0).sessionId());

        var within30m = controller.resumable(projectA.id(), "project", "all", null, 30, null, false);
        assertEquals(2, within30m.sessions().size());
        assertTrue(within30m.sessions().stream().noneMatch(s -> "cli-old-a".equals(s.sessionId())));
    }

    @Test
    void resumeOpensKompileNativeAndBatchSessionsAndRegistersUnregisteredProjects() throws Exception {
        Path rootA = Files.createDirectories(temp.resolve("proj-a")).toRealPath();
        Path rootB = Files.createDirectories(temp.resolve("proj-b")).toRealPath();
        Path conversations = Files.createDirectories(temp.resolve("conversations"));
        Path homeDir = Files.createDirectories(temp.resolve("home"));

        Files.writeString(conversations.resolve("cli-session-b.txt"),
                "CWD: " + rootB + "\n[title] Remote repo debugging\n> debug\n\n< fixed\n");
        Path vendorFile = Files.writeString(temp.resolve("claude-a.jsonl"), "turn 1");
        ChatSourceAdapter claudeAdapter = nativeReader("claude-code", vendorFile, rootA);

        controller = new ChatWorkspaceController(
                new ChatWorkspaceStore(homeDir.resolve("workspaces.json")),
                new KompileAdapter(conversations),
                ChatSourceRegistry.of(List.of(claudeAdapter)),
                homeDir);
        var projectA = controller.addProject(new ChatWorkspaceController.ProjectRequest(rootA.toString()));

        // Resuming a Kompile session from an unregistered project auto-registers it and returns the chat.
        var singleKompile = controller.resume(new ChatWorkspaceController.ResumeRequest(
                "kompile", "cli-session-b", null, null));
        assertEquals(1, singleKompile.resumed().size());
        assertTrue(singleKompile.errors().isEmpty());
        assertEquals(rootB.toString(), singleKompile.resumed().get(0).project().workingDirectory());
        assertEquals("cli-session-b", singleKompile.resumed().get(0).chat().id());
        assertEquals("Remote repo debugging", singleKompile.resumed().get(0).chat().name());

        // Batch resume mixes Kompile + native sessions and reports per-item errors without failing valid targets.
        var batch = controller.resume(new ChatWorkspaceController.ResumeRequest(
                null, null, null, null,
                List.of(
                        new ChatWorkspaceController.ResumeTarget("kompile", "cli-session-b", null, null),
                        new ChatWorkspaceController.ResumeTarget("claude-code", "original-id", projectA.id(), rootA.toString()),
                        new ChatWorkspaceController.ResumeTarget("kompile", "missing-id", projectA.id(), rootA.toString()))));
        assertEquals(2, batch.resumed().size());
        assertEquals(1, batch.errors().size());
        assertEquals("missing-id", batch.errors().get(0).sessionId());
        assertEquals("claude", batch.resumed().get(1).chat().framework());
        assertEquals("claude-code", batch.resumed().get(1).chat().nativeSource());

        // Reject invalid/unsafe targets.
        assertThrows(ResponseStatusException.class, () -> controller.resume(new ChatWorkspaceController.ResumeRequest(null, null, null, null)));
        assertThrows(ResponseStatusException.class, () -> controller.resume(new ChatWorkspaceController.ResumeRequest("kompile", "subagent-1", projectA.id(), null)));
        assertThrows(ResponseStatusException.class, () -> controller.resume(new ChatWorkspaceController.ResumeRequest("kompile", "../escape", projectA.id(), null)));
        assertThrows(ResponseStatusException.class, () -> controller.resume(new ChatWorkspaceController.ResumeRequest("unknown-src", "abc", projectA.id(), null)));
    }

    @Test
    void openByIdResolvesRegisteredKompileAndNativeChatsWithoutSourceOrDirectory() throws Exception {
        Path rootA = Files.createDirectories(temp.resolve("open-proj-a")).toRealPath();
        Path rootB = Files.createDirectories(temp.resolve("open-proj-b")).toRealPath();
        Path conversations = Files.createDirectories(temp.resolve("open-conversations"));
        Path homeDir = Files.createDirectories(temp.resolve("open-home"));

        Files.writeString(conversations.resolve("kompile-unregistered-7.txt"),
                "CWD: " + rootB + "\n[title] Shared Architecture Chat\n> hello\n\n< world\n");
        Path vendorFile = Files.writeString(temp.resolve("claude-open.jsonl"), "turn 1");
        ChatSourceAdapter claudeAdapter = nativeReader("claude-code", vendorFile, rootA);

        controller = new ChatWorkspaceController(
                new ChatWorkspaceStore(homeDir.resolve("workspaces.json")),
                new KompileAdapter(conversations),
                ChatSourceRegistry.of(List.of(claudeAdapter)),
                homeDir);
        var projectA = controller.addProject(new ChatWorkspaceController.ProjectRequest(rootA.toString()));
        var registeredChat = controller.createChat(projectA.id(), new ChatWorkspaceController.ChatRequest("Existing Tab"));

        // 1. Registered workspace chat resolves directly by bare ID.
        var openedRegistered = controller.openById(
                new ChatWorkspaceController.OpenByIdRequest(registeredChat.id(), null, null, null));
        assertEquals(projectA.id(), openedRegistered.project().id());
        assertEquals(registeredChat.id(), openedRegistered.chat().id());

        // 2. Unregistered Kompile transcript auto-registers its folder and returns the chat by bare ID.
        var openedKompile = controller.openById(
                new ChatWorkspaceController.OpenByIdRequest("kompile-unregistered-7", null, null, null));
        assertEquals(rootB.toString(), openedKompile.project().workingDirectory());
        assertEquals("kompile-unregistered-7", openedKompile.chat().id());
        assertEquals("Shared Architecture Chat", openedKompile.chat().name());

        // 3. Native vendor session auto-detects source when omitted and opens cleanly.
        var openedNative = controller.openById(
                new ChatWorkspaceController.OpenByIdRequest("original-id", null, null, null));
        assertEquals("claude-code", openedNative.source());
        assertEquals("original-id", openedNative.chat().nativeSessionId());

        // 4. Unknown chat ID returns 404 NOT_FOUND.
        ResponseStatusException notFound = assertThrows(ResponseStatusException.class, () ->
                controller.openById(new ChatWorkspaceController.OpenByIdRequest("does-not-exist-999", null, null, null)));
        assertEquals(404, notFound.getStatusCode().value());

        // 5. Subagent IDs and blank IDs return 400 BAD_REQUEST.
        ResponseStatusException subagentErr = assertThrows(ResponseStatusException.class, () ->
                controller.openById(new ChatWorkspaceController.OpenByIdRequest("subagent-abc", null, null, null)));
        assertEquals(400, subagentErr.getStatusCode().value());
    }

    @Test
    void publicReadOnlySharesCreateReadAndRevokeSanitizedSnapshots() throws Exception {
        Path root = Files.createDirectories(temp.resolve("share-proj")).toRealPath();
        Path conversations = Files.createDirectories(temp.resolve("share-conversations"));
        Path homeDir = Files.createDirectories(temp.resolve("share-home"));

        Files.writeString(conversations.resolve("shareable-chat-1.txt"),
                "CWD: " + root + "\n[title] Release Readiness Review\n> Are all tests green?\n\n< Yes, 100% green!\n");

        controller = new ChatWorkspaceController(
                new ChatWorkspaceStore(homeDir.resolve("workspaces.json")),
                new KompileAdapter(conversations),
                ChatSourceRegistry.of(List.of()),
                homeDir);
        controller.addProject(new ChatWorkspaceController.ProjectRequest(root.toString()));

        // 1. Create a public read-only share snapshot.
        var created = controller.createShare(new ChatWorkspaceController.CreateShareRequest(
                "shareable-chat-1", root.toString(), null, null, null));
        assertTrue(created.shareId().startsWith("shr_"), created.shareId());
        assertEquals("/#/share/" + created.shareId(), created.sharePath());
        assertEquals("/share/" + created.shareId(), created.directPath());
        assertEquals("Release Readiness Review", created.title());
        assertEquals(2, created.turnCount());

        // 2. Fetch the read-only snapshot publicly (even without workspace context).
        var snapshot = controller.getShare(created.shareId());
        assertEquals(created.shareId(), snapshot.shareId());
        assertEquals("Release Readiness Review", snapshot.title());
        assertEquals("kompile", snapshot.source());
        assertEquals(2, snapshot.turns().size());
        assertEquals("user", snapshot.turns().get(0).role());
        assertEquals("Are all tests green?", snapshot.turns().get(0).content());
        assertEquals("assistant", snapshot.turns().get(1).role());
        assertEquals("Yes, 100% green!", snapshot.turns().get(1).content());

        // 3. Invalid or unknown share IDs return 404.
        ResponseStatusException unknownErr = assertThrows(ResponseStatusException.class,
                () -> controller.getShare("shr_does_not_exist_999"));
        assertEquals(404, unknownErr.getStatusCode().value());
        ResponseStatusException traversalErr = assertThrows(ResponseStatusException.class,
                () -> controller.getShare("../escape"));
        assertEquals(404, traversalErr.getStatusCode().value());

        // 4. Revoke deletes the snapshot and subsequent GET returns 404.
        var revoked = controller.deleteShare(created.shareId());
        assertEquals(Boolean.TRUE, revoked.get("revoked"));
        ResponseStatusException afterRevoke = assertThrows(ResponseStatusException.class,
                () -> controller.getShare(created.shareId()));
        assertEquals(404, afterRevoke.getStatusCode().value());
    }
}
