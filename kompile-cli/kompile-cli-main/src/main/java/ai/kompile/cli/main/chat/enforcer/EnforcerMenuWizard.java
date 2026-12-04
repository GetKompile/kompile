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
import org.jline.reader.UserInterruptException;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.BiConsumer;

/**
 * Interactive numbered menu for bare {@code /enforcer} / {@code /judge} inside chat.
 * Uses the owning chat's {@link LineReader} and TUI temporary window without opening
 * a second terminal.
 */
public final class EnforcerMenuWizard {

    public static final String TITLE = "Enforcer & Judge";

    public record Status(
            boolean globalEnabled,
            boolean sessionEnabled,
            String backend,
            String policySummary,
            boolean projectConfigured,
            boolean memoryMandateEnabled,
            String workflowMode,
            String directionState) { }

    public interface Actions {
        Status currentStatus();
        String runSetupWizard(LineReader reader);
        String toggleSession();
        String toggleGlobal();
        String toggleMemoryMandate();
        void showRules();
        void showJudgements();
        String reloadConfig();
    }

    private EnforcerMenuWizard() { }

    public static void run(LineReader reader,
                           Actions actions,
                           BiConsumer<String, List<String>> showPage,
                           Runnable closePage) {
        Objects.requireNonNull(reader, "reader");
        Objects.requireNonNull(actions, "actions");
        Objects.requireNonNull(showPage, "showPage");
        Objects.requireNonNull(closePage, "closePage");

        String notice = null;
        try {
            while (true) {
                Status status = actions.currentStatus();
                showPage.accept(TITLE, renderLines(status, notice));
                String raw;
                try {
                    raw = reader.readLine("Choice [0-7, Enter to close]: ");
                } catch (UserInterruptException | EndOfFileException done) {
                    return;
                }
                if (raw == null) {
                    return;
                }
                String choice = raw.trim().toLowerCase(Locale.ROOT);
                if (choice.isEmpty() || "0".equals(choice) || "q".equals(choice) || "done".equals(choice)) {
                    return;
                }
                switch (choice) {
                    case "1" -> {
                        closePage.run();
                        notice = actions.runSetupWizard(reader);
                    }
                    case "2" -> notice = actions.toggleSession();
                    case "3" -> notice = actions.toggleGlobal();
                    case "4" -> notice = actions.toggleMemoryMandate();
                    case "5" -> {
                        closePage.run();
                        actions.showRules();
                        return;
                    }
                    case "6" -> {
                        closePage.run();
                        actions.showJudgements();
                        return;
                    }
                    case "7" -> notice = actions.reloadConfig();
                    default -> notice = "Enter a number from 0 to 7.";
                }
            }
        } finally {
            closePage.run();
        }
    }

    static List<String> renderLines(Status status, String notice) {
        List<String> lines = new ArrayList<>();
        lines.add("Global:     " + (status.globalEnabled() ? "enabled" : "disabled")
                + "   Session: " + (status.sessionEnabled() ? "enabled" : "disabled"));
        lines.add("Backend:    " + nonBlank(status.backend(), "not configured"));
        lines.add("Policy:     " + nonBlank(status.policySummary(), "not configured"));
        lines.add("Memory:     " + (status.memoryMandateEnabled() ? "enforced (recall before response)" : "off")
                + "   Workflow: " + nonBlank(status.workflowMode(), "off")
                + "   Direction: " + nonBlank(status.directionState(), "not configured"));
        if (!status.projectConfigured()) {
            lines.add("Tip: no .kompile/enforcer-config.json yet — pick 1 to run the setup wizard.");
        }
        if (notice != null && !notice.isBlank()) {
            lines.add("-> " + notice);
        }
        lines.add("");
        lines.add("  1) Run Enforcer & Judge setup wizard (configure rules, mode & bans)");
        lines.add("  2) Toggle judge for this session [currently " + (status.sessionEnabled() ? "ON" : "OFF") + "]");
        lines.add("  3) Toggle global judge switch [currently " + (status.globalEnabled() ? "ON" : "OFF") + "]");
        lines.add("  4) Toggle Memory-before-response mandate [currently "
                + (status.memoryMandateEnabled() ? "ON" : "OFF") + "]");
        lines.add("  5) View active policy rules");
        lines.add("  6) View recent judgements");
        lines.add("  7) Reload enforcer config from disk");
        lines.add("  0) Done");
        return lines;
    }

    private static String nonBlank(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }
}
