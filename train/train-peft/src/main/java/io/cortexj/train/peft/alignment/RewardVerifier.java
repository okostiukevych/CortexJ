package io.cortexj.train.peft.alignment;

/** Deterministic reward for a prompt and one candidate completion. */
@FunctionalInterface
public interface RewardVerifier {
    double score(String prompt, String completion);
}
