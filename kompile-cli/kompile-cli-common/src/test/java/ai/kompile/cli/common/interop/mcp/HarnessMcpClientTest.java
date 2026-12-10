/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.common.interop.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class HarnessMcpClientTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void extractsPureJsonAndTitlePrefixedJsonFromText() {
        JsonNode direct = HarnessMcpClient.extractPayload(
                mapper.createObjectNode(), "{\"ok\":true,\"count\":3}", mapper);
        assertNotNull(direct);
        assertTrue(direct.path("ok").asBoolean());
        assertEquals(3, direct.path("count").asInt());

        String titlePrefixed = "Integrations status\n{\n  \"oauthIntegrations\": [{\"provider\": \"notion\", \"connected\": true}]\n}";
        JsonNode parsed = HarnessMcpClient.extractPayload(mapper.createObjectNode(), titlePrefixed, mapper);
        assertNotNull(parsed);
        assertEquals("notion", parsed.path("oauthIntegrations").get(0).path("provider").asText());
        assertTrue(parsed.path("oauthIntegrations").get(0).path("connected").asBoolean());
    }

    @Test
    void unwrapsKompileStructuredContentEnvelopes() {
        ObjectNode resultWithJsonOut = mapper.createObjectNode();
        ObjectNode scJson = resultWithJsonOut.putObject("structuredContent");
        scJson.put("title", "crawl_status");
        scJson.put("output", "{\"status\":\"COMPLETED\",\"documentsProcessed\":2}");
        scJson.putObject("metadata").put("jobId", "job-99").put("kgraphPath", "/tmp/out.kgraph");

        JsonNode merged = HarnessMcpClient.extractPayload(resultWithJsonOut, "crawl_status\n{}", mapper);
        assertNotNull(merged);
        assertEquals("COMPLETED", merged.path("status").asText());
        assertEquals(2, merged.path("documentsProcessed").asInt());
        assertEquals("job-99", merged.path("jobId").asText());
        assertEquals("/tmp/out.kgraph", merged.path("kgraphPath").asText());

        ObjectNode resultWithPlainText = mapper.createObjectNode();
        ObjectNode scText = resultWithPlainText.putObject("structuredContent");
        scText.put("title", "crawl_documents");
        scText.put("output", "Started async crawl job job-42");
        scText.putObject("metadata").put("jobId", "job-42").put("status", "RUNNING");

        JsonNode metaOnly = HarnessMcpClient.extractPayload(resultWithPlainText, "crawl_documents\nStarted", mapper);
        assertNotNull(metaOnly);
        assertEquals("job-42", metaOnly.path("jobId").asText());
        assertEquals("RUNNING", metaOnly.path("status").asText());
    }
}
