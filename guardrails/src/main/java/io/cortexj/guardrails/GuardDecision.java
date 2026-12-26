package io.cortexj.guardrails;

/**
 * Outcome of evaluating an {@link InputGuard} or {@link OutputGuard}.
 */
public final class GuardDecision {

    public enum Action {
        ALLOW,
        REDACT,
        BLOCK,
        RETRY
    }

    private final Action action;
    private final String guardName;
    private final String rewrittenText;
    private final String reason;

    private GuardDecision(Action action, String guardName, String rewrittenText, String reason) {
        this.action = action;
        this.guardName = guardName == null ? "guard" : guardName;
        this.rewrittenText = rewrittenText;
        this.reason = reason == null ? "" : reason;
    }

    public static GuardDecision allow(String guardName) {
        return new GuardDecision(Action.ALLOW, guardName, null, "");
    }

    public static GuardDecision redact(String guardName, String rewrittenText, String reason) {
        return new GuardDecision(Action.REDACT, guardName, rewrittenText, reason);
    }

    static GuardDecision retry(String guardName) {
        return new GuardDecision(Action.RETRY, guardName, null, "");
    }

    public static GuardDecision block(String guardName, String reason) {
        return new GuardDecision(Action.BLOCK, guardName, null, reason);
    }

    public Action action() {
        return action;
    }

    public String guardName() {
        return guardName;
    }

    public String rewrittenText() {
        return rewrittenText;
    }

    public String reason() {
        return reason;
    }
}
