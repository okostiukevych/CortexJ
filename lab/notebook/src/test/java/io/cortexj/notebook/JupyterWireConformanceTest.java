package io.cortexj.notebook;

import io.cortexj.lab.ChartRenderer;
import io.cortexj.lab.Displayable;
import io.cortexj.lab.LabSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Jupyter wire-protocol v5.3 conformance suite (#204) and end-to-end
 * SVG/HTML {@code display_data} verification (#202).
 */
class JupyterWireConformanceTest {

    private static final byte[] KEY = "conformance-hmac-key".getBytes(StandardCharsets.US_ASCII);

    @Test
    @Timeout(value = 45, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void fullWireProtocolConformance() throws Exception {
        try (LabSession session = LabSession.create();
             JupyterKernel kernel = new JupyterKernel(session, KEY, -1, -1, -1);
             JupyterConformanceClient client = startAndConnect(kernel)) {

            // 1. Heartbeat echo
            byte[] ping = "hb-ping".getBytes(StandardCharsets.UTF_8);
            assertArrayEquals(ping, client.pingHeartbeat(ping));

            // 2. kernel_info handshake
            WireMessage info = client.sendShell("kernel_info_request", "{}");
            assertNotNull(info);
            assertEquals("kernel_info_reply", info.messageType());
            assertTrue(info.content().contains("\"protocol_version\":\"5.3\""), info.content());
            assertTrue(info.content().contains("\"implementation\":\"cortexj\""), info.content());
            assertTrue(info.content().contains("\"status\":\"ok\""), info.content());

            // 3. Forged HMAC signature is silently dropped without crashing kernel
            WireMessage forged = WireMessage.reply(null, "kernel_info_request", "{}");
            client.sendShellWithSignature(forged, "00000000000000000000000000000000");
            assertNull(client.receiveShellWithTimeout(350), "forged message must be ignored");

            // 4. execute_request success + iopub status/execute_result
            WireMessage exec = client.sendShell("execute_request", "{\"code\":\"21 * 2\",\"silent\":false}");
            assertNotNull(exec);
            assertEquals("execute_reply", exec.messageType());
            assertTrue(exec.content().contains("\"status\":\"ok\""), exec.content());
            List<WireMessage> pub = client.drainIopub(10, 250);
            assertTrue(pub.stream().anyMatch(m -> "execute_result".equals(m.messageType())
                    && m.content().contains("42")), "execute_result must contain 42");
            assertTrue(pub.stream().anyMatch(m -> "status".equals(m.messageType())
                    && m.content().contains("idle")), "status idle must be published");

            // 5. execute_request error rendering
            WireMessage err = client.sendShell("execute_request", "{\"code\":\"1 / 0\",\"silent\":false}");
            assertNotNull(err);
            assertEquals("execute_reply", err.messageType());
            assertTrue(err.content().contains("\"status\":\"error\""), err.content());
            List<WireMessage> errPub = client.drainIopub(10, 250);
            assertTrue(errPub.stream().anyMatch(m -> "error".equals(m.messageType())),
                    "error message must be published on iopub");

            // 6. Rich SVG & HTML display_data over iopub (#202)
            Displayable chart = ChartRenderer.metricsChartSvg("Metrics", Map.of("acc", 0.91, "f1", 0.88));
            Displayable card = ChartRenderer.htmlCard("Card", chart);
            session.display(chart);
            session.display(card);
            WireMessage displayReply = client.sendShell("execute_request", "{\"code\":\"1\",\"silent\":false}");
            assertNotNull(displayReply);
            assertTrue(displayReply.content().contains("\"status\":\"ok\""));
            List<WireMessage> dispPub = client.drainIopub(10, 250);
            assertTrue(dispPub.stream().anyMatch(m -> "display_data".equals(m.messageType())
                    && m.content().contains("image/svg+xml")
                    && m.content().contains("<svg")), "SVG display_data must arrive on iopub");
            assertTrue(dispPub.stream().anyMatch(m -> "display_data".equals(m.messageType())
                    && m.content().contains("text/html")
                    && m.content().contains("cortexj-card")), "HTML display_data must arrive on iopub");

            // 7. is_complete_request & complete_request
            String code = "System.out.print(\"hello\"); System.err.print(\"warning\"); "
                    + "io.cortexj.lab.ChartRenderer.matrixHeatmapSvg(\"matrix\", new double[][]{{1,2}}).toWireToken()";
            WireMessage rich = client.sendShell("execute_request", "{\"code\":" + WireMessage.quoteValue(code) + "}");
            assertTrue(rich.content().contains("\"status\":\"ok\""), rich.content());
            var output = client.drainIopub(12, 400);
            for (String name : List.of("stdout", "stderr")) {
                assertTrue(output.stream().anyMatch(m -> m.messageType().equals("stream")
                        && m.content().contains(name) && m.parentMessageId().equals(rich.parentMessageId())), name);
            }
            assertTrue(output.stream().anyMatch(m -> m.messageType().equals("display_data")
                    && m.content().contains("matrix") && m.content().contains("image/svg+xml")));
            client.sendShell("execute_request", "{\"code\":\"123\",\"silent\":true}");
            assertTrue(client.drainIopub(6, 300).stream().allMatch(m -> m.messageType().equals("status")));

            WireMessage incomplete = client.sendShell("is_complete_request", "{\"code\":\"int x = (\"}");
            assertEquals("is_complete_reply", incomplete.messageType());
            assertTrue(incomplete.content().contains("incomplete"));

            WireMessage comp = client.sendShell("complete_request",
                    "{\"code\":\"String.val\",\"cursor_pos\":10}");
            assertEquals("complete_reply", comp.messageType());
            assertTrue(comp.content().contains("\"status\":\"ok\""), comp.content());
            assertTrue(comp.content().contains("valueOf"), comp.content());
            assertTrue(comp.content().contains("\"cursor_start\":7"), comp.content());

            // 8. interrupt_request on control channel
            WireMessage intr = client.sendControl("interrupt_request", "{}");
            assertEquals("interrupt_reply", intr.messageType());
            assertTrue(intr.content().contains("\"status\":\"ok\""));
        }
    }

    @Test
    @Timeout(45)
    void frameChartsShipEscapedSvgAndNumericSummaries() throws Exception {
        try (LabSession session = LabSession.create();
             JupyterKernel kernel = new JupyterKernel(session, KEY, -1, -1, -1);
             JupyterConformanceClient client = startAndConnect(kernel)) {
            String frame = "new io.cortexj.data.SimpleFrame("
                    + "new io.cortexj.data.Schema(java.util.List.of(\"<x>&\"), java.util.List.of(io.cortexj.data.ColType.LONG)),"
                    + "java.util.List.of(new io.cortexj.data.SimpleColumn<>(\"<x>&\", Long.class, java.util.List.of(1L,2L,3L))))";
            for (boolean scatter : List.of(true, false)) {
                String code = "io.cortexj.lab.ChartRenderer."
                        + (scatter ? "frameScatterPlotSvg(" : "frameHistogramSvg(") + frame
                        + ", \"<x>&\", " + (scatter ? "\"<x>&\"" : "2") + ").toWireToken()";
                var reply = client.sendShell("execute_request", "{\"code\":" + WireMessage.quoteValue(code) + "}");
                assertEquals("ok", WireMessage.object(reply.content()).path("status").asText(), reply::content);
                var message = client.drainIopub(10, 600).stream()
                        .filter(m -> m.messageType().equals("display_data")).findFirst().orElseThrow();
                assertEquals(reply.parentMessageId(), message.parentMessageId());
                var data = WireMessage.object(message.content()).path("data");
                assertTrue(data.path("image/svg+xml").asText().contains("&lt;x&gt;&amp;"));
                assertEquals(scatter ? "Scatter: 3 points, x = <x>& [1, 3], y = <x>& [1, 3]"
                        : "Histogram: <x>& [1, 3], counts = [1, 2]", data.path("text/plain").asText());
                assertTrue(data.path("text/html").isMissingNode());
            }
        }
    }

    private static JupyterConformanceClient startAndConnect(JupyterKernel kernel) throws InterruptedException {
        kernel.start();
        return new JupyterConformanceClient(kernel, KEY);
    }
}
