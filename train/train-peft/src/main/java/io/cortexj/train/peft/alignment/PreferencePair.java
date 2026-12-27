package io.cortexj.train.peft.alignment;

/** One DPO example. Whitespace in the supplied text is significant. */
public record PreferencePair(String prompt, String chosen, String rejected) {
    public PreferencePair {
        if (prompt == null || prompt.isBlank() || chosen == null || chosen.isBlank()
                || rejected == null || rejected.isBlank() || chosen.equals(rejected)) {
            throw new IllegalArgumentException("provide a prompt and two distinct, nonblank completions");
        }
    }

    @FunctionalInterface
    public interface LogProbability {
        double score(String prompt, String completion);
    }

    public DpoLoss.Evaluation evaluate(DpoLoss objective, LogProbability policy, LogProbability reference) {
        return objective.evaluate(policy.score(prompt, chosen), policy.score(prompt, rejected),
                reference.score(prompt, chosen), reference.score(prompt, rejected));
    }
}
