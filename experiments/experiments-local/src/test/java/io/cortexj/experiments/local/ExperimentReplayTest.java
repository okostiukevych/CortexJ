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
