package io.cortexj.train.peft.alignment;

/**
 * Direct Preference Optimization (DPO) objective and analytic gradients over
 * PEFT/LoRA log-probabilities (#269).
 *
 * <p>Objective (Rafailov et al., 2023):
 * <pre>
 *   margin = beta * ((policyChosenLogP - refChosenLogP) - (policyRejectedLogP - refRejectedLogP))
 *   loss   = -log(sigmoid(margin)) = log(1 + exp(-margin))
 * </pre>
 * </p>
 */
public final class DpoLoss {

    private final double beta;

    public DpoLoss(double beta) {
        if (!Double.isFinite(beta) || beta <= 0.0) {
            throw new IllegalArgumentException("DPO beta must be finite and positive");
        }
        this.beta = beta;
    }

    public double beta() {
        return beta;
    }

    public static final class Evaluation {
        private final double loss;
        private final double margin;
        private final double chosenReward;
        private final double rejectedReward;
        private final double gradPolicyChosen;
        private final double gradPolicyRejected;

        public Evaluation(double loss,
                          double margin,
                          double chosenReward,
                          double rejectedReward,
                          double gradPolicyChosen,
                          double gradPolicyRejected) {
            this.loss = loss;
            this.margin = margin;
            this.chosenReward = chosenReward;
            this.rejectedReward = rejectedReward;
            this.gradPolicyChosen = gradPolicyChosen;
            this.gradPolicyRejected = gradPolicyRejected;
        }

        public double loss() {
            return loss;
        }

        public double margin() {
            return margin;
        }

        public double chosenReward() {
            return chosenReward;
        }

        public double rejectedReward() {
            return rejectedReward;
        }

        /** Analytic gradient d(loss) / d(policyChosenLogP). */
        public double gradPolicyChosen() {
            return gradPolicyChosen;
        }

        /** Analytic gradient d(loss) / d(policyRejectedLogP). */
        public double gradPolicyRejected() {
            return gradPolicyRejected;
        }
    }

    /**
     * Evaluates DPO loss, implicit rewards, and analytic gradients for one
     * preference pair {@code (chosen, rejected)}.
     */
    public Evaluation evaluate(double policyChosenLogP,
                               double policyRejectedLogP,
                               double refChosenLogP,
                               double refRejectedLogP) {
        double chosenReward = beta * (policyChosenLogP - refChosenLogP);
        double rejectedReward = beta * (policyRejectedLogP - refRejectedLogP);
        double margin = chosenReward - rejectedReward;
        if (!Double.isFinite(margin)) {
            throw new IllegalArgumentException("non-finite DPO margin");
        }
        double loss = softplus(-margin);
        double sigNegMargin = sigmoid(-margin);
        double gradChosen = -beta * sigNegMargin;
        double gradRejected = beta * sigNegMargin;
        return new Evaluation(loss, margin, chosenReward, rejectedReward, gradChosen, gradRejected);
    }

    private static double softplus(double x) {
        if (x > 20.0) {
            return x;
        }
        if (x < -20.0) {
            return Math.exp(x);
        }
        return Math.log1p(Math.exp(x));
    }

    private static double sigmoid(double x) {
        if (x >= 0.0) {
            double z = Math.exp(-x);
            return 1.0 / (1.0 + z);
        }
        double z = Math.exp(x);
        return z / (1.0 + z);
    }
}
