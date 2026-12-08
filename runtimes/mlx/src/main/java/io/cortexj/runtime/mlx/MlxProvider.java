package io.cortexj.runtime.mlx;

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
import java.util.Locale;

/**
 * Apple MLX runtime provider for Apple Silicon unified memory inference
 * via a managed local {@code mlx_lm.server} process.
 */
public final class MlxProvider implements RuntimeProvider {

    public static final String SERVER_ENV = "CORTEXJ_MLX_SERVER";
    public static final String SERVER_PROPERTY = "cortexj.mlx.server";
    static final long DEFAULT_STARTUP_TIMEOUT_MILLIS = 120_000L;

    private final MlxServerLauncher overrideLauncher;

    private final RuntimeId id = RuntimeId.of("mlx");
    private final RuntimeDescriptor descriptor = RuntimeDescriptor.builder(id)
            .version("1.0")
            .format(ArtifactFormat.SAFETENSORS)
            .format(ArtifactFormat.RUNTIME_NATIVE)
            .device(DeviceType.GPU)
            .device(DeviceType.CPU)
            .task(TaskCapability.TEXT_GENERATION)
            .minJavaFeatureVersion(8)
            .streamingSupported(true)
            .nativeRuntime(true)
            .threadSafety(io.cortexj.runtime.ThreadSafety.STATELESS)
            .maturity(RuntimeDescriptor.Maturity.BETA)
            .metadata("engine", "Apple MLX (mlx-lm)")
            .metadata("platform", "macOS Apple Silicon (Metal unified memory)")
            .build();

    public MlxProvider() {
        this.overrideLauncher = null;
    }

    MlxProvider(MlxServerLauncher testLauncher) {
        this.overrideLauncher = testLauncher;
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
        if (overrideLauncher != null) {
            return RuntimeProbeResult.available("MLX launcher injected");
        }
        String os = context.environment().operatingSystem();
        String arch = context.environment().architecture();
        if (!isAppleSilicon(os, arch)) {
            NativeRuntimeException failure = new NativeRuntimeException(
                    ErrorCode.NATIVE_LIBRARY_MISSING,
                    "Apple MLX requires macOS on Apple Silicon (arm64/aarch64); detected " + os + "/" + arch + ".",
                    "Use llama.cpp, ONNX, OpenVINO, or remote runtimes on non-Apple-Silicon hosts.");
            failure.detail("runtime", id.value());
            return RuntimeProbeResult.unavailable("Apple MLX requires macOS Apple Silicon", failure);
        }
        String binary = findMlxServerBinary();
        if (binary != null) {
            return RuntimeProbeResult.available("mlx_lm.server found at " + binary);
        }
        NativeRuntimeException failure = new NativeRuntimeException(
                ErrorCode.NATIVE_LIBRARY_MISSING,
                "mlx_lm.server binary not found on Apple Silicon host.",
                "Install mlx-lm (`pip install mlx-lm` or Homebrew) and set " + SERVER_ENV
                        + " or -D" + SERVER_PROPERTY + "=/path/to/mlx_lm.server.");
        failure.detail("runtime", id.value());
        return RuntimeProbeResult.unavailable("mlx_lm.server binary not found", failure);
    }

    @Override
    public RuntimeSupport evaluate(RuntimeEvaluationRequest request) {
        if (request.artifact() == null) {
            return RuntimeSupport.unsupported(io.cortexj.planner.PlanReason.negative(
                    io.cortexj.planner.ReasonCode.FORMAT_UNSUPPORTED, "no artifact selected"));
        }
        ArtifactFormat format = request.artifact().format();
        if (format != ArtifactFormat.SAFETENSORS && format != ArtifactFormat.RUNTIME_NATIVE) {
            return RuntimeSupport.unsupported(io.cortexj.planner.PlanReason.negative(
                    io.cortexj.planner.ReasonCode.FORMAT_UNSUPPORTED,
                    "mlx runtime expects SAFETENSORS or RUNTIME_NATIVE, got " + format));
        }
        if (overrideLauncher == null && !isAppleSilicon(
                request.environment().operatingSystem(), request.environment().architecture())) {
            return RuntimeSupport.unsupported(io.cortexj.planner.PlanReason.negative(
                    io.cortexj.planner.ReasonCode.OS_ARCH_UNSUPPORTED,
                    "mlx runtime requires macOS Apple Silicon"));
        }
        return RuntimeSupport.full(DeviceType.GPU);
    }

    @Override
    public ModelRuntime open(RuntimeOpenRequest request) {
        MlxServerLauncher launcher = overrideLauncher;
        if (launcher == null) {
            String binary = findMlxServerBinary();
            if (binary == null) {
                throw new NativeRuntimeException(ErrorCode.NATIVE_LIBRARY_MISSING,
                        "mlx_lm.server binary not found",
                        "Install mlx-lm and configure " + SERVER_ENV + ".");
            }
            launcher = new ProcessMlxServerLauncher(binary);
        }
        return new MlxRuntime(id, launcher, request.executor());
    }

    static boolean isAppleSilicon(String osName, String osArch) {
        String os = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
        String arch = osArch == null ? "" : osArch.toLowerCase(Locale.ROOT);
        boolean mac = os.contains("mac") || os.contains("darwin");
        boolean arm = arch.contains("aarch64") || arch.contains("arm64");
        return mac && arm;
    }

    static String findMlxServerBinary() {
        String prop = System.getProperty(SERVER_PROPERTY);
        if (prop != null && !prop.trim().isEmpty()) {
            return prop.trim();
        }
        String env = System.getenv(SERVER_ENV);
        if (env != null && !env.trim().isEmpty()) {
            return env.trim();
        }
        String home = System.getProperty("user.home", ".");
        String[] candidates = {
                "/opt/homebrew/bin/mlx_lm.server",
                "/usr/local/bin/mlx_lm.server",
                home + "/.local/bin/mlx_lm.server",
                home + "/.cortexj/bin/mlx_lm.server"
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
