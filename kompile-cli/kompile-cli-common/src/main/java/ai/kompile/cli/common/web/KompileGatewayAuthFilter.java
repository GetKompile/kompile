/*
 *   Copyright 2026 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.common.web;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.Locale;

/**
 * Lightweight zero-dependency authentication gate for Kompile web apps exposed through a reverse
 * proxy or tunnel gateway (Cloudflare Tunnel, Caddy, Nginx, Traefik, Tailscale Funnel).
 *
 * <p>Direct local loopback and private LAN requests (no reverse-proxy headers and loopback /
 * RFC1918 / CGNAT / {@code .local} host) pass straight through with zero login friction, while
 * any request arriving via a gateway ({@code CF-Connecting-IP}, {@code CF-Ray},
 * {@code X-Forwarded-For}, {@code X-Forwarded-Host}) or targeting a public hostname requires
 * either a valid {@code Authorization: Bearer <token>} header or a signed 30-day
 * {@code HttpOnly; Secure; SameSite=Lax} session cookie obtained via {@code /_kompile/gateway-login}.</p>
 */
public final class KompileGatewayAuthFilter implements Filter {

    public static final String GATEWAY_TOKEN_PROPERTY = "kompile.web.gateway-auth-token";
    public static final String GATEWAY_TOKEN_ENV = "KOMPILE_WEB_GATEWAY_TOKEN";
    public static final String GATEWAY_TOKEN_FILENAME = "web-gateway.token";
    public static final String LOGIN_PATH = "/_kompile/gateway-login";
    public static final String LOGOUT_PATH = "/_kompile/gateway-logout";
    public static final String SESSION_COOKIE_NAME = "kompile_gw_session";

    private static final long SESSION_TTL_SECONDS = 30L * 24L * 3600L;
    private static final String HMAC_ALG = "HmacSHA256";

    private final byte[] expectedTokenBytes;
    private final byte[] hmacKeyBytes;

    public KompileGatewayAuthFilter(String token) {
        if (token == null || token.isBlank()) {
            throw new IllegalArgumentException("Gateway auth token must not be blank");
        }
        String trimmed = token.trim();
        this.expectedTokenBytes = trimmed.getBytes(StandardCharsets.UTF_8);
        this.hmacKeyBytes = sha256(("kompile-gateway-session-v1:" + trimmed).getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (!(request instanceof HttpServletRequest req) || !(response instanceof HttpServletResponse res)) {
            chain.doFilter(request, response);
            return;
        }

        String uri = req.getRequestURI();
        if (LOGIN_PATH.equals(uri)) {
            handleLoginEndpoint(req, res);
            return;
        }
        if (LOGOUT_PATH.equals(uri)) {
            clearSessionCookie(req, res);
            res.setStatus(HttpServletResponse.SC_SEE_OTHER);
            res.setHeader("Location", LOGIN_PATH);
            return;
        }

        if (!requiresGatewayAuth(req)) {
            chain.doFilter(request, response);
            return;
        }

        if (isAuthenticated(req)) {
            chain.doFilter(request, response);
            return;
        }

        // Support one-click login link (/?gw_token=<token>) by setting the session cookie and
        // immediately stripping the token from the browser URL bar via 303 redirect.
        String queryToken = req.getParameter("gw_token");
        if (queryToken != null && constantTimeTokenEquals(queryToken)) {
            issueSessionCookie(req, res);
            res.setStatus(HttpServletResponse.SC_SEE_OTHER);
            res.setHeader("Location", sanitizeNextTarget(uri));
            res.setHeader("Cache-Control", "no-store");
            return;
        }

        if (isApiOrNonInteractiveRequest(req, uri)) {
            res.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            res.setHeader("WWW-Authenticate", "Bearer realm=\"Kompile Gateway\"");
            res.setContentType("application/json;charset=UTF-8");
            res.setHeader("Cache-Control", "no-store");
            res.getWriter().write("{\"error\":\"gateway_auth_required\",\"login\":\"" + LOGIN_PATH + "\"}");
            return;
        }

        String next = buildRelativeTarget(req);
        String redirect = LOGIN_PATH + "?next=" + URLEncoder.encode(next, StandardCharsets.UTF_8);
        res.setStatus(HttpServletResponse.SC_TEMPORARY_REDIRECT);
        res.setHeader("Location", redirect);
        res.setHeader("Cache-Control", "no-store");
    }

    static boolean requiresGatewayAuth(HttpServletRequest req) {
        if (hasHeader(req, "CF-Connecting-IP") || hasHeader(req, "CF-Ray")) {
            return true;
        }
        String host = KompileTomcatAutoConfiguration.RemoteHttpsRedirectFilter.extractRequestHost(req);
        if (hasHeader(req, "X-Forwarded-For") || hasHeader(req, "X-Forwarded-Host")) {
            // Tailscale Serve / private Tailnet proxies forward requests for *.ts.net hosts
            // already authenticated by WireGuard; do not gate them behind a public tunnel token.
            String forwardedHost = extractForwardedHost(req);
            if (hasHeader(req, "Tailscale-User-Login")
                    || (forwardedHost != null && isTailscaleHost(forwardedHost))
                    || (host != null && isTailscaleHost(host))) {
                return false;
            }
            return true;
        }
        if (host == null || host.isBlank()) {
            return false;
        }
        return !isLocalOrLanHost(host);
    }

    private static String extractForwardedHost(HttpServletRequest req) {
        String raw = req.getHeader("X-Forwarded-Host");
        if (raw == null || raw.isBlank()) {
            return null;
        }
        int comma = raw.indexOf(',');
        String first = (comma >= 0 ? raw.substring(0, comma) : raw).trim();
        int colon = first.startsWith("[") ? first.indexOf("]:") : first.indexOf(':');
        if (colon > 0) {
            first = first.startsWith("[") ? first.substring(0, colon + 1) : first.substring(0, colon);
        }
        return first;
    }

    private static boolean isTailscaleHost(String host) {
        if (host == null || host.isBlank()) {
            return false;
        }
        String lower = host.trim().toLowerCase(Locale.ROOT);
        return lower.endsWith(".ts.net");
    }

    static boolean isLocalOrLanHost(String host) {
        String lower = host.trim().toLowerCase(Locale.ROOT);
        if (lower.startsWith("[") && lower.endsWith("]")) {
            lower = lower.substring(1, lower.length() - 1);
        }
        if ("localhost".equals(lower)
                || lower.endsWith(".localhost")
                || lower.endsWith(".local")
                || lower.endsWith(".ts.net")
                || "127.0.0.1".equals(lower)
                || "::1".equals(lower)
                || "0:0:0:0:0:0:0:1".equals(lower)) {
            return true;
        }
        if (lower.startsWith("fe80:") || lower.startsWith("fc") || lower.startsWith("fd")) {
            if (lower.indexOf(':') >= 0) {
                return true;
            }
        }
        return isPrivateIpv4(lower);
    }

    private static boolean isPrivateIpv4(String host) {
        String[] parts = host.split("\\.");
        if (parts.length != 4) {
            return false;
        }
        int[] octets = new int[4];
        for (int i = 0; i < 4; i++) {
            if (parts[i].isEmpty() || parts[i].length() > 3) {
                return false;
            }
            int value = 0;
            for (int j = 0; j < parts[i].length(); j++) {
                char c = parts[i].charAt(j);
                if (c < '0' || c > '9') {
                    return false;
                }
                value = value * 10 + (c - '0');
            }
            if (value > 255) {
                return false;
            }
            octets[i] = value;
        }
        int a = octets[0];
        int b = octets[1];
        if (a == 10 || a == 127) {
            return true;
        }
        if (a == 192 && b == 168) {
            return true;
        }
        if (a == 172 && b >= 16 && b <= 31) {
            return true;
        }
        // RFC 6598 CGNAT (Tailscale 100.64.0.0/10)
        return a == 100 && b >= 64 && b <= 127;
    }

    private void handleLoginEndpoint(HttpServletRequest req, HttpServletResponse res) throws IOException {
        String next = sanitizeNextTarget(req.getParameter("next"));
        if ("POST".equalsIgnoreCase(req.getMethod())) {
            String submitted = req.getParameter("token");
            if (submitted != null && constantTimeTokenEquals(submitted)) {
                issueSessionCookie(req, res);
                res.setStatus(HttpServletResponse.SC_SEE_OTHER);
                res.setHeader("Location", next);
                res.setHeader("Cache-Control", "no-store");
                return;
            }
            renderLoginPage(res, next, "Invalid access token. Please try again.");
            return;
        }
        if (isAuthenticated(req)) {
            res.setStatus(HttpServletResponse.SC_SEE_OTHER);
            res.setHeader("Location", next);
            return;
        }
        renderLoginPage(res, next, null);
    }

    private boolean isAuthenticated(HttpServletRequest req) {
        String authHeader = req.getHeader("Authorization");
        if (authHeader != null && authHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
            String candidate = authHeader.substring(7).trim();
            if (constantTimeTokenEquals(candidate)) {
                return true;
            }
        }
        String tokenHeader = req.getHeader("X-Kompile-Gateway-Token");
        if (tokenHeader != null && constantTimeTokenEquals(tokenHeader.trim())) {
            return true;
        }
        Cookie[] cookies = req.getCookies();
        if (cookies != null) {
            for (Cookie cookie : cookies) {
                if (SESSION_COOKIE_NAME.equals(cookie.getName()) && verifySessionCookie(cookie.getValue())) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean constantTimeTokenEquals(String candidate) {
        if (candidate == null) {
            return false;
        }
        byte[] candidateBytes = candidate.trim().getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(expectedTokenBytes, candidateBytes);
    }

    String createSessionCookieValue(long expiresAtEpochSeconds) {
        String payload = Long.toString(expiresAtEpochSeconds);
        String sig = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(hmacSha256(payload.getBytes(StandardCharsets.UTF_8)));
        return payload + "." + sig;
    }

    boolean verifySessionCookie(String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        int dot = value.indexOf('.');
        if (dot <= 0 || dot >= value.length() - 1) {
            return false;
        }
        String payload = value.substring(0, dot);
        String sig = value.substring(dot + 1);
        long exp;
        try {
            exp = Long.parseLong(payload);
        } catch (NumberFormatException e) {
            return false;
        }
        if (exp < Instant.now().getEpochSecond()) {
            return false;
        }
        String expectedSig = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(hmacSha256(payload.getBytes(StandardCharsets.UTF_8)));
        return MessageDigest.isEqual(
                expectedSig.getBytes(StandardCharsets.UTF_8),
                sig.getBytes(StandardCharsets.UTF_8));
    }

    private void issueSessionCookie(HttpServletRequest req, HttpServletResponse res) {
        long expiresAt = Instant.now().getEpochSecond() + SESSION_TTL_SECONDS;
        String cookieVal = createSessionCookieValue(expiresAt);
        boolean secure = req.isSecure()
                || "https".equalsIgnoreCase(req.getScheme())
                || isForwardedHttps(req);
        StringBuilder header = new StringBuilder();
        header.append(SESSION_COOKIE_NAME).append('=').append(cookieVal)
                .append("; Path=/; Max-Age=").append(SESSION_TTL_SECONDS)
                .append("; HttpOnly; SameSite=Lax");
        if (secure) {
            header.append("; Secure");
        }
        res.addHeader("Set-Cookie", header.toString());
    }

    private void clearSessionCookie(HttpServletRequest req, HttpServletResponse res) {
        boolean secure = req.isSecure()
                || "https".equalsIgnoreCase(req.getScheme())
                || isForwardedHttps(req);
        StringBuilder header = new StringBuilder();
        header.append(SESSION_COOKIE_NAME).append("=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax");
        if (secure) {
            header.append("; Secure");
        }
        res.addHeader("Set-Cookie", header.toString());
    }

    private static boolean isForwardedHttps(HttpServletRequest req) {
        String proto = req.getHeader("X-Forwarded-Proto");
        return proto != null && proto.toLowerCase(Locale.ROOT).startsWith("https");
    }

    private static boolean isApiOrNonInteractiveRequest(HttpServletRequest req, String uri) {
        String method = req.getMethod();
        if (!"GET".equalsIgnoreCase(method) && !"HEAD".equalsIgnoreCase(method)) {
            return true;
        }
        if (uri != null && (uri.startsWith("/api/") || uri.startsWith("/ws/") || uri.startsWith("/actuator/"))) {
            return true;
        }
        String upgrade = req.getHeader("Upgrade");
        if (upgrade != null && !upgrade.isBlank()) {
            return true;
        }
        String accept = req.getHeader("Accept");
        return accept != null && !accept.contains("text/html") && !accept.contains("*/*");
    }

    private static String buildRelativeTarget(HttpServletRequest req) {
        String uri = req.getRequestURI();
        String path = (uri == null || uri.isEmpty()) ? "/" : uri;
        String query = req.getQueryString();
        String full = (query != null && !query.isEmpty()) ? path + "?" + query : path;
        return sanitizeNextTarget(full);
    }

    static String sanitizeNextTarget(String raw) {
        if (raw == null || raw.isBlank()) {
            return "/";
        }
        String trimmed = raw.trim();
        if (!trimmed.startsWith("/") || trimmed.startsWith("//") || trimmed.startsWith("/\\")
                || trimmed.contains("\r") || trimmed.contains("\n")) {
            return "/";
        }
        return trimmed;
    }

    private static boolean hasHeader(HttpServletRequest req, String name) {
        String v = req.getHeader(name);
        return v != null && !v.isBlank();
    }

    private static void renderLoginPage(HttpServletResponse res, String next, String errorMessage) throws IOException {
        res.setStatus(errorMessage == null ? HttpServletResponse.SC_OK : HttpServletResponse.SC_UNAUTHORIZED);
        res.setContentType("text/html;charset=UTF-8");
        res.setHeader("Cache-Control", "no-store");
        String escapedNext = escapeHtml(next);
        String errorBlock = errorMessage == null ? "" : "<p class=\"err\">" + escapeHtml(errorMessage) + "</p>";
        String html = "<!doctype html>\n"
                + "<html lang=\"en\"><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<title>Kompile Sign In</title>"
                + "<style>"
                + "body{margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;"
                + "background:#0f1115;color:#e6edf3;font-family:system-ui,-apple-system,sans-serif;}"
                + ".card{width:100%;max-width:380px;padding:28px;border-radius:12px;background:#161b22;"
                + "border:1px solid #30363d;box-shadow:0 12px 32px rgba(0,0,0,.45);}"
                + "h1{margin:0 0 8px;font-size:20px;}p{margin:0 0 18px;color:#8b949e;font-size:14px;}"
                + "input{width:100%;box-sizing:border-box;padding:11px 12px;border-radius:8px;border:1px solid #30363d;"
                + "background:#0d1117;color:#e6edf3;font-size:15px;margin-bottom:14px;}"
                + "button{width:100%;padding:11px;border:0;border-radius:8px;background:#2f81f7;color:#fff;"
                + "font-size:15px;font-weight:600;cursor:pointer;}"
                + "button:hover{background:#388bfd;}"
                + ".err{color:#f85149;margin:0 0 12px;font-size:13px;}"
                + "</style></head><body><div class=\"card\">"
                + "<h1>Kompile Gateway</h1>"
                + "<p>Enter your node access token to unlock this Kompile instance (session stays signed in for 30 days).</p>"
                + errorBlock
                + "<form method=\"POST\" action=\"" + LOGIN_PATH + "\">"
                + "<input type=\"hidden\" name=\"next\" value=\"" + escapedNext + "\">"
                + "<input type=\"password\" name=\"token\" placeholder=\"Access token\" autocomplete=\"current-password\" autofocus required>"
                + "<button type=\"submit\">Sign In</button>"
                + "</form></div></body></html>";
        res.getWriter().write(html);
    }

    private static String escapeHtml(String s) {
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    private byte[] hmacSha256(byte[] data) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(hmacKeyBytes, HMAC_ALG));
            return mac.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    private static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
