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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CompileDatabaseTest {

    @TempDir
    Path tmp;

    @Test
    void locatesDirectAndSingleNestedDatabases() throws Exception {
        Path direct = write("a/compile_commands.json", "[]");
        assertEquals(direct, CompileDatabase.locate(tmp.resolve("a")));
        Path nested = write("b/linux-x86_64/compile_commands.json", "[]");
        assertEquals(nested, CompileDatabase.locate(tmp.resolve("b")));
        write("c/x/compile_commands.json", "[]");
        write("c/y/compile_commands.json", "[]");
        assertThrows(IOException.class, () -> CompileDatabase.locate(tmp.resolve("c")), "ambiguous nesting fails");
    }

    @Test
    void responseFilesAndLaunchersAreResolved() throws Exception {
        Path src = write("src/a.cpp", "int a;\n");
        write("build/inc.rsp", "-I\"" + tmp.resolve("inc") + "\" -isystem " + tmp.resolve("sys"));
        Path db = write("build/compile_commands.json", "[{\"directory\": \"" + tmp.resolve("build")
                + "\", \"file\": \"" + src + "\", \"command\": \"ccache /usr/bin/c++ @inc.rsp -c " + src + "\"}]");
        CompileDatabase parsed = CompileDatabase.load(db);
        CompileDatabase.Entry e = parsed.exact(src).get(0);
        assertEquals("/usr/bin/c++", e.driver(), "launcher stripped");
        assertTrue(e.arguments().contains("-I" + tmp.resolve("inc")), e.arguments().toString());
        assertTrue(parsed.needsRewrite(), "a launcher row needs a rewritten copy for clangd");
        assertTrue(parsed.compilesDirectory(tmp.resolve("src")));
        assertFalse(parsed.compilesDirectory(tmp.resolve("inc")));
    }

    @Test
    void includersResolveThroughTheRowsSearchPathWithShadowing() throws Exception {
        Path target = write("inc/k.h", "");
        write("shadow/k.h", "");
        Path direct = write("src/direct.cpp", "#include <k.h>\n");
        Path shadowed = write("src/shadowed.cpp", "#include <k.h>\n");
        Path quoted = write("inc/q.cpp", "#  include \"k.h\"\n");
        Path unrelated = write("src/other.cpp", "#include <other/k.h>\n");
        Path db = write("build/compile_commands.json", "[" + String.join(",",
                row(direct, "-I" + tmp.resolve("inc")),
                row(shadowed, "-I" + tmp.resolve("shadow"), "-I" + tmp.resolve("inc")),
                row(quoted),
                row(unrelated, "-I" + tmp.resolve("inc"))) + "]");
        List<CompileDatabase.Entry> includers = CompileDatabase.load(db).directIncluders(target, Map.of());
        List<Path> sources = includers.stream().map(CompileDatabase.Entry::source).toList();
        assertEquals(List.of(quoted, direct), sources, "shadowed and unrelated rows are not includers");
    }

    @Test
    void overlayTextDecidesIncluders() throws Exception {
        Path header = write("src/new.h", "");
        Path tu = write("src/a.cpp", "int a;\n");
        Path db = write("build/compile_commands.json", "[" + row(tu) + "]");
        assertTrue(CompileDatabase.load(db).directIncluders(header, Map.of()).isEmpty());
        assertEquals(1, CompileDatabase.load(db).directIncluders(header, Map.of(tu, "#include \"new.h\"\n")).size());
    }

    @Test
    void cleanDatabaseIsUsedInPlaceAndNvccDatabaseIsRewritten() throws Exception {
        Path src = write("src/a.cpp", "int a;\n");
        Path cleanDb = write("clean/compile_commands.json", "[" + row(src) + "]");
        assertEquals(cleanDb.getParent(), CompileDatabase.load(cleanDb).clangdDirectory(tmp.resolve("cache")));

        Path cu = write("src/k.cu", "__global__ void k() {}\n");
        Path nvccDb = write("cuda/compile_commands.json", "[{\"directory\": \"" + tmp.resolve("cuda")
                + "\", \"file\": \"" + cu + "\", \"arguments\": [\"/usr/local/cuda-12.9/bin/nvcc\", \"-x\", \"cu\","
                + " \"-gencode\", \"arch=compute_86,code=sm_86\", \"-c\", \"" + cu + "\"]}]");
        Path dir = CompileDatabase.load(nvccDb).clangdDirectory(tmp.resolve("cache"));
        assertTrue(dir.startsWith(tmp.resolve("cache")));
        JsonNode rows = new ObjectMapper().readTree(dir.resolve("compile_commands.json").toFile());
        List<String> args = new ArrayList<>();
        rows.get(0).path("arguments").forEach(n -> args.add(n.asText()));
        assertEquals("clang++", args.get(0));
        assertTrue(args.contains("--cuda-gpu-arch=sm_86"), args.toString());
        assertEquals(dir, CompileDatabase.load(nvccDb).clangdDirectory(tmp.resolve("cache")), "rewrite is reused");
    }

    @Test
    void nvccRowFromTheDl4jCudaBuildTranslates() {
        Path src = Path.of("/repo/libnd4j/include/loops/cuda/k.cu");
        List<String> nvcc = List.of("/usr/local/cuda-12.9/bin/nvcc", "-forward-unknown-to-host-compiler",
                "-DSD_CUDA=true", "-I/repo/libnd4j/include", "-isystem", "/usr/local/cuda-12.9/include",
                "-maxrregcount=128", "-Xcompiler=-fPIC", "-Xcompiler=-fpermissive", "-Xcompiler=-DHOST_ONLY=1",
                "-gencode", "arch=compute_86,code=sm_86", "-gencode", "arch=compute_89,code=sm_89",
                "--expt-extended-lambda", "--threads", "2", "-std=c++17", "-x", "cu", "-rdc=true",
                "-o", "k.o", "-c", src.toString());
        List<String> clang = NvccTranslator.toClang(nvcc, src);
        assertEquals(List.of("clang++", "-x", "cuda"), clang.subList(0, 3));
        assertTrue(clang.contains("--cuda-path=/usr/local/cuda-12.9"));
        assertTrue(clang.contains("--cuda-gpu-arch=sm_86"));
        assertTrue(clang.contains("--cuda-gpu-arch=sm_89"));
        assertTrue(clang.contains("-std=c++17"));
        assertTrue(clang.contains("-fgpu-rdc"));
        assertTrue(clang.contains("-DSD_CUDA=true"));
        assertTrue(clang.contains("-DHOST_ONLY=1"), "host macros forwarded with -Xcompiler are kept");
        assertTrue(clang.contains("-I/repo/libnd4j/include"));
        int isystem = clang.indexOf("-isystem");
        assertEquals("/usr/local/cuda-12.9/include", clang.get(isystem + 1));
        assertTrue(clang.contains(src.toString()));
        for (String dropped : List.of("-maxrregcount=128", "--expt-extended-lambda", "--threads", "2", "cu",
                "-forward-unknown-to-host-compiler", "-fPIC", "-fpermissive")) {
            assertFalse(clang.contains(dropped), dropped + " must not reach clang: " + clang);
        }
    }

    @Test
    void shellWordsHandlesQuotesAndEscapes() {
        assertEquals(List.of("-I/a b", "-DX=\"y\"", "c\\d", "e f"),
                ShellWords.split("'-I/a b' -DX=\\\"y\\\" \"c\\\\d\" e\\ f"));
        assertThrows(IllegalArgumentException.class, () -> ShellWords.split("\"open"));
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
}
