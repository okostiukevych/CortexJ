package io.cortexj.train.peft.alignment;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.nio.file.Path;
import io.cortexj.train.TrainingCheckpoint;
import io.cortexj.train.CheckpointOptimizer;
import io.cortexj.train.standard.Standard;
import io.cortexj.train.experiments.ExperimentTrainingListener;
import io.cortexj.experiments.local.LocalExperimentStore;
import io.cortexj.meta.ModelIdentity;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies DPO and GRPO post-training alignment objectives and gradients (#269).
 */
class AlignmentAlgorithmsTest {

    @Test
    void dpoLossAndGradientsMatchFiniteDifferenceAndImproveMargin() {
        DpoLoss dpo = new DpoLoss(0.1);
        double pChosen = -1.2;
        double pRejected = -1.0;
        double rChosen = -1.3;
        double rRejected = -1.1;

        DpoLoss.Evaluation eval = dpo.evaluate(pChosen, pRejected, rChosen, rRejected);
        double h = 1e-5;
        double numGradChosen = (dpo.evaluate(pChosen + h, pRejected, rChosen, rRejected).loss()
                - dpo.evaluate(pChosen - h, pRejected, rChosen, rRejected).loss()) / (2.0 * h);
        double numGradRejected = (dpo.evaluate(pChosen, pRejected + h, rChosen, rRejected).loss()
                - dpo.evaluate(pChosen, pRejected - h, rChosen, rRejected).loss()) / (2.0 * h);

        assertEquals(numGradChosen, eval.gradPolicyChosen(), 1e-6);
        assertEquals(numGradRejected, eval.gradPolicyRejected(), 1e-6);

        // Gradient descent on policy log-probs must increase margin and decrease loss
        double initialLoss = eval.loss();
        double initialMargin = eval.margin();
        for (int step = 0; step < 20; step++) {
            DpoLoss.Evaluation e = dpo.evaluate(pChosen, pRejected, rChosen, rRejected);
            pChosen -= 0.5 * e.gradPolicyChosen();
            pRejected -= 0.5 * e.gradPolicyRejected();
        }
        DpoLoss.Evaluation after = dpo.evaluate(pChosen, pRejected, rChosen, rRejected);
        assertTrue(after.loss() < initialLoss, "DPO loss must decrease");
        assertTrue(after.margin() > initialMargin, "DPO preference margin must increase");
    }

    @Test
    void grpoGroupAdvantagesAndPolicyStepPushHigherRewardCompletions() {
        GrpoTrainer grpo = new GrpoTrainer(0.2, 0.04);

        // Uniform rewards -> all advantages zero
        double[] uniform = grpo.computeGroupAdvantages(new double[]{1.0, 1.0, 1.0});
        for (double a : uniform) {
            assertEquals(0.0, a, 1e-9);
        }

        // Mixed rewards -> zero-mean, positive for best completion, negative for worst
        List<GrpoTrainer.Sample> samples = List.of(
                new GrpoTrainer.Sample("wrong", -1.0, -1.0, -1.0),
                new GrpoTrainer.Sample("partial", -1.0, -1.0, -1.0),
                new GrpoTrainer.Sample("correct", -1.0, -1.0, -1.0));
        GrpoTrainer.RewardFunction rewardFn = (prompt, completion) -> {
            if ("correct".equals(completion)) {
                return 1.0;
            }
            if ("partial".equals(completion)) {
                return 0.5;
            }
            return 0.0;
        };

        GrpoTrainer.GroupStepResult res = grpo.evaluateGroup("2+2=?", samples, rewardFn);
        assertEquals(0.5, res.meanReward(), 1e-9);
        assertEquals(0.0, res.meanKl(), 1e-9);
        assertTrue(res.advantages()[2] > 0.0, "best completion must have positive advantage");
        assertTrue(res.advantages()[0] < 0.0, "worst completion must have negative advantage");
        // Gradient descent pushes policyLogP UP for positive advantage (negative grad) and DOWN for negative advantage
        assertTrue(res.policyLogPGrads()[2] < 0.0);
        assertTrue(res.policyLogPGrads()[0] > 0.0);
    }

    @Test
    void alignmentRewardImprovesAcrossCheckpoint(@TempDir Path dir) throws Exception {
        var pair = new PreferencePair("2+2", "4", "5");
        var dpo = pair.evaluate(new DpoLoss(0.1), (q, c) -> c.equals("4") ? -0.2 : -2,
                (q, c) -> -Math.log(2));
        assertTrue(dpo.margin() > 0);
        assertThrows(IllegalArgumentException.class, () -> new PreferencePair("q", "4", "4"));
        var trainer = new GrpoTrainer(0.2, 0.01);
        RewardVerifier verifier = (q, c) -> c.equals("4") ? 1 : 0;
        var start = new TrainingCheckpoint(0, 0, 7, 0, new double[]{0.5, 0}, new double[2], new double[2]);
        var full = trainer.fitPair(pair, verifier, 20, optimizer(), start, null);
        var store = new LocalExperimentStore(dir.resolve("runs"));
        String id;
        try (var run = store.start("grpo", 7L, "synthetic-pair", ModelIdentity.of("scalar", "v1"), "cpu")) {
            id = run.id();
            run.parameter("prompt", pair.prompt());
            run.parameter("chosen", pair.chosen());
            run.parameter("rejected", pair.rejected());
            var listener = new ExperimentTrainingListener(run);
            var mid = trainer.fitPair(pair, verifier, 10, optimizer(), start, listener);
            Path file = dir.resolve("parent.cjtensor");
            mid.save(file);
            run.artifact(file);
            var resumed = trainer.fitPair(pair, verifier, 10, optimizer(), TrainingCheckpoint.load(file), listener);
            assertArrayEquals(full.weights(), resumed.weights());
            assertArrayEquals(full.optimizerM(), resumed.optimizerM());
            assertArrayEquals(full.optimizerV(), resumed.optimizerV());
        }
        var captured = store.get(id);
        assertEquals(1, captured.artifacts().size());
        assertTrue(Double.parseDouble(captured.metrics().get("expectedReward.20"))
                > Double.parseDouble(captured.metrics().get("expectedReward.1")));
        assertTrue(Double.parseDouble(captured.metrics().get("kl.20")) >= 0);
    }

    private static CheckpointOptimizer optimizer() {
        return (CheckpointOptimizer) Standard.adamW(0.05);
    }

    @Test
    void clippedGradientAndKlMatchCentralDifferences() {
        var trainer = new GrpoTrainer(0.2, 0.04);
        for (double logP : new double[]{-1.05, -0.5}) {
            double h = 1e-6;
            double numeric = (evaluate(trainer, logP + h).loss() - evaluate(trainer, logP - h).loss()) / (2 * h);
            assertEquals(numeric, evaluate(trainer, logP).policyLogPGrads()[0], 1e-7);
        }
        assertThrows(IllegalArgumentException.class, () -> trainer.computeGroupAdvantages(new double[]{Double.NaN}));
        assertThrows(IllegalArgumentException.class, () -> new DpoLoss(1).evaluate(Double.NaN, 0, 0, 0));
    }

    private static GrpoTrainer.GroupStepResult evaluate(GrpoTrainer trainer, double logP) {
        return trainer.evaluateGroup("q", List.of(new GrpoTrainer.Sample("good", logP, -1, -0.9),
                new GrpoTrainer.Sample("bad", -1, -1, -1)), (prompt, c) -> c.equals("good") ? 1 : 0);
    }
}
