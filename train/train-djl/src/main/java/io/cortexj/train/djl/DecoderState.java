package io.cortexj.train.djl;

import ai.djl.ndarray.NDArray;
import io.cortexj.train.CheckpointOptimizer;
import io.cortexj.train.MixedPrecisionPolicy;
import io.cortexj.train.TrainingCheckpoint;
import io.cortexj.train.distributed.CheckpointShards;
import io.cortexj.train.djl.models.GenericDecoderBlock;
import io.cortexj.train.standard.Standard;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/** CPU decoder optimizer. Each saved epoch ends at a flushed update boundary. */
final class DecoderState {
    private static final String FORMAT = "decoder.v2";
    private static final MixedPrecisionPolicy.Precision F32 = MixedPrecisionPolicy.Precision.F32;
    private final CheckpointOptimizer optimizer;
    private final Map<String, Factor> factors = new LinkedHashMap<>();
    private final double[] binding;
    private int epochs;
    private long updates;

    DecoderState(float rate, int warmup, float decay, byte[] digest) {
        optimizer = Standard.adamW(rate, 0.9, 0.999, 1e-8, decay, warmup);
        binding = new double[digest.length];
        for (int i = 0; i < digest.length; i++) {
            binding[i] = digest[i] & 255;
        }
    }

    void initialize(GenericDecoderBlock block) {
        block.loraChildren().forEach((key, layer) -> {
            var parameters = layer.getParameters().values();
            factors.put(key + ".A", new Factor(parameters.get(0).getArray()));
            factors.put(key + ".B", new Factor(parameters.get(1).getArray()));
        });
        if (factors.isEmpty()) {
            throw new IllegalArgumentException("Decoder has no trainable projections");
        }
    }

    int epochs() { return epochs; }
    long updates() { return updates; }
    void finishEpoch() { epochs = Math.incrementExact(epochs); }

    void step() {
        for (Factor factor : factors.values()) {
            if (factor.weights == null) {
                factor.weights = doubles(factor.array.toFloatArray());
            }
            try (NDArray gradient = factor.array.getGradient()) {
                factor.weights = optimizer.step(factor.weights, takeGradient(gradient));
                factor.sync();
            }
        }
        updates = Math.incrementExact(updates);
    }

    static double[] takeGradient(NDArray gradient) {
        double[] values = doubles(gradient.toFloatArray());
        if (Arrays.stream(values).anyMatch(value -> !Double.isFinite(value))) {
            throw new IllegalStateException("Non-finite decoder gradient");
        }
        // Keep the native storage shared by autograd and its views. set(float[])
        // can rebind this temporary handle to a short-lived Java buffer.
        gradient.muli(0f);
        return values;
    }

    void save(Path directory) throws IOException {
        Map<String, double[]> data = new LinkedHashMap<>();
        Map<String, long[]> shapes = new LinkedHashMap<>();
        data.put(FORMAT, new double[]{epochs, updates});
        data.put("binding", binding);
        factors.forEach((name, factor) -> {
            var snapshot = optimizer.snapshot(factor.weights, epochs, 0, 0, F32);
            data.put(name, snapshot.weights());
            data.put(name + ".m", snapshot.optimizerM());
            data.put(name + ".v", snapshot.optimizerV());
            shapes.put(name, factor.array.getShape().getShape());
        });
        CheckpointShards.saveWithShapes(data, shapes, directory, 1);
    }

    void restore(Path directory) throws IOException {
        var data = CheckpointShards.load(directory);
        var shapes = CheckpointShards.shapesOf(directory);
        var counters = data.get(FORMAT);
        if (counters == null || counters.length != 2 || counters[0] != (int) counters[0]
                || counters[0] < 1 || counters[1] != (long) counters[1] || counters[1] < counters[0]
                || counters[1] > (1L << 53) || !Arrays.equals(data.get("binding"), binding)
                || !shapes.keySet().equals(factors.keySet()) || data.size() != 2 + 3 * factors.size()) {
            throw new IOException("Expected a matching decoder.v2 checkpoint, including AdamW state and run identity");
        }
        // Validate every factor before changing any parameter or optimizer slot.
        Map<String, TrainingCheckpoint> validated = new LinkedHashMap<>();
        for (var entry : factors.entrySet()) {
            String name = entry.getKey();
            var factor = entry.getValue();
            var weights = data.get(name);
            if (!Arrays.equals(shapes.get(name), factor.array.getShape().getShape())
                    || weights == null || weights.length != factor.array.size()
                    || Arrays.stream(weights).anyMatch(v -> v != (float) v)) {
                throw new IOException("Invalid decoder factor " + name);
            }
            validated.put(name, new TrainingCheckpoint((int) counters[0], (long) counters[1], 0, 0,
                    weights, data.get(name + ".m"), data.get(name + ".v"), F32));
        }
        epochs = (int) counters[0];
        updates = (long) counters[1];
        validated.forEach((name, snapshot) -> {
            Factor factor = factors.get(name);
            factor.weights = snapshot.weights();
            optimizer.restore(factor.weights, snapshot);
            factor.sync();
        });
    }

    private static double[] doubles(float[] values) {
        double[] copy = new double[values.length];
        for (int i = 0; i < values.length; i++) {
            copy[i] = values[i];
        }
        return copy;
    }

    private static final class Factor {
        private final NDArray array;
        private double[] weights;

        Factor(NDArray array) {
            this.array = array;
        }

        void sync() {
            float[] rounded = new float[weights.length];
            for (int i = 0; i < rounded.length; i++) {
                rounded[i] = (float) weights[i];
                weights[i] = rounded[i];
            }
            array.set(rounded);
        }
    }
}
