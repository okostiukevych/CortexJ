package io.cortexj.guardrails;

import com.fasterxml.jackson.databind.JsonNode;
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

    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, FieldType> requiredFields;

    public JsonSchemaOutputGuard(Map<String, FieldType> requiredFields) {
        this.requiredFields = requiredFields == null
                ? Collections.<String, FieldType>emptyMap()
                : new LinkedHashMap<String, FieldType>(requiredFields);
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
            root = mapper.readTree(outputText.trim());
        } catch (IOException e) {
            return GuardDecision.block(name(), "invalid JSON syntax: " + e.getMessage());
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
