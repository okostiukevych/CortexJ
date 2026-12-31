package io.cortexj.experiments;

import io.cortexj.meta.ModelIdentity;
import io.cortexj.planner.ModelLockfile;
import io.cortexj.provenance.ProvenanceManifest;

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

        /** Includes each additional provenance seed as {@code seed.<name>}. */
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

    private static void validateLock(Map<String, String> values) {
        if (values.containsKey("cortexj.model.file")) {
            required("model artifact file", values.get("cortexj.model.file"));
        }
        if (values.containsKey("cortexj.model.sha256")) {
            String digest = required("model checksum", values.get("cortexj.model.sha256"));
            if (!digest.matches("[0-9a-fA-F]{64}")) {
                throw new IllegalArgumentException("Model SHA-256 must contain exactly 64 hex digits");
            }
            values.put("cortexj.model.sha256", digest.toLowerCase(Locale.ROOT));
        }
        if (values.containsKey("cortexj.runtime.version") || values.containsKey("cortexj.lockfile.version")) {
            String version = required("runtime version", values.get("cortexj.runtime.version")).strip();
            // Older ModelLockfile.fromPlan writers recorded selection, not the provider version.
            if ("selected".equalsIgnoreCase(version) || "0.0.0".equals(version)) {
                throw new IllegalArgumentException("Unresolved runtime version. Supply the actual provider version");
            }
        }
        if (values.containsKey("cortexj.lockfile.version")) {
            lockVersion(values.get("cortexj.lockfile.version"));
            required("platform version", values.get("cortexj.lockfile.platform"));
            required("accelerator", values.get("cortexj.accelerator"));
            revision("tokenizer revision", values.get("cortexj.tokenizer"));
            revision("processor revision", values.get("cortexj.processor"));
            if (values.containsKey("cortexj.git")) revision("git revision", values.get("cortexj.git"));
        }
    }

    private static void checkParameter(Map<String, String> values, String key, String expected) {
        if (values.containsKey(key) && !expected.equals(values.get(key))) {
            throw new IllegalArgumentException("Conflicting experiment parameter " + key);
        }
    }

    private static void validateParameters(Map<String, String> values, ModelIdentity model, String fingerprint,
                                           String backend, long seed) {
        validateLock(values);
        checkParameter(values, "cortexj.seed", Long.toString(seed));
        checkParameter(values, "seed.seed", Long.toString(seed));
        // ExperimentTrainingListener records the manifest as ordinary parameters.
        if (values.containsKey("training.schema")) {
            ProvenanceManifest.readableVersion(required("training schema", values.get("training.schema")));
            // Train 1.0.4 omitted the model ID. The run's model cannot prove what was trained.
            required("training model", values.get("training.model"));
            revision("training revision", values.get("training.revision"));
            required("training dataset", values.get("training.dataset"));
            required("training backend", values.get("training.backend"));
            required("training seed", values.get("seed.training.0"));
        }
        checkParameter(values, "training.model", model.id());
        checkParameter(values, "training.dataset", fingerprint);
        checkParameter(values, "training.revision", model.revision());
        checkParameter(values, "training.backend", backend);
        checkParameter(values, "seed.training.0", Long.toString(seed));
    }

    /** Explicit git revision is the only opt-in. No repository discovery or network access. */
    public static ExperimentRecord captureLocked(ExperimentStore store, String name, long seed,
            String fingerprint, ModelLockfile lock, String accelerator, String tokenizerRevision,
            String processorRevision, String gitRevision, Map<String, String> parameters,
            Map<String, String> metrics) {
        if (lock == null) throw new IllegalArgumentException("Missing model lock");
        Map<String, String> values = new LinkedHashMap<>();
        if (parameters != null) values.putAll(parameters);
        if (values.keySet().stream().anyMatch(k -> k == null || k.startsWith("cortexj."))) {
            throw new IllegalArgumentException("Reserved parameter prefix cortexj.");
        }
        values.put("cortexj.accelerator", accelerator);
        values.put("cortexj.tokenizer", tokenizerRevision);
        values.put("cortexj.processor", processorRevision);
        values.put("cortexj.runtime.version", lock.runtimeVersion());
        values.put("cortexj.lockfile.version", lock.schemaVersion());
        values.put("cortexj.lockfile.platform", lock.platformVersion());
        if (lock.artifactFile() != null) values.put("cortexj.model.file", lock.artifactFile());
        if (lock.artifactSha256() != null) values.put("cortexj.model.sha256", lock.artifactSha256());
        if (gitRevision != null) values.put("cortexj.git", gitRevision);
        return capture(store, name, seed, fingerprint, ModelIdentity.of(lock.model(), lock.revision()),
                required("runtime", lock.runtimeId()), values, metrics);
    }

    public static ExperimentRecord capture(ExperimentStore store, String name, long seed,
                                           String datasetFingerprint, ModelIdentity model,
                                           String backend, Map<String, String> parameters,
                                           Map<String, String> metrics) {
        validateInputs(model, datasetFingerprint, backend);
        Map<String, String> values = new LinkedHashMap<>();
        if (parameters != null) values.putAll(parameters);
        validateParameters(values, model, datasetFingerprint, backend, seed);
        if (values.containsKey(null) || values.containsValue(null)) {
            throw new IllegalArgumentException("Null experiment parameter");
        }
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
        Map<String, Long> seeds = provenance.seeds();
        Long seed = seeds.get("seed");
        // The original writer serialized an absent seed as zero.
        if (seed == null || (record.schemaVersion() == 1 && seed == 0L)) {
            throw new IllegalArgumentException("Missing or ambiguous seed for rerun");
        }
        // Merge only into the descriptor copy, after comparing the original parameters.
        seeds.forEach((name, value) -> {
            if (!"seed".equals(name)) {
                String key = "seed." + name;
                checkParameter(params, key, value.toString());
                params.put(key, value.toString());
            }
        });
        validateParameters(params, provenance.model(), record.datasetFingerprint(), record.backend(), seed);
        return new RerunDescriptor(provenance.model(), record.id(), record.name(), seed,
                record.datasetFingerprint(), record.backend(), params);
    }
}
