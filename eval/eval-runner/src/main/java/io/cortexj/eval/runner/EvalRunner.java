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
import java.util.Locale;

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
        this.graders = new ArrayList<Grader>(graders);
        this.experimentStore = experimentStore;
    }

    public EvalReport run(EvalSuite suite, String modelId, TextGenerationCapability model) {
        List<EvalCaseResult> results = new ArrayList<EvalCaseResult>();
        for (EvalCase evalCase : suite.cases()) {
            long start = System.nanoTime();
            GenerationResponse response = model.generate(GenerationRequest.prompt(evalCase.prompt()));
            long latencyMs = (System.nanoTime() - start) / 1_000_000L;
            List<GradeResult> grades = new ArrayList<GradeResult>();
            for (Grader grader : graders) {
                grades.add(grader.grade(evalCase, response.text(), response.toolCalls(), latencyMs));
            }
            results.add(new EvalCaseResult(evalCase.id(), response.text(), latencyMs, grades));
        }
        EvalReport report = new EvalReport(suite.name(), modelId, results);
        if (experimentStore != null) {
            Experiment exp = experimentStore.start(
                    "eval-" + suite.name(), 0L, "", ModelIdentity.of(modelId, "eval"), "eval-runner");
            try {
                exp.parameter("suite", suite.name());
                exp.parameter("cases", String.valueOf(results.size()));
                exp.metric("pass_rate", String.format(Locale.ROOT, "%.4f", report.passRate()));
                exp.metric("mean_score", String.format(Locale.ROOT, "%.4f", report.meanScore()));
            } finally {
                try {
                    exp.close();
                } catch (Exception e) {
                    throw new IllegalStateException("failed to close eval experiment", e);
                }
            }
        }
        return report;
    }
}
