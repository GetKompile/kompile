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

import ai.kompile.cli.common.gc.SessionTmpPaths;
import org.apache.catalina.connector.Connector;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.core.env.Environment;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Keeps embedded Tomcat's {@code basedir} and {@code docBase} out of the OS temp directory
 * ({@code /tmp}) and manages their full lifecycle under {@code ~/.kompile/tmp/tomcat}.
 *
 * <p>Why Spring Boot leaks {@code tomcat.*} and {@code tomcat-docbase.*} into {@code /tmp} by
 * default:
 * <ul>
 *   <li>When {@code server.tomcat.basedir} is unset, {@link TomcatServletWebServerFactory} calls
 *       {@code Files.createTempDirectory("tomcat." + port + ".")} in {@code java.io.tmpdir} and
 *       registers {@code File.deleteOnExit()}. Because Tomcat creates {@code work/Tomcat/...}
 *       inside it and never recursively deletes {@code baseDir}, {@code deleteOnExit()} always
 *       fails silently on the non-empty directory.</li>
 *   <li>Even when {@code server.tomcat.basedir} IS set, executable JARs and native images have
 *       no filesystem document root, so {@code prepareContext()} still calls
 *       {@code createTempDir("tomcat-docbase")} in {@code java.io.tmpdir}.</li>
 *   <li>Kompile's {@code Nd4jCleanupAndExitHandler} calls {@code Runtime.getRuntime().halt(0)}
 *       during {@code @PreDestroy}, which bypasses JVM {@code deleteOnExit()} hooks completely.</li>
 * </ul>
 *
 * <p>This auto-configuration runs in every Kompile Spring Boot servlet application:
 * <ol>
 *   <li>Sweeps dead-PID leftovers under {@code ~/.kompile/tmp/tomcat} on startup.</li>
 *   <li>Assigns a per-process, per-context directory ({@code <app>-pid<pid>-<seq>}) as Tomcat's
 *       {@code baseDirectory} (unless {@code server.tomcat.basedir} was explicitly configured)
 *       and an empty {@code docbase/} inside it as {@code documentRoot}, so Spring Boot never
 *       calls {@code createTempDir("tomcat")} or {@code createTempDir("tomcat-docbase")}.</li>
 *   <li>Implements {@link SmartLifecycle} at phase {@code 0} — strictly after Spring Boot's
 *       {@code WebServerStartStopLifecycle} (phase {@code Integer.MAX_VALUE - 2048}) has stopped
 *       Tomcat, and strictly before {@code @PreDestroy} beans (including
 *       {@code Nd4jCleanupAndExitHandler.halt(0)}) execute — recursively deleting the owned
 *       directory on normal shutdown.</li>
 * </ol>
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnClass(
        value = TomcatServletWebServerFactory.class,
        name = "org.apache.catalina.startup.Tomcat")
public class KompileTomcatAutoConfiguration {

    /** Optional override for the managed Tomcat tmp root (primarily for isolated tests). */
    public static final String TOMCAT_TMP_ROOT_PROPERTY = "kompile.tomcat.tmp-root";

    /**
     * Optional loopback-only plain-HTTP companion port when {@code server.ssl.enabled=true}.
     * Binds strictly to {@code 127.0.0.1} so local browsers can access {@code http://localhost:<port>}
     * as a WebGPU Secure Context with zero TLS certificate warnings while remote LAN/Tailscale
     * clients use the primary HTTPS port.
     */
    public static final String LOOPBACK_HTTP_PORT_PROPERTY = "kompile.web.loopback-http-port";

    @Bean
    @ConditionalOnMissingBean
    public KompileTomcatLifecycleManager kompileTomcatLifecycleManager(Environment environment) {
        return new KompileTomcatLifecycleManager(environment);
    }

    public static final class KompileTomcatLifecycleManager
            implements WebServerFactoryCustomizer<TomcatServletWebServerFactory>,
            Ordered, SmartLifecycle, DisposableBean {

        private static final Logger log = LoggerFactory.getLogger(KompileTomcatLifecycleManager.class);

        private final Environment environment;
        private final AtomicReference<Path> ownedDir = new AtomicReference<>();
        private final AtomicBoolean running = new AtomicBoolean(false);

        public KompileTomcatLifecycleManager(Environment environment) {
            this.environment = environment;
        }

        @Override
        public int getOrder() {
            // Run after Spring Boot's TomcatWebServerFactoryCustomizer (order 0) so explicit
            // server.tomcat.basedir values and other customizers have already been applied.
            return Ordered.LOWEST_PRECEDENCE;
        }

        @Override
        public void customize(TomcatServletWebServerFactory factory) {
            Path tomcatRoot = resolveTomcatRoot();
            int reaped = SessionTmpPaths.sweepDeadTomcatDirs(tomcatRoot);
            if (reaped > 0) {
                log.debug("Cleaned up {} orphaned Tomcat temp director{} under {}",
                        reaped, reaped == 1 ? "y" : "ies", tomcatRoot);
            }

            String appName = environment.getProperty("spring.application.name", "kompile-app");
            String explicitBaseDir = environment.getProperty("server.tomcat.basedir");
            boolean hasExplicitBaseDir = explicitBaseDir != null && !explicitBaseDir.isBlank();

            try {
                if (!hasExplicitBaseDir) {
                    Path instanceDir = SessionTmpPaths.createTomcatInstanceDir(tomcatRoot, appName);
                    factory.setBaseDirectory(instanceDir.toFile());
                    if (factory.getDocumentRoot() == null) {
                        Path docBase = Files.createDirectories(instanceDir.resolve("docbase"));
                        factory.setDocumentRoot(docBase.toFile());
                    }
                    registerOwnedDir(instanceDir);
                    log.debug("Configured embedded Tomcat basedir under Kompile tmp: {}", instanceDir);
                } else if (factory.getDocumentRoot() == null) {
                    // Explicit server.tomcat.basedir is respected untouched, but Spring Boot would
                    // still create tomcat-docbase.<port>.* in java.io.tmpdir unless documentRoot is set.
                    Path docBase = SessionTmpPaths.createTomcatInstanceDir(tomcatRoot, appName + "-docbase");
                    factory.setDocumentRoot(docBase.toFile());
                    registerOwnedDir(docBase);
                    log.debug("Configured embedded Tomcat docBase under Kompile tmp: {}", docBase);
                }
            } catch (IOException e) {
                log.warn("Failed to prepare Kompile Tomcat temp directory under {}: {}",
                        tomcatRoot, e.getMessage());
            }

            configureOptionalLoopbackHttpConnector(factory);
        }

        private void configureOptionalLoopbackHttpConnector(TomcatServletWebServerFactory factory) {
            boolean sslEnabled = Boolean.parseBoolean(environment.getProperty("server.ssl.enabled", "false"));
            if (!sslEnabled) {
                return;
            }
            int loopbackPort = environment.getProperty(LOOPBACK_HTTP_PORT_PROPERTY, Integer.class, 0);
            if (loopbackPort <= 0 || loopbackPort > 65_535) {
                return;
            }
            if (!isLoopbackPortAvailable(loopbackPort)) {
                log.warn("Loopback HTTP companion port 127.0.0.1:{} is already in use; continuing with HTTPS only.",
                        loopbackPort);
                return;
            }
            Connector connector = new Connector(TomcatServletWebServerFactory.DEFAULT_PROTOCOL);
            connector.setScheme("http");
            connector.setSecure(false);
            connector.setPort(loopbackPort);
            connector.setProperty("address", "127.0.0.1");
            factory.addAdditionalTomcatConnectors(connector);
            log.info("Enabled zero-warning loopback HTTP companion connector on http://127.0.0.1:{}", loopbackPort);
        }

        private static boolean isLoopbackPortAvailable(int port) {
            try (ServerSocket socket = new ServerSocket()) {
                socket.setReuseAddress(true);
                socket.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port));
                return true;
            } catch (IOException ignored) {
                return false;
            }
        }

        /** Visible for tests inspecting the directory owned by this context. */
        public Path ownedDirectory() {
            return ownedDir.get();
        }

        private void registerOwnedDir(Path dir) {
            Path previous = ownedDir.getAndSet(dir);
            if (previous != null && !previous.equals(dir)) {
                SessionTmpPaths.deleteRecursivelyQuietly(previous);
            }
        }

        private Path resolveTomcatRoot() {
            String override = environment.getProperty(TOMCAT_TMP_ROOT_PROPERTY);
            if (override != null && !override.isBlank()) {
                return Path.of(override).toAbsolutePath().normalize();
            }
            return SessionTmpPaths.kompileTomcatTmpRoot().toAbsolutePath().normalize();
        }

        @Override
        public void start() {
            running.set(true);
        }

        @Override
        public void stop() {
            if (running.compareAndSet(true, false)) {
                cleanupOwnedDirectory();
            }
        }

        @Override
        public boolean isRunning() {
            return running.get();
        }

        @Override
        public int getPhase() {
            // WebServerStartStopLifecycle stops at phase Integer.MAX_VALUE - 2048.
            // Phase 0 runs strictly after Tomcat has stopped and strictly before @PreDestroy
            // beans (including Nd4jCleanupAndExitHandler.halt(0)) execute.
            return 0;
        }

        @Override
        public void destroy() {
            // Fallback for contexts that fail before SmartLifecycle.start() runs.
            cleanupOwnedDirectory();
        }

        private void cleanupOwnedDirectory() {
            Path dir = ownedDir.getAndSet(null);
            if (dir != null) {
                SessionTmpPaths.deleteRecursivelyQuietly(dir);
            }
        }
    }
}
