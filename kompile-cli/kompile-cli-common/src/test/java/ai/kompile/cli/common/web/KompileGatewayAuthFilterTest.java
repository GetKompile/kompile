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
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KompileGatewayAuthFilterTest {

    @Test
    void directLanAndLoopbackRequestsBypassGatewayAuth() throws Exception {
        KompileGatewayAuthFilter filter = new KompileGatewayAuthFilter("secret-test-token");
        for (String host : new String[]{"localhost:8081", "fedora.localhost:18081", "127.0.0.1:8081",
                "192.168.1.194:8081", "10.0.0.5:8081", "172.16.1.9:8081", "100.76.202.79:8081",
                "fedora.local:8081", "fedora.tail883e56.ts.net:8081", "thinkstationpgx-05fc.tail883e56.ts.net:8081"}) {
            HttpServletRequest req = fakeRequest("GET", "/", Map.of("host", host), Map.of(), null);
            ResponseCapture cap = new ResponseCapture();
            AtomicBoolean passed = new AtomicBoolean(false);
            filter.doFilter(req, cap.proxy(), (r, s) -> passed.set(true));
            assertTrue(passed.get(), "Direct local/LAN/Tailscale request should bypass gateway auth: " + host);
        }

        // Tailscale Serve proxied requests carry X-Forwarded-For / X-Forwarded-Host for *.ts.net without CF headers
        HttpServletRequest tsServe = fakeRequest("GET", "/api/setup/status",
                Map.of("host", "127.0.0.1:8081",
                        "x-forwarded-host", "fedora.tail883e56.ts.net",
                        "x-forwarded-for", "100.125.212.58",
                        "x-forwarded-proto", "https"),
                Map.of(), null);
        ResponseCapture tsCap = new ResponseCapture();
        AtomicBoolean tsPassed = new AtomicBoolean(false);
        filter.doFilter(tsServe, tsCap.proxy(), (r, s) -> tsPassed.set(true));
        assertTrue(tsPassed.get(), "Tailscale Serve *.ts.net request should bypass public gateway auth");
    }

    @Test
    void cloudflareTunneledApiRequestWithoutAuthGets401() throws Exception {
        KompileGatewayAuthFilter filter = new KompileGatewayAuthFilter("secret-test-token");
        HttpServletRequest req = fakeRequest(
                "GET", "/api/setup/status",
                Map.of("host", "fedora.getkompile.com", "cf-connecting-ip", "203.0.113.5", "x-forwarded-proto", "https"),
                Map.of(), null);
        ResponseCapture cap = new ResponseCapture();
        AtomicBoolean passed = new AtomicBoolean(false);

        filter.doFilter(req, cap.proxy(), (r, s) -> passed.set(true));
        assertFalse(passed.get());
        assertEquals(401, cap.status.get());
        assertTrue(cap.body.toString().contains("gateway_auth_required"));
    }

    @Test
    void cloudflareTunneledBrowserRequestRedirectsToLoginAndCookieUnlocks() throws Exception {
        KompileGatewayAuthFilter filter = new KompileGatewayAuthFilter("secret-test-token");
        HttpServletRequest unauth = fakeRequest(
                "GET", "/",
                Map.of("host", "fedora.getkompile.com", "cf-ray", "abc123", "accept", "text/html"),
                Map.of(), null);
        ResponseCapture cap1 = new ResponseCapture();
        AtomicBoolean passed1 = new AtomicBoolean(false);
        filter.doFilter(unauth, cap1.proxy(), (r, s) -> passed1.set(true));
        assertFalse(passed1.get());
        assertEquals(307, cap1.status.get());
        assertTrue(cap1.header("Location").startsWith("/_kompile/gateway-login?next="));

        // Login POST issues HttpOnly Secure cookie
        HttpServletRequest loginPost = fakeRequest(
                "POST", KompileGatewayAuthFilter.LOGIN_PATH,
                Map.of("host", "fedora.getkompile.com", "x-forwarded-proto", "https"),
                Map.of("token", "secret-test-token", "next", "/"), null);
        ResponseCapture cap2 = new ResponseCapture();
        filter.doFilter(loginPost, cap2.proxy(), (r, s) -> {});
        assertEquals(303, cap2.status.get());
        assertEquals("/", cap2.header("Location"));
        String setCookie = cap2.setCookies.get(0);
        assertTrue(setCookie.contains("HttpOnly") && setCookie.contains("Secure"));
        String cookieVal = setCookie.substring(
                (KompileGatewayAuthFilter.SESSION_COOKIE_NAME + "=").length(),
                setCookie.indexOf(';'));

        // Subsequent tunneled request with cookie passes straight through
        HttpServletRequest authed = fakeRequest(
                "GET", "/api/setup/status",
                Map.of("host", "fedora.getkompile.com", "cf-connecting-ip", "203.0.113.5"),
                Map.of(), new Cookie[]{new Cookie(KompileGatewayAuthFilter.SESSION_COOKIE_NAME, cookieVal)});
        ResponseCapture cap3 = new ResponseCapture();
        AtomicBoolean passed3 = new AtomicBoolean(false);
        filter.doFilter(authed, cap3.proxy(), (r, s) -> passed3.set(true));
        assertTrue(passed3.get());
    }

    @Test
    void bearerTokenUnlocksGatewayRequest() throws Exception {
        KompileGatewayAuthFilter filter = new KompileGatewayAuthFilter("secret-test-token");
        HttpServletRequest req = fakeRequest(
                "GET", "/api/setup/status",
                Map.of("host", "fedora.getkompile.com", "cf-connecting-ip", "203.0.113.5",
                        "authorization", "Bearer secret-test-token"),
                Map.of(), null);
        ResponseCapture cap = new ResponseCapture();
        AtomicBoolean passed = new AtomicBoolean(false);
        filter.doFilter(req, cap.proxy(), (r, s) -> passed.set(true));
        assertTrue(passed.get());
    }

    private static HttpServletRequest fakeRequest(
            String method, String uri, Map<String, String> headers, Map<String, String> params, Cookie[] cookies) {
        return (HttpServletRequest) Proxy.newProxyInstance(
                HttpServletRequest.class.getClassLoader(),
                new Class<?>[]{HttpServletRequest.class},
                (proxy, m, args) -> switch (m.getName()) {
                    case "getMethod" -> method;
                    case "getScheme" -> "http";
                    case "isSecure" -> false;
                    case "getRequestURI" -> uri;
                    case "getQueryString" -> null;
                    case "getServerName" -> headers.getOrDefault("host", "localhost");
                    case "getHeader" -> headers.get(String.valueOf(args[0]).toLowerCase(Locale.ROOT));
                    case "getParameter" -> params.get(String.valueOf(args[0]));
                    case "getCookies" -> cookies;
                    default -> null;
                });
    }

    private static final class ResponseCapture {
        final AtomicInteger status = new AtomicInteger(200);
        final Map<String, String> headers = new HashMap<>();
        final List<String> setCookies = new ArrayList<>();
        final StringWriter body = new StringWriter();

        HttpServletResponse proxy() {
            return (HttpServletResponse) Proxy.newProxyInstance(
                    HttpServletResponse.class.getClassLoader(),
                    new Class<?>[]{HttpServletResponse.class},
                    (proxy, m, args) -> {
                        switch (m.getName()) {
                            case "setStatus" -> status.set((Integer) args[0]);
                            case "setHeader" -> headers.put(String.valueOf(args[0]).toLowerCase(Locale.ROOT), String.valueOf(args[1]));
                            case "addHeader" -> {
                                String k = String.valueOf(args[0]).toLowerCase(Locale.ROOT);
                                if ("set-cookie".equals(k)) {
                                    setCookies.add(String.valueOf(args[1]));
                                } else {
                                    headers.put(k, String.valueOf(args[1]));
                                }
                            }
                            case "getWriter" -> {
                                return new PrintWriter(body);
                            }
                            default -> {
                            }
                        }
                        return null;
                    });
        }

        String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }
    }
}
