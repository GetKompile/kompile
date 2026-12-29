/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.common.web;

import ai.kompile.cli.common.web.KompileTomcatAutoConfiguration.KompileTomcatLifecycleManager;
import ai.kompile.cli.common.web.WebTlsKeystoreManager.WebTlsConfig;
import jakarta.annotation.PreDestroy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpClient.Redirect;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KompileTomcatAutoConfigurationTest {

    @TempDir
    Path tempDir;

    @SpringBootApplication
    static class MinimalWebApp {
        @RestController
        static class PingController {
            @GetMapping("/ping")
            String ping() {
                return "pong";
            }

            @PostMapping("/echo")
            String echo(@RequestBody String body) {
                return "echo:" + body;
            }
        }
    }

    @SpringBootApplication
    static class PreDestroyOrderWebApp {
        static final AtomicBoolean ownedDirAlreadyDeletedInPreDestroy = new AtomicBoolean(false);

        @Bean
        PreDestroyProbe preDestroyProbe(KompileTomcatLifecycleManager manager) {
            return new PreDestroyProbe(manager);
        }

        static class PreDestroyProbe {
            private final KompileTomcatLifecycleManager manager;
            private volatile Path observedDir;

            PreDestroyProbe(KompileTomcatLifecycleManager manager) {
                this.manager = manager;
            }

            void captureOwnedDir() {
                this.observedDir = manager.ownedDirectory();
            }

            @PreDestroy
            void onPreDestroy() {
                Path dir = this.observedDir;
                ownedDirAlreadyDeletedInPreDestroy.set(dir != null && !Files.exists(dir));
            }
        }
    }

    private static Set<String> tomcatEntriesInJavaTmpDir() throws IOException {
        Path tmp = Path.of(System.getProperty("java.io.tmpdir"));
        if (!Files.isDirectory(tmp)) return Set.of();
        try (Stream<Path> entries = Files.list(tmp)) {
            return entries
                    .map(p -> p.getFileName().toString())
                    .filter(name -> name.startsWith("tomcat.") || name.startsWith("tomcat-docbase."))
                    .collect(Collectors.toSet());
        }
    }

    private static long findDeadPid() {
        for (long candidate = 999_999_999L; candidate > 900_000_000L; candidate--) {
            if (ProcessHandle.of(candidate).isEmpty()) {
                return candidate;
            }
        }
        return 999_999_999L;
    }

    private static ConfigurableApplicationContext startApp(Class<?> appClass, String... args) {
        SpringApplication app = new SpringApplication(appClass);
        app.setBannerMode(Banner.Mode.OFF);
        return app.run(args);
    }

    @Test
    void embeddedTomcatUsesKompileTmpAndDeletesDirectoryOnShutdown() throws Exception {
        Path tomcatRoot = tempDir.resolve("kompile-tomcat");
        Set<String> before = tomcatEntriesInJavaTmpDir();

        ConfigurableApplicationContext context = startApp(
                MinimalWebApp.class,
                "--server.port=0",
                "--server.address=127.0.0.1",
                "--spring.application.name=test-tomcat-lifecycle",
                "--" + KompileTomcatAutoConfiguration.TOMCAT_TMP_ROOT_PROPERTY + "=" + tomcatRoot);

        Path ownedDir;
        try {
            KompileTomcatLifecycleManager manager = context.getBean(KompileTomcatLifecycleManager.class);
            ownedDir = manager.ownedDirectory();
            assertNotNull(ownedDir, "auto-configuration must manage a Tomcat directory");
            assertEquals(tomcatRoot.toAbsolutePath().normalize(), ownedDir.getParent());
            assertTrue(ownedDir.getFileName().toString().startsWith("test-tomcat-lifecycle-pid"
                    + ProcessHandle.current().pid() + "-"), ownedDir.toString());
            assertTrue(Files.isDirectory(ownedDir.resolve("work")), "Tomcat work dir must live inside Kompile tmp");
            assertTrue(Files.isDirectory(ownedDir.resolve("docbase")), "Tomcat docBase must live inside Kompile tmp");

            int port = ((ServletWebServerApplicationContext) context).getWebServer().getPort();
            HttpResponse<String> response = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/ping")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            assertEquals("pong", response.body());

            Set<String> during = tomcatEntriesInJavaTmpDir();
            during.removeAll(before);
            assertTrue(during.isEmpty(), "No tomcat* dirs may be created in java.io.tmpdir, found: " + during);
        } finally {
            context.close();
        }

        assertFalse(Files.exists(ownedDir),
                "Managed Tomcat directory (including non-empty work/) must be deleted on context close");
    }

    @Test
    void startupSweepsDeadPidDirectoriesButPreservesLivePidDirectories() throws Exception {
        Path tomcatRoot = Files.createDirectories(tempDir.resolve("kompile-tomcat-sweep"));
        long deadPid = findDeadPid();
        Path deadDir = Files.createDirectories(tomcatRoot.resolve("crashed-app-pid" + deadPid + "-1/work/Tomcat"));
        Files.writeString(deadDir.resolve("leftover.tmp"), "stale");

        Path liveSibling = Files.createDirectories(
                tomcatRoot.resolve("live-sibling-pid" + ProcessHandle.current().pid() + "-999/work"));
        Files.writeString(liveSibling.resolve("active.tmp"), "live");

        ConfigurableApplicationContext context = startApp(
                MinimalWebApp.class,
                "--server.port=0",
                "--server.address=127.0.0.1",
                "--spring.application.name=sweeper-app",
                "--" + KompileTomcatAutoConfiguration.TOMCAT_TMP_ROOT_PROPERTY + "=" + tomcatRoot);
        try {
            assertFalse(Files.exists(tomcatRoot.resolve("crashed-app-pid" + deadPid + "-1")),
                    "Dead-PID Tomcat directory must be swept at startup");
            assertTrue(Files.isDirectory(liveSibling),
                    "Live-PID sibling Tomcat directory must never be deleted");
        } finally {
            context.close();
        }
        assertTrue(Files.isDirectory(liveSibling),
                "Live-PID sibling must remain after another context shuts down");
    }

    @Test
    void explicitServerTomcatBasedirIsRespectedAndNeverDeletedWhileDocBaseStaysOutOfOsTmp() throws Exception {
        Path tomcatRoot = tempDir.resolve("kompile-tomcat-explicit");
        Path explicitBaseDir = Files.createDirectories(tempDir.resolve("operator-basedir"));
        Set<String> before = tomcatEntriesInJavaTmpDir();

        ConfigurableApplicationContext context = startApp(
                MinimalWebApp.class,
                "--server.port=0",
                "--server.address=127.0.0.1",
                "--spring.application.name=explicit-basedir-app",
                "--server.tomcat.basedir=" + explicitBaseDir,
                "--" + KompileTomcatAutoConfiguration.TOMCAT_TMP_ROOT_PROPERTY + "=" + tomcatRoot);

        Path ownedDocBase;
        try {
            KompileTomcatLifecycleManager manager = context.getBean(KompileTomcatLifecycleManager.class);
            ownedDocBase = manager.ownedDirectory();
            assertNotNull(ownedDocBase, "docBase must still be managed when basedir is explicit");
            assertTrue(Files.isDirectory(explicitBaseDir.resolve("work")),
                    "Explicit server.tomcat.basedir must be used by Tomcat");

            Set<String> during = tomcatEntriesInJavaTmpDir();
            during.removeAll(before);
            assertTrue(during.isEmpty(), "No tomcat-docbase* dirs may leak to java.io.tmpdir, found: " + during);
        } finally {
            context.close();
        }

        assertTrue(Files.isDirectory(explicitBaseDir),
                "Operator-specified server.tomcat.basedir must never be deleted on shutdown");
        assertFalse(Files.exists(ownedDocBase),
                "Managed docBase directory must be cleaned up on shutdown");
    }

    @Test
    void cleanupRunsBeforePreDestroyBeansSoForcedHaltStillLeavesZeroLeftovers() throws Exception {
        Path tomcatRoot = tempDir.resolve("kompile-tomcat-order");
        PreDestroyOrderWebApp.ownedDirAlreadyDeletedInPreDestroy.set(false);

        ConfigurableApplicationContext context = startApp(
                PreDestroyOrderWebApp.class,
                "--server.port=0",
                "--server.address=127.0.0.1",
                "--spring.application.name=halt-order-app",
                "--" + KompileTomcatAutoConfiguration.TOMCAT_TMP_ROOT_PROPERTY + "=" + tomcatRoot);
        try {
            context.getBean(PreDestroyOrderWebApp.PreDestroyProbe.class).captureOwnedDir();
        } finally {
            context.close();
        }

        assertTrue(PreDestroyOrderWebApp.ownedDirAlreadyDeletedInPreDestroy.get(),
                "SmartLifecycle.stop() must delete Tomcat dir before @PreDestroy (Nd4jCleanupAndExitHandler.halt) runs");
    }

    @Test
    void plainHttpToHttpsPortAndRedirectPortAutoUpgradeWith308AndServeHsts() throws Exception {
        Path homeDir = tempDir.resolve("kompile-home-tls");
        Path tomcatRoot = tempDir.resolve("kompile-tomcat-tls");
        WebTlsConfig tls = WebTlsKeystoreManager.ensureWebTlsKeystore(homeDir, false);
        int httpRedirectPort;
        try (ServerSocket ss = new ServerSocket(0)) {
            httpRedirectPort = ss.getLocalPort();
        }

        ConfigurableApplicationContext context = startApp(
                MinimalWebApp.class,
                "--server.port=0",
                "--server.address=127.0.0.1",
                "--server.ssl.enabled=true",
                "--server.ssl.key-store=" + tls.keystorePath().toAbsolutePath(),
                "--server.ssl.key-store-type=PKCS12",
                "--server.ssl.key-store-password=" + tls.password(),
                "--server.ssl.key-alias=" + tls.alias(),
                "--" + KompileTomcatAutoConfiguration.HTTP_REDIRECT_PORT_PROPERTY + "=" + httpRedirectPort,
                "--" + KompileTomcatAutoConfiguration.HSTS_ENABLED_PROPERTY + "=true",
                "--spring.application.name=test-https-autoredirect",
                "--" + KompileTomcatAutoConfiguration.TOMCAT_TMP_ROOT_PROPERTY + "=" + tomcatRoot);

        try {
            int httpsPort = ((ServletWebServerApplicationContext) context).getWebServer().getPort();
            HttpClient plainClient = HttpClient.newBuilder()
                    .followRedirects(Redirect.NEVER)
                    .build();

            // 1. Plain HTTP directly hitting the HTTPS port must 308-redirect (never Tomcat 400).
            HttpResponse<String> samePortResp = plainClient.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + httpsPort + "/ping?x=1"))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(308, samePortResp.statusCode(),
                    "Plain HTTP hitting HTTPS port must return 308 instead of Tomcat 400; body=" + samePortResp.body());
            assertEquals("https://127.0.0.1:" + httpsPort + "/ping?x=1",
                    samePortResp.headers().firstValue("Location").orElse(""));

            // 2. Plain HTTP hitting the companion HTTP redirect port must also 308-redirect to HTTPS.
            HttpResponse<String> redirectPortResp = plainClient.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + httpRedirectPort + "/ping?from=http"))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(308, redirectPortResp.statusCode());
            assertEquals("https://127.0.0.1:" + httpsPort + "/ping?from=http",
                    redirectPortResp.headers().firstValue("Location").orElse(""));

            // 3. Real HTTPS request on the same port must succeed normally and emit HSTS header.
            HttpClient tlsClient = HttpClient.newBuilder()
                    .sslContext(trustAllSslContextForTest())
                    .followRedirects(Redirect.NEVER)
                    .build();
            HttpResponse<String> httpsResp = tlsClient.send(
                    HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + httpsPort + "/ping"))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, httpsResp.statusCode());
            assertEquals("pong", httpsResp.body());
            assertTrue(httpsResp.headers().firstValue("Strict-Transport-Security").orElse("")
                    .contains("max-age=31536000"));
        } finally {
            context.close();
        }
    }

    @Test
    void primaryDualProtocolServesBothPlainHttpAndHttpsOnSamePortWithoutRedirect() throws Exception {
        Path homeDir = tempDir.resolve("kompile-home-dual");
        Path tomcatRoot = tempDir.resolve("kompile-tomcat-dual");
        WebTlsConfig tls = WebTlsKeystoreManager.ensureWebTlsKeystore(homeDir, false);

        ConfigurableApplicationContext context = startApp(
                MinimalWebApp.class,
                "--server.port=0",
                "--server.address=127.0.0.1",
                "--" + WebTlsKeystoreManager.COMPANION_HTTPS_KEYSTORE_PROPERTY + "=" + tls.keystorePath().toAbsolutePath(),
                "--" + WebTlsKeystoreManager.COMPANION_HTTPS_PASSWORD_PROPERTY + "=" + tls.password(),
                "--" + WebTlsKeystoreManager.COMPANION_HTTPS_ALIAS_PROPERTY + "=" + tls.alias(),
                "--" + WebTlsKeystoreManager.COMPANION_HTTPS_REDIRECT_PROPERTY + "=false",
                "--spring.application.name=test-dual-protocol",
                "--" + KompileTomcatAutoConfiguration.TOMCAT_TMP_ROOT_PROPERTY + "=" + tomcatRoot);

        try {
            int port = ((ServletWebServerApplicationContext) context).getWebServer().getPort();
            HttpClient plainClient = HttpClient.newBuilder()
                    .followRedirects(Redirect.NEVER)
                    .build();
            HttpClient tlsClient = HttpClient.newBuilder()
                    .sslContext(trustAllSslContextForTest())
                    .followRedirects(Redirect.NEVER)
                    .build();

            // 1. Plain HTTP GET on primary port returns 200 OK directly with ZERO redirect.
            HttpResponse<String> httpGet1 = plainClient.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/ping")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, httpGet1.statusCode());
            assertEquals("pong", httpGet1.body());
            assertTrue(httpGet1.headers().firstValue("Location").isEmpty());

            // 2. Keep-alive plain HTTP POST with body on the same port succeeds.
            HttpResponse<String> httpPost = plainClient.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/echo"))
                            .POST(HttpRequest.BodyPublishers.ofString("hello-http"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, httpPost.statusCode());
            assertEquals("echo:hello-http", httpPost.body());

            // 3. Real HTTPS GET on the EXACT SAME port succeeds with zero SSL protocol errors.
            HttpResponse<String> httpsGet = tlsClient.send(
                    HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + port + "/ping")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, httpsGet.statusCode());
            assertEquals("pong", httpsGet.body());

            // 4. Real HTTPS POST with body on the exact same port succeeds.
            HttpResponse<String> httpsPost = tlsClient.send(
                    HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + port + "/echo"))
                            .POST(HttpRequest.BodyPublishers.ofString("hello-https"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, httpsPost.statusCode());
            assertEquals("echo:hello-https", httpsPost.body());
        } finally {
            context.close();
        }
    }

    @Test
    void buildHttpsRedirectResponseFormatsHostPortAndSanitizesTarget() {
        byte[] standard443 = ("GET /chat?id=7 HTTP/1.1\r\nHost: fedora.example.com:443\r\n\r\n")
                .getBytes(StandardCharsets.ISO_8859_1);
        String resp443 = new String(
                AutoRedirectHttp11NioProtocol.buildHttpsRedirectResponse(standard443, standard443.length, 443, "127.0.0.1"),
                StandardCharsets.UTF_8);
        assertTrue(resp443.startsWith("HTTP/1.1 308 Permanent Redirect\r\n"));
        assertTrue(resp443.contains("Location: https://fedora.example.com/chat?id=7\r\n"), resp443);

        byte[] openRedirectAttempt = ("GET //evil.example/phish HTTP/1.1\r\nHost: 192.168.1.194\r\n\r\n")
                .getBytes(StandardCharsets.ISO_8859_1);
        String respSanitized = new String(
                AutoRedirectHttp11NioProtocol.buildHttpsRedirectResponse(
                        openRedirectAttempt, openRedirectAttempt.length, 8081, "127.0.0.1"),
                StandardCharsets.UTF_8);
        assertTrue(respSanitized.contains("Location: https://192.168.1.194:8081/evil.example/phish\r\n"), respSanitized);
    }

    private static SSLContext trustAllSslContextForTest() throws Exception {
        TrustManager[] trustAll = new TrustManager[]{
                new X509TrustManager() {
                    @Override
                    public void checkClientTrusted(X509Certificate[] chain, String authType) {
                    }

                    @Override
                    public void checkServerTrusted(X509Certificate[] chain, String authType) {
                    }

                    @Override
                    public X509Certificate[] getAcceptedIssuers() {
                        return new X509Certificate[0];
                    }
                }
        };
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, trustAll, new SecureRandom());
        return ctx;
    }
}
