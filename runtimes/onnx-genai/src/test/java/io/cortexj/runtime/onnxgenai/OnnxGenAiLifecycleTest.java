package io.cortexj.runtime.onnxgenai;

import io.cortexj.error.ModelLoadException;
import io.cortexj.inference.GenerationRequest;
import io.cortexj.runtime.DeviceType;
import io.cortexj.runtime.RuntimeId;
import io.cortexj.spi.runtime.RuntimeModelRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class OnnxGenAiLifecycleTest {
    @TempDir Path directory;

    @Test
    void sessionOpenedAfterConcurrentCloseIsReleasedExactlyOnce() {
        AtomicInteger releases = new AtomicInteger();
        OnnxGenAiRuntime[] owner = new OnnxGenAiRuntime[1];
        OnnxGenAiBackend backend = new OnnxGenAiBackend() {
            public boolean isAvailable() { return true; }
            public String availabilityDetail() { return "test"; }
            public Session openSession(Path path) {
                owner[0].close();
                return new Session() {
                    public String generate(GenerationRequest request, TokenSink sink, AtomicBoolean cancelled) {
                        throw new AssertionError();
                    }
                    public void close() { releases.incrementAndGet(); }
                };
            }
        };
        owner[0] = new OnnxGenAiRuntime(RuntimeId.of("onnx-genai"), backend, null);
        assertThrows(ModelLoadException.class, () -> owner[0].load(
                new RuntimeModelRequest(null, null, directory, DeviceType.CPU, null)));
        owner[0].close();
        assertEquals(1, releases.get());
    }

    // Mirrors the Microsoft 0.20 public surface without initializing any JNI classes.
    public static class Resource implements AutoCloseable {
        @Override public void close() { }
    }
    public static final class Model extends Resource {
        public Model(String path) { }
    }
    public static final class Tokenizer extends Resource {
        public Tokenizer(Model model) { }
        public Sequences encode(String text) { return new Sequences(); }
        public Decoder createStream() { return new Decoder(); }
    }
    public static final class Decoder extends Resource {
        public String decode(int id) { return "x"; }
    }
    public static final class Sequences extends Resource {
        public int[] getSequence(long index) { return new int[]{1, 2, 3}; }
    }
    public static final class Parameters extends Resource {
        private int max;
        public Parameters(Model model) { }
        public void setSearchOption(String name, double value) {
            if ("max_length".equals(name)) {
                max = (int) value;
            }
        }
    }
    public static final class Generator extends Resource {
        private final int max;
        private int length;
        public Generator(Model model, Parameters params) { max = params.max; }
        public void appendTokenSequences(Sequences input) { length = input.getSequence(0L).length; }
        public boolean isDone() { return length >= max; }
        public void generateNextToken() { length++; }
        public int getLastTokenInSequence(long index) { return length; }
    }

    @Test
    void genAiAppendsInputAndReservesNewTokensBeyondPromptLength() throws Exception {
        ReflectiveOnnxGenAiBackend.Bindings api = new ReflectiveOnnxGenAiBackend.Bindings(
                Model.class, Tokenizer.class, Parameters.class, Generator.class);
        try (OnnxGenAiBackend.Session session = api.open(directory)) {
            GenerationRequest request = GenerationRequest.builder().prompt("a b c").maxTokens(2).build();
            StringBuilder pieces = new StringBuilder();
            assertEquals("xx", session.generate(request, pieces::append, new AtomicBoolean()));
            assertEquals("xx", pieces.toString());
        }
        assertThrows(NoSuchMethodException.class, () -> new ReflectiveOnnxGenAiBackend.Bindings(
                Model.class, Tokenizer.class, Parameters.class, Object.class));
    }
}
