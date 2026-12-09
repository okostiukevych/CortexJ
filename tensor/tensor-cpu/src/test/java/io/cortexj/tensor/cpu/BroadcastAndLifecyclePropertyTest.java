package io.cortexj.tensor.cpu;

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
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Property-based shape/broadcast fuzzing (#212), ADR-024 memory lifecycle
 * stress tests (#214), and {@link StateDictCodec} corruption guards (#215).
 */
class BroadcastAndLifecyclePropertyTest {

    private static final CpuBackend CPU = new CpuBackend();

    @Test
    void broadcastFuzz200RandomShapesMatchesNumpySemantics() {
        Random rng = new Random(20261209L);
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

            try (Tensor a = CPU.random(shapeA, DType.F32, Device.CPU, trial * 2L + 1);
                 Tensor b = CPU.random(shapeB, DType.F32, Device.CPU, trial * 2L + 2)) {
                if (expectedDims == null) {
                    assertThrows(IllegalArgumentException.class, () -> CPU.add(a, b));
                    assertThrows(IllegalArgumentException.class, () -> CPU.mul(a, b));
                    incompatibleChecked++;
                } else {
                    Shape expected = Shape.of(expectedDims);
                    try (Tensor sumAB = CPU.add(a, b);
                         Tensor sumBA = CPU.add(b, a);
                         Tensor mulAB = CPU.mul(a, b);
                         Tensor mulBA = CPU.mul(b, a)) {
                        assertEquals(expected, sumAB.shape());
                        assertEquals(expected, mulAB.shape());
                        // Commutativity under broadcast
                        assertArrayEquals(sumAB.toArray(), sumBA.toArray(), 1e-5);
                        assertArrayEquals(mulAB.toArray(), mulBA.toArray(), 1e-5);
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
            try (Tensor parent = CPU.fill(Shape.of(4, 4), i * 0.1, DType.F32, Device.CPU);
                 Tensor view = CPU.slice(parent, 1, 3)) {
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
