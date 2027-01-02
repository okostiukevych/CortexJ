package io.cortexj.notebook;

import io.cortexj.experiments.local.LocalExperimentStore;
import io.cortexj.lab.ChartRenderer;
import io.cortexj.lab.LabSession;
import io.cortexj.meta.ModelIdentity;
import io.cortexj.train.AdapterTraining;
import io.cortexj.train.Device;
import io.cortexj.train.TrainingData;
import io.cortexj.train.TrainingJobs;
import io.cortexj.train.TrainingPlan;
import io.cortexj.train.TrainingRequest;
import io.cortexj.train.TrainingResult;
import io.cortexj.train.TrainingStrategy;
import io.cortexj.train.experiments.LiveTrainingMetrics;
import io.cortexj.train.standard.Loss;
import io.cortexj.train.standard.Standard;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** A real scalar fit in the JShell JVM must publish loss before the second projection can return. */
public class LiveTrainingMetricsTest {
    @Test
    @Timeout(60)
    void lossArrivesWhileTrainingIsBlockedThenTheCompleteRunIsCharted(@TempDir Path root) throws Exception {
        byte[] key = "metrics-test".getBytes(StandardCharsets.US_ASCII);
        try (var kernel = new JupyterKernel(LabSession.create(), key, -1, -1, -1);
             var gate = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            kernel.start();
            gate.setSoTimeout(20000);
            try (var client = new JupyterConformanceClient(kernel, key)) {
                String code = "io.cortexj.notebook.LiveTrainingMetricsTest.fit("
                        + WireMessage.quoteValue(root.toString()) + ", " + gate.getLocalPort() + ")";
                client.submitShell("execute_request", "{\"code\":" + WireMessage.quoteValue(code) + "}");
                var messages = new ArrayList<WireMessage>();
                try (var release = gate.accept()) {
                    for (int i = 0; i < 8 && !text(messages).contains("\n"); i++) {
                        var batch = client.drainIopub(1, 4000);
                        assertFalse(batch.isEmpty(), "no progress before the barrier");
                        messages.addAll(batch);
                    }
                    assertEquals("step 1  loss=1.0", text(messages).strip());
                    assertFalse(messages.stream().anyMatch(m -> m.content().contains("\"idle\"")));
                    release.getOutputStream().write(1);
                }
                var reply = client.receiveShellWithTimeout(15000);
                assertEquals("ok", WireMessage.object(reply.content()).path("status").asText(), reply::content);
                messages.addAll(client.drainIopub(16, 1000));
                assertTrue(messages.stream().allMatch(m -> reply.parentMessageId().equals(m.parentMessageId())));
                var saved = new LocalExperimentStore(root.resolve("runs")).list().get(0);
                assertEquals(List.of("step 1  loss=1.0", "step 3  loss=" + saved.metrics().get("loss.3"),
                        "step 4  loss=" + saved.metrics().get("loss.4")), text(messages).lines().toList());
                assertTrue(saved.metrics().containsKey("loss.2"));
                var types = messages.stream().map(WireMessage::messageType).toList();
                int chart = types.indexOf("display_data");
                assertTrue(chart > types.lastIndexOf("stream"), types::toString);
                assertEquals(ChartRenderer.experimentChartSvg(saved).content(),
                        WireMessage.object(messages.get(chart).content()).path("data").path("image/svg+xml").asText());
                assertTrue(messages.get(messages.size() - 1).content().contains("\"idle\""));
            }
        }
    }

    private static String text(List<WireMessage> messages) {
        var text = new StringBuilder();
        for (var message : messages) {
            if (message.messageType().equals("stream")) {
                var content = WireMessage.object(message.content());
                assertEquals("stdout", content.path("name").asText());
                text.append(content.path("text").asText());
            }
        }
        return text.toString();
    }

    /** Invoked as a cell expression in the child JVM. */
    public static String fit(String directory, int port) throws Exception {
        var root = Path.of(directory);
        var backend = new AdapterTraining.Provider() {
            private int projections;
            public String id() { return "cpu"; }
            public boolean adapterAvailable() { return true; }
            public Support evaluate(TrainingRequest request) { throw new AssertionError(); }
            public TrainingResult train(TrainingRequest request, Support support) { throw new AssertionError(); }
            public float[] project(float[] inputs, float weight) {
                if (++projections == 2) {
                    try (var socket = new Socket("127.0.0.1", port)) {
                        socket.setSoTimeout(15000);
                        if (socket.getInputStream().read() != 1) throw new IOException("barrier closed");
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }
                return new float[]{weight};
            }
        };
        var request = TrainingRequest.builder().model("scalar").dataset("fixture").epochs(4)
                .strategy(TrainingStrategy.LORA).parameter("revision", "v1")
                .parameter("outputDir", root.resolve("output").toString())
                .data(TrainingData.of(new double[]{1}, new double[]{2})).build();
        var plan = new TrainingPlan(request, Standard.adamW(.05), Loss.meanSquaredError(),
                null, null, null, null, Device.CPU);
        var store = new LocalExperimentStore(root.resolve("runs"));
        var run = store.start("scalar", 42L, "fixture", ModelIdentity.of("scalar", "v1"), "cpu");
        try (run; var live = new LiveTrainingMetrics(run, "loss", 2, System.out)) {
            new TrainingJobs(List.of(backend)).fit(plan, live);
        }
        return ChartRenderer.experimentChartSvg(store.get(run.id())).toWireToken();
    }
}
