package io.cortexj.runtime.openvino;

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

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Intel OpenVINO GenAI / OpenVINO Model Server (OVMS) runtime provider
 * targeting Intel CPUs, Arc GPUs, and AI PC NPUs via OVMS
 * ({@code /v2/health/ready}, {@code /v3/chat/completions}, {@code /v3/embeddings}).
 */
public final class OpenVinoProvider implements RuntimeProvider {

    public static final String CONFIG_BASE_URL = "openvino.baseUrl";
    public static final String CONFIG_API_KEY = "openvino.apiKey";
    public static final String ENV_OPENVINO_URL = "CORTEXJ_OPENVINO_URL";
    public static final String ENV_OPENVINO_API_KEY = "CORTEXJ_OPENVINO_API_KEY";

    private final RuntimeId id = RuntimeId.of("openvino");
    private final RuntimeDescriptor descriptor = RuntimeDescriptor.builder(id)
            .version("2025.0")
            .format(ArtifactFormat.OPENVINO_IR)
            .format(ArtifactFormat.REMOTE)
            .device(DeviceType.REMOTE)
            .task(TaskCapability.TEXT_GENERATION)
            .task(TaskCapability.EMBEDDING)
            .minJavaFeatureVersion(8)
            .streamingSupported(true)
            .nativeRuntime(false)
            .threadSafety(io.cortexj.runtime.ThreadSafety.STATELESS)
            .maturity(RuntimeDescriptor.Maturity.BETA)
            .metadata("engine", "Intel OpenVINO GenAI / OVMS")
            .metadata("protocol", "ovms-v3-http")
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
                System.getProperty("cortexj.openvino.url"),
                System.getenv(ENV_OPENVINO_URL));
        if (baseUrl == null) {
            RuntimeCompatibilityException failure = new RuntimeCompatibilityException(
                    ErrorCode.RUNTIME_MISCONFIGURED,
                    "OpenVINO Model Server endpoint is not configured.",
                    "Start OVMS (`ovms --rest_port 8000 ...`) and set " + ENV_OPENVINO_URL
                            + " or " + CONFIG_BASE_URL + ".");
            failure.detail("runtime", id.value());
            return RuntimeProbeResult.misconfigured("No OpenVINO endpoint configured.", failure);
        }
        String redacted = HttpGuards.redactUrlForLogging(baseUrl);
        if (context.isOffline()) {
            return RuntimeProbeResult.unavailable("OpenVINO endpoint configured (" + redacted
                    + ") but unreachable in offline mode");
        }
        try {
            String healthUrl = OpenVinoRuntime.trimSlash(baseUrl) + "/v2/health/ready";
            HttpGuards.requirePublicHttpUrl(healthUrl);
            HttpURLConnection conn = (HttpURLConnection) new URL(healthUrl).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(5_000);
            conn.setReadTimeout(10_000);
            try {
                int code = conn.getResponseCode();
                if (code >= 200 && code < 300) {
                    return RuntimeProbeResult.available("OpenVINO Model Server ready at " + redacted);
                }
                return RuntimeProbeResult.degraded("OVMS /v2/health/ready returned HTTP " + code);
            } finally {
                conn.disconnect();
            }
        } catch (IOException | IllegalArgumentException e) {
            return RuntimeProbeResult.degraded("OpenVINO server not reachable: " + e.getMessage());
        }
    }

    @Override
    public RuntimeSupport evaluate(RuntimeEvaluationRequest request) {
        if (request.artifact() == null) {
            return RuntimeSupport.unsupported(io.cortexj.planner.PlanReason.negative(
                    io.cortexj.planner.ReasonCode.FORMAT_UNSUPPORTED, "no artifact selected"));
        }
        ArtifactFormat format = request.artifact().format();
        if (format != ArtifactFormat.OPENVINO_IR && format != ArtifactFormat.REMOTE) {
            return RuntimeSupport.unsupported(io.cortexj.planner.PlanReason.negative(
                    io.cortexj.planner.ReasonCode.FORMAT_UNSUPPORTED,
                    "openvino runtime expects OPENVINO_IR or REMOTE, got " + format));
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
                System.getProperty("cortexj.openvino.url"),
                System.getenv(ENV_OPENVINO_URL));
        if (baseUrl == null) {
            throw new RuntimeCompatibilityException(
                    ErrorCode.RUNTIME_MISCONFIGURED,
                    "Cannot open openvino runtime without " + CONFIG_BASE_URL,
                    "Configure " + CONFIG_BASE_URL + " or " + ENV_OPENVINO_URL + ".");
        }
        String apiKey = firstNonEmpty(
                request.platformConfiguration().get(CONFIG_API_KEY),
                System.getenv(ENV_OPENVINO_API_KEY));
        return new OpenVinoRuntime(id, baseUrl, apiKey, request.executor());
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
