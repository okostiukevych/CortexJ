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
            return parameterBytes + gradientBytes + optimizerStateBytes + activationBytes;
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
                        + " bytes) exceeds available budget (" + availableBytes + " bytes)");
            }
        }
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
        if (strategy == TrainingStrategy.QLORA) {
            bytesPerParam = 1L; // 4-bit base + quantization overhead
        }
        long paramBytes = Math.multiplyExact(totalParams, bytesPerParam);
        // Gradients and AdamW moments (m + v) are stored in FP32 for trainable params
        long gradBytes = Math.multiplyExact(trainableParams, 4L);
        long optBytes = Math.multiplyExact(trainableParams, 8L);
        long actElements = Math.multiplyExact(Math.multiplyExact((long) batchSize, sequenceLength), hiddenSize);
        long actBytes = Math.multiplyExact(actElements, precision == MixedPrecisionPolicy.Precision.F32 ? 4L : 2L);
        return new MemoryPlan(paramBytes, gradBytes, optBytes, actBytes, availableBytes);
    }
}
