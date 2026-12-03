package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TemporaryUserHome
class WebSearchToolTest {

    @Test
    void theBraveKeyComesFromTheEnvironmentElseTheStoredBraveCredential() throws Exception {
        CredentialStore store = CredentialStore.create();
        assertNull(WebSearchTool.braveApiKey(Map.<String, String>of()::get, store), "nothing configured");

        store.putApiKey(WebSearchTool.BRAVE_PROVIDER, "stored-test-key");
        assertEquals("stored-test-key", WebSearchTool.braveApiKey(Map.<String, String>of()::get, store));
        assertEquals("env-test-key",
                WebSearchTool.braveApiKey(Map.of("BRAVE_API_KEY", "env-test-key")::get, store), "the environment wins");
    }

    @Test
    void aBotChallengeOrJavaScriptWallIsReportedAsBlockedNotAsNoResults() {
        // Measured 2026-11-22: DuckDuckGo's html and lite endpoints answer HTTP 202 with an
        // "anomaly" challenge page; Google answers 200 with its JavaScript-required page.
        String challenge = "<html><title>DuckDuckGo</title><div class=\"anomaly-modal__title\">"
                + "Unfortunately, bots use DuckDuckGo too.</div><form id=\"challenge-form\"></form></html>";
        String reason = WebSearchTool.blockedReason("DuckDuckGo", 202, challenge);
        assertNotNull(reason);
        assertTrue(reason.contains("bot challenge") && reason.contains("202"), reason);

        String jsWall = "<html><title>Google Search</title><noscript><meta content=\"0;url=/httpservice/retry/enablejs\">"
                + "</noscript></html>";
        assertNotNull(WebSearchTool.blockedReason("Google", 200, jsWall));
    }

    @Test
    void aRealResultsPageEvenAnEmptyOneIsNotBlocked() {
        String results = "<a rel=\"nofollow\" class=\"result__a\" href=\"//duckduckgo.com/l/?uddg=https%3A%2F%2Fopentelemetry.io\">"
                + "OpenTelemetry</a>";
        assertNull(WebSearchTool.blockedReason("DuckDuckGo", 200, results));
        assertNull(WebSearchTool.blockedReason("DuckDuckGo", 200, "<html><div class=\"no-results\">No results.</div></html>"));
        assertNull(WebSearchTool.blockedReason("Google", 200, "<a href=\"/url?q=https://opentelemetry.io&amp;sa=U\"><h3>OTel</h3></a>"));
    }
}
