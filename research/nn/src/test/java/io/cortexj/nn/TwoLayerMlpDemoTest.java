package io.cortexj.nn;

import io.cortexj.autograd.Autograd;
import io.cortexj.autograd.Variable;
import io.cortexj.tensor.Shape;
import io.cortexj.tensor.StateDictCodec;
import io.cortexj.tensor.cpu.CpuBackend;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end Tensor/Autograd/Module demo (#216) + {@link StateDictCodec}
 * persistence round-trip (#215): trains a custom 2-layer MLP to classify 2D
 * points and verifies argmax accuracy and weight serialization parity.
 */
class TwoLayerMlpDemoTest {

    static final class TwoLayerMlp extends TensorModule {
        private final Autograd ag;
        private final Linear fc1;
        private final Linear fc2;

        TwoLayerMlp(Autograd ag, long seed) {
            this.ag = ag;
            this.fc1 = (Linear) register("fc1", new Linear(ag, 2, 8, Initialization.xavier(2, 8, seed)));
            this.fc2 = (Linear) register("fc2", new Linear(ag, 8, 2, Initialization.xavier(8, 2, seed + 1)));
        }

        @Override
        public Object forward(Object input) {
            Variable x = (Variable) input;
            Variable h = ag.tanh((Variable) fc1.forward(x));
            return fc2.forward(h);
        }
    }

    @Test
    void trainsTwoLayerMlpToHighArgmaxAccuracyAndRoundTripsStateDict(@TempDir Path tempDir) throws Exception {
        // 8 labeled 2D points (column-major batch: shape [2, 8]): class 0 in (-,-), class 1 in (+,+)
        double[] features = {
                -2.0, -1.5, -1.0, -2.5, 1.5, 2.0, 1.0, 2.5,
                -1.5, -2.0, -1.2, -1.8, 1.8, 1.2, 2.2, 1.5
        };
        int[] labels = {0, 0, 0, 0, 1, 1, 1, 1};
        // One-hot negative mask (-1/N at target class) so sum(logSoftmax * mask) = cross-entropy loss
        double[] targetMask = new double[2 * labels.length];
        for (int i = 0; i < labels.length; i++) {
            targetMask[labels[i] * labels.length + i] = -1.0 / labels.length;
        }

        Autograd ag = new Autograd(new CpuBackend());
        TwoLayerMlp mlp = new TwoLayerMlp(ag, 42L);
        Variable x = ag.constant(features, Shape.of(2, labels.length));
        Variable mask = ag.constant(targetMask, Shape.of(2, labels.length));

        double initialLoss = Double.NaN;
        double finalLoss = Double.NaN;
        double lr = 0.25;

        for (int epoch = 0; epoch < 80; epoch++) {
            ag.clearTape();
            for (Variable p : allParameters(mlp)) {
                p.zeroGrad();
            }
            Variable logits = (Variable) mlp.forward(x);
            // Transpose [2, N] -> [N, 2] so logSoftmax normalizes over classes (last dim)
            Variable logProbs = ag.logSoftmax(ag.transpose(logits));
            Variable loss = ag.sum(ag.mul(ag.transpose(logProbs), mask));
            double lossVal = loss.data().get(0);
            if (epoch == 0) {
                initialLoss = lossVal;
            }
            finalLoss = lossVal;
            ag.backward(loss);

            for (Variable p : allParameters(mlp)) {
                double[] w = p.data().toArray();
                double[] g = p.grad();
                for (int i = 0; i < w.length; i++) {
                    w[i] -= lr * g[i];
                }
                p.loadValues(w);
            }
        }

        assertTrue(finalLoss < initialLoss * 0.2,
                "Expected loss to drop substantially: initial=" + initialLoss + " final=" + finalLoss);

        int[] preds = predictArgmax(ag, mlp, x, labels.length);
        int correct = 0;
        for (int i = 0; i < labels.length; i++) {
            if (preds[i] == labels[i]) {
                correct++;
            }
        }
        assertEquals(labels.length, correct, "2-layer MLP must achieve 100% argmax accuracy");

        // Save state_dict and reload into a fresh MLP instance
        Path checkpoint = tempDir.resolve("mlp.cjtensor");
        StateDictCodec.saveArrays(mlp.stateDict(), checkpoint);
        Map<String, double[]> restoredState = StateDictCodec.loadArrays(checkpoint);

        Autograd ag2 = new Autograd(new CpuBackend());
        TwoLayerMlp restored = new TwoLayerMlp(ag2, 999L);
        restored.loadStateDict(restoredState);
        Variable x2 = ag2.constant(features, Shape.of(2, labels.length));
        int[] restoredPreds = predictArgmax(ag2, restored, x2, labels.length);
        assertArrayEquals(preds, restoredPreds, "Restored MLP must produce identical argmax predictions");
    }

    private static java.util.List<Variable> allParameters(Module m) {
        java.util.List<Variable> out = new java.util.ArrayList<>(m.parameters());
        for (Module sub : m.submodules()) {
            out.addAll(allParameters(sub));
        }
        return out;
    }

    private static int[] predictArgmax(Autograd ag, TwoLayerMlp mlp, Variable x, int batch) {
        double[] logits = ag.noGrad(() -> ((Variable) mlp.forward(x)).data().toArray());
        int[] out = new int[batch];
        for (int i = 0; i < batch; i++) {
            double c0 = logits[i];
            double c1 = logits[batch + i];
            out[i] = c1 > c0 ? 1 : 0;
        }
        return out;
    }
}
