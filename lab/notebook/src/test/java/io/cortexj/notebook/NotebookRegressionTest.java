package io.cortexj.notebook;

import io.cortexj.lab.ChartRenderer;
import io.cortexj.lab.LabSession;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(60)
class NotebookRegressionTest {
    private static final byte[] KEY = "lab-test".getBytes(java.nio.charset.StandardCharsets.UTF_8);

    private static String request(String code, String fields) {
        return "{\"code\":" + WireMessage.quoteValue(code) + fields + "}";
    }

    private static JupyterConformanceClient connect(JupyterKernel kernel) throws Exception {
        kernel.start();
        return new JupyterConformanceClient(kernel, KEY);
    }

    @Test
    void manifestIsJsonWithActualModulesAndExplicitOverrides(@TempDir Path dir) throws Exception {
        try (var session = LabSession.create()) {
            var json = new com.fasterxml.jackson.databind.ObjectMapper();
            String key = "quoted\"key";
            String value = "Ω\n\t\\";
            var manifest = session.captureManifest(java.util.Map.of("data", "manual"), java.util.Map.of(key, value));
            var parsed = json.readTree(manifest.toJson());
            assertEquals(value, parsed.path("kernelSettings").path(key).asText());
            assertEquals("true", parsed.path("kernelSettings").path("override.data").asText());
            assertEquals("manual", parsed.path("trackVersions").path("data").asText());
            assertTrue(parsed.path("modules").toString().contains("cortexj-notebook"));
            assertFalse(parsed.path("modules").toString().contains("cortexj-planner"));
            session.exportProjectSkeleton(dir, "manifest");
            var exported = json.readTree(Files.readString(dir.resolve("environment-manifest.json")));
            assertEquals(session.captureManifest().trackVersions().get("data"),
                    exported.path("trackVersions").path("data").asText());
            assertFalse(exported.path("kernelSettings").path("exportBomVersion").asText().isBlank());
        }
    }

    @Test
    void handshakeAndHintsIdentifyOneKernelAndPublishCorrelatedStatus() throws Exception {
        String previous = null;
        for (int restart = 0; restart < 2; restart++) {
            try (var kernel = new JupyterKernel(LabSession.create(), KEY, -1, -1, -1);
                 var a = connect(kernel); var b = connect(kernel)) {
                String id = null;
                for (var client : List.of(a, b)) {
                    for (String type : List.of("kernel_info", "complete", "is_complete")) {
                        var reply = client.sendShell(type + "_request", "{\"code\":\"String.val\"}");
                        assertEquals(type + "_reply", reply.messageType());
                        if (id == null) id = reply.sessionId();
                        assertEquals(id, reply.sessionId());
                        assertNotEquals(WireMessage.object(reply.parentHeader()).path("session").asText(), id);
                        if (type.equals("kernel_info")) {
                            var language = WireMessage.object(reply.content()).path("language_info");
                            assertEquals(".java", language.path("file_extension").asText());
                            assertEquals("text/x-java-source", language.path("mimetype").asText());
                        }
                        var statuses = client.drainIopub(12, 150).stream()
                                .filter(m -> reply.parentMessageId().equals(m.parentMessageId())).toList();
                        assertEquals(List.of("busy", "idle"), statuses.stream()
                                .map(m -> WireMessage.object(m.content()).path("execution_state").asText()).toList());
                        for (var m : statuses) assertEquals(id, m.sessionId());
                    }
                }
                assertNotEquals(previous, id);
                previous = id;
            }
        }
    }

    @Test
    void failedExecutionStopsOnlyPendingWorkWhenRequested() throws Exception {
        try (var session = LabSession.create();
             var kernel = new JupyterKernel(session, KEY, -1, -1, -1);
             var client = connect(kernel)) {
            for (boolean stop : List.of(true, false)) {
                client.submitShell("execute_request", request("Thread.sleep(250); 1/0", ",\"stop_on_error\":" + stop));
                client.submitShell("execute_request", request("int queued = 9;", ""));
                assertEquals("error", WireMessage.object(client.receiveShellWithTimeout(10000).content()).path("status").asText());
                var next = WireMessage.object(client.receiveShellWithTimeout(5000).content());
                assertEquals(stop ? "aborted" : "ok", next.path("status").asText());
                assertEquals(stop, session.eval("queued").hasErrors());
                assertTrue(client.sendShell("execute_request", request("6*7", "")).content().contains("\"ok\""));
            }
        }
    }

    @Test
    void noHistoryAndUserExpressionsStayOutOfExport(@TempDir Path root) throws Exception {
        try (var session = LabSession.create();
             var kernel = new JupyterKernel(session, KEY, -1, -1, -1);
             var client = connect(kernel)) {
            client.sendShell("execute_request", request("int hiddenA=9;", ",\"silent\":true"));
            client.sendShell("execute_request", request("int hiddenB=8;", ",\"store_history\":false"));
            var reply = client.sendShell("execute_request", request("int visible=6;",
                    ",\"user_expressions\":{\"answer\":\"visible*7\",\"bad\":\"1/0\"}"));
            var body = WireMessage.object(reply.content());
            assertEquals(1, body.path("execution_count").asInt());
            session.exportProjectSkeleton(root, "sample");
            String source = Files.readString(root.resolve("src/main/java/mylab/Main.java"));
            assertFalse(source.contains("hidden"), source);
            assertTrue(source.contains("visible"));
            assertFalse(source.contains("visible*7"));
            var results = body.path("user_expressions");
            assertEquals("42", results.path("answer").path("data").path("text/plain").asText());
            assertEquals("error", results.path("bad").path("status").asText());
            client.sendShell("execute_request", request("hiddenA+1", ""));
            assertThrows(IllegalStateException.class, () -> session.exportProjectSkeleton(root, "sample"));
        }
    }

    @Test
    void largeHeatmapAndNullableFrameArriveIntact() throws Exception {
        try (var kernel = new JupyterKernel(LabSession.create(), KEY, -1, -1, -1);
             var client = connect(kernel)) {
            var svg = display(client, "io.cortexj.lab.ChartRenderer.matrixHeatmapSvg(\"測定 Ω\", new double[20][20])");
            assertEquals(ChartRenderer.matrixHeatmapSvg("測定 Ω", new double[20][20]).content(),
                    svg.path("image/svg+xml").asText());
            var table = display(client, "io.cortexj.lab.Displayable.table(new io.cortexj.data.SimpleFrame("
                    + "new io.cortexj.data.Schema(java.util.List.of(\"<id>\"),java.util.List.of(io.cortexj.data.ColType.LONG)),"
                    + "java.util.List.<io.cortexj.data.Column<?>>of(new io.cortexj.data.SimpleColumn<Long>(\"<id>\","
                    + "Long.class,java.util.Arrays.asList(5L,null)))))");
            assertTrue(table.path("text/html").asText().contains("<th>&lt;id&gt;</th>"), table::toString);
            assertEquals("<id>\n5\n<null>\n", table.path("text/plain").asText());
        }
    }

    @Test
    void framePagesNavigateAcrossIopubWithoutLeakingOtherRows() throws Exception {
        try (var kernel = new JupyterKernel(LabSession.create(), KEY, -1, -1, -1);
             var client = connect(kernel)) {
            String expression = "io.cortexj.lab.Displayable.table(new io.cortexj.data.SimpleFrame("
                    + "new io.cortexj.data.Schema(java.util.List.of(\"<x>\"),java.util.List.of(io.cortexj.data.ColType.STRING)),"
                    + "java.util.List.<io.cortexj.data.Column<?>>of(new io.cortexj.data.SimpleColumn<String>(\"<x>\","
                    + "String.class,java.util.Arrays.asList(\"α\",null,\"<Ω&>\",\"雪\",\"last\")))),";
            var first = display(client, expression + "0,2)");
            assertEquals("Rows 1–2 of 5 (offset 0) · next offset 2\n<x>\nα\n<null>\n",
                    first.path("text/plain").asText());
            assertTrue(first.path("text/html").asText().contains("<td>&lt;null&gt;</td>"));
            var middle = display(client, expression + "2,2)");
            assertEquals("Rows 3–4 of 5 (offset 2) · previous offset 0 · next offset 4\n<x>\n<Ω&>\n雪\n",
                    middle.path("text/plain").asText());
            assertTrue(middle.path("text/html").asText().contains("<td>&lt;Ω&amp;&gt;</td>"));
            var last = display(client, expression + "4,2)");
            assertEquals("Rows 5–5 of 5 (offset 4) · previous offset 2\n<x>\nlast\n",
                    last.path("text/plain").asText());
            var empty = display(client, expression + "5,2)");
            assertTrue(empty.path("text/plain").asText().startsWith("Rows 0 of 5"));
            assertTrue(empty.path("text/html").asText().contains("<tbody></tbody>"));
        }
    }

    private static com.fasterxml.jackson.databind.JsonNode display(JupyterConformanceClient client, String code) {
        var reply = client.sendShell("execute_request", request(code + ".toWireToken()", ""));
        assertEquals("ok", WireMessage.object(reply.content()).path("status").asText(), reply::content);
        var messages = client.drainIopub(8, 250);
        assertFalse(messages.stream().anyMatch(m -> m.content().contains("CORTEXJ_DISPLAY_V1")));
        return messages.stream().filter(m -> m.messageType().equals("display_data"))
                .map(m -> WireMessage.object(m.content()).path("data")).findFirst().orElseThrow();
    }

    @Test
    void interruptAfterAdmissionPreventsDelayedSideEffect(@TempDir Path dir) throws Exception {
        try (var session = LabSession.create();
             var kernel = new JupyterKernel(session, KEY, -1, -1, -1);
             var client = connect(kernel)) {
            Path marker = dir.resolve("ran");
            String code = "{ Thread.sleep(1500); java.nio.file.Files.writeString(java.nio.file.Path.of("
                    + WireMessage.quoteValue(marker.toString()) + "), \"ran\"); }";
            for (int trial = 0; trial < 3; trial++) {
                client.submitShell("execute_request", request(code, ""));
                assertEquals("execute_input", client.drainIopub(2, 3000).get(1).messageType());
                assertTrue(client.sendControl("interrupt_request", "{}").content().contains("\"ok\""));
                assertTrue(client.receiveShellWithTimeout(8000).content().contains("KeyboardInterrupt"));
                assertFalse(Files.exists(marker));
                client.drainIopub(6, 150);
            }
            assertEquals("42", session.eval("6*7").value());
        }
    }
}
