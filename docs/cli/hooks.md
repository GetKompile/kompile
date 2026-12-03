# CLI chat tool hooks

Kompile supports synchronous, Claude Code-style **command hooks** for:

- `PreToolUse`: before a tool executes; can deny execution.
- `PostToolUse`: after a successful tool result.
- `PostToolUseFailure`: after an error result or thrown tool exception.

Hooks run at the Kompile execution boundary in local chat, `/tool`, MCP stdio,
and the daemon's socket MCP transport. They do not intercept a vendor CLI's own
native tools (for example Claude's native `Bash`); configure that CLI's hooks
separately. Existing Claude Code visibility hooks are unchanged.

## Management

Type `/hooks` to list effective hooks, IDs, scopes and configuration paths, plus
management help. Changes take effect on the next tool call; adding or editing a
hook does **not** execute its command.

```text
/hooks add {"event":"PreToolUse","matcher":"^(write|edit)$","command":"./scripts/check-edit.sh","timeout":30}
/hooks edit <id> {"command":"./scripts/new-check.sh","timeout":45}
/hooks disable <id>
/hooks enable <id>
/hooks get <id>
/hooks delete <id>
/hooks global list
/hooks global add {"event":"PostToolUseFailure","matcher":"^bash$","command":"/trusted/path/report-failure.sh"}
/hooks help
```

Prefix operations with `project` or `global`; mutations and `get` default to
`project`. Bare `list` includes both scopes. Management-generated IDs are stable.
`edit` is a partial update: omitted fields stay unchanged. Changing `command`
replaces that entry's handlers with a single command; changing only `timeout`
updates all its command handlers. You can also edit the JSON files directly.

### MCP tool for agents

The `hooks` tool is in the `workflow` tool group:

```json
{
  "action": "add",
  "scope": "project",
  "event": "PreToolUse",
  "matcher": "^(write|edit)$",
  "command": "./scripts/check-edit.sh",
  "timeout": 30,
  "confirmed": true
}
```

Actions: `list`, `get`, `add`, `edit` (alias `update`), `delete`, `enable`, `disable`. `id` is
required except for `list`/`add`. Mutations require `confirmed: true` **after
explicit user authorization**, plus the `hooks` permission. Delegated children
may inspect hooks but cannot modify them. The human `/hooks` command supplies
confirmation for the explicitly requested operation.

## Configuration

- Global: `~/.kompile/hooks.json`
- Project: `<working-directory>/.kompile/hooks.json`

Both scopes run, global first; project entries do not override global entries.
Matching handlers run sequentially in file order. Any before-hook denial stops
execution, so a later `allow` cannot override it. Configuration is snapshotted
once per invocation. Updates use atomic replacement and cooperative cross-process
file locks. Handwritten entries without IDs receive deterministic derived IDs;
management persists a stable ID when editing them.

```json
{
  "hooks": {
    "PreToolUse": [
      {
        "id": "check-project-edits",
        "matcher": "^(write|edit)$",
        "enabled": true,
        "hooks": [
          {"type": "command", "command": "./scripts/check-edit.sh", "timeout": 30}
        ]
      }
    ],
    "PostToolUse": [],
    "PostToolUseFailure": []
  }
}
```

Matchers are case-sensitive regular expressions against **Kompile tool IDs**,
not arguments or Claude's `Bash(...)` permission expressions. Empty/omitted
matchers and `*` match every tool. Use `^read$` for exact matching or
`^(write|edit|edit_patch)$` for several tools. Provider namespace prefixes are
not added to these IDs. Bundle gateway calls are observed as `mcp_tool_call`;
inspect `tool_input` to distinguish the remote operation. Nested calls in the
same host invocation do not double-fire hooks.

## Handler protocol

Commands execute in the working directory using `bash -c` on Unix or
`cmd.exe /c` on Windows. Input is one JSON object on stdin; tool arguments are
never interpolated into the command string:

```json
{
  "hook_event_name": "PreToolUse",
  "session_id": "...",
  "cwd": "/project",
  "tool_name": "write",
  "tool_input": {"file_path": "example.txt", "content": "..."}
}
```

`PostToolUse` adds `tool_response` (`title`, `output`, `metadata`).
`PostToolUseFailure` adds `error` and `is_interrupt`.
Environment: `KOMPILE_PROJECT_DIR`, `CLAUDE_PROJECT_DIR`, `KOMPILE_SESSION_ID`.
Nested hosts inherit `KOMPILE_HOOK_RUNNING=1` to avoid recursive hook execution.
Daemon connections carry this marker per client; it never disables hooks for other clients.

- Exit `0`: proceed. Plain stdout is feedback; stdout beginning with `{` or `[` is
  parsed as protocol JSON. Put diagnostic messages on stderr.
- Exit `2`: block a before-hook and return its stderr reason.
- Other nonzero exits, invalid configuration/protocol, launch errors and timeouts
  **also fail closed before execution**. This intentionally differs from Claude
  Code's non-blocking treatment of some hook errors.
- Structured denial:

  ```json
  {"hookSpecificOutput":{"hookEventName":"PreToolUse","permissionDecision":"deny","permissionDecisionReason":"Approval required"}}
  ```

- `allow` only proceeds to existing tool permission checks; it never grants extra
  authority. `ask` holds the call with an error for explicit user handling; it does
  not synthesize a vendor permission dialog. `continue:false` also stops a before-hook.
  `additionalContext` and `systemMessage` are returned as feedback.
- Post-hook failures/denials are reported alongside the actual tool result; they
  cannot undo a completed operation or turn success into a tool failure.

Timeout defaults to 60 seconds; integer range 1–600 seconds. Each stdout/stderr
stream is limited to 64 KiB; excess output is a hook error. Stdin and both streams
are handled concurrently. Timeout/cancellation terminates the hook and its observed
child processes. Background/asynchronous handlers are unsupported.

## Safety and limitations

**Hooks execute shell commands with your account's privileges. Only configure
trusted commands, and review project hook files before authorizing them.** The
`hooks` permission defaults to `ASK` in local chat and can be managed using normal
permission controls. MCP hosts use their existing permission policy; management
still requires explicit confirmation.

Existing judge, gateway, workflow and product checks remain in force. Calls rejected
before reaching execution do not fire hooks. Restricted product personas have no
generic shell-hook authority. Workflow participants need edit capability for shell hooks,
even when the triggering tool is read-only. `updatedInput` rewrites are deliberately unsupported:
changing arguments after host supervision would bypass review of those arguments.
HTTP, prompt/agent hooks, async handlers and non-tool lifecycle events are not included.

The management tool itself is exempt from hooks, so a failing hook can be disabled
or deleted. If a JSON file is malformed, repair that file in your editor using the
paths above. Never put credentials in hook feedback: it is included in tool results
and may reach the model and transcript.

Protocol inspiration: [Claude Code hooks reference](https://code.claude.com/docs/en/hooks).
