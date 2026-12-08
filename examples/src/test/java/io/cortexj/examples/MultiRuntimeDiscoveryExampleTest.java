package io.cortexj.examples;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertTrue;

class MultiRuntimeDiscoveryExampleTest {

    @Test
    void starterDiscoversAllBundledRuntimes() {
        Set<String> ids = MultiRuntimeDiscoveryExample.discoveredRuntimeIds();
        String[] expected = {
                "openai-remote", "onnx", "llamacpp",
                "ollama", "triton", "mlx", "openvino",
                "onnx-genai", "litert", "executorch"
        };
        for (String id : expected) {
            assertTrue(ids.contains(id), "Expected runtime provider '" + id + "' to be discovered; found: " + ids);
        }
    }
}
