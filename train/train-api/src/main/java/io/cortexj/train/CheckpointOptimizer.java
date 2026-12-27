package io.cortexj.train;

/** Per-parameter optimizer state, paired with the exact array passed to step. */
public interface CheckpointOptimizer extends Optimizer {
    java.util.Map<String, String> settings();

    void restore(double[] parameters, TrainingCheckpoint state);

    TrainingCheckpoint snapshot(double[] parameters, int epoch, long seed, double loss,
                                MixedPrecisionPolicy.Precision requested);
}
