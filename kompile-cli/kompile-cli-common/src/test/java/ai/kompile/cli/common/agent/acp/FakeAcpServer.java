/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.common.agent.acp;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * A scripted {@code agy acp} for tests of every lane that drives agy over ACP. Its frames are
 * the ones the live agy 1.5.15 server sends: initialize, session/new, session/update
 * tool_call / tool_call_update / agent_thought_chunk / agent_message_chunk / usage_update, an
 * agent-to-client session/request_permission with a string id, the per-turn usage result,
 * cancel settling as stopReason cancelled, session/resume across processes.
 * <p>
 * Environment: {@code FAKE_ACP_LOG} (required) receives {@code ARGS}, {@code METHOD},
 * {@code ANSWER}, {@code PROMPTLEN}, {@code PROMPTBODY} (prompts under 4000 chars),
 * {@code SESSIONNEW} and {@code AUTHENTICATE} lines; {@code FAKE_ACP_AUTH_FAIL} makes session/new
 * answer -32000; {@code FAKE_ACP_AUTH_STALE} does so until an {@code authenticate} selects
 * oauth-personal/oauth-business (agy's remembered method is another one);
 * {@code FAKE_ACP_AUTHENTICATE_FAIL} fails {@code authenticate}; {@code FAKE_ACP_NO_APPEND}
 * withholds the systemPrompt.append capability;
 * {@code FAKE_ACP_MCP_HTTP} advertises remote MCP over HTTP. Like an agy whose Kompile MCP
 * server came up, it creates the {@code KOMPILE_MCP_TOOLS_READY_FILE} marker when given one
 * (after {@code FAKE_ACP_TOOLS_READY_DELAY} seconds when set, logging {@code TOOLSREADY}),
 * and never with {@code FAKE_ACP_TOOLS_NEVER_READY}. The model
 * catalog is gemini-3.8-flash, claude-sonnet-4-6 and gemini-3.8-flash-high.
 * A prompt containing {@code SLOW} waits for session/cancel; one containing {@code DIE} exits.
 * Every other prompt answers "Hello world" after a read_file tool call and a permission request.
 */
public final class FakeAcpServer {

    public static final String SCRIPT = """
            #!/usr/bin/env bash
            log="$FAKE_ACP_LOG"
            echo "ARGS $*" >> "$log"
            if [[ -n $KOMPILE_MCP_TOOLS_READY_FILE && -z $FAKE_ACP_TOOLS_NEVER_READY ]]; then
              ( sleep "${FAKE_ACP_TOOLS_READY_DELAY:-0}"; : > "$KOMPILE_MCP_TOOLS_READY_FILE"; echo "TOOLSREADY" >> "$log" ) > /dev/null 2>&1 &
            fi
            pending=""
            sessions=0
            stale="$FAKE_ACP_AUTH_STALE"
            up() { echo '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"'"$1"'","update":'"$2"'}}'; }
            while IFS= read -r line; do
              id=""; method=""; sid=""
              [[ $line =~ \\"id\\":([0-9]+) ]] && id="${BASH_REMATCH[1]}"
              [[ $line =~ \\"method\\":\\"([^\\"]+)\\" ]] && method="${BASH_REMATCH[1]}"
              [[ $line =~ \\"sessionId\\":\\"([^\\"]+)\\" ]] && sid="${BASH_REMATCH[1]}"
              if [[ -z $method ]]; then echo "ANSWER $line" >> "$log"; continue; fi
              echo "METHOD $method" >> "$log"
              case "$method" in
                initialize)
                  http=false; [[ -n $FAKE_ACP_MCP_HTTP ]] && http=true
                  append=true; [[ -n $FAKE_ACP_NO_APPEND ]] && append=false
                  echo '{"jsonrpc":"2.0","id":'"$id"',"result":{"protocolVersion":1,"agentInfo":{"name":"Fake ACP"},"agentCapabilities":{"mcpCapabilities":{"http":'"$http"',"sse":false},"promptCapabilities":{"image":true,"audio":false,"embeddedContext":true},"_meta":{"antigravity":{"systemPrompt":{"append":'"$append"'}}}},"authMethods":[{"id":"oauth-personal"},{"id":"oauth-business"},{"id":"gemini-api-key"},{"id":"agent-platform"}]}}' ;;
                authenticate)
                  echo "AUTHENTICATE $line" >> "$log"
                  if [[ -n $FAKE_ACP_AUTHENTICATE_FAIL ]]; then
                    echo '{"jsonrpc":"2.0","id":'"$id"',"error":{"code":-32000,"message":"Authentication failed"}}'
                  else
                    [[ $line == *oauth-personal* || $line == *oauth-business* ]] && stale=""
                    echo '{"jsonrpc":"2.0","id":'"$id"',"result":{}}'
                  fi ;;
                session/new)
                  echo "SESSIONNEW $line" >> "$log"
                  if [[ -n $FAKE_ACP_AUTH_FAIL || -n $stale ]]; then
                    echo '{"jsonrpc":"2.0","id":'"$id"',"error":{"code":-32000,"message":"Authentication required"}}'
                  else
                    sessions=$((sessions+1))
                    echo '{"jsonrpc":"2.0","id":'"$id"',"result":{"sessionId":"S'"$sessions"'","configOptions":[{"id":"model","currentValue":"gemini-3.8-flash","options":[{"value":"gemini-3.8-flash"},{"value":"claude-sonnet-4-6"}]}],"models":{"availableModels":[{"modelId":"gemini-3.8-flash-high"}],"currentModelId":"gemini-3.8-flash-high"}}}'
                  fi ;;
                session/resume)
                  if [[ -n $stale ]]; then
                    echo '{"jsonrpc":"2.0","id":'"$id"',"error":{"code":-32000,"message":"Authentication required"}}'
                  else
                    echo '{"jsonrpc":"2.0","id":'"$id"',"result":{"sessionId":"'"$sid"'"}}'
                  fi ;;
                session/set_config_option)
                  echo '{"jsonrpc":"2.0","id":'"$id"',"result":{"configOptions":[]}}' ;;
                session/cancel)
                  if [[ -n $pending ]]; then
                    echo '{"jsonrpc":"2.0","id":'"$pending"',"result":{"stopReason":"cancelled","usage":{}}}'
                    pending=""
                  fi ;;
                session/prompt)
                  echo "PROMPTLEN ${#line}" >> "$log"
                  if (( ${#line} < 4000 )); then echo "PROMPTBODY $line" >> "$log"; fi
                  if [[ $line == *DIE* ]]; then exit 3; fi
                  if [[ $line == *SLOW* ]]; then pending="$id"; continue; fi
                  if [[ $line == *NOTFOUND404* ]]; then
                    up "$sid" '{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"\\n\\u26a0 NOT_FOUND (code 404): Requested entity was not found.\\n"}}'
                    echo '{"jsonrpc":"2.0","id":'"$id"',"result":{"stopReason":"end_turn","usage":{"inputTokens":4,"outputTokens":0}}}'
                    continue
                  fi
                  if [[ $line == *MODELKEY_POISON* ]]; then
                    up "$sid" '{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"\\n\\u26a0 failed to construct executor: unknown model key MODEL_PLACEHOLDER_M532: model not found\\nError ID: abc123-42\\n"}}'
                    echo '{"jsonrpc":"2.0","id":'"$id"',"result":{"stopReason":"end_turn","usage":{"inputTokens":2,"outputTokens":0}}}'
                    continue
                  fi
                  if [[ $line == *MODELKEY_RPC_ERR* ]]; then
                    echo '{"jsonrpc":"2.0","id":'"$id"',"error":{"code":-32001,"message":"failed to construct executor: unknown model key MODEL_PLACEHOLDER_M532: model not found"}}'
                    continue
                  fi
                  if [[ $line == *QUOTED_WARNING* ]]; then
                    up "$sid" '{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"You saw:\\n- \\u26a0 NOT_FOUND (code 404): Requested entity was not found.\\nIt recovers on continue."}}'
                    echo '{"jsonrpc":"2.0","id":'"$id"',"result":{"stopReason":"end_turn","usage":{"inputTokens":5,"outputTokens":8}}}'
                    continue
                  fi
                  if [[ $line == *STREAMING_TOOL_OUTPUT* ]]; then
                    up "$sid" '{"sessionUpdate":"tool_call","toolCallId":"tc-stream","title":"tool","status":"pending"}'
                    up "$sid" '{"sessionUpdate":"tool_call_update","toolCallId":"tc-stream","name":"mcp_kompile_bash","rawInput":"{\\"command\\":\\"make\\"}","status":"in_progress","rawOutput":"step 1\\n"}'
                    up "$sid" '{"sessionUpdate":"tool_call_update","toolCallId":"tc-stream","status":"in_progress","rawOutput":"step 1\\nstep 2\\n"}'
                    up "$sid" '{"sessionUpdate":"tool_call_update","toolCallId":"tc-stream","status":"completed","rawOutput":"step 1\\nstep 2\\ndone\\n"}'
                    up "$sid" '{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"stream-ok"}}'
                    echo '{"jsonrpc":"2.0","id":'"$id"',"result":{"stopReason":"end_turn","usage":{"inputTokens":6,"outputTokens":4}}}'
                    continue
                  fi
                  if [[ $line == *LATE_TOOL_UPDATE* ]]; then
                    up "$sid" '{"sessionUpdate":"tool_call","toolCallId":"tc-late","title":"tool","status":"pending"}'
                    up "$sid" '{"sessionUpdate":"tool_call_update","toolCallId":"tc-late","name":"call_mcp_tool","rawInput":"{\\"ServerName\\":\\"kompile\\",\\"ToolName\\":\\"process\\",\\"Arguments\\":{\\"action\\":\\"monitor\\",\\"process_id\\":\\"proc-1\\"}}","status":"in_progress"}'
                    up "$sid" '{"sessionUpdate":"tool_call_update","toolCallId":"tc-late","status":"completed","rawOutput":"monitoring proc-1"}'
                    up "$sid" '{"sessionUpdate":"tool_call","toolCallId":"tc-denied","name":"schedule","rawInput":{"DurationSeconds":300},"status":"in_progress"}'
                    up "$sid" '{"sessionUpdate":"tool_call_update","toolCallId":"tc-denied","status":"denied","error":{"message":"BLOCKED: schedule disabled"}}'
                    up "$sid" '{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"done"}}'
                    echo '{"jsonrpc":"2.0","id":'"$id"',"result":{"stopReason":"end_turn","usage":{"inputTokens":6,"outputTokens":4}}}'
                    continue
                  fi
                  up "$sid" '{"sessionUpdate":"tool_call","toolCallId":"t1","name":"read_file","rawInput":{"Path":"a.txt"},"status":"in_progress","kind":"read"}'
                  echo '{"jsonrpc":"2.0","id":"p1","method":"session/request_permission","params":{"sessionId":"'"$sid"'","toolCall":{"toolCallId":"t1"},"options":[{"optionId":"allow","name":"Allow","kind":"allow_once"},{"optionId":"deny","name":"Deny","kind":"reject_once"}]}}'
                  IFS= read -r answer; echo "ANSWER $answer" >> "$log"
                  up "$sid" '{"sessionUpdate":"tool_call_update","toolCallId":"t1","status":"completed","content":[{"type":"content","content":{"type":"text","text":"file body"}}]}'
                  up "$sid" '{"sessionUpdate":"agent_thought_chunk","content":{"type":"text","text":"pondering"}}'
                  up "$sid" '{"sessionUpdate":"usage_update","used":10,"size":100}'
                  up "other-session" '{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"NOT MINE"}}'
                  up "$sid" '{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Hello "}}'
                  up "$sid" '{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"world"}}'
                  echo '{"jsonrpc":"2.0","id":'"$id"',"result":{"stopReason":"end_turn","usage":{"inputTokens":10,"outputTokens":5,"cachedReadTokens":3,"cachedWriteTokens":1,"thoughtTokens":2,"totalTokens":19}}}' ;;
                *)
                  if [[ -n $id ]]; then echo '{"jsonrpc":"2.0","id":'"$id"',"error":{"code":-32601,"message":"no method"}}'; fi ;;
              esac
            done
            """;

    private FakeAcpServer() {}

    /** Write the server as an executable {@code fake-agy} in {@code directory}. */
    public static Path write(Path directory) throws IOException {
        Path fake = directory.resolve("fake-agy");
        Files.writeString(fake, SCRIPT);
        if (!fake.toFile().setExecutable(true)) throw new IOException("could not make " + fake + " executable");
        return fake;
    }

    /** The log's lines, or none before the server first ran. */
    public static List<String> logLines(Path log) throws IOException {
        return Files.exists(log) ? Files.readAllLines(log) : List.of();
    }

    /** How many log lines start with {@code prefix}. */
    public static long count(Path log, String prefix) throws IOException {
        return logLines(log).stream().filter(line -> line.startsWith(prefix)).count();
    }
}
