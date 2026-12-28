package io.cortexj.train.djl;

import ai.djl.Model;
import ai.djl.ndarray.NDArray;
import ai.djl.ndarray.NDList;
import ai.djl.ndarray.NDManager;
import ai.djl.ndarray.types.Shape;
import ai.djl.training.DefaultTrainingConfig;
import ai.djl.training.GradientCollector;
import ai.djl.training.Trainer;
import io.cortexj.error.CortexJException;
import io.cortexj.train.data.LmBatcher;
import io.cortexj.train.djl.models.GenericDecoderBlock;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The LoRA training loop over the generic decoder: AdamW with
 * warmup, gradient accumulation, masked CE, epoch metrics, and
 * checkpoint save/restore of weights, counters and AdamW state (the base is
 * immutable and re-read per run).
 */
final class LmTrainingLoop {

    private final GenericDecoderBlock block;
    private final Model model;
    private final Trainer trainer;
    private final MaskedCausalCrossEntropy loss = new MaskedCausalCrossEntropy();

    private final DecoderState state;

    private LmTrainingLoop(GenericDecoderBlock block, Model model, Trainer trainer, DecoderState state) {
        this.block = block;
        this.model = model;
        this.trainer = trainer;
        this.state = state;
    }

    static LmTrainingLoop create(GenericDecoderBlock block, float rate, int warmup, float decay) {
        return create(block, rate, warmup, decay, new byte[32]);
    }

    static LmTrainingLoop create(GenericDecoderBlock block, float rate, int warmup, float decay, byte[] binding) {
        DecoderState state = new DecoderState(rate, warmup, decay, binding);
        Model model = Model.newInstance("cortexj-lm", ai.djl.Device.cpu(), "PyTorch");
        model.setBlock(block);
        Trainer trainer = model.newTrainer(new DefaultTrainingConfig(new MaskedCausalCrossEntropy())
                .optDevices(new ai.djl.Device[]{ai.djl.Device.cpu()}));
        return new LmTrainingLoop(block, model, trainer, state);
    }

    private void requireTrainableAdapters() {
        if (block.loraChildren().isEmpty()) {
            throw new IllegalStateException("A frozen decoder supports evaluation only. Select LoRA targets for training.");
        }
    }

    int epochs() { return state.epochs(); }
    long updates() { return state.updates(); }

    NDManager modelManager() {
        return model.getNDManager();
    }

    void initialize(int maxSeqLen) {
        trainer.initialize(new Shape(1, maxSeqLen));
        if (!block.loraChildren().isEmpty()) {
            state.initialize(block);
        }
    }

    /** Eval-mode forward over one (1, T) id batch: logits (1, T, vocab). */
    NDList evalForward(int[] ids) {
        try (NDManager stepScope = trainer.getManager().newSubManager()) {
            NDArray input = stepScope.create(ids, new Shape(1, ids.length));
            NDList out = trainer.evaluate(new NDList(input));
            out.attach(trainer.getManager());
            return out;
        }
    }

    Map<String, Double> run(List<LmBatcher.LmBatch> trainBatches,
                            List<LmBatcher.LmBatch> evalBatches,
                            int epochs, int accumulation) {
        return run(trainBatches, evalBatches, epochs, accumulation, (name, value) -> { });
    }

    Map<String, Double> run(List<LmBatcher.LmBatch> trainBatches, List<LmBatcher.LmBatch> evalBatches,
                            int epochs, int accumulation, java.util.function.BiConsumer<String, Double> emit) {
        requireTrainableAdapters();
        if (epochs < 0) {
            throw new IllegalArgumentException("epochs must be >= 0, got " + epochs);
        }
        if (accumulation < 1) {
            throw new IllegalArgumentException("accumulation must be >= 1, got " + accumulation);
        }
        double firstLoss = Double.NaN;
        double lastLoss = Double.NaN;
        long start = state.updates();
        Map<String, Double> metrics = new LinkedHashMap<>();
        for (int epoch = 0; epoch < epochs; epoch++) {
            for (int i = 0; i < trainBatches.size();) {
                int group = Math.min(accumulation, trainBatches.size() - i);
                for (int j = 0; j < group; j++) {
                    lastLoss = stepLoss(trainBatches.get(i++), group);
                    if (!Double.isFinite(lastLoss)) {
                        throw new IllegalStateException("Non-finite training loss");
                    }
                    if (Double.isNaN(firstLoss)) {
                        firstLoss = lastLoss;
                    }
                }
                state.step();
                String key = "loss." + state.updates();
                metrics.put(key, lastLoss);
                emit.accept(key, lastLoss);
            }
            state.finishEpoch();
        }
        metrics.put("train.loss.first", firstLoss);
        metrics.put("train.loss.last", lastLoss);
        metrics.put("steps", (double) (state.updates() - start));
        if (!evalBatches.isEmpty()) {
            metrics.put("eval.loss", evalLoss(evalBatches));
        }
        return metrics;
    }

    void saveCheckpoint(java.nio.file.Path directory) {
        try {
            requireTrainableAdapters();
            state.save(directory);
        } catch (IOException e) {
            throw new CortexJException("CORTEXJ-TRAIN-0111", "checkpoint save failed: " + e.getMessage(),
                    "Check the output directory permissions.");
        }
    }

    void restoreFromCheckpoint(java.nio.file.Path directory) {
        if (directory == null) {
            return;
        }
        try {
            requireTrainableAdapters();
            state.restore(directory);
        } catch (IOException | IllegalArgumentException e) {
            throw new CortexJException("CORTEXJ-TRAIN-0111", "checkpoint rejected: " + e.getMessage(),
                    "Resume with matching model, data, LoRA settings and optimizer state.");
        }
    }

    void close() {
        trainer.close();
        model.close();
    }

    private float stepLoss(LmBatcher.LmBatch batch, int accumulation) {
        try (NDManager stepScope = trainer.getManager().newSubManager()) {
            int rows = batch.ids.length;
            int width = batch.sequenceLength;
            NDArray ids = stepScope.create(flattenInts(batch.ids), new Shape(rows, width));
            NDArray labels = stepScope.create(flattenLongs(batch.labels), new Shape(rows, width));
            NDArray mask = stepScope.create(flattenFloats(batch.mask), new Shape(rows, width));
            // the forward MUST run inside the collector: PtGradientCollector
            // enables torch grad mode on open, and a forward outside of it
            // builds a grad-less graph (same pattern as DjlTrainingBackend)
            try (GradientCollector gc = trainer.newGradientCollector()) {
                NDList logits = trainer.forward(new NDList(ids));
                NDArray lossValue = loss.evaluate(new NDList(labels, mask), logits);
                float scalarLoss = lossValue.getFloat();
                gc.backward(lossValue.div(accumulation));
                return scalarLoss;
            }
        }
    }

    private double evalLoss(List<LmBatcher.LmBatch> batches) {
        double weighted = 0;
        double weights = 0;
        for (LmBatcher.LmBatch batch : batches) {
            double value;
            try (NDManager stepScope = trainer.getManager().newSubManager()) {
                int rows = batch.ids.length;
                int width = batch.sequenceLength;
                NDArray ids = stepScope.create(flattenInts(batch.ids), new Shape(rows, width));
                NDArray labels = stepScope.create(flattenLongs(batch.labels), new Shape(rows, width));
                NDArray mask = stepScope.create(flattenFloats(batch.mask), new Shape(rows, width));
                NDList logits = trainer.evaluate(new NDList(ids));
                value = loss.evaluate(new NDList(labels, mask), logits).getFloat();
            }
            double weight = 0;
            for (float[] row : batch.mask) {
                for (float v : row) {
                    weight += v;
                }
            }
            weighted += value * weight;
            weights += weight;
        }
        return weights == 0 ? Double.NaN : weighted / weights;
    }

    private static int[] flattenInts(int[][] values) {
        int width = values.length > 0 ? values[0].length : 0;
        int[] flat = new int[values.length * width];
        for (int i = 0; i < values.length; i++) {
            System.arraycopy(values[i], 0, flat, i * width, width);
        }
        return flat;
    }

    private static long[] flattenLongs(int[][] values) {
        int width = values.length > 0 ? values[0].length : 0;
        long[] flat = new long[values.length * width];
        for (int i = 0; i < values.length; i++) {
            for (int t = 0; t < width; t++) {
                flat[i * width + t] = values[i][t];
            }
        }
        return flat;
    }

    private static float[] flattenFloats(float[][] values) {
        int width = values.length > 0 ? values[0].length : 0;
        float[] flat = new float[values.length * width];
        for (int i = 0; i < values.length; i++) {
            System.arraycopy(values[i], 0, flat, i * width, width);
        }
        return flat;
    }
}
