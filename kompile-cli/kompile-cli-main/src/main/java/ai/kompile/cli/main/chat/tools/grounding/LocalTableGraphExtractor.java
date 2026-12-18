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

import ai.kompile.graph.reasoning.model.GraphEntity;
import ai.kompile.graph.reasoning.model.GraphRelation;
import ai.kompile.graph.reasoning.unified.UnifiedGraph;
import com.fasterxml.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic, zero-LLM tabular graph extractor for crawled Markdown, text, CSV, and TSV files.
 *
 * <p>Projects structured Markdown pipe tables (and delimited CSV/TSV files) into first-class
 * {@code TABLE} entities and typed row-member entities marked with {@code tableMember=true},
 * {@code memberType}, and {@code schema.parentType="TABLE_ROW"} so
 * {@code TableMemberOntologyBridge} materializes OWL type memberships and {@code graph_aggregate}
 * can execute exact numeric rollups ({@code SUM}, {@code COUNT}, {@code AVG}, {@code MIN},
 * {@code MAX}) with optional attribute filtering.</p>
 *
 * <p>Grand-total / subtotal rows (first key cell starting with {@code total} or {@code subtotal})
 * are excluded so aggregations never double-count summary rows.</p>
 */
public final class LocalTableGraphExtractor {

    private static final int MAX_TABLES_PER_DOC = 128;
    private static final int MAX_ROWS_PER_TABLE = 250;
    private static final int MAX_FILE_BYTES = 8 * 1024 * 1024;
    private static final Pattern HEADING_RE = Pattern.compile("^#{1,6}\\s+(.+?)\\s*$");
    private static final Pattern NUMERIC_RE = Pattern.compile(
            "^[$€£¥]?\\s*\\(?\\s*[-+]?\\s*[$€£¥]?\\s*[-+]?\\s*[0-9]{1,3}(?:,[0-9]{3})*(?:\\.[0-9]+)?\\s*%?\\s*\\)?$"
                    + "|^[$€£¥]?\\s*\\(?\\s*[-+]?\\s*[$€£¥]?\\s*[-+]?\\s*[0-9]+(?:\\.[0-9]+)?\\s*%?\\s*\\)?$");
    private static final Set<String> SUMMARY_ROW_PREFIXES = Set.of(
            "total", "grand total", "subtotal", "sub-total", "all total", "net total");

    private LocalTableGraphExtractor() {
    }

    public record ExtractionSummary(int tablesExtracted, int rowsExtracted, int relationsAdded) {
        public static final ExtractionSummary EMPTY = new ExtractionSummary(0, 0, 0);
    }

    public static ExtractionSummary enrichGraph(
            UnifiedGraph graph,
            Path projectRoot,
            String knowledgeBaseId,
            List<ObsidianVaultGraphExtractor.CrawledDocument> documents) {
        if (graph == null || documents == null || documents.isEmpty()) {
            return ExtractionSummary.EMPTY;
        }
        int tablesExtracted = 0;
        int rowsExtracted = 0;
        int relationsAdded = 0;

        for (ObsidianVaultGraphExtractor.CrawledDocument doc : documents) {
            if (doc == null || doc.row() == null) continue;
            List<Path> candidates = resolveReadableFiles(projectRoot, doc.row());
            if (candidates.isEmpty()) continue;
            try {
                Path readable = null;
                List<ParsedTable> tables = List.of();
                String docTitle = firstNonBlank(
                        doc.row().path("title").asText(null),
                        candidates.get(0).getFileName().toString(),
                        doc.documentId());
                for (Path candidate : candidates) {
                    if (!Files.isRegularFile(candidate) || Files.size(candidate) > MAX_FILE_BYTES) continue;
                    String content = Files.readString(candidate, StandardCharsets.UTF_8);
                    if (content.isBlank()) continue;
                    List<ParsedTable> parsed = parseMarkdownTables(content, docTitle);
                    if (parsed.isEmpty()) {
                        parsed = parseDashedFixedWidthTables(content, docTitle);
                    }
                    if (parsed.isEmpty()) {
                        String lower = candidate.getFileName().toString().toLowerCase(Locale.ROOT);
                        if (lower.endsWith(".csv") || lower.endsWith(".tsv")) {
                            ParsedTable delimited = parseDelimitedTable(content, docTitle, lower.endsWith(".tsv") ? '\t' : ',');
                            if (delimited != null) {
                                parsed = List.of(delimited);
                            }
                        }
                    }
                    if (!parsed.isEmpty()) {
                        readable = candidate;
                        tables = parsed;
                        break;
                    }
                }
                if (tables.isEmpty() || readable == null) continue;

                int tableIdx = 0;
                Set<String> seenTableNames = new LinkedHashSet<>();
                for (ParsedTable table : tables) {
                    if (tableIdx >= MAX_TABLES_PER_DOC) break;
                    if (table.headers().size() < 2 || table.rows().isEmpty()) continue;
                    tableIdx++;

                    String baseName = table.title().isBlank() ? docTitle + " #" + tableIdx : table.title();
                    String tableName = seenTableNames.add(baseName.toLowerCase(Locale.ROOT))
                            ? baseName
                            : baseName + " #" + tableIdx;
                    String memberType = deriveMemberType(tableName, doc.documentId(), tableIdx);
                    List<String> colKeys = normalizeColumnKeys(table.headers());

                    // Identify numeric columns and materialize non-summary data rows.
                    LinkedHashSet<String> numericCols = new LinkedHashSet<>();
                    List<Map<String, Object>> rowAttrList = new ArrayList<>();
                    List<String> rowLabels = new ArrayList<>();

                    int rowCount = 0;
                    for (List<String> rawRow : table.rows()) {
                        if (rowCount >= MAX_ROWS_PER_TABLE) break;
                        String primaryCell = firstNonEmptyCell(rawRow);
                        if (primaryCell.isEmpty() || isSummaryRow(primaryCell)) continue;

                        Map<String, Object> attrs = new LinkedHashMap<>();
                        attrs.put("tableMember", true);
                        attrs.put("memberType", memberType);
                        attrs.put("tableName", tableName);
                        attrs.put("schema.parentType", "TABLE_ROW");
                        attrs.put("documentId", doc.documentId());
                        attrs.put("knowledgeBaseId", knowledgeBaseId);
                        attrs.put("rowIndex", rowCount);
                        attrs.put("provenance", "local-table-extractor");

                        for (int c = 0; c < colKeys.size(); c++) {
                            String cell = c < rawRow.size() ? rawRow.get(c).trim() : "";
                            if (cell.isEmpty()) continue;
                            String colKey = colKeys.get(c);
                            Double parsedNum = parseNumericCell(cell);
                            if (parsedNum != null) {
                                attrs.put(colKey, parsedNum);
                                numericCols.add(colKey);
                            } else {
                                attrs.put(colKey, cell);
                            }
                        }
                        rowAttrList.add(attrs);
                        rowLabels.add(buildRowLabel(rawRow, primaryCell, rowCount));
                        rowCount++;
                    }
                    if (rowAttrList.isEmpty()) continue;

                    String tableEntityId = "table:" + stableId(knowledgeBaseId + "\n" + doc.documentId() + "\n" + tableIdx);
                    Map<String, Object> tableAttrs = new LinkedHashMap<>();
                    tableAttrs.put("tableName", tableName);
                    tableAttrs.put("memberType", memberType);
                    tableAttrs.put("rowCount", rowAttrList.size());
                    tableAttrs.put("columns", colKeys);
                    tableAttrs.put("numericColumns", List.copyOf(numericCols));
                    tableAttrs.put("documentId", doc.documentId());
                    tableAttrs.put("knowledgeBaseId", knowledgeBaseId);
                    tableAttrs.put("provenance", "local-table-extractor");

                    graph.addEntity(GraphEntity.builder(tableEntityId)
                            .type("TABLE")
                            .label(tableName)
                            .tag("table")
                            .attributes(tableAttrs)
                            .build());
                    tablesExtracted++;

                    if (doc.documentNodeId() != null && !doc.documentNodeId().isBlank()) {
                        addRelation(graph, doc.documentNodeId(), tableEntityId, "CONTAINS_TABLE",
                                Map.of("tableName", tableName, "memberType", memberType));
                        relationsAdded++;
                    }

                    for (int i = 0; i < rowAttrList.size(); i++) {
                        String rowId = "table-row:" + stableId(tableEntityId + "\n" + i);
                        graph.addEntity(GraphEntity.builder(rowId)
                                .type(memberType)
                                .label(rowLabels.get(i))
                                .tag("table-member")
                                .attributes(rowAttrList.get(i))
                                .build());
                        rowsExtracted++;
                        addRelation(graph, tableEntityId, rowId, "CONTAINS_ROW",
                                Map.of("rowIndex", i));
                        relationsAdded++;
                    }
                }
            } catch (Exception ignored) {
                // Best-effort deterministic table extraction; never fail the crawl.
            }
        }
        return new ExtractionSummary(tablesExtracted, rowsExtracted, relationsAdded);
    }

    /** Parse formatted numbers (currency, commas, accounting parentheses, Unicode minus, percentages) into a Double. */
    public static Double parseNumericCell(String raw) {
        if (raw == null) return null;
        String trimmed = raw.replace('\u2212', '-').replace('\u2013', '-').trim();
        if (trimmed.isEmpty() || trimmed.length() > 32) return null;
        if (!NUMERIC_RE.matcher(trimmed).matches()) return null;

        boolean accountingNegative = (trimmed.startsWith("(") && trimmed.endsWith(")"))
                || (trimmed.length() > 2 && "$€£¥".indexOf(trimmed.charAt(0)) >= 0
                        && trimmed.substring(1).trim().startsWith("(") && trimmed.endsWith(")"));
        String cleaned = trimmed;
        if (accountingNegative) {
            int lp = cleaned.indexOf('(');
            int rp = cleaned.lastIndexOf(')');
            cleaned = cleaned.substring(lp + 1, rp).trim();
        }
        cleaned = cleaned.replace(",", "")
                .replace("$", "")
                .replace("€", "")
                .replace("£", "")
                .replace("¥", "")
                .replace("%", "")
                .replaceAll("\\s+", "")
                .trim();
        if (cleaned.isEmpty()) return null;
        try {
            double val = Double.parseDouble(cleaned);
            if (!Double.isFinite(val)) return null;
            return accountingNegative ? -Math.abs(val) : val;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    static List<ParsedTable> parseMarkdownTables(String markdown, String fallbackTitle) {
        List<ParsedTable> result = new ArrayList<>();
        String[] lines = markdown.split("\\R");
        boolean inFence = false;
        String currentHeading = fallbackTitle;

        int i = 0;
        while (i < lines.length) {
            String trimmed = lines[i].trim();
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                inFence = !inFence;
                i++;
                continue;
            }
            if (inFence) {
                i++;
                continue;
            }
            Matcher hm = HEADING_RE.matcher(trimmed);
            if (hm.matches()) {
                String h = hm.group(1).trim();
                if (!h.isEmpty()) {
                    currentHeading = h;
                }
                i++;
                continue;
            }
            if (looksLikePipeRow(trimmed) && i + 1 < lines.length && isSeparatorRow(lines[i + 1].trim())) {
                List<String> headers = splitPipeRow(trimmed);
                List<List<String>> rows = new ArrayList<>();
                i += 2;
                while (i < lines.length) {
                    String rowLine = lines[i].trim();
                    if (!looksLikePipeRow(rowLine)) break;
                    if (!isSeparatorRow(rowLine)) {
                        List<String> cells = splitPipeRow(rowLine);
                        if (!cells.isEmpty()) rows.add(cells);
                    }
                    i++;
                }
                if (headers.size() >= 2 && !rows.isEmpty()) {
                    result.add(new ParsedTable(currentHeading, headers, rows));
                }
                continue;
            }
            i++;
        }
        return result;
    }

    private static final Pattern DASH_RULE_RE = Pattern.compile("^[-=]{8,}$");
    private static final Pattern WIDE_COL_SPLIT_RE = Pattern.compile("\\s{2,}");

    /**
     * Parse ASCII dashed-rule fixed-width tables common in U.S. Treasury Bulletins and SEC filings:
     * a top dashed border, a header line split by 2+ spaces, a middle dashed border, and body rows
     * until the closing dashed border.
     */
    static List<ParsedTable> parseDashedFixedWidthTables(String text, String fallbackTitle) {
        List<ParsedTable> result = new ArrayList<>();
        String[] lines = text.split("\\R");
        int i = 0;
        while (i + 3 < lines.length) {
            if (DASH_RULE_RE.matcher(lines[i].trim()).matches()
                    && DASH_RULE_RE.matcher(lines[i + 2].trim()).matches()) {
                List<String> headers = splitWideColumns(lines[i + 1]);
                if (headers.size() >= 2) {
                    String title = resolvePrecedingTableTitle(lines, i, fallbackTitle);
                    List<List<String>> rows = new ArrayList<>();
                    int j = i + 3;
                    while (j < lines.length) {
                        String trimmed = lines[j].trim();
                        if (DASH_RULE_RE.matcher(trimmed).matches()) {
                            j++;
                            break;
                        }
                        if (!trimmed.isEmpty()) {
                            List<String> cells = splitWideColumns(lines[j]);
                            if (cells.size() >= 2) {
                                rows.add(cells);
                            }
                        }
                        j++;
                    }
                    if (!rows.isEmpty()) {
                        result.add(new ParsedTable(title, headers, rows));
                    }
                    i = j;
                    continue;
                }
            }
            i++;
        }
        return result;
    }

    private static List<String> splitWideColumns(String line) {
        String trimmed = line == null ? "" : line.trim();
        if (trimmed.isEmpty()) return List.of();
        String[] parts = WIDE_COL_SPLIT_RE.split(trimmed);
        List<String> cells = new ArrayList<>(parts.length);
        for (String p : parts) {
            String cell = p.trim();
            if (!cell.isEmpty()) {
                cells.add(cell);
            }
        }
        return cells;
    }

    private static String resolvePrecedingTableTitle(String[] lines, int ruleIndex, String fallbackTitle) {
        for (int k = ruleIndex - 1; k >= Math.max(0, ruleIndex - 4); k--) {
            String t = lines[k].trim();
            if (t.isEmpty() || DASH_RULE_RE.matcher(t).matches()) continue;
            if (t.startsWith("(") && t.endsWith(")")) continue;
            return t;
        }
        return fallbackTitle;
    }

    private static ParsedTable parseDelimitedTable(String raw, String title, char delimiter) {
        String[] lines = raw.split("\\R");
        List<List<String>> all = new ArrayList<>();
        for (String line : lines) {
            if (line.isBlank()) continue;
            List<String> cells = splitDelimitedLine(line, delimiter);
            if (cells.size() >= 2) all.add(cells);
        }
        if (all.size() < 2) return null;
        return new ParsedTable(title, all.get(0), all.subList(1, all.size()));
    }

    private static List<String> splitDelimitedLine(String line, char delimiter) {
        List<String> cells = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (inQuotes) {
                if (c == '\\' && i + 1 < line.length() && line.charAt(i + 1) == '"') {
                    cur.append('"');
                    i++;
                } else if (c == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        cur.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    cur.append(c);
                }
            } else if (c == '"') {
                inQuotes = true;
            } else if (c == delimiter) {
                cells.add(cur.toString().trim());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        cells.add(cur.toString().trim());
        return cells;
    }

    private static boolean looksLikePipeRow(String trimmed) {
        return trimmed.startsWith("|") && trimmed.indexOf('|', 1) > 0;
    }

    private static boolean isSeparatorRow(String trimmed) {
        if (!trimmed.startsWith("|") || !trimmed.contains("-")) return false;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c != '|' && c != '-' && c != ':' && !Character.isWhitespace(c)) {
                return false;
            }
        }
        return true;
    }

    private static List<String> splitPipeRow(String trimmed) {
        String inner = trimmed;
        if (inner.startsWith("|")) inner = inner.substring(1);
        if (inner.endsWith("|")) inner = inner.substring(0, inner.length() - 1);
        String[] parts = inner.split("\\|", -1);
        List<String> cells = new ArrayList<>(parts.length);
        for (String p : parts) {
            String cleaned = p.replace("\\t", " ").replace("\\n", " ")
                    .replace('\t', ' ').replaceAll("\\s+", " ").trim();
            cells.add(cleaned);
        }
        return cells;
    }

    private static List<String> normalizeColumnKeys(List<String> headers) {
        List<String> keys = new ArrayList<>(headers.size());
        Map<String, Integer> seen = new LinkedHashMap<>();
        for (int i = 0; i < headers.size(); i++) {
            String base = headers.get(i).toLowerCase(Locale.ROOT)
                    .replaceAll("[^a-z0-9]+", "_")
                    .replaceAll("^_+|_+$", "");
            if (base.isEmpty()) base = "col_" + (i + 1);
            int count = seen.getOrDefault(base, 0);
            seen.put(base, count + 1);
            keys.add(count == 0 ? base : base + "_" + (count + 1));
        }
        return keys;
    }

    private static String deriveMemberType(String tableName, String documentId, int tableIdx) {
        String clean = tableName.replaceAll("\\([^)]*\\)", " ").trim();
        String stem = clean.toUpperCase(Locale.ROOT)
                .replaceAll("[^A-Z0-9]+", "_")
                .replaceAll("^_+|_+$", "");
        if (stem.isEmpty()) {
            stem = documentId.toUpperCase(Locale.ROOT)
                    .replaceAll("[^A-Z0-9]+", "_")
                    .replaceAll("^_+|_+$", "");
        }
        if (stem.length() > 36) stem = stem.substring(0, 36).replaceAll("_+$", "");
        if (stem.isEmpty()) stem = "TABLE_" + tableIdx;
        return stem.endsWith("_ROW") ? stem : stem + "_ROW";
    }

    private static String firstNonEmptyCell(List<String> row) {
        for (String cell : row) {
            if (cell != null && !cell.isBlank()) return cell.trim();
        }
        return "";
    }

    private static boolean isSummaryRow(String firstCell) {
        String lower = firstCell.toLowerCase(Locale.ROOT).trim();
        for (String prefix : SUMMARY_ROW_PREFIXES) {
            if (lower.equals(prefix) || lower.startsWith(prefix + " ") || lower.startsWith(prefix + ":")) {
                return true;
            }
        }
        return false;
    }

    private static String buildRowLabel(List<String> row, String primaryCell, int rowIndex) {
        StringBuilder sb = new StringBuilder(primaryCell);
        if (row.size() >= 2 && row.get(1) != null && !row.get(1).isBlank()
                && !row.get(1).trim().equals(primaryCell)) {
            sb.append(" — ").append(row.get(1).trim());
        }
        String label = sb.toString();
        if (label.length() > 80) label = label.substring(0, 77) + "...";
        return label.isEmpty() ? "Row " + (rowIndex + 1) : label;
    }

    private static final Set<String> RAW_TEXT_EXTENSIONS = Set.of(
            ".txt", ".md", ".markdown", ".csv", ".tsv", ".rst", ".org", ".adoc");

    private static List<Path> resolveReadableFiles(Path projectRoot, JsonNode document) {
        LinkedHashSet<Path> ordered = new LinkedHashSet<>();
        List<Path> rawFirst = new ArrayList<>();
        List<Path> fallback = new ArrayList<>();
        for (String field : List.of("source", "relativePath", "markdownPath")) {
            String val = document.path(field).asText("").trim();
            if (val.isEmpty()) continue;
            Path p = Path.of(val);
            if (!p.isAbsolute() && projectRoot != null) {
                p = projectRoot.resolve(p).normalize();
            }
            if (!Files.isRegularFile(p)) continue;
            String lower = p.getFileName().toString().toLowerCase(Locale.ROOT);
            boolean isRawText = RAW_TEXT_EXTENSIONS.stream().anyMatch(lower::endsWith);
            if (!"markdownPath".equals(field) && isRawText) {
                rawFirst.add(p);
            } else {
                fallback.add(p);
            }
        }
        ordered.addAll(rawFirst);
        ordered.addAll(fallback);
        return List.copyOf(ordered);
    }

    private static void addRelation(
            UnifiedGraph graph, String sourceId, String targetId, String type, Map<String, Object> attrs) {
        String id = "rel:" + stableId(sourceId + "\n" + type + "\n" + targetId);
        if (graph.relation(id).isEmpty()) {
            graph.addRelation(GraphRelation.builder(id, sourceId, targetId)
                    .type(type)
                    .weight(1.0)
                    .confidence(1.0)
                    .directed(true)
                    .attributes(attrs)
                    .build());
        }
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return "";
    }

    private static String stableId(String raw) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                hex.append(String.format(Locale.ROOT, "%02x", hash[i]));
            }
            return hex.toString();
        } catch (Exception e) {
            return Integer.toHexString(raw.hashCode());
        }
    }

    record ParsedTable(String title, List<String> headers, List<List<String>> rows) {
    }
}
