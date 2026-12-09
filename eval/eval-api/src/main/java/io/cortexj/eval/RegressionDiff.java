package io.cortexj.eval;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class RegressionDiff {

    private final double baselinePassRate;
    private final double candidatePassRate;
    private final List<String> regressedCaseIds;
    private final List<String> improvedCaseIds;

    public RegressionDiff(double baselinePassRate, double candidatePassRate,
                          List<String> regressedCaseIds, List<String> improvedCaseIds) {
        this.baselinePassRate = baselinePassRate;
        this.candidatePassRate = candidatePassRate;
        this.regressedCaseIds = Collections.unmodifiableList(new ArrayList<String>(regressedCaseIds));
        this.improvedCaseIds = Collections.unmodifiableList(new ArrayList<String>(improvedCaseIds));
    }

    public double baselinePassRate() {
        return baselinePassRate;
    }

    public double candidatePassRate() {
        return candidatePassRate;
    }

    public double passRateDelta() {
        return candidatePassRate - baselinePassRate;
    }

    public List<String> regressedCaseIds() {
        return new ArrayList<String>(regressedCaseIds);
    }

    public List<String> improvedCaseIds() {
        return new ArrayList<String>(improvedCaseIds);
    }

    public boolean hasRegression() {
        return !regressedCaseIds.isEmpty() || candidatePassRate < baselinePassRate;
    }
}
