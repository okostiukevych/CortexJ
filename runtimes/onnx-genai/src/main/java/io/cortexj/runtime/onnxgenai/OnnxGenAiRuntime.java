package io.cortexj.runtime.onnxgenai;

import io.cortexj.ErrorCode;
import io.cortexj.error.InferenceException;
import io.cortexj.error.ModelLoadException;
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
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public final class OnnxGenAiRuntime implements ModelRuntime {

    private final RuntimeId runtimeId;
    private final OnnxGenAiBackend backend;
    private final ExecutorService executor;
    private final boolean ownsExecutor;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Set<OnnxGenAiModel> models = Collections.newSetFromMap(
            new ConcurrentHashMap<OnnxGenAiModel, Boolean>());

    OnnxGenAiRuntime(RuntimeId runtimeId, OnnxGenAiBackend backend, ExecutorService executor) {
        this.runtimeId = runtimeId;
        this.backend = backend;
        this.ownsExecutor = executor == null;
        this.executor = executor != null ? executor
                : new ThreadPoolExecutor(2, 4, 60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(32),
                PlatformModule.daemonThreadFactory("cortexj-onnx-genai"),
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
                    "ONNX GenAI runtime is already closed", "Open a new runtime session.");
        }
        Path modelDir = request.artifactPath();
        if (modelDir == null || !java.nio.file.Files.exists(modelDir)) {
            throw new ModelLoadException(ErrorCode.LOAD_FAILED,
                    "ONNX Runtime GenAI artifact does not exist: " + modelDir,
                    "Provide an existing local ONNX Runtime GenAI model directory or file.");
        }
        if (modelDir.toFile().isFile() && modelDir.getParent() != null) {
            modelDir = modelDir.getParent();
        }
        try {
            OnnxGenAiBackend.Session session = backend.openSession(modelDir);
            String label = request.model() == null ? "onnx-genai" : request.model().canonicalId();
            OnnxGenAiModel model = new OnnxGenAiModel(label, session);
            models.add(model);
            return model;
        } catch (IOException e) {
            throw new ModelLoadException(ErrorCode.LOAD_FAILED,
                    "Failed to open ONNX Runtime GenAI model: " + e.getMessage(), e);
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        for (OnnxGenAiModel m : models) {
            m.close();
        }
        models.clear();
        if (ownsExecutor) {
            executor.shutdownNow();
        }
    }

    final class OnnxGenAiModel implements RuntimeModel, TextGenerationCapability {

        private final String modelId;
        private final OnnxGenAiBackend.Session session;
        private final AtomicBoolean modelClosed = new AtomicBoolean(false);

        OnnxGenAiModel(String modelId, OnnxGenAiBackend.Session session) {
            this.modelId = modelId;
            this.session = session;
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
                        "ONNX GenAI executor saturated", saturated));
                return failed;
            }
        }

        @Override
        public GenerationResponse generate(GenerationRequest request) {
            requireOpen("generate");
            try {
                String text = session.generate(request, null, new AtomicBoolean(false));
                return new GenerationResponse(text == null ? "" : text, FinishReason.STOP, TokenUsage.unknown(),
                        Collections.singletonMap("onnxGenAiModel", modelId));
            } catch (IOException e) {
                throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                        "ONNX GenAI generation failed: " + e.getMessage(), e);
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
                            session.generate(request, new OnnxGenAiBackend.TokenSink() {
                                @Override
                                public void onToken(String text) {
                                    if (!cancelled.get() && !modelClosed.get() && text != null && !text.isEmpty()) {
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
                                        "ONNX GenAI stream failed: " + e.getMessage(), e));
                            }
                        }
                    }
                });
            } catch (RejectedExecutionException saturated) {
                publisher.fail(new InferenceException(ErrorCode.INFERENCE_STREAM_FAILED,
                        "ONNX GenAI stream rejected: executor saturated", saturated));
            }
            return publisher.stream();
        }

        private void requireOpen(String op) {
            if (modelClosed.get() || closed.get()) {
                throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                        "Cannot call " + op + " on a closed ONNX GenAI model", "Reload the model first.");
            }
        }

        @Override
        public void close() {
            if (!modelClosed.compareAndSet(false, true)) {
                return;
            }
            models.remove(this);
            try {
                session.close();
            } catch (IOException ignored) {
            }
        }
    }
}
