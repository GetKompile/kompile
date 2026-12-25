/*
 *   Copyright 2026 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.common.chat.vcc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * View-oriented Conversation Compiler (VCC — arXiv:2603.29678).
 * <p>
 * Compiles a structured agent conversation trace through a four-stage compiler pipeline:
 * <ol>
 *   <li><b>Lexing &amp; preprocessing:</b> sanitizes ANSI/control sequences, recovers raw source
 *       from Read-tool line-number prefixes, merges split assistant records, formats JSON tool
 *       arguments into block-indented YAML-like text, and splits chains on compaction boundaries.</li>
 *   <li><b>Typed IR parsing:</b> produces {@link VccIrNode} nodes with semantic types, section
 *       indices, block indices, searchability flags, and one-line tool summaries.</li>
 *   <li><b>Single-pass line assignment:</b> assigns deterministic 1-based line ranges
 *       {@code [startLine, endLine]} once before any lowering pass.</li>
 *   <li><b>View lowering &amp; emission:</b> projects the shared IR into three views sharing one
 *       coordinate system:
 *       <ul>
 *         <li><b>Full view ({@code V_full}):</b> lossless verbatim transcript defining the line-number
 *             coordinate system.</li>
 *         <li><b>UI / brief view ({@code V_ui}):</b> user-perceived overview merging adjacent
 *             assistant turns, filtering harness XML and internal bookkeeping tools, and collapsing
 *             tool calls into one-line summaries with exact full-view line-range pointers
 *             {@code (ref:callStart-callEnd,resStart-resEnd)}.</li>
 *         <li><b>Adaptive view ({@code V_adapt}):</b> predicate-projected view preserving structural
 *             skeleton, semantic roles, and block-level line-range pointers in both document-oriented
 *             (temporal) and index-oriented (transposed) modalities.</li>
 *       </ul>
 *   </li>
 * </ol>
 */
public final class ViewOrientedConversationCompiler {

    public static final String SECTION_SEPARATOR = "══════════════════════════════";
    public static final int DEFAULT_TRUNCATE_TOKENS = 128;
    public static final int DEFAULT_TRUNCATE_USER_TOKENS = 256;

    private static final ObjectMapper SHARED_MAPPER = new ObjectMapper();

    private static final Pattern TOKEN_PATTERN = Pattern.compile(
            "[a-zA-Z]+|[0-9]+|[^\\sa-zA-Z0-9]|\\s+");
    private static final Pattern ANSI_PATTERN = Pattern.compile(
            "\\x1B(?:[@-Z\\\\-_]|\\[[0-?]*[ -/]*[@-~])");
    private static final Pattern CTRL_PATTERN = Pattern.compile(
            "[\\x00-\\x08\\x0B-\\x1F\\x7F-\\x9F]");

    private static final Pattern BRIEF_STRIP_XML = Pattern.compile(
            "<(ide_opened_file|ide_selection|system-reminder|command-message|"
                    + "kompile_reminders|kompile_compaction_reload|kompile_vcc_trace)>.*?</\\1>\\s*",
            Pattern.DOTALL);
    private static final Pattern BRIEF_UNWRAP_XML = Pattern.compile(
            "</?(?:command-name|command-args)>");
    private static final Pattern META_USER_PREFIX = Pattern.compile(
            "^\\s*<(?:task-notification|local-command-caveat|local-command-stdout|local-command-stderr)\\b");
    private static final Pattern SKILL_USER_PREFIX = Pattern.compile(
            "^Base directory for this skill:");

    private static final Set<String> BRIEF_HIDE_TOOLS = Set.of(
            "todowrite", "todoread", "todo_apply_batch", "toolsearch", "tool_search");

    private static final Set<String> BRIEF_HIDE_EXACT = Set.of(
            "Continue from where you left off.",
            "No response requested.");

    private static final Map<String, List<String>> TOOL_SUMMARY_FIELDS = Map.ofEntries(
            Map.entry("read", List.of("file_path", "path")),
            Map.entry("edit", List.of("file_path", "path")),
            Map.entry("write", List.of("file_path", "path")),
            Map.entry("edit_patch", List.of("file_path", "path")),
            Map.entry("glob", List.of("pattern", "path")),
            Map.entry("grep", List.of("pattern", "path")),
            Map.entry("list", List.of("path")),
            Map.entry("agent", List.of("description", "prompt")),
            Map.entry("task", List.of("description", "prompt")),
            Map.entry("skill", List.of("skill", "name")),
            Map.entry("webfetch", List.of("url")),
            Map.entry("websearch", List.of("query")),
            Map.entry("fetch_result", List.of("result_id")),
            Map.entry("transcript_search", List.of("action", "pattern", "session_id")),
            Map.entry("memory", List.of("action", "query", "file")),
            Map.entry("code_search", List.of("query", "symbol"))
    );

    private ViewOrientedConversationCompiler() {
    }

    /** Compile a single sequence of records (ignoring any embedded boundaries) into one compiled view. */
    public static CompiledConversation compile(List<VccRecord> records) {
        return compile(records, SHARED_MAPPER);
    }

    /** Compile a single sequence of records into one compiled view using the supplied ObjectMapper. */
    public static CompiledConversation compile(List<VccRecord> records, ObjectMapper mapper) {
        ObjectMapper effectiveMapper = mapper != null ? mapper : SHARED_MAPPER;
        List<VccRecord> safe = records == null ? List.of() : records;
        List<VccIrNode> ir = parse(safe, effectiveMapper);
        int totalLines = assignLines(ir);
        List<String> fullLines = emitFull(ir);
        return new CompiledConversation(ir, fullLines, totalLines);
    }

    /**
     * Split a trace at {@link VccRecord.Kind#COMPACT_BOUNDARY} records and compile each
     * chronological chain independently, matching VCC's multi-epoch compilation.
     */
    public static List<CompiledConversation> compileChains(List<VccRecord> records, ObjectMapper mapper) {
        if (records == null || records.isEmpty()) {
            return List.of();
        }
        List<List<VccRecord>> chains = new ArrayList<>();
        List<VccRecord> current = new ArrayList<>();
        for (VccRecord r : records) {
            if (r == null) continue;
            if (r.kind() == VccRecord.Kind.COMPACT_BOUNDARY) {
                if (!current.isEmpty()) {
                    chains.add(current);
                    current = new ArrayList<>();
                }
            } else {
                current.add(r);
            }
        }
        if (!current.isEmpty()) {
            chains.add(current);
        }
        List<CompiledConversation> compiled = new ArrayList<>(chains.size());
        for (List<VccRecord> chain : chains) {
            compiled.add(compile(chain, mapper));
        }
        return compiled;
    }

    // ------------------------------------------------------------------------
    // Stage 1 & 2: Parsing records into typed IR
    // ------------------------------------------------------------------------

    private static List<VccIrNode> parse(List<VccRecord> records, ObjectMapper mapper) {
        Map<String, String> tidToName = new HashMap<>();
        for (VccRecord r : records) {
            if (r != null && r.kind() == VccRecord.Kind.TOOL_CALL
                    && r.toolCallId() != null && !r.toolCallId().isEmpty()) {
                tidToName.put(r.toolCallId(), normalizeToolName(r.toolName()));
            }
        }

        List<VccIrNode> ir = new ArrayList<>();
        int sec = 0;
        int blk = 0;

        int i = 0;
        while (i < records.size()) {
            VccRecord r = records.get(i);
            if (r == null || r.kind() == VccRecord.Kind.COMPACT_BOUNDARY) {
                i++;
                continue;
            }

            if (r.kind() == VccRecord.Kind.SYSTEM) {
                String txt = sanitize(r.text());
                if (!txt.isEmpty()) {
                    emitSeparator(ir, sec);
                    emitHeader(ir, "[system]", sec);
                    ir.add(new VccIrNode(VccIrNode.NodeType.SYSTEM, splitLines(txt), true,
                            sec, blk++, null, null, null));
                    sec++;
                }
                i++;
            } else if (r.kind() == VccRecord.Kind.USER) {
                if (r.compactSummary()) {
                    int nLines = countLines(r.text());
                    emitSeparator(ir, sec);
                    emitHeader(ir, "[user]", sec);
                    ir.add(new VccIrNode(VccIrNode.NodeType.USER,
                            List.of("[compact summary — " + nLines + " lines]"),
                            false, sec, blk++, null, null, null));
                    sec++;
                    i++;
                    continue;
                }
                String txt = sanitize(r.text());
                List<String> attachments = r.attachments();
                if (!txt.isEmpty() || !attachments.isEmpty()) {
                    emitSeparator(ir, sec);
                    emitHeader(ir, "[user]", sec);
                    if (!txt.isEmpty()) {
                        ir.add(new VccIrNode(VccIrNode.NodeType.USER, splitLines(txt), true,
                                sec, blk++, null, null, null));
                    }
                    for (String att : attachments) {
                        String cleanAtt = sanitize(att);
                        if (!cleanAtt.isEmpty()) {
                            ir.add(new VccIrNode(VccIrNode.NodeType.ATTACHMENT, splitLines(cleanAtt), true,
                                    sec, blk++, null, null, null));
                        }
                    }
                    sec++;
                }
                i++;
            } else if (r.kind() == VccRecord.Kind.TOOL_RESULT || r.kind() == VccRecord.Kind.TOOL_ERROR) {
                boolean isErr = r.kind() == VccRecord.Kind.TOOL_ERROR;
                String toolId = r.toolCallId() != null ? r.toolCallId() : "";
                String name = r.toolName() != null && !r.toolName().isBlank()
                        ? normalizeToolName(r.toolName())
                        : tidToName.getOrDefault(toolId, "unknown");
                String shortTid = shortToolId(toolId);
                String role = isErr ? "tool_error" : "tool";
                VccIrNode.NodeType nodeType = isErr ? VccIrNode.NodeType.TOOL_ERROR : VccIrNode.NodeType.TOOL_RESULT;

                emitSeparator(ir, sec);
                String header = shortTid.isEmpty()
                        ? "[" + role + "] " + name
                        : "[" + role + "] " + name + ":" + shortTid;
                emitHeader(ir, header, sec);

                String body = preprocessToolText(r.text(), name);
                ir.add(new VccIrNode(nodeType, splitLines(body), true,
                        sec, blk++, null, name, shortTid));
                sec++;
                i++;
            } else if (isAssistantPart(r.kind())) {
                // Merge consecutive assistant parts sharing the same messageId (or directly adjacent
                // thinking/text/tool_call parts belonging to the same assistant turn).
                String groupId = r.messageId();
                List<VccRecord> group = new ArrayList<>();
                group.add(r);
                int j = i + 1;
                while (j < records.size()) {
                    VccRecord next = records.get(j);
                    if (next == null) {
                        j++;
                        continue;
                    }
                    if (!isAssistantPart(next.kind())) {
                        break;
                    }
                    if (groupId != null && !groupId.isEmpty()
                            && next.messageId() != null && !next.messageId().isEmpty()
                            && !groupId.equals(next.messageId())) {
                        break;
                    }
                    group.add(next);
                    j++;
                }

                int mark = ir.size();
                int savedBlk = blk;
                emitSeparator(ir, sec);
                emitHeader(ir, "[assistant]", sec);
                boolean hasAny = false;
                for (VccRecord part : group) {
                    if (part.kind() == VccRecord.Kind.THINKING) {
                        String txt = sanitize(part.text());
                        if (txt.isEmpty()) continue;
                        ir.add(new VccIrNode(VccIrNode.NodeType.META, List.of(">>>thinking"),
                                false, sec, blk, null, null, null));
                        ir.add(new VccIrNode(VccIrNode.NodeType.THINKING, splitLines(txt),
                                true, sec, blk, null, null, null));
                        ir.add(new VccIrNode(VccIrNode.NodeType.META, List.of("<<<thinking"),
                                false, sec, blk, null, null, null));
                        blk++;
                        hasAny = true;
                    } else if (part.kind() == VccRecord.Kind.REDACTED_THINKING) {
                        ir.add(new VccIrNode(VccIrNode.NodeType.META, List.of(">>>redacted_thinking"),
                                false, sec, blk, null, null, null));
                        ir.add(new VccIrNode(VccIrNode.NodeType.REDACTED_THINKING,
                                List.of("[content redacted by model provider]"),
                                true, sec, blk, null, null, null));
                        ir.add(new VccIrNode(VccIrNode.NodeType.META, List.of("<<<redacted_thinking"),
                                false, sec, blk, null, null, null));
                        blk++;
                        hasAny = true;
                    } else if (part.kind() == VccRecord.Kind.ASSISTANT) {
                        String txt = sanitize(part.text());
                        if (txt.isEmpty()) continue;
                        ir.add(new VccIrNode(VccIrNode.NodeType.ASSISTANT, splitLines(txt),
                                true, sec, blk++, null, null, null));
                        hasAny = true;
                    } else if (part.kind() == VccRecord.Kind.TOOL_CALL) {
                        String name = normalizeToolName(part.toolName());
                        String shortTid = shortToolId(part.toolCallId());
                        String openMeta = shortTid.isEmpty()
                                ? ">>>tool_call " + name
                                : ">>>tool_call " + name + ":" + shortTid;
                        JsonNode parsedArgs = parseJsonObject(part.argumentsJson(), part.text(), mapper);
                        String summary = buildToolSummary(name, parsedArgs, part.text());
                        ir.add(new VccIrNode(VccIrNode.NodeType.META, List.of(openMeta),
                                false, sec, blk, summary, name, shortTid));
                        String formattedBody = formatToolCallBody(parsedArgs, part.text());
                        if (!formattedBody.isEmpty()) {
                            ir.add(new VccIrNode(VccIrNode.NodeType.TOOL_CALL, splitLines(formattedBody),
                                    true, sec, blk, null, name, shortTid));
                        }
                        ir.add(new VccIrNode(VccIrNode.NodeType.META, List.of("<<<tool_call"),
                                false, sec, blk, null, name, shortTid));
                        blk++;
                        hasAny = true;
                    }
                }
                if (hasAny) {
                    sec++;
                } else {
                    while (ir.size() > mark) {
                        ir.remove(ir.size() - 1);
                    }
                    blk = savedBlk;
                }
                i = j;
            } else {
                i++;
            }
        }
        return ir;
    }

    private static boolean isAssistantPart(VccRecord.Kind kind) {
        return kind == VccRecord.Kind.ASSISTANT
                || kind == VccRecord.Kind.THINKING
                || kind == VccRecord.Kind.REDACTED_THINKING
                || kind == VccRecord.Kind.TOOL_CALL;
    }

    private static void emitSeparator(List<VccIrNode> ir, int sec) {
        if (sec > 0) {
            ir.add(new VccIrNode(VccIrNode.NodeType.META, List.of("", SECTION_SEPARATOR),
                    false, -1, -1, null, null, null));
        }
    }

    private static void emitHeader(List<VccIrNode> ir, String header, int sec) {
        ir.add(new VccIrNode(VccIrNode.NodeType.META_HEADER, List.of(header, ""),
                false, sec, -1, null, null, null));
    }

    // ------------------------------------------------------------------------
    // Stage 3: Single-Pass Line Assignment (1-based inclusive)
    // ------------------------------------------------------------------------

    private static int assignLines(List<VccIrNode> ir) {
        int line = 1;
        int prevBlk = -1;
        for (VccIrNode node : ir) {
            List<String> c = node.content();
            if (c.isEmpty()) continue;
            int blk = node.blockIndex();
            boolean blank = blk >= 0 && prevBlk >= 0 && blk != prevBlk;
            if (blank) {
                line++;
            }
            int start = line;
            line += c.size();
            node.assignLines(start, line - 1);
            if (blk >= 0) {
                prevBlk = blk;
            } else if (isSeparatorNode(node)) {
                prevBlk = -1;
            }
        }
        return Math.max(0, line - 1);
    }

    private static List<String> emitFull(List<VccIrNode> ir) {
        List<String> lines = new ArrayList<>();
        int prevBlk = -1;
        for (VccIrNode node : ir) {
            List<String> c = node.content();
            if (c.isEmpty()) continue;
            int blk = node.blockIndex();
            boolean blank = blk >= 0 && prevBlk >= 0 && blk != prevBlk;
            if (blank) {
                lines.add("");
            }
            lines.addAll(c);
            if (blk >= 0) {
                prevBlk = blk;
            } else if (isSeparatorNode(node)) {
                prevBlk = -1;
            }
        }
        return lines;
    }

    private static boolean isSeparatorNode(VccIrNode node) {
        return node.sectionIndex() < 0
                && node.type() == VccIrNode.NodeType.META
                && node.content().contains(SECTION_SEPARATOR);
    }

    // ------------------------------------------------------------------------
    // Text preprocessing, tokenization, tool summaries & YAML-like arg formatting
    // ------------------------------------------------------------------------

    static String sanitize(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String s = text.indexOf('\r') >= 0 ? text.replace("\r", "") : text;
        if (s.indexOf('\u001B') >= 0) {
            s = ANSI_PATTERN.matcher(s).replaceAll("");
        }
        return CTRL_PATTERN.matcher(s).replaceAll("");
    }

    static String preprocessToolText(String text, String toolName) {
        String clean = sanitize(text);
        String lower = toolName == null ? "" : toolName.toLowerCase(Locale.ROOT);
        if (!"read".equals(lower) && !lower.endsWith("_read")) {
            return clean;
        }
        String[] rawLines = clean.split("\n", -1);
        StringBuilder sb = new StringBuilder(clean.length());
        for (int i = 0; i < rawLines.length; i++) {
            String line = rawLines[i];
            int arrow = line.indexOf('→');
            if (arrow < 0) {
                arrow = line.indexOf('⇥');
            }
            if (arrow > 0 && isDigitsOnly(line.substring(0, arrow).trim())) {
                line = line.substring(arrow + 1);
            }
            if (i > 0) sb.append('\n');
            sb.append(line);
        }
        return sb.toString();
    }

    private static boolean isDigitsOnly(String s) {
        if (s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            if (!Character.isDigit(s.charAt(i))) return false;
        }
        return true;
    }

    private static List<String> splitLines(String text) {
        if (text == null) {
            return List.of("");
        }
        return Arrays.asList(text.split("\n", -1));
    }

    private static int countLines(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int count = 1;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') count++;
        }
        return count;
    }

    static String normalizeToolName(String name) {
        if (name == null || name.isBlank()) {
            return "unknown";
        }
        String trimmed = name.trim();
        if (trimmed.startsWith("mcp__kompile__")) {
            return trimmed.substring("mcp__kompile__".length());
        }
        if (trimmed.startsWith("mcp_kompile_")) {
            return trimmed.substring("mcp_kompile_".length());
        }
        return trimmed;
    }

    static String shortToolId(String toolCallId) {
        if (toolCallId == null || toolCallId.isBlank()) {
            return "";
        }
        String s = toolCallId.trim();
        return s.length() > 6 ? s.substring(s.length() - 6) : s;
    }

    private static JsonNode parseJsonObject(String argsJson, String fallbackText, ObjectMapper mapper) {
        String candidate = argsJson != null && !argsJson.isBlank() ? argsJson : fallbackText;
        if (candidate == null || candidate.isBlank()) {
            return null;
        }
        String trimmed = candidate.trim();
        if (!trimmed.startsWith("{")) {
            return null;
        }
        try {
            JsonNode node = mapper.readTree(trimmed);
            return node != null && node.isObject() ? node : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String formatToolCallBody(JsonNode parsedArgs, String fallbackText) {
        if (parsedArgs != null && parsedArgs.isObject() && !parsedArgs.isEmpty()) {
            return emitYamlLikeObject(parsedArgs, 0);
        }
        return sanitize(fallbackText);
    }

    private static String emitYamlLikeObject(JsonNode obj, int indent) {
        List<String> parts = new ArrayList<>();
        String prefix = " ".repeat(indent);
        Iterator<Map.Entry<String, JsonNode>> fields = obj.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String k = entry.getKey();
            JsonNode v = entry.getValue();
            if (v.isObject()) {
                parts.add(prefix + k + ":");
                parts.add(emitYamlLikeObject(v, indent + 2));
            } else if (v.isArray()) {
                parts.add(prefix + k + ":");
                for (JsonNode item : v) {
                    if (item.isObject()) {
                        parts.add(prefix + "  -");
                        parts.add(emitYamlLikeObject(item, indent + 4));
                    } else {
                        parts.add(prefix + "  - " + sanitize(scalarText(item)));
                    }
                }
            } else {
                String s = sanitize(scalarText(v));
                if (s.contains("\n")) {
                    parts.add(prefix + k + ": |");
                    String childPrefix = " ".repeat(indent + 2);
                    for (String line : s.split("\n", -1)) {
                        parts.add(line.isEmpty() ? "" : childPrefix + line);
                    }
                } else {
                    parts.add(prefix + k + ": " + s);
                }
            }
        }
        return String.join("\n", parts);
    }

    private static String scalarText(JsonNode node) {
        if (node == null || node.isNull()) return "null";
        return node.isTextual() ? node.asText() : node.toString();
    }

    private static String buildToolSummary(String name, JsonNode args, String fallbackText) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (args != null && args.isObject()) {
            if ("bash".equals(lower)) {
                String desc = args.path("description").asText("");
                String cmd = args.path("command").asText("");
                String val = !desc.isBlank() ? desc : cmd;
                if (!val.isBlank()) {
                    String single = collapseSingleLine(val);
                    if (desc.isBlank() && single.length() > 60) {
                        single = single.substring(0, 57) + "...";
                    }
                    return "* " + name + " \"" + single + "\"";
                }
            }
            List<String> keys = TOOL_SUMMARY_FIELDS.get(lower);
            if (keys != null) {
                for (String key : keys) {
                    JsonNode field = args.get(key);
                    if (field != null && !field.isNull() && !field.asText("").isBlank()) {
                        String val = collapseSingleLine(field.asText(""));
                        if (val.length() > 80) {
                            val = val.substring(0, 77) + "...";
                        }
                        return "* " + name + " \"" + val + "\"";
                    }
                }
            }
            // Fallback: first short scalar parameter if any
            Iterator<Map.Entry<String, JsonNode>> it = args.fields();
            if (it.hasNext()) {
                Map.Entry<String, JsonNode> first = it.next();
                if (first.getValue().isValueNode()) {
                    String val = collapseSingleLine(first.getValue().asText(""));
                    if (!val.isBlank()) {
                        if (val.length() > 60) val = val.substring(0, 57) + "...";
                        return "* " + name + " \"" + val + "\"";
                    }
                }
            }
        } else if (fallbackText != null && !fallbackText.isBlank()) {
            String single = collapseSingleLine(sanitize(fallbackText));
            if (single.length() > 60) single = single.substring(0, 57) + "...";
            return "* " + name + " \"" + single + "\"";
        }
        return "* " + name;
    }

    private static String collapseSingleLine(String s) {
        return s.replaceAll("\\s+", " ").trim();
    }

    static List<String> tokenize(String text) {
        List<String> tokens = new ArrayList<>();
        if (text == null || text.isEmpty()) return tokens;
        Matcher m = TOKEN_PATTERN.matcher(text);
        while (m.find()) {
            tokens.add(m.group());
        }
        return tokens;
    }

    static String truncateByTokens(String text, int limit, String ref) {
        if (limit <= 0 || text == null || text.isEmpty()) {
            return text == null ? "" : text;
        }
        List<String> tokens = tokenize(text);
        int count = 0;
        int cut = tokens.size();
        for (int i = 0; i < tokens.size(); i++) {
            if (!tokens.get(i).isBlank()) {
                count++;
                if (count > limit) {
                    cut = i;
                    break;
                }
            }
        }
        if (cut >= tokens.size()) {
            return text;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cut; i++) {
            sb.append(tokens.get(i));
        }
        if (ref != null && !ref.isEmpty()) {
            sb.append("...(truncated from ").append(ref).append(')');
        } else {
            sb.append("...(truncated)");
        }
        return sb.toString();
    }

    static String stripNoiseXml(String text) {
        if (text == null || text.isEmpty()) return "";
        String s = BRIEF_STRIP_XML.matcher(text).replaceAll("");
        s = BRIEF_UNWRAP_XML.matcher(s).replaceAll("");
        return s.trim();
    }

    // ------------------------------------------------------------------------
    // Stage 4: Compiled Conversation & Three Views
    // ------------------------------------------------------------------------

    /** One matched IR block in the adaptive view, with its semantic role and exact full-view line range. */
    public record AdaptiveMatch(
            VccIrNode.NodeType nodeType,
            String roleTag,
            int startLine,
            int endLine,
            List<MatchedLine> matchedLines) {
    }

    /** One matched line inside an {@link AdaptiveMatch}, carrying its exact 1-based full-view line number. */
    public record MatchedLine(int lineNumber, String lineText) {
    }

    /**
     * Compiled conversation IR with a single deterministic 1-based line coordinate system
     * supporting Full, UI (Brief), Adaptive (Document), and Transposed (Index) views.
     */
    public static final class CompiledConversation {
        private final List<VccIrNode> ir;
        private final List<String> fullLines;
        private final int totalLines;

        CompiledConversation(List<VccIrNode> ir, List<String> fullLines, int totalLines) {
            this.ir = List.copyOf(ir);
            this.fullLines = List.copyOf(fullLines);
            this.totalLines = totalLines;
        }

        public List<VccIrNode> ir() { return ir; }
        public List<String> fullViewLines() { return fullLines; }
        public int totalLines() { return totalLines; }
        public boolean isEmpty() { return fullLines.isEmpty(); }

        /** Lossless Full View (V_full). Defines the authoritative 1-based coordinate system. */
        public String fullView() {
            return String.join("\n", fullLines);
        }

        /**
         * Resolve a line-range pointer {@code [startLine, endLine]} (1-based inclusive) directly
         * into the lossless Full View, returning numbered lines.
         */
        public String sliceFullView(int startLine, int endLine) {
            if (fullLines.isEmpty()) {
                return "";
            }
            int from = Math.max(1, Math.min(startLine, fullLines.size()));
            int to = Math.max(from, Math.min(endLine, fullLines.size()));
            int width = Math.max(2, String.valueOf(to).length());
            StringBuilder sb = new StringBuilder();
            for (int ln = from; ln <= to; ln++) {
                if (ln > from) sb.append('\n');
                sb.append(String.format("%" + width + "d  %s", ln, fullLines.get(ln - 1)));
            }
            return sb.toString();
        }

        /** UI / Brief View (V_ui) with default VCC truncation limits (128 assistant, 256 user tokens). */
        public String uiView(String refLabel) {
            return uiView(refLabel, DEFAULT_TRUNCATE_TOKENS, DEFAULT_TRUNCATE_USER_TOKENS);
        }

        /**
         * UI / Brief View (V_ui): reconstructs the user-perceived session overview, merging
         * consecutive assistant turns, eliding internal reasoning / raw tool bodies / harness XML,
         * and replacing tool calls with one-line summaries pointing to exact full-view line ranges.
         */
        public String uiView(String refLabel, int truncateTokens, int truncateUserTokens) {
            String ref = (refLabel == null || refLabel.isBlank()) ? "vcc" : refLabel.trim();
            Map<Integer, String> roles = sectionRoles();
            Map<String, int[]> tidResultRanges = toolResultRanges();

            Set<Integer> visibleSecs = new HashSet<>();
            for (Map.Entry<Integer, String> e : roles.entrySet()) {
                String role = e.getValue();
                if (!"tool".equals(role) && !"tool_error".equals(role) && !"system".equals(role)) {
                    visibleSecs.add(e.getKey());
                }
            }

            Set<Integer> secHasNonThink = new HashSet<>();
            for (VccIrNode o : ir) {
                int s = o.sectionIndex();
                if (s < 0) continue;
                if (o.type() != VccIrNode.NodeType.META
                        && o.type() != VccIrNode.NodeType.META_HEADER
                        && !o.isThinking()) {
                    // Exclude hidden bookkeeping tool calls when checking visibility
                    if (o.type() == VccIrNode.NodeType.TOOL_CALL && isHiddenBriefTool(o.toolName())) {
                        continue;
                    }
                    secHasNonThink.add(s);
                } else if (o.isToolSummaryMeta() && !isHiddenBriefTool(o.toolName())) {
                    // Tool calls with empty arguments still have a summary meta node
                    secHasNonThink.add(s);
                }
            }

            for (Integer sec : new ArrayList<>(visibleSecs)) {
                if (!secHasNonThink.contains(sec)) {
                    visibleSecs.remove(sec);
                } else if ("user".equals(roles.get(sec)) && isUserHiddenInBrief(sec)) {
                    visibleSecs.remove(sec);
                } else if (isSectionHiddenExact(sec)) {
                    visibleSecs.remove(sec);
                }
            }

            // Compute adjacent assistant sections to merge
            List<Integer> allSecs = new ArrayList<>(roles.keySet());
            Collections.sort(allSecs);
            Set<Integer> mergeSecs = new HashSet<>();
            for (int i = 1; i < allSecs.size(); i++) {
                int cur = allSecs.get(i);
                if (!visibleSecs.contains(cur) || !"assistant".equals(roles.get(cur))) {
                    continue;
                }
                for (int j = i - 1; j >= 0; j--) {
                    int prev = allSecs.get(j);
                    if (visibleSecs.contains(prev)) {
                        if ("assistant".equals(roles.get(prev))) {
                            mergeSecs.add(cur);
                        }
                        break;
                    }
                }
            }

            List<List<String>> lowered = new ArrayList<>(ir.size());
            for (int idx = 0; idx < ir.size(); idx++) {
                VccIrNode o = ir.get(idx);
                int s = o.sectionIndex();

                if (isSeparatorNode(o)) {
                    int nextSec = findNextSection(idx);
                    if (nextSec < 0 || !visibleSecs.contains(nextSec) || mergeSecs.contains(nextSec)
                            || !hasVisibleBefore(visibleSecs, nextSec)) {
                        lowered.add(null);
                    } else {
                        lowered.add(List.of(""));
                    }
                    continue;
                }

                if (s >= 0 && !visibleSecs.contains(s)) {
                    lowered.add(null);
                    continue;
                }

                if (mergeSecs.contains(s) && o.type() == VccIrNode.NodeType.META_HEADER) {
                    lowered.add(null);
                    continue;
                }

                if (o.isThinking()) {
                    lowered.add(null);
                    continue;
                }

                if (o.type() == VccIrNode.NodeType.META && !o.content().isEmpty()) {
                    String c0 = o.content().get(0);
                    if (c0.startsWith(">>>thinking") || c0.startsWith("<<<thinking")
                            || c0.startsWith(">>>redacted_thinking") || c0.startsWith("<<<redacted_thinking")) {
                        lowered.add(null);
                        continue;
                    }
                    if (c0.startsWith(">>>tool_call")) {
                        if (isHiddenBriefTool(o.toolName())) {
                            lowered.add(null);
                            continue;
                        }
                        String summary = o.toolSummary() != null ? o.toolSummary() : "* unknown";
                        int start = o.startLine();
                        int end = o.endLine();
                        for (int j = idx + 1; j <= idx + 2 && j < ir.size(); j++) {
                            VccIrNode sibling = ir.get(j);
                            if (sibling.blockIndex() == o.blockIndex() && sibling.endLine() > end) {
                                end = sibling.endLine();
                            }
                        }
                        if (start > 0 && end >= start) {
                            int[] resRange = o.shortToolId() != null && !o.shortToolId().isEmpty()
                                    ? tidResultRanges.get(o.shortToolId()) : null;
                            if (resRange != null) {
                                summary = summary + " (" + ref + ":" + start + "-" + end
                                        + "," + resRange[0] + "-" + resRange[1] + ")";
                            } else {
                                summary = summary + " (" + ref + ":" + start + "-" + end + ")";
                            }
                        }
                        lowered.add(List.of(summary));
                        continue;
                    }
                    if ("<<<tool_call".equals(c0)) {
                        lowered.add(null);
                        continue;
                    }
                    lowered.add(o.content());
                    continue;
                }

                if (o.type() == VccIrNode.NodeType.TOOL_CALL) {
                    lowered.add(null);
                    continue;
                }

                if (o.type() == VccIrNode.NodeType.META_HEADER) {
                    lowered.add(o.content());
                    continue;
                }

                if (o.isTruncatable()) {
                    String nodeRef = o.startLine() > 0
                            ? ref + ":" + o.startLine() + "-" + o.endLine()
                            : ref;
                    String text = String.join("\n", o.content());
                    if (o.type() == VccIrNode.NodeType.USER) {
                        text = stripNoiseXml(text);
                        if (text.isBlank()) {
                            lowered.add(null);
                            continue;
                        }
                    }
                    int lim = o.type() == VccIrNode.NodeType.USER ? truncateUserTokens : truncateTokens;
                    String truncated = lim > 0 ? truncateByTokens(text, lim, nodeRef) : text;
                    List<String> lines = new ArrayList<>(splitLines(truncated));
                    while (!lines.isEmpty() && lines.get(0).isEmpty()) {
                        lines.remove(0);
                    }
                    lowered.add(lines.isEmpty() ? null : lines);
                    continue;
                }

                // Non-truncatable content (attachments, etc.)
                lowered.add(o.content());
            }

            return emitLowered(lowered, true);
        }

        /**
         * Adaptive View (V_adapt), document-oriented modality: preserves temporal conversation
         * order, section headers, and block delimiters while emitting only blocks matching
         * {@code predicate}, with exact 1-based full-view line numbers and block range pointers.
         */
        public String adaptiveView(Pattern predicate, String refLabel) {
            if (predicate == null) {
                return uiView(refLabel);
            }
            String ref = (refLabel == null || refLabel.isBlank()) ? "vcc" : refLabel.trim();

            Map<Integer, Boolean> blockVisible = new HashMap<>();
            Set<Integer> secHasVisible = new HashSet<>();
            for (VccIrNode o : ir) {
                int blk = o.blockIndex();
                if (blk < 0 || !o.searchable()) continue;
                if (nodeMatches(o, predicate)) {
                    blockVisible.put(blk, true);
                    if (o.sectionIndex() >= 0) {
                        secHasVisible.add(o.sectionIndex());
                    }
                }
            }
            if (secHasVisible.isEmpty()) {
                return "";
            }

            List<List<String>> lowered = new ArrayList<>(ir.size());
            for (int idx = 0; idx < ir.size(); idx++) {
                VccIrNode o = ir.get(idx);
                int s = o.sectionIndex();
                int blk = o.blockIndex();

                if (isSeparatorNode(o)) {
                    int nextSec = findNextSection(idx);
                    boolean nextVis = nextSec >= 0 && secHasVisible.contains(nextSec);
                    boolean prevVis = hasVisibleBefore(secHasVisible, nextSec);
                    lowered.add(nextVis && prevVis ? o.content() : null);
                    continue;
                }
                if (o.type() == VccIrNode.NodeType.META_HEADER) {
                    lowered.add(secHasVisible.contains(s) ? o.content() : null);
                    continue;
                }
                if (o.type() == VccIrNode.NodeType.META && !o.content().isEmpty()) {
                    String c0 = o.content().get(0);
                    if (c0.startsWith(">>>thinking") || c0.startsWith("<<<thinking")
                            || c0.startsWith(">>>redacted_thinking") || c0.startsWith("<<<redacted_thinking")
                            || c0.startsWith(">>>tool_call ") || "<<<tool_call".equals(c0)) {
                        lowered.add(Boolean.TRUE.equals(blockVisible.get(blk)) ? o.content() : null);
                        continue;
                    }
                    lowered.add(secHasVisible.contains(s) ? o.content() : null);
                    continue;
                }
                if (o.searchable()) {
                    List<MatchedLine> hits = findMatchedLines(o, predicate);
                    if (hits.isEmpty()) {
                        lowered.add(null);
                    } else {
                        List<String> lines = new ArrayList<>(hits.size() + 1);
                        lines.add("(" + ref + ":" + o.startLine() + "-" + o.endLine() + ")");
                        for (MatchedLine ml : hits) {
                            lines.add("  " + ml.lineNumber() + ": " + ml.lineText());
                        }
                        lowered.add(lines);
                    }
                    continue;
                }
                lowered.add(null);
            }
            return emitLowered(lowered, false);
        }

        /**
         * Adaptive View (V_adapt), index-oriented (transposed) modality: flat scan list of all
         * matched blocks tagged with their semantic role and full-view block line-range pointer.
         */
        public String transposedView(Pattern predicate, String refLabel, boolean newestFirst) {
            if (predicate == null) {
                return "";
            }
            String ref = (refLabel == null || refLabel.isBlank()) ? "vcc" : refLabel.trim();
            List<AdaptiveMatch> matches = adaptiveMatches(predicate);
            if (matches.isEmpty()) {
                return "";
            }
            if (newestFirst) {
                matches = new ArrayList<>(matches);
                Collections.reverse(matches);
            }
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < matches.size(); i++) {
                AdaptiveMatch m = matches.get(i);
                if (i > 0) sb.append("\n\n");
                sb.append('(').append(ref).append(':').append(m.startLine()).append('-').append(m.endLine())
                        .append(") [").append(m.roleTag()).append(']');
                for (MatchedLine ml : m.matchedLines()) {
                    sb.append("\n  ").append(ml.lineNumber()).append(": ").append(ml.lineText());
                }
            }
            return sb.toString();
        }

        /** Structured adaptive matches in chronological order. */
        public List<AdaptiveMatch> adaptiveMatches(Pattern predicate) {
            if (predicate == null) {
                return List.of();
            }
            List<AdaptiveMatch> matches = new ArrayList<>();
            for (VccIrNode o : ir) {
                if (!o.searchable() || o.startLine() <= 0) continue;
                List<MatchedLine> hits = findMatchedLines(o, predicate);
                if (!hits.isEmpty()) {
                    matches.add(new AdaptiveMatch(o.type(), o.roleTag(), o.startLine(), o.endLine(), hits));
                }
            }
            return matches;
        }

        // ---- internal lowering helpers ----

        private String emitLowered(List<List<String>> lowered, boolean suppressConsecutiveToolSummaryBlanks) {
            List<String> out = new ArrayList<>();
            int prevBlk = -1;
            VccIrNode prevNode = null;
            for (int i = 0; i < ir.size(); i++) {
                List<String> c = lowered.get(i);
                if (c == null || c.isEmpty()) continue;
                VccIrNode o = ir.get(i);
                int blk = o.blockIndex();
                boolean blank = false;
                if (blk >= 0 && prevBlk >= 0 && blk != prevBlk) {
                    if (suppressConsecutiveToolSummaryBlanks
                            && prevNode != null && prevNode.isToolSummaryMeta() && o.isToolSummaryMeta()) {
                        blank = false;
                    } else {
                        blank = true;
                    }
                }
                if (blank) {
                    out.add("");
                }
                out.addAll(c);
                if (blk >= 0) {
                    prevBlk = blk;
                    prevNode = o;
                } else if (isSeparatorNode(o)) {
                    prevBlk = -1;
                    prevNode = null;
                }
            }
            return String.join("\n", out).stripTrailing();
        }

        private Map<Integer, String> sectionRoles() {
            Map<Integer, String> roles = new LinkedHashMap<>();
            for (VccIrNode o : ir) {
                if (o.type() == VccIrNode.NodeType.META_HEADER && o.sectionIndex() >= 0 && !o.content().isEmpty()) {
                    String h = o.content().get(0);
                    if (h.startsWith("[tool_error]")) roles.put(o.sectionIndex(), "tool_error");
                    else if (h.startsWith("[tool]")) roles.put(o.sectionIndex(), "tool");
                    else if (h.startsWith("[assistant]")) roles.put(o.sectionIndex(), "assistant");
                    else if (h.startsWith("[user]")) roles.put(o.sectionIndex(), "user");
                    else if (h.startsWith("[system]")) roles.put(o.sectionIndex(), "system");
                }
            }
            return roles;
        }

        private Map<String, int[]> toolResultRanges() {
            Map<String, Integer> tidToSec = new HashMap<>();
            for (VccIrNode o : ir) {
                if (o.type() == VccIrNode.NodeType.META_HEADER && !o.content().isEmpty()) {
                    String h = o.content().get(0);
                    if (h.startsWith("[tool]") || h.startsWith("[tool_error]")) {
                        int colon = h.lastIndexOf(':');
                        if (colon > 0 && colon + 1 < h.length()) {
                            tidToSec.put(h.substring(colon + 1), o.sectionIndex());
                        }
                    }
                }
            }
            Map<Integer, int[]> secRange = new HashMap<>();
            for (VccIrNode o : ir) {
                int s = o.sectionIndex();
                if (s < 0 || o.startLine() <= 0) continue;
                int[] existing = secRange.get(s);
                if (existing == null) {
                    secRange.put(s, new int[]{o.startLine(), o.endLine()});
                } else {
                    existing[0] = Math.min(existing[0], o.startLine());
                    existing[1] = Math.max(existing[1], o.endLine());
                }
            }
            Map<String, int[]> result = new HashMap<>();
            for (Map.Entry<String, Integer> e : tidToSec.entrySet()) {
                int[] range = secRange.get(e.getValue());
                if (range != null) {
                    result.put(e.getKey(), range);
                }
            }
            return result;
        }

        private boolean isUserHiddenInBrief(int sec) {
            boolean sawAny = false;
            for (VccIrNode o : ir) {
                if (o.sectionIndex() != sec || !o.searchable()) continue;
                sawAny = true;
                if (o.type() == VccIrNode.NodeType.ATTACHMENT) {
                    return false;
                }
                String text = String.join("\n", o.content()).trim();
                if (text.isEmpty()) continue;
                if (META_USER_PREFIX.matcher(text).find()) continue;
                if (SKILL_USER_PREFIX.matcher(text).find()) continue;
                if (stripNoiseXml(text).isEmpty()) continue;
                return false;
            }
            return sawAny;
        }

        private boolean isSectionHiddenExact(int sec) {
            boolean sawAny = false;
            for (VccIrNode o : ir) {
                if (o.sectionIndex() != sec || !o.searchable() || o.isThinking()) continue;
                sawAny = true;
                String text = String.join("\n", o.content()).trim();
                if (!BRIEF_HIDE_EXACT.contains(text)) {
                    return false;
                }
            }
            return sawAny;
        }

        private boolean isHiddenBriefTool(String toolName) {
            return toolName != null && BRIEF_HIDE_TOOLS.contains(toolName.toLowerCase(Locale.ROOT));
        }

        private int findNextSection(int idx) {
            for (int j = idx + 1; j < ir.size(); j++) {
                if (ir.get(j).sectionIndex() >= 0) {
                    return ir.get(j).sectionIndex();
                }
            }
            return -1;
        }

        private boolean hasVisibleBefore(Set<Integer> visibleSecs, int targetSec) {
            if (targetSec <= 0) return false;
            for (int s : visibleSecs) {
                if (s < targetSec) return true;
            }
            return false;
        }

        private boolean nodeMatches(VccIrNode o, Pattern predicate) {
            for (String line : o.content()) {
                if (predicate.matcher(line).find()) {
                    return true;
                }
            }
            return false;
        }

        private List<MatchedLine> findMatchedLines(VccIrNode o, Pattern predicate) {
            List<MatchedLine> hits = new ArrayList<>();
            int base = o.startLine();
            List<String> lines = o.content();
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                if (predicate.matcher(line).find()) {
                    hits.add(new MatchedLine(base + i, line));
                }
            }
            return hits;
        }
    }
}
