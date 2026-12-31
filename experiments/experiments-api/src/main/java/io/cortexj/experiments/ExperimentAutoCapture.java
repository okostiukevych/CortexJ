package io.cortexj.experiments;

import io.cortexj.meta.ModelIdentity;
import io.cortexj.planner.ModelLockfile;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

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
        if (value == null || value.isBlank() || "unknown".equalsIgnoreCase(value.strip())) {
            throw new IllegalArgumentException("Missing " + key);
        }
        return value;
    }

    private static String revision(String key, String value) {
        String ref = required(key, value).strip().toLowerCase(Locale.ROOT);
        if (Set.of("main", "master", "latest", "head").contains(ref) || ref.startsWith("refs/heads/")) {
            throw new IllegalArgumentException("Mutable " + key);
        }
        return value;
    }

    private static void validateInputs(ModelIdentity model, String fingerprint, String backend) {
        if (model == null) throw new IllegalArgumentException("Missing model");
        required("model", model.id());
        revision("model revision", model.revision());
        required("dataset fingerprint", fingerprint);
        required("backend", backend);
    }

    private static String lockVersion(String version) {
        String schema = required("lockfile version", version);
        if (!schema.matches(ModelLockfile.SCHEMA_MAJOR + "([.][0-9]+)?")) {
            throw new IllegalArgumentException("Unsupported lockfile schema " + schema);
        }
        return schema;
    }

    /** Explicit git revision is the only opt-in. No repository discovery or network access. */
    public static ExperimentRecord captureLocked(ExperimentStore store, String name, long seed,
            String fingerprint, ModelLockfile lock, String accelerator, String tokenizerRevision,
            String processorRevision, String gitRevision, Map<String, String> parameters,
            Map<String, String> metrics) {
        if (lock == null) throw new IllegalArgumentException("Missing model lock");
        Map<String, String> values = new LinkedHashMap<>();
        if (parameters != null) values.putAll(parameters);
        if (values.keySet().stream().anyMatch(k -> k.startsWith("cortexj."))) {
            throw new IllegalArgumentException("Reserved parameter prefix cortexj.");
        }
        values.put("cortexj.accelerator", required("accelerator", accelerator));
        values.put("cortexj.tokenizer", revision("tokenizer revision", tokenizerRevision));
        values.put("cortexj.processor", revision("processor revision", processorRevision));
        values.put("cortexj.runtime.version", required("runtime version", lock.runtimeVersion()));
        values.put("cortexj.lockfile.version", lockVersion(lock.schemaVersion()));
        values.put("cortexj.lockfile.platform", required("platform version", lock.platformVersion()));
        if (lock.artifactSha256() != null) values.put("cortexj.model.sha256",
                required("model checksum", lock.artifactSha256()));
        if (gitRevision != null) values.put("cortexj.git", revision("git revision", gitRevision));
        return capture(store, name, seed, fingerprint, ModelIdentity.of(lock.model(), lock.revision()),
                required("runtime", lock.runtimeId()), values, metrics);
    }

    public static ExperimentRecord capture(ExperimentStore store, String name, long seed,
                                           String datasetFingerprint, ModelIdentity model,
                                           String backend, Map<String, String> parameters,
                                           Map<String, String> metrics) {
        validateInputs(model, datasetFingerprint, backend);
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
        if (record == null || record.provenance() == null) {
            throw new IllegalArgumentException("Missing experiment provenance");
        }
        var provenance = record.provenance();
        Map<String, String> params = record.parameters();
        if (!Integer.toString(record.schemaVersion()).equals(provenance.schemaVersion())
                || !record.datasetFingerprint().equals(provenance.datasetFingerprint())
                || !record.backend().equals(provenance.backend())
                || !record.jdk().equals(provenance.jdk())
                || !record.osArch().equals(provenance.osArch())
                || !record.hardware().equals(provenance.hardware())
                || !params.equals(provenance.parameters())) {
            throw new IllegalArgumentException("Record disagrees with provenance for " + record.id());
        }
        validateInputs(provenance.model(), record.datasetFingerprint(), record.backend());
        Long seed = provenance.seeds().get("seed");
        // The original writer serialized an absent seed as zero.
        if (seed == null || (record.schemaVersion() == 1 && seed == 0L)) {
            throw new IllegalArgumentException("Missing or ambiguous seed for rerun");
        }
        if (params.containsKey("cortexj.seed") && !seed.toString().equals(params.get("cortexj.seed"))) {
            throw new IllegalArgumentException("Conflicting seed for rerun");
        }
        if (params.containsKey("cortexj.lockfile.version")) {
            lockVersion(params.get("cortexj.lockfile.version"));
            required("platform version", params.get("cortexj.lockfile.platform"));
            required("runtime version", params.get("cortexj.runtime.version"));
            required("accelerator", params.get("cortexj.accelerator"));
            revision("tokenizer revision", params.get("cortexj.tokenizer"));
            revision("processor revision", params.get("cortexj.processor"));
        }
        return new RerunDescriptor(provenance.model(), record.id(), record.name(), seed,
                record.datasetFingerprint(), record.backend(), params);
    }
}
