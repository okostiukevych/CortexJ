package io.cortexj.runtime.executorch;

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
import io.cortexj.spi.runtime.RuntimeProvider;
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

class ExecuTorchProviderTckTest extends RuntimeProviderContract {

    private static Path tempModelFile;

    @BeforeAll
    static void createFixture() throws IOException {
        tempModelFile = Files.createTempFile("cortexj-executorch-tck-", ".pte");
    }

    @AfterAll
    static void deleteFixture() throws IOException {
        if (tempModelFile != null) {
            Files.deleteIfExists(tempModelFile);
        }
    }

    private static ExecuTorchRunner stubRunner() {
        return new ExecuTorchRunner() {
            @Override
            public String run(Path modelPath, String tokenizerPath, GenerationRequest request,
                              TokenSink sink, AtomicBoolean cancelled) {
                if (sink != null) {
                    sink.onToken("Execu");
                    if (!cancelled.get()) {
                        sink.onToken("Torch");
                    }
                }
                return "ExecuTorch";
            }
        };
    }

    @Override
    protected RuntimeProvider provider() {
        return new ExecuTorchProvider(stubRunner());
    }

    @Override
    protected Path loadableArtifactPath() {
        return tempModelFile;
    }

    @Override
    protected RuntimeOpenRequest openRequest(Path artifactPath) {
        return new RuntimeOpenRequest(
                ModelDescriptor.builder("meta-llama/Llama-3.2-1B-ExecuTorch")
                        .revision("main")
                        .task(TaskCapability.TEXT_GENERATION)
                        .build(),
                artifactNodeFor(ArtifactFormat.EXECUTORCH),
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
    void generateAndStreamViaExecuTorchRunner() throws InterruptedException {
        ExecuTorchProvider provider = new ExecuTorchProvider(stubRunner());
        ModelRuntime runtime = provider.open(openRequest(loadableArtifactPath()));
        try {
            RuntimeModel model = runtime.load(new RuntimeModelRequest(
                    ModelDescriptor.builder("meta-llama/Llama-3.2-1B-ExecuTorch")
                            .revision("main").task(TaskCapability.TEXT_GENERATION).build(),
                    artifactNodeFor(ArtifactFormat.EXECUTORCH),
                    loadableArtifactPath(),
                    DeviceType.CPU,
                    Collections.<String, Object>emptyMap()));
            try {
                ExecuTorchRuntime.ExecuTorchModel m = (ExecuTorchRuntime.ExecuTorchModel) model;
                GenerationResponse gen = m.generate(GenerationRequest.prompt("hi"));
                assertEquals("ExecuTorch", gen.text());
                TokenStream stream = m.stream(GenerationRequest.prompt("hi"));
                assertEquals("ExecuTorch", collect(stream));
            } finally {
                model.close();
            }
        } finally {
            runtime.close();
        }
    }

    @Test
    void cliOutputDoesNotEchoPromptOrDiagnostics() throws Exception {
        StringBuilder tokens = new StringBuilder();
        String text = ProcessExecuTorchRunner.decode(
                new java.io.StringReader("promptanswer"), "prompt", tokens::append);
        assertEquals("answer", text);
        assertEquals(text, tokens.toString());
    }
}
