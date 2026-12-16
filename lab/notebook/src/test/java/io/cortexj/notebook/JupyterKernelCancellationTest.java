package io.cortexj.notebook;

import io.cortexj.lab.LabSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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

        ExecutorService exec = Executors.newSingleThreadExecutor();
        try (JupyterConformanceClient client = new JupyterConformanceClient(kernel, KEY)) {
            // Start a long-running loop on shell in background
            Future<WireMessage> pending = exec.submit(() -> client.sendShell(
                    "execute_request",
                    "{\"code\":\"long s = 0; for (long i = 0; i < 10_000_000_000L; i++) { s += i; } s\",\"silent\":false}"));

            // Give the kernel time to enter JShell execution, then send interrupt_request
            Thread.sleep(300);
            WireMessage interruptReply = client.sendControl("interrupt_request", "{}");
            assertNotNull(interruptReply);
            assertTrue(interruptReply.content().contains("\"status\":\"ok\""));

            // Pending execution must finish promptly after interrupt
            WireMessage execReply = pending.get(5, TimeUnit.SECONDS);
            assertNotNull(execReply);
        } finally {
            exec.shutdownNow();
            kernel.close();
            // Idempotent second close must not throw
            kernel.close();
        }

        assertFalse(kernel.isRunning());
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
                transientClient.pingHeartbeat("hi".getBytes(StandardCharsets.UTF_8));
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
