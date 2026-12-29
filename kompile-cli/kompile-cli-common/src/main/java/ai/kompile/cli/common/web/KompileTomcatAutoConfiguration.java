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
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.connector.Connector;
import org.apache.tomcat.util.net.SSLHostConfig;
import org.apache.tomcat.util.net.SSLHostConfigCertificate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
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
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntSupplier;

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
    public static final String LOOPBACK_HTTP_PORT_PROPERTY = WebTlsKeystoreManager.LOOPBACK_HTTP_PORT_PROPERTY;

    /**
     * Optional public HTTP redirect port (e.g. {@code 80}) when {@code server.ssl.enabled=true}.
     * Every plain-HTTP request on this port receives a {@code 308 Permanent Redirect} to the
     * primary HTTPS port so users can type a bare hostname with no scheme or port.
     */
    public static final String HTTP_REDIRECT_PORT_PROPERTY = WebTlsKeystoreManager.HTTP_REDIRECT_PORT_PROPERTY;

    /** Enables {@code Strict-Transport-Security} on HTTPS responses (enabled for browser-trusted certs). */
    public static final String HSTS_ENABLED_PROPERTY = WebTlsKeystoreManager.HSTS_ENABLED_PROPERTY;

    @Bean
    @ConditionalOnMissingBean
    public KompileTomcatLifecycleManager kompileTomcatLifecycleManager(Environment environment) {
        return new KompileTomcatLifecycleManager(environment);
    }

    @Bean
    @ConditionalOnMissingBean(name = "kompileGatewayAuthFilter")
    public FilterRegistrationBean<Filter> kompileGatewayAuthFilter(Environment environment) {
        String token = resolveGatewayAuthToken(environment);
        FilterRegistrationBean<Filter> reg = new FilterRegistrationBean<>();
        if (token != null && !token.isBlank()) {
            reg.setFilter(new KompileGatewayAuthFilter(token));
            reg.setEnabled(true);
        } else {
            reg.setFilter((request, response, chain) -> chain.doFilter(request, response));
            reg.setEnabled(false);
        }
        reg.addUrlPatterns("/*");
        reg.setOrder(Ordered.HIGHEST_PRECEDENCE + 3);
        return reg;
    }

    private static String resolveGatewayAuthToken(Environment environment) {
        String configured = environment.getProperty(KompileGatewayAuthFilter.GATEWAY_TOKEN_PROPERTY);
        if (configured != null && !configured.isBlank()) {
            return configured.trim();
        }
        String envVal = System.getenv(KompileGatewayAuthFilter.GATEWAY_TOKEN_ENV);
        if (envVal != null && !envVal.isBlank()) {
            return envVal.trim();
        }
        String distHome = environment.getProperty("kompile.dist.home", System.getProperty("kompile.dist.home", ""));
        Path homeDir = !distHome.isBlank()
                ? Path.of(distHome)
                : Path.of(System.getProperty("user.home", "."), ".kompile");
        Path tokenFile = WebTlsKeystoreManager.certsDir(homeDir)
                .resolve(KompileGatewayAuthFilter.GATEWAY_TOKEN_FILENAME);
        if (Files.isRegularFile(tokenFile)) {
            try {
                String content = Files.readString(tokenFile).trim();
                if (!content.isBlank()) {
                    return content;
                }
            } catch (IOException ignored) {
                // Fall through if unreadable
            }
        }
        return null;
    }

    @Bean
    @ConditionalOnMissingBean(name = "kompileHttpRedirectAndHstsFilter")
    public FilterRegistrationBean<Filter> kompileHttpRedirectAndHstsFilter(
            Environment environment,
            KompileTomcatLifecycleManager lifecycleManager) {
        boolean primarySsl = Boolean.parseBoolean(environment.getProperty("server.ssl.enabled", "false"));
        int configuredHttpsPort = environment.getProperty("server.port", Integer.class, 8080);
        int httpRedirectPort = resolveHttpRedirectPort(environment, primarySsl, configuredHttpsPort);
        boolean hstsEnabled = Boolean.parseBoolean(environment.getProperty(HSTS_ENABLED_PROPERTY, "false"));
        FilterRegistrationBean<Filter> reg = new FilterRegistrationBean<>();
        reg.setFilter(new HttpRedirectAndHstsFilter(
                httpRedirectPort,
                () -> lifecycleManager.resolvePrimaryPort(configuredHttpsPort),
                hstsEnabled));
        reg.addUrlPatterns("/*");
        reg.setOrder(Ordered.HIGHEST_PRECEDENCE + 4);
        reg.setEnabled(primarySsl && (httpRedirectPort > 0 || hstsEnabled));
        return reg;
    }

    static int resolveHttpRedirectPort(Environment environment, boolean primarySsl, int httpsPort) {
        if (!primarySsl) {
            return 0;
        }
        Integer configured = environment.getProperty(HTTP_REDIRECT_PORT_PROPERTY, Integer.class);
        if (configured != null) {
            return (configured > 0 && configured <= 65_535 && configured != httpsPort) ? configured : 0;
        }
        return httpsPort == 443 ? 80 : 0;
    }

    @Bean
    @ConditionalOnMissingBean(name = "kompileRemoteHttpsRedirectFilter")
    public FilterRegistrationBean<Filter> kompileRemoteHttpsRedirectFilter(Environment environment) {
        boolean primarySsl = Boolean.parseBoolean(environment.getProperty("server.ssl.enabled", "false"));
        int companionHttpsPort = environment.getProperty(
                WebTlsKeystoreManager.COMPANION_HTTPS_PORT_PROPERTY, Integer.class, 0);
        boolean redirectEnabled = Boolean.parseBoolean(
                environment.getProperty(WebTlsKeystoreManager.COMPANION_HTTPS_REDIRECT_PROPERTY, "false"));
        boolean productMode = Boolean.parseBoolean(
                environment.getProperty("kompile.product-chat.enabled", "false"));
        FilterRegistrationBean<Filter> reg = new FilterRegistrationBean<>();
        reg.setFilter(new RemoteHttpsRedirectFilter(companionHttpsPort));
        reg.addUrlPatterns("/*");
        reg.setOrder(Ordered.HIGHEST_PRECEDENCE + 5);
        reg.setEnabled(!primarySsl && !productMode && redirectEnabled && companionHttpsPort > 0 && companionHttpsPort <= 65_535);
        return reg;
    }

    /**
     * Redirects remote (non-loopback) plain-HTTP {@code GET}/{@code HEAD} browser requests to the
     * companion HTTPS port so LAN/Tailscale clients automatically land on a WebGPU Secure Context,
     * while local {@code http://localhost:<port>} requests stay zero-warning plain HTTP and
     * {@code /tls/*} CA installer downloads remain reachable over HTTP for bootstrap scripts.
     */
    static final class RemoteHttpsRedirectFilter implements Filter {
        private static final String TLS_PATH_PREFIX = "/api/agents/chat/sources/local-models/web-runner/tls/";
        private final int httpsPort;

        RemoteHttpsRedirectFilter(int httpsPort) {
            this.httpsPort = httpsPort;
        }

        @Override
        public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                throws IOException, ServletException {
            if (!(request instanceof HttpServletRequest req) || !(response instanceof HttpServletResponse res)) {
                chain.doFilter(request, response);
                return;
            }
            if (shouldRedirectToHttps(req)) {
                String host = extractRequestHost(req);
                if (host != null && !host.isBlank()) {
                    String formattedHost = host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
                    StringBuilder target = new StringBuilder();
                    target.append("https://").append(formattedHost);
                    if (httpsPort != 443) {
                        target.append(':').append(httpsPort);
                    }
                    String uri = req.getRequestURI();
                    target.append(uri == null || uri.isEmpty() ? "/" : uri);
                    String query = req.getQueryString();
                    if (query != null && !query.isEmpty()) {
                        target.append('?').append(query);
                    }
                    res.setStatus(HttpServletResponse.SC_TEMPORARY_REDIRECT);
                    res.setHeader("Location", target.toString());
                    res.setHeader("Cache-Control", "no-store");
                    return;
                }
            }
            chain.doFilter(request, response);
        }

        boolean shouldRedirectToHttps(HttpServletRequest req) {
            if (httpsPort <= 0 || httpsPort > 65_535) {
                return false;
            }
            if (req.isSecure() || "https".equalsIgnoreCase(req.getScheme())) {
                return false;
            }
            String forwardedProto = req.getHeader("X-Forwarded-Proto");
            if (forwardedProto != null && forwardedProto.toLowerCase(Locale.ROOT).startsWith("https")) {
                return false;
            }
            String method = req.getMethod();
            if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) {
                return false;
            }
            String uri = req.getRequestURI();
            if (uri != null && (uri.startsWith(TLS_PATH_PREFIX)
                    || "/actuator/health".equals(uri)
                    || "/api/setup/status".equals(uri))) {
                return false;
            }
            String host = extractRequestHost(req);
            return host != null
                    && !host.isBlank()
                    && !isLoopbackHost(host)
                    && !isIpLiteralOrMdnsHost(host);
        }

        static String extractRequestHost(HttpServletRequest req) {
            String hostHeader = req.getHeader("Host");
            if (hostHeader != null && !hostHeader.isBlank()) {
                String trimmed = hostHeader.trim();
                if (trimmed.startsWith("[")) {
                    int end = trimmed.indexOf(']');
                    if (end > 0) {
                        return trimmed.substring(1, end);
                    }
                }
                int colon = trimmed.indexOf(':');
                return colon >= 0 ? trimmed.substring(0, colon) : trimmed;
            }
            return req.getServerName();
        }

        private static boolean isIpLiteralOrMdnsHost(String host) {
            String lower = host.trim().toLowerCase(Locale.ROOT);
            if (lower.startsWith("[") && lower.endsWith("]")) {
                lower = lower.substring(1, lower.length() - 1);
            }
            if (lower.isEmpty()) {
                return false;
            }
            if (lower.indexOf(':') >= 0) {
                return true;
            }
            if (lower.endsWith(".local")) {
                return true;
            }
            boolean hasDot = false;
            for (int i = 0; i < lower.length(); i++) {
                char c = lower.charAt(i);
                if (c == '.') {
                    hasDot = true;
                } else if (c < '0' || c > '9') {
                    return false;
                }
            }
            return hasDot;
        }

        private static boolean isLoopbackHost(String host) {
            String lower = host.trim().toLowerCase(Locale.ROOT);
            if (lower.startsWith("[") && lower.endsWith("]")) {
                lower = lower.substring(1, lower.length() - 1);
            }
            return "localhost".equals(lower)
                    || lower.endsWith(".localhost")
                    || "127.0.0.1".equals(lower)
                    || "::1".equals(lower)
                    || "0:0:0:0:0:0:0:1".equals(lower);
        }
    }

    /**
     * Redirects plain-HTTP traffic arriving on the configured HTTP redirect port (for example port
     * {@code 80}) to the primary HTTPS port using {@code 308 Permanent Redirect}, and adds
     * {@code Strict-Transport-Security} to HTTPS responses when enabled for browser-trusted certs.
     */
    static final class HttpRedirectAndHstsFilter implements Filter {
        private static final int SC_PERMANENT_REDIRECT = 308;
        private static final String HSTS_VALUE = "max-age=31536000";

        private final int httpRedirectPort;
        private final IntSupplier httpsPortSupplier;
        private final boolean hstsEnabled;

        HttpRedirectAndHstsFilter(int httpRedirectPort, IntSupplier httpsPortSupplier, boolean hstsEnabled) {
            this.httpRedirectPort = httpRedirectPort;
            this.httpsPortSupplier = httpsPortSupplier;
            this.hstsEnabled = hstsEnabled;
        }

        @Override
        public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                throws IOException, ServletException {
            if (!(request instanceof HttpServletRequest req) || !(response instanceof HttpServletResponse res)) {
                chain.doFilter(request, response);
                return;
            }
            boolean secure = req.isSecure()
                    || "https".equalsIgnoreCase(req.getScheme())
                    || isForwardedHttps(req);
            if (!secure && httpRedirectPort > 0 && req.getLocalPort() == httpRedirectPort) {
                String host = RemoteHttpsRedirectFilter.extractRequestHost(req);
                if (host != null && !host.isBlank()) {
                    String formattedHost = host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
                    int targetHttpsPort = httpsPortSupplier.getAsInt();
                    StringBuilder target = new StringBuilder();
                    target.append("https://").append(formattedHost);
                    if (targetHttpsPort > 0 && targetHttpsPort != 443) {
                        target.append(':').append(targetHttpsPort);
                    }
                    String uri = req.getRequestURI();
                    target.append(uri == null || uri.isEmpty() ? "/" : uri);
                    String query = req.getQueryString();
                    if (query != null && !query.isEmpty()) {
                        target.append('?').append(query);
                    }
                    res.setStatus(SC_PERMANENT_REDIRECT);
                    res.setHeader("Location", target.toString());
                    res.setHeader("Cache-Control", "no-store");
                    return;
                }
            }
            if (secure && hstsEnabled) {
                res.setHeader("Strict-Transport-Security", HSTS_VALUE);
            }
            chain.doFilter(request, response);
        }

        private static boolean isForwardedHttps(HttpServletRequest req) {
            String forwardedProto = req.getHeader("X-Forwarded-Proto");
            return forwardedProto != null && forwardedProto.toLowerCase(Locale.ROOT).startsWith("https");
        }
    }

    public static final class KompileTomcatLifecycleManager
            implements WebServerFactoryCustomizer<TomcatServletWebServerFactory>,
            Ordered, SmartLifecycle, DisposableBean {

        private static final Logger log = LoggerFactory.getLogger(KompileTomcatLifecycleManager.class);

        private final Environment environment;
        private final AtomicReference<Path> ownedDir = new AtomicReference<>();
        private final AtomicReference<Connector> primaryConnector = new AtomicReference<>();
        private final AtomicBoolean running = new AtomicBoolean(false);

        public KompileTomcatLifecycleManager(Environment environment) {
            this.environment = environment;
        }

        int resolvePrimaryPort(int configuredFallback) {
            Connector connector = primaryConnector.get();
            if (connector != null) {
                int local = connector.getLocalPort();
                if (local > 0) {
                    return local;
                }
                int port = connector.getPort();
                if (port > 0) {
                    return port;
                }
            }
            return configuredFallback;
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

            factory.addConnectorCustomizers(primaryConnector::set);
            configurePrimaryTlsAutoRedirect(factory);
            configurePrimaryDualProtocolConnector(factory);
            configureOptionalLoopbackHttpConnector(factory);
            configureOptionalHttpRedirectConnector(factory);
            configureOptionalCompanionHttpsConnector(factory);
        }

        private void configurePrimaryTlsAutoRedirect(TomcatServletWebServerFactory factory) {
            boolean sslEnabled = Boolean.parseBoolean(environment.getProperty("server.ssl.enabled", "false"));
            if (!sslEnabled) {
                return;
            }
            boolean autoRedirect = Boolean.parseBoolean(
                    environment.getProperty(WebTlsKeystoreManager.AUTO_REDIRECT_HTTP_ON_TLS_PROPERTY, "true"));
            if (!autoRedirect) {
                return;
            }
            factory.setProtocol(AutoRedirectHttp11NioProtocol.class.getName());
            log.debug("Enabled same-port HTTP->HTTPS 308 auto-redirect on primary TLS connector");
        }

        private void configurePrimaryDualProtocolConnector(TomcatServletWebServerFactory factory) {
            boolean primarySsl = Boolean.parseBoolean(environment.getProperty("server.ssl.enabled", "false"));
            if (primarySsl) {
                return;
            }
            boolean productMode = Boolean.parseBoolean(environment.getProperty("kompile.product-chat.enabled", "false"));
            if (productMode) {
                return;
            }
            boolean enabled = Boolean.parseBoolean(
                    environment.getProperty(WebTlsKeystoreManager.DUAL_PROTOCOL_PRIMARY_PROPERTY, "true"));
            if (!enabled) {
                return;
            }
            String keystoreFile = environment.getProperty(WebTlsKeystoreManager.COMPANION_HTTPS_KEYSTORE_PROPERTY, "");
            if (keystoreFile.isBlank() || !Files.isRegularFile(Path.of(keystoreFile))) {
                return;
            }
            String password = environment.getProperty(
                    WebTlsKeystoreManager.COMPANION_HTTPS_PASSWORD_PROPERTY,
                    WebTlsKeystoreManager.WEB_TLS_KEYSTORE_PASSWORD);
            String alias = environment.getProperty(
                    WebTlsKeystoreManager.COMPANION_HTTPS_ALIAS_PROPERTY,
                    WebTlsKeystoreManager.WEB_TLS_KEY_ALIAS);
            String keystoreAbsPath = Path.of(keystoreFile).toAbsolutePath().toString();
            factory.setProtocol(DualProtocolHttp11NioProtocol.class.getName());
            factory.addConnectorCustomizers(connector -> {
                connector.setProperty("SSLEnabled", "true");
                SSLHostConfig sslHostConfig = new SSLHostConfig();
                SSLHostConfigCertificate cert = new SSLHostConfigCertificate(
                        sslHostConfig, SSLHostConfigCertificate.Type.UNDEFINED);
                cert.setCertificateKeystoreFile(keystoreAbsPath);
                cert.setCertificateKeystoreType("PKCS12");
                cert.setCertificateKeystorePassword(password);
                cert.setCertificateKeyAlias(alias);
                sslHostConfig.addCertificate(cert);
                connector.addSslHostConfig(sslHostConfig);
            });
            log.info("Enabled same-port dual-protocol HTTP+HTTPS on primary connector (keystore {})", keystoreAbsPath);
        }

        private void configureOptionalHttpRedirectConnector(TomcatServletWebServerFactory factory) {
            boolean sslEnabled = Boolean.parseBoolean(environment.getProperty("server.ssl.enabled", "false"));
            int configuredHttpsPort = environment.getProperty("server.port", Integer.class, 8080);
            int redirectPort = resolveHttpRedirectPort(environment, sslEnabled, configuredHttpsPort);
            if (redirectPort <= 0 || redirectPort > 65_535) {
                return;
            }
            String serverAddr = environment.getProperty("server.address", "").trim();
            if (!isAddressPortAvailable(serverAddr, redirectPort)) {
                log.warn("HTTP redirect port {} is already in use or requires elevated privileges; continuing with HTTPS only.",
                        redirectPort);
                return;
            }
            Connector connector = new Connector(TomcatServletWebServerFactory.DEFAULT_PROTOCOL);
            connector.setScheme("http");
            connector.setSecure(false);
            connector.setPort(redirectPort);
            if (!serverAddr.isEmpty()) {
                connector.setProperty("address", serverAddr);
            }
            factory.addAdditionalTomcatConnectors(connector);
            log.info("Enabled automatic HTTP->HTTPS 308 redirect connector on port {} -> HTTPS port {}",
                    redirectPort, configuredHttpsPort);
        }

        private static boolean isAddressPortAvailable(String address, int port) {
            try (ServerSocket socket = new ServerSocket()) {
                socket.setReuseAddress(true);
                if (address == null || address.isBlank()) {
                    socket.bind(new InetSocketAddress(port));
                } else {
                    socket.bind(new InetSocketAddress(InetAddress.getByName(address), port));
                }
                return true;
            } catch (IOException ignored) {
                return false;
            }
        }

        private void configureOptionalCompanionHttpsConnector(TomcatServletWebServerFactory factory) {
            boolean primarySsl = Boolean.parseBoolean(environment.getProperty("server.ssl.enabled", "false"));
            if (primarySsl) {
                return;
            }
            boolean productMode = Boolean.parseBoolean(environment.getProperty("kompile.product-chat.enabled", "false"));
            String serverAddr = environment.getProperty("server.address", "");
            if (productMode || "127.0.0.1".equals(serverAddr.trim()) || "localhost".equalsIgnoreCase(serverAddr.trim())) {
                return;
            }
            int httpsPort = environment.getProperty(
                    WebTlsKeystoreManager.COMPANION_HTTPS_PORT_PROPERTY, Integer.class, 0);
            if (httpsPort <= 0 || httpsPort > 65_535) {
                return;
            }
            String keystoreFile = environment.getProperty(WebTlsKeystoreManager.COMPANION_HTTPS_KEYSTORE_PROPERTY, "");
            if (keystoreFile.isBlank() || !Files.isRegularFile(Path.of(keystoreFile))) {
                log.warn("Companion HTTPS keystore not found ({}); continuing with HTTP only.", keystoreFile);
                return;
            }
            if (!isAnyPortAvailable(httpsPort)) {
                log.warn("Companion HTTPS port {} is already in use; continuing with HTTP only.", httpsPort);
                return;
            }
            String password = environment.getProperty(
                    WebTlsKeystoreManager.COMPANION_HTTPS_PASSWORD_PROPERTY,
                    WebTlsKeystoreManager.WEB_TLS_KEYSTORE_PASSWORD);
            String alias = environment.getProperty(
                    WebTlsKeystoreManager.COMPANION_HTTPS_ALIAS_PROPERTY,
                    WebTlsKeystoreManager.WEB_TLS_KEY_ALIAS);
            try {
                Connector connector = new Connector(AutoRedirectHttp11NioProtocol.class.getName());
                connector.setScheme("https");
                connector.setSecure(true);
                connector.setPort(httpsPort);
                connector.setProperty("SSLEnabled", "true");
                SSLHostConfig sslHostConfig = new SSLHostConfig();
                SSLHostConfigCertificate cert = new SSLHostConfigCertificate(
                        sslHostConfig, SSLHostConfigCertificate.Type.RSA);
                cert.setCertificateKeystoreFile(Path.of(keystoreFile).toAbsolutePath().toString());
                cert.setCertificateKeystoreType("PKCS12");
                cert.setCertificateKeystorePassword(password);
                cert.setCertificateKeyAlias(alias);
                sslHostConfig.addCertificate(cert);
                connector.addSslHostConfig(sslHostConfig);
                factory.addAdditionalTomcatConnectors(connector);
                log.info("Enabled automatic companion HTTPS connector on port {} (keystore {})", httpsPort, keystoreFile);
            } catch (Exception e) {
                log.warn("Failed to configure companion HTTPS connector on port {}: {}", httpsPort, e.getMessage());
            }
        }

        private static boolean isAnyPortAvailable(int port) {
            try (ServerSocket socket = new ServerSocket()) {
                socket.setReuseAddress(true);
                socket.bind(new InetSocketAddress(port));
                return true;
            } catch (IOException ignored) {
                return false;
            }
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
