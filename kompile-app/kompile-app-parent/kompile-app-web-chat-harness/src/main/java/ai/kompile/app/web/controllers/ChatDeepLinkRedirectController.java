/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.app.web.controllers;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.util.UriUtils;

import java.nio.charset.StandardCharsets;

/**
 * Redirects non-hash chat deep links ({@code /chat/<chatId>}, {@code /c/<chatId>},
 * {@code /single-chat/<chatId>}) to the hash-routed Angular web harness routes while preserving
 * any query parameters (such as {@code peer} and {@code source}).
 */
@Controller
public class ChatDeepLinkRedirectController {

    @GetMapping({"/chat/{chatId}", "/c/{chatId}"})
    public String redirectWorkspaceChat(@PathVariable("chatId") String chatId, HttpServletRequest request) {
        return buildHashRedirect("/#/chat/", chatId, request);
    }

    @GetMapping("/single-chat/{chatId}")
    public String redirectSingleChat(@PathVariable("chatId") String chatId, HttpServletRequest request) {
        return buildHashRedirect("/#/single-chat/", chatId, request);
    }

    @GetMapping("/share/{shareId}")
    public String redirectPublicShare(@PathVariable("shareId") String shareId, HttpServletRequest request) {
        return buildHashRedirect("/#/share/", shareId, request);
    }

    private static String buildHashRedirect(String prefix, String chatId, HttpServletRequest request) {
        String encodedId = UriUtils.encodePathSegment(chatId == null ? "" : chatId.trim(), StandardCharsets.UTF_8);
        String query = request != null ? request.getQueryString() : null;
        if (query != null && !query.isBlank()) {
            return "redirect:" + prefix + encodedId + "?" + query;
        }
        return "redirect:" + prefix + encodedId;
    }
}
