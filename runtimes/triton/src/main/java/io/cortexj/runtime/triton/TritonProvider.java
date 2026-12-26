package io.cortexj.runtime.triton;

import io.cortexj.ErrorCode;
import io.cortexj.error.RuntimeCompatibilityException;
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
import io.cortexj.spi.support.HttpGuards;

/**
 * Open Inference Protocol v2 (KServe V2 / NVIDIA Triton Inference Server /
 * TensorRT-LLM / OpenVINO Model Server) runtime provider.
 */
public final class TritonProvider implements RuntimeProvider {

    public static final String CONFIG_BASE_URL = "triton.baseUrl";
    public static final String CONFIG_API_KEY = "triton.apiKey";
    public static final String ENV_TRITON_URL = "CORTEXJ_TRITON_URL";
    public static final String ENV_TRITON_API_KEY = "CORTEXJ_TRITON_API_KEY";

    private final RuntimeId id = RuntimeId.of("triton");
    private final RuntimeDescriptor descriptor = RuntimeDescriptor.builder(id)
            .version("2.0")
            .format(ArtifactFormat.REMOTE)
            .device(DeviceType.REMOTE)
            .task(TaskCapability.TEXT_GENERATION)
            .task(TaskCapability.EMBEDDING)
            .task(TaskCapability.CLASSIFICATION)
            .minJavaFeatureVersion(8)
            .streamingSupported(true)
            .nativeRuntime(false)
            .threadSafety(io.cortexj.runtime.ThreadSafety.STATELESS)
            .maturity(RuntimeDescriptor.Maturity.BETA)
            .metadata("protocol", "kserve-v2 / triton-http")
            .build();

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
        String baseUrl = firstNonEmpty(
                context.configurationValue(CONFIG_BASE_URL),
                System.getProperty("cortexj.triton.url"),
                System.getenv(ENV_TRITON_URL));
        if (baseUrl == null) {
            RuntimeCompatibilityException failure = new RuntimeCompatibilityException(
                    ErrorCode.RUNTIME_MISCONFIGURED,
                    "The triton (KServe V2) runtime requires an endpoint base URL.",
                    "Set " + ENV_TRITON_URL + ", system property cortexj.triton.url, or " + CONFIG_BASE_URL + ".");
            failure.detail("runtime", id.value());
            return RuntimeProbeResult.misconfigured("No Triton / KServe V2 endpoint configured.", failure);
        }
        String redacted = HttpGuards.redactUrlForLogging(baseUrl);
        if (context.isOffline()) {
            return RuntimeProbeResult.unavailable("Triton endpoint configured (" + redacted
                    + ") but unreachable in offline mode");
        }
        String apiKey = firstNonEmpty(
                context.configurationValue(CONFIG_API_KEY),
                System.getenv(ENV_TRITON_API_KEY));
        try {
            TritonHttpClient client = new TritonHttpClient();
            TritonHttpClient.Response response = client.get(baseUrl, "/v2/health/ready", apiKey);
            if (response.isOk()) {
                return RuntimeProbeResult.available("Triton / KServe V2 server ready: " + redacted);
            }
            return RuntimeProbeResult.degraded("Triton /v2/health/ready returned HTTP " + response.status);
        } catch (Exception e) {
            return RuntimeProbeResult.degraded("Triton server not reachable: " + e.getMessage());
        }
    }

    @Override
    public RuntimeSupport evaluate(RuntimeEvaluationRequest request) {
        if (request.artifact() == null) {
            return RuntimeSupport.unsupported(io.cortexj.planner.PlanReason.negative(
                    io.cortexj.planner.ReasonCode.FORMAT_UNSUPPORTED, "no artifact selected"));
        }
        if (request.artifact().format() != ArtifactFormat.REMOTE) {
            return RuntimeSupport.unsupported(io.cortexj.planner.PlanReason.negative(
                    io.cortexj.planner.ReasonCode.FORMAT_UNSUPPORTED,
                    "triton runtime expects REMOTE artifacts, got " + request.artifact().format()));
        }
        return RuntimeSupport.full(DeviceType.REMOTE);
    }

    @Override
    public ModelRuntime open(RuntimeOpenRequest request) {
        if (Boolean.parseBoolean(request.platformConfiguration().get("offline"))) {
            throw new RuntimeCompatibilityException(ErrorCode.RUNTIME_UNAVAILABLE,
                    "HTTP inference is disabled in offline mode", "Use a local runtime.");
        }
        String baseUrl = firstNonEmpty(
                request.platformConfiguration().get(CONFIG_BASE_URL),
                System.getProperty("cortexj.triton.url"),
                System.getenv(ENV_TRITON_URL));
        if (baseUrl == null) {
            throw new RuntimeCompatibilityException(
                    ErrorCode.RUNTIME_MISCONFIGURED,
                    "Cannot open triton runtime without " + CONFIG_BASE_URL,
                    "Configure " + CONFIG_BASE_URL + " or " + ENV_TRITON_URL + ".");
        }
        String apiKey = firstNonEmpty(
                request.platformConfiguration().get(CONFIG_API_KEY),
                System.getenv(ENV_TRITON_API_KEY));
        return new TritonRuntime(id, baseUrl, apiKey, request.executor(), new TritonHttpClient());
    }

    private static String firstNonEmpty(String... values) {
        for (String v : values) {
            if (v != null && !v.trim().isEmpty()) {
                return v.trim();
            }
        }
        return null;
    }
}
