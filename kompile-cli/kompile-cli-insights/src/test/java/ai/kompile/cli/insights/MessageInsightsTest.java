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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MessageInsightsTest {

    private static final Instant NOW = Instant.parse("2026-11-12T00:00:00Z");
    private static final Instant SENT = Instant.parse("2026-11-11T23:00:00Z");
    private static final Instant ACKED = Instant.parse("2026-11-11T23:00:05Z");

    @TempDir
    Path coordination;

    private static InsightReport ask(Path coordination, String question, String... sessionIds) throws IOException {
        return new MessageInsights(coordination, InsightsConfig.defaults())
                .report(InsightsQuery.parse("messages", question, List.of(sessionIds), NOW, ZoneOffset.UTC, 7));
    }

    @Test
    void reportsPendingPerInboxAndAckLatencyFromTheJournal() throws Exception {
        pending("agent-a", "agent-a", "agent-b", SENT, "hello a");
        pending("agent-b", "agent-b", "agent-a", SENT, "hello b");
        journal("2026-11", "{\"messageId\":\"m-1\",\"senderSessionId\":\"agent-a\","
                + "\"targetSessionId\":\"agent-b\",\"kind\":\"request\","
                + "\"sentAt\":\"2026-11-11T23:00:00Z\",\"ackedAt\":\"2026-11-11T23:00:05Z\",\"latencyMs\":5000}");
        journal("2026-11", "{\"messageId\":\"m-2\",\"senderSessionId\":\"agent-c\","
                + "\"targetSessionId\":\"agent-b\",\"kind\":\"notice\","
                + "\"sentAt\":\"2026-11-11T22:00:00Z\",\"ackedAt\":\"2026-11-11T22:00:30Z\",\"latencyMs\":30000}");

        InsightReport report = ask(coordination, "messages");
        String text = report.getText();
        assertTrue(text.contains("2 pending messages across 2 mailboxes"), text);
        assertTrue(text.contains("2 acked messages"), text);
        assertTrue(text.contains("avg 17.5s"), text);
        assertTrue(text.contains("median 17.5s"), text);
        assertTrue(text.contains("max 30.0s"), text);
        assertTrue(text.contains("Coverage: "), text);
    }

    @Test
    void aSessionScopedQuestionFiltersPendingAndAcks() throws Exception {
        pending("agent-a", "agent-a", "agent-b", SENT, "for a");
        pending("agent-c", "agent-c", "agent-d", SENT, "for c");
        journal("2026-11", "{\"messageId\":\"m-1\",\"senderSessionId\":\"agent-a\","
                + "\"targetSessionId\":\"agent-b\",\"sentAt\":\"2026-11-11T23:00:00Z\","
                + "\"ackedAt\":\"2026-11-11T23:00:05Z\",\"latencyMs\":5000}");

        InsightReport scoped = ask(coordination, "messages for this session session:agent-b", "agent-b");
        String text = scoped.getText();
        assertTrue(text.contains("1 pending message across 1 mailbox"), text);
        assertTrue(text.contains("agent-a"), text);
        assertFalse(text.contains("agent-c"), text);
        assertFalse(text.contains("agent-d"), text);
    }

    @Test
    void acksOutsideTheReportWindowAreExcludedAndOlderJournalsStillParse() throws Exception {
        journal("2025-01", "{\"messageId\":\"old\",\"senderSessionId\":\"agent-a\","
                + "\"targetSessionId\":\"agent-b\",\"sentAt\":\"2025-01-01T00:00:00Z\","
                + "\"ackedAt\":\"2025-01-01T00:10:00Z\",\"latencyMs\":600000}");
        journal("2026-11", "{\"messageId\":\"new\",\"senderSessionId\":\"agent-a\","
                + "\"targetSessionId\":\"agent-b\",\"sentAt\":\"2026-11-11T23:00:00Z\","
                + "\"ackedAt\":\"2026-11-11T23:00:05Z\",\"latencyMs\":5000}");
        journal("2026-11", "not json at all");

        InsightReport report = ask(coordination, "messages last 24 hours");
        String text = report.getText();
        assertTrue(text.contains("1 acked message"), text);
        assertTrue(text.contains("avg 5.0s"), text);
        assertTrue(text.contains("journal line could not be parsed"), text);
    }

    @Test
    void aLatencylessEntryFallsBackToTheSendAckGapAndNegativeGapsAreUnknown() throws Exception {
        journal("2026-11", "{\"messageId\":\"legacy\",\"senderSessionId\":\"agent-a\","
                + "\"targetSessionId\":\"agent-b\",\"sentAt\":\"2026-11-11T23:00:00Z\","
                + "\"ackedAt\":\"2026-11-11T23:00:10Z\"}");
        journal("2026-11", "{\"messageId\":\"clockstep\",\"senderSessionId\":\"agent-a\","
                + "\"targetSessionId\":\"agent-b\",\"sentAt\":\"2026-11-11T23:10:00Z\","
                + "\"ackedAt\":\"2026-11-11T23:00:00Z\",\"latencyMs\":-1}");

        InsightReport report = ask(coordination, "messages");
        String text = report.getText();
        assertTrue(text.contains("1 acked message"), text);
        assertTrue(text.contains("avg 10.0s"), text);
    }

    @Test
    void anAbsentMailboxOrJournalDisclosesItself() throws Exception {
        InsightReport report = ask(coordination, "messages");
        String text = report.getText();
        assertTrue(text.contains("no project mailbox"), text);
        assertTrue(text.contains("no ack journal"), text);
        assertTrue(text.contains("0 pending messages"), text);
    }

    @Test
    void thePanelRowShowsProjectAndSessionPending() throws Exception {
        pending("panel-session", "agent-a", "panel-session", SENT, "yours");
        pending("other-session", "agent-b", "other-session", SENT, "theirs");
        var source = new MessageInsights(coordination, InsightsConfig.defaults());
        var query = InsightsQuery.session("panel-session", NOW, ZoneOffset.UTC);
        String line = source.panelLine(query).text();
        assertEquals("Messages: 2 pending · 1 yours", line, "no plural 's' on pending or yours");
    }

    private void pending(String inbox, String sender, String target, Instant sentAt,
                         String message) throws IOException {
        Path file = coordination.resolve("messages").resolve(inbox)
                .resolve("message-" + inbox + "-" + message.hashCode() + ".message.json");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "{\"schemaVersion\":1,\"messageId\":\"" + inbox + "-" + message + "\","
                + "\"senderSessionId\":\"" + sender + "\",\"targetSessionId\":\"" + target + "\","
                + "\"kind\":\"request\",\"message\":\"" + message + "\","
                + "\"sentAt\":\"" + sentAt + "\",\"expiresAt\":\"2026-11-13T00:00:00Z\"}",
                StandardCharsets.UTF_8);
    }

    private void journal(String month, String line) throws IOException {
        Path file = coordination.resolve("message-acks").resolve(month + ".jsonl");
        Files.createDirectories(file.getParent());
        Files.writeString(file, line + "\n", StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
    }
}
