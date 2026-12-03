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

package ai.kompile.cli.main.lsp;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The built-in popular-language catalog: coverage, unambiguous ownership, fallbacks. */
class LspServerCatalogTest {

    @Test
    void everyExtensionAndFilenameHasExactlyOneOwner() {
        Map<String, String> owners = new HashMap<>();
        for (LspServerConfig cfg : LspServerRegistry.builtIns().values()) {
            for (String key : cfg.extensions()) {
                String previous = owners.put(key, cfg.language());
                assertTrue(previous == null, key + " claimed by " + previous + " and " + cfg.language());
                assertEquals(key.toLowerCase(Locale.ROOT), key, "extensions are lower-cased: " + key);
            }
            for (String name : cfg.filenames()) {
                String previous = owners.put("name:" + name, cfg.language());
                assertTrue(previous == null, name + " claimed twice");
            }
            assertFalse(cfg.command().isEmpty(), cfg.language() + " has a launch command");
            assertFalse(cfg.installHint().isBlank(), cfg.language() + " has an install hint");
        }
    }

    @Test
    void popularLanguagesResolve(@TempDir Path tmp) {
        LspServerRegistry registry = new LspServerRegistry(tmp.resolve("none.json"));
        Map<String, String> expected = Map.ofEntries(
                Map.entry("A.kt", "kotlin"), Map.entry("b.scala", "scala"), Map.entry("c.cs", "csharp"),
                Map.entry("d.rb", "ruby"), Map.entry("e.php", "php"), Map.entry("f.lua", "lua"),
                Map.entry("g.swift", "swift"), Map.entry("h.zig", "zig"), Map.entry("i.hs", "haskell"),
                Map.entry("j.ex", "elixir"), Map.entry("k.dart", "dart"), Map.entry("l.ml", "ocaml"),
                Map.entry("m.vue", "vue"), Map.entry("n.svelte", "svelte"), Map.entry("o.yaml", "yaml"),
                Map.entry("p.toml", "toml"), Map.entry("q.sh", "bash"), Map.entry("r.tf", "terraform"),
                Map.entry("s.nix", "nix"), Map.entry("t.md", "markdown"), Map.entry("u.proto", "protobuf"),
                Map.entry("v.cu", "cpp"), Map.entry("w.py", "python"), Map.entry("x.json", "json"),
                Map.entry("Dockerfile", "dockerfile"), Map.entry("CMakeLists.txt", "cmake"),
                Map.entry("y.clj", "clojure"), Map.entry("z.erl", "erlang"));
        expected.forEach((file, language) ->
                assertEquals(language, registry.resolveForFile(Path.of(file)).orElseThrow().language(), file));
    }

    @Test
    void firstInstalledAlternativeIsLaunched(@TempDir Path tmp) throws Exception {
        Path bin = Files.createDirectories(tmp.resolve("bin"));
        Path pylsp = bin.resolve("pylsp");
        Files.writeString(pylsp, "#!/bin/sh\n");
        assertTrue(pylsp.toFile().setExecutable(true));
        LspServerRegistry registry = new LspServerRegistry(tmp.resolve("none.json"));
        LspServerConfig python = registry.forLanguage("python");

        assertEquals(List.of("pylsp"), registry.resolveCommand(python, bin.toString()).orElseThrow(),
                "pyright and basedpyright are absent, so the pylsp fallback is chosen");
        assertTrue(registry.isAvailable(python, bin.toString()));
        assertFalse(registry.isAvailable(python, tmp.resolve("empty").toString()));
    }

    @Test
    void overlayCommandDropsBuiltInFallbacksUnlessItListsItsOwn(@TempDir Path tmp) throws Exception {
        Path config = tmp.resolve("lsp-servers.json");
        Files.writeString(config, """
                {"servers": {
                  "python": {"command": ["my-pyls"]},
                  "ruby": {"command": ["my-ruby"], "alternatives": [["other-ruby", "--stdio"]]}
                }}""");
        LspServerRegistry registry = new LspServerRegistry(config);
        assertTrue(registry.forLanguage("python").alternatives().isEmpty());
        assertEquals(List.of(List.of("other-ruby", "--stdio")), registry.forLanguage("ruby").alternatives());
    }
}
