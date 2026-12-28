package io.cortexj.research;

import io.cortexj.experiments.local.LocalExperimentStore;
import io.cortexj.meta.ModelIdentity;
import io.cortexj.model.TrustPolicy;
import io.cortexj.tensor.StateDictCodec;
import io.cortexj.train.TrainingCheckpoint;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class ResearchWorkflowTest extends CardStoreContract {
    @Override
    CardStore open(Path root) {
        return new FileCardStore(root);
    }

    @Test
    void tensorCodecReadsTrainingState(@TempDir Path dir) throws Exception {
        Path path = dir.resolve("state");
        var state = new TrainingCheckpoint(2, Long.MAX_VALUE, Long.MIN_VALUE, 0.125,
                new double[]{-0.0, 2}, new double[]{0.1, 0.2}, new double[]{3, 4});
        state.save(path);
        var entries = StateDictCodec.loadEntries(path);
        assertArrayEquals(state.weights(), entries.get("weights").values());
        assertArrayEquals(state.optimizerM(), entries.get("adam.m").values());
        assertArrayEquals(state.optimizerV(), entries.get("adam.v").values());
        StateDictCodec.saveEntries(entries, path);
        assertEquals(Long.MAX_VALUE, TrainingCheckpoint.load(path).step());
        assertEquals(Long.MIN_VALUE, TrainingCheckpoint.load(path).seed());
    }

    // Produced by ResearchTrackContractTest on 68b0471 before the v2 writer.
    @Test
    void legacyIntegrityDoesNotEstablishAttribution(@TempDir Path root) throws Exception {
        var archive = root.resolve("legacy.zip");
        try (var input = getClass().getResourceAsStream("/cards/archive-v1.fixture")) {
            Files.copy(input, archive);
        }
        var loaded = ExperimentBundleExporter.load(archive);
        assertEquals(1, loaded.run().version());
        assertTrue(ExperimentBundleExporter.verify(archive));
        assertThrows(IOException.class, loaded::experimentCard);
        var m = io.cortexj.provenance.ProvenanceManifest.builder()
                .model(loaded.modelCard().identity()).datasetFingerprint(loaded.datasetCard().fingerprint())
                .backend("reference").jdk("21").osArch("arm64").build();
        var trusted = new io.cortexj.experiments.ExperimentRecord("test", "demo", Map.of(), Map.of(),
                List.of(), m.datasetFingerprint(), m.jdk(), m.osArch(), m.backend(), m.hardware(), m);
        assertFalse(ExperimentBundleExporter.verify(archive, trusted));
    }

    @Test
    void benchmarkCaptureAndPortableReplay(@TempDir Path dir) throws Exception {
        var identity = ModelIdentity.of("scalar", "rev1");
        Path input = Files.writeString(dir.resolve("input.txt"), "2");
        String fingerprint = "sha256:" + io.cortexj.train.TrainingContracts.sha256(input);
        var store = new LocalExperimentStore(dir.resolve("experiments"));
        String id;
        try (var run = store.start("scalar-square", 42L, fingerprint, identity, "java-reference")) {
            id = run.id();
            run.parameter("power", "2");
            run.artifact(input);
            long start = System.nanoTime();
            double result = Math.pow(Double.parseDouble(Files.readString(input)), 2);
            run.metric("elapsed.ns", Long.toString(System.nanoTime() - start));
            run.metric("result", Double.toString(result));
        }
        var record = store.get(id);
        var manifest = record.provenance();
        var link = new Cards.RunLink(id, identity.revision(), fingerprint);
        var citation = new Cards.Citation(List.of("CortexJ"), "Scalar benchmark", 2026, "Demo", "");
        var model = new Cards.ModelCard(identity, "benchmark", "scalar only", "MIT", citation, link);
        var dataset = new Cards.DatasetCard(fingerprint, "synthetic", 1, "MIT", null, link);
        var bundle = Cards.ExperimentBundle.recorded(record, model, dataset);
        Path archive = dir.resolve("run.zip");
        var payload = Map.of("input.txt", input);
        var wrong = new Cards.RunLink("absent-run", identity.revision(), fingerprint);
        assertNull(store.get(wrong.runId()));
        var wrongModel = new Cards.ModelCard(identity, "benchmark", "", "", null, wrong);
        var wrongData = new Cards.DatasetCard(fingerprint, "synthetic", 1, "", null, wrong);
        var forged = Cards.ExperimentBundle.recorded(record, wrongModel, wrongData);
        assertThrows(IOException.class, () -> ExperimentBundleExporter.export(forged, archive, payload));
        var unbound = new Cards.ExperimentBundle(manifest, model, dataset, manifest.checksums());
        assertThrows(IOException.class, () -> ExperimentBundleExporter.export(unbound, archive, payload, record.metrics()));
        var changed = record.metrics();
        changed.put("result", "999");
        assertThrows(IOException.class, () -> ExperimentBundleExporter.export(bundle, archive, payload, changed));
        assertFalse(Files.exists(archive));
        ExperimentBundleExporter.export(bundle, archive, payload);
        assertTrue(ExperimentBundleExporter.verify(archive, record));
        assertFalse(ExperimentBundleExporter.verify(archive, store.get(wrong.runId())));
        var other = new io.cortexj.experiments.ExperimentRecord(id, record.name(), record.parameters(), changed,
                record.artifacts(), fingerprint, record.jdk(), record.osArch(), record.backend(), record.hardware(), manifest);
        assertFalse(ExperimentBundleExporter.verify(archive, other));
        Files.delete(input);
        var restored = ExperimentBundleExporter.load(archive);
        var experiment = restored.experimentCard();
        assertEquals(record.metrics(), experiment.metrics());
        var markdown = BibTeXRenderer.toMarkdown(experiment);
        assertTrue(markdown.contains("**result:** 4.0"));
        assertTrue(markdown.contains("**elapsed.ns:** " + record.metrics().get("elapsed.ns")));
        assertTrue(markdown.contains("**Backend:** java-reference"));
        assertTrue(markdown.contains("**Run:** " + id));
        assertEquals(id, restored.run().link().runId());
        assertEquals(record.metrics(), restored.run().metrics());
        assertEquals(record.parameters(), restored.run().parameters());
        assertEquals(manifest.seeds(), restored.run().seeds());
        assertEquals(link, restored.modelCard().link());
        assertTrue(BibTeXRenderer.toMarkdown(restored.modelCard()).contains("Scalar benchmark"));
        assertTrue(BibTeXRenderer.toMarkdown(restored.modelCard()).contains(id));
        assertEquals(link, restored.datasetCard().link());
        double value = Double.parseDouble(new String(restored.artifact("input.txt"), java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(Double.parseDouble(restored.run().metrics().get("result")),
                Math.pow(value, Double.parseDouble(restored.run().parameters().get("power"))));
        try (var zip = FileSystems.newFileSystem(archive)) {
            var index = zip.getPath("/checksums.sha256");
            Files.writeString(index, Files.readAllLines(index).get(0) + "\n");
        }
        assertFalse(ExperimentBundleExporter.verify(archive));
        assertThrows(IOException.class, () -> ExperimentBundleExporter.load(archive));
    }

    @Test
    void rejectsUnknownSchemaAndUnsafeMarkup(@TempDir Path dir) throws Exception {
        var store = open(dir);
        var citation = new Cards.Citation(List.of("A"), "x} & {y", 2026, "", "");
        var card = new Cards.ModelCard(ModelIdentity.of("demo", "1"), "<img>\n#x", "", "", citation);
        store.saveModelCard("demo", card);
        Path file;
        try (var files = Files.list(dir.resolve("models"))) {
            file = files.findFirst().orElseThrow();
        }
        Files.writeString(file, Files.readString(file).replace("\"schemaVersion\":1", "\"schemaVersion\":2"));
        assertThrows(IOException.class, () -> store.findModelCard("demo"));
        assertFalse(BibTeXRenderer.toMarkdown(card).contains("<img>"));
        assertEquals("@misc{cortexj,\n  author = {A},\n  title = {{x\\} \\& \\{y}},\n  year = {2026},\n}\n",
                BibTeXRenderer.toBibTeX("!", citation));
    }

    @Test
    void rejectsLinks(@TempDir Path dir) throws Exception {
        org.junit.jupiter.api.Assumptions.assumeFalse(System.getProperty("os.name").startsWith("Windows"));
        Path root = Files.createDirectory(dir.resolve("store"));
        Files.createSymbolicLink(root.resolve("models"), dir);
        var store = open(root);
        assertThrows(IOException.class, store::listModelCardIds);
        assertThrows(IOException.class, () -> store.findModelCard("demo"));
    }

    private record Defaults(TrustPolicy trust, boolean offline, boolean remote, String base,
                            String proxy, String nativePath, List<?> repositories, List<?> providers) {
        static Defaults fresh() {
            var builder = io.cortexj.CortexJ.builder();
            return new Defaults(builder.trustPolicy(), builder.isOffline(), builder.isRemoteRuntimeAllowed(),
                    builder.remoteBaseUrl(), builder.proxyHost(), System.getProperty("java.library.path"),
                    List.copyOf(builder.repositoryProviders()), List.copyOf(builder.runtimeProviders()));
        }
    }

    @Test
    void isolationCannotChangeRuntimeDefaults() {
        var before = Defaults.fresh();
        var runtime = io.cortexj.CortexJ.builder().trustPolicy(TrustPolicy.TRUSTED_ONLY).allowRemoteRuntime(false);
        String nativePath = System.getProperty("java.library.path");
        var repositories = runtime.repositoryProviders();
        var providers = runtime.runtimeProviders();
        for (var worker : ContainerIsolationProfile.Worker.values()) {
            assertThrows(IllegalArgumentException.class,
                    () -> ContainerIsolationProfile.startUntrusted(worker, null, "local"));
        }
        for (String user : List.of("root:0", "00", "0:1000", "1000:0", "user", "1:-1")) {
            assertThrows(IllegalArgumentException.class, () -> profile(user, true, 1));
        }
        assertThrows(IllegalArgumentException.class, () -> profile("1", false, 1));
        assertThrows(IllegalArgumentException.class, () -> profile("1", true, Double.NaN));
        for (var profile : List.of(ContainerIsolationProfile.strict(), ContainerIsolationProfile.standard(),
                ContainerIsolationProfile.networkRestricted())) {
            assertThrows(IllegalArgumentException.class, () -> profile.toDockerArgs("--privileged", List.of()));
            assertTrue(profile.toDockerArgs("local", List.of("training")).containsAll(
                    List.of("--network=none", "--read-only", "--pull=never", "--cap-drop=ALL")));
        }
        assertEquals(TrustPolicy.TRUSTED_ONLY, runtime.trustPolicy());
        assertFalse(runtime.isRemoteRuntimeAllowed());
        assertEquals(nativePath, System.getProperty("java.library.path"));
        assertEquals(repositories, runtime.repositoryProviders());
        assertEquals(providers, runtime.runtimeProviders());
        assertEquals(before, Defaults.fresh());
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "cortexj.test.workerImage", matches = ".+")
    void workersPreserveFreshRuntimeDefaults() throws Exception {
        var before = Defaults.fresh();
        var strict = ContainerIsolationProfile.strict();
        for (var worker : ContainerIsolationProfile.Worker.values()) {
            for (boolean available : new boolean[]{true, false}) {
                String image = available ? System.getProperty("cortexj.test.workerImage")
                        : "cortexj-absent-" + java.util.UUID.randomUUID();
                Process process = ContainerIsolationProfile.startUntrusted(worker, strict, image);
                try {
                    try (var stdin = process.getOutputStream()) {
                        if (available) {
                            stdin.write("probe\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        }
                    }
                    assertTrue(process.waitFor(30, TimeUnit.SECONDS));
                    String output = new String(process.getInputStream().readAllBytes(),
                            java.nio.charset.StandardCharsets.UTF_8).trim();
                    if (available) {
                        assertEquals(0, process.exitValue(), () -> "worker failed: " + output);
                        assertEquals(worker.name().toLowerCase(java.util.Locale.ROOT) + "-isolated", output);
                    } else {
                        assertNotEquals(0, process.exitValue());
                        assertTrue(output.isEmpty());
                    }
                } finally {
                    process.destroyForcibly();
                }
                assertEquals(before, Defaults.fresh());
            }
        }
    }

    private static ContainerIsolationProfile profile(String user, boolean offline, double cpus) {
        return new ContainerIsolationProfile(ContainerIsolationProfile.Tier.STRICT, offline, true,
                user, 512, cpus, 32);
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "cortexj.test.image", matches = ".+")
    void liveOfflineContainer() throws Exception {
        var command = ContainerIsolationProfile.strict().toDockerArgs(System.getProperty("cortexj.test.image"),
                List.of("sh", "-ec", "test \"$(id -u)\" = 65534 && test ! -e /sys/class/net/eth0"
                        + " && grep -q '^NoNewPrivs:.*1' /proc/self/status"
                        + " && grep -q ' / [^ ]* ro,' /proc/mounts && test ! -w /usr"));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue(), new String(process.getInputStream().readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8));
        } finally {
            process.destroyForcibly();
        }
    }
}
