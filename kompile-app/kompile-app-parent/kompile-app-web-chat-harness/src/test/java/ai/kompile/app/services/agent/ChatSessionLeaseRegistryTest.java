/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 */
package ai.kompile.app.services.agent;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ChatSessionLeaseRegistryTest {

    private static final class MutableClock extends Clock {
        private Instant now;
        MutableClock(Instant start) { this.now = start; }
        void advanceMillis(long ms) { this.now = this.now.plusMillis(ms); }
        @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    @Test
    void secondClientBlockedWithoutInterruptingFirstAndCanTransferSeamlessly() {
        var clock = new MutableClock(Instant.parse("2026-12-30T12:00:00Z"));
        var registry = new ChatSessionLeaseRegistry(clock, 30_000L);
        List<ChatSessionLeaseRegistry.LeaseView> events = new ArrayList<>();
        registry.addListener((dir, sid, view) -> events.add(view));

        // Client A acquires control first.
        var a1 = registry.acquire("/proj", "chat-1", "client-a", "Chrome · Linux");
        assertTrue(a1.hasControl());
        assertFalse(a1.ownedByOther());
        assertEquals("client-a", a1.ownerClientId());
        assertEquals(1L, a1.epoch());

        // Client B collides: does NOT disturb Client A; returns read-only spectator view.
        var b1 = registry.acquire("/proj", "chat-1", "client-b", "Safari · iPhone");
        assertFalse(b1.hasControl());
        assertTrue(b1.ownedByOther());
        assertEquals("client-a", b1.ownerClientId());
        assertEquals("Chrome · Linux", b1.ownerLabel());
        assertEquals(1L, b1.epoch());

        // Client A can still write uninterrupted.
        assertDoesNotThrow(() -> registry.assertWriteAllowed("/proj", "chat-1", "client-a", "Chrome · Linux"));

        // Client B's write attempt is rejected with LeaseConflictException (409).
        var conflict = assertThrows(ChatSessionLeaseRegistry.LeaseConflictException.class,
                () -> registry.assertWriteAllowed("/proj", "chat-1", "client-b", "Safari · iPhone"));
        assertEquals("chat_locked", conflict.responseBody().get("error"));
        assertEquals("client-a", conflict.lease().ownerClientId());

        // Client B clicking Transfer takes control atomically and notifies listeners.
        var bTransferred = registry.transfer("/proj", "chat-1", "client-b", "Safari · iPhone");
        assertTrue(bTransferred.hasControl());
        assertFalse(bTransferred.ownedByOther());
        assertEquals("client-b", bTransferred.ownerClientId());
        assertEquals(2L, bTransferred.epoch());

        // Client A now observes read-only status and cannot write unless it transfers back.
        var aAfter = registry.inspect("/proj", "chat-1", "client-a");
        assertFalse(aAfter.hasControl());
        assertTrue(aAfter.ownedByOther());
        assertEquals("client-b", aAfter.ownerClientId());
        assertThrows(ChatSessionLeaseRegistry.LeaseConflictException.class,
                () -> registry.assertWriteAllowed("/proj", "chat-1", "client-a", "Chrome · Linux"));

        // Spectator releasing never drops the active owner's lease.
        assertFalse(registry.release("/proj", "chat-1", "client-a"));
        assertEquals("client-b", registry.inspect("/proj", "chat-1", "client-b").ownerClientId());

        // Owner releasing frees the chat for any client.
        assertTrue(registry.release("/proj", "chat-1", "client-b"));
        var aReacquired = registry.acquire("/proj", "chat-1", "client-a", "Chrome · Linux");
        assertTrue(aReacquired.hasControl());
        assertEquals("client-a", aReacquired.ownerClientId());

        // Expect acquire(A), transfer(B), release(B), acquire(A) listener notifications.
        assertEquals(4, events.size());
    }

    @Test
    void expiredLeaseAllowsNextClientToClaimControlAndBlankClientIdStaysCompatible() {
        var clock = new MutableClock(Instant.parse("2026-12-30T12:00:00Z"));
        var registry = new ChatSessionLeaseRegistry(clock, 10_000L);

        var a = registry.acquire("/proj", "chat-2", "client-a", "Desktop");
        assertTrue(a.hasControl());

        // Legacy/CLI callers without X-Kompile-Client-Id are not blocked.
        assertDoesNotThrow(() -> registry.assertWriteAllowed("/proj", "chat-2", null, null));

        // After TTL elapses without renewal, Client B claims control cleanly.
        clock.advanceMillis(10_001L);
        var b = registry.acquire("/proj", "chat-2", "client-b", "Laptop");
        assertTrue(b.hasControl());
        assertFalse(b.ownedByOther());
        assertEquals("client-b", b.ownerClientId());
    }
}
