package io.cortexj.experiments.tck;

import io.cortexj.experiments.Experiment;
import io.cortexj.experiments.ExperimentAutoCapture;
import io.cortexj.experiments.ExperimentRecord;
import io.cortexj.experiments.ExperimentStore;
import io.cortexj.meta.ModelIdentity;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Behavioural TCK contract for all {@link ExperimentStore} implementations (#198).
 */
public abstract class ExperimentStoreContract {

    protected abstract ExperimentStore newStore() throws Exception;

    @Test
    void capturesParametersMetricsArtifactsAndProvenance() throws Exception {
        ExperimentStore store = newStore();
        ModelIdentity model = ModelIdentity.of("org/model", "rev1");
        Experiment exp = store.start("tck-run", 42L, "sha256:abc", model, "cpu");
        exp.parameter("lr", "0.001");
        exp.metric("loss", "0.42");
        Path artifact = Files.createTempFile("cortexj-exp-artifact-", ".txt");
        try {
            Files.writeString(artifact, "weights", StandardCharsets.UTF_8);
            exp.artifact(artifact);
            exp.close();
            ExperimentRecord finished = store.get(exp.id());
            assertNotNull(finished);
            assertNotNull(finished.id());
            assertEquals("tck-run", finished.name());
            assertEquals(ExperimentRecord.CURRENT_SCHEMA_VERSION, finished.schemaVersion());
            assertEquals("0.001", finished.parameters().get("lr"));
            assertEquals("0.42", finished.metrics().get("loss"));
            assertEquals("sha256:abc", finished.datasetFingerprint());
            assertEquals(1, finished.artifacts().size());

            ExperimentRecord loaded = store.get(finished.id());
            assertNotNull(loaded);
            assertEquals(finished.id(), loaded.id());
            assertEquals(ExperimentRecord.CURRENT_SCHEMA_VERSION, loaded.schemaVersion());
            assertEquals("0.42", loaded.metrics().get("loss"));

            List<ExperimentRecord> all = store.list();
            assertTrue(all.stream().anyMatch(r -> r.id().equals(finished.id())));
        } finally {
            Files.deleteIfExists(artifact);
        }
    }

    @Test
    void unknownIdReturnsNull() throws Exception {
        ExperimentStore store = newStore();
        assertNull(store.get("run-does-not-exist"));
    }

    @Test
    void autoCaptureProducesDeterministicRerunDescriptor() throws Exception {
        ExperimentStore store = newStore();
        ModelIdentity model = ModelIdentity.of("org/model", "rev2");
        ExperimentRecord rec = ExperimentAutoCapture.capture(
                store, "auto-run", 1337L, "sha256:def", model, "cpu",
                Collections.singletonMap("epochs", "3"),
                Collections.singletonMap("acc", "0.95"));
        ExperimentAutoCapture.RerunDescriptor rerun = ExperimentAutoCapture.rerunDescriptorOf(rec);
        assertEquals(rec.id(), rerun.sourceRunId());
        assertEquals(1337L, rerun.seed());
        assertEquals("sha256:def", rerun.datasetFingerprint());
        assertEquals("3", rerun.parameters().get("epochs"));
    }
}
