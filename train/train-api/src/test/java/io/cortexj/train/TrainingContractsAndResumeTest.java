package io.cortexj.train;

import io.cortexj.train.standard.CrossEntropy;
import io.cortexj.train.standard.Standard;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers Train-2..Train-6 contracts: checkpoint->resume determinism (#219),
 * memory planner (#220), mixed-precision negotiation (#221), full provenance
 * capture (#222), and fail-fast unsupported combinations (#223).
 */
class TrainingContractsAndResumeTest {

    @Test
    void decoderReplayValidatesValuesAndLineage(@TempDir Path temp) throws Exception {
        Path artifact = Files.write(temp.resolve("adapter.safetensors"), new byte[]{1, 2, 3});
        String hash = "sha256:" + TrainingContracts.sha256(artifact);
        Map<String, String> inputs = new java.util.HashMap<>();
        inputs.putAll(Map.of("strategy", "LORA", "device", "CPU", "learningRate", "0.001",
                "precision", "F32", "requestedPrecision", "F32", "epochs", "2", "optimizer", "adamw",
                "loss", "masked-causal-cross-entropy", "checkpointFormat", "decoder.v2"));
        inputs.putAll(Map.of("modelDigest", hash, "dataDigest", hash, "seqLen", "16", "batchSize", "2",
                "accumulation", "2", "evalSplit", "0.25", "warmupSteps", "0", "rank", "4", "alpha", "8",
                "targets", "q_proj,v_proj"));
        inputs.putAll(Map.of("startStep", "4", "startEpoch", "2", "beta1", "0.9", "beta2", "0.999",
                "epsilon", "1e-8", "weightDecay", "0.01"));
        var valid = decoderManifest(inputs, hash, hash);
        TrainingContracts.verifyArtifacts(valid, temp);
        for (String mutation : List.of("modelDigest=bogus", "dataDigest=sha256:0", "seqLen=0", "seqLen=1",
                "batchSize=-1", "accumulation=0", "evalSplit=NaN", "evalSplit=1", "warmupSteps=-1",
                "rank=0", "alpha=-1", "targets=q_proj,q_proj", "targets=v_proj,", "beta1=1",
                "beta2=NaN", "epsilon=Infinity", "weightDecay=-0.01", "startStep=-1", "startEpoch=-1",
                "startStep=5", "startStep=0", "startEpoch=0", "checkpointFormat=unknown")) {
            String[] pair = mutation.split("=", 2);
            var changed = new java.util.HashMap<>(inputs);
            changed.put(pair[0], pair[1]);
            var manifest = decoderManifest(changed, hash, hash);
            assertThrows(IllegalArgumentException.class,
                    () -> TrainingContracts.verifyArtifacts(manifest, temp), mutation);
        }
        assertThrows(IllegalArgumentException.class,
                () -> TrainingContracts.requireManifest(decoderManifest(inputs, hash, null)));
        assertThrows(IllegalArgumentException.class,
                () -> TrainingContracts.requireManifest(decoderManifest(inputs, hash, "invalid")));
        var incomplete = new java.util.HashMap<>(inputs);
        incomplete.remove("checkpointFormat");
        assertThrows(IllegalArgumentException.class,
                () -> TrainingContracts.requireManifest(decoderManifest(incomplete, hash, hash)));
        inputs.put("startStep", "0");
        inputs.put("startEpoch", "0");
        TrainingContracts.verifyArtifacts(decoderManifest(inputs, hash, null), temp);
        assertThrows(IllegalArgumentException.class,
                () -> TrainingContracts.requireManifest(decoderManifest(inputs, hash, hash)));
    }

    private static io.cortexj.provenance.ProvenanceManifest decoderManifest(
            Map<String, String> parameters, String hash, String parent) {
        var builder = io.cortexj.provenance.ProvenanceManifest.builder().producer("cortexj-train")
                .model(io.cortexj.meta.ModelIdentity.of("test", "rev1")).backend("djl")
                .hardware("cpu").seed("training.0", 42).datasetFingerprint(hash)
                .checksum("adapter.safetensors", hash);
        parameters.forEach(builder::parameter);
        if (parent != null) {
            builder.parentArtifact(parent);
        }
        return builder.build();
    }

    @Test
    void nativePlanCannotSilentlyReplaceAdamWOrPolicies() {
        var request = TrainingRequest.builder().model("tiny").dataset("test").epochs(1).learningRate(.75)
                .strategy(TrainingStrategy.LORA).parameter("seed", "41")
                .data(TrainingData.of(new double[]{1}, new double[]{2})).build();
        var jobs = new TrainingJobs(List.of());
        var plan = new TrainingPlan(request, Standard.adamW(.05),
                io.cortexj.train.standard.Loss.meanSquaredError(), null, null, null, null, Device.CPU);
        assertThrows(UnsupportedOperationException.class, () -> jobs.start(plan));
        var scheduled = new TrainingPlan(request, Standard.sgd(.75),
                io.cortexj.train.standard.Loss.meanSquaredError(), Standard.constant(.75), null, null, null, null);
        assertThrows(UnsupportedOperationException.class, () -> jobs.start(scheduled));
    }


    @Test
    void trainCheckpointResumeIsBitExactDeterminism(@TempDir Path tempDir) throws Exception {
        // Run 10 continuous AdamW steps
        double[] continuousW = {0.5, -0.3, 0.8, -0.1};
        double[] continuousM = new double[4];
        double[] continuousV = new double[4];
        runAdamWSteps(continuousW, continuousM, continuousV, 1, 10, 0.05);

        // Run 5 steps, checkpoint to disk, reload, run steps 6..10
        double[] resumedW = {0.5, -0.3, 0.8, -0.1};
        double[] resumedM = new double[4];
        double[] resumedV = new double[4];
        double midLoss = runAdamWSteps(resumedW, resumedM, resumedV, 1, 5, 0.05);

        Path ckptPath = tempDir.resolve("step-5.cjckpt");
        new TrainingCheckpoint(1, 5, 42L, midLoss, resumedW, resumedM, resumedV).save(ckptPath);

        TrainingCheckpoint loaded = TrainingCheckpoint.load(ckptPath);
        assertEquals(5L, loaded.step());
        assertEquals(42L, loaded.seed());
        double[] w2 = loaded.weights();
        double[] m2 = loaded.optimizerM();
        double[] v2 = loaded.optimizerV();
        runAdamWSteps(w2, m2, v2, 6, 10, 0.05);

        assertArrayEquals(continuousW, w2, 0.0, "resumed weights must match continuous run bit-for-bit");
        assertArrayEquals(continuousM, m2, 0.0);
        assertArrayEquals(continuousV, v2, 0.0);
    }

    @Test
    void memoryPlannerEstimatesAndFailsEarlyWhenOverBudget() {
        TrainingMemoryPlanner.MemoryPlan fits = TrainingMemoryPlanner.estimate(
                TrainingStrategy.LORA, 1_000_000L, 10_000L, 4, 128, 256,
                MixedPrecisionPolicy.Precision.BF16, 16L * 1024 * 1024);
        assertTrue(fits.fits());
        fits.requireFits();

        TrainingMemoryPlanner.MemoryPlan oom = TrainingMemoryPlanner.estimate(
                TrainingStrategy.FULL, 1_000_000_000L, 1_000_000_000L, 8, 1024, 2048,
                MixedPrecisionPolicy.Precision.F32, 1024L * 1024 * 1024);
        assertFalse(oom.fits());
        assertThrows(IllegalStateException.class, oom::requireFits);
    }

    @Test
    void mixedPrecisionNegotiationIsExplicitNeverSilent() {
        MixedPrecisionPolicy strictBf16 = new MixedPrecisionPolicy() {
            @Override public String id() { return "strict-bf16"; }
            @Override public Precision requested() { return Precision.BF16; }
            @Override public boolean fallbackAllowed() { return false; }
        };
        MixedPrecisionPolicy fallbackBf16 = new MixedPrecisionPolicy() {
            @Override public String id() { return "fallback-bf16"; }
            @Override public Precision requested() { return Precision.BF16; }
            @Override public boolean fallbackAllowed() { return true; }
        };

        assertThrows(UnsupportedOperationException.class, () ->
                MixedPrecisionNegotiator.negotiate(strictBf16, EnumSet.of(MixedPrecisionPolicy.Precision.F32)));

        MixedPrecisionNegotiator.NegotiatedPrecision downgraded =
                MixedPrecisionNegotiator.negotiate(fallbackBf16, EnumSet.of(MixedPrecisionPolicy.Precision.F32));
        assertEquals(MixedPrecisionPolicy.Precision.F32, downgraded.effective());
        assertTrue(downgraded.usedFallback());

        MixedPrecisionNegotiator.NegotiatedPrecision nativeBf16 =
                MixedPrecisionNegotiator.negotiate(strictBf16,
                        EnumSet.of(MixedPrecisionPolicy.Precision.F32, MixedPrecisionPolicy.Precision.BF16));
        assertEquals(MixedPrecisionPolicy.Precision.BF16, nativeBf16.effective());
        assertFalse(nativeBf16.usedFallback());
    }

    @Test
    void failFastUnsupportedCombosAndProvenanceCapture(@TempDir Path tempDir) throws Exception {
        TrainingRequest qloraReq = TrainingRequest.builder()
                .model("llama").dataset("ds").strategy(TrainingStrategy.QLORA).build();
        TrainingPlan badPlan = new TrainingPlan(qloraReq, Standard.adamW(1e-4), new CrossEntropy(),
                null, null, null, null, Device.CPU);
        assertThrows(UnsupportedOperationException.class, () -> TrainingContracts.validatePlan(badPlan));

        Path artifact = tempDir.resolve("adapter.safetensors");
        Files.writeString(artifact, "mock-adapter-weights");
        TrainingResult.ProvenanceHolder prov = TrainingContracts.captureProvenance(
                "sha256:abc123", List.of(42L), "djl", "cpu-test", Map.of("adapter", artifact));
        TrainingContracts.requireCompleteProvenance(prov);
        assertEquals(64, prov.checksums().get("adapter").length());
    }

    private static double runAdamWSteps(double[] w, double[] m, double[] v, int startStep, int endStep, double lr) {
        double beta1 = 0.9;
        double beta2 = 0.999;
        double eps = 1e-8;
        double[] target = {1.0, 2.0, -1.0, 0.5};
        double loss = 0.0;
        for (int t = startStep; t <= endStep; t++) {
            loss = 0.0;
            for (int i = 0; i < w.length; i++) {
                double diff = w[i] - target[i];
                loss += diff * diff;
                double g = 2.0 * diff;
                m[i] = beta1 * m[i] + (1.0 - beta1) * g;
                v[i] = beta2 * v[i] + (1.0 - beta2) * g * g;
                double mHat = m[i] / (1.0 - Math.pow(beta1, t));
                double vHat = v[i] / (1.0 - Math.pow(beta2, t));
                w[i] -= lr * mHat / (Math.sqrt(vHat) + eps);
            }
        }
        return loss;
    }

    @Test
    void rejectsTruncatedOversizedAndNonfiniteState(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("checkpoint");
        new TrainingCheckpoint(0, 0, 0, 0, new double[1], new double[1], new double[1]).save(file);
        byte[] data = Files.readAllBytes(file);
        for (int n : new int[]{0, 8, data.length - 1, data.length + 1}) {
            Files.write(file, java.util.Arrays.copyOf(data, n));
            assertThrows(java.io.IOException.class, () -> TrainingCheckpoint.load(file));
        }
        java.nio.ByteBuffer.wrap(data).putLong(37, Long.MAX_VALUE);
        Files.write(file, data);
        assertThrows(java.io.IOException.class, () -> TrainingCheckpoint.load(file));
        assertThrows(IllegalArgumentException.class, () ->
                new TrainingCheckpoint(1, 1, 42, 0, new double[]{Double.NaN}, new double[1], new double[1]));
    }

    @Test
    void plannerTracksTensorPayloadAndChecksBudgetBeforeDispatch() {
        var request = TrainingRequest.builder().model("m").dataset("d").strategy(TrainingStrategy.LORA).build();
        var plan = new TrainingPlan(request, Standard.adamW(0.01), new CrossEntropy(),
                null, null, null, null, Device.CPU);
        var profile = new TrainingMemoryPlanner.DeviceProfile(Device.CPU, 4, 1000, 100, 2, 16, 8);
        var estimate = TrainingMemoryPlanner.estimate(plan, profile);
        // Explicit F32 tensor payload; object headers and allocator overhead are outside this model.
        var arrays = List.of(new float[1000], new float[100], new float[100], new float[100], new float[2 * 16 * 8]);
        assertEquals(arrays.stream().mapToLong(a -> (long) Float.BYTES * a.length).sum(), estimate.totalRequiredBytes());
        assertThrows(IllegalStateException.class, () -> new TrainingJobs(List.of()).start(plan, profile));
        assertThrows(ArithmeticException.class, () ->
                new TrainingMemoryPlanner.MemoryPlan(Long.MAX_VALUE, 1, 1, 1, 10).fits());
        assertEquals(1300, TrainingMemoryPlanner.estimate(TrainingStrategy.QLORA, 1000, 100, 1, 1, 1,
                MixedPrecisionPolicy.Precision.F32, 9999).parameterBytes());
    }
}
