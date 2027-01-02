package io.cortexj.train.experiments;

import io.cortexj.experiments.local.LocalExperimentStore;
import io.cortexj.meta.ModelIdentity;
import io.cortexj.train.TrainingResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class LiveTrainingMetricsLifecycleTest {
    private final ModelIdentity model = ModelIdentity.of("scalar", "v1");
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private final PrintStream sink = new PrintStream(bytes, false, StandardCharsets.UTF_8);

    @Test
    void indexedStepsAreMonotonicAndCompletionDetaches(@TempDir Path root) throws Exception {
        var store = new LocalExperimentStore(root);
        var run = store.start("demo", 42L, "fixture", model, "cpu");
        try (run; var live = new LiveTrainingMetrics(run, "loss", 3, sink)) {
            live.onMetric("a", "loss.0", 7);
            live.onMetric("a", "loss.2", 5);
            live.onMetric("a", "loss.1", 6);
            live.onMetric("a", "accuracy.3", .5);
            live.onMetric("a", "loss.3", 4);
            live.onMetric("a", "loss.3", 4);
            live.onMetric("a", "loss.4", 3);
            live.onMetric("a", "loss.9223372036854775808", 2);
            live.onMetric("a", "final.loss", 3);
            assertThrows(IllegalArgumentException.class, () -> live.onMetric("b", "loss.5", 2));
            assertEquals(List.of("step 0  loss=7.0", "step 3  loss=4.0"), lines());
            var done = new TrainingResult("a", model, "artifact.bin", Map.of(), null);
            live.onComplete(done);
            live.onComplete(done);
            live.onMetric("a", "loss.5", 2);
        }
        assertEquals(List.of("step 0  loss=7.0", "step 3  loss=4.0", "step 4  loss=3.0"), lines());
        var saved = store.get(run.id());
        assertEquals("artifact.bin", saved.metrics().get("artifact"));
        assertEquals("6.0", saved.metrics().get("loss.1"));
        assertEquals("0.5", saved.metrics().get("accuracy.3"));
        assertFalse(saved.metrics().containsKey("loss.5"));
    }

    @Test
    void cancellationDropsPendingAndLateCallbacksBeforeReattachment(@TempDir Path root) throws Exception {
        var store = new LocalExperimentStore(root);
        var run = store.start("cancel", 42L, "fixture", model, "cpu");
        var live = new LiveTrainingMetrics(run, "loss", 5, sink);
        var started = new CountDownLatch(1);
        var executor = Executors.newSingleThreadExecutor();
        try {
            var task = executor.submit(() -> {
                try (live) {
                    live.onMetric("a", "loss.1", 9);
                    live.onMetric("a", "loss.2", 8);
                    started.countDown();
                    new CountDownLatch(1).await();
                }
                return null;
            });
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertTrue(task.cancel(true));
            // A task submitted to the same worker runs after try-with-resources has unwound.
            executor.submit(() -> live.onMetric("a", "loss.6", 4)).get(5, TimeUnit.SECONDS);
            run.abort();
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
            live.close();
            run.close();
        }
        assertTrue(store.list().isEmpty());
        try (var next = store.start("retry", 42L, "fixture", model, "cpu");
             var fresh = new LiveTrainingMetrics(next, "loss", 5, sink)) {
            live.onMetric("a", "loss.7", 3);
            fresh.onMetric("b", "loss.1", 5);
            fresh.onComplete(new TrainingResult("b", model, "artifact.bin", Map.of(), null));
        }
        assertEquals(List.of("step 1  loss=9.0", "step 1  loss=5.0"), lines());
        assertEquals(1, store.list().size());
    }

    @Test
    void rejectsInvalidDisplayOptions(@TempDir Path root) throws Exception {
        var store = new LocalExperimentStore(root);
        try (var run = store.start("invalid", 42L, "fixture", model, "cpu")) {
            assertThrows(IllegalArgumentException.class, () -> new LiveTrainingMetrics(run, "loss", 0, sink));
            assertThrows(IllegalArgumentException.class, () -> new LiveTrainingMetrics(run, "loss\n", 1, sink));
            run.abort();
        }
    }

    private List<String> lines() {
        return bytes.toString(StandardCharsets.UTF_8).lines().toList();
    }
}
