package io.cortexj.runtime.litert;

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

import java.io.File;

/**
 * Google LiteRT / LiteRT-LM runtime provider for edge &amp; on-device models
 * ({@code .litertlm}, {@code .tflite}, {@code .task}).
 */
public final class LiteRtProvider implements RuntimeProvider {

    public static final String BIN_ENV = "CORTEXJ_LITERT_BIN";
    public static final String BIN_PROPERTY = "cortexj.litert.bin";

    private final LiteRtRunner overrideRunner;

    private final RuntimeId id = RuntimeId.of("litert");
    private final RuntimeDescriptor descriptor = RuntimeDescriptor.builder(id)
            .version("1.0")
            .format(ArtifactFormat.LITERT)
            .device(DeviceType.CPU)
            .device(DeviceType.GPU)
            .device(DeviceType.NPU)
            .task(TaskCapability.TEXT_GENERATION)
            .task(TaskCapability.CLASSIFICATION)
            .minJavaFeatureVersion(8)
            .streamingSupported(true)
            .nativeRuntime(true)
            .threadSafety(io.cortexj.runtime.ThreadSafety.STATELESS)
            .maturity(RuntimeDescriptor.Maturity.BETA)
            .metadata("engine", "Google LiteRT / LiteRT-LM")
            .build();

    public LiteRtProvider() {
        this.overrideRunner = null;
    }

    public LiteRtProvider(LiteRtRunner customRunner) {
        this.overrideRunner = customRunner;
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
        if (overrideRunner != null) {
            return RuntimeProbeResult.available("LiteRT runner injected");
        }
        String bin = findBinary();
        if (bin != null) {
            return RuntimeProbeResult.available("LiteRT-LM runner found at " + bin);
        }
        NativeRuntimeException failure = new NativeRuntimeException(
                ErrorCode.NATIVE_LIBRARY_MISSING,
                "LiteRT-LM runner binary not found.",
                "Install Google LiteRT-LM (`litert_lm_main` / `litert-lm`) and set " + BIN_ENV
                        + " or -D" + BIN_PROPERTY + "=/path/to/litert_lm_main.");
        failure.detail("runtime", id.value());
        return RuntimeProbeResult.unavailable("LiteRT-LM runner binary not found", failure);
    }

    @Override
    public RuntimeSupport evaluate(RuntimeEvaluationRequest request) {
        if (request.artifact() == null) {
            return RuntimeSupport.unsupported(io.cortexj.planner.PlanReason.negative(
                    io.cortexj.planner.ReasonCode.FORMAT_UNSUPPORTED, "no artifact selected"));
        }
        if (request.artifact().format() != ArtifactFormat.LITERT) {
            return RuntimeSupport.unsupported(io.cortexj.planner.PlanReason.negative(
                    io.cortexj.planner.ReasonCode.FORMAT_UNSUPPORTED,
                    "litert runtime expects LITERT artifacts, got " + request.artifact().format()));
        }
        return RuntimeSupport.full(DeviceType.CPU);
    }

    @Override
    public ModelRuntime open(RuntimeOpenRequest request) {
        LiteRtRunner runner = overrideRunner;
        if (runner == null) {
            String bin = findBinary();
            if (bin == null) {
                throw new NativeRuntimeException(
                        ErrorCode.NATIVE_LIBRARY_MISSING,
                        "LiteRT-LM runner binary not found",
                        "Install LiteRT-LM and set " + BIN_ENV + ".");
            }
            runner = new ProcessLiteRtRunner(bin);
        }
        return new LiteRtRuntime(id, runner, request.executor());
    }

    static String findBinary() {
        String prop = System.getProperty(BIN_PROPERTY);
        if (prop != null && !prop.trim().isEmpty()) {
            return prop.trim();
        }
        String env = System.getenv(BIN_ENV);
        if (env != null && !env.trim().isEmpty()) {
            return env.trim();
        }
        String home = System.getProperty("user.home", ".");
        String[] candidates = {
                home + "/.cortexj/bin/litert-lm",
                home + "/.cortexj/bin/litert_lm_main",
                "/opt/homebrew/bin/litert-lm",
                "/usr/local/bin/litert-lm",
                "/usr/bin/litert-lm"
        };
        for (String c : candidates) {
            File f = new File(c);
            if (f.isFile() && f.canExecute()) {
                return c;
            }
        }
        return null;
    }
}
