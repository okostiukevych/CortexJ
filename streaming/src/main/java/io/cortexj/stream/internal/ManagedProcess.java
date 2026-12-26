package io.cortexj.stream.internal;

import io.cortexj.spi.platform.PlatformModule;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/** One deadline for the entire child lifetime, including a blocked stdout read. */
public final class ManagedProcess {
    private ManagedProcess() {
    }

    public interface Decoder {
        String read(Reader reader) throws IOException;
    }

    public static void drainDiagnostics(InputStream diagnostics) {
        PlatformModule.daemonThreadFactory("cortexj-native-stderr").newThread(() -> {
            try (InputStream errors = diagnostics) {
                byte[] buffer = new byte[8192];
                while (errors.read(buffer) != -1) {
                    // Discard diagnostics without retaining model input or filling the pipe.
                }
            } catch (IOException ignored) {
                // The process may be terminated concurrently.
            }
        }).start();
    }

    public static String run(List<String> command, AtomicBoolean cancelled, Decoder decoder,
                             long timeoutMillis) throws IOException {
        if (cancelled.get()) {
            throw new IOException("Inference cancelled before process launch");
        }
        long start = System.nanoTime();
        Process child = new ProcessBuilder(command).start();
        FutureTask<String> output = new FutureTask<String>(() -> {
            try (Reader reader = new InputStreamReader(child.getInputStream(), StandardCharsets.UTF_8)) {
                return decoder.read(reader);
            }
        });
        try {
            child.getOutputStream().close();
            drainDiagnostics(child.getErrorStream());
            PlatformModule.daemonThreadFactory("cortexj-native-stdout").newThread(output).start();
            while (!cancelled.get()) {
                if (System.nanoTime() - start >= TimeUnit.MILLISECONDS.toNanos(timeoutMillis)) {
                    throw new IOException("Inference process timed out");
                }
                try {
                    String text = output.get(50, TimeUnit.MILLISECONDS);
                    if (!child.waitFor(50, TimeUnit.MILLISECONDS)) {
                        continue;
                    }
                    if (child.exitValue() != 0) {
                        throw new IOException("Inference process exited with code " + child.exitValue());
                    }
                    return text;
                } catch (TimeoutException pending) {
                    // Recheck cancellation even if the child has not emitted its first byte.
                }
            }
            throw new IOException("Inference process cancelled");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted waiting for inference process", e);
        } catch (ExecutionException e) {
            throw new IOException("Invalid inference output: " + e.getCause().getMessage(), e.getCause());
        } finally {
            output.cancel(true);
            if (child.isAlive()) {
                child.destroyForcibly();
                try {
                    child.waitFor(2, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }
}
