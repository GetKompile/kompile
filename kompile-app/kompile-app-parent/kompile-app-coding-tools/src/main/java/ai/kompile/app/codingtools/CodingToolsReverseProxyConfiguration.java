/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.app.codingtools;

import org.apache.catalina.valves.RemoteIpValve;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Lets Coding Tools ({@code kompile-app-coding-tools}) sit behind a TLS-terminating reverse proxy,
 * Tailscale Serve, or private network gateway and still observe the request scheme, host,
 * port, and client IP the browser used.
 */
@Configuration(proxyBeanMethods = false)
public class CodingToolsReverseProxyConfiguration {

    @Bean
    WebServerFactoryCustomizer<TomcatServletWebServerFactory> codingToolsReverseProxyCustomizer() {
        return factory -> factory.addEngineValves(codingToolsReverseProxyValve());
    }

    static RemoteIpValve codingToolsReverseProxyValve() {
        RemoteIpValve valve = new RemoteIpValve();
        valve.setRemoteIpHeader("X-Forwarded-For");
        valve.setProtocolHeader("X-Forwarded-Proto");
        valve.setHostHeader("X-Forwarded-Host");
        valve.setPortHeader("X-Forwarded-Port");
        return valve;
    }
}
