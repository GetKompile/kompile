package ai.kompile.chat.history.service;

import ai.kompile.chat.history.config.ChatHistoryProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class CliTranscriptRetentionServiceTest {

    @TempDir Path temp;

    private Path createAgedTranscript(Path conversations, String id, int ageDays) throws Exception {
        Path txt = conversations.resolve(id + ".txt");
        Files.writeString(txt, "old conversation\n");
        Files.setLastModifiedTime(txt, FileTime.from(Instant.now().minus(Duration.ofDays(ageDays))));
        return txt;
    }

    @Test
    void scheduledCleanupSkipsWhenDisabledInProperties() throws Exception {
        Path conversations = Files.createDirectories(temp.resolve("conversations"));
        Path aged = createAgedTranscript(conversations, "aged-disabled", 120);

        ChatHistoryProperties props = new ChatHistoryProperties(temp.toString());
        props.setCliConversationsPath(conversations.toString());
        props.setCleanupEnabled(false);
        props.setCleanupMaxAgeDays(30);

        CliTranscriptRetentionService service = new CliTranscriptRetentionService(props);
        service.scheduledCleanup();

        assertTrue(Files.exists(aged), "scheduledCleanup must not retire transcripts when cleanupEnabled=false");
        assertFalse(Files.exists(conversations.resolve(".maintenance.lock")),
                "disabled scheduledCleanup must not even touch maintenance locks");
    }

    @Test
    void scheduledCleanupSkipsWhenAllRetentionCapsAreZero() throws Exception {
        Path conversations = Files.createDirectories(temp.resolve("conversations-nocaps"));
        Path aged = createAgedTranscript(conversations, "aged-nocaps", 400);

        ChatHistoryProperties props = new ChatHistoryProperties(temp.toString());
        props.setCliConversationsPath(conversations.toString());
        props.setCleanupEnabled(true);
        props.setCleanupMaxAgeDays(0);
        props.setCleanupMaxTotalMb(0);
        props.setCleanupMaxPerSource(0);

        CliTranscriptRetentionService service = new CliTranscriptRetentionService(props);
        service.scheduledCleanup();

        assertTrue(Files.exists(aged));
        assertFalse(Files.exists(conversations.resolve(".maintenance.lock")),
                "no-op scheduledCleanup must not touch maintenance locks");
    }

    @Test
    void scheduledCleanupRetiresAgedSessionWhenEnabled() throws Exception {
        Path conversations = Files.createDirectories(temp.resolve("conversations-enabled"));
        Path aged = createAgedTranscript(conversations, "aged-enabled", 120);

        ChatHistoryProperties props = new ChatHistoryProperties(temp.toString());
        props.setCliConversationsPath(conversations.toString());
        props.setCleanupEnabled(true);
        props.setCleanupMaxAgeDays(30);
        props.setCleanupMaxTotalMb(0);
        props.setCleanupMaxPerSource(0);

        CliTranscriptRetentionService service = new CliTranscriptRetentionService(props);
        service.scheduledCleanup();

        assertFalse(Files.exists(aged), "enabled scheduledCleanup should retire aged transcript");
        assertTrue(Files.exists(conversations.resolve(".retired").resolve("aged-enabled")));
    }
}
