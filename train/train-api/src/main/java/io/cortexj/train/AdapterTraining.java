package io.cortexj.train;

import io.cortexj.meta.ModelIdentity;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Full-batch F32 rank-one LoRA on a frozen scalar base (1 + B*A). */
public final class AdapterTraining {
    private AdapterTraining() {
    }

    public interface Provider extends TrainingBackend {
        boolean adapterAvailable();
        float[] project(float[] inputs, float weight);
    }

    static void validate(TrainingPlan plan) {
        TrainingRequest request = plan.request();
        if (TrainingContracts.device(plan) == Device.GPU || request.strategy() != TrainingStrategy.LORA
                || request.data() == null || request.lmData() != null || request.lora() != null) {
            throw new UnsupportedOperationException("Use CPU, LORA and scalar TrainingData for adapter fit. "
                    + "For language models use start(TrainingRequest).");
        }
        if (!(plan.optimizer() instanceof CheckpointOptimizer) || plan.schedule() != null
                || plan.evaluation() != null || plan.checkpoints() != null) {
            throw new UnsupportedOperationException("Select a checkpointable optimizer such as Standard.adamW "
                    + "and fixed full-batch steps. A final checkpoint is automatic.");
        }
        if (request.parameters().containsKey("parentDigest")) {
            throw new IllegalArgumentException("Parent identity is derived from resumeFrom");
        }
        if (request.parameters().getOrDefault("revision", "").isBlank()) {
            throw new IllegalArgumentException("Pin the base model revision with parameter revision");
        }
        Long.parseLong(request.parameters().getOrDefault("seed", "42"));
    }

    static TrainingResult run(Provider provider, TrainingPlan plan, TrainingListener listener) {
        try {
            return fit(provider, plan, listener);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot restore or save the adapter checkpoint", e);
        }
    }

    private static byte[] binding(TrainingRequest request, CheckpointOptimizer optimizer) throws IOException {
        try {
            var hash = java.security.MessageDigest.getInstance("SHA-256");
            try (var out = new java.io.DataOutputStream(new java.security.DigestOutputStream(
                    java.io.OutputStream.nullOutputStream(), hash))) {
                out.writeUTF("rank-one-v1");
                out.writeUTF(request.model());
                out.writeUTF(request.parameters().get("revision"));
                out.writeUTF(request.dataset());
                out.writeUTF(request.parameters().get("loss"));
                out.writeUTF(optimizer.id());
                for (var entry : new java.util.TreeMap<>(optimizer.settings()).entrySet()) {
                    out.writeUTF(entry.getKey());
                    out.writeUTF(entry.getValue());
                }
                TrainingData data = request.data();
                out.writeInt(data.rows());
                for (int row = 0; row < data.rows(); row++) {
                    out.writeDouble(data.inputAt(row));
                    out.writeDouble(data.targetAt(row));
                }
            }
            return hash.digest();
        } catch (java.security.NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    private static TrainingResult fit(Provider provider, TrainingPlan plan, TrainingListener listener) throws IOException {
        var policy = plan.mixedPrecision();
        var precision = policy == null ? MixedPrecisionPolicy.Precision.F32 : policy.requested();
        CheckpointOptimizer optimizer = (CheckpointOptimizer) plan.optimizer();
        var builder = plan.request().toBuilder().device(Device.CPU)
                .parameter("requestedPrecision", precision.name()).parameter("optimizer", optimizer.id())
                .parameter("loss", plan.loss().id()).parameter("adapterMode", "rank-one-v1");
        for (var entry : optimizer.settings().entrySet()) {
            if (entry.getKey().equals("learningRate")) {
                builder.learningRate(Double.parseDouble(entry.getValue()));
            } else {
                builder.parameter("optimizer." + entry.getKey(), entry.getValue());
                if (List.of("beta1", "beta2", "epsilon", "weightDecay").contains(entry.getKey())) {
                    builder.parameter(entry.getKey(), entry.getValue());
                }
            }
        }
        TrainingRequest request = builder.build();
        byte[] digest = binding(request, optimizer);
        var options = request.parameters();
        long seed = Long.parseLong(options.getOrDefault("seed", "42"));
        double[] weights = {new java.util.SplittableRandom(seed).nextDouble(0.25, 0.75), 0};
        int epoch = 0;
        if (options.containsKey("resumeFrom")) {
            Path source = Path.of(options.get("resumeFrom"));
            TrainingCheckpoint saved = TrainingCheckpoint.load(source);
            request = request.toBuilder().parameter("parentDigest", "sha256:" + TrainingContracts.sha256(source)).build();
            weights = saved.weights();
            if (!saved.matches(digest) || saved.seed() != seed || saved.requested() != precision || weights.length != 2
                    || saved.step() != saved.epoch()) {
                throw new IllegalArgumentException("Resume requires matching model, data, optimizer, seed and precision");
            }
            epoch = saved.epoch();
            optimizer.restore(weights, saved);
        }
        TrainingData data = request.data();
        float[] x = new float[data.rows()];
        for (int i = 0; i < x.length; i++) {
            x[i] = (float) data.inputAt(i);
            if (!Float.isFinite(x[i]) || !Double.isFinite(data.targetAt(i))) {
                throw new IllegalArgumentException("training data must be finite");
            }
        }
        Map<String, Double> metrics = new LinkedHashMap<>();
        String jobId = "adapter-" + java.util.UUID.randomUUID();
        double loss = 0;
        for (int i = 0; i < request.epochs(); i++) {
            epoch = Math.incrementExact(epoch);
            float[] predictions = provider.project(x.clone(), (float) (1 + weights[0] * weights[1]));
            if (predictions.length != x.length) {
                throw new IllegalStateException("invalid projection shape");
            }
            double[] y = new double[x.length];
            for (int j = 0; j < y.length; j++) {
                y[j] = predictions[j];
            }
            loss = plan.loss().loss(y, data.targets());
            double[] gradient = plan.loss().gradient(y, data.targets());
            if (!Double.isFinite(loss) || gradient.length != x.length) {
                throw new IllegalStateException("invalid loss or gradient shape");
            }
            double dw = 0;
            for (int j = 0; j < x.length; j++) {
                dw += gradient[j] * x[j];
            }
            if (!Double.isFinite(dw)) {
                throw new IllegalStateException("non-finite training gradient");
            }
            weights = optimizer.step(weights, new double[]{dw * weights[1], dw * weights[0]});
            metrics.put("loss." + epoch, loss);
            if (listener != null) {
                listener.onMetric(jobId, "loss." + epoch, loss);
            }
        }
        metrics.put("final.loss", loss);
        Path dir = options.containsKey("outputDir") ? Path.of(options.get("outputDir"))
                : Files.createTempDirectory("cortexj-adapter-");
        Path file = dir.resolve("adapter.cjtensor");
        optimizer.snapshot(weights, epoch, seed, loss, precision).bind(digest).save(file);
        var provenance = TrainingContracts.captureProvenance(request.dataset(), List.of(seed),
                provider.id(), "cpu", Map.of("adapter.cjtensor", file));
        var result = new TrainingResult(jobId,
                ModelIdentity.of(request.model(), options.get("revision")), file.toString(), metrics, provenance)
                .withManifest(request);
        TrainingContracts.requireManifest(result.manifest().orElseThrow());
        if (listener != null) {
            listener.onMetric(jobId, "final.loss", loss);
        }
        return result;
    }
}
