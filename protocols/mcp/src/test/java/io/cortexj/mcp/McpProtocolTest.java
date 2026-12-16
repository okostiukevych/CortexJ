package io.cortexj.mcp;

import io.cortexj.model.ToolDefinition;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end MCP client/server and security guard tests (#268).
 */
class McpProtocolTest {

    @Test
    void streamableHttpDiscoveryToolExecutionAndResources() throws Exception {
        try (McpServer server = new McpServer("test-mcp", "1.0.0")) {
            server.registerTool(
                    ToolDefinition.function("add", "Adds two numbers",
                            "{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"number\"},\"b\":{\"type\":\"number\"}}}"),
                    args -> "42");
            server.registerResource(
                    new McpResource("cortexj://docs/readme", "README", "text/markdown"),
                    () -> "# CortexJ MCP");
            int port = server.startHttp(0);

            // Default opt-in guard: remote tool execution disabled unless explicitly enabled
            try (McpClient readOnlyClient = new McpClient(
                    new HttpMcpTransport("http://127.0.0.1:" + port + "/mcp", true,
                            HttpMcpTransport.DEFAULT_MAX_PAYLOAD_BYTES, Duration.ofSeconds(5)))) {
                assertEquals("test-mcp", readOnlyClient.initialize());
                List<ToolDefinition> defs = readOnlyClient.toToolDefinitions();
                assertEquals(1, defs.size());
                assertEquals("add", defs.get(0).name());
                assertEquals("Adds two numbers", defs.get(0).description());
                assertThrows(SecurityException.class,
                        () -> readOnlyClient.callTool("add", "{\"a\":20,\"b\":22}"));
            }

            // Explicit opt-in allows tools/call and resources/read
            try (McpClient client = new McpClient(
                    new HttpMcpTransport("http://127.0.0.1:" + port + "/mcp", true,
                            HttpMcpTransport.DEFAULT_MAX_PAYLOAD_BYTES, Duration.ofSeconds(5)),
                    true)) {
                assertEquals("test-mcp", client.initialize());
                McpToolResult result = client.callTool("add", "{\"a\":20,\"b\":22}");
                assertFalse(result.isError());
                assertEquals("42", result.text());

                List<McpResource> resources = client.listResources();
                assertEquals(1, resources.size());
                assertEquals("# CortexJ MCP", client.readResource("cortexj://docs/readme"));
            }
        }
    }

    @Test
    void stdioTransportDiscoveryAndExecution() throws Exception {
        McpServer server = new McpServer("stdio-mcp", "1.0.0");
        server.registerTool(
                ToolDefinition.function("echo", "Echoes args", "{\"type\":\"object\"}"),
                args -> "echo:" + args);

        PipedOutputStream clientOut = new PipedOutputStream();
        PipedInputStream serverIn = new PipedInputStream(clientOut);
        PipedOutputStream serverOut = new PipedOutputStream();
        PipedInputStream clientIn = new PipedInputStream(serverOut);

        Thread serverThread = new Thread(() -> {
            try {
                server.serveStdio(serverIn, serverOut);
            } catch (IOException ignored) {
                // pipe closed on client shutdown
            }
        }, "mcp-stdio-test-server");
        serverThread.setDaemon(true);
        serverThread.start();

        try (McpClient client = new McpClient(
                new StdioMcpTransport(clientIn, clientOut, StdioMcpTransport.DEFAULT_MAX_PAYLOAD_BYTES), true)) {
            assertEquals("stdio-mcp", client.initialize());
            List<McpTool> tools = client.listTools();
            assertEquals(1, tools.size());
            assertEquals("echo", tools.get(0).name());
            McpToolResult res = client.callTool("echo", "{\"msg\":\"hi\"}");
            assertEquals("echo:{\"msg\":\"hi\"}", res.text());
        } finally {
            server.close();
            serverThread.join(2_000);
        }
    }

    @Test
    void securityGuardsEnforceSsrfPayloadLimitsAndEnvAllowlist() throws Exception {
        // SSRF blocked by default for loopback and cloud metadata
        assertThrows(IllegalArgumentException.class,
                () -> new HttpMcpTransport("http://127.0.0.1:8080/mcp"));
        assertThrows(IllegalArgumentException.class,
                () -> new HttpMcpTransport("http://169.254.169.254/latest/meta-data/"));

        // Payload limit enforced on stdio transport
        PipedOutputStream out = new PipedOutputStream();
        PipedInputStream in = new PipedInputStream(out);
        try (StdioMcpTransport tiny = new StdioMcpTransport(in, out, 32)) {
            assertThrows(IOException.class,
                    () -> tiny.send("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{}}"));
        }

        // Stdio child env allowlist strips ambient variables and keeps only allowlisted + explicit keys
        String javaBin = System.getProperty("java.home") + "/bin/java";
        try (StdioMcpTransport proc = new StdioMcpTransport(
                List.of(javaBin, "-version"),
                Set.of("NON_EXISTENT_ALLOWLIST_KEY"),
                Map.of("CORTEXJ_SAFE", "1"),
                4096)) {
            assertEquals(Collections.singletonMap("CORTEXJ_SAFE", "1"), proc.effectiveEnvironment());
            assertFalse(proc.effectiveEnvironment().containsKey("PATH"));
            assertTrue(proc.effectiveEnvironment().containsKey("CORTEXJ_SAFE"));
        }
    }
}
