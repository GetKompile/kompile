/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.channel.runtime;

import ai.kompile.cli.common.http.KompileHttpClient;
import ai.kompile.gateway.core.gateway.channel.DefaultTelegramApiClient;
import ai.kompile.kclaw.gateway.channel.DefaultDiscordApiClient;
import ai.kompile.kclaw.gateway.channel.DefaultSlackApiClient;
import ai.kompile.kclaw.gateway.channel.DefaultWhatsAppApiClient;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.net.http.HttpClient;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertSame;

class ChannelClientHttpPoolingTest {

    @Test
    void defaultChannelClientsReuseSharedHttpClient() throws Exception {
        HttpClient expected = KompileHttpClient.sharedHttpClient(Duration.ofSeconds(10));

        DefaultTelegramApiClient telegram1 = new DefaultTelegramApiClient("token-a");
        DefaultTelegramApiClient telegram2 = new DefaultTelegramApiClient("token-b");
        DefaultDiscordApiClient discord = new DefaultDiscordApiClient();
        DefaultSlackApiClient slack = new DefaultSlackApiClient();
        DefaultWhatsAppApiClient whatsapp = new DefaultWhatsAppApiClient();

        assertSame(expected, readHttpClient(telegram1));
        assertSame(expected, readHttpClient(telegram2));
        assertSame(expected, readHttpClient(discord));
        assertSame(expected, readHttpClient(slack));
        assertSame(expected, readHttpClient(whatsapp));
    }

    private static HttpClient readHttpClient(Object client) throws Exception {
        Field f = client.getClass().getDeclaredField("httpClient");
        f.setAccessible(true);
        return (HttpClient) f.get(client);
    }
}
