package io.cortexj.runtime.llamacpp;

import io.cortexj.error.NativeRuntimeException;
import io.cortexj.model.ArtifactFormat;
import io.cortexj.model.ModelReference;
import io.cortexj.planner.DevicePreference;
import io.cortexj.planner.ExecutionRequest;
import io.cortexj.planner.RuntimeOptions;
import io.cortexj.runtime.DeviceType;
import io.cortexj.spi.runtime.RuntimeEvaluationRequest;
import io.cortexj.spi.runtime.RuntimeModelRequest;
import io.cortexj.spi.runtime.RuntimeProbeResult;
import io.cortexj.spi.runtime.RuntimeSupport;
import io.cortexj.tck.RuntimeProviderContract;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LlamaCppProviderTckTest extends RuntimeProviderContract {

    private final LlamaCppProvider provider = new LlamaCppProvider();

    private RuntimeSupport evaluate(DevicePreference device, Object layers, boolean accelerator) {
        RuntimeEvaluationRequest base = evaluationRequest(ArtifactFormat.GGUF);
        ExecutionRequest.Builder request = ExecutionRequest.builder(ModelReference.of("tck/model"))
                .requiredRuntime("llamacpp").requiredDevice(device);
        if (layers != null) request.runtimeOptions(RuntimeOptions.forRuntime("llamacpp").put("gpuLayers", layers).build());
        return provider.evaluate(new RuntimeEvaluationRequest(base.model(), base.artifact(),
                base.environment(), testHardware(accelerator), request.build()));
    }

    @Test
    void cpuAndZeroOffloadOverrideAcceleratorDetection() throws Exception {
        assertEquals(DeviceType.CPU, evaluate(DevicePreference.CPU, 0, true).proposedDevice());
        assertEquals(DeviceType.CPU, evaluate(DevicePreference.CPU, null, true).proposedDevice());
        assertEquals(DeviceType.CPU, evaluate(DevicePreference.AUTO, "0", true).proposedDevice());
        assertEquals(DeviceType.GPU, evaluate(DevicePreference.AUTO, null, true).proposedDevice());
        assertEquals(DeviceType.GPU, evaluate(DevicePreference.GPU, 2, true).proposedDevice());
        assertTrue(!evaluate(DevicePreference.CPU, 1, true).isSupported());
        assertTrue(!evaluate(DevicePreference.AUTO, 1, false).isSupported());
        assertTrue(!evaluate(DevicePreference.AUTO, -1, true).isSupported());
    }

    @Test
    void cpuLaunchDisablesAutomaticOffload(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        java.util.concurrent.atomic.AtomicReference<Object> layers = new java.util.concurrent.atomic.AtomicReference<>();
        LlamaCppProvider stub = new LlamaCppProvider(new LlamaServerLauncher() {
            public LlamaServerEndpoint launch(Path path) { throw new AssertionError("Missing server arguments"); }
            public LlamaServerEndpoint launch(Path path, java.util.Map<String, Object> options) {
                layers.set(options.get("gpuLayers"));
                return new SharedEndpointRegistryTest.CountingEndpoint("http://127.0.0.1:1");
            }
        });
        Path gguf = Files.createFile(dir.resolve("model.gguf"));
        try (io.cortexj.spi.runtime.ModelRuntime runtime = stub.open(
                     new io.cortexj.spi.runtime.RuntimeOpenRequest(null, null, gguf, DeviceType.CPU,
                             java.util.Collections.<String, Object>emptyMap(),
                             java.util.Collections.<String, String>emptyMap(),
                             testEnvironment(), testHardware(true), null, null));
             io.cortexj.spi.runtime.RuntimeModel model = runtime.load(new RuntimeModelRequest(
                     null, null, gguf, DeviceType.CPU, java.util.Collections.<String, Object>emptyMap()))) {
            assertNotNull(model);
            assertEquals(0, layers.get());
        }
    }

    @Override
    protected io.cortexj.spi.runtime.RuntimeProvider provider() {
        return provider;
    }

    // audit 2026-10-10: with CORTEXJ_LLAMACPP_TEST_MODEL set (a real GGUF),
    // the lifecycle/streaming contracts run against the real llama-server
    // instead of skipping for lack of a shipped artifact
    @Override
    protected java.nio.file.Path loadableArtifactPath() {
        String model = System.getenv("CORTEXJ_LLAMACPP_TEST_MODEL");
        if (model == null || model.trim().isEmpty()
                || !java.nio.file.Files.isRegularFile(java.nio.file.Paths.get(model.trim()))) {
            return null;
        }
        return java.nio.file.Paths.get(model.trim());
    }

    @Test
    void probeWithoutNativeLibraryIsUnavailableWithRemediation() {
        System.clearProperty(LlamaCppProvider.LIB_PROPERTY);
        RuntimeProbeResult result = provider.probe(probeContext());
        if (!result.isUsable()) {
            assertEquals(io.cortexj.runtime.RuntimeHealth.UNAVAILABLE, result.health());
            assertNotNull(result.error());
            assertTrue(result.error().remediation().size() >= 1);
            assertTrue(result.error().remediation().get(0).contains("llama-server"));
        }
    }

    @Test
    void probeDetectsExplicitLibraryPath() throws Exception {
        Path dir = Files.createTempDirectory("llamacpp-tck");
        File lib = dir.resolve("libllama.so").toFile();
        try (FileOutputStream out = new FileOutputStream(lib)) {
            out.write(1);
        }
        System.setProperty(LlamaCppProvider.LIB_PROPERTY, lib.getAbsolutePath());
        try {
            RuntimeProbeResult result = provider.probe(probeContext());
            assertEquals(io.cortexj.runtime.RuntimeHealth.AVAILABLE, result.health());
        } finally {
            System.clearProperty(LlamaCppProvider.LIB_PROPERTY);
            Files.deleteIfExists(lib.toPath());
            Files.deleteIfExists(dir);
        }
    }

    @Test
    void loadWithoutBridgeThrowsActionableNativeError() throws Exception {
        System.clearProperty(LlamaCppProvider.LIB_PROPERTY);
        // real-model verification 2026-10-10: this path only exists where
        // no bridge is discoverable (dev machines with llama-server from
        // brew/prefix installs open fine) - skip loudly there, like the
        // gated lanes, instead of failing on healthy machines
        RuntimeProbeResult bridgeProbe = provider.probe(probeContext());
        org.junit.jupiter.api.Assumptions.assumeTrue(!bridgeProbe.isUsable(),
                "a llama-server/JNI bridge is installed on this machine ("
                        + bridgeProbe.message() + ") - the no-bridge error path is covered "
                        + "on bridge-less lanes instead (never silently)");
        Path gguf = Files.createTempFile("model", ".gguf");
        try {
            NativeRuntimeException expected = assertThrows(NativeRuntimeException.class,
                    () -> provider.open(new io.cortexj.spi.runtime.RuntimeOpenRequest(
                            io.cortexj.model.ModelDescriptor.builder("tck/llama").build(),
                            null, gguf, io.cortexj.runtime.DeviceType.CPU,
                            java.util.Collections.<String, Object>emptyMap(),
                            java.util.Collections.<String, String>emptyMap(),
                            testEnvironment(), testHardware(false), null, null)));
            assertEquals("CORTEXJ-NATIVE-6001", expected.code());
            assertTrue(!expected.remediation().isEmpty());
            String remediation = expected.remediation().get(0);
            assertTrue(remediation.contains("llama-server") || remediation.contains("JNI"),
                    "remediation must offer the llama-server/openai-remote alternative");
        } finally {
            Files.deleteIfExists(gguf);
        }
    }
}
