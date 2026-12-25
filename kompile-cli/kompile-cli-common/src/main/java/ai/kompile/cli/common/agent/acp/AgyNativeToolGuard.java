/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.common.agent.acp;

import ai.kompile.cli.common.KompileHome;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Keeps agy (Antigravity) on Kompile's tools. agy's own file, shell, search and web tools are
 * denied by a {@code PreToolUse} hook whose reason names the Kompile tool that does the job,
 * so the model retries there. The hook lives in a Kompile-owned workspace the launch adds with
 * {@code --add-dir}; agy loads each workspace's {@code .agents/hooks.json}.
 * <p>
 * The same workspace carries an {@code AGENTS.md} routing note ({@link #routingNote()}), which
 * agy loads as a context file of an added directory (verified over ACP: with it the model's
 * first call is Kompile's {@code read}, without it agy's {@code read_file}). The note spares
 * the turn the denied call; the hook stays the enforcement. agy does not load
 * {@code .agents/rules/} from an added directory over ACP, so the note is not a rule file.
 * <p>
 * The tool names are agy 1.5.18's: the ACP server's declared tools (verified live) and the
 * {@code init} tool list of its print mode. Tools Kompile has no counterpart for (browser,
 * questions, task tracking, MCP plumbing) stay agy's.
 */
public final class AgyNativeToolGuard {

    /** agy's native tool → the Kompile tool to use instead. */
    public static final Map<String, String> REDIRECTS = redirects();

    static final String HOOK_NAME = "kompile-native-tool-guard";
    static final String BRAIN_GUARD_HOOK_NAME = "kompile-brain-guard";
    static final String MEMORY_GATE_HOOK_NAME = "kompile-memory-mandate-guard";
    /** Shared env var pointing at the per-session JSON file {@code {"gate":true|false}}. */
    public static final String MEMORY_GATE_ENV = "KOMPILE_MEMORY_MANDATE_STATE";
    static final String BRAIN_GUARD_DENY_REASON =
            "BLOCKED: direct access to Antigravity's brain directory is disabled in Kompile. "
                    + "Use Kompile's `memory` tool instead: mcp_kompile_memory, or if that name is not loaded, "
                    + "call_mcp_tool with ServerName \"kompile\" and ToolName \"memory\" "
                    + "(e.g. action=\"recall\", \"read\", \"list\", or \"save\").";
    private static final String MEMORY_GATE_DENY_REASON =
            "[kompile] MEMORY MANDATE: this tool was not run. Complete a successful `memory` recall "
                    + "(mcp_kompile_memory or call_mcp_tool ServerName=\"kompile\" ToolName=\"memory\", "
                    + "action=recall query=<nonblank topic relevant to this request>) before retrying this "
                    + "tool or answering the user. A successful recall with no matches counts; saving is "
                    + "separate and does not count.";
    private static final ObjectMapper JSON = new ObjectMapper();

    private AgyNativeToolGuard() {
    }

    private static Map<String, String> redirects() {
        Map<String, String> map = new LinkedHashMap<>();
        // agy declares different built-ins per mode: read_file/write_file/edit_file/manage_task/
        // schedule/invoke_subagent/run_workflow/swarm/update_steps over ACP, and
        // view_file/write_to_file/replace_file_content/send_command_input/command_status in print mode.
        map.put("view_file", "read");
        map.put("read_file", "read");
        map.put("run_command", "bash");
        map.put("send_command_input", "process");
        map.put("command_status", "process");
        map.put("manage_task", "process");
        map.put("schedule", "process");
        map.put("write_to_file", "write");
        map.put("write_file", "write");
        map.put("replace_file_content", "edit");
        map.put("multi_replace_file_content", "edit");
        map.put("sed_file", "edit");
        map.put("edit_file", "edit");
        map.put("list_dir", "list");
        map.put("find_by_name", "glob");
        map.put("grep_search", "grep");
        map.put("search_web", "websearch");
        map.put("read_url_content", "webfetch");
        map.put("invoke_subagent", "task");
        map.put("define_subagent", "task");
        map.put("manage_subagents", "poll");
        map.put("run_workflow", "multi_task");
        map.put("swarm", "multi_task");
        map.put("send_message", "edit_coordinator");
        map.put("browser_subagent", "browser");
        map.put("update_steps", "todowrite");
        return Collections.unmodifiableMap(map);
    }

    /** The Kompile tools the redirects point at, each once, in redirect order. */
    public static List<String> kompileTools() {
        return REDIRECTS.values().stream().distinct().toList();
    }

    /** What the model is told when it reaches for {@code nativeTool}; null for a tool agy keeps. */
    public static String reason(String nativeTool) {
        String kompile = REDIRECTS.get(nativeTool);
        if (kompile == null) return null;
        if ("schedule".equals(nativeTool)) {
            return "BLOCKED: agy's schedule is disabled in Kompile (native timer/cron polling holds the turn open "
                    + "and bypasses Kompile's host monitors). Never poll on timers or sleep. Use Kompile's `process` "
                    + "tool instead: mcp_kompile_process, or if that name is not loaded, call_mcp_tool with "
                    + "ServerName \"kompile\" and ToolName \"process\". Launch long-running commands or external-job "
                    + "watchers (e.g. `gh run watch <id>`) with action=\"launch\" (which automatically installs a "
                    + "host completion monitor), or attach with action=\"monitor\" / action=\"notify\" (or `poll` "
                    + "action=\"monitor\" for background subagents), then end your turn so Kompile wakes you when it finishes.";
        }
        String also = switch (kompile) {
            case "bash" -> " Long-running or background commands go through Kompile's `process` tool "
                    + "(action=\"launch\", auto-monitored so Kompile wakes you on exit).";
            case "process" -> " Start, list, watch (action=\"monitor\"), inspect, and stop commands with "
                    + "Kompile's `process` tool — wait with completion monitors, never poll.";
            case "task" -> " Native agy subagents run outside Kompile's harness with no panel row, monitor, "
                    + "or usage tracking; delegate through Kompile's `task`, `multi_task`, or `quorum_task` tools instead.";
            case "multi_task" -> " Native agy workflows and swarms run outside Kompile's harness; fan out or "
                    + "coordinate agents through Kompile's `multi_task`, `quorum_task`, or `task` tools instead.";
            case "poll" -> " Inspect or monitor Kompile subagents with `poll` (action=\"list\" or action=\"monitor\"); "
                    + "never poll in loops.";
            case "edit_coordinator" -> " Send cross-agent messages through Kompile's `edit_coordinator` "
                    + "(action=\"send_message\", \"read_messages\", \"query_agents\").";
            case "todowrite" -> " Track multi-step checklists in Kompile with `todowrite` / `todoread`.";
            default -> "";
        };
        return "BLOCKED: agy's " + nativeTool + " is disabled in Kompile. Use Kompile's `" + kompile
                + "` tool instead: mcp_kompile_" + kompile + ", or if that name is not loaded, call_mcp_tool"
                + " with ServerName \"kompile\" and ToolName \"" + kompile + "\"." + also;
    }

    /**
     * The guard workspace's {@code AGENTS.md}: agy's own tools for files, commands, search, web,
     * timers/polling, subagents/swarms/workflows, messaging and checklists are refused, and the
     * Kompile tool to call instead for each.
     */
    public static String routingNote() {
        Map<String, List<String>> nativesByKompile = new LinkedHashMap<>();
        REDIRECTS.forEach((nativeTool, kompile) ->
                nativesByKompile.computeIfAbsent(kompile, ignored -> new ArrayList<>()).add(nativeTool));
        StringBuilder note = new StringBuilder("""
                # Kompile tool routing

                This session runs inside Kompile. agy's own tools for files, commands, search, web,
                timers/polling, background tasks, subagents, workflows, swarms, messaging and checklists
                are disabled here, and every call to one of them is refused. Use the Kompile MCP server's
                tools from the start. Call each one as mcp_kompile_<tool>, or, when that name is not
                loaded, through call_mcp_tool with ServerName "kompile" and ToolName "<tool>".

                """);
        nativesByKompile.forEach((kompile, natives) -> note.append("- `").append(kompile)
                .append("` instead of ").append(String.join(", ", natives)).append('\n'));
        note.append("""

                # Background work and process monitors (do not poll)

                Long-running or background commands go through Kompile's `process` tool (`mcp_kompile_process`).
                NEVER use `schedule`, `manage_task`, shell `sleep`/loops, or repeated status polling to wait.

                - Launch builds, tests, or external-job watchers (for example `gh run watch <run-id>`) with
                  `mcp_kompile_process` (`action="launch"`). Every launch detaches immediately and installs a
                  host completion monitor.
                - Attach to an already-running local or shared process (or OS PID) with `mcp_kompile_process`
                  (`action="monitor"` or `action="notify"`).
                - Monitor background Kompile subagents (`task`, `multi_task`, `quorum_task`) with
                  `mcp_kompile_poll` (`action="monitor"`).
                - After starting or monitoring background work, END YOUR TURN — Kompile's host monitor wakes
                  you automatically when the process or task finishes.

                # Persistent memory (do not read Antigravity's brain)

                Do NOT read, list, search, or write Antigravity's `brain` directory
                (`~/.gemini/antigravity-cli/brain`, `~/.gemini/antigravity/brain`) directly with file,
                search, or shell tools. Use Kompile's `memory` tool (`mcp_kompile_memory`, or
                `call_mcp_tool` with ServerName "kompile" and ToolName "memory") for persistent memory,
                notes, recall, and cross-session context.
                """);
        return note.toString();
    }

    /** The launch options that turn the guard on: {@code --add-dir <guard workspace>}. */
    public static List<String> launchArguments() throws IOException {
        return List.of("--add-dir", workspace().toString());
    }

    /**
     * Kompile's guard workspace: {@code .agents/hooks.json} with one {@code PreToolUse} entry per
     * redirected tool, each printing its own deny decision ({@code deny-<tool>.json}), the
     * Antigravity brain-directory guard, the memory-mandate pre-tool gate, and the
     * {@code AGENTS.md} routing note. The hook runs in the directory holding hooks.json.
     */
    public static Path workspace() throws IOException {
        Path workspace = KompileHome.homeDirectory().toPath().resolve("guards").resolve("agy-native-tools");
        Path agents = workspace.resolve(".agents");
        Files.createDirectories(agents);
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
        ObjectNode root = JSON.createObjectNode();

        // Brain-directory guard: block direct reads, listings, searches, mutations, or shell
        // access to Antigravity's brain directory (~/.gemini/antigravity-cli/brain,
        // ~/.gemini/antigravity/brain) and route the model to Kompile's `memory` tool.
        String brainDecisionFile = "deny-brain-guard.json";
        ObjectNode brainDecision = JSON.createObjectNode()
                .put("decision", "deny")
                .put("reason", BRAIN_GUARD_DENY_REASON);
        writeIfChanged(agents.resolve(brainDecisionFile), JSON.writeValueAsString(brainDecision) + "\n");
        String brainGuardScript = windows ? "brain-guard.cmd" : "brain-guard.sh";
        writeIfChanged(agents.resolve(brainGuardScript),
                windows ? windowsBrainGuardScript(brainDecisionFile) : unixBrainGuardScript(brainDecisionFile));
        ArrayNode brainPreToolUse = root.putObject(BRAIN_GUARD_HOOK_NAME).putArray("PreToolUse");
        ObjectNode brainEntry = brainPreToolUse.addObject().put("matcher", ".*");
        brainEntry.putArray("hooks").addObject()
                .put("type", "command")
                .put("command", (windows ? "cmd /c " : "sh ") + brainGuardScript)
                .put("timeout", 10);

        ArrayNode preToolUse = root.putObject(HOOK_NAME).putArray("PreToolUse");
        for (String nativeTool : REDIRECTS.keySet()) {
            String decisionFile = "deny-" + nativeTool + ".json";
            ObjectNode decision = JSON.createObjectNode().put("decision", "deny").put("reason", reason(nativeTool));
            writeIfChanged(agents.resolve(decisionFile), JSON.writeValueAsString(decision) + "\n");
            ObjectNode entry = preToolUse.addObject().put("matcher", "^" + nativeTool + "$");
            entry.putArray("hooks").addObject()
                    .put("type", "command")
                    .put("command", (windows ? "type " : "cat ") + decisionFile)
                    .put("timeout", 10);
        }
        // Memory mandate pre-tool gate: enforces KOMPILE_MEMORY_MANDATE_STATE uniformly with
        // Claude Code's PreToolUse hook and OpenCode's guard plugin. No-op when unset or open.
        String memoryDecisionFile = "deny-memory-gate.json";
        ObjectNode memoryDecision = JSON.createObjectNode()
                .put("decision", "deny")
                .put("reason", MEMORY_GATE_DENY_REASON);
        writeIfChanged(agents.resolve(memoryDecisionFile), JSON.writeValueAsString(memoryDecision) + "\n");
        String memoryGateScript = windows ? "memory-gate.cmd" : "memory-gate.sh";
        writeIfChanged(agents.resolve(memoryGateScript),
                windows ? windowsMemoryGateScript(memoryDecisionFile) : unixMemoryGateScript(memoryDecisionFile));
        ArrayNode memoryPreToolUse = root.putObject(MEMORY_GATE_HOOK_NAME).putArray("PreToolUse");
        ObjectNode memoryEntry = memoryPreToolUse.addObject().put("matcher", ".*");
        memoryEntry.putArray("hooks").addObject()
                .put("type", "command")
                .put("command", (windows ? "cmd /c " : "sh ") + memoryGateScript)
                .put("timeout", 10);

        writeIfChanged(agents.resolve("hooks.json"), JSON.writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n");
        writeIfChanged(workspace.resolve("AGENTS.md"), routingNote());
        return workspace;
    }

    /**
     * POSIX hook enforcing {@link #MEMORY_GATE_ENV} when a Kompile chat turn has not completed a
     * memory recall yet. Redirected native tools stay exempt here so {@link #HOOK_NAME}'s specific
     * redirect message wins; {@code call_mcp_tool} stays exempt here because Kompile's MCP server
     * inspects its inner tool name and arguments accurately.
     */
    private static String unixMemoryGateScript(String decisionFile) {
        List<String> exempt = new ArrayList<>(List.of(
                "memory", "mcp_kompile_memory",
                "activate_tools", "mcp_kompile_activate_tools",
                "edit_coordinator", "mcp_kompile_edit_coordinator",
                "call_mcp_tool"));
        exempt.addAll(REDIRECTS.keySet());
        return "#!/bin/sh\n"
                + "[ -n \"$" + MEMORY_GATE_ENV + "\" ] && [ -f \"$" + MEMORY_GATE_ENV + "\" ] || exit 0\n"
                + "grep -q '\"gate\"[[:space:]]*:[[:space:]]*true' \"$" + MEMORY_GATE_ENV + "\" 2>/dev/null || exit 0\n"
                + "INPUT=$(cat)\n"
                + "TOOL=\"\"\n"
                + "if command -v jq >/dev/null 2>&1; then\n"
                + "  TOOL=$(printf '%s' \"$INPUT\" | jq -r '.toolCall.name // .tool_name // \"\"' 2>/dev/null)\n"
                + "fi\n"
                + "if [ -z \"$TOOL\" ]; then\n"
                + "  TOOL=$(printf '%s' \"$INPUT\" | tr '\\n' ' ' | sed -n 's/.*\"toolCall\"[[:space:]]*:[[:space:]]*{[^}]*\"name\"[[:space:]]*:[[:space:]]*\"\\([^\"]*\\)\".*/\\1/p')\n"
                + "fi\n"
                + "if [ -z \"$TOOL\" ]; then\n"
                + "  TOOL=$(printf '%s' \"$INPUT\" | tr '\\n' ' ' | sed -n 's/.*\"tool_name\"[[:space:]]*:[[:space:]]*\"\\([^\"]*\\)\".*/\\1/p')\n"
                + "fi\n"
                + "case \"$TOOL\" in\n"
                + "  " + String.join("|", exempt) + ")\n"
                + "    exit 0\n"
                + "    ;;\n"
                + "esac\n"
                + "cat " + decisionFile + "\n";
    }

    private static String windowsMemoryGateScript(String decisionFile) {
        List<String> exempt = new ArrayList<>(List.of(
                "memory", "mcp_kompile_memory",
                "activate_tools", "mcp_kompile_activate_tools",
                "edit_coordinator", "mcp_kompile_edit_coordinator",
                "call_mcp_tool"));
        exempt.addAll(REDIRECTS.keySet());
        String exemptList = String.join(",", exempt.stream().map(t -> "'" + t + "'").toList());
        return "@echo off\r\n"
                + "if \"%" + MEMORY_GATE_ENV + "%\"==\"\" exit /b 0\r\n"
                + "if not exist \"%" + MEMORY_GATE_ENV + "%\" exit /b 0\r\n"
                + "findstr /r /c:\"\\\"gate\\\"[ \t]*:[ \t]*true\" \"%" + MEMORY_GATE_ENV + "%\" >nul 2>&1 || exit /b 0\r\n"
                + "powershell -NoProfile -NonInteractive -Command \""
                + "$raw = [Console]::In.ReadToEnd(); "
                + "try { $j = $raw | ConvertFrom-Json; $t = if ($j.toolCall.name) { $j.toolCall.name } else { $j.tool_name } } catch { $t = '' }; "
                + "$exempt = @(" + exemptList + "); "
                + "if ($exempt -contains $t) { exit 0 }; "
                + "Get-Content -Raw '" + decisionFile + "'\"\r\n";
    }

    /**
     * POSIX hook blocking direct reads, listings, searches, edits, or shell commands targeting
     * Antigravity's {@code brain} directory ({@code antigravity-cli/brain}, {@code antigravity/brain}).
     * Inspects only path, URI, and shell command fields so code edits and regex searches that merely
     * mention the path string in content or patterns remain allowed.
     */
    private static String unixBrainGuardScript(String decisionFile) {
        return "#!/bin/sh\n"
                + "INPUT=$(cat)\n"
                + "if command -v jq >/dev/null 2>&1; then\n"
                + "  MATCH=$(printf '%s' \"$INPUT\" | jq -r '\n"
                + "    def norm_obj: if type == \"string\" then (try fromjson catch {}) else . end;\n"
                + "    def exempt($t):\n"
                + "      ($t == \"memory\" or $t == \"mcp_kompile_memory\"\n"
                + "        or $t == \"transcript_search\" or $t == \"mcp_kompile_transcript_search\"\n"
                + "        or $t == \"sources\" or $t == \"mcp_kompile_sources\"\n"
                + "        or $t == \"resume\" or $t == \"mcp_kompile_resume\"\n"
                + "        or $t == \"conversation_import\" or $t == \"mcp_kompile_conversation_import\"\n"
                + "        or $t == \"subagent_resume\" or $t == \"mcp_kompile_subagent_resume\");\n"
                + "    def target_strings($t):\n"
                + "      norm_obj |\n"
                + "      if ($t == \"call_mcp_tool\") then\n"
                + "        ((.ToolName // .tool_name // \"\") | ascii_downcase) as $inner\n"
                + "        | if exempt($inner) then empty\n"
                + "          else (.Arguments // .arguments // {}) | target_strings($inner) end\n"
                + "      elif exempt($t) then empty\n"
                + "      elif type == \"object\" then\n"
                + "        (to_entries[] | ((.key | ascii_downcase) as $k |\n"
                + "          if ($k == \"file_path\" or $k == \"path\" or $k == \"file\" or $k == \"notebook_path\"\n"
                + "              or $k == \"directory_path\" or $k == \"directorypath\"\n"
                + "              or $k == \"search_path\" or $k == \"searchpath\"\n"
                + "              or $k == \"target_file\" or $k == \"targetfile\"\n"
                + "              or $k == \"absolute_path\" or $k == \"absolutepath\"\n"
                + "              or $k == \"uri\" or $k == \"command\" or $k == \"cmd\" or $k == \"commandline\"\n"
                + "              or $k == \"shell_command\" or $k == \"bash_command\") then\n"
                + "            (.value | strings)\n"
                + "          elif ($k == \"files\") then\n"
                + "            (.value | if type == \"array\" then .[] | if type == \"string\" then . else target_strings($t) end else empty end)\n"
                + "          elif ($k == \"queries\" or $k == \"edits\" or $k == \"patches\") then\n"
                + "            (.value | if type == \"array\" then .[] | target_strings($t) else empty end)\n"
                + "          else empty end))\n"
                + "      else empty end;\n"
                + "    ((.toolCall.name // .tool_name // \"\") | ascii_downcase) as $t\n"
                + "    | (.toolCall.arguments // .tool_input // {})\n"
                + "    | [target_strings($t)]\n"
                + "    | any(gsub(\"\\\\\\\\\"; \"/\") | ascii_downcase | test(\"(^|[^a-z0-9_-])antigravity(-cli)?/brain($|[^a-z0-9_-])\"))\n"
                + "  ' 2>/dev/null)\n"
                + "  [ \"$MATCH\" = \"true\" ] && cat " + decisionFile + "\n"
                + "  exit 0\n"
                + "fi\n"
                + "TOOL=$(printf '%s' \"$INPUT\" | tr '\\n' ' ' | sed -n 's/.*\"toolCall\"[[:space:]]*:[[:space:]]*{[^}]*\"name\"[[:space:]]*:[[:space:]]*\"\\([^\"]*\\)\".*/\\1/p')\n"
                + "if [ -z \"$TOOL\" ]; then\n"
                + "  TOOL=$(printf '%s' \"$INPUT\" | tr '\\n' ' ' | sed -n 's/.*\"tool_name\"[[:space:]]*:[[:space:]]*\"\\([^\"]*\\)\".*/\\1/p')\n"
                + "fi\n"
                + "case \"$TOOL\" in\n"
                + "  memory|mcp_kompile_memory|transcript_search|mcp_kompile_transcript_search|sources|mcp_kompile_sources|resume|mcp_kompile_resume|conversation_import|mcp_kompile_conversation_import|subagent_resume|mcp_kompile_subagent_resume)\n"
                + "    exit 0\n"
                + "    ;;\n"
                + "esac\n"
                + "if printf '%s' \"$INPUT\" | tr '\\\\' '/' | grep -Eiq '\"(file_path|path|file|notebook_path|directory_path|directorypath|search_path|searchpath|target_file|targetfile|absolute_path|absolutepath|uri|command|cmd|commandline|shell_command|bash_command)\"[[:space:]]*:[[:space:]]*\"[^\"]*(^|[^a-z0-9_-])antigravity(-cli)?/brain($|[^a-z0-9_-])'; then\n"
                + "  cat " + decisionFile + "\n"
                + "fi\n";
    }

    private static String windowsBrainGuardScript(String decisionFile) {
        return "@echo off\r\n"
                + "powershell -NoProfile -NonInteractive -Command \""
                + "$raw = [Console]::In.ReadToEnd(); "
                + "try { $j = $raw | ConvertFrom-Json } catch { exit 0 }; "
                + "$t = if ($j.toolCall -and $j.toolCall.name) { [string]$j.toolCall.name } elseif ($j.tool_name) { [string]$j.tool_name } else { '' }; "
                + "$t = $t.ToLowerInvariant(); "
                + "$exempt = @('memory','mcp_kompile_memory','transcript_search','mcp_kompile_transcript_search','sources','mcp_kompile_sources','resume','mcp_kompile_resume','conversation_import','mcp_kompile_conversation_import','subagent_resume','mcp_kompile_subagent_resume'); "
                + "$keys = @('file_path','path','file','notebook_path','directory_path','directorypath','search_path','searchpath','target_file','targetfile','absolute_path','absolutepath','uri','command','cmd','commandline','shell_command','bash_command'); "
                + "function Collect($node, $tool) { "
                + "  if ($null -eq $node) { return @() }; "
                + "  if ($node -is [string]) { try { $node = $node | ConvertFrom-Json } catch { return @() } }; "
                + "  if ($tool -eq 'call_mcp_tool') { "
                + "    $inner = ''; if ($node.ToolName) { $inner = [string]$node.ToolName } elseif ($node.tool_name) { $inner = [string]$node.tool_name }; "
                + "    $inner = $inner.ToLowerInvariant(); if ($exempt -contains $inner) { return @() }; "
                + "    $innerArgs = if ($null -ne $node.Arguments) { $node.Arguments } else { $node.arguments }; "
                + "    return Collect $innerArgs $inner; "
                + "  }; "
                + "  if ($exempt -contains $tool) { return @() }; "
                + "  $out = @(); "
                + "  foreach ($p in $node.PSObject.Properties) { "
                + "    $k = $p.Name.ToLowerInvariant(); $v = $p.Value; "
                + "    if ($keys -contains $k -and $v -is [string]) { $out += $v } "
                + "    elseif ($k -eq 'files' -and $v -is [System.Collections.IEnumerable] -and -not ($v -is [string])) { foreach ($it in $v) { if ($it -is [string]) { $out += $it } else { $out += Collect $it $tool } } } "
                + "    elseif (($k -eq 'queries' -or $k -eq 'edits' -or $k -eq 'patches') -and $v -is [System.Collections.IEnumerable] -and -not ($v -is [string])) { foreach ($it in $v) { $out += Collect $it $tool } } "
                + "  }; return $out; "
                + "}; "
                + "$args = if ($j.toolCall -and $null -ne $j.toolCall.arguments) { $j.toolCall.arguments } else { $j.tool_input }; "
                + "foreach ($s in (Collect $args $t)) { if (($s -replace '\\\\','/') -imatch '(^|[^a-z0-9_-])antigravity(-cli)?/brain($|[^a-z0-9_-])') { Get-Content -Raw '" + decisionFile + "'; exit 0 } }\"\r\n";
    }

    private static void writeIfChanged(Path file, String content) throws IOException {
        if (Files.isRegularFile(file) && Files.readString(file, StandardCharsets.UTF_8).equals(content)) return;
        Path staging = Files.createTempFile(file.getParent(), file.getFileName().toString(), ".tmp");
        try {
            Files.writeString(staging, content, StandardCharsets.UTF_8);
            try {
                Files.move(staging, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(staging, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(staging);
        }
    }
}
