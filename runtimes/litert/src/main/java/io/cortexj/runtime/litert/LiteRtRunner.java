package io.cortexj.runtime.litert;

import io.cortexj.inference.GenerationRequest;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pluggable runner SPI for Google LiteRT / LiteRT-LM ({@code .litertlm},
 * {@code .tflite}, {@code .task} bundles).
 */
public interface LiteRtRunner {

    interface TokenSink {
        void onToken(String text);
    }

    String run(Path modelPath, GenerationRequest request, TokenSink sink, AtomicBoolean cancelled) throws IOException;
}
