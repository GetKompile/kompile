/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.gateway.core.gateway.channel;

import ai.kompile.cli.common.chat.SessionChannelInbox;
import jakarta.mail.Flags;
import jakarta.mail.Folder;
import jakarta.mail.Message;
import jakarta.mail.Session;
import jakarta.mail.Store;
import jakarta.mail.UIDFolder;
import jakarta.mail.URLName;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class DefaultEmailClientFetchTest {

    @Test
    void staleUidNextAndFreshSeenSelfMailStillDeliveredAfterInitialSync() throws Exception {
        Session mailSession = Session.getInstance(new Properties());
        StaleUidNextFolder folder = new StaleUidNextFolder(mailSession, 100L);
        folder.add(99L, mime(mailSession, "<old@gmail.com>", "me@gmail.com", "Old read mail", "old", true, false,
                new Date(System.currentTimeMillis() - 600_000L)));

        DefaultEmailClient client = new DefaultEmailClient();
        client.configureForTest(new EmailClient.EmailConfig(
                "imap.gmail.com", 993, "me@gmail.com", "app-pass", "imaps",
                true, true, "smtp.gmail.com", 587, "me@gmail.com", "Me",
                10, "mx.google.com", "INBOX"), System.currentTimeMillis());
        // Initial fetch sees uidNext=100, sets highWater=99, skips old SEEN mail.
        List<EmailClient.EmailMessage> first = client.fetchUnreadFromFolder(folder);
        assertTrue(first.isEmpty());
        assertEquals(1, folder.getMessageCountCalls.get(), "Must sync message count on initial fetch");

        // Now TWO brand-new messages arrive AFTER startup while folder.getUIDNext() stays STALE at 100!
        // 1) A fresh self-sent email that Gmail pre-flagged as \Seen
        folder.add(100L, mime(mailSession, "<self-new@gmail.com>", "me@gmail.com", "Self ping", "wake up", true, false,
                new Date()));
        // 2) Our own outbound reply (X-Kompile-Channel-Reply: 1) which MUST be skipped to avoid loops
        folder.add(101L, mime(mailSession, "<bot-reply@gmail.com>", "me@gmail.com", "Re: Self ping", "bot reply", false, true,
                new Date()));

        List<EmailClient.EmailMessage> second = client.fetchUnreadFromFolder(folder);
        assertEquals(2, folder.getMessageCountCalls.get(), "Must sync message count on every fetch");
        assertEquals(1, second.size(), "Fresh self-sent mail must be delivered even with stale UIDNEXT and SEEN flag");
        assertEquals("Self ping", second.get(0).subject());
        assertEquals("wake up", second.get(0).bodyText());
        assertTrue(second.get(0).authenticatedSender(), "Internal self-sent Gmail mail must authenticate");

        // Third fetch with no newer UIDs must NOT re-deliver UID 100/101 even though RFC 3501 returns last msg.
        List<EmailClient.EmailMessage> third = client.fetchUnreadFromFolder(folder);
        assertTrue(third.isEmpty(), "Already-processed UIDs must never be re-delivered");
    }

    @Test
    void sessionChannelInboxWatchRequestsWakesImmediatelyWithoutPolling(@TempDir Path tempDir) throws Exception {
        String sessionId = "live-watch-session";
        SessionChannelInbox.registerListener(tempDir, sessionId);
        CountDownLatch woke = new CountDownLatch(1);
        AtomicReference<String> receivedPrompt = new AtomicReference<>();

        try (AutoCloseable watcher = SessionChannelInbox.watchRequests(tempDir, sessionId, () -> {
            for (SessionChannelInbox.Request req : SessionChannelInbox.claimPendingRequests(tempDir, sessionId)) {
                receivedPrompt.set(req.prompt());
                try {
                    SessionChannelInbox.writeResponse(tempDir, sessionId, req.requestId(), true, "awake: " + req.prompt(), null);
                } catch (Exception ignored) {
                }
                woke.countDown();
            }
        })) {
            long startNs = System.nanoTime();
            SessionChannelInbox.Response response = SessionChannelInbox.submitAndAwait(
                    tempDir, sessionId, "email:me", "hello via push", Duration.ofSeconds(5));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);

            assertTrue(woke.await(2, TimeUnit.SECONDS), "WatchService must wake listener immediately");
            assertNotNull(response);
            assertTrue(response.success());
            assertEquals("awake: hello via push", response.output());
            assertEquals("hello via push", receivedPrompt.get());
            assertTrue(elapsedMs < 2000L, "Event-driven wake-up should complete well under 2s, took " + elapsedMs + "ms");
        } finally {
            SessionChannelInbox.unregisterListener(tempDir, sessionId);
        }
    }

    private static MimeMessage mime(
            Session session,
            String messageId,
            String from,
            String subject,
            String body,
            boolean seen,
            boolean kompileReply,
            Date sentDate) throws Exception {
        MimeMessage msg = new MimeMessage(session);
        msg.setFrom(new InternetAddress(from));
        msg.setRecipients(Message.RecipientType.TO, InternetAddress.parse(from));
        msg.setSubject(subject, "UTF-8");
        msg.setText(body, "UTF-8");
        msg.setSentDate(sentDate);
        msg.saveChanges();
        msg.setHeader("Message-ID", messageId);
        if (kompileReply) {
            msg.setHeader("X-Kompile-Channel-Reply", "1");
        }
        if (seen) {
            msg.setFlag(Flags.Flag.SEEN, true);
        }
        return msg;
    }

    /**
     * Simulates Angus Mail's IMAPFolder where {@code getUIDNext()} remains cached at the open() value
     * and {@code getMessagesByUID(start, LASTUID)} follows RFC 3501 (returning the highest message
     * even when {@code start > highestUid}).
     */
    private static final class StaleUidNextFolder extends Folder implements UIDFolder {
        private final long staleUidNext;
        private final Map<Long, Message> byUid = new LinkedHashMap<>();
        final AtomicInteger getMessageCountCalls = new AtomicInteger();

        StaleUidNextFolder(Session session, long staleUidNext) {
            super(new Store(session, new URLName("imaps://localhost")) {
                @Override public Folder getDefaultFolder() { return null; }
                @Override public Folder getFolder(String name) { return null; }
                @Override public Folder getFolder(URLName url) { return null; }
            });
            this.staleUidNext = staleUidNext;
        }

        void add(long uid, Message msg) {
            byUid.put(uid, msg);
        }

        @Override public long getUIDNext() { return staleUidNext; }
        @Override public long getUIDValidity() { return 1L; }
        @Override public long getUID(Message message) {
            return byUid.entrySet().stream()
                    .filter(e -> e.getValue() == message)
                    .map(Map.Entry::getKey)
                    .findFirst().orElse(-1L);
        }
        @Override public Message getMessageByUID(long uid) { return byUid.get(uid); }
        @Override public Message[] getMessagesByUID(long start, long end) {
            List<Message> result = new ArrayList<>();
            long maxUid = -1L;
            Message maxMsg = null;
            for (Map.Entry<Long, Message> e : byUid.entrySet()) {
                long uid = e.getKey();
                if (uid > maxUid) {
                    maxUid = uid;
                    maxMsg = e.getValue();
                }
                if (uid >= start && (end == LASTUID || uid <= end)) {
                    result.add(e.getValue());
                }
            }
            // RFC 3501 behavior: UID FETCH start:* returns highest message when start > highestUid
            if (result.isEmpty() && end == LASTUID && maxMsg != null) {
                result.add(maxMsg);
            }
            return result.toArray(Message[]::new);
        }
        @Override public Message[] getMessagesByUID(long[] uids) { return new Message[0]; }
        @Override public int getMessageCount() {
            getMessageCountCalls.incrementAndGet();
            return byUid.size();
        }
        @Override public boolean isOpen() { return true; }
        @Override public String getName() { return "INBOX"; }
        @Override public String getFullName() { return "INBOX"; }
        @Override public Folder getParent() { return null; }
        @Override public boolean exists() { return true; }
        @Override public Folder[] list(String pattern) { return new Folder[0]; }
        @Override public char getSeparator() { return '/'; }
        @Override public int getType() { return HOLDS_MESSAGES; }
        @Override public boolean create(int type) { return false; }
        @Override public boolean hasNewMessages() { return false; }
        @Override public Folder getFolder(String name) { return null; }
        @Override public boolean delete(boolean recurse) { return false; }
        @Override public boolean renameTo(Folder f) { return false; }
        @Override public void open(int mode) {}
        @Override public void close(boolean expunge) {}
        @Override public Flags getPermanentFlags() { return new Flags(); }
        @Override public Message getMessage(int msgnum) { return null; }
        @Override public void appendMessages(Message[] msgs) {}
        @Override public Message[] expunge() { return new Message[0]; }
    }
}
