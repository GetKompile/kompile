package ai.kompile.cli.main.usage;

import ai.kompile.cli.main.chat.ChatSessionMetrics;
import ai.kompile.cli.main.chat.TokenUsageJournal;
import ai.kompile.cli.main.chat.TokenUsageJournal.Detail;
import ai.kompile.cli.main.chat.TokenUsageJournal.Entry;
import ai.kompile.cli.main.chat.config.ModelPriceCatalog;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

@TemporaryUserHome
class ModelAliasesTest {
    private static final Instant T0 = Instant.parse("2026-11-20T00:00:00Z");
    @TempDir Path temp;

    private static Entry entry(Instant at, String provider, String model, String requested) {
        Detail detail = new Detail(0, 0, "claude-code", null, null, null, null, null, null).withRequestedModel(requested);
        return new Entry(at, "chat-1", "/work/alpha", "coder", provider, model, 1_000, 100, 10_000, 0, null, 0, detail);
    }

    @Test
    void anAliasTakesTheModelThatServedItClosestInTime() {
        List<Entry> entries = List.of(
                entry(T0, "anthropic", "opus", null),
                entry(T0.plus(Duration.ofDays(1)), "anthropic", "claude-opus-5", "opus"),
                entry(T0.plus(Duration.ofDays(5)), "anthropic", "opus", null),
                entry(T0.plus(Duration.ofDays(6)), "anthropic", "claude-opus-5-5", "opus"));
        List<Entry> merged = ModelAliases.learn(ModelPriceCatalog.shared(), entries).apply(entries);
        assertEquals(List.of("claude-opus-5", "claude-opus-5", "claude-opus-5-5", "claude-opus-5-5"),
                merged.stream().map(Entry::model).toList(), "the vendor moved the alias to a new model on day 6");
    }

    @Test
    void anUnpricedAliasIsPricedOnceItResolvesAndOtherProvidersAndUnseenNamesStay() {
        Entry alias = entry(T0, "anthropic", "default", null);
        Entry served = entry(T0.plusSeconds(60), "anthropic", "claude-opus-5-5[1m]", "default");
        Entry elsewhere = entry(T0, "openrouter", "default", null);
        Entry unseen = entry(T0, "anthropic", "sonnet", null);
        List<Entry> entries = List.of(alias, served, elsewhere, unseen);
        ModelPriceCatalog catalog = ModelPriceCatalog.shared();
        List<Entry> merged = ModelAliases.learn(catalog, entries).apply(entries);

        assertEquals("claude-opus-5-5", merged.get(0).model(), "evidence names it, without the [1m] context variant");
        assertNull(TokenUsageJournal.priced(alias, catalog).costUsd(), "'default' alone has no price");
        assertNotNull(merged.get(0).costUsd(), "priced as the model that served it");
        assertEquals("claude-opus-5-5", merged.get(1).model(), "a served name's variant suffix is dropped too");
        assertEquals("default", merged.get(2).model(), "another provider's 'default' is another alias");
        assertEquals("sonnet", merged.get(3).model(), "no evidence, no guess");
    }

    @Test
    void entriesNoEvidenceRenamesAreReturnedAsIs() {
        List<Entry> entries = List.of(entry(T0, "anthropic", "claude-opus-5-5", null));
        assertSame(entries, ModelAliases.learn(ModelPriceCatalog.shared(), entries).apply(entries));
    }

    @Test
    void aChatJournalsTheModelThatServedItsAliasUntilTheModelIsSwitched() {
        Path conversations = temp.resolve("chat-journal");
        Path journal = TokenUsageJournal.pathFor(conversations, "chat-7");
        ChatSessionMetrics metrics = new ChatSessionMetrics("chat-7");
        metrics.setProvider("anthropic");
        metrics.setModel("opus");
        metrics.enableUsageJournal(journal, Path.of("/work/alpha"));
        metrics.recordTokenUsage(10, 1, 100, 0);
        metrics.setServedModel("claude-opus-5-5");
        metrics.recordTokenUsage(10, 1, 100, 0);
        metrics.setModel("opus");
        metrics.recordTokenUsage(10, 1, 100, 0);
        metrics.setModel("sonnet");
        metrics.recordTokenUsage(10, 1, 100, 0);

        List<Entry> read = TokenUsageJournal.read(conversations, null, Instant.EPOCH, Instant.now().plusSeconds(5)).entries();
        assertEquals(List.of("opus", "claude-opus-5-5", "claude-opus-5-5", "sonnet"),
                read.stream().map(Entry::model).toList(), "setting the same model again keeps what served it");
        assertEquals(Arrays.asList(null, "opus", "opus", null), read.stream()
                .map(e -> e.detail().requestedModel()).toList(), "the alias is kept only where another model served it");
    }

    @Test
    void aModelServedUnderItsOwnNameIsEvidenceTooSoAnOldSubstitutionStopsAtTheFix() {
        // Until 11-24 OpenCode ignored the model Kompile asked for and ran its default; then the ask
        // was fixed and OpenCode names the model it ran, the one asked for included.
        Entry substituted = entry(T0, "opencode", "opencode-go/glm-5.3-flash", "opencode-go/qwen4-max");
        Entry honoured = entry(T0.plusSeconds(7200), "opencode", "opencode-go/qwen4-max", "opencode-go/qwen4-max");
        Entry before = entry(T0.minusSeconds(60), "opencode", "opencode-go/qwen4-max", null);
        Entry after = entry(T0.plusSeconds(7300), "opencode", "opencode-go/qwen4-max", null);
        List<Entry> entries = List.of(before, substituted, honoured, after);

        List<Entry> merged = ModelAliases.learn(ModelPriceCatalog.shared(), entries).apply(entries);
        assertEquals(List.of("opencode-go/glm-5.3-flash", "opencode-go/glm-5.3-flash", "opencode-go/qwen4-max",
                        "opencode-go/qwen4-max"), merged.stream().map(Entry::model).toList(),
                "each unreported request takes what served its name closest in time");

        Path conversations = temp.resolve("served-same");
        ChatSessionMetrics metrics = new ChatSessionMetrics("chat-8");
        metrics.setProvider("opencode");
        metrics.setModel("opencode-go/qwen4-max");
        metrics.enableUsageJournal(TokenUsageJournal.pathFor(conversations, "chat-8"), Path.of("/work/alpha"));
        metrics.setServedModel("opencode-go/qwen4-max");
        metrics.recordTokenUsage(10, 1, 100, 0);
        Entry journaled = TokenUsageJournal.read(conversations, null, Instant.EPOCH, Instant.now().plusSeconds(5))
                .entries().get(0);
        assertEquals("opencode-go/qwen4-max", journaled.detail().requestedModel(),
                "a reported served model keeps the asked name even when they agree");
    }

    @Test
    void theRequestedNameSurvivesTheJournal() throws Exception {
        Path conversations = temp.resolve("conversations");
        Entry served = entry(T0, "anthropic", "claude-opus-5-5", "default");
        TokenUsageJournal.append(TokenUsageJournal.pathFor(conversations, served.sessionId()), served);
        Entry read = TokenUsageJournal.read(conversations, null, T0.minusSeconds(1), T0.plusSeconds(1)).entries().get(0);
        assertEquals("claude-opus-5-5", read.model());
        assertEquals("default", read.detail().requestedModel());
    }

    @Test
    void aliasLookupStaysLogarithmicAtLargeJournalScale() {
        List<Entry> entries = new java.util.ArrayList<>(40_000);
        for (int i = 0; i < 20_000; i++) {
            String servedModel = i < 10_000 ? "claude-opus-5" : "claude-opus-5-5";
            entries.add(entry(T0.plusSeconds(i * 10L), "anthropic", servedModel, "default"));
            entries.add(entry(T0.plusSeconds(i * 10L + 1L), "anthropic", "default", null));
        }
        long startNanos = System.nanoTime();
        List<Entry> resolved = ModelAliases.learn(null, entries).apply(entries);
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
        assertEquals("claude-opus-5", resolved.get(1).model());
        assertEquals("claude-opus-5-5", resolved.get(resolved.size() - 1).model());
        org.junit.jupiter.api.Assertions.assertTrue(elapsedMs < 2_000,
                "40k alias resolutions should finish in milliseconds, not O(N*M); took " + elapsedMs + "ms");
    }
}
