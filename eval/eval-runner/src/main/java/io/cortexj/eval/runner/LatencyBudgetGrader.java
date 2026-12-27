package io.cortexj.eval.runner;

import io.cortexj.eval.EvalCase;
import io.cortexj.eval.GradeResult;
import io.cortexj.eval.Grader;
import io.cortexj.model.ToolCall;

import java.util.List;

public final class LatencyBudgetGrader implements Grader {

    private final long maxLatencyMillis;

    public LatencyBudgetGrader(long maxLatencyMillis) {
        if (maxLatencyMillis <= 0L) {
            throw new IllegalArgumentException("maxLatencyMillis must be positive");
        }
        this.maxLatencyMillis = maxLatencyMillis;
    }

    @Override
    public String name() {
        return "latency-budget";
    }

    @Override
    public GradeResult grade(EvalCase evalCase, String outputText, List<ToolCall> toolCalls, long latencyMillis) {
        if (latencyMillis <= maxLatencyMillis) {
            return GradeResult.pass(name(), 1.0d, latencyMillis + "ms <= " + maxLatencyMillis + "ms");
        }
        return GradeResult.fail(name(), 0.0d, latencyMillis + "ms > " + maxLatencyMillis + "ms");
    }

    public String configuration() { return name() + ":" + maxLatencyMillis; }
}
