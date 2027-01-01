package io.cortexj.notebook;

import io.cortexj.lab.LabSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cancellation and resource-cleanup tests (DoD §154.9, #203).
 */
class JupyterKernelCancellationTest {

    private static final byte[] KEY = "cancel-test-key".getBytes(StandardCharsets.US_ASCII);

    @Test
    @Timeout(45)
    void clientSeesBothChannelsBeforeReleasingTheCell() throws Exception {
        try (var kernel = new JupyterKernel(LabSession.create(), KEY, -1, -1, -1);
             var gate = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            kernel.start();
            gate.setSoTimeout(15000);
            try (var client = new JupyterConformanceClient(kernel, KEY)) {
                String code = "{ try (var s = new java.net.Socket(\"127.0.0.1\", " + gate.getLocalPort()
                        + ")) { System.out.print(\"α\"); System.out.flush(); System.err.print(\"β\");"
                        + " System.err.flush(); s.getInputStream().read(); System.out.print(\"γ\"); } }";
                client.submitShell("execute_request", "{\"code\":" + WireMessage.quoteValue(code) + "}");
                var seen = new java.util.ArrayList<WireMessage>();
                try (var release = gate.accept()) {
                    for (int n = 0; n < 8; n++) {
                        var batch = client.drainIopub(1, 3000);
                        assertFalse(batch.isEmpty(), "No live output while the cell was blocked");
                        seen.addAll(batch);
                        if (batch.get(0).content().contains("β") && batch.get(0).messageType().equals("stream")) break;
                    }
                    assertEquals(java.util.List.of("stdout:α", "stderr:β"), streamTexts(seen));
                    assertFalse(seen.stream().anyMatch(m -> m.content().contains("\"idle\"")));
                    release.getOutputStream().write(1);
                }
                WireMessage reply = client.receiveShellWithTimeout(8000);
                assertNotNull(reply);
                seen.addAll(client.drainIopub(8, 500));
                assertEquals(java.util.List.of("stdout:α", "stderr:β", "stdout:γ"), streamTexts(seen));
                assertTrue(seen.stream().allMatch(m -> reply.parentMessageId().equals(m.parentMessageId())));
                assertTrue(seen.get(seen.size() - 1).content().contains("\"idle\""));
                client.sendShell("execute_request",
                        "{\"code\":\"System.out.print(42); System.err.print(7);\",\"silent\":true}");
                assertTrue(streamTexts(client.drainIopub(8, 400)).isEmpty());
            }
        }
    }

    private static java.util.List<String> streamTexts(java.util.List<WireMessage> messages) {
        return messages.stream().filter(m -> m.messageType().equals("stream"))
                .map(m -> WireMessage.object(m.content()))
                .map(json -> json.path("name").asText() + ":" + json.path("text").asText()).toList();
    }

    @Test
    @Timeout(value = 45, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void midExecutionInterruptCancelsSnippetAndCleanupLeavesNoLeakedThreads() throws Exception {
        LabSession session = LabSession.create();
        JupyterKernel kernel = new JupyterKernel(session, KEY, -1, -1, -1);
        kernel.start();
        assertTrue(kernel.isRunning());

        try (JupyterConformanceClient client = new JupyterConformanceClient(kernel, KEY);
             var marker = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            marker.setSoTimeout(15_000);
            String code = "{ try (var s = new java.net.Socket(\"127.0.0.1\", " + marker.getLocalPort()
                    + ")) { System.out.print(123); System.out.flush(); Thread.sleep(30000); } }";
            client.submitShell("execute_request", "{\"code\":" + WireMessage.quoteValue(code) + "}");
            try (var signal = marker.accept()) {
                assertTrue(signal.isConnected());
            }
            assertEquals(java.util.List.of("stdout:123"), streamTexts(client.drainIopub(3, 3000)));
            WireMessage interruptReply = client.sendControl("interrupt_request", "{}");
            assertNotNull(interruptReply);
            assertTrue(interruptReply.content().contains("\"status\":\"ok\""));

            // Pending execution must finish promptly after interrupt
            WireMessage execReply = client.receiveShellWithTimeout(8_000);
            assertNotNull(execReply);
            assertTrue(execReply.content().contains("KeyboardInterrupt"), execReply.content());
            assertTrue(client.sendShell("execute_request", "{\"code\":\"40+2\"}")
                    .content().contains("\"status\":\"ok\""));
        } finally {

            kernel.close();
            // Idempotent second close must not throw
            kernel.close();
        }

        assertFalse(kernel.isRunning());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, kernel::start);
        try (var context = new org.zeromq.ZContext()) {
            for (int port : new int[]{kernel.heartbeatPort(), kernel.shellPort(), kernel.iopubPort(),
                    kernel.stdinPort(), kernel.controlPort()}) {
                assertTrue(context.createSocket(org.zeromq.SocketType.ROUTER).bind("tcp://127.0.0.1:" + port));
            }
        }
        assertTrue(session.isClosed());

        // Verify no cortexj-kernel-* worker threads remain alive
        long leaked = Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.getName().startsWith("cortexj-kernel-") && t.isAlive())
                .count();
        assertEqualsZero(leaked);
    }

    @Test
    void clientDisconnectMidSessionDoesNotBreakKernel() throws Exception {
        try (LabSession session = LabSession.create();
             JupyterKernel kernel = new JupyterKernel(session, KEY, -1, -1, -1)) {
            kernel.start();
            // Connect and immediately drop client
            try (JupyterConformanceClient transientClient = new JupyterConformanceClient(kernel, KEY)) {
                transientClient.submitShell("execute_request", "{\"code\":\"System.out.print(123); Thread.sleep(800); System.err.print(456);\"}");
                assertTrue(transientClient.drainIopub(1, 3000).stream()
                        .anyMatch(m -> m.content().contains("busy")));
            }
            // Fresh client can still execute cleanly
            try (JupyterConformanceClient client2 = new JupyterConformanceClient(kernel, KEY)) {
                WireMessage reply = client2.sendShell("execute_request", "{\"code\":\"7 + 8\",\"silent\":false}");
                assertNotNull(reply);
                assertTrue(reply.content().contains("\"status\":\"ok\""));
            }
        }
    }

    private static void assertEqualsZero(long count) {
        if (count != 0) {
            throw new AssertionError("Expected 0 leaked cortexj-kernel-* threads, found " + count);
        }
    }
}
