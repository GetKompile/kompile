/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.gateway.core.gateway.channel;

import lombok.extern.slf4j.Slf4j;

import jakarta.mail.*;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import jakarta.mail.search.FlagTerm;
import org.eclipse.angus.mail.imap.IMAPFolder;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

@Slf4j
public class DefaultEmailClient implements EmailClient {

    private static final String KOMPILE_REPLY_HEADER = "X-Kompile-Channel-Reply";
    private static final int INITIAL_RECENT_WINDOW = 10;
    private static final long INITIAL_LOOKBACK_MS = 5L * 60_000L;
    private static final long FRESH_SEEN_GRACE_MS = 60_000L;
    private static final long IDLE_KEEPALIVE_SECONDS = 480L;
    private static final int MAX_TRACKED_UIDS = 500;

    private EmailConfig config;
    private Store store;
    private Session session;
    private Folder inbox;
    private Thread listenerThread;
    private ScheduledExecutorService keepaliveExecutor;
    private final List<EmailMessageHandler> handlers = new CopyOnWriteArrayList<>();
    private volatile boolean running = false;
    private volatile boolean idleUnsupported = false;
    private volatile long lastSeenUid = -1L;
    private volatile long startedAtMs = 0L;
    private final Map<String, Long> messageIdToUid = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
                    return size() > MAX_TRACKED_UIDS;
                }
            });

    @Override
    public void start(EmailConfig config) {
        this.config = config;

        Properties props = new Properties();
        String storeProtocol = config.protocol();
        props.put("mail.store.protocol", config.protocol());
        props.put("mail." + storeProtocol + ".host", config.host());
        props.put("mail." + storeProtocol + ".port", String.valueOf(config.port()));
        props.put("mail." + storeProtocol + ".ssl.enable", "true");
        props.put("mail." + storeProtocol + ".ssl.checkserveridentity", "true");
        props.put("mail." + storeProtocol + ".connectiontimeout", "30000");
        props.put("mail." + storeProtocol + ".timeout", "600000");
        props.put("mail." + storeProtocol + ".writetimeout", "30000");

        props.put("mail.smtp.host", config.smtpHost());
        props.put("mail.smtp.port", String.valueOf(config.smtpPort()));
        props.put("mail.smtp.auth", "true");
        props.put("mail.smtp.ssl.checkserveridentity", "true");
        props.put("mail.smtp.connectiontimeout", "30000");
        props.put("mail.smtp.timeout", "30000");
        props.put("mail.smtp.writetimeout", "30000");
        if (config.smtpPort() == 465) {
            props.put("mail.smtp.ssl.enable", "true");
        } else {
            props.put("mail.smtp.starttls.enable", "true");
            props.put("mail.smtp.starttls.required", "true");
        }

        this.session = Session.getInstance(props, new Authenticator() {
            @Override
            protected PasswordAuthentication getPasswordAuthentication() {
                return new PasswordAuthentication(config.username(), config.password());
            }
        });

        try {
            this.startedAtMs = System.currentTimeMillis();
            this.lastSeenUid = -1L;
            this.idleUnsupported = false;
            connectStore();
            this.running = true;
            this.keepaliveExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "email-idle-keepalive");
                t.setDaemon(true);
                return t;
            });
            startListening();

            log.info("Email client started for {} (folder={}, push={})",
                    config.username(), config.effectiveImapFolder(), inbox instanceof IMAPFolder);
            notifyReady();

        } catch (Exception e) {
            log.error("Failed to start email client", e);
            notifyError(e);
        }
    }

    @Override
    public void stop() {
        this.running = false;

        if (keepaliveExecutor != null) {
            keepaliveExecutor.shutdownNow();
            keepaliveExecutor = null;
        }
        closeStore();
        if (listenerThread != null) {
            listenerThread.interrupt();
        }

        log.info("Email client stopped");
    }

    private synchronized void connectStore() throws Exception {
        closeStore();
        this.store = session.getStore(config.protocol());
        this.store.connect(config.host(), config.username(), config.password());
        this.inbox = store.getFolder(config.effectiveImapFolder());
        this.inbox.open(Folder.READ_WRITE);
    }

    private synchronized void closeStore() {
        try {
            if (inbox != null && inbox.isOpen()) inbox.close(false);
            if (store != null && store.isConnected()) store.close();
        } catch (Exception e) {
            log.debug("Error closing email store", e);
        } finally {
            inbox = null;
            store = null;
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public List<EmailMessage> fetchUnread() {
        if (inbox == null || !inbox.isOpen()) {
            throw new IllegalStateException("Email inbox is disconnected");
        }
        return fetchUnreadFromFolder(inbox);
    }

    void configureForTest(EmailConfig config, long startedAtMs) {
        this.config = config;
        this.startedAtMs = startedAtMs;
        this.lastSeenUid = -1L;
    }

    /**
     * Fetches new emails from {@code targetFolder}. Syncs folder state via {@code getMessageCount()}
     * first so stale cached {@code UIDNEXT} values never hide newly arrived mail.
     */
    List<EmailMessage> fetchUnreadFromFolder(Folder targetFolder) {
        List<EmailMessage> messages = new ArrayList<>();

        try {
            // Force IMAP NOOP / EXISTS sync so server-side arrivals are visible immediately.
            targetFolder.getMessageCount();

            if (targetFolder instanceof UIDFolder uidFolder) {
                boolean initialPoll = (lastSeenUid < 0L);
                long uidNext = uidFolder.getUIDNext();
                long startUid = initialPoll
                        ? Math.max(1L, uidNext > 1L ? uidNext - INITIAL_RECENT_WINDOW : 1L)
                        : lastSeenUid + 1L;
                long highWater = initialPoll ? Math.max(0L, uidNext - 1L) : lastSeenUid;

                // On subsequent fetches do NOT gate on cached uidNext — Angus Mail caches UIDNEXT
                // from open(), so relying on startUid < uidNext silently drops all post-startup mail.
                boolean shouldFetch = !initialPoll || uidNext <= 0L || startUid < uidNext;
                if (shouldFetch) {
                    Message[] batch = uidFolder.getMessagesByUID(startUid, UIDFolder.LASTUID);
                    long initialCutoffMs = startedAtMs > 0L ? (startedAtMs - INITIAL_LOOKBACK_MS) : 0L;
                    long liveSeenCutoffMs = startedAtMs > 0L ? (startedAtMs - FRESH_SEEN_GRACE_MS) : 0L;
                    for (Message msg : batch) {
                        if (msg == null || msg.isExpunged()) continue;
                        long uid = uidFolder.getUID(msg);
                        if (!initialPoll && uid <= lastSeenUid) {
                            // RFC 3501: UID FETCH startUid:* returns the last message when startUid > highestUid.
                            continue;
                        }
                        if (uid > highWater) {
                            highWater = uid;
                        }
                        boolean seen = msg.isSet(Flags.Flag.SEEN);
                        Date received = msg.getReceivedDate() != null ? msg.getReceivedDate() : msg.getSentDate();
                        if (initialPoll) {
                            if (seen) continue;
                            if (initialCutoffMs > 0L && received != null && received.getTime() < initialCutoffMs) {
                                continue;
                            }
                        } else if (seen && liveSeenCutoffMs > 0L && received != null
                                && received.getTime() < liveSeenCutoffMs) {
                            // Ignore old already-read messages moved into the folder, while still
                            // delivering fresh self-sent emails that Gmail may pre-mark as \Seen.
                            continue;
                        }
                        EmailMessage email = convertMessage(msg, uid);
                        if (email != null) {
                            messages.add(email);
                        }
                    }
                }
                lastSeenUid = highWater;
            } else {
                Message[] unread = targetFolder.search(new FlagTerm(new Flags(Flags.Flag.SEEN), false));
                int start = Math.max(0, unread.length - INITIAL_RECENT_WINDOW);
                for (int i = start; i < unread.length; i++) {
                    EmailMessage email = convertMessage(unread[i], -1L);
                    if (email != null) {
                        messages.add(email);
                    }
                }
            }
        } catch (Exception e) {
            log.error("Error fetching unread emails", e);
            throw e instanceof RuntimeException runtime
                    ? runtime : new IllegalStateException("Could not poll email inbox", e);
        }

        return messages;
    }

    @Override
    public void markAsRead(String messageId) {
        if (inbox == null || !inbox.isOpen() || messageId == null || messageId.isBlank()) return;

        try {
            if (inbox instanceof UIDFolder uidFolder) {
                Long uid = messageIdToUid.remove(messageId);
                if (uid != null && uid > 0L) {
                    Message msg = uidFolder.getMessageByUID(uid);
                    if (msg != null && !msg.isExpunged()) {
                        msg.setFlag(Flags.Flag.SEEN, true);
                    }
                }
                return;
            }
            int total = inbox.getMessageCount();
            if (total <= 0) return;
            int from = Math.max(1, total - INITIAL_RECENT_WINDOW);
            Message[] recent = inbox.getMessages(from, total);
            for (Message msg : recent) {
                String[] messageIdHeader = msg.getHeader("Message-ID");
                if (messageIdHeader != null && messageIdHeader.length > 0
                        && messageId.equals(extractMessageId(messageIdHeader[0]))) {
                    msg.setFlag(Flags.Flag.SEEN, true);
                    break;
                }
            }
        } catch (Exception e) {
            log.error("Error marking email as read", e);
        }
    }

    @Override
    public void sendEmail(String to, String subject, String body) {
        try {
            MimeMessage message = new MimeMessage(session);
            message.setFrom(new InternetAddress(config.fromAddress(), config.fromName()));
            message.setRecipients(Message.RecipientType.TO, InternetAddress.parse(to));
            message.setSubject(subject, "UTF-8");
            applyMultipartBody(message, body, subject);
            message.setHeader(KOMPILE_REPLY_HEADER, "1");
            message.setHeader("Auto-Submitted", "auto-replied");

            Transport.send(message);
            log.info("Sent email to {}", to);
        } catch (Exception e) {
            log.error("Failed to send email to {}", to, e);
            throw new IllegalStateException("Failed to send email", e);
        }
    }

    @Override
    public void sendReply(String to, String subject, String body, String replyToMessageId) {
        try {
            String safeSubject = subject == null || subject.isBlank()
                    ? "Re: (no subject)"
                    : subject;
            String replySubject = safeSubject.regionMatches(true, 0, "Re:", 0, 3)
                    ? safeSubject : "Re: " + safeSubject;
            MimeMessage message = new MimeMessage(session);
            message.setFrom(new InternetAddress(config.fromAddress(), config.fromName()));
            message.setRecipients(Message.RecipientType.TO, InternetAddress.parse(to));
            message.setSubject(replySubject, "UTF-8");
            applyMultipartBody(message, body, replySubject);
            message.setHeader(KOMPILE_REPLY_HEADER, "1");
            message.setHeader("Auto-Submitted", "auto-replied");

            if (replyToMessageId != null && !replyToMessageId.isEmpty()) {
                message.setHeader("In-Reply-To", replyToMessageId);
                message.setHeader("References", replyToMessageId);
            }

            Transport.send(message);
            log.info("Sent email reply to {}", to);
        } catch (Exception e) {
            log.error("Failed to send email reply to {}", to, e);
            throw new IllegalStateException("Failed to send email reply", e);
        }
    }

    static void applyMultipartBody(MimeMessage message, String body, String subject) throws MessagingException {
        String plain = body == null ? "" : body;
        MimeBodyPart textPart = new MimeBodyPart();
        textPart.setText(plain, "UTF-8", "plain");
        textPart.setHeader("Content-Type", "text/plain; charset=UTF-8");

        MimeBodyPart htmlPart = new MimeBodyPart();
        htmlPart.setContent(EmailMarkdownFormatter.toHtml(plain, subject), "text/html; charset=UTF-8");
        htmlPart.setHeader("Content-Type", "text/html; charset=UTF-8");

        MimeMultipart multipart = new MimeMultipart("alternative");
        multipart.addBodyPart(textPart);
        multipart.addBodyPart(htmlPart);
        message.setContent(multipart);
    }

    @Override
    public void addMessageHandler(EmailMessageHandler handler) {
        handlers.add(handler);
    }

    @Override
    public void removeMessageHandler(EmailMessageHandler handler) {
        handlers.remove(handler);
    }

    private void startListening() {
        listenerThread = new Thread(() -> {
            boolean loggedIdleMode = false;
            while (running) {
                try {
                    List<EmailMessage> unread = fetchUnread();
                    for (EmailMessage email : unread) {
                        notifyMessage(email);
                    }
                    if (!running) {
                        break;
                    }
                    if (inbox instanceof IMAPFolder imapFolder && !idleUnsupported) {
                        if (!loggedIdleMode) {
                            log.info("Email client listening with IMAP IDLE push for {} (folder={})",
                                    config.username(), config.effectiveImapFolder());
                            loggedIdleMode = true;
                        }
                        ScheduledFuture<?> keepalive = scheduleIdleKeepalive(imapFolder);
                        try {
                            imapFolder.idle(true);
                        } catch (UnsupportedOperationException e) {
                            idleUnsupported = true;
                            log.warn("IMAP server does not support IDLE push; falling back to periodic sync");
                        } catch (MessagingException e) {
                            if (isIdleUnsupportedError(e)) {
                                idleUnsupported = true;
                                log.warn("IMAP server rejected IDLE ({}); falling back to periodic sync", e.getMessage());
                            } else {
                                throw e;
                            }
                        } finally {
                            if (keepalive != null) {
                                keepalive.cancel(false);
                            }
                        }
                    } else {
                        Thread.sleep(Math.max(1, config.pollIntervalSeconds()) * 1000L);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception e) {
                    if (!running) {
                        break;
                    }
                    log.error("Error in email listener (reconnecting)", e);
                    notifyError(e);
                    loggedIdleMode = false;
                    if (running) {
                        try {
                            connectStore();
                            notifyReady();
                        } catch (Exception reconnectFailure) {
                            notifyError(reconnectFailure);
                        }
                    }
                    try {
                        Thread.sleep(5000);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }, "email-idle-listener");
        listenerThread.setDaemon(true);
        listenerThread.start();
    }

    private ScheduledFuture<?> scheduleIdleKeepalive(IMAPFolder imapFolder) {
        ScheduledExecutorService scheduler = this.keepaliveExecutor;
        if (scheduler == null || scheduler.isShutdown()) {
            return null;
        }
        return scheduler.schedule(() -> {
            try {
                if (running && imapFolder.isOpen()) {
                    imapFolder.getMessageCount();
                }
            } catch (Exception ignored) {
                // Main listener loop will handle reconnect if the connection dropped.
            }
        }, IDLE_KEEPALIVE_SECONDS, TimeUnit.SECONDS);
    }

    private static boolean isIdleUnsupportedError(MessagingException e) {
        String msg = e.getMessage();
        if (msg == null) {
            return false;
        }
        String lower = msg.toLowerCase(Locale.ROOT);
        return lower.contains("idle not supported")
                || lower.contains("unknown command idle")
                || lower.contains("idle command not supported");
    }

    private EmailMessage convertMessage(Message msg, long uid) {
        try {
            String[] kompileLoop = msg.getHeader(KOMPILE_REPLY_HEADER);
            if (kompileLoop != null && kompileLoop.length > 0) {
                return null;
            }

            String[] messageIdHeaders = msg.getHeader("Message-ID");
            String messageId = messageIdHeaders != null && messageIdHeaders.length > 0
                    ? extractMessageId(messageIdHeaders[0])
                    : "generated-" + Integer.toUnsignedString(System.identityHashCode(msg));
            if (uid > 0L) {
                messageIdToUid.put(messageId, uid);
            }

            Address[] from = msg.getFrom();
            String fromEmail = from != null && from.length > 0 
                    ? ((InternetAddress) from[0]).getAddress() : "unknown";
            String fromName = from != null && from.length > 0 
                    ? ((InternetAddress) from[0]).getPersonal() : null;

            Address[] to = msg.getRecipients(Message.RecipientType.TO);
            String toEmail = to != null && to.length > 0 
                    ? ((InternetAddress) to[0]).getAddress() : config.fromAddress();

            String subject = msg.getSubject();
            String bodyText = extractBody(msg);

            String[] replyTo = msg.getHeader("Reply-To");
            String replyToAddr = replyTo != null && replyTo.length > 0 
                    ? replyTo[0] : fromEmail;

            String[] inReplyTo = msg.getHeader("In-Reply-To");
            String inReplyToId = inReplyTo != null && inReplyTo.length > 0 
                    ? inReplyTo[0] : null;

            String[] refs = msg.getHeader("References");
            String references = refs != null && refs.length > 0 ? refs[0] : null;

            boolean authenticated = authenticatedSender(msg, fromEmail, config.trustedAuthenticationServer())
                    || isAuthenticatedSelfSentMail(msg, fromEmail);
            if (!authenticated) {
                String[] authHeaders = msg.getHeader("Authentication-Results");
                log.info("Email from {} failed auth check (hasAuthenticationResults={}, hasReturnPath={})",
                        fromEmail,
                        authHeaders != null && authHeaders.length > 0,
                        msg.getHeader("Return-Path") != null);
            }

            return new EmailMessage(
                    messageId,
                    fromEmail,
                    fromName,
                    toEmail,
                    subject,
                    bodyText,
                    bodyText,
                    null,
                    msg.getSentDate() != null ? msg.getSentDate().getTime() : System.currentTimeMillis(),
                    replyToAddr,
                    inReplyToId,
                    references,
                    authenticated,
                    List.of()
            );
        } catch (Exception e) {
            log.error("Error converting email message", e);
            return null;
        }
    }

    /**
     * Recognizes mail sent directly by the mailbox owner to their own mailbox inside providers
     * like Gmail, where internal web/app delivery bypasses external MX DMARC headers (so there
     * is no external {@code Authentication-Results} or {@code Return-Path} header at all).
     * Any externally received message carries {@code Authentication-Results} or {@code Return-Path}
     * and must pass strict aligned DMARC in {@link #authenticatedSender}.
     */
    private boolean isAuthenticatedSelfSentMail(Message msg, String fromEmail) throws MessagingException {
        if (config == null || fromEmail == null || fromEmail.isBlank()) {
            return false;
        }
        String normalizedFrom = fromEmail.trim().toLowerCase(Locale.ROOT);
        boolean matchesSelf = (config.username() != null && normalizedFrom.equals(config.username().trim().toLowerCase(Locale.ROOT)))
                || (config.fromAddress() != null && normalizedFrom.equals(config.fromAddress().trim().toLowerCase(Locale.ROOT)));
        if (!matchesSelf) {
            return false;
        }
        String[] authResults = msg.getHeader("Authentication-Results");
        String[] returnPath = msg.getHeader("Return-Path");
        return (authResults == null || authResults.length == 0)
                && (returnPath == null || returnPath.length == 0);
    }

    /**
     * Trust inbound identity only when the receiving mail system reports aligned DMARC success.
     * A plain From header is attacker-controlled and is never enough to invoke an agent.
     */
    boolean authenticatedSender(
            Message msg, String fromEmail, String trustedAuthenticationServer)
            throws MessagingException {
        int at = fromEmail == null ? -1 : fromEmail.lastIndexOf('@');
        if (at < 0 || at == fromEmail.length() - 1) {
            return false;
        }
        String domain = fromEmail.substring(at + 1).trim().toLowerCase(Locale.ROOT);
        String[] results = msg.getHeader("Authentication-Results");
        if (results == null || results.length == 0
                || trustedAuthenticationServer == null || trustedAuthenticationServer.isBlank()) {
            return false;
        }
        String result = results[0]; // receiving MTAs prepend their own result ahead of supplied headers
        Pattern trustedServer = Pattern.compile(
                "^\\s*" + Pattern.quote(trustedAuthenticationServer.trim())
                        + "(?:\\s+[0-9]+)?\\s*;",
                Pattern.CASE_INSENSITIVE);
        if (result == null || !trustedServer.matcher(result).find()) {
            return false;
        }
        Pattern alignedFrom = Pattern.compile(
                "(?:^|\\s)header\\.from\\s*=\\s*"
                        + Pattern.quote(domain)
                        + "(?:\\s|\\)|$)",
                Pattern.CASE_INSENSITIVE);
        Pattern dmarcPass = Pattern.compile(
                "(?:^|\\s)dmarc\\s*=\\s*pass(?:\\s|$|\\()",
                Pattern.CASE_INSENSITIVE);
        // Each semicolon-delimited auth method owns its own result properties. Never combine a
        // passing DMARC method with header.from from a different (possibly failing) clause.
        for (String clause : result.split(";")) {
            if (dmarcPass.matcher(clause).find() && alignedFrom.matcher(clause).find()) {
                return true;
            }
        }
        return false;
    }

    private String extractBody(Message msg) throws Exception {
        return extractBodyFromContent(msg.getContent());
    }

    private String extractBodyFromContent(Object content) throws Exception {
        if (content instanceof String text) {
            return text;
        }
        if (content instanceof Multipart multipart) {
            String htmlFallback = null;
            for (int i = 0; i < multipart.getCount(); i++) {
                BodyPart part = multipart.getBodyPart(i);
                if (part.isMimeType("text/plain")) {
                    Object partContent = part.getContent();
                    if (partContent instanceof String text && !text.isBlank()) {
                        return text;
                    }
                } else if (part.isMimeType("multipart/*")) {
                    String nested = extractBodyFromContent(part.getContent());
                    if (!nested.isBlank()) {
                        return nested;
                    }
                } else if (htmlFallback == null && part.isMimeType("text/html")) {
                    Object partContent = part.getContent();
                    if (partContent instanceof String html && !html.isBlank()) {
                        htmlFallback = html.replaceAll("<[^>]+>", "").replaceAll("\\s+", " ").trim();
                    }
                }
            }
            if (htmlFallback != null) {
                return htmlFallback;
            }
        }
        return "";
    }

    private String extractMessageId(String header) {
        if (header == null) return "";
        return header.replace("<", "").replace(">", "").trim();
    }

    private void notifyMessage(EmailMessage message) {
        for (EmailMessageHandler handler : handlers) {
            try {
                handler.onMessage(message);
            } catch (Exception e) {
                log.error("Error in email message handler", e);
            }
        }
    }

    private void notifyReady() {
        for (EmailMessageHandler handler : handlers) {
            try {
                handler.onReady();
            } catch (Exception e) {
                log.error("Error in email ready handler", e);
            }
        }
    }

    private void notifyError(Throwable error) {
        for (EmailMessageHandler handler : handlers) {
            try {
                handler.onError(error);
            } catch (Exception e) {
                log.error("Error in email error handler", e);
            }
        }
    }
}
