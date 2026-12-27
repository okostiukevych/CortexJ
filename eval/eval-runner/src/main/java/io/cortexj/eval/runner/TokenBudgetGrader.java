package io.cortexj.eval.runner;

import io.cortexj.eval.*;
import io.cortexj.inference.GenerationResponse;
import io.cortexj.model.ToolCall;
import java.util.List;

/** Unknown usage cannot satisfy a budget. */
public final class TokenBudgetGrader implements Grader {
    private final long limit;

    public TokenBudgetGrader(long limit) {
        if (limit < 1) throw new IllegalArgumentException("Invalid token limit");
        this.limit = limit;
    }

    public String name() { return "output-token-budget"; }

    @Override
    public GradeResult grade(EvalCase item, GenerationResponse response, long latency) {
        long tokens = response.usage().outputTokens();
        return tokens >= 0 && tokens <= limit ? GradeResult.pass(name(), 1, "within budget")
                : GradeResult.fail(name(), 0, "unknown or excessive token usage");
    }

    public GradeResult grade(EvalCase item, String text, List<ToolCall> calls, long latency) {
        return GradeResult.fail(name(), 0, "missing token usage");
    }

    public String configuration() { return name() + ":" + limit; }
}
