package io.cortexj.guardrails;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Deterministic JSON structured-output guard verifying valid JSON object
 * syntax, required top-level fields, and basic JSON types. Marked
 * {@link #retryable()} so {@link GuardedTextGeneration} can perform a bounded
 * repair retry when a model emits malformed JSON.
 */
public final class JsonSchemaOutputGuard implements OutputGuard {

    public enum FieldType {
        STRING,
        NUMBER,
        BOOLEAN,
        ARRAY,
        OBJECT,
        ANY
    }

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private final JsonNode schema;
    private final Map<String, FieldType> requiredFields;

    public JsonSchemaOutputGuard(Map<String, FieldType> requiredFields) {
        this.schema = null;
        this.requiredFields = requiredFields == null
                ? Collections.<String, FieldType>emptyMap()
                : new LinkedHashMap<String, FieldType>(requiredFields);
    }

    /**
     * Offline JSON Schema subset. Supports nested type, properties, required,
     * additionalProperties (boolean) and items. Reject unsupported rules up
     * front, including all references. No schema resolution or network IO.
     */
    public static JsonSchemaOutputGuard fromSchema(String json) {
        try {
            JsonNode parsed = MAPPER.readTree(json);
            validateSchema(parsed);
            return new JsonSchemaOutputGuard(parsed);
        } catch (IOException ex) {
            throw new IllegalArgumentException("Invalid schema JSON", ex);
        }
    }

    private JsonSchemaOutputGuard(JsonNode schema) {
        this.schema = schema;
        this.requiredFields = Collections.emptyMap();
    }

    private static void validateSchema(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw new IllegalArgumentException("Expected schema object");
        }
        node.fields().forEachRemaining(entry -> {
            JsonNode value = entry.getValue();
            switch (entry.getKey()) {
                case "type":
                    if (value.isTextual() && java.util.Arrays.asList("object", "array", "string",
                            "integer", "number", "boolean", "null").contains(value.textValue())) {
                        return;
                    }
                    break;
                case "properties":
                    if (value.isObject()) {
                        value.forEach(JsonSchemaOutputGuard::validateSchema);
                        return;
                    }
                    break;
                case "required":
                    if (value.isArray()) {
                        java.util.Set<String> names = new java.util.HashSet<>();
                        for (JsonNode field : value) {
                            if (!field.isTextual() || !names.add(field.textValue())) {
                                throw new IllegalArgumentException("Expected unique required names");
                            }
                        }
                        return;
                    }
                    break;
                case "items":
                    validateSchema(value);
                    return;
                case "additionalProperties":
                    if (value.isBoolean()) {
                        return;
                    }
                    break;
                default:
                    break;
            }
            throw new IllegalArgumentException("Unsupported or invalid schema keyword: " + entry.getKey());
        });
    }

    private static boolean accepts(JsonNode schema, JsonNode value) {
        String type = schema.path("type").asText("");
        switch (type) {
            case "object": if (!value.isObject()) return false; break;
            case "array": if (!value.isArray()) return false; break;
            case "string": return value.isTextual();
            case "integer": return value.isNumber() && value.decimalValue().stripTrailingZeros().scale() <= 0;
            case "number": return value.isNumber();
            case "boolean": return value.isBoolean();
            case "null": return value.isNull();
            default: break;
        }
        if (value.isObject()) {
            for (JsonNode field : schema.path("required")) {
                if (!value.has(field.textValue())) return false;
            }
            java.util.Iterator<String> fields = value.fieldNames();
            while (fields.hasNext()) {
                String name = fields.next();
                JsonNode property = schema.path("properties").get(name);
                if (property == null ? !schema.path("additionalProperties").asBoolean(true)
                        : !accepts(property, value.get(name))) return false;
            }
        }
        if (value.isArray() && schema.has("items")) {
            for (JsonNode item : value) {
                if (!accepts(schema.get("items"), item)) return false;
            }
        }
        return true;
    }

    @Override
    public String name() {
        return "json-schema";
    }

    @Override
    public boolean retryable() {
        return true;
    }

    @Override
    public GuardDecision evaluate(String outputText) {
        if (outputText == null || outputText.trim().isEmpty()) {
            return GuardDecision.block(name(), "empty response where JSON object was required");
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(outputText);
        } catch (IOException e) {
            return GuardDecision.block(name(), "invalid JSON syntax");
        }
        if (schema != null) {
            return accepts(schema, root) ? GuardDecision.allow(name())
                    : GuardDecision.block(name(), "response violates the JSON schema");
        }
        if (root == null || !root.isObject()) {
            return GuardDecision.block(name(), "expected a JSON object at root");
        }
        for (Map.Entry<String, FieldType> req : requiredFields.entrySet()) {
            String field = req.getKey();
            JsonNode value = root.get(field);
            if (value == null || value.isNull()) {
                return GuardDecision.block(name(), "missing required JSON field '" + field + "'");
            }
            if (!matches(value, req.getValue())) {
                return GuardDecision.block(name(),
                        "field '" + field + "' expected type " + req.getValue() + " but got " + value.getNodeType());
            }
        }
        return GuardDecision.allow(name());
    }

    private static boolean matches(JsonNode node, FieldType expected) {
        switch (expected) {
            case STRING:
                return node.isTextual();
            case NUMBER:
                return node.isNumber();
            case BOOLEAN:
                return node.isBoolean();
            case ARRAY:
                return node.isArray();
            case OBJECT:
                return node.isObject();
            case ANY:
            default:
                return true;
        }
    }
}
