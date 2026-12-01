/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.usage;

import ai.kompile.cli.main.chat.TokenUsageJournal.Entry;
import ai.kompile.cli.main.chat.config.ChatConfig;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/**
 * A plan key's share of its allowance comes from quota readings of it ({@link QuotaRates}); a key
 * used before readings were taken has none. When a report shows a plan key
 * ({@link UsageAccounts#isPlanKey}) with no reading in its history, one is taken through the
 * credential its chat pins ({@link ChatPinnedAccounts}) — the request {@code /usage} makes — so the
 * report shows the key's window, and the fit has its first point once the key is used again. A key
 * Kompile does not hold (OpenCode's own login) is never sent. A key whose lookup returned no
 * window is not asked again for {@link #RETRY} in this process.
 */
final class PlanKeyReadings {
    static final Duration RETRY = Duration.ofHours(1);
    private static final Map<String, Instant> TRIED = new ConcurrentHashMap<>();

    private PlanKeyReadings() { }

    /** Readings taken for the plan keys among {@code entries} that {@code readings} has none of; how many named their key. */
    static int readUnread(Collection<Entry> entries, Collection<QuotaReading> readings, ChatPinnedAccounts pins,
                          Function<ChatConfig, QuotaReading> reader, Instant now) {
        if (pins == null || entries.isEmpty()) return 0;
        Set<String> read = new HashSet<>();
        for (QuotaReading reading : readings) {
            if (reading.account() != null && !reading.windows().isEmpty()) read.add(reading.account());
        }
        Set<String> asked = new HashSet<>();
        int taken = 0;
        for (Entry entry : entries) {
            String account = QuotaRates.account(entry);
            if (!UsageAccounts.isPlanKey(account) || read.contains(account) || !asked.add(account)) continue;
            ChatPinnedAccounts.Pinned pinned = pins.credentialOf(account);
            if (pinned == null) continue;
            Instant last = TRIED.get(account);
            if (last != null && last.plus(RETRY).isAfter(now)) continue;
            TRIED.put(account, now);
            QuotaReading reading;
            try {
                reading = reader.apply(pinned.config());
            } catch (RuntimeException failed) {
                continue; // a failed lookup is a missing reading, never a zero
            }
            if (reading != null && account.equals(reading.account()) && !reading.windows().isEmpty()) {
                TRIED.remove(account);
                taken++;
            }
        }
        return taken;
    }

    static void forget() {
        TRIED.clear();
    }
}
