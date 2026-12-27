package io.cortexj.train;

/**
 * Memory and device planner v1 for training runs (#220): computes honest
 * parameter, gradient, optimizer-state, and activation memory estimates and
 * fails early before allocation when the target device budget is exceeded.
 */
public final class TrainingMemoryPlanner {

    private TrainingMemoryPlanner() {
    }

    public static final class MemoryPlan {
        private final long parameterBytes;
        private final long gradientBytes;
        private final long optimizerStateBytes;
        private final long activationBytes;
        private final long availableBytes;

        public MemoryPlan(long parameterBytes,
                          long gradientBytes,
                          long optimizerStateBytes,
                          long activationBytes,
                          long availableBytes) {
            if (parameterBytes < 0 || gradientBytes < 0 || optimizerStateBytes < 0
                    || activationBytes < 0 || availableBytes <= 0) {
                throw new IllegalArgumentException("invalid training memory budget");
            }
            this.parameterBytes = parameterBytes;
            this.gradientBytes = gradientBytes;
            this.optimizerStateBytes = optimizerStateBytes;
            this.activationBytes = activationBytes;
            this.availableBytes = availableBytes;
        }

        public long parameterBytes() {
            return parameterBytes;
        }

        public long gradientBytes() {
            return gradientBytes;
        }

        public long optimizerStateBytes() {
            return optimizerStateBytes;
        }

        public long activationBytes() {
            return activationBytes;
        }

        public long totalRequiredBytes() {
            return Math.addExact(Math.addExact(parameterBytes, gradientBytes),
                    Math.addExact(optimizerStateBytes, activationBytes));
        }

        public long availableBytes() {
            return availableBytes;
        }

        public boolean fits() {
            return totalRequiredBytes() <= availableBytes;
        }

        public void requireFits() {
            if (!fits()) {
                throw new IllegalStateException("Training memory estimate (" + totalRequiredBytes()
                        + " bytes) exceeds available budget (" + availableBytes
                        + " bytes). Reduce batch, sequence length or trainable parameters.");
            }
        }
    }

    public record DeviceProfile(Device device, long availableBytes, long totalParameters,
                                long trainableParameters, int batch, int sequence, int hidden) {
        public DeviceProfile {
            if (device == null || device == Device.AUTO) {
                throw new IllegalArgumentException("select a concrete device for the memory budget");
            }
        }
    }

    public static MemoryPlan estimate(TrainingPlan plan, DeviceProfile profile) {
        TrainingContracts.validatePlan(plan);
        Device requested = TrainingContracts.device(plan);
        if (requested != Device.AUTO && requested != profile.device()) {
            throw new UnsupportedOperationException("Requested " + requested + " on " + profile.device()
                    + ". Select AUTO or provide a matching device.");
        }
        var precision = TrainingContracts.precision(plan).effective();
        return estimate(plan.request().strategy(), profile.totalParameters(), profile.trainableParameters(),
                profile.batch(), profile.sequence(), profile.hidden(), precision, profile.availableBytes());
    }

    /**
     * Estimates memory requirements for a training run.
     *
     * @param strategy           FULL or LORA/QLORA
     * @param totalParams        total model parameters
     * @param trainableParams    trainable parameters (subset for LoRA)
     * @param batchSize          micro-batch size
     * @param sequenceLength     sequence length in tokens
     * @param hiddenSize         model hidden dimension
     * @param precision          requested compute precision
     * @param availableBytes     device memory budget in bytes
     */
    public static MemoryPlan estimate(TrainingStrategy strategy,
                                      long totalParams,
                                      long trainableParams,
                                      int batchSize,
                                      int sequenceLength,
                                      int hiddenSize,
                                      MixedPrecisionPolicy.Precision precision,
                                      long availableBytes) {
        if (strategy == null || precision == null) {
            throw new IllegalArgumentException("strategy and precision must not be null");
        }
        if (totalParams <= 0 || trainableParams <= 0 || trainableParams > totalParams) {
            throw new IllegalArgumentException("invalid parameter counts");
        }
        if (batchSize <= 0 || sequenceLength <= 0 || hiddenSize <= 0 || availableBytes <= 0) {
            throw new IllegalArgumentException("dimensions and availableBytes must be positive");
        }
        long bytesPerParam = (precision == MixedPrecisionPolicy.Precision.F32) ? 4L : 2L;
        long frozenBytes = Math.multiplyExact(totalParams - trainableParams,
                strategy == TrainingStrategy.QLORA ? 1L : bytesPerParam);
        long paramBytes = Math.addExact(frozenBytes, Math.multiplyExact(trainableParams, bytesPerParam));
        long gradBytes = Math.multiplyExact(trainableParams, 4L);
        long optBytes = Math.multiplyExact(trainableParams, 8L);
        long actElements = Math.multiplyExact(Math.multiplyExact((long) batchSize, sequenceLength), hiddenSize);
        long actBytes = Math.multiplyExact(actElements, precision == MixedPrecisionPolicy.Precision.F32 ? 4L : 2L);
        return new MemoryPlan(paramBytes, gradBytes, optBytes, actBytes, availableBytes);
    }
}
