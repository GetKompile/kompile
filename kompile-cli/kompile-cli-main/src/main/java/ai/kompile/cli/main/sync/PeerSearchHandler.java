/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.main.sync;

import ai.kompile.cli.main.chat.ConversationSearchIndex;
import ai.kompile.cli.main.chat.tools.MemorySearchIndex;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Stream;

/**
 * Server-side read-only search and paged read handler for {@link PeerServer} (and local
 * execution inside {@link PeerSearchClient}).
 *
 * <p>Searches transcripts (via {@link ConversationSearchIndex} FTS5 with live-file fallback),
 * memories (via {@link MemorySearchIndex} FTS5 across global + listener project scope), and
 * all other allowlisted text component families ({@code skills}, {@code roles}, {@code prompts},
 * {@code provider-skills}, {@code agents}, {@code config}, {@code extensions},
 * {@code judge-records}, etc.) strictly within the listener's exposed searchable families —
 * without transferring whole files to the caller.</p>
 */
public final class PeerSearchHandler {

    public static final String OP_SEARCH = "peer_search";
    public static final String OP_READ = "peer_read";

    public static final List<String> DEFAULT_SEARCH_COMPONENTS = List.of(
            SyncCatalog.MEMORIES, SyncCatalog.TRANSCRIPTS, SyncCatalog.SKILLS, SyncCatalog.ROLES);

    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 100;
    private static final int DEFAULT_READ_LIMIT = 200;
    private static final int MAX_READ_LIMIT = 2000;
    private static final int MAX_READ_PAGE_BYTES = 512 * 1024;
    private static final int MAX_SNIPPET_CHARS = 1200;
    private static final long MAX_SCAN_FILE_BYTES = 16L * 1024 * 1024;

    private final SyncPaths mounts;
    private final Path projectDir;
    private final List<String> searchableComponents;
    private final boolean allowSearch;

    public PeerSearchHandler(SyncPaths mounts, Path projectDir, List<String> searchableComponents, boolean allowSearch) {
        this.mounts = mounts;
        this.projectDir = projectDir == null ? null : projectDir.toAbsolutePath().normalize();
        this.searchableComponents = List.copyOf(new LinkedHashSet<>(searchableComponents));
        this.allowSearch = allowSearch;
    }

    public static boolean isSearchOp(String op) {
        return OP_SEARCH.equals(op) || OP_READ.equals(op);
    }

    public ObjectNode handle(JsonNode request) throws IOException {
        int id = request.path("id").asInt();
        String op = request.path("op").asText("");
        return switch (op) {
            case OP_SEARCH -> handleSearch(id, request);
            case OP_READ -> handleRead(id, request);
            default -> SyncProtocol.error(id, "Unsupported search operation.");
        };
    }

    ObjectNode handleSearch(int id, JsonNode request) throws IOException {
        if (!allowSearch) {
            throw new IOException("Remote peer search is disabled on this listener.");
        }
        String query = request.path("query").asText("").trim();
        if (query.isEmpty()) {
            throw new IllegalArgumentException("Search query is required.");
        }
        int limit = Math.max(1, Math.min(request.path("limit").asInt(DEFAULT_LIMIT), MAX_LIMIT));
        boolean regex = request.path("regex").asBoolean(false);
        boolean caseSensitive = request.path("caseSensitive").asBoolean(false);
        String memoryType = request.path("memoryType").asText("").trim().toLowerCase(Locale.ROOT);
        String agentFilter = request.path("agent").asText("").trim();
        String projectFilter = request.path("project").asText("").trim();
        String since = request.path("since").asText("").trim();
        String until = request.path("until").asText("").trim();

        List<String> requested = requestedComponents(request);
        List<String> effective = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        for (String c : requested) {
            if (searchableComponents.contains(c)) {
                effective.add(c);
            } else {
                skipped.add(c);
            }
        }
        if (effective.isEmpty()) {
            throw new IOException("None of the requested components are exposed for search on this peer (exposed: "
                    + String.join(", ", searchableComponents) + ").");
        }

        Pattern compiledPattern = null;
        if (regex) {
            try {
                compiledPattern = Pattern.compile(query, caseSensitive ? 0 : Pattern.CASE_INSENSITIVE);
            } catch (PatternSyntaxException e) {
                throw new IllegalArgumentException("Invalid regex: " + e.getDescription());
            }
        }

        List<ObjectNode> hits = new ArrayList<>();
        List<String> genericComponents = new ArrayList<>();

        for (String component : effective) {
            if (SyncCatalog.TRANSCRIPTS.equals(component)) {
                searchTranscripts(query, compiledPattern, regex, caseSensitive,
                        agentFilter, projectFilter, since, until, limit, hits);
            } else if (SyncCatalog.MEMORIES.equals(component)) {
                searchMemories(query, compiledPattern, regex, caseSensitive, memoryType, limit, hits);
            } else {
                genericComponents.add(component);
            }
        }

        if (!genericComponents.isEmpty()) {
            searchGenericComponents(genericComponents, query, compiledPattern, regex, caseSensitive, limit, hits);
        }

        // Rank across components by descending score (higher = better), then component + path.
        hits.sort(Comparator
                .comparingDouble((ObjectNode n) -> n.path("score").asDouble(0.0)).reversed()
                .thenComparing(n -> n.path("component").asText(""))
                .thenComparing(n -> n.path("path").asText("")));
        if (hits.size() > limit) {
            hits = new ArrayList<>(hits.subList(0, limit));
        }

        ObjectNode response = SyncProtocol.ok(id);
        response.put("query", query);
        response.set("componentsSearched", SyncProtocol.mapper().valueToTree(effective));
        if (!skipped.isEmpty()) {
            response.set("componentsSkipped", SyncProtocol.mapper().valueToTree(skipped));
        }
        ArrayNode arr = response.putArray("hits");
        hits.forEach(arr::add);
        response.put("totalReturned", hits.size());
        return response;
    }

    ObjectNode handleRead(int id, JsonNode request) throws IOException {
        if (!allowSearch) {
            throw new IOException("Remote peer search/read is disabled on this listener.");
        }
        String component = request.path("component").asText("").trim().toLowerCase(Locale.ROOT);
        if (!searchableComponents.contains(component)) {
            throw new IOException("Component is not exposed for read on this peer: " + component);
        }
        String rawPath = request.path("path").asText("").trim();
        if (rawPath.isEmpty()) {
            throw new IllegalArgumentException("path is required for peer_read.");
        }
        String scope = request.path("scope").asText("global").trim().toLowerCase(Locale.ROOT);
        int offset = Math.max(1, request.path("offset").asInt(1));
        int limit = Math.max(1, Math.min(request.path("limit").asInt(DEFAULT_READ_LIMIT), MAX_READ_LIMIT));

        Path file = resolveReadableFile(component, rawPath, scope);
        if (file == null || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Not found on peer: " + component + "/" + rawPath);
        }

        StringBuilder content = new StringBuilder();
        int totalLines = 0;
        int returnedLines = 0;
        int bytesAccumulated = 0;
        boolean truncatedByBytes = false;
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                totalLines++;
                if (totalLines >= offset && returnedLines < limit && !truncatedByBytes) {
                    int lineBytes = line.getBytes(StandardCharsets.UTF_8).length + 1;
                    if (bytesAccumulated + lineBytes > MAX_READ_PAGE_BYTES && returnedLines > 0) {
                        truncatedByBytes = true;
                        continue;
                    }
                    content.append(line).append('\n');
                    bytesAccumulated += lineBytes;
                    returnedLines++;
                }
            }
        }

        boolean hasMore = (offset + returnedLines - 1) < totalLines;
        ObjectNode response = SyncProtocol.ok(id);
        response.put("component", component);
        response.put("path", rawPath);
        response.put("scope", scope);
        response.put("totalLines", totalLines);
        response.put("offset", offset);
        response.put("returnedLines", returnedLines);
        response.put("truncated", hasMore);
        if (hasMore) {
            response.put("nextOffset", offset + returnedLines);
        }
        response.put("content", content.toString());
        return response;
    }

    private List<String> requestedComponents(JsonNode request) {
        if (!request.hasNonNull("components") || !request.path("components").isArray()
                || request.path("components").isEmpty()) {
            List<String> defaults = new ArrayList<>();
            for (String c : DEFAULT_SEARCH_COMPONENTS) {
                if (searchableComponents.contains(c)) {
                    defaults.add(c);
                }
            }
            return defaults.isEmpty() ? searchableComponents : defaults;
        }
        List<String> raw = new ArrayList<>();
        request.path("components").forEach(n -> raw.add(n.asText()));
        return SyncCatalog.validate(raw);
    }

    private void searchTranscripts(String query, Pattern compiledPattern, boolean regex, boolean caseSensitive,
                                   String agentFilter, String projectFilter, String since, String until,
                                   int limit, List<ObjectNode> out) throws IOException {
        Path convDir = mounts.scopeRoot().resolve("conversations");
        if (!Files.isDirectory(convDir, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (!regex && !caseSensitive) {
            try {
                ConversationSearchIndex index = new ConversationSearchIndex(convDir);
                ConversationSearchIndex.Page page = index.search(
                        query, "", agentFilter, projectFilter, since, until, 0, limit);
                if (!page.hits().isEmpty()) {
                    for (ConversationSearchIndex.Hit h : page.hits()) {
                        ObjectNode hit = SyncProtocol.mapper().createObjectNode();
                        hit.put("component", SyncCatalog.TRANSCRIPTS);
                        hit.put("path", h.sessionId() + ".txt");
                        hit.put("sessionId", h.sessionId());
                        hit.put("line", h.line());
                        if (h.agent() != null && !h.agent().isEmpty()) hit.put("agent", h.agent());
                        if (h.project() != null && !h.project().isEmpty()) hit.put("project", h.project());
                        if (h.started() != null && !h.started().isEmpty()) hit.put("started", h.started());
                        hit.put("snippet", truncate(h.snippet(), MAX_SNIPPET_CHARS));
                        // BM25 scores are negative (more negative = better); invert to positive rank.
                        hit.put("score", Math.max(1.0, 100.0 - h.score()));
                        out.add(hit);
                    }
                    return;
                }
            } catch (Exception ignored) {
                // Fall back to direct file scan when FTS5 syntax doesn't match or index is unavailable.
            }
        }

        // Direct scan fallback over top-level conversations/*.txt (no symlinks).
        List<String> tokens = tokenize(query);
        int found = 0;
        try (Stream<Path> files = Files.list(convDir)) {
            List<Path> sorted = files
                    .filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)
                            && p.getFileName().toString().endsWith(".txt"))
                    .sorted(Comparator.comparingLong((Path p) -> {
                        try { return Files.getLastModifiedTime(p, LinkOption.NOFOLLOW_LINKS).toMillis(); }
                        catch (IOException e) { return 0L; }
                    }).reversed())
                    .toList();
            for (Path file : sorted) {
                if (found >= limit) break;
                if (Files.size(file) > MAX_SCAN_FILE_BYTES) continue;
                String fileName = file.getFileName().toString();
                String sessionId = fileName.substring(0, fileName.length() - 4);
                String agent = "";
                String project = "";
                String started = "";
                int lineNo = 0;
                int firstMatchLine = -1;
                int matchCount = 0;
                StringBuilder snippet = new StringBuilder();
                try (BufferedReader br = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        lineNo++;
                        if (lineNo <= 12) {
                            if (line.startsWith("# Agent:")) agent = line.substring(8).trim();
                            else if (line.startsWith("# Working Directory:")) project = line.substring(20).trim();
                            else if (line.startsWith("# Started:")) started = line.substring(10).trim();
                        }
                        if (lineMatches(line, query, tokens, compiledPattern, regex, caseSensitive)) {
                            if (firstMatchLine < 0) firstMatchLine = lineNo;
                            matchCount++;
                            if (snippet.length() < MAX_SNIPPET_CHARS) {
                                snippet.append(lineNo).append(": ").append(truncate(line, 300)).append('\n');
                            }
                        }
                    }
                }
                if (matchCount == 0) continue;
                if (!agentFilter.isEmpty() && !agent.toLowerCase(Locale.ROOT).contains(agentFilter.toLowerCase(Locale.ROOT))) continue;
                if (!projectFilter.isEmpty() && !project.contains(projectFilter)) continue;

                ObjectNode hit = SyncProtocol.mapper().createObjectNode();
                hit.put("component", SyncCatalog.TRANSCRIPTS);
                hit.put("path", fileName);
                hit.put("sessionId", sessionId);
                hit.put("line", firstMatchLine);
                if (!agent.isEmpty()) hit.put("agent", agent);
                if (!project.isEmpty()) hit.put("project", project);
                if (!started.isEmpty()) hit.put("started", started);
                hit.put("snippet", truncate(snippet.toString().trim(), MAX_SNIPPET_CHARS));
                hit.put("score", 50.0 + Math.min(matchCount, 50));
                out.add(hit);
                found++;
            }
        }
    }

    private void searchMemories(String query, Pattern compiledPattern, boolean regex, boolean caseSensitive,
                                String memoryType, int limit, List<ObjectNode> out) throws IOException {
        Map<String, Path> dirs = new LinkedHashMap<>();
        if (projectDir != null) {
            Path projMem = projectDir.resolve(".kompile").resolve("memory");
            if (Files.isDirectory(projMem, LinkOption.NOFOLLOW_LINKS)) {
                dirs.put("project", projMem);
            }
        }
        Path globalMem = mounts.scopeRoot().resolve("memory");
        if (Files.isDirectory(globalMem, LinkOption.NOFOLLOW_LINKS)
                && !dirs.values().contains(globalMem)) {
            dirs.put("global", globalMem);
        }

        Set<String> seenFiles = new LinkedHashSet<>();
        for (Map.Entry<String, Path> entry : dirs.entrySet()) {
            String scope = entry.getKey();
            Path dir = entry.getValue();
            boolean indexed = false;
            int beforeCount = out.size();
            if (!regex && !caseSensitive) {
                try (MemorySearchIndex idx = new MemorySearchIndex(dir)) {
                    idx.open();
                    List<Map<String, Object>> results = idx.search(query, memoryType, limit);
                    indexed = true;
                    for (Map<String, Object> row : results) {
                        String file = String.valueOf(row.getOrDefault("file", ""));
                        if (file.isEmpty() || !seenFiles.add(file)) continue;
                        ObjectNode hit = SyncProtocol.mapper().createObjectNode();
                        hit.put("component", SyncCatalog.MEMORIES);
                        hit.put("path", file);
                        hit.put("scope", scope);
                        hit.put("name", String.valueOf(row.getOrDefault("name", file)));
                        String type = String.valueOf(row.getOrDefault("type", ""));
                        if (!type.isEmpty()) hit.put("memoryType", type);
                        String desc = String.valueOf(row.getOrDefault("description", ""));
                        if (!desc.isEmpty()) hit.put("description", desc);
                        String body = String.valueOf(row.getOrDefault("body", ""));
                        String snippetText = !desc.isEmpty() && !body.isEmpty()
                                ? desc + "\n" + body
                                : (!body.isEmpty() ? body : desc);
                        hit.put("snippet", truncate(snippetText.trim(), MAX_SNIPPET_CHARS));
                        Object scoreObj = row.get("score");
                        double score = (scoreObj instanceof Number n) ? (100.0 - n.doubleValue()) : 80.0;
                        hit.put("score", Math.max(1.0, score));
                        out.add(hit);
                    }
                } catch (Exception ignored) {
                    // Fall back to direct markdown scan below.
                }
            }
            if (!indexed || out.size() == beforeCount) {
                scanMemoryDirDirect(dir, scope, query, compiledPattern, regex, caseSensitive, limit, seenFiles, out);
            }
        }
    }

    private void scanMemoryDirDirect(Path dir, String scope, String query, Pattern compiledPattern,
                                     boolean regex, boolean caseSensitive, int limit,
                                     Set<String> seenFiles, List<ObjectNode> out) throws IOException {
        List<String> tokens = tokenize(query);
        int found = 0;
        try (Stream<Path> files = Files.list(dir)) {
            List<Path> mdFiles = files
                    .filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)
                            && p.getFileName().toString().endsWith(".md"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
            for (Path file : mdFiles) {
                if (found >= limit) break;
                String name = file.getFileName().toString();
                if (seenFiles.contains(name) || Files.size(file) > MAX_SCAN_FILE_BYTES) continue;
                int lineNo = 0;
                int firstMatch = -1;
                int matchCount = 0;
                StringBuilder snippet = new StringBuilder();
                try (BufferedReader br = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        lineNo++;
                        if (lineMatches(line, query, tokens, compiledPattern, regex, caseSensitive)) {
                            if (firstMatch < 0) firstMatch = lineNo;
                            matchCount++;
                            if (snippet.length() < MAX_SNIPPET_CHARS) {
                                snippet.append(lineNo).append(": ").append(truncate(line, 300)).append('\n');
                            }
                        }
                    }
                }
                if (matchCount == 0) continue;
                seenFiles.add(name);
                ObjectNode hit = SyncProtocol.mapper().createObjectNode();
                hit.put("component", SyncCatalog.MEMORIES);
                hit.put("path", name);
                hit.put("scope", scope);
                hit.put("line", firstMatch);
                hit.put("snippet", truncate(snippet.toString().trim(), MAX_SNIPPET_CHARS));
                hit.put("score", 50.0 + Math.min(matchCount, 50));
                out.add(hit);
                found++;
            }
        }
    }

    private void searchGenericComponents(List<String> components, String query, Pattern compiledPattern,
                                         boolean regex, boolean caseSensitive, int limit,
                                         List<ObjectNode> out) throws IOException {
        Map<String, List<SyncEntry>> inv = SyncInventoryScanner.scan(mounts, components);
        List<String> tokens = tokenize(query);
        int found = 0;
        for (Map.Entry<String, List<SyncEntry>> compEntry : inv.entrySet()) {
            String component = compEntry.getKey();
            for (SyncEntry entry : compEntry.getValue()) {
                if (found >= limit) return;
                if (entry.isDeletion() || entry.size() > MAX_SCAN_FILE_BYTES) continue;
                byte[] bytes;
                try {
                    bytes = mounts.read(entry);
                } catch (IOException ignored) {
                    continue;
                }
                if (looksBinary(bytes)) continue;
                String text = new String(bytes, StandardCharsets.UTF_8);
                String[] lines = text.split("\\r?\\n");
                int firstMatch = -1;
                int matchCount = 0;
                StringBuilder snippet = new StringBuilder();
                for (int i = 0; i < lines.length; i++) {
                    if (lineMatches(lines[i], query, tokens, compiledPattern, regex, caseSensitive)) {
                        if (firstMatch < 0) firstMatch = i + 1;
                        matchCount++;
                        if (snippet.length() < MAX_SNIPPET_CHARS) {
                            snippet.append(i + 1).append(": ").append(truncate(lines[i], 300)).append('\n');
                        }
                    }
                }
                if (matchCount == 0) continue;
                ObjectNode hit = SyncProtocol.mapper().createObjectNode();
                hit.put("component", component);
                hit.put("path", entry.relativePath());
                hit.put("line", firstMatch);
                hit.put("snippet", truncate(snippet.toString().trim(), MAX_SNIPPET_CHARS));
                hit.put("score", 40.0 + Math.min(matchCount, 50));
                out.add(hit);
                found++;
            }
        }
    }

    private Path resolveReadableFile(String component, String rawPath, String scope) throws IOException {
        if (rawPath.contains("..") || rawPath.contains("\\") || rawPath.indexOf('\0') >= 0) {
            throw new IOException("Invalid path: " + rawPath);
        }
        if (SyncCatalog.TRANSCRIPTS.equals(component)) {
            if (rawPath.contains("/")) {
                throw new IOException("Transcript path must be a session id or filename.");
            }
            Path convDir = mounts.scopeRoot().resolve("conversations");
            if (!Files.isDirectory(convDir, LinkOption.NOFOLLOW_LINKS)) {
                return null;
            }
            String filename = rawPath.endsWith(".txt") ? rawPath : rawPath + ".txt";
            Path direct = convDir.resolve(filename).normalize();
            if (direct.getParent().equals(convDir) && Files.isRegularFile(direct, LinkOption.NOFOLLOW_LINKS)) {
                return direct;
            }
            // Prefix resolution for session IDs.
            String prefix = rawPath.endsWith(".txt") ? rawPath.substring(0, rawPath.length() - 4) : rawPath;
            try (Stream<Path> files = Files.list(convDir)) {
                List<Path> matches = files
                        .filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                        .filter(p -> {
                            String n = p.getFileName().toString();
                            return n.endsWith(".txt") && n.startsWith(prefix);
                        })
                        .toList();
                if (matches.size() == 1) {
                    return matches.get(0);
                }
                if (matches.size() > 1) {
                    throw new IOException("Ambiguous session prefix on peer: " + prefix);
                }
            }
            return null;
        }
        if (SyncCatalog.MEMORIES.equals(component)) {
            if (rawPath.contains("/")) {
                throw new IOException("Memory file must be a top-level filename.");
            }
            if ("project".equals(scope) && projectDir != null) {
                Path projMem = projectDir.resolve(".kompile").resolve("memory");
                Path candidate = projMem.resolve(rawPath).normalize();
                if (candidate.getParent().equals(projMem) && Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) {
                    return candidate;
                }
            }
            Path globalMem = mounts.scopeRoot().resolve("memory");
            Path candidate = globalMem.resolve(rawPath).normalize();
            if (candidate.getParent().equals(globalMem) && Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) {
                return candidate;
            }
            // If scope wasn't project but file lives in listener project memory, fall back cleanly.
            if (!"project".equals(scope) && projectDir != null) {
                Path projMem = projectDir.resolve(".kompile").resolve("memory");
                Path projCandidate = projMem.resolve(rawPath).normalize();
                if (projCandidate.getParent().equals(projMem) && Files.isRegularFile(projCandidate, LinkOption.NOFOLLOW_LINKS)) {
                    return projCandidate;
                }
            }
            return null;
        }
        // Generic allowlisted component: validate through SyncPaths.
        SyncEntry entry = SyncEntry.file(component, rawPath, "", 0, null);
        Path resolved = mounts.resolve(entry);
        if (Files.isSymbolicLink(resolved)) {
            throw new IOException("Refusing to read symlink: " + rawPath);
        }
        return resolved;
    }

    private static boolean lineMatches(String line, String query, List<String> tokens,
                                       Pattern compiledPattern, boolean regex, boolean caseSensitive) {
        if (regex && compiledPattern != null) {
            Matcher m = compiledPattern.matcher(line);
            return m.find();
        }
        if (caseSensitive) {
            if (line.contains(query)) return true;
            return tokens.size() > 1 && tokens.stream().allMatch(line::contains);
        }
        String lower = line.toLowerCase(Locale.ROOT);
        if (lower.contains(query.toLowerCase(Locale.ROOT))) return true;
        return tokens.size() > 1 && tokens.stream().allMatch(lower::contains);
    }

    private static List<String> tokenize(String query) {
        List<String> out = new ArrayList<>();
        for (String part : query.toLowerCase(Locale.ROOT).split("[^a-z0-9_.-]+")) {
            if (part.length() >= 2) {
                out.add(part);
            }
        }
        return out;
    }

    private static boolean looksBinary(byte[] bytes) {
        int check = Math.min(bytes.length, 4096);
        for (int i = 0; i < check; i++) {
            if (bytes[i] == 0) return true;
        }
        return false;
    }

    private static String truncate(String text, int maxChars) {
        if (text == null) return "";
        if (text.length() <= maxChars) return text;
        return text.substring(0, maxChars) + "...";
    }
}
