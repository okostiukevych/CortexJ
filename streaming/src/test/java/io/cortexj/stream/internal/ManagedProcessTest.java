package io.cortexj.stream.internal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class ManagedProcessTest {
    @TempDir Path dir;

    public static class Child {
        public static void main(String[] args) throws Exception {
            if ("stderr".equals(args[0])) {
                System.err.write(new byte[1024 * 1024]);
                System.out.println("ok");
            } else {
                Files.createFile(new File(args[1]).toPath());
                Thread.sleep(20000);
            }
        }
    }

    private List<String> command(String mode) throws Exception {
        String classes = new File(Child.class.getProtectionDomain().getCodeSource().getLocation().toURI()).getPath();
        return Arrays.asList(new File(System.getProperty("java.home"), "bin/java").getPath(),
                "-cp", classes, Child.class.getName(), mode, dir.resolve("ready").toString());
    }

    @Test
    void largeStderrDoesNotBlockStdout() throws Exception {
        assertEquals("ok", ManagedProcess.run(command("stderr"), new AtomicBoolean(),
                StreamFrames::readLine, 10000));
    }

    @Test
    void deadlineIncludesWaitingForFirstOutput() {
        IOException error = assertThrows(IOException.class, () ->
                ManagedProcess.run(command("silent"), new AtomicBoolean(), StreamFrames::readLine, 400));
        assertTrue(error.getMessage().contains("timed out"));
    }

    @Test
    void cancelStopsSilentChildBeforeItsDeadline() throws Exception {
        AtomicBoolean cancelled = new AtomicBoolean();
        List<String> cmd = command("silent");
        CompletableFuture<String> call = CompletableFuture.supplyAsync(() -> {
            try {
                return ManagedProcess.run(cmd, cancelled, StreamFrames::readLine, 15000);
            } catch (IOException e) {
                return e.getMessage();
            }
        });
        try {
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            while (!Files.exists(dir.resolve("ready")) && System.nanoTime() < end && !call.isDone()) {
                Thread.sleep(20);
            }
            assertTrue(Files.exists(dir.resolve("ready")));
        } finally {
            cancelled.set(true);
        }
        assertTrue(call.get(4, TimeUnit.SECONDS).contains("cancelled"));
    }
}
