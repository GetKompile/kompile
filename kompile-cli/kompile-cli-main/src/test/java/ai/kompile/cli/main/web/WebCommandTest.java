/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.web;

import ai.kompile.cli.common.web.WebTlsKeystoreManager.TlsMode;
import ai.kompile.cli.main.install.registry.ComponentRegistry;
import ai.kompile.cli.main.web.WebCommand.WebAppTarget;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebCommandTest {

    @Test
    void helpListsAllSupportedWebApplicationsAndDefaultPorts() {
        CommandLine cmd = new CommandLine(new WebCommand());
        StringWriter out = new StringWriter();
        cmd.setOut(new PrintWriter(out));

        int exit = cmd.execute("--help");
        String help = out.toString();

        assertEquals(0, exit);
        for (String expected : new String[]{
                "auto",
                "chat-harness", "8081",
                "crawl-manager", "8082",
                "contextual-intelligence", "8083",
                "coding-tools", "8084",
                "model-staging", "8090",
                "admin", "8080",
                "kompile web --app chat-harness",
                "kompile web --app crawl-manager",
                "kompile web --app contextual-intelligence",
                "kompile web --app coding-tools",
                "kompile web --app model-staging",
                "kompile web --app admin"
        }) {
            assertTrue(help.contains(expected), "Expected `kompile web --help` to contain: " + expected + "\nActual:\n" + help);
        }
    }

    @Test
    void stopAndStatusHelpDocumentAppOption() {
        for (String sub : new String[]{"stop", "status"}) {
            CommandLine cmd = new CommandLine(new WebCommand());
            StringWriter out = new StringWriter();
            cmd.setOut(new PrintWriter(out));

            int exit = cmd.execute(sub, "--help");
            String help = out.toString();

            assertEquals(0, exit);
            assertTrue(help.contains("--app"), sub + " --help must document --app");
            assertTrue(help.contains("model-staging"), sub + " --help must mention model-staging");
            assertTrue(help.contains("coding-tools"), sub + " --help must mention coding-tools");
            assertTrue(help.contains("contextual-intelligence"), sub + " --help must mention contextual-intelligence");
        }
    }

    @Test
    void resolvesCanonicalAppNamesAndAliases() {
        assertEquals(Optional.of(WebAppTarget.CHAT_HARNESS), WebAppTarget.resolve("chat-harness"));
        assertEquals(Optional.of(WebAppTarget.CHAT_HARNESS), WebAppTarget.resolve("chat"));
        assertEquals(Optional.of(WebAppTarget.CRAWL_MANAGER), WebAppTarget.resolve("crawl-manager"));
        assertEquals(Optional.of(WebAppTarget.CRAWL_MANAGER), WebAppTarget.resolve("crawl"));
        assertEquals(Optional.of(WebAppTarget.CONTEXTUAL_INTELLIGENCE), WebAppTarget.resolve("contextual-intelligence"));
        assertEquals(Optional.of(WebAppTarget.CONTEXTUAL_INTELLIGENCE), WebAppTarget.resolve("ci"));
        assertEquals(Optional.of(WebAppTarget.CODING_TOOLS), WebAppTarget.resolve("coding-tools"));
        assertEquals(Optional.of(WebAppTarget.CODING_TOOLS), WebAppTarget.resolve("code"));
        assertEquals(Optional.of(WebAppTarget.MODEL_STAGING), WebAppTarget.resolve("model-staging"));
        assertEquals(Optional.of(WebAppTarget.MODEL_STAGING), WebAppTarget.resolve("staging"));
        assertEquals(Optional.of(WebAppTarget.ADMIN), WebAppTarget.resolve("admin"));
        assertEquals(Optional.of(WebAppTarget.ADMIN), WebAppTarget.resolve("server"));
        assertEquals(Optional.empty(), WebAppTarget.resolve("nonexistent-app"));
        assertTrue(WebCommand.isAutoPersona("auto"));
        assertTrue(WebCommand.isAutoPersona(null));
    }

    @Test
    void resolvesDefaultAndExplicitPortsIncludingExplicit8080() {
        assertEquals(8081, WebCommand.resolveEffectivePort(null, WebAppTarget.CHAT_HARNESS));
        assertEquals(8082, WebCommand.resolveEffectivePort(null, WebAppTarget.CRAWL_MANAGER));
        assertEquals(8083, WebCommand.resolveEffectivePort(null, WebAppTarget.CONTEXTUAL_INTELLIGENCE));
        assertEquals(8084, WebCommand.resolveEffectivePort(null, WebAppTarget.CODING_TOOLS));
        assertEquals(8090, WebCommand.resolveEffectivePort(null, WebAppTarget.MODEL_STAGING));
        assertEquals(8080, WebCommand.resolveEffectivePort(null, WebAppTarget.ADMIN));
        assertEquals(8080, WebCommand.resolveEffectivePort(null, null));

        // Explicit --port 8080 must NOT be overwritten by the companion app's default port
        assertEquals(8080, WebCommand.resolveEffectivePort(8080, WebAppTarget.CONTEXTUAL_INTELLIGENCE));
        assertEquals(8080, WebCommand.resolveEffectivePort(8080, WebAppTarget.CODING_TOOLS));
        assertEquals(9095, WebCommand.resolveEffectivePort(9095, WebAppTarget.MODEL_STAGING));
    }

    @Test
    void recognizesAllWebApplicationInstanceTypes() {
        assertTrue(WebCommand.isWebInstanceType(ComponentRegistry.KOMPILE_APP_MAIN));
        assertTrue(WebCommand.isWebInstanceType(ComponentRegistry.KOMPILE_APP_CHAT_HARNESS));
        assertTrue(WebCommand.isWebInstanceType(ComponentRegistry.KOMPILE_APP_CHAT));
        assertTrue(WebCommand.isWebInstanceType(ComponentRegistry.KOMPILE_APP_CRAWL_MANAGER));
        assertTrue(WebCommand.isWebInstanceType(ComponentRegistry.KOMPILE_APP_CONTEXTUAL_INTELLIGENCE));
        assertTrue(WebCommand.isWebInstanceType(ComponentRegistry.KOMPILE_APP_CODING_TOOLS));
        assertTrue(WebCommand.isWebInstanceType(ComponentRegistry.KOMPILE_MODEL_STAGING));
        assertFalse(WebCommand.isWebInstanceType("kompile-cli"));
        assertFalse(WebCommand.isWebInstanceType(null));
    }

    @Test
    void serverJarWithLibrariesPastTwoGigabytesIsReportedAsUnstartable(@TempDir Path temp) throws Exception {
        assertNull(WebCommand.bootLauncherProblem(Integer.MAX_VALUE, true));
        assertNull(WebCommand.bootLauncherProblem(4_893_409_907L, false));
        String problem = WebCommand.bootLauncherProblem(4_893_409_907L, true);
        assertTrue(problem.contains("4.9 GB"), problem);
        assertTrue(problem.contains("past 2 GB"), problem);

        Path bootJar = temp.resolve("server.jar");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(bootJar))) {
            zip.putNextEntry(new ZipEntry("BOOT-INF/lib/"));
            zip.closeEntry();
        }
        Path shadedJar = temp.resolve("cli.jar");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(shadedJar))) {
            zip.putNextEntry(new ZipEntry("ai/kompile/Main.class"));
            zip.closeEntry();
        }
        Path nativeBinary = Files.writeString(temp.resolve("kompile-server"), "not a zip");
        assertTrue(WebCommand.hasNestedLibraries(bootJar.toFile()));
        assertFalse(WebCommand.hasNestedLibraries(shadedJar.toFile()));
        assertFalse(WebCommand.hasNestedLibraries(nativeBinary.toFile()));
    }

    @Test
    void unknownAppOptionFailsCleanly() {
        CommandLine cmd = new CommandLine(new WebCommand());
        int exit = cmd.execute("--app", "unknown-app-xyz");
        assertEquals(1, exit);
    }

    @Test
    void startSubcommandHelpDocumentsDefaultChatHarnessAndStablePort() {
        CommandLine cmd = new CommandLine(new WebCommand());
        StringWriter out = new StringWriter();
        cmd.setOut(new PrintWriter(out));

        int exit = cmd.execute("start", "--help");
        String help = out.toString();

        assertEquals(0, exit);
        assertTrue(help.contains("chat-harness"), "start --help must mention chat-harness:\n" + help);
        assertTrue(help.contains("8081"), "start --help must mention default port 8081:\n" + help);
        assertTrue(help.contains("--port"), "start --help must document --port:\n" + help);
        assertTrue(help.contains("--no-open"), "start --help must document --no-open:\n" + help);
    }

    @Test
    void projectModeRequiresExplicitProjectDirOrBuild(@TempDir Path temp) {
        assertFalse(WebCommand.isExplicitProjectMode(null, false));
        assertTrue(WebCommand.isExplicitProjectMode(temp.toFile(), false));
        assertTrue(WebCommand.isExplicitProjectMode(null, true));
        assertTrue(WebCommand.isExplicitProjectMode(temp.toFile(), true));
    }

    @Test
    void helpDocumentsDaemonOptionOnWebAndWebStart() {
        for (String[] args : new String[][]{{"--help"}, {"start", "--help"}}) {
            CommandLine cmd = new CommandLine(new WebCommand());
            StringWriter out = new StringWriter();
            cmd.setOut(new PrintWriter(out));

            int exit = cmd.execute(args);
            String help = out.toString();

            assertEquals(0, exit);
            assertTrue(help.contains("--daemon"), "Help must document --daemon:\n" + help);
            assertTrue(help.contains("-D"), "Help must document -D short flag:\n" + help);
        }
    }

    @Test
    void daemonOptionParsesOnWebAndWebStart() {
        WebCommand root = new WebCommand();
        new CommandLine(root).parseArgs("--daemon", "--no-open");
        assertTrue(root.isDaemon());

        WebCommand rootShort = new WebCommand();
        new CommandLine(rootShort).parseArgs("-D");
        assertTrue(rootShort.isDaemon());

        WebCommand.StartCommand start = new WebCommand.StartCommand();
        new CommandLine(start).parseArgs("--daemon", "--app", "chat-harness");
        assertTrue(start.isDaemon());
    }

    @Test
    void waitForDaemonReadyReturnsZeroWhenHealthyAndOneWhenChildExitsEarly(@TempDir Path temp) throws Exception {
        Process exited = new ProcessBuilder(
                System.getProperty("os.name", "").toLowerCase().contains("win")
                        ? new String[]{"cmd", "/c", "exit 1"}
                        : new String[]{"/bin/sh", "-c", "exit 1"})
                .start();
        exited.waitFor();

        // Healthy daemon returns 0
        int ok = WebCommand.waitForDaemonReady(
                "test-web-8081",
                8081,
                temp.toFile(),
                "kompile web stop --app chat-harness",
                exited,
                (port, timeout, proc) -> true,
                name -> {});
        assertEquals(0, ok);

        // Unhealthy / dead daemon unregisters and returns 1
        StringBuilder unregistered = new StringBuilder();
        int fail = WebCommand.waitForDaemonReady(
                "test-web-8081",
                8081,
                temp.toFile(),
                "kompile web stop --app chat-harness",
                exited,
                (port, timeout, proc) -> false,
                unregistered::append);
        assertEquals(1, fail);
        assertEquals("test-web-8081", unregistered.toString());
    }

    @Test
    void serviceManagerDetachCommandUsesSetsidOnLinuxWhenAvailable() {
        java.util.List<String> cmd = java.util.List.of("java", "-jar", "app.jar");
        java.util.List<String> detached = ai.kompile.cli.main.manage.ServiceManager.detachCommandIfSupported(cmd);
        boolean linux = System.getProperty("os.name", "").toLowerCase().contains("linux");
        boolean hasSetsid = new java.io.File("/usr/bin/setsid").canExecute()
                || new java.io.File("/bin/setsid").canExecute();
        if (linux && hasSetsid) {
            assertTrue(detached.get(0).endsWith("/setsid"), "Expected setsid prefix on Linux: " + detached);
            assertEquals(cmd, detached.subList(1, detached.size()));
            // Idempotent if already prefixed
            assertEquals(detached, ai.kompile.cli.main.manage.ServiceManager.detachCommandIfSupported(detached));
        } else {
            assertEquals(cmd, detached);
        }
    }

    @Test
    void httpsOptionDocumentsParsesAndGeneratesPkcs12Keystore(@TempDir Path tempHome) throws Exception {
        for (String[] args : new String[][]{{"--help"}, {"start", "--help"}}) {
            CommandLine cmd = new CommandLine(new WebCommand());
            StringWriter out = new StringWriter();
            cmd.setOut(new PrintWriter(out));
            assertEquals(0, cmd.execute(args));
            String help = out.toString();
            assertTrue(help.contains("--https"), "Help must document --https:\n" + help);
            assertTrue(help.contains("--tls"), "Help must document --tls:\n" + help);
        }

        WebCommand root = new WebCommand();
        new CommandLine(root).parseArgs("--https", "--no-open", "--tls-cert", "/tmp/cert.pem", "--tls-key", "/tmp/key.pem");
        assertTrue(root.isHttps());

        WebCommand.StartCommand start = new WebCommand.StartCommand();
        new CommandLine(start).parseArgs("--tls-cert", "/tmp/cert.pem", "--tls-key", "/tmp/key.pem", "--app", "chat-harness");
        assertTrue(start.isHttps());

        WebCommand.WebTlsConfig tls = WebCommand.ensureWebTlsKeystore(tempHome.toFile(), false);
        assertTrue(Files.isRegularFile(tls.keystorePath()));
        assertTrue(Files.size(tls.keystorePath()) > 512L);
        assertEquals(WebCommand.WEB_TLS_KEY_ALIAS, tls.alias());
        assertNotNull(tls.caCertPath());
        assertTrue(Files.isRegularFile(tls.caCertPath()));

        CommandLine trustCmd = new CommandLine(new WebCommand());
        StringWriter trustOut = new StringWriter();
        trustCmd.setOut(new PrintWriter(trustOut));
        assertEquals(0, trustCmd.execute("trust-ca", "--help"));
        assertTrue(trustOut.toString().contains("--regen"));

        List<String> sslArgs = WebCommand.buildTlsAppArgs(tls);
        assertTrue(sslArgs.contains("--server.ssl.enabled=true"));
        assertTrue(sslArgs.contains("--server.ssl.key-store=" + tls.keystorePath().toAbsolutePath()));
        assertTrue(sslArgs.contains("--server.ssl.key-store-type=PKCS12"));
        assertTrue(sslArgs.contains("--server.ssl.key-alias=" + WebCommand.WEB_TLS_KEY_ALIAS));
    }

    @Test
    void zeroCertConnectTrustBrowserAndAcmeDomainOptionsParse(@TempDir Path tempHome) throws Exception {
        for (String[] args : new String[][]{{"connect", "--help"}, {"trust-browser", "--help"}}) {
            CommandLine cmd = new CommandLine(new WebCommand());
            StringWriter out = new StringWriter();
            cmd.setOut(new PrintWriter(out));
            assertEquals(0, cmd.execute(args));
        }

        WebCommand acmeRoot = new WebCommand();
        new CommandLine(acmeRoot).parseArgs(
                "--acme-domain", "spark.example.com",
                "--acme-dns", "cloudflare",
                "--acme-staging",
                "--port", "443",
                "--http-redirect-port", "80");
        assertTrue(acmeRoot.isHttps());

        WebCommand.StartCommand acmeStart = new WebCommand.StartCommand();
        new CommandLine(acmeStart).parseArgs(
                "--acme-domain", "spark.example.com",
                "--acme-dns-cmd", "/usr/local/bin/dns-hook",
                "--http-redirect-port", "80");
        assertTrue(acmeStart.isHttps());

        WebCommand directRoot = new WebCommand();
        new CommandLine(directRoot).parseArgs("--direct", "--direct-broker-url", "https://direct-dns.getkompile.com");
        assertTrue(directRoot.isHttps());

        WebCommand.StartCommand directStart = new WebCommand.StartCommand();
        new CommandLine(directStart).parseArgs("--direct");
        assertTrue(directStart.isHttps());

        WebCommand.WebTlsConfig acmeTls = new WebCommand.WebTlsConfig(
                tempHome.resolve("acme.p12"),
                "pw",
                "kompile-web",
                "spark.example.com",
                false,
                TlsMode.ACME_LETS_ENCRYPT,
                null,
                null);
        List<String> acmeArgs = WebCommand.buildTlsAppArgs(acmeTls, 10443, 80);
        assertTrue(acmeArgs.contains("--kompile.web.http-redirect-port=80"));
        assertTrue(acmeArgs.contains("--kompile.web.hsts-enabled=true"));
        assertTrue(acmeArgs.contains("--kompile.web.loopback-http-port=10443"));

        var target = WebCommand.ConnectCommand.resolveTarget(tempHome, "192.168.1.174:8081", 8081);
        assertNotNull(target);
        assertEquals("192.168.1.174", target.host());
        assertEquals(8081, target.port());
    }
}
