package io.cortexj.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.cortexj.model.ToolDefinition;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Lightweight MCP server exposing CortexJ {@link ToolDefinition}s and resources
 * over JSON-RPC 2.0 (in-process, stdio, or Streamable HTTP on {@code 127.0.0.1}) (#268).
 */
public final class McpServer implements AutoCloseable {

    private final String name;
    private final String version;
    private final int maxPayloadBytes;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, RegisteredTool> tools = new ConcurrentHashMap<>();
    private final Map<String, RegisteredResource> resources = new ConcurrentHashMap<>();
    private volatile HttpServer httpServer;

    public McpServer(String name, String version) {
        this(name, version, HttpMcpTransport.DEFAULT_MAX_PAYLOAD_BYTES);
    }

    public McpServer(String name, String version, int maxPayloadBytes) {
        this.name = (name == null || name.trim().isEmpty()) ? "cortexj-mcp-server" : name.trim();
        this.version = (version == null || version.trim().isEmpty()) ? "1.0.3" : version.trim();
        this.maxPayloadBytes = maxPayloadBytes > 0 ? maxPayloadBytes : HttpMcpTransport.DEFAULT_MAX_PAYLOAD_BYTES;
    }

    public McpServer registerTool(ToolDefinition definition, Function<String, String> handler) {
        if (definition == null || handler == null) {
            throw new IllegalArgumentException("definition and handler must not be null");
        }
        tools.put(definition.name(), new RegisteredTool(McpTool.fromToolDefinition(definition), handler));
        return this;
    }

    public McpServer registerResource(McpResource resource, Supplier<String> supplier) {
        if (resource == null || supplier == null) {
            throw new IllegalArgumentException("resource and supplier must not be null");
        }
        resources.put(resource.uri(), new RegisteredResource(resource, supplier));
        return this;
    }

    /**
     * Dispatches one JSON-RPC 2.0 request and returns the serialized JSON-RPC response.
     */
    public String handleJsonRpc(String requestJson) throws IOException {
        JsonNode req = mapper.readTree(requestJson);
        JsonNode id = req.get("id");
        String method = req.path("method").asText("");
        JsonNode params = req.path("params");

        ObjectNode resp = mapper.createObjectNode();
        resp.put("jsonrpc", "2.0");
        if (id != null) {
            resp.set("id", id);
        }

        try {
            switch (method) {
                case "initialize": {
                    ObjectNode result = resp.putObject("result");
                    result.put("protocolVersion", McpClient.PROTOCOL_VERSION);
                    ObjectNode info = result.putObject("serverInfo");
                    info.put("name", name);
                    info.put("version", version);
                    ObjectNode caps = result.putObject("capabilities");
                    caps.putObject("tools");
                    caps.putObject("resources");
                    break;
                }
                case "ping": {
                    resp.putObject("result");
                    break;
                }
                case "tools/list": {
                    ObjectNode result = resp.putObject("result");
                    ArrayNode arr = result.putArray("tools");
                    for (RegisteredTool rt : tools.values()) {
                        ObjectNode t = arr.addObject();
                        t.put("name", rt.tool.name());
                        t.put("description", rt.tool.description());
                        t.set("inputSchema", mapper.readTree(rt.tool.inputSchemaJson()));
                    }
                    break;
                }
                case "tools/call": {
                    String toolName = params.path("name").asText("");
                    RegisteredTool rt = tools.get(toolName);
                    if (rt == null) {
                        setError(resp, -32602, "Unknown tool: " + toolName);
                    } else {
                        String argsJson = mapper.writeValueAsString(params.path("arguments"));
                        String out = rt.handler.apply(argsJson);
                        ObjectNode result = resp.putObject("result");
                        ArrayNode content = result.putArray("content");
                        ObjectNode item = content.addObject();
                        item.put("type", "text");
                        item.put("text", out == null ? "" : out);
                        result.put("isError", false);
                    }
                    break;
                }
                case "resources/list": {
                    ObjectNode result = resp.putObject("result");
                    ArrayNode arr = result.putArray("resources");
                    for (RegisteredResource rr : resources.values()) {
                        ObjectNode r = arr.addObject();
                        r.put("uri", rr.resource.uri());
                        r.put("name", rr.resource.name());
                        r.put("mimeType", rr.resource.mimeType());
                    }
                    break;
                }
                case "resources/read": {
                    String uri = params.path("uri").asText("");
                    RegisteredResource rr = resources.get(uri);
                    if (rr == null) {
                        setError(resp, -32602, "Unknown resource: " + uri);
                    } else {
                        ObjectNode result = resp.putObject("result");
                        ArrayNode contents = result.putArray("contents");
                        ObjectNode item = contents.addObject();
                        item.put("uri", rr.resource.uri());
                        item.put("mimeType", rr.resource.mimeType());
                        item.put("text", rr.supplier.get());
                    }
                    break;
                }
                default:
                    setError(resp, -32601, "Method not found: " + method);
            }
        } catch (RuntimeException ex) {
            setError(resp, -32000, ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage());
        }
        return mapper.writeValueAsString(resp);
    }

    /**
     * Serves newline-delimited JSON-RPC 2.0 messages until EOF.
     */
    public void serveStdio(InputStream in, OutputStream out) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8));
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.trim().isEmpty()) {
                continue;
            }
            String reply = handleJsonRpc(line);
            writer.write(reply);
            writer.newLine();
            writer.flush();
        }
    }

    /**
     * Starts an embedded Streamable HTTP endpoint at {@code http://127.0.0.1:<port>/mcp}.
     * Pass {@code port = 0} to bind an ephemeral port; returns the bound port.
     */
    public int startHttp(int port) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/mcp", this::handleHttpExchange);
        server.start();
        this.httpServer = server;
        return server.getAddress().getPort();
    }

    private void handleHttpExchange(HttpExchange exchange) throws IOException {
        try {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendHttp(exchange, 405, "application/json", "{\"error\":\"Method Not Allowed\"}");
                return;
            }
            byte[] bodyBytes = readBounded(exchange.getRequestBody(), maxPayloadBytes);
            String reqJson = new String(bodyBytes, StandardCharsets.UTF_8);
            String replyJson = handleJsonRpc(reqJson);
            String accept = exchange.getRequestHeaders().getFirst("Accept");
            if (accept != null && accept.contains("text/event-stream") && !accept.contains("application/json")) {
                String sse = "event: message\ndata: " + replyJson + "\n\n";
                sendHttp(exchange, 200, "text/event-stream", sse);
            } else {
                sendHttp(exchange, 200, "application/json", replyJson);
            }
        } catch (IOException tooLarge) {
            sendHttp(exchange, 413, "application/json", "{\"error\":\"Payload too large\"}");
        } finally {
            exchange.close();
        }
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

    private static void sendHttp(HttpExchange exchange, int status, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static void setError(ObjectNode resp, int code, String message) {
        ObjectNode err = resp.putObject("error");
        err.put("code", code);
        err.put("message", message);
    }

    @Override
    public void close() {
        HttpServer s = httpServer;
        if (s != null) {
            httpServer = null;
            s.stop(0);
        }
    }

    private static final class RegisteredTool {
        final McpTool tool;
        final Function<String, String> handler;

        RegisteredTool(McpTool tool, Function<String, String> handler) {
            this.tool = tool;
            this.handler = handler;
        }
    }

    private static final class RegisteredResource {
        final McpResource resource;
        final Supplier<String> supplier;

        RegisteredResource(McpResource resource, Supplier<String> supplier) {
            this.resource = resource;
            this.supplier = supplier;
        }
    }
}
