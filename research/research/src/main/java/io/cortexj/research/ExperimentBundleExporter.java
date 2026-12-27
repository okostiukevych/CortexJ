package io.cortexj.research;

import io.cortexj.provenance.ProvenanceManifest;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/** Bounded research archive. Verification never extracts or executes an entry. */
public final class ExperimentBundleExporter {
    private static final int MAX_BYTES = 32 * 1024 * 1024;
    private static final int MAX_ENTRIES = 256;
    private static final String INDEX = "checksums.sha256";
    private static final Set<String> REQUIRED = Set.of("manifest.json", "model-card.json",
            "dataset-card.json", "model-card.md", "dataset-card.md", "citations.bib");

    private ExperimentBundleExporter() {
    }

    public record Run(int version, String schema, String producer, String model, Cards.RunLink link,
                      String platform, String jdk, String os, String backend, String hardware,
                      long createdAtMillis, Map<String, String> parameters, Map<String, Long> seeds,
                      List<String> parents, Map<String, String> metrics, Map<String, String> artifacts) {
        public Run {
            if (version != 1 || !ProvenanceManifest.SCHEMA_VERSION.equals(schema) || link == null
                    || model == null || model.isBlank() || jdk == null || jdk.isBlank()
                    || os == null || os.isBlank() || backend == null || backend.isBlank()) {
                throw new IllegalArgumentException("incomplete or unknown experiment manifest");
            }
            parameters = Map.copyOf(parameters);
            seeds = Map.copyOf(seeds);
            parents = List.copyOf(parents);
            metrics = Map.copyOf(metrics);
            artifacts = Map.copyOf(artifacts);
        }
    }

    public static final class Loaded {
        private final Run run;
        private final Map<String, byte[]> entries;

        private Loaded(Run run, Map<String, byte[]> entries) {
            this.run = run;
            this.entries = Map.copyOf(entries);
        }

        public Run run() {
            return run;
        }

        public byte[] artifact(String name) {
            if (!run.artifacts().containsKey(name)) {
                throw new IllegalArgumentException("unknown artifact");
            }
            return entries.get("artifacts/" + name).clone();
        }

        public Cards.ModelCard modelCard() throws IOException {
            return CardJson.readModel(entries.get("model-card.json"));
        }

        public Cards.DatasetCard datasetCard() throws IOException {
            return CardJson.readDataset(entries.get("dataset-card.json"));
        }
    }

    public static Path export(Cards.ExperimentBundle bundle, Path archive) throws IOException {
        return export(bundle, archive, Map.of(), Map.of());
    }

    public static Path export(Cards.ExperimentBundle bundle, Path archive, Map<String, Path> artifacts,
                              Map<String, String> metrics) throws IOException {
        var model = bundle.modelCard();
        var dataset = bundle.datasetCard();
        var m = bundle.manifest();
        if (model == null || dataset == null || model.link() == null || !m.model().equals(model.identity())
                || !m.datasetFingerprint().equals(dataset.fingerprint())
                || !model.link().equals(dataset.link()) || !bundle.checksums().keySet().equals(artifacts.keySet())
                || !m.checksums().equals(bundle.checksums()) || artifacts.size() > MAX_ENTRIES - REQUIRED.size() - 1) {
            throw new IOException("bundle cards, artifact inventory and provenance must agree");
        }
        Run run = new Run(1, m.schemaVersion(), m.producer(), m.model().id(), model.link(), m.platformVersion(),
                m.jdk(), m.osArch(), m.backend(), m.hardware(), m.createdAtMillis(), m.parameters(), m.seeds(),
                m.parentArtifacts(), metrics, m.checksums());
        Map<String, byte[]> files = render(run, model, dataset);
        long remaining = MAX_BYTES;
        for (byte[] bytes : files.values()) {
            remaining -= bytes.length;
        }
        for (var artifact : artifacts.entrySet()) {
            String name = artifact.getKey();
            Path path = artifact.getValue();
            if (!valid(name) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || remaining < 0) {
                throw new IOException("invalid artifact");
            }
            try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                byte[] bytes = input.readNBytes((int) remaining + 1);
                if (bytes.length > remaining || !matches(bytes, run.artifacts().get(name))) {
                    throw new IOException("artifact size or checksum mismatch");
                }
                files.put("artifacts/" + name, bytes);
                remaining -= bytes.length;
            }
        }
        byte[] index = index(files);
        if (remaining < index.length) {
            throw new IOException("bundle exceeds 32 MiB");
        }
        files.put(INDEX, index);
        Path target = archive.toAbsolutePath();
        Path parent = target.getParent();
        if (parent == null) {
            throw new IOException("missing archive filename");
        }
        Files.createDirectories(parent);
        Path tmp = Files.createTempFile(parent, ".bundle-", ".zip");
        try {
            try (var out = new ZipOutputStream(Files.newOutputStream(tmp))) {
                for (var file : files.entrySet()) {
                    var entry = new ZipEntry(file.getKey());
                    entry.setTime(0);
                    out.putNextEntry(entry);
                    out.write(file.getValue());
                    out.closeEntry();
                }
            }
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return archive;
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static Map<String, byte[]> render(Run run, Cards.ModelCard model, Cards.DatasetCard dataset)
            throws IOException {
        Map<String, byte[]> files = new TreeMap<>();
        files.put("manifest.json", CardJson.encode(run));
        files.put("model-card.json", CardJson.render(model));
        files.put("dataset-card.json", CardJson.render(dataset));
        files.put("model-card.md", BibTeXRenderer.toMarkdown(model).getBytes(StandardCharsets.UTF_8));
        files.put("dataset-card.md", BibTeXRenderer.toMarkdown(dataset).getBytes(StandardCharsets.UTF_8));
        String bib = (model.citation() == null ? "" : BibTeXRenderer.toBibTeX("model", model.citation()))
                + (dataset.citation() == null ? "" : BibTeXRenderer.toBibTeX("dataset", dataset.citation()));
        files.put("citations.bib", bib.getBytes(StandardCharsets.UTF_8));
        return files;
    }

    public static Loaded load(Path archive) throws IOException {
        if (!Files.isRegularFile(archive, LinkOption.NOFOLLOW_LINKS) || Files.size(archive) > MAX_BYTES + 1048576) {
            throw new IOException("expected bounded ZIP file");
        }
        Map<String, byte[]> files = new TreeMap<>();
        try (var zip = new ZipFile(archive.toFile())) {
            if (zip.size() > MAX_ENTRIES) {
                throw new IOException("too many entries");
            }
            int remaining = MAX_BYTES;
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                String name = entry.getName();
                if (files.containsKey(name) || !(REQUIRED.contains(name) || INDEX.equals(name)
                        || (name.startsWith("artifacts/") && valid(name.substring(10))))) {
                    throw new IOException("unexpected or duplicate archive member");
                }
                try (var input = zip.getInputStream(entry)) {
                    byte[] bytes = input.readNBytes(remaining + 1);
                    if (bytes.length > remaining || bytes.length != entry.getSize()) {
                        throw new IOException("invalid member size");
                    }
                    remaining -= bytes.length;
                    files.put(name, bytes);
                }
            }
        }
        byte[] expected = files.remove(INDEX);
        if (!files.keySet().containsAll(REQUIRED) || !java.util.Arrays.equals(expected, index(files))) {
            throw new IOException("incomplete or corrupt bundle");
        }
        Run run = CardJson.decode(files.get("manifest.json"), Run.class);
        Loaded loaded = new Loaded(run, files);
        var model = loaded.modelCard();
        var dataset = loaded.datasetCard();
        if (!run.link().equals(model.link()) || !run.link().equals(dataset.link())
                || !run.model().equals(model.identity().id()) || files.size() != REQUIRED.size() + run.artifacts().size()) {
            throw new IOException("run identity or inventory mismatch");
        }
        for (var digest : run.artifacts().entrySet()) {
            byte[] bytes = files.get("artifacts/" + digest.getKey());
            if (bytes == null || !matches(bytes, digest.getValue())) {
                throw new IOException("missing or corrupt artifact");
            }
        }
        for (var entry : render(run, model, dataset).entrySet()) {
            if (!java.util.Arrays.equals(files.get(entry.getKey()), entry.getValue())) {
                throw new IOException("noncanonical bundle member " + entry.getKey());
            }
        }
        return loaded;
    }

    public static boolean verify(Path archive) throws IOException {
        if (archive == null) {
            return false;
        }
        try {
            load(archive);
            return true;
        } catch (IOException | IllegalArgumentException invalid) {
            return false;
        }
    }

    private static boolean valid(String name) {
        return name.matches("[A-Za-z0-9_-][A-Za-z0-9._-]{0,119}");
    }

    private static byte[] index(Map<String, byte[]> files) {
        StringBuilder text = new StringBuilder();
        files.forEach((name, data) -> text.append(sha256(data)).append("  ").append(name).append('\n'));
        return text.toString().getBytes(StandardCharsets.US_ASCII);
    }

    private static boolean matches(byte[] bytes, String digest) {
        String actual = sha256(bytes);
        return actual.equals(digest) || ("sha256:" + actual).equals(digest);
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
