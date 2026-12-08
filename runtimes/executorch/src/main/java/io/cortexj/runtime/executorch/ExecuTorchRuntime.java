package io.cortexj.runtime.executorch;

import io.cortexj.ErrorCode;
import io.cortexj.error.InferenceException;
import io.cortexj.inference.FinishReason;
import io.cortexj.inference.GenerationRequest;
import io.cortexj.inference.GenerationResponse;
import io.cortexj.inference.InferenceRequest;
import io.cortexj.inference.InferenceResponse;
import io.cortexj.inference.TextGenerationCapability;
import io.cortexj.inference.TokenUsage;
import io.cortexj.model.ModelCapabilities;
import io.cortexj.model.TaskCapability;
import io.cortexj.runtime.RuntimeId;
import io.cortexj.spi.platform.PlatformModule;
import io.cortexj.spi.runtime.ModelRuntime;
import io.cortexj.spi.runtime.RuntimeModel;
import io.cortexj.spi.runtime.RuntimeModelRequest;
import io.cortexj.stream.TokenStream;
import io.cortexj.stream.internal.TokenStreamPublisher;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Collections;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public final class ExecuTorchRuntime implements ModelRuntime {

    private final RuntimeId runtimeId;
    private final ExecuTorchRunner runner;
    private final ExecutorService executor;
    private final boolean ownsExecutor;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    ExecuTorchRuntime(RuntimeId runtimeId, ExecuTorchRunner runner, ExecutorService executor) {
        this.runtimeId = runtimeId;
        this.runner = runner;
        this.ownsExecutor = executor == null;
        this.executor = executor != null ? executor
                : new ThreadPoolExecutor(2, 4, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(32),
                PlatformModule.daemonThreadFactory("cortexj-executorch"),
                new ThreadPoolExecutor.AbortPolicy());
    }

    @Override
    public RuntimeId runtimeId() {
        return runtimeId;
    }

    @Override
    public RuntimeModel load(RuntimeModelRequest request) {
        if (closed.get()) {
            throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                    "ExecuTorch runtime is already closed", "Open a new runtime session.");
        }
        if (request.artifactPath() == null || !java.nio.file.Files.exists(request.artifactPath())) {
            throw new io.cortexj.error.ModelLoadException(ErrorCode.LOAD_FAILED,
                    "ExecuTorch model artifact does not exist: " + request.artifactPath(),
                    "Provide an existing .pte file.");
        }
        String label = request.model() == null ? "executorch-model" : request.model().canonicalId();
        Object tok = request.runtimeOptions().get("tokenizerPath");
        String tokenizerPath = tok instanceof String ? ((String) tok).trim() : null;
        return new ExecuTorchModel(label, request.artifactPath(), tokenizerPath);
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        if (ownsExecutor) {
            executor.shutdownNow();
        }
    }

    final class ExecuTorchModel implements RuntimeModel, TextGenerationCapability {

        private final String modelId;
        private final Path modelPath;
        private final String tokenizerPath;
        private volatile boolean modelClosed;

        ExecuTorchModel(String modelId, Path modelPath, String tokenizerPath) {
            this.modelId = modelId;
            this.modelPath = modelPath;
            this.tokenizerPath = tokenizerPath;
        }

        @Override
        public ModelCapabilities capabilities() {
            return ModelCapabilities.of(Collections.singleton(TaskCapability.TEXT_GENERATION), true, false, 4);
        }

        @Override
        public InferenceResponse execute(InferenceRequest request) {
            requireOpen("execute");
            GenerationResponse gen = generate(GenerationRequest.prompt(request.singleInput()));
            return InferenceResponse.single(gen.text());
        }

        @Override
        public CompletionStage<InferenceResponse> executeAsync(final InferenceRequest request) {
            try {
                return CompletableFuture.supplyAsync(new java.util.function.Supplier<InferenceResponse>() {
                    @Override
                    public InferenceResponse get() {
                        return execute(request);
                    }
                }, executor);
            } catch (RejectedExecutionException saturated) {
                CompletableFuture<InferenceResponse> failed = new CompletableFuture<InferenceResponse>();
                failed.completeExceptionally(new InferenceException(ErrorCode.INFERENCE_FAILED,
                        "ExecuTorch executor saturated", saturated));
                return failed;
            }
        }

        @Override
        public GenerationResponse generate(GenerationRequest request) {
            requireOpen("generate");
            try {
                String text = runner.run(modelPath, tokenizerPath, request, null, new AtomicBoolean(false));
                return new GenerationResponse(text == null ? "" : text, FinishReason.STOP, TokenUsage.unknown(),
                        Collections.singletonMap("executorchModel", modelId));
            } catch (IOException e) {
                throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                        "ExecuTorch generation failed: " + e.getMessage(), e);
            }
        }

        @Override
        public TokenStream stream(final GenerationRequest request) {
            requireOpen("stream");
            final TokenStreamPublisher publisher = new TokenStreamPublisher();
            final AtomicBoolean cancelled = new AtomicBoolean(false);
            publisher.onCancel(new Runnable() {
                @Override
                public void run() {
                    cancelled.set(true);
                }
            });
            try {
                executor.execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            runner.run(modelPath, tokenizerPath, request, new ExecuTorchRunner.TokenSink() {
                                @Override
                                public void onToken(String text) {
                                    if (!cancelled.get() && !modelClosed && text != null && !text.isEmpty()) {
                                        publisher.publish(text);
                                    }
                                }
                            }, cancelled);
                            if (!cancelled.get()) {
                                publisher.complete(FinishReason.STOP, -1L, -1L);
                            }
                        } catch (Exception e) {
                            if (!cancelled.get()) {
                                publisher.fail(new InferenceException(ErrorCode.INFERENCE_STREAM_FAILED,
                                        "ExecuTorch stream failed: " + e.getMessage(), e));
                            }
                        }
                    }
                });
            } catch (RejectedExecutionException saturated) {
                publisher.fail(new InferenceException(ErrorCode.INFERENCE_STREAM_FAILED,
                        "ExecuTorch stream rejected: executor saturated", saturated));
            }
            return publisher.stream();
        }

        private void requireOpen(String op) {
            if (modelClosed || closed.get()) {
                throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                        "Cannot call " + op + " on a closed ExecuTorch model", "Reload the model first.");
            }
        }

        @Override
        public void close() {
            modelClosed = true;
        }
    }
}
