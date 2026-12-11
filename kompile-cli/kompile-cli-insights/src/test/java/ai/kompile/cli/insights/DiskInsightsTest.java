/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.insights;

import ai.kompile.cli.common.ChatWorkspaceStore;
import ai.kompile.cli.common.gc.KnownProjects;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DiskInsightsTest {

    private static final Instant NOW = Instant.parse("2026-11-12T00:00:00Z");

    @TempDir
    Path home;

    private static InsightReport ask(Path home, String question) throws IOException {
        return new DiskInsights(home, InsightsConfig.defaults())
                .report(InsightsQuery.parse("disk", question, List.of(), NOW, ZoneOffset.UTC, 7));
    }

    @Test
    void reportsFreeSpaceAndLargestDirectoriesWithTheCacheBreakdown() throws Exception {
        writeFile(home.resolve("cache/dsp/plan.bin"), 3000);
        writeFile(home.resolve("cache/models/weights.bin"), 2000);
        writeFile(home.resolve("conversations/journal.jsonl"), 500);
        writeFile(home.resolve("logs/session.log"), 100);

        InsightReport report = ask(home, "disk space under cache");
        String text = report.getText();
        assertTrue(text.contains("free      "), "the filesystem's free space leads the report");
        assertTrue(text.contains("cache"), text);
        assertTrue(text.contains("conversations"), text);
        assertTrue(text.contains("5.4 KiB") || text.contains("5.5 KiB"), text);
        assertTrue(text.contains("dsp"), "the cache breakdown names its subdirectories: " + text);
        assertTrue(text.contains("Coverage: "), text);
    }

    @Test
    void aNamedSubjectReportsThatDirectoryOnly() throws Exception {
        writeFile(home.resolve("cache/dsp/plan.bin"), 3000);
        writeFile(home.resolve("logs/session.log"), 100);

        InsightReport report = ask(home, "disk usage for cache");
        String text = report.getText();
        assertTrue(text.contains("cache"), text);
        assertFalse(text.contains("logs"), text);
        assertTrue(text.contains("dsp"), text);
    }

    @Test
    void anEmptyHomeDisclosesItInsteadOfFailing() throws Exception {
        InsightReport report = ask(home, "disk usage");
        assertTrue(report.getText().contains("Coverage: no directories"), report.getText());
        assertTrue(report.getText().contains("free"), report.getText());
    }

    @Test
    void thePanelRowIsCachedAndNamesHomeCacheAndFreeSpace() throws Exception {
        writeFile(home.resolve("cache/dsp/plan.bin"), 3000);
        var insights = new DiskInsights(home, InsightsConfig.defaults());
        var query = InsightsQuery.session("panel-session", NOW, ZoneOffset.UTC);
        String first = insights.panelLine(query).text();
        String second = insights.panelLine(query).text();
        assertEquals(first, second, "the panel reuses one scan for its TTL");
        assertTrue(first.contains("Disk:"), first);
        assertTrue(first.contains("cache"), first);
    }

    @Test
    void reportsKompileTmpScratchNestedCacheAndExternalCaches(@TempDir Path userHome) throws Exception {
        writeFile(home.resolve("cache/vulkan/pipeline_cache/p.bin"), 4096);
        writeFile(home.resolve("conversations/sess-big/tmp/scratch.bin"), 8192);
        writeFile(home.resolve("tmp/shared.dat"), 1024);
        writeFile(userHome.resolve(".nd4j/openvino_cache/ov.blob"), 6144);
        writeFile(userHome.resolve(".javacpp/cache/lib.so"), 2048);

        InsightReport report = new DiskInsights(home, userHome, InsightsConfig.defaults())
                .report(InsightsQuery.parse("disk", "disk usage", List.of(), NOW, ZoneOffset.UTC, 7));
        String text = report.getText();
        assertTrue(text.contains("pipeline_cache"), "expected 2-level cache breakdown: " + text);
        assertTrue(text.contains("Kompile tmp & scratch:"), "expected tmp summary: " + text);
        assertTrue(text.contains("conversations/*/tmp"), "expected per-session scratch total: " + text);
        assertTrue(text.contains("sess-big"), "expected top session scratch culprit: " + text);
        assertTrue(text.contains("External runtime caches"), "expected external caches section: " + text);
        assertTrue(text.contains(".nd4j"), text);
        assertTrue(text.contains(".javacpp/cache"), text);
    }

    @Test
    void reportsKompileManagedHarnessesInOverallAndSubjectDiskReports() throws Exception {
        writeFile(home.resolve("harnesses/gemini-cli/lib/node_modules/bundle.js"), 16384);
        writeFile(home.resolve("harnesses/codex-cli/bin/codex"), 4096);

        DiskInsights insights = new DiskInsights(home, InsightsConfig.defaults());
        InsightReport overall = insights.report(
                InsightsQuery.parse("disk", "disk usage", List.of(), NOW, ZoneOffset.UTC, 7));
        String text = overall.getText();
        assertTrue(text.contains("harnesses"), "expected harnesses top-level dir: " + text);
        assertTrue(text.contains("Kompile-managed 3rd-party harnesses"), "expected managed harnesses section: " + text);
        assertTrue(text.contains("gemini-cli"), text);
        assertTrue(text.contains("codex-cli"), text);

        InsightReport subject = insights.report(
                InsightsQuery.parse("disk", "disk usage for harnesses", List.of(), NOW, ZoneOffset.UTC, 7));
        assertTrue(subject.getHeadline().contains("harnesses"), subject.getHeadline());
        assertTrue(subject.getText().contains("gemini-cli"), subject.getText());
    }

    @Test
    void reportsEveryKnownProjectStoreButNeverCountsTheHomeAsAProject(@TempDir Path root) throws Exception {
        Path kompileHome = root.resolve("user/.kompile");
        Path current = root.resolve("work/current");
        Path registered = root.resolve("work/registered");
        writeFile(kompileHome.resolve("cache/dsp/plan.bin"), 100);
        writeFile(current.resolve(".kompile/drafts.git/objects/pack.bin"), 5000);
        writeFile(registered.resolve(".kompile/code-reviews/review-1.json"), 3000);
        writeFile(registered.resolve(".kompile/cache/github/blob.bin"), 7000);
        Files.createDirectories(root.resolve("work/no-store"));
        ChatWorkspaceStore workspace = new ChatWorkspaceStore(kompileHome.resolve(KnownProjects.WORKSPACE_FILE));
        // The user home's .kompile IS the Kompile home: it must not be listed as a project store too.
        workspace.register(root.resolve("user"));
        workspace.register(registered);
        workspace.register(root.resolve("work/no-store"));

        DiskInsights insights = new DiskInsights(kompileHome, null, current, InsightsConfig.defaults());
        InsightReport overall = insights.report(
                InsightsQuery.parse("disk", "disk usage", List.of(), NOW, ZoneOffset.UTC, 7));
        String text = overall.getText();
        assertTrue(text.contains("Project .kompile stores (2 known projects"), text);
        assertTrue(text.contains(registered.toRealPath().resolve(".kompile").toString()), text);
        assertTrue(text.contains(current.toRealPath().resolve(".kompile").toString()), text);
        assertTrue(text.contains("drafts.git") && text.contains("code-reviews"), text);
        assertFalse(text.contains(root.resolve("work/no-store").toString()), text);
        assertTrue(text.contains("--all-projects"), "the section says how gc reaches the other projects: " + text);
        assertTrue(overall.getHeadline().contains("in 2 project stores"), overall.getHeadline());
        assertTrue(text.indexOf(registered.toRealPath().toString()) < text.indexOf(current.toRealPath().toString()),
                "project stores are listed largest first: " + text);

        InsightReport subject = insights.report(
                InsightsQuery.parse("disk", "disk usage for \"projects\"", List.of(), NOW, ZoneOffset.UTC, 7));
        assertTrue(subject.getHeadline().startsWith("Disk: 2 project stores"), subject.getHeadline());
        assertFalse(subject.getText().contains("by directory"), subject.getText());

        String panel = insights.panelLine(InsightsQuery.session("panel", NOW, ZoneOffset.UTC)).text();
        assertTrue(panel.contains("projects ") && panel.contains("(2)"), panel);
    }

    private static void writeFile(Path file, long size) throws IOException {
        Files.createDirectories(file.getParent());
        byte[] data = new byte[(int) size];
        Files.write(file, data);
    }
}
