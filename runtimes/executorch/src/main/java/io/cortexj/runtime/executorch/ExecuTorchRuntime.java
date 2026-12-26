package io.cortexj.runtime.executorch;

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
import io.cortexj.stream.internal.ModelOperations;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Collections;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public final class ExecuTorchRuntime implements ModelRuntime {

    private final RuntimeId runtimeId;
    private final ExecuTorchRunner runner;
    private final ExecutorService executor;
    private final boolean ownsExecutor;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Set<ExecuTorchModel> models = Collections.newSetFromMap(
            new ConcurrentHashMap<ExecuTorchModel, Boolean>());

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
        ExecuTorchModel model = new ExecuTorchModel(label, request.artifactPath(), tokenizerPath);
        synchronized (models) {
            if (!closed.get()) {
                models.add(model);
                return model;
            }
        }
        model.close();
        throw new ModelLoadException(ErrorCode.LOAD_FAILED,
                "Runtime closed while opening model", "Open a new runtime session.");
    }

    @Override
    public void close() {
        ExecuTorchModel[] snapshot;
        synchronized (models) {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            snapshot = models.toArray(new ExecuTorchModel[0]);
            models.clear();
        }
        for (ExecuTorchModel model : snapshot) {
            model.close();
        }
        if (ownsExecutor) {
            executor.shutdownNow();
        }
    }

    final class ExecuTorchModel implements RuntimeModel, TextGenerationCapability {

        private final String modelId;
        private final Path modelPath;
        private final String tokenizerPath;
        private final ModelOperations operations = new ModelOperations();
        private final AtomicBoolean modelClosed = new AtomicBoolean(false);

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
            return operations.submit(executor, () -> execute(request));
        }

        @Override
        public GenerationResponse generate(GenerationRequest request) {
            requireOpen("generate");
            try (ModelOperations.Call call = operations.begin()) {
                String text = call.generate(cancelled -> runner.run(modelPath, tokenizerPath, request, null, cancelled));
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
            return operations.stream(executor, (publisher, call) -> {
                call.generate(cancelled -> runner.run(modelPath, tokenizerPath, request, text -> {
                    if (!cancelled.get() && text != null && !text.isEmpty()) {
                        publisher.publish(text);
                    }
                }, cancelled));
                if (!call.isCancelled()) {
                    publisher.complete(FinishReason.STOP, -1L, -1L);
                }
            });
        }

        private void requireOpen(String op) {
            if (modelClosed.get() || closed.get()) {
                throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                        "Cannot call " + op + " on a closed ExecuTorch model", "Reload the model first.");
            }
        }

        @Override
        public void close() {
            if (modelClosed.compareAndSet(false, true)) {
                models.remove(this);
                operations.close(null);
            }
        }
    }
}
