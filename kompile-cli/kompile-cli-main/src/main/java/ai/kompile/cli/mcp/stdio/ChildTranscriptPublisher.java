package ai.kompile.cli.mcp.stdio;

import ai.kompile.cli.main.chat.render.SubagentTranscript;
import ai.kompile.cli.main.chat.tools.BackgroundProcessManager;
import ai.kompile.cli.main.coordination.CoordinationStateManager;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Publishes a child's typed transcript beside its virtual process log so a chat in
 * another JVM renders it with the main transcript projection instead of the raw log.
 * The sidecar is referenced through {@code transcript_file}/{@code transcript_revision}
 * process metadata, which the parent's shared-process mirror carries over. Native
 * Kompile children and vendor CLI children publish through this one path.
 */
final class ChildTranscriptPublisher {
    private static final long DEBOUNCE_MILLIS = 250;

    private final BackgroundProcessManager processes;
    private final CoordinationStateManager coordinator;
    private final BackgroundProcessManager.ProcessEntry log;
    private final Supplier<SubagentTranscript> transcript;
    private final AtomicReference<Map<String, String>> reference = new AtomicReference<>(Map.of());
    private boolean queued;
    private boolean ended;
    private long revision;

    ChildTranscriptPublisher(BackgroundProcessManager processes, CoordinationStateManager coordinator,
                             BackgroundProcessManager.ProcessEntry log, Supplier<SubagentTranscript> transcript) {
        this.processes = processes;
        this.coordinator = coordinator;
        this.log = log;
        this.transcript = transcript;
    }

    /** The sidecar beside a virtual log: {@code proc-NNN.log.transcript.json}. */
    static Path snapshotFile(BackgroundProcessManager.ProcessEntry log) {
        return log.getOutputFile().resolveSibling(log.getOutputFile().getFileName() + ".transcript.json");
    }

    /** Coalesce live changes into one snapshot per debounce window while the child runs. */
    synchronized void changed() {
        if (log != null && !queued && !ended) {
            queued = true;
            CompletableFuture.delayedExecutor(DEBOUNCE_MILLIS, TimeUnit.MILLISECONDS)
                    .execute(this::publishPending);
        }
    }

    /** The child ended: write its final snapshot. Later changes never resurrect it. */
    synchronized void ended() {
        ended = true;
        publish();
    }

    /** The last published sidecar reference, or empty before the first snapshot. */
    Map<String, String> reference() {
        return reference.get();
    }

    private synchronized void publishPending() {
        queued = false;
        // The terminal path flushes the final snapshot. Never resurrect a finished child.
        if (!ended && log.isRunning()) {
            publish();
            if (coordinator != null) coordinator.updateProcessState(
                    log.getId(), "RUNNING", null, null, log.getMetadata());
        }
    }

    /** Caller holds this monitor. */
    private void publish() {
        SubagentTranscript current = transcript.get();
        if (log == null || current == null) return;
        Path file = snapshotFile(log);
        try {
            current.writeSnapshot(file);
            Map<String, String> snapshot = new LinkedHashMap<>(log.getMetadata());
            Map<String, String> published = Map.of("transcript_file", file.toAbsolutePath().toString(),
                    "transcript_revision", Long.toString(++revision));
            reference.set(published);
            snapshot.putAll(published);
            processes.updateVirtual(log.getId(), null, snapshot, false);
        } catch (IOException failure) {
            processes.appendVirtualOutput(log.getId(), "Child transcript snapshot unavailable: " + failure.getMessage());
        }
    }
}
