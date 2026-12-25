/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.app.services.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class KompileCliHarnessClientImageTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void allowsToolDetailWithInlineScreenshotsAbove64KiBWhileKeepingTextBounded() throws Exception {
        KompileCliHarnessClient client = new KompileCliHarnessClient(mapper, null);
        try {
            // 1. A 180 KB base64 screenshot in detail.images MUST pass (previously dropped at 64 KB)
            ObjectNode withShot = mapper.createObjectNode();
            withShot.put("displayName", "Computer");
            withShot.put("action", "screenshot");
            ArrayNode images = withShot.putArray("images");
            images.addObject()
                    .put("mimeType", "image/jpeg")
                    .put("dataUrl", "data:image/jpeg;base64," + "A".repeat(180_000))
                    .put("width", 1280)
                    .put("height", 720);
            assertTrue(client.isWithinDetailLimit(withShot),
                    "detail carrying bounded inline screenshots must not be dropped at 64 KiB");

            // 2. A 100 KB text-only detail with no images MUST still be rejected
            ObjectNode hugeTextOnly = mapper.createObjectNode();
            hugeTextOnly.put("displayName", "Bash");
            hugeTextOnly.put("preview", "X".repeat(100_000));
            assertFalse(client.isWithinDetailLimit(hugeTextOnly),
                    "oversized text-only detail must remain capped at 64 KiB");

            // 3. Smuggling 100 KB of text alongside an image MUST still be rejected
            ObjectNode smuggledText = withShot.deepCopy();
            smuggledText.put("preview", "X".repeat(100_000));
            assertFalse(client.isWithinDetailLimit(smuggledText),
                    "non-image fields must remain capped at 64 KiB even when images[] is present");
        } finally {
            client.close();
        }
    }
}
