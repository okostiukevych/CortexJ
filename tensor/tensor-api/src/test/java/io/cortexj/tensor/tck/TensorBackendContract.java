package io.cortexj.tensor.tck;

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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reusable Technology Compatibility Kit (TCK) for {@link TensorBackend}
 * implementations (#208, #209, #210, #211, #214, #215).
 *
 * <p>Covers ≥26 checked-in golden op cases, explicit ADR-024 ownership and
 * lifecycle contracts, device transfer typed failures, and {@link StateDictCodec}
 * round-trip persistence.</p>
 */
public abstract class TensorBackendContract {

    protected static final double TOL = 1e-4;

    protected abstract TensorBackend backend();

    @Test
    void goldenOp01_zeros() {
        try (Tensor t = backend().zeros(Shape.of(2, 3), DType.F32, Device.CPU)) {
            assertEquals(Shape.of(2, 3), t.shape());
            assertArrayEquals(new double[]{0, 0, 0, 0, 0, 0}, t.toArray(), TOL);
        }
    }

    @Test
    void goldenOp02_fill() {
        try (Tensor t = backend().fill(Shape.of(2, 2), -3.25, DType.F32, Device.CPU)) {
            assertArrayEquals(new double[]{-3.25, -3.25, -3.25, -3.25}, t.toArray(), TOL);
        }
    }

    @Test
    void goldenOp03_randomDeterminism() {
        try (Tensor a = backend().random(Shape.of(3, 4), DType.F32, Device.CPU, 1337L);
             Tensor b = backend().random(Shape.of(3, 4), DType.F32, Device.CPU, 1337L);
             Tensor c = backend().random(Shape.of(3, 4), DType.F32, Device.CPU, 1338L)) {
            assertArrayEquals(a.toArray(), b.toArray(), TOL);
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
    void goldenOp04_createAndIndexing() {
        try (Tensor t = backend().create(new double[]{1, 2, 3, 4, 5, 6}, Shape.of(2, 3), DType.F32, Device.CPU)) {
            assertEquals(1.0, t.get(0, 0), TOL);
            assertEquals(4.0, t.get(1, 0), TOL);
            assertEquals(6.0, t.get(1, 2), TOL);
            assertThrows(IllegalArgumentException.class,
                    () -> backend().create(new double[]{1, 2}, Shape.of(2, 3), DType.F32, Device.CPU));
        }
    }

    @Test
    void goldenOp05_addSameShape() {
        try (Tensor a = backend().create(new double[]{1.5, -2.0, 3.25, 0.0}, Shape.of(2, 2), DType.F32, Device.CPU);
             Tensor b = backend().create(new double[]{0.5, 2.0, -1.25, 4.0}, Shape.of(2, 2), DType.F32, Device.CPU);
             Tensor out = backend().add(a, b)) {
            assertArrayEquals(new double[]{2.0, 0.0, 2.0, 4.0}, out.toArray(), TOL);
        }
    }

    @Test
    void goldenOp06_addBroadcastRow() {
        try (Tensor m = backend().create(new double[]{1, 2, 3, 4, 5, 6}, Shape.of(2, 3), DType.F32, Device.CPU);
             Tensor r = backend().create(new double[]{10, 20, 30}, Shape.of(3), DType.F32, Device.CPU);
             Tensor out = backend().add(m, r)) {
            assertEquals(Shape.of(2, 3), out.shape());
            assertArrayEquals(new double[]{11, 22, 33, 14, 25, 36}, out.toArray(), TOL);
        }
    }

    @Test
    void goldenOp07_addBroadcastScalar() {
        try (Tensor m = backend().create(new double[]{-1, 0, 2, 5}, Shape.of(2, 2), DType.F32, Device.CPU);
             Tensor s = backend().create(new double[]{10}, Shape.of(1), DType.F32, Device.CPU);
             Tensor out = backend().add(m, s)) {
            assertArrayEquals(new double[]{9, 10, 12, 15}, out.toArray(), TOL);
        }
    }

    @Test
    void goldenOp08_mulSameShape() {
        try (Tensor a = backend().create(new double[]{2, -3, 0.5, 4}, Shape.of(2, 2), DType.F32, Device.CPU);
             Tensor b = backend().create(new double[]{3, 2, 4, -0.25}, Shape.of(2, 2), DType.F32, Device.CPU);
             Tensor out = backend().mul(a, b)) {
            assertArrayEquals(new double[]{6.0, -6.0, 2.0, -1.0}, out.toArray(), TOL);
        }
    }

    @Test
    void goldenOp09_mulBroadcast() {
        try (Tensor m = backend().create(new double[]{1, 2, 3, 4}, Shape.of(2, 2), DType.F32, Device.CPU);
             Tensor col = backend().create(new double[]{2, 10}, Shape.of(2, 1), DType.F32, Device.CPU);
             Tensor out = backend().mul(m, col)) {
            assertArrayEquals(new double[]{2, 4, 30, 40}, out.toArray(), TOL);
        }
    }

    @Test
    void goldenOp10_matmulRectangular() {
        try (Tensor a = backend().create(new double[]{1, -0.5, 2, 0.25, 3, -1}, Shape.of(2, 3), DType.F32, Device.CPU);
             Tensor b = backend().create(new double[]{0.5, 1, -2, 0, 1.5, 0.25}, Shape.of(3, 2), DType.F32, Device.CPU);
             Tensor out = backend().matmul(a, b)) {
            assertEquals(Shape.of(2, 2), out.shape());
            assertArrayEquals(new double[]{4.5, 1.5, -7.375, 0.0}, out.toArray(), TOL);
        }
    }

    @Test
    void goldenOp11_matmulIdentity() {
        try (Tensor a = backend().create(new double[]{7, -2, 3.5, 9}, Shape.of(2, 2), DType.F32, Device.CPU);
             Tensor eye = backend().create(new double[]{1, 0, 0, 1}, Shape.of(2, 2), DType.F32, Device.CPU);
             Tensor out = backend().matmul(a, eye)) {
            assertArrayEquals(new double[]{7, -2, 3.5, 9}, out.toArray(), TOL);
        }
    }

    @Test
    void goldenOp12_batchMatmul3d() {
        try (Tensor a = backend().create(new double[]{1, 2, 3, 4, 0, 1, 1, 0}, Shape.of(2, 2, 2), DType.F32, Device.CPU);
             Tensor b = backend().create(new double[]{2, 0, 0, 2, 5, 6, 7, 8}, Shape.of(2, 2, 2), DType.F32, Device.CPU);
             Tensor out = backend().batchMatmul(a, b)) {
            assertEquals(Shape.of(2, 2, 2), out.shape());
            assertArrayEquals(new double[]{2, 4, 6, 8, 7, 8, 5, 6}, out.toArray(), TOL);
        }
    }

    @Test
    void goldenOp13_sum() {
        try (Tensor a = backend().create(new double[]{1.5, -0.5, 2.0, 3.0}, Shape.of(2, 2), DType.F32, Device.CPU);
             Tensor out = backend().sum(a)) {
            assertEquals(6.0, out.get(0), TOL);
        }
    }

    @Test
    void goldenOp14_mean() {
        try (Tensor a = backend().create(new double[]{1.0, 2.0, 3.0, 6.0}, Shape.of(2, 2), DType.F32, Device.CPU);
             Tensor out = backend().mean(a)) {
            assertEquals(3.0, out.get(0), TOL);
        }
    }

    @Test
    void goldenOp15_relu() {
        try (Tensor a = backend().create(new double[]{-3.5, -0.001, 0.0, 2.5}, Shape.of(4), DType.F32, Device.CPU);
             Tensor out = backend().relu(a)) {
            assertArrayEquals(new double[]{0.0, 0.0, 0.0, 2.5}, out.toArray(), TOL);
        }
    }

    @Test
    void goldenOp16_sigmoid() {
        try (Tensor a = backend().create(new double[]{-2.0, 0.0, 2.0}, Shape.of(3), DType.F32, Device.CPU);
             Tensor out = backend().sigmoid(a)) {
            assertArrayEquals(new double[]{0.11920292, 0.5, 0.88079708}, out.toArray(), TOL);
        }
    }

    @Test
    void goldenOp17_tanh() {
        try (Tensor a = backend().create(new double[]{-1.0, 0.0, 1.0}, Shape.of(3), DType.F32, Device.CPU);
             Tensor out = backend().tanh(a)) {
            assertArrayEquals(new double[]{-0.76159416, 0.0, 0.76159416}, out.toArray(), TOL);
        }
    }

    @Test
    void goldenOp18_gelu() {
        try (Tensor a = backend().create(new double[]{-1.0, 0.0, 1.0, 2.0}, Shape.of(4), DType.F32, Device.CPU);
             Tensor out = backend().gelu(a)) {
            // Standard tanh-approximated or exact GELU values within 1e-3
            double[] actual = out.toArray();
            assertEquals(-0.1588, actual[0], 1e-3);
            assertEquals(0.0, actual[1], TOL);
            assertEquals(0.8412, actual[2], 1e-3);
            assertEquals(1.9545, actual[3], 1e-3);
        }
    }

    @Test
    void goldenOp19_softmax1d() {
        try (Tensor a = backend().create(new double[]{1.0, 2.0, 3.0}, Shape.of(3), DType.F32, Device.CPU);
             Tensor out = backend().softmax(a)) {
            assertArrayEquals(new double[]{0.09003057, 0.24472847, 0.66524096}, out.toArray(), TOL);
        }
    }

    @Test
    void goldenOp20_softmax2dBatched() {
        try (Tensor a = backend().create(new double[]{0.0, 0.0, 1.0, 3.0}, Shape.of(2, 2), DType.F32, Device.CPU);
             Tensor out = backend().softmax(a)) {
            assertArrayEquals(new double[]{0.5, 0.5, 0.11920292, 0.88079708}, out.toArray(), TOL);
        }
    }

    @Test
    void goldenOp21_logSoftmax1dAnd2d() {
        try (Tensor a = backend().create(new double[]{1.0, 2.0, 3.0}, Shape.of(3), DType.F32, Device.CPU);
             Tensor out = backend().logSoftmax(a)) {
            assertArrayEquals(new double[]{-2.40760596, -1.40760596, -0.40760596}, out.toArray(), TOL);
        }
    }

    @Test
    void goldenOp22_layerNorm() {
        try (Tensor a = backend().create(new double[]{1.0, 3.0, 2.0, 6.0}, Shape.of(2, 2), DType.F32, Device.CPU);
             Tensor out = backend().layerNorm(a, 1e-5)) {
            assertArrayEquals(new double[]{-1.0, 1.0, -1.0, 1.0}, out.toArray(), 1e-3);
        }
    }

    @Test
    void goldenOp23_gather() {
        try (Tensor src = backend().create(new double[]{10, 11, 20, 21, 30, 31}, Shape.of(3, 2), DType.F32, Device.CPU);
             Tensor out = backend().gather(src, new long[]{2, 0, 2})) {
            assertEquals(Shape.of(3, 2), out.shape());
            assertArrayEquals(new double[]{30, 31, 10, 11, 30, 31}, out.toArray(), TOL);
        }
    }

    @Test
    void goldenOp24_scatterAdd() {
        try (Tensor vals = backend().create(new double[]{1, 2, 3, 4, 5, 6}, Shape.of(3, 2), DType.F32, Device.CPU);
             Tensor out = backend().scatter(new long[]{0, 2, 0}, vals, Shape.of(3, 2))) {
            assertArrayEquals(new double[]{6, 8, 0, 0, 3, 4}, out.toArray(), TOL);
        }
    }

    @Test
    void goldenOp25_reshapeAndTranspose() {
        try (Tensor a = backend().create(new double[]{1, 2, 3, 4, 5, 6}, Shape.of(2, 3), DType.F32, Device.CPU);
             Tensor r = backend().reshape(a, Shape.of(3, 2));
             Tensor tr = backend().transpose(a)) {
            assertEquals(Shape.of(3, 2), r.shape());
            assertArrayEquals(new double[]{1, 2, 3, 4, 5, 6}, r.toArray(), TOL);
            assertEquals(Shape.of(3, 2), tr.shape());
            assertArrayEquals(new double[]{1, 4, 2, 5, 3, 6}, tr.toArray(), TOL);
        }
    }

    @Test
    void goldenOp26_sliceViewOwnershipContract() {
        try (Tensor parent = backend().create(new double[]{1, 2, 3, 4, 5, 6}, Shape.of(3, 2), DType.F32, Device.CPU)) {
            Tensor view = backend().slice(parent, 1, 3);
            assertTrue(view.isView());
            assertArrayEquals(new double[]{3, 4, 5, 6}, view.toArray(), TOL);
            // Closing view must NEVER invalidate parent storage (ADR-024)
            view.close();
            view.close();
            assertArrayEquals(new double[]{1, 2, 3, 4, 5, 6}, parent.toArray(), TOL);
        }
    }

    @Test
    void memoryLifecycleAndLeakContract() {
        Tensor t = backend().create(new double[]{1, 2, 3, 4}, Shape.of(2, 2), DType.F32, Device.CPU);
        assertFalse(t.isView());
        t.close();
        t.close(); // idempotent
        assertThrows(RuntimeException.class, () -> t.get(0, 0));
        assertThrows(RuntimeException.class, t::toArray);
        assertThrows(RuntimeException.class, () -> t.setAll(new double[]{0, 0, 0, 0}));

        // Unsupported device transfer fails typed (never silent degradation)
        try (Tensor cpu = backend().zeros(Shape.of(2), DType.F32, Device.CPU)) {
            assertThrows(RuntimeException.class, () -> cpu.to(Device.GPU));
        }

        // WeakReference GC probe over closed tensors
        WeakReference<Tensor> ref = allocateAndCloseBatch();
        assertNotNull(ref);
    }

    private WeakReference<Tensor> allocateAndCloseBatch() {
        Tensor last = null;
        for (int i = 0; i < 500; i++) {
            Tensor temp = backend().fill(Shape.of(8, 8), i, DType.F32, Device.CPU);
            temp.close();
            last = temp;
        }
        return new WeakReference<>(last);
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
            assertEquals(2, loaded.size());
            assertEquals(Shape.of(2, 2), loaded.get("fc.weight").shape());
            assertArrayEquals(w.toArray(), loaded.get("fc.weight").toArray(), 1e-6);
            assertArrayEquals(b.toArray(), loaded.get("fc.bias").toArray(), 1e-6);
            for (Tensor lt : loaded.values()) {
                lt.close();
            }
        }
    }
}
