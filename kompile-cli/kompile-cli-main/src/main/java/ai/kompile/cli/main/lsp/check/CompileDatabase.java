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

package ai.kompile.cli.main.lsp.check;

import ai.kompile.utils.HashUtils;
import com.fasterxml.jackson.core.JsonEncoding;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One parsed {@code compile_commands.json}: which sources it compiles and with what flags.
 *
 * <p>It answers the ownership questions a fail-closed check needs — does this database compile
 * the file exactly, does it compile anything in the file's directory, which of its translation
 * units directly {@code #include} a header (resolved through each row's own include path, not a
 * basename guess) — and produces the database directory handed to clangd. Rows clangd cannot
 * use as recorded (nvcc drivers, compiler-cache launchers) are rewritten into a private copy
 * under the kompile cache; clean databases are used in place.</p>
 */
public final class CompileDatabase {

    /** One compile row, with response files expanded and launchers stripped. */
    public record Entry(Path source, Path directory, List<String> arguments) {
        public String driver() {
            return arguments.isEmpty() ? "" : arguments.get(0);
        }

        public boolean nvcc() {
            return !arguments.isEmpty() && NvccTranslator.isNvcc(driver());
        }
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Set<String> LAUNCHERS = Set.of("ccache", "sccache", "smart_ccache.sh", "distcc", "icecc");
    private static final Pattern INCLUDE = Pattern.compile(
            "^\\s*#\\s*(?:include|import|include_next)\\s*([<\"])([^>\"]+)[>\"]", Pattern.MULTILINE);
    private static final Map<Path, CompileDatabase> CACHE = new ConcurrentHashMap<>();
    private static final Map<Path, CachedIncludes> INCLUDE_CACHE = new ConcurrentHashMap<>();

    private final Path file;
    private final long mtime;
    private final long size;
    private final List<Entry> entries;
    private final Map<Path, List<Entry>> bySource;
    private final Set<Path> directories;
    private final boolean needsRewrite;

    private CompileDatabase(Path file, long mtime, long size, List<Entry> entries, boolean needsRewrite) {
        this.file = file;
        this.mtime = mtime;
        this.size = size;
        this.entries = List.copyOf(entries);
        Map<Path, List<Entry>> index = new LinkedHashMap<>();
        Set<Path> dirs = new HashSet<>();
        for (Entry e : entries) {
            index.computeIfAbsent(e.source(), k -> new ArrayList<>()).add(e);
            if (e.source().getParent() != null) {
                dirs.add(e.source().getParent());
            }
        }
        this.bySource = Collections.unmodifiableMap(index);
        this.directories = Collections.unmodifiableSet(dirs);
        this.needsRewrite = needsRewrite;
    }

    // ── Loading ──────────────────────────────────────────────────────────────

    /**
     * The database file for a build directory or a direct path: {@code <dir>/compile_commands.json},
     * else exactly one {@code <dir>/*}{@code /compile_commands.json} (a nested platform level).
     */
    public static Path locate(Path buildDirOrFile) throws IOException {
        Path p = buildDirOrFile.toAbsolutePath().normalize();
        if (Files.isRegularFile(p)) {
            return p;
        }
        Path direct = p.resolve("compile_commands.json");
        if (Files.isRegularFile(direct)) {
            return direct;
        }
        if (!Files.isDirectory(p)) {
            throw new IOException("no compile database at " + p);
        }
        List<Path> nested = new ArrayList<>();
        try (DirectoryStream<Path> children = Files.newDirectoryStream(p, Files::isDirectory)) {
            for (Path child : children) {
                Path candidate = child.resolve("compile_commands.json");
                if (Files.isRegularFile(candidate)) {
                    nested.add(candidate);
                }
            }
        }
        if (nested.size() != 1) {
            throw new IOException("expected exactly one compile_commands.json under " + p + ", found " + nested.size());
        }
        return nested.get(0);
    }

    /** Load (or reuse, while the file's mtime and size are unchanged) the database at {@code dbFile}. */
    public static CompileDatabase load(Path dbFile) throws IOException {
        Path key = dbFile.toAbsolutePath().normalize();
        long mtime = Files.getLastModifiedTime(key).toMillis();
        long size = Files.size(key);
        CompileDatabase cached = CACHE.get(key);
        if (cached != null && cached.mtime == mtime && cached.size == size) {
            return cached;
        }
        CompileDatabase parsed = parse(key, mtime, size);
        CACHE.put(key, parsed);
        return parsed;
    }

    private static CompileDatabase parse(Path dbFile, long mtime, long size) throws IOException {
        JsonNode root = MAPPER.readTree(dbFile.toFile());
        if (root == null || !root.isArray() || root.isEmpty()) {
            throw new IOException("empty or invalid compilation database: " + dbFile);
        }
        Path dbDir = dbFile.getParent();
        List<Entry> entries = new ArrayList<>(root.size());
        boolean rewrite = false;
        for (JsonNode row : root) {
            String fileField = row.path("file").asText("");
            String dirField = row.path("directory").asText("");
            if (fileField.isEmpty() || dirField.isEmpty()) {
                throw new IOException("invalid compile entry (file/directory missing) in " + dbFile);
            }
            Path directory = dbDir.resolve(dirField).toAbsolutePath().normalize();
            Path source = directory.resolve(fileField).toAbsolutePath().normalize();
            List<String> raw = new ArrayList<>();
            if (row.path("arguments").isArray()) {
                row.path("arguments").forEach(n -> raw.add(n.asText()));
            } else {
                raw.addAll(ShellWords.split(row.path("command").asText("")));
            }
            if (raw.isEmpty()) {
                throw new IOException("compile entry for " + source + " has no command in " + dbFile);
            }
            int launchers = 0;
            while (launchers < raw.size() && LAUNCHERS.contains(Path.of(raw.get(launchers)).getFileName().toString())) {
                launchers++;
            }
            List<String> args = expandResponseFiles(raw.subList(launchers, raw.size()), directory, new HashSet<>());
            Entry entry = new Entry(source, directory, List.copyOf(args));
            rewrite = rewrite || launchers > 0 || entry.nvcc();
            entries.add(entry);
        }
        return new CompileDatabase(dbFile, mtime, size, entries, rewrite);
    }

    private static List<String> expandResponseFiles(List<String> argv, Path directory, Set<Path> seen)
            throws IOException {
        List<String> out = new ArrayList<>(argv.size());
        for (int i = 0; i < argv.size(); i++) {
            String arg = argv.get(i);
            String response = null;
            if ((arg.equals("--options-file") || arg.equals("-optf")) && i + 1 < argv.size()) {
                response = argv.get(++i);
            } else if (arg.startsWith("--options-file=")) {
                response = arg.substring("--options-file=".length());
            } else if (arg.startsWith("@") && arg.length() > 1) {
                response = arg.substring(1);
            }
            if (response == null) {
                out.add(arg);
                continue;
            }
            Path path = directory.resolve(response).toAbsolutePath().normalize();
            if (!seen.add(path)) {
                throw new IOException("response-file cycle: " + path);
            }
            try {
                out.addAll(expandResponseFiles(ShellWords.split(Files.readString(path)), directory, seen));
            } catch (IOException | IllegalArgumentException e) {
                throw new IOException("cannot read response file " + path + ": " + e.getMessage(), e);
            } finally {
                seen.remove(path);
            }
        }
        return out;
    }

    // ── Ownership queries ────────────────────────────────────────────────────

    public Path file() {
        return file;
    }

    public List<Entry> entries() {
        return entries;
    }

    /** The rows that compile exactly {@code source} (one source may be compiled by several targets). */
    public List<Entry> exact(Path source) {
        return bySource.getOrDefault(source.toAbsolutePath().normalize(), List.of());
    }

    /** True if any row compiles a source in {@code directory}. */
    public boolean compilesDirectory(Path directory) {
        return directory != null && directories.contains(directory.toAbsolutePath().normalize());
    }

    /**
     * Translation units in this database that directly {@code #include} {@code header}, resolved
     * the way the row's compiler would search: quoted includes from the includer's directory, then
     * {@code -iquote}, {@code -I}, {@code -isystem}, {@code -idirafter} in order. Sorted by path.
     *
     * @param overlay unsaved replacement text by path (an includer staged in an overlay is read from there)
     */
    public List<Entry> directIncluders(Path header, Map<Path, String> overlay) {
        Path target = header.toAbsolutePath().normalize();
        String name = target.getFileName().toString();
        Set<Path> seenSources = new HashSet<>();
        List<Entry> found = new ArrayList<>();
        for (Entry e : entries) {
            if (!seenSources.add(e.source())) {
                continue;
            }
            List<String[]> includes = includesOf(e.source(), overlay);
            for (String[] inc : includes) {
                String spec = inc[1];
                // Cheap pre-filter: the spec must end with the header's file name.
                if (!spec.equals(name) && !spec.endsWith("/" + name)) {
                    continue;
                }
                if (resolves(e, spec, "\"".equals(inc[0]), target)) {
                    found.add(e);
                    break;
                }
            }
        }
        found.sort((a, b) -> a.source().compareTo(b.source()));
        return found;
    }

    private static boolean resolves(Entry e, String spec, boolean quoted, Path target) {
        List<Path> search = new ArrayList<>();
        if (quoted && e.source().getParent() != null) {
            search.add(e.source().getParent());
        }
        search.addAll(includeDirs(e, quoted));
        for (Path dir : search) {
            Path candidate = dir.resolve(spec).toAbsolutePath().normalize();
            if (candidate.equals(target)) {
                return true;
            }
            if (Files.isRegularFile(candidate)) {
                // An earlier search directory shadows the target.
                return false;
            }
        }
        return false;
    }

    private static List<Path> includeDirs(Entry e, boolean quoted) {
        List<Path> iquote = new ArrayList<>();
        List<Path> dashI = new ArrayList<>();
        List<Path> system = new ArrayList<>();
        List<Path> after = new ArrayList<>();
        List<String> args = e.arguments();
        for (int i = 1; i < args.size(); i++) {
            String a = args.get(i);
            String value;
            List<Path> bucket;
            if (a.equals("-iquote") || a.equals("-I") || a.equals("-isystem") || a.equals("-idirafter")
                    || a.equals("--include-path") || a.equals("--system-include")) {
                if (i + 1 >= args.size()) {
                    break;
                }
                value = args.get(++i);
                bucket = switch (a) {
                    case "-iquote" -> iquote;
                    case "-isystem", "--system-include" -> system;
                    case "-idirafter" -> after;
                    default -> dashI;
                };
            } else if (a.startsWith("-iquote")) {
                value = a.substring("-iquote".length());
                bucket = iquote;
            } else if (a.startsWith("-isystem")) {
                value = a.substring("-isystem".length());
                bucket = system;
            } else if (a.startsWith("-idirafter")) {
                value = a.substring("-idirafter".length());
                bucket = after;
            } else if (a.startsWith("--include-path=")) {
                value = a.substring("--include-path=".length());
                bucket = dashI;
            } else if (a.startsWith("-I") && a.length() > 2) {
                value = a.substring(2);
                bucket = dashI;
            } else {
                continue;
            }
            if (value.startsWith("=")) {
                value = value.substring(1);
            }
            if (!value.isEmpty()) {
                bucket.add(e.directory().resolve(value).toAbsolutePath().normalize());
            }
        }
        List<Path> out = new ArrayList<>();
        if (quoted) {
            out.addAll(iquote);
        }
        out.addAll(dashI);
        out.addAll(system);
        out.addAll(after);
        return out;
    }

    private static List<String[]> includesOf(Path source, Map<Path, String> overlay) {
        String staged = overlay.get(source);
        if (staged != null) {
            return parseIncludes(staged);
        }
        try {
            long mtime = Files.getLastModifiedTime(source).toMillis();
            long size = Files.size(source);
            CachedIncludes cached = INCLUDE_CACHE.get(source);
            if (cached != null && cached.mtime == mtime && cached.size == size) {
                return cached.includes;
            }
            List<String[]> includes = parseIncludes(Files.readString(source, StandardCharsets.UTF_8));
            INCLUDE_CACHE.put(source, new CachedIncludes(mtime, size, includes));
            return includes;
        } catch (IOException | RuntimeException e) {
            return List.of();
        }
    }

    static List<String[]> parseIncludes(String text) {
        List<String[]> out = new ArrayList<>();
        Matcher m = INCLUDE.matcher(text);
        while (m.find()) {
            out.add(new String[]{m.group(1), m.group(2).trim()});
        }
        return out;
    }

    private record CachedIncludes(long mtime, long size, List<String[]> includes) {
    }

    // ── clangd-facing database ───────────────────────────────────────────────

    /** Absolute host-compiler paths for clangd's {@code --query-driver} allow-list (never nvcc). */
    public Set<String> hostDrivers() {
        Set<String> out = new TreeSet<>();
        for (Entry e : entries) {
            String d = e.driver();
            if (!e.nvcc() && Path.of(d).isAbsolute()) {
                out.add(d);
            }
        }
        return out;
    }

    /**
     * The directory clangd should read ({@code --compile-commands-dir}): this database's own
     * directory when every row is usable as recorded, else a private rewritten copy under
     * {@code cacheRoot} (nvcc rows → clang CUDA, launchers stripped, response files inlined),
     * regenerated whenever the source database changes.
     */
    public Path clangdDirectory(Path cacheRoot) throws IOException {
        if (!needsRewrite) {
            return file.getParent();
        }
        String hash = HashUtils.sha256Hex(file.toString());
        Path dir = cacheRoot.resolve(hash.substring(0, 16));
        Path out = dir.resolve("compile_commands.json");
        Path stamp = dir.resolve("source.stamp");
        String expected = file + "\n" + mtime + "\n" + size + "\n" + TRANSLATION_VERSION;
        if (Files.isRegularFile(out) && Files.isRegularFile(stamp) && expected.equals(Files.readString(stamp))) {
            return dir;
        }
        Files.createDirectories(dir);
        Path partial = dir.resolve("compile_commands.json." + ProcessHandle.current().pid() + ".tmp");
        try (OutputStream os = Files.newOutputStream(partial);
             JsonGenerator g = new JsonFactory().createGenerator(os, JsonEncoding.UTF8)) {
            g.writeStartArray();
            for (Entry e : entries) {
                g.writeStartObject();
                g.writeStringField("directory", e.directory().toString());
                g.writeStringField("file", e.source().toString());
                g.writeArrayFieldStart("arguments");
                for (String a : e.nvcc() ? NvccTranslator.toClang(e.arguments(), e.source()) : e.arguments()) {
                    g.writeString(a);
                }
                g.writeEndArray();
                g.writeEndObject();
            }
            g.writeEndArray();
        }
        Files.move(partial, out, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        Files.writeString(stamp, expected);
        return dir;
    }

    /** Bump when {@link NvccTranslator} output changes so cached rewrites regenerate. */
    static final int TRANSLATION_VERSION = 1;

    /** Test seam: does this database need a rewritten copy for clangd? */
    boolean needsRewrite() {
        return needsRewrite;
    }
}
