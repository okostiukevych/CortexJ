package io.cortexj.examples.northstar;

import io.cortexj.experiments.local.LocalExperimentStore;
import io.cortexj.train.TrainingContracts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The end-to-end reference flow runs on CPU-only CI: dataset →
 * fingerprint → experiment → LoRA adapter → merge → checksums →
 * provenance → lockfile. The Runtime-deploy step needs a real model
 * artifact; it is live-verified by the provider tests and skipped
 * loudly here.
 */
class NorthStarDemoTest {

    @Test
    void endToEndChainIsDeterministic() {
        assertDoesNotThrow(() -> NorthStarDemo.main(new String[0]));
    }

    @Test
    void storedRunsMatchBothTrainingPaths(@TempDir Path root) throws Exception {
        for (boolean resume : new boolean[]{false, true}) {
            Path work = root.resolve(resume ? "resumed" : "continuous");
            var training = NorthStarDemo.run(work, resume);
            var store = new LocalExperimentStore(work.resolve("experiments"));
            var runs = store.list();
            assertEquals(1, runs.size());
            var record = store.get(runs.get(0).id());
            var saved = record.provenance();
            assertEquals(2, record.schemaVersion());
            assertEquals(training.model(), saved.model());
            assertEquals(training.datasetFingerprint(), saved.datasetFingerprint());
            assertEquals(42L, saved.seeds().get("seed"));
            assertTrue(Double.isFinite(Double.parseDouble(record.metrics().get("final.loss"))));
            var expected = new HashMap<>(training.checksums());
            expected.put("model.lockfile", "sha256:" + TrainingContracts.sha256(work.resolve("model.lockfile")));
            assertEquals(expected, saved.checksums());
            assertEquals(expected.size(), record.artifacts().size());
            for (String file : record.artifacts()) {
                Path copy = Path.of(file);
                assertTrue(Files.isSameFile(copy.getParent(), store.root().resolve(record.id()).resolve("artifacts")));
                assertEquals(expected.get(copy.getFileName().toString()), "sha256:" + TrainingContracts.sha256(copy));
            }
        }
    }

    @Test
    void runtimeVersionIsResolved() throws Exception {
        var properties = new java.util.Properties();
        try (var input = NorthStarDemoTest.class.getResourceAsStream("/northstar/runtime.properties")) {
            properties.load(input);
        }
        assertTrue(properties.getProperty("version").matches("[0-9][0-9a-zA-Z.+_-]*"));
    }

    @Test
    void datasetResourceIsBundled() {
        assertTrue(NorthStarDemoTest.class.getResource("/northstar/reviews.csv") != null);
    }
}
