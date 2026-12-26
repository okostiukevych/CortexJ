package io.cortexj.core;

import io.cortexj.CortexJ;
import io.cortexj.ErrorCode;
import io.cortexj.error.CortexJException;
import io.cortexj.error.InferenceException;
import io.cortexj.inference.GenerationRequest;
import io.cortexj.inference.TextGenerationCapability;
import io.cortexj.model.ModelHandle;
import io.cortexj.model.ModelLifecycleState;
import io.cortexj.model.ModelReference;
import io.cortexj.stream.StreamCompletion;
import io.cortexj.stream.StreamSubscription;
import io.cortexj.stream.Token;
import io.cortexj.stream.TokenConsumer;
import io.cortexj.stream.TokenStream;
import io.cortexj.stream.TokenStreams;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

@Tag("concurrency")
class ModelHandleStreamLifecycleTest {
    private CortexJ platform(Supplier<TokenStream> streams) {
        return CortexJ.builder().repositoryProvider(new EndToEndLoadTest.FakeRepository())
                .runtimeProvider(new ModelHandleCloseRaceTest.CountingRuntimeProvider() {
                    @Override
                    ModelHandleCloseRaceTest.CountingRuntimeModel createModel() {
                        return new ModelHandleCloseRaceTest.CountingRuntimeModel() {
                            @Override
                            public TokenStream stream(GenerationRequest request) {
                                return streams.get();
                            }
                        };
                    }
                }).build();
    }

    @Test
    void closeRejectsAndClosesStreamCreatedAfterClosingBegan() throws Exception {
        CountDownLatch creating = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        AtomicInteger closes = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try (CortexJ platform = platform(() -> {
            creating.countDown();
            try {
                assertTrue(resume.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException interrupted) {
                throw new AssertionError(interrupted);
            }
            return new TokenStream() {
                public StreamSubscription subscribe(TokenConsumer consumer) {
                    throw new AssertionError("late stream must never be subscribed");
                }
                public void close() {
                    closes.incrementAndGet();
                }
            };
        }); ModelHandle handle = platform.models().load(ModelReference.of("e2e/test-model"))) {
            TextGenerationCapability generator = handle.capability(TextGenerationCapability.class);
            Future<TokenStream> creation = pool.submit(() -> generator.stream(GenerationRequest.prompt("first")));
            assertTrue(creating.await(5, TimeUnit.SECONDS));
            Future<?> closing = pool.submit(handle::close);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (handle.state() != ModelLifecycleState.CLOSING && System.nanoTime() < deadline) {
                Thread.sleep(1);
            }
            assertEquals(ModelLifecycleState.CLOSING, handle.state());
            resume.countDown();
            try (TokenStream unexpected = creation.get(5, TimeUnit.SECONDS)) {
                fail("stream escaped after close began");
            } catch (ExecutionException rejected) {
                assertTrue(rejected.getCause() instanceof InferenceException);
                assertEquals(ErrorCode.INFERENCE_CANCELLED, ((InferenceException) rejected.getCause()).code());
            }
            closing.get(5, TimeUnit.SECONDS);
            assertEquals(ModelLifecycleState.CLOSED, handle.state());
            assertEquals(1, closes.get());
        } finally {
            resume.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void onCompleteCanStartNextGeneration() throws Exception {
        checkTerminalReentry(false);
    }

    @Test
    void onErrorCanRetryGeneration() throws Exception {
        checkTerminalReentry(true);
    }

    private void checkTerminalReentry(boolean failStream) throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        InferenceException failure = new InferenceException(ErrorCode.INFERENCE_STREAM_FAILED, "test");
        try (CortexJ platform = platform(() -> failStream ? TokenStreams.failed(failure) : TokenStreams.single("ok"));
             ModelHandle handle = platform.models().load(ModelReference.of("e2e/test-model"));
             TokenStream stream = handle.capability(TextGenerationCapability.class)
                     .stream(GenerationRequest.prompt("first"))) {
            AtomicInteger terminals = new AtomicInteger();
            Future<?> subscription = pool.submit(() -> stream.subscribe(new TokenConsumer() {
                public void onToken(Token token) { }
                public void onComplete(StreamCompletion completion) {
                    assertFalse(failStream);
                    generateAgain();
                }
                public void onError(CortexJException error) {
                    assertSame(failure, error);
                    generateAgain();
                }
                private void generateAgain() {
                    assertEquals("ok: next", handle.generate(GenerationRequest.prompt("next")).text());
                    terminals.incrementAndGet();
                }
            }));
            subscription.get(5, TimeUnit.SECONDS);
            assertEquals(1, terminals.get());
        } finally {
            pool.shutdownNow();
        }
    }
}
