package io.cortexj.train.tck;

import io.cortexj.train.TrainingBackend;
import io.cortexj.train.TrainingRequest;
import io.cortexj.train.TrainingStrategy;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reusable Technology Compatibility Kit (TCK) for {@link TrainingBackend}
 * implementations (#218).
 */
public abstract class TrainingBackendContract {

    protected abstract TrainingBackend backend();

    @Test
    void backendIdIsNonBlankAndStable() {
        String id = backend().id();
        assertNotNull(id);
        assertFalse(id.trim().isEmpty());
        assertTrue(id.equals(backend().id()));
    }

    @Test
    void evaluateReportsHonestSupportAndReason() {
        TrainingRequest req = TrainingRequest.builder()
                .model("test-model")
                .dataset("test-dataset")
                .strategy(TrainingStrategy.LORA)
                .build();
        TrainingBackend.Support support = backend().evaluate(req);
        assertNotNull(support);
        assertNotNull(support.level());
        assertFalse(support.reason().isEmpty(), "evaluate must provide a human-readable reason");
        assertTrue(support.estimatedMemoryBytes() >= 0, "memory estimate must be non-negative");
    }
}
