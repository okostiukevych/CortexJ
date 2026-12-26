package io.cortexj.runtime.executorch;

import io.cortexj.inference.GenerationRequest;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pluggable runner SPI for Meta ExecuTorch ({@code .pte} programs).
 */
public interface ExecuTorchRunner {

    interface TokenSink {
        void onToken(String text);
    }

    String run(Path modelPath, String tokenizerPath, GenerationRequest request,
               TokenSink sink, AtomicBoolean cancelled) throws IOException;
}
