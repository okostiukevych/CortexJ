package io.cortexj.a2a;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.Consumer;

/**
 * Embedded A2A (Agent-to-Agent) HTTP server (#268).
 *
 * <p>Publishes {@code /.well-known/agent.json} and handles JSON-RPC 2.0
 * endpoints at {@code /a2a}: {@code tasks/send}, {@code tasks/sendSubscribe}
 * (Server-Sent Events), {@code tasks/get}, and {@code tasks/cancel}.</p>
 */
public final class A2aServer implements AutoCloseable {

    public static final int DEFAULT_MAX_PAYLOAD_BYTES = 4 * 1024 * 1024;

    /**
     * Task handler receiving {@code (inputText, context)} and returning the final output string.
     */
    @FunctionalInterface
    public interface TaskHandler {
        String handle(String input, TaskContext context) throws Exception;
    }

    /**
     * Execution context passed to {@link TaskHandler} for streaming updates and cancellation checks.
     */
    public static final class TaskContext {
        private final String taskId;
        private final AtomicBoolean cancelled;
        private final Consumer<String> progressSink;

        TaskContext(String taskId, AtomicBoolean cancelled, Consumer<String> progressSink) {
            this.taskId = taskId;
            this.cancelled = cancelled;
            this.progressSink = progressSink;
        }

        public String taskId() {
            return taskId;
        }

        public boolean isCancelled() {
            return cancelled.get() || Thread.currentThread().isInterrupted();
        }

        public void emitProgress(String partialOutput) {
            if (progressSink != null) {
                progressSink.accept(partialOutput == null ? "" : partialOutput);
            }
        }
    }

    private final AgentCard card;
    private final TaskHandler handler;
    private final int maxPayloadBytes;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, A2aTask> tasks = new ConcurrentHashMap<>();
    private final Map<String, AtomicBoolean> cancelFlags = new ConcurrentHashMap<>();
    private final Map<String, Thread> activeThreads = new ConcurrentHashMap<>();
    private volatile HttpServer httpServer;
    private volatile ExecutorService executor;

    public A2aServer(AgentCard card, TaskHandler handler) {
        this(card, handler, DEFAULT_MAX_PAYLOAD_BYTES);
    }

    public A2aServer(AgentCard card, TaskHandler handler, int maxPayloadBytes) {
        if (card == null || handler == null) {
            throw new IllegalArgumentException("card and handler must not be null");
        }
        this.card = card;
        this.handler = handler;
        this.maxPayloadBytes = maxPayloadBytes > 0 ? maxPayloadBytes : DEFAULT_MAX_PAYLOAD_BYTES;
    }

    /**
     * Convenience factory for simple stateless handlers.
     */
    public static A2aServer simple(AgentCard card, BiFunction<String, String, String> fn) {
        return new A2aServer(card, (input, ctx) -> fn.apply(ctx.taskId(), input));
    }

    /**
     * Starts the A2A server on {@code 127.0.0.1:<port>} (pass {@code 0} for ephemeral port).
     */
    public int start(int port) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        ExecutorService pool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "cortexj-a2a-worker");
            t.setDaemon(true);
            return t;
        });
        server.setExecutor(pool);
        server.createContext("/.well-known/agent.json", this::handleAgentCard);
        server.createContext("/a2a", this::handleJsonRpcExchange);
        server.start();
        this.executor = pool;
        this.httpServer = server;
        return server.getAddress().getPort();
    }

    private void handleAgentCard(HttpExchange exchange) throws IOException {
        try {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, "{\"error\":\"Method Not Allowed\"}");
                return;
            }
            ObjectNode node = mapper.createObjectNode();
            node.put("name", card.name());
            node.put("description", card.description());
            node.put("url", card.url());
            node.put("version", card.version());
            ObjectNode caps = node.putObject("capabilities");
            caps.put("streaming", card.streaming());
            ArrayNode skills = node.putArray("skills");
            for (String skill : card.skills()) {
                skills.add(skill);
            }
            sendJson(exchange, 200, mapper.writeValueAsString(node));
        } finally {
            exchange.close();
        }
    }

    private void handleJsonRpcExchange(HttpExchange exchange) throws IOException {
        try {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, "{\"error\":\"Method Not Allowed\"}");
                return;
            }
            byte[] bodyBytes;
            try {
                bodyBytes = readBounded(exchange.getRequestBody(), maxPayloadBytes);
            } catch (IOException tooLarge) {
                sendJson(exchange, 413, "{\"error\":\"Payload too large\"}");
                return;
            }
            JsonNode req = mapper.readTree(new String(bodyBytes, StandardCharsets.UTF_8));
            JsonNode id = req.get("id");
            String method = req.path("method").asText("");
            JsonNode params = req.path("params");

            if ("tasks/sendSubscribe".equals(method)) {
                handleSendSubscribe(exchange, id, params);
                return;
            }

            ObjectNode resp = mapper.createObjectNode();
            resp.put("jsonrpc", "2.0");
            if (id != null) {
                resp.set("id", id);
            }

            switch (method) {
                case "tasks/send": {
                    String taskId = params.path("id").asText("");
                    if (taskId.isEmpty()) {
                        taskId = UUID.randomUUID().toString();
                    }
                    String input = extractInputText(params);
                    A2aTask result = executeTask(taskId, input, null);
                    resp.set("result", toTaskJson(result));
                    break;
                }
                case "tasks/get": {
                    String taskId = params.path("id").asText("");
                    A2aTask found = tasks.get(taskId);
                    if (found == null) {
                        setError(resp, -32001, "Task not found: " + taskId);
                    } else {
                        resp.set("result", toTaskJson(found));
                    }
                    break;
                }
                case "tasks/cancel": {
                    String taskId = params.path("id").asText("");
                    A2aTask existing = tasks.get(taskId);
                    if (existing == null) {
                        setError(resp, -32001, "Task not found: " + taskId);
                    } else {
                        AtomicBoolean flag = cancelFlags.get(taskId);
                        if (flag != null) {
                            flag.set(true);
                        }
                        Thread worker = activeThreads.get(taskId);
                        if (worker != null) {
                            worker.interrupt();
                        }
                        A2aTask canceled = new A2aTask(taskId, A2aTaskState.CANCELED, existing.output());
                        tasks.put(taskId, canceled);
                        resp.set("result", toTaskJson(canceled));
                    }
                    break;
                }
                default:
                    setError(resp, -32601, "Method not found: " + method);
            }
            sendJson(exchange, 200, mapper.writeValueAsString(resp));
        } finally {
            exchange.close();
        }
    }

    private void handleSendSubscribe(HttpExchange exchange, JsonNode id, JsonNode params) throws IOException {
        String taskId = params.path("id").asText("");
        if (taskId.isEmpty()) {
            taskId = UUID.randomUUID().toString();
        }
        String input = extractInputText(params);

        exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-cache");
        exchange.sendResponseHeaders(200, 0);

        try (OutputStream os = exchange.getResponseBody()) {
            final String fid = taskId;
            writeSseEvent(os, id, new A2aTask(fid, A2aTaskState.SUBMITTED, ""));
            A2aTask finalTask = executeTask(fid, input, partial -> {
                try {
                    writeSseEvent(os, id, new A2aTask(fid, A2aTaskState.WORKING, partial));
                } catch (IOException ignored) {
                    // client disconnected
                }
            });
            writeSseEvent(os, id, finalTask);
        }
    }

    private void writeSseEvent(OutputStream os, JsonNode id, A2aTask task) throws IOException {
        ObjectNode envelope = mapper.createObjectNode();
        envelope.put("jsonrpc", "2.0");
        if (id != null) {
            envelope.set("id", id);
        }
        envelope.set("result", toTaskJson(task));
        String chunk = "event: status\ndata: " + mapper.writeValueAsString(envelope) + "\n\n";
        os.write(chunk.getBytes(StandardCharsets.UTF_8));
        os.flush();
    }

    private A2aTask executeTask(String taskId, String input, Consumer<String> progressSink) {
        AtomicBoolean cancelled = new AtomicBoolean(false);
        cancelFlags.put(taskId, cancelled);
        activeThreads.put(taskId, Thread.currentThread());
        tasks.put(taskId, new A2aTask(taskId, A2aTaskState.WORKING, ""));
        try {
            TaskContext ctx = new TaskContext(taskId, cancelled, progressSink);
            String out = handler.handle(input, ctx);
            boolean wasInterrupted = Thread.interrupted();
            if (cancelled.get() || wasInterrupted) {
                A2aTask canceled = new A2aTask(taskId, A2aTaskState.CANCELED, out == null ? "" : out);
                tasks.put(taskId, canceled);
                return canceled;
            }
            A2aTask completed = new A2aTask(taskId, A2aTaskState.COMPLETED, out == null ? "" : out);
            tasks.put(taskId, completed);
            return completed;
        } catch (InterruptedException interrupted) {
            // Clear interrupt flag so the HTTP worker can still send the CANCELED JSON-RPC reply
            A2aTask canceled = new A2aTask(taskId, A2aTaskState.CANCELED, "");
            tasks.put(taskId, canceled);
            return canceled;
        } catch (Exception ex) {
            if (cancelled.get()) {
                A2aTask canceled = new A2aTask(taskId, A2aTaskState.CANCELED, "");
                tasks.put(taskId, canceled);
                return canceled;
            }
            A2aTask failed = new A2aTask(taskId, A2aTaskState.FAILED,
                    ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage());
            tasks.put(taskId, failed);
            return failed;
        } finally {
            activeThreads.remove(taskId);
            cancelFlags.remove(taskId);
        }
    }

    private static String extractInputText(JsonNode params) {
        if (params.has("input")) {
            return params.path("input").asText("");
        }
        JsonNode parts = params.path("message").path("parts");
        if (parts.isArray() && parts.size() > 0) {
            return parts.get(0).path("text").asText("");
        }
        return "";
    }

    private ObjectNode toTaskJson(A2aTask task) {
        ObjectNode node = mapper.createObjectNode();
        node.put("id", task.id());
        ObjectNode status = node.putObject("status");
        status.put("state", task.state().name());
        node.put("output", task.output());
        return node;
    }

    private static void setError(ObjectNode resp, int code, String message) {
        ObjectNode err = resp.putObject("error");
        err.put("code", code);
        err.put("message", message);
    }

    private static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) {
                throw new IOException("Request payload exceeds limit");
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static void sendJson(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    @Override
    public void close() {
        HttpServer s = httpServer;
        if (s != null) {
            httpServer = null;
            s.stop(0);
        }
        ExecutorService pool = executor;
        if (pool != null) {
            executor = null;
            pool.shutdownNow();
        }
    }
}
