# CLI transcript storage

## Edit-history retrieval (CLI chat and stdio/socket MCP)

`diff_index` is transcript-derived history, not Git history or a filesystem undo log.
It covers untracked files when edits were recorded; an invocation alone is not proof
that the filesystem change completed. Confirmed error results are excluded where
extractors can correlate them. Deleted/unavailable provider transcripts cannot be recovered.

- `action=search` and `action=session`: zero-based `offset`, `limit` 1–100.
  This is a **page size**, not a total-history cap. Follow `metadata.next_offset` while
  `has_more=true`, keeping filters/sort unchanged. `action=get,id=...` or
  `include_content=true` returns full old/new/patch text.
- `session_id` filters a parent session or worker `transcriptId`. Claude durable
  `<session>/subagents/*.jsonl` and legacy outputs under
  `<java.io.tmpdir>/claude-<uid>/<encoded-project>/<session>/tasks/*.output` are scanned.
  Results retain worker provenance; duplicate Claude tool IDs/copies are not counted twice.
  There is no global `/tmp` scan or hardcoded user/session path.
- Claude, Codex and Kompile structured journals preserve invocation timestamps/IDs.
  Legacy extractors without call times fall back to session modification time, **not**
  reindex time; exact within-session chronology is unavailable for those sources.
- Reindexing re-reads growing sessions and deduplicates individual edits, including
  `edit_batch`, `edit_patch`, and pathless multi-file patches. Matching legacy entries
  are upgraded in place, retaining IDs. Distinct repeated invocations remain distinct.
- Local refresh is background/throttled (30 seconds after each scan); `action=refresh`
  explicitly requests another scan. Check `action=stats` until its `indexing` field is false before paging.
  Search warns during indexing. Remote refresh uses `POST /api/diff-index/reindex`.
- `scope=project` remains the default; cross-project lookup requires `scope=global`.
  Time filters accept explicit ISO offsets, e.g. `2026-10-25T16:30:00+09:00`.
  Offset pages are not snapshots: finish refreshing first and use fixed time bounds
  when investigating an active session to reduce page movement.

Example: `diff_index(action="search", file_path="JitGraphBackendCommon.cu",
 since="2026-10-25T16:30:00+09:00", until="2026-10-25T18:30:00+09:00",
 sort_dir="asc", limit=100, offset=0)`, then continue with the returned `next_offset`.
No session-specific Python script or Git tracking is needed.

Related tools have independent query pagination:

- `transcript_search(action="search")`: zero-based **match** `offset`, page size
  `max_results`, `metadata.nextOffset`. This preserves regex/literal/invert and
  `files_with_matches`. `read` keeps **one-based line** offsets; `fulltext` keeps
  zero-based hit offsets.
- `tool_call_catalog(action="search"|"list")`: zero-based row `offset`, `limit` 1–500,
  `metadata.has_more` / `next_offset`. Grouped lists have a per-group cap; filter a
  group and omit `group_by` to page its rows. Groups use the actual requested
  dimension and retain all filters.

Large result handles are separate: `fetch_result` retrieves an already-computed
payload, not rows excluded by a query's page. The catalog's provider
`action=index,reindex=true` remains an explicit re-import, not incremental per-call
synchronization; live native tool journals remain its authoritative recorded source.

## Boundaries

Durable history, model context, disposable search indexes and large tool-result
payloads have different lifecycles. Compaction still preserves ConversationLedger
events. Opening a ledger now migrates schema-1 context state to an incremental
journal while preserving the original files. This does not rewrite provider
history, deploy the CLI, or automatically prune existing data.

The shared SQLite JDBC dependency is 3.51.3.0, including the concurrent WAL-reset
fix. The conversation search projection uses DELETE journaling, operation-scoped
connections, a five-second busy timeout and transactional ingestion checkpoints.

## Session-wide retention

`kompile-agent chat-import cleanup` now **archives**, rather than immediately
deleting, expired sessions. Default caps remain 90 days, 2 GiB of owned hot payloads,
and 1,000 sessions per source namespace. Unprefixed IDs belong to the Kompile group;
`source__id` IDs form separate groups. Age is the latest owned-artifact mtime.

Owned artifacts include the readable transcript, context/native-session sidecars,
attachments, metrics/activity, the session directory (result-cache and tool-results),
and session-specific tool-call/details files. Orphan context/result sessions are
also discovered when the readable transcript is absent.

Safety:

- Live registry PIDs, existing TranscriptLogScope writer leases and `<id>.pinned`
  protect sessions. Unassociated MCP calls use a process-specific `mcp-stdio-<pid>`
  owner with an `owner.pid` marker.
- Retention holds the existing stable writer-lock inode and root retention lease.
  Durable publishers share the root lease; archive/purge/restore hold it exclusively.
  No operation deletes/replaces that lock inode.
- Native symlinks inside owned directories move as links; provider-owned targets
  are never traversed, counted or deleted.
- Payloads move to `.trash/<id>/<archive-id>/files/`. A manifest records state;
  subsequent cleanup completes interrupted archives. The listing is moved first
  so a crash does not advertise a partially moved session; ordinary I/O failures
  roll back moved payloads while the writer lease is still held.
- `.retired/<id>` hides retired records from derived transcript/catalog search.
  Restore removes the marker and refuses to overwrite new session data. An
  interrupted restore can be continued with the same restore operation.
- Dry runs create no archives, locks or tombstones. They report hot bytes, planned
  archive bytes and protection. **Archive moves reclaim zero filesystem bytes.**
  Packing an archive reclaims space while keeping restore possible: a complete
  archive is tarred+gzipped into `files.tar.gz` beside the manifest (SHA-256 and
  original byte count recorded), and the unpacked `files/` tree is removed.
  Restore unpacks first. An interrupted pack is completed or rolled back by the
  next cleanup, like an interrupted archive. Only an explicit purge after the
  grace period reclaims packed bytes. This is not a filesystem-block or
  secure-erasure guarantee.

```text
kompile-agent chat-import cleanup --dry-run
kompile-agent chat-import cleanup --pin <session-id>
kompile-agent chat-import cleanup --unpin <session-id>
kompile-agent chat-import cleanup --restore <session-id>
kompile-agent chat-import cleanup --purge-trash --grace-days 7 --dry-run
kompile-agent chat-import cleanup --purge-trash --grace-days 7
```

Pin/unpin/restore/purge are local-only and mutually exclusive. Purge requires at
least a one-day grace period and skips incomplete/restoring/pinned archives.
Failures are reported instead of being presented as successful cleanup.

The `/gc` command and `gc` tool drive the same retention code from chat
(`chats`, `trash`, `pin`, `unpin`, `restore` map one-to-one onto the operations
above), with dry run as the default and `apply`/`--yes` required for any
destructive action. `search-index` drops retired sessions' rows via a projection
rebuild; `memory` delegates to the memory compactor's plan/apply with its own
backup. Models, components, native libs, the code index, distribution jars,
backups and the DSP plan cache are report-only and never deleted by gc.

Global catalog/usage compaction is a separate explicit operation (below). Legacy
truncated-output files, diagnostic logs, backups and provider originals retain
their separate lifecycles and are **not** included in reclaimed-byte claims. Archive is not a privacy purge
of every copy. Legacy API deleted-count fields alias retired-session counts; new
fields report retirement, archive bytes, protection and failures explicitly.

## Search

`transcript_search` preserves its existing regex/literal `search` behavior:

```json
{"action":"fulltext","query":"\"writer lock\" OR retention","session_id":"abc","limit":20,"offset":0}
{"action":"read","session_id":"abc","offset":501,"limit":200}
{"action":"rebuild_index"}
```

Fulltext is explicit FTS5 syntax, not regex or arbitrary substring matching. It
supports agent, project, session-prefix and session-start date filters, BM25,
bounded snippets and continuation metadata. `.search-index.db` is a disposable
projection; rebuilding it does not modify transcripts. Physical lines are split
into overlapping chunks, so boundary matches may repeat and phrases spanning
physical lines are not matched as one phrase. Reads preserve long lines and return
line continuation; large pages still go through the normal tool-output guard.

Catalog search, statistics and facets use SQLite rather than building the entire
combined JSONL catalog in Java. Per-session/combined streams remain independent.
Grouped queries apply per-group limits in SQL before materializing calls. Append
checkpoints and unterminated imported JSON records are transactional. Growing
in-place rewrites outside the append-boundary fingerprint require `rebuild_index`.

## Durable results

Large-result handles remain `d1.<owner-session>.<full UUID>`. Metadata and a line
index publish under `conversations/<owner-session>/result-cache/<UUID>/`.
Format-2 payloads live in the same session's `result-cache/.blobs/<SHA-256>/`,
with independently encoded 64 KiB blocks: gzip only when smaller, otherwise raw.
Identical full outputs reuse a verified blob while each invocation keeps distinct
metadata. Format-1 raw outputs remain readable. Lookup requires no global scan.
Each read caches at most one decoded block plus the small UTF-16 regex window;
block size/decompression limits and SHA-256 checks reject malformed payloads.
Compression byte counts exclude the block/line indexes, so tiny outputs may have
more bookkeeping than the original text. Failed publications may leave safe
unreferenced blobs; these are retained until whole-session purge, not eagerly GC'd.
There are no shared cross-session references or global blob garbage collector. Handles survive restart/compaction until archival/purge; restoration makes
archived handles usable again. Errors distinguish retirement from legacy TTL.

Fetch tools preserve offset/limit, regex and partial-long-line continuation
(`character_offset`). Pages are bounded and disk backed, including regex access
to enormous lines. Durable payloads retain no Java cache entries. Compatibility
caches have an 8 MiB accounted cap and lazy idle expiry, without per-cache threads.
Publication failure issues no handle and visibly returns the original output.
Pathological regex backtracking can still be expensive. Atomic directory rename
and fsync need separate non-POSIX qualification; no native-image deployment is
claimed here.

## Incremental context journal

`ConversationLedger` now writes `<id>.context/journal.jsonl` rather than rewriting
all prior events on each append/checkpoint. A checksum-bearing schema-2 envelope
orders conversation events, compaction checkpoints and native-session associations.
Commits force the new record before acknowledgment; stale ledger instances fail
instead of overwriting another writer. In-memory snapshots/API semantics remain.

Migration writes an immutable seed and ready record, then a forced `committed`
marker. Schema-1 context/native-session originals and attachment files remain
untouched; legacy attachments are readable and new ones use `.context/attachments`.
A missing committed journal never falls back to the obsolete preserved snapshot.
Startup replays history. Only an unterminated final fragment is treated as an
uncommitted tail; complete corruption, invalid sequences/checksums and unsupported
schemas fail closed. I/O failures roll back the tentative append under the writer
lease. Startup still reads full history; this is not a bounded-memory ledger rewrite.
The whole `.context` directory is owned by session archival/restore/purge.

Do not resume a migrated session with an older CLI: preserved JSON is a migration
source/backup, not a continuously refreshed projection for backward writers.
Mixed-vintage writers must restart on the same new build before using this format.

## Explicit global-journal compaction

```text
kompile-agent chat-import cleanup --compact-journals --dry-run
kompile-agent chat-import cleanup --compact-journals
```

A successful purge of the archive currently named by `.retired/<id>` produces a
`.purged/<id>` receipt. Compaction removes records for these IDs only; archived but
restorable sessions remain in both combined catalog and usage journals. Pins or
reappearing context/transcript/payload data prevent journal removal. Legacy purges
without receipts are not inferred or automatically converted.

All three catalog writers (CLI, app service and React hook) use the same stable
per-file lease; usage writes/repair/pruning share their original lease through a
common JVM/OS coordinator. Root retention lease serializes maintenance with
archive/restore. App backfill skips purged IDs, and writes do not resurrect their
catalog records. Purged session IDs are not reusable; start a fresh session.
Before running compaction, restart **all** catalog-writing CLI/app processes on
this build, or stop the older writers. Older binaries do not honor the new shared
catalog lease; concurrent maintenance with those writers is not supported.

Compaction streams records (maximum 8 MiB each), preserves unparseable/anonymous
records and unterminated tails byte-for-byte, forces a temporary replacement, then
atomically replaces each file. It never truncates a live journal in place. Files
are committed independently: interrupted maintenance can be repeated, and one
file may already be compacted if a later file fails. No age-based usage revision
folding or conflict-diagnostic deletion is performed. Dry-run sizes are advisory
snapshots when no existing writer lease can be acquired without mutation.
No forensic secure-erasure or removal from backups/providers is claimed.

## First-phase validation receipt (2026-10-11)

- CLI-common full suite: 308 tests, 305 passed, 3 live-agent assumptions skipped
  (Aider, Continue and Cline absent); no failures/errors. Includes 12 retention tests.
- CLI-main focused storage/search plus ledger replay/native-resume/writer-scope
  regressions: 135 passed, no failures/errors/skips.
- Cleanup CLI: 5 passed, no failures/errors/skips.
- Chat-history REST controller compiled against the freshly installed common API.
  Compiler emitted JNA manifest classpath warnings; no native image was built.
- Root/common/agent CLI artifacts were installed in the local Maven repository
  before downstream validation. No runtime was redeployed and no real data pruned.

Build/test invocations used `/home/agibsonccc/dev-apps/mvn/bin/mvn`, offline scoped
reactor selection, `-Dnd4j.backend=nd4j-native`, `-Dasciidoctor.skip=true` and
`-Dexec.skip=true`. SQLite alone was fetched explicitly before offline builds;
no remote DL4J snapshot refresh was performed. Incremental ledger persistence,
session-local result compression/deduplication and explicit purge-only journal
compaction were implemented in the follow-up phase documented above. This does
not retroactively compress all existing result payloads or provide cross-session
deduplication.

## Follow-up validation receipt (2026-10-11)

- CLI-common: 317 tests, 314 passed, 3 absent-agent live assumptions skipped.
- CLI-main focused storage, migration, compression, catalog compaction and
  provider/attachment replay: 159 passed, no failures/errors/skips.
- Cleanup CLI: 6 passed, no failures/errors/skips.
- App MCP, React hook and ingest/backfill modules compiled successfully. Their
  build emitted existing manifest classpath/deprecation warnings; no native build.
- `proc-017` final serialized run installed CLI-common before downstream tests.
  Earlier attachment-replay fixture failure was corrected to delete the new
  `.context/attachments` blob, keeping the missing-image assertion unchanged.
- Ledger worker accepted after source audit and parent shared-lease/retention
  integration fixes. Compression worker stopped at supervision without an accepted
  implementation; compression was implemented and validated directly.
- No runtime redeploy, real-session migration/pruning/compaction, Git operation,
  remote DL4J refresh, or performance benchmark was performed. Automatic migration
  occurs when the new runtime opens a ledger, not as a bulk operation in this task.

