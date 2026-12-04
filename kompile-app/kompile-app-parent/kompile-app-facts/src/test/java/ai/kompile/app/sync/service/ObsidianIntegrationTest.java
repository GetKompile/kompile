/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.app.sync.service;

import ai.kompile.app.facts.domain.Note;
import ai.kompile.app.facts.repository.NoteRepository;
import ai.kompile.app.facts.service.NoteService;
import ai.kompile.app.sync.adapter.SyncAdapter;
import ai.kompile.app.sync.convert.ObsidianFrontmatterConverter;
import ai.kompile.app.sync.convert.ObsidianFrontmatterConverter.ParsedObsidianNote;
import ai.kompile.app.sync.domain.NoteSyncConnection;
import ai.kompile.app.sync.domain.NoteSyncRecord;
import ai.kompile.app.sync.domain.SyncProvider;
import ai.kompile.app.sync.repository.NoteSyncConnectionRepository;
import ai.kompile.app.sync.repository.NoteSyncRecordRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ObsidianIntegrationTest {

    @Test
    void frontmatterPreservesExistingUserPropertiesAndExtractsWikilinksAndInlineTags() {
        ObsidianFrontmatterConverter converter = new ObsidianFrontmatterConverter();
        String existing = """
                ---
                aliases:
                  - Architecture
                cssclasses:
                  - wide
                owner: engineering
                tags:
                  - platform
                ---

                # System Overview

                Links to [[Knowledge Graph]] and [[RAG Pipeline|RAG]] plus ![[Diagram.png]].
                Tagged #backend and #ops/sync.

                ```markdown
                [[Ignored In Code]] #ignored-tag
                ```
                """;

        ParsedObsidianNote parsed = converter.fromObsidianFormat(existing);
        assertEquals(List.of("Knowledge Graph", "RAG Pipeline", "Diagram.png"),
                converter.extractWikilinks(parsed.body()));
        assertTrue(parsed.tags().contains("platform"));
        assertTrue(parsed.tags().contains("backend"));
        assertTrue(parsed.tags().contains("ops/sync"));
        assertFalse(parsed.tags().contains("ignored-tag"));

        Note note = new Note();
        note.setId(42L);
        note.setFactSheetId(7L);
        note.setTags("platform,backend");
        note.setUpdatedAt(Instant.parse("2026-12-04T00:00:00Z"));

        String rendered = converter.toObsidianFormat(note, parsed.body(), parsed.rawFrontmatter());
        assertTrue(rendered.contains("owner: engineering"), rendered);
        assertTrue(rendered.contains("aliases:"), rendered);
        assertTrue(rendered.contains("cssclasses:"), rendered);
        assertTrue(rendered.contains("kompile_note_id: 42"), rendered);
        assertTrue(rendered.contains("kompile_fact_sheet: 7"), rendered);
    }

    @Test
    void vaultWatcherIgnoresObsidianMetadataTrashAndSuppressesInternalWrites(@TempDir Path vault) {
        ObsidianVaultWatcher watcher = new ObsidianVaultWatcher();

        assertFalse(watcher.shouldTriggerForPath(vault, vault.resolve(".obsidian/workspace.md")));
        assertFalse(watcher.shouldTriggerForPath(vault, vault.resolve(".trash/deleted.md")));
        assertFalse(watcher.shouldTriggerForPath(vault, vault.resolve(".git/HEAD.md")));
        assertFalse(watcher.shouldTriggerForPath(vault, vault.resolve("notes/image.png")));

        Path notePath = vault.resolve("notes/design.md");
        assertTrue(watcher.shouldTriggerForPath(vault, notePath));

        watcher.recordInternalWrite(notePath);
        assertFalse(watcher.shouldTriggerForPath(vault, notePath));
    }

    @Test
    void resolveConflictAppliesKeepLocalAndKeepRemoteAndRejectsWrongConnection() {
        NoteSyncEngine engine = new NoteSyncEngine();
        NoteSyncRecordRepository recordRepo = mock(NoteSyncRecordRepository.class);
        NoteSyncConnectionRepository connRepo = mock(NoteSyncConnectionRepository.class);
        NoteRepository noteRepo = mock(NoteRepository.class);
        NoteService noteService = mock(NoteService.class);
        SyncAdapter obsidianAdapter = mock(SyncAdapter.class);
        when(obsidianAdapter.adapterId()).thenReturn("obsidian");

        setField(engine, "syncRecordRepository", recordRepo);
        setField(engine, "connectionRepository", connRepo);
        setField(engine, "noteRepository", noteRepo);
        setField(engine, "noteService", noteService);
        setField(engine, "adapters", List.of(obsidianAdapter));

        NoteSyncConnection conn = new NoteSyncConnection();
        conn.setId(5L);
        conn.setProvider(SyncProvider.OBSIDIAN);
        when(connRepo.findById(5L)).thenReturn(Optional.of(conn));

        Note note = new Note();
        note.setId(99L);
        note.setTitle("Design");
        note.setContent("Local body");
        note.setTags("arch");
        note.setUpdatedAt(Instant.now());
        when(noteRepo.findById(99L)).thenReturn(Optional.of(note));

        NoteSyncRecord record = NoteSyncRecord.builder()
                .id(10L).connectionId(5L).noteId(99L).externalId("Design.md").status("CONFLICT").build();
        when(recordRepo.findById(10L)).thenReturn(Optional.of(record));

        assertThrows(IllegalArgumentException.class,
                () -> engine.resolveConflict(999L, 10L, "KEEP_LOCAL"));

        assertEquals("KEEP_LOCAL", engine.resolveConflict(5L, 10L, "KEEP_LOCAL"));
        verify(obsidianAdapter).updateExternal(eq(conn), eq("Design.md"), eq(note), eq("Local body"));
        assertEquals("SYNCED", record.getStatus());

        record.setStatus("CONFLICT");
        Instant extTime = Instant.parse("2026-12-04T01:00:00Z");
        when(obsidianAdapter.fetchById(conn, "Design.md")).thenReturn(Optional.of(
                new SyncAdapter.ExternalNoteSnapshot("Design.md", "Design", "Remote body", "ext", extTime)));

        assertEquals("KEEP_REMOTE", engine.resolveConflict(5L, 10L, "KEEP_REMOTE"));
        verify(noteService).updateNote(99L, "Design", "Remote body", "ext");
        assertEquals("SYNCED", record.getStatus());
        verify(noteRepo).save(any(Note.class));
    }

    private static void setField(Object target, String fieldName, Object value) {
        try {
            Field field = target.getClass().getDeclaredField(fieldName);
            field.setAccessible(true);
            field.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("Failed to inject field " + fieldName, e);
        }
    }
}
