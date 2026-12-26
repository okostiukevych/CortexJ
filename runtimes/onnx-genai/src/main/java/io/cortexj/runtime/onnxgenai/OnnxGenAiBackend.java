package io.cortexj.runtime.onnxgenai;

import io.cortexj.inference.GenerationRequest;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pluggable backend SPI for Microsoft ONNX Runtime GenAI.
 *
 * <p>The default implementation ({@link ReflectiveOnnxGenAiBackend}) bridges
 * dynamically to Microsoft's {@code ai.onnxruntime.genai.*} classes whenever
 * the official {@code onnxruntime-genai} JAR is present on the classpath.</p>
 */
public interface OnnxGenAiBackend {

    interface TokenSink {
        void onToken(String text);
    }

    interface Session extends Closeable {
        String generate(GenerationRequest request, TokenSink sink, AtomicBoolean cancelled) throws IOException;
    }

    boolean isAvailable();

    String availabilityDetail();

    Session openSession(Path modelDirectory) throws IOException;
}
