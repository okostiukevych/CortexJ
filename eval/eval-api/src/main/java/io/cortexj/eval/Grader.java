package io.cortexj.eval;

import io.cortexj.model.ToolCall;

import java.util.List;

/**
 * Grader SPI evaluating a single model response against an {@link EvalCase} (#267).
 */
public interface Grader {

    String name();

    /** Stable identity of this grading policy, used for baseline compatibility. */
    default String configuration() { return name(); }

    default GradeResult grade(EvalCase item, io.cortexj.inference.GenerationResponse response, long latencyMillis) {
        return grade(item, response.text(), response.toolCalls(), latencyMillis);
    }

    GradeResult grade(EvalCase evalCase, String outputText, List<ToolCall> toolCalls, long latencyMillis);
}
