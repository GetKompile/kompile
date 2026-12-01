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

import ai.kompile.cli.main.lsp.LspException;
import ai.kompile.cli.main.lsp.LspServerConfig;
import ai.kompile.cli.main.lsp.LspServerConnection;
import ai.kompile.cli.main.lsp.LspServerRegistry;
import ai.kompile.cli.main.lsp.check.LspCheckRunner.Context;
import ai.kompile.cli.main.lsp.check.LspCheckRunner.Report;
import ai.kompile.cli.main.lsp.check.LspCheckRunner.Status;
import ai.kompile.cli.main.lsp.check.LspCheckRunner.Verdict;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LspCheckRunnerTest {

    @TempDir
    Path tmp;

    private final List<StubCheckServer> stubs = new ArrayList<>();

    @AfterEach
    void tearDown() {
        stubs.forEach(StubCheckServer::close);
    }

    // ── Project-server languages ─────────────────────────────────────────────

    @Test
    void cleanFilePassesAndErrorFileFailsTheWholeCheck() throws Exception {
        Path ok = write("src/Ok.java", "class Ok {}\n// WARN style\n");
        Path bad = write("src/Bad.java", "class Bad {\n ERROR here\n}\n");
        Report report = runner(false).run(request(List.of(ok, bad)));

        Verdict okV = only(report, ok);
        assertEquals(Status.PASS, okV.status());
        assertEquals(Context.PROJECT, okV.context());
        assertEquals(1, okV.warningCount());
        Verdict badV = only(report, bad);
        assertEquals(Status.FAIL, badV.status());
        assertEquals(1, badV.errorCount());
        assertEquals(1, badV.errors().get(0).getRange().getStart().getLine());
        assertFalse(report.pass(), "one failing file fails the check");
        assertEquals("PASS", report.fileOutcomes().get(ok));
    }

    @Test
    void serverThatNeverAnswersIsNotCheckedNeverAPass() throws Exception {
        Path silent = write("src/silent.java", "class S {}\n");
        Report report = runner(false).run(request(List.of(silent)).toBuilder().timeoutMs(300).build());

        Verdict v = only(report, silent);
        assertEquals(Status.NOT_CHECKED, v.status());
        assertEquals("TIMEOUT", v.reason());
        assertFalse(report.pass());
    }

    @Test
    void publishForAnOlderVersionIsIgnored() throws Exception {
        Path file = write("src/Stale.java", "class Stale {} // STALE_FIRST\n");
        Report report = runner(false).run(request(List.of(file)));
        assertEquals(Status.PASS, only(report, file).status(), "the stale version's error must not count");
        assertTrue(report.pass());
    }

    @Test
    void pullDiagnosticsAreUsedWhenAdvertised() throws Exception {
        Path bad = write("src/Pull.java", "ERROR\n");
        Report report = runner(true).run(request(List.of(bad)));
        Verdict v = only(report, bad);
        assertEquals(Status.FAIL, v.status());
        assertTrue(v.detail().contains("pull"), v.detail());
    }

    @Test
    void fileWithoutAServerFailsClosed() throws Exception {
        Path unknown = write("notes.unknownext", "text\n");
        Report report = runner(false).run(request(List.of(unknown)));
        Verdict v = only(report, unknown);
        assertEquals(Status.NOT_CHECKED, v.status());
        assertEquals("NO_SERVER", v.reason());
        assertFalse(report.pass());
    }

    @Test
    void missingFileFailsClosed() throws Exception {
        Report report = runner(false).run(request(List.of(tmp.resolve("src/Gone.java"))));
        assertEquals("MISSING_FILE", report.verdicts().get(0).reason());
        assertFalse(report.pass());
    }

    @Test
    void overlayTextIsCheckedInsteadOfTheTreeAndThenReleased() throws Exception {
        Path tree = write("src/Staged.java", "class Staged {}\n");
        write("overlay/src/Staged.java", "class Staged {\n ERROR staged\n}\n");
        write("overlay/.seed.json", "{}");
        StubCheckServer stub = new StubCheckServer(false);
        Report report = runner(stub).run(request(List.of(tree)).toBuilder()
                .overlayDir(tmp.resolve("overlay")).overlayRoot(tmp).build());

        Verdict v = only(report, tree);
        assertEquals(Status.FAIL, v.status(), "the staged bytes, not the tree's, were checked");
        assertTrue(v.overlay());
        assertEquals("class Staged {}\n", Files.readString(tree), "the tree is never written");
        assertTrue(stub.closed.contains(tree.toUri().toString()), "staged buffer is closed after the check");
        assertFalse(stub.opened.stream().anyMatch(u -> u.endsWith(".seed.json")), "dot-files are not staged");
    }

    @Test
    void fileChangedDuringTheCheckIsNotChecked() throws Exception {
        Path file = write("src/silent_changing.java", "class C {}\n");
        Thread writer = new Thread(() -> {
            try {
                Thread.sleep(100);
                Files.writeString(file, "class C { int changed; }\n");
            } catch (Exception ignore) {
                // test helper
            }
        });
        writer.start();
        Report report = runner(false).run(request(List.of(file)).toBuilder().timeoutMs(400).build());
        writer.join();
        Verdict v = only(report, file);
        assertEquals(Status.NOT_CHECKED, v.status());
        assertEquals("CHANGED_DURING_CHECK", v.reason());
    }

    // ── C-family through compile databases ───────────────────────────────────

    @Test
    void ownershipComesFromTheCompileDatabase() throws Exception {
        Path inc = tmp.resolve("lib/include");
        Path exact = write("lib/src/a.cpp", "#include \"kernel.h\"\nint a;\n");
        Path newFile = write("lib/src/b_new.cpp", "int b;\n");
        Path header = write("lib/include/kernel.h", "#pragma once\n");
        Path orphanHeader = write("lib/include/orphan.h", "#pragma once\n");
        Path elsewhere = write("other/c.cpp", "int c;\n");
        database("build/cpu", List.of(row(exact, "-I" + inc)));
        database("build/gpu", List.of(row(tmp.resolve("lib/gpu/k.cpp"), "-I" + inc)));
        write("lib/gpu/k.cpp", "int k;\n");
        config(Map.of("cpu", "build/cpu", "gpu", "build/gpu"), List.of("cpu", "gpu"));

        Map<String, StubCheckServer> perBackend = new LinkedHashMap<>();
        Report report = cRunner(perBackend).run(request(List.of(exact, newFile, header, orphanHeader, elsewhere)));

        assertEquals(Context.EXACT, verdict(report, exact, "cpu").context());
        assertEquals(Status.PASS, verdict(report, exact, "cpu").status());
        assertEquals(Status.NOT_APPLICABLE, verdict(report, exact, "gpu").status());

        Verdict inferred = verdict(report, newFile, "cpu");
        assertEquals(Context.INFERRED, inferred.context(), "a new source is checked provisionally");

        Verdict viaIncluder = verdict(report, header, "cpu");
        assertEquals(Context.INCLUDER, viaIncluder.context());
        assertEquals(exact, viaIncluder.via());

        Verdict orphan = verdict(report, orphanHeader, "cpu");
        assertEquals(Status.NOT_APPLICABLE, orphan.status(), "cpu compiles nothing in lib/include");

        assertEquals(Status.NOT_APPLICABLE, verdict(report, elsewhere, "cpu").status());
        assertTrue(report.fileOutcomes().get(elsewhere).contains("zero checks"), "nothing checked = failure");
        assertFalse(report.pass());
        assertEquals(Set.of("cpu"), perBackend.keySet(), "gpu's clangd is never started: nothing applies there");
    }

    @Test
    void requiredBackendMustCheckEveryFile() throws Exception {
        Path src = write("lib/src/a.cpp", "int a;\n");
        database("build/cpu", List.of(row(src)));
        database("build/gpu", List.of(row(tmp.resolve("lib/gpu/k.cpp"))));
        write("lib/gpu/k.cpp", "int k;\n");
        config(Map.of("cpu", "build/cpu", "gpu", "build/gpu"), List.of("cpu"));

        Report onlyCpu = cRunner(new LinkedHashMap<>()).run(request(List.of(src)));
        assertTrue(onlyCpu.pass(), "gpu is not a default backend");

        Report required = cRunner(new LinkedHashMap<>()).run(request(List.of(src)).toBuilder()
                .requiredBackends(List.of("cpu", "gpu")).build());
        assertFalse(required.pass(), "NOT_APPLICABLE on a required backend fails");

        Report unknown = cRunner(new LinkedHashMap<>()).run(request(List.of(src)).toBuilder()
                .requiredBackends(List.of("tpu")).build());
        assertFalse(unknown.pass());
        assertEquals("NO_DATABASE", verdict(unknown, src, "tpu").reason());
    }

    @Test
    void headerErrorSurfacesThroughItsIncluder() throws Exception {
        Path header = write("lib/k.h", "#pragma once\n");
        Path tu = write("lib/k.cpp", "#include \"k.h\"\nERROR in tu\n");
        database("build", List.of(row(tu)));
        config(Map.of("cpu", "build"), List.of("cpu"));

        Report report = cRunner(new LinkedHashMap<>()).run(request(List.of(header)));
        Verdict v = verdict(report, header, "cpu");
        assertEquals(Status.FAIL, v.status());
        assertEquals(tu, v.via());
    }

    @Test
    void clangdCommandReplacesIndexingAndDatabaseFlags() {
        List<String> cmd = LspCheckRunner.clangdCommand(
                List.of("clangd", "--background-index", "--log=error", "--clang-tidy"),
                Path.of("/db"), Set.of("/usr/bin/g++"));
        assertEquals("clangd", cmd.get(0));
        assertTrue(cmd.contains("--compile-commands-dir=/db"));
        assertTrue(cmd.contains("--background-index=false"));
        assertFalse(cmd.contains("--background-index"));
        assertTrue(cmd.contains("--query-driver=/usr/bin/g++"));
        assertEquals(1, cmd.stream().filter(a -> a.startsWith("--log")).count());
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private LspCheckRunner.Request request(List<Path> files) {
        return LspCheckRunner.Request.builder().files(files).workingDirectory(tmp)
                .timeoutMs(5_000).settleMs(50).maxDependents(3).jobs(2).build();
    }

    private LspCheckRunner runner(boolean pull) {
        return runner(new StubCheckServer(pull));
    }

    private LspCheckRunner runner(StubCheckServer stub) {
        stubs.add(stub);
        LspServerRegistry registry = new LspServerRegistry(tmp.resolve("no-overlay.json"));
        LspServerConnection[] conn = new LspServerConnection[1];
        return new LspCheckRunner(new LspCheckRunner.ServerProvider() {
            @Override
            public Optional<LspServerConfig> configFor(Path file) {
                return registry.resolveForFile(file);
            }

            @Override
            public boolean isClangd(LspServerConfig cfg) {
                return false;
            }

            @Override
            public synchronized LspServerConnection forFile(Path file) {
                if (conn[0] == null) {
                    try {
                        conn[0] = stub.connect("java", tmp);
                    } catch (IOException e) {
                        throw new IllegalStateException(e);
                    }
                }
                return conn[0];
            }

            @Override
            public LspServerConnection forDatabase(LspServerConfig cfg, Path root, String backend, Path dir, Set<String> d) {
                throw new AssertionError("not a C-family test");
            }
        }, tmp.resolve("cache"));
    }

    private LspCheckRunner cRunner(Map<String, StubCheckServer> perBackend) {
        LspServerRegistry registry = new LspServerRegistry(tmp.resolve("no-overlay.json"));
        Map<String, LspServerConnection> conns = new LinkedHashMap<>();
        return new LspCheckRunner(new LspCheckRunner.ServerProvider() {
            @Override
            public Optional<LspServerConfig> configFor(Path file) {
                return registry.resolveForFile(file);
            }

            @Override
            public boolean isClangd(LspServerConfig cfg) {
                return "cpp".equals(cfg.language());
            }

            @Override
            public LspServerConnection forFile(Path file) {
                throw new AssertionError("C-family files must go through a compile database here");
            }

            @Override
            public synchronized LspServerConnection forDatabase(LspServerConfig cfg, Path root, String backend,
                                                                Path dir, Set<String> drivers) {
                return conns.computeIfAbsent(backend, b -> {
                    StubCheckServer stub = new StubCheckServer(false);
                    stubs.add(stub);
                    perBackend.put(b, stub);
                    try {
                        return stub.connect("cpp", root);
                    } catch (IOException e) {
                        throw new IllegalStateException(e);
                    }
                });
            }
        }, tmp.resolve("cache"));
    }

    private Path write(String rel, String text) throws IOException {
        Path p = tmp.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.writeString(p, text);
        return p;
    }

    private static String row(Path source, String... flags) {
        StringBuilder args = new StringBuilder("\"/usr/bin/c++\"");
        for (String f : flags) {
            args.append(", \"").append(f).append('"');
        }
        args.append(", \"-c\", \"").append(source).append('"');
        return "{\"directory\": \"" + source.getParent() + "\", \"file\": \"" + source + "\", \"arguments\": [" + args + "]}";
    }

    private Path database(String dir, List<String> rows) throws IOException {
        return write(dir + "/compile_commands.json", "[" + String.join(",\n", rows) + "]");
    }

    private void config(Map<String, String> dbs, List<String> defaults) throws IOException {
        StringBuilder sb = new StringBuilder("{\"compileDatabases\": {");
        List<String> parts = new ArrayList<>();
        new TreeMap<>(dbs).forEach((k, v) -> parts.add("\"" + k + "\": \"" + v + "\""));
        sb.append(String.join(", ", parts)).append("}, \"defaultBackends\": [");
        List<String> d = new ArrayList<>();
        defaults.forEach(n -> d.add("\"" + n + "\""));
        sb.append(String.join(", ", d)).append("]}");
        write(".kompile/lsp-check.json", sb.toString());
    }

    private static Verdict only(Report report, Path file) {
        List<Verdict> vs = report.verdicts().stream().filter(v -> v.file().equals(file)).toList();
        assertEquals(1, vs.size(), "verdicts for " + file + ": " + vs);
        return vs.get(0);
    }

    private static Verdict verdict(Report report, Path file, String backend) {
        List<Verdict> vs = report.verdicts().stream()
                .filter(v -> v.file().equals(file) && v.backend().equals(backend)).toList();
        assertEquals(1, vs.size(), "verdicts for " + file + " on " + backend + ": " + report.verdicts());
        return vs.get(0);
    }

    @Test
    void serverThatFailsToStartIsNotRetriedForEveryFile() throws Exception {
        Path a = write("src/A.java", "class A {}\n");
        Path b = write("src/B.java", "class B {}\n");
        LspServerRegistry registry = new LspServerRegistry(tmp.resolve("no-overlay.json"));
        int[] starts = {0};
        LspCheckRunner runner = new LspCheckRunner(new LspCheckRunner.ServerProvider() {
            @Override
            public Optional<LspServerConfig> configFor(Path file) {
                return registry.resolveForFile(file);
            }

            @Override
            public boolean isClangd(LspServerConfig cfg) {
                return false;
            }

            @Override
            public LspServerConnection forFile(Path file) {
                starts[0]++;
                throw new LspException("java server exited during startup (code 1): no toolchain");
            }

            @Override
            public LspServerConnection forDatabase(LspServerConfig cfg, Path root, String backend, Path dir, Set<String> d) {
                throw new AssertionError();
            }
        }, tmp.resolve("cache"));

        Report report = runner.run(request(List.of(a, b)));
        assertEquals(1, starts[0], "one start attempt per server per check");
        for (Path f : List.of(a, b)) {
            Verdict v = only(report, f);
            assertEquals(Status.NOT_CHECKED, v.status());
            assertEquals("SERVER_ERROR", v.reason());
            assertTrue(v.detail().contains("no toolchain"), v.detail());
        }
        assertFalse(report.pass());
    }

    @Test
    void verdictWithoutViaHasNullVia() throws Exception {
        Path ok = write("src/Plain.java", "class Plain {}\n");
        assertNull(only(runner(false).run(request(List.of(ok))), ok).via());
    }
}
