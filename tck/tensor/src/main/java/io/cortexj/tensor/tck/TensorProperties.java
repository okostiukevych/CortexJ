package io.cortexj.tensor.tck;

import io.cortexj.tensor.TensorBackend;

import io.cortexj.tensor.DType;
import io.cortexj.tensor.Device;
import io.cortexj.tensor.Shape;
import io.cortexj.tensor.StateDictCodec;
import io.cortexj.tensor.Tensor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Property-based shape/broadcast fuzzing (#212), ADR-024 memory lifecycle
 * stress tests (#214), and {@link StateDictCodec} corruption guards (#215).
 */
abstract class TensorProperties {

    protected abstract TensorBackend backend();

    @Test
    void broadcastValuesAndShapes() {
        SplittableRandom rng = new SplittableRandom(20261209L);
        int compatibleChecked = 0;
        int incompatibleChecked = 0;

        for (int trial = 0; trial < 220; trial++) {
            int rankA = 1 + rng.nextInt(4);
            int rankB = 1 + rng.nextInt(4);
            long[] dimsA = new long[rankA];
            long[] dimsB = new long[rankB];
            boolean forceCompatible = (trial % 3 != 0);

            if (forceCompatible) {
                int maxRank = Math.max(rankA, rankB);
                long[] target = new long[maxRank];
                for (int i = 0; i < maxRank; i++) {
                    target[i] = 1 + rng.nextInt(4);
                }
                for (int i = 0; i < rankA; i++) {
                    int ti = maxRank - rankA + i;
                    dimsA[i] = rng.nextBoolean() ? 1 : target[ti];
                }
                for (int i = 0; i < rankB; i++) {
                    int ti = maxRank - rankB + i;
                    dimsB[i] = rng.nextBoolean() ? 1 : target[ti];
                }
            } else {
                for (int i = 0; i < rankA; i++) {
                    dimsA[i] = 2 + rng.nextInt(3);
                }
                for (int i = 0; i < rankB; i++) {
                    dimsB[i] = 2 + rng.nextInt(3);
                }
                // Guarantee trailing dimension mismatch so shapes are incompatible
                dimsB[rankB - 1] = dimsA[rankA - 1] + 1;
            }

            Shape shapeA = Shape.of(dimsA);
            Shape shapeB = Shape.of(dimsB);
            long[] expectedDims = computeNumpyBroadcast(dimsA, dimsB);

            try (Tensor a = backend().random(shapeA, DType.F32, Device.CPU, trial * 2L + 1);
                 Tensor b = backend().random(shapeB, DType.F32, Device.CPU, trial * 2L + 2)) {
                if (expectedDims == null) {
                    assertThrows(IllegalArgumentException.class, () -> backend().add(a, b));
                    assertThrows(IllegalArgumentException.class, () -> backend().mul(a, b));
                    incompatibleChecked++;
                } else {
                    Shape expected = Shape.of(expectedDims);
                    try (Tensor sumAB = backend().add(a, b);
                         Tensor sumBA = backend().add(b, a);
                         Tensor mulAB = backend().mul(a, b);
                         Tensor mulBA = backend().mul(b, a)) {
                        assertEquals(expected, sumAB.shape());
                        assertEquals(expected, mulAB.shape());
                        for (int flat = 0; flat < expected.size(); flat++) {
                            long[] index = new long[expectedDims.length];
                            int rest = flat;
                            for (int d = index.length - 1; d >= 0; d--) {
                                index[d] = rest % expectedDims[d];
                                rest /= (int) expectedDims[d];
                            }
                            double x = projected(a, dimsA, index);
                            double y = projected(b, dimsB, index);
                            assertEquals(x + y, sumAB.get(index), 2e-7);
                            assertEquals(x * y, mulAB.get(index), 2e-7);
                        }
                        // Commutativity under broadcast
                        assertArrayEquals(sumAB.toArray(), sumBA.toArray());
                        assertArrayEquals(mulAB.toArray(), mulBA.toArray());
                    }
                    compatibleChecked++;
                }
            }
        }
        assertTrue(compatibleChecked >= 120, "must fuzz >=120 compatible broadcast pairs");
        assertTrue(incompatibleChecked >= 60, "must fuzz >=60 incompatible broadcast pairs");
    }

    @Test
    void lifecycleStress2000TensorsAndViews() {
        for (int i = 0; i < 2000; i++) {
            try (Tensor parent = backend().fill(Shape.of(4, 4), i * 0.1, DType.F32, Device.CPU);
                 Tensor view = backend().slice(parent, 1, 3)) {
                assertTrue(view.isView());
                assertEquals(i * 0.1, view.get(0, 0), 1e-4);
            }
        }
    }

    @Test
    void stateDictRejectsCorruptedAndTruncatedFiles(@TempDir Path tempDir) throws Exception {
        Path badMagic = tempDir.resolve("bad-magic.cjtensor");
        Files.writeString(badMagic, "NOT_A_VALID_HEADER", StandardCharsets.UTF_8);
        assertThrows(IOException.class, () -> StateDictCodec.loadEntries(badMagic));

        Path truncated = tempDir.resolve("truncated.cjtensor");
        Files.write(truncated, "CJTENSOR".getBytes(StandardCharsets.US_ASCII));
        assertThrows(IOException.class, () -> StateDictCodec.loadEntries(truncated));
    }

    private static double projected(Tensor input, long[] dims, long[] output) {
        long[] index = new long[dims.length];
        for (int i = 0; i < dims.length; i++) {
            index[i] = dims[i] == 1 ? 0 : output[output.length - dims.length + i];
        }
        return input.get(index);
    }

    private static long[] computeNumpyBroadcast(long[] a, long[] b) {
        int maxRank = Math.max(a.length, b.length);
        long[] out = new long[maxRank];
        for (int i = 0; i < maxRank; i++) {
            long da = i < maxRank - a.length ? 1 : a[i - (maxRank - a.length)];
            long db = i < maxRank - b.length ? 1 : b[i - (maxRank - b.length)];
            if (da != db && da != 1 && db != 1) {
                return null;
            }
            out[i] = Math.max(da, db);
        }
        return out;
    }
}
