/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.usage;

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * The account a Claude Code session runs on, read from the session's own log: Claude Code writes
 * a {@code {"type":"session-owner","accountUuid":…,"organizationUuid":…}} line on every resumed
 * turn, but it keeps naming the login the session was created on; the organization a turn really
 * ran on is its {@code credential_org} attachment. So owner lines decide the organization only until
 * the first {@code credential_org}, and pair organizations with accounts; an organization this log
 * never pairs is looked up in the other logs ({@link ClaudeOrgs}). That is the request side's account,
 * whichever credential Kompile handed the process; it is matched with readings by
 * {@link UsageAccounts#claude}. Only bytes appended since the last call are read.
 */
public final class ClaudeSessionOwner {
    static final long HEAD_BYTES = 1024 * 1024;
    static final long MAX_SCAN_BYTES = 8L * 1024 * 1024;
    private static final long LOCATE_RETRY_NANOS = 5_000_000_000L;
    private static final byte[] OWNER = "\"session-owner\"".getBytes(StandardCharsets.UTF_8);
    private static final byte[] ORG_CHANGE = "\"credential_org\"".getBytes(StandardCharsets.UTF_8);

    private final Path configDir;
    private String sessionId;
    private Path file;
    private long offset;
    private long lastLocateNanos;
    private String organization;
    private String account;
    /** Whether the log reported the organization a turn ran on; owner lines then no longer decide it. */
    private boolean credentialSeen;
    /** Organization to account as this log's owner lines pair them; "" when one organization names several. */
    private final Map<String, String> pairs = new HashMap<>();
    /** When the last {@code credential_org} reported the current organization; null when an owner line set it. */
    private Instant confirmedAt;

    public ClaudeSessionOwner(Path configDir) {
        this.configDir = configDir;
    }

    /** Claude Code's config directory as a child launched from this process sees it. */
    public static Path defaultConfigDir() {
        String configured = System.getenv("CLAUDE_CONFIG_DIR");
        return configured != null && !configured.isBlank() ? Path.of(configured)
                : Path.of(System.getProperty("user.home"), ".claude");
    }

    /** The session's account key, or null while its log names none. Never throws. */
    public synchronized String account(String session) {
        if (session == null || session.isBlank() || !session.matches("[A-Za-z0-9-]{1,128}")) return null;
        if (!Objects.equals(session, sessionId)) {
            sessionId = session;
            file = null;
            offset = 0;
            lastLocateNanos = 0;
            organization = null;
            account = null;
            credentialSeen = false;
            pairs.clear();
            confirmedAt = null;
        }
        if (file == null) {
            long now = System.nanoTime();
            if (lastLocateNanos != 0 && now - lastLocateNanos < LOCATE_RETRY_NANOS) return account;
            lastLocateNanos = now;
            file = locate(session);
            if (file == null) return account;
        }
        try {
            scan();
        } catch (IOException | RuntimeException unreadable) {
            // A log that cannot be read leaves the account as last known.
        }
        return account;
    }

    /**
     * The account as of the last {@link #account} call, only when a turn at or after {@code since}
     * reported its organization ({@code credential_org}): the credential the process runs on now,
     * not a login named before it started (owner lines name the session's creation login).
     */
    public synchronized String confirmedSince(Instant since) {
        return account != null && confirmedAt != null && since != null && !confirmedAt.isBefore(since) ? account : null;
    }

    private Path locate(String session) {
        Path projects = configDir.resolve("projects");
        if (!Files.isDirectory(projects)) return null;
        try (DirectoryStream<Path> dirs = Files.newDirectoryStream(projects, Files::isDirectory)) {
            for (Path dir : dirs) {
                Path candidate = dir.resolve(session + ".jsonl");
                if (Files.isRegularFile(candidate)) return candidate;
            }
        } catch (IOException unreadable) {
            return null;
        }
        return null;
    }

    private void scan() throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
            long size = channel.size();
            if (size < offset) offset = 0;
            if (size - offset > MAX_SCAN_BYTES) {
                // A long resumed session: the owner line is stamped at its start; later bytes are re-read from the end.
                if (offset == 0) readLines(channel, 0, Math.min(HEAD_BYTES, size), true);
                offset = Math.max(offset, size - MAX_SCAN_BYTES);
            }
            offset += readLines(channel, offset, size - offset, false);
        }
    }

    /** Parses the complete lines in the range; returns the bytes consumed (up to the last newline). */
    private long readLines(FileChannel channel, long from, long length, boolean head) throws IOException {
        if (length <= 0) return 0;
        ByteBuffer buffer = ByteBuffer.allocate((int) length);
        channel.read(buffer, from);
        byte[] bytes = buffer.array();
        int limit = buffer.position();
        int end = limit - 1;
        while (end >= 0 && bytes[end] != '\n') end--;
        if (end < 0) return 0;
        int start = 0;
        for (int i = 0; i <= end; i++) {
            if (bytes[i] != '\n') continue;
            if (contains(bytes, start, i, OWNER) || contains(bytes, start, i, ORG_CHANGE)) {
                apply(new String(bytes, start, i - start, StandardCharsets.UTF_8));
            }
            start = i + 1;
        }
        return head ? 0 : end + 1;
    }

    private void apply(String line) {
        try {
            JsonNode node = JsonUtils.standardMapper().readTree(line);
            if ("session-owner".equals(node.path("type").asText())) {
                String org = node.path("organizationUuid").asText("");
                String acct = UsageAccounts.claude(org, node.path("accountUuid").asText(""));
                if (acct == null) return;
                String key = ClaudeOrgs.normalize(org);
                pairs.merge(key, acct, (kept, seen) -> kept.equals(seen) ? kept : "");
                if (configDir != null) ClaudeOrgs.learn(configDir, key, acct);
                // Repeated on every resumed turn, but naming the login the session was created on.
                if (!credentialSeen) {
                    organization = key;
                    confirmedAt = null;
                }
                account = accountOf(organization);
                return;
            }
            JsonNode attachment = node.path("attachment");
            String used = attachment.path("organizationUuid").asText("");
            if ("credential_org".equals(attachment.path("type").asText()) && !used.isBlank()) {
                // The organization this turn actually ran on.
                credentialSeen = true;
                String key = ClaudeOrgs.normalize(used);
                if (!key.equals(organization)) {
                    organization = key;
                    account = accountOf(key);
                }
                confirmedAt = ClaudeOrgs.timestamp(line);
            }
        } catch (Exception malformed) {
            // Not a record this tracker reads.
        }
    }

    /** The account {@code org} belongs to: as this log pairs it, else as any other log does; null when unknown. */
    private String accountOf(String org) {
        if (org == null) return null;
        String own = pairs.get(org);
        if (own != null) return own.isEmpty() ? null : own;
        return configDir == null ? null : ClaudeOrgs.accountOf(configDir, org);
    }

    private static boolean contains(byte[] bytes, int from, int to, byte[] needle) {
        outer:
        for (int i = from; i <= to - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (bytes[i + j] != needle[j]) continue outer;
            }
            return true;
        }
        return false;
    }
}
