package io.cortexj.mcp;

import io.cortexj.model.ToolDefinition;

/**
 * Tool descriptor discovered from or exposed by an MCP server (#268).
 */
public final class McpTool {

    private final String name;
    private final String description;
    private final String inputSchemaJson;

    public McpTool(String name, String description, String inputSchemaJson) {
        if (name == null || name.trim().isEmpty()) {
            throw new IllegalArgumentException("MCP tool name must not be blank");
        }
        this.name = name.trim();
        this.description = description == null ? "" : description;
        this.inputSchemaJson = (inputSchemaJson == null || inputSchemaJson.trim().isEmpty())
                ? "{\"type\":\"object\",\"properties\":{}}"
                : inputSchemaJson;
    }

    public String name() {
        return name;
    }

    public String description() {
        return description;
    }

    public String inputSchemaJson() {
        return inputSchemaJson;
    }

    /**
     * Converts this MCP tool into a CortexJ {@link ToolDefinition}.
     */
    public ToolDefinition toToolDefinition() {
        return ToolDefinition.function(name, description, inputSchemaJson);
    }

    public static McpTool fromToolDefinition(ToolDefinition definition) {
        if (definition == null) {
            throw new IllegalArgumentException("definition must not be null");
        }
        return new McpTool(definition.name(), definition.description(), definition.parametersJson());
    }
}
