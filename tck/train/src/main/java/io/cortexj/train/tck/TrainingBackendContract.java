package io.cortexj.train.tck;

import io.cortexj.train.Device;
import io.cortexj.train.TrainingBackend;
import io.cortexj.train.TrainingCheckpoint;
import io.cortexj.train.TrainingContracts;
import io.cortexj.train.TrainingData;
import io.cortexj.train.TrainingJobs;
import io.cortexj.train.TrainingPlan;
import io.cortexj.train.TrainingRequest;
import io.cortexj.train.TrainingResult;
import io.cortexj.train.TrainingStrategy;
import io.cortexj.train.standard.Loss;
import io.cortexj.train.standard.Standard;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reusable Technology Compatibility Kit (TCK) for {@link TrainingBackend}
 * implementations (#218).
 */
public abstract class TrainingBackendContract {

    protected abstract TrainingBackend backend();

    @Test
    void backendIdIsNonBlankAndStable() {
        String id = backend().id();
        assertNotNull(id);
        assertFalse(id.trim().isEmpty());
        assertEquals(id, backend().id());
    }

    @Test
    void evaluateReportsHonestSupportAndReason() {
        TrainingRequest req = TrainingRequest.builder()
                .model("test-model")
                .dataset("test-dataset")
                .strategy(TrainingStrategy.LORA)
                .build();
        TrainingBackend.Support support = backend().evaluate(req);
        assertNotNull(support);
        assertNotNull(support.level());
        assertFalse(support.reason().isEmpty(), "evaluate must provide a human-readable reason");
        assertTrue(support.estimatedMemoryBytes() >= 0, "memory estimate must be non-negative");
    }

    @Test
    void rejectsUnsupportedBeforeDispatch() {
        var request = request(1).device(Device.GPU).build();
        var jobs = new TrainingJobs(List.of(backend()));
        assertThrows(UnsupportedOperationException.class, () -> jobs.start(plan(request)));
        var strict = Standard.mixedPrecision(io.cortexj.train.MixedPrecisionPolicy.Precision.BF16, false);
        var invalid = new TrainingPlan(request(1).build(), Standard.adamW(0.05), Loss.meanSquaredError(),
                null, null, null, strict, Device.CPU);
        assertThrows(UnsupportedOperationException.class, () -> jobs.start(invalid));
    }

    protected final void verifyResume(Path dir) throws Exception {
        TrainingJobs jobs = new TrainingJobs(List.of(backend()));
        TrainingResult full = jobs.start(plan(request(10).parameter("outputDir", dir.resolve("full").toString()).build()));
        TrainingResult first = jobs.start(plan(request(5).parameter("outputDir", dir.resolve("first").toString()).build()));
        TrainingResult rest = jobs.start(plan(request(5).parameter("resumeFrom", first.artifactPath())
                .parameter("outputDir", dir.resolve("rest").toString()).build()));
        for (int step = 6; step <= 10; step++) {
            assertEquals(full.metrics().get("loss." + step), rest.metrics().get("loss." + step));
        }
        assertTrue(rest.metrics().get("final.loss") < first.metrics().get("loss.1"));
        assertEquals(-1L, java.nio.file.Files.mismatch(Path.of(full.artifactPath()), Path.of(rest.artifactPath())));
        assertEquals(10, TrainingCheckpoint.load(Path.of(rest.artifactPath())).step());
        TrainingContracts.requireManifest(rest.manifest().orElseThrow());
        var manifest = full.manifest().orElseThrow();
        var params = manifest.parameters();
        var replay = TrainingRequest.builder().parameter("adapterMode", params.get("adapterMode"))
                .model(manifest.model().id()).dataset(manifest.datasetFingerprint())
                .strategy(TrainingStrategy.valueOf(params.get("strategy")))
                .device(Device.valueOf(params.get("device"))).epochs(Integer.parseInt(params.get("epochs")))
                .learningRate(Double.parseDouble(params.get("learningRate")))
                .parameter("seed", manifest.seeds().get("training.0").toString())
                .parameter("revision", manifest.model().revision())
                .parameter("outputDir", dir.resolve("replay").toString())
                .data(request(1).build().data()).build();
        var replayOptimizer = Standard.adamW(replay.learningRate(),
                Double.parseDouble(params.get("beta1")), Double.parseDouble(params.get("beta2")),
                Double.parseDouble(params.get("epsilon")), Double.parseDouble(params.get("weightDecay")));
        assertEquals("mean-squared-error", params.get("loss"));
        assertEquals(full.metrics(), jobs.start(new TrainingPlan(replay, replayOptimizer,
                Loss.meanSquaredError(), null, null, null, null, Device.CPU)).metrics());
        var fallback = Standard.mixedPrecision(io.cortexj.train.MixedPrecisionPolicy.Precision.BF16, true);
        var second = request(1).parameter("outputDir", dir.resolve("mixed").toString()).build();
        var mixed = jobs.start(new TrainingPlan(second, Standard.adamW(0.05), Loss.meanSquaredError(),
                null, null, null, fallback, Device.CPU));
        assertEquals("F32", mixed.manifest().orElseThrow().parameters().get("precision"));
        assertEquals("BF16", mixed.manifest().orElseThrow().parameters().get("requestedPrecision"));
        var resume = second.toBuilder().parameter("resumeFrom", mixed.artifactPath()).build();
        assertThrows(IllegalArgumentException.class, () -> jobs.start(plan(resume)));
        var wrongRevision = resume.toBuilder().parameter("revision", "v2").build();
        assertThrows(IllegalArgumentException.class, () -> jobs.start(new TrainingPlan(wrongRevision,
                Standard.adamW(0.05), Loss.meanSquaredError(), null, null, null, fallback, Device.CPU)));
        var wrongData = resume.toBuilder().data(TrainingData.of(new double[]{1}, new double[]{7})).build();
        assertThrows(IllegalArgumentException.class, () -> jobs.start(new TrainingPlan(wrongData,
                Standard.adamW(0.05), Loss.meanSquaredError(), null, null, null, fallback, Device.CPU)));
        var continued = jobs.start(new TrainingPlan(resume, Standard.adamW(0.05), Loss.meanSquaredError(),
                null, null, null, fallback, Device.CPU));
        assertEquals(2, TrainingCheckpoint.load(Path.of(continued.artifactPath())).step());
    }

    private static TrainingRequest.Builder request(int epochs) {
        return TrainingRequest.builder().model("scalar").dataset("synthetic-v1").strategy(TrainingStrategy.LORA)
                .epochs(epochs).learningRate(0.05).parameter("adapterMode", "rank-one-v1").parameter("seed", "41").parameter("revision", "v1")
                .data(TrainingData.of(new double[]{-1, 0, 1}, new double[]{-2, 0, 2}));
    }

    private static TrainingPlan plan(TrainingRequest request) {
        return new TrainingPlan(request, Standard.adamW(request.learningRate()), Loss.meanSquaredError(),
                null, null, null, null, Device.AUTO);
    }
}
