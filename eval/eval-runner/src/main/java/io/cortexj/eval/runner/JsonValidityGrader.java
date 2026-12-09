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

    private final ObjectMapper mapper = new ObjectMapper();
    private final List<String> requiredKeys;

    public JsonValidityGrader(List<String> requiredKeys) {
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
        } catch (IOException e) {
            return GradeResult.fail(name(), 0.0d, "invalid JSON: " + e.getMessage());
        }
    }
}
