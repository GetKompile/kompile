/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.common.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KompileRemoteHttpsRedirectFilterTest {

    @Test
    void loopbackHttpRequestsPassThroughWithoutRedirect() throws Exception {
        KompileTomcatAutoConfiguration.RemoteHttpsRedirectFilter filter =
                new KompileTomcatAutoConfiguration.RemoteHttpsRedirectFilter(8443);

        for (String host : new String[]{"localhost:8081", "127.0.0.1:8081", "[::1]:8081"}) {
            HttpServletRequest req = fakeRequest("GET", "http", false, "/", null, Map.of("host", host));
            ResponseCapture cap = new ResponseCapture();
            AtomicBoolean passed = new AtomicBoolean(false);
            FilterChain chain = (r, s) -> passed.set(true);

            filter.doFilter(req, cap.proxy(), chain);
            assertTrue(passed.get(), "Loopback host must not be redirected: " + host);
            assertNull(cap.header("Location"));
        }
    }

    @Test
    void lanIpLiteralsAndMdnsHostsPassThroughWithoutRedirect() throws Exception {
        KompileTomcatAutoConfiguration.RemoteHttpsRedirectFilter filter =
                new KompileTomcatAutoConfiguration.RemoteHttpsRedirectFilter(8443);

        for (String host : new String[]{"192.168.1.194:8081", "10.0.0.5:8081", "[fd00::1]:8081", "fedora.local:8081"}) {
            HttpServletRequest req = fakeRequest("GET", "http", false, "/", null, Map.of("host", host));
            ResponseCapture cap = new ResponseCapture();
            AtomicBoolean passed = new AtomicBoolean(false);

            filter.doFilter(req, cap.proxy(), (r, s) -> passed.set(true));
            assertTrue(passed.get(), "IP literal / .local host must never redirect to mismatched HTTPS cert: " + host);
            assertNull(cap.header("Location"));
        }
    }

    @Test
    void remoteDnsHttpRequestsRedirectToCompanionHttpsWhenEnabled() throws Exception {
        KompileTomcatAutoConfiguration.RemoteHttpsRedirectFilter filter =
                new KompileTomcatAutoConfiguration.RemoteHttpsRedirectFilter(8443);

        HttpServletRequest req = fakeRequest(
                "GET", "http", false,
                "/api/agents/chat/sources/local-models/web-runner/app/",
                "model=web%2Ftest",
                Map.of("host", "fedora.direct.getkompile.com:8081"));
        ResponseCapture cap = new ResponseCapture();
        AtomicBoolean passed = new AtomicBoolean(false);

        filter.doFilter(req, cap.proxy(), (r, s) -> passed.set(true));
        assertFalse(passed.get(), "Remote DNS HTTP GET redirects to HTTPS when filter is explicitly enabled");
        assertEquals(307, cap.status.get());
        assertEquals("https://fedora.direct.getkompile.com:8443/api/agents/chat/sources/local-models/web-runner/app/?model=web%2Ftest",
                cap.header("Location"));
    }

    @Test
    void tlsBootstrapDownloadsAndAlreadySecureRequestsAreNotRedirected() throws Exception {
        KompileTomcatAutoConfiguration.RemoteHttpsRedirectFilter filter =
                new KompileTomcatAutoConfiguration.RemoteHttpsRedirectFilter(8443);

        HttpServletRequest tlsBootstrap = fakeRequest(
                "GET", "http", false,
                "/api/agents/chat/sources/local-models/web-runner/tls/install-ca.sh",
                null,
                Map.of("host", "192.168.1.194:8081"));
        ResponseCapture cap1 = new ResponseCapture();
        AtomicBoolean passed1 = new AtomicBoolean(false);
        filter.doFilter(tlsBootstrap, cap1.proxy(), (r, s) -> passed1.set(true));
        assertTrue(passed1.get(), "/tls/install-ca.sh must stay reachable over HTTP for bootstrap");

        HttpServletRequest proxied = fakeRequest(
                "GET", "http", false, "/", null,
                Map.of("host", "fedora.tail883e56.ts.net", "x-forwarded-proto", "https"));
        ResponseCapture cap2 = new ResponseCapture();
        AtomicBoolean passed2 = new AtomicBoolean(false);
        filter.doFilter(proxied, cap2.proxy(), (r, s) -> passed2.set(true));
        assertTrue(passed2.get(), "Reverse-proxied HTTPS must not redirect");
    }

    private static HttpServletRequest fakeRequest(
            String method, String scheme, boolean secure, String uri, String query, Map<String, String> headers) {
        return (HttpServletRequest) Proxy.newProxyInstance(
                HttpServletRequest.class.getClassLoader(),
                new Class<?>[]{HttpServletRequest.class},
                (proxy, m, args) -> switch (m.getName()) {
                    case "getMethod" -> method;
                    case "getScheme" -> scheme;
                    case "isSecure" -> secure;
                    case "getRequestURI" -> uri;
                    case "getQueryString" -> query;
                    case "getServerName" -> headers.getOrDefault("host", "localhost");
                    case "getHeader" -> headers.get(String.valueOf(args[0]).toLowerCase(Locale.ROOT));
                    default -> null;
                });
    }

    private static final class ResponseCapture {
        final AtomicInteger status = new AtomicInteger(200);
        final Map<String, String> headers = new HashMap<>();

        HttpServletResponse proxy() {
            return (HttpServletResponse) Proxy.newProxyInstance(
                    HttpServletResponse.class.getClassLoader(),
                    new Class<?>[]{HttpServletResponse.class},
                    (proxy, m, args) -> {
                        if ("setStatus".equals(m.getName()) && args != null && args.length == 1) {
                            status.set((Integer) args[0]);
                        } else if ("setHeader".equals(m.getName()) && args != null && args.length == 2) {
                            headers.put(String.valueOf(args[0]).toLowerCase(Locale.ROOT), String.valueOf(args[1]));
                        }
                        return null;
                    });
        }

        String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }
    }
}
