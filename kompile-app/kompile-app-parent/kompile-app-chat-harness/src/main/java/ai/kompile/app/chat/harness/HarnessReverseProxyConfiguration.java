/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.app.chat.harness;

import ai.kompile.cli.common.ProductChatPolicy;
import org.apache.catalina.valves.RemoteIpValve;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Lets the slim Web Chat harness ({@code kompile-app-chat-harness}) sit behind a TLS-terminating
 * reverse proxy, Tailscale Serve, or private network gateway and still see the request scheme,
 * host, port, and client IP the browser used.
 *
 * <p>Uses Tomcat's default {@code RemoteIpValve} internal-proxy allowlist (loopback, RFC1918 LAN,
 * link-local, and RFC6598/Tailscale CGNAT {@code 100.64.0.0/10}) while skipping registration in
 * trusted-local product chat mode so {@code ProductChatHttpFilter} still observes and rejects raw
 * proxy headers there.</p>
 */
@Configuration(proxyBeanMethods = false)
public class HarnessReverseProxyConfiguration {

    @Bean
    WebServerFactoryCustomizer<TomcatServletWebServerFactory> harnessReverseProxyCustomizer() {
        return factory -> {
            if (ProductChatPolicy.configuredPath().isPresent()) {
                return;
            }
            factory.addEngineValves(harnessReverseProxyValve());
        };
    }

    static RemoteIpValve harnessReverseProxyValve() {
        RemoteIpValve valve = new RemoteIpValve();
        valve.setRemoteIpHeader("X-Forwarded-For");
        valve.setProtocolHeader("X-Forwarded-Proto");
        valve.setHostHeader("X-Forwarded-Host");
        valve.setPortHeader("X-Forwarded-Port");
        return valve;
    }
}
