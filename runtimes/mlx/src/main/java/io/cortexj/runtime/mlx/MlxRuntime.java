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
            models.add(model);
            return model;
        } catch (IOException e) {
            throw new ModelLoadException(ErrorCode.LOAD_FAILED,
                    "Failed to launch Apple MLX server for " + modelRef + ": " + e.getMessage(), e);
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        for (MlxModel m : models) {
            m.close();
        }
        models.clear();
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
                        "MLX IO executor saturated", saturated));
                return failed;
            }
        }

        @Override
        public GenerationResponse generate(GenerationRequest request) {
            requireOpen("generate");
            HttpURLConnection conn = null;
            try {
                String json = mapper.writeValueAsString(chatPayload(request, false));
                conn = openPost(endpoint.baseUrl() + "/v1/chat/completions", json, "application/json");
                int status = conn.getResponseCode();
                InputStream in = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
                String body = readBounded(in);
                if (status < 200 || status >= 300) {
                    throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                            "MLX server returned HTTP " + status + ": " + body,
                            "Check mlx_lm.server logs for model " + modelRef + ".");
                }
                JsonNode root = mapper.readTree(body);
                String text = root.path("choices").path(0).path("message").path("content").asText("");
                int prompt = root.path("usage").path("prompt_tokens").asInt(0);
                int completion = root.path("usage").path("completion_tokens").asInt(0);
                TokenUsage usage = (prompt == 0 && completion == 0) ? TokenUsage.unknown() : new TokenUsage(prompt, completion);
                return new GenerationResponse(text, FinishReason.STOP, usage,
                        Collections.singletonMap("mlxModel", modelRef));
            } catch (IOException e) {
                throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                        "MLX generation failed: " + e.getMessage(), e);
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
                    final HttpURLConnection c = active.get();
                    if (c != null) {
                        Thread t = new Thread(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    c.disconnect();
                                } catch (RuntimeException ignored) {
                                }
                            }
                        }, "cortexj-mlx-disconnect");
                        t.setDaemon(true);
                        t.start();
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
                        "MLX stream rejected: executor saturated", saturated));
            }
            return publisher.stream();
        }

        private void streamSse(TokenStreamPublisher publisher, Map<String, Object> payload,
                               AtomicBoolean cancelled, AtomicReference<HttpURLConnection> active) {
            HttpURLConnection conn = null;
            try {
                String json = mapper.writeValueAsString(payload);
                conn = openPost(endpoint.baseUrl() + "/v1/chat/completions", json, "text/event-stream");
                active.set(conn);
                int status = conn.getResponseCode();
                if (status < 200 || status >= 300) {
                    publisher.fail(new InferenceException(ErrorCode.INFERENCE_STREAM_FAILED,
                            "MLX stream returned HTTP " + status, "Check mlx_lm.server logs."));
                    return;
                }
                BufferedReader reader = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
                try {
                    String line;
                    while (!cancelled.get() && !modelClosed.get() && (line = reader.readLine()) != null) {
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
                            "MLX stream failed: " + e.getMessage(), e));
                }
            } finally {
                if (conn != null) {
                    conn.disconnect();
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
            if (!modelClosed.compareAndSet(false, true)) {
                return;
            }
            models.remove(this);
            try {
                endpoint.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static HttpURLConnection openPost(String url, String json, String accept) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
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
