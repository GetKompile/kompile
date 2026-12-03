# Live agent loop guard

Standard CLI Chat and direct task subagents have an always-on loop guard. It is
separate from the optional performance/quality judge and works without an LLM judge.

The guard tracks a bounded recent history of tool name, canonical arguments,
success/error status and result hash. It detects repeated cycles of up to eight
steps, including a single repeated call and alternating A/B calls. Three repeats
produce a warning; five stop the turn. Changed arguments or results break the
cycle. Child fingerprints use actual supervision-rewritten arguments, and their
returned results document those rewrites. There is no total step-count or
elapsed-time limit.

For harness-managed tools, warnings reach the model on the next request. If the
agent keeps repeating, remaining calls in its batch are skipped with matching
results in the transcript. Chat records an explicit `Loop guard stopped the turn`
notice. A direct child reports a failure rather than claiming completion; its
retained history remains balanced for subsequent guidance.

Provider-owned tool loops (such as native Claude Code/OpenCode) are observed
through their tool-completion callbacks, even when all their work happens inside
one streaming request. At the stop threshold, the harness uses the provider's
existing cooperative cancellation check. This does not set the user's cancellation
signal or abort the parent of a child. Native-provider warnings are displayed;
they need not be injected into that provider's private conversation.

Cancellation checks installed by a caller are preserved while the guard adds its
own stop condition, and restored after success, failure or cancellation. Partial
cancelled replies are preserved in canonical history and are not scored as
completed turns. Native tool display callbacks cannot interrupt actual execution.
Direct
child tools run behind an interruptible owner boundary: cancelling a stuck child
releases its caller even if the tool swallows interruption. Already-admitted
product mutations still retain their original completion-ownership rules.

Identical text-only replies, including empty replies to repeated harness
corrections, are guarded too. Repeated commentary while tool results change is
not treated as a loop. Genuine new user input resets the detection scope.

Repeated status/output polling has a longer runway: warning at twelve cycles,
stop at twenty. A process status header's increasing elapsed time does not count
as progress; changing log contents still do. Undelivered warnings are discarded
when the agent makes real progress. Prefer completion monitors and held waits
over tight polling.

When a configured completion reviewer is unavailable, crashes, times out (for
example `judge call exceeded 15000ms`) or returns an invalid verdict, the child's
finished answer is kept and returned with an
`[Accepted without child completion review: <reason>]` notice, so it is never
mistaken for a reviewed answer. These infrastructure failures are not sent back as
correction prompts: another child answer cannot repair a reviewer outage. A
reviewer that was required but whose policy never loaded still fails the child, as
does cancellation during review. Genuine verdicts still bind: a stop verdict fails
the child, and review corrections retain their existing retry budget.

## Boundaries

This is pattern-based protection, not proof that every possible infinite loop
will be detected. It requires observable results and matching recent patterns;
unique/continually changing outputs and cycles longer than eight steps may not
match. A silent long-running tool is not automatically labelled an infinite loop:
existing transport/tool deadlines and explicit cancellation handle that case.
Cancelling an uncooperative Java extension releases the owner but cannot forcibly
stop arbitrary Java code; cooperative tools receive the abort signal. Raw terminal
passthrough, external standalone agents and remote
server-internal loops without tool lifecycle callbacks are outside its scope.
