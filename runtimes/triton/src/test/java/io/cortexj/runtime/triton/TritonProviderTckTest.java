package io.cortexj.runtime.triton;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import io.cortexj.inference.EmbeddingCapability;
import io.cortexj.inference.EmbeddingRequest;
import io.cortexj.inference.EmbeddingResponse;
import io.cortexj.inference.GenerationRequest;
import io.cortexj.inference.GenerationResponse;
import io.cortexj.inference.InferenceRequest;
import io.cortexj.inference.InferenceResponse;
import io.cortexj.model.ArtifactFormat;
import io.cortexj.model.ModelDescriptor;
import io.cortexj.model.TaskCapability;
import io.cortexj.runtime.DeviceType;
import io.cortexj.spi.runtime.ModelRuntime;
import io.cortexj.spi.runtime.RuntimeModel;
import io.cortexj.spi.runtime.RuntimeModelRequest;
import io.cortexj.spi.runtime.RuntimeOpenRequest;
import io.cortexj.spi.runtime.RuntimeProbeContext;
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
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TritonProviderTckTest extends RuntimeProviderContract {

    private static HttpServer server;
    private static String baseUrl;

    @BeforeAll
    static void startStub() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();

        server.createContext("/v2/health/ready", new HttpHandler() {
            @Override
            public void handle(HttpExchange exchange) throws IOException {
                respond(exchange, 200, "application/json", "");
            }
        });
        server.createContext("/v2/models/ensemble/generate_stream", new HttpHandler() {
            @Override
            public void handle(HttpExchange exchange) throws IOException {
                String body = TritonHttpClient.readBounded(exchange.getRequestBody());
                if (body.contains("fail-after-token")) {
                    respond(exchange, 200, "text/event-stream", "data: {\"text_output\":\"partial\"}\n\ndata: {\"error\":\"backend failed\"}\n\n");
                    return;
                }
                String sse = "data: {\"text_output\":\"Hello \"}\n\n"
                        + "data: {\"text_output\":\"Triton\"}\n\n";
                respond(exchange, 200, "text/event-stream", sse);
            }
        });
        server.createContext("/v2/models/ensemble/generate", new HttpHandler() {
            @Override
            public void handle(HttpExchange exchange) throws IOException {
                respond(exchange, 200, "application/json", "{\"text_output\":\"Hello from Triton\"}");
            }
        });
        server.createContext("/v2/models/ensemble/infer", new HttpHandler() {
            @Override
            public void handle(HttpExchange exchange) throws IOException {
                respond(exchange, 200, "application/json",
                        "{\"model_name\":\"ensemble\",\"outputs\":[{\"name\":\"output\",\"datatype\":\"FP32\",\"shape\":[1,3],\"data\":[0.25,0.5,0.75]}]}");
            }
        });
        server.start();
    }

    @AfterAll
    static void stopStub() {
        if (server != null) {
            server.stop(0);
        }
    }

    private static void respond(HttpExchange exchange, int status, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        OutputStream out = exchange.getResponseBody();
        try {
            out.write(bytes);
        } finally {
            out.close();
        }
    }

    @Override
    protected RuntimeProvider provider() {
        return new TritonProvider();
    }

    @Override
    protected RuntimeProbeContext contractProbeContext() {
        return new RuntimeProbeContext(testEnvironment(), testHardware(true), false,
                Collections.singletonMap(TritonProvider.CONFIG_BASE_URL, baseUrl));
    }

    @Override
    protected Path loadableArtifactPath() {
        return Paths.get("triton-virtual");
    }

    @Override
    protected DeviceType loadableArtifactDevice() {
        return DeviceType.REMOTE;
    }

    @Override
    protected boolean failedLoadContractApplies() {
        return false;
    }

    @Override
    protected RuntimeOpenRequest openRequest(Path artifactPath) {
        return new RuntimeOpenRequest(
                ModelDescriptor.builder("ensemble")
                        .revision("1")
                        .task(TaskCapability.TEXT_GENERATION)
                        .build(),
                artifactNodeFor(ArtifactFormat.REMOTE),
                artifactPath,
                DeviceType.REMOTE,
                Collections.<String, Object>emptyMap(),
                Collections.singletonMap(TritonProvider.CONFIG_BASE_URL, baseUrl),
                testEnvironment(), testHardware(false), null, null);
    }

    private static String collect(TokenStream stream) throws InterruptedException {
        final StringBuilder sb = new StringBuilder();
        final CountDownLatch done = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicReference<io.cortexj.error.CortexJException> failure =
                new java.util.concurrent.atomic.AtomicReference<>();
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
                failure.set(error);
                done.countDown();
            }
        });
        assertTrue(done.await(5, TimeUnit.SECONDS));
        if (failure.get() != null) {
            throw failure.get();
        }
        return sb.toString();
    }

    @Test
    void probeGenerateStreamAndKserveV2Infer() throws InterruptedException {
        TritonProvider provider = new TritonProvider();
        RuntimeProbeResult probe = provider.probe(contractProbeContext());
        assertEquals(RuntimeHealth.AVAILABLE, probe.health());

        ModelRuntime runtime = provider.open(openRequest(loadableArtifactPath()));
        try {
            RuntimeModel model = runtime.load(new RuntimeModelRequest(
                    ModelDescriptor.builder("ensemble").revision("1").task(TaskCapability.TEXT_GENERATION).build(),
                    artifactNodeFor(ArtifactFormat.REMOTE),
                    null,
                    DeviceType.REMOTE,
                    Collections.<String, Object>emptyMap()));
            try {
                TritonRuntime.TritonModel triton = (TritonRuntime.TritonModel) model;
                GenerationResponse gen = triton.generate(GenerationRequest.prompt("hi"));
                assertEquals("Hello from Triton", gen.text());

                TokenStream stream = triton.stream(GenerationRequest.prompt("hi"));
                assertEquals("Hello Triton", collect(stream));
                org.junit.jupiter.api.Assertions.assertThrows(io.cortexj.error.InferenceException.class,
                        () -> collect(triton.stream(GenerationRequest.prompt("fail-after-token"))));

                EmbeddingResponse emb = ((EmbeddingCapability) model).embed(EmbeddingRequest.texts(Collections.singletonList("hi")));
                assertEquals(1, emb.vectors().size());
                assertEquals(3, emb.vectors().get(0).length);

                InferenceResponse cls = triton.execute(InferenceRequest.builder()
                        .input("hi")
                        .meta("task", "classification")
                        .build());
                assertEquals(3, cls.outputs().size());
            } finally {
                model.close();
            }
        } finally {
            runtime.close();
        }
    }

    @Test
    void httpInferenceRespectsRemoteAndOfflinePolicy() {
        RuntimeProvider http = provider();
        assertEquals(DeviceType.REMOTE, http.evaluate(evaluationRequest(ArtifactFormat.REMOTE)).proposedDevice());
        assertTrue(!http.evaluate(evaluationRequest(ArtifactFormat.GGUF)).isSupported());
        RuntimeOpenRequest offline = new RuntimeOpenRequest(null, null, null, DeviceType.REMOTE,
                null, Collections.singletonMap("offline", "true"), testEnvironment(), testHardware(false), null, null);
        org.junit.jupiter.api.Assertions.assertThrows(io.cortexj.error.RuntimeCompatibilityException.class,
                () -> http.open(offline));
    }
}
