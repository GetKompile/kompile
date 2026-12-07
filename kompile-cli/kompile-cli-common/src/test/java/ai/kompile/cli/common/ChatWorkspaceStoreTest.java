package ai.kompile.cli.common;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

class ChatWorkspaceStoreTest {
    @TempDir Path temp;
    private ChatWorkspaceStore store() { return new ChatWorkspaceStore(temp.resolve(".kompile/chat-workspace.json")); }

    @Test void nativeReferencesAreStableSourceAndFolderQualifiedWithoutCopyingTranscripts() throws Exception {
        Path vendor = Files.createDirectory(temp.resolve("vendor"));
        Path transcript = vendor.resolve("original.jsonl");
        Files.writeString(transcript, "native transcript remains unchanged");
        var claude = store().referenceNativeChat(temp, "claude-code", "native-id", "claude", "Original title");
        assertEquals(claude, store().referenceNativeChat(temp, "claude-code", "native-id", "claude", "Updated vendor title"));
        assertEquals(claude, store().findChat(temp, claude.id()));
        assertEquals("claude-code", claude.nativeSource());
        assertEquals("native-id", claude.nativeSessionId());
        assertEquals("claude", claude.framework());
        var codex = store().referenceNativeChat(temp, "codex", "native-id", "codex", "Codex title");
        var other = store().referenceNativeChat(vendor, "claude-code", "native-id", "claude", "Other folder");
        assertNotEquals(claude.id(), codex.id());
        assertNotEquals(claude.id(), other.id());
        assertEquals(2, store().read().projects().get(0).chats().size());
        assertEquals("native transcript remains unchanged", Files.readString(transcript));
        assertFalse(Files.exists(temp.resolve("conversations")));
    }

    @Test void invalidNativeReferencesDoNotRegisterDirectories() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> store().referenceNativeChat(temp, null, null, "claude", "title"));
        assertThrows(IllegalArgumentException.class, () -> store().referenceNativeChat(temp, "../claude", "id", "claude", "title"));
        assertThrows(IllegalArgumentException.class, () -> store().referenceNativeChat(temp, "codex", "", "codex", "title"));
        assertThrows(IllegalArgumentException.class, () -> store().referenceNativeChat(temp, "codex", "id", null, "title"));
        assertTrue(store().read().projects().isEmpty());
    }

    @Test void vendorSourcesMapToTheFrameworkThatResumesThem() {
        assertEquals("claude", ChatWorkspaceStore.nativeFramework("claude-code"));
        assertEquals("codex", ChatWorkspaceStore.nativeFramework("codex"));
        assertNull(ChatWorkspaceStore.nativeFramework("kompile"));
        assertNull(ChatWorkspaceStore.nativeFramework(null));
    }

    @Test void projectsAndIndependentChatsSurviveReopening() throws Exception {
        Path first = Files.createDirectory(temp.resolve("first"));
        Path second = Files.createDirectory(temp.resolve("second"));
        var project = store().register(first);
        assertEquals(project.id(), store().register(first.resolve("." )).id());
        var other = store().register(second);
        var a = store().createChat(project.id(), "Task A");
        var b = store().createChat(project.id(), "Task B");
        var c = store().createChat(other.id(), null);
        var loaded = store().read();
        assertEquals(2, loaded.projects().size());
        assertEquals(java.util.List.of(a, b), loaded.projects().get(0).chats());
        assertEquals(java.util.List.of(c), loaded.projects().get(1).chats());
        assertNotEquals(a.id(), b.id());
        assertNotEquals(a.id(), c.id());
        assertEquals("New Chat", c.name());
        assertEquals(first.toRealPath(), store().resolveRegisteredDirectory(first.toString()));
    }

    @Test void frameworkSelectionsAreIndependentAndSurviveReopening() throws Exception {
        var project = store().register(temp);
        var claude = store().createChat(project.id(), "Claude", "claude", "sonnet");
        var zai = store().createChat(project.id(), "Z.ai", "opencode", "zai/glm-5");
        var legacy = store().createChat(project.id(), "Folder default");
        assertEquals(claude, store().findChat(temp, claude.id()));
        assertEquals(zai, store().findChat(temp, zai.id()));
        assertNull(store().findChat(temp.resolve(".kompile"), claude.id()));
        assertNull(legacy.framework());
        assertNull(legacy.model());
        assertThrows(IllegalArgumentException.class, () -> store().createChat(project.id(), "bad", "../claude", null));
        assertThrows(IllegalArgumentException.class, () -> store().createChat(project.id(), "bad", "codex", "--last"));
        assertEquals(3, store().read().projects().get(0).chats().size());
    }

    /** A switch changes where the chat runs now; its launch selection and native source stay as created. */
    @Test void recordedRouteIsShownWithoutRewritingTheLaunchSelection() throws Exception {
        var project = store().register(temp);
        var chat = store().createChat(project.id(), "Chat", "opencode", "zai/glm-5");
        var imported = store().referenceNativeChat(temp, "codex", "native-id", "codex", "Imported");
        Path index = temp.resolve(".kompile/chat-workspace.json");
        assertNull(store().findChat(temp, chat.id()).route());
        // Indexes written before routes existed still read.
        Files.writeString(index, Files.readString(index).replaceAll(",\\s*\"route\"\\s*:\\s*null", ""));
        assertFalse(Files.readString(index).contains("route"));
        assertEquals(chat, store().findChat(temp, chat.id()));

        assertTrue(store().recordRoute(temp, chat.id(), "anthropic / claude-opus-5-5"));
        assertTrue(store().recordRoute(temp, imported.id(), "claude / opus"));
        var switched = store().findChat(temp, chat.id());
        assertEquals("anthropic / claude-opus-5-5", switched.route());
        assertEquals("opencode", switched.framework());
        assertEquals("zai/glm-5", switched.model());
        var resumed = store().findChat(temp, imported.id());
        assertEquals("claude / opus", resumed.route());
        assertEquals("codex", resumed.framework());
        assertEquals("native-id", resumed.nativeSessionId());

        // An unchanged label is not rewritten; an unknown chat or one in another folder is untouched.
        long modified = Files.getLastModifiedTime(index).toMillis();
        Thread.sleep(20);
        assertTrue(store().recordRoute(temp, chat.id(), "anthropic / claude-opus-5-5"));
        assertEquals(modified, Files.getLastModifiedTime(index).toMillis());
        assertFalse(store().recordRoute(temp, "unknown", "codex / gpt-5"));
        assertFalse(store().recordRoute(Files.createDirectory(temp.resolve("other")), chat.id(), "codex / gpt-5"));
        // A label that cannot be displayed is dropped rather than stored.
        assertTrue(store().recordRoute(temp, chat.id(), "bad\nlabel"));
        assertNull(store().findChat(temp, chat.id()).route());
    }

    /** The CLI and server are redeployed separately: a field a newer writer added must not make the index unreadable. */
    @Test void indexWrittenByANewerVersionStillReads() throws Exception {
        var project = store().register(temp);
        var chat = store().createChat(project.id(), "Chat", "claude", "sonnet");
        Path index = temp.resolve(".kompile/chat-workspace.json");
        Files.writeString(index, Files.readString(index)
                .replaceFirst("\"id\"\\s*:\\s*\"" + chat.id() + "\"", "\"id\":\"" + chat.id() + "\",\"futureField\":{\"x\":1}")
                .replaceFirst("\\{", "{\"futureTopLevel\":true,"));
        assertTrue(Files.readString(index).contains("futureField"));
        assertEquals(chat, store().findChat(temp, chat.id()));
        assertEquals(1, store().read().projects().get(0).chats().size());
    }

    @Test void newProjectCreatesOnlyItsFolderAndPersistsCanonicalIdentity() throws Exception {
        Path parent = Files.createDirectory(temp.resolve("projects"));
        Path alias = Files.createSymbolicLink(temp.resolve("alias"), parent);
        var project = store().createProject(alias, "New project");
        assertEquals(parent.resolve("New project").toRealPath().toString(), project.workingDirectory());
        assertEquals("New project", project.name());
        assertEquals(project, store().read().projects().get(0));
        assertEquals(project.id(), store().register(parent.resolve("New project")).id());
        try (var children = Files.list(Path.of(project.workingDirectory()))) { assertEquals(0, children.count()); }
        var chat = store().createChat(project.id(), "First chat");
        assertEquals(chat, store().read().projects().get(0).chats().get(0));
    }

    @Test void newProjectRejectsTraversalMissingParentsAndExistingTargets() throws Exception {
        for (String name : new String[] {"", ".", "..", "../escape", "a/b", "a\\b", "a\nb", "a".repeat(129)}) {
            assertThrows(IllegalArgumentException.class, () -> store().createProject(temp, name));
        }
        assertThrows(IllegalArgumentException.class, () -> store().createProject(Path.of("relative"), "new"));
        assertThrows(IOException.class, () -> store().createProject(temp.resolve("missing"), "new"));
        Path existing = Files.createDirectory(temp.resolve("existing"));
        Files.writeString(existing.resolve("keep.txt"), "untouched");
        Path alias = Files.createSymbolicLink(temp.resolve("existing-alias"), existing);
        assertThrows(IOException.class, () -> store().createProject(temp, "existing"));
        assertThrows(IOException.class, () -> store().createProject(temp, alias.getFileName().toString()));
        assertEquals("untouched", Files.readString(existing.resolve("keep.txt")));
        assertTrue(store().read().projects().isEmpty());
        assertFalse(Files.exists(temp.resolve("new")));
    }

    @Test void corruptIndexDoesNotCreateAProjectFolder() throws Exception {
        store().register(temp);
        Files.writeString(temp.resolve(".kompile/chat-workspace.json"), "{bad json");
        assertThrows(IOException.class, () -> store().createProject(temp, "new"));
        assertFalse(Files.exists(temp.resolve("new")));
    }

    @Test void failedIndexWriteOffersRecoveryWithoutDeletingTheNewFolder() throws Exception {
        Path indexDirectory = temp.resolve(".kompile");
        store().register(temp);
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.getFileStore(indexDirectory).supportsFileAttributeView("posix"));
        var original = Files.getPosixFilePermissions(indexDirectory);
        try {
            Files.setPosixFilePermissions(indexDirectory, java.nio.file.attribute.PosixFilePermissions.fromString("r-x------"));
            org.junit.jupiter.api.Assumptions.assumeFalse(Files.isWritable(indexDirectory), "Requires unprivileged permission checks");
            IOException failure = assertThrows(IOException.class, () -> store().createProject(temp, "new"));
            assertTrue(Files.isDirectory(temp.resolve("new")));
            assertTrue(failure.getMessage().contains("Add existing folder"));
            assertTrue(failure.getMessage().contains(temp.resolve("new").toString()));
            assertEquals(1, store().read().projects().size());
        } finally { Files.setPosixFilePermissions(indexDirectory, original); }
        assertEquals(temp.resolve("new").toRealPath().toString(), store().register(temp.resolve("new")).workingDirectory());
        assertEquals(2, store().read().projects().size());
    }

    @Test void onlyExplicitCanonicalRootsAreAllowed() throws Exception {
        Path root = Files.createDirectory(temp.resolve("root"));
        Path nested = Files.createDirectory(root.resolve("nested"));
        Path other = Files.createDirectory(temp.resolve("other"));
        store().register(root);
        assertThrows(IOException.class, () -> store().resolveRegisteredDirectory(nested.toString()));
        assertThrows(IOException.class, () -> store().resolveRegisteredDirectory(other.toString()));
        Path alias = Files.createSymbolicLink(temp.resolve("alias"), root);
        assertEquals(root.toRealPath(), store().resolveRegisteredDirectory(alias.toString()));
        Files.delete(alias);
        Files.createSymbolicLink(alias, other);
        assertThrows(IOException.class, () -> store().resolveRegisteredDirectory(alias.toString()));
    }

    @Test void badInputsNeverChangeTheIndex() throws Exception {
        var project = store().register(temp);
        assertThrows(IllegalArgumentException.class, () -> store().createChat("unknown", "Chat"));
        assertThrows(IllegalArgumentException.class, () -> store().createChat(project.id(), "a\nb"));
        assertThrows(IllegalArgumentException.class, () -> store().createChat(project.id(), "a".repeat(257)));
        assertThrows(IOException.class, () -> store().register(temp.resolve("missing")));
        assertTrue(store().read().projects().get(0).chats().isEmpty());
    }

    @Test void concurrentStoreInstancesDoNotLoseProjects() throws Exception {
        var executor = Executors.newFixedThreadPool(4);
        try {
            var tasks = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < 12; i++) {
                Path root = Files.createDirectory(temp.resolve("project-" + i));
                tasks.add(executor.submit(() -> { store().register(root); return null; }));
            }
            for (var task : tasks) task.get(10, TimeUnit.SECONDS);
            assertEquals(12, store().read().projects().size());
        } finally { executor.shutdownNow(); }
    }

    @Test void corruptIndexIsNotOverwritten() throws Exception {
        store().register(temp);
        Path index = temp.resolve(".kompile/chat-workspace.json");
        for (String invalid : java.util.List.of("{bad json", "null", "{\"version\":1,\"projects\":[null]}")) {
            Files.writeString(index, invalid);
            assertThrows(IOException.class, () -> store().register(temp));
            assertEquals(invalid, Files.readString(index));
        }
    }

    @Test void removeProjectDropsIndexEntryWithoutTouchingDiskFiles() throws Exception {
        Path keep = Files.createDirectory(temp.resolve("keep"));
        Path drop = Files.createDirectory(temp.resolve("drop"));
        Path marker = Files.writeString(drop.resolve("readme.txt"), "keep on disk");
        var keptProject = store().register(keep);
        var droppedProject = store().register(drop);
        assertTrue(store().removeProject(droppedProject.id()));
        assertFalse(store().removeProject(droppedProject.id()));
        assertEquals(java.util.List.of(keptProject.id()),
                store().read().projects().stream().map(ChatWorkspaceStore.Project::id).toList());
        assertEquals("keep on disk", Files.readString(marker));
    }
}
