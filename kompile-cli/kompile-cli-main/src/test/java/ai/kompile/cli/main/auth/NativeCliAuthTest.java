/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.cli.main.auth;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NativeCliAuthTest {

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void agySignInStateTerminatesHungProbeWithinTimeout() {
        long startNanos = System.nanoTime();
        NativeCliAuth.AgyAccountState state = NativeCliAuth.agySignInState(
                List.of("sh", "-c", "echo starting; sleep 30"),
                300L,
                () -> "should-not-be-called@example.com");
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;

        assertFalse(state.signedIn(), "Hung probe must fail closed as signed out");
        assertNull(state.account());
        assertTrue(elapsedMs < 3_000L,
                "Hung agy models probe must terminate promptly within timeout, took " + elapsedMs + "ms");
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void agySignInStateReturnsSignedInWhenProbeExitsZeroWithOutput() {
        NativeCliAuth.AgyAccountState state = NativeCliAuth.agySignInState(
                List.of("sh", "-c", "echo gemini-2.5-pro"),
                3_000L,
                () -> "alice@example.com");

        assertTrue(state.signedIn());
        assertEquals("alice@example.com", state.account());
    }
}
