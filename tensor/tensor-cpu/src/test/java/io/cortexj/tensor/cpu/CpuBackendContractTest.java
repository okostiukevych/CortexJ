package io.cortexj.tensor.cpu;

import io.cortexj.error.CortexJException;
import io.cortexj.tensor.DType;
import io.cortexj.tensor.Device;
import io.cortexj.tensor.Shape;
import io.cortexj.tensor.StateDictCodec;
import io.cortexj.tensor.Tensor;
import io.cortexj.tensor.TensorBackend;
import io.cortexj.tensor.tck.TensorBackendContract;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies {@link CpuBackend} against the full {@link TensorBackendContract} TCK (#208, #210).
 */
class CpuBackendContractTest extends TensorBackendContract {

    private static final TensorBackend BACKEND = new CpuBackend();

    @Override
    protected TensorBackend backend() {
        return BACKEND;
    }

    @Test
    void closedHandlesReleaseTheirBackingArray() throws InterruptedException {
        CpuBackend.CpuTensor parent = (CpuBackend.CpuTensor) backend().zeros(Shape.of(2, 3), DType.F32, Device.CPU);
        Tensor view = backend().slice(parent, 0, 1);
        var storage = new java.lang.ref.WeakReference<>(parent.storage());
        parent.close();
        view.close();
        for (int i = 0; i < 50 && !storage.refersTo(null); i++) {
            java.lang.management.ManagementFactory.getMemoryMXBean().gc();
            Thread.sleep(20);
        }
        java.lang.ref.Reference.reachabilityFence(parent);
        java.lang.ref.Reference.reachabilityFence(view);
        assertTrue(storage.refersTo(null));
    }

    @Test
    void closesEarlierTensorsIfBackendRejectsSecondEntry(@TempDir Path dir) throws Exception {
        class RejectSecond extends CpuBackend {
            Tensor first;

            @Override
            public Tensor create(double[] data, Shape shape, DType dtype, Device device) {
                if (first != null) {
                    throw new IllegalArgumentException("second entry rejected");
                }
                first = super.create(data, shape, dtype, device);
                return first;
            }
        }
        RejectSecond backend = new RejectSecond();
        Path file = dir.resolve("weights");
        StateDictCodec.saveArrays(Map.of("a", new double[]{1}, "b", new double[]{2}), file);
        assertThrows(IllegalArgumentException.class, () -> StateDictCodec.load(file, backend));
        assertThrows(CortexJException.class, backend.first::toArray);
    }
}
