package io.cortexj.mcp;

import io.cortexj.protocol.internal.Rpc;
import io.cortexj.spi.support.HttpGuards;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * MCP Streamable HTTP / SSE transport (#268) with strict security defaults:
 * <ul>
 *   <li>Enforces {@link HttpGuards#requirePublicHttpUrl(String)} by default to block SSRF.</li>
 *   <li>Enforces bounded request and response payload sizes.</li>
 *   <li>Handles both {@code application/json} and {@code text/event-stream} responses.</li>
 * </ul>
 */
public final class HttpMcpTransport implements McpTransport {

    public static final int DEFAULT_MAX_PAYLOAD_BYTES = 4 * 1024 * 1024;
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);

    private final boolean privateHosts;
    private String sessionId;
    private final URI endpoint;
    private final HttpClient httpClient;
    private final int maxPayloadBytes;
    private final Duration timeout;

    public HttpMcpTransport(String endpointUrl) {
        this(endpointUrl, false, DEFAULT_MAX_PAYLOAD_BYTES, DEFAULT_TIMEOUT);
    }

    public HttpMcpTransport(String endpointUrl,
                            boolean allowPrivateHosts,
                            int maxPayloadBytes,
                            Duration timeout) {
        if (endpointUrl == null || endpointUrl.trim().isEmpty()) {
            throw new IllegalArgumentException("endpointUrl must not be blank");
        }
        if (maxPayloadBytes <= 0) {
            throw new IllegalArgumentException("maxPayloadBytes must be positive");
        }
        this.privateHosts = allowPrivateHosts;
        Rpc.endpoint(endpointUrl.trim(), privateHosts);
        this.endpoint = URI.create(endpointUrl.trim());
        this.maxPayloadBytes = maxPayloadBytes;
        this.timeout = timeout == null ? DEFAULT_TIMEOUT : timeout;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(this.timeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @Override
    public synchronized String send(String jsonRpcRequest) throws IOException {
        if (jsonRpcRequest == null || jsonRpcRequest.trim().isEmpty()) {
            throw new IllegalArgumentException("jsonRpcRequest must not be blank");
        }
        byte[] payload = jsonRpcRequest.getBytes(StandardCharsets.UTF_8);
        if (payload.length > maxPayloadBytes) {
            throw new IOException("MCP HTTP request exceeds maxPayloadBytes (" + payload.length + " > " + maxPayloadBytes + ")");
        }
        var mapper = Rpc.mapper();
        var message = mapper.readTree(payload);
        var builder = HttpRequest.newBuilder(endpoint).timeout(timeout)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", McpClient.PROTOCOL_VERSION);
        if (sessionId != null) builder.header("Mcp-Session-Id", sessionId);
        HttpRequest req = builder.POST(HttpRequest.BodyPublishers.ofByteArray(payload)).build();
        return Rpc.send(httpClient, req, privateHosts, maxPayloadBytes, timeout, (response, body) -> {
            if (!message.has("id")) {
                if (response.statusCode() != 202) throw new IOException("MCP notification was not accepted");
                return "";
            }
            if ("initialize".equals(message.path("method").asText())) {
                sessionId = response.headers().firstValue("Mcp-Session-Id").orElse(null);
                if (sessionId != null && !sessionId.matches("[!-~]+")) throw new IOException("Invalid MCP session id");
            }
            String type = response.headers().firstValue("Content-Type").orElse("").split(";", 2)[0].trim();
            if ("text/event-stream".equalsIgnoreCase(type)) {
                var reply = new StringBuilder();
                Rpc.events(body, data -> {
                    var frame = mapper.readTree(data);
                    if (!frame.has("id") || frame.has("method")) return false;
                    if (!message.get("id").equals(frame.get("id"))) return false;
                    reply.append(data);
                    return true;
                });
                return reply.toString();
            }
            if (!"application/json".equalsIgnoreCase(type)) throw new IOException("Unexpected MCP content type");
            return new String(body.readAllBytes(), StandardCharsets.UTF_8);
        });
    }

    @Override public void close() { }
}
