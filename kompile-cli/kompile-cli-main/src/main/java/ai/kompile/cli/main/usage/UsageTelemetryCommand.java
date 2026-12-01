/*
 * Copyright 2025 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.usage;

import picocli.CommandLine;

import java.nio.file.Path;
import java.util.concurrent.Callable;

/**
 * {@code kompile usage telemetry}: records usage from outside harnesses by pointing their
 * OpenTelemetry export at Kompile's local receiver. Only sessions started after {@code enable}
 * record, and the Kompile MCP server or {@code kompile chat} must be running to receive.
 */
@CommandLine.Command(
        name = "telemetry",
        description = "Record Claude Code usage by pointing its OpenTelemetry export at Kompile's local receiver",
        subcommands = {
                UsageTelemetryCommand.Enable.class,
                UsageTelemetryCommand.Disable.class,
                UsageTelemetryCommand.Status.class
        },
        mixinStandardHelpOptions = true
)
public class UsageTelemetryCommand implements Callable<Integer> {

    @Override
    public Integer call() {
        new CommandLine(this).usage(System.out);
        return 0;
    }

    @CommandLine.Command(name = "enable",
            description = "Merge the telemetry keys into the harness settings (env block)",
            mixinStandardHelpOptions = true)
    public static class Enable implements Callable<Integer> {

        @CommandLine.Option(names = "--harness", defaultValue = "claude-code",
                description = "Harness to configure (supported: claude-code)")
        String harness;

        @CommandLine.Option(names = "--settings",
                description = "Settings file to change (default: ~/.claude/settings.json)")
        Path settings;

        @CommandLine.Option(names = "--force",
                description = "Overwrite keys that already hold other values")
        boolean force;

        @Override
        public Integer call() {
            if (!ClaudeCodeTelemetry.HARNESS.equals(harness)) {
                System.err.println("Unknown harness '" + harness + "' (supported: " + ClaudeCodeTelemetry.HARNESS + ")");
                return 2;
            }
            UsageTelemetryConfig config = UsageTelemetryConfig.load();
            if (!config.receiverEnabled()) {
                System.out.println("Note: the usage receiver is disabled in " + UsageTelemetryConfig.file()
                        + "; enable it there to receive usage.");
            }
            ClaudeCodeTelemetry.Outcome outcome = ClaudeCodeTelemetry.enable(
                    settings == null ? ClaudeCodeTelemetry.defaultSettingsFile() : settings,
                    ClaudeCodeTelemetry.defaultStateFile(), config.receiverPort(), force);
            outcome.lines().forEach(System.out::println);
            return outcome.ok() ? 0 : 1;
        }
    }

    @CommandLine.Command(name = "disable",
            description = "Remove the telemetry keys Kompile wrote (keys changed since are kept)",
            mixinStandardHelpOptions = true)
    public static class Disable implements Callable<Integer> {

        @CommandLine.Option(names = "--harness", defaultValue = "claude-code",
                description = "Harness to configure (supported: claude-code)")
        String harness;

        @CommandLine.Option(names = "--settings",
                description = "Settings file to change (default: ~/.claude/settings.json)")
        Path settings;

        @Override
        public Integer call() {
            if (!ClaudeCodeTelemetry.HARNESS.equals(harness)) {
                System.err.println("Unknown harness '" + harness + "' (supported: " + ClaudeCodeTelemetry.HARNESS + ")");
                return 2;
            }
            ClaudeCodeTelemetry.Outcome outcome = ClaudeCodeTelemetry.disable(
                    settings == null ? ClaudeCodeTelemetry.defaultSettingsFile() : settings,
                    ClaudeCodeTelemetry.defaultStateFile());
            outcome.lines().forEach(System.out::println);
            return outcome.ok() ? 0 : 1;
        }
    }

    @CommandLine.Command(name = "status",
            description = "Show the settings, the receiver config, whether its port is listening, and its last snapshot",
            mixinStandardHelpOptions = true)
    public static class Status implements Callable<Integer> {

        @CommandLine.Option(names = "--harness", defaultValue = "claude-code",
                description = "Harness to report on (supported: claude-code)")
        String harness;

        @CommandLine.Option(names = "--settings",
                description = "Settings file to read (default: ~/.claude/settings.json)")
        Path settings;

        @Override
        public Integer call() {
            if (!ClaudeCodeTelemetry.HARNESS.equals(harness)) {
                System.err.println("Unknown harness '" + harness + "' (supported: " + ClaudeCodeTelemetry.HARNESS + ")");
                return 2;
            }
            UsageTelemetryConfig config = UsageTelemetryConfig.load();
            ClaudeCodeTelemetry.status(
                    settings == null ? ClaudeCodeTelemetry.defaultSettingsFile() : settings,
                    config, OtlpUsageReceiver.defaultStatusFile(), true).forEach(System.out::println);
            return 0;
        }
    }
}
