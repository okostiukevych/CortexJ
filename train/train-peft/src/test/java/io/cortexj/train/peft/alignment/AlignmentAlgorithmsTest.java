package io.cortexj.train.peft.alignment;

import org.junit.jupiter.api.Test;

import java.util.List;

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
}
