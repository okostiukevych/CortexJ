package io.cortexj.tensor.vector;

import io.cortexj.tensor.TensorBackend;
import io.cortexj.tensor.tck.TensorBackendContract;

/**
 * Verifies {@link VectorBackend} against the full {@link TensorBackendContract} TCK on JDK 21+ (#211).
 */
class VectorBackendContractTest extends TensorBackendContract {

    private static final TensorBackend BACKEND = new VectorBackend();

    @Override
    protected TensorBackend backend() {
        return BACKEND;
    }
}
