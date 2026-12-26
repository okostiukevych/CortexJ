package io.cortexj.benchmarks;

import io.cortexj.hardware.EnvironmentProfile;
import io.cortexj.hardware.HardwareProfile;
import io.cortexj.inference.GenerationRequest;
import io.cortexj.inference.TextGenerationCapability;
import io.cortexj.model.ArtifactFormat;
import io.cortexj.model.ModelDescriptor;
import io.cortexj.model.TaskCapability;
import io.cortexj.runtime.DeviceDescriptor;
import io.cortexj.runtime.DeviceType;
import io.cortexj.runtime.executorch.ExecuTorchProvider;
import io.cortexj.runtime.executorch.ExecuTorchRunner;
import io.cortexj.runtime.litert.LiteRtProvider;
import io.cortexj.runtime.litert.LiteRtRunner;
import io.cortexj.runtime.onnxgenai.OnnxGenAiBackend;
import io.cortexj.runtime.onnxgenai.OnnxGenAiProvider;
import io.cortexj.spi.runtime.ModelRuntime;
import io.cortexj.spi.runtime.RuntimeModel;
import io.cortexj.spi.runtime.RuntimeModelRequest;
import io.cortexj.spi.runtime.RuntimeOpenRequest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Measures CortexJ's pure Java dispatch overhead across the new runtime
 * providers (ONNX GenAI, LiteRT, ExecuTorch) without attributing native
 * backend latency to the platform.
 */
@Tag("perf")
class RuntimeProtocolBenchmarkTest {

    private static final int ITERATIONS = 200;

    @Test
    void dispatchOverheadAcrossNewProviders() throws Exception {
        Path tmp = Files.createTempFile("cortexj-bench-", ".bin");
        try {
            long onnxGenAiNs = benchOnnxGenAi(tmp);
            long litertNs = benchLiteRt(tmp);
            long executorchNs = benchExecuTorch(tmp);
            System.out.printf("Dispatch overhead (%d iters): onnx-genai=%.2f ms, litert=%.2f ms, executorch=%.2f ms%n",
                    ITERATIONS, onnxGenAiNs / 1e6, litertNs / 1e6, executorchNs / 1e6);
            assertTrue(onnxGenAiNs > 0 && litertNs > 0 && executorchNs > 0);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static long benchOnnxGenAi(Path tmp) {
        OnnxGenAiProvider provider = new OnnxGenAiProvider(new OnnxGenAiBackend() {
            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public String availabilityDetail() {
                return "bench";
            }

            @Override
            public Session openSession(Path modelDirectory) {
                return new Session() {
                    @Override
                    public String generate(GenerationRequest request, TokenSink sink, AtomicBoolean cancelled) {
                        return "ok";
                    }

                    @Override
                    public void close() {
                    }
                };
            }
        });
        return timeProvider(provider.open(openReq(tmp)), tmp, ArtifactFormat.ONNX);
    }

    private static long benchLiteRt(Path tmp) {
        LiteRtProvider provider = new LiteRtProvider(new LiteRtRunner() {
            @Override
            public String run(Path modelPath, GenerationRequest request, TokenSink sink, AtomicBoolean cancelled) {
                return "ok";
            }
        });
        return timeProvider(provider.open(openReq(tmp)), tmp, ArtifactFormat.LITERT);
    }

    private static long benchExecuTorch(Path tmp) {
        ExecuTorchProvider provider = new ExecuTorchProvider(new ExecuTorchRunner() {
            @Override
            public String run(Path modelPath, String tokenizerPath, GenerationRequest request,
                              TokenSink sink, AtomicBoolean cancelled) {
                return "ok";
            }
        });
        return timeProvider(provider.open(openReq(tmp)), tmp, ArtifactFormat.EXECUTORCH);
    }

    private static long timeProvider(ModelRuntime runtime, Path tmp, ArtifactFormat format) {
        try {
            RuntimeModel model = runtime.load(new RuntimeModelRequest(
                    ModelDescriptor.builder("bench/model").revision("1").task(TaskCapability.TEXT_GENERATION).build(),
                    null, tmp, DeviceType.CPU, Collections.<String, Object>emptyMap()));
            try {
                TextGenerationCapability gen = (TextGenerationCapability) model;
                GenerationRequest req = GenerationRequest.prompt("benchmark");
                long start = System.nanoTime();
                for (int i = 0; i < ITERATIONS; i++) {
                    gen.generate(req);
                }
                return System.nanoTime() - start;
            } finally {
                model.close();
            }
        } finally {
            runtime.close();
        }
    }

    private static RuntimeOpenRequest openReq(Path tmp) {
        EnvironmentProfile env = new EnvironmentProfile("Bench", "JVM", 21, "21", "linux", "x86_64",
                4, 1L << 30, 8L << 30, 4L << 30, true, null);
        HardwareProfile hw = new HardwareProfile(
                Collections.singletonList(DeviceDescriptor.of(DeviceType.CPU, "cpu", 8L << 30)),
                8L << 30, false, false, false, false, Collections.<String>emptyList());
        return new RuntimeOpenRequest(
                ModelDescriptor.builder("bench/model").revision("1").task(TaskCapability.TEXT_GENERATION).build(),
                null, tmp, DeviceType.CPU,
                Collections.<String, Object>emptyMap(),
                Collections.<String, String>emptyMap(),
                env, hw, null, null);
    }
}
