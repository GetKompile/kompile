package ai.kompile.cli.main.chat.tools;

import ai.kompile.channel.api.ChannelTestRequest;
import ai.kompile.cli.common.web.WebTlsKeystoreManager;
import ai.kompile.cli.main.chat.agent.AgentRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChannelToolTest {

    @Test
    void schemaExposesOnlyNonSecretHarnessActions() {
        ChannelTool tool = new ChannelTool("http://localhost:8080", new ObjectMapper());
        var properties = tool.parameterSchema().path("properties");

        assertTrue(properties.has("action"));
        assertTrue(properties.has("provider"));
        assertTrue(properties.has("name"));
        assertTrue(properties.has("target"));
        assertTrue(properties.has("message"));
        assertFalse(properties.has("secrets"));
        assertFalse(properties.has("settings"));
        assertTrue(tool.mcpAnnotations().openWorldHint());
    }

    @Test
    void interactiveRegistryIncludesChannelTool() {
        ToolRegistry registry = ToolRegistryFactory.create(
                new ObjectMapper(), "http://localhost:8080", new AgentRegistry(),
                null, null, null);

        assertNotNull(registry.get("channel"));
        assertTrue(registry.getDynamicToolManager().activateGroup("integrations")
                .contains("channel"));
    }

    @Test
    void resolvesRoutableHostInsteadOfBareAmbiguousHostname(@TempDir Path home) throws Exception {
        // Explicit bare hostname like "fedora" must never be emitted as https://fedora:8081
        String url = ChannelTool.buildWebHarnessReplyUrl(home, "fedora", "kourier-ksc-12345678", home, "Digest");
        assertFalse(url.contains("://fedora:"), "Bare hostname should not be used in reply URL: " + url);
        assertTrue(url.contains("sessionId=kourier-ksc-12345678"));

        // Explicit FQDN is preserved directly
        String fqdnUrl = ChannelTool.buildWebHarnessReplyUrl(
                home, "fedora.tail883e56.ts.net", "kourier-ksc-12345678", home, "Digest");
        assertTrue(fqdnUrl.startsWith("http://fedora.tail883e56.ts.net:8081/#/chat?"), fqdnUrl);

        // Tailscale DNS marker in <kompileHome>/certs/ is auto-discovered over bare hostnames
        Path certsDir = Files.createDirectories(home.resolve("certs"));
        Files.writeString(
                certsDir.resolve(WebTlsKeystoreManager.TAILSCALE_MARKER_FILENAME),
                "workstation.tail883e56.ts.net\n",
                StandardCharsets.UTF_8);
        assertEquals("workstation.tail883e56.ts.net", ChannelTool.resolveRoutableWebHost(home, "fedora"));

        // Even when local/ACME TLS keystores exist, Web Harness reply links stay plain http:// on :8081
        Files.writeString(certsDir.resolve("kompile-web.p12"), "stub", StandardCharsets.UTF_8);
        Files.writeString(certsDir.resolve("kompile-web-acme.p12"), "stub", StandardCharsets.UTF_8);
        String httpUrlWithCerts = ChannelTool.buildWebHarnessReplyUrl(
                home, "fedora", "kourier-ksc-12345678", home, "Digest");
        assertTrue(httpUrlWithCerts.startsWith("http://workstation.tail883e56.ts.net:8081/#/chat?"),
                httpUrlWithCerts);
    }

    @Test
    void outboundFooterFormatsMarkdownLinkAndCleanSubject(@TempDir Path home) throws Exception {
        ToolContext ctx = new ToolContext("kourier-ksc-abcdef12", null, null, home, null);
        ChannelTestRequest req = ChannelTool.enrichOutboundDelivery(
                "user@example.com",
                "[Daily Watch — 2026-12-30]",
                "## TL;DR\n\n- Check [PR #1](https://example.com/pr/1)",
                ctx,
                home);

        assertEquals("[Daily Watch — 2026-12-30]", req.subject());
        assertTrue(req.message().contains("[Open in Kompile Web Harness]("), req.message());
        assertTrue(req.message().contains("**Host:** `"), req.message());
        assertTrue(req.message().contains("`kourier-ksc-abcdef12`"), req.message());
    }
}
