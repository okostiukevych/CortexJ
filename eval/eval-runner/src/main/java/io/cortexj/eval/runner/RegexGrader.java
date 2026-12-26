package io.cortexj.eval.runner;

import io.cortexj.eval.EvalCase;
import io.cortexj.eval.GradeResult;
import io.cortexj.eval.Grader;
import io.cortexj.model.ToolCall;

import java.util.List;
import java.util.regex.Pattern;

public final class RegexGrader implements Grader {

    private final Pattern pattern;

    public RegexGrader(String regex) {
        this.pattern = Pattern.compile(regex);
    }

    @Override
    public String name() {
        return "regex";
    }

    @Override
    public GradeResult grade(EvalCase evalCase, String outputText, List<ToolCall> toolCalls, long latencyMillis) {
        boolean matched = outputText != null && pattern.matcher(outputText).find();
        return matched
                ? GradeResult.pass(name(), 1.0d, "matched pattern")
                : GradeResult.fail(name(), 0.0d, "output did not match " + pattern.pattern());
    }

    public String configuration() { return name() + ":" + pattern.pattern(); }
}
