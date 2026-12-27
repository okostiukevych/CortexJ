package io.cortexj.a2a;

import io.cortexj.protocol.internal.Rpc;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.cortexj.spi.support.HttpGuards;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * A2A (Agent-to-Agent) client for discovering remote {@link AgentCard}s and
 * delegating tasks via JSON-RPC 2.0 and SSE streaming (#268).
 *
 * <p>Enforces {@link HttpGuards#requirePublicHttpUrl(String)} by default to
 * prevent SSRF unless {@code allowPrivateHosts} is explicitly opted in.</p>
 */
public final class A2aClient {

    public static final int DEFAULT_MAX_PAYLOAD_BYTES = 4 * 1024 * 1024;
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);

    private final boolean privateHosts;
    private final String baseUrl;
    private final int maxPayloadBytes;
    private final Duration timeout;
    private final HttpClient httpClient;
    private final ObjectMapper mapper = Rpc.mapper();
    private final AtomicLong nextId = new AtomicLong(1);

    public A2aClient(String baseUrl) {
        this(baseUrl, false, DEFAULT_MAX_PAYLOAD_BYTES, DEFAULT_TIMEOUT);
    }

    public A2aClient(String baseUrl, boolean allowPrivateHosts, int maxPayloadBytes, Duration timeout) {
        if (baseUrl == null || baseUrl.trim().isEmpty()) {
            throw new IllegalArgumentException("baseUrl must not be blank");
        }
        if (maxPayloadBytes <= 0) {
            throw new IllegalArgumentException("maxPayloadBytes must be positive");
        }
        this.privateHosts = allowPrivateHosts;
        Rpc.endpoint(baseUrl.trim(), allowPrivateHosts);
        String trimmed = baseUrl.trim();
        this.baseUrl = trimmed.endsWith("/") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
        this.maxPayloadBytes = maxPayloadBytes;
        this.timeout = timeout == null ? DEFAULT_TIMEOUT : timeout;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(this.timeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    public AgentCard fetchAgentCard() throws IOException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/.well-known/agent.json"))
                .timeout(timeout)
                .GET()
                .build();
        String body = executeBounded(req);
        JsonNode node = mapper.readTree(body);
        List<String> skills = new ArrayList<>();
        JsonNode skillsNode = node.path("skills");
        if (skillsNode.isArray()) {
            for (JsonNode s : skillsNode) {
                skills.add(s.path("name").asText(s.asText("")));
            }
        }
        return new AgentCard(
                node.path("name").asText("unknown"),
                node.path("description").asText(""),
                node.path("url").asText(baseUrl),
                node.path("version").asText("1.0.0"),
                node.path("capabilities").path("streaming").asBoolean(false),
                skills);
    }

    public A2aTask sendTask(String taskId, String input) throws IOException {
        ObjectNode params = buildTaskParams(taskId, input);
        JsonNode result = rpc("tasks/send", params);
        return parseTask(result, params.path("id").asText());
    }

    public A2aTask getTask(String taskId) throws IOException {
        ObjectNode params = mapper.createObjectNode();
        params.put("id", taskId);
        JsonNode result = rpc("tasks/get", params);
        return parseTask(result, params.path("id").asText());
    }

    public A2aTask cancelTask(String taskId) throws IOException {
        ObjectNode params = mapper.createObjectNode();
        params.put("id", taskId);
        JsonNode result = rpc("tasks/cancel", params);
        return parseTask(result, params.path("id").asText());
    }

    public A2aTask sendTaskSubscribe(String taskId, String input, Consumer<A2aTask> onEvent) throws IOException {
        ObjectNode reqBody = mapper.createObjectNode();
        reqBody.put("jsonrpc", "2.0");
        reqBody.put("id", nextId.getAndIncrement());
        reqBody.put("method", "tasks/sendSubscribe");
        reqBody.set("params", buildTaskParams(taskId, input));
        byte[] payload = mapper.writeValueAsBytes(reqBody);
        if (payload.length > maxPayloadBytes) {
            throw new IOException("A2A request exceeds maxPayloadBytes");
        }
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/a2a"))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
                .build();
        return Rpc.send(httpClient, req, privateHosts, maxPayloadBytes, timeout, (response, body) -> {
            String type = response.headers().firstValue("Content-Type").orElse("").split(";", 2)[0].trim();
            if (!"text/event-stream".equalsIgnoreCase(type)) {
                Rpc.result(mapper.readTree(body), reqBody.get("id"));
                throw new IOException("Expected A2A SSE");
            }
            var last = new java.util.concurrent.atomic.AtomicReference<A2aTask>();
            Rpc.events(body, data -> {
                JsonNode event = Rpc.result(mapper.readTree(data), reqBody.get("id"));
                A2aTask task = parseTask(event, reqBody.path("params").path("id").asText());
                boolean terminal = task.state() != A2aTaskState.WORKING && task.state() != A2aTaskState.SUBMITTED;
                if (event.path("final").asBoolean(false) != terminal) throw new IOException("Invalid final status");
                last.set(task);
                if (onEvent != null) onEvent.accept(task);
                return terminal;
            });
            return last.get();
        });
    }

    private ObjectNode buildTaskParams(String taskId, String input) {
        ObjectNode params = mapper.createObjectNode();
        params.put("id", taskId == null || taskId.isBlank() ? java.util.UUID.randomUUID().toString() : taskId.trim());
        ObjectNode message = params.putObject("message");
        message.put("role", "user");
        ArrayNode parts = message.putArray("parts");
        ObjectNode part = parts.addObject();
        part.put("type", "text");
        part.put("text", input == null ? "" : input);
        return params;
    }

    private JsonNode rpc(String method, ObjectNode params) throws IOException {
        ObjectNode reqBody = mapper.createObjectNode();
        reqBody.put("jsonrpc", "2.0");
        reqBody.put("id", nextId.getAndIncrement());
        reqBody.put("method", method);
        reqBody.set("params", params);
        byte[] payload = mapper.writeValueAsBytes(reqBody);
        if (payload.length > maxPayloadBytes) {
            throw new IOException("A2A request exceeds maxPayloadBytes");
        }
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/a2a"))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
                .build();
        String body = executeBounded(req);
        JsonNode resp = mapper.readTree(body);
        return Rpc.result(resp, reqBody.get("id"));
    }

    private String executeBounded(HttpRequest req) throws IOException {
        return Rpc.send(httpClient, req, privateHosts, maxPayloadBytes, timeout,
                (response, body) -> new String(body.readAllBytes(), StandardCharsets.UTF_8));
    }

    private static A2aTask parseTask(JsonNode node, String expected) throws IOException {
        String id = node.path("id").asText();
        if (id.isBlank() || !id.equals(expected)) throw new IOException("Mismatched task id");
        JsonNode status = node.path("status");
        String stateName = status.path("state").asText().toUpperCase(java.util.Locale.ROOT);
        try {
            var state = A2aTaskState.valueOf(stateName);
            String output = status.path("message").path("parts").path(0).path("text")
                    .asText(node.path("output").asText(""));
            return new A2aTask(id, state, output);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Unsupported task state", invalid);
        }
    }
}
