package io.cortexj.a2a;

import io.cortexj.protocol.internal.Rpc;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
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
    private final ObjectMapper mapper = Rpc.mapper();
    private static final int MAX_TASKS = 256;
    // Keep workers available for get/cancel while every task handler is occupied.
    private static final int MAX_ACTIVE = 8;
    private final java.util.concurrent.Semaphore permits = new java.util.concurrent.Semaphore(MAX_ACTIVE);
    private final Map<String, Run> tasks = new java.util.LinkedHashMap<>();

    /** Mutate a task and its worker under one lock. Never interrupt a reassigned HTTP worker. */
    private static final class Run {
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private A2aTask task;
        private Thread worker;

        Run(String id) {
            task = new A2aTask(id, A2aTaskState.SUBMITTED, "");
        }

        synchronized A2aTask current() { return task; }

        synchronized boolean start() {
            if (cancelled.get()) return false;
            worker = Thread.currentThread();
            task = new A2aTask(task.id(), A2aTaskState.WORKING, "");
            return true;
        }

        synchronized A2aTask cancel() {
            if (task.state() == A2aTaskState.SUBMITTED || task.state() == A2aTaskState.WORKING) {
                cancelled.set(true);
                task = new A2aTask(task.id(), A2aTaskState.CANCELED, "");
                if (worker != null) worker.interrupt();
            }
            return task;
        }

        synchronized boolean finished() {
            return worker == null && task.state() != A2aTaskState.SUBMITTED;
        }

        synchronized A2aTask finish(A2aTaskState state, String text) {
            worker = null;
            if (cancelled.get()) {
                Thread.interrupted();
                return task;
            }
            task = new A2aTask(task.id(), state, text);
            return task;
        }
    }

    private synchronized Run reserve(String id) {
        if (httpServer == null || tasks.containsKey(id)) return null;
        if (tasks.size() >= MAX_TASKS) {
            var entries = tasks.values().iterator();
            while (entries.hasNext()) {
                if (entries.next().finished()) {
                    entries.remove();
                    break;
                }
            }
        }
        if (tasks.size() >= MAX_TASKS) return null;
        Run run = new Run(id);
        tasks.put(id, run);
        return run;
    }

    private synchronized Run find(String id) {
        return tasks.get(id);
    }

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
        if (maxPayloadBytes <= 0) throw new IllegalArgumentException("Expected positive payload limit");
        this.maxPayloadBytes = maxPayloadBytes;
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
    public synchronized int start(int port) throws IOException {
        if (httpServer != null) throw new IllegalStateException("A2A server already running");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        ExecutorService pool = Executors.newFixedThreadPool(MAX_ACTIVE + 2, r -> {
            Thread t = new Thread(r, "cortexj-a2a-worker");
            t.setDaemon(true);
            return t;
        });
        server.setExecutor(pool);
        server.createContext("/.well-known/agent.json", this::handleAgentCard);
        server.createContext("/a2a", this::handleJsonRpcExchange);
        this.executor = pool;
        this.httpServer = server;
        server.start();
        return server.getAddress().getPort();
    }

    private void handleAgentCard(HttpExchange exchange) throws IOException {
        try {
            if (!Rpc.accepts(exchange, "/.well-known/agent.json")) return;
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, "{\"error\":\"Method Not Allowed\"}");
                return;
            }
            ObjectNode node = mapper.createObjectNode();
            node.put("name", card.name());
            node.put("description", card.description());
            node.put("url", card.url().isBlank()
                    ? "http://127.0.0.1:" + exchange.getLocalAddress().getPort() + "/a2a" : card.url());
            node.put("version", card.version());
            ObjectNode caps = node.putObject("capabilities");
            caps.put("streaming", card.streaming());
            ArrayNode skills = node.putArray("skills");
            for (String skill : card.skills()) {
                skills.addObject().put("id", skill).put("name", skill).putArray("tags");
            }
            sendJson(exchange, 200, mapper.writeValueAsString(node));
        } finally {
            exchange.close();
        }
    }

    private void handleJsonRpcExchange(HttpExchange exchange) throws IOException {
        try {
            if (!Rpc.accepts(exchange, "/a2a")) return;
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            byte[] bytes;
            try {
                bytes = Rpc.readBounded(exchange.getRequestBody(), maxPayloadBytes);
            } catch (IOException tooLarge) {
                exchange.sendResponseHeaders(413, -1);
                return;
            }
            JsonNode request;
            try {
                request = mapper.readTree(bytes);
            } catch (IOException malformed) {
                sendJson(exchange, 200, Rpc.error(mapper, null, -32700, "Parse error").toString());
                return;
            }
            if (!Rpc.validRequest(request)) {
                sendJson(exchange, 200, Rpc.error(mapper, null, -32600, "Invalid request").toString());
                return;
            }
            JsonNode id = request.get("id");
            JsonNode params = request.path("params");
            String method = request.get("method").asText();
            boolean stream = method.equals("tasks/sendSubscribe");
            String taskId = params.path("id").asText("").trim();
            if ((params.has("id") && !params.get("id").isTextual()) || taskId.length() > 256) {
                sendJson(exchange, 200, Rpc.error(mapper, id, -32602, "Invalid task id").toString());
                return;
            }
            A2aTask task;
            if (method.equals("tasks/send") || stream) {
                if (stream && !card.streaming()) {
                    sendJson(exchange, 200, Rpc.error(mapper, id, -32004, "Streaming disabled").toString());
                    return;
                }
                String input = extractInputText(params);
                if (input == null) {
                    sendJson(exchange, 200, Rpc.error(mapper, id, -32602, "Expected a text message").toString());
                    return;
                }
                if (taskId.isEmpty()) taskId = UUID.randomUUID().toString();
                if (!permits.tryAcquire()) {
                    sendJson(exchange, 200, Rpc.error(mapper, id, -32000, "Task capacity reached").toString());
                    return;
                }
                try {
                    Run run = reserve(taskId);
                    if (run == null) {
                        sendJson(exchange, 200, Rpc.error(mapper, id, -32602, "Task id unavailable").toString());
                        return;
                    }
                    if (stream) {
                        subscribe(exchange, id, run, input);
                        return;
                    }
                    task = executeTask(run, input, null);
                } finally {
                    permits.release();
                }
            } else if (method.equals("tasks/get") || method.equals("tasks/cancel")) {
                Run run = find(taskId);
                if (run == null) {
                    sendJson(exchange, 200, Rpc.error(mapper, id, -32001, "Task not found").toString());
                    return;
                }
                task = method.equals("tasks/cancel") ? run.cancel() : run.current();
                if (method.equals("tasks/cancel") && task.state() != A2aTaskState.CANCELED) {
                    sendJson(exchange, 200, Rpc.error(mapper, id, -32002, "Task is terminal").toString());
                    return;
                }
            } else {
                sendJson(exchange, 200, Rpc.error(mapper, id, -32601, "Method not found").toString());
                return;
            }
            sendJson(exchange, 200, envelope(id, task, false).toString());
        } finally {
            exchange.close();
        }
    }

    private ObjectNode envelope(JsonNode id, A2aTask task, boolean stream) {
        ObjectNode reply = mapper.createObjectNode().put("jsonrpc", "2.0");
        reply.set("id", id);
        ObjectNode result = toTaskJson(task);
        if (stream) result.put("final", task.state() != A2aTaskState.SUBMITTED && task.state() != A2aTaskState.WORKING);
        reply.set("result", result);
        return reply;
    }

    private void subscribe(HttpExchange exchange, JsonNode id, Run run, String input) throws IOException {
        try {
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            exchange.getResponseHeaders().set("Cache-Control", "no-cache");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                class Events {
                    private int remaining = maxPayloadBytes;

                    synchronized void write(A2aTask task) throws IOException {
                        String frame = "data: " + envelope(id, task, true) + "\n\n";
                        byte[] bytes = frame.getBytes(StandardCharsets.UTF_8);
                        if (bytes.length > remaining) throw new IOException("SSE response limit exceeded");
                        remaining -= bytes.length;
                        out.write(bytes);
                        out.flush();
                    }
                }
                Events events = new Events();
                events.write(run.current());
                A2aTask result = executeTask(run, input, partial -> {
                    if (run.current().state() != A2aTaskState.WORKING) return;
                    try {
                        events.write(new A2aTask(run.current().id(), A2aTaskState.WORKING, partial));
                    } catch (IOException disconnected) {
                        throw new java.io.UncheckedIOException(disconnected);
                    }
                });
                events.write(result);
            }
        } catch (IOException failure) {
            run.cancel();
            throw failure;
        }
    }

    private A2aTask executeTask(Run run, String input, Consumer<String> progress) {
        if (!run.start()) return run.current();
        try {
            TaskContext ctx = new TaskContext(run.current().id(), run.cancelled, progress);
            String out = handler.handle(input, ctx);
            if (out != null) Rpc.checkSize(out, maxPayloadBytes);
            return run.finish(A2aTaskState.COMPLETED, out);
        } catch (InterruptedException | java.io.UncheckedIOException stopped) {
            return run.finish(A2aTaskState.CANCELED, "");
        } catch (Exception failure) {
            return run.finish(A2aTaskState.FAILED, "Task failed");
        }
    }

    private static String extractInputText(JsonNode params) {
        JsonNode msg = params.path("message");
        JsonNode parts = msg.path("parts");
        if (!"user".equals(msg.path("role").asText()) || !parts.isArray() || parts.size() != 1
                || !"text".equals(parts.get(0).path("type").asText())) return null;
        return parts.get(0).path("text").textValue();
    }

    private ObjectNode toTaskJson(A2aTask task) {
        ObjectNode node = mapper.createObjectNode();
        node.put("id", task.id());
        ObjectNode status = node.putObject("status");
        node.put("sessionId", task.id());
        status.put("state", task.state().name().toLowerCase(java.util.Locale.ROOT));
        if (!task.output().isEmpty()) {
            status.putObject("message").put("role", "agent").putArray("parts").addObject()
                    .put("type", "text").put("text", task.output());
        }
        return node;
    }


    private void sendJson(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > maxPayloadBytes) {
            exchange.sendResponseHeaders(413, -1);
            return;
        }
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    @Override
    public synchronized void close() {
        tasks.values().forEach(Run::cancel);
        tasks.clear();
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
