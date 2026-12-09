package io.cortexj.eval;

import io.cortexj.model.ToolCall;

import java.util.List;

/**
 * Grader SPI evaluating a single model response against an {@link EvalCase} (#267).
 */
public interface Grader {

    String name();

    GradeResult grade(EvalCase evalCase, String outputText, List<ToolCall> toolCalls, long latencyMillis);
}
