/*
 *   Copyright 2025 Kompile Inc.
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

package ai.kompile.cli.main.chat.tools;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Collapses duplicate long-term memories in one memory directory.
 *
 * <p>Two typed memories of the same type are one memory when their bodies are near
 * duplicates, or when their names describe the same series — the name with dates and
 * attempt/run numbers removed — and their bodies share vocabulary. Each group keeps its
 * newest file: that file's frontmatter, then its body, then only the paragraphs of the
 * older members it does not already say. The older files are deleted and the
 * {@code MEMORY.md} index is rewritten to point at the survivors, with duplicate and
 * dangling pointers dropped.
 *
 * <p>{@link #plan} never writes; {@link #apply} copies every file it touches to
 * {@code memory-backups/compaction-<timestamp>/} beside the memory directory first, so a
 * compaction is reversible by copying the backup back.
 */
public final class MemoryCompactor {

    /** Body similarity at or above which two memories say the same thing. */
    static final double NEAR_DUPLICATE = 0.8;
    /** Vocabulary two members of one named series must share; guards against name collisions. */
    static final double SERIES_FLOOR = 0.25;
    /** Share of the smaller body the larger must contain for the smaller to be subsumed. */
    private static final double CONTAINMENT = 0.95;
    private static final int MIN_CONTAINED_TOKENS = 15;
    private static final int MAX_LISTED_GROUPS = 40;
    private static final String MERGED_HEADING = "## Merged from: ";
    private static final String PARAPHRASE_HINT = "Only lexical duplicates are detected. Memories that say the "
            + "same thing in different words: memory action=merge names=[a.md, b.md] content=<the merged memory>.\n";

    private static final Set<String> SERIES_MARKERS = Set.of("attempt", "run", "try", "pass", "v");
    private static final Pattern NUMBERED_MARKER = Pattern.compile("(attempt|run|try|pass|v)[0-9]+");
    private static final Pattern TOKEN = Pattern.compile("[a-z0-9]+");
    private static final Pattern LINK = Pattern.compile("\\]\\(([^)\\s]+\\.md)\\)");
    private static final DateTimeFormatter BACKUP_STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault());
    private static final DateTimeFormatter DAY =
            DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneId.systemDefault());

    private MemoryCompactor() {
    }

    /** One typed memory file as the compactor sees it. */
    public record Entry(Path file, String name, String description, String type, String frontmatter,
                        String body, long modified, Set<String> tokens, Set<String> seriesKeys) {
        public String fileName() { return file.getFileName().toString(); }
    }

    /** Memories that collapse into {@code survivor}; {@code merged} is newest first. */
    public record Group(Entry survivor, List<Entry> merged, String reason) {
    }

    /** What a compaction would do (or did) to one memory directory. */
    public record Plan(Path memoryDir, int scanned, List<Group> groups, Path backup) {
        public int filesRemoved() {
            return groups.stream().mapToInt(g -> g.merged().size()).sum();
        }

        public boolean isEmpty() { return groups.isEmpty(); }

        public String render(boolean applied) {
            StringBuilder sb = new StringBuilder();
            sb.append("Scanned ").append(scanned).append(" typed memories in ").append(memoryDir).append(".\n");
            if (groups.isEmpty()) {
                sb.append("No duplicate memories found.\n").append(PARAPHRASE_HINT);
                return sb.toString();
            }
            sb.append(applied ? "Collapsed " : "Would collapse ").append(filesRemoved())
                    .append(" duplicate file(s) into ").append(groups.size()).append(" memor")
                    .append(groups.size() == 1 ? "y" : "ies").append(":\n");
            int listed = 0;
            for (Group group : groups) {
                if (listed++ == MAX_LISTED_GROUPS) {
                    sb.append("  ... and ").append(groups.size() - MAX_LISTED_GROUPS).append(" more group(s)\n");
                    break;
                }
                sb.append("  [").append(group.survivor().type()).append("] ")
                        .append(group.survivor().fileName()).append(" <- ");
                List<String> names = new ArrayList<>();
                for (Entry e : group.merged()) names.add(e.fileName());
                sb.append(String.join(", ", names)).append(" (").append(group.reason()).append(")\n");
            }
            if (applied) {
                sb.append("Backup of every touched file and MEMORY.md: ").append(backup).append("\n");
            } else {
                sb.append("Dry run: nothing changed. Re-run with apply=true (or /memory compact apply) to collapse.\n");
            }
            return sb.append(PARAPHRASE_HINT).toString();
        }
    }

    /** Reads {@code memoryDir} and groups its duplicate memories; writes nothing. */
    public static Plan plan(Path memoryDir) throws IOException {
        List<Entry> entries = scan(memoryDir);
        return new Plan(memoryDir, entries.size(), group(entries), null);
    }

    /** Plans, backs up, merges each group into its survivor, and rewrites MEMORY.md. */
    public static Plan apply(Path memoryDir) throws IOException {
        Plan plan = plan(memoryDir);
        if (plan.isEmpty()) return plan;
        Path backup = backupDirectory(memoryDir);
        Files.createDirectories(backup);
        Path index = memoryDir.resolve("MEMORY.md");
        if (Files.exists(index)) {
            Files.copy(index, backup.resolve("MEMORY.md"), StandardCopyOption.REPLACE_EXISTING);
        }
        Map<String, String> redirects = new HashMap<>();
        Map<String, Entry> survivors = new LinkedHashMap<>();
        for (Group group : plan.groups()) {
            survivors.put(group.survivor().fileName(), group.survivor());
            Files.copy(group.survivor().file(), backup.resolve(group.survivor().fileName()),
                    StandardCopyOption.REPLACE_EXISTING);
            for (Entry e : group.merged()) {
                Files.copy(e.file(), backup.resolve(e.fileName()), StandardCopyOption.REPLACE_EXISTING);
            }
            String body = mergeBodies(group.survivor().body(), group.merged(), backup);
            MemoryTool.writeAtomically(group.survivor().file(), group.survivor().frontmatter() + "\n\n" + body);
            for (Entry e : group.merged()) {
                Files.deleteIfExists(e.file());
                redirects.put(e.fileName(), group.survivor().fileName());
            }
        }
        rewriteIndex(memoryDir, survivors, redirects, false);
        return new Plan(memoryDir, plan.scanned(), plan.groups(), backup);
    }

    /** The memory {@link #merge} produced from {@code merged}. */
    public record Merge(String fileName, String name, List<String> merged, Path backup) {
        public String render() {
            return "Merged " + merged.size() + " memories into " + fileName + " ('" + name + "'): "
                    + String.join(", ", merged) + "\nBackup of every member and MEMORY.md: " + backup + "\n";
        }
    }

    /**
     * Collapses the named memories into one: the duplicates no similarity measure finds,
     * such as one rule saved twice in different words. {@code content} is the merged memory
     * as the caller wrote it; when blank, the newest member's body plus what the others
     * add. The result keeps the newest member's file unless {@code name} names another;
     * every member and the index are backed up first.
     *
     * @param members file names ({@code rule.md}) or memory names of at least two memories
     */
    public static Merge merge(Path memoryDir, List<String> members, String name, String type,
                              String description, String content) throws IOException {
        List<Entry> all = scan(memoryDir);
        List<Entry> chosen = new ArrayList<>();
        for (String ref : members) {
            Entry e = resolve(all, ref);
            if (e == null) throw new IllegalArgumentException("No typed memory matches '" + ref + "'");
            if (!chosen.contains(e)) chosen.add(e);
        }
        if (chosen.size() < 2) {
            throw new IllegalArgumentException("merge needs at least two distinct memories (got " + chosen.size() + ")");
        }
        chosen.sort(Comparator.comparingLong(Entry::modified).reversed().thenComparing(Entry::fileName));
        Entry newest = chosen.get(0);
        boolean mixedTypes = chosen.stream().anyMatch(e -> !e.type().equals(newest.type()));
        String mergedType = blank(type) ? newest.type() : type.strip().toLowerCase(Locale.ROOT);
        if (blank(type) && mixedTypes) {
            throw new IllegalArgumentException("The memories have different types; pass memoryType for the merged one");
        }
        if (!MemoryTool.MEMORY_TYPES.contains(mergedType)) {
            throw new IllegalArgumentException("memoryType must be one of " + MemoryTool.MEMORY_TYPES);
        }
        String mergedName = blank(name) ? newest.name() : name.strip();
        String fileName = blank(name) ? newest.fileName() : MemoryTool.slug(mergedName) + ".md";
        if (Files.exists(memoryDir.resolve(fileName)) && chosen.stream().noneMatch(e -> e.fileName().equals(fileName))) {
            throw new IllegalArgumentException(fileName + " already holds another memory; include it or choose another name");
        }

        Path backup = backupDirectory(memoryDir);
        Files.createDirectories(backup);
        Path index = memoryDir.resolve("MEMORY.md");
        if (Files.exists(index)) Files.copy(index, backup.resolve("MEMORY.md"), StandardCopyOption.REPLACE_EXISTING);
        for (Entry e : chosen) Files.copy(e.file(), backup.resolve(e.fileName()), StandardCopyOption.REPLACE_EXISTING);

        String body = blank(content)
                ? mergeBodies(newest.body(), chosen.subList(1, chosen.size()), backup)
                : content.strip() + "\n";
        String mergedDescription = !blank(description) ? description.strip()
                : !blank(newest.description()) ? newest.description() : MemoryTool.derivedDescription(body);
        String frontmatter = "---\nname: " + MemoryTool.yamlEscape(mergedName)
                + "\ndescription: " + MemoryTool.yamlEscape(mergedDescription)
                + "\ntype: " + mergedType + "\n---";
        String text = frontmatter + "\n\n" + body;
        if (text.length() > MemoryTool.MAX_MEMORY_FILE_SIZE) {
            throw new IllegalArgumentException("Merged memory too large (" + text.length() + " chars). Max: "
                    + MemoryTool.MAX_MEMORY_FILE_SIZE + "; pass a shorter content");
        }
        Path target = memoryDir.resolve(fileName);
        MemoryTool.writeAtomically(target, text);
        Map<String, String> redirects = new HashMap<>();
        List<String> mergedFiles = new ArrayList<>();
        for (Entry e : chosen) {
            mergedFiles.add(e.fileName());
            if (e.fileName().equals(fileName)) continue;
            Files.deleteIfExists(e.file());
            redirects.put(e.fileName(), fileName);
        }
        Entry survivor = entry(target, mergedName, mergedDescription, mergedType, frontmatter, body,
                System.currentTimeMillis());
        rewriteIndex(memoryDir, Map.of(fileName, survivor), redirects, true);
        return new Merge(fileName, mergedName, mergedFiles, backup);
    }

    private static Entry resolve(List<Entry> entries, String ref) {
        if (blank(ref)) return null;
        String wanted = ref.strip();
        String asFile = Path.of(wanted).getFileName().toString();
        if (!asFile.endsWith(".md")) asFile = asFile + ".md";
        String slugFile = MemoryTool.slug(wanted) + ".md";
        for (Entry e : entries) if (e.fileName().equals(asFile)) return e;
        for (Entry e : entries) if (e.fileName().equals(slugFile)) return e;
        for (Entry e : entries) if (e.name().equalsIgnoreCase(wanted)) return e;
        return null;
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    /**
     * The existing memory a new one of {@code type} would duplicate, or null. Save uses
     * this so it never creates what {@link #plan} would collapse.
     */
    static Entry findDuplicate(Path memoryDir, String type, String name, String body,
                               String excludeFileName) throws IOException {
        Entry candidate = entry(memoryDir.resolve("_candidate_.md"), name, "", type, "", body, Long.MAX_VALUE);
        Entry best = null;
        double bestScore = 0;
        for (Entry existing : scan(memoryDir)) {
            if (!existing.type().equals(type) || existing.fileName().equals(excludeFileName)) continue;
            String reason = duplicateReason(candidate, existing);
            if (reason == null) continue;
            double score = jaccard(candidate.tokens(), existing.tokens());
            if (best == null || score > bestScore) {
                best = existing;
                bestScore = score;
            }
        }
        return best;
    }

    /** The survivor's body followed by what each older member says that it does not. */
    static String mergeBodies(String survivorBody, List<Entry> older, Path backup) {
        StringBuilder merged = new StringBuilder(survivorBody.strip()).append("\n");
        List<Set<String>> kept = new ArrayList<>();
        Set<String> keptText = new HashSet<>();
        for (String paragraph : paragraphs(survivorBody)) {
            kept.add(tokens(paragraph));
            keptText.add(normalize(paragraph));
        }
        List<String> omitted = new ArrayList<>();
        for (Entry e : older) {
            List<String> novel = new ArrayList<>();
            for (String paragraph : paragraphs(e.body())) {
                if (isKnown(paragraph, kept, keptText)) continue;
                novel.add(paragraph);
                kept.add(tokens(paragraph));
                keptText.add(normalize(paragraph));
            }
            if (novel.isEmpty()) continue;
            String section = "\n" + MERGED_HEADING + e.name() + " (" + e.fileName() + ", "
                    + DAY.format(Instant.ofEpochMilli(e.modified())) + ")\n\n"
                    + String.join("\n\n", novel) + "\n";
            if (merged.length() + section.length() > MemoryTool.MAX_MEMORY_FILE_SIZE - 400) {
                omitted.add(e.fileName());
            } else {
                merged.append(section);
            }
        }
        if (!omitted.isEmpty()) {
            merged.append("\n_Older notes omitted for size: ").append(String.join(", ", omitted));
            if (backup != null) merged.append(" (backup: ").append(backup).append(")");
            merged.append("_\n");
        }
        return merged.toString();
    }

    // ── grouping ─────────────────────────────────────────────────────────

    private static List<Group> group(List<Entry> entries) {
        int n = entries.size();
        int[] parent = new int[n];
        String[] reasons = new String[n];
        for (int i = 0; i < n; i++) parent[i] = i;
        for (int i = 0; i < n; i++) {
            for (int j = i + 1; j < n; j++) {
                Entry a = entries.get(i);
                Entry b = entries.get(j);
                if (!a.type().equals(b.type())) continue;
                String reason = duplicateReason(a, b);
                if (reason == null) continue;
                int ra = find(parent, i);
                int rb = find(parent, j);
                if (ra != rb) {
                    parent[rb] = ra;
                    if (reasons[ra] == null) reasons[ra] = reasons[rb] != null ? reasons[rb] : reason;
                }
            }
        }
        Map<Integer, List<Entry>> members = new LinkedHashMap<>();
        for (int i = 0; i < n; i++) {
            members.computeIfAbsent(find(parent, i), k -> new ArrayList<>()).add(entries.get(i));
        }
        List<Group> groups = new ArrayList<>();
        for (Map.Entry<Integer, List<Entry>> m : members.entrySet()) {
            List<Entry> list = m.getValue();
            if (list.size() < 2) continue;
            list.sort(Comparator.comparingLong(Entry::modified).reversed()
                    .thenComparing(Entry::fileName));
            String reason = reasons[m.getKey()];
            groups.add(new Group(list.get(0), List.copyOf(list.subList(1, list.size())),
                    reason == null ? "duplicate" : reason));
        }
        groups.sort(Comparator.comparing((Group g) -> g.survivor().type())
                .thenComparing(g -> g.survivor().fileName()));
        return groups;
    }

    /** Why {@code a} and {@code b} are the same memory, or null when they are not. */
    private static String duplicateReason(Entry a, Entry b) {
        double similarity = jaccard(a.tokens(), b.tokens());
        if (similarity >= NEAR_DUPLICATE) {
            return similarity >= 0.999 ? "identical content" : "near-duplicate content";
        }
        int smaller = Math.min(a.tokens().size(), b.tokens().size());
        if (smaller >= MIN_CONTAINED_TOKENS && containment(a.tokens(), b.tokens()) >= CONTAINMENT) {
            return "one contains the other";
        }
        for (String key : a.seriesKeys()) {
            if (b.seriesKeys().contains(key) && similarity >= SERIES_FLOOR) {
                return "same series '" + key + "'";
            }
        }
        return null;
    }

    private static int find(int[] parent, int i) {
        while (parent[i] != i) {
            parent[i] = parent[parent[i]];
            i = parent[i];
        }
        return i;
    }

    // ── scanning ─────────────────────────────────────────────────────────

    static List<Entry> scan(Path memoryDir) throws IOException {
        List<Entry> entries = new ArrayList<>();
        if (!Files.isDirectory(memoryDir)) return entries;
        List<Path> files;
        try (Stream<Path> stream = Files.list(memoryDir)) {
            files = stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".md"))
                    .filter(p -> !p.getFileName().toString().equals("MEMORY.md"))
                    .sorted()
                    .toList();
        }
        for (Path file : files) {
            String content;
            try {
                content = Files.readString(file, StandardCharsets.UTF_8);
            } catch (IOException e) {
                continue;
            }
            MemoryTool.Frontmatter fm = MemoryTool.parseFrontmatter(content);
            if (fm == null || !MemoryTool.MEMORY_TYPES.contains(fm.type)) continue;
            String frontmatter = content.substring(0, content.length() - fm.body.length()).stripTrailing();
            entries.add(entry(file, fm.name, fm.description, fm.type, frontmatter, fm.body,
                    Files.getLastModifiedTime(file).toMillis()));
        }
        return entries;
    }

    private static Entry entry(Path file, String name, String description, String type,
                               String frontmatter, String body, long modified) {
        Set<String> keys = new HashSet<>();
        String stem = file.getFileName().toString().replaceFirst("\\.md$", "");
        if (!stem.equals("_candidate_")) addSeriesKey(keys, stem);
        addSeriesKey(keys, name);
        // Merge headings name other files and dates; they say nothing about the memory.
        String content = body.replaceAll("(?m)^" + Pattern.quote(MERGED_HEADING) + ".*$", "");
        return new Entry(file, name == null || name.isBlank() ? stem : name, description, type,
                frontmatter, body, modified, tokens(content), keys);
    }

    /**
     * A name with its dates, attempt/run numbers and bare numbers removed; kept only when
     * at least two words remain, so a short generic name never merges unrelated memories.
     */
    static String seriesKey(String name) {
        if (name == null) return null;
        List<String> words = new ArrayList<>();
        Matcher m = TOKEN.matcher(name.toLowerCase(Locale.ROOT));
        while (m.find()) {
            String word = m.group();
            if (word.chars().allMatch(Character::isDigit)) continue;
            if (SERIES_MARKERS.contains(word) || NUMBERED_MARKER.matcher(word).matches()) continue;
            words.add(word);
        }
        return words.size() < 2 ? null : String.join("_", words);
    }

    private static void addSeriesKey(Set<String> keys, String name) {
        String key = seriesKey(name);
        if (key != null) keys.add(key);
    }

    // ── text similarity ──────────────────────────────────────────────────

    static Set<String> tokens(String text) {
        Set<String> tokens = new HashSet<>();
        if (text == null) return tokens;
        Matcher m = TOKEN.matcher(text.toLowerCase(Locale.ROOT));
        while (m.find()) {
            if (m.group().length() >= 3) tokens.add(m.group());
        }
        return tokens;
    }

    static double jaccard(Set<String> a, Set<String> b) {
        if (a.isEmpty() && b.isEmpty()) return 1.0;
        int overlap = overlap(a, b);
        return (double) overlap / (a.size() + b.size() - overlap);
    }

    private static double containment(Set<String> a, Set<String> b) {
        int smaller = Math.min(a.size(), b.size());
        return smaller == 0 ? 0 : (double) overlap(a, b) / smaller;
    }

    private static int overlap(Set<String> a, Set<String> b) {
        Set<String> small = a.size() <= b.size() ? a : b;
        Set<String> large = small == a ? b : a;
        int overlap = 0;
        for (String t : small) if (large.contains(t)) overlap++;
        return overlap;
    }

    private static List<String> paragraphs(String body) {
        List<String> out = new ArrayList<>();
        for (String p : body.strip().split("\\n\\s*\\n")) {
            if (!p.isBlank()) out.add(p.strip());
        }
        return out;
    }

    private static boolean isKnown(String paragraph, List<Set<String>> kept, Set<String> keptText) {
        // An earlier merge's heading is structure, not content: its novel paragraphs are
        // carried under the new heading, so merging again never nests headings.
        if (paragraph.startsWith(MERGED_HEADING) || keptText.contains(normalize(paragraph))) return true;
        Set<String> t = tokens(paragraph);
        if (t.size() < 3) return false;
        for (Set<String> k : kept) {
            if (jaccard(t, k) >= NEAR_DUPLICATE || (t.size() >= 5 && containment(t, k) >= CONTAINMENT
                    && k.size() >= t.size())) {
                return true;
            }
        }
        return false;
    }

    private static String normalize(String text) {
        return text.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").strip();
    }

    // ── index ────────────────────────────────────────────────────────────

    /**
     * Points every index link at a surviving file. A single-entry line for a merged file
     * becomes the survivor's line in its place (so a curated section keeps it), a link in a
     * grouped line is redirected, and single-entry lines are deduplicated by target with
     * dangling ones dropped. {@code refresh} rewrites the survivors' own lines too, for a
     * merge that changed their name or description.
     */
    static void rewriteIndex(Path memoryDir, Map<String, Entry> survivors, Map<String, String> redirects,
                             boolean refresh) throws IOException {
        Path index = memoryDir.resolve("MEMORY.md");
        List<String> lines = Files.exists(index)
                ? new ArrayList<>(Files.readAllLines(index, StandardCharsets.UTF_8)) : new ArrayList<>();
        List<String> out = new ArrayList<>();
        Set<String> seenTargets = new HashSet<>();
        for (String line : lines) {
            List<String> targets = links(line);
            boolean entryLine = line.strip().startsWith("- [") && targets.size() == 1;
            if (entryLine) {
                String target = targets.get(0);
                String current = redirects.getOrDefault(target, target);
                if (!current.contains("/") && !Files.exists(memoryDir.resolve(current))) continue;
                if (!seenTargets.add(current)) continue;
                Entry survivor = survivors.get(current);
                boolean regenerate = survivor != null && (refresh || !current.equals(target));
                out.add(regenerate ? indexLine(survivor) : line);
                continue;
            }
            String rewritten = line;
            for (String target : targets) {
                String survivor = redirects.get(target);
                if (survivor != null) rewritten = rewritten.replace("](" + target + ")", "](" + survivor + ")");
            }
            out.add(rewritten);
        }
        for (Entry survivor : survivors.values()) {
            if (seenTargets.contains(survivor.fileName()) || referenced(out, survivor.fileName())) continue;
            if (out.isEmpty()) {
                out.add("# Kompile Memory Index");
                out.add("");
            }
            out.add(indexLine(survivor));
        }
        Files.createDirectories(memoryDir);
        MemoryTool.writeAtomically(index, String.join("\n", out) + "\n");
    }

    /** The line MemoryTool's save writes for a typed memory. */
    private static String indexLine(Entry e) {
        String hook = blank(e.description()) ? e.name() : e.description();
        if (hook.length() > 120) hook = hook.substring(0, 117) + "...";
        return "- [" + e.name().replace("[", "\\[").replace("]", "\\]") + "](" + e.fileName()
                + ") — [" + e.type() + "] " + hook;
    }

    private static boolean referenced(List<String> lines, String fileName) {
        for (String line : lines) if (line.contains("](" + fileName + ")")) return true;
        return false;
    }

    private static List<String> links(String line) {
        List<String> targets = new ArrayList<>();
        Matcher m = LINK.matcher(line);
        while (m.find()) targets.add(m.group(1));
        return targets;
    }

    private static Path backupDirectory(Path memoryDir) {
        Path parent = memoryDir.toAbsolutePath().getParent();
        Path root = (parent == null ? memoryDir : parent).resolve("memory-backups");
        Path dir = root.resolve("compaction-" + BACKUP_STAMP.format(Instant.now()));
        int suffix = 1;
        while (Files.exists(dir)) {
            dir = root.resolve("compaction-" + BACKUP_STAMP.format(Instant.now()) + "-" + suffix++);
        }
        return dir;
    }
}
