package io.cortexj.eval;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class EvalReport {

    private final int k;
    private final String runId;
    private final String suiteName;
    private final String modelId;
    private final List<EvalCaseResult> results;

    public EvalReport(String suiteName, String modelId, List<EvalCaseResult> results) {
        this(suiteName, modelId, results, 1, "");
    }

    public EvalReport(String suiteName, String modelId, List<EvalCaseResult> results, int k, String runId) {
        if (k <= 0 || results == null || results.isEmpty()) throw new IllegalArgumentException("Empty report");
        java.util.Set<String> ids = new java.util.HashSet<>();
        for (EvalCaseResult result : results) {
            if (result.caseId() == null || !ids.add(result.caseId())) {
                throw new IllegalArgumentException("Invalid or duplicate result id");
            }
        }
        this.k = k;
        this.runId = runId;
        this.suiteName = suiteName == null ? "suite" : suiteName;
        this.modelId = modelId == null ? "unknown" : modelId;
        this.results = Collections.unmodifiableList(new ArrayList<>(results));
    }

    public int k() { return k; }
    public String runId() { return runId; }

    /** Each case contributes its best of k attempts, preferring passes. */
    public double passAtK() { return passRate(); }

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
        if (!suiteName.equals(baseline.suiteName) || baseline.k != k || baseline.results.size() != results.size()) {
            throw new IllegalArgumentException("Baseline suite, k or case count differs");
        }
        Map<String, Boolean> baseMap = new LinkedHashMap<String, Boolean>();
        for (EvalCaseResult r : baseline.results) {
            baseMap.put(r.caseId(), Boolean.valueOf(r.passed()));
        }
        List<String> regressed = new ArrayList<String>();
        List<String> improved = new ArrayList<String>();
        for (EvalCaseResult r : results) {
            Boolean prev = baseMap.get(r.caseId());
            if (prev == null) {
                throw new IllegalArgumentException("Baseline case set differs");
            }
            if (prev.booleanValue() && !r.passed()) {
                regressed.add(r.caseId());
            } else if (!prev.booleanValue() && r.passed()) {
                improved.add(r.caseId());
            }
        }
        return new RegressionDiff(baseline.passRate(), passRate(), regressed, improved, meanScore() - baseline.meanScore());
    }

    public String toMarkdown() {
        StringBuilder sb = new StringBuilder();
        sb.append("# Eval Report: ").append(escape(suiteName)).append(" (").append(escape(modelId)).append(")\n\n");
        sb.append("- Run ").append(escape(runId)).append(" / pass@").append(k).append("\n");
        sb.append(String.format(Locale.ROOT, "- Pass rate: **%.1f%%**%n", passRate() * 100.0));
        sb.append(String.format(Locale.ROOT, "- Mean score: **%.3f**%n%n", meanScore()));
        sb.append("| Case | Passed | Score | Latency (ms) |\n|---|---|---|---|\n");
        for (EvalCaseResult r : results) {
            sb.append(String.format(Locale.ROOT, "| %s | %s | %.2f | %d |%n",
                    escape(r.caseId()), r.passed() ? "PASS" : "FAIL", r.meanScore(), r.latencyMillis()));
        }
        return sb.toString();
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("|", "&#124;").replace("\r", " ").replace("\n", " ")
                .replace("[", "&#91;").replace("]", "&#93;");
    }
}
