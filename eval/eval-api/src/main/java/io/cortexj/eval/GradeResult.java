package io.cortexj.eval;

public final class GradeResult {

    private final String graderName;
    private final boolean passed;
    private final double score;
    private final String reason;

    public GradeResult(String graderName, boolean passed, double score, String reason) {
        this.graderName = graderName == null ? "grader" : graderName;
        this.passed = passed;
        if (!Double.isFinite(score) || score < 0 || score > 1) throw new IllegalArgumentException("Invalid score");
        this.score = score;
        this.reason = reason == null ? "" : reason;
    }

    public static GradeResult pass(String graderName, double score, String reason) {
        return new GradeResult(graderName, true, score, reason);
    }

    public static GradeResult fail(String graderName, double score, String reason) {
        return new GradeResult(graderName, false, score, reason);
    }

    public String graderName() {
        return graderName;
    }

    public boolean passed() {
        return passed;
    }

    public double score() {
        return score;
    }

    public String reason() {
        return reason;
    }
}
