package io.cortexj.runtime.openvino;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import io.cortexj.spi.support.HttpGuards;
import io.cortexj.stream.TokenStream;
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

public final class OpenVinoRuntime implements ModelRuntime {

    private static final int MAX_RESPONSE_BYTES = 16 * 1024 * 1024;

    private final RuntimeId runtimeId;
    private final String baseUrl;
    private final String apiKey;
    private final ExecutorService executor;
    private final boolean ownsExecutor;
    private final ObjectMapper mapper = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Set<HttpURLConnection> liveStreams = Collections.newSetFromMap(
            new ConcurrentHashMap<HttpURLConnection, Boolean>());

    OpenVinoRuntime(RuntimeId runtimeId, String baseUrl, String apiKey, ExecutorService executor) {
        this.runtimeId = runtimeId;
        this.baseUrl = trimSlash(baseUrl);
        this.apiKey = apiKey;
        this.ownsExecutor = executor == null;
        this.executor = executor != null ? executor
                : new ThreadPoolExecutor(2, 4, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(64),
                PlatformModule.daemonThreadFactory("cortexj-openvino-io"),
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
                    "OpenVINO runtime is already closed", "Open a new runtime session.");
        }
        String modelName = resolveModelName(request);
        return new OpenVinoModel(modelName);
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        for (HttpURLConnection c : liveStreams) {
            disconnectAsync(c);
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
        return request.model() == null ? "openvino-model" : request.model().canonicalId();
    }

    static String trimSlash(String url) {
        if (url == null) {
            return "";
        }
        String t = url.trim();
        while (t.endsWith("/")) {
            t = t.substring(0, t.length() - 1);
        }
        return t;
    }

    private static void disconnectAsync(final HttpURLConnection conn) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    conn.disconnect();
                } catch (RuntimeException ignored) {
                }
            }
        }, "cortexj-openvino-disconnect");
        t.setDaemon(true);
        t.start();
    }

    final class OpenVinoModel implements RuntimeModel, TextGenerationCapability {

        private final String modelName;
        private volatile boolean modelClosed;

        OpenVinoModel(String modelName) {
            this.modelName = modelName;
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
                        "OpenVINO IO executor saturated", saturated));
                return failed;
            }
        }

        @Override
        public GenerationResponse generate(GenerationRequest request) {
            requireOpen("generate");
            HttpURLConnection conn = null;
            try {
                String json = mapper.writeValueAsString(chatPayload(request, false));
                conn = openPost(baseUrl + "/v3/chat/completions", json, "application/json");
                int status = conn.getResponseCode();
                String body = readBounded(status >= 400 ? conn.getErrorStream() : conn.getInputStream());
                if (status < 200 || status >= 300) {
                    throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                            "OVMS /v3/chat/completions returned HTTP " + status + ": " + body,
                            "Verify model '" + modelName + "' is served by OVMS.");
                }
                JsonNode root = mapper.readTree(body);
                String text = root.path("choices").path(0).path("message").path("content").asText("");
                int prompt = root.path("usage").path("prompt_tokens").asInt(0);
                int completion = root.path("usage").path("completion_tokens").asInt(0);
                TokenUsage usage = (prompt == 0 && completion == 0) ? TokenUsage.unknown() : new TokenUsage(prompt, completion);
                return new GenerationResponse(text, FinishReason.STOP, usage,
                        Collections.singletonMap("openvinoModel", modelName));
            } catch (IOException e) {
                throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                        "OpenVINO generation failed: " + e.getMessage(), e);
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }

        @Override
        public TokenStream stream(GenerationRequest request) {
            requireOpen("stream");
            final Map<String, Object> payload = chatPayload(request, true);
            final TokenStreamPublisher publisher = new TokenStreamPublisher();
            final AtomicBoolean cancelled = new AtomicBoolean(false);
            final AtomicReference<HttpURLConnection> active = new AtomicReference<HttpURLConnection>();
            publisher.onCancel(new Runnable() {
                @Override
                public void run() {
                    cancelled.set(true);
                    HttpURLConnection c = active.get();
                    if (c != null) {
                        disconnectAsync(c);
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
                        "OpenVINO stream rejected: executor saturated", saturated));
            }
            return publisher.stream();
        }

        public EmbeddingResponse embed(EmbeddingRequest request) {
            requireOpen("embed");
            HttpURLConnection conn = null;
            try {
                Map<String, Object> payload = new LinkedHashMap<String, Object>();
                payload.put("model", modelName);
                payload.put("input", request.texts());
                String json = mapper.writeValueAsString(payload);
                conn = openPost(baseUrl + "/v3/embeddings", json, "application/json");
                int status = conn.getResponseCode();
                String body = readBounded(status >= 400 ? conn.getErrorStream() : conn.getInputStream());
                if (status < 200 || status >= 300) {
                    throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                            "OVMS /v3/embeddings returned HTTP " + status + ": " + body,
                            "Verify embedding model '" + modelName + "' is served by OVMS.");
                }
                JsonNode root = mapper.readTree(body);
                List<float[]> vectors = new ArrayList<float[]>();
                JsonNode data = root.path("data");
                if (data.isArray()) {
                    for (JsonNode entry : data) {
                        JsonNode emb = entry.path("embedding");
                        float[] vec = new float[emb.size()];
                        for (int i = 0; i < emb.size(); i++) {
                            vec[i] = (float) emb.get(i).asDouble();
                        }
                        vectors.add(vec);
                    }
                }
                return new EmbeddingResponse(vectors);
            } catch (IOException e) {
                throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                        "OpenVINO embedding failed: " + e.getMessage(), e);
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }

        private void streamSse(TokenStreamPublisher publisher, Map<String, Object> payload,
                               AtomicBoolean cancelled, AtomicReference<HttpURLConnection> active) {
            HttpURLConnection conn = null;
            try {
                String json = mapper.writeValueAsString(payload);
                conn = openPost(baseUrl + "/v3/chat/completions", json, "text/event-stream");
                active.set(conn);
                liveStreams.add(conn);
                int status = conn.getResponseCode();
                if (status < 200 || status >= 300) {
                    publisher.fail(new InferenceException(ErrorCode.INFERENCE_STREAM_FAILED,
                            "OVMS stream returned HTTP " + status, "Check OVMS server logs."));
                    return;
                }
                BufferedReader reader = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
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
                        JsonNode node = mapper.readTree(data);
                        String delta = node.path("choices").path(0).path("delta").path("content").asText("");
                        if (!delta.isEmpty()) {
                            publisher.publish(delta);
                        }
                    }
                } finally {
                    reader.close();
                }
                if (!cancelled.get()) {
                    publisher.complete(FinishReason.STOP, -1L, -1L);
                }
            } catch (Exception e) {
                if (!cancelled.get()) {
                    publisher.fail(new InferenceException(ErrorCode.INFERENCE_STREAM_FAILED,
                            "OpenVINO stream failed: " + e.getMessage(), e));
                }
            } finally {
                if (conn != null) {
                    liveStreams.remove(conn);
                    disconnectAsync(conn);
                }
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
            if (request.maxTokens() != null && request.maxTokens().intValue() > 0) {
                payload.put("max_tokens", request.maxTokens());
            }
            if (request.temperature() != null && request.temperature().doubleValue() >= 0.0) {
                payload.put("temperature", request.temperature());
            }
            return payload;
        }

        private void requireOpen(String op) {
            if (modelClosed || closed.get()) {
                throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                        "Cannot call " + op + " on a closed OpenVINO model", "Reload the model first.");
            }
        }

        @Override
        public void close() {
            modelClosed = true;
        }
    }

    private HttpURLConnection openPost(String url, String json, String accept) throws IOException {
        HttpGuards.requirePublicHttpUrl(url);
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(15_000);
        conn.setReadTimeout(120_000);
        conn.setRequestProperty("Accept", accept);
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        if (apiKey != null && !apiKey.isEmpty()) {
            conn.setRequestProperty("Authorization", "Bearer " + apiKey);
        }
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
                    throw new IOException("OpenVINO response exceeded " + MAX_RESPONSE_BYTES + " bytes");
                }
                out.write(buf, 0, n);
            }
        } finally {
            in.close();
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
}
