/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.evaluation.benchmark;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class Tau2BenchmarkTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String MINI_DB = """
            {
              "users": {
                "yusuf_rossi_9620": {
                  "user_id": "yusuf_rossi_9620",
                  "name": {"first_name": "Yusuf", "last_name": "Rossi"},
                  "address": {"address1": "763 Broadway", "address2": "Suite 135", "city": "Philadelphia", "country": "USA", "state": "PA", "zip": "19122"},
                  "email": "yusuf.rossi@example.com",
                  "payment_methods": {
                    "credit_card_9513926": {"source": "credit_card", "brand": "visa", "last_four": "1234", "id": "credit_card_9513926"},
                    "gift_card_100": {"source": "gift_card", "balance": 100.0, "id": "gift_card_100"}
                  },
                  "orders": ["#W2378156", "#W9999999"]
                }
              },
              "products": {
                "1656367028": {
                  "name": "Mechanical Keyboard",
                  "product_id": "1656367028",
                  "variants": {
                    "1151293680": {"item_id": "1151293680", "options": {"switch": "linear", "backlight": "RGB"}, "available": true, "price": 120.0},
                    "7706410293": {"item_id": "7706410293", "options": {"switch": "clicky", "backlight": "none"}, "available": true, "price": 135.5}
                  }
                }
              },
              "orders": {
                "#W2378156": {
                  "order_id": "#W2378156",
                  "user_id": "yusuf_rossi_9620",
                  "address": {"address1": "763 Broadway", "address2": "Suite 135", "city": "Philadelphia", "country": "USA", "state": "PA", "zip": "19122"},
                  "items": [
                    {"name": "Mechanical Keyboard", "product_id": "1656367028", "item_id": "1151293680", "price": 120.0, "options": {"switch": "linear", "backlight": "RGB"}}
                  ],
                  "fulfillments": [{"tracking_id": ["T1"], "item_ids": ["1151293680"]}],
                  "status": "delivered",
                  "payment_history": [{"transaction_type": "payment", "amount": 120.0, "payment_method_id": "credit_card_9513926"}]
                },
                "#W9999999": {
                  "order_id": "#W9999999",
                  "user_id": "yusuf_rossi_9620",
                  "address": {"address1": "763 Broadway", "address2": "Suite 135", "city": "Philadelphia", "country": "USA", "state": "PA", "zip": "19122"},
                  "items": [
                    {"name": "Mechanical Keyboard", "product_id": "1656367028", "item_id": "1151293680", "price": 120.0, "options": {"switch": "linear", "backlight": "RGB"}}
                  ],
                  "fulfillments": [],
                  "status": "pending",
                  "payment_history": [{"transaction_type": "payment", "amount": 120.0, "payment_method_id": "gift_card_100"}]
                }
              }
            }
            """;

    @Test
    void retailMcpServerToolsAndDeterministicDbHashVerification(@TempDir Path tempDir) throws Exception {
        assertEquals(16, Tau2RetailMcpServer.buildToolList().size());
        assertEquals("15.5", Tau2RetailMcpServer.calculate("(135.5 - 120.0)"));

        Path cleanDb = tempDir.resolve("clean.json");
        Path agentDb = tempDir.resolve("agent.json");
        Path trace = tempDir.resolve("trace.jsonl");
        Files.writeString(cleanDb, MINI_DB, StandardCharsets.UTF_8);
        Files.writeString(agentDb, MINI_DB, StandardCharsets.UTF_8);

        Tau2RetailMcpServer server = new Tau2RetailMcpServer(agentDb, trace);
        ObjectNode lookup = MAPPER.createObjectNode()
                .put("first_name", "Yusuf").put("last_name", "Rossi").put("zip", "19122");
        ObjectNode lookupRes = server.invokeTool("find_user_id_by_name_zip", lookup);
        assertFalse(lookupRes.path("isError").asBoolean());
        assertEquals("yusuf_rossi_9620", lookupRes.path("content").get(0).path("text").asText());

        // Exchange delivered item
        ObjectNode exArgs = MAPPER.createObjectNode();
        exArgs.put("order_id", "#W2378156");
        exArgs.putArray("item_ids").add("1151293680");
        exArgs.putArray("new_item_ids").add("7706410293");
        exArgs.put("payment_method_id", "credit_card_9513926");
        ObjectNode exRes = server.invokeTool("exchange_delivered_order_items", exArgs);
        assertFalse(exRes.path("isError").asBoolean());
        assertTrue(exRes.path("content").get(0).path("text").asText().contains("exchange requested"));

        // Verify deterministic DB hash replay matches!
        Tau2BenchmarkRunner.RetailTask task = new Tau2BenchmarkRunner.RetailTask(
                "0", "retail", "Exchange keyboard", "Yusuf Rossi 19122", "", "",
                List.of(new Tau2BenchmarkRunner.ExpectedAction("exchange_delivered_order_items", exArgs)),
                List.of("15.50"));
        assertTrue(Tau2BenchmarkRunner.verifyExpectedDbState(task, cleanDb, agentDb, trace));
        assertTrue(Tau2BenchmarkRunner.verifyCommunicateInfo(List.of("15.50"), "The price difference is $15.50."));
        assertFalse(Tau2BenchmarkRunner.verifyCommunicateInfo(List.of("15.50"), "All done!"));

        // Cancel pending order refunds gift card immediately
        ObjectNode cancelArgs = MAPPER.createObjectNode()
                .put("order_id", "#W9999999").put("reason", "ordered by mistake");
        ObjectNode cancelRes = server.invokeTool("cancel_pending_order", cancelArgs);
        assertFalse(cancelRes.path("isError").asBoolean());
        ObjectNode userRes = server.invokeTool("get_user_details",
                MAPPER.createObjectNode().put("user_id", "yusuf_rossi_9620"));
        assertTrue(userRes.path("content").get(0).path("text").asText().contains("220.0"));
    }

    @Test
    void passHatKComputesExactUnbiasedSierraEstimator() {
        // 2 tasks, 3 trials each: task 0 passes 3/3 (C(3,2)/C(3,2)=1.0), task 1 passes 2/3 (C(2,2)/C(3,2)=1/3)
        double passHat2 = Tau2BenchmarkRunner.computePassHatK(List.of(3, 2), 3, 2);
        assertEquals((1.0 + 1.0 / 3.0) / 2.0, passHat2, 1e-6);
        double passHat3 = Tau2BenchmarkRunner.computePassHatK(List.of(3, 2), 3, 3);
        assertEquals(0.5, passHat3, 1e-6);
    }
}
