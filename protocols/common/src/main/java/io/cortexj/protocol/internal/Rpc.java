package io.cortexj.protocol.internal;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import io.cortexj.spi.support.HttpGuards;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Shared internal framing for the two optional Java 17 protocol modules. */
public final class Rpc {
    private Rpc() { }

    public static String implementationVersion() {
        String version = Rpc.class.getPackage().getImplementationVersion();
        return version == null ? "dev" : version;
    }

    public static ObjectMapper mapper() {
        return new ObjectMapper()
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    }

    public static boolean validRequest(JsonNode request) {
        return request != null && request.isObject() && "2.0".equals(request.path("jsonrpc").textValue())
                && request.path("method").isTextual() && !request.path("method").asText().isBlank()
                && (request.path("id").isTextual() || request.path("id").isIntegralNumber())
                && (!request.has("params") || request.path("params").isObject());
    }

    public static JsonNode result(JsonNode message, JsonNode id) throws IOException {
        if (message == null || !"2.0".equals(message.path("jsonrpc").textValue())
                || id == null || !id.isIntegralNumber() || !message.path("id").isIntegralNumber()
                || !id.bigIntegerValue().equals(message.get("id").bigIntegerValue())
                || message.has("result") == message.has("error")) {
            throw new IOException("Invalid or mismatched JSON-RPC response");
        }
        if (message.has("error")) throw new IOException("JSON-RPC error " + message.path("error").path("code").asInt());
        if (!message.path("result").isObject()) throw new IOException("Expected a JSON-RPC result object");
        return message.get("result");
    }

    public static ObjectNode error(ObjectMapper mapper, JsonNode id, int code, String message) {
        ObjectNode reply = mapper.createObjectNode().put("jsonrpc", "2.0");
        reply.set("id", id);
        reply.putObject("error").put("code", code).put("message", message);
        return reply;
    }

    public static void endpoint(String address, boolean allowPrivateHosts) {
        URI uri = URI.create(address);
        if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawFragment() != null
                || !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))) {
            throw new IllegalArgumentException("Expected an HTTP(S) endpoint without credentials or fragments");
        }
        if (!allowPrivateHosts) HttpGuards.requirePublicHttpUrl(address);
    }

    /** Both embedded servers are loopback-only and accept no browser origins. */
    public static boolean accepts(HttpExchange exchange, String path) throws IOException {
        var headers = exchange.getRequestHeaders();
        String address = "127.0.0.1:" + exchange.getLocalAddress().getPort();
        String host = headers.getFirst("Host");
        String localhost = "localhost:" + exchange.getLocalAddress().getPort();
        if (headers.containsKey("Origin") || !(address.equalsIgnoreCase(host) || localhost.equalsIgnoreCase(host))) {
            exchange.sendResponseHeaders(403, -1);
            return false;
        }
        if (!path.equals(exchange.getRequestURI().getRawPath())) {
            exchange.sendResponseHeaders(404, -1);
            return false;
        }
        return true;
    }

    public static byte[] readBounded(InputStream in, int limit) throws IOException {
        return new Limited(in, limit).readAllBytes();
    }

    public static String line(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        int ch;
        while ((ch = in.read()) != -1 && ch != '\n') {
            if (bytes.size() >= limit) throw new IOException("JSON-RPC line exceeds limit");
            bytes.write(ch);
        }
        return ch == -1 && bytes.size() == 0 ? null : bytes.toString(StandardCharsets.UTF_8);
    }

    public static void checkSize(String value, int limit) throws IOException {
        if (value.length() > limit || value.getBytes(StandardCharsets.UTF_8).length > limit) {
            throw new IOException("JSON-RPC payload exceeds limit");
        }
    }

    private static final ScheduledThreadPoolExecutor DEADLINES = new ScheduledThreadPoolExecutor(1, r -> {
        Thread worker = new Thread(r, "cortexj-rpc-deadline");
        worker.setDaemon(true);
        return worker;
    });
    static {
        DEADLINES.setRemoveOnCancelPolicy(true);
        DEADLINES.setKeepAliveTime(30, TimeUnit.SECONDS);
        DEADLINES.allowCoreThreadTimeOut(true);
    }

    @FunctionalInterface
    public interface Reader<T> {
        T read(HttpResponse<InputStream> response, InputStream body) throws IOException;
    }

    /** A request timeout alone stops covering a response after headers reach ofInputStream. */
    public static <T> T send(HttpClient client, HttpRequest request, boolean privateHosts,
                             int limit, Duration timeout, Reader<T> read) throws IOException {
        endpoint(request.uri().toString(), privateHosts);
        HttpResponse<InputStream> response;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted HTTP request", interrupted);
        }
        try (InputStream body = new Limited(response.body(), limit)) {
            if (response.statusCode() / 100 != 2) throw new IOException("HTTP status " + response.statusCode());
            var deadline = DEADLINES.schedule(() -> {
                try {
                    response.body().close();
                } catch (IOException ignored) {
                    // The consumer still closes the stream on return.
                }
            }, timeout.toMillis(), TimeUnit.MILLISECONDS);
            try {
                return read.read(response, body);
            } finally {
                deadline.cancel(false);
            }
        }
    }

    private static final class Limited extends FilterInputStream {
        private int remaining;
        Limited(InputStream input, int limit) {
            super(input);
            remaining = limit;
        }
        @Override public int read() throws IOException {
            int value = super.read();
            if (value != -1 && --remaining < 0) throw new IOException("Response exceeds limit");
            return value;
        }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, Math.min(len, Math.max(1, remaining)));
            if (n > 0 && (remaining -= n) < 0) throw new IOException("Response exceeds limit");
            return n;
        }
    }

    @FunctionalInterface
    public interface EventHandler {
        boolean accept(String data) throws IOException;
    }

    /** Parse complete SSE events within the bounded stream, stopping at the correlated final reply. */
    public static void events(InputStream body, EventHandler handler) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8));
        StringBuilder data = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.isEmpty()) {
                if (data.length() > 0 && handler.accept(data.toString())) return;
                data.setLength(0);
            } else if (line.startsWith("data:")) {
                if (data.length() > 0) data.append('\n');
                data.append(line.substring(line.startsWith("data: ") ? 6 : 5));
            }
        }
        throw new IOException("SSE stream ended before a final response");
    }
}
