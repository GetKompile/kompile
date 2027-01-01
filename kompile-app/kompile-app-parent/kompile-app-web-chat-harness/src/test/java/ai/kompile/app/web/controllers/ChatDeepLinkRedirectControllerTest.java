/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.app.web.controllers;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ChatDeepLinkRedirectControllerTest {

    private final ChatDeepLinkRedirectController controller = new ChatDeepLinkRedirectController();

    @Test
    void redirectsNonHashWorkspaceChatPathsToHashRoutesPreservingQuery() {
        HttpServletRequest reqNoQuery = Mockito.mock(HttpServletRequest.class);
        assertEquals("redirect:/#/chat/abc-123", controller.redirectWorkspaceChat("abc-123", reqNoQuery));

        HttpServletRequest reqWithQuery = Mockito.mock(HttpServletRequest.class);
        Mockito.when(reqWithQuery.getQueryString()).thenReturn("peer=spark&source=codex");
        assertEquals("redirect:/#/chat/abc-123?peer=spark&source=codex",
                controller.redirectWorkspaceChat("abc-123", reqWithQuery));
    }

    @Test
    void redirectsNonHashSingleChatPathToHashRoute() {
        HttpServletRequest req = Mockito.mock(HttpServletRequest.class);
        assertEquals("redirect:/#/single-chat/session-42", controller.redirectSingleChat("session-42", req));
    }

    @Test
    void redirectsNonHashPublicSharePathToHashRoute() {
        HttpServletRequest req = Mockito.mock(HttpServletRequest.class);
        assertEquals("redirect:/#/share/shr_abc12345", controller.redirectPublicShare("shr_abc12345", req));
    }
}
