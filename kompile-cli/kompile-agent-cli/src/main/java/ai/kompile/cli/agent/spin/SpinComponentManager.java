/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.agent.spin;

import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Manages components inside a Kompile spin source directory (both v1 agent-only spins
 * and v2 project-backed spins).
 */
public final class SpinComponentManager {
    private static final ObjectMapper JSON = JsonUtils.standardMapper();
    private static final ObjectMapper YAML = new ObjectMapper(
            new YAMLFactory().disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER));

    /** Canonical full Kompile runtime component set so any Kompile capability can be bundled in a spin. */
    public static final List<String> KOMPILE_RUNTIME_COMPONENTS = List.of(
            "kompile-cli",
            "kompile-agent",
            "kompile-model",
            "kompile-app-cli",
            "kompile-component",
            "kompile-server",
            "kompile-chat",
            "kompile-crawl-manager",
            "kompile-model-staging",
            "kompile-model-serving",
            "kompile-pipeline-serving",
            "kompile-scripting-worker"
    );

    private SpinComponentManager() { }

    public record AddRequest(
            String type,
            String id,
            String component,
            String version,
            Path source,
            String relativePath,
            Path tokenizer,
            String provider,
            boolean defaultModel,
            String command,
            List<String> args,
            Map<String, String> env,
            boolean bundled,
            boolean required,
            List<String> includeTools,
            List<String> excludeTools,
            List<String> modelRefs,
            String os,
            String arch,
            String backend,
            String projectComponentType,
            String description,
            String materialization,
            String buildTier,
            Path runtimeDir,
            boolean allRuntimeComponents
    ) { }

    public static String add(Path spinDir, AddRequest req) throws IOException {
        Path root = requireSpinDirectory(spinDir);
        String type = normalizeType(req.type());
        return switch (type) {
            case "software" -> addSoftware(root, req);
            case "kompile-runtime" -> addKompileRuntime(root, req);
            case "mcp" -> addMcp(root, req);
            case "skill" -> addSkill(root, req);
            case "role" -> addRole(root, req);
            case "hook" -> addHarnessDirAsset(root, "hooks", req);
            case "workflow" -> addHarnessDirAsset(root, "workflows", req);
            case "enforcer" -> addHarnessConfigFile(root, "enforcer-config.json", req);
            case "permissions" -> addHarnessConfigFile(root, "permissions.json", req);
            case "knowledge-pack" -> addKnowledgePack(root, req);
            case "model" -> addModel(root, req);
            case "pipeline" -> addPipeline(root, req);
            case "target" -> addTarget(root, req);
            case "project-component" -> addProjectComponent(root, req);
            case "web-panel" -> addWebPanel(root, req);
            case "entrypoint" -> setEntrypoint(root, req);
            case "product-profile" -> setProductProfile(root, req);
            default -> throw new IOException("Unsupported component type: " + req.type()
                    + " (expected: software, kompile-runtime, mcp, skill, role, hook, workflow, enforcer, "
                    + "permissions, knowledge-pack, model, pipeline, target, project-component, web-panel, "
                    + "entrypoint, product-profile)");
        };
    }

    public static String remove(Path spinDir, String rawType, String id) throws IOException {
        Path root = requireSpinDirectory(spinDir);
        String type = normalizeType(rawType);
        if (id == null || id.isBlank()) {
            throw new IOException("--id is required to remove a component");
        }
        return switch (type) {
            case "software", "kompile-runtime", "web-panel" -> removeFromProjectArray(root, "distribution.software", id);
            case "target" -> removeFromProjectArray(root, "distribution.targets", id);
            case "project-component" -> removeFromProjectArray(root, "components", id);
            case "pipeline" -> removeFromProjectArray(root, "pipelines", id);
            case "model" -> removeModel(root, id);
            case "mcp" -> removeMcp(root, id);
            case "skill" -> removeSkill(root, id);
            default -> throw new IOException("Unsupported remove type: " + rawType);
        };
    }

    public static String listSummary(Path spinDir) throws IOException {
        Path root = requireSpinDirectory(spinDir);
        ObjectNode spin = readYaml(root.resolve(SpinDefinition.MANIFEST));
        ObjectNode agent = readAgentManifest(root);
        boolean v2 = isProjectBacked(spin);
        StringBuilder out = new StringBuilder();
        out.append("Spin: ").append(spin.path("metadata").path("displayName").asText(
                spin.path("metadata").path("id").asText("unknown")))
                .append(" (id=").append(spin.path("metadata").path("id").asText(""))
                .append(", schema=").append(spin.path("schemaVersion").asText("1")).append(")\n");
        if (v2) {
            Path template = projectTemplateDir(root, spin);
            ObjectNode project = readJson(template.resolve("kompile.project.json"));
            JsonNode dist = project.path("distribution");
            out.append("Distribution: delivery=").append(dist.path("delivery").asText("native"))
                    .append(", materialization=").append(dist.path("materialization").asText("bundle"))
                    .append(", buildTier=").append(dist.path("buildTier").asText("assemble"));
            if (!dist.path("entrypoint").asText("").isBlank()) {
                out.append(", entrypoint=").append(dist.path("entrypoint").asText());
            }
            out.append("\n");
            String profile = spin.path("project").path("productProfile").asText(
                    project.path("metadata").path("spin.productProfile").asText(""));
            if (!profile.isBlank()) {
                out.append("Product profile: ").append(profile).append("\n");
            }
            out.append("Software (").append(dist.path("software").size()).append("):\n");
            for (JsonNode sw : dist.path("software")) {
                out.append("  - ").append(sw.path("id").asText())
                        .append(" [component=").append(sw.path("component").asText())
                        .append(", version=").append(sw.path("version").asText())
                        .append(", path=").append(sw.path("path").asText()).append("]\n");
            }
            out.append("Targets (").append(dist.path("targets").size()).append("):\n");
            for (JsonNode t : dist.path("targets")) {
                boolean hasDir = Files.isDirectory(root.resolve("targets").resolve(t.path("id").asText("")));
                out.append("  - ").append(t.path("id").asText())
                        .append(" [").append(t.path("os").asText()).append("/")
                        .append(t.path("architecture").asText()).append(", backend=")
                        .append(t.path("backend").asText())
                        .append(hasDir ? ", bundled" : ", metadata-only").append("]\n");
            }
            out.append("Project components (").append(project.path("components").size()).append("):\n");
            for (JsonNode c : project.path("components")) {
                out.append("  - ").append(c.path("id").asText())
                        .append(" [type=").append(c.path("type").asText())
                        .append(", path=").append(c.path("path").asText()).append("]\n");
            }
            out.append("Models (").append(project.path("models").size()).append("):\n");
            String defaultId = project.path("metadata").path("spin.defaultModel").asText("");
            for (JsonNode m : project.path("models")) {
                String id = m.path("id").asText();
                out.append("  - ").append(id).append(" [path=").append(m.path("path").asText())
                        .append(", provider=").append(m.path("metadata").path("provider").asText("kompile-local"))
                        .append(id.equals(defaultId) ? ", default" : "").append("]\n");
            }
            out.append("Pipelines (").append(project.path("pipelines").size()).append("):\n");
            for (JsonNode p : project.path("pipelines")) {
                out.append("  - ").append(p.path("id").asText())
                        .append(" [definition=").append(p.path("definitionPath").asText()).append("]\n");
            }
        } else {
            out.append("Models (").append(agent.path("models").size()).append("):\n");
            for (JsonNode m : agent.path("models")) {
                out.append("  - ").append(m.path("id").asText())
                        .append(" [path=").append(m.path("path").asText())
                        .append(", provider=").append(m.path("provider").asText("kompile-local"))
                        .append(m.path("default").asBoolean(false) ? ", default" : "").append("]\n");
            }
        }
        JsonNode servers = agent.path("mcp").path("servers");
        out.append("MCP servers (").append(servers.size()).append("):\n");
        for (JsonNode s : servers) {
            out.append("  - ").append(s.path("id").asText())
                    .append(" [command=").append(s.path("command").asText())
                    .append(s.path("bundled").asBoolean(false) ? ", bundled" : ", external")
                    .append(s.path("required").asBoolean(false) ? ", required" : "").append("]\n");
        }
        JsonNode skills = agent.path("skills");
        out.append("Skills (").append(skills.size()).append("):\n");
        for (JsonNode sk : skills) {
            String name = sk.isObject() ? sk.path("name").asText(sk.path("path").asText()) : sk.asText();
            String path = sk.isObject() ? sk.path("path").asText() : sk.asText();
            out.append("  - ").append(name).append(" [").append(path).append("]\n");
        }
        appendDirSummary(out, "Roles", root.resolve("roles"));
        appendDirSummary(out, "Hooks", root.resolve("hooks"));
        appendDirSummary(out, "Workflows", root.resolve("workflows"));
        appendDirSummary(out, "Enforcer", root.resolve("enforcer"));
        appendDirSummary(out, "Knowledge packs", root.resolve("knowledge"));
        return out.toString();
    }

    private static void appendDirSummary(StringBuilder out, String label, Path dir) throws IOException {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return;
        List<String> names = new ArrayList<>();
        try (var stream = Files.list(dir)) {
            stream.sorted().forEach(p -> names.add(p.getFileName().toString()));
        }
        if (names.isEmpty()) return;
        out.append(label).append(" (").append(names.size()).append("):\n");
        for (String name : names) {
            out.append("  - ").append(name).append('\n');
        }
    }

    private static String addSoftware(Path root, AddRequest req) throws IOException {
        ObjectNode spin = requireV2Spin(root, "software");
        Path manifestPath = projectManifestPath(root, spin);
        ObjectNode project = readJson(manifestPath);
        String id = requireId(req.id(), "software id");
        String component = isBlank(req.component()) ? id : req.component().trim();
        String version = isBlank(req.version()) ? spin.path("metadata").path("version").asText("0.1.0") : req.version().trim();

        String relPath = req.relativePath();
        if (req.source() != null) {
            Path src = requireReadableSource(req.source());
            if (isBlank(relPath)) {
                relPath = "components/" + id + "/" + src.getFileName();
            }
            copyIntoSpin(src, root, relPath, false);
        }
        if (isBlank(relPath)) {
            throw new IOException("software component requires --source or --path");
        }
        relPath = normalizeRelative(relPath);
        ObjectNode dist = ensureObject(project, "distribution");
        ArrayNode software = ensureArray(dist, "software");
        for (JsonNode existing : software) {
            if (component.equals(existing.path("component").asText())
                    && !id.equals(existing.path("id").asText())
                    && !version.equals(existing.path("version").asText())) {
                throw new IOException("Conflicting version for component " + component
                        + ": existing " + existing.path("version").asText() + " vs " + version);
            }
        }
        ObjectNode entry = JSON.createObjectNode();
        entry.put("id", id);
        entry.put("component", component);
        entry.put("version", version);
        entry.put("path", relPath);
        if (!isBlank(req.materialization())) entry.put("materialization", req.materialization().trim());
        if (!isBlank(req.buildTier())) entry.put("buildTier", req.buildTier().trim());
        upsertById(software, id, entry);
        writeJson(manifestPath, project);
        return "Added software component '" + id + "' (" + component + ":" + version + ") -> " + relPath;
    }

    private static String addKompileRuntime(Path root, AddRequest req) throws IOException {
        ObjectNode spin = requireV2Spin(root, "kompile-runtime");
        Path manifestPath = projectManifestPath(root, spin);
        ObjectNode project = readJson(manifestPath);
        ObjectNode dist = ensureObject(project, "distribution");
        ArrayNode software = ensureArray(dist, "software");
        String version = isBlank(req.version()) ? spin.path("metadata").path("version").asText("0.1.0") : req.version().trim();
        String delivery = dist.path("delivery").asText("jar");
        List<String> requested = new ArrayList<>();
        if (req.allRuntimeComponents() || (isBlank(req.id()) && isBlank(req.component()))) {
            requested.addAll(KOMPILE_RUNTIME_COMPONENTS);
        } else {
            requested.add(isBlank(req.component()) ? req.id().trim() : req.component().trim());
        }
        int added = 0;
        for (String name : requested) {
            String relPath = resolveKompileRuntimePath(root, req.runtimeDir(), name, delivery);
            if (relPath == null) {
                if (req.allRuntimeComponents() && req.runtimeDir() != null) continue;
                relPath = "native".equals(delivery) ? "runtime/bin/" + name : "runtime/lib/" + name + ".jar";
            }
            ObjectNode entry = JSON.createObjectNode();
            entry.put("id", name);
            entry.put("component", name);
            entry.put("version", version);
            entry.put("path", relPath);
            entry.put("materialization", "bundle");
            upsertById(software, name, entry);
            added++;
        }
        if (req.runtimeDir() != null && Files.isDirectory(req.runtimeDir().resolve("runtime"))) {
            ObjectNode javaEntry = JSON.createObjectNode();
            javaEntry.put("id", "java");
            javaEntry.put("component", "java");
            javaEntry.put("version", version);
            javaEntry.put("path", "runtime/runtime");
            javaEntry.put("materialization", "bundle");
            upsertById(software, "java", javaEntry);
            added++;
        }
        writeJson(manifestPath, project);
        return "Registered " + added + " Kompile runtime component(s) in project distribution";
    }

    private static String resolveKompileRuntimePath(Path spinRoot, Path runtimeDir, String name, String delivery) {
        Path base = runtimeDir != null ? runtimeDir : spinRoot.resolve("runtime");
        if (!Files.isDirectory(base)) return null;
        String binaryName = "kompile-cli".equals(name) ? "kompile" : name;
        if (!"jar".equals(delivery)) {
            if (Files.isRegularFile(base.resolve("bin").resolve(binaryName), LinkOption.NOFOLLOW_LINKS)) {
                return "runtime/bin/" + binaryName;
            }
            if (Files.isRegularFile(base.resolve("bin").resolve(binaryName + ".exe"), LinkOption.NOFOLLOW_LINKS)) {
                return "runtime/bin/" + binaryName + ".exe";
            }
        }
        if (Files.isRegularFile(base.resolve("lib").resolve(name + ".jar"), LinkOption.NOFOLLOW_LINKS)) {
            return "runtime/lib/" + name + ".jar";
        }
        return null;
    }

    private static String addMcp(Path root, AddRequest req) throws IOException {
        Path agentPath = agentManifestPath(root);
        ObjectNode agent = readAgentManifest(root);
        String id = requireId(req.id(), "mcp server id");
        String command = req.command();
        boolean bundled = req.bundled() || req.source() != null;
        if (req.source() != null) {
            Path src = requireReadableSource(req.source());
            String rel = isBlank(req.relativePath()) ? "tools/" + src.getFileName() : req.relativePath();
            copyIntoSpin(src, root, rel, true);
            command = normalizeRelative(rel);
        }
        if (isBlank(command)) {
            throw new IOException("MCP component requires --source or --command");
        }
        ObjectNode mcp = ensureObject(agent, "mcp");
        ArrayNode servers = ensureArray(mcp, "servers");
        ObjectNode server = JSON.createObjectNode();
        server.put("id", id);
        server.put("command", command.trim());
        server.put("bundled", bundled);
        if (bundled) server.put("executable", true);
        server.put("required", req.required());
        if (req.args() != null && !req.args().isEmpty()) {
            ArrayNode argsNode = server.putArray("args");
            req.args().forEach(argsNode::add);
        }
        if (req.env() != null && !req.env().isEmpty()) {
            ObjectNode envNode = server.putObject("env");
            req.env().forEach(envNode::put);
        }
        if (req.includeTools() != null && !req.includeTools().isEmpty()) {
            ArrayNode inc = server.putArray("includeTools");
            req.includeTools().forEach(inc::add);
        }
        if (req.excludeTools() != null && !req.excludeTools().isEmpty()) {
            ArrayNode exc = server.putArray("excludeTools");
            req.excludeTools().forEach(exc::add);
        }
        upsertById(servers, id, server);
        writeAgentManifest(agentPath, agent);
        return "Added MCP server '" + id + "' (command=" + command + ", bundled=" + bundled + ")";
    }

    private static String addSkill(Path root, AddRequest req) throws IOException {
        Path agentPath = agentManifestPath(root);
        ObjectNode agent = readAgentManifest(root);
        String id = requireId(req.id(), "skill id");
        String relPath = req.relativePath();
        if (req.source() != null) {
            Path src = requireReadableSource(req.source());
            if (isBlank(relPath)) {
                relPath = "skills/" + id + "/SKILL.md";
            }
            copyIntoSpin(src, root, relPath, false);
        }
        if (isBlank(relPath)) {
            throw new IOException("skill component requires --source or --path");
        }
        relPath = normalizeRelative(relPath);
        ArrayNode skills = ensureArray(agent, "skills");
        for (int i = 0; i < skills.size(); i++) {
            JsonNode item = skills.get(i);
            if (item.isObject() && id.equals(item.path("name").asText())) {
                skills.remove(i);
                break;
            }
        }
        ObjectNode entry = JSON.createObjectNode();
        entry.put("name", id);
        entry.put("path", relPath);
        skills.add(entry);
        writeAgentManifest(agentPath, agent);
        return "Added skill '" + id + "' -> " + relPath;
    }

    private static String addRole(Path root, AddRequest req) throws IOException {
        String id = requireId(req.id(), "role id");
        if (req.source() == null) throw new IOException("role component requires --source <role.md>");
        Path src = requireReadableSource(req.source());
        String relPath = "roles/" + id + ".md";
        copyIntoSpin(src, root, relPath, false);
        return "Added bundled role '" + id + "' -> " + relPath;
    }

    private static String addHarnessDirAsset(Path root, String dirName, AddRequest req) throws IOException {
        if (req.source() == null) throw new IOException(dirName + " component requires --source");
        Path src = requireReadableSource(req.source());
        String id = isBlank(req.id()) ? src.getFileName().toString() : requireId(req.id(), dirName + " id");
        String relPath = dirName + "/" + (Files.isDirectory(src, LinkOption.NOFOLLOW_LINKS) ? id : src.getFileName());
        copyIntoSpin(src, root, relPath, "hooks".equals(dirName) && Files.isExecutable(src));
        return "Added " + dirName + " asset '" + id + "' -> " + relPath;
    }

    private static String addHarnessConfigFile(Path root, String filename, AddRequest req) throws IOException {
        if (req.source() == null) throw new IOException(filename + " component requires --source");
        Path src = requireReadableSource(req.source());
        String relPath = "enforcer/" + filename;
        copyIntoSpin(src, root, relPath, false);
        return "Added harness config '" + filename + "' -> " + relPath;
    }

    private static String addKnowledgePack(Path root, AddRequest req) throws IOException {
        String id = requireId(req.id(), "knowledge-pack id");
        if (req.source() == null) throw new IOException("knowledge-pack component requires --source <dir-or-file>");
        Path src = requireReadableSource(req.source());
        String relPath = "knowledge/" + id;
        copyIntoSpin(src, root, relPath, false);
        return "Added versioned knowledge pack '" + id + "' -> " + relPath;
    }

    private static String addModel(Path root, AddRequest req) throws IOException {
        ObjectNode spin = readYaml(root.resolve(SpinDefinition.MANIFEST));
        String id = requireId(req.id(), "model id");
        String provider = isBlank(req.provider()) ? "kompile-local" : req.provider().trim();
        if (isProjectBacked(spin)) {
            Path template = projectTemplateDir(root, spin);
            Path manifestPath = template.resolve("kompile.project.json");
            ObjectNode project = readJson(manifestPath);
            String relPath = req.relativePath();
            if (req.source() != null) {
                Path src = requireReadableSource(req.source());
                if (isBlank(relPath)) relPath = "data/models/" + src.getFileName();
                copyIntoSpin(src, template, relPath, false);
            }
            if (isBlank(relPath)) throw new IOException("model component requires --source or --path");
            relPath = normalizeRelative(relPath);
            String tokRel = null;
            if (req.tokenizer() != null) {
                Path tokSrc = requireReadableSource(req.tokenizer());
                tokRel = "data/models/" + id + "-" + tokSrc.getFileName();
                copyIntoSpin(tokSrc, template, tokRel, false);
            }
            ArrayNode models = ensureArray(project, "models");
            ObjectNode model = JSON.createObjectNode();
            model.put("id", id);
            model.put("path", relPath);
            ObjectNode metadata = model.putObject("metadata");
            metadata.put("provider", provider);
            if (tokRel != null) metadata.put("tokenizer.path", tokRel);
            upsertById(models, id, model);
            if (req.defaultModel()) {
                ensureObject(project, "metadata").put("spin.defaultModel", id);
            }
            writeJson(manifestPath, project);
            return "Added project model '" + id + "' -> project/" + relPath;
        }
        Path agentPath = agentManifestPath(root);
        ObjectNode agent = readAgentManifest(root);
        String relPath = req.relativePath();
        if (req.source() != null) {
            Path src = requireReadableSource(req.source());
            if (isBlank(relPath)) relPath = "models/" + src.getFileName();
            copyIntoSpin(src, root, relPath, false);
        }
        if (isBlank(relPath)) throw new IOException("model component requires --source or --path");
        relPath = normalizeRelative(relPath);
        String tokRel = null;
        if (req.tokenizer() != null) {
            Path tokSrc = requireReadableSource(req.tokenizer());
            tokRel = "models/" + id + "-" + tokSrc.getFileName();
            copyIntoSpin(tokSrc, root, tokRel, false);
        }
        ArrayNode models = ensureArray(agent, "models");
        if (req.defaultModel()) {
            for (JsonNode existing : models) {
                if (existing.isObject()) ((ObjectNode) existing).put("default", false);
            }
        }
        ObjectNode model = JSON.createObjectNode();
        model.put("id", id);
        model.put("path", relPath);
        if (tokRel != null) model.put("tokenizer", tokRel);
        model.put("provider", provider);
        model.put("default", req.defaultModel());
        upsertById(models, id, model);
        writeAgentManifest(agentPath, agent);
        return "Added model '" + id + "' -> " + relPath;
    }

    private static String addPipeline(Path root, AddRequest req) throws IOException {
        ObjectNode spin = requireV2Spin(root, "pipeline");
        Path template = projectTemplateDir(root, spin);
        Path manifestPath = template.resolve("kompile.project.json");
        ObjectNode project = readJson(manifestPath);
        String id = requireId(req.id(), "pipeline id");
        String relPath = req.relativePath();
        if (req.source() != null) {
            Path src = requireReadableSource(req.source());
            if (isBlank(relPath)) relPath = "data/pipelines/" + src.getFileName();
            copyIntoSpin(src, template, relPath, false);
        }
        if (isBlank(relPath)) throw new IOException("pipeline component requires --source or --path");
        relPath = normalizeRelative(relPath);
        ArrayNode pipelines = ensureArray(project, "pipelines");
        ObjectNode entry = JSON.createObjectNode();
        entry.put("id", id);
        entry.put("definitionPath", relPath);
        ArrayNode refs = entry.putArray("modelRefs");
        if (req.modelRefs() != null) req.modelRefs().forEach(refs::add);
        upsertById(pipelines, id, entry);
        writeJson(manifestPath, project);
        return "Added pipeline '" + id + "' -> project/" + relPath;
    }

    private static String addTarget(Path root, AddRequest req) throws IOException {
        ObjectNode spin = requireV2Spin(root, "target");
        Path manifestPath = projectManifestPath(root, spin);
        ObjectNode project = readJson(manifestPath);
        String id = requireId(req.id(), "target id");
        if (isBlank(req.os()) || isBlank(req.arch()) || isBlank(req.backend())) {
            throw new IOException("target component requires --os, --arch, and --backend");
        }
        if (req.source() != null) {
            Path src = requireReadableSource(req.source());
            copyIntoSpin(src, root, "targets/" + id, false);
        }
        ObjectNode dist = ensureObject(project, "distribution");
        ArrayNode targets = ensureArray(dist, "targets");
        ObjectNode entry = JSON.createObjectNode();
        entry.put("id", id);
        entry.put("os", req.os().trim());
        entry.put("architecture", req.arch().trim());
        entry.put("backend", req.backend().trim());
        upsertById(targets, id, entry);
        writeJson(manifestPath, project);
        return "Added target '" + id + "' (" + req.os() + "/" + req.arch() + ", backend=" + req.backend() + ")";
    }

    private static String addProjectComponent(Path root, AddRequest req) throws IOException {
        ObjectNode spin = requireV2Spin(root, "project-component");
        Path template = projectTemplateDir(root, spin);
        Path manifestPath = template.resolve("kompile.project.json");
        ObjectNode project = readJson(manifestPath);
        String id = requireId(req.id(), "project component id");
        String relPath = req.relativePath();
        if (req.source() != null) {
            Path src = requireReadableSource(req.source());
            if (isBlank(relPath)) relPath = "data/" + id;
            copyIntoSpin(src, template, relPath, false);
        }
        if (isBlank(relPath)) throw new IOException("project-component requires --source or --path");
        relPath = normalizeRelative(relPath);
        ArrayNode components = ensureArray(project, "components");
        ObjectNode entry = JSON.createObjectNode();
        entry.put("id", id);
        entry.put("type", isBlank(req.projectComponentType()) ? "ARTIFACT" : req.projectComponentType().trim().toUpperCase(Locale.ROOT));
        entry.put("name", isBlank(req.component()) ? id : req.component().trim());
        entry.put("path", relPath);
        if (!isBlank(req.description())) entry.put("description", req.description().trim());
        upsertById(components, id, entry);
        writeJson(manifestPath, project);
        return "Added project component '" + id + "' -> project/" + relPath;
    }

    private static String addWebPanel(Path root, AddRequest req) throws IOException {
        ObjectNode spin = requireV2Spin(root, "web-panel");
        String id = isBlank(req.id()) ? "web-panel" : requireId(req.id(), "web-panel id");
        String relPath = isBlank(req.relativePath()) ? "components/" + id + "/web" : normalizeRelative(req.relativePath());
        if (req.source() != null) {
            Path src = requireReadableSource(req.source());
            copyIntoSpin(src, root, relPath, false);
        }
        AddRequest softwareReq = new AddRequest(
                "software", id, isBlank(req.component()) ? id : req.component(), req.version(),
                null, relPath, null, null, false, null, null, null, false, false,
                null, null, null, null, null, null, null, req.description(),
                req.materialization(), req.buildTier(), null, false);
        return addSoftware(root, softwareReq);
    }

    private static String setEntrypoint(Path root, AddRequest req) throws IOException {
        ObjectNode spin = requireV2Spin(root, "entrypoint");
        Path manifestPath = projectManifestPath(root, spin);
        ObjectNode project = readJson(manifestPath);
        String relPath = req.relativePath();
        if (req.source() != null) {
            Path src = requireReadableSource(req.source());
            if (isBlank(relPath)) {
                String id = isBlank(req.id()) ? spin.path("metadata").path("id").asText("product") : req.id().trim();
                relPath = "components/" + id + "/bin/" + src.getFileName();
            }
            copyIntoSpin(src, root, relPath, true);
        }
        if (isBlank(relPath)) throw new IOException("entrypoint requires --source or --path");
        relPath = normalizeRelative(relPath);
        ensureObject(project, "distribution").put("entrypoint", relPath);
        writeJson(manifestPath, project);
        return "Configured distribution.entrypoint -> " + relPath;
    }

    private static String setProductProfile(Path root, AddRequest req) throws IOException {
        ObjectNode spin = requireV2Spin(root, "product-profile");
        String relPath = req.relativePath();
        if (req.source() != null) {
            Path src = requireReadableSource(req.source());
            if (isBlank(relPath)) {
                String id = isBlank(req.id()) ? spin.path("metadata").path("id").asText("product") : req.id().trim();
                relPath = "components/" + id + "/" + src.getFileName();
            }
            copyIntoSpin(src, root, relPath, false);
        }
        if (isBlank(relPath)) throw new IOException("product-profile requires --source or --path");
        relPath = normalizeRelative(relPath);
        ensureObject(spin, "project").put("productProfile", relPath);
        writeYaml(root.resolve(SpinDefinition.MANIFEST), spin);
        Path manifestPath = projectManifestPath(root, spin);
        ObjectNode project = readJson(manifestPath);
        ensureObject(project, "metadata").put("spin.productProfile", relPath);
        writeJson(manifestPath, project);
        return "Configured productProfile -> " + relPath;
    }

    private static String removeFromProjectArray(Path root, String dottedPath, String id) throws IOException {
        ObjectNode spin = requireV2Spin(root, dottedPath);
        Path manifestPath = projectManifestPath(root, spin);
        ObjectNode project = readJson(manifestPath);
        String[] parts = dottedPath.split("\\.");
        ObjectNode holder = project;
        for (int i = 0; i < parts.length - 1; i++) {
            JsonNode next = holder.path(parts[i]);
            if (!next.isObject()) throw new IOException("Missing " + dottedPath + " in project manifest");
            holder = (ObjectNode) next;
        }
        String leaf = parts[parts.length - 1];
        ArrayNode array = ensureArray(holder, leaf);
        if (!removeById(array, id)) {
            throw new IOException("Entry not found in " + dottedPath + ": " + id);
        }
        writeJson(manifestPath, project);
        return "Removed '" + id + "' from " + dottedPath;
    }

    private static String removeModel(Path root, String id) throws IOException {
        ObjectNode spin = readYaml(root.resolve(SpinDefinition.MANIFEST));
        if (isProjectBacked(spin)) {
            Path manifestPath = projectManifestPath(root, spin);
            ObjectNode project = readJson(manifestPath);
            if (!removeById(ensureArray(project, "models"), id)) {
                throw new IOException("Model not found: " + id);
            }
            if (id.equals(project.path("metadata").path("spin.defaultModel").asText())) {
                ((ObjectNode) project.path("metadata")).remove("spin.defaultModel");
            }
            writeJson(manifestPath, project);
            return "Removed model '" + id + "'";
        }
        Path agentPath = agentManifestPath(root);
        ObjectNode agent = readAgentManifest(root);
        if (!removeById(ensureArray(agent, "models"), id)) {
            throw new IOException("Model not found: " + id);
        }
        writeAgentManifest(agentPath, agent);
        return "Removed model '" + id + "'";
    }

    private static String removeMcp(Path root, String id) throws IOException {
        Path agentPath = agentManifestPath(root);
        ObjectNode agent = readAgentManifest(root);
        ArrayNode servers = ensureArray(ensureObject(agent, "mcp"), "servers");
        if (!removeById(servers, id)) {
            throw new IOException("MCP server not found: " + id);
        }
        writeAgentManifest(agentPath, agent);
        return "Removed MCP server '" + id + "'";
    }

    private static String removeSkill(Path root, String id) throws IOException {
        Path agentPath = agentManifestPath(root);
        ObjectNode agent = readAgentManifest(root);
        ArrayNode skills = ensureArray(agent, "skills");
        for (int i = 0; i < skills.size(); i++) {
            JsonNode item = skills.get(i);
            String name = item.isObject() ? item.path("name").asText("") : item.asText("");
            if (id.equals(name)) {
                skills.remove(i);
                writeAgentManifest(agentPath, agent);
                return "Removed skill '" + id + "'";
            }
        }
        throw new IOException("Skill not found: " + id);
    }

    private static void copyIntoSpin(Path source, Path boundary, String relativePath, boolean executable)
            throws IOException {
        String normalized = normalizeRelative(relativePath);
        Path target = boundary.resolve(normalized).normalize();
        if (!target.startsWith(boundary)) {
            throw new IOException("Destination escapes spin root: " + relativePath);
        }
        if (Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) {
            Files.walkFileTree(source, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                    if (Files.isSymbolicLink(dir)) throw new IOException("Symbolic link not allowed in component source: " + dir);
                    Path dest = target.resolve(source.relativize(dir).toString()).normalize();
                    if (!dest.startsWith(boundary)) throw new IOException("Path escapes spin root: " + dest);
                    Files.createDirectories(dest);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    if (Files.isSymbolicLink(file) || !attrs.isRegularFile()) {
                        throw new IOException("Only regular files are allowed in component source: " + file);
                    }
                    Path dest = target.resolve(source.relativize(file).toString()).normalize();
                    if (!dest.startsWith(boundary)) throw new IOException("Path escapes spin root: " + dest);
                    Files.createDirectories(dest.getParent());
                    Files.copy(file, dest, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                    return FileVisitResult.CONTINUE;
                }
            });
        } else {
            Files.createDirectories(target.getParent());
            Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
            if (executable && !System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
                target.toFile().setExecutable(true, false);
            }
        }
    }

    private static Path requireSpinDirectory(Path spinDir) throws IOException {
        if (spinDir == null) throw new IOException("Spin directory is required");
        Path root = spinDir.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(root) || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Spin directory does not exist: " + root);
        }
        if (!Files.isRegularFile(root.resolve(SpinDefinition.MANIFEST), LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Not a spin directory (missing " + SpinDefinition.MANIFEST + "): " + root);
        }
        return root;
    }

    private static ObjectNode requireV2Spin(Path root, String feature) throws IOException {
        ObjectNode spin = readYaml(root.resolve(SpinDefinition.MANIFEST));
        if (!isProjectBacked(spin)) {
            throw new IOException("Component type '" + feature + "' requires a v2 project-backed spin (schemaVersion: '2')");
        }
        return spin;
    }

    private static boolean isProjectBacked(JsonNode spin) {
        String schema = spin.path("schemaVersion").asText("1").trim();
        return "2".equals(schema) || "v2".equalsIgnoreCase(schema);
    }

    private static Path projectTemplateDir(Path root, JsonNode spin) throws IOException {
        return SpinProjectComposition.requirePath(root, spin.path("project").path("template").asText("project"), "project.template");
    }

    private static Path projectManifestPath(Path root, JsonNode spin) throws IOException {
        return projectTemplateDir(root, spin).resolve("kompile.project.json");
    }

    private static Path agentManifestPath(Path root) {
        Path yaml = root.resolve("agent.yaml");
        if (Files.isRegularFile(yaml, LinkOption.NOFOLLOW_LINKS)) return yaml;
        Path json = root.resolve("agent.json");
        return Files.isRegularFile(json, LinkOption.NOFOLLOW_LINKS) ? json : yaml;
    }

    private static ObjectNode readAgentManifest(Path root) throws IOException {
        Path path = agentManifestPath(root);
        return path.getFileName().toString().endsWith(".json") ? readJson(path) : readYaml(path);
    }

    private static void writeAgentManifest(Path path, ObjectNode agent) throws IOException {
        if (path.getFileName().toString().endsWith(".json")) writeJson(path, agent);
        else writeYaml(path, agent);
    }

    private static ObjectNode readJson(Path path) throws IOException {
        JsonNode node = JSON.readTree(path.toFile());
        if (node == null || !node.isObject()) throw new IOException("Expected JSON object in " + path);
        return (ObjectNode) node;
    }

    private static void writeJson(Path path, ObjectNode value) throws IOException {
        Files.createDirectories(path.getParent());
        Files.writeString(path, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(value) + "\n", StandardCharsets.UTF_8);
    }

    private static ObjectNode readYaml(Path path) throws IOException {
        JsonNode node = YAML.readTree(Files.readString(path, StandardCharsets.UTF_8));
        if (node == null || !node.isObject()) throw new IOException("Expected YAML object in " + path);
        return (ObjectNode) node;
    }

    private static void writeYaml(Path path, ObjectNode value) throws IOException {
        Files.createDirectories(path.getParent());
        Files.writeString(path, YAML.writeValueAsString(value), StandardCharsets.UTF_8);
    }

    private static Path requireReadableSource(Path source) throws IOException {
        Path resolved = source.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(resolved) || !Files.exists(resolved, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Component source does not exist or is a symlink: " + source);
        }
        return resolved;
    }

    private static String normalizeRelative(String raw) throws IOException {
        String clean = raw.trim().replace('\\', '/');
        while (clean.startsWith("./")) clean = clean.substring(2);
        if (clean.isBlank() || clean.startsWith("/") || clean.contains(":") || clean.equals("..")
                || clean.startsWith("../") || clean.contains("/../") || clean.endsWith("/..")) {
            throw new IOException("Invalid relative spin path: " + raw);
        }
        return clean;
    }

    private static String normalizeType(String raw) throws IOException {
        if (raw == null || raw.isBlank()) throw new IOException("--type is required");
        return raw.trim().toLowerCase(Locale.ROOT);
    }

    private static String requireId(String value, String label) throws IOException {
        if (value == null || !value.trim().matches("[A-Za-z0-9][A-Za-z0-9._/-]{0,127}")) {
            throw new IOException("Invalid " + label + ": " + value);
        }
        return value.trim();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static ObjectNode ensureObject(ObjectNode parent, String field) {
        JsonNode existing = parent.get(field);
        if (existing != null && existing.isObject()) return (ObjectNode) existing;
        return parent.putObject(field);
    }

    private static ArrayNode ensureArray(ObjectNode parent, String field) {
        JsonNode existing = parent.get(field);
        if (existing != null && existing.isArray()) return (ArrayNode) existing;
        return parent.putArray(field);
    }

    private static void upsertById(ArrayNode array, String id, ObjectNode value) {
        for (int i = 0; i < array.size(); i++) {
            if (id.equals(array.get(i).path("id").asText())) {
                array.set(i, value);
                return;
            }
        }
        array.add(value);
    }

    private static boolean removeById(ArrayNode array, String id) {
        for (int i = 0; i < array.size(); i++) {
            if (id.equals(array.get(i).path("id").asText())) {
                array.remove(i);
                return true;
            }
        }
        return false;
    }
}
