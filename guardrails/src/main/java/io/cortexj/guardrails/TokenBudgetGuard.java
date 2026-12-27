package io.cortexj.guardrails;

/**
 * Deterministic character-budget guardrail preventing oversized prompts or
 * runaway generations.
 */
public final class TokenBudgetGuard implements InputGuard, OutputGuard {

    private final int limit;
    private final java.util.function.ToIntFunction<String> counter;

    /** Supply the model tokenizer's count function for a token budget. */
    public static TokenBudgetGuard tokens(int maxTokens, java.util.function.ToIntFunction<String> counter) {
        return new TokenBudgetGuard(maxTokens, java.util.Objects.requireNonNull(counter));
    }

    public TokenBudgetGuard(int limit) {
        this(limit, null);
    }

    private TokenBudgetGuard(int limit, java.util.function.ToIntFunction<String> counter) {
        this.counter = counter;
        if (limit <= 0) {
            throw new IllegalArgumentException("limit must be positive");
        }
        this.limit = limit;
    }

    @Override
    public String name() {
        return "token-budget";
    }

    @Override
    public GuardDecision evaluate(String text) {
        int size = text == null ? 0 : counter == null ? text.length() : counter.applyAsInt(text);
        if (size < 0 || size > limit) {
            return GuardDecision.block(name(),
                    "content outside budget of " + limit + (counter == null ? " characters" : " tokens"));
        }
        return GuardDecision.allow(name());
    }
}
