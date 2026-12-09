package io.cortexj.a2a;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.cortexj.spi.support.HttpGuards;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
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

    private final String baseUrl;
    private final int maxPayloadBytes;
    private final Duration timeout;
    private final HttpClient httpClient;
    private final ObjectMapper mapper = new ObjectMapper();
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
        if (!allowPrivateHosts) {
            HttpGuards.requirePublicHttpUrl(baseUrl);
        }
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
                skills.add(s.asText(""));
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
        return parseTask(result);
    }

    public A2aTask getTask(String taskId) throws IOException {
        ObjectNode params = mapper.createObjectNode();
        params.put("id", taskId);
        JsonNode result = rpc("tasks/get", params);
        return parseTask(result);
    }

    public A2aTask cancelTask(String taskId) throws IOException {
        ObjectNode params = mapper.createObjectNode();
        params.put("id", taskId);
        JsonNode result = rpc("tasks/cancel", params);
        return parseTask(result);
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
        HttpResponse<InputStream> response;
        try {
            response = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted during A2A SSE subscribe", interrupted);
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IOException("A2A SSE HTTP error " + response.statusCode());
        }
        A2aTask last = null;
        int totalBytes = 0;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                totalBytes += line.length() + 1;
                if (totalBytes > maxPayloadBytes) {
                    throw new IOException("A2A SSE stream exceeded maxPayloadBytes (" + maxPayloadBytes + ")");
                }
                if (line.startsWith("data:")) {
                    String json = line.substring(5).trim();
                    if (!json.isEmpty()) {
                        JsonNode envelope = mapper.readTree(json);
                        A2aTask task = parseTask(envelope.path("result"));
                        last = task;
                        if (onEvent != null) {
                            onEvent.accept(task);
                        }
                    }
                }
            }
        }
        if (last == null) {
            throw new IOException("A2A SSE stream ended without any task status events");
        }
        return last;
    }

    private ObjectNode buildTaskParams(String taskId, String input) {
        ObjectNode params = mapper.createObjectNode();
        if (taskId != null && !taskId.trim().isEmpty()) {
            params.put("id", taskId.trim());
        }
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
        if (resp.has("error") && !resp.get("error").isNull()) {
            JsonNode err = resp.get("error");
            throw new IOException("A2A JSON-RPC error " + err.path("code").asInt(-1)
                    + ": " + err.path("message").asText("unknown error"));
        }
        return resp.path("result");
    }

    private String executeBounded(HttpRequest req) throws IOException {
        HttpResponse<InputStream> response;
        try {
            response = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted during A2A HTTP call", interrupted);
        }
        String body;
        try (InputStream in = response.body()) {
            body = readBounded(in, maxPayloadBytes);
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IOException("A2A HTTP error " + response.statusCode() + ": " + body);
        }
        return body;
    }

    private static String readBounded(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) {
                throw new IOException("A2A HTTP response exceeds maxPayloadBytes (" + maxBytes + " bytes)");
            }
            out.write(buf, 0, n);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static A2aTask parseTask(JsonNode node) {
        String id = node.path("id").asText("unknown");
        String stateName = node.path("status").path("state").asText("FAILED");
        A2aTaskState state = A2aTaskState.valueOf(stateName);
        String output = node.path("output").asText("");
        return new A2aTask(id, state, output);
    }
}
