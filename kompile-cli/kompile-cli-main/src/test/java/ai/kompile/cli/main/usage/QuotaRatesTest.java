package ai.kompile.cli.main.usage;

import ai.kompile.cli.main.chat.TokenUsageJournal;
import ai.kompile.cli.main.chat.TokenUsageJournal.Detail;
import ai.kompile.cli.main.chat.TokenUsageJournal.Entry;
import ai.kompile.cli.main.chat.config.ModelPriceCatalog;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TemporaryUserHome
class QuotaRatesTest {
    private static final String MINE = "claude:00000000000000aa";
    private static final String OTHER = "claude:00000000000000bb";
    private static final String WINDOW = "5-hour window";
    // What the vendor really charges, unknown to the fit: 2% per $ of opus, 0.5% per $ of haiku.
    private static final double[] OPUS_USD = {1, 0, 2, 1, 0, 3, 1, 2, 0};
    private static final double[] HAIKU_USD = {0, 4, 2, 0, 6, 2, 4, 0, 2};
    @TempDir Path temp;

    private static Entry request(Instant at, String session, String parent, String model, double usd, String account) {
        ModelPriceCatalog.Cost cost = new ModelPriceCatalog.Cost(usd, usd, 0, 0, 0, "test", "test", false, false);
        long tokens = Math.round(usd * 100_000);
        return new Entry(at, session, "/work/alpha", "coder", "anthropic", model, tokens, 0, 0, 0, parent, 0,
                new Detail(0, 0, "claude-code", null, null, null, null, null, cost).withAccount(account));
    }

    /** Nine half-hour intervals in one window, then a reset; another account's requests in between. */
    private static Fixture fixture(Instant start) {
        List<QuotaReading> readings = new ArrayList<>();
        List<Entry> entries = new ArrayList<>();
        Instant reset = start.plus(Duration.ofHours(5));
        double used = 3;
        readings.add(reading(start, MINE, used, reset));
        for (int i = 0; i < OPUS_USD.length; i++) {
            Instant from = start.plus(Duration.ofMinutes(30L * i));
            Instant mid = from.plus(Duration.ofMinutes(10));
            if (OPUS_USD[i] > 0) entries.add(request(mid, "chat-1", null, "claude-opus-5-5", OPUS_USD[i], MINE));
            if (HAIKU_USD[i] > 0) entries.add(request(mid.plusSeconds(60), "sub-1", "chat-1", "claude-haiku-5-5", HAIKU_USD[i], MINE));
            // Another account's heavy use must not move this account's rates.
            entries.add(request(mid.plusSeconds(120), "chat-9", null, "claude-opus-5-5", 50, OTHER));
            used += 2 * OPUS_USD[i] + 0.5 * HAIKU_USD[i];
            readings.add(reading(from.plus(Duration.ofMinutes(30)), MINE, used, reset));
        }
        // The window rolled over: the next interval spans a reset and is not evidence.
        entries.add(request(reset.plusSeconds(60), "chat-1", null, "claude-opus-5-5", 40, MINE));
        readings.add(reading(reset.plus(Duration.ofMinutes(10)), MINE, 1, reset.plus(Duration.ofHours(5))));
        return new Fixture(readings, entries);
    }

    private record Fixture(List<QuotaReading> readings, List<Entry> entries) { }

    /**
     * On the minute, as a vendor reset is: the fixture's window then opens at its first reading (3% used).
     * Off the minute, the rounded reset puts the window's start seconds before that reading, and the
     * fit anchors 0% there, which the fixture's 3% contradicts.
     */
    private static Instant tenHoursAgoOnTheMinute() {
        return Instant.now().minus(Duration.ofHours(10)).truncatedTo(ChronoUnit.MINUTES);
    }

    private static QuotaReading reading(Instant at, String account, double used, Instant reset) {
        return new QuotaReading(at, "claude", "route:x", account, "max", List.of(new QuotaReading.Window(WINDOW, used, reset)));
    }

    @Test
    void theFitRecoversEachModelsRateAndIgnoresResetsAndOtherAccounts() {
        Fixture fixture = fixture(Instant.parse("2026-11-21T00:00:00Z"));
        List<QuotaRates.Fit> fits = QuotaRates.fit(fixture.readings(), fixture.entries());
        assertEquals(1, fits.size(), "readings without an account, or of another account, fit nothing here");
        QuotaRates.Fit fit = fits.get(0);
        assertEquals(MINE, fit.account());
        assertEquals("max", fit.plan());
        assertEquals(9, fit.intervals(), "the interval across the reset is skipped");
        assertEquals(9, fit.moving());
        assertTrue(fit.enough());
        assertEquals(2.0, fit.rates().get("claude-opus-5-5").percentPerUnit(), 1e-6);
        assertEquals(0.5, fit.rates().get("claude-haiku-5-5").percentPerUnit(), 1e-6);
        assertEquals(0.5, fit.rates().get("claude-opus-5-5").unitsPerPercent(), 1e-6, "1% ≈ $0.50 of opus");
        // 100k tokens per dollar in the fixture: 1% of opus ≈ 50k tokens, of haiku ≈ 200k.
        assertEquals(50_000, fit.rates().get("claude-opus-5-5").tokensPerPercent(), 1);
        assertEquals(200_000, fit.rates().get("claude-haiku-5-5").tokensPerPercent(), 1);
        assertEquals(0, fit.unseenPerHour(), 1e-6);
        assertEquals(1.0, fit.r2(), 1e-9);
        Entry opus = request(Instant.now(), "chat-1", null, "claude-opus-5-5", 1.5, MINE);
        assertEquals(3.0, fit.percentOf(opus), 1e-6);
        assertEquals(0, fit.percentOf(request(Instant.now(), "chat-9", null, "claude-opus-5-5", 1.5, OTHER)));
        // Each model used one token type, so a per-type fit explains nothing more: price ratios stand, tested.
        assertEquals(QuotaRates.Weighting.PRICE_RATIOS_TESTED, fit.weighting());
    }

    @Test
    void withEnoughMovementThePlansOwnWeightingOfTokenTypesIsLearnedNotTakenFromApiPrices() {
        // The plan counts a cache read at 1% of an input token; API prices say 10%. Output: 4x input (API: 5x).
        Instant start = Instant.parse("2026-11-21T00:00:00Z");
        Instant reset = start.plus(Duration.ofDays(7));
        List<QuotaReading> readings = new ArrayList<>();
        List<Entry> entries = new ArrayList<>();
        double used = 0;
        readings.add(reading(start, MINE, used, reset));
        for (int i = 0; i < 16; i++) {
            Instant from = start.plus(Duration.ofMinutes(30L * i));
            long input = 100_000L * (1 + i % 3);
            long cacheRead = 1_000_000L * (1 + (i * 7) % 9);
            long output = 10_000L * (1 + (i * 5) % 4);
            entries.add(mixed(from.plus(Duration.ofMinutes(5)), input, output, cacheRead, MINE));
            used += input / 1e6 + 0.01 * cacheRead / 1e6 + 4 * output / 1e6;
            readings.add(reading(from.plus(Duration.ofMinutes(30)), MINE, used, reset));
        }
        QuotaRates.Fit fit = QuotaRates.fit(readings, entries).get(0);
        assertEquals(QuotaRates.Weighting.LEARNED, fit.weighting(), "R² " + fit.r2());
        assertEquals(1.0, fit.rates().get("claude-opus-5-5 · input").percentPerUnit(), 1e-4);
        assertEquals(0.01, fit.rates().get("claude-opus-5-5 · cache read").percentPerUnit(), 1e-4);
        assertEquals(4.0, fit.rates().get("claude-opus-5-5 · output").percentPerUnit(), 1e-4);
        assertEquals(1.0 + 0.1 + 0.4, fit.percentOf(mixed(start, 1_000_000, 100_000, 10_000_000, MINE)), 1e-3);

        // The same readings with too few intervals to carry four rates: price ratios, assumed.
        QuotaRates.Fit early = QuotaRates.fit(readings.subList(0, 7), entries.subList(0, 6)).get(0);
        assertEquals(QuotaRates.Weighting.PRICE_RATIOS_ASSUMED, early.weighting());
        assertTrue(early.rates().containsKey("claude-opus-5-5"));
    }

    /** A request with API-priced dollars ($5/M input, $0.50/M cache read, $25/M output). */
    private static Entry mixed(Instant at, long input, long output, long cacheRead, String account) {
        double usd = 5 * input / 1e6 + 0.5 * cacheRead / 1e6 + 25 * output / 1e6;
        ModelPriceCatalog.Cost cost = new ModelPriceCatalog.Cost(usd, 5 * input / 1e6, 0, 0.5 * cacheRead / 1e6,
                25 * output / 1e6, "test", "test", false, false);
        return new Entry(at, "chat-1", "/work/alpha", "coder", "anthropic", "claude-opus-5-5", input, output, cacheRead, 0,
                null, 0, new Detail(0, 0, "claude-code", null, null, null, null, null, cost).withAccount(account));
    }

    @Test
    void growthNoRecordedRequestExplainsIsOtherUseOfTheQuotaNotARequestsShare() {
        Instant start = Instant.parse("2026-11-21T00:00:00Z");
        List<QuotaReading> readings = new ArrayList<>();
        List<Entry> entries = new ArrayList<>();
        Instant reset = start.plus(Duration.ofHours(5));
        double used = 0;
        readings.add(reading(start, MINE, used, reset));
        for (int i = 0; i < 6; i++) {
            Instant from = start.plus(Duration.ofMinutes(30L * i));
            double usd = i % 2 == 0 ? 1 : 0;
            if (usd > 0) entries.add(request(from.plus(Duration.ofMinutes(5)), "chat-1", null, "claude-opus-5-5", usd, MINE));
            used += 2 * usd + 0.5; // 1%/hour used on the web app, half-hour intervals
            readings.add(reading(from.plus(Duration.ofMinutes(30)), MINE, used, reset));
        }
        QuotaRates.Fit fit = QuotaRates.fit(readings, entries).get(0);
        assertEquals(2.0, fit.rates().get("claude-opus-5-5").percentPerUnit(), 1e-6);
        assertEquals(1.0, fit.unseenPerHour(), 1e-6);
    }

    @Test
    void wholePercentReadingsStillGiveAnUnbiasedRateFromEveryInterval() {
        // The vendor reports floor(used): a reading every 5 minutes mostly reads +0, then one reads +1.
        // Merging intervals into spans that end at each step would pick rows by their outcome and pull
        // the rate toward zero (it fitted 1.35 for a true 2.0 here); every interval is kept instead.
        double[] pattern = {0, 0.1, 0.5, 0.2, 0, 0.4, 0.3, 0.05, 0.25, 0.6};
        Instant start = Instant.parse("2026-11-21T00:00:00Z");
        Instant reset = start.plus(Duration.ofDays(7));
        List<QuotaReading> readings = new ArrayList<>();
        List<Entry> entries = new ArrayList<>();
        double used = 30.4;
        readings.add(reading(start, MINE, Math.floor(used), reset));
        int steps = 0;
        for (int i = 0; i < 300; i++) {
            Instant from = start.plus(Duration.ofMinutes(5L * i));
            double usd = pattern[i % pattern.length];
            if (usd > 0) entries.add(request(from.plus(Duration.ofMinutes(2)), "chat-1", null, "claude-opus-5-5", usd, MINE));
            double before = Math.floor(used);
            used += 2 * usd; // truth: 2% per $ of opus
            if (Math.floor(used) > before) steps++;
            readings.add(reading(from.plus(Duration.ofMinutes(5)), MINE, Math.floor(used), reset));
        }
        QuotaRates.Fit fit = QuotaRates.fit(readings, entries).get(0);
        assertEquals(300, fit.intervals(), "every reading-to-reading interval is a row");
        assertEquals(steps, fit.moving(), "each step of the whole percentage");
        double rate = fit.rates().get("claude-opus-5-5").percentPerUnit();
        assertTrue(rate > 1.8 && rate < 2.2, "rate " + rate + " R² " + fit.r2());
    }

    /**
     * Whole-percent readings every 5 minutes over 50 hours: opus every interval, haiku in its own
     * bursts ({@code haikuShare} null) or always a fixed fraction of opus beside it.
     */
    private static Fixture beside(double opusRate, double haikuRate, Double haikuShare) {
        Random random = new Random(7);
        Instant start = Instant.parse("2026-11-21T00:00:00Z");
        Instant reset = start.plus(Duration.ofDays(7));
        List<QuotaReading> readings = new ArrayList<>();
        List<Entry> entries = new ArrayList<>();
        double used = 30.4;
        readings.add(reading(start, MINE, Math.floor(used), reset));
        for (int i = 0; i < 600; i++) {
            Instant from = start.plus(Duration.ofMinutes(5L * i));
            double opus = 0.02 + 0.2 * random.nextDouble();
            double haiku = haikuShare != null ? haikuShare * opus
                    : (i / 12) % 3 == 0 ? 0.3 * random.nextDouble() : 0; // bursts: one hour in three
            entries.add(request(from.plus(Duration.ofMinutes(2)), "chat-1", null, "claude-opus-5-5", opus, MINE));
            if (haiku > 0) entries.add(request(from.plus(Duration.ofMinutes(3)), "sub-1", "chat-1", "claude-haiku-5-5", haiku, MINE));
            used += opusRate * opus + haikuRate * haiku;
            readings.add(reading(from.plus(Duration.ofMinutes(5)), MINE, Math.floor(used), reset));
        }
        return new Fixture(readings, entries);
    }

    @Test
    void aSmallModelBesideABigOneIsMeasuredFromWhenEachWholePercentStepLands() {
        // Most intervals read +0: per-interval changes cannot see haiku, the step timing of the running total can.
        Fixture fixture = beside(2.0, 1.0, null);
        QuotaRates.Fit fit = QuotaRates.fit(fixture.readings(), fixture.entries()).get(0);
        QuotaRates.Rate opus = fit.rates().get("claude-opus-5-5");
        QuotaRates.Rate haiku = fit.rates().get("claude-haiku-5-5");
        assertTrue(opus.percentPerUnit() > 1.9 && opus.percentPerUnit() < 2.1, "opus " + opus);
        assertNull(haiku.sharedWith(), "haiku has its own measured rate: " + haiku);
        assertTrue(haiku.percentPerUnit() > 0.75 && haiku.percentPerUnit() < 1.25, "haiku " + haiku);
        assertTrue(Double.isFinite(haiku.stdError()) && haiku.stdError() < 0.25, "haiku's error is stated: " + haiku);
    }

    @Test
    void aSessionThatNeverStopsIsMeasuredFromTheWindowsStartNotReadAsOtherUse() {
        // Readings come with requests, so a session that never stops looks like steady hourly growth
        // from inside the readings. The window stood at 0% when it began: requests known from then
        // (here at half the pace of the read span, as before readings were recorded) pin the rate.
        Random random = new Random(13);
        Instant began = Instant.parse("2026-11-20T05:00:00Z");
        Instant reset = began.plus(Duration.ofDays(7));
        double rate = 2;
        double otherPerHour = 0.05;
        List<QuotaReading> readings = new ArrayList<>();
        List<Entry> entries = new ArrayList<>();
        double usd = 0;
        for (int i = 0; i < 90 * 12; i++) {
            double scale = (i < 64 * 12 ? 0.5 : 1.0) * (0.5 + random.nextDouble());
            Entry entry = mixed(began.plus(Duration.ofMinutes(5L * i + 2)), Math.round(100 * scale),
                    Math.round(200 * scale), Math.round(60_000 * scale), MINE);
            entries.add(entry);
            usd += entry.costUsd();
            if (i < 64 * 12) continue;
            Instant at = began.plus(Duration.ofMinutes(5L * i + 5));
            double used = rate * usd + otherPerHour * Duration.between(began, at).toMinutes() / 60.0;
            readings.add(new QuotaReading(at, "claude", "route:x", MINE, "max",
                    List.of(new QuotaReading.Window("7-day window", Math.floor(used), reset))));
        }
        QuotaRates.Fit fit = QuotaRates.fit(readings, entries, began).get(0);
        double fitted = fit.rates().get("claude-opus-5-5").percentPerUnit();
        assertEquals(rate, fitted, 0.1, "rate " + fitted + ", other " + fit.unseenPerHour());
        assertEquals(otherPerHour, fit.unseenPerHour(), 0.03, "rate " + fitted + ", other " + fit.unseenPerHour());
    }

    @Test
    void tokenTypesThatAlwaysRiseTogetherKeepPriceRatiosRatherThanAFitThatZeroesMostOfThem() {
        // Every request has the same input : cache read : output mix, as a long session's turns do: the
        // readings cannot weigh one type against another, only the request as a whole.
        Random random = new Random(11);
        Instant start = Instant.parse("2026-11-21T00:00:00Z");
        Instant reset = start.plus(Duration.ofDays(7));
        List<QuotaReading> readings = new ArrayList<>();
        List<Entry> entries = new ArrayList<>();
        double used = 12.6;
        readings.add(reading(start, MINE, Math.floor(used), reset));
        for (int i = 0; i < 600; i++) {
            Instant from = start.plus(Duration.ofMinutes(5L * i));
            double scale = 0.2 + random.nextDouble();
            Entry entry = mixed(from.plus(Duration.ofMinutes(2)), Math.round(500 * scale),
                    Math.round(1_000 * scale), Math.round(100_000 * scale), MINE);
            entries.add(entry);
            used += 2 * entry.costUsd();
            readings.add(reading(from.plus(Duration.ofMinutes(5)), MINE, Math.floor(used), reset));
        }
        QuotaRates.Fit fit = QuotaRates.fit(readings, entries).get(0);
        assertEquals(QuotaRates.Weighting.PRICE_RATIOS_TESTED, fit.weighting(), fit.rates().toString());
        double rate = fit.rates().get("claude-opus-5-5").percentPerUnit();
        assertTrue(rate > 1.9 && rate < 2.1, "rate " + rate);
    }

    @Test
    void aSmallModelThatOnlyEverRunsInStepWithABigOneTakesItsPriceRatioNotZero() {
        // Haiku is always 5% of opus's dollars in the same interval: no reading can tell the two apart.
        Fixture fixture = beside(2.0, 2.0, 0.05);
        QuotaRates.Fit fit = QuotaRates.fit(fixture.readings(), fixture.entries()).get(0);
        QuotaRates.Rate opus = fit.rates().get("claude-opus-5-5");
        QuotaRates.Rate haiku = fit.rates().get("claude-haiku-5-5");
        assertEquals("claude-opus-5-5", haiku.sharedWith(), "not told apart from zero: " + haiku);
        assertEquals(opus.percentPerUnit(), haiku.percentPerUnit(), 1e-12);
        assertTrue(haiku.percentPerUnit() > 1.8 && haiku.percentPerUnit() < 2.2, "the price-ratio rate: " + haiku);
    }

    @Test
    void aModelSeenInTooFewStepsIsChargedAtTheBestEvidencedModelsDollarRate() {
        Instant start = Instant.parse("2026-11-21T00:00:00Z");
        Instant reset = start.plus(Duration.ofDays(7));
        double[] opus = {1, 2, 1, 3, 1, 2};
        List<QuotaReading> readings = new ArrayList<>();
        List<Entry> entries = new ArrayList<>();
        double used = 0;
        readings.add(reading(start, MINE, used, reset));
        for (int i = 0; i < opus.length; i++) {
            Instant from = start.plus(Duration.ofMinutes(30L * i));
            entries.add(request(from.plus(Duration.ofMinutes(5)), "chat-1", null, "claude-opus-5-5", opus[i], MINE));
            used += 2 * opus[i];
            if (i == 2) {
                // One haiku run lands in a step that also had unrecorded use: alone it would "explain" that use.
                entries.add(request(from.plus(Duration.ofMinutes(6)), "sub-1", "chat-1", "claude-haiku-5-5", 0.1, MINE));
                used += 3;
            }
            readings.add(reading(from.plus(Duration.ofMinutes(30)), MINE, used, reset));
        }
        QuotaRates.Fit fit = QuotaRates.fit(readings, entries).get(0);
        QuotaRates.Rate haiku = fit.rates().get("claude-haiku-5-5");
        QuotaRates.Rate opusRate = fit.rates().get("claude-opus-5-5");
        assertEquals("claude-opus-5-5", haiku.sharedWith());
        assertEquals(1, haiku.movingIntervals());
        assertNull(opusRate.sharedWith());
        assertEquals(opusRate.percentPerUnit(), haiku.percentPerUnit(), 1e-12, "same $-rate: the API price ratio");
        assertTrue(haiku.percentPerUnit() < 5, "not 30%/$ from one coincident step: " + haiku.percentPerUnit());
    }

    @Test
    void anUnpricedModelSeenInTooFewStepsIsNotMeasuredAndAddsNothingToAShare() {
        Instant start = Instant.parse("2026-11-21T00:00:00Z");
        Instant reset = start.plus(Duration.ofDays(7));
        double[] opus = {1, 2, 1, 3, 1, 2};
        List<QuotaReading> readings = new ArrayList<>();
        List<Entry> entries = new ArrayList<>();
        double used = 0;
        readings.add(reading(start, MINE, used, reset));
        Entry alias = null;
        for (int i = 0; i < opus.length; i++) {
            Instant from = start.plus(Duration.ofMinutes(30L * i));
            entries.add(request(from.plus(Duration.ofMinutes(5)), "chat-1", null, "claude-opus-5-5", opus[i], MINE));
            used += 2 * opus[i];
            if (i == 2) {
                // A request journaled under an alias with no price: only its tokens are known, in one step
                // that also had unrecorded use, which alone it would "explain" as a huge rate.
                alias = new Entry(from.plus(Duration.ofMinutes(6)), "sub-1", "/work/alpha", "coder", "anthropic",
                        "default", 50_000, 0, 0, 0, "chat-1", 0,
                        new Detail(0, 0, "claude-code", null, null, null, null, null, null).withAccount(MINE));
                entries.add(alias);
                used += 3;
            }
            readings.add(reading(from.plus(Duration.ofMinutes(30)), MINE, used, reset));
        }
        QuotaRates.Fit fit = QuotaRates.fit(readings, entries).get(0);
        QuotaRates.Rate unpriced = fit.rates().get("default (tokens)");
        assertFalse(unpriced.priced());
        assertNull(unpriced.sharedWith(), "no API price to scale a measured model's rate by");
        assertFalse(unpriced.measured(), "one step cannot tell its rate from zero: " + unpriced);
        assertTrue(fit.rates().get("claude-opus-5-5").measured());
        assertEquals(0, fit.percentOf(alias), "an unmeasured rate counts in no share");
        assertTrue(fit.unmeasured(alias));
        Entry opusRequest = request(start, "chat-1", null, "claude-opus-5-5", 1, MINE);
        assertFalse(fit.unmeasured(opusRequest));
        assertTrue(fit.percentOf(opusRequest) > 0);

        String breakdown = UsageQuotaReport.conversationBreakdown(entries, readings, List.of(fit), ZoneOffset.UTC);
        assertTrue(breakdown.matches("(?s).*default\\s+50(\\.0)?[kK] tok\\s+quota not measured yet\\n.*"), breakdown);
    }

    @Test
    void tooFewMovingIntervalsIsNotEnoughDataNotARateOfZero() {
        Instant start = Instant.parse("2026-11-21T00:00:00Z");
        List<QuotaReading> readings = List.of(reading(start, MINE, 1, null), reading(start.plusSeconds(600), MINE, 2, null),
                reading(start.plusSeconds(1200), MINE, 2, null));
        QuotaRates.Fit fit = QuotaRates.fit(readings, List.of(
                request(start.plusSeconds(300), "chat-1", null, "claude-opus-5-5", 1, MINE))).get(0);
        assertFalse(fit.enough());
        assertEquals(QuotaRates.Weighting.PRICE_RATIOS_ASSUMED, fit.weighting());
        assertEquals(0, fit.percentOf(request(start, "chat-1", null, "claude-opus-5-5", 1, MINE)));
    }

    @Test
    void costQuotaShowsTheRatesAndEachChatsShareWithItsSubagents() throws Exception {
        Path conversations = temp.resolve("conversations");
        Fixture fixture = fixture(tenHoursAgoOnTheMinute());
        for (Entry entry : fixture.entries()) {
            TokenUsageJournal.append(TokenUsageJournal.pathFor(conversations, entry.sessionId()), entry);
        }
        for (QuotaReading reading : fixture.readings()) QuotaReadingJournal.append(QuotaReadingJournal.defaultPath(), reading);

        String report = UsageCostCommand.chatReport("quota", Path.of("/work/alpha"), "chat-1", conversations);
        assertTrue(report.contains("Rates fitted from 11 vendor readings"), report);
        assertTrue(report.contains("5-hour window: 9 intervals (9 steps), R² 1.00 of the running total"), report);
        // A plan spends quota, not dollars: rates are tokens of each model's own mix per 1%.
        assertTrue(report.matches("(?s).*claude-opus-5-5\\s+1% ≈ 50k tokens.*"), report);
        assertTrue(report.matches("(?s).*claude-haiku-5-5\\s+1% ≈ 200k tokens.*"), report);
        assertFalse(report.contains("$"), report);
        // chat-1's own opus: 2% × $40 in this window, 2% × $10 in the one before (estimated); its
        // subagent's haiku ran only in the window before: 0.5% × $20. Never one sum across windows.
        assertTrue(report.matches("(?s).*5-hour\\s+earlier\\*.*chat-1\\s+80\\.00%\\s+20\\.00%"
                + ".*\\+ 1 subagent run\\s+0\\.00%\\s+10\\.00%.*\\* before the window began.*"), report);
        assertFalse(report.contains("chat-9"), "another account's chat has no share of this account\n" + report);

        String json = UsageCostCommand.chatReport("quota --json", Path.of("/work/alpha"), "chat-1", conversations);
        assertTrue(json.contains("\"tokensPerPercent\""), json);
        assertTrue(json.contains("\"enough\" : true"), json);
    }

    @Test
    void eachChatsAndEachMessagesQuotaShareSplitsByTheModelsThatSpentItSubagentsIncluded() throws Exception {
        Path conversations = temp.resolve("conversations-split");
        Fixture fixture = fixture(tenHoursAgoOnTheMinute());
        for (Entry entry : fixture.entries()) {
            TokenUsageJournal.append(TokenUsageJournal.pathFor(conversations, entry.sessionId()), entry);
        }
        Path readings = temp.resolve("split-readings.jsonl");
        for (QuotaReading reading : fixture.readings()) QuotaReadingJournal.append(readings, reading);

        UsageCostCommand command = new UsageCostCommand();
        new CommandLine(command).parseArgs("--quota", "--by", "session,model", "--project", "/work/alpha");
        String report = command.report(conversations, readings);
        assertTrue(report.contains("by session, then model:"), report);
        // chat-1: 80% of this window and 20% of the one before on its own opus, 10% before on its subagent's haiku.
        assertTrue(report.matches("(?s).*chat-1\\s+80\\.00%\\s+20\\.00%.*· claude-opus-5-5\\s+80\\.00%\\s+20\\.00%"
                + ".*· claude-haiku-5-5\\s+0\\.00%\\s+10\\.00%.*"), report);

        command = new UsageCostCommand();
        new CommandLine(command).parseArgs("--quota", "--by", "turn,model", "--session", "chat-1",
                "--project", "/work/alpha", "--json");
        String json = command.report(conversations, readings);
        assertTrue(json.contains("\"parts\""), json);
        assertTrue(json.contains("\"key\" : \"claude-haiku-5-5\""), json);
    }

    @Test
    void theDefaultReportBreaksTheConversationDownPerAccountAndModelWithoutTheQuotaKeyword() throws Exception {
        Path conversations = temp.resolve("conversations-default");
        Fixture fixture = fixture(tenHoursAgoOnTheMinute());
        for (Entry entry : fixture.entries()) {
            TokenUsageJournal.append(TokenUsageJournal.pathFor(conversations, entry.sessionId()), entry);
        }
        Path readings = temp.resolve("default-readings.jsonl");
        for (QuotaReading reading : fixture.readings()) QuotaReadingJournal.append(readings, reading);

        UsageCostCommand command = new UsageCostCommand();
        new CommandLine(command).parseArgs("--project", "/work/alpha"); // default: no --quota, no grouping
        String report = command.report(conversations, readings);

        // The conversation breakdown leads, grouped per account → per model, before the dollar table.
        assertTrue(report.contains("subscription"), report);
        assertTrue(report.contains("plan max"), report);
        assertTrue(report.contains("5-hour"), report);
        assertTrue(report.contains("% used"), report);
        // Every model the conversation used, with tokens and its estimated share of the plan's window.
        assertTrue(report.contains("claude-opus-5-5"), report);
        assertTrue(report.contains("claude-haiku-5-5"), report);
        assertTrue(report.contains("tok"), report);
        assertTrue(report.indexOf("subscription") < report.indexOf("Requests"),
                "breakdown leads, the dollar table follows: " + report);

        // With no readings (an API key has no quota window) it is still per account → per model
        // (tokens and dollars), just without a subscription window line.
        UsageCostCommand plain = new UsageCostCommand();
        new CommandLine(plain).parseArgs("--project", "/work/alpha");
        String withoutReadings = plain.report(conversations, temp.resolve("absent-readings.jsonl"));
        assertFalse(withoutReadings.contains("% used"), withoutReadings);
        assertTrue(withoutReadings.contains("claude-opus-5-5"), withoutReadings);
    }

    @Test
    void dollarsShowOnlyForAnApiKeyChargedPerTokenNeverForAPlanThatReportsQuota() {
        Fixture fixture = fixture(tenHoursAgoOnTheMinute());
        List<Entry> entries = new ArrayList<>(fixture.entries());
        String key = UsageAccounts.apiKey("anthropic", "sk-ant-breakdown");
        entries.add(request(Instant.now().minus(Duration.ofHours(1)), "chat-1", "chat-1", "claude-sonnet-5-5", 0.42, key));
        String breakdown = UsageQuotaReport.conversationBreakdown(entries, fixture.readings(),
                QuotaRates.fit(fixture.readings(), entries), ZoneOffset.UTC);

        String plan = breakdown.substring(breakdown.indexOf("(subscription)"));
        plan = plan.contains("\n\n") ? plan.substring(0, plan.indexOf("\n\n")) : plan;
        assertTrue(plan.contains("claude-opus-5-5"), breakdown);
        assertFalse(plan.contains("$"), "a plan's list-price estimate is not a cost: " + breakdown);
        assertTrue(breakdown.contains("(API key · charged per token)"), breakdown);
        assertTrue(breakdown.matches("(?s).*claude-sonnet-5-5\\s+\\S+ tok\\s+\\$0\\.42.*"), breakdown);
    }

    @Test
    void aPlanKeyIsAShareOfItsAllowanceNeverDollarsAndItsUseBeforeReadingsIsEstimatedAtItsFittedRate() {
        String key = UsageAccounts.apiKey("opencode-go", "sk-go-plan");
        // Never read: a plan key all the same, so no dollars, and its share is not measured.
        Entry unread = request(Instant.now().minus(Duration.ofDays(1)), "chat-1", null, "opencode-go/qwen4-max", 0.42, key);
        String before = UsageQuotaReport.conversationBreakdown(List.of(unread), List.of(), List.of(), ZoneOffset.UTC);
        assertTrue(before.contains("plan key · no quota reading of it yet"), before);
        assertFalse(before.contains("$"), "a plan key's list-price estimate is not a cost: " + before);
        assertFalse(before.contains("charged per token"), before);
        assertEquals(UsageCostSummary.Billing.PLAN, UsageCostSummary.billing(unread, Set.of()));

        // Readings of the key while it ran: the same fit as any plan, and its earlier use is a share too.
        Fixture fixture = fixture(tenHoursAgoOnTheMinute());
        List<QuotaReading> readings = fixture.readings().stream()
                .map(r -> new QuotaReading(r.at(), "opencode-go", r.route(), key, "go", r.windows())).toList();
        List<Entry> entries = new ArrayList<>(fixture.entries().stream()
                .map(e -> MINE.equals(QuotaRates.account(e)) ? e.withDetail(e.detail().withAccount(key)) : e).toList());
        entries.add(unread.withModel("claude-opus-5-5"));
        String after = UsageQuotaReport.conversationBreakdown(entries, readings, QuotaRates.fit(readings, entries), ZoneOffset.UTC);
        String section = after.substring(after.indexOf(UsageAccounts.label(key)));
        section = section.contains("\n\n") ? section.substring(0, section.indexOf("\n\n")) : section;
        assertTrue(section.contains("(subscription)"), after);
        assertTrue(section.matches("(?s).*claude-opus-5-5.*(previous|earlier) 5-hour [0-9.]+% \\(est\\.\\).*"), after);
        assertFalse(section.contains("$"), after);
    }

    @Test
    void aVendorsSubSecondResetJitterIsReadAsTheMinuteItMeans() {
        assertEquals(Instant.parse("2026-11-27T05:00:00Z"), QuotaRates.resetsAt(Instant.parse("2026-11-27T04:59:59.627Z")));
        assertEquals(Instant.parse("2026-11-27T05:00:00Z"), QuotaRates.resetsAt(Instant.parse("2026-11-27T05:00:00.286Z")));
        assertEquals(Instant.parse("2026-11-20T05:00:00Z"),
                QuotaRates.began("7-day window", Instant.parse("2026-11-27T04:59:59.627Z")));
    }

    @Test
    void aReportReachingBackBeforeTheWindowBeganSplitsThePreviousWindowOutAsAnEstimate() {
        Instant start = Instant.parse("2026-11-21T00:00:00Z");
        Fixture fixture = fixture(start);
        List<QuotaRates.Fit> fits = QuotaRates.fit(fixture.readings(), fixture.entries());
        QuotaRates.Fit fit = fits.get(0);
        Instant began = start.plus(Duration.ofHours(5)); // the newest reading's window began at the reset
        // The whole session: from its first request in the window before, to after the reset.
        Instant from = start;
        Instant to = began.plus(Duration.ofHours(1));
        List<Entry> session = fixture.entries().stream().filter(e -> MINE.equals(QuotaRates.account(e))).toList();

        String text = UsageQuotaReport.conversationBreakdown(session, fixture.readings(), fits, ZoneOffset.UTC,
                ClaudeAccountBackfill.Tally.NONE, from, to, fixture.entries(), start);

        double current = 0, previous = 0;
        for (Entry entry : session) {
            if (entry.at().isBefore(began)) previous += fit.percentOf(entry);
            else current += fit.percentOf(entry);
        }
        assertEquals(80, current, 1e-6, "2% × the $40 after the reset");
        assertEquals(30, previous, 1e-6, "2% × $10 of opus + 0.5% × $20 of haiku before it");
        assertTrue(text.contains(String.format(Locale.ROOT, "%.2f%% this window so far (since 2026-11-21 05:00)\n", current)), text);
        assertFalse(text.contains("of it in this report"), "the report covers the whole window: " + text);
        assertTrue(text.contains(String.format(Locale.ROOT, "%.2f%% of the previous window (2026-11-21 00:00 → 2026-11-21 05:00),"
                + " estimated at this window's rates: no readings then", previous)), text);
        assertTrue(text.matches("(?s).*claude-opus-5-5\\s+\\S+ tok\\s+5-hour 80\\.00% · previous 5-hour 20\\.00% \\(est\\.\\).*"), text);
        assertTrue(text.matches("(?s).*claude-haiku-5-5\\s+\\S+ tok\\s+previous 5-hour 10\\.00% \\(est\\.\\).*"), text);
    }

    @Test
    void eachWindowSaysWhatItsSharesCoverTheReportAndTheSameScopeSinceTheWindowBegan() {
        Instant start = Instant.parse("2026-11-21T00:00:00Z");
        Fixture fixture = fixture(start);
        Instant began = start.plus(Duration.ofHours(5)); // the newest reading's window: reset less 5 hours
        List<Entry> history = new ArrayList<>(fixture.entries());
        Entry early = request(began.plus(Duration.ofMinutes(30)), "chat-1", null, "claude-opus-5-5", 1, MINE);
        Entry inReport = request(began.plus(Duration.ofHours(3)), "chat-1", null, "claude-opus-5-5", 2, MINE);
        history.add(early);
        history.add(inReport);
        List<QuotaRates.Fit> fits = QuotaRates.fit(fixture.readings(), fixture.entries());
        QuotaRates.Fit fit = fits.get(0);
        // A report of two hours inside a 5-hour window (like /cost today inside the 7-day week).
        Instant from = began.plus(Duration.ofHours(2));
        Instant to = began.plus(Duration.ofHours(4));
        List<Entry> report = history.stream().filter(e -> !e.at().isBefore(from) && e.at().isBefore(to)).toList();

        String text = UsageQuotaReport.conversationBreakdown(report, fixture.readings(), fits, ZoneOffset.UTC,
                ClaudeAccountBackfill.Tally.NONE, from, to, history, start);

        double reportShare = fit.percentOf(inReport);
        double sinceShare = 0;
        for (Entry entry : history) if (!entry.at().isBefore(began)) sinceShare += fit.percentOf(entry);
        assertTrue(sinceShare > reportShare, "the window's earlier requests count since it began");
        assertTrue(text.contains(String.format(Locale.ROOT,
                "%.2f%% this window so far (since 2026-11-21 05:00) · %.2f%% of it in this report"
                        + " (2026-11-21 07:00 → 2026-11-21 09:00)", sinceShare, reportShare)), text);
        assertFalse(text.contains("previous window"), "the report lies inside the window: " + text);

        // History that starts after the window began cannot say what it used since then.
        String partial = UsageQuotaReport.conversationBreakdown(report, fixture.readings(), fits, ZoneOffset.UTC,
                ClaudeAccountBackfill.Tally.NONE, from, to, history, began.plus(Duration.ofHours(1)));
        assertTrue(partial.contains("of it in this report"), partial);
        assertFalse(partial.contains("this window so far"), partial);
        // Without the report's range there is nothing to label.
        assertFalse(UsageQuotaReport.conversationBreakdown(report, fixture.readings(), fits, ZoneOffset.UTC)
                .contains("this report"));

        assertEquals(began, UsageQuotaReport.began(new QuotaReading.Window("7-day Opus window", 10, began.plus(Duration.ofDays(7)))));
        assertNull(UsageQuotaReport.began(new QuotaReading.Window("Extra usage", 10, began)), "a label naming no length");
        assertEquals(began.atOffset(ZoneOffset.UTC).minusMonths(1).toInstant(),
                UsageQuotaReport.began(new QuotaReading.Window("monthly", 10, began)), "a month: back by the calendar");
    }

    @Test
    void noReadingsSaysHowTheyAreTaken() {
        String report = UsageCostCommand.chatReport("quota", Path.of("/work/alpha"), "chat-1", temp.resolve("none"));
        assertTrue(report.contains(UsageQuotaReport.NO_READINGS), report);
    }

    @Test
    void modelScopedAndDisjointQuotaWindowsAttributeOnlyTheirOwnModelsAndSkipNonTokenWindows() {
        Instant t0 = Instant.parse("2026-11-28T00:00:00Z");
        String geminiAcct = "gemini:acct-pools";
        Instant reset = t0.plus(Duration.ofDays(7));
        List<QuotaReading> readings = new ArrayList<>();
        List<Entry> entries = new ArrayList<>();
        double[] gemCosts = {1.0, 3.0, 1.5, 4.0, 2.0};
        double[] cgCosts = {2.0, 0.5, 3.0, 1.0, 2.5};
        double gemUsed = 0;
        double cgUsed = 0;
        for (int i = 0; i <= gemCosts.length; i++) {
            Instant at = t0.plus(Duration.ofMinutes(i * 10L));
            readings.add(new QuotaReading(at, UsageAccounts.GEMINI, "r-agy", geminiAcct, null, List.of(
                    new QuotaReading.Window("Gemini Models weekly window", gemUsed, reset),
                    new QuotaReading.Window("Claude and GPT models weekly window", cgUsed, reset))));
            if (i < gemCosts.length) {
                entries.add(request(at.plusSeconds(30), "chat-1", null, "gemini-4-hydrogen-high", gemCosts[i], geminiAcct));
                entries.add(request(at.plusSeconds(60), "sub-1", "chat-1", "claude-opus-5-5", cgCosts[i], geminiAcct));
                gemUsed += 2.0 * gemCosts[i];
                cgUsed += 5.0 * cgCosts[i];
            }
        }
        // Also verify non-token windows (Z.AI MCP/search, Codex Code review) are skipped by QuotaRates.fit.
        String zaiAcct = "zai:key-nontoken";
        readings.add(new QuotaReading(t0, "zai", "r-zai", zaiAcct, "pro", List.of(
                new QuotaReading.Window("MCP/search quota (monthly)", 10.0, reset))));

        List<QuotaRates.Fit> fits = QuotaRates.fit(readings, entries);
        assertEquals(2, fits.size(), "non-token MCP/search window is skipped; both agy pools fit");
        QuotaRates.Fit gemFit = fits.stream().filter(f -> f.window().startsWith("Gemini")).findFirst().orElseThrow();
        QuotaRates.Fit cgFit = fits.stream().filter(f -> f.window().startsWith("Claude and GPT")).findFirst().orElseThrow();
        assertTrue(gemFit.enough() && cgFit.enough(), "both disjoint pools have enough evidence");
        Entry gemEntry = entries.get(0);
        Entry claudeEntry = entries.get(1);
        assertEquals(2.0 * gemCosts[0], gemFit.percentOf(gemEntry), 0.05);
        assertEquals(0.0, gemFit.percentOf(claudeEntry), 1e-9, "Claude model never attributed to Gemini pool");
        assertFalse(gemFit.unmeasured(claudeEntry));
        assertEquals(5.0 * cgCosts[0], cgFit.percentOf(claudeEntry), 0.05);
        assertEquals(0.0, cgFit.percentOf(gemEntry), 1e-9, "Gemini model never attributed to Claude/GPT pool");

        // TableQuota retains BOTH disjoint pools on the same account.
        UsageCostCommand.TableQuota tableQuota = UsageCostCommand.TableQuota.of(fits);
        String described = tableQuota.describe(List.of(gemEntry, claudeEntry));
        assertTrue(described.contains("Gemini Models weekly window"), described);
        assertTrue(described.contains("Claude and GPT models weekly window"), described);
    }

    @Test
    void quotaReportBreaksDownMainVsSubagentsByModelAgentAndJsonWithTotalsAndVendorLatest() throws Exception {
        Path conversations = temp.resolve("conversations-breakdown");
        Instant t0 = tenHoursAgoOnTheMinute();
        Fixture fixture = fixture(t0);
        List<Entry> entries = new ArrayList<>(fixture.entries());
        // Add a subagent running opus in the current window alongside the main chat's opus.
        Instant currentAt = t0.plus(Duration.ofHours(6)).plusSeconds(30);
        entries.add(request(currentAt, "sub-opus", "chat-1", "claude-opus-5-5", 1.0, MINE));
        for (Entry entry : entries) {
            TokenUsageJournal.append(TokenUsageJournal.pathFor(conversations, entry.sessionId()), entry);
        }
        Path readings = temp.resolve("breakdown-readings.jsonl");
        for (QuotaReading reading : fixture.readings()) QuotaReadingJournal.append(readings, reading);

        // --quota --by model: shows main chat vs subagent runs under opus, plus Total line and latest vendor %.
        UsageCostCommand byModel = new UsageCostCommand();
        new CommandLine(byModel).parseArgs("--quota", "--by", "model", "--project", "/work/alpha");
        String modelText = byModel.report(conversations, readings);
        assertTrue(modelText.contains("· latest "), "window header shows latest vendor meter: " + modelText);
        assertTrue(modelText.contains("main chat"), "model row splits main chat: " + modelText);
        assertTrue(modelText.contains("+ 1 subagent run"), "model row splits subagent runs: " + modelText);
        assertTrue(modelText.contains("Total for "), "account total line present: " + modelText);
        assertTrue(modelText.contains("vendor latest"), "account total compares with vendor meter: " + modelText);

        // --quota --by model --json: includes window totals and per-row current/earlier/subagent splits.
        UsageCostCommand byModelJson = new UsageCostCommand();
        new CommandLine(byModelJson).parseArgs("--quota", "--by", "model", "--project", "/work/alpha", "--json");
        String json = byModelJson.report(conversations, readings);
        assertTrue(json.contains("\"latestUsedPercent\""), json);
        assertTrue(json.contains("\"totalPercent\""), json);
        assertTrue(json.contains("\"mainPercent\""), json);
        assertTrue(json.contains("\"subagentsPercent\""), json);
        assertTrue(json.contains("\"delegatedSubagentPercent\""), json);
        assertTrue(json.contains("\"currentPercent\""), json);

        // Default /cost conversationBreakdown also surfaces main vs subagents for models with subagents.
        String breakdown = UsageQuotaReport.conversationBreakdown(
                entries.stream().filter(e -> MINE.equals(QuotaRates.account(e))).toList(),
                fixture.readings(), QuotaRates.fit(fixture.readings(), entries), ZoneOffset.UTC);
        assertTrue(breakdown.contains("main ") && breakdown.contains("subagents "), breakdown);
    }

    @Test
    void quotaReportFallsBackToVendorFormulaForPlanKeysWithTooFewSteps() {
        Instant t0 = Instant.parse("2026-11-28T10:00:00Z");
        String zaiKey = UsageAccounts.apiKey("zai", "zai-formula-test");
        List<QuotaReading> readings = List.of(new QuotaReading(t0.plus(Duration.ofMinutes(5)), "zai", "r-zai", zaiKey, "pro",
                List.of(new QuotaReading.Window("Coding plan token quota (5 hours)", 8.0, null))));
        Entry mainEntry = new Entry(t0.plusSeconds(30), "chat-z", "/work/alpha", "coder", "zai", "glm-5.3",
                100_000, 20_000, 0, 0, null, 0,
                TokenUsageJournal.Detail.of(0, 0, TokenUsageJournal.Detail.SOURCE_KOMPILE).withAccount(zaiKey));
        Entry subEntry = new Entry(t0.plusSeconds(60), "sub-z", "/work/alpha", "researcher", "zai", "glm-5.3",
                50_000, 10_000, 0, 0, "chat-z", 0,
                TokenUsageJournal.Detail.of(0, 0, TokenUsageJournal.Detail.SOURCE_KOMPILE).withAccount(zaiKey));
        List<Entry> entries = List.of(mainEntry, subEntry);
        List<QuotaRates.Fit> fits = QuotaRates.fit(readings, entries);
        assertFalse(fits.get(0).enough(), "single reading has < 3 steps");

        UsageCostCommand.Query query = new UsageCostCommand.Query(t0, t0.plus(Duration.ofHours(1)), "/work/alpha", null,
                UsageCostCommand.GroupBy.session, null);
        String text = UsageQuotaReport.render(query, t0, readings, fits, entries, ClaudeAccountBackfill.Tally.NONE,
                ZoneOffset.UTC, false, PlanAllowances.load());
        assertTrue(text.contains("using vendor formula for shares below"), text);
        assertTrue(text.contains("chat-z"), text);
        assertTrue(text.contains("+ 1 subagent run"), text);
        assertTrue(text.contains("Total for "), text);

        String json = UsageQuotaReport.render(query, t0, readings, fits, entries, ClaudeAccountBackfill.Tally.NONE,
                ZoneOffset.UTC, true, PlanAllowances.load());
        assertTrue(json.contains("\"weighting\" : \"formula\""), json);
        assertTrue(json.contains("\"key\" : \"chat-z\""), json);
    }

    @Test
    void smallNonResetDipsWithUnchangedResetKeepOneSegmentAndPriceGeminiVariantSuffixes() {
        ModelPriceCatalog catalog = ModelPriceCatalog.shared();
        assertTrue(catalog.rates("gemini", "gemini-4-neon-high").isPresent(), "gemini-4-neon-high should match price rule");
        assertTrue(catalog.rates("gemini", "gemini-4-hydrogen-high").isPresent(), "gemini-4-hydrogen-high should match price rule");

        String gem = "gemini:00000000000000aa";
        Instant start = Instant.parse("2026-12-01T00:00:00Z");
        Instant reset = start.plus(Duration.ofDays(7));
        List<QuotaReading> readings = new ArrayList<>();
        List<Entry> entries = new ArrayList<>();
        double used = 10.0;
        readings.add(new QuotaReading(start, "gemini", "route:g", gem, null,
                List.of(new QuotaReading.Window("Gemini Models weekly window", used, reset))));
        double[] deltas = {0.5, 0.8, 0.4, 0.7, 0.6, 0.9, 0.5, 0.8};
        for (int i = 0; i < deltas.length; i++) {
            Instant from = start.plus(Duration.ofMinutes(30L * i));
            double usd = deltas[i];
            Entry e = new Entry(from.plus(Duration.ofMinutes(5)), "chat-g", "/work/alpha", "coder", "gemini",
                    "gemini-4-neon-high", 100_000, 10_000, 1_000_000, 0, null, 0,
                    new Detail(0, 0, "kompile", null, null, null, null, null,
                            new ModelPriceCatalog.Cost(usd, usd, 0, 0, 0, "*gemini-4-neon*", "test", false, false))
                            .withAccount(gem));
            entries.add(e);
            // Simulate a small fractional replenishment/jitter dip on reading 3 & 6 while resetsAt is unchanged.
            used += 2.0 * usd - (i == 2 || i == 5 ? 0.15 : 0.0);
            readings.add(new QuotaReading(from.plus(Duration.ofMinutes(30)), "gemini", "route:g", gem, null,
                    List.of(new QuotaReading.Window("Gemini Models weekly window", used, reset))));
        }
        QuotaRates.Fit fit = QuotaRates.fit(readings, entries, start).get(0);
        assertTrue(fit.enough(), "weekly window should converge despite small non-reset dips: " + fit);
        QuotaRates.Rate rate = fit.rates().get("gemini-4-neon-high");
        assertTrue(rate != null && rate.measured(), "gemini-4-neon-high should be measured: " + fit.rates());
        assertTrue(rate.percentPerUnit() > 1.5 && rate.percentPerUnit() < 2.5, "rate: " + rate.percentPerUnit());
    }

    @Test
    void subagentGroupingAndUsageBreakdownExposePerRunAndCurrentWindowQuota() throws Exception {
        Path conversations = temp.resolve("conversations-subagent");
        Fixture fixture = fixture(tenHoursAgoOnTheMinute());
        for (Entry entry : fixture.entries()) {
            TokenUsageJournal.append(TokenUsageJournal.pathFor(conversations, entry.sessionId()), entry);
        }
        Path readings = temp.resolve("subagent-readings.jsonl");
        for (QuotaReading reading : fixture.readings()) QuotaReadingJournal.append(readings, reading);

        // Distinct concise column labels for multi-word windows (<=10 chars so adjacent 12-wide columns keep >=3 spaces).
        assertEquals("Gemini 5h", UsageQuotaReport.columnWindow("Gemini Models 5-hour window"));
        assertEquals("Gemini 7d", UsageQuotaReport.columnWindow("Gemini Models weekly window"));
        assertEquals("5-hour", UsageQuotaReport.columnWindow("Coding plan credit quota (5 hours)"));
        assertEquals("1-week", UsageQuotaReport.columnWindow("Coding plan credit quota (1 week)"));

        // Per-subagent run grouping in /cost quota and /cost.
        UsageCostCommand cmd = new UsageCostCommand();
        new CommandLine(cmd).parseArgs("--quota", "--by", "subagent", "--project", "/work/alpha");
        String quotaBySub = cmd.report(conversations, readings);
        assertTrue(quotaBySub.contains("by subagent:"), quotaBySub);
        assertTrue(quotaBySub.contains("(main chat)"), quotaBySub);
        assertTrue(quotaBySub.contains("coder · sub-1"), quotaBySub);

        // /usage current-window breakdown shows this session, project, and models.
        QuotaReading latest = fixture.readings().get(fixture.readings().size() - 1);
        String usageSummary = UsageCostCommand.usageQuotaBreakdown(latest, Path.of("/work/alpha"), "chat-1",
                conversations, readings);
        assertTrue(usageSummary.contains("Estimated current-window share"), usageSummary);
        assertTrue(usageSummary.contains("This session"), usageSummary);
        assertTrue(usageSummary.contains("claude-opus-5-5"), usageSummary);
        assertTrue(usageSummary.contains("/cost quota --by subagent"), usageSummary);
    }
}
