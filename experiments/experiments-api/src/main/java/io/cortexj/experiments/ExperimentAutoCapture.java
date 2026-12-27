package io.cortexj.experiments;

import io.cortexj.meta.ModelIdentity;
import io.cortexj.planner.ModelLockfile;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Auto-capture contract and deterministic re-run descriptor (#230).
 */
public final class ExperimentAutoCapture {

    public static final class RerunDescriptor {
        private final ModelIdentity model;
        private final String sourceRunId;
        private final String name;
        private final long seed;
        private final String datasetFingerprint;
        private final String backend;
        private final Map<String, String> parameters;

        RerunDescriptor(ModelIdentity model, String sourceRunId, String name, long seed,
                        String datasetFingerprint, String backend, Map<String, String> parameters) {
            this.model = model;
            this.sourceRunId = sourceRunId;
            this.name = name;
            this.seed = seed;
            this.datasetFingerprint = datasetFingerprint == null ? "" : datasetFingerprint;
            this.backend = backend == null ? "" : backend;
            this.parameters = Collections.unmodifiableMap(new LinkedHashMap<String, String>(parameters));
        }

        public ModelIdentity model() { return model; }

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

    private static String required(String key, String value) {
        if (value == null || value.isBlank() || "unknown".equalsIgnoreCase(value)) {
            throw new IllegalArgumentException("Missing " + key);
        }
        return value;
    }

    /** Explicit git revision is the only opt-in. No repository discovery or network access. */
    public static ExperimentRecord captureLocked(ExperimentStore store, String name, long seed,
            String fingerprint, ModelLockfile lock, String accelerator, String tokenizerRevision,
            String processorRevision, String gitRevision, Map<String, String> parameters,
            Map<String, String> metrics) {
        Map<String, String> values = new LinkedHashMap<>(parameters);
        if (values.keySet().stream().anyMatch(k -> k.startsWith("cortexj."))) {
            throw new IllegalArgumentException("Reserved parameter prefix cortexj.");
        }
        values.put("cortexj.accelerator", required("accelerator", accelerator));
        values.put("cortexj.tokenizer", required("tokenizer revision", tokenizerRevision));
        values.put("cortexj.processor", required("processor revision", processorRevision));
        values.put("cortexj.runtime.version", required("runtime version", lock.runtimeVersion()));
        values.put("cortexj.lockfile.version", required("lockfile version", lock.schemaVersion()));
        values.put("cortexj.lockfile.platform", required("platform version", lock.platformVersion()));
        if (lock.artifactSha256() != null) values.put("cortexj.model.sha256", lock.artifactSha256());
        if (gitRevision != null) values.put("cortexj.git", required("git revision", gitRevision));
        return capture(store, name, seed, fingerprint, ModelIdentity.of(lock.model(), lock.revision()),
                required("runtime", lock.runtimeId()), values, metrics);
    }

    public static ExperimentRecord capture(ExperimentStore store, String name, long seed,
                                           String datasetFingerprint, ModelIdentity model,
                                           String backend, Map<String, String> parameters,
                                           Map<String, String> metrics) {
        required("model", model.id());
        required("immutable model revision", model.revision());
        if (java.util.Set.of("main", "master", "latest").contains(model.revision())) {
            throw new IllegalArgumentException("Mutable model revision");
        }
        required("dataset fingerprint", datasetFingerprint);
        required("backend", backend);
        Map<String, String> values = parameters == null ? Map.of() : Map.copyOf(parameters);
        Map<String, String> measures = metrics == null ? Map.of() : Map.copyOf(metrics);
        Experiment exp = store.start(name, seed, datasetFingerprint, model, backend);
        try {
            values.forEach(exp::parameter);
            exp.parameter("cortexj.seed", String.valueOf(seed));
            measures.forEach(exp::metric);
            exp.close();
        } catch (Exception failure) {
            try {
                exp.abort();
            } catch (Exception abortFailure) {
                failure.addSuppressed(abortFailure);
            }
            throw new IllegalStateException("Cannot capture experiment " + exp.id(), failure);
        }
        return store.get(exp.id());
    }

    public static RerunDescriptor rerunDescriptorOf(ExperimentRecord record) {
        if (record == null) {
            throw new IllegalArgumentException("record must not be null");
        }
        Map<String, String> params = record.parameters();
        Long seed = record.provenance().seeds().get("seed");
        if (seed == null) throw new IllegalArgumentException("Missing seed for rerun");
        required("model revision", record.provenance().model().revision());
        return new RerunDescriptor(record.provenance().model(), record.id(), record.name(), seed,
                record.datasetFingerprint(), record.backend(), params);
    }
}
