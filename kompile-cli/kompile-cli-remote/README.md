# Explicit remote request CLI

`kompile-remote request` is a **request-only** executable using the same HTTP/SSE
implementation as CLI-main's OpenAI-compatible route. It does **not** implement
`chat exec`, an agent loop, tool execution, session persistence, OAuth login,
failover orchestration, or an MCP server. It neither reads nor changes the full
CLI's global chat settings. No second agent loop was introduced.

## Build and run

From the repository root, using locally installed dependencies:

```text
/home/agibsonccc/dev-apps/mvn/bin/mvn -o -pl :kompile-cli-remote -am -Dnd4j.backend=nd4j-native -DskipTests package
java -jar kompile-cli/kompile-cli-remote/target/kompile-cli-remote-0.1.0-SNAPSHOT-exec.jar request --base-url https://your-endpoint.example/v1 --model your-exact-model --prompt "Hello" --json
```

The ND4J property is a repository build convention, **not a runtime dependency**.
The runtime closure consists only of `kompile-cli-remote-transport`, Jackson and
Picocli/JDK. Neither executable enters `MainCommand`, loads model components,
boots Spring, or bootstraps core JNI.

Only an explicitly configured `custom` Chat Completions endpoint is supported;
`/chat/completions` is appended to `--base-url`. Unsupported providers, including
local serving and vendor CLI routes, fail explicitly rather than being interpreted
as custom HTTP. Existing full-CLI provider routing remains unchanged.

Credentials are read from `OPENAI_API_KEY`, or the environment variable named by
`--api-key-env`. No key value is accepted as a command-line argument or persisted.
An absent/empty variable means no Authorization header. URL credentials, queries
and fragments are rejected. HTTPS is required except for `localhost`, `127.0.0.1`
and `::1`; other plaintext endpoints require explicit `--allow-insecure-http`.

Use either `--prompt` (optionally `--system`) or `--messages-file`, a prepared wire
messages JSON array. `--tools-file` accepts a prepared wire tools array. The caller
owns all history and tool-result correlation. Returned tool calls are **data only**;
JSON output always reports `toolsExecuted: false`. Tool arguments still require
validation by any future execution consumer; legacy malformed-argument decoding
can yield an empty object. The CLI does not acquire tool execution authority.

`--timeout-ms` bounds the network exchange, including waiting for headers and
blocked body reads. Cancellation closes the active future/body, not just a flag
checked after `readLine`. Nonterminal EOF, refusal, truncation, HTTP and protocol
errors are failures; the command does not silently retry a partially visible answer.
Exit codes: `0` completed request, `1` failed request, `2` invalid configuration,
`130` cancelled/deadline exceeded. JSON output is published once after cleanup.

## Qualification

- 19 shared transport tests and 11 CLI tests passed without skips.
- The actual shaded JAR and a GraalVM21/Linux image of production `RemoteCommand`
  passed 22 serialized loopback HTTP invocations (one opt-in JUnit test). These
  cover POST/auth/body, UTF-8 SSE, prepared messages/tools, wire tool envelopes,
  failure statuses, unsupported providers, and blocked-header/body deadlines.
- The image was built with a 2 GiB heap/two threads: 56 seconds, peak RSS 2.18 GiB.
- 216 existing-host compatibility tests passed, including usage, replay,
  authentication, error classification, tool schemas and failover.
- No model runtime, real credential endpoint, GPU, TLS/trust-store fixture, full
  native host, agent loop or actual tool runner is qualified by these tests.

An ordinary package generates `target/native-runtime-classpath.txt` at
`prepare-package`; this is required by the opt-in native test. After packaging:

```text
/home/agibsonccc/dev-apps/mvn/bin/mvn -o -pl :kompile-cli-remote -Dnd4j.backend=nd4j-native -Dtest=RemoteNativeImageTest -Dkompile.nativeImageExecutable=/path/to/graalvm/bin/native-image surefire:test
```

The qualified local binary is under `target/native-cli-smoke/kompile-remote`.
No distribution launcher, installed component or default CLI was replaced. The
next agent-exec step is an in-place extraction of the existing iteration driver,
retaining approvals, queued-input ownership, permissions, compaction, retry and
worker lifetimes before moving it into a host-free module.
