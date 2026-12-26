package io.cortexj.eval.runner;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.cortexj.eval.EvalCase;
import io.cortexj.eval.GradeResult;
import io.cortexj.eval.Grader;
import io.cortexj.model.ToolCall;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class JsonValidityGrader implements Grader {

    private final ObjectMapper mapper = new ObjectMapper()
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    private final String configuration;
    public String configuration() { return name() + ":" + configuration; }
    private final List<String> requiredKeys;
    private final io.cortexj.guardrails.JsonSchemaOutputGuard schema;

    public static JsonValidityGrader fromSchema(String json) {
        return new JsonValidityGrader(io.cortexj.guardrails.JsonSchemaOutputGuard.fromSchema(json), json);
    }

    private JsonValidityGrader(io.cortexj.guardrails.JsonSchemaOutputGuard schema, String json) {
        this.configuration = json;
        this.schema = schema;
        this.requiredKeys = List.of();
    }

    public JsonValidityGrader(List<String> requiredKeys) {
        this.configuration = String.valueOf(requiredKeys);
        this.schema = null;
        this.requiredKeys = requiredKeys == null
                ? Collections.<String>emptyList()
                : new ArrayList<String>(requiredKeys);
    }

    @Override
    public String name() {
        return "json-validity";
    }

    @Override
    public GradeResult grade(EvalCase evalCase, String outputText, List<ToolCall> toolCalls, long latencyMillis) {
        if (outputText == null || outputText.trim().isEmpty()) {
            return GradeResult.fail(name(), 0.0d, "empty JSON output");
        }
        if (schema != null) {
            boolean ok = schema.evaluate(outputText).action() == io.cortexj.guardrails.GuardDecision.Action.ALLOW;
            return new GradeResult(name(), ok, ok ? 1 : 0, ok ? "valid" : "schema mismatch");
        }
        try {
            JsonNode root = mapper.readTree(outputText.trim());
            if (!root.isObject()) {
                return GradeResult.fail(name(), 0.0d, "JSON root is not an object");
            }
            for (String key : requiredKeys) {
                if (!root.hasNonNull(key)) {
                    return GradeResult.fail(name(), 0.0d, "missing required key '" + key + "'");
                }
            }
            return GradeResult.pass(name(), 1.0d, "valid JSON object");
        } catch (IOException | IllegalArgumentException e) {
            return GradeResult.fail(name(), 0.0d, "invalid JSON");
        }
    }
}
