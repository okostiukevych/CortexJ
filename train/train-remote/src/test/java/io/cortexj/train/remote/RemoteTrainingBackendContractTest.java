package io.cortexj.train.remote;

import io.cortexj.train.TrainingBackend;
import io.cortexj.train.tck.TrainingBackendContract;

/**
 * Verifies {@link RemoteTrainingBackend} against {@link TrainingBackendContract} (#218).
 */
class RemoteTrainingBackendContractTest extends TrainingBackendContract {

    private final RemoteTrainingBackend backend = new RemoteTrainingBackend("http://127.0.0.1:18090");

    @Override
    protected TrainingBackend backend() {
        return backend;
    }
}
