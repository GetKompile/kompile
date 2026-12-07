/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.main.SpinCommandRegistrar;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Chat tool for inspecting, scaffolding, composing components into, validating, and building Kompile spins.
 */
public final class SpinTool implements CliTool {
    private final ObjectMapper objectMapper;
    private final Path workingDirectory;

    public SpinTool(ObjectMapper objectMapper, Path workingDirectory) {
        this.objectMapper = objectMapper;
        this.workingDirectory = workingDirectory;
    }

    @Override
    public String id() {
        return "spin";
    }

    @Override
    public String description() {
        return "Inspect, build, qualify, and manage Kompile spins and their components. "
                + "Actions: status, init, component_list, component_add, component_remove, validate, build, "
                + "bundle_installer, list, upgrade, rollback, qualify, provision, support_bundle, doctor.";
    }

    @Override
    public JsonNode parameterSchema() {
        ObjectNode schema = objectMapper.createObjectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        ObjectNode action = props.putObject("action");
        action.put("type", "string");
        action.put("description", "Spin operation to perform");
        ArrayNode values = action.putArray("enum");
        for (String a : List.of("status", "init", "component_list", "component_add",
                "component_remove", "validate", "build", "bundle_installer", "list",
                "upgrade", "rollback", "qualify", "provision", "support_bundle", "doctor")) {
            values.add(a);
        }
        props.putObject("directory").put("type", "string")
                .put("description", "Spin source directory or installed spin home (defaults to current working directory)");
        props.putObject("project").put("type", "boolean")
                .put("description", "For init: create a v2 project-backed spin (default: true)");
        props.putObject("id").put("type", "string").put("description", "Spin or component id");
        props.putObject("display_name").put("type", "string").put("description", "Display name for init");
        props.putObject("version").put("type", "string").put("description", "Version string");
        props.putObject("delivery").put("type", "string").put("description", "Delivery mode for init: native, mixed, jar");
        props.putObject("type").put("type", "string")
                .put("description", "Component type for component_add/component_remove (software, kompile-runtime, mcp, skill, model, pipeline, target, project-component, web-panel, entrypoint, product-profile, role, hook, workflow, enforcer, permissions, knowledge-pack)");
        props.putObject("component").put("type", "string").put("description", "Logical component name");
        props.putObject("source").put("type", "string").put("description", "Host file/directory to stage into the spin");
        props.putObject("path").put("type", "string").put("description", "Spin-relative path");
        props.putObject("command").put("type", "string").put("description", "Command path for mcp component");
        props.putObject("runtime_dir").put("type", "string").put("description", "Kompile distribution directory");
        props.putObject("output").put("type", "string").put("description", "Output .kspin path for build");
        props.putObject("os").put("type", "string").put("description", "Target OS for --type target");
        props.putObject("arch").put("type", "string").put("description", "Target architecture for --type target");
        props.putObject("backend").put("type", "string").put("description", "Target backend for --type target");
        props.putObject("all_runtime").put("type", "boolean").put("description", "Register all Kompile runtime components present in runtime_dir");
        props.putObject("extra_args").put("type", "array")
                .put("description", "Additional raw flags forwarded to kompile spin")
                .putObject("items").put("type", "string");
        schema.putArray("required").add("action");
        return schema;
    }

    @Override
    public String permissionKey() {
        return "spin";
    }

    @Override
    public ToolResult execute(JsonNode params, ToolContext context) {
        String action = params.path("action").asText("status").trim().toLowerCase(Locale.ROOT);
        Path cwd = context != null && context.getWorkingDirectory() != null
                ? context.getWorkingDirectory()
                : (workingDirectory != null ? workingDirectory : Path.of("."));
        String dir = text(params, "directory");
        Path resolvedDir = dir == null ? cwd : cwd.resolve(dir).normalize();

        if ("status".equals(action)) {
            return ToolResult.success(SpinCommandRegistrar.describeSpinStatus(resolvedDir));
        }

        List<String> args = new ArrayList<>();
        switch (action) {
            case "init" -> {
                args.add("init");
                args.add(resolvedDir.toString());
                if (params.path("project").asBoolean(true)) args.add("--project");
                addOpt(args, "--id", text(params, "id"));
                addOpt(args, "--display-name", text(params, "display_name"));
                addOpt(args, "--version", text(params, "version"));
                addOpt(args, "--delivery", text(params, "delivery"));
                addOpt(args, "--runtime-dir", text(params, "runtime_dir"));
            }
            case "component_list" -> {
                args.add("component");
                args.add("list");
                args.add(resolvedDir.toString());
            }
            case "component_add" -> {
                args.add("component");
                args.add("add");
                args.add(resolvedDir.toString());
                addOpt(args, "--type", text(params, "type"));
                addOpt(args, "--id", text(params, "id"));
                addOpt(args, "--component", text(params, "component"));
                addOpt(args, "--version", text(params, "version"));
                addOpt(args, "--source", text(params, "source"));
                addOpt(args, "--path", text(params, "path"));
                addOpt(args, "--command", text(params, "command"));
                addOpt(args, "--runtime-dir", text(params, "runtime_dir"));
                addOpt(args, "--os", text(params, "os"));
                addOpt(args, "--arch", text(params, "arch"));
                addOpt(args, "--backend", text(params, "backend"));
                if (params.path("all_runtime").asBoolean(false)) args.add("--all");
            }
            case "component_remove" -> {
                args.add("component");
                args.add("remove");
                args.add(resolvedDir.toString());
                addOpt(args, "--type", text(params, "type"));
                addOpt(args, "--id", text(params, "id"));
            }
            case "validate" -> {
                args.add("validate");
                args.add(resolvedDir.toString());
                addOpt(args, "--runtime-dir", text(params, "runtime_dir"));
            }
            case "build" -> {
                args.add("build");
                args.add(resolvedDir.toString());
                addOpt(args, "-o", text(params, "output"));
                addOpt(args, "--runtime-dir", text(params, "runtime_dir"));
            }
            case "bundle_installer" -> {
                args.add("bundle-installer");
                String src = text(params, "source");
                if (src == null) return ToolResult.error("bundle_installer requires 'source' (.kspin path)");
                args.add(src);
                addOpt(args, "-o", text(params, "output"));
            }
            case "list" -> {
                args.add("list");
                if (text(params, "directory") != null) {
                    args.add("--home");
                    args.add(resolvedDir.toString());
                }
            }
            case "upgrade" -> {
                args.add("upgrade");
                String src = text(params, "source");
                if (src == null) return ToolResult.error("upgrade requires 'source' (.kspin path or URL)");
                args.add(src);
                if (text(params, "directory") != null) {
                    args.add("--home");
                    args.add(resolvedDir.toString());
                }
            }
            case "rollback" -> {
                args.add("rollback");
                args.add("--home");
                args.add(resolvedDir.toString());
                addOpt(args, "--release", text(params, "version"));
            }
            case "qualify" -> {
                args.add("qualify");
                args.add("--home");
                args.add(resolvedDir.toString());
            }
            case "provision" -> {
                args.add("provision");
                args.add("--home");
                args.add(resolvedDir.toString());
                addOpt(args, "--manifest", text(params, "source"));
            }
            case "support_bundle" -> {
                args.add("support-bundle");
                args.add("--home");
                args.add(resolvedDir.toString());
                addOpt(args, "-o", text(params, "output"));
            }
            case "doctor" -> {
                args.add("doctor");
                args.add("--home");
                args.add(resolvedDir.toString());
            }
            default -> {
                return ToolResult.error("Unknown spin action: " + action);
            }
        }
        JsonNode extra = params.path("extra_args");
        if (extra.isArray()) {
            for (JsonNode item : extra) {
                if (item.isTextual() && !item.asText().isBlank()) args.add(item.asText());
            }
        }
        try {
            var result = SpinCommandRegistrar.runSpinCaptured(args, cwd);
            if (result.exitCode() == 0) {
                return ToolResult.success(result.output().isEmpty() ? "OK" : result.output());
            }
            return ToolResult.error("kompile spin failed (exit " + result.exitCode() + "):\n" + result.output());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ToolResult.error("Spin command interrupted");
        } catch (Exception e) {
            return ToolResult.error("Spin command failed: " + e.getMessage());
        }
    }

    private static String text(JsonNode params, String field) {
        JsonNode node = params.path(field);
        if (!node.isTextual()) return null;
        String value = node.asText().trim();
        return value.isEmpty() ? null : value;
    }

    private static void addOpt(List<String> args, String flag, String value) {
        if (value != null && !value.isBlank()) {
            args.add(flag);
            args.add(value);
        }
    }
}
