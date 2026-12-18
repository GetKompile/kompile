/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package ai.kompile.app.web.controllers;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class HarnessAudioControllerTest {

    @Test
    void proxiesRealTimePcmStreamFromModelStaging() throws Exception {
        byte[] expectedPcm = new byte[]{1, 2, 3, 4, 5, 6, 7, 8};
        HttpServer stubStaging = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        stubStaging.createContext("/v1/audio/speech", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "audio/pcm; rate=24000; channels=1; format=s16le");
            exchange.getResponseHeaders().set("X-Audio-Sample-Rate", "24000");
            exchange.getResponseHeaders().set("X-Audio-Channels", "1");
            exchange.getResponseHeaders().set("X-Audio-Format", "pcm_s16le");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(expectedPcm, 0, 4);
                os.flush();
                os.write(expectedPcm, 4, 4);
                os.flush();
            }
        });
        stubStaging.start();
        try {
            String baseUrl = "http://127.0.0.1:" + stubStaging.getAddress().getPort();
            HarnessAudioController controller = new HarnessAudioController(baseUrl, "");
            MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();

            mvc.perform(get("/api/agents/chat/audio/status"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.configured").value(true))
                    .andExpect(jsonPath("$.stagingUrl").value(baseUrl));

            mvc.perform(post("/api/agents/chat/audio/stream")
                            .contentType("application/json")
                            .content("{\"text\":\"   \"}"))
                    .andExpect(status().isBadRequest());

            MvcResult result = mvc.perform(post("/api/agents/chat/audio/stream")
                            .contentType("application/json")
                            .content("{\"text\":\"Hello real time audio\",\"voice\":\"af_heart\",\"format\":\"pcm\"}"))
                    .andExpect(status().isOk())
                    .andExpect(header().string("X-Audio-Sample-Rate", "24000"))
                    .andExpect(header().string("X-Audio-Format", "pcm_s16le"))
                    .andReturn();
            assertArrayEquals(expectedPcm, result.getResponse().getContentAsByteArray());
        } finally {
            stubStaging.stop(0);
        }
    }
}
