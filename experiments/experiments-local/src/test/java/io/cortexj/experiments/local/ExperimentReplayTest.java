package io.cortexj.experiments.local;

import io.cortexj.experiments.ExperimentAutoCapture;
import io.cortexj.experiments.ExperimentRecord;
import io.cortexj.meta.ModelIdentity;
import io.cortexj.planner.ModelLockfile;
import io.cortexj.provenance.ProvenanceManifest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ExperimentReplayTest {
    @TempDir Path root;

    @Test
    void replayRequiresCompleteImmutableInputsAndUnambiguousSeed() throws Exception {
        var store = new LocalExperimentStore(root);
        for (String[] inputs : List.of(new String[]{"main", "fp", "cpu"},
                new String[]{" Latest ", "fp", "cpu"}, new String[]{"r", "", "cpu"},
                new String[]{"r", "fp", ""}, new String[]{"r", " unknown ", "cpu"})) {
            var partial = store.start("trial", 3L, inputs[1], ModelIdentity.of("m", inputs[0]), inputs[2]);
            partial.close();
            assertThrows(IllegalArgumentException.class,
                    () -> ExperimentAutoCapture.rerunDescriptorOf(store.get(partial.id())));
        }
        var captured = ExperimentAutoCapture.capture(store, "trial", 0L, "fp",
                ModelIdentity.of("m", "r"), "cpu", Map.of("lr", "1"), Map.of());
        assertEquals(0L, ExperimentAutoCapture.rerunDescriptorOf(captured).seed());
        var legacy = manifest("1", 0L);
        assertThrows(IllegalArgumentException.class,
                () -> ExperimentAutoCapture.rerunDescriptorOf(record(1, "fp", "cpu", Map.of(), legacy)));
        assertEquals(7L, ExperimentAutoCapture.rerunDescriptorOf(
                record(1, "fp", "cpu", Map.of(), manifest("1", 7L))).seed());
    }

    private static ProvenanceManifest manifest(String version, long seed) {
        return ProvenanceManifest.builder().schemaVersion(version).model(ModelIdentity.of("m", "rev"))
                .datasetFingerprint("fp").backend("cpu").seed("seed", seed).build();
    }

    private static ExperimentRecord record(int schema, String fp, String backend, Map<String, String> params,
                                           ProvenanceManifest provenance) {
        return new ExperimentRecord(schema, "id", "run", params, Map.of(), List.of(), fp,
                "", "", backend, "", provenance);
    }

    @Test
    void replayRejectsMissingOrContradictoryProvenance() {
        var p = manifest("2", 42L);
        var conflicting = ProvenanceManifest.builder().model(p.model()).datasetFingerprint("fp")
                .backend("cpu").seed("seed", 42L).parameter("cortexj.seed", "43").build();
        for (var r : List.of(record(2, "fp", "cpu", Map.of(), null),
                record(1, "fp", "cpu", Map.of(), p),
                record(2, "other", "cpu", Map.of(), p),
                record(2, "fp", "gpu", Map.of(), p),
                record(2, "fp", "cpu", Map.of("lr", "1"), p),
                record(2, "fp", "cpu", conflicting.parameters(), conflicting))) {
            assertThrows(IllegalArgumentException.class, () -> ExperimentAutoCapture.rerunDescriptorOf(r));
        }
    }

    @Test
    void legacyTrainingIdentityIsNeverInferredFromTheRun() throws Exception {
        var store = new LocalExperimentStore(root);
        var model = ModelIdentity.of("org/model-A", "r123");
        // Train 1.0.4 emitted a schema and revision but no model ID.
        var legacy = Map.of("training.schema", "2", "training.revision", "r123",
                "training.dataset", "fp", "training.backend", "cpu", "seed.training.0", "42");
        var run = store.start("trial", 42L, "fp", model, "cpu");
        try (run) {
            legacy.forEach(run::parameter);
        }
        var saved = store.get(run.id());
        assertThrows(IllegalArgumentException.class, () -> ExperimentAutoCapture.rerunDescriptorOf(saved));
        assertEquals(legacy, store.get(run.id()).parameters());
        var values = new java.util.HashMap<>(legacy);
        values.put("training.model", "org/model-B");
        assertThrows(IllegalArgumentException.class, () -> ExperimentAutoCapture.capture(store,
                "trial", 42L, "fp", model, "cpu", values, Map.of()));
        values.put("training.model", model.id());
        values.remove("training.revision");
        assertThrows(IllegalArgumentException.class, () -> ExperimentAutoCapture.capture(store,
                "trial", 42L, "fp", model, "cpu", values, Map.of()));
        assertEquals(1, store.list().size());
    }

    @Test
    void namedSeedsSurviveReplayAcrossBothSchemas() throws Exception {
        var store = new LocalExperimentStore(root);
        for (int schema : List.of(1, 2)) {
            for (long shuffle : List.of(7L, 8L)) {
                String id = "run-" + schema + "-" + shuffle;
                Path dir = root.resolve(id);
                Files.createDirectories(dir.resolve("artifacts"));
                Files.createFile(dir.resolve("metrics.properties"));
                Path manifest = dir.resolve("manifest.properties");
                String body = "schemaVersion=" + schema + "\n" + (schema == 2 ? "run.id=" + id + "\n" : "")
                        + "name=trial\nmodel.id=m\nmodel.revision=r\ndatasetFingerprint=fp\nbackend=cpu\n"
                        + "seed.seed=42\nseed.shuffle=" + shuffle + "\nseed.loader.worker=-1\nparameter.lr=1\n";
                Files.writeString(manifest, body);
                var record = store.get(id);
                var replay = ExperimentAutoCapture.rerunDescriptorOf(record);
                assertEquals(42L, replay.seed());
                assertEquals(Map.of("lr", "1", "seed.shuffle", Long.toString(shuffle),
                        "seed.loader.worker", "-1"), replay.parameters());
                assertEquals(Map.of("lr", "1"), record.parameters());
                assertEquals(body, Files.readString(manifest));
            }
        }
    }

    @Test
    void conflictingSeedSourcesRefuseReplay() {
        for (String key : List.of("shuffle", "training.0", "seed")) {
            var builder = ProvenanceManifest.builder().model(ModelIdentity.of("m", "r"))
                    .datasetFingerprint("fp").backend("cpu").seed("seed", 42L);
            if (!key.equals("seed")) builder.seed(key, 7L);
            if (!key.equals("training.0")) builder.parameter("seed." + key, "8");
            var provenance = builder.build();
            var saved = record(2, "fp", "cpu", provenance.parameters(), provenance);
            assertThrows(IllegalArgumentException.class, () -> ExperimentAutoCapture.rerunDescriptorOf(saved), key);
        }
        var same = ProvenanceManifest.builder().model(ModelIdentity.of("m", "r"))
                .datasetFingerprint("fp").backend("cpu").seed("seed", 42L)
                .seed("shuffle", 0L).parameter("seed.shuffle", "0").build();
        assertEquals(Map.of("seed.shuffle", "0"), ExperimentAutoCapture.rerunDescriptorOf(
                record(2, "fp", "cpu", same.parameters(), same)).parameters());
    }

    private static ModelLockfile lock(String schema, String revision) {
        return ModelLockfile.builder("m").schemaVersion(schema).revision(revision)
                .runtimeId("cpu").runtimeVersion("7").platformVersion("1").build();
    }

    private static ExperimentRecord capture(LocalExperimentStore store, ModelLockfile lock,
                                            String fingerprint, String tokenizer) {
        return ExperimentAutoCapture.captureLocked(store, "trial", 42L, fingerprint, lock, "cpu",
                tokenizer, "proc1", null, Map.of(), Map.of());
    }

    @Test
    void lockValidationHappensBeforeStaging() throws Exception {
        var store = new LocalExperimentStore(root);
        for (String version : List.of("99.0", "0.1", "1.invalid", "1.", "unknown")) {
            assertThrows(IllegalArgumentException.class, () -> capture(store, lock(version, "r"), "fp", "tok"));
        }
        for (String revision : List.of("main", " MASTER ", "latest", "unknown")) {
            assertThrows(IllegalArgumentException.class, () -> capture(store, lock("1.0", revision), "fp", "tok"));
            assertThrows(IllegalArgumentException.class, () -> capture(store, lock("1.0", "r"), "fp", revision));
        }
        assertThrows(IllegalArgumentException.class, () -> capture(store, lock("1.0", "r"), " Unknown ", "tok"));
        try (var entries = Files.list(root)) {
            assertEquals(0, entries.count());
        }
        var valid = capture(store, lock("1.37", "r"), "fp", "tok");
        assertEquals("1.37", valid.parameters().get("cortexj.lockfile.version"));
        assertEquals(42L, ExperimentAutoCapture.rerunDescriptorOf(valid).seed());
    }
}
