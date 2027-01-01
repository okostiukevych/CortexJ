package io.cortexj.runtime.llamacpp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.cortexj.ErrorCode;
import io.cortexj.error.CortexJException;
import io.cortexj.error.InferenceException;
import io.cortexj.inference.FinishReason;
import io.cortexj.inference.GenerationRequest;
import io.cortexj.inference.GenerationResponse;
import io.cortexj.inference.InferenceRequest;
import io.cortexj.inference.InferenceResponse;
import io.cortexj.stream.StreamCompletion;
import io.cortexj.inference.TextGenerationCapability;
import io.cortexj.inference.TokenUsage;
import io.cortexj.model.ModelCapabilities;
import io.cortexj.model.TaskCapability;
import io.cortexj.spi.runtime.RuntimeModel;
import io.cortexj.stream.StreamSubscription;
import io.cortexj.stream.Token;
import io.cortexj.stream.TokenConsumer;
import io.cortexj.stream.TokenStream;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

final class LlamaServerModel implements RuntimeModel, TextGenerationCapability {

    private static final int CONNECT_TIMEOUT = 15_000;
    private static final int READ_TIMEOUT = 300_000;
    private static final int SSE_POLL_MILLIS = 2_000;
    private static final long SSE_IDLE_CEILING_MILLIS = 300_000L;

    private static InferenceException closedDuringStream() {
        return new InferenceException(ErrorCode.INFERENCE_CANCELLED,
                "the model was closed while the stream was active",
                "Subscribe again after re-loading the model.");
    }

    private static boolean isConnectionRefused(IOException e) {
        String message = e.getMessage();
        return message != null && message.contains("Connection refused");
    }

    private final SharedEndpointRegistry.SharedEndpoint endpoint;
    private final ExecutorService ioExecutor;
    private final boolean ownsExecutor;
    private final ObjectMapper mapper = new ObjectMapper();
    private final java.util.concurrent.atomic.AtomicBoolean closed =
            new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.Set<LlamaServerTokenStream> liveStreams =
            java.util.Collections.newSetFromMap(
                    new java.util.concurrent.ConcurrentHashMap<LlamaServerTokenStream, Boolean>());

    LlamaServerModel(SharedEndpointRegistry.SharedEndpoint endpoint, ExecutorService executor) {
        this.endpoint = endpoint;
        this.ownsExecutor = executor == null;
        this.ioExecutor = executor == null ? fallbackIoExecutor() : executor;
    }

    static ExecutorService fallbackIoExecutor() {
        // audit 2026-10-07 (#146): bounded fallback pool - an unbounded SSE
        // backlog used to grow the heap instead of failing fast
        return new java.util.concurrent.ThreadPoolExecutor(
                Math.max(8, 2 * Runtime.getRuntime().availableProcessors()),
                Math.max(8, 2 * Runtime.getRuntime().availableProcessors()),
                60L, java.util.concurrent.TimeUnit.SECONDS,
                new java.util.concurrent.LinkedBlockingQueue<Runnable>(256),
                io.cortexj.spi.platform.PlatformModule.daemonThreadFactory("cortexj-llama-sse"),
                new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
    }

    @Override
    public ModelCapabilities capabilities() {
        return ModelCapabilities.of(java.util.Collections.singleton(TaskCapability.TEXT_GENERATION),
                true, false, 8);
    }

    @Override
    public InferenceResponse execute(InferenceRequest request) {
        GenerationResponse response = generate(GenerationRequest.prompt(request.singleInput()));
        Map<String, Object> metadata = new LinkedHashMap<String, Object>();
        if (response.usage() != null) {
            metadata.put("outputTokens", Long.valueOf(response.usage().outputTokens()));
        }
        return new InferenceResponse(
                java.util.Collections.singletonList(response.text()), metadata);
    }

    @Override
    public java.util.concurrent.CompletionStage<InferenceResponse> executeAsync(
            final InferenceRequest request) {
        // audit 2026-10-08: saturation must surface as a failed future, not
        // a synchronous throw from an async contract
        try {
            return java.util.concurrent.CompletableFuture.supplyAsync(
                    new java.util.function.Supplier<InferenceResponse>() {
                        @Override
                        public InferenceResponse get() {
                            return execute(request);
                        }
                    }, ioExecutor);
        } catch (java.util.concurrent.RejectedExecutionException saturated) {
            java.util.concurrent.CompletableFuture<InferenceResponse> rejected =
                    new java.util.concurrent.CompletableFuture<InferenceResponse>();
            rejected.completeExceptionally(new InferenceException(ErrorCode.INFERENCE_FAILED,
                    "llama-server runtime overloaded: too many concurrent executions ("
                            + saturated.getMessage() + ").",
                    "Await or cancel an in-flight call before submitting more."));
            return rejected;
        }
    }

    @Override
    public GenerationResponse generate(GenerationRequest request) {
        requireOpen();
        try {
            boolean raw = rawPrompt(request);
            String body = postJson(completionPath(raw), payload(request, false, raw), true);
            JsonNode root = mapper.readTree(body);
            JsonNode choices = root.path("choices");
            if (!choices.isArray() || choices.size() == 0) {
                throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                        "llama-server returned no completions",
                        "Check the llama-server logs and the model file.");
            }
            JsonNode content = raw ? choices.get(0).path("text") : choices.get(0).path("message").path("content");
            if (raw && !content.isTextual()) {
                throw new InferenceException(ErrorCode.INFERENCE_FAILED, "Missing raw completion text");
            }
            String text = content.asText("");
            TokenUsage usage = usageOf(root.path("usage"));
            return new GenerationResponse(text, FinishReason.STOP, usage, null);
        } catch (InferenceException e) {
            throw e;
        } catch (IOException e) {
            if (isConnectionRefused(e)) {
                // audit #110: a dead llama-server used to leave the handle READY
                // and every call failing connection-refused forever - fail the
                // model fast (releasing the endpoint so the next load respawns
                // it) with an actionable remediation instead
                endpoint.evict();
                close();
                InferenceException failure = new InferenceException(ErrorCode.INFERENCE_FAILED,
                        "the llama-server process behind this model is unreachable (connection refused)",
                        "The llama-server process appears to have died; re-load the model - "
                                + "the next load respawns the endpoint. This handle now fails "
                                + "fast instead of returning connection-refused forever.");
                failure.detail("endpoint", endpoint.baseUrl());
                throw failure;
            }
            InferenceException failure = new InferenceException(ErrorCode.INFERENCE_FAILED,
                    "llama-server generation failed: " + e.getMessage(),
                    "Check that the managed llama-server process is alive.");
            failure.detail("endpoint", endpoint.baseUrl());
            throw failure;
        }
    }

    @Override
    public TokenStream stream(GenerationRequest request) {
        requireOpen();
        return new LlamaServerTokenStream(request, rawPrompt(request));
    }

    private final class LlamaServerTokenStream implements TokenStream {

        private final GenerationRequest request;
        private final boolean raw;
        private final AtomicBoolean subscribed = new AtomicBoolean(false);
        private final AtomicLong emitted = new AtomicLong();
        // audit H-3: the cancelled flag is now actually read by the SSE loop,
        // and cancel()/close() disconnect the in-flight connection so the
        // SSE worker is released instead of reading a dropped completion
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private volatile java.net.Socket activeSocket;

        LlamaServerTokenStream(GenerationRequest request, boolean raw) {
            this.raw = raw;
            this.request = request;
        }

        @Override
        public StreamSubscription subscribe(final TokenConsumer consumer) {
            if (consumer == null) {
                throw new IllegalArgumentException("Token consumer must not be null");
            }
            if (!subscribed.compareAndSet(false, true)) {
                throw new IllegalStateException("Token stream supports a single subscription");
            }
            liveStreams.add(LlamaServerTokenStream.this);
            try {
                ioExecutor.execute(new Runnable() {
                    @Override
                    public void run() {
                        runSse(consumer);
                    }
                });
            } catch (java.util.concurrent.RejectedExecutionException saturated) {
                liveStreams.remove(LlamaServerTokenStream.this);
                consumer.onError(new InferenceException(ErrorCode.INFERENCE_STREAM_FAILED,
                        "Stream rejected: the IO executor queue is saturated ("
                                + saturated.getMessage() + ").",
                        "Retry when in-flight streams drain or reduce concurrent streams."));
            }
            return new StreamSubscription() {
                private final AtomicBoolean subscriptionCancelled = new AtomicBoolean(false);

                @Override
                public void cancel() {
                    if (subscriptionCancelled.compareAndSet(false, true)) {
                        abort();
                    }
                }

                @Override
                public boolean isCancelled() {
                    return subscriptionCancelled.get();
                }
            };
        }

        private void abort() {
            cancelled.set(true);
            java.net.Socket socket = activeSocket;
            if (socket != null) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                    // best-effort unblock of an in-flight read
                }
            }
        }

        private void runSse(TokenConsumer consumer) {
            java.net.Socket socket = null;
            try {
                // model close sets `closed` first and then aborts each stream
                // (which also sets `cancelled`), so `closed` must win the check
                // ordering - a user cancel sets only `cancelled`
                if (closed.get()) {
                    // audit #95: a close must not swallow the terminal - the
                    // subscriber would hang waiting for a signal forever
                    consumer.onError(closedDuringStream());
                    return;
                }
                if (cancelled.get()) {
                    return;
                }
                URL url = new URL(endpoint.baseUrl() + completionPath(raw));
                socket = openSseSocket(url);
                activeSocket = socket;
                if (closed.get()) {
                    closeQuietly(socket);
                    consumer.onError(closedDuringStream());
                    return;
                }
                if (cancelled.get()) {
                    closeQuietly(socket);
                    return;
                }
                // Poll-style SO_TIMEOUT lets the loop wake every 2s to observe
                // cancel()/close() while allowing prefill (waiting for the HTTP
                // status line) and token streaming to wait up to SSE_IDLE_CEILING_MILLIS
                // without aborting on a slow prefill (audit H-18 + audit #95).
                socket.setSoTimeout(SSE_POLL_MILLIS);
                byte[] body = mapper.writeValueAsBytes(payload(request, true, raw));
                String hostHeader = url.getPort() > 0
                        ? url.getHost() + ":" + url.getPort()
                        : url.getHost();
                String path = url.getFile() == null || url.getFile().isEmpty()
                        ? completionPath(raw)
                        : url.getFile();
                StringBuilder headers = new StringBuilder(256);
                headers.append("POST ").append(path).append(" HTTP/1.1\r\n");
                headers.append("Host: ").append(hostHeader).append("\r\n");
                headers.append("Content-Type: application/json\r\n");
                headers.append("Accept: text/event-stream\r\n");
                headers.append("Connection: close\r\n");
                headers.append("Content-Length: ").append(body.length).append("\r\n\r\n");
                OutputStream output = socket.getOutputStream();
                output.write(headers.toString().getBytes(StandardCharsets.ISO_8859_1));
                output.write(body);
                output.flush();

                java.io.InputStream rawIn = socket.getInputStream();
                long lastActivity = System.currentTimeMillis();
                String statusLine = readHttpLine(rawIn, lastActivity, cancelled, closed);
                if (closed.get()) {
                    consumer.onError(closedDuringStream());
                    return;
                }
                if (cancelled.get()) {
                    return;
                }
                if (statusLine == null) {
                    throw new IOException("llama-server closed connection before HTTP status line");
                }
                int statusCode = parseHttpStatus(statusLine);
                boolean chunked = false;
                while (true) {
                    String headerLine = readHttpLine(rawIn, lastActivity, cancelled, closed);
                    if (closed.get()) {
                        consumer.onError(closedDuringStream());
                        return;
                    }
                    if (cancelled.get()) {
                        return;
                    }
                    if (headerLine == null || headerLine.isEmpty()) {
                        break;
                    }
                    lastActivity = System.currentTimeMillis();
                    int colon = headerLine.indexOf(':');
                    if (colon > 0) {
                        String headerName = headerLine.substring(0, colon).trim();
                        String headerValue = headerLine.substring(colon + 1).trim();
                        if ("Transfer-Encoding".equalsIgnoreCase(headerName)
                                && headerValue.toLowerCase(java.util.Locale.ROOT).contains("chunked")) {
                            chunked = true;
                        }
                    }
                }
                if (statusCode != 200) {
                    throw new IOException("HTTP " + statusCode
                            + " from llama-server streaming endpoint");
                }
                TokenUsage usage = TokenUsage.unknown();
                FinishReason finishReason = null;
                java.io.InputStream bodyStream = chunked
                        ? new ChunkedInputStream(rawIn, cancelled, closed)
                        : rawIn;
                try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                        bodyStream, StandardCharsets.UTF_8))) {
                    lastActivity = System.currentTimeMillis();
                    while (!cancelled.get() && !closed.get()) {
                        String line;
                        try {
                            line = reader.readLine();
                        } catch (java.net.SocketTimeoutException idle) {
                            if (System.currentTimeMillis() - lastActivity >= SSE_IDLE_CEILING_MILLIS) {
                                throw new IOException("llama-server stream produced no data for "
                                        + SSE_IDLE_CEILING_MILLIS + " ms");
                            }
                            continue;
                        }
                        if (line == null) {
                            break;
                        }
                        lastActivity = System.currentTimeMillis();
                        if (!line.startsWith("data:")) {
                            continue;
                        }
                        String data = line.substring(5).trim();
                        if (data.equals("[DONE]")) {
                            if (finishReason == null) {
                                finishReason = FinishReason.STOP;
                            }
                            break;
                        }
                        JsonNode chunk = mapper.readTree(data);
                        if (chunk.hasNonNull("error")) {
                            throw new InferenceException(ErrorCode.INFERENCE_STREAM_FAILED,
                                    "llama-server reported a streaming error.");
                        }
                        JsonNode choice = chunk.path("choices").path(0);
                        JsonNode delta = raw ? choice.path("text") : choice.path("delta").path("content");
                        if (raw && !choice.isMissingNode() && !delta.isTextual()
                                && !choice.hasNonNull("finish_reason")) {
                            throw new InferenceException(ErrorCode.INFERENCE_STREAM_FAILED,
                                    "Missing raw completion text in stream");
                        }
                        if (!delta.isMissingNode() && !delta.isNull()) {
                            String token = delta.asText("");
                            if (!token.isEmpty()) {
                                emitted.incrementAndGet();
                                consumer.onToken(new Token(token, (int) emitted.get(),
                                        java.util.Collections.<String, String>emptyMap()));
                            }
                        }
                        JsonNode stop = choice.path("finish_reason");
                        if (stop.isTextual() && !stop.asText().trim().isEmpty()) {
                            finishReason = finishReasonOf(stop.asText());
                        }
                        JsonNode chunkUsage = chunk.path("usage");
                        if (!chunkUsage.isMissingNode() && !chunkUsage.isNull()) {
                            usage = usageOf(chunkUsage);
                        }
                    }
                }
                if (closed.get()) {
                    // audit #95: model closed mid-stream - deliver a terminal
                    // instead of leaving the subscriber waiting forever (close
                    // sets both flags; `closed` must be checked first)
                    consumer.onError(closedDuringStream());
                    return;
                }
                if (cancelled.get()) {
                    return;
                }
                if (finishReason == null) {
                    throw new InferenceException(ErrorCode.INFERENCE_STREAM_FAILED,
                            "llama-server stream ended before a completion marker.");
                }
                consumer.onComplete(new StreamCompletion(finishReason, usage));
            } catch (java.io.IOException | RuntimeException e) {
                // audit 2026-10-10 (SpotBugs REC): catch the concrete failure
                // classes; Errors propagate untouched
                if (e instanceof java.io.IOException && isConnectionRefused((java.io.IOException) e)) {
                    // audit #110: a dead llama-server fails the model fast and
                    // releases the endpoint (the next load respawns it) instead
                    // of leaving the handle READY and every call failing
                    // connection-refused forever
                    endpoint.evict();
                    close();
                    InferenceException failure = new InferenceException(ErrorCode.INFERENCE_FAILED,
                            "the llama-server process behind this model is unreachable (connection refused)",
                            "The llama-server process appears to have died; re-load the model - "
                                    + "the next load respawns the endpoint.");
                    failure.detail("endpoint", endpoint.baseUrl());
                    consumer.onError(failure);
                    return;
                }
                if (closed.get()) {
                    // audit #95: the disconnect came from model/handle close
                    consumer.onError(closedDuringStream());
                    return;
                }
                if (cancelled.get()) {
                    // deliberately cancelled by the user: no error delivery, thread released
                    return;
                }
                CortexJException failure = e instanceof CortexJException
                        ? (CortexJException) e
                        : new InferenceException(ErrorCode.INFERENCE_FAILED,
                                "llama-server streaming failed: " + e.getMessage(),
                                "Check that the managed llama-server process is alive.");
                failure.detail("endpoint", endpoint.baseUrl());
                consumer.onError(failure);
            } finally {
                liveStreams.remove(LlamaServerTokenStream.this);
                activeSocket = null;
                closeQuietly(socket);
            }
        }

        @Override
        public void close() {
            abort();
        }
    }

    private static boolean rawPrompt(GenerationRequest request) {
        Map<String, Object> options = request.runtimeOptions() == null
                ? null : request.runtimeOptions().asMap().get("llamacpp");
        if (options == null || !options.containsKey("rawPrompt")) return false;
        Object value = options.get("rawPrompt");
        if (!(value instanceof Boolean)) {
            throw new InferenceException(ErrorCode.INFERENCE_FAILED, "llamacpp rawPrompt must be a boolean");
        }
        if (Boolean.TRUE.equals(value) && (request.isChat() || !request.tools().isEmpty())) {
            throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                    "llamacpp rawPrompt requires a plain prompt without messages or tools");
        }
        return Boolean.TRUE.equals(value);
    }

    private static String completionPath(boolean raw) {
        return raw ? "/v1/completions" : "/v1/chat/completions";
    }

    private Map<String, Object> payload(GenerationRequest request, boolean stream, boolean raw) {
        Map<String, Object> payload = new LinkedHashMap<String, Object>();
        payload.put("model", "local");
        if (raw) {
            payload.put("prompt", request.prompt());
            if (request.seed() != null) payload.put("seed", request.seed());
            if (request.topK() != null) payload.put("top_k", request.topK());
            if (!request.stopSequences().isEmpty()) payload.put("stop", request.stopSequences());
        } else {
            java.util.List<Map<String, String>> messages = new java.util.ArrayList<Map<String, String>>();
            for (io.cortexj.model.ChatMessage message : request.messages()) {
                Map<String, String> mapped = new LinkedHashMap<String, String>();
                mapped.put("role", message.role().name().toLowerCase(java.util.Locale.ROOT));
                mapped.put("content", message.content());
                messages.add(mapped);
            }
            if (messages.isEmpty()) {
                messages.add(message("user", request.prompt()));
            }
            payload.put("messages", messages);
        }
        payload.put("stream", Boolean.valueOf(stream));
        if (request.temperature() != null) {
            payload.put("temperature", request.temperature());
        }
        if (request.maxTokens() != null) {
            payload.put("max_tokens", request.maxTokens());
        }
        if (request.topP() != null) {
            payload.put("top_p", request.topP());
        }
        if (stream) {
            payload.put("stream_options", java.util.Collections.singletonMap("include_usage", true));
        }
        return payload;
    }

    private static Map<String, String> message(String role, String content) {
        Map<String, String> mapped = new LinkedHashMap<String, String>();
        mapped.put("role", role);
        mapped.put("content", content == null ? "" : content);
        return mapped;
    }

    private String postJson(String path, Object payload, boolean expectOk) throws IOException {
        URL url = new URL(endpoint.baseUrl() + path);
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        try {
            connection.setConnectTimeout(CONNECT_TIMEOUT);
            connection.setReadTimeout(READ_TIMEOUT);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json");
            byte[] body = mapper.writeValueAsBytes(payload);
            try (OutputStream output = connection.getOutputStream()) {
                output.write(body);
            }
            int status = connection.getResponseCode();
            if (status != 200) {
                throw new IOException("HTTP " + status + " from llama-server");
            }
            return readAll(connection.getInputStream());
        } catch (IOException requestFailure) {
            connection.disconnect();
            throw requestFailure;
        } catch (RuntimeException requestFailure) {
            connection.disconnect();
            throw requestFailure;
        }
    }

    // audit #99: a hostile or misconfigured local endpoint must not stream an
    // unbounded body into the parent heap
    private static final int MAX_RESPONSE_BYTES = 64 * 1024 * 1024;

    private static String readAll(java.io.InputStream input) throws IOException {
        // audit L-6: explicit close - a mid-read exception must not leak the
        // response stream to the outer disconnect
        try (java.io.InputStream in = input) {
            java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int read;
            long total = 0L;
            while ((read = in.read(chunk)) >= 0) {
                total += read;
                if (total > MAX_RESPONSE_BYTES) {
                    throw new IOException("llama-server response body exceeds " + MAX_RESPONSE_BYTES
                            + " bytes; refusing to buffer it");
                }
                buffer.write(chunk, 0, read);
            }
            return new String(buffer.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static TokenUsage usageOf(JsonNode usage) {
        if (usage.isMissingNode() || usage.isNull()) {
            return TokenUsage.unknown();
        }
        long input = usage.path("prompt_tokens").asLong(-1L);
        long output = usage.path("completion_tokens").asLong(-1L);
        return input < 0 && output < 0 ? TokenUsage.unknown() : new TokenUsage(
                Math.max(input, 0L), Math.max(output, 0L));
    }

    private static FinishReason finishReasonOf(String value) {
        if ("length".equalsIgnoreCase(value)) {
            return FinishReason.LENGTH;
        }
        if ("content_filter".equalsIgnoreCase(value)) {
            return FinishReason.CONTENT_FILTER;
        }
        if ("tool_calls".equalsIgnoreCase(value) || "function_call".equalsIgnoreCase(value)) {
            return FinishReason.TOOL_CALL;
        }
        return FinishReason.STOP;
    }

    private void requireOpen() {
        if (closed.get()) {
            throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                    "model is closed", "Reopen the model handle.");
        }
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            // audit M-8: abort every in-flight SSE stream first - socket reads
            // never respond to interrupts, so a plain shutdown would leave the
            // SSE worker blocked for the full read timeout (and the
            // server-side generation running) when the endpoint is shared
            for (LlamaServerTokenStream stream : liveStreams) {
                stream.abort();
            }
            endpoint.release();
            if (ownsExecutor) {
                ioExecutor.shutdown();
                try {
                    if (!ioExecutor.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)) {
                        ioExecutor.shutdownNow();
                    }
                } catch (InterruptedException e) {
                    ioExecutor.shutdownNow();
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private static java.net.Socket openSseSocket(URL url) throws IOException {
        boolean https = "https".equalsIgnoreCase(url.getProtocol());
        int port = url.getPort() > 0 ? url.getPort() : (https ? 443 : 80);
        java.net.Socket plain = new java.net.Socket();
        try {
            plain.connect(new java.net.InetSocketAddress(url.getHost(), port), CONNECT_TIMEOUT);
            if (!https) {
                return plain;
            }
            javax.net.ssl.SSLSocketFactory factory =
                    (javax.net.ssl.SSLSocketFactory) javax.net.ssl.SSLSocketFactory.getDefault();
            return factory.createSocket(plain, url.getHost(), port, true);
        } catch (IOException | RuntimeException e) {
            closeQuietly(plain);
            throw e;
        }
    }

    private static void closeQuietly(java.net.Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // ignore close errors
            }
        }
    }

    private static String readHttpLine(java.io.InputStream in, long lastActivity,
                                       AtomicBoolean cancelled, AtomicBoolean closed) throws IOException {
        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream(128);
        while (!cancelled.get() && !closed.get()) {
            int b;
            try {
                b = in.read();
            } catch (java.net.SocketTimeoutException idle) {
                if (System.currentTimeMillis() - lastActivity >= SSE_IDLE_CEILING_MILLIS) {
                    throw new IOException("llama-server produced no HTTP response for "
                            + SSE_IDLE_CEILING_MILLIS + " ms");
                }
                continue;
            }
            if (b < 0) {
                return buf.size() == 0 ? null : new String(buf.toByteArray(), StandardCharsets.ISO_8859_1);
            }
            if (b == '\n') {
                byte[] bytes = buf.toByteArray();
                int len = bytes.length;
                if (len > 0 && bytes[len - 1] == '\r') {
                    len--;
                }
                return new String(bytes, 0, len, StandardCharsets.ISO_8859_1);
            }
            if (buf.size() >= 65_536) {
                throw new IOException("HTTP header line exceeded 64 KiB limit");
            }
            buf.write(b);
        }
        return null;
    }

    private static int parseHttpStatus(String statusLine) throws IOException {
        int firstSpace = statusLine.indexOf(' ');
        if (firstSpace < 0) {
            throw new IOException("malformed HTTP status line: " + statusLine);
        }
        int start = firstSpace + 1;
        while (start < statusLine.length() && statusLine.charAt(start) == ' ') {
            start++;
        }
        int end = statusLine.indexOf(' ', start);
        String codeText = end < 0 ? statusLine.substring(start) : statusLine.substring(start, end);
        try {
            return Integer.parseInt(codeText);
        } catch (NumberFormatException e) {
            throw new IOException("malformed HTTP status code: " + statusLine, e);
        }
    }

    private static final class ChunkedInputStream extends java.io.InputStream {
        private final java.io.InputStream delegate;
        private final AtomicBoolean cancelled;
        private final AtomicBoolean closed;
        private int remaining;
        private boolean eof;

        ChunkedInputStream(java.io.InputStream delegate, AtomicBoolean cancelled, AtomicBoolean closed) {
            this.delegate = delegate;
            this.cancelled = cancelled;
            this.closed = closed;
        }

        @Override
        public int read() throws IOException {
            byte[] single = new byte[1];
            int n = read(single, 0, 1);
            return n < 0 ? -1 : (single[0] & 0xFF);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (eof) {
                return -1;
            }
            if (len == 0) {
                return 0;
            }
            if (remaining == 0) {
                String sizeLine = readHttpLine(delegate, System.currentTimeMillis(), cancelled, closed);
                if (sizeLine == null) {
                    eof = true;
                    return -1;
                }
                int semi = sizeLine.indexOf(';');
                String hex = (semi < 0 ? sizeLine : sizeLine.substring(0, semi)).trim();
                int chunkSize;
                try {
                    chunkSize = Integer.parseInt(hex, 16);
                } catch (NumberFormatException e) {
                    throw new IOException("malformed HTTP chunk size: " + sizeLine, e);
                }
                if (chunkSize == 0) {
                    // consume trailing empty line / trailers
                    String trailer;
                    do {
                        trailer = readHttpLine(delegate, System.currentTimeMillis(), cancelled, closed);
                    } while (trailer != null && !trailer.isEmpty());
                    eof = true;
                    return -1;
                }
                remaining = chunkSize;
            }
            int toRead = Math.min(len, remaining);
            int n = delegate.read(b, off, toRead);
            if (n < 0) {
                eof = true;
                return -1;
            }
            remaining -= n;
            if (remaining == 0) {
                // consume trailing CRLF after chunk payload
                readHttpLine(delegate, System.currentTimeMillis(), cancelled, closed);
            }
            return n;
        }
    }
}
