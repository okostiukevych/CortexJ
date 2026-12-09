package io.cortexj.tensor.cpu;

import io.cortexj.tensor.TensorBackend;
import io.cortexj.tensor.tck.TensorBackendContract;

/**
 * Verifies {@link CpuBackend} against the full {@link TensorBackendContract} TCK (#208, #210).
 */
class CpuBackendContractTest extends TensorBackendContract {

    private static final TensorBackend BACKEND = new CpuBackend();

    @Override
    protected TensorBackend backend() {
        return BACKEND;
    }
}
