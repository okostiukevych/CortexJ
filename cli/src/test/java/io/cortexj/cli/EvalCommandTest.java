package io.cortexj.cli;

import io.cortexj.CortexJ;
import io.cortexj.eval.EvalCase;
import io.cortexj.eval.runner.EvalSuiteFile;
import io.cortexj.eval.runner.LlmJudgeGrader;
import io.cortexj.experiments.local.LocalExperimentStore;
import io.cortexj.inference.*;
import io.cortexj.meta.ModelIdentity;
import io.cortexj.model.ModelHandle;
import io.cortexj.model.ModelReference;
import io.cortexj.stream.TokenStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class EvalCommandTest {
    private static TextGenerationCapability model(String answer) {
        return new TextGenerationCapability() {
            public GenerationResponse generate(GenerationRequest request) {
                assertEquals("001", request.evalCaseId());
                assertNotNull(request.experimentRunId());
                return new GenerationResponse(answer, FinishReason.STOP, new TokenUsage(1, 1), null);
            }
            public TokenStream stream(GenerationRequest request) { throw new UnsupportedOperationException(); }
        };
    }

    @Test
    void regressionReturnsNonzeroEvenWhenAbsoluteThresholdIsMet(@TempDir Path dir) throws Exception {
        Path suite = dir.resolve("suite.yaml");
        Files.write(suite, "name: qa\ndataset: rows.jsonl\nminimumPassRate: 0\n".getBytes(StandardCharsets.UTF_8));
        Files.write(dir.resolve("rows.jsonl"),
                "{\"id\":\"001\",\"prompt\":\"Q\",\"expected\":\"yes\"}\n".getBytes(StandardCharsets.UTF_8));
        EvalSuiteFile spec = EvalSuiteFile.load(suite);
        LocalExperimentStore store = new LocalExperimentStore(dir.resolve("runs"));
        ModelIdentity identity = ModelIdentity.of("m", "rev");
        assertEquals(0, EvalCommand.evaluate(spec, store, null, identity, "local", model("yes")));
        String baseline = store.list().get(0).id();
        Path rows = dir.resolve("rows.jsonl");
        String revised = "{\"id\":\"001\",\"prompt\":\"New Q\",\"expected\":\"yes\"}\n";
        Files.write(rows, revised.getBytes(StandardCharsets.UTF_8));
        EvalSuiteFile changed = EvalSuiteFile.load(suite);
        assertEquals(1, EvalCommand.evaluate(changed, store, baseline, identity, "local", model("no")));
        Files.write(rows, revised.replace("yes", "no").getBytes(StandardCharsets.UTF_8));
        assertThrows(IllegalArgumentException.class, () ->
                EvalCommand.evaluate(EvalSuiteFile.load(suite), store, baseline, identity, "local", model("no")));
        for (String option : new String[]{"--baselne", "--baseline", "--model"}) {
            assertThrows(IllegalArgumentException.class, () -> EvalCommand.run(null,
                    new String[]{"eval", suite.toString(), "--model", "m", option, ""}));
        }
        assertEquals(2, CortexJMain.run(new String[]{"eval", suite.toString()}));
    }

    @Test
    void malformedDatasetCannotChangeTheExpectedAnswer(@TempDir Path dir) throws Exception {
        Path suite = dir.resolve("suite.yaml");
        Files.write(suite, "name: qa\ndataset: rows.jsonl\n".getBytes(StandardCharsets.UTF_8));
        for (String tail : new String[]{"\"expected\":\"yes\",\"expected\":\"no\"",
                "\"expected\":yes", "\"expected\":\"yes\",", "\"expected\":\"yes\" \"id\":\"2\""}) {
            String row = "{\"id\":\"001\",\"prompt\":\"Q\"," + tail + "}";
            Files.write(dir.resolve("rows.jsonl"), row.getBytes(StandardCharsets.UTF_8));
            assertThrows(java.io.IOException.class, () -> EvalSuiteFile.load(suite));
        }
    }

    @Test
    void liveJudgeWhenConfigured() {
        String ref = System.getenv("CORTEXJ_EVAL_JUDGE_MODEL");
        org.junit.jupiter.api.Assumptions.assumeTrue(ref != null && !ref.trim().isEmpty());
        try (CortexJ platform = CortexJ.builder().build();
             ModelHandle handle = platform.models().load(ModelReference.of(ref))) {
            LlmJudgeGrader judge = new LlmJudgeGrader(handle.capability(TextGenerationCapability.class),
                    "Accept the exact answer 4.");
            assertTrue(judge.grade(EvalCase.of("math", "2+2", "4"), "4", null, 1).passed());
        }
    }
}
