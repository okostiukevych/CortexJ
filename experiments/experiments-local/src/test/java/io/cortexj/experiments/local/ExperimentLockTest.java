package io.cortexj.experiments.local;

import io.cortexj.experiments.ExperimentAutoCapture;
import io.cortexj.experiments.ExperimentRecord;
import io.cortexj.meta.ModelIdentity;
import io.cortexj.planner.ExecutionCandidate;
import io.cortexj.planner.ExecutionPlan;
import io.cortexj.planner.ModelLockfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ExperimentLockTest {
    @TempDir Path root;

    private static ModelLockfile pin(String file, String sha, String version) {
        return ModelLockfile.builder("org/model").revision("abc123").runtimeId("cpu")
                .runtimeVersion(version).platformVersion("1.0.4-RC1")
                .artifactFile(file).artifactSha256(sha).build();
    }

    private ExperimentRecord capture(ModelLockfile lock) {
        return ExperimentAutoCapture.captureLocked(new LocalExperimentStore(root), "trial", 42L, "dataset-A",
                lock, "cpu", "tok-v1", "proc-v1", null, Map.of("lr", "0.1"), Map.of());
    }

    private Map<String, String> replay(ExperimentRecord run) {
        var loaded = new LocalExperimentStore(root).get(run.id());
        return ExperimentAutoCapture.rerunDescriptorOf(loaded).parameters();
    }

    @Test
    void differentPinnedFilesRemainDistinctWithoutDigests() {
        String q4 = "weights/weights-q4.gguf";
        String q8 = "weights/weights-q8.gguf";
        var first = replay(capture(pin(q4, null, "7.1")));
        var second = replay(capture(pin(q8, null, "7.1")));
        assertNotEquals(first, second);
        assertEquals(q4, first.get("cortexj.model.file"));
        assertEquals(q8, second.get("cortexj.model.file"));
        assertFalse(first.containsKey("cortexj.model.sha256"));
        assertEquals(first, replay(capture(pin(q4, null, "7.1"))));
        assertNotEquals(replay(capture(pin(q4, "1".repeat(64), "7.1"))),
                replay(capture(pin(q4, "2".repeat(64), "7.1"))));
        assertFalse(replay(capture(pin(null, null, "7.1"))).containsKey("cortexj.model.file"));
        assertThrows(IllegalArgumentException.class, () -> capture(pin(" ", null, "7.1")));
    }

    @Test
    void unresolvedPlanAndLegacySelectedVersionCannotBeCaptured() throws Exception {
        var plan = new ExecutionPlan("org/model", "abc123", null, ExecutionCandidate.builder("cpu").build(),
                List.of(), List.of(), List.of(), null, List.of(), List.of(), "", "1.0.4-RC1", "1", "plan-A");
        var file = root.resolve("plan.lock");
        ModelLockfile.fromPlan(plan).writeTo(file);
        var parsed = ModelLockfile.readFrom(file);
        assertThrows(IllegalArgumentException.class, () -> capture(parsed));
        for (String version : List.of("selected", " SeLeCtEd ", "unknown", "0.0.0")) {
            assertThrows(IllegalArgumentException.class, () -> capture(pin(null, null, version)));
        }
        try (var files = Files.list(root)) {
            assertEquals(List.of(file), files.toList());
        }
    }

    @Test
    void modelShaRequiresExactly64HexDigitsBeforeStaging() throws Exception {
        for (String invalid : List.of("not-a-digest", "f".repeat(63), "a".repeat(65),
                "0".repeat(63) + "z", "sha256:" + "1".repeat(64), "")) {
            assertThrows(IllegalArgumentException.class, () -> capture(pin("weights", invalid, "7")));
        }
        try (var entries = Files.list(root)) {
            assertEquals(0, entries.count());
        }
        String sha = "AbCd0123".repeat(8);
        var valid = replay(capture(pin("weights", sha, "7")));
        assertEquals("weights", valid.get("cortexj.model.file"));
        assertEquals("abcd0123".repeat(8), valid.get("cortexj.model.sha256"));
    }

    @Test
    void replayRevalidatesHistoricalLockFieldsWithoutRewritingThem() throws Exception {
        var original = capture(pin("weights", "f".repeat(64), "7"));
        for (var invalid : Map.of("cortexj.runtime.version", "selected", "cortexj.model.sha256", "bad",
                "cortexj.model.file", " ").entrySet()) {
            var store = new LocalExperimentStore(root);
            var run = store.start("trial", 42L, "dataset-A", ModelIdentity.of("org/model", "abc123"), "cpu");
            try (run) {
                original.parameters().forEach(run::parameter);
                run.parameter(invalid.getKey(), invalid.getValue());
            }
            var record = store.get(run.id());
            assertThrows(IllegalArgumentException.class, () -> ExperimentAutoCapture.rerunDescriptorOf(record));
            assertEquals(invalid.getValue(), store.get(run.id()).parameters().get(invalid.getKey()));
        }
    }
}
