package io.cortexj.runtime.mlx;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.cortexj.ErrorCode;
import io.cortexj.error.InferenceException;
import io.cortexj.error.ModelLoadException;
import io.cortexj.inference.FinishReason;
import io.cortexj.inference.GenerationRequest;
import io.cortexj.inference.GenerationResponse;
import io.cortexj.inference.InferenceRequest;
import io.cortexj.inference.InferenceResponse;
import io.cortexj.inference.TextGenerationCapability;
import io.cortexj.inference.TokenUsage;
import io.cortexj.model.ModelCapabilities;
import io.cortexj.model.TaskCapability;
import io.cortexj.runtime.RuntimeId;
import io.cortexj.spi.platform.PlatformModule;
import io.cortexj.spi.runtime.ModelRuntime;
import io.cortexj.spi.runtime.RuntimeModel;
import io.cortexj.spi.runtime.RuntimeModelRequest;
import io.cortexj.stream.TokenStream;
import io.cortexj.stream.internal.ModelOperations;
import io.cortexj.stream.internal.StreamFrames;
import io.cortexj.stream.internal.TokenStreamPublisher;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public final class MlxRuntime implements ModelRuntime {

    private static final int MAX_RESPONSE_BYTES = 16 * 1024 * 1024;

    private final RuntimeId runtimeId;
    private final MlxServerLauncher launcher;
    private final ExecutorService executor;
    private final boolean ownsExecutor;
    private final ObjectMapper mapper = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Set<MlxModel> models = Collections.newSetFromMap(new ConcurrentHashMap<MlxModel, Boolean>());

    MlxRuntime(RuntimeId runtimeId, MlxServerLauncher launcher, ExecutorService executor) {
        this.runtimeId = runtimeId;
        this.launcher = launcher;
        this.ownsExecutor = executor == null;
        this.executor = executor != null ? executor
                : new ThreadPoolExecutor(2, 4, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(32),
                PlatformModule.daemonThreadFactory("cortexj-mlx-io"),
                new ThreadPoolExecutor.AbortPolicy());
    }

    @Override
    public RuntimeId runtimeId() {
        return runtimeId;
    }

    @Override
    public RuntimeModel load(RuntimeModelRequest request) {
        if (closed.get()) {
            throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                    "MLX runtime is already closed", "Open a new runtime session.");
        }
        if (request.artifactPath() != null && !java.nio.file.Files.exists(request.artifactPath())) {
            throw new ModelLoadException(ErrorCode.LOAD_FAILED,
                    "MLX model artifact does not exist: " + request.artifactPath(),
                    "Provide an existing local MLX model directory or safetensors file.");
        }
        String modelRef = resolveModelRef(request);
        try {
            MlxServerLauncher.Endpoint endpoint = launcher.launch(modelRef, MlxProvider.DEFAULT_STARTUP_TIMEOUT_MILLIS);
            MlxModel model = new MlxModel(modelRef, endpoint);
            synchronized (models) {
                if (!closed.get()) {
                    models.add(model);
                    return model;
                }
            }
            model.close();
            throw new ModelLoadException(ErrorCode.LOAD_FAILED,
                    "Runtime closed while opening model", "Open a new runtime session.");
        } catch (IOException e) {
            throw new ModelLoadException(ErrorCode.LOAD_FAILED,
                    "Failed to launch Apple MLX server for " + modelRef + ": " + e.getMessage(), e);
        }
    }

    @Override
    public void close() {
        MlxModel[] snapshot;
        synchronized (models) {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            snapshot = models.toArray(new MlxModel[0]);
            models.clear();
        }
        for (MlxModel model : snapshot) {
            model.close();
        }
        if (ownsExecutor) {
            executor.shutdownNow();
        }
    }

    private static String resolveModelRef(RuntimeModelRequest request) {
        if (request.artifactPath() != null) {
            return request.artifactPath().toAbsolutePath().toString();
        }
        Object override = request.runtimeOptions().get("model");
        if (override instanceof String && !((String) override).trim().isEmpty()) {
            return ((String) override).trim();
        }
        return request.model() == null ? "mlx-community/default" : request.model().canonicalId();
    }

    final class MlxModel implements RuntimeModel, TextGenerationCapability {

        private final String modelRef;
        private final MlxServerLauncher.Endpoint endpoint;
        private final ModelOperations operations = new ModelOperations();
        private final AtomicBoolean modelClosed = new AtomicBoolean(false);

        MlxModel(String modelRef, MlxServerLauncher.Endpoint endpoint) {
            this.modelRef = modelRef;
            this.endpoint = endpoint;
        }

        @Override
        public ModelCapabilities capabilities() {
            return ModelCapabilities.of(Collections.singleton(TaskCapability.TEXT_GENERATION), true, false, 4);
        }

        @Override
        public InferenceResponse execute(InferenceRequest request) {
            requireOpen("execute");
            GenerationResponse gen = generate(GenerationRequest.prompt(request.singleInput()));
            return InferenceResponse.single(gen.text());
        }

        @Override
        public CompletionStage<InferenceResponse> executeAsync(final InferenceRequest request) {
            return operations.submit(executor, () -> execute(request));
        }

        @Override
        public GenerationResponse generate(GenerationRequest request) {
            requireOpen("generate");
            try (ModelOperations.Call call = operations.begin()) {
                String json = mapper.writeValueAsString(chatPayload(request, false));
                HttpURLConnection conn = openPost(call, endpoint.baseUrl() + "/v1/chat/completions", json, "application/json");
                int status = conn.getResponseCode();
                InputStream in = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
                String body = readBounded(in);
                if (status < 200 || status >= 300) {
                    throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                            "MLX server returned HTTP " + status + ": " + body,
                            "Check mlx_lm.server logs for model " + modelRef + ".");
                }
                JsonNode root = mapper.readTree(body);
                if (root == null || !root.isObject() || root.hasNonNull("error")) {
                    throw new IOException("Invalid response or inference error from mlx");
                }
                if (!root.path("choices").path(0).path("message").path("content").isTextual()) {
                    throw new IOException("Missing chat completion content");
                }
                String text = root.path("choices").path(0).path("message").path("content").asText("");
                int prompt = root.path("usage").path("prompt_tokens").asInt(0);
                int completion = root.path("usage").path("completion_tokens").asInt(0);
                TokenUsage usage = (prompt == 0 && completion == 0) ? TokenUsage.unknown() : new TokenUsage(prompt, completion);
                return new GenerationResponse(text, FinishReason.STOP, usage,
                        Collections.singletonMap("mlxModel", modelRef));
            } catch (IOException e) {
                throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                        "MLX generation failed: " + e.getMessage(), e);
            }
        }

        @Override
        public TokenStream stream(GenerationRequest request) {
            requireOpen("stream");
            final Map<String, Object> payload = chatPayload(request, true);
            return operations.stream(executor, (publisher, call) ->
                    streamSse(publisher, payload, call));
        }

        private void streamSse(TokenStreamPublisher publisher, Map<String, Object> payload,
                               ModelOperations.Call call) {
            try {
                String json = mapper.writeValueAsString(payload);
                HttpURLConnection conn = openPost(call, endpoint.baseUrl() + "/v1/chat/completions", json, "text/event-stream");
                call.checkCancelled();
                int status = conn.getResponseCode();
                if (status < 200 || status >= 300) {
                    publisher.fail(new InferenceException(ErrorCode.INFERENCE_STREAM_FAILED,
                            "MLX stream returned HTTP " + status, "Check mlx_lm.server logs."));
                    return;
                }
                BufferedReader reader = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
                FinishReason finish = FinishReason.STOP;
                try {
                    String line;
                    boolean terminal = false;
                    while (!call.isCancelled() && !modelClosed.get() && (line = StreamFrames.readLine(reader)) != null) {
                        String trimmed = line.trim();
                        if (!trimmed.startsWith("data:")) {
                            continue;
                        }
                        String data = trimmed.substring(5).trim();
                        if ("[DONE]".equals(data)) {
                            terminal = true;
                            break;
                        }
                        if (data.isEmpty()) {
                            continue;
                        }
                        JsonNode node = mapper.readTree(data);
                        if (node == null || !node.isObject() || node.hasNonNull("error")) {
                            throw new IOException("Invalid response or inference error from mlx");
                        }
                        JsonNode reason = node.path("choices").path(0).path("finish_reason");
                        if (reason.isTextual() && !reason.asText().isEmpty()) {
                            terminal = true;
                            if ("length".equals(reason.asText())) {
                                finish = FinishReason.LENGTH;
                            }
                        }
                        String delta = node.path("choices").path(0).path("delta").path("content").asText("");
                        if (!delta.isEmpty()) {
                            publisher.publish(delta);
                        }
                    }
                    if (!terminal && !call.isCancelled()) {
                        throw new IOException("Incomplete SSE response: missing terminal event");
                    }
                } finally {
                    reader.close();
                }
                if (!call.isCancelled()) {
                    publisher.complete(finish, -1L, -1L);
                }
            } catch (IOException | RuntimeException e) {
                if (!call.isCancelled()) {
                    publisher.fail(new InferenceException(ErrorCode.INFERENCE_STREAM_FAILED,
                            "MLX stream failed: " + e.getMessage(), e));
                }
            }
        }

        private Map<String, Object> chatPayload(GenerationRequest request, boolean stream) {
            Map<String, Object> payload = new LinkedHashMap<String, Object>();
            payload.put("model", modelRef);
            payload.put("stream", Boolean.valueOf(stream));
            List<Map<String, String>> messages = new ArrayList<Map<String, String>>();
            if (request.isChat()) {
                for (io.cortexj.model.ChatMessage msg : request.messages()) {
                    Map<String, String> m = new LinkedHashMap<String, String>();
                    m.put("role", msg.role().name().toLowerCase(java.util.Locale.ROOT));
                    m.put("content", msg.content());
                    messages.add(m);
                }
            } else {
                Map<String, String> user = new LinkedHashMap<String, String>();
                user.put("role", "user");
                user.put("content", request.prompt());
                messages.add(user);
            }
            payload.put("messages", messages);
            if (request.maxTokens() != null && request.maxTokens().intValue() > 0) {
                payload.put("max_tokens", request.maxTokens());
            }
            if (request.temperature() != null && request.temperature().doubleValue() >= 0.0) {
                payload.put("temperature", request.temperature());
            }
            return payload;
        }

        private void requireOpen(String op) {
            if (modelClosed.get() || closed.get()) {
                throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                        "Cannot call " + op + " on a closed MLX model", "Reload the model first.");
            }
        }

        @Override
        public void close() {
            if (modelClosed.compareAndSet(false, true)) {
                models.remove(this);
                operations.close(null);
                try {
                    endpoint.close();
                } catch (IOException ignored) {
                    // Cleanup is best effort after cancellation.
                }
            }
        }
    }

    private static HttpURLConnection openPost(ModelOperations.Call call, String url, String json, String accept) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        call.attach(conn);
        conn.setInstanceFollowRedirects(false);
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(10_000);
        conn.setReadTimeout(120_000);
        conn.setRequestProperty("Accept", accept);
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        conn.setDoOutput(true);
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        OutputStream out = conn.getOutputStream();
        try {
            out.write(bytes);
        } finally {
            out.close();
        }
        return conn;
    }

    private static String readBounded(InputStream in) throws IOException {
        if (in == null) {
            return "";
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0;
        try {
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > MAX_RESPONSE_BYTES) {
                    throw new IOException("MLX response exceeded " + MAX_RESPONSE_BYTES + " bytes");
                }
                out.write(buf, 0, n);
            }
        } finally {
            in.close();
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
}
