package io.cortexj.train.standard;

import io.cortexj.train.LearningRateSchedule;
import io.cortexj.train.Optimizer;
import io.cortexj.train.CheckpointOptimizer;
import io.cortexj.train.TrainingCheckpoint;
import io.cortexj.train.MixedPrecisionPolicy;

/**
 * Standard policy implementations: SGD with optional momentum,
 * constant and warmup-decay schedules, step-based checkpointing and
 * early stopping. Pure math, unit-tested.
 */
public final class Standard {

    private Standard() {
    }

    public static Optimizer sgd(double learningRate) {
        return sgd(learningRate, 0.0);
    }

    /**
     * AdamW: adaptive moments with decoupled weight decay. Pure math,
     * hand-computed in the test.
     */
    public static Optimizer adamW(double learningRate) {
        return adamW(learningRate, 0.9, 0.999, 1e-8, 0.01);
    }

    public static Optimizer adamW(double learningRate, double beta1, double beta2,
                                  double epsilon, double weightDecay) {
        return adamW(learningRate, beta1, beta2, epsilon, weightDecay, 0);
    }

    /** Linear warmup uses the restored optimizer step, including after a checkpoint. */
    public static CheckpointOptimizer adamW(double learningRate, double beta1, double beta2,
                                            double epsilon, double weightDecay, int warmupSteps) {
        if (!Double.isFinite(learningRate) || learningRate <= 0 || learningRate > 1 || warmupSteps < 0) {
            throw new IllegalArgumentException("invalid AdamW rate or warmup");
        }
        if (!Double.isFinite(beta1) || !Double.isFinite(beta2) || beta1 < 0 || beta1 >= 1 || beta2 < 0 || beta2 >= 1) {
            throw new IllegalArgumentException("betas must sit in [0, 1)");
        }
        if (!Double.isFinite(epsilon) || !Double.isFinite(weightDecay) || weightDecay < 0 || epsilon <= 0) {
            throw new IllegalArgumentException("epsilon must be positive");
        }
        return new CheckpointOptimizer() {
            private final java.util.IdentityHashMap<double[], AdamState> states =
                    new java.util.IdentityHashMap<double[], AdamState>();

            @Override
            public String id() {
                return "adamw";
            }

            @Override
            public java.util.Map<String, String> settings() {
                var settings = new java.util.TreeMap<>(java.util.Map.of("learningRate", Double.toString(learningRate),
                        "beta1", Double.toString(beta1), "beta2", Double.toString(beta2),
                        "epsilon", Double.toString(epsilon), "weightDecay", Double.toString(weightDecay)));
                if (warmupSteps > 0) {
                    settings.put("warmupSteps", Integer.toString(warmupSteps));
                }
                return java.util.Map.copyOf(settings);
            }

            @Override
            public synchronized void restore(double[] parameters, TrainingCheckpoint checkpoint) {
                if (!java.util.Arrays.equals(parameters, checkpoint.weights())) {
                    throw new IllegalArgumentException("checkpoint parameters differ");
                }
                AdamState state = new AdamState(parameters.length);
                state.step = checkpoint.step();
                System.arraycopy(checkpoint.optimizerM(), 0, state.first, 0, parameters.length);
                System.arraycopy(checkpoint.optimizerV(), 0, state.second, 0, parameters.length);
                states.put(parameters, state);
            }

            @Override
            public synchronized TrainingCheckpoint snapshot(double[] parameters, int epoch, long seed,
                                                            double loss, MixedPrecisionPolicy.Precision requested) {
                AdamState state = states.get(parameters);
                if (state == null) {
                    throw new IllegalStateException("optimizer has not stepped these parameters");
                }
                return new TrainingCheckpoint(epoch, state.step, seed, loss, parameters,
                        state.first, state.second, requested);
            }

            @Override
            public synchronized double[] step(double[] parameters, double[] gradients) {
                if (gradients.length != parameters.length) {
                    throw new IllegalArgumentException("gradient shape mismatch");
                }
                AdamState state = states.remove(parameters);
                if (state == null) {
                    state = new AdamState(parameters.length);
                }
                state.step = Math.incrementExact(state.step);
                double[] updated = new double[parameters.length];
                double rate = state.step < warmupSteps ? learningRate * state.step / warmupSteps : learningRate;
                double bias1 = 1 - Math.pow(beta1, state.step);
                double bias2 = 1 - Math.pow(beta2, state.step);
                for (int i = 0; i < parameters.length; i++) {
                    state.first[i] = beta1 * state.first[i] + (1 - beta1) * gradients[i];
                    state.second[i] = beta2 * state.second[i] + (1 - beta2) * gradients[i] * gradients[i];
                    double correctedFirst = state.first[i] / bias1;
                    double correctedSecond = state.second[i] / bias2;
                    updated[i] = parameters[i]
                            - rate * correctedFirst / (Math.sqrt(correctedSecond) + epsilon)
                            - rate * weightDecay * parameters[i];
                }
                states.put(updated, state);
                return updated;
            }
        };
    }

    private static final class AdamState {
        final double[] first;
        final double[] second;
        long step;

        AdamState(int length) {
            this.first = new double[length];
            this.second = new double[length];
        }
    }

    public static Optimizer sgd(double learningRate, double momentum) {
        if (!Double.isFinite(learningRate) || learningRate <= 0 || learningRate > 1) {
            throw new IllegalArgumentException("learning rate must sit in (0, 1]");
        }
        if (momentum < 0 || momentum >= 1) {
            throw new IllegalArgumentException("momentum must sit in [0, 1)");
        }
        return new Optimizer() {
            private final java.util.IdentityHashMap<double[], double[]> velocities =
                    new java.util.IdentityHashMap<double[], double[]>();

            @Override
            public String id() {
                return momentum > 0 ? "sgd-momentum" : "sgd";
            }

            @Override
            public synchronized double[] step(double[] parameters, double[] gradients) {
                if (gradients.length != parameters.length) {
                    throw new IllegalArgumentException("gradient shape mismatch");
                }
                double[] velocity = velocities.remove(parameters);
                if (velocity == null) {
                    velocity = new double[parameters.length];
                }
                double[] updated = new double[parameters.length];
                for (int i = 0; i < parameters.length; i++) {
                    velocity[i] = momentum * velocity[i] - learningRate * gradients[i];
                    updated[i] = parameters[i] + velocity[i];
                }
                velocities.put(updated, velocity);
                return updated;
            }
        };
    }

    public static LearningRateSchedule constant(double rate) {
        if (rate <= 0) {
            throw new IllegalArgumentException("rate must be positive");
        }
        return new LearningRateSchedule() {
            @Override
            public String id() {
                return "constant";
            }

            @Override
            public double rateAt(long step) {
                return rate;
            }
        };
    }

    /**
     * Linear warmup to the peak rate over {@code warmupSteps}, then
     * linear decay to zero over the remaining steps.
     */
    public static LearningRateSchedule warmupDecay(long warmupSteps, long totalSteps, double peakRate) {
        if (warmupSteps < 0 || totalSteps < 1 || warmupSteps > totalSteps) {
            throw new IllegalArgumentException("schedule bounds are invalid");
        }
        if (peakRate <= 0) {
            throw new IllegalArgumentException("peak rate must be positive");
        }
        return new LearningRateSchedule() {
            @Override
            public String id() {
                return "warmup-decay";
            }

            @Override
            public double rateAt(long step) {
                if (step < 0) {
                    return 0;
                }
                if (step < warmupSteps) {
                    return peakRate * (step + 1) / warmupSteps;
                }
                long remaining = totalSteps - step;
                long decayWindow = totalSteps - warmupSteps;
                if (decayWindow <= 0 || remaining <= 0) {
                    return 0;
                }
                return peakRate * remaining / decayWindow;
            }
        };
    }

    public static io.cortexj.train.CheckpointPolicy checkpointEvery(long every, int keep) {
        if (every < 1) {
            throw new IllegalArgumentException("checkpoint interval must be at least 1");
        }
        return new io.cortexj.train.CheckpointPolicy() {
            @Override
            public String id() {
                return "every-" + every;
            }

            @Override
            public boolean checkpointAt(long step, long totalSteps) {
                return step % every == 0 || step == totalSteps;
            }

            @Override
            public int keep() {
                return keep;
            }
        };
    }

    public static io.cortexj.train.EvaluationPolicy earlyStopping(long evaluateEvery,
                                                                  long maxStepsWithoutImprovement) {
        return new io.cortexj.train.EvaluationPolicy() {
            @Override
            public String id() {
                return "early-stopping";
            }

            @Override
            public boolean evaluateAt(long step, long totalSteps) {
                return step % evaluateEvery == 0 || step == totalSteps;
            }

            @Override
            public boolean shouldStop(double[] recentLosses, long limit) {
                if (recentLosses.length < limit + 1) {
                    return false;
                }
                double best = Double.POSITIVE_INFINITY;
                for (int i = 0; i < recentLosses.length - (int) limit; i++) {
                    best = Math.min(best, recentLosses[i]);
                }
                for (int i = recentLosses.length - (int) limit; i < recentLosses.length; i++) {
                    if (recentLosses[i] < best) {
                        return false;
                    }
                }
                return true;
            }
        };
    }

    public static io.cortexj.train.MixedPrecisionPolicy mixedPrecision(
            io.cortexj.train.MixedPrecisionPolicy.Precision requested, boolean fallbackAllowed) {
        return new io.cortexj.train.MixedPrecisionPolicy() {
            @Override
            public String id() {
                return "mixed-" + requested.name().toLowerCase();
            }

            @Override
            public io.cortexj.train.MixedPrecisionPolicy.Precision requested() {
                return requested;
            }

            @Override
            public boolean fallbackAllowed() {
                return fallbackAllowed;
            }
        };
    }
}
