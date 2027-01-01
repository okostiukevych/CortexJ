package io.cortexj.experiments.local;

import io.cortexj.experiments.Experiment;
import io.cortexj.experiments.ExperimentRecord;
import io.cortexj.experiments.ExperimentStore;
import io.cortexj.experiments.RetentionPolicy;
import io.cortexj.meta.ModelIdentity;
import io.cortexj.provenance.ProvenanceManifest;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * Filesystem experiment store: one directory per run with
 * {@code manifest.properties}, {@code metrics.properties} and an
 * {@code artifacts/} folder. Artifacts are copied, never moved.
 * Repeated file names receive a numeric prefix, starting at 2-. Reads
 * verify the complete v2 artifact inventory and hashes. Legacy v1 runs
 * are read-only because their files cannot be verified.
 */
public final class LocalExperimentStore implements ExperimentStore {

    private final Path root;

    public LocalExperimentStore(Path root) {
        if (root == null) {
            throw new IllegalArgumentException("store root must not be null");
        }
        this.root = root;
    }

    public Path root() {
        return root;
    }

    @Override
    public Experiment start(String name, Long seed, String datasetFingerprint,
                            ModelIdentity model, String backend) {
        if (name == null || name.isBlank() || model == null) throw new IllegalArgumentException("Missing run identity");
        String id = "run-" + System.nanoTime() + "-"
                + java.util.UUID.randomUUID().toString().substring(0, 8);
        Path runDirectory = root.resolve(".pending-" + id);
        try {
            Files.createDirectories(root);
            Files.createDirectory(runDirectory);
            Files.createDirectory(runDirectory.resolve("artifacts"));
        } catch (IOException e) {
            throw new UncheckedIOException("cannot create run directory: " + runDirectory, e);
        }
        ProvenanceManifest manifest = ProvenanceManifest.builder()
                .producer("cortexj-experiments")
                .model(model)
                .datasetFingerprint(datasetFingerprint)
                .jdk(java.lang.System.getProperty("java.vendor") + " "
                        + java.lang.System.getProperty("java.version"))
                .osArch(osArch())
                .backend(backend)
                .platformVersion(platformVersion())
                .hardware(System.getProperty("os.arch"))
                .createdAtMillis(System.currentTimeMillis())
                .build();
        return new LocalExperiment(id, name, runDirectory, manifest, seed);
    }

    @Override
    public List<ExperimentRecord> list() {
        List<ExperimentRecord> records = new ArrayList<ExperimentRecord>();
        if (Files.notExists(root)) return List.of();
        try (var stream = Files.list(root)) {
            for (Path child : stream.filter(Files::isDirectory).sorted().toList()) {
                // audit 2026-10-10 (SpotBugs NP): getFileName() is null for
                // root paths - skip rather than dereference
                java.nio.file.Path name = child.getFileName();
                if (name == null || !name.toString().startsWith("run-") || Files.isSymbolicLink(child)) {
                    continue;
                }
                ExperimentRecord record = read(name.toString());
                if (record != null) {
                    records.add(record);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("cannot list experiments under " + root, e);
        }
        return Collections.unmodifiableList(records);
    }

    @Override
    public ExperimentRecord get(String id) {
        return read(id);
    }

    private ExperimentRecord read(String id) {
        Path runDirectory = runDirectory(id);
        if (!Files.isDirectory(runDirectory, LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(runDirectory.resolve("manifest.properties"), LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        Properties manifest = load(runDirectory.resolve("manifest.properties"));
        String version = ProvenanceManifest.readableVersion(manifest.getProperty("schemaVersion"));
        int schemaVersion = Integer.parseInt(version);
        if (schemaVersion == ExperimentRecord.CURRENT_SCHEMA_VERSION
                && (!id.equals(manifest.getProperty("run.id"))
                || !Files.isRegularFile(runDirectory.resolve("metrics.properties"), LinkOption.NOFOLLOW_LINKS))) {
            throw new IllegalStateException("Invalid experiment identity: " + id);
        }
        Properties metrics = load(runDirectory.resolve("metrics.properties"));
        Map<String, String> hashes = stringMap(manifest, "checksum.");
        List<String> artifacts = new ArrayList<String>();
        Path artifactsDirectory = runDirectory.resolve("artifacts");
        if (!Files.isDirectory(artifactsDirectory, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("Invalid artifacts directory: " + id);
        }
        try (var stream = Files.list(artifactsDirectory)) {
            for (Path artifact : stream.sorted().toList()) {
                if (!Files.isRegularFile(artifact, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IllegalStateException("Invalid artifact: " + id);
                }
                if (schemaVersion >= 2 && !checksum(artifact).equals(hashes.get(String.valueOf(artifact.getFileName())))) {
                    throw new IllegalStateException("Modified or untracked artifact in " + id);
                }
                artifacts.add(artifact.toAbsolutePath().toString());
            }
        } catch (IOException e) {
            throw new UncheckedIOException("cannot list artifacts under " + artifactsDirectory, e);
        }
        if (schemaVersion >= 2 && hashes.size() != artifacts.size()) {
            throw new IllegalStateException("Missing artifacts for " + id);
        }
        Map<String, String> parameters = stringMap(manifest, "parameter.");
        ProvenanceManifest.Builder provenance = ProvenanceManifest.builder().schemaVersion(version)
                .model(ModelIdentity.of(manifest.getProperty("model.id", ""),
                                manifest.getProperty("model.revision")))
                .datasetFingerprint(manifest.getProperty("datasetFingerprint", ""))
                .producer(manifest.getProperty("producer", ""))
                .platformVersion(manifest.getProperty("platformVersion", ""))
                .jdk(manifest.getProperty("jdk", ""))
                .osArch(manifest.getProperty("osArch", ""))
                .backend(manifest.getProperty("backend", ""))
                .hardware(manifest.getProperty("hardware", ""))
                .createdAtMillis(Long.parseLong(manifest.getProperty("createdAtMillis", "0")));
        parameters.forEach(provenance::parameter);
        stringMap(manifest, "seed.").forEach((key, value) -> provenance.seed(key, Long.parseLong(value)));
        hashes.forEach(provenance::checksum);
        stringMap(manifest, "parent.").values().forEach(provenance::parentArtifact);
        return new ExperimentRecord(
                schemaVersion,
                id,
                manifest.getProperty("name", ""),
                parameters,
                stringMap(metrics, null),
                artifacts,
                manifest.getProperty("datasetFingerprint", ""),
                manifest.getProperty("jdk", ""),
                manifest.getProperty("osArch", ""),
                manifest.getProperty("backend", ""),
                manifest.getProperty("hardware", ""),
                provenance.build());
    }

    /** Count and age apply only to committed, unpinned runs. No automatic cleanup. */
    public synchronized int applyRetention(RetentionPolicy policy) {
        if (policy == null) throw new IllegalArgumentException("policy must not be null");
        if (policy.maxRuns() == 0 && policy.maxAgeMillis() == 0) return 0;
        List<ExperimentRecord> runs = new ArrayList<>();
        for (ExperimentRecord run : list()) {
            if (!pinned(run)) runs.add(run);
        }
        runs.sort(java.util.Comparator.comparingLong((ExperimentRecord r) -> r.provenance().createdAtMillis())
                .thenComparing(ExperimentRecord::id));
        long now = System.currentTimeMillis();
        List<String> candidates = new ArrayList<>();
        for (ExperimentRecord run : runs) {
            boolean expired = policy.maxAgeMillis() > 0
                    && run.provenance().createdAtMillis() < now - policy.maxAgeMillis();
            boolean excess = policy.maxRuns() > 0 && runs.size() - candidates.size() > policy.maxRuns();
            if (expired || excess) {
                checkOwned(run);
                candidates.add(run.id());
            }
        }
        int deleted = 0;
        for (String id : candidates) if (delete(id)) deleted++;
        return deleted;
    }

    private static boolean pinned(ExperimentRecord run) {
        return Boolean.parseBoolean(run.parameters().get("retention.keep"));
    }

    private void checkOwned(ExperimentRecord run) {
        Path dir = runDirectory(run.id());
        if (!run.id().matches("run--?[0-9]+-[0-9a-f]{8}") || pinned(run)
                || !"cortexj-experiments".equals(run.provenance().producer())
                || run.provenance().createdAtMillis() <= 0 || Files.isSymbolicLink(dir)
                || !Files.isRegularFile(dir.resolve("metrics.properties"), LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("Refusing to remove unverified or protected run " + run.id());
        }
        // A v1 directory has neither a bound run id nor an authoritative inventory.
        if (run.schemaVersion() == 1) {
            throw new IllegalStateException("Refusing to delete legacy run " + run.id());
        }
        try (var entries = Files.list(dir)) {
            if (entries.anyMatch(path -> Files.isSymbolicLink(path)
                    || !List.of("manifest.properties", "metrics.properties", "artifacts")
                            .contains(String.valueOf(path.getFileName())))) {
                throw new IllegalStateException("Unexpected files in run " + run.id());
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public synchronized boolean delete(String id) {
        ExperimentRecord record = read(id);
        if (record == null) return false;
        checkOwned(record);
        Path dir = runDirectory(id);
        Path retired = root.resolve(".retired-" + java.util.UUID.randomUUID());
        try {
            // Detach the entire run before cleanup so readers never see a half-deleted manifest.
            Files.move(dir, retired, StandardCopyOption.ATOMIC_MOVE);
            try (var paths = Files.walk(retired)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            }
            return true;
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot delete experiment " + id, e);
        }
    }

    private static Map<String, String> stringMap(Properties properties, String prefix) {
        Map<String, String> map = new LinkedHashMap<String, String>();
        for (String key : properties.stringPropertyNames()) {
            if (prefix == null) {
                map.put(key, properties.getProperty(key));
            } else if (key.startsWith(prefix)) {
                map.put(key.substring(prefix.length()), properties.getProperty(key));
            }
        }
        return map;
    }

    private static Properties load(Path file) {
        Properties properties = new Properties();
        if (Files.isSymbolicLink(file)) throw new IllegalStateException("Linked metadata is not allowed");
        if (!Files.isRegularFile(file)) {
            return properties;
        }
        try (InputStream input = Files.newInputStream(file)) {
            properties.load(input);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + file, e);
        }
        return properties;
    }

    private static String osArch() {
        return java.lang.System.getProperty("os.name", "unknown").toLowerCase()
                + "-" + java.lang.System.getProperty("os.arch", "unknown");
    }

    // The store and Runtime can be upgraded independently. Read the API
    // supplying the lock types, including older JARs with only Maven metadata.
    private static String platformVersion() {
        Class<?> api = io.cortexj.CortexJ.class;
        for (String resource : List.of("runtime.properties",
                "/META-INF/maven/io.cortexj/cortexj-api/pom.properties")) {
            try (InputStream in = api.getResourceAsStream(resource)) {
                if (in == null) continue;
                Properties properties = new Properties();
                properties.load(in);
                String version = properties.getProperty("version");
                if (version != null && !version.isBlank() && !version.contains("${")) return version;
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            }
        }
        throw new IllegalStateException("Cannot determine the loaded cortexj-api version");
    }

    private static String checksum(Path path) throws IOException {
        try (InputStream in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            int count;
            while ((count = in.read(buffer)) >= 0) digest.update(buffer, 0, count);
            return "sha256:" + java.util.HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private Path runDirectory(String id) {
        if (id == null || id.isEmpty() || id.equals(".") || id.contains("..") || id.contains("/") || id.contains("\\")) {
            throw new IllegalArgumentException("invalid experiment id: " + id);
        }
        Path normalizedRoot = root.toAbsolutePath().normalize();
        Path resolved = normalizedRoot.resolve(id).normalize();
        if (!resolved.startsWith(normalizedRoot)) {
            throw new IllegalArgumentException("experiment id escapes store root: " + id);
        }
        return root.resolve(id);
    }

    private static final class LocalExperiment implements Experiment {

        private final String id;
        private final String name;
        private final Path runDirectory;
        private final ProvenanceManifest manifest;
        private final Map<String, String> parameters = new LinkedHashMap<String, String>();
        private final Map<String, String> metrics = new LinkedHashMap<String, String>();
        private final Long seed;
        private boolean closed;

        LocalExperiment(String id, String name, Path runDirectory, ProvenanceManifest manifest, Long seed) {
            this.seed = seed;
            this.id = id;
            this.name = name;
            this.runDirectory = runDirectory;
            this.manifest = manifest;
        }

        @Override
        public String id() {
            return id;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public void parameter(String key, String value) {
            requireOpen();
            if (key != null && value != null) {
                parameters.put(key, value);
            }
        }

        @Override
        public void metric(String key, String value) {
            requireOpen();
            if (key != null && value != null) {
                metrics.put(key, value);
            }
        }

        @Override
        public void artifact(Path artifact) {
            requireOpen();
            try {
                copyArtifact(artifact);
            } catch (RuntimeException failure) {
                discardAfterFailure(failure);
                throw failure;
            }
        }

        private void copyArtifact(Path source) {
            Path fileName = source == null ? null : source.getFileName();
            if (fileName == null || !Files.isRegularFile(source)) {
                throw new IllegalArgumentException("artifact must be an existing file: " + source);
            }
            String name = fileName.toString();
            Path copies = runDirectory.resolve("artifacts");
            for (int index = 1; ; index++) {
                Path target = copies.resolve(index == 1 ? name : index + "-" + name);
                try {
                    Files.copy(source, target);
                    return;
                } catch (FileAlreadyExistsException collision) {
                    // Also handles case aliases and names already carrying a numeric prefix.
                } catch (IOException failure) {
                    throw new UncheckedIOException("Cannot copy artifact into " + target, failure);
                }
            }
        }

        @Override
        public ModelIdentity model() {
            return manifest.model();
        }

        @Override
        public String datasetFingerprint() {
            return manifest.datasetFingerprint();
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            try {
                commit();
            } catch (RuntimeException failure) {
                discardAfterFailure(failure);
                throw failure;
            }
        }

        private void discardAfterFailure(RuntimeException failure) {
            try {
                abort();
            } catch (IOException | RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
        }

        private void commit() {
            Properties manifestProperties = new Properties();
            manifestProperties.setProperty("schemaVersion", String.valueOf(ExperimentRecord.CURRENT_SCHEMA_VERSION));
            manifestProperties.setProperty("run.id", id);
            if (seed != null) manifestProperties.setProperty("seed.seed", seed.toString());
            manifestProperties.setProperty("name", name);
            manifestProperties.setProperty("producer", manifest.producer());
            manifestProperties.setProperty("model.id", manifest.model().id());
            if (manifest.model().revision() != null) {
                manifestProperties.setProperty("model.revision", manifest.model().revision());
            }
            manifestProperties.setProperty("datasetFingerprint", manifest.datasetFingerprint());
            manifestProperties.setProperty("platformVersion", manifest.platformVersion());
            manifestProperties.setProperty("jdk", manifest.jdk());
            manifestProperties.setProperty("osArch", manifest.osArch());
            manifestProperties.setProperty("backend", manifest.backend());
            manifestProperties.setProperty("hardware", parameters.getOrDefault("cortexj.accelerator", manifest.hardware()));
            for (Map.Entry<String, Long> seed : manifest.seeds().entrySet()) {
                manifestProperties.setProperty("seed." + seed.getKey(),
                        String.valueOf(seed.getValue()));
            }
            for (Map.Entry<String, String> parameter : parameters.entrySet()) {
                manifestProperties.setProperty("parameter." + parameter.getKey(),
                        parameter.getValue());
            }
            manifestProperties.setProperty("createdAtMillis",
                    String.valueOf(manifest.createdAtMillis()));
            try (var paths = Files.list(runDirectory.resolve("artifacts"))) {
                for (Path artifact : paths.toList()) {
                    manifestProperties.setProperty("checksum." + artifact.getFileName(), checksum(artifact));
                }
                try (OutputStream output = Files.newOutputStream(runDirectory.resolve("manifest.properties"))) {
                    manifestProperties.store(output, "cortexj experiment manifest");
                }
            } catch (IOException e) {
                throw new UncheckedIOException("cannot write manifest", e);
            }
            Properties metricProperties = new Properties();
            for (Map.Entry<String, String> metric : metrics.entrySet()) {
                metricProperties.setProperty(metric.getKey(), metric.getValue());
            }
            try (OutputStream output = Files.newOutputStream(
                    runDirectory.resolve("metrics.properties"))) {
                metricProperties.store(output, "cortexj experiment metrics");
            } catch (IOException e) {
                throw new UncheckedIOException("cannot write metrics", e);
            }
            try {
                Files.move(runDirectory, runDirectory.resolveSibling(id), StandardCopyOption.ATOMIC_MOVE);
                closed = true;
            } catch (IOException ex) {
                throw new UncheckedIOException("Cannot commit experiment", ex);
            }
        }

        @Override
        public void abort() throws IOException {
            if (closed) return;
            // Even a cleanup error must never turn a later close into a commit.
            closed = true;
            try (var paths = Files.walk(runDirectory)) {
                for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }

        private void requireOpen() {
            if (closed) {
                throw new IllegalStateException("experiment is closed: " + id);
            }
        }
    }
}
