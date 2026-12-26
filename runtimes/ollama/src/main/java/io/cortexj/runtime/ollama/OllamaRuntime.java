package io.cortexj.runtime.ollama;

import com.fasterxml.jackson.databind.JsonNode;
import io.cortexj.ErrorCode;
import io.cortexj.error.InferenceException;
import io.cortexj.error.ModelLoadException;
import io.cortexj.inference.EmbeddingCapability;
import io.cortexj.inference.EmbeddingRequest;
import io.cortexj.inference.EmbeddingResponse;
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
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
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

public final class OllamaRuntime implements ModelRuntime {

    private final RuntimeId runtimeId;
    private final String baseUrl;
    private final ExecutorService executor;
    private final boolean ownsExecutor;
    private final OllamaHttpClient client;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Set<OllamaModel> models = Collections.newSetFromMap(
            new ConcurrentHashMap<OllamaModel, Boolean>());

    OllamaRuntime(RuntimeId runtimeId, String baseUrl, ExecutorService executor, OllamaHttpClient client) {
        this.runtimeId = runtimeId;
        this.baseUrl = OllamaHttpClient.trimSlash(baseUrl);
        this.client = client == null ? new OllamaHttpClient() : client;
        this.ownsExecutor = executor == null;
        this.executor = executor != null ? executor
                : new ThreadPoolExecutor(2, 4, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(64),
                PlatformModule.daemonThreadFactory("cortexj-ollama-io"),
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
                    "Ollama runtime is already closed", "Open a new runtime session.");
        }
        String modelName = resolveModelName(request);
        String keepAlive = optionAsString(request.runtimeOptions(), "keepAlive");
        Integer numCtx = optionAsInt(request.runtimeOptions(), "numCtx");
        OllamaModel model = new OllamaModel(modelName, keepAlive, numCtx);
        synchronized (models) {
            if (!closed.get()) {
                models.add(model);
                return model;
            }
        }
        model.close();
        throw new ModelLoadException(ErrorCode.LOAD_FAILED,
                "Runtime closed while opening model", "Open a new runtime session.");
    }

    @Override
    public void close() {
        OllamaModel[] snapshot;
        synchronized (models) {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            snapshot = models.toArray(new OllamaModel[0]);
            models.clear();
        }
        for (OllamaModel model : snapshot) {
            model.close();
        }
        if (ownsExecutor) {
            executor.shutdownNow();
        }
    }

    private static String resolveModelName(RuntimeModelRequest request) {
        Object override = request.runtimeOptions().get("model");
        if (override instanceof String && !((String) override).trim().isEmpty()) {
            return ((String) override).trim();
        }
        if (request.artifact() != null) {
            String fromArtifact = request.artifact().metadata().get("ollamaModel");
            if (fromArtifact != null && !fromArtifact.trim().isEmpty()) {
                return fromArtifact.trim();
            }
        }
        return request.model() == null ? "llama3.2" : request.model().canonicalId();
    }

    private static String optionAsString(Map<String, Object> opts, String key) {
        Object v = opts.get(key);
        return v == null ? null : String.valueOf(v).trim();
    }

    private static Integer optionAsInt(Map<String, Object> opts, String key) {
        Object v = opts.get(key);
        if (v instanceof Number) {
            return Integer.valueOf(((Number) v).intValue());
        }
        if (v instanceof String) {
            try {
                return Integer.valueOf(Integer.parseInt(((String) v).trim()));
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    final class OllamaModel implements RuntimeModel, TextGenerationCapability, EmbeddingCapability {

        private final String modelName;
        private final String keepAlive;
        private final Integer numCtx;
        private final ModelOperations operations = new ModelOperations();
        private final AtomicBoolean modelClosed = new AtomicBoolean(false);

        OllamaModel(String modelName, String keepAlive, Integer numCtx) {
            this.modelName = modelName;
            this.keepAlive = keepAlive;
            this.numCtx = numCtx;
        }

        @Override
        public ModelCapabilities capabilities() {
            Set<TaskCapability> tasks = new LinkedHashSet<TaskCapability>();
            tasks.add(TaskCapability.TEXT_GENERATION);
            tasks.add(TaskCapability.EMBEDDING);
            return ModelCapabilities.of(tasks, true, false, 8);
        }

        @Override
        public InferenceResponse execute(InferenceRequest request) {
            requireOpen("execute");
            if ("embedding".equals(request.metadata().get("task"))) {
                EmbeddingResponse emb = embed(EmbeddingRequest.texts(request.inputs()));
                List<String> outputs = new ArrayList<String>();
                for (float[] vec : emb.vectors()) {
                    outputs.add(Arrays.toString(vec));
                }
                return new InferenceResponse(outputs,
                        Collections.<String, Object>singletonMap("vectors", Integer.valueOf(emb.vectors().size())));
            }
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
            Map<String, Object> payload = chatPayload(request, false);
            try (ModelOperations.Call call = operations.begin()) {
                OllamaHttpClient.Response response = client.post(call, baseUrl, "/api/chat", client.toJson(payload));
                if (!response.isOk()) {
                    throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                            "Ollama /api/chat returned HTTP " + response.status + ": " + response.body,
                            "Ensure model '" + modelName + "' is pulled (`ollama pull " + modelName + "`).");
                }
                JsonNode root = client.fromJson(response.body, JsonNode.class);
                if (root == null || !root.isObject() || root.hasNonNull("error")) {
                    throw new IOException("Invalid response or inference error from ollama");
                }
                if (!root.path("done").asBoolean(false) || !root.path("message").path("content").isTextual()) {
                    throw new IOException("Incomplete Ollama chat response");
                }
                String text = root.path("message").path("content").asText("");
                FinishReason finish = mapDoneReason(root.path("done_reason").asText("stop"));
                TokenUsage usage = usageOf(root);
                return new GenerationResponse(text, finish, usage,
                        Collections.singletonMap("ollamaModel", modelName));
            } catch (IOException e) {
                throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                        "Ollama request failed: " + e.getMessage(), e);
            }
        }

        @Override
        public TokenStream stream(GenerationRequest request) {
            requireOpen("stream");
            final Map<String, Object> payload = chatPayload(request, true);
            return operations.stream(executor, (publisher, call) ->
                    streamNdjson(publisher, payload, call));
        }

        @Override
        public EmbeddingResponse embed(EmbeddingRequest request) {
            requireOpen("embed");
            Map<String, Object> payload = new LinkedHashMap<String, Object>();
            payload.put("model", modelName);
            payload.put("input", request.texts());
            if (keepAlive != null && !keepAlive.isEmpty()) {
                payload.put("keep_alive", keepAlive);
            }
            try (ModelOperations.Call call = operations.begin()) {
                OllamaHttpClient.Response response = client.post(call, baseUrl, "/api/embed", client.toJson(payload));
                if (!response.isOk()) {
                    throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                            "Ollama /api/embed returned HTTP " + response.status + ": " + response.body,
                            "Ensure embedding model '" + modelName + "' is available in Ollama.");
                }
                JsonNode root = client.fromJson(response.body, JsonNode.class);
                if (root == null || !root.isObject() || root.hasNonNull("error")) {
                    throw new IOException("Invalid response or inference error from ollama");
                }
                JsonNode embeddingsNode = root.path("embeddings");
                List<float[]> vectors = new ArrayList<float[]>();
                if (!embeddingsNode.isArray() || embeddingsNode.size() != request.texts().size()) {
                    throw new IOException("Unexpected embedding count");
                }
                for (JsonNode row : embeddingsNode) {
                    if (!row.isArray() || row.size() == 0
                            || (!vectors.isEmpty() && vectors.get(0).length != row.size())) {
                        throw new IOException("Unexpected embedding dimensions");
                    }
                    float[] vec = new float[row.size()];
                    for (int i = 0; i < vec.length; i++) {
                        JsonNode value = row.get(i);
                        if (!value.isNumber() || !Float.isFinite(value.floatValue())) {
                            throw new IOException("Invalid embedding value");
                        }
                        vec[i] = value.floatValue();
                    }
                    vectors.add(vec);
                }
                return new EmbeddingResponse(vectors);
            } catch (IOException e) {
                throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                        "Ollama embedding request failed: " + e.getMessage(), e);
            }
        }

        private void streamNdjson(TokenStreamPublisher publisher, Map<String, Object> payload,
                                  ModelOperations.Call call) {
            try {
                HttpURLConnection conn = client.openStreamPost(call, baseUrl, "/api/chat", client.toJson(payload));
                call.checkCancelled();
                int status = conn.getResponseCode();
                if (status < 200 || status >= 300) {
                    String err = OllamaHttpClient.readBounded(conn.getErrorStream());
                    publisher.fail(new InferenceException(ErrorCode.INFERENCE_STREAM_FAILED,
                            "Ollama stream returned HTTP " + status + ": " + err,
                            "Verify model '" + modelName + "' is installed in Ollama."));
                    return;
                }
                InputStream in = conn.getInputStream();
                BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
                FinishReason finish = null;
                TokenUsage usage = TokenUsage.unknown();
                try {
                    String line;
                    while (!call.isCancelled() && !modelClosed.get() && !closed.get() && (line = StreamFrames.readLine(reader)) != null) {
                        String trimmed = line.trim();
                        if (trimmed.isEmpty()) {
                            continue;
                        }
                        JsonNode node = client.fromJson(trimmed, JsonNode.class);
                        if (node == null || !node.isObject() || node.hasNonNull("error")) {
                            throw new IOException("Invalid response or inference error from ollama");
                        }
                        String chunk = node.path("message").path("content").asText("");
                        if (!chunk.isEmpty()) {
                            publisher.publish(chunk);
                        }
                        if (node.path("done").asBoolean(false)) {
                            finish = mapDoneReason(node.path("done_reason").asText("stop"));
                            usage = usageOf(node);
                            break;
                        }
                    }
                } finally {
                    reader.close();
                }
                if (call.isCancelled()) {
                    return;
                }
                if (modelClosed.get() || closed.get()) {
                    publisher.fail(new InferenceException(ErrorCode.INFERENCE_CANCELLED,
                            "Ollama model closed during streaming", "Re-open the model and retry."));
                    return;
                }
                if (finish == null) {
                    throw new IOException("Incomplete Ollama response: missing done=true");
                }
                publisher.complete(finish, usage.inputTokens(), usage.outputTokens());
            } catch (Exception e) {
                if (call.isCancelled()) {
                    return;
                }
                publisher.fail(new InferenceException(ErrorCode.INFERENCE_STREAM_FAILED,
                        "Ollama stream failed: " + e.getMessage(), e));
            }
        }

        private Map<String, Object> chatPayload(GenerationRequest request, boolean stream) {
            Map<String, Object> payload = new LinkedHashMap<String, Object>();
            payload.put("model", modelName);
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

            Map<String, Object> options = new LinkedHashMap<String, Object>();
            if (request.maxTokens() != null && request.maxTokens().intValue() > 0) {
                options.put("num_predict", request.maxTokens());
            }
            if (request.temperature() != null && request.temperature().doubleValue() >= 0.0) {
                options.put("temperature", request.temperature());
            }
            if (numCtx != null && numCtx.intValue() > 0) {
                options.put("num_ctx", numCtx);
            }
            if (!options.isEmpty()) {
                payload.put("options", options);
            }
            if (keepAlive != null && !keepAlive.isEmpty()) {
                payload.put("keep_alive", keepAlive);
            }
            return payload;
        }

        private void requireOpen(String op) {
            if (modelClosed.get() || closed.get()) {
                throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                        "Cannot call " + op + " on a closed Ollama model",
                        "Load the model again before invoking inference.");
            }
        }

        @Override
        public void close() {
            if (modelClosed.compareAndSet(false, true)) {
                models.remove(this);
                operations.close(null);
            }
        }
    }

    private static FinishReason mapDoneReason(String reason) {
        if ("length".equalsIgnoreCase(reason)) {
            return FinishReason.LENGTH;
        }
        return FinishReason.STOP;
    }

    private static TokenUsage usageOf(JsonNode node) {
        int prompt = node.path("prompt_eval_count").asInt(0);
        int completion = node.path("eval_count").asInt(0);
        if (prompt == 0 && completion == 0) {
            return TokenUsage.unknown();
        }
        return new TokenUsage(prompt, completion);
    }
}
