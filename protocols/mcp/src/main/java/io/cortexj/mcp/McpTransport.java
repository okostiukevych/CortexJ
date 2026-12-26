package io.cortexj.mcp;

import java.io.IOException;

/**
 * JSON-RPC 2.0 transport for MCP ({@link StdioMcpTransport} or {@link HttpMcpTransport}).
 */
public interface McpTransport extends AutoCloseable {

    /**
     * Sends a single JSON-RPC 2.0 request payload and returns the raw JSON-RPC response.
     */
    String send(String jsonRpcRequest) throws IOException;

    /** Write a notification without awaiting a JSON-RPC response. */
    default void notifyServer(String notification) throws IOException {
        send(notification);
    }

    @Override
    void close() throws IOException;
}
