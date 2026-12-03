/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.usage;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/**
 * One vendor-reported quota snapshot for one account: each window's used percentage and reset
 * time, as the vendor's usage endpoint returned them. {@code route} is a keyed hash of the chat
 * route that asked (provider, login method and selected credential name), used only to space
 * readings; {@code account} is a {@link UsageAccounts} key, null when the vendor did not say
 * whose quota it is (such a reading is never compared with requests).
 */
public record QuotaReading(Instant at, String vendor, String route, String account, String plan, String model,
                           List<Window> windows) {
    public QuotaReading {
        windows = windows == null ? List.of() : List.copyOf(windows);
    }

    /** Back-compat: a reading with no model stamped. */
    public QuotaReading(Instant at, String vendor, String route, String account, String plan, List<Window> windows) {
        this(at, vendor, route, account, plan, null, windows);
    }

    /** {@code id} is the window's stable label (e.g. {@code 5-hour window}); {@code resetsAt} may be null. */
    public record Window(String id, double usedPercent, Instant resetsAt) { }

    public QuotaReading withRoute(String next) {
        return new QuotaReading(at, vendor, next, account, plan, model, windows);
    }

    /** The same reading tagged with the model in use at the message it was taken on. */
    public QuotaReading withModel(String next) {
        return new QuotaReading(at, vendor, route, account, plan, next, windows);
    }

    /**
     * The live chat's one-line view, e.g. {@code max 5-hour 12% · 7-day 48% · 7-day resets Thu 14:00}:
     * every window's used %, then when the fullest one resets. A reading older than
     * {@link #STALE_AFTER} says when it was taken. Empty when the vendor reported no window.
     */
    public String liveSummary(ZoneId zone, Instant now) {
        if (windows.isEmpty()) return "";
        StringBuilder out = new StringBuilder(plan == null || plan.isBlank() ? "quota" : plan);
        Window fullest = null;
        for (Window window : windows) {
            out.append(' ').append(window.id().replace(" window", ""))
                    .append(String.format(Locale.ROOT, " %.0f%%", window.usedPercent()));
            if (window != windows.get(windows.size() - 1)) out.append(" ·");
            if (fullest == null || window.usedPercent() > fullest.usedPercent()) fullest = window;
        }
        if (fullest.resetsAt() != null) {
            out.append(" · ").append(fullest.id().replace(" window", "")).append(" resets ")
                    .append(RESET_FORMAT.format(fullest.resetsAt().atZone(zone)));
        }
        if (now != null && at.plus(STALE_AFTER).isBefore(now)) {
            out.append(" (as of ").append(TIME_FORMAT.format(at.atZone(zone))).append(')');
        }
        return out.toString();
    }

    /** A reading this old is shown with the time it was taken. */
    public static final Duration STALE_AFTER = Duration.ofMinutes(15);
    private static final DateTimeFormatter RESET_FORMAT = DateTimeFormatter.ofPattern("EEE HH:mm", Locale.ROOT);
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT);
}
