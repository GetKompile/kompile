package ai.kompile.cli.main.project;

import ai.kompile.app.subprocess.ManagedSubprocessLauncher.BackendPreference;
import ai.kompile.app.subprocess.SubprocessPlacement;
import ai.kompile.pipeline.serving.definition.UnifiedPipelineDefinition;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class PipelineRuntimeSupervisorTest {
    @AfterEach
    void reset() {
        PipelineRuntimeSupervisor.clearForTests();
        System.clearProperty(PipelineRuntimeSupervisor.IDLE_MILLIS_PROPERTY);
        System.clearProperty(PipelineRuntimeSupervisor.PLACEMENT_PROPERTY);
    }

    @Test
    void resolvesPlacementFromRuntimeRequirementsOrSystemProperty() {
        UnifiedPipelineDefinition gpuDef = UnifiedPipelineDefinition.builder()
                .pipelineId("p-gpu")
                .runtimeRequirements(UnifiedPipelineDefinition.RuntimeRequirements.builder()
                        .options(Map.of("pipelinePlacement", "gpu:1:8192"))
                        .build())
                .build();
        SubprocessPlacement gpu = PipelineRuntimeSupervisor.resolvePlacement(gpuDef);
        assertNotNull(gpu);
        assertEquals(BackendPreference.GPU, gpu.backend());
        assertEquals(1, gpu.deviceId());
        assertEquals(8192L, gpu.maxDeviceMemoryBytes());

        UnifiedPipelineDefinition typedDef = UnifiedPipelineDefinition.builder()
                .pipelineId("p-typed")
                .runtimeRequirements(UnifiedPipelineDefinition.RuntimeRequirements.builder()
                        .backend("gpu")
                        .device("2")
                        .build())
                .build();
        SubprocessPlacement typed = PipelineRuntimeSupervisor.resolvePlacement(typedDef);
        assertNotNull(typed);
        assertEquals(BackendPreference.GPU, typed.backend());
        assertEquals(2, typed.deviceId());

        System.setProperty(PipelineRuntimeSupervisor.PLACEMENT_PROPERTY, "cpu");
        SubprocessPlacement cpu = PipelineRuntimeSupervisor.resolvePlacement(definition("p-cpu"));
        assertNotNull(cpu);
        assertEquals(BackendPreference.CPU, cpu.backend());
    }

    @Test
    void compatibleCallsReuseOneRuntime() throws Exception {
        AtomicInteger starts = new AtomicInteger();
        FakeRuntime runtime = new FakeRuntime();
        PipelineRuntimeSupervisor.setStarterForTests(definition -> {
            starts.incrementAndGet();
            return runtime;
        });
        UnifiedPipelineDefinition definition = definition("same");

        try (PipelineRuntimeSupervisor.Lease first =
                     PipelineRuntimeSupervisor.acquire(definition, Duration.ofSeconds(1))) {
            assertEquals("one", first.execute(Map.of("text", "one"),
                    Duration.ofSeconds(1)).get("text"));
        }
        try (PipelineRuntimeSupervisor.Lease second =
                     PipelineRuntimeSupervisor.acquire(definition, Duration.ofSeconds(1))) {
            assertEquals("two", second.execute(Map.of("text", "two"),
                    Duration.ofSeconds(1)).get("text"));
            assertEquals(42L, second.pid());
        }

        assertEquals(1, starts.get());
        assertFalse(runtime.closed.get());
    }

    @Test
    void executionCancellationUsesTheManagedRuntimeSession() throws Exception {
        FakeRuntime runtime = new FakeRuntime();
        PipelineRuntimeSupervisor.setStarterForTests(definition -> runtime);

        try (PipelineRuntimeSupervisor.Lease lease = PipelineRuntimeSupervisor.acquire(
                definition("cancel"), Duration.ofSeconds(1))) {
            PipelineRuntimeSupervisor.RunningExecution execution =
                    lease.start(Map.of("text", "cancel me"));
            assertTrue(execution.cancel(Duration.ofSeconds(1)));
            assertTrue(runtime.cancelled.get());
            assertFalse(runtime.isAlive(), "a cancelled native runtime must be tainted");
        }
    }

    @Test
    void cancelledRuntimeIsNotReturnedToThePool() throws Exception {
        AtomicInteger starts = new AtomicInteger();
        AtomicReference<FakeRuntime> first = new AtomicReference<>();
        PipelineRuntimeSupervisor.setStarterForTests(definition -> {
            FakeRuntime runtime = new FakeRuntime();
            first.compareAndSet(null, runtime);
            starts.incrementAndGet();
            return runtime;
        });

        try (PipelineRuntimeSupervisor.Lease lease = PipelineRuntimeSupervisor.acquire(
                definition("evict"), Duration.ofSeconds(1))) {
            assertTrue(lease.start(Map.of("text", "cancel")).cancel(Duration.ofSeconds(1)));
        }
        try (PipelineRuntimeSupervisor.Lease ignored = PipelineRuntimeSupervisor.acquire(
                definition("evict"), Duration.ofSeconds(1))) {
            assertEquals(2, starts.get());
        }
        assertFalse(first.get().isAlive());
    }

    @Test
    void interruptedSynchronousWaitCancelsAndTaintsRuntime() throws Exception {
        CountDownLatch awaiting = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        FakeRuntime runtime = new FakeRuntime() {
            @Override
            public PipelineRuntimeSupervisor.RunningExecution start(Map<String, Object> input) {
                return new PipelineRuntimeSupervisor.RunningExecution() {
                    @Override
                    public Map<String, Object> await(Duration timeout) throws Exception {
                        awaiting.countDown();
                        new CountDownLatch(1).await();
                        return input;
                    }

                    @Override
                    public boolean cancel(Duration timeout) {
                        runtimeClosed();
                        cancelled.countDown();
                        return true;
                    }
                };
            }
        };
        PipelineRuntimeSupervisor.setStarterForTests(definition -> runtime);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try (PipelineRuntimeSupervisor.Lease lease = PipelineRuntimeSupervisor.acquire(
                    definition("interrupt"), Duration.ofSeconds(1))) {
                lease.execute(Map.of("text", "blocked"), Duration.ofMinutes(1));
            } catch (Throwable t) {
                failure.set(t);
            }
        });
        worker.start();
        assertTrue(awaiting.await(5, TimeUnit.SECONDS));
        worker.interrupt();
        worker.join(5_000L);

        assertFalse(worker.isAlive());
        assertTrue(cancelled.await(1, TimeUnit.SECONDS));
        assertTrue(failure.get() instanceof InterruptedException, String.valueOf(failure.get()));
        assertFalse(runtime.isAlive());
    }

    @Test
    void requestScopedProgressIsForwarded() throws Exception {
        PipelineRuntimeSupervisor.setStarterForTests(definition -> new FakeRuntime());
        AtomicReference<Map<String, Object>> progress = new AtomicReference<>();

        try (PipelineRuntimeSupervisor.Lease lease = PipelineRuntimeSupervisor.acquire(
                definition("progress"), Duration.ofSeconds(1))) {
            lease.execute(Map.of("text", "done"), Duration.ofSeconds(1),
                    message -> progress.set(message.payload()));
        }

        assertEquals(2, progress.get().get("currentPage"));
    }

    @Test
    void fallbackDiagnosticsRetainInitializerRootCause() {
        Map<String, Object> diagnostic = PipelineRuntimeSupervisor.diagnostic(
                new ExceptionInInitializerError(
                        new IllegalStateException("native backend failed")),
                "PIPELINE_TEST");

        assertEquals("PIPELINE_TEST", diagnostic.get("failureStage"));
        assertEquals("native backend failed", diagnostic.get("summary"));
        assertEquals(IllegalStateException.class.getName(), diagnostic.get("rootCauseClass"));
        assertFalse(((List<?>) diagnostic.get("exceptionChain")).isEmpty());
        assertFalse(((List<?>) diagnostic.get("stackTrace")).isEmpty());
    }

    @Test
    void definitionChangesInvalidateReuse() throws Exception {
        AtomicInteger starts = new AtomicInteger();
        PipelineRuntimeSupervisor.setStarterForTests(definition -> {
            starts.incrementAndGet();
            return new FakeRuntime();
        });

        try (var ignored = PipelineRuntimeSupervisor.acquire(
                definition("first"), Duration.ofSeconds(1))) { }
        try (var ignored = PipelineRuntimeSupervisor.acquire(
                definition("second"), Duration.ofSeconds(1))) { }

        assertEquals(2, starts.get());
    }

    private UnifiedPipelineDefinition definition(String description) {
        return UnifiedPipelineDefinition.builder()
                .pipelineId("reuse")
                .displayName("Reuse")
                .description(description)
                .kind(UnifiedPipelineDefinition.PipelineKind.GENERIC)
                .topology(UnifiedPipelineDefinition.ExecutionTopology.SEQUENCE)
                .pipelineSpec(Map.of(
                        "@class", "ai.kompile.pipelines.framework.runtime.pipeline.SequencePipeline",
                        "id", "reuse", "steps", List.of()))
                .build();
    }

    private static class FakeRuntime implements PipelineRuntimeSupervisor.ManagedRuntime {
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicBoolean cancelled = new AtomicBoolean();

        @Override
        public PipelineRuntimeSupervisor.RunningExecution start(Map<String, Object> input) {
            return new PipelineRuntimeSupervisor.RunningExecution() {
                @Override
                public Map<String, Object> await(Duration timeout) {
                    return input;
                }

                @Override
                public boolean cancel(Duration timeout) {
                    cancelled.set(true);
                    closed.set(true);
                    return true;
                }
            };
        }

        @Override
        public PipelineRuntimeSupervisor.RunningExecution start(
                Map<String, Object> input,
                java.util.function.Consumer<ai.kompile.pipeline.serving.protocol.PipelineRuntimeProtocol.Message> progress) {
            if (progress != null) {
                progress.accept(ai.kompile.pipeline.serving.protocol.PipelineRuntimeProtocol.message(
                        ai.kompile.pipeline.serving.protocol.PipelineRuntimeProtocol.PROGRESS,
                        "progress", "reuse", Map.of("currentPage", 2, "totalPages", 3)));
            }
            return start(input);
        }

        void runtimeClosed() {
            closed.set(true);
        }

        @Override
        public boolean isAlive() {
            return !closed.get();
        }

        @Override
        public long pid() {
            return 42L;
        }

        @Override
        public void close() {
            closed.set(true);
        }
    }
}
