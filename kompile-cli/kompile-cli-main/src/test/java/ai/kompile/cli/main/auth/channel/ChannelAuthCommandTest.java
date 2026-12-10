/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.auth.channel;

import org.junit.jupiter.api.Test;
import picocli.CommandLine;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChannelAuthCommandTest {

    @Test
    void registersUnifiedRunAndTelegramLifecycleCommands() {
        CommandLine command = new CommandLine(new ChannelAuthCommand());

        assertFalse(command.getSubcommands().containsKey("setup"));
        assertTrue(command.getSubcommands().containsKey("run"));
        assertTrue(command.getSubcommands().containsKey("web-login"));
        assertTrue(command.getSubcommands().containsKey("login"));
        assertTrue(command.getSubcommands().containsKey("auth-status"));
        assertTrue(command.getSubcommands().containsKey("telegram"));
        CommandLine telegram = command.getSubcommands().get("telegram");
        assertTrue(telegram.getSubcommands().keySet().containsAll(Set.of(
                "pair", "status", "approve", "cancel", "diagnostics", "webhook",
                "delete-webhook")));

        CommandLine.ParseResult parsed = command.parseArgs(
                "connect", "slack", "--oauth", "--non-interactive");
        ChannelAuthCommand.Connect connect =
                (ChannelAuthCommand.Connect) parsed.subcommand().commandSpec().userObject();
        assertTrue(connect.oauth);

        CommandLine.ParseResult interactiveLogin = command.parseArgs("login");
        ChannelAuthCommand.Login login =
                (ChannelAuthCommand.Login) interactiveLogin.subcommand().commandSpec().userObject();
        assertNull(login.providerId);

        assertTrue(command.getSubcommands().containsKey("serve"));
        CommandLine.ParseResult serveParsed = command.parseArgs(
                "serve", "--webhook-port", "8089", "--webhook-host", "0.0.0.0", "whatsapp");
        ChannelAuthCommand.Serve serve =
                (ChannelAuthCommand.Serve) serveParsed.subcommand().commandSpec().userObject();
        assertEquals(8089, serve.webhookPort);
        assertEquals("0.0.0.0", serve.webhookHost);
        assertEquals(List.of("whatsapp"), serve.names);
    }

    @Test
    void dataDirSelectsIsolatedLocalStorageForManagementCommands() {
        CommandLine command = new CommandLine(new ChannelAuthCommand());

        ChannelAuthCommand.Connect connect = (ChannelAuthCommand.Connect) command.parseArgs(
                "connect", "discord", "--data-dir", "/srv/product/channels", "--non-interactive")
                .subcommand().commandSpec().userObject();
        assertTrue(connect.local, "--data-dir implies --local");
        assertEquals(java.nio.file.Path.of("/srv/product/channels"), connect.localDataDirectory());

        ChannelAuthCommand.ListConnections list = (ChannelAuthCommand.ListConnections) command.parseArgs(
                "list", "--local").subcommand().commandSpec().userObject();
        assertNull(list.dataDir);
        assertEquals(ai.kompile.cli.common.KompileHome.homeDirectory().toPath(), list.localDataDirectory());

        for (String verb : List.of("status", "enable", "disable", "disconnect")) {
            ChannelAuthCommand.Base named = (ChannelAuthCommand.Base) new CommandLine(new ChannelAuthCommand())
                    .parseArgs(verb, "product-discord", "--data-dir=/srv/product/channels")
                    .subcommand().commandSpec().userObject();
            assertTrue(named.local, verb);
            assertEquals("/srv/product/channels", named.dataDir, verb);
        }
    }

    @Test
    void dataDirIsRejectedForServerRoutedCommands() {
        CommandLine command = new CommandLine(new ChannelAuthCommand());
        int exit = command.execute("configure", "product-discord", "--data-dir", "/srv/product/channels",
                "--set", "requireMentionInGuilds=true");
        assertEquals(2, exit);
    }
}
