package io.cortexj.examples;

import io.cortexj.spi.runtime.RuntimeProvider;

import java.util.LinkedHashSet;
import java.util.ServiceLoader;
import java.util.Set;

/**
 * Demonstrates zero-config ServiceLoader discovery of all CortexJ runtime
 * providers bundled with a starter (Ollama, Triton/KServe V2, Apple MLX,
 * Intel OpenVINO, ONNX Runtime, ONNX GenAI, LiteRT, ExecuTorch, llama.cpp,
 * and OpenAI-compatible remote).
 */
public final class MultiRuntimeDiscoveryExample {

    private MultiRuntimeDiscoveryExample() {
    }

    public static Set<String> discoveredRuntimeIds() {
        Set<String> ids = new LinkedHashSet<String>();
        for (RuntimeProvider provider : ServiceLoader.load(RuntimeProvider.class)) {
            ids.add(provider.id().value());
        }
        return ids;
    }

    public static void main(String[] args) {
        System.out.println("Discovered CortexJ runtimes: " + discoveredRuntimeIds());
    }
}
