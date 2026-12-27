package io.cortexj.autograd;

import io.cortexj.error.CortexJException;
import io.cortexj.tensor.DType;
import io.cortexj.tensor.Device;
import io.cortexj.tensor.Shape;
import io.cortexj.tensor.TensorBackend;
import io.cortexj.tensor.cpu.CpuBackend;
import io.cortexj.tensor.vector.VectorBackend;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AutogradMutationTest {
    private static final Shape SCALAR = Shape.of(1);

    @Test
    void scalarLeafAccumulatesAndFiresHooks() {
        var ag = new Autograd(new CpuBackend());
        var x = ag.variable(new double[]{2}, SCALAR);
        var events = new ArrayList<Double>();
        var hooks = new GradientHooks();
        var hook = hooks.onGradient(x, g -> events.add(g[0]));
        ag.backward(x);
        ag.backward(x);
        assertEquals(List.of(1.0, 2.0), events);
        assertEquals(2, x.grad()[0]);
        hooks.remove(hook);
        x.zeroGrad();
        var square = ag.mul(x, x);
        ag.backward(square);
        ag.backward(x);
        assertEquals(5, x.grad()[0]);
        ag.backward(square);
        assertEquals(9, x.grad()[0]);
        assertEquals(1, square.grad()[0]);
        assertEquals(2, events.size());
    }

    @Test
    void staleBranchFailsBeforeAnyGradientOrHookChanges() {
        for (TensorBackend backend : List.of(new CpuBackend(), new VectorBackend())) {
            var ag = new Autograd(backend);
            var x = ag.variable(new double[]{2}, SCALAR);
            var y = ag.variable(new double[]{3}, SCALAR);
            var square = ag.mul(x, x);
            var loss = ag.add(square, ag.mul(y, y));
            ag.backward(loss);
            var events = new ArrayList<Double>();
            new GradientHooks().onGradient(y, g -> events.add(g[0]));
            x.data().setAll(new double[]{5});
            stale(ag, loss);
            assertEquals(4, x.grad()[0]);
            assertEquals(6, y.grad()[0]);
            assertEquals(1, loss.grad()[0]);
            assertTrue(events.isEmpty());
            // A fresh, unrelated subgraph on the same tape is still usable.
            x.zeroGrad();
            ag.backward(ag.mul(x, x));
            assertEquals(10, x.grad()[0]);
        }
    }

    @Test
    void sharedStorageAndDetachedAliasesInvalidateSavedValues() {
        for (TensorBackend backend : List.of(new CpuBackend(), new VectorBackend())) {
            var ag = new Autograd(backend);
            var x = ag.variable(new double[]{2, 3}, Shape.of(2, 1));
            var loss = ag.sum(ag.mul(x, x));
            try (var slice = backend.slice(x.data(), 1, 2);
                 var view = backend.reshape(slice, SCALAR)) {
                Variable.parameter(view).detach().loadValues(new double[]{7});
            }
            stale(ag, loss);
            assertArrayEquals(new double[2], x.grad());
            var viewLoss = ag.sum(ag.relu(ag.reshape(x, Shape.of(2))));
            x.detach().loadValues(new double[]{1, 4});
            stale(ag, viewLoss);
        }
    }

    @Test
    void constantsOutputsAndCheckpointInputsAreGuarded() {
        var ag = new Autograd(new CpuBackend());
        var x = ag.variable(new double[]{2}, SCALAR);
        var factor = ag.constant(new double[]{3}, SCALAR);
        var product = ag.mul(x, factor);
        factor.loadValues(new double[]{5});
        stale(ag, product);
        var activation = ag.sigmoid(x);
        var loss = ag.sum(activation);
        activation.loadValues(new double[]{0});
        stale(ag, loss);
        var explicit = AutogradPolicies.checkpoint(ag, List.of(x), () -> ag.mul(x, x));
        var implicit = AutogradPolicies.checkpoint(ag, () -> ag.mul(x, x));
        x.loadValues(new double[]{8});
        stale(ag, explicit);
        stale(ag, implicit);
        assertEquals(0, x.grad()[0]);
    }

    @Test
    void restoredValuesAndWritesThroughTransferStillInvalidateTheOriginalPass() {
        var ag = new Autograd(new CpuBackend());
        var x = ag.variable(new double[]{2}, SCALAR);
        var square = ag.mul(x, x);
        try (var alias = x.data().to(Device.AUTO)) {
            alias.setAll(new double[]{5});
            alias.setAll(new double[]{2});
        }
        stale(ag, square);
        var fresh = ag.mul(x, x);
        x.loadValues(new double[]{2});
        ag.backward(fresh);
        assertEquals(4, x.grad()[0]);
    }

    @Test
    void externallyOwnedArraysUseSnapshotValidation() {
        var ag = new Autograd(new CpuBackend());
        double[] raw = {2};
        try (var tensor = new CpuBackend.CpuTensor(SCALAR, DType.F32, raw, null)) {
            var x = Variable.parameter(tensor);
            var square = ag.mul(x, x);
            ag.backward(square);
            raw[0] = 5;
            stale(ag, square);
            assertEquals(4, x.grad()[0]);
        }
    }

    @Test
    void implicitCheckpointTracksExternalInputsWithoutRetainingItsInternalGraph() {
        var ag = new Autograd(new CpuBackend());
        var x = ag.variable(new double[]{2}, SCALAR);
        var h = ag.mul(x, x);
        var loss = AutogradPolicies.checkpoint(ag, () -> ag.sum(ag.mul(h, h)));
        assertEquals(2, ag.tapeSize());
        assertEquals(List.of(h), ag.tapeNodes().get(1).inputs());
        ag.backward(loss);
        assertEquals(32, x.grad()[0]);
        assertEquals(2, ag.tapeSize());
    }

    private static void stale(Autograd ag, Variable loss) {
        var error = assertThrows(CortexJException.class, () -> ag.backward(loss));
        assertEquals("CORTEXJ-TENSOR-0006", error.code());
    }
}
