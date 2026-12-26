package io.cortexj.stream.internal;

import io.cortexj.ErrorCode;
import io.cortexj.error.InferenceException;
import io.cortexj.spi.platform.PlatformModule;
import io.cortexj.stream.TokenStream;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/** Per-model admission and cancellation. Never run callbacks or native cleanup under the lock. */
public final class ModelOperations {
    private final Set<Call> calls = new HashSet<Call>();
    private boolean closed;
    private Runnable release;

    public interface Generation {
        String run(AtomicBoolean cancelled) throws IOException;
    }

    public interface StreamTask {
        void run(TokenStreamPublisher publisher, Call call) throws IOException;
    }

    public final class Call implements AutoCloseable {
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private final Runnable onAbort;
        private boolean running;
        private final AtomicReference<Runnable> disconnect = new AtomicReference<Runnable>();

        private Call(Runnable onAbort) {
            this.onAbort = onAbort;
        }

        public boolean isCancelled() {
            return cancelled.get();
        }

        public String generate(Generation generation) throws IOException {
            checkCancelled();
            String result = generation.run(cancelled);
            checkCancelled();
            return result;
        }

        public void attach(HttpURLConnection conn) throws IOException {
            disconnect.set(conn::disconnect);
            checkCancelled();
        }

        public void checkCancelled() throws IOException {
            if (cancelled.get()) {
                throw new IOException("Inference cancelled");
            }
        }

        private boolean start() {
            synchronized (ModelOperations.this) {
                if (closed || cancelled.get()) {
                    return false;
                }
                running = true;
                return true;
            }
        }

        private void cancel() {
            if (!cancelled.compareAndSet(false, true)) {
                return;
            }
            Runnable stop = disconnect.getAndSet(null);
            if (stop != null) {
                // disconnect() can block on the JDK response reader's monitor.
                PlatformModule.daemonThreadFactory("cortexj-disconnect").newThread(stop).start();
            }
            boolean queued;
            synchronized (ModelOperations.this) {
                queued = !running;
            }
            if (queued) {
                close();
            }
            if (onAbort != null) {
                onAbort.run();
            }
        }

        @Override
        public void close() {
            Runnable cleanup;
            synchronized (ModelOperations.this) {
                if (!calls.remove(this)) {
                    return;
                }
                cleanup = takeReleaseIfIdle();
            }
            Runnable stop = disconnect.getAndSet(null);
            if (stop != null) {
                stop.run();
            }
            if (cleanup != null) {
                cleanup.run();
            }
        }
    }

    private static InferenceException stopped() {
        return new InferenceException(ErrorCode.INFERENCE_CANCELLED,
                "Model was closed during inference", "Reload the model before retrying.");
    }

    private synchronized Call register(Runnable abort, boolean running) {
        if (closed) {
            throw stopped();
        }
        Call call = new Call(abort);
        call.running = running;
        calls.add(call);
        return call;
    }

    public Call begin() {
        return register(null, true);
    }

    public <T> CompletionStage<T> submit(Executor executor, Supplier<T> action) {
        CompletableFuture<T> future = new CompletableFuture<T>();
        Call call;
        try {
            call = register(() -> future.completeExceptionally(stopped()), false);
        } catch (InferenceException e) {
            future.completeExceptionally(e);
            return future;
        }
        try {
            executor.execute(() -> {
                try {
                    if (call.start() && !future.isDone()) {
                        future.complete(action.get());
                    }
                } catch (Throwable failure) {
                    future.completeExceptionally(failure);
                } finally {
                    call.close();
                }
            });
        } catch (RejectedExecutionException rejected) {
            call.close();
            future.completeExceptionally(new InferenceException(ErrorCode.INFERENCE_FAILED,
                    "Inference executor saturated", rejected));
        }
        return future;
    }

    public TokenStream stream(Executor executor, StreamTask task) {
        TokenStreamPublisher publisher = new TokenStreamPublisher();
        Call call = register(() -> publisher.fail(stopped()), false);
        publisher.onCancel(call::cancel);
        try {
            executor.execute(() -> {
                try {
                    if (call.start()) {
                        task.run(publisher, call);
                    }
                } catch (Exception failure) {
                    if (!call.cancelled.get()) {
                        publisher.fail(new InferenceException(ErrorCode.INFERENCE_STREAM_FAILED,
                                "Inference stream failed: " + failure.getMessage(), failure));
                    }
                } finally {
                    call.close();
                }
            });
        } catch (RejectedExecutionException rejected) {
            call.close();
            publisher.fail(new InferenceException(ErrorCode.INFERENCE_STREAM_FAILED,
                    "Stream executor saturated", rejected));
        }
        return publisher.stream();
    }

    private Runnable takeReleaseIfIdle() {
        if (!calls.isEmpty()) {
            return null;
        }
        Runnable cleanup = release;
        release = null;
        return cleanup;
    }

    /** Finalize JNI resources only after the last running call exits, including reentrant close. */
    public void close(Runnable afterDrain) {
        List<Call> pending;
        Runnable cleanup;
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            release = afterDrain;
            pending = new ArrayList<Call>(calls);
            cleanup = takeReleaseIfIdle();
        }
        for (Call call : pending) {
            call.cancel();
        }
        if (cleanup != null) {
            cleanup.run();
        }
    }
}
