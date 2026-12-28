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

import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.cli.main.chat.tools.ToolContext;
import ai.kompile.cli.main.chat.tools.ToolRegistry;
import ai.kompile.cli.main.chat.tools.ToolResult;
import ai.kompile.graph.reasoning.mebn.type.owl.OwlOntology;
import ai.kompile.graph.reasoning.mebn.type.owl.TableMemberOntologyBridge;
import ai.kompile.graph.reasoning.model.GraphEntity;
import ai.kompile.graph.reasoning.unified.UnifiedGraph;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TemporaryUserHome
class LocalTableGraphExtractorTest {

    @TempDir
    Path projectRoot;

    private ObjectMapper mapper;
    private ToolContext context;

    @BeforeEach
    void setUp() {
        mapper = new ObjectMapper();
        AgentConfig agent = AgentConfig.builder("table-graph-worker")
                .enabledTools(Set.of("*"))
                .build();
        PermissionService permissions = new PermissionService();
        for (String tool : Set.of("graph_aggregate", "graph_search")) {
            permissions.setUserOverride(tool, PermissionService.PermissionLevel.ALLOW);
        }
        context = new ToolContext("local-table-test", agent, permissions, projectRoot, new ToolRegistry(mapper));
    }

    @Test
    void markdownTableProjectsTableRowsAndSupportsFilteredGraphAggregateCount() throws Exception {
        StringBuilder md = new StringBuilder();
        md.append("# Sky Track Cycling\n\n");
        md.append("| Date | Event | Location | Placing |\n");
        md.append("| --- | --- | --- | --- |\n");
        for (int i = 1; i <= 17; i++) {
            md.append("| 2009-0").append((i % 9) + 1).append(" | Keirin ").append(i).append(" | Manchester | 1 |\n");
        }
        for (int i = 1; i <= 3; i++) {
            md.append("| 2010-0").append(i).append(" | Sprint ").append(i).append(" | Copenhagen | 2 |\n");
        }

        Path mdPath = projectRoot.resolve("corpus/sky_track_cycling.md");
        Files.createDirectories(mdPath.getParent());
        Files.writeString(mdPath, md.toString(), StandardCharsets.UTF_8);

        UnifiedGraph graph = new UnifiedGraph().graphId("local:test:wtq-tables");
        List<ObsidianVaultGraphExtractor.CrawledDocument> docs = List.of(
                crawledDoc(graph, "doc-sky", "corpus/sky_track_cycling.md", mdPath));

        LocalTableGraphExtractor.ExtractionSummary summary =
                LocalTableGraphExtractor.enrichGraph(graph, projectRoot, "wtq-tables", docs);
        assertEquals(1, summary.tablesExtracted());
        assertEquals(20, summary.rowsExtracted());
        assertEquals(21, summary.relationsAdded()); // 1 CONTAINS_TABLE + 20 CONTAINS_ROW

        OwlOntology ontology = TableMemberOntologyBridge.ontologyFromGraph(graph);
        TableMemberOntologyBridge.materializeInferredTypes(graph, ontology);

        Path graphPath = projectRoot.resolve("data/crawls/wtq-tables/graph.kgraph");
        Files.createDirectories(graphPath.getParent());
        graph.save(graphPath);

        LocalProjectGraphBackend backend = new LocalProjectGraphBackend(mapper);

        // 1. Query by specific member type with capitalized filter key ("Placing" -> "placing")
        ObjectNode byMemberType = mapper.createObjectNode()
                .put("root_type", "SKY_TRACK_CYCLING_ROW")
                .put("aggregation", "COUNT")
                .put("knowledgeBase", "wtq-tables");
        byMemberType.putObject("filters").put("Placing", "1");
        ToolResult res1 = backend.executeOfflineTool("graph_aggregate", byMemberType, context);
        assertFalse(res1.isError(), res1.getOutput());
        JsonNode json1 = mapper.readTree(res1.getOutput());
        assertEquals(17.0, json1.path("total").asDouble(), 1e-6);
        assertEquals(17, json1.path("matchedNodeCount").asInt());

        // 2. Query via OWL supertype TABLE_ROW with table_name substring + filter
        ObjectNode bySuperType = mapper.createObjectNode()
                .put("root_type", "TABLE_ROW")
                .put("table_name", "Sky Track")
                .put("aggregation", "COUNT")
                .put("group_by_subtype", true)
                .put("knowledgeBase", "wtq-tables");
        bySuperType.putObject("filters").put("placing", "2");
        ToolResult res2 = backend.executeOfflineTool("graph_aggregate", bySuperType, context);
        assertFalse(res2.isError(), res2.getOutput());
        JsonNode json2 = mapper.readTree(res2.getOutput());
        assertEquals(3.0, json2.path("total").asDouble(), 1e-6);
        assertEquals(3.0, json2.path("perSubtypeBreakdown").path("SKY_TRACK_CYCLING_ROW").asDouble(), 1e-6);
    }

    @Test
    void financialTableParsesCurrencyAndAccountingNegativesAndExcludesSummaryRows() throws Exception {
        String md = """
                ## PNC Loans Held For Sale
                | Category | December 31 2013 | December 31 2012 |
                |---|---|---|
                | Commercial mortgages at fair value | $ 586 | $ 772 |
                | Commercial mortgages lower of cost | 281 | 620 |
                | Total commercial mortgages | 867 | 1,392 |
                | Valuation adjustment | (100) | (50) |
                | Total | $ 767 | $ 1,342 |
                """;
        Path mdPath = projectRoot.resolve("corpus/pnc_loans.md");
        Files.createDirectories(mdPath.getParent());
        Files.writeString(mdPath, md, StandardCharsets.UTF_8);

        UnifiedGraph graph = new UnifiedGraph().graphId("local:test:finqa");
        LocalTableGraphExtractor.ExtractionSummary summary = LocalTableGraphExtractor.enrichGraph(
                graph, projectRoot, "finqa", List.of(crawledDoc(graph, "doc-pnc", "corpus/pnc_loans.md", mdPath)));

        // Total commercial mortgages & Total must both be excluded -> 3 data rows
        assertEquals(1, summary.tablesExtracted());
        assertEquals(3, summary.rowsExtracted());

        TableMemberOntologyBridge.materializeInferredTypes(graph, TableMemberOntologyBridge.ontologyFromGraph(graph));
        Path graphPath = projectRoot.resolve("data/crawls/finqa/graph.kgraph");
        Files.createDirectories(graphPath.getParent());
        graph.save(graphPath);

        LocalProjectGraphBackend backend = new LocalProjectGraphBackend(mapper);
        ObjectNode sumReq = mapper.createObjectNode()
                .put("root_type", "TABLE_ROW")
                .put("table_name", "PNC Loans")
                .put("numeric_attribute", "December 31 2013")
                .put("aggregation", "SUM")
                .put("knowledgeBase", "finqa");
        ToolResult sumRes = backend.executeOfflineTool("graph_aggregate", sumReq, context);
        assertFalse(sumRes.isError(), sumRes.getOutput());
        // 586 + 281 + (-100) = 767
        assertEquals(767.0, mapper.readTree(sumRes.getOutput()).path("total").asDouble(), 1e-6);

        ObjectNode minReq = sumReq.deepCopy().put("aggregation", "MIN");
        ToolResult minRes = backend.executeOfflineTool("graph_aggregate", minReq, context);
        assertEquals(-100.0, mapper.readTree(minRes.getOutput()).path("total").asDouble(), 1e-6);
    }

    @Test
    void dashedFixedWidthTreasuryBulletinTablesSupportExactAverageAndSum() throws Exception {
        String bulletin = """
                U.S. TREASURY BULLETIN — JUNE 1955 ISSUE

                Table 1. Federal Budget Receipts and Expenditures, Fiscal Year 1955
                (In millions of dollars)
                ------------------------------------------------------------------
                Category                                              FY 1955
                ------------------------------------------------------------------
                Budget Receipts:
                  Individual Income Taxes                              29,984
                  Corporation Income Taxes                             18,265
                  Total Net Budget Receipts                            48,249
                ------------------------------------------------------------------

                Table 3. Computed Average Interest Rate on Interest-Bearing Public Debt
                (Percent per annum at fiscal year-end)
                ------------------------------------------------------------------
                Fiscal Year-End                               Average Interest Rate
                ------------------------------------------------------------------
                June 30, 1952 (FY 1952)                                      2.329%
                June 30, 1953 (FY 1953)                                      2.438%
                June 30, 1954 (FY 1954)                                      2.342%
                June 30, 1955 (FY 1955)                                      2.351%
                ------------------------------------------------------------------
                """;
        Path txtPath = projectRoot.resolve("corpus/treasury_bulletin_1955_06.txt");
        Files.createDirectories(txtPath.getParent());
        Files.writeString(txtPath, bulletin, StandardCharsets.UTF_8);

        Path collapsedMd = projectRoot.resolve("data/markdown/treasury_bulletin_1955_06.txt.md");
        Files.createDirectories(collapsedMd.getParent());
        Files.writeString(collapsedMd, bulletin.replaceAll(" {2,}", " "), StandardCharsets.UTF_8);

        UnifiedGraph graph = new UnifiedGraph().graphId("local:test:treasury");
        ObsidianVaultGraphExtractor.CrawledDocument doc =
                crawledDoc(graph, "doc-tb55", "corpus/treasury_bulletin_1955_06.txt", txtPath);
        ((ObjectNode) doc.row()).put("markdownPath", collapsedMd.toAbsolutePath().toString());
        LocalTableGraphExtractor.ExtractionSummary summary = LocalTableGraphExtractor.enrichGraph(
                graph, projectRoot, "treasury", List.of(doc));

        assertEquals(2, summary.tablesExtracted());
        // Table 1: 2 data rows (Total Net Budget Receipts excluded, "Budget Receipts:" skipped); Table 3: 4 data rows
        assertEquals(6, summary.rowsExtracted());

        TableMemberOntologyBridge.materializeInferredTypes(graph, TableMemberOntologyBridge.ontologyFromGraph(graph));
        Path graphPath = projectRoot.resolve("data/crawls/treasury/graph.kgraph");
        Files.createDirectories(graphPath.getParent());
        graph.save(graphPath);

        LocalProjectGraphBackend backend = new LocalProjectGraphBackend(mapper);
        ObjectNode avgReq = mapper.createObjectNode()
                .put("root_type", "TABLE_ROW")
                .put("table_name", "Computed Average Interest Rate")
                .put("numeric_attribute", "Average Interest Rate")
                .put("aggregation", "AVG")
                .put("knowledgeBase", "treasury");
        ToolResult avgRes = backend.executeOfflineTool("graph_aggregate", avgReq, context);
        assertFalse(avgRes.isError(), avgRes.getOutput());
        assertEquals(2.365, mapper.readTree(avgRes.getOutput()).path("total").asDouble(), 1e-6);

        ObjectNode sumReq = mapper.createObjectNode()
                .put("root_type", "TABLE_ROW")
                .put("table_name", "Federal Budget Receipts")
                .put("numeric_attribute", "FY 1955")
                .put("aggregation", "SUM")
                .put("knowledgeBase", "treasury");
        ToolResult sumRes = backend.executeOfflineTool("graph_aggregate", sumReq, context);
        assertFalse(sumRes.isError(), sumRes.getOutput());
        assertEquals(48249.0, mapper.readTree(sumRes.getOutput()).path("total").asDouble(), 1e-6);
    }

    @Test
    void parseNumericCellHandlesFormattingAndRejectsNonNumbers() {
        assertEquals(62128.0, LocalTableGraphExtractor.parseNumericCell("$62,128"), 1e-9);
        assertEquals(-4017.0, LocalTableGraphExtractor.parseNumericCell("(4,017)"), 1e-9);
        assertEquals(-4180.5, LocalTableGraphExtractor.parseNumericCell("($4,180.50)"), 1e-9);
        assertEquals(-4180.5, LocalTableGraphExtractor.parseNumericCell("$(4,180.50)"), 1e-9);
        assertEquals(-1234.5, LocalTableGraphExtractor.parseNumericCell("$-1,234.50"), 1e-9);
        assertEquals(-987.25, LocalTableGraphExtractor.parseNumericCell("\u2212987.25"), 1e-9);
        assertEquals(2.351, LocalTableGraphExtractor.parseNumericCell("2.351%"), 1e-9);
        assertNull(LocalTableGraphExtractor.parseNumericCell("2009-01-15"));
        assertNull(LocalTableGraphExtractor.parseNumericCell("United Kingdom"));
        assertNotNull(LocalTableGraphExtractor.parseNumericCell(" 0 "));
    }

    @Test
    void extractsMoreThanSixteenTablesAndCleansEscapedCellTabs(@TempDir Path tmp) throws Exception {
        StringBuilder md = new StringBuilder("# Large SEC 10-K Filing\n\n");
        for (int t = 1; t <= 22; t++) {
            md.append("## Schedule ").append(t).append("\n")
              .append("| Line\\tItem | FY\\t2024 |\n")
              .append("| :--- | :--- |\n")
              .append("| Revenue\\tSegment ").append(t).append(" | $").append(t * 100).append(" |\n\n");
        }
        Path file = tmp.resolve("large-10k.md");
        Files.writeString(file, md.toString());
        UnifiedGraph graph = new UnifiedGraph().graphId("test:large10k");
        LocalTableGraphExtractor.ExtractionSummary summary = LocalTableGraphExtractor.enrichGraph(
                graph, tmp, "sec-kb", List.of(crawledDoc(graph, "doc-10k", "large-10k.md", file)));
        assertEquals(22, summary.tablesExtracted(), "All 22 SEC 10-K tables must be extracted (beyond prior 16-table cap)");
        assertEquals(22, summary.rowsExtracted());
        boolean foundCleanRow = graph.entities().stream()
                .filter(e -> Boolean.TRUE.equals(e.attributes().get("tableMember")))
                .anyMatch(e -> "Revenue Segment 22".equals(e.attributes().get("line_item"))
                        && Double.valueOf(2200.0).equals(e.attributes().get("fy_2024")));
        assertTrue(foundCleanRow, "Table #22 must have clean column keys and numeric attributes after unescaping \\t");

        // Regression test for Fix #17A: materializeEntityChunkLinks must NOT cross-product
        // TABLE / TABLE_ROW entities with all document chunks (O(rows * chunks) OOM on large 10-Ks).
        for (int c = 0; c < 40; c++) {
            graph.addEntity(GraphEntity.builder("chunk:c" + c)
                    .type("CHUNK")
                    .label("Chunk " + c)
                    .attribute("documentId", "doc-10k")
                    .attribute("content", c == 7 ? "Visa Inc reported revenue growth." : "Generic filing prose " + c)
                    .build());
        }
        graph.addEntity(GraphEntity.builder("entity:visa")
                .type("ORGANIZATION")
                .label("Visa Inc")
                .attribute("documentId", "doc-10k")
                .build());
        int linksAdded = LocalGraphEnhancedDispatcher.materializeEntityChunkLinks(graph, "sec-kb");
        assertEquals(1, linksAdded, "Only the matching semantic entity chunk should link; TABLE/TABLE_ROW must never fan out across all 40 chunks");
    }

    private ObsidianVaultGraphExtractor.CrawledDocument crawledDoc(
            UnifiedGraph graph, String docId, String relativePath, Path file) {
        String docNodeId = "document:" + docId;
        graph.addEntity(GraphEntity.builder(docNodeId).type("DOCUMENT").label(relativePath).build());
        ObjectNode row = mapper.createObjectNode();
        row.put("documentId", docId);
        row.put("relativePath", relativePath);
        row.put("title", file.getFileName().toString());
        row.put("source", file.toAbsolutePath().toString());
        return new ObsidianVaultGraphExtractor.CrawledDocument(docId, docNodeId, row);
    }
}
