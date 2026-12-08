package io.cortexj.runtime.onnxgenai;

import io.cortexj.ErrorCode;
import io.cortexj.error.NativeRuntimeException;
import io.cortexj.model.ArtifactFormat;
import io.cortexj.model.TaskCapability;
import io.cortexj.runtime.DeviceType;
import io.cortexj.runtime.RuntimeDescriptor;
import io.cortexj.runtime.RuntimeId;
import io.cortexj.spi.runtime.ModelRuntime;
import io.cortexj.spi.runtime.RuntimeEvaluationRequest;
import io.cortexj.spi.runtime.RuntimeOpenRequest;
import io.cortexj.spi.runtime.RuntimeProbeContext;
import io.cortexj.spi.runtime.RuntimeProbeResult;
import io.cortexj.spi.runtime.RuntimeProvider;
import io.cortexj.spi.runtime.RuntimeSupport;

/**
 * Microsoft ONNX Runtime GenAI provider for in-process ONNX LLM text generation
 * across CPU, CUDA, DirectML, and NPU execution providers.
 */
public final class OnnxGenAiProvider implements RuntimeProvider {

    private final OnnxGenAiBackend backend;

    private final RuntimeId id = RuntimeId.of("onnx-genai");
    private final RuntimeDescriptor descriptor = RuntimeDescriptor.builder(id)
            .version("0.17")
            .format(ArtifactFormat.ONNX)
            .device(DeviceType.CPU)
            .device(DeviceType.GPU)
            .device(DeviceType.NPU)
            .task(TaskCapability.TEXT_GENERATION)
            .minJavaFeatureVersion(8)
            .streamingSupported(true)
            .nativeRuntime(true)
            .threadSafety(io.cortexj.runtime.ThreadSafety.STATELESS)
            .maturity(RuntimeDescriptor.Maturity.BETA)
            .metadata("engine", "Microsoft ONNX Runtime GenAI")
            .build();

    public OnnxGenAiProvider() {
        this(new ReflectiveOnnxGenAiBackend());
    }

    public OnnxGenAiProvider(OnnxGenAiBackend backend) {
        this.backend = backend == null ? new ReflectiveOnnxGenAiBackend() : backend;
    }

    @Override
    public RuntimeId id() {
        return id;
    }

    @Override
    public RuntimeDescriptor descriptor() {
        return descriptor;
    }

    @Override
    public RuntimeProbeResult probe(RuntimeProbeContext context) {
        if (backend.isAvailable()) {
            return RuntimeProbeResult.available("ONNX Runtime GenAI available: " + backend.availabilityDetail());
        }
        NativeRuntimeException failure = new NativeRuntimeException(
                ErrorCode.NATIVE_LIBRARY_MISSING,
                "ONNX Runtime GenAI Java bindings are not on the classpath (" + backend.availabilityDetail() + ").",
                "Add Microsoft's onnxruntime-genai JAR and native library to your application classpath.");
        failure.detail("runtime", id.value());
        return RuntimeProbeResult.unavailable("onnxruntime-genai library not on classpath", failure);
    }

    @Override
    public RuntimeSupport evaluate(RuntimeEvaluationRequest request) {
        if (request.artifact() == null) {
            return RuntimeSupport.unsupported(io.cortexj.planner.PlanReason.negative(
                    io.cortexj.planner.ReasonCode.FORMAT_UNSUPPORTED, "no artifact selected"));
        }
        if (request.artifact().format() != ArtifactFormat.ONNX) {
            return RuntimeSupport.unsupported(io.cortexj.planner.PlanReason.negative(
                    io.cortexj.planner.ReasonCode.FORMAT_UNSUPPORTED,
                    "onnx-genai requires ONNX artifacts, got " + request.artifact().format()));
        }
        return RuntimeSupport.full(DeviceType.CPU);
    }

    @Override
    public ModelRuntime open(RuntimeOpenRequest request) {
        if (!backend.isAvailable()) {
            throw new NativeRuntimeException(
                    ErrorCode.NATIVE_LIBRARY_MISSING,
                    "Cannot open onnx-genai runtime: " + backend.availabilityDetail(),
                    "Add Microsoft's onnxruntime-genai JAR to the classpath.");
        }
        return new OnnxGenAiRuntime(id, backend, request.executor());
    }
}
