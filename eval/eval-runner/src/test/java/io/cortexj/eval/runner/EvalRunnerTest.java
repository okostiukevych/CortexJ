package io.cortexj.eval.runner;

import io.cortexj.eval.EvalCase;
import io.cortexj.eval.EvalReport;
import io.cortexj.eval.EvalSuite;
import io.cortexj.eval.Grader;
import io.cortexj.eval.RegressionDiff;
import io.cortexj.experiments.local.LocalExperimentStore;
import io.cortexj.inference.FinishReason;
import io.cortexj.inference.GenerationRequest;
import io.cortexj.inference.GenerationResponse;
import io.cortexj.inference.TextGenerationCapability;
import io.cortexj.inference.TokenUsage;
import io.cortexj.model.ToolCall;
import io.cortexj.stream.TokenStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EvalRunnerTest extends io.cortexj.eval.tck.EvalContract {

    protected Grader equalityGrader() { return new ExactMatchGrader(false); }


    @TempDir
    Path tempDir;

    @Test
    void runsDeterministicAndLlmJudgeGradersWithRegressionDiffAndExperimentLogging() {
        EvalSuite suite = new EvalSuite("qa-smoke", Arrays.asList(
                EvalCase.of("c1", "2+2?", "{\"answer\":\"4\"}"),
                EvalCase.of("c2", "capital of France?", "{\"answer\":\"Paris\"}")));

        TextGenerationCapability goodModel = new TextGenerationCapability() {
            @Override
            public GenerationResponse generate(GenerationRequest request) {
                String out = request.prompt().contains("2+2")
                        ? "{\"answer\":\"4\"}"
                        : "{\"answer\":\"Paris\"}";
                return new GenerationResponse(out, FinishReason.STOP, TokenUsage.unknown(),
                        Collections.<String, String>emptyMap());
            }

            @Override
            public TokenStream stream(GenerationRequest request) {
                throw new UnsupportedOperationException();
            }
        };

        TextGenerationCapability regressedModel = new TextGenerationCapability() {
            @Override
            public GenerationResponse generate(GenerationRequest request) {
                String out = request.prompt().contains("2+2")
                        ? "{\"answer\":\"4\"}"
                        : "{\"answer\":\"Lyon\"}";
                return new GenerationResponse(out, FinishReason.STOP, TokenUsage.unknown(),
                        Collections.<String, String>emptyMap());
            }

            @Override
            public TokenStream stream(GenerationRequest request) {
                throw new UnsupportedOperationException();
            }
        };

        TextGenerationCapability judge = new TextGenerationCapability() {
            @Override
            public GenerationResponse generate(GenerationRequest request) {
                boolean ok = request.prompt().contains("Candidate: {\"answer\":\"4\"}")
                        || request.prompt().contains("Candidate: {\"answer\":\"Paris\"}");
                return new GenerationResponse(
                        ok ? "{\"pass\":true,\"score\":1.0,\"reason\":\"correct\"}"
                                : "{\"pass\":false,\"score\":0.0,\"reason\":\"wrong\"}",
                        FinishReason.STOP, TokenUsage.unknown(), Collections.<String, String>emptyMap());
            }

            @Override
            public TokenStream stream(GenerationRequest request) {
                throw new UnsupportedOperationException();
            }
        };

        LocalExperimentStore store = new LocalExperimentStore(tempDir);
        EvalRunner runner = new EvalRunner(Arrays.<Grader>asList(
                new ExactMatchGrader(false),
                new JsonValidityGrader(Collections.singletonList("answer")),
                new LatencyBudgetGrader(5_000L),
                new LlmJudgeGrader(judge, "exact factual accuracy")), store);

        EvalReport baseline = runner.run(suite, "model-v1", goodModel);
        assertEquals(1.0d, baseline.passRate(), 1e-9);
        assertTrue(baseline.toMarkdown().contains("100.0%"));
        assertEquals(1, store.list().size());

        EvalReport candidate = runner.run(suite, "model-v2", regressedModel);
        assertEquals(0.5d, candidate.passRate(), 1e-9);

        RegressionDiff diff = candidate.diffAgainst(baseline);
        assertTrue(diff.hasRegression());
        assertEquals(Collections.singletonList("c2"), diff.regressedCaseIds());
        assertTrue(diff.improvedCaseIds().isEmpty());
    }

    @Test
    void gradesToolTrajectoryAccurately() {
        EvalCase tc = new EvalCase("tool-1", "check weather", "",
                Arrays.asList("geocode", "get_weather"), null);
        TextGenerationCapability agent = new TextGenerationCapability() {
            @Override
            public GenerationResponse generate(GenerationRequest request) {
                return new GenerationResponse("Sunny", FinishReason.STOP, TokenUsage.unknown(),
                        Collections.<String, String>emptyMap(),
                        Arrays.asList(
                                new ToolCall("1", "geocode", "{}"),
                                new ToolCall("2", "get_weather", "{}")));
            }

            @Override
            public TokenStream stream(GenerationRequest request) {
                throw new UnsupportedOperationException();
            }
        };
        EvalRunner runner = new EvalRunner(Collections.<Grader>singletonList(new ToolTrajectoryGrader()));
        EvalReport report = runner.run(new EvalSuite("tools", Collections.singletonList(tc)), "agent-1", agent);
        assertEquals(1.0d, report.passRate(), 1e-9);
        assertFalse(report.diffAgainst(report).hasRegression());
    }

    private TextGenerationCapability replies(String... answers) {
        return new TextGenerationCapability() {
            private int index;
            public GenerationResponse generate(GenerationRequest request) {
                return new GenerationResponse(answers[index++], FinishReason.STOP, new TokenUsage(1, 2), null);
            }
            public TokenStream stream(GenerationRequest request) { throw new UnsupportedOperationException(); }
        };
    }

    @Test
    void strictJudgeSchemaAndTokenAccounting() {
        EvalCase item = EvalCase.of("id", "ask", "answer");
        for (String bad : Arrays.asList("{\"pass\":true}", "{\"pass\":true,\"score\":1,\"reason\":\"ok\"} {}",
                "{\"pass\":true,\"score\":2,\"reason\":\"ok\"}", "{\"pass\":\"true\",\"score\":1,\"reason\":\"\"}")) {
            assertFalse(new LlmJudgeGrader(replies(bad), null).grade(item, "a", null, 1).passed());
        }
        JsonValidityGrader schema = JsonValidityGrader.fromSchema(
                "{\"type\":\"object\",\"required\":[\"ok\"],\"properties\":{\"ok\":{\"type\":\"boolean\"}}}");
        assertFalse(schema.grade(item, "{\"ok\":\"true\"}", null, 1).passed());
        assertTrue(schema.grade(item, "{\"ok\":true}", null, 1).passed());
        assertFalse(new TokenBudgetGrader(3).grade(item,
                new GenerationResponse("answer", null, TokenUsage.unknown(), null), 1).passed());
        assertTrue(new RegexGrader("^ans").grade(item, "answer", null, 1).passed());
        assertFalse(new LatencyBudgetGrader(1).grade(item, "answer", null, 2).passed());
    }

    @Test
    void passAtKAndBaselineEvidenceSurviveReload(@TempDir Path directory) throws Exception {
        LocalExperimentStore store = new LocalExperimentStore(directory);
        EvalSuite suite = new EvalSuite("suite", Arrays.asList(EvalCase.of("one", "private question", "yes")));
        EvalRunner runner = new EvalRunner(Arrays.asList(new ExactMatchGrader(false), new TokenBudgetGrader(2)), store);
        var model = io.cortexj.meta.ModelIdentity.of("m", "r");
        EvalReport first = runner.run(suite, model, "cpu", replies("no", "yes"), 2, null);
        assertEquals(1.0, first.passAtK());
        EvalReport second = runner.run(suite, model, "cpu", replies("no", "no"), 2, first.runId());
        var record = store.get(second.runId());
        assertEquals("true", record.metrics().get("regression"));
        assertEquals("-1.0", record.metrics().get("pass_rate_delta"));
        assertEquals(2, record.provenance().checksums().size());
        for (String artifact : record.artifacts()) {
            String report = java.nio.file.Files.readString(Path.of(artifact));
            assertTrue(report.contains(second.runId()));
            assertFalse(report.contains("private question"));
        }
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () ->
                runner.run(suite, model, "cpu", replies("yes"), 1, first.runId()));
        org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class, () ->
                runner.run(suite, model, "cpu", replies(), 1, null));
        assertEquals(2, store.list().size());
    }
}
