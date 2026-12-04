/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.chat.enforcer;

import org.jline.reader.EndOfFileException;
import org.jline.reader.LineReader;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EnforcerMenuWizardTest {

    @Test
    void menuRunsSetupWizardTogglesSwitchesAndExitsCleanlyOnZero() {
        LineReader reader = scriptedReader("1", "2", "3", "4", "7", "0");
        AtomicInteger setupCalls = new AtomicInteger();
        AtomicInteger sessionToggles = new AtomicInteger();
        AtomicInteger globalToggles = new AtomicInteger();
        AtomicInteger memoryToggles = new AtomicInteger();
        AtomicInteger reloadCalls = new AtomicInteger();
        AtomicInteger closeCalls = new AtomicInteger();
        List<List<String>> renderedPages = new ArrayList<>();

        EnforcerMenuWizard.Actions actions = new EnforcerMenuWizard.Actions() {
            boolean session = true;
            boolean global = true;
            boolean memory = true;
            boolean configured = false;

            @Override
            public EnforcerMenuWizard.Status currentStatus() {
                return new EnforcerMenuWizard.Status(global, session, "anthropic/haiku",
                        configured ? "keyword" : "not configured", configured, memory, "off", "not configured");
            }

            @Override
            public String runSetupWizard(LineReader r) {
                setupCalls.incrementAndGet();
                configured = true;
                return "Enforcer & Judge policy saved and reloaded.";
            }

            @Override
            public String toggleSession() {
                session = !session;
                sessionToggles.incrementAndGet();
                return session ? "Judge enabled" : "Judge disabled";
            }

            @Override
            public String toggleGlobal() {
                global = !global;
                globalToggles.incrementAndGet();
                return global ? "Global enabled" : "Global disabled";
            }

            @Override
            public String toggleMemoryMandate() {
                memory = !memory;
                memoryToggles.incrementAndGet();
                return memory ? "Memory ON" : "Memory OFF";
            }

            @Override
            public void showRules() { }

            @Override
            public void showJudgements() { }

            @Override
            public String reloadConfig() {
                reloadCalls.incrementAndGet();
                return "Reloaded";
            }
        };

        EnforcerMenuWizard.run(reader, actions, (title, lines) -> renderedPages.add(lines), closeCalls::incrementAndGet);

        assertEquals(1, setupCalls.get());
        assertEquals(1, sessionToggles.get());
        assertEquals(1, globalToggles.get());
        assertEquals(1, memoryToggles.get());
        assertEquals(1, reloadCalls.get());
        assertTrue(closeCalls.get() >= 2);
        // First page shows the unconfigured tip pointing at option 1
        assertTrue(renderedPages.get(0).stream().anyMatch(l -> l.contains("pick 1 to run the setup wizard")));
    }

    @Test
    void optionFiveAndSixCloseOverlayAndShowOutputWithoutLooping() {
        AtomicInteger rulesShown = new AtomicInteger();
        AtomicInteger judgementsShown = new AtomicInteger();
        EnforcerMenuWizard.Actions actions = new EnforcerMenuWizard.Actions() {
            @Override
            public EnforcerMenuWizard.Status currentStatus() {
                return new EnforcerMenuWizard.Status(true, true, "auto", "active", true, true, "enforced", "enabled");
            }

            @Override public String runSetupWizard(LineReader r) { return ""; }
            @Override public String toggleSession() { return ""; }
            @Override public String toggleGlobal() { return ""; }
            @Override public String toggleMemoryMandate() { return ""; }
            @Override public void showRules() { rulesShown.incrementAndGet(); }
            @Override public void showJudgements() { judgementsShown.incrementAndGet(); }
            @Override public String reloadConfig() { return ""; }
        };

        EnforcerMenuWizard.run(scriptedReader("5"), actions, (t, l) -> { }, () -> { });
        EnforcerMenuWizard.run(scriptedReader("6"), actions, (t, l) -> { }, () -> { });

        assertEquals(1, rulesShown.get());
        assertEquals(1, judgementsShown.get());
    }

    private static LineReader scriptedReader(String... lines) {
        Deque<String> queue = new ArrayDeque<>(List.of(lines));
        return (LineReader) Proxy.newProxyInstance(
                LineReader.class.getClassLoader(),
                new Class<?>[]{LineReader.class},
                (proxy, method, args) -> {
                    if ("readLine".equals(method.getName())) {
                        if (queue.isEmpty()) {
                            throw new EndOfFileException();
                        }
                        return queue.removeFirst();
                    }
                    return null;
                });
    }
}
