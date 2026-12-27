package io.cortexj.runtime.triton;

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
import java.io.UnsupportedEncodingException;
import java.net.HttpURLConnection;
import java.net.URLEncoder;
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

public final class TritonRuntime implements ModelRuntime {

    private final RuntimeId runtimeId;
    private final String baseUrl;
    private final String apiKey;
    private final ExecutorService executor;
    private final boolean ownsExecutor;
    private final TritonHttpClient client;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Set<TritonModel> models = Collections.newSetFromMap(
            new ConcurrentHashMap<TritonModel, Boolean>());

    TritonRuntime(RuntimeId runtimeId, String baseUrl, String apiKey,
                  ExecutorService executor, TritonHttpClient client) {
        this.runtimeId = runtimeId;
        this.baseUrl = TritonHttpClient.trimSlash(baseUrl);
        this.apiKey = apiKey;
        this.client = client == null ? new TritonHttpClient() : client;
        this.ownsExecutor = executor == null;
        this.executor = executor != null ? executor
                : new ThreadPoolExecutor(2, 4, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(64),
                PlatformModule.daemonThreadFactory("cortexj-triton-io"),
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
                    "Triton runtime is already closed", "Open a new runtime session.");
        }
        String modelName = resolveModelName(request);
        String inputName = stringOpt(request.runtimeOptions(), "inputName", "text_input");
        TritonModel model = new TritonModel(modelName, inputName);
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
        TritonModel[] snapshot;
        synchronized (models) {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            snapshot = models.toArray(new TritonModel[0]);
            models.clear();
        }
        for (TritonModel model : snapshot) {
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
            String meta = request.artifact().metadata().get("tritonModel");
            if (meta != null && !meta.trim().isEmpty()) {
                return meta.trim();
            }
        }
        return request.model() == null ? "ensemble" : request.model().canonicalId();
    }

    private static String stringOpt(Map<String, Object> opts, String key, String fallback) {
        Object v = opts.get(key);
        return v instanceof String && !((String) v).trim().isEmpty() ? ((String) v).trim() : fallback;
    }

    private static String encodeSegment(String segment) {
        try {
            return URLEncoder.encode(segment, "UTF-8").replace("+", "%20");
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    final class TritonModel implements RuntimeModel, TextGenerationCapability, EmbeddingCapability {

        private final String modelName;
        private final String encodedModel;
        private final String inputName;
        private final ModelOperations operations = new ModelOperations();
        private final AtomicBoolean modelClosed = new AtomicBoolean(false);

        TritonModel(String modelName, String inputName) {
            this.modelName = modelName;
            this.encodedModel = encodeSegment(modelName);
            this.inputName = inputName;
        }

        @Override
        public ModelCapabilities capabilities() {
            Set<TaskCapability> tasks = new LinkedHashSet<TaskCapability>();
            tasks.add(TaskCapability.TEXT_GENERATION);
            tasks.add(TaskCapability.EMBEDDING);
            tasks.add(TaskCapability.CLASSIFICATION);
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
            if ("classification".equals(request.metadata().get("task"))) {
                return inferTensor(request.inputs());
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
            Map<String, Object> payload = generatePayload(request, false);
            try (ModelOperations.Call call = operations.begin()) {
                TritonHttpClient.Response response = client.post(call,
                        baseUrl, "/v2/models/" + encodedModel + "/generate", client.toJson(payload), apiKey);
                if (!response.isOk()) {
                    throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                            "Triton /generate returned HTTP " + response.status + ": " + response.body,
                            "Verify model '" + modelName + "' is loaded and exposes the Triton generate extension.");
                }
                JsonNode root = client.fromJson(response.body, JsonNode.class);
                if (root == null || !root.isObject() || root.hasNonNull("error")) {
                    throw new IOException("Invalid response or inference error from triton");
                }
                if (!root.path("text_output").isTextual()) {
                    throw new IOException("Missing Triton text_output");
                }
                String text = root.path("text_output").asText("");
                return new GenerationResponse(text, FinishReason.STOP, TokenUsage.unknown(),
                        Collections.singletonMap("tritonModel", modelName));
            } catch (IOException e) {
                throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                        "Triton generate request failed: " + e.getMessage(), e);
            }
        }

        @Override
        public TokenStream stream(GenerationRequest request) {
            requireOpen("stream");
            final Map<String, Object> payload = generatePayload(request, true);
            return operations.stream(executor, (publisher, call) ->
                    streamSse(publisher, payload, call));
        }

        @Override
        public EmbeddingResponse embed(EmbeddingRequest request) {
            requireOpen("embed");
            Map<String, Object> payload = kserveV2BytesRequest(request.texts());
            try (ModelOperations.Call call = operations.begin()) {
                TritonHttpClient.Response response = client.post(call,
                        baseUrl, "/v2/models/" + encodedModel + "/infer", client.toJson(payload), apiKey);
                if (!response.isOk()) {
                    throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                            "Triton /infer returned HTTP " + response.status + ": " + response.body,
                            "Verify model '" + modelName + "' is ready on the Triton server.");
                }
                JsonNode root = client.fromJson(response.body, JsonNode.class);
                if (root == null || !root.isObject() || root.hasNonNull("error")) {
                    throw new IOException("Invalid response or inference error from triton");
                }
                JsonNode firstOut = root.path("outputs").path(0);
                JsonNode data = firstOut.path("data");
                JsonNode shape = firstOut.path("shape");
                int rows = shape.path(0).asInt(-1);
                int cols = shape.path(1).asInt(-1);
                if (shape.size() != 2 || rows != request.texts().size() || cols <= 0
                        || !data.isArray() || (long) rows * cols != data.size()) {
                    throw new IOException("Unexpected Triton embedding shape");
                }
                List<float[]> vectors = new ArrayList<float[]>();
                for (int r = 0; r < rows; r++) {
                    float[] vec = new float[cols];
                    for (int c = 0; c < cols; c++) {
                        JsonNode value = data.get(r * cols + c);
                        if (!value.isNumber() || !Float.isFinite(value.floatValue())) {
                            throw new IOException("Invalid Triton embedding value");
                        }
                        vec[c] = value.floatValue();
                    }
                    vectors.add(vec);
                }
                return new EmbeddingResponse(vectors);
            } catch (IOException e) {
                throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                        "Triton KServe V2 infer failed: " + e.getMessage(), e);
            }
        }

        private InferenceResponse inferTensor(List<String> inputs) {
            Map<String, Object> payload = kserveV2BytesRequest(inputs);
            try (ModelOperations.Call call = operations.begin()) {
                TritonHttpClient.Response response = client.post(call,
                        baseUrl, "/v2/models/" + encodedModel + "/infer", client.toJson(payload), apiKey);
                if (!response.isOk()) {
                    throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                            "Triton /infer returned HTTP " + response.status + ": " + response.body,
                            "Verify model '" + modelName + "' is ready on the Triton server.");
                }
                JsonNode root = client.fromJson(response.body, JsonNode.class);
                if (root == null || !root.isObject() || root.hasNonNull("error")) {
                    throw new IOException("Invalid response or inference error from triton");
                }
                JsonNode data = root.path("outputs").path(0).path("data");
                List<String> out = new ArrayList<String>();
                if (data.isArray()) {
                    for (JsonNode item : data) {
                        out.add(item.asText());
                    }
                }
                return new InferenceResponse(out, Collections.<String, Object>singletonMap("tritonModel", modelName));
            } catch (IOException e) {
                throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                        "Triton KServe V2 infer failed: " + e.getMessage(), e);
            }
        }

        private void streamSse(TokenStreamPublisher publisher, Map<String, Object> payload,
                               ModelOperations.Call call) {
            try {
                HttpURLConnection conn = client.openStreamPost(call,
                        baseUrl, "/v2/models/" + encodedModel + "/generate_stream", client.toJson(payload), apiKey);
                call.checkCancelled();
                int status = conn.getResponseCode();
                if (status < 200 || status >= 300) {
                    String err = TritonHttpClient.readBounded(conn.getErrorStream());
                    publisher.fail(new InferenceException(ErrorCode.INFERENCE_STREAM_FAILED,
                            "Triton /generate_stream returned HTTP " + status + ": " + err,
                            "Ensure model '" + modelName + "' supports decoupled streaming."));
                    return;
                }
                InputStream in = conn.getInputStream();
                BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
                try {
                    String line;
                    boolean received = false;
                    while (!call.isCancelled() && !modelClosed.get() && !closed.get() && (line = StreamFrames.readLine(reader)) != null) {
                        String trimmed = line.trim();
                        if (!trimmed.startsWith("data:")) {
                            continue;
                        }
                        String data = trimmed.substring(5).trim();
                        if ("[DONE]".equals(data)) {
                            break;
                        }
                        if (data.isEmpty()) {
                            continue;
                        }
                        JsonNode node = client.fromJson(data, JsonNode.class);
                        if (node == null || !node.isObject() || node.hasNonNull("error")) {
                            throw new IOException("Invalid response or inference error from triton");
                        }
                        if (!node.path("text_output").isTextual()) {
                            throw new IOException("Missing Triton stream text_output");
                        }
                        received = true;
                        String chunk = node.path("text_output").asText("");
                        if (!chunk.isEmpty()) {
                            publisher.publish(chunk);
                        }
                    }
                    if (!received && !call.isCancelled()) {
                        throw new IOException("Empty Triton stream");
                    }
                } finally {
                    reader.close();
                }
                if (call.isCancelled()) {
                    return;
                }
                if (modelClosed.get() || closed.get()) {
                    publisher.fail(new InferenceException(ErrorCode.INFERENCE_CANCELLED,
                            "Triton model closed during streaming", "Re-open the model and retry."));
                    return;
                }
                publisher.complete(FinishReason.STOP, -1L, -1L);
            } catch (Exception e) {
                if (call.isCancelled()) {
                    return;
                }
                publisher.fail(new InferenceException(ErrorCode.INFERENCE_STREAM_FAILED,
                        "Triton stream failed: " + e.getMessage(), e));
            }
        }

        private Map<String, Object> generatePayload(GenerationRequest request, boolean stream) {
            Map<String, Object> payload = new LinkedHashMap<String, Object>();
            StringBuilder prompt = new StringBuilder();
            if (request.isChat()) {
                for (io.cortexj.model.ChatMessage msg : request.messages()) {
                    if (prompt.length() > 0) {
                        prompt.append('\n');
                    }
                    prompt.append(msg.content());
                }
            } else {
                prompt.append(request.prompt());
            }
            payload.put("text_input", prompt.toString());
            Map<String, Object> params = new LinkedHashMap<String, Object>();
            params.put("stream", Boolean.valueOf(stream));
            if (request.maxTokens() != null && request.maxTokens().intValue() > 0) {
                params.put("max_tokens", request.maxTokens());
            }
            if (request.temperature() != null && request.temperature().doubleValue() >= 0.0) {
                params.put("temperature", request.temperature());
            }
            payload.put("parameters", params);
            return payload;
        }

        private Map<String, Object> kserveV2BytesRequest(List<String> inputs) {
            Map<String, Object> tensor = new LinkedHashMap<String, Object>();
            tensor.put("name", inputName);
            tensor.put("shape", Arrays.asList(Integer.valueOf(inputs.size()), Integer.valueOf(1)));
            tensor.put("datatype", "BYTES");
            tensor.put("data", inputs);
            Map<String, Object> payload = new LinkedHashMap<String, Object>();
            payload.put("inputs", Collections.singletonList(tensor));
            return payload;
        }

        private void requireOpen(String op) {
            if (modelClosed.get() || closed.get()) {
                throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                        "Cannot call " + op + " on a closed Triton model",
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
}
