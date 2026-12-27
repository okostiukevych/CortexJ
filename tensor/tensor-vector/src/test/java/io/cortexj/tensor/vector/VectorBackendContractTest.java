package io.cortexj.tensor.vector;

import io.cortexj.tensor.DType;
import io.cortexj.tensor.Device;
import io.cortexj.tensor.Shape;
import io.cortexj.tensor.StateDictCodec;
import io.cortexj.tensor.Tensor;
import io.cortexj.tensor.TensorBackend;
import io.cortexj.tensor.cpu.CpuBackend;
import io.cortexj.tensor.tck.TensorBackendContract;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies {@link VectorBackend} against the full {@link TensorBackendContract} TCK on JDK 21+ (#211).
 */
class VectorBackendContractTest extends TensorBackendContract {

    private static final TensorBackend BACKEND = new VectorBackend();

    @Override
    protected TensorBackend backend() {
        return BACKEND;
    }

    @Test
    void readsCpuCheckpoint(@TempDir Path dir) throws Exception {
        Path path = dir.resolve("cpu");
        try (Tensor cpu = new CpuBackend().create(new double[]{Math.PI, -0.0, 1.25, -7},
                Shape.of(2, 2), DType.F32, Device.CPU)) {
            StateDictCodec.save(Map.of("θ", cpu), path);
            try (Tensor restored = StateDictCodec.load(path, backend()).get("θ")) {
                assertEquals(cpu.shape(), restored.shape());
                assertEquals(cpu.dtype(), restored.dtype());
                assertArrayEquals(cpu.toArray(), restored.toArray());
            }
        }
    }
}
