package io.cortexj.experiments;

import io.cortexj.meta.ModelIdentity;
import io.cortexj.provenance.ProvenanceManifest;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Immutable snapshot of one captured run: parameters, metrics, artifacts
 * plus the embedded provenance manifest (ADR-020).
 */
public final class ExperimentRecord {

    public static final int CURRENT_SCHEMA_VERSION = Integer.parseInt(ProvenanceManifest.SCHEMA_VERSION);

    private final int schemaVersion;
    private final String id;
    private final String name;
    private final Map<String, String> parameters;
    private final Map<String, String> metrics;
    private final List<String> artifacts;
    private final String datasetFingerprint;
    private final String jdk;
    private final String osArch;
    private final String backend;
    private final String hardware;
    private final ProvenanceManifest provenance;

    public ExperimentRecord(String id, String name,
                            Map<String, String> parameters,
                            Map<String, String> metrics,
                            List<String> artifacts,
                            String datasetFingerprint,
                            String jdk, String osArch,
                            String backend, String hardware,
                            ProvenanceManifest provenance) {
        this(CURRENT_SCHEMA_VERSION, id, name, parameters, metrics, artifacts,
                datasetFingerprint, jdk, osArch, backend, hardware, provenance);
    }

    public ExperimentRecord(int schemaVersion,
                            String id, String name,
                            Map<String, String> parameters,
                            Map<String, String> metrics,
                            List<String> artifacts,
                            String datasetFingerprint,
                            String jdk, String osArch,
                            String backend, String hardware,
                            ProvenanceManifest provenance) {
        if (schemaVersion <= 0 || schemaVersion > CURRENT_SCHEMA_VERSION) {
            throw new IllegalArgumentException("Unsupported experiment schema version");
        }
        if (id == null || name == null) {
            throw new IllegalArgumentException("experiment id and name must not be null");
        }
        this.schemaVersion = schemaVersion;
        this.id = id;
        this.name = name;
        this.parameters = parameters == null
                ? Collections.<String, String>emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<String, String>(parameters));
        this.metrics = metrics == null
                ? Collections.<String, String>emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<String, String>(metrics));
        this.artifacts = artifacts == null
                ? Collections.<String>emptyList()
                : Collections.unmodifiableList(new java.util.ArrayList<String>(artifacts));
        this.datasetFingerprint = datasetFingerprint == null ? "" : datasetFingerprint;
        this.jdk = jdk == null ? "" : jdk;
        this.osArch = osArch == null ? "" : osArch;
        this.backend = backend == null ? "" : backend;
        this.hardware = hardware == null ? "" : hardware;
        this.provenance = provenance;
    }

    public int schemaVersion() {
        return schemaVersion;
    }

    public String id() {
        return id;
    }

    public String name() {
        return name;
    }

    public Map<String, String> parameters() {
        // audit 2026-10-10 (SpotBugs EI_EXPOSE_REP): owned copy per call
        return new LinkedHashMap<String, String>(parameters);
    }

    public Map<String, String> metrics() {
        // audit 2026-10-10 (SpotBugs EI_EXPOSE_REP): owned copy per call
        return new LinkedHashMap<String, String>(metrics);
    }

    public List<String> artifacts() {
        // audit 2026-10-10 (SpotBugs EI_EXPOSE_REP): owned copy per call
        return new java.util.ArrayList<String>(artifacts);
    }

    public String datasetFingerprint() {
        return datasetFingerprint;
    }

    public String jdk() {
        return jdk;
    }

    public String osArch() {
        return osArch;
    }

    public String backend() {
        return backend;
    }

    public String hardware() {
        return hardware;
    }

    public ProvenanceManifest provenance() {
        return provenance;
    }
}
