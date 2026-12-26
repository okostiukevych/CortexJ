package io.cortexj.core;

import io.cortexj.ErrorCode;
import io.cortexj.error.CortexJException;
import io.cortexj.error.InferenceException;
import io.cortexj.inference.InferenceRequest;
import io.cortexj.inference.GenerationRequest;
import io.cortexj.inference.GenerationResponse;
import io.cortexj.inference.TokenUsage;
import io.cortexj.inference.FinishReason;
import io.cortexj.model.ToolCall;
import java.util.Map;
import java.util.LinkedHashMap;
import io.cortexj.inference.InferenceResponse;
import io.cortexj.model.ModelCapabilities;
import io.cortexj.model.ModelDescriptor;
import io.cortexj.model.ModelHandle;
import io.cortexj.model.ModelLifecycleState;
import io.cortexj.model.TaskCapability;
import io.cortexj.planner.ExecutionCandidate;
import io.cortexj.planner.ExecutionPlan;
import io.cortexj.planner.PlanReason;
import io.cortexj.planner.ReasonCode;
import io.cortexj.spi.runtime.ModelRuntime;
import io.cortexj.spi.runtime.RuntimeModel;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

public final class DefaultModelHandle implements ModelHandle {

    private static final java.util.logging.Logger LOG =
            java.util.logging.Logger.getLogger(DefaultModelHandle.class.getName());

    private final ModelDescriptor descriptor;
    private final ExecutionPlan plan;
    private volatile RuntimeModel model;
    private volatile ModelRuntime runtime;
    private final DefaultCortexJ platform;
    private final ExecutionCandidate candidate;
    private final ReentrantReadWriteLock sessionLock = new ReentrantReadWriteLock();
    private final boolean serializeAccess;
    private volatile java.util.function.Consumer<DefaultModelHandle> closeCallback;
    private final Object lifecycleMonitor = new Object();
    private final Object inFlightMonitor = new Object();
    private final java.util.concurrent.atomic.AtomicInteger inFlightAsync =
            new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.Set<FirstTokenTimingStream> activeStreams =
            new java.util.concurrent.CopyOnWriteArraySet<FirstTokenTimingStream>();

    private final java.util.concurrent.atomic.AtomicReference<ModelLifecycleState> state =
            new java.util.concurrent.atomic.AtomicReference<ModelLifecycleState>(ModelLifecycleState.DISCOVERED);
    private volatile String fallbackNote;
    private volatile String degradedTokenizerNote;

    DefaultModelHandle(ModelDescriptor descriptor,
                       ExecutionPlan plan,
                       RuntimeModel model,
                       ModelRuntime runtime,
                       DefaultCortexJ platform,
                       ExecutionCandidate candidate) {
        this.descriptor = descriptor;
        this.plan = plan;
        this.model = model;
        this.runtime = runtime;
        this.platform = platform;
        this.candidate = candidate;
        io.cortexj.runtime.ThreadSafety safety = runtimeSupportDescriptor();
        this.serializeAccess = safety == io.cortexj.runtime.ThreadSafety.SESSION_SCOPED
                || safety == io.cortexj.runtime.ThreadSafety.SINGLE_THREADED;
    }

    void lifecycleTo(ModelLifecycleState next) {
        transitionTo(next);
    }

    void attach(RuntimeModel model, ModelRuntime runtime) {
        this.model = model;
        this.runtime = runtime;
        transitionTo(ModelLifecycleState.READY);
    }

    private io.cortexj.runtime.ThreadSafety runtimeSupportDescriptor() {
        for (io.cortexj.runtime.RuntimeDescriptor descriptor : platform.runtimes()) {
            if (descriptor.id().value().equals(candidate.runtimeId())) {
                return descriptor.threadSafety();
            }
        }
        return io.cortexj.runtime.ThreadSafety.SESSION_SCOPED;
    }

    private Lock callLock() {
        return serializeAccess ? sessionLock.writeLock() : sessionLock.readLock();
    }

    void markFallback(String fromRuntime, String toRuntime) {
        this.fallbackNote = "load fell back from " + fromRuntime + " to " + toRuntime;
    }

    /**
     * Audit 2026-10-10: a missing/unfetchable tokenizer.json used to
     * surface only as a load-time event while inference failed later with
     * an unrelated error. The note travels on the handle so the cause is
     * visible where the failure happens.
     */
    void markDegradedTokenizer(String note) {
        this.degradedTokenizerNote = note;
    }

    void onClose(java.util.function.Consumer<DefaultModelHandle> callback) {
        this.closeCallback = callback;
    }

    @Override
    public ModelDescriptor descriptor() {
        return descriptor;
    }

    @Override
    public ExecutionPlan plan() {
        return plan;
    }

    public String fallbackNote() {
        return fallbackNote;
    }

    public String degradedTokenizerNote() {
        return degradedTokenizerNote;
    }

    @Override
    public ModelCapabilities capabilities() {
        requireActive("capabilities");
        return model.capabilities();
    }

    @Override
    public <T> T capability(Class<T> capabilityType) {
        requireActive("capability");
        T capability = capabilityIfSupportedInternal(capabilityType);
        if (capability == null) {
            CortexJException failure = new InferenceException("CORTEXJ-INFER-9004",
                    "Runtime '" + candidate.runtimeId() + "' does not provide capability "
                            + capabilityType.getSimpleName() + " for this model.",
                    "Pick a different runtime via ExecutionRequest.requiredRuntime.");
            failure.detail("runtime", candidate.runtimeId());
            failure.detail("capability", capabilityType.getName());
            throw failure;
        }
        return capability;
    }

    @Override
    public <T> Optional<T> capabilityIfSupported(Class<T> capabilityType) {
        requireActive("capabilityIfSupported");
        return Optional.ofNullable(capabilityIfSupportedInternal(capabilityType));
    }

    @SuppressWarnings("unchecked")
    private <T> T capabilityIfSupportedInternal(Class<T> capabilityType) {
        if (capabilityType == io.cortexj.inference.TextGenerationCapability.class
                && model instanceof io.cortexj.inference.TextGenerationCapability) {
            return capabilityType.cast(new InstrumentedGeneration(
                    (io.cortexj.inference.TextGenerationCapability) model));
        }
        if (capabilityType == io.cortexj.inference.EmbeddingCapability.class
                && model instanceof io.cortexj.inference.EmbeddingCapability) {
            return capabilityType.cast(new InstrumentedEmbedding(
                    (io.cortexj.inference.EmbeddingCapability) model));
        }
        if (capabilityType.isInstance(model)) {
            if (capabilityType.isInterface()) {
                return capabilityType.cast(java.lang.reflect.Proxy.newProxyInstance(
                        capabilityType.getClassLoader(),
                        new Class<?>[] { capabilityType },
                        new java.lang.reflect.InvocationHandler() {
                            @Override
                            public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args)
                                    throws Throwable {
                                if (method.getDeclaringClass() == Object.class) {
                                    return method.invoke(model, args);
                                }
                                requireActive(method.getName());
                                Lock lock = callLock();
                                lock.lock();
                                try {
                                    awaitAsyncDrainIfSerialized();
                                    requireActive(method.getName());
                                    return method.invoke(model, args);
                                } catch (java.lang.reflect.InvocationTargetException wrapped) {
                                    throw wrapped.getTargetException();
                                } finally {
                                    lock.unlock();
                                }
                            }
                        }));
            }
            return capabilityType.cast(model);
        }
        return null;
    }

    private Map<String, String> inferenceAttributes(GenerationRequest request) {
        Map<String, String> attrs = new LinkedHashMap<>();
        attrs.put("runtime", candidate.runtimeId());
        attrs.put("device", candidate.device().name());
        attrs.put("model", descriptor.canonicalId());
        attrs.put("operation", request == null ? "embeddings" : request.isChat() ? "chat" : "text_completion");
        if (request != null) {
            if (request.experimentRunId() != null) attrs.put("experimentRunId", request.experimentRunId());
            if (request.evalCaseId() != null) attrs.put("evalCaseId", request.evalCaseId());
        }
        return attrs;
    }

    private static void addUsage(Map<String, String> attrs, TokenUsage usage, FinishReason finish) {
        if (usage != null && usage.inputTokens() >= 0) {
            attrs.put("inputTokens", String.valueOf(usage.inputTokens()));
        }
        if (finish != null) {
            attrs.put("finishReason", finish == FinishReason.TOOL_CALL ? "tool_calls"
                    : finish.name().toLowerCase(java.util.Locale.ROOT));
        }
    }

    // Tool calls are proposals, never evidence that a tool was executed.
    private static void addTools(Map<String, String> attrs, java.util.List<ToolCall> calls) {
        int index = 0;
        for (ToolCall call : calls) {
            if (call == null) continue;
            while (attrs.containsKey("toolName." + index)) index++;
            attrs.put("toolName." + index, call.name());
            attrs.put("toolCallId." + index, call.id());
            index++;
        }
    }

    private void publishInferenceCompleted(long startNanos, String detail, GenerationRequest request,
                                           GenerationResponse response) {
        long durationMillis = (System.nanoTime() - startNanos) / 1_000_000L;
        Map<String, String> attributes = inferenceAttributes(request);
        Long outputTokens = null;
        if (response != null) {
            addUsage(attributes, response.usage(), response.finishReason());
            addTools(attributes, response.toolCalls());
            if (response.usage().outputTokens() >= 0) outputTokens = response.usage().outputTokens();
        }
        attributes.put("durationMillis", String.valueOf(durationMillis));
        if (detail != null) {
            attributes.put("detail", detail);
        }
        if (outputTokens != null) {
            attributes.put("outputTokens", String.valueOf(outputTokens));
            if (durationMillis > 0 && outputTokens > 0) {
                attributes.put("tokensPerSecond",
                        String.format(java.util.Locale.ROOT, "%.1f",
                                outputTokens * 1000.0 / durationMillis));
            }
        }
        platform.events().publish(io.cortexj.observability.PlatformEvent.Type.INFERENCE_COMPLETED,
                io.cortexj.observability.PlatformEvent.Level.INFO,
                "inference completed via " + candidate.runtimeId(), attributes);
    }

    private final class InstrumentedGeneration implements io.cortexj.inference.TextGenerationCapability {

        private final io.cortexj.inference.TextGenerationCapability delegate;

        InstrumentedGeneration(io.cortexj.inference.TextGenerationCapability delegate) {
            this.delegate = delegate;
        }

        @Override
        public io.cortexj.inference.GenerationResponse generate(io.cortexj.inference.GenerationRequest request) {
            requireActive("generate");
            Lock lock = callLock();
            lock.lock();
            try {
                awaitAsyncDrainIfSerialized();
                requireActive("generate");
                return generateAndInstrument(request);
            } finally {
                lock.unlock();
            }
        }

        private io.cortexj.inference.GenerationResponse generateAndInstrument(
                io.cortexj.inference.GenerationRequest request) {
            long start = System.nanoTime();
            io.cortexj.inference.GenerationResponse response = delegate.generate(request);
            publishInferenceCompleted(start, "generate", request, response);
            return response;
        }

        @Override
        public io.cortexj.stream.TokenStream stream(io.cortexj.inference.GenerationRequest request) {
            requireActive("stream");
            Lock lock = callLock();
            lock.lock();
            try {
                awaitAsyncDrainIfSerialized();
                requireActive("stream");
                return streamAndInstrument(request);
            } finally {
                lock.unlock();
            }
        }

        private io.cortexj.stream.TokenStream streamAndInstrument(
                io.cortexj.inference.GenerationRequest request) {
            long startedNanos = System.nanoTime();
            Runnable lease = acquireAsyncLease("stream");
            try {
                io.cortexj.stream.TokenStream upstream = delegate.stream(request);
                FirstTokenTimingStream wrapped = new FirstTokenTimingStream(upstream, startedNanos, lease, inferenceAttributes(request));
                // Registration and beginClose share a monitor. Either close sees
                // this stream, or the creator owns cleanup of the late result.
                synchronized (inFlightMonitor) {
                    if (state.get() != ModelLifecycleState.CLOSING) {
                        activeStreams.add(wrapped);
                        return wrapped;
                    }
                }
                // Never invoke provider code while holding the lease monitor.
                upstream.close();
                throw new InferenceException(ErrorCode.INFERENCE_CANCELLED,
                        "Model handle closed while creating the stream.");
            } catch (Throwable failure) {
                lease.run();
                if (failure instanceof RuntimeException) {
                    throw (RuntimeException) failure;
                }
                if (failure instanceof Error) {
                    throw (Error) failure;
                }
                throw new RuntimeException(failure);
            }
        }
    }

    private final class FirstTokenTimingStream implements io.cortexj.stream.TokenStream {

        private final io.cortexj.stream.TokenStream upstream;
        private final long startedNanos;
        private final Runnable lease;
        private final java.util.concurrent.atomic.AtomicLong tokensSeen =
                new java.util.concurrent.atomic.AtomicLong();
        private volatile Long firstTokenMillis;
        private final Map<String, String> metadata;

        FirstTokenTimingStream(io.cortexj.stream.TokenStream upstream, long startedNanos, Runnable lease,
                               Map<String, String> metadata) {
            this.metadata = metadata;
            this.upstream = upstream;
            this.startedNanos = startedNanos;
            this.lease = lease;
        }

        private void releaseLease() {
            activeStreams.remove(this);
            lease.run();
        }

        @Override
        public io.cortexj.stream.StreamSubscription subscribe(final io.cortexj.stream.TokenConsumer consumer) {
            final io.cortexj.stream.StreamSubscription subscription;
            try {
                subscription = upstream.subscribe(new io.cortexj.stream.TokenConsumer() {
                    @Override
                    public void onToken(io.cortexj.stream.Token token) {
                        long count = tokensSeen.incrementAndGet();
                        if (count == 1) {
                            firstTokenMillis = Long.valueOf(
                                    (System.nanoTime() - startedNanos) / 1_000_000L);
                            publishFirstToken(firstTokenMillis.longValue());
                        }
                        consumer.onToken(token);
                    }

                    @Override
                    public void onToolCalls(java.util.List<io.cortexj.model.ToolCall> toolCalls) {
                        if (toolCalls != null) addTools(metadata, toolCalls);
                        consumer.onToolCalls(toolCalls);
                    }

                    @Override
                    public void onComplete(io.cortexj.stream.StreamCompletion completion) {
                        // Event listeners and consumers may synchronously start
                        // the next request on this serialized session.
                        releaseLease();
                        long durationMillis = (System.nanoTime() - startedNanos) / 1_000_000L;
                        Map<String, String> attributes = new LinkedHashMap<>(metadata);
                        long outputTokens = tokensSeen.get();
                        if (completion != null) {
                            addUsage(attributes, completion.usage(), completion.finishReason());
                            if (completion.usage().outputTokens() >= 0) {
                                outputTokens = completion.usage().outputTokens();
                            }
                        }
                        attributes.put("durationMillis", String.valueOf(durationMillis));
                        attributes.put("outputTokens", String.valueOf(outputTokens));
                        // audit 2026-10-08: never publish the string "null" - an
                        // empty stream has no first token, and the listener must
                        // not choke the whole INFERENCE_COMPLETED event on it
                        if (firstTokenMillis != null) {
                            attributes.put("firstTokenMillis", String.valueOf(firstTokenMillis));
                            attributes.put("firstTokenReported", "true");
                        }
                        if (durationMillis > 0 && outputTokens > 0) {
                            attributes.put("tokensPerSecond", String.format(java.util.Locale.ROOT,
                                    "%.1f", outputTokens * 1000.0 / durationMillis));
                        }
                        platform.events().publish(io.cortexj.observability.PlatformEvent.Type.INFERENCE_COMPLETED,
                                io.cortexj.observability.PlatformEvent.Level.INFO,
                                "stream completed via " + candidate.runtimeId(), attributes);
                        consumer.onComplete(completion);
                    }

                    @Override
                    public void onError(io.cortexj.error.CortexJException error) {
                        releaseLease();
                        consumer.onError(error);
                    }
                });
            } catch (Throwable failure) {
                releaseLease();
                if (failure instanceof RuntimeException) {
                    throw (RuntimeException) failure;
                }
                if (failure instanceof Error) {
                    throw (Error) failure;
                }
                throw new RuntimeException(failure);
            }
            return new io.cortexj.stream.StreamSubscription() {
                @Override
                public void cancel() {
                    try {
                        subscription.cancel();
                    } finally {
                        releaseLease();
                    }
                }

                @Override
                public boolean isCancelled() {
                    return subscription.isCancelled();
                }
            };
        }

        @Override
        public void close() {
            try {
                upstream.close();
            } finally {
                releaseLease();
            }
        }

        private void publishFirstToken(long millis) {
            Map<String, String> attributes = new LinkedHashMap<>(metadata);
            attributes.put("firstTokenMillis", String.valueOf(millis));
            platform.events().publish(io.cortexj.observability.PlatformEvent.Type.INFERENCE_FIRST_TOKEN,
                    io.cortexj.observability.PlatformEvent.Level.INFO,
                    "first token after " + millis + " ms", attributes);
        }
    }

    private final class InstrumentedEmbedding implements io.cortexj.inference.EmbeddingCapability {

        private final io.cortexj.inference.EmbeddingCapability delegate;

        InstrumentedEmbedding(io.cortexj.inference.EmbeddingCapability delegate) {
            this.delegate = delegate;
        }

        @Override
        public io.cortexj.inference.EmbeddingResponse embed(io.cortexj.inference.EmbeddingRequest request) {
            requireActive("embed");
            Lock lock = callLock();
            lock.lock();
            try {
                awaitAsyncDrainIfSerialized();
                requireActive("embed");
                return embedAndInstrument(request);
            } finally {
                lock.unlock();
            }
        }

        private io.cortexj.inference.EmbeddingResponse embedAndInstrument(
                io.cortexj.inference.EmbeddingRequest request) {
            long start = System.nanoTime();
            io.cortexj.inference.EmbeddingResponse response = delegate.embed(request);
            publishInferenceCompleted(start,
                    response == null ? null : "embed:" + response.vectors().size(), null, null);
            return response;
        }
    }

    @Override
    public boolean supports(TaskCapability task) {
        requireActive("supports");
        return model.capabilities().supports(task);
    }

    @Override
    public ModelLifecycleState state() {
        return state.get();
    }

    @Override
    public void waitForReady() throws InterruptedException {
        for (;;) {
            ModelLifecycleState current = state.get();
            if (current == ModelLifecycleState.READY || current == ModelLifecycleState.DEGRADED) {
                return;
            }
            if (current.isTerminal()) {
                throw new IllegalStateException("Model handle is already " + current);
            }
            synchronized (lifecycleMonitor) {
                if (state.get() == current) {
                    lifecycleMonitor.wait(50);
                }
            }
        }
    }

    @Override
    public boolean waitForReady(long timeoutMillis) throws InterruptedException {
        // audit 2026-10-08 (#153): monitor-based instead of the interface
        // polling default - wakes on notifyAll instead of 50 ms slices
        long deadline = System.currentTimeMillis() + Math.max(0L, timeoutMillis);
        for (;;) {
            ModelLifecycleState current = state.get();
            if (current == ModelLifecycleState.READY || current == ModelLifecycleState.DEGRADED) {
                return true;
            }
            if (current.isTerminal()) {
                throw new IllegalStateException("Model handle is already " + current);
            }
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0L) {
                return false;
            }
            synchronized (lifecycleMonitor) {
                if (state.get() == current) {
                    lifecycleMonitor.wait(Math.min(50L, remaining));
                }
            }
        }
    }

    public InferenceResponse execute(InferenceRequest request) {
        requireActive("execute");
        Lock lock = callLock();
        long waitStartedNanos = serializeAccess ? System.nanoTime() : 0L;
        lock.lock();
        long queueWaitMillis = serializeAccess ? (System.nanoTime() - waitStartedNanos) / 1_000_000L : 0L;
        try {
            awaitAsyncDrainIfSerialized();
            if (queueWaitMillis > 0) {
                publishQueueWait(queueWaitMillis);
            }
            requireActive("execute");
            return model.execute(request);
        } finally {
            lock.unlock();
        }
    }

    private void publishQueueWait(long queueWaitMillis) {
        java.util.Map<String, String> attributes = new java.util.LinkedHashMap<String, String>();
        attributes.put("runtime", candidate.runtimeId());
        attributes.put("model", descriptor.canonicalId());
        attributes.put("queueWaitMillis", String.valueOf(queueWaitMillis));
        platform.events().publish(io.cortexj.observability.PlatformEvent.Type.INFERENCE_COMPLETED,
                io.cortexj.observability.PlatformEvent.Level.INFO,
                "queued for " + queueWaitMillis + " ms before inference", attributes);
    }

    public CompletionStage<InferenceResponse> executeAsync(final InferenceRequest request) {
        requireActive("executeAsync");
        if (serializeAccess) {
            try {
                return CompletableFuture.supplyAsync(new java.util.function.Supplier<InferenceResponse>() {
                    @Override
                    public InferenceResponse get() {
                        return execute(request);
                    }
                }, platform.asyncExecutor());
            } catch (java.util.concurrent.RejectedExecutionException saturated) {
                CompletableFuture<InferenceResponse> rejected = new CompletableFuture<InferenceResponse>();
                rejected.completeExceptionally(new InferenceException(ErrorCode.INFERENCE_FAILED,
                        "Async inference rejected: the async executor queue is saturated "
                                + "(" + saturated.getMessage() + ").",
                        "Retry when in-flight async calls drain, or use the blocking execute()."));
                return rejected;
            }
        }
        Lock lock = callLock();
        lock.lock();
        try {
            requireActive("executeAsync");
            final Runnable lease = acquireAsyncLease("executeAsync");
            try {
                CompletionStage<InferenceResponse> stage = model.executeAsync(request);
                if (stage == null) {
                    lease.run();
                    return null;
                }
                stage.whenComplete(new java.util.function.BiConsumer<InferenceResponse, Throwable>() {
                    @Override
                    public void accept(InferenceResponse response, Throwable error) {
                        lease.run();
                    }
                });
                return stage;
            } catch (Throwable failure) {
                lease.run();
                if (failure instanceof RuntimeException) {
                    throw (RuntimeException) failure;
                }
                if (failure instanceof Error) {
                    throw (Error) failure;
                }
                throw new RuntimeException(failure);
            }
        } finally {
            lock.unlock();
        }
    }

    private Runnable acquireAsyncLease(String operation) {
        synchronized (inFlightMonitor) {
            requireActive(operation);
            inFlightAsync.incrementAndGet();
        }
        final java.util.concurrent.atomic.AtomicBoolean released =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        return new Runnable() {
            @Override
            public void run() {
                if (!released.compareAndSet(false, true)) {
                    return;
                }
                synchronized (inFlightMonitor) {
                    if (inFlightAsync.decrementAndGet() <= 0) {
                        inFlightMonitor.notifyAll();
                    }
                }
            }
        };
    }

    private void awaitAsyncDrainIfSerialized() {
        if (!serializeAccess) {
            return;
        }
        awaitAsyncDrain();
    }

    private void awaitAsyncDrain() {
        boolean interrupted = false;
        synchronized (inFlightMonitor) {
            while (inFlightAsync.get() > 0) {
                try {
                    inFlightMonitor.wait(50L);
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void transitionTo(ModelLifecycleState next) {
        for (;;) {
            ModelLifecycleState current = state.get();
            if (!current.canTransitionTo(next)) {
                throw new IllegalStateException(
                        "Illegal model lifecycle transition " + current + " -> " + next);
            }
            if (state.compareAndSet(current, next)) {
                synchronized (lifecycleMonitor) {
                    lifecycleMonitor.notifyAll();
                }
                return;
            }
        }
    }

    private void requireActive(String operation) {
        ModelLifecycleState current = state.get();
        if (current == ModelLifecycleState.CLOSING || current.isTerminal()) {
            InferenceException failure = new InferenceException(io.cortexj.ErrorCode.INFERENCE_FAILED,
                    "Cannot " + operation + " on a model handle that is " + current,
                    "Create a new handle via CortexJ.models().load(...).");
            failure.detail("model", descriptor.canonicalId());
            throw failure;
        }
    }

    private boolean beginClose() {
        for (;;) {
            ModelLifecycleState current = state.get();
            if (current == ModelLifecycleState.CLOSING || current.isTerminal()) {
                return false;
            }
            if (state.compareAndSet(current, ModelLifecycleState.CLOSING)) {
                return true;
            }
        }
    }

    private void closeResources() {
        // audit 2026-10-07 (#147): an Error (not just a RuntimeException)
        // must not leave the handle stuck in CLOSING with its cache pin
        // held - best-effort close, then let close() finish the transition
        try {
            if (model != null) {
                model.close();
            }
        } catch (Throwable failure) {
            LOG.log(java.util.logging.Level.FINE,
                    "model close failed for " + descriptor.canonicalId() + "; continuing", failure);
        }
        try {
            if (runtime != null) {
                runtime.close();
            }
        } catch (Throwable failure) {
            LOG.log(java.util.logging.Level.FINE,
                    "runtime close failed for " + descriptor.canonicalId() + "; continuing", failure);
        }
    }

    @Override
    public void close() {
        synchronized (inFlightMonitor) {
            if (!beginClose()) {
                return;
            }
        }
        // Cancel any active streams so they stop promptly and release their
        // in-flight leases before draining and tearing down native resources.
        for (FirstTokenTimingStream stream : activeStreams) {
            try {
                stream.close();
            } catch (Throwable failure) {
                LOG.log(java.util.logging.Level.FINE,
                        "active stream close failed for " + descriptor.canonicalId() + "; continuing", failure);
            }
        }
        awaitAsyncDrain();
        // Hold the write lock while closing resources so both SESSION_SCOPED
        // (write lock) and CONCURRENT (read lock) in-flight calls drain first
        // before tearing down the underlying model/runtime.
        Lock writeLock = sessionLock.writeLock();
        writeLock.lock();
        try {
            closeResources();
        } finally {
            writeLock.unlock();
        }
        transitionTo(ModelLifecycleState.CLOSED);
        java.util.function.Consumer<DefaultModelHandle> callback = closeCallback;
        if (callback != null) {
            callback.accept(this);
        }
        platform.events().info(io.cortexj.observability.PlatformEvent.Type.PLATFORM_CLOSED,
                "model handle closed: " + descriptor.canonicalId());
    }
}
