package io.cortexj.notebook;

import io.cortexj.lab.LabSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cancellation and resource-cleanup tests (DoD §154.9, #203).
 */
class JupyterKernelCancellationTest {

    private static final byte[] KEY = "cancel-test-key".getBytes(StandardCharsets.US_ASCII);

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
                    + ")) { Thread.sleep(30000); } }";
            client.submitShell("execute_request", "{\"code\":" + WireMessage.quoteValue(code) + "}");
            try (var signal = marker.accept()) {
                assertTrue(signal.isConnected());
            }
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
                transientClient.submitShell("execute_request", "{\"code\":\"Thread.sleep(800);\"}");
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
