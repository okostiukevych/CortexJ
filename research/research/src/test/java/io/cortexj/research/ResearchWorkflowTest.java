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
        var bundle = new Cards.ExperimentBundle(manifest, model, dataset, manifest.checksums());
        Path archive = dir.resolve("run.zip");
        ExperimentBundleExporter.export(bundle, archive, Map.of("input.txt", input), record.metrics());
        Files.delete(input);
        var restored = ExperimentBundleExporter.load(archive);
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
        Path file = dir.resolve("models/demo.json");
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

    @Test
    void isolationCannotChangeRuntimeDefaults() {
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
