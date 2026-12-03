package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TemporaryUserHome
class SubagentOverheadFloorTest {

    @TempDir
    Path directory;

    private static SubagentBudget budget(long tokens) {
        return new SubagentBudget(tokens, 0, SubagentBudget.Components.BILLED_EQUIVALENT);
    }

    @Test
    void unmeasuredRouteIsAdmitted() {
        SubagentOverheadFloor floors = new SubagentOverheadFloor(directory.resolve("floors.json"));
        assertNull(floors.refusal("anthropic|claude-code|claude-haiku-4-5", budget(60_000)));
    }

    /** The reported run: ~98k of startup context written to cache against a 60k budget. */
    @Test
    void floorAtOrAboveTheBudgetRefusesAndNamesTheFix() {
        SubagentOverheadFloor floors = new SubagentOverheadFloor(directory.resolve("floors.json"));
        String route = "anthropic|claude-code|claude-haiku-4-5";
        floors.record(route, 16, 1, 0, 98_600);

        String refusal = floors.refusal(route, budget(60_000));
        assertNotNull(refusal);
        assertTrue(refusal.contains("Refused before launch"), refusal);
        assertTrue(refusal.contains("anthropic/claude-haiku-4-5 via claude-code"), refusal);
        assertTrue(refusal.contains("98.6k"), refusal);
        assertTrue(refusal.contains("60.0k token budget"), refusal);
        assertTrue(refusal.contains("/subagent-config budget"), refusal);

        assertNull(floors.refusal(route, budget(150_000)), "a budget above the floor is admitted");
        assertNull(floors.refusal(route, budget(0)), "an unlimited budget is admitted");
    }

    /**
     * The run that was admitted: first request 48.8k written + 45.1k read (~53.3k, 89% of 60k).
     * Below the budget on its own, but its next request re-reads ~93.9k of context (~9.4k more),
     * so the projection (~62.7k) is past the 90% finalize line (54k): refused.
     */
    @Test
    void firstRequestPlusOneRereadIsProjectedAgainstTheFinalizeLine() {
        SubagentOverheadFloor floors = new SubagentOverheadFloor(directory.resolve("floors.json"));
        String route = "anthropic|claude-code|haiku";
        floors.record(route, 2, 20, 45_094, 48_768);

        String refusal = floors.refusal(route, budget(60_000));
        assertNotNull(refusal, "89% before any work must not be admitted");
        assertTrue(refusal.contains("53.3k"), refusal);
        assertTrue(refusal.contains("9.4k more"), refusal);
        assertTrue(refusal.contains("62.7k"), refusal);
        assertTrue(refusal.contains("90% finalize line"), refusal);

        assertNull(floors.refusal(route, budget(75_000)), "room for its first steps is admitted");
    }

    @Test
    void floorIsWeighedLikeTheBudgetWeighsUsage() {
        SubagentOverheadFloor floors = new SubagentOverheadFloor(directory.resolve("floors.json"));
        String route = "anthropic|claude-code|claude-haiku-4-5";
        // A warm prompt cache: 90k read at 0.1 + 2k written = ~11k billed-equivalent.
        floors.record(route, 10, 1, 90_000, 2_000);
        assertNull(floors.refusal(route, budget(60_000)));
        SubagentBudget raw = new SubagentBudget(60_000, 0, SubagentBudget.Components.RAW);
        assertNotNull(floors.refusal(route, raw), "RAW counts the cache reads in full");
    }

    @Test
    void latestMeasurementWinsAndSurvivesReload() {
        Path file = directory.resolve("floors.json");
        String route = "custom|provider|model";
        SubagentOverheadFloor floors = new SubagentOverheadFloor(file);
        floors.record(route, 80_000, 1, 0, 0);
        floors.record(route, 20_000, 1, 0, 0);

        SubagentOverheadFloor reloaded = new SubagentOverheadFloor(file);
        assertEquals(20_000, reloaded.lookup(route).input());
        assertNull(reloaded.refusal(route, budget(60_000)));
    }

    @Test
    void tighterSessionTotalDecides() {
        SubagentOverheadFloor floors = new SubagentOverheadFloor(directory.resolve("floors.json"));
        String route = "custom|provider|model";
        floors.record(route, 30_000, 1, 0, 0);
        SubagentSessionTally tally = SubagentSessionTally.forSession("overhead-floor-session", 100_000);
        tally.add(80_000);

        String refusal = floors.refusal(route, budget(60_000).withSessionTally(tally));
        assertNotNull(refusal);
        assertTrue(refusal.contains("left of this session's subagent total"), refusal);
    }

    @Test
    void routeKeySeparatesTransports() {
        ChatConfig claudeCode = new ChatConfig("anthropic", null, "claude-haiku-4-5", null);
        claudeCode.setAuthenticationMethod("native");
        assertEquals("anthropic|claude-code|claude-haiku-4-5",
                SubagentOverheadFloor.routeKey(claudeCode, "claude-haiku-4-5"));
        ChatConfig http = new ChatConfig("custom", "key", "model", "http://127.0.0.1:1");
        assertEquals("custom|provider|model", SubagentOverheadFloor.routeKey(http, "model"));
    }

    @Test
    void sharedStoreFollowsTheKompileHome() {
        SubagentOverheadFloor first = SubagentOverheadFloor.shared();
        assertEquals(first, SubagentOverheadFloor.shared(), "same home, same store");
    }
}
