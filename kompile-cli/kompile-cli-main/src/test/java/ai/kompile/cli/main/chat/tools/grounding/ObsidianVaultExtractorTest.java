/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.main.chat.tools.grounding;

import ai.kompile.cli.main.project.LocalCrawlCapabilities;
import ai.kompile.cli.main.project.ObsidianVaultContentSanitizer;
import ai.kompile.graph.reasoning.model.GraphEntity;
import ai.kompile.graph.reasoning.model.GraphRelation;
import ai.kompile.graph.reasoning.unified.UnifiedGraph;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ObsidianVaultExtractorTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void sanitizesExcalidrawCompressedPayloadWhileKeepingTextElements() {
        String raw = """
                ---
                excalidraw-plugin: parsed
                tags: [excalidraw, map]
                ---
                ==⚠  Switch to EXCALIDRAW VIEW in the MORE OPTIONS menu of this document. ⚠==

                # Text Elements
                Old Pier Warehouse ^ab12CD34
                Secret Smuggler Tunnel ^ef56GH78

                %%
                # Drawing
                ```compressed-json
                N4IgLgngDgpiBcIYA8DGBzAdgAgJ4DsAnAbQDsB7AOwBMBfAIwBdcAXCAbV30oE4Q==
                ```
                %%
                """;

        String sanitized = ObsidianVaultContentSanitizer.sanitizeObsidianMarkdown(raw, "Dock Map.excalidraw.md");
        assertTrue(sanitized.contains("Old Pier Warehouse"), "Should retain diagram text elements");
        assertTrue(sanitized.contains("Secret Smuggler Tunnel"), "Should retain all diagram text elements");
        assertFalse(sanitized.contains("^ab12CD34"), "Should strip Excalidraw block IDs from text elements");
        assertFalse(sanitized.contains("N4IgLgngDgpiBcIYA8DGBzAdg"), "Should strip compressed-json payload");
        assertFalse(sanitized.contains("Switch to EXCALIDRAW VIEW"), "Should strip Excalidraw warning banner");
    }

    @Test
    void stripsDataviewQueryBlocksWhilePreservingProseStatblocksAndInlineFields() {
        String raw = """
                ---
                type: location
                ---
                # Saltglass Harbor

                [controlling_faction:: [[Dockmasters Guild]]]
                danger_level:: High

                ```dataview
                TABLE type, status
                FROM "Player-Safe/NPCs"
                WHERE location = this.file.link
                ```

                ```dataviewjs
                dv.list(dv.pages("#npc").map(p => p.file.link))
                ```

                ```statblock
                name: Dock Watchman
                hp: 22
                ac: 14
                ```

                Saltglass Harbor smells of brine and coal smoke.
                """;

        String sanitized = ObsidianVaultContentSanitizer.sanitizeObsidianMarkdown(raw, "Saltglass Harbor.md");
        assertFalse(sanitized.contains("FROM \"Player-Safe/NPCs\""), "Should strip dataview query block");
        assertFalse(sanitized.contains("dv.list(dv.pages"), "Should strip dataviewjs query block");
        assertTrue(sanitized.contains("[controlling_faction:: [[Dockmasters Guild]]]"),
                "Should preserve Dataview inline fields");
        assertTrue(sanitized.contains("```statblock"), "Should preserve Fantasy Statblocks YAML fence");
        assertTrue(sanitized.contains("Saltglass Harbor smells of brine"), "Should preserve narrative prose");
    }

    @Test
    void rendersJsonCanvasToStructuredMarkdownAndSupportsCanvasLoader() {
        assertTrue(LocalCrawlCapabilities.loaderSupports("markdown", Path.of("Clue Web.canvas")));

        String canvasJson = """
                {
                  "nodes": [
                    {"id": "g1", "type": "group", "label": "Harbor Conspiracy", "x": 0, "y": 0, "width": 500, "height": 400},
                    {"id": "n1", "type": "file", "file": "Player-Safe/NPCs/Captain Mara.md", "x": 10, "y": 10, "width": 200, "height": 100},
                    {"id": "n2", "type": "text", "text": "Missing ledger from Pier 4", "x": 260, "y": 10, "width": 200, "height": 100}
                  ],
                  "edges": [
                    {"id": "e1", "fromNode": "n1", "toNode": "n2", "label": "investigates"}
                  ]
                }
                """;

        String rendered = ObsidianVaultContentSanitizer.renderCanvasToMarkdown(canvasJson, "Clue Web.canvas");
        assertTrue(rendered.contains("# Clue Web"));
        assertTrue(rendered.contains("Harbor Conspiracy"));
        assertTrue(rendered.contains("[[Captain Mara]]"));
        assertTrue(rendered.contains("Missing ledger from Pier 4"));
        assertTrue(rendered.contains("[[Captain Mara]] --[investigates]--> Missing ledger from Pier 4"));
    }

    @Test
    void extractsDeterministicVaultGraphFromFrontmatterWikilinksInlineFieldsAndCanvas(@TempDir Path tempDir)
            throws Exception {
        Path vault = tempDir.resolve("vault");
        Files.createDirectories(vault.resolve("Player-Safe/NPCs"));
        Files.createDirectories(vault.resolve("Player-Safe/Locations"));
        Files.createDirectories(vault.resolve("Player-Safe/Boards"));

        Path maraPath = vault.resolve("Player-Safe/NPCs/Captain Mara.md");
        Files.writeString(maraPath, """
                ---
                type: npc
                aliases: [Mara, Harbor Captain]
                tags: ["#player-safe", faction-lead]
                faction: "[[Dockmasters Guild]]"
                allies:
                  - "[[Tobin Vance]]"
                status: active
                ---
                # Captain Mara

                [located_in:: [[Saltglass Harbor]]]
                reputation:: Trusted

                Mara patrols [[Saltglass Harbor#Old Pier|the Old Pier]] every dusk.
                Ignore binary embeds like ![[harbor-map.png]].

                ```markdown
                [[Not A Real Link Inside Code]]
                ```
                """, StandardCharsets.UTF_8);

        Path harborPath = vault.resolve("Player-Safe/Locations/Saltglass Harbor.md");
        Files.writeString(harborPath, """
                ---
                type: location
                ---
                # Saltglass Harbor

                Run by [[Dockmasters Guild]] and guarded by [[Mara]].
                """, StandardCharsets.UTF_8);

        Path canvasPath = vault.resolve("Player-Safe/Boards/Harbor Conspiracy.canvas");
        Files.writeString(canvasPath, """
                {
                  "nodes": [
                    {"id": "n-mara", "type": "file", "file": "Player-Safe/NPCs/Captain Mara.md"},
                    {"id": "n-harbor", "type": "file", "file": "Player-Safe/Locations/Saltglass Harbor.md"},
                    {"id": "n-clue", "type": "text", "text": "Forged customs seal"}
                  ],
                  "edges": [
                    {"id": "e1", "fromNode": "n-mara", "toNode": "n-clue", "label": "found evidence"},
                    {"id": "e2", "fromNode": "n-clue", "toNode": "n-harbor"}
                  ]
                }
                """, StandardCharsets.UTF_8);

        UnifiedGraph graph = new UnifiedGraph();
        List<ObsidianVaultGraphExtractor.CrawledDocument> docs = List.of(
                crawledDoc(graph, "doc-mara", "Player-Safe/NPCs/Captain Mara.md", maraPath),
                crawledDoc(graph, "doc-harbor", "Player-Safe/Locations/Saltglass Harbor.md", harborPath),
                crawledDoc(graph, "doc-canvas", "Player-Safe/Boards/Harbor Conspiracy.canvas", canvasPath));

        ObsidianVaultGraphExtractor.ExtractionSummary summary =
                ObsidianVaultGraphExtractor.enrichGraph(graph, tempDir, "obsidian-vault", docs);

        assertEquals(2, summary.notesExtracted());
        assertEquals(1, summary.canvasesExtracted());
        assertTrue(summary.relationsAdded() >= 8);

        GraphEntity mara = findEntityByLabel(graph, "Captain Mara").orElseThrow();
        assertEquals("NPC", mara.type());
        assertEquals("active", mara.attributes().get("fm_status"));
        assertEquals("Trusted", mara.attributes().get("field_reputation"));

        GraphEntity harbor = findEntityByLabel(graph, "Saltglass Harbor").orElseThrow();
        assertEquals("LOCATION", harbor.type());

        GraphEntity guild = findEntityByLabel(graph, "Dockmasters Guild").orElseThrow();
        assertEquals("OBSIDIAN_NOTE", guild.type());
        assertEquals(Boolean.TRUE, guild.attributes().get("unresolved"));

        GraphEntity tobin = findEntityByLabel(graph, "Tobin Vance").orElseThrow();
        GraphEntity clue = findEntityByLabel(graph, "Forged customs seal").orElseThrow();
        assertEquals("CANVAS_NODE", clue.type());

        // Verify typed frontmatter relations (Relations plugin style)
        assertTrue(hasRelation(graph, mara.id(), guild.id(), "FACTION"),
                "Expected FACTION edge from frontmatter");
        assertTrue(hasRelation(graph, mara.id(), tobin.id(), "ALLIES"),
                "Expected ALLIES edge from frontmatter list");

        // Verify Dataview inline field typed edge & body wikilink edge
        assertTrue(hasRelation(graph, mara.id(), harbor.id(), "LOCATED_IN"),
                "Expected LOCATED_IN edge from Dataview inline field");
        assertTrue(hasRelation(graph, mara.id(), harbor.id(), "LINKS_TO"),
                "Expected LINKS_TO edge from body wikilink");

        // Verify alias resolution: Harbor links to [[Mara]] -> resolves to Captain Mara entity!
        assertTrue(hasRelation(graph, harbor.id(), mara.id(), "LINKS_TO"),
                "Expected [[Mara]] alias to resolve to Captain Mara entity");

        // Verify Canvas edges
        assertTrue(hasRelation(graph, mara.id(), clue.id(), "FOUND_EVIDENCE"),
                "Expected labeled Canvas edge FOUND_EVIDENCE");
        assertTrue(hasRelation(graph, clue.id(), harbor.id(), "CANVAS_LINK"),
                "Expected unlabeled Canvas edge CANVAS_LINK");

        // Verify code-fenced wikilinks and binary embeds are excluded
        assertTrue(findEntityByLabel(graph, "Not A Real Link Inside Code").isEmpty(),
                "Should ignore wikilinks inside fenced code blocks");
        assertTrue(findEntityByLabel(graph, "harbor-map.png").isEmpty(),
                "Should ignore binary/image embeds");
    }

    private static ObsidianVaultGraphExtractor.CrawledDocument crawledDoc(
            UnifiedGraph graph, String docId, String relativePath, Path file) {
        String docNodeId = "document:" + docId;
        graph.addEntity(GraphEntity.builder(docNodeId).type("DOCUMENT").label(relativePath).build());
        ObjectNode row = JSON.createObjectNode();
        row.put("documentId", docId);
        row.put("relativePath", relativePath);
        row.put("title", file.getFileName().toString());
        row.put("source", file.toAbsolutePath().toString());
        return new ObsidianVaultGraphExtractor.CrawledDocument(docId, docNodeId, row);
    }

    private static Optional<GraphEntity> findEntityByLabel(UnifiedGraph graph, String label) {
        return graph.entities().stream()
                .filter(entity -> label.equals(entity.label()))
                .findFirst();
    }

    private static boolean hasRelation(UnifiedGraph graph, String sourceId, String targetId, String type) {
        return graph.relations().stream()
                .anyMatch(rel -> sourceId.equals(rel.sourceId())
                        && targetId.equals(rel.targetId())
                        && type.equals(rel.type()));
    }
}
