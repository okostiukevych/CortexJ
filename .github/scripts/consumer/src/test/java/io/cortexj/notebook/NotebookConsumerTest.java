package io.cortexj.notebook;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.cortexj.experiments.local.LocalExperimentStore;
import io.cortexj.lab.ChartRenderer;
import io.cortexj.lab.LabSession;
import io.cortexj.meta.ModelIdentity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Exercise the published dependency graph without any reactor classes or downloaded model. */
class NotebookConsumerTest {
    @Test
    void automaticExportCompilesAgainstTheLoadedRuntime() throws Exception {
        try (var lab = LabSession.create()) {
            var cell = lab.eval("String v = io.cortexj.planner.ExecutionCandidate.builder(\"cpu\")"
                    + ".runtimeVersion(\"v1\").build().runtimeVersion();");
            assertFalse(cell.hasErrors(), () -> cell.errors().toString());
            lab.exportProjectSkeleton(Path.of(System.getProperty("consumer.export")), "version-test");
        }
    }

    @Test
    @Timeout(90)
    void interactiveRuntimeAndManagedManifest(@TempDir Path dir) throws Exception {
        var store = new LocalExperimentStore(dir.resolve("runs"));
        String id;
        try (var run = store.start("metrics", 3L, "fp", ModelIdentity.of("x", "y"), "cpu")) {
            id = run.id();
            run.metric("loss", "0.25");
        }
        String managedId;
        byte[] key = "local-smoke".getBytes(StandardCharsets.US_ASCII);
        try (var run = store.start("interactive", 4L, "fp", ModelIdentity.of("x", "y"), "cpu");
             var lab = LabSession.create(run);
             var kernel = new JupyterKernel(lab, key, -1, -1, -1)) {
            managedId = run.id();
            kernel.start();
            try (var client = new JupyterConformanceClient(kernel, key)) {
                var info = client.sendShell("kernel_info_request", "{}");
                assertEquals(System.getProperty("expected.lab"),
                        WireMessage.object(info.content()).path("implementation_version").asText());
                var chart = ChartRenderer.experimentChartSvg(store.get(id));
                lab.display(chart);
                var model = Files.write(dir.resolve("toy.onnx"), new byte[]{1, 2, 3, 4});
                var first = execute(client, "var platform = io.cortexj.CortexJ.builder()"
                        + ".runtimeProvider(new io.cortexj.worker.teststub.EchoStubProvider())"
                        + ".offlineMode(true).workingDirectory(java.nio.file.Path.of("
                        + WireMessage.quoteValue(dir.toString()) + ")).build();");
                assertEquals(chart.content(), data(first, "display_data", "image/svg+xml"));
                execute(client, "var ref = io.cortexj.model.ModelReference.ofFile("
                        + WireMessage.quoteValue(model.toString()) + ");");
                var version = execute(client, "io.cortexj.planner.ModelLockfile.fromPlan(platform.planner().plan("
                        + "io.cortexj.planner.ExecutionRequest.builder(ref).requiredRuntime(\"worker-stub\").build()))"
                        + ".platformVersion()");
                assertEquals(WireMessage.quoteValue(System.getProperty("expected.runtime")),
                        data(version, "execute_result", "text/plain"));
                execute(client, "var handle = platform.models().load(io.cortexj.planner.ExecutionRequest"
                        + ".builder(ref).requiredRuntime(\"worker-stub\").build());");
                var result = execute(client, "handle.generate(io.cortexj.inference.GenerationRequest.prompt(\"ping\")).text()");
                assertEquals("\"stub-generated:ping\"", data(result, "execute_result", "text/plain"));
                execute(client, "handle.close(); platform.close();");
            }
            lab.exportProjectSkeleton(dir.resolve("export"), "sample", null, List.of("int value=42;"));
        }
        var saved = store.get(managedId);
        assertTrue(saved.provenance().checksums().containsKey("environment-manifest.json"));
        for (Path path : List.of(Path.of(saved.artifacts().get(0)), dir.resolve("export/environment-manifest.json"))) {
            var json = new ObjectMapper().readTree(Files.readString(path));
            for (String track : List.of("runtime", "data", "lab", "experiments", "notebook")) {
                String expected = System.getProperty("expected." + (track.equals("notebook") ? "lab" : track));
                assertEquals(expected, json.path("trackVersions").path(track).asText(), track);
            }
            assertTrue(json.path("modules").toString().contains("cortexj-notebook"));
        }
    }

    private static List<WireMessage> execute(JupyterConformanceClient client, String code) {
        var reply = client.sendShell("execute_request", "{\"code\":" + WireMessage.quoteValue(code) + "}");
        assertNotNull(reply);
        assertEquals("ok", WireMessage.object(reply.content()).path("status").asText(), reply::content);
        return client.drainIopub(16, 250).stream()
                .filter(message -> reply.parentMessageId().equals(message.parentMessageId())).toList();
    }

    private static String data(List<WireMessage> messages, String type, String mime) {
        return messages.stream().filter(message -> type.equals(message.messageType()))
                .map(message -> WireMessage.object(message.content()).path("data").path(mime).asText())
                .findFirst().orElseThrow();
    }
}
