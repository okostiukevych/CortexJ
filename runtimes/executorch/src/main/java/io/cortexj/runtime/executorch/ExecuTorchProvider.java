package io.cortexj.runtime.executorch;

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
 * Meta ExecuTorch runtime provider for portable edge &amp; embedded
 * {@code .pte} PyTorch programs across CPU, GPU, and NPU delegates.
 */
public final class ExecuTorchProvider implements RuntimeProvider {

    public static final String BIN_ENV = "CORTEXJ_EXECUTORCH_BIN";
    public static final String BIN_PROPERTY = "cortexj.executorch.bin";

    private final ExecuTorchRunner overrideRunner;

    private final RuntimeId id = RuntimeId.of("executorch");
    private final RuntimeDescriptor descriptor = RuntimeDescriptor.builder(id)
            .version("1.0")
            .format(ArtifactFormat.EXECUTORCH)
            .device(DeviceType.CPU)
            .device(DeviceType.GPU)
            .device(DeviceType.NPU)
            .task(TaskCapability.TEXT_GENERATION)
            .minJavaFeatureVersion(8)
            .streamingSupported(true)
            .nativeRuntime(true)
            .threadSafety(io.cortexj.runtime.ThreadSafety.STATELESS)
            .maturity(RuntimeDescriptor.Maturity.BETA)
            .metadata("engine", "Meta ExecuTorch (.pte)")
            .build();

    public ExecuTorchProvider() {
        this.overrideRunner = null;
    }

    public ExecuTorchProvider(ExecuTorchRunner customRunner) {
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
            return RuntimeProbeResult.available("ExecuTorch runner injected");
        }
        String bin = findBinary();
        if (bin != null) {
            return RuntimeProbeResult.available("ExecuTorch runner found at " + bin);
        }
        NativeRuntimeException failure = new NativeRuntimeException(
                ErrorCode.NATIVE_LIBRARY_MISSING,
                "ExecuTorch runner binary not found.",
                "Build or install ExecuTorch's `llama_main` / `executorch_runner` and set " + BIN_ENV
                        + " or -D" + BIN_PROPERTY + "=/path/to/llama_main.");
        failure.detail("runtime", id.value());
        return RuntimeProbeResult.unavailable("ExecuTorch runner binary not found", failure);
    }

    @Override
    public RuntimeSupport evaluate(RuntimeEvaluationRequest request) {
        if (request.artifact() == null) {
            return RuntimeSupport.unsupported(io.cortexj.planner.PlanReason.negative(
                    io.cortexj.planner.ReasonCode.FORMAT_UNSUPPORTED, "no artifact selected"));
        }
        if (request.artifact().format() != ArtifactFormat.EXECUTORCH) {
            return RuntimeSupport.unsupported(io.cortexj.planner.PlanReason.negative(
                    io.cortexj.planner.ReasonCode.FORMAT_UNSUPPORTED,
                    "executorch runtime expects EXECUTORCH (.pte) artifacts, got " + request.artifact().format()));
        }
        return RuntimeSupport.full(DeviceType.CPU);
    }

    @Override
    public ModelRuntime open(RuntimeOpenRequest request) {
        ExecuTorchRunner runner = overrideRunner;
        if (runner == null) {
            String bin = findBinary();
            if (bin == null) {
                throw new NativeRuntimeException(
                        ErrorCode.NATIVE_LIBRARY_MISSING,
                        "ExecuTorch runner binary not found",
                        "Install ExecuTorch runner and set " + BIN_ENV + ".");
            }
            runner = new ProcessExecuTorchRunner(bin);
        }
        return new ExecuTorchRuntime(id, runner, request.executor());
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
                home + "/.cortexj/bin/llama_main",
                home + "/.cortexj/bin/executorch_runner",
                "/opt/homebrew/bin/executorch_runner",
                "/usr/local/bin/executorch_runner",
                "/usr/bin/executorch_runner"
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
