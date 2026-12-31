package io.cortexj.experiments;

import io.cortexj.meta.ModelIdentity;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ExperimentFailureTest {
    @Test
    void legacyAbortNeverCommitsAfterCaptureFailure() {
        var provider = new LegacyProvider();
        var failure = assertThrows(IllegalStateException.class, () -> ExperimentAutoCapture.capture(
                provider, "trial", 1L, "fp", provider.model(), "cpu", Map.of(), Map.of("loss", "1")));
        assertEquals("metric failed", failure.getCause().getMessage());
        assertFalse(provider.published);
        assertInstanceOf(UnsupportedOperationException.class, failure.getCause().getSuppressed()[0]);
    }

    private static final class LegacyProvider implements ExperimentStore, Experiment {
        boolean published;

        public Experiment start(String name, Long seed, String fp, ModelIdentity model, String backend) {
            return this;
        }

        public List<ExperimentRecord> list() { return List.of(); }
        public ExperimentRecord get(String id) { return null; }
        public String id() { return "id"; }
        public String name() { return "trial"; }
        public ModelIdentity model() { return ModelIdentity.of("m", "rev"); }
        public String datasetFingerprint() { return "fp"; }
        public void parameter(String key, String value) {}
        public void metric(String key, String value) { throw new IllegalStateException("metric failed"); }
        public void artifact(Path file) {}
        public void close() { published = true; }
    }
}
