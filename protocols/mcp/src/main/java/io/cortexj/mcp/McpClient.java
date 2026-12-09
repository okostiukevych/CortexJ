package io.cortexj.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.cortexj.model.ToolDefinition;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Model Context Protocol (MCP) JSON-RPC 2.0 client (#268).
 *
 * <p>Discovers MCP tools and resources and bridges them directly into CortexJ
 * {@link ToolDefinition} instances. Remote tool execution via
 * {@link #callTool(String, String)} is disabled by default and requires
 * explicit opt-in ({@code allowRemoteToolExecution = true}).</p>
 */
public final class McpClient implements AutoCloseable {

    public static final String PROTOCOL_VERSION = "2025-03-26";

    private final McpTransport transport;
    private final boolean allowRemoteToolExecution;
    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicLong nextId = new AtomicLong(1);

    public McpClient(McpTransport transport) {
        this(transport, false);
    }

    public McpClient(McpTransport transport, boolean allowRemoteToolExecution) {
        if (transport == null) {
            throw new IllegalArgumentException("transport must not be null");
        }
        this.transport = transport;
        this.allowRemoteToolExecution = allowRemoteToolExecution;
    }

    public boolean isRemoteToolExecutionAllowed() {
        return allowRemoteToolExecution;
    }

    /**
     * Performs the MCP {@code initialize} handshake and returns the server name.
     */
    public String initialize() throws IOException {
        ObjectNode params = mapper.createObjectNode();
        params.put("protocolVersion", PROTOCOL_VERSION);
        ObjectNode clientInfo = params.putObject("clientInfo");
        clientInfo.put("name", "cortexj-mcp");
        clientInfo.put("version", "1.0.3");
        params.putObject("capabilities");

        JsonNode result = rpc("initialize", params);
        return result.path("serverInfo").path("name").asText("unknown");
    }

    /**
     * Lists all tools advertised by the MCP server.
     */
    public List<McpTool> listTools() throws IOException {
        JsonNode result = rpc("tools/list", mapper.createObjectNode());
        JsonNode toolsNode = result.path("tools");
        if (!toolsNode.isArray()) {
            return Collections.emptyList();
        }
        List<McpTool> tools = new ArrayList<>();
        for (JsonNode node : toolsNode) {
            String name = node.path("name").asText("");
            if (name.isEmpty()) {
                continue;
            }
            String desc = node.path("description").asText("");
            JsonNode schema = node.path("inputSchema");
            String schemaJson = schema.isMissingNode() || schema.isNull()
                    ? "{\"type\":\"object\",\"properties\":{}}"
                    : mapper.writeValueAsString(schema);
            tools.add(new McpTool(name, desc, schemaJson));
        }
        return Collections.unmodifiableList(tools);
    }

    /**
     * Discovers MCP tools and converts them directly to CortexJ {@link ToolDefinition}s.
     */
    public List<ToolDefinition> toToolDefinitions() throws IOException {
        List<McpTool> tools = listTools();
        List<ToolDefinition> defs = new ArrayList<>(tools.size());
        for (McpTool tool : tools) {
            defs.add(tool.toToolDefinition());
        }
        return Collections.unmodifiableList(defs);
    }

    /**
     * Invokes an MCP tool via {@code tools/call}. Requires explicit opt-in
     * ({@code allowRemoteToolExecution == true}).
     */
    public McpToolResult callTool(String name, String argumentsJson) throws IOException {
        if (!allowRemoteToolExecution) {
            throw new SecurityException("Remote MCP tool execution is disabled by default; "
                    + "construct McpClient with allowRemoteToolExecution=true to opt in");
        }
        if (name == null || name.trim().isEmpty()) {
            throw new IllegalArgumentException("tool name must not be blank");
        }
        ObjectNode params = mapper.createObjectNode();
        params.put("name", name.trim());
        JsonNode argsNode = (argumentsJson == null || argumentsJson.trim().isEmpty())
                ? mapper.createObjectNode()
                : mapper.readTree(argumentsJson);
        params.set("arguments", argsNode);

        JsonNode result = rpc("tools/call", params);
        boolean isError = result.path("isError").asBoolean(false);
        StringBuilder text = new StringBuilder();
        JsonNode content = result.path("content");
        if (content.isArray()) {
            for (JsonNode item : content) {
                if (item.has("text")) {
                    if (text.length() > 0) {
                        text.append('\n');
                    }
                    text.append(item.path("text").asText(""));
                }
            }
        }
        return new McpToolResult(text.toString(), isError);
    }

    /**
     * Lists resources exposed by the MCP server.
     */
    public List<McpResource> listResources() throws IOException {
        JsonNode result = rpc("resources/list", mapper.createObjectNode());
        JsonNode resNode = result.path("resources");
        if (!resNode.isArray()) {
            return Collections.emptyList();
        }
        List<McpResource> out = new ArrayList<>();
        for (JsonNode node : resNode) {
            String uri = node.path("uri").asText("");
            if (!uri.isEmpty()) {
                out.add(new McpResource(uri, node.path("name").asText(uri),
                        node.path("mimeType").asText("text/plain")));
            }
        }
        return Collections.unmodifiableList(out);
    }

    /**
     * Reads a resource's text content by URI.
     */
    public String readResource(String uri) throws IOException {
        if (uri == null || uri.trim().isEmpty()) {
            throw new IllegalArgumentException("uri must not be blank");
        }
        ObjectNode params = mapper.createObjectNode();
        params.put("uri", uri.trim());
        JsonNode result = rpc("resources/read", params);
        JsonNode contents = result.path("contents");
        if (contents.isArray() && contents.size() > 0) {
            return contents.get(0).path("text").asText("");
        }
        return "";
    }

    private JsonNode rpc(String method, ObjectNode params) throws IOException {
        ObjectNode req = mapper.createObjectNode();
        req.put("jsonrpc", "2.0");
        req.put("id", nextId.getAndIncrement());
        req.put("method", method);
        req.set("params", params);

        String rawResponse = transport.send(mapper.writeValueAsString(req));
        JsonNode response = mapper.readTree(rawResponse);
        if (response.has("error") && !response.get("error").isNull()) {
            JsonNode err = response.get("error");
            throw new IOException("MCP JSON-RPC error " + err.path("code").asInt(-1)
                    + ": " + err.path("message").asText("unknown error"));
        }
        return response.path("result");
    }

    @Override
    public void close() throws IOException {
        transport.close();
    }
}
