package io.cortexj.train.djl;

import io.cortexj.train.TrainingBackend;
import io.cortexj.train.tck.TrainingBackendContract;

/**
 * Verifies {@link DjlTrainingBackend} against {@link TrainingBackendContract} (#218).
 */
class DjlTrainingBackendContractTest extends TrainingBackendContract {

    private final DjlTrainingBackend backend = new DjlTrainingBackend();

    @Override
    protected TrainingBackend backend() {
        return backend;
    }
}
