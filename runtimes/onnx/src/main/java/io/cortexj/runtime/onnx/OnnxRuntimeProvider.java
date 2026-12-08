package io.cortexj.runtime.onnx;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.OrtException;
import io.cortexj.ErrorCode;
import io.cortexj.error.InferenceException;
import io.cortexj.error.ModelLoadException;
import io.cortexj.inference.EmbeddingRequest;
import io.cortexj.inference.EmbeddingResponse;
import io.cortexj.inference.InferenceRequest;
import io.cortexj.inference.InferenceResponse;
import io.cortexj.inference.TokenUsage;
import io.cortexj.model.ArtifactFormat;
import io.cortexj.model.ModelCapabilities;
import io.cortexj.model.ModelDescriptor;
import io.cortexj.model.TaskCapability;
import io.cortexj.runtime.DeviceType;
import io.cortexj.runtime.RuntimeDescriptor;
import io.cortexj.runtime.RuntimeId;
import io.cortexj.spi.runtime.ModelRuntime;
import io.cortexj.spi.runtime.RuntimeEvaluationRequest;
import io.cortexj.spi.runtime.RuntimeModel;
import io.cortexj.spi.runtime.RuntimeModelRequest;
import io.cortexj.spi.runtime.RuntimeOpenRequest;
import io.cortexj.spi.runtime.RuntimeProbeContext;
import io.cortexj.spi.runtime.RuntimeProbeResult;
import io.cortexj.spi.runtime.RuntimeProvider;
import io.cortexj.spi.runtime.RuntimeSupport;

import java.nio.LongBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.logging.Logger;

public class OnnxRuntimeProvider implements RuntimeProvider {

    private static final Logger LOG = Logger.getLogger(OnnxRuntimeProvider.class.getName());

    private final RuntimeId id = RuntimeId.of("onnx");
    private final RuntimeDescriptor descriptor = RuntimeDescriptor.builder(id)
            .version("1.19")
            .format(ArtifactFormat.ONNX)
            .device(DeviceType.CPU)
            .task(TaskCapability.EMBEDDING)
            .task(TaskCapability.CLASSIFICATION)
            .minJavaFeatureVersion(8)
            .streamingSupported(false)
            .nativeRuntime(true)
            .threadSafety(io.cortexj.runtime.ThreadSafety.STATELESS)
            .maturity(RuntimeDescriptor.Maturity.STABLE)
            .metadata("engine", "Microsoft ONNX Runtime")
            .metadata("executionProvider", "CPU (GPU EP requires a CUDA-enabled onnxruntime build)")
            .build();

    private volatile OrtEnvironment environment;

    @Override
    public RuntimeId id() {
        return id;
    }

    @Override
    public RuntimeDescriptor descriptor() {
        return descriptor;
    }

    @Override
    public RuntimeProbeResult probe(RuntimeProbeContext context) {
        try {
            environment();
            return RuntimeProbeResult.available("ONNX Runtime native library loaded");
        } catch (Throwable e) {
            io.cortexj.error.RuntimeUnavailableException failure =
                    new io.cortexj.error.RuntimeUnavailableException(ErrorCode.RUNTIME_NOT_INSTALLED,
                            "ONNX Runtime native library is not available: " + e.getMessage(),
                            "Add the 'onnxruntime' dependency (bundled natives) or use another runtime provider.",
                            e);
            failure.detail("runtime", id.value());
            return RuntimeProbeResult.unavailable("ONNX Runtime native library could not be loaded", failure);
        }
    }

    OrtEnvironment environment() {
        OrtEnvironment current = environment;
        if (current == null) {
            synchronized (this) {
                current = environment;
                if (current == null) {
                    current = OrtEnvironment.getEnvironment();
                    environment = current;
                }
            }
        }
        return current;
    }

    private static void closeSessionQuietly(OrtSession session) {
        if (session != null) {
            try {
                session.close();
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    public RuntimeSupport evaluate(RuntimeEvaluationRequest request) {
        if (request.artifact() == null || request.artifact().format() != ArtifactFormat.ONNX) {
            return RuntimeSupport.unsupported(io.cortexj.planner.PlanReason.negative(
                    io.cortexj.planner.ReasonCode.FORMAT_UNSUPPORTED,
                    "onnx runtime only executes ONNX artifacts"));
        }
        return RuntimeSupport.full(DeviceType.CPU);
    }

    @Override
    public ModelRuntime open(RuntimeOpenRequest request) {
        environment();
        return new OnnxModelRuntime(environment(), request.executor());
    }

    final class OnnxModelRuntime implements ModelRuntime {

        private final OrtEnvironment env;
        private final java.util.concurrent.ExecutorService executor;

        OnnxModelRuntime(OrtEnvironment env, java.util.concurrent.ExecutorService executor) {
            this.env = env;
            this.executor = executor;
        }

        @Override
        public RuntimeId runtimeId() {
            return id;
        }

        @Override
        public RuntimeModel load(RuntimeModelRequest request) {
            Path modelPath = request.artifactPath();
            if (modelPath == null || !Files.isRegularFile(modelPath)) {
                ModelLoadException failure = new ModelLoadException(ErrorCode.LOAD_FAILED,
                        "ONNX artifact path is missing or does not exist: " + modelPath,
                        "Verify the artifact was downloaded or referenced correctly.");
                failure.detail("path", String.valueOf(modelPath));
                throw failure;
            }
            // created from the file path: no full heap copy of the model
            // (audit M-14 - a 1 GB ONNX model no longer doubles peak heap during load)
            OrtSession session = null;
            try (OrtSession.SessionOptions options = new OrtSession.SessionOptions()) {
                session = env.createSession(modelPath.toString(), options);
                io.cortexj.model.token.HfTokenizer.TokenEncoder tokenizer = loadTokenizer(modelPath);
                return new OnnxModel(session, tokenizer, firstInputName(session), executor);
            } catch (io.cortexj.error.CortexJException e) {
                closeQuietly(session);
                throw e;
            } catch (Exception e) {
                closeQuietly(session);
                ModelLoadException failure = new ModelLoadException(ErrorCode.LOAD_FAILED,
                        "Cannot create ONNX session from " + modelPath + ": " + e.getMessage(), e);
                failure.detail("path", modelPath.toString());
                throw failure;
            } catch (Throwable error) {
                // audit M-14: an Error escaping between session creation and the
                // model constructor must not leak the native OrtSession
                // (off-heap weights, invisible to GC)
                closeQuietly(session);
                throw error;
            }
        }

        private void closeQuietly(OrtSession session) {
            closeSessionQuietly(session);
        }

        private String firstInputName(OrtSession session) {
            java.util.Set<String> names = session.getInputNames();
            return names.isEmpty() ? null : names.iterator().next();
        }

        private io.cortexj.model.token.HfTokenizer.TokenEncoder loadTokenizer(Path modelPath) {
            Path tokenizerJson = modelPath.resolveSibling("tokenizer.json");
            Path parentDirectory = modelPath.getParent();
            if (!Files.isRegularFile(tokenizerJson)) {
                tokenizerJson = parentDirectory == null
                        ? null
                        : parentDirectory.resolve("tokenizer.json");
            }
            if (tokenizerJson != null && Files.isRegularFile(tokenizerJson)) {
                try {
                    return io.cortexj.model.token.HfTokenizer.load(tokenizerJson);
                } catch (Exception e) {
                    LOG.warning("tokenizer.json present but unreadable, falling back to whitespace tokenizer: "
                            + e.getMessage());
                }
            }
            return io.cortexj.model.token.HfTokenizer.fallback();
        }

        @Override
        public void close() {
        }
    }

    final class OnnxModel implements RuntimeModel, io.cortexj.inference.EmbeddingCapability {
        private final OrtSession session;
        private final io.cortexj.model.token.HfTokenizer.TokenEncoder tokenizer;
        private final java.util.concurrent.ExecutorService executor;
        // resolved once at load: session.getInputNames() is a native call that
        // must not sit on the inference hot path (GitHub #67)
        final String inputName;
        // auxiliary INT64 inputs (attention_mask, token_type_ids, ...) fed
        // with conventional defaults; resolved once at load from the model
        // metadata so inference never touches native introspection
        final List<AuxiliaryInput> auxiliaryInputs;
        private final java.util.concurrent.atomic.AtomicBoolean closed =
                new java.util.concurrent.atomic.AtomicBoolean();
        // inference holds the READ lock so embeds run concurrently (OrtSession.run
        // is documented thread-safe, GitHub #67); close() holds the WRITE lock so
        // it waits for in-flight inference instead of tearing the native session
        // down under it (TOCTOU guarantee, audit H-1)
        private final java.util.concurrent.locks.ReentrantReadWriteLock inferenceLock =
                new java.util.concurrent.locks.ReentrantReadWriteLock();

        OnnxModel(OrtSession session, io.cortexj.model.token.HfTokenizer.TokenEncoder tokenizer,
                  String inputName, java.util.concurrent.ExecutorService executor) {
            this.session = session;
            this.tokenizer = tokenizer;
            this.inputName = inputName;
            this.executor = executor;
            this.auxiliaryInputs = resolveAuxiliaryInputs(session, inputName);
        }

        /**
         * An auxiliary model input the provider can feed itself.
         * Mask-like inputs ({@code attention_mask}, {@code mask}) get ones
         * (every token attended — we never pad), every other INT64 input
         * gets zeros (the {@code token_type_ids} convention for single
         * sequences). Anything else is left unfed: if the graph actually
         * consumes it, inference fails typed instead of guessing values.
         */
        final class AuxiliaryInput {
            final String name;
            final boolean fillOnes;

            AuxiliaryInput(String name, boolean fillOnes) {
                this.name = name;
                this.fillOnes = fillOnes;
            }
        }

        private List<AuxiliaryInput> resolveAuxiliaryInputs(OrtSession session, String primaryName) {
            List<AuxiliaryInput> auxiliaries = new ArrayList<AuxiliaryInput>();
            Map<String, ai.onnxruntime.NodeInfo> infos;
            try {
                infos = session.getInputInfo();
            } catch (Exception e) {
                LOG.warning("cannot introspect ONNX inputs, auxiliary feeding disabled: " + e.getMessage());
                return auxiliaries;
            }
            for (Map.Entry<String, ai.onnxruntime.NodeInfo> entry : infos.entrySet()) {
                String name = entry.getKey();
                if (name == null || name.equals(primaryName)) {
                    continue;
                }
                ai.onnxruntime.ValueInfo info = entry.getValue() == null
                        ? null : entry.getValue().getInfo();
                if (!(info instanceof ai.onnxruntime.TensorInfo)) {
                    LOG.warning("ONNX auxiliary input '" + name + "' is not a tensor, left unfed");
                    continue;
                }
                ai.onnxruntime.TensorInfo tensor = (ai.onnxruntime.TensorInfo) info;
                if (tensor.type != ai.onnxruntime.OnnxJavaType.INT64
                        || tensor.getShape() == null || tensor.getShape().length != 2) {
                    LOG.warning("ONNX auxiliary input '" + name + "' is not an INT64 [batch, seq] "
                            + "tensor, left unfed");
                    continue;
                }
                boolean fillOnes = "attention_mask".equalsIgnoreCase(name)
                        || "mask".equalsIgnoreCase(name);
                auxiliaries.add(new AuxiliaryInput(name, fillOnes));
            }
            return auxiliaries;
        }

        @Override
        public ModelCapabilities capabilities() {
            return ModelCapabilities.of(
                    Collections.singleton(TaskCapability.EMBEDDING), false, false, 4);
        }

        @Override
        public InferenceResponse execute(InferenceRequest request) {
            EmbeddingResponse embedding = embed(EmbeddingRequest.texts(request.inputs()));
            List<String> outputs = new ArrayList<String>();
            for (float[] vector : embedding.vectors()) {
                outputs.add(java.util.Arrays.toString(vector));
            }
            Map<String, Object> metadata = new LinkedHashMap<String, Object>();
            metadata.put("vectors", Integer.valueOf(embedding.vectors().size()));
            return new InferenceResponse(outputs, metadata);
        }

        @Override
        public CompletionStage<InferenceResponse> executeAsync(final InferenceRequest request) {
            if (executor == null) {
                try {
                    return CompletableFuture.completedFuture(execute(request));
                } catch (Throwable failure) {
                    CompletableFuture<InferenceResponse> failed = new CompletableFuture<InferenceResponse>();
                    failed.completeExceptionally(failure);
                    return failed;
                }
            }
            try {
                return CompletableFuture.supplyAsync(new java.util.function.Supplier<InferenceResponse>() {
                    @Override
                    public InferenceResponse get() {
                        return execute(request);
                    }
                }, executor);
            } catch (java.util.concurrent.RejectedExecutionException saturated) {
                // audit 2026-10-10: after platform.close() (or queue
                // saturation) the supplyAsync used to throw synchronously,
                // violating the async contract - return a failed future like
                // the llama.cpp path
                CompletableFuture<InferenceResponse> rejected = new CompletableFuture<InferenceResponse>();
                rejected.completeExceptionally(saturated);
                return rejected;
            }
        }

        @Override
        public EmbeddingResponse embed(EmbeddingRequest request) {
            if (closed.get()) {
                throw new InferenceException(ErrorCode.INFERENCE_FAILED, "model is closed", "Reopen the model handle.");
            }
            List<String> texts = request.texts();
            io.cortexj.spi.support.EmbeddingLimits.checkEmbedLimits(texts);
            List<float[]> vectors = new ArrayList<float[]>();
            long totalTokens = 0;
            for (String text : texts) {
                int[] ids = tokenizer.encode(text);
                totalTokens += ids.length;
                float[] vector = runSession(ids);
                vectors.add(vector);
            }
            return new EmbeddingResponse(vectors);
        }

        private float[] runSession(int[] ids) {
            int[] effectiveIds = (ids == null || ids.length == 0) ? new int[]{0} : ids;
            long[] longIds = new long[effectiveIds.length];
            for (int i = 0; i < effectiveIds.length; i++) {
                longIds[i] = effectiveIds[i];
            }
            long[] mask = new long[effectiveIds.length];
            for (int i = 0; i < mask.length; i++) {
                mask[i] = 1L;
            }
            java.util.concurrent.locks.Lock readLock = inferenceLock.readLock();
            readLock.lock();
            try {
                if (closed.get()) {
                    throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                            "model is closed", "Reopen the model handle.");
                }
                try (OnnxTensor input = OnnxTensor.createTensor(environment(),
                        LongBuffer.wrap(longIds), new long[]{1, longIds.length})) {
                    String sessionInputName = inputName;
                    if (sessionInputName == null) {
                        java.util.Set<String> names = session.getInputNames();
                        if (names == null || names.isEmpty()) {
                            throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                                    "ONNX model declares no input tensors",
                                    "Use an ONNX graph with at least one input tensor.");
                        }
                        sessionInputName = names.iterator().next();
                    }
                    Map<String, OnnxTensor> inputs = new LinkedHashMap<String, OnnxTensor>();
                    inputs.put(sessionInputName, input);
                    List<OnnxTensor> owned = new ArrayList<OnnxTensor>();
                    try {
                        for (AuxiliaryInput auxiliary : auxiliaryInputs) {
                            long[] fill = auxiliary.fillOnes ? mask : new long[effectiveIds.length];
                            OnnxTensor tensor = OnnxTensor.createTensor(environment(),
                                    LongBuffer.wrap(fill), new long[]{1, fill.length});
                            owned.add(tensor);
                            inputs.put(auxiliary.name, tensor);
                        }
                        try (OrtSession.Result result = session.run(inputs)) {
                            Object value = result.get(0).getValue();
                            if (value instanceof float[][][]) {
                                return meanPool((float[][][]) value, mask);
                            }
                            if (value instanceof float[][]) {
                                return meanPool((float[][]) value, mask);
                            }
                            throw new InferenceException(ErrorCode.INFERENCE_FAILED,
                                    "ONNX model returned an unsupported output rank: "
                                            + (value == null ? "null" : value.getClass().getName()),
                                    "Use a single-output embedding graph with rank 2 or 3.");
                        }
                    } finally {
                        for (OnnxTensor tensor : owned) {
                            try {
                                tensor.close();
                            } catch (Exception ignored) {
                            }
                        }
                    }
                } catch (OrtException e) {
                    InferenceException failure = new InferenceException(ErrorCode.INFERENCE_FAILED,
                            "ONNX inference failed: " + e.getMessage(), e);
                    failure.detail("runtime", id.value());
                    throw failure;
                }
            } finally {
                readLock.unlock();
            }
        }

        private float[] meanPool(float[][][] tokenVectors, long[] mask) {
            if (tokenVectors.length == 0 || tokenVectors[0].length == 0) {
                return new float[0];
            }
            return meanPool(tokenVectors[0], mask);
        }

        private float[] meanPool(float[][] tokenVectors, long[] mask) {
            if (tokenVectors.length == 0) {
                return new float[0];
            }
            int dim = tokenVectors[0].length;
            float[] pooled = new float[dim];
            double weight = 0;
            for (int row = 0; row < tokenVectors.length; row++) {
                double rowWeight = row < mask.length ? mask[row] : 0;
                // the provider never pads, so a zero weight here only means a
                // sequence longer than the mask — skip rather than dilute
                if (rowWeight == 0) {
                    continue;
                }
                weight += rowWeight;
                for (int i = 0; i < dim; i++) {
                    pooled[i] += tokenVectors[row][i] * rowWeight;
                }
            }
            if (weight == 0) {
                return meanPool(tokenVectors);
            }
            for (int i = 0; i < dim; i++) {
                pooled[i] /= weight;
            }
            return pooled;
        }

        private float[] meanPool(float[][] tokenVectors) {
            if (tokenVectors.length == 0) {
                return new float[0];
            }
            int dim = tokenVectors[0].length;
            float[] pooled = new float[dim];
            for (float[] vector : tokenVectors) {
                for (int i = 0; i < dim; i++) {
                    pooled[i] += vector[i];
                }
            }
            for (int i = 0; i < dim; i++) {
                pooled[i] /= tokenVectors.length;
            }
            return pooled;
        }

        @Override
        public void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            java.util.concurrent.locks.Lock writeLock = inferenceLock.writeLock();
            writeLock.lock();
            try {
                try {
                    session.close();
                } catch (Exception ignored) {
                }
            } finally {
                writeLock.unlock();
            }
        }
    }
}
