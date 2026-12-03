# CLI remote transport

Java 17, Jackson databind, and JDK HTTP only. This is a transport library, not an
agent loop or a tool executor. Host policy (authentication, provider headers,
request timeout/guard, schema conversion, usage normalization, retries, history,
and diagnostics) stays outside this module. A thin parent CLI `request` command
may consume it; this library never executes tools returned by a provider.

## API

Package: `ai.kompile.cli.remote.transport`.

* `OpenAiChatRequestBody.base(mapper, model, messages)` creates model/messages/stream
  in the legacy order. Add host policy fields, then call
  `addStreamingOptions(mapper, request, wireTools)` with already-converted tools.
* `OpenAiChatStreamDecoder.decode(input, mapper, cancelled, listener, state)` owns
  the UTF-8 stream. `State`, `Listener`, and the `ToolCall` record are public nested
  types. Use a new state per attempt. Listener calls are synchronous and ordered;
  exceptions propagate. Text/refusal callbacks precede appending their text, just
  as the original renderer did. Refusal is included in `State.text`; reasoning is
  not. Usage objects are delivered inline (top-level `usage`, then `x_groq.usage`
  fallback), without provider normalization. `onFinish` delivers nonblank reasons
  before tool finalization. `onTerminalChunk` reviews every parsed chunk after
  terminal detection, including late refusal/usage frames; host diagnostics retain
  their original ordering without inventing finish-reason events. Raw error envelopes
  set `protocolError`, call `onError`,
  and stop decoding without inventing `terminalEventSeen`.
* `OpenAiChatExchange.send(client, request)` preserves synchronous JDK `send`.
  The overload taking a nested `Cancellation` uses `sendAsync` plus a blocking wait
  so cancellation can stop the request before headers, then closes the body to
  release blocked reads after headers. A handle belongs to one attempt. The caller
  owns deadline scheduling. Close the exchange (idempotent) or cancel/close the
  handle; cancellation racing body delivery closes the late body as well.

## Deliberately retained dialect

Only lines starting with `data: ` are consumed. `[DONE]` and nonblank finish
reasons mark a terminal event. Refusal/length outcomes drain trailing usage but
suppress tool finalization. Indexed, interleaved tool arguments are concatenated;
malformed arguments fall back to `{}`. The legacy fallback finalizes envelopes
without a `stop`/`tool_calls` finish reason when the stream otherwise terminates.
Callers must honor `cancelled` and `protocolError` before using returned envelopes;
they are transport data, never permission to execute a tool. Empty nonterminal EOF
throws `EOFException`; text-bearing nonterminal EOF sets `silentStreamDrop`.

New malformed-input safety bound: tool indices outside **0–1023** (or integral
values outside the Java `int` range) fail the attempt with a protocol-error event,
not a truncated successful batch or an unbounded sparse allocation. Valid indices
retain their original ordering and argument behavior.
Malformed JSON chunks are skipped; callback exceptions are not swallowed.

## Validation

The implementation packet was source-only; integration was independently validated
by the parent: 19 transport tests, 11 thin CLI tests and 216 existing-host
compatibility tests passed with no skips. The actual shaded request CLI and a
GraalVM21/Linux production image also passed 22 serialized loopback HTTP invocations
(one opt-in JUnit test), including blocked-header/body deadlines. These are wire
transport checks, not an agent loop, actual tool execution, vendor authentication,
TLS/trust-store or full native-host qualification. See
[the thin request CLI](../kompile-cli-remote/README.md) for recipes and limits.
