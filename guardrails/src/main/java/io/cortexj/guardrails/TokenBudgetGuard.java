package io.cortexj.guardrails;

/**
 * Deterministic character-budget guardrail preventing oversized prompts or
 * runaway generations.
 */
public final class TokenBudgetGuard implements InputGuard, OutputGuard {

    private final int maxChars;

    public TokenBudgetGuard(int maxChars) {
        if (maxChars <= 0) {
            throw new IllegalArgumentException("maxChars must be positive");
        }
        this.maxChars = maxChars;
    }

    @Override
    public String name() {
        return "token-budget";
    }

    @Override
    public GuardDecision evaluate(String text) {
        if (text != null && text.length() > maxChars) {
            return GuardDecision.block(name(),
                    "content length " + text.length() + " exceeds budget of " + maxChars + " characters");
        }
        return GuardDecision.allow(name());
    }
}
