/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.channel.runtime;

import ai.kompile.cli.common.chat.SessionChannelInbox;
import ai.kompile.cli.common.chat.sources.ChatSessionSummary;
import ai.kompile.cli.common.chat.sources.KompileTranscriptFormat;
import ai.kompile.gateway.core.gateway.channel.ChannelAdapter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Resolves sender-scoped ("from") named harness sessions for {@code ChannelType.USER_SESSIONS}
 * connections across Discord, Slack, Telegram, WhatsApp, and Email.
 */
public final class ChannelUserSessionResolver {

    private ChannelUserSessionResolver() {}

    /**
     * Resolves the effective session user label for an inbound message.
     *
     * <p>When {@code configuredUserNames} is non-empty, each entry may be either an exact sender
     * name/handle/address ({@code alice}) or an alias mapping ({@code alice@example.com=alice}).
     * Matching is case-insensitive (ignoring a leading {@code @}). If the sender does not match
     * any configured entry, returns {@code null} so the caller can fall back to standard routing.</p>
     *
     * <p>When {@code configuredUserNames} is empty, returns the sender's display name / username
     * (falling back to {@code userId}), or {@code null} if no sender identity is available.</p>
     */
    public static String resolveUserLabel(
            ChannelAdapter.IncomingMessage message,
            Collection<String> configuredUserNames) {
        if (message == null) {
            return null;
        }
        return resolveUserLabel(
                message.userName(),
                message.userId(),
                message.metadata(),
                configuredUserNames);
    }

    public static String resolveUserLabel(
            String userName,
            String userId,
            Map<String, Object> metadata,
            Collection<String> configuredUserNames) {
        String cleanUserId = clean(userId);
        String cleanUserName = cleanRealUserName(userName, cleanUserId);
        String metaFrom = cleanMeta(metadata, "from");
        String metaReplyTo = cleanMeta(metadata, "reply_to");
        String metaPhone = cleanMeta(metadata, "phone_number");
        String metaSlackName = cleanMeta(metadata, "slack_user_name");
        String metaSlackRealName = cleanMeta(metadata, "slack_real_name");

        Set<String> matchCandidates = new LinkedHashSet<>();
        addMatchCandidate(matchCandidates, cleanUserName);
        addMatchCandidate(matchCandidates, metaSlackName);
        addMatchCandidate(matchCandidates, metaSlackRealName);
        addMatchCandidate(matchCandidates, metaFrom);
        addMatchCandidate(matchCandidates, metaReplyTo);
        addMatchCandidate(matchCandidates, metaPhone);
        addMatchCandidate(matchCandidates, cleanUserId);

        if (configuredUserNames != null && !configuredUserNames.isEmpty()) {
            for (String rawEntry : configuredUserNames) {
                String entry = clean(rawEntry);
                if (entry == null) continue;
                String matchKey;
                String sessionLabel;
                int eq = entry.indexOf('=');
                if (eq > 0 && eq < entry.length() - 1) {
                    matchKey = clean(entry.substring(0, eq));
                    sessionLabel = clean(entry.substring(eq + 1));
                } else {
                    matchKey = entry;
                    sessionLabel = stripLeadingAt(entry);
                }
                if (matchKey == null || sessionLabel == null) continue;
                String normalizedKey = normalizeMatchToken(matchKey);
                if (matchCandidates.contains(normalizedKey)) {
                    return sessionLabel;
                }
            }
            return null;
        }

        if (cleanUserName != null) return cleanUserName;
        if (metaSlackName != null) return metaSlackName;
        if (metaSlackRealName != null) return metaSlackRealName;
        if (metaFrom != null) return metaFrom;
        if (metaReplyTo != null) return metaReplyTo;
        return cleanUserId;
    }

    /** Stable, user-scoped serialization key across channels/threads on one connection. */
    public static String buildUserSessionKey(String connectionName, String userLabel) {
        String conn = connectionName == null ? "channel" : connectionName.trim().toLowerCase(Locale.ROOT);
        String user = userLabel == null ? "user" : userLabel.trim().toLowerCase(Locale.ROOT);
        return conn + ":user:" + user;
    }

    /** Human-readable title written for auto-created per-user harness sessions. */
    public static String formatSessionTitle(String connectionName, String userLabel) {
        String label = clean(userLabel);
        String conn = clean(connectionName);
        if (label == null) return conn == null ? "Channel User" : conn;
        if (conn == null) return label;
        return label + " (" + conn + ")";
    }

    /**
     * Deterministic, path-safe session ID for a named user on a connection.
     *
     * <p>Produces a readable ID such as {@code channel-discord-alice} when names are already
     * slug-safe, appending a short deterministic hash suffix only when normalization changes
     * characters so distinct user names never collide.</p>
     */
    public static String toUserSessionId(String connectionName, String userLabel, int epoch) {
        String rawConn = connectionName == null ? "channel" : connectionName.trim().toLowerCase(Locale.ROOT);
        String rawUser = userLabel == null ? "user" : userLabel.trim().toLowerCase(Locale.ROOT);
        String connSlug = slug(rawConn, 24);
        String userSlug = slug(rawUser, 32);
        boolean lossy = !connSlug.equals(rawConn) || !userSlug.equals(rawUser)
                || connSlug.isEmpty() || userSlug.isEmpty();
        StringBuilder id = new StringBuilder("channel-");
        id.append(connSlug.isEmpty() ? "conn" : connSlug);
        id.append('-');
        id.append(userSlug.isEmpty() ? "user" : userSlug);
        if (lossy) {
            id.append('-').append(shortHash(rawConn + "\0" + rawUser));
        }
        if (epoch > 0) {
            id.append("-e").append(epoch);
        }
        return id.toString();
    }

    /**
     * Resolves an existing live or saved Kompile harness session for the named user, or returns
     * the deterministic session ID to create on the first turn.
     */
    public static String resolveOrCreateSessionId(
            Path conversationsDir,
            String connectionName,
            String userLabel,
            int epoch,
            List<ChatSessionSummary> existingSessions,
            Collection<String> liveSessionIds) {
        String deterministicId = toUserSessionId(connectionName, userLabel, epoch);
        if (epoch > 0) {
            return deterministicId;
        }
        Set<String> liveSet = liveSessionIds == null ? Set.of() : Set.copyOf(liveSessionIds);
        if (liveSet.contains(deterministicId) || transcriptExists(conversationsDir, deterministicId)) {
            return deterministicId;
        }
        String expectedTitle = formatSessionTitle(connectionName, userLabel);
        String expectedTitleLower = expectedTitle.toLowerCase(Locale.ROOT);
        String userLabelLower = userLabel == null ? "" : userLabel.trim().toLowerCase(Locale.ROOT);
        if (existingSessions != null && !existingSessions.isEmpty()) {
            // Prefer an already-live session matching the user's name/title first.
            for (ChatSessionSummary summary : existingSessions) {
                if (summary != null && liveSet.contains(summary.sessionId())
                        && SessionChannelInbox.isSafeSessionId(summary.sessionId())
                        && titleMatches(summary.title(), expectedTitleLower, userLabelLower)) {
                    return summary.sessionId();
                }
            }
            // Otherwise reuse the most recently modified saved session matching the user's name/title.
            ChatSessionSummary bestSaved = null;
            for (ChatSessionSummary summary : existingSessions) {
                if (summary == null || !SessionChannelInbox.isSafeSessionId(summary.sessionId())) {
                    continue;
                }
                if (titleMatches(summary.title(), expectedTitleLower, userLabelLower)) {
                    if (bestSaved == null || summary.lastModifiedMillis() > bestSaved.lastModifiedMillis()) {
                        bestSaved = summary;
                    }
                }
            }
            if (bestSaved != null) {
                return bestSaved.sessionId();
            }
        }
        return deterministicId;
    }

    /**
     * Writes a {@code .title} sidecar for a user-scoped session if none exists yet, so the
     * session appears with the user's name in Web Harness and {@code /sessions}.
     */
    public static void ensureSessionTitle(Path conversationsDir, String sessionId, String title) {
        if (conversationsDir == null || !SessionChannelInbox.isSafeSessionId(sessionId)) {
            return;
        }
        String cleanTitle = clean(title);
        if (cleanTitle == null) {
            return;
        }
        Path transcriptFile = conversationsDir.resolve(sessionId + ".txt");
        Path titleFile = transcriptFile.resolveSibling(transcriptFile.getFileName() + ".title");
        if (Files.isRegularFile(titleFile)) {
            return;
        }
        try {
            KompileTranscriptFormat.writeTitleOverride(transcriptFile, cleanTitle);
        } catch (IOException | IllegalArgumentException ignored) {
            // Best effort; session execution still proceeds without title sidecar.
        }
    }

    public static boolean transcriptExists(Path conversationsDir, String sessionId) {
        return conversationsDir != null
                && SessionChannelInbox.isSafeSessionId(sessionId)
                && Files.isRegularFile(conversationsDir.resolve(sessionId + ".txt"));
    }

    private static boolean titleMatches(String title, String expectedTitleLower, String userLabelLower) {
        if (title == null || title.isBlank()) {
            return false;
        }
        String normalized = title.trim().toLowerCase(Locale.ROOT);
        return normalized.equals(expectedTitleLower)
                || (!userLabelLower.isEmpty() && normalized.equals(userLabelLower));
    }

    private static String cleanRealUserName(String userName, String userId) {
        String cleaned = clean(userName);
        if (cleaned == null) {
            return null;
        }
        // Treat synthetic "User<userId>" placeholder as absent so real identity fields win.
        if (userId != null && cleaned.equals("User" + userId)) {
            return null;
        }
        return cleaned;
    }

    private static String cleanMeta(Map<String, Object> metadata, String key) {
        if (metadata == null) return null;
        Object val = metadata.get(key);
        return val == null ? null : clean(String.valueOf(val));
    }

    private static void addMatchCandidate(Set<String> target, String raw) {
        String cleaned = clean(raw);
        if (cleaned == null) return;
        target.add(normalizeMatchToken(cleaned));
    }

    private static String normalizeMatchToken(String raw) {
        return stripLeadingAt(raw.trim().toLowerCase(Locale.ROOT));
    }

    private static String stripLeadingAt(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        if (trimmed.startsWith("@") && trimmed.length() > 1) {
            return trimmed.substring(1).trim();
        }
        return trimmed;
    }

    private static String slug(String value, int maxLen) {
        if (value == null || value.isBlank()) return "";
        StringBuilder sb = new StringBuilder();
        boolean lastDash = false;
        for (int i = 0; i < value.length() && sb.length() < maxLen; i++) {
            char c = value.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-';
            if (ok) {
                sb.append(c);
                lastDash = (c == '-');
            } else if (!lastDash && sb.length() > 0) {
                sb.append('-');
                lastDash = true;
            }
        }
        int end = sb.length();
        while (end > 0 && sb.charAt(end - 1) == '-') {
            end--;
        }
        int start = 0;
        while (start < end && sb.charAt(start) == '-') {
            start++;
        }
        return sb.substring(start, end);
    }

    private static String shortHash(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 3);
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode());
        }
    }

    private static String clean(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
