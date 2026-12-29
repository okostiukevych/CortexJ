package io.cortexj.nn;

import io.cortexj.autograd.Autograd;
import io.cortexj.autograd.Variable;
import io.cortexj.tensor.DType;
import io.cortexj.tensor.Device;
import io.cortexj.tensor.Shape;
import io.cortexj.tensor.cpu.CpuBackend;
import io.cortexj.tensor.vector.VectorBackend;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class StateAndShapeTest {
    private static final class Parent extends TensorModule {
        Parent(Module child) {
            register("child", child);
        }

        public Object forward(Object x) {
            return submodules().getFirst().forward(x);
        }
    }

    private static final class Parameters extends TensorModule {
        Parameters(Variable first) {
            register("first", first);
        }

        @Override
        public Object forward(Object input) {
            return input;
        }
    }

    @Test
    void sharedTensorCannotOverwriteDistinctParameters() {
        for (var backend : java.util.List.of(new CpuBackend(), new VectorBackend())) {
            var ag = new Autograd(backend);
            var v = ag.variable(new double[]{1}, Shape.of(1));
            var module = new Parameters(v);
            module.register("second", Variable.parameter(v.data()));
            var loss = ag.sum(v);
            long revision = v.data().mutationVersion();
            assertThrows(IllegalArgumentException.class, () -> module.loadStateDict(
                    Map.of("first", new double[]{7}, "second", new double[]{9})));
            assertThrows(IllegalArgumentException.class, module::stateDict);
            assertEquals(revision, v.data().mutationVersion());
            assertArrayEquals(new double[]{1}, v.data().toArray());
            ag.backward(loss);
            assertArrayEquals(new double[]{1}, v.grad());
        }
    }

    @Test
    void nestedAliasesFailBeforeAnyWrite() {
        for (var backend : java.util.List.of(new CpuBackend(), new VectorBackend())) {
            var ag = new Autograd(backend);
            var first = ag.variable(new double[]{1, 2}, Shape.of(2, 1));
            var state = Map.of("first", new double[]{7, 8}, "child.first", new double[]{9, 10});
            try (var transfer = first.data().to(Device.CPU);
                 var reshape = backend.reshape(first.data(), Shape.of(2));
                 var slice = backend.slice(first.data(), 0, 2)) {
                for (var alias : java.util.List.of(first.data(), transfer, reshape, slice)) {
                    var root = new Parameters(first);
                    root.register("child", new Parameters(Variable.parameter(alias)));
                    assertThrows(IllegalArgumentException.class, () -> root.loadStateDict(state));
                    assertThrows(IllegalArgumentException.class, root::stateDict);
                    assertArrayEquals(new double[]{1, 2}, first.data().toArray());
                }
            }
            // Equal values in independent storage are valid.
            var root = new Parameters(first);
            var second = ag.variable(new double[]{1, 2}, Shape.of(2, 1));
            root.register("child", new Parameters(second));
            root.loadStateDict(state);
            assertArrayEquals(new double[]{7, 8}, first.data().toArray());
            assertArrayEquals(new double[]{9, 10}, second.data().toArray());
        }
    }

    @Test
    void untrackedArraysCannotHideSharedStorage() {
        double[] storage = {1};
        try (var first = new CpuBackend.CpuTensor(Shape.of(1), DType.F32, storage, null);
             var second = new CpuBackend.CpuTensor(Shape.of(1), DType.F32, storage, null)) {
            var module = new Parameters(Variable.parameter(first));
            // A single slot has no other path to overwrite.
            module.loadStateDict(Map.of("first", new double[]{3}));
            assertArrayEquals(new double[]{3}, module.stateDict().get("first"));
            module.register("second", Variable.parameter(second));
            assertThrows(IllegalArgumentException.class, () -> module.loadStateDict(
                    Map.of("first", new double[]{7}, "second", new double[]{9})));
            assertArrayEquals(new double[]{3}, storage);
        }
    }

    @Test
    void failedRestorePreservesTreeAndGradients() {
        var ag = new Autograd(new CpuBackend());
        var layer = new Linear(ag, 2, 1, Initialization.constant(1));
        var tree = new Parent(layer);
        var x = ag.constant(new double[]{1, 2}, Shape.of(2, 1));
        ag.backward(ag.sum((Variable) tree.forward(x)));
        var gradient = layer.weight().grad().clone();
        var weights = new double[]{8, 9};
        for (var invalid : java.util.List.of(
                Map.of("child.weight", weights),
                Map.of("child.weight", weights, "child.bias", weights),
                Map.of("child.weight", weights, "child.bias", new double[]{1}, "extra", weights))) {
            assertThrows(IllegalArgumentException.class, () -> tree.loadStateDict(invalid));
            assertArrayEquals(new double[]{3}, ((Variable) tree.forward(x)).data().toArray());
            assertArrayEquals(gradient, layer.weight().grad());
        }
        ag.clearTape();
        var pending = ag.sum((Variable) tree.forward(x));
        assertThrows(IllegalArgumentException.class, () -> tree.loadStateDict(Map.of("child.weight", weights)));
        assertDoesNotThrow(() -> ag.backward(pending));
        tree.loadStateDict(Map.of("child.weight", weights, "child.bias", new double[]{1}));
        assertArrayEquals(new double[]{27}, ((Variable) tree.forward(x)).data().toArray());
        assertThrows(IllegalArgumentException.class, () -> Initialization.parameter(
                ag, "weight", layer, Shape.of(1, 2), Initialization.constant(7)));
        assertEquals(2, layer.parameters().size());
        assertArrayEquals(weights, tree.stateDict().get("child.weight"));
        assertThrows(IllegalArgumentException.class, () -> tree.register("child", layer));
        assertThrows(IllegalArgumentException.class, () -> tree.register("child.weight", layer.bias()));
        assertThrows(IllegalArgumentException.class, () -> tree.register("cycle", tree));
        assertThrows(IllegalArgumentException.class, () -> tree.register("alias", layer));
        assertThrows(IllegalArgumentException.class, () -> tree.register(null, layer));
        var foreign = (Module) java.lang.reflect.Proxy.newProxyInstance(Module.class.getClassLoader(),
                new Class<?>[]{Module.class}, (proxy, method, args) -> {
                    throw new AssertionError("unsupported child must be rejected before access");
                });
        assertThrows(IllegalArgumentException.class, () -> tree.register("foreign", foreign));
        assertEquals(1, tree.submodules().size());
    }

    @Test
    void bothLayoutsValidateBeforeSlicing() {
        for (var backend : java.util.List.of(new CpuBackend(), new VectorBackend())) {
            for (var split : ShardedLinear.Split.values()) {
                var ag = new Autograd(backend);
                var layer = new ShardedLinear(ag, 4, 2, 2, split, Initialization.constant(1));
                for (var shape : java.util.List.of(Shape.of(3, 1), Shape.of(5, 1), Shape.of(4), Shape.of(4, 1, 1))) {
                    var bad = ag.constant(new double[(int) shape.size()], shape);
                    assertThrows(IllegalArgumentException.class, () -> layer.forward(bad));
                    assertThrows(IllegalArgumentException.class, () -> layer.shardedForward(bad, 0));
                }
                var x = ag.variable(new double[]{1, 2, 3, 4, 5, 6, 7, 8}, Shape.of(4, 2));
                var y = (Variable) layer.forward(x);
                assertArrayEquals(new double[]{16, 20, 16, 20}, y.data().toArray());
                ag.backward(ag.sum(ag.add(y, (Variable) layer.forward(x))));
                assertArrayEquals(new double[]{4, 4, 4, 4, 4, 4, 4, 4}, x.grad());
            }
        }
    }

    @Test
    void invalidNumbersCannotPoisonState() {
        var moments = new ShardedMoments(2, 2, 0.5, 0.5);
        for (double bad : new double[]{Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY}) {
            assertThrows(IllegalArgumentException.class, () -> new ShardedMoments(1, 1, bad, 0.5));
            assertThrows(IllegalArgumentException.class, () -> new ShardedMoments(1, 1, 0.5, bad));
            assertThrows(IllegalArgumentException.class, () -> Initialization.uniform(bad, 42));
            assertThrows(IllegalArgumentException.class, () -> Initialization.constant(bad));
            assertThrows(IllegalArgumentException.class, () -> moments.accumulate(new double[]{1, bad}));
            assertArrayEquals(new double[2], moments.gather()[0]);
        }
        assertTrue(Double.isFinite(Initialization.xavier(Long.MAX_VALUE, Long.MAX_VALUE, 42).valueAt(0)));
    }
}
