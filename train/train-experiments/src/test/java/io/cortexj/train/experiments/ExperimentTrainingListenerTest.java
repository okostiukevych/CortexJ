package io.cortexj.train.experiments;

import io.cortexj.experiments.Experiment;
import io.cortexj.experiments.ExperimentAutoCapture;
import io.cortexj.experiments.ExperimentRecord;
import io.cortexj.experiments.ExperimentStore;
import io.cortexj.experiments.local.LocalExperimentStore;
import io.cortexj.meta.ModelIdentity;
import io.cortexj.train.TrainingBackend;
import io.cortexj.train.TrainingContracts;
import io.cortexj.train.TrainingJobs;
import io.cortexj.train.TrainingRequest;
import io.cortexj.train.TrainingResult;
import io.cortexj.train.TrainingStrategy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ExperimentTrainingListenerTest {

    @Test
    void replayBindsTheActualTrainingModel(@TempDir Path root) throws Exception {
        var expected = ModelIdentity.of("org/model-A", "r123");
        for (var trained : List.of(expected, ModelIdentity.of("org/model-B", "r123"),
                ModelIdentity.of(expected.id(), null))) {
            var request = TrainingRequest.builder().model(trained.id()).dataset("fp")
                    .strategy(TrainingStrategy.LORA).parameter("optimizer", "sgd").parameter("loss", "mse");
            if (trained.revision() != null) request.parameter("revision", trained.revision());
            var result = new TrainingResult("job", trained, "out", Map.of(),
                    new TrainingResult.ProvenanceHolder("fp", List.of(42L, 7L), "cpu", "cpu",
                            Map.of("out", "a".repeat(64)))).withManifest(request.build());
            if (trained.revision() != null) TrainingContracts.requireManifest(result.manifest().orElseThrow());
            var run = new LocalExperimentStore(root).start("trial", 42L, "fp", expected, "cpu");
            try (run) {
                // A caller's stale values cannot supply missing evidence for the completed job.
                run.parameter("training.model", expected.id());
                run.parameter("training.revision", expected.revision());
                new ExperimentTrainingListener(run).onComplete(result);
            }
            var saved = new LocalExperimentStore(root).get(run.id());
            assertEquals(trained.id(), saved.parameters().get("training.model"));
            if (expected.equals(trained)) {
                var replay = ExperimentAutoCapture.rerunDescriptorOf(saved);
                assertEquals(expected, replay.model());
                assertEquals("7", replay.parameters().get("seed.training.1"));
            } else {
                assertThrows(IllegalArgumentException.class, () -> ExperimentAutoCapture.rerunDescriptorOf(saved));
            }
        }
    }

    @Test
    void completionWithoutManifestRemainsObservationOnly(@TempDir Path root) throws Exception {
        var model = ModelIdentity.of("org/model", "r123");
        var run = new LocalExperimentStore(root).start("trial", 42L, "fp", model, "cpu");
        try (run) {
            new ExperimentTrainingListener(run).onComplete(new TrainingResult("job", model, "out", Map.of(), null));
        }
        var saved = new LocalExperimentStore(root).get(run.id());
        assertEquals("out", saved.metrics().get("artifact"));
        assertThrows(IllegalArgumentException.class, () -> ExperimentAutoCapture.rerunDescriptorOf(saved));
    }

    @Test
    void replayRejectsContradictoryTrainingInputs(@TempDir Path root) throws Exception {
        var store = new LocalExperimentStore(root);
        var model = ModelIdentity.of("org/model", "abc123");
        for (String field : List.of("match", "dataset", "revision", "backend", "seed")) {
            String dataset = field.equals("dataset") ? "dataset-B" : "dataset-A";
            String revision = field.equals("revision") ? "other" : model.revision();
            String backend = field.equals("backend") ? "gpu" : "cpu";
            long seed = field.equals("seed") ? 43L : 42L;
            var run = store.start("trial", 42L, "dataset-A", model, "cpu");
            try (run) {
                var request = TrainingRequest.builder().model(model.id()).dataset(dataset)
                        .strategy(TrainingStrategy.LORA).parameter("revision", revision).build();
                var result = new TrainingResult("job", ModelIdentity.of(model.id(), revision), "out", Map.of(),
                        new TrainingResult.ProvenanceHolder(dataset, List.of(seed), backend, "cpu", Map.of()))
                        .withManifest(request);
                new ExperimentTrainingListener(run).onComplete(result);
            }
            var record = new LocalExperimentStore(root).get(run.id());
            assertEquals(dataset, record.parameters().get("training.dataset"));
            if (field.equals("match")) {
                assertEquals(dataset, ExperimentAutoCapture.rerunDescriptorOf(record).datasetFingerprint());
            } else {
                assertThrows(IllegalArgumentException.class,
                        () -> ExperimentAutoCapture.rerunDescriptorOf(record), field);
            }
        }
    }

    @Test
    void failedSecondProjectionPreservesFirstMetric(@TempDir Path root) throws Exception {
        var events = new java.util.ArrayList<String>();
        var backend = new io.cortexj.train.AdapterTraining.Provider() {
            private int projections;

            public String id() { return "cpu"; }
            public boolean adapterAvailable() { return true; }
            public Support evaluate(TrainingRequest request) { throw new AssertionError(); }
            public TrainingResult train(TrainingRequest request, Support support) { throw new AssertionError(); }
            public float[] project(float[] inputs, float weight) {
                if (++projections == 2) {
                    assertEquals(java.util.List.of("loss.1"), events);
                    throw new IllegalStateException("second projection failed");
                }
                return new float[]{weight};
            }
        };
        var request = TrainingRequest.builder().model("scalar").dataset("fixture").epochs(3)
                .strategy(TrainingStrategy.LORA).parameter("revision", "v1")
                .data(io.cortexj.train.TrainingData.of(new double[]{1}, new double[]{2})).build();
        var plan = new io.cortexj.train.TrainingPlan(request, io.cortexj.train.standard.Standard.adamW(.05),
                io.cortexj.train.standard.Loss.meanSquaredError(), null, null, null, null, null);
        var store = new LocalExperimentStore(root);
        String id;
        try (var experiment = store.start("stream", 42L, "fixture", ModelIdentity.of("scalar", "v1"), "cpu")) {
            id = experiment.id();
            var bytes = new java.io.ByteArrayOutputStream();
            var bridge = new LiveTrainingMetrics(experiment, "loss", 1,
                    new java.io.PrintStream(bytes, false, java.nio.charset.StandardCharsets.UTF_8));
            var listener = new io.cortexj.train.TrainingListener() {
                public void onMetric(String job, String name, double value) {
                    events.add(name);
                    bridge.onMetric(job, name, value);
                }

                public void onComplete(TrainingResult result) {
                    throw new AssertionError("A failed run cannot complete");
                }
            };
            try (bridge) {
                var failure = assertThrows(IllegalStateException.class,
                        () -> new TrainingJobs(java.util.List.of(backend)).fit(plan, listener));
                assertEquals("second projection failed", failure.getMessage());
            }
            bridge.onMetric("late", "loss.2", 0);
            assertEquals("step 1  loss=1.0", bytes.toString(java.nio.charset.StandardCharsets.UTF_8).strip());
        }
        assertEquals(Map.of("loss.1", "1.0"), store.get(id).metrics());
    }

    @Test
    void metricsStreamIntoTheExperiment() throws Exception {
        Path root = Files.createTempDirectory("train-experiments");
        try {
            ExperimentStore store = new LocalExperimentStore(root);
            TrainingBackend backend = new TrainingBackend() {
                @Override
                public String id() {
                    return "synthetic";
                }

                @Override
                public Support evaluate(TrainingRequest request) {
                    return new Support(Level.FULL, "test", 0);
                }

                @Override
                public TrainingResult train(TrainingRequest request, Support support) {
                    return new TrainingResult("job-9",
                            ModelIdentity.of("m", "r"), "/tmp/a.safetensors",
                            Map.of("final.loss", 0.5),
                            new TrainingResult.ProvenanceHolder("d", java.util.List.of(1L), "synthetic",
                                    "cpu", Map.of()));
                }
            };
            TrainingJobs jobs = new TrainingJobs(Arrays.asList(backend));
            TrainingRequest request = TrainingRequest.builder()
                    .model("m").dataset("d").strategy(TrainingStrategy.LORA).build();
            ExperimentRecord record;
            String id;
            try (Experiment experiment = store.start("stream-test", 1L, "d",
                    ModelIdentity.of("m", "r"), "synthetic")) {
                jobs.start(request, new ExperimentTrainingListener(experiment));
                id = experiment.id();
            }
            // metrics are persisted on close; the reread carries them
            record = store.get(id);
            assertEquals("0.5", record.metrics().get("final.loss"));
            assertEquals("2", record.parameters().get("training.schema"));
            assertEquals("r", record.parameters().get("training.revision"));
            assertEquals("F32", record.parameters().get("precision"));
            assertEquals("1", record.parameters().get("seed.training.0"));
            assertEquals("/tmp/a.safetensors", record.metrics().get("artifact"));
        } finally {
            deleteRecursively(root);
        }
    }

    private static void deleteRecursively(Path path) throws Exception {
        if (Files.isDirectory(path)) {
            try (var stream = Files.list(path)) {
                for (Path child : stream.toList()) {
                    deleteRecursively(child);
                }
            }
        }
        Files.deleteIfExists(path);
    }
}
