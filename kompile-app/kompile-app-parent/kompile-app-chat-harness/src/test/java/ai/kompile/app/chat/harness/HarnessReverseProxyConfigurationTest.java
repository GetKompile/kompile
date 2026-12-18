/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.app.chat.harness;

import ai.kompile.channel.api.ChannelControlHeaders;
import ai.kompile.cli.common.ProductChatPolicy;
import ai.kompile.cli.common.WebChatContext;
import org.apache.catalina.valves.RemoteIpValve;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(
        classes = HarnessChatApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class HarnessReverseProxyConfigurationTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("kompile.data.dir", () -> tempDir.toString());
        registry.add("kompile.channels.auto-start", () -> "false");
    }

    @Autowired
    private TestRestTemplate restTemplate;

    @Test
    void registersRemoteIpValveForLoopbackLanAndTailscaleProxiesOutsideProductMode() {
        String prevProduct = System.getProperty(ProductChatPolicy.PROPERTY);
        try {
            System.clearProperty(ProductChatPolicy.PROPERTY);
            TomcatServletWebServerFactory factory = new TomcatServletWebServerFactory();
            new HarnessReverseProxyConfiguration().harnessReverseProxyCustomizer().customize(factory);

            RemoteIpValve valve = factory.getEngineValves().stream()
                    .filter(RemoteIpValve.class::isInstance)
                    .map(RemoteIpValve.class::cast)
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("RemoteIpValve not registered"));

            assertEquals("X-Forwarded-For", valve.getRemoteIpHeader());
            assertEquals("X-Forwarded-Proto", valve.getProtocolHeader());
            assertEquals("X-Forwarded-Host", valve.getHostHeader());
            assertEquals("X-Forwarded-Port", valve.getPortHeader());

            Pattern internal = Pattern.compile(valve.getInternalProxies());
            assertTrue(internal.matcher("127.0.0.1").matches());
            assertTrue(internal.matcher("192.168.1.1").matches());
            assertTrue(internal.matcher("10.0.0.1").matches());
            assertTrue(internal.matcher("100.64.1.2").matches());
            assertFalse(internal.matcher("203.0.113.10").matches());
        } finally {
            if (prevProduct == null) System.clearProperty(ProductChatPolicy.PROPERTY);
            else System.setProperty(ProductChatPolicy.PROPERTY, prevProduct);
        }
    }

    @Test
    void skipsRemoteIpValveInProductChatMode() {
        String prevProduct = System.getProperty(ProductChatPolicy.PROPERTY);
        try {
            System.setProperty(ProductChatPolicy.PROPERTY, "/tmp/product-policy.json");
            TomcatServletWebServerFactory factory = new TomcatServletWebServerFactory();
            new HarnessReverseProxyConfiguration().harnessReverseProxyCustomizer().customize(factory);
            assertTrue(factory.getEngineValves().stream().noneMatch(RemoteIpValve.class::isInstance),
                    "Product chat mode must not strip X-Forwarded-* headers before ProductChatHttpFilter");
        } finally {
            if (prevProduct == null) System.clearProperty(ProductChatPolicy.PROPERTY);
            else System.setProperty(ProductChatPolicy.PROPERTY, prevProduct);
        }
    }

    @Test
    void acceptsTailscaleServeProxiedChannelAndTerminalRequests() {
        String prevWorkDir = System.getProperty(WebChatContext.WORKING_DIRECTORY);
        try {
            System.setProperty(WebChatContext.WORKING_DIRECTORY, tempDir.toString());

            HttpHeaders channelHeaders = new HttpHeaders();
            channelHeaders.set("X-Forwarded-For", "100.101.102.103");
            channelHeaders.set("X-Forwarded-Proto", "https");
            channelHeaders.set("X-Forwarded-Host", "kompile-box.tail1234.ts.net");
            channelHeaders.set("X-Forwarded-Port", "443");
            channelHeaders.set("Sec-Fetch-Site", "same-origin");
            channelHeaders.set(ChannelControlHeaders.REQUEST_HEADER, "1");

            ResponseEntity<List> sessions = restTemplate.exchange(
                    "/api/channel-integrations/sessions",
                    HttpMethod.GET,
                    new HttpEntity<>(channelHeaders),
                    List.class);
            assertEquals(HttpStatus.OK, sessions.getStatusCode(),
                    "Proxied Tailscale/gateway browser SPA must access /api/channel-integrations/sessions");

            HttpHeaders terminalHeaders = new HttpHeaders();
            terminalHeaders.set("X-Forwarded-For", "100.101.102.103");
            terminalHeaders.set("X-Forwarded-Proto", "https");
            terminalHeaders.set("X-Forwarded-Host", "kompile-box.tail1234.ts.net");
            terminalHeaders.set("X-Forwarded-Port", "443");
            terminalHeaders.set("Origin", "https://kompile-box.tail1234.ts.net");

            ResponseEntity<Map> terminal = restTemplate.exchange(
                    "/api/agents/chat/terminal",
                    HttpMethod.GET,
                    new HttpEntity<>(terminalHeaders),
                    Map.class);
            assertEquals(HttpStatus.OK, terminal.getStatusCode());
            assertEquals(Boolean.TRUE, terminal.getBody().get("available"),
                    "Tailscale Serve / reverse-proxied same-origin terminal probe must succeed");
        } finally {
            if (prevWorkDir == null) System.clearProperty(WebChatContext.WORKING_DIRECTORY);
            else System.setProperty(WebChatContext.WORKING_DIRECTORY, prevWorkDir);
        }
    }
}
