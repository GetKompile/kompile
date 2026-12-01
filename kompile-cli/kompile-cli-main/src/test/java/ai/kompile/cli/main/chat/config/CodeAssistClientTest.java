/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.config;

import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Kompile's loop on Google Code Assist: the OpenAI-shaped history every direct route keeps
 * goes out as a Gemini generateContent request in Code Assist's envelope, and its SSE answer
 * comes back as text, thoughts, function calls (with their thought signatures) and usage.
 */
@TemporaryUserHome
class CodeAssistClientTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final CodeAssistClient client = new CodeAssistClient(mapper, HttpClient.newHttpClient());

    @Test
    void historyBecomesGeminiContentsWithSignedCallsAndNamedResponses() throws Exception {
        ArrayNode messages = (ArrayNode) mapper.readTree("""
                [{"role":"system","content":"Be brief."},
                 {"role":"user","content":"list the files"},
                 {"role":"assistant","content":"Looking.","tool_calls":[
                   {"id":"c1","type":"function","function":{"name":"glob","arguments":"{\\"pattern\\":\\"*\\"}"}},
                   {"id":"c2","type":"function","function":{"name":"read","arguments":"{}"}}]},
                 {"role":"tool","tool_call_id":"c1","content":"a.txt"},
                 {"role":"tool","tool_call_id":"c2","content":"hello"},
                 {"role":"assistant","content":"","tool_calls":[
                   {"id":"c3","type":"function","function":{"name":"grep","arguments":"{}"}}]},
                 {"role":"tool","tool_call_id":"c3","name":"grep","content":"none"},
                 {"role":"user","content":[{"type":"text","text":"and this"},
                   {"type":"image_url","image_url":{"url":"data:image/png;base64,QUJD"}}]}]
                """);
        StringBuilder system = new StringBuilder();
        ArrayNode contents = client.contents(messages, Map.of("c1", "sig-one"), system);

        assertEquals("Be brief.", system.toString());
        assertEquals(List.of("user", "model", "user", "model", "user"),
                roles(contents), "tool results join the user turn that follows the model's calls");
        JsonNode firstStep = contents.get(1).path("parts");
        assertEquals("Looking.", firstStep.get(0).path("text").asText());
        assertEquals("glob", firstStep.get(1).path("functionCall").path("name").asText());
        assertEquals("*", firstStep.get(1).path("functionCall").path("args").path("pattern").asText());
        assertEquals("sig-one", firstStep.get(1).path("thoughtSignature").asText(), "a kept signature is replayed");
        assertFalse(firstStep.get(2).has("thoughtSignature"), "Gemini signs only the step's first call");
        JsonNode responses = contents.get(2).path("parts");
        assertEquals("glob", responses.get(0).path("functionResponse").path("name").asText(),
                "a tool result is named after the call it answers");
        assertEquals("a.txt", responses.get(0).path("functionResponse").path("response").path("output").asText());
        assertEquals("read", responses.get(1).path("functionResponse").path("name").asText());
        assertEquals(CodeAssistClient.SKIP_SIGNATURE,
                contents.get(3).path("parts").get(0).path("thoughtSignature").asText(),
                "a step whose signature is unknown still validates");
        JsonNode last = contents.get(4).path("parts");
        assertEquals("none", last.get(0).path("functionResponse").path("response").path("output").asText());
        assertEquals("and this", last.get(1).path("text").asText());
        assertEquals("image/png", last.get(2).path("inlineData").path("mimeType").asText());
        assertEquals("QUJD", last.get(2).path("inlineData").path("data").asText());
    }

    @Test
    void theRequestIsCodeAssistsEnvelopeWithFullJsonSchemaTools() throws Exception {
        ArrayNode messages = (ArrayNode) mapper.readTree("""
                [{"role":"system","content":"rules"},{"role":"user","content":"hi"}]""");
        ArrayNode toolDefs = (ArrayNode) mapper.readTree("""
                [{"name":"read","description":"Read a file","inputSchema":{"type":"object",
                  "properties":{"path":{"type":"string"}},"required":["path"],"additionalProperties":false}}]""");
        ObjectNode request = client.request("gemini-2.5-pro", "proj-1", "sess-9", messages, toolDefs, Map.of(), 4096);

        assertEquals("gemini-2.5-pro", request.path("model").asText());
        assertEquals("proj-1", request.path("project").asText());
        assertFalse(request.path("user_prompt_id").asText().isBlank());
        JsonNode inner = request.path("request");
        assertEquals("rules", inner.path("systemInstruction").path("parts").get(0).path("text").asText());
        assertEquals("hi", inner.path("contents").get(0).path("parts").get(0).path("text").asText());
        assertEquals("sess-9", inner.path("session_id").asText());
        assertEquals(4096, inner.path("generationConfig").path("maxOutputTokens").asInt());
        assertTrue(inner.path("generationConfig").path("thinkingConfig").path("includeThoughts").asBoolean());
        JsonNode declaration = inner.path("tools").get(0).path("functionDeclarations").get(0);
        assertEquals("read", declaration.path("name").asText());
        assertFalse(declaration.path("parametersJsonSchema").path("additionalProperties").asBoolean(true),
                "the MCP schema rides whole, not cut down to Gemini's OpenAPI subset");
        assertEquals("https://cloudcode-pa.googleapis.com/v1internal:streamGenerateContent?alt=sse",
                CodeAssistClient.url("streamGenerateContent", true));
    }

    @Test
    void theSseAnswerYieldsThoughtsTextSignedCallsUsageAndTheFinish() throws Exception {
        String sse = """
                data: {"response":{"candidates":[{"content":{"role":"model","parts":[
                data: {"thought":true,"text":"planning"}]}}]}}

                data: {"response":{"candidates":[{"content":{"role":"model","parts":[{"text":"Here "}]}}],
                data: "usageMetadata":{"promptTokenCount":100,"cachedContentTokenCount":40,"candidatesTokenCount":2}}}

                data: {"response":{"candidates":[{"content":{"role":"model","parts":[{"text":"you go."},
                data: {"functionCall":{"name":"read","args":{"path":"a.txt"}},"thoughtSignature":"sig-x"}]},
                data: "finishReason":"STOP"}],
                data: "usageMetadata":{"promptTokenCount":100,"cachedContentTokenCount":40,"candidatesTokenCount":9,"thoughtsTokenCount":5}}}
                """;
        List<String> events = new ArrayList<>();
        long[] usage = new long[4];
        boolean complete = client.read(new ByteArrayInputStream(sse.getBytes(StandardCharsets.UTF_8)),
                new CodeAssistClient.Sink() {
                    @Override public void text(String delta) { events.add("text:" + delta); }
                    @Override public void thought(String delta) { events.add("thought:" + delta); }
                    @Override public void toolCall(String id, String name, JsonNode arguments, String signature) {
                        assertTrue(id.startsWith("gca_"), "a call without an id gets one");
                        events.add("call:" + name + ":" + arguments.path("path").asText() + ":" + signature);
                    }
                    @Override public void usage(long prompt, long cached, long candidates, long thoughts) {
                        usage[0] = prompt;
                        usage[1] = cached;
                        usage[2] = candidates;
                        usage[3] = thoughts;
                    }
                    @Override public void finish(String reason) { events.add("finish:" + reason); }
                    @Override public void error(String message) { events.add("error:" + message); }
                }, () -> false);

        assertTrue(complete);
        assertEquals(List.of("thought:planning", "text:Here ", "text:you go.", "call:read:a.txt:sig-x",
                "finish:STOP"), events);
        assertEquals(List.of(100L, 40L, 9L, 5L), List.of(usage[0], usage[1], usage[2], usage[3]),
                "the last usage report is the request's");
        assertTrue(CodeAssistClient.refusal("SAFETY"));
        assertFalse(CodeAssistClient.refusal("STOP"));
    }

    @Test
    void onboardingTakesTheDefaultTierAndErrorsKeepGooglesMessage() throws Exception {
        assertEquals("standard-tier", CodeAssistClient.defaultTier(mapper.readTree("""
                {"allowedTiers":[{"id":"free-tier"},{"id":"standard-tier","isDefault":true}]}""")));
        assertEquals("legacy-tier", CodeAssistClient.defaultTier(mapper.readTree("{}")));
        assertEquals("Quota exceeded", CodeAssistClient.errorMessage(
                "{\"error\":{\"code\":429,\"message\":\"Quota exceeded\"}}"));
        assertEquals("plain failure", CodeAssistClient.errorMessage("plain failure"));
        assertEquals("p-1", CodeAssistClient.projectId(mapper.readTree("\"p-1\"")));
        assertEquals("p-2", CodeAssistClient.projectId(mapper.readTree("{\"id\":\"p-2\",\"name\":\"x\"}")));
        assertEquals(null, CodeAssistClient.projectId(mapper.readTree("\"\"")));
        String state = CodeAssistClient.accountState(mapper.readTree("""
                {"allowedTiers":[{"id":"standard-tier","isDefault":true,"userDefinedCloudaicompanionProject":true}],
                 "paidTier":{"id":"g1-pro-tier"},
                 "ineligibleTiers":[{"tierId":"free-tier","reasonCode":"INELIGIBLE_ACCOUNT",
                   "reasonMessage":"Your account is not eligible"}]}"""));
        assertEquals("current tier none; paid tier g1-pro-tier; allowed tiers standard-tier* (needs your project); "
                + "free-tier ineligible: Your account is not eligible", state,
                "a failed setup names Google's own reasons, never a credential");
    }

    @Test
    void codeAssistIsItsOwnRouteOnTheGeminiLogins() throws Exception {
        var config = new ChatConfig(ChatConfig.GEMINI_CODE_ASSIST, null, "gemini-2.5-pro", null);
        config.setAuthenticationMethod("oauth");
        assertTrue(config.isCodeAssistFormat());
        assertFalse(config.isAgyCliNative(), "Code Assist is Kompile's loop, not agy");
        assertFalse(config.isOpenAiCompatible());
        assertEquals("gemini", config.credentialProvider(), "it runs on the Gemini vendor's stored logins");
        assertEquals("gemini", ChatConfig.loginCommandTarget(ChatConfig.GEMINI_CODE_ASSIST));
        assertEquals("oauth", ChatConfig.authenticationMethodAfterProviderSwitch(ChatConfig.GEMINI_CODE_ASSIST));
        assertTrue(config.usesKompileCredential());
        assertEquals(DirectLlmClient.WireProtocol.CODE_ASSIST,
                new DirectLlmClient(config, mapper).resolveRoute(null).protocol());

        CredentialStore.create().putApiKey("gemini", "studio", "AIza-not-for-code-assist", true);
        assertThrows(ChatConfig.AuthenticationException.class, config::resolveRequestAuth,
                "a Gemini API key is never sent to Code Assist");

        // One Gemini vendor carries every route, as Anthropic does: agy OAuth, Kompile's loop, API key.
        assertFalse(SetupWizard.directVendorOrder().contains(ChatConfig.GEMINI_CODE_ASSIST),
                "Code Assist is never a vendor of its own");
        assertFalse(SetupWizard.providerPickerOrder().contains(ChatConfig.GEMINI_CODE_ASSIST));
        assertTrue(SetupWizard.directVendorOrder().contains("gemini"));
        assertEquals(List.of(SetupWizard.AuthMethod.OAUTH, SetupWizard.AuthMethod.OAUTH_KOMPILE,
                SetupWizard.AuthMethod.API_KEY), SetupWizard.authMethodsForPicker("gemini"));
        assertEquals(ChatConfig.GEMINI_CODE_ASSIST,
                SetupWizard.resolveProviderForAuth("gemini", SetupWizard.AuthMethod.OAUTH_KOMPILE));
        assertEquals("gemini", SetupWizard.resolveProviderForAuth("gemini", SetupWizard.AuthMethod.OAUTH));
        assertThrows(IllegalArgumentException.class,
                () -> SetupWizard.resolveProviderForAuth("anthropic", SetupWizard.AuthMethod.OAUTH_KOMPILE));
        assertEquals("oauth", SetupWizard.AuthMethod.OAUTH_KOMPILE.configValue());

        // A saved Code Assist config maps back to Gemini and its Kompile-loop method, not agy's OAuth.
        assertEquals("gemini", SetupWizard.vendorForProvider(ChatConfig.GEMINI_CODE_ASSIST));
        assertEquals(SetupWizard.AuthMethod.OAUTH_KOMPILE,
                SetupWizard.authMethodForProvider(ChatConfig.GEMINI_CODE_ASSIST, config));
        assertEquals(SetupWizard.AuthMethod.OAUTH_KOMPILE,
                SetupWizard.authMethodForProvider(ChatConfig.GEMINI_CODE_ASSIST));
        var agy = new ChatConfig("gemini", null, "gemini-3-pro", null);
        agy.setAuthenticationMethod("oauth");
        assertEquals(SetupWizard.AuthMethod.OAUTH, SetupWizard.authMethodForProvider("gemini", agy));
        assertTrue(SetupWizard.authMethodLabel("gemini", SetupWizard.AuthMethod.OAUTH).contains("agy"));
        assertTrue(SetupWizard.authMethodLabel("gemini", SetupWizard.AuthMethod.OAUTH_KOMPILE).contains("Kompile"));
    }

    private static List<String> roles(ArrayNode contents) {
        List<String> roles = new ArrayList<>();
        contents.forEach(content -> roles.add(content.path("role").asText()));
        return roles;
    }
}
