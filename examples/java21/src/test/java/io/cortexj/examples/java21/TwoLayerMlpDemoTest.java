package io.cortexj.examples.java21;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class TwoLayerMlpDemoTest {
    @Test
    void deterministicTrainingAndExactRestore(@TempDir Path dir) throws Exception {
        var result = TwoLayerMlpDemo.train(dir.resolve("mlp.cjtensor"));
        assertTrue(result.finalLoss() < 0.2 * result.initialLoss());
        assertEquals(8, result.correct());
        assertTrue(result.identicalLogits());
        assertEquals(result, TwoLayerMlpDemo.train(dir.resolve("repeat.cjtensor")));
    }
}
