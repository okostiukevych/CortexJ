package io.cortexj.mcp;

/**
 * Resource descriptor exposed by an MCP server.
 */
public final class McpResource {

    private final String uri;
    private final String name;
    private final String mimeType;

    public McpResource(String uri, String name, String mimeType) {
        if (uri == null || uri.trim().isEmpty()) {
            throw new IllegalArgumentException("resource uri must not be blank");
        }
        this.uri = uri.trim();
        this.name = name == null ? this.uri : name;
        this.mimeType = mimeType == null ? "text/plain" : mimeType;
    }

    public String uri() {
        return uri;
    }

    public String name() {
        return name;
    }

    public String mimeType() {
        return mimeType;
    }
}
