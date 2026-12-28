package io.cortexj.train;

/**
 * Synchronous training facade. Use {@link Trainers} to build a plan and
 * {@link TrainingJobs} to execute it. Cancellation is provider-specific.
 */
public interface Trainer {

    TrainingPlan plan();

    TrainingResult fit(TrainingPlan plan);
}
