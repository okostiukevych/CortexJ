package io.cortexj.eval.runner;

import io.cortexj.eval.EvalCase;
import io.cortexj.eval.EvalCaseResult;
import io.cortexj.eval.EvalReport;
import io.cortexj.eval.EvalSuite;
import io.cortexj.eval.GradeResult;
import io.cortexj.eval.Grader;
import io.cortexj.experiments.Experiment;
import io.cortexj.experiments.ExperimentStore;
import io.cortexj.inference.GenerationRequest;
import io.cortexj.inference.GenerationResponse;
import io.cortexj.inference.TextGenerationCapability;
import io.cortexj.meta.ModelIdentity;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.nio.file.Path;
import java.nio.file.Files;
import java.io.IOException;
import java.io.UncheckedIOException;
import io.cortexj.experiments.ExperimentRecord;
import io.cortexj.eval.RegressionDiff;
import io.cortexj.data.Fingerprint;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Executes an {@link EvalSuite} against any CortexJ {@link TextGenerationCapability},
 * grades every case, and optionally logs results into an {@link ExperimentStore} (#267).
 */
public final class EvalRunner {

    private final List<Grader> graders;
    private final ExperimentStore experimentStore;

    public EvalRunner(List<Grader> graders) {
        this(graders, null);
    }

    public EvalRunner(List<Grader> graders, ExperimentStore experimentStore) {
        if (graders == null || graders.isEmpty()) {
            throw new IllegalArgumentException("at least one grader is required");
        }
        this.graders = List.copyOf(graders);
        this.experimentStore = experimentStore;
    }

    public EvalReport run(EvalSuite suite, String modelId, TextGenerationCapability model) {
        return run(suite, ModelIdentity.of(modelId, null), "eval-runner", model, 1, null);
    }

    public EvalReport run(EvalSuite suite, ModelIdentity modelId, String backend,
                          TextGenerationCapability model, int k, String baselineId) {
        if (k < 1 || k > 100) throw new IllegalArgumentException("k must be between 1 and 100");
        String fingerprint = fingerprint(suite, true);
        String contract = fingerprint(suite, false);
        EvalReport baseline = baselineId == null ? null : baseline(baselineId, suite, contract, k);
        Experiment run = experimentStore == null ? null : experimentStore.start(
                "eval-" + suite.name(), null, fingerprint, modelId, backend);
        String runId = run == null ? "" : run.id();
        try {
            List<EvalCaseResult> results = new ArrayList<>();
            for (EvalCase item : suite.cases()) {
                EvalCaseResult best = null;
                for (int i = 0; i < k; i++) {
                    GenerationRequest request = GenerationRequest.builder().prompt(item.prompt())
                            .evalCaseId(item.id()).experimentRunId(runId).build();
                    long start = System.nanoTime();
                    GenerationResponse response = model.generate(request);
                    long latency = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                    List<GradeResult> grades = new ArrayList<>();
                    for (Grader grader : graders) grades.add(grader.grade(item, response, latency));
                    EvalCaseResult attempt = new EvalCaseResult(item.id(), response.text(), latency, grades);
                    if (best == null || (attempt.passed() && !best.passed())
                            || (attempt.passed() == best.passed() && attempt.meanScore() > best.meanScore())) {
                        best = attempt;
                    }
                }
                results.add(best);
            }
            EvalReport report = new EvalReport(suite.name(), modelId.toString(), results, k, runId);
            if (run != null) {
                persist(run, report, fingerprint, contract, baseline);
                run.close();
            }
            return report;
        } catch (Exception failure) {
            if (run != null) {
                try {
                    run.abort();
                } catch (Exception ex) {
                    failure.addSuppressed(ex);
                }
            }
            if (failure instanceof RuntimeException runtime) throw runtime;
            throw new IllegalStateException("Cannot record evaluation", failure);
        }
    }

    private static String fingerprint(EvalSuite suite, boolean includePrompt) {
        var rows = suite.cases().stream().map(item -> List.of(item.id(), includePrompt ? item.prompt() : "", item.expected(),
                item.expectedTools(), new java.util.TreeMap<>(item.metadata()))).toList();
        try {
            return Fingerprint.sha256Hex(new ObjectMapper().writeValueAsString(rows));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private EvalReport baseline(String id, EvalSuite suite, String contract, int k) {
        if (experimentStore == null) throw new IllegalArgumentException("A baseline requires an experiment store");
        ExperimentRecord stored = experimentStore.get(id);
        if (stored == null || !suite.name().equals(stored.parameters().get("suite"))
                || !contract.equals(stored.parameters().get("case_contract"))
                || !Integer.toString(k).equals(stored.parameters().get("k"))
                || !policy().equals(stored.parameters().get("graders"))) {
            throw new IllegalArgumentException("Missing or incompatible baseline " + id);
        }
        List<EvalCaseResult> cases = new ArrayList<>();
        for (EvalCase item : suite.cases()) {
            String prefix = "case." + item.id();
            String passed = stored.metrics().get(prefix + ".passed");
            String score = stored.metrics().get(prefix + ".score");
            if (!List.of("true", "false").contains(String.valueOf(passed)) || score == null) {
                throw new IllegalArgumentException("Incomplete baseline " + id);
            }
            cases.add(new EvalCaseResult(item.id(), "", 0,
                    List.of(new GradeResult("baseline", Boolean.parseBoolean(passed), Double.parseDouble(score), ""))));
        }
        return new EvalReport(suite.name(), stored.provenance().model().toString(), cases, k, id);
    }

    private String policy() {
        try {
            return Fingerprint.sha256Hex(new ObjectMapper().writeValueAsString(
                    graders.stream().map(Grader::configuration).toList()));
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private void persist(Experiment run, EvalReport report, String fingerprint,
                         String contract, EvalReport baseline) throws IOException {
        run.parameter("case_contract", contract);
        run.parameter("suite", report.suiteName());
        run.parameter("k", Integer.toString(report.k()));
        run.parameter("graders", policy());
        run.parameter("cases", Integer.toString(report.results().size()));
        run.metric("pass_rate", Double.toString(report.passRate()));
        run.metric("pass@" + report.k(), Double.toString(report.passAtK()));
        run.metric("mean_score", Double.toString(report.meanScore()));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (EvalCaseResult result : report.results()) {
            String prefix = "case." + result.caseId();
            run.metric(prefix + ".passed", Boolean.toString(result.passed()));
            run.metric(prefix + ".score", Double.toString(result.meanScore()));
            rows.add(Map.of("id", result.caseId(), "passed", result.passed(), "score", result.meanScore(),
                    "latencyMillis", result.latencyMillis()));
        }
        Map<String, Object> payload = new java.util.LinkedHashMap<>();
        payload.put("runId", run.id());
        payload.put("model", report.modelId());
        payload.put("suite", report.suiteName());
        payload.put("datasetFingerprint", fingerprint);
        payload.put("pass@" + report.k(), report.passRate());
        payload.put("meanScore", report.meanScore());
        payload.put("results", rows);
        String markdown = report.toMarkdown();
        if (baseline != null) {
            RegressionDiff diff = report.diffAgainst(baseline);
            run.parameter("baseline", baseline.runId());
            run.metric("pass_rate_delta", Double.toString(diff.passRateDelta()));
            run.metric("mean_score_delta", Double.toString(diff.scoreDelta()));
            run.metric("regression", Boolean.toString(diff.hasRegression()));
            payload.put("baseline", baseline.runId());
            payload.put("passRateDelta", diff.passRateDelta());
            payload.put("scoreDelta", diff.scoreDelta());
            payload.put("regressed", diff.regressedCaseIds());
            payload.put("improved", diff.improvedCaseIds());
            markdown += "\nBaseline " + baseline.runId() + ", pass rate delta " + diff.passRateDelta()
                    + ", mean score delta " + diff.scoreDelta() + "\n";
        }
        Path dir = Files.createTempDirectory("cortexj-eval-");
        Path json = dir.resolve("report.json");
        Path md = dir.resolve("report.md");
        try {
            new ObjectMapper().writeValue(json.toFile(), payload);
            Files.writeString(md, markdown);
            run.artifact(json);
            run.artifact(md);
        } finally {
            Files.deleteIfExists(json);
            Files.deleteIfExists(md);
            Files.deleteIfExists(dir);
        }
    }
}
