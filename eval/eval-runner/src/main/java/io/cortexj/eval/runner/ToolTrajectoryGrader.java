package io.cortexj.eval.runner;

import io.cortexj.eval.EvalCase;
import io.cortexj.eval.GradeResult;
import io.cortexj.eval.Grader;
import io.cortexj.model.ToolCall;

import java.util.ArrayList;
import java.util.List;

/**
 * Verifies that an agent/model invoked the expected sequence of tool names (#267).
 */
public final class ToolTrajectoryGrader implements Grader {

    @Override
    public String name() {
        return "tool-trajectory";
    }

    @Override
    public GradeResult grade(EvalCase evalCase, String outputText, List<ToolCall> toolCalls, long latencyMillis) {
        List<String> expected = evalCase.expectedTools();
        List<String> actual = new ArrayList<String>();
        if (toolCalls != null) {
            for (ToolCall tc : toolCalls) {
                actual.add(tc.name());
            }
        }
        if (expected.equals(actual)) {
            return GradeResult.pass(name(), 1.0d, "tool trajectory matched: " + actual);
        }
        return GradeResult.fail(name(), 0.0d, "expected tools " + expected + " but observed " + actual);
    }
}
