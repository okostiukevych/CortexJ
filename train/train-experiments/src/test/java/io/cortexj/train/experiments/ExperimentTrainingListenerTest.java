package io.cortexj.train.experiments;

import io.cortexj.experiments.Experiment;
import io.cortexj.experiments.ExperimentAutoCapture;
import io.cortexj.experiments.ExperimentRecord;
import io.cortexj.experiments.ExperimentStore;
import io.cortexj.experiments.local.LocalExperimentStore;
import io.cortexj.meta.ModelIdentity;
import io.cortexj.train.TrainingBackend;
import io.cortexj.train.TrainingJobs;
import io.cortexj.train.TrainingRequest;
import io.cortexj.train.TrainingResult;
import io.cortexj.train.TrainingStrategy;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ExperimentTrainingListenerTest {

    @Test
    void replayRejectsContradictoryTrainingInputs(@org.junit.jupiter.api.io.TempDir Path root) throws Exception {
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
    void failedSecondProjectionPreservesFirstMetric(@org.junit.jupiter.api.io.TempDir Path root) throws Exception {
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
            var bridge = new ExperimentTrainingListener(experiment);
            var listener = new io.cortexj.train.TrainingListener() {
                public void onMetric(String job, String name, double value) {
                    events.add(name);
                    bridge.onMetric(job, name, value);
                }

                public void onComplete(TrainingResult result) {
                    throw new AssertionError("A failed run cannot complete");
                }
            };
            var failure = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                    () -> new TrainingJobs(java.util.List.of(backend)).fit(plan, listener));
            assertEquals("second projection failed", failure.getMessage());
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
