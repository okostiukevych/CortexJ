package io.cortexj.tensor.tck;

import io.cortexj.error.CortexJException;
import io.cortexj.tensor.DType;
import io.cortexj.tensor.Device;
import io.cortexj.tensor.Shape;
import io.cortexj.tensor.StateDictCodec;
import io.cortexj.tensor.Tensor;
import io.cortexj.tensor.TensorBackend;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reusable Technology Compatibility Kit (TCK) for {@link TensorBackend}
 * implementations (#208, #209, #210, #211, #214, #215).
 *
 * <p>Covers 41 NumPy cases, explicit ADR-024 ownership and
 * lifecycle contracts, device transfer typed failures, and {@link StateDictCodec}
 * round-trip persistence.</p>
 */
public abstract class TensorBackendContract extends TensorProperties {

    @Override
    protected abstract TensorBackend backend();

    @Test
    void zeros() {
        try (Tensor t = backend().zeros(Shape.of(2, 3), DType.F32, Device.CPU)) {
            assertEquals(Shape.of(2, 3), t.shape());
            assertArrayEquals(new double[]{0, 0, 0, 0, 0, 0}, t.toArray());
        }
    }

    @Test
    void fill() {
        try (Tensor t = backend().fill(Shape.of(2, 2), -3.25, DType.F32, Device.CPU)) {
            assertArrayEquals(new double[]{-3.25, -3.25, -3.25, -3.25}, t.toArray());
        }
    }

    @Test
    void randomDeterminism() {
        try (Tensor a = backend().random(Shape.of(3, 4), DType.F32, Device.CPU, 1337L);
             Tensor b = backend().random(Shape.of(3, 4), DType.F32, Device.CPU, 1337L);
             Tensor c = backend().random(Shape.of(3, 4), DType.F32, Device.CPU, 1338L)) {
            assertArrayEquals(a.toArray(), b.toArray());
            boolean differs = false;
            double[] av = a.toArray();
            double[] cv = c.toArray();
            for (int i = 0; i < av.length; i++) {
                if (Math.abs(av[i] - cv[i]) > 1e-6) {
                    differs = true;
                    break;
                }
            }
            assertTrue(differs, "different seeds must produce distinct random tensors");
        }
    }

    @Test
    void createAndIndexing() {
        try (Tensor t = backend().create(new double[]{1, 2, 3, 4, 5, 6}, Shape.of(2, 3), DType.F32, Device.CPU)) {
            assertEquals(1.0, t.get(0, 0));
            assertEquals(4.0, t.get(1, 0));
            assertEquals(6.0, t.get(1, 2));
            assertThrows(IllegalArgumentException.class,
                    () -> backend().create(new double[]{1, 2}, Shape.of(2, 3), DType.F32, Device.CPU));
        }
    }

    @Test
    void sameDeviceTransfersHaveIndependentLifetimes() {
        var engine = backend();
        try (var x = engine.create(new double[]{1, 2}, Shape.of(2, 1), DType.F32, Device.CPU);
             var slice = engine.slice(x, 1, 2)) {
            for (Device target : new Device[]{Device.CPU, Device.AUTO}) {
                try (var alias = slice.to(target)) {
                    assertTrue(alias.isView());
                    alias.setAll(new double[]{7});
                    assertEquals(7, x.get(1, 0));
                    double[] values = alias.toArray();
                    values[0] = 9;
                    assertEquals(7, alias.get(0, 0));
                }
                assertEquals(7, slice.get(0, 0));
            }
            try (var survivor = slice.to(Device.CPU)) {
                slice.close();
                x.close();
                assertEquals(7, survivor.get(0, 0));
            }
        }
    }

    @Test
    void sliceViewOwnershipContract() {
        try (Tensor parent = backend().create(new double[]{1, 2, 3, 4, 5, 6}, Shape.of(3, 2), DType.F32, Device.CPU)) {
            Tensor view = backend().slice(parent, 1, 3);
            assertTrue(view.isView());
            assertArrayEquals(new double[]{3, 4, 5, 6}, view.toArray());
            // Closing view must NEVER invalidate parent storage (ADR-024)
            view.close();
            view.close();
            assertArrayEquals(new double[]{1, 2, 3, 4, 5, 6}, parent.toArray());
        }
    }

    @Test
    void memoryLifecycleAndLeakContract() throws InterruptedException {
        Tensor t = backend().create(new double[]{1, 2, 3, 4}, Shape.of(2, 2), DType.F32, Device.CPU);
        assertFalse(t.isView());
        t.close();
        t.close(); // idempotent
        assertThrows(CortexJException.class, () -> t.get(0, 0));
        assertThrows(CortexJException.class, t::toArray);
        assertThrows(CortexJException.class, () -> t.setAll(new double[]{0, 0, 0, 0}));

        // Unsupported device transfer fails typed (never silent degradation)
        if (!backend().supports(DType.F32, Device.GPU)) {
            try (Tensor cpu = backend().zeros(Shape.of(2), DType.F32, Device.CPU)) {
                assertEquals("CORTEXJ-TENSOR-0003",
                        assertThrows(CortexJException.class, () -> cpu.to(Device.GPU)).code());
            }
        }
        if (!backend().supports(DType.F64, Device.CPU)) {
            assertThrows(IllegalArgumentException.class,
                    () -> backend().zeros(Shape.of(2), DType.F64, Device.CPU));
        }

        // WeakReference GC probe over closed tensors
        WeakReference<Tensor> ref = closedHandle();
        for (int i = 0; i < 50 && !ref.refersTo(null); i++) {
            java.lang.management.ManagementFactory.getMemoryMXBean().gc();
            Thread.sleep(20);
        }
        assertTrue(ref.refersTo(null), "backend retained a closed tensor");
    }

    private WeakReference<Tensor> closedHandle() {
        try (Tensor t = backend().zeros(Shape.of(8), DType.F32, Device.CPU)) {
            return new WeakReference<>(t);
        }
    }

    @Test
    void nestedViewsShareStorageAndCloseIndependently() {
        try (Tensor parent = backend().zeros(Shape.of(4, 2), DType.F32, Device.CPU);
             Tensor slice = backend().slice(parent, 1, 4);
             Tensor nested = backend().slice(slice, 1, 3);
             Tensor view = backend().reshape(nested, Shape.of(4))) {
            assertTrue(view.isView());
            view.setAll(new double[]{1, 2, 3, 4});
            assertArrayEquals(new double[]{0, 0, 0, 0, 1, 2, 3, 4}, parent.toArray());
            parent.close();
            slice.close();
            nested.close();
            assertEquals(4, view.get(3));
            assertEquals("CORTEXJ-TENSOR-0004",
                    assertThrows(CortexJException.class, () -> backend().sum(nested)).code());
        }
    }

    @Test
    void invalidShapesAndNormalization() {
        assertThrows(IllegalArgumentException.class, () -> Shape.of());
        assertThrows(IllegalArgumentException.class, () -> Shape.of(2, 0));
        assertThrows(IllegalArgumentException.class, () -> Shape.of(-1));
        assertThrows(ArithmeticException.class, () -> assertTrue(Shape.of(Long.MAX_VALUE, 2).size() > 0));
        try (Tensor a = backend().zeros(Shape.of(2, 3), DType.F32, Device.CPU)) {
            try (Tensor b = backend().zeros(Shape.of(4), DType.F32, Device.CPU)) {
                IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                        () -> backend().add(a, b));
                assertFalse(failure.getMessage().isBlank());
            }
            assertThrows(IllegalArgumentException.class, () -> backend().matmul(a, a));
            assertThrows(IllegalArgumentException.class, () -> backend().batchMatmul(a, a));
            assertThrows(IllegalArgumentException.class, () -> backend().reshape(a, Shape.of(5)));
            assertThrows(IllegalArgumentException.class, () -> backend().slice(a, 1, 1));
            assertThrows(IllegalArgumentException.class, () -> backend().gather(a, new long[0]));
            for (double epsilon : new double[]{0, -1, Double.NaN, Double.POSITIVE_INFINITY}) {
                assertThrows(IllegalArgumentException.class, () -> backend().layerNorm(a, epsilon));
            }
        }
    }

    @Test
    void numpyFixtures() throws Exception {
        GoldenFixtures.verify(backend());
    }

    @Test
    void stateDictRoundTrip(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("weights.cjtensor");
        Map<String, Tensor> original = new LinkedHashMap<>();
        try (Tensor w = backend().create(new double[]{0.5, -1.5, 2.25, 0.0}, Shape.of(2, 2), DType.F32, Device.CPU);
             Tensor b = backend().create(new double[]{0.1, -0.2}, Shape.of(2), DType.F32, Device.CPU)) {
            original.put("fc.weight", w);
            original.put("fc.bias", b);
            StateDictCodec.save(original, file);

            Map<String, Tensor> loaded = StateDictCodec.load(file, backend());
            try {
                assertEquals(2, loaded.size());
                assertEquals(Shape.of(2, 2), loaded.get("fc.weight").shape());
                assertArrayEquals(w.toArray(), loaded.get("fc.weight").toArray());
                assertArrayEquals(b.toArray(), loaded.get("fc.bias").toArray());
            } finally {
                loaded.values().forEach(Tensor::close);
            }
        }
    }
}
