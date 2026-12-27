package io.cortexj.runtime.onnxgenai;

import io.cortexj.inference.GenerationRequest;
import io.cortexj.inference.GenerationResponse;
import io.cortexj.model.ArtifactFormat;
import io.cortexj.model.ModelDescriptor;
import io.cortexj.model.TaskCapability;
import io.cortexj.runtime.DeviceType;
import io.cortexj.spi.runtime.ModelRuntime;
import io.cortexj.spi.runtime.RuntimeModel;
import io.cortexj.spi.runtime.RuntimeModelRequest;
import io.cortexj.spi.runtime.RuntimeOpenRequest;
import io.cortexj.spi.runtime.RuntimeProbeResult;
import io.cortexj.spi.runtime.RuntimeProvider;
import io.cortexj.runtime.RuntimeHealth;
import io.cortexj.stream.StreamCompletion;
import io.cortexj.stream.Token;
import io.cortexj.stream.TokenConsumer;
import io.cortexj.stream.TokenStream;
import io.cortexj.tck.RuntimeProviderContract;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OnnxGenAiProviderTckTest extends RuntimeProviderContract {

    private static Path tempModelDir;

    @BeforeAll
    static void createFixture() throws IOException {
        tempModelDir = Files.createTempDirectory("cortexj-onnx-genai-tck-");
    }

    @AfterAll
    static void deleteFixture() throws IOException {
        if (tempModelDir != null) {
            Files.deleteIfExists(tempModelDir);
        }
    }

    private static OnnxGenAiBackend stubBackend() {
        return new OnnxGenAiBackend() {
            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public String availabilityDetail() {
                return "stub ONNX GenAI backend";
            }

            @Override
            public Session openSession(Path modelDirectory) {
                return new Session() {
                    @Override
                    public String generate(GenerationRequest request, TokenSink sink, AtomicBoolean cancelled) {
                        if (sink != null) {
                            sink.onToken("ONNX ");
                            if (!cancelled.get()) {
                                sink.onToken("GenAI");
                            }
                        }
                        return "ONNX GenAI";
                    }

                    @Override
                    public void close() {
                    }
                };
            }
        };
    }

    @Override
    protected RuntimeProvider provider() {
        return new OnnxGenAiProvider(stubBackend());
    }

    @Override
    protected Path loadableArtifactPath() {
        return tempModelDir;
    }

    @Override
    protected RuntimeOpenRequest openRequest(Path artifactPath) {
        return new RuntimeOpenRequest(
                ModelDescriptor.builder("microsoft/Phi-4-mini-instruct-onnx")
                        .revision("main")
                        .task(TaskCapability.TEXT_GENERATION)
                        .build(),
                artifactNodeFor(ArtifactFormat.ONNX),
                artifactPath,
                DeviceType.CPU,
                Collections.<String, Object>emptyMap(),
                Collections.<String, String>emptyMap(),
                testEnvironment(), testHardware(false), null, null);
    }

    private static String collect(TokenStream stream) throws InterruptedException {
        final StringBuilder sb = new StringBuilder();
        final CountDownLatch done = new CountDownLatch(1);
        stream.subscribe(new TokenConsumer() {
            @Override
            public void onToken(Token token) {
                sb.append(token.text());
            }

            @Override
            public void onComplete(StreamCompletion completion) {
                done.countDown();
            }

            @Override
            public void onError(io.cortexj.error.CortexJException error) {
                done.countDown();
            }
        });
        assertTrue(done.await(5, TimeUnit.SECONDS));
        return sb.toString();
    }

    @Test
    void generateAndStreamWithBackend() throws InterruptedException {
        OnnxGenAiProvider provider = new OnnxGenAiProvider(stubBackend());
        ModelRuntime runtime = provider.open(openRequest(loadableArtifactPath()));
        try {
            RuntimeModel model = runtime.load(new RuntimeModelRequest(
                    ModelDescriptor.builder("microsoft/Phi-4-mini-instruct-onnx")
                            .revision("main").task(TaskCapability.TEXT_GENERATION).build(),
                    artifactNodeFor(ArtifactFormat.ONNX),
                    loadableArtifactPath(),
                    DeviceType.CPU,
                    Collections.<String, Object>emptyMap()));
            try {
                OnnxGenAiRuntime.OnnxGenAiModel m = (OnnxGenAiRuntime.OnnxGenAiModel) model;
                GenerationResponse gen = m.generate(GenerationRequest.prompt("hi"));
                assertEquals("ONNX GenAI", gen.text());
                TokenStream stream = m.stream(GenerationRequest.prompt("hi"));
                assertEquals("ONNX GenAI", collect(stream));
            } finally {
                model.close();
            }
        } finally {
            runtime.close();
        }
    }

    @Test
    void defaultProviderReportsUnavailableWithoutNativeJar() {
        OnnxGenAiProvider provider = new OnnxGenAiProvider();
        RuntimeProbeResult probe = provider.probe(probeContext());
        assertEquals(RuntimeHealth.UNAVAILABLE, probe.health());
    }
}
