package io.cortexj.runtime.onnxgenai;

import io.cortexj.inference.GenerationRequest;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Reflective bridge to Microsoft's official {@code ai.onnxruntime.genai.*}
 * Java bindings, avoiding hard compile-time coupling to unverified third-party
 * native mirrors while supporting full in-process ONNX LLM execution when the
 * user supplies {@code onnxruntime-genai} on the classpath.
 */
final class ReflectiveOnnxGenAiBackend implements OnnxGenAiBackend {

    private static final String MODEL_CLASS = "ai.onnxruntime.genai.Model";
    private static final String TOKENIZER_CLASS = "ai.onnxruntime.genai.Tokenizer";
    private static final String GENERATOR_PARAMS_CLASS = "ai.onnxruntime.genai.GeneratorParams";
    private static final String GENERATOR_CLASS = "ai.onnxruntime.genai.Generator";

    @Override
    public boolean isAvailable() {
        try {
            Class.forName(MODEL_CLASS, false, ReflectiveOnnxGenAiBackend.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    @Override
    public String availabilityDetail() {
        if (isAvailable()) {
            return "ai.onnxruntime.genai.Model detected on classpath";
        }
        return "ai.onnxruntime.genai.Model not found on classpath";
    }

    @Override
    public Session openSession(Path modelDirectory) throws IOException {
        if (modelDirectory == null) {
            throw new IOException("ONNX Runtime GenAI requires a local model directory path");
        }
        try {
            ClassLoader cl = ReflectiveOnnxGenAiBackend.class.getClassLoader();
            Class<?> modelClass = Class.forName(MODEL_CLASS, true, cl);
            Class<?> tokenizerClass = Class.forName(TOKENIZER_CLASS, true, cl);
            Class<?> paramsClass = Class.forName(GENERATOR_PARAMS_CLASS, true, cl);
            Class<?> generatorClass = Class.forName(GENERATOR_CLASS, true, cl);

            Constructor<?> modelCtor = modelClass.getConstructor(String.class);
            final Object model = modelCtor.newInstance(modelDirectory.toAbsolutePath().toString());
            Constructor<?> tokCtor = tokenizerClass.getConstructor(modelClass);
            final Object tokenizer = tokCtor.newInstance(model);

            return new ReflectiveSession(model, tokenizer, modelClass, tokenizerClass, paramsClass, generatorClass);
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new IOException("Failed to initialize ONNX Runtime GenAI session: " + e.getMessage(), e);
        }
    }

    private static final class ReflectiveSession implements Session {
        private final Object model;
        private final Object tokenizer;
        private final Class<?> modelClass;
        private final Class<?> tokenizerClass;
        private final Class<?> paramsClass;
        private final Class<?> generatorClass;

        ReflectiveSession(Object model, Object tokenizer, Class<?> modelClass,
                          Class<?> tokenizerClass, Class<?> paramsClass, Class<?> generatorClass) {
            this.model = model;
            this.tokenizer = tokenizer;
            this.modelClass = modelClass;
            this.tokenizerClass = tokenizerClass;
            this.paramsClass = paramsClass;
            this.generatorClass = generatorClass;
        }

        @Override
        public String generate(GenerationRequest request, TokenSink sink, AtomicBoolean cancelled) throws IOException {
            Object sequences = null;
            Object params = null;
            Object generator = null;
            Object stream = null;
            try {
                StringBuilder prompt = new StringBuilder();
                if (request.isChat()) {
                    for (io.cortexj.model.ChatMessage msg : request.messages()) {
                        if (prompt.length() > 0) {
                            prompt.append('\n');
                        }
                        prompt.append(msg.content());
                    }
                } else {
                    prompt.append(request.prompt());
                }
                Method encode = tokenizerClass.getMethod("encode", String.class);
                sequences = encode.invoke(tokenizer, prompt.toString());

                params = paramsClass.getConstructor(modelClass).newInstance(model);
                Method setSearchOption = paramsClass.getMethod("setSearchOption", String.class, double.class);
                if (request.maxTokens() != null && request.maxTokens().intValue() > 0) {
                    setSearchOption.invoke(params, "max_length", Double.valueOf(request.maxTokens().doubleValue()));
                }
                if (request.temperature() != null && request.temperature().doubleValue() >= 0.0) {
                    setSearchOption.invoke(params, "temperature", request.temperature());
                }
                Method setInput = paramsClass.getMethod("setInput", sequences.getClass());
                setInput.invoke(params, sequences);

                generator = generatorClass.getConstructor(modelClass, paramsClass).newInstance(model, params);
                Method isDone = generatorClass.getMethod("isDone");
                Method computeLogits = generatorClass.getMethod("computeLogits");
                Method generateNextToken = generatorClass.getMethod("generateNextToken");
                Method getLastToken = generatorClass.getMethod("getLastTokenInSequence", long.class);
                Method createStream = tokenizerClass.getMethod("createStream");
                stream = createStream.invoke(tokenizer);
                Method decode = stream.getClass().getMethod("decode", int.class);

                StringBuilder full = new StringBuilder();
                while (!cancelled.get() && !Boolean.TRUE.equals(isDone.invoke(generator))) {
                    computeLogits.invoke(generator);
                    generateNextToken.invoke(generator);
                    int tokenId = ((Number) getLastToken.invoke(generator, Long.valueOf(0L))).intValue();
                    String piece = (String) decode.invoke(stream, Integer.valueOf(tokenId));
                    if (piece != null && !piece.isEmpty()) {
                        full.append(piece);
                        if (sink != null) {
                            sink.onToken(piece);
                        }
                    }
                }
                return full.toString();
            } catch (ReflectiveOperationException | RuntimeException e) {
                throw new IOException("ONNX Runtime GenAI generation failed: " + e.getMessage(), e);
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

        private static void closeQuietly(Object obj) {
            if (obj instanceof AutoCloseable) {
                try {
                    ((AutoCloseable) obj).close();
                } catch (Exception ignored) {
                }
            }
        }
    }
}
