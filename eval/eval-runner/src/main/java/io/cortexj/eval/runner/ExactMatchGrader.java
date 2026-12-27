package io.cortexj.eval.runner;

import io.cortexj.eval.EvalCase;
import io.cortexj.eval.GradeResult;
import io.cortexj.eval.Grader;
import io.cortexj.model.ToolCall;

import java.util.List;

public final class ExactMatchGrader implements Grader {

    private final boolean ignoreCase;

    public ExactMatchGrader(boolean ignoreCase) {
        this.ignoreCase = ignoreCase;
    }

    @Override
    public String name() {
        return "exact-match";
    }

    @Override
    public GradeResult grade(EvalCase evalCase, String outputText, List<ToolCall> toolCalls, long latencyMillis) {
        String actual = outputText == null ? "" : outputText.trim();
        String expected = evalCase.expected().trim();
        boolean match = ignoreCase ? actual.equalsIgnoreCase(expected) : actual.equals(expected);
        return match
                ? GradeResult.pass(name(), 1.0d, "matched expected output")
                : GradeResult.fail(name(), 0.0d, "expected '" + expected + "' but got '" + actual + "'");
    }

    public String configuration() { return name() + ":" + ignoreCase; }
}
