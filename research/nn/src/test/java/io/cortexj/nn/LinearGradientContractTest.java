package io.cortexj.nn;

import io.cortexj.autograd.Autograd;
import io.cortexj.autograd.Variable;
import io.cortexj.tensor.Shape;
import io.cortexj.tensor.TensorBackend;
import io.cortexj.tensor.cpu.CpuBackend;
import io.cortexj.tensor.vector.VectorBackend;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class LinearGradientContractTest {
    @Test
    void scheduledLinearAndBothShardLayoutsMatchNumpy() throws Exception {
        double[][] data;
        try (var reader = new BufferedReader(new InputStreamReader(
                getClass().getResourceAsStream("/linear-v1.tsv"), StandardCharsets.US_ASCII))) {
            data = reader.lines().map(line -> Arrays.stream(line.split(","))
                    .mapToDouble(Double::parseDouble).toArray()).toArray(double[][]::new);
        }
        for (TensorBackend backend : new TensorBackend[]{new CpuBackend(), new VectorBackend()}) {
            Autograd ag = new Autograd(backend);
            Linear dense = new Linear(ag, 2, 2, Initialization.zeros());
            check(ag, dense, dense.weight(), dense.bias(), data);
            for (ShardedLinear.Split split : ShardedLinear.Split.values()) {
                ShardedLinear layer = new ShardedLinear(ag, 2, 2, 2, split, Initialization.zeros());
                check(ag, layer, layer.weight(), layer.bias(), data);
            }
        }
    }

    private static void check(Autograd ag, Module layer, Variable weight, Variable bias, double[][] data) {
        ag.clearTape();
        weight.loadValues(data[0]);
        bias.loadValues(data[2]);
        Variable[] inputs = new Variable[2];
        Variable[] outputs = new Variable[2];
        Variable[] losses = new Variable[2];
        Shape column = Shape.of(2, 1);
        for (var step : PipelineSchedule.schedule(2, 2)) {
            int i = step.microBatch();
            if (step.direction() == PipelineSchedule.Step.Direction.FORWARD) {
                if (step.stage() == 0) {
                    inputs[i] = ag.variable(column(data[1], i), column);
                    outputs[i] = (Variable) layer.forward(inputs[i]);
                    assertArrayEquals(column(data[4], i), outputs[i].data().toArray());
                } else {
                    losses[i] = ag.sum(ag.mul(outputs[i], ag.constant(column(data[3], i), column)));
                }
            } else if (step.stage() == 1) {
                // Backward traverses both stages of this micro-batch on the shared tape.
                ag.backward(losses[i]);
            } else {
                assertArrayEquals(column(data[6], i), inputs[i].grad());
            }
        }
        assertArrayEquals(data[5], weight.grad());
        assertArrayEquals(data[7], bias.grad());
        weight.zeroGrad();
        assertArrayEquals(new double[4], weight.grad());
    }

    private static double[] column(double[] matrix, int i) {
        return new double[]{matrix[i], matrix[2 + i]};
    }
}
