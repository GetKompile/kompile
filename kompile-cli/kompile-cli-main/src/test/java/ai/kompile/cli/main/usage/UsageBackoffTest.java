package ai.kompile.cli.main.usage;

import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TemporaryUserHome
class UsageBackoffTest {
    @TempDir Path temp;

    @Test
    void consecutive429sWithoutRetryAfterDoubleUpToTheCapAndASuccessStartsOver() throws Exception {
        Path file = temp.resolve(UsageBackoff.FILE);
        String key = UsageBackoff.key("api.anthropic.com", "Bearer secret-token");
        assertNotNull(key);
        assertNotEquals(key, UsageBackoff.key("api.anthropic.com", "Bearer another-token"), "each credential backs off alone");
        Instant now = Instant.parse("2026-11-25T09:00:00Z");

        Instant until = UsageBackoff.strike(file, key, now, null);
        assertEquals(now.plus(Duration.ofMinutes(1)), until);
        assertEquals(until, UsageBackoff.blockedUntil(file, key, now.plusSeconds(30)));
        assertNull(UsageBackoff.blockedUntil(file, key, until), "the backoff ends at its time");
        assertFalse(Files.readString(file).contains("secret-token"));

        for (long minutes : new long[]{2, 4, 8, 16, 30, 30}) {
            now = until;
            until = UsageBackoff.strike(file, key, now, null);
            assertEquals(now.plus(Duration.ofMinutes(minutes)), until);
        }

        UsageBackoff.clear(file, key);
        assertNull(UsageBackoff.blockedUntil(file, key, now));
        assertEquals(now.plus(UsageBackoff.FIRST), UsageBackoff.strike(file, key, now, null));
    }

    @Test
    void retryAfterWinsButIsCappedAndAnUnreadableFileIsNoBackoff() throws Exception {
        Path file = temp.resolve(UsageBackoff.FILE);
        String key = UsageBackoff.key("chatgpt.com", "Bearer token");
        Instant now = Instant.parse("2026-11-25T09:00:00Z");
        assertEquals(now.plusSeconds(7), UsageBackoff.strike(file, key, now, Duration.ofSeconds(7)));
        assertEquals(now.plus(UsageBackoff.MOST_RETRY_AFTER), UsageBackoff.strike(file, key, now, Duration.ofDays(2)));
        // A shorter Retry-After never shortens a backoff already recorded.
        assertEquals(now.plus(UsageBackoff.MOST_RETRY_AFTER), UsageBackoff.strike(file, key, now, Duration.ofSeconds(5)));

        Files.writeString(file, "not json");
        assertNull(UsageBackoff.blockedUntil(file, key, now));
        assertEquals(now.plus(UsageBackoff.FIRST), UsageBackoff.strike(file, key, now, null), "a corrupt file starts over");
        assertTrue(Files.readString(file).contains(key));
        assertNull(UsageBackoff.blockedUntil(null, key, now));
        assertEquals(now.plus(UsageBackoff.FIRST), UsageBackoff.strike(null, null, now, null));
    }
}
