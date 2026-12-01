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

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.main.lsp.LspLanguages;
import ai.kompile.cli.main.lsp.LspServerConfig;
import ai.kompile.cli.main.lsp.LspServerConnection;
import ai.kompile.cli.main.lsp.LspServerConnection.DiagnosticsSnapshot;
import ai.kompile.cli.main.lsp.LspServerManager;
import ai.kompile.utils.HashUtils;
import lombok.Builder;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

/**
 * Fail-closed source check through language servers ({@code lsp action=check}).
 *
 * <p>Every requested file gets a verdict per checking context. A file passes only when at
 * least one context PASSed and none FAILed or went NOT_CHECKED; a file nothing checked fails.
 * Timeouts, a crashed or missing server, and a file that changed while it was being checked
 * are NOT_CHECKED — never a pass and never mistaken for a compile error.</p>
 *
 * <p>C-family files are checked by one clangd per compile database (one per backend build),
 * with ownership read from the database itself: a source with its own row is EXACT; a header is
 * checked through the translation units that directly include it (INCLUDER) or, when none do,
 * on its own with clangd's interpolated command (INFERRED); a new source the database does not
 * know yet is INFERRED from its directory's rows (provisional — not CMake inclusion proof); a
 * database that compiles nothing there is NOT_APPLICABLE. Other languages are checked by their
 * project's language server (PROJECT). An overlay directory's files are sent as unsaved buffers
 * for their tree paths, so staged edits are checked without touching the tree.</p>
 */
public final class LspCheckRunner {

    public enum Status { PASS, FAIL, NOT_CHECKED, NOT_APPLICABLE }

    public enum Context { EXACT, INCLUDER, INFERRED, PROJECT }

    /** Header extensions checked through their includers rather than as translation units. */
    static final Set<String> HEADER_EXTENSIONS = Set.of(".h", ".hh", ".hpp", ".hxx", ".cuh", ".inl", ".ipp", ".tpp");

    private static final int MAX_REPORTED_ERRORS = 25;

    /** One check request. Paths may be relative to {@code workingDirectory}. */
    @Builder(toBuilder = true)
    public record Request(List<Path> files, List<String> requiredBackends, Map<String, Path> extraDatabases,
                          Path overlayDir, Path overlayRoot, long timeoutMs, long settleMs,
                          int maxDependents, int jobs, Path workingDirectory) {
        public Request {
            files = files == null ? List.of() : List.copyOf(files);
            requiredBackends = requiredBackends == null ? List.of() : List.copyOf(new LinkedHashSet<>(requiredBackends));
            extraDatabases = extraDatabases == null ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(extraDatabases));
            timeoutMs = timeoutMs > 0 ? timeoutMs : 180_000L;
            settleMs = settleMs >= 0 ? settleMs : 1_500L;
            maxDependents = Math.max(0, maxDependents);
            jobs = jobs > 0 ? jobs : defaultJobs();
            if (workingDirectory == null) {
                throw new IllegalArgumentException("workingDirectory is required");
            }
            workingDirectory = workingDirectory.toAbsolutePath().normalize();
        }
    }

    /** One verdict: {@code file} checked in {@code backend} via {@code checked} ({@code via} for an includer). */
    public record Verdict(String backend, Path file, Status status, Context context, String reason,
                          Path via, List<Diagnostic> errors, int errorCount, int warningCount,
                          boolean overlay, String detail) {
        public Verdict {
            errors = errors == null ? List.of() : List.copyOf(errors);
            reason = reason == null ? "" : reason;
            detail = detail == null ? "" : detail;
        }
    }

    /** The whole result: configuration notes, every verdict, per-file outcome, overall verdict. */
    public record Report(List<String> notes, List<Verdict> verdicts, Map<Path, String> fileOutcomes, boolean pass) {
    }

    /** Where servers come from; the production implementation pools them in {@link LspServerManager}. */
    public interface ServerProvider {
        Optional<LspServerConfig> configFor(Path file);

        /** True if {@code cfg} launches clangd (compile-database checks apply). */
        boolean isClangd(LspServerConfig cfg);

        /** The project server for {@code file}. Throws IllegalStateException when its binary is missing. */
        LspServerConnection forFile(Path file);

        /** A clangd reading {@code clangdDir}'s compile_commands.json for one backend. */
        LspServerConnection forDatabase(LspServerConfig cfg, Path root, String backend, Path clangdDir,
                                        Set<String> hostDrivers);
    }

    private static final Map<LspServerConnection, ReentrantLock> CONNECTION_LOCKS =
            Collections.synchronizedMap(new WeakHashMap<>());

    private final ServerProvider servers;
    private final Path cacheRoot;

    public LspCheckRunner(ServerProvider servers, Path cacheRoot) {
        this.servers = servers;
        this.cacheRoot = cacheRoot;
    }

    /** Production runner over the process-wide server pool; rewritten databases live in the kompile cache. */
    public static LspCheckRunner forManager(LspServerManager manager) {
        return new LspCheckRunner(new ManagedServers(manager),
                KompileHome.homeDirectory().toPath().resolve("cache").resolve("lsp-check"));
    }

    static int defaultJobs() {
        return Math.max(1, Math.min(8, Runtime.getRuntime().availableProcessors() / 2));
    }

    // ── Run ──────────────────────────────────────────────────────────────────

    public Report run(Request req) throws IOException {
        List<String> notes = new ArrayList<>();
        Path wd = req.workingDirectory();
        Optional<Path> configRoot = LspCheckConfig.findRoot(wd);
        if (configRoot.isEmpty() && !req.files().isEmpty()) {
            configRoot = LspCheckConfig.findRoot(wd.resolve(req.files().get(0)));
        }
        Optional<LspCheckConfig> config = Optional.empty();
        if (configRoot.isPresent()) {
            config = Optional.of(LspCheckConfig.load(configRoot.get()));
            notes.add("config: " + configRoot.get().resolve(LspCheckConfig.RELATIVE_PATH));
        }
        Path projectRoot = configRoot.orElse(wd);

        Map<Path, String> overlay = loadOverlay(req, projectRoot, notes);
        List<Path> files = resolveFiles(req, overlay, projectRoot);
        if (files.isEmpty()) {
            throw new IllegalArgumentException("file_paths is required (or an overlay with staged files)");
        }

        Plan plan = new Plan(req, overlay);
        List<Path> cFamily = new ArrayList<>();
        for (Path file : files) {
            if (!overlay.containsKey(file) && !Files.isRegularFile(file)) {
                plan.immediate(new Verdict("-", file, Status.NOT_CHECKED, Context.PROJECT, "MISSING_FILE",
                        null, null, 0, 0, false, "file does not exist"));
                continue;
            }
            Optional<LspServerConfig> cfg = servers.configFor(file);
            if (cfg.isEmpty()) {
                plan.immediate(new Verdict("-", file, Status.NOT_CHECKED, Context.PROJECT, "NO_SERVER",
                        null, null, 0, 0, overlay.containsKey(file),
                        "no language server configured for '" + LspLanguages.extensionOf(file) + "' files"));
            } else if (servers.isClangd(cfg.get())) {
                cFamily.add(file);
            } else {
                plan.projectCheck(cfg.get(), file);
            }
        }
        if (!cFamily.isEmpty()) {
            planCompileDatabases(plan, cFamily, config, projectRoot, notes);
        }
        List<Verdict> verdicts = plan.execute();
        return summarize(notes, files, verdicts, req.requiredBackends(), plan.configurationFailed);
    }

    // ── Planning ─────────────────────────────────────────────────────────────

    private void planCompileDatabases(Plan plan, List<Path> files, Optional<LspCheckConfig> config,
                                      Path projectRoot, List<String> notes) {
        Request req = plan.req;
        LspServerConfig cfg = servers.configFor(files.get(0)).orElseThrow();
        Map<String, Path> known = new LinkedHashMap<>();
        config.ifPresent(c -> known.putAll(c.compileDatabases()));
        req.extraDatabases().forEach((name, path) -> known.put(name, req.workingDirectory().resolve(path).normalize()));

        List<String> selected = new ArrayList<>();
        if (!req.requiredBackends().isEmpty()) {
            for (String name : req.requiredBackends()) {
                if (!known.containsKey(name)) {
                    notes.add("ERROR required backend '" + name + "' has no compile database "
                            + "(configure it in " + LspCheckConfig.RELATIVE_PATH + " or pass compile_db=" + name + "=PATH)");
                    plan.configurationFailed = true;
                    for (Path f : files) {
                        plan.immediate(new Verdict(name, f, Status.NOT_CHECKED, Context.EXACT, "NO_DATABASE",
                                null, null, 0, 0, plan.overlay.containsKey(f), "unknown backend"));
                    }
                } else {
                    selected.add(name);
                }
            }
        } else {
            List<String> defaults = new ArrayList<>(config.map(LspCheckConfig::defaultBackends).orElse(List.of()));
            for (String extra : req.extraDatabases().keySet()) {
                if (!defaults.contains(extra)) {
                    defaults.add(extra);
                }
            }
            for (String name : defaults) {
                Path p = known.get(name);
                if (p != null && (Files.isRegularFile(p) || Files.isRegularFile(p.resolve("compile_commands.json"))
                        || Files.isDirectory(p))) {
                    selected.add(name);
                } else {
                    notes.add("skipped backend '" + name + "': no build at " + p);
                }
            }
            if (selected.isEmpty() && known.isEmpty()) {
                discoverDatabase(files.get(0), projectRoot, req.workingDirectory()).ifPresent(p -> {
                    known.put("default", p);
                    selected.add("default");
                });
            }
        }

        if (selected.isEmpty() && known.isEmpty()) {
            notes.add("no compile database configured or found; clangd uses its fallback flags (context INFERRED)");
            for (Path f : files) {
                plan.fallbackClangd(cfg, f);
            }
            return;
        }
        if (selected.isEmpty()) {
            notes.add("ERROR no configured compile database exists on disk; nothing to check against");
            plan.configurationFailed = true;
            for (Path f : files) {
                plan.immediate(new Verdict("-", f, Status.NOT_CHECKED, Context.EXACT, "NO_DATABASE",
                        null, null, 0, 0, plan.overlay.containsKey(f), "no compile database"));
            }
            return;
        }
        notes.add("configured databases: " + String.join(", ", selected));
        for (String backend : selected) {
            CompileDatabase db;
            Path clangdDir;
            try {
                db = CompileDatabase.load(CompileDatabase.locate(known.get(backend)));
                clangdDir = db.clangdDirectory(cacheRoot);
            } catch (IOException | RuntimeException e) {
                for (Path f : files) {
                    plan.immediate(new Verdict(backend, f, Status.NOT_CHECKED, Context.EXACT, "NO_DATABASE",
                            null, null, 0, 0, plan.overlay.containsKey(f), e.getMessage()));
                }
                continue;
            }
            DatabaseServer server = new DatabaseServer(cfg, projectRoot, backend, clangdDir, db.hostDrivers());
            for (Path f : files) {
                planFileInDatabase(plan, server, db, f);
            }
        }
    }

    private void planFileInDatabase(Plan plan, DatabaseServer server, CompileDatabase db, Path file) {
        boolean overlaid = plan.overlay.containsKey(file);
        Path dir = file.getParent();
        if (HEADER_EXTENSIONS.contains(LspLanguages.extensionOf(file))) {
            List<CompileDatabase.Entry> includers = db.directIncluders(file, plan.overlay);
            if (!includers.isEmpty()) {
                int limit = plan.req.maxDependents() == 0 ? includers.size()
                        : Math.min(plan.req.maxDependents(), includers.size());
                String detail = "includers " + limit + "/" + includers.size();
                for (CompileDatabase.Entry includer : includers.subList(0, limit)) {
                    plan.databaseCheck(server, file, includer.source(), Context.INCLUDER, detail);
                }
                return;
            }
            if (db.compilesDirectory(dir)) {
                plan.databaseCheck(server, file, file, Context.INFERRED,
                        "no translation unit includes it directly; checked alone with an interpolated command");
                return;
            }
        } else {
            if (!db.exact(file).isEmpty()) {
                plan.databaseCheck(server, file, file, Context.EXACT, "");
                return;
            }
            if (db.compilesDirectory(dir)) {
                plan.databaseCheck(server, file, file, Context.INFERRED,
                        "not in the database yet; command interpolated from its directory (provisional, not build-inclusion proof)");
                return;
            }
        }
        plan.immediate(new Verdict(server.backend, file, Status.NOT_APPLICABLE, Context.EXACT, "",
                null, null, 0, 0, overlaid, "this build compiles nothing in " + dir));
    }

    private static Optional<Path> discoverDatabase(Path file, Path projectRoot, Path wd) {
        Set<Path> dirs = new LinkedHashSet<>();
        for (Path d = file.getParent(); d != null; d = d.getParent()) {
            dirs.add(d);
            if (d.equals(projectRoot) || d.equals(wd)) {
                break;
            }
        }
        dirs.add(projectRoot);
        dirs.add(wd);
        for (Path d : dirs) {
            for (Path candidate : List.of(d.resolve("compile_commands.json"), d.resolve("build").resolve("compile_commands.json"))) {
                if (Files.isRegularFile(candidate)) {
                    return Optional.of(candidate);
                }
            }
        }
        return Optional.empty();
    }

    // ── Inputs ───────────────────────────────────────────────────────────────

    private static Map<Path, String> loadOverlay(Request req, Path projectRoot, List<String> notes) throws IOException {
        if (req.overlayDir() == null) {
            return Map.of();
        }
        Path dir = req.workingDirectory().resolve(req.overlayDir()).normalize();
        if (!Files.isDirectory(dir)) {
            throw new IllegalArgumentException("overlay is not a directory: " + dir);
        }
        Path base = req.overlayRoot() != null ? req.workingDirectory().resolve(req.overlayRoot()).normalize() : projectRoot;
        Map<Path, String> out = new LinkedHashMap<>();
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : (Iterable<Path>) walk.filter(Files::isRegularFile).sorted()::iterator) {
                Path rel = dir.relativize(p);
                if (rel.getFileName().toString().startsWith(".")) {
                    continue; // manifests such as .seed.json are not staged sources
                }
                out.put(base.resolve(rel).normalize(), Files.readString(p, StandardCharsets.UTF_8));
            }
        }
        notes.add("overlay: " + out.size() + " staged file(s) from " + dir + " → " + base);
        return out;
    }

    private static List<Path> resolveFiles(Request req, Map<Path, String> overlay, Path projectRoot) {
        Path wd = req.workingDirectory();
        Path overlayDir = req.overlayDir() == null ? null : wd.resolve(req.overlayDir()).normalize();
        Path base = req.overlayRoot() != null ? wd.resolve(req.overlayRoot()).normalize() : projectRoot;
        Set<Path> out = new LinkedHashSet<>();
        for (Path p : req.files()) {
            Path abs = wd.resolve(p).normalize();
            if (overlayDir != null && abs.startsWith(overlayDir)) {
                abs = base.resolve(overlayDir.relativize(abs)).normalize();
            }
            out.add(abs);
        }
        if (out.isEmpty()) {
            out.addAll(overlay.keySet());
        }
        return new ArrayList<>(out);
    }

    // ── Execution ────────────────────────────────────────────────────────────

    /** A planned clangd for one backend; started lazily by the first check that needs it. */
    private record DatabaseServer(LspServerConfig cfg, Path root, String backend, Path clangdDir, Set<String> drivers) {
    }

    private record Task(String backend, Path file, Path checked, Context context, String detail,
                        LspServerConfig cfg, DatabaseServer database) {
    }

    /** Collects the work, then runs it with bounded parallelism and per-server ownership. */
    private final class Plan {
        final Request req;
        final Map<Path, String> overlay;
        final List<Object> ordered = new ArrayList<>(); // Verdict (immediate) or Task, in report order
        boolean configurationFailed;

        Plan(Request req, Map<Path, String> overlay) {
            this.req = req;
            this.overlay = overlay;
        }

        void immediate(Verdict v) {
            ordered.add(v);
        }

        void projectCheck(LspServerConfig cfg, Path file) {
            ordered.add(new Task(cfg.language(), file, file, Context.PROJECT, "", cfg, null));
        }

        void fallbackClangd(LspServerConfig cfg, Path file) {
            ordered.add(new Task(cfg.language(), file, file, Context.INFERRED,
                    "no compile database: clangd fallback flags", cfg, null));
        }

        void databaseCheck(DatabaseServer server, Path file, Path checked, Context context, String detail) {
            ordered.add(new Task(server.backend, file, checked, context, detail, server.cfg, server));
        }

        List<Verdict> execute() {
            Map<LspServerConnection, Session> sessions = new LinkedHashMap<>();
            // A server that failed to start fails every later task that needs it, without retrying
            // (one dead launcher must not cost a startup timeout per file).
            Map<Object, String[]> startFailures = new LinkedHashMap<>();
            Map<Integer, Verdict> results = new LinkedHashMap<>();
            Map<Integer, Future<Verdict>> futures = new LinkedHashMap<>();
            ExecutorService pool = Executors.newFixedThreadPool(req.jobs(), r -> {
                Thread t = new Thread(r, "lsp-check");
                t.setDaemon(true);
                return t;
            });
            try {
                for (int i = 0; i < ordered.size(); i++) {
                    Object item = ordered.get(i);
                    if (item instanceof Verdict v) {
                        results.put(i, v);
                        continue;
                    }
                    Task task = (Task) item;
                    Object serverKey = task.database() != null ? task.database() : "project:" + task.cfg().language();
                    String[] failed = startFailures.get(serverKey);
                    if (failed != null) {
                        results.put(i, notChecked(task, failed[0], failed[1]));
                        continue;
                    }
                    Session session;
                    try {
                        LspServerConnection conn = acquire(task);
                        session = sessions.get(conn);
                        if (session == null) {
                            session = openSession(conn, task);
                            sessions.put(conn, session);
                        }
                    } catch (IllegalStateException e) {
                        startFailures.put(serverKey, new String[]{"NO_SERVER", e.getMessage()});
                        results.put(i, notChecked(task, "NO_SERVER", e.getMessage()));
                        continue;
                    } catch (RuntimeException | IOException e) {
                        startFailures.put(serverKey, new String[]{"SERVER_ERROR", rootMessage(e)});
                        results.put(i, notChecked(task, "SERVER_ERROR", rootMessage(e)));
                        continue;
                    }
                    if (session.failure != null) {
                        results.put(i, notChecked(task, session.failureReason, session.failure));
                        continue;
                    }
                    Session s = session;
                    futures.put(i, pool.submit(() -> checkOne(s, task)));
                }
                for (Map.Entry<Integer, Future<Verdict>> f : futures.entrySet()) {
                    Task task = (Task) ordered.get(f.getKey());
                    try {
                        results.put(f.getKey(), f.getValue().get(req.timeoutMs() + req.settleMs() + 30_000L, TimeUnit.MILLISECONDS));
                    } catch (TimeoutException e) {
                        f.getValue().cancel(true);
                        results.put(f.getKey(), notChecked(task, "TIMEOUT", "check did not finish"));
                    } catch (ExecutionException e) {
                        results.put(f.getKey(), notChecked(task, "SERVER_ERROR", rootMessage(e)));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        results.put(f.getKey(), notChecked(task, "INTERRUPTED", ""));
                    }
                }
            } finally {
                pool.shutdownNow();
                for (Session session : sessions.values()) {
                    session.close();
                }
            }
            List<Verdict> out = new ArrayList<>(ordered.size());
            for (int i = 0; i < ordered.size(); i++) {
                out.add(results.get(i));
            }
            return out;
        }

        private LspServerConnection acquire(Task task) {
            if (task.database() != null) {
                DatabaseServer d = task.database();
                return servers.forDatabase(d.cfg(), d.root(), d.backend(), d.clangdDir(), d.drivers());
            }
            return servers.forFile(task.file());
        }

        private Session openSession(LspServerConnection conn, Task task) throws IOException {
            Session session = new Session(conn);
            ReentrantLock lock = CONNECTION_LOCKS.computeIfAbsent(conn, c -> new ReentrantLock());
            try {
                if (!lock.tryLock(req.timeoutMs(), TimeUnit.MILLISECONDS)) {
                    session.fail("BUSY", "another check holds this server");
                    return session;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                session.fail("INTERRUPTED", "");
                return session;
            }
            session.lock = lock;
            // Staged files this server understands become unsaved buffers before anything is checked,
            // so documents that include them see the staged text.
            List<Path> staged = new ArrayList<>();
            for (Path p : overlay.keySet()) {
                Optional<LspServerConfig> cfg = servers.configFor(p);
                if (cfg.isPresent() && cfg.get().language().equals(task.cfg().language())) {
                    staged.add(p);
                }
            }
            if (staged.size() + req.jobs() >= LspServerConnection.maxOpenDocs()) {
                session.fail("OVERLAY_TOO_LARGE", staged.size() + " staged files exceed the server's open-document cap");
                return session;
            }
            for (Path p : staged) {
                session.touch(p);
                conn.openBuffer(p, overlay.get(p));
            }
            return session;
        }

        private Verdict checkOne(Session session, Task task) {
            boolean overlaid = overlay.containsKey(task.file()) || overlay.containsKey(task.checked());
            Set<Path> tracked = new LinkedHashSet<>(List.of(task.file(), task.checked()));
            try {
                Map<Path, String> before = hashes(tracked);
                session.touch(task.checked());
                DiagnosticsSnapshot snapshot = session.conn.collectDiagnostics(task.checked(),
                        overlay.get(task.checked()), req.timeoutMs(), req.settleMs());
                Map<Path, String> after = hashes(tracked);
                if (!before.equals(after)) {
                    return verdict(task, Status.NOT_CHECKED, "CHANGED_DURING_CHECK", List.of(), 0, overlaid,
                            "an input changed while it was being checked; re-run once it settles");
                }
                if (!snapshot.complete()) {
                    return verdict(task, Status.NOT_CHECKED, snapshot.detail().isEmpty() ? "TIMEOUT" : snapshot.detail(),
                            List.of(), 0, overlaid, "no diagnostics for the sent version within "
                                    + req.timeoutMs() + "ms (" + snapshot.mode() + ")");
                }
                List<Diagnostic> errors = new ArrayList<>();
                int warnings = 0;
                for (Diagnostic d : snapshot.diagnostics()) {
                    // An unspecified severity is treated as an error: fail closed.
                    if (d.getSeverity() == null || d.getSeverity() == DiagnosticSeverity.Error) {
                        errors.add(d);
                    } else if (d.getSeverity() == DiagnosticSeverity.Warning) {
                        warnings++;
                    }
                }
                return verdict(task, errors.isEmpty() ? Status.PASS : Status.FAIL, "", errors, warnings, overlaid,
                        snapshot.mode() + " " + snapshot.detail());
            } catch (IOException | RuntimeException e) {
                return verdict(task, Status.NOT_CHECKED, "SERVER_ERROR", List.of(), 0, overlaid, rootMessage(e));
            }
        }

        private Map<Path, String> hashes(Set<Path> files) throws IOException {
            Map<Path, String> out = new LinkedHashMap<>();
            for (Path f : files) {
                String staged = overlay.get(f);
                out.put(f, staged != null ? HashUtils.sha256Hex(staged) : HashUtils.sha256Hex(f));
            }
            return out;
        }

        private Verdict notChecked(Task task, String reason, String detail) {
            return verdict(task, Status.NOT_CHECKED, reason, List.of(), 0,
                    overlay.containsKey(task.file()), detail);
        }

        private Verdict verdict(Task task, Status status, String reason, List<Diagnostic> errors, int warnings,
                                boolean overlaid, String detail) {
            String combined = task.detail().isEmpty() ? detail.trim()
                    : detail.isBlank() ? task.detail() : task.detail() + "; " + detail.trim();
            Path via = task.checked().equals(task.file()) ? null : task.checked();
            List<Diagnostic> kept = errors.size() > MAX_REPORTED_ERRORS ? errors.subList(0, MAX_REPORTED_ERRORS) : errors;
            return new Verdict(task.backend(), task.file(), status, task.context(), reason, via, kept,
                    errors.size(), warnings, overlaid, combined);
        }
    }

    /** One server's ownership for the duration of a check: its lock, staged buffers, documents to close. */
    private static final class Session {
        final LspServerConnection conn;
        /** Every document this check sent to the server. */
        final Set<Path> touched = new LinkedHashSet<>();
        ReentrantLock lock;
        String failure;
        String failureReason;

        Session(LspServerConnection conn) {
            this.conn = conn;
        }

        void fail(String reason, String message) {
            this.failureReason = reason;
            this.failure = message;
        }

        synchronized void touch(Path p) {
            touched.add(p);
        }

        void close() {
            try {
                // Close every document this check touched: staged text must not outlive the check,
                // parsed translation units should not pile up, and a document that was already
                // open simply reloads from disk on its next use.
                for (Path p : touched) {
                    conn.close(p);
                }
            } catch (RuntimeException ignore) {
                // the server died; nothing left to restore
            } finally {
                if (lock != null && lock.isHeldByCurrentThread()) {
                    lock.unlock();
                }
            }
        }
    }

    // ── Summary ──────────────────────────────────────────────────────────────

    private static Report summarize(List<String> notes, List<Path> files, List<Verdict> verdicts,
                                    List<String> required, boolean configurationFailed) {
        Map<Path, String> outcomes = new LinkedHashMap<>();
        boolean pass = !configurationFailed;
        for (Path file : files) {
            boolean anyPass = false;
            List<String> problems = new ArrayList<>();
            for (Verdict v : verdicts) {
                if (!v.file().equals(file)) {
                    continue;
                }
                switch (v.status()) {
                    case PASS -> anyPass = true;
                    case FAIL -> problems.add("FAIL " + v.backend());
                    case NOT_CHECKED -> problems.add("NOT_CHECKED " + v.backend() + " " + v.reason());
                    case NOT_APPLICABLE -> {
                        if (required.contains(v.backend())) {
                            problems.add("NOT_APPLICABLE on required backend " + v.backend());
                        }
                    }
                }
            }
            if (!anyPass && problems.isEmpty()) {
                problems.add("zero checks ran");
            }
            boolean ok = anyPass && problems.isEmpty();
            outcomes.put(file, ok ? "PASS" : "FAIL (" + String.join(", ", problems) + ")");
            pass &= ok;
        }
        return new Report(List.copyOf(notes), verdicts, outcomes, pass);
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private static String rootMessage(Throwable t) {
        Throwable c = t;
        while (c.getCause() != null && c.getCause() != c) {
            c = c.getCause();
        }
        return c.getMessage() != null ? c.getMessage() : c.getClass().getSimpleName();
    }

    /** clangd's argument vector for a check against one compile database. */
    static List<String> clangdCommand(List<String> base, Path clangdDir, Set<String> hostDrivers) {
        List<String> out = new ArrayList<>();
        for (String a : base) {
            if (a.startsWith("--background-index") || a.startsWith("--compile-commands-dir")
                    || a.startsWith("--pch-storage") || a.startsWith("--query-driver")
                    || a.startsWith("--log") || a.startsWith("--clang-tidy")) {
                continue;
            }
            out.add(a);
        }
        out.add("--compile-commands-dir=" + clangdDir);
        // A check opens a handful of files: indexing a whole multi-thousand-TU build per backend
        // would cost far more than the check. Preambles go to disk to bound memory.
        out.add("--background-index=false");
        out.add("--pch-storage=disk");
        out.add("--clang-tidy=false");
        out.add("--log=error");
        if (!hostDrivers.isEmpty()) {
            // Lets clangd ask the recorded host compilers for their system include paths.
            out.add("--query-driver=" + String.join(",", hostDrivers));
        }
        return out;
    }

    /** Production {@link ServerProvider} over the shared {@link LspServerManager} pool. */
    static final class ManagedServers implements ServerProvider {
        private final LspServerManager manager;

        ManagedServers(LspServerManager manager) {
            this.manager = manager;
        }

        @Override
        public Optional<LspServerConfig> configFor(Path file) {
            return manager.registry().resolveForFile(file);
        }

        @Override
        public boolean isClangd(LspServerConfig cfg) {
            return manager.registry().resolveCommand(cfg)
                    .map(cmd -> Path.of(cmd.get(0)).getFileName().toString().startsWith("clangd"))
                    .orElse(!cfg.command().isEmpty()
                            && Path.of(cfg.command().get(0)).getFileName().toString().startsWith("clangd"));
        }

        @Override
        public LspServerConnection forFile(Path file) {
            return manager.getOrStart(file);
        }

        @Override
        public LspServerConnection forDatabase(LspServerConfig cfg, Path root, String backend, Path clangdDir,
                                               Set<String> hostDrivers) {
            List<String> base = manager.registry().resolveCommand(cfg).orElseThrow(() ->
                    new IllegalStateException("language server binary not found: clangd. " + cfg.installHint()));
            List<String> command = clangdCommand(base, clangdDir, hostDrivers);
            String variant = "db-" + backend + "-" + HashUtils.sha256Hex(String.join("\u0000", command)).substring(0, 12);
            return manager.getOrStartVariant(cfg, root, variant, command);
        }
    }
}
