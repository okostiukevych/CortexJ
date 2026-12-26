package io.cortexj.guardrails;

import io.cortexj.ErrorCode;
import io.cortexj.error.CortexJException;

/**
 * Typed exception raised when an {@link InputGuard} or {@link OutputGuard}
 * blocks a request or response (or when schema repair retries are exhausted).
 */
public final class GuardrailViolationException extends CortexJException {

    private static final long serialVersionUID = 1L;

    private final String guardName;

    public GuardrailViolationException(String guardName, String message, String remediation) {
        super(ErrorCode.SEC_POLICY_BLOCKED, message, remediation);
        this.guardName = guardName == null ? "guard" : guardName;
        detail("guard", this.guardName);
    }

    public String guardName() {
        return guardName;
    }
}
