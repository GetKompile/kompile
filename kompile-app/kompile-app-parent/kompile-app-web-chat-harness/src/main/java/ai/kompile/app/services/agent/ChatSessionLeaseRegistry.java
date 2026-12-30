/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.app.services.agent;

import org.springframework.stereotype.Component;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Per-chat writer/control mutex for multi-client web harness sessions.
 *
 * <p>Reading transcripts, watching live streaming output, and following timelines are always
 * allowed concurrently across any number of clients. Mutating operations (sending prompts,
 * live controls, cancelling, approving workflow gates, updating session config) are serialized
 * under a single active controller lease so a second window opening the same chat stays in
 * read-only spectator mode without interrupting work in the original window, and can click
 * {@code Transfer} to take over seamlessly while backend work continues uninterrupted.</p>
 */
@Component
public class ChatSessionLeaseRegistry {

    public static final String CLIENT_ID_HEADER = "X-Kompile-Client-Id";
    public static final String CLIENT_LABEL_HEADER = "X-Kompile-Client-Label";
    static final long DEFAULT_LEASE_TTL_MS = 30_000L;
    private static final int MAX_LEASES = 512;
    private static final int MAX_CLIENT_ID_CHARS = 128;
    private static final int MAX_CLIENT_LABEL_CHARS = 80;

    /** Read-only view of a chat's control lease from the perspective of one client. */
    public record LeaseView(
            String sessionId,
            String workingDirectory,
            boolean hasControl,
            boolean ownedByOther,
            String ownerClientId,
            String ownerLabel,
            long epoch,
            long expiresAtMs) {
        public Map<String, Object> toEventPayload() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("sessionId", sessionId);
            if (workingDirectory != null && !workingDirectory.isBlank()) {
                map.put("workingDirectory", workingDirectory);
            }
            map.put("ownerClientId", ownerClientId);
            map.put("ownerLabel", ownerLabel);
            map.put("epoch", epoch);
            map.put("expiresAtMs", expiresAtMs);
            return map;
        }
    }

    /** Listener notified whenever lease ownership is acquired, transferred, or released. */
    @FunctionalInterface
    public interface LeaseChangeListener {
        void onLeaseChanged(String workingDirectory, String sessionId, LeaseView state);
    }

    /** Thrown when a non-owning client attempts a write without transferring control first. */
    public static final class LeaseConflictException extends RuntimeException {
        private final LeaseView lease;

        public LeaseConflictException(LeaseView lease) {
            super(buildMessage(lease));
            this.lease = Objects.requireNonNull(lease, "lease");
        }

        public LeaseView lease() {
            return lease;
        }

        public Map<String, Object> responseBody() {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("error", "chat_locked");
            body.put("accepted", false);
            body.put("ok", false);
            body.put("message", getMessage());
            body.put("lease", lease);
            return body;
        }

        private static String buildMessage(LeaseView lease) {
            String owner = lease != null && lease.ownerLabel() != null && !lease.ownerLabel().isBlank()
                    ? " (" + lease.ownerLabel() + ")"
                    : "";
            return "Another window" + owner + " currently controls this chat. Click Transfer control to send messages or run actions here.";
        }
    }

    private static final class LeaseRecord {
        final String sessionId;
        final String workingDirectory;
        String ownerClientId;
        String ownerLabel;
        long epoch;
        long expiresAtMs;

        LeaseRecord(String workingDirectory, String sessionId) {
            this.workingDirectory = workingDirectory;
            this.sessionId = sessionId;
        }
    }

    private final Clock clock;
    private final long leaseTtlMs;
    private final Map<String, LeaseRecord> leases = new LinkedHashMap<>();
    private final List<LeaseChangeListener> listeners = new CopyOnWriteArrayList<>();

    public ChatSessionLeaseRegistry() {
        this(Clock.systemUTC(), DEFAULT_LEASE_TTL_MS);
    }

    ChatSessionLeaseRegistry(Clock clock, long leaseTtlMs) {
        this.clock = Objects.requireNonNull(clock, "clock");
        if (leaseTtlMs <= 0) {
            throw new IllegalArgumentException("leaseTtlMs must be positive");
        }
        this.leaseTtlMs = leaseTtlMs;
    }

    public void addListener(LeaseChangeListener listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    /**
     * Acquire or renew the control lease for {@code clientId}. If another active client already
     * holds control, returns {@code hasControl=false, ownedByOther=true} without disturbing it.
     */
    public LeaseView acquire(String workingDirectory, String sessionId, String clientId, String clientLabel) {
        String normSession = requireSessionId(sessionId);
        String normDir = normalizeDirectory(workingDirectory);
        String normClient = requireClientId(clientId);
        String normLabel = normalizeLabel(clientLabel);
        String key = leaseKey(normDir, normSession);

        LeaseView view;
        boolean notify = false;
        synchronized (leases) {
            long now = clock.millis();
            pruneExpiredLocked(now);
            LeaseRecord rec = leases.get(key);
            if (rec == null || rec.ownerClientId == null || now >= rec.expiresAtMs) {
                if (rec == null) {
                    if (leases.size() >= MAX_LEASES) {
                        evictOldestLocked();
                    }
                    rec = new LeaseRecord(normDir, normSession);
                    leases.put(key, rec);
                }
                boolean ownerChanged = !normClient.equals(rec.ownerClientId);
                rec.ownerClientId = normClient;
                rec.ownerLabel = normLabel;
                if (ownerChanged) {
                    rec.epoch++;
                    notify = true;
                }
                rec.expiresAtMs = now + leaseTtlMs;
            } else if (normClient.equals(rec.ownerClientId)) {
                rec.expiresAtMs = now + leaseTtlMs;
                if (normLabel != null && !normLabel.isBlank()) {
                    rec.ownerLabel = normLabel;
                }
            }
            view = toView(rec, normClient, now);
        }
        if (notify) {
            notifyListeners(normDir, normSession, view);
        }
        return view;
    }

    /**
     * Atomically transfer write control to {@code clientId} without interrupting any running
     * backend turn or subprocess, and broadcast the new ownership to all listeners.
     */
    public LeaseView transfer(String workingDirectory, String sessionId, String clientId, String clientLabel) {
        String normSession = requireSessionId(sessionId);
        String normDir = normalizeDirectory(workingDirectory);
        String normClient = requireClientId(clientId);
        String normLabel = normalizeLabel(clientLabel);
        String key = leaseKey(normDir, normSession);

        LeaseView view;
        boolean changed;
        synchronized (leases) {
            long now = clock.millis();
            pruneExpiredLocked(now);
            LeaseRecord rec = leases.get(key);
            if (rec == null) {
                if (leases.size() >= MAX_LEASES) {
                    evictOldestLocked();
                }
                rec = new LeaseRecord(normDir, normSession);
                leases.put(key, rec);
            }
            changed = !normClient.equals(rec.ownerClientId) || now >= rec.expiresAtMs;
            rec.ownerClientId = normClient;
            rec.ownerLabel = normLabel;
            if (changed) {
                rec.epoch++;
            }
            rec.expiresAtMs = now + leaseTtlMs;
            view = toView(rec, normClient, now);
        }
        if (changed) {
            notifyListeners(normDir, normSession, view);
        }
        return view;
    }

    /**
     * Release control only if {@code clientId} is the current owner. Spectators closing their tab
     * never release another client's lease.
     */
    public boolean release(String workingDirectory, String sessionId, String clientId) {
        if (sessionId == null || sessionId.isBlank() || clientId == null || clientId.isBlank()) {
            return false;
        }
        String normSession = sessionId.trim();
        String normDir = normalizeDirectory(workingDirectory);
        String normClient = clientId.trim();
        String key = leaseKey(normDir, normSession);

        LeaseView unowned = null;
        synchronized (leases) {
            long now = clock.millis();
            LeaseRecord rec = leases.get(key);
            if (rec == null || !normClient.equals(rec.ownerClientId)) {
                return false;
            }
            rec.ownerClientId = null;
            rec.ownerLabel = null;
            rec.epoch++;
            rec.expiresAtMs = 0L;
            unowned = new LeaseView(normSession, normDir, true, false, null, null, rec.epoch, 0L);
        }
        notifyListeners(normDir, normSession, unowned);
        return true;
    }

    /** Read-only view of the current control lease for a chat (never mutates ownership). */
    public LeaseView inspect(String workingDirectory, String sessionId, String clientId) {
        if (sessionId == null || sessionId.isBlank()) {
            return new LeaseView("", normalizeDirectory(workingDirectory), true, false, null, null, 0L, 0L);
        }
        String normSession = sessionId.trim();
        String normDir = normalizeDirectory(workingDirectory);
        String normClient = clientId == null ? "" : clientId.trim();
        String key = leaseKey(normDir, normSession);
        synchronized (leases) {
            long now = clock.millis();
            LeaseRecord rec = leases.get(key);
            if (rec == null || rec.ownerClientId == null || now >= rec.expiresAtMs) {
                long epoch = rec == null ? 0L : rec.epoch;
                return new LeaseView(normSession, normDir, true, false, null, null, epoch, 0L);
            }
            return toView(rec, normClient, now);
        }
    }

    /**
     * Enforce the writer mutex for a mutating request. Requests without a {@code clientId}
     * (e.g., CLI tools, non-browser API callers, or legacy tests) remain permitted; browser
     * clients carrying {@code X-Kompile-Client-Id} must hold or acquire the lease, or else
     * transfer control first.
     */
    public void assertWriteAllowed(String workingDirectory, String sessionId, String clientId, String clientLabel) {
        if (clientId == null || clientId.isBlank() || sessionId == null || sessionId.isBlank()) {
            return;
        }
        LeaseView view = acquire(workingDirectory, sessionId, clientId, clientLabel);
        if (!view.hasControl()) {
            throw new LeaseConflictException(view);
        }
    }

    /** Renew lease TTL when the owning client performs work without altering ownership. */
    public void touchIfOwner(String workingDirectory, String sessionId, String clientId) {
        if (clientId == null || clientId.isBlank() || sessionId == null || sessionId.isBlank()) {
            return;
        }
        String key = leaseKey(normalizeDirectory(workingDirectory), sessionId.trim());
        synchronized (leases) {
            long now = clock.millis();
            LeaseRecord rec = leases.get(key);
            if (rec != null && clientId.trim().equals(rec.ownerClientId) && now < rec.expiresAtMs) {
                rec.expiresAtMs = now + leaseTtlMs;
            }
        }
    }

    private void notifyListeners(String workingDirectory, String sessionId, LeaseView view) {
        for (LeaseChangeListener listener : listeners) {
            try {
                listener.onLeaseChanged(workingDirectory, sessionId, view);
            } catch (RuntimeException ignored) {
                // Lease broadcast must never fail an acquire/transfer/release call.
            }
        }
    }

    private static LeaseView toView(LeaseRecord rec, String requesterClientId, long now) {
        boolean active = rec.ownerClientId != null && now < rec.expiresAtMs;
        if (!active) {
            return new LeaseView(rec.sessionId, rec.workingDirectory, true, false, null, null, rec.epoch, 0L);
        }
        boolean isOwner = requesterClientId != null && !requesterClientId.isBlank()
                && requesterClientId.equals(rec.ownerClientId);
        return new LeaseView(
                rec.sessionId,
                rec.workingDirectory,
                isOwner,
                !isOwner,
                rec.ownerClientId,
                rec.ownerLabel,
                rec.epoch,
                rec.expiresAtMs);
    }

    private void pruneExpiredLocked(long now) {
        if (leases.size() < MAX_LEASES / 2) {
            return;
        }
        leases.entrySet().removeIf(e -> e.getValue().ownerClientId == null || now >= e.getValue().expiresAtMs);
    }

    private void evictOldestLocked() {
        var it = leases.entrySet().iterator();
        if (it.hasNext()) {
            it.next();
            it.remove();
        }
    }

    static String leaseKey(String normalizedDir, String normalizedSessionId) {
        return normalizedDir + "\0" + normalizedSessionId;
    }

    static String normalizeDirectory(String workingDirectory) {
        if (workingDirectory == null || workingDirectory.isBlank()) {
            return "";
        }
        String trimmed = workingDirectory.trim();
        try {
            return Path.of(trimmed).toAbsolutePath().normalize().toString();
        } catch (InvalidPathException ignored) {
            return trimmed;
        }
    }

    private static String requireSessionId(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("sessionId is required");
        }
        String trimmed = sessionId.trim();
        if (trimmed.length() > 256 || trimmed.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Invalid sessionId");
        }
        return trimmed;
    }

    private static String requireClientId(String clientId) {
        if (clientId == null || clientId.isBlank()) {
            throw new IllegalArgumentException("clientId is required");
        }
        String trimmed = clientId.trim();
        if (trimmed.length() > MAX_CLIENT_ID_CHARS || trimmed.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("Invalid clientId");
        }
        return trimmed;
    }

    private static String normalizeLabel(String label) {
        if (label == null || label.isBlank()) {
            return null;
        }
        String cleaned = label.replaceAll("[\\p{Cntrl}]", " ").trim();
        if (cleaned.isEmpty()) {
            return null;
        }
        return cleaned.length() > MAX_CLIENT_LABEL_CHARS
                ? cleaned.substring(0, MAX_CLIENT_LABEL_CHARS)
                : cleaned;
    }
}
