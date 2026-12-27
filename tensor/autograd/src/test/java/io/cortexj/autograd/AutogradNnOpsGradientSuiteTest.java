package io.cortexj.autograd;

import io.cortexj.tensor.Shape;
import io.cortexj.tensor.TensorBackend;
import io.cortexj.tensor.vector.VectorBackend;
import io.cortexj.tensor.cpu.CpuBackend;
import org.junit.jupiter.api.Test;

import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Full autograd gradient verification suite for all nn ops using central
 * finite differences (DoD §156.7, #213).
 *
 * <p><b>Tolerance policy (F32):</b> central difference step {@code h = 1e-3},
 * absolute tolerance {@code 1e-3}, relative tolerance {@code 1e-2}.</p>
 */
class AutogradNnOpsGradientSuiteTest {

    private static final double EPS = 1e-3;
    private static final double ABS_TOL = 1e-3;
    private static final double REL_TOL = 1e-2;
    private static final double[] WEIGHTS_6 = {0.7, -0.4, 1.1, -0.9, 0.3, 0.5};

    @Test
    void sigmoidTanhGeluReluGradientsMatchFiniteDifference() {
        double[] input = {-1.2, -0.35, 0.45, 1.1, -0.8, 0.9};
        Shape shape = Shape.of(2, 3);
        verifyGrad("sigmoid", input, shape, (ag, x) -> weightedLoss(ag, ag.sigmoid(x), shape));
        verifyGrad("tanh", input, shape, (ag, x) -> weightedLoss(ag, ag.tanh(x), shape));
        verifyGrad("gelu", input, shape, (ag, x) -> weightedLoss(ag, ag.gelu(x), shape));
        verifyGrad("relu", input, shape, (ag, x) -> weightedLoss(ag, ag.relu(x), shape));
    }

    @Test
    void softmaxLogSoftmaxAndLayerNormGradientsMatchFiniteDifference() {
        double[] input = {0.5, -0.2, 1.3, -1.0, 0.4, 0.8};
        Shape shape = Shape.of(2, 3);
        verifyGrad("softmax", input, shape, (ag, x) -> weightedLoss(ag, ag.softmax(x), shape));
        verifyGrad("logSoftmax", input, shape, (ag, x) -> weightedLoss(ag, ag.logSoftmax(x), shape));
        verifyGrad("layerNorm", input, shape, (ag, x) -> weightedLoss(ag, ag.layerNorm(x, 1e-5), shape));
    }

    @Test
    void matmulTransposeReshapeAndBroadcastGradientsMatchFiniteDifference() {
        double[] input = {0.4, -0.6, 0.8, 0.2, -0.5, 1.0};
        Shape shape = Shape.of(2, 3);
        verifyGrad("reshape", input, shape, (ag, x) -> {
            Variable r = ag.reshape(x, Shape.of(3, 2));
            return weightedLoss(ag, r, Shape.of(3, 2));
        });
        verifyGrad("transpose", input, shape, (ag, x) -> {
            Variable t = ag.transpose(x);
            return weightedLoss(ag, t, Shape.of(3, 2));
        });
        verifyGrad("matmul", input, shape, (ag, x) -> {
            Variable b = ag.constant(new double[]{0.3, -0.7, 0.5, 0.9, -0.2, 0.4}, Shape.of(3, 2));
            return ag.mean(ag.matmul(x, b));
        });
        verifyGrad("broadcastAddMul", new double[]{0.5, -0.4, 0.9}, Shape.of(3), (ag, bias) -> {
            Variable base = ag.constant(input, shape);
            return ag.sum(ag.mul(ag.add(base, bias), bias));
        });
    }

    private static Variable weightedLoss(Autograd ag, Variable y, Shape shape) {
        Variable w = ag.constant(WEIGHTS_6, shape);
        return ag.sum(ag.mul(y, w));
    }

    @FunctionalInterface
    private interface LossFn {
        Variable apply(Autograd ag, Variable x);
    }

    private static void verifyGrad(String opName, double[] values, Shape shape, LossFn fn) {
        for (TensorBackend backend : new TensorBackend[]{new CpuBackend(), new VectorBackend()}) {
            check(backend, backend.id() + "/" + opName, values, shape, fn);
        }
    }

    private static void check(TensorBackend backend, String opName, double[] values, Shape shape, LossFn fn) {
        Autograd ag = new Autograd(backend);
        Variable x = ag.variable(values.clone(), shape);
        Variable loss = fn.apply(ag, x);
        ag.backward(loss);
        double[] analytic = x.grad();
        assertNotNull(analytic, opName + " produced null gradient");

        Function<double[], Double> eval = candidate -> {
            Autograd evalAg = new Autograd(backend);
            return evalAg.noGrad(() -> {
                Variable vx = evalAg.constant(candidate, shape);
                return fn.apply(evalAg, vx).data().get(0);
            });
        };

        for (int i = 0; i < values.length; i++) {
            double[] plus = values.clone();
            double[] minus = values.clone();
            plus[i] += EPS;
            minus[i] -= EPS;
            double numeric = (eval.apply(plus) - eval.apply(minus)) / (2.0 * EPS);
            double tol = ABS_TOL + REL_TOL * Math.abs(numeric);
            assertEquals(numeric, analytic[i], tol,
                    opName + " gradient mismatch at index " + i + ": analytic=" + analytic[i] + " numeric=" + numeric);
        }
    }
}
