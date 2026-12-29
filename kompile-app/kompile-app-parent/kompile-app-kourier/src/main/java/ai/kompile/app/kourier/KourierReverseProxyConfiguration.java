/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package ai.kompile.app.kourier;

import org.apache.catalina.valves.RemoteIpValve;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Lets Kourier ({@code kompile-app-kourier}) sit behind a TLS-terminating reverse proxy,
 * Tailscale Serve, or private network gateway and still observe the request scheme, host,
 * port, and client IP the browser used.
 */
@Configuration(proxyBeanMethods = false)
public class KourierReverseProxyConfiguration {

    @Bean
    WebServerFactoryCustomizer<TomcatServletWebServerFactory> kourierReverseProxyCustomizer() {
        return factory -> factory.addEngineValves(kourierReverseProxyValve());
    }

    static RemoteIpValve kourierReverseProxyValve() {
        RemoteIpValve valve = new RemoteIpValve();
        valve.setRemoteIpHeader("X-Forwarded-For");
        valve.setProtocolHeader("X-Forwarded-Proto");
        valve.setHostHeader("X-Forwarded-Host");
        valve.setPortHeader("X-Forwarded-Port");
        return valve;
    }
}
