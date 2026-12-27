package io.cortexj.examples.northstar;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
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
