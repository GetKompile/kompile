/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main.chat.agent;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.main.chat.config.SystemPromptManager;
import ai.kompile.cli.main.chat.config.KompileToolGuidance;
import ai.kompile.cli.main.chat.skill.CustomSkillLoader;
import ai.kompile.cli.main.chat.skill.ManagedBlockOwnership;
import ai.kompile.cli.main.chat.skill.SkillConfig;
import ai.kompile.cli.main.chat.skill.SkillRegistry;
import ai.kompile.cli.main.chat.skill.SkillsInjection;
import ai.kompile.cli.main.chat.skill.SkillsMarkdownGenerator;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Immutable project instructions and skills loaded for one chat working directory.
 * All standard-chat transports use this object so displaying project context and
 * actually sending it to a model cannot drift into separate code paths.
 */
public final class ProjectChatContext {

    private static final int DEFAULT_MAX_CONTEXT_CHARS = 1_000_000;
    private final Path workingDirectory;
    private final String agentsMdContent;
    private final String claudeAgentsMdContent;
    private final List<Path> agentsMdFiles;
    private final AgentsMdLoader agentsLoader;
    private final SkillRegistry skillRegistry;
    private final String skillsContent;
    private final String claudeSkillsContent;
    private final String graphInventoryContent;
    private final boolean workspaceInstructions;

    private ProjectChatContext(Path workingDirectory, SkillRegistry skillRegistry) {
        this(workingDirectory, skillRegistry, true);
    }

    private ProjectChatContext(Path workingDirectory, SkillRegistry skillRegistry, boolean workspaceInstructions) {
        this.workingDirectory = workingDirectory.toAbsolutePath().normalize();
        this.skillRegistry = skillRegistry;
        this.workspaceInstructions = workspaceInstructions;
        if (!workspaceInstructions) {
            this.agentsMdContent = "";
            this.claudeAgentsMdContent = "";
            this.agentsMdFiles = List.of();
            this.agentsLoader = null;
            this.skillsContent = "";
            this.claudeSkillsContent = "";
            this.graphInventoryContent = "";
            return;
        }
        this.agentsLoader = new AgentsMdLoader(this.workingDirectory);
        this.agentsMdContent = agentsLoader.load();
        this.claudeAgentsMdContent = agentsLoader.load(file -> !nativeClaudeImports(file));
        this.agentsMdFiles = List.copyOf(agentsLoader.listFiles());
        this.skillsContent = SkillsMarkdownGenerator.generateCompact(skillRegistry.all());
        Set<String> nativeClaudeSkills = new CustomSkillLoader(this.workingDirectory).nativeClaudeSkillNames();
        if (nativeClaudeSkills.isEmpty()) {
            this.claudeSkillsContent = this.skillsContent;
        } else {
            List<SkillConfig> nonNativeSkills = skillRegistry.all().stream()
                    .filter(s -> !nativeClaudeSkills.contains(s.getName().toLowerCase(Locale.ROOT)))
                    .toList();
            this.claudeSkillsContent = SkillsMarkdownGenerator.generateCompact(nonNativeSkills);
        }
        this.graphInventoryContent = ProjectGraphInventory.renderSummary(this.workingDirectory);
        int maxChars = Integer.getInteger(
                "kompile.chat.maxProjectContextChars", DEFAULT_MAX_CONTEXT_CHARS);
        int totalChars = agentsMdContent.length()
                + (skillsContent == null ? 0 : skillsContent.length());
        if (totalChars > maxChars) {
            throw new IllegalStateException("Project instructions and skill catalog require "
                    + totalChars + " characters, exceeding the configured limit " + maxChars);
        }
    }

    /** Frozen product roles supply instructions; workspace data is not an extra coding-policy layer. */
    public static ProjectChatContext forProduct(Path workingDirectory) {
        return new ProjectChatContext(workingDirectory, SkillRegistry.empty(), false);
    }

    /** Load built-in and custom skills together with the effective AGENTS.md hierarchy. */
    public static ProjectChatContext load(Path workingDirectory) {
        SkillRegistry skills = new SkillRegistry();
        for (SkillConfig custom : new CustomSkillLoader(workingDirectory).loadAll().values()) {
            skills.register(custom);
        }
        return new ProjectChatContext(workingDirectory, skills);
    }

    /** Reuse a registry already owned by a REPL while loading the same instructions. */
    public static ProjectChatContext load(Path workingDirectory, SkillRegistry skillRegistry) {
        return new ProjectChatContext(workingDirectory,
                skillRegistry != null ? skillRegistry : load(workingDirectory).skillRegistry());
    }

    public Path workingDirectory() {
        return workingDirectory;
    }

    public String agentsMdContent() {
        return agentsMdContent;
    }

    public List<Path> agentsMdFiles() {
        return agentsMdFiles;
    }

    public SkillRegistry skillRegistry() {
        return skillRegistry;
    }

    /** Render the supplemental system-prompt fragment shared by local and server chat. */
    public String renderSystemPrompt() {
        return renderSystemPrompt(false);
    }

    /** Native Claude also loads CLAUDE.md imports; don't append the same AGENTS.md twice. */
    public String renderSystemPrompt(boolean nativeClaude) {
        return render(nativeClaude, false);
    }

    /**
     * A Kompile worker's fragment: the same instructions, with a skills section that says how
     * a worker loads a skill (through Kompile, on every route, so each load is measured).
     * AGENTS.md carries only the files {@link #workerAgentsMd} sends on this runtime.
     */
    public String renderWorkerSystemPrompt(String runtime, String mode) {
        List<Path> sent = workerAgentsMd(runtime, mode).sent();
        return render(workerAgentsMdContent(sent::contains), true);
    }

    /** Which AGENTS.md files Kompile sends a worker, and which its runtime loads on its own. */
    public record WorkerAgentsMdFiles(List<Path> sent, List<Path> runtimeLoaded) { }

    /** See {@link WorkerAgentsMd} for the modes and which runtime loads what. */
    public WorkerAgentsMdFiles workerAgentsMd(String runtime, String mode) {
        List<Path> sent = new ArrayList<>();
        List<Path> runtimeLoaded = new ArrayList<>();
        for (Path file : agentsMdFiles) {
            boolean loadedByRuntime = loadedByRuntime(runtime, file);
            if (loadedByRuntime) runtimeLoaded.add(file);
            boolean send = switch (mode) {
                case WorkerAgentsMd.INCLUDE -> true;
                case WorkerAgentsMd.SKIP -> false;
                default -> !loadedByRuntime;
            };
            if (send) sent.add(file);
        }
        return new WorkerAgentsMdFiles(List.copyOf(sent), List.copyOf(runtimeLoaded));
    }

    private boolean loadedByRuntime(String runtime, Path file) {
        if (isKompileGlobal(file)) return false;
        if (WorkerAgentsMd.loadsProjectAgentsMd(runtime)) return true;
        return WorkerAgentsMd.CLAUDE_CODE.equals(runtime) && nativeClaudeImports(file);
    }

    private String workerAgentsMdContent(Predicate<Path> send) {
        return agentsLoader == null ? "" : agentsLoader.load(send);
    }

    private String render(boolean nativeClaude, boolean worker) {
        return render(nativeClaude ? claudeAgentsMdContent : agentsMdContent, worker, nativeClaude);
    }

    private String render(String agentsContent, boolean worker) {
        return render(agentsContent, worker, false);
    }

    private String render(String agentsContent, boolean worker, boolean nativeClaude) {
        StringBuilder prompt = new StringBuilder(workspaceInstructions ? KompileToolGuidance.PROMPT : "");
        String projectInstructions = stripLeakedManagedBlocks(agentsContent);
        if (!projectInstructions.isBlank()) {
            prompt.append("\n\n# Project Instructions (from AGENTS.md)\n\n")
                    .append(projectInstructions);
        }
        String skillsPrompt = worker ? renderWorkerSkillsPrompt() : renderSkillsPrompt(nativeClaude);
        if (!skillsPrompt.isBlank()) {
            if (prompt.length() > 0) prompt.append("\n\n");
            prompt.append(skillsPrompt);
        }
        if (graphInventoryContent != null && !graphInventoryContent.isBlank()) {
            if (prompt.length() > 0) prompt.append("\n\n");
            prompt.append(graphInventoryContent);
        }
        return prompt.toString();
    }

    /**
     * The pieces {@link #renderWorkerSystemPrompt} is built from, each with where it was loaded
     * from, for a worker's token breakdown.
     */
    public List<SubagentBreakdown.Section> promptSections(String runtime, String mode) {
        List<SubagentBreakdown.Section> sections = new ArrayList<>();
        if (workspaceInstructions) {
            sections.add(new SubagentBreakdown.Section("Kompile tool guidance", "built-in (KompileToolGuidance)",
                    KompileToolGuidance.PROMPT.length()));
        }
        List<Path> sent = workerAgentsMd(runtime, mode).sent();
        String projectInstructions = stripLeakedManagedBlocks(workerAgentsMdContent(sent::contains));
        if (!projectInstructions.isBlank()) {
            String sources = sent.stream().map(Path::toString)
                    .collect(Collectors.joining(", "));
            sections.add(new SubagentBreakdown.Section("AGENTS.md", sources + " (mode " + mode + ")",
                    projectInstructions.length()));
        }
        String skillsPrompt = renderWorkerSkillsPrompt();
        if (!skillsPrompt.isBlank()) {
            sections.add(new SubagentBreakdown.Section("skills catalog",
                    skillRegistry.all().size() + " skills (names + descriptions)", skillsPrompt.length()));
        }
        if (graphInventoryContent != null && !graphInventoryContent.isBlank()) {
            sections.add(new SubagentBreakdown.Section("project knowledge graphs",
                    "data/crawls/*/graph.kgraph manifests", graphInventoryContent.length()));
        }
        return sections;
    }

    /**
     * Recognize only a direct, standalone sibling import in an ancestor CLAUDE.md.
     * Keep instructions for every uncertain case (nested imports, examples, unreadable
     * files, global Kompile instructions outside this directory hierarchy).
     */
    /**
     * The AGENTS.md files a worker's runtime loads on its own, with their size, so the
     * breakdown can name them inside what the runtime added.
     */
    public List<SubagentBreakdown.Section> runtimeLoadedSections(String runtime, String mode) {
        List<SubagentBreakdown.Section> sections = new ArrayList<>();
        for (Path file : workerAgentsMd(runtime, mode).runtimeLoaded()) {
            try {
                sections.add(new SubagentBreakdown.Section("AGENTS.md (" + WorkerAgentsMd.label(runtime) + " loads it)",
                        file.toString(), Files.readString(file).strip().length()));
            } catch (IOException unreadable) {
                // The runtime cannot read it either.
            }
        }
        return sections;
    }

    private static boolean isKompileGlobal(Path agentsFile) {
        return agentsFile.equals(KompileHome.homeDirectory().toPath().resolve("AGENTS.md")
                .toAbsolutePath().normalize());
    }

    private boolean nativeClaudeImports(Path agentsFile) {
        if (isKompileGlobal(agentsFile)) return false;
        Path parent = agentsFile.toAbsolutePath().normalize().getParent();
        if (parent == null || !workingDirectory.startsWith(parent)) return false;
        Path claudeFile = parent.resolve("CLAUDE.md");
        if (!Files.isRegularFile(claudeFile, LinkOption.NOFOLLOW_LINKS)) return false;
        try {
            String content = Files.readString(claudeFile);
            // Conservatively retain commented imports rather than interpreting HTML.
            if (content.contains("<!--")) return false;
            char fence = 0;
            int fenceLength = 0;
            for (String raw : content.lines().toList()) {
                // Four-space/tab indentation is a code example, not an import.
                if (raw.startsWith("    ") || raw.startsWith("\t")) continue;
                String line = raw.strip();
                int run = 0;
                if (line.startsWith("`") || line.startsWith("~")) {
                    while (run < line.length() && line.charAt(run) == line.charAt(0)) run++;
                }
                if (run >= 3) {
                    if (fence == 0) {
                        fence = line.charAt(0);
                        fenceLength = run;
                    } else if (line.charAt(0) == fence && run >= fenceLength
                            && line.substring(run).isBlank()) {
                        fence = 0;
                    }
                    continue;
                }
                if (fence == 0 && (line.equals("@AGENTS.md") || line.equals("@./AGENTS.md"))) {
                    return true;
                }
            }
        } catch (IOException ignored) {
            // Native loading is uncertain: keep the Kompile copy.
        }
        return false;
    }

    /**
     * Drop any KOMPILE MANAGED SYSTEM PROMPT or KOMPILE MANAGED SKILLS blocks found
     * verbatim in AGENTS.md before it is inlined into a chat system prompt. Sessions
     * that die without running cleanup() can leave these blocks behind in the file;
     * without this, every future chat turn would duplicate that leaked content back
     * into the model's context.
     */
    private static String stripLeakedManagedBlocks(String content) {
        String withoutSystemPrompt = ManagedBlockOwnership.stripManagedBlocks(content,
                SystemPromptManager.MANAGED_PROMPT_BEGIN, SystemPromptManager.MANAGED_PROMPT_END);
        return ManagedBlockOwnership.stripManagedBlocks(withoutSystemPrompt,
                SkillsInjection.SKILLS_BEGIN_PREFIX, SkillsInjection.SKILLS_END_PREFIX);
    }

    /** The skills section of a worker's prompt: the catalog plus how to load one when the task needs it. */
    public String renderWorkerSkillsPrompt() {
        if (skillsContent == null || skillsContent.isBlank()) return "";
        return "# Kompile Skills\n\n"
                + "Load a skill's full instructions only when your task needs them: call the "
                + "`skill_manager` tool with action=get_skill name=<skill> (load skill_manager through "
                + "your tool loader first if it is not listed). Slash commands do not exist here.\n\n"
                + skillsContent.strip();
    }

    public String renderSkillsPrompt() {
        return renderSkillsPrompt(false);
    }

    private String renderSkillsPrompt(boolean nativeClaude) {
        String content = nativeClaude ? claudeSkillsContent : skillsContent;
        if (content == null || content.isBlank()) return "";
        return "# Kompile Skills\n\n"
                + "The normal Kompile chat has loaded these skills. When a user invokes one, "
                + "follow the expanded <skill> instructions in that user turn.\n\n"
                + content.strip();
    }
}
