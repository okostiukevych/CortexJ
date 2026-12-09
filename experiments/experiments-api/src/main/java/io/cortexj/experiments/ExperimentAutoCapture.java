package io.cortexj.experiments;

import io.cortexj.meta.ModelIdentity;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Auto-capture contract and deterministic re-run descriptor (#230).
 */
public final class ExperimentAutoCapture {

    public static final class RerunDescriptor {
        private final String sourceRunId;
        private final String name;
        private final long seed;
        private final String datasetFingerprint;
        private final String backend;
        private final Map<String, String> parameters;

        RerunDescriptor(String sourceRunId, String name, long seed,
                        String datasetFingerprint, String backend, Map<String, String> parameters) {
            this.sourceRunId = sourceRunId;
            this.name = name;
            this.seed = seed;
            this.datasetFingerprint = datasetFingerprint == null ? "" : datasetFingerprint;
            this.backend = backend == null ? "" : backend;
            this.parameters = Collections.unmodifiableMap(new LinkedHashMap<String, String>(parameters));
        }

        public String sourceRunId() {
            return sourceRunId;
        }

        public String name() {
            return name;
        }

        public long seed() {
            return seed;
        }

        public String datasetFingerprint() {
            return datasetFingerprint;
        }

        public String backend() {
            return backend;
        }

        public Map<String, String> parameters() {
            return new LinkedHashMap<String, String>(parameters);
        }
    }

    private ExperimentAutoCapture() {
    }

    public static ExperimentRecord capture(ExperimentStore store, String name, long seed,
                                           String datasetFingerprint, ModelIdentity model,
                                           String backend, Map<String, String> parameters,
                                           Map<String, String> metrics) {
        Experiment exp = store.start(name, Long.valueOf(seed), datasetFingerprint, model, backend);
        try {
            if (parameters != null) {
                for (Map.Entry<String, String> e : parameters.entrySet()) {
                    exp.parameter(e.getKey(), e.getValue());
                }
            }
            exp.parameter("cortexj.seed", String.valueOf(seed));
            if (metrics != null) {
                for (Map.Entry<String, String> e : metrics.entrySet()) {
                    exp.metric(e.getKey(), e.getValue());
                }
            }
        } finally {
            try {
                exp.close();
            } catch (Exception e) {
                throw new IllegalStateException("failed to close experiment " + exp.id(), e);
            }
        }
        return store.get(exp.id());
    }

    public static RerunDescriptor rerunDescriptorOf(ExperimentRecord record) {
        if (record == null) {
            throw new IllegalArgumentException("record must not be null");
        }
        Map<String, String> params = record.parameters();
        long seed = 0L;
        String rawSeed = params.get("cortexj.seed");
        if (rawSeed != null) {
            try {
                seed = Long.parseLong(rawSeed.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return new RerunDescriptor(record.id(), record.name(), seed,
                record.datasetFingerprint(), record.backend(), params);
    }
}
