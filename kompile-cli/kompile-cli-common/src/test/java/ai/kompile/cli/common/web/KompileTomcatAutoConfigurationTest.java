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
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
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
}
