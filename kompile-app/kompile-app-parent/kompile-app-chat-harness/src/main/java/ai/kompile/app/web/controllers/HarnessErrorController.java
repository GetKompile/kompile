/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.web.controllers;

import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.web.servlet.error.ErrorController;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Replaces Spring Boot's default Whitelabel Error Page in the slim chat harness with
 * a clean JSON response for API/JSON clients and a branded HTML navigation page for browsers.
 */
@Controller
public class HarnessErrorController implements ErrorController {

    private static final MediaType HTML_UTF8 = new MediaType(MediaType.TEXT_HTML, StandardCharsets.UTF_8);

    @RequestMapping("/error")
    public ResponseEntity<?> handleError(HttpServletRequest request) {
        int statusCode = resolveStatusCode(request);
        HttpStatus resolved = HttpStatus.resolve(statusCode);
        String reason = resolved != null ? resolved.getReasonPhrase() : "Error";
        String path = resolveStringAttribute(request, RequestDispatcher.ERROR_REQUEST_URI, request.getRequestURI());
        String query = resolveStringAttribute(request, RequestDispatcher.FORWARD_QUERY_STRING, request.getQueryString());
        String detail = resolveStringAttribute(request, RequestDispatcher.ERROR_MESSAGE, "");

        if (wantsJson(request, path)) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("status", statusCode);
            body.put("error", reason);
            body.put("path", path);
            if (!detail.isBlank()) {
                body.put("message", detail);
            }
            return ResponseEntity.status(statusCode)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body);
        }

        boolean oauthRedirect = statusCode == HttpStatus.NOT_FOUND.value() && looksLikeOAuthRedirect(query);
        String html = renderHtmlPage(statusCode, reason, path, detail, oauthRedirect);
        return ResponseEntity.status(statusCode)
                .contentType(HTML_UTF8)
                .body(html);
    }

    private static int resolveStatusCode(HttpServletRequest request) {
        Object attr = request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE);
        if (attr instanceof Number n) {
            return n.intValue();
        }
        if (attr != null) {
            try {
                return Integer.parseInt(attr.toString().trim());
            } catch (NumberFormatException ignored) {
                // fall through
            }
        }
        return HttpStatus.INTERNAL_SERVER_ERROR.value();
    }

    private static String resolveStringAttribute(HttpServletRequest request, String name, String fallback) {
        Object attr = request.getAttribute(name);
        if (attr != null) {
            String value = attr.toString();
            if (!value.isBlank()) {
                return value;
            }
        }
        return fallback != null ? fallback : "";
    }

    private static boolean wantsJson(HttpServletRequest request, String path) {
        if (path != null && (path.startsWith("/api/") || path.equals("/api"))) {
            return true;
        }
        String accept = request.getHeader(HttpHeaders.ACCEPT);
        if (accept == null || accept.isBlank()) {
            return false;
        }
        String lower = accept.toLowerCase(Locale.ROOT);
        return lower.contains(MediaType.APPLICATION_JSON_VALUE) && !lower.contains(MediaType.TEXT_HTML_VALUE);
    }

    private static boolean looksLikeOAuthRedirect(String query) {
        if (query == null || query.isBlank()) {
            return false;
        }
        String lower = query.toLowerCase(Locale.ROOT);
        return lower.contains("guild_id=") || lower.contains("code=") || lower.contains("permissions=");
    }

    private static String renderHtmlPage(int statusCode, String reason, String path, String detail, boolean oauthRedirect) {
        String heading = oauthRedirect
                ? "Authorization Redirect Received"
                : statusCode + " — " + escapeHtml(reason);
        String summary = oauthRedirect
                ? "Your external app authorization completed and redirected to <code>" + escapeHtml(path)
                        + "</code>. You can return to Channels to continue."
                : "The page <code>" + escapeHtml(path) + "</code> could not be served (" + statusCode + " "
                        + escapeHtml(reason) + ").";
        String detailBlock = (!oauthRedirect && detail != null && !detail.isBlank())
                ? "<p class=\"detail\">" + escapeHtml(detail) + "</p>"
                : "";

        return """
                <!doctype html>
                <html lang="en">
                <head>
                  <meta charset="utf-8" />
                  <meta name="viewport" content="width=device-width, initial-scale=1" />
                  <title>%s · Kompile Chat Harness</title>
                  <style>
                    :root { color-scheme: light dark; }
                    body {
                      margin: 0;
                      min-height: 100vh;
                      display: flex;
                      align-items: center;
                      justify-content: center;
                      font-family: system-ui, -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
                      background: #0f1117;
                      color: #e6edf3;
                      padding: 24px;
                      box-sizing: border-box;
                    }
                    @media (prefers-color-scheme: light) {
                      body { background: #f6f8fa; color: #1f2328; }
                      .card { background: #ffffff; border-color: #d0d7de; }
                      code { background: #eff1f3; }
                      .btn-secondary { color: #1f2328; border-color: #d0d7de; }
                    }
                    .card {
                      max-width: 520px;
                      width: 100%%;
                      padding: 28px;
                      border-radius: 12px;
                      background: #161b22;
                      border: 1px solid #30363d;
                      box-shadow: 0 8px 24px rgba(0, 0, 0, 0.25);
                    }
                    .brand {
                      font-size: 12px;
                      font-weight: 600;
                      letter-spacing: 0.08em;
                      text-transform: uppercase;
                      opacity: 0.7;
                      margin-bottom: 8px;
                    }
                    h1 { margin: 0 0 12px; font-size: 22px; line-height: 1.3; }
                    p { margin: 0 0 14px; line-height: 1.5; opacity: 0.9; }
                    .detail { font-size: 13px; opacity: 0.75; }
                    code {
                      padding: 2px 6px;
                      border-radius: 4px;
                      background: rgba(110, 118, 129, 0.25);
                      font-size: 0.92em;
                      word-break: break-all;
                    }
                    .actions { display: flex; gap: 10px; flex-wrap: wrap; margin-top: 20px; }
                    a.btn {
                      display: inline-block;
                      padding: 9px 16px;
                      border-radius: 8px;
                      text-decoration: none;
                      font-weight: 600;
                      font-size: 14px;
                    }
                    .btn-primary { background: #2f81f7; color: #ffffff; }
                    .btn-secondary { border: 1px solid #30363d; color: #e6edf3; }
                  </style>
                </head>
                <body>
                  <main class="card">
                    <div class="brand">Kompile Chat Harness</div>
                    <h1>%s</h1>
                    <p>%s</p>
                    %s
                    <div class="actions">
                      <a class="btn btn-primary" href="/#/channels">Open Channels</a>
                      <a class="btn btn-secondary" href="/#/chat">Open Chat</a>
                    </div>
                  </main>
                </body>
                </html>
                """.formatted(heading, heading, summary, detailBlock);
    }

    private static String escapeHtml(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '&' -> sb.append("&amp;");
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                case '"' -> sb.append("&quot;");
                case '\'' -> sb.append("&#39;");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }
}
