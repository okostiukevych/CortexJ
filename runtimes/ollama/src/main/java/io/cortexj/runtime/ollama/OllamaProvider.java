package io.cortexj.runtime.ollama;

import com.fasterxml.jackson.databind.JsonNode;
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
 * Native Ollama runtime provider speaking Ollama's REST API
 * ({@code /api/tags}, {@code /api/chat}, {@code /api/embed}).
 */
public final class OllamaProvider implements RuntimeProvider {

    public static final String CONFIG_BASE_URL = "ollama.baseUrl";
    public static final String ENV_OLLAMA_HOST = "CORTEXJ_OLLAMA_HOST";
    public static final String STANDARD_OLLAMA_HOST = "OLLAMA_HOST";
    public static final String DEFAULT_BASE_URL = "http://127.0.0.1:11434";

    private final RuntimeId id = RuntimeId.of("ollama");
    private final RuntimeDescriptor descriptor = RuntimeDescriptor.builder(id)
            .version("1.0")
            .format(ArtifactFormat.REMOTE)
            .device(DeviceType.REMOTE)
            .task(TaskCapability.TEXT_GENERATION)
            .task(TaskCapability.EMBEDDING)
            .minJavaFeatureVersion(8)
            .streamingSupported(true)
            .nativeRuntime(false)
            .threadSafety(io.cortexj.runtime.ThreadSafety.STATELESS)
            .maturity(RuntimeDescriptor.Maturity.BETA)
            .metadata("protocol", "ollama-native-http")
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
        String baseUrl = resolveBaseUrl(context.configurationValue(CONFIG_BASE_URL));
        String redacted = HttpGuards.redactUrlForLogging(baseUrl);
        if (context.isOffline()) {
            return RuntimeProbeResult.unavailable("Ollama endpoint configured (" + redacted
                    + ") but unreachable in offline mode");
        }
        try {
            OllamaHttpClient client = new OllamaHttpClient();
            OllamaHttpClient.Response response = client.get(baseUrl, "/api/tags");
            if (response.isOk()) {
                JsonNode root = client.fromJson(response.body, JsonNode.class);
                int count = root.path("models").isArray() ? root.path("models").size() : 0;
                return RuntimeProbeResult.available(
                        "Ollama daemon reachable at " + redacted + " (" + count + " local model(s))");
            }
            return RuntimeProbeResult.degraded("Ollama daemon responded with HTTP " + response.status);
        } catch (Exception e) {
            RuntimeCompatibilityException failure = new RuntimeCompatibilityException(
                    ErrorCode.RUNTIME_UNAVAILABLE,
                    "Ollama daemon is not reachable at " + redacted + ": " + e.getMessage(),
                    "Start Ollama with `ollama serve` or configure " + CONFIG_BASE_URL
                            + " / " + ENV_OLLAMA_HOST + ".");
            failure.detail("runtime", id.value());
            failure.detail("endpoint", redacted);
            return RuntimeProbeResult.unavailable("Ollama daemon not reachable at " + redacted, failure);
        }
    }

    @Override
    public RuntimeSupport evaluate(RuntimeEvaluationRequest request) {
        if (request.artifact() == null) {
            return RuntimeSupport.unsupported(io.cortexj.planner.PlanReason.negative(
                    io.cortexj.planner.ReasonCode.FORMAT_UNSUPPORTED, "no artifact selected"));
        }
        ArtifactFormat format = request.artifact().format();
        if (format != ArtifactFormat.REMOTE) {
            return RuntimeSupport.unsupported(io.cortexj.planner.PlanReason.negative(
                    io.cortexj.planner.ReasonCode.FORMAT_UNSUPPORTED,
                    "ollama runtime expects REMOTE models, got " + format));
        }
        return RuntimeSupport.full(DeviceType.REMOTE);
    }

    @Override
    public ModelRuntime open(RuntimeOpenRequest request) {
        if (Boolean.parseBoolean(request.platformConfiguration().get("offline"))) {
            throw new RuntimeCompatibilityException(ErrorCode.RUNTIME_UNAVAILABLE,
                    "HTTP inference is disabled in offline mode", "Use a local runtime.");
        }
        String baseUrl = resolveBaseUrl(request.platformConfiguration().get(CONFIG_BASE_URL));
        return new OllamaRuntime(id, baseUrl, request.executor(), new OllamaHttpClient());
    }

    static String resolveBaseUrl(String configured) {
        String raw = firstNonEmpty(
                configured,
                System.getProperty("cortexj.ollama.host"),
                System.getenv(ENV_OLLAMA_HOST),
                System.getenv(STANDARD_OLLAMA_HOST),
                DEFAULT_BASE_URL);
        String trimmed = raw.trim();
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
            trimmed = "http://" + trimmed;
        }
        return OllamaHttpClient.trimSlash(trimmed);
    }

    private static String firstNonEmpty(String... values) {
        for (String v : values) {
            if (v != null && !v.trim().isEmpty()) {
                return v.trim();
            }
        }
        return DEFAULT_BASE_URL;
    }
}
