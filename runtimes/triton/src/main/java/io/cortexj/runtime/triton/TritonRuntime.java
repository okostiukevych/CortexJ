package io.cortexj.runtime.triton;

import com.fasterxml.jackson.databind.JsonNode;
import io.cortexj.ErrorCode;
import io.cortexj.error.InferenceException;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public final class TritonRuntime implements ModelRuntime {

    private final RuntimeId runtimeId;
    private final String baseUrl;
    private final String apiKey;
    private final ExecutorService executor;
    private final boolean ownsExecutor;
    private final TritonHttpClient client;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Set<HttpURLConnection> liveStreams = Collections.newSetFromMap(
            new ConcurrentHashMap<HttpURLConnection, Boolean>());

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
        return new TritonModel(modelName, inputName);
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        for (HttpURLConnection conn : liveStreams) {
            disconnectAsync(conn);
        }
        liveStreams.clear();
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

    private static void disconnectAsync(final HttpURLConnection connection) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    connection.disconnect();
                } catch (RuntimeException ignored) {
                }
            }
        }, "cortexj-triton-disconnect");
        t.setDaemon(true);
        t.start();
    }

    final class TritonModel implements RuntimeModel, TextGenerationCapability {

        private final String modelName;
        private final String encodedModel;
        private final String inputName;
        private volatile boolean modelClosed;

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
            try {
                return CompletableFuture.supplyAsync(new java.util.function.Supplier<InferenceResponse>() {
                    @Override
                    public InferenceResponse get() {
                        return execute(request);
                    }
                }, executor);
            } catch (RejectedExecutionException saturated) {
                CompletableFuture<InferenceResponse> failed = new CompletableFuture<InferenceResponse>();
                failed.completeExceptionally(new InferenceException(ErrorCode.INFERENCE_FAILED,
                        "Triton IO executor saturated: " + saturated.getMessage(), saturated));
                return failed;
            }
        }

        @Override
        public GenerationResponse generate(GenerationRequest request) {
            requireOpen("generate");
            Map<String, Object> payload = generatePayload(request, false);
            try {
                TritonHttpClient.Response response = client.post(
                        baseUrl, "/v2/models/" + encodedModel + "/generate", client.toJson(payload), apiKey);
                if (!response.isOk()) {
                    throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                            "Triton /generate returned HTTP " + response.status + ": " + response.body,
                            "Verify model '" + modelName + "' is loaded and exposes the Triton generate extension.");
                }
                JsonNode root = client.fromJson(response.body, JsonNode.class);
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
            final TokenStreamPublisher publisher = new TokenStreamPublisher();
            final AtomicBoolean cancelled = new AtomicBoolean(false);
            final AtomicReference<HttpURLConnection> active = new AtomicReference<HttpURLConnection>();
            publisher.onCancel(new Runnable() {
                @Override
                public void run() {
                    cancelled.set(true);
                    HttpURLConnection conn = active.get();
                    if (conn != null) {
                        disconnectAsync(conn);
                    }
                }
            });
            try {
                executor.execute(new Runnable() {
                    @Override
                    public void run() {
                        streamSse(publisher, payload, cancelled, active);
                    }
                });
            } catch (RejectedExecutionException saturated) {
                publisher.fail(new InferenceException(ErrorCode.INFERENCE_STREAM_FAILED,
                        "Triton stream rejected: IO queue saturated", saturated));
            }
            return publisher.stream();
        }

        public EmbeddingResponse embed(EmbeddingRequest request) {
            requireOpen("embed");
            Map<String, Object> payload = kserveV2BytesRequest(request.texts());
            try {
                TritonHttpClient.Response response = client.post(
                        baseUrl, "/v2/models/" + encodedModel + "/infer", client.toJson(payload), apiKey);
                if (!response.isOk()) {
                    throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                            "Triton /infer returned HTTP " + response.status + ": " + response.body,
                            "Verify model '" + modelName + "' is ready on the Triton server.");
                }
                JsonNode root = client.fromJson(response.body, JsonNode.class);
                JsonNode firstOut = root.path("outputs").path(0);
                JsonNode data = firstOut.path("data");
                JsonNode shape = firstOut.path("shape");
                int rows = shape.isArray() && shape.size() >= 2 ? shape.get(0).asInt(1) : 1;
                int cols = shape.isArray() && shape.size() >= 2 ? shape.get(1).asInt(data.size()) : data.size();
                List<float[]> vectors = new ArrayList<float[]>();
                if (data.isArray() && cols > 0) {
                    for (int r = 0; r < rows && r * cols < data.size(); r++) {
                        int len = Math.min(cols, data.size() - r * cols);
                        float[] vec = new float[len];
                        for (int c = 0; c < len; c++) {
                            vec[c] = (float) data.get(r * cols + c).asDouble();
                        }
                        vectors.add(vec);
                    }
                }
                return new EmbeddingResponse(vectors);
            } catch (IOException e) {
                throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                        "Triton KServe V2 infer failed: " + e.getMessage(), e);
            }
        }

        private InferenceResponse inferTensor(List<String> inputs) {
            Map<String, Object> payload = kserveV2BytesRequest(inputs);
            try {
                TritonHttpClient.Response response = client.post(
                        baseUrl, "/v2/models/" + encodedModel + "/infer", client.toJson(payload), apiKey);
                if (!response.isOk()) {
                    throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                            "Triton /infer returned HTTP " + response.status + ": " + response.body,
                            "Verify model '" + modelName + "' is ready on the Triton server.");
                }
                JsonNode root = client.fromJson(response.body, JsonNode.class);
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
                               AtomicBoolean cancelled, AtomicReference<HttpURLConnection> active) {
            HttpURLConnection conn = null;
            try {
                conn = client.openStreamPost(
                        baseUrl, "/v2/models/" + encodedModel + "/generate_stream", client.toJson(payload), apiKey);
                active.set(conn);
                liveStreams.add(conn);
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
                    while (!cancelled.get() && !modelClosed && !closed.get() && (line = reader.readLine()) != null) {
                        String trimmed = line.trim();
                        if (!trimmed.startsWith("data:")) {
                            continue;
                        }
                        String data = trimmed.substring(5).trim();
                        if (data.isEmpty() || "[DONE]".equals(data)) {
                            continue;
                        }
                        JsonNode node = client.fromJson(data, JsonNode.class);
                        String chunk = node.path("text_output").asText("");
                        if (!chunk.isEmpty()) {
                            publisher.publish(chunk);
                        }
                    }
                } finally {
                    reader.close();
                }
                if (cancelled.get()) {
                    return;
                }
                if (modelClosed || closed.get()) {
                    publisher.fail(new InferenceException(ErrorCode.INFERENCE_CANCELLED,
                            "Triton model closed during streaming", "Re-open the model and retry."));
                    return;
                }
                publisher.complete(FinishReason.STOP, -1L, -1L);
            } catch (Exception e) {
                if (cancelled.get()) {
                    return;
                }
                publisher.fail(new InferenceException(ErrorCode.INFERENCE_STREAM_FAILED,
                        "Triton stream failed: " + e.getMessage(), e));
            } finally {
                if (conn != null) {
                    liveStreams.remove(conn);
                    disconnectAsync(conn);
                }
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
            if (modelClosed || closed.get()) {
                throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                        "Cannot call " + op + " on a closed Triton model",
                        "Load the model again before invoking inference.");
            }
        }

        @Override
        public void close() {
            modelClosed = true;
        }
    }
}
