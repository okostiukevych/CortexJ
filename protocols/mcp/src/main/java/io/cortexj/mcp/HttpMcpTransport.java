package io.cortexj.mcp;

import io.cortexj.spi.support.HttpGuards;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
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
        if (!allowPrivateHosts) {
            HttpGuards.requirePublicHttpUrl(endpointUrl);
        }
        this.endpoint = URI.create(endpointUrl.trim());
        this.maxPayloadBytes = maxPayloadBytes;
        this.timeout = timeout == null ? DEFAULT_TIMEOUT : timeout;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(this.timeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @Override
    public String send(String jsonRpcRequest) throws IOException {
        if (jsonRpcRequest == null || jsonRpcRequest.trim().isEmpty()) {
            throw new IllegalArgumentException("jsonRpcRequest must not be blank");
        }
        byte[] payload = jsonRpcRequest.getBytes(StandardCharsets.UTF_8);
        if (payload.length > maxPayloadBytes) {
            throw new IOException("MCP HTTP request exceeds maxPayloadBytes (" + payload.length + " > " + maxPayloadBytes + ")");
        }
        HttpRequest req = HttpRequest.newBuilder(endpoint)
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
                .build();
        HttpResponse<InputStream> response;
        try {
            response = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while sending MCP HTTP request", interrupted);
        }
        String body;
        try (InputStream in = response.body()) {
            body = readBounded(in, maxPayloadBytes);
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IOException("MCP HTTP error " + response.statusCode() + ": " + body);
        }
        String contentType = response.headers().firstValue("Content-Type").orElse("");
        if (contentType.contains("text/event-stream")) {
            return extractLastSseData(body);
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
                throw new IOException("MCP HTTP response exceeds maxPayloadBytes (" + maxBytes + " bytes)");
            }
            out.write(buf, 0, n);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static String extractLastSseData(String sseBody) throws IOException {
        String lastData = null;
        String[] lines = sseBody.split("\\r?\\n");
        for (String line : lines) {
            if (line.startsWith("data:")) {
                String data = line.substring(5).trim();
                if (!data.isEmpty() && !"[DONE]".equals(data)) {
                    lastData = data;
                }
            }
        }
        if (lastData == null) {
            throw new IOException("No JSON-RPC data event found in SSE response");
        }
        return lastData;
    }

    @Override
    public void close() {
        // java.net.http.HttpClient manages its own connection pool
    }
}
