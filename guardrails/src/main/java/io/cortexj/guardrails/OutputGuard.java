package io.cortexj.guardrails;

/**
 * Post-inference guardrail evaluating and optionally redacting or blocking
 * generated model output before it is returned to the caller.
 */
public interface OutputGuard {

    String name();

    GuardDecision evaluate(String outputText);

    /**
     * Whether a {@link GuardDecision.Action#BLOCK} from this guard is eligible
     * for a bounded repair retry (e.g. malformed structured JSON).
     */
    default boolean retryable() {
        return false;
    }
}
