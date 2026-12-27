package io.cortexj.eval.runner;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.cortexj.eval.EvalCase;
import io.cortexj.eval.GradeResult;
import io.cortexj.eval.Grader;
import io.cortexj.inference.GenerationRequest;
import io.cortexj.inference.GenerationResponse;
import io.cortexj.inference.TextGenerationCapability;
import io.cortexj.model.ToolCall;

import java.io.IOException;
import java.util.List;

/**
 * LLM-as-a-Judge grader backed by any CortexJ {@link TextGenerationCapability} (#267).
 */
public final class LlmJudgeGrader implements Grader {

    private final TextGenerationCapability judgeModel;
    private final String rubric;
    private final ObjectMapper mapper = new ObjectMapper()
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);

    public LlmJudgeGrader(TextGenerationCapability judgeModel, String rubric) {
        if (judgeModel == null) {
            throw new IllegalArgumentException("judgeModel must not be null");
        }
        this.judgeModel = judgeModel;
        this.rubric = rubric == null ? "Grade whether the candidate response accurately answers the prompt." : rubric;
    }

    @Override
    public String name() {
        return "llm-judge";
    }

    @Override
    public GradeResult grade(EvalCase evalCase, String outputText, List<ToolCall> toolCalls, long latencyMillis) {
        String prompt = "Rubric: " + rubric + "\n"
                + "Prompt: " + evalCase.prompt() + "\n"
                + "Expected: " + evalCase.expected() + "\n"
                + "Candidate: " + outputText + "\n"
                + "Respond ONLY with JSON: {\"pass\": true|false, \"score\": 0.0..1.0, \"reason\": \"...\"}";
        GenerationResponse resp = judgeModel.generate(GenerationRequest.prompt(prompt));
        try {
            JsonNode node = mapper.readTree(resp.text().trim());
            if (node == null || !node.path("pass").isBoolean() || !node.path("score").isNumber()
                    || !node.path("reason").isTextual()) {
                return GradeResult.fail(name(), 0, "invalid judge response");
            }
            boolean pass = node.path("pass").booleanValue();
            double score = node.path("score").asDouble(pass ? 1.0d : 0.0d);
            String reason = node.path("reason").asText("");
            return new GradeResult(name(), pass, score, reason);
        } catch (IOException | IllegalArgumentException e) {
            return GradeResult.fail(name(), 0.0d, "judge returned malformed JSON");
        }
    }

    public String configuration() { return name() + ":" + rubric; }
}
