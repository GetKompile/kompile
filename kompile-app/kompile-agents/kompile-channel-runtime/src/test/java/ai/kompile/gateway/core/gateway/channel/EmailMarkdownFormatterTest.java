/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.gateway.core.gateway.channel;

import jakarta.mail.Multipart;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;

import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

class EmailMarkdownFormatterTest {

    @Test
    void rendersHeadingsTablesLinksListsAndEscapesUnsafeHtml() {
        String md = """
                # Daily llama.cpp Watch — 2026-12-30

                > **TL;DR:** Two high-ROI kernel ports ready to benchmark.

                ## Top Releases

                | PR | Summary | Link |
                | --- | --- | --- |
                | `#34310` | CUDA `cp.async` MoE prefill | [PR #34310](https://github.com/ggml-org/llama.cpp/pull/34310) |

                - Check **ARM64 NEON** dots at https://example.com/arm64.
                - Escapes <script>alert(1)</script> cleanly.

                ---
                [Open in Kompile Web Harness](https://192.168.1.194:8081/#/chat?sessionId=kourier-ksc-f4812172)
                """;

        String html = EmailMarkdownFormatter.toHtml(md, "Daily llama.cpp Watch");
        assertTrue(html.contains("<h1 "));
        assertTrue(html.contains("<h2 "));
        assertTrue(html.contains("<blockquote "));
        assertTrue(html.contains("<table "));
        assertTrue(html.contains("<th "));
        assertTrue(html.contains("<a href=\"https://github.com/ggml-org/llama.cpp/pull/34310\""));
        assertTrue(html.contains(">PR #34310</a>"));
        assertTrue(html.contains("<a href=\"https://example.com/arm64\""));
        assertTrue(html.contains("<strong>ARM64 NEON</strong>"));
        assertTrue(html.contains("<code "));
        assertTrue(html.contains("&lt;script&gt;alert(1)&lt;/script&gt;"));
        assertFalse(html.contains("<script>"));
    }

    @Test
    void defaultEmailClientBuildsMultipartAlternativeWithPlainAndHtml() throws Exception {
        Session session = Session.getInstance(new Properties());
        MimeMessage msg = new MimeMessage(session);
        DefaultEmailClient.applyMultipartBody(msg, "## Hello\n\nSee [Docs](https://docs.getkompile.com).", "Hello");
        msg.saveChanges();

        assertInstanceOf(Multipart.class, msg.getContent());
        Multipart mp = (Multipart) msg.getContent();
        assertEquals(2, mp.getCount());
        assertTrue(mp.getBodyPart(0).getContentType().toLowerCase().contains("text/plain"));
        assertTrue(mp.getBodyPart(1).getContentType().toLowerCase().contains("text/html"));
        String htmlPart = mp.getBodyPart(1).getContent().toString();
        assertTrue(htmlPart.contains("href=\"https://docs.getkompile.com\""));
        assertTrue(htmlPart.contains("<h2 "));
    }
}
