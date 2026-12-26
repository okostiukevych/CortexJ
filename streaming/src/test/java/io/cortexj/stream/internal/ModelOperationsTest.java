package io.cortexj.stream.internal;

import io.cortexj.error.CortexJException;
import io.cortexj.stream.StreamCompletion;
import io.cortexj.stream.Token;
import io.cortexj.stream.TokenConsumer;
import io.cortexj.stream.TokenStream;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.StringReader;
import java.net.SocketTimeoutException;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class ModelOperationsTest {
    @Test
    void closingModelSettlesQueuedCallsEvenIfExecutorDropsThem() {
        ModelOperations operations = new ModelOperations();
        Queue<Runnable> queue = new ArrayDeque<>();
        AtomicBoolean ran = new AtomicBoolean();
        CompletableFuture<Boolean> future = operations.submit(queue::add, () -> ran.getAndSet(true))
                .toCompletableFuture();
        TokenStream stream = operations.stream(queue::add, (publisher, call) -> ran.set(true));
        CompletableFuture<CortexJException> error = new CompletableFuture<>();
        stream.subscribe(new TokenConsumer() {
            public void onToken(Token token) { fail("Unexpected token"); }
            public void onComplete(StreamCompletion result) { fail("Unexpected success"); }
            public void onError(CortexJException failure) { error.complete(failure); }
        });
        AtomicBoolean released = new AtomicBoolean();
        operations.close(() -> released.set(true));
        assertTrue(future.isCompletedExceptionally());
        assertNotNull(error.getNow(null));
        assertTrue(released.get());
        queue.forEach(Runnable::run);
        assertFalse(ran.get());
    }

    @Test
    void cancellingBeforeDispatchDoesNotStartWork() {
        ModelOperations operations = new ModelOperations();
        Queue<Runnable> queue = new ArrayDeque<>();
        AtomicBoolean ran = new AtomicBoolean();
        TokenStream stream = operations.stream(queue::add, (publisher, call) -> ran.set(true));
        stream.close();
        queue.remove().run();
        assertFalse(ran.get());
    }

    @Test
    void closeDoesNotFreeAnActiveSessionUntilItsLastCallReturns() {
        ModelOperations operations = new ModelOperations();
        AtomicBoolean released = new AtomicBoolean();
        try (ModelOperations.Call call = operations.begin()) {
            operations.close(() -> released.set(true));
            assertTrue(call.isCancelled());
            assertFalse(released.get());
            assertThrows(CortexJException.class, operations::begin);
        }
        assertTrue(released.get());
        operations.close(() -> fail("double release"));
    }

    @Test
    void frameSurvivesSocketPollingAndRejectsUnboundedLines() throws Exception {
        StringReader input = new StringReader("data: text\n") {
            private int reads;
            @Override public int read() throws IOException {
                if (++reads == 4) {
                    throw new SocketTimeoutException();
                }
                return super.read();
            }
        };
        assertEquals("data: text", StreamFrames.readLine(input));
        assertThrows(IOException.class, () ->
                StreamFrames.readLine(new StringReader(new String(new char[1024 * 1024 + 1]))));
    }
}
