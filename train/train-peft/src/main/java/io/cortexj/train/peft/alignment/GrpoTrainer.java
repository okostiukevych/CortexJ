package io.cortexj.train.peft.alignment;

import java.util.List;

/**
 * Group Relative Policy Optimization (GRPO) objective and group-advantage
 * estimator for critic-free RL post-training over PEFT/LoRA (#269).
 *
 * <p>For each prompt, GRPO samples a group of {@code G} completions, scores
 * them with a verifiable {@link RewardFunction}, normalizes rewards within the
 * group {@code A_i = (r_i - mean(r)) / (std(r) + eps)}, and optimizes the
 * clipped surrogate objective regularized by KL divergence against the
 * reference policy.</p>
 */
public final class GrpoTrainer {

    @FunctionalInterface
    public interface RewardFunction {
        double score(String prompt, String completion);
    }

    public static final class Sample {
        private final String completion;
        private final double policyLogP;
        private final double oldPolicyLogP;
        private final double refPolicyLogP;

        public Sample(String completion, double policyLogP, double oldPolicyLogP, double refPolicyLogP) {
            this.completion = completion == null ? "" : completion;
            this.policyLogP = policyLogP;
            this.oldPolicyLogP = oldPolicyLogP;
            this.refPolicyLogP = refPolicyLogP;
        }

        public String completion() {
            return completion;
        }

        public double policyLogP() {
            return policyLogP;
        }

        public double oldPolicyLogP() {
            return oldPolicyLogP;
        }

        public double refPolicyLogP() {
            return refPolicyLogP;
        }
    }

    public static final class GroupStepResult {
        private final double loss;
        private final double meanReward;
        private final double meanKl;
        private final double[] advantages;
        private final double[] policyLogPGrads;

        public GroupStepResult(double loss,
                               double meanReward,
                               double meanKl,
                               double[] advantages,
                               double[] policyLogPGrads) {
            this.loss = loss;
            this.meanReward = meanReward;
            this.meanKl = meanKl;
            this.advantages = advantages.clone();
            this.policyLogPGrads = policyLogPGrads.clone();
        }

        public double loss() {
            return loss;
        }

        public double meanReward() {
            return meanReward;
        }

        public double meanKl() {
            return meanKl;
        }

        public double[] advantages() {
            return advantages.clone();
        }

        public double[] policyLogPGrads() {
            return policyLogPGrads.clone();
        }
    }

    private final double clipEpsilon;
    private final double klBeta;
    private final double advantageEps;

    public GrpoTrainer(double clipEpsilon, double klBeta) {
        this(clipEpsilon, klBeta, 1e-8);
    }

    public GrpoTrainer(double clipEpsilon, double klBeta, double advantageEps) {
        if (!Double.isFinite(clipEpsilon) || clipEpsilon <= 0.0) {
            throw new IllegalArgumentException("clipEpsilon must be positive");
        }
        if (!Double.isFinite(klBeta) || klBeta < 0.0) {
            throw new IllegalArgumentException("klBeta must be non-negative");
        }
        this.clipEpsilon = clipEpsilon;
        this.klBeta = klBeta;
        this.advantageEps = advantageEps > 0.0 ? advantageEps : 1e-8;
    }

    /**
     * Computes zero-mean, unit-variance group-relative advantages for a group
     * of scalar rewards.
     */
    public double[] computeGroupAdvantages(double[] rewards) {
        if (rewards == null || rewards.length == 0) {
            throw new IllegalArgumentException("rewards must not be empty");
        }
        double mean = 0.0;
        for (double r : rewards) {
            mean += r;
        }
        mean /= rewards.length;
        double var = 0.0;
        for (double r : rewards) {
            double d = r - mean;
            var += d * d;
        }
        var /= rewards.length;
        double std = Math.sqrt(var);
        double[] adv = new double[rewards.length];
        if (std < 1e-12) {
            return adv; // all zeros when group rewards are identical
        }
        for (int i = 0; i < rewards.length; i++) {
            adv[i] = (rewards[i] - mean) / (std + advantageEps);
        }
        return adv;
    }

    /**
     * Evaluates one GRPO group objective and analytic policy log-prob gradients
     * for {@code samples} generated from {@code prompt}.
     */
    public GroupStepResult evaluateGroup(String prompt, List<Sample> samples, RewardFunction rewardFn) {
        if (samples == null || samples.isEmpty() || rewardFn == null) {
            throw new IllegalArgumentException("samples and rewardFn must not be null or empty");
        }
        int g = samples.size();
        double[] rewards = new double[g];
        double rewardSum = 0.0;
        for (int i = 0; i < g; i++) {
            rewards[i] = rewardFn.score(prompt, samples.get(i).completion());
            rewardSum += rewards[i];
        }
        double[] advantages = computeGroupAdvantages(rewards);
        double[] grads = new double[g];
        double totalLoss = 0.0;
        double totalKl = 0.0;

        for (int i = 0; i < g; i++) {
            Sample s = samples.get(i);
            double adv = advantages[i];
            double ratio = Math.exp(s.policyLogP() - s.oldPolicyLogP());
            double clippedRatio = Math.max(1.0 - clipEpsilon, Math.min(1.0 + clipEpsilon, ratio));
            double unclippedObj = ratio * adv;
            double clippedObj = clippedRatio * adv;
            boolean useUnclipped = unclippedObj <= clippedObj;
            double surrogate = useUnclipped ? unclippedObj : clippedObj;

            // Unbiased non-negative Schulman KL estimator: exp(log_ref - log_pi) - (log_ref - log_pi) - 1
            double logRefMinusPi = s.refPolicyLogP() - s.policyLogP();
            double kl = Math.exp(logRefMinusPi) - logRefMinusPi - 1.0;
            totalKl += kl;
            totalLoss += (-surrogate + klBeta * kl) / g;

            double dSurrogateDLogP = useUnclipped ? (ratio * adv) : 0.0;
            double dKlDLogP = -Math.exp(logRefMinusPi) + 1.0;
            grads[i] = (-dSurrogateDLogP + klBeta * dKlDLogP) / g;
        }
        return new GroupStepResult(totalLoss, rewardSum / g, totalKl / g, advantages, grads);
    }
}
