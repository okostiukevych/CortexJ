package io.cortexj.mcp;

/**
 * Result of invoking an MCP tool via {@code tools/call}.
 */
public final class McpToolResult {

    private final String text;
    private final boolean isError;

    public McpToolResult(String text, boolean isError) {
        this.text = text == null ? "" : text;
        this.isError = isError;
    }

    public String text() {
        return text;
    }

    public boolean isError() {
        return isError;
    }
}
