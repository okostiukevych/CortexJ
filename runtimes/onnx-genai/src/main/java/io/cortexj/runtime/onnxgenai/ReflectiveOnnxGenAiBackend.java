package io.cortexj.runtime.onnxgenai;

import io.cortexj.inference.GenerationRequest;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

/** Resolves the Microsoft ONNX Runtime GenAI 0.20 Java API without loading JNI during discovery. */
final class ReflectiveOnnxGenAiBackend implements OnnxGenAiBackend {
    private final Bindings api;
    private final String detail;

    ReflectiveOnnxGenAiBackend() {
        Bindings found = null;
        String status;
        try {
            found = new Bindings(binding("Model"), binding("Tokenizer"), binding("GeneratorParams"),
                    binding("Generator"));
            status = "Compatible ONNX Runtime GenAI Java bindings detected";
        } catch (ReflectiveOperationException | LinkageError e) {
            status = "Missing or incompatible ONNX Runtime GenAI Java bindings: " + e.getMessage();
        }
        api = found;
        detail = status;
    }

    private static Class<?> binding(String simpleName) throws ClassNotFoundException {
        return Class.forName("ai.onnxruntime.genai." + simpleName, false,
                ReflectiveOnnxGenAiBackend.class.getClassLoader());
    }

    @Override
    public boolean isAvailable() {
        return api != null;
    }

    @Override
    public String availabilityDetail() {
        return detail;
    }

    @Override
    public Session openSession(Path directory) throws IOException {
        if (api == null || directory == null) {
            throw new IOException(api == null ? detail : "ONNX GenAI requires a model directory");
        }
        return api.open(directory);
    }

    /** Resolve every required signature before advertising availability. */
    static final class Bindings {
        private final Constructor<?> modelCtor;
        private final Constructor<?> tokenizerCtor;
        private final Constructor<?> paramsCtor;
        private final Constructor<?> generatorCtor;
        private final Method encode;
        private final Method sequence;
        private final Method option;
        private final Method append;
        private final Method done;
        private final Method next;
        private final Method last;
        private final Method createStream;
        private final Method decode;

        Bindings(Class<?> model, Class<?> tokenizer, Class<?> params, Class<?> generator)
                throws ReflectiveOperationException {
            modelCtor = model.getConstructor(String.class);
            tokenizerCtor = tokenizer.getConstructor(model);
            paramsCtor = params.getConstructor(model);
            generatorCtor = generator.getConstructor(model, params);
            encode = tokenizer.getMethod("encode", String.class);
            Class<?> sequences = encode.getReturnType();
            sequence = sequences.getMethod("getSequence", long.class);
            option = params.getMethod("setSearchOption", String.class, double.class);
            append = generator.getMethod("appendTokenSequences", sequences);
            done = generator.getMethod("isDone");
            next = generator.getMethod("generateNextToken");
            last = generator.getMethod("getLastTokenInSequence", long.class);
            createStream = tokenizer.getMethod("createStream");
            decode = createStream.getReturnType().getMethod("decode", int.class);
            for (Class<?> resource : new Class<?>[]{model, tokenizer, params, generator,
                    sequences, createStream.getReturnType()}) {
                if (!AutoCloseable.class.isAssignableFrom(resource)) {
                    throw new NoSuchMethodException(resource.getName() + " is not AutoCloseable");
                }
            }
        }

        Session open(Path directory) throws IOException {
            Object model = null;
            try {
                model = modelCtor.newInstance(directory.toAbsolutePath().toString());
                return new ReflectiveSession(this, model, tokenizerCtor.newInstance(model));
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                closeQuietly(model);
                throw new IOException("Failed to initialize ONNX Runtime GenAI session", e);
            }
        }
    }

    private static final class ReflectiveSession implements Session {
        private final Bindings api;
        private final Object model;
        private final Object tokenizer;

        ReflectiveSession(Bindings api, Object model, Object tokenizer) {
            this.api = api;
            this.model = model;
            this.tokenizer = tokenizer;
        }

        @Override
        public synchronized String generate(GenerationRequest request, TokenSink sink,
                                            AtomicBoolean cancelled) throws IOException {
            if (request.isChat() || !request.tools().isEmpty()) {
                throw new IOException("ONNX GenAI requires a preformatted prompt or a chat-aware backend");
            }
            if (cancelled.get()) {
                return "";
            }
            Object sequences = null;
            Object params = null;
            Object generator = null;
            Object stream = null;
            try {
                sequences = api.encode.invoke(tokenizer, request.prompt());
                params = api.paramsCtor.newInstance(model);
                if (request.maxTokens() != null && request.maxTokens() > 0) {
                    int[] promptIds = (int[]) api.sequence.invoke(sequences, 0L);
                    // GenAI max_length includes the prompt, CortexJ maxTokens does not.
                    api.option.invoke(params, "max_length", (double) promptIds.length + request.maxTokens());
                }
                if (request.temperature() != null && request.temperature() >= 0.0) {
                    api.option.invoke(params, "temperature", request.temperature());
                }
                generator = api.generatorCtor.newInstance(model, params);
                api.append.invoke(generator, sequences);
                stream = api.createStream.invoke(tokenizer);
                StringBuilder full = new StringBuilder();
                while (!cancelled.get() && !Boolean.TRUE.equals(api.done.invoke(generator))) {
                    api.next.invoke(generator);
                    String piece = (String) api.decode.invoke(stream, api.last.invoke(generator, 0L));
                    if (piece != null && !piece.isEmpty()) {
                        full.append(piece);
                        if (sink != null && !cancelled.get()) {
                            sink.onToken(piece);
                        }
                    }
                }
                return full.toString();
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                throw new IOException("ONNX Runtime GenAI generation failed", e);
            } finally {
                closeQuietly(stream);
                closeQuietly(generator);
                closeQuietly(params);
                closeQuietly(sequences);
            }
        }

        @Override
        public void close() {
            closeQuietly(tokenizer);
            closeQuietly(model);
        }
    }

    private static void closeQuietly(Object resource) {
        if (resource instanceof AutoCloseable) {
            try {
                ((AutoCloseable) resource).close();
            } catch (Exception ignored) {
                // Continue releasing the remaining native handles.
            }
        }
    }
}
