package io.cortexj.examples.northstar;

import io.cortexj.data.Fingerprint;
import io.cortexj.data.Frame;
import io.cortexj.data.csv.CsvFrame;
import io.cortexj.experiments.local.LocalExperimentStore;
import io.cortexj.meta.ModelIdentity;
import io.cortexj.provenance.ProvenanceManifest;
import io.cortexj.train.AdapterTraining;
import io.cortexj.train.Device;
import io.cortexj.train.TrainingContracts;
import io.cortexj.train.TrainingData;
import io.cortexj.train.TrainingJobs;
import io.cortexj.train.TrainingPlan;
import io.cortexj.train.TrainingRequest;
import io.cortexj.train.TrainingResult;
import io.cortexj.train.TrainingStrategy;
import io.cortexj.train.experiments.ExperimentTrainingListener;
import io.cortexj.train.peft.LoRASafetensors;
import io.cortexj.train.standard.Loss;
import io.cortexj.train.standard.Standard;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Portable training leg. The Runtime test runs the resulting scalar projection on ONNX. */
public final class NorthStarDemo {
    private NorthStarDemo() {
    }

    public static void main(String[] args) throws Exception {
        Path work = Files.createTempDirectory("cortexj-north-star");
        try {
            var manifest = run(work, true);
            System.out.println("NORTH-STAR-OK " + manifest.checksums());
        } finally {
            deleteRecursively(work);
        }
    }

    static ProvenanceManifest run(Path work, boolean interrupt) throws Exception {
        Files.createDirectories(work);
        Path csv = work.resolve("reviews.csv");
        try (var in = NorthStarDemo.class.getResourceAsStream("/northstar/reviews.csv")) {
            Files.copy(java.util.Objects.requireNonNull(in), csv);
        }
        Frame frame = CsvFrame.read(csv);
        String fingerprint = Fingerprint.ofFrame(frame);
        double[] stars = frame.rows().stream().mapToDouble(row -> Double.parseDouble(row.get(1))).toArray();
        double[] input = new double[stars.length];
        java.util.Arrays.fill(input, 1.0);
        var request = TrainingRequest.builder().model("mean-rating").dataset(fingerprint)
                .strategy(TrainingStrategy.LORA).data(TrainingData.of(input, stars))
                .parameter("revision", "unit-projection-v1").parameter("seed", "42")
                .parameter("adapterMode", "rank-one-v1").learningRate(0.05)
                .epochs(interrupt ? 5 : 10).parameter("outputDir", work.resolve("final").toString()).build();
        var jobs = new TrainingJobs(List.of(new Projection()));
        if (interrupt) {
            var first = jobs.start(plan(request.toBuilder()
                    .parameter("outputDir", work.resolve("first").toString()).build()));
            request = request.toBuilder().parameter("resumeFrom", first.artifactPath()).build();
        }
        var store = new LocalExperimentStore(work.resolve("experiments"));
        try (var experiment = store.start("mean-rating", 42L, fingerprint,
                ModelIdentity.of(request.model(), request.parameters().get("revision")), "reference-cpu")) {
            var trained = jobs.fit(plan(request), new ExperimentTrainingListener(experiment));
            var manifest = LoRASafetensors.exportRankOne(trained, work);
            TrainingContracts.verifyArtifacts(manifest, work);
            var lock = new StringBuilder().append("model=").append(manifest.model().id())
                    .append("\nrevision=").append(manifest.model().revision())
                    .append("\ndataset=").append(fingerprint).append("\n");
            for (var entry : manifest.checksums().entrySet()) {
                lock.append(entry.getKey()).append('=').append(entry.getValue()).append('\n');
                experiment.artifact(work.resolve(entry.getKey()));
            }
            experiment.artifact(Files.writeString(work.resolve("model.lockfile"), lock));
            return manifest;
        }
    }

    private static TrainingPlan plan(TrainingRequest request) {
        return new TrainingPlan(request, Standard.adamW(request.learningRate()), Loss.meanSquaredError(),
                null, null, null, null, Device.CPU);
    }

    private static final class Projection implements AdapterTraining.Provider {
        public String id() { return "reference-cpu"; }
        public boolean adapterAvailable() { return true; }
        public float[] project(float[] inputs, float weight) {
            for (int i = 0; i < inputs.length; i++) {
                inputs[i] *= weight;
            }
            return inputs;
        }
        public Support evaluate(TrainingRequest request) {
            return new Support(Level.PARTIAL, "Use the scalar adapter plan", 0);
        }
        public TrainingResult train(TrainingRequest request, Support support) {
            throw new UnsupportedOperationException("Use the scalar adapter plan");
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
