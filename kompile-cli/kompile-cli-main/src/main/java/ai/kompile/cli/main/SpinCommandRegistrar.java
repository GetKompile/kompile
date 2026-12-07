/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main;

import ai.kompile.cli.common.util.JavaRuntimeLocator;
import ai.kompile.cli.main.install.registry.ComponentRegistry;
import ai.kompile.cli.plugin.api.CliCommandRegistrar;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import picocli.CommandLine;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;

/** Registers {@code kompile spin} as the product-facing alias for {@code kompile-agent spin}. */
public final class SpinCommandRegistrar implements CliCommandRegistrar {
    private static final ObjectMapper JSON = new ObjectMapper();

    public record ExecutionResult(int exitCode, String output) { }

    @Override
    public void registerCommands(CommandLine mainAppCommandLine) {
        if (!mainAppCommandLine.getSubcommands().containsKey("spin")) {
            mainAppCommandLine.addSubcommand("spin", new SpinDelegate());
        }
    }

    /** Execute a {@code kompile-agent spin ...} command and capture combined stdout/stderr for chat/tools. */
    public static ExecutionResult runSpinCaptured(List<String> spinArgs, Path workingDir)
            throws IOException, InterruptedException {
        List<String> command = buildAgentSpinCommand(spinArgs);
        if (command == null) {
            return new ExecutionResult(1,
                    "'kompile-agent' is required for spin management but was not found. "
                            + "Install a full/local Kompile distribution or set KOMPILE_INSTALL_DIR.");
        }
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        if (workingDir != null && Files.isDirectory(workingDir)) {
            builder.directory(workingDir.toFile());
        }
        File distributionHome = inferDistHomeFromCommand(command);
        if (distributionHome != null) {
            builder.environment().put("KOMPILE_INSTALL_DIR", distributionHome.getAbsolutePath());
        }
        Process process = builder.start();
        String output;
        try (var stream = process.getInputStream()) {
            output = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
        int exit = SpinDelegate.waitFor(process);
        return new ExecutionResult(exit, output.strip());
    }

    /** Inspect spin status from active runtime env, installed workspace metadata, or a spin source directory. */
    public static String describeSpinStatus(Path workingDir) {
        Path root = workingDir == null ? Path.of(".").toAbsolutePath().normalize()
                : workingDir.toAbsolutePath().normalize();
        StringBuilder out = new StringBuilder();
        Path installedMeta = root.resolve(".kompile/spin.json");
        if (Files.isRegularFile(installedMeta)) {
            try {
                JsonNode meta = JSON.readTree(installedMeta.toFile());
                out.append("Active installed spin workspace:\n");
                out.append("  ID:          ").append(meta.path("id").asText("unknown")).append("\n");
                out.append("  Display:     ").append(meta.path("displayName").asText("")).append("\n");
                out.append("  Version:     ").append(meta.path("version").asText("")).append("\n");
                out.append("  Delivery:    ").append(meta.path("delivery").asText("")).append("\n");
                out.append("  Role:        ").append(meta.path("role").asText("")).append("\n");
                out.append("  Release:     ").append(meta.path("releaseRoot").asText("")).append("\n");
                out.append("  Spin Home:   ").append(meta.path("spinHome").asText("")).append("\n");
                out.append("  Workspace:   ").append(meta.path("workspace").asText("")).append("\n");
                String target = System.getenv("KOMPILE_SPIN_TARGET");
                if (target != null && !target.isBlank()) {
                    out.append("  Target:      ").append(target)
                            .append(" (backend=").append(System.getenv("KOMPILE_SPIN_TARGET_BACKEND")).append(")\n");
                }
            } catch (IOException e) {
                out.append("Active spin metadata unreadable: ").append(e.getMessage()).append("\n");
            }
        }
        Path sourceManifest = root.resolve("spin.yaml");
        if (Files.isRegularFile(sourceManifest)) {
            out.append(out.length() > 0 ? "\n" : "");
            out.append("Spin source directory detected: ").append(root).append("\n");
            Path projectManifest = root.resolve("project/kompile.project.json");
            if (Files.isRegularFile(projectManifest)) {
                try {
                    JsonNode project = JSON.readTree(projectManifest.toFile());
                    JsonNode dist = project.path("distribution");
                    out.append("  Schema:      v2 (project-backed)\n");
                    out.append("  Delivery:    ").append(dist.path("delivery").asText("native")).append("\n");
                    out.append("  Software:    ").append(dist.path("software").size()).append(" item(s)\n");
                    out.append("  Targets:     ").append(dist.path("targets").size()).append(" target(s)\n");
                    out.append("  Models:      ").append(project.path("models").size()).append(" model(s)\n");
                    out.append("  Pipelines:   ").append(project.path("pipelines").size()).append(" pipeline(s)\n");
                    out.append("  Components:  ").append(project.path("components").size()).append(" project component(s)\n");
                } catch (IOException e) {
                    out.append("  Project manifest unreadable: ").append(e.getMessage()).append("\n");
                }
            } else {
                out.append("  Schema:      v1 (agent bundle)\n");
            }
        }
        if (out.isEmpty()) {
            out.append("No active spin workspace or spin.yaml in ").append(root).append(".\n");
            out.append("Create one with: /spin init <dir> --project\n");
            out.append("Or manage components: /spin component list|add|remove <dir> ...\n");
        }
        return out.toString().stripTrailing();
    }

    private static List<String> buildAgentSpinCommand(List<String> spinArgs) {
        ComponentRegistry registry = new ComponentRegistry();
        File binary = registry.getDistributionBinaryPath("kompile-agent");
        if (binary != null) return binaryCommand(binary, spinArgs);

        File jar = registry.getDistributionJarPath("kompile-agent");
        if (jar != null) return jarCommand(jar, spinArgs);

        File fromPath = SpinDelegate.findOnPath("kompile-agent");
        if (fromPath != null) return binaryCommand(fromPath, spinArgs);

        File homeBinary = new File(Info.homeDirectory(), "bin/kompile-agent");
        if (homeBinary.canExecute()) return binaryCommand(homeBinary, spinArgs);
        return null;
    }

    private static List<String> binaryCommand(File binary, List<String> spinArgs) {
        List<String> command = new ArrayList<>();
        command.add(binary.getAbsolutePath());
        command.add("spin");
        if (spinArgs == null || spinArgs.isEmpty()) command.add("--help");
        else command.addAll(spinArgs);
        return command;
    }

    private static List<String> jarCommand(File jar, List<String> spinArgs) {
        File distributionHome = ComponentRegistry.inferDistributionHome(jar.toPath());
        List<String> command = new ArrayList<>();
        command.add(JavaRuntimeLocator.javaExecutable());
        if (distributionHome != null) {
            command.add("-Dkompile.dist.home=" + distributionHome.getAbsolutePath());
        }
        command.add("-jar");
        command.add(jar.getAbsolutePath());
        command.add("spin");
        if (spinArgs == null || spinArgs.isEmpty()) command.add("--help");
        else command.addAll(spinArgs);
        return command;
    }

    private static File inferDistHomeFromCommand(List<String> command) {
        for (int i = 0; i < command.size(); i++) {
            if ("-jar".equals(command.get(i)) && i + 1 < command.size()) {
                return ComponentRegistry.inferDistributionHome(Path.of(command.get(i + 1)));
            }
        }
        return command.isEmpty() ? null : ComponentRegistry.inferDistributionHome(Path.of(command.get(0)));
    }

    @CommandLine.Command(name = "spin",
            description = "Build and run installable Kompile spins with custom prompts, MCP tools, and models.")
    static final class SpinDelegate implements Callable<Integer> {
        @CommandLine.Unmatched
        private String[] arguments;

        @Override
        public Integer call() throws Exception {
            ComponentRegistry registry = new ComponentRegistry();
            File binary = registry.getDistributionBinaryPath("kompile-agent");
            if (binary != null) return executeBinary(binary);

            File jar = registry.getDistributionJarPath("kompile-agent");
            if (jar != null) return executeJar(jar);

            File fromPath = findOnPath("kompile-agent");
            if (fromPath != null) return executeBinary(fromPath);

            File homeBinary = new File(Info.homeDirectory(), "bin/kompile-agent");
            if (homeBinary.canExecute()) return executeBinary(homeBinary);

            System.err.println("'kompile-agent' is required for spin management but was not found.");
            System.err.println("Install a full/local Kompile distribution or set KOMPILE_INSTALL_DIR.");
            return 1;
        }

        private int executeBinary(File binary) throws IOException, InterruptedException {
            List<String> command = childArguments();
            command.add(0, binary.getAbsolutePath());
            ProcessBuilder builder = new ProcessBuilder(command).inheritIO();
            File distributionHome = ComponentRegistry.inferDistributionHome(binary.toPath());
            if (distributionHome != null) {
                builder.environment().put("KOMPILE_INSTALL_DIR", distributionHome.getAbsolutePath());
            }
            return waitFor(builder.start());
        }

        private int executeJar(File jar) throws IOException, InterruptedException {
            File distributionHome = ComponentRegistry.inferDistributionHome(jar.toPath());
            List<String> command = new ArrayList<>();
            command.add(JavaRuntimeLocator.javaExecutable());
            if (distributionHome != null) {
                command.add("-Dkompile.dist.home=" + distributionHome.getAbsolutePath());
            }
            command.add("-jar");
            command.add(jar.getAbsolutePath());
            command.addAll(childArguments());
            ProcessBuilder builder = new ProcessBuilder(command).inheritIO();
            if (distributionHome != null) {
                builder.environment().put("KOMPILE_INSTALL_DIR", distributionHome.getAbsolutePath());
            }
            return waitFor(builder.start());
        }

        private List<String> childArguments() {
            List<String> child = new ArrayList<>();
            child.add("spin");
            if (arguments == null || arguments.length == 0) child.add("--help");
            else child.addAll(List.of(arguments));
            return child;
        }

        private static File findOnPath(String name) {
            String path = System.getenv("PATH");
            if (path == null || path.isBlank()) return null;
            for (String directory : path.split(java.util.regex.Pattern.quote(File.pathSeparator))) {
                if (directory.isBlank()) continue;
                File candidate = new File(directory, name);
                if (candidate.canExecute()) return candidate;
                File windows = new File(directory, name + ".exe");
                if (windows.canExecute()) return windows;
            }
            return null;
        }

        private static int waitFor(Process process) throws InterruptedException {
            try {
                return process.waitFor();
            } catch (InterruptedException e) {
                process.destroy();
                if (process.isAlive()) process.destroyForcibly();
                Thread.currentThread().interrupt();
                throw e;
            }
        }
    }
}
