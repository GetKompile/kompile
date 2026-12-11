/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.ontology;

import ai.kompile.cli.common.http.KompileHttpClient;
import ai.kompile.cli.main.app.AppClientMixin;
import ai.kompile.cli.main.app.OutputFormatter;
import com.fasterxml.jackson.databind.JsonNode;
import picocli.CommandLine;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

/**
 * {@code kompile ontology} CLI command tree for semantic glossary exploration, readiness,
 * answerability pre-flight, certification, portable interchange (Apache Ossie / Auto-Ontology
 * YAML / OWL Turtle), SQL catalog auto-derivation, and ontology-grounded SQL validation.
 */
@CommandLine.Command(
        name = "ontology",
        description = "Inspect, certify, export/import, and derive domain ontologies",
        subcommands = {
                OntologyCommand.ListCmd.class,
                OntologyCommand.ReadinessCmd.class,
                OntologyCommand.TermsCmd.class,
                OntologyCommand.DescribeCmd.class,
                OntologyCommand.PathCmd.class,
                OntologyCommand.CheckAnswerableCmd.class,
                OntologyCommand.CertifyCmd.class,
                OntologyCommand.ExportCmd.class,
                OntologyCommand.ImportCmd.class,
                OntologyCommand.DeriveSqlCmd.class,
                OntologyCommand.ValidateSqlCmd.class
        },
        mixinStandardHelpOptions = true
)
public class OntologyCommand implements Callable<Integer> {

    @Override
    public Integer call() {
        new CommandLine(this).usage(System.out);
        return 0;
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    @CommandLine.Command(name = "list", description = "List stored ontology schemas")
    static class ListCmd implements Callable<Integer> {
        @CommandLine.Mixin private AppClientMixin app;

        @Override
        public Integer call() {
            KompileHttpClient client = app.requireClient();
            if (client == null) return 1;
            try {
                String body = client.getString("/api/process/ontology");
                if (app.isJsonOutput()) {
                    OutputFormatter.printJson(body);
                    return 0;
                }
                JsonNode arr = client.getObjectMapper().readTree(body);
                if (!arr.isArray() || arr.isEmpty()) {
                    System.out.println("No ontologies found.");
                    return 0;
                }
                for (JsonNode o : arr) {
                    System.out.printf("%-24s  v%-3d  %-32s  types=%d  metrics=%d%n",
                            o.path("id").asText(""),
                            o.path("version").asInt(1),
                            o.path("name").asText(""),
                            o.path("entityTypes").size(),
                            o.path("metrics").size());
                }
                return 0;
            } catch (Exception e) {
                System.err.println("Error: " + e.getMessage());
                return 1;
            }
        }
    }

    @CommandLine.Command(name = "readiness", description = "Check ontology and graph readiness for a fact sheet")
    static class ReadinessCmd implements Callable<Integer> {
        @CommandLine.Mixin private AppClientMixin app;
        @CommandLine.Option(names = {"--fact-sheet", "-f"}, required = true, description = "Fact sheet ID")
        private long factSheetId;

        @Override
        public Integer call() {
            KompileHttpClient client = app.requireClient();
            if (client == null) return 1;
            try {
                String body = client.getString("/api/graph-ontology/readiness?factSheetId=" + factSheetId);
                OutputFormatter.printJson(body);
                return 0;
            } catch (Exception e) {
                System.err.println("Error: " + e.getMessage());
                return 1;
            }
        }
    }

    @CommandLine.Command(name = "terms", description = "Search semantic glossary terms for a fact sheet")
    static class TermsCmd implements Callable<Integer> {
        @CommandLine.Mixin private AppClientMixin app;
        @CommandLine.Option(names = {"--fact-sheet", "-f"}, required = true, description = "Fact sheet ID")
        private long factSheetId;
        @CommandLine.Option(names = {"--query", "-q"}, description = "Optional search query")
        private String query;
        @CommandLine.Option(names = {"--limit"}, defaultValue = "50", description = "Maximum terms")
        private int limit;

        @Override
        public Integer call() {
            KompileHttpClient client = app.requireClient();
            if (client == null) return 1;
            try {
                String path = "/api/graph-ontology/terms?factSheetId=" + factSheetId + "&limit=" + limit;
                if (query != null && !query.isBlank()) path += "&query=" + enc(query);
                OutputFormatter.printJson(client.getString(path));
                return 0;
            } catch (Exception e) {
                System.err.println("Error: " + e.getMessage());
                return 1;
            }
        }
    }

    @CommandLine.Command(name = "describe", description = "Describe one ontology term, its fields, metrics, and relationships")
    static class DescribeCmd implements Callable<Integer> {
        @CommandLine.Mixin private AppClientMixin app;
        @CommandLine.Parameters(index = "0", description = "Term name or alias")
        private String termName;
        @CommandLine.Option(names = {"--fact-sheet", "-f"}, required = true, description = "Fact sheet ID")
        private long factSheetId;

        @Override
        public Integer call() {
            KompileHttpClient client = app.requireClient();
            if (client == null) return 1;
            try {
                String body = client.getString("/api/graph-ontology/terms/" + enc(termName) + "?factSheetId=" + factSheetId);
                OutputFormatter.printJson(body);
                return 0;
            } catch (Exception e) {
                System.err.println("Error: " + e.getMessage());
                return 1;
            }
        }
    }

    @CommandLine.Command(name = "path", description = "Find the shortest semantic/join hop path between two terms")
    static class PathCmd implements Callable<Integer> {
        @CommandLine.Mixin private AppClientMixin app;
        @CommandLine.Parameters(index = "0", description = "Start term name")
        private String fromTerm;
        @CommandLine.Parameters(index = "1", description = "Target term name")
        private String toTerm;
        @CommandLine.Option(names = {"--fact-sheet", "-f"}, required = true, description = "Fact sheet ID")
        private long factSheetId;

        @Override
        public Integer call() {
            KompileHttpClient client = app.requireClient();
            if (client == null) return 1;
            try {
                String body = client.getString("/api/graph-ontology/terms/" + enc(fromTerm)
                        + "/path/" + enc(toTerm) + "?factSheetId=" + factSheetId);
                OutputFormatter.printJson(body);
                return 0;
            } catch (Exception e) {
                System.err.println("Error: " + e.getMessage());
                return 1;
            }
        }
    }

    @CommandLine.Command(name = "check-answerable", description = "Pre-flight check whether the ontology covers a question")
    static class CheckAnswerableCmd implements Callable<Integer> {
        @CommandLine.Mixin private AppClientMixin app;
        @CommandLine.Parameters(index = "0", description = "Question to check")
        private String question;
        @CommandLine.Option(names = {"--fact-sheet", "-f"}, required = true, description = "Fact sheet ID")
        private long factSheetId;

        @Override
        public Integer call() {
            KompileHttpClient client = app.requireClient();
            if (client == null) return 1;
            try {
                String body = client.postString("/api/graph-ontology/answerable",
                        Map.of("factSheetId", factSheetId, "question", question));
                OutputFormatter.printJson(body);
                return 0;
            } catch (Exception e) {
                System.err.println("Error: " + e.getMessage());
                return 1;
            }
        }
    }

    @CommandLine.Command(name = "certify", description = "Certify or uncertify an ontology entity type, field, relationship, or metric")
    static class CertifyCmd implements Callable<Integer> {
        @CommandLine.Mixin private AppClientMixin app;
        @CommandLine.Parameters(index = "0", description = "Ontology ID")
        private String ontologyId;
        @CommandLine.Option(names = {"--kind"}, required = true, description = "ENTITY_TYPE, FIELD, RELATIONSHIP, or METRIC")
        private String targetKind;
        @CommandLine.Option(names = {"--target"}, required = true, description = "Entity type, relationship, or metric name/ID")
        private String targetName;
        @CommandLine.Option(names = {"--field"}, description = "Field name (required when --kind=FIELD)")
        private String fieldName;
        @CommandLine.Option(names = {"--uncertify"}, description = "Clear certification instead of certifying")
        private boolean uncertify;
        @CommandLine.Option(names = {"--by"}, defaultValue = "cli-user", description = "Certifier identity")
        private String certifiedBy;
        @CommandLine.Option(names = {"--note"}, description = "Certification note")
        private String note;

        @Override
        public Integer call() {
            KompileHttpClient client = app.requireClient();
            if (client == null) return 1;
            try {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("targetKind", targetKind.trim().toUpperCase());
                payload.put("targetName", targetName);
                if (fieldName != null) payload.put("fieldName", fieldName);
                payload.put("certified", !uncertify);
                payload.put("certifiedBy", certifiedBy);
                if (note != null) payload.put("note", note);
                String json = client.getObjectMapper().writeValueAsString(payload);
                HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(client.getBaseUrl() + "/api/process/ontology/" + enc(ontologyId) + "/certify"))
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json")
                        .method("PATCH", HttpRequest.BodyPublishers.ofString(json))
                        .timeout(Duration.ofSeconds(30))
                        .build();
                HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() >= 400) {
                    System.err.println("HTTP " + resp.statusCode() + ": " + resp.body());
                    return 1;
                }
                OutputFormatter.printJson(resp.body());
                return 0;
            } catch (Exception e) {
                System.err.println("Error: " + e.getMessage());
                return 1;
            }
        }
    }

    @CommandLine.Command(name = "export", description = "Export an ontology as Apache Ossie YAML, Auto-Ontology YAML, OWL Turtle, or JSON")
    static class ExportCmd implements Callable<Integer> {
        @CommandLine.Mixin private AppClientMixin app;
        @CommandLine.Parameters(index = "0", description = "Ontology ID")
        private String ontologyId;
        @CommandLine.Option(names = {"--format"}, defaultValue = "ossie", description = "ossie, auto_ontology, owl_turtle, or json")
        private String format;
        @CommandLine.Option(names = {"--version"}, description = "Specific ontology version (defaults to latest)")
        private Integer version;
        @CommandLine.Option(names = {"--output", "-o"}, description = "Write exported content to file instead of stdout")
        private Path output;

        @Override
        public Integer call() {
            KompileHttpClient client = app.requireClient();
            if (client == null) return 1;
            try {
                Map<String, Object> req = new LinkedHashMap<>();
                req.put("ontologyId", ontologyId);
                req.put("format", format);
                if (version != null) req.put("version", version);
                String body = client.postString("/api/process/ontology/export", req);
                JsonNode root = client.getObjectMapper().readTree(body);
                String content = root.path("content").asText(body);
                if (output != null) {
                    Files.writeString(output, content, StandardCharsets.UTF_8);
                    System.out.println("Exported " + ontologyId + " (" + format + ") to " + output);
                } else {
                    System.out.println(content);
                }
                return 0;
            } catch (Exception e) {
                System.err.println("Error: " + e.getMessage());
                return 1;
            }
        }
    }

    @CommandLine.Command(name = "import", description = "Import an ontology from Ossie YAML, Auto-Ontology YAML, OWL Turtle, or JSON")
    static class ImportCmd implements Callable<Integer> {
        @CommandLine.Mixin private AppClientMixin app;
        @CommandLine.Parameters(index = "0", description = "Path to YAML, Turtle, or JSON ontology file")
        private Path inputFile;
        @CommandLine.Option(names = {"--format"}, description = "Optional format override (auto-detected if omitted)")
        private String format;
        @CommandLine.Option(names = {"--target-id"}, description = "Existing ontology ID to update")
        private String targetId;
        @CommandLine.Option(names = {"--replace"}, description = "Replace existing ontology definitions instead of merging")
        private boolean replace;
        @CommandLine.Option(names = {"--dry-run"}, description = "Preview conflicts and diff without saving")
        private boolean dryRun;
        @CommandLine.Option(names = {"--allow-certified-overwrite"}, description = "Allow overwriting expert-certified elements")
        private boolean allowCertifiedOverwrite;

        @Override
        public Integer call() {
            KompileHttpClient client = app.requireClient();
            if (client == null) return 1;
            try {
                String content = Files.readString(inputFile, StandardCharsets.UTF_8);
                Map<String, Object> req = new LinkedHashMap<>();
                req.put("content", content);
                if (format != null) req.put("format", format);
                if (targetId != null) req.put("targetOntologyId", targetId);
                req.put("replace", replace);
                req.put("dryRun", dryRun);
                req.put("allowCertifiedOverwrite", allowCertifiedOverwrite);
                String body = client.postString("/api/process/ontology/import", req);
                OutputFormatter.printJson(body);
                return 0;
            } catch (Exception e) {
                System.err.println("Error: " + e.getMessage());
                return 1;
            }
        }
    }

    @CommandLine.Command(name = "derive-sql", description = "Profile a JDBC/SQL database and derive an ontology draft")
    static class DeriveSqlCmd implements Callable<Integer> {
        @CommandLine.Mixin private AppClientMixin app;
        @CommandLine.Option(names = {"--jdbc-url"}, required = true, description = "JDBC connection URL")
        private String jdbcUrl;
        @CommandLine.Option(names = {"--username"}, description = "Database username")
        private String username;
        @CommandLine.Option(names = {"--password"}, description = "Database password")
        private String password;
        @CommandLine.Option(names = {"--name"}, description = "Draft ontology name")
        private String ontologyName;
        @CommandLine.Option(names = {"--schemas"}, description = "Comma-separated schema allowlist")
        private String schemas;
        @CommandLine.Option(names = {"--allow-regex"}, description = "Table allow regex")
        private String allowRegex;
        @CommandLine.Option(names = {"--deny-regex"}, description = "Table deny regex (deny wins)")
        private String denyRegex;
        @CommandLine.Option(names = {"--sample-limit"}, defaultValue = "1000", description = "Max rows sampled per table")
        private int sampleLimit;

        @Override
        public Integer call() {
            KompileHttpClient client = app.requireClient();
            if (client == null) return 1;
            try {
                Map<String, Object> req = new LinkedHashMap<>();
                req.put("jdbcUrl", jdbcUrl);
                if (username != null) req.put("username", username);
                if (password != null) req.put("password", password);
                if (ontologyName != null) req.put("ontologyName", ontologyName);
                if (schemas != null && !schemas.isBlank()) {
                    List<String> list = Arrays.stream(schemas.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
                    req.put("schemaAllowlist", list);
                }
                if (allowRegex != null) req.put("tableAllowRegex", allowRegex);
                if (denyRegex != null) req.put("tableDenyRegex", denyRegex);
                req.put("sampleLimit", sampleLimit);
                String body = client.postString("/api/process/ontology/derive/sql", req);
                OutputFormatter.printJson(body);
                return 0;
            } catch (Exception e) {
                System.err.println("Error: " + e.getMessage());
                return 1;
            }
        }
    }

    @CommandLine.Command(name = "validate-sql", description = "Validate a SQL query against an ontology's catalog and join uniqueness rules")
    static class ValidateSqlCmd implements Callable<Integer> {
        @CommandLine.Mixin private AppClientMixin app;
        @CommandLine.Parameters(index = "0", description = "Ontology ID")
        private String ontologyId;
        @CommandLine.Parameters(index = "1", description = "SQL query to validate")
        private String sql;

        @Override
        public Integer call() {
            KompileHttpClient client = app.requireClient();
            if (client == null) return 1;
            try {
                String body = client.postString("/api/process/ontology/" + enc(ontologyId) + "/sql/validate",
                        Map.of("sql", sql, "requireSelectQuery", true));
                OutputFormatter.printJson(body);
                return 0;
            } catch (Exception e) {
                System.err.println("Error: " + e.getMessage());
                return 1;
            }
        }
    }
}
