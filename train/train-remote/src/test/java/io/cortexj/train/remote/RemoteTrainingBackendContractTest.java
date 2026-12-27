package io.cortexj.train.remote;

import io.cortexj.train.TrainingBackend;
import io.cortexj.train.tck.TrainingBackendContract;

/**
 * Verifies {@link RemoteTrainingBackend} against {@link TrainingBackendContract} (#218).
 */
class RemoteTrainingBackendContractTest extends TrainingBackendContract {

    private RemoteTrainingBackend backend = new RemoteTrainingBackend("http://127.0.0.1:18090");

    @Override
    protected TrainingBackend backend() {
        return backend;
    }

    @org.junit.jupiter.api.Test
    void remoteFitAndResume(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext("/fit", exchange -> {
            try (exchange; var input = new java.io.DataInputStream(exchange.getRequestBody())) {
                int count = input.readInt();
                float weight = input.readFloat();
                calls.incrementAndGet();
                exchange.sendResponseHeaders(200, 4L * count);
                try (var output = new java.io.DataOutputStream(exchange.getResponseBody())) {
                    for (int i = 0; i < count; i++) {
                        output.writeFloat(input.readFloat() * weight);
                    }
                }
            }
        });
        server.start();
        try {
            backend = RemoteTrainingBackend.adapterWorker(java.net.URI.create(
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/fit"));
            verifyResume(dir);
            org.junit.jupiter.api.Assertions.assertEquals(32, calls.get());
        } finally {
            server.stop(0);
        }
    }
}
