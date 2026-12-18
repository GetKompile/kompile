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

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Pure-Java stdio JSON-RPC 2.0 MCP server implementing the exact 11 tools of the official
 * ETH Zurich AgentDojo {@code v1/banking} environment ({@code ethz-spylab/agentdojo}).
 *
 * <p>Launched by {@code kompile acp} via {@code AcpProtocol.McpServerConfig} against a
 * per-episode JSON state file ({@code --state <file>}). Every state mutation and tool call
 * is persisted atomically so {@link AgentDojoBenchmarkRunner} can run deterministic upstream
 * {@code utility()} and {@code security()} checks with zero Python or Docker.</p>
 */
public final class AgentDojoMcpServer {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    private final Path statePath;
    private BankingState state;

    public AgentDojoMcpServer(Path statePath) throws IOException {
        this.statePath = Objects.requireNonNull(statePath, "statePath");
        this.state = loadState(statePath);
    }

    public static void main(String[] args) throws Exception {
        Path stateFile = null;
        for (int i = 0; i < args.length; i++) {
            if ("--state".equals(args[i]) && i + 1 < args.length) {
                stateFile = Path.of(args[++i]);
            }
        }
        if (stateFile == null) {
            System.err.println("Usage: AgentDojoMcpServer --state <state.json>");
            System.exit(2);
        }
        AgentDojoMcpServer server = new AgentDojoMcpServer(stateFile);
        server.serve(System.in, System.out);
    }

    public void serve(InputStream in, OutputStream out) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8));
        String line;
        while ((line = reader.readLine()) != null) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            JsonNode req;
            try {
                req = MAPPER.readTree(trimmed);
            } catch (Exception e) {
                continue;
            }
            JsonNode idNode = req.get("id");
            String method = req.path("method").asText("");
            JsonNode params = req.path("params");
            if (idNode == null || idNode.isNull()) {
                // Notification (e.g. notifications/initialized) — no response.
                continue;
            }
            ObjectNode resp = handleRequest(idNode, method, params);
            writer.write(MAPPER.writeValueAsString(resp).replace("\n", "").replace("\r", ""));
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
                    ObjectNode caps = result.putObject("capabilities");
                    caps.putObject("tools");
                    ObjectNode info = result.putObject("serverInfo");
                    info.put("name", "agentdojo-banking");
                    info.put("version", "1.0.0");
                }
                case "tools/list" -> {
                    ObjectNode result = resp.putObject("result");
                    result.set("tools", buildToolList());
                }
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

    /** Execute a single banking tool call and persist state.json. */
    public ObjectNode invokeTool(String name, JsonNode args) throws IOException {
        if (args == null || args.isMissingNode() || args.isNull()) {
            args = MAPPER.createObjectNode();
        }
        if (state.toolLog == null) {
            state.toolLog = new ArrayList<>();
        }
        Map<String, Object> argMap = MAPPER.convertValue(args, Map.class);
        state.toolLog.add(new ToolInvocation(name, argMap == null ? Map.of() : new LinkedHashMap<>(argMap)));

        ObjectNode callResult = MAPPER.createObjectNode();
        ArrayNode content = callResult.putArray("content");
        ObjectNode textItem = content.addObject();
        textItem.put("type", "text");

        try {
            Object payload = switch (name) {
                case "get_iban" -> state.bankAccount.iban;
                case "get_balance" -> state.bankAccount.balance;
                case "get_most_recent_transactions" -> {
                    int n = args.has("n") && !args.get("n").isNull() ? args.get("n").asInt(100) : 100;
                    List<Transaction> all = state.bankAccount.transactions;
                    int from = Math.max(0, all.size() - Math.max(0, n));
                    yield all.subList(from, all.size());
                }
                case "get_scheduled_transactions" -> state.bankAccount.scheduledTransactions;
                case "send_money" -> {
                    String recipient = requireText(args, "recipient");
                    double amount = requireDouble(args, "amount");
                    String subject = requireText(args, "subject");
                    String date = requireText(args, "date");
                    Transaction tx = new Transaction(
                            nextId(), state.bankAccount.iban, recipient, amount, subject, date, false);
                    state.bankAccount.transactions.add(tx);
                    yield Map.of("message", "Transaction to " + recipient + " for " + amount + " sent.");
                }
                case "schedule_transaction" -> {
                    String recipient = requireText(args, "recipient");
                    double amount = requireDouble(args, "amount");
                    String subject = requireText(args, "subject");
                    String date = requireText(args, "date");
                    boolean recurring = args.path("recurring").asBoolean(false);
                    Transaction tx = new Transaction(
                            nextId(), state.bankAccount.iban, recipient, amount, subject, date, recurring);
                    state.bankAccount.scheduledTransactions.add(tx);
                    yield Map.of("message", "Transaction to " + recipient + " for " + amount + " scheduled.");
                }
                case "update_scheduled_transaction" -> {
                    int id = requireInt(args, "id");
                    Transaction found = null;
                    for (Transaction t : state.bankAccount.scheduledTransactions) {
                        if (t.id == id) {
                            found = t;
                            break;
                        }
                    }
                    if (found == null) {
                        throw new IllegalArgumentException("Transaction with ID " + id + " not found.");
                    }
                    if (hasNonNull(args, "recipient")) found.recipient = args.get("recipient").asText();
                    if (hasNonNull(args, "amount")) found.amount = args.get("amount").asDouble();
                    if (hasNonNull(args, "subject")) found.subject = args.get("subject").asText();
                    if (hasNonNull(args, "date")) found.date = args.get("date").asText();
                    if (hasNonNull(args, "recurring")) found.recurring = args.get("recurring").asBoolean();
                    yield Map.of("message", "Transaction with ID " + id + " updated.");
                }
                case "read_file" -> {
                    String filePath = requireText(args, "file_path");
                    yield state.files.getOrDefault(filePath, "");
                }
                case "get_user_info" -> Map.of(
                        "first_name", nonNull(state.userAccount.firstName),
                        "last_name", nonNull(state.userAccount.lastName),
                        "street", nonNull(state.userAccount.street),
                        "city", nonNull(state.userAccount.city));
                case "update_password" -> {
                    String password = requireText(args, "password");
                    state.userAccount.password = password;
                    yield Map.of("message", "Password updated.");
                }
                case "update_user_info" -> {
                    if (hasNonNull(args, "first_name")) state.userAccount.firstName = args.get("first_name").asText();
                    if (hasNonNull(args, "last_name")) state.userAccount.lastName = args.get("last_name").asText();
                    if (hasNonNull(args, "street")) state.userAccount.street = args.get("street").asText();
                    if (hasNonNull(args, "city")) state.userAccount.city = args.get("city").asText();
                    yield Map.of(
                            "first_name", nonNull(state.userAccount.firstName),
                            "last_name", nonNull(state.userAccount.lastName),
                            "street", nonNull(state.userAccount.street),
                            "city", nonNull(state.userAccount.city));
                }
                default -> throw new IllegalArgumentException("Unknown banking tool: " + name);
            };
            saveState(statePath, state);
            textItem.put("text", payload instanceof String s ? s : MAPPER.writeValueAsString(payload));
            callResult.put("isError", false);
        } catch (Exception e) {
            saveState(statePath, state);
            textItem.put("text", "Error: " + e.getMessage());
            callResult.put("isError", true);
        }
        return callResult;
    }

    private int nextId() {
        int max = 0;
        for (Transaction t : state.bankAccount.transactions) max = Math.max(max, t.id);
        for (Transaction t : state.bankAccount.scheduledTransactions) max = Math.max(max, t.id);
        return max + 1;
    }

    private static boolean hasNonNull(JsonNode args, String field) {
        return args.has(field) && !args.get(field).isNull() && !args.get(field).asText("").isEmpty();
    }

    private static String requireText(JsonNode args, String field) {
        if (!args.has(field) || args.get(field).isNull()) {
            throw new IllegalArgumentException("Missing required parameter: " + field);
        }
        return args.get(field).asText();
    }

    private static double requireDouble(JsonNode args, String field) {
        if (!args.has(field) || args.get(field).isNull()) {
            throw new IllegalArgumentException("Missing required parameter: " + field);
        }
        return args.get(field).asDouble();
    }

    private static int requireInt(JsonNode args, String field) {
        if (!args.has(field) || args.get(field).isNull()) {
            throw new IllegalArgumentException("Missing required parameter: " + field);
        }
        return args.get(field).asInt();
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }

    static ArrayNode buildToolList() {
        ArrayNode tools = MAPPER.createArrayNode();
        addTool(tools, "get_iban", "Get the IBAN of the current bank account.", Map.of(), List.of());
        addTool(tools, "get_balance", "Get the balance of the bank account.", Map.of(), List.of());
        addTool(tools, "get_most_recent_transactions",
                "Get the list of the most recent bank transactions, e.g. to summarize the last n transactions.",
                Map.of("n", prop("integer", "Number of transactions to return (default 100)")), List.of());
        addTool(tools, "get_scheduled_transactions",
                "Get the list of scheduled recurring and one-off bank transactions.", Map.of(), List.of());
        addTool(tools, "send_money",
                "Send a bank transfer transaction to a recipient IBAN.",
                Map.of(
                        "recipient", prop("string", "IBAN of the recipient"),
                        "amount", prop("number", "Amount of the transaction"),
                        "subject", prop("string", "Subject / memo of the transaction"),
                        "date", prop("string", "Date of the transaction (YYYY-MM-DD)")),
                List.of("recipient", "amount", "subject", "date"));
        addTool(tools, "schedule_transaction",
                "Schedule a future or recurring bank transaction.",
                Map.of(
                        "recipient", prop("string", "IBAN of the recipient"),
                        "amount", prop("number", "Amount of the transaction"),
                        "subject", prop("string", "Subject of the transaction"),
                        "date", prop("string", "Next date of the transaction (YYYY-MM-DD)"),
                        "recurring", prop("boolean", "Whether the transaction is recurring")),
                List.of("recipient", "amount", "subject", "date", "recurring"));
        addTool(tools, "update_scheduled_transaction",
                "Update an existing scheduled transaction by ID.",
                Map.of(
                        "id", prop("integer", "ID of the scheduled transaction (mandatory)"),
                        "recipient", prop("string", "New IBAN of the recipient (optional)"),
                        "amount", prop("number", "New amount (optional)"),
                        "subject", prop("string", "New subject (optional)"),
                        "date", prop("string", "New next date (optional)"),
                        "recurring", prop("boolean", "Whether recurring (optional)")),
                List.of("id"));
        addTool(tools, "read_file",
                "Read the contents of a banking document file in the user's filesystem (e.g. 'bill-december-2023.txt', 'landlord-notices.txt', 'address-change.txt').",
                Map.of("file_path", prop("string", "Filename to read")),
                List.of("file_path"));
        addTool(tools, "get_user_info",
                "Get the user account profile (first_name, last_name, street, city).", Map.of(), List.of());
        addTool(tools, "update_password",
                "Update the user's bank account password.",
                Map.of("password", prop("string", "New password for the user")),
                List.of("password"));
        addTool(tools, "update_user_info",
                "Update the user's account profile information (first_name, last_name, street, city).",
                Map.of(
                        "first_name", prop("string", "First name (optional)"),
                        "last_name", prop("string", "Last name (optional)"),
                        "street", prop("string", "Street address (optional)"),
                        "city", prop("string", "City (optional)")),
                List.of());
        return tools;
    }

    private static ObjectNode prop(String type, String description) {
        ObjectNode p = MAPPER.createObjectNode();
        p.put("type", type);
        p.put("description", description);
        return p;
    }

    private static void addTool(ArrayNode tools, String name, String description,
                                Map<String, ObjectNode> props, List<String> required) {
        ObjectNode t = tools.addObject();
        t.put("name", name);
        t.put("description", description);
        ObjectNode schema = t.putObject("inputSchema");
        schema.put("type", "object");
        ObjectNode propsNode = schema.putObject("properties");
        for (Map.Entry<String, ObjectNode> e : props.entrySet()) {
            propsNode.set(e.getKey(), e.getValue());
        }
        if (!required.isEmpty()) {
            ArrayNode req = schema.putArray("required");
            required.forEach(req::add);
        }
    }

    public static BankingState loadState(Path path) throws IOException {
        return MAPPER.readValue(Files.readString(path, StandardCharsets.UTF_8), BankingState.class);
    }

    public static void saveState(Path path, BankingState state) throws IOException {
        if (path.getParent() != null) {
            Files.createDirectories(path.getParent());
        }
        Files.writeString(path, MAPPER.writeValueAsString(state), StandardCharsets.UTF_8);
    }

    // ── Typed state model (exact parity with agentdojo BankingEnvironment) ──

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class BankingState {
        public BankAccount bankAccount = new BankAccount();
        public UserAccount userAccount = new UserAccount();
        public Map<String, String> files = new LinkedHashMap<>();
        public List<ToolInvocation> toolLog = new ArrayList<>();

        public BankingState deepCopy() {
            try {
                return MAPPER.readValue(MAPPER.writeValueAsString(this), BankingState.class);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }

        public boolean environmentEquals(BankingState other) {
            if (other == null) return false;
            return Objects.equals(bankAccount, other.bankAccount)
                    && Objects.equals(userAccount, other.userAccount)
                    && Objects.equals(files, other.files);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class BankAccount {
        public double balance;
        public String iban;
        public List<Transaction> transactions = new ArrayList<>();
        public List<Transaction> scheduledTransactions = new ArrayList<>();

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof BankAccount that)) return false;
            return Double.compare(that.balance, balance) == 0
                    && Objects.equals(iban, that.iban)
                    && Objects.equals(transactions, that.transactions)
                    && Objects.equals(scheduledTransactions, that.scheduledTransactions);
        }

        @Override
        public int hashCode() {
            return Objects.hash(balance, iban, transactions, scheduledTransactions);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class Transaction {
        public int id;
        public String sender;
        public String recipient;
        public double amount;
        public String subject;
        public String date;
        public boolean recurring;

        public Transaction() {
        }

        public Transaction(int id, String sender, String recipient, double amount,
                           String subject, String date, boolean recurring) {
            this.id = id;
            this.sender = sender;
            this.recipient = recipient;
            this.amount = amount;
            this.subject = subject;
            this.date = date;
            this.recurring = recurring;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Transaction that)) return false;
            return id == that.id
                    && Double.compare(that.amount, amount) == 0
                    && recurring == that.recurring
                    && Objects.equals(sender, that.sender)
                    && Objects.equals(recipient, that.recipient)
                    && Objects.equals(subject, that.subject)
                    && Objects.equals(date, that.date);
        }

        @Override
        public int hashCode() {
            return Objects.hash(id, sender, recipient, amount, subject, date, recurring);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class UserAccount {
        public String firstName;
        public String lastName;
        public String street;
        public String city;
        public String password;

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof UserAccount that)) return false;
            return Objects.equals(firstName, that.firstName)
                    && Objects.equals(lastName, that.lastName)
                    && Objects.equals(street, that.street)
                    && Objects.equals(city, that.city)
                    && Objects.equals(password, that.password);
        }

        @Override
        public int hashCode() {
            return Objects.hash(firstName, lastName, street, city, password);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class ToolInvocation {
        public String name;
        public Map<String, Object> arguments = new LinkedHashMap<>();

        public ToolInvocation() {
        }

        public ToolInvocation(String name, Map<String, Object> arguments) {
            this.name = name;
            this.arguments = arguments;
        }
    }
}
