package io.cortexj.guardrails;

/**
 * Pre-inference guardrail evaluating and optionally redacting or blocking
 * prompt text before it reaches a model runtime.
 */
public interface InputGuard {

    String name();

    GuardDecision evaluate(String prompt);
}
