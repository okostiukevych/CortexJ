package io.cortexj.eval;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class EvalReport {

    private final String suiteName;
    private final String modelId;
    private final List<EvalCaseResult> results;

    public EvalReport(String suiteName, String modelId, List<EvalCaseResult> results) {
        this.suiteName = suiteName == null ? "suite" : suiteName;
        this.modelId = modelId == null ? "unknown" : modelId;
        this.results = results == null
                ? Collections.<EvalCaseResult>emptyList()
                : Collections.unmodifiableList(new ArrayList<EvalCaseResult>(results));
    }

    public String suiteName() {
        return suiteName;
    }

    public String modelId() {
        return modelId;
    }

    public List<EvalCaseResult> results() {
        return new ArrayList<EvalCaseResult>(results);
    }

    public double passRate() {
        if (results.isEmpty()) {
            return 0.0d;
        }
        int passed = 0;
        for (EvalCaseResult r : results) {
            if (r.passed()) {
                passed++;
            }
        }
        return (double) passed / results.size();
    }

    public double meanScore() {
        if (results.isEmpty()) {
            return 0.0d;
        }
        double sum = 0.0d;
        for (EvalCaseResult r : results) {
            sum += r.meanScore();
        }
        return sum / results.size();
    }

    public RegressionDiff diffAgainst(EvalReport baseline) {
        Map<String, Boolean> baseMap = new LinkedHashMap<String, Boolean>();
        for (EvalCaseResult r : baseline.results) {
            baseMap.put(r.caseId(), Boolean.valueOf(r.passed()));
        }
        List<String> regressed = new ArrayList<String>();
        List<String> improved = new ArrayList<String>();
        for (EvalCaseResult r : results) {
            Boolean prev = baseMap.get(r.caseId());
            if (prev == null) {
                continue;
            }
            if (prev.booleanValue() && !r.passed()) {
                regressed.add(r.caseId());
            } else if (!prev.booleanValue() && r.passed()) {
                improved.add(r.caseId());
            }
        }
        return new RegressionDiff(baseline.passRate(), passRate(), regressed, improved);
    }

    public String toMarkdown() {
        StringBuilder sb = new StringBuilder();
        sb.append("# Eval Report: ").append(suiteName).append(" (").append(modelId).append(")\n\n");
        sb.append(String.format(Locale.ROOT, "- Pass rate: **%.1f%%**%n", passRate() * 100.0));
        sb.append(String.format(Locale.ROOT, "- Mean score: **%.3f**%n%n", meanScore()));
        sb.append("| Case | Passed | Score | Latency (ms) |\n|---|---|---|---|\n");
        for (EvalCaseResult r : results) {
            sb.append(String.format(Locale.ROOT, "| %s | %s | %.2f | %d |%n",
                    r.caseId(), r.passed() ? "PASS" : "FAIL", r.meanScore(), r.latencyMillis()));
        }
        return sb.toString();
    }
}
