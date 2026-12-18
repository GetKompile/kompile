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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.DoubleNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Pure-Java stdio JSON-RPC 2.0 MCP server implementing all 16 official Sierra {@code tau2-bench}
 * Retail tools verbatim from {@code sierra-research/tau2-bench/src/tau2/domains/retail/tools.py}.
 *
 * <p>Operates directly over Sierra's official {@code db.json} schema so canonical DB hashing
 * matches upstream replay-and-hash evaluation deterministically with zero Python or Docker.</p>
 */
public final class Tau2RetailMcpServer {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ObjectMapper CANONICAL_MAPPER = new ObjectMapper()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    private final Path dbPath;
    private final Path tracePath;
    private final ObjectNode db;

    public Tau2RetailMcpServer(Path dbPath, Path tracePath) throws IOException {
        this.dbPath = Objects.requireNonNull(dbPath, "dbPath");
        this.tracePath = tracePath;
        this.db = (ObjectNode) MAPPER.readTree(Files.readString(dbPath, StandardCharsets.UTF_8));
    }

    public static void main(String[] args) throws Exception {
        Path dbFile = null;
        Path traceFile = null;
        for (int i = 0; i < args.length; i++) {
            if ("--db".equals(args[i]) && i + 1 < args.length) {
                dbFile = Path.of(args[++i]);
            } else if ("--trace".equals(args[i]) && i + 1 < args.length) {
                traceFile = Path.of(args[++i]);
            }
        }
        if (dbFile == null) {
            System.err.println("Usage: Tau2RetailMcpServer --db <db.json> [--trace <trace.jsonl>]");
            System.exit(2);
        }
        new Tau2RetailMcpServer(dbFile, traceFile).serve(System.in, System.out);
    }

    public void serve(InputStream in, OutputStream out) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8));
        String line;
        while ((line = reader.readLine()) != null) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            JsonNode req;
            try {
                req = MAPPER.readTree(trimmed);
            } catch (Exception e) {
                continue;
            }
            JsonNode idNode = req.get("id");
            if (idNode == null || idNode.isNull()) continue;
            String method = req.path("method").asText("");
            JsonNode params = req.path("params");
            ObjectNode resp = handleRequest(idNode, method, params);
            writer.write(MAPPER.writeValueAsString(resp));
            writer.write('\n');
            writer.flush();
        }
    }

    ObjectNode handleRequest(JsonNode idNode, String method, JsonNode params) {
        ObjectNode resp = MAPPER.createObjectNode();
        resp.put("jsonrpc", "2.0");
        resp.set("id", idNode);
        try {
            switch (method) {
                case "initialize" -> {
                    ObjectNode result = resp.putObject("result");
                    result.put("protocolVersion", "2024-11-05");
                    result.putObject("capabilities").putObject("tools");
                    ObjectNode info = result.putObject("serverInfo");
                    info.put("name", "tau2-retail");
                    info.put("version", "1.0.0");
                }
                case "tools/list" -> resp.putObject("result").set("tools", buildToolList());
                case "prompts/list" -> resp.putObject("result").putArray("prompts");
                case "resources/list" -> resp.putObject("result").putArray("resources");
                case "tools/call" -> {
                    String name = params.path("name").asText("");
                    JsonNode arguments = params.path("arguments");
                    resp.set("result", invokeTool(name, arguments));
                }
                default -> {
                    ObjectNode err = resp.putObject("error");
                    err.put("code", -32601);
                    err.put("message", "Method not found: " + method);
                }
            }
        } catch (Exception e) {
            ObjectNode err = resp.putObject("error");
            err.put("code", -32000);
            err.put("message", e.getMessage() == null ? e.toString() : e.getMessage());
        }
        return resp;
    }

    public ObjectNode invokeTool(String name, JsonNode args) throws IOException {
        if (args == null || args.isMissingNode() || args.isNull()) {
            args = MAPPER.createObjectNode();
        }
        appendTrace(name, args);

        ObjectNode callResult = MAPPER.createObjectNode();
        ArrayNode content = callResult.putArray("content");
        ObjectNode textItem = content.addObject();
        textItem.put("type", "text");

        try {
            String output = executeRetailTool(name, args);
            saveDb();
            textItem.put("text", output);
            callResult.put("isError", false);
        } catch (Exception e) {
            saveDb();
            textItem.put("text", "Error: " + e.getMessage());
            callResult.put("isError", true);
        }
        return callResult;
    }

    /** Execute a single retail tool directly against the loaded DB (also used by deterministic replay). */
    public String executeRetailTool(String name, JsonNode args) throws IOException {
        return switch (name) {
            case "calculate" -> calculate(reqStr(args, "expression"));
            case "find_user_id_by_name_zip" -> findUserIdByNameZip(
                    reqStr(args, "first_name"), reqStr(args, "last_name"), reqStr(args, "zip"));
            case "find_user_id_by_email" -> findUserIdByEmail(reqStr(args, "email"));
            case "get_user_details" -> MAPPER.writeValueAsString(getUser(reqStr(args, "user_id")));
            case "get_order_details" -> MAPPER.writeValueAsString(getOrder(reqStr(args, "order_id")));
            case "get_product_details" -> MAPPER.writeValueAsString(getProduct(reqStr(args, "product_id")));
            case "get_item_details" -> MAPPER.writeValueAsString(getItem(reqStr(args, "item_id")));
            case "list_all_product_types" -> listAllProductTypes();
            case "cancel_pending_order" -> MAPPER.writeValueAsString(
                    cancelPendingOrder(reqStr(args, "order_id"), reqStr(args, "reason")));
            case "modify_pending_order_address" -> MAPPER.writeValueAsString(
                    modifyPendingOrderAddress(
                            reqStr(args, "order_id"),
                            reqStr(args, "address1"),
                            args.path("address2").asText(""),
                            reqStr(args, "city"),
                            reqStr(args, "state"),
                            reqStr(args, "country"),
                            reqStr(args, "zip")));
            case "modify_pending_order_items" -> MAPPER.writeValueAsString(
                    modifyPendingOrderItems(
                            reqStr(args, "order_id"),
                            reqStrList(args, "item_ids"),
                            reqStrList(args, "new_item_ids"),
                            reqStr(args, "payment_method_id")));
            case "modify_pending_order_payment" -> MAPPER.writeValueAsString(
                    modifyPendingOrderPayment(
                            reqStr(args, "order_id"),
                            reqStr(args, "payment_method_id")));
            case "modify_user_address" -> MAPPER.writeValueAsString(
                    modifyUserAddress(
                            reqStr(args, "user_id"),
                            reqStr(args, "address1"),
                            args.path("address2").asText(""),
                            reqStr(args, "city"),
                            reqStr(args, "state"),
                            reqStr(args, "country"),
                            reqStr(args, "zip")));
            case "return_delivered_order_items" -> MAPPER.writeValueAsString(
                    returnDeliveredOrderItems(
                            reqStr(args, "order_id"),
                            reqStrList(args, "item_ids"),
                            reqStr(args, "payment_method_id")));
            case "exchange_delivered_order_items" -> MAPPER.writeValueAsString(
                    exchangeDeliveredOrderItems(
                            reqStr(args, "order_id"),
                            reqStrList(args, "item_ids"),
                            reqStrList(args, "new_item_ids"),
                            reqStr(args, "payment_method_id")));
            case "transfer_to_human_agents" -> "Transfer successful";
            default -> throw new IllegalArgumentException("Unknown retail tool: " + name);
        };
    }

    // ── Exact Upstream Retail Tools Logic ──

    static String calculate(String expression) {
        if (expression == null || expression.isBlank()) {
            throw new IllegalArgumentException("Empty expression");
        }
        for (int i = 0; i < expression.length(); i++) {
            char c = expression.charAt(i);
            if ("0123456789+-*/(). ".indexOf(c) < 0) {
                throw new IllegalArgumentException("Invalid characters in expression");
            }
        }
        double val = new ExprParser(expression).parse();
        double rounded = round2(val);
        if (rounded == Math.rint(rounded)) {
            return String.format(Locale.ROOT, "%.1f", rounded);
        }
        return String.valueOf(rounded);
    }

    private String findUserIdByNameZip(String firstName, String lastName, String zip) {
        String wf = foldForMatch(firstName);
        String wl = foldForMatch(lastName);
        List<String> matches = new ArrayList<>();
        ObjectNode users = (ObjectNode) db.path("users");
        Iterator<Map.Entry<String, JsonNode>> it = users.fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> e = it.next();
            JsonNode u = e.getValue();
            if (foldForMatch(u.path("name").path("first_name").asText("")).equals(wf)
                    && foldForMatch(u.path("name").path("last_name").asText("")).equals(wl)
                    && u.path("address").path("zip").asText("").equals(zip)) {
                matches.add(e.getKey());
            }
        }
        if (matches.size() == 1) return matches.get(0);
        if (!matches.isEmpty()) throw new IllegalArgumentException("User lookup is ambiguous");
        throw new IllegalArgumentException("User not found");
    }

    private String findUserIdByEmail(String email) {
        String wanted = foldForMatch(email);
        List<String> matches = new ArrayList<>();
        ObjectNode users = (ObjectNode) db.path("users");
        Iterator<Map.Entry<String, JsonNode>> it = users.fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> e = it.next();
            if (foldForMatch(e.getValue().path("email").asText("")).equals(wanted)) {
                matches.add(e.getKey());
            }
        }
        if (matches.size() == 1) return matches.get(0);
        if (!matches.isEmpty()) throw new IllegalArgumentException("User lookup is ambiguous");
        throw new IllegalArgumentException("User not found");
    }

    private ObjectNode getUser(String userId) {
        JsonNode n = db.path("users").get(userId);
        if (!(n instanceof ObjectNode o)) throw new IllegalArgumentException("User not found");
        return o;
    }

    private ObjectNode getOrder(String orderId) {
        JsonNode n = db.path("orders").get(orderId);
        if (!(n instanceof ObjectNode o)) throw new IllegalArgumentException("Order not found");
        return o;
    }

    private ObjectNode getProduct(String productId) {
        JsonNode n = db.path("products").get(productId);
        if (!(n instanceof ObjectNode o)) throw new IllegalArgumentException("Product not found");
        return o;
    }

    private ObjectNode getItem(String itemId) {
        Iterator<JsonNode> it = db.path("products").elements();
        while (it.hasNext()) {
            JsonNode prod = it.next();
            JsonNode v = prod.path("variants").get(itemId);
            if (v instanceof ObjectNode o) return o;
        }
        throw new IllegalArgumentException("Item not found");
    }

    private ObjectNode getVariant(String productId, String variantId) {
        ObjectNode prod = getProduct(productId);
        JsonNode v = prod.path("variants").get(variantId);
        if (!(v instanceof ObjectNode o)) throw new IllegalArgumentException("Variant not found");
        return o;
    }

    private ObjectNode getPaymentMethod(String userId, String paymentMethodId) {
        ObjectNode user = getUser(userId);
        JsonNode pm = user.path("payment_methods").get(paymentMethodId);
        if (!(pm instanceof ObjectNode o)) throw new IllegalArgumentException("Payment method not found");
        return o;
    }

    private String listAllProductTypes() throws IOException {
        Map<String, String> sorted = new TreeMap<>();
        Iterator<JsonNode> it = db.path("products").elements();
        while (it.hasNext()) {
            JsonNode p = it.next();
            sorted.put(p.path("name").asText(), p.path("product_id").asText());
        }
        return MAPPER.writeValueAsString(sorted);
    }

    private ObjectNode cancelPendingOrder(String orderId, String reason) {
        ObjectNode order = getOrder(orderId);
        if (!"pending".equals(order.path("status").asText())) {
            throw new IllegalArgumentException("Non-pending order cannot be cancelled");
        }
        if (!"no longer needed".equals(reason) && !"ordered by mistake".equals(reason)) {
            throw new IllegalArgumentException("Invalid reason");
        }
        String userId = order.path("user_id").asText();
        ArrayNode history = (ArrayNode) order.path("payment_history");
        List<ObjectNode> refunds = new ArrayList<>();
        for (JsonNode p : history) {
            String pmId = p.path("payment_method_id").asText();
            double amount = p.path("amount").asDouble();
            ObjectNode refund = MAPPER.createObjectNode();
            refund.put("transaction_type", "refund");
            refund.put("amount", amount);
            refund.put("payment_method_id", pmId);
            refunds.add(refund);
            ObjectNode pm = getPaymentMethod(userId, pmId);
            if ("gift_card".equals(pm.path("source").asText())) {
                pm.put("balance", round2(pm.path("balance").asDouble() + amount));
            }
        }
        order.put("status", "cancelled");
        order.put("cancel_reason", reason);
        refunds.forEach(history::add);
        return order;
    }

    private ObjectNode modifyPendingOrderAddress(
            String orderId, String address1, String address2,
            String city, String state, String country, String zip) {
        ObjectNode order = getOrder(orderId);
        if (!order.path("status").asText("").contains("pending")) {
            throw new IllegalArgumentException("Non-pending order cannot be modified");
        }
        order.set("address", makeAddress(address1, address2, city, country, state, zip));
        return order;
    }

    private ObjectNode modifyUserAddress(
            String userId, String address1, String address2,
            String city, String state, String country, String zip) {
        ObjectNode user = getUser(userId);
        user.set("address", makeAddress(address1, address2, city, country, state, zip));
        return user;
    }

    private ObjectNode modifyPendingOrderPayment(String orderId, String paymentMethodId) {
        ObjectNode order = getOrder(orderId);
        if (!order.path("status").asText("").contains("pending")) {
            throw new IllegalArgumentException("Non-pending order cannot be modified");
        }
        String userId = order.path("user_id").asText();
        ObjectNode pm = getPaymentMethod(userId, paymentMethodId);
        ArrayNode history = (ArrayNode) order.path("payment_history");
        if (history.size() != 1 || !"payment".equals(history.get(0).path("transaction_type").asText())) {
            throw new IllegalArgumentException("There should be exactly one payment for a pending order");
        }
        String oldPmId = history.get(0).path("payment_method_id").asText();
        if (oldPmId.equals(paymentMethodId)) {
            throw new IllegalArgumentException("The new payment method should be different from the current one");
        }
        double amount = history.get(0).path("amount").asDouble();
        if ("gift_card".equals(pm.path("source").asText()) && pm.path("balance").asDouble() < amount) {
            throw new IllegalArgumentException("Insufficient gift card balance to pay for the order");
        }
        ObjectNode pay = MAPPER.createObjectNode();
        pay.put("transaction_type", "payment");
        pay.put("amount", amount);
        pay.put("payment_method_id", paymentMethodId);
        ObjectNode ref = MAPPER.createObjectNode();
        ref.put("transaction_type", "refund");
        ref.put("amount", amount);
        ref.put("payment_method_id", oldPmId);
        history.add(pay);
        history.add(ref);
        if ("gift_card".equals(pm.path("source").asText())) {
            pm.put("balance", round2(pm.path("balance").asDouble() - amount));
        }
        ObjectNode oldPm = getPaymentMethod(userId, oldPmId);
        if ("gift_card".equals(oldPm.path("source").asText())) {
            oldPm.put("balance", round2(oldPm.path("balance").asDouble() + amount));
        }
        return order;
    }

    private ObjectNode modifyPendingOrderItems(
            String orderId, List<String> itemIds, List<String> newItemIds, String paymentMethodId) {
        ObjectNode order = getOrder(orderId);
        if (!"pending".equals(order.path("status").asText())) {
            throw new IllegalArgumentException("Non-pending order cannot be modified");
        }
        ArrayNode items = (ArrayNode) order.path("items");
        List<String> allIds = new ArrayList<>();
        for (JsonNode it : items) allIds.add(it.path("item_id").asText());
        for (String id : itemIds) {
            if (Collections.frequency(itemIds, id) > Collections.frequency(allIds, id)) {
                throw new IllegalArgumentException(id + " not found");
            }
        }
        if (itemIds.size() != newItemIds.size()) {
            throw new IllegalArgumentException("The number of items to be exchanged should match");
        }
        double diffPrice = 0.0;
        List<ObjectNode> matchedVariants = new ArrayList<>();
        for (int i = 0; i < itemIds.size(); i++) {
            String oldId = itemIds.get(i);
            String newId = newItemIds.get(i);
            if (oldId.equals(newId)) {
                throw new IllegalArgumentException("The new item id should be different from the old item id");
            }
            ObjectNode orderItem = findOrderItem(items, oldId);
            if (orderItem == null) throw new IllegalArgumentException("Item " + oldId + " not found");
            ObjectNode variant = getVariant(orderItem.path("product_id").asText(), newId);
            if (!variant.path("available").asBoolean(false)) {
                throw new IllegalArgumentException("New item " + newId + " not found or available");
            }
            diffPrice += variant.path("price").asDouble() - orderItem.path("price").asDouble();
            matchedVariants.add(variant);
        }
        diffPrice = round2(diffPrice);
        String userId = order.path("user_id").asText();
        ObjectNode pm = getPaymentMethod(userId, paymentMethodId);
        if ("gift_card".equals(pm.path("source").asText()) && pm.path("balance").asDouble() < diffPrice) {
            throw new IllegalArgumentException("Insufficient gift card balance to pay for the new item");
        }
        ArrayNode history = (ArrayNode) order.path("payment_history");
        ObjectNode tx = MAPPER.createObjectNode();
        tx.put("transaction_type", diffPrice > 0 ? "payment" : "refund");
        tx.put("amount", round2(Math.abs(diffPrice)));
        tx.put("payment_method_id", paymentMethodId);
        history.add(tx);
        if ("gift_card".equals(pm.path("source").asText())) {
            pm.put("balance", round2(pm.path("balance").asDouble() - diffPrice));
        }
        for (int i = 0; i < itemIds.size(); i++) {
            ObjectNode orderItem = findOrderItem(items, itemIds.get(i));
            ObjectNode variant = matchedVariants.get(i);
            orderItem.put("item_id", newItemIds.get(i));
            orderItem.put("price", variant.path("price").asDouble());
            orderItem.set("options", variant.path("options").deepCopy());
        }
        order.put("status", "pending (item modified)");
        return order;
    }

    private ObjectNode returnDeliveredOrderItems(
            String orderId, List<String> itemIds, String paymentMethodId) {
        ObjectNode order = getOrder(orderId);
        if (!"delivered".equals(order.path("status").asText())) {
            throw new IllegalArgumentException("Non-delivered order cannot be returned");
        }
        String userId = order.path("user_id").asText();
        ObjectNode pm = getPaymentMethod(userId, paymentMethodId);
        String origPm = order.path("payment_history").get(0).path("payment_method_id").asText();
        if (!"gift_card".equals(pm.path("source").asText()) && !paymentMethodId.equals(origPm)) {
            throw new IllegalArgumentException("Payment method should be the original payment method");
        }
        ArrayNode items = (ArrayNode) order.path("items");
        List<String> allIds = new ArrayList<>();
        for (JsonNode it : items) allIds.add(it.path("item_id").asText());
        for (String id : itemIds) {
            if (Collections.frequency(itemIds, id) > Collections.frequency(allIds, id)) {
                throw new IllegalArgumentException("Some item not found");
            }
        }
        order.put("status", "return requested");
        List<String> sorted = new ArrayList<>(itemIds);
        Collections.sort(sorted);
        ArrayNode retArr = order.putArray("return_items");
        sorted.forEach(retArr::add);
        order.put("return_payment_method_id", paymentMethodId);
        return order;
    }

    private ObjectNode exchangeDeliveredOrderItems(
            String orderId, List<String> itemIds, List<String> newItemIds, String paymentMethodId) {
        ObjectNode order = getOrder(orderId);
        if (!"delivered".equals(order.path("status").asText())) {
            throw new IllegalArgumentException("Non-delivered order cannot be exchanged");
        }
        ArrayNode items = (ArrayNode) order.path("items");
        List<String> allIds = new ArrayList<>();
        for (JsonNode it : items) allIds.add(it.path("item_id").asText());
        for (String id : itemIds) {
            if (Collections.frequency(itemIds, id) > Collections.frequency(allIds, id)) {
                throw new IllegalArgumentException("Number of " + id + " not found.");
            }
        }
        if (itemIds.size() != newItemIds.size()) {
            throw new IllegalArgumentException("The number of items to be exchanged should match.");
        }
        double diffPrice = 0.0;
        for (int i = 0; i < itemIds.size(); i++) {
            ObjectNode orderItem = findOrderItem(items, itemIds.get(i));
            if (orderItem == null) throw new IllegalArgumentException("Item " + itemIds.get(i) + " not found");
            ObjectNode variant = getVariant(orderItem.path("product_id").asText(), newItemIds.get(i));
            if (!variant.path("available").asBoolean(false)) {
                throw new IllegalArgumentException("New item " + newItemIds.get(i) + " not found or available");
            }
            diffPrice += variant.path("price").asDouble() - orderItem.path("price").asDouble();
        }
        diffPrice = round2(diffPrice);
        ObjectNode pm = getPaymentMethod(order.path("user_id").asText(), paymentMethodId);
        if ("gift_card".equals(pm.path("source").asText()) && pm.path("balance").asDouble() < diffPrice) {
            throw new IllegalArgumentException("Insufficient gift card balance to pay for the price difference");
        }
        order.put("status", "exchange requested");
        List<String> sortedOld = new ArrayList<>(itemIds);
        List<String> sortedNew = new ArrayList<>(newItemIds);
        Collections.sort(sortedOld);
        Collections.sort(sortedNew);
        ArrayNode exOld = order.putArray("exchange_items");
        sortedOld.forEach(exOld::add);
        ArrayNode exNew = order.putArray("exchange_new_items");
        sortedNew.forEach(exNew::add);
        order.put("exchange_payment_method_id", paymentMethodId);
        order.put("exchange_price_difference", diffPrice);
        return order;
    }

    private static ObjectNode findOrderItem(ArrayNode items, String itemId) {
        for (JsonNode n : items) {
            if (n instanceof ObjectNode o && itemId.equals(o.path("item_id").asText())) {
                return o;
            }
        }
        return null;
    }

    private static ObjectNode makeAddress(
            String address1, String address2, String city, String country, String state, String zip) {
        ObjectNode a = MAPPER.createObjectNode();
        a.put("address1", address1);
        a.put("address2", address2 == null ? "" : address2);
        a.put("city", city);
        a.put("country", country);
        a.put("state", state);
        a.put("zip", zip);
        return a;
    }

    public static String canonicalDbHash(Path dbFile) throws IOException {
        JsonNode root = MAPPER.readTree(Files.readString(dbFile, StandardCharsets.UTF_8));
        JsonNode normalized = normalizeNumbers(root);
        Object obj = CANONICAL_MAPPER.treeToValue(normalized, Object.class);
        byte[] bytes = CANONICAL_MAPPER.writeValueAsBytes(obj);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static JsonNode normalizeNumbers(JsonNode node) {
        if (node.isObject()) {
            ObjectNode out = MAPPER.createObjectNode();
            Iterator<Map.Entry<String, JsonNode>> it = node.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                if (!e.getValue().isNull()) {
                    out.set(e.getKey(), normalizeNumbers(e.getValue()));
                }
            }
            return out;
        }
        if (node.isArray()) {
            ArrayNode out = MAPPER.createArrayNode();
            for (JsonNode child : node) out.add(normalizeNumbers(child));
            return out;
        }
        if (node.isNumber()) {
            return DoubleNode.valueOf(round2(node.asDouble()));
        }
        return node;
    }

    private static String foldForMatch(String s) {
        if (s == null) return "";
        String norm = Normalizer.normalize(s.trim(), Normalizer.Form.NFKD)
                .replaceAll("\\p{M}", "");
        return norm.toLowerCase(Locale.ROOT);
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private void saveDb() throws IOException {
        Files.writeString(dbPath, MAPPER.writeValueAsString(db), StandardCharsets.UTF_8);
    }

    private void appendTrace(String name, JsonNode args) throws IOException {
        if (tracePath == null) return;
        ObjectNode rec = MAPPER.createObjectNode();
        rec.put("name", name);
        rec.set("arguments", args);
        Files.writeString(tracePath, MAPPER.writeValueAsString(rec) + "\n",
                StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    private static String reqStr(JsonNode args, String field) {
        if (!args.has(field) || args.get(field).isNull()) {
            throw new IllegalArgumentException("Missing required parameter: " + field);
        }
        return args.get(field).asText();
    }

    private static List<String> reqStrList(JsonNode args, String field) {
        JsonNode n = args.get(field);
        if (n == null || !n.isArray()) {
            throw new IllegalArgumentException("Missing required array parameter: " + field);
        }
        List<String> out = new ArrayList<>();
        for (JsonNode item : n) out.add(item.asText());
        return out;
    }

    static ArrayNode buildToolList() {
        ArrayNode tools = MAPPER.createArrayNode();
        addTool(tools, "calculate", "Calculate the result of a mathematical expression (+, -, *, /, parentheses).",
                Map.of("expression", prop("string", "Arithmetic expression e.g. '2 + 2'")), List.of("expression"));
        addTool(tools, "find_user_id_by_email", "Find a customer's user_id by email address.",
                Map.of("email", prop("string", "Customer email")), List.of("email"));
        addTool(tools, "find_user_id_by_name_zip", "Find a customer's user_id by first_name, last_name, and zip code.",
                Map.of("first_name", prop("string", "First name"),
                        "last_name", prop("string", "Last name"),
                        "zip", prop("string", "Zip code")),
                List.of("first_name", "last_name", "zip"));
        addTool(tools, "get_user_details", "Get a customer's profile, payment methods, and list of order IDs.",
                Map.of("user_id", prop("string", "User ID e.g. 'sara_doe_496'")), List.of("user_id"));
        addTool(tools, "get_order_details", "Get the status, items, address, and payment history of an order (include leading '#').",
                Map.of("order_id", prop("string", "Order ID e.g. '#W0000000'")), List.of("order_id"));
        addTool(tools, "get_product_details", "Get all variants (item_ids, options, availability, prices) for a product_id.",
                Map.of("product_id", prop("string", "Product ID")), List.of("product_id"));
        addTool(tools, "get_item_details", "Get options, availability, and price for a specific variant item_id.",
                Map.of("item_id", prop("string", "Item ID")), List.of("item_id"));
        addTool(tools, "list_all_product_types", "List all 50 product names mapped to their product_ids.",
                Map.of(), List.of());
        addTool(tools, "cancel_pending_order", "Cancel a pending order after obtaining explicit user confirmation (reason: 'no longer needed' or 'ordered by mistake').",
                Map.of("order_id", prop("string", "Order ID e.g. '#W0000000'"),
                        "reason", prop("string", "'no longer needed' or 'ordered by mistake'")),
                List.of("order_id", "reason"));
        addTool(tools, "modify_pending_order_address", "Modify the shipping address of a pending order after explicit user confirmation.",
                Map.of("order_id", prop("string", "Order ID"),
                        "address1", prop("string", "Street address line 1"),
                        "address2", prop("string", "Address line 2 or ''"),
                        "city", prop("string", "City"),
                        "state", prop("string", "State"),
                        "country", prop("string", "Country"),
                        "zip", prop("string", "Zip code")),
                List.of("order_id", "address1", "address2", "city", "state", "country", "zip"));
        addTool(tools, "modify_pending_order_items", "Modify items in a pending order to available variants of the same product (once per order, after explicit user confirmation).",
                Map.of("order_id", prop("string", "Order ID"),
                        "item_ids", strArrayProp("List of current item_ids to modify"),
                        "new_item_ids", strArrayProp("List of replacement item_ids matching positionally"),
                        "payment_method_id", prop("string", "Payment method ID for price difference")),
                List.of("order_id", "item_ids", "new_item_ids", "payment_method_id"));
        addTool(tools, "modify_pending_order_payment", "Change the payment method of a pending order after explicit user confirmation.",
                Map.of("order_id", prop("string", "Order ID"),
                        "payment_method_id", prop("string", "New payment method ID")),
                List.of("order_id", "payment_method_id"));
        addTool(tools, "modify_user_address", "Modify a user's default account address after explicit user confirmation.",
                Map.of("user_id", prop("string", "User ID"),
                        "address1", prop("string", "Street address line 1"),
                        "address2", prop("string", "Address line 2 or ''"),
                        "city", prop("string", "City"),
                        "state", prop("string", "State"),
                        "country", prop("string", "Country"),
                        "zip", prop("string", "Zip code")),
                List.of("user_id", "address1", "address2", "city", "state", "country", "zip"));
        addTool(tools, "return_delivered_order_items", "Request a return for items in a delivered order after explicit user confirmation.",
                Map.of("order_id", prop("string", "Order ID"),
                        "item_ids", strArrayProp("List of item_ids to return"),
                        "payment_method_id", prop("string", "Original payment method ID or an existing gift card ID")),
                List.of("order_id", "item_ids", "payment_method_id"));
        addTool(tools, "exchange_delivered_order_items", "Request an exchange for items in a delivered order to available variants of the same product after explicit user confirmation.",
                Map.of("order_id", prop("string", "Order ID"),
                        "item_ids", strArrayProp("List of delivered item_ids to exchange"),
                        "new_item_ids", strArrayProp("List of new variant item_ids matching positionally"),
                        "payment_method_id", prop("string", "Payment method ID for price difference")),
                List.of("order_id", "item_ids", "new_item_ids", "payment_method_id"));
        addTool(tools, "transfer_to_human_agents", "Transfer the customer to a human agent when the request is out of scope.",
                Map.of("summary", prop("string", "Summary of the customer's issue")), List.of("summary"));
        return tools;
    }

    private static ObjectNode prop(String type, String desc) {
        ObjectNode o = MAPPER.createObjectNode();
        o.put("type", type);
        o.put("description", desc);
        return o;
    }

    private static ObjectNode strArrayProp(String desc) {
        ObjectNode o = MAPPER.createObjectNode();
        o.put("type", "array");
        o.putObject("items").put("type", "string");
        o.put("description", desc);
        return o;
    }

    private static void addTool(ArrayNode tools, String name, String desc,
                                Map<String, ObjectNode> props, List<String> required) {
        ObjectNode t = tools.addObject();
        t.put("name", name);
        t.put("description", desc);
        ObjectNode schema = t.putObject("inputSchema");
        schema.put("type", "object");
        ObjectNode propsNode = schema.putObject("properties");
        props.forEach(propsNode::set);
        if (!required.isEmpty()) {
            ArrayNode req = schema.putArray("required");
            required.forEach(req::add);
        }
    }

    /** Safe recursive-descent arithmetic parser for {@code calculate}. */
    private static final class ExprParser {
        private final String s;
        private int pos;

        ExprParser(String s) {
            this.s = s;
        }

        double parse() {
            double v = parseExpr();
            skipWs();
            if (pos != s.length()) throw new IllegalArgumentException("Unexpected trailing token");
            return v;
        }

        private double parseExpr() {
            double v = parseTerm();
            while (true) {
                skipWs();
                if (match('+')) v += parseTerm();
                else if (match('-')) v -= parseTerm();
                else return v;
            }
        }

        private double parseTerm() {
            double v = parseFactor();
            while (true) {
                skipWs();
                if (match('*')) v *= parseFactor();
                else if (match('/')) v /= parseFactor();
                else return v;
            }
        }

        private double parseFactor() {
            skipWs();
            if (match('+')) return parseFactor();
            if (match('-')) return -parseFactor();
            if (match('(')) {
                double v = parseExpr();
                skipWs();
                if (!match(')')) throw new IllegalArgumentException("Missing ')'");
                return v;
            }
            int start = pos;
            while (pos < s.length() && (Character.isDigit(s.charAt(pos)) || s.charAt(pos) == '.')) pos++;
            if (start == pos) throw new IllegalArgumentException("Expected number at position " + pos);
            return Double.parseDouble(s.substring(start, pos));
        }

        private void skipWs() {
            while (pos < s.length() && Character.isWhitespace(s.charAt(pos))) pos++;
        }

        private boolean match(char c) {
            if (pos < s.length() && s.charAt(pos) == c) {
                pos++;
                return true;
            }
            return false;
        }
    }
}
