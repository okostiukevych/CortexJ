package io.cortexj.eval;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class EvalCaseResult {

    private final String caseId;
    private final String outputText;
    private final long latencyMillis;
    private final List<GradeResult> grades;

    public EvalCaseResult(String caseId, String outputText, long latencyMillis, List<GradeResult> grades) {
        this.caseId = caseId;
        this.outputText = outputText == null ? "" : outputText;
        this.latencyMillis = latencyMillis;
        this.grades = grades == null
                ? Collections.<GradeResult>emptyList()
                : Collections.unmodifiableList(new ArrayList<GradeResult>(grades));
    }

    public String caseId() {
        return caseId;
    }

    public String outputText() {
        return outputText;
    }

    public long latencyMillis() {
        return latencyMillis;
    }

    public List<GradeResult> grades() {
        return new ArrayList<GradeResult>(grades);
    }

    public boolean passed() {
        for (GradeResult g : grades) {
            if (!g.passed()) {
                return false;
            }
        }
        return !grades.isEmpty();
    }

    public double meanScore() {
        if (grades.isEmpty()) {
            return 0.0d;
        }
        double sum = 0.0d;
        for (GradeResult g : grades) {
            sum += g.score();
        }
        return sum / grades.size();
    }
}
